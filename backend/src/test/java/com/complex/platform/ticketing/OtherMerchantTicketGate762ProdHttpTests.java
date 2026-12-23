package com.complex.platform.ticketing;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.support.WebLoginFixture;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EN 段第 762 条 762-R1（ENUM:195「选“其他”的商户，必须在商户档案里指定一家主管公司并说明理由，未指定的不得开通任何结算与分账。」；规矩 12 在配置环节拦住；
 * 规矩 40 给人看的提示写名称）：没指定主管公司的「其他」商户的权益，绑票与发布都拦，写明去商户档案补齐。prod 档真实网页登录、真实接口；这类档案由招商签约自动建档
 * 留下（形状见 LeasingSignAtomicityJdbcIntegrationTests：业态 other、主管公司为空），这里直插同样一行。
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
class OtherMerchantTicketGate762ProdHttpTests {

    private static final String MISSING = "MERCHANT_SUPERVISING_COMPANY_MISSING";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    private TicketPassWebFixture fx;
    private String other;
    private String pass;
    private String meal;

    /** 酒吧通票草稿（酒吧入场 100 元、赠酒一杯），另有「其他」商户的有价套餐模板，票价按两者合计 130 元。 */
    @BeforeEach
    void seed() throws Exception {
        fx = new TicketPassWebFixture(mockMvc, jdbc, transactions);
        String project = fx.project("其他商户综合体");
        other = fx.merchant("签约自动建档商户", "other", project);
        pass = fx.type("含其他商户通票", 13000L, "");
        fx.bindBar(pass, fx.merchant("其他商户酒吧", "bar", project), 10000L);
        meal = fx.template(other, "体验套餐", "dining");
    }

    /** ①③ 有价、零元权益绑到草稿票都 409，写商户名、不写商户编号。修前绑定 200：状态断言即红。 */
    @Test
    void entitlementOfAnUnsupervisedOtherMerchantCannotBeBoundUntilTheProfileIsCompleted() {
        String message = fx.assertConflict(() -> fx.bind(pass, meal, 3000L), MISSING,
                "商户「签约自动建档商户" + fx.s + "」业态为「其他」，还没有在商户档案指定主管公司；请先去商户档案补齐");
        assertThat(message).doesNotContain(other);
        fx.assertConflict(() -> fx.bind(pass, meal, 0L), MISSING, "签约自动建档商户" + fx.s);
    }

    /** ① 后半：档案补齐主管公司（娱乐平台公司）后绑定、提交发布都 200。 */
    @Test
    void completedProfileLetsTheEntitlementBeBoundAndPublished() throws Exception {
        supervise(TicketPassWebFixture.ENT);
        fx.data(fx.bind(pass, meal, 3000L));
        fx.data(fx.publish(pass));
    }

    /**
     * ② 先绑定、再清空主管公司（档案现行接口不许清空，直接改库作口径回归）：娱乐平台公司员工、平台管理员、最高权限本人发布都 409 同一个码。
     * 修前平台管理员与最高权限发布不拦，娱乐平台公司员工得到的是写商户编号的 REVENUE_STREAM_ATTRIBUTION_MISSING：断言即红。
     */
    @Test
    void publishingIsRefusedForEveryIdentityWhileTheCompanyIsMissing() throws Exception {
        supervise(TicketPassWebFixture.ENT);
        fx.data(fx.bind(pass, meal, 3000L));
        supervise(null);
        RequestPostProcessor admin = fx.web.staff("usr_g762_" + fx.s, "platform_admin", "org_1", null, "ticket.product.manage");
        RequestPostProcessor master = fx.web.master();
        for (RequestPostProcessor who : java.util.List.of(fx.submitter, admin, master)) {
            fx.assertConflict(() -> fx.publish(who, pass), MISSING, "签约自动建档商户" + fx.s, "请先去商户档案补齐");
        }
    }

    private void supervise(String company) {
        jdbc.update("UPDATE merchants SET supervising_company_id = ?, supervising_company_reason = ? WHERE id = ?", company,
                company == null ? null : "无对应经营域", other);
    }
}
