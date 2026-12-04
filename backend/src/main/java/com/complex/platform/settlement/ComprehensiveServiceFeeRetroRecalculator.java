package com.complex.platform.settlement;

// 文件版本：V0.01

import com.complex.platform.finance.FinanceService;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DH 段第 395 条 SVC-R3（追-1、追-11、追-16、追-17、追-19、追-27、追-32、追-34、追-37、追-38、追-44、追-65、追-66、追-70～追-72、追-75、追-104、
 * 追-105、追-109、追-192）：门票综合服务费（comprehensive_service_fee_configs）的追溯重算器。版本写了酒吧的归单店票那一半（{@link SingleBarServiceFeeRetro}，
 * 单店票发布须有本项目本酒吧已转正的规则，BSM:755「不自动继承酒吧通票的默认比例」），没写酒吧的归通票那一半（{@link PassServiceFeeRetro}，池快照只按这一种固化）。
 * 差 0 的月也要换版（月中只改封顶、当时没封到，跳过就等于白批，追-109）。
 * SVC-R11（追-127、追-128）已并入 EC-R7：通票含某酒吧有价权益须同时含该酒吧入场的上架闸只在 ticketing 的 PassBarEntryCheck 一处；专属有价权益逐笔抽服务费那支
 * （SettlementSettledConsumer）照留，平时与追溯都不为它另写代码。
 */
@Component
public class ComprehensiveServiceFeeRetroRecalculator implements SettlementConfigRetroRecalculator {

    static final String CONFIG_TYPE = "comprehensive_service_fee";
    static final String FEE_LABEL = "门票综合服务费";

    private final NamedParameterJdbcTemplate jdbc;
    private final SingleBarServiceFeeRetro singleBar;
    private final PassServiceFeeRetro pass;
    private final FinanceService financeService;

    public ComprehensiveServiceFeeRetroRecalculator(NamedParameterJdbcTemplate jdbc, SingleBarServiceFeeRetro singleBar, PassServiceFeeRetro pass,
                                                    FinanceService financeService) {
        this.jdbc = jdbc;
        this.singleBar = singleBar;
        this.pass = pass;
        this.financeService = financeService;
    }

    @Override
    public String configType() {
        return CONFIG_TYPE;
    }

    @Override
    public String feeLabel() {
        return FEE_LABEL;
    }

    @Override
    public boolean keepsUnchanged() {
        return true;
    }

    @Override
    public String poolComponent() {
        return PassServiceFeeRetro.COMPONENT;
    }

    @Override
    public List<RetroVersion> versions() {
        return jdbc.query(VERSION_SQL + " ORDER BY c.effective_from DESC, c.id",
                new MapSqlParameterSource().addValue("id", null, java.sql.Types.VARCHAR), (rs, i) -> retroVersion(rs));
    }

    /** 与执行时取版本同一条，不看是否还在生效（等批期间被替换照申请那一版，追-1、追-32）。 */
    @Override
    public RetroVersion version(String configId) {
        List<RetroVersion> rows = jdbc.query(VERSION_SQL, new MapSqlParameterSource().addValue("id", configId, java.sql.Types.VARCHAR),
                (rs, i) -> retroVersion(rs));
        return rows.isEmpty() ? null : rows.getFirst();
    }

    @Override
    public List<RetroDocument> documents(RetroScope scope) {
        SingleBarServiceFeeRetro.FeeVersion v = feeVersion(scope.version().configId());
        if (v == null) {
            return List.of();
        }
        return v.merchantId() != null ? singleBar.documents(scope, v) : pass.documents(scope, v);
    }

    /** 单店：只查有单据的那家酒吧，与门票月结过账前所查同两类（追-19、追-75）；通票：有单据的综合体在卖票那几天。没有单据返回空。 */
    @Override
    public List<String> nonFinalDays(RetroScope scope, List<RetroDocument> docs) {
        if (docs.isEmpty()) {
            return List.of();
        }
        if (scope.version().merchantId() == null) {
            return pass.nonFinalDays(docs);
        }
        return financeService.nonFinalDays(scope.version().merchantId(), null, scope.from(), scope.to(), RetroGates.FINAL_CATEGORIES);
    }

    /** 单店为空（没出账的月直接并进当月账单）；通票：前面月份的单没出。 */
    @Override
    public List<String> executeBlockers(RetroScope scope, List<RetroDocument> docs, YearMonth executionMonth) {
        return scope.version().merchantId() == null ? pass.executeBlockers(docs, executionMonth) : List.of();
    }

    @Override
    public Map<String, Long> poolIncreases(RetroScope scope, List<RetroDocument> docs) {
        return scope.version().merchantId() == null ? pass.poolIncreases(docs) : Map.of();
    }

    @Override
    public String apply(RetroExecution exec, RetroDocument doc) {
        if (PassServiceFeeRetro.DOCUMENT_TYPE.equals(doc.documentType())) {
            return pass.apply(exec, doc);
        }
        return singleBar.apply(exec, doc, feeVersion(exec.scope().version().configId()));
    }

    @Override
    public void afterApply(RetroExecution exec, List<RetroDocument> docs) {
        if (exec.scope().version().merchantId() == null) {
            pass.afterApply(exec);
        }
    }

    @Override
    public Map<String, RetroReversed> reversed(String applicationId) {
        return singleBarApplication(applicationId) ? singleBar.reversed(applicationId) : pass.reversed(applicationId);
    }

    /** 单店「（已出账的月另收另退，没出账的月并进当月账单）」；通票「（差额列入 2026 年 12 月分账单，按付账日收付）」（追-65）。 */
    @Override
    public String settledNote(String applicationId, LocalDate executedOn) {
        return singleBarApplication(applicationId) ? "（已出账的月另收另退，没出账的月并进当月账单）"
                : "（差额列入 " + RetroText.month(YearMonth.from(executedOn)) + "分账单，按付账日收付）";
    }

    /** 单店给该酒吧的汇总短信正文（追-44；方向按酒吧补交写）；通票用通用写法。 */
    @Override
    public String merchantNotice(String applicationId, String merchantId) {
        Map<String, Object> app = application(applicationId);
        if (app == null || !singleBarApplication(applicationId)) {
            return null;
        }
        RetroVersion v = version((String) app.get("config_id"));
        Set<String> originals = new LinkedHashSet<>();
        jdbc.query("""
                SELECT DISTINCT x.prev_config_id, c.fee_bps, c.fixed_amount_cent, c.monthly_cap_amount_cent
                  FROM single_bar_service_fee_ticket_retros x JOIN single_bar_service_fee_months m ON m.id = x.month_id
                  LEFT JOIN comprehensive_service_fee_configs c ON c.id = x.prev_config_id
                 WHERE x.application_id = :app AND m.bar_merchant_id = :bar ORDER BY x.prev_config_id
                """, new MapSqlParameterSource().addValue("app", applicationId).addValue("bar", merchantId), rs -> {
            originals.add(rs.getObject("fee_bps") == null && rs.getObject("fixed_amount_cent") == null ? "原来没配"
                    : new SingleBarServiceFeeRetro.FeeVersion(null, null, null, null, rs.getInt("fee_bps"), rs.getObject("fixed_amount_cent", Long.class),
                    rs.getObject("monthly_cap_amount_cent", Long.class)).valueLabel());
        });
        String change = (originals.isEmpty() ? "原来的" : String.join("、", originals)) + " 改 " + (v == null ? "" : v.valueLabel());
        String range = RetroText.date(((java.sql.Date) app.get("retro_from")).toLocalDate()) + "至"
                + RetroText.date(((java.sql.Date) app.get("retro_to")).toLocalDate());
        return singleBar.merchantNotice(applicationId, merchantId, change, range);
    }

    /** 冲小的异议截止取原账单的（追-122），新开账单按追溯补退规则推算（返回空）。 */
    @Override
    public LocalDate merchantObjectionDeadline(String applicationId, String merchantId) {
        return singleBarApplication(applicationId) ? singleBar.objectionDeadline(applicationId, merchantId) : null;
    }

    /** SVC-R9：某计费月的每张票；月不是该申请的单据返回 null。 */
    SingleBarServiceFeeRetro.RetroServiceFeeTicketPage tickets(String applicationId, boolean executed, RetroScope scope, String monthId, int page,
                                                               int size) {
        boolean listed = Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM settlement_config_retro_items WHERE application_id = :app AND document_id = :m AND document_type = :type)
                """, new MapSqlParameterSource().addValue("app", applicationId).addValue("m", monthId)
                .addValue("type", SingleBarServiceFeeRetro.DOCUMENT_TYPE), Boolean.class));
        if (!listed) {
            return null;
        }
        return singleBar.tickets(applicationId, executed, scope, scope == null ? null : feeVersion(scope.version().configId()), monthId, page, size);
    }

    // ================= 版本 =================

    /** 申请的版本对应的配置行；不在口径内返回 null。 */
    SingleBarServiceFeeRetro.FeeVersion feeVersion(String configId) {
        List<SingleBarServiceFeeRetro.FeeVersion> rows = jdbc.query(VERSION_SQL, new MapSqlParameterSource().addValue("id", configId,
                java.sql.Types.VARCHAR), (rs, i) -> new SingleBarServiceFeeRetro.FeeVersion(rs.getString("id"), rs.getString("project_id"),
                rs.getString("merchant_id"), rs.getString("ticket_type_id"), rs.getInt("fee_bps"), rs.getObject("fixed_amount_cent", Long.class),
                rs.getObject("monthly_cap_amount_cent", Long.class)));
        return rows.isEmpty() ? null : rows.getFirst();
    }

    private Map<String, Object> application(String applicationId) {
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT config_id, retro_from, retro_to FROM settlement_config_retro_applications WHERE id = :id
                """, new MapSqlParameterSource("id", applicationId));
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /** 申请的版本写了酒吧＝单店票那一半。 */
    private boolean singleBarApplication(String applicationId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM settlement_config_retro_applications a JOIN comprehensive_service_fee_configs c ON c.id = a.config_id
                                WHERE a.id = :id AND c.merchant_id IS NOT NULL)
                """, new MapSqlParameterSource("id", applicationId), Boolean.class));
    }

    /** 「长沙 · 蓝调酒吧 · 全部票种 · 8%，月封顶 30,000.00 元 · 2026 年 12 月 10 日生效」；全平台默认写「全平台默认」（追-66）。 */
    private static RetroVersion retroVersion(java.sql.ResultSet rs) throws java.sql.SQLException {
        String project = rs.getString("project_id");
        String merchant = rs.getString("merchant_id");
        String type = rs.getString("ticket_type_id");
        SingleBarServiceFeeRetro.FeeVersion v = new SingleBarServiceFeeRetro.FeeVersion(rs.getString("id"), project, merchant, type,
                rs.getInt("fee_bps"), rs.getObject("fixed_amount_cent", Long.class),
                merchant == null ? null : rs.getObject("monthly_cap_amount_cent", Long.class));
        LocalDate effective = rs.getObject("effective_from", LocalDate.class);
        Timestamp activated = rs.getTimestamp("activated_at");
        String summary = (project == null ? "全平台默认" : rs.getString("project_name")) + " · "
                + (merchant == null ? "酒吧通票与组合通票" : rs.getString("merchant_name")) + " · "
                + (type == null ? "全部票种" : rs.getString("ticket_name")) + " · " + v.valueLabel() + " · " + RetroText.date(effective) + "生效";
        return new RetroVersion(CONFIG_TYPE, rs.getString("id"), summary, effective, activated == null ? null : activated.toInstant(), project,
                merchant, "inactive".equals(rs.getString("status")), v.valueLabel());
    }

    /** 曾经生效过的版本：非草案、status 为 active 或 inactive、填了生效起始日期（与 E1-R2 同口径，追-32）。 */
    private static final String VERSION_SQL = """
            SELECT c.id, c.project_id, p.name AS project_name, c.merchant_id, mm.merchant_name, c.ticket_type_id, tt.ticket_name, c.fee_bps,
                   c.fixed_amount_cent, c.monthly_cap_amount_cent, c.effective_from, c.activated_at, c.status
              FROM comprehensive_service_fee_configs c
              LEFT JOIN projects p ON p.id = c.project_id
              LEFT JOIN merchants mm ON mm.id = c.merchant_id
              LEFT JOIN ticket_types tt ON tt.id = c.ticket_type_id
             WHERE c.is_draft = FALSE AND c.status IN ('active', 'inactive') AND c.effective_from IS NOT NULL
               AND (CAST(:id AS VARCHAR) IS NULL OR c.id = :id)
            """;
}
