// 文件版本：V0.01
import React from "react";
import { AdminDataState } from "../components/AdminDataState";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { cnDate } from "../components/RowDetailDrawer";
import { useAdminAction } from "../hooks/useAdminAction";
import { useAdminResource } from "../hooks/useAdminResource";
import type { AdminPageProps } from "../types";

// 后端 GET /api/v1/facility/inspections/confirm-todos 的一行（客户端已 snake→camel）。
type ConfirmTodo = {
  taskId: string;
  title: string;
  inspectionType: string;
  status: string;
  abnormalNote?: string | null;
  inspectorName?: string | null;
  recheckedByName?: string | null;
  submittedAt?: string | null;
  confirmDueAt?: string | null;
  escalatedToMe: boolean;
  selfHandled: boolean;
};

const BASE = "/api/v1/facility/inspections";
const TYPE_LABELS: Record<string, string> = { security: "安防", fire: "消防", facility: "设施", environment: "环境" };
const STATUS_LABELS: Record<string, string> = { abnormal: "发现异常", rechecked: "已复检" };
const SELF_HANDLED = "您是本任务的巡检人、整改人或复检人，须由其他主管或最高权限确认";

/**
 * ADM-FAC-004 楼宇巡检待确认（第十八批 EM 段 473-R3，第十八批裁决 97②「列进楼宇主管的待办」并升级给直接上级）：楼宇运营工作台要设备管理权限，
 * 物业主管与被升级的直接上级打不开，在这里办。登录即可进，后端只列当前账号能办的任务。
 */
export function FacilityInspectionConfirmPage({ api, setActionResult, setGlobalError }: AdminPageProps) {
  const [rows, setRows] = React.useState<ConfirmTodo[]>([]);
  const [note, setNote] = React.useState("");
  const { loading, error, reload } = useAdminResource(
    async () => { setRows(await api.get<ConfirmTodo[]>(`${BASE}/confirm-todos`)); },
    { onError: setGlobalError, fallbackMessage: "待确认巡检任务读取失败" });
  const { busyAction, formError, runAction } = useAdminAction({
    reload, setGlobalError, setActionResult, fallbackMessage: "巡检任务办理失败",
    makeResult: (action, request) => ({ action, taskId: request.taskId }),
  });

  async function act(taskId: string, action: "supervisor-confirm" | "convert-to-work-order") {
    const ok = await runAction(`facility_inspection_${action}`, { taskId },
      () => api.post(`${BASE}/tasks/${encodeURIComponent(taskId)}/${action}`, { note: note.trim() || undefined }));
    if (ok) setNote("");
  }

  return (
    <section data-testid="facility-inspection-confirm-page">
      <AdminPageHeader title="楼宇巡检待确认"
        description="等您主管确认的楼宇巡检任务：发现异常的可主管确认或转整改工单，整改后已复检的点主管确认。" />
      <label>办理意见（选填）
        <input data-testid="facility-inspection-confirm-note" value={note} onChange={(event) => setNote(event.target.value)} />
      </label>
      {formError ? <div className="admin-inline-error" data-testid="facility-inspection-confirm-error">{formError}</div> : null}
      <AdminDataState loading={loading} error={error} onRetry={reload}>
        {rows.length === 0 ? <div className="admin-state admin-empty" data-testid="facility-inspection-confirm-empty">没有等你确认的巡检任务</div> : (
          <div className="admin-table-scroll">
            <table className="admin-table" data-testid="facility-inspection-confirm-table">
              <thead><tr><th>任务</th><th>巡检类型</th><th>状态</th><th>异常说明</th><th>巡检人</th><th>复检人</th><th>提交时间</th><th>确认期限</th><th>已升级给我</th><th>操作</th></tr></thead>
              <tbody>
                {rows.map((row) => (
                  <tr key={row.taskId} data-testid={`facility-inspection-todo-${row.taskId}`}>
                    <td>{row.title}</td>
                    <td>{TYPE_LABELS[row.inspectionType] ?? row.inspectionType}</td>
                    <td>{STATUS_LABELS[row.status] ?? row.status}</td>
                    <td>{row.abnormalNote ?? "—"}</td>
                    <td>{row.inspectorName ?? "—"}</td>
                    <td>{row.recheckedByName ?? "—"}</td>
                    <td>{cnDate(row.submittedAt)}</td>
                    <td>{cnDate(row.confirmDueAt)}</td>
                    <td>{row.escalatedToMe ? "是" : "否"}</td>
                    <td>
                      <button type="button" data-testid={`facility-inspection-todo-confirm-${row.taskId}`} disabled={row.selfHandled || busyAction !== ""}
                        onClick={() => void act(row.taskId, "supervisor-confirm")}>主管确认</button>
                      {row.status === "abnormal" ? (
                        <> <button type="button" data-testid={`facility-inspection-todo-convert-${row.taskId}`} disabled={busyAction !== ""}
                          onClick={() => void act(row.taskId, "convert-to-work-order")}>转整改工单</button></>
                      ) : null}
                      {row.selfHandled ? <div data-testid={`facility-inspection-todo-self-${row.taskId}`}>{SELF_HANDLED}</div> : null}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        )}
      </AdminDataState>
    </section>
  );
}
