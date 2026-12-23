package com.complex.platform.floorplan;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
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
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EW 段第 586 条 586-R1（PGM:472「系统解析出候选区域（铺位、摊位、公共区），由人工复核候选与错误后发布到正式平面图……不可静默覆盖既有布局
 * 证据」；PGM:540「在平面图着色」）：发布前人工复核每块区域的类型，铺位、摊位必须对应到本综合体的一间铺位，一块不过整批不写。
 * prod 档，只有导入查看与导入管理两个码的员工走真实网页登录，上传、看候选、发布都走真实接口；造数随测试事务回滚。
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
class FloorPlanSpaceMappingProdHttpTests {

    private static final String PICK_SPACE = "请为铺位、摊位选定对应的铺位";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_fsm_a_" + s;
    private final String other = "prj_fsm_b_" + s;
    private final String plan = "fp_fsm_" + s;
    private RequestPostProcessor importer;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        for (String p : List.of(project, other)) {
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                    p, "平面图对应铺位综合体" + p);
        }
        jdbc.update("INSERT INTO mall_floor_plans (id, project_id, building_code, floor_no, plan_name, image_url, image_width, image_height, version_no,"
                + " status, created_at, updated_at) VALUES (?, ?, NULL, '2F', '二层平面图', 'https://example.invalid/2f.png', 1200, 800, 'v1', 'active',"
                + " now(), now())", plan, project);
        importer = new WebLoginFixture(mockMvc, jdbc).staff("u_fsm_" + s, "staff", project, null, "floor_plan.import.view", "floor_plan.import.manage");
    }

    /** 没选对应铺位的铺位区域不能发布，一块不过整批不写；没写类型的过道复核成公共区后不用选铺位。改前直接 200 落图：状态断言红。 */
    @Test
    void shopWithoutSpaceIsRejectedAndCorridorCanBeReviewedAsPublicArea() throws Exception {
        String shop = space("a", project, "shop", "2F");
        JsonNode batch = importBatch("左铺", "过道");
        Map<String, String> ids = candidates(batch);

        rejected(publish(batch, ids.values(), List.of()), 400, PICK_SPACE);
        rejected(publish(batch, ids.values(), List.of(review(ids.get("左铺"), "shop", shop))), 400, PICK_SPACE);
        assertThat(shapes()).as("整批不写").isEmpty();

        ok(publish(batch, ids.values(), List.of(review(ids.get("左铺"), "shop", shop), review(ids.get("过道"), "public_area", null))));
        assertThat(shapes()).containsExactlyInAnyOrder("左铺|shop|space|" + shop, "过道|public_area|custom|null");
        assertThat(jdbc.queryForList("SELECT label || '|' || shape_type || '|' || status || '|' || COALESCE(ref_id, '') FROM floor_plan_import_candidates"
                + " WHERE import_task_id = ?", String.class, batch.path("task").path("id").asText()))
                .containsExactlyInAnyOrder("左铺|shop|published|" + shop, "过道|public_area|published|");
    }

    /** 铺位须是本综合体的商铺或摊位；同一批两块不能对同一间；类型须在清单里。 */
    @Test
    void spaceMustBelongToThisComplexAndBeUsedOnce() throws Exception {
        String shop = space("a", project, "shop", "2F");
        String booth = space("b", project, "booth", "2F");
        String hall = space("h", project, "public_area", "2F");
        String foreign = space("f", other, "shop", "2F");
        JsonNode batch = importBatch("左铺", "右铺");
        Map<String, String> ids = candidates(batch);

        for (String wrong : List.of(foreign, hall)) {
            rejected(publish(batch, ids.values(), List.of(review(ids.get("左铺"), "shop", shop), review(ids.get("右铺"), "booth", wrong))), 400,
                    "对应的铺位只能选本平面图所在综合体的商铺或摊位");
        }
        rejected(publish(batch, ids.values(), List.of(review(ids.get("左铺"), "shop", shop), review(ids.get("右铺"), "booth", shop))), 400,
                "两块区域不能对应同一间铺位");
        rejected(publish(batch, ids.values(), List.of(review(ids.get("左铺"), "corridor", shop), review(ids.get("右铺"), "booth", booth))), 400,
                "图形类型取值无效");
        assertThat(shapes()).isEmpty();

        ok(publish(batch, ids.values(), List.of(review(ids.get("左铺"), "shop", shop), review(ids.get("右铺"), "booth", booth))));
        assertThat(shapes()).containsExactlyInAnyOrder("左铺|shop|space|" + shop, "右铺|booth|space|" + booth);
    }

    /** 已画在本图上的铺位不能再对应一次，原来那块不动；候选详情列出本综合体可选的铺位，同楼层在前，并标出已经在图上的。 */
    @Test
    void spaceAlreadyOnThePlanCannotBeMappedAgain() throws Exception {
        String shop = space("a", project, "shop", "2F");
        String upstairs = space("c", project, "shop", "1F");
        String booth = space("b", project, "booth", "2F");
        space("h", project, "public_area", "2F");
        space("f", other, "shop", "2F");
        JsonNode first = importBatch("左铺");
        assertThat(options(first)).containsExactly(shop + "|看板铺位a|2F|false", booth + "|看板铺位b|2F|false", upstairs + "|看板铺位c|1F|false");
        ok(publish(first, candidates(first).values(), List.of(review(candidates(first).get("左铺"), "shop", shop))));
        List<Map<String, Object>> before = jdbc.queryForList("SELECT * FROM floor_plan_shapes WHERE floor_plan_id = ?", plan);

        JsonNode second = importBatch("新左铺");
        assertThat(options(second)).contains(shop + "|看板铺位a|2F|true");
        rejected(publish(second, candidates(second).values(), List.of(review(candidates(second).get("新左铺"), "shop", shop))), 409,
                "这间铺位已经在图上，不能重复对应");
        assertThat(jdbc.queryForList("SELECT * FROM floor_plan_shapes WHERE floor_plan_id = ?", plan)).hasToString(before.toString());
    }

    // ---------- 夹具 ----------

    private String space(String tag, String projectId, String type, String floor) {
        String id = "sp_fsm_" + tag + "_" + s;
        jdbc.update("INSERT INTO spaces (id, space_name, space_type, floor_no, area_square_meter, polygon_points, status, project_id, created_at,"
                + " updated_at) VALUES (?, ?, ?, ?, 50, '[]'::jsonb, 'active', ?, now(), now())", id, "看板铺位" + tag, type, floor, projectId);
        return id;
    }

    /** 上传一份 SVG（每个名称一块区域，都不写类型与对应对象），返回候选详情。 */
    private JsonNode importBatch(String... labels) throws Exception {
        StringBuilder svg = new StringBuilder("<svg viewBox=\"0 0 1000 800\">");
        for (int i = 0; i < labels.length; i++) {
            int x = 100 + i * 200;
            svg.append("<polygon id=\"").append(labels[i]).append("\" points=\"").append(x).append(",80 ").append(x + 100).append(",80 ")
                    .append(x + 100).append(",240\" />");
        }
        String task = ok(send("/api/v1/floor-plans/" + plan + "/imports", Map.of("idempotency_key", key(), "source_format", "svg",
                "source_name", "二层.svg", "source_payload", svg.append("</svg>").toString()))).path("id").asText();
        return ok(mockMvc.perform(get("/api/v1/floor-plans/" + plan + "/imports/" + task + "/candidates").with(importer)).andReturn().getResponse());
    }

    private static Map<String, String> candidates(JsonNode batch) {
        Map<String, String> ids = new HashMap<>();
        batch.path("candidates").forEach(row -> ids.put(row.path("label").asText(), row.path("id").asText()));
        return ids;
    }

    private static List<String> options(JsonNode batch) {
        List<String> rows = new ArrayList<>();
        batch.path("space_options").forEach(row -> rows.add(row.path("id").asText() + "|" + row.path("space_name").asText() + "|"
                + row.path("floor_no").asText() + "|" + row.path("on_plan").asText()));
        return rows;
    }

    private static Map<String, Object> review(String candidate, String type, String space) {
        Map<String, Object> row = new HashMap<>();
        row.put("candidate_id", candidate);
        row.put("shape_type", type);
        row.put("space_id", space);
        return row;
    }

    private MockHttpServletResponse publish(JsonNode batch, Iterable<String> candidateIds, List<Map<String, Object>> reviews) throws Exception {
        return send("/api/v1/floor-plans/" + plan + "/imports/" + batch.path("task").path("id").asText() + "/publish", Map.of("idempotency_key", key(),
                "candidate_ids", candidateIds, "candidate_reviews", reviews));
    }

    private List<String> shapes() {
        return jdbc.queryForList("SELECT label || '|' || shape_type || '|' || ref_type || '|' || COALESCE(ref_id, 'null') FROM floor_plan_shapes"
                + " WHERE floor_plan_id = ?", String.class, plan);
    }

    private String key() {
        return "fsm-" + s + "-" + (++seq);
    }

    private MockHttpServletResponse send(String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post(path).with(importer).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andReturn().getResponse();
    }

    private JsonNode ok(MockHttpServletResponse response) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(200);
        return json.readTree(text).path("data");
    }

    private void rejected(MockHttpServletResponse response, int status, String message) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(status);
        assertThat(json.readTree(text).path("message").asText()).isEqualTo(message);
    }
}
