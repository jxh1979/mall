package com.complex.platform.settlement;

// 文件版本：V0.02

import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.bar.BarBillingService;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.customer.CustomerRecord;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.customer.CustomerStoredValueAccountRecord;
import com.complex.platform.finance.MerchantFeeScheduleFixture;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.EntityTaxFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.SoftAssertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 GF 段第 1113 条（BSM:521「追溯的范围与影响金额逐笔留痕」；BSM:749「门票与储值卡充值以外，凡经支付宝、微信、银联等第三方支付收取的款项……都要计
 * 通路费……由收款的一方承担，计入其成本……退款时，退掉部分的通路费一并冲回」；BSM:1761「已封账历史账单不回改，跨月退款和调整在当期生成冲正」）：手续费费率追溯延伸到
 * 门票以外的收款——逐笔列单、批准即执行、差额进各收款方执行当月的费用、执行后再退款按比例冲回。
 *
 * <p>prod 档，配置员、财务、最高权限都走真实网页登录，提交、批准、登记、归集、查账都经真实接口。微信通路费第 1 版 0.60%（录错）2026-01-01 起、第 2 版 0.38%
 * 2026-11-05 起，追 2026-08-01 至第 2 版生效前。执行时刻取数据库时钟，执行后把差额的执行时刻挪到 2026-11-10，月份断言不随跑测试的日子变。金额期望都是手算。</p>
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
class RouteFeeRetroReceiptsProdHttpTests {

    private static final String AUG = "2026-08";
    private static final String NOV = "2026-11";
    private static final String DEC = "2026-12";
    private static final String BASE = "/api/v1/settlement/config/retro-applications";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private SettlementSettledConsumer settled;
    @Autowired private RouteFeeShares shares;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private BarBillingService billing;
    @Autowired private CustomerRepository customers;

    private final String s = String.valueOf(System.nanoTime());
    private RouteFeeRetroFixture f;
    private WebLoginFixture web;
    private String project;
    private String city;
    private String platform;
    private RequestPostProcessor drafter;
    private RequestPostProcessor finance;
    private RequestPostProcessor master;
    private String evidence;
    private int seq;

    @BeforeEach
    void world() throws Exception {
        f = new RouteFeeRetroFixture(jdbc, null, events, settled, shares, reviews, transactions, businessDays);
        web = new WebLoginFixture(mockMvc, jdbc);
        project = f.project;
        MerchantFeeScheduleFixture.seed(jdbc, project);
        f.retroRoute();
        jdbc.update("INSERT INTO spaces(id,project_id,space_name,space_type,status,created_at,updated_at) VALUES(?,?,'卡座区','unit','active',now(),now())",
                "rfr_space_" + s, project);
        // 全局通路费（别的用例留下的）本用例里停用。
        jdbc.update("UPDATE channel_fee_configs SET status = 'inactive', updated_at = TIMESTAMPTZ '2020-01-01 00:00:00+08'"
                + " WHERE fee_layer = 'route' AND project_id IS NULL AND status = 'active'");
        rate("wx1", project, "wechat", 60, 1, "2026-01-01");
        replaceRate("wx1", "wx2", 38, 2, "2026-11-05");
        city = company("1", "project_company", "venue_rent");
        jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", city, project);
        platform = company("2", "management_company", "all_pass_ticket");
        drafter = web.staff("usr_rfr_cfg_" + s, "staff", project, null, "settlement.config.manage", "settlement.config.view");
        finance = web.staff("usr_rfr_fin_" + s, "staff", project, null, "finance.merchant_expense.manage", "finance.dividend.manage",
                "finance.dividend.view", "finance.entity_tax.view", "finance.ar_ap.manage");
        master = web.master();
        evidence = data(mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                .file(new MockMultipartFile("file", "statement.pdf", "application/pdf", "%PDF-1.4 rfr".getBytes(StandardCharsets.UTF_8)))
                .param("business_type", "settlement_config_retro_application").with(master))).path("id").asText();
    }

    /**
     * 1113-R1 列单：酒吧账单微信 1000 元、场地租金微信 50000 元、停车微信 20 元各一行（6.00→3.80、300.00→190.00、0.12→0.08），合计少记 112.24 元；同一天的现金账单、
     * 刷储值卡的账单与微信充值不列（追-91）。改前明细 0 笔。
     */
    @Test
    void everyThirdPartyReceiptOutsideTicketsIsListed() throws Exception {
        String bar = bar("1");
        String bill = bill(bar);
        String wechat = settle(bill, "wechat", 100_000, "2026-08-15T21:00");
        settle(bill(bar), "cash", 30_000, "2026-08-15T21:10");
        settle(bill(bar), "stored_value", 20_000, "2026-08-15T21:20");
        topup(50_000, "2026-08-15T12:00");
        String rent = rentPaid(5_000_000, "2026-08-20T15:00");
        String parking = parking(2_000, "2026-08-15T18:00");

        String app = submit(drafter, "wx2", null);
        JsonNode detail = detail(app);

        assertThat(items(detail)).as("只列门票以外的微信收款，逐笔原费→新费").containsExactlyInAnyOrder(wechat + ":600→380", rent + ":30000→19000",
                parking + ":12→8");
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(detail.at("/submitted_summary/impact_cent").asLong()).as("合计少记 112.24 元").isEqualTo(11_224);
            JsonNode item = item(detail, wechat);
            soft.assertThat(item.path("document_type").asText()).isEqualTo("route_fee_receipt");
            soft.assertThat(item.path("document_label").asText()).isEqualTo("通路费追溯酒吧 · 酒吧账单 · " + bill.replace("rfr_b_", "B") + " · 微信付 1,000.00 元");
            soft.assertThat(item.path("original_label").asText()).isEqualTo("0.60%（第 1 版）");
            soft.assertThat(item.path("business_date").asText()).isEqualTo("2026-08-15");
            soft.assertThat(item.path("impact_label").asText()).isEqualTo("自收，不产生补退");
            soft.assertThat(item(detail, rent).path("document_label").asText()).contains("通路费公司", "合同租金", "微信付 50,000.00 元");
        });
    }

    /**
     * 1113-R1 净额与版本：账单 1000 元执行前已退 400 元的按净 600 元算（3.60→2.28，追-90）；追全平台版时，综合体自己配过 0.45% 那版收的不列、那版之前按全平台
     * 0.60% 收的照列（追-37、追-38）；同一笔追过一次再追，原费按上次执行后的数（追-2）。收款时没配费率的原费 0、写「原来没配费率」（追-93）。
     */
    @Test
    void refundsOwnRatesAndEarlierRetroAreRespected() throws Exception {
        String bar = bar("1");
        String bill = bill(bar);
        String partly = settle(bill, "wechat", 100_000, "2026-08-15T21:00");
        refund(bill, 40_000, "2026-08-16T20:00", "2026-08-17T15:00");
        String bare = settle(bill(bar), "unionpay", 10_000, "2026-08-15T22:00");
        rate("up1", project, "unionpay", 50, 1, "2026-11-05");
        rate("ali1", null, "alipay", 60, 1, "2026-01-01");
        replaceRate("ali1", "ali2", 38, 2, "2026-11-05");
        String global = settle(bill(bar), "alipay", 100_000, "2026-08-05T21:00");
        rate("ali9", project, "alipay", 45, 1, "2026-08-10");
        settle(bill(bar), "alipay", 100_000, "2026-08-15T21:00");

        String first = submit(drafter, "wx2", null);
        assertThat(items(detail(first))).as("已退 400 元不算").containsExactly(partly + ":360→228");
        JsonNode missing = detail(submit(drafter, "up1", null));
        assertThat(items(missing)).as("收款时没配费率的也补").containsExactly(bare + ":0→50");
        assertThat(item(missing, bare).path("original_label").asText()).isEqualTo("原来没配费率");
        assertThat(items(detail(submit(master, "ali2", project)))).as("按综合体自己那版收的不动").containsExactly(global + ":600→380");

        approve(first);
        happened(first, "2026-11-10T15:00");
        replaceRate("wx2", "wx3", 30, 3, "2026-11-12");
        JsonNode again = detail(submit(drafter, "wx3", null));
        assertThat(items(again)).as("再追一次，原费按上次执行后的 2.28 元").containsExactly(partly + ":228→180");
        assertThat(item(again, partly).path("original_label").asText()).isEqualTo("0.38%（第 2 版，追溯过）");
    }

    /** 1113-R1 聚合支付 0.60% 改 0.38%：服务点单 200 元 1.20→0.76、经销线上收款 1000 元 6.00→3.80，与账单同样列。 */
    @Test
    void aggregatePayReceiptsAreListedToo() throws Exception {
        rate("agg1", project, "aggregate_pay", 60, 1, "2026-01-01");
        replaceRate("agg1", "agg2", 38, 2, "2026-11-05");
        String bar = bar("1");
        String service = serviceOrder(bar, 20_000, "2026-08-10T23:00");
        String dealer = dealerPaid(owner(bar), 100_000, "2026-08-12T15:00");

        JsonNode detail = detail(submit(drafter, "agg2", null));

        assertThat(items(detail)).containsExactlyInAnyOrder(service + ":120→76", dealer + ":600→380");
        assertThat(item(detail, service).path("document_label").asText()).contains("服务点单", "聚合支付付 200.00 元");
        assertThat(item(detail, dealer).path("document_label").asText()).contains("经销订单", "聚合支付付 1,000.00 元");
    }

    /**
     * 1113-R2 只有自收单据的申请批准即执行、不等登记对方结清（追-84；RF-Q3「游乐公司等自收那部分不等登记」）：差额三行 −220、−11000、−4；各家汇总只有
     * 「归各收款方自己的」两行，没有「先挂着的」；详情没有「对方结清」一节、登记回 409；送审文字补 0、退 0、共 0 家，另写少记 112.24 元。
     */
    @Test
    void selfCollectedReceiptsExecuteOnApprovalWithoutCounterparty() throws Exception {
        String bar = bar("1");
        String bill = settle(bill(bar), "wechat", 100_000, "2026-08-15T21:00");
        String rent = rentPaid(5_000_000, "2026-08-20T15:00");
        String parking = parking(2_000, "2026-08-15T18:00");
        String app = submit(drafter, "wx2", null);
        String text = jdbc.queryForObject("SELECT r.reason FROM supervisor_review_decisions r JOIN settlement_config_retro_applications a"
                + " ON a.review_id = r.review_id WHERE a.id = ?", String.class, app);
        JsonNode submitted = detail(app);
        String registered = body(register(app, 11).andReturn());
        approve(app);

        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(jdbc.queryForObject("SELECT status FROM settlement_config_retro_applications WHERE id = ?", String.class, app))
                    .as("批准即执行").isEqualTo("executed");
            soft.assertThat(jdbc.queryForList("SELECT target_type || ':' || target_id || ':' || delta_cent || ':' || base_cent FROM ticket_retro_deltas"
                    + " WHERE application_id = ?", String.class, app)).containsExactlyInAnyOrder("receipt:" + bill + ":-220:100000",
                    "receipt:" + rent + ":-11000:5000000", "receipt:" + parking + ":-4:2000");
            soft.assertThat(text).contains("补 0.00 元、退 0.00 元", "共 0 家", "各收款方自己少记手续费 112.24 元");
            soft.assertThat(registered).as("不用登记对方结清").contains("RETRO_COUNTERPARTY_SETTLEMENT_NOT_NEEDED");
            soft.assertThat(submitted.hasNonNull("counterparty")).as("详情没有对方结清一节").isFalse();
        });
        JsonNode executed = detail(app);
        List<String> parties = new ArrayList<>();
        executed.path("parties").forEach(p -> parties.add(party(p)));
        assertThat(parties).as("各家汇总").containsExactlyInAnyOrder("self:" + bar + ":receipt_fee:220:0", "self:" + city + ":receipt_fee:11004:0");
        assertThat(executed.at("/executed_summary/pay_cent").asLong()).as("自己少记的不算要付出去的钱").isZero();
        assertThat(executed.path("status_label").asText()).contains("门票以外收款的手续费差额计入各收款方自己的费用，不产生收付");
        assertThat(item(executed, rent).path("destination").asText()).contains("月手续费成本");
    }

    /**
     * 1113-R2 同一申请里还有微信门票 100 元（0.60→0.38）：没登记停在已批准；登记对方退回 0.11 元后执行，门票按登记数只写 0.11，三笔自收按全额写；再登记 0.11 元补分，
     * 门票补齐到 0.22，自收不再多写，票款那块「先挂着的」合计正好是门票自己的 0.11、0.22（E1-Q1；RF-Q3）。
     */
    @Test
    void ticketWaitsForCounterpartyWhileReceiptsTakeTheFullAmount() throws Exception {
        String bar = bar("1");
        String opened = bill(bar);
        String bill = settle(opened, "wechat", 100_000, "2026-08-15T21:00");
        String rent = rentPaid(5_000_000, "2026-08-20T15:00");
        String parking = parking(2_000, "2026-08-15T18:00");
        String order = f.order(at("2026-08-16T14:00").toInstant(), 10_000L, 60L, rateId("wx1"));
        f.ticket(order, 1, 1, RouteFeeRetroFixture.parts(bar, 10_000L));
        f.issue(order);
        String app = submit(drafter, "wx2", null);
        approve(app);
        assertThat(jdbc.queryForObject("SELECT status FROM settlement_config_retro_applications WHERE id = ?", String.class, app)).isEqualTo("approved");
        assertThat(detail(app).at("/counterparty/directions/0/system_cent").asLong()).as("系统应结只算门票").isEqualTo(22);

        data(register(app, 11));
        assertThat(receiptDeltas(app)).as("自收按全额写").containsExactlyInAnyOrder(bill + ":-220", rent + ":-11000", parking + ":-4");
        assertThat(ticketDelta(app)).as("门票按登记数分").isEqualTo(-11);
        assertThat(pending(app)).as("先挂着的只有门票那份").isEqualTo(11);

        happened(app, "2026-11-10T15:00");
        refund(opened, 50_000, "2026-11-20T20:00", "2026-11-20T21:00");
        data(register(app, 11));
        assertThat(receiptDeltas(app)).as("补分轮自收不再写").hasSize(3);
        assertThat(item(detail(app), bill).path("original_label").asText()).as("原费率仍写补分前那版").isEqualTo("0.60%（第 1 版）");
        assertThat(ticketDelta(app)).isEqualTo(-22);
        assertThat(pending(app)).isEqualTo(22);
        assertThat(jdbc.queryForList("SELECT party_id || ':' || pay_cent FROM settlement_config_retro_parties WHERE application_id = ? AND phase = 'executed'"
                + " AND money_kind = 'receipt_fee'", String.class, app)).containsExactlyInAnyOrder(bar + ":220", city + ":11004");
        assertThat(jdbc.queryForObject("SELECT impact_cent FROM settlement_config_retro_events WHERE application_id = ? AND event = 'topped_up'", Long.class, app))
                .as("时间线写本轮实际补的门票 0.11 元，账单中途退 500 元不算进来").isEqualTo(11);
    }

    /**
     * 1113-R2、J-1113-4：娱乐平台公司自己收的门票以外应收（存酒垫付追收 1000 元）与票款一样等登记、按登记数分，差的补来再补（E1-Q1、E1-Q3）。
     */
    @Test
    void platformCompanyReceiptsFollowTheRegisteredAmount() throws Exception {
        String bar = bar("1");
        String own = paid(ledger(bar, "saved_bottle_remedy_recovery", 100_000), "wechat", 100_000, "2026-08-15T15:00");
        String app = submit(drafter, "wx2", null);
        approve(app);
        assertThat(jdbc.queryForObject("SELECT status FROM settlement_config_retro_applications WHERE id = ?", String.class, app)).isEqualTo("approved");
        data(register(app, 100));
        assertThat(receiptDeltas(app)).containsExactly(own + ":-100");
        data(register(app, 120));
        assertThat(receiptDeltas(app)).as("补齐到系统数 2.20 元").containsExactlyInAnyOrder(own + ":-100", own + ":-120");
        assertThat(jdbc.queryForList("SELECT bucket || ':' || party_id || ':' || pay_cent FROM settlement_config_retro_parties WHERE application_id = ?"
                + " AND phase = 'executed'", String.class, app)).containsExactly("self:" + platform + ":220");
    }

    /**
     * 1113-R3（BSM:1693、1761；规矩 5；追-61）：8 月已归集微信 6.00 元；11 月执行后，没归集前正式分红单被拦，归集多一行 −2.20 元、备注写所属 8 月与申请编号，8 月不动、
     * 重跑 0 行，净利润多 2.20 元。改前 11 月 0 行、手续费永远 6.00 元。
     */
    @Test
    void barBooksTheRetroDifferenceInTheExecutionMonth() throws Exception {
        String bar = bar("1");
        settle(bill(bar), "wechat", 100_000, "2026-08-15T21:00");
        settle(bill(bar), "cash", 100_000, "2026-11-08T21:00");
        monthReady(bar, NOV);
        sync(AUG);
        sync(NOV);
        assertThat(fees(bar, AUG)).containsExactly("wx1:600");

        String app = submit(drafter, "wx2", null);
        approve(app);
        happened(app, "2026-11-10T15:00");
        JsonNode blocked = compute(bar, "official", NOV);
        sync(AUG);
        sync(NOV);
        sync(NOV);

        assertThat(fees(bar, NOV)).as("执行当月单列一行").containsExactly(app + ":-220");
        assertThat(fees(bar, AUG)).as("原月一分不改").containsExactly("wx1:600");
        assertThat(blocked.path("computed")).as("差额没挂上不出正式单：" + blocked).isEmpty();
        assertThat(blocked.path("skipped").get(0).path("reason").asText()).contains(NOV, "收款通路费");
        assertThat(netProfit(compute(bar, "official", NOV))).as("现金 1000 元，净利润多 2.20 元").isEqualTo(100_220);
        assertThat(jdbc.queryForObject("SELECT note FROM merchant_expense_entries WHERE merchant_id = ? AND amount_cent = -220", String.class, bar))
                .isEqualTo("手续费费率追溯调整：微信 0.60% 改 0.38%，所属 2026 年 8 月，本次补记 -2.20 元（追溯申请 " + app + "）");
        assertThat(item(detail(app), jdbc.queryForObject("SELECT target_id FROM ticket_retro_deltas WHERE application_id = ?", String.class, app))
                .path("destination").asText()).isEqualTo("计入 2026 年 11 月费用台账");
    }

    /**
     * 1113-R3、R2 去向：执行当月已关账的并到后面第一个没关账的月，页面归集前写等自动挂接、归集后写实际月份；同一家店当月执行两份申请的各记一行、不串。
     */
    @Test
    void closedMonthRollsForwardAndEachApplicationHasItsOwnLine() throws Exception {
        String bar = bar("1");
        String receipt = settle(bill(bar), "wechat", 100_000, "2026-08-15T21:00");
        sync(AUG);
        String first = submit(drafter, "wx2", null);
        approve(first);
        happened(first, "2026-11-10T15:00");
        replaceRate("wx2", "wx3", 30, 3, "2026-11-12");
        String second = submit(drafter, "wx3", null);
        approve(second);
        happened(second, "2026-11-20T15:00");
        close(bar, NOV);

        sync(NOV);
        assertThat(fees(bar, NOV)).as("已关账的月份一行不加").isEmpty();
        assertThat(items(detail(first))).containsExactly(receipt + ":600→380");
        assertThat(item(detail(first), receipt).path("destination").asText()).contains("等费用台账自动挂接", "已关账的计入后面第一个没关账的月份");
        sync(DEC);
        assertThat(fees(bar, DEC)).as("两份申请各记一行").containsExactlyInAnyOrder(first + ":-220", second + ":-80");
        assertThat(item(detail(first), receipt).path("destination").asText()).isEqualTo("计入 2026 年 12 月费用台账");
    }

    /**
     * 1113-R4（BSM:749；规矩 5；追-61）：租金 50000 元、停车 20 元由城市项目公司收，执行后 8 月渠道费仍 300.12 元、11 月多一项「渠道费追溯调整」−110.04 元、说明
     * 「所属 2026 年 8 月」，11 月利润多 110.04 元；同月另有票款追溯行的金额相加、两处原月都写。1202-R2（PGM:498）：场地租金 10 月换了公司，8 月那笔的手续费与差额仍在原公司。
     */
    @Test
    void companyBooksTheRetroDifferenceInTheExecutionMonth() throws Exception {
        confirmed(AUG);
        String november = confirmed(NOV);
        rentPaid(5_000_000, "2026-08-20T15:00");
        parking(2_000, "2026-08-15T18:00");
        long before = profit(city, NOV).path("profit_cent").asLong();
        String app = submit(drafter, "wx2", null);
        approve(app);
        happened(app, "2026-11-10T15:00");

        JsonNode after = profit(city, NOV);
        assertThat(cost(after, "channel_fee_retro")).as("执行当月单列").isEqualTo(-11_004);
        assertThat(costNote(after, "channel_fee_retro")).isEqualTo("所属 2026 年 8 月");
        assertThat(after.path("profit_cent").asLong() - before).as("利润多 110.04 元").isEqualTo(11_004);
        assertThat(cost(profit(city, AUG), "channel_fee")).as("原月不动").isEqualTo(30_012);

        jdbc.update("INSERT INTO settlement_bill_retro_lines (id, bill_id, application_id, line_type, kind, entity_id, amount_cent, status)"
                + " VALUES (?, ?, ?, 'adjust', 'cost_channel', ?, -500, 'memo')", "rfr_rl_" + s, november, app, city);
        jdbc.update("INSERT INTO settlement_bill_retro_line_months (line_id, original_month, amount_cent) VALUES (?, DATE '2026-08-01', -200),"
                + " (?, DATE '2026-09-01', -300)", "rfr_rl_" + s, "rfr_rl_" + s);
        JsonNode both = profit(city, NOV);
        assertThat(cost(both, "channel_fee_retro")).as("与票款追溯行相加").isEqualTo(-11_504);
        assertThat(costNote(both, "channel_fee_retro")).isEqualTo("所属 2026 年 8 月、2026 年 9 月");
        jdbc.update("DELETE FROM settlement_bill_retro_lines WHERE id = ?", "rfr_rl_" + s);

        jdbc.update("UPDATE ar_ap_items SET created_at = ? WHERE project_id = ? AND source_type = 'contract_rent'", at("2026-08-05T15:00"), project);
        jdbc.update("UPDATE revenue_stream_attribution SET status = 'inactive', updated_at = ? WHERE project_id = ? AND revenue_stream = 'venue_rent'",
                at("2026-10-01T12:00"), project);
        String other = company("3", "management_company", "venue_rent");
        jdbc.update("UPDATE revenue_stream_attribution SET activated_at = ? WHERE management_entity_id = ?", at("2026-10-01T12:00"), other);
        assertThat(cost(profit(city, NOV), "channel_fee_retro")).as("差额仍在原公司").isEqualTo(-11_004);
        assertThat(cost(profit(city, AUG), "channel_fee")).as("原手续费仍在原公司").isEqualTo(30_012);
        assertThat(cost(profit(other, NOV), "channel_fee_retro")).isZero();
    }

    /**
     * 1113-R4、1110-R2：酒吧公司作销售主体、经销线上到账 5000 元，聚合支付 0.60% 追成 0.38%：公司利润与分红净利润两边都多 11.00 元，分红明细写明所属原月（追-61）。
     * 执行后退 1000 元：原费率冲 6.00、差额冲回 2.20，剩 15.20＝4000×0.38%，两边仍相等。
     */
    @Test
    void dealerReceiptDifferenceReachesProfitAndDividend() throws Exception {
        rate("agg1", project, "aggregate_pay", 60, 1, "2026-01-01");
        replaceRate("agg1", "agg2", 38, 2, "2026-11-05");
        String bar = bar("1", "quarterly");
        String receipt = dealerPaid(owner(bar), 500_000, "2026-08-12T15:00");
        monthReady(bar, NOV);
        long dividend = netProfit(compute(bar, "preview", NOV));
        long company = profit(owner(bar), NOV).path("profit_cent").asLong();
        String app = submit(drafter, "agg2", null);
        approve(app);
        happened(app, "2026-11-10T15:00");

        assertThat(cost(profit(owner(bar), NOV), "channel_fee_retro")).isEqualTo(-1_100);
        assertThat(profit(owner(bar), NOV).path("profit_cent").asLong() - company).as("公司利润多 11.00 元").isEqualTo(1_100);
        JsonNode preview = compute(bar, "preview", NOV);
        assertThat(netProfit(preview) - dividend).as("分红净利润同样多 11.00 元").isEqualTo(1_100);
        assertThat(jdbc.queryForObject("SELECT detail FROM dividend_statement_lines WHERE statement_id = ? AND line_type = 'expense_other'", String.class,
                preview.path("computed").get(0).path("id").asText())).contains("月份 2026-11", "，含费率追溯调整 -11.00 元，所属 2026 年 8 月");

        refundDealerPayment(receipt, 100_000, "2026-11-20T15:00");
        assertThat(profit(owner(bar), NOV).path("profit_cent").asLong() - company).as("−1000.00＋11.00＋6.00−2.20").isEqualTo(-98_520);
        assertThat(netProfit(compute(bar, "preview", NOV)) - dividend).as("分红同数").isEqualTo(-98_520);
    }

    /**
     * 1113-R5（BSM:749「退款时，退掉部分的通路费一并冲回」；追-55、已-9）：账单 1000 元追成 0.38% 后退 500 元，原费率冲 −3.00、差额冲回 ＋1.10，11 月合计 −4.10、全程
     * 1.90＝500×0.38%，申请页写已冲回 1.10 元；再退 500 元全程 0。执行前已退 400 元的执行 −1.32，再退 300 元冲回 ＋0.66、剩 1.14。
     */
    @Test
    void refundAfterExecutionReversesTheDifferenceInProportion() throws Exception {
        String bar = bar("1");
        String bill = bill(bar);
        String receipt = settle(bill, "wechat", 100_000, "2026-08-15T21:00");
        String partly = bar("2");
        String partlyBill = bill(partly);
        settle(partlyBill, "wechat", 100_000, "2026-08-15T21:00");
        refund(partlyBill, 40_000, "2026-08-16T20:00", "2026-08-17T15:00");
        sync(AUG);
        String app = submit(drafter, "wx2", null);
        approve(app);
        happened(app, "2026-11-10T15:00");
        sync(NOV);
        assertThat(total(partly)).as("执行 −1.32 后净 600 元按 0.38%").isEqualTo(228);

        refund(bill, 50_000, "2026-11-20T20:00", "2026-11-20T21:00");
        refund(partlyBill, 30_000, "2026-11-20T20:00", "2026-11-20T21:00");
        sync(NOV);
        assertThat(sum(bar, NOV)).as("−2.20−3.00＋1.10").isEqualTo(-410);
        assertThat(total(bar)).as("剩 500 元按 0.38%").isEqualTo(190);
        assertThat(fees(bar, NOV)).as("原费率冲回与差额冲回分两行").containsExactlyInAnyOrder(app + ":-220", app + ":110", "wx1:-300");
        assertThat(total(partly)).as("剩 300 元按 0.38%").isEqualTo(114);
        assertThat(item(detail(app), receipt).path("reversed_cent").asLong()).as("申请页写已冲回 1.10 元").isEqualTo(110);

        refund(bill, 50_000, "2026-11-21T20:00", "2026-11-21T21:00");
        sync(NOV);
        assertThat(total(bar)).as("全退后手续费归零").isZero();
    }

    /** 1113-R5 先登记的退款后付清：执行前登记退 300 元没付、又登记退 400 元付清，执行后才付那 300 元，剩 300 元仍按 0.38% 是 1.14 元，不多冲不少冲。 */
    @Test
    void refundRegisteredBeforeButPaidAfterExecutionEndsAtTheRetroRate() throws Exception {
        String bar = bar("1");
        String bill = bill(bar);
        settle(bill, "wechat", 100_000, "2026-08-15T21:00");
        String waiting = refundRegistered(bill, 30_000, "2026-08-16T20:00");
        refund(bill, 40_000, "2026-08-16T21:00", "2026-08-17T15:00");
        sync(AUG);
        String app = submit(drafter, "wx2", null);
        approve(app);
        happened(app, "2026-11-10T15:00");
        paid(waiting, "bank_transfer", 30_000, "2026-11-20T15:00");
        sync(NOV);
        assertThat(total(bar)).isEqualTo(114);
    }

    /** 1113-R5 公司侧同一算式：租金 50000 元执行后原路退 10000 元，原费冲 −60.00、差额冲回 ＋22.00，剩 152.00＝40000×0.38%。 */
    @Test
    void companyRefundAfterExecutionReversesTheDifferenceInProportion() throws Exception {
        confirmed(AUG);
        confirmed(NOV);
        String rent = rentPaid(5_000_000, "2026-08-20T15:00");
        String app = submit(drafter, "wx2", null);
        approve(app);
        happened(app, "2026-11-10T15:00");
        refundPayment(rent, 1_000_000, "2026-11-20T15:00");

        JsonNode november = profit(city, NOV);
        assertThat(cost(november, "channel_fee")).as("原费率冲回").isEqualTo(-6_000);
        assertThat(cost(november, "channel_fee_retro")).as("−110.00＋22.00").isEqualTo(-8_800);
        assertThat(cost(profit(city, AUG), "channel_fee") - 6_000 - 8_800).as("剩 40000 元按 0.38%").isEqualTo(15_200);
        assertThat(item(detail(app), rent).path("reversed_cent").asLong()).isEqualTo(2_200);
    }

    /** 1113-R5 执行后账单反结改收现金：再归集时原手续费与差额各补一行冲回，这笔手续费归零。 */
    @Test
    void reopenedBillDropsItsFeeAndItsDifference() throws Exception {
        String bar = bar("1");
        String bill = bill(bar);
        settle(bill, "wechat", 100_000, "2026-08-15T21:00");
        sync(AUG);
        String app = submit(drafter, "wx2", null);
        approve(app);
        happened(app, "2026-11-10T15:00");
        sync(NOV);
        assertThat(fees(bar, NOV)).containsExactly(app + ":-220");

        ReflectionTestUtils.invokeMethod(AopTestUtils.<BarBillingService>getUltimateTargetObject(billing), "reverseUnrefundedCollections", bill, 0L);
        jdbc.update("UPDATE bar_bills SET paid_amount_cent = 0, payable_amount_cent = 0, subtotal_amount_cent = 0 WHERE id = ?", bill);
        settle(bill, "cash", 100_000, "2026-11-11T21:00");
        sync(AUG);
        sync(NOV);
        assertThat(fees(bar, NOV)).as("差额自动冲回").containsExactlyInAnyOrder(app + ":-220", app + ":220");
        assertThat(total(bar)).isZero();
    }

    // ---------- 追溯申请 ----------

    /** 提交追 2026-08-01 起到该版生效前一天；chosen 不为空时勾选该综合体（全平台版用）。返回申请编号。 */
    private String submit(RequestPostProcessor who, String tag, String chosen) throws Exception {
        return data(postJson(who, BASE, """
                {"idempotency_key": "%s", "config_type": "channel_fee", "config_id": "%s", "retro_from": "2026-08-01", "project_ids": %s,
                 "reason_category": "entry_error", "reason": "费率录错", "evidence_attachment_ids": ["%s"]}"""
                .formatted(key(), rateId(tag), chosen == null ? "null" : "[\"" + chosen + "\"]", evidence))).path("id").asText();
    }

    private void approve(String app) throws Exception {
        String review = jdbc.queryForObject("SELECT review_id FROM settlement_config_retro_applications WHERE id = ?", String.class, app);
        data(postJson(master, "/api/v1/platform/supervisor-review/" + review + "/approve", """
                {"decision": "approved", "comment": "已核对", "idempotency_key": "%s"}""".formatted(key())));
    }

    private ResultActions register(String app, long refunded) throws Exception {
        return postJson(finance, BASE + "/" + app + "/counterparty-settlements", """
                {"idempotency_key": "%s", "already_at_rate": false, "refunded_cent": %d, "paid_cent": 0, "settled_on": "2026-11-09",
                 "evidence_attachment_ids": ["%s"]}""".formatted(key(), refunded, evidence));
    }

    /** 把这份申请的执行时刻挪到固定的那一刻。 */
    private void happened(String app, String at) {
        jdbc.update("UPDATE ticket_retro_deltas SET executed_at = ? WHERE application_id = ?", at(at), app);
        jdbc.update("UPDATE settlement_config_retro_applications SET executed_at = ? WHERE id = ? AND status = 'executed'", at(at), app);
    }

    private JsonNode detail(String app) throws Exception {
        return data(mockMvc.perform(get(BASE + "/" + app).with(master)));
    }

    /** 逐笔明细「单据编号:原费→新费」（分）。 */
    private static List<String> items(JsonNode detail) {
        List<String> out = new ArrayList<>();
        detail.path("items").forEach(i -> out.add(i.path("document_id").asText() + ":" + i.path("original_fee_cent").asLong() + "→"
                + i.path("retro_fee_cent").asLong()));
        return out;
    }

    private static JsonNode item(JsonNode detail, String document) {
        for (JsonNode item : detail.path("items")) {
            if (document.equals(item.path("document_id").asText())) {
                return item;
            }
        }
        return com.fasterxml.jackson.databind.node.MissingNode.getInstance();
    }

    private static String party(JsonNode p) {
        return p.path("bucket").asText() + ":" + p.path("party_id").asText() + ":" + p.path("money_kind").asText() + ":" + p.path("pay_cent").asLong() + ":"
                + p.path("collect_cent").asLong();
    }

    private List<String> receiptDeltas(String app) {
        return jdbc.queryForList("SELECT target_id || ':' || delta_cent FROM ticket_retro_deltas WHERE application_id = ? AND target_type = 'receipt'",
                String.class, app);
    }

    private long ticketDelta(String app) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(delta_cent), 0) FROM ticket_retro_deltas WHERE application_id = ? AND target_type = 'payment'",
                Long.class, app);
    }

    private long pending(String app) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(pay_cent - collect_cent), 0) FROM settlement_config_retro_parties WHERE application_id = ?"
                + " AND phase = 'executed' AND bucket = 'pending'", Long.class, app);
    }

    // ---------- 费率与收款 ----------

    private String rateId(String tag) {
        return "rfr_" + tag + "_" + s;
    }

    /** 一版通路费率：转正时刻＝生效日零点（触发器取 updated_at）；scope 为空＝全平台。 */
    private void rate(String tag, String scope, String channel, int bps, int version, String from) {
        jdbc.update("INSERT INTO channel_fee_configs (id, project_id, fee_layer, channel, fee_bps, status, is_draft, updated_at, effective_from, version_no)"
                + " VALUES (?, ?, 'route', ?, ?, 'active', FALSE, ?, ?::date, ?)", rateId(tag), scope, channel, bps, at(from + "T00:00"), from, version);
    }

    private void replaceRate(String old, String tag, int bps, int version, String from) {
        jdbc.update("UPDATE channel_fee_configs SET status = 'inactive', updated_at = ? WHERE id = ?", at(from + "T00:00"), rateId(old));
        Map<String, Object> was = jdbc.queryForMap("SELECT project_id, channel FROM channel_fee_configs WHERE id = ?", rateId(old));
        rate(tag, (String) was.get("project_id"), (String) was.get("channel"), bps, version, from);
    }

    private String bar(String tag) {
        return bar(tag, "monthly");
    }

    /** 月度方案不出月度预览，看预览的用例配季度方案。 */
    private String bar(String tag, String periodType) {
        String bar = "rfr_bar_" + tag + "_" + s;
        String entity = "rfr_be_" + tag + "_" + s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", entity, "通路费追溯酒吧公司" + s + tag);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, business_entity_id, created_at, updated_at)"
                + " VALUES (?, '通路费追溯酒吧', 'bar', 'active', ?, ?, now(), now())", bar, project, entity);
        jdbc.update("INSERT INTO bar_tables (id, bar_id, merchant_id, table_code, table_name, table_type, capacity, allowed_pass_free_guest_count,"
                + " min_consumption_cent, currency, status, created_at, updated_at, space_id)"
                + " VALUES (?, ?, ?, ?, '散台', 'loose_table', 6, 2, 0, 'CNY', 'active', now(), now(), ?)", "rfr_t_" + bar, bar, bar, "T-" + bar, "rfr_space_" + s);
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, platform_share_bps, period_type, revenue_domains,"
                + " include_inventory_cost, status, payout_pay_slot, effective_from, reason, period_min_months, period_max_months, principal_type,"
                + " arrears_offset_enabled, platform_share_min_bps, platform_share_max_bps) VALUES (?, ?, 'usr_rfr_principal', 6000, ?,"
                + " 'bar', TRUE, 'active', 1, DATE '2000-01-01', '工商登记持股比例', 1, 12, 'individual', FALSE, 5000, 9000)", "divp_" + bar, bar, periodType);
        EntityTaxFixture.taxDeclaredForAllMonths(jdbc, bar);
        return bar;
    }

    private String owner(String bar) {
        return jdbc.queryForObject("SELECT business_entity_id FROM merchants WHERE id = ?", String.class, bar);
    }

    private String bill(String bar) {
        String n = ++seq + "_" + s;
        jdbc.update("INSERT INTO bar_orders(id,bar_id,merchant_id,table_id,order_source,status,total_amount_cent,currency,created_at,updated_at)"
                + " VALUES(?,?,?,?,'staff','submitted',0,'CNY',now(),now())", "rfr_o_" + n, bar, bar, "rfr_t_" + bar);
        jdbc.update("INSERT INTO bar_bills(id,bill_no,order_id,bar_id,merchant_id,table_id,subtotal_amount_cent,discount_amount_cent,deposit_deduct_amount_cent,"
                + "payable_amount_cent,paid_amount_cent,currency,payment_status,settlement_status,tip_amount_cent,created_at,updated_at)"
                + " VALUES(?,?,?,?,?,?,0,0,0,0,0,'CNY','paid','settled',0,now(),now())", "rfr_b_" + n, "B" + n, "rfr_o_" + n, bar, bar, "rfr_t_" + bar);
        return "rfr_b_" + n;
    }

    /** 一笔结账收款，返回收款编号：现金与储值由收银登记；第三方的是客人扫码点单付款，流水由系统落为聚合支付、没有收银员，真实通路在点单付款意向上。 */
    private String settle(String bill, String channel, long cent, String at) {
        String id = "settle_rfr_" + ++seq + "_" + s;
        boolean scan = !List.of("cash", "stored_value").contains(channel);
        if (scan) {
            String bar = jdbc.queryForObject("SELECT merchant_id FROM bar_bills WHERE id = ?", String.class, bill);
            String n = bill.substring("rfr_b_".length());
            jdbc.update("INSERT INTO bar_table_sessions(id,bar_id,merchant_id,business_date,table_id,status,opened_at,created_at,updated_at)"
                    + " VALUES(?,?,?,DATE '2026-08-15',?,'closed',now(),now(),now())", "rfr_ss_" + n, bar, bar, "rfr_t_" + bar);
            jdbc.update("INSERT INTO finance_payment_intents(id,business_order_type,business_order_id,amount_cent,currency,channel,status,created_at,updated_at)"
                    + " VALUES(?,'bar_scan_order',?,?,'CNY',?,'paid',now(),now())", "rfr_pi_" + n, "rfr_sp_" + n, cent, channel);
            jdbc.update("INSERT INTO bar_scan_order_payments(id,bar_id,merchant_id,table_id,session_id,items,amount_cent,payment_intent_id,status,"
                    + "bar_order_id,created_terminal,created_at,updated_at,paid_at) VALUES(?,?,?,?,?,'[]'::jsonb,?,?,'paid',?,'miniapp',now(),now(),?)",
                    "rfr_sp_" + n, bar, bar, "rfr_t_" + bar, "rfr_ss_" + n, cent, "rfr_pi_" + n, "rfr_o_" + n, at(at));
        }
        jdbc.update("INSERT INTO bar_bill_settlements(id,bill_id,settle_channel,cashier_staff_id,settlement_amount_cent,merchant_id,settled_at)"
                + " SELECT ?, id, ?, ?, ?, merchant_id, ? FROM bar_bills WHERE id = ?", id, scan ? "aggregate_pay" : channel,
                scan ? null : "usr_rfr_cashier", cent, at(at), bill);
        jdbc.update("UPDATE bar_bills SET subtotal_amount_cent = subtotal_amount_cent + ?, payable_amount_cent = payable_amount_cent + ?,"
                + " paid_amount_cent = paid_amount_cent + ? WHERE id = ?", cent, cent, cent, bill);
        return id;
    }

    /** 登记账单退款并由财务付清。 */
    private void refund(String bill, long cent, String registeredAt, String paidAt) {
        paid(refundRegistered(bill, cent, registeredAt), "bank_transfer", cent, paidAt);
    }

    /** 登记账单退款、财务还没付，返回应付编号。 */
    private String refundRegistered(String bill, long cent, String registeredAt) {
        String id = ++seq + "_" + s;
        String bar = jdbc.queryForObject("SELECT merchant_id FROM bar_bills WHERE id = ?", String.class, bill);
        arItem("rfr_ap_" + id, "payable", bar, "refund", id, cent);
        jdbc.update("INSERT INTO bar_bill_adjustments(id,bill_id,adjustment_type,amount_cent,before_payable_amount_cent,after_payable_amount_cent,reason,"
                + "requested_by_user_id,approval_required,status,idempotency_key,ar_ap_item_id,created_at,refunded_at)"
                + " VALUES(?,?,'refund',?,0,0,'客人退品','usr_rfr_w',TRUE,'applied',?,?,?,?)", id, bill, cent, "rfr-refund-" + id, "rfr_ap_" + id,
                at(registeredAt), at(registeredAt));
        return "rfr_ap_" + id;
    }

    private String serviceOrder(String bar, long cent, String paidAt) {
        String id = "rfr_so_" + ++seq + "_" + s;
        jdbc.update("INSERT INTO service_orders (id, catalog_item_id, item_name, price_cent, bar_id, performer_user_id, status, paid_at, updated_at)"
                + " VALUES (?, 'rfr_cat', '点舞', ?, ?, 'usr_rfr_dancer', 'paid', ?, ?)", id, cent, bar, at(paidAt), at(paidAt));
        return id;
    }

    /** 租户用微信交一期场地租金，返回收款编号。 */
    private String rentPaid(long cent, String at) {
        String tenant = "rfr_shop_" + ++seq + "_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, '通路费追溯租户', 'retail', 'active', ?, now(), now())", tenant, project);
        return paid(ledger(tenant, "contract_rent", cent), "wechat", cent, at);
    }

    private String ledger(String merchant, String sourceType, long cent) {
        String id = "rfr_ar_" + ++seq + "_" + s;
        arItem(id, "receivable", merchant, sourceType, "rfr_src_" + seq + "_" + s, cent);
        return id;
    }

    private void arItem(String id, String direction, String merchant, String sourceType, String sourceId, long cent) {
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, merchant_id, project_id, source_type, source_id, amount_cent,"
                + " paid_amount_cent, unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, 0, ?, 'CNY', DATE '2026-08-31', '2026-08', 'open', now(), now())", id, "NO-" + id, direction, merchant,
                merchant, project, sourceType, sourceId, cent, cent);
    }

    private String paid(String item, String method, long cent, String at) {
        String id = "rfr_pay_" + ++seq + "_" + s;
        jdbc.update("INSERT INTO ar_ap_payments (id, ar_ap_item_id, amount_cent, payment_method, payment_time, created_at) VALUES (?, ?, ?, ?, ?, now())",
                id, item, cent, method, at(at));
        jdbc.update("UPDATE ar_ap_items SET paid_amount_cent = paid_amount_cent + ?, unpaid_amount_cent = unpaid_amount_cent - ?, status = 'paid' WHERE id = ?",
                cent, cent, item);
        return id;
    }

    private void refundPayment(String payment, long cent, String succeededAt) {
        jdbc.update("INSERT INTO finance_refunds (id, target_id, refund_amount_cent, refund_channel, refund_direction, reason, status, project_id,"
                + " source_type, requested_by, created_at, updated_at, succeeded_at) VALUES (?, ?, ?, 'wechat', 'original', '多收退回', 'success', ?,"
                + " 'ar_ap_payment', 'usr_rfr_w', now(), now(), ?)", "rfr_rf_" + ++seq + "_" + s, payment, cent, project, at(succeededAt));
    }

    /** 经销线上到账原路退成一部分。 */
    private void refundDealerPayment(String payment, long cent, String succeededAt) {
        String id = "rfr_dor_" + ++seq + "_" + s;
        jdbc.update("INSERT INTO finance_refunds (id, target_id, refund_amount_cent, refund_channel, refund_direction, reason, status, project_id,"
                + " source_type, requested_by, created_at, updated_at, succeeded_at) VALUES (?, ?, ?, 'aggregate_pay', 'original', '原路退回', 'success', ?,"
                + " 'dealer_order_refund', 'usr_rfr_w', now(), now(), ?)", "rf_" + id, id, cent, project, at(succeededAt));
        jdbc.update("INSERT INTO dealer_order_refunds(id, order_id, payment_id, amount_cent, status, finance_refund_id)"
                + " SELECT ?, order_id, id, ?, 'refunded', ? FROM dealer_order_payments WHERE id = ?", id, cent, "rf_" + id, payment);
    }

    /** 客人微信付的一次停车费，城市项目公司收。 */
    private String parking(long cent, String at) {
        String id = "rfr_pp_" + ++seq + "_" + s;
        jdbc.update("INSERT INTO customers (id, phone, masked_phone, status, created_at, updated_at) VALUES (?, ?, '***', 'active', now(), now())",
                "cus_" + id, "enc:v1:" + id);
        jdbc.update("INSERT INTO parking_sessions (id, project_id, vendor_session_ref, plate_no, entered_at) VALUES (?, ?, ?, '粤A00001', ?)", "ps_" + id,
                project, id, at(at));
        jdbc.update("INSERT INTO finance_payment_intents (id, business_order_type, business_order_id, amount_cent, currency, channel, status, created_at,"
                + " updated_at) VALUES (?, 'parking_fee', ?, ?, 'CNY', 'wechat', 'paid', now(), now())", "pi_" + id, id, cent);
        jdbc.update("INSERT INTO parking_payments (id, project_id, session_id, customer_id, amount_cent, payment_intent_id, status, paid_at, grace_until,"
                + " receiver_entity_id, idempotency_key) VALUES (?, ?, ?, ?, ?, ?, 'paid', ?, ?, ?, ?)", id, project, "ps_" + id, "cus_" + id, cent, "pi_" + id,
                at(at), Timestamp.from(at(at).toInstant().plusSeconds(900)), city, id);
        return id;
    }

    /** 微信充值一笔（充值批次带充值时固化的费率）。 */
    private void topup(long cent, String at) {
        String customer = "rfr_cus_" + s;
        customers.saveCustomer(new CustomerRecord(customer, "100" + s, "100****", "active", null, null, at(at).toInstant(), at(at).toInstant()));
        String account = "rfr_acc_" + s;
        customers.saveStoredValueAccount(new CustomerStoredValueAccountRecord(account, customer, project, null, cent, "active", at(at).toInstant(),
                at(at).toInstant(), null, cent, 0));
        String topup = "rfr_tp_" + s;
        jdbc.update("INSERT INTO customer_stored_value_transactions (id, account_id, customer_id, txn_type, amount_cent, balance_after_cent, reason,"
                + " idempotency_key, created_at, principal_cent, bonus_cent) VALUES (?, ?, ?, 'topup', ?, ?, '通用卡充值', ?, ?, ?, 0)", topup, account,
                customer, cent, cent, topup, at(at), cent);
        jdbc.update("INSERT INTO stored_value_topup_batches (id, account_id, customer_id, project_id, payment_channel, fee_bps, fee_config_id,"
                + " fee_config_version, principal_cent, remaining_principal_cent, paid_at) VALUES (?, ?, ?, ?, 'wechat', 60, ?, 1, ?, ?, ?)", topup, account,
                customer, project, rateId("wx1"), cent, cent, at(at));
    }

    /** seller 作销售主体的一张经销订单线上到账并核实，返回收款编号。 */
    private String dealerPaid(String seller, long cent, String at) {
        String n = ++seq + "_" + s;
        jdbc.update("INSERT INTO dealers(id, project_id, dealer_name, status) VALUES (?, ?, '经销商', 'approved')", "rfr_dl_" + n, project);
        jdbc.update("INSERT INTO warehouses(id, project_id, warehouse_type, name, status) VALUES (?, ?, 'main', '中心仓', 'active')", "rfr_wh_" + n, project);
        jdbc.update("INSERT INTO dealer_contracts(id, dealer_id, contract_no, sales_entity_id, central_warehouse_id, valid_from, valid_to)"
                + " VALUES (?, ?, ?, ?, ?, DATE '2026-01-01', DATE '2027-12-31')", "rfr_dc_" + n, "rfr_dl_" + n, "DC" + n, seller, "rfr_wh_" + n);
        jdbc.update("INSERT INTO dealer_orders(id, order_no, dealer_id, dealer_contract_id, sales_entity_id, central_warehouse_id, status, total_amount_cent)"
                + " VALUES (?, ?, ?, ?, ?, ?, 'pending_shipment', ?)", "rfr_do_" + n, "DO" + n, "rfr_dl_" + n, "rfr_dc_" + n, seller, "rfr_wh_" + n, cent);
        jdbc.update("INSERT INTO dealer_order_payments(id, order_id, method, amount_cent, received_at, status) VALUES (?, ?, 'platform_online', ?, ?, 'verified')",
                "rfr_dop_" + n, "rfr_do_" + n, cent, at(at));
        return "rfr_dop_" + n;
    }

    /** 一家公司及它在本综合体的收入归属，2020 年起在用（插成此刻启用的话，过去的收款会取到一直在用的出厂默认）。 */
    private String company(String tag, String role, String... streams) {
        String id = "rfr_co_" + tag + "_" + s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at) VALUES (?, ?, ?, 'active', now(), now())",
                id, "通路费公司" + s + tag, role);
        for (String stream : streams) {
            jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status, updated_by,"
                    + " updated_at) VALUES (?, ?, ?, ?, 'entity', 'active', 'tester', DATE '2020-01-01')", "rfr_rsa_" + tag + "_" + s, project, stream, id);
        }
        return id;
    }

    // ---------- 归集、分红与利润 ----------

    private String confirmed(String period) {
        YearMonth month = YearMonth.parse(period);
        String id = "sb_rfr_" + period + "_" + s;
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed')", id, project,
                month.atDay(1), month.atEndOfMonth());
        return id;
    }

    private void monthReady(String bar, String period) {
        markRangeFinal(jdbc, "bar", bar, YearMonth.parse(period).atDay(1), YearMonth.parse(period).atEndOfMonth());
        confirmed(period);
    }

    /** 该店该月出了已批准的正式分红单（费用台账关账）。 */
    private void close(String bar, String period) {
        LocalDate first = YearMonth.parse(period).atDay(1);
        jdbc.update("INSERT INTO dividend_statements (id, merchant_id, plan_id, kind, period_label, period_start, period_end,"
                + " principal_user_id, platform_share_bps, tax_rate_bps, revenue_domains, include_inventory_cost, expense_types,"
                + " revenue_cent, cost_cent, expense_cent, net_profit_cent, distributable_cent, platform_share_cent, principal_gross_cent,"
                + " tax_cent, principal_net_cent, status) VALUES (?, ?, ?, 'official', ?, ?, ?,"
                + " 'usr_rfr_principal', 6000, 2000, 'bar', TRUE, 'other', 0, 0, 0, 0, 0, 0, 0, 0, 0, 'approved')",
                "rfr_ds_" + ++seq + "_" + s, bar, "divp_" + bar, period, first, YearMonth.parse(period).atEndOfMonth());
    }

    /** 财务点「自动挂接」。 */
    private void sync(String period) throws Exception {
        data(postJson(finance, "/api/v1/finance/merchant-expenses/sync-auto", """
                {"idempotency_key": "%s", "period": "%s"}""".formatted(key(), period)));
    }

    private JsonNode compute(String bar, String kind, String period) throws Exception {
        return data(postJson(finance, "/api/v1/finance/dividends/statements/compute", """
                {"idempotency_key": "%s", "period_label": "%s", "kind": "%s", "merchant_id": "%s"}""".formatted(key(), period, kind, bar)));
    }

    private static long netProfit(JsonNode computed) {
        assertThat(computed.path("computed")).as(computed.toString()).hasSize(1);
        return computed.path("computed").get(0).path("net_profit_cent").asLong();
    }

    private JsonNode profit(String company, String period) throws Exception {
        return data(mockMvc.perform(get("/api/v1/finance/entity-taxes/profits").param("business_entity_id", company).param("start_month", period)
                .param("end_month", period).with(finance)));
    }

    private static long cost(JsonNode profit, String type) {
        for (JsonNode cost : profit.path("cost_items")) {
            if (type.equals(cost.path("cost_type").asText())) {
                return cost.path("amount_cent").asLong();
            }
        }
        return 0;
    }

    private static String costNote(JsonNode profit, String type) {
        for (JsonNode cost : profit.path("cost_items")) {
            if (type.equals(cost.path("cost_type").asText())) {
                return cost.path("note").asText();
            }
        }
        return null;
    }

    /** 本店某月的自动通路费行「费率标记或申请编号:金额」。 */
    private List<String> fees(String bar, String period) {
        return jdbc.query("SELECT source_ref, amount_cent FROM merchant_expense_entries WHERE merchant_id = ? AND period = ? AND source = 'auto_route_fee'",
                (rs, i) -> rs.getString(1).replaceAll("^[0-9a-f]{32}_(.+)_[0-9]+$", "$1").replaceAll("^rfr_(.+)_" + s + "$", "$1") + ":" + rs.getLong(2),
                bar, period);
    }

    private long sum(String bar, String period) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(amount_cent), 0) FROM merchant_expense_entries WHERE merchant_id = ? AND period = ?"
                + " AND source = 'auto_route_fee'", Long.class, bar, period);
    }

    private long total(String bar) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(amount_cent), 0) FROM merchant_expense_entries WHERE merchant_id = ? AND source = 'auto_route_fee'",
                Long.class, bar);
    }

    // ---------- 请求 ----------

    private ResultActions postJson(RequestPostProcessor who, String path, String body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    /** 200 才取 data（不是 200 时连响应体一起报出来）。 */
    private JsonNode data(ResultActions call) throws Exception {
        MvcResult result = call.andReturn();
        assertThat(result.getResponse().getStatus()).as(body(result)).isEqualTo(200);
        return json.readTree(body(result)).path("data");
    }

    private static String body(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String key() {
        return "rfr-" + ++seq + "-" + s;
    }

    private static Timestamp at(String local) {
        return Timestamp.from(LocalDateTime.parse(local).atZone(ZoneId.of("Asia/Shanghai")).toInstant());
    }
}
