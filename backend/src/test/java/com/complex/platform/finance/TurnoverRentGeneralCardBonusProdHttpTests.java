package com.complex.platform.finance;

// 文件版本：V0.06

import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.analytics.AnalyticsRepository;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.crypto.BlindIndex;
import com.complex.platform.customer.CustomerRecord;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.customer.CustomerSessionRecord;
import com.complex.platform.customer.CustomerStoredValueAccountRecord;
import com.complex.platform.support.AppendOnlyTestBypass;
import com.complex.platform.support.EntityTaxFixture;
import com.complex.platform.support.PaymentConfirmationFixture;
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
 * 第十八批 DQ 段第 621 条 621-R2（看-11「赠送金额，我理解应该是反算成折扣的。」「这个应该是逐笔打折。退款的时候则即为本金先扣，剩余赠金。」；看十一报告「只从
 * 商品款里减、减到 0 为止，服务费和小费不受影响」；规矩 15「只影响酒吧抽成基数」；ENUM:86；ENUM:257「在退款发生的当期生成冲正，不回改历史月份」；追-180
 * 「补按当月档」）：酒吧营业额抽成基数对综合体通用卡付的款，按消费那一刻卡内本金与赠送金的占比逐笔折扣，整单折扣全从商品款里减、减到 0 为止；消费退款只把
 * 退回卡上的那部分按原比例冲回；退品被驳回、钱从卡上扣回的，折扣按原比例回加；卡关闭当期补回此前因赠送金少算的基数；分红与看板不折。
 *
 * <p>prod 档：店员、同店驳回人、财务、柜台退卡员与出抽成账单的平台管理员都走真实网页登录（浏览器设备编号 Cookie，WebLoginFixture）。店员在网页收银下单、出账、
 * 按通用卡（充 1000 元送 200 元，赠送占 1/6）或现金结清，经退菜退酒端点退未出品的明细（先过上一级主管复核，复核单批准为夹具直改；未出品一律即时生效、退款按
 * 收款倒序原路退），驳回人经退品审批端点驳回；店员反结同样先过主管复核；柜台退卡员经退卡端点一次退清本金并关卡；客人凭小程序会话经自助注销端点注销（不放弃
 * 余额，关卡同退卡）；财务登记退款应付付款、出正式分红单、在合同
 * 工作台逐月排租金，平台管理员出营业额抽成账单，都经真实接口与真实授权链（蛇形键）。商品、台位、通用卡与充值、小费分项、分红方案、抽成规则（单档 10%、无保底）、
 * 合同、税费登记、各月已确认的分账单与五类最终标记为夹具直插；看板取数直调看板仓储。落月按系统实际落账时点换算，跨月组按原先后把结账、退款与卡上消费、回卡
 * 流水回拨到上一营业月（关卡、驳回扣回留在本月），不随运行时刻变红。夹具随测试事务回滚。</p>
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
class TurnoverRentGeneralCardBonusProdHttpTests {

    private static final long PRINCIPAL = 100_000L;
    private static final long BONUS = 20_000L;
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
    private final String project = "gcb_prj_" + s;
    private final String space = "gcb_space_" + s;
    private final String bar = "gcb_bar_" + s;
    private final String entity = "gcb_be_" + s;
    private final String table = "gcb_table_" + s;
    private final String rule = "gcb_rule_" + s;
    private final String contract = "gcb_contract_" + s;
    private final String account = "gcb_svacc_" + s;
    private final String customer = "cus_gcb_" + s;
    private final String phone = "1990002" + String.format("%04d", Math.floorMod(s.hashCode(), 10_000));
    private final String applicantId = "usr_gcb_app_" + s;
    private RequestPostProcessor applicant;
    private RequestPostProcessor reviewer;
    private RequestPostProcessor finance;
    private RequestPostProcessor counter;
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
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','赠送金折扣综合体','active',now(),now())", project);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", entity, "赠送金折扣酒吧公司" + s);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, business_entity_id, cooperation_form, created_at, updated_at)"
                + " VALUES (?, '月光酒吧', 'bar', 'active', ?, ?, 'lease', now(), now())", bar, project, entity);
        jdbc.update("INSERT INTO spaces (id, project_id, space_name, space_type, status, created_at, updated_at)"
                + " VALUES (?, ?, '月光酒吧吧台区', 'shop', 'active', now(), now())", space, project);
        jdbc.update("INSERT INTO bar_tables (id, bar_id, merchant_id, table_code, table_name, table_type, capacity, allowed_pass_free_guest_count,"
                + " min_consumption_cent, currency, status, created_at, updated_at, space_id)"
                + " VALUES (?, ?, ?, ?, '吧台位', 'bar_counter', 4, 0, 0, 'CNY', 'active', now(), now(), ?)", table, bar, bar, "GCB-" + s, space);
        // 抽成规则：本酒吧单档 10%、无保底，已生效；合同只按营业额抽成收租、月租 0。
        jdbc.update("INSERT INTO turnover_rent_rules (id, contract_id, merchant_id, rule_name, rate_bps, min_amount_cent, effective_from, effective_to,"
                + " status, is_draft) VALUES (?, ?, ?, '赠送金折扣回归抽成规则', 1000, 0, DATE '2020-01-01', NULL, 'active', FALSE)", rule, contract, bar);
        jdbc.update("""
                INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date,
                    lifecycle_status, project_id, rent_terms, created_at, updated_at)
                VALUES (?, ?, ?, ?, DATE '2020-01-01', DATE '2099-12-31', 'effective', ?, ?::jsonb, now(), now())""",
                contract, bar, "gcb_subj_" + s, "gcb_subj_" + s, project, "{\"rentBillingMode\":\"turnover_only\",\"baseRentCent\":0}");
        // 月度分红方案（已生效），收入域酒吧；经营主体各月税费登记已生效（第十八批裁决 42）。
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, platform_share_bps, period_type, revenue_domains,"
                + " include_inventory_cost, status, payout_pay_slot, effective_from, reason, period_min_months, period_max_months, principal_type,"
                + " arrears_offset_enabled, platform_share_min_bps, platform_share_max_bps) VALUES (?, ?, 'usr_gcb_principal', 6000, 'monthly',"
                + " 'bar', TRUE, 'active', 1, DATE '2000-01-01', '工商登记持股比例', 1, 12, 'individual', FALSE, 5000, 9000)", "divp_gcb_" + s, bar);
        EntityTaxFixture.taxDeclaredForAllMonths(jdbc, bar);
        // 客人与本综合体通用卡：2026-01-05 充 1000 元、按当时赠送比例 20% 送 200 元（卡内本金 1000、赠送 200，赠送占 1/6）。
        Instant now = Instant.now();
        customers.saveCustomer(new CustomerRecord(customer, phone, "199****" + phone.substring(7), "active", null, null, now, now));
        customers.saveStoredValueAccount(new CustomerStoredValueAccountRecord(account, customer, project, null, PRINCIPAL + BONUS, "active", now, now,
                null, PRINCIPAL, BONUS));
        Timestamp topupAt = Timestamp.from(Instant.parse("2026-01-05T04:00:00Z"));
        String topup = "svtxn_gcb_" + s;
        jdbc.update("INSERT INTO customer_stored_value_transactions (id, account_id, customer_id, txn_type, amount_cent, balance_after_cent,"
                + " reason, idempotency_key, created_at, principal_cent, bonus_cent) VALUES (?, ?, ?, 'topup', ?, ?, '通用卡充值', ?, ?, ?, ?)",
                topup, account, customer, PRINCIPAL + BONUS, PRINCIPAL + BONUS, "gcb-topup-" + s, topupAt, PRINCIPAL, BONUS);
        jdbc.update("INSERT INTO stored_value_topup_batches (id, account_id, customer_id, project_id, payment_channel, fee_bps, principal_cent,"
                + " remaining_principal_cent, paid_at) VALUES (?, ?, ?, ?, 'wechat', 100, ?, ?, ?)", topup, account, customer, project, PRINCIPAL, PRINCIPAL,
                topupAt);
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        admission = new com.complex.platform.support.AdmissionReviewFixture(jdbc);
        applicant = admission.webApplicant(web, applicantId, "usr_gcb_mgr_" + s, project, bar,
                "bar.order.create", "finance.payment.register",
                "bar.order_item.void", "bar.bill.refund", "bar.bill.reopen");
        // 第十八批第 24 条 24-R3（PGM:529）：退品审批由同店另一账号办理，申请人不得审批自己的申请。
        reviewer = web.staff("usr_gcb_rev_" + s, "staff", project, bar, "bar.order_item.void_decide");
        finance = web.staff("usr_gcb_fin_" + s, "staff", project, null, "finance.dividend.manage", "finance.dividend.view",
                "finance.entity_tax.view", "finance.ar_ap.manage");
        // 项目侧柜台：退综合体通用卡（第十八批 AZ 段 278-R1：不挂商户的项目侧账号可办本项目通用卡）。
        counter = web.staff("usr_gcb_ctr_" + s, "staff", project, null, "customer.stored_value.refund");
        platformAdmin = web.staff("usr_gcb_adm_" + s, "platform_admin", project, null, "finance.turnover_rent.bill");
    }

    /**
     * 充 1000 送 200，依次花 300、500、400（全用通用卡）：按每次消费那一刻卡内赠送金占比折 50、83.33、66.67，抽成基数 250＋416.67＋333.33＝1000 元，
     * 抽成 100 元（改前按 1200 元抽 120 元，断言红）。分红酒吧整单收入与看板酒吧收入照旧按实收全额合计 1200 元（规矩 15「只影响酒吧抽成基数」）。
     */
    @Test
    void eachCardSpendIsDiscountedAtTheBonusShareOfThatMomentWhileDividendAndBoardStayFull() throws Exception {
        String b300 = bill("a", product("a", "精酿啤酒塔", 30_000L));
        cardSettle(b300, "a", 30_000L);
        String b500 = bill("b", product("b", "威士忌套餐", 50_000L));
        cardSettle(b500, "b", 50_000L);
        String b400 = bill("c", product("c", "果盘拼盘", 40_000L));
        cardSettle(b400, "c", 40_000L);
        assertThat(cardBalance()).as("前置：本金与赠送金都已花完").isZero();
        Instant at = settledAtOf(b400);
        settledAt(b300, at);
        settledAt(b500, at);
        YearMonth month = barMonth(at);
        monthReady(month);

        long rent = rent(month);
        JsonNode statement = statement(month);
        BigDecimal board = analytics.sumBarRevenueCentsByMerchant(days.businessDate(null, bar, at), "bar").get(bar);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(rent).as("抽成按折后 1000 元").isEqualTo(10_000L);
            soft.assertThat(amounts(statement, "revenue_bar")).as("分红酒吧整单收入不折").containsExactly(120_000L);
            soft.assertThat(statement.path("statement").path("revenue_cent").asLong()).as("分红经营收入不折").isEqualTo(120_000L);
            soft.assertThat(board).as("看板酒吧收入不折").isEqualByComparingTo(BigDecimal.valueOf(120_000L));
        });
    }

    /**
     * 整单折扣全从商品款里减（JDQ-23 按原文）：商品 100 元、小费 100 元一起刷通用卡 200 元，赠送占 1/6，折扣 33.33 元全压在商品上，抽成基数商品记 66.67 元，
     * 抽成 6.67 元；小费照付员工、不进基数（改前商品 100 元抽 10 元，断言红）。
     */
    @Test
    void wholeBillDiscountComesOutOfGoodsOnlyWhenTipIsPaidOnTheCard() throws Exception {
        String bill = bill("tip", product("tip", "香槟", 10_000L));
        tip(bill, 10_000L);
        cardSettle(bill, "tip", 20_000L);
        YearMonth month = barMonth(settledAtOf(bill));
        monthReady(month);

        assertThat(rent(month)).as("抽成基数商品记 66.67 元").isEqualTo(667L);
    }

    /**
     * 消费退款只把退回卡上的那部分折扣按当初比例冲回（JDQ-24）：一单 300 元先刷卡 240（折 40）、后补现金 60；店员退一件 120 元的明细，按「后收的先退」先退现金 60
     * （挂退款应付，财务付讫）、再退回卡 60，冲回折扣 10，基数 300−40−(120−10)＝150 元，抽成 15 元（改前按 300−120＝180 元抽 18 元，断言红）。
     */
    @Test
    void consumptionRefundTakesBackOnlyTheDiscountOfThePartReturnedToTheCard() throws Exception {
        String returned = product("mix_ret", "鸡尾酒拼盘", 12_000L);
        String bill = bill("mix", product("mix_kept", "精酿啤酒塔", 18_000L), returned);
        cardSettle(bill, "mix_card", 24_000L);
        settle(bill, "mix_cash", 6_000L, Map.of("payment_channel", "cash"));
        JsonNode voided = voidItem(bill, returned, "mix");
        assertThat(cardBalance()).as("前置：卡上退回 60 元").isEqualTo(PRINCIPAL + BONUS - 24_000L + 6_000L);
        String payable = jdbc.queryForObject("SELECT ar_ap_item_id FROM bar_bill_adjustments WHERE id = ?", String.class,
                voided.path("bill_adjustment_id").asText());
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM ar_ap_items WHERE id = ?", Long.class, payable)).as("前置：现金那 60 元挂退款应付")
                .isEqualTo(6_000L);
        Instant paidAt = Instant.now().minusSeconds(1);
        PaymentConfirmationFixture.approvedArAp(jdbc, payable);
        call(post("/api/v1/finance/ar-ap-items/" + payable + "/payments").with(applicant), Map.of("idempotency_key", "gcb-refund-pay-" + s,
                "amount_cent", 6_000L, "payment_method", "cash", "payment_time", paidAt.toString()));
        Instant refundedAt = refundedAt(voided.path("bill_adjustment_id").asText());
        Instant at = paidAt.isAfter(refundedAt) ? paidAt : refundedAt;
        settledAt(bill, at);
        YearMonth month = barMonth(at);
        monthReady(month);

        assertThat(rent(month)).as("抽成按 150 元").isEqualTo(1_500L);
    }

    /**
     * 退品驳回扣回的折扣按原比例回加（JDQ-30，与 717 联动）：上月刷卡 300 元（折 50），上月退一件 60 元回卡（冲回折扣 10）；本月驳回、卡上扣回。上月抽成按
     * 300−50−(60−10)＝200 元抽 20 元；本月按本月档补收 (60−10)＝50 元的抽成 5 元，不挂营业额抽成冲正应付（改前上月 24 元、本月 6 元，断言红）。
     */
    @Test
    void rejectedItemVoidAddsTheDiscountBackInTheRejectMonth() throws Exception {
        String returned = product("rej_ret", "小食拼盘", 6_000L);
        String bill = bill("rej", product("rej_kept", "精酿啤酒塔", 24_000L), returned);
        cardSettle(bill, "rej", 30_000L);
        JsonNode voided = voidItem(bill, returned, "rej");
        reject(voided, "rej");
        assertThat(cardBalance()).as("前置：驳回后卡上已扣回").isEqualTo(PRINCIPAL + BONUS - 30_000L);
        YearMonth m1 = barMonth(refundedAt(reversalOf(bill)));
        YearMonth m0 = m1.minusMonths(1);
        Instant soldAt = m0.atDay(15).atTime(12, 0).atZone(BEIJING).toInstant();
        Instant voidedAt = soldAt.plusSeconds(3_600);
        settledAt(bill, soldAt);
        jdbc.update("UPDATE bar_bill_adjustments SET refunded_at = ?, created_at = ? WHERE id = ?",
                Timestamp.from(voidedAt), Timestamp.from(voidedAt), voided.path("bill_adjustment_id").asText());
        backdateCardTxns("consume", "", soldAt, 1);
        backdateCardTxns("consume_reversal", " AND amount_cent > 0", voidedAt, 1);
        monthReady(m0);
        monthReady(m1);

        Long rentBefore = periodRent(m0);
        Long rentAfter = periodRent(m1);
        int reversals = reversals();
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(rentBefore).as("上月抽成按 200 元").isEqualTo(2_000L);
            soft.assertThat(rentAfter).as("本月按本月档补收 50 元的抽成").isEqualTo(500L);
            soft.assertThat(reversals).as("追回不挂营业额抽成冲正应付").isZero();
        });
    }

    /**
     * 第 1170 条：600 元的单拆出 200 元刷通用卡（折 33.33），其余 400 元付现金；退 500 元的酒，现金那张退 400、刷卡那张退 100，随后驳回。
     * 刷卡那张退品时冲回的折扣也要跟着加回来，抽成仍按 600−33.33＝566.67 元。
     */
    @Test
    void aRejectedReturnSpreadOverTwoBillsKeepsTheDiscountOfTheCardBill() throws Exception {
        jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'bar.bill.split_merge')", "role_" + applicantId);
        String returned = product("two_ret", "威士忌整瓶", 50_000L);
        String bill = bill("two", product("two_kept", "精酿啤酒塔", 10_000L), returned);
        String part = call(post("/api/v1/bar/bills/" + bill + "/split").with(applicant), Map.of("idempotency_key", "gcb-split-" + s,
                "split_amount_cent", 20_000, "reason", "客人分开付款")).path("generated_bill_id").asText();
        settle(bill, "two-cash", 40_000L, Map.of("payment_channel", "cash"));
        cardSettle(part, "two-card", 20_000L);
        JsonNode voided = voidItem(bill, returned, "two");
        assertThat(cardBalance()).as("刷卡那张退 100 元回卡").isEqualTo(PRINCIPAL + BONUS - 10_000L);
        reject(voided, "two");
        assertThat(cardBalance()).as("驳回后扣回").isEqualTo(PRINCIPAL + BONUS - 20_000L);
        YearMonth month = barMonth(settledAtOf(part));
        monthReady(month);

        assertThat(rent(month)).isEqualTo(5_667L);
    }

    /**
     * 卡关闭当期补回（JDQ-25、26，追-180「补按当月档」）：上月只花 800 元（折 133.33，实际一分赠送金都没用），本月柜台退卡一次退清本金 200 元并关卡、赠送金作废。
     * 上月抽成按 666.67 元抽 66.67 元；本月补回 133.33 元按本月档抽 13.33 元（改前上月 80 元、本月 0，断言红）。
     */
    @Test
    void cardClosureMakesUpTheUnusedBonusDiscountInTheClosingMonth() throws Exception {
        String bill = bill("close", product("close", "威士忌整瓶", 80_000L));
        cardSettle(bill, "close", 80_000L);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", "gcb-card-refund-" + s);
        body.put("project_id", project);
        body.put("amount_cent", PRINCIPAL - 80_000L);
        body.put("reason", "客人退卡");
        body.put("close_account", true);
        // 第十八批 EC 段第 637 条：退卡要客人的码；正式环境没配短信，客人用小程序取动态退卡码。
        String token = "cust_token_gcb_" + s;
        Instant now = Instant.now();
        customers.saveSession(new CustomerSessionRecord("sess_gcb_" + s, customer, token, "miniapp", now, now.plusSeconds(3600), "active"));
        body.put("verification_code", call(get("/api/v1/customer/stored-value/accounts/" + account + "/refund-code")
                .header("X-Terminal-Type", "miniapp").header("X-Customer-Token", token), null).path("code").asText());
        call(post("/api/v1/loyalty/stored-value/" + customer + "/refund").with(counter), body);
        assertThat(jdbc.queryForObject("SELECT status FROM customer_stored_value_accounts WHERE id = ?", String.class, account))
                .as("前置：卡已关闭").isEqualTo("closed");
        Instant closedAt = jdbc.queryForObject("SELECT created_at FROM customer_stored_value_transactions WHERE account_id = ? AND txn_type = 'refund'",
                Timestamp.class, account).toInstant();
        YearMonth m1 = barMonth(closedAt);
        YearMonth m0 = m1.minusMonths(1);
        Instant soldAt = m0.atDay(15).atTime(12, 0).atZone(BEIJING).toInstant();
        settledAt(bill, soldAt);
        backdateCardTxns("consume", "", soldAt, 1);
        monthReady(m0);
        monthReady(m1);

        Long rentBefore = periodRent(m0);
        Long rentAfter = periodRent(m1);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(rentBefore).as("上月抽成按 666.67 元").isEqualTo(6_667L);
            soft.assertThat(rentAfter).as("本月按本月档补收 133.33 元的抽成").isEqualTo(1_333L);
        });
    }

    /**
     * 折扣超过商品款的单（JDQ2-17）：商品 10 元、小费 100 元一起刷卡 110 元，折扣 18.33 元超过商品款，商品记 0、这单上月不收抽成，也不留逐笔快照；本月把这件
     * 10 元商品退回卡上，退的折扣 1.67 元仍不少于 0，商品净额停在 0，本月出账不 409、不出营业额抽成冲正（改前上月抽 1 元、留快照，本月冲回，断言红）。
     */
    @Test
    void discountBeyondGoodsBillsNothingAndALaterGoodsRefundIsNotReversed() throws Exception {
        String small = product("zero", "柠檬水", 1_000L);
        String bill = bill("zero", small);
        tip(bill, 10_000L);
        cardSettle(bill, "zero", 11_000L);
        JsonNode voided = voidItem(bill, small, "zero");
        assertThat(cardBalance()).as("前置：商品款退回卡上").isEqualTo(PRINCIPAL + BONUS - 11_000L + 1_000L);
        YearMonth m1 = barMonth(refundedAt(voided.path("bill_adjustment_id").asText()));
        YearMonth m0 = m1.minusMonths(1);
        Instant soldAt = m0.atDay(15).atTime(12, 0).atZone(BEIJING).toInstant();
        settledAt(bill, soldAt);
        backdateCardTxns("consume", "", soldAt, 1);
        monthReady(m0);
        monthReady(m1);

        Long rentBefore = periodRent(m0);
        int snapshots = jdbc.queryForObject("SELECT count(*) FROM turnover_rent_sale_snapshots WHERE source_kind = 'bar_bill' AND source_id = ?",
                Integer.class, bill);
        periodRent(m1);
        int reversals = reversals();
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(rentBefore == null ? 0L : rentBefore).as("上月商品记 0、不收抽成").isZero();
            soft.assertThat(snapshots).as("上月没有逐笔快照").isZero();
            soft.assertThat(reversals).as("本月退商品不冲抽成").isZero();
        });
    }

    /**
     * 回归（第十八批裁决 39、45）：刷卡付 300 元（折 50）后反结，储值收款整笔冲正回卡，改收现金 300 元：已冲正的储值收款不再带折扣，抽成按 300 元抽 30 元，
     * 逐笔快照净额 300 元（改前改后同值）。
     */
    @Test
    void reopenedCardBillCarriesNoDiscountOfTheReversedCollection() throws Exception {
        String bill = bill("reo", product("reo", "精酿啤酒塔", 30_000L));
        cardSettle(bill, "reo", 30_000L);
        admitted(post("/api/v1/bar/bills/" + bill + "/reopen").with(applicant),
                Map.of("idempotency_key", "gcb-reopen-" + s, "reason", "客人改付现金"), "bar.bill_reopen");
        assertThat(cardBalance()).as("前置：反结后储值整笔回卡").isEqualTo(PRINCIPAL + BONUS);
        settle(bill, "reo_cash", 30_000L, Map.of("payment_channel", "cash"));
        YearMonth month = barMonth(settledAtOf(bill));
        monthReady(month);

        long rent = rent(month);
        Long snapshot = jdbc.queryForObject("SELECT net_amount_cent FROM turnover_rent_sale_snapshots WHERE source_kind = 'bar_bill' AND source_id = ?",
                Long.class, bill);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(rent).as("抽成按 300 元").isEqualTo(3_000L);
            soft.assertThat(snapshot).as("逐笔快照净额").isEqualTo(30_000L);
        });
    }

    /**
     * 第十八批 FS 段第 723 条（ENUM:257「减去当期已成功的退款金额」；第十八批裁决 45）：刷卡付 300 元（折 50）后退一件 120 元回卡（冲回折扣 20）、再反结
     * （没退的 180 元回卡，被退款占用的 120 元留存）、改收现金 180 元，仍是付清单：基数 300−20−(120−20)＝180 元，抽成 18 元；分红收入 180 元
     * （改前整单被当成未付清，抽成报 TURNOVER_RENT_ZERO）。
     */
    @Test
    void refundedThenReopenedAndResettledBillStillCountsInTurnoverRentAndDividend() throws Exception {
        String returned = product("rrs_ret", "鸡尾酒拼盘", 12_000L);
        String bill = bill("rrs", product("rrs_kept", "精酿啤酒塔", 18_000L), returned);
        cardSettle(bill, "rrs", 30_000L);
        JsonNode voided = voidItem(bill, returned, "rrs");
        admitted(post("/api/v1/bar/bills/" + bill + "/reopen").with(applicant),
                Map.of("idempotency_key", "gcb-reopen-" + s, "reason", "客人改付现金"), "bar.bill_reopen");
        assertThat(cardBalance()).as("前置：退款与反结后储值整笔回卡").isEqualTo(PRINCIPAL + BONUS);
        settle(bill, "rrs_cash", 18_000L, Map.of("payment_channel", "cash"));
        Instant at = refundedAt(voided.path("bill_adjustment_id").asText());
        settledAt(bill, at);
        YearMonth month = barMonth(at);
        monthReady(month);

        assertThat(statement(month).path("statement").path("revenue_cent").asLong()).as("分红经营收入按退款后净额").isEqualTo(18_000L);
        assertThat(rent(month)).as("抽成按 180 元").isEqualTo(1_800L);
    }

    /**
     * 621-R2 设计用例 2（看-11「这个应该是逐笔打折」）：充 1000 送 200，同一张卡先花 1000 元（那一刻赠送占 1/6，折 166.67）、再花 200 元（剩余赠送仍占 1/6，
     * 折 33.33）：抽成基数 1000 元，抽成 100 元（不折时按 1200 元抽 120 元）。
     */
    @Test
    void largeThenSmallSpendAreEachDiscountedAtThatMoment() throws Exception {
        String big = bill("big", product("big", "威士忌整瓶", 100_000L));
        cardSettle(big, "big", 100_000L);
        String small = bill("small", product("small", "果盘", 20_000L));
        cardSettle(small, "small", 20_000L);
        assertThat(cardBalance()).as("前置：本金与赠送金都已花完").isZero();
        Instant at = settledAtOf(small);
        settledAt(big, at);
        YearMonth month = barMonth(at);
        monthReady(month);

        assertThat(rent(month)).as("抽成按折后 1000 元").isEqualTo(10_000L);
    }

    /**
     * 621-R2 设计用例 4（JDQ-25、26，追-180「补按当月档」）：上月只花 800 元（折 133.33）；本月客人凭小程序会话自助注销、不放弃余额，经
     * closeCardsOnAccountClosure 退清本金并关卡、赠送金作废。上月抽成按 666.67 元抽 66.67 元；本月补回 133.33 元按本月档抽 13.33 元（关卡不补回时本月 0：断言红）。
     */
    @Test
    void deregistrationClosesTheCardAndMakesUpInTheClosingMonth() throws Exception {
        String bill = bill("dereg", product("dereg", "威士忌整瓶", 80_000L));
        cardSettle(bill, "dereg", 80_000L);
        String token = "cust_token_gcb_" + s;
        Instant now = Instant.now();
        customers.saveSession(new CustomerSessionRecord("sess_gcb_" + s, customer, token, "miniapp", now, now.plusSeconds(3600), "active"));
        call(post("/api/v1/customer/deregister").header("X-Terminal-Type", "miniapp").header("X-Customer-Token", token),
                Map.of("waive_balance", false));
        assertThat(jdbc.queryForObject("SELECT status FROM customer_stored_value_accounts WHERE id = ?", String.class, account))
                .as("前置：注销后卡已关闭").isEqualTo("closed");
        Instant closedAt = jdbc.queryForObject("SELECT created_at FROM customer_stored_value_transactions WHERE account_id = ? AND txn_type = 'refund'",
                Timestamp.class, account).toInstant();
        YearMonth m1 = barMonth(closedAt);
        YearMonth m0 = m1.minusMonths(1);
        Instant soldAt = m0.atDay(15).atTime(12, 0).atZone(BEIJING).toInstant();
        settledAt(bill, soldAt);
        backdateCardTxns("consume", "", soldAt, 1);
        monthReady(m0);
        monthReady(m1);

        Long rentBefore = periodRent(m0);
        Long rentAfter = periodRent(m1);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(rentBefore).as("上月抽成按 666.67 元").isEqualTo(6_667L);
            soft.assertThat(rentAfter).as("本月按本月档补收 133.33 元的抽成").isEqualTo(1_333L);
        });
    }

    /**
     * 621-R2 设计用例 5（ENUM:257「在退款发生的当期生成冲正，不回改历史月份」）：上月刷卡 300 元（折 50），上月抽成按 250 元抽 25 元、逐笔快照净额 250 元；
     * 本月经退菜退酒端点把这件 300 元商品退回卡上（冲回折扣 50），本月营业额抽成冲正应付按折后净额冲 25 元（按折前 300 元冲为 30 元：断言红）。
     */
    @Test
    void laterCardRefundReversesTheDiscountedNetOfAnEarlierMonth() throws Exception {
        String returned = product("xp", "精酿啤酒塔", 30_000L);
        String bill = bill("xp", returned);
        cardSettle(bill, "xp", 30_000L);
        JsonNode voided = voidItem(bill, returned, "xp");
        assertThat(cardBalance()).as("前置：300 元退回卡上").isEqualTo(PRINCIPAL + BONUS);
        YearMonth m1 = barMonth(refundedAt(voided.path("bill_adjustment_id").asText()));
        YearMonth m0 = m1.minusMonths(1);
        Instant soldAt = m0.atDay(15).atTime(12, 0).atZone(BEIJING).toInstant();
        settledAt(bill, soldAt);
        backdateCardTxns("consume", "", soldAt, 1);
        monthReady(m0);
        monthReady(m1);

        Long rentBefore = periodRent(m0);
        Long snapshot = jdbc.queryForObject("SELECT net_amount_cent FROM turnover_rent_sale_snapshots WHERE source_kind = 'bar_bill' AND source_id = ?",
                Long.class, bill);
        periodRent(m1);
        List<Long> reversal = jdbc.queryForList("SELECT amount_cent FROM ar_ap_items WHERE source_type = 'turnover_rent_reversal' AND counterparty_id = ?",
                Long.class, bar);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(rentBefore).as("上月抽成按 250 元").isEqualTo(2_500L);
            soft.assertThat(snapshot).as("上月逐笔快照是折后净额").isEqualTo(25_000L);
            soft.assertThat(reversal).as("本月按折后净额冲回 25 元").containsExactly(2_500L);
        });
    }

    // ---------- 夹具 ----------

    private String product(String tag, String name, long priceCent) {
        String id = "gcb_prod_" + tag + "_" + s;
        jdbc.update("INSERT INTO bar_products (id, bar_id, merchant_id, product_name, product_type, price_cent, currency, stock_location_id,"
                + " stock_deduction_required, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, 'beverage', ?, 'CNY', 'default', FALSE, 'active', now(), now())", id, bar, bar, name, priceCent);
        return id;
    }

    /** 店员网页收银吧台位下单（各商品一件，均未出品）并出账，返回账单 id。 */
    private String bill(String tag, String... products) throws Exception {
        List<Map<String, Object>> items = new ArrayList<>();
        for (String product : products) {
            items.add(Map.of("product_id", product, "quantity", "1"));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", "gcb-order-" + tag + "-" + s);
        body.put("bar_id", bar);
        body.put("table_id", table);
        body.put("items", items);
        String order = call(post("/api/v1/bar/orders").with(applicant), body).path("id").asText();
        return call(post("/api/v1/bar/orders/" + order + "/bill").with(applicant), Map.of("idempotency_key", "gcb-bill-" + tag + "-" + s))
                .path("id").asText();
    }

    /**
     * 小费分项（夹具）：客人加的小费记进账单并留一条报酬来源分项（同 BarPlatformTurnoverRentJdbcTests 的小费夹具），结账时同商品一起收。
     */
    private void tip(String bill, long cent) {
        String session = "gcb_session_" + bill.hashCode() + "_" + s;
        Timestamp at = Timestamp.from(Instant.now());
        jdbc.update("INSERT INTO bar_table_sessions(id,bar_id,merchant_id,business_date,table_id,service_staff_id,status,opened_at,closed_at,created_at,updated_at)"
                + " VALUES(?,?,?,current_date,?,?,'closed',?,?,?,?)", session, bar, bar, table, applicantId, at, at, at, at);
        jdbc.update("UPDATE bar_bills SET tip_amount_cent = ? WHERE id = ?", cent, bill);
        jdbc.update("INSERT INTO bar_payroll_bill_components(id,source_bill_id,session_id,source_table_id,project_id,merchant_id,business_date,"
                + "component_type,amount_cent,original_base_cent,source_event_id,source_snapshot,collection_bill_id)"
                + " VALUES(?,?,?,?,?,?,current_date,'tip',?,?,?,'[]'::jsonb,?)", "gcb_tip_" + bill.hashCode() + "_" + s, bill, session, table, project, bar,
                cent, cent, "gcb_tip_event_" + bill.hashCode() + "_" + s, bill);
    }

    /** 店员结账（同后台真实请求形状）。 */
    private void settle(String bill, String tag, long amountCent, Map<String, Object> channel) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(channel);
        body.put("idempotency_key", "gcb-settle-" + tag + "-" + s);
        body.put("payment_id", "gcb-pay-" + tag + "-" + s);
        body.put("settlement_amount_cent", amountCent);
        call(post("/api/v1/bar/bills/" + bill + "/settle").with(applicant), body);
    }

    /**
     * 客人报手机号与验证码、指定通用卡付这一笔。prod 档储值付款按平台发码核验：先照发码留存的形状落一条已发出、未用的码（库里只存手机号与「编号:验证码」
     * 盲索引，明文同请求里的 000000）。
     */
    private void cardSettle(String bill, String tag, long amountCent) throws Exception {
        long before = cardBalance();
        String id = "otp_gcb_" + (++otp) + "_" + s;
        jdbc.update("INSERT INTO customer_otp_codes (id, phone_index, scene, code_hash, expires_at, send_status, created_at)"
                + " VALUES (?, ?, 'customer.stored_value.consume', ?, now() + interval '5 minutes', 'sent', now())",
                id, blindIndex.hash(phone), blindIndex.hash(id + ":000000"));
        settle(bill, tag, amountCent, Map.of("payment_channel", "stored_value", "stored_value_card", "general", "phone", phone, "sms_code", "000000"));
        assertThat(cardBalance()).as("前置：通用卡扣款").isEqualTo(before - amountCent);
    }

    /** 店员经退菜退酒端点退一件未出品的明细（带账单号）；前置断言即时生效且记了账单调整。返回退品申请。 */
    private JsonNode voidItem(String bill, String product, String tag) throws Exception {
        String order = jdbc.queryForObject("SELECT order_id FROM bar_bills WHERE id = ?", String.class, bill);
        String item = jdbc.queryForObject("SELECT id FROM bar_order_items WHERE order_id = ? AND product_id = ?", String.class, order, product);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", "gcb-void-" + tag + "-" + s);
        body.put("order_item_id", item);
        body.put("reason", "客人退掉未上的酒");
        body.put("return_to_stock", false);
        body.put("bill_id", bill);
        body.put("evidence_attachment_ids", List.of());
        JsonNode voided = admitted(post("/api/v1/bar/orders/" + order + "/void-item").with(applicant), body, "bar.order_item_void");
        assertThat(voided.path("approval_mode").asText()).as("前置：未出品退品即时生效").isEqualTo("immediate");
        assertThat(voided.path("bill_adjustment_id").asText()).as("前置：记了账单调整").isNotBlank();
        return voided;
    }

    /**
     * 受准入策略管的写请求：策略此刻触发的，首次提交 409 ADMISSION_BLOCKED 建复核单，主管批准（夹具直改复核单）后原样再提交；不触发的（本吧有生效合同，
     * 「合同过期」类策略不命中）首次即生效。返回 data。
     */
    private JsonNode admitted(MockHttpServletRequestBuilder request, Map<String, Object> body, String actionType) throws Exception {
        MockHttpServletResponse response = mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andReturn().getResponse();
        String first = response.getContentAsString(StandardCharsets.UTF_8);
        if (response.getStatus() == 200) {
            return json.readTree(first).path("data");
        }
        assertThat(json.readTree(first).path("detail_code").asText()).as(first).isEqualTo("ADMISSION_BLOCKED");
        assertThat(jdbc.update("UPDATE supervisor_review_decisions SET review_status = 'approved', decision = 'approved', reviewer_level = 3"
                + " WHERE action_type = ? AND initiated_by = ? AND review_status = 'pending_review'", actionType, applicantId))
                .as("前置：主管批准复核单").isEqualTo(1);
        return call(request, body);
    }

    /** 驳回人经退品审批端点驳回。 */
    private void reject(JsonNode voided, String tag) throws Exception {
        call(post("/api/v1/bar/order-item-voids/" + voided.path("id").asText() + "/decision").with(reviewer),
                Map.of("idempotency_key", "gcb-reject-" + tag + "-" + s, "decision", "rejected", "reason", "已出品核实，不予退品"));
    }

    private String reversalOf(String bill) {
        return jdbc.queryForObject("SELECT id FROM bar_bill_adjustments WHERE bill_id = ? AND adjustment_type = 'refund_reversal'", String.class, bill);
    }

    private Instant refundedAt(String adjustment) {
        return jdbc.queryForObject("SELECT refunded_at FROM bar_bill_adjustments WHERE id = ?", Timestamp.class, adjustment).toInstant();
    }

    private Instant settledAtOf(String bill) {
        return jdbc.queryForObject("SELECT max(settled_at) FROM bar_bill_settlements WHERE bill_id = ? AND NOT reversed", Timestamp.class, bill)
                .toInstant();
    }

    /** 本单各笔收款的时点（对齐到同一时点；恰跨营业月切点时对齐到最后一步所在时点，或按原先后回拨到上一营业月）。 */
    private void settledAt(String bill, Instant at) {
        assertThat(jdbc.update("UPDATE bar_bill_settlements SET settled_at = ? WHERE bill_id = ?", Timestamp.from(at), bill)).isPositive();
    }

    /** 卡上某类流水按原先后回拨（流水只追加，测试经 AppendOnlyTestBypass 改时点）。 */
    private void backdateCardTxns(String type, String extra, Instant at, int expected) {
        assertThat(AppendOnlyTestBypass.updateOnTable(jdbc, "customer_stored_value_transactions", "trg_append_only_ud",
                "UPDATE customer_stored_value_transactions SET created_at = ? WHERE account_id = ? AND txn_type = '" + type + "'" + extra,
                Timestamp.from(at), account)).as("前置：回拨卡上 " + type + " 流水").isEqualTo(expected);
    }

    private long cardBalance() {
        return jdbc.queryForObject("SELECT principal_cent + bonus_cent FROM customer_stored_value_accounts WHERE id = ?", Long.class, account);
    }

    private int reversals() {
        return jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE source_type = 'turnover_rent_reversal' AND counterparty_id = ?",
                Integer.class, bar);
    }

    private YearMonth barMonth(Instant at) {
        return YearMonth.from(days.businessDate(null, bar, at));
    }

    /** 该月本吧整月五类标最终，另补一张该月已确认的空票务分账单（分红与主体收入要求当月分账已确认）。 */
    private void monthReady(YearMonth month) {
        markRangeFinal(jdbc, "bar", bar, month.atDay(1), month.atEndOfMonth());
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed')",
                "sb_gcb_" + month + "_" + s, project, month.atDay(1), month.atEndOfMonth());
    }

    /** 财务出本吧该月正式分红单（真实请求，蛇形键）再查详情；有跳过即失败并带原因。返回详情 data。 */
    private JsonNode statement(YearMonth month) throws Exception {
        JsonNode data = call(post("/api/v1/finance/dividends/statements/compute").with(finance), Map.of("idempotency_key",
                "gcb-div-" + month + "-" + s, "period_label", month.toString(), "kind", "official", "merchant_id", bar));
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
        return call(post("/api/v1/finance/turnover-rent/bills").with(platformAdmin), Map.of("idempotency_key", "gcb-rent-" + month + "-" + s,
                "rule_id", rule, "period_start", month.atDay(1).toString(), "period_end", month.atEndOfMonth().toString(),
                "due_date", month.atEndOfMonth().plusDays(10).toString())).path("amount_cent").asLong();
    }

    /** 财务在合同工作台「排租金AR」（ContractWorkbenchPage 发 {period}，adminClient 补 idempotency_key 并转蛇形），返回该月租金账单额。 */
    private Long periodRent(YearMonth month) throws Exception {
        call(post("/api/v1/contracts/" + contract + "/period-bills").with(finance),
                Map.of("period", month.toString(), "idempotency_key", "gcb-pb-" + month + "-" + s));
        return jdbc.queryForList("SELECT amount_cent FROM contract_rent_bills WHERE contract_id = ? AND period = ? AND fee_type = 'rent'",
                Long.class, contract, month.toString()).stream().findFirst().orElse(null);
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
