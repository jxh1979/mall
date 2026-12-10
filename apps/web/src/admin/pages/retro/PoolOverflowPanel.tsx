// 文件版本：V0.01
import React from "react";
import type { AdminPageProps } from "../../types";
import { PermissionButton, useCan } from "../../security/Can";
import { cnDate } from "../../components/RowDetailDrawer";
import { POOL_OVERFLOW_BASE, type PoolOverflowApplication, person, yuan } from "./PoolOverflowApply";

// 第十八批 DP 段第 512 条 512-R4（规矩 62「照追溯激励开审批……有平台审批权限的人批了才生效」；规矩 31 登记或处理过的人不能自己批，最高权限除外；
// 规矩 40「姓名（账号）」；规矩 48 送审没批的能撤回；2026-12-10 18DP 控制席判定第 2、5 点）：超池审批申请列表——每行写后端拼好的改动内容、逐票超出、
// 理由、状态与提交人、发起人、审批人；持 settlement.bill.special_approve 的批准或驳回，提交人与改动发起人（最高权限除外）置灰并写明原因；提交人本人或
// 最高权限可撤回待审的。挂在追溯激励面板下方。
const APPROVE = ["settlement.bill.special_approve"];
const STATUS: Record<string, string> = { pending: "待审批", approved: "已批准", rejected: "已驳回", withdrawn: "已撤回" };
const SELF_HINT = "提交人与改动发起人不能审批这份超池审批申请，须另一位有平台审批权限的人审批";

type Props = Pick<AdminPageProps, "api" | "effectivePermissions"> & { userId: string; isMaster: boolean };

export function PoolOverflowPanel({ api, effectivePermissions, userId, isMaster }: Props) {
  const [rows, setRows] = React.useState<PoolOverflowApplication[]>([]);
  const [error, setError] = React.useState("");
  const [busy, setBusy] = React.useState(false);
  const canApprove = useCan(effectivePermissions, APPROVE);

  const load = React.useCallback(() => {
    api.get<PoolOverflowApplication[]>(POOL_OVERFLOW_BASE).then((data) => setRows(Array.isArray(data) ? data : []))
      .catch((e: unknown) => setError(e instanceof Error ? e.message : "超池审批申请读取失败"));
  }, [api]);
  React.useEffect(load, [load]);

  async function run(work: () => Promise<unknown>) {
    setBusy(true);
    setError("");
    try { await work(); load(); } catch (e) { setError(e instanceof Error ? e.message : "操作失败"); } finally { setBusy(false); }
  }
  const post = (id: string, action: string) => void run(() => api.post(`${POOL_OVERFLOW_BASE}/${encodeURIComponent(id)}/${action}`, {}));

  return (
    <div data-testid="pool-overflow-panel">
      <h4>超池审批申请（方案生效后改配置、改票价会让通票第一段超池的，批准后才能生效，超出部分由娱乐平台公司承担）</h4>
      {error ? <p className="admin-error" data-testid="pool-overflow-panel-error">{error}</p> : null}
      <div className="admin-table-scroll">
        <table className="admin-table" data-testid="pool-overflow-applications">
          <thead><tr><th>申请号</th><th>改动</th><th>逐票超出</th><th>理由</th><th>状态</th><th>提交人</th><th>发起人</th><th>审批人</th><th>操作</th></tr></thead>
          <tbody>{rows.map((r) => {
            const self = !isMaster && (r.submittedBy === userId || r.initiatedBy === userId);
            return (
              <tr key={r.id} data-testid={`pool-overflow-${r.id}`}>
                <td>{r.id}</td>
                <td><div>{r.changeTypeLabel ?? "其他改动"}</div><div>{r.changeSummary}</div></td>
                <td>{(r.lines ?? []).slice(0, 5).map((l, i) => <div key={i}>{`${l.ticketName}（${l.projectName}，第一段 ${yuan(l.firstSegmentCent)}，`
                  + `池 ${yuan(l.poolCent)}，每份超出 ${yuan(l.excessCent)}，自 ${cnDate(l.fromDate)}起）`}</div>)}
                  {(r.lines ?? []).length > 5 ? <div>等 {r.lines!.length} 张</div> : null}</td>
                <td>{r.reason}</td>
                <td>{STATUS[r.status] ?? "其他状态"}</td>
                <td>{person(r.submittedByName, r.submittedBy)}</td>
                <td>{person(r.initiatedByName, r.initiatedBy)}</td>
                <td>{r.decidedBy ? person(r.decidedByName, r.decidedBy) : "—"}</td>
                <td>{r.status !== "pending" ? "—" : <>
                  {canApprove ? <>
                    <PermissionButton permissionsState={effectivePermissions} permissions={APPROVE} data-testid={`pool-overflow-approve-${r.id}`}
                      disabled={busy || self} disabledHint={self ? SELF_HINT : undefined} onClick={() => post(r.id, "approve")}>批准</PermissionButton>
                    <PermissionButton permissionsState={effectivePermissions} permissions={APPROVE} data-testid={`pool-overflow-reject-${r.id}`}
                      disabled={busy || self} disabledHint={self ? SELF_HINT : undefined} onClick={() => post(r.id, "reject")}>驳回</PermissionButton>
                    {self ? <span data-testid={`pool-overflow-self-${r.id}`}>{SELF_HINT}</span> : null}
                  </> : null}
                  {r.submittedBy === userId || isMaster ? <button type="button" data-testid={`pool-overflow-withdraw-${r.id}`} disabled={busy}
                    onClick={() => post(r.id, "withdraw")}>撤回</button> : null}
                </>}</td>
              </tr>
            );
          })}</tbody>
        </table>
      </div>
    </div>
  );
}
