package com.complex.platform.analytics;

// 文件版本：V0.01

import com.complex.platform.access.AuditDataWindow;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.analytics.AnalyticsRecords.HourlyTrafficBucket;
import com.complex.platform.analytics.AnalyticsRecords.HourlyTrafficResponse;
import com.complex.platform.analytics.AnalyticsRecords.MetricValue;
import com.complex.platform.analytics.AnalyticsRecords.OverviewResponse;
import com.complex.platform.analytics.AnalyticsRecords.ProjectOption;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.Strings;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.IntStream;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * 第十八批 EO 段第 486 条 486-R1（PGM:448「项目级操作人员只看本项目范围内的 KPI……全平台合计只给平台管理员和勾选了「可以查看全部项目」的人看；只逐个
 * 勾选了项目的人，只能分别查看被选中项目各自的数据。」；BSM:1852）：经营看板一次看一个综合体，数值取该综合体的项目段快照，不给几个综合体的合计。
 * 看哪一个由 {@link #select} 定，看板、同页明细与指标明细共用。
 */
@Component
class ProjectDashboards {

    /** 来源没有综合体归属、只出全平台合计的指标（第 488 条补上归属后，有项目段的值就照常显示）。 */
    private static final Set<String> PLATFORM_ONLY = Set.of(DashboardAggregationJob.MEMBER_NEW, DashboardAggregationJob.RISK_PENDING_REVIEW,
            DashboardAggregationJob.MWO_HANDLE_HOURS_P50, DashboardAggregationJob.MWO_OVERDUE_RATE, DashboardAggregationJob.MWO_BACKLOG,
            DashboardAggregationJob.REVENUE_THIRDPARTY, DashboardAggregationJob.LEASING_RENT_TO_SALES);

    /** 看板范围：projectId 为空＝全平台合计；projects 是本人可以换着看的综合体。 */
    record Selection(String projectId, String projectName, List<ProjectOption> projects) {
    }

    private final AuthorizationService authorization;
    private final AnalyticsService service;
    private final AnalyticsRepository repository;
    private final AnalyticsProjectSegmentQueries segments;
    private final AmusementBusinessDayAnalytics amusementDays;
    private final BusinessDayResolver days;
    private final AuditedOperationExecutor operations;
    private final Clock clock;

    @Autowired
    ProjectDashboards(AuthorizationService authorization, AnalyticsService service, AnalyticsRepository repository,
            AnalyticsProjectSegmentQueries segments, AmusementBusinessDayAnalytics amusementDays, BusinessDayResolver days,
            AuditedOperationExecutor operations) {
        this(authorization, service, repository, segments, amusementDays, days, operations, Clock.systemUTC());
    }

    ProjectDashboards(AuthorizationService authorization, AnalyticsService service, AnalyticsRepository repository,
            AnalyticsProjectSegmentQueries segments, AmusementBusinessDayAnalytics amusementDays, BusinessDayResolver days,
            AuditedOperationExecutor operations, Clock clock) {
        this.authorization = authorization;
        this.service = service;
        this.repository = repository;
        this.segments = segments;
        this.amusementDays = amusementDays;
        this.days = days;
        this.operations = operations;
        this.clock = clock;
    }

    /** 当前账号按综合体看；带商户归属、派驻酒吧、外包账号、处于外审时段的照旧走原来的范围（外审按时段放开归第 643 条）。 */
    boolean byProject() {
        return AuditDataWindow.current().isEmpty() && authorization.currentMerchantIdQuietly().isEmpty()
                && !authorization.isOutsourcedVendor(authorization.currentActor());
    }

    /**
     * 没指定综合体：能看全平台的人不限定；其余人看本人所属的，所属的不在可看清单里时取清单第一个（启用在前、按名称）。指定了只认清单里的。
     * 可触及编号里可能有公司编号，清单一律与综合体表取交集。
     */
    Selection select(AuthorizationService.ProjectReach reach, String projectId) {
        boolean whole = reach.platformAdmin() || reach.allProjects();
        List<ProjectOption> options = segments.projects().stream().filter(project -> reach.covers(project.id())).toList();
        String wanted = Strings.trimToNull(projectId);
        if (wanted == null && whole) {
            return new Selection(null, null, options);
        }
        String preferred = wanted == null ? reach.ownProject() : wanted;
        ProjectOption chosen = options.stream().filter(project -> project.id().equals(preferred)).findFirst()
                .or(() -> wanted == null ? options.stream().findFirst() : Optional.empty())
                .orElseThrow(() -> wanted != null && whole ? ApiException.notFound("PROJECT_NOT_FOUND", "综合体不存在")
                        : ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", wanted == null ? "您没有可以查看的综合体" : "您不能查看这个综合体的数据"));
        return new Selection(chosen.id(), chosen.name(), options);
    }

    /** 总控（domain 为空）与分域看板。 */
    OverviewResponse overview(Selection selection, String domain, LocalDate requestedDate) {
        if (selection.projectId() == null) {
            OverviewResponse platform = domain == null ? service.overview(Optional.empty(), requestedDate)
                    : service.dashboardDomain(domain, Optional.empty());
            return new OverviewResponse(platform.asOf(), platform.scope(), platform.businessDate(), platform.metrics(), null, null,
                    selection.projects());
        }
        AuditedOperation operation = domain == null
                ? AuditedOperation.of("analytics.dashboard_viewed", "analytics.dashboard_view_failed", "analytics.dashboard.view",
                        "analytics_dashboard_snapshot")
                : AuditedOperation.of("analytics.dashboard_domain.viewed", "analytics.dashboard_domain.view_failed", "analytics.dashboard.view",
                        "analytics_dashboard_snapshot");
        return operations.readSingle(operation, () -> projectOverview(selection, domain, requestedDate), item -> selection.projectId());
    }

    private OverviewResponse projectOverview(Selection selection, String domain, LocalDate requestedDate) {
        Instant now = Instant.now(clock);
        String projectId = selection.projectId();
        LocalDate date = businessDate(projectId, requestedDate, now);
        Map<String, BigDecimal> values = new LinkedHashMap<>(repository.readProjectMetricSnapshots(date, projectId));
        if (requestedDate == null) {
            // 585-R2：别的综合体先换日后，存量只写在最新一天；本综合体还没换日也取那一天的，才与同页实时明细一致。
            repository.readProjectMetricSnapshots(days.latestBusinessDate(now), projectId).forEach((key, value) -> {
                if (DashboardAggregationJob.STOCK_KEYS.contains(key)) {
                    values.put(key, value);
                }
            });
        }
        Map<String, MetricValue> metrics = new LinkedHashMap<>();
        for (AnalyticsService.MetricCatalogEntry entry : AnalyticsService.METRIC_CATALOG) {
            String key = entry.metricCode();
            if (domain != null && !domain.equals(entry.domain())) {
                continue;
            }
            if ("supply.received".equals(key)) {
                List<Map<String, Object>> groups = repository.purchaseReceivedGroups(start(date), end(date), List.of(projectId), null);
                metrics.put(key, new MetricValue(null, entry.unit(), groups.isEmpty() ? "当日无采购到货" : null, Map.of("groups", groups)));
            } else if (DashboardAggregationJob.RISK_MANUAL_BACKFILL.equals(key)) {
                Map<String, Long> counts = segments.manualBackfillStatusCounts(start(date), end(date), projectId);
                metrics.put(key, new MetricValue(BigDecimal.valueOf(counts.values().stream().mapToLong(Long::longValue).sum()), entry.unit(), null,
                        Map.of("statusCounts", counts)));
            } else if (values.get(key) == null) {
                metrics.put(key, MetricValue.unavailable(PLATFORM_ONLY.contains(key) ? "本指标只有全平台合计" : "该综合体当日没有这项数据"));
            } else {
                metrics.put(key, AnalyticsService.confirmedRevenueMetric(key, values.get(key), entry.unit(), null));
            }
        }
        return new OverviewResponse(now, null, date, metrics, projectId, selection.projectName(), selection.projects());
    }

    HourlyTrafficResponse trafficHourly(Selection selection, LocalDate requestedDate) {
        if (selection.projectId() == null) {
            HourlyTrafficResponse platform = service.trafficHourly(Optional.empty(), requestedDate);
            return new HourlyTrafficResponse(platform.businessDate(), platform.buckets(), null, null, selection.projects());
        }
        return operations.readSingle(AuditedOperation.of("analytics.traffic_hourly.viewed", "analytics.traffic_hourly.view_failed",
                "analytics.dashboard.view", "analytics_dashboard_snapshot"), () -> {
            LocalDate date = businessDate(selection.projectId(), requestedDate, Instant.now(clock));
            Map<Integer, Long> counts = segments.hourlyTicketVerifications(start(date), end(date), selection.projectId());
            amusementDays.hourly(date, List.of(selection.projectId())).forEach((hour, count) -> counts.merge(hour, count, Long::sum));
            return new HourlyTrafficResponse(date, IntStream.range(0, 24)
                    .mapToObj(hour -> new HourlyTrafficBucket(hour, counts.getOrDefault(hour, 0L))).toList(),
                    selection.projectId(), selection.projectName(), selection.projects());
        }, item -> selection.projectId());
    }

    /** 默认看该综合体此刻的营业日，还没有这一天的快照时看最近有快照的一天。 */
    private LocalDate businessDate(String projectId, LocalDate requested, Instant now) {
        return requested != null ? requested : segments.latestSnapshotDate(projectId, days.businessDate(projectId, null, now));
    }

    // 传默认口径的窗，查询里按综合体换成它自己的（ProjectDayWindows）。
    private Instant start(LocalDate date) {
        return days.start(days.soleProject(), null, date);
    }

    private Instant end(LocalDate date) {
        return days.end(days.soleProject(), null, date);
    }
}
