package com.complex.platform.settlement;

// 文件版本：V0.04

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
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
 * 第十八批 DP 段第 619 条（改-14「按建议」：短期经营激励只许娱乐平台公司的人提交；ENUM:52、BSM:752「娱乐平台公司确需让第一段合计高于池金额的，
 * 须在配置生效前提交短期经营激励申请并经项目之上的平台权限审批」；规矩 57 派驻人员不能办；规矩 3、BSM:576 最高权限照旧）：激励提交人闸与总览、
 * 转正响应里的「可提交短期经营激励」；第 713 条两种激励申请的撤回、第 714 条方案起草人不能审批。娱乐平台公司的人＝不在派驻期、所属公司是本项目通票收入归属主体（平台默认 be_ent_platform，V375）。
 * prod 档真实网页登录（浏览器设备编号 Cookie），最高权限走 USB 签名破窗登录；真实 HTTP、蛇形键。造数同 {@link PoolTrialFixture}（最不利一份池 3123），
 * 随测试事务回滚；预期 403 的请求放进保存点发（失败留痕另起事务落库）。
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
class PassIncentiveSubmitterProdTests {

    private static final String BASE = "/api/v1/settlement/config";
    private static final String INCENTIVES = "/incentive-applications/";
    private static final String REFUSAL = "短期经营激励只能由娱乐平台公司的人员提交，派驻期内的人员不能提交";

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
    private String cityCompany;
    private String platformStaffId;
    private RequestPostProcessor platformStaff;
    private RequestPostProcessor cityStaff;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        web = new WebLoginFixture(mockMvc, jdbc);
        fx = new PoolTrialFixture(jdbc, s);
        bar = fx.bar("c619");
        fx.singlePass(bar);
        cityCompany = "be_c619_" + s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'project_company', 'active', now(), now())", cityCompany, "激励提交闸城市项目公司" + s);
        platformStaffId = "usr_p619_" + s;
        platformStaff = web.staff(platformStaffId, "staff", "be_ent_platform", null, "settlement.config.view", "settlement.config.manage");
        cityStaff = web.staff("usr_c619_" + s, "staff", cityCompany, null, "settlement.config.view", "settlement.config.manage");
        // 1135-R2：公司账号不挂综合体，给综合体起草、转正分账方案要角色勾上项目范围。
        jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id IN (?, ?)", "role_" + platformStaffId, "role_usr_c619_" + s);
    }

    /**
     * ① 城市项目公司的人（持结算配置管理权限、平台域）提交激励 403 INCENTIVE_SUBMITTER_SCOPE：原因全中文、不落申请、留一条失败痕迹且失败码为该码。
     * 修前 200：状态断言即红。
     */
    @Test
    void nonPlatformCompanyStaffIsRefused() throws Exception {
        String version = draft(platformStaff, 5000);

        assertRefused(isolated(() -> submit(version, cityStaff, "k1")), version);
    }

    /** ②③④ 娱乐平台公司的人、平台管理员（所属公司是城市项目公司也照旧）提交均 200 待审；最高权限本人提交即批准（第 600 条）。 */
    @Test
    void platformCompanyStaffAdminAndMasterMaySubmit() throws Exception {
        String version = draft(platformStaff, 5000);
        RequestPostProcessor admin = web.staff("usr_a619_" + s, "platform_admin", cityCompany, null,
                "settlement.config.view", "settlement.config.manage");

        for (RequestPostProcessor who : List.of(platformStaff, admin)) {
            assertThat(data(submit(version, who, "k" + (++seq))).path("status").asText()).isEqualTo("pending");
        }
        assertThat(data(submit(version, web.master(), "k" + (++seq))).path("status").asText()).isEqualTo("approved");
        assertThat(applications(version)).isEqualTo(3);
    }

    /**
     * ⑤ 幂等不越闸：娱乐平台公司的人以键 K 提交后，城市项目公司的人对同一版本、同一键 K 再提交 403，响应不带原申请编号，表里仍 1 行。
     * 修前按幂等返回原申请（200）：状态断言即红。
     */
    @Test
    void idempotencyReplayDoesNotBypassTheGate() throws Exception {
        String version = draft(platformStaff, 5000);
        String application = data(submit(version, platformStaff, "same")).path("id").asText();
        assertThat(application).isNotBlank();

        MvcResult replay = isolated(() -> submit(version, cityStaff, "same"));

        assertThat(replay.getResponse().getStatus()).isEqualTo(403);
        assertThat(body(replay).path("detail_code").asText()).isEqualTo("INCENTIVE_SUBMITTER_SCOPE");
        assertThat(replay.getResponse().getContentAsString(StandardCharsets.UTF_8)).doesNotContain(application);
        assertThat(applications(version)).isEqualTo(1);
    }

    /**
     * ⑥ 派驻期内（自 2000-01-01 起、未结束，派驻本项目一家酒吧）的娱乐平台公司人员提交 403 INCENTIVE_SUBMITTER_SCOPE（平台域闸照过，不是
     * PLATFORM_SCOPE_REQUIRED），不落申请、失败留痕。修前 200：状态断言即红。
     */
    @Test
    void dispatchedStaffIsRefused() throws Exception {
        String version = draft(platformStaff, 5000);
        jdbc.update("INSERT INTO staff_dispatch_records (id, user_id, company_id, merchant_id, project_id, start_date, status, created_at)"
                + " VALUES (?, ?, 'be_ent_platform', ?, ?, DATE '2000-01-01', 'active', now())", "dsp_c619_" + s, platformStaffId, bar, fx.project);

        assertRefused(isolated(() -> submit(version, platformStaff, "k6")), version);
    }

    /** 619-R2：总览各版的 incentive_submittable 按当前登录人取——城市项目公司的人 false、娱乐平台公司的人 true。修前没有这个键：取值断言即红。 */
    @Test
    void overviewMarksIncentiveSubmittableForTheViewer() throws Exception {
        String version = draft(platformStaff, 5000);

        assertThat(overviewFlag(cityStaff, version)).isEqualTo("false");
        assertThat(overviewFlag(platformStaff, version)).isEqualTo("true");
    }

    /**
     * 619-R2：转正接口返回的本版同总览，incentive_submittable 按转正人取——城市项目公司的人起草、娱乐平台公司的人转正 true；反过来 false。
     * 第一段 3000 不超池（3123），转正照常放行。修前没有这个键：取值断言即红。
     */
    @Test
    void activationResponseMarksIncentiveSubmittableForTheActivator() throws Exception {
        String byCity = draft(cityStaff, 3000);
        assertThat(data(activate(byCity, platformStaff)).path("incentive_submittable").asText()).isEqualTo("true");

        String byPlatform = draft(platformStaff, 3000);
        assertThat(data(activate(byPlatform, cityStaff)).path("incentive_submittable").asText()).isEqualTo("false");
    }

    /**
     * 第十八批 EN 段第 714 条（判-5、规矩 31「登记或处理过的人不能自己批，最高权限除外」、BSM:576；同超池审批申请）：方案起草人持平台审批权限，对别人代提的激励批准、
     * 驳回都 403 SELF_ACTIVATION_FORBIDDEN；另一位审批人批准 200；最高权限批自己起草方案的激励照旧 200。修前起草人批准 200：状态断言即红。
     */
    @Test
    void schemeDrafterCannotDecideIncentiveSubmittedByOthers() throws Exception {
        RequestPostProcessor drafter = approver("d714");
        String app = data(submit(draft(drafter, 5000), platformStaff, "k714")).path("id").asText();

        for (String action : List.of("approve", "reject")) {
            assertRefusal(isolated(() -> decide(INCENTIVES, app, action, drafter)), 403, "SELF_ACTIVATION_FORBIDDEN");
        }
        assertThat(data(decide(INCENTIVES, app, "approve", approver("o714"))).path("status").asText()).isEqualTo("approved");

        RequestPostProcessor master = web.master();
        String byMaster = data(submit(draft(master, 5000), platformStaff, "m714")).path("id").asText();
        assertThat(data(decide(INCENTIVES, byMaster, "approve", master)).path("status").asText()).isEqualTo("approved");
    }

    /** 第十八批 EN 段第 713 条（规矩 48「送审的申请没批的能撤回」）：短期经营激励申请的撤回。修前没有这条路由（落到草案撤回口报 400）：状态断言即红。 */
    @Test
    void pendingIncentiveIsWithdrawnBySubmitterOrMasterOnly() throws Exception {
        String version = draft(platformStaff, 5000);

        assertWithdrawRules(INCENTIVES, () -> data(submit(version, platformStaff, "w" + (++seq))).path("id").asText());
    }

    /** 第 713 条：追溯激励申请的撤回，规则同上。待审申请直接插（提交走真实试算的用例在 {@link RetroIncentiveJdbcTests}）。 */
    @Test
    void pendingRetroIncentiveIsWithdrawnBySubmitterOrMasterOnly() throws Exception {
        String fee = jdbc.queryForObject("SELECT id FROM channel_fee_configs WHERE project_id = ? AND fee_layer = 'route' AND channel = 'wechat'",
                String.class, fx.project);

        assertWithdrawRules("/retro-incentive-applications/", () -> {
            String id = "pri_w" + (++seq) + "_" + s;
            jdbc.update("INSERT INTO pass_retro_incentive_applications (id, config_type, config_id, retro_from, retro_to, project_ids, reason,"
                    + " ticket_count, subsidy_cent, status, submitted_by) VALUES (?, 'channel_fee', ?, DATE '2016-07-01', DATE '2016-07-31',"
                    + " ARRAY[?], '合同晚签补扣', 1, 20, 'pending', ?)", id, fee, fx.project, platformStaffId);
            return id;
        });
    }

    // ───────── helpers ─────────

    /**
     * 撤回规则（样板 PassPoolOverflowProdTests ②）：审批人撤别人的 403 INCENTIVE_SUBMITTER_ONLY 且留失败痕迹；提交人撤回 200 已撤回、记撤回人，重放返回原结果；
     * 撤回后再批 409 INCENTIVE_APPLICATION_NOT_PENDING 写「已撤回」；已批准的撤回 409；最高权限可撤别人的。
     */
    private void assertWithdrawRules(String path, Callable<String> newPending) throws Exception {
        RequestPostProcessor approver = approver("a713");
        String app = newPending.call();
        assertRefusal(isolated(() -> decide(path, app, "withdraw", approver)), 403, "INCENTIVE_SUBMITTER_ONLY");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name LIKE '%incentive.withdraw_failed' AND business_id = ?",
                Integer.class, app)).as("失败留痕").isEqualTo(1);
        JsonNode withdrawn = data(decide(path, app, "withdraw", platformStaff));
        assertThat(withdrawn.path("status").asText()).isEqualTo("withdrawn");
        assertThat(withdrawn.path("decided_by").asText()).isEqualTo(platformStaffId);
        assertThat(data(decide(path, app, "withdraw", platformStaff)).path("status").asText()).as("重放").isEqualTo("withdrawn");
        assertThat(assertRefusal(isolated(() -> decide(path, app, "approve", approver)), 409, "INCENTIVE_APPLICATION_NOT_PENDING"))
                .isEqualTo("该申请已撤回，不能再审");

        String approved = newPending.call();
        data(decide(path, approved, "approve", approver));
        assertRefusal(isolated(() -> decide(path, approved, "withdraw", platformStaff)), 409, "INCENTIVE_APPLICATION_NOT_PENDING");

        assertThat(data(decide(path, newPending.call(), "withdraw", web.master())).path("status").asText()).isEqualTo("withdrawn");
    }

    private RequestPostProcessor approver(String label) throws Exception {
        return web.staff("usr_" + label + "_" + s, "platform_admin", "be_ent_platform", null, "settlement.config.view", "settlement.config.manage",
                "settlement.bill.special_approve");
    }

    private ResultActions decide(String path, String app, String action, RequestPostProcessor who) throws Exception {
        return mockMvc.perform(post(BASE + path + app + "/" + action).with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"%s_%s_%d\"}".formatted(action, s, ++seq)));
    }

    /** 状态码与 detail_code 都对上，返回拒绝原因。 */
    private String assertRefusal(MvcResult result, int status, String code) throws Exception {
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(status);
        assertThat(body(result).path("detail_code").asText()).isEqualTo(code);
        return body(result).path("message").asText();
    }

    private void assertRefused(MvcResult result, String version) throws Exception {
        assertThat(result.getResponse().getStatus()).isEqualTo(403);
        JsonNode body = body(result);
        assertThat(body.path("detail_code").asText()).isEqualTo("INCENTIVE_SUBMITTER_SCOPE");
        assertThat(body.path("message").asText()).isEqualTo(REFUSAL);
        assertThat(applications(version)).as("不落申请").isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'settlement.config.pass_incentive.submit_failed'"
                + " AND business_id = ? AND metadata->>'error_code' = 'INCENTIVE_SUBMITTER_SCOPE'", Integer.class, version))
                .as("失败留痕").isEqualTo(1);
    }

    /** 本项目方案草案：单人单次通票覆盖的酒吧进第一段，固定金额 firstSegmentCent（5000 超池、3000 不超）。返回草案编号。 */
    private String draft(RequestPostProcessor who, long firstSegmentCent) throws Exception {
        return data(mockMvc.perform(post(BASE + "/distribution-scheme").with(who).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key":"c619_%s_%d","project_id":"%s",
                 "tiers":[{"participant_count":1,"rank_no":1,"share_bps":10000,"min_bps":9000,"max_bps":10000}],
                 "first_segment":[{"merchant_id":"%s","fixed_amount_cent":%d}]}
                """.formatted(s, ++seq, fx.project, bar, firstSegmentCent)))).asText();
    }

    private ResultActions submit(String version, RequestPostProcessor who, String key) throws Exception {
        return mockMvc.perform(post(BASE + "/distribution-scheme/" + version + "/incentive-applications").with(who)
                .contentType(MediaType.APPLICATION_JSON).content("""
                        {"idempotency_key":"%s_%s","reason":"开业季拉新，第一段酒吧保底","term_value":1,"term_unit":"month"}
                        """.formatted(key, s)));
    }

    private ResultActions activate(String version, RequestPostProcessor who) throws Exception {
        return mockMvc.perform(post(BASE + "/distribution-scheme/" + version + "/activate").with(who));
    }

    private String overviewFlag(RequestPostProcessor who, String version) throws Exception {
        for (JsonNode v : data(mockMvc.perform(get(BASE + "/distribution-scheme").with(who))).path("versions")) {
            if (version.equals(v.path("id").asText())) {
                return v.path("incentive_submittable").asText();
            }
        }
        throw new AssertionError("总览里没有版本 " + version);
    }

    private int applications(String version) {
        return jdbc.queryForObject("SELECT count(*) FROM pass_incentive_applications WHERE scheme_version_id = ?", Integer.class, version);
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
