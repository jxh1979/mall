package com.complex.platform.analytics;

// 文件版本：V0.11

import com.complex.platform.support.InMemoryIdempotencyRepository;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.groups.Tuple.tuple;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.RoleRecord;
import com.complex.platform.analytics.AnalyticsRecords.AiQualityResultRecord;
import com.complex.platform.analytics.AnalyticsRecords.AiQualityTaskRecord;
import com.complex.platform.analytics.AnalyticsRecords.BusinessMetricSnapshotRecord;
import com.complex.platform.analytics.AnalyticsRecords.CustomerIntentRecord;
import com.complex.platform.analytics.AnalyticsRecords.DashboardSnapshotRecord;
import com.complex.platform.analytics.AnalyticsRecords.MerchantHealthScoreRecord;
import com.complex.platform.analytics.AnalyticsRecords.MerchantSummaryRecord;
import com.complex.platform.analytics.AnalyticsRecords.MetricAnomalyRecord;
import com.complex.platform.analytics.AnalyticsRecords.MetricDefinitionRecord;
import com.complex.platform.analytics.AnalyticsRecords.RiskAlertRecord;
import com.complex.platform.analytics.AnalyticsRecords.RiskRuleRecord;
import com.complex.platform.analytics.AnalyticsRecords.RobotMetricRecord;
import com.complex.platform.analytics.AnalyticsRecords.StaffServiceScoreRecord;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyRecord;
import com.complex.platform.common.idempotency.IdempotencyRepository;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEvent;
import com.complex.platform.evidence.AuditEventRepository;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.AuditedOperationExecutor;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

class AnalyticsServiceTests {

    private static final Clock FIXED_CLOCK = Clock.fixed(Instant.parse("2026-06-14T00:00:00Z"), ZoneOffset.UTC);

    private InMemoryAnalyticsRepository analyticsRepository;
    private InMemoryIdempotencyRepository idempotencyRepository;
    private InMemoryAuditEventRepository auditEventRepository;
    private CapturingLocalLlmClient localLlmClient;
    private AnalyticsService service;
    // M737：可跨项目用例用真实判定＋桩权限仓（见文件后部「M737」一段）；其余用例不登录、不经它。
    private final AccessRepository accessRepository = mock(AccessRepository.class);
    private final AuthorizationService authorizationService = new AuthorizationService(accessRepository);

    @AfterEach
    void clearSecurityContext() {
        SecurityContextHolder.clearContext();
    }

    @BeforeEach
    void setUp() {
        analyticsRepository = new InMemoryAnalyticsRepository();
        idempotencyRepository = new InMemoryIdempotencyRepository();
        auditEventRepository = new InMemoryAuditEventRepository();
        localLlmClient = new CapturingLocalLlmClient();
        seedReadModels();
        AuditedOperationExecutor operations = new AuditedOperationExecutor(
                new IdempotencyService(idempotencyRepository, new ObjectMapper()),
                new AuditEventService(auditEventRepository)
        );
        service = new AnalyticsService(
                analyticsRepository,
                operations,
                FIXED_CLOCK,
                localLlmClient
        );
    }

    @Test
    void readEndpointsReturnRepositoryDataAndRecordExactOpenApiAuditEvents() {
        assertThat(service.listAiQualityResults().items()).extracting(AiQualityResultRecord::resultId).contains("result_1");
        assertThat(service.listAiQualityTasks().items()).extracting(AiQualityTaskRecord::taskId).contains("task_1");
        assertThat(service.listCustomerIntents().items()).extracting(CustomerIntentRecord::intentId).contains("intent_1");
        assertThat(service.getP0OverviewDashboard().snapshotKey()).isEqualTo("p0_overview_today");
        assertThat(service.listBusinessMetricSnapshots().items()).extracting(BusinessMetricSnapshotRecord::metricKey).contains("gmv_amount_cents");
        assertThat(service.listMerchantHealthScores(java.util.Optional.empty()).items()).extracting(MerchantHealthScoreRecord::merchantId).contains("merchant_1");
        assertThat(service.listAnalyticsMerchants(java.util.Optional.empty()).items()).extracting(MerchantSummaryRecord::merchantId).contains("merchant_1");
        assertThat(service.listMetricAnomalies().items()).extracting(MetricAnomalyRecord::id).contains("anomaly_1");
        assertThat(service.listMetricDefinitions().items()).extracting(MetricDefinitionRecord::metricKey).contains("gmv_amount_cents");
        assertThat(service.listRiskAlerts().items()).extracting(RiskAlertRecord::id).contains("alert_1");
        assertThat(service.listRiskRules().items()).extracting(RiskRuleRecord::ruleId).contains("rule_1");
        assertThat(service.getRobotAnalytics().items()).extracting(RobotMetricRecord::metricId).contains("robot_metric_1");
        assertThat(service.listStaffServiceScores().items()).extracting(StaffServiceScoreRecord::scoreId).contains("score_1");

        assertThat(auditEventRepository.events)
                .extracting(AuditEvent::eventName)
                .contains(
                        "analytics.ai_quality_result.viewed",
                        "analytics.ai_quality_task.viewed",
                        "analytics.customer_intent.viewed",
                        "analytics.dashboard_viewed",
                        "analytics_business_metric_snapshot.viewed.success",
                        "analytics.merchant_health.viewed",
                        "analytics.merchant_summary.viewed",
                        "analytics.metric_anomaly.viewed",
                        "analytics.metric_definition.viewed",
                        "risk_alert.viewed",
                        "analytics.risk_rule.viewed",
                        "analytics.robot.viewed",
                        "analytics.staff_service_score.viewed"
                );
    }

    @Test
    void overviewReturnsMetricCodeKeyedMapForPlatformScope() {
        // 平台口径快照（ETL 落地）。
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.ticket", "platform", null), new BigDecimal("128800"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.bar", "platform", null), new BigDecimal("68800"), "etl_aggregate", Instant.now(FIXED_CLOCK));

        var overview = service.overview(Optional.empty());

        assertThat(overview.scope()).isNull();
        // DTO 契约：键为 metric_code。
        assertThat(overview.metrics()).containsKeys("revenue.ticket", "revenue.bar", "verify.done", "member.new", "risk.pending_review");
        assertThat(overview.metrics().get("revenue.ticket").value()).isEqualByComparingTo("128800");
        assertThat(overview.metrics().get("revenue.bar").value()).isEqualByComparingTo("68800");
    }

    @Test
    void overviewHonorsRequestedBusinessDateInsteadOfLatestEtlDay() {
        // T4.1：修总览日期「假筛选」——overview 接受指定经营日 as-of 返回该日；此前永远取最新 ETL 日、忽略前端日期。
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.ticket", "platform", null),
                new BigDecimal("128800"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        java.time.LocalDate requested = java.time.LocalDate.parse("2026-05-01");

        var overview = service.overview(Optional.empty(), requested);
        assertThat(overview.businessDate()).isEqualTo(requested);

        // 不传日期 → 退回最新 ETL 日（默认行为不变）。
        assertThat(service.overview(Optional.empty(), null).businessDate()).isNotNull();
    }

    @Test
    void trafficHourlyReturns24ZeroFilledBucketsForRequestedDate() {
        // T4.3：分时段客流恒返回 0~23 共 24 桶，命中小时填真值、其余补 0；落审计事件。
        analyticsRepository.hourlyTraffic.put(9, 3L);
        analyticsRepository.hourlyTraffic.put(14, 5L);

        var resp = service.trafficHourly(Optional.empty(), java.time.LocalDate.parse("2026-06-14"));

        assertThat(resp.businessDate()).isEqualTo(java.time.LocalDate.parse("2026-06-14"));
        assertThat(resp.buckets()).hasSize(24);
        assertThat(resp.buckets()).extracting(AnalyticsRecords.HourlyTrafficBucket::hour)
                .containsExactly(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 23);
        assertThat(resp.buckets().get(9).count()).isEqualTo(3L);
        assertThat(resp.buckets().get(14).count()).isEqualTo(5L);
        assertThat(resp.buckets().get(0).count()).isZero();
        assertThat(auditEventRepository.events).extracting(AuditEvent::eventName)
                .contains("analytics.traffic_hourly.viewed");
    }

    @Test
    void operatingParamsUpsertPersistsAreaRejectsNonPositiveAndRecordsAudit() {
        // T4.2 坪效面积配置：upsert 落库 + 审计；面积必须为正。
        OperatingParamsService paramsService = new OperatingParamsService(
                analyticsRepository, new AuditEventService(auditEventRepository), FIXED_CLOCK);

        var saved = paramsService.upsertOperatingParams(
                new OperatingParamsRequest("project_1", new BigDecimal("1200.00"), null, "op-key-1"));
        assertThat(saved.operatingAreaSqm()).isEqualByComparingTo("1200.00");
        assertThat(saved.status()).isEqualTo("active");
        assertThat(paramsService.listOperatingParams().items())
                .extracting(OperatingParamsRecord::projectId).contains("project_1");
        assertThat(analyticsRepository.findOperatingParams("project_1")).isPresent();
        assertThat(auditEventRepository.events).extracting(AuditEvent::eventName).contains("operating_params.changed");

        // 非正数面积被拒（不落库分母为 0/负）。
        assertThatThrownBy(() -> paramsService.upsertOperatingParams(
                new OperatingParamsRequest("project_1", BigDecimal.ZERO, null, "op-key-2")))
                .isInstanceOf(ApiException.class);
    }

    @Test
    void overviewEnforcesMerchantScopeIsolation() {
        // 商户 A 与 B 的酒吧收入分别落快照（行级隔离按 segment_id）。
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.bar", "merchant", "merchant_a"), new BigDecimal("5000"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.bar", "merchant", "merchant_b"), new BigDecimal("9000"), "etl_aggregate", Instant.now(FIXED_CLOCK));

        var merchantA = service.overview(Optional.of("merchant_a"));

        assertThat(merchantA.scope()).isEqualTo("merchant_a");
        assertThat(merchantA.metrics().get("revenue.bar").value()).isEqualByComparingTo("5000");
        // 跨商户不可见：商户 A 不应看到商户 B 的 9000。
        assertThat(merchantA.metrics().get("revenue.bar").value()).isNotEqualByComparingTo("9000");
    }

    @Test
    void overviewReturnsNullWithoutFabricationForUnreadyAndScopelessMetrics() {
        // 仅落地平台口径 revenue.bar；商户口径无该指标行。
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.bar", "merchant", "merchant_a"), new BigDecimal("5000"), "etl_aggregate", Instant.now(FIXED_CLOCK));

        var merchantA = service.overview(Optional.of("merchant_a"));

        // ROOT-04：第三方回流按商户快照读，本商户当日无快照 → null + 说明（不伪造）。
        assertThat(merchantA.metrics().get("revenue.thirdparty").value()).isNull();
        assertThat(merchantA.metrics().get("revenue.thirdparty").note()).isEqualTo("商户当日没有已入账的第三方回流时不出数");
        // 采购到货按商品及单位分列、不出标量：当日无到货 → 空分组 + 说明。
        assertThat(merchantA.metrics().get("supply.received").value()).isNull();
        assertThat(merchantA.metrics().get("supply.received").dimension()).containsEntry("groups", List.of());
        assertThat(merchantA.metrics().get("supply.received").note()).isEqualTo("当日无采购到货");
        // 补录数量提交即计数、实时取：当日无补录 → 0 笔，状态分列为空。
        assertThat(merchantA.metrics().get("risk.manual_backfill").value()).isEqualByComparingTo("0");
        assertThat(merchantA.metrics().get("risk.manual_backfill").dimension()).containsEntry("statusCounts", Map.of());
        // 源表无 merchant_id 的指标在商户口径下无快照行 → null（不伪造），带 scope note。
        assertThat(merchantA.metrics().get("revenue.ticket").value()).isNull();
        assertThat(merchantA.metrics().get("revenue.ticket").note()).isEqualTo("售票实付全额；商户应得的份额计入净收入");
        // 本来就出商户段的指标，空的原因是当日没有快照，不是没有商户归属。
        assertThat(merchantA.metrics().get("verify.done").note()).isEqualTo("没有快照时不出数");

        // 有本商户第三方回流快照时返回该值。
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.thirdparty", "merchant", "merchant_a"), new BigDecimal("3000"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        assertThat(service.overview(Optional.of("merchant_a")).metrics().get("revenue.thirdparty").value()).isEqualByComparingTo("3000");
    }

    // 第十八批 EO 段 587-R1（PGM:287 界面全中文）：指标说明逐条是中文业务话；没有快照的说明也是中文。改前是英文句子与表名列名。
    // 说明同时写进指标定义表的「口径说明」，不能说成某一天没有数。
    @Test
    void metricNotesAreChinese() {
        assertThat(AnalyticsService.METRIC_CATALOG).allSatisfy(entry ->
                assertThat(entry.scopeNote()).as(entry.metricCode()).doesNotContainPattern("[A-Za-z]{2,}").doesNotContain("该营业日", "该商户"));
        assertThat(service.overview(Optional.empty()).metrics().get("revenue.net").note()).isEqualTo("该营业日还没有快照");
    }

    @Test
    void groupOverviewRollsUpPlatformEtlSnapshotsByProjectWithRealMerchantCount() {
        // 平台口径净收入/客流/核销/风险 + 两个商户口径快照（用于商户数计数）。
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.net", "platform", null), new BigDecimal("120000"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        analyticsRepository.upsertMetricSnapshot(metricKey("traffic.amusement", "platform", null), new BigDecimal("42"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        analyticsRepository.upsertMetricSnapshot(metricKey("verify.done", "platform", null), new BigDecimal("30"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        analyticsRepository.upsertMetricSnapshot(metricKey("risk.pending_review", "platform", null), new BigDecimal("3"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.bar", "merchant", "merchant_a"), new BigDecimal("5000"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.bar", "merchant", "merchant_b"), new BigDecimal("9000"), "etl_aggregate", Instant.now(FIXED_CLOCK));

        var group = service.groupOverview();

        // 单综合体 → 单 project rollup（不伪造多 project）。
        assertThat(group.projects()).hasSize(1);
        var project = group.projects().get(0);
        assertThat(project.projectId()).isEqualTo("project_1");
        // 商户数 = 当日有 ETL 商户口径快照的去重商户数（真实计数）。
        assertThat(project.merchantCount()).isEqualTo(2L);
        // 关键指标按平台口径真实 rollup。
        assertThat(project.metrics().get("revenue.net").value()).isEqualByComparingTo("120000");
        assertThat(project.metrics().get("traffic.amusement").value()).isEqualByComparingTo("42");
        assertThat(project.metrics().get("verify.done").value()).isEqualByComparingTo("30");
        assertThat(project.metrics().get("risk.pending_review").value()).isEqualByComparingTo("3");
    }

    @Test
    void groupOverviewReturnsHonestEmptyStateWhenNoEtlSnapshotExists() {
        // 无任何 ETL 快照 → metrics 全 null + note，商户数 0，不伪造。
        var group = service.groupOverview();

        assertThat(group.projects()).hasSize(1);
        var project = group.projects().get(0);
        assertThat(project.merchantCount()).isZero();
        assertThat(project.metrics().get("revenue.net").value()).isNull();
        assertThat(project.metrics().get("revenue.net").note()).isNotBlank();
    }

    @Test
    void groupOverviewReadsProjectSegmentRollupWhenEtlEmitsProjectDimension() {
        // ⑤ 集团多项目 ETL：有 segment_type='project' 快照时，group-overview 按 project_id 产出 per-project rollup。
        // 单综合体 → 单 project_1 行，值取 project 口径快照（与平台口径一致，口径不漂移、不伪造）。
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.net", "project", "project_1"), new BigDecimal("120000"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        analyticsRepository.upsertMetricSnapshot(metricKey("traffic.amusement", "project", "project_1"), new BigDecimal("42"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        // 商户口径快照用于真实商户数计数（不进 project 桶）。
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.bar", "merchant", "merchant_a"), new BigDecimal("5000"), "etl_aggregate", Instant.now(FIXED_CLOCK));

        var group = service.groupOverview();

        // 第十八批 DB 段 J439-23：有项目行时，全平台口径的人首行另得全平台合计。
        assertThat(group.projects()).hasSize(2);
        var project = group.projects().stream().filter(p -> p.projectId().equals("project_1")).findFirst().orElseThrow();
        assertThat(project.metrics().get("revenue.net").value()).isEqualByComparingTo("120000");
        assertThat(project.metrics().get("traffic.amusement").value()).isEqualByComparingTo("42");
    }

    @Test
    void groupOverviewReturnsMultipleRowsWhenEtlEmitsMultipleProjects() {
        // ⑤ 多综合体：多个 project_id 的 project 口径快照 → group-overview 返回多行真实 rollup（不伪造、按 project 分组）。
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.net", "project", "project_1"), new BigDecimal("120000"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.net", "project", "project_2"), new BigDecimal("88000"), "etl_aggregate", Instant.now(FIXED_CLOCK));

        var group = service.groupOverview();

        assertThat(group.projects()).hasSize(3);
        assertThat(group.projects().stream().map(p -> p.projectId()))
                .containsExactlyInAnyOrder("platform", "project_1", "project_2");
        var p1 = group.projects().stream().filter(p -> p.projectId().equals("project_1")).findFirst().orElseThrow();
        var p2 = group.projects().stream().filter(p -> p.projectId().equals("project_2")).findFirst().orElseThrow();
        assertThat(p1.metrics().get("revenue.net").value()).isEqualByComparingTo("120000");
        assertThat(p2.metrics().get("revenue.net").value()).isEqualByComparingTo("88000");
    }

    // 第十八批 DB 段 439-R1：真实项目只带出租类等集团目录外的指标时不出行（否则集团总览多出整行「—」）。
    @Test
    void groupOverviewSkipsProjectsCarryingNoGroupMetric() {
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.net", "project", "project_1"), new BigDecimal("120000"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        analyticsRepository.upsertMetricSnapshot(metricKey("occupancy.rate", "project", "prj_db439"), new BigDecimal("0.5"), "etl_aggregate", Instant.now(FIXED_CLOCK));

        var group = service.groupOverview("project");

        assertThat(group.projects()).extracting(AnalyticsRecords.GroupProjectRollup::projectId).containsExactly("platform", "project_1");
    }

    // 第十八批 DB 段 439-R2 收尾（复核意见 2）：待复核只写平台段，真实项目行缺该指标时说明是中文（PGM:287）。
    @Test
    void groupOverviewNoteForMissingProjectMetricIsChinese() {
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.net", "project", "P1"), new BigDecimal("120000"), "etl_aggregate", Instant.now(FIXED_CLOCK));

        var project = service.groupOverview("project").projects().stream().filter(p -> p.projectId().equals("P1")).findFirst().orElseThrow();

        assertThat(project.metrics().get("risk.pending_review").value()).isNull();
        assertThat(project.metrics().get("risk.pending_review").note()).doesNotContainPattern("[A-Za-z]");
    }

    // 第十八批 DB 段 439-R2 收尾（复核意见 7、8）：项目列显示项目名称，不只写编号（已-15、规矩 40）。
    @Test
    void groupOverviewShowsProjectName() {
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.net", "project", "P1"), new BigDecimal("120000"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        analyticsRepository.projectNames.put("P1", "甲综合体");

        assertThat(service.groupOverview("project").projects().stream().filter(p -> p.projectId().equals("P1")).findFirst().orElseThrow().projectName()).isEqualTo("甲综合体");
    }

    @Test
    void groupOverviewProjectGroupByFlagsBelowBenchmarkMetrics() {
        // 均值 75_000；阈值默认 20%，低于 60_000 标 below_benchmark。
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.net", "project", "project_1"), new BigDecimal("120000"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.net", "project", "project_2"), new BigDecimal("30000"), "etl_aggregate", Instant.now(FIXED_CLOCK));

        var group = service.groupOverview("project");

        assertThat(group.groupBy()).isEqualTo("project");
        assertThat(group.groupAverages().get("revenue.net").value()).isEqualByComparingTo("75000");
        var p1 = group.projects().stream().filter(p -> p.projectId().equals("project_1")).findFirst().orElseThrow();
        var p2 = group.projects().stream().filter(p -> p.projectId().equals("project_2")).findFirst().orElseThrow();
        assertThat(p1.belowBenchmarkMetrics()).doesNotContain("revenue.net");
        assertThat(p2.belowBenchmarkMetrics()).containsExactly("revenue.net");
        assertThat(p2.metrics().get("revenue.net").dimension()).containsEntry("below_benchmark", true);
    }

    @Test
    void groupOverviewEntityGroupByAggregatesProjectMetricsByBusinessEntity() {
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.net", "project", "project_1"), new BigDecimal("120000"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.net", "project", "project_2"), new BigDecimal("80000"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.net", "project", "project_3"), new BigDecimal("70000"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        analyticsRepository.projectEntityMap.put("project_1", "entity_a");
        analyticsRepository.projectEntityMap.put("project_2", "entity_a");
        analyticsRepository.projectEntityMap.put("project_3", "entity_b");

        var group = service.groupOverview("entity");

        assertThat(group.groupBy()).isEqualTo("entity");
        assertThat(group.projects()).extracting(AnalyticsRecords.GroupProjectRollup::projectId)
                .containsExactly("platform", "entity_a", "entity_b");
        var entityA = group.projects().stream().filter(p -> p.projectId().equals("entity_a")).findFirst().orElseThrow();
        assertThat(entityA.metrics().get("revenue.net").value()).isEqualByComparingTo("200000");
    }

    @Test
    void dashboardDomainFiltersByDomainAndIsScopeIsolated() {
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.bar", "merchant", "merchant_a"), new BigDecimal("5000"), "etl_aggregate", Instant.now(FIXED_CLOCK));

        var barDomain = service.dashboardDomain("bar", Optional.of("merchant_a"));

        // bar 域含现场消费实收（revenue.bar）与结账后退款冲减（revenue.bar_refund，待确认#2）。
        assertThat(barDomain.metrics()).containsOnlyKeys("revenue.bar", "revenue.bar_refund");
        assertThat(barDomain.metrics().get("revenue.bar").value()).isEqualByComparingTo("5000");
    }

    @Test
    void repositoryFailureRecordsExactFailureAuditEventAndRethrows() {
        analyticsRepository.failAiQualityResults = true;

        assertThatThrownBy(service::listAiQualityResults)
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("analytics store unavailable");

        assertThat(auditEventRepository.events)
                .extracting(AuditEvent::eventName, AuditEvent::eventResult)
                .containsExactly(tuple("analytics.ai_quality_result.viewed_failed", "failure"));
    }

    @Test
    void createRiskAlertRejectsInvalidRiskLevel() {
        assertThatThrownBy(() -> service.createRiskAlert(riskAlertRequest("bad_risk", "metric_anomaly", "unknown", "merchant", "summary")))
                .isInstanceOf(ApiException.class)
                .extracting("code")
                .isEqualTo("VALIDATION_FAILED");

        assertThat(analyticsRepository.riskAlertSaveCount).isZero();
        assertThat(auditEventRepository.events).extracting(AuditEvent::eventName).containsExactly("risk_alert.create_failed");
    }

    @Test
    void createRiskAlertRejectsMissingRequiredFields() {
        assertThatThrownBy(() -> service.createRiskAlert(riskAlertRequest("missing_type", " ", "high", "merchant", "summary")))
                .isInstanceOf(ApiException.class)
                .extracting("code")
                .isEqualTo("VALIDATION_FAILED");
        assertThatThrownBy(() -> service.createRiskAlert(riskAlertRequest("missing_object", "metric_anomaly", "high", " ", "summary")))
                .isInstanceOf(ApiException.class)
                .extracting("code")
                .isEqualTo("VALIDATION_FAILED");
        assertThatThrownBy(() -> service.createRiskAlert(riskAlertRequest("missing_summary", "metric_anomaly", "high", "merchant", " ")))
                .isInstanceOf(ApiException.class)
                .extracting("code")
                .isEqualTo("VALIDATION_FAILED");

        assertThat(analyticsRepository.riskAlertSaveCount).isZero();
    }

    @Test
    void createRiskAlertUsesAnalyticsCreateRiskAlertIdempotencyOperation() {
        RiskAlertRequest request = riskAlertRequest("create-once", "metric_anomaly", "high", "merchant", "Revenue dropped");

        RiskAlertRecord first = service.createRiskAlert(request);
        RiskAlertRecord second = service.createRiskAlert(request);

        assertThat(second).isEqualTo(first);
        assertThat(first)
                .extracting(RiskAlertRecord::riskLevel, RiskAlertRecord::status, RiskAlertRecord::idempotencyKey)
                .containsExactly("high", "open", "create-once");
        assertThat(analyticsRepository.riskAlertSaveCount).isEqualTo(1);
        // M724：行键不含提交范围——IdempotencyService.storedOperationId(操作号)
        assertThat(idempotencyRepository.records)
                .containsKey(IdempotencyService.storedOperationId("analytics.create-risk-alert") + ":create-once");
        assertThat(auditEventRepository.events)
                .filteredOn(event -> "risk_alert.created".equals(event.eventName()))
                .hasSize(1);
    }

    @Test
    void createRiskAlertDoubleWritesToUnifiedRiskAlertServiceWithAnalyticsDomainAndMappedLevel() {
        com.complex.platform.evidence.RiskAlertService riskAlertService =
                mock(com.complex.platform.evidence.RiskAlertService.class);
        AnalyticsService unifiedService = new AnalyticsService(
                analyticsRepository, operations(), FIXED_CLOCK, localLlmClient, riskAlertService);

        RiskAlertRecord saved = unifiedService.createRiskAlert(
                riskAlertRequest("unified-dual-write", "metric_anomaly", "high", "merchant", "Revenue dropped"));

        // 孤岛表仍权威：照常落 analytics_risk_alerts。
        assertThat(analyticsRepository.riskAlertSaveCount).isEqualTo(1);

        org.mockito.ArgumentCaptor<com.complex.platform.evidence.dto.RiskAlertReportRequest> captor =
                org.mockito.ArgumentCaptor.forClass(com.complex.platform.evidence.dto.RiskAlertReportRequest.class);
        verify(riskAlertService).report(captor.capture());
        com.complex.platform.evidence.dto.RiskAlertReportRequest reported = captor.getValue();
        assertThat(reported.sourceDomain()).isEqualTo("analytics");
        assertThat(reported.alertType()).isEqualTo("metric_anomaly");
        assertThat(reported.riskLevel()).isEqualTo("high");
        assertThat(reported.sourceRef()).isEqualTo(saved.id());
        assertThat(reported.idempotencyKey()).isEqualTo(saved.id() + ":unified");
    }

    @Test
    void createRiskAlertMapsMediumSeverityToSuspiciousForUnifiedReport() {
        // 本域校验只接受统一枚举，但若孤岛记录风险级为别名（如 medium），双写须映射为 suspicious（不丢数据）。
        com.complex.platform.evidence.RiskAlertService riskAlertService =
                mock(com.complex.platform.evidence.RiskAlertService.class);
        // 用一个把保存记录强制改写为 medium 风险级的仓储装饰，验证映射分支。
        analyticsRepository.overrideSavedRiskLevel = "medium";
        AnalyticsService unifiedService = new AnalyticsService(
                analyticsRepository, operations(), FIXED_CLOCK, localLlmClient, riskAlertService);

        unifiedService.createRiskAlert(
                riskAlertRequest("unified-medium", "metric_anomaly", "high", "merchant", "Revenue dropped"));

        org.mockito.ArgumentCaptor<com.complex.platform.evidence.dto.RiskAlertReportRequest> captor =
                org.mockito.ArgumentCaptor.forClass(com.complex.platform.evidence.dto.RiskAlertReportRequest.class);
        verify(riskAlertService).report(captor.capture());
        assertThat(captor.getValue().riskLevel()).isEqualTo("suspicious");
    }

    @Test
    void createRiskAlertFailSafeWhenRiskAlertServiceNull() {
        // fail-safe：未注入统一服务（旧构造器）时，主流程不抛、孤岛表照常写。
        AnalyticsService nullSafeService = new AnalyticsService(
                analyticsRepository, operations(), FIXED_CLOCK, localLlmClient);

        assertThatCode(() -> nullSafeService.createRiskAlert(
                riskAlertRequest("unified-null", "metric_anomaly", "high", "merchant", "Revenue dropped")))
                .doesNotThrowAnyException();
        assertThat(analyticsRepository.riskAlertSaveCount).isEqualTo(1);
    }

    @Test
    void createRiskAlertFailSafeWhenUnifiedReportThrows() {
        // fail-safe：统一表上报抛异常不影响创建主链，孤岛表仍权威落地。
        com.complex.platform.evidence.RiskAlertService riskAlertService =
                mock(com.complex.platform.evidence.RiskAlertService.class);
        doThrow(new RuntimeException("unified down")).when(riskAlertService).report(any());
        AnalyticsService unifiedService = new AnalyticsService(
                analyticsRepository, operations(), FIXED_CLOCK, localLlmClient, riskAlertService);

        RiskAlertRecord saved = unifiedService.createRiskAlert(
                riskAlertRequest("unified-throws", "metric_anomaly", "high", "merchant", "Revenue dropped"));

        assertThat(saved).isNotNull();
        assertThat(analyticsRepository.riskAlertSaveCount).isEqualTo(1);
        verify(riskAlertService).report(any());
    }

    @Test
    void resolveRiskAlertRejectsMissingTargetStatusOrReason() {
        assertThatThrownBy(() -> service.resolveRiskAlert("alert_1", new StatusChangeRequest("resolve-missing-action", " ", "handled", List.of())))
                .isInstanceOf(ApiException.class)
                .extracting("code")
                .isEqualTo("VALIDATION_FAILED");
        assertThatThrownBy(() -> service.resolveRiskAlert("alert_1", new StatusChangeRequest("resolve-missing-note", "resolved", " ", List.of())))
                .isInstanceOf(ApiException.class)
                .extracting("code")
                .isEqualTo("VALIDATION_FAILED");
    }

    @Test
    void resolveRiskAlertRejectsInvalidActionWithApiExceptionCodeValidationFailed() {
        assertThatThrownBy(() -> service.resolveRiskAlert(
                        "alert_1",
                        new StatusChangeRequest("resolve-invalid-action", "send_wechat", "handled", List.of())
                ))
                .isInstanceOf(ApiException.class)
                .extracting("code")
                .isEqualTo("VALIDATION_FAILED");

        assertThat(analyticsRepository.riskAlertUpdateCount).isZero();
    }

    @Test
    void resolveRiskAlertRejectsUnknownAlertId() {
        assertThatThrownBy(() -> service.resolveRiskAlert("missing_alert", resolveRequest("resolve-missing")))
                .isInstanceOf(ApiException.class)
                .extracting("code")
                .isEqualTo("RISK_ALERT_NOT_FOUND");

        assertThat(auditEventRepository.events)
                .extracting(AuditEvent::eventName)
                .containsExactly("analytics.risk_alert.resolved_failed");
    }

    @Test
    void resolveRiskAlertRejectsAlreadyResolvedAlert() {
        RiskAlertRecord resolved = resolvedAlert("alert_resolved");
        analyticsRepository.riskAlerts.put(resolved.id(), resolved);

        assertThatThrownBy(() -> service.resolveRiskAlert(resolved.id(), resolveRequest("resolve-twice")))
                .isInstanceOf(ApiException.class)
                .extracting("code")
                .isEqualTo("RISK_ALERT_ALREADY_RESOLVED");
    }

    @Test
    void resolveRiskAlertUsesAnalyticsResolveRiskAlertIdempotencyOperation() {
        StatusChangeRequest request = resolveRequest("resolve-once");

        RiskAlertRecord first = service.resolveRiskAlert("alert_1", request);
        RiskAlertRecord second = service.resolveRiskAlert("alert_1", request);

        assertThat(second).isEqualTo(first);
        assertThat(first.status()).isEqualTo("resolved");
        assertThat(first.operatorNote()).isEqualTo("handled by operator");
        assertThat(first.resolvedAt()).isEqualTo(Instant.now(FIXED_CLOCK));
        assertThat(analyticsRepository.riskAlertUpdateCount).isEqualTo(1);
        assertThat(idempotencyRepository.records)
                .containsKey(IdempotencyService.storedOperationId("analytics.resolve-risk-alert") + ":resolve-once");
        assertThat(auditEventRepository.events)
                .filteredOn(event -> "analytics.risk_alert.resolved".equals(event.eventName()))
                .hasSize(1);
    }


    @Test
    void generateLocalLlmAiQualitySuggestionStoresResultAndRedactsSensitiveInput() {
        localLlmClient.nextSuggestion = LocalLlmSuggestion.completed(
                "local_llm",
                "gemma-local",
                88,
                "suspicious",
                new BigDecimal("0.72"),
                "service tone risk found",
                2
        );

        AiQualitySuggestionResponse response = service.generateLocalLlmAiQualitySuggestion(new AiQualitySuggestionRequest(
                "llm-once",
                "ticket_call",
                "call_160",
                "phone 13812345678 id 110101199003071234 email guest@example.com card 6222021234567890123 complaint text",
                "staff_1"
        ));

        assertThat(response.modelStatus()).isEqualTo("completed");
        assertThat(response.redactionApplied()).isTrue();
        assertThat(response.manualReviewRequired()).isFalse();
        assertThat(localLlmClient.lastSourceText)
                .doesNotContain("13812345678")
                .doesNotContain("110101199003071234")
                .doesNotContain("guest@example.com")
                .doesNotContain("6222021234567890123")
                .contains("[PHONE_REDACTED]")
                .contains("[ID_REDACTED]")
                .contains("[EMAIL_REDACTED]")
                .contains("[CARD_REDACTED]");
        assertThat(response.task().processingMode()).isEqualTo("local_llm_suggestion");
        assertThat(response.task().modelProvider()).isEqualTo("local_llm");
        assertThat(response.result().qualityScore()).isEqualTo(88);
        assertThat(response.result().riskLevel()).isEqualTo("suspicious");
        assertThat(analyticsRepository.aiQualityTaskSaveCount).isEqualTo(1);
        assertThat(analyticsRepository.aiQualityResultSaveCount).isEqualTo(1);
    }

    @Test
    void localLlmSuggestionRedactsInternationalPhonesIbanSecretsAndLongTokens() {
        localLlmClient.nextSuggestion = LocalLlmSuggestion.completed(
                "local_llm", "gemma-local", 80, "normal", new BigDecimal("0.10"), "ok", 0);

        AiQualitySuggestionResponse response = service.generateLocalLlmAiQualitySuggestion(new AiQualitySuggestionRequest(
                "llm-intl-redact",
                "ticket_call",
                "call_intl",
                "intl +14155552671 iban GB82WEST12345698765432 aws AKIAIOSFODNN7EXAMPLE "
                        + "key sk-live_abcdefghijklmnop token deadbeefdeadbeefdeadbeefdeadbeef12345678 ssn 123-45-6789",
                "staff_1"
        ));

        assertThat(response.redactionApplied()).isTrue();
        assertThat(localLlmClient.lastSourceText)
                .doesNotContain("+14155552671")
                .doesNotContain("GB82WEST12345698765432")
                .doesNotContain("AKIAIOSFODNN7EXAMPLE")
                .doesNotContain("sk-live_abcdefghijklmnop")
                .doesNotContain("deadbeefdeadbeefdeadbeefdeadbeef12345678")
                .doesNotContain("123-45-6789")
                .contains("[PHONE_REDACTED]")
                .contains("[SECRET_REDACTED]")
                .contains("[ID_REDACTED]");
        assertThat(auditEventRepository.events)
                .extracting(AuditEvent::eventName)
                .contains("analytics.ai_quality.local_llm_suggestion.created");
    }

    @Test
    void generateLocalLlmAiQualitySuggestionFallsBackToManualReviewWhenModelUnavailable() {
        localLlmClient.nextSuggestion = LocalLlmSuggestion.unavailable("disabled", "local-model");

        AiQualitySuggestionResponse response = service.generateLocalLlmAiQualitySuggestion(new AiQualitySuggestionRequest(
                "llm-unavailable",
                "wecom_message",
                "msg_160",
                "guest asks for refund after failed service",
                "staff_2"
        ));

        assertThat(response.modelStatus()).isEqualTo("unavailable");
        assertThat(response.manualReviewRequired()).isTrue();
        assertThat(response.result().confidenceScore()).isEqualByComparingTo(new BigDecimal("0.00"));
        assertThat(response.result().summary()).contains("manual review");
        assertThat(response.task().status()).isEqualTo("failed");
        assertThat(analyticsRepository.aiQualityTaskSaveCount).isEqualTo(1);
        assertThat(analyticsRepository.aiQualityResultSaveCount).isEqualTo(1);
    }

    @Test
    void generateLocalLlmAiQualitySuggestionNormalizesUntrustedModelOutputAndRequiresManualReview() {
        localLlmClient.nextSuggestion = LocalLlmSuggestion.completed(
                "local_llm",
                "gemma-local",
                128,
                "model_invented_risk",
                new BigDecimal("1.70"),
                "x".repeat(600),
                -7
        );

        AiQualitySuggestionResponse response = service.generateLocalLlmAiQualitySuggestion(new AiQualitySuggestionRequest(
                "llm-dirty-output",
                "ticket_call",
                "call_dirty",
                "guest asks for manual escalation",
                "staff_3"
        ));

        assertThat(response.modelStatus()).isEqualTo("completed");
        assertThat(response.manualReviewRequired()).isTrue();
        assertThat(response.result().qualityScore()).isEqualTo(100);
        assertThat(response.result().riskLevel()).isEqualTo("suspicious");
        assertThat(response.result().confidenceScore()).isEqualByComparingTo(BigDecimal.ONE);
        assertThat(response.result().summary()).hasSize(500);
        assertThat(response.result().findingCount()).isZero();
        assertThat(analyticsRepository.aiQualityTaskSaveCount).isEqualTo(1);
        assertThat(analyticsRepository.aiQualityResultSaveCount).isEqualTo(1);
    }

    private AuditedOperationExecutor operations() {
        return new AuditedOperationExecutor(
                new IdempotencyService(idempotencyRepository, new ObjectMapper()),
                new AuditEventService(auditEventRepository)
        );
    }

    private com.complex.platform.analytics.AnalyticsRecords.MetricSnapshotKey metricKey(
            String metricCode,
            String segmentType,
            String segmentId
    ) {
        return new com.complex.platform.analytics.AnalyticsRecords.MetricSnapshotKey(
                metricCode, "test", "daily", LocalDate.parse("2026-06-14"), segmentType, segmentId);
    }

    private RiskAlertRequest riskAlertRequest(
            String idempotencyKey,
            String alertType,
            String riskLevel,
            String objectType,
            String summary
    ) {
        return new RiskAlertRequest(
                idempotencyKey,
                "created by control desk",
                List.of("att_1"),
                "rule_1",
                alertType,
                riskLevel,
                objectType,
                "merchant_1",
                summary
        );
    }

    private StatusChangeRequest resolveRequest(String idempotencyKey) {
        return new StatusChangeRequest(idempotencyKey, "resolved", "handled by operator", List.of("att_2"));
    }

    private RiskAlertRecord resolvedAlert(String id) {
        Instant now = Instant.now(FIXED_CLOCK);
        return new RiskAlertRecord(
                id,
                "rule_1",
                "metric_anomaly",
                "high",
                "merchant",
                "merchant_1",
                "Revenue dropped below threshold",
                "resolved",
                "already handled",
                List.of("att_1"),
                "seed-resolved",
                now.minusSeconds(3600),
                now,
                now
        );
    }

    // ===== BI 异常处置流转:状态机纯单测 =====

    @Test
    void anomalyDispositionTargetOpenToAcknowledged() {
        assertThat(AnalyticsService.anomalyDispositionTarget("open", "acknowledge")).isEqualTo("acknowledged");
    }

    @Test
    void anomalyDispositionTargetResolvesFromNonTerminalStates() {
        assertThat(AnalyticsService.anomalyDispositionTarget("acknowledged", "resolve")).isEqualTo("resolved");
        assertThat(AnalyticsService.anomalyDispositionTarget("open", "false_positive")).isEqualTo("false_positive");
        assertThat(AnalyticsService.anomalyDispositionTarget("escalated", "resolve")).isEqualTo("resolved");
    }

    @Test
    void anomalyDispositionTargetEscalateOnlyFromOpenOrAcknowledged() {
        assertThat(AnalyticsService.anomalyDispositionTarget("open", "escalate")).isEqualTo("escalated");
        assertThat(AnalyticsService.anomalyDispositionTarget("acknowledged", "escalate")).isEqualTo("escalated");
        assertThatThrownBy(() -> AnalyticsService.anomalyDispositionTarget("escalated", "escalate"))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("METRIC_ANOMALY_INVALID_TRANSITION"));
    }

    @Test
    void anomalyDispositionTargetRejectsTerminalStates() {
        assertThatThrownBy(() -> AnalyticsService.anomalyDispositionTarget("resolved", "resolve"))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("METRIC_ANOMALY_ALREADY_DISPOSED"));
        assertThatThrownBy(() -> AnalyticsService.anomalyDispositionTarget("false_positive", "acknowledge"))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("METRIC_ANOMALY_ALREADY_DISPOSED"));
    }

    @Test
    void anomalyDispositionTargetRejectsUnknownActionAndBackwardAck() {
        assertThatThrownBy(() -> AnalyticsService.anomalyDispositionTarget("open", "bogus"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("VALIDATION_FAILED"));
        assertThatThrownBy(() -> AnalyticsService.anomalyDispositionTarget("acknowledged", "acknowledge"))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("METRIC_ANOMALY_INVALID_TRANSITION"));
    }

    // ===== BI 异常处置流转:service 单测(处置/误报/转告警/幂等/异常键关联) =====

    @Test
    void disposeMetricAnomalyAcknowledgeMarksAcknowledgedWithDisposer() {
        MetricAnomalyRecord result = service.disposeMetricAnomaly("anomaly_1",
                new AnomalyDispositionRequest("ack-1", "acknowledge", null));
        assertThat(result.status()).isEqualTo("acknowledged");
        assertThat(result.disposedBy()).isEqualTo("system");
        assertThat(result.disposedAt()).isNotNull();
        assertThat(auditEventRepository.events).extracting(AuditEvent::eventName)
                .contains("analytics.metric_anomaly.disposed");
    }

    @Test
    void disposeMetricAnomalyResolveRequiresNoteAndSetsResolvedAt() {
        assertThatThrownBy(() -> service.disposeMetricAnomaly("anomaly_1",
                new AnomalyDispositionRequest("res-missing", "resolve", " ")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("VALIDATION_FAILED"));
        MetricAnomalyRecord result = service.disposeMetricAnomaly("anomaly_1",
                new AnomalyDispositionRequest("res-1", "resolve", "已核对为大促真实波动"));
        assertThat(result.status()).isEqualTo("resolved");
        assertThat(result.resolvedAt()).isNotNull();
        assertThat(result.dispositionNote()).isEqualTo("已核对为大促真实波动");
    }

    @Test
    void disposeMetricAnomalyFalsePositiveIsTerminal() {
        service.disposeMetricAnomaly("anomaly_1",
                new AnomalyDispositionRequest("fp-1", "false_positive", "口径误报"));
        assertThatThrownBy(() -> service.disposeMetricAnomaly("anomaly_1",
                new AnomalyDispositionRequest("fp-2", "resolve", "再处置")))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("METRIC_ANOMALY_ALREADY_DISPOSED"));
    }

    @Test
    void disposeMetricAnomalyEscalateCreatesLinkedRiskAlert() {
        MetricAnomalyRecord result = service.disposeMetricAnomaly("anomaly_1",
                new AnomalyDispositionRequest("esc-1", "escalate", "需人工核查"));
        assertThat(result.status()).isEqualTo("escalated");
        assertThat(result.escalatedAlertId()).isNotBlank();
        // 异常键(行主键 anomaly_1)回挂到新建风险告警,形成可跟进闭环。
        assertThat(service.listRiskAlerts().items()).anySatisfy(alert -> {
            assertThat(alert.objectType()).isEqualTo("metric_anomaly");
            assertThat(alert.objectId()).isEqualTo("anomaly_1");
        });
    }

    @Test
    void disposeMetricAnomalyRecordsAppendOnlyTimeline() {
        // 详细留痕:每次处置动作追加一条不可改的时间线记录(from->to/说明/生成的告警号),按时间升序返回。
        service.disposeMetricAnomaly("anomaly_1", new AnomalyDispositionRequest("tl-ack", "acknowledge", "先阅"));
        MetricAnomalyRecord escalated = service.disposeMetricAnomaly("anomaly_1",
                new AnomalyDispositionRequest("tl-esc", "escalate", "需人工核查"));
        List<AuditEvent> timeline = service.listMetricAnomalyTimeline("anomaly_1");
        assertThat(timeline).hasSize(2);
        assertThat(timeline.get(0).metadata())
                .containsEntry("action", "acknowledge")
                .containsEntry("from_status", "open")
                .containsEntry("to_status", "acknowledged")
                .containsEntry("note", "先阅");
        assertThat(timeline.get(1).metadata())
                .containsEntry("action", "escalate")
                .containsEntry("from_status", "acknowledged")
                .containsEntry("to_status", "escalated")
                .containsEntry("escalated_alert_id", escalated.escalatedAlertId());
    }

    @Test
    void disposeMetricAnomalyNotFound() {
        assertThatThrownBy(() -> service.disposeMetricAnomaly("does_not_exist",
                new AnomalyDispositionRequest("nf-1", "acknowledge", null)))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("METRIC_ANOMALY_NOT_FOUND"));
    }

    @Test
    void disposeMetricAnomalyIsIdempotentByKey() {
        // 异常键=稳定行主键;同一幂等键重放不产生二次处置(executeWrite 缓存原响应)。
        MetricAnomalyRecord first = service.disposeMetricAnomaly("anomaly_1",
                new AnomalyDispositionRequest("idem-1", "acknowledge", null));
        MetricAnomalyRecord second = service.disposeMetricAnomaly("anomaly_1",
                new AnomalyDispositionRequest("idem-1", "acknowledge", null));
        assertThat(first.status()).isEqualTo("acknowledged");
        assertThat(second).isEqualTo(first);
    }

    @Test
    void disposeMetricAnomalyConcurrentEscalateDoesNotCreateOrphanAlert() {
        // 并发守卫:行锁串行化后,第二个 escalate 读到 status=escalated(已升级),转移非法被拦,
        // 不再建第二条风险告警(否则前者的 escalated_alert_id 成孤儿)。
        service.disposeMetricAnomaly("anomaly_1", new AnomalyDispositionRequest("esc-a", "escalate", "首个升级"));
        long alertsAfterFirst = service.listRiskAlerts().items().size();
        assertThatThrownBy(() -> service.disposeMetricAnomaly("anomaly_1",
                new AnomalyDispositionRequest("esc-b", "escalate", "并发升级")))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.code()).isEqualTo("METRIC_ANOMALY_INVALID_TRANSITION"));
        assertThat(service.listRiskAlerts().items()).hasSize((int) alertsAfterFirst);
    }

    private void seedReadModels() {
        Instant now = Instant.now(FIXED_CLOCK);
        analyticsRepository.metricDefinitions.add(new MetricDefinitionRecord(
                "gmv_amount_cents",
                "GMV",
                "finance",
                "cent",
                "sum paid order amount",
                "finance_manager",
                "active",
                now,
                now
        ));
        analyticsRepository.dashboardSnapshot = new DashboardSnapshotRecord(
                "p0_overview_today",
                "project_1",
                LocalDate.parse("2026-06-14"),
                128800L,
                23,
                2,
                1,
                Map.of("top_domain", "bar"),
                now
        );
        analyticsRepository.businessMetricSnapshots.add(new BusinessMetricSnapshotRecord(
                "metric_snapshot_1",
                "gmv_amount_cents",
                "finance",
                "daily",
                LocalDate.parse("2026-06-14"),
                "project",
                "project_1",
                new BigDecimal("128800"),
                new BigDecimal("118800"),
                new BigDecimal("8.42"),
                "up",
                "manual_baseline",
                new BigDecimal("135000"),
                new BigDecimal("0.70"),
                Map.of("source", "p2_seed"),
                now,
                null
        ));
        analyticsRepository.merchantSummaries.add(new MerchantSummaryRecord(
                "merchant_1",
                "Blue Bar",
                "bar",
                128800L,
                23,
                1,
                "settled",
                LocalDate.parse("2026-06-14"),
                now,
                now
        ));
        analyticsRepository.merchantHealthScores.add(new MerchantHealthScoreRecord(
                "merchant_1",
                86,
                "healthy",
                1,
                0L,
                now,
                "stable",
                now,
                now
        ));
        analyticsRepository.metricAnomalies.add(new MetricAnomalyRecord(
                "anomaly_1",
                "gmv_amount_cents",
                "finance",
                "high",
                new BigDecimal("128800"),
                new BigDecimal("188800"),
                "GMV below expected range",
                "open",
                now,
                null,
                null,
                null,
                null,
                null
        ));
        analyticsRepository.riskRules.add(new RiskRuleRecord(
                "rule_1",
                "GMV_DROP",
                "GMV drop",
                "finance",
                "high",
                true,
                Map.of("threshold_percent", 30),
                "notify manager",
                now,
                now
        ));
        RiskAlertRecord riskAlert = new RiskAlertRecord(
                "alert_1",
                "rule_1",
                "metric_anomaly",
                "high",
                "merchant",
                "merchant_1",
                "Revenue dropped below threshold",
                "open",
                "created by control desk",
                List.of("att_1"),
                "seed-alert",
                now,
                null,
                now
        );
        analyticsRepository.riskAlerts.put(riskAlert.id(), riskAlert);
        analyticsRepository.aiQualityTasks.add(new AiQualityTaskRecord(
                "task_1",
                "ticket_call",
                "call_1",
                "manual_review",
                "none",
                "none",
                "completed",
                "staff_1",
                now,
                now
        ));
        analyticsRepository.aiQualityResults.add(new AiQualityResultRecord(
                "result_1",
                "task_1",
                "ticket_call",
                "call_1",
                92,
                "normal",
                new BigDecimal("0.91"),
                "clear service interaction",
                1,
                now
        ));
        analyticsRepository.customerIntents.add(new CustomerIntentRecord(
                "intent_1",
                "ticket_call",
                "call_1",
                "customer_1",
                "refund_request",
                new BigDecimal("0.76"),
                "suspicious",
                "asks for refund",
                now
        ));
        analyticsRepository.robotMetrics.add(new RobotMetricRecord(
                "robot_metric_1",
                "robot_1",
                "mock_provider",
                10,
                9,
                1,
                LocalDate.parse("2026-06-14"),
                "one failed delivery task",
                now
        ));
        analyticsRepository.staffServiceScores.add(new StaffServiceScoreRecord(
                "score_1",
                "staff_1",
                "Alex",
                "frontdesk",
                95,
                0,
                12,
                "normal",
                LocalDate.parse("2026-06-14"),
                now
        ));
    }

    @Test
    void holidayComparisonUsesTotalsAndDailyAveragesAcrossSameNamedHolidays() {
        // H1(2026-07-02 拍板):同名节假日今年 vs 去年;流量=总额+日均双列(天数不同看日均才公平);
        // 去年无同名区间 → previous 侧 null(积累中),同比不出。
        analyticsRepository.holidayPeriods = java.util.List.of(
                new AnalyticsRecords.HolidayPeriod("春节", 2026,
                        LocalDate.parse("2026-02-15"), LocalDate.parse("2026-02-22"), "manual", null),
                new AnalyticsRecords.HolidayPeriod("春节", 2025,
                        LocalDate.parse("2025-01-28"), LocalDate.parse("2025-02-04"), "seed", null));
        analyticsRepository.rangeAggregates = java.util.Map.of(
                "2026-02-15|2026-02-22", java.util.Map.of("revenue.net", new java.math.BigDecimal("800000")),
                "2025-01-28|2025-02-04", java.util.Map.of("revenue.net", new java.math.BigDecimal("640000")));

        AnalyticsRecords.HolidayComparisonResponse response = service.holidayComparison("春节", 2026);
        assertThat(response.currentStart()).isEqualTo(LocalDate.parse("2026-02-15"));
        assertThat(response.previousYear()).isEqualTo(2025);
        AnalyticsRecords.HolidayComparisonRow net = response.rows().stream()
                .filter(row -> row.metricKey().equals("revenue.net")).findFirst().orElseThrow();
        assertThat(net.currentTotal()).isEqualByComparingTo("800000");
        assertThat(net.currentDailyAvg()).isEqualByComparingTo("100000");   // 8 天
        assertThat(net.previousTotal()).isEqualByComparingTo("640000");
        assertThat(net.previousDailyAvg()).isEqualByComparingTo("80000");   // 8 天(1.28-2.4)
        assertThat(net.yoyPct()).isEqualByComparingTo("0.2500");            // 按日均比
        // 去年无同名 → previous null
        analyticsRepository.holidayPeriods = java.util.List.of(
                new AnalyticsRecords.HolidayPeriod("春节", 2026,
                        LocalDate.parse("2026-02-15"), LocalDate.parse("2026-02-22"), "manual", null));
        AnalyticsRecords.HolidayComparisonResponse missing = service.holidayComparison("春节", 2026);
        AnalyticsRecords.HolidayComparisonRow row = missing.rows().stream()
                .filter(r -> r.metricKey().equals("revenue.net")).findFirst().orElseThrow();
        assertThat(row.previousTotal()).isNull();
        assertThat(row.yoyPct()).isNull();
    }

    @Test
    void monthlyComparisonComputesMomYoyAndMarksMissingAsNull() {
        // M1:环比=上月 monthly 行,同比=去年同月;缺行=null(前端标「积累中」),分母0不出百分比。
        analyticsRepository.monthlySnapshots = java.util.Map.of(
                LocalDate.parse("2026-07-01"), java.util.Map.of(
                        "revenue.net", new java.math.BigDecimal("300"),
                        "ar.balance", new java.math.BigDecimal("700")),
                LocalDate.parse("2026-06-01"), java.util.Map.of(
                        "revenue.net", new java.math.BigDecimal("200")));

        AnalyticsRecords.MonthlyComparisonResponse response = service.monthlyComparison("2026-07");
        assertThat(response.month()).isEqualTo("2026-07");
        AnalyticsRecords.MonthlyComparisonRow net = response.rows().stream()
                .filter(row -> row.metricKey().equals("revenue.net")).findFirst().orElseThrow();
        assertThat(net.current()).isEqualByComparingTo("300");
        assertThat(net.prevMonth()).isEqualByComparingTo("200");
        assertThat(net.momPct()).isEqualByComparingTo("0.5000");
        assertThat(net.yoySameMonth()).isNull();
        assertThat(net.yoyPct()).isNull();
        assertThat(net.aggregation()).isEqualTo("monthly_sum");
        AnalyticsRecords.MonthlyComparisonRow balance = response.rows().stream()
                .filter(row -> row.metricKey().equals("ar.balance")).findFirst().orElseThrow();
        assertThat(balance.momPct()).isNull();   // 上月缺行 → 不出百分比
        assertThat(balance.aggregation()).isEqualTo("period_end");
    }

    @Test
    void rentToSalesBuildsThreeTiersAndMarksNullDenominatorHonestly() {
        // P1c:店级/业态级/平台级三档;店级无第三方营业额→比率 null 诚实标;
        //   平台级分母=已归属 + 未归属营业额(口径③⑧)。
        analyticsRepository.rentToSalesStub = new AnalyticsRecords.RentToSalesAggregate(java.util.List.of(
                new AnalyticsRecords.RentToSalesMerchantRow("m_a", "餐饮A", "catering", 120000L, 500000L),
                new AnalyticsRecords.RentToSalesMerchantRow("m_b", "餐饮B", "catering", 50000L, 200000L),
                new AnalyticsRecords.RentToSalesMerchantRow("m_c", "零售C", "retail", 30000L, 0L)),
                250000L, java.util.List.of(
                new AnalyticsRecords.RentToSalesMerchantProjectRow("m_a", "餐饮A", "catering", "org_a", 120000L, 500000L),
                new AnalyticsRecords.RentToSalesMerchantProjectRow("m_b", "餐饮B", "catering", "org_a", 50000L, 200000L),
                new AnalyticsRecords.RentToSalesMerchantProjectRow("m_c", "零售C", "retail", "org_a", 30000L, 0L)));
        AnalyticsRecords.RentToSalesResponse resp = service.rentToSales("2099-09");
        assertThat(resp.period()).isEqualTo("2099-09");
        java.util.Map<String, AnalyticsRecords.RentToSalesRow> m = resp.byMerchant().stream()
                .collect(java.util.stream.Collectors.toMap(AnalyticsRecords.RentToSalesRow::key, r -> r));
        // 店级:A 有营业额→120000*10000/500000=2400bps;C 无第三方营业额→比率 null + note(诚实不伪造)。
        assertThat(m.get("m_a").ratioBps()).isEqualTo(2400L);
        assertThat(m.get("m_c").ratioBps()).isNull();
        assertThat(m.get("m_c").note()).isNotNull();
        // 业态级(复用 merchant_type):catering 合并 A+B(170000/700000→2429bps);retail 仅 C(分母 0→null)。
        java.util.Map<String, AnalyticsRecords.RentToSalesRow> t = resp.byMerchantType().stream()
                .collect(java.util.stream.Collectors.toMap(AnalyticsRecords.RentToSalesRow::key, r -> r));
        assertThat(t.get("catering").rentCent()).isEqualTo(170000L);
        assertThat(t.get("catering").salesCent()).isEqualTo(700000L);
        assertThat(t.get("catering").ratioBps()).isEqualTo(2429L);
        assertThat(t.get("retail").ratioBps()).isNull();
        // 平台级:分子=200000;分母=已归属 700000 + 未归属 250000 = 950000 → 2105bps。
        assertThat(resp.platform().rentCent()).isEqualTo(200000L);
        assertThat(resp.platform().salesCent()).isEqualTo(950000L);
        assertThat(resp.platform().ratioBps()).isEqualTo(2105L);
        assertThat(resp.unattributedSalesCent()).isEqualTo(250000L);
        assertThat(resp.note()).contains("未归属");
        assertThat(auditEventRepository.events).extracting(AuditEvent::eventName)
                .contains("analytics.rent_to_sales.viewed");
    }

    // ===== M737：可跨项目角色接入分析端点 =====
    // 真实 AuthorizationService＋桩 AccessRepository，直接调控制器方法。判定本身（勾全部、逐个勾选、多码交集）AuthorizationServiceTests 已测，
    // 这里只证各端点接到了哪个码、被拒时的码与提示、按范围筛出来的数据。项目集合 org_a、org_b、org_c，操作人归属 org_a。

    private static final String WHOLE_PLATFORM_MESSAGE = "该数据为全平台口径，只有平台管理员和勾选了「可以查看全部项目」的人可以查看、处理";

    @Test
    void wholePlatformSummariesAreOnlyForPlatformAdminAndAllProjectsHolders() {
        // 月度对比、节假日对比、放弃权益收入、月报导出是全平台合计：只给平台管理员和勾了全部项目的人。
        AnalyticsController controller = controller();
        analyticsRepository.holidayPeriods = List.of(new AnalyticsRecords.HolidayPeriod("春节", 2026,
                LocalDate.parse("2026-02-15"), LocalDate.parse("2026-02-22"), "manual", null));
        List<ThrowingCallable> summaries = List.of(
                () -> controller.monthlyComparison("2026-07"),
                () -> controller.holidayComparison("春节", 2026),
                () -> controller.abandonedEntitlementRevenue("2026-06-01", "2026-06-08"),
                () -> controller.exportMonthlyReport("2026-07"));

        // 普通角色持码的员工：四个入口都被拒
        actAsStaff(plainRole("analytics.dashboard.view", "analytics.report.export"));
        summaries.forEach(call -> assertDenied(call, "PLATFORM_SCOPE_REQUIRED", WHOLE_PLATFORM_MESSAGE));
        // 只逐个勾了 org_b 的持有人：同样被拒
        actAsStaff(tickedRole("org_b", "analytics.dashboard.view", "analytics.report.export"));
        summaries.forEach(call -> assertDenied(call, "PLATFORM_SCOPE_REQUIRED", WHOLE_PLATFORM_MESSAGE));

        // 经勾全部的角色持有 analytics.dashboard.view：都能看；导出权限只放在普通角色里，照样能导（导出权限任何有效来源都认）
        actAsStaff(allProjectsRole("analytics.dashboard.view"), plainRole("analytics.report.export"));
        summaries.forEach(call -> assertThatCode(call).doesNotThrowAnyException());
        // 勾全部的角色停用后不再算
        actAsStaff(role("role_all", "inactive", true, List.of(), "analytics.dashboard.view"),
                plainRole("analytics.report.export"));
        summaries.forEach(call -> assertDenied(call, "PLATFORM_SCOPE_REQUIRED", WHOLE_PLATFORM_MESSAGE));

        // 导出权限经勾全部的角色持有、看板权限只来自普通角色：范围按看板权限判，导不了
        actAsStaff(allProjectsRole("analytics.report.export"), plainRole("analytics.dashboard.view"));
        assertDenied(() -> controller.exportMonthlyReport("2026-07"), "PLATFORM_SCOPE_REQUIRED", WHOLE_PLATFORM_MESSAGE);
    }

    @Test
    void platformDashboardsOpenToAllProjectsHoldersAndProjectStaffSeeOneReachableComplex() {
        AnalyticsController controller = controller();
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.bar", "platform", null), new BigDecimal("68800"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.bar", "merchant", "merchant_a"), new BigDecimal("5000"), "etl_aggregate", Instant.now(FIXED_CLOCK));

        // 勾全部的持有人：总控、分域看板、分时客流都是平台口径
        actAsStaff(allProjectsRole("analytics.dashboard.view"));
        var overview = controller.getP0OverviewDashboard(null, null, null).data();
        assertThat(overview.scope()).isNull();
        assertThat(overview.metrics().get("revenue.bar").value()).isEqualByComparingTo("68800");
        assertThat(controller.getDomainDashboard("bar", null).data().scope()).isNull();
        assertThat(controller.getTrafficHourly(null, null).data().buckets()).hasSize(24);
        assertThat(analyticsRepository.hourlyTrafficScope).isEmpty();

        // 第十八批 EO 段 486-R1（PGM:448「项目级操作人员只看本项目范围内的 KPI」）：普通员工看本人所属的，只勾了 org_b 的看 org_b，看别的被拒
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.bar", "project", "org_a"), new BigDecimal("40000"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.bar", "project", "org_b"), new BigDecimal("28800"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        for (var expected : Map.of("org_a", plainRole("analytics.dashboard.view"), "org_b", tickedRole("org_b", "analytics.dashboard.view")).entrySet()) {
            actAsStaff(expected.getValue());
            var board = controller.getP0OverviewDashboard(null, null, null).data();
            assertThat(board.projectId()).isEqualTo(expected.getKey());
            assertThat(board.projects()).extracting(AnalyticsRecords.ProjectOption::id).containsExactly(expected.getKey());
            assertThat(board.metrics().get("revenue.bar").value()).isEqualByComparingTo("org_a".equals(expected.getKey()) ? "40000" : "28800");
            assertThat(controller.getDomainDashboard("bar", null).data().projectId()).isEqualTo(expected.getKey());
            assertThat(controller.getTrafficHourly(null, null).data().projectId()).isEqualTo(expected.getKey());
            assertDenied(() -> controller.getP0OverviewDashboard(null, null, "org_c"), "CROSS_PROJECT_FORBIDDEN", "您不能查看这个综合体的数据");
        }

        // 带商户归属的账号：仍只看本商户，挂了勾全部的角色也不升到平台口径
        actAs("staff", "merchant_a", allProjectsRole("analytics.dashboard.view"));
        var merchantOverview = controller.getP0OverviewDashboard(null, null, null).data();
        assertThat(merchantOverview.scope()).isEqualTo("merchant_a");
        assertThat(merchantOverview.metrics().get("revenue.bar").value()).isEqualByComparingTo("5000");
        assertThat(controller.getDomainDashboard("bar", null).data().scope()).isEqualTo("merchant_a");
        controller.getTrafficHourly(null, null);
        assertThat(analyticsRepository.hourlyTrafficScope).contains("merchant_a");
    }

    @Test
    void groupOverviewOnlyShowsReachableProjects() {
        AnalyticsController controller = controller();
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.net", "project", "org_a"), new BigDecimal("120000"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.net", "project", "org_b"), new BigDecimal("60000"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.net", "project", "org_c"), new BigDecimal("30000"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        analyticsRepository.projectEntityMap.put("org_a", "entity_a");
        analyticsRepository.projectEntityMap.put("org_b", "entity_a");
        analyticsRepository.projectEntityMap.put("org_c", "entity_b");

        // 普通员工：只有本人项目一行，没有全平台合计行（J439-23）；按主体分组也只并本人项目
        actAsStaff(plainRole("analytics.group.view"));
        assertThat(controller.getGroupOverview(null).data().projects())
                .extracting(AnalyticsRecords.GroupProjectRollup::projectId).containsExactly("org_a");
        var ownByEntity = controller.getGroupOverview("entity").data();
        assertThat(ownByEntity.projects()).extracting(AnalyticsRecords.GroupProjectRollup::projectId).containsExactly("entity_a");
        assertThat(ownByEntity.projects().get(0).metrics().get("revenue.net").value()).isEqualByComparingTo("120000");

        // 勾了 org_b 且另有普通来源：org_a、org_b 两行；平均值与低于基准标记只按这两行算（均值 90000，org_b 低于 72000）
        actAsStaff(tickedRole("org_b", "analytics.group.view"), plainRole("analytics.group.view"));
        var ownAndTicked = controller.getGroupOverview(null).data();
        assertThat(ownAndTicked.projects()).extracting(AnalyticsRecords.GroupProjectRollup::projectId).containsExactly("org_a", "org_b");
        assertThat(ownAndTicked.groupAverages().get("revenue.net").value()).isEqualByComparingTo("90000");
        assertThat(ownAndTicked.projects().get(1).belowBenchmarkMetrics()).containsExactly("revenue.net");

        // 只勾了 org_b、没有其他来源：只有 org_b，本人项目与全平台合计行（J439-23）都不出
        actAsStaff(tickedRole("org_b", "analytics.group.view"));
        assertThat(controller.getGroupOverview(null).data().projects())
                .extracting(AnalyticsRecords.GroupProjectRollup::projectId).containsExactly("org_b");

        // 勾全部的持有人、平台管理员：全平台合计行（J439-23）加三行；org_b 按三行的均值（70000）不低于基准
        actAsStaff(allProjectsRole("analytics.group.view"));
        var all = controller.getGroupOverview(null).data();
        assertThat(all.projects()).extracting(AnalyticsRecords.GroupProjectRollup::projectId).containsExactly("platform", "org_a", "org_b", "org_c");
        assertThat(all.groupAverages().get("revenue.net").value()).isEqualByComparingTo("70000");
        assertThat(all.projects().stream().filter(p -> p.projectId().equals("org_b")).findFirst().orElseThrow().belowBenchmarkMetrics()).isEmpty();
        actAs("platform_admin", null, plainRole("analytics.group.view"));
        assertThat(controller.getGroupOverview(null).data().projects())
                .extracting(AnalyticsRecords.GroupProjectRollup::projectId).containsExactly("platform", "org_a", "org_b", "org_c");
    }

    @Test
    void groupOverviewPlatformTotalsAreOnlyForWholePlatformViewers() {
        AnalyticsController controller = controller();
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.net", "platform", null), new BigDecimal("120000"), "etl_aggregate", Instant.now(FIXED_CLOCK));

        // 没有项目段快照：回退的平台口径一行（全平台合计）只给平台管理员和勾全部的人，其余人拿到空列表
        actAs("platform_admin", null, plainRole("analytics.group.view"));
        assertThat(controller.getGroupOverview(null).data().projects())
                .extracting(AnalyticsRecords.GroupProjectRollup::projectId).containsExactly("project_1");
        actAsStaff(allProjectsRole("analytics.group.view"));
        var fallback = controller.getGroupOverview(null).data();
        assertThat(fallback.projects()).extracting(AnalyticsRecords.GroupProjectRollup::projectId).containsExactly("project_1");
        assertThat(fallback.projects().get(0).metrics().get("revenue.net").value()).isEqualByComparingTo("120000");
        for (RoleRecord role : List.of(tickedRole("org_b", "analytics.group.view"), plainRole("analytics.group.view"))) {
            actAsStaff(role);
            var none = controller.getGroupOverview(null).data();
            assertThat(none.projects()).isEmpty();
            assertThat(none.groupAverages()).isEmpty();
        }

        // 项目段只有定时汇总写的 project_1 一行（值即全平台合计）：勾全部的人看得到（另有全平台合计行，J439-23），普通员工仍是空列表
        analyticsRepository.upsertMetricSnapshot(metricKey("revenue.net", "project", "project_1"), new BigDecimal("120000"), "etl_aggregate", Instant.now(FIXED_CLOCK));
        actAsStaff(allProjectsRole("analytics.group.view"));
        assertThat(controller.getGroupOverview(null).data().projects())
                .extracting(AnalyticsRecords.GroupProjectRollup::projectId).containsExactly("platform", "project_1");
        actAsStaff(plainRole("analytics.group.view"));
        assertThat(controller.getGroupOverview(null).data().projects()).isEmpty();
    }

    @Test
    void ledgerEntrancesAreOnlyForPlatformAdminAndAllProjectsHolders() {
        // 12 个没有项目归属的台账入口（读 8、写 4）：只给平台管理员和经勾了全部项目的角色持有该入口权限的人。
        AnalyticsController controller = controller();
        String[] codes = {"analytics.risk_alert.view", "analytics.dashboard.view",
                "analytics.risk_alert.manage", "analytics.metric_anomaly.manage"};
        List<ThrowingCallable> reads = List.of(
                controller::listAiQualityResults,
                controller::listAiQualityTasks,
                controller::listCustomerIntents,
                controller::listMetricAnomalies,
                () -> controller.metricAnomalyTimeline("anomaly_1"),
                controller::listRiskAlerts,
                controller::listStaffServiceScores,
                controller::getRobotAnalytics);
        List<ThrowingCallable> writes = List.of(
                () -> controller.generateLocalLlmAiQualitySuggestion(new AiQualitySuggestionRequest(
                        "m737-llm", "ticket_call", "call_737", "guest asks for refund after failed service", "staff_1")),
                () -> controller.createRiskAlert(riskAlertRequest("m737-create", "metric_anomaly", "high", "merchant", "Revenue dropped")),
                () -> controller.resolveRiskAlert("alert_1", resolveRequest("m737-resolve")),
                () -> controller.disposeMetricAnomaly("anomaly_1", new AnomalyDispositionRequest("m737-dispose", "acknowledge", null)));

        // 普通员工、逐个勾选者：读写都被拒，写入口不落库
        for (RoleRecord role : List.of(plainRole(codes), tickedRole("org_b", codes))) {
            actAsStaff(role);
            reads.forEach(call -> assertDenied(call, "PLATFORM_SCOPE_REQUIRED", WHOLE_PLATFORM_MESSAGE));
            writes.forEach(call -> assertDenied(call, "PLATFORM_SCOPE_REQUIRED", WHOLE_PLATFORM_MESSAGE));
        }
        assertThat(analyticsRepository.aiQualityTaskSaveCount).isZero();
        assertThat(analyticsRepository.riskAlertSaveCount).isZero();
        assertThat(analyticsRepository.riskAlertUpdateCount).isZero();
        assertThat(analyticsRepository.metricAnomalies.get(0).status()).isEqualTo("open");

        // 经勾全部的角色持有各入口的码：读写都成功
        actAsStaff(allProjectsRole(codes));
        reads.forEach(call -> assertThatCode(call).doesNotThrowAnyException());
        writes.forEach(call -> assertThatCode(call).doesNotThrowAnyException());
        assertThat(analyticsRepository.aiQualityTaskSaveCount).isEqualTo(1);
        assertThat(analyticsRepository.riskAlertSaveCount).isEqualTo(1);
        assertThat(analyticsRepository.riskAlertUpdateCount).isEqualTo(1);
        assertThat(analyticsRepository.metricAnomalies.get(0).status()).isEqualTo("acknowledged");
    }

    @Test
    void rentToSalesOnlyShowsMerchantsOperatingInReachableProjects() {
        // 租售比：项目上的人只看在可触及项目内经营的商户；平台合计与未归属营业额只给能看全平台的人。
        AnalyticsController controller = controller();
        analyticsRepository.rentToSalesStub = new AnalyticsRecords.RentToSalesAggregate(List.of(
                new AnalyticsRecords.RentToSalesMerchantRow("m_a", "餐饮A", "catering", 120000L, 500000L),
                new AnalyticsRecords.RentToSalesMerchantRow("m_b", "餐饮B", "catering", 50000L, 200000L)),
                250000L, List.of(
                new AnalyticsRecords.RentToSalesMerchantProjectRow("m_a", "餐饮A", "catering", "org_a", 120000L, 500000L),
                new AnalyticsRecords.RentToSalesMerchantProjectRow("m_b", "餐饮B", "catering", "org_b", 50000L, 200000L)));
        analyticsRepository.merchantsOperatingIn.put("org_a", Set.of("m_a"));
        analyticsRepository.merchantsOperatingIn.put("org_b", Set.of("m_b"));

        // 普通员工（本人项目 org_a）：只有 m_a，业态行只由 m_a 并出；没有平台合计，未归属营业额为 0
        actAsStaff(plainRole("contract.view"));
        var own = controller.rentToSales("2099-09", null).data();
        assertThat(own.byMerchant()).extracting(AnalyticsRecords.RentToSalesRow::key).containsExactly("m_a");
        assertThat(own.byMerchantType())
                .extracting(AnalyticsRecords.RentToSalesRow::key, AnalyticsRecords.RentToSalesRow::rentCent, AnalyticsRecords.RentToSalesRow::salesCent)
                .containsExactly(tuple("catering", 120000L, 500000L));
        assertThat(own.platform()).isNull();
        assertThat(own.unattributedSalesCent()).isZero();
        assertThat(own.note()).isEqualTo("仅含您可查看项目内经营的商户，不含平台合计与未归属营业额");

        // 只勾了 org_b、没有其他来源：只有 m_b
        actAsStaff(tickedRole("org_b", "contract.view"));
        var ticked = controller.rentToSales("2099-09", null).data();
        assertThat(ticked.byMerchant()).extracting(AnalyticsRecords.RentToSalesRow::key).containsExactly("m_b");
        assertThat(ticked.platform()).isNull();
        assertThat(ticked.unattributedSalesCent()).isZero();

        // 勾全部的持有人：照旧两行、平台合计（分母含未归属营业额）与未归属营业额原值
        actAsStaff(allProjectsRole("contract.view"));
        var all = controller.rentToSales("2099-09", null).data();
        assertThat(all.byMerchant()).extracting(AnalyticsRecords.RentToSalesRow::key).containsExactly("m_a", "m_b");
        assertThat(all.platform().rentCent()).isEqualTo(170000L);
        assertThat(all.platform().salesCent()).isEqualTo(950000L);
        assertThat(all.unattributedSalesCent()).isEqualTo(250000L);
    }

    @Test
    void reviewLocksFollowReachableProjects() {
        AnalyticsController controller = controller();
        analyticsRepository.reviewLocks.add(reviewLock("lock_a", "org_a"));
        analyticsRepository.reviewLocks.add(reviewLock("lock_b", "org_b"));
        analyticsRepository.reviewLocks.add(reviewLock("lock_none", null));

        // 普通员工：只见本人项目的锁
        actAsStaff(plainRole("analytics.review.lock"));
        assertThat(controller.listReviewLocks().data().items())
                .extracting(AnalyticsRecords.BusinessReviewLockRecord::id).containsExactly("lock_a");
        // 只勾了 org_b：见 org_b 的锁，本人项目的不出；另有普通来源时加上本人项目
        actAsStaff(tickedRole("org_b", "analytics.review.lock"));
        assertThat(controller.listReviewLocks().data().items())
                .extracting(AnalyticsRecords.BusinessReviewLockRecord::id).containsExactly("lock_b");
        actAsStaff(tickedRole("org_b", "analytics.review.lock"), plainRole("analytics.review.lock"));
        assertThat(controller.listReviewLocks().data().items())
                .extracting(AnalyticsRecords.BusinessReviewLockRecord::id).containsExactly("lock_a", "lock_b");
        // 平台管理员：三把（含项目为空的）
        actAs("platform_admin", null, plainRole("analytics.review.lock"));
        assertThat(controller.listReviewLocks().data().items())
                .extracting(AnalyticsRecords.BusinessReviewLockRecord::id).containsExactly("lock_a", "lock_b", "lock_none");

        // 新建：只勾了 org_b、没有其他来源的人，本人项目不在可触及范围内——被拒、不落库
        actAsStaff(tickedRole("org_b", "analytics.review.lock"));
        assertDenied(() -> controller.createReviewLock(new BusinessReviewLockRequest("m737-lock-denied", "all", "月度复盘", 3)),
                "CROSS_ORG_FORBIDDEN", "本人所属项目不在该权限可查看的项目内，不能锁定经营复盘");
        assertThat(analyticsRepository.reviewLocks).hasSize(3);
        // 普通员工新建：锁建在本人项目
        actAsStaff(plainRole("analytics.review.lock"));
        assertThat(controller.createReviewLock(new BusinessReviewLockRequest("m737-lock-own", "all", "月度复盘", 3)).data().projectId())
                .isEqualTo("org_a");
        assertThat(analyticsRepository.reviewLocks).hasSize(4);
    }

    private static AnalyticsRecords.BusinessReviewLockRecord reviewLock(String id, String projectId) {
        return new AnalyticsRecords.BusinessReviewLockRecord(
                id, projectId, "all", "月度复盘", 3, "usr_other", Instant.now(FIXED_CLOCK), id);
    }

    private AnalyticsController controller() {
        service.setAuthorizationService(authorizationService);
        var exportFiles = mock(com.complex.platform.security.ExportFileService.class);
        when(exportFiles.create(any(), any(), any(), any(), any()))
                .thenReturn(new com.complex.platform.security.ExportFileService.ExportFile("exp_test", "月度经营对比.pdf", new byte[0]));
        var operations = new com.complex.platform.evidence.AuditedOperationExecutor(null, mock(com.complex.platform.evidence.AuditEventService.class));
        var segments = mock(AnalyticsProjectSegmentQueries.class);
        when(segments.projects()).thenReturn(List.of("org_a", "org_b", "org_c").stream().map(id -> new AnalyticsRecords.ProjectOption(id, id)).toList());
        when(segments.latestSnapshotDate(any(), any())).thenAnswer(call -> call.getArgument(1));
        return new AnalyticsController(service, authorizationService, mock(OperatingParamsService.class), exportFiles, operations,
                new ProjectDashboards(authorizationService, service, analyticsRepository, segments, mock(AmusementBusinessDayAnalytics.class),
                        new com.complex.platform.common.BusinessDayResolver(), operations, FIXED_CLOCK), new com.complex.platform.common.BusinessDayResolver());
    }

    /** 归属 org_a 的账号经给定角色持有各角色所列的权限码，并以其身份登录。 */
    private void actAs(String accountType, String merchantId, RoleRecord... roles) {
        when(accessRepository.permissionExists(anyString())).thenReturn(true);
        when(accessRepository.findProjectOrganizationIds()).thenReturn(Set.of("org_a", "org_b", "org_c"));
        List<AccessRepository.PermissionEffect> effects = new ArrayList<>();
        for (RoleRecord role : roles) {
            when(accessRepository.findRoleById(role.id())).thenReturn(Optional.of(role));
            for (String code : role.permissionCodes()) {
                effects.add(new AccessRepository.PermissionEffect("usr_m737", code, AccessRepository.Effect.GRANT,
                        AccessRepository.Source.ROLE, role.id(), null, null, false, false));
            }
        }
        when(accessRepository.findPermissionEffects(eq("usr_m737"), any())).thenReturn(effects);
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new AccessActor("usr_m737", "usr_m737", accountType, "org_a", merchantId, "active"), "token", List.of()));
    }

    private void actAsStaff(RoleRecord... roles) {
        actAs("staff", null, roles);
    }

    /** 普通角色：两项勾选都没有，权限只到本人项目。 */
    private static RoleRecord plainRole(String... codes) {
        return role("role_plain", "active", false, List.of(), codes);
    }

    /** 勾了「可以查看全部项目」的角色。 */
    private static RoleRecord allProjectsRole(String... codes) {
        return role("role_all", "active", true, List.of(), codes);
    }

    /** 只逐个勾选了一个项目的角色。 */
    private static RoleRecord tickedRole(String projectId, String... codes) {
        return role("role_ticked", "active", false, List.of(projectId), codes);
    }

    private static RoleRecord role(String id, String status, boolean viewAll, List<String> ticked, String... codes) {
        return new RoleRecord(id, id, null, "project", status, Instant.parse("2026-06-14T00:00:00Z"),
                List.of(codes), null, viewAll, ticked);
    }

    private static void assertDenied(ThrowingCallable call, String code, String message) {
        assertThatThrownBy(call).isInstanceOfSatisfying(ApiException.class, e -> {
            assertThat(e.status()).isEqualTo(org.springframework.http.HttpStatus.FORBIDDEN);
            assertThat(e.code()).isEqualTo(code);
            assertThat(e.getMessage()).isEqualTo(message);
        });
    }

    private static final class InMemoryAnalyticsRepository implements AnalyticsRepository {
        // V220 招商漏斗 fake:默认空漏斗 + 零营业额(比率分母 0 → ETL 不产出比率行)。

        // P1c 租售比取数桩:测试注入固定聚合(null=默认空)。
        AnalyticsRecords.RentToSalesAggregate rentToSalesStub;

        @Override
        public AnalyticsRecords.RentToSalesAggregate rentToSales(String period) {
            return rentToSalesStub != null ? rentToSalesStub
                    : new AnalyticsRecords.RentToSalesAggregate(java.util.List.of(), 0L, java.util.List.of());
        }
        public AnalyticsRecords.LeasingFunnel leasingFunnel(LocalDate businessDate, String windowDomain) {
            return new AnalyticsRecords.LeasingFunnel(0, 0, 0);
        }
        public BigDecimal sumThirdpartyTurnoverCents(LocalDate businessDate, String windowDomain) {
            return BigDecimal.ZERO;
        }

        // V221 归因口径规则:fake 返回空/ null → 触发聚合的 gross+net_deduct 兜底,等价于改造前硬编码口径(net 值不变)。
        public java.util.List<AnalyticsRecords.MerchantRevenueAttributionRule> listRevenueAttributionRules() {
            return java.util.List.of();
        }
        public AnalyticsRecords.MerchantRevenueAttributionRule findDefaultAttributionRule(String revenueSource) {
            return null;
        }
        public AnalyticsRecords.MerchantRevenueAttributionRule upsertRevenueAttributionRule(
                AnalyticsRecords.MerchantRevenueAttributionRule rule, String updatedBy, java.time.Instant now) {
            return rule;
        }

        Map<String, Map<String, BigDecimal>> arAging = Map.of();
        BigDecimal arCollected = BigDecimal.ZERO;
        BigDecimal arReceivableMtd = BigDecimal.ZERO;

        public Map<String, Map<String, BigDecimal>> arOverdueAgingByMerchant(LocalDate asOf) {
            return arAging;
        }

        public BigDecimal arCollectedCentsBetween(java.time.Instant start, java.time.Instant end) {
            return arCollected;
        }

        public BigDecimal arReceivableDueCentsBetween(LocalDate monthStart, LocalDate endExclusive) {
            return arReceivableMtd;
        }

        public java.util.List<AnalyticsRecords.ArDebtorRow> listOverdueDebtors(LocalDate asOf, String bucket, int limit, int offset,
                java.util.Collection<String> projectIds) {
            return java.util.List.of();
        }

        AnalyticsRecords.OccupancyAreas occupancy = new AnalyticsRecords.OccupancyAreas(
                BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO);
        long expiringContracts = 0;

        public Map<String, AnalyticsRecords.OccupancyAreas> occupancyAreasByProject(LocalDate asOf) {
            return Map.of("", occupancy);
        }

        public Map<String, AnalyticsRecords.ParkingDayFacts> parkingDayFacts(LocalDate businessDate) {
            return Map.of();
        }

        public long countExpiringContracts(LocalDate asOf, int windowDays) {
            return expiringContracts;
        }

        public java.util.List<AnalyticsRecords.VacantSpaceRow> listVacantSpaces(LocalDate asOf, int limit, int offset,
                java.util.Collection<String> projectIds) {
            return java.util.List.of();
        }

        public java.util.List<AnalyticsRecords.ExpiringContractRow> listExpiringContracts(LocalDate asOf, int windowDays, int limit, int offset,
                java.util.Collection<String> projectIds) {
            return java.util.List.of();
        }

        java.util.Map<LocalDate, java.util.Map<String, java.math.BigDecimal>> monthlySnapshots = java.util.Map.of();

        java.util.List<AnalyticsRecords.HolidayPeriod> holidayPeriods = java.util.List.of();
        java.util.Map<String, java.util.Map<String, java.math.BigDecimal>> rangeAggregates = java.util.Map.of();

        public java.util.List<AnalyticsRecords.HolidayPeriod> listHolidayPeriods(Integer year) {
            return holidayPeriods;
        }

        public AnalyticsRecords.HolidayPeriod upsertHolidayPeriod(String holidayName, int holidayYear,
                LocalDate startDate, LocalDate endDate, String source, java.time.Instant now) {
            return new AnalyticsRecords.HolidayPeriod(holidayName, holidayYear, startDate, endDate, source, now);
        }

        public boolean isWithinHoliday(LocalDate businessDate) {
            return false;
        }

        public java.util.Map<String, java.math.BigDecimal> aggregateRange(LocalDate start, LocalDate end,
                java.util.List<String> sumKeys, java.util.List<String> lastKeys) {
            return rangeAggregates.getOrDefault(start + "|" + end, java.util.Map.of());
        }

        public void refreshMerchantSummaries(LocalDate businessDate, java.time.Instant now) {
        }

        public void syncMetricDefinitions(java.util.List<AnalyticsRecords.MetricDefinitionSyncRow> rows, java.time.Instant now) {
        }

        public void insertMetricAnomaly(String id, String metricKey, String domain, String riskLevel,
                java.math.BigDecimal observedValue, java.math.BigDecimal expectedValue, String summary, java.time.Instant detectedAt) {
        }

        public AnalyticsRecords.AnomalyConfig readAnomalyConfig() {
            return new AnalyticsRecords.AnomalyConfig(
                    new java.math.BigDecimal("0.5"), new java.math.BigDecimal("0.8"), null, null, true, null, null);
        }

        public java.util.List<AnalyticsRecords.NotificationWindow> listNotificationWindows() {
            return java.util.List.of();
        }

        public AnalyticsRecords.NotificationWindow upsertNotificationWindow(String windowKey, int days, Integer minDays, Integer maxDays,
                String description, String updatedBy, java.time.Instant now) {
            return new AnalyticsRecords.NotificationWindow(windowKey, days, minDays, maxDays, description, updatedBy, now);
        }

        public AnalyticsRecords.AiThresholds readAiThresholds() {
            return new AnalyticsRecords.AiThresholds(
                    new java.math.BigDecimal("0.60"), new java.math.BigDecimal("0.20"), null, null);
        }

        public AnalyticsRecords.AiThresholds upsertAiThresholds(java.math.BigDecimal minConfidence,
                java.math.BigDecimal benchmarkDeviation, String updatedBy, java.time.Instant now) {
            return new AnalyticsRecords.AiThresholds(minConfidence, benchmarkDeviation, updatedBy, now);
        }

        public AnalyticsRecords.AnomalyConfig upsertAnomalyConfig(java.math.BigDecimal surgePct, java.math.BigDecimal highPct,
                java.math.BigDecimal minPct, java.math.BigDecimal maxPct,
                boolean enabled, String updatedBy, java.time.Instant now) {
            return new AnalyticsRecords.AnomalyConfig(surgePct, highPct, minPct, maxPct, enabled, updatedBy, now);
        }

        public void rollupMonthlySnapshots(LocalDate monthFirst, LocalDate upTo,
                java.util.List<String> sumKeys, java.util.List<String> lastKeys, java.time.Instant now) {
        }

        public java.util.Map<String, java.math.BigDecimal> readMonthlySnapshots(LocalDate monthFirst) {
            return monthlySnapshots.getOrDefault(monthFirst, java.util.Map.of());
        }

        public AnalyticsRecords.WorkOrderSla workOrderSla(java.time.Instant start, java.time.Instant end, java.time.Instant asOf) {
            return new AnalyticsRecords.WorkOrderSla(null, null, 0, 0, 0);
        }

        public AnalyticsRecords.WorkOrderSla merchantWorkOrderSla(java.time.Instant start, java.time.Instant end, java.time.Instant asOf) {
            return new AnalyticsRecords.WorkOrderSla(null, null, 0, 0, 0);
        }

        public java.util.List<AnalyticsRecords.OverdueWorkOrderRow> listOverdueMerchantWorkOrders(
                java.time.Instant start, java.time.Instant end, java.time.Instant asOf, int limit, int offset,
                java.util.Collection<String> projectIds) {
            return java.util.List.of();
        }

        public java.util.List<AnalyticsRecords.OverdueWorkOrderRow> listOverdueWorkOrders(
                java.time.Instant start, java.time.Instant end, java.time.Instant asOf, int limit, int offset,
                java.util.Collection<String> projectIds) {
            return java.util.List.of();
        }

        public java.util.Map<String, java.math.BigDecimal> energyConsumptionByType(java.time.Instant start, java.time.Instant end) {
            return java.util.Map.of();
        }

        public long countAbnormalReadings(java.time.Instant start, java.time.Instant end) {
            return 0;
        }

        public java.util.List<AnalyticsRecords.AbnormalReadingRow> listAbnormalReadings(
                java.time.Instant start, java.time.Instant end, int limit, int offset,
                java.util.Collection<String> projectIds) {
            return java.util.List.of();
        }

        private final Map<String, String> projectEntityMap = new LinkedHashMap<>();
        private final Map<String, String> projectNames = new LinkedHashMap<>();
        private final List<MetricDefinitionRecord> metricDefinitions = new ArrayList<>();
        private DashboardSnapshotRecord dashboardSnapshot;
        private final List<BusinessMetricSnapshotRecord> businessMetricSnapshots = new ArrayList<>();
        private final List<MerchantSummaryRecord> merchantSummaries = new ArrayList<>();
        private final List<MerchantHealthScoreRecord> merchantHealthScores = new ArrayList<>();
        private final List<MetricAnomalyRecord> metricAnomalies = new ArrayList<>();
        private final List<RiskRuleRecord> riskRules = new ArrayList<>();
        private final Map<String, RiskAlertRecord> riskAlerts = new LinkedHashMap<>();
        private final List<AiQualityTaskRecord> aiQualityTasks = new ArrayList<>();
        private final List<AiQualityResultRecord> aiQualityResults = new ArrayList<>();
        private final List<CustomerIntentRecord> customerIntents = new ArrayList<>();
        private final List<RobotMetricRecord> robotMetrics = new ArrayList<>();
        private final List<StaffServiceScoreRecord> staffServiceScores = new ArrayList<>();
        private boolean failAiQualityResults;
        // 测试钩子：非 null 时把保存的风险预警 riskLevel 强制改写，用于验证双写映射分支（如 medium→suspicious）。
        private String overrideSavedRiskLevel;
        private int riskAlertSaveCount;
        private int riskAlertUpdateCount;
        private int aiQualityTaskSaveCount;
        private int aiQualityResultSaveCount;

        @Override
        public Map<String, String> projectBusinessEntityMap() {
            return projectEntityMap;
        }

        public Map<String, String> projectNames() {
            return projectNames;
        }

        @Override
        public List<AiQualityResultRecord> listAiQualityResults() {
            if (failAiQualityResults) {
                throw new IllegalStateException("analytics store unavailable");
            }
            return aiQualityResults;
        }

        @Override
        public List<AiQualityTaskRecord> listAiQualityTasks() {
            return aiQualityTasks;
        }

        @Override
        public AiQualityTaskRecord saveAiQualityTask(AiQualityTaskRecord task) {
            aiQualityTaskSaveCount += 1;
            aiQualityTasks.add(0, task);
            return task;
        }

        @Override
        public AiQualityResultRecord saveAiQualityResult(AiQualityResultRecord result) {
            aiQualityResultSaveCount += 1;
            aiQualityResults.add(0, result);
            return result;
        }

        @Override
        public List<CustomerIntentRecord> listCustomerIntents() {
            return customerIntents;
        }

        @Override
        public DashboardSnapshotRecord getP0OverviewDashboard() {
            return dashboardSnapshot;
        }

        @Override
        public List<BusinessMetricSnapshotRecord> listBusinessMetricSnapshots() {
            return businessMetricSnapshots;
        }

        @Override
        public List<MerchantHealthScoreRecord> listMerchantHealthScores() {
            return merchantHealthScores;
        }

        @Override
        public List<MerchantSummaryRecord> listAnalyticsMerchants() {
            return merchantSummaries;
        }

        @Override
        public List<MetricAnomalyRecord> listMetricAnomalies() {
            return metricAnomalies;
        }

        @Override
        public java.util.Optional<MetricAnomalyRecord> findMetricAnomalyById(String id) {
            return metricAnomalies.stream().filter(a -> a.id().equals(id)).findFirst();
        }

        @Override
        public java.util.Optional<MetricAnomalyRecord> findMetricAnomalyByIdForUpdate(String id) {
            return findMetricAnomalyById(id);
        }

        @Override
        public MetricAnomalyRecord updateMetricAnomalyDisposition(String id, String status, String note,
                String disposedBy, java.time.Instant disposedAt, String escalatedAlertId,
                java.time.Instant resolvedAt) {
            for (int i = 0; i < metricAnomalies.size(); i++) {
                MetricAnomalyRecord a = metricAnomalies.get(i);
                if (a.id().equals(id)) {
                    MetricAnomalyRecord updated = new MetricAnomalyRecord(
                            a.id(), a.metricKey(), a.domain(), a.riskLevel(), a.observedValue(),
                            a.expectedValue(), a.summary(), status, a.detectedAt(), resolvedAt,
                            note, disposedBy, disposedAt, escalatedAlertId);
                    metricAnomalies.set(i, updated);
                    return updated;
                }
            }
            throw new IllegalStateException("anomaly not found: " + id);
        }

        @Override
        public List<MetricDefinitionRecord> listMetricDefinitions() {
            return metricDefinitions;
        }

        @Override
        public List<RiskAlertRecord> listRiskAlerts() {
            return new ArrayList<>(riskAlerts.values());
        }

        // M737：复盘锁存进内存，读回与 Jdbc 同谓词（projectScope 为空见全量，否则只出该项目）。
        final List<AnalyticsRecords.BusinessReviewLockRecord> reviewLocks = new ArrayList<>();

        @Override
        public AnalyticsRecords.BusinessReviewLockRecord saveReviewLock(AnalyticsRecords.BusinessReviewLockRecord lock) {
            reviewLocks.add(lock);
            return lock;
        }

        @Override
        public List<AnalyticsRecords.BusinessReviewLockRecord> listReviewLocks(String projectScope) {
            return reviewLocks.stream()
                    .filter(lock -> projectScope == null || projectScope.equals(lock.projectId())).toList();
        }

        // M737：项目 → 在该项目经营的商户（测试注入）。
        final Map<String, Set<String>> merchantsOperatingIn = new LinkedHashMap<>();

        public Set<String> listMerchantIdsOperatingIn(java.util.Collection<String> projectIds) {
            Set<String> ids = new java.util.HashSet<>();
            projectIds.forEach(projectId -> ids.addAll(merchantsOperatingIn.getOrDefault(projectId, Set.of())));
            return ids;
        }

        @Override
        public RiskAlertRecord saveRiskAlert(RiskAlertRecord alert) {
            riskAlertSaveCount += 1;
            RiskAlertRecord stored = overrideSavedRiskLevel == null
                    ? alert
                    : new RiskAlertRecord(
                            alert.id(), alert.ruleId(), alert.alertType(), overrideSavedRiskLevel,
                            alert.objectType(), alert.objectId(), alert.summary(), alert.status(),
                            alert.operatorNote(), alert.evidenceAttachmentIds(), alert.idempotencyKey(),
                            alert.createdAt(), alert.resolvedAt(), alert.updatedAt());
            riskAlerts.put(stored.id(), stored);
            return stored;
        }

        @Override
        public Optional<RiskAlertRecord> findRiskAlertById(String id) {
            return Optional.ofNullable(riskAlerts.get(id));
        }

        @Override
        public RiskAlertRecord updateRiskAlert(RiskAlertRecord alert) {
            riskAlertUpdateCount += 1;
            riskAlerts.put(alert.id(), alert);
            return alert;
        }

        @Override
        public List<RiskRuleRecord> listRiskRules() {
            return riskRules;
        }

        @Override
        public List<RobotMetricRecord> listRobotMetrics() {
            return robotMetrics;
        }

        @Override
        public List<StaffServiceScoreRecord> listStaffServiceScores() {
            return staffServiceScores;
        }

        // --- T12 看板真实聚合 / 行级隔离（内存实现，用 metricSnapshots 模拟 ETL 落地的快照） ---
        // key = scope|metricKey（scope=null 用 "__platform__"），value = actual_value。
        private final Map<String, Map<String, BigDecimal>> metricSnapshots = new LinkedHashMap<>();
        private LocalDate etlBusinessDate;

        @Override
        public Map<String, BigDecimal> readMetricSnapshots(LocalDate businessDate, String scope) {
            String key = scope == null ? "__platform__" : scope;
            return new LinkedHashMap<>(metricSnapshots.getOrDefault(key, Map.of()));
        }

        @Override
        public Optional<LocalDate> latestEtlBusinessDate(String scope) {
            return Optional.ofNullable(etlBusinessDate);
        }

        // project 口径快照：key = projectId，value = metricKey -> actual_value（与平台/商户口径分桶存储）。
        private final Map<String, Map<String, BigDecimal>> projectSnapshots = new LinkedHashMap<>();

        @Override
        public void upsertMetricSnapshot(
                com.complex.platform.analytics.AnalyticsRecords.MetricSnapshotKey snapshotKey,
                BigDecimal actualValue,
                String projectionMethod,
                Instant createdAt
        ) {
            etlBusinessDate = snapshotKey.businessDate();
            if ("project".equals(snapshotKey.segmentType())) {
                projectSnapshots.computeIfAbsent(snapshotKey.segmentId(), ignored -> new LinkedHashMap<>())
                        .put(snapshotKey.metricKey(), actualValue);
                return;
            }
            String scope = "merchant".equals(snapshotKey.segmentType()) ? snapshotKey.segmentId() : "__platform__";
            metricSnapshots.computeIfAbsent(scope, ignored -> new LinkedHashMap<>())
                    .put(snapshotKey.metricKey(), actualValue);
        }

        @Override
        public List<String> listProjectIdsWithEtlSnapshot(LocalDate businessDate) {
            return new ArrayList<>(projectSnapshots.keySet());
        }

        @Override
        public Map<String, BigDecimal> readProjectMetricSnapshots(LocalDate businessDate, String projectId) {
            return new LinkedHashMap<>(projectSnapshots.getOrDefault(projectId, Map.of()));
        }

        @Override
        public BigDecimal sumTicketRevenueCents(LocalDate businessDate, String windowDomain) {
            return BigDecimal.ZERO;
        }

        @Override
        public BigDecimal sumTicketRefundCents(LocalDate businessDate, String windowDomain) {
            return BigDecimal.ZERO;
        }

        @Override
        public Map<String, BigDecimal> sumBarRevenueCentsByMerchant(LocalDate businessDate, String windowDomain) {
            return Map.of();
        }

        @Override
        public Map<String, BigDecimal> sumBarRefundCentsByMerchant(LocalDate businessDate, String windowDomain) {
            return Map.of();
        }

        @Override
        public Map<String, BigDecimal> sumTicketBarShareCentsByMerchant(LocalDate businessDate, String windowDomain) {
            return Map.of();
        }

        @Override
        public Map<String, BigDecimal> sumTicketAmusementShareCentsByMerchant(LocalDate businessDate, String windowDomain) {
            return Map.of();
        }

        @Override
        public Map<String, BigDecimal> sumTicketAllocatedRevenueByMerchant(LocalDate businessDate, String windowDomain) {
            return Map.of();
        }

        @Override
        public Map<String, BigDecimal> sumTicketRefundByMerchant(LocalDate businessDate, String windowDomain) {
            return Map.of();
        }

        @Override
        public Map<String, BigDecimal> sumContractRentReceivableByMerchant(LocalDate businessDate, String windowDomain) {
            return Map.of();
        }

        @Override
        public BigDecimal countAmusementVerificationSuccess(LocalDate businessDate) {
            return BigDecimal.ZERO;
        }

        @Override
        public Map<String, BigDecimal> countTicketVerificationSuccessByMerchant(LocalDate businessDate) {
            return Map.of();
        }

        final Map<Integer, Long> hourlyTraffic = new LinkedHashMap<>();
        // M737：记下最近一次分时客流取数用的商户范围（空＝平台口径）。
        Optional<String> hourlyTrafficScope;

        @Override
        public Map<Integer, Long> hourlyTrafficCounts(LocalDate businessDate, Optional<String> merchantScope) {
            hourlyTrafficScope = merchantScope;
            return hourlyTraffic;
        }

        final Map<String, OperatingParamsRecord> operatingParams = new LinkedHashMap<>();

        @Override
        public Optional<OperatingParamsRecord> findOperatingParams(String projectId) {
            return Optional.ofNullable(operatingParams.get(projectId));
        }

        @Override
        public List<OperatingParamsRecord> listOperatingParams() {
            return new ArrayList<>(operatingParams.values());
        }

        @Override
        public OperatingParamsRecord upsertOperatingParams(OperatingParamsRecord record) {
            operatingParams.put(record.projectId(), record);
            return record;
        }

        @Override
        public Map<String, BigDecimal> countTicketIssuedByMerchant(LocalDate businessDate) {
            return Map.of();
        }

        @Override
        public BigDecimal countNewMembers(LocalDate businessDate) {
            return BigDecimal.ZERO;
        }

        @Override
        public Map<String, BigDecimal> sumInventoryBalanceByMerchant() {
            return Map.of();
        }

        @Override
        public Map<String, BigDecimal> countLowStockByMerchant() {
            return Map.of();
        }

        @Override
        public BigDecimal countPendingReview() {
            return BigDecimal.ZERO;
        }

        @Override
        public long countMerchantsWithEtlSnapshot(LocalDate businessDate) {
            // 内存模拟：非平台 scope 且有快照的去重商户数。
            return metricSnapshots.entrySet().stream()
                    .filter(e -> !"__platform__".equals(e.getKey()))
                    .filter(e -> !e.getValue().isEmpty())
                    .count();
        }
    }



    private static final class CapturingLocalLlmClient implements LocalLlmClient {
        private String lastSourceText;
        private LocalLlmSuggestion nextSuggestion = LocalLlmSuggestion.unavailable("disabled", "local-model");

        @Override
        public LocalLlmSuggestion suggestQuality(String sourceType, String sourceId, String redactedText) {
            lastSourceText = redactedText;
            return nextSuggestion;
        }
    }

    private static final class InMemoryAuditEventRepository implements AuditEventRepository {
        private final List<AuditEvent> events = new ArrayList<>();

        @Override
        public AuditEvent save(AuditEvent event) {
            events.add(event);
            return event;
        }

        @Override
        public List<AuditEvent> searchOperationEvents(String businessType, String businessId, String actorId,
                String eventName, Instant from, Instant to, int limit, String merchantScope) {
            List<AuditEvent> filtered = new ArrayList<>();
            for (AuditEvent e : events) {
                if (businessType != null && !businessType.equals(e.businessType())) { continue; }
                if (businessId != null && !businessId.equals(e.businessId())) { continue; }
                if (eventName != null && !eventName.equals(e.eventName())) { continue; }
                filtered.add(e);
            }
            java.util.Collections.reverse(filtered); // 近似 occurred_at DESC:反转插入顺序,时间戳相同也稳定。
            return filtered;
        }
    }
}
