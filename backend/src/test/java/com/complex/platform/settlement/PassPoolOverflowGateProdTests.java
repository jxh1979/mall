package com.complex.platform.settlement;

// 文件版本：V0.04

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 DP 段第 512 条 512-R1（规矩 62「方案生效后改配置会让通票第一段超池：照追溯激励开审批——改佣金、支付通路费、门票综合服务费、预估成本、内部结算价、
 * 票价、上架票种、恢复在售、改权益组成会超池时可提申请……有平台审批权限的人批了才生效……批准的超出额记下来，之后的改动不得再超过它；最高权限本人改的直接生效」；
 * ENUM:52「试算不通过的配置无效、不得生效」；2026-12-10 18DP 控制席判定第 1、3、6、8 点）：发起那一步照存、照送审，响应带 pool_overflow；生效那一步超过批准额
 * 409 PASS_POOL_OVERFLOW；最高权限本人直接生效并自动记一份已批准申请；负池优先（GC-Q1）；批准额挂「方案版本×票种×综合体」、不设期限；激励按期次封顶（JDP-14）。
 *
 * <p>prod 档真实网页登录，最高权限走 USB 签名破窗登录；真实 HTTP、蛇形键。造数同 {@link PoolTrialFixture}（单人单次通票最不利一份池 3123，美团每张固定 1000，
 * 酒吧份额＝固定额×4500/7500），随测试事务回滚；预期 409 的请求放进保存点发。方案：本项目版，第一段本酒吧固定金额，起草人起草、复核人转正，
 * 生效营业日 E＝今天＋出厂通告期（由真实转正定），各排期日取 E 之后的固定偏移。
 *
 * <p>⑩～⑫ 是 512-R3（分账方案转正）：转正连同已排期的配置逐日再试，超池 409 PASS_POOL_OVERFLOW、最高权限也拦；凭已批首次激励转正时今天超出额变大
 * 按试算不通过报 POOL_TRIAL_FAILED。排期日一律取今天后第 40 天（出厂通告期 1 个月之后、夹具动态价 60 天窗口之内）。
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
class PassPoolOverflowGateProdTests {

    private static final String BASE = "/api/v1/settlement/config";
    private static final String OVERFLOW = "按这个改动，以下通票第一段应分合计会超过最不利一张票的可分配池：";
    private static final String ENDING = "须先提交超池审批申请，经平台审批后才能生效（超出部分由娱乐平台公司承担）";
    private static final String SCHEME_ENDING = "可调低第一段另起草案，或等该日的配置改动生效后再转正";
    private static final String MASTER = SessionIssuer.MASTER_USER_ID;

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private BusinessDayResolver businessDays;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private WebLoginFixture web;
    private PoolTrialFixture fx;
    private String bar;
    private String pass;
    private String version;
    private RequestPostProcessor drafter;
    private RequestPostProcessor reviewer;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        web = new WebLoginFixture(mockMvc, jdbc);
        fx = new PoolTrialFixture(jdbc, s);
        bar = fx.bar("c512");
        pass = fx.singlePass(bar);
        drafter = web.staff("usr_d512_" + s, "platform_admin", "org", null, "settlement.config.view", "settlement.config.manage");
        reviewer = web.staff("usr_r512_" + s, "platform_admin", "org", null, "settlement.config.view", "settlement.config.manage");
    }

    /**
     * ① 方案生效后起草人把美团每张固定额从 10.00 元调到 13.00 元（E 后第 1 天生效；酒吧份 7.80 元，池 29.43 元，每份超出 0.57 元）：保存 200 照存，
     * 响应 pool_overflow 一行；复核人转正 409 PASS_POOL_OVERFLOW，文案逐票写明、自 E 后第 1 天起，草案仍未转正、不落申请。
     * 修前保存响应没有 pool_overflow：行数断言即红。
     */
    @Test
    void raisedCommissionIsSavedWithPoolOverflowAndActivationIsRefused() throws Exception {
        LocalDate e = scheme(3000L);

        JsonNode saved = data(save(drafter, "channel-fee", meituan(1300L), e.plusDays(1)));
        JsonNode overflow = saved.path("pool_overflow");

        assertThat(overflow.size()).as("pool_overflow 一行").isEqualTo(1);
        JsonNode line = overflow.path(0);
        assertThat(line.path("ticket_type_id").asText()).isEqualTo(pass);
        assertThat(line.path("project_id").asText()).isEqualTo(fx.project);
        assertThat(line.path("scheme_version_id").asText()).isEqualTo(version);
        assertThat(line.path("lowest_price_cent").asLong()).isEqualTo(7500L);
        assertThat(line.path("first_segment_cent").asLong()).isEqualTo(3000L);
        assertThat(line.path("pool_cent").asLong()).isEqualTo(2943L);
        assertThat(line.path("excess_cent").asLong()).isEqualTo(57L);
        assertThat(line.path("approved_excess_cent").asLong()).isZero();
        assertThat(line.path("from_date").asText()).isEqualTo(e.plusDays(1).toString());
        String draft = channelDraft();
        // 512-R4：draft_id 指认照存的这份草案，页面凭它当场提交超池审批申请。修前响应没有 draft_id：此断言即红。
        assertThat(saved.path("draft_id").asText()).as("draft_id").isEqualTo(draft);

        MvcResult refused = isolated(() -> activate(reviewer, "channel_fee", draft));

        assertOverflow(refused, ticketName(pass) + "（", "第一段 30.00 元", "池 29.43 元", "每份超出 0.57 元", "已批超出 0.00 元",
                "自 " + RetroText.date(e.plusDays(1)) + "起");
        assertThat(statusOf("channel_fee_configs", draft)).as("草案仍未转正").isEqualTo("active");
        assertThat(applications()).isZero();
    }

    /**
     * 第十八批 EN 段第 712 条 712-R1（ENUM:52「确认第一段应分合计不超过该最低池金额的百分之百」；售票与池快照都不看权益模板是否存档）：同 ①，但这张在架通票的
     * 酒吧入场模板已存档（正常入口由 510-R1 拦住，直接造）：保存响应照样列这张票每份超出 0.57 元，复核人转正 409。修前试算漏掉这家酒吧、不列：行数断言即红。
     */
    @Test
    void passWithAnArchivedBarEntryTemplateIsStillTried() throws Exception {
        LocalDate e = scheme(3000L);
        jdbc.update("UPDATE entitlement_templates SET archived_at = now() WHERE merchant_id = ? AND entitlement_type = 'entry'", bar);

        JsonNode overflow = data(save(drafter, "channel-fee", meituan(1300L), e.plusDays(1))).path("pool_overflow");

        assertThat(overflow.size()).as("pool_overflow 一行").isEqualTo(1);
        assertThat(overflow.path(0).path("ticket_type_id").asText()).isEqualTo(pass);
        assertThat(overflow.path(0).path("excess_cent").asLong()).isEqualTo(57L);
        assertOverflow(isolated(() -> activate(reviewer, "channel_fee", channelDraft())), ticketName(pass) + "（", "每份超出 0.57 元");
    }

    /**
     * ② 最高权限本人存美团 15.00 元（E 后第 1 天；池 28.23 元，每份超出 1.77 元）即转正（第 600 条）、直接排期；自动记一份已批准申请（发起人、提交人、审批人
     * 都是最高权限本人，理由「最高权限本人改动，直接生效」）连同逐票行，留痕 settlement.config.pool_overflow.approved。之后起草人存 14.50 元
     * （E 后第 2 天；每份超出 1.47 元，在已批的 1.77 元以内）：保存响应 pool_overflow 为空，复核人转正 200、不另记。修前没有申请行：计数断言即红。
     */
    @Test
    void masterSelfActivationTakesEffectRecordsOneApprovalAndLaterChangesWithinItPass() throws Exception {
        LocalDate e = scheme(3000L);
        RequestPostProcessor master = web.master();
        data(save(master, "channel-fee", meituan(1500L), e.plusDays(1)));
        String draft = jdbc.queryForObject("SELECT id FROM channel_fee_configs WHERE project_id = ? AND channel = 'meituan' AND updated_by = ?",
                String.class, fx.project, MASTER);

        assertThat(statusOf("channel_fee_configs", draft)).as("直接排期").isEqualTo("scheduled");
        assertThat(applications()).as("自动记一份").isEqualTo(1);
        Map<String, Object> application = jdbc.queryForMap("SELECT * FROM pass_pool_overflow_applications WHERE change_id = ?", draft);
        assertThat(application).containsEntry("change_type", "channel_fee").containsEntry("status", "approved")
                .containsEntry("initiated_by", MASTER).containsEntry("submitted_by", MASTER).containsEntry("decided_by", MASTER)
                .containsEntry("reason", "最高权限本人改动，直接生效").containsEntry("max_excess_cent", 177L);
        Map<String, Object> line = jdbc.queryForMap("SELECT * FROM pass_pool_overflow_lines WHERE application_id = ?", application.get("id"));
        assertThat(line).containsEntry("scheme_version_id", version).containsEntry("ticket_type_id", pass)
                .containsEntry("project_id", fx.project).containsEntry("lowest_price_cent", 7500L).containsEntry("first_segment_cent", 3000L)
                .containsEntry("pool_cent", 2823L).containsEntry("excess_cent", 177L);
        assertThat(line.get("from_date").toString()).isEqualTo(e.plusDays(1).toString());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'settlement.config.pool_overflow.approved'"
                + " AND business_id = ?", Integer.class, application.get("id"))).isEqualTo(1);

        JsonNode within = data(save(drafter, "channel-fee", meituan(1450L), e.plusDays(2)));

        assertThat(within.path("pool_overflow").isArray()).as("没有超池也带空表").isTrue();
        assertThat(within.path("pool_overflow").size()).isZero();
        String later = channelDraft();
        data(activate(reviewer, "channel_fee", later));
        assertThat(statusOf("channel_fee_configs", later)).isEqualTo("scheduled");
        assertThat(applications()).as("批准额以内不另记").isEqualTo(1);
    }

    /**
     * ③ 负池优先（2026-12-02 GC-Q1）：起草人存美团 13.00 元（E 后第 1 天；本通票每份超出 0.57 元）后，另一家酒吧的通票（不进第一段）预估成本按票改成
     * 33.00 元（池 1.23 元，美团 13.00 元后 −0.57 元）：复核人转正 409 PASS_POOL_NEGATIVE、不报超池；那张票预估成本改回 3.00 元后再转正，
     * 才报 409 PASS_POOL_OVERFLOW。修前第二次转正 200：状态断言即红。
     */
    @Test
    void negativePoolIsReportedBeforeOverflow() throws Exception {
        LocalDate e = scheme(3000L);
        String other = fx.singlePass(fx.bar("c512n"));
        data(save(drafter, "channel-fee", meituan(1300L), e.plusDays(1)));
        String draft = channelDraft();
        jdbc.update("UPDATE pass_gift_cost_configs SET ticket_gift_amount_cent = 3300 WHERE ticket_type_id = ? AND is_draft = FALSE", other);

        MvcResult negative = isolated(() -> activate(reviewer, "channel_fee", draft));

        assertThat(negative.getResponse().getStatus()).isEqualTo(409);
        assertThat(body(negative).path("detail_code").asText()).isEqualTo("PASS_POOL_NEGATIVE");
        assertThat(body(negative).path("message").asText()).contains(ticketName(other) + "（").doesNotContain("每份超出");

        jdbc.update("UPDATE pass_gift_cost_configs SET ticket_gift_amount_cent = 300 WHERE ticket_type_id = ? AND is_draft = FALSE", other);
        assertOverflow(isolated(() -> activate(reviewer, "channel_fee", draft)), ticketName(pass) + "（", "每份超出 0.57 元");
    }

    /**
     * ④ 批准额挂「方案版本×票种×综合体」、不设期限（规矩 62；2026-12-10 18DP 控制席判定第 8 点）：最高权限本人把本通票预估成本按票调到 6.00 元
     * （E 后第 1 天；池 28.23 元，每份超出 1.77 元），提交即转正，自动批准额只记本版本通票本综合体一行。起草人再把本通票调到 5.50 元（E 后第 20 天；每份超出 1.27 元）：
     * 保存不带超池、转正 200。同项目另一张同样覆盖本酒吧的通票调到 5.00 元（每份超出 0.77 元，那张票已批 0）：保存带超池、转正 409。修前没有批准行：断言即红。
     */
    @Test
    void approvedAmountSticksToVersionTicketAndProjectWithoutTerm() throws Exception {
        LocalDate e = scheme(3000L);
        String sibling = fx.singlePass(bar);
        RequestPostProcessor master = web.master();
        data(save(master, "pass-gift-cost", gift(pass, 600L), e.plusDays(1)));

        assertThat(jdbc.queryForList("""
                SELECT l.scheme_version_id || '|' || l.ticket_type_id || '|' || l.project_id || '|' || l.excess_cent
                  FROM pass_pool_overflow_lines l JOIN pass_pool_overflow_applications a ON a.id = l.application_id
                 WHERE l.project_id = ? AND a.status = 'approved' AND a.change_type = 'pass_gift_cost'""", String.class, fx.project))
                .containsExactly(version + "|" + pass + "|" + fx.project + "|177");

        JsonNode within = data(save(drafter, "pass-gift-cost", gift(pass, 550L), e.plusDays(20)));
        assertThat(within.path("pool_overflow").size()).as("本通票在批准额以内").isZero();
        data(activate(reviewer, "pass_gift_cost", giftDraft(pass)));

        JsonNode siblingOverflow = data(save(drafter, "pass-gift-cost", gift(sibling, 500L), e.plusDays(1))).path("pool_overflow");
        assertThat(siblingOverflow.size()).isEqualTo(1);
        assertThat(siblingOverflow.path(0).path("ticket_type_id").asText()).isEqualTo(sibling);
        assertThat(siblingOverflow.path(0).path("excess_cent").asLong()).isEqualTo(77L);
        assertThat(siblingOverflow.path(0).path("approved_excess_cent").asLong()).isZero();
        assertOverflow(isolated(() -> activate(reviewer, "pass_gift_cost", giftDraft(sibling))), ticketName(sibling) + "（",
                "每份超出 0.77 元", "已批超出 0.00 元");
    }

    /**
     * ⑤ 激励按期次封顶（JDP-14「到期重审批准以后，按重审时的新试算封顶」）：本项目方案（第一段 33.23 元，现行配置下每份超出 2.00 元）凭激励在用，
     * 首期 [T+10, T+20) 试算每份超出 5.00 元，重审期 [T+20, T+30) 2.00 元（方案与两期激励按库内形状直接造）。起草人存美团 12.00 元（T+15；池 30.03 元，
     * 每份超出 3.20 元）：首期内不超，首期到期那天起超过重审的 2.00 元——保存带超池、自 T+20 起；转正 409。已到期的首期 5.00 元不再算。修前断言即红。
     */
    @Test
    void expiredIncentivePeriodNoLongerCountsTowardTheCap() throws Exception {
        LocalDate t = businessDays.businessDate(fx.project, null, Instant.now());
        version = "tdsv_c512_" + s;
        String zone = LocalZone.ID.getId();
        jdbc.update("INSERT INTO ticket_distribution_scheme_versions (id, project_id, status, drafted_by, approved_by, notified_at, effective_at)"
                + " VALUES (?, ?, 'notified', 'usr_c512_seed', 'usr_c512_head', now(), CAST(? AS date)::timestamp AT TIME ZONE ?)",
                version, fx.project, Date.valueOf(t.plusDays(10)), zone);
        jdbc.update("INSERT INTO ticket_distribution_first_segment_rows (version_id, merchant_id, rule_type, fixed_amount_cent) VALUES (?, ?, 'fixed', 3323)",
                version, bar);
        incentive("initial", 500L, t.plusDays(10), t.plusDays(20));
        incentive("renewal", 200L, t.plusDays(20), t.plusDays(30));

        JsonNode overflow = data(save(drafter, "channel-fee", meituan(1200L), t.plusDays(15))).path("pool_overflow");

        assertThat(overflow.size()).isEqualTo(1);
        assertThat(overflow.path(0).path("first_segment_cent").asLong()).isEqualTo(3323L);
        assertThat(overflow.path(0).path("pool_cent").asLong()).isEqualTo(3003L);
        assertThat(overflow.path(0).path("excess_cent").asLong()).isEqualTo(320L);
        assertThat(overflow.path(0).path("approved_excess_cent").asLong()).isEqualTo(200L);
        assertThat(overflow.path(0).path("from_date").asText()).isEqualTo(t.plusDays(20).toString());
        assertOverflow(isolated(() -> activate(reviewer, "channel_fee", channelDraft())), "每份超出 3.20 元", "已批超出 2.00 元",
                "自 " + RetroText.date(t.plusDays(20)) + "起");
    }

    /**
     * ⑥ 票价改动发起时就试超池（2026-12-10 18DP 控制席判定第 1 点）：票务运营给本通票新建会员价 70.00 元（最低实付 70.00 元：酒吧份 42.00 元，通路费 0.25 元、
     * 渠道费 6.00 元、赠送 3.00 元、服务费 4.20 元，池 28.55 元，每份超出 1.45 元）并提交审批：200 照送审，响应带 pool_overflow（自 E 起）；
     * 终审人批准 409 PASS_POOL_OVERFLOW，版本与复核单仍待审。修前提交响应没有 pool_overflow：行数断言即红。
     */
    @Test
    void repricingIsSubmittedWithPoolOverflowAndFinalApprovalIsRefused() throws Exception {
        LocalDate e = scheme(3000L);
        String operatorId = "usr_o512_" + s;
        String approverId = "usr_a512_" + s;
        RequestPostProcessor operator = web.staff(operatorId, "platform_admin", "org_1", null, "ticket.product.manage", "ticket.product.view",
                "ticket.entitlement.manage", "ticket.price_variant.manage", "ticket.price_variant.view", "ticket.dynamic_pricing.manage",
                "ticket.dynamic_pricing.publish", "governance.supervisor_review.view", "governance.supervisor_review.approve");
        RequestPostProcessor approver = web.staff(approverId, "staff", fx.project, null, "ticket.product.publish.approve",
                "governance.supervisor_review.view", "governance.supervisor_review.approve");
        jdbc.update("UPDATE roles SET data_scope = 'platform' WHERE id = ?", "role_" + operatorId);
        jdbc.update("UPDATE roles SET data_scope = 'platform', view_all_projects = TRUE WHERE id = ?", "role_" + approverId);
        jdbc.update("INSERT INTO staff_level_assignments (user_id, staff_level_id, organization_id) VALUES (?, 'lvl_m3_upper', ?)",
                approverId, fx.project);
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", operatorId, approverId);
        giftDrink();
        memberPrice(operator, 7000L);

        JsonNode published = data(publish(operator, approverId));
        JsonNode overflow = published.path("pool_overflow");

        assertThat(overflow.size()).isEqualTo(1);
        assertThat(overflow.path(0).path("ticket_type_id").asText()).isEqualTo(pass);
        assertThat(overflow.path(0).path("lowest_price_cent").asLong()).isEqualTo(7000L);
        assertThat(overflow.path(0).path("pool_cent").asLong()).isEqualTo(2855L);
        assertThat(overflow.path(0).path("excess_cent").asLong()).isEqualTo(145L);
        assertThat(overflow.path(0).path("from_date").asText()).isEqualTo(e.toString());
        String review = jdbc.queryForObject("SELECT review_id FROM ticket_type_rule_versions WHERE ticket_type_id = ? AND status = 'pending_review'",
                String.class, pass);
        // 512-R4：pending_rule_version_id 指认送审的这一版，页面凭它当场提交超池审批申请。修前响应没有该键：此断言即红。
        assertThat(published.path("pending_rule_version_id").asText()).as("pending_rule_version_id").isEqualTo(jdbc.queryForObject(
                "SELECT id FROM ticket_type_rule_versions WHERE ticket_type_id = ? AND status = 'pending_review'", String.class, pass));

        assertOverflow(isolated(() -> mockMvc.perform(post("/api/v1/platform/supervisor-review/" + review + "/approve").with(approver)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\": \"approved\", \"comment\": \"已核对\", \"idempotency_key\": \"c512-rv-" + s + "\"}"))),
                ticketName(pass) + "（", "池 28.55 元", "每份超出 1.45 元", "自 " + RetroText.date(e) + "起");
        assertThat(jdbc.queryForObject("SELECT status FROM ticket_type_rule_versions WHERE review_id = ?", String.class, review))
                .isEqualTo("pending_review");
        assertThat(jdbc.queryForObject("SELECT review_status FROM supervisor_review_decisions WHERE review_id = ?", String.class, review))
                .isEqualTo("pending_review");
    }

    /**
     * ⑦ 最高权限本人提交票价改动直接生效（只走提交的最高权限分支）：会员价 70.00 元，200、版本生效、响应 pool_overflow 为空；自动记一份已批准申请
     * （ticket_rule_version、改动编号为版本号，逐票行每份超出 1.45 元、自 E 起）。修前没有申请行：计数断言即红。
     */
    @Test
    void masterRepricingTakesEffectAndRecordsOneApproval() throws Exception {
        LocalDate e = scheme(3000L);
        RequestPostProcessor master = web.master();
        giftDrink();
        memberPrice(master, 7000L);

        JsonNode published = data(publish(master, null));

        assertThat(published.path("status").asText()).isEqualTo("published");
        assertThat(published.path("pool_overflow").isArray()).isTrue();
        assertThat(published.path("pool_overflow").size()).isZero();
        String ruleVersion = jdbc.queryForObject("SELECT id FROM ticket_type_rule_versions WHERE ticket_type_id = ? AND status = 'effective'",
                String.class, pass);
        assertThat(applications()).isEqualTo(1);
        Map<String, Object> application = jdbc.queryForMap("SELECT * FROM pass_pool_overflow_applications WHERE change_id = ?", ruleVersion);
        assertThat(application).containsEntry("change_type", "ticket_rule_version").containsEntry("status", "approved")
                .containsEntry("initiated_by", MASTER).containsEntry("decided_by", MASTER).containsEntry("max_excess_cent", 145L);
        Map<String, Object> line = jdbc.queryForMap("SELECT * FROM pass_pool_overflow_lines WHERE application_id = ?", application.get("id"));
        assertThat(line).containsEntry("scheme_version_id", version).containsEntry("ticket_type_id", pass).containsEntry("excess_cent", 145L);
        assertThat(line.get("from_date").toString()).isEqualTo(e.toString());
    }

    /**
     * ⑧ 第十八批 DP 段第 512 条 512-R2（2026-12-10 18DP 控制席判定第 2、5 点；规矩 19）：票价改动的超池审批申请由该规则版本的提交人或复核单当前节点的审批人提交，
     * 别人 403 SUPERVISOR_NOT_CURRENT_APPROVER；发起人记版本提交人；改动内容写票名与新增的会员价。只持票务权限、不持结算配置查看权限的人列表只见本人提交或发起的。
     * 另一位平台审批人批准后，终审人重批复核单 200、版本生效。修前没有这条路由：403 断言即红。
     * R1 修复（意见 1；控制席判定第 5 点；规矩 19）：版本生效后现表已等于这一版，列表里的改动内容仍写当初的「新增会员价 70.00 元」（落申请时写入）。
     * 修前每次读列表现算成「价格与权益组成不变」：末尾断言即红。
     */
    @Test
    void ruleVersionApplicationIsOpenToItsSubmitterAndCurrentApprover() throws Exception {
        scheme(3000L);
        String operatorId = "usr_o512_" + s;
        String approverId = "usr_a512_" + s;
        RequestPostProcessor operator = web.staff(operatorId, "platform_admin", "org_1", null, "ticket.product.manage", "ticket.product.view",
                "ticket.entitlement.manage", "ticket.price_variant.manage", "ticket.price_variant.view", "ticket.dynamic_pricing.manage",
                "ticket.dynamic_pricing.publish", "governance.supervisor_review.view", "governance.supervisor_review.approve");
        RequestPostProcessor approver = web.staff(approverId, "staff", fx.project, null, "ticket.product.publish.approve",
                "governance.supervisor_review.view", "governance.supervisor_review.approve");
        jdbc.update("UPDATE roles SET data_scope = 'platform' WHERE id = ?", "role_" + operatorId);
        jdbc.update("UPDATE roles SET data_scope = 'platform', view_all_projects = TRUE WHERE id = ?", "role_" + approverId);
        jdbc.update("INSERT INTO staff_level_assignments (user_id, staff_level_id, organization_id) VALUES (?, 'lvl_m3_upper', ?)",
                approverId, fx.project);
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", operatorId, approverId);
        // 平台管理员账号经日常权限桥自带结算配置查看，「只见本人的」要用普通员工账号验。
        RequestPostProcessor stranger = web.staff("usr_x512_" + s, "staff", fx.project, null, "ticket.product.view");
        RequestPostProcessor head = web.staff("usr_h512_" + s, "platform_admin", "org", null, "settlement.config.view",
                "settlement.bill.special_approve");
        giftDrink();
        data(publish(web.master(), null));
        memberPrice(operator, 7000L);
        data(publish(operator, approverId));
        String ruleVersion = jdbc.queryForObject("SELECT id FROM ticket_type_rule_versions WHERE ticket_type_id = ? AND status = 'pending_review'",
                String.class, pass);
        String review = jdbc.queryForObject("SELECT review_id FROM ticket_type_rule_versions WHERE id = ?", String.class, ruleVersion);

        MvcResult refused = isolated(() -> applyFor(stranger, "ticket_rule_version", ruleVersion, "k1"));
        assertThat(refused.getResponse().getStatus()).as(refused.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(403);
        assertThat(body(refused).path("detail_code").asText()).isEqualTo("SUPERVISOR_NOT_CURRENT_APPROVER");
        JsonNode byApprover = data(applyFor(approver, "ticket_rule_version", ruleVersion, "k2"));
        JsonNode bySubmitter = data(applyFor(operator, "ticket_rule_version", ruleVersion, "k3"));

        assertThat(byApprover.path("status").asText()).isEqualTo("pending");
        assertThat(byApprover.path("initiated_by").asText()).isEqualTo(operatorId);
        assertThat(byApprover.path("submitted_by").asText()).isEqualTo(approverId);
        assertThat(byApprover.path("max_excess_cent").asLong()).isEqualTo(145L);
        assertThat(byApprover.path("change_summary").asText()).startsWith(ticketName(pass) + "：").contains("新增会员价", "70.00 元");
        assertThat(bySubmitter.path("submitted_by").asText()).isEqualTo(operatorId);
        assertThat(ids(data(listFor(operator)))).containsExactlyInAnyOrder(byApprover.path("id").asText(), bySubmitter.path("id").asText());
        assertThat(ids(data(listFor(approver)))).containsExactly(byApprover.path("id").asText());
        assertThat(ids(data(listFor(stranger)))).isEmpty();

        data(decideFor(head, byApprover.path("id").asText(), "approve"));
        data(mockMvc.perform(post("/api/v1/platform/supervisor-review/" + review + "/approve").with(approver).contentType(MediaType.APPLICATION_JSON)
                .content("{\"decision\": \"approved\", \"comment\": \"已核对\", \"idempotency_key\": \"c512-rv2-" + s + "\"}")));
        assertThat(jdbc.queryForObject("SELECT status FROM ticket_type_rule_versions WHERE id = ?", String.class, ruleVersion)).isEqualTo("effective");
        JsonNode afterEffective = data(listFor(operator));
        assertThat(afterEffective.size()).isEqualTo(2);
        afterEffective.forEach(row -> assertThat(row.path("change_summary").asText()).as("生效后仍写当初的改动")
                .startsWith(ticketName(pass) + "：").contains("新增会员价", "70.00 元"));
    }

    /**
     * ⑧b R1 修复（意见 2；2026-12-10 18DP 控制席判定第 2、4 点；规矩 19）：票务运营提交改价并当场提交超池审批申请（待审）；不持结算配置查看权限的终审人
     * 按 change_type＋change_id 查列表看得到这份待审与提交人姓名（被拦处据此写「已提交超池审批申请，待平台审批」、不再出提交框），不带过滤时仍只见本人的；
     * 与这笔改动无关的人按同一过滤只得空。修前终审人按过滤只得空：首条断言即红。
     */
    @Test
    void finalApproverSeesTheSubmittersPendingApplicationForTheChange() throws Exception {
        scheme(3000L);
        String operatorId = "usr_o512_" + s;
        String approverId = "usr_a512_" + s;
        RequestPostProcessor operator = web.staff(operatorId, "platform_admin", "org_1", null, "ticket.product.manage", "ticket.product.view",
                "ticket.entitlement.manage", "ticket.price_variant.manage", "ticket.price_variant.view", "ticket.dynamic_pricing.manage",
                "ticket.dynamic_pricing.publish", "governance.supervisor_review.view", "governance.supervisor_review.approve");
        RequestPostProcessor approver = web.staff(approverId, "staff", fx.project, null, "ticket.product.publish.approve",
                "governance.supervisor_review.view", "governance.supervisor_review.approve");
        jdbc.update("UPDATE roles SET data_scope = 'platform' WHERE id = ?", "role_" + operatorId);
        jdbc.update("UPDATE roles SET data_scope = 'platform', view_all_projects = TRUE WHERE id = ?", "role_" + approverId);
        jdbc.update("INSERT INTO staff_level_assignments (user_id, staff_level_id, organization_id) VALUES (?, 'lvl_m3_upper', ?)",
                approverId, fx.project);
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", operatorId, approverId);
        RequestPostProcessor stranger = web.staff("usr_x512_" + s, "staff", fx.project, null, "ticket.product.view");
        giftDrink();
        data(publish(web.master(), null));
        memberPrice(operator, 7000L);
        data(publish(operator, approverId));
        String ruleVersion = jdbc.queryForObject("SELECT id FROM ticket_type_rule_versions WHERE ticket_type_id = ? AND status = 'pending_review'",
                String.class, pass);
        String id = data(applyFor(operator, "ticket_rule_version", ruleVersion, "k1")).path("id").asText();

        JsonNode seen = data(listFor(approver, "ticket_rule_version", ruleVersion));

        assertThat(ids(seen)).as("终审人按改动过滤看得到提交人的待审申请").containsExactly(id);
        assertThat(seen.path(0).path("status").asText()).isEqualTo("pending");
        assertThat(seen.path(0).path("submitted_by").asText()).isEqualTo(operatorId);
        assertThat(seen.path(0).path("submitted_by_name").asText()).isEqualTo("未登记姓名");
        assertThat(ids(data(listFor(approver)))).as("不带过滤仍只见本人提交或发起的").isEmpty();
        assertThat(ids(data(listFor(stranger, "ticket_rule_version", ruleVersion)))).as("无关的人按同一过滤只得空").isEmpty();
    }

    /**
     * ⑨ 第十八批 DP 段第 512 条 512-R2（控制席判定第 2 点「恢复在售：原取消存档入口的权限与域闸」）：已存档的另一张通票（预估成本 6.00 元，每份超出 1.77 元）
     * 恢复在售 409 PASS_POOL_OVERFLOW；不在该票域内的人提交申请得到的拒绝码与他直接点恢复在售相同；域内的人提交、另一位平台审批人批准后重做恢复在售 200。
     * 修前没有这条路由：200 断言即红。
     */
    @Test
    void unarchiveApplicationFollowsTheUnarchiveGate() throws Exception {
        scheme(3000L);
        String sibling = fx.singlePass(bar);
        jdbc.update("UPDATE pass_gift_cost_configs SET ticket_gift_amount_cent = 600 WHERE ticket_type_id = ? AND is_draft = FALSE", sibling);
        jdbc.update("UPDATE ticket_types SET archived_at = now(), archived_by = 'seed_c512' WHERE id = ?", sibling);
        String operatorId = "usr_u512_" + s;
        RequestPostProcessor operator = web.staff(operatorId, "platform_admin", "org", null, "ticket.product.manage", "ticket.product.view");
        RequestPostProcessor outsider = web.staff("usr_y512_" + s, "staff", fx.project, bar, "ticket.product.manage", "ticket.product.view");
        RequestPostProcessor head = web.staff("usr_h512_" + s, "platform_admin", "org", null, "settlement.config.view",
                "settlement.bill.special_approve");
        assertOverflow(isolated(() -> unarchive(operator, sibling)), ticketName(sibling) + "（", "每份超出 1.77 元");

        MvcResult applied = isolated(() -> applyFor(outsider, "ticket_type_unarchive", sibling, "k1"));
        MvcResult direct = isolated(() -> unarchive(outsider, sibling));
        assertThat(applied.getResponse().getStatus()).as(applied.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(403);
        assertThat(direct.getResponse().getStatus()).isEqualTo(403);
        assertThat(body(applied).path("detail_code").asText()).isEqualTo(body(direct).path("detail_code").asText());

        JsonNode app = data(applyFor(operator, "ticket_type_unarchive", sibling, "k2"));

        assertThat(app.path("initiated_by").asText()).isEqualTo(operatorId);
        assertThat(app.path("max_excess_cent").asLong()).isEqualTo(177L);
        assertThat(app.path("change_summary").asText()).isEqualTo("恢复在售：" + ticketName(sibling));
        data(decideFor(head, app.path("id").asText(), "approve"));
        data(unarchive(operator, sibling));
        assertThat(jdbc.queryForObject("SELECT archived_at FROM ticket_types WHERE id = ?", java.sql.Timestamp.class, sibling)).isNull();
    }

    /**
     * ⑩ 第十八批 DP 段第 512 条 512-R3（ENUM:52「超池的判定与审批一律在事前完成」；BSM:752「期限届满须重新提交审批，不得自动续期」；2026-12-10 18DP
     * 控制席判定第 3、6 点）：复核人先把美团每张固定额 13.00 元排在今天后第 40 天；起草人起草第一段 30.00 元——今天池 31.23 元不超，第 40 天起池 29.43 元、
     * 每份超出 0.57 元。复核人与最高权限转正都 409 PASS_POOL_OVERFLOW，文案自第 40 天起，结尾「可调低第一段另起草案……」；最高权限不自动记批准。
     * 修前转正 200：状态断言即红。第 600 条：最高权限本人提交同样的方案（今天就超池的亦然）照存为草案、不当场转正，留着改低或提短期经营激励。
     */
    @Test
    void schemeOverflowingOnAScheduledDayIsRefusedEvenForMaster() throws Exception {
        LocalDate later = businessDays.businessDate(fx.project, null, Instant.now()).plusDays(40);
        data(save(drafter, "channel-fee", meituan(1300L), later));
        data(activate(reviewer, "channel_fee", channelDraft()));
        String draft = draftScheme(3000L);
        RequestPostProcessor master = web.master();

        MvcResult byReviewer = isolated(() -> activateScheme(reviewer, draft));
        MvcResult byMaster = isolated(() -> activateScheme(master, draft));

        for (MvcResult refused : List.of(byReviewer, byMaster)) {
            assertThat(refused.getResponse().getStatus()).as(refused.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(409);
            assertThat(body(refused).path("detail_code").asText()).isEqualTo("PASS_POOL_OVERFLOW");
            assertThat(body(refused).path("message").asText()).startsWith(OVERFLOW).endsWith(SCHEME_ENDING).contains(ticketName(pass) + "（",
                    "第一段 30.00 元", "池 29.43 元", "每份超出 0.57 元", "已批超出 0.00 元", "自 " + RetroText.date(later) + "起");
        }
        for (long firstSegmentCent : new long[]{3000L, 3300L}) {
            assertThat(statusOf("ticket_distribution_scheme_versions", draftScheme(master, firstSegmentCent))).isEqualTo("draft");
        }
        assertThat(applications()).isZero();
    }

    /**
     * ⑪ 512-R3（JDP-19）：起草第一段 33.00 元（今天池 31.23 元，每份超出 1.77 元），起草人提交首次激励、另一位平台审批人批准。之后美团每张固定额 13.00 元
     * 生效（池 29.43 元，每份超出 3.57 元）：凭这笔激励转正 409 POOL_TRIAL_FAILED，逐票写「每份超出 3.57 元，超过已批激励 1.77 元」；再提交一份
     * （试算每份超出 3.57 元）并获批后转正 200、已通告，有效期定在后批的这一笔上。修前凭旧激励转正 200：状态断言即红。
     */
    @Test
    void activationIsRefusedWhenTodaysExcessHasGrownBeyondTheApprovedIncentive() throws Exception {
        RequestPostProcessor head = web.staff("usr_h512_" + s, "platform_admin", "org", null, "settlement.config.view",
                "settlement.bill.special_approve");
        String draft = draftScheme(3300L);
        String first = data(submitIncentive(draft, "k1")).path("id").asText();
        data(approveIncentive(head, first));
        // 同一测试事务里 now() 不变：先批的这笔挪早一小时，「最近一笔」才取得到后批的那笔。
        jdbc.update("UPDATE pass_incentive_applications SET decided_at = decided_at - interval '1 hour' WHERE id = ?", first);
        // 美团上调已生效（同 ③ 直接改现行行）。
        jdbc.update("UPDATE channel_fee_configs SET fixed_amount_cent = 1300 WHERE project_id = ? AND channel = 'meituan' AND is_draft = FALSE",
                fx.project);

        MvcResult grown = isolated(() -> activateScheme(reviewer, draft));

        assertThat(grown.getResponse().getStatus()).as(grown.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(409);
        assertThat(body(grown).path("detail_code").asText()).isEqualTo("POOL_TRIAL_FAILED");
        assertThat(body(grown).path("message").asText()).contains("票种「" + ticketName(pass) + "」：每份超出 3.57 元，超过已批激励 1.77 元");

        JsonNode second = data(submitIncentive(draft, "k2"));
        assertThat(second.path("max_excess_cent").asLong()).isEqualTo(357L);
        data(approveIncentive(head, second.path("id").asText()));
        JsonNode activated = data(activateScheme(reviewer, draft));

        assertThat(activated.path("status").asText()).isEqualTo("notified");
        assertThat(jdbc.queryForObject("SELECT valid_until IS NOT NULL FROM pass_incentive_applications WHERE id = ?", Boolean.class,
                second.path("id").asText())).isTrue();
        assertThat(jdbc.queryForObject("SELECT valid_until IS NULL FROM pass_incentive_applications WHERE id = ?", Boolean.class, first)).isTrue();
    }

    /**
     * ⑫ 512-R3：同 ⑩ 的排期（第 40 天起池 29.43 元），第一段 29.00 元每天都不超：复核人转正 200、已通告，不记超池审批申请。
     */
    @Test
    void schemeWithinThePoolOnEveryScheduledDayIsActivated() throws Exception {
        LocalDate later = businessDays.businessDate(fx.project, null, Instant.now()).plusDays(40);
        data(save(drafter, "channel-fee", meituan(1300L), later));
        data(activate(reviewer, "channel_fee", channelDraft()));
        String draft = draftScheme(2900L);

        JsonNode activated = data(activateScheme(reviewer, draft));

        assertThat(activated.path("status").asText()).isEqualTo("notified");
        assertThat(applications()).isZero();
    }

    // ───────── helpers ─────────

    private void assertOverflow(MvcResult result, String... parts) throws Exception {
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(409);
        JsonNode body = body(result);
        assertThat(body.path("detail_code").asText()).isEqualTo("PASS_POOL_OVERFLOW");
        assertThat(body.path("message").asText()).startsWith(OVERFLOW).endsWith(ENDING).contains(parts);
    }

    /** 本项目方案：起草人起草（第一段本酒吧固定金额）、复核人转正，返回生效营业日 E。 */
    private LocalDate scheme(long firstSegmentCent) throws Exception {
        version = draftScheme(firstSegmentCent);
        data(activateScheme(reviewer, version));
        return jdbc.queryForObject("SELECT (effective_at AT TIME ZONE ?)::date FROM ticket_distribution_scheme_versions WHERE id = ?",
                LocalDate.class, LocalZone.ID.getId(), version);
    }

    /** 起草人起草本项目方案草案（第一段本酒吧固定金额），返回版本号。 */
    private String draftScheme(long firstSegmentCent) throws Exception {
        return draftScheme(drafter, firstSegmentCent);
    }

    private String draftScheme(RequestPostProcessor who, long firstSegmentCent) throws Exception {
        return data(mockMvc.perform(post(BASE + "/distribution-scheme").with(who).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key":"c512_%s_%d","project_id":"%s",
                 "tiers":[{"participant_count":1,"rank_no":1,"share_bps":10000,"min_bps":9000,"max_bps":10000}],
                 "first_segment":[{"merchant_id":"%s","fixed_amount_cent":%d}]}
                """.formatted(s, ++seq, fx.project, bar, firstSegmentCent)))).asText();
    }

    private ResultActions activateScheme(RequestPostProcessor who, String schemeVersion) throws Exception {
        return mockMvc.perform(post(BASE + "/distribution-scheme/" + schemeVersion + "/activate").with(who));
    }

    /** 起草人为方案草案提交首次短期经营激励（10 天，到期日仍在夹具动态价窗口内）。 */
    private ResultActions submitIncentive(String schemeVersion, String key) throws Exception {
        return mockMvc.perform(post(BASE + "/distribution-scheme/" + schemeVersion + "/incentive-applications").with(drafter)
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"idempotency_key": "c512-pia-%s-%s", "reason": "开业季拉新，第一段酒吧保底", "term_value": 10, "term_unit": "day"}
                        """.formatted(key, s)));
    }

    private ResultActions approveIncentive(RequestPostProcessor who, String application) throws Exception {
        return mockMvc.perform(post(BASE + "/incentive-applications/" + application + "/approve").with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\": \"c512-pia-ok-%d-%s\", \"note\": \"已核对\"}".formatted(++seq, s)));
    }

    /** 已批准的短期经营激励一期（本通票试算每份超出 excessCent），有效期 [from, until) 营业日起点。 */
    private void incentive(String kind, long excessCent, LocalDate from, LocalDate until) {
        String zone = LocalZone.ID.getId();
        jdbc.update("""
                INSERT INTO pass_incentive_applications (id, scheme_version_id, project_id, kind, status, reason, term_value, term_unit,
                    trial_result, max_excess_cent, submitted_by, decided_by, decided_at, valid_from, valid_until)
                VALUES (?, ?, ?, ?, 'approved', '开业季拉新，第一段酒吧保底', 10, 'day', CAST(? AS jsonb), ?, 'usr_c512_seed', 'usr_c512_head', now(),
                        CAST(? AS date)::timestamp AT TIME ZONE ?, CAST(? AS date)::timestamp AT TIME ZONE ?)""",
                "pia_c512_" + kind + "_" + s, version, fx.project, kind,
                "[{\"ticket_type_id\": \"" + pass + "\", \"excess_cent\": " + excessCent + "}]", excessCent,
                Date.valueOf(from), zone, Date.valueOf(until), zone);
    }

    private ResultActions save(RequestPostProcessor who, String endpoint, String fields, LocalDate from) throws Exception {
        return mockMvc.perform(post(BASE + "/" + endpoint).with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\": \"c512-%d-%s\", %s, \"effective_from\": \"%s\"}".formatted(++seq, s, fields, from)));
    }

    private String meituan(long fixedCent) {
        return "\"project_id\": \"%s\", \"fee_layer\": \"sales\", \"channel\": \"meituan\", \"fee_bps\": 0, \"fixed_amount_cent\": %d, \"min_fee_value\": 1, \"max_fee_value\": 10000"
                .formatted(fx.project, fixedCent);
    }

    private String gift(String ticketType, long amountCent) {
        return ("\"project_id\": \"%s\", \"ticket_type_id\": \"%s\", \"prededuct_mode\": \"by_ticket_amount\", \"ticket_gift_amount_cent\": %d,"
                + " \"ticket_gift_amount_min_cent\": 0, \"ticket_gift_amount_max_cent\": 5000").formatted(fx.project, ticketType, amountCent);
    }

    private ResultActions activate(RequestPostProcessor who, String configType, String id) throws Exception {
        return mockMvc.perform(post(BASE + "/" + configType + "/" + id + "/activate").with(who));
    }

    private void memberPrice(RequestPostProcessor who, long priceCent) throws Exception {
        data(mockMvc.perform(post("/api/v1/ticketing/price-rules").with(who).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key": "c512-pr-%d-%s", "ticket_type_id": "%s", "variant_type": "member", "price_mode": "fixed_price",
                 "weekday_price_cent": %d}""".formatted(++seq, s, pass, priceCent))));
    }

    /**
     * 上架须满足酒吧赠酒最低杯数：给本通票加一杯平台出资赠饮（票面价 0、提供方本酒吧、目录生效价 300，同 PassPoolFloorGuardJdbcTests.giftDrink）；
     * 预估成本按票计，赠饮不改池，也不进第一段。
     */
    private void giftDrink() {
        String code = "sku_c512_" + s;
        String product = "bp_c512_" + s;
        String template = "et_c512_" + s;
        jdbc.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft,"
                + " updated_by, created_at, updated_at) VALUES (?, ?, ?, 'beverage', '赠酒一杯', 300, 'active', FALSE, 'seed_c512', now(), now())",
                code, code, bar);
        jdbc.update("INSERT INTO bar_products (id, bar_id, product_name, product_type, price_cent, currency, inventory_item_id,"
                + " stock_location_id, stock_deduction_required, status, internal_settlement_price_cent, catalog_item_code, created_at, updated_at)"
                + " VALUES (?, ?, '赠酒一杯', 'beverage', 3800, 'CNY', NULL, 'default', FALSE, 'active', 300, ?, now(), now())", product, bar, code);
        jdbc.update("""
                INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, merchant_id,
                    bar_item_ref, created_at, updated_at) VALUES (?, '平台赠酒', 'gift_drink', 1, 0, 'active', ?, ?, now(), now())""",
                template, bar, product);
        jdbc.update("""
                INSERT INTO ticket_type_entitlements (id, ticket_type_id, entitlement_template_id, quantity, total_times, num_people,
                    value_amount_cent, component_price_cent, cost_bearer, created_at, updated_at)
                VALUES (?, ?, ?, 1, 1, 1, 0, 0, 'platform_funded', now(), now())""", "b_" + template, pass, template);
    }

    private ResultActions publish(RequestPostProcessor who, String finalApprover) throws Exception {
        return mockMvc.perform(post("/api/v1/ticketing/ticket-types/" + pass + "/publish").with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\": \"c512-pub-%d-%s\", \"action\": \"publish\", \"reason\": \"通票会员价调整\", \"final_approver_id\": %s}"
                        .formatted(++seq, s, finalApprover == null ? "null" : "\"" + finalApprover + "\"")));
    }

    private ResultActions applyFor(RequestPostProcessor who, String type, String id, String key) throws Exception {
        return mockMvc.perform(post(BASE + "/pool-overflow-applications").with(who).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key": "c512-ap-%s-%s", "change_type": "%s", "change_id": "%s", "reason": "会员拉新，超出由娱乐平台公司贴"}"""
                .formatted(key, s, type, id)));
    }

    private ResultActions decideFor(RequestPostProcessor who, String id, String action) throws Exception {
        return mockMvc.perform(post(BASE + "/pool-overflow-applications/" + id + "/" + action).with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\": \"c512-%s-%d-%s\", \"note\": \"已核对\"}".formatted(action, ++seq, s)));
    }

    private ResultActions listFor(RequestPostProcessor who) throws Exception {
        return mockMvc.perform(get(BASE + "/pool-overflow-applications").with(who));
    }

    private ResultActions listFor(RequestPostProcessor who, String type, String id) throws Exception {
        return mockMvc.perform(get(BASE + "/pool-overflow-applications").param("change_type", type).param("change_id", id).with(who));
    }

    private ResultActions unarchive(RequestPostProcessor who, String ticketType) throws Exception {
        return mockMvc.perform(post("/api/v1/ticketing/ticket-types/" + ticketType + "/unarchive").with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\": \"c512-ua-%d-%s\", \"reason\": \"恢复在售\"}".formatted(++seq, s)));
    }

    private static List<String> ids(JsonNode rows) {
        List<String> ids = new ArrayList<>();
        rows.forEach(row -> ids.add(row.path("id").asText()));
        return ids;
    }

    private String channelDraft() {
        return jdbc.queryForObject("SELECT id FROM channel_fee_configs WHERE project_id = ? AND channel = 'meituan' AND is_draft AND status = 'active'",
                String.class, fx.project);
    }

    private String giftDraft(String ticketType) {
        return jdbc.queryForObject("SELECT id FROM pass_gift_cost_configs WHERE project_id = ? AND ticket_type_id = ? AND is_draft AND status = 'active'",
                String.class, fx.project, ticketType);
    }

    private String ticketName(String ticketType) {
        return jdbc.queryForObject("SELECT ticket_name FROM ticket_types WHERE id = ?", String.class, ticketType);
    }

    private String statusOf(String table, String id) {
        return jdbc.queryForObject("SELECT status FROM " + table + " WHERE id = ?", String.class, id);
    }

    /** 本项目通票涉及的超池审批申请份数。 */
    private int applications() {
        return jdbc.queryForObject("SELECT count(DISTINCT application_id) FROM pass_pool_overflow_lines WHERE project_id = ?", Integer.class,
                fx.project);
    }

    /** 预期失败的请求放在保存点里发：失败会让测试事务标只回滚，回滚到保存点后照常往下断言（同 PassPoolFloorGuardJdbcTests.isolated）。 */
    private MvcResult isolated(Request call) {
        TransactionTemplate savepoint = new TransactionTemplate(transactions);
        savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        return savepoint.execute(tx -> {
            try {
                MvcResult result = call.perform().andReturn();
                tx.setRollbackOnly();
                return result;
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        });
    }

    interface Request {
        ResultActions perform() throws Exception;
    }

    private JsonNode body(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode data(ResultActions call) throws Exception {
        MvcResult result = call.andReturn();
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
        return body(result).path("data");
    }
}
