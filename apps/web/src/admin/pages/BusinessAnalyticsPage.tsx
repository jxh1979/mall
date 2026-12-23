import React from "react";
import { AdminDataState } from "../components/AdminDataState";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { DashboardProjectSelect, withProject } from "../components/DashboardProjectSelect";
import { Sparkline, MiniBars } from "../components/MiniChart";
import { loadSecondary, loadSecondaryIfPermitted, useAdminResource } from "../hooks/useAdminResource";
import { hasPermissions } from "../security/PermissionGate";
import { RowDetailDrawer, cnDate, type RowDetailField } from "../components/RowDetailDrawer";
import { GuidedFlowModal } from "../components/GuidedFlowModal";
import { MetricDetailLink, useMetricKpiValue } from "../components/MetricDetailEntry";
import type { AdminPageProps, AnomalyDispositionEventRow, BusinessMetricSnapshotRow, BusinessReviewLockRow, DashboardScope, MetricAnomalyRow, MetricDefinitionRow } from "../types";
import { formatMetricDomain, formatMetricName } from "../i18n/metricLabels";
import { formatBusinessStatus } from "../i18n/statusLabels";
import { KEY_VALUE_LABELS } from "../i18n/fieldLabels";

// 第十八批 BE 段第 378 条 378-R1（ENUM:217「风险四级 低（进列表）、中（待复核）、高（生成工单+通知主管）、严重（可冻结/停用/强制审批）」；PGM:287）：
// 风险等级按四级名显示，取值 normal、suspicious、high、critical 与风控预警页同一张码表。
const riskLevelLabel = (code?: string | null) => (code ? KEY_VALUE_LABELS.risk_level?.[code] ?? formatBusinessStatus(code) : "—");

const TEXT = {
  title: "经营分析",
  description: "把收入、票务、酒吧、游乐、商户健康和风险指标沉淀成可复盘经营视图；当前以正式指标快照、指标定义和异常接口为准，不伪造预测或商业智能生产口径。",
  loadFailed: "经营分析数据读取失败",
  totalMetrics: "指标快照",
  upward: "上升趋势",
  anomalies: "异常指标",
  avgVariance: "平均偏离",
  domain: "业务域",
  allDomains: "全部",
  lockNote: "复盘说明",
  lockSnapshot: "锁定复盘快照",
  lockedTitle: "已锁定复盘",
  lockedEmpty: "暂无锁定记录",
  locking: "锁定中…",
  empty: "暂无经营指标",
  boundary: "经营分析用于管理复盘和趋势判断；敏感财务仍按角色权限脱敏，AI 预测和外部商业智能系统的生产口径不在本页伪造。",
  metricKey: "指标",
  businessDate: "日期",
  actualValue: "实际值",
  baselineValue: "基准值",
  varianceRate: "偏离率",
  trend: "趋势",
  segment: "分组",
  definition: "指标定义",
  owner: "负责人",
  riskLevel: "风险等级",
  observed: "观测值",
  expected: "预期值",
  summary: "摘要",
  disposition: "处置",
  disposeTitle: "处置异常",
  dispositionStatus: "处置状态",
  disposer: "处置人",
  dispositionNote: "处置说明",
  disposedAt: "处置时间",
  escalatedAlert: "关联告警",
  anomalyStatusFilter: "状态筛选",
  timelineTitle: "处置历史时间线",
  timelineEmpty: "暂无处置记录(该异常尚未处置)。",
};

// 异常处置状态中文标签(open 未处置 / acknowledged 已阅 / resolved 已处置 / false_positive 误报 / escalated 已转告警)。
const ANOMALY_STATUS_LABELS: Record<string, string> = {
  open: "待处置",
  acknowledged: "已阅",
  resolved: "已处置",
  false_positive: "误报",
  escalated: "已转告警",
};

function anomalyStatusLabel(status?: string) {
  if (!status) return "—";
  return ANOMALY_STATUS_LABELS[status] ?? formatBusinessStatus(status);
}

const ANOMALY_ACTION_LABELS: Record<string, string> = {
  acknowledge: "标记已阅",
  resolve: "标记已处置",
  false_positive: "标记误报",
  escalate: "转告警",
};

// 从当前状态可迁移的处置动作(与后端状态机一致;终态返回空=不可再处置)。
function availableDispositionActions(status?: string): string[] {
  if (status === "open") return ["acknowledge", "resolve", "false_positive", "escalate"];
  if (status === "acknowledged") return ["resolve", "false_positive", "escalate"];
  if (status === "escalated") return ["resolve", "false_positive"];
  return [];
}

// 处置历史时间线单条格式化:时间 · 处置人 · 动作(原状态→新状态) · 说明/生成的告警号。
function formatTimelineEntry(entry: AnomalyDispositionEventRow): string {
  const meta = entry.metadata ?? {};
  const when = entry.occurredAt ? new Date(entry.occurredAt).toLocaleString("zh-CN", { hour12: false }) : "—";
  const who = entry.authContext || entry.actorId || "系统";
  const action = meta.action ? (ANOMALY_ACTION_LABELS[meta.action] ?? meta.action) : "处置";
  const parts = [`${when} · ${who} · ${action}（${anomalyStatusLabel(meta.fromStatus)}→${anomalyStatusLabel(meta.toStatus)}）`];
  if (meta.note) parts.push(`说明:${meta.note}`);
  if (meta.escalatedAlertId) parts.push(`生成告警:${meta.escalatedAlertId}`);
  return parts.join(" · ");
}

function numberValue(value: unknown) {
  const parsed = Number(value ?? 0);
  return Number.isFinite(parsed) ? parsed : 0;
}

function formatNumber(value: unknown) {
  return new Intl.NumberFormat("zh-CN", { maximumFractionDigits: 2 }).format(numberValue(value));
}

function formatPercent(value: unknown) {
  return `${(numberValue(value) * 100).toFixed(1)}%`;
}

function trendLabel(value?: string) {
  if (value === "up") return "上升";
  if (value === "down") return "下降";
  if (value === "flat") return "持平";
  // unknown / 缺数据统一显示「—」，不把技术码直出给管理层。
  return "—";
}

function rowDomain(row: BusinessMetricSnapshotRow | MetricDefinitionRow | MetricAnomalyRow) {
  return row.domain ?? "unknown";
}

// KPI 聚焦视图（照 OrganizationMerchantPage 样板）：点 KPI 数字=带 ?kpi= 参数重进本页，
// 只渲染对应明细表并按需过滤。snapshots=指标快照表；upward=指标快照表(仅上升)；anomalies=异常指标表。
// 平均偏离是派生统计、本页无承载明细表 → 保留为纯数字不可点（见报告说明）。
type KpiTarget = "snapshots" | "upward" | "anomalies";
function readKpiFocusFromUrl(): KpiTarget | null {
  if (typeof window === "undefined") return null;
  const target = new URLSearchParams(window.location.search).get("kpi");
  return target === "snapshots" || target === "upward" || target === "anomalies" ? target : null;
}
function kpiFocusTitle(target: KpiTarget): string {
  if (target === "upward") return "上升趋势指标";
  if (target === "anomalies") return "异常指标";
  return "指标快照";
}

export function BusinessAnalyticsPage({ api, setActionResult, setGlobalError, navigateTo, effectivePermissions }: AdminPageProps) {
  const [snapshots, setSnapshots] = React.useState<BusinessMetricSnapshotRow[]>([]);
  const [definitions, setDefinitions] = React.useState<MetricDefinitionRow[]>([]);
  const [anomalies, setAnomalies] = React.useState<MetricAnomalyRow[]>([]);
  const [domainFilter, setDomainFilter] = React.useState("all");
  const [lockNote, setLockNote] = React.useState("");
  const [formError, setFormError] = React.useState("");
  // T4.3 分时段客流：traffic-hourly 端点的 24 桶（hour/count）。
  const [hourly, setHourly] = React.useState<Array<{ hour: number; count: number }>>([]);
  // 第十八批 EO 段 486-R3：页面上选的综合体，空＝没选；实际看的是哪一个以分时段客流响应的 projectId 为准，坪效、品类占比三个数跟它。
  const project = React.useRef("");
  const [scope, setScope] = React.useState<DashboardScope | null>(null);
  // V216 真落库：加载时读回已锁定复盘（刷新/换人后仍可见），锁定按钮走后端接口。
  const [reviewLocks, setReviewLocks] = React.useState<BusinessReviewLockRow[]>([]);
  const [locking, setLocking] = React.useState(false);
  // 批2 副资源容错：客流/定义/异常/复盘四块各自降级，主资源=指标快照(snapshots)始终裸取。
  const [hourlyNotice, setHourlyNotice] = React.useState<string | null>(null);
  const [definitionsNotice, setDefinitionsNotice] = React.useState<string | null>(null);
  const [anomaliesNotice, setAnomaliesNotice] = React.useState<string | null>(null);
  const [reviewLocksNotice, setReviewLocksNotice] = React.useState<string | null>(null);
  // 引导式流程 phase-9：新建复盘锁收起为主按钮 + 分步引导弹窗（业务域/说明分步核对后提交）。
  const [lockOpen, setLockOpen] = React.useState(false);
  const [kpiFocus, setKpiFocus] = React.useState<KpiTarget | null>(readKpiFocusFromUrl);
  // 行明细抽屉：整行可点 → 指标快照/定义/异常完整字段（域/趋势/风险/状态中文·时间中文）。
  const [detail, setDetail] = React.useState<{ title: string; fields: RowDetailField[] } | null>(null);
  // BI 异常处置流转:状态筛选 + 逐条处置(已阅/已处置/误报/转告警)。
  const [anomalyStatusFilter, setAnomalyStatusFilter] = React.useState("all");
  const [disposeTarget, setDisposeTarget] = React.useState<MetricAnomalyRow | null>(null);
  const [disposeAction, setDisposeAction] = React.useState("acknowledge");
  const [disposeNote, setDisposeNote] = React.useState("");
  const [disposing, setDisposing] = React.useState(false);
  // 处置历史时间线(append-only,读 audit_events)：打开处置弹窗时按需拉取,展示该异常的完整处置轨迹。
  const [timeline, setTimeline] = React.useState<AnomalyDispositionEventRow[]>([]);
  const [timelineLoading, setTimelineLoading] = React.useState(false);

  // 第十八批 DB 段 J439-21（已-15「改成店名、人名、单号、百分比」、规矩 40）：项目段写项目名称，取不到照旧写编号。
  // EO 段 588-R1：商户段写「商户:店名」，段型先认范围码表——通用码表里 merchant 是账号类型「商户员工」。
  function segmentLabel(row: BusinessMetricSnapshotRow) {
    return row.segmentType === "platform" || !row.segmentType ? "平台" : `${KEY_VALUE_LABELS.scope_type?.[row.segmentType] ?? formatBusinessStatus(row.segmentType)}:${row.segmentName ?? row.segmentId ?? "-"}`;
  }

  function openSnapshotDetail(row: BusinessMetricSnapshotRow) {
    setDetail({
      title: `指标快照明细 · ${formatMetricName(row.metricKey)}`,
      fields: [
        { label: TEXT.businessDate, value: row.businessDate ?? "—" },
        { label: TEXT.metricKey, value: formatMetricName(row.metricKey) },
        { label: TEXT.domain, value: formatMetricDomain(row.domain) },
        { label: TEXT.actualValue, value: formatNumber(row.actualValue) },
        { label: TEXT.baselineValue, value: formatNumber(row.baselineValue) },
        { label: TEXT.varianceRate, value: formatPercent(row.varianceRate) },
        { label: TEXT.trend, value: trendLabel(row.trendDirection) },
        { label: TEXT.segment, value: segmentLabel(row) },
      ],
    });
  }

  function openDefinitionDetail(row: MetricDefinitionRow) {
    setDetail({
      title: `指标定义明细 · ${formatMetricName(row.metricKey)}`,
      fields: [
        { label: TEXT.metricKey, value: formatMetricName(row.metricKey) },
        { label: TEXT.domain, value: formatMetricDomain(row.domain) },
        { label: "单位", value: row.unit ?? "—" },
        { label: "口径说明", value: row.calculationNote ?? "—" },
        { label: "状态", value: row.status === "active" ? "启用" : "停用(数据源未就绪)" },
      ],
    });
  }

  function openAnomalyDetail(row: MetricAnomalyRow) {
    setDetail({
      title: `异常指标明细 · ${formatMetricName(row.metricKey)}`,
      fields: [
        { label: TEXT.metricKey, value: formatMetricName(row.metricKey) },
        { label: TEXT.riskLevel, value: riskLevelLabel(row.riskLevel) },
        { label: TEXT.observed, value: formatNumber(row.observedValue) },
        { label: TEXT.expected, value: formatNumber(row.expectedValue) },
        { label: TEXT.summary, value: row.summary ?? "—" },
        { label: TEXT.dispositionStatus, value: anomalyStatusLabel(row.status) },
        { label: "发现时间", value: row.detectedAt ? new Date(row.detectedAt).toLocaleString("zh-CN", { hour12: false }) : "—" },
        { label: TEXT.disposer, value: row.disposedBy ?? "—" },
        { label: TEXT.dispositionNote, value: row.dispositionNote ?? "—" },
        { label: TEXT.disposedAt, value: row.disposedAt ? new Date(row.disposedAt).toLocaleString("zh-CN", { hour12: false }) : "—" },
        { label: TEXT.escalatedAlert, value: row.escalatedAlertId ?? "—" },
      ],
    });
  }

  React.useEffect(() => {
    const onPopState = () => setKpiFocus(readKpiFocusFromUrl());
    window.addEventListener("popstate", onPopState);
    return () => window.removeEventListener("popstate", onPopState);
  }, []);

  function enterKpiFocus(target: KpiTarget) {
    const params = new URLSearchParams(window.location.search);
    params.set("kpi", target);
    window.history.pushState(window.history.state, "", `${window.location.pathname}?${params.toString()}`);
    setKpiFocus(target);
    (document.querySelector(".admin-content") ?? window).scrollTo({ top: 0 });
  }

  function exitKpiFocus() {
    const params = new URLSearchParams(window.location.search);
    params.delete("kpi");
    const search = params.toString();
    window.history.pushState(window.history.state, "", `${window.location.pathname}${search ? `?${search}` : ""}`);
    setKpiFocus(null);
    (document.querySelector(".admin-content") ?? window).scrollTo({ top: 0 });
  }

  // 无权限副资源不请求（根因修）：异常端点需 analytics.risk_alert.view、审阅锁端点需 analytics.review.lock，页面基础权限 analytics.dashboard.view 不含之。
  const canRiskAlert = hasPermissions(effectivePermissions, ["analytics.risk_alert.view"]);
  const canReviewLock = hasPermissions(effectivePermissions, ["analytics.review.lock"]);
  const { loading, error, reload } = useAdminResource(
    async () => {
      // M3(2026-07-02 拍板):定义/异常两块接真管道——定义=代码指标目录每日同步(单一事实源投影),
      // 异常=日环比突变检测(阈值经营参数页可调)。演示种子已随 V207 清除。
      const [snapshotRows, hourlyResp, definitionRows, anomalyRows, lockRows] = await Promise.all([
        api.get<BusinessMetricSnapshotRow[]>("/api/v1/analytics/business-metric-snapshots"),
        loadSecondary(() => api.get<DashboardScope & { businessDate?: string; buckets?: Array<{ hour: number; count: number }> }>(withProject("/api/v1/analytics/traffic-hourly", project.current)), { buckets: [] as Array<{ hour: number; count: number }> }),
        loadSecondary(() => api.get<MetricDefinitionRow[]>("/api/v1/analytics/metric-definitions"), [] as MetricDefinitionRow[]),
        loadSecondaryIfPermitted(canRiskAlert, () => api.get<MetricAnomalyRow[]>("/api/v1/analytics/metric-anomalies"), [] as MetricAnomalyRow[]),
        loadSecondaryIfPermitted(canReviewLock, () => api.get<BusinessReviewLockRow[]>("/api/v1/analytics/review-locks"), [] as BusinessReviewLockRow[]),
      ]);
      setSnapshots(snapshotRows);
      setHourly(hourlyResp.data?.buckets ?? []);
      setHourlyNotice(hourlyResp.notice);
      if (!hourlyResp.notice) setScope(hourlyResp.data);
      setDefinitions(definitionRows.data);
      setDefinitionsNotice(definitionRows.notice);
      setAnomalies(anomalyRows.data);
      setAnomaliesNotice(anomalyRows.notice);
      setReviewLocks(lockRows.data);
      setReviewLocksNotice(lockRows.notice);
    },
    { onError: setGlobalError, fallbackMessage: TEXT.loadFailed, onStart: () => setGlobalError(null) },
  );

  const domains = Array.from(new Set(snapshots.map(rowDomain))).filter(Boolean).sort();
  const filteredSnapshots = domainFilter === "all" ? snapshots : snapshots.filter((row) => rowDomain(row) === domainFilter);

  const upwardCount = filteredSnapshots.filter((row) => row.trendDirection === "up").length;
  const averageVariance = filteredSnapshots.length === 0 ? 0 : filteredSnapshots.reduce((sum, row) => sum + numberValue(row.varianceRate), 0) / filteredSnapshots.length;

  // 按指标聚合时间序列：同一 metricKey 下按 businessDate 升序的 actualValue 构成 sparkline，
  // 并用「实际值 vs 基准值」迷你柱状图替代纯文字趋势（不引入图表依赖）。
  const series = React.useMemo(() => {
    const byMetric = new Map<string, BusinessMetricSnapshotRow[]>();
    for (const row of filteredSnapshots) {
      const key = row.metricKey ?? "metric";
      const list = byMetric.get(key) ?? [];
      list.push(row);
      byMetric.set(key, list);
    }
    return Array.from(byMetric.entries()).slice(0, 4).map(([metricKey, list]) => {
      const ordered = [...list].sort((a, b) => String(a.businessDate ?? "").localeCompare(String(b.businessDate ?? "")));
      return {
        metricKey,
        actual: ordered.map((row) => numberValue(row.actualValue)),
        baseline: ordered.map((row) => numberValue(row.baselineValue)),
        latest: ordered[ordered.length - 1],
      };
    });
  }, [filteredSnapshots]);

  // T4.2/T4.3 三图派生：取最新经营日、所选综合体（没选则全平台）的指标值（不受业务域筛选影响，恒为管理层视图）。
  const projectId = scope?.projectId;
  function latestSnapshot(metricKey: string): BusinessMetricSnapshotRow | null {
    const rows = snapshots.filter((row) => row.metricKey === metricKey && (projectId
      ? row.segmentType === "project" && row.segmentId === projectId
      : !row.segmentType || row.segmentType === "platform"));
    if (rows.length === 0) return null;
    return [...rows].sort((a, b) => String(b.businessDate ?? "").localeCompare(String(a.businessDate ?? "")))[0] ?? null;
  }
  function latestMetric(metricKey: string): number | null {
    const latest = latestSnapshot(metricKey);
    return latest?.actualValue == null ? null : numberValue(latest.actualValue);
  }
  const perSqmCent = latestMetric("revenue.per_sqm"); // 坪效（分/㎡）
  // 第二批接线（指标登记簿）：品类占比的酒吧实收改走统一明细端点（同快照经营日区间，与明细页同源）；
  // 失败（含无权限）回退最新快照值并隐藏「完整明细」入口。
  const barSnapshotDate = latestSnapshot("revenue.bar")?.businessDate ?? "";
  const barKpi = useMetricKpiValue(api, "revenue.bar", { from: barSnapshotDate, to: barSnapshotDate, projectId, enabled: !!barSnapshotDate });
  const barRevenue = barKpi.status === "ready" && barKpi.value !== null ? barKpi.value : (latestMetric("revenue.bar") ?? 0);
  const ticketRevenue = latestMetric("revenue.ticket") ?? 0;
  const categoryTotal = barRevenue + ticketRevenue;
  const barShare = categoryTotal > 0 ? (barRevenue / categoryTotal) * 100 : 0;
  const ticketShare = categoryTotal > 0 ? (ticketRevenue / categoryTotal) * 100 : 0;
  const peakBucket = hourly.reduce<{ hour: number; count: number } | null>(
    (best, b) => (best == null || numberValue(b.count) > numberValue(best.count) ? b : best),
    null,
  );

  async function lockSnapshot() {
    if (!lockNote.trim()) {
      setFormError("复盘说明不能为空。");
      return;
    }
    setFormError("");
    setGlobalError(null);
    // V216：真落库——project_id 与操作人由后端按 token 派生，前端只带业务域/说明/指标数快照。
    const request = {
      idempotencyKey: `review-lock-${Date.now()}`,
      domain: domainFilter,
      operatorNote: lockNote,
      metricCount: filteredSnapshots.length,
    };
    setLocking(true);
    try {
      const saved = await api.post<BusinessReviewLockRow>("/api/v1/analytics/review-locks", request);
      setActionResult({
        action: "business_snapshot_locked",
        operatorNote: lockNote,
        domain: domainFilter,
        metricCount: filteredSnapshots.length,
        anomalyCount: null,
        result: saved,
      });
      // 成功才关弹窗（照 phase-8 范式）；失败留弹窗内显错（formError）。
      setLockOpen(false);
      await reload();
    } catch (error) {
      const message = error instanceof Error ? error.message : "锁定复盘失败";
      setFormError(message);
      setGlobalError(message);
    } finally {
      setLocking(false);
    }
  }

  async function loadTimeline(anomalyId: string) {
    setTimeline([]);
    setTimelineLoading(true);
    try {
      const rows = await api.get<AnomalyDispositionEventRow[]>(
        `/api/v1/analytics/metric-anomalies/${encodeURIComponent(anomalyId)}/timeline`,
      );
      // 只认带发生时间的处置留痕条目(防御非时间线形状),接口已按发生时间升序返回。
      setTimeline((Array.isArray(rows) ? rows : []).filter((entry) => entry && entry.occurredAt));
    } catch {
      setTimeline([]); // 时间线读取失败不阻断处置,静默降级为空。
    } finally {
      setTimelineLoading(false);
    }
  }

  function openDispose(row: MetricAnomalyRow) {
    setDisposeTarget(row);
    setDisposeAction(availableDispositionActions(row.status)[0] ?? "acknowledge");
    setDisposeNote("");
    setFormError("");
    void loadTimeline(row.id);
  }

  async function submitDispose() {
    if (!disposeTarget) return;
    if (disposeAction !== "acknowledge" && !disposeNote.trim()) {
      setFormError("处置说明不能为空。");
      return;
    }
    setFormError("");
    setGlobalError(null);
    setDisposing(true);
    try {
      const saved = await api.post<MetricAnomalyRow>(
        `/api/v1/analytics/metric-anomalies/${encodeURIComponent(disposeTarget.id)}/dispose`,
        {
          idempotencyKey: `anomaly-dispose-${disposeTarget.id}-${Date.now()}`,
          action: disposeAction,
          note: disposeNote.trim() || undefined,
        },
      );
      setActionResult({
        action: "metric_anomaly_disposed",
        anomalyId: disposeTarget.id,
        disposition: disposeAction,
        note: disposeNote.trim() || null,
        result: saved,
      });
      setDisposeTarget(null);
      await reload();
    } catch (error) {
      const message = error instanceof Error ? error.message : "处置异常失败";
      setFormError(message);
      setGlobalError(message);
    } finally {
      setDisposing(false);
    }
  }

  return (
    <section data-testid="business-analytics-page">
      <AdminPageHeader title={TEXT.title} description={TEXT.description} />
      <DashboardProjectSelect scope={scope} disabled={loading} onSelect={(id) => { project.current = id; void reload(); }} />
      <AdminDataState loading={loading} error={error} empty={false} onRetry={reload}>
        {snapshots.length === 0 ? <div className="admin-state admin-empty" data-testid="business-analytics-empty">{TEXT.empty}</div> : (
          <>
            {kpiFocus ? (
              <div className="admin-state" data-testid="business-analytics-kpi-focus-banner">
                正在查看：{kpiFocusTitle(kpiFocus)}
                <button type="button" data-testid="business-analytics-kpi-focus-clear" onClick={exitKpiFocus}>清除筛选，返回全部</button>
              </div>
            ) : (
            <div className="admin-kpi-grid" data-testid="business-analytics-summary">
              <div className="admin-kpi-card admin-kpi-card--clickable"><span>{TEXT.totalMetrics}</span><button type="button" className="admin-kpi-value" data-testid="business-analytics-kpi-snapshots" onClick={() => enterKpiFocus("snapshots")}>{filteredSnapshots.length}</button><small>{domainFilter === "all" ? TEXT.allDomains : formatMetricDomain(domainFilter)}</small></div>
              <div className="admin-kpi-card admin-kpi-card--clickable"><span>{TEXT.upward}</span><button type="button" className="admin-kpi-value" data-testid="business-analytics-kpi-upward" onClick={() => enterKpiFocus("upward")}>{upwardCount}</button><small>上升</small></div>
              <div className="admin-kpi-card admin-kpi-card--clickable"><span>{TEXT.anomalies}</span><button type="button" className="admin-kpi-value" data-testid="business-analytics-kpi-anomalies" onClick={() => enterKpiFocus("anomalies")}>{anomaliesNotice ? "—" : anomalies.filter((row) => row.status === "open").length}</button><small data-testid={anomaliesNotice ? "business-analytics-anomalies-degraded" : undefined}>{anomaliesNotice ?? "待处置"}</small></div>
              <div className="admin-kpi-card"><span>{TEXT.avgVariance}</span><strong data-testid="business-analytics-anomaly-count" style={{ display: "none" }}>{anomaliesNotice ? "—" : anomalies.filter((row) => row.status === "open").length}</strong><strong>{formatPercent(averageVariance)}</strong><small>{TEXT.varianceRate}</small></div>
            </div>
            )}

            {!kpiFocus && (<>
            <div className="admin-form-grid" data-testid="business-analytics-controls">
              <label>{TEXT.domain}<select data-testid="business-analytics-domain-filter" value={domainFilter} onChange={(event) => setDomainFilter(event.target.value)}><option value="all">{TEXT.allDomains}</option>{domains.map((domain) => <option key={domain} value={domain}>{formatMetricDomain(domain)}</option>)}</select></label>
            </div>
            <div className="admin-form-row">
              <button type="button" data-testid="business-analytics-lock-open" onClick={() => { setFormError(""); setLockOpen(true); }} disabled={locking}>＋ {TEXT.lockSnapshot}</button>
              <span className="admin-muted-action" data-testid="business-analytics-boundary">{TEXT.boundary}</span>
            </div>
            {formError ? <div data-testid="business-analytics-form-error" className="admin-inline-error">{formError}</div> : null}

            <div className="admin-chart-panel" data-testid="business-analytics-review-locks">
              <div className="admin-chart-block">
                <span>{TEXT.lockedTitle}（{reviewLocks.length}）</span>
                {reviewLocksNotice ? (
                  <small className="admin-muted-action" data-testid="business-analytics-review-locks-degraded">{reviewLocksNotice}</small>
                ) : reviewLocks.length === 0 ? (
                  <small className="admin-muted-action" data-testid="business-analytics-review-locks-empty">{TEXT.lockedEmpty}</small>
                ) : (
                  <ul className="admin-plain-list" data-testid="business-analytics-review-locks-list">
                    {reviewLocks.slice(0, 20).map((lock) => (
                      <li key={lock.id} data-testid={`business-analytics-review-lock-${lock.id}`}>
                        {cnDate(lock.lockedAt)} · {lock.domain === "all" ? TEXT.allDomains : formatMetricDomain(lock.domain ?? "")} · {lock.metricCount ?? 0} 项 · {lock.operatorNote}
                      </li>
                    ))}
                  </ul>
                )}
              </div>
            </div>

            {series.length > 0 ? (
              <div className="admin-chart-panel" data-testid="business-analytics-charts">
                {series.map((item) => (
                  <div className="admin-chart-block" key={item.metricKey} data-testid={`business-analytics-chart-${item.metricKey}`}>
                    <span>{formatMetricName(item.metricKey)}（实际值趋势 / 实际对比基准）</span>
                    <Sparkline values={item.actual} width={140} height={36} testid={`business-analytics-sparkline-${item.metricKey}`} ariaLabel={`${formatMetricName(item.metricKey)} 实际值趋势`} />
                    <MiniBars values={[numberValue(item.latest?.actualValue), numberValue(item.latest?.baselineValue)]} width={80} height={36} testid={`business-analytics-bars-${item.metricKey}`} ariaLabel={`${formatMetricName(item.metricKey)} 实际值与基准值`} />
                    <small className="admin-muted-action">趋势 {trendLabel(item.latest?.trendDirection)} · 实际 {formatNumber(item.latest?.actualValue)} · 基准 {formatNumber(item.latest?.baselineValue)}</small>
                  </div>
                ))}
              </div>
            ) : null}

            <div className="admin-chart-panel" data-testid="business-analytics-pingxiao">
              <div className="admin-chart-block" data-testid="business-analytics-per-sqm">
                <span>坪效（净收入 / 可经营面积）</span>
                <strong data-testid="business-analytics-per-sqm-value">
                  {perSqmCent == null ? "未配置面积" : `${formatNumber(perSqmCent / 100)} 元/㎡`}
                </strong>
                <small className="admin-muted-action">面积在「经营参数」页维护；未配置时此处显示未配置、不伪造。</small>
              </div>
              <div className="admin-chart-block" data-testid="business-analytics-category-share">
                <span>品类占比（酒吧对比票务实收）</span>
                <MiniBars values={[barRevenue, ticketRevenue]} width={90} height={36} testid="business-analytics-category-bars" ariaLabel="酒吧与票务收入占比" />
                <small className="admin-muted-action" data-testid="business-analytics-category-share-note">
                  {categoryTotal > 0 ? `酒吧 ${barShare.toFixed(1)}% · 票务 ${ticketShare.toFixed(1)}%` : "暂无收入数据"}
                  {barKpi.status === "ready" ? <> · <MetricDetailLink navigateTo={navigateTo} metric="revenue.bar" from={barSnapshotDate} to={barSnapshotDate} projectId={projectId} testid="business-analytics-metric-detail-bar" /></> : null}
                </small>
              </div>
              <div className="admin-chart-block" data-testid="business-analytics-hourly">
                <span>分时段客流（24 小时核销分布）</span>
                <MiniBars values={hourly.map((bucket) => numberValue(bucket.count))} width={240} height={36} testid="business-analytics-hourly-bars" ariaLabel="分时段客流分布" />
                <small className="admin-muted-action" data-testid={hourlyNotice ? "business-analytics-hourly-degraded" : undefined}>
                  {hourlyNotice ?? (peakBucket && numberValue(peakBucket.count) > 0
                    ? `高峰时段 ${String(peakBucket.hour).padStart(2, "0")}:00（${formatNumber(peakBucket.count)} 人次）`
                    : "暂无客流数据")}
                </small>
              </div>
            </div>

            </>)}

            {(!kpiFocus || kpiFocus === "snapshots" || kpiFocus === "upward") && (
            <div className="admin-table-scroll">
              <table className="admin-table" data-testid="business-analytics-table">
                <thead><tr><th>{TEXT.businessDate}</th><th>{TEXT.metricKey}</th><th>{TEXT.domain}</th><th>{TEXT.actualValue}</th><th>{TEXT.baselineValue}</th><th>{TEXT.varianceRate}</th><th>{TEXT.trend}</th><th>{TEXT.segment}</th><th>详情</th></tr></thead>
                <tbody>{(kpiFocus === "upward" ? filteredSnapshots.filter((r) => r.trendDirection === "up") : filteredSnapshots).map((row) => <tr key={row.snapshotId ?? `${row.metricKey}-${row.businessDate}`} className="admin-row-clickable" tabIndex={0} data-testid={`business-analytics-row-${row.snapshotId ?? row.metricKey}`} onClick={() => openSnapshotDetail(row)} onKeyDown={(event) => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); openSnapshotDetail(row); } }}><td>{row.businessDate ?? "-"}</td><td title={row.metricKey ?? undefined}>{formatMetricName(row.metricKey)}</td><td>{formatMetricDomain(row.domain)}</td><td>{formatNumber(row.actualValue)}</td><td>{formatNumber(row.baselineValue)}</td><td>{formatPercent(row.varianceRate)}</td><td>{trendLabel(row.trendDirection)}</td><td>{segmentLabel(row)}</td><td className="admin-row-detail-cell"><button type="button" className="admin-row-detail-btn" aria-label="查看指标快照详情" onClick={(event) => { event.stopPropagation(); openSnapshotDetail(row); }}>查看详情</button></td></tr>)}</tbody>
              </table>
            </div>
            )}

            {!kpiFocus && (<>
            <h3>{TEXT.definition}</h3>
            {definitionsNotice ? <div className="admin-state" data-testid="business-analytics-definitions-degraded">{definitionsNotice}</div> : null}
            <div className="admin-table-scroll">
              <table className="admin-table" data-testid="business-analytics-definitions-table">
                <thead><tr><th>指标</th><th>业务域</th><th>单位</th><th>口径说明</th><th>状态</th><th>详情</th></tr></thead>
                <tbody>{definitions.map((row) => (
                  <tr key={row.metricKey} className="admin-row-clickable" tabIndex={0} data-testid={`business-analytics-definition-row-${row.metricKey}`}
                    onClick={() => openDefinitionDetail(row)}
                    onKeyDown={(event) => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); openDefinitionDetail(row); } }}>
                    <td title={row.metricKey}>{formatMetricName(row.metricKey)}</td>
                    <td>{formatMetricDomain(row.domain)}</td>
                    <td>{row.unit ?? "—"}</td>
                    <td>{row.calculationNote ?? "—"}</td>
                    <td>{row.status === "active" ? "启用" : "停用(数据源未就绪)"}</td>
                  <td className="admin-row-detail-cell"><button type="button" className="admin-row-detail-btn" aria-label="查看指标定义详情" onClick={(event) => { event.stopPropagation(); openDefinitionDetail(row); }}>查看详情</button></td></tr>
                ))}</tbody>
              </table>
            </div>
            </>)}

            {(!kpiFocus || kpiFocus === "anomalies") && (<>
            <h3>{TEXT.anomalies}</h3>
            {anomaliesNotice ? <div className="admin-state" data-testid="business-analytics-anomalies-table-degraded">{anomaliesNotice}</div> : null}
            <label>{TEXT.anomalyStatusFilter}<select data-testid="business-analytics-anomaly-status-filter" value={anomalyStatusFilter} onChange={(event) => setAnomalyStatusFilter(event.target.value)}><option value="all">{TEXT.allDomains}</option><option value="open">待处置</option><option value="acknowledged">已阅</option><option value="resolved">已处置</option><option value="false_positive">误报</option><option value="escalated">已转告警</option></select></label>
            <div className="admin-table-scroll">
              <table className="admin-table" data-testid="business-analytics-anomalies-table">
                <thead><tr><th>指标</th><th>风险</th><th>观测值</th><th>基准值</th><th>说明</th><th>状态</th><th>发现时间</th><th>处置</th><th>详情</th></tr></thead>
                <tbody>{anomalies.filter((row) => anomalyStatusFilter === "all" || row.status === anomalyStatusFilter).map((row) => (
                  <tr key={row.id} className="admin-row-clickable" tabIndex={0} data-testid={`business-analytics-anomaly-row-${row.id}`}
                    onClick={() => openAnomalyDetail(row)}
                    onKeyDown={(event) => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); openAnomalyDetail(row); } }}>
                    <td title={row.metricKey}>{formatMetricName(row.metricKey)}</td>
                    <td>{riskLevelLabel(row.riskLevel)}</td>
                    <td>{formatNumber(row.observedValue)}</td>
                    <td>{formatNumber(row.expectedValue)}</td>
                    <td>{row.summary ?? "—"}</td>
                    <td>{anomalyStatusLabel(row.status)}</td>
                    <td>{row.detectedAt ? new Date(row.detectedAt).toLocaleString("zh-CN", { hour12: false }) : "—"}</td>
                    <td className="admin-row-detail-cell">{availableDispositionActions(row.status).length > 0
                      ? <button type="button" className="admin-row-detail-btn" data-testid={`business-analytics-anomaly-dispose-${row.id}`} aria-label="处置异常指标" onClick={(event) => { event.stopPropagation(); openDispose(row); }}>{TEXT.disposition}</button>
                      : "—"}</td>
                  <td className="admin-row-detail-cell"><button type="button" className="admin-row-detail-btn" aria-label="查看异常指标详情" onClick={(event) => { event.stopPropagation(); openAnomalyDetail(row); }}>查看详情</button></td></tr>
                ))}</tbody>
              </table>
            </div>
            </>)}
          </>
        )}
      </AdminDataState>
      <RowDetailDrawer open={detail !== null} title={detail?.title ?? ""} fields={detail?.fields ?? []} onClose={() => setDetail(null)} />
      <GuidedFlowModal
        open={lockOpen}
        title={TEXT.lockSnapshot}
        testId="business-analytics-lock-guided"
        submitTestId="business-analytics-lock-snapshot"
        submitLabel={locking ? TEXT.locking : TEXT.lockSnapshot}
        submitting={locking}
        error={formError || undefined}
        onClose={() => setLockOpen(false)}
        onSubmit={lockSnapshot}
        steps={[
          {
            title: TEXT.lockNote,
            description: `将当前业务域「${domainFilter === "all" ? TEXT.allDomains : formatMetricDomain(domainFilter)}」下 ${filteredSnapshots.length} 项指标快照锁定为一次复盘。请填写复盘说明作为审计留痕。`,
            validate: () => (lockNote.trim() ? null : "复盘说明不能为空。"),
            content: (
              <label>{TEXT.lockNote}<input data-testid="business-analytics-lock-note" value={lockNote} onChange={(event) => setLockNote(event.target.value)} /></label>
            ),
          },
        ]}
        summary={[
          { label: TEXT.domain, value: domainFilter === "all" ? TEXT.allDomains : formatMetricDomain(domainFilter) },
          { label: "指标数", value: `${filteredSnapshots.length} 项` },
          { label: TEXT.lockNote, value: lockNote.trim() || "未填写" },
        ]}
      />
      <GuidedFlowModal
        open={disposeTarget !== null}
        title={TEXT.disposeTitle}
        testId="business-analytics-dispose-guided"
        submitTestId="business-analytics-dispose-submit"
        submitLabel={disposing ? "处置中…" : TEXT.disposition}
        submitting={disposing}
        error={formError || undefined}
        onClose={() => setDisposeTarget(null)}
        onSubmit={submitDispose}
        steps={[
          {
            title: TEXT.disposeTitle,
            description: disposeTarget
              ? `对异常「${formatMetricName(disposeTarget.metricKey)}」进行处置。选择「转告警」会在风险告警工作台生成一条可跟进的告警。`
              : "",
            validate: () => (disposeAction !== "acknowledge" && !disposeNote.trim() ? "处置说明不能为空。" : null),
            content: (
              <>
                <label>{TEXT.disposition}
                  <select data-testid="business-analytics-dispose-action" value={disposeAction} onChange={(event) => setDisposeAction(event.target.value)}>
                    {availableDispositionActions(disposeTarget?.status).map((action) => (
                      <option key={action} value={action}>{ANOMALY_ACTION_LABELS[action]}</option>
                    ))}
                  </select>
                </label>
                <label>{TEXT.dispositionNote}
                  <textarea data-testid="business-analytics-dispose-note" value={disposeNote} onChange={(event) => setDisposeNote(event.target.value)} placeholder={disposeAction === "acknowledge" ? "可选" : "必填"} />
                </label>
                <div className="admin-chart-block" data-testid="business-analytics-dispose-timeline">
                  <strong>{TEXT.timelineTitle}</strong>
                  {timelineLoading
                    ? <small className="admin-muted-action">加载中…</small>
                    : timeline.length === 0
                      ? <small className="admin-muted-action" data-testid="business-analytics-dispose-timeline-empty">{TEXT.timelineEmpty}</small>
                      : (
                        <ul className="admin-plain-list">
                          {timeline.map((entry, index) => (
                            <li key={entry.id ?? index} data-testid="business-analytics-dispose-timeline-entry">{formatTimelineEntry(entry)}</li>
                          ))}
                        </ul>
                      )}
                </div>
              </>
            ),
          },
        ]}
        summary={[
          { label: TEXT.metricKey, value: disposeTarget ? formatMetricName(disposeTarget.metricKey) : "—" },
          { label: TEXT.disposition, value: ANOMALY_ACTION_LABELS[disposeAction] ?? disposeAction },
          { label: TEXT.dispositionNote, value: disposeNote.trim() || "未填写" },
        ]}
      />
    </section>
  );
}
