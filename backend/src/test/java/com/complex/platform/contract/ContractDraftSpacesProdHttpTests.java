package com.complex.platform.contract;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.analytics.AnalyticsRecords;
import com.complex.platform.analytics.AnalyticsRepository;
import com.complex.platform.support.ContractProdFlowFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DV 段第 583 条（J437-02「审批全部通过即已签」；J437-13 起草时就要知道是哪间铺；ENUM:259 已签待交不混作空置；BSM:1348「押金金额 ＝
 * 收取月数 × 该商户签约时的月租金」；BSM:1354 加铺走变更子合同；BSM:1438、BSM:1830 车位按车位月租单独出账、不混在一起；PGM:524、PGM:540）：
 * <ul>
 *   <li>583-R1（JDV-15、JDV-16）：工作台起草带所租铺位即绑定，审批全部通过起已签待交，不计空置面积、不列空置明细；</li>
 *   <li>583-R2（JDV-18、JDV-47）：生效铺位＝起草已绑＋本次所填；已绑商铺摊位的合同生效时再加商铺摊位 400，月租车位照旧可加；每平米月租与押金
 *       只按商铺、摊位面积算；起草一间都没绑的生效时照旧必填；</li>
 *   <li>583-R3（JDV-19）：草稿（含驳回退回起草）在草稿编辑里整组替换所租铺位，合同列表带出已绑空间供回填；非草拟中的合同改铺位 409。</li>
 * </ul>
 *
 * <p>prod 档：账号走真实网页登录，起草、提交、逐节点审批、生效、草稿编辑都经真实接口与蛇形键（ContractProdFlowFixture），夹具随测试事务回滚。
 * 400、409 各自单独一个用例且放在用例最后。日期按营业日推算：生效日取营业日所在月 1 日或下月 1 日。</p>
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
class ContractDraftSpacesProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AnalyticsRepository analytics;

    private ContractProdFlowFixture flow;
    private final LocalDate thisMonth = ContractProdFlowFixture.businessDate().withDayOfMonth(1);
    private final LocalDate nextMonth = thisMonth.plusMonths(1);

    @BeforeEach
    void seed() throws Exception {
        flow = new ContractProdFlowFixture(mockMvc, jdbc, json);
    }

    /** 583-R1（JDV-15）：工作台起草带铺位，审批中照算空置；审批全部通过起已签待交，不列空置明细、不计空置面积（守护：后端口径本段不改）。 */
    @Test
    void workbenchDraftCountsAsSignedPendingOnceApproved() throws Exception {
        var board = flow.staff("bd", "contract.view", "contract.draft.manage");
        String space = flow.shop("f", 45);
        String contract = flow.draft(nextMonth, nextMonth.plusYears(1).minusDays(1), space);
        String review = flow.submit(contract);
        JsonNode pending = boardRow(board, space);
        assertThat(pending.path("rental_status").asText()).as("审批中").isEqualTo("vacant");
        assertThat(pending.path("signed_pending_contract_id").isNull() || pending.path("signed_pending_contract_id").isMissingNode()).isTrue();

        flow.approveAll(review);
        assertThat(boardRow(board, space).path("signed_pending_contract_id").asText()).as("审批全部通过即已签待交").isEqualTo(contract);
        List<String> vacant = new ArrayList<>();
        flow.get(board, "/api/v1/analytics/occupancy/vacant-spaces").path("items").forEach(row -> vacant.add(row.path("space_id").asText()));
        assertThat(vacant).as("空置明细不列已签待交").doesNotContain(space);
        AnalyticsRecords.OccupancyAreas areas = analytics.occupancyAreasByProject(ContractProdFlowFixture.businessDate()).get(flow.project);
        assertThat(areas.signedPendingArea()).isEqualByComparingTo(new BigDecimal("45"));
        assertThat(areas.vacantArea()).as("空置面积不计已签待交").isEqualByComparingTo(BigDecimal.ZERO);
    }

    /**
     * 583-R2（JDV-18、JDV-47）：每平米计租（单价 100 元）起草绑商铺 50㎡、摊位 30㎡，生效只填月租车位（12㎡）——三间都绑上，月租只按商铺摊位
     * 80㎡ 算 8000 元，押金＝快照收取月数×8000 元。改前只按本次所填的车位面积算月租（1200 元）：月租断言红。
     */
    @Test
    void activationFixesPerSqmRentOnBoundShopsAndAddsParking() throws Exception {
        String shop = flow.shop("a", 50);
        String booth = flow.space("b", "booth", 30);
        String parking = flow.space("p", "parking", 12);
        String contract = flow.draft(Map.of("rent_mode", "per_sqm", "per_sqm_rent_cent", 10000L), thisMonth,
                thisMonth.plusYears(1).minusDays(1), shop, booth);
        flow.approveAll(flow.submit(contract));
        flow.activate(contract, parking);

        assertThat(boundSpaces(contract)).containsExactlyInAnyOrder(shop, booth, parking);
        Map<String, Object> row = jdbc.queryForMap("SELECT (rent_terms->>'baseRentCent')::bigint AS rent, deposit_cent,"
                + " (snapshot->>'depositMonths')::int AS months FROM contracts WHERE id = ?", contract);
        assertThat(((Number) row.get("rent")).longValue()).as("每平米月租只按商铺摊位面积").isEqualTo(800000L);
        assertThat(((Number) row.get("deposit_cent")).longValue()).as("押金＝收取月数×签约月租")
                .isEqualTo(((Number) row.get("months")).longValue() * 800000L);
    }

    /** 583-R2（JDV-18）：起草已绑铺位的合同生效时不填编号（页面发空数组）照样生效，绑定不变。改前 400「space_ids is required」。 */
    @Test
    void activationWithoutSpaceIdsKeepsBoundSpaces() throws Exception {
        String a = flow.shop("c", 40);
        String b = flow.shop("d", 20);
        String contract = flow.draft(thisMonth, thisMonth.plusYears(1).minusDays(1), a, b);
        flow.approveAll(flow.submit(contract));
        flow.activate(contract);

        assertThat(lifecycle(contract)).isEqualTo("effective");
        assertThat(boundSpaces(contract)).containsExactlyInAnyOrder(a, b);
    }

    /** 583-R2（JDV-18；BSM:1354 加铺走变更子合同）：已绑商铺的合同生效时再填一间没绑的商铺 400。改前照绑、200。 */
    @Test
    void activationRejectsAddingUnboundShop() throws Exception {
        String bound = flow.shop("e", 40);
        String extra = flow.shop("g", 25);
        String contract = flow.draft(thisMonth, thisMonth.plusYears(1).minusDays(1), bound);
        flow.approveAll(flow.submit(contract));

        assertRejected(post("/api/v1/contracts/" + contract + "/activate", Map.of("idempotency_key", flow.key("act"),
                "space_ids", List.of(extra))), 400, "已绑铺位的合同生效时不能再加商铺或摊位，加铺请走面积变更");
    }

    /** 583-R2（JDV-18「起草时一间都没绑的，生效时再填」）：起草没绑铺位的合同生效时填铺位照旧生效并绑定（守护）。 */
    @Test
    void unboundDraftActivatesWithFilledSpace() throws Exception {
        String space = flow.shop("h", 35);
        String contract = flow.draft(thisMonth, thisMonth.plusYears(1).minusDays(1));
        flow.approveAll(flow.submit(contract));
        flow.activate(contract, space);

        assertThat(lifecycle(contract)).isEqualTo("effective");
        assertThat(boundSpaces(contract)).containsExactly(space);
    }

    /** 583-R2：起草没绑铺位、生效也不填的 400，中文提示。改前英文「space_ids is required」：提示断言红。 */
    @Test
    void unboundDraftWithoutSpaceIdsIsRejectedAtActivation() throws Exception {
        String contract = flow.draft(thisMonth, thisMonth.plusYears(1).minusDays(1));
        flow.approveAll(flow.submit(contract));

        assertRejected(post("/api/v1/contracts/" + contract + "/activate", Map.of("idempotency_key", flow.key("act"),
                "space_ids", List.of())), 400, "生效须绑定所租铺位：起草时未选铺位的请填写所租空间编号");
    }

    /**
     * 583-R3（JDV-19；PGM:540「任一节点驳回则整单退回起草」）：草稿编辑带 space_ids 整组替换所租铺位，合同列表带出已绑空间；驳回退回起草后照样可改。
     * 改前草稿编辑不读 space_ids、绑定不变：第一处绑定断言红。
     */
    @Test
    void draftSpacesReplacedWhileDraftingAndAfterRejection() throws Exception {
        String a = flow.shop("i", 30);
        String b = flow.shop("j", 40);
        String c = flow.shop("k", 50);
        String contract = flow.draft(thisMonth, thisMonth.plusYears(1).minusDays(1), a);

        editSpaces(contract, b, c);
        assertThat(boundSpaces(contract)).as("草拟中改铺位").containsExactlyInAnyOrder(b, c);
        List<String> listed = new ArrayList<>();
        for (JsonNode item : flow.get(flow.drafter, "/api/v1/contracts").path("items")) {
            if (contract.equals(item.path("id").asText())) {
                item.path("space_ids").forEach(id -> listed.add(id.asText()));
            }
        }
        assertThat(listed).as("合同列表带出已绑空间").containsExactlyInAnyOrder(b, c);

        flow.reject(flow.submit(contract));
        assertThat(lifecycle(contract)).isEqualTo("drafting");
        editSpaces(contract, a);
        assertThat(boundSpaces(contract)).as("驳回退回起草后改铺位").containsExactly(a);
    }

    /** 583-R3：生效中的合同不能在草稿编辑里改铺位，409 CONTRACT_NOT_DRAFTING（守护）。 */
    @Test
    void effectiveContractCannotReplaceSpaces() throws Exception {
        String a = flow.shop("l", 30);
        String b = flow.shop("m", 40);
        String contract = flow.draft(thisMonth, thisMonth.plusYears(1).minusDays(1), a);
        flow.approveAll(flow.submit(contract));
        flow.activate(contract);

        assertRejected(post("/api/v1/contracts/" + contract + "/rent-terms", Map.of("idempotency_key", flow.key("edit"),
                "rent_terms", Map.of("base_rent_cent", ContractProdFlowFixture.BASE_RENT_CENT), "space_ids", List.of(b))),
                409, "只有草拟中的合同才能编辑租金条款");
    }

    /**
     * 第 807 条（BSM:1348「不允许零押金或负押金」；第四轮裁决第 4 条「非纯提成合同月租为 0 的不得提交审批」）：每平米计租合同生效时只填了车位，
     * 算不出月租 → 400。改前月租、押金写 0 照样生效：状态断言红。
     */
    @Test
    void perSqmContractWithOnlyParkingCannotActivate() throws Exception {
        String parking = flow.space("n", "parking", 12);
        String contract = flow.draft(Map.of("rent_mode", "per_sqm", "per_sqm_rent_cent", 10000L), thisMonth,
                thisMonth.plusYears(1).minusDays(1));
        flow.approveAll(flow.submit(contract));

        assertRejected(post("/api/v1/contracts/" + contract + "/activate", Map.of("idempotency_key", flow.key("act"),
                "space_ids", List.of(parking))), 400,
                "每平米计租合同按商铺、摊位登记面积算出的月租为 0，请填写所租商铺或摊位编号，并确认已登记面积");
    }

    /** 第 807 条：先按每平米填了单价、后来谈成纯提成的，铺位没登记面积也照旧能生效（守护）。 */
    @Test
    void turnoverOnlyContractMarkedPerSqmStillActivates() throws Exception {
        String shop = flow.shop("o", 0);
        String contract = flow.post(flow.drafter, "/api/v1/contracts", Map.of("idempotency_key", flow.key("draft"),
                "merchant_id", flow.merchant, "contract_subject_id", flow.subject, "settlement_subject_id", flow.subject,
                "effective_date", thisMonth.toString(), "expiry_date", thisMonth.plusYears(1).minusDays(1).toString(),
                "rent_terms", Map.of("rent_mode", "per_sqm", "per_sqm_rent_cent", 10000L, "rent_billing_mode", "turnover_only"),
                "deposit_cent", 50000L, "project_id", flow.project, "space_ids", List.of(shop))).path("id").asText();
        flow.approveAll(flow.submit(contract));
        flow.activate(contract);

        assertThat(lifecycle(contract)).isEqualTo("effective");
    }

    /** 第 808 条（PGM:413、PGM:659 按项目隔离）：起草绑了别的项目的铺 → 400 写明编号。改前照样建草稿。 */
    @Test
    void draftRejectsSpaceOfAnotherProject() throws Exception {
        String foreign = foreignSpace("q", "shop");

        assertForeignRejected(post("/api/v1/contracts", Map.of("idempotency_key", flow.key("draft"),
                "merchant_id", flow.merchant, "contract_subject_id", flow.subject, "settlement_subject_id", flow.subject,
                "effective_date", thisMonth.toString(), "expiry_date", thisMonth.plusYears(1).minusDays(1).toString(),
                "rent_terms", Map.of("base_rent_cent", ContractProdFlowFixture.BASE_RENT_CENT),
                "project_id", flow.project, "space_ids", List.of(foreign))), foreign);
    }

    /** 第 808 条：草稿编辑换成别的项目的铺 → 400。改前照样换绑。 */
    @Test
    void draftEditRejectsSpaceOfAnotherProject() throws Exception {
        String contract = flow.draft(thisMonth, thisMonth.plusYears(1).minusDays(1), flow.shop("r", 30));
        String foreign = foreignSpace("s", "shop");

        assertForeignRejected(post("/api/v1/contracts/" + contract + "/rent-terms", Map.of("idempotency_key", flow.key("edit"),
                "rent_terms", Map.of("base_rent_cent", ContractProdFlowFixture.BASE_RENT_CENT), "space_ids", List.of(foreign))), foreign);
    }

    /** 第 808 条：生效时加的月租车位同样核项目 → 400。改前别的项目的车位照样绑上。 */
    @Test
    void activationRejectsParkingOfAnotherProject() throws Exception {
        String contract = flow.draft(thisMonth, thisMonth.plusYears(1).minusDays(1), flow.shop("t", 30));
        flow.approveAll(flow.submit(contract));
        String foreign = foreignSpace("u", "parking");

        assertForeignRejected(post("/api/v1/contracts/" + contract + "/activate", Map.of("idempotency_key", flow.key("act"),
                "space_ids", List.of(foreign))), foreign);
    }

    /** 第 808 条：位置变更发起时填了别的项目的铺 → 400，不送审。改前照样开出变更审批单。 */
    @Test
    void locationChangeRejectsSpaceOfAnotherProject() throws Exception {
        String contract = flow.draft(thisMonth, thisMonth.plusYears(1).minusDays(1), flow.shop("v", 30));
        flow.approveAll(flow.submit(contract));
        flow.activate(contract);
        String foreign = foreignSpace("w", "shop");

        assertForeignRejected(post("/api/v1/contracts/" + contract + "/changes", Map.of("idempotency_key", flow.key("move"),
                "change_type", "location_change", "payload", Map.of("space_ids", List.of(foreign), "base_rent_cent", 120000L,
                        "deposit_deadline", nextMonth.toString()),
                "final_approver_id", flow.gm, "parallel_lines", flow.parallelLines(), "reason", "换到新位置")), foreign);
    }

    // ---------- 工具 ----------

    /** 别的综合体的一间空间。 */
    private String foreignSpace(String tag, String type) {
        String id = flow.space(tag, type, 20);
        String other = flow.project + "_o";
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                other, "另一综合体" + System.nanoTime());
        jdbc.update("UPDATE spaces SET project_id = ? WHERE id = ?", other, id);
        return id;
    }

    private void assertForeignRejected(MvcResult result, String spaceId) throws Exception {
        assertRejected(result, 400, "铺位或车位不属于合同所属项目：" + spaceId);
    }

    private void editSpaces(String contract, String... spaceIds) throws Exception {
        flow.post(flow.drafter, "/api/v1/contracts/" + contract + "/rent-terms", Map.of("idempotency_key", flow.key("edit"),
                "rent_terms", Map.of("base_rent_cent", ContractProdFlowFixture.BASE_RENT_CENT), "space_ids", List.of(spaceIds)));
    }

    private MvcResult post(String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(MockMvcRequestBuilders.post(path).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(body)).with(flow.drafter)).andReturn();
    }

    private void assertRejected(MvcResult result, int status, String message) throws Exception {
        String text = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as(text).isEqualTo(status);
        assertThat(json.readTree(text).path("message").asText()).isEqualTo(message);
    }

    private JsonNode boardRow(org.springframework.test.web.servlet.request.RequestPostProcessor board, String space) throws Exception {
        for (JsonNode row : flow.get(board, "/api/v1/contracts/space-rental-status?project_id=" + flow.project)) {
            if (space.equals(row.path("space_id").asText())) {
                return row;
            }
        }
        throw new AssertionError("看板没有铺位 " + space);
    }

    private List<String> boundSpaces(String contract) {
        return jdbc.queryForList("SELECT space_id FROM contract_spaces WHERE contract_id = ?", String.class, contract);
    }

    private String lifecycle(String contract) {
        return jdbc.queryForObject("SELECT lifecycle_status FROM contracts WHERE id = ?", String.class, contract);
    }
}
