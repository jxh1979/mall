package com.complex.platform.settlement;

// 文件版本：V0.02

import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.access.staff.StaffService;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.Hashing;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.money.MoneyRounding;
import com.complex.platform.finance.FinanceService;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 CR 段第 395 条 395-R2 首类、DH 段改接共用框架（E1-R12、EC-R4）：卡座销售提成费率（bar_commission_rate_configs，项目 × 商户 × 角色档）的追溯重算器。
 *
 * <p>可申请的版本＝曾经生效过的（非草案、active 或 inactive、填了生效起始日期，已-1、追-32）。单据＝酒吧账单提成计提（bar_commission_calculations，一单一行）。
 * 范围内的单据：未作废、角色档同该版本、账单所属酒吧（及其所属项目）落在该版本范围内、账单营业日（开台营业日，没有按下单时点所属该酒吧营业日）与开台或下单时刻
 * 在追溯范围内（{@link RetroScope#covers}，当天只收启用那一刻之前的单，追-34）、综合体在勾选里（追-35），且当时没有比该版本更具体的生效配置、也没有被更具体的
 * 版本追溯过（已-4、追-37、追-38、追-39）。只重算已结算账单的计提（ENUM:190）；核最终按有单酒吧的整段（已-2）。重算＝提成基数 × 新费率四舍五入到分。
 *
 * <p>执行（第十八批裁决 82）：差额记该提成归属员工的提成台账（staff_commission_ledger，source_type＝settlement_retro、source_id＝追溯申请编号，正＝少补、负＝多退），
 * 记在当前账期（此刻所属该酒吧营业日的月，已-5），随工资单发放或扣回；计提时点所属该酒吧营业日在派驻期内的（BSM:1142、BSM:1143），酒吧与人员所属主体之间
 * 经 {@link RetroLedger#post} 另挂一笔内部应收应付（少补记酒吧应付、多退记应收，source_id＝台账行编号，到期为下一个付账日，已-10）。原计提行不改，提成、抽成、
 * 积分、等级、名次一律不动（追-14）。账单之后作废并冲正的，{@link #reverseVoided} 把该单已执行的追溯调整同样冲回。
 */
@Component
public class CommissionRateRetroRecalculator implements SettlementConfigRetroRecalculator {

    static final String CONFIG_TYPE = "commission_rate";
    static final String DOCUMENT_TYPE = "bar_commission_calculation";
    static final String LEDGER_SOURCE = "settlement_retro";
    static final String FEE_LABEL = "卡座提成费率";
    static final String DISPATCH_SOURCE = "dispatch_commission_transfer";

    private final NamedParameterJdbcTemplate jdbc;
    private final JdbcTemplate plain;
    private final BusinessDayResolver businessDays;
    private final JdbcStaffRepository staffRepository;
    private final FinanceService financeService;
    private final JdbcSettlementConfigRetroRepository repository;
    private final RetroLedger ledger;
    // 第十八批 DH 段第 395 条 EC-R2、EC-R4、EC-R5：追溯扣回的转应收、状态句、通知与去向；字段注入防环。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<CommissionRetroRecovery> recoveries;

    public CommissionRateRetroRecalculator(NamedParameterJdbcTemplate jdbc, JdbcTemplate plain, BusinessDayResolver businessDays,
                                           JdbcStaffRepository staffRepository, FinanceService financeService,
                                           JdbcSettlementConfigRetroRepository repository, RetroLedger ledger) {
        this.jdbc = jdbc;
        this.plain = plain;
        this.businessDays = businessDays;
        this.staffRepository = staffRepository;
        this.financeService = financeService;
        this.repository = repository;
        this.ledger = ledger;
    }

    @Override
    public String configType() {
        return CONFIG_TYPE;
    }

    @Override
    public String feeLabel() {
        return FEE_LABEL;
    }

    /** 到期取下一个付账日（已-10），不走付账日规则。 */
    @Override
    public boolean usesPayDayRules() {
        return false;
    }

    @Override
    public List<RetroVersion> versions() {
        return jdbc.query(VERSION_SQL + " ORDER BY r.effective_from DESC, r.id",
                new MapSqlParameterSource().addValue("id", null, java.sql.Types.VARCHAR), (rs, i) -> row(rs)).stream()
                .map(CommissionRateRetroRecalculator::retroVersion).toList();
    }

    @Override
    public RetroVersion version(String configId) {
        CommissionRateVersion v = find(configId);
        return v == null ? null : retroVersion(v);
    }

    @Override
    public List<RetroDocument> documents(RetroScope scope) {
        CommissionRateVersion v = find(scope.version().configId());
        if (v == null) {
            return List.of();
        }
        Map<String, Long> executed = repository.executedImpacts(DOCUMENT_TYPE);
        RetroText text = new RetroText(plain);
        Map<String, String> names = new HashMap<>();
        return candidates(scope, v).stream().filter(CommissionCandidate::settled).map(c -> new RetroDocument(DOCUMENT_TYPE, c.id(),
                text.merchant(c.merchantId()) + " · " + names.computeIfAbsent(c.payee(), this::staffName) + " · 账单 " + c.billNo(), c.day(),
                c.projectId(), c.merchantId(), c.payee(), "bar", c.barId(), c.governing(), c.originalLabel(),
                c.amountCent() + executed.getOrDefault(c.id(), 0L), MoneyRounding.bpsOf(c.baseCent(), v.rateBp()), null, null, false, false,
                List.of())).toList();
    }

    /** 有单（含未结算账单的）酒吧 × 追溯范围每一天的两类（已-2、追-74、追-75）；不抛，码由 {@link RetroGates} 统一。 */
    @Override
    public List<String> nonFinalDays(RetroScope scope, List<RetroDocument> docs) {
        CommissionRateVersion v = find(scope.version().configId());
        if (v == null) {
            return List.of();
        }
        return candidates(scope, v).stream().map(CommissionCandidate::barId).distinct().sorted()
                .flatMap(bar -> financeService.nonFinalDays(bar, null, scope.from(), scope.to(), RetroGates.FINAL_CATEGORIES).stream()).toList();
    }

    /**
     * 一笔差额：员工工资锁 → 提成台账一行（scr_，note 不露编号，已-15、追-64）→ 各家汇总员工一行；派驻期内另挂酒吧与人员所属主体之间的内部应收应付，
     * 各家汇总酒吧出、主体收各一行（E1-R12）。
     */
    @Override
    public String apply(RetroExecution exec, RetroDocument doc) {
        long impact = doc.impactCent();
        String payee = doc.payeeUserId();
        staffRepository.lockPayrollEmployee(payee);
        String id = "scr_" + Hashing.idempotencyCode(exec.applicationId() + "|" + doc.documentId());
        LocalDate today = businessDays.businessDate(null, doc.closeScopeId(), exec.executedAt());
        String month = YearMonth.from(today).toString();
        Map<String, Object> accrual = jdbc.queryForMap("""
                SELECT c.created_at, b.bill_no FROM bar_commission_calculations c JOIN bar_bills b ON b.id = c.bill_id WHERE c.id = :id
                """, Map.of("id", doc.documentId()));
        staffRepository.insertCommission(id, payee, month, LEDGER_SOURCE, exec.applicationId(), impact,
                "卡座提成追溯" + (impact > 0 ? "补付" : "追收") + "（账单 " + accrual.get("bill_no") + "，营业日 " + RetroText.date(doc.businessDate())
                        + "）", exec.executedAt());
        exec.parties().add("paid", "employee", payee, "commission", impact);
        Map<String, Object> dispatch = dispatchOf(doc.documentId(), doc.merchantId(),
                businessDays.merchantBusinessDate(null, doc.merchantId(), ((Timestamp) accrual.get("created_at")).toInstant()));
        if (dispatch != null) {
            String company = (String) dispatch.get("company_id");
            String project = (String) dispatch.get("project_id");
            ledger.post(exec, new RetroLedger.Entry(exec.applicationId(), "dispatch", impact, "entity", company, doc.merchantId(), project,
                    project, DISPATCH_SOURCE, id, List.of(YearMonth.from(doc.businessDate()).toString()), month,
                    StaffService.nextInternalPayDayAfter(staffRepository.internalSettlementPayDays(), today), "派驻、营销人员提成", null, null,
                    null));
            exec.parties().add("paid", "merchant", doc.merchantId(), "dispatch", -impact);
            exec.parties().add("paid", "entity", company, "dispatch", impact);
        }
        return id;
    }

    private CommissionRetroRecovery recovery() {
        return recoveries == null ? null : recoveries.getIfAvailable();
    }

    /** EC-R2 四 a：执行后对影响≠0 的员工逐个转应收（离职结算已办完的整笔记应收；预览写了随保存点回滚，不写审计、不发通知）。 */
    @Override
    public void afterApply(RetroExecution exec, List<RetroDocument> docs) {
        CommissionRetroRecovery r = recovery();
        if (r != null) {
            new TreeSet<>(docs.stream().filter(d -> d.impactCent() != 0L && d.payeeUserId() != null).map(RetroDocument::payeeUserId).toList())
                    .forEach(user -> r.bookReceivables(user, exec.preview()));
        }
    }

    /** EC-R4 第 10 点（已-14④、已-6、已-7）：给员工的通知按补、退与在职、离职、离职已结算分句。 */
    @Override
    public String employeeNotice(String applicationId, String userId) {
        CommissionRetroRecovery r = recovery();
        return r == null ? null : r.noticeText(applicationId, userId);
    }

    /** 调整记录去向：计入几月工资／离职结算里扣／离职员工应收 单号（已转坏账）。 */
    @Override
    public Map<String, String> destinations(String applicationId) {
        CommissionRetroRecovery r = recovery();
        return r == null ? Map.of() : r.destinations(applicationId);
    }

    /** 明细里后来作废冲回的单：单据编号 → 已冲回额（与原影响同号，追-17）。 */
    @Override
    public Map<String, RetroReversed> reversed(String applicationId) {
        Map<String, String> byReversal = new LinkedHashMap<>();
        for (JdbcSettlementConfigRetroRepository.ItemRow item : repository.items(applicationId, "executed")) {
            if (item.adjustmentRef() != null) {
                byReversal.put(reversalId(item.adjustmentRef()), item.documentId());
            }
        }
        Map<String, RetroReversed> reversed = new LinkedHashMap<>();
        if (byReversal.isEmpty()) {
            return reversed;
        }
        jdbc.query("SELECT id, amount_cent FROM staff_commission_ledger WHERE id IN (:ids)", Map.of("ids", byReversal.keySet()),
                rs -> {
                    reversed.put(byReversal.get(rs.getString("id")), new RetroReversed(-rs.getLong("amount_cent"), 0L, null));
                });
        return reversed;
    }

    /** 已执行状态后面那句去向（追-65、已-5；EC-R4 第 9 点、EC-R10 七）：计入哪几个月的工资、还有几人等以后工资接着扣、几人记成应收、几人已转坏账。 */
    @Override
    public String settledNote(String applicationId, LocalDate executedOn) {
        CommissionRetroRecovery r = recovery();
        if (r != null) {
            return r.settledNote(applicationId);
        }
        List<String> months = jdbc.queryForList("""
                SELECT DISTINCT month FROM staff_commission_ledger WHERE source_type = :source AND source_id = :app AND id LIKE 'scr\\_%' ORDER BY month
                """, Map.of("source", LEDGER_SOURCE, "app", applicationId), String.class);
        if (months.isEmpty()) {
            return "";
        }
        return "（已多退少补，计入 " + String.join("、", months.stream().map(m -> RetroText.month(YearMonth.parse(m))).toList()) + "工资）";
    }

    /**
     * 账单作废并冲正（BarBillAnomalyService，第十七批操作员裁决补充第 1 条「作废时……冲回已发积分、成长值和提成」；第十八批裁决 82）：该单各笔提成计提
     * 已执行的追溯调整逐笔冲回——提成台账补记反向行（scrv_，note 不露编号），派驻期内挂过的内部往来经 {@link RetroLedger#reverse} 同步反向（E1-R8、E1-R12）。
     */
    public void reverseVoided(String billId) {
        Instant now = Instant.now();
        CommissionRetroRecovery r = recovery();
        Set<String> users = new TreeSet<>();
        for (Map<String, Object> row : jdbc.queryForList("""
                SELECT i.application_id, i.document_id, i.impact_cent, i.adjustment_ref, l.user_id, b.bar_id, b.bill_no
                  FROM settlement_config_retro_items i
                  JOIN settlement_config_retro_applications a ON a.id = i.application_id AND a.status = 'executed'
                  JOIN staff_commission_ledger l ON l.id = i.adjustment_ref
                  JOIN bar_commission_calculations c ON c.id = i.document_id
                  JOIN bar_bills b ON b.id = c.bill_id
                 WHERE i.phase = 'executed' AND i.document_type = :type AND c.bill_id = :bill AND i.impact_cent <> 0 AND i.adjustment_ref IS NOT NULL
                 ORDER BY a.executed_at, a.id, i.document_id
                """, Map.of("type", DOCUMENT_TYPE, "bill", billId))) {
            String application = (String) row.get("application_id");
            String ref = (String) row.get("adjustment_ref");
            String user = (String) row.get("user_id");
            long impact = ((Number) row.get("impact_cent")).longValue();
            String reversal = reversalId(ref);
            staffRepository.lockPayrollEmployee(user);
            LocalDate today = businessDays.businessDate(null, (String) row.get("bar_id"), now);
            String month = YearMonth.from(today).toString();
            staffRepository.insertCommission(reversal, user, month, LEDGER_SOURCE, application, -impact,
                    "卡座提成追溯冲回（账单 " + row.get("bill_no") + " 已作废）", now);
            // EC-R5 第 2 步：明细补填冲回行编号，费用台账靠它把 scrv_ 行找回原单酒吧（EC-R1 三 0）；重放已填不动。
            jdbc.update("UPDATE settlement_config_retro_items SET reversal_ref = :rev WHERE application_id = :app AND phase = 'executed'"
                    + " AND document_type = :type AND document_id = :doc AND reversal_ref IS NULL", new MapSqlParameterSource().addValue("rev", reversal)
                    .addValue("app", application).addValue("type", DOCUMENT_TYPE).addValue("doc", row.get("document_id")));
            String posted = RetroLedger.adjustId(application, DISPATCH_SOURCE, ref);
            if (!plain.queryForList("SELECT 1 FROM ar_ap_items WHERE id = ?", Integer.class, posted).isEmpty()) {
                ledger.reverse(new RetroLedger.ReverseEntry(posted, Math.abs(impact), "账单作废", reversal, reversal, month,
                        StaffService.nextInternalPayDayAfter(staffRepository.internalSettlementPayDays(), today)));
            }
            // EC-R5 第 4 步（已-7；2026-10-19 第 5 条「只取消未付部分」）：原行是扣回的，先冲掉还没收的应收，剩下的由工资或补发单发回。
            if (impact < 0 && r != null) {
                r.cancelReceivable(ref, reversal, -impact);
            }
            users.add(user);
        }
        // EC-R5 第 6 步：补付被冲回后离职已结算的扣不完转应收。
        if (r != null) {
            users.forEach(user -> r.bookReceivables(user, false));
        }
    }

    private static String reversalId(String adjustmentRef) {
        return "scrv_" + Hashing.idempotencyCode(adjustmentRef);
    }

    /** 计提时点所属该酒吧营业日落在派驻起止内的派驻记录（判法同提成月结与 18CR）。 */
    private Map<String, Object> dispatchOf(String commissionId, String merchantId, LocalDate accrualDay) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT d.company_id, d.project_id FROM bar_commission_calculations c
                  JOIN staff_dispatch_records d ON d.user_id = c.sales_staff_id AND d.merchant_id = :merchant
                   AND d.start_date <= :day AND (d.end_date IS NULL OR d.end_date >= :day)
                 WHERE c.id = :id
                 LIMIT 1
                """, new MapSqlParameterSource().addValue("id", commissionId).addValue("merchant", merchantId)
                .addValue("day", Date.valueOf(accrualDay)));
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /** 单据标签里的员工姓名：取档案姓名，取不到写「未登记姓名」（离职员工档案仍在，照写姓名）。 */
    private String staffName(String userId) {
        List<String> names = plain.queryForList("SELECT name FROM staff_profiles WHERE user_id = ? ORDER BY updated_at DESC LIMIT 1",
                String.class, userId);
        return names.isEmpty() || names.getFirst() == null || names.getFirst().isBlank() ? "未登记姓名" : names.getFirst();
    }

    private record CommissionCandidate(String id, String payee, long baseCent, long amountCent, String billNo, LocalDate day, String barId,
                             String merchantId, String projectId, String governing, String originalLabel, boolean settled) {
    }

    /**
     * 该版本范围内、营业日与时刻在追溯范围内、综合体在勾选里且当时归该版本管的未作废计提（含未结算账单的）。只锁账单行（FOR SHARE OF b）：作废先锁账单行，
     * 执行等它提交后按 READ COMMITTED 重取到 void、判不过结算不补；不锁计提行，免得与作废「先账单后计提」交错成死锁（已-9）。
     */
    private List<CommissionCandidate> candidates(RetroScope scope, CommissionRateVersion v) {
        int rank = rank(v.projectId(), v.merchantId());
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("id", v.id()).addValue("role", v.roleType())
                .addValue("project", v.projectId(), java.sql.Types.VARCHAR)
                .addValue("merchant", v.merchantId(), java.sql.Types.VARCHAR)
                .addValue("zone", LocalZone.ID.getId())
                .addValue("from", Date.valueOf(scope.from().minusDays(1)))
                .addValue("to", Date.valueOf(scope.to().plusDays(1)));
        List<SpecificConfig> specific = jdbc.query("""
                SELECT project_id, merchant_id, effective_from, activated_at, status, updated_at FROM bar_commission_rate_configs
                 WHERE id <> :id AND is_draft = FALSE AND status IN ('active', 'inactive') AND role_type = :role
                """, params, (rs, i) -> new SpecificConfig(rs.getString("project_id"), rs.getString("merchant_id"),
                        rs.getObject("effective_from", LocalDate.class), instant(rs.getTimestamp("activated_at")),
                        "inactive".equals(rs.getString("status")) ? rs.getTimestamp("updated_at").toInstant() : null))
                .stream().filter(r -> rank(r.projectId(), r.merchantId()) > rank).toList();
        Map<String, String> governing = repository.governingConfigs(DOCUMENT_TYPE);
        Map<String, CommissionRateVersion> governingRows = new HashMap<>();
        Set<String> governingIds = new TreeSet<>(governing.values());
        if (!governingIds.isEmpty()) {
            jdbc.query(BASE_SQL + " WHERE r.id IN (:ids)", Map.of("ids", governingIds), (rs, i) -> row(rs))
                    .forEach(g -> governingRows.put(g.id(), g));
        }
        List<CommissionCandidate> candidates = new ArrayList<>();
        // SQL 按开台营业日或下单自然日前后各放一天粗筛，再逐笔按营业日与时刻精筛（同 BusinessDayResolver#barCommissionIdsInMonth）。
        jdbc.query("""
                SELECT c.id, c.sales_staff_id, c.commission_base_cent, c.commission_amount_cent, c.commission_rate_bp, b.settlement_status,
                       b.bill_no, src.business_date AS session_business_date, ts.opened_at, b.bar_id,
                       o.commission_rate_snapshot -> c.sales_role_type ->> 'id' AS locked_rate_id,
                       COALESCE(b.merchant_id, b.bar_id) AS merchant_id, m.project_id, o.created_at AS ordered_at
                  FROM bar_commission_current c
                  JOIN bar_bills b ON b.id = c.bill_id
                  JOIN bar_orders o ON o.id = b.order_id
                  LEFT JOIN bar_order_service_sources src ON src.order_id = b.order_id
                  LEFT JOIN bar_table_sessions ts ON ts.id = src.session_id
                  LEFT JOIN merchants m ON m.id = COALESCE(b.merchant_id, b.bar_id)
                 WHERE c.status NOT IN ('void', 'cancelled')
                   AND c.sales_role_type = :role
                   AND c.sales_staff_id IS NOT NULL
                   AND (CAST(:merchant AS VARCHAR) IS NULL OR COALESCE(b.merchant_id, b.bar_id) = :merchant)
                   AND (CAST(:project AS VARCHAR) IS NULL OR m.project_id = :project)
                   AND COALESCE(src.business_date, (o.created_at AT TIME ZONE :zone)::date) BETWEEN :from AND :to
                 ORDER BY c.id
                 FOR SHARE OF b
                """, params, rs -> {
                    Date session = rs.getDate("session_business_date");
                    String bar = rs.getString("bar_id");
                    Instant at = rs.getTimestamp("opened_at") != null ? rs.getTimestamp("opened_at").toInstant()
                            : rs.getTimestamp("ordered_at").toInstant();
                    LocalDate day = session != null ? session.toLocalDate()
                            : businessDays.businessDate(null, bar, rs.getTimestamp("ordered_at").toInstant());
                    String project = rs.getString("project_id");
                    if (!scope.covers(day, at) || !scope.coversProject(project)) {
                        return;
                    }
                    String merchant = rs.getString("merchant_id");
                    boolean governedElsewhere = specific.stream().anyMatch(r -> (r.projectId() == null || r.projectId().equals(project))
                            && (r.merchantId() == null || r.merchantId().equals(merchant)) && governs(r, bar, day, at));
                    String id = rs.getString("id");
                    CommissionRateVersion retroed = governingRows.get(governing.get(id));
                    if (governedElsewhere || (retroed != null && rank(retroed.projectId(), retroed.merchantId()) > rank)) {
                        return;
                    }
                    String originalLabel = retroed != null ? RetroText.bps(retroed.rateBp()) + "（已追溯）"
                            : RetroText.bps(rs.getInt("commission_rate_bp"));
                    candidates.add(new CommissionCandidate(id, rs.getString("sales_staff_id"), rs.getLong("commission_base_cent"),
                            rs.getLong("commission_amount_cent"), rs.getString("bill_no"), day, bar, merchant, project,
                            retroed == null ? rs.getString("locked_rate_id") : retroed.id(), originalLabel, "settled".equals(rs.getString("settlement_status"))));
                });
        return candidates;
    }

    /**
     * 更具体的配置当时是否管这一笔：起＝生效起始日期空、早于该营业日，或等于该营业日且不是「启用时刻所属营业日也是这天而单早于启用时刻」；止＝没停用、
     * 停用时刻所属营业日晚于该营业日，或等于该营业日而单早于停用时刻。只有启用、停用当天才看时刻（追-34）。
     */
    private boolean governs(SpecificConfig r, String bar, LocalDate day, Instant at) {
        boolean started = r.effectiveFrom() == null || r.effectiveFrom().isBefore(day)
                || (r.effectiveFrom().equals(day) && !(r.activatedAt() != null && at != null
                && businessDays.businessDate(null, bar, r.activatedAt()).equals(day) && at.isBefore(r.activatedAt())));
        if (!started) {
            return false;
        }
        if (r.inactivatedAt() == null) {
            return true;
        }
        LocalDate stopped = businessDays.businessDate(null, bar, r.inactivatedAt());
        return stopped.isAfter(day) || (stopped.equals(day) && at != null && at.isBefore(r.inactivatedAt()));
    }

    /** 比该版本更具体的配置行（非草案；停用的记停用时刻＝被同范围新版本替换或下线的时刻）。 */
    private record SpecificConfig(String projectId, String merchantId, LocalDate effectiveFrom, Instant activatedAt, Instant inactivatedAt) {
    }

    private static int rank(String projectId, String merchantId) {
        return (projectId != null ? 2 : 0) + (merchantId != null ? 1 : 0);
    }

    private static final String BASE_SQL = """
            SELECT r.id, r.project_id, r.merchant_id, r.role_type, r.rate_bp, r.effective_from, r.activated_at, r.status,
                   p.name AS project_name, m.merchant_name, m.project_id AS merchant_project_id
              FROM bar_commission_rate_configs r
              LEFT JOIN projects p ON p.id = r.project_id
              LEFT JOIN merchants m ON m.id = r.merchant_id
            """;
    private static final String VERSION_SQL = BASE_SQL + """
             WHERE r.is_draft = FALSE AND r.status IN ('active', 'inactive') AND r.effective_from IS NOT NULL
               AND (CAST(:id AS VARCHAR) IS NULL OR r.id = :id)
            """;

    /** 原始项目、商户（算具体度与筛单）与名字（拼说明）。 */
    private record CommissionRateVersion(String id, String projectId, String merchantId, String roleType, int rateBp, LocalDate effectiveFrom,
                                         Instant activatedAt, String status, String projectName, String merchantName,
                                         String merchantProjectId) {
    }

    private static CommissionRateVersion row(java.sql.ResultSet rs) throws java.sql.SQLException {
        return new CommissionRateVersion(rs.getString("id"), rs.getString("project_id"), rs.getString("merchant_id"), rs.getString("role_type"),
                rs.getInt("rate_bp"), rs.getObject("effective_from", LocalDate.class), instant(rs.getTimestamp("activated_at")),
                rs.getString("status"), rs.getString("project_name"), rs.getString("merchant_name"), rs.getString("merchant_project_id"));
    }

    private CommissionRateVersion find(String configId) {
        List<CommissionRateVersion> rows = jdbc.query(VERSION_SQL, new MapSqlParameterSource().addValue("id", configId, java.sql.Types.VARCHAR),
                (rs, i) -> row(rs));
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /** RetroVersion：只按商户配的取商户所属综合体（范围闸要用），两者都空才是全平台默认（已-11、追-35）；说明全中文、不露编号（已-15）。 */
    private static RetroVersion retroVersion(CommissionRateVersion v) {
        String where = v.projectId() == null && v.merchantId() == null ? "全平台默认"
                : v.merchantId() == null ? v.projectName()
                : v.projectId() == null ? v.merchantName()
                : v.projectName() + " · " + v.merchantName();
        String value = RetroText.bps(v.rateBp());
        String summary = FEE_LABEL + "：" + where + " · " + ("sales".equals(v.roleType()) ? "销售人员" : "非销售人员") + " · " + value;
        return new RetroVersion(CONFIG_TYPE, v.id(), summary, v.effectiveFrom(), v.activatedAt(),
                v.projectId() != null ? v.projectId() : v.merchantProjectId(), v.merchantId(), "inactive".equals(v.status()), value);
    }

    private static Instant instant(Timestamp value) {
        return value == null ? null : value.toInstant();
    }
}
