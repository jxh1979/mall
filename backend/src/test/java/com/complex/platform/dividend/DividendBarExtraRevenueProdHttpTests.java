package com.complex.platform.dividend;

// 文件版本：V0.07

import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.staff.PayrollCrossFixture;
import com.complex.platform.access.staff.StaffPayrollModels.CalculationDraft;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.support.EntityTaxFixture;
import com.complex.platform.support.WebLoginFixture;
import com.complex.platform.ticketing.IssuedEntitlementRecord;
import com.complex.platform.ticketing.TicketCodeFixture;
import com.complex.platform.ticketing.TicketOrderRecord;
import com.complex.platform.ticketing.TicketingRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.PropertyNamingStrategies;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DQ 段第 620 条 620-R1、第 530 条 530-R1（看-13「没收的酒吧定金是酒吧收入，应该做分红净利润」；追-179「原单该进，登记另改；差额跟原单」；
 * BSM:1062「因爽约、超时取消或到店未达最低消费而没收的定金，按爽约发生当日所属的营业日归属账期」「全额归该卡座所属的酒吧商户」；BSM:1774 分红「经营收入
 * （按含税实收口径）」；BSM:1760「跨月退款和调整在当期生成冲正」；ENUM:257「凡已计收过门票综合服务费的部分——包括通票或券核销划归本商户的部分……一律不再计入
 * 营业额抽成基数」）：没收的订台定金进酒吧持股分红酒吧域与经营主体收入「订台低消 / 二次消费 / 额外酒水」，通票送酒结算款进分红门票域与主体收入「通票可分配池分账」，
 * 跨月冲正在冲正所在月为负，送酒款不进营业额抽成基数。
 *
 * <p>prod 档：酒吧店员、财务与平台管理员走真实网页登录（浏览器设备编号 Cookie，WebLoginFixture），店员按爽约取消订台与核销赠饮、平台管理员冲正核销与出抽成账单、
 * 财务出正式分红单、查分红单详情与查主体收入成本利润都经真实接口与真实授权链（蛇形键）。已付定金的订台、赠饮权益、分红方案、税费登记、各月已确认的分账单与五类最终标记为夹具直插。
 * 落月按系统实际落账时点换算（没收时点所属酒吧营业日、送酒应付与对冲应收的台账所属月），不随运行时刻变红。夹具随测试事务回滚。</p>
 *
 * <p>第 1104 条（BSM:1715「管理费部分归该酒吧商户收入并计入其净利润基数，其余份额记到服务提供人名下、月结进其薪资提成」；BSM:1139「归属月份按服务完成时点
 * 所在营业日确定」）：服务点单只有管理费进分红收入与主体收入，服务人员份额照进工资单、不当任何一家的人工。下单、确认收款、完成、发工资、费用归集都走真实接口，
 * 随后把收款与完成时点写死；每张 500 元，管理费 20%＝100 元、份额 400 元，通路费 0.60%＝3 元。</p>
 */
@AutoConfigureMockMvc
@ActiveProfiles("prod")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}",
        "complex.database.credential-separation.enforced=false",
        "refund.tiered_authorization.enabled=true",
        "ticket.credential.signing.secret=prod-test-ticket-signing-secret-32-bytes-minimum",
        "bar.invitation.signing.secret=prod-test-bar-invitation-signing-secret-32-bytes-minimum",
        "compliance.wecom.webhook.signing.secret=prod-test-wecom-webhook-signing-secret-32-bytes-minimum",
        "keyvault.keys.pii=prod-test-pii-keyvault-secret-32-bytes-minimum",
        "keyvault.keys.pii-index=prod-test-pii-index-blind-secret-32-bytes-minimum"
})
@Transactional
class DividendBarExtraRevenueProdHttpTests {

    private static final long DEPOSIT = 20_000L;
    private static final long DRINK = 4_200L;
    /** 一张 500 元点舞的管理费、服务人员份额与 0.60% 手续费；另设的基本工资。 */
    private static final long FEE = 10_000L;
    private static final long SHARE = 40_000L;
    private static final long ROUTE_FEE = 300L;
    private static final long BASE = 600_000L;
    private static final YearMonth OCT = YearMonth.of(2026, 10);

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private BusinessDayResolver days;
    @Autowired private TicketingRepository ticketing;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "dbx_prj_" + s;
    private final String bar = "dbx_bar_" + s;
    private final String entity = "dbx_be_" + s;
    private final String table = "dbx_table_" + s;
    private final String device = "dbx_dev_" + s;
    private final String product = "dbx_product_" + s;
    private final String rule = "dbx_rule_" + s;
    private RequestPostProcessor barStaff;
    private RequestPostProcessor finance;
    private RequestPostProcessor platformAdmin;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        com.complex.platform.finance.MerchantFeeScheduleFixture.seed(jdbc, project);
        com.complex.platform.support.InternalPayDayFixtures.seed(jdbc);
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','分红收入综合体','active',now(),now())", project);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", entity, "分红收入酒吧公司" + s);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, business_entity_id, created_at, updated_at)"
                + " VALUES (?, '天台酒吧', 'bar', 'active', ?, ?, now(), now())", bar, project, entity);
        jdbc.update("INSERT INTO bar_tables (id, bar_id, merchant_id, table_code, table_name, table_type, capacity, allowed_pass_free_guest_count,"
                + " min_consumption_cent, currency, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, '卡座', 'card_seat', 6, 2, 50000, 'CNY', 'active', now(), now())", table, bar, bar, "DBX-" + s);
        jdbc.update("INSERT INTO terminal_devices (id, device_id, device_code, terminal_type, binding_scope, status, merchant_id, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'kiosk', 'venue', 'bound', ?, now(), now())", device, "d-" + device, "DC-" + device, bar);
        // 赠饮商品：不扣库存，内部结算价 42 元（目录生效条目＋商品挂引用）。
        String itemCode = "sku_dbx_" + s;
        jdbc.update("INSERT INTO bar_products (id, bar_id, merchant_id, product_name, product_type, price_cent, currency, stock_location_id,"
                + " stock_deduction_required, status, internal_settlement_price_cent, catalog_item_code, created_at, updated_at)"
                + " VALUES (?, ?, ?, '莫吉托', 'beverage', 5000, 'CNY', 'default', FALSE, 'active', ?, ?, now(), now())",
                product, bar, bar, DRINK, itemCode);
        jdbc.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, updated_by,"
                + " created_at, updated_at) VALUES (?, ?, ?, 'beverage', '莫吉托', ?, 'active', FALSE, 'seed_dbx', now(), now())",
                itemCode, itemCode, bar, DRINK);
        // 抽成规则：本酒吧 10%、无保底，已生效。
        jdbc.update("INSERT INTO turnover_rent_rules (id, contract_id, merchant_id, rule_name, rate_bps, min_amount_cent, effective_from, effective_to,"
                + " status, is_draft) VALUES (?, ?, ?, '分红收入回归抽成规则', 1000, 0, DATE '2020-01-01', NULL, 'active', FALSE)",
                rule, "dbx_contract_" + s, bar);
        // 月度分红方案（已生效），收入域酒吧与门票；经营主体各月税费登记已生效（第十八批裁决 42）。
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, platform_share_bps, period_type, revenue_domains,"
                + " include_inventory_cost, status, payout_pay_slot, effective_from, reason, period_min_months, period_max_months, principal_type,"
                + " arrears_offset_enabled, platform_share_min_bps, platform_share_max_bps) VALUES (?, ?, 'usr_dbx_principal', 6000, 'monthly',"
                + " 'bar,ticket', TRUE, 'active', 1, DATE '2000-01-01', '工商登记持股比例', 1, 12, 'individual', FALSE, 5000, 9000)", "divp_dbx_" + s, bar);
        EntityTaxFixture.taxDeclaredForAllMonths(jdbc, bar);
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        // 第十八批 AK 段第 230 条：人工取消订台须持 bar.reservation.cancel（店长及以上），原因必填。
        barStaff = web.staff("usr_dbx_bar_" + s, "staff", project, bar, "bar.reservation.cancel", "bar.reservation.manage",
                "bar.reservation.view", "verification.execute");
        finance = web.staff("usr_dbx_fin_" + s, "staff", project, null, "finance.dividend.manage", "finance.dividend.view",
                "finance.entity_tax.view", "finance.merchant_expense.manage", "service.order.create");
        // 通路费只认本综合体这一版（聚合支付 0.60%），别的用例留下的全局费率本用例里停用。
        jdbc.update("UPDATE channel_fee_configs SET status = 'inactive', updated_at = TIMESTAMPTZ '2020-01-01 00:00:00+08'"
                + " WHERE fee_layer = 'route' AND project_id IS NULL AND status = 'active'");
        jdbc.update("INSERT INTO channel_fee_configs (id, project_id, fee_layer, channel, fee_bps, status, is_draft, updated_at)"
                + " VALUES (?, ?, 'route', 'aggregate_pay', 60, 'active', FALSE, TIMESTAMPTZ '2026-01-01 00:00:00+08')", "dbx_agg_" + s, project);
        // 平台管理员：出抽成账单（同 BarForfeitedDepositTurnoverRentJdbcTests）、冲正核销（同 BarGiftPourStandardLossJdbcIntegrationTests）。
        platformAdmin = web.staff("usr_dbx_adm_" + s, "platform_admin", project, null, "finance.turnover_rent.bill", "ticket.verify.reverse");
    }

    /**
     * 当月组：店员按爽约取消已付 200 元定金的订台（没收），同月核销一杯通票赠饮（内部结算价 42 元，平台挂对本店的送酒应付）。财务出没收所在月的正式分红单：
     * 酒吧域另起一行「没收的订台定金」200 元、门票域另起一行「通票送酒结算款」42 元，经营收入 242 元；主体收入成本利润「订台低消 / 二次消费 / 额外酒水」200 元、
     * 「通票可分配池分账」42 元；抽成账单仍只按 200 元 × 10%＝20 元（送酒款不进抽成基数，ENUM:257）。改前分红单没有这两行、主体收入两项都是 0：断言红。
     */
    @Test
    void forfeitedDepositAndPassDrinkCountInDividendAndEntityIncome() throws Exception {
        String booking = paidReservation();
        mockMvc.perform(post("/api/v1/bar/reservations/" + booking + "/cancel").with(barStaff).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "dbx-cancel-" + s, "no_show", true, "reason", "客人爽约"))))
                .andExpect(status().isOk());
        Timestamp settledAt = jdbc.queryForObject("SELECT deposit_settled_at FROM bar_reservations WHERE id = ? AND deposit_settlement = 'forfeited'",
                Timestamp.class, booking);
        YearMonth month = YearMonth.from(days.businessDate(null, bar, settledAt.toInstant()));
        String drink = verifyGift("cur");
        // 前置：兑付即按内部结算价挂对本店的送酒应付（真实同步监听）；没收与兑付恰跨营业月边界时，把应付对齐到没收所在月（平时即原值）。
        assertThat(jdbc.update("UPDATE ar_ap_items SET accounting_period = ? WHERE source_type = 'pass_drink_settlement' AND source_id = ?"
                + " AND direction = 'payable' AND amount_cent = ?", month.toString(), drink, DRINK)).as("前置：送酒应付").isEqualTo(1);
        monthReady(month);

        JsonNode statement = statement(month);
        long revenue = statement.path("statement").path("revenue_cent").asLong();
        List<String> barLines = lines(statement, "revenue_bar");
        List<String> ticketLines = lines(statement, "revenue_ticket");
        JsonNode profit = profit(month);
        long rent = json.readTree(mockMvc.perform(post("/api/v1/finance/turnover-rent/bills").with(platformAdmin).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "dbx-bill-" + s, "rule_id", rule,
                                "period_start", month.atDay(1).toString(), "period_end", month.atEndOfMonth().toString(),
                                "due_date", month.atEndOfMonth().plusDays(10).toString()))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).at("/data/amount_cent").asLong();

        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(barLines).as("分红酒吧域另起一行没收的订台定金").anyMatch(l -> l.startsWith(DEPOSIT + "|没收的订台定金"));
            soft.assertThat(ticketLines).as("分红门票域另起一行通票送酒结算款").anyMatch(l -> l.startsWith(DRINK + "|通票送酒结算款"));
            soft.assertThat(revenue).as("经营收入含没收定金与送酒款").isEqualTo(DEPOSIT + DRINK);
            soft.assertThat(revenue(profit, "catering")).as("主体收入「订台低消 / 二次消费 / 额外酒水」含没收定金").isEqualTo(DEPOSIT);
            soft.assertThat(revenue(profit, "spv_service")).as("主体收入「通票可分配池分账」含送酒款").isEqualTo(DRINK);
            soft.assertThat(rent).as("抽成只按没收定金，送酒款不进抽成基数").isEqualTo(DEPOSIT / 10);
        });
    }

    /**
     * 跨月组：一杯通票赠饮上月兑付（送酒应付的台账所属月回拨到冲正所在月的上一月）、本月平台管理员经真实冲正入口冲正，酒吧域同步挂本月对冲应收。上月正式分红单
     * 「通票送酒结算款」+42 元、本月 −42 元；主体收入「通票可分配池分账」上月 42 元、本月 −42 元（BSM:1760「跨月退款和调整在当期生成冲正」，不回改上月）。
     * 改前两张单都没有送酒行、主体收入都是 0：断言红。
     */
    @Test
    void passDrinkReversedNextMonthIsNegativeInReversalMonth() throws Exception {
        String drink = verifyGift("rev");
        mockMvc.perform(post("/api/v1/ticketing/verifications/" + drink + "/reverse").with(platformAdmin).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "dbx-reverse-" + s, "reason", "客人未取酒"))))
                .andExpect(status().isOk());
        YearMonth m1 = YearMonth.parse(jdbc.queryForObject("SELECT accounting_period FROM ar_ap_items WHERE source_type = 'pass_drink_settlement'"
                + " AND source_id = ? AND direction = 'receivable' AND amount_cent = ?", String.class, drink, DRINK));
        YearMonth m0 = m1.minusMonths(1);
        assertThat(jdbc.update("UPDATE ar_ap_items SET accounting_period = ? WHERE source_type = 'pass_drink_settlement' AND source_id = ?"
                + " AND direction = 'payable' AND amount_cent = ?", m0.toString(), drink, DRINK)).as("前置：上月兑付的送酒应付").isEqualTo(1);
        monthReady(m0);
        monthReady(m1);

        List<String> before = lines(statement(m0), "revenue_ticket");
        List<String> after = lines(statement(m1), "revenue_ticket");
        long incomeBefore = revenue(profit(m0), "spv_service");
        long incomeAfter = revenue(profit(m1), "spv_service");
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(before).as("上月分红送酒款为正").anyMatch(l -> l.startsWith(DRINK + "|通票送酒结算款"));
            soft.assertThat(after).as("冲正所在月分红送酒款为负").anyMatch(l -> l.startsWith(-DRINK + "|通票送酒结算款"));
            soft.assertThat(incomeBefore).as("上月主体收入送酒款").isEqualTo(DRINK);
            soft.assertThat(incomeAfter).as("冲正所在月主体收入送酒款为负").isEqualTo(-DRINK);
        });
    }

    // ---------- 第 1104 条 服务点单 ----------

    /** 本店员工完成一张：改前收入 0、人工 400、手续费 3，净利润 −403 元；改后收入 100、人工 0，净利润 97 元。 */
    @Test
    void serviceOrderAddsOnlyTheManagementFeeToTheBar() throws Exception {
        String performer = performer("own", bar, entity);
        serviceOrder(bar, performer, "2026-10-10T22:00", "2026-10-10T23:00");
        monthReady(OCT);
        assertThat(pay(performer, bar, entity, 0)).as("份额照发给服务人员").isEqualTo(SHARE);
        attachExpenses(OCT);

        JsonNode statement = statement(OCT);
        JsonNode profit = profit(OCT);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(lines(statement, "revenue_bar")).as("分红酒吧域另起一行服务点单管理费").anyMatch(l -> l.startsWith(FEE + "|服务点单管理费"));
            soft.assertThat(statement.path("statement").path("revenue_cent").asLong()).as("经营收入").isEqualTo(FEE);
            soft.assertThat(sum(statement, "expense_labor")).as("份额不是酒吧的人工").isZero();
            soft.assertThat(sum(statement, "expense_other")).as("收款手续费").isEqualTo(-ROUTE_FEE);
            soft.assertThat(lines(statement, "expense_other")).as("公司没有自己直接收的款，不另起通路费行").hasSize(1);
            soft.assertThat(lines(statement, "revenue_dealer")).as("没有经销的不另起行").isEmpty();
            soft.assertThat(statement.path("statement").path("net_profit_cent").asLong()).as("分红净利润").isEqualTo(FEE - ROUTE_FEE);
            soft.assertThat(revenue(profit, "nonstd_service")).as("主体收入里的服务点单管理费").isEqualTo(FEE);
            soft.assertThat(profit.path("profit_cent").asLong()).as("主体利润").isEqualTo(FEE - ROUTE_FEE);
        });
    }

    /** 10 月 31 日营业日收款两张：一张 11 月 1 日早上 6 点完成仍算 10 月，一张 11 月 1 日晚上完成算 11 月；手续费都在收款的 10 月。 */
    @Test
    void managementFeeBelongsToTheBusinessMonthTheServiceWasCompleted() throws Exception {
        String performer = performer("mon", bar, entity);
        serviceOrder(bar, performer, "2026-10-31T22:00", "2026-11-01T06:00");
        serviceOrder(bar, performer, "2026-10-31T23:00", "2026-11-01T22:00");
        monthReady(OCT);
        monthReady(OCT.plusMonths(1));
        attachExpenses(OCT);
        attachExpenses(OCT.plusMonths(1));

        JsonNode october = statement(OCT);
        JsonNode november = statement(OCT.plusMonths(1));
        long octoberIncome = revenue(profit(OCT), "nonstd_service");
        long novemberIncome = revenue(profit(OCT.plusMonths(1)), "nonstd_service");
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(october.path("statement").path("revenue_cent").asLong()).as("10 月只有早上 6 点完成的那张").isEqualTo(FEE);
            soft.assertThat(november.path("statement").path("revenue_cent").asLong()).as("11 月只有晚上完成的那张").isEqualTo(FEE);
            soft.assertThat(sum(october, "expense_other")).as("两笔手续费都在收款的 10 月").isEqualTo(-2 * ROUTE_FEE);
            soft.assertThat(sum(november, "expense_other")).as("11 月没有手续费").isZero();
            soft.assertThat(octoberIncome).as("10 月主体收入").isEqualTo(FEE);
            soft.assertThat(novemberIncome).as("11 月主体收入").isEqualTo(FEE);
        });
    }

    /** 收了款还没做完的、没收款就取消的都不算；同日另有 300 元酒水账单，经营收入＝300＋100，不重复。 */
    @Test
    void onlyCompletedServiceOrdersCountNextToTheDrinkBills() throws Exception {
        String performer = performer("mix", bar, entity);
        serviceOrder(bar, performer, "2026-10-10T22:00", "2026-10-10T23:00");
        serviceOrder(bar, performer, "2026-10-10T22:10", null);
        send(finance, "/api/v1/services/orders/" + order(bar, performer) + "/cancel", Map.of("reason", "客人不要了"));
        drinks(30_000L, "2026-10-10T21:00");
        monthReady(OCT);
        attachExpenses(OCT);

        JsonNode statement = statement(OCT);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(lines(statement, "revenue_bar")).as("只算完成的那张").anyMatch(l -> l.startsWith(FEE + "|服务点单管理费"));
            soft.assertThat(statement.path("statement").path("revenue_cent").asLong()).as("酒水 300 元加管理费 100 元").isEqualTo(30_000L + FEE);
        });
    }

    /**
     * 平台公司的人派驻来做：使用方改前 −3 元、改后 97 元；平台公司的工资成本不含份额，只剩基本工资 6000 元，本人到手 6400 元不变。
     * 第 1166 条（BSM:1144「应付给本人的提成、服务费等报酬，由该酒吧按月拨付给人员所属主体」）：份额 400 元由平台公司发进工资，改前酒吧没有往来欠平台公司；
     * 改后月结挂 400 元应付，两边的利润与成本都不动，再点一次不重复挂。
     */
    @Test
    void performerFromThePlatformCompanyCostsNeitherSide() throws Exception {
        String platform = company("plt", "娱乐平台公司");
        String performer = performer("plt", null, platform);
        dispatch(performer, platform);
        serviceOrder(bar, performer, "2026-10-10T22:00", "2026-10-10T23:00");
        monthReady(OCT);
        assertThat(pay(performer, null, platform, BASE)).isEqualTo(BASE + SHARE);
        RequestPostProcessor lenderHr = new WebLoginFixture(mockMvc, jdbc).staff("usr_dbx_lhr_" + s, "staff", platform, null, "staff.payroll.manage");
        String close = "/api/v1/staff/commission-settlements/close";
        int booked = send(lenderHr, close, Map.of("month", OCT.toString())).path("settlements").asInt();
        attachExpenses(OCT);

        long net = statement(OCT).path("statement").path("net_profit_cent").asLong();
        JsonNode lender = profit(platform, OCT);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(booked).as("挂出的往来").isEqualTo(1);
            soft.assertThat(jdbc.queryForList("SELECT source_type, direction, counterparty_id, amount_cent, accounting_period FROM ar_ap_items"
                    + " WHERE merchant_id = ? AND counterparty_id = ?", bar, platform)).containsExactly(Map.of("source_type", "bar_payroll_transfer",
                    "direction", "payable", "counterparty_id", platform, "amount_cent", SHARE, "accounting_period", OCT.toString()));
            soft.assertThat(net).as("使用方酒吧净利润").isEqualTo(FEE - ROUTE_FEE);
            soft.assertThat(cost(lender, "payroll")).as("平台公司工资成本不含服务点单份额").isEqualTo(BASE);
        });
        assertThat(send(lenderHr, close, Map.of("month", OCT.toString())).path("settlements").asInt()).isZero();
    }

    /** 乙酒吧的人派驻来做：甲改前 −3 元、改后 97 元；乙的人工改前多背 400 元，改后只有基本工资 6000 元。 */
    @Test
    void performerFromAnotherBarCostsNeitherSide() throws Exception {
        String lenderCompany = company("yi", "乙酒吧公司");
        String lender = "dbx_yi_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, business_entity_id, created_at, updated_at)"
                + " VALUES (?, '乙酒吧', 'bar', 'active', ?, ?, now(), now())", lender, project, lenderCompany);
        String performer = performer("yi", lender, lenderCompany);
        dispatch(performer, lenderCompany);
        serviceOrder(bar, performer, "2026-10-10T22:00", "2026-10-10T23:00");
        monthReady(OCT);
        assertThat(pay(performer, lender, lenderCompany, BASE)).isEqualTo(BASE + SHARE);
        attachExpenses(OCT);

        long net = statement(OCT).path("statement").path("net_profit_cent").asLong();
        JsonNode lenderProfit = profit(lenderCompany, OCT);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(net).as("使用方酒吧净利润").isEqualTo(FEE - ROUTE_FEE);
            soft.assertThat(cost(lenderProfit, "expense_labor")).as("出借方人工不含服务点单份额").isEqualTo(BASE);
        });
    }

    /** 自营店：平台主体利润改前 −403 元、改后 97 元。 */
    @Test
    void selfOperatedBarBooksOnlyTheManagementFeeForThePlatform() throws Exception {
        String platform = company("own", "娱乐平台公司");
        jdbc.update("UPDATE merchants SET business_entity_id = ?, cooperation_form = 'self_operated' WHERE id = ?", platform, bar);
        String performer = performer("self", bar, platform);
        serviceOrder(bar, performer, "2026-10-10T22:00", "2026-10-10T23:00");
        monthReady(OCT);
        assertThat(pay(performer, bar, platform, 0)).isEqualTo(SHARE);
        attachExpenses(OCT);

        JsonNode profit = profit(platform, OCT);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(revenue(profit, "nonstd_service")).as("自营店的管理费并进平台收入").isEqualTo(FEE);
            soft.assertThat(cost(profit, "payroll")).as("份额不是平台的工资成本").isZero();
            soft.assertThat(profit.path("profit_cent").asLong()).as("平台主体利润").isEqualTo(FEE - ROUTE_FEE);
        });
    }

    /** 同一员工另有基本工资 6000 元、手录提成 200 元：税前合计仍是 6600 元，酒吧人工仍是 6200 元，只拿掉服务点单那 400 元。 */
    @Test
    void otherPayOfTheSameStaffStaysInLabor() throws Exception {
        String performer = performer("oth", bar, entity);
        serviceOrder(bar, performer, "2026-10-10T22:00", "2026-10-10T23:00");
        send(hr(), "/api/v1/staff/payroll/commissions", Map.of("user_id", performer, "month", OCT.toString(), "amount_cent", 20_000, "note", "现场推荐提成"));
        monthReady(OCT);
        assertThat(pay(performer, bar, entity, BASE)).as("工资单税前合计不变").isEqualTo(BASE + 20_000 + SHARE);
        attachExpenses(OCT);

        assertThat(sum(statement(OCT), "expense_labor")).as("人工只少了服务点单份额").isEqualTo(-(BASE + 20_000));
    }

    /**
     * 第 1110 条（BSM:1246「计入销售主体自身收入和分红净利润基数」；BSM:749 通路费由收款的一方承担，分红时扣除，退掉部分一并冲回）：酒吧公司卖给经销商，10 月线上到账
     * 5000 元、手续费 30 元，酒吧实收 10000 元。10 月净利润改前 10000 元、改后 14970 元，与公司利润页同数；11 月退成 1000 元，11 月减 1000 元、冲回手续费 6 元。
     * 经销货款不进营业额抽成基数。
     */
    @Test
    void dealerGoodsOfTheBarCompanyCountInTheDividendBase() throws Exception {
        drinks(1_000_000L, "2026-10-10T21:00");
        dealerSaleAndRefund();
        YearMonth nov = OCT.plusMonths(1);
        monthReady(OCT);
        monthReady(nov);

        JsonNode october = statement(OCT);
        JsonNode november = statement(nov);
        long octoberProfit = profit(OCT).path("profit_cent").asLong();
        long novemberProfit = profit(nov).path("profit_cent").asLong();
        long rent = send(platformAdmin, "/api/v1/finance/turnover-rent/bills", Map.of("rule_id", rule, "period_start", OCT.atDay(1).toString(),
                "period_end", OCT.atEndOfMonth().toString(), "due_date", nov.atDay(10).toString())).path("amount_cent").asLong();
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(lines(october, "revenue_dealer")).as("10 月经销货款另起一行").anyMatch(l -> l.startsWith("500000|经销货款"));
            soft.assertThat(lines(october, "expense_other")).as("10 月经销线上收款的通路费").anyMatch(l -> l.startsWith("-3000|本公司直接收款的通路费"));
            soft.assertThat(october.path("statement").path("net_profit_cent").asLong()).as("10 月分红净利润").isEqualTo(1_497_000L);
            soft.assertThat(octoberProfit).as("10 月公司利润").isEqualTo(1_497_000L);
            soft.assertThat(sum(november, "revenue_dealer")).as("退款减在退成那个月").isEqualTo(-100_000L);
            soft.assertThat(sum(november, "expense_other")).as("退掉部分的通路费冲回").isEqualTo(600L);
            soft.assertThat(november.path("statement").path("net_profit_cent").asLong()).as("11 月分红净利润").isEqualTo(-99_400L);
            soft.assertThat(novemberProfit).as("11 月公司利润").isEqualTo(-99_400L);
            soft.assertThat(rent).as("抽成基数只有酒吧实收").isEqualTo(100_000L);
        });
    }

    // ---------- 夹具 ----------

    /** 酒吧公司作销售主体的一张经销订单：10 月 12 日线上到账 5000 元已核实，11 月 5 日退成 1000 元。 */
    private void dealerSaleAndRefund() {
        String dealer = "dbx_dl_" + s;
        String warehouse = "dbx_wh_" + s;
        String contract = "dbx_dc_" + s;
        String order = "dbx_do_" + s;
        String payment = "dbx_dop_" + s;
        String refund = "dbx_dor_" + s;
        jdbc.update("INSERT INTO dealers(id, project_id, dealer_name, status) VALUES (?, ?, '经销商', 'approved')", dealer, project);
        jdbc.update("INSERT INTO warehouses(id, project_id, warehouse_type, name, status) VALUES (?, ?, 'main', '中心仓', 'active')", warehouse, project);
        jdbc.update("INSERT INTO dealer_contracts(id, dealer_id, contract_no, sales_entity_id, central_warehouse_id, valid_from, valid_to)"
                + " VALUES (?, ?, ?, ?, ?, DATE '2026-01-01', DATE '2027-12-31')", contract, dealer, contract, entity, warehouse);
        jdbc.update("INSERT INTO dealer_orders(id, order_no, dealer_id, dealer_contract_id, sales_entity_id, central_warehouse_id, status, total_amount_cent)"
                + " VALUES (?, ?, ?, ?, ?, ?, 'pending_shipment', 500000)", order, order, dealer, contract, entity, warehouse);
        jdbc.update("INSERT INTO dealer_order_payments(id, order_id, method, amount_cent, received_at, status) VALUES (?, ?, 'platform_online', 500000, ?, 'verified')",
                payment, order, at("2026-10-12T15:00"));
        jdbc.update("INSERT INTO finance_refunds (id, target_id, refund_amount_cent, refund_channel, refund_direction, reason, status, project_id, source_type,"
                + " requested_by, created_at, updated_at, succeeded_at) VALUES (?, ?, 100000, 'aggregate_pay', 'original', '原路退回', 'success', ?,"
                + " 'dealer_order_refund', 'usr_dbx_req', now(), now(), ?)", "rf_" + refund, refund, project, at("2026-11-05T15:00"));
        jdbc.update("INSERT INTO dealer_order_refunds(id, order_id, payment_id, amount_cent, status, finance_refund_id) VALUES (?, ?, ?, 100000, 'refunded', ?)",
                refund, order, payment, "rf_" + refund);
    }

    private String company(String tag, String name) {
        String id = "dbx_co_" + tag + "_" + s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", id, name + s);
        return id;
    }

    /** 在职服务人员：所属店可空（平台公司的人），所属主体就是发薪主体。 */
    private String performer(String tag, String merchant, String company) {
        String user = "usr_dbx_pf_" + tag + "_" + s;
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'staff', ?, ?, 'active', now())", user, user, project, merchant);
        jdbc.update("INSERT INTO staff_profiles (id, project_id, user_id, name, company_id, merchant_id, registration_status, status, employment_status,"
                + " created_at, updated_at) VALUES (?, ?, ?, '服务人员', ?, ?, 'approved', 'active', 'employed', now(), now())",
                "prof_" + user, project, user, company, merchant);
        return user;
    }

    private void dispatch(String user, String company) {
        jdbc.update("INSERT INTO staff_dispatch_records (id, user_id, company_id, merchant_id, project_id, start_date, status, created_at)"
                + " VALUES (?, ?, ?, ?, ?, DATE '2026-10-01', 'active', now())", "dsp_" + user, user, company, bar, project);
    }

    /** 财务代客下一张 500 元的点舞（管理费 20%），返回服务单编号。 */
    private String order(String merchant, String performer) throws Exception {
        String item = "dbx_svc_" + s;
        jdbc.update("INSERT INTO service_catalog_items (id, name, price_cent, duration_minutes, active, mgmt_fee_mode, mgmt_fee_value)"
                + " VALUES (?, '点舞', 50000, 15, TRUE, 'percent', 2000) ON CONFLICT (id) DO NOTHING", item);
        return send(finance, "/api/v1/services/orders", Map.of("catalog_item_id", item, "performer_user_id", performer, "bar_id", merchant)).path("id").asText();
    }

    /** 下单、确认收款，completedAt 不为空再完成；随后把收款、完成时点与份额所属月写死。 */
    private void serviceOrder(String merchant, String performer, String paidAt, String completedAt) throws Exception {
        String order = order(merchant, performer);
        send(finance, "/api/v1/services/orders/" + order + "/mark-paid", Map.of());
        jdbc.update("UPDATE service_orders SET created_at = ?, paid_at = ?, updated_at = ? WHERE id = ?", at(paidAt), at(paidAt), at(paidAt), order);
        if (completedAt != null) {
            JsonNode done = send(finance, "/api/v1/services/orders/" + order + "/complete", Map.of());
            assertThat(done.path("mgmt_fee_cent").asLong()).as("前置：管理费 100 元").isEqualTo(FEE);
            jdbc.update("UPDATE service_orders SET completed_at = ?, updated_at = ? WHERE id = ?", at(completedAt), at(completedAt), order);
            jdbc.update("UPDATE staff_commission_ledger SET month = ? WHERE source_type = 'service_order' AND source_id = ?",
                    YearMonth.from(days.businessDate(null, bar, at(completedAt).toInstant())).toString(), order);
        }
    }

    /** 现金结清的一张酒水账单。 */
    private void drinks(long cent, String settledAt) {
        jdbc.update("INSERT INTO spaces (id, project_id, space_name, space_type, status, created_at, updated_at)"
                + " VALUES (?, ?, '卡座区', 'unit', 'active', now(), now())", "dbx_space_" + s, project);
        jdbc.update("UPDATE bar_tables SET space_id = ? WHERE id = ?", "dbx_space_" + s, table);
        String order = "dbx_o_" + s;
        jdbc.update("INSERT INTO bar_orders (id, bar_id, merchant_id, table_id, order_source, status, total_amount_cent, currency, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, 'staff', 'submitted', ?, 'CNY', now(), now())", order, bar, bar, table, cent);
        jdbc.update("INSERT INTO bar_bills (id, bill_no, order_id, bar_id, merchant_id, table_id, subtotal_amount_cent, discount_amount_cent,"
                + " deposit_deduct_amount_cent, payable_amount_cent, paid_amount_cent, currency, payment_status, settlement_status, tip_amount_cent,"
                + " created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, 0, 0, ?, ?, 'CNY', 'paid', 'settled', 0, now(), now())",
                "dbx_b_" + s, "DBXB" + s, order, bar, bar, table, cent, cent, cent);
        jdbc.update("INSERT INTO bar_bill_settlements (id, bill_id, settle_channel, cashier_staff_id, settlement_amount_cent, merchant_id, settled_at)"
                + " VALUES (?, ?, 'cash', 'usr_dbx_cashier', ?, ?, ?)", "dbx_bs_" + s, "dbx_b_" + s, cent, bar, at(settledAt));
    }

    private RequestPostProcessor hr() throws Exception {
        return new WebLoginFixture(mockMvc, jdbc).staff("usr_dbx_hr_" + ++seq + "_" + s, "platform_admin", project, null, "staff.payroll.manage");
    }

    /** 人事按真实接口算 10 月工资并定格（计薪依据与 0 分税额直插已批原件），返回税前合计。 */
    private long pay(String user, String merchant, String payer, long base) throws Exception {
        RequestPostProcessor hr = hr();
        String actor = "usr_dbx_hr_" + seq + "_" + s;
        String facts = PayrollCrossFixture.facts(jdbc, json, user, project, merchant, payer, actor, OCT.toString(), base);
        Map<String, Object> request = Map.of("user_id", user, "month", OCT.toString(), "facts_id", facts, "statement_kind", "monthly");
        CalculationDraft calc = json.copy().setPropertyNamingStrategy(PropertyNamingStrategies.SNAKE_CASE)
                .convertValue(send(hr, "/api/v1/staff/payroll/calculations", request), CalculationDraft.class);
        Map<String, Object> settle = new HashMap<>(request);
        settle.put("calculation_id", calc.id());
        settle.put("tax_assessment_id", PayrollCrossFixture.approvedZeroTax(jdbc, json, calc, actor, project));
        send(hr, "/api/v1/staff/payroll/settlements", settle);
        return calc.beforeTaxCent();
    }

    /** 财务点「自动挂接」：工资单人工与收款手续费进费用台账。 */
    private void attachExpenses(YearMonth month) throws Exception {
        send(finance, "/api/v1/finance/merchant-expenses/sync-auto", Map.of("period", month.toString()));
    }

    private JsonNode send(RequestPostProcessor who, String url, Map<String, Object> body) throws Exception {
        Map<String, Object> keyed = new HashMap<>(body);
        keyed.put("idempotency_key", "dbx-" + ++seq + "-" + s);
        MockHttpServletResponse response = mockMvc.perform(post(url).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(keyed)))
                .andReturn().getResponse();
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(url + "：" + text).isEqualTo(200);
        return json.readTree(text).path("data");
    }

    private static Timestamp at(String beijing) {
        return Timestamp.from(LocalDateTime.parse(beijing).atZone(ZoneId.of("Asia/Shanghai")).toInstant());
    }

    /** 客人订台已付 200 元现金定金、尚未到店（前置态直插）。 */
    private String paidReservation() {
        String id = "res_dbx_" + s;
        jdbc.update("INSERT INTO bar_reservations (id, bar_id, merchant_id, table_id, reserved_at, guest_count, deposit_amount_cent, deposit_status,"
                + " deposit_channel, deposit_paid_at, order_source, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, 2, ?, 'paid', 'cash', ?, 'customer', 'reserved', now(), now())", id, bar, bar, table,
                Timestamp.from(Instant.parse("2026-08-15T12:00:00Z")), DEPOSIT, Timestamp.from(Instant.parse("2026-08-15T04:00:00Z")));
        return id;
    }

    /**
     * 店员在本吧核销终端核销一杯通票赠饮（终端请求体，蛇形键），返回核销编号。权益模板绑本吧赠饮商品、提供方＝本吧、可核 1 次；同票同人份本吧入场已核
     * （第十八批 Q 段第 148 条，直插一条核销成功记录）。
     */
    private String verifyGift(String tag) throws Exception {
        String code = "dbx-gift-" + tag + "-" + s;
        Instant now = Instant.now();
        Timestamp ts = Timestamp.from(now);
        String typeId = "tt_" + code;
        String templateId = "et_" + code;
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, stock_required, status, created_at, updated_at)"
                + " VALUES (?, '赠饮通票', 'fixed', FALSE, 'active', ?, ?)", typeId, ts, ts);
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, bar_item_ref,"
                + " created_at, updated_at) VALUES (?, '赠饮', 'gift_drink', 1, 0, 'active', ?, ?, ?)", templateId, product, ts, ts);
        ticketing.saveTicketOrder(new TicketOrderRecord("order_" + code, "ON-" + code, "cust_" + code, typeId, null, 1,
                LocalDate.parse("2026-06-18"), "web", null, 0L, null, 0L, 0L, "CNY", "paid", "issued", "created", now, now, null, null, null));
        String parent = "ti_" + code;
        jdbc.update("INSERT INTO ticket_instances (id, ticket_no, order_id, ticket_type_id, seq_in_order, num_people, total_times,"
                + " status, created_at, updated_at) VALUES (?, ?, ?, ?, 1, 1, 1, 'active', now(), now())", parent, "T-" + code, "order_" + code, typeId);
        ticketing.saveIssuedEntitlement(new IssuedEntitlementRecord("ent_" + code, code, typeId, "order_" + code, templateId, "gift_drink",
                bar, null, bar, 1, 0, 0L, "active", now.minusSeconds(60), now.plusSeconds(3600), now, now, 1, null,
                null, null, null, null, parent, 1, null, null));
        String entry = "en-" + code;
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status,"
                + " created_at, updated_at) VALUES (?, '酒吧入场', 'admission', 1, 0, 'active', now(), now())", "et_" + entry);
        ticketing.saveIssuedEntitlement(new IssuedEntitlementRecord("ent_" + entry, entry, typeId, "order_" + code, "et_" + entry, "admission",
                bar, null, bar, 1, 1, 0L, "active", now.minusSeconds(60), now.plusSeconds(3600), now, now, 1, null,
                null, null, null, null, parent, 1, null, null));
        jdbc.update("INSERT INTO ticket_verifications (id, verification_no, entitlement_id, entitlement_code, credential_type,"
                + " credential_payload, device_id, point_id, status, source_type, created_at, merchant_id, verified_people)"
                + " VALUES (?, ?, ?, ?, 'qr', ?, ?, ?, 'success', 'android_terminal_online', now(), ?, 1)",
                "ver_" + entry, "V-" + entry, "ent_" + entry, entry, entry, device, bar, bar);
        String body = mockMvc.perform(post("/api/v1/ticketing/verifications").with(barStaff).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "dbx-verify-" + tag + "-" + s, "credential_type", "qr",
                                "credential_payload", TicketCodeFixture.dynamic(jdbc, code, TicketCodeFixture.PROD_SECRET), "device_id", device, "point_id", bar, "business_context", Map.of()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("success"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return json.readTree(body).at("/data/id").asText();
    }

    /** 该月本吧整月五类标最终，另补一张该月已确认的空票务分账单（正式分红单与主体收入都要求当月分账已确认）。 */
    private void monthReady(YearMonth month) {
        markRangeFinal(jdbc, "bar", bar, month.atDay(1), month.atEndOfMonth());
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed')",
                "sb_dbx_" + month + "_" + s, project, month.atDay(1), month.atEndOfMonth());
    }

    /** 财务在分红页对本吧出该月正式单（真实请求，蛇形键），再查单据详情；有跳过即失败并带原因。返回详情 data。 */
    private JsonNode statement(YearMonth month) throws Exception {
        JsonNode data = json.readTree(mockMvc.perform(post("/api/v1/finance/dividends/statements/compute").with(finance)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "dbx-div-" + month + "-" + s, "period_label", month.toString(),
                                "kind", "official", "merchant_id", bar))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
        assertThat(data.path("computed")).as(data.toString()).hasSize(1);
        String id = data.path("computed").get(0).path("id").asText();
        return json.readTree(mockMvc.perform(get("/api/v1/finance/dividends/statements/" + id).with(finance))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    /** 分红单某类明细行的「金额|说明」。 */
    private static List<String> lines(JsonNode statement, String type) {
        List<String> out = new ArrayList<>();
        statement.path("lines").forEach(line -> {
            if (type.equals(line.path("line_type").asText())) {
                out.add(line.path("amount_cent").asLong() + "|" + line.path("detail").asText());
            }
        });
        return out;
    }

    /** 财务查本吧经营主体该月「主体收入成本利润」（真实请求，蛇形键），返回 data。 */
    private JsonNode profit(YearMonth month) throws Exception {
        return profit(entity, month);
    }

    private JsonNode profit(String company, YearMonth month) throws Exception {
        return json.readTree(mockMvc.perform(get("/api/v1/finance/entity-taxes/profits").param("business_entity_id", company)
                        .param("start_month", month.toString()).param("end_month", month.toString()).with(finance))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    /** 分红单某类明细行的合计。 */
    private static long sum(JsonNode statement, String type) {
        return lines(statement, type).stream().mapToLong(l -> Long.parseLong(l.substring(0, l.indexOf('|')))).sum();
    }

    /** 收入分项里某收入类型的金额（没有这一项为 0）。 */
    private static long revenue(JsonNode profit, String incomeType) {
        return amount(profit.path("revenue_items"), "income_type", incomeType);
    }

    private static long cost(JsonNode profit, String costType) {
        return amount(profit.path("cost_items"), "cost_type", costType);
    }

    private static long amount(JsonNode items, String key, String type) {
        for (JsonNode item : items) {
            if (type.equals(item.path(key).asText())) {
                return item.path("amount_cent").asLong();
            }
        }
        return 0L;
    }
}
