package com.complex.platform.contract;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.support.ContractProdFlowFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DV 段第 485 条（BSM:1348「合同约定的租金递增幅度、免租期、交付日（即起租日）、装修截止日，均须录入系统供系统自动计算账目之用，系统只据以
 * 计算、不对约定本身作判断」；PGM:540「租金支持递增与免租期」；BSM:1324「我的合同（关键条款、租期、到期情况）」；规矩 67「合同免租期按起止日期录，
 * 免租期覆盖的那几天当月租金按天折算；其余月份（含生效首月）照旧按整月收」；规矩 45）：
 * <ul>
 *   <li>485-R2：起草带免租起止日与递增（嵌套键蛇形），审批生效后逐月出账——免租跨月按当月实际天数折算、覆盖整月为 0，只免租金、车位月租照收；
 *       递增周期自生效月起算、免租月计入；草稿编辑传 null 即删键；免租起止只填一项或止日早于起日 400；</li>
 *   <li>485-R3（JDV-48）：生效时约定了免租期的自动生成「免租期结束」合同关键日期（日期＝免租止日），没约定的不生成；</li>
 *   <li>485-R1（JDV-29）：商户「我的合同」带出免租期与租金递增。</li>
 * </ul>
 *
 * <p>prod 档：账号走真实网页登录，起草、提交、逐节点审批、生效、草稿编辑都经真实接口与蛇形键（ContractProdFlowFixture），夹具随测试事务回滚。
 * 日期一律固定（2027 年起），不随运行时刻变化；400 各自单独一个用例。</p>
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
class ContractRentFreeAndIncreaseProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ContractFeePlans plans;

    private ContractProdFlowFixture flow;

    @BeforeEach
    void seed() throws Exception {
        flow = new ContractProdFlowFixture(mockMvc, jdbc, json);
    }

    /**
     * 485-R2、485-R3：月租 1000 元、车位月租 200 元，免租 2027-03-20 至 2027-05-04，每 6 个月递增 10%，2027-03-01 生效。生效后 3 月租金收 19/31、
     * 4 月整月免租不出账、5 月收 27/31，6～8 月整月，9 月起 1100 元；4 月车位月租照收；自动生成「免租期结束」关键日期 2027-05-04。
     * 改前起止日不参与计算、嵌套键 every_months 读不到（按 12 个月）：3 月租金断言红。
     */
    @Test
    void rentFreeProratedByDayAndIncreaseBilledAfterActivation() throws Exception {
        String shop = flow.shop("ra", 50);
        Map<String, Object> terms = new LinkedHashMap<>();
        terms.put("base_rent_cent", ContractProdFlowFixture.BASE_RENT_CENT);
        terms.put("parking_monthly_cent", 20000L);
        terms.put("rent_free_start", "2027-03-20");
        terms.put("rent_free_end", "2027-05-04");
        terms.put("increase", Map.of("mode", "ratio", "value", 0.1, "every_months", 6));
        String contract = flow.draft(terms, LocalDate.of(2027, 3, 1), LocalDate.of(2028, 2, 29), shop);
        flow.approveAll(flow.submit(contract));
        flow.activate(contract);

        assertThat(jdbc.queryForObject("SELECT count(*) FROM contract_rent_bills WHERE contract_id=? AND ar_ap_item_id IS NOT NULL",
                Integer.class, contract)).as("激活合同先登记整期计划，不能一次挂出所有月份应收").isZero();
        com.complex.platform.finance.MerchantFeeScheduleFixture.seed(jdbc, flow.project);
        com.complex.platform.support.InternalPayDayFixtures.allWorking(jdbc, LocalDate.of(2027, 4, 1), LocalDate.of(2027, 6, 1));
        java.time.Instant issue = LocalDate.of(2027, 4, 3).atTime(18, 0).atZone(com.complex.platform.common.LocalZone.ID).toInstant();
        plans.issueDue(issue.minus(1, java.time.temporal.ChronoUnit.DAYS));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM contract_fee_plans WHERE contract_id=? AND ar_ap_item_id IS NOT NULL",
                Integer.class, contract)).isZero();
        plans.issueDue(issue);
        plans.issueDue(issue);
        assertThat(jdbc.queryForList("""
                SELECT p.period || ':' || p.fee_type FROM contract_fee_plans p JOIN ar_ap_items a ON a.id=p.ar_ap_item_id
                  JOIN internal_payable_schedules s ON s.ar_ap_item_id=a.id
                 WHERE p.contract_id=? AND p.billed_at IS NOT NULL AND a.amount_cent=p.amount_cent
                   AND a.accounting_period=p.period AND s.route='merchant_fee' AND s.scheduled_due_date=a.due_date
                   AND a.due_date>DATE '2027-04-03'
                """, String.class, contract)).containsExactlyInAnyOrder("2027-03:rent", "2027-03:parking_monthly");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE merchant_id=? AND source_type IN ('contract_rent','contract_parking_monthly')",
                Integer.class, flow.merchant)).isEqualTo(2);
        Map<String, Long> rent = bills(contract, "rent");
        assertThat(rent.get("2027-03")).as("3 月 20 日起免租：收 19/31").isEqualTo(61290L);
        assertThat(rent).as("4 月整月免租：为 0 不出账").doesNotContainKey("2027-04");
        assertThat(rent.get("2027-05")).as("免租到 5 月 4 日：收 27/31").isEqualTo(87097L);
        assertThat(rent.get("2027-06")).as("免租期外整月").isEqualTo(100000L);
        assertThat(rent.get("2027-08")).as("满 6 个月前不递增").isEqualTo(100000L);
        assertThat(rent.get("2027-09")).as("自生效月起满 6 个月递增 10%（免租月计入周期）").isEqualTo(110000L);
        assertThat(rent.get("2028-02")).isEqualTo(110000L);
        assertThat(bills(contract, "parking_monthly")).as("只免租金，免租期车位月租照收").containsEntry("2027-04", 20000L);
        assertThat(jdbc.queryForList("SELECT date_type || '|' || source_type || '|' || status || '|' || due_date || '|' || title"
                + " FROM contract_key_dates WHERE contract_id = ?", String.class, contract))
                .as("生效时自动生成「免租期结束」提醒，日期＝免租止日").containsExactly("rent_free_end|contract|active|2027-05-04|免租期结束");
    }

    /**
     * 485-R2（规矩 67「其余月份（含生效首月）照旧按整月收」）：2027-03-15 生效、没约定免租、按定额每 12 个月加 500 元——生效首月整月，
     * 2028-03 起 1500 元；没约定免租的不生成「免租期结束」提醒（守护）。
     */
    @Test
    void noRentFreeBillsWholeMonthsAndAmountIncreaseWithoutReminder() throws Exception {
        String shop = flow.shop("rb", 40);
        String contract = flow.draft(Map.of("base_rent_cent", ContractProdFlowFixture.BASE_RENT_CENT,
                "increase", Map.of("mode", "amount", "value", 50000, "every_months", 12)),
                LocalDate.of(2027, 3, 15), LocalDate.of(2028, 3, 14), shop);
        flow.approveAll(flow.submit(contract));
        flow.activate(contract);

        Map<String, Long> rent = bills(contract, "rent");
        assertThat(rent.get("2027-03")).as("生效首月整月").isEqualTo(100000L);
        assertThat(rent.get("2028-02")).isEqualTo(100000L);
        assertThat(rent.get("2028-03")).as("满 12 个月按定额加 500 元").isEqualTo(150000L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM contract_key_dates WHERE contract_id = ? AND date_type = 'rent_free_end'",
                Integer.class, contract)).as("没约定免租不生成提醒").isZero();
    }

    /**
     * 485-R2：起草时递增嵌套键蛇形（every_months）存为驼峰；草稿编辑传 rent_free_start、rent_free_end、increase、fitout_deadline 为 null，
     * 四个键都从条款删除、回到「未约定」，月租不动。改前嵌套键原样存蛇形、null 存成 JSON null：断言红。
     */
    @Test
    void draftEditClearsRentFreeAndIncrease() throws Exception {
        String shop = flow.shop("rc", 30);
        Map<String, Object> terms = new LinkedHashMap<>();
        terms.put("base_rent_cent", ContractProdFlowFixture.BASE_RENT_CENT);
        terms.put("rent_free_start", "2027-03-01");
        terms.put("rent_free_end", "2027-03-31");
        terms.put("increase", Map.of("mode", "ratio", "value", 0.05, "every_months", 6));
        terms.put("fitout_deadline", "2027-03-31");
        String contract = flow.draft(terms, LocalDate.of(2027, 3, 1), LocalDate.of(2028, 2, 29), shop);
        assertThat(jdbc.queryForObject("SELECT rent_terms->'increase'->>'everyMonths' FROM contracts WHERE id = ?", String.class, contract))
                .as("嵌套键归一为驼峰").isEqualTo("6");

        Map<String, Object> cleared = new HashMap<>();
        cleared.put("base_rent_cent", ContractProdFlowFixture.BASE_RENT_CENT);
        cleared.put("rent_free_start", null);
        cleared.put("rent_free_end", null);
        cleared.put("increase", null);
        cleared.put("fitout_deadline", null);
        flow.post(flow.drafter, "/api/v1/contracts/" + contract + "/rent-terms", Map.of("idempotency_key", flow.key("edit"),
                "rent_terms", cleared));
        assertThat(jdbc.queryForObject("SELECT jsonb_exists(rent_terms, 'rentFreeStart') OR jsonb_exists(rent_terms, 'rentFreeEnd')"
                + " OR jsonb_exists(rent_terms, 'increase') OR jsonb_exists(rent_terms, 'fitoutDeadline') FROM contracts WHERE id = ?",
                Boolean.class, contract)).as("传 null 即删键").isFalse();
        assertThat(jdbc.queryForObject("SELECT (rent_terms->>'baseRentCent')::bigint FROM contracts WHERE id = ?", Long.class, contract))
                .isEqualTo(ContractProdFlowFixture.BASE_RENT_CENT);
    }

    /** 485-R1（JDV-29、J440-04 同类；BSM:1324）：商户「我的合同」带出免租起止日与租金递增。改前不带：断言红。 */
    @Test
    void merchantSeesRentFreeAndIncreaseInMyContracts() throws Exception {
        String shop = flow.shop("rd", 30);
        Map<String, Object> terms = new LinkedHashMap<>();
        terms.put("base_rent_cent", ContractProdFlowFixture.BASE_RENT_CENT);
        terms.put("rent_free_start", "2027-03-20");
        terms.put("rent_free_end", "2027-05-04");
        terms.put("increase", Map.of("mode", "ratio", "value", 0.05, "every_months", 12));
        String contract = flow.draft(terms, LocalDate.of(2027, 3, 1), LocalDate.of(2028, 2, 29), shop);
        var merchantStaff = new WebLoginFixture(mockMvc, jdbc).staff("u_rf_m_" + System.nanoTime(), "staff", null, flow.merchant,
                "contract.view");

        JsonNode mine = null;
        for (JsonNode item : flow.get(merchantStaff, "/api/v1/merchant-portal/contracts").path("items")) {
            if (contract.equals(item.path("id").asText())) {
                mine = item;
            }
        }
        assertThat(mine).as("我的合同列出本合同").isNotNull();
        assertThat(mine.path("rent_free_start").asText()).isEqualTo("2027-03-20");
        assertThat(mine.path("rent_free_end").asText()).isEqualTo("2027-05-04");
        assertThat(mine.path("increase").path("mode").asText()).isEqualTo("ratio");
        assertThat(mine.path("increase").path("value").asDouble()).isEqualTo(0.05);
    }

    /** 485-R2（规矩 67 按起止日期录）：免租期只填起日 400，中文提示。改前照存、200。 */
    @Test
    void draftRejectsUnpairedRentFreeDates() throws Exception {
        assertRejected(draftWith(Map.of("base_rent_cent", ContractProdFlowFixture.BASE_RENT_CENT, "rent_free_start", "2027-03-20")),
                "免租期须同时填写起日和止日");
    }

    /** 485-R2：免租止日早于起日 400，中文提示（不核是否落在租期内，JDV-28）。改前照存、200。 */
    @Test
    void draftRejectsRentFreeEndBeforeStart() throws Exception {
        assertRejected(draftWith(Map.of("base_rent_cent", ContractProdFlowFixture.BASE_RENT_CENT, "rent_free_start", "2027-05-04",
                "rent_free_end", "2027-03-20")), "免租期止日不能早于起日");
    }

    // ---------- 工具 ----------

    /** 该合同某费目未作废账单：账期 → 金额（分）。 */
    private Map<String, Long> bills(String contract, String feeType) {
        Map<String, Long> out = new TreeMap<>();
        jdbc.queryForList("SELECT period, amount_cent FROM contract_rent_bills WHERE contract_id = ? AND fee_type = ? AND voided_at IS NULL",
                contract, feeType).forEach(r -> out.put((String) r.get("period"), ((Number) r.get("amount_cent")).longValue()));
        return out;
    }

    private MvcResult draftWith(Map<String, Object> rentTerms) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", flow.key("draft"));
        body.put("merchant_id", flow.merchant);
        body.put("contract_subject_id", flow.subject);
        body.put("settlement_subject_id", flow.subject);
        body.put("effective_date", "2027-03-01");
        body.put("expiry_date", "2028-02-29");
        body.put("rent_terms", rentTerms);
        body.put("project_id", flow.project);
        body.put("space_ids", List.of(flow.shop("rx", 30)));
        return mockMvc.perform(MockMvcRequestBuilders.post("/api/v1/contracts").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)).with(flow.drafter)).andReturn();
    }

    private void assertRejected(MvcResult result, String message) throws Exception {
        String text = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as(text).isEqualTo(400);
        assertThat(json.readTree(text).path("message").asText()).isEqualTo(message);
    }
}
