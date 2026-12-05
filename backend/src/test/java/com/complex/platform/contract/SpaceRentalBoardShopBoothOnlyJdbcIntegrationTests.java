package com.complex.platform.contract;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.AccessUser;
import com.complex.platform.access.RoleRecord;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DB 段 438-R1、441-R1 铺位看板与合同工作台平面图的数据源（BSM:1354「铺位看板：铺位租赁状态分空置、洽谈中、已租、即将到期、
 * 已退租、不可租」；PGM:540「铺位租赁状态……在平面图着色」；BSM:1829「铺位出租率＝已租铺位面积 ÷ 本项目拥有的铺位总面积」）：
 * 只出商铺与摊位（楼栋、楼层、区域、公共区域、车位等其他空间不列）；整项目全量返回，不设 1000 行上限。
 *
 * <p>真库、真实 HTTP（蛇形键、平台管理员后台网页请求），随测试事务回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class SpaceRentalBoardShopBoothOnlyJdbcIntegrationTests {

    @Autowired private AccessRepository accessRepository;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private MockMvc mockMvc;

    private String suffix;
    private String projectId;

    @BeforeEach
    void seed() {
        suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        projectId = "prj_db438_" + suffix;
    }

    /** 空间类型字典八种各建一个，看板只出商铺与摊位两行。 */
    @Test
    void boardListsOnlyShopsAndBooths() throws Exception {
        String shop = null;
        String booth = null;
        for (String type : List.of("building", "floor", "zone", "shop", "public_area", "parking", "booth", "other")) {
            String id = space(type);
            if ("shop".equals(type)) shop = id;
            if ("booth".equals(type)) booth = id;
        }
        String body = board();
        List<String> ids = JsonPath.read(body, "$.data[*].space_id");
        List<String> types = JsonPath.read(body, "$.data[*].space_type");
        assertThat(ids).containsExactlyInAnyOrder(shop, booth);
        assertThat(types).containsOnly("shop", "booth");
    }

    /** 一个项目 1001 个摊位，看板整项目全量返回（出租率分母不少算）。 */
    @Test
    void boardReturnsWholeProjectBeyondThousandRows() throws Exception {
        String prefix = "sp_db441_" + suffix + "_";
        jdbcTemplate.update("INSERT INTO spaces (id, space_name, space_type, floor_no, area_square_meter, polygon_points, status, "
                + "project_id, created_at, updated_at) SELECT ? || lpad(g::text, 4, '0'), '上限回归摊位' || g, 'booth', '1F', 1, "
                + "'[]'::jsonb, 'active', ?, now(), now() FROM generate_series(1, 1001) g", prefix, projectId);
        List<String> ids = JsonPath.read(board(), "$.data[*].space_id");
        assertThat(ids).hasSize(1001);
        // 第 441 条起按综合体名称、楼层、铺位名称排：这里项目没有 projects 行（project_name 为空）只有一组，楼层同为 1F；
        // 名称「上限回归摊位」||g 没补零，前缀相同、按数字字符逐个比，最大的是「上限回归摊位999」。
        assertThat(ids.getLast()).isEqualTo(prefix + "0999");
    }

    /**
     * 第 441 条 J441-04、J441-05（第十八批裁决 103 推出项「先按综合体分开并标出综合体名称，每个综合体内按楼层、铺位名称排」）：
     * 平台管理员不带项目一条 SQL 取全平台，先按综合体名称、再按楼层、铺位名称排，每行带综合体名称。
     */
    @Test
    void boardOrdersByComplexNameFloorAndSpaceNameForPlatformAdmin() throws Exception {
        List<String> expected = seedTwoComplexes();
        String body = boardAll(platformAdmin());
        List<String> ids = JsonPath.read(body, "$.data[*].space_id");
        assertThat(ids.stream().filter(expected::contains).toList()).containsExactlyElementsOf(expected);
        List<String> first = JsonPath.read(body, "$.data[?(@.space_id=='" + expected.getFirst() + "')].project_name");
        List<String> last = JsonPath.read(body, "$.data[?(@.space_id=='" + expected.getLast() + "')].project_name");
        assertThat(first).containsExactly("441排序A" + suffix);
        assertThat(last).containsExactly("441排序B" + suffix);
    }

    /** 同上，逐个勾了两个综合体的员工走「可触及项目一次取」那条路径，排法相同。 */
    @Test
    void boardOrdersSameWayForStaffTickingSeveralComplexes() throws Exception {
        List<String> expected = seedTwoComplexes();
        String projA = "prj_db441_a_" + suffix;
        String roleId = "role_db441_" + suffix;
        accessRepository.createRole(new RoleRecord(roleId, "铺位看板排序回归角色" + System.nanoTime(), null, "project", "active",
                Instant.now(), List.of("contract.draft.manage"), null, false, List.of(projA, "prj_db441_b_" + suffix)));
        String userId = "usr_db441_" + suffix;
        accessRepository.createUser(new AccessUser(userId, userId, "staff", projA, null, "active", Instant.now()));
        accessRepository.assignUserRole(userId, roleId);
        AccessActor actor = new AccessActor(userId, userId, "staff", projA, null, "active");
        String body = boardAll(request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        });
        List<String> ids = JsonPath.read(body, "$.data[*].space_id");
        assertThat(ids).containsExactlyElementsOf(expected);
        List<String> first = JsonPath.read(body, "$.data[?(@.space_id=='" + expected.getFirst() + "')].project_name");
        assertThat(first).containsExactly("441排序A" + suffix);
    }

    /** 两个综合体，名称次序与编号次序相反（a 叫「441排序B…」、b 叫「441排序A…」）；返回期望顺序 sp3, sp2, sp1, sp0。 */
    private List<String> seedTwoComplexes() {
        String projA = "prj_db441_a_" + suffix;
        String projB = "prj_db441_b_" + suffix;
        for (String[] p : List.of(new String[] {projA, "441排序B"}, new String[] {projB, "441排序A"})) {
            jdbcTemplate.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) "
                    + "VALUES (?, 'complex', ?, 'active', now(), now())", p[0], p[1] + suffix);
        }
        String[][] shops = {{"0", projA, "1F", "A000"}, {"1", projB, "2F", "A100"}, {"2", projB, "1F", "A102"}, {"3", projB, "1F", "A101"}};
        for (String[] s : shops) {
            jdbcTemplate.update("INSERT INTO spaces (id, space_name, space_type, floor_no, area_square_meter, polygon_points, status, "
                    + "project_id, created_at, updated_at) VALUES (?, ?, 'shop', ?, ?, '[]'::jsonb, 'active', ?, now(), now())",
                    "sp_db441_" + s[0] + "_" + suffix, s[3], s[2], new BigDecimal("10"), s[1]);
        }
        return List.of("sp_db441_3_" + suffix, "sp_db441_2_" + suffix, "sp_db441_1_" + suffix, "sp_db441_0_" + suffix);
    }

    private String board() throws Exception {
        return mockMvc.perform(get("/api/v1/contracts/space-rental-status").param("project_id", projectId).with(platformAdmin()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    /** 不带项目（与租赁状态看板、合同工作台平面图的实际调用一致）。 */
    private String boardAll(RequestPostProcessor session) throws Exception {
        return mockMvc.perform(get("/api/v1/contracts/space-rental-status").with(session))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private String space(String type) {
        String id = "sp_db438_" + type + "_" + suffix;
        jdbcTemplate.update("INSERT INTO spaces (id, space_name, space_type, floor_no, area_square_meter, polygon_points, status, "
                + "project_id, created_at, updated_at) VALUES (?, ?, ?, '1F', ?, '[]'::jsonb, 'active', ?, now(), now())",
                id, "类型回归空间" + type, type, new BigDecimal("10"), projectId);
        return id;
    }

    /** 平台管理员（持 contract.draft.manage），后台网页真实请求形状（X-Terminal-Type: web）。 */
    private RequestPostProcessor platformAdmin() {
        String userId = "usr_db438_" + suffix;
        String roleId = "role_db438_" + suffix;
        jdbcTemplate.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'platform_admin', 'org_1', NULL, 'active', now())", userId, "u_db438_" + suffix);
        jdbcTemplate.update("INSERT INTO roles (id, role_name, created_at) VALUES (?, ?, now())", roleId,
                "铺位看板类型回归角色" + System.nanoTime());
        jdbcTemplate.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'contract.draft.manage')", roleId);
        jdbcTemplate.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", userId, roleId);
        AccessActor actor = new AccessActor(userId, "u_db438_" + suffix, "platform_admin", "org_1", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }
}
