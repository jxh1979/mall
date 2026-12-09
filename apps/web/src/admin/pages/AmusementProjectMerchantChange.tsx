// 文件版本：V0.02
import React from "react";
import { cnDate } from "../components/RowDetailDrawer";
import { PermissionButton } from "../security/Can";
import type { AdminPageProps } from "../types";

// 第十八批 DA 段第 435 条 435-R2（第十八批裁决 99②「能改，须审批」：只有游乐公司一侧能办，填理由，经提交人的直接上级批准后生效（最高权限本人直接生效）；
// 只管改了以后新发生的核销和结算，之前的不动；原引用的内部结算价清掉，要按新商户重新引用）：「项目与场次」页平台侧改正所属游乐商户表单。
// 选中项目后读该项目的申请记录：有待审批的显示并禁用提交，最近一条已驳回的也显示；审批人在主管复核页（ADM-GOV-006）处理。

type Props = Pick<AdminPageProps, "api" | "setActionResult" | "effectivePermissions"> & {
  projects: Array<{ id: string; projectName?: string }>;
  merchants: Array<{ id: string; merchantName?: string }>;
  // 含已存档、已批删的全集，只用来取名（原商户退场存档后状态行仍写商户名：已-15「改成店名」）；下拉选项用 merchants。
  merchantNames: Array<{ id: string; merchantName?: string }>;
  isMaster: boolean;
  userId: string;
  onChanged: () => Promise<void>;
};
type ChangeRow = { id: string; fromMerchantId?: string | null; toMerchantId: string; status: string; requestedBy: string; requestedByName?: string | null; requestedAt: string };

const MANAGE = ["amusement.session.manage"];

export function AmusementProjectMerchantChange({ api, setActionResult, effectivePermissions, projects, merchants, merchantNames, isMaster, userId, onChanged }: Props) {
  const [projectId, setProjectId] = React.useState("");
  const [merchantId, setMerchantId] = React.useState("");
  const [reason, setReason] = React.useState("");
  const [latest, setLatest] = React.useState<ChangeRow | null>(null);
  const [error, setError] = React.useState("");
  const [busy, setBusy] = React.useState(false);

  const path = (id: string) => `/api/v1/amusement/projects/${encodeURIComponent(id)}/merchant-change-requests`;
  const name = (id?: string | null) => (id ? merchantNames.find((row) => row.id === id)?.merchantName ?? id : "-");

  async function load(id: string) {
    setProjectId(id);
    setLatest(null);
    setError("");
    if (!id) return;
    try {
      setLatest((await api.get<ChangeRow[]>(path(id)))[0] ?? null);
    } catch (err) {
      setError(err instanceof Error ? err.message : "改正所属商户申请记录读取失败");
    }
  }

  async function submit() {
    if (!projectId || !merchantId) { setError("请选择游乐项目和新所属游乐商户。"); return; }
    if (!reason.trim()) { setError("请填写改正理由。"); return; }
    setBusy(true);
    setError("");
    try {
      const result = await api.post<unknown>(path(projectId),
        { idempotencyKey: `amusement-project-merchant-change-${Date.now()}`, merchantId, reason: reason.trim() });
      setActionResult({ action: isMaster ? "amusement_project_merchant_changed" : "amusement_project_merchant_change_requested", projectId, result });
      setReason("");
      if (isMaster) await onChanged();
      await load(projectId);
    } catch (err) {
      setError(err instanceof Error ? err.message : "改正所属商户提交失败");
    } finally {
      setBusy(false);
    }
  }

  // 第十八批 DJ 段第 597 条 597-R1（第十八批裁决 104 第 3 题、规矩 48「没批的能撤回：申请人自己撤回，审批人那边的单子一并撤掉」；
  // 控制席判定改动 1：申请人本人或最高权限能撤）：撤回待审批的申请，成功后重取申请记录。
  async function withdraw() {
    if (!latest) return;
    setBusy(true);
    setError("");
    try {
      await api.post<unknown>(`${path(projectId)}/${encodeURIComponent(latest.id)}/withdraw`, {});
      await load(projectId);
    } catch (err) {
      setError(err instanceof Error ? err.message : "撤回申请失败");
    } finally {
      setBusy(false);
    }
  }

  const pending = latest?.status === "pending_approval";
  return (
    <>
      <div className="admin-form-row" data-testid="amusement-merchant-change-form">
        <label>改正所属商户的游乐项目<select data-testid="amusement-merchant-change-project" aria-label="改正所属商户的游乐项目" value={projectId} onChange={(event) => void load(event.target.value)}>
          <option value="">请选择游乐项目</option>
          {projects.map((row) => <option key={row.id} value={row.id}>{row.projectName ?? row.id}</option>)}
        </select></label>
        <label>新所属游乐商户<select data-testid="amusement-merchant-change-merchant" aria-label="新所属游乐商户" value={merchantId} onChange={(event) => setMerchantId(event.target.value)}>
          <option value="">请选择新所属游乐商户</option>
          {merchants.map((row) => <option key={row.id} value={row.id}>{row.merchantName ?? row.id}</option>)}
        </select></label>
        <label>理由（必填）<input data-testid="amusement-merchant-change-reason" aria-label="改正所属商户理由" value={reason} onChange={(event) => setReason(event.target.value)} /></label>
        <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} disabled={busy || pending} data-testid="amusement-merchant-change-submit"
          onClick={() => void submit()}>{isMaster ? "提交即生效" : "提交审批"}</PermissionButton>
        {pending && (latest?.requestedBy === userId || isMaster) ? <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} disabled={busy}
          data-testid="amusement-merchant-change-withdraw" onClick={() => void withdraw()}>撤回申请</PermissionButton> : null}
      </div>
      <div className="admin-generic-evidence" data-testid="amusement-merchant-change-hint">批准生效后，原引用的内部结算价清掉，须按新商户在上方重新引用；只影响生效后新发生的核销与结算。</div>
      {latest && (pending || latest.status === "rejected" || latest.status === "withdrawn") ? (
        <div data-testid="amusement-merchant-change-status">
          {pending ? "待审批" : latest.status === "rejected" ? "已驳回" : "已撤回"}：{name(latest.fromMerchantId)}→{name(latest.toMerchantId)}，提交人 {latest.requestedByName ? `${latest.requestedByName}（${latest.requestedBy}）` : latest.requestedBy}，提交时间 {cnDate(latest.requestedAt)}
        </div>
      ) : null}
      {error ? <div className="admin-form-error" data-testid="amusement-merchant-change-error">{error}</div> : null}
    </>
  );
}
