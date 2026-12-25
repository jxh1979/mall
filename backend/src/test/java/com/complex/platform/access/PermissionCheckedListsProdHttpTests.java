package com.complex.platform.access;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.support.WebLoginFixture;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 GZ 段 1325-R1：判断权限时顺带把到期授权置为过期，这几个查询开着只读事务，真后端一打开就报 500。
 * 不开测试事务，外面套了可写事务就测不出来。
 */
@AutoConfigureMockMvc
@ActiveProfiles("prod")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}",
        "complex.database.credential-separation.enforced=false",
        "ticket.credential.signing.secret=prod-test-ticket-signing-secret-32-bytes-minimum",
        "bar.invitation.signing.secret=prod-test-bar-invitation-signing-secret-32-bytes-minimum",
        "compliance.wecom.webhook.signing.secret=prod-test-wecom-webhook-signing-secret-32-bytes-minimum",
        "keyvault.keys.pii=prod-test-pii-keyvault-secret-32-bytes-minimum",
        "keyvault.keys.pii-index=prod-test-pii-index-blind-secret-32-bytes-minimum"
})
class PermissionCheckedListsProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AccessRepository access;
    @Autowired private PlatformTransactionManager transactions;

    /** 最高权限登录写进库的账号行不清，后面直接拼最高权限会话的用例会被判成账号归属已变更。 */
    @AfterEach
    void dropMaster() {
        jdbc.update("DELETE FROM access_users WHERE id = ?", SessionIssuer.MASTER_USER_ID);
    }

    @Test
    void theListsOpen() throws Exception {
        RequestPostProcessor master = new WebLoginFixture(mockMvc, jdbc).master();
        String close = "fdc_ro_" + System.nanoTime();
        jdbc.update("INSERT INTO finance_daily_closes(id,business_date,scope_type,scope_id,status,created_at)"
                + " VALUES (?, DATE '2026-08-01', 'project', ?, 'pending_confirm', now())", close, "prj_" + close);
        for (String path : new String[] {"/api/v1/settlement/config/retro-applications", "/api/v1/settlement/config/retro-incentive-applications",
                "/api/v1/settlement/config/pool-overflow-applications", "/api/v1/loyalty/stored-value/counter-topup-corrections/candidates",
                "/api/v1/finance/daily-closes/" + close + "/retro-adjustments"}) {
            assertThat(mockMvc.perform(get(path).with(master)).andReturn().getResponse().getStatus()).as(path).isEqualTo(200);
        }
        assertThat(mockMvc.perform(get("/api/v1/settlement/config/retro-applications/none").with(master)).andReturn().getResponse().getStatus())
                .as("没有这张申请").isEqualTo(404);
    }

    /** 只读事务里不清理，但到期的临时授权、模板套用照样不算数；下一次可写的判断才置为过期并各留一条记录。 */
    @Test
    void expiredGrantsStayRefusedInReadOnlyQueries() throws Exception {
        String s = String.valueOf(System.nanoTime());
        String user = "usr_ro_" + s;
        RequestPostProcessor staff = new WebLoginFixture(mockMvc, jdbc).staff(user, "staff", "prj_ro_" + s, null);
        jdbc.update("INSERT INTO temporary_permission_grants (id, grant_group_id, subject_type, subject_id, permission_code, reason, granted_at,"
                + " valid_from, expires_at) VALUES (gen_random_uuid(), ?, 'user', ?, 'settlement.config.view', '代班一天', now() - interval '2 days',"
                + " now() - interval '2 days', now() - interval '1 day')", "grp_ro_" + s, user);
        jdbc.update("INSERT INTO permission_templates (id, template_code, template_name, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'active', now(), now())", "tpl_ro_" + s, "tpl_ro_" + s, "到期授权回归模板" + s);
        jdbc.update("INSERT INTO permission_template_items (template_id, permission_code, effect) VALUES (?, 'settlement.config.view', 'grant')",
                "tpl_ro_" + s);
        jdbc.update("INSERT INTO permission_template_applications (id, template_id, target_type, target_id, valid_until, status, applied_by, applied_at)"
                + " VALUES (?, ?, 'user', ?, now() - interval '1 day', 'active', 'access-api', now() - interval '2 days')",
                "pta_ro_" + s, "tpl_ro_" + s, user);
        TransactionTemplate readOnly = new TransactionTemplate(transactions);
        readOnly.setReadOnly(true);

        List<AccessRepository.PermissionEffect> inReadOnly = readOnly.execute(status -> access.findPermissionEffects(user, Instant.now()));
        assertThat(inReadOnly).isEmpty();
        assertThat(grantStatuses(user)).as("只读事务不写库").isEqualTo("active/active/0");
        assertThat(mockMvc.perform(get("/api/v1/settlement/config/retro-applications").with(staff)).andReturn().getResponse().getStatus())
                .as("授权已过期，只读查询照样拒绝").isEqualTo(403);

        assertThat(access.findPermissionEffects(user, Instant.now())).isEmpty();
        assertThat(grantStatuses(user)).as("可写的判断照旧清理并留痕").isEqualTo("expired/expired/2");
    }

    private String grantStatuses(String user) {
        return jdbc.queryForObject("SELECT (SELECT status FROM temporary_permission_grants WHERE subject_id = ?) || '/'"
                + " || (SELECT status FROM permission_template_applications WHERE target_id = ?) || '/'"
                + " || (SELECT count(*) FROM permission_template_usage_logs WHERE user_id = ?)", String.class, user, user, user);
    }
}
