// 文件版本：V0.02
import React from "react";
import type { AdminPageProps } from "../../types";
import { PermissionButton, useCan } from "../../security/Can";
import { cnDate } from "../../components/RowDetailDrawer";
import { RETRO_INCENTIVE_STATUS_LABELS, retroYuan } from "../../i18n/retroLabels";
import type { RetroIncentivePrefill } from "./RetroApplicationForm";

// 第十八批 DH 段第 395 条 E1-RF5 二、E1-RF6 二（追-79「试算会超池就不让提，先走短期激励审批」；2026-12-02「给追溯开一种激励审批：申请人填理由、
// 列出多少张要贴多少，有平台审批权限的人批了，这份追溯才能提」）：追溯激励的提交、列表与批准驳回；提交人本人不见批准驳回（最高权限除外）。
// 第十八批 EN 段第 713 条（规矩 48 送审没批的能撤回）：待审的由提交人本人或最高权限撤回。
const BASE = "/api/v1/settlement/config/retro-incentive-applications";
const MANAGE = ["settlement.config.manage"];
const APPROVE = ["settlement.bill.special_approve"];

type Incentive = {
  id: string; feeLabel: string; versionLabel: string; retroFrom: string; retroTo: string; reason: string; ticketCount: number;
  subsidyCent: number; status: string; submittedBy: string;
};

type Props = Pick<AdminPageProps, "api" | "effectivePermissions"> & { userId: string; isMaster: boolean; prefill: RetroIncentivePrefill | null };

export function RetroIncentivePanel({ api, effectivePermissions, userId, isMaster, prefill }: Props) {
  const [rows, setRows] = React.useState<Incentive[]>([]);
  const [reason, setReason] = React.useState("");
  const [error, setError] = React.useState("");
  const [busy, setBusy] = React.useState(false);
  const canApprove = useCan(effectivePermissions, APPROVE);

  const load = React.useCallback(() => {
    api.get<Incentive[]>(BASE).then((data) => setRows(Array.isArray(data) ? data : []))
      .catch((e: unknown) => setError(e instanceof Error ? e.message : "追溯激励读取失败"));
  }, [api]);
  React.useEffect(load, [load]);

  async function run(work: () => Promise<unknown>) {
    setBusy(true);
    setError("");
    try { await work(); load(); } catch (e) { setError(e instanceof Error ? e.message : "操作失败"); } finally { setBusy(false); }
  }

  function submit() {
    if (!prefill) return;
    if (!reason.trim()) { setError("理由必填。"); return; }
    const { configType, configId, retroFrom, retroTo, projectIds } = prefill;
    void run(async () => { await api.post(BASE, { configType, configId, retroFrom, retroTo, projectIds, reason: reason.trim() }); setReason(""); });
  }

  return (
    <div data-testid="retro-incentive-panel">
      <h4>追溯激励（会让已卖通票超池的追溯，先批激励再提）</h4>
      {prefill ? (
        <div className="admin-form-row" data-testid="retro-incentive-form">
          <span>{prefill.label}；{cnDate(prefill.retroFrom)} 至 {prefill.retroTo ? cnDate(prefill.retroTo) : "生效起始日期前一日"}</span>
          <label>理由<input data-testid="retro-incentive-reason" value={reason} onChange={(e) => setReason(e.target.value)} /></label>
          <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid="retro-incentive-submit" disabled={busy}
            onClick={submit}>申请追溯激励</PermissionButton>
        </div>
      ) : null}
      {error ? <p className="admin-error" data-testid="retro-incentive-error">{error}</p> : null}
      <table className="admin-table" data-testid="retro-incentives">
        <thead><tr><th>费种</th><th>版本</th><th>起止日</th><th>票数</th><th>要贴多少</th><th>状态</th><th>操作</th></tr></thead>
        <tbody>{rows.map((r) => {
          const decidable = r.status === "pending" && canApprove && (isMaster || r.submittedBy !== userId);
          const withdrawable = r.status === "pending" && (isMaster || r.submittedBy === userId);
          return <tr key={r.id} data-testid={`retro-incentive-${r.id}`}>
            <td>{r.feeLabel}</td><td>{r.versionLabel}</td><td>{cnDate(r.retroFrom)} 至 {cnDate(r.retroTo)}</td><td>{r.ticketCount}</td>
            <td>{retroYuan(r.subsidyCent)}</td><td>{RETRO_INCENTIVE_STATUS_LABELS[r.status] ?? "其他状态"}</td>
            <td>{decidable ? <>
              <button type="button" data-testid={`retro-incentive-approve-${r.id}`} disabled={busy}
                onClick={() => void run(() => api.post(`${BASE}/${encodeURIComponent(r.id)}/approve`, {}))}>批准</button>
              <button type="button" data-testid={`retro-incentive-reject-${r.id}`} disabled={busy}
                onClick={() => void run(() => api.post(`${BASE}/${encodeURIComponent(r.id)}/reject`, {}))}>驳回</button>
            </> : null}
              {withdrawable ? <button type="button" data-testid={`retro-incentive-withdraw-${r.id}`} disabled={busy}
                onClick={() => void run(() => api.post(`${BASE}/${encodeURIComponent(r.id)}/withdraw`, {}))}>撤回</button> : null}
              {decidable || withdrawable ? null : "—"}</td>
          </tr>;
        })}</tbody>
      </table>
    </div>
  );
}
