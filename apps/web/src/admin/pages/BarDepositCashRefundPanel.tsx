// 文件版本：V0.01
import React from "react";
import type { AdminPageProps } from "../types";
import { cnDate } from "../components/RowDetailDrawer";
import { HighRiskConfirm } from "../components/HighRiskConfirm";
import { person, yuan } from "./retro/PoolOverflowApply";

// 第十八批 ED 段第 641 条（2026-12-01 看-21「允许当班收银当场退现金，并进班结」；BSM:1750「现金现场退（双人或上级复核）」）：
// 达标、免费时限内取消、抢台失败待退的现金定金，当班收银员登记，登记人以外的人确认后才算已退。登记的班次已交班的，后端按未登记返回。
type CashRefund = {
  reservationId: string; barId: string; tableName?: string | null; reservedAt?: string | null; amountCent: number; refundReason?: string | null;
  registeredBy?: string | null; registeredByName?: string | null; unavailableReason?: string | null;
};
/** openBarIds：本人有开班中班次的酒吧。 */
type Props = Pick<AdminPageProps, "api" | "user"> & { openBarIds: (string | undefined)[]; onChanged: () => Promise<void> };

export function BarDepositCashRefundPanel({ api, user, openBarIds, onChanged }: Props) {
  const [rows, setRows] = React.useState<CashRefund[]>([]);
  const [busy, setBusy] = React.useState(false);
  const [error, setError] = React.useState("");
  const requestKeys = React.useRef<Record<string, string>>({});
  const isMaster = user.id === "usr_master_authority" && user.username === "master-authority";

  async function load() {
    const data = await api.get<CashRefund[]>("/api/v1/bar/deposit-cash-refunds");
    setRows(Array.isArray(data) ? data : []);
  }
  function refresh() {
    setError("");
    load().catch((e) => setError(e instanceof Error ? e.message : "待退现金定金读取失败"));
  }
  // 本人开班、班结后重读：交班后原登记不再算数。
  React.useEffect(refresh, [api, openBarIds.join()]); // eslint-disable-line react-hooks/exhaustive-deps

  // 失败重试用同一个幂等键（响应丢失后重试不会重复办理），成功后换新。
  async function submit(row: CashRefund) {
    const path = `/api/v1/bar/reservations/${encodeURIComponent(row.reservationId)}/deposit-cash-refund${row.registeredBy ? "/confirm" : ""}`;
    setBusy(true); setError("");
    try {
      await api.post(path, { idempotencyKey: (requestKeys.current[path] ??= crypto.randomUUID()) });
      delete requestKeys.current[path];
      await Promise.all([load(), onChanged()]);
    } catch (e) { setError(e instanceof Error ? e.message : "现金定金退回操作失败"); }
    finally { setBusy(false); }
  }
  function blockedReason(row: CashRefund) {
    if (row.unavailableReason) return row.unavailableReason;
    if (!row.registeredBy) return openBarIds.includes(row.barId) ? "" : "请先开班";
    return row.registeredBy === user.id && !isMaster ? "须由另一人确认" : "";
  }

  return <section data-testid="bar-deposit-refund-panel" style={{ marginTop: 16 }}>
    <div className="admin-section-title">待退现金定金</div>
    <p className="admin-muted-action">当班收银员登记退现金，由另一人确认后才算已退，并计入登记的这一班。 <button type="button" disabled={busy} onClick={refresh}>刷新待退定金</button></p>
    {error ? <p role="alert">{error}</p> : null}
    {rows.length ? <div className="admin-table-scroll">
      <table className="admin-table">
        <thead><tr><th>台位</th><th>到店时间</th><th>金额</th><th>退回原因</th><th>登记人</th><th>操作</th></tr></thead>
        <tbody>{rows.map((row) => {
          const blocked = blockedReason(row);
          return <tr key={row.reservationId} data-testid={`bar-deposit-refund-row-${row.reservationId}`}>
            <td>{row.tableName ?? "—"}</td><td>{cnDate(row.reservedAt)}</td><td>{yuan(row.amountCent)}</td><td>{row.refundReason ?? "—"}</td>
            <td>{person(row.registeredByName, row.registeredBy)}</td>
            <td>
              <HighRiskConfirm label={row.registeredBy ? "确认已退现金" : "登记退现金"} irreversible={Boolean(row.registeredBy)} disabled={busy || blocked !== ""}
                impact={`${yuan(row.amountCent)}。${row.registeredBy ? "确认已把现金交给客人，本笔即为已退" : "登记后须由另一人确认，确认后才把现金交给客人"}。`}
                onConfirm={() => void submit(row)} data-testid={`bar-deposit-refund-action-${row.reservationId}`} />
              {blocked ? <span>{blocked}</span> : null}
            </td>
          </tr>;
        })}</tbody>
      </table>
    </div> : <p>没有待退的现金定金</p>}
  </section>;
}
