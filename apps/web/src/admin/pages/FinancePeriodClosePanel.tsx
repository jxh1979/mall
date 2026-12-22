// 文件版本：V0.02
import React from "react";
import type { AdminPageProps } from "../types";
import { CnDatePicker } from "../components/CnDatePicker";
import { HighRiskConfirm } from "../components/HighRiskConfirm";
import { cnDate } from "../components/RowDetailDrawer";
import { KEY_VALUE_LABELS } from "../i18n/fieldLabels";
import { hasPermissions } from "../security/PermissionGate";
import { flowTypeText, personText } from "./FinanceFourFlowConfigPanel";

// 第十八批 Z 段第 188 条 188-R2（BSM:1803「封账由财务部门执行，条件是账目已算清楚、经确认无误、四流一致。」；PGM:664「跨主体与平台层面的财务工作——
// 三方对账、分账复核、封账、开票、付款执行、守恒校验不通过时的追查——由财务中心负责。」；第十八批裁决 41「财务中心按综合体＋月份在平台办理；只放行该月
// 每天五类数据都已最终、日结都已锁定的月份；……封账不能撤销，不另加拦截」）：后台「财务 → 对账差异」页的封账区块——填综合体编号、选月份，二次确认后封账；
// 下列已封账月份。持 finance.period_close.execute 才显示；被拒时原样显示后端中文提示。
// 第十八批 ET 段第 753 条 753-R4（BSM:1804「封账时对本期实际发生的每一类业务逐项核对，缺少生效配置、缺任一项核对结果或差异未清的，一律不得封账」）：
// 原「已核对四流一致」勾选框改成逐类核对单，本期发生了哪几类由系统判；已封账月份只读。
type PeriodClose = { id: string; projectId?: string; periodMonth?: string; closedBy?: string; closedAt?: string };
type SheetItem = {
  itemNo: number; name: string; method: string; result?: string | null; note?: string | null;
  checkedBy?: string | null; checkedByName?: string | null; checkedAt?: string | null;
};
type SheetType = { type: string; typeLabel: string; items: SheetItem[] };
type Sheet = { projectId: string; periodMonth: string; closed: boolean; missingConfig: string[]; types: SheetType[] };
type Props = Pick<AdminPageProps, "api" | "effectivePermissions">;

const CHECKS = "/api/v1/finance/period-closes/four-flow-checks";
const IMPACT = "封账由财务部门执行，条件是账目已算清楚、经确认无误、四流一致。";
const RESULT_LABELS = KEY_VALUE_LABELS.result ?? {};
const monthLabel = (value?: string) => (value ?? "—").replace(/^(\d{4})-(\d{2})$/, (_, y: string, m: string) => `${y}年${Number(m)}月`);

export function FinancePeriodClosePanel(props: Props) {
  return hasPermissions(props.effectivePermissions, ["finance.period_close.execute"]) ? <PeriodClosePanel {...props} /> : null;
}

function PeriodClosePanel({ api }: Props) {
  const [projectId, setProjectId] = React.useState("");
  const [month, setMonth] = React.useState("");
  // 离开综合体编号框才取核对单，不逐字请求。
  const [sheetProject, setSheetProject] = React.useState("");
  const [sheet, setSheet] = React.useState<Sheet | null>(null);
  const [rows, setRows] = React.useState<PeriodClose[]>([]);
  const [busy, setBusy] = React.useState(false);
  const [error, setError] = React.useState("");
  const [refresh, setRefresh] = React.useState(0);

  React.useEffect(() => {
    let alive = true;
    api.get<PeriodClose[]>("/api/v1/finance/period-closes")
      .then((items) => { if (alive) setRows(Array.isArray(items) ? items : []); })
      .catch((e: unknown) => { if (alive) setError(e instanceof Error ? e.message : "封账记录读取失败"); });
    return () => { alive = false; };
  }, [api, refresh]);

  React.useEffect(() => {
    if (!sheetProject || !month) return;
    let alive = true;
    setError("");
    api.get<Sheet>(`${CHECKS}?project_id=${encodeURIComponent(sheetProject)}&period_month=${month}`)
      .then((data) => { if (alive) setSheet(data); })
      .catch((e: unknown) => { if (alive) setError(e instanceof Error ? e.message : "四流核对单读取失败"); });
    return () => { alive = false; };
  }, [api, sheetProject, month, refresh]);

  function ready() {
    if (projectId.trim() && month) return true;
    setError("请填写综合体编号、选择月份"); return false;
  }
  async function closePeriod() {
    setBusy(true); setError("");
    try {
      await api.post("/api/v1/finance/period-closes", { projectId: projectId.trim(), periodMonth: month });
      setRefresh((n) => n + 1);
    } catch (e) { setError(e instanceof Error ? e.message : "封账失败"); }
    finally { setBusy(false); }
  }

  // 保存途中换了综合体或月份的，不拿旧单盖掉新单。
  const applySaved = (saved: Sheet) => setSheet((now) => (now?.projectId === saved.projectId && now.periodMonth === saved.periodMonth ? saved : now));
  // 改了综合体或月份、新核对单还没读到时，不显示上一张。
  const shown = sheet?.projectId === projectId.trim() && sheet.periodMonth === month ? sheet : null;
  return <section data-testid="finance-period-close-panel">
    <div className="admin-section-title">封账</div>
    <p className="admin-muted-action">按综合体＋月份封账：只放行该月每天五类数据都已最终、日结都已锁定的月份；本期每类业务的四流核对项都要核对通过；封账不能撤销。</p>
    <div className="admin-form-row">
      <label>综合体编号<input aria-label="综合体编号" data-testid="finance-period-close-project" value={projectId} onChange={(e) => setProjectId(e.target.value)} onBlur={() => setSheetProject(projectId.trim())} /></label>
      <label>月份<CnDatePicker mode="month" aria-label="封账月份" data-testid="finance-period-close-month" value={month} onChange={setMonth} /></label>
      <HighRiskConfirm label="封账" impact={IMPACT} disabled={busy} precheck={ready} onConfirm={() => void closePeriod()} data-testid="finance-period-close-submit" />
    </div>
    {error ? <p role="alert" data-testid="finance-period-close-error">{error}</p> : null}
    {shown ? <div data-testid="finance-four-flow-sheet">
      <h4>{monthLabel(shown.periodMonth)}四流核对单{shown.closed ? "（已封账，只读）" : ""}</h4>
      {shown.missingConfig.length > 0 ? <p className="admin-inline-error" data-testid="finance-four-flow-missing">以下本期发生的业务类型还没有已生效的四流核对配置：{shown.missingConfig.join("、")}</p> : null}
      {shown.types.length === 0 && shown.missingConfig.length === 0 ? <p className="admin-muted-action">该月没有需要四流核对的业务。</p> : null}
      {shown.closed ? null : <p className="admin-muted-action" data-testid="finance-four-flow-low-value">已按低价值登记的对账差异按规定带账进入下期，不算差异未清，在说明里写明即可。</p>}
      {shown.types.map((type) => <FourFlowType key={`${shown.projectId}:${shown.periodMonth}:${type.type}`} api={api} sheet={shown} type={type} onSaved={applySaved} />)}
    </div> : null}
    <div className="admin-table-scroll">
      <table className="admin-table" data-testid="finance-period-close-table">
        <thead><tr><th>月份</th><th>综合体</th><th>封账人</th><th>封账时间</th></tr></thead>
        <tbody>{rows.map((row) => <tr key={row.id} data-testid={`finance-period-close-row-${row.id}`}>
          <td>{monthLabel(row.periodMonth)}</td><td>{row.projectId ?? "—"}</td><td>{row.closedBy ?? "—"}</td><td>{cnDate(row.closedAt)}</td>
        </tr>)}</tbody>
      </table>
    </div>
  </section>;
}

function FourFlowType({ api, sheet, type, onSaved }: Pick<Props, "api"> & { sheet: Sheet; type: SheetType; onSaved: (sheet: Sheet) => void }) {
  const [edits, setEdits] = React.useState<Record<number, { result: string; note: string }>>({});
  const [busy, setBusy] = React.useState(false);
  const [error, setError] = React.useState("");
  const valueOf = (item: SheetItem) => edits[item.itemNo] ?? { result: item.result ?? "", note: item.note ?? "" };
  // 只交改动过的项：没动的一起交会把别人核对的项改记到自己名下。
  const results = type.items.map((item) => ({ item, result: valueOf(item).result, note: valueOf(item).note.trim() }))
    .filter(({ item, result, note }) => result && (result !== item.result || note !== (item.note ?? "")))
    .map(({ item, result, note }) => ({ itemNo: item.itemNo, name: item.name, method: item.method, result, note: note || null }));

  async function save() {
    setBusy(true); setError("");
    try {
      onSaved(await api.post<Sheet>(CHECKS, { projectId: sheet.projectId, periodMonth: sheet.periodMonth, type: type.type, results }));
      // 只清已提交的项：只写了说明、还没选结果的留着。
      setEdits((now) => Object.fromEntries(Object.entries(now).filter(([no]) => !results.some((r) => r.itemNo === Number(no)))));
    } catch (e) { setError(e instanceof Error ? e.message : "核对结果保存失败"); }
    finally { setBusy(false); }
  }

  return <div data-testid={`finance-four-flow-type-${type.type}`}>
    <h5>{flowTypeText(type.type, type.typeLabel)}</h5>
    <div className="admin-table-scroll">
      <table className="admin-table">
        <thead><tr><th>核对项</th><th>核对方法</th><th>结果</th><th>说明</th><th>核对人</th><th>核对时间</th></tr></thead>
        <tbody>{type.items.map((item) => {
          const value = valueOf(item);
          const edit = (change: Partial<typeof value>) => setEdits({ ...edits, [item.itemNo]: { ...value, ...change } });
          return <tr key={item.itemNo}>
            <td>{item.name}</td><td>{item.method}</td>
            <td>{sheet.closed ? RESULT_LABELS[item.result ?? ""] ?? "—" : <select aria-label={`${type.typeLabel}${item.name}的核对结果`} data-testid={`finance-four-flow-result-${type.type}-${item.itemNo}`}
              value={value.result} onChange={(e) => edit({ result: e.target.value })}>
              {item.result ? null : <option value="">请选择</option>}
              {["passed", "difference"].map((code) => <option key={code} value={code}>{RESULT_LABELS[code]}</option>)}
            </select>}</td>
            <td>{sheet.closed ? item.note ?? "—" : <input aria-label={`${type.typeLabel}${item.name}的说明`} data-testid={`finance-four-flow-note-${type.type}-${item.itemNo}`}
              value={value.note} onChange={(e) => edit({ note: e.target.value })} />}</td>
            <td>{personText(item.checkedByName, item.checkedBy)}</td><td>{cnDate(item.checkedAt)}</td>
          </tr>;
        })}</tbody>
      </table>
    </div>
    {sheet.closed ? null : <button type="button" className="admin-secondary-button" disabled={busy || results.length === 0} data-testid={`finance-four-flow-save-${type.type}`} onClick={() => void save()}>保存</button>}
    {error ? <p role="alert" className="admin-inline-error" data-testid={`finance-four-flow-error-${type.type}`}>{error}</p> : null}
  </div>;
}
