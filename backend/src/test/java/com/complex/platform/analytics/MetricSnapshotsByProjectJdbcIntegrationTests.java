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
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
 * 第十八批 DB 段 439-R2（PGM:448「项目级操作人员只看本项目范围内的 KPI……只逐个勾选了项目的人，只能分别查看被选中项目各自的数据。」；
 * PGM:413「所有基础对象都要带“综合体项目归属”。未来需要集团视图和跨项目汇总。」；裁决 M737-iter1「汇总按项目拆分登记给 M287，审到它时做。」
 * 及说明（一）「……没有按真实项目拆分；月度快照只有平台段」）：其余经营日快照与月度快照按真实项目写项目段；来源不带项目归属的指标只出平台段。
 *
 * <p>真库、真实 HTTP（蛇形键、后台网页请求），随测试事务回滚。营业日取很靠后的固定日，避开当日别的数据；窗口照聚合同一取法。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class MetricSnapshotsByProjectJdbcIntegrationTests {

    private static final LocalDate D = LocalDate.of(2096, 4, 15);

    @Autowired private AccessRepository accessRepository;
    @Autowired private AnalyticsRepository analyticsRepository;
    @Autowired private BusinessDayResolver businessDayResolver;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private MockMvc mockMvc;

    private final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String projectOne = "prj_db439c_" + suffix;
    private final String projectTwo = "prj_db439d_" + suffix;

    @BeforeEach
    void createProjects() {
        for (String projectId : List.of(projectOne, projectTwo)) {
            jdbcTemplate.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) "
                    + "VALUES (?, 'complex', ?, 'active', now(), now())", projectId, "按项目快照回归 " + projectId);
        }
        jdbcTemplate.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, stock_required, status, created_at, updated_at) "
                + "VALUES (?, '按项目快照回归票种', 'weekday_weekend_holiday', FALSE, 'published', now(), now())", "tt_db439_" + suffix);
        jdbcTemplate.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, "
                + "created_at, updated_at) VALUES (?, '按项目快照回归权益模板', 'entry', 1, 0, 'active', now(), now())", "tpl_db439_" + suffix);
    }

    @Test
    void dailyAndMonthlySnapshotsSplitByRealProject() throws Exception {
        Instant at = businessDayResolver.start(businessDayResolver.soleProject(), null, D).plusSeconds(3600);
        ticketOrder("o1", projectOne, 1000, at);
        entitlementWithoutMerchant("e1", "o1", at);
        ticketOrder("o2", projectTwo, 2000, at);
        expiringContract("c1", projectOne);
        lead("l1", projectTwo, at);
        new DashboardAggregationJob(analyticsRepository, businessDayResolver, false).refreshSnapshots(D);

        RequestPostProcessor admin = account("admin", "platform_admin", "org_1", role("admin", List.of()));
        List<Map<String, Object>> rows = snapshots(admin);
        assertThat(value(rows, "daily", D, "revenue.ticket", projectOne)).as("P1 项目段售票收入").isNotNull().isEqualByComparingTo("1000");
        assertThat(value(rows, "daily", D, "verify.issued", projectOne)).as("P1 项目段发放数（含不落商户的权益）")
                .isNotNull().isEqualByComparingTo("1");
        assertThat(value(rows, "daily", D, "contract.expiring_90d", projectOne)).as("P1 项目段 90 天内到期合同")
                .isNotNull().isEqualByComparingTo("1");
        assertThat(value(rows, "daily", D, "revenue.ticket", projectTwo)).as("P2 项目段售票收入").isNotNull().isEqualByComparingTo("2000");
        assertThat(value(rows, "daily", D, "leasing.lead_count", projectTwo)).as("P2 项目段新增线索").isNotNull().isEqualByComparingTo("1");
        // 来源不带综合体项目归属的指标只出平台段。
        assertThat(rows).noneMatch(row -> "project".equals(row.get("segment_type"))
                && List.of(projectOne, projectTwo).contains(row.get("segment_id"))
                && List.of("member.new", "risk.pending_review").contains(row.get("metric_key")));
        // 月度快照也按项目写。
        assertThat(value(rows, "monthly", D.withDayOfMonth(1), "revenue.ticket", projectOne)).as("P1 项目段月度售票收入")
                .isNotNull().isEqualByComparingTo("1000");
        // 月度期末值（LAST 段）也按项目滚动；平台段同键月度行仍在。
        assertThat(value(rows, "monthly", D.withDayOfMonth(1), "contract.expiring_90d", projectOne)).as("P1 项目段月度 90 天内到期合同（期末值）")
                .isNotNull().isEqualByComparingTo("1");
        assertThat(rows).as("平台段月度 90 天内到期合同").anyMatch(row -> "contract.expiring_90d".equals(row.get("metric_key"))
                && "monthly".equals(row.get("period_type")) && D.withDayOfMonth(1).toString().equals(String.valueOf(row.get("business_date")))
                && "platform".equals(row.get("segment_type")));

        // 只逐个勾选了 P1 的人（归属 P2、角色只勾 P1）：只见 P1 的项目段。
        List<Map<String, Object>> seen = snapshots(account("ticked", "staff", projectTwo, role("ticked", List.of(projectOne))));
        assertThat(seen).filteredOn(row -> "project".equals(row.get("segment_type"))
                        && List.of(projectOne, projectTwo).contains(row.get("segment_id")))
                .isNotEmpty()
                .allSatisfy(row -> assertThat(row.get("segment_id")).isEqualTo(projectOne));

        // ROOT-04-R4 历史营业日只重算收入类时，项目段收入一并重算、月度累计同步（固定时钟取 D 所在月之后，月卷到月末）。
        ticketOrder("o3", projectOne, 500, at);
        new DashboardAggregationJob(analyticsRepository, Clock.fixed(Instant.parse("2096-05-20T00:00:00Z"), ZoneOffset.UTC),
                businessDayResolver, false).refreshRevenueMetrics(D);
        rows = snapshots(admin);
        assertThat(value(rows, "daily", D, "revenue.ticket", projectOne)).as("P1 项目段售票收入随历史营业日重算更新")
                .isNotNull().isEqualByComparingTo("1500");
        assertThat(value(rows, "monthly", D.withDayOfMonth(1), "revenue.ticket", projectOne)).as("P1 项目段月度售票收入同步")
                .isNotNull().isEqualByComparingTo("1500");
    }

    /**
     * 第十八批 DB 段 439-R2 收尾（基线项目段一直等于最新值、含 0；PGM:448「项目级操作人员只看本项目范围内的 KPI」）：项目欠费收清后同日重刷、
     * 次日刷新，项目段欠费写 0、不停在旧值，月度期末值随之归 0；当天没有任何售票的启用项目，项目段售票收入为 0。
     */
    @Test
    void projectSegmentDropsToZeroAfterProjectValueClears() throws Exception {
        String arId = "ar_db439_" + suffix;
        jdbcTemplate.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, amount_cent, paid_amount_cent, "
                + "unpaid_amount_cent, currency, due_date, status, created_at, updated_at, project_id) "
                + "VALUES (?, ?, 'receivable', ?, 8000, 0, 8000, 'CNY', ?, 'open', now(), now(), ?)",
                arId, arId, "cp_db439_" + suffix, D.minusDays(10), projectOne);
        DashboardAggregationJob job = new DashboardAggregationJob(analyticsRepository, businessDayResolver, false);
        job.refreshSnapshots(D);
        RequestPostProcessor admin = account("admin", "platform_admin", "org_1", role("admin", List.of()));
        assertThat(value(snapshots(admin), "daily", D, "ar.balance", projectOne)).as("P1 项目段欠费（收清前）")
                .isNotNull().isEqualByComparingTo("8000");

        jdbcTemplate.update("UPDATE ar_ap_items SET paid_amount_cent = 8000, unpaid_amount_cent = 0, status = 'closed' WHERE id = ?", arId);
        job.refreshSnapshots(D);
        job.refreshSnapshots(D.plusDays(1));

        List<Map<String, Object>> rows = snapshots(admin);
        assertThat(value(rows, "daily", D, "ar.balance", projectOne)).as("P1 欠费收清后同日重刷，项目段欠费归 0")
                .isNotNull().isEqualByComparingTo("0");
        assertThat(value(rows, "daily", D.plusDays(1), "ar.balance", projectOne)).as("P1 次日项目段欠费 0")
                .isNotNull().isEqualByComparingTo("0");
        assertThat(value(rows, "monthly", D.withDayOfMonth(1), "ar.balance", projectOne)).as("P1 当月月度欠费（期末值）0")
                .isNotNull().isEqualByComparingTo("0");
        assertThat(value(rows, "daily", D, "revenue.ticket", projectTwo)).as("P2 当天没有任何售票，项目段售票收入 0")
                .isNotNull().isEqualByComparingTo("0");
    }

    // ---------- 夹具与取数 ----------

    private void ticketOrder(String key, String projectId, long amountCent, Instant at) {
        String id = "to_db439_" + key + "_" + suffix;
        jdbcTemplate.update("INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, pay_status, "
                + "issue_status, status, project_id, created_at, updated_at) VALUES (?, ?, ?, 1, 'online', ?, 'paid', 'issued', "
                + "'created', ?, ?, ?)", id, id, "tt_db439_" + suffix, amountCent, projectId, Timestamp.from(at), Timestamp.from(at));
    }

    /** 发放时不落商户的一张权益（merchant_id 为空），挂在给定订单上。 */
    private void entitlementWithoutMerchant(String key, String orderKey, Instant at) {
        String id = "ie_db439_" + key + "_" + suffix;
        jdbcTemplate.update("INSERT INTO issued_entitlements (id, ticket_type_id, order_id, entitlement_template_id, entitlement_code, "
                + "entitlement_type, merchant_id, total_times, used_times, status, valid_from, valid_to, created_at, updated_at, num_people) "
                + "VALUES (?, ?, ?, ?, ?, 'drink', NULL, 1, 0, 'active', ?, ?, ?, ?, 1)",
                id, "tt_db439_" + suffix, "to_db439_" + orderKey + "_" + suffix, "tpl_db439_" + suffix, id,
                Timestamp.from(at), Timestamp.from(at), Timestamp.from(at), Timestamp.from(at));
    }

    /** 生效合同，D 后 60 天到期。 */
    private void expiringContract(String key, String projectId) {
        String id = "ct_db439_" + key + "_" + suffix;
        jdbcTemplate.update("INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, "
                + "expiry_date, lifecycle_status, project_id, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, 'effective', ?, now(), now())",
                id, "mch_db439_" + suffix, "subj_db439_" + suffix, "subj_db439_" + suffix, D.minusDays(30), D.plusDays(60), projectId);
    }

    private void lead(String key, String projectId, Instant at) {
        jdbcTemplate.update("INSERT INTO leasing_leads (id, contact_name, source, status, project_id, created_at, updated_at) "
                + "VALUES (?, '按项目快照回归线索', 'outbound', 'following_up', ?, ?, ?)",
                "lead_db439_" + key + "_" + suffix, projectId, Timestamp.from(at), Timestamp.from(at));
    }

    private List<Map<String, Object>> snapshots(RequestPostProcessor session) throws Exception {
        return JsonPath.read(mockMvc.perform(get("/api/v1/analytics/business-metric-snapshots").with(session))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.items[*]");
    }

    /** 某项目段快照的值（蛇形键），没有该行为 null。 */
    private BigDecimal value(List<Map<String, Object>> rows, String periodType, LocalDate businessDate, String metricKey,
            String projectId) {
        return rows.stream()
                .filter(row -> metricKey.equals(row.get("metric_key")) && periodType.equals(row.get("period_type"))
                        && businessDate.toString().equals(String.valueOf(row.get("business_date")))
                        && "project".equals(row.get("segment_type")) && Objects.equals(projectId, row.get("segment_id")))
                .map(row -> new BigDecimal(String.valueOf(row.get("actual_value"))))
                .findFirst().orElse(null);
    }

    /** 持 analytics.dashboard.view 的角色；ticked 非空＝只逐个勾选了这些项目。 */
    private String role(String tag, List<String> ticked) {
        String roleId = "role_db439r2_" + tag + "_" + suffix;
        accessRepository.createRole(new RoleRecord(roleId, "按项目快照回归角色" + System.nanoTime(), null, "project", "active",
                Instant.now(), List.of("analytics.dashboard.view"), null, false, ticked));
        return roleId;
    }

    private RequestPostProcessor account(String tag, String accountType, String organizationId, String roleId) {
        String userId = "usr_db439r2_" + tag + "_" + suffix;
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
