package com.complex.platform.settlement;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第十八批 DP 段第 512 条 512-R1：最高权限本人转正超池的配置草案时，守卫自动记的批准行与排期同进同退——生效起始日期已到 409
 * SETTLEMENT_CONFIG_EFFECTIVE_DATE_PASSED 时批准行不留下（SettlementConfigWriteService.activateDraft 的 @Transactional）。
 *
 * <p>验的是事务边界，故不开测试事务：prod 档、最高权限 USB 签名破窗登录（不建账号）、真实 HTTP；方案按库内形状直接造（本项目版，自 2000-01-01 起在用，
 * 第一段本酒吧固定 3000），造数同 {@link PoolTrialFixture}，@AfterEach 按本类后缀删掉；破窗登录落下的保留超管账号、凭证、会话与设备，
 * 用例前库里没有的一并删掉（别的用例按「库里没有最高权限账号」造身份）。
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
class PassPoolOverflowCommitJdbcTests {

    private static final String BASE = "/api/v1/settlement/config";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private BusinessDayResolver businessDays;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private PoolTrialFixture fx;
    private String pass;
    private String version;
    private boolean masterExisted;

    @BeforeEach
    void seed() {
        masterExisted = jdbc.queryForObject("SELECT count(*) FROM access_users WHERE id = ?", Integer.class, SessionIssuer.MASTER_USER_ID) > 0;
        fx = new PoolTrialFixture(jdbc, s);
        String bar = fx.bar("c512c");
        pass = fx.singlePass(bar);
        version = "tdsv_c512c_" + s;
        jdbc.update("INSERT INTO ticket_distribution_scheme_versions (id, project_id, status, drafted_by, approved_by, notified_at, effective_at)"
                + " VALUES (?, ?, 'notified', 'usr_c512_seed', 'usr_c512_head', TIMESTAMPTZ '2000-01-01 00:00:00+08', TIMESTAMPTZ '2000-01-01 00:00:00+08')",
                version, fx.project);
        jdbc.update("INSERT INTO ticket_distribution_first_segment_rows (version_id, merchant_id, rule_type, fixed_amount_cent) VALUES (?, ?, 'fixed', 3000)",
                version, bar);
    }

    @AfterEach
    void clear() {
        String p = fx.project;
        jdbc.update("DELETE FROM pass_pool_overflow_lines WHERE project_id = ?", p);
        jdbc.update("DELETE FROM pass_pool_overflow_applications WHERE change_id IN (SELECT id FROM channel_fee_configs WHERE project_id = ?)", p);
        jdbc.update("DELETE FROM ticket_distribution_scheme_versions WHERE id = ?", version);
        jdbc.update("DELETE FROM channel_fee_configs WHERE project_id = ?", p);
        jdbc.update("DELETE FROM comprehensive_service_fee_configs WHERE project_id = ?", p);
        jdbc.update("DELETE FROM pass_gift_cost_configs WHERE project_id = ?", p);
        jdbc.update("DELETE FROM ticket_dynamic_pricing_rules WHERE ticket_type_id = ?", pass);
        jdbc.update("DELETE FROM ticket_price_rules WHERE ticket_type_id = ?", pass);
        jdbc.update("DELETE FROM ticket_type_entitlements WHERE ticket_type_id = ?", pass);
        jdbc.update("DELETE FROM entitlement_templates WHERE id LIKE ?", "ptr_et_%_" + s);
        jdbc.update("DELETE FROM ticket_types WHERE id = ?", pass);
        jdbc.update("DELETE FROM merchants WHERE project_id = ?", p);
        jdbc.update("DELETE FROM projects WHERE id = ?", p);
        if (!masterExisted) {
            String m = SessionIssuer.MASTER_USER_ID;
            jdbc.update("DELETE FROM auth_sessions WHERE user_id = ?", m);
            jdbc.update("DELETE FROM auth_credentials WHERE user_id = ?", m);
            jdbc.update("DELETE FROM browser_devices WHERE first_user_id = ?", m);
            jdbc.update("DELETE FROM access_users WHERE id = ?", m);
        }
    }

    /**
     * 最高权限本人存美团每张固定 13.00 元的渠道费草案（次日生效；池 29.43 元，每份超出 0.57 元，照存），草案生效起始日期再改到昨天（营业日），本人转正：
     * 守卫先自动记批准行，随后排期报 409 SETTLEMENT_CONFIG_EFFECTIVE_DATE_PASSED，批准行随之回滚、不留下。
     * 变异验证：去掉 activateDraft 上的 @Transactional，批准行留库、计数断言即红。
     */
    @Test
    void approvalRecordedForAMasterActivationRollsBackWhenTheEffectiveDateHasPassed() throws Exception {
        RequestPostProcessor master = new WebLoginFixture(mockMvc, jdbc).master();
        LocalDate today = businessDays.businessDate(fx.project, null, Instant.now());
        MvcResult saved = mockMvc.perform(post(BASE + "/channel-fee").with(master).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key": "c512c-%s", "project_id": "%s", "fee_layer": "sales", "channel": "meituan", "fee_bps": 0,
                 "fixed_amount_cent": 1300, "effective_from": "%s"}""".formatted(s, fx.project, today.plusDays(1)))).andReturn();
        assertThat(saved.getResponse().getStatus()).as(saved.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
        String draft = jdbc.queryForObject("SELECT id FROM channel_fee_configs WHERE project_id = ? AND channel = 'meituan' AND is_draft AND status = 'active'",
                String.class, fx.project);
        jdbc.update("UPDATE channel_fee_configs SET effective_from = ? WHERE id = ?", Date.valueOf(today.minusDays(1)), draft);

        MvcResult refused = mockMvc.perform(post(BASE + "/channel_fee/" + draft + "/activate").with(master)).andReturn();

        assertThat(refused.getResponse().getStatus()).isEqualTo(409);
        JsonNode body = json.readTree(refused.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(body.path("detail_code").asText()).isEqualTo("SETTLEMENT_CONFIG_EFFECTIVE_DATE_PASSED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pass_pool_overflow_applications WHERE change_id = ?", Integer.class, draft))
                .as("批准行随排期失败回滚").isZero();
        assertThat(jdbc.queryForObject("SELECT status FROM channel_fee_configs WHERE id = ?", String.class, draft)).isEqualTo("active");
    }
}
