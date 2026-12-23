package com.complex.platform.ticketing;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.amusement.AmusementBusinessDayService;
import com.complex.platform.amusement.AmusementRepository;
import com.complex.platform.amusement.AmusementSessionLifecycleService;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第十八批 DQ 段第 552 条 552-R1（BSM:1463 / PGM:580「在商户档案上标注为自营的商户视同公司自有」；BSM:753「游乐票与游乐核销收入统一归游乐公司确认全额……
 * 与实际提供服务的游乐商户结算」；BSM:755 收支两条线；第十八批裁决 99①；先例第 708 条「自己对自己不构成往来」）：项目所属游乐商户合作方式为自营时，
 * 入场不做游乐域内结算、不记结算行。
 *
 * <p>prod 档：入口账号走真实网页登录（WebLoginFixture），入场走员工端门票核销屏真实请求形状（蛇形键、真实授权链），结算行在入场事务里同步固化。夹具照
 * {@link AmusementTicketJdbcFixture}（真实项目、已批准营业日、开放场次与父票）；所属商户与目录条目由夹具直写。入场要真提交，本类不开测试事务、逐项清理
 * （商户、目录条目与登录账号留库，中文名、纯数字后缀）。</p>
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
class AmusementDomainSettlementSelfOperatedProdHttpTests {

    private static final ObjectMapper JSON = new ObjectMapper();

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private AmusementRepository repository;
    @Autowired private AmusementSessionLifecycleService lifecycle;
    @Autowired private AmusementBusinessDayService days;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MockMvc mockMvc;

    private final String s = String.valueOf(System.nanoTime());
    private final String merchant = "ads_self_" + s;
    private final String code = "sku_ads_self_" + s;
    private AmusementTicketJdbcFixture.Data f;

    @AfterEach
    void cleanup() {
        try {
            if (f != null) {
                jdbc.update("DELETE FROM amusement_domain_settlement_lines WHERE amusement_project_id = ?", f.project());
                AmusementTicketJdbcFixture.cleanupTicket(jdbc, f);
                AmusementTicketJdbcFixture.cleanupProject(jdbc, f);
            }
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    /**
     * 项目引用了所属商户已获批的目录条目（3000 分），所属商户合作方式为自营：网页登录的平台入口账号经真实请求入场，核销成功、次数照扣，没有这次核销的
     * 游乐域内结算行。改前照记一行 settled/3000：行数断言红。对照（租赁等非自营商户照旧记行）由 AmusementDomainSettlementJdbcIntegrationTests 覆盖。
     */
    @Test
    void selfOperatedMerchantAdmitsWithoutSettlementLine() throws Exception {
        f = AmusementTicketJdbcFixture.seed(jdbc, repository, lifecycle, days, reviews, 3, "per_use", 10);
        SecurityContextHolder.clearContext();
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, cooperation_form, status, created_at, updated_at)"
                + " VALUES (?, ?, 'amusement', ?, 'self_operated', 'active', now(), now())", merchant, "游乐自营测试商户" + s, f.complex());
        jdbc.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, updated_by,"
                + " created_at, updated_at) VALUES (?, ?, ?, 'service', '游乐自营测试条目', 3000, 'active', FALSE, 'seed_552', now(), now())",
                code + "_v1", code, merchant);
        jdbc.update("UPDATE amusement_projects SET merchant_id = ?, catalog_item_code = ? WHERE id = ?", merchant, code, f.project());
        RequestPostProcessor gate = new WebLoginFixture(mockMvc, jdbc).staff("usr_ads_self_" + s, "platform_admin", f.complex(), null,
                "amusement.verification.execute", "verification.execute");

        String body = mockMvc.perform(post("/api/v1/ticketing/verifications").with(gate).contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("idempotency_key", "ads_self_" + f.code(), "credential_type", "qr",
                                "credential_payload", TicketCodeFixture.dynamic(jdbc, f.code(), TicketCodeFixture.PROD_SECRET), "device_id", f.device(), "point_id", f.point(),
                                "business_context", Map.of("scenario", "ticket_checkin", "staff_id", "gate")))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("success"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String verification = JSON.readTree(body).path("data").path("id").asText();

        assertThat(jdbc.queryForObject("SELECT count(*) FROM amusement_domain_settlement_lines WHERE verification_id = ?", Integer.class,
                verification)).as("自营商户视同公司自有：不记游乐域内结算行").isZero();
        assertThat(jdbc.queryForObject("SELECT used_times FROM issued_entitlements WHERE id = ?", Integer.class, f.entitlement()))
                .as("入场照常扣次").isEqualTo(1);
    }
}
