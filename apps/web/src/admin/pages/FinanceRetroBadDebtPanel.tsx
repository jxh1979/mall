// 文件版本：V0.01
import React from "react";
import type { AdminPageProps, FinanceLedgerRow } from "../types";
import { HighRiskConfirm } from "../components/HighRiskConfirm";

// 第十八批 DH 段第 395 条 EC-R10 八（2026-12-03 EC-Q5a-1「只有卡座提成追溯扣回转成的员工应收出这个按钮」、EC-Q5a-4「理由必填，附件可选」、
// EC-Q5a-5「可以填金额」、EC-Q5a-6「最高权限能撤」）：离职员工提成追收（staff_retro_recovery）的转坏账弹框与转坏账记录表。
// 后端沿链取现行行；链上没有现行行等情形照后端原文显示。
export type RetroBadDebt = {
  id: string; amountCent: number; reason: string; evidenceAttachmentIds?: string[];
  confirmedByName?: string; confirmedAt?: string; revokedByName?: string | null; revokedAt?: string | null;
};

type Props = Pick<AdminPageProps, "api" | "effectivePermissions" | "setActionResult"> & {
  row: FinanceLedgerRow; open: boolean; isMaster: boolean; onClose: () => void; onChanged: () => void;
};

const MANAGE = "finance.ar_ap.manage";
const money = (cent?: number | null) => ((cent ?? 0) / 100).toFixed(2);
const when = (at?: string | null) => (at ? new Date(at).toLocaleString("zh-CN", { hour12: false }) : "—");

export function FinanceRetroBadDebtPanel({ api, effectivePermissions, setActionResult, row, open, isMaster, onClose, onChanged }: Props) {
  const base = `/api/v1/finance/ar-ap-items/${row.id}/bad-debts`;
  const [records, setRecords] = React.useState<RetroBadDebt[]>([]);
  const [amount, setAmount] = React.useState(money(row.unpaidAmountCent));
  const [reason, setReason] = React.useState("");
  const [files, setFiles] = React.useState<File[]>([]);
  const [error, setError] = React.useState("");
  const [busy, setBusy] = React.useState(false);

  const load = React.useCallback(() => {
    api.get<RetroBadDebt[]>(base).then((rows) => setRecords(Array.isArray(rows) ? rows : []))
      .catch((loadError) => setError(loadError instanceof Error ? loadError.message : "转坏账记录读取失败"));
  }, [api, base]);
  React.useEffect(load, [load]);

  async function submit() {
    setBusy(true);
    setError("");
    try {
      const ids: string[] = [];
      for (const file of files) {
        if (!api.postForm) throw new Error("当前环境不能上传附件");
        const form = new FormData();
        form.append("file", file);
        form.append("business_type", "settlement_config_retro_application");
        ids.push((await api.postForm<{ id: string }>("/api/v1/evidence/attachments/upload", form)).id);
      }
      const result = await api.post(base, { amountCent: Math.round(Number(amount) * 100), reason: reason.trim(), evidenceAttachmentIds: ids });
      setActionResult({ action: "ledger_bad_debt", status: "succeeded", ledgerItemId: row.id, result });
      onClose();
      load();
      onChanged();
    } catch (actionError) {
      const message = actionError instanceof Error ? actionError.message : "转坏账失败";
      setError(message);
      setActionResult({ action: "ledger_bad_debt", status: "failed", message });
    } finally {
      setBusy(false);
    }
  }

  async function revoke(id: string) {
    setError("");
    try {
      const result = await api.post(`${base}/${id}/revoke`, {});
      setActionResult({ action: "ledger_bad_debt_revoked", status: "succeeded", ledgerItemId: row.id, result });
      load();
      onChanged();
    } catch (actionError) {
      const message = actionError instanceof Error ? actionError.message : "撤销转坏账失败";
      setError(message);
      setActionResult({ action: "ledger_bad_debt_revoked", status: "failed", message });
    }
  }

  const valid = reason.trim() !== "" && Number(amount) > 0;
  return (
    <div data-testid="finance-bad-debt-panel">
      {open ? (
        <div role="dialog" aria-label="转坏账" data-testid="finance-bad-debt-dialog" className="admin-form-row">
          <label>转坏账金额（元）<input data-testid="finance-bad-debt-amount" type="number" min={0} step="0.01" value={amount} onChange={(event) => setAmount(event.target.value)} /></label>
          <label>理由（必填）<input data-testid="finance-bad-debt-reason" value={reason} onChange={(event) => setReason(event.target.value)} /></label>
          <label>附件（可选）<input data-testid="finance-bad-debt-files" type="file" multiple onChange={(event) => setFiles(Array.from(event.target.files ?? []))} /></label>
          <HighRiskConfirm
            label="确认转坏账"
            impact="确认这笔钱收不回：应收按此额冲减、其余继续追；原单酒吧人工在本月加回。"
            disabled={busy || !valid}
            onConfirm={() => void submit()}
            permissionsState={effectivePermissions}
            permissions={[MANAGE]}
            data-testid="finance-bad-debt-submit"
          />
          <button type="button" onClick={onClose}>取消</button>
        </div>
      ) : null}
      {error ? <div className="admin-inline-error" data-testid="finance-bad-debt-error">{error}</div> : null}
      <table className="admin-table" data-testid="finance-bad-debt-records">
        <caption>转坏账记录</caption>
        <thead><tr><th>金额（元）</th><th>理由</th><th>附件</th><th>转坏账人与时间</th><th>撤销人与时间</th><th>操作</th></tr></thead>
        <tbody>{records.map((record) => (
          <tr key={record.id} data-testid={`finance-bad-debt-record-${record.id}`}>
            <td className="admin-num">{money(record.amountCent)}</td>
            <td>{record.reason}</td>
            <td>{record.evidenceAttachmentIds?.length ? `${record.evidenceAttachmentIds.length} 份` : "—"}</td>
            <td>{record.confirmedByName ?? "—"} {when(record.confirmedAt)}</td>
            <td>{record.revokedAt ? `${record.revokedByName ?? "—"} ${when(record.revokedAt)}` : "—"}</td>
            <td>{!record.revokedAt && isMaster ? (
              <HighRiskConfirm label="撤销转坏账" impact="撤销后应收恢复待收款，原单酒吧人工在本月减回。" onConfirm={() => void revoke(record.id)}
                permissionsState={effectivePermissions} permissions={[MANAGE]} data-testid={`finance-bad-debt-revoke-${record.id}`} />
            ) : null}</td>
          </tr>
        ))}</tbody>
      </table>
    </div>
  );
}
