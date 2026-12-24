package com.complex.platform.settlement;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.LocalZone;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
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
 * 第十八批 DP 段第 512 条 512-R2（规矩 62「照追溯激励开审批……会超池时可提申请，填理由、列出哪些票每份超多少，有平台审批权限的人批了才生效，超出部分由
 * 娱乐平台公司贴；批准的超出额记下来，之后的改动不得再超过它；最高权限本人改的直接生效」；GC-Q2；规矩 48 撤回、规矩 31 登记或处理过的人不能自己批、
 * 规矩 19 相关的人看得到；2026-12-10 18DP 控制席判定第 2、5 点）：超池审批申请的提交、批准、驳回、撤回与列表，配置类场景。
 *
 * <p>prod 档真实网页登录，最高权限走 USB 签名破窗登录；真实 HTTP、蛇形键。造数同 {@link PoolTrialFixture}（单人单次通票最不利一份池 3123，美团每张固定 1000，
 * 酒吧份额＝固定额×4500/7500），随测试事务回滚；预期失败的请求放进保存点发。方案：本项目版，第一段本酒吧固定 30.00 元，起草人起草、复核人转正，
 * 生效营业日 E 由真实转正定；美团 13.00 元时池 29.43 元、每份超出 0.57 元，14.00 元时池 28.83 元、每份超出 1.17 元。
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
class PassPoolOverflowProdTests {

    private static final String BASE = "/api/v1/settlement/config";
    private static final String APPLICATIONS = BASE + "/pool-overflow-applications";
    private static final String MASTER = SessionIssuer.MASTER_USER_ID;

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private WebLoginFixture web;
    private PoolTrialFixture fx;
    private String bar;
    private String pass;
    private String version;
    private String drafterId;
    private String reviewerId;
    private String headId;
    private String head2Id;
    private RequestPostProcessor drafter;
    private RequestPostProcessor reviewer;
    private RequestPostProcessor head;
    private RequestPostProcessor head2;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        web = new WebLoginFixture(mockMvc, jdbc);
        fx = new PoolTrialFixture(jdbc, s);
        bar = fx.bar("p512");
        pass = fx.singlePass(bar);
        drafterId = "usr_d512p_" + s;
        reviewerId = "usr_r512p_" + s;
        headId = "usr_h512p_" + s;
        head2Id = "usr_g512p_" + s;
        drafter = web.staff(drafterId, "platform_admin", "org", null, "settlement.config.view", "settlement.config.manage",
                "settlement.bill.special_approve");
        reviewer = web.staff(reviewerId, "platform_admin", "org", null, "settlement.config.view", "settlement.config.manage");
        head = web.staff(headId, "platform_admin", "org", null, "settlement.config.view", "settlement.bill.special_approve");
        head2 = web.staff(head2Id, "platform_admin", "org", null, "settlement.config.view", "settlement.config.manage",
                "settlement.bill.special_approve");
    }

    /**
     * ① 方案生效后起草人把美团调到 13.00 元（E 后第 1 天生效）：保存 200 照存、响应带超池明细；起草人当场提交超池审批申请 200（控制席判定第 2 点：起草人也能提），
     * 待审、发起人与提交人都是起草人，逐票行与改动内容由后端写好（控制席判定第 5 点）；同键重放同一份。起草人（持审批权限）批准 403 SELF_ACTIVATION_FORBIDDEN，
     * 没有审批权限的复核人 403；另一位平台审批人批准 200，列表写出三人姓名；复核人转正 200。修前没有这条路由：200 断言即红。
     * R1 修复（意见 5；规矩 48 送审没批的能撤回）：批准后提交人本人撤回 409 INCENTIVE_APPLICATION_NOT_PENDING，申请仍是已批准、转正照放行。
     */
    @Test
    void drafterAppliesAtOnceAndAnotherApproverClearsTheActivation() throws Exception {
        LocalDate e = scheme(3000L);
        assertThat(data(save(drafter, meituan(1300L), e.plusDays(1))).path("pool_overflow").size()).isEqualTo(1);
        String draft = channelDraft();

        JsonNode app = data(apply(drafter, "channel_fee", draft, "k1"));

        assertThat(app.path("id").asText()).startsWith("ppo_");
        assertThat(app.path("status").asText()).isEqualTo("pending");
        assertThat(app.path("change_type").asText()).isEqualTo("channel_fee");
        assertThat(app.path("change_type_label").asText()).isEqualTo("渠道费");
        assertThat(app.path("change_id").asText()).isEqualTo(draft);
        assertThat(app.path("change_summary").asText())
                .isEqualTo("第三方平台佣金：试算项目 · 美团 每张 10.00 元→每张 13.00 元，" + RetroText.date(e.plusDays(1)) + "生效");
        assertThat(app.path("initiated_by").asText()).isEqualTo(drafterId);
        assertThat(app.path("submitted_by").asText()).isEqualTo(drafterId);
        assertThat(app.path("reason").asText()).isEqualTo("开业季美团加佣");
        assertThat(app.path("max_excess_cent").asLong()).isEqualTo(57L);
        assertThat(app.path("lines").size()).isEqualTo(1);
        JsonNode line = app.path("lines").path(0);
        assertThat(line.path("scheme_version_id").asText()).isEqualTo(version);
        assertThat(line.path("ticket_type_id").asText()).isEqualTo(pass);
        assertThat(line.path("ticket_name").asText()).isEqualTo(ticketName(pass));
        assertThat(line.path("project_id").asText()).isEqualTo(fx.project);
        assertThat(line.path("project_name").asText()).isEqualTo("试算项目");
        assertThat(line.path("first_segment_cent").asLong()).isEqualTo(3000L);
        assertThat(line.path("pool_cent").asLong()).isEqualTo(2943L);
        assertThat(line.path("excess_cent").asLong()).isEqualTo(57L);
        assertThat(line.path("from_date").asText()).isEqualTo(e.plusDays(1).toString());
        assertThat(data(apply(drafter, "channel_fee", draft, "k1")).path("id").asText()).as("同键重放同一份").isEqualTo(app.path("id").asText());
        String id = app.path("id").asText();

        assertRefused(isolated(() -> decide(drafter, id, "approve")), 403, "SELF_ACTIVATION_FORBIDDEN");
        assertThat(isolated(() -> decide(reviewer, id, "approve")).getResponse().getStatus()).isEqualTo(403);
        JsonNode approved = data(decide(head, id, "approve"));

        assertThat(approved.path("status").asText()).isEqualTo("approved");
        assertThat(approved.path("decided_by").asText()).isEqualTo(headId);
        assertRefused(isolated(() -> decide(drafter, id, "withdraw")), 409, "INCENTIVE_APPLICATION_NOT_PENDING");
        JsonNode row = only(data(list(head, "?change_type=channel_fee&change_id=" + draft)));
        assertThat(row.path("id").asText()).isEqualTo(id);
        assertThat(row.path("status").asText()).as("撤回被拒后仍是已批准").isEqualTo("approved");
        assertThat(row.path("submitted_by_name").asText()).isEqualTo("未登记姓名");
        assertThat(row.path("initiated_by_name").asText()).isEqualTo("未登记姓名");
        assertThat(row.path("decided_by_name").asText()).isEqualTo("未登记姓名");
        data(activate(reviewer, draft));
        assertThat(statusOf(draft)).isEqualTo("scheduled");
    }

    /**
     * ② 批准后再加大超出（美团 14.00 元，E 后第 2 天）：转正 409，文案写已批 0.57 元、每份超出 1.17 元；被拦的转正人提交申请（发起人仍是起草人）。提交人、
     * 发起人各自批准都 403 SELF_ACTIVATION_FORBIDDEN；别人撤回 403 POOL_OVERFLOW_SUBMITTER_ONLY；提交人本人撤回 200 已撤回，此后批准、驳回都 409
     * INCENTIVE_APPLICATION_NOT_PENDING；再申请一份、另一人批准后，重做转正 200。修前没有这条路由：200 断言即红。
     */
    @Test
    void raisingBeyondTheApprovedAmountIsRefusedAndCanBeAppliedForAgain() throws Exception {
        LocalDate e = scheme(3000L);
        data(save(drafter, meituan(1300L), e.plusDays(1)));
        String first = channelDraft();
        data(decide(head, data(apply(drafter, "channel_fee", first, "k1")).path("id").asText(), "approve"));
        data(activate(reviewer, first));
        JsonNode raised = data(save(drafter, meituan(1400L), e.plusDays(2))).path("pool_overflow");
        assertThat(raised.path(0).path("excess_cent").asLong()).isEqualTo(117L);
        assertThat(raised.path(0).path("approved_excess_cent").asLong()).isEqualTo(57L);
        String draft = channelDraft();
        MvcResult refused = isolated(() -> activate(head2, draft));
        assertRefused(refused, 409, "PASS_POOL_OVERFLOW");
        assertThat(body(refused).path("message").asText()).contains("已批超出 0.57 元", "每份超出 1.17 元");

        JsonNode app = data(apply(head2, "channel_fee", draft, "k2"));

        assertThat(app.path("initiated_by").asText()).isEqualTo(drafterId);
        assertThat(app.path("submitted_by").asText()).isEqualTo(head2Id);
        assertThat(app.path("max_excess_cent").asLong()).isEqualTo(117L);
        String id = app.path("id").asText();
        assertRefused(isolated(() -> decide(head2, id, "approve")), 403, "SELF_ACTIVATION_FORBIDDEN");
        assertRefused(isolated(() -> decide(drafter, id, "approve")), 403, "SELF_ACTIVATION_FORBIDDEN");
        assertRefused(isolated(() -> decide(reviewer, id, "withdraw")), 403, "POOL_OVERFLOW_SUBMITTER_ONLY");
        assertThat(data(decide(head2, id, "withdraw")).path("status").asText()).isEqualTo("withdrawn");
        assertRefused(isolated(() -> decide(head, id, "approve")), 409, "INCENTIVE_APPLICATION_NOT_PENDING");
        assertRefused(isolated(() -> decide(head, id, "reject")), 409, "INCENTIVE_APPLICATION_NOT_PENDING");

        String again = data(apply(head2, "channel_fee", draft, "k3")).path("id").asText();
        assertThat(again).isNotEqualTo(id);
        assertThat(data(decide(head, again, "approve")).path("status").asText()).isEqualTo("approved");
        data(activate(head2, draft));
        assertThat(statusOf(draft)).isEqualTo("scheduled");
    }

    /**
     * ③ 驳回与没有可申请的：驳回 200 已驳回；不会超池的改动（携程 11.00 元，池 30.63 元）提交 409 POOL_OVERFLOW_APPLICATION_NOT_NEEDED；分账方案不收 400；
     * 已生效的配置行不在待生效状态 400；没有结算配置管理权限的 403；最高权限提交的直接批准。修前没有这条路由：状态断言即红。
     * R1 修复（意见 5）：驳回后提交人本人撤回 409 INCENTIVE_APPLICATION_NOT_PENDING。
     */
    @Test
    void rejectionNothingToApplyForAndMasterSubmission() throws Exception {
        LocalDate e = scheme(3000L);
        data(save(drafter, meituan(1300L), e.plusDays(1)));
        String draft = channelDraft();
        String id = data(apply(drafter, "channel_fee", draft, "k1")).path("id").asText();
        JsonNode rejected = data(decide(head, id, "reject"));
        assertThat(rejected.path("status").asText()).isEqualTo("rejected");
        assertThat(rejected.path("decision_note").asText()).isEqualTo("已核对");
        assertRefused(isolated(() -> decide(drafter, id, "withdraw")), 409, "INCENTIVE_APPLICATION_NOT_PENDING");

        data(save(drafter, "\"project_id\": \"%s\", \"fee_layer\": \"sales\", \"channel\": \"ctrip\", \"fee_bps\": 0, \"fixed_amount_cent\": 1100, \"min_fee_value\": 1, \"max_fee_value\": 10000"
                .formatted(fx.project), e.plusDays(1)));
        String ctrip = jdbc.queryForObject("SELECT id FROM channel_fee_configs WHERE project_id = ? AND channel = 'ctrip' AND is_draft AND status = 'active'",
                String.class, fx.project);
        assertRefused(isolated(() -> apply(drafter, "channel_fee", ctrip, "k2")), 409, "POOL_OVERFLOW_APPLICATION_NOT_NEEDED");
        assertRefused(isolated(() -> apply(drafter, "distribution_scheme", version, "k3")), 400, "VALIDATION_FAILED");
        String active = jdbc.queryForObject("SELECT id FROM channel_fee_configs WHERE project_id = ? AND channel = 'meituan' AND NOT is_draft"
                + " AND status = 'active'", String.class, fx.project);
        assertRefused(isolated(() -> apply(drafter, "channel_fee", active, "k4")), 400, "VALIDATION_FAILED");
        assertThat(isolated(() -> apply(head, "channel_fee", draft, "k5")).getResponse().getStatus()).isEqualTo(403);
        assertThat(applications()).isEqualTo(1);

        JsonNode master = data(apply(web.master(), "channel_fee", draft, "k6"));

        assertThat(master.path("status").asText()).isEqualTo("approved");
        assertThat(master.path("submitted_by").asText()).isEqualTo(MASTER);
        assertThat(master.path("submitted_by_name").asText()).isEqualTo("最高权限");
        assertThat(master.path("decided_by").asText()).isEqualTo(MASTER);
        assertThat(master.path("initiated_by").asText()).isEqualTo(drafterId);
        data(activate(reviewer, draft));
    }

    /**
     * ④ 内部结算价（控制席判定第 2 点）：条目起草人可提（不会超池 409 POOL_OVERFLOW_APPLICATION_NOT_NEEDED，即已过提交闸）；不是起草人、又不在该条目审批范围的
     * 平台人员 403 INTERNAL_PRICE_APPROVER_SCOPE，不落申请；已不是草案的编号 400 VALIDATION_FAILED。修前没有这条路由：403 断言即红。
     */
    @Test
    void internalPriceApplicationFollowsDrafterOrApproverScope() throws Exception {
        String draft = "ipc_d512p_" + s;
        jdbc.update("""
                INSERT INTO internal_price_catalog (id, item_code, merchant_id, provider_entity_id, category, item_name, price_cent, status, is_draft,
                    updated_by, effective_from, created_at, updated_at)
                VALUES (?, ?, NULL, 'be_ent_platform', 'parking', '停车一小时', 800, 'active', TRUE, ?, ?, now(), now())""",
                draft, "sku_p512_" + s, drafterId, java.sql.Date.valueOf(LocalDate.now(LocalZone.ID).plusDays(30)));

        assertRefused(isolated(() -> apply(reviewer, "internal_price_item", draft, "k1")), 403, "INTERNAL_PRICE_APPROVER_SCOPE");
        assertRefused(isolated(() -> apply(drafter, "internal_price_item", draft, "k2")), 409, "POOL_OVERFLOW_APPLICATION_NOT_NEEDED");
        jdbc.update("UPDATE internal_price_catalog SET is_draft = FALSE WHERE id = ?", draft);
        assertRefused(isolated(() -> apply(drafter, "internal_price_item", draft, "k3")), 400, "VALIDATION_FAILED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pass_pool_overflow_applications WHERE change_id = ?", Integer.class, draft)).isZero();
    }

    /**
     * ⑤ R1 修复（意见 1；2026-12-10 18DP 控制席判定第 5 点；规矩 19）：改动内容落申请时写入。起草人存美团 13.00 元并当场提交申请（每份超出 0.57 元）后，
     * 把同一草案改存 14.00 元（草案原地改写、编号不变）：列表里这份申请仍写当初的「每张 10.00 元→每张 13.00 元」，与逐票超出 0.57 元一致。
     * 修前每次读列表现算成「→每张 14.00 元」：改动内容断言即红。
     */
    @Test
    void changeSummaryStaysAsSubmittedAfterTheDraftIsSavedAgain() throws Exception {
        LocalDate e = scheme(3000L);
        data(save(drafter, meituan(1300L), e.plusDays(1)));
        String draft = channelDraft();
        String id = data(apply(drafter, "channel_fee", draft, "k1")).path("id").asText();

        data(save(drafter, meituan(1400L), e.plusDays(1)));

        assertThat(channelDraft()).as("同一草案原地改写").isEqualTo(draft);
        JsonNode row = only(data(list(drafter, "?change_type=channel_fee&change_id=" + draft)));
        assertThat(row.path("id").asText()).isEqualTo(id);
        assertThat(row.path("change_summary").asText())
                .isEqualTo("第三方平台佣金：试算项目 · 美团 每张 10.00 元→每张 13.00 元，" + RetroText.date(e.plusDays(1)) + "生效");
        assertThat(row.path("max_excess_cent").asLong()).isEqualTo(57L);
    }

    // ───────── helpers ─────────

    private void assertRefused(MvcResult result, int status, String code) throws Exception {
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(status);
        assertThat(body(result).path("detail_code").asText()).isEqualTo(code);
    }

    /** 本项目方案：起草人起草（第一段本酒吧固定金额）、复核人转正，返回生效营业日 E。 */
    private LocalDate scheme(long firstSegmentCent) throws Exception {
        version = data(mockMvc.perform(post(BASE + "/distribution-scheme").with(drafter).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key":"p512_%s_%d","project_id":"%s",
                 "tiers":[{"participant_count":1,"rank_no":1,"share_bps":10000,"min_bps":9000,"max_bps":10000}],
                 "first_segment":[{"merchant_id":"%s","fixed_amount_cent":%d}]}
                """.formatted(s, ++seq, fx.project, bar, firstSegmentCent)))).asText();
        data(mockMvc.perform(post(BASE + "/distribution-scheme/" + version + "/activate").with(reviewer)));
        return jdbc.queryForObject("SELECT (effective_at AT TIME ZONE ?)::date FROM ticket_distribution_scheme_versions WHERE id = ?",
                LocalDate.class, LocalZone.ID.getId(), version);
    }

    private ResultActions save(RequestPostProcessor who, String fields, LocalDate from) throws Exception {
        return mockMvc.perform(post(BASE + "/channel-fee").with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\": \"p512-%d-%s\", %s, \"effective_from\": \"%s\"}".formatted(++seq, s, fields, from)));
    }

    private String meituan(long fixedCent) {
        return "\"project_id\": \"%s\", \"fee_layer\": \"sales\", \"channel\": \"meituan\", \"fee_bps\": 0, \"fixed_amount_cent\": %d, \"min_fee_value\": 1, \"max_fee_value\": 10000"
                .formatted(fx.project, fixedCent);
    }

    private ResultActions activate(RequestPostProcessor who, String id) throws Exception {
        return mockMvc.perform(post(BASE + "/channel_fee/" + id + "/activate").with(who));
    }

    private ResultActions apply(RequestPostProcessor who, String type, String id, String key) throws Exception {
        return mockMvc.perform(post(APPLICATIONS).with(who).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key": "p512-%s-%s", "change_type": "%s", "change_id": "%s", "reason": "开业季美团加佣"}"""
                .formatted(key, s, type, id)));
    }

    private ResultActions decide(RequestPostProcessor who, String id, String action) throws Exception {
        return mockMvc.perform(post(APPLICATIONS + "/" + id + "/" + action).with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\": \"p512-%s-%d-%s\", \"note\": \"已核对\"}".formatted(action, ++seq, s)));
    }

    private ResultActions list(RequestPostProcessor who, String query) throws Exception {
        return mockMvc.perform(get(APPLICATIONS + query).with(who));
    }

    private JsonNode only(JsonNode array) {
        List<JsonNode> rows = new ArrayList<>();
        array.forEach(rows::add);
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    private String channelDraft() {
        return jdbc.queryForObject("SELECT id FROM channel_fee_configs WHERE project_id = ? AND channel = 'meituan' AND is_draft AND status = 'active'",
                String.class, fx.project);
    }

    private String ticketName(String ticketType) {
        return jdbc.queryForObject("SELECT ticket_name FROM ticket_types WHERE id = ?", String.class, ticketType);
    }

    private String statusOf(String id) {
        return jdbc.queryForObject("SELECT status FROM channel_fee_configs WHERE id = ?", String.class, id);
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
