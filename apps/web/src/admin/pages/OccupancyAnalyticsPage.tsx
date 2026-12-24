// 文件版本：V0.08

import React from "react";
import { AdminDataState } from "../components/AdminDataState";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { DashboardProjectSelect, withProject } from "../components/DashboardProjectSelect";
import { usePagedRows, TablePager } from "../components/TablePager";
import { loadSecondary, useAdminResource } from "../hooks/useAdminResource";
import { TraceLink } from "../components/TraceLink";
import { METRIC_DETAIL_PAGE_ID, MetricDetailLink, metricDetailFocus, useMetricKpiValue } from "../components/MetricDetailEntry";
import { RowDetailDrawer, cnDate, type RowDetailField } from "../components/RowDetailDrawer";
import type { AdminPageProps, DashboardScope } from "../types";
import { formatBusinessStatus } from "../i18n/statusLabels";

type MetricValue = { value?: number | string | null; unit?: string | null; note?: string | null };
type LeasingDashboard = DashboardScope & { businessDate?: string; metrics?: Record<string, MetricValue> };
type VacantRow = { spaceId: string; spaceName?: string; spaceType?: string; floorNo?: string; areaSqm?: number | string; rentalStatus?: string };
type ExpiringRow = { contractId: string; merchantId?: string; merchantName?: string; expiryDate?: string; daysLeft?: number; boundArea?: number | string };
// 第十八批 DB 段 J438-06：车位出租明细（contractId＝算已租时所绑合同，空置为空）与在职员工登记车辆。
type ParkingSpaceRow = { spaceId: string; spaceName?: string; floorNo?: string; contractId?: string | null };
type StaffVehicleRow = { vehicleId: string; plateNo?: string; userId: string; staffName?: string | null };
type ParkingRental = { spaces?: ParkingSpaceRow[]; staffVehicles?: StaffVehicleRow[] };
// 18F 第 80 条：店级、业态级按项目分行，projectId 为该行项目（平台行为空）；projectName 为其名称，取不到写编号（EO 段 593-R1）。
type RentToSalesRow = { key: string; label: string; rentCent?: number; salesCent?: number; ratioBps?: number | null; note?: string | null; projectId?: string | null; projectName?: string | null };
type RentToSales = { period?: string; byMerchant?: RentToSalesRow[]; byMerchantType?: RentToSalesRow[]; platform?: RentToSalesRow | null; unattributedSalesCent?: number; note?: string | null };

const TEXT = {
  title: "出租与到期",
  description: "铺位出租率按已租面积除以全部商铺和摊位面积，包含不可租；车位单列，已签约未交付的单列「已签待交」，不算已租，也不算空置。",
  loadFailed: "出租分析读取失败",
  focusClear: "清除筛选，返回全部",
};

const RENTAL_LABELS: Record<string, string> = { vacant: "空置", negotiating: "洽谈中", moved_out: "已退租" };
const TYPE_LABELS: Record<string, string> = { shop: "商铺", booth: "摊位" };

function num(metric?: MetricValue): number | null {
  if (!metric || metric.value === null || metric.value === undefined) return null;
  return Number(metric.value);
}

function sqm(value: number | null | undefined) {
  if (value === null || value === undefined || !Number.isFinite(value)) return "—";
  return `${new Intl.NumberFormat("zh-CN", { maximumFractionDigits: 2 }).format(value)} ㎡`;
}

function pct(value: number | null) {
  return value === null ? "—" : `${(value * 100).toFixed(2)}%`;
}

function money(cent?: number | null) {
  if (cent === null || cent === undefined || !Number.isFinite(cent)) return "—";
  return `${new Intl.NumberFormat("zh-CN", { minimumFractionDigits: 2, maximumFractionDigits: 2 }).format(cent / 100)} 元`;
}

// 租售比:基点→百分比;无第三方营业额归属(ratioBps=null)诚实标,不伪造为 0(口径③)。
function ratioLabel(bps?: number | null) {
  return bps === null || bps === undefined ? "—（无营业额归属）" : `${(bps / 100).toFixed(2)}%`;
}

// KPI 聚焦（照样板）：本页多为比率/面积指标（无承载表，不可点）；仅「空置面积」承载空置铺位明细表、
// 「90 天内到期」承载到期预警表、「车位出租率」承载车位出租明细三卡可点。?kpi=<vacant|expiring|parking>，另认 ?focus=parking（月度对比跳来）。
type KpiTable = "vacant" | "expiring" | "parking";
const FOCUS_LABELS: Record<KpiTable, string> = { vacant: "空置铺位明细", expiring: "到期预警", parking: "车位出租明细" };

function readKpiFocusFromUrl(): KpiTable | null {
  if (typeof window === "undefined") return null;
  const params = new URLSearchParams(window.location.search);
  const table = params.get("kpi") ?? (params.get("focus") === "parking" ? "parking" : null);
  return table === "vacant" || table === "expiring" || table === "parking" ? table : null;
}

// 第十八批 EO 段 584-R2（BSM:1840「总控上每一张汇总卡片都能点开看明细」；PGM:276）：停车五张卡点开是该指标同一营业日、同一综合体的明细，
// 数字也取自那份明细，取不到时退回看板快照值。
const PARKING_CARDS: Array<{ id: string; metric: string; label: string; hint: string; format: (value: number | null) => string }> = [
  { id: "utilization", metric: "parking.utilization_rate", label: "车位使用率", hint: "停车系统回传在场车辆÷车位", format: pct },
  { id: "turnover", metric: "parking.daily_turnover", label: "日周转次数", hint: "当日入场车次÷车位", format: (value) => (value === null ? "—" : `${value.toFixed(2)} 次`) },
  { id: "revenue", metric: "parking.revenue", label: "停车收入", hint: "临停停车费实收＋当期车位月租账单", format: money },
  { id: "credit-share", metric: "parking.credit_share", label: "抵免占比", hint: "用了停车抵免券的临停离场车次÷临停离场车次", format: pct },
  { id: "avg-stay", metric: "parking.avg_stay_minutes", label: "平均停留时长", hint: "当日离场车辆", format: (value) => (value === null ? "—" : `${value.toFixed(1)} 分钟`) },
];

function ParkingCard({ api, navigateTo, card, snapshot, day, projectId }: Pick<AdminPageProps, "api" | "navigateTo"> & {
  card: (typeof PARKING_CARDS)[number];
  snapshot: number | null;
  day?: string;
  projectId?: string | null;
}) {
  const kpi = useMetricKpiValue(api, card.metric, { from: day, to: day, projectId, enabled: !!day });
  return (
    <div className="admin-kpi-card admin-kpi-card--clickable"><span>{card.label}</span><button type="button" className="admin-kpi-value" data-testid={`occupancy-parking-${card.id}`} onClick={() => navigateTo?.(METRIC_DETAIL_PAGE_ID, metricDetailFocus(card.metric, day, day, projectId))}>{card.format(kpi.status === "ready" && kpi.value !== null ? kpi.value : snapshot)}</button><small>{card.hint}{kpi.status === "ready" ? <> · <MetricDetailLink navigateTo={navigateTo} metric={card.metric} from={day} to={day} projectId={projectId} testid={`occupancy-metric-detail-${card.id}`} /></> : null}</small></div>
  );
}

export function OccupancyAnalyticsPage({ api, setGlobalError, navigateTo }: AdminPageProps) {
  const [dashboard, setDashboard] = React.useState<LeasingDashboard | null>(null);
  const [vacant, setVacant] = React.useState<VacantRow[]>([]);
  const [vacantNotice, setVacantNotice] = React.useState<string | null>(null);
  const [expiring, setExpiring] = React.useState<ExpiringRow[]>([]);
  const [expiringNotice, setExpiringNotice] = React.useState<string | null>(null);
  const [rentToSales, setRentToSales] = React.useState<RentToSales | null>(null);
  const [rentToSalesNotice, setRentToSalesNotice] = React.useState<string | null>(null);
  const [parkingSpaces, setParkingSpaces] = React.useState<ParkingSpaceRow[]>([]);
  const [staffVehicles, setStaffVehicles] = React.useState<StaffVehicleRow[]>([]);
  const [parkingNotice, setParkingNotice] = React.useState<string | null>(null);
  const [kpiFocus, setKpiFocus] = React.useState<KpiTable | null>(readKpiFocusFromUrl);
  // 行明细抽屉：整行可点 → 该空置铺位/到期合同完整字段（类型/状态中文·面积·日期中文）。
  const [detail, setDetail] = React.useState<{ title: string; fields: RowDetailField[] } | null>(null);

  React.useEffect(() => {
    const onPopState = () => setKpiFocus(readKpiFocusFromUrl());
    window.addEventListener("popstate", onPopState);
    return () => window.removeEventListener("popstate", onPopState);
  }, []);

  function enterKpiFocus(table: KpiTable) {
    const params = new URLSearchParams(window.location.search);
    params.set("kpi", table);
    window.history.pushState(window.history.state, "", `${window.location.pathname}?${params.toString()}`);
    setKpiFocus(table);
    (document.querySelector(".admin-content") ?? window).scrollTo({ top: 0 });
  }

  function exitKpiFocus() {
    const params = new URLSearchParams(window.location.search);
    params.delete("kpi");
    params.delete("focus");
    const search = params.toString();
    window.history.pushState(window.history.state, "", `${window.location.pathname}${search ? `?${search}` : ""}`);
    setKpiFocus(null);
    (document.querySelector(".admin-content") ?? window).scrollTo({ top: 0 });
  }

  // 第十八批 EO 段 486-R3：页面上选的综合体，空＝没选；实际看的是哪一个以看板响应的 projectId 为准，同页明细与卡片取数都跟它。
  const project = React.useRef("");

  const { loading, error, reload } = useAdminResource(
    async () => {
      // 副资源容错（外包页范式）：空置铺位/到期预警两张下钻表可能因权限/500 单独失败——
      // 各自降级为区块提示，不拖垮出租率等仪表盘 KPI 主内容。
      const dash = await api.get<LeasingDashboard>(withProject("/api/v1/analytics/dashboards/leasing", project.current));
      const scoped = (url: string) => withProject(url, dash?.projectId);
      const [vacantRows, expiringRows, r2sRes, parkingRes] = await Promise.all([
        loadSecondary(() => api.get<VacantRow[]>(scoped("/api/v1/analytics/occupancy/vacant-spaces?limit=200")), [] as VacantRow[]),
        loadSecondary(() => api.get<ExpiringRow[]>(scoped("/api/v1/analytics/occupancy/expiring-contracts?window_days=90&limit=200")), [] as ExpiringRow[]),
        loadSecondary<RentToSales | null>(() => api.get<RentToSales>(scoped("/api/v1/analytics/rent-to-sales")), null),
        loadSecondary<ParkingRental>(() => api.get<ParkingRental>(scoped("/api/v1/analytics/occupancy/parking-rental")), { spaces: [], staffVehicles: [] }),
      ]);
      setDashboard(dash);
      setVacant(vacantRows.data);
      setVacantNotice(vacantRows.notice);
      setExpiring(expiringRows.data);
      setExpiringNotice(expiringRows.notice);
      setRentToSales(r2sRes.data);
      setRentToSalesNotice(r2sRes.notice);
      setParkingSpaces(parkingRes.data.spaces ?? []);
      setStaffVehicles(parkingRes.data.staffVehicles ?? []);
      setParkingNotice(parkingRes.notice);
    },
    { onError: setGlobalError, fallbackMessage: TEXT.loadFailed, onStart: () => setGlobalError(null) },
  );

  const metrics = dashboard?.metrics ?? {};
  const rate = num(metrics["occupancy.rate"]);
  const totalArea = num(metrics["occupancy.total_area"]);
  const leased = num(metrics["occupancy.leased_area"]);
  const signedPending = num(metrics["occupancy.signed_pending_area"]);
  const parkingRate = num(metrics["occupancy.parking_rate"]);
  const expiring90 = num(metrics["contract.expiring_90d"]);
  // 第十八批 DB 段 437-R2（ENUM:259「不混作空置或已交付」）：读后端单列的空置面积（不含已签待交），不在前端用可租减已租。
  const vacantArea = num(metrics["occupancy.vacant_area"]);

  const pagedVacant = usePagedRows(vacant, 10);
  const pagedExpiring = usePagedRows(expiring, 10);
  const pagedParking = usePagedRows(parkingSpaces, 10);
  const pagedStaffVehicles = usePagedRows(staffVehicles, 10);

  function openVacantDetail(row: VacantRow) {
    setDetail({
      title: `空置铺位明细 · ${row.spaceName ?? row.spaceId}`,
      fields: [
        { label: "铺位", value: row.spaceName ?? row.spaceId },
        { label: "类型", value: TYPE_LABELS[row.spaceType ?? ""] ?? row.spaceType ?? "—" },
        { label: "楼层", value: row.floorNo ?? "—" },
        { label: "面积", value: sqm(row.areaSqm === undefined ? null : Number(row.areaSqm)) },
        { label: "状态", value: RENTAL_LABELS[row.rentalStatus ?? ""] ?? row.rentalStatus ?? "—" },
        { label: "铺位编号", value: row.spaceId },
      ],
    });
  }

  function openExpiringDetail(row: ExpiringRow) {
    setDetail({
      title: `到期预警明细 · ${row.merchantName ?? row.merchantId ?? row.contractId}`,
      fields: [
        {
          label: "合同",
          value: <TraceLink navigateTo={navigateTo} pageId="ADM-CONT-001" objectId={row.contractId}>{row.contractId}</TraceLink>,
        },
        { label: "商户", value: row.merchantName ?? row.merchantId ?? "—" },
        { label: "到期日", value: cnDate(row.expiryDate) },
        { label: "剩余天数", value: row.daysLeft === undefined ? "—" : `${row.daysLeft} 天` },
        { label: "绑定面积", value: sqm(row.boundArea === undefined ? null : Number(row.boundArea)) },
      ],
    });
  }

  const vacantSection = (
    <>
      <h3>空置铺位明细(实时,与出租率同口径)</h3>
      {vacantNotice ? (
        <div className="admin-state" data-testid="occupancy-vacant-degraded">{vacantNotice}</div>
      ) : (
      <div className="admin-table-scroll">
        <table className="admin-table" data-testid="occupancy-vacant-table">
          <thead><tr><th>铺位</th><th>类型</th><th>楼层</th><th>面积</th><th>状态</th><th>详情</th></tr></thead>
          <tbody>
            {pagedVacant.pageRows.map((row) => (
              <tr key={row.spaceId} className="admin-row-clickable" tabIndex={0} data-testid={`occupancy-vacant-row-${row.spaceId}`}
                onClick={() => openVacantDetail(row)}
                onKeyDown={(event) => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); openVacantDetail(row); } }}>
                <td>{row.spaceName ?? row.spaceId}</td>
                <td>{TYPE_LABELS[row.spaceType ?? ""] ?? row.spaceType ?? "—"}</td>
                <td>{row.floorNo ?? "—"}</td>
                <td>{sqm(row.areaSqm === undefined ? null : Number(row.areaSqm))}</td>
                <td>{RENTAL_LABELS[row.rentalStatus ?? ""] ?? row.rentalStatus ?? "—"}</td>
              <td className="admin-row-detail-cell"><button type="button" className="admin-row-detail-btn" aria-label="查看空置铺位详情" onClick={(event) => { event.stopPropagation(); openVacantDetail(row); }}>查看详情</button></td></tr>
            ))}
          </tbody>
        </table>
        <TablePager testid="occupancy-vacant-pager" page={pagedVacant.page} pageCount={pagedVacant.pageCount} total={pagedVacant.total} onPrev={pagedVacant.prev} onNext={pagedVacant.next} />
      </div>
      )}
    </>
  );

  const expiringSection = (
    <>
      <h3>到期预警(90 天内,按到期日升序)</h3>
      {expiringNotice ? (
        <div className="admin-state" data-testid="occupancy-expiring-degraded">{expiringNotice}</div>
      ) : (
      <div className="admin-table-scroll">
        <table className="admin-table" data-testid="occupancy-expiring-table">
          <thead><tr><th>合同</th><th>商户</th><th>到期日</th><th>剩余天数</th><th>绑定面积</th><th>详情</th></tr></thead>
          <tbody>
            {pagedExpiring.pageRows.map((row) => (
              <tr key={row.contractId} className="admin-row-clickable" tabIndex={0} data-testid={`occupancy-expiring-row-${row.contractId}`}
                onClick={() => openExpiringDetail(row)}
                onKeyDown={(event) => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); openExpiringDetail(row); } }}>
                <td onClick={(event) => event.stopPropagation()}><TraceLink navigateTo={navigateTo} pageId="ADM-CONT-001" objectId={row.contractId}>{row.contractId}</TraceLink></td>
                <td>{row.merchantName ?? row.merchantId ?? "—"}</td>
                <td>{cnDate(row.expiryDate)}</td>
                <td>{row.daysLeft ?? "—"}</td>
                <td>{sqm(row.boundArea === undefined ? null : Number(row.boundArea))}</td>
              <td className="admin-row-detail-cell"><button type="button" className="admin-row-detail-btn" aria-label="查看到期预警详情" onClick={(event) => { event.stopPropagation(); openExpiringDetail(row); }}>查看详情</button></td></tr>
            ))}
          </tbody>
        </table>
        <TablePager testid="occupancy-expiring-pager" page={pagedExpiring.page} pageCount={pagedExpiring.pageCount} total={pagedExpiring.total} onPrev={pagedExpiring.prev} onNext={pagedExpiring.next} />
      </div>
      )}
    </>
  );

  // 第十八批 DB 段 J438-06（BSM:1839「卡片上的数字就是它下面明细的合计，点进去能核到每一笔」）：合计行写清分子与分母；
  // 员工写「姓名（账号）」并可点到员工账号页（规矩 40、PGM:276）。只在聚焦里出现。
  const parkingSection = (
    <>
      <h3>车位出租明细(实时,与车位出租率同口径)</h3>
      {parkingNotice ? (
        <div className="admin-state" data-testid="occupancy-parking-degraded">{parkingNotice}</div>
      ) : (
      <>
        <div className="admin-muted-action" data-testid="occupancy-parking-summary">车位出租率＝（已租车位 {parkingSpaces.filter((row) => row.contractId).length} 个＋在职员工登记车辆 {staffVehicles.length} 辆）÷ 未标不可租的车位 {parkingSpaces.length} 个</div>
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="occupancy-parking-table">
            <thead><tr><th>车位</th><th>楼层</th><th>状态</th><th>合同</th></tr></thead>
            <tbody>
              {pagedParking.pageRows.map((row) => (
                <tr key={row.spaceId} data-testid={`occupancy-parking-row-${row.spaceId}`}>
                  <td>{row.spaceName ?? row.spaceId}</td>
                  <td>{row.floorNo ?? "—"}</td>
                  <td>{row.contractId ? "已租" : RENTAL_LABELS.vacant}</td>
                  <td>{row.contractId ? <TraceLink navigateTo={navigateTo} pageId="ADM-CONT-001" objectId={row.contractId}>{row.contractId}</TraceLink> : "—"}</td>
                </tr>
              ))}
            </tbody>
          </table>
          <TablePager testid="occupancy-parking-pager" page={pagedParking.page} pageCount={pagedParking.pageCount} total={pagedParking.total} onPrev={pagedParking.prev} onNext={pagedParking.next} />
        </div>
        <h4>在职员工登记车辆</h4>
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="occupancy-staff-vehicle-table">
            <thead><tr><th>车牌</th><th>员工</th></tr></thead>
            <tbody>
              {pagedStaffVehicles.pageRows.map((row) => (
                <tr key={row.vehicleId} data-testid={`occupancy-staff-vehicle-row-${row.vehicleId}`}>
                  <td>{row.plateNo}</td>
                  <td><TraceLink navigateTo={navigateTo} pageId="ADM-ACC-001" objectId={row.userId}>{row.staffName && row.staffName !== row.userId ? `${row.staffName}（${row.userId}）` : row.userId}</TraceLink></td>
                </tr>
              ))}
            </tbody>
          </table>
          <TablePager testid="occupancy-staff-vehicle-pager" page={pagedStaffVehicles.page} pageCount={pagedStaffVehicles.pageCount} total={pagedStaffVehicles.total} onPrev={pagedStaffVehicles.prev} onNext={pagedStaffVehicles.next} />
        </div>
      </>
      )}
    </>
  );

  const rentToSalesSection = (
    <>
      <h3>租售比(店级 / 业态级 / 平台级)</h3>
      {rentToSalesNotice ? (
        <div className="admin-state" data-testid="occupancy-r2s-degraded">{rentToSalesNotice}</div>
      ) : !rentToSales ? (
        <div className="admin-state" data-testid="occupancy-r2s-empty">暂无租售比数据</div>
      ) : (
        <>
          <div className="admin-muted-action" data-testid="occupancy-r2s-note">
            口径:租售比 = 当期租金(月租应收 + 营业额抽成) ÷ 第三方回流营业额(含税毛额、扣退款)。
            {rentToSales.period ? `统计期 ${rentToSales.period}。` : ""}{rentToSales.note ?? ""}
          </div>
          <div className="admin-kpi-grid" data-testid="occupancy-r2s-platform">
            <div className="admin-kpi-card"><span>平台级租售比</span><span className="admin-kpi-value" data-testid="occupancy-r2s-platform-ratio">{ratioLabel(rentToSales.platform?.ratioBps)}</span><small>租金 {money(rentToSales.platform?.rentCent)} / 营业额 {money(rentToSales.platform?.salesCent)}(分母含未归属)</small></div>
            <div className="admin-kpi-card"><span>未归属营业额</span><span className="admin-kpi-value" data-testid="occupancy-r2s-unattributed">{money(rentToSales.unattributedSalesCent)}</span><small>无门店号 / 未维护渠道映射,仅计入平台级分母,不摊入任何店</small></div>
          </div>
          <h4>按业态(复用商户业态)</h4>
          <div className="admin-table-scroll">
            <table className="admin-table" data-testid="occupancy-r2s-type-table">
              <thead><tr><th>业态</th><th>项目</th><th>租金</th><th>第三方营业额</th><th>租售比</th></tr></thead>
              <tbody>
                {(rentToSales.byMerchantType ?? []).map((row) => (
                  <tr key={`${row.key}|${row.projectId ?? ""}`} data-testid={`occupancy-r2s-type-${row.key || "unknown"}${row.projectId ? `-${row.projectId}` : ""}`}>
                    <td>{formatBusinessStatus(row.key)}</td>
                    <td>{row.projectName ?? row.projectId ?? "—"}</td>
                    <td>{money(row.rentCent)}</td>
                    <td>{money(row.salesCent)}</td>
                    <td>{ratioLabel(row.ratioBps)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
          <h4>按门店(商户即店)</h4>
          <div className="admin-table-scroll">
            <table className="admin-table" data-testid="occupancy-r2s-merchant-table">
              <thead><tr><th>商户</th><th>项目</th><th>租金</th><th>第三方营业额</th><th>租售比</th></tr></thead>
              <tbody>
                {(rentToSales.byMerchant ?? []).map((row) => (
                  <tr key={`${row.key}|${row.projectId ?? ""}`} data-testid={`occupancy-r2s-merchant-${row.key}${row.projectId ? `-${row.projectId}` : ""}`}>
                    <td>{row.label}</td>
                    <td>{row.projectName ?? row.projectId ?? "—"}</td>
                    <td>{money(row.rentCent)}</td>
                    <td>{money(row.salesCent)}</td>
                    <td>{ratioLabel(row.ratioBps)}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        </>
      )}
    </>
  );

  return (
    <section data-testid="occupancy-analytics-page">
      <AdminPageHeader title={TEXT.title} description={TEXT.description} />
      <DashboardProjectSelect scope={dashboard} disabled={loading} onSelect={(id) => { project.current = id; void reload(); }} />
      <AdminDataState loading={loading} error={error} empty={false} onRetry={reload}>
        {kpiFocus ? (
          <>
            <div className="admin-state" data-testid="occupancy-kpi-focus-banner">
              正在查看：{FOCUS_LABELS[kpiFocus]}（{{ vacant: vacant.length, expiring: expiring.length, parking: parkingSpaces.length }[kpiFocus]}）
              <button type="button" data-testid="occupancy-kpi-focus-clear" onClick={exitKpiFocus}>{TEXT.focusClear}</button>
            </div>
            {{ vacant: vacantSection, expiring: expiringSection, parking: parkingSection }[kpiFocus]}
          </>
        ) : (
          <>
            <div className="admin-muted-action" data-testid="occupancy-freshness">数据截至经营日:{dashboard?.businessDate ?? "—"}(期末时点口径,明细为实时同口径)</div>
            <div className="admin-kpi-grid" data-testid="occupancy-summary">
              <div className="admin-kpi-card admin-kpi-card--clickable"><span>出租率</span><button type="button" className="admin-kpi-value" data-testid="occupancy-rate" onClick={() => navigateTo?.("ADM-LEASE-002")}>{pct(rate)}</button><small>已租 {sqm(leased)} / 铺位总面积 {sqm(totalArea)}，查看租赁状态看板</small></div>
              <div className="admin-kpi-card admin-kpi-card--clickable"><span>空置面积</span><button type="button" className="admin-kpi-value" data-testid="occupancy-kpi-vacant" onClick={() => enterKpiFocus("vacant")}>{sqm(vacantArea)}</button><small>可招商,查看空置铺位</small></div>
              <div className="admin-kpi-card admin-kpi-card--clickable"><span>已签待交</span><button type="button" className="admin-kpi-value" data-testid="occupancy-signed-pending" onClick={() => navigateTo?.("ADM-LEASE-002")}>{sqm(signedPending)}</button><small>已签约未交付,不计已租，查看租赁状态看板</small></div>
              <div className="admin-kpi-card admin-kpi-card--clickable"><span>90 天内到期</span><button type="button" className="admin-kpi-value" data-testid="occupancy-kpi-expiring" onClick={() => enterKpiFocus("expiring")}>{expiring90 === null ? "—" : expiring90}</button><small>生效合同,查看到期预警</small></div>
              {/* 第十八批 DB 段 J438-05、J438-06（BSM:1839、PGM:272）：车位出租率点开在本页展开车位出租明细。 */}
              <div className="admin-kpi-card admin-kpi-card--clickable"><span>车位出租率</span><button type="button" className="admin-kpi-value" data-testid="occupancy-parking-rate" onClick={() => enterKpiFocus("parking")}>{pct(parkingRate)}</button><small>单列口径,不与铺位混算（月租车位与在职员工登记车辆计入），查看车位出租明细</small></div>
              {/* HP-P01（BSM「停车场」章「连接经营看板」）：停车场五项与车位出租率并列。 */}
              {PARKING_CARDS.map((card) => <ParkingCard key={card.id} api={api} navigateTo={navigateTo} card={card} snapshot={num(metrics[card.metric])} day={dashboard?.businessDate} projectId={dashboard?.projectId} />)}
            </div>
            {vacantSection}
            {expiringSection}
            {rentToSalesSection}
          </>
        )}
      </AdminDataState>
      <RowDetailDrawer open={detail !== null} title={detail?.title ?? ""} fields={detail?.fields ?? []} onClose={() => setDetail(null)} />
    </section>
  );
}
