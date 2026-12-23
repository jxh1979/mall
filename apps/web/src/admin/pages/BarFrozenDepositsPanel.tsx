// 文件版本：V0.01
import React from "react";
import type { AdminPageProps } from "../types";
import { HighRiskConfirm } from "../components/HighRiskConfirm";
import { hasPermissions } from "../security/PermissionGate";
import { CHANNELS } from "./FinanceRefundPanel";

// 第十八批 EI 段第 741 条 741-R5（操作员规矩：账单转坏账的，定金先冻结，由财务决定退还还是没收）：订单页列出本人可管综合体的冻结定金，
// 写明理由后原路退回或没收。转坏账的人与订台客人本人由后端拒绝。
type Row = {
  reservationId: string; barName?: string | null; tableName?: string | null; depositAmountCent?: number; depositChannel?: string | null;
  unpaidAmountCent?: number; badDebtConfirmedBy?: string;
};
type Props = Pick<AdminPageProps, "api" | "effectivePermissions" | "setActionResult" | "setGlobalError">;

const MANAGE = ["finance.ar_ap.manage"];
const PATH = "/api/v1/bar/frozen-deposits";
const yuan = (cent?: number) => `¥${((cent ?? 0) / 100).toFixed(2)}`;

export function BarFrozenDepositsPanel({ api, effectivePermissions, setActionResult, setGlobalError }: Props) {
  const [rows, setRows] = React.useState<Row[]>([]);
  const [reasons, setReasons] = React.useState<Record<string, string>>({});
  const [error, setError] = React.useState("");
  const [busy, setBusy] = React.useState(false);
  const visible = hasPermissions(effectivePermissions, MANAGE);

  const load = React.useCallback(async () => {
    try {
      setRows(await api.get<Row[]>(PATH));
    } catch (loadError) {
      setError(loadError instanceof Error ? loadError.message : "冻结定金读取失败");
    }
  }, [api]);
  React.useEffect(() => { if (visible) void load(); }, [visible, load]);
  if (!visible) return null;

  function requireReason(row: Row) {
    const filled = Boolean(reasons[row.reservationId]?.trim());
    setError(filled ? "" : "请先填写处理理由");
    return filled;
  }

  async function decide(row: Row, decision: "refund" | "forfeit") {
    setBusy(true);
    setError("");
    setGlobalError(null);
    try {
      await api.post(`${PATH}/${encodeURIComponent(row.reservationId)}/decision`, { decision, reason: reasons[row.reservationId]!.trim() });
      setActionResult({ action: "bar_frozen_deposit_decided", message: decision === "refund" ? "已批准原路退回，请到财务退款办理" : "定金已没收" });
      await load();
    } catch (decideError) {
      const message = decideError instanceof Error ? decideError.message : "定金处置失败";
      setError(message);
      setGlobalError(message);
      setActionResult({ action: "bar_frozen_deposit_decided", status: "failed", message });
    } finally {
      setBusy(false);
    }
  }

  return (
    <section data-testid="bar-frozen-deposits" style={{ minWidth: 0 }}>
      <h3>冻结的订台定金</h3>
      <p>账单转坏账后，订台定金先冻结，由财务决定退回还是没收；欠款账单不受影响。转坏账的人和订台客人本人不能处理。</p>
      {error ? <div className="admin-inline-error" role="alert" data-testid="bar-frozen-deposits-error">{error}</div> : null}
      <div className="admin-table-scroll">
        <table className="admin-table">
          <thead><tr><th>订台号</th><th>台位</th><th>定金</th><th>付款渠道</th><th>欠款</th><th>转坏账人</th><th>处理理由</th><th>操作</th></tr></thead>
          <tbody>{rows.length === 0 ? (
            <tr><td colSpan={8} className="admin-muted-action">暂无冻结的定金</td></tr>
          ) : rows.map((row) => {
            const table = [row.barName, row.tableName].filter(Boolean).join(" ") || "—";
            return (
              <tr key={row.reservationId} data-testid={`bar-frozen-deposit-row-${row.reservationId}`}>
                <td>{row.reservationId}</td>
                <td>{table}</td>
                <td>{yuan(row.depositAmountCent)}</td>
                <td>{CHANNELS[row.depositChannel ?? ""] ?? "其他渠道"}</td>
                <td>{yuan(row.unpaidAmountCent)}</td>
                <td>{row.badDebtConfirmedBy || "—"}</td>
                <td><input aria-label={`${table} 处理理由`} data-testid={`bar-frozen-deposit-reason-${row.reservationId}`} placeholder="必填，留痕用" value={reasons[row.reservationId] ?? ""}
                  onChange={(event) => setReasons((all) => ({ ...all, [row.reservationId]: event.target.value }))} /></td>
                <td>
                  <HighRiskConfirm label="原路退回" impact={`${table} 的定金 ${yuan(row.depositAmountCent)} 将按原付款渠道退给客人，欠款照旧追收。`} disabled={busy} precheck={() => requireReason(row)}
                    onConfirm={() => void decide(row, "refund")} permissionsState={effectivePermissions} permissions={MANAGE} data-testid={`bar-frozen-deposit-refund-${row.reservationId}`} />
                  <HighRiskConfirm label="没收" impact={`${table} 的定金 ${yuan(row.depositAmountCent)} 将记为没收收入，不再退给客人，欠款照旧追收。`} disabled={busy} precheck={() => requireReason(row)}
                    onConfirm={() => void decide(row, "forfeit")} permissionsState={effectivePermissions} permissions={MANAGE} data-testid={`bar-frozen-deposit-forfeit-${row.reservationId}`} />
                </td>
              </tr>
            );
          })}</tbody>
        </table>
      </div>
    </section>
  );
}
