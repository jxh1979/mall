package com.complex.platform.contract;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DB 段 440-R1（BSM:1347「合同约定的租金递增幅度、免租期、交付日（即起租日）、装修截止日，均须录入系统供系统自动计算账目之用，
 * 系统只据以计算、不对约定本身作判断。」；DEC-R4-2026-08-04-69）：装修截止日随租金条款录入留存（rent_terms.fitoutDeadline），
 * 起草与草稿编辑都收。后端业务代码不改，本用例是契约保护：防止以后给租金条款加键白名单把它挡掉。
 *
 * <p>真库、真实 HTTP（蛇形键，前端经 adminClient 把 rent_terms 嵌套键蛇形化），随测试事务回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class ContractFitoutDeadlineJdbcIntegrationTests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String suffix = UUID.randomUUID().toString().substring(0, 8);
    private final String project = "prj_db440_" + suffix;
    private RequestPostProcessor staff;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','装修截止日回归','active',now(),now())",
                project);
        String role = "role_db440_" + suffix;
        jdbc.update("INSERT INTO roles(id,role_name,description,data_scope,status,created_at) VALUES(?,?,'装修截止日','project','active',now())",
                role, "装修截止日回归角色" + System.nanoTime());
        jdbc.update("INSERT INTO role_permissions(role_id,permission_code) VALUES(?,'contract.draft.manage')", role);
        String user = "usr_db440_" + suffix;
        jdbc.update("INSERT INTO access_users(id,username,account_type,organization_id,merchant_id,status,created_at) VALUES(?,?,'staff',?,NULL,'active',now())",
                user, user, project);
        jdbc.update("INSERT INTO user_roles(user_id,role_id) VALUES(?,?)", user, role);
        AccessActor actor = new AccessActor(user, user, "staff", project, null, "active");
        staff = request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }

    @Test
    void draftAndDraftEditKeepFitoutDeadlineInRentTerms() throws Exception {
        String created = mockMvc.perform(post("/api/v1/contracts").with(staff).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"merchant_id\":\"mch_db440_" + suffix + "\",\"contract_subject_id\":\"subj_db440_" + suffix + "\","
                                + "\"settlement_subject_id\":\"subj_db440_" + suffix + "\",\"effective_date\":\"2027-01-01\","
                                + "\"expiry_date\":\"2029-12-31\",\"rent_terms\":{\"base_rent_cent\":100000,\"fitout_deadline\":\"2027-03-31\"},"
                                + "\"commission_mode\":\"fixed_ratio\",\"energy_fee_basis\":\"none\",\"project_id\":\"" + project + "\","
                                + "\"idempotency_key\":\"db440-" + suffix + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String id = JsonPath.read(created, "$.data.id");
        assertThat(jdbc.queryForObject("SELECT rent_terms->>'fitoutDeadline' FROM contracts WHERE id=?", String.class, id))
                .isEqualTo("2027-03-31");

        mockMvc.perform(post("/api/v1/contracts/" + id + "/rent-terms").with(staff).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rent_terms\":{\"fitout_deadline\":\"2027-04-30\"},\"idempotency_key\":\"db440-edit-" + suffix + "\"}"))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT rent_terms->>'fitoutDeadline' FROM contracts WHERE id=?", String.class, id))
                .isEqualTo("2027-04-30");
        assertThat(jdbc.queryForObject("SELECT (rent_terms->>'baseRentCent')::bigint FROM contracts WHERE id=?", Long.class, id))
                .isEqualTo(100000L);
    }

    /** 第十八批 DB 段 440-R3（推出项 J440-02「起草向导和草稿编辑都能清空，回到「未约定」」）：草稿编辑传 fitout_deadline:null 即删掉该键，其余条款不动。 */
    @Test
    void draftEditWithNullFitoutDeadlineClearsIt() throws Exception {
        String created = mockMvc.perform(post("/api/v1/contracts").with(staff).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"merchant_id\":\"mch_db440_" + suffix + "\",\"contract_subject_id\":\"subj_db440_" + suffix + "\","
                                + "\"settlement_subject_id\":\"subj_db440_" + suffix + "\",\"effective_date\":\"2027-01-01\","
                                + "\"expiry_date\":\"2029-12-31\",\"rent_terms\":{\"base_rent_cent\":100000,\"fitout_deadline\":\"2027-03-31\"},"
                                + "\"commission_mode\":\"fixed_ratio\",\"energy_fee_basis\":\"none\",\"project_id\":\"" + project + "\","
                                + "\"idempotency_key\":\"db440-" + suffix + "\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String id = JsonPath.read(created, "$.data.id");

        mockMvc.perform(post("/api/v1/contracts/" + id + "/rent-terms").with(staff).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"rent_terms\":{\"base_rent_cent\":100000,\"fitout_deadline\":null},"
                                + "\"idempotency_key\":\"db440-clear-" + suffix + "\"}"))
                .andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT jsonb_exists(rent_terms, 'fitoutDeadline') FROM contracts WHERE id=?", Boolean.class, id))
                .isFalse();
        assertThat(jdbc.queryForObject("SELECT (rent_terms->>'baseRentCent')::bigint FROM contracts WHERE id=?", Long.class, id))
                .isEqualTo(100000L);
    }
}
