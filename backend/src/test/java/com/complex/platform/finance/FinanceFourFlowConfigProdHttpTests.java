package com.complex.platform.finance;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.common.LocalZone;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 ET 段第 753 条 753-R1（BSM:1804「四流的四个核对项及各自的核对方法，由财务按业务类型逐类配置，经审批后生效」；BSM:521 填生效起始日期、按指定
 * 日期生效）：封账四流核对配置的提交、审批、生效、撤回与写闸。prod 档真实网页登录与授权链；预期失败的请求放在保存点里发。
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
class FinanceFourFlowConfigProdHttpTests {

    private static final String BASE = "/api/v1/finance/four-flow-configs";
    private static final String MANAGE = "finance.four_flow_config.manage";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_ffc_" + s;
    private final String financeId = "u_ffc_fin_" + s;
    private final String bossId = "u_ffc_boss_" + s;
    private final LocalDate today = LocalDate.now(LocalZone.ID);
    private WebLoginFixture web;
    private RequestPostProcessor finance;
    private RequestPostProcessor boss;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                project, "四流配置综合体" + s);
        web = new WebLoginFixture(mockMvc, jdbc);
        finance = nationwide(financeId);
        boss = web.staff(bossId, "staff", project, null, "governance.supervisor_review.approve");
        jdbc.update("INSERT INTO org_hierarchy(user_id,superior_id) VALUES(?,?)", financeId, bossId);
        jdbc.update("INSERT INTO staff_profiles(id,user_id,project_id,name,registration_status,status,employment_status,created_at,updated_at)"
                + " VALUES(?,?,?,'提交财务','approved','active','employed',now(),now())", "sp_" + financeId, financeId, project);
    }

    /** ①②⑨：提交进待审、批准前不生效；直接上级凭摘要批准后按生效日成为现行版本。修前没有接口：第一处 200 断言即红。 */
    @Test
    void approvedVersionBecomesCurrentAndReviewerSeesEveryItem() throws Exception {
        String id = submitted(today, type("official_ticket", "票款核对"), type("bar_payroll_transfer", "拨付核对"));
        assertThat(currentId()).isNotEqualTo(id);
        String summary = summary(id);
        assertThat(summary).contains("新增「官方售票」", "新增「酒吧报酬月结拨付」", today.toString(), "按制度配置");
        for (int i = 1; i <= 4; i++) {
            assertThat(summary).contains("票款核对" + i, "票款核对方法" + i, "拨付核对" + i, "拨付核对方法" + i);
        }
        assertThat(summary).doesNotContainPattern("[A-Za-z]");

        decide(id, "approved");

        JsonNode current = view(finance).path("current");
        assertThat(current.path("id").asText()).isEqualTo(id);
        assertThat(current.path("submitted_by").asText()).isEqualTo(financeId);
        assertThat(current.path("submitted_by_name").asText()).isEqualTo("提交财务");
        assertThat(current.path("decided_by").asText()).isEqualTo(bossId);
        assertThat(current.path("types").get(0).path("type_label").asText()).isEqualTo("官方售票");
        assertThat(current.path("types").get(0).path("items").size()).isEqualTo(4);
        assertThat(current.path("types").get(0).path("items").get(3).path("method").asText()).isEqualTo("票款核对方法4");
    }

    /** ③⑨：生效日在明天的版本批准后今天仍用旧版；摘要写新增、修改、去掉的类型，没动的不列，改过的项写出原来是什么；驳回的版本不生效。 */
    @Test
    void futureVersionWaitsForItsEffectiveDate() throws Exception {
        String first = submitted(today, type("bar", "酒吧核对"), type("amusement", "游乐核对"), type("cam", "公维核对"));
        decide(first, "approved");
        String next = submitted(today.plusDays(1), type("bar", "酒吧核对"), withItem(type("amusement", "游乐核对"), "游乐核对4", "核对合计"),
                type("energy_fee", "能源核对"));
        assertThat(summary(next)).contains("修改「游乐」：游乐核对1（游乐核对方法1）、游乐核对2（游乐核对方法2）、游乐核对3（游乐核对方法3）、"
                + "游乐核对4（核对合计）【原为 游乐核对4（游乐核对方法4）】；新增「能源费」", "去掉「公共区域维护费」").doesNotContain("「酒吧」");
        decide(next, "approved");
        assertThat(currentId()).isEqualTo(first);

        String refused = submitted(today, type("bar", "驳回核对"));
        decide(refused, "rejected");
        assertThat(currentId()).isEqualTo(first);
        assertThat(version(refused).path("status").asText()).isEqualTo("rejected");

        assertRefused(isolated(() -> submit(finance, today.minusDays(1), type("bar", "酒吧核对"))), 400, "VALIDATION_FAILED");
        assertRefused(isolated(() -> submit(finance, null, type("bar", "酒吧核对"))), 400, "VALIDATION_FAILED");
    }

    /** ④：每类恰好四项、名称与方法都填、类内不重名、类型在目录里且不重复。 */
    @Test
    void incompleteOrUnknownTypesAreRejected() throws Exception {
        Map<String, Object> three = type("bar", "酒吧核对");
        ((List<?>) three.get("items")).remove(3);
        Map<String, Object> noMethod = withItem(type("bar", "酒吧核对"), "核对项", null);
        Map<String, Object> sameName = withItem(type("bar", "酒吧核对"), "酒吧核对1", "方法");
        Map<String, Object> longName = withItem(type("bar", "酒吧核对"), "长".repeat(65), "方法");
        assertThat(message(isolated(() -> submit(finance, today, three)))).contains("酒吧", "四个核对项");
        assertThat(message(isolated(() -> submit(finance, today, noMethod)))).contains("酒吧", "第 4 个核对项", "核对方法");
        assertThat(message(isolated(() -> submit(finance, today, sameName)))).contains("酒吧", "酒吧核对1", "重复");
        assertThat(message(isolated(() -> submit(finance, today, longName)))).contains("酒吧", "64");
        assertThat(message(isolated(() -> submit(finance, today, type("bar", "甲"), type("bar", "乙"))))).contains("酒吧", "重复");
        for (String unknown : List.of("ticket_order", "stored_value_topup_merchant", "low_value_difference")) {
            assertThat(message(isolated(() -> submit(finance, today, type(unknown, "核对"))))).contains("第 1 类").doesNotContain(unknown);
        }
        assertRefused(isolated(() -> submit(finance, today)), 400, "VALIDATION_FAILED");
        assertThat(count()).isZero();
    }

    /** ⑤：同时只能有一份待审；提交人没有直接上级当场拦下、不留行。 */
    @Test
    void onePendingVersionAndSuperiorRequired() throws Exception {
        String lonely = "u_ffc_lone_" + s;
        RequestPostProcessor nobodyAbove = nationwide(lonely);
        assertRefused(isolated(() -> submit(nobodyAbove, today, type("bar", "酒吧核对"))), 409, "DIRECT_SUPERIOR_REQUIRED");
        assertThat(count()).isZero();
        submitted(today, type("bar", "酒吧核对"));
        assertRefused(isolated(() -> submit(finance, today, type("bar", "酒吧核对"))), 409, "FOUR_FLOW_CONFIG_PENDING");
    }

    /** ⑥（规矩 48）：提交人撤回，复核单一并已撤回、可再提；旁人 403；已批准的不能撤。 */
    @Test
    void submitterWithdrawsPendingVersion() throws Exception {
        String id = submitted(today, type("bar", "酒吧核对"));
        RequestPostProcessor other = nationwide("u_ffc_oth_" + s);
        assertRefused(isolated(() -> withdraw(other, id)), 403, "FOUR_FLOW_CONFIG_SUBMITTER_ONLY");
        assertThat(data(withdraw(finance, id)).path("status").asText()).isEqualTo("withdrawn");
        assertThat(jdbc.queryForObject("SELECT review_status FROM supervisor_review_decisions WHERE review_id=?", String.class, reviewId(id)))
                .isEqualTo("withdrawn");

        String again = submitted(today, type("bar", "酒吧核对"));
        decide(again, "approved");
        assertRefused(isolated(() -> withdraw(finance, again)), 409, "FOUR_FLOW_CONFIG_NOT_WITHDRAWABLE");
        assertRefused(isolated(() -> withdraw(finance, "ffc_none")), 404, "FOUR_FLOW_CONFIG_NOT_FOUND");
    }

    /** ⑦（规矩 3）：最高权限本人提交直接生效、不建复核单；也能撤回别人的待审版本。 */
    @Test
    void masterSubmissionIsApprovedDirectly() throws Exception {
        String pending = submitted(today, type("bar", "酒吧核对"));
        RequestPostProcessor master = web.master();
        assertThat(data(withdraw(master, pending)).path("status").asText()).isEqualTo("withdrawn");

        JsonNode saved = data(submit(master, today, type("amusement", "游乐核对")));
        String id = saved.path("id").asText();
        assertThat(saved.path("status").asText()).isEqualTo("approved");
        assertThat(saved.path("decided_by").asText()).isEqualTo(saved.path("submitted_by").asText());
        assertThat(saved.path("review_id").isNull()).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE object_id=?", Integer.class, id)).isZero();
        assertThat(currentId()).isEqualTo(id);
    }

    /** ⑧：全平台一套，写入须有码且有全部项目范围；商户账号、没有码的、只到本综合体的都拒。 */
    @Test
    void writingNeedsTheCodeAndAllProjects() throws Exception {
        String bar = "bar_ffc_" + s;
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at)"
                + " VALUES(?,'四流酒吧','bar',?,'active',now(),now())", bar, project);
        RequestPostProcessor merchant = web.staff("u_ffc_mch_" + s, "staff", project, bar, MANAGE);
        RequestPostProcessor noCode = web.staff("u_ffc_no_" + s, "staff", project, null, "finance.period_close.execute");
        RequestPostProcessor local = web.staff("u_ffc_loc_" + s, "staff", project, null, MANAGE);

        assertRefused(isolated(() -> submit(merchant, today, type("bar", "酒吧核对"))), 403, "PLATFORM_SCOPE_REQUIRED");
        assertRefused(isolated(() -> mockMvc.perform(get(BASE).with(merchant)).andReturn()), 403, "PLATFORM_SCOPE_REQUIRED");
        assertThat(isolated(() -> submit(noCode, today, type("bar", "酒吧核对"))).getResponse().getStatus()).isEqualTo(403);
        assertThat(isolated(() -> mockMvc.perform(get(BASE).with(noCode)).andReturn()).getResponse().getStatus()).isEqualTo(403);
        assertRefused(isolated(() -> submit(local, today, type("bar", "酒吧核对"))), 403, "PLATFORM_SCOPE_REQUIRED");
        String id = submitted(today, type("bar", "酒吧核对"));
        assertRefused(isolated(() -> withdraw(local, id)), 403, "PLATFORM_SCOPE_REQUIRED");
        assertThat(view(local).path("versions").findValuesAsText("id")).contains(id);
    }

    /** ⑩：目录由系统固定——日结来源（除结转差异）都有中文名，没有英文名、没有两类同名（以后新增来源漏了补名会红）。 */
    @Test
    void catalogueCoversEveryDailyCloseSourceInChinese() throws Exception {
        JsonNode types = view(finance).path("types");
        List<String> keys = types.findValuesAsText("type");
        List<String> labels = types.findValuesAsText("type_label");
        assertThat(keys).containsAll(FinanceService.DAILY_CLOSE_SOURCES.stream().filter(key -> !"low_value_difference".equals(key)).toList())
                .contains("property_fee", "manual")
                .doesNotContain("low_value_difference", "ticket_order", "contract_property_fee", "stored_value_consume", "retro_adjustment",
                        "single_bar_service_fee_retro", "inventory_lending");
        assertThat(labels).hasSameSizeAs(keys).doesNotHaveDuplicates().allSatisfy(label -> assertThat(label).matches("[^A-Za-z]+"));
    }

    // ───────── 造数与请求 ─────────

    /** 角色勾了「可以查看全部项目」的财务。 */
    private RequestPostProcessor nationwide(String userId) throws Exception {
        RequestPostProcessor session = web.staff(userId, "staff", project, null, MANAGE);
        jdbc.update("UPDATE roles SET view_all_projects=TRUE WHERE id=?", "role_" + userId);
        return session;
    }

    /** 一类业务：四项名称为「前缀1～4」，方法为「前缀方法1～4」。 */
    private static Map<String, Object> type(String key, String prefix) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (int i = 1; i <= 4; i++) {
            items.add(Map.of("name", prefix + i, "method", prefix + "方法" + i));
        }
        return Map.of("type", key, "items", items);
    }

    /** 把第 4 项换成给定名称与方法。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> withItem(Map<String, Object> type, String name, String method) {
        Map<String, Object> item = new HashMap<>();
        item.put("name", name);
        item.put("method", method);
        ((List<Object>) type.get("items")).set(3, item);
        return type;
    }

    @SafeVarargs
    private MvcResult submit(RequestPostProcessor who, LocalDate from, Map<String, Object>... types) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("idempotency_key", key());
        body.put("types", List.of(types));
        body.put("effective_from", from == null ? null : from.toString());
        body.put("reason", "按制度配置");
        return send(who, BASE, body);
    }

    /** 财务提交成功，返回版本编号。 */
    @SafeVarargs
    private String submitted(LocalDate from, Map<String, Object>... types) throws Exception {
        JsonNode saved = data(submit(finance, from, types));
        assertThat(saved.path("status").asText()).isEqualTo("pending_review");
        assertThat(saved.path("effective_from").asText()).isEqualTo(from.toString());
        return saved.path("id").asText();
    }

    private MvcResult withdraw(RequestPostProcessor who, String id) throws Exception {
        return send(who, BASE + "/" + id + "/withdraw", Map.of("idempotency_key", key()));
    }

    private void decide(String id, String decision) throws Exception {
        data(send(boss, "/api/v1/platform/supervisor-review/" + reviewId(id) + "/approve",
                Map.of("idempotency_key", key(), "decision", decision, "comment", "已看过")));
    }

    private MvcResult send(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))).andReturn();
    }

    private JsonNode view(RequestPostProcessor who) throws Exception {
        return data(mockMvc.perform(get(BASE).with(who)).andReturn());
    }

    private String currentId() throws Exception {
        return view(finance).path("current").path("id").asText();
    }

    private JsonNode version(String id) throws Exception {
        for (JsonNode version : view(finance).path("versions")) {
            if (id.equals(version.path("id").asText())) {
                return version;
            }
        }
        throw new AssertionError("版本列表里没有 " + id);
    }

    private String reviewId(String id) {
        return jdbc.queryForObject("SELECT review_id FROM finance_four_flow_config_versions WHERE id=?", String.class, id);
    }

    private String summary(String id) {
        return jdbc.queryForObject("SELECT reason FROM supervisor_review_decisions WHERE review_id=?", String.class, reviewId(id));
    }

    private int count() {
        return jdbc.queryForObject("SELECT count(*) FROM finance_four_flow_config_versions WHERE submitted_by LIKE ?", Integer.class, "u_ffc_%" + s);
    }

    private String key() {
        return "ffc-" + s + "-" + (++seq);
    }

    private JsonNode data(MvcResult result) throws Exception {
        assertThat(result.getResponse().getStatus()).as(text(result)).isEqualTo(200);
        return json.readTree(text(result)).path("data");
    }

    private void assertRefused(MvcResult result, int status, String code) throws Exception {
        assertThat(result.getResponse().getStatus()).as(text(result)).isEqualTo(status);
        assertThat(json.readTree(text(result)).path("detail_code").asText()).isEqualTo(code);
    }

    /** 400 VALIDATION_FAILED 的中文说明。 */
    private String message(MvcResult result) throws Exception {
        assertRefused(result, 400, "VALIDATION_FAILED");
        return json.readTree(text(result)).path("message").asText();
    }

    private static String text(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private interface Request {
        MvcResult perform() throws Exception;
    }

    /** 预期失败的请求放在保存点里发（同 ConfigDraftWithdrawWebTests.isolated）。 */
    private MvcResult isolated(Request call) {
        TransactionTemplate savepoint = new TransactionTemplate(transactions);
        savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        return savepoint.execute(tx -> {
            try {
                MvcResult result = call.perform();
                tx.setRollbackOnly();
                return result;
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        });
    }
}
