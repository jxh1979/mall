package com.complex.platform.settlement;

// 文件版本：V0.01

import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.access.staff.StaffService;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.Hashing;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.money.MoneyRounding;
import com.complex.platform.finance.ArApItemRecord;
import com.complex.platform.finance.ArApItemSourceRecord;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.finance.FinanceService;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 CR 段第 395 条 395-R2 首类：卡座销售提成费率（bar_commission_rate_configs，项目 × 商户 × 角色档）的追溯重算器。
 *
 * <p>可申请的版本只收已生效的（status＝active，追溯范围到生效起始日期前一日，已整段过完；控制席自定 85）。单据＝酒吧账单提成计提
 * （bar_commission_calculations，一单一行，记提成基数、费率与金额，未记费率版本编号）。范围内的单据：未作废、角色档同该版本、账单所属酒吧（及其所属项目）
 * 落在该版本范围内、账单营业日（开台营业日，没有按下单时点所属该酒吧营业日，同工资单口径 {@link BusinessDayResolver#barBillBusinessDate}）在追溯范围内、
 * 且该酒吧在该营业日没有比该版本更具体的生效配置——更具体的配置（同 {@link JdbcCommissionPointsConfigRepository#findCommissionRateBp} 的
 * 「越具体越优先」）非草案、生效起始日期不晚于该营业日、到该营业日时尚未被同范围新版本替换或下线（停用时刻所属该酒吧营业日晚于该营业日），
 * 两处同一营业日口径（ENUM:187；BSM:521「已发生的业务一律按当时生效的版本计算」）。只重算已结算账单的计提（ENUM:190，同提成月结与工资单）；
 * 执行前范围内这些酒吧各营业日的「当日订单与核销记录」「当日退款与冲正记录」须已标最终（{@link #requireFinal}，同提成月结拨付）。
 * 重算＝提成基数 × 新费率四舍五入到分（同 BarBillingService 计提）。
 *
 * <p>执行（第 395 条设计第 1 题选项①「商户与平台之间的记应收应付，员工卡座提成记提成台账」，第十八批裁决 82 选该项）：差额记该提成归属员工的提成台账
 * （staff_commission_ledger，source_type＝settlement_retro、source_id＝追溯申请编号，正＝少补、负＝多退），记在当前账期（当前时刻所属该酒吧营业日的月），
 * 随工资单发放或扣回；计提时点所属该酒吧营业日在派驻期内的（派驻、营销人员，BSM:1142、BSM:1143「……由使用方酒吧承担——包括但不限于该人员在该酒吧
 * 促成订单产生的提成」），酒吧与人员所属主体之间另按差额追加一笔内部应收应付（少补记酒吧应付、多退记应收，金额取绝对值，source_type
 * ＝dispatch_commission_transfer、source_id＝台账行编号，来源另记追溯申请编号，到期为下一个付账日；判派驻与写法同提成月结
 * JdbcStaffRepository#aggregateDispatchedCommissions 与作废冲回 BarBillAnomalyService）。原计提行不改。账单之后作废并冲正的，
 * {@link #reverseVoided} 把该单已执行的追溯调整同样冲回。
 */
@Component
public class CommissionRateRetroRecalculator implements SettlementConfigRetroRecalculator {

    static final String CONFIG_TYPE = "commission_rate";
    static final String DOCUMENT_TYPE = "bar_commission_calculation";
    static final String LEDGER_SOURCE = "settlement_retro";
    /** 提成月结拨付同口径（StaffService 提成月结）：提成取数须已标最终的两类。 */
    private static final List<String> FINAL_CATEGORIES = List.of("orders_verifications", "refunds_reversals");

    private final NamedParameterJdbcTemplate jdbc;
    private final BusinessDayResolver businessDays;
    private final JdbcStaffRepository staffRepository;
    private final FinanceService financeService;
    private final FinanceRepository financeRepository;

    public CommissionRateRetroRecalculator(NamedParameterJdbcTemplate jdbc, BusinessDayResolver businessDays,
                                           JdbcStaffRepository staffRepository, FinanceService financeService,
                                           FinanceRepository financeRepository) {
        this.jdbc = jdbc;
        this.businessDays = businessDays;
        this.staffRepository = staffRepository;
        this.financeService = financeService;
        this.financeRepository = financeRepository;
    }

    @Override
    public String configType() {
        return CONFIG_TYPE;
    }

    @Override
    public List<RetroVersion> versions() {
        return jdbc.query(VERSION_SQL + IN_EFFECT + " ORDER BY effective_from DESC, id",
                new MapSqlParameterSource().addValue("id", null, java.sql.Types.VARCHAR),
                (rs, i) -> version(rs.getString("id"), rs.getString("project_id"), rs.getString("merchant_id"),
                        rs.getString("role_type"), rs.getInt("rate_bp"), rs.getDate("effective_from").toLocalDate()));
    }

    @Override
    public RetroVersion version(String configId) {
        CommissionRateVersion v = find(configId, IN_EFFECT);
        return v == null ? null : version(v.id(), v.projectId(), v.merchantId(), v.roleType(), v.rateBp(), v.effectiveFrom());
    }

    @Override
    public List<RetroDocument> recalculate(String configId, LocalDate from, LocalDate to) {
        return candidates(configId, from, to).stream().filter(RetroCandidate::settled).map(RetroCandidate::document).toList();
    }

    @Override
    public void requireFinal(String configId, LocalDate from, LocalDate to) {
        List<String> notFinal = candidates(configId, from, to).stream().map(c -> c.document().unitId()).distinct()
                .flatMap(bar -> financeService.nonFinalDays(bar, null, from, to, FINAL_CATEGORIES).stream()).toList();
        if (!notFinal.isEmpty()) {
            throw ApiException.conflict("COMMISSION_DATA_NOT_FINAL", "以下营业日数据尚未标记为最终，不能执行追溯适用："
                    + FinanceService.describeNonFinalDays(notFinal));
        }
    }

    @Override
    public String post(String applicationId, RetroDocument document, long impactCent) {
        String id = "scr_" + Hashing.idempotencyCode(applicationId + "|" + document.documentId());
        adjust(id, applicationId, document.documentId(), document.payeeId(), document.unitId(), impactCent,
                "卡座提成追溯调整（提成计提 " + document.documentId() + "，追溯申请 " + applicationId + "）");
        return id;
    }

    /**
     * 账单作废并冲正（BarBillAnomalyService，第十七批操作员裁决补充第 1 条「作废时……冲回已发积分、成长值和提成」；第十八批裁决 82）：该单各笔提成计提
     * 已执行的追溯调整逐笔冲回——提成台账补记反向追溯调整行（关联原追溯申请编号与作废账单），派驻期内挂过的拨付同样追加一笔反向内部应收应付。
     */
    public void reverseVoided(String billId) {
        for (Map<String, Object> row : jdbc.queryForList("""
                SELECT i.application_id, i.document_id, i.impact_cent, i.adjustment_ref, l.user_id, b.bar_id
                  FROM settlement_config_retro_items i
                  JOIN settlement_config_retro_applications a ON a.id = i.application_id AND a.status = 'executed'
                  JOIN staff_commission_ledger l ON l.id = i.adjustment_ref
                  JOIN bar_commission_calculations c ON c.id = i.document_id
                  JOIN bar_bills b ON b.id = c.bill_id
                 WHERE i.document_type = :type AND c.bill_id = :bill
                 ORDER BY i.application_id
                """, Map.of("type", DOCUMENT_TYPE, "bill", billId))) {
            String application = (String) row.get("application_id");
            String document = (String) row.get("document_id");
            adjust("scrv_" + Hashing.idempotencyCode((String) row.get("adjustment_ref")), application, document, (String) row.get("user_id"),
                    (String) row.get("bar_id"), -((Number) row.get("impact_cent")).longValue(),
                    "卡座提成追溯调整冲回（账单 " + billId + " 作废并冲正，提成计提 " + document + "，追溯申请 " + application + "）");
        }
    }

    /** 记一行提成台账追溯调整；计提时点所属该酒吧营业日在派驻期内的，酒吧与所属主体之间按同额追加内部应收应付。 */
    private void adjust(String ledgerId, String applicationId, String commissionId, String payeeId, String barId, long impactCent,
                        String note) {
        Instant now = Instant.now();
        LocalDate today = businessDays.businessDate(null, barId, now);
        String month = YearMonth.from(today).toString();
        staffRepository.insertCommission(ledgerId, payeeId, month, LEDGER_SOURCE, applicationId, impactCent, note, now);
        Map<String, Object> accrual = jdbc.queryForMap("""
                SELECT c.created_at, COALESCE(b.merchant_id, b.bar_id) AS merchant_id
                  FROM bar_commission_calculations c JOIN bar_bills b ON b.id = c.bill_id WHERE c.id = :id
                """, Map.of("id", commissionId));
        String merchant = (String) accrual.get("merchant_id");
        LocalDate accrualDay = businessDays.merchantBusinessDate(null, merchant, ((Timestamp) accrual.get("created_at")).toInstant());
        for (Map<String, Object> dispatch : jdbc.queryForList("""
                SELECT d.company_id, d.project_id FROM bar_commission_calculations c
                  JOIN staff_dispatch_records d ON d.user_id = c.sales_staff_id AND d.merchant_id = :merchant
                   AND d.start_date <= :day AND (d.end_date IS NULL OR d.end_date >= :day)
                 WHERE c.id = :id
                 LIMIT 1
                """, new MapSqlParameterSource().addValue("id", commissionId).addValue("merchant", merchant)
                .addValue("day", Date.valueOf(accrualDay)))) {
            boolean payable = impactCent > 0;
            long amount = Math.abs(impactCent);
            String item = "arap_" + ledgerId;
            financeRepository.appendArApItem(new ArApItemRecord(item, "ARAP-" + ledgerId, payable ? "payable" : "receivable",
                    (String) dispatch.get("company_id"), "dispatch_commission_transfer", ledgerId, amount, 0L, amount, "CNY",
                    StaffService.nextInternalPayDayAfter(staffRepository.internalSettlementPayDays(), today), month,
                    payable ? "pending_payment" : "pending_collection", now, now, merchant, (String) dispatch.get("project_id")));
            financeRepository.saveArApItemSource(new ArApItemSourceRecord("arap_src_" + item, item, "settlement_config_retro_application",
                    applicationId, amount, now));
        }
    }

    private record RetroCandidate(RetroDocument document, boolean settled) {
    }

    /**
     * 该版本范围内、营业日在 [from, to] 且当时没有更具体生效配置的未作废计提（含未结算账单的）。申请时版本须已生效（{@link #version}）；
     * 待审期间被同范围新版本替换或下线的，批准后仍按申请的那个版本重算（第十八批裁决 82「最高权限批准后……自动补记调整、多退少补」）。
     */
    private List<RetroCandidate> candidates(String configId, LocalDate from, LocalDate to) {
        CommissionRateVersion v = find(configId, "");
        if (v == null) {
            return List.of();
        }
        int rank = rank(v.projectId(), v.merchantId());
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", v.id()).addValue("role", v.roleType())
                .addValue("project", v.projectId(), java.sql.Types.VARCHAR)
                .addValue("merchant", v.merchantId(), java.sql.Types.VARCHAR)
                .addValue("zone", LocalZone.ID.getId())
                .addValue("from", Date.valueOf(from.minusDays(1)))
                .addValue("to", Date.valueOf(to.plusDays(1)));
        List<SpecificConfig> specific = jdbc.query("""
                SELECT project_id, merchant_id, effective_from, status, updated_at FROM bar_commission_rate_configs
                 WHERE id <> :id AND is_draft = FALSE AND status IN ('active', 'inactive') AND role_type = :role
                """, params, (rs, i) -> new SpecificConfig(rs.getString("project_id"), rs.getString("merchant_id"),
                        rs.getObject("effective_from", LocalDate.class),
                        "inactive".equals(rs.getString("status")) ? rs.getTimestamp("updated_at").toInstant() : null))
                .stream().filter(r -> rank(r.projectId(), r.merchantId()) > rank).toList();
        List<RetroCandidate> candidates = new ArrayList<>();
        // SQL 按开台营业日或下单自然日前后各放一天粗筛，再逐笔按营业日精筛（同 BusinessDayResolver#barCommissionIdsInMonth）。
        jdbc.query("""
                SELECT c.id, c.sales_staff_id, c.commission_base_cent, c.commission_amount_cent, b.settlement_status,
                       src.business_date AS session_business_date, b.bar_id, COALESCE(b.merchant_id, b.bar_id) AS merchant_id,
                       m.project_id, o.created_at AS ordered_at
                  FROM bar_commission_calculations c
                  JOIN bar_bills b ON b.id = c.bill_id
                  JOIN bar_orders o ON o.id = b.order_id
                  LEFT JOIN bar_order_service_sources src ON src.order_id = b.order_id
                  LEFT JOIN merchants m ON m.id = COALESCE(b.merchant_id, b.bar_id)
                 WHERE c.status NOT IN ('void', 'cancelled')
                   AND c.sales_role_type = :role
                   AND c.sales_staff_id IS NOT NULL
                   AND (CAST(:merchant AS VARCHAR) IS NULL OR COALESCE(b.merchant_id, b.bar_id) = :merchant)
                   AND (CAST(:project AS VARCHAR) IS NULL OR m.project_id = :project)
                   AND COALESCE(src.business_date, (o.created_at AT TIME ZONE :zone)::date) BETWEEN :from AND :to
                 ORDER BY c.id
                """, params, rs -> {
                    Date session = rs.getDate("session_business_date");
                    String bar = rs.getString("bar_id");
                    LocalDate day = session != null ? session.toLocalDate()
                            : businessDays.businessDate(null, bar, rs.getTimestamp("ordered_at").toInstant());
                    if (day.isBefore(from) || day.isAfter(to)) {
                        return;
                    }
                    String merchant = rs.getString("merchant_id");
                    String project = rs.getString("project_id");
                    boolean governedElsewhere = specific.stream().anyMatch(r -> (r.projectId() == null || r.projectId().equals(project))
                            && (r.merchantId() == null || r.merchantId().equals(merchant))
                            && (r.effectiveFrom() == null || !r.effectiveFrom().isAfter(day))
                            && (r.inactivatedAt() == null || businessDays.businessDate(null, bar, r.inactivatedAt()).isAfter(day)));
                    if (governedElsewhere) {
                        return;
                    }
                    candidates.add(new RetroCandidate(new RetroDocument(DOCUMENT_TYPE, rs.getString("id"), day, null,
                            rs.getLong("commission_amount_cent"), MoneyRounding.bpsOf(rs.getLong("commission_base_cent"), v.rateBp()),
                            rs.getString("sales_staff_id"), bar), "settled".equals(rs.getString("settlement_status"))));
                });
        return candidates;
    }

    /** 比该版本更具体的配置行（非草案；停用的记停用时刻＝被同范围新版本替换或下线的时刻）。 */
    private record SpecificConfig(String projectId, String merchantId, LocalDate effectiveFrom, Instant inactivatedAt) {
    }

    private static int rank(String projectId, String merchantId) {
        return (projectId != null ? 2 : 0) + (merchantId != null ? 1 : 0);
    }

    private static final String VERSION_SQL = """
            SELECT id, project_id, merchant_id, role_type, rate_bp, effective_from FROM bar_commission_rate_configs
             WHERE is_draft = FALSE AND effective_from IS NOT NULL
               AND (CAST(:id AS VARCHAR) IS NULL OR id = :id)
            """;
    private static final String IN_EFFECT = " AND status = 'active'";

    private record CommissionRateVersion(String id, String projectId, String merchantId, String roleType, int rateBp, LocalDate effectiveFrom) {
    }

    private CommissionRateVersion find(String configId, String condition) {
        return jdbc.query(VERSION_SQL + condition, new MapSqlParameterSource().addValue("id", configId, java.sql.Types.VARCHAR), rs -> rs.next()
                ? new CommissionRateVersion(rs.getString("id"), rs.getString("project_id"), rs.getString("merchant_id"), rs.getString("role_type"),
                        rs.getInt("rate_bp"), rs.getDate("effective_from").toLocalDate())
                : null);
    }

    private static RetroVersion version(String id, String projectId, String merchantId, String roleType, int rateBp,
                                        LocalDate effectiveFrom) {
        String summary = "卡座提成费率：项目 " + (projectId == null ? "全平台默认" : projectId)
                + " · 商户 " + (merchantId == null ? "通用" : merchantId)
                + " · " + ("sales".equals(roleType) ? "销售人员" : "非销售人员")
                + " · " + rateBp + " 万分比";
        return new RetroVersion(CONFIG_TYPE, id, summary, effectiveFrom);
    }
}
