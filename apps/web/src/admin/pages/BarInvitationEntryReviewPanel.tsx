// 文件版本：V0.01
import React from "react";
import type { AdminPageProps } from "../types";
import { HighRiskConfirm } from "../components/HighRiskConfirm";
import { cnDate } from "../components/RowDetailDrawer";
import { KEY_VALUE_LABELS } from "../i18n/fieldLabels";
import { hasPermissions } from "../security/PermissionGate";

// 第十八批 EI 段第 742 条 742-R4（BSM:1037「已入场的被邀请人保留入场记录并转异常复核」；ENUM:221「更正后恢复」「作废并冲正」二选一，
// 填写原因并留痕）：卡座与订台页列出没开成台、但已凭邀请进场的客人，主管写明原因后处置。
type Row = {
  memberId: string; reservationId?: string; barName?: string | null; tableName?: string | null; isHolder?: boolean;
  maskedPhone?: string | null; enteredAt?: string; reviewCause?: string;
};
type Props = Pick<AdminPageProps, "api" | "effectivePermissions" | "setActionResult" | "setGlobalError">;

const RESOLVE = ["bar.bill.anomaly.resolve"];
const PATH = "/api/v1/bar/invitation-entry-reviews";

export function BarInvitationEntryReviewPanel({ api, effectivePermissions, setActionResult, setGlobalError }: Props) {
  const [rows, setRows] = React.useState<Row[]>([]);
  const [reasons, setReasons] = React.useState<Record<string, string>>({});
  const [error, setError] = React.useState("");
  const [busy, setBusy] = React.useState(false);
  const visible = hasPermissions(effectivePermissions, RESOLVE);

  const load = React.useCallback(async () => {
    try {
      setRows(await api.get<Row[]>(PATH));
    } catch (loadError) {
      setError(loadError instanceof Error ? loadError.message : "待复核名单读取失败");
    }
  }, [api]);
  React.useEffect(() => { if (visible) void load(); }, [visible, load]);
  if (!visible) return null;

  function requireReason(row: Row) {
    const filled = Boolean(reasons[row.memberId]?.trim());
    setError(filled ? "" : "请先填写处置原因");
    return filled;
  }

  async function resolve(row: Row, resolution: "restored" | "voided_reversed") {
    setBusy(true);
    setError("");
    setGlobalError(null);
    try {
      await api.post(`${PATH}/${encodeURIComponent(row.memberId)}/resolve`, { resolution, reason: reasons[row.memberId]!.trim() });
      setActionResult({ action: "bar_invitation_entry_review_resolved", message: resolution === "restored" ? "已更正后恢复" : "已作废并冲正" });
      await load();
    } catch (resolveError) {
      const message = resolveError instanceof Error ? resolveError.message : "复核处置失败";
      setError(message);
      setGlobalError(message);
      setActionResult({ action: "bar_invitation_entry_review_resolved", status: "failed", message });
    } finally {
      setBusy(false);
    }
  }

  return (
    <section data-testid="bar-invitation-entry-reviews" style={{ minWidth: 0 }}>
      <h3>已入场未开台复核</h3>
      <p>订台取消或超时释放、最终没有开台的，已凭邀请进场的客人在这里由主管复核。两种处置都不补收票款，也不影响客人其他入场资格；没处置完，进场当天的酒吧日结不能确认。</p>
      {error ? <div className="admin-inline-error" role="alert" data-testid="bar-invitation-entry-reviews-error">{error}</div> : null}
      <div className="admin-table-scroll">
        <table className="admin-table">
          <thead><tr><th>订台号</th><th>台位</th><th>客人</th><th>入场时间</th><th>未开台原因</th><th>处置原因</th><th>操作</th></tr></thead>
          <tbody>{rows.length === 0 ? (
            <tr><td colSpan={7} className="admin-muted-action">暂无待复核的入场</td></tr>
          ) : rows.map((row) => {
            const guest = [row.isHolder ? "订台人" : "受邀客人", row.maskedPhone].filter(Boolean).join(" ");
            return (
              <tr key={row.memberId} data-testid={`bar-invitation-entry-review-row-${row.memberId}`}>
                <td>{row.reservationId}</td>
                <td>{[row.barName, row.tableName].filter(Boolean).join(" ") || "—"}</td>
                <td>{guest}</td>
                <td>{cnDate(row.enteredAt)}</td>
                <td>{KEY_VALUE_LABELS.review_cause?.[row.reviewCause ?? ""] ?? "—"}</td>
                <td><input aria-label={`${guest} 处置原因`} data-testid={`bar-invitation-entry-review-reason-${row.memberId}`} placeholder="必填，留痕用" value={reasons[row.memberId] ?? ""}
                  onChange={(event) => setReasons((all) => ({ ...all, [row.memberId]: event.target.value }))} /></td>
                <td>
                  <HighRiskConfirm label="更正后恢复" impact={`确认${guest}的入场属实，入场记录恢复正常，不补收票款。`} disabled={busy} precheck={() => requireReason(row)}
                    onConfirm={() => void resolve(row, "restored")} permissionsState={effectivePermissions} permissions={RESOLVE} data-testid={`bar-invitation-entry-review-restored-${row.memberId}`} />
                  <HighRiskConfirm label="作废并冲正" impact={`${guest}的这次入场按作废结案，入场记录仍保留可查，不补收也不退款。`} disabled={busy} precheck={() => requireReason(row)}
                    onConfirm={() => void resolve(row, "voided_reversed")} permissionsState={effectivePermissions} permissions={RESOLVE} data-testid={`bar-invitation-entry-review-voided_reversed-${row.memberId}`} />
                </td>
              </tr>
            );
          })}</tbody>
        </table>
      </div>
    </section>
  );
}
