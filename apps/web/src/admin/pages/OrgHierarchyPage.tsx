// 文件版本：V0.06
import React from "react";
import { AdminDataState } from "../components/AdminDataState";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { PermissionButton } from "../security/Can";
import { useAdminAction } from "../hooks/useAdminAction";
import { useAdminResource } from "../hooks/useAdminResource";
import type { AccessUserRow, AdminPageProps } from "../types";
import { cnDate } from "../components/RowDetailDrawer";
import { accountText, accountTextById } from "../format/ids";

// M087-A-01 / A-03（PGM-1.7.1「系统按组织层级自动补全从发起人到该最终审批人之间的全部直接上级节点」
// 「每个部门或业务线须预先设定其平行审批的最低起点层级」；PGM-1.10.1「HR 部门定每个人的层级/职位」）：
// 组织层级（直接上级）与平行审批线维护页。写入口与定岗同一门禁 access.role.assign。

type OrgSuperiorRow = { userId: string; superiorId?: string | null; lineCode?: string | null; updatedBy?: string | null; updatedAt?: string | null };
type ApprovalLineRow = { lineCode: string; lineName: string; minStartRank: number; entryUserId?: string | null; hrFinalApproverId?: string | null; status: string };
type PaymentFlowRow = { paymentType: string; paymentTypeLabel: string; lineCodes: string[] };

const MANAGE = ["access.role.assign"];
const MASTER_ID = "usr_master_authority";
// 第十八批 AM 段第 241 条 241-R8（第十八批裁决 66「每类必带财务、法务两线」）：付款确认固定带的两线，流程表只设这两线之外的线。
const FIXED_PAYMENT_LINES = ["finance_review", "legal_review"];

const TEXT = {
  title: "组织层级与审批线",
  description: "维护每名员工的直接上级（审批链按此逐级补全）与各部门/业务线的平行审批最低起点层级。员工必须设置直接上级，不得是本人、不得成环。商户老板、外部账号和最高权限不设上级。",
  loadFailed: "组织层级读取失败",
  actionFailed: "组织层级操作失败",
  hierarchy: "直接上级",
  lines: "平行审批线",
  user: "员工账号",
  superior: "直接上级账号（必填）",
  lineCode: "所属审批线（可空）",
  setSuperior: "保存直接上级",
  lineCodeInput: "审批线编码",
  lineName: "审批线名称",
  minStartRank: "最低起点层级（1-30）",
  entryUser: "起点人账号（可空）",
  status: "状态",
  hrApprover: "部门人力会签负责人（可空）",
  saveLine: "保存审批线",
  noHierarchy: "尚未维护任何直接上级",
  noLines: "尚未配置平行审批线",
  updatedAt: "更新时间",
  updatedBy: "更新人",
  flows: "付款确认流程",
  flowsHint: "付款确认每个支付类型固定带财务、法务两线；可在此为某类另设必带的在用审批线（发起人还可按单另加其他线）。改动只影响以后发起的付款确认。",
  noFlowLines: "无（只带财务、法务两线）",
  saveFlow: "保存付款确认流程",
};

// 能当上级、起点人、会签负责人的：员工与商户老板、主理人（BSM:1465「由老板直接管理的员工」）；最高权限另列一项。
const canLead = (row: AccessUserRow) => row.id !== MASTER_ID && row.accountType !== "outsourced_vendor" && row.accountType !== "dealer";

function nextKey(prefix: string) {
  return `${prefix}-${Date.now()}`;
}

function zhStatus(status?: string | null) {
  return status === "inactive" ? "停用" : "启用";
}

function makeResult(action: string, request: Record<string, unknown>, result: unknown) {
  if (action === "payment_confirmation_flow_saved") {
    const label = result && typeof result === "object" && "paymentTypeLabel" in result ? String((result as { paymentTypeLabel?: unknown }).paymentTypeLabel ?? "") : "";
    const extra = Array.isArray(request.lineCodes) ? request.lineCodes.length : 0;
    return `已保存付款确认流程「${label || String(request.paymentType ?? "")}」：${extra ? `财务、法务两线之外另需 ${extra} 条线` : "只带财务、法务两线"}`;
  }
  const line = result && typeof result === "object" && "lineCode" in result ? String((result as { lineCode?: unknown }).lineCode ?? "") : String(request.lineCode ?? "");
  return `已保存平行审批线 ${line}（最低起点层级 ${String(request.minStartRank ?? "")}）`;
}

export function OrgHierarchyPage({ api, setActionResult, setGlobalError, effectivePermissions }: AdminPageProps) {
  const [rows, setRows] = React.useState<OrgSuperiorRow[]>([]);
  const [lines, setLines] = React.useState<ApprovalLineRow[]>([]);
  const [accounts, setAccounts] = React.useState<AccessUserRow[]>([]);
  const [users, setUsers] = React.useState<AccessUserRow[]>([]);
  const [superiorForm, setSuperiorForm] = React.useState({ userId: "", superiorId: "", lineCode: "", operatorNote: "" });
  const [lineForm, setLineForm] = React.useState({ lineCode: "", lineName: "", minStartRank: "1", entryUserId: "", hrFinalApproverId: "", status: "active" });
  const [flows, setFlows] = React.useState<PaymentFlowRow[]>([]);
  const [flowForm, setFlowForm] = React.useState<{ paymentType: string; lineCodes: string[] }>({ paymentType: "", lineCodes: [] });

  const { loading, error, reload } = useAdminResource(
    async () => {
      const [hierarchy, approvalLines, userRows, flowRows] = await Promise.all([
        api.get<OrgSuperiorRow[]>("/api/v1/access/org-hierarchy?limit=500"),
        api.get<ApprovalLineRow[]>("/api/v1/access/approval-lines"),
        api.get<AccessUserRow[]>("/api/v1/access/users"),
        api.get<PaymentFlowRow[]>("/api/v1/access/payment-confirmation-flows"),
      ]);
      setRows(hierarchy ?? []);
      setLines(approvalLines ?? []);
      setFlows(flowRows ?? []);
      setAccounts(userRows ?? []);
      const employees = (userRows ?? []).filter((user) => canLead(user) && !user.merchantOwnerSource);
      setUsers(employees);
      setSuperiorForm((current) => employees.some((user) => user.id === current.userId) ? current
        : { userId: employees[0]?.id ?? "", superiorId: "", lineCode: "", operatorNote: "" });
    },
    { onError: setGlobalError, fallbackMessage: TEXT.loadFailed, onStart: () => setGlobalError(null) },
  );

  const who = (id?: string | null) => (id ? accountTextById(accounts, id) : "-");
  // 正在用的人不在候选里（如已停用）时原样留着，免得一保存就被清掉。
  const personOptions = (current = "", exclude = "") => (
    <>
      {accounts.filter((row) => canLead(row) && row.id !== exclude).map((row) => <option key={row.id} value={row.id}>{accountText(row)}</option>)}
      <option value={MASTER_ID}>{who(MASTER_ID)}</option>
      {current && current !== MASTER_ID && !accounts.some((row) => row.id === current && canLead(row)) ? <option value={current}>{who(current)}</option> : null}
    </>
  );

  const { busyAction, formError, setFormError, runAction } = useAdminAction({
    reload,
    setGlobalError,
    setActionResult,
    makeResult: (action, request, result) => action === "org_superior_set"
      ? `已把 ${who(String(request.userId))} 的直接上级设为 ${who(String(request.superiorId))}`
      : makeResult(action, request, result),
    fallbackMessage: TEXT.actionFailed,
  });

  async function saveSuperior() {
    const userId = superiorForm.userId.trim();
    if (!userId) {
      setFormError("请选择员工账号");
      return;
    }
    if (!superiorForm.superiorId.trim()) {
      setFormError("请选择直接上级");
      return;
    }
    if (superiorForm.superiorId.trim() === userId) {
      setFormError("直接上级不能是本人");
      return;
    }
    const request = {
      idempotencyKey: nextKey("org-superior"),
      userId,
      superiorId: superiorForm.superiorId.trim(),
      lineCode: superiorForm.lineCode.trim() || null,
      operatorNote: superiorForm.operatorNote.trim() || "后台维护直接上级",
    };
    await runAction("org_superior_set", request, () => api.put(`/api/v1/access/org-hierarchy/${encodeURIComponent(userId)}`, {
      idempotencyKey: request.idempotencyKey, superiorId: request.superiorId, lineCode: request.lineCode, operatorNote: request.operatorNote,
    }));
  }

  async function saveLine() {
    const code = lineForm.lineCode.trim();
    const rank = Number(lineForm.minStartRank);
    if (!code || !lineForm.lineName.trim()) {
      setFormError("请填写审批线编码与名称");
      return;
    }
    if (!Number.isInteger(rank) || rank < 1 || rank > 30) {
      setFormError("最低起点层级须为 1 到 30 的整数");
      return;
    }
    const request = {
      idempotencyKey: nextKey("approval-line"),
      lineCode: code,
      lineName: lineForm.lineName.trim(),
      minStartRank: rank,
      entryUserId: lineForm.entryUserId.trim() || null,
      hrFinalApproverId: lineForm.hrFinalApproverId.trim() || null,
      status: lineForm.status,
    };
    await runAction("approval_line_saved", request, () => api.put(`/api/v1/access/approval-lines/${encodeURIComponent(code)}`, {
      idempotencyKey: request.idempotencyKey, lineName: request.lineName, minStartRank: request.minStartRank,
      entryUserId: request.entryUserId, hrFinalApproverId: request.hrFinalApproverId, status: request.status,
    }));
  }

  async function saveFlow() {
    if (!flowForm.paymentType) {
      setFormError("请选择支付类型");
      return;
    }
    const request = { idempotencyKey: nextKey("payment-flow"), paymentType: flowForm.paymentType, lineCodes: flowForm.lineCodes };
    await runAction("payment_confirmation_flow_saved", request, () => api.put(`/api/v1/access/payment-confirmation-flows/${encodeURIComponent(request.paymentType)}`, {
      idempotencyKey: request.idempotencyKey, lineCodes: request.lineCodes,
    }));
  }

  const lineName = (code: string) => lines.find((line) => line.lineCode === code)?.lineName ?? code;
  const extraLines = lines.filter((line) => line.status === "active" && !FIXED_PAYMENT_LINES.includes(line.lineCode));

  function toggleFlowLine(code: string) {
    setFlowForm({ ...flowForm, lineCodes: flowForm.lineCodes.includes(code) ? flowForm.lineCodes.filter((item) => item !== code) : [...flowForm.lineCodes, code] });
  }

  function selectLine(row: ApprovalLineRow) {
    setLineForm({ lineCode: row.lineCode, lineName: row.lineName, minStartRank: String(row.minStartRank), entryUserId: row.entryUserId ?? "", hrFinalApproverId: row.hrFinalApproverId ?? "", status: row.status });
  }

  return (
    <section data-testid="org-hierarchy-page">
      <AdminPageHeader title={TEXT.title} description={TEXT.description} />
      <AdminDataState loading={loading} error={error} empty={false} onRetry={reload}>
        <h3>{TEXT.hierarchy}</h3>
        {rows.length === 0 ? <div className="admin-muted-action" data-testid="org-hierarchy-empty">{TEXT.noHierarchy}</div> : (
          <div className="admin-table-scroll">
            <table className="admin-table" data-testid="org-hierarchy-table">
              <thead><tr><th>{TEXT.user}</th><th>{TEXT.hierarchy}</th><th>审批线</th><th>{TEXT.updatedBy}</th><th>{TEXT.updatedAt}</th></tr></thead>
              <tbody>{rows.map((row) => (
                <tr key={row.userId} data-testid={`org-hierarchy-row-${row.userId}`}>
                  <td>{who(row.userId)}</td><td>{who(row.superiorId)}</td><td>{row.lineCode ?? "-"}</td><td>{who(row.updatedBy)}</td><td>{row.updatedAt ? cnDate(row.updatedAt) : "-"}</td>
                </tr>
              ))}</tbody>
            </table>
          </div>
        )}
        <div className="admin-inline-form" data-testid="org-hierarchy-form">
          <select aria-label={TEXT.user} data-testid="org-hierarchy-user" value={superiorForm.userId} onChange={(event) => setSuperiorForm({ userId: event.target.value, superiorId: "", lineCode: "", operatorNote: "" })}>
            {users.map((user) => <option key={user.id} value={user.id}>{accountText(user)}</option>)}
          </select>
          <select required aria-label={TEXT.superior} data-testid="org-hierarchy-superior" value={superiorForm.superiorId} onChange={(event) => setSuperiorForm({ ...superiorForm, superiorId: event.target.value })}>
            <option value="">{TEXT.superior}</option>
            {personOptions(superiorForm.superiorId, superiorForm.userId)}
          </select>
          <input aria-label={TEXT.lineCode} data-testid="org-hierarchy-line" placeholder={TEXT.lineCode} value={superiorForm.lineCode} onChange={(event) => setSuperiorForm({ ...superiorForm, lineCode: event.target.value })} />
          <input aria-label="操作备注" placeholder="操作备注" value={superiorForm.operatorNote} onChange={(event) => setSuperiorForm({ ...superiorForm, operatorNote: event.target.value })} />
          <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} disabled={busyAction !== ""} data-testid="org-hierarchy-save" onClick={() => void saveSuperior()}>{TEXT.setSuperior}</PermissionButton>
        </div>

        <h3>{TEXT.lines}</h3>
        <p>人事事项按员工所属部门的配置自动确定人力会签负责人；未配置、权限或范围不符时保持待处理，补齐后重新生成审批链。</p>
        {lines.length === 0 ? <div className="admin-muted-action" data-testid="approval-lines-empty">{TEXT.noLines}</div> : (
          <div className="admin-table-scroll">
            <table className="admin-table" data-testid="approval-lines-table">
              <thead><tr><th>{TEXT.lineCodeInput}</th><th>{TEXT.lineName}</th><th>{TEXT.minStartRank}</th><th>{TEXT.entryUser}</th><th>{TEXT.hrApprover}</th><th>{TEXT.status}</th><th></th></tr></thead>
              <tbody>{lines.map((row) => (
                <tr key={row.lineCode} data-testid={`approval-line-row-${row.lineCode}`}>
                  <td>{row.lineCode}</td><td>{row.lineName}</td><td>{row.minStartRank}</td><td>{who(row.entryUserId)}</td><td>{row.hrFinalApproverId ? who(row.hrFinalApproverId) : "待配置"}</td><td>{zhStatus(row.status)}</td>
                  <td><button type="button" data-testid={`approval-line-select-${row.lineCode}`} onClick={() => selectLine(row)}>编辑</button></td>
                </tr>
              ))}</tbody>
            </table>
          </div>
        )}
        <div className="admin-inline-form" data-testid="approval-line-form">
          <input aria-label={TEXT.lineCodeInput} data-testid="approval-line-code" placeholder={TEXT.lineCodeInput} value={lineForm.lineCode} onChange={(event) => setLineForm({ ...lineForm, lineCode: event.target.value })} />
          <input aria-label={TEXT.lineName} data-testid="approval-line-name" placeholder={TEXT.lineName} value={lineForm.lineName} onChange={(event) => setLineForm({ ...lineForm, lineName: event.target.value })} />
          <input aria-label={TEXT.minStartRank} data-testid="approval-line-rank" type="number" min="1" max="30" value={lineForm.minStartRank} onChange={(event) => setLineForm({ ...lineForm, minStartRank: event.target.value })} />
          <select aria-label={TEXT.entryUser} data-testid="approval-line-entry" value={lineForm.entryUserId} onChange={(event) => setLineForm({ ...lineForm, entryUserId: event.target.value })}>
            <option value="">{TEXT.entryUser}</option>
            {personOptions(lineForm.entryUserId)}
          </select>
          <select aria-label={TEXT.hrApprover} data-testid="approval-line-hr" value={lineForm.hrFinalApproverId} onChange={(event) => setLineForm({ ...lineForm, hrFinalApproverId: event.target.value })}>
            <option value="">{TEXT.hrApprover}</option>
            {personOptions(lineForm.hrFinalApproverId)}
          </select>
          <select aria-label={TEXT.status} data-testid="approval-line-status" value={lineForm.status} onChange={(event) => setLineForm({ ...lineForm, status: event.target.value })}><option value="active">启用</option><option value="inactive">停用</option></select>
          <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} disabled={busyAction !== ""} data-testid="approval-line-save" onClick={() => void saveLine()}>{TEXT.saveLine}</PermissionButton>
        </div>

        <h3>{TEXT.flows}</h3>
        <p>{TEXT.flowsHint}</p>
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="payment-flows-table">
            <thead><tr><th>支付类型</th><th>两线之外必带的审批线</th><th></th></tr></thead>
            <tbody>{flows.map((row) => (
              <tr key={row.paymentType} data-testid={`payment-flow-row-${row.paymentType}`}>
                <td>{row.paymentTypeLabel}</td><td>{row.lineCodes.length ? row.lineCodes.map(lineName).join("、") : TEXT.noFlowLines}</td>
                <td><button type="button" data-testid={`payment-flow-select-${row.paymentType}`} onClick={() => setFlowForm({ paymentType: row.paymentType, lineCodes: row.lineCodes })}>编辑</button></td>
              </tr>
            ))}</tbody>
          </table>
        </div>
        <div className="admin-inline-form" data-testid="payment-flow-form">
          <select aria-label="支付类型" data-testid="payment-flow-type" value={flowForm.paymentType}
            onChange={(event) => setFlowForm({ paymentType: event.target.value, lineCodes: flows.find((row) => row.paymentType === event.target.value)?.lineCodes ?? [] })}>
            <option value="">请选择支付类型</option>
            {flows.map((row) => <option key={row.paymentType} value={row.paymentType}>{row.paymentTypeLabel}</option>)}
          </select>
          {extraLines.map((line) => (
            <label key={line.lineCode}><input type="checkbox" data-testid={`payment-flow-line-${line.lineCode}`} checked={flowForm.lineCodes.includes(line.lineCode)}
              onChange={() => toggleFlowLine(line.lineCode)} />{line.lineName}</label>
          ))}
          <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} disabled={busyAction !== ""} data-testid="payment-flow-save" onClick={() => void saveFlow()}>{TEXT.saveFlow}</PermissionButton>
        </div>
        {formError ? <div data-testid="org-hierarchy-error" className="admin-inline-error">{formError}</div> : null}
      </AdminDataState>
    </section>
  );
}
