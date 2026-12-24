package com.complex.platform.parking;

// 文件版本：V0.01

import static com.complex.platform.common.Strings.requireText;
import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.finance.FinanceService;
import com.complex.platform.finance.PaymentIntentRecord;
import com.complex.platform.finance.dto.PaymentIntentRequest;
import com.complex.platform.gate.TerminalSwitchGuard;
import com.complex.platform.voucher.ParkingVoucherDefinitions;
import com.complex.platform.voucher.VoucherInstanceRecord;
import com.complex.platform.voucher.VoucherService;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 886 条 R6 客人花钱买停车抵免券（BSM:1437「花钱购买」「购买券的款项归城市项目公司」；规矩 100「没用过的，客人在 App 或小程序申请，券当场作废，钱原路退回」）：
 * 一单一张，售价与抵扣时长按下单时锁定；付款成功才发券，没有到期时刻。退款登记到财务已收客户款的原路退款，由财务付款确认、登记执行、另一人核实。
 */
@Service
public class ParkingVoucherOrderService {

    private final JdbcTemplate jdbc;
    private final ParkingService parking;
    private final ParkingVoucherService parkingVouchers;
    private final VoucherService vouchers;
    private final FinanceService finance;
    private final IdempotencyService idempotency;
    private final AuditEventService audit;
    private final TerminalSwitchGuard terminalSwitch;

    public ParkingVoucherOrderService(JdbcTemplate jdbc, ParkingService parking, ParkingVoucherService parkingVouchers, VoucherService vouchers,
            FinanceService finance, IdempotencyService idempotency, AuditEventService audit, TerminalSwitchGuard terminalSwitch) {
        this.jdbc = jdbc;
        this.parking = parking;
        this.parkingVouchers = parkingVouchers;
        this.vouchers = vouchers;
        this.finance = finance;
        this.idempotency = idempotency;
        this.audit = audit;
        this.terminalSwitch = terminalSwitch;
    }

    /** 下单：按本项目现在的售价与抵扣时长记一张待付的单并拉起支付。 */
    @Transactional
    public Map<String, Object> order(String customerId, ParkingRequests.VoucherOrder r) {
        String key = r == null ? null : r.idempotencyKey();
        try {
            String project = requireText(r == null ? null : r.projectId(), "project_id");
            // PGM 第 744 行：按 project_id 所指项目在服务端判按综合体的客人端开关，先于幂等。
            terminalSwitch.checkTerminalEnabledAtProject(project);
            @SuppressWarnings("unchecked")
            Map<String, Object> out = idempotency.execute("parkingVoucherOrder:" + customerId, key, r, () -> {
                ParkingService.Policy policy = parking.requirePolicy(project);
                String company = parkingVouchers.projectCompany(project);
                String id = "pvo_" + UUID.randomUUID();
                PaymentIntentRecord intent = finance.createPaymentIntent(new PaymentIntentRequest("parking_voucher_" + id, null, List.of(),
                        "parking_voucher", id, policy.voucherPriceCent(), "CNY", "wechat"));
                jdbc.update("INSERT INTO parking_voucher_orders (id, project_id, customer_id, amount_cent, credit_minutes, payment_intent_id,"
                        + " receiver_entity_id, idempotency_key) VALUES (?,?,?,?,?,?,?,?)", id, project, customerId, policy.voucherPriceCent(),
                        policy.creditMinutes(), intent.id(), company, key);
                audit.recordSuccess("parking.voucher_order.created", "not_applicable", "parking_voucher_order", id, null, key,
                        Map.of("amount_cent", policy.voucherPriceCent(), "receiver_entity_id", company));
                Map<String, Object> view = view(id);
                view.put("payment_url", intent.paymentUrl());
                view.put("launch", intent.launch());
                return view;
            }, Map.class);
            return out;
        } catch (RuntimeException error) {
            recordFailure("parking.voucher_order.create_failed", null, key, error);
            throw error;
        }
    }

    /** 确认（客人回到前台、结算作业共用）：支付意向经渠道核验成功才记已付并发券；重复确认返回原来那张。 */
    @Transactional
    public Map<String, Object> confirm(String customerId, String orderId) {
        try {
            Map<String, Object> order = lockOwn(customerId, orderId);
            if (!"pending".equals(order.get("status"))) {
                return view(orderId);
            }
            finance.confirmOnlinePaymentIntent((String) order.get("payment_intent_id"), null, null);
            Instant now = Instant.now();
            String project = (String) order.get("project_id");
            VoucherInstanceRecord voucher = vouchers.issueParkingVoucher(ParkingVoucherDefinitions.id(project), customerId, "purchase", orderId,
                    "vi_pp_" + UUID.nameUUIDFromBytes(orderId.getBytes(StandardCharsets.UTF_8)).toString().replace("-", ""), null, now);
            parkingVouchers.register(voucher, project, ((Number) order.get("credit_minutes")).longValue());
            jdbc.update("UPDATE parking_voucher_orders SET status='paid', paid_at=?, voucher_instance_id=? WHERE id=?", Timestamp.from(now),
                    voucher.id(), orderId);
            audit.recordSuccess("parking.voucher_order.paid", "not_applicable", "parking_voucher_order", orderId, null, orderId,
                    Map.of("amount_cent", order.get("amount_cent"), "receiver_entity_id", order.get("receiver_entity_id"), "voucher_instance_id", voucher.id()));
            return view(orderId);
        } catch (RuntimeException error) {
            recordFailure("parking.voucher_order.confirm_failed", orderId, orderId, error);
            throw error;
        }
    }

    /**
     * 退一张没用过的（规矩 100「用过的不退」）：券当场作废，钱登记原路退回；登记过的返回现状。券被没付的停车缴费占着的先问渠道：那笔其实已付＝马上算用过，不退；
     * 没付＝只放开这一张，那笔以后又付成了由停车缴费一侧原路退回。后台作废过、没用过的照样退。
     */
    @Transactional
    public Map<String, Object> refund(String customerId, String orderId, ParkingRequests.VoucherRefund r) {
        String key = r == null ? null : r.idempotencyKey();
        try {
            Map<String, Object> order = lockOwn(customerId, orderId);
            @SuppressWarnings("unchecked")
            Map<String, Object> out = idempotency.execute("parkingVoucherRefund:" + orderId, key, r, () -> {
                if (refundStatus(orderId) == null) {
                    requestRefund(order, orderId, key);
                }
                Map<String, Object> view = new LinkedHashMap<>();
                view.put("order_id", orderId);
                view.put("amount_cent", order.get("amount_cent"));
                view.put("refund_status", refundStatus(orderId));
                return view;
            }, Map.class);
            return out;
        } catch (RuntimeException error) {
            recordFailure("parking.voucher_order.refund_failed", orderId, key, error);
            throw error;
        }
    }

    private void requestRefund(Map<String, Object> order, String orderId, String key) {
        if (!"paid".equals(order.get("status"))) {
            throw notRefundable("这张停车抵免券还没付款，没有可退的钱");
        }
        String voucherId = (String) order.get("voucher_instance_id");
        // 先锁附表行再读：与停车缴费下单占券、付成记用同一把锁。
        jdbc.queryForList("SELECT 1 FROM parking_vouchers WHERE voucher_instance_id=? FOR UPDATE", voucherId);
        Map<String, Object> voucher = jdbc.queryForMap("SELECT i.status, v.used_session_id, p.payment_intent_id AS held_by FROM parking_vouchers v"
                + " JOIN voucher_instances i ON i.id=v.voucher_instance_id LEFT JOIN parking_payments p ON p.id=v.pending_payment_id"
                + " WHERE v.voucher_instance_id=?", voucherId);
        if (voucher.get("used_session_id") != null) {
            throw notRefundable("这张停车抵免券已经用过，不能退款");
        }
        if (voucher.get("held_by") != null) {
            if (finance.gatewayReportsPaid((String) voucher.get("held_by"))) {
                throw notRefundable("这张停车抵免券已用在刚付成的停车费上，不能退款");
            }
            jdbc.update("UPDATE parking_vouchers SET pending_payment_id=NULL, updated_at=now() WHERE voucher_instance_id=?", voucherId);
        }
        if ("issued".equals(voucher.get("status"))) {
            vouchers.revokeParkingVoucher(voucherId, "客人申请退款", Instant.now());
        }
        Map<String, Object> paid = jdbc.queryForMap("SELECT amount_cent, channel, gateway_ref FROM finance_payment_intents WHERE id=?",
                order.get("payment_intent_id"));
        String refundId = finance.recordRejectedTicketPaymentRefund("parking_refund", orderId, ((Number) paid.get("amount_cent")).longValue(),
                (String) paid.get("channel"), (String) paid.get("gateway_ref"), null, null, (String) order.get("project_id"), "客人退掉没用过的停车抵免券，原路退回");
        audit.recordSuccess("parking.voucher_order.refund_requested", "not_applicable", "parking_voucher_order", orderId, null, key,
                Map.of("amount_cent", paid.get("amount_cent"), "refund_id", refundId, "voucher_instance_id", voucherId));
    }

    /** 本人的购买单，锁行；别人的一律按不存在。综合体停了客人端的先拒绝，先于幂等与返回原结果。 */
    private Map<String, Object> lockOwn(String customerId, String orderId) {
        String project = jdbc.queryForList("SELECT project_id FROM parking_voucher_orders WHERE id=? AND customer_id=?", String.class,
                        requireText(orderId, "order_id"), customerId).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("PARKING_VOUCHER_ORDER_NOT_FOUND", "停车抵免券购买单不存在"));
        terminalSwitch.checkTerminalEnabledAtProject(project);
        return jdbc.queryForMap("SELECT * FROM parking_voucher_orders WHERE id=? FOR UPDATE", orderId);
    }

    /** refunding 退款处理中、refunded 已退款（BSM:1063 退款成功才算已退）；没申请过为空。 */
    private String refundStatus(String orderId) {
        return jdbc.query("SELECT CASE WHEN status='success' THEN 'refunded' ELSE 'refunding' END FROM finance_refunds"
                + " WHERE source_type='parking_refund' AND target_id=?", (rs, n) -> rs.getString(1), orderId).stream().findFirst().orElse(null);
    }

    private Map<String, Object> view(String orderId) {
        return ParkingVendorService.iso(jdbc.queryForMap("SELECT id, amount_cent, credit_minutes, status, paid_at, voucher_instance_id"
                + " FROM parking_voucher_orders WHERE id=?", orderId));
    }

    private static ApiException notRefundable(String why) {
        return ApiException.conflict("PARKING_VOUCHER_NOT_REFUNDABLE", why);
    }

    private void recordFailure(String event, String id, String key, RuntimeException error) {
        try {
            audit.recordFailure(event, "not_applicable", "parking_voucher_order", trimToNull(id) == null ? "unknown" : id, null, key,
                    error instanceof ApiException api ? api.code() : error.getClass().getSimpleName());
        } catch (RuntimeException auditError) {
            error.addSuppressed(auditError);
        }
    }
}
