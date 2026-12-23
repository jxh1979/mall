package com.complex.platform.ops.golive;

// 文件版本：V0.01

import com.complex.platform.bar.BarDepositRuleRecord;
import com.complex.platform.bar.BarEntryService;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.compliance.ComplianceService;
import com.complex.platform.evidence.AuditDisplayNames;
import com.complex.platform.governance.JdbcSensitiveOperationRangeRepository;
import com.complex.platform.parking.ParkingCreditService;
import com.complex.platform.parking.ParkingService;
import com.complex.platform.settlement.DistributionSchemeService;
import com.complex.platform.settlement.JdbcSettlementTransactionRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/** 上线流程自动核对：门店与现场（第 1058 条 1058-R2）。 */
@Component
class SiteGoLiveChecks implements GoLiveChecks {

    /** 本综合体的在营酒吧（商户别名 m）；两个参数都是综合体编号。 */
    static final String OPEN_BAR = "m.merchant_type = 'bar' AND " + SalesGoLiveChecks.IN_BUSINESS;
    /** 在职员工（档案别名 p、账号别名 u）：已审核、在职或试用，账号在用。 */
    static final String ON_JOB = "p.status = 'active' AND p.registration_status = 'approved' AND p.employment_status IN ('employed', 'trial')"
            + " AND p.archived_at IS NULL AND p.delete_status <> 'approved' AND u.status = 'active'";

    /** 全平台一份或按综合体的参数：名称、现在生效的那一行是否填了上下限（各表都约束上限与下限同填同空，查下限即可）；没有行也算没定。 */
    private static final String[][] BOUNDS = {
            {"合同押金收取月数", "SELECT min_months IS NOT NULL FROM contract_deposit_policy WHERE scope_id = 'global'"},
            {"合同押金退还等待期", scoped("contract_deposit_refund_wait_policy", "min_days", "")},
            {"合同审批级数", "SELECT bool_and(min_main_levels IS NOT NULL) FROM (SELECT DISTINCT ON (contract_type) min_main_levels FROM contract_approval_flows"
                    + " WHERE active AND (project_id = :p OR project_id IS NULL) ORDER BY contract_type, (project_id IS NULL)) f"},
            {"高价值判定阈值", "SELECT high_value_threshold_min_cent IS NOT NULL FROM high_value_thresholds"
                    + " WHERE status = 'active' AND NOT is_draft AND project_id IS NULL AND merchant_id IS NULL"},
            {"分红代扣税率", "SELECT min_bps IS NOT NULL AND rounding_mode IS NOT NULL FROM dividend_tax_rate_versions WHERE status = 'approved'"
                    + " AND (effective_from IS NULL OR effective_from <= :today) ORDER BY effective_from DESC NULLS LAST LIMIT 1"},
            {"通票凑整允许误差", "SELECT rounding_tolerance_min_cent IS NOT NULL FROM ticket_combo_discount_configs"
                    + " WHERE status = 'active' AND NOT is_draft AND project_id IS NULL"},
            {"通票分账档位比例", "SELECT bool_and(min_bps IS NOT NULL) FROM ticket_distribution_participant_tiers WHERE version_id = :scheme"},
            {"通票分账调整通告期", "SELECT min_value IS NOT NULL FROM ticket_distribution_notice_period WHERE status = 'active' AND NOT is_draft"},
            {"短期经营激励期限", "SELECT special_approval_term_min_value IS NOT NULL FROM ticket_distribution_configs WHERE status = 'active' AND NOT is_draft"
                    + " AND (project_id = :p OR project_id IS NULL) ORDER BY (project_id IS NULL) LIMIT 1"},
            {"账单异议期", scoped("settlement_objection_period_policy", "min_days", " AND status = 'active' AND NOT is_draft")},
            {"对账差异停留时限", "SELECT count(*) = 2 FROM finance_reconciliation_stage_limits WHERE project_id = :p"},
            {"会员等级滚动统计周期", level("level_rolling_months")},
            {"会员等级保护期", level("level_protection_months")},
            {"会员降级提前通知天数", level("level_notice_days")},
            {"一年内注销与注册合计次数", "SELECT min_threshold IS NOT NULL FROM customer_churn_alert_settings WHERE id = 'global'"},
            {"会员受限时长", scoped("customer_restriction_settings", "min_days", "")},
            {"一晚出入次数预警", scoped("customer_frequent_entry_alert_settings", "night_min", "")},
            {"连续两日出入次数预警", scoped("customer_frequent_entry_alert_settings", "two_day_min", "")},
            {"门票到期提醒提前量", scoped("ticket_expiry_reminder_policies", "min_hours", "")},
            {"订台到店提醒提前量", scoped("bar_arrival_reminder_policies", "min_minutes", "")},
            {"存酒有效期", bottle("validity_days", "'project:' || :p")},
            {"存酒转存次数", bottle("max_renewals", "'project:' || :p")},
            {"人工核实取酒的消费笔数", "SELECT min_orders IS NOT NULL FROM saved_bottle_manual_pickup_policy WHERE project_id IN (:p, 'global')"
                    + " ORDER BY (project_id = 'global') LIMIT 1"},
            {"补录期限", scoped("manual_backfill_policies", "window_min_days", "")},
            {"补录录音提前量", scoped("manual_backfill_policies", "lead_min_minutes", "")},
            {"游乐项目抽检间隔", scoped("amusement_spot_check_policies", "min_minutes", "")}};

    private final JdbcTemplate jdbc;
    private final ParkingService parking;
    private final ParkingCreditService parkingCredits;
    private final JdbcSettlementTransactionRepository transactions;
    private final JdbcSensitiveOperationRangeRepository sensitiveRanges;
    private final DistributionSchemeService distributionSchemes;
    private final ComplianceService compliance;
    private final AuditDisplayNames names;

    SiteGoLiveChecks(JdbcTemplate jdbc, ParkingService parking, ParkingCreditService parkingCredits, JdbcSettlementTransactionRepository transactions,
            JdbcSensitiveOperationRangeRepository sensitiveRanges, DistributionSchemeService distributionSchemes, ComplianceService compliance,
            AuditDisplayNames names) {
        this.jdbc = jdbc;
        this.parking = parking;
        this.parkingCredits = parkingCredits;
        this.transactions = transactions;
        this.sensitiveRanges = sensitiveRanges;
        this.distributionSchemes = distributionSchemes;
        this.compliance = compliance;
        this.names = names;
    }

    @Override
    public Map<String, Function<String, List<String>>> byKey() {
        return Map.ofEntries(Map.entry("deposit_rules", this::depositRules),
                Map.entry("parking_rates", this::parkingRates),
                Map.entry("sensitive_range", this::sensitiveRange),
                Map.entry("redeem_devices", this::redeemDevices),
                Map.entry("work_phones", this::workPhones),
                Map.entry("wine_storage", this::wineStorage),
                Map.entry("alarm_deadlines", this::alarmDeadlines),
                Map.entry("penalty_bounds", this::penaltyBounds),
                Map.entry("holidays", this::holidays),
                Map.entry("parameter_bounds", this::parameterBounds));
    }

    /** 每家在营酒吧有在用的定金规则；在用台位按业务同样的先后（台型规则先于全店规则，同范围取最新）取规则，算出的定金大于 0。台型没有适用规则或已停用（登记成 0）＝不开放自助订台，不算缺。 */
    private List<String> depositRules(String projectId) {
        return jdbc.query("""
                SELECT m.merchant_name, t.table_name, t.min_consumption_cent, r.mode, r.ratio_bps,
                       EXISTS (SELECT 1 FROM bar_deposit_rules a WHERE a.bar_id = m.id AND a.enabled) AS has_rule
                  FROM merchants m LEFT JOIN bar_tables t ON t.bar_id = m.id AND t.status = 'active'
                  LEFT JOIN LATERAL (SELECT d.* FROM bar_deposit_rules d WHERE d.bar_id = m.id AND d.enabled
                       AND (d.scope_type = 'bar' OR (d.scope_type = 'table_type' AND d.scope_id = t.table_type))
                       ORDER BY d.scope_type DESC, d.created_at DESC, d.id LIMIT 1) r ON TRUE
                 WHERE\s""" + OPEN_BAR + " ORDER BY m.merchant_name, m.id, t.table_name", (rs, n) -> {
                    String shop = "「" + rs.getString("merchant_name") + "」";
                    if (!rs.getBoolean("has_rule")) {
                        return shop + "还没有在用的订台定金规则";
                    }
                    // 只有按低消比例收的才会算出 0：固定金额要么大于 0，要么是停用。
                    int ratio = rs.getInt("ratio_bps");
                    if (ratio == 0 || BarEntryService.depositAmountCent(new BarDepositRuleRecord(null, null, null, null, null, rs.getString("mode"), null,
                            ratio, 0, true, null, null), rs.getLong("min_consumption_cent")) > 0) {
                        return null;
                    }
                    return shop + "的「" + rs.getString("table_name") + "」按现在的规则算出来定金是 0";
                }, projectId, projectId).stream().filter(Objects::nonNull).distinct().toList();
    }

    private List<String> parkingRates(String projectId) {
        List<String> missing = new ArrayList<>();
        if (unset(() -> parking.requirePolicy(projectId))) {
            missing.add("停车收费标准和抵免参数还没填");
        }
        List<String> companies = transactions.findProjectCompanies(projectId);
        if (companies.size() != 1) {
            missing.add("要恰好一家城市项目公司关联本综合体，现在 " + companies.size() + " 家");
        } else if (unset(() -> parkingCredits.hourPrice(companies.getFirst()))) {
            missing.add("「" + jdbc.queryForObject("SELECT entity_name FROM business_entities WHERE id = ?", String.class, companies.getFirst())
                    + "」的停车抵免每小时内部结算价要恰好一条在用，现在不是");
        }
        return missing;
    }

    private List<String> sensitiveRange(String projectId) {
        return sensitiveRanges.find(projectId).isPresent() ? List.of() : List.of("还没填本综合体的中心位置和允许办理敏感操作的半径");
    }

    /**
     * 能核销的设备＝扫码设备、检票闸机、平板、一体机、工作手机（安检 X 光、人脸扫描、其他现场设备不核销），综合体认定同 JdbcTerminalDeviceRepository。
     * 赠饮、实物、专属商户的权益只能在绑定该商户的设备上兑付（TicketVerificationService.enforceProviderMerchantMatch、
     * InternalSettlementPriceResolver.providerRedeemed），有这类在用权益的商户须各有一台。
     */
    private List<String> redeemDevices(String projectId) {
        List<String> merchants = jdbc.queryForList("""
                SELECT d.merchant_id FROM terminal_devices d LEFT JOIN merchants m ON m.id = d.merchant_id
                  LEFT JOIN spaces s ON s.id = d.bound_space_id LEFT JOIN staff_profiles p ON p.id = d.staff_id
                 WHERE d.status = 'bound' AND d.terminal_type IN ('scanner', 'ticket_gate', 'tablet', 'kiosk', 'staff_work_phone')
                   AND CASE WHEN NULLIF(btrim(d.bound_space_id), '') IS NOT NULL THEN s.project_id
                            WHEN NULLIF(btrim(d.merchant_id), '') IS NOT NULL THEN m.project_id ELSE p.project_id END = ?
                """, String.class, projectId);
        List<String> missing = new ArrayList<>();
        if (merchants.isEmpty()) {
            missing.add("本综合体还没有在用的核销设备");
        }
        jdbc.query("""
                SELECT DISTINCT m.id, m.merchant_name FROM entitlement_templates e JOIN merchants m ON m.id = COALESCE(e.exclusive_merchant_id, e.merchant_id)
                 WHERE e.status = 'active' AND e.archived_at IS NULL
                   AND (e.entitlement_type = 'gift_drink' OR e.entitlement_kind = 'physical' OR e.exclusive_merchant_id IS NOT NULL)
                   AND\s""" + SalesGoLiveChecks.IN_BUSINESS + " ORDER BY m.merchant_name", rs -> {
                    if (!merchants.contains(rs.getString("id"))) {
                        missing.add("「" + rs.getString("merchant_name") + "」要兑付自己的权益，还没有绑定本店的在用核销设备");
                    }
                }, projectId, projectId);
        return missing;
    }

    /** 下班归还后手机记录仍挂在本人名下，照样算有；报修、挂失、离职待归还的不算。 */
    private List<String> workPhones(String projectId) {
        List<String> users = jdbc.queryForList("SELECT p.user_id FROM staff_profiles p JOIN access_users u ON u.id = p.user_id WHERE p.project_id = ? AND "
                + ON_JOB + " AND NOT EXISTS (SELECT 1 FROM terminal_devices d WHERE d.terminal_type = 'staff_work_phone'"
                + " AND d.status IN ('bound', 'returned') AND d.staff_id = p.id) ORDER BY p.user_id", String.class, projectId);
        return users.isEmpty() ? List.of() : List.of("这些在职员工还没有绑定本人的工作手机：" + GoLiveChecks.people(names, users));
    }

    private List<String> wineStorage(String projectId) {
        return jdbc.query("SELECT m.merchant_name, count(w.id) AS n FROM merchants m LEFT JOIN warehouses w ON w.project_id = ?"
                + " AND w.merchant_id = m.id AND w.warehouse_type = 'saved_bottle' AND w.status = 'active' WHERE " + OPEN_BAR
                + " GROUP BY m.id, m.merchant_name HAVING count(w.id) <> 1 ORDER BY m.merchant_name", (rs, n) -> "「" + rs.getString("merchant_name") + "」"
                + (rs.getInt("n") == 0 ? "还没有在用的存酒库房" : "有 " + rs.getInt("n") + " 个在用的存酒库房，只能留 1 个"), projectId, projectId, projectId);
    }

    /** 告警响应时限全平台一套：四类设备 × 三级。 */
    private List<String> alarmDeadlines(String projectId) {
        return jdbc.query("""
                SELECT t.name AS type_name, p.name AS priority_name
                  FROM (VALUES (1, 'elevator', '电梯扶梯'), (2, 'hvac', '暖通空调'), (3, 'power', '配电供电'), (4, 'water_fire', '给排水消防')) t(n, code, name)
                 CROSS JOIN (VALUES (1, 'urgent', '紧急'), (2, 'high', '高'), (3, 'normal', '普通')) p(n, code, name)
                 WHERE NOT EXISTS (SELECT 1 FROM facility_alarm_response_policies r WHERE r.alarm_type = t.code AND r.priority = p.code AND r.active)
                 ORDER BY t.n, p.n
                """, (rs, n) -> "「" + rs.getString("type_name") + "」的「" + rs.getString("priority_name") + "」告警还没定响应时限");
    }

    private List<String> penaltyBounds(String projectId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM merchant_penalty_point_bounds WHERE project_id = ?)", Boolean.class,
                projectId)) ? List.of() : List.of("还没定商户每次扣分的上限和下限");
    }

    private List<String> holidays(String projectId) {
        LocalDate today = LocalDate.now(LocalZone.ID);
        List<Integer> recorded = jdbc.queryForList("SELECT DISTINCT holiday_year FROM holiday_calendar", Integer.class);
        return Stream.of(today.getYear(), GoLiveChecks.calendarYear(today)).distinct().filter(y -> !recorded.contains(y)).map(y -> y + " 年的法定节假日还没录入").toList();
    }

    /** 逐张参数表查现在生效的那一行有没有上下限（BSM:521「须同时配置上下限」）；按综合体的不分有没有该项业务，用不到的整项标不适用。 */
    private List<String> parameterBounds(String projectId) {
        LocalDate today = LocalDate.now(LocalZone.ID);
        String sql = Stream.of(BOUNDS).map(b -> "SELECT '" + b[0] + "' AS label, (" + b[1] + ") AS filled").collect(Collectors.joining(" UNION ALL "));
        List<String> blank = new ArrayList<>(new NamedParameterJdbcTemplate(jdbc).queryForList("SELECT label FROM (" + sql + ") x WHERE filled IS NOT TRUE",
                Map.of("p", projectId, "today", today, "scheme", distributionSchemes.effectiveVersionId(projectId, Instant.now())), String.class));
        if (compliance.listItemTypeConfigs().stream().anyMatch(config -> config.warningMinMonths() == null)) {
            blank.add("证照到期预警提前月数");
        }
        List<String> missing = new ArrayList<>();
        if (!blank.isEmpty()) {
            missing.add("这些参数还没定上限和下限：" + String.join("、", blank));
        }
        jdbc.query("""
                SELECT merchant_name, blank FROM (SELECT m.merchant_name, concat_ws('、',
                    CASE WHEN m.pending_clear_alert_min_minutes IS NULL THEN '待清台提醒时长' END,
                    CASE WHEN m.pour_loss_rate_min_pct IS NULL THEN '出酒损耗率' END,
                    CASE WHEN m.table_transfer_limit_min IS NULL THEN '转台次数' END,
                    CASE WHEN m.arrived_hold_extension_min_minutes IS NULL THEN '到店后保留时长' END,
                    CASE WHEN m.staff_booking_no_show_limit_min_pct IS NULL THEN '员工代订爽约率' END,
                    CASE WHEN (SELECT r.min_value FROM saved_bottle_renewal_policy r WHERE r.policy_key = 'extension_days'
                        AND r.scope_id IN ('bar:' || m.id, 'global') ORDER BY (r.scope_id = 'global') LIMIT 1) IS NULL THEN '存酒转存顺延天数' END) AS blank
                  FROM merchants m WHERE\s""" + OPEN_BAR + ") x WHERE blank <> '' ORDER BY merchant_name",
                rs -> { missing.add("「" + rs.getString("merchant_name") + "」还没定上限和下限：" + rs.getString("blank")); }, projectId, projectId);
        jdbc.query("""
                SELECT t.ticket_name FROM ticket_types t WHERE t.project_id = ? AND t.bar_id IS NULL AND t.status = 'published' AND t.archived_at IS NULL
                   AND t.delete_status = 'none' AND NOT EXISTS (SELECT 1 FROM ticket_type_gift_floors f WHERE f.ticket_type_id = t.id)
                   AND EXISTS (SELECT 1 FROM ticket_type_entitlements b JOIN entitlement_templates e ON e.id = b.entitlement_template_id AND e.archived_at IS NULL
                         JOIN merchants m ON m.id = e.merchant_id AND m.merchant_type = 'bar' WHERE b.ticket_type_id = t.id) ORDER BY t.ticket_name
                """, rs -> { missing.add("通票「" + rs.getString("ticket_name") + "」还没定每张最低赠酒杯数的上限和下限"); }, projectId);
        if (none("bar_payroll_rules WHERE rule_kind = 'charge' AND project_id = ? AND status = 'approved' AND effective_from <= ?", projectId, today)) {
            missing.add("卡座服务费的收费比例还没有已生效的规则");
        }
        if (none("amusement_business_day_configs WHERE project_id = ? AND status = 'approved' AND effective_at <= now()", projectId)) {
            missing.add("综合体营业日的起止时刻还没有已生效的规则");
        }
        return missing;
    }

    private boolean none(String from, Object... args) {
        return !Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM " + from + ")", Boolean.class, args));
    }

    /** 业务判断因「还没配」报 409 的算还差；别的错照常抛出。 */
    private static boolean unset(Runnable judge) {
        try {
            judge.run();
            return false;
        } catch (ApiException exception) {
            if (exception.status() != HttpStatus.CONFLICT) {
                throw exception;
            }
            return true;
        }
    }

    /** 按综合体一行、没有就用全平台行的参数表。 */
    private static String scoped(String table, String column, String filter) {
        return "SELECT " + column + " IS NOT NULL FROM " + table + " WHERE project_id IN (:p, '__global__')" + filter
                + " ORDER BY (project_id = '__global__') LIMIT 1";
    }

    private static String level(String kind) {
        return "SELECT payload->>'minimumValue' IS NOT NULL FROM ticket_reward_config_versions WHERE kind = '" + kind + "' AND status = 'approved'"
                + " AND approved_at <= effective_at AND effective_at <= now() ORDER BY effective_at DESC LIMIT 1";
    }

    private static String bottle(String key, String scope) {
        return "SELECT min_value IS NOT NULL FROM saved_bottle_renewal_policy WHERE policy_key = '" + key + "' AND scope_id IN (" + scope + ", 'global')"
                + " ORDER BY (scope_id = 'global') LIMIT 1";
    }
}
