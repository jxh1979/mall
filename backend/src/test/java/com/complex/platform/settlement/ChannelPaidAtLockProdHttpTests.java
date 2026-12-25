package com.complex.platform.settlement;

// 文件版本：V0.02

import static com.complex.platform.settlement.RouteFeeRetroFixture.at;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.merchantbilling.MerchantAmountChangeNotifier;
import com.complex.platform.support.DailyCloseFixture;
import com.complex.platform.support.EntityTaxFixture;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.PassPoolFixtures;
import com.complex.platform.support.TestSecurityActors;
import com.complex.platform.support.TicketSalesContractTestFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DU 段第 513 条 513-R1（18DU 控制席判定第 513 条 1～5 点；JDU-18 控制席据规矩 16「票款按付款成功那一刻锁定费率」、2026-10-19 第 3 条「按客人付款成功
 * （售出）所在月计入」、追-71「以后的单存下客人真正付款时间按它判；以前的单没存，仍按收到那天」定；BSM:521「已发生的业务一律按当时生效的版本计算」；BSM:805「支付时间是这笔钱
 * 支付成功的时刻」）：美团、抖音回流的票按回流报文里客人付款的时刻定单店票服务费计费月，锁服务费、佣金与通路费所用版本，取通票分账方案与池里服务费、赠送权益预估成本的版本；
 * 回流没带付款时间的仍按收到（JDU-20）。
 * 晚到的单落进已过账的月份（JDU-19、JDU-21；追-119（逐条答复）「作废重开 8000 元，全部 1 月付」；附一类比追-49「也放执行当月，不并进原月单」、追-124「算退票当月」、追-122「都用原来的」；
 * BSM:755「已实收不足的补收差额」、BSM:1598、BSM:1761）：原月账单没付的连这笔一起作废重开、付清的另挂一笔补收，当天给酒吧发一条调整短信（异议截止用原账单的），到新账单的出账日
 * 不再逐笔发；分红、主体收入与利润记收到那个月、单列「门票综合服务费渠道晚到补收（所属…）」，原月数不动。
 *
 * <p>prod 档：渠道映射与回流登记走真实网页登录（WebLoginFixture）的平台账号、真实 HTTP、蛇形键（POST /api/v1/integration/order-syncs，provider_payload.paid_at 带
 * 客人付款时刻）；分红走 computeDividendStatements 与单据详情、主体利润走 getEntityTaxProfit；月结过账直调真实引擎（只按 source_type＝single_bar_service_fee 取单店服务费
 * 那几行，不断言钱路显示名）。各配置的新旧两版夹具直插：旧版 2013-09-01 启用、2013-09-20 被新版替换。客人付款固定在 2013-09-10、09-12 中午，收到即运行当时，当前月按该酒吧
 * 营业日取。分红方案、税费登记、最终标记为夹具直插；短信出口用 spy 只看调用。夹具随测试事务回滚。</p>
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
class ChannelPaidAtLockProdHttpTests {

    private static final YearMonth SOLD = YearMonth.of(2013, 9);
    /** 旧版启用时刻。 */
    private static final Instant OLD_FROM = at(SOLD.atDay(1), 0);
    /** 新版启用、旧版被替换的时刻。 */
    private static final Instant SWITCH = at(SOLD.atDay(20), 0);
    private static final String PAID_0910 = "2013-09-10T12:00:00+08:00";
    private static final String PAID_0912 = "2013-09-12T12:00:00+08:00";
    /** 分红主行说明（第 517 条 JDU-05 定的写法）。 */
    private static final String MAIN = "单一酒吧门票综合服务费（计费月＝售出月，同月整张退款剔除后按月封顶，跨月退票在退票当月单列退票调整；计费月 2013-09）";
    /** 分红单晚到补收行说明（18DU 控制席判定第 513 条第 4 点）。 */
    private static final String LATE_LINE = "门票综合服务费渠道晚到补收（所属 2013 年 9 月）";
    /** 晚到调整短信开头（18DU 控制席判定第 513 条第 5 点）。 */
    private static final String SMS = "门票综合服务费调整（渠道晚到的单，所属 2013 年 9 月）：";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private TicketDistributionSettlementService settlement;
    @Autowired private SettlementPostingService posting;
    @Autowired private SingleBarServiceFeeService fees;
    @Autowired private MerchantSettlementStatementNoticeJob notice;
    @MockitoSpyBean private MerchantAmountChangeNotifier notifier;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "cpl_prj_" + s;
    private final String bar = "cpl_bar_" + s;
    private final String type = "cpl_tt_" + s;
    private final String platformCo = "cpl_be_p_" + s;
    private final String barCo = "cpl_be_b_" + s;
    private final String provider = "cpl-mt-" + s;
    private final String single = "mt-sb-" + s;
    private String svcOld;
    private String svcNew;
    private String routeOld;
    private String routeNew;
    private String salesOld;
    private String salesNew;
    private RequestPostProcessor integrator;
    private RequestPostProcessor finance;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        InternalPayDayFixtures.seed(jdbc);
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '渠道晚到综合体', 'active', now(), now())",
                project);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', 'active', ?, now(), now())", bar, "渠道晚到酒吧" + s, project);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now()), (?, ?, 'management_company', 'active', now(), now())",
                platformCo, "娱乐平台公司" + s, barCo, "渠道晚到酒吧经营公司" + s);
        jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status, updated_by,"
                + " updated_at) VALUES (?, ?, 'ticket_service_fee', ?, 'entity', 'active', 'tester', DATE '2013-01-01')", "rsa_cpl_" + s, project, platformCo);
        // 单店门票：每张 500.00 元、一次入场，已发布、有已批准的销售合同。
        jdbc.update("""
                INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, weekday_price_cent, weekend_price_cent, holiday_price_cent,
                    stock_required, status, validity_days, bar_id, refundable, created_at, updated_at)
                VALUES (?, ?, 'flat', 50000, 50000, 50000, FALSE, 'published', 1, ?, TRUE, now(), now())""", type, "渠道晚到单店门票" + s, bar);
        bind(type, template("entry", "入场", null), 50000L, null);
        TicketSalesContractTestFixtures.approvedPublished(jdbc, json, type, project, bar);
        // 售票合同夹具把酒吧经营主体改成了项目公司，这里挂回酒吧自己的经营主体（分红与主体利润按它取）。
        jdbc.update("UPDATE merchants SET business_entity_id = ? WHERE id = ?", barCo, bar);
        // 本酒吧本票种门票综合服务费：旧版 5%、新版 10%，都不封顶——一张 500.00 元的票旧版费 25.00 元、新版 50.00 元。
        svcOld = serviceFee(bar, type, 500, true);
        svcNew = serviceFee(bar, type, 1000, false);
        // 本综合体美团通路费：旧版 1%、新版 2%；美团佣金（销售渠道费）：旧版 8%、新版 12%。
        routeOld = channelFee("route", 100, true);
        routeNew = channelFee("route", 200, false);
        salesOld = channelFee("sales", 800, true);
        salesNew = channelFee("sales", 1200, false);
        // 月度分红方案（已生效），收入域只有门票；经营主体各月税费登记已生效（第十八批裁决 42）。
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, platform_share_bps, period_type, revenue_domains,"
                + " include_inventory_cost, status, payout_pay_slot, effective_from, reason, period_min_months, period_max_months, principal_type,"
                + " arrears_offset_enabled, platform_share_min_bps, platform_share_max_bps) VALUES (?, ?, 'usr_cpl_principal', 6000, 'monthly', 'ticket',"
                + " TRUE, 'active', 1, DATE '2000-01-01', '工商登记持股比例', 1, 12, 'individual', FALSE, 5000, 9000)", "divp_cpl_" + s, bar);
        EntityTaxFixture.taxDeclaredForAllMonths(jdbc, bar);
        jdbc.update("UPDATE terminal_capability_switches SET enabled = TRUE WHERE capability_code = 'integration.ticket_channel.sync'");
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        integrator = web.staff("usr_cpl_i_" + s, "platform_admin", project, null, "integration.channel_store_map.manage",
                "integration.order_sync.manage", "ticket.order.create", "finance.payment_intent.create", "finance.payment.register", "ticket.ticket.issue");
        finance = web.staff("usr_cpl_f_" + s, "staff", project, null, "finance.dividend.manage", "finance.dividend.view", "finance.entity_tax.view");
        data(postJson(integrator, "/api/v1/integration/channel-store-maps", Map.of("idempotency_key", "cpl-store-" + s, "provider_code", provider,
                "channel", "meituan", "external_store_id", "mt-store-" + s, "merchant_id", bar)));
        map(single, type);
    }

    /**
     * L1（513-R1 ①②③，JDU-18、JDU-20）：客人 2013-09-10 中午在美团付款、现在才回流——单店票计 2013-09 服务费、按那天在用的旧版 5% 锁 25.00 元，通路费 1%、佣金 8% 也取
     * 那天的旧版，客人付款时刻照存；回流没带付款时间的照收到：计当前营业月、新版 10%（50.00 元）、通路费 2%、佣金 12%。改前一律按收到时刻取现行版：断言红。
     */
    @Test
    void reflowLocksFeesAndBillingMonthAtCustomerPaidAt() throws Exception {
        String paid = reflow(single, PAID_0910);
        String received = reflow(single, null);

        YearMonth now = fees.businessMonth(project, bar, Instant.now());
        Timestamp customerPaid = jdbc.queryForObject("SELECT customer_paid_at FROM ticket_orders WHERE id = ?", Timestamp.class, paid);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(customerPaid.toInstant()).as("客人付款时刻照存").isEqualTo(Instant.parse("2013-09-10T04:00:00Z"));
            soft.assertThat(locks(paid)).as("按客人付款时刻：计费月｜服务费版本｜服务费｜通路费版本｜通路费率｜佣金版本｜佣金率")
                    .isEqualTo("2013-09-01|" + svcOld + "|2500|" + routeOld + "|100|" + salesOld + "|800");
            soft.assertThat(locks(received)).as("没带付款时间的照收到")
                    .isEqualTo(now.atDay(1) + "|" + svcNew + "|5000|" + routeNew + "|200|" + salesNew + "|1200");
        });
    }

    /**
     * L2（513-R1 ④⑤，JDU-19、JDU-21）：2013-09-10 付款的一张先回流（9 月还没过账，照常并进 9 月），9 月月结过账挂 25.00 元没付；2013-09-12 付款的一张现在才回流——计费月仍
     * 是 9 月；9 月账单作废、重开 50.00 元，调整行记收到当月、改计 +25.00 元；当天给酒吧发一条调整短信「应补交 25.00 元；2013 年 9 月账单 25.00 元作废，重开 50.00 元」，
     * 异议截止用原账单的，幂等键 sbf-late:订单号；到重开那张的出账日不再逐笔发出账短信。9 月分红主行仍 −25.00 元，本月单列「门票综合服务费渠道晚到补收（所属 2013 年 9 月）」
     * −25.00 元；娱乐平台公司 9 月收入仍 25.00 元、本月 25.00 元写所属月；酒吧经营主体 9 月成本仍 25.00 元，本月单列「费用·门票综合服务费渠道晚到补收（单店门票）」
     * 25.00 元、不进本月服务费项与追溯项。改前晚到那张按收到时刻计本月：断言红。
     */
    @Test
    void lateReflowIntoPostedMonthReopensUnpaidBillAndListsInReceiveMonth() throws Exception {
        reflow(single, PAID_0910);
        markFinal(SOLD);
        postMonth();
        assertThat(receivables()).as("前置：9 月月账单 25.00 元").containsExactly(2_500L);
        LocalDate deadline = deadline(bill());
        assertThat(feeLines(statement(SOLD))).as("前置：9 月分红主行").containsExactly("-2500|" + MAIN);
        YearMonth now = fees.businessMonth(project, bar, Instant.now());
        ready(now);

        String late = reflow(single, PAID_0912);

        String month = billingMonth(late);
        List<Long> amounts = receivables();
        List<Map<String, Object>> adjustment = lateAdjustment(late);
        List<String> sold = feeLines(statement(SOLD));
        List<String> current = feeLines(statement(now));
        JsonNode platformSold = profit(platformCo, SOLD);
        JsonNode platformNow = profit(platformCo, now);
        JsonNode barSold = profit(barCo, SOLD);
        JsonNode barNow = profit(barCo, now);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(month).as("晚到那张计费月仍按客人付款").isEqualTo("2013-09-01");
            soft.assertThat(amounts).as("原账单 25.00 元作废（冲正），重开 50.00 元").containsExactly(2_500L, -2_500L, 5_000L);
            soft.assertThat(adjustment).as("调整行：记收到当月｜改计｜作废重开搬过来的｜补收").extracting(a -> a.get("accounting_period") + "|"
                    + a.get("late_carried") + "|" + a.get("reopened_cent") + "|" + a.get("supplement_cent")).containsExactly(now + "|2500|2500|2500");
            soft.assertThat(sold).as("9 月分红主行不动").containsExactly("-2500|" + MAIN);
            soft.assertThat(current).as("本月分红单列晚到补收").containsExactly("-2500|" + LATE_LINE);
            soft.assertThat(item(platformSold, "revenue_items", "income_type", "ticket")).as("平台主体 9 月收入不动").isEqualTo("2500|");
            soft.assertThat(item(platformNow, "revenue_items", "income_type", "ticket")).as("平台主体本月收入写晚到补收所属月")
                    .isEqualTo("2500|单一酒吧门票综合服务费渠道晚到补收（所属 2013 年 9 月）");
            soft.assertThat(item(barSold, "cost_items", "cost_type", "expense_ticket_service_fee")).as("酒吧主体 9 月成本不动").isEqualTo("2500|");
            soft.assertThat(item(barNow, "cost_items", "cost_type", "expense_ticket_service_fee_late_arrival")).as("酒吧主体本月单列晚到补收")
                    .isEqualTo("2500|");
            soft.assertThat(item(barNow, "cost_items", "cost_type", "expense_ticket_service_fee")).as("不进本月服务费项").isEmpty();
            soft.assertThat(item(barNow, "cost_items", "cost_type", "expense_ticket_service_fee_retro")).as("不进追溯项").isEmpty();
        });
        verify(notifier).notifyAfterCommit(eq(bar), eq("adjustment"), eq(2_500L),
                eq(SMS + "应补交 25.00 元；2013 年 9 月账单 25.00 元作废，重开 50.00 元"), eq(deadline), isNull(), eq(project), eq("sbf-late:" + late));
        String reopened = newestBill();
        notice.notifyVisibleStatements(jdbc.queryForObject("SELECT visible_at FROM internal_payable_schedules WHERE ar_ap_item_id = ?",
                Timestamp.class, reopened).toInstant());
        verify(notifier, never()).notifyAfterCommit(any(), eq("settlement_statement"), anyLong(), any(), any(), any(), any(), eq(reopened));
    }

    /**
     * L3（513-R1 ④⑤，JDU-19、JDU-21；BSM:755「已实收不足的补收差额」）：9 月月账单 25.00 元付清后，2013-09-12 付款的一张现在才回流——原账单不动，另挂一笔补收
     * 25.00 元；当天调整短信「应补交 25.00 元」，异议截止用原账单的。改前没有补收：断言红。
     */
    @Test
    void lateReflowIntoPaidMonthAddsSupplement() throws Exception {
        reflow(single, PAID_0910);
        markFinal(SOLD);
        postMonth();
        assertThat(receivables()).as("前置：9 月月账单 25.00 元").containsExactly(2_500L);
        LocalDate deadline = deadline(bill());
        jdbc.update("UPDATE ar_ap_items SET paid_amount_cent = amount_cent, unpaid_amount_cent = 0, status = 'settled'"
                + " WHERE direction = 'receivable' AND source_type = 'single_bar_service_fee' AND counterparty_id = ?", bar);

        String late = reflow(single, PAID_0912);

        List<Long> amounts = receivables();
        List<Map<String, Object>> adjustment = lateAdjustment(late);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(amounts).as("原账单不动，另挂补收 25.00 元").containsExactly(2_500L, 2_500L);
            soft.assertThat(adjustment).as("补收 25.00 元、没有作废重开").extracting(a -> a.get("reopened_cent") + "|" + a.get("supplement_cent")
                    + "|" + a.get("late_carried")).containsExactly("0|2500|2500");
        });
        verify(notifier).notifyAfterCommit(eq(bar), eq("adjustment"), eq(2_500L), eq(SMS + "应补交 25.00 元"), eq(deadline), isNull(), eq(project),
                eq("sbf-late:" + late));
    }

    /**
     * L4（513-R1 ②③，JDU-18、JDU-20）：酒吧通票客人 2013-09-10 中午付款、现在才回流——取那天在用的分账方案（新方案 2013-09-20 才生效）、池里门票综合服务费与赠送权益
     * 预估成本的旧版（按件计，赠饮内部结算价取那天的 30.00 元）；回流没带付款时间的取新方案、新版服务费与按票计 99.00 元。改前一律取现行：断言红。
     */
    @Test
    void passReflowTakesSchemeAndPoolCostsAtCustomerPaidAt() throws Exception {
        String pass = "cpl_pass_" + s;
        jdbc.update("""
                INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, weekday_price_cent, weekend_price_cent, holiday_price_cent,
                    stock_required, status, validity_days, refundable, created_at, updated_at)
                VALUES (?, ?, 'flat', 50000, 50000, 50000, FALSE, 'published', 1, TRUE, now(), now())""", pass, "渠道晚到酒吧通票" + s);
        bind(pass, template("entry", "入场", null), 50000L, null);
        String drink = "sku_cpl_" + s;
        bind(pass, template("gift_item", "赠饮", drink), 0L, "platform_funded");
        catalog(drink, 3000L, true);
        catalog(drink, 5000L, false);
        String giftOld = gift(pass, "by_item", null, true);
        String giftNew = gift(pass, "by_ticket_amount", 9900L, false);
        String passSvcOld = serviceFee(null, pass, 500, true);
        String passSvcNew = serviceFee(null, pass, 1000, false);
        String schemeOld = PassPoolFixtures.scheme(jdbc, "tdsv_cpl_o_" + s, project, Map.of(1, new int[] {10000}));
        String schemeNew = "tdsv_cpl_n_" + s;
        jdbc.update("INSERT INTO ticket_distribution_scheme_versions (id, project_id, status, notified_at, effective_at) VALUES (?, ?, 'notified', ?, ?)",
                schemeNew, project, Timestamp.from(OLD_FROM), Timestamp.from(SWITCH));
        jdbc.update("INSERT INTO ticket_distribution_participant_tiers (version_id, participant_count, rank_no, share_bps) VALUES (?, 1, 1, 10000)",
                schemeNew);
        TicketSalesContractTestFixtures.approvedPublished(jdbc, json, pass, project, bar);
        map("mt-pass-" + s, pass);

        String paid = reflow("mt-pass-" + s, PAID_0910);
        String received = reflow("mt-pass-" + s, null);

        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(pool(paid)).as("按客人付款时刻：方案｜服务费版本｜预估成本版本｜预估成本")
                    .isEqualTo(schemeOld + "|" + passSvcOld + "|" + giftOld + "|3000");
            soft.assertThat(pool(received)).as("没带付款时间的照收到").isEqualTo(schemeNew + "|" + passSvcNew + "|" + giftNew + "|9900");
        });
    }

    // ───────── 夹具 ─────────

    /** 平台账号按后台真实请求形状（蛇形键）登记一条美团回流（一张、500.00 元）；paidAt 空＝报文不带客人付款时间。返回本地票务订单号。 */
    private String reflow(String product, String paidAt) throws Exception {
        String key = "cpl-" + (++seq) + "-" + s;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("external_store_id", "mt-store-" + s);
        payload.put("external_product_id", product);
        payload.put("quantity", 1);
        if (paidAt != null) {
            payload.put("paid_at", paidAt);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", key);
        body.put("provider_code", provider);
        body.put("business_type", "ticket");
        body.put("sync_type", "order");
        body.put("external_business_id", "mt-order-" + key);
        body.put("status", "received");
        body.put("amount_cent", 50000);
        body.put("currency", "CNY");
        body.put("channel", "meituan");
        body.put("external_channel_order_id", "mtord-" + key);
        body.put("provider_payload", payload);
        JsonNode sync = data(postJson(integrator, "/api/v1/integration/order-syncs", body));
        assertThat(sync.path("status").asText()).as(sync.toString()).isEqualTo("synced");
        return sync.path("provider_payload").path("local_ticket_order_id").asText();
    }

    private void map(String product, String ticketType) throws Exception {
        data(postJson(integrator, "/api/v1/integration/channel-ticket-type-maps", Map.of("idempotency_key", "cpl-map-" + product, "provider_code", provider,
                "channel", "meituan", "external_product_id", product, "ticket_type_id", ticketType)));
    }

    /** 本酒吧的权益模板（catalogCode 非空＝平台出资的实物赠送，提供方本酒吧）。 */
    private String template(String entitlementType, String name, String catalogCode) {
        String id = "cpl_et_" + (++seq) + "_" + s;
        jdbc.update("""
                INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, merchant_id,
                    entitlement_kind, catalog_item_code, created_at, updated_at) VALUES (?, ?, ?, 1, 0, 'active', ?, ?, ?, now(), now())""",
                id, name + s, entitlementType, bar, catalogCode == null ? "virtual" : "physical", catalogCode);
        return id;
    }

    /** 票面一项权益（costBearer 空＝不涉成本的付费组成）。 */
    private void bind(String ticketType, String template, long componentPrice, String costBearer) {
        jdbc.update("""
                INSERT INTO ticket_type_entitlements (id, ticket_type_id, entitlement_template_id, quantity, total_times, num_people, value_amount_cent,
                    component_price_cent, cost_bearer, created_at, updated_at) VALUES (?, ?, ?, 1, 1, 1, ?, ?, ?, now(), now())""",
                "cpl_b_" + (++seq) + "_" + s, ticketType, template, componentPrice, componentPrice, costBearer);
    }

    /** 一版门票综合服务费（old＝旧版：2013-09-01 启用、2013-09-20 被替换；否则新版：2013-09-20 启用、现行）。 */
    private String serviceFee(String merchant, String ticketType, int bps, boolean old) {
        String id = "csfc_cpl_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO comprehensive_service_fee_configs (id, project_id, merchant_id, ticket_type_id, fee_bps, monthly_cap_amount_cent,"
                + " status, is_draft, activated_at, updated_at) VALUES (?, ?, ?, ?, ?, NULL, ?, FALSE, ?, ?)", id, project, merchant, ticketType, bps,
                old ? "inactive" : "active", Timestamp.from(old ? OLD_FROM : SWITCH), Timestamp.from(SWITCH));
        return id;
    }

    /** 一版本综合体美团渠道费（route 通路费、sales 佣金）；新旧同上。 */
    private String channelFee(String layer, int bps, boolean old) {
        String id = "cfc_cpl_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO channel_fee_configs (id, project_id, channel, fee_layer, fee_bps, status, is_draft, version_no, activated_at, updated_at)"
                + " VALUES (?, ?, 'meituan', ?, ?, ?, FALSE, ?, ?, ?)", id, project, layer, bps, old ? "inactive" : "active", old ? 1 : 2,
                Timestamp.from(old ? OLD_FROM : SWITCH), Timestamp.from(SWITCH));
        return id;
    }

    /** 一版赠送权益预估成本（本综合体本通票）；新旧同上。 */
    private String gift(String ticketType, String mode, Long amount, boolean old) {
        String id = "pgc_cpl_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO pass_gift_cost_configs (id, project_id, ticket_type_id, prededuct_mode, ticket_gift_amount_cent, status, is_draft,"
                + " updated_by, activated_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, FALSE, 'tester', ?, ?)", id, project, ticketType, mode, amount,
                old ? "inactive" : "active", Timestamp.from(old ? OLD_FROM : SWITCH), Timestamp.from(SWITCH));
        return id;
    }

    /** 一版本酒吧赠饮内部结算价目录行；新旧同上。 */
    private void catalog(String code, long price, boolean old) {
        jdbc.update("""
                INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, updated_by,
                    created_at, updated_at, activated_at) VALUES (?, ?, ?, 'gift_item', '赠饮', ?, ?, FALSE, 'tester', ?, ?, ?)""",
                "ipc_cpl_" + (++seq) + "_" + s, code, bar, price, old ? "inactive" : "active", Timestamp.from(OLD_FROM), Timestamp.from(SWITCH),
                Timestamp.from(old ? OLD_FROM : SWITCH));
    }

    /** 该单的锁定：计费月｜服务费版本｜服务费｜通路费版本｜通路费率｜佣金版本｜佣金率。 */
    private String locks(String order) {
        return jdbc.queryForObject("""
                SELECT concat(m.billing_month, '|', t.config_id, '|', t.fee_cent, '|', r.config_id, '|', r.fee_bps, '|', c.sales_fee_config_id, '|',
                              c.sales_fee_bps)
                  FROM single_bar_service_fee_tickets t JOIN single_bar_service_fee_months m ON m.id = t.month_id
                  LEFT JOIN ticket_payment_route_fees r ON r.order_id = t.order_id
                  LEFT JOIN ticket_order_channel_fees c ON c.order_id = t.order_id
                 WHERE t.order_id = ?""", String.class, order);
    }

    /** 通票池快照：方案｜服务费版本｜预估成本版本｜预估成本。 */
    private String pool(String order) {
        return jdbc.queryForObject("SELECT concat(scheme_version_id, '|', service_fee_config_id, '|', gift_cost_config_id, '|', gift_cost_cent)"
                + " FROM pass_pool_snapshots WHERE order_id = ?", String.class, order);
    }

    private String billingMonth(String order) {
        return jdbc.queryForObject("SELECT m.billing_month::text FROM single_bar_service_fee_tickets t JOIN single_bar_service_fee_months m ON m.id = t.month_id"
                + " WHERE t.order_id = ?", String.class, order);
    }

    /** 该单计费月的调整行（本类不退票，有就是晚到那行；列不存在、行不存在时都不报错，好让改前断言红）。 */
    private List<Map<String, Object>> lateAdjustment(String order) {
        return jdbc.queryForList("SELECT a.accounting_period, COALESCE((to_jsonb(a) ->> 'late_carried_cent')::bigint, 0) AS late_carried,"
                + " a.reopened_cent, a.supplement_cent FROM single_bar_service_fee_adjustments a"
                + " WHERE a.month_id IN (SELECT t.month_id FROM single_bar_service_fee_tickets t WHERE t.order_id = ?)", order);
    }

    /** 月结并过账 2013-09（真实引擎）。 */
    private void postMonth() {
        TestSecurityActors.asPlatformAdmin();
        posting.postBill(settlement.settleMonth(project, SOLD));
    }

    /** 本酒吧单店服务费应收各行金额。 */
    private List<Long> receivables() {
        return jdbc.queryForList("SELECT amount_cent FROM ar_ap_items WHERE direction = 'receivable' AND source_type = 'single_bar_service_fee'"
                + " AND counterparty_id = ? ORDER BY created_at, id", Long.class, bar);
    }

    /** 本酒吧 9 月月账单（单店服务费应收的根行，最早一张）。 */
    private String bill() {
        return jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE direction = 'receivable' AND source_type = 'single_bar_service_fee'"
                + " AND counterparty_id = ? AND origin_item_id IS NULL ORDER BY created_at, id LIMIT 1", String.class, bar);
    }

    /** 本酒吧最新一张单店服务费应收根行。 */
    private String newestBill() {
        return jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE direction = 'receivable' AND source_type = 'single_bar_service_fee'"
                + " AND counterparty_id = ? AND origin_item_id IS NULL ORDER BY created_at DESC, id DESC LIMIT 1", String.class, bar);
    }

    /** 往来付款时点行的异议截止。 */
    private LocalDate deadline(String item) {
        return jdbc.queryForObject("SELECT objection_deadline FROM internal_payable_schedules WHERE ar_ap_item_id = ?", LocalDate.class, item);
    }

    /** 酒吧与项目整月五类标最终。 */
    private void markFinal(YearMonth month) {
        DailyCloseFixture.markRangeFinal(jdbc, "bar", bar, month.atDay(1), month.atEndOfMonth());
        DailyCloseFixture.markRangeFinal(jdbc, "project", project, month.atDay(1), month.atEndOfMonth());
    }

    /** 整月标最终，另补一张该月已确认的空票务分账单（分红正式单、主体收入都要求当月分账已确认）。 */
    private void ready(YearMonth month) {
        markFinal(month);
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed')",
                "sb_cpl_" + month + "_" + s, project, month.atDay(1), month.atEndOfMonth());
    }

    /** 财务在分红页对本吧出该月正式单（computed 恰本方案一张、没有跳过），再查单据详情；返回详情 data。 */
    private JsonNode statement(YearMonth month) throws Exception {
        JsonNode data = data(postJson(finance, "/api/v1/finance/dividends/statements/compute", Map.of("idempotency_key", "cpl-div-" + s + "-" + (++seq),
                "period_label", month.toString(), "kind", "official", "merchant_id", bar)));
        assertThat(data.path("skipped")).as(data.toString()).isEmpty();
        assertThat(data.path("computed")).as(data.toString()).hasSize(1);
        return data(mockMvc.perform(get("/api/v1/finance/dividends/statements/" + data.path("computed").get(0).path("id").asText()).with(finance)));
    }

    /** 分红单上门票综合服务费各行「金额|说明」。 */
    private static List<String> feeLines(JsonNode statement) {
        List<String> out = new ArrayList<>();
        statement.path("lines").forEach(line -> {
            if ("expense_ticket_service_fee".equals(line.path("line_type").asText())) {
                out.add(line.path("amount_cent").asLong() + "|" + line.path("detail").asText());
            }
        });
        return out;
    }

    /** 财务查该主体该月「主体收入成本利润」。 */
    private JsonNode profit(String entity, YearMonth month) throws Exception {
        return data(mockMvc.perform(get("/api/v1/finance/entity-taxes/profits").param("business_entity_id", entity)
                .param("start_month", month.toString()).param("end_month", month.toString()).with(finance)));
    }

    /** 收入或成本分项里 key＝type 那一项的「金额|说明」（说明为空写空串；没有这一项返回空串）。 */
    private static String item(JsonNode data, String field, String key, String type) {
        for (JsonNode n : data.path(field)) {
            if (type.equals(n.path(key).asText())) {
                return n.path("amount_cent").asLong() + "|" + (n.hasNonNull("note") ? n.path("note").asText() : "");
            }
        }
        return "";
    }

    private ResultActions postJson(RequestPostProcessor who, String path, Object body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private JsonNode data(ResultActions call) throws Exception {
        MvcResult result = call.andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as(body).isEqualTo(200);
        return json.readTree(body).path("data");
    }
}
