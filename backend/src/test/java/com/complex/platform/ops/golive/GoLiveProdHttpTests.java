package com.complex.platform.ops.golive;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1058 条 1058-R1（BSM:1970「上线前必须指定的工作」；规矩 110）：名单、人工填写、不适用、自动核对的样板项与最高权限本人确认上线，走真实登录与真实接口。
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
class GoLiveProdHttpTests {

    private static final String BASE = "/api/v1/ops/go-live";
    private static final int ITEMS = 45;
    private static final String VIEW = "ops.production_readiness.view";
    private static final String MANAGE = "ops.production_readiness.manage";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "b200_prj_" + s;
    private final String other = "b200_oth_" + s;
    private final String company = "b200_com_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor keeper;
    private RequestPostProcessor master;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        for (String id : List.of(project, other)) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                    id, "上线流程综合体" + id.substring(9));
        }
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at)"
                + " VALUES(?,'长沙项目公司','project_company','active',now(),now())", company);
        jdbc.update("INSERT INTO business_entity_projects(business_entity_id,project_id) VALUES(?,?)", company, project);
        web = new WebLoginFixture(mvc, jdbc);
        keeper = web.staff("b200_kep_" + s, "staff", project, null, VIEW, MANAGE, "evidence.attachment.create", "evidence.timeline.view");
        master = web.master();
    }

    /** 名单 45 项、六类照 BSM:1970 的先后；没填的人工项都算没完成。 */
    @Test
    void listsEveryItemInTheSixCategories() throws Exception {
        JsonNode view = view(keeper);

        assertThat(view.path("items")).hasSize(ITEMS);
        assertThat(view.path("confirmation").isNull()).isTrue();
        Set<String> categories = new LinkedHashSet<>();
        List<String> manual = new ArrayList<>();
        int remaining = 0;
        for (JsonNode item : view.path("items")) {
            categories.add(item.path("category").asText());
            assertThat(item.path("missing").isEmpty()).as(item.toString()).isEqualTo(!"missing".equals(item.path("status").asText()));
            remaining += "missing".equals(item.path("status").asText()) ? 1 : 0;
            if ("manual".equals(item.path("mode").asText())) {
                manual.add(item.path("key").asText());
                assertThat(item.path("status").asText()).as("没填的人工项：" + item).isEqualTo("missing");
            }
            assertThat(item.path("fill_where").asText()).as(item.toString()).isNotBlank();
            assertThat(item.path("fill_owner").asText()).as(item.toString()).isNotBlank();
        }
        assertThat(categories).containsExactly("人员与权限", "卖票与会员", "收款与退款", "门店与现场", "月底结账与发薪", "对外接入与安装");
        assertThat(manual).containsExactly("shop_owners", "project_owner", "master_key_keeper", "payment_channels", "sms_voice", "server_domain_cert",
                "app_release", "backup_drill");
        assertThat(view.path("remaining_count").asInt()).isEqualTo(remaining);
        assertThat(events("go_live.viewed", "success")).isEqualTo(1);
    }

    /** 没有查看、填写权限的 403；别的综合体够不着；综合体不存在 404。 */
    @Test
    void onlyStaffWithinReachMayViewOrFill() throws Exception {
        RequestPostProcessor viewer = web.staff("b200_vie_" + s, "staff", project, null, VIEW);
        RequestPostProcessor nobody = web.staff("b200_nob_" + s, "staff", project, null, "ticket.product.view");
        RequestPostProcessor outsider = web.staff("b200_out_" + s, "staff", other, null, VIEW, MANAGE);

        assertThat(view(viewer).path("project_id").asText()).isEqualTo(project);
        refused(403, "PERMISSION_DENIED", get(BASE).param("project_id", project), nobody);
        refused(403, "CROSS_PROJECT_FORBIDDEN", get(BASE).param("project_id", project), outsider);
        refused(404, "PROJECT_NOT_FOUND", get(BASE).param("project_id", "b200_none_" + s), master);
        refused(403, "PERMISSION_DENIED", fill("project_owner", notApplicable("本综合体用不到")), viewer);
        refused(403, "CROSS_PROJECT_FORBIDDEN", fill("project_owner", notApplicable("本综合体用不到")), outsider);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM go_live_entries WHERE project_id = ?", Integer.class, project)).isZero();
    }

    /** 整页写着别家店、别家员工和各公司的情况，填的也是全综合体的事：商户账号、外包账号给了权限码也看不到、填不了，凭证同（PGM:528、681）。 */
    @Test
    void merchantAndOutsourcedAccountsAreKeptOut() throws Exception {
        String evidence = upload(keeper);
        String shop = "b200_shp_" + s;
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at) VALUES(?,?,'bar',?,'active',now(),now())",
                shop, "上线流程酒吧" + s, project);
        String[] codes = {VIEW, MANAGE, "evidence.attachment.create", "evidence.timeline.view"};
        for (RequestPostProcessor who : List.of(web.staff("b200_own_" + s, "staff", project, shop, codes),
                web.staff("b200_ven_" + s, "outsourced_vendor", project, null, codes))) {
            refused(403, "PLATFORM_SCOPE_REQUIRED", get(BASE).param("project_id", project), who);
            refused(403, "PLATFORM_SCOPE_REQUIRED", fill("parking_rates", notApplicable("本综合体用不到")), who);
            refused(403, "PLATFORM_SCOPE_REQUIRED", get("/api/v1/evidence/attachments/" + evidence + "/file"), who);
            assertThat(json.readTree(uploading(who).getContentAsByteArray()).path("detail_code").asText()).isEqualTo("PLATFORM_SCOPE_REQUIRED");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM go_live_entries WHERE project_id = ?", Integer.class, project)).isZero();
    }

    /** 人工项结果和凭证两样都要；填完记谁、什么时间，凭证能打开；自动项不许人工填成已完成。 */
    @Test
    void manualItemNeedsResultAndEvidence() throws Exception {
        String evidence = upload(keeper);
        for (Map<String, Object> bad : List.of(
                Map.<String, Object>of("action", "fill", "evidence_attachment_ids", List.of(evidence)),
                Map.<String, Object>of("action", "fill", "result", " ", "evidence_attachment_ids", List.of(evidence)),
                Map.<String, Object>of("action", "fill", "result", "保管人王五"),
                Map.<String, Object>of("action", "fill", "result", "保管人王五", "evidence_attachment_ids", List.of()),
                Map.<String, Object>of("action", "done", "result", "保管人王五", "evidence_attachment_ids", List.of(evidence)))) {
            refused(400, "VALIDATION_FAILED", fill("master_key_keeper", bad), keeper);
        }
        refused(400, "EVIDENCE_ATTACHMENT_NOT_FOUND", fill("master_key_keeper", result("保管人王五", "att_none")), keeper);
        refused(400, "GO_LIVE_ITEM_AUTO_CHECKED", fill("company_profiles", result("已经填好", evidence)), keeper);
        refused(404, "GO_LIVE_ITEM_NOT_FOUND", fill("no_such_item", result("已经填好", evidence)), keeper);
        JsonNode before = view(keeper);
        assertThat(texts(item(before, "master_key_keeper").path("missing"))).containsExactly("写明 U 盘的保管人");

        JsonNode saved = ok(fill("master_key_keeper", result("保管人王五", evidence)), keeper);
        assertThat(saved.path("item_key").asText()).isEqualTo("master_key_keeper");
        JsonNode view = view(keeper);
        JsonNode item = item(view, "master_key_keeper");
        assertThat(item.path("status").asText()).isEqualTo("done");
        assertThat(item.path("missing")).isEmpty();
        assertThat(item.path("result").asText()).isEqualTo("保管人王五");
        assertThat(item.at("/evidence_attachment_ids/0").asText()).isEqualTo(evidence);
        assertThat(item.path("filled_by").asText()).isEqualTo("b200_kep_" + s);
        assertThat(item.path("filled_at").isNull()).isFalse();
        assertThat(view.path("remaining_count").asInt()).isEqualTo(before.path("remaining_count").asInt() - 1);
        assertThat(jdbc.queryForObject("SELECT metadata->>'item_name' || '/' || (metadata->>'result') FROM audit_events"
                + " WHERE event_name = 'go_live.item_filled' AND event_result = 'success' AND business_id = ?", String.class, project))
                .isEqualTo("最高权限授权 U 盘的保管人/保管人王五");
        assertThat(events("go_live.item_change_failed", "failure")).isEqualTo(8);

        String file = "/api/v1/evidence/attachments/" + evidence + "/file";
        assertThat(send(get(file), keeper).getStatus()).isEqualTo(200);
        assertThat(send(get(file), master).getStatus()).isEqualTo(200);
        refused(403, "CROSS_PROJECT_FORBIDDEN", get(file), web.staff("b200_fil_" + s, "staff", other, null, VIEW, "evidence.timeline.view"));
    }

    /** 任一项写明原因可标不适用，也能撤回；没写原因、没标过就撤回都不行。 */
    @Test
    void notApplicableNeedsReasonAndCanBeWithdrawn() throws Exception {
        refused(400, "VALIDATION_FAILED", fill("parking_rates", Map.of("action", "not_applicable")), keeper);
        refused(400, "VALIDATION_FAILED", fill("parking_rates", notApplicable("  ")), keeper);
        refused(409, "GO_LIVE_NOT_MARKED", fill("parking_rates", Map.of("action", "withdraw")), keeper);

        ok(fill("parking_rates", notApplicable("本综合体没有停车场")), keeper);
        JsonNode marked = item(view(keeper), "parking_rates");
        assertThat(marked.path("status").asText()).isEqualTo("not_applicable");
        assertThat(marked.path("not_applicable_reason").asText()).isEqualTo("本综合体没有停车场");
        assertThat(marked.path("missing")).isEmpty();

        ok(fill("parking_rates", Map.of("action", "withdraw")), keeper);
        JsonNode withdrawn = item(view(keeper), "parking_rates");
        assertThat(withdrawn.path("status").asText()).isEqualTo("missing");
        assertThat(withdrawn.path("not_applicable_reason").isNull()).isTrue();
        assertThat(withdrawn.path("filled_by").isNull()).isTrue();
        assertThat(events("go_live.item_marked_not_applicable", "success")).isEqualTo(1);
        assertThat(events("go_live.item_not_applicable_withdrawn", "success")).isEqualTo(1);
    }

    /** 样板自动项：出厂占位名、缺信用代码等都报公司名；按后台改公司资料的入口补齐后变完成。 */
    @Test
    void companyProfilesTurnDoneOnceTheRealProfileIsFilled() throws Exception {
        JsonNode before = item(view(keeper), "company_profiles");
        assertThat(texts(before.path("missing"))).containsExactly("「长沙项目公司」还是出厂占位名，要改成营业执照上的名称",
                "「长沙项目公司」没填统一社会信用代码、法定代表人、收款账户");

        profile("上线流程文旅公司" + s, "");
        assertThat(texts(item(view(keeper), "company_profiles").path("missing"))).containsExactly("「上线流程文旅公司" + s + "」没填收款账户");

        profile("上线流程文旅公司" + s, "对公账户登记号1");
        assertThat(item(view(keeper), "company_profiles").path("status").asText()).isEqualTo("done");
    }

    /** 差一项 409 列出名称；只有最高权限本人能确认；齐了落确认与整份名单快照，再点返回同一条。 */
    @Test
    void onlyMasterConfirmsAndOnlyWhenEverythingIsSettled() throws Exception {
        String evidence = upload(keeper);
        List<String> autoKeys = new ArrayList<>();
        for (JsonNode item : view(keeper).path("items")) {
            String key = item.path("key").asText();
            if ("manual".equals(item.path("mode").asText())) {
                ok(fill(key, result("已指定，见凭证", evidence)), keeper);
            } else {
                autoKeys.add(key);
            }
        }
        for (String key : autoKeys.subList(1, autoKeys.size())) {
            ok(fill(key, notApplicable("本综合体用不到")), keeper);
        }
        assertThat(autoKeys.getFirst()).isEqualTo("company_profiles");

        refused(403, "MASTER_AUTHORITY_REQUIRED", confirm(), keeper);
        MockHttpServletResponse missing = refused(409, "GO_LIVE_ITEMS_MISSING", confirm(), master);
        assertThat(json.readTree(missing.getContentAsString(StandardCharsets.UTF_8)).path("message").asText())
                .isEqualTo("还差 1 项，不能确认上线：综合体和各公司的正式资料");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM go_live_confirmations WHERE project_id = ?", Integer.class, project)).isZero();

        profile("上线流程文旅公司" + s, "对公账户登记号1");
        JsonNode confirmed = ok(confirm(), master);
        assertThat(confirmed.path("confirmed_by_name").asText()).isEqualTo("最高权限");
        assertThat(jdbc.queryForObject("SELECT jsonb_array_length(items_snapshot) FROM go_live_confirmations WHERE project_id = ?", Integer.class,
                project)).isEqualTo(ITEMS);
        assertThat(jdbc.queryForObject("SELECT items_snapshot->0->>'status' FROM go_live_confirmations WHERE project_id = ?", String.class,
                project)).isEqualTo("done");

        // 确认后配置又变了：确认不失效，页面照旧显示当前状态
        ok(fill("parking_rates", Map.of("action", "withdraw")), keeper);
        assertThat(ok(confirm(), master)).as("再点返回同一条").isEqualTo(confirmed);
        JsonNode after = view(keeper);
        assertThat(after.path("remaining_count").asInt()).isEqualTo(1);
        assertThat(after.path("confirmation")).isEqualTo(confirmed);
        assertThat(events("go_live.confirmed", "success")).isEqualTo(1);
        assertThat(events("go_live.confirm_failed", "failure")).isEqualTo(2);
    }

    // ---------- helpers ----------

    private JsonNode view(RequestPostProcessor who) throws Exception {
        return ok(get(BASE).param("project_id", project), who);
    }

    private static JsonNode item(JsonNode view, String key) {
        for (JsonNode item : view.path("items")) {
            if (key.equals(item.path("key").asText())) {
                return item;
            }
        }
        throw new AssertionError("名单里没有 " + key);
    }

    private static List<String> texts(JsonNode array) {
        List<String> texts = new ArrayList<>();
        array.forEach(node -> texts.add(node.asText()));
        return texts;
    }

    private static Map<String, Object> result(String text, String evidence) {
        return Map.of("action", "fill", "result", text, "evidence_attachment_ids", List.of(evidence));
    }

    private static Map<String, Object> notApplicable(String reason) {
        return Map.of("action", "not_applicable", "not_applicable_reason", reason);
    }

    private MockHttpServletRequestBuilder fill(String key, Map<String, Object> body) throws Exception {
        return withBody(put(BASE + "/items/" + key), body);
    }

    private MockHttpServletRequestBuilder confirm() throws Exception {
        return withBody(post(BASE + "/confirm"), Map.of());
    }

    private MockHttpServletRequestBuilder withBody(MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        Map<String, Object> full = new HashMap<>(body);
        full.put("project_id", project);
        full.put("idempotency_key", "b200-golive-" + s + "-" + ++seq);
        return request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(full));
    }

    /** 后台「组织与商户档案」改公司资料的接口。 */
    private void profile(String name, String account) throws Exception {
        MockHttpServletRequestBuilder request = put("/api/v1/platform/business-entities/" + company).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("idempotency_key", "b200-company-" + s + "-" + ++seq, "reason", "按营业执照补正式资料",
                        "entity_name", name, "unified_social_credit_code", "91430100TEST" + s.substring(s.length() - 6),
                        "legal_representative", "王五", "bank_account_ref", account)));
        ok(request, master);
    }

    private MockHttpServletResponse uploading(RequestPostProcessor who) throws Exception {
        return mvc.perform(multipart("/api/v1/evidence/attachments/upload")
                .file(new MockMultipartFile("file", "凭证.png", "image/png", new byte[] {1, 2, 3}))
                .param("business_type", "go_live_entry").param("business_id", project).with(who)).andReturn().getResponse();
    }

    private String upload(RequestPostProcessor who) throws Exception {
        MockHttpServletResponse uploaded = uploading(who);
        String body = uploaded.getContentAsString(StandardCharsets.UTF_8);
        assertThat(uploaded.getStatus()).as("不挂商户的员工能传上线流程凭证：" + body).isEqualTo(200);
        return json.readTree(body).at("/data/id").asText();
    }

    private int events(String event, String outcome) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = ? AND event_result = ? AND business_id = ?",
                Integer.class, event, outcome, project);
    }

    private JsonNode ok(MockHttpServletRequestBuilder request, RequestPostProcessor who) throws Exception {
        MockHttpServletResponse response = send(request, who);
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(200);
        return json.readTree(body).path("data");
    }

    private MockHttpServletResponse refused(int status, String code, MockHttpServletRequestBuilder request, RequestPostProcessor who)
            throws Exception {
        MockHttpServletResponse response = send(request, who);
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(status);
        assertThat(json.readTree(body).path("detail_code").asText()).as(body).isEqualTo(code);
        return response;
    }

    private MockHttpServletResponse send(MockHttpServletRequestBuilder request, RequestPostProcessor who) throws Exception {
        return mvc.perform(request.with(who)).andReturn().getResponse();
    }
}
