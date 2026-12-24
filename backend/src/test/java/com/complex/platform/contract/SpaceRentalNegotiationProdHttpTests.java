package com.complex.platform.contract;

// 文件版本：V0.04

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.analytics.AnalyticsRecords;
import com.complex.platform.analytics.AnalyticsRepository;
import com.complex.platform.support.ContractProdFlowFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DV 段第 582 条 582-R1（PGM:540「铺位租赁状态随意向与合同自动联动并在平面图着色（洽谈中、已租、即将到期等），退租结算完成即转空置」；
 * PGM:502「招商线索在已签约前，可从待跟进、跟进中、已转意向或洽谈中转为已流失或已搁置……合同审批全部通过、生效后转为已签约」；ENUM:259；
 * J437-02「审批全部通过即已签」；规矩 44；JDV-06、08、09、10、12、13、14）：空置铺位明细与租赁状态看板的「洽谈中」只算还在谈的意向——
 * 线索没有签约、流失、搁置，且意向还没起草合同，或起草的合同还在起草或审批中（含驳回退回起草）。
 *
 * <p>prod 档：账号走真实网页登录（WebLoginFixture），招商线索、意向、签约、合同提交、逐节点审批、生效、退租都经真实接口与蛇形键
 * （ContractProdFlowFixture）；两个看板都由本项目看板账号（contract.view、contract.draft.manage）调。夹具随测试事务回滚。
 * 日期按营业日推算：生效日取营业日所在月 1 日或下月 1 日，退租日取营业日。</p>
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
class SpaceRentalNegotiationProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ContractFeePlans feePlans;
    @Autowired private AnalyticsRepository analytics;

    private ContractProdFlowFixture flow;
    private RequestPostProcessor board;
    private final LocalDate thisMonth = ContractProdFlowFixture.businessDate().withDayOfMonth(1);
    private final LocalDate nextMonth = thisMonth.plusMonths(1);

    @BeforeEach
    void seed() throws Exception {
        flow = new ContractProdFlowFixture(mockMvc, jdbc, json);
        board = flow.staff("bd", "contract.view", "contract.draft.manage");
    }

    /**
     * JDV-06、JDV-08：意向在谈的铺洽谈中；线索流失、搁置的铺空置，搁置后恢复跟进又算洽谈中；线索上只填意向空间、没建意向的铺空置。
     * 改前流失、搁置的铺照旧洽谈中：第一处流失断言红。
     */
    @Test
    void lostOrOnHoldLeadStopsNegotiatingAndResumedLeadNegotiatesAgain() throws Exception {
        String open = flow.shop("a", 80);
        String lost = flow.shop("b", 70);
        String held = flow.shop("c", 60);
        String leadOnly = flow.shop("h", 50);
        intent(lead(null), open);
        String lostLead = lead(null);
        intent(lostLead, lost);
        String heldLead = lead(null);
        intent(heldLead, held);
        lead(leadOnly);

        leadStatus(lostLead, "lost", "品牌改选别的商圈");
        leadStatus(heldLead, "on_hold", "品牌年内暂停拓店");

        assertThat(statuses(lost)).as("线索已流失").containsExactly("vacant", "vacant");
        assertThat(statuses(held)).as("线索已搁置").containsExactly("vacant", "vacant");
        assertThat(statuses(open)).as("意向在谈").containsExactly("negotiating", "negotiating");
        assertThat(statuses(leadOnly)).as("线索只填意向空间、没建意向").containsExactly("vacant", "vacant");

        leadStatus(heldLead, "negotiating", null);
        assertThat(statuses(held)).as("搁置后恢复跟进").containsExactly("negotiating", "negotiating");
    }

    /**
     * JDV-09、JDV-14、规矩 44：意向签约起草的合同在起草、审批中、驳回退回起草时铺位洽谈中；审批全部通过起写空置另带「已签待交」标注，
     * 不列进空置明细、不计空置面积。改前审批通过后照旧洽谈中：看板状态断言红。
     */
    @Test
    void signedIntentNegotiatesUntilFullApprovalThenSignedPending() throws Exception {
        String space = flow.shop("d", 90);
        String intent = intent(lead(null), space);
        String contract = sign(intent, nextMonth);
        assertThat(statuses(space)).as("签约起草").containsExactly("negotiating", "negotiating");
        String review = flow.submit(contract);
        assertThat(statuses(space)).as("审批中").containsExactly("negotiating", "negotiating");
        flow.reject(review);
        assertThat(lifecycle(contract)).isEqualTo("drafting");
        assertThat(statuses(space)).as("驳回退回起草").containsExactly("negotiating", "negotiating");

        flow.approveAll(flow.submit(contract));
        assertThat(lifecycle(contract)).isEqualTo("pending_effective");
        JsonNode row = boardRows().get(space);
        assertThat(row.path("rental_status").asText()).as("审批全部通过待生效").isEqualTo("vacant");
        assertThat(row.path("signed_pending_contract_id").asText()).isEqualTo(contract);
        assertThat(vacantRows()).as("空置明细不列已签待交").doesNotContainKey(space);
        AnalyticsRecords.OccupancyAreas areas = analytics.occupancyAreasByProject(ContractProdFlowFixture.businessDate()).get(flow.project);
        assertThat(areas.vacantArea()).as("空置面积不计已签待交").isEqualByComparingTo(BigDecimal.ZERO);
        assertThat(areas.signedPendingArea()).isEqualByComparingTo(new BigDecimal("90"));
    }

    /** PGM:540「退租结算完成即转空置」（JDV-07、JDV-13）：经招商签约生效的铺已租；退租结算落账后空置。改前因当年的意向照旧洽谈中：退租后看板断言红。 */
    @Test
    void signedSpaceIsVacantAfterMoveOutSettlement() throws Exception {
        String space = flow.shop("e", 100);
        String contract = sign(intent(lead(null), space), thisMonth);
        flow.approveAll(flow.submit(contract));
        flow.activate(contract, space);
        assertThat(boardRows().get(space).path("rental_status").asText()).as("生效在租").isEqualTo("let");
        assertThat(vacantRows()).doesNotContainKey(space);

        com.complex.platform.finance.MerchantFeeScheduleFixture.seed(jdbc, flow.project);
        feePlans.issueDue(nextMonth.withDayOfMonth(3).atTime(18, 0)
                .atZone(com.complex.platform.common.LocalZone.ID).toInstant());
        flow.moveOut(contract, ContractProdFlowFixture.businessDate());
        assertThat(lifecycle(contract)).isEqualTo("terminated");
        assertThat(statuses(space)).as("退租结算落账").containsExactly("vacant", "vacant");
    }

    /** JDV-12：一条线索对两间铺各建意向，签下一间、合同生效（线索已签约）后另一间不再洽谈中；生效前照旧洽谈中。改前生效后照旧洽谈中：最后一处断言红。 */
    @Test
    void leadSigningOneSpaceStopsNegotiatingTheOther() throws Exception {
        String signed = flow.shop("f1", 120);
        String other = flow.shop("f2", 110);
        String lead = lead(null);
        String intent = intent(lead, signed);
        intent(lead, other);
        String contract = sign(intent, thisMonth);
        flow.approveAll(flow.submit(contract));
        assertThat(statuses(other)).as("签下的那间生效前").containsExactly("negotiating", "negotiating");

        flow.activate(contract, signed);
        assertThat(jdbc.queryForObject("SELECT status FROM leasing_leads WHERE id = ?", String.class, lead)).isEqualTo("signed");
        assertThat(boardRows().get(signed).path("rental_status").asText()).isEqualTo("let");
        assertThat(statuses(other)).as("同一线索签下一间后另一间").containsExactly("vacant", "vacant");
    }

    /**
     * 第 809 条（PGM:540「铺位租赁状态随意向与合同自动联动」）：意向签约起草后，草稿把铺换成另外两间，「洽谈中」跟着合同走，旧铺回空置。
     * 改前仍停在意向上的旧铺：旧铺断言红。
     */
    @Test
    void negotiatingFollowsTheDraftedContractAfterItsSpacesChange() throws Exception {
        String old = flow.shop("k1", 30);
        String first = flow.shop("k2", 40);
        String second = flow.shop("k3", 50);
        String contract = sign(intent(lead(null), old), nextMonth);
        assertThat(statuses(old)).as("换铺前").containsExactly("negotiating", "negotiating");

        flow.post(flow.drafter, "/api/v1/contracts/" + contract + "/rent-terms", Map.of("idempotency_key", flow.key("edit"),
                "rent_terms", Map.of("base_rent_cent", ContractProdFlowFixture.BASE_RENT_CENT), "space_ids", List.of(first, second)));

        assertThat(statuses(old)).as("换掉的旧铺").containsExactly("vacant", "vacant");
        assertThat(statuses(first)).as("换上的第一间").containsExactly("negotiating", "negotiating");
        assertThat(statuses(second)).as("换上的第二间").containsExactly("negotiating", "negotiating");
    }

    /** JDV-10：合同工作台直接起草、没有意向的合同，起草和审批期间铺位空置，审批全部通过起空置另带「已签待交」标注、不列进空置明细。 */
    @Test
    void workbenchDraftWithoutIntentStaysVacant() throws Exception {
        String space = flow.shop("g", 40);
        String contract = flow.draft(nextMonth, nextMonth.plusYears(1).minusDays(1), space);
        assertThat(statuses(space)).as("工作台起草").containsExactly("vacant", "vacant");
        String review = flow.submit(contract);
        assertThat(statuses(space)).as("审批中").containsExactly("vacant", "vacant");

        flow.approveAll(review);
        JsonNode row = boardRows().get(space);
        assertThat(row.path("rental_status").asText()).isEqualTo("vacant");
        assertThat(row.path("signed_pending_contract_id").asText()).isEqualTo(contract);
        assertThat(vacantRows()).doesNotContainKey(space);
    }

    // ---------- 招商（真实接口） ----------

    /** 新建线索（落本项目；给了铺位即线索上填的意向空间），返回线索号。 */
    private String lead(String intendedSpace) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", flow.key("lead"));
        body.put("contact_name", "洽谈口径联系人");
        body.put("source", "outbound");
        body.put("intended_business_type", "retail");
        body.put("project_id", flow.project);
        body.put("intended_space_id", intendedSpace);
        return flow.post(flow.drafter, "/api/v1/leasing/leads", body).path("id").asText();
    }

    private String intent(String lead, String space) throws Exception {
        return flow.post(flow.drafter, "/api/v1/leasing/intents", Map.of("idempotency_key", flow.key("intent"), "lead_id", lead,
                "intended_space_id", space, "rent_terms", Map.of("base_rent_cent", ContractProdFlowFixture.BASE_RENT_CENT))).path("id").asText();
    }

    private void leadStatus(String lead, String status, String reason) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", flow.key("status"));
        body.put("status", status);
        body.put("reason", reason);
        flow.post(flow.drafter, "/api/v1/leasing/leads/" + lead + "/status", body);
    }

    /** 意向逐级推进到待签约（方案报价、商务谈判由直接上级确认）后签约起草（已有商户），返回合同号。 */
    private String sign(String intent, LocalDate effective) throws Exception {
        for (String stage : new String[]{"requirement_confirmed", "proposal_quoted", "negotiation", "pending_signing"}) {
            JsonNode advanced = flow.post(flow.drafter, "/api/v1/leasing/intents/" + intent + "/advance",
                    Map.of("idempotency_key", flow.key("adv"), "target_stage", stage));
            if (!advanced.path("pending_review_id").isMissingNode() && !advanced.path("pending_review_id").isNull()) {
                flow.approveAll(advanced.path("pending_review_id").asText());
            }
        }
        return flow.post(flow.drafter, "/api/v1/leasing/intents/" + intent + "/sign", Map.of("idempotency_key", flow.key("sign"),
                "merchant_id", flow.merchant, "contract_subject_id", flow.subject, "effective_date", effective.toString(),
                "expiry_date", effective.plusYears(1).minusDays(1).toString())).path("id").asText();
    }

    // ---------- 两个看板（看板账号） ----------

    /** [租赁状态看板, 空置明细] 两处这间铺的状态；空置明细没列为 null。 */
    private String[] statuses(String space) throws Exception {
        JsonNode row = boardRows().get(space);
        return new String[]{row == null ? null : row.path("rental_status").asText(), vacantRows().get(space)};
    }

    private Map<String, JsonNode> boardRows() throws Exception {
        Map<String, JsonNode> rows = new HashMap<>();
        for (JsonNode row : flow.get(board, "/api/v1/contracts/space-rental-status?project_id=" + flow.project)) {
            rows.put(row.path("space_id").asText(), row);
        }
        return rows;
    }

    private Map<String, String> vacantRows() throws Exception {
        Map<String, String> rows = new HashMap<>();
        for (JsonNode row : flow.get(board, "/api/v1/analytics/occupancy/vacant-spaces").path("items")) {
            rows.put(row.path("space_id").asText(), row.path("rental_status").asText());
        }
        return rows;
    }

    private String lifecycle(String contract) {
        return jdbc.queryForObject("SELECT lifecycle_status FROM contracts WHERE id = ?", String.class, contract);
    }
}
