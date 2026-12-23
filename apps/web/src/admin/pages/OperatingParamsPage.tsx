// 文件版本：V0.05
import React from "react";
import { AdminDataState } from "../components/AdminDataState";
import { CnDatePicker } from "../components/CnDatePicker";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { useAdminResource } from "../hooks/useAdminResource";
import type { AdminPageProps } from "../types";
import { PermissionButton } from "../security/Can";
import { hasPermissions } from "../security/PermissionGate";
import { TraceLink } from "../components/TraceLink";
import { GuidedFlowModal } from "../components/GuidedFlowModal";
import { formatBusinessStatus } from "../i18n/statusLabels";

type OperatingParamsRow = {
  projectId: string;
  operatingAreaSqm: number | string | null;
  status: string;
};

type AnomalyConfig = { surgePct?: number | string; highPct?: number | string; minPct?: number | string | null; maxPct?: number | string | null; enabled?: boolean };
/** 0.55 → "55"：先取整再除，避开浮点尾数把相等的下限和可疑线判成越界。 */
const percent = (value: number | string | null | undefined) => (value == null ? "" : String(Math.round(Number(value) * 10000) / 100));

const MANAGE = ["analytics.operating_params.manage"];
// 营业日配置页的两个查看码，持有其中一个即可打开（同 AdminApp 路由门禁）。
const BUSINESS_DAY_VIEW = ["amusement.business_day.view", "bar.business_day.view"];
// 第 123 条 123-R1（BSM:1630「授权范围按项目在后台配置（业务参数，按项目可配，须同时配置上下限）。」）：只按本码显示授权范围区块。
const RANGE_MANAGE = ["platform.sensitive_operation_range.manage"];
const EMPTY_RANGE = { projectId: "", centerLatitude: "", centerLongitude: "", radiusMeters: "", minRadiusMeters: "", maxRadiusMeters: "" };
type SensitiveRange = { projectId: string; centerLatitude?: number | null; centerLongitude?: number | null; radiusMeters?: number | null;
  minRadiusMeters?: number | null; maxRadiusMeters?: number | null };

/**
 * 综合体经营参数配置页（ADM-ANA-003，T4.2 坪效）：平台管理员维护可经营面积——
 * 坪效 = 净收入 / 可经营面积 据此派生（DashboardAggregationJob revenue.per_sqm）。
 * 仅 analytics.operating_params.manage 可改（决定坪效口径分母，安全敏感）。
 */
export function OperatingParamsPage({ api, setActionResult, setGlobalError, effectivePermissions, navigateTo }: AdminPageProps) {
  const [rows, setRows] = React.useState<OperatingParamsRow[]>([]);
  const [anomalyConfig, setAnomalyConfig] = React.useState<AnomalyConfig | null>(null);
  const [anomalyEdit, setAnomalyEdit] = React.useState({ surge: "", high: "", min: "", max: "" });
  const [holidays, setHolidays] = React.useState<Array<{ holidayName: string; holidayYear: number; startDate?: string; endDate?: string; source?: string }>>([]);
  const [holidayName, setHolidayName] = React.useState("");
  const [holidayYear, setHolidayYear] = React.useState("");
  const [holidayStart, setHolidayStart] = React.useState("");
  const [holidayEnd, setHolidayEnd] = React.useState("");
  const [fetchUrl, setFetchUrl] = React.useState("");
  const [form, setForm] = React.useState({ projectId: "", areaSqm: "" });
  // 引导式流程 phase-6：运营参数录入收起为主按钮 + 分步引导弹窗（异常/节假日等其余表单不动）。
  const [paramsOpen, setParamsOpen] = React.useState(false);
  const [paramsError, setParamsError] = React.useState("");
  const [paramsSubmitting, setParamsSubmitting] = React.useState(false);
  const heldBusinessDayCode = BUSINESS_DAY_VIEW.find((code) => hasPermissions(effectivePermissions, [code]));
  const canManageRange = hasPermissions(effectivePermissions, RANGE_MANAGE);
  const [range, setRange] = React.useState(EMPTY_RANGE);
  const [rangeCurrent, setRangeCurrent] = React.useState("");

  const { loading, error, reload } = useAdminResource(
    async () => {
      // 只持授权范围配置码打开本页（路由门禁任一码）时不读经营参数，免得报无权。
      if (!hasPermissions(effectivePermissions, ["analytics.dashboard.view"])) return;
      const [items, anomalyCfg, holidayRows] = await Promise.all([
        api.get<OperatingParamsRow[]>("/api/v1/analytics/operating-params"),
        api.get<AnomalyConfig>("/api/v1/analytics/anomaly-config"),
        api.get<Array<{ holidayName: string; holidayYear: number; startDate?: string; endDate?: string; source?: string }>>("/api/v1/analytics/holiday-calendar"),
      ]);
      setRows(items ?? []);
      setAnomalyConfig(anomalyCfg ?? null);
      setHolidays(holidayRows ?? []);
      setAnomalyEdit({ surge: percent(anomalyCfg?.surgePct), high: percent(anomalyCfg?.highPct), min: percent(anomalyCfg?.minPct), max: percent(anomalyCfg?.maxPct) });
    },
    { onError: setGlobalError, fallbackMessage: "综合体经营参数读取失败" },
  );

  // 面积校验（步内 + 提交双保险）：综合体 id 非空 + 可经营面积为大于 0 的数。
  function areaInvalid() {
    const area = Number(form.areaSqm);
    return !form.projectId.trim() || !Number.isFinite(area) || area <= 0;
  }

  async function saveArea() {
    const area = Number(form.areaSqm);
    if (areaInvalid()) {
      setParamsError("请填写综合体编号与大于 0 的可经营面积（㎡）");
      return;
    }
    setParamsSubmitting(true);
    try {
      await api.post("/api/v1/analytics/operating-params", {
        projectId: form.projectId.trim(),
        operatingAreaSqm: area,
        status: "active",
      });
      setActionResult({ action: "operating_params_saved", projectId: form.projectId.trim(), operatingAreaSqm: area });
      setForm({ projectId: "", areaSqm: "" });
      setParamsError("");
      setParamsOpen(false);
      reload();
    } catch (actionError) {
      const message = actionError instanceof Error ? actionError.message : "运营参数录入失败";
      setParamsError(message);
      setGlobalError(message);
    } finally {
      setParamsSubmitting(false);
    }
  }

  async function saveAnomalyConfig() {
    // 1091-R9（BSM:521、BSM:1834）：没填的按 0 算，过不了「0 < 下限」和「高风险线 ≤ 上限」。
    const surge = Number(anomalyEdit.surge) / 100;
    const high = Number(anomalyEdit.high) / 100;
    const min = Number(anomalyEdit.min) / 100;
    const max = Number(anomalyEdit.max) / 100;
    if (!(min > 0 && min <= surge && surge <= high && high <= max)) {
      setGlobalError("四个数须同时填写（按百分比，如 50 与 80），满足 0 < 下限 ≤ 可疑线 ≤ 高风险线 ≤ 上限");
      return;
    }
    await api.post("/api/v1/analytics/anomaly-config", { surgePct: surge, highPct: high, minPct: min, maxPct: max, enabled: true });
    setActionResult({ action: "anomaly_config_saved", surgePct: surge, highPct: high });
    reload();
  }

  async function saveHoliday() {
    if (!holidayName.trim() || !holidayYear || !holidayStart || !holidayEnd) {
      setGlobalError("节假日名/年份/起止日期都要填(按国务院公布)");
      return;
    }
    await api.post("/api/v1/analytics/holiday-calendar", {
      holidayName: holidayName.trim(), holidayYear: Number(holidayYear),
      startDate: holidayStart, endDate: holidayEnd,
    });
    setActionResult({ action: "holiday_saved", holidayName: holidayName.trim(), holidayYear: Number(holidayYear) });
    setHolidayName(""); setHolidayYear(""); setHolidayStart(""); setHolidayEnd("");
    reload();
  }

  function rangePath() {
    return `/api/v1/platform/projects/${encodeURIComponent(range.projectId.trim())}/sensitive-operation-range`;
  }

  function showRange(saved: SensitiveRange) {
    const text = (value: number | null | undefined) => (value == null ? "" : String(value));
    setRange({ projectId: saved.projectId, centerLatitude: text(saved.centerLatitude), centerLongitude: text(saved.centerLongitude),
      radiusMeters: text(saved.radiusMeters), minRadiusMeters: text(saved.minRadiusMeters), maxRadiusMeters: text(saved.maxRadiusMeters) });
    setRangeCurrent(saved.radiusMeters == null ? "未配置（配好之前不按位置拦截）"
      : `已配置：圆心 ${saved.centerLatitude}, ${saved.centerLongitude}，半径 ${saved.radiusMeters} 米（下限 ${saved.minRadiusMeters}，上限 ${saved.maxRadiusMeters}）`);
  }

  async function queryRange() {
    if (!range.projectId.trim()) {
      setGlobalError("请填写项目编号");
      return;
    }
    try {
      showRange(await api.get<SensitiveRange>(rangePath()));
    } catch (actionError) {
      setGlobalError(actionError instanceof Error ? actionError.message : "授权范围读取失败");
    }
  }

  async function saveRange() {
    if (!range.projectId.trim()) {
      setGlobalError("请填写项目编号");
      return;
    }
    const num = (value: string) => (value.trim() === "" ? null : Number(value));
    try {
      const saved = await api.put<SensitiveRange>(rangePath(), {
        centerLatitude: num(range.centerLatitude), centerLongitude: num(range.centerLongitude), radiusMeters: num(range.radiusMeters),
        minRadiusMeters: num(range.minRadiusMeters), maxRadiusMeters: num(range.maxRadiusMeters),
      });
      setActionResult({ action: "sensitive_operation_range_saved", projectId: saved.projectId, radiusMeters: saved.radiusMeters });
      showRange(saved);
    } catch (actionError) {
      setGlobalError(actionError instanceof Error ? actionError.message : "授权范围保存失败");
    }
  }

  const anomalyField = (key: keyof typeof anomalyEdit, label: string) => (
    <label>{label}<input data-testid={`anomaly-${key}-input`} value={anomalyEdit[key]} onChange={(event) => setAnomalyEdit({ ...anomalyEdit, [key]: event.target.value })} /></label>
  );
  const rangeField = (key: keyof typeof EMPTY_RANGE, label: string, testId: string) => (
    <label>{label}<input data-testid={testId} value={range[key]} onChange={(event) => setRange({ ...range, [key]: event.target.value })} /></label>
  );

  async function fetchHolidays() {
    if (!fetchUrl.trim()) {
      setGlobalError("请填节假日数据源网址(holiday-cn JSON 格式)");
      return;
    }
    const result = await api.post<{ imported?: number }>("/api/v1/analytics/holiday-calendar/fetch", { url: fetchUrl.trim() });
    setActionResult({ action: "holiday_fetched", imported: result?.imported });
    reload();
  }

  return (
    <section data-testid="operating-params-page">
      <AdminPageHeader
        title="经营参数"
        description="维护综合体可经营面积（㎡）。坪效 = 净收入 / 可经营面积 据此派生；面积未配置时坪效卡显示「未配置」。仅平台管理员可改（决定坪效口径分母）。"
      />
      <p>营业日按综合体与每家酒吧分别配置，经最高权限审批后未来生效。<PermissionButton permissionsState={effectivePermissions} permissions={heldBusinessDayCode ? [heldBusinessDayCode] : BUSINESS_DAY_VIEW} onClick={() => navigateTo?.("ADM-AMU-008")}>打开营业日配置</PermissionButton></p>
      <AdminDataState loading={loading} error={error} empty={false} onRetry={reload}>
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="operating-params-table">
            <thead>
              <tr>
                <th>综合体</th>
                <th>可经营面积（㎡）</th>
                <th>状态</th>
              </tr>
            </thead>
            <tbody>
              {rows.map((row) => (
                <tr key={row.projectId} data-testid={`operating-params-${row.projectId}`}>
                  <td><TraceLink navigateTo={navigateTo} pageId="ADM-GOV-001" objectId={row.projectId}>{row.projectId}</TraceLink></td>
                  <td>{row.operatingAreaSqm == null ? "未配置" : Number(row.operatingAreaSqm).toFixed(2)}</td>
                  <td>{formatBusinessStatus(row.status)}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
        <div className="admin-form-row" data-testid="operating-params-form">
          <PermissionButton
            permissionsState={effectivePermissions}
            permissions={MANAGE}
            data-testid="operating-params-create-open"
            onClick={() => { setParamsError(""); setParamsOpen(true); }}
          >
            ＋ 录入运营参数
          </PermissionButton>
          <span className="admin-muted-action">配置综合体可经营面积（㎡），坪效 = 净收入 / 可经营面积 据此派生。</span>
        </div>
        <GuidedFlowModal
          open={paramsOpen}
          title="录入运营参数"
          testId="operating-params-guided"
          submitTestId="operating-params-save"
          submitLabel="保存面积"
          submitting={paramsSubmitting}
          error={paramsError || undefined}
          onClose={() => setParamsOpen(false)}
          onSubmit={() => void saveArea()}
          steps={[
            {
              title: "运营面积",
              description: "填写综合体编号与大于 0 的可经营面积（㎡）。",
              validate: () => (areaInvalid() ? "请填写综合体编号与大于 0 的可经营面积（㎡）" : null),
              content: (
                <>
                  <label>综合体编号<input aria-label="综合体编号" placeholder="综合体编号" value={form.projectId} onChange={(event) => setForm({ ...form, projectId: event.target.value })} /></label>
                  <label>可经营面积（㎡）<input aria-label="可经营面积（㎡）" type="number" min="0" placeholder="可经营面积（㎡）" value={form.areaSqm} onChange={(event) => setForm({ ...form, areaSqm: event.target.value })} /></label>
                </>
              ),
            },
          ]}
          summary={[
            { label: "综合体编号", value: form.projectId.trim() || "未填写" },
            { label: "可经营面积（㎡）", value: form.areaSqm.trim() || "未填写" },
          ]}
        />
        <h3>指标异常检测阈值(环比突变,后台可调)</h3>
        <div className="admin-form-grid" data-testid="anomaly-config-editor">
          {anomalyField("surge", "可疑线(%)")}
          {anomalyField("high", "高风险线(%)")}
          {anomalyField("min", "下限(%)")}
          {anomalyField("max", "上限(%)")}
          <button type="button" data-testid="anomaly-config-save" onClick={saveAnomalyConfig}>保存阈值</button>
          <span className="admin-muted-action">当前:可疑 {anomalyConfig?.surgePct === undefined ? "—" : `${percent(anomalyConfig.surgePct)}%`} / 高风险 {anomalyConfig?.highPct === undefined ? "—" : `${percent(anomalyConfig.highPct)}%`} / {anomalyConfig?.minPct == null ? "上下限未配置" : `下限 ${percent(anomalyConfig.minPct)}% / 上限 ${percent(anomalyConfig.maxPct)}%`};关键指标当日较前一经营日突变超线自动记异常,小基数日不报防误报。</span>
        </div>
        <h3>节假日日历(节假日对比与异常免报共用;农历+调休每年按国务院公布,网址抓取或手动录入)</h3>
        <div className="admin-table-scroll" data-testid="holiday-calendar-section">
          <table className="admin-table" data-testid="holiday-calendar-table">
            <thead><tr><th>年份</th><th>节假日</th><th>起</th><th>止</th><th>来源</th></tr></thead>
            <tbody>
              {holidays.map((h) => (
                <tr key={`${h.holidayName}-${h.holidayYear}`}>
                  <td>{h.holidayYear}</td>
                  <td>{h.holidayName}</td>
                  <td>{h.startDate ?? "—"}</td>
                  <td>{h.endDate ?? "—"}</td>
                  <td>{h.source === "seed" ? "预填" : h.source === "fetched" ? "抓取" : "手动"}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
        <div className="admin-form-grid" data-testid="holiday-manual-editor">
          <label>名称<input data-testid="holiday-name-input" value={holidayName} onChange={(e) => setHolidayName(e.target.value)} placeholder="春节" /></label>
          <label>年份<input data-testid="holiday-year-input" value={holidayYear} onChange={(e) => setHolidayYear(e.target.value)} placeholder="2026" /></label>
          <label>起<CnDatePicker data-testid="holiday-start-input" value={holidayStart} onChange={setHolidayStart} /></label>
          <label>止<CnDatePicker data-testid="holiday-end-input" value={holidayEnd} onChange={setHolidayEnd} /></label>
          <button type="button" data-testid="holiday-save" onClick={saveHoliday}>手动录入</button>
        </div>
        <div className="admin-form-grid" data-testid="holiday-fetch-editor">
          <label>数据源网址<input data-testid="holiday-fetch-url" value={fetchUrl} onChange={(e) => setFetchUrl(e.target.value)} placeholder="https://.../2026.json (holiday-cn 格式)" /></label>
          <button type="button" data-testid="holiday-fetch" onClick={fetchHolidays}>从网址抓取</button>
          <span className="admin-muted-action">抓取失败不影响既有日历;内网不通外网时用手动录入。</span>
        </div>
      </AdminDataState>
      {canManageRange ? (
        <>
          <h3>敏感操作授权范围（按项目）</h3>
          <div className="admin-form-grid" data-testid="sensitive-range-editor">
            {rangeField("projectId", "项目编号", "sensitive-range-project")}
            <button type="button" data-testid="sensitive-range-query" onClick={() => void queryRange()}>查询</button>
            {rangeField("centerLatitude", "中心纬度", "sensitive-range-latitude")}
            {rangeField("centerLongitude", "中心经度", "sensitive-range-longitude")}
            {rangeField("radiusMeters", "授权半径（米）", "sensitive-range-radius")}
            {rangeField("minRadiusMeters", "半径下限（米）", "sensitive-range-min")}
            {rangeField("maxRadiusMeters", "半径上限（米）", "sensitive-range-max")}
            <button type="button" data-testid="sensitive-range-save" onClick={() => void saveRange()}>保存授权范围</button>
            <span className="admin-muted-action">坐标填定位设备读出的原始经纬度（国际通用坐标系），不要填地图软件换算后的坐标；授权半径与半径上下限须同时填写。</span>
            <span className="admin-muted-action" data-testid="sensitive-range-current">{rangeCurrent || "填写项目编号后查询当前配置"}</span>
          </div>
        </>
      ) : null}
    </section>
  );
}
