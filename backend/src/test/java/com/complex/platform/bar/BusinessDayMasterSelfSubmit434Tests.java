package com.complex.platform.bar;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.amusement.AmusementBusinessDayTestFixture;
import com.complex.platform.auth.SessionIssuer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 CZ 段第 434 条 434-R1（ENUM:187 营业日起止时点「调整须最高权限审批并留痕」；BSM:1682「酒吧仍按每家酒吧配置，调整须最高权限审批并留痕」；
 * BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」）：最高权限本人提交的酒吧、综合体营业日版本即批准（不建复核单），
 * 到生效时点启用；同一时点已有已批准版本 409。员工提交仍进最高权限审批（既有回归 BarBusinessDayJdbcIntegrationTests）。前端真实请求形状（蛇形键）、
 * 真实授权链，夹具随测试事务回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class BusinessDayMasterSelfSubmit434Tests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 12);
    private final Instant tomorrow = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
    private String project;
    private String bar;

    @BeforeEach
    void seed() {
        project = AmusementBusinessDayTestFixture.complex(jdbc);
        bar = "bbd434_bar_" + suffix;
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at) VALUES(?,'最高权限本人营业日酒吧','bar',?,'active',now(),now())",
                bar, project);
    }

    /** ① 最高权限本人提交酒吧营业日：即批准、无复核单，批准人记本人，裁定留痕带 master_self_initiated。修复前 pending_review，断言红。 */
    @Test
    void masterBarSubmitIsApprovedWithoutReview() throws Exception {
        JsonNode data = data(submitBar(tomorrow).andExpect(status().isOk()));
        assertThat(data.path("status").asText()).isEqualTo("approved");
        assertThat(data.hasNonNull("review_id")).isFalse();
        String id = data.path("id").asText();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE object_id = ?", Integer.class, id)).isZero();
        assertThat(jdbc.queryForObject("SELECT decided_by FROM bar_business_day_configs WHERE id = ?", String.class, id))
                .isEqualTo(SessionIssuer.MASTER_USER_ID);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'bar.business_day.decided' AND business_id = ?"
                + " AND metadata->>'master_self_initiated' = 'true'", Integer.class, id)).isEqualTo(1);
    }

    /** ② 最高权限本人同一生效时点再提交：409 BAR_BUSINESS_DAY_VERSION_CONFLICT，该酒吧已批准版本仍只有一行。 */
    @Test
    void masterSameEffectiveAtTwiceConflicts() throws Exception {
        submitBar(tomorrow).andExpect(status().isOk());
        submitBar(tomorrow).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("BAR_BUSINESS_DAY_VERSION_CONFLICT"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM bar_business_day_configs WHERE bar_id = ? AND status = 'approved'", Integer.class, bar))
                .isEqualTo(1);
    }

    /** ③ 最高权限本人提交综合体营业日：即批准、无复核单。修复前 pending_review，断言红。 */
    @Test
    void masterComplexSubmitIsApprovedWithoutReview() throws Exception {
        JsonNode data = data(mockMvc.perform(post("/api/v1/amusement/business-day-configs").with(master()).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"idempotency_key":"abd434-%s","project_id":"%s","zone_id":"Asia/Shanghai","cutoff_hour":11,"min_cutoff_hour":9,
                         "max_cutoff_hour":12,"close_hour":7,"min_close_hour":5,"max_close_hour":8,"effective_at":"%s",
                         "reason":"依据已核实的营业计划","final_approver_id":null,"attachment_ids":[]}
                        """.formatted(UUID.randomUUID(), project, tomorrow)))
                .andExpect(status().isOk()));
        assertThat(data.path("status").asText()).isEqualTo("approved");
        assertThat(data.hasNonNull("review_id")).isFalse();
        assertThat(jdbc.queryForObject("SELECT decided_by FROM amusement_business_day_configs WHERE id = ?", String.class, data.path("id").asText()))
                .isEqualTo(SessionIssuer.MASTER_USER_ID);
    }

    private ResultActions submitBar(Instant effectiveAt) throws Exception {
        return mockMvc.perform(post("/api/v1/bar-business-day-configs").with(master()).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key":"bbd434-%s","bar_id":"%s","cutoff_hour":11,"min_cutoff_hour":9,"max_cutoff_hour":12,
                 "close_hour":7,"min_close_hour":5,"max_close_hour":8,"effective_at":"%s","reason":"依据已核实的营业计划",
                 "final_approver_id":null,"attachment_ids":[]}
                """.formatted(UUID.randomUUID(), bar, effectiveAt)));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString()).path("data");
    }

    private static RequestPostProcessor master() {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME, SessionIssuer.MASTER_ACCOUNT_TYPE,
                "platform-company", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }
}
