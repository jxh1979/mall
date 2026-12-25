package com.complex.platform.parking;

// 文件版本：V0.08

import static com.complex.platform.common.Strings.requireText;
import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.common.money.MoneyRounding;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.finance.FinanceService;
import com.complex.platform.finance.PaymentIntentRecord;
import com.complex.platform.finance.dto.PaymentIntentRequest;
import com.complex.platform.gate.TerminalSwitchGuard;
import com.complex.platform.settlement.JdbcSettlementTransactionRepository;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.IntFunction;
import java.util.function.LongUnaryOperator;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * HP-P01 客人端缴费（BSM L1435「出口扫码支付，或在官方 App/小程序提前缴费后在离场宽限时限内离场（业务参数）；不做车牌绑定无感支付」；
 * L1433「无牌车在入口扫码领取临时码、出口凭码缴费」；L1447「客人在官方 App/小程序缴费」；L1445「停车费收入归城市项目公司」）。
 * 按车牌或临时码查在场车辆、按本平台下发的同一套规则试算应缴，经统一支付意向收款，收款主体为本项目唯一有效的城市项目公司；
 * 付款成功后给出离场宽限截止，供停车系统按下发的缴费记录放行。不保存车牌与账户的代扣绑定。
 * 第 886、1186 条（BSM:1437「停车费只能用停车抵免券抵扣」；规矩 100「一次停车按张数累加抵扣时长，每张券各自记抵了几小时」）：赠券按次，从入场免到免费截止，
 * 兑换、购买的券再从那一刻（没用赠券就从入场）按合计时长接着抵；用几张由系统取「能用的全用上」那个最低价所需的最少张数，客人可以少用。合计抵掉小时按实际少收的钱折回（整次停车累计不抵免应缴与累计实缴
 * 之差，不足一小时按一小时）；下单即占用券，抵到 0 元的直接记已缴，付款成功才算用掉，续缴按整次停车累计重算。
 * 同一次停车先付成的算数，之后又付成的、或所用的券已换到别的车的，登记原路待退，不计已缴（第 868 条、BSM:1099）。
 */
@Service
public class ParkingCustomerService {

    private final JdbcTemplate jdbc;
    private final ParkingService parking;
    private final ParkingVoucherService vouchers;
    private final FinanceService finance;
    private final JdbcSettlementTransactionRepository settlement;
    private final IdempotencyService idempotency;
    private final AuditEventService audit;
    private final TerminalSwitchGuard terminalSwitch;

    public ParkingCustomerService(JdbcTemplate jdbc, ParkingService parking, ParkingVoucherService vouchers, FinanceService finance,
            JdbcSettlementTransactionRepository settlement, IdempotencyService idempotency, AuditEventService audit, TerminalSwitchGuard terminalSwitch) {
        this.jdbc = jdbc;
        this.parking = parking;
        this.vouchers = vouchers;
        this.finance = finance;
        this.settlement = settlement;
        this.idempotency = idempotency;
        this.audit = audit;
        this.terminalSwitch = terminalSwitch;
    }

    /** 查在场车辆：入场时间、停车费（抵免前与抵免后）、用几张停车抵免券与能用几张、平台已收、应缴与离场宽限截止。 */
    public Map<String, Object> lookup(String customerId, String projectId, String plateNo, String tempCode, Integer voucherCount) {
        String project = requireText(projectId, "project_id");
        // PGM 第 744 行「前端隐藏只是辅助，后端接口必须独立校验」：按综合体的客人端终端开关以 project_id 所指项目在服务端判（不取 X-Project-Id）。
        terminalSwitch.checkTerminalEnabledAtProject(project);
        String plate = trimToNull(plateNo) == null ? null : ParkingService.plate(plateNo);
        String temp = trimToNull(tempCode);
        if (plate == null && temp == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请填写车牌或临时码");
        }
        String sessionId = jdbc.query("""
                SELECT id FROM parking_sessions WHERE project_id=? AND status='in_lot'
                   AND ((?::text IS NOT NULL AND plate_no=?) OR (?::text IS NOT NULL AND temp_code=?))
                 ORDER BY entered_at DESC LIMIT 1""", (rs, n) -> rs.getString(1), project, plate, plate, temp, temp)
                .stream().findFirst().orElseThrow(() -> ApiException.notFound("PARKING_SESSION_NOT_FOUND", "未找到在场车辆"));
        return quote(sessionId, Instant.now(), customerId, voucherCount).view();
    }

    /** 客人端：本项目停车抵免券规则、可用张数与自己买的券。 */
    public Map<String, Object> vouchers(String customerId, String projectId) {
        String project = requireText(projectId, "project_id");
        // PGM 第 744 行：按 project_id 所指项目在服务端判按综合体的客人端开关（与查费同口径）。
        terminalSwitch.checkTerminalEnabledAtProject(project);
        return vouchers.customerView(customerId, project);
    }

    /** 下单：锁停车记录，按应缴拉起支付意向；离场宽限内已缴的不能再下单。先问渠道这次停车的旧单：已付成的当场入账并返回那笔，没付成的留着。 */
    @Transactional
    public Map<String, Object> pay(String customerId, ParkingRequests.CustomerPayment r) {
        String key = r == null ? null : r.idempotencyKey();
        try {
            if (r == null) {
                throw ApiException.badRequest("VALIDATION_FAILED", "请选择停车记录");
            }
            // PGM 第 744 行「前端隐藏只是辅助，后端接口必须独立校验」：按综合体的客人端终端开关以停车记录所属项目在服务端判（不取 X-Project-Id），先于幂等。
            String requestedSession = trimToNull(r.parkingSessionId());
            if (requestedSession != null) {
                terminalSwitch.checkTerminalEnabledAtProject(jdbc.query("SELECT project_id FROM parking_sessions WHERE id=?",
                        (rs, n) -> rs.getString(1), requestedSession).stream().findFirst().orElse(null));
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> out = idempotency.execute("parkingCustomerPay:" + customerId, key, r, () -> {
                String sessionId = requireText(r.parkingSessionId(), "parking_session_id");
                Map<String, Object> s = jdbc.queryForList("SELECT project_id, status FROM parking_sessions WHERE id=? FOR UPDATE", sessionId)
                        .stream().findFirst().orElseThrow(() -> ApiException.notFound("PARKING_SESSION_NOT_FOUND", "未找到在场车辆"));
                if (!"in_lot".equals(s.get("status"))) {
                    throw ApiException.conflict("PARKING_SESSION_EXITED", "车辆已出场");
                }
                String project = (String) s.get("project_id");
                List<String> companies = settlement.findProjectCompanies(project);
                if (companies.size() != 1) {
                    throw ApiException.conflict("CITY_PROJECT_COMPANY_MISSING", "该项目须有且仅有一家有效的城市项目公司收取停车费");
                }
                for (Map<String, Object> old : jdbc.queryForList("SELECT id, payment_intent_id FROM parking_payments WHERE session_id=? AND customer_id=?"
                        + " AND status='pending' ORDER BY created_at, id", sessionId, customerId)) {
                    if (finance.gatewayReportsPaid((String) old.get("payment_intent_id"))) {
                        return settle((String) old.get("id"));
                    }
                }
                Instant now = Instant.now();
                String id = "ppay_" + UUID.randomUUID();
                Quoted q = quote(sessionId, now, customerId, r.voucherCount());
                if (q.view().get("grace_until") != null && Instant.parse((String) q.view().get("grace_until")).isAfter(now)) {
                    throw ApiException.conflict("PARKING_ALREADY_PAID", "已缴费，请在离场宽限时限内离场");
                }
                long due = ((Number) q.view().get("due_cent")).longValue();
                if (due <= 0 && !Boolean.TRUE.equals(q.view().get("new_voucher_included"))) {
                    throw ApiException.conflict("PARKING_NO_FEE_DUE", "当前无需缴费");
                }
                vouchers.reserve(sessionId, id, q.vouchers());
                // 抵到 0 元：直接记已缴（无支付意向），停车系统按缴费记录放行。
                PaymentIntentRecord intent = due == 0 ? null : finance.createPaymentIntent(new PaymentIntentRequest("parking_" + id, null, List.of(),
                        "parking_fee", id, due, "CNY", "wechat"));
                int count = q.vouchers().size();
                // 用赠券抵到 0 元的，免费截止前都不用再缴。
                Timestamp freeUntil = q.freeUntil() == null ? null : Timestamp.from(q.freeUntil());
                Timestamp grace = intent == null ? graceUntil(project, now) : null;
                if (grace != null && freeUntil != null && freeUntil.after(grace)) {
                    grace = freeUntil;
                }
                // 建单时刻与付成时刻同取本机时钟，判「建单之后已有别的单付成」才比得准。
                jdbc.update("""
                        INSERT INTO parking_payments (id, project_id, session_id, customer_id, amount_cent, payment_intent_id, status, paid_at, grace_until,
                            receiver_entity_id, idempotency_key, voucher_count, credit_minutes, credit_offset_hours, free_until, gift_offset_hours, created_at)
                        VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""", id, project, sessionId, customerId, due, intent == null ? null : intent.id(),
                        intent == null ? "paid" : "pending", intent == null ? Timestamp.from(now) : null, grace,
                        companies.getFirst(), key, count, count == 0 ? 0 : q.view().get("credit_minutes"),
                        count == 0 ? null : q.view().get("credit_offset_hours"), freeUntil, freeUntil == null ? null : q.giftHours(), Timestamp.from(now));
                audit.recordSuccess(intent == null ? "parking.payment_paid" : "parking.payment_created", "not_applicable", "parking_payment", id, null, key,
                        Map.of("session_id", sessionId, "amount_cent", due, "voucher_count", count, "receiver_entity_id", companies.getFirst()));
                if (intent == null) {
                    vouchers.use(project, sessionId, id, count, ((Number) q.view().get("credit_offset_hours")).longValue(), q.giftHours(),
                            companies.getFirst(), now);
                    return payment(id);
                }
                Map<String, Object> view = payment(id);
                view.put("payment_url", intent.paymentUrl());
                // ROOT-03-R18：App/小程序拉起参数（渠道按付款端签发、原样透传；渠道未配置时为空）。
                view.put("launch", intent.launch());
                return view;
            }, Map.class);
            return out;
        } catch (RuntimeException error) {
            recordFailure("parking.payment_create_failed", r == null ? null : r.parkingSessionId(), key, error);
            throw error;
        }
    }

    /** 确认：支付意向经渠道核验成功才记已缴，离场宽限截止＝缴费时刻＋本项目离场宽限时限；重复确认返回原结果。 */
    @Transactional
    public Map<String, Object> confirm(String customerId, String paymentId) {
        try {
            String project = jdbc.queryForList("SELECT project_id FROM parking_payments WHERE id=? AND customer_id=?", String.class,
                            requireText(paymentId, "payment_id"), customerId).stream().findFirst()
                    .orElseThrow(() -> ApiException.notFound("PARKING_PAYMENT_NOT_FOUND", "缴费记录不存在"));
            // PGM 第 744 行：按综合体的客人端终端开关以缴费单所属项目在服务端判（不取 X-Project-Id），先于「重复确认返回原结果」。
            terminalSwitch.checkTerminalEnabledAtProject(project);
            return settle(paymentId);
        } catch (RuntimeException error) {
            recordFailure("parking.payment_confirm_failed", paymentId, paymentId, error);
            throw error;
        }
    }

    /**
     * 付款成功的唯一内核（客人确认、结算作业、重新下单时查到旧单已付成共用）。先锁停车记录再锁缴费单，与下单同一先后。
     * 这笔不算数的（建单之后这次停车已有别的单付成，或所用的券已换到别的车、已退款）登记原路待退并置退款中，照常返回——报错会把退款登记一起回滚。
     */
    private Map<String, Object> settle(String paymentId) {
        String sessionId = jdbc.queryForObject("SELECT session_id FROM parking_payments WHERE id=?", String.class, paymentId);
        jdbc.queryForList("SELECT 1 FROM parking_sessions WHERE id=? FOR UPDATE", sessionId);
        Map<String, Object> p = jdbc.queryForMap("SELECT * FROM parking_payments WHERE id=? FOR UPDATE", paymentId);
        if (!"pending".equals(p.get("status"))) {
            return payment(paymentId);
        }
        PaymentIntentRecord intent = finance.confirmOnlinePaymentIntent((String) p.get("payment_intent_id"), null, null);
        Instant now = Instant.now();
        String project = (String) p.get("project_id");
        int count = ((Number) p.get("voucher_count")).intValue();
        boolean paidByAnother = jdbc.queryForObject("SELECT count(*) FROM parking_payments WHERE session_id=? AND status='paid' AND paid_at>?",
                Integer.class, sessionId, p.get("created_at")) > 0;
        if (paidByAnother || vouchers.held(sessionId) < count) {
            String reason = paidByAnother ? "这次停车已有另一笔付成" : "所用停车抵免券已换到别的车或已退款";
            String refundId = finance.recordRejectedTicketPaymentRefund("parking_refund", paymentId, intent.amountCent(), intent.channel(),
                    intent.gatewayRef(), null, null, project, reason + "，这笔付款没有用于本次停车，原路退回");
            jdbc.update("UPDATE parking_payments SET status='refunding' WHERE id=?", paymentId);
            vouchers.release(paymentId);
            audit.recordSuccess("parking.payment_refund_requested", "not_applicable", "parking_payment", paymentId, null, paymentId,
                    Map.of("session_id", sessionId, "amount_cent", intent.amountCent(), "refund_id", refundId, "reason", reason));
            return payment(paymentId);
        }
        jdbc.update("UPDATE parking_payments SET status='paid', paid_at=?, grace_until=? WHERE id=?", Timestamp.from(now), graceUntil(project, now), paymentId);
        vouchers.use(project, sessionId, paymentId, count, count == 0 ? 0 : ((Number) p.get("credit_offset_hours")).longValue(),
                p.get("gift_offset_hours") instanceof Number gift ? gift.longValue() : 0, (String) p.get("receiver_entity_id"), now);
        audit.recordSuccess("parking.payment_paid", "not_applicable", "parking_payment", paymentId, null, paymentId,
                Map.of("amount_cent", p.get("amount_cent"), "receiver_entity_id", p.get("receiver_entity_id")));
        return payment(paymentId);
    }

    /**
     * 车辆出场：赠券抵掉的小时算到离场那一刻，酒吧按它承担（第十二批操作员裁决补充第 4 条「实际抵掉小时数×每小时内部价」）。
     * 没用赠券的不读停车参数，免得没配参数的综合体出场回写不成。
     */
    void exited(String sessionId, Instant exitedAt) {
        vouchers.usedGift(sessionId).ifPresent(gift -> vouchers.recountGift(gift, sessionId, quote(sessionId, exitedAt, null, null).giftHours()));
    }

    private Timestamp graceUntil(String project, Instant paidAt) {
        return Timestamp.from(paidAt.plus(Duration.ofMinutes(parking.requirePolicy(project).exitGraceMinutes())));
    }

    /** 试算结果：vouchers＝这个价要用的券（按先后），freeUntil＝其中赠券的免费截止（没有为空），giftHours＝抵掉小时里归赠券的。 */
    private record Quoted(Map<String, Object> view, List<String> vouchers, Instant freeUntil, long giftHours) {}

    /** voucherCount 为空＝系统自动；给了几张就只在前几张里取最少张数，少于已用在本次停车上的按已用的算。 */
    private Quoted quote(String sessionId, Instant now, String customerId, Integer voucherCount) {
        if (voucherCount != null && voucherCount < 0) {
            throw ApiException.badRequest("VALIDATION_FAILED", "停车抵免券张数不能小于 0");
        }
        Map<String, Object> s = jdbc.queryForMap("""
                SELECT s.id, s.project_id, s.plate_no, s.temp_code, s.entered_at, s.vehicle_kind,
                       COALESCE((SELECT sum(p.amount_cent) FROM parking_payments p WHERE p.session_id=s.id AND p.status='paid'), 0) AS paid_cent,
                       (SELECT max(p.grace_until) FROM parking_payments p WHERE p.session_id=s.id AND p.status='paid') AS grace_until
                  FROM parking_sessions s WHERE s.id=?""", sessionId);
        String project = (String) s.get("project_id");
        ParkingService.Policy policy = parking.requirePolicy(project);
        Instant entered = ((Timestamp) s.get("entered_at")).toInstant();
        List<ParkingVoucherService.Usable> usable = vouchers.usable(customerId, project, sessionId, entered);
        int usedHere = (int) usable.stream().filter(ParkingVoucherService.Usable::usedHere).count();
        int limit = voucherCount == null ? usable.size() : Math.max(voucherCount, usedHere);
        if (limit > usable.size()) {
            throw ParkingVoucherService.unavailable("可用的停车抵免券不够 " + voucherCount + " 张，请重新查费");
        }
        // 停车系统按下发的员工车牌认定为员工车辆的，按本项目员工优惠（万分比减免，10000＝免费）。
        // 第 1260 条（BSM:1438「商户月租车位按合同约定、按月出账，账单类型为「车位月租」」）：停车系统标为月租的不收临停费。
        LongUnaryOperator discounted = cent -> "monthly".equals(s.get("vehicle_kind")) ? 0
                : "staff".equals(s.get("vehicle_kind")) ? cent - MoneyRounding.bpsOf(cent, policy.staffDiscountBp()) : cent;
        BiFunction<Instant, Integer, ParkingFeeCalculator.Quote> price = (freeUntil, minutes) -> ParkingFeeCalculator.quote(entered, now,
                (int) policy.freeMinutes(), policy.hourlyRateCent(), policy.dailyCapCent(), freeUntil, minutes);
        IntFunction<ParkingFeeCalculator.Quote> withVouchers = n -> price.apply(freeUntil(usable, n), minutes(usable, n));
        long paid = ((Number) s.get("paid_cent")).longValue();
        // 用几张：能用的全用上那个最低价所需的最少张数；已缴的不倒退，多余的券不动。
        long lowest = Math.max(discounted.applyAsLong(withVouchers.apply(limit).netFeeCent()), paid);
        int count = 0;
        ParkingFeeCalculator.Quote q = withVouchers.apply(0);
        while (Math.max(discounted.applyAsLong(q.netFeeCent()), paid) > lowest) {
            q = withVouchers.apply(++count);
        }
        long gross = discounted.applyAsLong(q.grossFeeCent());
        long fee = discounted.applyAsLong(q.netFeeCent());
        // 按实际少收的钱算：整次停车累计不抵免应缴与累计实缴（已缴＋本次应缴）之差折回小时，已缴部分没有少收。
        long offsetHours = ParkingFeeCalculator.offsetHours(gross - Math.max(fee, paid), policy.hourlyRateCent(), q.offsetHours());
        // 赠券先抵：只算赠券时少收的归赠券，其余归时长券。
        Instant freeUntil = freeUntil(usable, count);
        ParkingFeeCalculator.Quote giftOnly = price.apply(freeUntil, 0);
        long giftHours = ParkingFeeCalculator.offsetHours(gross - Math.max(discounted.applyAsLong(giftOnly.netFeeCent()), paid), policy.hourlyRateCent(),
                giftOnly.offsetHours());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("parking_session_id", s.get("id"));
        out.put("project_id", s.get("project_id"));
        out.put("plate_no", s.get("plate_no"));
        out.put("temp_code", s.get("temp_code"));
        out.put("entered_at", entered.toString());
        out.put("gross_fee_cent", gross);
        out.put("fee_cent", fee);
        out.put("voucher_count", count);
        out.put("voucher_available_count", usable.size());
        out.put("credit_minutes", minutes(usable, count));
        out.put("credit_offset_hours", offsetHours);
        out.put("free_until", freeUntil == null ? null : freeUntil.toString());
        out.put("new_voucher_included", count > usedHere);
        out.put("paid_cent", paid);
        out.put("due_cent", Math.max(0, fee - paid));
        out.put("grace_until", s.get("grace_until") instanceof Timestamp t ? t.toInstant().toString() : null);
        return new Quoted(out, usable.stream().limit(count).map(ParkingVoucherService.Usable::id).toList(), freeUntil, giftHours);
    }

    /** 前 count 张里赠券最晚的免费截止。 */
    private static Instant freeUntil(List<ParkingVoucherService.Usable> usable, int count) {
        return usable.stream().limit(count).map(ParkingVoucherService.Usable::freeUntil).filter(Objects::nonNull).max(Comparator.naturalOrder()).orElse(null);
    }

    private static int minutes(List<ParkingVoucherService.Usable> usable, int count) {
        return usable.stream().limit(count).mapToInt(ParkingVoucherService.Usable::creditMinutes).sum();
    }

    private Map<String, Object> payment(String id) {
        return ParkingVendorService.iso(jdbc.queryForMap("""
                SELECT id, session_id AS parking_session_id, amount_cent, payment_intent_id, status, paid_at, grace_until, receiver_entity_id,
                       voucher_count, credit_offset_hours
                  FROM parking_payments WHERE id=?""", id));
    }

    private void recordFailure(String event, String id, String key, RuntimeException error) {
        try {
            audit.recordFailure(event, "not_applicable", "parking_payment", id == null ? "unknown" : id, null, key,
                    error instanceof ApiException api ? api.code() : error.getClass().getSimpleName());
        } catch (RuntimeException auditError) {
            error.addSuppressed(auditError);
        }
    }
}
