package com.complex.platform.floorplan;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EW 段第 586 条 586-R2（PGM:540「铺位租赁状态随意向与合同自动联动并在平面图着色（洽谈中、已租、即将到期等）」；PGM:472）：看铺位看板的人
 * （contract.draft.manage）能取到自己可触及综合体的平面图与图上对应到铺位的区域；同综合体同楼栋同楼层取最近新建、且已经画上铺位的那张。
 * prod 档，账号走真实网页登录；造数随测试事务回滚。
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
class SpaceFloorPlanBoardProdHttpTests {

    private static final String BOARDS = "/api/v1/floor-plans/space-boards";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_sfb_a_" + s;
    private final String other = "prj_sfb_b_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor viewer;

    @BeforeEach
    void seed() throws Exception {
        for (String p : List.of(project, other)) {
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                    p, "铺位平面图综合体" + p);
        }
        web = new WebLoginFixture(mockMvc, jdbc);
        viewer = web.staff("u_sfb_" + s, "staff", project, null, "contract.draft.manage");
    }

    /** 两栋同为 1F 各出一张；别的综合体不出；公共区、停用的区域、停用的图不出；每张带底图与楼栋楼层。改前没有这个接口：第一处状态断言红。 */
    @Test
    void onlyMappedShapesOfActivePlansInReachableProjects() throws Exception {
        String east = plan("east", project, "东栋", "1F", "active", 60);
        shape(east, "shop", space("e1", project, "shop", "1F"), "active");
        shape(east, "public_area", space("hall", project, "public_area", "1F"), "active");
        shape(east, "shop", space("e2", project, "shop", "1F"), "inactive");
        shape(plan("west", project, "西栋", "1F", "active", 50), "booth", space("w1", project, "booth", "1F"), "active");
        shape(plan("off", project, "东栋", "3F", "inactive", 40), "shop", space("t1", project, "shop", "3F"), "active");
        shape(plan("b", other, null, "1F", "active", 30), "shop", space("b1", other, "shop", "1F"), "active");

        JsonNode boards = data(viewer, BOARDS);
        assertThat(summary(boards)).containsExactly(id("fp", "east") + "→" + id("sp", "e1"), id("fp", "west") + "→" + id("sp", "w1"));
        JsonNode board = boards.get(0);
        assertThat(board.fieldNames()).toIterable().containsExactlyInAnyOrder("floor_plan_id", "project_id", "building_code", "floor_no", "plan_name",
                "image_url", "image_width", "image_height", "shapes");
        assertThat(board.path("project_id").asText()).isEqualTo(project);
        assertThat(board.path("building_code").asText()).isEqualTo("东栋");
        assertThat(board.path("floor_no").asText()).isEqualTo("1F");
        assertThat(board.path("plan_name").asText()).isEqualTo("平面图east");
        assertThat(board.path("image_url").asText()).isEqualTo("https://example.invalid/east.png");
        assertThat(board.path("image_width").asInt()).isEqualTo(1200);
        assertThat(board.path("image_height").asInt()).isEqualTo(800);
        JsonNode shape = board.path("shapes").get(0);
        assertThat(shape.fieldNames()).toIterable().containsExactlyInAnyOrder("space_id", "polygon_points");
        assertThat(shape.path("polygon_points")).hasSize(4);
    }

    /** 新建一张还没画铺位的图不顶替旧图，画上铺位（发布）后才切换。 */
    @Test
    void newPlanTakesOverOnlyAfterItHasMappedShapes() throws Exception {
        String shop = space("e1", project, "shop", "1F");
        shape(plan("old", project, null, "1F", "active", 60), "shop", shop, "active");
        String fresh = plan("new", project, null, "1F", "active", 5);
        assertThat(summary(data(viewer, BOARDS))).as("新图还没画铺位").containsExactly(id("fp", "old") + "→" + shop);

        shape(fresh, "shop", shop, "active");
        assertThat(summary(data(viewer, BOARDS))).as("新图画上铺位").containsExactly(id("fp", "new") + "→" + shop);
    }

    /** 同一间铺位画在两张选中的图上，只留在较新建的那张。 */
    @Test
    void spaceDrawnOnTwoPlansAppearsOnceOnTheNewerPlan() throws Exception {
        String corner = space("c1", project, "shop", "1F");
        String plain = space("c2", project, "shop", "1F");
        String first = plan("f1", project, null, "1F", "active", 60);
        shape(first, "shop", corner, "active");
        shape(first, "shop", plain, "active");
        shape(plan("f2", project, null, "2F", "active", 30), "shop", corner, "active");
        assertThat(summary(data(viewer, BOARDS))).containsExactly(id("fp", "f1") + "→" + plain, id("fp", "f2") + "→" + corner);
    }

    /** 看板数据每行带铺位自己的楼层（画不进图的铺位按它归组）。改前没有 floor_no：断言红。 */
    @Test
    void rentalStatusRowsCarryFloorNo() throws Exception {
        String shop = space("fl", project, "shop", "B1");
        JsonNode rows = data(viewer, "/api/v1/contracts/space-rental-status");
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).path("space_id").asText()).isEqualTo(shop);
        assertThat(rows.get(0).path("floor_no").asText()).isEqualTo("B1");
    }

    /** 只有 floor_plan.view 的账号看不了铺位看板的平面图；最高权限两个综合体都看得到。 */
    @Test
    void needsContractDraftPermissionAndMasterSeesEverything() throws Exception {
        String a = space("ma", project, "shop", "1F");
        String b = space("mb", other, "shop", "1F");
        shape(plan("ma", project, null, "1F", "active", 60), "shop", a, "active");
        shape(plan("mb", other, null, "1F", "active", 60), "shop", b, "active");
        assertThat(call(web.staff("u_sfb_no_" + s, "staff", project, null, "floor_plan.view"), BOARDS).getStatus()).isEqualTo(403);
        assertThat(summary(data(web.master(), BOARDS))).contains(id("fp", "ma") + "→" + a, id("fp", "mb") + "→" + b);
    }

    // ---------- 夹具 ----------

    private String id(String prefix, String tag) {
        return prefix + "_sfb_" + tag + "_" + s;
    }

    private String space(String tag, String projectId, String type, String floor) {
        jdbc.update("INSERT INTO spaces (id, space_name, space_type, floor_no, area_square_meter, polygon_points, status, project_id, created_at,"
                + " updated_at) VALUES (?, ?, ?, ?, 50, '[]'::jsonb, 'active', ?, now(), now())", id("sp", tag), "看板铺位" + tag, type, floor, projectId);
        return id("sp", tag);
    }

    private String plan(String tag, String projectId, String building, String floor, String status, int minutesAgo) {
        jdbc.update("INSERT INTO mall_floor_plans (id, project_id, building_code, floor_no, plan_name, image_url, image_width, image_height, version_no,"
                + " status, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, 1200, 800, 'v1', ?, now() - make_interval(mins => ?), now())",
                id("fp", tag), projectId, building, floor, "平面图" + tag, "https://example.invalid/" + tag + ".png", status, minutesAgo);
        return id("fp", tag);
    }

    private void shape(String plan, String type, String space, String status) {
        jdbc.update("INSERT INTO floor_plan_shapes (id, floor_plan_id, shape_type, ref_type, ref_id, label, polygon_points, z_index, status, created_at,"
                + " updated_at) VALUES (?, ?, ?, 'space', ?, ?, '[{\"x\":0.1,\"y\":0.1},{\"x\":0.3,\"y\":0.1},{\"x\":0.3,\"y\":0.3},{\"x\":0.1,\"y\":0.3}]'::jsonb,"
                + " 1, ?, now(), now())", "fps_" + System.nanoTime(), plan, type, space, "区域" + space, status);
    }

    /** 逐张图逐个区域写成「图→铺位」。 */
    private static List<String> summary(JsonNode boards) {
        List<String> rows = new ArrayList<>();
        for (JsonNode board : boards) {
            for (JsonNode shape : board.path("shapes")) {
                rows.add(board.path("floor_plan_id").asText() + "→" + shape.path("space_id").asText());
            }
        }
        return rows;
    }

    private MockHttpServletResponse call(RequestPostProcessor who, String path) throws Exception {
        return mockMvc.perform(get(path).with(who)).andReturn().getResponse();
    }

    private JsonNode data(RequestPostProcessor who, String path) throws Exception {
        MockHttpServletResponse response = call(who, path);
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as("%s → %s", path, text).isEqualTo(200);
        return json.readTree(text).path("data");
    }
}
