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
 * 第十八批 DB 段 437-R1（ENUM:259「看板对已签合同但尚未交付的铺位另加「已签待交」标注并关联合同与交付依据，不新增第七种铺位租赁状态，
 * 不混作空置或已交付」；docs/decisions/2026-10-18-cg-pending-decisions.md 第 9 项「验证不会混入空置或已交付统计」）：
 * 空置面积单列指标 occupancy.vacant_area（可租铺位中既不算已租、也不是已签待交的面积），空置铺位明细不列已签待交铺位。
 *
 * <p>真库、真实 HTTP（蛇形键、后台网页请求），随测试事务回滚。新项目 P：商铺 A 空置 100㎡、B 绑待生效合同 80㎡、C 已租 50㎡、
 * D 已租且另绑一份待生效合同的预租铺位 30㎡。共享库里有别的铺位：面积取刷新前后的差值。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class OccupancyVacantAreaJdbcIntegrationTests {

    @Autowired private AccessRepository accessRepository;
    @Autowired private AnalyticsRepository analyticsRepository;
    @Autowired private BusinessDayResolver businessDayResolver;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private MockMvc mockMvc;

    private final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String projectId = "prj_db437_" + suffix;
    private final LocalDate today = LocalDate.now(LocalZone.ID);
    private String spA;
    private String spB;
    private String spC;
    private String spD;

    @BeforeEach
    void createProject() {
        jdbcTemplate.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) "
                + "VALUES (?, 'complex', ?, 'active', now(), now())", projectId, "空置面积回归 " + suffix);
    }

    /** 平台段空置面积相对刷新前只多 A 的 100（B 已签待交、C 已租、D 预租都不算空置；用可租−已租相减会是 180）。 */
    @Test
    void vacantAreaMetricExcludesSignedPendingSpaces() throws Exception {
        DashboardAggregationJob job = new DashboardAggregationJob(analyticsRepository, businessDayResolver, false);
        RequestPostProcessor admin = platformAdmin();
        job.refreshSnapshots(today);
        BigDecimal before = platformSnapshot(admin, "occupancy.vacant_area");
        assertThat(before).as("刷新后平台段应有空置面积指标 occupancy.vacant_area").isNotNull();

        seedSpaces();
        job.refreshSnapshots(today);

        assertThat(platformSnapshot(admin, "occupancy.vacant_area").subtract(before)).isEqualByComparingTo("100");
    }

    /** 出租分析页读的分域看板按指标目录带出空置面积键（无快照时值为空）。 */
    @Test
    void leasingDashboardCarriesVacantAreaKey() throws Exception {
        Map<String, Object> metrics = JsonPath.read(mockMvc.perform(get("/api/v1/analytics/dashboards/leasing").with(platformAdmin()))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.metrics");
        assertThat(metrics).containsKey("occupancy.vacant_area");
    }

    /** 空置铺位明细只列 A：已签待交的 B、已租的 C、预租的 D 都不列。 */
    @Test
    void vacantSpaceListExcludesSignedPendingSpaces() throws Exception {
        seedSpaces();
        RequestPostProcessor staff = staffOfProject();
        List<Map<String, Object>> rows = JsonPath.read(mockMvc.perform(get("/api/v1/analytics/occupancy/vacant-spaces")
                        .param("limit", "200").with(staff))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.items[*]");
        List<Map<String, Object>> mine = rows.stream()
                .filter(row -> String.valueOf(row.get("space_id")).endsWith(suffix)).toList();
        assertThat(mine).extracting(row -> row.get("space_id")).containsExactly(spA);
        assertThat(mine.getFirst().get("rental_status")).isEqualTo("vacant");
    }

    // ---------- 夹具 ----------

    private void seedSpaces() {
        spA = space("a", "100");
        spB = space("b", "80");
        contract("b", spB, "pending_effective", today.plusDays(10), today.plusDays(375));
        spC = space("c", "50");
        contract("c", spC, "effective", today.minusDays(30), today.plusDays(200));
        spD = space("d", "30");
        contract("d", spD, "effective", today.minusDays(60), today.plusDays(20));
        contract("d_next", spD, "pending_effective", today.plusDays(21), today.plusDays(400));
    }

    private String space(String key, String area) {
        String id = "sp_db437_" + key + "_" + suffix;
        jdbcTemplate.update("INSERT INTO spaces (id, space_name, space_type, floor_no, area_square_meter, polygon_points, status, "
                + "project_id, created_at, updated_at) VALUES (?, ?, 'shop', '1F', ?, '[]'::jsonb, 'active', ?, now(), now())",
                id, "空置面积回归铺位" + key, new BigDecimal(area), projectId);
        return id;
    }

    private void contract(String key, String spaceId, String lifecycle, LocalDate effective, LocalDate expiry) {
        String id = "ct_db437_" + key + "_" + suffix;
        jdbcTemplate.update("INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, "
                + "expiry_date, lifecycle_status, project_id, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, now(), now())",
                id, "mch_db437_" + suffix, "subj_db437_" + suffix, "subj_db437_" + suffix, effective, expiry, lifecycle, projectId);
        jdbcTemplate.update("INSERT INTO contract_spaces (contract_id, space_id) VALUES (?, ?)", id, spaceId);
    }

    /** 当日平台段日快照的值（经营指标快照列表，蛇形键），没有该行为 null。 */
    private BigDecimal platformSnapshot(RequestPostProcessor session, String metricKey) throws Exception {
        List<Map<String, Object>> rows = JsonPath.read(mockMvc.perform(get("/api/v1/analytics/business-metric-snapshots").with(session))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.items[*]");
        return rows.stream()
                .filter(row -> metricKey.equals(row.get("metric_key")) && "daily".equals(row.get("period_type"))
                        && today.toString().equals(String.valueOf(row.get("business_date")))
                        && "platform".equals(row.get("segment_type")))
                .map(row -> new BigDecimal(String.valueOf(row.get("actual_value"))))
                .findFirst().orElse(null);
    }

    /** 平台管理员，入口码 analytics.dashboard.view 另给一个角色。 */
    private RequestPostProcessor platformAdmin() {
        return account("admin", "platform_admin", "org_1", role("admin", "analytics.dashboard.view"));
    }

    /** 归属 P、持 contract.view 的项目员工（只到本项目，免得共享库里按面积降序的前 200 行把 A 挤掉）。 */
    private RequestPostProcessor staffOfProject() {
        return account("staff", "staff", projectId, role("staff", "contract.view"));
    }

    private String role(String tag, String... codes) {
        String roleId = "role_db437_" + tag + "_" + suffix;
        accessRepository.createRole(new RoleRecord(roleId, "空置面积回归角色" + System.nanoTime(), null, "project", "active",
                Instant.now(), List.of(codes), null, false, List.of()));
        return roleId;
    }

    private RequestPostProcessor account(String tag, String accountType, String organizationId, String roleId) {
        String userId = "usr_db437_" + tag + "_" + suffix;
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
