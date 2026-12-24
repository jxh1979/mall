package com.complex.platform.merchantexpense;

// 文件版本：V0.02

import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.bar.BarBillingService;
import com.complex.platform.customer.CustomerRecord;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.customer.CustomerStoredValueAccountRecord;
import com.complex.platform.customer.StoredValueService;
import com.complex.platform.settlement.GeneralCardConsumptionSettlementJob;
import com.complex.platform.support.AppendOnlyTestBypass;
import com.complex.platform.support.EntityTaxFixture;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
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
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 FY 段 511-R1、511-R2、511-R5（BSM:749「通路费由收款的一方承担，计入其成本，计算净利润与分红时扣除」；BSM:521「已发生的业务一律按当时生效的版本计算」；
 * BSM:1761「跨月退款和调整在当期生成冲正」）：酒吧五类收款的通路费随财务自动挂接进费用台账，退款冲回，没挂齐不出正式分红单。
 *
 * <p>prod 档：财务走真实网页登录（WebLoginFixture），自动挂接、红字冲销、出分红单都经真实接口（蛇形键）。收款流水、退款与应付付款按固定日期直插，
 * 反结走真实的收款冲正方法。费率只配本用例的综合体：聚合支付 0.60%、微信 0.38%、刷卡 0.50%；金额期望都是手算。夹具随测试事务回滚。</p>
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
class RouteFeeExpenseProdHttpTests {

    private static final String OCT = "2026-10";
    private static final String NOV = "2026-11";
    private static final String DEC = "2026-12";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private BarBillingService billing;
    @Autowired private CustomerRepository customers;
    @Autowired private StoredValueService cards;
    @Autowired private GeneralCardConsumptionSettlementJob cardSettlement;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "rfe_prj_" + s;
    private RequestPostProcessor finance;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        com.complex.platform.finance.MerchantFeeScheduleFixture.seed(jdbc, project);
        com.complex.platform.support.InternalPayDayFixtures.seed(jdbc);
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','通路费综合体','active',now(),now())", project);
        jdbc.update("INSERT INTO spaces(id,project_id,space_name,space_type,status,created_at,updated_at) VALUES(?,?,'卡座区','unit','active',now(),now())",
                "rfe_space_" + s, project);
        // 全局通路费（别的用例留下的）本用例里停用，没配本综合体费率的通路就是没有费率。
        jdbc.update("UPDATE channel_fee_configs SET status = 'inactive', updated_at = TIMESTAMPTZ '2020-01-01 00:00:00+08'"
                + " WHERE fee_layer = 'route' AND project_id IS NULL AND status = 'active'");
        rate("agg1", "aggregate_pay", 60, "2026-01-01T00:00");
        rate("wx", "wechat", 38, "2026-01-01T00:00");
        rate("pos", "pos", 50, "2026-01-01T00:00");
        finance = new WebLoginFixture(mockMvc, jdbc).staff("usr_rfe_fin_" + s, "staff", project, null, "finance.merchant_expense.manage",
                "finance.dividend.manage", "finance.dividend.view", "finance.entity_tax.view");
    }

    /**
     * 511-R1：2026-10 聚合支付结账 1000、储值 500、现金 200、客人微信扫码点单 100、支付宝定金 300（没配费率）、挂账回款刷卡 400、服务点单 200（元）。
     * 归集后台账三行：聚合支付 (100000+20000)×0.60%＝720、微信 10000×0.38%＝38、刷卡 40000×0.50%＝200，合计 958 分，分红净利润同额减少；
     * 重跑 0 行、不进漂移报告；之后又收一笔 500 元只补记 300 分一行。
     */
    @Test
    void barCollectionsBookRouteFeePerRateAndCutDividendProfit() throws Exception {
        String bar = bar("all", "quarterly");
        settle(bill(bar, "settled"), "aggregate_pay", 100_000, "2026-10-05T21:00");
        settle(bill(bar, "settled"), "stored_value", 50_000, "2026-10-05T21:10");
        settle(bill(bar, "settled"), "cash", 20_000, "2026-10-05T21:20");
        scan(bar, "wechat", 10_000, "2026-10-06T22:00");
        deposit(bar, "alipay", 30_000, "2026-10-07T15:00", null, null);
        onAccountCollected(bar, "pos", 40_000, "2026-10-20T14:00");
        serviceOrder(bar, 20_000, "2026-10-10T23:00", null);
        long before = netProfit(compute(bar, "preview", OCT));

        JsonNode synced = sync(OCT);
        List<String> lines = fees(bar, OCT);
        long after = netProfit(compute(bar, "preview", OCT));

        assertThat(lines).as("每版费率一行：聚合支付 7.20、微信 0.38、刷卡 2.00").containsExactlyInAnyOrder("agg1:720", "wx:38", "pos:200");
        assertThat(after - before).as("分红净利润比归集前少 9.58 元").isEqualTo(-958);
        assertThat(synced.path("route_fee_inserted").asInt()).as("响应带本次通路费行数").isGreaterThanOrEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT note FROM merchant_expense_entries WHERE merchant_id = ? AND source = 'auto_route_fee' AND amount_cent = 720",
                String.class, bar)).contains("聚合支付", "0.60%", "2 笔", "1200.00 元", "7.20 元");
        for (JsonNode drift : synced.path("drift")) {
            assertThat(drift.path("merchant_id").asText()).as("漂移报告不出现通路费行").isNotEqualTo(bar);
        }
        sync(OCT);
        assertThat(fees(bar, OCT)).as("重跑一行不加").hasSize(3);
        settle(bill(bar, "settled"), "aggregate_pay", 50_000, "2026-10-25T21:00");
        sync(OCT);
        assertThat(fees(bar, OCT)).as("归集之后又收的只补差额").containsExactlyInAnyOrder("agg1:720", "wx:38", "pos:200", "agg1:300");
    }

    /**
     * 511-R1 按收款那一刻的费率：10-15 聚合支付由 0.60% 改 1.00%，10-14 与 10-16 各收 1000 元分两行 600、1000 分；归集后再改 2.00%，已记的不变。
     * 支付宝 10-03 收定金时没配、10-10 才配 0.55%，补配后重跑仍不记。
     */
    @Test
    void feeFollowsTheRateInForceWhenCollected() throws Exception {
        String bar = bar("ver");
        settle(bill(bar, "settled"), "aggregate_pay", 100_000, "2026-10-14T21:00");
        settle(bill(bar, "settled"), "aggregate_pay", 100_000, "2026-10-16T21:00");
        deposit(bar, "alipay", 30_000, "2026-10-03T15:00", null, null);
        replaceRate("agg1", "agg2", 100, "2026-10-15T00:00");
        sync(OCT);
        assertThat(fees(bar, OCT)).as("改前改后各按当时费率").containsExactlyInAnyOrder("agg1:600", "agg2:1000");
        replaceRate("agg2", "agg3", 200, "2026-11-05T00:00");
        rate("ali", "alipay", 55, "2026-10-10T00:00");
        sync(OCT);
        assertThat(fees(bar, OCT)).as("归集后改费率、收款后才配费率都不改已发生的").containsExactlyInAnyOrder("agg1:600", "agg2:1000");
    }

    /**
     * 511-R1 月份按酒吧营业日（出厂 10 点切日）：11-01 09:59 收的算 10 月、10:00 收的算 11 月。511-R6 已关账的 10 月一行不加，漏记的 1000 元（600 分）补在后面第一个
     * 没关账的 11 月，说明写明含 10 月的调整。
     */
    @Test
    void monthFollowsBarBusinessDayAndClosedMonthIsSkipped() throws Exception {
        String bar = bar("day");
        settle(bill(bar, "settled"), "aggregate_pay", 100_000, "2026-11-01T09:59");
        settle(bill(bar, "settled"), "aggregate_pay", 50_000, "2026-11-01T10:00");
        String closed = bar("lck");
        settle(bill(closed, "settled"), "aggregate_pay", 100_000, "2026-10-05T21:00");
        close(closed, OCT);
        sync(OCT);
        sync(NOV);
        assertThat(fees(bar, OCT)).as("09:59 算 10 月").containsExactly("agg1:600");
        assertThat(fees(bar, NOV)).as("10:00 算 11 月").containsExactly("agg1:300");
        assertThat(fees(closed, OCT)).as("已关账月份一行不加").isEmpty();
        assertThat(fees(closed, NOV)).as("漏记的补在后面第一个没关账的月").containsExactly("agg1:600");
        assertThat(jdbc.queryForObject("SELECT note FROM merchant_expense_entries WHERE merchant_id = ? AND source = 'auto_route_fee'", String.class, closed))
                .contains("含已关账的 2026-10 的调整");
    }

    /**
     * 511-R2 退款付清那月按原收款费率冲回：聚合支付收 1000 元，11 月退 300 元，没付清不冲、付清后 11 月 −180 分、10 月不动，期间改成 1.00% 仍是 −180；
     * 333.33 元（手续费 200 分）分三次各退 111.11 元，67＋66＋67 正好冲完 200，不留尾差。
     */
    @Test
    void refundReversesFeeInThePayoutMonthAtOriginalRate() throws Exception {
        String bar = bar("rf1");
        String bill = bill(bar, "settled");
        settle(bill, "aggregate_pay", 100_000, "2026-10-05T21:00");
        String thirds = bar("rf3");
        String split = bill(thirds, "settled");
        settle(split, "aggregate_pay", 33_333, "2026-10-05T21:00");
        sync(OCT);
        replaceRate("agg1", "agg2", 100, "2026-11-01T00:00");
        String payable = refund(bill, 30_000, "2026-11-03T20:00", null);
        sync(NOV);
        assertThat(fees(bar, NOV)).as("应付还没付清不冲").isEmpty();
        pay(payable, 30_000, "2026-11-04T15:00");
        for (int i = 1; i <= 3; i++) {
            refund(split, 11_111, "2026-11-0" + i + "T20:00", "2026-11-1" + i + "T15:00");
        }
        sync(NOV);
        sync(OCT);
        assertThat(fees(bar, NOV)).as("付清那月按原费率冲回").containsExactly("agg1:-180");
        assertThat(fees(bar, OCT)).as("原收款月不动").containsExactly("agg1:600");
        assertThat(fees(thirds, OCT)).containsExactly("agg1:200");
        assertThat(fees(thirds, NOV)).as("分三次退完正好冲完原手续费").containsExactly("agg1:-200");
        sync(NOV);
        assertThat(fees(bar, NOV)).as("重跑一行不加").hasSize(1);
    }

    /**
     * 511-R2 退款先占后收的那笔（BSM:1750「后收的先退，单笔退足再退上一笔」）：储值 400 后聚合支付 600 退 200 → −120；先扫码 600 后现金 400：退 400 → 0、
     * 退 500 → −60；先现金 400 后扫码 600：退 400 → −240、退 500 → −300。退品被驳回：钱已付出、还没追回时照冲 −60，追回后这笔退款不算、补回 60。
     */
    @Test
    void refundTakesTheLatestCollectionFirst() throws Exception {
        String card = twoCollections("sv", "stored_value", 40_000, "aggregate_pay", 60_000, 20_000);
        String agg4 = twoCollections("a4", "aggregate_pay", 60_000, "cash", 40_000, 40_000);
        String agg5 = twoCollections("a5", "aggregate_pay", 60_000, "cash", 40_000, 50_000);
        String cash4 = twoCollections("c4", "cash", 40_000, "aggregate_pay", 60_000, 40_000);
        String cash5 = twoCollections("c5", "cash", 40_000, "aggregate_pay", 60_000, 50_000);
        String rejected = bar("rej");
        String bill = bill(rejected, "settled");
        settle(bill, "aggregate_pay", 100_000, "2026-10-05T21:00");
        String payable = refund(bill, 10_000, "2026-11-03T20:00", "2026-11-04T15:00");
        String owed = rejectReturn(bill, payable.substring("rfe_ap_".length()), 10_000, "2026-11-05T20:00");
        sync(NOV);
        assertThat(fees(card, NOV)).as("储值占位、退的是后收的扫码款").containsExactly("agg1:-120");
        assertThat(fees(agg4, NOV)).as("全退在后收的现金上").isEmpty();
        assertThat(fees(agg5, NOV)).as("现金退足后再退扫码 100 元").containsExactly("agg1:-60");
        assertThat(fees(cash4, NOV)).containsExactly("agg1:-240");
        assertThat(fees(cash5, NOV)).containsExactly("agg1:-300");
        assertThat(fees(rejected, NOV)).as("驳回的钱还没追回，退款照冲").containsExactly("agg1:-60");
        pay(owed, 10_000, "2026-11-20T15:00");
        sync(NOV);
        assertThat(fees(rejected, NOV)).as("追回后这笔退款不算").containsExactlyInAnyOrder("agg1:-60", "agg1:60");
    }

    /**
     * 511-R2 反结（走真实的收款冲正方法）：归集出 600 后反结改收现金 1000 元，再归集出 −600；退 300 元后反结改收现金 700 元，中途归集过与最后才归集，
     * 台账合计都是 0；重跑一行不加。
     */
    @Test
    void reopenedCollectionsNetToZeroWhateverTheSyncOrder() throws Exception {
        String whole = bar("ro1");
        String first = bill(whole, "settled");
        settle(first, "aggregate_pay", 100_000, "2026-10-05T21:00");
        String mid = bar("ro2");
        String second = bill(mid, "settled");
        settle(second, "aggregate_pay", 100_000, "2026-10-05T21:00");
        refund(second, 30_000, "2026-10-06T20:00", "2026-10-07T15:00");
        String last = bar("ro3");
        String third = bill(last, "settled");
        settle(third, "aggregate_pay", 100_000, "2026-10-05T21:00");
        refund(third, 30_000, "2026-10-06T20:00", "2026-10-07T15:00");
        reopen(third, 30_000);
        settle(third, "cash", 70_000, "2026-10-08T21:00");
        sync(OCT);
        assertThat(fees(whole, OCT)).containsExactly("agg1:600");
        assertThat(fees(mid, OCT)).as("600 减去退回的 180").containsExactly("agg1:420");
        assertThat(fees(last, OCT)).as("反结后才归集：留存的 300 元与它的退款相抵").isEmpty();

        reopen(first, 0);
        settle(first, "cash", 100_000, "2026-10-08T21:00");
        reopen(second, 30_000);
        settle(second, "cash", 70_000, "2026-10-08T21:00");
        sync(OCT);
        sync(OCT);
        assertThat(fees(whole, OCT)).as("反结改收现金后冲回").containsExactlyInAnyOrder("agg1:600", "agg1:-600");
        assertThat(fees(mid, OCT)).as("中途归集过的合计也是 0").containsExactlyInAnyOrder("agg1:420", "agg1:-420");
    }

    /**
     * 511-R2 定金与服务点单：微信定金 300 元（114 分）达标退回，退回那月 −114，没收的不冲；服务点单 200 元 10 月收、11 月 2 日取消当天退成，11 月 −120、10 月不动。
     */
    @Test
    void refundedDepositAndCancelledServiceOrderReverseInTheirMonth() throws Exception {
        String back = bar("dpb");
        deposit(back, "wechat", 30_000, "2026-10-07T15:00", "refunded_on_threshold", "2026-11-02T23:00");
        String kept = bar("dpk");
        deposit(kept, "wechat", 30_000, "2026-10-07T15:00", "forfeited", "2026-11-02T23:00");
        String service = bar("svc");
        refundServiceOrder(serviceOrder(service, 20_000, "2026-10-10T23:00", "2026-11-02T22:00"), 20_000, "success", "2026-11-02T22:30");
        sync(OCT);
        sync(NOV);
        assertThat(fees(back, OCT)).containsExactly("wx:114");
        assertThat(fees(back, NOV)).as("达标退回那月冲回").containsExactly("wx:-114");
        assertThat(fees(kept, OCT)).containsExactly("wx:114");
        assertThat(fees(kept, NOV)).as("没收的钱没退，手续费不冲").isEmpty();
        assertThat(fees(service, OCT)).containsExactly("agg1:120");
        assertThat(fees(service, NOV)).as("退成那月冲回").containsExactly("agg1:-120");
        sync(OCT);
        sync(NOV);
        assertThat(fees(service, NOV)).as("重跑一行不加").hasSize(1);
    }

    /**
     * 第 1105 条（BSM:749「退款时，退掉部分的通路费一并冲回」，按财务核实退成的那一刻冲）：点舞 500 元 10 月 10 日收（0.60%＝3.00 元）、11 月 2 日取消、12 月 1 日退成，
     * 中间费率改成 0.80%：10 月 300、11 月不动、12 月按收款时的费率 −300；还没退成、退款失败的不冲。
     */
    @Test
    void cancelledServiceOrderReversesItsFeeOnlyOnceTheRefundSucceeds() throws Exception {
        String late = bar("svl");
        refundServiceOrder(serviceOrder(late, 50_000, "2026-10-10T23:00", "2026-11-02T22:00"), 50_000, "success", "2026-12-01T15:00");
        String waiting = bar("svw");
        refundServiceOrder(serviceOrder(waiting, 50_000, "2026-10-10T23:00", "2026-11-02T22:00"), 50_000, "requested", null);
        refundServiceOrder(serviceOrder(waiting, 50_000, "2026-10-10T23:10", "2026-11-02T22:00"), 50_000, "failed", null);
        replaceRate("agg1", "agg2", 80, "2026-12-01T00:00");
        for (String month : List.of(OCT, NOV, DEC)) {
            sync(month);
        }

        assertThat(fees(late, OCT)).containsExactly("agg1:300");
        assertThat(fees(late, NOV)).as("取消了还没退，手续费不冲").isEmpty();
        assertThat(fees(late, DEC)).as("退成那月按原费率冲回").containsExactly("agg1:-300");
        assertThat(fees(waiting, OCT)).containsExactly("agg1:600");
        assertThat(fees(waiting, NOV)).as("待退、退款失败都不冲").isEmpty();
        assertThat(fees(waiting, DEC)).isEmpty();
    }

    /**
     * 511-R7：自动记的手续费不能红字冲销（409，台账不变、再挂也不加行）；财务另记一笔 −1 元差额照常成功，系统不反补。同一次归集里通路费有正有负时，当月合同租金照常挂上。
     */
    @Test
    void automaticFeeCannotBeReversedAndRentStillAttaches() throws Exception {
        String bar = bar("man");
        String bill = bill(bar, "settled");
        settle(bill, "aggregate_pay", 100_000, "2026-10-05T21:00");
        sync(OCT);
        assertThat(fees(bar, OCT)).containsExactly("agg1:600");
        String line = jdbc.queryForObject("SELECT id FROM merchant_expense_entries WHERE merchant_id = ? AND source = 'auto_route_fee'", String.class, bar);
        assertThat(mockMvc.perform(post("/api/v1/finance/merchant-expenses/" + line + "/reverse").with(finance).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "rfe-rev-" + s, "note", "改按银行对账单手工记"))))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).contains("EXPENSE_REVERSAL_NOT_ALLOWED", "系统按收款和费率自动记");
        send("/api/v1/finance/merchant-expenses", Map.of("idempotency_key", "rfe-man-" + s, "merchant_id", bar, "period", OCT, "expense_type", "other",
                "amount_cent", -100, "note", "费率录错，按银行对账单另记差额"));
        sync(OCT);
        assertThat(jdbc.queryForList("SELECT source || ':' || amount_cent FROM merchant_expense_entries WHERE merchant_id = ?", String.class, bar))
                .as("自动行没被冲销，另记的差额系统不反补").containsExactlyInAnyOrder("auto_route_fee:600", "manual:-100");

        String mixed = bar("mix");
        String old = bill(mixed, "settled");
        settle(old, "aggregate_pay", 100_000, "2026-10-05T21:00");
        refund(old, 30_000, "2026-11-03T20:00", "2026-11-04T15:00");
        scan(mixed, "wechat", 10_000, "2026-11-06T22:00");
        arItem("rfe_rent_" + s, "receivable", mixed, "contract_rent", "rfe_rent_src_" + s, 500_000, 0, NOV);
        sync(NOV);
        assertThat(fees(mixed, NOV)).containsExactlyInAnyOrder("agg1:-180", "wx:38");
        assertThat(jdbc.queryForList("SELECT amount_cent FROM merchant_expense_entries WHERE merchant_id = ? AND source = 'auto_rent'", Long.class, mixed))
                .as("当月合同租金照常挂上").containsExactly(500_000L);
    }

    /**
     * 511-R5：归集后又收一笔扫码款、没重跑归集，出正式单被跳过并写明月份，预览照常；重跑归集后能出，净利润＝1500 元减手续费 9 元。
     * 只收现金（没配费率）的酒吧不受影响。
     */
    @Test
    void officialStatementWaitsUntilRouteFeesAreAttached() throws Exception {
        String bar = bar("div");
        settle(bill(bar, "settled"), "aggregate_pay", 100_000, "2026-10-05T21:00");
        String cash = bar("csh");
        settle(bill(cash, "settled"), "cash", 100_000, "2026-10-05T21:00");
        monthReady(bar, cash);
        sync(OCT);
        settle(bill(bar, "settled"), "aggregate_pay", 50_000, "2026-10-25T21:00");

        JsonNode blocked = compute(bar, "official", OCT);
        assertThat(blocked.path("computed")).as("手续费没挂齐不出正式单：" + blocked).isEmpty();
        assertThat(blocked.path("skipped").get(0).path("reason").asText()).contains("2026-10", "收款通路费", "商户费用台账");
        String preview = bar("pre", "quarterly");
        settle(bill(preview, "settled"), "aggregate_pay", 100_000, "2026-10-05T21:00");
        assertThat(netProfit(compute(preview, "preview", OCT))).as("月度预览不拦").isEqualTo(100_000);
        assertThat(compute(cash, "official", OCT).path("computed")).as("没配费率的酒吧照常能出").hasSize(1);
        sync(OCT);
        assertThat(netProfit(compute(bar, "official", OCT))).as("1500 元减聚合支付 0.60% 的 9 元").isEqualTo(149_100);
    }

    /**
     * 511-R1 定金按登记时的实际通路取费率：微信 200 元×0.38%＝76 分；「线上支付」200 元按聚合支付×0.60%＝120 分。
     */
    @Test
    void depositRegisteredByStaffBearsItsOwnChannelRate() throws Exception {
        String wechat = depositByStaff("dwx", "微信");
        String online = depositByStaff("don", "线上支付");
        sync(OCT);
        assertThat(fees(wechat, OCT)).containsExactly("wx:76");
        assertThat(fees(online, OCT)).containsExactly("agg1:120");
    }

    /**
     * 511-R11（BSM:749「通路费由收款的一方承担，计入其成本」）：应收应付的收款只落在真正收钱的那一边。11 月：退品驳回后微信追回 100 元只是冲回退款，酒吧合计仍是
     * 1000 元的 600 分；存酒垫付追收微信 100 元（台账没写项目）归娱乐平台公司 38；押金扣除刷卡 100 元归城市项目公司 50；门店要货货款微信 1000 元与调整后的重述行
     * 500 元归供货公司 380＋190，付款门店不记；借调买断微信 100 元归出让酒吧 38；往来方是本平台公司的应收两边都不记。
     */
    @Test
    void ledgerCollectionsLandOnTheSideThatReceivedThem() throws Exception {
        String city = company("cit", "project_company");
        jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", city, project);
        String platformCo = company("ent", "management_company", "all_pass_ticket");
        String supplier = company("sup", "management_company", "supply_goods");
        settlementConfirmed(NOV);
        String bar = bar("own");
        String bill = bill(bar, "settled");
        settle(bill, "aggregate_pay", 100_000, "2026-11-02T21:00");
        String payable = refund(bill, 10_000, "2026-11-03T20:00", "2026-11-04T15:00");
        pay(rejectReturn(bill, payable.substring("rfe_ap_".length()), 10_000, "2026-11-05T20:00"), "wechat", 10_000, "2026-11-20T15:00");
        String store = bar("sto");
        pay(ledger("receivable", store, store, null, "saved_bottle_remedy_recovery", 10_000, null), "wechat", 10_000, "2026-11-08T15:00");
        pay(ledger("receivable", store, store, null, "deposit", 10_000, null), "pos", 10_000, "2026-11-08T15:10");
        String goods = transfer("supply", supplier, store, 150_000);
        pay(goods, "wechat", 100_000, "2026-11-09T15:00");
        String reversal = ledger("payable", supplier, store, project, "inventory_transfer", -150_000, goods);
        pay(ledger("payable", supplier, store, project, "inventory_transfer", 140_000, reversal), "wechat", 50_000, "2026-11-12T15:00");
        String lender = bar("len");
        pay(transfer("lending", lender, store, 10_000), "wechat", 10_000, "2026-11-10T15:00");
        pay(ledger("receivable", platformCo, null, project, "points_issue_settlement", 100_000, null), "wechat", 100_000, "2026-11-11T15:00");
        sync(NOV);

        assertThat(fees(bar, NOV)).as("驳回追回的 100 元只算冲回退款").containsExactly("agg1:600");
        assertThat(channelFee(platformCo, NOV)).as("存酒垫付追收由娱乐平台公司收款").isEqualTo(38);
        assertThat(channelFee(city, NOV)).as("只有押金扣除由城市项目公司收款").isEqualTo(50);
        assertThat(channelFee(supplier, NOV)).as("要货货款与重述行都由供货公司收款").isEqualTo(570);
        assertThat(fees(lender, NOV)).as("借调买断由出让酒吧收款").containsExactly("wx:38");
        assertThat(fees(store, NOV)).as("付款、缴款的门店不担手续费").isEmpty();
    }

    /**
     * 511-R11 追收与退回按来源定收款公司（11 月，微信各 100 元 38 分）：通票分账追收归娱乐平台公司；游乐域内结算归当初付款的游乐公司；内部价追溯归追溯台账记的我方主体；
     * 酒吧采购的供应商退货款归该酒吧，公司采购的归供货公司；都不落城市项目公司。
     */
    @Test
    void recoveriesLandOnTheCompanyThatPaidFirst() throws Exception {
        String city = company("ci2", "project_company");
        jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", city, project);
        String platformCo = company("en2", "management_company", "all_pass_ticket");
        String supplier = company("su2", "management_company", "supply_goods");
        String amusement = company("am2", "management_company");
        String ours = company("ou2", "management_company");
        settlementConfirmed(NOV);
        String store = bar("st2");
        pay(ledger("receivable", store, store, project, "ticket_distribution_recovery", 10_000, null), "wechat", 10_000, "2026-11-08T15:00");
        String entry = ledger("receivable", store, store, project, "amusement_domain_settlement", 10_000, null);
        jdbc.update("INSERT INTO amusement_domain_settlement_lines (id, verification_id, kind, amusement_project_id, project_id, provider_merchant_id,"
                + " payer_entity_id, amount_cent, price_catalog_entry_id, business_at, business_date, ar_ap_item_id, posted_at) VALUES (?, ?, 'reversed', 'ap', ?, ?,"
                + " ?, -10000, 'ipc', now(), DATE '2026-10-31', ?, now())", "adsl_" + s, "tv_" + s, project, store, amusement, entry);
        pay(entry, "wechat", 10_000, "2026-11-08T15:00");
        String retro = ledger("receivable", store, store, project, "partner_voucher", 10_000, null);
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status, submitted_by,"
                + " reason_category) VALUES (?, 'internal_price', 'ipc', DATE '2026-10-01', DATE '2026-10-31', '内部价追溯', 'executed', 'tester', 'late_contract')",
                "scra_" + s);
        jdbc.update("INSERT INTO settlement_config_retro_ledger (ar_ap_item_id, application_id, entry, base_side, original_months, our_entity_id)"
                + " VALUES (?, ?, 'adjust', 'collect', ARRAY['2026-10'], ?)", retro, "scra_" + s, ours);
        pay(retro, "wechat", 10_000, "2026-11-08T15:00");
        pay(ledger("receivable", "rfe_vendor_" + s, store, project, "purchase_return_refund", 10_000, null), "wechat", 10_000, "2026-11-08T15:00");
        pay(ledger("receivable", "rfe_vendor_" + s, null, project, "purchase_return_refund", 10_000, null), "wechat", 10_000, "2026-11-08T15:00");
        sync(NOV);
        for (String company : List.of(platformCo, amusement, ours, supplier)) {
            assertThat(channelFee(company, NOV)).as(company).isEqualTo(38);
        }
        assertThat(fees(store, NOV)).as("酒吧采购的退货款由酒吧收").containsExactly("wx:38");
        assertThat(channelFee(city, NOV)).isZero();
    }

    /** 511-R11 挂账 400 元刷卡先回 100 元，锁账后补录减 50 元，重述行刷卡再回 250 元：酒吧担 350 元的 175 分。 */
    @Test
    void restatedOnAccountReceivableStillCountsForTheBar() throws Exception {
        String bar = bar("res");
        String bill = bill(bar, "receivable");
        String root = "rfe_oa_" + s;
        arItem(root, "receivable", bar, "bar_bill", bill, 40_000, 0, NOV);
        pay(root, "pos", 10_000, "2026-11-05T14:00");
        String reversal = ledger("receivable", bar, bar, project, "bar_bill", bill, -40_000, -10_000, root);
        pay(ledger("receivable", bar, bar, project, "bar_bill", bill, 35_000, 10_000, reversal), "pos", 25_000, "2026-11-20T14:00");
        sync(NOV);
        assertThat(fees(bar, NOV)).containsExactly("pos:175");
    }

    /**
     * 511-R11 离职员工还款按当时那张工资单归：甲公司员工派驻乙公司的酒吧，提成追溯、店内提成各微信还 200 元，归甲公司 152 分、那家酒吧没有；
     * 本就由该酒吧经营公司发薪的，归该酒吧 152 分、公司侧没有。
     */
    @Test
    void departedStaffRepaymentFollowsTheirPayslip() throws Exception {
        String payer = company("pyr", "management_company");
        settlementConfirmed(NOV);
        String posted = bar("dsp");
        String own = bar("emp");
        for (String[] slip : new String[][] {{payer, posted}, {"rfe_be_emp_" + s, own}}) {
            String statement = "rfe_ps_" + ++seq + "_" + s;
            jdbc.update("INSERT INTO staff_payroll_statements (id, user_id, month, total_cent, payer_company_id, project_id, merchant_id, statement_kind)"
                    + " VALUES (?, ?, '2026-10', 0, ?, ?, ?, 'termination')", statement, "usr_" + statement, slip[0], project, slip[1]);
            jdbc.update("INSERT INTO staff_payroll_statement_lines (id, statement_id, component_code, component_type, description, gross_cent, amount_cent,"
                    + " source_type, source_id, calculation_snapshot) VALUES (?, ?, 'bar_commission', 'commission', '店内提成', 0, 0, 'bar_commission', ?, '{}'::jsonb)",
                    "l_" + statement, statement, "bcc_" + statement);
            pay(ledger("receivable", "usr_" + statement, null, project, "staff_retro_recovery", statement + ":a1b2", 20_000, 0, null), "wechat", 20_000,
                    "2026-11-06T15:00");
            pay(ledger("receivable", "usr_" + statement, null, project, "staff_bar_recovery", "bcc_" + statement + "#0", 20_000, 0, null), "wechat", 20_000,
                    "2026-11-07T15:00");
        }
        sync(NOV);
        assertThat(channelFee(payer, NOV)).as("派驻员工还给发薪公司").isEqualTo(152);
        assertThat(fees(posted, NOV)).as("派驻那家酒吧没收钱").isEmpty();
        assertThat(fees(own, NOV)).as("酒吧经营公司自己发薪的，还款归该酒吧").containsExactly("wx:152");
        assertThat(channelFee("rfe_be_emp_" + s, NOV)).as("已进费用台账，公司侧不重复").isZero();
    }

    /** 511-R1 收银短款补足按补款方式取费率：扫码 50 元 30 分，银行转账 100 元按 0.10% 10 分，现金没有费率。 */
    @Test
    void shortageRepaymentBearsTheFeeOfItsMethod() throws Exception {
        rate("bnk", "bank_transfer", 10, "2026-01-01T00:00");
        String bar = bar("sho");
        shortage(bar, "aggregate_pay", 5_000, "2026-10-08T15:00");
        shortage(bar, "bank_transfer", 10_000, "2026-10-09T15:00");
        shortage(bar, "cash", 8_000, "2026-10-10T15:00");
        sync(OCT);
        assertThat(fees(bar, OCT)).containsExactlyInAnyOrder("agg1:30", "bnk:10");
    }

    /**
     * 511-R1 通用卡付账单（ENUM:86「扣除该笔消费所对应的通路费后与该商户结算」）：手续费取充值那批固化的。微信充值批次 0.38%，付 1000 元 380 分，11 月退 500 元回卡
     * −190 分，期间微信改 1.00% 不变；通用卡 600 元加聚合支付 400 元混合付，228 与 240 分两行。
     */
    @Test
    void generalCardConsumptionBearsTheFeeFixedAtTopUp() throws Exception {
        String customer = card();
        String bar = bar("gcd");
        String consumed = cardPay(customer, bill(bar, "settled"), 100_000, "2026-10-05T21:00");
        String mixed = bar("gcm");
        String bill = bill(mixed, "settled");
        cardPay(customer, bill, 60_000, "2026-10-06T21:00");
        settle(bill, "aggregate_pay", 40_000, "2026-10-06T21:05");
        replaceRate("wx", "wx2", 100, "2026-10-20T00:00");
        cardTime(cards.refundConsumption(consumed, 50_000, "客人退品", "rfe-back-" + s).id(), "2026-11-03T20:00");
        sync(OCT);
        sync(NOV);
        assertThat(fees(bar, OCT)).containsExactly("wx:380");
        assertThat(fees(bar, NOV)).as("退回卡里的本金按原批次费率冲回").containsExactly("wx:-190");
        assertThat(fees(mixed, OCT)).containsExactlyInAnyOrder("wx:228", "agg1:240");
    }

    /**
     * 511-R12 通用卡付 1000 元（批次 0.38%，手续费 380 分）、退品回卡 500 元后驳回撤回：手续费与结给酒吧的净额都回到 380 分与 996.20 元，卡余额、批次剩余同步；
     * 只退不撤回的那家是 190 分与 498.10 元。
     */
    @Test
    void undoneCardRefundRestoresTheFeeAndTheSettlement() throws Exception {
        String customer = card();
        String undone = bar("gcu");
        String kept = bar("gck");
        String first = cardPay(customer, bill(undone, "settled"), 100_000, "2026-10-05T21:00");
        String second = cardPay(customer, bill(kept, "settled"), 100_000, "2026-10-05T22:00");
        String back = cards.refundConsumption(first, 50_000, "客人退品", "rfe-back1-" + s).id();
        cardTime(back, "2026-10-06T20:00");
        cardTime(cards.refundConsumption(second, 50_000, "客人退品", "rfe-back2-" + s).id(), "2026-10-06T20:00");
        cardTime(cards.undoConsumptionRefund(back, "退品驳回", "rfe-undo-" + s).id(), "2026-10-07T20:00");
        sync(OCT);
        assertThat(fees(undone, OCT)).containsExactly("wx:380");
        assertThat(fees(kept, OCT)).containsExactly("wx:190");
        assertThat(jdbc.queryForObject("SELECT remaining_principal_cent FROM stored_value_topup_batches WHERE id = ?", Long.class, "rfe_tp_" + s))
                .isEqualTo(350_000L)
                .isEqualTo(jdbc.queryForObject("SELECT principal_cent FROM customer_stored_value_accounts WHERE id = ?", Long.class, "rfe_acc_" + s));

        jdbc.update("INSERT INTO internal_pay_day_rules (id, kind, route, statement_day, pay_slot, effective_from, status, reason, submitted_by, decided_by,"
                + " decided_at) VALUES (?, 'route', 'general_card_consume', 1, 1, DATE '2000-01-01', 'approved', '测试夹具', 'fixture-finance',"
                + " 'fixture-approver', now())", "ipdr_rfe_" + s);
        InternalPayDayFixtures.allWorking(jdbc, LocalDate.parse("2026-11-01"), LocalDate.parse("2027-06-30"));
        cardSettlement.run(at("2027-01-02T10:00").toInstant());
        String settled = "SELECT amount_cent FROM ar_ap_items WHERE source_type = 'general_card_consume' AND direction = 'payable' AND counterparty_id = ?";
        assertThat(jdbc.queryForList(settled, Long.class, undone)).containsExactly(99_620L);
        assertThat(jdbc.queryForList(settled, Long.class, kept)).containsExactly(49_810L);
    }

    /** 511-R1、511-R11 挂账刷卡回 400 元（200 分），11 月按原收款分 133、133、134 元退三次：67＋66＋67 正好冲完 200，不留尾差。 */
    @Test
    void refundedOnAccountCollectionReversesItsFeeExactly() throws Exception {
        String bar = bar("oar");
        onAccountCollected(bar, "pos", 40_000, "2026-10-20T14:00");
        String payment = "rfe_pay_" + seq + "_" + s;
        refundPayment(payment, 13_300, "2026-11-05T14:00");
        refundPayment(payment, 13_300, "2026-11-06T14:00");
        refundPayment(payment, 13_400, "2026-11-07T14:00");
        sync(OCT);
        sync(NOV);
        assertThat(fees(bar, OCT)).containsExactly("pos:200");
        assertThat(fees(bar, NOV)).containsExactly("pos:-200");
    }

    /** 511-R1 反结后同笔重收不重复记（合计 600），改收现金就没有手续费；全额退款后再付一次，仍是一笔 1000 元的 600 分。 */
    @Test
    void recollectedBillBearsOneFee() throws Exception {
        String again = bar("rc1");
        String first = bill(again, "settled");
        settle(first, "aggregate_pay", 100_000, "2026-10-05T21:00");
        sync(OCT);
        reopen(first, 0);
        settle(first, "aggregate_pay", 100_000, "2026-10-05T23:00");
        String repaid = bar("rc2");
        String second = bill(repaid, "settled");
        settle(second, "aggregate_pay", 100_000, "2026-10-05T21:00");
        refund(second, 100_000, "2026-10-06T20:00", "2026-10-07T15:00");
        settle(second, "aggregate_pay", 100_000, "2026-10-08T21:00");
        String toCash = bar("rc3");
        String third = bill(toCash, "settled");
        settle(third, "aggregate_pay", 100_000, "2026-10-05T21:00");
        reopen(third, 0);
        settle(third, "cash", 100_000, "2026-10-05T23:00");
        sync(OCT);
        assertThat(fees(again, OCT)).containsExactly("agg1:600");
        assertThat(fees(repaid, OCT)).containsExactly("agg1:600");
        assertThat(fees(toCash, OCT)).isEmpty();
    }

    /**
     * 511-R6（BSM:1761「已封账历史账单不回改，跨月退款和调整在当期生成冲正」）：10 月挂账刷卡回 400 元（200 分）关账，11 月作废该账单 → 11 月 −200、10 月不动、重跑不加；
     * 10 月聚合支付 1000 元退 100 元（540 分）关账，11 月驳回且追回 → 11 月 ＋60，11 月也关账后挂 12 月不重复；漏记的 600 分已挂 11 月，解锁 10 月再挂，两月合计仍是 600。
     */
    @Test
    void closedMonthDifferenceGoesToTheNextOpenMonth() throws Exception {
        String voided = bar("cl1");
        onAccountCollected(voided, "pos", 40_000, "2026-10-20T14:00");
        String rejected = bar("cl2");
        String bill = bill(rejected, "settled");
        settle(bill, "aggregate_pay", 100_000, "2026-10-05T21:00");
        String payable = refund(bill, 10_000, "2026-10-06T20:00", "2026-10-07T15:00");
        sync(OCT);
        String missed = bar("cl3");
        settle(bill(missed, "settled"), "aggregate_pay", 100_000, "2026-10-05T21:00");
        for (String bar : List.of(voided, rejected, missed)) {
            close(bar, OCT);
        }
        jdbc.update("UPDATE bar_bills SET settlement_status = 'void' WHERE merchant_id = ?", voided);
        pay(rejectReturn(bill, payable.substring("rfe_ap_".length()), 10_000, "2026-11-05T20:00"), "bank_transfer", 10_000, "2026-11-20T15:00");
        sync(OCT);
        sync(NOV);
        sync(NOV);
        assertThat(fees(voided, OCT)).containsExactly("pos:200");
        assertThat(fees(voided, NOV)).as("作废发生在 10 月关账后，冲在 11 月").containsExactly("pos:-200");
        assertThat(fees(rejected, OCT)).containsExactly("agg1:540");
        assertThat(fees(rejected, NOV)).as("追回后 10 月那笔退款不算，补在 11 月").containsExactly("agg1:60");
        close(rejected, NOV);
        sync("2026-12");
        assertThat(fees(rejected, "2026-12")).as("11 月已补过，12 月不重复").isEmpty();
        assertThat(fees(missed, NOV)).containsExactly("agg1:600");
        jdbc.update("UPDATE dividend_statements SET status = 'voided' WHERE merchant_id = ?", missed);
        sync(OCT);
        sync(NOV);
        assertThat(fees(missed, OCT)).as("解锁后 10 月记回自己的").containsExactly("agg1:600");
        assertThat(fees(missed, NOV)).as("11 月代记的冲掉，两月合计不变").containsExactlyInAnyOrder("agg1:600", "agg1:-600");
    }

    /** 每笔扫码点单都按酒吧单号找付款记录取真实通路；没有索引时每笔扫全表，自动挂接与正式分红单随营业时间越跑越慢。 */
    @Test
    void scanPaymentsAreIndexedByTheBarOrder() {
        assertThat(jdbc.queryForList("SELECT indexdef FROM pg_indexes WHERE tablename = 'bar_scan_order_payments'", String.class))
                .anyMatch(index -> index.endsWith("(bar_order_id)"));
    }

    // ---------- 夹具 ----------

    /** 员工经真实接口登记一笔 200 元待付定金，到账时刻再挪到 10 月。 */
    private String depositByStaff(String tag, String channel) throws Exception {
        String bar = bar(tag);
        String id = "rfe_rp_" + tag + "_" + s;
        jdbc.update("INSERT INTO bar_reservations (id, bar_id, merchant_id, table_id, reserved_at, guest_count, deposit_amount_cent, deposit_status,"
                + " hold_status, order_source, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, now(), 2, 20000, 'pending', 'held', 'kiosk', 'reserved', now(), now())", id, bar, bar, "rfe_t_" + bar);
        RequestPostProcessor desk = new WebLoginFixture(mockMvc, jdbc).staff("usr_rfe_" + tag + "_" + s, "staff", project, bar, "bar.reservation.manage");
        mockMvc.perform(post("/api/v1/bar/reservations/" + id + "/pay-deposit").with(desk).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "rfe-dep-" + tag + "-" + s, "channel", channel))))
                .andExpect(status().isOk());
        jdbc.update("UPDATE bar_reservations SET deposit_paid_at = ? WHERE id = ?", at("2026-10-07T15:00"), id);
        return bar;
    }

    private String bar(String tag) {
        return bar(tag, "monthly");
    }

    /** 月度方案不出月度预览，看预览的用例配季度方案。 */
    private String bar(String tag, String periodType) {
        String bar = "rfe_" + tag + "_" + s;
        String entity = "rfe_be_" + tag + "_" + s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", entity, "通路费酒吧公司" + s + tag);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, business_entity_id, created_at, updated_at)"
                + " VALUES (?, '通路费酒吧', 'bar', 'active', ?, ?, now(), now())", bar, project, entity);
        jdbc.update("INSERT INTO bar_tables (id, bar_id, merchant_id, table_code, table_name, table_type, capacity, allowed_pass_free_guest_count,"
                + " min_consumption_cent, currency, status, created_at, updated_at, space_id)"
                + " VALUES (?, ?, ?, ?, '散台', 'loose_table', 6, 2, 0, 'CNY', 'active', now(), now(), ?)", "rfe_t_" + bar, bar, bar, "T-" + bar, "rfe_space_" + s);
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, platform_share_bps, period_type, revenue_domains,"
                + " include_inventory_cost, status, payout_pay_slot, effective_from, reason, period_min_months, period_max_months, principal_type,"
                + " arrears_offset_enabled, platform_share_min_bps, platform_share_max_bps) VALUES (?, ?, 'usr_rfe_principal', 6000, ?,"
                + " 'bar', TRUE, 'active', 1, DATE '2000-01-01', '工商登记持股比例', 1, 12, 'individual', FALSE, 5000, 9000)", "divp_" + bar, bar, periodType);
        EntityTaxFixture.taxDeclaredForAllMonths(jdbc, bar);
        return bar;
    }

    private String rateId(String tag) {
        return "rfe_" + tag + "_" + s;
    }

    /** 本综合体的一版通路费率：转正时刻＝生效时刻（触发器取 updated_at）。 */
    private void rate(String tag, String channel, int bps, String from) {
        jdbc.update("INSERT INTO channel_fee_configs (id, project_id, fee_layer, channel, fee_bps, status, is_draft, updated_at)"
                + " VALUES (?, ?, 'route', ?, ?, 'active', FALSE, ?)", rateId(tag), project, channel, bps, at(from));
    }

    private void replaceRate(String old, String tag, int bps, String at) {
        jdbc.update("UPDATE channel_fee_configs SET status = 'inactive', updated_at = ? WHERE id = ?", at(at), rateId(old));
        rate(tag, jdbc.queryForObject("SELECT channel FROM channel_fee_configs WHERE id = ?", String.class, rateId(old)), bps, at);
    }

    private String bill(String bar, String settlementStatus) {
        String n = ++seq + "_" + s;
        jdbc.update("INSERT INTO bar_orders(id,bar_id,merchant_id,table_id,order_source,status,total_amount_cent,currency,created_at,updated_at)"
                + " VALUES(?,?,?,?,'staff','submitted',0,'CNY',now(),now())", "rfe_o_" + n, bar, bar, "rfe_t_" + bar);
        jdbc.update("INSERT INTO bar_bills(id,bill_no,order_id,bar_id,merchant_id,table_id,subtotal_amount_cent,discount_amount_cent,deposit_deduct_amount_cent,"
                + "payable_amount_cent,paid_amount_cent,currency,payment_status,settlement_status,tip_amount_cent,created_at,updated_at)"
                + " VALUES(?,?,?,?,?,?,0,0,0,0,0,'CNY',?,?,0,now(),now())", "rfe_b_" + n, "B" + n, "rfe_o_" + n, bar, bar, "rfe_t_" + bar,
                "receivable".equals(settlementStatus) ? "on_account" : "paid", settlementStatus);
        return "rfe_b_" + n;
    }

    /** 收银登记一笔结账收款（账单应付、已收同步增加，同真实结账后的账面）。 */
    private void settle(String bill, String channel, long cent, String at) {
        settle(bill, channel, cent, at, "usr_rfe_cashier");
    }

    private void settle(String bill, String channel, long cent, String at, String cashier) {
        jdbc.update("INSERT INTO bar_bill_settlements(id,bill_id,settle_channel,cashier_staff_id,settlement_amount_cent,merchant_id,settled_at)"
                + " SELECT ?, id, ?, ?, ?, merchant_id, ? FROM bar_bills WHERE id = ?", "settle_rfe_" + ++seq + "_" + s, channel, cashier, cent, at(at), bill);
        jdbc.update("UPDATE bar_bills SET subtotal_amount_cent = subtotal_amount_cent + ?, payable_amount_cent = payable_amount_cent + ?,"
                + " paid_amount_cent = paid_amount_cent + ? WHERE id = ?", cent, cent, cent, bill);
    }

    /** 客人扫码点单在线付款：收款流水由系统落为聚合支付、没有收银员，真实通路在点单付款意向上。 */
    private void scan(String bar, String channel, long cent, String at) {
        String bill = bill(bar, "settled");
        String n = bill.substring("rfe_b_".length());
        jdbc.update("INSERT INTO bar_table_sessions(id,bar_id,merchant_id,business_date,table_id,status,opened_at,created_at,updated_at)"
                + " VALUES(?,?,?,DATE '2026-10-06',?,'closed',now(),now(),now())", "rfe_ss_" + n, bar, bar, "rfe_t_" + bar);
        jdbc.update("INSERT INTO finance_payment_intents(id,business_order_type,business_order_id,amount_cent,currency,channel,status,created_at,updated_at)"
                + " VALUES(?,'bar_scan_order',?,?,'CNY',?,'paid',now(),now())", "rfe_pi_" + n, "rfe_sp_" + n, cent, channel);
        jdbc.update("INSERT INTO bar_scan_order_payments(id,bar_id,merchant_id,table_id,session_id,items,amount_cent,payment_intent_id,status,bar_order_id,"
                + "created_terminal,created_at,updated_at,paid_at) VALUES(?,?,?,?,?,'[]'::jsonb,?,?,'paid',?,'miniapp',now(),now(),?)", "rfe_sp_" + n, bar, bar,
                "rfe_t_" + bar, "rfe_ss_" + n, cent, "rfe_pi_" + n, "rfe_o_" + n, at(at));
        settle(bill, "aggregate_pay", cent, at, null);
    }

    private void deposit(String bar, String channel, long cent, String paidAt, String settlement, String settledAt) {
        jdbc.update("INSERT INTO bar_reservations (id, bar_id, merchant_id, table_id, reserved_at, guest_count, deposit_amount_cent, deposit_status,"
                + " deposit_channel, deposit_paid_at, deposit_settlement, deposit_settled_at, order_source, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, now(), 2, ?, 'paid', ?, ?, ?, ?, 'customer', 'reserved', now(), now())", "rfe_r_" + ++seq + "_" + s, bar, bar,
                "rfe_t_" + bar, cent, channel, at(paidAt), settlement, settledAt == null ? null : at(settledAt));
    }

    private void onAccountCollected(String bar, String method, long cent, String at) {
        String bill = bill(bar, "receivable");
        jdbc.update("UPDATE bar_bills SET subtotal_amount_cent = ?, payable_amount_cent = ? WHERE id = ?", cent, cent, bill);
        String item = "rfe_ar_" + ++seq + "_" + s;
        arItem(item, "receivable", bar, "bar_bill", bill, cent, 0, OCT);
        pay(item, method, cent, at);
    }

    private String serviceOrder(String bar, long cent, String paidAt, String cancelledAt) {
        String id = "rfe_so_" + ++seq + "_" + s;
        jdbc.update("INSERT INTO service_orders (id, catalog_item_id, item_name, price_cent, bar_id, performer_user_id, status, paid_at, updated_at)"
                + " VALUES (?, 'rfe_cat', '点舞', ?, ?, 'usr_rfe_dancer', ?, ?, ?)", id, cent, bar,
                cancelledAt == null ? "paid" : "cancelled", at(paidAt), at(cancelledAt == null ? paidAt : cancelledAt));
        return id;
    }

    /** 服务点单取消时登记的原路退款；succeededAt 是财务核实退成的时刻。 */
    private void refundServiceOrder(String order, long cent, String status, String succeededAt) {
        jdbc.update("INSERT INTO finance_refunds (id, target_id, refund_amount_cent, refund_channel, refund_direction, reason, status, project_id,"
                + " source_type, requested_by, created_at, updated_at, succeeded_at) VALUES (?, ?, ?, 'aggregate_pay', 'original', '客人临时离场', ?, ?,"
                + " 'service_order', 'usr_rfe_clerk', now(), now(), ?)", "rfe_rf_" + ++seq + "_" + s, order, cent, status, project,
                succeededAt == null ? null : at(succeededAt));
    }

    /** 登记退款并挂应付，paidAt 不为空时由财务付清；返回应付单编号（rfe_ap_＋退款编号）。 */
    private String refund(String bill, long cent, String registeredAt, String paidAt) {
        String id = ++seq + "_" + s;
        String bar = jdbc.queryForObject("SELECT merchant_id FROM bar_bills WHERE id = ?", String.class, bill);
        arItem("rfe_ap_" + id, "payable", bar, "refund", id, cent, 0, NOV);
        adjustment(id, bill, "refund", cent, "rfe-refund-" + id, "rfe_ap_" + id, registeredAt);
        if (paidAt != null) {
            pay("rfe_ap_" + id, cent, paidAt);
        }
        return "rfe_ap_" + id;
    }

    /** 主管驳回退品：追回调整挂对本店的应收（同 BarOrderService 驳回时的落库），返回应收单编号。 */
    private String rejectReturn(String bill, String refundId, long cent, String at) {
        String bar = jdbc.queryForObject("SELECT merchant_id FROM bar_bills WHERE id = ?", String.class, bill);
        String order = jdbc.queryForObject("SELECT order_id FROM bar_bills WHERE id = ?", String.class, bill);
        String n = ++seq + "_" + s;
        jdbc.update("INSERT INTO bar_products(id,bar_id,merchant_id,product_name,product_type,price_cent,status,created_at,updated_at)"
                + " VALUES(?,?,?,'果盘','snack',10000,'active',now(),now())", "rfe_p_" + n, bar, bar);
        jdbc.update("INSERT INTO bar_order_items(id,order_id,product_id,product_name,quantity,unit_price_cent,amount_cent,delivery_status,created_at,updated_at)"
                + " VALUES(?,?,?,'果盘',1,?,?,'delivered',now(),now())", "rfe_i_" + n, order, "rfe_p_" + n, cent, cent);
        jdbc.update("INSERT INTO bar_order_item_voids(id,order_item_id,order_id,bar_id,merchant_id,void_type,quantity,amount_cent,was_delivered,bill_id,"
                + "bill_adjustment_id,reason,requested_by_user_id,status,reviewed_by_user_id,reviewed_at,idempotency_key,created_at)"
                + " VALUES(?,?,?,?,?,'return',1,?,true,?,?,'客人退品','usr_rfe_w','rejected','usr_rfe_m',?,?,?)", "rfe_v_" + n, "rfe_i_" + n, order, bar, bar,
                cent, bill, refundId, at(at), "rfe-void-" + n, at(at));
        arItem("rfe_ow_" + n, "receivable", bar, "refund", n, cent, 0, NOV);
        adjustment(n, bill, "refund_reversal", cent, "rfe-void-" + n + ":void_reject", "rfe_ow_" + n, at);
        return "rfe_ow_" + n;
    }

    private void adjustment(String id, String bill, String type, long cent, String key, String item, String at) {
        jdbc.update("INSERT INTO bar_bill_adjustments(id,bill_id,adjustment_type,amount_cent,before_payable_amount_cent,after_payable_amount_cent,reason,"
                + "requested_by_user_id,approval_required,status,idempotency_key,ar_ap_item_id,created_at,refunded_at)"
                + " VALUES(?,?,?,?,0,0,'客人退品','usr_rfe_w',TRUE,'applied',?,?,?,?)", id, bill, type, cent, key, item, at(at), at(at));
    }

    private void arItem(String id, String direction, String bar, String sourceType, String sourceId, long cent, long paid, String period) {
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, merchant_id, project_id, source_type, source_id, amount_cent,"
                + " paid_amount_cent, unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'CNY', DATE '2026-11-30', ?, 'open', now(), now())", id, "NO-" + id, direction, bar, bar, project,
                sourceType, sourceId, cent, paid, cent - paid, period);
    }

    private void pay(String item, long cent, String at) {
        pay(item, "bank_transfer", cent, at);
    }

    private void pay(String item, String method, long cent, String at) {
        jdbc.update("INSERT INTO ar_ap_payments (id, ar_ap_item_id, amount_cent, payment_method, payment_time, created_at) VALUES (?, ?, ?, ?, ?, now())",
                "rfe_pay_" + ++seq + "_" + s, item, cent, method, at(at));
        jdbc.update("UPDATE ar_ap_items SET paid_amount_cent = paid_amount_cent + ?, unpaid_amount_cent = unpaid_amount_cent - ?, status = 'paid' WHERE id = ?",
                cent, cent, item);
    }

    /** 一家公司及它在本综合体的收入归属。 */
    private String company(String tag, String role, String... streams) {
        String id = "rfe_co_" + tag + "_" + s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at) VALUES (?, ?, ?, 'active', now(), now())",
                id, "通路费公司" + s + tag, role);
        for (String stream : streams) {
            jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status, updated_by,"
                    + " updated_at) VALUES (?, ?, ?, ?, 'entity', 'active', 'tester', now())", "rfe_rsa_" + tag + stream.length() + "_" + s, project, stream, id);
        }
        return id;
    }

    private void settlementConfirmed(String period) {
        YearMonth month = YearMonth.parse(period);
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed')",
                "sb_rfe_" + period + "_" + s, project, month.atDay(1), month.atEndOfMonth());
    }

    /** 财务查这家公司该月成本里的渠道费（没有这一项为 0）。 */
    private long channelFee(String company, String period) throws Exception {
        JsonNode data = json.readTree(mockMvc.perform(get("/api/v1/finance/entity-taxes/profits").param("business_entity_id", company)
                        .param("start_month", period).param("end_month", period).with(finance))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
        for (JsonNode cost : data.path("cost_items")) {
            if ("channel_fee".equals(cost.path("cost_type").asText())) {
                return cost.path("amount_cent").asLong();
            }
        }
        return 0;
    }

    private String ledger(String direction, String counterparty, String merchant, String projectId, String sourceType, long cent, String origin) {
        return ledger(direction, counterparty, merchant, projectId, sourceType, "rfe_src_" + (seq + 1) + "_" + s, cent, 0, origin);
    }

    /** 台账一行：往来方、挂账商户、项目与承接的原行由调用方给；返回台账编号。 */
    private String ledger(String direction, String counterparty, String merchant, String projectId, String sourceType, String sourceId, long cent,
            long paid, String origin) {
        String id = "rfe_lg_" + ++seq + "_" + s;
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, merchant_id, project_id, source_type, source_id, amount_cent,"
                + " paid_amount_cent, unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, origin_item_id)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'CNY', DATE '2026-11-30', ?, 'open', now(), now(), ?)", id, "NO-" + id, direction, counterparty,
                merchant, projectId, sourceType, sourceId, cent, paid, cent - paid, NOV, origin);
        return id;
    }

    /** 门店要货（supply）或借调买断（lending）的单据与签收后那笔应付，返回应付编号。 */
    private String transfer(String type, String from, String to, long cent) {
        String order = "rfe_to_" + ++seq + "_" + s;
        boolean supply = "supply".equals(type);
        jdbc.update("INSERT INTO inventory_transfer_orders (id, transfer_type, lending_mode, from_owner_type, from_owner_id, to_owner_type, to_owner_id,"
                + " status, project_id) VALUES (?, ?, ?, ?, ?, 'merchant', ?, 'completed', ?)", order, type, supply ? null : "purchase",
                supply ? "supply_entity" : "merchant", from, to, project);
        String item = ledger("payable", from, to, project, "inventory_transfer", order, cent, 0, null);
        jdbc.update("INSERT INTO ar_ap_item_sources (id, ar_ap_item_id, source_type, source_id, amount_cent, created_at)"
                + " VALUES (?, ?, 'inventory_transfer', ?, ?, now())", "src_" + item, item, order, cent);
        return item;
    }

    private void refundPayment(String payment, long cent, String succeededAt) {
        jdbc.update("INSERT INTO finance_refunds (id, target_id, refund_amount_cent, refund_channel, refund_direction, reason, status, project_id,"
                + " source_type, requested_by, created_at, updated_at, succeeded_at) VALUES (?, ?, ?, 'pos', 'original', '多收退回', 'success', ?,"
                + " 'ar_ap_payment', 'usr_rfe_w', now(), now(), ?)", "rfe_rf_" + ++seq + "_" + s, payment, cent, project, at(succeededAt));
    }

    /** 当班短款已按该方式补足、复核平账。 */
    private void shortage(String bar, String method, long cent, String resolvedAt) {
        jdbc.update("INSERT INTO bar_shifts (id, project_id, merchant_id, bar_id, cashier_user_id, status, opened_at, closed_at, declared_cash_cent,"
                + " cash_diff_cent, needs_review, opened_by_user_id, closed_by_user_id, created_at, updated_at, resolved_by_user_id, resolved_at,"
                + " shortage_repaid_cent, shortage_repay_method, shortage_evidence_attachment_ids) VALUES (?, ?, ?, ?, 'usr_rfe_cashier', 'closed', ?, ?, 0, ?,"
                + " TRUE, 'usr_rfe_cashier', 'usr_rfe_cashier', now(), now(), 'usr_rfe_m', ?, ?, ?, '[\"att_rfe\"]'::jsonb)", "rfe_sh_" + ++seq + "_" + s, project,
                bar, bar, at(resolvedAt), at(resolvedAt), -cent, at(resolvedAt), cent, method);
    }

    /** 客人在本综合体的通用卡，微信充 5000 元一批（固化当时 0.38% 那版费率）；返回客人编号。 */
    private String card() {
        String customer = "rfe_cus_" + s;
        Timestamp paid = at("2026-10-01T12:00");
        customers.saveCustomer(new CustomerRecord(customer, "100" + s, "100****", "active", null, null, paid.toInstant(), paid.toInstant()));
        String account = "rfe_acc_" + s;
        customers.saveStoredValueAccount(new CustomerStoredValueAccountRecord(account, customer, project, null, 500_000, "active", paid.toInstant(),
                paid.toInstant(), null, 500_000, 0));
        String topup = "rfe_tp_" + s;
        jdbc.update("INSERT INTO customer_stored_value_transactions (id, account_id, customer_id, txn_type, amount_cent, balance_after_cent, reason,"
                + " idempotency_key, created_at, principal_cent, bonus_cent) VALUES (?, ?, ?, 'topup', 500000, 500000, '通用卡充值', ?, ?, 500000, 0)",
                topup, account, customer, topup, paid);
        jdbc.update("INSERT INTO stored_value_topup_batches (id, account_id, customer_id, project_id, payment_channel, fee_bps, fee_config_id,"
                + " fee_config_version, principal_cent, remaining_principal_cent, paid_at) VALUES (?, ?, ?, ?, 'wechat', 38, ?, 1, 500000, 500000, ?)",
                topup, account, customer, project, rateId("wx"), paid);
        return customer;
    }

    /** 通用卡付账单：扣卡走真实服务，流水键对应这笔结账流水（同真实收银）；返回消费流水编号。 */
    private String cardPay(String customer, String bill, long cent, String at) {
        settle(bill, "stored_value", cent, at);
        return cardTime(cards.consumeInternal(customer, project, null, cent, "酒吧结账", "barsv_rfe_" + seq + "_" + s).id(), at);
    }

    private String cardTime(String txn, String at) {
        AppendOnlyTestBypass.updateOnTable(jdbc, "customer_stored_value_transactions", "trg_append_only_ud",
                "UPDATE customer_stored_value_transactions SET created_at = ? WHERE id = ?", at(at), txn);
        return txn;
    }

    /** 该店该月出了已批准的正式分红单（费用台账关账）。 */
    private void close(String bar, String period) {
        YearMonth month = YearMonth.parse(period);
        jdbc.update("INSERT INTO dividend_statements (id, merchant_id, plan_id, kind, period_label, period_start, period_end,"
                + " principal_user_id, platform_share_bps, tax_rate_bps, revenue_domains, include_inventory_cost, expense_types,"
                + " revenue_cent, cost_cent, expense_cent, net_profit_cent, distributable_cent, platform_share_cent, principal_gross_cent,"
                + " tax_cent, principal_net_cent, status) VALUES (?, ?, ?, 'official', ?, ?, ?,"
                + " 'usr_rfe_principal', 6000, 2000, 'bar', TRUE, 'other', 0, 0, 0, 0, 0, 0, 0, 0, 0, 'approved')",
                "rfe_ds_" + ++seq + "_" + s, bar, "divp_" + bar, period, month.atDay(1), month.atEndOfMonth());
    }

    /** 反结时收款冲正与留存走真实方法（包内方法，取代理背后的本体）。 */
    private void reopen(String bill, long refunded) {
        ReflectionTestUtils.invokeMethod(AopTestUtils.<BarBillingService>getUltimateTargetObject(billing), "reverseUnrefundedCollections", bill, refunded);
        jdbc.update("UPDATE bar_bills SET paid_amount_cent = 0, payable_amount_cent = 0, subtotal_amount_cent = 0 WHERE id = ?", bill);
    }

    /** 10 月先后收两笔、11 月退一次并付清的酒吧。 */
    private String twoCollections(String tag, String first, long firstCent, String second, long secondCent, long refundCent) {
        String bar = bar(tag);
        String bill = bill(bar, "settled");
        settle(bill, first, firstCent, "2026-10-05T20:00");
        settle(bill, second, secondCent, "2026-10-05T21:00");
        refund(bill, refundCent, "2026-11-03T20:00", "2026-11-04T15:00");
        return bar;
    }

    private void monthReady(String... bars) {
        YearMonth month = YearMonth.parse(OCT);
        for (String bar : bars) {
            markRangeFinal(jdbc, "bar", bar, month.atDay(1), month.atEndOfMonth());
        }
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed')",
                "sb_rfe_" + s, project, month.atDay(1), month.atEndOfMonth());
    }

    private static Timestamp at(String local) {
        return Timestamp.from(LocalDateTime.parse(local).atZone(ZoneId.of("Asia/Shanghai")).toInstant());
    }

    /** 财务点「自动挂接」。 */
    private JsonNode sync(String period) throws Exception {
        return send("/api/v1/finance/merchant-expenses/sync-auto", Map.of("idempotency_key", "rfe-sync-" + ++seq + "-" + s, "period", period));
    }

    private JsonNode compute(String bar, String kind, String period) throws Exception {
        return send("/api/v1/finance/dividends/statements/compute", Map.of("idempotency_key", "rfe-div-" + ++seq + "-" + s, "period_label", period,
                "kind", kind, "merchant_id", bar));
    }

    private JsonNode send(String url, Map<String, Object> body) throws Exception {
        return json.readTree(mockMvc.perform(post(url).with(finance).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    private static long netProfit(JsonNode computed) {
        assertThat(computed.path("computed")).as(computed.toString()).hasSize(1);
        return computed.path("computed").get(0).path("net_profit_cent").asLong();
    }

    /** 本店某月的自动通路费行：「费率标记:金额」。 */
    private List<String> fees(String bar, String period) {
        return jdbc.query("SELECT source_ref, amount_cent FROM merchant_expense_entries WHERE merchant_id = ? AND period = ? AND source = 'auto_route_fee'"
                + " AND expense_type = 'other'", (rs, i) -> rs.getString(1).replaceAll("^[0-9a-f]{32}_rfe_(.+?)_" + s + "_[0-9]+$", "$1") + ":" + rs.getLong(2),
                bar, period);
    }
}
