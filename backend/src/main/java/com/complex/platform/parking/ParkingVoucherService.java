package com.complex.platform.parking;

// 文件版本：V0.02

import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.access.AuditDataWindow;
import com.complex.platform.bar.BarRepository;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.common.money.MoneyRounding;
import com.complex.platform.customer.CustomerRecord;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.customer.ParkingRedemptionItems;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.finance.FinanceService;
import com.complex.platform.settlement.JdbcSettlementTransactionRepository;
import com.complex.platform.voucher.ParkingVoucherDefinitions;
import com.complex.platform.voucher.ParkingVoucherPort;
import com.complex.platform.voucher.VoucherInstanceRecord;
import com.complex.platform.voucher.VoucherRepository;
import com.complex.platform.voucher.VoucherService;
import com.complex.platform.voucher.VoucherSettlementPrice;
import com.complex.platform.voucher.VoucherStateMachine;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 第 886 条停车抵免券（BSM:1437「停车费只能用停车抵免券抵扣，不按当天消费金额判断」「同一张券只能用一次」；规矩 100「一次停车按张数累加抵扣时长，
 * 每张券各自记抵了几小时、各自结算」）：开台赠券、兑换券登记锁价、选券、占用、算用掉与退回；花钱购买见 {@link ParkingVoucherOrderService}。
 * 券的状态在统一券台账，停车一侧的事实在附表 parking_vouchers。
 * 占用、算用掉都由 {@link ParkingCustomerService} 在已锁停车记录的事务里调用；锁的先后固定为停车记录→缴费单→券。
 */
@Service
public class ParkingVoucherService implements ParkingVoucherPort {

    /** 这次停车能用的一张券：赠券按次，freeUntil＝免费截止、分钟为 0；兑换、购买的券按分钟，freeUntil 为空。usedHere＝已用在这次停车上，续缴时接着算。 */
    record Usable(String id, int creditMinutes, Instant freeUntil, boolean usedHere) {}

    private static final String FROM = " FROM parking_vouchers v JOIN voucher_instances i ON i.id=v.voucher_instance_id";
    /** 先后由系统定，客人不挑：已用在本次停车上的在前，其余到期早的先用，再按发出先后。 */
    private static final String ORDER = " ORDER BY (v.used_session_id IS NULL), i.expires_at NULLS LAST, i.issued_at, i.id";
    /**
     * 本次停车占着的券：指向本次停车缴费单的（付成或退回时指针即清，所以只会是没付的），加上已用在本次停车上的，不分是谁的。
     * 算用掉时先取指向本单的。
     */
    private static final String HELD = " WHERE (v.used_session_id=? OR v.pending_payment_id IN (SELECT p.id FROM parking_payments p WHERE p.session_id=?))";

    /** 商户（别名 m）在某营业日生效的合同主体：换过主体的，旧绑定在它收尾那天之前仍算；没有绑定取商户自己的合同主体。 */
    private static final String BEARER = "COALESCE((SELECT x.contract_entity_id FROM business_entity_bindings x WHERE x.merchant_id=m.id"
            + " AND x.effective_from<=? AND (x.effective_to>=? OR (x.status='active' AND x.effective_to IS NULL))"
            + " ORDER BY x.created_at DESC LIMIT 1), m.contract_entity_id)";

    private final JdbcTemplate jdbc;
    private final ParkingService parking;
    private final BusinessDayResolver businessDays;
    private final VoucherRepository vouchers;
    private final ParkingVoucherSettlement settlement;
    private final FinanceService finance;
    private final AuditEventService audit;
    private final VoucherService issuer;
    private final VoucherSettlementPrice lockedPrices;
    private final JdbcSettlementTransactionRepository companies;
    private final BarRepository bars;
    private final CustomerRepository customers;

    public ParkingVoucherService(JdbcTemplate jdbc, ParkingService parking, BusinessDayResolver businessDays, VoucherRepository vouchers,
            ParkingVoucherSettlement settlement, FinanceService finance, AuditEventService audit, VoucherService issuer,
            VoucherSettlementPrice lockedPrices, JdbcSettlementTransactionRepository companies, BarRepository bars, CustomerRepository customers) {
        this.jdbc = jdbc;
        this.parking = parking;
        this.businessDays = businessDays;
        this.vouchers = vouchers;
        this.settlement = settlement;
        this.finance = finance;
        this.audit = audit;
        this.issuer = issuer;
        this.lockedPrices = lockedPrices;
        this.companies = companies;
        this.bars = bars;
        this.customers = customers;
    }

    // ============ 发券 ============

    /**
     * 开台赠券（BSM:1437「当天的卡座预订人达到最低消费、开台成功后在当场次获赠一张。被邀请人不获赠」「获赠券按次数抵扣……赠送时间后满 24 小时车辆仍未入场的，这张券作废。
     * 获赠券的成本由该卡座所属酒吧承担」）：开台写下会话后、客人点「我是订台人」归名后各调一次，都在原事务里；24 小时从真正赠出的那一刻数，当场次过完了不再补赠。
     * 收券人只看订台，没挂客人账号的按留存手机号找会员，还找不到就不赠。每张订台、每位客人每家酒吧每个场次至多一张。停车参数没配齐不赠也不挡开台，留痕写明原因。
     */
    public void giftReservationHolder(String reservationId) {
        // 先锁订台行再读会话：开台与归名同时到时，后一方看得到前一方写下的客人或会话，不会两边都漏。
        List<String> seats = jdbc.query("SELECT r.customer_id FROM bar_reservations r JOIN bar_tables t ON t.id=r.table_id"
                + " WHERE r.id=? AND t.table_type IN ('card_seat','vip') FOR UPDATE OF r", (rs, n) -> rs.getString(1), reservationId);
        List<Map<String, Object>> opened = seats.isEmpty() ? List.of() : jdbc.queryForList("SELECT bar_id, business_date FROM bar_table_sessions"
                + " WHERE reservation_id=? ORDER BY created_at DESC, id LIMIT 1", reservationId);
        if (opened.isEmpty()) {
            return;
        }
        String bar = (String) opened.getFirst().get("bar_id");
        LocalDate day = ((java.sql.Date) opened.getFirst().get("business_date")).toLocalDate();
        Instant now = Instant.now();
        String booked = trimToNull(seats.getFirst());
        String holder = booked != null ? booked
                : bars.findReservationCustomerPhone(reservationId).flatMap(customers::findCustomerByPhone).map(CustomerRecord::id).orElse(null);
        if (holder == null || !businessDays.end(null, bar, day).isAfter(now)) {
            return;
        }
        // 同一位客人同场次两张卡座同时开台也只赠一张。
        jdbc.queryForList("SELECT pg_advisory_xact_lock(hashtextextended(?,0))", "parking-gift:" + bar + ":" + holder + ":" + day);
        if (jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM parking_vouchers WHERE reservation_id=? OR (customer_id=? AND bar_id=? AND business_date=?))",
                Boolean.class, reservationId, holder, bar, day)) {
            return;
        }
        String project = businessDays.projectOfMerchant(bar);
        try {
            parking.requirePolicy(project);
        } catch (ApiException notConfigured) {
            audit.recordSuccess("parking.voucher.gift_skipped", "not_applicable", "bar_reservation", reservationId, null, reservationId,
                    Map.of("bar_id", bar, "customer_id", holder, "reason", notConfigured.getMessage()));
            return;
        }
        Instant until = now.plus(Duration.ofDays(1));
        String id = "vi_pg_" + UUID.nameUUIDFromBytes(reservationId.getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
        issuer.issueParkingVoucher(ParkingVoucherDefinitions.id(project), holder, "parking_open_gift", reservationId, id, until, now);
        jdbc.update("INSERT INTO parking_vouchers (voucher_instance_id, project_id, customer_id, bar_id, reservation_id, business_date,"
                + " entered_from, entered_until, bearer_entity_id) SELECT ?,?,?,m.id,?,?,?,?," + BEARER + " FROM merchants m WHERE m.id=?",
                id, project, holder, reservationId, day, Timestamp.from(businessDays.start(null, bar, day)), Timestamp.from(until), day, day, bar);
        audit.recordSuccess("parking.voucher.gifted", "not_applicable", "parking_voucher", id, null, reservationId,
                Map.of("reservation_id", reservationId, "bar_id", bar, "customer_id", holder));
    }

    /**
     * 积分兑换券（BSM:825「发券时扣积分、锁定项目和全部价格及规则版本」）：结算额＝抵扣时长×每小时内部价，四舍五入到分。缺唯一的收款公司或每小时价就抛错，
     * 兑换整笔不成立、不扣积分。
     */
    @Override
    public void registerRedeemed(VoucherInstanceRecord voucher, String catalogItemId) {
        String project = jdbc.queryForObject("SELECT project_id FROM customer_redemption_catalog_items WHERE id=?", String.class, catalogItemId);
        long minutes = parking.requirePolicy(project).creditMinutes();
        ParkingVoucherSettlement.HourPrice price = settlement.hourPrice(projectCompany(project));
        if (register(voucher, project, minutes)) {
            lockedPrices.lockParking(voucher.id(), MoneyRounding.prorate(price.priceCent(), minutes, 60), price.entryId(),
                    businessDays.businessDate(project, null, voucher.issuedAt()), voucher.issuedAt());
        }
    }

    /** 兑换券、购买券登记附表：归哪个综合体、抵多少分钟；已登记过返回 false。 */
    boolean register(VoucherInstanceRecord voucher, String project, long minutes) {
        return jdbc.update("INSERT INTO parking_vouchers (voucher_instance_id, project_id, customer_id, credit_minutes) VALUES (?,?,?,?)"
                + " ON CONFLICT DO NOTHING", voucher.id(), project, voucher.customerId(), minutes) == 1;
    }

    /** 收停车费与卖券款的公司（BSM:1445、1437）：该项目唯一有效的城市项目公司。 */
    String projectCompany(String project) {
        List<String> found = companies.findProjectCompanies(project);
        if (found.size() != 1) {
            throw ApiException.conflict("CITY_PROJECT_COMPANY_MISSING", "该项目须有且仅有一家有效的城市项目公司收取停车费");
        }
        return found.getFirst();
    }

    // ============ 缴费用券 ============

    /**
     * 已用在本次停车上的，加上本人在本项目没用的；赠券只看入场时刻，须在开台营业日起、赠送后满 24 小时前——车已在场的，赠送满 24 小时后查费照样能用
     * （BSM:1437「到时间还没离场的，从那一刻起正常收费」）。被本人另一笔没付的缴费占着的也算。
     */
    List<Usable> usable(String customerId, String projectId, String sessionId, Instant enteredAt) {
        Timestamp entered = Timestamp.from(enteredAt);
        return jdbc.query("SELECT i.id, v.credit_minutes, CASE WHEN v.bar_id IS NOT NULL THEN LEAST(v.entered_until, ?) END,"
                + " v.used_session_id IS NOT NULL" + FROM + """
                \s WHERE v.used_session_id=? OR (v.used_session_id IS NULL AND v.customer_id=? AND v.project_id=? AND i.status='issued'
                   AND (v.bar_id IS NULL OR (v.entered_from<=? AND v.entered_until>?)))""" + ORDER,
                (rs, n) -> new Usable(rs.getString(1), rs.getInt(2), rs.getTimestamp(3) == null ? null : rs.getTimestamp(3).toInstant(), rs.getBoolean(4)),
                Timestamp.from(enteredAt.plus(Duration.ofDays(1))), sessionId, customerId, projectId, entered, entered);
    }

    /** 把选中的券都指向这张缴费单；有一张用不了就整笔不成，不悄悄改价。 */
    void reserve(String sessionId, String paymentId, List<String> selected) {
        if (selected.isEmpty()) {
            return;
        }
        String in = " WHERE v.voucher_instance_id IN (" + String.join(",", Collections.nCopies(selected.size(), "?")) + ")";
        jdbc.queryForList("SELECT 1 FROM parking_vouchers v" + in + " ORDER BY v.voucher_instance_id FOR UPDATE", selected.toArray());
        // 锁到之后另起一句再读：等锁期间券可能已被用掉、作废或改指别的车。
        List<Object> args = new ArrayList<>(List.of(sessionId));
        args.addAll(selected);
        args.add(sessionId);
        List<String> otherCarIntents = jdbc.queryForList("SELECT p.payment_intent_id" + FROM
                + " LEFT JOIN parking_payments p ON p.id=v.pending_payment_id AND p.status='pending' AND p.session_id<>?" + in
                + " AND (v.used_session_id=? OR (v.used_session_id IS NULL AND i.status='issued'))", String.class, args.toArray());
        if (otherCarIntents.size() < selected.size()) {
            throw unavailable("停车抵免券刚有变动，请重新查费");
        }
        if (otherCarIntents.stream().filter(Objects::nonNull).distinct().anyMatch(finance::gatewayReportsPaid)) {
            throw unavailable("这张券刚用在另一辆车的缴费上，请重新查费");
        }
        args = new ArrayList<>(List.of(paymentId));
        args.addAll(selected);
        jdbc.update("UPDATE parking_vouchers v SET pending_payment_id=?, updated_at=now()" + in, args.toArray());
    }

    static ApiException unavailable(String message) {
        return ApiException.conflict("PARKING_VOUCHER_UNAVAILABLE", message);
    }

    /** 本次停车占着几张；后台作废、随注销清掉的仍计（缴费照常成立），换到别的车、客人已退款的不在内。 */
    int held(String sessionId) {
        jdbc.queryForList("SELECT 1 FROM parking_vouchers v" + HELD + " ORDER BY v.voucher_instance_id FOR UPDATE", sessionId, sessionId);
        return jdbc.queryForObject("SELECT count(*) FROM parking_vouchers v" + HELD, Integer.class, sessionId, sessionId);
    }

    /** 缴费单不算数时放开指向它的券。 */
    void release(String paymentId) {
        jdbc.update("UPDATE parking_vouchers SET pending_payment_id=NULL, updated_at=now() WHERE pending_payment_id=?", paymentId);
    }

    /**
     * 付款成功或抵到 0 元：本次停车占着的券取前 count 张算用掉（指向本单的先取，旧单或别的客人没付的单占着的在后）；其余退回未用。合计抵掉小时 hours
     * 里 giftHours 归赠券、全记在第一张上，其余由时长券逐张记满自己的小时数、最后一张记剩下的（封顶时后面的可能记 0，少了它客人要多付，仍算用掉）。
     * 中途作废的照占它那一份、不记在券上；已结算的不再改。
     */
    void use(String projectId, String sessionId, String paymentId, int count, long hours, long giftHours, String receiverEntityId, Instant at) {
        List<Map<String, Object>> held = jdbc.queryForList("SELECT i.id, v.credit_minutes, v.used_session_id, v.bar_id, v.settled_at, v.offset_hours" + FROM
                + HELD + " ORDER BY (v.used_session_id IS NULL), (v.pending_payment_id IS DISTINCT FROM ?), i.expires_at NULLS LAST, i.issued_at, i.id",
                sessionId, sessionId, paymentId);
        int lastTimed = -1;
        for (int n = 0; n < Math.min(count, held.size()); n++) {
            lastTimed = held.get(n).get("bar_id") == null ? n : lastTimed;
        }
        long giftLeft = giftHours;
        long timedLeft = hours - giftHours;
        for (int n = 0; n < held.size(); n++) {
            Map<String, Object> v = held.get(n);
            String id = (String) v.get("id");
            boolean used = v.get("used_session_id") != null;
            boolean settled = v.get("settled_at") != null;
            if (n >= count) {
                if (used && !settled && vouchers.updateInstanceStatus(id, VoucherStateMachine.REDEEMED, VoucherStateMachine.ISSUED, at, null) == 1) {
                    jdbc.update("""
                            UPDATE parking_vouchers SET used_session_id=NULL, used_at=NULL, offset_hours=NULL, receiver_entity_id=NULL, cost_month=NULL,
                                   hour_price_cent=NULL, price_entry_id=NULL, settlement_cent=NULL WHERE voucher_instance_id=?""", id);
                    record("parking.voucher.restored", id, paymentId, sessionId, 0);
                }
                continue;
            }
            boolean gift = v.get("bar_id") != null;
            long own = settled ? ((Number) v.get("offset_hours")).longValue() : gift ? giftLeft
                    : n == lastTimed ? timedLeft : Math.min(timedLeft, (((Number) v.get("credit_minutes")).longValue() + 59) / 60);
            if (gift) {
                giftLeft = Math.max(0, giftLeft - own);
            } else {
                timedLeft = Math.max(0, timedLeft - own);
            }
            if (settled || !used && vouchers.updateInstanceStatus(id, VoucherStateMachine.ISSUED, VoucherStateMachine.REDEEMED, at, null) == 0) {
                continue;
            }
            // 只有赠券按实际抵掉的小时与每小时内部价结；缺价留空，不挡客人缴费。
            ParkingVoucherSettlement.HourPrice price = gift ? settlement.findHourPrice(receiverEntityId).orElse(null) : null;
            Long priceCent = price == null ? null : price.priceCent();
            jdbc.update("""
                    UPDATE parking_vouchers SET used_session_id=?, used_at=COALESCE(used_at, ?), offset_hours=?, receiver_entity_id=COALESCE(receiver_entity_id, ?),
                           hour_price_cent=COALESCE(hour_price_cent, ?), price_entry_id=COALESCE(price_entry_id, ?),
                           settlement_cent=? * COALESCE(hour_price_cent, ?), cost_month=COALESCE(cost_month, ?) WHERE voucher_instance_id=?""",
                    sessionId, Timestamp.from(at), own, receiverEntityId, priceCent, price == null ? null : price.entryId(), own, priceCent,
                    gift ? businessDays.businessDate(projectId, null, at).withDayOfMonth(1) : null, id);
            record("parking.voucher.used", id, paymentId, sessionId, own);
        }
        jdbc.update("UPDATE parking_vouchers v SET pending_payment_id=NULL, updated_at=now()" + HELD, sessionId, sessionId);
    }

    /** 这次停车用掉的赠券；有几张时小时都记在先用的那张上，只看它。 */
    Optional<String> usedGift(String sessionId) {
        return jdbc.queryForList("SELECT i.id" + FROM + " WHERE v.used_session_id=? AND v.bar_id IS NOT NULL" + ORDER + " LIMIT 1", String.class, sessionId)
                .stream().findFirst();
    }

    /** 出场时改记赠券抵掉的小时，结算额照用掉时记下的每小时价（没记价的留空等月结补取）；留痕记在这次停车最后一笔已缴的缴费单上。 */
    void recountGift(String voucherId, String sessionId, long hours) {
        if (jdbc.update("UPDATE parking_vouchers SET offset_hours=?, settlement_cent=?*hour_price_cent, updated_at=now() WHERE voucher_instance_id=?"
                + " AND settled_at IS NULL AND offset_hours<>?", hours, hours, voucherId, hours) == 1) {
            record("parking.voucher.used", voucherId, jdbc.queryForObject("SELECT id FROM parking_payments WHERE session_id=? AND status='paid'"
                    + " ORDER BY paid_at DESC, id LIMIT 1", String.class, sessionId), sessionId, hours);
        }
    }

    private void record(String event, String voucherId, String paymentId, String sessionId, long hours) {
        audit.recordSuccess(event, "not_applicable", "parking_voucher", voucherId, null, paymentId,
                Map.of("payment_id", paymentId, "session_id", sessionId, "offset_hours", hours));
    }

    // ============ 查看 ============

    /** 客人端：本项目停车抵免券规则、本人可用张数，及没用过或退过款的购买单（用过的去券包看）。 */
    Map<String, Object> customerView(String customerId, String projectId) {
        ParkingService.Policy policy = parking.requirePolicy(projectId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("project_id", projectId);
        out.put("credit_minutes", policy.creditMinutes());
        out.put("voucher_points_cost", policy.voucherPointsCost());
        out.put("voucher_price_cent", policy.voucherPriceCent());
        out.put("catalog_item_id", ParkingRedemptionItems.id(projectId));
        out.put("available_count", jdbc.queryForObject("SELECT count(*)" + FROM + " WHERE v.customer_id=? AND v.project_id=? AND i.status='issued'"
                + " AND (i.expires_at IS NULL OR i.expires_at>now())", Integer.class, customerId, projectId));
        out.put("purchases", jdbc.queryForList("""
                SELECT o.id AS order_id, o.amount_cent, o.credit_minutes, o.paid_at,
                       CASE WHEN r.id IS NULL THEN 'refundable' WHEN r.status='success' THEN 'refunded' ELSE 'refunding' END AS status
                  FROM parking_voucher_orders o JOIN parking_vouchers v ON v.voucher_instance_id=o.voucher_instance_id
                  LEFT JOIN finance_refunds r ON r.source_type='parking_refund' AND r.target_id=o.id
                 WHERE o.customer_id=? AND o.project_id=? AND v.used_session_id IS NULL ORDER BY o.paid_at DESC, o.id""", customerId, projectId)
                .stream().map(ParkingVendorService::iso).toList());
        return out;
    }

    /** 后台停车抵免券台账：一行一张券；到期没用的显示已过期；用掉的赠券写免费到几点。承担方：赠券是酒吧，兑换券是出钱公司（结算时记在附表上，没结算的取发券时锁定的），购买券没有。 */
    public PageResponse<Map<String, Object>> list(String projectId, LocalDate issuedDate) {
        String project = parking.reachableProject(projectId, ParkingService.VIEW);
        List<Map<String, Object>> items = jdbc.queryForList("""
                SELECT i.id, i.issued_at, i.customer_id, i.source_type, v.credit_minutes,
                       CASE WHEN i.status='issued' AND i.expires_at<=now() THEN 'expired' ELSE i.status END AS status, i.revoke_reason, i.expires_at,
                       s.plate_no, s.temp_code, v.used_at, v.offset_hours, COALESCE(m.merchant_name, e.entity_name) AS bearer_name,
                       COALESCE(v.settlement_cent, i.settlement_price_cent) AS settlement_cent, v.cost_month::text AS cost_month,
                       v.settled_at IS NOT NULL AS settled,
                       CASE WHEN v.bar_id IS NOT NULL AND v.used_session_id IS NOT NULL
                            THEN LEAST(v.entered_until, s.entered_at + interval '24 hours') END AS free_until
                  FROM parking_vouchers v JOIN voucher_instances i ON i.id=v.voucher_instance_id
                  LEFT JOIN parking_sessions s ON s.id=v.used_session_id
                  LEFT JOIN merchants m ON m.id=v.bar_id
                  LEFT JOIN business_entities e ON e.id=COALESCE(v.bearer_entity_id, i.settlement_payer_entity_id)
                 WHERE v.project_id=? AND (?::date IS NULL OR (i.issued_at AT TIME ZONE 'Asia/Shanghai')::date=?)""" + AuditDataWindow.andInstant("i.issued_at")
                + " ORDER BY i.issued_at DESC, i.id LIMIT 200", project, issuedDate, issuedDate) // 612-R1：外审按发券时刻截
                .stream().map(ParkingVendorService::iso).toList();
        return new PageResponse<>(items, 1, items.size(), items.size());
    }
}
