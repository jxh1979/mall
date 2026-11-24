package com.complex.platform.access;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.support.StaffRequestFixture;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 CZ 段第 447 条 447-R1（BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」；BSM:588 最高权限「其权限由密钥的物理保管来把关，
 * 不再另设审批环节。」）：须审批权限码的授出闸放行最高权限本人——套含须审批码（bar.product.view）的外部审计模板、临时授出须审批码直接生效；
 * 非最高权限照旧 403 GRANT_REQUIRES_APPROVAL（既有回归 AccessServiceTests、AccessJdbcIntegrationTests、M006SecurityRegressionTests）。
 * 真库＋真实接口＋真实授权链，夹具随测试事务回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class PermissionTemplateMasterApply447Tests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "c447_prj_" + s;
    private StaffRequestFixture staffs;

    @BeforeEach
    void setUp() {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','最高权限本人授出综合体','active',now(),now())",
                project);
        staffs = new StaffRequestFixture(jdbc);
    }

    /** ① 最高权限本人先划定外审数据时段，再套外部审计模板：200，有套用行、留痕权限码含须审批的 bar.product.view。修复前 403 GRANT_REQUIRES_APPROVAL，断言红。 */
    @Test
    void masterAppliesExternalAuditTemplateDirectly() throws Exception {
        String vendor = "usr_c447_vendor_" + s;
        staffs.staff(vendor, "outsourced_vendor", project, null);
        mockMvc.perform(put("/api/v1/access/users/" + vendor + "/audit-data-window").with(master())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"" + key() + "\",\"data_from\":\"2026-01-01\",\"data_to\":\"2026-12-31\"}"))
                .andExpect(status().isOk());
        String applyKey = key();

        mockMvc.perform(post("/api/v1/access/permission-templates/tpl_auditor_external/apply").with(master())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"" + applyKey + "\",\"target_user_ids\":[\"" + vendor + "\"]}"))
                .andExpect(status().isOk());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM permission_template_applications WHERE template_id = 'tpl_auditor_external'"
                + " AND target_id = ?", Integer.class, vendor)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'permission_template.applied'"
                + " AND idempotency_key = ? AND metadata->'permission_codes' @> '[\"bar.product.view\"]'::jsonb", Integer.class, applyKey)).isEqualTo(1);
    }

    /** ② 最高权限本人临时授出须审批码 bar.product.view 给本项目员工：200，有该员工的临时授权行。修复前 403 GRANT_REQUIRES_APPROVAL，断言红。 */
    @Test
    void masterTemporaryGrantOfApprovalCodeIsDirect() throws Exception {
        String staff = "usr_c447_staff_" + s;
        staffs.staff(staff, "staff", project, null);

        mockMvc.perform(post("/api/v1/access/temporary-grants").with(master())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"" + key() + "\",\"target_user_id\":\"" + staff + "\","
                                + "\"permission_codes\":[\"bar.product.view\"],\"valid_until\":\"" + Instant.now().plus(1, ChronoUnit.DAYS)
                                + "\",\"reason\":\"最高权限本人临时授出\"}"))
                .andExpect(status().isOk());

        assertThat(jdbc.queryForObject("SELECT count(*) FROM temporary_permission_grants WHERE subject_id = ? AND permission_code = 'bar.product.view'",
                Integer.class, staff)).isEqualTo(1);
    }

    private static String key() {
        return "c447-" + UUID.randomUUID();
    }

    /** 最高权限本人（保留超管账号，组织 platform-company、无商户），经后台 Web 终端。 */
    private static RequestPostProcessor master() {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME,
                SessionIssuer.MASTER_ACCOUNT_TYPE, "platform-company", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }
}
