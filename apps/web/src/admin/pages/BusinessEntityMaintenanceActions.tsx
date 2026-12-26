// 文件版本：V0.02
import React from "react";
import type { AccessUserRow, AdminApiClient, AdminPageProps, BusinessEntityRow } from "../types";
import { FormModal } from "../components/FormModal";
import { RowActions } from "../components/RowActions";
import { PermissionButton } from "../security/Can";
import { accountText } from "../format/ids";
import { isPlatformOwnCompany } from "./platformOwnCompany";

// 第 775 条 775-R4（PGM:353「管理商户、运营主体、联系人、合作方式和业务范围。」；ENUM:238「暂停与列入黑名单由运营部门决定」；规矩 101）：经营主体行的改资料、改状态。
// 改状态只给对方公司；暂停、黑名单只要运营审核线同意，其余目标状态由直接上级批，最高权限本人提交即生效（规矩 3）；待审批时写在等谁，申请人本人或最高权限可撤回（规矩 48）。
export type EntityStatusRequestRow = {
  id: string; businessEntityId: string; toStatus: string; status: string; requestedBy: string;
  pendingApproverId?: string | null; pendingApproverName?: string | null;
};
type ShopsInUse = { inUse: boolean; shops: string };
const MANAGE = ["entity.binding.manage"];
const PROFILE_FIELDS = [["entityName", "主体名称"], ["unifiedSocialCreditCode", "统一社会信用代码"], ["legalRepresentative", "法定代表人"], ["bankAccountRef", "银行账户"]] as const;

type Props = Pick<AdminPageProps, "effectivePermissions" | "user"> & {
  api: AdminApiClient; entity: BusinessEntityRow; request?: EntityStatusRequestRow; statusLabels: Record<string, string>;
  onDone: (action: string, result: unknown) => void;
};

export function BusinessEntityMaintenanceActions({ api, effectivePermissions, user, entity, request, statusLabels, onDone }: Props) {
  const [form, setForm] = React.useState<"profile" | "status" | null>(null);
  const [values, setValues] = React.useState<Record<string, string>>({});
  const [reason, setReason] = React.useState("");
  const [toStatus, setToStatus] = React.useState("");
  const [approver, setApprover] = React.useState("");
  const [users, setUsers] = React.useState<AccessUserRow[]>([]);
  const [shops, setShops] = React.useState<ShopsInUse | null>(null);
  const [busy, setBusy] = React.useState(false);
  const [error, setError] = React.useState("");
  const isMaster = user.id === "usr_master_authority";
  const path = `/api/v1/platform/business-entities/${encodeURIComponent(entity.id)}`;
  const operationOnly = toStatus === "suspended" || toStatus === "blacklisted";
  // 规矩 36：事先知道必被拒的，提交按钮变灰并写原因。
  const inUseBlocked = toStatus === "terminated" && Boolean(shops?.inUse);
  const blocked = inUseBlocked ? `名下还有在营的店，不能终止：${shops?.shops}`
    : operationOnly && !isMaster && !approver ? `改成${statusLabels[toStatus]}须由运营部门同意，请选运营审核线的审批人` : "";

  function open(kind: "profile" | "status") {
    setForm(kind);
    setValues(Object.fromEntries(PROFILE_FIELDS.map(([key]) => [key, entity[key] ?? ""])));
    setReason("");
    setToStatus("");
    setApprover("");
    setShops(null);
    setError("");
    if (kind === "profile") return;
    api.get<ShopsInUse>(`${path}/shops-in-use`).then(setShops).catch((e: unknown) => setError(e instanceof Error ? e.message : "名下在营店读取失败"));
    api.get<AccessUserRow[]>("/api/v1/access/users").then((rows) => setUsers(rows ?? [])).catch(() => setUsers([]));
  }

  async function run(action: string, work: () => Promise<unknown>) {
    setBusy(true);
    setError("");
    try {
      const result = await work();
      setForm(null);
      onDone(action, result);
    } catch (e) {
      setError(e instanceof Error ? e.message : "操作失败，请稍后重试。");
    } finally {
      setBusy(false);
    }
  }

  return (
    <>
      {request ? (
        <span data-testid={`business-entity-pending-${entity.id}`}>申请改为{statusLabels[request.toStatus]}，待{request.pendingApproverId ? accountText({ id: request.pendingApproverId, username: request.pendingApproverId, staffName: request.pendingApproverName }) : "—"}审批
          {request.requestedBy === user.id || isMaster ? <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} disabled={busy}
            data-testid={`business-entity-withdraw-${entity.id}`} onClick={() => void run("business_entity_status_withdrawn", () =>
              api.post(`/api/v1/platform/business-entities/status-requests/${encodeURIComponent(request.id)}/withdraw`, {}))}>撤回</PermissionButton> : null}
          {error && !form ? <span className="admin-inline-error" data-testid={`business-entity-withdraw-error-${entity.id}`}>{error}</span> : null}</span>
      ) : null}
      <RowActions permissionsState={effectivePermissions} testId={`business-entity-actions-${entity.id}`} actions={[
        { key: "profile", label: "改资料", permissions: MANAGE, onClick: () => open("profile"), testId: `business-entity-edit-${entity.id}` },
        ...(entity.entityRole === "management_company" && !isPlatformOwnCompany(entity) ? [{ key: "status", label: "改状态", permissions: MANAGE,
          disabled: Boolean(request), disabledHint: "已有待审批的改状态申请", onClick: () => open("status"), testId: `business-entity-status-${entity.id}` }] : []),
      ]} />
      <FormModal open={form === "profile"} title={`改资料 · ${entity.entityName ?? ""}`} testId="business-entity-profile" submitTestId="business-entity-profile-submit"
        submitLabel="保存" submitting={busy} error={error} onClose={() => setForm(null)}
        validate={() => !values.entityName?.trim() ? "主体名称不能为空。" : !reason.trim() ? "请填写理由。" : null}
        onSubmit={() => void run("business_entity_updated", () => api.put(path, { idempotencyKey: `business-entity-update-${entity.id}-${Date.now()}`, reason, ...values }))}>
        {PROFILE_FIELDS.map(([key, label]) => <label key={key}>{label}<input data-testid={`business-entity-profile-${key}`} value={values[key] ?? ""}
          onChange={(e) => setValues((v) => ({ ...v, [key]: e.target.value }))} /></label>)}
        <label>理由<input data-testid="business-entity-profile-reason" value={reason} onChange={(e) => setReason(e.target.value)} /></label>
      </FormModal>
      <FormModal open={form === "status"} title={`改状态 · ${entity.entityName ?? ""}`} testId="business-entity-status" submitTestId="business-entity-status-submit"
        submitLabel={isMaster ? "确认改状态" : "提交审批"} submitting={busy} submitDisabled={Boolean(blocked)} error={error} onClose={() => setForm(null)}
        validate={() => !toStatus ? "请选择改成什么状态。" : !reason.trim() ? "请填写理由。" : null}
        onSubmit={() => void run("business_entity_status_requested", () => api.post(`${path}/status-requests`, {
          idempotencyKey: `business-entity-status-${entity.id}-${Date.now()}`, toStatus, reason, ...(operationOnly && approver ? { finalApproverId: approver } : {}) }))}>
        <label>改成<select data-testid="business-entity-status-to" value={toStatus} onChange={(e) => setToStatus(e.target.value)}><option value="">请选择状态</option>
          {["pending_admission", "active", "suspended", "terminated", "blacklisted"].filter((code) => code !== entity.status)
            .map((code) => <option key={code} value={code}>{statusLabels[code]}</option>)}</select></label>
        {operationOnly && !isMaster ? <label>运营审核线审批人<select data-testid="business-entity-status-approver" value={approver} onChange={(e) => setApprover(e.target.value)}>
          <option value="">请选择</option>{users.filter((row) => row.id !== user.id).map((row) => <option key={row.id} value={row.id}>{accountText(row)}</option>)}</select></label> : null}
        <label>理由<input data-testid="business-entity-status-reason" value={reason} onChange={(e) => setReason(e.target.value)} /></label>
        {toStatus && toStatus !== "active" && shops && !inUseBlocked ? <p data-testid="business-entity-status-impact">{shops.inUse ? `名下在营店：${shops.shops}；这些店照常营业，` : "名下没有在营店；"}这家公司不能再用于新签约、新绑定</p> : null}
        {blocked ? <p className="admin-inline-error" data-testid="business-entity-status-blocked">{blocked}</p> : null}
      </FormModal>
    </>
  );
}
