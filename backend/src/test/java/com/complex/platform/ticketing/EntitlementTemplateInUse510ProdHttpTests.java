package com.complex.platform.ticketing;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.support.TicketSalesContractTestFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EN 段第 510 条（BSM:573「下线就不能再用：已存档的票种、商品等，不能再被拿去下单、配价、组套餐——杜绝「明明下线了还能卖出去」」；规矩 12「在配置环节拦住，不做事后兜底」）：
 * 权益模板正被在架票种或待审的票种规则版本使用的不许存档（510-R1）；票上有已存档权益的不能发布、不能恢复在售（510-R2）。prod 档真实网页登录、真实接口。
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
class EntitlementTemplateInUse510ProdHttpTests {

    private static final String IN_USE = "ENTITLEMENT_TEMPLATE_IN_USE";
    private static final String ARCHIVED = "ENTITLEMENT_TEMPLATE_ARCHIVED";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    private TicketPassWebFixture fx;
    private String project;
    private String bar;
    private String pass;
    private String entry;

    /** 一张酒吧通票草稿：本店有价入场 100 元＋平台出资赠酒一杯。 */
    @BeforeEach
    void seed() throws Exception {
        fx = new TicketPassWebFixture(mockMvc, jdbc, transactions);
        project = fx.project("权益存档综合体");
        bar = fx.merchant("权益存档酒吧", "bar", project);
        pass = fx.type("权益存档通票", 10000L, "");
        entry = fx.bindBar(pass, bar, 10000L);
    }

    /** 510-R1 ①④：在架票种正在用的入场模板，提交人与最高权限本人存档都 409 并写明票名；票种存档以后才存得了。修前提交人存档 200：状态断言即红。 */
    @Test
    void templateOnSaleCannotBeArchivedUntilTheTicketTypeIsArchived() throws Exception {
        fx.publishAndApprove(pass);

        fx.assertConflict(() -> template(fx.submitter, entry, "archive"), IN_USE, "正在被票种「权益存档通票" + fx.s + "」使用", "请先存档这些票种");
        RequestPostProcessor master = fx.web.master();
        fx.assertConflict(() -> template(master, entry, "archive"), IN_USE, "权益存档通票" + fx.s);

        fx.data(ticket("archive"));
        assertThat(fx.data(template(fx.submitter, entry, "archive")).path("archived_at").asText()).isNotBlank();
    }

    /**
     * 510-R1 ②、510-R2 ①：只被草稿票引用的餐饮小食模板可以存档；这张草稿票再发布 409 并写明权益名，取消存档后发布 200。
     * 修前带着已存档的权益也发布 200：状态断言即红。
     */
    @Test
    void draftTicketWithAnArchivedTemplateCannotBePublished() throws Exception {
        String snack = snack();
        fx.data(fx.bind(pass, snack, 0L));
        fx.data(template(fx.submitter, snack, "archive"));

        fx.assertConflict(() -> fx.publish(pass), ARCHIVED, "已存档，不能发布", "请先在已存档内容里取消存档该权益");

        fx.data(template(fx.submitter, snack, "unarchive"));
        fx.data(fx.publish(pass));
    }

    /**
     * 510-R1 ③：已上架通票加一份餐饮小食存进草稿版并提交审批，待审期间小食模板存档 409；撤回后可以存档。
     * 510-R2 ③：再另起草稿版引用了随后存档的模板，提交审批 409，旧版照常下单 200。修前待审期间存档 200：状态断言即红。
     */
    @Test
    void pendingRuleVersionHoldsItsTemplateAndArchivedTemplateBlocksSubmission() throws Exception {
        fx.publishAndApprove(pass);
        String snack = snack();
        fx.data(fx.bind(pass, snack, 0L));
        fx.data(fx.publish(pass));

        fx.assertConflict(() -> template(fx.submitter, snack, "archive"), IN_USE, "权益存档通票" + fx.s, "规则在审批中的先撤回提交");

        fx.data(fx.write(fx.submitter, "ticket-types/" + pass + "/rule-versions/withdraw", "\"reason\": \"先不加小食\""));
        String other = snack();
        fx.data(fx.bind(pass, other, 0L));
        fx.data(template(fx.submitter, snack, "archive"));
        fx.data(template(fx.submitter, other, "archive"));
        fx.assertConflict(() -> fx.publish(pass), ARCHIVED, "已存档，不能发布");

        TicketSalesContractTestFixtures.approvedPublished(jdbc, new ObjectMapper(), pass, project, bar);
        RequestPostProcessor seller = fx.web.staff("usr_e510_" + fx.s, "platform_admin", "org_1", null, "ticket.order.create");
        assertThat(fx.data(fx.write(seller, "orders", "\"ticket_type_id\": \"" + pass + "\", \"quantity\": 1, \"sales_channel\": \"admin\""))
                .path("amount_cent").asLong()).isEqualTo(10000L);
    }

    /** 510-R2 ②：已上架票存档后其入场模板也存了档，恢复在售 409；先恢复模板再恢复票种 200。修前直接恢复 200：状态断言即红。 */
    @Test
    void archivedTicketCannotReturnToSaleWhileItsTemplateIsArchived() throws Exception {
        fx.publishAndApprove(pass);
        fx.data(ticket("archive"));
        fx.data(template(fx.submitter, entry, "archive"));

        fx.assertConflict(() -> ticket("unarchive"), ARCHIVED, "已存档，不能恢复在售");

        fx.data(template(fx.submitter, entry, "unarchive"));
        assertThat(fx.data(ticket("unarchive")).path("archived_at").isNull()).isTrue();
    }

    /** 餐饮商户提供的零元小食模板。 */
    private String snack() throws Exception {
        return fx.template(fx.merchant("权益存档餐厅", "catering", project), "餐饮小食", "dining");
    }

    private MvcResult template(RequestPostProcessor who, String id, String action) throws Exception {
        return fx.write(who, "entitlement-templates/" + id + "/" + action, "\"reason\": \"不再供应\"");
    }

    private MvcResult ticket(String action) throws Exception {
        return fx.write(fx.submitter, "ticket-types/" + pass + "/" + action, "\"reason\": \"季节调整\"");
    }
}
