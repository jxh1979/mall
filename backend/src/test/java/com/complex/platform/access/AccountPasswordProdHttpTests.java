package com.complex.platform.access;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/** 第十八批 FJ 段第 852 条：本人改密（验原密码）与管理员重置；改完撤销该账号全部会话；密码不少于 8 位；留痕不写密码。 */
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
class AccountPasswordProdHttpTests {

    private static final String MANAGE = "access.user.manage";
    private static final String NEW_PASSWORD = "b186-new-password";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_pwd_a_" + s;
    private final String merchant = "mch_pwd_a_" + s;

    /** 收银员自己改密：原密码错、新密码 7 位都拒绝且会话照旧；改成后全部会话作废，旧密码登不进、新密码能登。 */
    @Test
    void employeeChangesOwnPasswordWithOldOne() throws Exception {
        String cashier = "usr_pwd_c_" + s;
        RequestPostProcessor session = web().staff(cashier, "staff", project, merchant);

        change(session, "wrong-old-password", NEW_PASSWORD).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("OLD_PASSWORD_INCORRECT"));
        change(session, WebLoginFixture.PASSWORD, "1234567").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("8 位")));
        assertAlive(session);

        change(session, WebLoginFixture.PASSWORD, NEW_PASSWORD).andExpect(status().isOk());

        assertSessionsRevoked(session, cashier);
        login(cashier, WebLoginFixture.PASSWORD).andExpect(status().isUnauthorized());
        login(cashier, NEW_PASSWORD).andExpect(status().isOk());
        assertAudit("access.user.password_changed", cashier, cashier);
    }

    /** 忘了密码：持 access.user.manage 的同项目管理员重置；7 位拒绝；重置后员工旧会话作废、用新密码登录。 */
    @Test
    void managerResetsForgottenPassword() throws Exception {
        String cashier = "usr_pwd_c_" + s;
        String manager = "usr_pwd_m_" + s;
        WebLoginFixture web = web();
        RequestPostProcessor employee = web.staff(cashier, "staff", project, merchant);
        RequestPostProcessor session = web.staff(manager, "staff", project, null, MANAGE);

        reset(session, cashier, "1234567").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(containsString("8 位")));
        assertAlive(employee);

        reset(session, cashier, NEW_PASSWORD).andExpect(status().isOk());

        assertSessionsRevoked(employee, cashier);
        login(cashier, WebLoginFixture.PASSWORD).andExpect(status().isUnauthorized());
        login(cashier, NEW_PASSWORD).andExpect(status().isOk());
        assertAudit("access.user.password_reset", cashier, manager);
    }

    /** 没权限、管不到的账号、平台管理员（非平台管理员去重置）、最高权限（凭 U 盘登录，谁都不能给它设密码）都拒绝，密码不变。 */
    @Test
    void resetStaysWithinReachAndNeverTakesOverHigherAccounts() throws Exception {
        String cashier = "usr_pwd_c_" + s;
        String admin = "usr_pwd_p_" + s;
        WebLoginFixture web = web();
        web.staff(cashier, "staff", project, merchant);
        RequestPostProcessor platformAdmin = web.staff(admin, "platform_admin", project, null, MANAGE);
        web.master();

        denied(web.staff("usr_pwd_n_" + s, "staff", project, null), cashier, "PERMISSION_DENIED");
        denied(web.staff("usr_pwd_o_" + s, "staff", "prj_pwd_b_" + s, null, MANAGE), cashier, "CROSS_ORG_FORBIDDEN");
        denied(web.staff("usr_pwd_s_" + s, "staff", project, "mch_pwd_b_" + s, MANAGE), cashier, "CROSS_MERCHANT_FORBIDDEN");
        denied(web.staff("usr_pwd_m_" + s, "staff", project, null, MANAGE), admin, "PLATFORM_ADMIN_REQUIRED");
        denied(platformAdmin, SessionIssuer.MASTER_USER_ID, "MASTER_AUTHORITY_PASSWORD_FORBIDDEN");
        reset(platformAdmin, "usr_pwd_missing_" + s, NEW_PASSWORD).andExpect(status().isNotFound());

        login(cashier, WebLoginFixture.PASSWORD).andExpect(status().isOk());
        reset(platformAdmin, admin, NEW_PASSWORD).andExpect(status().isOk());
    }

    /** 开户同一口径：外部协作账号初始密码 7 位拒绝。 */
    @Test
    void openingAccountRejectsShortPassword() throws Exception {
        RequestPostProcessor session = web().staff("usr_pwd_m_" + s, "staff", project, null, MANAGE);

        send(session, "/api/v1/access/users", Map.of("idempotency_key", "pwd-open-" + s, "username", "外包账号" + s, "password", "1234567",
                "account_type", "outsourced_vendor", "organization_id", project))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value(containsString("8 位")));
    }

    private WebLoginFixture web() {
        return new WebLoginFixture(mockMvc, jdbc);
    }

    private ResultActions change(RequestPostProcessor session, String oldPassword, String newPassword) throws Exception {
        return send(session, "/api/v1/access/me/password",
                Map.of("idempotency_key", "pwd-change-" + System.nanoTime(), "old_password", oldPassword, "new_password", newPassword));
    }

    private ResultActions reset(RequestPostProcessor session, String userId, String newPassword) throws Exception {
        return send(session, "/api/v1/access/users/" + userId + "/password-reset",
                Map.of("idempotency_key", "pwd-reset-" + System.nanoTime(), "new_password", newPassword));
    }

    private void denied(RequestPostProcessor session, String userId, String code) throws Exception {
        reset(session, userId, NEW_PASSWORD).andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value(code));
    }

    private ResultActions send(RequestPostProcessor session, String path, Map<String, String> body) throws Exception {
        return mockMvc.perform(post(path).with(session).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private ResultActions login(String username, String password) throws Exception {
        return mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("login_name", username, "password", password))));
    }

    private void assertAlive(RequestPostProcessor session) throws Exception {
        mockMvc.perform(get("/api/v1/access/effective-permissions").with(session)).andExpect(status().isOk());
    }

    private void assertSessionsRevoked(RequestPostProcessor session, String userId) throws Exception {
        mockMvc.perform(get("/api/v1/access/effective-permissions").with(session)).andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM auth_sessions WHERE user_id = ? AND status = 'active'", Integer.class, userId)).isZero();
    }

    private void assertAudit(String event, String userId, String actorId) {
        List<Map<String, Object>> rows = jdbc.queryForList(
                "SELECT actor_id, metadata::text AS metadata FROM audit_events WHERE event_name = ? AND business_id = ?", event, userId);
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).get("actor_id")).isEqualTo(actorId);
        assertThat((String) rows.get(0).get("metadata")).doesNotContain(NEW_PASSWORD, WebLoginFixture.PASSWORD);
    }
}
