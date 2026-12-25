package com.complex.platform.ops.golive;

// 文件版本：V0.08

import com.complex.platform.bar.BarDepositRuleRecord;
import com.complex.platform.bar.BarEntryService;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.compliance.ComplianceItemTypeConfigRecord;
import com.complex.platform.compliance.ComplianceService;
import com.complex.platform.compliance.ContractFitoutKeyDates;
import com.complex.platform.evidence.AuditDisplayNames;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.finance.PropertyFeeRateRecord;
import com.complex.platform.governance.JdbcSensitiveOperationRangeRepository;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.parking.ParkingService;
import com.complex.platform.parking.ParkingVoucherSettlement;
import com.complex.platform.settlement.DistributionSchemeService;
import com.complex.platform.settlement.JdbcSettlementTransactionRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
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
            {"欠费清退月数", scoped("contract_deposit_refund_wait_policy", "min_arrears_months", "")},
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
            {"结算规则生效日期范围", scoped("settlement_effective_date_ranges", "earliest_days", " AND status = 'active' AND NOT is_draft")},
            {"现场打折下限", scoped("bar_discount_rules", "min_floor_bps", " AND status = 'active' AND NOT is_draft")},
            {"对账差异停留时限", "SELECT count(*) = 2 FROM finance_reconciliation_stage_limits WHERE project_id = :p"},
            {"会员等级滚动统计周期", level("level_rolling_months")},
            {"会员等级保护期", level("level_protection_months")},
            {"会员降级提前通知天数", level("level_notice_days")},
            {"待追回积分豁免线", level("recovery_waiver", " AND published_at < effective_at")},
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
            {"游乐项目抽检间隔", scoped("amusement_spot_check_policies", "min_minutes", "")},
            {"商户卡退出公示天数", "SELECT TRUE FROM merchant_card_exit_notice_policy WHERE scope_id = 'global'"},
            {"一次性存档条数", "SELECT TRUE FROM archive_batch_limit_settings WHERE project_id = :p"},
            {"综合体通用卡充值赠送比例", level("stored_value_bonus", " AND project_id = :p AND merchant_id IS NULL")},
            // 出厂的 0～100% 是迁移自带的，更新人为空＝没有人填过。
            {"员工扣除合计上限", "SELECT updated_by IS NOT NULL FROM staff_policy_settings WHERE policy_key = 'payroll_penalty_cap_bps' AND scope_id = 'global'"},
            {"线索未跟进提醒天数", "SELECT min_days IS NOT NULL FROM notification_windows WHERE window_key = 'leasing.lead_follow_up'"},
            {"合同续约提醒天数", "SELECT min_days IS NOT NULL FROM notification_windows WHERE window_key = 'contract.renewal'"},
            {"经营指标异常提醒灵敏度", "SELECT min_pct IS NOT NULL FROM analytics_anomaly_config WHERE id = 'default'"}};

    private final JdbcTemplate jdbc;
    private final ParkingService parking;
    private final ParkingVoucherSettlement parkingVouchers;
    private final JdbcSettlementTransactionRepository transactions;
    private final JdbcSensitiveOperationRangeRepository sensitiveRanges;
    private final DistributionSchemeService distributionSchemes;
    private final ComplianceService compliance;
    private final AuditDisplayNames names;
    private final SupervisorReviewService reviews;
    private final FinanceRepository finance;

    SiteGoLiveChecks(JdbcTemplate jdbc, ParkingService parking, ParkingVoucherSettlement parkingVouchers,
            JdbcSettlementTransactionRepository transactions, JdbcSensitiveOperationRangeRepository sensitiveRanges, DistributionSchemeService distributionSchemes, ComplianceService compliance,
            AuditDisplayNames names, SupervisorReviewService reviews, FinanceRepository finance) {
        this.jdbc = jdbc;
        this.parking = parking;
        this.parkingVouchers = parkingVouchers;
        this.transactions = transactions;
        this.sensitiveRanges = sensitiveRanges;
        this.distributionSchemes = distributionSchemes;
        this.compliance = compliance;
        this.names = names;
        this.reviews = reviews;
        this.finance = finance;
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

    /** 每家在营酒吧有在用的定金规则；在用台位按业务同样的先后（台型规则先于全店规则，同范围取最新）取规则，算出的定金大于 0，且规则定了上下限。台型没有适用规则或已停用（登记成 0）＝不开放自助订台，不算缺。 */
    private List<String> depositRules(String projectId) {
        Set<String> missing = new LinkedHashSet<>();
        jdbc.query("""
                SELECT m.merchant_name, t.table_name, t.min_consumption_cent, r.mode, r.ratio_bps,
                       COALESCE(r.fixed_amount_cent, r.ratio_bps) > 0 AND (r.min_deposit_value IS NULL
                           OR (SELECT w.min_cancel_free_minutes IS NULL FROM bar_deposit_rules w WHERE w.bar_id = m.id AND w.enabled AND w.scope_type = 'bar'
                                ORDER BY w.created_at DESC, w.id LIMIT 1)) AS unbounded,
                       EXISTS (SELECT 1 FROM bar_deposit_rules a WHERE a.bar_id = m.id AND a.enabled) AS has_rule
                  FROM merchants m LEFT JOIN bar_tables t ON t.bar_id = m.id AND t.status = 'active'
                  LEFT JOIN LATERAL (SELECT d.* FROM bar_deposit_rules d WHERE d.bar_id = m.id AND d.enabled
                       AND (d.scope_type = 'bar' OR (d.scope_type = 'table_type' AND d.scope_id = t.table_type))
                       ORDER BY d.scope_type DESC, d.created_at DESC, d.id LIMIT 1) r ON TRUE
                 WHERE\s""" + OPEN_BAR + " ORDER BY m.merchant_name, m.id, t.table_name", rs -> {
                    String shop = "「" + rs.getString("merchant_name") + "」";
                    if (!rs.getBoolean("has_rule")) {
                        missing.add(shop + "还没有在用的订台定金规则");
                    }
                    // 免费取消时限不分台型，取消时只取全店规则的（BarEntryService.cancelReservation）。
                    if (rs.getBoolean("unbounded")) {
                        missing.add(shop + "的定金规则还没定上限和下限");
                    }
                    // 只有按低消比例收的才会算出 0：固定金额要么大于 0，要么是停用。
                    int ratio = rs.getInt("ratio_bps");
                    if (ratio > 0 && BarEntryService.depositAmountCent(new BarDepositRuleRecord(null, null, null, null, null, rs.getString("mode"), null,
                            ratio, 0, true, null, null), rs.getLong("min_consumption_cent")) <= 0) {
                        missing.add(shop + "的「" + rs.getString("table_name") + "」按现在的规则算出来定金是 0");
                    }
                }, projectId, projectId);
        return List.copyOf(missing);
    }

    private List<String> parkingRates(String projectId) {
        List<String> missing = new ArrayList<>();
        if (unset(() -> parking.requirePolicy(projectId))) {
            missing.add("停车收费标准和停车抵免券参数还没填（每张抵多久、要多少积分、卖多少钱）");
        }
        List<String> companies = transactions.findProjectCompanies(projectId);
        if (companies.size() != 1) {
            missing.add("要恰好一家城市项目公司关联本综合体，现在 " + companies.size() + " 家");
        } else if (unset(() -> parkingVouchers.hourPrice(companies.getFirst()))) {
            missing.add("「" + jdbc.queryForObject("SELECT entity_name FROM business_entities WHERE id = ?", String.class, companies.getFirst())
                    + "」的停车抵免每小时内部结算价要恰好一条在用，现在不是");
        }
        if (none("parking_vendor_bindings WHERE project_id = ?", projectId)) {
            missing.add("停车系统还没接到本综合体（接口编号没填）");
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
        List<String> missing = new ArrayList<>();
        if (!users.isEmpty()) {
            missing.add("这些在职员工还没有绑定本人的工作手机：" + GoLiveChecks.people(names, users));
        }
        // 清单是空的，每个软件、每个网站都会判违规。
        if (none("mdm_app_whitelist WHERE enabled")) {
            missing.add("预装软件清单还是空的");
        }
        if (none("mdm_site_whitelist WHERE enabled")) {
            missing.add("网站白名单还是空的");
        }
        return missing;
    }

    private List<String> wineStorage(String projectId) {
        return jdbc.query("SELECT m.merchant_name, count(w.id) AS n FROM merchants m LEFT JOIN warehouses w ON w.project_id = ?"
                + " AND w.merchant_id = m.id AND w.warehouse_type = 'saved_bottle' AND w.status = 'active' WHERE " + OPEN_BAR
                + " GROUP BY m.id, m.merchant_name HAVING count(w.id) <> 1 ORDER BY m.merchant_name", (rs, n) -> "「" + rs.getString("merchant_name") + "」"
                + (rs.getInt("n") == 0 ? "还没有在用的存酒库房" : "有 " + rs.getInt("n") + " 个在用的存酒库房，只能留 1 个"), projectId, projectId, projectId);
    }

    /** 都是全平台一套，每格时限都要连同上下限：告警响应时限四类设备 × 三级；商户服务工单处理时限四类 × 四级；设施工单响应和处理时限七类 × 三级（出厂只带 11 格的时限）。 */
    private List<String> alarmDeadlines(String projectId) {
        List<String> missing = new ArrayList<>(jdbc.query("""
                SELECT t.name AS type_name, p.name AS priority_name
                  FROM (VALUES (1, 'elevator', '电梯扶梯'), (2, 'hvac', '暖通空调'), (3, 'power', '配电供电'), (4, 'water_fire', '给排水消防')) t(n, code, name)
                 CROSS JOIN (VALUES (1, 'urgent', '紧急'), (2, 'high', '高'), (3, 'normal', '普通')) p(n, code, name)
                 WHERE NOT EXISTS (SELECT 1 FROM facility_alarm_response_policies r WHERE r.alarm_type = t.code AND r.priority = p.code AND r.active
                         AND r.min_response_minutes IS NOT NULL)
                 ORDER BY t.n, p.n
                """, (rs, n) -> "「" + rs.getString("type_name") + "」的「" + rs.getString("priority_name") + "」告警还没定响应时限和上下限"));
        jdbc.queryForList("""
                WITH gaps AS (
                    SELECT 1 AS kind, t.n, t.name, string_agg(p.name, '、' ORDER BY p.n) AS levels
                      FROM (VALUES (1, 'repair', '报修'), (2, 'cleaning', '保洁'), (3, 'complaint', '投诉'), (4, 'service', '其他服务请求')) t(n, code, name)
                     CROSS JOIN (VALUES (1, 'low', '低'), (2, 'medium', '中'), (3, 'high', '高'), (4, 'critical', '紧急')) p(n, code, name)
                     WHERE NOT EXISTS (SELECT 1 FROM merchant_service_work_order_policies r WHERE r.work_order_type = t.code AND r.priority = p.code
                             AND r.min_handle_minutes IS NOT NULL)
                     GROUP BY t.n, t.name
                    UNION ALL
                    SELECT 2, t.n, t.name, string_agg(p.name, '、' ORDER BY p.n)
                      FROM (VALUES (1, 'repair', '报修'), (2, 'cleaning', '保洁'), (3, 'complaint', '投诉'), (4, 'rectification', '整改'), (5, 'inspection', '巡检'),
                                   (6, 'internal_collaboration', '内部协作工单'), (7, 'other', '其他')) t(n, code, name)
                     CROSS JOIN (VALUES (1, 'normal', '普通'), (2, 'high', '高'), (3, 'urgent', '紧急')) p(n, code, name)
                     WHERE NOT EXISTS (SELECT 1 FROM facility_work_order_policy r WHERE r.work_order_type = t.code AND r.priority = p.code AND r.active
                             AND r.min_response_minutes IS NOT NULL AND r.min_handle_minutes IS NOT NULL)
                     GROUP BY t.n, t.name)
                SELECT CASE kind WHEN 1 THEN '商户服务工单还没定处理时限和上下限：' ELSE '设施工单还没定响应、处理时限和上下限：' END
                       || string_agg(name || '（' || levels || '）', '、' ORDER BY n)
                  FROM gaps GROUP BY kind ORDER BY kind
                """, String.class).forEach(missing::add);
        return missing;
    }

    private List<String> penaltyBounds(String projectId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM merchant_penalty_point_bounds WHERE project_id = ?)", Boolean.class,
                projectId)) ? List.of() : List.of("还没定商户每次扣分的上限和下限");
    }

    private List<String> holidays(String projectId) {
        LocalDate today = LocalDate.now(LocalZone.ID);
        List<Integer> recorded = jdbc.queryForList("SELECT DISTINCT holiday_year FROM holiday_calendar", Integer.class);
        List<String> missing = new ArrayList<>(Stream.of(today.getYear(), GoLiveChecks.calendarYear(today)).distinct().filter(y -> !recorded.contains(y))
                .map(y -> y + " 年的法定节假日还没录入").toList());
        if (none("venue_business_hours h JOIN spaces s ON s.id = h.venue_id WHERE NOT h.is_draft AND s.project_id = ?", projectId)) {
            missing.add("还没填场地营业时间");
        }
        return missing;
    }

    /** 逐张参数表查现在生效的那一行有没有上下限（BSM:521「须同时配置上下限」）；按综合体的不分有没有该项业务，用不到的整项标不适用。 */
    private List<String> parameterBounds(String projectId) {
        LocalDate today = LocalDate.now(LocalZone.ID);
        String sql = Stream.of(BOUNDS).map(b -> "SELECT '" + b[0] + "' AS label, (" + b[1] + ") AS filled").collect(Collectors.joining(" UNION ALL "));
        List<String> blank = new ArrayList<>(new NamedParameterJdbcTemplate(jdbc).queryForList("SELECT label FROM (" + sql + ") x WHERE filled IS NOT TRUE",
                Map.of("p", projectId, "today", today, "scheme", distributionSchemes.effectiveVersionId(projectId, Instant.now())), String.class));
        List<ComplianceItemTypeConfigRecord> licenses = compliance.listItemTypeConfigs();
        if (licenses.stream().anyMatch(config -> config.warningMinMonths() == null)) {
            blank.add("证照到期预警提前月数");
        }
        // 保险没有宽限期，装修截止日不是证照。
        if (licenses.stream().anyMatch(config -> config.graceMinDays() == null && !Set.of("insurance", ContractFitoutKeyDates.DATE_TYPE).contains(config.itemType()))) {
            blank.add("证照宽限期天数");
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
                    CASE WHEN m.adjustment_review_min_level IS NULL THEN '账单调整复核层级' END,
                    CASE WHEN (SELECT r.min_value FROM saved_bottle_renewal_policy r WHERE r.policy_key = 'extension_days'
                        AND r.scope_id IN ('bar:' || m.id, 'global') ORDER BY (r.scope_id = 'global') LIMIT 1) IS NULL THEN '存酒转存顺延天数' END,
                    CASE WHEN NOT EXISTS (SELECT 1 FROM bar_business_day_configs d WHERE d.bar_id = m.id AND d.status = 'approved' AND d.effective_at <= now())
                        THEN '营业日' END,
                    CASE WHEN NOT EXISTS (SELECT 1 FROM bar_commission_notice_periods n WHERE n.merchant_id = m.id AND n.status = 'active' AND NOT n.is_draft)
                        THEN '提成费率变更通告期' END,
                    (SELECT '卡座提成费率（' || string_agg(k.name, '、' ORDER BY k.n) || '）' FROM (VALUES (1, 'sales', '销售'), (2, 'non_sales', '非销售')) k(n, code, name)
                       LEFT JOIN effective_bar_commission_rates(m.project_id, m.id) r ON r.role_type = k.code LEFT JOIN bar_commission_rate_configs c ON c.id = r.id
                      WHERE c.min_rate_bp IS NULL)) AS blank
                  FROM merchants m WHERE\s""" + OPEN_BAR + ") x WHERE blank <> '' ORDER BY merchant_name",
                rs -> { missing.add("「" + rs.getString("merchant_name") + "」还没定上限和下限：" + rs.getString("blank")); }, projectId, projectId);
        jdbc.query("""
                SELECT project_name, blank FROM (SELECT a.id, a.project_name, concat_ws('、',
                    CASE WHEN NOT EXISTS (SELECT 1 FROM amusement_over_capacity_policy c WHERE c.project_id = a.id AND c.enabled
                        AND c.operating_capacity BETWEEN 1 AND a.capacity)
                        THEN '运营容量（软上限）' END,
                    CASE WHEN jsonb_array_length(a.inspection_points) = 0 THEN '巡检点位' END) AS blank
                  FROM amusement_projects a JOIN merchants m ON m.id = a.merchant_id LEFT JOIN spaces s ON s.id = a.space_id
                 WHERE\s""" + SalesGoLiveChecks.IN_BUSINESS + " AND COALESCE(s.project_id, ?) = ?) x WHERE blank <> '' ORDER BY project_name, id",
                rs -> { missing.add("游乐项目「" + rs.getString("project_name") + "」还没填：" + rs.getString("blank")); }, projectId, projectId, projectId, projectId);
        jdbc.query("SELECT t.ticket_name FROM ticket_types t WHERE t.project_id = ? AND t.bar_id IS NULL AND t.status = 'published' AND t.archived_at IS NULL"
                + " AND t.delete_status = 'none' AND NOT EXISTS (SELECT 1 FROM ticket_type_gift_floors f WHERE f.ticket_type_id = t.id) AND "
                + SalesGoLiveChecks.HAS_BAR_BENEFIT + " ORDER BY t.ticket_name", rs -> { missing.add("通票「" + rs.getString("ticket_name") + "」还没定每张最低赠酒杯数的上限和下限"); }, projectId);
        // 会用到的规则同 TicketPricingService.resolveCustomerPrice；会员价、渠道价不强制上下限（BSM:2013 只点名这三种）。
        jdbc.query("SELECT t.ticket_name, string_agg(DISTINCT v.name, '、') AS variants FROM ticket_types t JOIN ticket_price_rules r ON r.ticket_type_id = t.id"
                + " AND r.status = 'active' AND r.archived_at IS NULL AND r.delete_status = 'none' AND r.min_value IS NULL"
                + " JOIN (VALUES ('new_customer', '新人票价'), ('student', '学生票价'), ('group', '多人票价')) v(code, name) ON v.code = r.variant_type WHERE "
                + SalesGoLiveChecks.ON_SALE + " GROUP BY t.id, t.ticket_name ORDER BY t.ticket_name",
                rs -> { missing.add("「" + rs.getString("ticket_name") + "」的" + rs.getString("variants") + "还没定上限和下限"); }, projectId);
        if (none("bar_payroll_rules WHERE rule_kind = 'charge' AND project_id = ? AND status = 'approved' AND effective_from <= ?", projectId, today)) {
            missing.add("卡座服务费的收费比例还没定上限和下限");
        }
        if (none("amusement_business_day_configs WHERE project_id = ? AND status = 'approved' AND effective_at <= now()"
                + " AND min_cutoff_hour IS NOT NULL AND min_close_hour IS NOT NULL", projectId)) {
            missing.add("综合体营业日还没定上限和下限");
        }
        // 1～30 个工作日是系统自带的上下限，没人改过的都算没定。
        long deadlines = reviews.listApprovalDeadlines().stream().filter(row -> !row.customized()).count();
        if (deadlines > 0) {
            missing.add("还有 " + deadlines + " 种审批的时限没定上限和下限");
        }
        // 核实期限、主管和异常阈值同在一份里，取数同 EnergyReviewSettingsService：最新批准的那一份；旧的那份没带阈值。
        List<Boolean> energy = jdbc.queryForList("SELECT anomaly_thresholds IS NOT NULL FROM energy_review_settings WHERE project_id = ? AND status = 'approved'"
                + " ORDER BY created_at DESC, id DESC LIMIT 1", Boolean.class, projectId);
        if (energy.isEmpty()) {
            missing.add("能耗核实期限、上下限和能耗主管还没定");
        }
        if (!energy.contains(true)) {
            missing.add("能耗异常阈值和上下限还没定，现在用的是系统带的 50%");
        }
        Optional<PropertyFeeRateRecord> propertyFee = finance.findEffectivePropertyFeeRate(projectId, YearMonth.from(today).toString());
        if (propertyFee.isEmpty()) {
            missing.add("本月起的物业费单价还没定");
        } else if (propertyFee.get().minRatePerSquareMeterCent() == null) {
            missing.add("物业费单价还没定上限和下限");
        }
        if (propertyFee.isPresent() && propertyFee.get().ratePerSquareMeterCent() > 0) {
            // 第 1116 条：物业费按合同登记的计租面积收，没登记的出不了账；登记为 0 是没有铺位、不收。
            jdbc.query("SELECT DISTINCT m.merchant_name, m.id FROM contracts c JOIN merchants m ON m.id = c.merchant_id WHERE c.project_id = ?"
                            + " AND c.lifecycle_status = 'effective' AND c.rent_terms->>'resolvedAreaSqm' IS NULL AND EXISTS (SELECT 1 FROM contract_spaces cs"
                            + " JOIN spaces s ON s.id = cs.space_id WHERE cs.contract_id = c.id AND s.space_type IN ('shop', 'booth')) ORDER BY m.merchant_name, m.id",
                    rs -> { missing.add("「" + rs.getString("merchant_name") + "」的合同没登记计租面积，物业费出不了账"); }, projectId);
        }
        List<Boolean> colours = jdbc.queryForList("SELECT min_threshold_days IS NOT NULL FROM space_expiry_color_rules WHERE active AND project_id = ?",
                Boolean.class, projectId);
        if (colours.isEmpty()) {
            missing.add("铺位即将到期的颜色和提前天数还没按本综合体填过");
        } else if (colours.contains(false)) {
            missing.add("铺位到期提前天数还没定上限和下限");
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
        return level(kind, "");
    }

    private static String level(String kind, String filter) {
        return "SELECT payload->>'minimumValue' IS NOT NULL FROM ticket_reward_config_versions WHERE kind = '" + kind + "' AND status = 'approved'" + filter
                + " AND approved_at <= effective_at AND effective_at <= now() ORDER BY effective_at DESC LIMIT 1";
    }

    private static String bottle(String key, String scope) {
        return "SELECT min_value IS NOT NULL FROM saved_bottle_renewal_policy WHERE policy_key = '" + key + "' AND scope_id IN (" + scope + ", 'global')"
                + " ORDER BY (scope_id = 'global') LIMIT 1";
    }
}
