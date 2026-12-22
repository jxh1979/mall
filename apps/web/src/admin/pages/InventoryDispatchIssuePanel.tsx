// 文件版本：V0.01
import React from "react";
import { AdminDataState } from "../components/AdminDataState";
import { FormModal } from "../components/FormModal";
import { cnDate } from "../components/RowDetailDrawer";
import { TablePager } from "../components/TablePager";
import { useServerPagedRows } from "../hooks/useServerPagedRows";
import { formatLocation } from "../i18n/locationLabels";
import { useCan } from "../security/Can";
import type { AdminPageProps, StaffDispatchOption } from "../types";
import { dispatchKindLabel, span } from "./MerchantExpenseDispatchCosts";

// 第十八批 EY 段第 785 条 785-R3（BSM「派驻人员的成本与报酬」专用服装、专用物料须逐人分别记录；BSM「商户领用或出库时就按这个平均单价计成本」）：
// 本店普通出库领给了哪名派驻人员。成本已随出库计入本店，这里只登记给了谁、多少件，不进费用台账；登记错了作废重登。不显示任何金额。
type Assignment = { id: string; staffLabel?: string; costKind?: string; quantity: number };
type IssueRow = {
  movementId: string; merchantId: string; merchantName?: string | null; itemName?: string | null; unit?: string | null;
  locationId?: string | null; locationName?: string | null; quantity: number; assignedQuantity: number; remainingQuantity: number;
  createdAt?: string; assignments: Assignment[];
};

const ROOT = "/api/v1/inventory/dispatch-issues";
const MOVE = ["inventory.stock.move"];
const KINDS = ["uniform", "supplies", "other"];
const PAGE_SIZE = 20;
const newKey = () => `dispatch-issue-${crypto.randomUUID()}`;
const messageOf = (error: unknown) => (error instanceof Error ? error.message : "请稍后重试");

/** 外部人员账号四个接口都不能用，面板也不显示。 */
export function InventoryDispatchIssuePanel({ user, effectivePermissions, ...rest }: Pick<AdminPageProps, "api" | "user" | "effectivePermissions" | "reportViewedObjects">) {
  const allowed = useCan(effectivePermissions, MOVE);
  const [expanded, setExpanded] = React.useState(false);
  if (!allowed || user.accountType === "outsourced_vendor") return null;
  return (
    <section className="admin-panel" data-testid="inventory-dispatch-issue-panel">
      <button type="button" onClick={() => setExpanded((value) => !value)}>领给派驻人员的服装、物料</button>
      {expanded ? <DispatchIssues {...rest} /> : null}
    </section>
  );
}

function DispatchIssues({ api, reportViewedObjects }: Pick<AdminPageProps, "api" | "reportViewedObjects">) {
  const issues = useServerPagedRows<IssueRow>(
    (page, size, month) => api.getPaged<IssueRow>(`${ROOT}?page=${page}&page_size=${size}${month ? `&period=${month}` : ""}`),
    PAGE_SIZE, { fallbackMessage: "普通出库读取失败" });
  const { rows, reload } = issues;
  React.useEffect(() => reportViewedObjects?.("stock_movement", rows.map((row) => ({ id: row.movementId, merchantId: row.merchantId }))),
    [rows, reportViewedObjects]);
  const [assigning, setAssigning] = React.useState<IssueRow | null>(null);
  const [options, setOptions] = React.useState<StaffDispatchOption[] | null>(null);
  const [form, setForm] = React.useState({ person: "", kind: "", quantity: "1" });
  const [voiding, setVoiding] = React.useState<(Assignment & { unit?: string | null }) | null>(null);
  const [reason, setReason] = React.useState("");
  const [requestKey, setRequestKey] = React.useState(newKey);
  const [error, setError] = React.useState("");
  const [saving, setSaving] = React.useState(false);
  const quantity = Number(form.quantity);
  const exceeded = assigning !== null && quantity > assigning.remainingQuantity;

  function openAssign(row: IssueRow) {
    setForm({ person: "", kind: "", quantity: "1" });
    setOptions(null);
    setError("");
    setRequestKey(newKey());
    setAssigning(row);
    api.get<StaffDispatchOption[]>(`${ROOT}/staff-options?merchant_id=${encodeURIComponent(row.merchantId)}`)
      .then(setOptions)
      .catch((loadError) => setError(`派驻人员名单读取失败：${messageOf(loadError)}`));
  }

  function openVoid(assignment: Assignment, unit: IssueRow["unit"]) {
    setReason("");
    setError("");
    setRequestKey(newKey());
    setVoiding({ ...assignment, unit });
  }

  async function save(path: string, body: Record<string, string | number>, close: () => void) {
    setSaving(true);
    setError("");
    try {
      await api.post(path, { ...body, idempotencyKey: requestKey });
      close();
      reload();
    } catch (saveError) {
      setError(messageOf(saveError));
    } finally {
      setSaving(false);
    }
  }

  return (
    <>
      <p className="admin-muted-action">
        本店从库存领出、给派驻人员用的服装和物料，在这里登记给了谁、多少件，按出库成本计到本人。成本已算进本店出库成本，不要再到费用台账录一遍。
      </p>
      <div className="admin-form-row">
        <label>出库月份<input type="month" data-testid="inventory-dispatch-issue-month" value={issues.keyword} onChange={(event) => issues.search(event.target.value)} /></label>
        <button type="button" onClick={reload}>刷新</button>
      </div>
      <AdminDataState loading={issues.loading} error={issues.error} onRetry={reload}>
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="inventory-dispatch-issue-table">
            <thead><tr><th>商户</th><th>物料</th><th>库位</th><th>出库数量</th><th>已登记</th><th>剩余</th><th>出库时间</th><th>登记明细</th><th>操作</th></tr></thead>
            <tbody>
              {rows.length === 0 ? <tr><td colSpan={9} className="admin-muted-action">没有可登记的普通出库</td></tr> : rows.map((row) => (
                <tr key={row.movementId} data-testid={`inventory-dispatch-issue-row-${row.movementId}`}>
                  <td>{row.merchantName ?? "—"}</td>
                  <td>{row.itemName ?? "—"}</td>
                  <td>{row.locationName ?? formatLocation(row.locationId)}</td>
                  <td>{row.quantity} {row.unit}</td>
                  <td>{row.assignedQuantity}</td>
                  <td>{row.remainingQuantity}</td>
                  <td>{cnDate(row.createdAt)}</td>
                  <td>{row.assignments.length === 0 ? "—" : row.assignments.map((assignment) => (
                    <div key={assignment.id}>
                      {assignment.staffLabel}　{dispatchKindLabel(assignment.costKind)}　{assignment.quantity} {row.unit}{" "}
                      <button type="button" className="admin-secondary-button" data-testid={`inventory-dispatch-issue-void-${assignment.id}`} onClick={() => openVoid(assignment, row.unit)}>作废</button>
                    </div>
                  ))}</td>
                  <td>{row.remainingQuantity > 0 ? (
                    <button type="button" className="admin-secondary-button" data-testid={`inventory-dispatch-issue-assign-${row.movementId}`} onClick={() => openAssign(row)}>登记给派驻人员</button>
                  ) : "已登记完"}</td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
        <TablePager testid="inventory-dispatch-issue-pager" page={issues.page} pageCount={issues.pageCount} total={issues.total} onPrev={issues.prev} onNext={issues.next} />
      </AdminDataState>
      <FormModal
        open={assigning !== null}
        title="登记给派驻人员"
        description={assigning ? `${assigning.itemName ?? "物料"}，${cnDate(assigning.createdAt)}出库 ${assigning.quantity} ${assigning.unit}，还剩 ${assigning.remainingQuantity} ${assigning.unit}没有登记。` : undefined}
        testId="inventory-dispatch-issue-assign-modal"
        submitTestId="inventory-dispatch-issue-assign-submit"
        submitLabel="登记"
        submitting={saving}
        submitDisabled={exceeded}
        error={error}
        validate={() => (!form.person ? "请选择派驻人员" : !form.kind ? "请选择费用种类" : !Number.isInteger(quantity) || quantity < 1 ? "数量必须是大于 0 的整数" : null)}
        onClose={() => setAssigning(null)}
        onSubmit={() => void save(ROOT, { movementId: assigning!.movementId, dispatchRecordId: form.person, costKind: form.kind, quantity }, () => setAssigning(null))}
      >
        <label>派驻人员<select data-testid="inventory-dispatch-issue-person" value={form.person} onChange={(event) => setForm({ ...form, person: event.target.value })}>
          <option value="">{options?.length === 0 ? "本店没有派驻人员" : "请选择"}</option>
          {(options ?? []).map((option) => (
            <option key={option.dispatchRecordId} value={option.dispatchRecordId}>{option.staffLabel}　{span(option)}</option>
          ))}
        </select></label>
        <label>费用种类<select data-testid="inventory-dispatch-issue-kind" value={form.kind} onChange={(event) => setForm({ ...form, kind: event.target.value })}>
          <option value="">请选择</option>
          {KINDS.map((kind) => <option key={kind} value={kind}>{dispatchKindLabel(kind)}</option>)}
        </select></label>
        <label>数量<input type="number" min="1" data-testid="inventory-dispatch-issue-quantity" value={form.quantity} onChange={(event) => setForm({ ...form, quantity: event.target.value })} /></label>
        {exceeded ? <div className="admin-inline-error" data-testid="inventory-dispatch-issue-exceeded">超过剩余 {assigning.remainingQuantity} {assigning.unit}</div> : null}
      </FormModal>
      <FormModal
        open={voiding !== null}
        title="作废领用登记"
        description={voiding ? `作废${voiding.staffLabel}的 ${voiding.quantity} ${voiding.unit}，数量放回这笔出库，可重新登记给正确的人。` : undefined}
        testId="inventory-dispatch-issue-void-modal"
        submitTestId="inventory-dispatch-issue-void-submit"
        submitLabel="作废"
        submitting={saving}
        error={error}
        validate={() => (!reason.trim() ? "请填写作废理由" : null)}
        onClose={() => setVoiding(null)}
        onSubmit={() => void save(`${ROOT}/${encodeURIComponent(voiding!.id)}/void`, { reason: reason.trim() }, () => setVoiding(null))}
      >
        <label>作废理由<textarea maxLength={500} data-testid="inventory-dispatch-issue-void-reason" value={reason} onChange={(event) => setReason(event.target.value)} /></label>
      </FormModal>
    </>
  );
}
