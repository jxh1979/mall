// 文件版本：V0.01
import { cnDate } from "../components/RowDetailDrawer";
import { PermissionButton } from "../security/Can";
import type { EffectivePermissionsState } from "../types";
import { cannotHandleHint } from "./configVersions";
import { PER_MERCHANT_STREAMS, REVENUE_STREAM_OPTIONS } from "./platformOwnCompany";

/** 总览里一类收入现在归谁：projectId 空＝全平台，生效起始日期空＝从一开始就在用。 */
export type RevenueAttribution = {
  id: string; projectId?: string | null; projectName?: string | null; revenueStream: string; beneficiaryKind: string;
  managementEntityId?: string | null; managementEntityName?: string | null; status: string; effectiveFrom?: string | null;
  updatedBy?: string | null; canHandle?: boolean;
};

const MANAGE = ["settlement.config.manage"];

// 1205-R1（BSM:521「都必须能由有权限的运营/财务人员在后台自行配置和调整」；BSM:1710「哪类收入归哪个业态主体」）：现在每类收入归谁。
// 1232-R1：综合体自己的那一行能下线，下线后落回全平台默认；必被后端拒的先变灰并写明原因（规矩 36）。待生效的不能撤（第 729 条），不给按钮。
export function RevenueAttributionTable({ rows, userId, isMaster, busy, effectivePermissions, onArchive }: {
  rows: RevenueAttribution[]; userId: string; isMaster: boolean; busy: string | null; effectivePermissions: EffectivePermissionsState;
  onArchive: (row: { id: string; configGroup: string }) => void;
}) {
  function hint(row: RevenueAttribution): string | undefined {
    if (row.canHandle === false) return cannotHandleHint(row.projectId);
    if (!row.projectId || !rows.some((r) => !r.projectId && r.revenueStream === row.revenueStream && r.status === "active")) {
      return "下线后这类收入没有归属公司，要换公司请直接改归属";
    }
    return row.updatedBy === userId && !isMaster ? "要由另一位同事下线" : undefined;
  }
  return (
    <div className="admin-table-scroll">
      <table className="admin-table" data-testid="revenue-attribution-table">
        <thead><tr><th>收入类型</th><th>适用范围</th><th>归谁</th><th>状态</th><th>生效起始日期</th><th>操作</th></tr></thead>
        <tbody>
          {REVENUE_STREAM_OPTIONS.map(([stream, label]) => {
            const own = rows.filter((row) => row.revenueStream === stream);
            if (own.length === 0) {
              return PER_MERCHANT_STREAMS.includes(stream) ? null : (
                <tr key={stream} data-testid={`revenue-attribution-missing-${stream}`}><td>{label}</td><td colSpan={5}>还没指定归哪家公司</td></tr>
              );
            }
            return own.map((row) => (
              <tr key={row.id} data-testid={`revenue-attribution-${row.id}`}>
                <td>{label}</td>
                <td>{row.projectId ? row.projectName ?? row.projectId : "全平台"}</td>
                <td>{row.beneficiaryKind === "per_merchant" ? "各商户自己" : row.managementEntityName ?? row.managementEntityId}</td>
                <td>{row.status === "scheduled" ? "待生效" : "在用"}</td>
                <td>{row.effectiveFrom ? cnDate(row.effectiveFrom) : "从一开始"}</td>
                <td>{row.status === "scheduled" ? "—" : (<>
                  <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid={`revenue-attribution-archive-${row.id}`}
                    disabled={busy === `archive-${row.id}` || hint(row) !== undefined} disabledHint={hint(row)}
                    onClick={() => onArchive({ id: row.id, configGroup: "revenue_stream_attribution" })}>下线</PermissionButton>
                  {hint(row) ? <span className="admin-muted-action" data-testid={`revenue-attribution-hint-${row.id}`}>{hint(row)}</span> : null}
                </>)}</td>
              </tr>
            ));
          })}
        </tbody>
      </table>
    </div>
  );
}
