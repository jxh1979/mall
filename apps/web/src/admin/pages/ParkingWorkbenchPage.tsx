// 文件版本：V0.08
import React from "react";
import { Tabs } from "antd";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { ApiError } from "../../shared/apiError";
import { PermissionButton } from "../security/Can";
import { hasPermissions } from "../security/PermissionGate";
import type { AdminPageProps, GovernanceProjectRow } from "../types";
import { SOURCE_LABELS, STATUS_LABELS } from "./VoucherLedgerPage";

// HP-P01 停车场工作台（BSM「停车场」L1425–L1452）：业务参数按项目、值与上下限同配（L1434～L1437；不设出厂值，第十八批裁决第 7 条）；
// 在场与出场记录、缴费回写与车位占用由第三方停车系统回传（L1433／L1444）；月租车牌与员工车辆在本平台登记并下发（L1428／L1437）；
// 人工放行由当班保安登记原因、车牌，免费放行和减免须经物业主管审批（L1438）；
// 停车抵免券台账一张券一行：来源、用在哪辆车、抵掉几小时、由谁承担、内部结算多少（第 886 条，L1437「抵免券有三种来源」）。

type Unit = "minutes" | "points" | "yuan" | "percent";
const PARAMS: Array<[string, string, Unit]> = [
  ["freeMinutes", "免费时长（分钟）", "minutes"],
  ["hourlyRateCent", "超出后每小时费率（元）", "yuan"],
  ["dailyCapCent", "每日封顶（元）", "yuan"],
  ["exitGraceMinutes", "离场宽限时限（分钟）", "minutes"],
  ["creditMinutes", "每张停车抵免券抵扣时长（分钟）", "minutes"],
  ["voucherPointsCost", "兑换所需积分", "points"],
  ["voucherPriceCent", "购买售价（元）", "yuan"],
  ["staffDiscountBp", "员工车辆优惠（%，100＝免费）", "percent"],
];
const SUFFIXES: Array<[string, string]> = [["", ""], ["Min", "下限"], ["Max", "上限"]];
const FACTOR: Record<Unit, number> = { minutes: 1, points: 1, yuan: 100, percent: 100 };
const RELEASE_REASONS: Array<[string, string]> = [["recognition_failed", "识别失败"], ["gate_fault", "道闸故障"], ["fee_dispute", "缴费争议"]];
const WAIVE: Array<[string, string]> = [["none", "不减免"], ["free", "免费放行"], ["reduction", "减免"]];
const LABELS: Record<string, string> = {
  in_lot: "在场", exited: "已出场", temporary: "临停", monthly: "月租", staff: "员工", active: "有效", revoked: "已撤销",
  released: "已放行", pending_approval: "待物业主管审批", approved: "已批准", rejected: "已驳回", none: "不减免", free: "免费放行",
  reduction: "减免",
  ...Object.fromEntries(RELEASE_REASONS),
};
const zh = (v?: string | null) => (v ? LABELS[v] ?? v : "-");
const yuan = (cent?: number | null) => (cent == null ? "-" : `¥${(cent / 100).toFixed(2)}`);
const time = (iso?: string | null) => (iso ? new Date(iso).toLocaleString("zh-CN", { hour12: false }) : "-");
const key = (prefix: string) => `${prefix}-${Date.now()}-${Math.random().toString(36).slice(2, 8)}`;

type Session = { id: string; plateNo?: string | null; tempCode?: string | null; vehicleKind: string; enteredAt: string;
  exitedAt?: string | null; vendorFeeCent?: number | null; vendorPaidCent?: number | null; platformPaidCent: number; status: string };
type Overview = { occupancy?: { totalSpaces: number; occupiedTotal: number; occupiedMonthly: number; occupiedStaff: number;
  reportedAt: string } | null; sessions: Session[] };
type Vehicle = { id: string; contractId?: string | null; userId?: string | null; plateNo: string; status: string; registeredAt: string };
type Release = { id: string; plateNo: string; releaseReason: string; reason: string; operatorId: string; releasedAt: string;
  waiveType: string; reductionCent?: number | null; status: string };
type Voucher = { id: string; issuedAt: string; customerId: string; sourceType: string; creditMinutes?: number | null; status: string; revokeReason?: string | null;
  expiresAt?: string | null; freeUntil?: string | null; plateNo?: string | null; tempCode?: string | null; usedAt?: string | null; offsetHours?: number | null;
  bearerName?: string | null; settlementCent?: number | null; costMonth?: string | null; settled: boolean };

/** 写动作通用：忙碌、报错、成功后刷新。 */
function useWrite(props: AdminPageProps, reload: () => void) {
  const [busy, setBusy] = React.useState(false);
  const [error, setError] = React.useState("");
  const run = async (action: string, request: Record<string, unknown>, call: () => Promise<unknown>) => {
    setBusy(true);
    setError("");
    try {
      const result = await call();
      props.setActionResult({ action, idempotencyKey: request.idempotencyKey, result });
      reload();
      return true;
    } catch (err) {
      setError(err instanceof Error ? err.message : "操作失败");
      return false;
    } finally {
      setBusy(false);
    }
  };
  return { busy, error, setError, run };
}

function PolicyPanel({ props, project }: { props: AdminPageProps; project: string }) {
  const [form, setForm] = React.useState<Record<string, string>>({});
  const [notice, setNotice] = React.useState("");
  const load = React.useCallback(() => {
    props.api.get<Record<string, number | string | null>>(`/api/v1/parking/policies/${encodeURIComponent(project)}`).then((policy) => {
      const next: Record<string, string> = {};
      for (const [name, , unit] of PARAMS) for (const [suffix] of SUFFIXES) {
        const v = policy[`${name}${suffix}`];
        next[`${name}${suffix}`] = v == null ? "" : String(Number(v) / FACTOR[unit]);
      }
      next.vendorEndpointKey = String(policy.vendorEndpointKey ?? "");
      setForm(next);
      setNotice("");
    }).catch((err: unknown) => {
      setForm({});
      // 1293-R1：只有配置权限、没有查看权限的读不到现值，不能说成还没配置。
      setNotice(err instanceof ApiError && err.detail.status === 403 ? "没有权限查看本项目现行的停车业务参数；保存会整份替换现行参数。"
        : "本项目尚未配置停车业务参数：停车业务暂不可用，须由本项目配齐八项参数后才能使用（不设出厂默认值）。");
    });
  }, [props.api, project]);
  React.useEffect(load, [load]);
  const write = useWrite(props, load);

  async function save() {
    const body: Record<string, unknown> = { idempotencyKey: key("parking-policy") };
    for (const [name, label, unit] of PARAMS) for (const [suffix, text] of SUFFIXES) {
      const raw = (form[`${name}${suffix}`] ?? "").trim();
      if (raw === "" || !Number.isFinite(Number(raw))) {
        write.setError(`停车业务参数须同时填写值及上下限：${label}${text}`);
        return;
      }
      body[`${name}${suffix}`] = Math.round(Number(raw) * FACTOR[unit]);
    }
    const endpoint = (form.vendorEndpointKey ?? "").trim();
    if (endpoint) body.vendorEndpointKey = endpoint;
    await write.run("parking_policy_saved", body, () => props.api.put(`/api/v1/parking/policies/${encodeURIComponent(project)}`, body));
  }

  return (
    <div data-testid="parking-policy-form">
      {notice ? <p className="admin-muted-action" data-testid="parking-policy-unconfigured">{notice}</p> : null}
      <table className="admin-table">
        <thead><tr><th>业务参数</th><th>值</th><th>下限</th><th>上限</th></tr></thead>
        <tbody>
          {PARAMS.map(([name, label]) => (
            <tr key={name}>
              <td>{label}</td>
              {SUFFIXES.map(([suffix, text]) => (
                <td key={suffix}><input aria-label={`${label}${text}`} type="number" min="0" value={form[`${name}${suffix}`] ?? ""}
                  onChange={(e) => setForm({ ...form, [`${name}${suffix}`]: e.target.value })} /></td>
              ))}
            </tr>
          ))}
        </tbody>
      </table>
      <label>停车系统接口编号<input aria-label="停车系统接口编号" value={form.vendorEndpointKey ?? ""}
        onChange={(e) => setForm({ ...form, vendorEndpointKey: e.target.value })} /></label>
      <p className="admin-muted-action">编号由信息技术提供。没填过编号，停车系统的入出场和缴费记录传不进来；留空保存不改已填的编号。</p>
      {write.error ? <p className="admin-form-error" data-testid="parking-policy-error">{write.error}</p> : null}
      <PermissionButton permissionsState={props.effectivePermissions} permissions={["parking.config.manage"]}
        data-testid="parking-policy-save" disabled={write.busy} onClick={save}>保存本项目停车参数</PermissionButton>
    </div>
  );
}

function OverviewPanel({ props, project }: { props: AdminPageProps; project: string }) {
  const [data, setData] = React.useState<Overview | null>(null);
  const [error, setError] = React.useState("");
  React.useEffect(() => {
    props.api.get<Overview>(`/api/v1/parking/overview?project_id=${encodeURIComponent(project)}`)
      .then((d) => { setData(d); setError(""); }).catch((err) => setError(err instanceof Error ? err.message : "读取失败"));
  }, [props.api, project]);
  const o = data?.occupancy;
  return (
    <div data-testid="parking-overview">
      {error ? <p className="admin-form-error">{error}</p> : null}
      <p>{o ? `最近车位占用（停车系统回传 ${time(o.reportedAt)}）：在场 ${o.occupiedTotal}／车位 ${o.totalSpaces}，其中月租 ${o.occupiedMonthly}、员工 ${o.occupiedStaff}`
        : "停车系统尚未回传车位占用"}</p>
      <div className="admin-table-scroll">
        <table className="admin-table" data-testid="parking-sessions-table">
          <thead><tr><th>车牌／临时码</th><th>车辆类型</th><th>入场</th><th>出场</th><th>停车系统应收</th><th>停车系统自收</th><th>平台已收</th><th>状态</th></tr></thead>
          <tbody>
            {(data?.sessions ?? []).map((s) => (
              <tr key={s.id}><td>{s.plateNo ?? `临时码 ${s.tempCode ?? "-"}`}</td><td>{zh(s.vehicleKind)}</td><td>{time(s.enteredAt)}</td>
                <td>{time(s.exitedAt)}</td><td>{yuan(s.vendorFeeCent)}</td><td>{yuan(s.vendorPaidCent)}</td><td>{yuan(s.platformPaidCent)}</td>
                <td>{zh(s.status)}</td></tr>
            ))}
          </tbody>
        </table>
      </div>
    </div>
  );
}

/** 员工车辆：平台工作台与商户专区共用（商户账号后端只放本商户员工）。 */
export function ParkingStaffVehiclesPanel({ props, project }: { props: AdminPageProps; project: string }) {
  const [rows, setRows] = React.useState<Vehicle[]>([]);
  const [userId, setUserId] = React.useState("");
  const [plate, setPlate] = React.useState("");
  const load = React.useCallback(() => {
    props.api.get<Vehicle[]>(`/api/v1/parking/staff-vehicles?project_id=${encodeURIComponent(project)}`)
      .then((p) => setRows(Array.isArray(p) ? p : [])).catch(() => setRows([]));
  }, [props.api, project]);
  React.useEffect(load, [load]);
  const write = useWrite(props, load);
  const register = async () => {
    if (!userId.trim() || !plate.trim()) { write.setError("员工账号与车牌必填。"); return; }
    const body = { idempotencyKey: key("parking-staff-vehicle"), projectId: project, userId: userId.trim(), plateNo: plate.trim() };
    if (await write.run("parking_staff_vehicle_registered", body, () => props.api.post("/api/v1/parking/staff-vehicles", body))) {
      setUserId(""); setPlate("");
    }
  };
  const revoke = (id: string) => {
    const body = { idempotencyKey: key("parking-staff-vehicle-revoke") };
    void write.run("parking_staff_vehicle_revoked", body, () => props.api.post(`/api/v1/parking/staff-vehicles/${encodeURIComponent(id)}/revoke`, body));
  };
  return (
    <div data-testid="parking-staff-vehicle-form">
      <h3>员工车辆（按本项目员工优惠下发；员工离职或停用后不再下发）</h3>
      <div className="admin-form-row">
        <label>员工账号<input aria-label="员工账号" value={userId} onChange={(e) => setUserId(e.target.value)} /></label>
        <label>员工车牌<input aria-label="员工车牌" value={plate} onChange={(e) => setPlate(e.target.value)} /></label>
        <PermissionButton permissionsState={props.effectivePermissions} permissions={["parking.vehicle.manage"]}
          data-testid="parking-staff-vehicle-save" disabled={write.busy} onClick={register}>登记员工车辆</PermissionButton>
      </div>
      {write.error ? <p className="admin-form-error">{write.error}</p> : null}
      <table className="admin-table" data-testid="parking-staff-vehicles-table">
        <thead><tr><th>车牌</th><th>员工账号</th><th>登记时间</th><th>状态</th><th>操作</th></tr></thead>
        <tbody>
          {rows.map((v) => (
            <tr key={v.id}><td>{v.plateNo}</td><td>{v.userId}</td><td>{time(v.registeredAt)}</td><td>{zh(v.status)}</td>
              <td>{v.status === "active" ? <PermissionButton permissionsState={props.effectivePermissions}
                permissions={["parking.vehicle.manage"]} disabled={write.busy} onClick={() => revoke(v.id)}>撤销</PermissionButton> : "-"}</td></tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

function MonthlyVehiclesPanel({ props, project }: { props: AdminPageProps; project: string }) {
  const [rows, setRows] = React.useState<Vehicle[]>([]);
  const [contractId, setContractId] = React.useState("");
  const [plate, setPlate] = React.useState("");
  const load = React.useCallback(() => {
    props.api.get<Vehicle[]>(`/api/v1/parking/monthly-vehicles?project_id=${encodeURIComponent(project)}`)
      .then((p) => setRows(Array.isArray(p) ? p : [])).catch(() => setRows([]));
  }, [props.api, project]);
  React.useEffect(load, [load]);
  const write = useWrite(props, load);
  const register = async () => {
    if (!contractId.trim() || !plate.trim()) { write.setError("合同编号与车牌必填。"); return; }
    const body = { idempotencyKey: key("parking-monthly-vehicle"), plateNo: plate.trim() };
    if (await write.run("parking_monthly_vehicle_registered", body,
      () => props.api.post(`/api/v1/parking/contracts/${encodeURIComponent(contractId.trim())}/vehicles`, body))) {
      setContractId(""); setPlate("");
    }
  };
  const revoke = (id: string) => {
    const body = { idempotencyKey: key("parking-monthly-vehicle-revoke") };
    void write.run("parking_monthly_vehicle_revoked", body, () => props.api.post(`/api/v1/parking/monthly-vehicles/${encodeURIComponent(id)}/revoke`, body));
  };
  return (
    <div data-testid="parking-monthly-vehicle-form">
      <h3>商户月租车牌（合同须约定车位月租；生效且在租期内的才下发给停车系统）</h3>
      <div className="admin-form-row">
        <label>合同编号<input aria-label="合同编号" value={contractId} onChange={(e) => setContractId(e.target.value)} /></label>
        <label>月租车牌<input aria-label="月租车牌" value={plate} onChange={(e) => setPlate(e.target.value)} /></label>
        <PermissionButton permissionsState={props.effectivePermissions} permissions={["parking.vehicle.manage"]}
          data-testid="parking-monthly-vehicle-save" disabled={write.busy} onClick={register}>登记月租车牌</PermissionButton>
      </div>
      {write.error ? <p className="admin-form-error">{write.error}</p> : null}
      <table className="admin-table" data-testid="parking-monthly-vehicles-table">
        <thead><tr><th>车牌</th><th>合同</th><th>登记时间</th><th>状态</th><th>操作</th></tr></thead>
        <tbody>
          {rows.map((v) => (
            <tr key={v.id}><td>{v.plateNo}</td><td>{v.contractId}</td><td>{time(v.registeredAt)}</td><td>{zh(v.status)}</td>
              <td>{v.status === "active" ? <PermissionButton permissionsState={props.effectivePermissions}
                permissions={["parking.vehicle.manage"]} disabled={write.busy} onClick={() => revoke(v.id)}>撤销</PermissionButton> : "-"}</td></tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

/** 停车抵免券台账：一张券一行，最新发的在前。购买券已随付款收了钱，没有承担方与内部结算。
    只有开台获赠的按次抵（没有分钟）、带时刻：时刻管的是入场，用掉的改写免费到几点（BSM:1437）。 */
function VouchersPanel({ props, project }: { props: AdminPageProps; project: string }) {
  const [rows, setRows] = React.useState<Voucher[]>([]);
  const [issuedDate, setIssuedDate] = React.useState("");
  // 第 23 条 23-R5：敏感页这一次看到的对象（PGM:687「哪个客人、哪个商户、哪些单据」）。
  React.useEffect(() => props.reportViewedObjects?.("parking_voucher", rows), [rows, props.reportViewedObjects]);
  React.useEffect(() => {
    // 分页信封经 adminClient.get 拍平为条目数组。
    props.api.get<Voucher[]>(`/api/v1/parking/vouchers?project_id=${encodeURIComponent(project)}${issuedDate ? `&issued_date=${issuedDate}` : ""}`)
      .then((p) => setRows(Array.isArray(p) ? p : [])).catch(() => setRows([]));
  }, [props.api, project, issuedDate]);
  return (
    <div data-testid="parking-vouchers">
      <div className="admin-form-row">
        <label>发券日期<input aria-label="发券日期" type="date" value={issuedDate} onChange={(e) => setIssuedDate(e.target.value)} /></label>
      </div>
      <p className="admin-muted-action">一张券一行，一次停车用了几张就是几行；最多列最近 200 张，更早的按发券日期查。</p>
      <table className="admin-table" data-testid="parking-vouchers-table">
        <thead><tr><th>发券时间</th><th>客人</th><th>来源</th><th>抵扣分钟</th><th>状态</th><th>到期时间</th><th>所用车辆</th><th>使用时间</th><th>实际抵掉小时</th>
          <th>承担方</th><th>内部结算额</th><th>成本月份</th><th>是否已结算</th></tr></thead>
        <tbody>
          {rows.map((v) => (
            <tr key={v.id} data-testid={`parking-voucher-${v.id}`}>
              <td>{time(v.issuedAt)}</td><td>{v.customerId}</td><td>{SOURCE_LABELS[v.sourceType] ?? v.sourceType}</td><td>{v.creditMinutes ?? "抵一次停车"}</td>
              <td>{v.status === "expired" ? "已过入场时限" : STATUS_LABELS[v.status] ?? v.status}{v.revokeReason ? `（${v.revokeReason}）` : ""}</td>
              <td>{v.freeUntil ? `免费到 ${time(v.freeUntil)}` : v.expiresAt ? `须在 ${time(v.expiresAt)} 前入场` : "不过期"}</td><td>{v.plateNo ?? v.tempCode ?? "-"}</td><td>{time(v.usedAt)}</td><td>{v.offsetHours ?? "-"}</td>
              <td>{v.bearerName ?? "—"}</td><td>{yuan(v.settlementCent)}</td>
              <td>{v.costMonth ? `${Number(v.costMonth.slice(0, 4))}年${Number(v.costMonth.slice(5, 7))}月` : "-"}</td>
              <td>{v.bearerName ? (v.settled ? "是" : "否") : "—"}</td>
            </tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

function ReleasePanel({ props, project }: { props: AdminPageProps; project: string }) {
  const empty = { plateNo: "", releaseReason: "recognition_failed", reason: "", waiveType: "none", reductionYuan: "", finalApproverId: "" };
  const [rows, setRows] = React.useState<Release[]>([]);
  const [form, setForm] = React.useState(empty);
  const load = React.useCallback(() => {
    props.api.get<Release[]>(`/api/v1/parking/manual-releases?project_id=${encodeURIComponent(project)}`)
      .then((p) => setRows(Array.isArray(p) ? p : [])).catch(() => setRows([]));
  }, [props.api, project]);
  React.useEffect(load, [load]);
  const write = useWrite(props, load);
  const waived = form.waiveType !== "none";
  const save = async () => {
    if (!form.plateNo.trim() || !form.reason.trim()) { write.setError("车牌与核对说明必填。"); return; }
    if (waived && !form.finalApproverId.trim()) { write.setError("免费放行或减免须指定审批的物业主管。"); return; }
    if (form.waiveType === "reduction" && !(Number(form.reductionYuan) > 0)) { write.setError("减免金额须大于 0。"); return; }
    const body: Record<string, unknown> = { idempotencyKey: key("parking-release"), projectId: project, plateNo: form.plateNo.trim(),
      releaseReason: form.releaseReason, reason: form.reason.trim(), waiveType: form.waiveType };
    if (form.waiveType === "reduction") body.reductionCent = Math.round(Number(form.reductionYuan) * 100);
    if (waived) body.finalApproverId = form.finalApproverId.trim();
    if (await write.run("parking_manual_release_recorded", body, () => props.api.post("/api/v1/parking/manual-releases", body))) setForm(empty);
  };
  return (
    <div data-testid="parking-release-form">
      <p className="admin-muted-action">由当班保安人工核对后登记；操作人与时间由系统记录，登记即进异常队列。免费放行和减免须经物业主管审批。</p>
      <div className="admin-form-row">
        <label>车牌<input aria-label="车牌" value={form.plateNo} onChange={(e) => setForm({ ...form, plateNo: e.target.value })} /></label>
        <label>放行原因<select aria-label="放行原因" value={form.releaseReason} onChange={(e) => setForm({ ...form, releaseReason: e.target.value })}>
          {RELEASE_REASONS.map(([v, l]) => <option key={v} value={v}>{l}</option>)}</select></label>
        <label>核对说明<input aria-label="核对说明" value={form.reason} onChange={(e) => setForm({ ...form, reason: e.target.value })} /></label>
        <label>免费或减免<select aria-label="免费或减免" value={form.waiveType} onChange={(e) => setForm({ ...form, waiveType: e.target.value })}>
          {WAIVE.map(([v, l]) => <option key={v} value={v}>{l}</option>)}</select></label>
        {form.waiveType === "reduction" ? <label>减免金额（元）<input aria-label="减免金额（元）" type="number" min="0" value={form.reductionYuan}
          onChange={(e) => setForm({ ...form, reductionYuan: e.target.value })} /></label> : null}
        {waived ? <label>审批的物业主管账号<input aria-label="审批的物业主管账号" value={form.finalApproverId}
          onChange={(e) => setForm({ ...form, finalApproverId: e.target.value })} /></label> : null}
        <PermissionButton permissionsState={props.effectivePermissions} permissions={["parking.release.record"]}
          data-testid="parking-release-save" disabled={write.busy} onClick={save}>登记人工放行</PermissionButton>
      </div>
      {write.error ? <p className="admin-form-error">{write.error}</p> : null}
      <table className="admin-table" data-testid="parking-releases-table">
        <thead><tr><th>车牌</th><th>原因</th><th>说明</th><th>操作人</th><th>时间</th><th>免费或减免</th><th>状态</th></tr></thead>
        <tbody>
          {rows.map((r) => (
            <tr key={r.id}><td>{r.plateNo}</td><td>{zh(r.releaseReason)}</td><td>{r.reason}</td><td>{r.operatorId}</td><td>{time(r.releasedAt)}</td>
              <td>{r.waiveType === "reduction" ? `减免 ${yuan(r.reductionCent)}` : zh(r.waiveType)}</td><td>{zh(r.status)}</td></tr>
          ))}
        </tbody>
      </table>
    </div>
  );
}

export function ParkingWorkbenchPage(props: AdminPageProps) {
  const [projects, setProjects] = React.useState<GovernanceProjectRow[]>([]);
  const [project, setProject] = React.useState(props.user.organizationId ?? "");
  React.useEffect(() => {
    props.api.get<GovernanceProjectRow[]>("/api/v1/platform/projects").then((rows) => {
      setProjects(rows ?? []);
      setProject((current) => current || rows?.[0]?.id || "");
    }).catch(() => setProjects([]));
  }, [props.api]);
  const may = (...codes: string[]) => codes.some((code) => hasPermissions(props.effectivePermissions, [code]));
  return (
    <section data-testid="parking-workbench-page">
      <AdminPageHeader title="停车场工作台" description="停车业务参数按项目配置并下发给第三方停车系统；在场记录、缴费结果与车位占用由停车系统回传；月租车牌、员工车辆与人工放行在此登记。" />
      <label>综合体项目<select aria-label="综合体项目" value={project} onChange={(e) => setProject(e.target.value)}>
        {projects.map((p) => <option key={p.id} value={p.id}>{p.name ?? p.id}</option>)}
        {project && !projects.some((p) => p.id === project) ? <option value={project}>{project}</option> : null}
      </select></label>
      {project ? (
        <Tabs key={project} items={[
          { key: "policy", label: "参数配置", shown: may("parking.ops.view", "parking.config.manage"), children: <PolicyPanel props={props} project={project} /> },
          { key: "overview", label: "在场与记录", shown: may("parking.ops.view"), children: <OverviewPanel props={props} project={project} /> },
          { key: "vouchers", label: "停车抵免券台账", shown: may("parking.ops.view"), children: <VouchersPanel props={props} project={project} /> },
          { key: "vehicles", label: "月租与员工车辆", shown: may("parking.vehicle.manage"), children: (<>
            <MonthlyVehiclesPanel props={props} project={project} /><ParkingStaffVehiclesPanel props={props} project={project} /></>) },
          { key: "release", label: "人工放行", shown: may("parking.release.record"), children: <ReleasePanel props={props} project={project} /> },
        ].filter((tab) => tab.shown).map(({ key: id, label, children }) => ({ key: id, label, children }))} />
      ) : null}
    </section>
  );
}

/** 商户专区：所属主体为本商户员工登记车牌（BSM L1437）。 */
export function MerchantZoneStaffVehiclesPage(props: AdminPageProps) {
  const project = props.user.organizationId ?? "";
  return (
    <section data-testid="merchant-zone-staff-vehicles-page">
      <AdminPageHeader title="员工车辆" description="为本商户员工登记车牌，停车场按项目配置给予免费或折扣；员工离职或停用后不再享受。" />
      {project ? <ParkingStaffVehiclesPanel props={props} project={project} /> : <p className="admin-muted-action">当前账号未归属综合体项目。</p>}
    </section>
  );
}
