package com.complex.platform.ops.golive;

// 文件版本：V0.07

import com.complex.platform.common.LocalZone;
import com.complex.platform.dividend.DividendRepository;
import com.complex.platform.evidence.AuditDisplayNames;
import com.complex.platform.finance.EntityTaxService;
import com.complex.platform.finance.FinanceFourFlowConfigService;
import com.complex.platform.settlement.JdbcSettlementInvoiceRepository;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/** 上线流程自动核对：月底结账与发薪（第 1058 条 1058-R2）。 */
@Component
class SettlementGoLiveChecks implements GoLiveChecks {

    /** 须排付账日的钱路（InternalPayDayService.ROUTES 十八条全平台一份，商户费用、营业额抽成按综合体），中文名同前端 InternalPayDaysPanel。 */
    private static final Map<String, String> ROUTES = new LinkedHashMap<>();

    static {
        ROUTES.put("ticket_distribution", "通票分账应付");
        ROUTES.put("merchant_fee", "商户费用汇总结算");
        ROUTES.put("turnover_rent", "营业额抽成租金");
        ROUTES.put("pass_drink_settlement", "通票送酒");
        ROUTES.put("partner_voucher", "内部价券结算");
        ROUTES.put("dispatch_commission_transfer", "派驻提成月结拨付");
        ROUTES.put("bar_payroll_transfer", "酒吧报酬月结拨付");
        ROUTES.put("former_payer_transfer", "原公司报酬往来");
        ROUTES.put("ticket_distribution_recovery", "通票分账追收");
        ROUTES.put("retro_adjustment", "追溯补退");
        ROUTES.put("platform_incentive_subsidy", "平台激励补贴");
        ROUTES.put("single_bar_service_fee", "单店门票综合服务费");
        ROUTES.put("compensation_fulfillment", "补偿新增履约结算");
        ROUTES.put("compensation_fulfillment_recovery", "补偿应付已付追收");
        ROUTES.put("parking_credit_cost", "停车抵免成本");
        ROUTES.put("pass_domain_share", "通票域间份额");
        ROUTES.put("pass_domain_direct_settlement", "通票指定店代付");
        ROUTES.put("pass_unverified_attribution", "通票到期未核销归属");
        ROUTES.put("general_card_consume", "通用卡消费结算");
        ROUTES.put("amusement_domain_settlement", "游乐域内结算");
    }

    /**
     * 本综合体各在用公司会有的收入类型 × 税种，没有已生效税率版本的（absent），和会用到的那一版有这笔费用、却没填上下限的
     * （取版本同 JdbcSettlementInvoiceRepository.findTaxRateVersion：主体特例先于平台默认，再取生效日最近的）。
     * 收入类型照 EntityIncomeService 归集：收入归属配置、城市项目公司的停车费、物业费、放弃的储值卡余额与餐饮零售通票份额、有在册经销合同的销售公司、酒吧与游乐
     * 商户的经营主体；企业所得税每家公司都要。
     * 另加只开票、不进收入汇总的两类：有酒吧时娱乐平台公司（通票收入归属主体）的人员报酬拨付，全国积分参数里收款公司的积分发行费。
     */
    private static final String RATE_GAPS = """
            WITH companies AS (SELECT e.id, e.entity_name, e.entity_role FROM business_entities e JOIN business_entity_projects p ON p.business_entity_id = e.id
                                WHERE p.project_id = :p AND e.status = 'active'),
            shops AS (SELECT m.merchant_type, COALESCE((SELECT b.operation_entity_id FROM business_entity_bindings b WHERE b.merchant_id = m.id
                          AND b.status = 'active' ORDER BY b.created_at DESC, b.id LIMIT 1), m.business_entity_id) AS owner
                        FROM merchants m WHERE\s""" + SalesGoLiveChecks.IN_BUSINESS.replace("?", ":p") + """
            ),
            streams AS (SELECT DISTINCT ON (revenue_stream) revenue_stream, beneficiary_kind, management_entity_id FROM revenue_stream_attribution
                         WHERE status = 'active' AND NOT is_draft AND (project_id = :p OR project_id IS NULL) ORDER BY revenue_stream, (project_id IS NULL)),
            incomes AS (SELECT s.management_entity_id AS company, i.income FROM streams s JOIN (VALUES ('all_pass_ticket', 'ticket'), ('ticket_service_fee', 'ticket'),
                          ('pass_gift_cost', 'ticket'), ('amusement_ticket', 'game'), ('performance_ticket', 'show'), ('venue_rent', 'rent'),
                          ('supply_goods', 'goods')) i(stream, income) ON i.stream = s.revenue_stream WHERE s.beneficiary_kind = 'entity'
                  UNION SELECT id, i.income FROM companies, (VALUES ('parking'), ('property_fee'), ('card_waiver')) i(income) WHERE entity_role = 'project_company'
                  UNION SELECT sales_entity_id, 'dealer_goods' FROM dealer_contracts WHERE status = 'active'
                  UNION SELECT c.id, s.merchant_type FROM companies c CROSS JOIN shops s WHERE c.entity_role = 'project_company' AND s.merchant_type IN ('catering', 'retail')
                  UNION SELECT s.owner, i.income FROM shops s JOIN (VALUES ('bar', 'ticket'), ('bar', 'spv_service'), ('bar', 'nonstd_service'), ('bar', 'catering'),
                          ('amusement', 'game')) i(type, income) ON i.type = s.merchant_type
                  UNION SELECT management_entity_id, 'staff_remuneration' FROM streams WHERE revenue_stream = 'all_pass_ticket' AND beneficiary_kind = 'entity'
                          AND EXISTS (SELECT 1 FROM shops WHERE merchant_type = 'bar')
                  UNION (SELECT c.payload->>'receiverEntityId', 'points_issuance' FROM ticket_reward_config_versions c
                          WHERE c.kind = 'national' AND\s""" + SalesGoLiveChecks.IN_FORCE + """
                          ORDER BY c.effective_at DESC LIMIT 1)),
            needs AS (SELECT c.id, c.entity_name, i.income, t.tax FROM companies c JOIN incomes i ON i.company = c.id
                          CROSS JOIN (VALUES ('vat'), ('cultural_fee'), ('surcharge')) t(tax)
                  UNION ALL SELECT id, entity_name, 'all', 'corporate_income' FROM companies)
            SELECT n.entity_name, n.income, n.tax, r.id IS NULL AS absent FROM needs n
              LEFT JOIN LATERAL (SELECT c.id, c.applicable, c.min_rate_bps FROM settlement_tax_configs c WHERE c.income_type = n.income AND c.tax_type = n.tax
                   AND c.status = 'active' AND NOT c.is_draft AND (c.effective_from IS NULL OR c.effective_from <= :today)
                   AND (c.business_entity_id = n.id OR c.business_entity_id IS NULL)
                   ORDER BY (c.business_entity_id IS NOT NULL) DESC, c.effective_from DESC NULLS LAST LIMIT 1) r ON TRUE
             WHERE r.id IS NULL OR r.applicable AND r.min_rate_bps IS NULL
             ORDER BY n.entity_name, n.id, r.id IS NOT NULL,
                   array_position(ARRAY['ticket', 'spv_service', 'nonstd_service', 'catering', 'retail', 'game', 'show', 'rent', 'parking', 'property_fee', 'card_waiver', 'goods',
                          'dealer_goods', 'staff_remuneration', 'points_issuance', 'all'], n.income),
                   array_position(ARRAY['vat', 'cultural_fee', 'surcharge', 'corporate_income'], n.tax)
            """;

    /** 一种收入在本综合体归某家公司（取数同 RevenueStreamAttributionRepository：本综合体的先于全平台的）；参数是收入种类、综合体编号。 */
    private static final String OWNED_STREAM = "(SELECT beneficiary_kind FROM revenue_stream_attribution WHERE revenue_stream = ? AND status = 'active' AND NOT is_draft"
            + " AND (project_id = ? OR project_id IS NULL) ORDER BY (project_id IS NULL) LIMIT 1) a WHERE a.beneficiary_kind = 'entity'";

    private final JdbcTemplate jdbc;
    private final FinanceFourFlowConfigService fourFlows;
    private final JdbcSettlementInvoiceRepository invoices;
    private final DividendRepository dividends;
    private final AuditDisplayNames names;

    SettlementGoLiveChecks(JdbcTemplate jdbc, FinanceFourFlowConfigService fourFlows, JdbcSettlementInvoiceRepository invoices, DividendRepository dividends,
            AuditDisplayNames names) {
        this.jdbc = jdbc;
        this.fourFlows = fourFlows;
        this.invoices = invoices;
        this.dividends = dividends;
        this.names = names;
    }

    @Override
    public Map<String, Function<String, List<String>>> byKey() {
        return Map.ofEntries(Map.entry("working_calendars", this::workingCalendars),
                Map.entry("pay_days", this::payDays),
                Map.entry("points_billing", this::pointsBilling),
                Map.entry("four_flow", this::fourFlow),
                Map.entry("tax_and_invoice", this::taxAndInvoice),
                Map.entry("dividend_plans", this::dividendPlans),
                Map.entry("service_fee_split", this::serviceFeeSplit),
                Map.entry("salary_plans", this::salaryPlans));
    }

    /** 工作日与银行工作日日历从今天逐日录到当年底（12 月起到次年底）；算工资日历有一个已批准版本盖住当月与次月（起草时已核对逐日齐全）。 */
    private List<String> workingCalendars(String projectId) {
        LocalDate today = today();
        LocalDate until = LocalDate.of(GoLiveChecks.calendarYear(today), 12, 31);
        List<String> missing = new ArrayList<>();
        LocalDate gap = jdbc.queryForObject("SELECT min(d)::date FROM generate_series(?::date, ?::date, interval '1 day') d"
                + " WHERE NOT EXISTS (SELECT 1 FROM ticket_points_calendar_days c WHERE c.calendar_date = d::date)", LocalDate.class, today, until);
        if (gap != null) {
            missing.add("工作日与银行工作日日历从 " + gap + " 起还没录入，要录到 " + until);
        }
        LocalDate month = today.withDayOfMonth(1);
        if (none("staff_payroll_calendar_versions WHERE project_id = ? AND status = 'approved' AND start_date <= ? AND end_date >= ?", projectId, month,
                month.plusMonths(2).minusDays(1))) {
            missing.add("算工资的日历还没有覆盖 " + today.getYear() + " 年 " + today.getMonthValue() + " 月和下个月的已确认版本");
        }
        return missing;
    }

    private List<String> payDays(String projectId) {
        List<String> ruled = jdbc.queryForList("SELECT route FROM internal_pay_day_rules WHERE kind = 'route' AND status = 'approved' AND effective_from <= ?"
                + " AND (project_id = ? OR project_id IS NULL)", String.class, today(), projectId);
        String unruled = ROUTES.entrySet().stream().filter(route -> !ruled.contains(route.getKey())).map(Map.Entry::getValue).collect(Collectors.joining("、"));
        List<String> missing = new ArrayList<>();
        if (!unruled.isEmpty()) {
            missing.add("这些钱还没定哪天出账、哪天付账：" + unruled);
        }
        if (none("internal_pay_day_rules WHERE kind = 'pay_days' AND status = 'approved' AND effective_from <= ?", today())) {
            missing.add("还没定每月三个付账日");
        }
        if (none("internal_pay_day_rules WHERE kind = 'salary' AND project_id = ? AND status = 'approved' AND effective_from <= ?", projectId, today())) {
            missing.add("本综合体还没定发薪日");
        }
        return missing;
    }

    private List<String> pointsBilling(String projectId) {
        return none("ticket_points_billing_rules WHERE status = 'approved' AND effective_month <= ?", today().withDayOfMonth(1))
                ? List.of("还没有已批准、到本月已生效的积分月结出账日和异议期") : List.of();
    }

    /** 与封账同一份在用配置（FinanceFourFlowCheckService.requireCleared 取办理当天生效的版本），业务类型目录逐一比对。 */
    private List<String> fourFlow(String projectId) {
        FinanceFourFlowConfigService.Version version = fourFlows.current(today());
        List<String> configured = version == null ? List.of() : version.types().stream().map(FinanceFourFlowConfigService.TypeView::type).toList();
        String missing = FinanceFourFlowConfigService.TYPES.entrySet().stream().filter(type -> !configured.contains(type.getKey())).map(Map.Entry::getValue)
                .collect(Collectors.joining("、"));
        return missing.isEmpty() ? List.of() : List.of("这些业务还没有已生效的四流核对配置：" + missing);
    }

    /** 收入没指定归哪家公司时，下面的税率核对也看不见它，要先列；在本类查，不走打开开关后会报错的归属解析。 */
    private List<String> taxAndInvoice(String projectId) {
        Map<String, Map<String, List<String>>> companies = new LinkedHashMap<>();
        new NamedParameterJdbcTemplate(jdbc).query(RATE_GAPS, Map.of("p", projectId, "today", today()), rs -> {
            companies.computeIfAbsent("「" + rs.getString("entity_name") + "」" + (rs.getBoolean("absent") ? "还没有这些税率：" : "的这些税率还没定上限和下限："),
                            k -> new LinkedHashMap<>())
                    .computeIfAbsent(EntityTaxService.INCOME_LABELS.get(rs.getString("income")), k -> new ArrayList<>())
                    .add(EntityTaxService.TAX_LABELS.get(rs.getString("tax")));
        });
        List<String> missing = new ArrayList<>();
        List.of(Map.entry("venue_rent", "场地租金"), Map.entry("supply_goods", "中央餐饮供货货款")).forEach(stream -> {
            if (none(OWNED_STREAM, stream.getKey(), projectId)) {
                missing.add(stream.getValue() + "还没指定归哪家公司");
            }
        });
        companies.forEach((company, incomes) -> missing.add(company + incomes.entrySet().stream()
                .map(income -> income.getKey() + "（" + String.join("、", income.getValue()) + "）").collect(Collectors.joining("、"))));
        if (invoices.findRule(null, "partner_voucher", today()) == null) {
            missing.add("内部价券结算还没有已生效的开票规则");
        }
        if (invoices.findRule(null, "amusement_domain_settlement", today()) == null) {
            missing.add("游乐域内结算还没有已生效的开票规则");
        }
        return missing;
    }

    /** 自营、租赁、代运营的酒吧没有主理人分红，不查；这几种查老板账号（PeopleGoLiveChecks 的 bar_owner_accounts）。 */
    private List<String> dividendPlans(String projectId) {
        Map<String, Integer> paySlots = new HashMap<>();
        dividends.listPlansInForce(today()).forEach(plan -> paySlots.put(plan.merchantId(), plan.payoutPaySlot()));
        return jdbc.query("SELECT m.id, m.merchant_name FROM merchants m WHERE " + SiteGoLiveChecks.OPEN_BAR
                + " AND COALESCE(m.cooperation_form, '') NOT IN ('self_operated', 'lease', 'managed_operation') ORDER BY m.merchant_name",
                (rs, n) -> !paySlots.containsKey(rs.getString("id")) ? "「" + rs.getString("merchant_name") + "」还没有已生效的分红方案"
                        : paySlots.get(rs.getString("id")) == null ? "「" + rs.getString("merchant_name") + "」的分红方案没填付账日" : null, projectId, projectId)
                .stream().filter(Objects::nonNull).toList();
    }

    /** 服务费只对卡座类台位收（BarPayrollSourceService.requiredCharge）：已建台位里没有卡座类的店不查，一张台都没建的照查。 */
    private List<String> serviceFeeSplit(String projectId) {
        return jdbc.query("SELECT m.merchant_name FROM merchants m WHERE " + SiteGoLiveChecks.OPEN_BAR
                + " AND COALESCE((SELECT bool_or(t.table_type IN ('card_seat', 'vip')) FROM bar_tables t WHERE t.bar_id = m.id AND t.status = 'active'), TRUE)"
                + " AND NOT EXISTS (SELECT 1 FROM bar_payroll_rules r WHERE r.rule_kind = 'allocation' AND r.project_id = ? AND r.merchant_id = m.id"
                + " AND r.status = 'approved' AND r.effective_from <= ?) ORDER BY m.merchant_name",
                (rs, n) -> "「" + rs.getString("merchant_name") + "」还没有已生效的服务费分配规则", projectId, projectId, projectId, today());
    }

    /** 薪资方案取数同 StaffPayrollConfigurationService.effectiveScheme：当月 1 日已生效、盖住整月；税表取数同 PayrollTaxService.effective。 */
    private List<String> salaryPlans(String projectId) {
        LocalDate month = today().withDayOfMonth(1);
        List<String> users = jdbc.queryForList("SELECT p.user_id FROM staff_profiles p JOIN access_users u ON u.id = p.user_id WHERE p.project_id = ? AND "
                + SiteGoLiveChecks.ON_JOB + " AND NOT EXISTS (SELECT 1 FROM staff_payroll_scheme_versions v WHERE v.user_id = p.user_id AND v.status = 'approved'"
                + " AND v.effective_from <= ? AND (v.effective_to IS NULL OR v.effective_to >= ?)) ORDER BY p.user_id", String.class, projectId, month,
                month.plusMonths(1).minusDays(1));
        List<String> missing = new ArrayList<>();
        if (!users.isEmpty()) {
            missing.add("这些在职员工还没有覆盖本月的已批准薪资方案：" + GoLiveChecks.people(names, users));
        }
        // 草稿不能删除也用不上，不算在用税目
        if (none("payroll_tax_versions WHERE status IN ('pending_review', 'approved')")) {
            missing.add("还没有已批准的个税税表");
        }
        jdbc.queryForList("SELECT category FROM payroll_tax_versions WHERE status IN ('pending_review', 'approved') GROUP BY category"
                + " HAVING NOT bool_or(status = 'approved' AND effective_from <= ?) ORDER BY category", String.class, today())
                .forEach(category -> missing.add("税目「" + category + "」还没有已生效的税表"));
        missing.addAll(scoreRules(projectId, month.plusMonths(1)));
        return missing;
    }

    /**
     * 在职员工所在的每家商户（按经营主体）、每家公司各要一份扣分分值表，键同 StaffPayrollRuleService；首份被驳回后第二份最早从下个月 1 日起，所以放到下个月。
     * 商户、公司都没登记的员工上面已列薪资方案。
     */
    private List<String> scoreRules(String projectId, LocalDate latestStart) {
        record Employer(String merchantId, String name, String owner) {
        }
        List<Employer> employers = jdbc.query("""
                SELECT m.id AS merchant_id, COALESCE(m.merchant_name, e.entity_name) AS name, COALESCE(m.business_entity_id, e.id) AS owner
                  FROM staff_profiles p JOIN access_users u ON u.id = p.user_id LEFT JOIN merchants m ON m.id = p.merchant_id
                  LEFT JOIN business_entities e ON m.id IS NULL AND e.id = p.company_id
                 WHERE p.project_id = ? AND (m.id IS NOT NULL OR e.id IS NOT NULL) AND\s""" + SiteGoLiveChecks.ON_JOB + " GROUP BY m.id, e.id ORDER BY m.id IS NULL, name, owner",
                (rs, n) -> new Employer(rs.getString("merchant_id"), rs.getString("name"), rs.getString("owner")), projectId);
        List<String> missing = new ArrayList<>();
        String without = employers.stream().filter(one -> one.owner() != null)
                .filter(one -> none("staff_performance_rule_versions WHERE project_id = ? AND merchant_id IS NOT DISTINCT FROM ? AND owner_company_id = ?"
                        + " AND status = 'approved' AND effective_from <= ?", projectId, one.merchantId(), one.owner(), latestStart))
                .map(one -> "「" + one.name() + "」").collect(Collectors.joining("、"));
        if (!without.isEmpty()) {
            missing.add("这些公司、商户还没有已批准的扣分分值表：" + without);
        }
        employers.stream().filter(one -> one.owner() == null).forEach(one -> missing.add("「" + one.name() + "」还没写明经营主体，扣分分值表建不了"));
        return missing;
    }

    private boolean none(String from, Object... args) {
        return !Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM " + from + ")", Boolean.class, args));
    }

    private static LocalDate today() {
        return LocalDate.now(LocalZone.ID);
    }
}
