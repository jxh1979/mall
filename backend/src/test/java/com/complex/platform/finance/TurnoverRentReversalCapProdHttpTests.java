package com.complex.platform.finance;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1187 条（BSM:1348、ENUM:257「保底与抽成取高的，原账期按保底计租的不冲，只留记录；原账期按抽成计租的，累计最多冲到该月保底金额为止」）：
 * 餐饮店 7 月营业额抽成 10%，8、9 月退 7 月的单，财务走真实网页登录与真实出账请求。金额参数写元，库里存分。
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
class TurnoverRentReversalCapProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    private static final String SKIPPED = "finance.turnover_rent.reversal_skipped";
    private static final String CAPPED = "finance.turnover_rent.reversal_capped";

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "trc_prj_" + s;
    private final String merchant = "trc_mch_" + s;
    private final String contract = "trc_ct_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor finance;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        MerchantFeeScheduleFixture.seed(jdbc, project);
        jdbc.update("INSERT INTO projects(id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "冲回封顶综合体" + s);
        jdbc.update("INSERT INTO merchants(id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'catering', 'active', ?, now(), now())", merchant, "冲回封顶餐厅" + s, project);
        web = new WebLoginFixture(mvc, jdbc);
        finance = web.staff("trc_fin_" + s, "staff", project, null, "finance.ar_ap.manage");
    }

    /** 7 月抽成 1005 元，8 月退掉 100 元的单，按原费率该冲 10 元：有保底的最多冲到保底，叠加合同和没有保底的照冲。 */
    @ParameterizedTest(name = "{0} 月租 {1} 保底 {2} → 冲 {3}")
    @CsvSource({
            "higher_of,     1000, ,     5",
            "higher_of,     800,  1000, 5",
            "higher_of,     1000, 800,  5",
            "higher_of,     1005, ,     0",
            "turnover_only, 0,    1000, 5",
            "turnover_only, 0,    ,     10",
            "sum,           1000, ,     10"})
    void aRefundNeverTakesTheOriginalMonthBelowItsMinimum(String mode, long baseRent, Long minimum, long expected) throws Exception {
        contract(contract, "effective", "{\"rentBillingMode\":\"" + mode + "\",\"baseRentCent\":" + baseRent * 100 + "}");
        rule(contract, minimum);
        order("july", 10_050, "2026-07");
        rent("2026-07");
        String refund = refund("july", 100, "2026-08");
        rent("2026-08");

        assertThat(reversals()).isEqualTo(expected == 0 ? List.of() : List.of("2026-08 冲 2026-07 " + expected));
        assertThat(records()).isEqualTo(expected == 10 ? List.of() : List.of(CAPPED + " " + refund + " 2026-07 该冲 10 实冲 " + expected));
    }

    /** 同一个月两笔、下一个月再一笔，几笔加起来封顶；先退的先冲。历史账单不改。 */
    @Test
    void severalRefundsShareOneCapAcrossMonths() throws Exception {
        contract(contract, "effective", "{\"rentBillingMode\":\"higher_of\",\"baseRentCent\":100000}");
        rule(contract, null);
        order("july", 10_050, "2026-07");
        order("august", 20_000, "2026-08");
        rent("2026-07");
        String second = refund("july", 100, "2026-08", 20);
        refund("july", 20, "2026-08", 12);
        refund("august", 100, "2026-09", 9);
        String third = refund("july", 100, "2026-09", 10);
        rent("2026-08");
        rent("2026-09");

        assertThat(reversals()).as("8 月自己的上限是 1000 元，不占 7 月的").containsExactly("2026-08 冲 2026-07 2", "2026-08 冲 2026-07 3", "2026-09 冲 2026-08 10");
        assertThat(records()).containsExactlyInAnyOrder(CAPPED + " " + second + " 2026-07 该冲 10 实冲 3", CAPPED + " " + third + " 2026-07 该冲 10 实冲 0");
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM contract_rent_bills WHERE merchant_id = ? AND period = '2026-07'", Long.class, merchant))
                .isEqualTo(100_500L);
    }

    /** 7 月按保底收的租，8 月退 7 月的单不冲，只留记录。 */
    @Test
    void aMonthBilledAtItsMinimumIsOnlyRecorded() throws Exception {
        contract(contract, "effective", "{\"rentBillingMode\":\"higher_of\",\"baseRentCent\":200000}");
        rule(contract, null);
        order("july", 10_050, "2026-07");
        rent("2026-07");
        String refund = refund("july", 100, "2026-08");
        rent("2026-08");

        assertThat(reversals()).isEmpty();
        assertThat(records()).containsExactly(SKIPPED + " " + refund + " 2026-07 该冲 10 实冲 0");
    }

    /** 第 1243 条（ENUM:257「账单一次出准」）：7 月抽成 1000 元只能在合同页出一张；同一请求重发还是那张，换编号再出被拒，旧的按规则出账接口没有了。 */
    @Test
    void aMonthIsBilledOnceAndOnlyFromTheContractPage() throws Exception {
        contract(contract, "effective", "{\"rentBillingMode\":\"turnover_only\",\"baseRentCent\":0}");
        rule(contract, null);
        order("july", 10_000, "2026-07");
        Map<String, Object> bill = Map.of("idempotency_key", key(), "period", "2026-07");
        JsonNode first = send(post("/api/v1/contracts/" + contract + "/period-bills"), bill, finance);
        assertThat(send(post("/api/v1/contracts/" + contract + "/period-bills"), bill, finance)).isEqualTo(first);
        var again = mvc.perform(post("/api/v1/contracts/" + contract + "/rent-bills").with(finance).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("idempotency_key", key(), "period", "2026-07")))).andReturn().getResponse();
        assertThat(json.readTree(again.getContentAsByteArray()).path("detail_code").asText()).isEqualTo("CONTRACT_RENT_ALREADY_BILLED");

        int old = mvc.perform(post("/api/v1/finance/turnover-rent/bills")
                .with(web.staff("trc_old_" + s, "platform_admin", project, null, "finance.turnover_rent.bill")).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("idempotency_key", key(), "rule_id", contract + "_rule", "period_start", "2026-07-01",
                        "period_end", "2026-07-31")))).andReturn().getResponse().getStatus();

        assertThat(jdbc.queryForList("SELECT source_type || ' ' || amount_cent / 100 FROM ar_ap_items WHERE merchant_id = ? AND direction = 'receivable'",
                String.class, merchant)).containsExactly("contract_rent 1000");
        assertThat(old).isEqualTo(404);
    }

    /** 合同换过铺位，规则还挂在旧合同上，6 月以前月租 800 元、7 月起 1000 元：7 月从新合同出账，保底取新合同本月月租。 */
    @Test
    void aRelocatedShopIsCappedByTheRentOfTheContractInForce() throws Exception {
        contract(contract, "amended", "{\"rentBillingMode\":\"higher_of\",\"baseRentCent\":80000}");
        rule(contract, null);
        contract(contract + "_new", "effective", "{\"rentBillingMode\":\"higher_of\",\"baseRentCent\":100000,\"parentContractId\":\"" + contract
                + "\",\"priorRentTerms\":[{\"throughPeriod\":\"2026-06\",\"baseRentCent\":80000}]}");
        order("july", 10_050, "2026-07");
        send(post("/api/v1/contracts/" + contract + "_new/period-bills"), Map.of("idempotency_key", key(), "period", "2026-07"), finance);
        refund("july", 100, "2026-08");
        send(post("/api/v1/contracts/" + contract + "_new/period-bills"), Map.of("idempotency_key", key(), "period", "2026-08"), finance);

        assertThat(reversals()).containsExactly("2026-08 冲 2026-07 5");
    }

    /**
     * 第 1211 条（ENUM:257「营业额＝该商户当期在本综合体内含税实收成交总额，减去当期已成功的退款金额」）：这家店在甲、乙两个综合体各有一份 8% 的合同，
     * 7 月营业额 8,000、6,000 元，各收各的；8 月各退各的，乙的冲回上限不被甲用掉。
     */
    @Test
    void aShopInTwoComplexesIsBilledAndCappedSeparately() throws Exception {
        String other = project + "_b";
        MerchantFeeScheduleFixture.seed(jdbc, other);
        jdbc.update("INSERT INTO projects(id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                other, "冲回封顶乙综合体" + s);
        jdbc.update("INSERT INTO merchant_projects (merchant_id, project_id) VALUES (?, ?)", merchant, other);
        String second = contract + "_b";
        contract(contract, "effective", "{\"rentBillingMode\":\"turnover_only\",\"baseRentCent\":0}");
        rule(contract, 500L);
        contract(second, "effective", "{\"rentBillingMode\":\"turnover_only\",\"baseRentCent\":0}", other);
        rule(second, 400L);
        jdbc.update("UPDATE turnover_rent_rules SET rate_bps = 800 WHERE merchant_id = ?", merchant);
        finance = web.staff("trc_all_" + s, "platform_admin", project, null, "finance.ar_ap.manage");
        reflow("order", "a", null, 8_000, "2026-07", 5, project);
        reflow("order", "b", null, 6_000, "2026-07", 5, other);
        rent(contract, "2026-07");
        rent(second, "2026-07");
        reflow("refund", "ra", "a", 1_000, "2026-08", 15, project);
        reflow("refund", "rb", "b", 1_500, "2026-08", 15, other);
        rent(contract, "2026-08");
        rent(second, "2026-08");

        assertThat(jdbc.queryForList("SELECT contract_id || ' ' || amount_cent / 100 FROM contract_rent_bills WHERE merchant_id = ? AND period = '2026-07'",
                String.class, merchant)).containsExactlyInAnyOrder(contract + " 640", second + " 480");
        assertThat(jdbc.queryForList("SELECT project_id || ' ' || amount_cent / 100 FROM ar_ap_items WHERE source_type = 'turnover_rent_reversal'"
                + " AND merchant_id = ?", String.class, merchant)).containsExactlyInAnyOrder(project + " 80", other + " 80");
    }

    // ---------- 造数与请求 ----------

    private void contract(String id, String status, String terms) {
        contract(id, status, terms, project);
    }

    private void contract(String id, String status, String terms, String complex) {
        jdbc.update("""
                INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date,
                    lifecycle_status, project_id, rent_terms, created_at, updated_at)
                VALUES (?, ?, 'subj', 'subj', DATE '2026-01-01', DATE '2027-12-31', ?, ?, ?::jsonb, now(), now())""",
                id, merchant, status, complex, terms);
    }

    private void rule(String contractId, Long minimumYuan) {
        jdbc.update("""
                INSERT INTO turnover_rent_rules (id, contract_id, merchant_id, rule_name, rate_bps, min_amount_cent, effective_from, status, is_draft)
                VALUES (?, ?, ?, '冲回封顶规则', 1000, ?, DATE '2020-01-01', 'active', FALSE)""",
                contractId + "_rule", contractId, merchant, minimumYuan == null ? null : minimumYuan * 100);
    }

    private void order(String tag, long yuan, String month) {
        reflow("order", tag, null, yuan, month, 5);
    }

    private String refund(String of, long yuan, String month) {
        return refund(of, yuan, month, 15);
    }

    private String refund(String of, long yuan, String month, int day) {
        return reflow("refund", "refund-" + ++seq, of, yuan, month, day);
    }

    /** 收银回流的一笔订单或退款，已同步。 */
    private String reflow(String type, String tag, String of, long yuan, String month, int day) {
        return reflow(type, tag, of, yuan, month, day, project);
    }

    private String reflow(String type, String tag, String of, long yuan, String month, int day, String complex) {
        String id = "trc_ios_" + tag + "_" + s;
        jdbc.update("""
                INSERT INTO integration_order_syncs (id, provider_code, business_type, sync_type, external_business_id, original_external_business_id,
                    status, amount_cent, currency, merchant_id, project_id, created_at, updated_at)
                VALUES (?, ?, 'catering', ?, ?, ?, 'synced', ?, 'CNY', ?, ?, CAST(? AS timestamptz), now())""",
                id, "trc-pos-" + s, type, tag, of, yuan * 100, merchant, complex, "%s-%02d 12:00:00+08".formatted(month, day));
        return id;
    }

    private void rent(String period) throws Exception {
        rent(contract, period);
    }

    private void rent(String contractId, String period) throws Exception {
        assertThat(send(post("/api/v1/contracts/" + contractId + "/period-bills"), Map.of("idempotency_key", key(), "period", period), finance)).hasSize(1);
    }

    /** 冲正应付：「退款当期 冲 原账期 元」，按挂账期、金额排。 */
    private List<String> reversals() {
        return jdbc.queryForList("SELECT accounting_period || ' 冲 ' || COALESCE(origin_period, '没记原账期') || ' ' || amount_cent / 100 FROM ar_ap_items"
                + " WHERE source_type = 'turnover_rent_reversal' AND merchant_id = ? ORDER BY accounting_period, amount_cent", String.class, merchant);
    }

    /** 没冲足的留痕：「事件 退款单 原账期 该冲多少 实冲多少」。 */
    private List<String> records() {
        return jdbc.queryForList("SELECT event_name || ' ' || business_id || ' ' || (metadata->>'origin_period') || ' 该冲 '"
                + " || (metadata->>'refund_share_cent')::bigint / 100 || ' 实冲 ' || (metadata->>'reversed_cent')::bigint / 100 FROM audit_events"
                + " WHERE event_name IN (?, ?) AND metadata->>'merchant_id' = ?", String.class, SKIPPED, CAPPED, merchant);
    }

    private JsonNode send(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request, Map<String, Object> body,
            RequestPostProcessor who) throws Exception {
        var response = mvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))).andReturn().getResponse();
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(200);
        return json.readTree(text).path("data");
    }

    private String key() {
        return "trc-" + s + "-" + ++seq;
    }
}
