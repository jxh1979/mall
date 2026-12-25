package com.complex.platform.finance;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.complex.platform.common.LocalZone;
import com.complex.platform.contract.ContractFeePlans;
import com.complex.platform.contract.ContractRepository;
import com.complex.platform.support.ContractProdFlowFixture;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1115、1116 条（BSM:1689「物业费按“每平米固定单价 × 商户计租面积”按自然月计费，首期与末期按实际占用天数折算（当月天数为分母），
 * 经批准的面积变更按变更生效日拆分前后两段分别计算」；BSM:1759 按项目公司、按商户逐户生成）：计租面积记在合同上，物业费按天、按段出账。
 * 合同走起草、审批、生效、变更、退租的真实接口，物业费用网页登录的财务账号出；单价 25 元每平方米，账期都是已经过完的月份，夹具随事务回滚。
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
class PropertyFeeProrationProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    private static final String BILLS = "/api/v1/finance/property-fee/bills";
    private static final String AREAS = "/api/v1/finance/property-fee/areas?project_id=%s&period=%s";
    private static final LocalDate START = LocalDate.of(2026, 3, 1);
    private static final LocalDate END = LocalDate.of(2030, 12, 31);

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ContractFeePlans feePlans;
    @Autowired private ContractRepository contracts;

    private ContractProdFlowFixture flow;
    private RequestPostProcessor finance;

    @BeforeEach
    void seed() throws Exception {
        flow = new ContractProdFlowFixture(mockMvc, jdbc, json);
        MerchantFeeScheduleFixture.seed(jdbc, flow.project);
        finance = flow.staff("fin", "finance.property_fee.manage");
        rate("now", 2500, null, "active");
    }

    // ---------- 1115-R2 按天出账 ----------

    @Test
    @DisplayName("3 月 20 日生效：3 月只收 12 天，4 月收整月；分段写明起止日、天数、面积；商户档案里的面积不用来收费")
    void firstMonthIsBilledByDays() throws Exception {
        jdbc.update("UPDATE merchants SET area_square_meter = 100 WHERE id = ?", flow.merchant);
        String contract = lease(flow.merchant, "a", LocalDate.of(2026, 3, 20), 100);

        JsonNode march = bill("2026-03", flow.merchant).path(0);

        assertThat(march.path("amount_cent").asLong()).isEqualTo(96774L);
        assertThat(march.path("area_square_meter").decimalValue()).isEqualByComparingTo("100");
        assertThat(segments(march)).containsExactly(contract + " 2026-03-20 2026-03-31 12 100 96774");
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM ar_ap_items WHERE id = ?", Long.class, march.path("ar_ap_item_id").asText()))
                .isEqualTo(96774L);
        assertThat(bill("2026-04", flow.merchant).path(0).path("amount_cent").asLong()).isEqualTo(250000L);
        assertThat(bill("2026-03", flow.merchant)).as("同一个月再点一次不多出").isEmpty();
        assertThat(count("property_fee_bills")).isEqualTo(2);
    }

    @Test
    @DisplayName("6 月 15 日退租：退租还在审时出 6 月就只收 15 天，7 月点名说当月不在租；退租被驳回的照整月收")
    void moveOutDayEndsTheLastMonth() throws Exception {
        lease(flow.merchant, "a", START, 100);
        String leaving = flow.merchant;
        exit(leaving, LocalDate.of(2026, 6, 15));
        String staying = flow.tenant("留下的店");
        lease(staying, "b", START, 100);
        flow.reject(exit(staying, LocalDate.of(2026, 6, 15)));

        assertThat(amounts(bill("2026-06", leaving, staying))).containsExactly(125000L, 250000L);
        assertThat(refused("2026-07", leaving).path("message").asText()).contains("当月不在租");
    }

    @Test
    @DisplayName("本月还没过完不能出账，库里没有账单")
    void thisMonthCannotBeBilledYet() throws Exception {
        lease(flow.merchant, "a", START, 100);

        assertThat(refused(YearMonth.now(LocalZone.ID).toString(), flow.merchant).path("detail_code").asText()).isEqualTo("PROPERTY_FEE_PERIOD_NOT_ENDED");
        assertThat(count("property_fee_bills")).isZero();
    }

    @Test
    @DisplayName("没有合同、合同没登记面积、面积登记为 0 的店逐家点名，混在一批里时别的店也没出")
    void shopsThatCannotBeBilledAreNamedAndNothingIsBilled() throws Exception {
        String noContract = flow.tenant("没签约的店");
        String noArea = flow.tenant("没面积的店");
        String zero = flow.tenant("只租车位的店");
        lease(flow.merchant, "a", START, 100);
        lease(zero, "z", START, 0);
        jdbc.update("UPDATE contracts SET rent_terms = rent_terms - 'resolvedAreaSqm' WHERE id = ?", lease(noArea, "n", START, 80));

        JsonNode body = refused("2026-06", flow.merchant, noContract, noArea, zero);

        assertThat(body.path("detail_code").asText()).isEqualTo("PROPERTY_FEE_MERCHANT_NOT_BILLABLE");
        assertThat(body.path("message").asText()).contains("没签约的店（没有生效合同）", "没面积的店（合同没登记计租面积）", "只租车位的店（面积登记为 0，不收物业费）")
                .doesNotContain("合同流水商户");
        assertThat(count("property_fee_bills")).isZero();
        assertThat(amounts(bill("2026-06", flow.merchant))).containsExactly(250000L);
    }

    @Test
    @DisplayName("6 月 1 日起单价改 30 元，之后补出 5 月仍按 25 元")
    void lateBillingUsesTheRateOfThatMonth() throws Exception {
        jdbc.update("UPDATE property_fee_rates SET status = 'inactive', activated_at = '2026-01-01', updated_at = '2026-06-01' WHERE project_id = ?",
                flow.project);
        rate("next", 3000, LocalDate.of(2026, 6, 1), "active");
        lease(flow.merchant, "a", START, 100);

        assertThat(amounts(bill("2026-05", flow.merchant))).containsExactly(250000L);
        assertThat(amounts(bill("2026-06", flow.merchant))).containsExactly(300000L);
    }

    @Test
    @DisplayName("一家店两份租约合成一张账单；其中一份 6 月 15 日退租，只折那一份")
    void twoLeasesOfOneShopAddUp() throws Exception {
        String leaving = lease(flow.merchant, "a", START, 100);
        lease(flow.merchant, "b", START, 80);

        assertThat(amounts(bill("2026-05", flow.merchant))).containsExactly(450000L);
        exitContract(leaving, LocalDate.of(2026, 6, 15));
        JsonNode june = bill("2026-06", flow.merchant).path(0);
        assertThat(june.path("amount_cent").asLong()).isEqualTo(325000L);
        assertThat(june.path("segments")).hasSize(2);
        assertThat(june.path("area_square_meter").decimalValue()).as("月底那天还在租的面积").isEqualByComparingTo("80");
    }

    // ---------- 1206-R1 合同不收写死的物业费 ----------

    @Test
    @DisplayName("起草、改草稿、租金调整带写死的每月物业费都拒收并说清怎么出；填 0 照收，7 月只有按单价出的那一张 1250 元")
    void aFixedMonthlyPropertyFeeIsRefused() throws Exception {
        InternalPayDayFixtures.allWorking(jdbc, START, LocalDate.of(2026, 12, 31));
        String space = flow.shop("f", 50);
        Map<String, Object> draft = Map.of("idempotency_key", flow.key("draft"), "merchant_id", flow.merchant, "contract_subject_id", flow.subject,
                "settlement_subject_id", flow.subject, "effective_date", "2026-07-01", "expiry_date", "2030-12-31", "project_id", flow.project,
                "space_ids", List.of(space), "rent_terms", Map.of("base_rent_cent", 100000L, "property_fee_cent", 20000L));
        JsonNode refused = refused(flow.drafter, "/api/v1/contracts", draft, 400);
        assertThat(refused.path("detail_code").asText()).isEqualTo("VALIDATION_FAILED");
        assertThat(refused.path("message").asText()).contains("单价", "计租面积");

        String contract = flow.draft(Map.of("base_rent_cent", 100000L, "property_fee_cent", 0), LocalDate.of(2026, 7, 1), END, space);
        assertThat(refused(flow.drafter, "/api/v1/contracts/" + contract + "/rent-terms", Map.of("idempotency_key", flow.key("edit"),
                "rent_terms", Map.of("property_fee_cent", 20000L)), 400).path("message").asText()).contains("单价");
        flow.approveAll(flow.submit(contract));
        flow.activate(contract);
        assertThat(refused(flow.drafter, "/api/v1/contracts/" + contract + "/changes", changeBody("rent_change",
                Map.of("base_rent_cent", 120000L, "property_fee_cent", 20000L)), 400).path("message").asText()).contains("单价");

        feePlans.issueDue(LocalDate.of(2026, 8, 3).atTime(18, 0).atZone(LocalZone.ID).toInstant());
        assertThat(amounts(bill("2026-07", flow.merchant))).containsExactly(125000L);
        assertThat(monthly("2026-07")).containsExactly("contract_rent 100000", "property_fee 125000");
    }

    @Test
    @DisplayName("6 月 15 日退租：物业费按天折，租金、车位月租照收整月；再跑一次不多挂")
    void onlyThePropertyFeeIsProratedInTheExitMonth() throws Exception {
        InternalPayDayFixtures.allWorking(jdbc, START, LocalDate.of(2026, 12, 31));
        String contract = signed(flow.merchant, Map.of("base_rent_cent", 100000L, "parking_monthly_cent", 30000L), LocalDate.of(2026, 6, 1),
                flow.shop("a", 100));
        exitContract(contract, LocalDate.of(2026, 6, 15));
        bill("2026-06", flow.merchant);
        for (int i = 0; i < 2; i++) {
            feePlans.issueDue(LocalDate.of(2026, 7, 3).atTime(18, 0).atZone(LocalZone.ID).toInstant());
        }

        assertThat(monthly("2026-06")).containsExactly("contract_parking_monthly 30000", "contract_rent 100000", "property_fee 125000");
    }

    /** 本店某月挂的应收：来源 金额。 */
    private List<String> monthly(String month) {
        return jdbc.queryForList("SELECT source_type || ' ' || amount_cent FROM ar_ap_items WHERE merchant_id = ? AND accounting_period = ?"
                + " AND source_type <> 'contract_deposit' ORDER BY 1", String.class, flow.merchant, month);
    }

    // ---------- 1116-R1 计租面积记在合同上 ----------

    @Test
    @DisplayName("起草登记了就用登记的；没登记按所租商铺摊位合计，车位不算；只租车位的记 0；铺位没登记面积的能生效，出账时点名")
    void areaComesFromTheContractOrFromTheLetShops() throws Exception {
        String registered = signed(flow.merchant, Map.of("base_rent_cent", 100000L, "resolved_area_sqm", 95.5), START, flow.shop("a", 100));
        String byShop = flow.tenant("按铺位算的店");
        String summed = signed(byShop, Map.of("base_rent_cent", 100000L), START, flow.shop("b", 60), flow.space("bb", "booth", 40), flow.space("bp", "parking", 30));
        String parkingOnly = flow.tenant("只租车位的店");
        String zero = signed(parkingOnly, Map.of("base_rent_cent", 100000L), START, flow.space("p", "parking", 30));
        String noArea = flow.tenant("铺位没量过的店");
        String unmeasured = flow.shop("n", 80);
        jdbc.update("UPDATE spaces SET area_square_meter = NULL WHERE id = ?", unmeasured);
        String blank = signed(noArea, Map.of("base_rent_cent", 100000L), START, flow.shop("nn", 50), unmeasured);

        assertThat(List.of(registered, summed, zero).stream().map(this::area).toList()).containsExactly("95.5", "100.00", "0");
        assertThat(area(blank)).as("有一间没量过就不按部分面积收").isNull();
        assertThat(amounts(bill("2026-06", flow.merchant, byShop))).containsExactly(238750L, 250000L);
        assertThat(refused("2026-06", parkingOnly, noArea).path("message").asText())
                .contains("只租车位的店（面积登记为 0，不收物业费）", "铺位没量过的店（合同没登记计租面积）");
    }

    @Test
    @DisplayName("计租面积只收不小于 0、最多两位小数的数，起草和改草稿都拦；租金调整、经营范围变更不能顺带改面积")
    void badAreaIsRefusedAndOtherChangesCannotCarryIt() throws Exception {
        String space = flow.shop("a", 100);
        String draft = flow.draft(Map.of("base_rent_cent", 100000L), START, END, space);
        for (Object bad : List.of(-1, 12.345, "一百")) {
            assertThat(refused(flow.drafter, "/api/v1/contracts/" + draft + "/rent-terms", Map.of("idempotency_key", flow.key("edit"),
                    "rent_terms", Map.of("resolved_area_sqm", bad)), 400).path("detail_code").asText()).as("改草稿 " + bad).isEqualTo("VALIDATION_FAILED");
            assertThat(refused(flow.drafter, "/api/v1/contracts", Map.of("idempotency_key", flow.key("draft"), "merchant_id", flow.merchant,
                    "contract_subject_id", flow.subject, "settlement_subject_id", flow.subject, "effective_date", "2026-03-01", "expiry_date", "2030-12-31",
                    "rent_terms", Map.of("base_rent_cent", 100000L, "resolved_area_sqm", bad), "project_id", flow.project, "space_ids", List.of(space)),
                    400).path("message").asText()).as("起草 " + bad).contains("计租面积");
        }
        String contract = lease(flow.merchant, "b", START, 100);
        for (String key : List.of("resolved_area_sqm", "resolvedAreaSqm")) {
            for (String type : List.of("rent_change", "business_scope_change")) {
                assertThat(refused(flow.drafter, "/api/v1/contracts/" + contract + "/changes", changeBody(type, Map.of("base_rent_cent", 120000L, key, 300)), 400)
                        .path("message").asText()).as(type + " " + key).contains("计租面积");
            }
        }
    }

    // ---------- 1116-R2 面积变更拆两段 ----------

    @Test
    @DisplayName("5 月 11 日起 100 改 160：5 月按 10 天和 21 天两段算，6 月按新面积，之后补出 4 月仍按老面积")
    void areaChangeSplitsTheMonth() throws Exception {
        String contract = lease(flow.merchant, "a", START, 100);
        String child = amended(contract, "area_change", 160);

        JsonNode may = bill("2026-05", flow.merchant).path(0);
        assertThat(may.path("amount_cent").asLong()).isEqualTo(351613L);
        assertThat(may.path("area_square_meter").decimalValue()).isEqualByComparingTo("160");
        assertThat(segments(may)).containsExactly(contract + " 2026-05-01 2026-05-10 10 100 80645", child + " 2026-05-11 2026-05-31 21 160 270968");
        assertThat(amounts(bill("2026-06", flow.merchant))).containsExactly(400000L);
        assertThat(amounts(bill("2026-04", flow.merchant))).containsExactly(250000L);
    }

    @Test
    @DisplayName("两份租约里一份改面积，另一份照旧；换位置面积不变的两段合起来等于整月；被驳回的变更不动面积")
    void theOtherLeaseAndRejectedChangesKeepTheirArea() throws Exception {
        lease(flow.merchant, "a", START, 100);
        amended(lease(flow.merchant, "b", START, 80), "area_change", 120);
        String moved = flow.tenant("换位置的店");
        amended(lease(moved, "c", START, 100), "location_change", 100);
        String kept = flow.tenant("变更被驳回的店");
        String contract = lease(kept, "d", START, 100);
        flow.reject(change(contract, "area_change", areaChange(160)));

        JsonNode bills = bill("2026-05", flow.merchant, moved, kept);

        assertThat(bills.path(0).path("area_square_meter").decimalValue()).isEqualByComparingTo("220");
        assertThat(segments(bills.path(0))).extracting(line -> line.split(" ")[4]).containsExactlyInAnyOrder("100", "80", "120");
        assertThat(segments(bills.path(1))).hasSize(2);
        assertThat(amounts(bills).subList(1, 3)).containsExactly(250000L, 250000L);
        assertThat(area(contract)).isEqualTo("100");
    }

    @Test
    @DisplayName("面积、位置变更要填变更后的计租面积；每平米计租的不收；原合同还没登记面积的先更正")
    void areaChangeNeedsTheNewArea() throws Exception {
        String contract = lease(flow.merchant, "a", START, 100);
        for (String type : List.of("area_change", "location_change")) {
            assertThat(refusedChange(contract, type, Map.of("base_rent_cent", 150000L, "deposit_deadline", "2027-01-31"), 400)).isEqualTo("VALIDATION_FAILED");
        }
        String perSqm = signed(flow.tenant("按平米计租的店"), Map.of("rent_mode", "per_sqm", "per_sqm_rent_cent", 1000L, "resolved_area_sqm", 5), START,
                flow.shop("s", 90));
        assertThat(area(perSqm)).as("每平米计租带了也不用，按铺位算").isEqualTo("90.00");
        assertThat(refusedChange(perSqm, "area_change", Map.of("deposit_deadline", "2027-01-31", "resolved_area_sqm", 120), 400)).isEqualTo("VALIDATION_FAILED");
        jdbc.update("UPDATE contracts SET rent_terms = rent_terms - 'resolvedAreaSqm' WHERE id = ?", contract);
        assertThat(refusedChange(contract, "area_change", areaChange(160), 409)).isEqualTo("CONTRACT_AREA_REQUIRED");
    }

    // ---------- 1116-R3 登记错了更正 ----------

    @Test
    @DisplayName("面积登记错了：更正批准后没出过的月份都按新面积，已出的不动；不开子合同，押金、月租、应收都不变")
    void correctionReplacesTheRegisteredAreaOnly() throws Exception {
        String contract = lease(flow.merchant, "a", START, 100);
        assertThat(amounts(bill("2026-05", flow.merchant))).containsExactly(250000L);
        Map<String, Object> before = jdbc.queryForMap("SELECT lifecycle_status, deposit_cent, rent_terms->>'baseRentCent' AS rent FROM contracts WHERE id = ?", contract);
        int receivables = count("ar_ap_items");

        flow.approveAll(change(contract, "area_change", Map.of("correction", true, "resolved_area_sqm", 120)));

        assertThat(area(contract)).isEqualTo("120");
        assertThat(jdbc.queryForMap("SELECT lifecycle_status, deposit_cent, rent_terms->>'baseRentCent' AS rent FROM contracts WHERE id = ?", contract))
                .isEqualTo(before).containsEntry("lifecycle_status", "effective");
        assertThat(count("contracts")).as("没有子合同").isEqualTo(1);
        assertThat(count("ar_ap_items")).isEqualTo(receivables);
        assertThat(jdbc.queryForObject("SELECT payload->>'priorAreaSqm' || ' → ' || (payload->>'resolvedAreaSqm') FROM contract_changes WHERE contract_id = ?",
                String.class, contract)).isEqualTo("100 → 120");
        assertThat(amounts(bill("2026-04", flow.merchant))).as("补出更早的月份").containsExactly(300000L);
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM property_fee_bills WHERE merchant_id = ? AND period = '2026-05'", Long.class, flow.merchant))
                .as("已出的那个月不动").isEqualTo(250000L);
    }

    @Test
    @DisplayName("变更过的合同更正只改现在这份那一段；更正被驳回面积不变")
    void correctionAfterAnAreaChangeOnlyFixesTheCurrentPart() throws Exception {
        String contract = lease(flow.merchant, "a", START, 100);
        String child = amended(contract, "area_change", 160);
        flow.reject(change(child, "area_change", Map.of("correction", true, "resolved_area_sqm", 170)));
        assertThat(area(child)).isEqualTo("160");

        flow.approveAll(change(child, "area_change", Map.of("correction", true, "resolved_area_sqm", 150)));

        assertThat(amounts(bill("2026-05", flow.merchant))).containsExactly(80645L + 254032L);
    }

    @Test
    @DisplayName("更正要写理由；每平米计租的改铺位面积；没有合同变更权限的 403")
    void correctionIsGuarded() throws Exception {
        String contract = lease(flow.merchant, "a", START, 100);
        Map<String, Object> correction = Map.of("correction", true, "resolved_area_sqm", 120);
        Map<String, Object> noReason = changeBody("area_change", correction);
        noReason.put("reason", " ");
        assertThat(refused(flow.drafter, "/api/v1/contracts/" + contract + "/changes", noReason, 400).path("message").asText()).contains("理由");
        assertThat(refusedChange(contract, "area_change", Map.of("correction", true), 400)).isEqualTo("VALIDATION_FAILED");
        String perSqm = signed(flow.tenant("按平米计租的店"), Map.of("rent_mode", "per_sqm", "per_sqm_rent_cent", 1000L), START, flow.shop("s", 90));
        assertThat(refused(flow.drafter, "/api/v1/contracts/" + perSqm + "/changes", changeBody("area_change", correction), 400).path("message").asText())
                .contains("先改铺位登记面积");
        refused(finance, "/api/v1/contracts/" + contract + "/changes", changeBody("area_change", correction), 403);
    }

    @Test
    @DisplayName("合同已到期也能更正计租面积（末月物业费总是到期以后才出）：仍是已到期，末月能出、到期结算能齐单；面积变更、租金调整照旧 409")
    void anExpiredContractCanStillBeCorrected() throws Exception {
        String contract = unmeasured(flow.merchant, "a", LocalDate.of(2026, 6, 30));
        contracts.markContractsExpired(LocalDate.of(2026, 7, 1));
        assertThat(refusedChange(contract, "area_change", areaChange(160), 409)).isEqualTo("CONTRACT_NOT_EFFECTIVE");
        assertThat(refusedChange(contract, "rent_change", Map.of("base_rent_cent", 120000L), 409)).isEqualTo("CONTRACT_NOT_EFFECTIVE");

        flow.approveAll(change(contract, "area_change", Map.of("correction", true, "resolved_area_sqm", 100)));

        assertThat(status(contract)).isEqualTo("expired");
        assertThat(area(contract)).isEqualTo("100");
        flow.post(flow.drafter, "/api/v1/contracts/" + contract + "/settle", Map.of("idempotency_key", flow.key("settle"), "trigger_type", "expiry",
                "final_approver_id", flow.gm, "parallel_lines", flow.parallelLines(), "reason", "到期结算"));
        assertThat(missingDocuments(contract)).endsWith("：2026-06:property_fee");
        assertThat(amounts(bill("2026-06", flow.merchant))).containsExactly(250000L);
        flow.post(flow.drafter, documentsCheck(contract), Map.of("idempotency_key", flow.key("docs")));
    }

    @Test
    @DisplayName("到期前发起、到期后才终审：更正照样生效，租金调整 409")
    void aCorrectionRaisedBeforeExpiryIsApprovedAfterIt() throws Exception {
        String contract = unmeasured(flow.merchant, "a", LocalDate.of(2026, 6, 30));
        String correction = change(contract, "area_change", Map.of("correction", true, "resolved_area_sqm", 100));
        String rent = change(contract, "rent_change", Map.of("base_rent_cent", 120000L));
        contracts.markContractsExpired(LocalDate.of(2026, 7, 1));

        flow.approveAll(correction);

        assertThat(status(contract)).isEqualTo("expired");
        assertThat(amounts(bill("2026-06", flow.merchant))).containsExactly(250000L);
        assertThatThrownBy(() -> flow.approveAll(rent)).hasMessageContaining("CONTRACT_NOT_EFFECTIVE");
    }

    // ---------- 1116-R1 两个综合体 ----------

    @Test
    @DisplayName("同一家店在两个综合体各有一份合同，各按自己那份的面积出")
    void eachComplexBillsItsOwnLease() throws Exception {
        String here = lease(flow.merchant, "a", START, 100);
        String there = flow.project + "_b";
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                there, "第二综合体" + System.nanoTime());
        jdbc.update("INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date, rent_terms,"
                + " lifecycle_status, project_id, created_at, updated_at) SELECT id || '_b', merchant_id, contract_subject_id, settlement_subject_id,"
                + " effective_date, expiry_date, '{\"resolvedAreaSqm\":40}', 'effective', ?, created_at, updated_at FROM contracts WHERE id = ?", there, here);

        assertThat(segments(bill("2026-06", flow.merchant).path(0))).containsExactly(here + " 2026-06-01 2026-06-30 30 100 250000");
    }

    // ---------- 1116-R4 出账前的名单 ----------

    @Test
    @DisplayName("名单上的分段与随后真出的账单逐项相等，出过的标已出账；没合同的店也列出、不能出、写明原因")
    void theListShowsExactlyWhatWillBeBilled() throws Exception {
        amended(lease(flow.merchant, "a", START, 100), "area_change", 160);
        String noContract = flow.tenant("没签约的店");

        JsonNode row = areaRow("2026-05", flow.merchant);
        assertThat(row.path("billable").asBoolean()).isTrue();
        assertThat(row.path("billed").asBoolean()).isFalse();
        assertThat(areaRow("2026-05", noContract).path("reason").asText()).isEqualTo("没有生效合同");
        assertThat(areaRow("2026-05", noContract).path("billable").asBoolean()).isFalse();

        List<String> charged = segments(bill("2026-05", flow.merchant).path(0));
        assertThat(segments(row)).hasSize(2).isEqualTo(charged.stream().map(line -> line.substring(0, line.lastIndexOf(' '))).toList());
        JsonNode billed = areaRow("2026-05", flow.merchant);
        assertThat(billed.path("billed").asBoolean()).isTrue();
        assertThat(billed.path("billable").asBoolean()).isFalse();
        assertThat(segments(billed)).isEqualTo(charged);
    }

    @Test
    @DisplayName("名单只列本综合体的店；没有物业费权限、看别的综合体都 403；账期写错 400")
    void theListStaysInsideTheComplex() throws Exception {
        String elsewhere = flow.project + "_b";
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                elsewhere, "第二综合体" + System.nanoTime());
        String far = flow.tenant("别处的店");
        jdbc.update("UPDATE merchants SET project_id = ? WHERE id = ?", elsewhere, far);

        assertThat(flow.get(finance, AREAS.formatted(flow.project, "2026-05"))).extracting(row -> row.path("merchant_id").asText())
                .containsExactly(flow.merchant);
        assertThat(refusedAreas(finance, elsewhere, "2026-05")).isEqualTo("403 CROSS_PROJECT_FORBIDDEN");
        assertThat(refusedAreas(flow.drafter, flow.project, "2026-05")).startsWith("403 ");
        assertThat(refusedAreas(finance, flow.project, "2026年5月")).isEqualTo("400 VALIDATION_FAILED");
    }

    private JsonNode areaRow(String month, String merchant) throws Exception {
        for (JsonNode row : flow.get(finance, AREAS.formatted(flow.project, month))) {
            if (merchant.equals(row.path("merchant_id").asText())) return row;
        }
        throw new AssertionError("名单里没有 " + merchant);
    }

    private String refusedAreas(RequestPostProcessor who, String project, String month) throws Exception {
        var response = mockMvc.perform(MockMvcRequestBuilders.get("/api/v1/finance/property-fee/areas").param("project_id", project).param("period", month)
                .with(who)).andReturn().getResponse();
        return response.getStatus() + " " + json.readTree(response.getContentAsString(StandardCharsets.UTF_8)).path("detail_code").asText();
    }

    // ---------- 1116-R5 独立物业费进退租结算 ----------

    @Test
    @DisplayName("退租：末月独立物业费没出算缺单，没有单价的月份不算；出了没收的计入欠费、押金能抵；同一家店另一份在租合同的不算")
    void exitWaitsForAndSettlesTheStandalonePropertyFee() throws Exception {
        jdbc.update("UPDATE property_fee_rates SET effective_from = '2026-06-01' WHERE project_id = ?", flow.project);
        InternalPayDayFixtures.allWorking(jdbc, START, LocalDate.of(2026, 12, 31));
        String leaving = lease(flow.merchant, "a", START, 100);
        lease(flow.merchant, "b", LocalDate.of(2026, 7, 1), 80);
        feePlans.issueDue(LocalDate.of(2026, 7, 3).atTime(18, 0).atZone(LocalZone.ID).toInstant());
        String review = exitContract(leaving, LocalDate.of(2026, 6, 15));
        assertThat(missingDocuments(leaving)).isEqualTo("退租对应期间相关单据未收齐，保持待处理：2026-06:property_fee");

        long before = contracts.sumUnpaidArForContract(leaving, null);
        String fee = bill("2026-06", flow.merchant).path(0).path("ar_ap_item_id").asText();
        assertThat(amounts(bill("2026-07", flow.merchant))).containsExactly(200000L);
        assertThat(contracts.sumUnpaidArForContract(leaving, null) - before).as("7 月那张只有另一份合同，不算").isEqualTo(125000L);
        assertThat(contracts.sumUnpaidArForContract(leaving, YearMonth.of(2026, 5))).as("只算到截止月").isEqualTo(before - rentOf(leaving, "2026-06"));

        RequestPostProcessor cashier = flow.staff("ar", "finance.payment.register");
        collect(cashier, jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE source_type = 'contract_deposit' AND source_id = ?", String.class, leaving));
        for (String item : contracts.listUnpaidArIdsForContract(leaving, null)) {
            if (!item.equals(fee)) collect(cashier, item);
        }
        flow.post(flow.drafter, documentsCheck(leaving), Map.of("idempotency_key", flow.key("docs")));
        flow.approveAll(review);
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM ar_ap_payments WHERE ar_ap_item_id = ? AND payment_method = 'deposit_offset'", Long.class, fee))
                .isEqualTo(125000L);
    }

    @Test
    @DisplayName("铺位没量过、合同没登记面积的店退租：没出的物业费也算缺单；更正面积、出了账才齐")
    void anUnregisteredAreaKeepsTheExitWaiting() throws Exception {
        String leaving = unmeasured(flow.merchant, "a", END);
        exitContract(leaving, LocalDate.of(2026, 6, 15));
        assertThat(missingDocuments(leaving)).endsWith("：2026-06:property_fee");

        flow.approveAll(change(leaving, "area_change", Map.of("correction", true, "resolved_area_sqm", 100)));

        assertThat(amounts(bill("2026-06", flow.merchant))).containsExactly(125000L);
        flow.post(flow.drafter, documentsCheck(leaving), Map.of("idempotency_key", flow.key("docs")));
    }

    @Test
    @DisplayName("变更当月的账单里新旧两份合同都有，沿变更链合计只算一次")
    void aBillSharedByBothPartsOfAnAreaChangeCountsOnce() throws Exception {
        String parent = lease(flow.merchant, "a", START, 100);
        String child = amended(parent, "area_change", 160);
        long parentBefore = contracts.sumUnpaidArForContract(parent, null);
        long childBefore = contracts.sumUnpaidArForContract(child, null);

        long may = amounts(bill("2026-05", flow.merchant)).getFirst();
        assertThat(contracts.sumUnpaidArForContract(child, null) - childBefore).isEqualTo(may);
        assertThat(contracts.sumUnpaidArForContract(parent, null)).isEqualTo(parentBefore);
        assertThat(amounts(bill("2026-04", flow.merchant))).containsExactly(250000L);
        assertThat(contracts.sumUnpaidArForContract(parent, null) - parentBefore).isEqualTo(250000L);
    }

    private String documentsCheck(String contract) {
        return "/api/v1/contracts/settlements/" + contracts.listSettlementsByContract(contract).getFirst().id() + "/documents-check";
    }

    private String missingDocuments(String contract) throws Exception {
        return refused(flow.drafter, documentsCheck(contract), Map.of("idempotency_key", flow.key("early")), 409).path("message").asText();
    }

    private long rentOf(String contract, String month) {
        return jdbc.queryForObject("SELECT unpaid_amount_cent FROM ar_ap_items WHERE source_id LIKE ? AND accounting_period = ?", Long.class,
                contract + "|%", month);
    }

    private void collect(RequestPostProcessor cashier, String item) throws Exception {
        flow.post(cashier, "/api/v1/finance/ar-ap-items/" + item + "/payments", Map.of("idempotency_key", flow.key("pay"), "amount_cent",
                jdbc.queryForObject("SELECT unpaid_amount_cent FROM ar_ap_items WHERE id = ?", Long.class, item), "payment_method", "bank_transfer",
                "bank_flow_ref", flow.key("bank")));
    }

    // ---------- 造数与请求 ----------

    private void rate(String tag, long cent, LocalDate from, String status) {
        jdbc.update("INSERT INTO property_fee_rates(id, project_id, rate_per_square_meter_cent, effective_from, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, now(), now())", "pfr_" + tag + "_" + flow.project, flow.project, cent, from, status);
    }

    /** 固定月租 1000 元的合同，起草时登记计租面积，到真实生效为止。 */
    private String lease(String merchant, String tag, LocalDate start, int area) throws Exception {
        return signed(merchant, Map.of("base_rent_cent", 100000L, "resolved_area_sqm", area), start, flow.shop(tag, 100));
    }

    private String signed(String merchant, Map<String, Object> terms, LocalDate start, String... spaces) throws Exception {
        String id = flow.draftFor(merchant, terms, start, END, spaces);
        flow.approveAll(flow.submit(id));
        flow.activate(id);
        return id;
    }

    /** 铺位没量过、起草也没填计租面积的合同，6 月 1 日生效；6 月租金已出。 */
    private String unmeasured(String merchant, String tag, LocalDate end) throws Exception {
        InternalPayDayFixtures.allWorking(jdbc, START, LocalDate.of(2026, 12, 31));
        String shop = flow.shop(tag, 80);
        jdbc.update("UPDATE spaces SET area_square_meter = NULL WHERE id = ?", shop);
        String id = flow.draftFor(merchant, Map.of("base_rent_cent", 100000L), LocalDate.of(2026, 6, 1), end, shop);
        flow.approveAll(flow.submit(id));
        flow.activate(id);
        feePlans.issueDue(LocalDate.of(2026, 7, 3).atTime(18, 0).atZone(LocalZone.ID).toInstant());
        return id;
    }

    private String exit(String merchant, LocalDate day) throws Exception {
        return exitContract(jdbc.queryForObject("SELECT id FROM contracts WHERE merchant_id = ?", String.class, merchant), day);
    }

    /** 发起退租，返回复核单号（还在审）。 */
    private String exitContract(String contract, LocalDate day) throws Exception {
        return change(contract, "move_out", Map.of("move_out_date", day.toString()));
    }

    private String change(String contract, String type, Map<String, Object> payload) throws Exception {
        return flow.post(flow.drafter, "/api/v1/contracts/" + contract + "/changes", changeBody(type, payload)).path("review_id").asText();
    }

    private String refusedChange(String contract, String type, Map<String, Object> payload, int status) throws Exception {
        return refused(flow.drafter, "/api/v1/contracts/" + contract + "/changes", changeBody(type, payload), status).path("detail_code").asText();
    }

    private static Map<String, Object> areaChange(int area) {
        return Map.of("base_rent_cent", 150000L, "deposit_deadline", "2027-01-31", "resolved_area_sqm", area);
    }

    /** 面积或位置变更走到终审，子合同的起日（终审当天）改成 5 月 11 日，返回子合同号。 */
    private String amended(String contract, String type, int area) throws Exception {
        flow.approveAll(change(contract, type, areaChange(area)));
        jdbc.update("UPDATE contracts SET created_at = '2026-05-11 09:00:00+08' WHERE rent_terms->>'parentContractId' = ?", contract);
        return jdbc.queryForObject("SELECT id FROM contracts WHERE rent_terms->>'parentContractId' = ?", String.class, contract);
    }

    private String status(String contract) {
        return jdbc.queryForObject("SELECT lifecycle_status FROM contracts WHERE id = ?", String.class, contract);
    }

    private String area(String contract) {
        return jdbc.queryForObject("SELECT rent_terms->>'resolvedAreaSqm' FROM contracts WHERE id = ?", String.class, contract);
    }

    private Map<String, Object> changeBody(String type, Map<String, Object> payload) {
        return new HashMap<>(Map.of("idempotency_key", flow.key(type), "change_type", type, "payload", payload, "final_approver_id", flow.gm,
                "parallel_lines", flow.parallelLines(), "reason", "调整合同"));
    }

    private JsonNode bill(String month, String... merchants) throws Exception {
        return flow.post(finance, BILLS, billBody(month, merchants));
    }

    private JsonNode refused(String month, String... merchants) throws Exception {
        return refused(finance, BILLS, billBody(month, merchants), 409);
    }

    private JsonNode refused(RequestPostProcessor who, String path, Map<String, Object> body, int status) throws Exception {
        MvcResult result = mockMvc.perform(MockMvcRequestBuilders.post(path).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)).with(who)).andReturn();
        String text = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as("%s → %s", path, text).isEqualTo(status);
        return json.readTree(text);
    }

    private Map<String, Object> billBody(String month, String... merchants) {
        return Map.of("idempotency_key", flow.key("bill"), "project_id", flow.project, "period", month, "merchant_ids", List.of(merchants));
    }

    private static List<Long> amounts(JsonNode bills) {
        List<Long> out = new ArrayList<>();
        bills.forEach(bill -> out.add(bill.path("amount_cent").asLong()));
        return out;
    }

    /** 合同 起 止 天数 面积 金额。 */
    private static List<String> segments(JsonNode bill) {
        List<String> out = new ArrayList<>();
        bill.path("segments").forEach(s -> out.add(String.join(" ", s.path("contract_id").asText(), s.path("from").asText(), s.path("to").asText(),
                s.path("days").asText(), s.path("area_square_meter").decimalValue().stripTrailingZeros().toPlainString(),
                s.path("amount_cent").asText()).trim()));
        return out;
    }

    private int count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table + " WHERE project_id = ?", Integer.class, flow.project);
    }
}
