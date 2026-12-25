package com.complex.platform.finance;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1120 条（ENUM:257、BSM:1348「第三方收银未按约定回流的……」；2026-12-25 操作员答复）：餐饮、零售店没按约定回传收银数据的月份，应收租金取「保底额的两倍」与
 * 「保底额加参照期内最高一个月的抽成额」中高的一个，不另计违约金。财务、复核人、商户老板都走真实网页登录与真实请求。金额参数写元，库里存分。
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
class TurnoverReflowMissingProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    private static final String REASON = "收银系统整月没把数据传回来";

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "trm_prj_" + s;
    private final String merchant = "trm_mch_" + s;
    private final String contract = "trm_ct_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor finance;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        project(project);
        merchant(merchant, "catering");
        web = new WebLoginFixture(mvc, jdbc);
        finance = web.staff("trm_fin_" + s, "staff", project, null, "finance.ar_ap.manage", "finance.turnover_rent.bill");
    }

    // ---------- 1120-R2 计收 ----------

    /** 操作员 2026-12-25 的几个例子：抽成 10%，前三个月（4、5、6 月）都已出账，7 月没回传。 */
    @ParameterizedTest(name = "{0} 月租 {1} 保底 {2} 参照 {3} 个月，4～6 月 {4}/{5}/{6} → {7}（{8}）")
    @CsvSource({
            "turnover_only, 0,     10000, 12, 150000, 180000, 120000, 28000, 2026-05",
            "turnover_only, 0,     20000, 12, 150000, 180000, 120000, 40000, ",
            "turnover_only, 0,     10000, 12, 50000,  80000,  60000,  20000, ",
            "sum,           15000, ,      12, 150000, 180000, 120000, 33000, 2026-05",
            "higher_of,     15000, 10000, 12, 150000, 180000, 120000, 33000, 2026-05",
            "turnover_only, 0,     ,      12, 150000, 180000, 120000, 18000, 2026-05",
            "turnover_only, 0,     10000, 1,  150000, 180000, 120000, 22000, 2026-06"})
    void theMissingMonthIsTheHigherOfTwiceTheFloorAndTheFloorPlusTheBestMonth(String mode, long baseRent, Long minimum, int months,
            long april, long may, long june, long expected, String period) throws Exception {
        contract(contract, merchant, project, mode, baseRent, "2026-04-01");
        rule(contract, merchant, minimum, months);
        reflow("order", "a", april, "2026-04");
        reflow("order", "b", may, "2026-05");
        reflow("order", "c", june, "2026-06");
        for (String month : List.of("2026-04", "2026-05", "2026-06")) {
            assertThat(rent(month, null).path("turnover_share_cent").asLong()).as(month + " 账单存本月抽成额")
                    .isEqualTo(10 * Map.of("2026-04", april, "2026-05", may, "2026-06", june).get(month));
        }

        Map<String, Object> request = Map.of("idempotency_key", key(), "period", "2026-07", "reflow_missing_reason", REASON);
        JsonNode bill = ok(periodBills(contract, request)).path(0);

        assertThat(bill.path("amount_cent").asLong()).isEqualTo(expected * 100);
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM ar_ap_items WHERE id = ?", Long.class, bill.path("ar_ap_item_id").asText()))
                .isEqualTo(expected * 100);
        assertThat(jdbc.queryForMap("SELECT reflow_missing_reason, reference_months, reference_period, turnover_share_cent"
                + " FROM contract_rent_bills WHERE id = ?", bill.path("id").asText()))
                .containsEntry("reflow_missing_reason", REASON).containsEntry("reference_months", months).containsEntry("reference_period", period)
                .containsEntry("turnover_share_cent", period == null ? null : (Long) (10 * ("2026-05".equals(period) ? may : june)));
        assertThat(ok(periodBills(contract, request)).path(0)).as("同一请求重放回同一张账单").isEqualTo(bill);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE merchant_id = ? AND source_type = 'termination_penalty'",
                Integer.class, merchant)).as("多收部分就是约定赔偿，不另挂违约金").isZero();
    }

    /** 阶梯 10 万以内 8%、以上 12%：5 月 18 万抽成 17600，加保底 10000。正常月份另三列为空。 */
    @Test
    void theBestMonthKeepsTheShareItWasBilledAt() throws Exception {
        contract(contract, merchant, project, "turnover_only", 0, "2026-05-01");
        rule(contract, merchant, 10000L, 12);
        jdbc.update("INSERT INTO turnover_rent_rule_tiers(id, rule_id, seq, upper_bound_cent, rate_bps) VALUES (?, ?, 1, 10000000, 800), (?, ?, 2, NULL, 1200)",
                "trm_t1_" + s, contract + "_rule", "trm_t2_" + s, contract + "_rule");
        reflow("order", "b", 180000, "2026-05");

        JsonNode may = rent("2026-05", null);
        assertThat(may.path("amount_cent").asLong()).isEqualTo(1_760_000L);
        for (String field : List.of("reflow_missing_reason", "reference_months", "reference_period")) {
            assertThat(may.path(field).isNull()).as(field).isTrue();
        }
        reflow("order", "c", 10000, "2026-06");
        assertThat(rent("2026-06", null).path("turnover_share_cent").asLong()).as("6 月按保底收 10000，存的仍是保底之前的 800").isEqualTo(80_000L);

        assertThat(rent("2026-07", REASON).path("amount_cent").asLong()).isEqualTo(2_760_000L);
    }

    /** 第十八批裁决 36：没回传那个月不是按当月销售计的租，系统里的 5 万残数不参加比较，那个月的单以后退款也不冲回。 */
    @Test
    void whatLittleCameBackInTheMissingMonthNeitherCountsNorReverses() throws Exception {
        contract(contract, merchant, project, "turnover_only", 0, "2026-05-01");
        rule(contract, merchant, 10000L, 1);
        reflow("order", "b", 180000, "2026-05");
        reflow("order", "c", 120000, "2026-06");
        String july = reflow("order", "d", 50000, "2026-07");
        rent("2026-05", null);
        rent("2026-06", null);
        assertThat(rent("2026-07", REASON).path("amount_cent").asLong()).isEqualTo(2_200_000L);

        reflow("order", "e", 200000, "2026-08");
        reflow("refund", "d", 10000, "2026-08");
        assertThat(rent("2026-08", null).path("amount_cent").asLong()).isEqualTo(2_000_000L);
        assertThat(jdbc.queryForObject("SELECT billed_by_minimum FROM turnover_rent_sale_snapshots WHERE source_id = ?", Boolean.class, july)).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE merchant_id = ? AND source_type = 'turnover_rent_reversal'",
                Integer.class, merchant)).isZero();
    }

    /** 连着四个月没回传、参照期 3 个月：没回传的月份不参加比较，也不往前顺延，参照期里一个都没有就收保底两倍。 */
    @Test
    void missingMonthsAreNeverUsedAsTheReference() throws Exception {
        contract(contract, merchant, project, "turnover_only", 0, "2026-05-01");
        rule(contract, merchant, 10000L, 3);
        reflow("order", "b", 180000, "2026-05");
        reflow("order", "c", 120000, "2026-06");
        rent("2026-05", null);
        rent("2026-06", null);

        List<String> bills = new ArrayList<>();
        for (String month : List.of("2026-07", "2026-08", "2026-09", "2026-10")) {
            JsonNode bill = rent(month, REASON);
            bills.add(month + " " + bill.path("amount_cent").asLong() / 100 + " " + bill.path("reference_period").asText("无"));
        }
        assertThat(bills).containsExactly("2026-07 28000 2026-05", "2026-08 28000 2026-05", "2026-09 22000 2026-06", "2026-10 20000 无");
    }

    /** 参照期内规则已生效却漏出账的月份拦住，补出来再标。 */
    @Test
    void unbilledReferenceMonthsMustBeBilledFirst() throws Exception {
        contract(contract, merchant, project, "turnover_only", 0, "2026-04-01");
        rule(contract, merchant, 10000L, 12);
        reflow("order", "a", 150000, "2026-04");
        reflow("order", "b", 180000, "2026-05");
        reflow("order", "c", 120000, "2026-06");
        rent("2026-06", null);

        JsonNode refused = refused(409, periodBills(contract, body("2026-07", REASON)));
        assertThat(refused.path("detail_code").asText()).isEqualTo("TURNOVER_RENT_REFERENCE_UNBILLED");
        assertThat(refused.path("message").asText()).isEqualTo("请先出 2026-04、2026-05 的租金账单，再标没按约定回传");
        assertThat(rows("2026-07")).isEmpty();

        rent("2026-04", null);
        rent("2026-05", null);
        assertThat(rent("2026-07", REASON).path("amount_cent").asLong()).isEqualTo(2_800_000L);
    }

    /** 抽成算出来是 0 元的月份留一行、不挂应收，不会被当成没出账；这个月也不能再出第二次。 */
    @Test
    void aZeroMonthLeavesARowWithoutAReceivable() throws Exception {
        contract(contract, merchant, project, "turnover_only", 0, "2026-06-01");
        rule(contract, merchant, null, 12);

        JsonNode june = rent("2026-06", null);
        assertThat(june.path("amount_cent").asLong(-1)).isZero();
        assertThat(june.path("ar_ap_item_id").isNull()).isTrue();
        assertThat(june.path("turnover_share_cent").asLong(-1)).isZero();
        JsonNode july = rent("2026-07", REASON);
        assertThat(july.path("amount_cent").asLong(-1)).as("只收抽成、没有保底、没有参照").isZero();
        assertThat(rows("2026-07")).containsExactly(Map.of("amount_cent", 0L, "reflow_missing_reason", REASON));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE merchant_id = ?", Integer.class, merchant)).isZero();

        assertThat(refused(409, periodBills(contract, body("2026-07", REASON))).path("detail_code").asText()).isEqualTo("CONTRACT_RENT_ALREADY_BILLED");
        assertThat(ok(periodBills(contract, body("2026-07", null)))).as("不标的照旧跳过已出的").isEmpty();
        rent("2026-08", REASON);
    }

    /** 同一家店在两个综合体各有一份抽成合同：乙综合体标没回传，只看乙的账单。 */
    @Test
    void theReferenceStaysInsideTheSameComplex() throws Exception {
        contract(contract, merchant, project, "turnover_only", 0, "2026-06-01");
        rule(contract, merchant, 10000L, 12);
        reflow("order", "c", 180000, "2026-06");
        rent("2026-06", null);
        String second = "trm_prj2_" + s;
        project(second);
        contract(contract + "_b", merchant, second, "turnover_only", 0, "2026-07-01");
        rule(contract + "_b", merchant, 10000L, 12);
        finance = web.staff("trm_fin2_" + s, "staff", second, null, "finance.ar_ap.manage");

        assertThat(ok(periodBills(contract + "_b", body("2026-07", REASON))).path(0).path("amount_cent").asLong()).isEqualTo(2_000_000L);
    }

    /** 只有餐饮、零售店按抽成收租的合同能标；理由必填；单期租金挂账不收这一项。 */
    @Test
    void onlyReflowShopsOnTurnoverRentCanBeMarked() throws Exception {
        contract(contract, merchant, project, "fixed_only", 5000, "2026-04-01");
        assertThat(message(refused(400, periodBills(contract, body("2026-07", REASON))))).isEqualTo("固定租金合同不按营业额计租，不用标没按约定回传");
        String bar = "trm_bar_" + s;
        merchant(bar, "bar");
        contract(contract + "_bar", bar, project, "turnover_only", 0, "2026-07-01");
        rule(contract + "_bar", bar, 10000L, null);
        assertThat(message(refused(400, periodBills(contract + "_bar", body("2026-07", REASON))))).isEqualTo("只有餐饮、零售店能标没按约定回传");
        String shop = "trm_shop_" + s;
        merchant(shop, "retail");
        contract(contract + "_shop", shop, project, "turnover_only", 0, "2026-07-01");
        rule(contract + "_shop", shop, 10000L, 12);
        assertThat(message(refused(400, periodBills(contract + "_shop", body("2026-07", " "))))).isEqualTo("没按约定回传的理由未填写");
        assertThat(message(refused(400, post("/api/v1/contracts/" + contract + "_shop/rent-bills").content(json.writeValueAsString(body("2026-07", REASON))))))
                .isEqualTo("单期租金挂账不能标没按约定回传，请用按期出账");
        assertThat(ok(periodBills(contract + "_shop", body("2026-07", REASON))).path(0).path("amount_cent").asLong()).isEqualTo(2_000_000L);
    }

    // ---------- 1120-R1 参照期 ----------

    /** BSM:521、规矩 112：餐饮、零售合同的抽成规则必须填参照期和上下限；另一人复核时看得到，转正后随规则生效。 */
    @Test
    void theReferencePeriodIsPartOfTheRuleOfReflowShops() throws Exception {
        contract(contract, merchant, project, "turnover_only", 0, "2026-04-01");
        assertThat(message(refused(400, newRule(contract, merchant, null, null, null)))).contains("没按约定回传时的参照期（月）", "上限");
        refused(400, newRule(contract, merchant, 7, 1, 6));
        refused(400, newRule(contract, merchant, 3, null, null));
        refused(400, newRule(contract, merchant, 1, 0, 6));

        JsonNode draft = ok(newRule(contract, merchant, 12, 6, 24));
        assertThat(List.of(draft.path("reference_months").asInt(), draft.path("reference_months_min").asInt(), draft.path("reference_months_max").asInt()))
                .containsExactly(12, 6, 24);
        assertThat(summary(draft.path("id").asText())).contains("参照期=近 12 个月（下限 6，上限 24）");
        ok(post("/api/v1/settlement/config/turnover_rent_rule/" + draft.path("id").asText() + "/activate").content("{}"), reviewer());
        reflow("order", "a", 180000, "2026-04");
        rent("2026-04", null);
        assertThat(rent("2026-05", REASON).path("reference_months").asInt()).isEqualTo(12);
    }

    /** 酒吧这类平台自己收银的店没有回传，不填参照期；填了也不收。 */
    @Test
    void otherShopsHaveNoReferencePeriod() throws Exception {
        String bar = "trm_bar_" + s;
        merchant(bar, "bar");
        contract(contract, bar, project, "turnover_only", 0, "2026-04-01");
        assertThat(message(refused(400, newRule(contract, bar, 12, 6, 24)))).isEqualTo("只有餐饮、零售店的抽成规则填没按约定回传时的参照期");
        assertThat(ok(newRule(contract, bar, null, null, null)).path("reference_months").isNull()).isTrue();
    }

    // ---------- 1210-R1 比例、保底、分档金额的上下限 ----------

    /** BSM:521「超出该区间的配置一律拒绝生效，未填写上下限的参数不得上线」：每一档都核，提示里说清是第几档。 */
    @ParameterizedTest(name = "{0}＝{1} → {2}")
    @CsvSource({
            "rate_bps_min, , 第 1 档抽成比例（万分比）",
            "rate_bps_max, , 第 1 档抽成比例（万分比）",
            "rate_bps_max, 10001, 第 1 档抽成比例（万分比）",
            "tiers, 800 1000 8000, 第 3 档抽成比例（万分比）",
            "min_amount_cent, 50000000, 保底额（分）",
            "min_amount_max_cent, , 保底额（分）",
            "min_amount_cent, , 保底额（分）",
            "tier_upper_max_cent, 15000000, 第 2 档分档金额（分）",
            "tier_upper_min_cent, , 第 1 档分档金额（分）"})
    void aRuleOutsideItsBoundsIsRefused(String field, String value, String message) throws Exception {
        contract(contract, merchant, project, "turnover_only", 0, "2026-04-01");
        Map<String, Object> body = boundedRule();
        body.put(field, "tiers".equals(field) ? tiers(800, 1000, 8000) : value == null ? null : (Object) Long.valueOf(value));

        JsonNode refused = refused(400, post("/api/v1/finance/turnover-rent/rules").content(json.writeValueAsString(body)));

        assertThat(refused.path("detail_code").asText()).isEqualTo("VALIDATION_FAILED");
        assertThat(message(refused)).startsWith(message);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM turnover_rent_rules WHERE merchant_id = ?", Integer.class, merchant)).isZero();
    }

    /** 正好等于上限或下限的收；复核人看得到各档比例和三对上下限；转正后照旧：营业额 50,000 元抽成 4,000 元，低于保底，收 5,000 元。 */
    @Test
    void aRuleOnItsBoundsIsReviewedWithThemAndBillsAsBefore() throws Exception {
        contract(contract, merchant, project, "turnover_only", 0, "2026-04-01");
        Map<String, Object> body = boundedRule();
        body.putAll(Map.of("rate_bps_min", 800, "rate_bps_max", 1200, "min_amount_min_cent", 500_000, "min_amount_max_cent", 500_000,
                "tier_upper_min_cent", 10_000_000, "tier_upper_max_cent", 20_000_000));
        JsonNode draft = ok(post("/api/v1/finance/turnover-rent/rules").content(json.writeValueAsString(body)));
        assertThat(List.of(draft.path("rate_bps_min").asInt(), draft.path("rate_bps_max").asInt(), draft.path("min_amount_min_cent").asInt(),
                draft.path("min_amount_max_cent").asInt(), draft.path("tier_upper_min_cent").asInt(), draft.path("tier_upper_max_cent").asInt()))
                .containsExactly(800, 1200, 500_000, 500_000, 10_000_000, 20_000_000);
        String id = draft.path("id").asText();
        assertThat(summary(id)).contains("抽成=第 1 档 8.00%（至 100000.00 元）、第 2 档 10.00%（至 200000.00 元）、第 3 档 12.00%",
                "抽成比例下限 8.00%，上限 12.00%", "保底=5000.00 元（下限 5000.00 元，上限 5000.00 元）", "分档金额下限 100000.00 元，上限 200000.00 元");

        ok(post("/api/v1/settlement/config/turnover_rent_rule/" + id + "/activate").content("{}"), reviewer());
        reflow("order", "a", 50000, "2026-04");
        assertThat(rent("2026-04", null).path("amount_cent").asLong()).isEqualTo(500_000L);
    }

    /** 只有一档就没有分档金额，那一对不用填，填了也不存；没有保底的不用填保底上下限，摘要里也不写。 */
    @Test
    void aSingleTierRuleHasNoTierAmountBounds() throws Exception {
        contract(contract, merchant, project, "turnover_only", 0, "2026-04-01");
        Map<String, Object> body = boundedRule();
        body.put("tiers", tiers(800));
        for (String field : List.of("min_amount_cent", "min_amount_min_cent", "min_amount_max_cent", "tier_upper_min_cent")) {
            body.remove(field);
        }
        JsonNode draft = ok(post("/api/v1/finance/turnover-rent/rules").content(json.writeValueAsString(body)));
        assertThat(draft.path("tier_upper_max_cent").isNull()).isTrue();
        assertThat(summary(draft.path("id").asText())).contains("抽成=第 1 档 8.00%（抽成比例下限 5.00%，上限 15.00%）")
                .doesNotContain("保底").doesNotContain("分档金额");
    }

    // ---------- 1120-R4 商户看到的明细 ----------

    /** BSM:1324：商户老板在明细里看得到这个月为什么这样收；综合账单仍并成一行租金，正常月份名目不变。 */
    @Test
    void theMerchantSeesHowTheMissingMonthWasCharged() throws Exception {
        contract(contract, merchant, project, "turnover_only", 0, "2026-05-01");
        rule(contract, merchant, 10000L, 2);
        reflow("order", "b", 180000, "2026-05");
        reflow("order", "c", 50000, "2026-06");
        for (String month : List.of("2026-05", "2026-06")) {
            rent(month, null);
        }
        for (String month : List.of("2026-07", "2026-08")) {
            rent(month, REASON);
        }
        jdbc.update("UPDATE internal_payable_schedules SET visible_at = now() - interval '1 day' WHERE ar_ap_item_id IN"
                + " (SELECT id FROM ar_ap_items WHERE merchant_id = ?)", merchant);
        RequestPostProcessor owner = web.staff("trm_own_" + s, "staff", project, merchant, "merchant.billing.view");

        assertThat(rentEntries(owner, "2026-06")).containsExactly("营业额抽成租金");
        assertThat(rentEntries(owner, "2026-07"))
                .containsExactly("营业额抽成租金（本月收银没按约定回传，按保底额加近 2 个月里 2026-05 的抽成额 18,000.00 元计收）");
        assertThat(rentEntries(owner, "2026-08")).containsExactly("营业额抽成租金（本月收银没按约定回传，按保底额的两倍计收）");
        JsonNode lines = ok(get("/api/v1/merchant-portal/fee-statement").param("month", "2026-07"), owner).path("bill").path("lines");
        assertThat(lines).hasSize(1);
        assertThat(lines.path(0).path("fee_name").asText()).isEqualTo("营业额抽成租金");
    }

    // ---------- 造数与请求 ----------

    private void project(String id) {
        MerchantFeeScheduleFixture.seed(jdbc, id);
        jdbc.update("INSERT INTO projects(id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                id, "没回传计租综合体" + id.substring(id.lastIndexOf('_') + 1) + ++seq);
    }

    private void merchant(String id, String type) {
        jdbc.update("INSERT INTO merchants(id, merchant_name, merchant_type, status, project_id, created_at, updated_at) VALUES (?, ?, ?, 'active', ?, now(), now())",
                id, "没回传计租商户" + s + ++seq, type, project);
    }

    private void contract(String id, String shop, String complex, String mode, long baseRentYuan, String from) {
        jdbc.update("""
                INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date,
                    lifecycle_status, project_id, rent_terms, created_at, updated_at)
                VALUES (?, ?, 'subj', 'subj', ?, DATE '2027-12-31', 'effective', ?, ?::jsonb, now(), now())""",
                id, shop, LocalDate.parse(from), complex, "{\"rentBillingMode\":\"" + mode + "\",\"baseRentCent\":" + baseRentYuan * 100 + "}");
    }

    /** 已转正的 10% 抽成规则；起日早于合同，只看合同生效以后的月份。 */
    private void rule(String contractId, String shop, Long minimumYuan, Integer months) {
        jdbc.update("""
                INSERT INTO turnover_rent_rules (id, contract_id, merchant_id, rule_name, rate_bps, min_amount_cent, effective_from, status, is_draft,
                    reference_months, reference_months_min, reference_months_max)
                VALUES (?, ?, ?, '没回传计租规则', 1000, ?, DATE '2020-01-01', 'active', FALSE, ?, ?, ?)""",
                contractId + "_rule", contractId, shop, minimumYuan == null ? null : minimumYuan * 100, months, months == null ? null : 1,
                months == null ? null : 24);
    }

    /** 餐饮收银回流一笔订单（或按同一单号退款），记在该月 15 日。 */
    private String reflow(String type, String tag, long yuan, String month) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("idempotency_key", key(), "provider_code", "trm-pos-" + s, "business_type", "catering",
                "sync_type", type, "external_business_id", type + "-" + tag + "-" + s, "status", "synced", "amount_cent", yuan * 100, "currency", "CNY",
                "channel", "meituan", "merchant_id", merchant));
        body.put("external_channel_order_id", "ch-" + type + "-" + tag + "-" + s);
        if ("refund".equals(type)) {
            body.put("original_external_business_id", "order-" + tag + "-" + s);
        }
        String id = ok(post("/api/v1/integration/order-syncs").content(json.writeValueAsString(body)),
                web.staff("trm_adm_" + s, "platform_admin", project, null, "integration.order_sync.manage")).path("id").asText();
        jdbc.update("UPDATE integration_order_syncs SET created_at = CAST(? AS timestamptz), updated_at = CAST(? AS timestamptz) WHERE id = ?",
                month + "-15 12:00:00+08", month + "-15 12:00:00+08", id);
        return id;
    }

    private Map<String, Object> body(String period, String reason) {
        Map<String, Object> body = new HashMap<>(Map.of("idempotency_key", key(), "period", period));
        if (reason != null) {
            body.put("reflow_missing_reason", reason);
        }
        return body;
    }

    private MockHttpServletRequestBuilder periodBills(String contractId, Map<String, Object> body) throws Exception {
        return post("/api/v1/contracts/" + contractId + "/period-bills").content(json.writeValueAsString(body));
    }

    /** 「排租金应收」出一期，返回唯一那张租金账单。 */
    private JsonNode rent(String period, String reason) throws Exception {
        JsonNode bills = ok(periodBills(contract, body(period, reason)));
        assertThat(bills).as(period + " 只出一张租金账单").hasSize(1);
        return bills.path(0);
    }

    private List<Map<String, Object>> rows(String period) {
        return jdbc.queryForList("SELECT amount_cent, reflow_missing_reason FROM contract_rent_bills WHERE contract_id = ? AND period = ?", contract, period);
    }

    private MockHttpServletRequestBuilder newRule(String contractId, String shop, Integer months, Integer min, Integer max) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("idempotency_key", key(), "contract_id", contractId, "merchant_id", shop,
                "rule_name", "没回传参照期规则", "min_amount_cent", 1_000_000, "effective_from", "2026-04-01", "tiers", tiers(1000)));
        body.putAll(Map.of("rate_bps_min", 500, "rate_bps_max", 1500, "min_amount_min_cent", 0, "min_amount_max_cent", 2_000_000));
        body.put("reference_months", months);
        body.put("reference_months_min", min);
        body.put("reference_months_max", max);
        return post("/api/v1/finance/turnover-rent/rules").content(json.writeValueAsString(body));
    }

    /** 三档 8%、10%、12%（10 万、20 万分档），保底 5,000 元，参照期和三对上下限齐全。 */
    private Map<String, Object> boundedRule() {
        Map<String, Object> body = new HashMap<>(Map.of("idempotency_key", key(), "contract_id", contract, "merchant_id", merchant,
                "rule_name", "上下限规则", "effective_from", "2026-04-01", "reference_months", 12, "reference_months_min", 6, "reference_months_max", 24,
                "tiers", tiers(800, 1000, 1200)));
        body.putAll(Map.of("min_amount_cent", 500_000, "rate_bps_min", 500, "rate_bps_max", 1500, "min_amount_min_cent", 300_000,
                "min_amount_max_cent", 1_000_000, "tier_upper_min_cent", 5_000_000, "tier_upper_max_cent", 30_000_000));
        return body;
    }

    /** 每档 10 万元往上递增，末档不封顶。 */
    private static List<Map<String, Object>> tiers(int... rates) {
        List<Map<String, Object>> tiers = new ArrayList<>();
        for (int i = 0; i < rates.length; i++) {
            tiers.add(i == rates.length - 1 ? Map.of("rate_bps", rates[i]) : Map.of("rate_bps", rates[i], "upper_bound_cent", 10_000_000 * (i + 1)));
        }
        return tiers;
    }

    private RequestPostProcessor reviewer() throws Exception {
        return web.staff("trm_rev_" + s, "staff", project, null, "settlement.config.manage", "settlement.config.view");
    }

    /** 待复核清单里这条草案的摘要。 */
    private String summary(String ruleId) throws Exception {
        String summary = null;
        for (JsonNode row : ok(get("/api/v1/settlement/config/overview"), reviewer()).path("pending_drafts")) {
            summary = ruleId.equals(row.path("id").asText()) ? row.path("summary").asText() : summary;
        }
        return summary;
    }

    private List<String> rentEntries(RequestPostProcessor owner, String month) throws Exception {
        List<String> names = new ArrayList<>();
        ok(get("/api/v1/merchant-portal/fee-statement").param("month", month), owner).path("entries").forEach(row -> names.add(row.path("fee_name").asText()));
        return names;
    }

    private JsonNode ok(MockHttpServletRequestBuilder request) throws Exception {
        return ok(request, finance);
    }

    private JsonNode ok(MockHttpServletRequestBuilder request, RequestPostProcessor who) throws Exception {
        return send(200, request, who).path("data");
    }

    private JsonNode refused(int status, MockHttpServletRequestBuilder request) throws Exception {
        return send(status, request, finance);
    }

    private static String message(JsonNode refused) {
        return refused.path("message").asText();
    }

    private JsonNode send(int status, MockHttpServletRequestBuilder request, RequestPostProcessor who) throws Exception {
        var response = mvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON)).andReturn().getResponse();
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(status);
        return json.readTree(text);
    }

    private String key() {
        return "trm-" + s + "-" + ++seq;
    }
}
