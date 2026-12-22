// 文件版本：V0.01
import React from "react";
import { formatBusinessStatus } from "../i18n/statusLabels";
import { AdminDataState } from "../components/AdminDataState";
import { FormModal } from "../components/FormModal";
import { RowDetailDrawer, cnDate, type RowDetailField } from "../components/RowDetailDrawer";
import { usePagedRows, TablePager } from "../components/TablePager";
import { useAdminAction } from "../hooks/useAdminAction";
import { useAdminResource } from "../hooks/useAdminResource";
import type { AdminPageProps, MerchantWorkOrderRow } from "../types";
import { MERCHANT_WORK_ORDER_STATUS_LABELS, MERCHANT_WORK_ORDER_TYPE_LABELS } from "./MerchantZoneWorkOrdersPage";

const BASE = "/api/v1/merchant-service/work-orders";

// 第十八批 EP 段第 664 条 664-R3（操作员看-45「允许外包账户看、处理派给自己的商户工单」；PGM:681「只能处理被指派的工单」）：
// 外包工单页里的「派给我的商户工单」；用料、承担方、关单、取消仍由平台员工办，这里不出现。
export function VendorMerchantWorkOrders({ api, setActionResult, setGlobalError }: Pick<AdminPageProps, "api" | "setActionResult" | "setGlobalError">) {
  const [rows, setRows] = React.useState<MerchantWorkOrderRow[]>([]);
  const [detail, setDetail] = React.useState<{ title: string; fields: RowDetailField[] } | null>(null);
  const [target, setTarget] = React.useState<MerchantWorkOrderRow | null>(null);
  const [note, setNote] = React.useState("");
  const [targetStatus, setTargetStatus] = React.useState("processing");
  const paged = usePagedRows(rows, 10);

  const { loading, error, reload } = useAdminResource(
    async () => setRows(await api.get<MerchantWorkOrderRow[]>(`${BASE}/assigned-to-me`) ?? []),
    { onError: setGlobalError, fallbackMessage: "派给我的商户工单读取失败" },
  );
  const { busyAction, formError, setFormError, runAction } = useAdminAction({
    reload, setGlobalError, setActionResult, fallbackMessage: "商户工单处理失败",
    makeResult: (action, request, result) => ({ action, idempotencyKey: request.idempotencyKey, result }),
  });

  function openHandle(row: MerchantWorkOrderRow) {
    setFormError("");
    setNote("");
    setTargetStatus("processing");
    setTarget(row);
  }

  async function submit(row: MerchantWorkOrderRow) {
    const request = { idempotencyKey: `vendor-merchant-work-order-${Date.now()}`, operatorNote: note.trim(), targetStatus };
    if (await runAction("merchant_work_order_processed", request, () => api.post(`${BASE}/${encodeURIComponent(row.id)}/actions`, request))) setTarget(null);
  }

  function openDetail(row: MerchantWorkOrderRow) {
    setDetail({
      title: `商户工单明细 · ${row.title ?? "—"}`,
      fields: [
        { label: "标题", value: row.title ?? "—" },
        { label: "类型", value: MERCHANT_WORK_ORDER_TYPE_LABELS[row.workOrderType ?? ""] ?? "—" },
        { label: "优先级", value: formatBusinessStatus(row.priority) },
        { label: "状态", value: MERCHANT_WORK_ORDER_STATUS_LABELS[row.status ?? ""] ?? "—" },
        { label: "问题描述", value: row.description ?? "—" },
        { label: "截止时间", value: cnDate(row.dueAt) },
        { label: "提交时间", value: cnDate(row.createdAt) },
        { label: "处理结论", value: row.resolution ?? "—" },
      ],
    });
  }

  return (
    <div data-testid="vendor-merchant-work-orders">
      <h3>派给我的商户工单</h3>
      <AdminDataState loading={loading} error={error} onRetry={reload}>
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="vendor-merchant-work-orders-table">
            <thead><tr><th>标题</th><th>类型</th><th>优先级</th><th>状态</th><th>截止时间</th><th>操作</th></tr></thead>
            <tbody>
              {paged.pageRows.map((row) => (
                <tr key={row.id} data-testid={`vendor-merchant-work-order-row-${row.id}`}>
                  <td>{row.title ?? "—"}</td>
                  <td>{MERCHANT_WORK_ORDER_TYPE_LABELS[row.workOrderType ?? ""] ?? "—"}</td>
                  <td>{formatBusinessStatus(row.priority)}</td>
                  <td>{MERCHANT_WORK_ORDER_STATUS_LABELS[row.status ?? ""] ?? "—"}</td>
                  <td>{cnDate(row.dueAt)}</td>
                  <td>
                    <button type="button" className="admin-row-detail-btn" data-testid={`vendor-merchant-work-order-detail-${row.id}`} onClick={() => openDetail(row)}>查看详情</button>
                    {["resolved", "closed", "cancelled"].includes(row.status ?? "") ? null : (
                      <button type="button" className="admin-row-detail-btn" data-testid={`vendor-merchant-work-order-handle-${row.id}`} disabled={busyAction !== ""} onClick={() => openHandle(row)}>处理</button>
                    )}
                  </td>
                </tr>
              ))}
              {rows.length === 0 ? <tr><td colSpan={6}>暂无派给我的商户工单</td></tr> : null}
            </tbody>
          </table>
          <TablePager testid="vendor-merchant-work-orders-pager" page={paged.page} pageCount={paged.pageCount} total={paged.total} onPrev={paged.prev} onNext={paged.next} />
        </div>
      </AdminDataState>
      <FormModal open={target !== null} title={`处理商户工单 · ${target?.title ?? ""}`} submitLabel="提交" testId="vendor-merchant-work-order-modal"
        submitTestId="vendor-merchant-work-order-submit" submitting={busyAction !== ""} error={formError}
        validate={() => (note.trim() ? null : "处理说明不能为空。")} onSubmit={() => { if (target) void submit(target); }} onClose={() => setTarget(null)}>
        <label>处理后状态<select data-testid="vendor-merchant-work-order-target" value={targetStatus} onChange={(event) => setTargetStatus(event.target.value)}>
          {["processing", "pending_merchant", "resolved"].map((value) => <option key={value} value={value}>{MERCHANT_WORK_ORDER_STATUS_LABELS[value]}</option>)}
        </select></label>
        <label>处理说明<input data-testid="vendor-merchant-work-order-note" value={note} onChange={(event) => setNote(event.target.value)} /></label>
      </FormModal>
      <RowDetailDrawer open={detail !== null} title={detail?.title ?? ""} fields={detail?.fields ?? []} onClose={() => setDetail(null)} />
    </div>
  );
}
