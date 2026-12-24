package com.complex.platform.parking;

// 文件版本：V0.01

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.finance.ArApItemRecord;
import com.complex.platform.finance.ArApItemSourceRecord;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.finance.FinanceVoucherService;
import com.complex.platform.settlement.InternalPayDayService;
import com.complex.platform.voucher.VoucherSettlementPrice;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 886 条停车抵免券的内部结算（BSM:1437「获赠券的成本由该卡座所属酒吧承担，按内部结算价与城市项目公司按月结算；兑换券按积分兑换的既有规则结算；购买券的款项归
 * 城市项目公司」；规矩 100「每张券各自记抵了几小时、各自结算」）：赠券按实际抵掉的小时、按月合成应收，兑换券出场后按发券时锁定的整张结算额一张一笔应付，
 * 购买券没有内部结算。结算过的券金额不再改。由 {@link ParkingCreditCostMonthlyJob} 逐笔调用，一笔一个事务。
 */
@Service
public class ParkingVoucherSettlement {

    static final String PRICE_CATEGORY = "parking_credit";
    static final String ROUTE = "parking_credit_cost";

    /** 用掉还没结算的赠券。 */
    private static final String OPEN_GIFT = " v.bar_id IS NOT NULL AND v.used_session_id IS NOT NULL AND v.settled_at IS NULL";
    private static final String READY = " AND v.bearer_entity_id IS NOT NULL AND v.settlement_cent IS NOT NULL";
    /** 该酒吧在开台营业日的合同主体，与赠券时同一取法（{@link ParkingVoucherService#giftReservationHolder}）：换过主体的，旧绑定在它收尾那天之前仍算。 */
    private static final String BEARER = """
            (SELECT COALESCE((SELECT x.contract_entity_id FROM business_entity_bindings x WHERE x.merchant_id=m.id
                AND x.effective_from<=v.business_date AND (x.effective_to>=v.business_date OR (x.status='active' AND x.effective_to IS NULL))
                ORDER BY x.created_at DESC LIMIT 1), m.contract_entity_id) FROM merchants m WHERE m.id=v.bar_id)""";

    public record HourPrice(String entryId, long priceCent) {}

    /** 一笔赠券应收：同店当月换公司的按承担主体各一笔（规矩 90）。 */
    public record MonthGroup(String projectId, String barId, String bearerEntityId, String receiverEntityId, LocalDate costMonth) {}

    private final JdbcTemplate jdbc;
    private final BusinessDayResolver businessDays;
    private final FinanceRepository finance;
    private final FinanceVoucherService voucherPayables;
    private final InternalPayDayService payDays;
    private final VoucherSettlementPrice prices;
    private final AuditEventService audit;

    public ParkingVoucherSettlement(JdbcTemplate jdbc, BusinessDayResolver businessDays, FinanceRepository finance, FinanceVoucherService voucherPayables,
            InternalPayDayService payDays, VoucherSettlementPrice prices, AuditEventService audit) {
        this.jdbc = jdbc;
        this.businessDays = businessDays;
        this.finance = finance;
        this.voucherPayables = voucherPayables;
        this.payDays = payDays;
        this.prices = prices;
        this.audit = audit;
    }

    /** 城市项目公司「停车抵免（每小时）」的生效内部结算价；没有或不唯一时 409，不按 0 计。 */
    public HourPrice hourPrice(String receiverEntityId) {
        return findHourPrice(receiverEntityId).orElseThrow(() -> ApiException.conflict("PARKING_CREDIT_PRICE_MISSING",
                "城市项目公司须有且仅有一条已生效的停车抵免每小时内部结算价"));
    }

    /** 同上，没有或不唯一时为空：客人缴费不因缺内部价被拦（886-R7），留空等月结补取。 */
    Optional<HourPrice> findHourPrice(String receiverEntityId) {
        List<HourPrice> rows = jdbc.query("""
                SELECT id, price_cent FROM internal_price_catalog
                 WHERE provider_entity_id=? AND category=? AND is_draft=FALSE AND status='active'""",
                (rs, n) -> new HourPrice(rs.getString("id"), rs.getLong("price_cent")), receiverEntityId, PRICE_CATEGORY);
        return rows.size() == 1 ? Optional.of(rows.getFirst()) : Optional.empty();
    }

    // ============ 赠券：按月 ============

    /** 成本月份已过完、还缺承担主体或内部价的赠券。 */
    List<String> giftsToFill(Instant now) {
        return jdbc.queryForList("SELECT v.voucher_instance_id, v.project_id, v.cost_month FROM parking_vouchers v WHERE" + OPEN_GIFT
                        + " AND (v.bearer_entity_id IS NULL OR v.settlement_cent IS NULL) ORDER BY v.voucher_instance_id").stream()
                .filter(r -> ended((String) r.get("project_id"), ((java.sql.Date) r.get("cost_month")).toLocalDate(), now))
                .map(r -> (String) r.get("voucher_instance_id")).toList();
    }

    /** 补上缺的承担主体与每小时价；还缺返回 false，下一轮再试。 */
    @Transactional
    public boolean fill(String voucherId) {
        jdbc.update("UPDATE parking_vouchers v SET bearer_entity_id=" + BEARER + ", updated_at=now() WHERE v.voucher_instance_id=? AND v.bearer_entity_id IS NULL",
                voucherId);
        findHourPrice(jdbc.queryForObject("SELECT receiver_entity_id FROM parking_vouchers WHERE voucher_instance_id=?", String.class, voucherId))
                .ifPresent(p -> jdbc.update("""
                        UPDATE parking_vouchers SET hour_price_cent=?, price_entry_id=?, settlement_cent=offset_hours*?, updated_at=now()
                         WHERE voucher_instance_id=? AND settlement_cent IS NULL AND used_session_id IS NOT NULL""",
                        p.priceCent(), p.entryId(), p.priceCent(), voucherId));
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT bearer_entity_id IS NOT NULL AND settlement_cent IS NOT NULL FROM parking_vouchers"
                + " WHERE voucher_instance_id=?", Boolean.class, voucherId));
    }

    /** 成本月份已过完、主体与内部价都齐的赠券，按综合体＋酒吧＋承担主体＋月分组。 */
    List<MonthGroup> dueMonths(Instant now) {
        return jdbc.query("SELECT DISTINCT v.project_id, v.bar_id, v.bearer_entity_id, v.receiver_entity_id, v.cost_month FROM parking_vouchers v WHERE"
                        + OPEN_GIFT + READY + " ORDER BY v.cost_month, v.project_id, v.bar_id, v.bearer_entity_id",
                (rs, n) -> new MonthGroup(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getObject(5, LocalDate.class))).stream()
                .filter(g -> ended(g.projectId(), g.costMonth(), now)).toList();
    }

    /** 按综合体营业日判：月末那个营业日到次日切日才过完（ENUM:187）。 */
    private boolean ended(String projectId, LocalDate costMonth, Instant now) {
        return costMonth.isBefore(businessDays.businessDate(projectId, null, now).withDayOfMonth(1));
    }

    /** 一组合成一笔城市项目公司对该酒吧的应收；入过账的月份后来才补齐的券另入一笔，不改旧的。合计为 0 的只标已结算。 */
    @Transactional
    public void postMonth(MonthGroup g, Instant now) {
        String monthId = "pccm_" + UUID.randomUUID().toString().replace("-", "");
        // 认领与取数同一句：并发的另一轮等到行锁后重新核条件，命中不到就不重复入账。
        long amount = jdbc.queryForList("UPDATE parking_vouchers v SET settled_at=?, settlement_ref=?, updated_at=now() WHERE v.project_id=? AND v.bar_id=?"
                + " AND v.bearer_entity_id=? AND v.receiver_entity_id=? AND v.cost_month=? AND" + OPEN_GIFT + READY + " RETURNING v.settlement_cent", Long.class,
                Timestamp.from(now), monthId, g.projectId(), g.barId(), g.bearerEntityId(), g.receiverEntityId(), g.costMonth())
                .stream().mapToLong(Long::longValue).sum();
        if (amount == 0) {
            jdbc.update("UPDATE parking_vouchers SET settlement_ref=NULL WHERE settlement_ref=?", monthId);
            return;
        }
        String itemId = "arap_pcc_" + monthId.substring(5);
        YearMonth month = YearMonth.from(g.costMonth());
        InternalPayDayService.Schedule schedule = payDays.schedule(ROUTE, g.projectId(), g.costMonth(), now);
        ArApItemRecord item = new ArApItemRecord(itemId, "ARAP-PCC-" + monthId.substring(5, 17), "receivable", g.barId(), ROUTE, monthId,
                amount, 0L, amount, "CNY", schedule.dueDate(), month.toString(), "pending_collection", now, now, g.barId(), g.projectId());
        finance.appendArApItem(item);
        finance.saveArApItemSource(new ArApItemSourceRecord("arap_src_" + itemId, itemId, ROUTE, monthId, amount, now));
        payDays.record(item, schedule, g.projectId());
        jdbc.update("""
                INSERT INTO parking_credit_cost_months (id, project_id, merchant_id, bearer_entity_id, receiver_entity_id, cost_month, amount_cent, ar_ap_item_id)
                VALUES (?,?,?,?,?,?,?,?)""", monthId, g.projectId(), g.barId(), g.bearerEntityId(), g.receiverEntityId(), g.costMonth(), amount, itemId);
        audit.recordSuccess("parking.credit_cost.posted", "not_applicable", "parking_credit_cost_month", monthId, null, monthId,
                Map.of("merchant_id", g.barId(), "cost_month", month.toString(), "amount_cent", amount, "ar_ap_item_id", itemId));
    }

    // ============ 兑换券：一张一笔 ============

    /** 已用、没结算、车已出场的兑换券：出场才算履约完成，不会再因续缴退回。 */
    List<String> dueRedeemed() {
        return jdbc.queryForList("""
                SELECT v.voucher_instance_id FROM parking_vouchers v JOIN voucher_instances i ON i.id=v.voucher_instance_id
                  JOIN parking_sessions s ON s.id=v.used_session_id
                 WHERE i.source_type='points_redemption' AND v.settled_at IS NULL AND s.status='exited' ORDER BY s.exited_at, v.voucher_instance_id""",
                String.class);
    }

    /**
     * 结算中心付城市项目公司一张兑换券（ENUM:81「补偿金额一律按发券时锁定的该项目该商品内部结算价计算」）；两边是同一家公司的只标已结算（JDQ2-02）。
     * 承担主体记在附表上，成本与开票都按它取。取不到结算中心返回 false，下一轮再试。
     */
    @Transactional
    public boolean settleRedeemed(String voucherId, Instant now) {
        String payer = prices.pointsPayer(voucherId, now);
        if (payer == null) {
            return false;
        }
        List<Map<String, Object>> claimed = jdbc.queryForList("""
                UPDATE parking_vouchers v SET settled_at=?, bearer_entity_id=?, updated_at=now() FROM voucher_instances i, parking_sessions s
                 WHERE v.voucher_instance_id=? AND v.settled_at IS NULL AND i.id=v.voucher_instance_id AND s.id=v.used_session_id AND s.status='exited'
                RETURNING v.project_id, v.receiver_entity_id, i.settlement_price_cent, s.exited_at""", Timestamp.from(now), payer, voucherId);
        if (claimed.isEmpty()) {
            return true;
        }
        Map<String, Object> v = claimed.getFirst();
        long amount = ((Number) v.get("settlement_price_cent")).longValue();
        String payable = "";
        if (amount > 0 && !payer.equals(v.get("receiver_entity_id"))) {
            payable = voucherPayables.createCompanyVoucherPayable((String) v.get("receiver_entity_id"), (String) v.get("project_id"), amount, voucherId,
                    ((Timestamp) v.get("exited_at")).toInstant());
            jdbc.update("UPDATE parking_vouchers SET settlement_ref=? WHERE voucher_instance_id=?", payable, voucherId);
        }
        audit.recordSuccess("parking.voucher.settled", "not_applicable", "parking_voucher", voucherId, null, voucherId,
                Map.of("bearer_entity_id", payer, "amount_cent", amount, "ar_ap_item_id", payable));
        return true;
    }
}
