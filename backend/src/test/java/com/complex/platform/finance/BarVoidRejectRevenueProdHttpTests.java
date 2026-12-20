package com.complex.platform.finance;

// 文件版本：V0.03

import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.analytics.AnalyticsRepository;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.crypto.BlindIndex;
import com.complex.platform.customer.CustomerRecord;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.customer.CustomerStoredValueAccountRecord;
import com.complex.platform.support.AppendOnlyTestBypass;
import com.complex.platform.support.EntityTaxFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.ZoneId;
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
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DQ 段第 717 条 717-R1（ENUM:257「减去当期已成功的退款金额」「在退款发生的当期生成冲正，不回改历史月份」；BSM:1347「减去当期已成功的退款金额」；
 * 追-180「补按当月档」）：已结账单退品的退款分项就是该明细商品；退品被驳回、钱追回的，分红、主体收入与看板在追回当期把退款加回，抽成同期并回原单、
 * 跨期按追回当月档补收；原退款还没付给客人就被驳回的，两边都不计。
 *
 * <p>prod 档：店员（申请人）、同店另一账号（驳回人）、财务与出抽成账单的平台管理员都走真实网页登录（浏览器设备编号 Cookie，WebLoginFixture）。店员在网页收银
 * 下单、出账、按通用卡（只充本金、不带赠送）或现金结清，经退菜退酒端点退一件未出品的明细（先过上一级主管复核，复核单批准为夹具直改；未出品一律即时生效、
 * 退款当场回卡），驳回人经退品审批端点驳回；
 * 财务出正式分红单、查主体收入成本利润、在合同工作台逐月排租金，平台管理员出营业额抽成账单，都经真实接口与真实授权链（蛇形键）。账单不带服务费与小费（带的会被报酬月结闸拦，
 * 已登记第 719 条）。商品、台位、通用卡与充值、分红方案、抽成规则、税费登记、各月已确认的分账单与五类最终标记为夹具直插；看板取数直调看板仓储（与看板汇总
 * 作业同一取数）。落月按系统实际落账时点换算，跨月组按原先后把结账、退款与储值流水回拨到上一营业月，不随运行时刻变红。夹具随测试事务回滚。</p>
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
class BarVoidRejectRevenueProdHttpTests {

    private static final long SALE = 30_000L;
    private static final long VOID = 10_000L;
    private static final long CARD = 50_000L;
    private static final ZoneId BEIJING = ZoneId.of("Asia/Shanghai");

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private BusinessDayResolver days;
    @Autowired private CustomerRepository customers;
    @Autowired private BlindIndex blindIndex;
    @Autowired private AnalyticsRepository analytics;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "bvr_prj_" + s;
    private final String space = "bvr_space_" + s;
    private final String bar = "bvr_bar_" + s;
    private final String entity = "bvr_be_" + s;
    private final String table = "bvr_table_" + s;
    private final String kept = "bvr_prod_kept_" + s;
    private final String returned = "bvr_prod_ret_" + s;
    private final String rule = "bvr_rule_" + s;
    private final String account = "bvr_svacc_" + s;
    private final String phone = "1990000" + String.format("%04d", Math.floorMod(s.hashCode(), 10_000));
    private final String applicantId = "usr_bvr_app_" + s;
    private RequestPostProcessor applicant;
    private RequestPostProcessor reviewer;
    private RequestPostProcessor finance;
    private RequestPostProcessor platformAdmin;
    private int otp;

    private com.complex.platform.support.AdmissionReviewFixture admission;

    @org.springframework.test.context.transaction.AfterTransaction
    void clearReportingLines() {
        if (admission != null) admission.clean();
    }

    @BeforeEach
    void seed() throws Exception {
        MerchantFeeScheduleFixture.seed(jdbc, project);
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','退品驳回综合体','active',now(),now())", project);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", entity, "退品驳回酒吧公司" + s);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, business_entity_id, cooperation_form, created_at, updated_at)"
                + " VALUES (?, '星空酒吧', 'bar', 'active', ?, ?, 'lease', now(), now())", bar, project, entity);
        jdbc.update("INSERT INTO spaces (id, project_id, space_name, space_type, status, created_at, updated_at)"
                + " VALUES (?, ?, '星空酒吧吧台区', 'shop', 'active', now(), now())", space, project);
        jdbc.update("INSERT INTO bar_tables (id, bar_id, merchant_id, table_code, table_name, table_type, capacity, allowed_pass_free_guest_count,"
                + " min_consumption_cent, currency, status, created_at, updated_at, space_id)"
                + " VALUES (?, ?, ?, ?, '吧台位', 'bar_counter', 4, 0, 0, 'CNY', 'active', now(), now(), ?)", table, bar, bar, "BVR-" + s, space);
        product(kept, "精酿啤酒塔", SALE - VOID);
        product(returned, "鸡尾酒拼盘", VOID);
        // 抽成规则：本酒吧 10%、无保底，已生效。
        jdbc.update("INSERT INTO turnover_rent_rules (id, contract_id, merchant_id, rule_name, rate_bps, min_amount_cent, effective_from, effective_to,"
                + " status, is_draft) VALUES (?, ?, ?, '退品驳回回归抽成规则', 1000, 0, DATE '2020-01-01', NULL, 'active', FALSE)",
                rule, "bvr_contract_" + s, bar);
        // 月度分红方案（已生效），收入域酒吧；经营主体各月税费登记已生效（第十八批裁决 42）。
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, platform_share_bps, period_type, revenue_domains,"
                + " include_inventory_cost, status, payout_pay_slot, effective_from, reason, period_min_months, period_max_months, principal_type,"
                + " arrears_offset_enabled, platform_share_min_bps, platform_share_max_bps) VALUES (?, ?, 'usr_bvr_principal', 6000, 'monthly',"
                + " 'bar', TRUE, 'active', 1, DATE '2000-01-01', '工商登记持股比例', 1, 12, 'individual', FALSE, 5000, 9000)", "divp_bvr_" + s, bar);
        EntityTaxFixture.taxDeclaredForAllMonths(jdbc, bar);
        // 客人与本综合体通用卡：只充本金 500 元、不带赠送（2026-01-05 充值），退款即时回卡。
        Instant now = Instant.now();
        String customer = "cus_bvr_" + s;
        customers.saveCustomer(new CustomerRecord(customer, phone, "199****" + phone.substring(7), "active", null, null, now, now));
        customers.saveStoredValueAccount(new CustomerStoredValueAccountRecord(account, customer, project, null, CARD, "active", now, now,
                null, CARD, 0L));
        Timestamp topupAt = Timestamp.from(Instant.parse("2026-01-05T04:00:00Z"));
        String topup = "svtxn_bvr_" + s;
        jdbc.update("INSERT INTO customer_stored_value_transactions (id, account_id, customer_id, txn_type, amount_cent, balance_after_cent,"
                + " reason, idempotency_key, created_at, principal_cent, bonus_cent) VALUES (?, ?, ?, 'topup', ?, ?, '通用卡充值', ?, ?, ?, 0)",
                topup, account, customer, CARD, CARD, "bvr-topup-" + s, topupAt, CARD);
        jdbc.update("INSERT INTO stored_value_topup_batches (id, account_id, customer_id, project_id, payment_channel, fee_bps, principal_cent,"
                + " remaining_principal_cent, paid_at) VALUES (?, ?, ?, ?, 'wechat', 100, ?, ?, ?)", topup, account, customer, project, CARD, CARD, topupAt);
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        admission = new com.complex.platform.support.AdmissionReviewFixture(jdbc);
        applicant = admission.webApplicant(web, applicantId, "usr_bvr_mgr_" + s, project, bar,
                "bar.order.create", "finance.payment.register",
                "bar.order_item.void", "bar.bill.refund");
        // 第十八批第 24 条 24-R3（PGM:529）：退品审批由同店另一账号办理，申请人不得审批自己的申请。
        reviewer = web.staff("usr_bvr_rev_" + s, "staff", project, bar, "bar.order_item.void_decide");
        finance = web.staff("usr_bvr_fin_" + s, "staff", project, null, "finance.dividend.manage", "finance.dividend.view",
                "finance.entity_tax.view", "finance.ar_ap.manage");
        // 平台管理员出抽成账单（同 BarPlatformTurnoverRentJdbcTests、DividendBarExtraRevenueProdHttpTests）。
        platformAdmin = web.staff("usr_bvr_adm_" + s, "platform_admin", project, null, "finance.turnover_rent.bill");
    }

    /**
     * 退品退成当月减：通用卡结清 300 元的单，店员退一件未出品的 100 元明细（即时生效、当场回卡）。退款所在月：分红「酒吧已实际退成的商品分项」−100 元、
     * 经营收入 200 元；抽成按 200 元 × 10%＝20 元；主体收入「订台低消 / 二次消费 / 额外酒水」200 元；看板当日酒吧收入 300 元、酒吧退款 100 元。
     * 改前这笔退品没有退款分项：分红、抽成、主体收入 409「实际退款分项尚待核实」，看板退款漏成 0：断言红。
     */
    @Test
    void itemVoidRefundReducesRefundMonth() throws Exception {
        String bill = cardSettledBill("only");
        JsonNode voided = voidReturned(bill, "only");
        assertThat(cardBalance()).as("前置：退品款当场回卡").isEqualTo(CARD - SALE + VOID);
        Instant refundedAt = refundedAt(voided.path("bill_adjustment_id").asText());
        settledAt(bill, refundedAt);
        YearMonth month = barMonth(refundedAt);
        monthReady(month);

        LocalDate day = days.businessDate(null, bar, refundedAt);
        BigDecimal boardRevenue = analytics.sumBarRevenueCentsByMerchant(day, "bar").get(bar);
        BigDecimal boardRefund = analytics.sumBarRefundCentsByMerchant(day, "bar").get(bar);
        JsonNode statement = statement(month);
        long rent = rent(month);
        long income = revenue(profit(month), "catering");
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(amounts(statement, "revenue_bar")).as("分红酒吧整单收入").containsExactly(SALE);
            soft.assertThat(amounts(statement, "revenue_bar_refund")).as("分红退款行减退品款").containsExactly(-VOID);
            soft.assertThat(statement.path("statement").path("revenue_cent").asLong()).as("分红经营收入").isEqualTo(SALE - VOID);
            soft.assertThat(rent).as("抽成按减退品后的 200 元").isEqualTo((SALE - VOID) / 10);
            soft.assertThat(income).as("主体收入减退品款").isEqualTo(SALE - VOID);
            soft.assertThat(boardRevenue).as("看板酒吧收入").isEqualByComparingTo(BigDecimal.valueOf(SALE));
            soft.assertThat(boardRefund).as("看板酒吧退款含退品款").isEqualByComparingTo(BigDecimal.valueOf(VOID));
        });
    }

    /**
     * 同月驳回并回原单：退品后同月被驳回、卡上扣回。该月分红退款行 0、酒吧整单收入 300 元；抽成同期并回原单按 300 元 × 10%＝30 元；主体收入 300 元。
     * 改前分红、抽成、主体收入 409（退品没有退款分项）：断言红。
     */
    @Test
    void sameMonthRejectMergesBackIntoOriginalBill() throws Exception {
        String bill = cardSettledBill("same");
        JsonNode voided = voidReturned(bill, "same");
        reject(voided, "same");
        assertThat(cardBalance()).as("前置：驳回后卡上已扣回").isEqualTo(CARD - SALE);
        Instant rejectedAt = refundedAt(reversalOf(bill));
        settledAt(bill, rejectedAt);
        jdbc.update("UPDATE bar_bill_adjustments SET refunded_at = ? WHERE id = ?", Timestamp.from(rejectedAt), voided.path("bill_adjustment_id").asText());
        YearMonth month = barMonth(rejectedAt);
        monthReady(month);

        JsonNode statement = statement(month);
        long rent = rent(month);
        long income = revenue(profit(month), "catering");
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(amounts(statement, "revenue_bar")).as("分红酒吧整单收入恢复").containsExactly(SALE);
            soft.assertThat(amounts(statement, "revenue_bar_refund")).as("同月退款与追回相抵").containsExactly(0L);
            soft.assertThat(rent).as("抽成同期并回原单").isEqualTo(SALE / 10);
            soft.assertThat(income).as("主体收入整单恢复").isEqualTo(SALE);
        });
    }

    /**
     * 跨月驳回在追回当月加回：上月通用卡结清 300 元、上月退品 100 元（结账、退款与卡上充值、消费、回卡流水按原先后回拨到上一营业月），本月驳回、卡上扣回。
     * 财务在合同工作台逐月排租金（营业额抽成合同）。上月：抽成 200 元 × 10%＝20 元、逐笔快照净额 200 元，分红退款行 −100 元，主体收入 200 元（整单恢复、退款照计）；本月：抽成按本月档补收 100 元 × 10%＝10 元、
     * 没有营业额抽成冲正应付，分红退款行 +100 元，主体收入 +100 元。改前上月 409（退品没有退款分项）：断言红。
     */
    @Test
    void crossMonthRejectAddsBackInRejectMonth() throws Exception {
        String bill = cardSettledBill("cross");
        JsonNode voided = voidReturned(bill, "cross");
        reject(voided, "cross");
        YearMonth m1 = barMonth(refundedAt(reversalOf(bill)));
        YearMonth m0 = m1.minusMonths(1);
        Instant soldAt = m0.atDay(15).atTime(12, 0).atZone(BEIJING).toInstant();
        Instant voidedAt = soldAt.plusSeconds(3_600);
        settledAt(bill, soldAt);
        jdbc.update("UPDATE bar_bill_adjustments SET refunded_at = ?, created_at = ? WHERE id = ?",
                Timestamp.from(voidedAt), Timestamp.from(voidedAt), voided.path("bill_adjustment_id").asText());
        assertThat(AppendOnlyTestBypass.updateOnTable(jdbc, "customer_stored_value_transactions", "trg_append_only_ud",
                "UPDATE customer_stored_value_transactions SET created_at = ? WHERE account_id = ? AND txn_type = 'consume'",
                Timestamp.from(soldAt), account)).as("前置：上月储值消费").isEqualTo(1);
        assertThat(AppendOnlyTestBypass.updateOnTable(jdbc, "customer_stored_value_transactions", "trg_append_only_ud",
                "UPDATE customer_stored_value_transactions SET created_at = ? WHERE account_id = ? AND txn_type = 'consume_reversal' AND amount_cent > 0",
                Timestamp.from(voidedAt), account)).as("前置：上月退品回卡").isEqualTo(1);
        monthReady(m0);
        monthReady(m1);

        contract();
        Long rentBefore = periodRent(m0);
        Long snapshot = jdbc.queryForObject("SELECT net_amount_cent FROM turnover_rent_sale_snapshots WHERE source_kind = 'bar_bill' AND source_id = ?",
                Long.class, bill);
        Long rentAfter = periodRent(m1);
        int reversals = jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE source_type = 'turnover_rent_reversal' AND counterparty_id = ?",
                Integer.class, bar);
        JsonNode before = statement(m0);
        JsonNode after = statement(m1);
        long incomeBefore = revenue(profit(m0), "catering");
        long incomeAfter = revenue(profit(m1), "catering");
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(rentBefore).as("上月抽成按减退品后的 200 元").isEqualTo((SALE - VOID) / 10);
            soft.assertThat(snapshot).as("上月逐笔快照净额").isEqualTo(SALE - VOID);
            soft.assertThat(rentAfter).as("本月按本月档补收追回的 100 元").isEqualTo(VOID / 10);
            soft.assertThat(reversals).as("追回不挂营业额抽成冲正应付").isZero();
            soft.assertThat(amounts(before, "revenue_bar")).as("上月分红酒吧整单收入").containsExactly(SALE);
            soft.assertThat(amounts(before, "revenue_bar_refund")).as("上月分红退款行").containsExactly(-VOID);
            soft.assertThat(amounts(after, "revenue_bar_refund")).as("本月分红退款行加回追回").containsExactly(VOID);
            soft.assertThat(incomeBefore).as("上月主体收入整单恢复、退款照计").isEqualTo(SALE - VOID);
            soft.assertThat(incomeAfter).as("本月主体收入加回追回").isEqualTo(VOID);
        });
    }

    /**
     * 原退款还没付给客人就被驳回，两边都不计：现金结清 300 元的单退品挂出 100 元退款应付（未付），同月驳回挂出对冲应收（未收）。该月分红酒吧整单收入 300 元、
     * 退款行 0；抽成 30 元；主体收入 300 元。改前驳回后整单被当成未付清跳过：分红收入 0、抽成 0、主体收入 0，断言红。
     */
    @Test
    void unpaidRefundRejectedCountsNeither() throws Exception {
        String bill = bill("cash");
        settle(bill, "cash", Map.of("payment_channel", "cash"));
        JsonNode voided = voidReturned(bill, "cash");
        String refund = voided.path("bill_adjustment_id").asText();
        assertThat(jdbc.queryForObject("SELECT i.unpaid_amount_cent FROM bar_bill_adjustments a JOIN ar_ap_items i ON i.id = a.ar_ap_item_id"
                + " WHERE a.id = ?", Long.class, refund)).as("前置：退品款挂退款应付、未付").isEqualTo(VOID);
        reject(voided, "cash");
        String reversal = reversalOf(bill);
        assertThat(jdbc.queryForObject("SELECT i.direction || '|' || i.unpaid_amount_cent FROM bar_bill_adjustments a"
                + " JOIN ar_ap_items i ON i.id = a.ar_ap_item_id WHERE a.id = ?", String.class, reversal)).as("前置：驳回挂对冲应收、未收")
                .isEqualTo("receivable|" + VOID);
        Instant rejectedAt = refundedAt(reversal);
        settledAt(bill, rejectedAt);
        YearMonth month = barMonth(rejectedAt);
        monthReady(month);

        JsonNode statement = statement(month);
        long rent = rent(month);
        long income = revenue(profit(month), "catering");
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(amounts(statement, "revenue_bar")).as("分红酒吧整单收入").containsExactly(SALE);
            soft.assertThat(amounts(statement, "revenue_bar_refund")).as("没付的退款与没收的追回都不计").containsExactly(0L);
            soft.assertThat(rent).as("抽成按整单").isEqualTo(SALE / 10);
            soft.assertThat(income).as("主体收入按整单").isEqualTo(SALE);
        });
    }

    // ---------- 夹具 ----------

    private void product(String id, String name, long priceCent) {
        jdbc.update("INSERT INTO bar_products (id, bar_id, merchant_id, product_name, product_type, price_cent, currency, stock_location_id,"
                + " stock_deduction_required, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, 'beverage', ?, 'CNY', 'default', FALSE, 'active', now(), now())", id, bar, bar, name, priceCent);
    }

    /** 店员网页收银吧台位下单（200 元、100 元各一件，均未出品）并出账，返回账单 id。 */
    private String bill(String tag) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", "bvr-order-" + tag + "-" + s);
        body.put("bar_id", bar);
        body.put("table_id", table);
        body.put("items", List.of(Map.of("product_id", kept, "quantity", "1"), Map.of("product_id", returned, "quantity", "1")));
        String order = call(post("/api/v1/bar/orders").with(applicant), body).path("id").asText();
        return call(post("/api/v1/bar/orders/" + order + "/bill").with(applicant), Map.of("idempotency_key", "bvr-bill-" + tag + "-" + s))
                .path("id").asText();
    }

    /** 店员结账（同后台真实请求形状）。 */
    private void settle(String bill, String tag, Map<String, Object> channel) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(channel);
        body.put("idempotency_key", "bvr-settle-" + tag + "-" + s);
        body.put("payment_id", "bvr-pay-" + tag + "-" + s);
        body.put("settlement_amount_cent", SALE);
        call(post("/api/v1/bar/bills/" + bill + "/settle").with(applicant), body);
    }

    /**
     * 下单出账后客人报手机号与验证码、指定通用卡结清。prod 档储值付款按平台发码核验：先照发码留存的形状落一条已发出、未用的码（库里只存手机号与「编号:验证码」
     * 盲索引，明文同请求里的 000000）。
     */
    private String cardSettledBill(String tag) throws Exception {
        String bill = bill(tag);
        String id = "otp_bvr_" + (++otp) + "_" + s;
        jdbc.update("INSERT INTO customer_otp_codes (id, phone_index, scene, code_hash, expires_at, send_status, created_at)"
                + " VALUES (?, ?, 'customer.stored_value.consume', ?, now() + interval '5 minutes', 'sent', now())",
                id, blindIndex.hash(phone), blindIndex.hash(id + ":000000"));
        settle(bill, tag, Map.of("payment_channel", "stored_value", "stored_value_card", "general", "phone", phone, "sms_code", "000000"));
        assertThat(cardBalance()).as("前置：通用卡扣 300 元").isEqualTo(CARD - SALE);
        return bill;
    }

    /** 店员经退菜退酒端点退那件未出品的 100 元明细（带账单号）；前置断言即时生效且记了账单调整。返回退品申请。 */
    private JsonNode voidReturned(String bill, String tag) throws Exception {
        String order = jdbc.queryForObject("SELECT order_id FROM bar_bills WHERE id = ?", String.class, bill);
        String item = jdbc.queryForObject("SELECT id FROM bar_order_items WHERE order_id = ? AND product_id = ?", String.class, order, returned);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", "bvr-void-" + tag + "-" + s);
        body.put("order_item_id", item);
        body.put("reason", "客人退掉未上的酒");
        body.put("return_to_stock", false);
        body.put("bill_id", bill);
        body.put("evidence_attachment_ids", List.of());
        // 退品先经上一级主管复核（准入策略 bar.order_item_void）：首次提交 409 建复核单，批准后原样再提交（同 BarPlatformTurnoverRentJdbcTests 的退款）。
        String first = mockMvc.perform(post("/api/v1/bar/orders/" + order + "/void-item").with(applicant).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body))).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(json.readTree(first).path("detail_code").asText()).as(first).isEqualTo("ADMISSION_BLOCKED");
        assertThat(jdbc.update("UPDATE supervisor_review_decisions SET review_status = 'approved', decision = 'approved', reviewer_level = 3"
                + " WHERE action_type = 'bar.order_item_void' AND initiated_by = ? AND review_status = 'pending_review'", applicantId))
                .as("前置：主管批准退品复核单").isEqualTo(1);
        JsonNode voided = call(post("/api/v1/bar/orders/" + order + "/void-item").with(applicant), body);
        assertThat(voided.path("approval_mode").asText()).as("前置：未出品退品即时生效").isEqualTo("immediate");
        assertThat(voided.path("bill_adjustment_id").asText()).as("前置：记了账单调整").isNotBlank();
        return voided;
    }

    /** 驳回人经退品审批端点驳回。 */
    private void reject(JsonNode voided, String tag) throws Exception {
        call(post("/api/v1/bar/order-item-voids/" + voided.path("id").asText() + "/decision").with(reviewer),
                Map.of("idempotency_key", "bvr-reject-" + tag + "-" + s, "decision", "rejected", "reason", "已出品核实，不予退品"));
    }

    private String reversalOf(String bill) {
        return jdbc.queryForObject("SELECT id FROM bar_bill_adjustments WHERE bill_id = ? AND adjustment_type = 'refund_reversal'", String.class, bill);
    }

    private Instant refundedAt(String adjustment) {
        return jdbc.queryForObject("SELECT refunded_at FROM bar_bill_adjustments WHERE id = ?", Timestamp.class, adjustment).toInstant();
    }

    /** 结账时点（几秒前；恰跨营业月切点时对齐到最后一步所在时点）。 */
    private void settledAt(String bill, Instant at) {
        assertThat(jdbc.update("UPDATE bar_bill_settlements SET settled_at = ? WHERE bill_id = ?", Timestamp.from(at), bill)).isEqualTo(1);
    }

    private long cardBalance() {
        return jdbc.queryForObject("SELECT principal_cent + bonus_cent FROM customer_stored_value_accounts WHERE id = ?", Long.class, account);
    }

    private YearMonth barMonth(Instant at) {
        return YearMonth.from(days.businessDate(null, bar, at));
    }

    /** 该月本吧整月五类标最终，另补一张该月已确认的空票务分账单（主体收入要求当月分账已确认）。 */
    private void monthReady(YearMonth month) {
        markRangeFinal(jdbc, "bar", bar, month.atDay(1), month.atEndOfMonth());
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed')",
                "sb_bvr_" + month + "_" + s, project, month.atDay(1), month.atEndOfMonth());
    }

    /** 财务出本吧该月正式分红单（真实请求，蛇形键）再查详情；有跳过即失败并带原因。返回详情 data。 */
    private JsonNode statement(YearMonth month) throws Exception {
        JsonNode data = call(post("/api/v1/finance/dividends/statements/compute").with(finance), Map.of("idempotency_key",
                "bvr-div-" + month + "-" + s, "period_label", month.toString(), "kind", "official", "merchant_id", bar));
        assertThat(data.path("computed")).as(data.toString()).hasSize(1);
        return call(get("/api/v1/finance/dividends/statements/" + data.path("computed").get(0).path("id").asText()).with(finance), null);
    }

    /** 分红单某类明细行的金额。 */
    private static List<Long> amounts(JsonNode statement, String type) {
        List<Long> out = new ArrayList<>();
        statement.path("lines").forEach(line -> {
            if (type.equals(line.path("line_type").asText())) {
                out.add(line.path("amount_cent").asLong());
            }
        });
        return out;
    }

    /** 平台管理员出本吧该月营业额抽成账单（真实请求），返回应收额。 */
    private long rent(YearMonth month) throws Exception {
        return call(post("/api/v1/finance/turnover-rent/bills").with(platformAdmin), Map.of("idempotency_key", "bvr-rent-" + month + "-" + s,
                "rule_id", rule, "period_start", month.atDay(1).toString(), "period_end", month.atEndOfMonth().toString(),
                "due_date", month.atEndOfMonth().plusDays(10).toString())).path("amount_cent").asLong();
    }

    /** 本吧合同（id 即抽成规则所挂合同）：只按营业额抽成收租、月租 0，长期生效。 */
    private void contract() {
        jdbc.update("""
                INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date,
                    lifecycle_status, project_id, rent_terms, created_at, updated_at)
                VALUES (?, ?, ?, ?, DATE '2020-01-01', DATE '2099-12-31', 'effective', ?, ?::jsonb, now(), now())""",
                "bvr_contract_" + s, bar, "bvr_subj_" + s, "bvr_subj_" + s, project, "{\"rentBillingMode\":\"turnover_only\",\"baseRentCent\":0}");
    }

    /** 财务在合同工作台「排租金AR」（ContractWorkbenchPage 发 {period}，adminClient 补 idempotency_key 并转蛇形），返回该月租金账单额。 */
    private Long periodRent(YearMonth month) throws Exception {
        call(post("/api/v1/contracts/bvr_contract_" + s + "/period-bills").with(finance),
                Map.of("period", month.toString(), "idempotency_key", "bvr-pb-" + month + "-" + s));
        return jdbc.queryForList("SELECT amount_cent FROM contract_rent_bills WHERE contract_id = ? AND period = ? AND fee_type = 'rent'",
                Long.class, "bvr_contract_" + s, month.toString()).stream().findFirst().orElse(null);
    }

    /** 财务查本吧经营主体该月「主体收入成本利润」（真实请求），返回 data。 */
    private JsonNode profit(YearMonth month) throws Exception {
        return call(get("/api/v1/finance/entity-taxes/profits").param("business_entity_id", entity).param("start_month", month.toString())
                .param("end_month", month.toString()).with(finance), null);
    }

    /** 收入分项里某收入类型的金额（没有这一项为 0）。 */
    private static long revenue(JsonNode profit, String incomeType) {
        for (JsonNode item : profit.path("revenue_items")) {
            if (incomeType.equals(item.path("income_type").asText())) {
                return item.path("amount_cent").asLong();
            }
        }
        return 0L;
    }

    /** 发真实请求（有请求体时按 JSON 蛇形键），断言 200（不是 200 时带回响应体），返回 data。 */
    private JsonNode call(MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
        }
        MockHttpServletResponse response = mockMvc.perform(request).andReturn().getResponse();
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(200);
        return json.readTree(text).path("data");
    }
}
