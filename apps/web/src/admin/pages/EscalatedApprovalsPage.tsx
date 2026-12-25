// 文件版本：V0.01
import React from "react";
import { AdminDataState } from "../components/AdminDataState";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { CnDatePicker } from "../components/CnDatePicker";
import { cnDate } from "../components/RowDetailDrawer";
import { useAdminAction } from "../hooks/useAdminAction";
import { useAdminResource } from "../hooks/useAdminResource";
import { formatReviewValue } from "../i18n/reviewLabels";
import type { AdminPageProps } from "../types";

type Person = { userId: string; name: string };
// 后端 GET /api/v1/platform/escalated-approvals 的一行（客户端已 snake→camel）。
type EscalatedApproval = {
  id: string;
  actionType: string;
  objectId: string;
  summary: string;
  applicant?: Person | null;
  submittedAt: string;
  dueAt: string;
  originalApprovers: Person[];
  urgeRequired: boolean;
  canDecide: boolean;
  canReject: boolean;
  extraInput: "none" | "initial_password" | "valid_until" | "dealer_documents";
  pageLabel: string;
};

const BASE = "/api/v1/platform/escalated-approvals";
// 原办理方法批准时也要写明原因的几类，其余只有驳回要写；名单由后端用例 SingleStepApprovalTakeoverJdbcIntegrationTests#reasonOnApprove 逐类核。
const REASON_ON_APPROVE = ["ticketing.refund_approve", "ticketing.safety_exception_approve", "inventory.transfer_disposition.review",
  "bar.frozen_deposit.decide", "amusement.group_booking_approve", "amusement.reopen"];
const EMPTY_FORM = { urgedUserIds: [] as string[], urgeMethod: "", reason: "", initialPassword: "", validUntil: "", dealerDocumentsReviewed: false };

const person = (who: Person) => `${who.name}（${who.userId}）`;

function overdue(dueAt: string): string {
  const hours = Math.floor((Date.now() - Date.parse(dueAt)) / 3_600_000);
  if (hours < 0) return "未到期";
  return hours < 24 ? `${hours} 小时` : `${Math.floor(hours / 24)} 天 ${hours % 24} 小时`;
}

/**
 * ADM-GOV-011 超时待批（第十八批 GU 段 1182-R3，PGM:529「上一级可以在系统中选择「催办不成功，代批」，选择时须写明是用什么方式催办的」）：
 * 单步审批超时后升级给本人的单。上一级多半打不开原办理页面，在这里办；登录即可进，后端只列升级给当前账号的（最高权限看全部已超时的）。
 */
export function EscalatedApprovalsPage({ api, setActionResult, setGlobalError }: AdminPageProps) {
  const [rows, setRows] = React.useState<EscalatedApproval[]>([]);
  const [selectedId, setSelectedId] = React.useState("");
  const [form, setForm] = React.useState(EMPTY_FORM);
  const { loading, error, reload } = useAdminResource(
    async () => { setRows(await api.get<EscalatedApproval[]>(BASE)); },
    { onError: setGlobalError, fallbackMessage: "超时待批清单读取失败" });
  const { busyAction, formError, setFormError, runAction } = useAdminAction({
    reload, setGlobalError, setActionResult, fallbackMessage: "代批失败",
    makeResult: (action, request) => ({ action, ...request }),
  });

  function select(id: string) {
    setSelectedId(id);
    setForm(EMPTY_FORM);
    setFormError("");
  }

  async function decide(row: EscalatedApproval, decision: "approve" | "reject") {
    const ok = await runAction("escalated_approval_decide", { id: row.id, decision },
      () => api.post(`${BASE}/${encodeURIComponent(row.id)}/decision`, {
        decision, reason: form.reason.trim() || undefined,
        ...(row.urgeRequired ? { urgedUserIds: form.urgedUserIds, urgeMethod: form.urgeMethod.trim() } : {}),
        initialPassword: form.initialPassword || undefined, validUntil: form.validUntil || undefined,
        dealerDocumentsReviewed: form.dealerDocumentsReviewed || undefined,
      }));
    if (ok) select("");
  }

  const today = new Date(Date.now() + 8 * 3_600_000).toISOString().slice(0, 10); // 北京日期，日历默认翻到当月
  const selected = rows.find((row) => row.id === selectedId);
  const deposit = selected?.actionType === "bar.frozen_deposit.decide";
  const blocked = busyAction !== "" || (selected?.urgeRequired === true && (form.urgedUserIds.length === 0 || !form.urgeMethod.trim()));
  const noReason = !form.reason.trim();
  const reasonOnApprove = REASON_ON_APPROVE.includes(selected?.actionType ?? "");
  const missingExtra = { none: false, initial_password: !form.initialPassword, valid_until: !form.validUntil,
    dealer_documents: !form.dealerDocumentsReviewed }[selected?.extraInput ?? "none"];

  return (
    <section data-testid="escalated-approvals-page">
      <AdminPageHeader title="超时待批"
        description="原审批人超时没有处理、升级给您的单。请先催办原审批人，仍不处理的写明催办方式后代为批准或驳回；原审批人仍可在原页面办，谁先办完算谁的。" />
      <AdminDataState loading={loading} error={error} onRetry={reload}>
        {rows.length === 0 ? <div className="admin-state admin-empty" data-testid="escalated-approval-empty">没有超时待您代批的单</div> : (
          <div className="admin-table-scroll">
            <table className="admin-table" data-testid="escalated-approval-table">
              <thead><tr><th>审批类型</th><th>单据号</th><th>摘要</th><th>申请人</th><th>提交时间</th><th>到期时间</th><th>已超时</th><th>原审批人</th><th>操作</th></tr></thead>
              <tbody>
                {rows.map((row) => (
                  <tr key={row.id} data-testid={`escalated-approval-${row.id}`}>
                    <td>{formatReviewValue(row.actionType)}</td>
                    <td className="admin-id-cell">{row.objectId}</td>
                    <td>{row.summary}</td>
                    <td>{row.applicant ? person(row.applicant) : "—"}</td>
                    <td>{cnDate(row.submittedAt)}</td>
                    <td>{cnDate(row.dueAt)}</td>
                    <td>{overdue(row.dueAt)}</td>
                    <td>{row.originalApprovers.map(person).join("、") || "—"}</td>
                    <td>{row.canDecide
                      ? <button type="button" data-testid={`escalated-approval-open-${row.id}`} disabled={busyAction !== ""} onClick={() => select(row.id)}>
                        {row.urgeRequired ? "催办不成功，代批" : "办理"}</button>
                      : `请到「${row.pageLabel}」办理`}</td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
        {selected ? (
          <div data-testid="escalated-approval-form">
            <h3>{selected.urgeRequired ? "催办不成功，代批" : "办理"}：{formatReviewValue(selected.actionType)} {selected.objectId}</h3>
            <div className="admin-form-grid">
              {selected.urgeRequired ? (
                <>
                  <fieldset>
                    <legend>催过哪几位原审批人</legend>
                    {selected.originalApprovers.map((who) => (
                      <label key={who.userId}>
                        <input type="checkbox" data-testid={`escalated-approval-urged-${who.userId}`} checked={form.urgedUserIds.includes(who.userId)}
                          onChange={(event) => setForm({ ...form, urgedUserIds: event.target.checked
                            ? [...form.urgedUserIds, who.userId] : form.urgedUserIds.filter((id) => id !== who.userId) })} />
                        {person(who)}
                      </label>
                    ))}
                  </fieldset>
                  <label>催办方式（必填，如电话、内部通讯系统、微信）
                    <input data-testid="escalated-approval-urge-method" maxLength={200} value={form.urgeMethod}
                      onChange={(event) => setForm({ ...form, urgeMethod: event.target.value })} />
                  </label>
                </>
              ) : null}
              {selected.extraInput === "initial_password" ? (
                <label>初始密码（批准时必填）
                  <input type="password" autoComplete="new-password" data-testid="escalated-approval-initial-password" value={form.initialPassword}
                    onChange={(event) => setForm({ ...form, initialPassword: event.target.value })} />
                </label>
              ) : null}
              {selected.extraInput === "valid_until" ? (
                <label>预计毕业日期（批准时必填，按学信网《学籍在线验证报告》填写）
                  <CnDatePicker data-testid="escalated-approval-valid-until" aria-label="预计毕业日期" today={today} value={form.validUntil} onChange={(validUntil) => setForm({ ...form, validUntil })} />
                </label>
              ) : null}
              {selected.extraInput === "dealer_documents" ? (
                <label>
                  <input type="checkbox" data-testid="escalated-approval-dealer-documents" checked={form.dealerDocumentsReviewed}
                    onChange={(event) => setForm({ ...form, dealerDocumentsReviewed: event.target.checked })} />
                  企业资料、合同、开票资料、银行资料四项已核实通过（批准时必勾）
                </label>
              ) : null}
              <label>办理意见（{reasonOnApprove ? "必填" : "驳回须写明原因"}）
                <input data-testid="escalated-approval-reason" value={form.reason} onChange={(event) => setForm({ ...form, reason: event.target.value })} />
              </label>
            </div>
            {formError ? <div className="admin-inline-error" data-testid="escalated-approval-error">{formError}</div> : null}
            <div className="admin-form-row">
              <button type="button" data-testid="escalated-approval-approve" disabled={blocked || missingExtra || (reasonOnApprove && noReason)} onClick={() => void decide(selected, "approve")}>
                {deposit ? "原路退回" : "批准"}</button>
              {selected.canReject ? (
                <button type="button" data-testid="escalated-approval-reject" disabled={blocked || noReason} onClick={() => void decide(selected, "reject")}>
                  {deposit ? "没收" : "驳回"}</button>
              ) : null}
              <button type="button" data-testid="escalated-approval-cancel" disabled={busyAction !== ""} onClick={() => select("")}>取消</button>
            </div>
          </div>
        ) : null}
      </AdminDataState>
    </section>
  );
}
