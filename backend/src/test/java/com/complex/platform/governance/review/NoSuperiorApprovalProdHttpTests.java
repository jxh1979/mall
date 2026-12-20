package com.complex.platform.governance.review;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.ContractProdFlowFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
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
import org.springframework.transaction.annotation.Transactional;

/** 第十八批 DX 段 629，按审批主线是否能成立判断，不能只检查是否存在平行节点。 */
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
class NoSuperiorApprovalProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    private ContractProdFlowFixture flow;
    private RequestPostProcessor owner;

    @BeforeEach
    void setUp() throws Exception {
        flow = new ContractProdFlowFixture(mockMvc, jdbc, json);
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        String id = "boss_" + System.nanoTime();
        owner = web.staff(id, "staff", flow.project, flow.merchant, "governance.supervisor_review.manage");
        jdbc.update("UPDATE merchants SET owner_user_id=? WHERE id=?", id, flow.merchant);
    }

    @Test
    void directSuperiorRequiredButOwnerHasNone() throws Exception {
        evaluate(owner, "bar.table_session.transfer_over_limit", List.of())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("DIRECT_SUPERIOR_REQUIRED"));
    }

    @Test
    void parallelApprovalDoesNotReplaceTheMissingMainLine() throws Exception {
        evaluate(owner, "contract_violation", flow.parallelLines())
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("DIRECT_SUPERIOR_REQUIRED"));
    }

    @Test
    void topAuthorityRemainsAValidMainLine() throws Exception {
        var result = evaluate(owner, "base_definition_violation", List.of()).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.review_status").value("pending_review")).andReturn();
        String review = json.readTree(result.getResponse().getContentAsByteArray()).path("data").path("review_id").asText();
        assertThat(jdbc.queryForList("SELECT approver_kind FROM supervisor_review_nodes WHERE review_id=? AND line_code='main'",
                String.class, review)).containsExactly("master");
    }

    @Test
    void newEmployeeNeedsAnApproverBeforeSubmittingAOneLevelAction() throws Exception {
        var employee = flow.staff("nohead", "governance.supervisor_review.manage");
        evaluate(employee, "bar.table_session.transfer_over_limit", List.of())
                .andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("DIRECT_SUPERIOR_REQUIRED"));
    }

    @Test
    void employeeParallelLineCannotSubstituteForTheirSuperior() throws Exception {
        var employee = flow.staff("par", "governance.supervisor_review.manage");
        evaluate(employee, "contract_violation", flow.parallelLines())
                .andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("DIRECT_SUPERIOR_REQUIRED"));
    }

    @Test
    void merchantStaffWithSuperiorCanStillSubmit() throws Exception {
        String id = "staff_" + System.nanoTime();
        var employee = new WebLoginFixture(mockMvc, jdbc).staff(id, "staff", flow.project, flow.merchant,
                "governance.supervisor_review.manage");
        jdbc.update("INSERT INTO org_hierarchy(user_id,superior_id) VALUES(?,?)", id, flow.gm);
        evaluate(employee, "bar.table_session.transfer_over_limit", List.of())
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.review_status").value("pending_review"));
    }

    private ResultActions evaluate(RequestPostProcessor actor, String action, List<Map<String, Object>> parallel) throws Exception {
        return mockMvc.perform(post("/api/v1/platform/supervisor-review/evaluate").with(actor)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(Map.of(
                        "idempotency_key", flow.key("review"), "object_type", "业务单", "object_id", flow.key("obj"),
                        "action_type", action, "violation_summary", "需要提交审批", "parallel_lines", parallel))));
    }
}
