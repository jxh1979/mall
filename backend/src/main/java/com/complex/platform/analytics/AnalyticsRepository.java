package com.complex.platform.analytics;

// 文件版本：V0.13

import com.complex.platform.analytics.AnalyticsRecords.AiQualityResultRecord;
import com.complex.platform.analytics.AnalyticsRecords.AiQualityTaskRecord;
import com.complex.platform.analytics.AnalyticsRecords.BusinessMetricSnapshotRecord;
import com.complex.platform.analytics.AnalyticsRecords.BusinessReviewLockRecord;
import com.complex.platform.analytics.AnalyticsRecords.CustomerIntentRecord;
import com.complex.platform.analytics.AnalyticsRecords.DashboardSnapshotRecord;
import com.complex.platform.analytics.AnalyticsRecords.MerchantHealthScoreRecord;
import com.complex.platform.analytics.AnalyticsRecords.MerchantSummaryRecord;
import com.complex.platform.analytics.AnalyticsRecords.MetricAnomalyRecord;
import com.complex.platform.analytics.AnalyticsRecords.MetricDefinitionRecord;
import com.complex.platform.analytics.AnalyticsRecords.MetricSnapshotKey;
import com.complex.platform.analytics.AnalyticsRecords.RiskAlertRecord;
import com.complex.platform.analytics.AnalyticsRecords.RiskRuleRecord;
import com.complex.platform.analytics.AnalyticsRecords.RobotMetricRecord;
import com.complex.platform.analytics.AnalyticsRecords.StaffServiceScoreRecord;
import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

public interface AnalyticsRepository {

    // BI S0(2026-07-02 拍板):收入类聚合按「窗口域」取经营日窗——展示键用各业务域自己的切分
    // (bar=06:00 等,V201 可配),跨域相加的 revenue.net 分量一律传 "platform"(对齐基准 04:00,防混窗)。


    /** project_id -> business_entity_id（projects ⋈ merchants），供 group-overview groupBy=entity 派生。 */
    default Map<String, String> projectBusinessEntityMap() {
        return Map.of();
    }

    List<AiQualityResultRecord> listAiQualityResults();

    List<AiQualityTaskRecord> listAiQualityTasks();

    AiQualityTaskRecord saveAiQualityTask(AiQualityTaskRecord task);

    AiQualityResultRecord saveAiQualityResult(AiQualityResultRecord result);

    List<CustomerIntentRecord> listCustomerIntents();

    DashboardSnapshotRecord getP0OverviewDashboard();

    List<BusinessMetricSnapshotRecord> listBusinessMetricSnapshots();

    List<MerchantHealthScoreRecord> listMerchantHealthScores();

    /**
     * 按商户 scope 列出商户健康分（analytics_merchant_health_scores.merchant_id = token scope）。
     * 商户面数据：商户只能看到本商户的健康分。默认在内存过滤，JdbcAnalyticsRepository 用 SQL 谓词下推。
     * 隔离闸口（AC-ISO-1）：提供 merchant_id 行级 scoped 读通道。
     */
    default List<MerchantHealthScoreRecord> listMerchantHealthScoresByMerchant(String merchantId) {
        if (merchantId == null) return listMerchantHealthScores();
        return listMerchantHealthScores().stream()
                .filter(s -> merchantId.equals(s.merchantId()))
                .toList();
    }

    List<MerchantSummaryRecord> listAnalyticsMerchants();

    /**
     * 按商户 scope 列出商户经营摘要（analytics_merchant_summaries.merchant_id = token scope）。
     * 商户面数据：商户只能看到本商户的经营摘要。默认在内存过滤，JdbcAnalyticsRepository 用 SQL 谓词下推。
     * 隔离闸口（AC-ISO-1）：提供 merchant_id 行级 scoped 读通道。
     */
    default List<MerchantSummaryRecord> listAnalyticsMerchantsByMerchant(String merchantId) {
        if (merchantId == null) return listAnalyticsMerchants();
        return listAnalyticsMerchants().stream()
                .filter(s -> merchantId.equals(s.merchantId()))
                .toList();
    }

    /**
     * M737：在这些项目经营的商户编号（V441 表注释：「商户经营项目＝merchants.project_id（主项目）加本表；本表只放主项目以外追加的项目」）。
     * 空集合返回空。默认空（供无需此能力的内存测试替身）；真实实现见 JdbcAnalyticsRepository。
     */
    default java.util.Set<String> listMerchantIdsOperatingIn(java.util.Collection<String> projectIds) {
        return java.util.Set.of();
    }

    List<MetricAnomalyRecord> listMetricAnomalies();

    java.util.Optional<MetricAnomalyRecord> findMetricAnomalyById(String id);

    /** 处置事务内加行锁读(SELECT ... FOR UPDATE),串行化同一异常的并发处置,避免升级重复建告警产生孤儿。 */
    java.util.Optional<MetricAnomalyRecord> findMetricAnomalyByIdForUpdate(String id);

    MetricAnomalyRecord updateMetricAnomalyDisposition(String id, String status, String note,
            String disposedBy, java.time.Instant disposedAt, String escalatedAlertId,
            java.time.Instant resolvedAt);

    List<MetricDefinitionRecord> listMetricDefinitions();

    List<RiskAlertRecord> listRiskAlerts();

    RiskAlertRecord saveRiskAlert(RiskAlertRecord alert);

    /** V216 经营复盘锁定：写入一条锁定凭据（幂等键唯一）。 */
    BusinessReviewLockRecord saveReviewLock(BusinessReviewLockRecord lock);

    /** V216 经营复盘锁定：按 token 项目 scope 读回已锁定（projectScope=null 见全量，非空仅本项目）。 */
    List<BusinessReviewLockRecord> listReviewLocks(String projectScope);

    Optional<RiskAlertRecord> findRiskAlertById(String id);

    RiskAlertRecord updateRiskAlert(RiskAlertRecord alert);

    List<RiskRuleRecord> listRiskRules();

    List<RobotMetricRecord> listRobotMetrics();

    List<StaffServiceScoreRecord> listStaffServiceScores();

    // --- T12 看板真实聚合 / 行级隔离 ---

    /**
     * 读取某经营日、某 scope（null=平台口径，非空=商户口径）下的指标快照。
     * 返回 metric_key -> actual_value。商户口径只返回 segment_type='merchant' 且 segment_id=scope 的行；
     * 平台口径只返回 segment_type='platform' 的行。
     */
    Map<String, BigDecimal> readMetricSnapshots(LocalDate businessDate, String scope);

    /** 最近一个有 ETL 快照的经营日（无则返回 empty）。 */
    Optional<LocalDate> latestEtlBusinessDate(String scope);

    /** ETL upsert 一个指标快照（按 V070 唯一键幂等）。 */
    void upsertMetricSnapshot(MetricSnapshotKey key, BigDecimal actualValue, String projectionMethod, Instant createdAt);

    // T4.2 坪效：综合体经营参数（complex_operating_params，V160）——可经营面积主数据，坪效 revenue.per_sqm 据此派生。

    /** 读某综合体经营参数（含可经营面积）；无配置返回 empty（坪效该日诚实空缺）。 */
    Optional<OperatingParamsRecord> findOperatingParams(String projectId);

    /** 列出全部综合体经营参数（后台配置页）。 */
    List<OperatingParamsRecord> listOperatingParams();

    /** 按 project_id upsert 经营参数（ON CONFLICT DO UPDATE 幂等）。 */
    OperatingParamsRecord upsertOperatingParams(OperatingParamsRecord record);

    // ETL 聚合源（从真实业务表读取，按 segment 维度返回 segmentId -> 聚合值；segmentId=null 行表示平台口径）。

    /** Σ ticket_orders.amount_cent（pay_status='paid'）——售票收入；ticket_orders 无 merchant_id，仅平台口径。 */
    /**
     * S3:出租面积盘(as-of 时点)。分母口径(2026-07-02 拍板):商铺+摊位(shop/booth)且非人工不可租;
     * 车位(parking)单列不与铺位混算;容器类(楼栋/楼层/区块)与公共区域面积重叠/不出租,不进分母。
     * 已租=有生效合同覆盖当日;已签待交=绑定待生效合同、或已生效但未到生效日的合同(SpaceRentalDerivationSql.SIGNED_PENDING_LATERAL,
     * 与铺位看板同口径,第十八批 CE 段 403-R1;不算已租,单列)。
     * 第十八批 DB 段 437-R1：另出空置面积（可租铺位中既不算已租、也不是已签待交）；439-R1：按空间所属项目分组
     * （键＝项目编号，空间无项目的归空串键，只进平台合计）。
     */
    Map<String, AnalyticsRecords.OccupancyAreas> occupancyAreasByProject(LocalDate asOf);

    /** 全平台出租面积盘＝各项目之和（便捷读法）。 */
    default AnalyticsRecords.OccupancyAreas occupancyAreas(LocalDate asOf) {
        return AnalyticsRecords.OccupancyAreas.sum(occupancyAreasByProject(asOf).values());
    }

    /** HP-P01：各项目该营业日的停车看板事实（无停车数据的项目不出现）。 */
    Map<String, AnalyticsRecords.ParkingDayFacts> parkingDayFacts(LocalDate businessDate);

    /** S3:90 天内到期的生效合同数(到期预警 KPI)。 */
    long countExpiringContracts(LocalDate asOf, int windowDays);

    // M737：以下 6 个钻取明细方法带末参 projectIds（可触及项目）——null=不过滤（只有平台管理员，含项目列为空的行；M737-F07），
    //   非 null 只出项目列落在集合内的行（项目列为空的行不出），空集合一行不出。原签名保留为「平台全量便捷重载」（传 null）。
    /** S3 钻取:未出租的铺位明细(平台全量便捷重载=不按项目过滤)。 */
    default java.util.List<AnalyticsRecords.VacantSpaceRow> listVacantSpaces(LocalDate asOf, int limit, int offset) {
        return listVacantSpaces(asOf, limit, offset, null);
    }
    /** S3 钻取:未出租的铺位明细(shop/booth,含推导租赁态,实时与快照同过滤)。projectIds 非 null 按 spaces.project_id 过滤。 */
    java.util.List<AnalyticsRecords.VacantSpaceRow> listVacantSpaces(LocalDate asOf, int limit, int offset,
            java.util.Collection<String> projectIds);

    /** H1:列节假日区间(按年份过滤;year=null 全部,按年份+起始日排序)。 */
    java.util.List<AnalyticsRecords.HolidayPeriod> listHolidayPeriods(Integer year);

    /** H1:录入/修正节假日区间(同名同年唯一,幂等覆盖;source=seed/fetched/manual)。 */
    AnalyticsRecords.HolidayPeriod upsertHolidayPeriod(String holidayName, int holidayYear,
            LocalDate startDate, LocalDate endDate, String source, java.time.Instant now);

    /** H1:某经营日是否落在任一节假日区间内(异常检测免报用——节假日暴涨暴跌是正常经营)。 */
    boolean isWithinHoliday(LocalDate businessDate);

    /** H1:区间聚合(节假日对比用):sumKeys=区间累计,lastKeys=区间末时点;返回 metric_key -> value。 */
    Map<String, BigDecimal> aggregateRange(LocalDate start, LocalDate end,
            java.util.List<String> sumKeys, java.util.List<String> lastKeys);

    /** M4:商户经营汇总真管道——从当日商户维快照(净收入/核销)+风险告警+最新账单状态聚合,
     * 每商户一行最新态(V017 演示种子已清)。口径:收入与看板同源;单量=当日核销;风险=open告警数。 */
    void refreshMerchantSummaries(LocalDate businessDate, java.time.Instant now);

    /** M3:代码指标目录同步进 analytics_metric_definitions(单一事实源投影;异常表 FK 前置)。 */
    void syncMetricDefinitions(java.util.List<AnalyticsRecords.MetricDefinitionSyncRow> rows, java.time.Instant now);

    /** M3:写入一条指标异常(id 幂等,同日同指标只记一次)。 */
    void insertMetricAnomaly(String id, String metricKey, String domain, String riskLevel,
            BigDecimal observedValue, BigDecimal expectedValue, String summary, java.time.Instant detectedAt);

    /** M3:读异常检测阈值配置(default 行;无行返回 null=检测关闭)。 */
    AnalyticsRecords.AnomalyConfig readAnomalyConfig();

    /** V219 提醒窗天数配置:列全部键值。 */
    java.util.List<AnalyticsRecords.NotificationWindow> listNotificationWindows();

    /** V219 提醒窗天数配置:按 key 幂等 upsert,返回落库行。 */
    AnalyticsRecords.NotificationWindow upsertNotificationWindow(String windowKey, int days, Integer minDays, Integer maxDays,
            String description, String updatedBy, java.time.Instant now);

    /** V218 AI/对标阈值(单例 default)。 */
    AnalyticsRecords.AiThresholds readAiThresholds();

    AnalyticsRecords.AiThresholds upsertAiThresholds(java.math.BigDecimal minConfidence,
            java.math.BigDecimal benchmarkDeviation, String updatedBy, java.time.Instant now);

    /** V221 商户级收入归因口径:列全部规则(default + merchant 特例)。 */
    java.util.List<AnalyticsRecords.MerchantRevenueAttributionRule> listRevenueAttributionRules();

    /** V221:按 revenue_source 取 default 口径规则(聚合读)。 */
    AnalyticsRecords.MerchantRevenueAttributionRule findDefaultAttributionRule(String revenueSource);

    /** V221:新增/更新一条归因口径规则(维护接口)。 */
    AnalyticsRecords.MerchantRevenueAttributionRule upsertRevenueAttributionRule(
            AnalyticsRecords.MerchantRevenueAttributionRule rule, String updatedBy, java.time.Instant now);

    /** 结算配置中心批0:把归因规则草案(is_draft=TRUE)复核转正为正式(FALSE)。返回更新行数(0=非草案/不存在)。
     *  默认无操作(供无需此能力的内存测试替身);真实实现见 JdbcAnalyticsRepository。 */
    default int activateAttributionRuleDraft(String id, String updatedBy, java.time.Instant now) {
        return 0;
    }

    /** 差人转正守卫(项5):读该归因规则草案的起草人 updated_by(不存在/非草案返 null);默认无操作,真实实现见 JdbcAnalyticsRepository。 */
    default String attributionRuleDraftUpdatedBy(String id) {
        return null;
    }

    /** V220 招商漏斗:线索总数/已达意向/已签约(按 created_at 落经营日窗口)。 */
    AnalyticsRecords.LeasingFunnel leasingFunnel(java.time.LocalDate businessDate, String windowDomain);

    /** V220 第三方回流营业额(integration_order_syncs 无 merchant_id → 仅平台级;租售比分母)。 */
    java.math.BigDecimal sumThirdpartyTurnoverCents(java.time.LocalDate businessDate, String windowDomain);

    /** P1c 店级/业态级租售比取数：按 accounting_period=YYYY-MM 汇租金、按经营日窗口汇第三方回流营业额，
     *  已归属商户行 + 未归属营业额桶。默认空聚合（供无需此能力的内存测试替身）；真实实现见 JdbcAnalyticsRepository。 */
    default AnalyticsRecords.RentToSalesAggregate rentToSales(String period) {
        return new AnalyticsRecords.RentToSalesAggregate(java.util.List.of(), 0L, java.util.List.of());
    }

    /**
     * 结算B2 放弃权益额外收入取数：settlement_transactions 的 unverified_expired 归项目流水，
     * 按 权益类型桶 × 票种（issued_entitlements.bar_id：NULL=通票 / 非空=单独门票）交叉聚合，
     * 金额取权威 unverified_amount_cent、笔数 COUNT(*)；窗口 [start(含), end(不含)) 经营日切分。
     * 默认空聚合（供无需此能力的内存测试替身）；真实实现见 JdbcAnalyticsRepository。
     */
    default java.util.List<AnalyticsRecords.AbandonedEntitlementCell> abandonedEntitlementRevenue(
            LocalDate start, LocalDate end) {
        return java.util.List.of();
    }

    /** M3:更新异常检测阈值配置(经营参数页后台可调)。 */
    AnalyticsRecords.AnomalyConfig upsertAnomalyConfig(BigDecimal surgePct, BigDecimal highPct, BigDecimal minPct, BigDecimal maxPct,
            boolean enabled, String updatedBy, java.time.Instant now);

    /** M1 月度滚动汇总:把当月 daily platform 行聚成 monthly 行(business_date=月首日)。
     * 混合口径(2026-07-02 拍板④):sumKeys=流量类月累计,lastKeys=存量/比率类期末时点;
     * 白名单外的键不做月度行(月度需重算窗口的比率如 P50/超时率不伪造)。幂等(V070 唯一索引)。 */
    void rollupMonthlySnapshots(LocalDate monthFirst, LocalDate upTo,
            java.util.List<String> sumKeys, java.util.List<String> lastKeys, java.time.Instant now);

    /** M1:读某月 monthly platform 快照(metric_key -> actual_value);无行返回空 map。 */
    Map<String, BigDecimal> readMonthlySnapshots(LocalDate monthFirst);

    /** S4 工单时效:响应P50=responded_at 落窗、处理P50=completed_at 落窗且有 assigned_at、
     * 超时分母=handle_due_at 落窗、分子=其中完成晚于时限或未完成且时限已过、积压=asOf 时点未完成存量。 */
    AnalyticsRecords.WorkOrderSla workOrderSla(java.time.Instant start, java.time.Instant end, java.time.Instant asOf);

    /** S4 钻取:超时工单明细(平台全量便捷重载=不按项目过滤)。 */
    default java.util.List<AnalyticsRecords.OverdueWorkOrderRow> listOverdueWorkOrders(
            java.time.Instant start, java.time.Instant end, java.time.Instant asOf, int limit, int offset) {
        return listOverdueWorkOrders(start, end, asOf, limit, offset, null);
    }
    /** S4 钻取:超时工单明细(与 wo.overdue_rate 分子同过滤同口径)。projectIds 非 null 按 facility_work_orders.project_id 过滤。 */
    java.util.List<AnalyticsRecords.OverdueWorkOrderRow> listOverdueWorkOrders(
            java.time.Instant start, java.time.Instant end, java.time.Instant asOf, int limit, int offset,
            java.util.Collection<String> projectIds);

    /** 清单#13 商户服务工单时效(同 facility 窗):流转无响应节点故 responseP50 恒为 null;
     * 处理P50=closed_at 落窗(提交→关单);超时分母=due_at 落窗且非 cancelled、
     * 分子=其中 sla_breached(V120 升级作业在办期间过限标记)或关单晚于时限或未完成且时限已过(实时兜底);
     * 积压=asOf 时点未完成存量(不含 resolved/closed/cancelled)。 */
    AnalyticsRecords.WorkOrderSla merchantWorkOrderSla(java.time.Instant start, java.time.Instant end, java.time.Instant asOf);

    /** 清单#13 钻取:商户服务工单超时明细(平台全量便捷重载=不按项目过滤)。 */
    default java.util.List<AnalyticsRecords.OverdueWorkOrderRow> listOverdueMerchantWorkOrders(
            java.time.Instant start, java.time.Instant end, java.time.Instant asOf, int limit, int offset) {
        return listOverdueMerchantWorkOrders(start, end, asOf, limit, offset, null);
    }
    /** 清单#13 钻取:商户服务工单超时明细(与 mwo.overdue_rate 分子同过滤同口径;表无 code 列,code 为 null)。
     * projectIds 非 null 只出在这些项目经营的商户的工单（经营项目的定义同 {@link #listMerchantIdsOperatingIn}）。 */
    java.util.List<AnalyticsRecords.OverdueWorkOrderRow> listOverdueMerchantWorkOrders(
            java.time.Instant start, java.time.Instant end, java.time.Instant asOf, int limit, int offset,
            java.util.Collection<String> projectIds);

    /** S5 能耗:窗内按表计类型合计 consumption(电/水/气/冷热单位不同,不跨类合计)。 */
    Map<String, BigDecimal> energyConsumptionByType(java.time.Instant start, java.time.Instant end);

    /** S5:窗内异常读数计数(abnormal_reason 非空)。 */
    long countAbnormalReadings(java.time.Instant start, java.time.Instant end);

    /** S5 钻取:异常读数明细(平台全量便捷重载=不按项目过滤)。 */
    default java.util.List<AnalyticsRecords.AbnormalReadingRow> listAbnormalReadings(
            java.time.Instant start, java.time.Instant end, int limit, int offset) {
        return listAbnormalReadings(start, end, limit, offset, null);
    }
    /** S5 钻取:异常读数明细(与 energy.abnormal_count 同过滤同口径)。projectIds 非 null 按 energy_meters.project_id 过滤。 */
    java.util.List<AnalyticsRecords.AbnormalReadingRow> listAbnormalReadings(
            java.time.Instant start, java.time.Instant end, int limit, int offset,
            java.util.Collection<String> projectIds);

    /** S3 钻取:到期预警合同明细(平台全量便捷重载=不按项目过滤)。 */
    default java.util.List<AnalyticsRecords.ExpiringContractRow> listExpiringContracts(LocalDate asOf, int windowDays, int limit, int offset) {
        return listExpiringContracts(asOf, windowDays, limit, offset, null);
    }
    /** S3 钻取:到期预警合同明细(生效合同按到期日升序,含绑定面积)。projectIds 非 null 按 contracts.project_id 过滤。 */
    java.util.List<AnalyticsRecords.ExpiringContractRow> listExpiringContracts(LocalDate asOf, int windowDays, int limit, int offset,
            java.util.Collection<String> projectIds);

    /**
     * S2:应收账龄桶(as-of 时点存量,direction=receivable、未结清、已过应收日)。
     * 返回 bucket -> (merchantId(可空=未挂商户) -> 未清金额);bucket in a0_30/a31_60/a61_90/a90p。
     */
    Map<String, Map<String, BigDecimal>> arOverdueAgingByMerchant(LocalDate asOf);

    /** S2:月窗实收(ar_ap_payments.payment_time 落窗,仅 receivable 项)。 */
    BigDecimal arCollectedCentsBetween(java.time.Instant start, java.time.Instant end);

    /** S2:月窗应收(due_date 落 [monthStart, endExclusive),receivable 全额,不含未来月)。 */
    BigDecimal arReceivableDueCentsBetween(LocalDate monthStart, LocalDate endExclusive);

    /** S2 钻取:欠费商户明细排行(平台全量便捷重载=不按项目过滤)。 */
    default java.util.List<AnalyticsRecords.ArDebtorRow> listOverdueDebtors(LocalDate asOf, String bucket, int limit, int offset) {
        return listOverdueDebtors(asOf, bucket, limit, offset, null);
    }
    /** S2 钻取:欠费商户明细排行(实时,按未清金额降序;bucket 可空=全部)。projectIds 非 null 按 ar_ap_items.project_id 过滤。 */
    java.util.List<AnalyticsRecords.ArDebtorRow> listOverdueDebtors(LocalDate asOf, String bucket, int limit, int offset,
            java.util.Collection<String> projectIds);

    BigDecimal sumTicketRevenueCents(LocalDate businessDate, String windowDomain);

    /**
     * RC1②：Σ ticket_refunds.refund_amount_cent——自营售票退款（按 created_at 落经营日窗口，与 T7 日结口径一致）；
     * 本方法为平台口径退款总额（不按商户拆）；商户维退款分量见 sumTicketRefundByMerchant（V220 后直挂 merchant_id）。用于 revenue.net 派生时冲减自营售票收入。
     */
    BigDecimal sumTicketRefundCents(LocalDate businessDate, String windowDomain);

    /** 酒吧已确认商品收入 + 原经营日最新服务费扣留；代收小费、员工应发及待确认金额不计。 */
    Map<String, BigDecimal> sumBarRevenueCentsByMerchant(LocalDate businessDate, String windowDomain);

    /**
     * 酒吧实际退成的商品分项，按应付实际足额付款时点落窗；未核实分项不当成全部商品。
     * 服务费退款影响原经营日的月结扣留，不再把服务费或小费现金退款重复冲减商品收入。
     */
    Map<String, BigDecimal> sumBarRefundCentsByMerchant(LocalDate businessDate, String windowDomain);

    /**
     * 待确认项#1：通票售票收入的"业态拆分展示口径"——按 issued_entitlements.allocated_revenue_cent
     * 汇总当日发放的、业态映射到酒吧的权益分配收入；返回 merchantId(可 null) -> 金额。
     * 仅作展示（revenue.ticket_bar_share），不并入 revenue.net：订单实付全额已在 revenue.ticket 计入，
     * revenue.bar 仅取已确认商品收入及服务费扣留，不含通票售票分摊。
     */
    Map<String, BigDecimal> sumTicketBarShareCentsByMerchant(LocalDate businessDate, String windowDomain);

    /**
     * 待确认项#1：通票售票收入业态拆分——映射到游乐的权益分配收入；返回 merchantId(可 null) -> 金额。
     * 仅作展示（revenue.ticket_amusement_share），不并入 revenue.net（同上理由）。
     */
    Map<String, BigDecimal> sumTicketAmusementShareCentsByMerchant(LocalDate businessDate, String windowDomain);

    /**
     * 清单#4：本商户售票分量——Σ issued_entitlements.allocated_revenue_cent 按 merchant_id 汇总（按 created_at 落经营日窗口）。
     * 与 revenue.ticket（ticket_orders 实付全额，平台口径）口径互补：allocateRevenue 保证同一订单 Σallocated==订单实付，
     * 故 Σmerchant(allocated) 等于 Σ有发券订单的实付；direct 出票/无 allocated 的权益（allocated_revenue_cent IS NULL）不计，
     * 保守不归任何商户（避免凭空摊派）。返回 merchantId(可 null) -> 金额，并入商户行级 revenue.net 的售票分量。
     */
    Map<String, BigDecimal> sumTicketAllocatedRevenueByMerchant(LocalDate businessDate, String windowDomain);

    /**
     * 清单#4：本商户售票退款分量——V220 后 ticket_refunds 直挂 merchant_id（受理退款的销售商户 = 原订单 merchant_id），
     * 按 created_at 落经营日窗口，直接 GROUP BY merchant_id 汇总退款额（不再按 allocated 占比反推分摊）。
     * merchant_id 为 null（平台直营单）保守不归任何商户。返回 merchantId -> 退款额，用于商户行级 revenue.net 冲减。
     */
    Map<String, BigDecimal> sumTicketRefundByMerchant(LocalDate businessDate, String windowDomain);

    /**
     * P1-C 收入闭环：合同租金、物业费、车位月租按账期首日逐期确认，抽成租金等不排计划的按到期日，汇总到 merchant_id。
     * 返回 merchantId -> 金额（合同账单 merchant_id 恒非空），并入商户行级 revenue.net 的租金分量。
     */
    Map<String, BigDecimal> sumContractRentReceivableByMerchant(LocalDate businessDate, String windowDomain);

    /** count amusement_verifications(verification_result='success')——游乐核销人次；无 merchant_id，仅平台口径。 */
    BigDecimal countAmusementVerificationSuccess(LocalDate businessDate);

    /** count ticket_verifications(status='success')——核销数；返回 merchantId(可 null) -> 计数。 */
    Map<String, BigDecimal> countTicketVerificationSuccessByMerchant(LocalDate businessDate);

    /**
     * 第十八批 Q 段 147-R1（BSM:1820「核销：……拒绝数。」；ENUM:43 拒绝＝规则不允许，失败＝设备或网络原因，两态分列）：
     * count ticket_verifications(status='rejected')——拒绝数，不含失败；与核销数同窗、同 merchant 维度。default 空供测试替身。
     */
    default Map<String, BigDecimal> countTicketVerificationRejectedByMerchant(LocalDate businessDate) {
        return Map.of();
    }

    /**
     * T4.3 分时段客流：成功核销按经营日窗口内 created_at 的小时（0~23）分桶计数。
     * 平台口径（scope 空）合并 ticket_verifications + amusement_verifications；
     * 商户口径仅本商户 ticket_verifications（amusement_verifications 无 merchant_id，不并入）。
     * 返回 hour(0~23) -> 计数（稀疏，缺的小时由上层补 0）。
     */
    Map<Integer, Long> hourlyTrafficCounts(LocalDate businessDate, Optional<String> merchantScope);

    /**
     * 清单#18：券发放数——count issued_entitlements(created_at 落经营日窗口)，作为券核销率分母。
     * 与核销数 countTicketVerificationSuccessByMerchant 同 merchant 维度，便于派生 redemption_rate=核销数/发放数。
     * 返回 merchantId(可 null) -> 计数。
     */
    Map<String, BigDecimal> countTicketIssuedByMerchant(LocalDate businessDate);

    /** count customers(created_at 当日)——新增会员；无 merchant_id，仅平台口径。 */
    BigDecimal countNewMembers(LocalDate businessDate);

    /** Σ inventory_stock_balances.quantity——库存余额（截至当日的存量快照）；返回 merchantId(可 null) -> 数量。 */
    Map<String, BigDecimal> sumInventoryBalanceByMerchant();

    /**
     * 缺货预警计数（按 SKU 绝对值阈值，财务确认口径）：count(SKU 现存量 &lt; 该 SKU 的安全库存阈值)。
     * 阈值取 inventory_items.min_quantity（绝对值/SKU 可配），阈值 ≤ 0 视为不预警。返回 merchantId(可 null) -> 数量。
     */
    Map<String, BigDecimal> countLowStockByMerchant();

    // 18F 第 80 条（治理地图「只逐个勾选了项目的人，只能分别查看被选中项目各自的数据。」；裁决 M737-iter4 说明（三）「跨项目经营商户的金额按项目拆分」）：
    // 指标快照商户分项目段取数——与上列商户口径同谓词，键为「商户编号|项目编号」，项目为空的键为 null（ETL 不出行）。default 空供测试替身。

    default Map<String, BigDecimal> sumBarRevenueCentsByMerchantProject(LocalDate businessDate, String windowDomain) {
        return Map.of();
    }

    default Map<String, BigDecimal> sumBarRefundCentsByMerchantProject(LocalDate businessDate, String windowDomain) {
        return Map.of();
    }

    default Map<String, BigDecimal> sumTicketBarShareCentsByMerchantProject(LocalDate businessDate, String windowDomain) {
        return Map.of();
    }

    default Map<String, BigDecimal> sumTicketAmusementShareCentsByMerchantProject(LocalDate businessDate, String windowDomain) {
        return Map.of();
    }

    default Map<String, BigDecimal> sumTicketAllocatedRevenueByMerchantProject(LocalDate businessDate, String windowDomain) {
        return Map.of();
    }

    default Map<String, BigDecimal> sumTicketRefundByMerchantProject(LocalDate businessDate, String windowDomain) {
        return Map.of();
    }

    default Map<String, BigDecimal> sumContractRentReceivableByMerchantProject(LocalDate businessDate, String windowDomain) {
        return Map.of();
    }

    default Map<String, BigDecimal> countTicketVerificationSuccessByMerchantProject(LocalDate businessDate) {
        return Map.of();
    }

    default Map<String, BigDecimal> countTicketVerificationRejectedByMerchantProject(LocalDate businessDate) {
        return Map.of();
    }

    default Map<String, BigDecimal> countTicketIssuedByMerchantProject(LocalDate businessDate) {
        return Map.of();
    }

    default Map<String, BigDecimal> sumInventoryBalanceByMerchantProject() {
        return Map.of();
    }

    default Map<String, BigDecimal> countLowStockByMerchantProject() {
        return Map.of();
    }

    default Map<String, BigDecimal> countManualBackfillByMerchantProject(LocalDate businessDate, String windowDomain) {
        return Map.of();
    }

    default Map<String, Map<String, BigDecimal>> arOverdueAgingByMerchantProject(LocalDate asOf) {
        return Map.of();
    }

    // 第十八批 DB 段 439-R2（裁决 M737-iter1「汇总按项目拆分」）：指标快照项目段取数——与上列平台口径同谓词、同营业日窗，
    // 键＝真实项目编号，项目为空的行只进平台段（不出）。default 空供测试替身。

    default Map<String, BigDecimal> countAmusementVerificationSuccessByProject(LocalDate businessDate) {
        return Map.of();
    }

    default Map<String, BigDecimal> countTicketVerificationSuccessByProject(LocalDate businessDate) {
        return Map.of();
    }

    default Map<String, BigDecimal> countTicketVerificationRejectedByProject(LocalDate businessDate) {
        return Map.of();
    }

    default Map<String, BigDecimal> countTicketIssuedByProject(LocalDate businessDate) {
        return Map.of();
    }

    default Map<String, BigDecimal> sumTicketRevenueCentsByProject(LocalDate businessDate, String windowDomain) {
        return Map.of();
    }

    default Map<String, BigDecimal> sumTicketRefundCentsByProject(LocalDate businessDate, String windowDomain) {
        return Map.of();
    }

    default Map<String, BigDecimal> sumInventoryBalanceByProject() {
        return Map.of();
    }

    default Map<String, BigDecimal> countLowStockByProject() {
        return Map.of();
    }

    default Map<String, BigDecimal> countManualBackfillByProject(LocalDate businessDate, String windowDomain) {
        return Map.of();
    }

    default Map<String, BigDecimal> arCollectedCentsBetweenByProject(java.time.Instant start, java.time.Instant end) {
        return Map.of();
    }

    default Map<String, BigDecimal> arReceivableDueCentsBetweenByProject(LocalDate monthStart, LocalDate endExclusive) {
        return Map.of();
    }

    default Map<String, BigDecimal> countExpiringContractsByProject(LocalDate asOf, int windowDays) {
        return Map.of();
    }

    default Map<String, AnalyticsRecords.WorkOrderSla> workOrderSlaByProject(java.time.Instant start, java.time.Instant end,
            java.time.Instant asOf) {
        return Map.of();
    }

    default Map<String, Map<String, BigDecimal>> energyConsumptionByProjectAndType(java.time.Instant start, java.time.Instant end) {
        return Map.of();
    }

    default Map<String, BigDecimal> countAbnormalReadingsByProject(java.time.Instant start, java.time.Instant end) {
        return Map.of();
    }

    default Map<String, AnalyticsRecords.LeasingFunnel> leasingFunnelByProject(LocalDate businessDate, String windowDomain) {
        return Map.of();
    }

    /** 439-R2 收尾：在用项目（projects 状态为启用）编号，项目段可加类指标按它补 0。 */
    default java.util.List<String> activeProjectIds() {
        return java.util.List.of();
    }

    /** 439-R2 收尾：项目编号→名称（全部状态，停用项目的历史行也有名字），集团总览项目列用。 */
    default Map<String, String> projectNames() {
        return Map.of();
    }

    /** 第十八批 EO 段 591-R1：主体编号→名称，集团总览按主体看时的行名用。 */
    default Map<String, String> businessEntityNames() {
        return Map.of();
    }

    /** 第十八批 DB 段 J438-06：出租与到期页车位出租明细（as-of 时点；projectIds 同 listVacantSpaces）。 */
    default AnalyticsRecords.ParkingRentalDetail parkingRentalDetail(LocalDate asOf, java.util.Collection<String> projectIds) {
        return new AnalyticsRecords.ParkingRentalDetail(List.of(), List.of());
    }

    /** count(supervisor_review_decisions pending) + count(analytics_risk_alerts open)——待复核；无 merchant_id，仅平台口径。 */
    BigDecimal countPendingReview();

    // --- P2 集团/跨项目汇总（R6-D13）---

    /**
     * 某经营日有 ETL 商户口径快照（segment_type='merchant', projection_method='etl_aggregate'）的去重商户数。
     * 作为集团总览"商户数"指标的真实来源（当日活跃于看板聚合的商户），无快照返回 0，不伪造。
     */
    long countMerchantsWithEtlSnapshot(LocalDate businessDate);

    // --- ⑤ 集团多项目 ETL 维度（segment_type='project' 按 project_id 分组聚合）---

    /**
     * 列出某经营日有 ETL project 口径快照（segment_type='project', projection_method='etl_aggregate'）的去重 project_id。
     * 集团总览据此产出 per-project rollup 行；单综合体 → 单 project_id，多综合体 → 多行真实 rollup。
     * 无 project 口径快照返回空（调用方回退到平台口径单行，向后兼容），不伪造。
     */
    default List<String> listProjectIdsWithEtlSnapshot(LocalDate businessDate) {
        return List.of();
    }

    /**
     * 读取某经营日、某 project_id 的 ETL project 口径指标快照（segment_type='project', segment_id=projectId）。
     * 返回 metric_key -> actual_value。与 {@link #readMetricSnapshots} 同口径，仅 segment 维度不同。
     */
    default Map<String, BigDecimal> readProjectMetricSnapshots(LocalDate businessDate, String projectId) {
        return Map.of();
    }

    /**
     * 某经营日某项目下有 ETL 商户分项目快照（segment_type='merchant_project'，segment_id＝商户|项目）的去重商户数（第十八批 DB 段 J439-08，PGM:445）。
     */
    default long countMerchantsWithEtlSnapshotByProject(LocalDate businessDate, String projectId) {
        return countMerchantsWithEtlSnapshot(businessDate);
    }

    // ==== KPI 统一明细（指标登记簿，2026-07-18 方案A）：明细行与合计同一 SQL 谓词同源 ====

    /** revenue.ticket 明细：已支付票务订单（经营日窗，按下单时间），合计=Σamount_cent（与 sumTicketRevenueCents 同谓词）。 */
    default AnalyticsRecords.MetricDetailRows ticketRevenueDetail(java.time.Instant start, java.time.Instant end, int limit, int offset) {
        return ticketRevenueDetail(start, end, limit, offset, null);
    }

    default AnalyticsRecords.MetricDetailRows ticketRevenueDetail(java.time.Instant start, java.time.Instant end, int limit, int offset, java.util.Collection<String> projectScope) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** finance.recon_diff_count 明细：对账差异逐笔（start/end 可空=全历史），合计=COUNT(*)。 */
    default AnalyticsRecords.MetricDetailRows reconciliationDifferenceDetail(java.time.Instant start, java.time.Instant end, int limit, int offset) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** energy.total_electricity（及每平米电耗分子）明细：电表读数（经营日窗），合计=Σconsumption（与 energyConsumptionByType 同谓词）。 */
    default AnalyticsRecords.MetricDetailRows electricityReadingDetail(java.time.Instant start, java.time.Instant end, int limit, int offset) {
        return electricityReadingDetail(start, end, limit, offset, null);
    }

    default AnalyticsRecords.MetricDetailRows electricityReadingDetail(java.time.Instant start, java.time.Instant end, int limit, int offset, java.util.Collection<String> projectScope) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** energy.electricity_per_sqm 分母明细：可租空间（商铺/摊位、非停用），独立于出租率总面积。 */
    default AnalyticsRecords.MetricDetailRows rentableSpaceDetail(int limit, int offset) {
        return rentableSpaceDetail(limit, offset, null);
    }

    default AnalyticsRecords.MetricDetailRows rentableSpaceDetail(int limit, int offset, java.util.Collection<String> projectScope) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    // 项目作用域收紧（2026-07-19；M737 起为可触及项目的集合）：以下带 Collection<String> projectScope 的明细方法加
    //   (:all_projects OR <scope_col> IN (:project_ids)) 谓词（明细+总行数+合计同谓词）——
    //   null scope=平台全量（行为不变）；非 null 只出 scope 列落在集合内的行；空集合 0 行、合计 0。scope 列见 MetricRegistry.PROJECT_SCOPE_COLUMNS。
    //   各方法配「平台口径便捷重载」（无 projectScope=传 null），供既有平台级调用/一致性测试原样调用。
    /** finance.ar_balance 明细（平台口径便捷重载=空项目作用域）。 */
    default AnalyticsRecords.MetricDetailRows arOpenReceivableDetail(LocalDate asOf, int limit, int offset) {
        return arOpenReceivableDetail(asOf, limit, offset, null);
    }
    /** finance.ar_balance 明细：逾期未清应收（as-of=截至日），合计=Σunpaid_amount_cent（与 arOverdueAgingByMerchant 同谓词）。projectScope 非 null 按 project_id 落在集合内过滤。 */
    default AnalyticsRecords.MetricDetailRows arOpenReceivableDetail(LocalDate asOf, int limit, int offset, java.util.Collection<String> projectScope) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    // ==== KPI 统一明细·第二批（酒吧域）====

    /** revenue.bar 明细：整单商品收入与原经营日服务费扣留；待确认行金额为空，合计只含已确认金额。 */
    default AnalyticsRecords.MetricDetailRows barSettlementRevenueDetail(java.time.Instant start, java.time.Instant end, int limit, int offset) {
        return barSettlementRevenueDetail(start, end, limit, offset, null);
    }

    default AnalyticsRecords.MetricDetailRows barSettlementRevenueDetail(java.time.Instant start, java.time.Instant end, int limit, int offset, java.util.Collection<String> projectScope) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** bar.order_count / bar.order_amount 明细：酒吧订单全状态（start/end 可空=全历史，与列表页 listOrders 平台口径同谓词）；sumAmount=true 合计Σtotal_amount_cent，false 合计笔数。 */
    default AnalyticsRecords.MetricDetailRows barOrderDetail(java.time.Instant start, java.time.Instant end, boolean sumAmount, int limit, int offset) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** bar.open_order_count 明细：当前未完结订单（状态非 paid/cancelled、下单时间早于截至窗末；状态按台账当前值），合计=COUNT(*)。 */
    default AnalyticsRecords.MetricDetailRows barOpenOrderDetail(java.time.Instant asOfEnd, int limit, int offset) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** bar.saved_bottle_count 明细：存酒登记全状态（start/end 可空=全历史，与存酒页 listSavedBottles 平台口径同谓词），合计=COUNT(*)。 */
    default AnalyticsRecords.MetricDetailRows savedBottleDetail(java.time.Instant start, java.time.Instant end, int limit, int offset) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** bar.saved_bottle_stored 明细：当前在存（status='stored'、存入时间早于截至窗末），合计=COUNT(*)。 */
    default AnalyticsRecords.MetricDetailRows savedBottleStoredDetail(java.time.Instant asOfEnd, int limit, int offset) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** bar.saved_bottle_quantity 明细：全部登记行（存入时间早于截至窗末），合计=Σremaining_quantity（台账当前值）。 */
    default AnalyticsRecords.MetricDetailRows savedBottleQuantityDetail(java.time.Instant asOfEnd, int limit, int offset) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** 游乐经营日按各综合体批准版本解析；projectScope为空集合时不返回任何项目。 */
    default AnalyticsRecords.MetricDetailRows amusementComplexDetail(String key, LocalDate from, LocalDate to, java.time.Instant now,
            boolean allHistory, int limit, int offset, java.util.Collection<String> projectScope) {
        throw new UnsupportedOperationException("游乐综合体营业日明细未接线");
    }

    // ==== KPI 统一明细·第三批（票务域）：谓词逐字同各页面既有取数 ====

    /** ticket.order_count / ticket.paid_order_count 明细：票务订单（start/end 可空=全历史，与 GET /ticketing/orders 平台口径同谓词）；paidOnly=true 加 pay_status='paid'；合计=COUNT(*)。 */
    default AnalyticsRecords.MetricDetailRows ticketOrderDetail(java.time.Instant start, java.time.Instant end, boolean paidOnly, int limit, int offset) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** ticket.pending_issue_count 明细：当前待出票订单（issue_status<>'issued'、下单时间早于截至窗末；出票状态按台账当前值），合计=COUNT(*)。 */
    default AnalyticsRecords.MetricDetailRows ticketPendingIssueDetail(java.time.Instant asOfEnd, int limit, int offset) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** amusement.session_count / amusement.session_capacity 明细：游乐场次（start/end 可空=全历史，与 GET /amusement/sessions 平台口径同谓词）；sumCapacity=true 合计Σcapacity，false 合计场次数。 */
    default AnalyticsRecords.MetricDetailRows amusementSessionDetail(java.time.Instant start, java.time.Instant end, boolean sumCapacity, int limit, int offset) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** amusement.group_booking_count / amusement.group_reserved_capacity 明细：团体/包场预约（start/end 可空=全历史，与 GET /amusement/group-bookings 平台口径同谓词）；sumReserved=true 合计Σreserved_capacity，false 合计笔数。 */
    default AnalyticsRecords.MetricDetailRows amusementGroupBookingDetail(java.time.Instant start, java.time.Instant end, boolean sumReserved, int limit, int offset) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** amusement.entry_count / amusement.exit_count 明细：游乐核销按方向（entry=direction='entry'或空、含全部结果；exit=direction='exit'；start/end 可空=全历史，与 GET /amusement/verifications 默认无筛选全量同谓词），合计=COUNT(*)。 */
    default AnalyticsRecords.MetricDetailRows amusementVerificationDirectionDetail(java.time.Instant start, java.time.Instant end, boolean entry, int limit, int offset) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** amusement.inspection_count 明细：安全巡检全状态（start/end 可空=全历史，与 GET /amusement/safety-inspections 平台口径同谓词），合计=COUNT(*)。 */
    default AnalyticsRecords.MetricDetailRows amusementInspectionDetail(java.time.Instant start, java.time.Instant end, int limit, int offset) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** amusement.inspection_pending_rectification 明细：当前待整改巡检（COALESCE(rectification_status,overall_result)∈待整改白名单、创建时间早于截至窗末；状态按台账当前值），合计=COUNT(*)。 */
    default AnalyticsRecords.MetricDetailRows amusementInspectionPendingRectificationDetail(java.time.Instant asOfEnd, int limit, int offset) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** finance.ap_balance 明细：应付欠款余额（as-of），direction='payable'，同 arOpenReceivableDetail 结构。 */
    /** finance.ap_balance 明细（平台口径便捷重载=空项目作用域）。 */
    default AnalyticsRecords.MetricDetailRows apOpenPayableDetail(LocalDate asOf, int limit, int offset) {
        return apOpenPayableDetail(asOf, limit, offset, null);
    }
    default AnalyticsRecords.MetricDetailRows apOpenPayableDetail(LocalDate asOf, int limit, int offset, java.util.Collection<String> projectScope) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** 工资明细与汇总必须按附加工资查看权限在分页前过滤；null 仅表示已有授权的全量。 */
    default AnalyticsRecords.MetricDetailRows apOpenPayableDetail(LocalDate asOf, int limit, int offset,
            java.util.Collection<String> projectScope, java.util.Set<String> payrollItemIds) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** finance.ar_balance_aging90p 明细：应收逾期90天以上余额（as-of），应收谓词 + 逾期天数>90。 */
    /** finance.ar_balance_aging90p 明细（平台口径便捷重载=空项目作用域）。 */
    default AnalyticsRecords.MetricDetailRows arOverdueAging90pDetail(LocalDate asOf, int limit, int offset) {
        return arOverdueAging90pDetail(asOf, limit, offset, null);
    }
    default AnalyticsRecords.MetricDetailRows arOverdueAging90pDetail(LocalDate asOf, int limit, int offset, java.util.Collection<String> projectScope) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** settlement.* 明细：通票核销结算流水（transaction_type='verification_settled'）；summaryMode∈{count,amount,tickets}。 */
    /** settlement.* 明细（平台口径便捷重载=空项目作用域）。 */
    default AnalyticsRecords.MetricDetailRows settlementTransactionDetail(java.time.Instant start, java.time.Instant end, String summaryMode, int limit, int offset) {
        return settlementTransactionDetail(start, end, summaryMode, limit, offset, null);
    }
    default AnalyticsRecords.MetricDetailRows settlementTransactionDetail(java.time.Instant start, java.time.Instant end, String summaryMode, int limit, int offset, java.util.Collection<String> projectScope) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    // ==== KPI 统一明细·第五批（人事域）：谓词逐字同各列表端点既有取数 ====

    /** staff.shift_count 明细：排班按 work_date 落 [from,to] 闭区间（同 listShifts 平台口径谓词），合计=COUNT(*)。 */
    /** staff.shift_count 明细（平台口径便捷重载=空项目作用域）。 */
    default AnalyticsRecords.MetricDetailRows staffShiftDetail(LocalDate from, LocalDate to, int limit, int offset) {
        return staffShiftDetail(from, to, limit, offset, null);
    }
    default AnalyticsRecords.MetricDetailRows staffShiftDetail(LocalDate from, LocalDate to, int limit, int offset, java.util.Collection<String> projectScope) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** staff.attendance_count / staff.attendance_late_count 明细：考勤按 punched_at 落自然日窗 [from 00:00, to+1 00:00)（同 listAttendanceOn，不走经营日切）；lateOnly=true 加 judgement='late'；合计=COUNT(*)。 */
    /** staff.attendance_* 明细（平台口径便捷重载=空项目作用域）。 */
    default AnalyticsRecords.MetricDetailRows staffAttendanceDetail(LocalDate from, LocalDate to, boolean lateOnly, int limit, int offset) {
        return staffAttendanceDetail(from, to, lateOnly, limit, offset, null);
    }
    default AnalyticsRecords.MetricDetailRows staffAttendanceDetail(LocalDate from, LocalDate to, boolean lateOnly, int limit, int offset, java.util.Collection<String> projectScope) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** staff.payroll_net_total / staff.payroll_statement_count 明细：薪资单按 month 落 [fromMonth,toMonth] 闭区间（同 listPayrollStatements）；sumTotal=true 合计Σtotal_cent，false 合计份数。 */
    /** staff.payroll_* 明细（平台口径便捷重载=空项目作用域）。 */
    default AnalyticsRecords.MetricDetailRows staffPayrollDetail(LocalDate from, LocalDate to, boolean sumTotal, int limit, int offset) {
        return staffPayrollDetail(from, to, sumTotal, limit, offset, null);
    }
    default AnalyticsRecords.MetricDetailRows staffPayrollDetail(LocalDate from, LocalDate to, boolean sumTotal, int limit, int offset, java.util.Collection<String> projectScope) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** 工资指标按已核项目、发薪主体及商户范围过滤后分页和汇总。 */
    default AnalyticsRecords.MetricDetailRows staffPayrollDetail(LocalDate from, LocalDate to, boolean sumTotal, int limit,
            int offset, java.util.Collection<String> projectScope, java.util.Collection<String> statementIds) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** staff.pending_leave_count 明细：待审请假（status='pending'、提交时间早于截至日窗末；状态按台账当前值），合计=COUNT(*)。 */
    /** staff.pending_leave_count 明细（平台口径便捷重载=空项目作用域）。 */
    default AnalyticsRecords.MetricDetailRows staffPendingLeaveDetail(LocalDate asOf, int limit, int offset) {
        return staffPendingLeaveDetail(asOf, limit, offset, null);
    }
    default AnalyticsRecords.MetricDetailRows staffPendingLeaveDetail(LocalDate asOf, int limit, int offset, java.util.Collection<String> projectScope) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** staff.active_headcount 明细：在职员工账号（account_type='staff'、status='active'、建号早于截至日窗末），合计=COUNT(*)。 */
    /** staff.active_headcount 明细（平台口径便捷重载=空项目作用域）。 */
    default AnalyticsRecords.MetricDetailRows staffActiveHeadcountDetail(LocalDate asOf, int limit, int offset) {
        return staffActiveHeadcountDetail(asOf, limit, offset, null);
    }
    default AnalyticsRecords.MetricDetailRows staffActiveHeadcountDetail(LocalDate asOf, int limit, int offset, java.util.Collection<String> projectScope) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** traffic.amusement 明细：成功游乐核销记录（verification_result='success'，两方向），合计=COUNT(*)。谓词同 ETL countAmusementVerificationSuccess。 */
    default AnalyticsRecords.MetricDetailRows amusementVerificationSuccessDetail(java.time.Instant start, java.time.Instant end, int limit, int offset) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** verify.done 明细：成功票务核销记录（status='success'），合计=COUNT(*)。谓词同 ETL countTicketVerificationSuccessByMerchant 平台合计。 */
    default AnalyticsRecords.MetricDetailRows ticketVerificationSuccessDetail(java.time.Instant start, java.time.Instant end, int limit, int offset) {
        return ticketVerificationSuccessDetail(start, end, limit, offset, null);
    }

    default AnalyticsRecords.MetricDetailRows ticketVerificationSuccessDetail(java.time.Instant start, java.time.Instant end, int limit, int offset, java.util.Collection<String> projectScope) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** member.new 明细：新增客人账号（建号落窗、status NOT IN ('deregistered','blacklisted')；仅脱敏列），合计=COUNT(*)。谓词同 ETL countNewMembers。 */
    default AnalyticsRecords.MetricDetailRows newMemberDetail(java.time.Instant start, java.time.Instant end, int limit, int offset) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** risk.pending_review 明细：待复核主管审批（review_status='pending_review'）+ 未处置风险预警（status='open'），产生时间早于截至日窗末，合计=COUNT(*)。谓词同 ETL countPendingReview。 */
    default AnalyticsRecords.MetricDetailRows pendingReviewDetail(LocalDate asOf, int limit, int offset) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    // ==== ROOT-04（BSM「经营看板」章「主要指标」：收入「第三方回流收入」、供应链「采购到货」、风险「补录数量」）====

    /** revenue.thirdparty ETL：餐饮/零售已入账回流订单（sync_type='order'、status='synced'、已落商户）按商户合计（分），按回流落库时刻落窗。 */
    default Map<String, BigDecimal> sumThirdpartyRevenueCentsByMerchant(LocalDate businessDate, String windowDomain) {
        return Map.of();
    }

    /** revenue.thirdparty 明细：与 ETL 同谓词的回流订单逐笔，合计=金额（分）之和。 */
    default AnalyticsRecords.MetricDetailRows thirdpartyRevenueDetail(java.time.Instant start, java.time.Instant end, int limit, int offset) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }

    /** supply.received：采购收货登记按商品及单位分组（合格接收/实到/拒收/到货次数），不跨单位合计。projectScope 语义同其他明细；merchantId 非空只算该商户。 */
    default java.util.List<Map<String, Object>> purchaseReceivedGroups(java.time.Instant start, java.time.Instant end,
            java.util.Collection<String> projectScope, String merchantId) {
        return java.util.List.of();
    }

    /** supply.received 明细：每一次到货一行，合计不出标量（summaryValue=null），groups=同谓词分组合计。 */
    default AnalyticsRecords.MetricDetailRows purchaseReceivedDetail(java.time.Instant start, java.time.Instant end, int limit, int offset,
            java.util.Collection<String> projectScope) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, null, java.util.List.of());
    }

    /** risk.manual_backfill ETL：补录申请（锁账后补录、无可信领取时刻补证、交接扫码补录、销售归属补录、服务责任补录）按提交时刻落窗、按商户计笔数（无商户的并入平台）。 */
    default Map<String, BigDecimal> countManualBackfillByMerchant(LocalDate businessDate, String windowDomain) {
        return Map.of();
    }

    /** risk.manual_backfill 总览：同谓词按当前状态分列笔数；merchantId 非空只算该商户。 */
    default Map<String, Long> manualBackfillStatusCounts(java.time.Instant start, java.time.Instant end, String merchantId) {
        return Map.of();
    }

    /** risk.manual_backfill 明细：每笔补录申请一行（不出原因原文），合计=COUNT(*)。 */
    default AnalyticsRecords.MetricDetailRows manualBackfillDetail(java.time.Instant start, java.time.Instant end, int limit, int offset,
            java.util.Collection<String> projectScope) {
        return new AnalyticsRecords.MetricDetailRows(java.util.List.of(), 0, BigDecimal.ZERO);
    }
}
