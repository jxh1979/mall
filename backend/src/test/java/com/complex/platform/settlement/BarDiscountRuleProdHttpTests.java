package com.complex.platform.settlement;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.bar.BarDiscountRules;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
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
 * 第 1122 条 1122-R2（BSM:1070「最高折扣额度设下限……（安全阈值，按项目可配，调整须最高权限审批并留痕，出厂默认八折，须同时配置上下限）」「最高折扣额度可按
 * 岗位分档配置」「现场打折必须选择原因分类」；BSM:521）：各综合体现场打折规则的起草、批准、生效与读取。
 *
 * <p>prod 档真实网页登录、真实授权链、蛇形键。「今天」从营业日接口取。夹具随测试事务回滚；预期失败的请求放进保存点发。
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
class BarDiscountRuleProdHttpTests {

    private static final String BASE = "/api/v1/settlement/config";
    private static final String TYPE = "bar_discount_rule";
    private static final String MASTER_ONLY = "须最高权限批准";
    private static final String REASONS = "\"招待\", \"客诉补偿\", \"活动执行\", \"员工亲友\", \"其他\"";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private BarDiscountRules rules;
    @Autowired private SettlementConfigScheduledActivationService activation;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = String.valueOf(System.nanoTime());
    private final String a = "bdr_a_" + s;
    private final String b = "bdr_b_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor financeA;
    private RequestPostProcessor secondA;
    private RequestPostProcessor financeB;
    private RequestPostProcessor master;
    private LocalDate today;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        web = new WebLoginFixture(mockMvc, jdbc);
        for (String id : List.of(a, b)) {
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                    id, (id.equals(a) ? "现场打折甲综合体" : "现场打折乙综合体") + s);
        }
        financeA = finance("a1", a);
        secondA = finance("a2", a);
        financeB = finance("b1", b);
        master = web.master();
        today = LocalDate.parse(data(mockMvc.perform(get(BASE + "/business-date?project_id=" + a).with(financeA))).path("business_date").asText());
    }

    /** 没配过的综合体按出厂那一份：下限与六个岗位都是八折、五项原因分类；总览里也看得到出厂值。 */
    @Test
    void factoryRuleAppliesUntilTheComplexHasItsOwn() throws Exception {
        BarDiscountRules.Rule factory = rules.rule(a);
        assertThat(factory.projectId()).isNull();
        assertThat(factory.floorBps()).isEqualTo(8000);
        assertThat(factory.positionFloors()).containsOnlyKeys(BarDiscountRules.POSITIONS).allSatisfy((position, bps) -> assertThat(bps).isEqualTo(8000));
        assertThat(factory.reasonCategories()).containsExactly("招待", "客诉补偿", "活动执行", "员工亲友", "其他");
        assertThat(shown(financeA)).containsExactly("出厂|8000|null|null|8000");
    }

    /**
     * 七折、可填 6000～9000：待审清单写明要最高权限批准；另一位财务批 403，草案还在、仍按八折；最高权限批准后填今天的立刻按七折，
     * 填明天的今天仍按原来的、到日作业跑过才换。修前没有这个接口：第一次保存即红。
     */
    @Test
    void changingTheFloorNeedsTheMaster() throws Exception {
        data(save(financeA, a, 7000, 6000, 9000, 7000, REASONS, today));
        JsonNode draft = draft(financeA, "a1");
        assertThat(draft.path("summary").asText()).contains("现场打折甲综合体" + s, "最低 7 折", "可填 6～9 折", today.toString(), MASTER_ONLY);
        assertRefused(isolated(() -> activate(secondA, draft)), 403, "MASTER_APPROVAL_REQUIRED");
        assertThat(versions(a)).containsExactly("7000|active|true");
        assertThat(rules.rule(a).floorBps()).isEqualTo(8000);
        data(activate(master, draft));
        assertThat(rules.rule(a).floorBps()).isEqualTo(7000);
        assertThat(shown(financeA)).containsExactly("出厂|8000|null|null|8000", a + "|7000|6000|9000|7000");

        data(save(financeB, b, 7000, 6000, 9000, 7000, REASONS, today.plusDays(1)));
        data(activate(master, draft(financeB, "b1")));
        assertThat(versions(b)).containsExactly("7000|scheduled|false");
        assertThat(rules.rule(b).floorBps()).as("明天才起用").isEqualTo(8000);
        activation.activateDue(Instant.now().plus(Duration.ofDays(1)));
        assertThat(rules.rule(b).floorBps()).as("到日作业起用").isEqualTo(7000);
    }

    /** 下限与上下限没动、只把店长收到九折并改原因分类：另一位财务就能批，起草人自己批照旧不行；旧版本留库。最高权限本人提交当场生效。 */
    @Test
    void positionsAndReasonsNeedOnlyAnotherPerson() throws Exception {
        data(save(master, a, 8000, 6000, 10000, 8000, REASONS, today));
        assertThat(rules.rule(a).positionFloors()).containsEntry("store_manager", 8000);

        data(save(financeA, a, 8000, 6000, 10000, 9000, "\" 招待 \", \"店庆\"", today));
        JsonNode draft = draft(financeA, "a1");
        assertThat(draft.path("summary").asText()).contains("店长 9 折", "主理人 8 折", "招待、店庆").doesNotContain(MASTER_ONLY);
        assertRefused(isolated(() -> activate(financeA, draft)), 403, "SELF_ACTIVATION_FORBIDDEN");
        data(activate(secondA, draft));
        assertThat(rules.rule(a).positionFloors()).containsEntry("store_manager", 9000).containsEntry("owner", 8000);
        assertThat(rules.rule(a).reasonCategories()).containsExactly("招待", "店庆");
        assertThat(versions(a)).containsExactlyInAnyOrder("8000|inactive|false", "8000|active|false");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events e JOIN bar_discount_rules r ON r.id = e.business_id WHERE r.project_id = ?"
                + " AND e.event_name = 'settlement.config.draft.activated'", Integer.class, a)).isEqualTo(2);
    }

    /** 只改上下限也算动了安全阈值；最高权限已批明天改成八五折的，后天要改回八折同样得他批，今天就起用、下限没变的不用。 */
    @Test
    void theFloorIsComparedWithTheVersionItReplaces() throws Exception {
        data(save(master, a, 8000, 6000, 10000, 8000, REASONS, today));
        data(save(financeA, a, 8000, 5000, 10000, 8000, REASONS, today));
        assertRefused(isolated(() -> activate(secondA, draft(financeA, "a1"))), 403, "MASTER_APPROVAL_REQUIRED");

        data(save(master, a, 8500, 6000, 10000, 8500, REASONS, today.plusDays(1)));
        data(save(financeA, a, 8000, 6000, 10000, 9000, REASONS, today.plusDays(2)));
        assertRefused(isolated(() -> activate(secondA, draft(financeA, "a1"))), 403, "MASTER_APPROVAL_REQUIRED");
        data(save(financeA, a, 8000, 6000, 10000, 9000, REASONS, today));
        data(activate(secondA, draft(financeA, "a1")));
        assertThat(rules.rule(a).positionFloors()).containsEntry("store_manager", 9000);
    }

    /** 下限越界、岗位档低于下限或高过上限、上下限只填一个、少一个岗位、原因分类没有或重复或留空、综合体没选或不存在、起用日早于今天，都 400。 */
    @Test
    void incompleteOrOutOfRangeRulesAreRefused() throws Exception {
        assertInvalid(a, 7000, 7500, 9000, 7500, REASONS, today);
        assertInvalid(a, 9500, 6000, 9000, 9500, REASONS, today);
        assertInvalid(a, 8000, 0, 9000, 8000, REASONS, today);
        assertInvalid(a, 8000, 6000, 10001, 8000, REASONS, today);
        assertInvalid(a, 8000, 6000, 9000, 7999, REASONS, today);
        assertInvalid(a, 8000, 6000, 9000, 9001, REASONS, today);
        assertInvalid(a, 8000, null, 9000, 8000, REASONS, today);
        assertInvalid(a, 8000, 6000, null, 8000, REASONS, today);
        assertInvalid(a, null, 6000, 9000, 8000, REASONS, today);
        assertInvalid(a, 8000, 6000, 9000, null, REASONS, today);
        assertInvalid(a, 8000, 6000, 9000, 8000, "", today);
        assertInvalid(a, 8000, 6000, 9000, 8000, "\"招待\", \" 招待\"", today);
        assertInvalid(a, 8000, 6000, 9000, 8000, "\"招待\", \"  \"", today);
        assertInvalid(a, 8000, 6000, 9000, 8000, REASONS, today.minusDays(1));
        assertInvalid("", 8000, 6000, 9000, 8000, REASONS, today);
        assertInvalid("bdr_none_" + s, 8000, 6000, 9000, 8000, REASONS, today);
        String missingPosition = body(a, 8000, 6000, 9000, 8000, REASONS, today).replace("\"owner\": 8000, ", "");
        assertRefused(isolated(() -> postJson(master, BASE + "/bar-discount-rule", missingPosition)), 400, "VALIDATION_FAILED");
        assertThat(versions(a)).isEmpty();
    }

    /** 甲改了不影响乙；只管乙的替甲提交 403、留失败痕，看不到甲的规则；商户账号 403。 */
    @Test
    void eachComplexKeepsItsOwnRule() throws Exception {
        data(save(master, a, 7000, 6000, 9000, 7000, REASONS, today));
        assertThat(rules.rule(b).floorBps()).isEqualTo(8000);
        assertThat(shown(financeB)).containsExactly("出厂|8000|null|null|8000");
        assertRefused(isolated(() -> save(financeB, a, 7500, 6000, 9000, 7500, REASONS, today)), 403, "CROSS_PROJECT_FORBIDDEN");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'settlement.config.bar_discount_rule.update_failed'"
                + " AND actor_id = ?", Integer.class, user("b1"))).isEqualTo(1);
        String bar = "bdr_bar_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', 'active', ?, now(), now())", bar, "现场打折酒吧" + s, a);
        RequestPostProcessor shop = web.staff(user("shop"), "staff", a, bar, "settlement.config.manage");
        assertRefused(isolated(() -> save(shop, a, 7500, 6000, 9000, 7500, REASONS, today)), 403, "PLATFORM_SCOPE_REQUIRED");
        assertThat(rules.rule(a).floorBps()).isEqualTo(7000);
    }

    // ───────── 夹具 ─────────

    private String user(String tag) {
        return "usr_bdr_" + tag + "_" + s;
    }

    private RequestPostProcessor finance(String tag, String project) throws Exception {
        return web.staff(user(tag), "staff", project, null, "settlement.config.view", "settlement.config.manage");
    }

    /** storeManager 是店长那一档，其余五个岗位等于下限。 */
    private String body(String project, Integer floor, Integer min, Integer max, Integer storeManager, String reasons, LocalDate from) {
        String others = BarDiscountRules.POSITIONS.stream().skip(1).map(position -> "\"" + position + "\": " + floor).collect(Collectors.joining(", "));
        return """
                {"idempotency_key": "bdr-%d-%s", "project_id": "%s", "floor_bps": %d, "min_floor_bps": %d, "max_floor_bps": %d,
                 "position_floors": {"store_manager": %d, %s}, "reason_categories": [%s], "effective_from": "%s"}"""
                .formatted(++seq, s, project, floor, min, max, storeManager, others, reasons, from);
    }

    private ResultActions save(RequestPostProcessor who, String project, Integer floor, Integer min, Integer max, Integer storeManager, String reasons,
                               LocalDate from) throws Exception {
        return postJson(who, BASE + "/bar-discount-rule", body(project, floor, min, max, storeManager, reasons, from));
    }

    private void assertInvalid(String project, Integer floor, Integer min, Integer max, Integer storeManager, String reasons, LocalDate from)
            throws Exception {
        assertRefused(isolated(() -> save(master, project, floor, min, max, storeManager, reasons, from)), 400, "VALIDATION_FAILED");
    }

    private ResultActions activate(RequestPostProcessor who, JsonNode draft) throws Exception {
        return mockMvc.perform(post(BASE + "/" + TYPE + "/" + draft.path("id").asText() + "/activate").with(who));
    }

    /** 这个人起草、还没批准的那份（总览待复核队列里那一行）。 */
    private JsonNode draft(RequestPostProcessor who, String tag) throws Exception {
        for (JsonNode row : overview(who).path("pending_drafts")) {
            if (TYPE.equals(row.path("config_group").asText()) && user(tag).equals(row.path("updated_by").asText())) {
                return row;
            }
        }
        throw new AssertionError("待复核队列里没有现场打折规则草案");
    }

    /** 总览里的出厂值与这两个综合体在用的：综合体|下限|能填的最低|能填的最高|店长。 */
    private List<String> shown(RequestPostProcessor who) throws Exception {
        List<String> rows = new ArrayList<>();
        overview(who).path("bar_discount_rules").forEach(row -> rows.add(String.join("|",
                row.path("project_id").isNull() ? "出厂" : row.path("project_id").asText(), row.path("floor_bps").asText(),
                row.path("min_floor_bps").asText(), row.path("max_floor_bps").asText(), row.path("position_floors").path("store_manager").asText())));
        return rows;
    }

    private List<String> versions(String project) {
        return jdbc.queryForList("SELECT floor_bps || '|' || status || '|' || is_draft FROM bar_discount_rules WHERE project_id = ?", String.class, project);
    }

    private JsonNode overview(RequestPostProcessor who) throws Exception {
        return data(mockMvc.perform(get(BASE + "/overview").with(who)));
    }

    private ResultActions postJson(RequestPostProcessor who, String path, String body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private void assertRefused(MvcResult result, int status, String code) throws Exception {
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(status);
        assertThat(read(result).path("detail_code").asText()).isEqualTo(code);
    }

    /** 预期失败的请求放在保存点里发，不把测试事务标成只能回滚；失败留痕走独立连接，不受保存点回滚影响。 */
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

    private JsonNode read(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode data(ResultActions call) throws Exception {
        MvcResult result = call.andReturn();
        assertThat(result.getResponse().getStatus()).as(result.getResponse().getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
        return read(result).path("data");
    }
}
