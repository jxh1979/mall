package com.complex.platform.customer;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.support.StoredValueBatchFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.YearMonth;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1118 条（BSM:863「放弃的储值卡余额归发卡主体（通用卡归长沙项目公司，商户级卡归发卡商户）」；ENUM:86「每笔充值……支付成功时固化费率……不得用新费率覆盖旧批次」；
 * 规矩 111）：客人注销时放弃的通用卡本金算城市项目公司当月收入，这部分本金充值时的手续费同月计入它的渠道费。
 *
 * <p>prod 档：客人登录、注销与财务查利润都走真实 HTTP；短信验证码用替身。充值批次直插，消费走真实扣款；储值流水不许改时刻，月份按放弃那笔流水所在营业日取。夹具随测试事务回滚。</p>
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
class StoredValueWaiverIncomeProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private CustomerRepository customers;
    @Autowired private StoredValueService storedValue;
    @Autowired private BusinessDayResolver businessDays;
    @MockitoBean private CustomerOtpVerifier otp;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "swi_prj_" + s;
    private final String city = "swi_be_" + s;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '放弃余额综合体', 'active', now(), now())",
                project);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, '长沙项目公司', 'project_company', 'active', now(), now())", city);
        jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", city, project);
    }

    /**
     * 微信充 1000 元（0.60%）、支付宝充 500 元（0.55%）、送 150 元，花 300 元后微信改成 1.00%，再注销放弃：收入 1200 元（不含赠送金）、渠道费 4.80＋2.20 元，
     * 都在放弃那个月。花掉的 300 元手续费 1.75 元不重复记；商户卡放弃的、另一位选退余额的客人都不算。
     */
    @Test
    void waivedPrincipalIsIncomeAndBearsItsOwnTopupFee() throws Exception {
        String waiver = customer("w", 1);
        String card = card("g", waiver, project, null, 150_000L, 15_000L);
        String wechat = batch(card, waiver, 100_000L, "wechat", 60);
        String alipay = batch(card, waiver, 50_000L, "alipay", 55);
        card("m", waiver, null, "swi_mch_" + s, 20_000L, 0L);
        String spent = storedValue.consumeInternal(waiver, project, null, 30_000L, "到店消费", "swi-consume-" + s).id();
        assertThat(jdbc.queryForObject("SELECT remaining_principal_cent FROM stored_value_topup_batches WHERE id = ?", Long.class, wechat)).isEqualTo(80_000L);
        assertThat(jdbc.queryForObject("SELECT remaining_principal_cent FROM stored_value_topup_batches WHERE id = ?", Long.class, alipay)).isEqualTo(40_000L);
        assertThat(jdbc.queryForObject("SELECT SUM(fee_cent) FROM stored_value_consume_allocations WHERE consume_txn_id = ?", Long.class, spent))
                .as("前置：花掉的那部分手续费由收款方担").isEqualTo(175L);
        jdbc.update("INSERT INTO channel_fee_configs (id, project_id, fee_layer, channel, fee_bps, status, is_draft) VALUES (?, ?, 'route', 'wechat', 100,"
                + " 'active', FALSE)", "cfc_swi_" + s, project);
        String refunder = customer("r", 2);
        batch(card("r", refunder, project, null, 50_000L, 0L), refunder, 50_000L, "wechat", 60);

        deregister(1, true);
        deregister(2, false);
        YearMonth month = YearMonth.from(businessDays.businessDate(businessDays.soleProject(), null, jdbc.queryForObject(
                "SELECT created_at FROM customer_stored_value_transactions WHERE idempotency_key = ?", Timestamp.class, "svwaive_" + card).toInstant()));
        for (YearMonth m : new YearMonth[] {month.minusMonths(1), month}) {
            jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed')",
                    "sb_swi_" + m + "_" + s, project, m.atDay(1), m.atEndOfMonth());
        }

        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_swi_" + s, "staff", project, null, "finance.entity_tax.view");
        JsonNode waived = profit(viewer, month);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(amount(waived.path("revenue_items"), "income_type", "card_waiver")).as("放弃的本金 800＋400 元").isEqualTo(120_000L);
            soft.assertThat(amount(waived.path("cost_items"), "cost_type", "channel_fee")).as("按各批充值时的费率 4.80＋2.20 元").isEqualTo(700L);
            soft.assertThat(waived.path("profit_cent").asLong()).isEqualTo(119_300L);
        });
        assertThat(profit(viewer, month.minusMonths(1)).path("profit_cent").asLong()).as("只算在放弃那个月").isZero();
    }

    /**
     * 1200-R1（ENUM:86「充值赠送金额与赠送权益的成本一律由长沙项目公司承担」「固定先回冲该笔消费中已扣且尚未回冲的赠送金」）：三位客人各充 1000 元送 100 元，本月花 1100、900、
     * 1050 元，用掉的赠送金 100、0、50 元算公司成本；6 月花 1100 元的那笔本月退 300 元，先退回的赠送金 100 元冲本月。商户卡的赠送金归发卡商户，不算。
     */
    @Test
    void usedBonusOfTheGeneralCardIsTheCompanysCost() throws Exception {
        long[] spends = {110_000L, 90_000L, 105_000L};
        YearMonth month = null;
        for (int i = 0; i < spends.length; i++) {
            String customer = customer("b" + i, i + 1);
            batch(card("b" + i, customer, project, null, 100_000L, 10_000L), customer, 100_000L, "wechat", 0);
            month = YearMonth.from(businessDays.businessDate(businessDays.soleProject(), null,
                    storedValue.consumeInternal(customer, project, null, spends[i], "到店消费", "swi-bonus-" + i + "-" + s).createdAt()));
        }
        YearMonth june = YearMonth.of(2026, 6);
        String past = customer("p", 4);
        String spent = spentInJune(card("p", past, project, null, 0L, 0L), past, 100_000L, 10_000L);
        spentInJune(card("m", past, null, "swi_mch_" + s, 20_000L, 0L), past, 5_000L, 2_000L);
        storedValue.refundConsumption(spent, 30_000L, "退菜", "swi-bonus-back-" + s);
        for (YearMonth m : new YearMonth[] {june, month}) {
            jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed')",
                    "sb_swi_" + m + "_" + s, project, m.atDay(1), m.atEndOfMonth());
        }

        RequestPostProcessor viewer = new WebLoginFixture(mockMvc, jdbc).staff("usr_swi_" + s, "staff", project, null, "finance.entity_tax.view");
        JsonNode before = profit(viewer, june);
        JsonNode after = profit(viewer, month);
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(amount(before.path("cost_items"), "cost_type", "card_bonus")).as("6 月用掉 100 元").isEqualTo(10_000L);
            soft.assertThat(before.path("profit_cent").asLong()).isEqualTo(-10_000L);
            soft.assertThat(amount(after.path("cost_items"), "cost_type", "card_bonus")).as("本月 100＋0＋50−退回 100 元").isEqualTo(5_000L);
        });
    }

    /** 2026-06-15 的一笔消费（流水时刻不能改，直插），返回流水编号。 */
    private String spentInJune(String card, String customer, long principal, long bonus) {
        String id = "svtxn_" + card;
        customers.saveStoredValueTransaction(new CustomerStoredValueTransactionRecord(id, card, customer, "consume", -principal - bonus, 0L, null, "到店消费", id,
                Instant.parse("2026-06-15T06:00:00Z"), null, -principal, -bonus));
        return id;
    }

    private String customer(String tag, int n) {
        String id = "swi_cus_" + tag + "_" + s;
        Instant now = Instant.now();
        customers.saveCustomer(new CustomerRecord(id, phone(n), "199****" + phone(n).substring(7), "active", null, null, now, now));
        return id;
    }

    private String phone(int n) {
        return "1990009" + n + String.format("%03d", Math.floorMod(s.hashCode(), 1_000));
    }

    private String card(String tag, String customer, String cardProject, String merchant, long principal, long bonus) {
        String id = "swi_acc_" + tag + "_" + s;
        Instant now = Instant.now();
        customers.saveStoredValueAccount(new CustomerStoredValueAccountRecord(id, customer, cardProject, merchant, principal + bonus, "active", now, now,
                merchant == null ? null : "merchant_prepaid", principal, bonus));
        if (merchant != null) {
            StoredValueBatchFixture.topup(customers, id, customer, null, principal);
        }
        return id;
    }

    /** 一笔充值：返回批次编号，费率为充值时固化的那版。 */
    private String batch(String card, String customer, long principal, String channel, int bps) {
        String id = StoredValueBatchFixture.topup(customers, card, customer, project, principal);
        jdbc.update("UPDATE stored_value_topup_batches SET payment_channel = ?, fee_bps = ? WHERE id = ?", channel, bps, id);
        return id;
    }

    private void deregister(int n, boolean waive) throws Exception {
        String token = data(mockMvc.perform(post("/api/v1/customer/auth/phone-login").header("X-Terminal-Type", "miniapp")
                        .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("phone", phone(n), "sms_code", "123456"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("customer_token").asText();
        mockMvc.perform(post("/api/v1/customer/deregister").header("X-Terminal-Type", "miniapp").header("X-Customer-Token", token)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of("waive_balance", waive)))).andExpect(status().isOk());
    }

    private JsonNode profit(RequestPostProcessor who, YearMonth month) throws Exception {
        return data(mockMvc.perform(get("/api/v1/finance/entity-taxes/profits").param("business_entity_id", city)
                        .param("start_month", month.toString()).param("end_month", month.toString()).with(who))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode data(String body) throws Exception {
        return json.readTree(body).path("data");
    }

    private static long amount(JsonNode items, String key, String type) {
        for (JsonNode n : items) {
            if (type.equals(n.path(key).asText())) {
                return n.path("amount_cent").asLong();
            }
        }
        return 0L;
    }
}
