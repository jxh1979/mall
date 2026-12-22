// 文件版本：V0.01
import React from "react";
import { cnDate } from "../components/RowDetailDrawer";
import { KEY_VALUE_LABELS } from "../i18n/fieldLabels";
import type { AdminApiClient, MerchantExpenseDispatchCostRow, StaffDispatchOption } from "../types";

// 第十八批 EY 段第 785 条 785-R2（BSM「派驻人员的成本与报酬」：「每一名派驻人员的所属主体、派驻酒吧、派驻起止时间，以及……由酒吧承担并拨付的
// 各项金额，均须分别记录、可分别统计，不得只保存合并后的净额」）：商户费用台账页的逐人统计表，与录入「其他」费用时的派驻人员、费用种类两栏。
const KIND_LABELS: Record<string, string> = KEY_VALUE_LABELS.dispatch_cost_kind ?? {};
const SOURCE_LABELS: Record<string, string> = KEY_VALUE_LABELS.cost_source ?? {};
const ROOT = "/api/v1/finance/merchant-expenses";

export type DispatchChoice = { recordId: string; staffLabel: string; costKind: string };
export const NO_DISPATCH: DispatchChoice = { recordId: "", staffLabel: "", costKind: "" };

export const dispatchKindLabel = (kind?: string | null) => KIND_LABELS[kind ?? ""] ?? "—";

export function centToYuan(cent: number | undefined | null): string {
  if (cent === undefined || cent === null || Number.isNaN(Number(cent))) return "—";
  return new Intl.NumberFormat("zh-CN", { minimumFractionDigits: 2, maximumFractionDigits: 2 }).format(Number(cent) / 100);
}

export function span(row: { startDate?: string; endDate?: string | null }): string {
  return `${cnDate(row.startDate)} ${row.endDate ? `至 ${cnDate(row.endDate)}` : "至今"}`;
}

/** 逐人统计：随页面的商户与月份筛选取数；rows 为 null＝还没读回来。后发的请求先回来时，先发的结果作废。 */
export function useDispatchCosts(api: AdminApiClient, merchantId: string, period: string) {
  const [rows, setRows] = React.useState<MerchantExpenseDispatchCostRow[] | null>(null);
  const [error, setError] = React.useState("");
  const latest = React.useRef(0);
  const reload = React.useCallback(async () => {
    const turn = ++latest.current;
    const params = new URLSearchParams();
    if (merchantId) params.set("merchant_id", merchantId);
    if (period) params.set("period", period);
    try {
      const data = await api.get<MerchantExpenseDispatchCostRow[]>(`${ROOT}/dispatch-costs?${params.toString()}`);
      if (turn !== latest.current) return;
      setRows(data);
      setError("");
    } catch (loadError) {
      if (turn !== latest.current) return;
      setRows(null);
      setError(loadError instanceof Error ? loadError.message : "派驻人员非报酬费用读取失败");
    }
  }, [api, merchantId, period]);
  React.useEffect(() => {
    void reload();
  }, [reload]);
  return { rows, error, reload };
}

export function MerchantExpenseDispatchCosts({ rows, error }: { rows: MerchantExpenseDispatchCostRow[] | null; error: string }) {
  return (
    <>
      <h3>派驻人员非报酬费用（酒吧承担）</h3>
      {error ? <div className="admin-state" data-testid="merchant-expense-dispatch-error">派驻人员非报酬费用读取失败：{error}</div> : null}
      {rows ? (
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="merchant-expense-dispatch-table">
            <thead><tr><th>员工</th><th>所属主体</th><th>派驻酒吧</th><th>派驻起止</th><th>来源</th>
              {Object.values(KIND_LABELS).map((kind) => <th key={kind}>{kind}（元）</th>)}<th>合计（元）</th></tr></thead>
            <tbody>
              {rows.length === 0 ? (
                <tr data-testid="merchant-expense-dispatch-empty"><td colSpan={10} className="admin-muted-action">没有派驻人员的非报酬费用</td></tr>
              ) : rows.map((row) => (
                <tr key={`${row.dispatchRecordId}-${row.costSource}`} data-testid={`merchant-expense-dispatch-row-${row.dispatchRecordId}-${row.costSource}`}>
                  <td>{row.staffLabel ?? "—"}</td>
                  <td>{row.companyName ?? row.companyId ?? "—"}</td>
                  <td>{row.merchantName ?? row.merchantId ?? "—"}</td>
                  <td>{span(row)}</td>
                  <td>{SOURCE_LABELS[row.costSource ?? ""] ?? "—"}</td>
                  {[row.uniformCent, row.trainingCent, row.suppliesCent, row.otherCent].map((cent, index) => (
                    <td key={index} className="admin-num" style={{ textAlign: "right" }}>{centToYuan(cent)}</td>
                  ))}
                  <td className="admin-num" style={{ textAlign: "right" }}>
                    {centToYuan(row.totalCent)}
                    {row.unpricedCount ? <div className="admin-muted-action">另有 {row.unpricedCount} 笔未录进价</div> : null}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      ) : null}
      <p className="admin-muted-action">
        这里只列酒吧承担的非报酬费用。工资与提成见「薪酬与请假」里的工资单明细，小费、服务费见「酒吧小费与服务费」。库存领用已计入该店出库成本，不在费用台账里。
      </p>
    </>
  );
}

/** 录入「其他」费用时的两栏：派驻人员（可不选，含已结束的派驻）、费用种类（选了人才能选）。 */
export function DispatchPersonFields({ api, merchantId, value, onChange }: {
  api: AdminApiClient; merchantId: string; value: DispatchChoice; onChange: (next: DispatchChoice) => void;
}) {
  const [options, setOptions] = React.useState<StaffDispatchOption[] | null>(null);
  const [error, setError] = React.useState("");
  React.useEffect(() => {
    let live = true;
    setOptions(null);
    setError("");
    if (merchantId) {
      api.get<StaffDispatchOption[]>(`${ROOT}/dispatch-options?merchant_id=${encodeURIComponent(merchantId)}`)
        .then((rows) => { if (live) setOptions(rows); })
        .catch((loadError) => { if (live) setError(loadError instanceof Error ? loadError.message : "请稍后重试"); });
    }
    return () => { live = false; };
  }, [api, merchantId]);

  function choosePerson(recordId: string) {
    const chosen = options?.find((option) => option.dispatchRecordId === recordId);
    onChange(chosen ? { recordId, staffLabel: chosen.staffLabel ?? recordId, costKind: value.costKind } : NO_DISPATCH);
  }

  return (
    <>
      <label>派驻人员（可不选）<select data-testid="merchant-expense-create-dispatch-person" value={value.recordId} onChange={(event) => choosePerson(event.target.value)}>
        <option value="">{options?.length === 0 ? "本店没有派驻人员" : "不选（与派驻人员无关）"}</option>
        {(options ?? []).map((option) => (
          <option key={option.dispatchRecordId} value={option.dispatchRecordId}>{option.staffLabel}　{span(option)}</option>
        ))}
      </select></label>
      <label>费用种类<select data-testid="merchant-expense-create-dispatch-kind" value={value.costKind} disabled={!value.recordId}
        onChange={(event) => onChange({ ...value, costKind: event.target.value })}>
        <option value="">请选择</option>
        {Object.entries(KIND_LABELS).map(([kind, label]) => <option key={kind} value={kind}>{label}</option>)}
      </select></label>
      {error ? <div className="admin-inline-error" data-testid="merchant-expense-create-dispatch-error">派驻人员名单读取失败：{error}</div> : null}
      {value.recordId ? (
        <p className="admin-muted-action" data-testid="merchant-expense-create-dispatch-stock-hint">
          从本店库存领出的服装、物料请到库存台账登记给了谁，不要在这里再录，否则成本会算两次。
        </p>
      ) : null}
    </>
  );
}
