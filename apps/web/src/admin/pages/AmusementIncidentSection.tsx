// 文件版本：V0.02
import React from "react";
import { withBase } from "../../basePath";
import { RowDetailDrawer, cnDate } from "../components/RowDetailDrawer";
import { useAdminAction } from "../hooks/useAdminAction";
import { PermissionButton, useCan } from "../security/Can";
import type { AdminPageProps } from "../types";
import { StoredWineEvidenceUpload, type StoredWineEvidenceFile } from "./StoredWineEvidenceUpload";

// 第十八批裁决 97⑨（2026-12-04 操作员答复 9 J444-01「网页四样都能做」：查看、登记、处理、关闭游乐事故与设备故障，工作手机照旧）、97⑭（答复 14 J444-34
// 「主管批准恢复营业」）、97⑮（答复 15「主管可以修改登记的设备」）：安全巡检页的事故区块——列事故与设备故障（系统自动记的超容事件不列），登记（设备故障可选
// 整个项目、不分级；事故四级；可附照片；发生时刻不填即登记当时）、处理、关闭（二次确认）、设备故障改登记设备，阻断、重大事故暂停的项目批准恢复营业。
// 类型、状态、严重度的中文名放本组件（巡检口径的共用状态码表与之不同）；读失败只在块内提示。
// 第十八批 EF 段第 474 条（BSM:1273「记录巡检、暂停、关闭、故障、超容和游客争议。」）：游客争议同样在这里登记、处理、关闭，不分级；只是现场记录，不是客诉工单。
// 第 475 条（BSM:1264）：设备故障登记时必选是否需要组织退场，选「需要」的发生时刻必填（场内人数由系统按它算，退出时刻也不能早于它）；
// 处理时可改并登记全部人员实际退出时刻。

type Props = Pick<AdminPageProps, "api" | "setActionResult" | "setGlobalError" | "effectivePermissions">;
type Incident = { id: string; projectId?: string; deviceId?: string | null; severity?: string; incidentType?: string; status?: string; title?: string;
  description?: string; resolution?: string | null; occurredAt?: string; createdAt?: string; evidenceAttachmentIds?: string[];
  evacuationRequired?: boolean; onsitePeopleCount?: number | null; evacuatedAt?: string | null; evacuationNote?: string | null };
type Project = { id: string; projectName?: string; openStatus?: string };
type Device = { id: string; deviceCode?: string; name?: string | null };
type ActKind = "process" | "close" | "device" | "reopen";

const TITLE = "游乐事故、设备故障与游客争议";
const TYPES: Record<string, string> = { accident: "事故", fault: "设备故障", complaint: "游客争议" };
const SEVERITIES: Record<string, string> = { low: "提醒", medium: "警告", high: "阻断", critical: "重大" };
const STATUSES: Record<string, string> = { created: "已登记", processing: "处理中", pending_external: "待外部", resolved: "已处理", closed: "已关闭" };
const ACTS: Record<ActKind, { title: string; note: string; permission: string }> = {
  process: { title: "处理", note: "处理说明", permission: "amusement.incident.process" },
  close: { title: "关闭", note: "处理结论", permission: "amusement.incident.close" },
  device: { title: "改登记设备", note: "理由", permission: "amusement.maintenance.confirm" },
  reopen: { title: "批准恢复营业", note: "恢复理由", permission: "amusement.safety_inspection.approve_reopen" },
};
const EMPTY = { projectId: "", incidentType: "accident", deviceId: "", severity: "", title: "", description: "", occurredAt: "", evacuation: "" };

// 第十八批裁决 97⑬：结果区的严重度与列表同口径——事故换成四级中文，设备故障与游客争议不分级、去掉严重度（服务端所记不显示）。
function makeResult(action: string, _request: Record<string, unknown>, result: unknown) {
  const row = result as Incident | null;
  if (!row?.incidentType) return { action, result };
  const { severity, ...rest } = row;
  return { action, result: row.incidentType === "accident" ? { ...row, severity: SEVERITIES[severity ?? ""] } : rest };
}

export function AmusementIncidentSection({ api, setActionResult, setGlobalError, effectivePermissions }: Props) {
  const canView = useCan(effectivePermissions, ["amusement.incident.view"]);
  const [rows, setRows] = React.useState<Incident[]>([]);
  const [projects, setProjects] = React.useState<Project[]>([]);
  const [devices, setDevices] = React.useState<Record<string, Device[]>>({});
  const [loadError, setLoadError] = React.useState("");
  const [hint, setHint] = React.useState("");
  const [form, setForm] = React.useState(EMPTY);
  const [photos, setPhotos] = React.useState<StoredWineEvidenceFile[]>([]);
  const [act, setAct] = React.useState<{ kind: ActKind; row: Incident } | null>(null);
  const [actForm, setActForm] = React.useState({ targetStatus: "processing", note: "", deviceId: "", evacuation: "false", evacuatedAt: "" });
  const [actFiles, setActFiles] = React.useState<StoredWineEvidenceFile[]>([]);
  const [detail, setDetail] = React.useState<Incident | null>(null);

  const load = React.useCallback(async () => {
    setLoadError("");
    try {
      const [incidents, projectRows] = await Promise.all([
        api.get<Incident[]>("/api/v1/amusement/incidents"), api.get<Project[]>("/api/v1/amusement/projects")]);
      setRows((Array.isArray(incidents) ? incidents : []).filter((row) => (row.incidentType ?? "") in TYPES));
      setProjects(Array.isArray(projectRows) ? projectRows : []);
    } catch (err) {
      setLoadError(err instanceof Error ? err.message : `${TITLE}读取失败`);
    }
  }, [api]);
  React.useEffect(() => { if (canView) void load(); }, [canView, load]);

  const { busyAction, formError, runAction } = useAdminAction({
    reload: load, setGlobalError, setActionResult, makeResult, fallbackMessage: "游乐事件操作失败",
  });

  async function loadDevices(projectId: string) {
    if (!projectId || devices[projectId]) return;
    try {
      const list = await api.get<Device[]>(`/api/v1/amusement/projects/${encodeURIComponent(projectId)}/devices`);
      setDevices((old) => ({ ...old, [projectId]: Array.isArray(list) ? list : [] }));
    } catch (err) {
      setLoadError(err instanceof Error ? err.message : "游乐设备读取失败");
    }
  }

  const createEvacuating = form.incidentType === "fault" && form.evacuation === "true";
  async function submitCreate() {
    const fault = form.incidentType === "fault";
    const accident = form.incidentType === "accident";
    const invalid = !form.projectId ? "请选择游乐项目" : accident && !form.severity ? "请选择事故严重度"
      : fault && !form.evacuation ? "请选择是否需要组织退场"
      : createEvacuating && !form.occurredAt ? "需要组织退场的，请填写故障实际发生时刻"
      : !form.title.trim() ? "请填写标题" : !form.description.trim() ? "请填写经过说明" : "";
    setHint(invalid);
    if (invalid) return;
    const request = {
      projectId: form.projectId,
      incidentType: form.incidentType,
      deviceId: form.deviceId || undefined,
      severity: accident ? form.severity : undefined,
      evacuationRequired: fault ? form.evacuation === "true" : undefined,
      title: form.title.trim(),
      description: form.description.trim(),
      occurredAt: form.occurredAt ? new Date(form.occurredAt).toISOString() : undefined,
      reportedChannel: "web",
      evidenceAttachmentIds: photos.map((file) => file.id),
    };
    if (await runAction("amusement_incident_created", request, () => api.post("/api/v1/amusement/incidents", request))) {
      setForm(EMPTY);
      setPhotos([]);
    }
  }

  function openAct(kind: ActKind, row: Incident) {
    setAct({ kind, row });
    setActForm({ targetStatus: "processing", note: "", deviceId: "", evacuation: String(row.evacuationRequired === true), evacuatedAt: "" });
    setActFiles([]);
    setHint("");
    if (kind === "device") void loadDevices(row.projectId ?? "");
  }

  async function submitAct() {
    if (!act) return;
    const note = actForm.note.trim();
    setHint(note ? "" : `请填写${ACTS[act.kind].note}`);
    if (!note) return;
    const path = `/api/v1/amusement/incidents/${encodeURIComponent(act.row.id)}`;
    const evidenceAttachmentIds = actFiles.map((file) => file.id);
    let ok = false;
    if (act.kind === "process") {
      const evacuationRequired = actForm.evacuation === "true";
      const request = {
        targetStatus: actForm.targetStatus,
        operatorNote: note,
        evidenceAttachmentIds,
        evacuationRequired: evacuationRequired === (act.row.evacuationRequired === true) ? undefined : evacuationRequired,
        evacuatedAt: evacuationRequired && actForm.evacuatedAt ? new Date(actForm.evacuatedAt).toISOString() : undefined,
      };
      ok = await runAction("amusement_incident_processed", request, () => api.post(`${path}/actions`, request));
    } else if (act.kind === "close") {
      if (!window.confirm(`确认关闭「${act.row.title ?? act.row.id}」？关闭后不能再处理。`)) return;
      const request = { resolution: note, evidenceAttachmentIds };
      ok = await runAction("amusement_incident_closed", request, () => api.post(`${path}/close`, request));
    } else if (act.kind === "device") {
      const request = { deviceId: actForm.deviceId || undefined, reason: note };
      ok = await runAction("amusement_incident_device_changed", request, () => api.post(`${path}/device-change`, request));
    } else {
      const request = { action: "approve", reason: note, evidenceAttachmentIds };
      ok = await runAction("amusement_incident_reopen_approved", request, () => api.post(`${path}/approve-reopen`, request));
    }
    if (ok) setAct(null);
  }

  if (!canView) return null;
  const projectName = (id?: string) => projects.find((p) => p.id === id)?.projectName ?? id ?? "—";
  const deviceText = (row: Incident) => row.deviceId ?? (row.incidentType === "fault" ? "整个项目" : "—");
  const severityText = (row: Incident) => (row.incidentType === "accident" ? SEVERITIES[row.severity ?? ""] ?? "—" : "—");
  const paused = (row: Incident) => projects.find((p) => p.id === row.projectId)?.openStatus === "paused";
  const formDevices = devices[form.projectId] ?? [];
  const actDevices = act ? devices[act.row.projectId ?? ""] ?? [] : [];
  const message = hint || formError;
  const evacuating = act?.kind === "process" && actForm.evacuation === "true";

  return (
    <div className="admin-preview" data-testid="amusement-incidents">
      <h3>{TITLE}</h3>
      {loadError ? <div role="alert" className="admin-inline-error" data-testid="amusement-incidents-load-error">{loadError}</div> : null}
      {message ? <div role="alert" className="admin-inline-error" data-testid="amusement-incident-error">{message}</div> : null}
      <div className="admin-table-scroll">
        <table className="admin-table" data-testid="amusement-incidents-table">
          <thead><tr><th>类型</th><th>项目</th><th>设备</th><th>严重度</th><th>状态</th><th>标题</th><th>发生时刻</th><th>操作</th></tr></thead>
          <tbody>
            {rows.map((row) => {
              const closed = row.status === "closed";
              return (
                <tr key={row.id} data-testid={`amusement-incident-row-${row.id}`}>
                  <td>{TYPES[row.incidentType ?? ""]}</td><td>{projectName(row.projectId)}</td><td>{deviceText(row)}</td><td>{severityText(row)}</td>
                  <td>{STATUSES[row.status ?? ""] ?? "—"}</td><td>{row.title ?? "—"}</td><td>{cnDate(row.occurredAt)}</td>
                  <td>
                    <button type="button" data-testid={`amusement-incident-detail-${row.id}`} onClick={() => setDetail(row)}>详情</button>
                    <PermissionButton permissionsState={effectivePermissions} permissions={[ACTS.process.permission]} disabled={closed}
                      data-testid={`amusement-incident-process-${row.id}`} onClick={() => openAct("process", row)}>处理</PermissionButton>
                    <PermissionButton permissionsState={effectivePermissions} permissions={[ACTS.close.permission]} disabled={closed}
                      data-testid={`amusement-incident-close-${row.id}`} onClick={() => openAct("close", row)}>关闭</PermissionButton>
                    {row.incidentType === "fault" ? <PermissionButton permissionsState={effectivePermissions} permissions={[ACTS.device.permission]}
                      data-testid={`amusement-incident-device-change-${row.id}`} onClick={() => openAct("device", row)}>改登记设备</PermissionButton> : null}
                    {row.incidentType === "accident" && (row.severity === "high" || row.severity === "critical") && paused(row)
                      ? <PermissionButton permissionsState={effectivePermissions} permissions={[ACTS.reopen.permission]}
                        data-testid={`amusement-incident-reopen-${row.id}`} onClick={() => openAct("reopen", row)}>批准恢复营业</PermissionButton> : null}
                  </td>
                </tr>
              );
            })}
          </tbody>
        </table>
      </div>
      {act ? (
        <div className="admin-form-grid" data-testid="amusement-incident-act-form">
          <span>{ACTS[act.kind].title}：{act.row.title ?? act.row.id}</span>
          {act.kind === "process" ? (
            <label>处理后状态<select data-testid="amusement-incident-act-status" value={actForm.targetStatus}
              onChange={(e) => setActForm({ ...actForm, targetStatus: e.target.value })}>
              {["processing", "pending_external", "resolved"].map((code) => (<option key={code} value={code}>{STATUSES[code]}</option>))}
            </select></label>
          ) : null}
          {act.kind === "process" && act.row.incidentType === "fault" ? (
            <label>是否需要组织退场<select data-testid="amusement-incident-act-evacuation" value={actForm.evacuation}
              onChange={(e) => setActForm({ ...actForm, evacuation: e.target.value })}>
              <option value="true">需要</option>
              <option value="false">不需要</option>
            </select></label>
          ) : null}
          {evacuating ? (
            <label>全部人员实际退出时刻（还没全部退出先不填）<input data-testid="amusement-incident-act-evacuated" type="datetime-local" value={actForm.evacuatedAt}
              onChange={(e) => setActForm({ ...actForm, evacuatedAt: e.target.value })} /></label>
          ) : null}
          {act.kind === "device" ? (
            <label>改为设备<select data-testid="amusement-incident-act-device" value={actForm.deviceId}
              onChange={(e) => setActForm({ ...actForm, deviceId: e.target.value })}>
              <option value="">整个项目</option>
              {actDevices.map((d) => (<option key={d.id} value={d.deviceCode ?? d.id}>{d.deviceCode ?? d.id}{d.name ? `（${d.name}）` : ""}</option>))}
            </select></label>
          ) : null}
          <label>{ACTS[act.kind].note}{evacuating && actForm.evacuatedAt ? "（应急处置经过）" : ""}<textarea data-testid="amusement-incident-act-note" rows={2} value={actForm.note}
            onChange={(e) => setActForm({ ...actForm, note: e.target.value })} /></label>
          {act.kind !== "device" ? <StoredWineEvidenceUpload api={api} label="附件（选填）" businessType="amusement_incident" attachmentRole="photo"
            accept="image/*" files={actFiles} onChange={setActFiles} testId="amusement-incident-act-upload" /> : null}
          <PermissionButton permissionsState={effectivePermissions} permissions={[ACTS[act.kind].permission]} disabled={busyAction !== ""}
            data-testid="amusement-incident-act-submit" onClick={() => void submitAct()}>提交{ACTS[act.kind].title}</PermissionButton>
          <button type="button" onClick={() => setAct(null)}>取消</button>
        </div>
      ) : null}
      <div className="admin-form-grid" data-testid="amusement-incident-create" style={{ marginTop: 8 }}>
        <span>登记{TITLE}</span>
        <label>事发项目<select data-testid="amusement-incident-create-project" value={form.projectId}
          onChange={(e) => { setForm({ ...form, projectId: e.target.value, deviceId: "" }); void loadDevices(e.target.value); }}>
          <option value="">选择项目</option>
          {projects.map((p) => (<option key={p.id} value={p.id}>{p.projectName ?? p.id}</option>))}
        </select></label>
        <label>事件类型<select data-testid="amusement-incident-create-type" value={form.incidentType}
          onChange={(e) => setForm({ ...form, incidentType: e.target.value })}>
          {Object.entries(TYPES).map(([code, text]) => (<option key={code} value={code}>{text}</option>))}
        </select></label>
        <label>{form.incidentType === "fault" ? "故障设备" : "关联设备（选填）"}<select data-testid="amusement-incident-create-device" value={form.deviceId}
          onChange={(e) => setForm({ ...form, deviceId: e.target.value })}>
          <option value="">{form.incidentType === "fault" ? "整个项目" : "不关联设备"}</option>
          {formDevices.map((d) => (<option key={d.id} value={d.deviceCode ?? d.id}>{d.deviceCode ?? d.id}{d.name ? `（${d.name}）` : ""}</option>))}
        </select></label>
        {form.incidentType === "accident" ? (
          <label>严重度<select data-testid="amusement-incident-create-severity" value={form.severity}
            onChange={(e) => setForm({ ...form, severity: e.target.value })}>
            <option value="">请选择</option>
            {Object.entries(SEVERITIES).map(([code, text]) => (<option key={code} value={code}>{text}</option>))}
          </select></label>
        ) : null}
        {form.incidentType === "fault" ? (
          <label>是否需要组织退场<select data-testid="amusement-incident-create-evacuation" value={form.evacuation}
            onChange={(e) => setForm({ ...form, evacuation: e.target.value })}>
            <option value="">请选择</option>
            <option value="true">需要</option>
            <option value="false">不需要</option>
          </select></label>
        ) : null}
        <label>标题<input data-testid="amusement-incident-create-title" value={form.title} onChange={(e) => setForm({ ...form, title: e.target.value })} /></label>
        <label>经过说明<textarea data-testid="amusement-incident-create-description" rows={2} value={form.description}
          onChange={(e) => setForm({ ...form, description: e.target.value })} /></label>
        <label>发生时刻（{createEvacuating ? "必填" : "不填即登记当时"}）<input data-testid="amusement-incident-create-occurred" type="datetime-local" value={form.occurredAt}
          onChange={(e) => setForm({ ...form, occurredAt: e.target.value })} /></label>
        <StoredWineEvidenceUpload api={api} label="照片（选填）" businessType="amusement_incident" attachmentRole="photo" accept="image/*"
          files={photos} onChange={setPhotos} testId="amusement-incident-create-upload" />
        <PermissionButton permissionsState={effectivePermissions} permissions={["amusement.incident.create"]} disabled={busyAction !== ""}
          data-testid="amusement-incident-create-submit" onClick={() => void submitCreate()}>登记</PermissionButton>
      </div>
      <RowDetailDrawer open={detail !== null} title={detail ? `${TYPES[detail.incidentType ?? ""]}：${detail.title ?? detail.id}` : ""} onClose={() => setDetail(null)}
        fields={detail ? [
          { label: "项目", value: projectName(detail.projectId) },
          { label: "设备", value: deviceText(detail) },
          { label: "严重度", value: severityText(detail) },
          { label: "状态", value: STATUSES[detail.status ?? ""] ?? "—" },
          { label: "发生时刻", value: cnDate(detail.occurredAt) },
          ...(detail.incidentType === "fault" ? [
            { label: "阻断时刻", value: cnDate(detail.createdAt) },
            { label: "当时场内人数", value: detail.onsitePeopleCount == null ? "—" : `${detail.onsitePeopleCount} 人` },
            { label: "需要组织退场", value: detail.evacuationRequired ? "是" : "否" },
            { label: "全部人员实际退出时刻", value: cnDate(detail.evacuatedAt) },
            { label: "应急处置经过", value: detail.evacuationNote ?? "—" },
          ] : []),
          { label: "经过说明", value: detail.description ?? "—" },
          { label: "处理结论", value: detail.resolution ?? "—" },
          { label: "证据附件", value: (detail.evidenceAttachmentIds ?? []).length === 0 ? "—" : (detail.evidenceAttachmentIds ?? []).map((id, index) => (
            <a key={id} href={withBase(`/api/v1/evidence/attachments/${encodeURIComponent(id)}/file`)} target="_blank" rel="noreferrer">照片{index + 1} </a>)) },
        ] : []} />
    </div>
  );
}
