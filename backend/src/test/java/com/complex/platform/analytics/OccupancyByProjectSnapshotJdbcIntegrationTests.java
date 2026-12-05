package com.complex.platform.analytics;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.AccessUser;
import com.complex.platform.access.RoleRecord;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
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
 * 第十八批 DB 段 439-R1（BSM:1829「铺位出租率＝已租铺位面积 ÷ 本项目拥有的铺位总面积……车位出租率单独列」；PGM:448「只逐个勾选了项目的人，
 * 只能分别查看被选中项目各自的数据。」；裁决 M737-iter1「汇总按项目拆分登记给 M287，审到它时做。」）：
 * 出租类指标按真实项目写项目段（segment_type=project、segment_id=项目编号），平台段＝各项目之和。
 *
 * <p>真库、真实 HTTP（蛇形键、后台网页请求），随测试事务回滚。P1：商铺 100㎡ 已租、商铺 100㎡ 空置、一个车位绑生效合同；
 * P2：商铺 200㎡ 空置。共享库里有别的铺位：平台段取刷新前后的差值。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class OccupancyByProjectSnapshotJdbcIntegrationTests {

    @Autowired private AccessRepository accessRepository;
    @Autowired private AnalyticsRepository analyticsRepository;
    @Autowired private BusinessDayResolver businessDayResolver;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private MockMvc mockMvc;

    private final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String projectOne = "prj_db439a_" + suffix;
    private final String projectTwo = "prj_db439b_" + suffix;
    private final LocalDate today = LocalDate.now(LocalZone.ID);

    @BeforeEach
    void createProjects() {
        for (String projectId : List.of(projectOne, projectTwo)) {
            jdbcTemplate.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) "
                    + "VALUES (?, 'complex', ?, 'active', now(), now())", projectId, "按项目出租率回归 " + projectId);
        }
    }

    @Test
    void occupancySnapshotsSplitByRealProject() throws Exception {
        DashboardAggregationJob job = new DashboardAggregationJob(analyticsRepository, businessDayResolver, false);
        RequestPostProcessor admin = account("admin", "platform_admin", "org_1", role("admin", List.of()));
        job.refreshSnapshots(today);
        BigDecimal totalBefore = value(snapshots(admin), "occupancy.total_area", "platform", null);

        String let = space("p1_let", projectOne, "shop", "100");
        contract("p1_let", let, projectOne);
        space("p1_vacant", projectOne, "shop", "100");
        String parking = space("p1_parking", projectOne, "parking", "12");
        contract("p1_parking", parking, projectOne);
        space("p2_vacant", projectTwo, "shop", "200");
        job.refreshSnapshots(today);

        List<Map<String, Object>> rows = snapshots(admin);
        assertThat(value(rows, "occupancy.rate", "project", projectOne)).as("P1 项目段出租率").isNotNull().isEqualByComparingTo("0.5");
        assertThat(value(rows, "occupancy.rate", "project", projectTwo)).as("P2 项目段出租率").isNotNull().isEqualByComparingTo("0");
        assertThat(value(rows, "occupancy.total_area", "project", projectOne)).isEqualByComparingTo("200");
        assertThat(value(rows, "occupancy.total_area", "project", projectTwo)).isEqualByComparingTo("200");
        assertThat(value(rows, "occupancy.vacant_area", "project", projectTwo)).isEqualByComparingTo("200");
        assertThat(value(rows, "occupancy.parking_rate", "project", projectOne)).isEqualByComparingTo("1");
        assertThat(value(rows, "occupancy.total_area", "platform", null).subtract(totalBefore)).isEqualByComparingTo("400");

        // 只逐个勾选了 P1 的人（归属 P2、角色只勾 P1）：只见 P1 的项目段，不见 P2 与平台段。
        RequestPostProcessor tickedOne = account("ticked", "staff", projectTwo, role("ticked", List.of(projectOne)));
        List<Map<String, Object>> seen = snapshots(tickedOne);
        assertThat(seen).filteredOn(row -> "project".equals(row.get("segment_type"))
                        && List.of(projectOne, projectTwo).contains(row.get("segment_id")))
                .isNotEmpty()
                .allSatisfy(row -> assertThat(row.get("segment_id")).isEqualTo(projectOne));
        assertThat(seen).noneMatch(row -> "platform".equals(row.get("segment_type")));
    }

    // ---------- 夹具与取数 ----------

    private String space(String key, String projectId, String type, String area) {
        String id = "sp_db439_" + key + "_" + suffix;
        jdbcTemplate.update("INSERT INTO spaces (id, space_name, space_type, floor_no, area_square_meter, polygon_points, status, "
                + "project_id, created_at, updated_at) VALUES (?, ?, ?, '1F', ?, '[]'::jsonb, 'active', ?, now(), now())",
                id, "按项目出租率回归" + key, type, new BigDecimal(area), projectId);
        return id;
    }

    /** 生效在租的合同（今天前 30 天生效、200 天后到期）绑一个空间。 */
    private void contract(String key, String spaceId, String projectId) {
        String id = "ct_db439_" + key + "_" + suffix;
        jdbcTemplate.update("INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, "
                + "expiry_date, lifecycle_status, project_id, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, 'effective', ?, now(), now())",
                id, "mch_db439_" + suffix, "subj_db439_" + suffix, "subj_db439_" + suffix, today.minusDays(30), today.plusDays(200),
                projectId);
        jdbcTemplate.update("INSERT INTO contract_spaces (contract_id, space_id) VALUES (?, ?)", id, spaceId);
    }

    private List<Map<String, Object>> snapshots(RequestPostProcessor session) throws Exception {
        return JsonPath.read(mockMvc.perform(get("/api/v1/analytics/business-metric-snapshots").with(session))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.items[*]");
    }

    /** 当日日快照某段的值（蛇形键），没有该行为 null。 */
    private BigDecimal value(List<Map<String, Object>> rows, String metricKey, String segmentType, String segmentId) {
        return rows.stream()
                .filter(row -> metricKey.equals(row.get("metric_key")) && "daily".equals(row.get("period_type"))
                        && today.toString().equals(String.valueOf(row.get("business_date")))
                        && segmentType.equals(row.get("segment_type"))
                        && java.util.Objects.equals(segmentId, row.get("segment_id")))
                .map(row -> new BigDecimal(String.valueOf(row.get("actual_value"))))
                .findFirst().orElse(null);
    }

    /** 持 analytics.dashboard.view 的角色；ticked 非空＝只逐个勾选了这些项目。 */
    private String role(String tag, List<String> ticked) {
        String roleId = "role_db439_" + tag + "_" + suffix;
        accessRepository.createRole(new RoleRecord(roleId, "按项目出租率回归角色" + System.nanoTime(), null, "project", "active",
                Instant.now(), List.of("analytics.dashboard.view"), null, false, ticked));
        return roleId;
    }

    private RequestPostProcessor account(String tag, String accountType, String organizationId, String roleId) {
        String userId = "usr_db439_" + tag + "_" + suffix;
        accessRepository.createUser(new AccessUser(userId, userId, accountType, organizationId, null, "active", Instant.now()));
        accessRepository.assignUserRole(userId, roleId);
        AccessActor actor = new AccessActor(userId, userId, accountType, organizationId, null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }
}
