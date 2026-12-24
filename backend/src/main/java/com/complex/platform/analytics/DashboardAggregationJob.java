package com.complex.platform.analytics;
// 文件版本：V0.11
import org.springframework.beans.factory.annotation.Value;

import com.complex.platform.analytics.AnalyticsRecords.MetricSnapshotKey;
import com.complex.platform.common.BusinessDayResolver;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * T12 经营看板 ETL（实现 B：@Scheduled 刷新快照）。
 *
 * <p>聚合逻辑放在可直接调用的 {@link #refreshSnapshots(LocalDate)}，@Scheduled 仅薄包装调用它——
 * 便于单测直接调方法对拍真实业务表，不依赖定时触发；定时任务通过 @ConditionalOnProperty 默认关闭，
 * 测试期不会乱跑（需显式开 analytics.dashboard-etl.scheduled.enabled=true 才注册定时刷新）。
 *
 * <p>按 r5-aggregation-metrics-draft §2 七类指标从真实业务表聚合，upsert 到
 * analytics_business_metric_snapshots（metric_key + period_type + business_date + segment_type + segment_id）。
 * 平台口径 segment_type='platform'、segment_id=NULL；商户口径 segment_type='merchant'、segment_id=merchant_id；
 * 18F 第 80 条商户分项目口径 segment_type='merchant_project'、segment_id=商户编号|项目编号。
 * 第十八批 DB 段 439（裁决 M737-iter1「汇总按项目拆分」）：项目口径 segment_type='project'、segment_id=真实项目编号；
 * 来源不带综合体项目归属的指标只出平台段。
 * 源表无 merchant_id 的指标只产出平台口径行，商户登录读不到（按"不伪造"返回 null）。
 */
@Component
public class DashboardAggregationJob {

    // 七类 metric_code（与聚合草案 §2 对齐）。
    static final String REVENUE_TICKET = "revenue.ticket";      // 收入
    static final String REVENUE_BAR = "revenue.bar";            // 收入
    static final String REVENUE_BAR_REFUND = "revenue.bar_refund"; // 收入·酒吧商品退款（冲减 net）
    static final String REVENUE_TICKET_REFUND = "revenue.ticket_refund"; // 收入·自营售票退款（冲减 net）
    static final String REVENUE_CONTRACT_RENT = "revenue.contract_rent"; // 收入·合同租金应收（租金/物业/能源，并入 net）
    static final String REVENUE_NET = "revenue.net";            // 收入·平台净收入（派生：售票+酒吧+合同租金−退款，第三方不计）
    static final String REVENUE_PER_SQM = "revenue.per_sqm";    // 收入·坪效（派生：净收入/可经营面积；面积未配置则不产出）
    // 待确认项#1：通票售票收入的业态拆分展示口径（不并入 net，仅展示）。
    static final String REVENUE_TICKET_BAR_SHARE = "revenue.ticket_bar_share";             // 收入·通票酒吧分摊
    static final String REVENUE_TICKET_AMUSEMENT_SHARE = "revenue.ticket_amusement_share"; // 收入·通票游乐分摊
    // ROOT-04-R1：收入·第三方回流（餐饮/零售已入账回流订单，单列，不并入 net——r5-aggregation-metrics-draft 定稿）。
    static final String REVENUE_THIRDPARTY = "revenue.thirdparty";
    static final String TRAFFIC_AMUSEMENT = "traffic.amusement"; // 客流
    static final String VERIFY_DONE = "verify.done";            // 核销
    static final String REDEMPTION_RATE = "verify.redemption_rate"; // 核销·券核销率（派生：核销数/发放数）
    static final String VERIFY_REJECTED = "verify.rejected";    // 核销·拒绝数（BSM:1820；ENUM:43 拒绝＝规则不允许，不含失败）
    static final String VERIFY_ISSUED = "verify.issued";        // 核销·权益发放数（BSM:1820）
    static final String MEMBER_NEW = "member.new";              // 会员
    static final String SUPPLY_BALANCE = "supply.balance";      // 供应链
    static final String SUPPLY_LOW_STOCK = "supply.low_stock";  // 供应链·缺货预警
    static final String RISK_PENDING_REVIEW = "risk.pending_review"; // 风险
    static final String RISK_MANUAL_BACKFILL = "risk.manual_backfill"; // 风险·补录数量（ROOT-04-R3，提交即计数：裁决 M02）
    // S2 财务应收(2026-07-02 拍板,地产 BI MVP):欠费/账龄为 as-of 时点存量(期末口径),回款为月内累计。
    static final String AR_BALANCE = "ar.balance";                   // 欠费总额(逾期未清)
    static final String AR_AGING_0_30 = "ar.aging_0_30";
    static final String AR_AGING_31_60 = "ar.aging_31_60";
    static final String AR_AGING_61_90 = "ar.aging_61_90";
    static final String AR_AGING_90P = "ar.aging_90p";               // 坏账预警区
    static final String AR_COLLECTED_MTD = "ar.collected_mtd";       // 本月实收(月初至当日)
    static final String AR_RECEIVABLE_MTD = "ar.receivable_mtd";     // 本月应收(不含未来月)
    static final String AR_COLLECTION_RATE_MTD = "ar.collection_rate_mtd"; // 回款率(分母0不产出,不伪造)
    // 出租率分母含全部商铺/摊位，不随不可租状态变化；车位、已签待交单列。
    static final String OCC_RATE = "occupancy.rate";
    static final String OCC_RENTABLE_AREA = "occupancy.rentable_area";
    static final String OCC_TOTAL_AREA = "occupancy.total_area";
    static final String OCC_LEASED_AREA = "occupancy.leased_area";
    static final String OCC_SIGNED_PENDING_AREA = "occupancy.signed_pending_area";
    // 第十八批 DB 段 437-R1（ENUM:259「不混作空置或已交付」）：空置面积＝可租铺位中既不算已租、也不是已签待交的面积，后端单列。
    static final String OCC_VACANT_AREA = "occupancy.vacant_area";
    static final String OCC_PARKING_RATE = "occupancy.parking_rate";
    // HP-P01 停车场（BSM「停车场」章「连接经营看板」；第十二批操作员裁决补充第 6、7 条），与车位出租率并列，平台口径、分母 0 不产出。
    static final String PARKING_UTILIZATION_RATE = "parking.utilization_rate";   // 车位使用率＝当日回传在场合计÷车位合计
    static final String PARKING_DAILY_TURNOVER = "parking.daily_turnover";       // 日周转次数＝当日入场车次÷最近一次回传车位数
    static final String PARKING_REVENUE = "parking.revenue";                     // 停车收入＝临停停车费实收＋当期车位月租账单金额（分）
    static final String PARKING_CREDIT_SHARE = "parking.credit_share";           // 抵免占比＝用了停车抵免券的临停离场车次÷临停离场车次
    static final String PARKING_AVG_STAY_MINUTES = "parking.avg_stay_minutes";   // 平均停留时长（分钟）＝离场停留分钟合计÷离场车次
    static final String CONTRACT_EXPIRING_90D = "contract.expiring_90d";
    // V220 招商漏斗/租售比(平台口径;integration_order_syncs 无 merchant_id → rent_to_sales 仅平台级):
    static final String LEASING_LEAD_COUNT = "leasing.lead_count";                     // 招商·新增线索数(落窗)
    static final String LEASING_INTENT_CONVERSION_RATE = "leasing.intent_conversion_rate"; // 招商·线索转意向率(分母0不产出)
    static final String LEASING_SIGNED_CONVERSION_RATE = "leasing.signed_conversion_rate"; // 招商·意向转签约率(分母0不产出)
    static final String LEASING_RENT_TO_SALES = "leasing.rent_to_sales";               // 招商·租售比(合同租金/第三方营业额,分母0不产出)

    // S4 工单时效(facility 窗,未配置域回落 4 点基准):
    static final String WO_RESPONSE_HOURS_P50 = "wo.response_hours_p50";  // 响应 P50(小时,窗内无响应单不产出)
    static final String WO_HANDLE_HOURS_P50 = "wo.handle_hours_p50";      // 处理 P50(小时,窗内无完成单不产出)
    static final String WO_OVERDUE_RATE = "wo.overdue_rate";              // 超时率(分母=处理时限落窗单数,0不产出)
    static final String WO_BACKLOG = "wo.backlog";                        // 时点积压(未完成存量)
    // 清单#13:商户服务工单并入工单时效(独立键分行对照;流转无响应节点故无 mwo.response;窗同 facility)。
    static final String MWO_HANDLE_HOURS_P50 = "mwo.handle_hours_p50";    // 商户单处理 P50(提交→关单,小时)
    static final String MWO_OVERDUE_RATE = "mwo.overdue_rate";            // 商户单超时率(sla_breached+实时兜底,已取消不进分母)
    static final String MWO_BACKLOG = "mwo.backlog";                      // 商户单时点积压(不含已处理待关闭/已关闭/已取消)
    // S5 能耗(energy 窗):按表计类型分列(电/水/气/冷热单位不同,不跨类合计)。
    static final String ENERGY_TOTAL_PREFIX = "energy.total_";
    static final String ENERGY_ELECTRICITY_PER_SQM = "energy.electricity_per_sqm"; // 分母=可租面积，独立于出租率总面积；0不产出
    static final String ENERGY_ABNORMAL_COUNT = "energy.abnormal_count";

    // M1 月度滚动白名单(混合口径,2026-07-02 拍板④):流量类=月累计 SUM;存量/比率类=期末时点 LAST。
    // 月度需重算窗口的比率(P50/超时率/每平米)不做月度行——不伪造,后续需要时按月窗重算。
    public static final java.util.List<String> MONTHLY_SUM_KEYS = java.util.List.of(
            REVENUE_NET, REVENUE_TICKET, REVENUE_BAR, "revenue.contract_rent", MEMBER_NEW, "verify.done",
            "traffic.amusement", "energy.total_electricity", "energy.total_water", "energy.total_gas",
            "energy.total_heat_cold", LEASING_LEAD_COUNT, PARKING_REVENUE, REVENUE_THIRDPARTY, RISK_MANUAL_BACKFILL);
    public static final java.util.List<String> MONTHLY_LAST_KEYS = java.util.List.of(
            AR_BALANCE, AR_AGING_90P, AR_COLLECTION_RATE_MTD, OCC_RATE, OCC_PARKING_RATE,
            OCC_SIGNED_PENDING_AREA, CONTRACT_EXPIRING_90D, WO_BACKLOG, MWO_BACKLOG);

    /** 旧营业日不倒改、有综合体段的存量键（{@link #upsertMetrics} 里 stock=true 才写的那些）。 */
    static final java.util.Set<String> STOCK_KEYS = java.util.Set.of(
            SUPPLY_BALANCE, SUPPLY_LOW_STOCK, AR_BALANCE, AR_AGING_0_30, AR_AGING_31_60, AR_AGING_61_90, AR_AGING_90P,
            OCC_RATE, OCC_RENTABLE_AREA, OCC_TOTAL_AREA, OCC_LEASED_AREA, OCC_SIGNED_PENDING_AREA, OCC_VACANT_AREA, OCC_PARKING_RATE,
            CONTRACT_EXPIRING_90D, WO_BACKLOG);

    static final String SEGMENT_PLATFORM = "platform";
    static final String SEGMENT_MERCHANT = "merchant";
    static final String SEGMENT_PROJECT = "project";
    static final String SEGMENT_MERCHANT_PROJECT = "merchant_project";
    static final String PERIOD_DAILY = "daily";
    static final String PROJECTION_ETL = "etl_aggregate";

    /**
     * 第十八批 DB 段 439-R2 收尾（基线项目段一直等于最新值、含 0；PGM:448「项目级操作人员只看本项目范围内的 KPI」）：项目段按在用项目补 0 的
     * 可加类键（metricKey|domain；能耗总量另按 ENERGY_TOTAL_PREFIX 判）。核销率分母 0 照旧记 0，其余比率、P50 类照旧分母 0 不产出；来源不带项目归属的只出平台段。
     */
    private static final java.util.Set<String> PROJECT_ADDITIVE_KEYS = java.util.Set.of(
            REVENUE_TICKET + "|finance", REVENUE_BAR + "|bar", REVENUE_BAR_REFUND + "|bar", REVENUE_TICKET_REFUND + "|finance",
            REVENUE_CONTRACT_RENT + "|finance", REVENUE_NET + "|finance", REVENUE_TICKET_BAR_SHARE + "|ticketing",
            REVENUE_TICKET_AMUSEMENT_SHARE + "|ticketing", TRAFFIC_AMUSEMENT + "|amusement", VERIFY_DONE + "|ticketing",
            VERIFY_REJECTED + "|ticketing", VERIFY_ISSUED + "|ticketing", SUPPLY_BALANCE + "|inventory", SUPPLY_LOW_STOCK + "|inventory",
            RISK_MANUAL_BACKFILL + "|governance", AR_AGING_0_30 + "|finance", AR_AGING_31_60 + "|finance", AR_AGING_61_90 + "|finance",
            AR_AGING_90P + "|finance", AR_BALANCE + "|finance", AR_COLLECTED_MTD + "|finance", AR_RECEIVABLE_MTD + "|finance",
            CONTRACT_EXPIRING_90D + "|leasing", WO_BACKLOG + "|facility", ENERGY_ABNORMAL_COUNT + "|energy", LEASING_LEAD_COUNT + "|leasing");

    private final AnalyticsRepository repository;
    private final Clock clock;
    private final BusinessDayResolver businessDayResolver;
    private final boolean scheduledEnabled;
    // ROOT-04-R4：历史营业日收入重算标记（跨期月结、服务费退款后的原营业日、第三方回流后到/改额）；构造器族不变，setter 注入。
    private com.complex.platform.common.RevenueRefreshMarks revenueRefreshMarks;

    @Autowired(required = false)
    void setRevenueRefreshMarks(com.complex.platform.common.RevenueRefreshMarks revenueRefreshMarks) {
        this.revenueRefreshMarks = revenueRefreshMarks;
    }

    @Autowired
    public DashboardAggregationJob(AnalyticsRepository repository, BusinessDayResolver businessDayResolver,
            @Value("${analytics.dashboard-etl.scheduled.enabled:false}") boolean scheduledEnabled) {
        this(repository, Clock.systemUTC(), businessDayResolver, scheduledEnabled);
    }

    // 测试便捷构造（默认 cutoff 经营日口径）。
    public DashboardAggregationJob(AnalyticsRepository repository) {
        this(repository, Clock.systemUTC(), new BusinessDayResolver(), true);
    }

    DashboardAggregationJob(AnalyticsRepository repository, Clock clock) {
        this(repository, clock, new BusinessDayResolver(), true);
    }

    DashboardAggregationJob(AnalyticsRepository repository, Clock clock, BusinessDayResolver businessDayResolver) {
        this(repository, clock, businessDayResolver, true);
    }

    DashboardAggregationJob(AnalyticsRepository repository, Clock clock, BusinessDayResolver businessDayResolver, boolean scheduledEnabled) {
        this.repository = repository;
        this.clock = clock;
        this.businessDayResolver = businessDayResolver;
        this.scheduledEnabled = scheduledEnabled;
    }

    /**
     * HP-P01：五项停车指标按各项目当日事实合计后求比（无停车数据不产出）。第十八批 DB 段 439-R1：每个项目按同一公式另写项目段；
     * 直接写快照、不进平台合计表（项目段不再经合成项目 project_1）。
     */
    private void upsertParking(LocalDate businessDate, Instant now) {
        Map<String, AnalyticsRecords.ParkingDayFacts> byProject = repository.parkingDayFacts(businessDate);
        if (byProject.isEmpty()) {
            return;
        }
        long occupied = 0, spaces = 0, entries = 0, latest = 0, temporary = 0, credited = 0, exits = 0, stay = 0, revenue = 0;
        for (Map.Entry<String, AnalyticsRecords.ParkingDayFacts> entry : byProject.entrySet()) {
            AnalyticsRecords.ParkingDayFacts f = entry.getValue();
            if (entry.getKey() != null && !entry.getKey().isBlank()) {
                writeParking(SEGMENT_PROJECT, entry.getKey(), f, businessDate, now);
            }
            occupied += f.snapshotOccupied();
            spaces += f.snapshotSpaces();
            entries += f.entries();
            latest += f.latestSpaces();
            temporary += f.temporaryExits();
            credited += f.creditExits();
            exits += f.exits();
            stay += f.stayMinutes();
            revenue += f.revenueCent();
        }
        writeParking(SEGMENT_PLATFORM, null, new AnalyticsRecords.ParkingDayFacts(occupied, spaces, entries, latest, temporary,
                credited, exits, stay, revenue), businessDate, now);
    }

    private void writeParking(String segmentType, String segmentId, AnalyticsRecords.ParkingDayFacts f, LocalDate businessDate,
            Instant now) {
        writeRatio(PARKING_UTILIZATION_RATE, segmentType, segmentId, f.snapshotOccupied(), f.snapshotSpaces(), 4, businessDate, now);
        writeRatio(PARKING_DAILY_TURNOVER, segmentType, segmentId, f.entries(), f.latestSpaces(), 4, businessDate, now);
        writeSegment(PARKING_REVENUE, "leasing", segmentType, segmentId, BigDecimal.valueOf(f.revenueCent()), businessDate, now);
        writeRatio(PARKING_CREDIT_SHARE, segmentType, segmentId, f.creditExits(), f.temporaryExits(), 4, businessDate, now);
        writeRatio(PARKING_AVG_STAY_MINUTES, segmentType, segmentId, f.stayMinutes(), f.exits(), 2, businessDate, now);
    }

    private void writeRatio(String key, String segmentType, String segmentId, long numerator, long denominator, int scale,
            LocalDate businessDate, Instant now) {
        if (denominator > 0) {
            writeSegment(key, "leasing", segmentType, segmentId, BigDecimal.valueOf(numerator)
                    .divide(BigDecimal.valueOf(denominator), scale, java.math.RoundingMode.HALF_UP), businessDate, now);
        }
    }

    /** @Scheduled 薄包装：默认关闭，仅在 analytics.dashboard-etl.scheduled.enabled=true 时注册。 */
    @ConditionalOnProperty(name = "analytics.dashboard-etl.scheduled.enabled", havingValue = "true")
    @Scheduled(fixedDelayString = "${analytics.dashboard-etl.scheduled.fixed-delay-ms:300000}")
    public void scheduledRefresh() {
        if (!scheduledEnabled) {
            return;
        }
        LocalDate today = today();
        refreshSnapshots(today);
        // ROOT-04-R4 昨日尾段：最早换日的综合体换日后，起点更晚的综合体与酒吧的昨日仍在收尾，收尾期间每轮重算昨日全部流量类
        //（第十八批 EO 段 585-R2）；取默认窗、各综合体与各酒吧昨日窗末的最晚者。
        LocalDate yesterday = today.minusDays(1);
        Instant tailEnd = java.util.stream.Stream.of(businessDayResolver.projectWindows(yesterday, yesterday), businessDayResolver.barWindows(yesterday))
                .flatMap(windows -> windows.values().stream()).map(window -> window[1])
                .reduce(businessDayResolver.end(businessDayResolver.soleProject(), null, yesterday), (a, b) -> a.isAfter(b) ? a : b);
        if (Instant.now(clock).isBefore(tailEnd.plus(java.time.Duration.ofMinutes(10)))) {
            refreshFlowMetrics(yesterday);
        }
        if (revenueRefreshMarks == null) {
            return;
        }
        // 跨期月结、服务费退款后的原营业日、第三方回流后到/改额、合同固定费用新排或作废的账期首日（第 817 条）登记的历史营业日：逐日只重算收入类。
        // ponytail: 每轮最多 31 天，积压时下一轮继续。
        for (com.complex.platform.common.RevenueRefreshMarks.Mark mark : revenueRefreshMarks.pending(31)) {
            if (mark.businessDate().isBefore(today)) {
                refreshRevenueMetrics(mark.businessDate());
            }
            revenueRefreshMarks.clear(mark.businessDate(), mark.requestedAt());
        }
    }

    /** 直接可调用的聚合入口：聚合 businessDate 当日七类指标并 upsert 快照。 */
    // 2d-4：整批 upsert 包一个事务，避免并发/中途失败造成快照集撕裂（平台/商户/project 行跨运行不一致）。
    // 注：scheduledRefresh 同类自调用时 @Transactional 不生效（Spring AOP self-invocation 限制），对外部触发生效。
    @Transactional
    public void refreshSnapshots(LocalDate businessDate) {
        // M3:代码指标目录同步进 analytics_metric_definitions(单一事实源投影;异常表 FK 前置)。
        Instant syncNow = Instant.now(clock);
        repository.syncMetricDefinitions(AnalyticsService.METRIC_CATALOG.stream()
                .map(entry -> new AnalyticsRecords.MetricDefinitionSyncRow(
                        entry.metricCode(), entry.domain(), entry.unit(), entry.ready(), entry.note()))
                .toList(), syncNow);

        Instant now = Instant.now(clock);

        // 平台口径合计（租售比读合同租金、平台坪效读净收入）。
        Map<String, BigDecimal> platformTotals = new java.util.LinkedHashMap<>();
        // 第十八批 DB 段 439-R2（裁决 M737-iter1「汇总按项目拆分」；PGM:448「只逐个勾选了项目的人，只能分别查看被选中项目各自的数据」）：
        // 各指标按真实项目的值（键 metricKey|domain → 项目编号 → 值），末尾写 segment_type='project'；来源不带项目归属的只出平台段。
        Map<String, Map<String, BigDecimal>> projectTotals = new java.util.LinkedHashMap<>();
        upsertMetrics(businessDate, now, platformTotals, projectTotals, true);

        // 第十八批 DB 段 439-R2：项目段按真实项目写（不再把平台合计写成合成项目 project_1）。
        writeProjectSegments(businessDate, now, projectTotals, platformTotals);

        // M1:每次日刷后滚动更新当月 monthly 行(月末最后一刷自然定格,环比/同比随数据积累自然可比)。
        repository.rollupMonthlySnapshots(businessDate.withDayOfMonth(1), businessDate,
                MONTHLY_SUM_KEYS, MONTHLY_LAST_KEYS, now);

        // M3:日环比突变检测(2026-07-02 拍板:±surge 记可疑/±high 记高,阈值后台可调)。
        detectAnomalies(businessDate, now);

        // M4:商户经营汇总真管道(每商户一行最新态;收入与看板同源、单量=当日核销、风险=open 告警数)。
        repository.refreshMerchantSummaries(businessDate, now);
    }

    /**
     * 当日刷新与昨日尾段（{@link #refreshFlowMetrics}）共用。stock=false 时跳过只代表当前时点的存量：库存、缺货、待复核、账龄与欠费、出租与车位、
     * 到期合同、两类工单积压——旧营业日不倒改（实施台账 ROOT-04「不能用全量历史 refreshSnapshots 破坏存量类快照」）。
     */
    private void upsertMetrics(LocalDate businessDate, Instant now, Map<String, BigDecimal> platformTotals,
            Map<String, Map<String, BigDecimal>> projectTotals, boolean stock) {
        // ROOT-04-R4：收入段抽出与历史营业日重算共用（今日口径不变）。
        upsertRevenueMetrics(businessDate, now, platformTotals, projectTotals);

        // 客流·游乐：amusement_verifications 无 merchant_id → 平台口径；439-R2 项目段按核销所属综合体计。
        upsertPlatform(TRAFFIC_AMUSEMENT, "amusement", businessDate, repository.countAmusementVerificationSuccess(businessDate), now, platformTotals);
        putProject(projectTotals, TRAFFIC_AMUSEMENT, "amusement", repository.countAmusementVerificationSuccessByProject(businessDate));

        // 核销：ticket_verifications 有 merchant_id → 平台 + 商户口径。
        Map<String, BigDecimal> verifyDoneByMerchant = repository.countTicketVerificationSuccessByMerchant(businessDate);
        upsertByMerchant(VERIFY_DONE, "ticketing", businessDate, verifyDoneByMerchant, now, platformTotals);
        upsertByMerchant(VERIFY_REJECTED, "ticketing", businessDate,
                repository.countTicketVerificationRejectedByMerchant(businessDate), now, platformTotals);

        // 清单#18：券核销率（派生）= 核销数/发放数。发放数取 issued_entitlements 当日发放（同 merchant 维度）。
        // 比率指标（0~1，BigDecimal 保留 4 位小数）；分母为 0（当日无发放）按"不伪造"置 0，不产生除零。
        Map<String, BigDecimal> issuedByMerchant = repository.countTicketIssuedByMerchant(businessDate);
        upsertByMerchant(VERIFY_ISSUED, "ticketing", businessDate, issuedByMerchant, now, platformTotals);
        upsertRedemptionRate(businessDate, verifyDoneByMerchant, issuedByMerchant, now, platformTotals);
        // 18F 第 80 条：核销数与券核销率另出商户分项目段（核销率按同一公式逐「商户|项目」键算）。
        Map<String, BigDecimal> verifyDoneByMerchantProject = repository.countTicketVerificationSuccessByMerchantProject(businessDate);
        Map<String, BigDecimal> issuedByMerchantProject = repository.countTicketIssuedByMerchantProject(businessDate);
        upsertByMerchantProject(VERIFY_DONE, "ticketing", businessDate, verifyDoneByMerchantProject, now);
        upsertByMerchantProject(VERIFY_REJECTED, "ticketing", businessDate,
                repository.countTicketVerificationRejectedByMerchantProject(businessDate), now);
        upsertByMerchantProject(VERIFY_ISSUED, "ticketing", businessDate, issuedByMerchantProject, now);
        upsertByMerchantProject(REDEMPTION_RATE, "ticketing", businessDate,
                ratioByKey(verifyDoneByMerchantProject, issuedByMerchantProject), now);
        // 439-R2：项目段核销、拒绝、发放按订单所属项目计（发放时不落商户的权益也计入，不用「商户|项目」键求和），核销率＝本项目核销数÷发放数。
        Map<String, BigDecimal> verifyDoneByProject = repository.countTicketVerificationSuccessByProject(businessDate);
        Map<String, BigDecimal> issuedByProject = repository.countTicketIssuedByProject(businessDate);
        putProject(projectTotals, VERIFY_DONE, "ticketing", verifyDoneByProject);
        putProject(projectTotals, VERIFY_REJECTED, "ticketing", repository.countTicketVerificationRejectedByProject(businessDate));
        putProject(projectTotals, VERIFY_ISSUED, "ticketing", issuedByProject);
        putProject(projectTotals, REDEMPTION_RATE, "ticketing", ratioByKey(verifyDoneByProject, issuedByProject));

        // 会员·新增：customers 无 merchant_id、无项目列 → 仅平台口径（会员全国通用）。
        upsertPlatform(MEMBER_NEW, "customer", businessDate, repository.countNewMembers(businessDate), now, platformTotals);

        if (stock) {
            // 供应链·库存余额：inventory_stock_balances 有 merchant_id → 平台 + 商户口径（存量快照，与经营日无关，落当日）。
            upsertByMerchant(SUPPLY_BALANCE, "inventory", businessDate, repository.sumInventoryBalanceByMerchant(), now, platformTotals);
            upsertByMerchantProject(SUPPLY_BALANCE, "inventory", businessDate, repository.sumInventoryBalanceByMerchantProject(), now);
            putProject(projectTotals, SUPPLY_BALANCE, "inventory", repository.sumInventoryBalanceByProject());

            // 供应链·缺货预警：按 SKU 绝对值阈值（inventory_items.min_quantity）count(可用量<阈值)，阈值≤0 不预警（财务确认口径）。
            upsertByMerchant(SUPPLY_LOW_STOCK, "inventory", businessDate, repository.countLowStockByMerchant(), now, platformTotals);
            upsertByMerchantProject(SUPPLY_LOW_STOCK, "inventory", businessDate, repository.countLowStockByMerchantProject(), now);
            putProject(projectTotals, SUPPLY_LOW_STOCK, "inventory", repository.countLowStockByProject());

            // 风险·待复核：supervisor_review_decisions / analytics_risk_alerts 无 merchant_id → 仅平台口径。
            upsertPlatform(RISK_PENDING_REVIEW, "governance", businessDate, repository.countPendingReview(), now, platformTotals);
        }

        // ROOT-04-R3 风险·补录数量：补录申请按提交时刻落治理营业日、按商户计笔数（无商户的只并入平台）；提交时刻不回改，不需历史重算。
        // 快照供月度对比与异常提醒（BSM「月度对比」「异常提醒」）；总控卡片与明细实时取同谓词。
        upsertByMerchant(RISK_MANUAL_BACKFILL, "governance", businessDate,
                repository.countManualBackfillByMerchant(businessDate, "governance"), now, platformTotals);
        upsertByMerchantProject(RISK_MANUAL_BACKFILL, "governance", businessDate,
                repository.countManualBackfillByMerchantProject(businessDate, "governance"), now);
        putProject(projectTotals, RISK_MANUAL_BACKFILL, "governance", repository.countManualBackfillByProject(businessDate, "governance"));

        if (stock) {
            // S2 财务应收:账龄桶(as-of=businessDate 期末存量)+欠费总额+月内回款。
            Map<String, Map<String, BigDecimal>> aging = repository.arOverdueAgingByMerchant(businessDate);
            Map<String, BigDecimal> agingTotal = new java.util.LinkedHashMap<>();
            upsertAgingBucket(AR_AGING_0_30, aging.get("a0_30"), agingTotal, businessDate, now, platformTotals);
            upsertAgingBucket(AR_AGING_31_60, aging.get("a31_60"), agingTotal, businessDate, now, platformTotals);
            upsertAgingBucket(AR_AGING_61_90, aging.get("a61_90"), agingTotal, businessDate, now, platformTotals);
            upsertAgingBucket(AR_AGING_90P, aging.get("a90p"), agingTotal, businessDate, now, platformTotals);
            // 口径硬约束:欠费总额 = Σ四桶(同一查询同一过滤,构造上桶和恒等于总额)。
            upsertByMerchant(AR_BALANCE, "finance", businessDate, agingTotal, now, platformTotals);
            // 18F 第 80 条：账龄四桶与欠费总额另出商户分项目段（项目取应收行的项目；欠费总额＝四桶之和）。
            Map<String, Map<String, BigDecimal>> agingByMerchantProject = repository.arOverdueAgingByMerchantProject(businessDate);
            Map<String, BigDecimal> balanceByMerchantProject = new java.util.LinkedHashMap<>();
            for (String[] bucket : new String[][] {
                    {AR_AGING_0_30, "a0_30"}, {AR_AGING_31_60, "a31_60"}, {AR_AGING_61_90, "a61_90"}, {AR_AGING_90P, "a90p"}}) {
                Map<String, BigDecimal> rows = agingByMerchantProject.getOrDefault(bucket[1], Map.of());
                upsertByMerchantProject(bucket[0], "finance", businessDate, rows, now);
                putProject(projectTotals, bucket[0], "finance", sumByProject(rows));
                rows.forEach((key, value) -> balanceByMerchantProject.merge(key, nonNull(value), BigDecimal::add));
            }
            upsertByMerchantProject(AR_BALANCE, "finance", businessDate, balanceByMerchantProject, now);
            putProject(projectTotals, AR_BALANCE, "finance", sumByProject(balanceByMerchantProject));
        }

        LocalDate monthStart = businessDate.withDayOfMonth(1);
        Instant mtdStart = businessDayResolver.start(businessDayResolver.soleProject(), null, monthStart);
        Instant mtdEnd = businessDayResolver.end(businessDayResolver.soleProject(), null, businessDate);
        BigDecimal collected = nonNull(repository.arCollectedCentsBetween(mtdStart, mtdEnd));
        BigDecimal receivableMtd = nonNull(repository.arReceivableDueCentsBetween(monthStart, businessDate.plusDays(1)));
        upsertPlatform(AR_COLLECTED_MTD, "finance", businessDate, collected, now, platformTotals);
        upsertPlatform(AR_RECEIVABLE_MTD, "finance", businessDate, receivableMtd, now, platformTotals);
        if (receivableMtd.signum() > 0) {
            upsertPlatform(AR_COLLECTION_RATE_MTD, "finance", businessDate,
                    collected.divide(receivableMtd, 4, java.math.RoundingMode.HALF_UP), now, platformTotals);
        }
        // 439-R2：回款按所收应收的项目、应收按应收行的项目各自计，回款率分母 0 不产出（同平台）。
        Map<String, BigDecimal> collectedByProject = repository.arCollectedCentsBetweenByProject(mtdStart, mtdEnd);
        Map<String, BigDecimal> receivableByProject = repository.arReceivableDueCentsBetweenByProject(monthStart, businessDate.plusDays(1));
        putProject(projectTotals, AR_COLLECTED_MTD, "finance", collectedByProject);
        putProject(projectTotals, AR_RECEIVABLE_MTD, "finance", receivableByProject);
        Map<String, BigDecimal> collectionRateByProject = new java.util.LinkedHashMap<>();
        receivableByProject.forEach((projectId, receivable) -> {
            if (receivable != null && receivable.signum() > 0) {
                collectionRateByProject.put(projectId,
                        nonNull(collectedByProject.get(projectId)).divide(receivable, 4, java.math.RoundingMode.HALF_UP));
            }
        });
        putProject(projectTotals, AR_COLLECTION_RATE_MTD, "finance", collectionRateByProject);

        // S3 出租率/去化(as-of 期末时点;比率分母 0 不产出,不伪造)。
        // 第十八批 DB 段 439-R1（BSM:1829「本项目拥有的铺位总面积」；裁决 M737-iter1）：按空间所属项目分组，平台段＝各项目之和，
        // 每个项目另写项目段（直接写快照、不进平台合计表，不再写成合成项目 project_1）；空间无项目的只进平台段。
        Map<String, AnalyticsRecords.OccupancyAreas> areasByProject = repository.occupancyAreasByProject(businessDate);
        AnalyticsRecords.OccupancyAreas areas = AnalyticsRecords.OccupancyAreas.sum(areasByProject.values());
        if (stock) {
            writeOccupancy(SEGMENT_PLATFORM, null, areas, businessDate, now);
            areasByProject.forEach((projectId, projectAreas) -> {
                if (projectId != null && !projectId.isBlank()) {
                    writeOccupancy(SEGMENT_PROJECT, projectId, projectAreas, businessDate, now);
                }
            });
            upsertPlatform(CONTRACT_EXPIRING_90D, "leasing", businessDate,
                    BigDecimal.valueOf(repository.countExpiringContracts(businessDate, 90)), now, platformTotals);
            putProject(projectTotals, CONTRACT_EXPIRING_90D, "leasing", repository.countExpiringContractsByProject(businessDate, 90));
        }

        // S4 工单时效:P50 落窗;超时率分母=处理时限落窗的单(分母0不产出);积压=时点存量。
        AnalyticsRecords.WorkOrderSla workOrderSla = repository.workOrderSla(
                businessDayResolver.start(businessDayResolver.soleProject(), null, businessDate),
                businessDayResolver.end(businessDayResolver.soleProject(), null, businessDate), now);
        if (workOrderSla.responseP50Hours() != null) {
            upsertPlatform(WO_RESPONSE_HOURS_P50, "facility", businessDate, workOrderSla.responseP50Hours(), now, platformTotals);
        }
        if (workOrderSla.handleP50Hours() != null) {
            upsertPlatform(WO_HANDLE_HOURS_P50, "facility", businessDate, workOrderSla.handleP50Hours(), now, platformTotals);
        }
        if (workOrderSla.dueCount() > 0) {
            upsertPlatform(WO_OVERDUE_RATE, "facility", businessDate,
                    BigDecimal.valueOf(workOrderSla.overdueCount())
                            .divide(BigDecimal.valueOf(workOrderSla.dueCount()), 4, java.math.RoundingMode.HALF_UP),
                    now, platformTotals);
        }
        if (stock) {
            upsertPlatform(WO_BACKLOG, "facility", businessDate, BigDecimal.valueOf(workOrderSla.backlog()), now, platformTotals);
        }
        // 439-R2：设施工单按所属项目各算一遍（同窗同公式；分母 0 不产出）。商户服务工单没有项目列，只出平台段。
        repository.workOrderSlaByProject(
                businessDayResolver.start(businessDayResolver.soleProject(), null, businessDate),
                businessDayResolver.end(businessDayResolver.soleProject(), null, businessDate), now).forEach((projectId, sla) -> {
            if (sla.responseP50Hours() != null) {
                putProject(projectTotals, WO_RESPONSE_HOURS_P50, "facility", Map.of(projectId, sla.responseP50Hours()));
            }
            if (sla.handleP50Hours() != null) {
                putProject(projectTotals, WO_HANDLE_HOURS_P50, "facility", Map.of(projectId, sla.handleP50Hours()));
            }
            if (sla.dueCount() > 0) {
                putProject(projectTotals, WO_OVERDUE_RATE, "facility", Map.of(projectId, BigDecimal.valueOf(sla.overdueCount())
                        .divide(BigDecimal.valueOf(sla.dueCount()), 4, java.math.RoundingMode.HALF_UP)));
            }
            if (stock) {
                putProject(projectTotals, WO_BACKLOG, "facility", Map.of(projectId, BigDecimal.valueOf(sla.backlog())));
            }
        });

        // 清单#13:商户服务工单同窗并入(完成=关单;超时以 V120 sla_breached 为准+实时兜底;分母0不产出)。
        AnalyticsRecords.WorkOrderSla merchantWoSla = repository.merchantWorkOrderSla(
                businessDayResolver.start(businessDayResolver.soleProject(), null, businessDate),
                businessDayResolver.end(businessDayResolver.soleProject(), null, businessDate), now);
        if (merchantWoSla.handleP50Hours() != null) {
            upsertPlatform(MWO_HANDLE_HOURS_P50, "facility", businessDate, merchantWoSla.handleP50Hours(), now, platformTotals);
        }
        if (merchantWoSla.dueCount() > 0) {
            upsertPlatform(MWO_OVERDUE_RATE, "facility", businessDate,
                    BigDecimal.valueOf(merchantWoSla.overdueCount())
                            .divide(BigDecimal.valueOf(merchantWoSla.dueCount()), 4, java.math.RoundingMode.HALF_UP),
                    now, platformTotals);
        }
        if (stock) {
            upsertPlatform(MWO_BACKLOG, "facility", businessDate, BigDecimal.valueOf(merchantWoSla.backlog()), now, platformTotals);
        }

        // 能耗按表计类型分列；电耗/㎡仍用可租面积（不含不可租，0不产出）。
        java.time.Instant energyStart = businessDayResolver.start(businessDayResolver.soleProject(), null, businessDate);
        java.time.Instant energyEnd = businessDayResolver.end(businessDayResolver.soleProject(), null, businessDate);
        Map<String, BigDecimal> energyByType = repository.energyConsumptionByType(energyStart, energyEnd);
        for (Map.Entry<String, BigDecimal> entry : energyByType.entrySet()) {
            upsertPlatform(ENERGY_TOTAL_PREFIX + entry.getKey(), "energy", businessDate, entry.getValue(), now, platformTotals);
        }
        BigDecimal electricity = energyByType.get("electricity");
        if (electricity != null && areas.rentableArea() != null && areas.rentableArea().signum() > 0) {
            upsertPlatform(ENERGY_ELECTRICITY_PER_SQM, "energy", businessDate,
                    electricity.divide(areas.rentableArea(), 4, java.math.RoundingMode.HALF_UP), now, platformTotals);
        }
        upsertPlatform(ENERGY_ABNORMAL_COUNT, "energy", businessDate,
                BigDecimal.valueOf(repository.countAbnormalReadings(energyStart, energyEnd)), now, platformTotals);
        // 439-R2：能耗按表计所属项目分列；每平米电耗分母取该项目可租面积（0 不产出）。
        repository.energyConsumptionByProjectAndType(energyStart, energyEnd).forEach((projectId, byType) -> {
            byType.forEach((type, value) -> putProject(projectTotals, ENERGY_TOTAL_PREFIX + type, "energy", Map.of(projectId, nonNull(value))));
            BigDecimal projectElectricity = byType.get("electricity");
            AnalyticsRecords.OccupancyAreas projectAreas = areasByProject.get(projectId);
            if (projectElectricity != null && projectAreas != null && projectAreas.rentableArea() != null
                    && projectAreas.rentableArea().signum() > 0) {
                putProject(projectTotals, ENERGY_ELECTRICITY_PER_SQM, "energy", Map.of(projectId,
                        projectElectricity.divide(projectAreas.rentableArea(), 4, java.math.RoundingMode.HALF_UP)));
            }
        });
        putProject(projectTotals, ENERGY_ABNORMAL_COUNT, "energy", repository.countAbnormalReadingsByProject(energyStart, energyEnd));

        // V220 招商漏斗 + 租售比(平台口径;比率分母 0 不产出,不伪造)。
        AnalyticsRecords.LeasingFunnel funnel = repository.leasingFunnel(businessDate, "leasing");
        upsertPlatform(LEASING_LEAD_COUNT, "leasing", businessDate,
                BigDecimal.valueOf(funnel.leadCount()), now, platformTotals);
        if (funnel.leadCount() > 0) {
            upsertPlatform(LEASING_INTENT_CONVERSION_RATE, "leasing", businessDate,
                    ratio(BigDecimal.valueOf(funnel.intentCount()), BigDecimal.valueOf(funnel.leadCount())),
                    now, platformTotals);
        }
        if (funnel.intentCount() > 0) {
            upsertPlatform(LEASING_SIGNED_CONVERSION_RATE, "leasing", businessDate,
                    ratio(BigDecimal.valueOf(funnel.signedCount()), BigDecimal.valueOf(funnel.intentCount())),
                    now, platformTotals);
        }
        // 439-R2：招商漏斗按线索所属项目各算一遍（分母 0 不产出）。租售比的回流营业额没有项目列，只出平台段。
        repository.leasingFunnelByProject(businessDate, "leasing").forEach((projectId, projectFunnel) -> {
            putProject(projectTotals, LEASING_LEAD_COUNT, "leasing", Map.of(projectId, BigDecimal.valueOf(projectFunnel.leadCount())));
            if (projectFunnel.leadCount() > 0) {
                putProject(projectTotals, LEASING_INTENT_CONVERSION_RATE, "leasing", Map.of(projectId,
                        ratio(BigDecimal.valueOf(projectFunnel.intentCount()), BigDecimal.valueOf(projectFunnel.leadCount()))));
            }
            if (projectFunnel.intentCount() > 0) {
                putProject(projectTotals, LEASING_SIGNED_CONVERSION_RATE, "leasing", Map.of(projectId,
                        ratio(BigDecimal.valueOf(projectFunnel.signedCount()), BigDecimal.valueOf(projectFunnel.intentCount()))));
            }
        });
        // 租售比 = 平台合同租金应收(已聚合 revenue.contract_rent|finance) / 第三方回流营业额;分母 0 不产出。
        BigDecimal rentNumerator = platformTotals.getOrDefault(REVENUE_CONTRACT_RENT + "|finance", BigDecimal.ZERO);
        BigDecimal turnover = repository.sumThirdpartyTurnoverCents(businessDate, "leasing");
        if (turnover != null && turnover.signum() > 0) {
            upsertPlatform(LEASING_RENT_TO_SALES, "finance", businessDate,
                    ratio(rentNumerator, turnover), now, platformTotals);
        }
    }

    /**
     * 收入段（售票、酒吧、两类退款、合同租金、净收入、通票两项分摊、第三方回流、坪效、停车五项）：当日刷新与历史营业日重算共用。
     * 第十八批 DB 段 439-R2：各项目的值记进 projectTotals（第三方回流没有项目列，只出平台段）。
     */
    private void upsertRevenueMetrics(LocalDate businessDate, Instant now, Map<String, BigDecimal> platformTotals,
            Map<String, Map<String, BigDecimal>> projectTotals) {
        upsertParking(businessDate, now);
        // 收入·售票：ticket_orders 无 merchant_id → 平台口径；439-R2 项目段按订单所属项目（V463 ticket_orders.project_id）。
        upsertPlatform(REVENUE_TICKET, "finance", businessDate, repository.sumTicketRevenueCents(businessDate, "ticketing"), now, platformTotals);
        putProject(projectTotals, REVENUE_TICKET, "finance", repository.sumTicketRevenueCentsByProject(businessDate, "ticketing"));

        // 酒吧商品按整单付清时点、服务费扣留按原经营日；代收小费及员工应发不计收入。
        // 只汇总已确认部分，待结状态在明细列示；不含通票分摊。
        upsertByMerchant(REVENUE_BAR, "bar", businessDate, repository.sumBarRevenueCentsByMerchant(businessDate, "bar"), now, platformTotals);
        Map<String, BigDecimal> barByMerchantProject = repository.sumBarRevenueCentsByMerchantProject(businessDate, "bar");
        upsertByMerchantProject(REVENUE_BAR, "bar", businessDate, barByMerchantProject, now);
        putProject(projectTotals, REVENUE_BAR, "bar", sumByProject(barByMerchantProject));

        // 商品退款按真实应付足额付款时点及退款分项；服务费退款另调整原经营日扣留。
        upsertByMerchant(REVENUE_BAR_REFUND, "bar", businessDate, repository.sumBarRefundCentsByMerchant(businessDate, "bar"), now, platformTotals);
        Map<String, BigDecimal> barRefundByMerchantProject = repository.sumBarRefundCentsByMerchantProject(businessDate, "bar");
        upsertByMerchantProject(REVENUE_BAR_REFUND, "bar", businessDate, barRefundByMerchantProject, now);
        putProject(projectTotals, REVENUE_BAR_REFUND, "bar", sumByProject(barRefundByMerchantProject));

        // RC1②：收入·自营售票退款展示行 REVENUE_TICKET_REFUND 取平台退款总额（sumTicketRefundCents，平台口径）；
        //        商户维退款分量见下方 ticketRefundByMerchant(V220 直连) 并入商户行级 net。
        // 商品收退款按 platform 窗对齐；服务费扣留按其原经营日标签，不按月结运行时点。
        BigDecimal ticketRevenue = nonNull(repository.sumTicketRevenueCents(businessDate, "platform"));
        BigDecimal ticketRefund = nonNull(repository.sumTicketRefundCents(businessDate, "platform"));
        upsertPlatform(REVENUE_TICKET_REFUND, "finance", businessDate,
                nonNull(repository.sumTicketRefundCents(businessDate, "ticketing")), now, platformTotals);
        putProject(projectTotals, REVENUE_TICKET_REFUND, "finance", repository.sumTicketRefundCentsByProject(businessDate, "ticketing"));

        // RC1② 统一净收入 revenue.net（派生指标，财务确认口径 2026-06-18）：
        //   net = 自营售票实付(revenue.ticket) + 酒吧已确认收入(revenue.bar) − 售票退款(ticket_refund) − 酒吧退款(bar_refund)。
        //   第三方回流不计入平台净收入；退款按经营日（BusinessDayResolver）窗口冲减当日。
        //
        // 清单#4：商户行级 net 纳入售票分量（V075 merchant 归属 + V078 allocated_revenue_cent）：
        //   商户 net = 本商户售票分量(Σ allocated) + 本商户已确认商品及服务费扣留 − 本商户售票退款分摊 − 本商户酒吧退款。
        //   平台 net 保持现有口径（售票实付全额 + Σ酒吧已确认收入 − 售票退款 − Σ酒吧退款），不改用 allocated，
        //   避免 direct 出票/无 allocated 订单造成平台口径漂移。两者一致性：allocateRevenue 保证同一订单
        //   Σallocated==订单实付，故"有发券且有 allocated"的订单其商户分量 Σ 等于平台售票分量的对应部分；
        //   仅 direct 出票/历史无 allocated 的订单不进商户行（保守不归任何商户），是平台≥Σ商户的唯一差额来源——
        //   因平台与商户用各自来源各算一次，无重复计入。
        Map<String, BigDecimal> barRevenue = repository.sumBarRevenueCentsByMerchant(businessDate, "platform");
        Map<String, BigDecimal> barRefund = repository.sumBarRefundCentsByMerchant(businessDate, "platform");
        Map<String, BigDecimal> ticketAllocated = repository.sumTicketAllocatedRevenueByMerchant(businessDate, "platform");
        Map<String, BigDecimal> ticketRefundByMerchant = repository.sumTicketRefundByMerchant(businessDate, "platform");
        // P1-C 收入闭环：合同租金、物业费、车位月租按账期首日确认（第 817 条），
        // 单列 revenue.contract_rent 展示行（平台+商户），并入商户行级 net 的租金分量。
        Map<String, BigDecimal> contractRent = repository.sumContractRentReceivableByMerchant(businessDate, "platform");
        upsertByMerchant(REVENUE_CONTRACT_RENT, "finance", businessDate,
                repository.sumContractRentReceivableByMerchant(businessDate, "finance"), now, platformTotals);
        upsertNetRevenue(businessDate, ticketRevenue, ticketRefund, barRevenue, barRefund,
                ticketAllocated, ticketRefundByMerchant, contractRent, now, platformTotals);
        // 18F 第 80 条：合同租金与净收入另出商户分项目段；净收入与商户行同一公式与归属规则，逐「商户|项目」键算。
        Map<String, BigDecimal> rentByMerchantProject = repository.sumContractRentReceivableByMerchantProject(businessDate, "finance");
        upsertByMerchantProject(REVENUE_CONTRACT_RENT, "finance", businessDate, rentByMerchantProject, now);
        putProject(projectTotals, REVENUE_CONTRACT_RENT, "finance", sumByProject(rentByMerchantProject));
        Map<String, BigDecimal> netByMerchantProject = merchantProjectNet(
                repository.sumBarRevenueCentsByMerchantProject(businessDate, "platform"),
                repository.sumBarRefundCentsByMerchantProject(businessDate, "platform"),
                repository.sumTicketAllocatedRevenueByMerchantProject(businessDate, "platform"),
                repository.sumTicketRefundByMerchantProject(businessDate, "platform"),
                repository.sumContractRentReceivableByMerchantProject(businessDate, "platform"));
        upsertByMerchantProject(REVENUE_NET, "finance", businessDate, netByMerchantProject, now);
        // 439-R2：项目净收入＝该项目下各商户分项目净收入之和（平台净收入本就＝Σ商户净收入）。
        Map<String, BigDecimal> netByProject = sumByProject(netByMerchantProject);
        putProject(projectTotals, REVENUE_NET, "finance", netByProject);

        // 待确认项#1：通票售票收入业态拆分展示（issued_entitlements.allocated_revenue_cent 按业态/商户汇总）。
        // 仅作展示口径，不并入 revenue.net：订单实付全额已在 revenue.ticket 计入，这里只是把"售票确认收入"
        // 按酒吧/游乐业态拆出展示行，与 revenue.bar（商品及服务费扣留）口径区分，避免重复计净收入。
        upsertByMerchant(REVENUE_TICKET_BAR_SHARE, "ticketing", businessDate,
                repository.sumTicketBarShareCentsByMerchant(businessDate, "ticketing"), now, platformTotals);
        upsertByMerchant(REVENUE_TICKET_AMUSEMENT_SHARE, "ticketing", businessDate,
                repository.sumTicketAmusementShareCentsByMerchant(businessDate, "ticketing"), now, platformTotals);
        Map<String, BigDecimal> barShareByMerchantProject = repository.sumTicketBarShareCentsByMerchantProject(businessDate, "ticketing");
        Map<String, BigDecimal> amusementShareByMerchantProject =
                repository.sumTicketAmusementShareCentsByMerchantProject(businessDate, "ticketing");
        upsertByMerchantProject(REVENUE_TICKET_BAR_SHARE, "ticketing", businessDate, barShareByMerchantProject, now);
        upsertByMerchantProject(REVENUE_TICKET_AMUSEMENT_SHARE, "ticketing", businessDate, amusementShareByMerchantProject, now);
        putProject(projectTotals, REVENUE_TICKET_BAR_SHARE, "ticketing", sumByProject(barShareByMerchantProject));
        putProject(projectTotals, REVENUE_TICKET_AMUSEMENT_SHARE, "ticketing", sumByProject(amusementShareByMerchantProject));

        // ROOT-04-R1 收入·第三方回流：餐饮/零售已入账、已落商户的回流订单按商户营业日（10:00 起算）落窗，按商户写快照；
        // 单列展示，不并入 revenue.net（r5-aggregation-metrics-draft「第三方回流仅计商户结算口径，不计平台净收入」定稿；V221 thirdparty 默认 exclude）。
        upsertByMerchant(REVENUE_THIRDPARTY, "finance", businessDate,
                repository.sumThirdpartyRevenueCentsByMerchant(businessDate, "merchant"), now, platformTotals);

        // T4.2 坪效（派生）：净收入 / 可经营面积（综合体主数据，complex_operating_params）。
        // 面积未配置/≤0 → 不产出（诚实空缺，AnalyticsService 目录注 unavailable，不伪造、不除零）。
        // 第十八批 DB 段 J439-15（与平台出租率「面积先加总再除」同理）：平台段＝平台净收入÷各综合体可经营面积之和，都没录不产出；
        // 项目段＝该项目净收入÷该项目可经营面积。
        BigDecimal netForPerSqm = platformTotals.getOrDefault(REVENUE_NET + "|finance", BigDecimal.ZERO);
        BigDecimal platformArea = repository.listOperatingParams().stream()
                .map(OperatingParamsRecord::operatingAreaSqm)
                .filter(area -> area != null && area.signum() > 0)
                .reduce(BigDecimal.ZERO, BigDecimal::add);
        if (platformArea.signum() > 0) {
            upsertPlatform(REVENUE_PER_SQM, "finance", businessDate,
                    netForPerSqm.divide(platformArea, 2, java.math.RoundingMode.HALF_UP), now, platformTotals);
        }
        Map<String, BigDecimal> perSqmByProject = new java.util.LinkedHashMap<>();
        netByProject.forEach((projectId, net) -> repository.findOperatingParams(projectId)
                .map(OperatingParamsRecord::operatingAreaSqm)
                .filter(area -> area != null && area.signum() > 0)
                .ifPresent(area -> perSqmByProject.put(projectId, net.divide(area, 2, java.math.RoundingMode.HALF_UP))));
        putProject(projectTotals, REVENUE_PER_SQM, "finance", perSqmByProject);
    }

    /**
     * ROOT-04-R4：只重算某营业日的收入类快照（平台、商户、项目段）并重卷该月月度累计行。
     * 不碰存量类快照（库存余额、欠费、出租率、积压等只代表当前时点）、月度期末值、异常提醒与商户汇总
     *（实施台账 ROOT-04「不能用全量历史 refreshSnapshots 破坏存量类快照」）。
     */
    @Transactional
    public void refreshRevenueMetrics(LocalDate businessDate) {
        Instant now = Instant.now(clock);
        Map<String, BigDecimal> platformTotals = new java.util.LinkedHashMap<>();
        Map<String, Map<String, BigDecimal>> projectTotals = new java.util.LinkedHashMap<>();
        upsertRevenueMetrics(businessDate, now, platformTotals, projectTotals);
        writeProjectSegments(businessDate, now, projectTotals, platformTotals);
        LocalDate monthEnd = businessDate.withDayOfMonth(businessDate.lengthOfMonth());
        LocalDate today = today();
        repository.rollupMonthlySnapshots(businessDate.withDayOfMonth(1), monthEnd.isBefore(today) ? monthEnd : today,
                MONTHLY_SUM_KEYS, java.util.List.of(), now);
    }

    /**
     * 第十八批 EO 段第 585 条 585-R2（BSM:1683「全系统的钱账统一按「营业日」归集」「按综合体分别配置」）：重算某营业日的全部流量类快照并重卷该月累计
     * 与回款率期末值；存量、异常提醒与商户汇总不碰（同 {@link #refreshRevenueMetrics}）。
     */
    @Transactional
    public void refreshFlowMetrics(LocalDate businessDate) {
        Instant now = Instant.now(clock);
        Map<String, BigDecimal> platformTotals = new java.util.LinkedHashMap<>();
        Map<String, Map<String, BigDecimal>> projectTotals = new java.util.LinkedHashMap<>();
        upsertMetrics(businessDate, now, platformTotals, projectTotals, false);
        writeProjectSegments(businessDate, now, projectTotals, platformTotals);
        LocalDate monthEnd = businessDate.withDayOfMonth(businessDate.lengthOfMonth());
        LocalDate today = today();
        repository.rollupMonthlySnapshots(businessDate.withDayOfMonth(1), monthEnd.isBefore(today) ? monthEnd : today,
                MONTHLY_SUM_KEYS, java.util.List.of(AR_COLLECTION_RATE_MTD), now);
    }

    /** M3:mtd 类月初天然重置会跳变,不做环比检测。 */
    private static final java.util.Set<String> ANOMALY_EXCLUDED_KEYS = java.util.Set.of(
            AR_COLLECTED_MTD, AR_RECEIVABLE_MTD, AR_COLLECTION_RATE_MTD);

    /** M3:检测与快照同源(读回今日/昨日 platform daily 行);小基数双侧不达门槛不报(淡季防误报)。 */
    private void detectAnomalies(LocalDate businessDate, Instant now) {
        AnalyticsRecords.AnomalyConfig config = repository.readAnomalyConfig();
        if (config == null || !config.enabled()) {
            return;
        }
        // H1(2026-07-02 拍板):节假日暴涨暴跌是正常经营不是异常——经营日落在节假日区间内自动免报。
        if (repository.isWithinHoliday(businessDate)) {
            return;
        }
        Map<String, BigDecimal> today = repository.readMetricSnapshots(businessDate, null);
        Map<String, BigDecimal> previous = repository.readMetricSnapshots(businessDate.minusDays(1), null);
        for (AnalyticsService.MetricCatalogEntry entry : AnalyticsService.METRIC_CATALOG) {
            String key = entry.metricCode();
            if (!entry.ready() || ANOMALY_EXCLUDED_KEYS.contains(key)) {
                continue;
            }
            BigDecimal current = today.get(key);
            BigDecimal base = previous.get(key);
            if (current == null || base == null || base.signum() == 0) {
                continue;
            }
            BigDecimal minBase = minBaseFor(entry.unit());
            if (current.abs().compareTo(minBase) < 0 && base.abs().compareTo(minBase) < 0) {
                continue;
            }
            BigDecimal change = current.subtract(base).abs()
                    .divide(base.abs(), 4, java.math.RoundingMode.HALF_UP);
            String risk = change.compareTo(config.highPct()) >= 0 ? "high"
                    : change.compareTo(config.surgePct()) >= 0 ? "suspicious" : null;
            if (risk == null) {
                continue;
            }
            String summary = key + " 当日 " + current.stripTrailingZeros().toPlainString()
                    + " 较前一经营日 " + base.stripTrailingZeros().toPlainString()
                    + " 变动 " + change.multiply(BigDecimal.valueOf(100)).stripTrailingZeros().toPlainString() + "%";
            repository.insertMetricAnomaly(
                    "ano_" + key.replace('.', '_') + "_" + businessDate,
                    key, entry.domain(), risk, current, base, summary, now);
        }
    }

    private BigDecimal minBaseFor(String unit) {
        return switch (unit) {
            case "cent" -> BigDecimal.valueOf(10000);   // 双侧不足 100 元的日子不比环比
            case "rate" -> new BigDecimal("0.05");
            default -> BigDecimal.TEN;
        };
    }

    /** S2:单个账龄桶 upsert(平台+商户),并累计进欠费总额 map。 */
    private void upsertAgingBucket(
            String metricKey,
            Map<String, BigDecimal> byMerchant,
            Map<String, BigDecimal> agingTotal,
            LocalDate businessDate,
            Instant now,
            Map<String, BigDecimal> platformTotals
    ) {
        Map<String, BigDecimal> rows = byMerchant == null ? Map.of() : byMerchant;
        upsertByMerchant(metricKey, "finance", businessDate, rows, now, platformTotals);
        for (Map.Entry<String, BigDecimal> entry : rows.entrySet()) {
            agingTotal.merge(entry.getKey(), entry.getValue(), BigDecimal::add);
        }
    }

    private void upsertPlatform(
            String metricKey,
            String domain,
            LocalDate businessDate,
            BigDecimal value,
            Instant now,
            Map<String, BigDecimal> platformTotals
    ) {
        BigDecimal normalized = value == null ? BigDecimal.ZERO : value;
        repository.upsertMetricSnapshot(
                new MetricSnapshotKey(metricKey, domain, PERIOD_DAILY, businessDate, SEGMENT_PLATFORM, null),
                normalized,
                PROJECTION_ETL,
                now
        );
        recordPlatformTotal(platformTotals, metricKey, domain, normalized);
    }

    private void upsertByMerchant(
            String metricKey,
            String domain,
            LocalDate businessDate,
            Map<String, BigDecimal> byMerchant,
            Instant now,
            Map<String, BigDecimal> platformTotals
    ) {
        BigDecimal platformTotal = BigDecimal.ZERO;
        for (Map.Entry<String, BigDecimal> entry : byMerchant.entrySet()) {
            BigDecimal value = entry.getValue() == null ? BigDecimal.ZERO : entry.getValue();
            platformTotal = platformTotal.add(value);
            String merchantId = entry.getKey();
            if (merchantId != null && !merchantId.isBlank()) {
                repository.upsertMetricSnapshot(
                        new MetricSnapshotKey(metricKey, domain, PERIOD_DAILY, businessDate, SEGMENT_MERCHANT, merchantId),
                        value,
                        PROJECTION_ETL,
                        now
                );
            }
        }
        // 平台口径 = 全商户合计（含 merchant_id 为 NULL 的行也并入平台总量）。
        repository.upsertMetricSnapshot(
                new MetricSnapshotKey(metricKey, domain, PERIOD_DAILY, businessDate, SEGMENT_PLATFORM, null),
                platformTotal,
                PROJECTION_ETL,
                now
        );
        recordPlatformTotal(platformTotals, metricKey, domain, platformTotal);
    }

    /**
     * 18F 第 80 条（治理地图「只逐个勾选了项目的人，只能分别查看被选中项目各自的数据。」；裁决 M737-iter4 说明（三）「跨项目经营商户的金额按项目拆分」）：
     * 商户分项目段 segment_type='merchant_project'、segment_id＝商户编号|项目编号；只写这一段、不累加平台合计（平台、商户、项目段照旧）。
     * 键为空（项目为空）的不出。
     */
    private void upsertByMerchantProject(String metricKey, String domain, LocalDate businessDate,
            Map<String, BigDecimal> byMerchantProject, Instant now) {
        for (Map.Entry<String, BigDecimal> entry : byMerchantProject.entrySet()) {
            if (entry.getKey() != null && !entry.getKey().isBlank()) {
                repository.upsertMetricSnapshot(
                        new MetricSnapshotKey(metricKey, domain, PERIOD_DAILY, businessDate, SEGMENT_MERCHANT_PROJECT, entry.getKey()),
                        nonNull(entry.getValue()),
                        PROJECTION_ETL,
                        now
                );
            }
        }
    }

    /** 18F 第 80 条：商户分项目段净收入——与商户行（upsertNetRevenue）同一公式与归属规则，按「商户|项目」键各算一遍。 */
    private Map<String, BigDecimal> merchantProjectNet(Map<String, BigDecimal> barRevenue, Map<String, BigDecimal> barRefund,
            Map<String, BigDecimal> ticketAllocated, Map<String, BigDecimal> ticketRefund, Map<String, BigDecimal> contractRent) {
        AnalyticsRecords.MerchantRevenueAttributionRule ticketRule = repository.findDefaultAttributionRule("ticket");
        AnalyticsRecords.MerchantRevenueAttributionRule barRule = repository.findDefaultAttributionRule("bar");
        AnalyticsRecords.MerchantRevenueAttributionRule rentRule = repository.findDefaultAttributionRule("contract_rent");
        java.util.Set<String> keys = new java.util.LinkedHashSet<>(barRevenue.keySet());
        keys.addAll(barRefund.keySet());
        keys.addAll(ticketAllocated.keySet());
        keys.addAll(ticketRefund.keySet());
        keys.addAll(contractRent.keySet());
        Map<String, BigDecimal> net = new java.util.LinkedHashMap<>();
        for (String key : keys) {
            net.put(key, attributionContribution(ticketRule, ticketAllocated.get(key), ticketRefund.get(key))
                    .add(attributionContribution(barRule, barRevenue.get(key), barRefund.get(key)))
                    .add(attributionContribution(rentRule, contractRent.get(key), BigDecimal.ZERO)));
        }
        return net;
    }

    /** 累积 metric 的平台口径合计（key 编码 metricKey|domain，供 project 维度复用同一 domain）。 */
    private void recordPlatformTotal(Map<String, BigDecimal> platformTotals, String metricKey, String domain, BigDecimal value) {
        platformTotals.put(metricKey + "|" + domain, value == null ? BigDecimal.ZERO : value);
    }

    /**
     * 第十八批 DB 段 439-R2（裁决 M737-iter1「汇总按项目拆分」；PGM:448）：把各指标按真实项目的值写成 segment_type='project'、
     * segment_id=项目编号（与平台、商户、商户分项目段并存，V070 唯一键含 segment_type）。不再把平台合计写成合成项目 project_1。
     * 收尾：本轮平台段写了的可加类键，在用项目本轮没取到值的补 0——项目归零时分组查询不出该项目，不补则当日快照与月度期末值停在旧值。
     */
    private void writeProjectSegments(LocalDate businessDate, Instant now, Map<String, Map<String, BigDecimal>> projectTotals,
            Map<String, BigDecimal> platformTotals) {
        java.util.List<String> activeProjects = repository.activeProjectIds();
        platformTotals.keySet().stream()
                .filter(key -> PROJECT_ADDITIVE_KEYS.contains(key) || key.startsWith(ENERGY_TOTAL_PREFIX))
                .forEach(key -> activeProjects.forEach(projectId -> projectTotals
                        .computeIfAbsent(key, ignored -> new java.util.LinkedHashMap<>()).putIfAbsent(projectId, BigDecimal.ZERO)));
        projectTotals.forEach((key, byProject) -> {
            String[] parts = key.split("\\|", 2);
            byProject.forEach((projectId, value) -> writeSegment(parts[0], parts[1], SEGMENT_PROJECT, projectId, value, businessDate, now));
        });
    }

    /** 439-R2：记某指标各项目的值（项目为空的不记）。 */
    private void putProject(Map<String, Map<String, BigDecimal>> projectTotals, String metricKey, String domain,
            Map<String, BigDecimal> byProject) {
        byProject.forEach((projectId, value) -> {
            if (projectId != null && !projectId.isBlank()) {
                projectTotals.computeIfAbsent(metricKey + "|" + domain, ignored -> new java.util.LinkedHashMap<>())
                        .put(projectId, nonNull(value));
            }
        });
    }

    /** 439-R2：「商户编号|项目编号」键按项目求和（项目为空的不出）。 */
    private Map<String, BigDecimal> sumByProject(Map<String, BigDecimal> byMerchantProject) {
        Map<String, BigDecimal> out = new java.util.LinkedHashMap<>();
        byMerchantProject.forEach((key, value) -> {
            int bar = key == null ? -1 : key.indexOf('|');
            if (bar >= 0 && bar < key.length() - 1) {
                out.merge(key.substring(bar + 1), nonNull(value), BigDecimal::add);
            }
        });
        return out;
    }

    /** 按键逐个求 分子÷分母（键取两边并集；分母 ≤ 0 置 0，同 ratio）。 */
    private Map<String, BigDecimal> ratioByKey(Map<String, BigDecimal> numerators, Map<String, BigDecimal> denominators) {
        java.util.Set<String> keys = new java.util.LinkedHashSet<>(numerators.keySet());
        keys.addAll(denominators.keySet());
        Map<String, BigDecimal> out = new java.util.LinkedHashMap<>();
        for (String key : keys) {
            out.put(key, ratio(nonNull(numerators.get(key)), nonNull(denominators.get(key))));
        }
        return out;
    }

    /** 第十八批 DB 段 437-R1、439-R1：一段出租类快照（面积照写；出租率总面积为 0、车位出租率车位数为 0 不产出）。 */
    private void writeOccupancy(String segmentType, String segmentId, AnalyticsRecords.OccupancyAreas areas, LocalDate businessDate,
            Instant now) {
        writeSegment(OCC_RENTABLE_AREA, "leasing", segmentType, segmentId, areas.rentableArea(), businessDate, now);
        writeSegment(OCC_TOTAL_AREA, "leasing", segmentType, segmentId, areas.totalArea(), businessDate, now);
        writeSegment(OCC_LEASED_AREA, "leasing", segmentType, segmentId, areas.leasedArea(), businessDate, now);
        writeSegment(OCC_SIGNED_PENDING_AREA, "leasing", segmentType, segmentId, areas.signedPendingArea(), businessDate, now);
        writeSegment(OCC_VACANT_AREA, "leasing", segmentType, segmentId, areas.vacantArea(), businessDate, now);
        if (areas.totalArea() != null && areas.totalArea().signum() > 0) {
            writeSegment(OCC_RATE, "leasing", segmentType, segmentId,
                    areas.leasedArea().divide(areas.totalArea(), 4, java.math.RoundingMode.HALF_UP), businessDate, now);
        }
        if (areas.parkingSpaces() != null && areas.parkingSpaces().signum() > 0) {
            writeSegment(OCC_PARKING_RATE, "leasing", segmentType, segmentId,
                    areas.parkingRentedSpaces().divide(areas.parkingSpaces(), 4, java.math.RoundingMode.HALF_UP), businessDate, now);
        }
    }

    /** 第十八批 DB 段 439：直接写一段日快照（平台段 segmentId 为 null），不进平台合计表。 */
    private void writeSegment(String metricKey, String domain, String segmentType, String segmentId, BigDecimal value,
            LocalDate businessDate, Instant now) {
        repository.upsertMetricSnapshot(new MetricSnapshotKey(metricKey, domain, PERIOD_DAILY, businessDate, segmentType, segmentId),
                nonNull(value), PROJECTION_ETL, now);
    }

    /**
     * 清单#18：派生并 upsert 券核销率 verify.redemption_rate = 核销数/发放数（按 merchant 行级 + 平台口径）。
     * 商户行：本商户核销数 / 本商户发放数；平台行：Σ核销数 / Σ发放数（含 merchant_id 为 NULL 的行并入平台合计）。
     * 分母为 0（当日无发放）按"不伪造"置 0，不产生除零。比率 BigDecimal 保留 4 位小数（HALF_UP）。
     */
    private void upsertRedemptionRate(
            LocalDate businessDate,
            Map<String, BigDecimal> verifyDoneByMerchant,
            Map<String, BigDecimal> issuedByMerchant,
            Instant now,
            Map<String, BigDecimal> platformTotals
    ) {
        java.util.Set<String> merchantIds = new java.util.LinkedHashSet<>();
        merchantIds.addAll(verifyDoneByMerchant.keySet());
        merchantIds.addAll(issuedByMerchant.keySet());
        BigDecimal doneTotal = BigDecimal.ZERO;
        BigDecimal issuedTotal = BigDecimal.ZERO;
        for (String merchantId : merchantIds) {
            BigDecimal done = nonNull(verifyDoneByMerchant.get(merchantId));
            BigDecimal issued = nonNull(issuedByMerchant.get(merchantId));
            doneTotal = doneTotal.add(done);
            issuedTotal = issuedTotal.add(issued);
            if (merchantId != null && !merchantId.isBlank()) {
                repository.upsertMetricSnapshot(
                        new MetricSnapshotKey(REDEMPTION_RATE, "ticketing", PERIOD_DAILY, businessDate, SEGMENT_MERCHANT, merchantId),
                        ratio(done, issued),
                        PROJECTION_ETL,
                        now
                );
            }
        }
        BigDecimal platformRate = ratio(doneTotal, issuedTotal);
        repository.upsertMetricSnapshot(
                new MetricSnapshotKey(REDEMPTION_RATE, "ticketing", PERIOD_DAILY, businessDate, SEGMENT_PLATFORM, null),
                platformRate,
                PROJECTION_ETL,
                now
        );
        recordPlatformTotal(platformTotals, REDEMPTION_RATE, "ticketing", platformRate);
    }

    /** 核销率 = 核销数/发放数；分母 ≤ 0 置 0（不伪造、不除零）。保留 4 位小数 HALF_UP。 */
    private BigDecimal ratio(BigDecimal numerator, BigDecimal denominator) {
        if (denominator == null || denominator.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        return numerator.divide(denominator, 4, java.math.RoundingMode.HALF_UP);
    }

    /**
     * RC1② + 清单#4：派生并 upsert 净收入 revenue.net（按 merchant 行级 + 平台口径）。
     * 商户行：net = 本商户售票分量(Σallocated) + 本商户已确认商品及服务费扣留 − 本商户售票退款分摊 − 本商户酒吧退款。
     * 平台行：net = 售票实付 + Σ酒吧已确认收入 − 售票退款 − Σ酒吧退款（保持现有口径，不改用 allocated）。第三方回流不计入。
     */
    private void upsertNetRevenue(
            LocalDate businessDate,
            BigDecimal ticketRevenue,
            BigDecimal ticketRefund,
            Map<String, BigDecimal> barRevenueByMerchant,
            Map<String, BigDecimal> barRefundByMerchant,
            Map<String, BigDecimal> ticketAllocatedByMerchant,
            Map<String, BigDecimal> ticketRefundByMerchant,
            Map<String, BigDecimal> contractRentByMerchant,
            Instant now,
            Map<String, BigDecimal> platformTotals
    ) {
        // 商户行级 net：本商户售票分量 + 本商户已确认商品及服务费扣留 + 本商户合同租金应收 − 本商户售票退款分摊 − 本商户酒吧退款。
        java.util.Set<String> merchantIds = new java.util.LinkedHashSet<>();
        merchantIds.addAll(barRevenueByMerchant.keySet());
        merchantIds.addAll(barRefundByMerchant.keySet());
        merchantIds.addAll(ticketAllocatedByMerchant.keySet());
        merchantIds.addAll(ticketRefundByMerchant.keySet());
        merchantIds.addAll(contractRentByMerchant.keySet());
        // V221 去硬编码:各收入来源(ticket/bar/contract_rent)的计入方式由 merchant_revenue_attribution_rules 决定,
        // 而非固定 "售票分量+酒吧实收+租金−售票退款−酒吧退款"。第三方回流单列 revenue.thirdparty，不并入 net（r5 定稿）。
        // 种子=复现现有口径(ticket share_bps=10000 全额+退款净扣 / bar gross+退款净扣 / rent gross+退款忽略),故 net 值不变。
        AnalyticsRecords.MerchantRevenueAttributionRule ticketRule = repository.findDefaultAttributionRule("ticket");
        AnalyticsRecords.MerchantRevenueAttributionRule barRule = repository.findDefaultAttributionRule("bar");
        AnalyticsRecords.MerchantRevenueAttributionRule rentRule = repository.findDefaultAttributionRule("contract_rent");
        BigDecimal platformNetFromMerchants = BigDecimal.ZERO;
        for (String merchantId : merchantIds) {
            BigDecimal revenue = nonNull(barRevenueByMerchant.get(merchantId));
            BigDecimal refund = nonNull(barRefundByMerchant.get(merchantId));
            BigDecimal ticketShare = nonNull(ticketAllocatedByMerchant.get(merchantId));
            BigDecimal ticketRefundShare = nonNull(ticketRefundByMerchant.get(merchantId));
            BigDecimal rent = nonNull(contractRentByMerchant.get(merchantId));
            if (merchantId != null && !merchantId.isBlank()) {
                BigDecimal merchantNet = attributionContribution(ticketRule, ticketShare, ticketRefundShare)
                        .add(attributionContribution(barRule, revenue, refund))
                        .add(attributionContribution(rentRule, rent, BigDecimal.ZERO));
                repository.upsertMetricSnapshot(
                        new MetricSnapshotKey(REVENUE_NET, "finance", PERIOD_DAILY, businessDate, SEGMENT_MERCHANT, merchantId),
                        merchantNet,
                        PROJECTION_ETL,
                        now
                );
                platformNetFromMerchants = platformNetFromMerchants.add(merchantNet);
            }
        }
        // 2d-3（用户裁定：平台=Σ商户防漂移）：平台 net 取 Σ各商户 net，确保平台与商户口径强一致，
        // 消除"direct 出票 / 无 merchant 归属售票造成平台 ≥ Σ商户"的漂移。
        // 第三方回流单列 revenue.thirdparty，不并入 net（r5-aggregation-metrics-draft「第三方回流仅计商户结算口径，不计平台净收入」定稿）。
        BigDecimal platformNet = platformNetFromMerchants;
        repository.upsertMetricSnapshot(
                new MetricSnapshotKey(REVENUE_NET, "finance", PERIOD_DAILY, businessDate, SEGMENT_PLATFORM, null),
                platformNet,
                PROJECTION_ETL,
                now
        );
        recordPlatformTotal(platformTotals, REVENUE_NET, "finance", platformNet);
    }

    /**
     * V221:按归因口径规则计算某收入来源对商户 net 的净贡献 = 计入收入 −（若 net_deduct）计入退款。
     * 规则缺失(理论上种子已保证存在)时兜底 gross+net_deduct,即维持原全额口径,避免聚合中断。
     */
    private BigDecimal attributionContribution(
            AnalyticsRecords.MerchantRevenueAttributionRule rule, BigDecimal revenue, BigDecimal refund) {
        if (rule == null) {
            return nonNull(revenue).subtract(nonNull(refund));
        }
        BigDecimal scaledRevenue = applyAttributionMode(rule, nonNull(revenue));
        if (!"net_deduct".equals(rule.refundAttribution())) {
            return scaledRevenue;
        }
        return scaledRevenue.subtract(applyAttributionMode(rule, nonNull(refund)));
    }

    private BigDecimal applyAttributionMode(
            AnalyticsRecords.MerchantRevenueAttributionRule rule, BigDecimal amount) {
        return switch (rule.attributionMode()) {
            case "exclude" -> BigDecimal.ZERO;
            case "share_bps" -> amount.multiply(BigDecimal.valueOf(rule.shareBps()))
                    .divide(BigDecimal.valueOf(10000), 0, java.math.RoundingMode.HALF_UP);
            default -> amount; // gross
        };
    }

    private BigDecimal nonNull(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private LocalDate today() {
        // 2d-4：经营日统一走 BusinessDayResolver（cutoff 切日），替换裸 UTC 自然日，避免跨日边界落错经营日。
        // 585-R2：各综合体换日有先后，取最先换到的一天；还没换日的综合体的昨日由尾段接着重算。
        return businessDayResolver.latestBusinessDate(Instant.now(clock));
    }
}
