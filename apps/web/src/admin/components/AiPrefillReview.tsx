// 文件版本：V0.02
import React from "react";
import type { AdminApiClient, EffectivePermissionsState } from "../types";
import { PermissionButton, useCan } from "../security/Can";
import { AdminDataState } from "./AdminDataState";
import { CnDatePicker } from "./CnDatePicker";
import { HighRiskConfirm } from "./HighRiskConfirm";
import { cnDate } from "./RowDetailDrawer";

// 第 888 条 888-R3（BSM:1634「界面必须方便人工复核调整：建议值与现有值并排显示，由人工逐条确认或修改，全部确认后才能提交。AI 不可用时，照常由人工填写。」；
// 第 888 条「回车确认并跳到下一条、关掉再开从没确认的接着来」；规矩 98「全部逐条确认」，所以没有一次确认多条的按钮）：各录入页共用的 AI 预填按钮与逐条复核。
// 业务写入仍由页面调它原来的录入接口（submitRow），或把确认值填进原表单由人看过再保存（fillForm，888-R9），原权限、原审批不变。
const BASE = "/api/v1/ai-prefill/batches";

/** 单选的一项：原值和当时的中文名。 */
export type AiPrefillChoice = { value: string; label: string };
type FieldValue = string | number | AiPrefillChoice | null;
/** 一条里的一个字段：amount 是整数分，date 是年-月-日，number 是整数，choice 是单选（交原值）；value 先是建议值或现有值，确认后就是确认值。 */
export type AiPrefillField = {
  key: string; label: string; type: "text" | "amount" | "date" | "number" | "choice"; required: boolean; readOnly: boolean;
  current?: FieldValue; suggested?: FieldValue; value?: FieldValue;
};
export type AiPrefillRow = {
  rowKey: string; objectId?: string | null; title: string; fields: AiPrefillField[]; reason?: string | null;
  suggestStatus: "pending" | "suggested" | "none"; notice?: string | null; decision?: "accept" | "skip" | null; confirmedAt?: string | null;
  revision: number; unchanged: boolean; resultId?: string | null; optional?: boolean;
};
/** 各单选字段的可选项。 */
type Options = { fieldKey: string; choices: AiPrefillChoice[] }[];
/** 把行分成「小标题、行」几组，按给的次序画。 */
type Group = (rows: AiPrefillRow[]) => [string, AiPrefillRow[]][];
export type AiPrefillBatch = {
  id: string; status: "reviewing" | "submitting" | "done" | "abandoned"; ownerName: string; model?: string | null; pendingCount: number;
  /** 问过、没取到建议的候选条数；这些行不给页面。 */
  missingCount?: number; options?: Options; input?: Record<string, string> | null;
  rows: AiPrefillRow[]; confirmedAt?: string | null; createdAt?: string | null;
};
type Current = { canStart: boolean; cannotStartReason?: string | null; batch?: AiPrefillBatch | null };
type Decision = "accept" | "skip" | null;
/** 原录入接口已保存的一条。 */
type Saved = { batchId: string; rowKey: string; resultId: string };
/** 保存一条的人工决定；没存成的返回中文原因。 */
type Decide = (row: AiPrefillRow, decision: Decision, values?: Record<string, FieldValue>) => Promise<string | null>;

const messageOf = (error: unknown) => (error instanceof Error ? error.message : "操作失败，请稍后再试");
const amountText = (cent: FieldValue) => (Number(cent) / 100).toFixed(2);
const isChoice = (value: FieldValue | undefined): value is AiPrefillChoice => typeof value === "object" && value !== null;
/** 确认值框里先放的文字；单选只放还能选的，选项没了的要重新选。 */
function inputText(field: AiPrefillField, choices: AiPrefillChoice[]): string {
  const { value } = field;
  if (value == null) return "";
  if (isChoice(value)) return choices.some((one) => one.value === value.value) ? value.value : "";
  return field.type === "amount" ? amountText(value) : String(value);
}

function shownText(field: AiPrefillField, value: FieldValue): string {
  if (isChoice(value)) return value.label;
  if (field.type === "amount") return `${amountText(value)} 元`;
  return field.type === "date" ? cnDate(String(value)) : String(value);
}

/** 人填的文字换成接口要的值；填得不对的给中文原因。 */
function parseInput(field: AiPrefillField, text: string): { value: FieldValue } | { problem: string } {
  const raw = text.trim();
  if (!raw) return field.required ? { problem: `${field.type === "choice" ? "请选择" : "请填"}${field.label}` } : { value: null };
  if (field.type === "amount") {
    return /^\d+(\.\d{1,2})?$/.test(raw) ? { value: Math.round(Number(raw) * 100) } : { problem: `${field.label}须不小于 0、最多两位小数` };
  }
  if (field.type === "number") return /^\d+$/.test(raw) ? { value: Number(raw) } : { problem: `${field.label}须填整数` };
  return { value: raw };
}

const toSubmit = (row: AiPrefillRow) => row.decision === "accept" && !row.unchanged && !row.resultId;

function outcomeText(row: AiPrefillRow): string {
  if (!row.decision) return "没确认";
  if (row.decision === "skip") return "不要这条";
  if (row.unchanged) return "与现有相同，不提交";
  return row.resultId ? "已提交" : "已确认，还没提交";
}

function FieldList({ fields, of }: { fields: AiPrefillField[]; of: "current" | "suggested" | "value" }) {
  const filled = fields.filter((field) => field[of] != null);
  return filled.length === 0 ? <>—</> : <>{filled.map((field) => <div key={field.key}>{field.label}：{shownText(field, field[of]!)}</div>)}</>;
}

type RowProps = { row: AiPrefillRow; options?: Options; fetching: boolean; locked: boolean; error?: string; confirmer?: string; onDecide?: Decide };

const ReviewRow = React.memo(function ReviewRow({ row, options, fetching, locked, error, confirmer, onDecide }: RowProps) {
  // 只记人改过的字段：建议晚到时没改过的跟着更新，改过的不被盖掉。
  const [edits, setEdits] = React.useState<Record<string, string>>({});
  const [problem, setProblem] = React.useState("");
  const [busy, setBusy] = React.useState(false);
  const choicesOf = (field: AiPrefillField) => options?.find((one) => one.fieldKey === field.key)?.choices ?? [];
  const waiting = fetching && row.suggestStatus === "pending";
  const editable = onDecide && !row.decision ? row.fields.filter((field) => !field.readOnly) : [];
  const typed = editable.filter((field) => field.type !== "date");
  const focusField = typed.find((field) => field.suggested != null) ?? typed.find((field) => field.value == null) ?? typed[0];

  async function decide(decision: Decision) {
    if (!onDecide || busy) return;
    const values: Record<string, FieldValue> = {};
    if (decision === "accept") {
      for (const field of editable) {
        const parsed = parseInput(field, edits[field.key] ?? inputText(field, choicesOf(field)));
        if ("problem" in parsed) { setProblem(parsed.problem); return; }
        values[field.key] = parsed.value;
      }
    }
    setBusy(true);
    const failed = await onDecide(row, decision, decision === "accept" ? values : undefined);
    setBusy(false);
    setProblem(failed ?? "");
    if (!failed) setEdits({});
  }

  const button = (label: string, decision: Decision, disabled: boolean, focus = false) => (
    <button type="button" className="admin-row-detail-btn" data-prefill-focus={focus ? "" : undefined} aria-label={`${label}：${row.title}`} disabled={disabled || busy || locked}
      onClick={() => void decide(decision)}>{label}</button>
  );
  return (
    // 按住回车不放会一直重复发，焦点又会跳到下一条：只认按下的那一次，免得把没看过的也确认了。
    <tr data-prefill-row={row.rowKey} data-testid={`ai-prefill-row-${row.rowKey}`}
      onKeyDownCapture={(event) => { if (event.key === "Enter" && event.repeat) { event.preventDefault(); event.stopPropagation(); } }}>
      <td data-label="条目"><strong>{row.title}</strong>{row.notice ? <div className="admin-prefill-notice">{row.notice}</div> : null}</td>
      <td data-label="现有值"><FieldList fields={row.fields.filter((field) => field.current !== row.title)} of="current" /></td>
      <td data-label="建议值">{row.suggestStatus === "suggested" ? <FieldList fields={row.fields} of="suggested" />
        : row.suggestStatus === "pending" ? (fetching ? "正在取建议" : "还没取建议") : onDecide ? "没有建议，请自己填" : "没有建议"}</td>
      <td data-label="理由">{row.reason || "—"}</td>
      <td data-label="确认值">
        {editable.map((field) => {
          const value = edits[field.key] ?? inputText(field, choicesOf(field));
          const change = (next: string) => setEdits({ ...edits, [field.key]: next });
          const name = `${row.title} ${field.label}`;
          const box = {
            "aria-label": name, value, disabled: locked || waiting, "data-prefill-focus": field === focusField ? "" : undefined,
            onChange: (event: React.ChangeEvent<HTMLInputElement | HTMLSelectElement>) => change(event.target.value),
            onKeyDown: (event: React.KeyboardEvent) => {
              // 中文输入法正在组字时的回车是选字，不算确认（部分浏览器只给 keyCode 229）。
              if (event.key !== "Enter" || event.nativeEvent.isComposing || event.keyCode === 229) return;
              event.preventDefault();
              void decide("accept");
            },
          };
          return (
            <label key={field.key}><span>{field.label}{field.type === "amount" ? "（元）" : ""}</span>
              {field.type === "date" ? <CnDatePicker value={value} onChange={change} disabled={locked || waiting} aria-label={name} />
                : field.type === "choice" ? <select {...box}><option value="">请选择</option>
                    {choicesOf(field).map((one) => <option key={one.value} value={one.value}>{one.label}</option>)}</select>
                : <input {...box} inputMode={field.type === "amount" ? "decimal" : field.type === "number" ? "numeric" : undefined} />}
            </label>
          );
        })}
        {editable.length === 0 ? (row.decision === "accept" ? <FieldList fields={row.fields.filter((field) => !field.readOnly)} of="value" /> : "—") : null}
      </td>
      <td data-label={onDecide ? "操作" : "结果"}>
        {onDecide && !row.decision ? <>{button("确认", "accept", waiting, !focusField)} {button("不要这条", "skip", false)}</> : (
          <>
            <div>{outcomeText(row)}</div>
            {!onDecide && row.confirmedAt ? <div>确认人 {confirmer}，{cnDate(row.confirmedAt)}</div> : null}
            {onDecide && !row.resultId ? button("改回未确认", null, false) : null}
          </>
        )}
        {problem || error ? <div role="alert" className="admin-prefill-problem">{problem || error}</div> : null}
      </td>
    </tr>
  );
});

/** 逐条复核表：一条一行，现有值与建议值并排。不给 onDecide 就是只读，另写确认人与确认时刻。 */
export function AiPrefillTable({ rows, options, group, fetching = false, locked = false, errors, confirmer, onDecide }: {
  rows: AiPrefillRow[]; options?: Options; group?: Group; fetching?: boolean; locked?: boolean; errors?: Record<string, string>; confirmer?: string; onDecide?: Decide;
}) {
  return (
    <table className="admin-table admin-prefill-table" data-testid="ai-prefill-table">
      <thead><tr><th>条目</th><th>现有值</th><th>建议值</th><th>理由</th><th>确认值</th><th>{onDecide ? "操作" : "结果"}</th></tr></thead>
      <tbody>{(group?.(rows) ?? [["", rows] as const]).map(([title, members]) => (
        <React.Fragment key={title}>
          {title ? <tr><th scope="rowgroup" role="rowheader" colSpan={6}>{title}</th></tr> : null}
          {members.map((row) => (
            <ReviewRow key={row.rowKey} row={row} options={options} fetching={fetching} locked={locked} error={errors?.[row.rowKey]} confirmer={confirmer} onDecide={onDecide} />
          ))}
        </React.Fragment>
      ))}</tbody>
    </table>
  );
}

/** 起始区：把文字粘进来再取建议。 */
export function AiPrefillPaste({ hint, label, max, busy, onStart }: { hint: string; label: string; max: number; busy: boolean; onStart: (text: string) => void }) {
  const [text, setText] = React.useState("");
  return (
    <div>
      <p className="admin-muted-action">{hint}</p>
      <div className="admin-form-grid">
        <label><span>{label}</span><textarea aria-label={label} rows={8} maxLength={max} value={text} onChange={(event) => setText(event.target.value)} /></label>
      </div>
      <div className="admin-form-row">
        <button type="button" disabled={busy || !text.trim()} onClick={() => onStart(text)}>{busy ? "正在建批" : "开始取建议"}</button>
      </div>
    </div>
  );
}

const NOT_REPORTED = "已保存，但 AI 预填没记上，请打开这批点放弃";

/** 原表单保存成功后调一次，把待交的行报成已提交；返回空串，没报上返回要告诉人的话。 */
export type AiPrefillReport = (resultId: string) => Promise<string>;

type Props = {
  api: AdminApiClient;
  effectivePermissions: EffectivePermissionsState;
  /** 同该页原来的新建或保存入口。 */
  permissions: string[];
  scene: string;
  /** 预填的对象（如哪家提供方）；还没选定为空，按钮变灰写 noTargetHint。 */
  target: string | null;
  noTargetHint: string;
  /** 没有做到一半的批次时显示的起始区：勾选条目或粘贴文字，然后调 create。 */
  start: (create: (body: Record<string, unknown>) => void, busy: boolean) => React.ReactNode;
  /** 调一次页面原来的录入接口，返回保存成功的编号；与 fillForm 二选一。 */
  submitRow?: (row: AiPrefillRow, idempotencyKey: string) => Promise<string>;
  /** 把确认了的行填进页面原来的表单，由人看过再点原来的保存；保存成功后页面调 report。 */
  fillForm?: (rows: AiPrefillRow[], input: Record<string, string>, report: AiPrefillReport) => void | Promise<void>;
  onSubmitted?: () => void;
  group?: Group;
  /** 按钮名，默认「AI 预填」。 */
  label?: string;
  /** 敏感页登记这一次看到了哪些条目。 */
  onRowsViewed?: (rows: AiPrefillRow[]) => void;
};

export function AiPrefillReview(props: Props) {
  // 换了对象就是另一批，整个重来。
  return <Review key={`${props.scene}|${props.target ?? ""}`} {...props} />;
}

function Review({ api, effectivePermissions, permissions, scene, target, noTargetHint, start, submitRow, fillForm, onSubmitted, group, label = "AI 预填",
  onRowsViewed }: Props) {
  const allowed = useCan(effectivePermissions, permissions);
  const [current, setCurrent] = React.useState<Current | null>(null);
  const [open, setOpen] = React.useState(false);
  const [batch, setBatch] = React.useState<AiPrefillBatch | null>(null);
  const [fetching, setFetching] = React.useState(false);
  const [busy, setBusy] = React.useState(false);
  const [error, setError] = React.useState("");
  const [rowErrors, setRowErrors] = React.useState<Record<string, string>>({});
  const root = React.useRef<HTMLDivElement>(null);
  const progress = React.useRef<HTMLButtonElement>(null);
  // 取建议的循环编号：关掉、离开或重取时加一，旧循环回来就停。
  const loop = React.useRef(0);
  // 这次取建议期间人已经处理过的行，晚到的取建议回包不能盖掉它们。
  const handled = React.useRef(new Set<string>());
  // 已保存、回报没到的：再提交、再改、放弃之前先补回报，否则会另存一份或记成没提交。
  const saved = React.useRef(new Set<Saved>());
  // 待移焦点：从哪一条起往后找没确认的（空串＝从头），null＝不移。
  const focusFrom = React.useRef<string | null>(null);

  const loadCurrent = React.useCallback(async () => {
    const found = await api.get<Current>(`${BASE}/current?${new URLSearchParams({ scene, target: target ?? "" }).toString()}`);
    setCurrent(found);
    return found;
  }, [api, scene, target]);

  React.useEffect(() => {
    if (!allowed || !target) return;
    loadCurrent().catch((loadError) => setCurrent({ canStart: false, cannotStartReason: messageOf(loadError) }));
  }, [allowed, target, loadCurrent]);
  React.useEffect(() => () => { loop.current += 1; }, []);

  const batchId = batch?.id;
  const submitting = batch?.status === "submitting";
  React.useEffect(() => {
    if (batch) onRowsViewed?.(batch.rows);
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [batchId]);

  const moveFocus = React.useCallback(() => {
    if (focusFrom.current === null || !batch) return;
    const shown = group ? group(batch.rows).flatMap(([, members]) => members) : batch.rows;
    const from = Math.max(0, shown.findIndex((row) => row.rowKey === focusFrom.current));
    const next = [...shown.slice(from), ...shown.slice(0, from)].find((row) => !row.decision && !(fetching && row.suggestStatus === "pending"));
    // 剩下的都还在取建议：等取到了再移过去。
    if (!next && fetching) return;
    focusFrom.current = null;
    // 人已经去填页面别处了，不抢焦点。
    const active = document.activeElement;
    if (active && active !== document.body && !root.current?.contains(active)) return;
    const row = next ? root.current?.querySelector(`[data-prefill-row="${next.rowKey}"]`) : null;
    (row?.querySelector<HTMLElement>("[data-prefill-focus]") ?? progress.current)?.focus();
  }, [batch, fetching, group]);
  React.useEffect(moveFocus, [moveFocus]);

  /** 换成服务端回的批次；内容没变的行沿用原对象，几百条时不必整表重画。取到建议后行数会变，按行键找。 */
  function apply(next: AiPrefillBatch, keep: ReadonlySet<string> = new Set()) {
    setBatch((old) => {
      if (old?.id !== next.id) return next;
      const had = new Map(old.rows.map((row) => [row.rowKey, row]));
      return {
        ...next,
        options: JSON.stringify(old.options) === JSON.stringify(next.options) ? old.options : next.options,
        rows: next.rows.map((row) => {
          const mine = had.get(row.rowKey);
          return mine && (keep.has(row.rowKey) || JSON.stringify(mine) === JSON.stringify(row)) ? mine : row;
        }),
      };
    });
  }

  async function fetchSuggestions(id: string, retryMissing = false) {
    const mine = ++loop.current;
    setFetching(true);
    setError("");
    try {
      let left = true;
      for (let body: Record<string, unknown> = retryMissing ? { retryMissing } : {}; left; body = {}) {
        handled.current = new Set();
        const next = await api.post<AiPrefillBatch>(`${BASE}/${id}/suggest`, body);
        if (loop.current !== mine) return;
        apply(next, handled.current);
        left = next.pendingCount > 0;
      }
    } catch (fetchError) {
      if (loop.current === mine) setError(messageOf(fetchError));
    } finally {
      if (loop.current === mine) setFetching(false);
    }
  }

  function review(next: AiPrefillBatch) {
    focusFrom.current = "";
    setRowErrors({});
    setBatch(next);
    if (next.pendingCount > 0) void fetchSuggestions(next.id);
  }

  async function openReview() {
    setError("");
    try {
      const found = await loadCurrent();
      if (!found.batch && !found.canStart) return;
      setOpen(true);
      if (found.batch) review(found.batch);
    } catch (openError) {
      setError(messageOf(openError));
    }
  }

  function close() {
    loop.current += 1;
    setFetching(false);
    setOpen(false);
    setBatch(null);
    setError("");
    loadCurrent().catch(() => undefined);
  }

  async function run(work: () => Promise<void>) {
    setBusy(true);
    setError("");
    try { await work(); } catch (workError) { setError(messageOf(workError)); } finally { setBusy(false); }
  }

  async function report(one: Saved) {
    const next = await api.post<AiPrefillBatch>(`${BASE}/${one.batchId}/submitted`, { rowKeys: [one.rowKey], resultId: one.resultId });
    saved.current.delete(one);
    apply(next);
    setRowErrors((old) => ({ ...old, [one.rowKey]: "" }));
    return next;
  }

  /** 补回报这一批的，返回最新批次；没有要补的返回空。 */
  async function reportSaved() {
    let next: AiPrefillBatch | undefined;
    for (const one of saved.current) if (one.batchId === batchId) next = await report(one);
    return next;
  }

  const create = (body: Record<string, unknown>) => void run(async () => review(await api.post<AiPrefillBatch>(BASE, { scene, target, ...body })));
  const abandon = () => void run(async () => {
    if ((await reportSaved())?.status !== "done") await api.post(`${BASE}/${batchId}/abandon`, {});
    close();
  });

  const decide = React.useCallback<Decide>(async (row, decision, values) => {
    try {
      // 这条其实已经保存成功：补上回报就是已提交，不能再改。
      if ((await reportSaved())?.rows.find((one) => one.rowKey === row.rowKey)?.resultId) return null;
      const next = await api.put<AiPrefillRow>(`${BASE}/${batchId}/rows/${encodeURIComponent(row.rowKey)}`, { decision, ...(values ? { values } : {}) });
      handled.current.add(row.rowKey);
      focusFrom.current = row.rowKey;
      setBatch((old) => old && {
        ...old,
        rows: old.rows.map((mine) => (mine.rowKey === row.rowKey ? next : mine)),
        // 人先处理掉的不再去问 AI，没问过的个数跟着减，否则都填完了还不能提交。
        pendingCount: old.pendingCount - (next.suggestStatus !== "pending" && old.rows.some((mine) => mine.rowKey === row.rowKey && mine.suggestStatus === "pending") ? 1 : 0),
      });
      setRowErrors((old) => ({ ...old, [row.rowKey]: "" }));
    } catch (decideError) {
      return messageOf(decideError);
    }
    if (submitting) {
      // 提交中改动会让整批退回复核中或直接做完，这个接口只回这一条，重取批次。
      try { apply(await api.get<AiPrefillBatch>(`${BASE}/${batchId}`)); } catch (reloadError) { setError(messageOf(reloadError)); }
    }
    return null;
  }, [api, batchId, submitting]);

  const submit = () => void run(async () => {
    let now: AiPrefillBatch;
    setRowErrors({});
    try {
      now = (await reportSaved()) ?? batch!;
      // 停在提交中的也要再请后端重读现有值。
      if (now.status !== "done") apply(now = await api.post<AiPrefillBatch>(`${BASE}/${batchId}/submit`, {}));
    } catch (submitError) {
      // 现有值刚被别人改过的几条已退回未确认，重取出来让人重看。
      focusFrom.current = "";
      await api.get<AiPrefillBatch>(`${BASE}/${batchId}`).then((next) => apply(next), () => undefined);
      throw submitError;
    }
    const due = now.rows.filter(toSubmit);
    if (fillForm) {
      // 等返回时人已经换了对象（如另选了模板）：不填进别的表单，这批停在提交中，回来再点就行。
      if (!root.current) return;
      const rowKeys = due.map((row) => row.rowKey);
      if (due.length > 0) {
        await fillForm(now.rows.filter((row) => row.decision === "accept"), now.input ?? {}, async (resultId) => {
          try { await api.post(`${BASE}/${now.id}/submitted`, { rowKeys, resultId }); return ""; } catch { return NOT_REPORTED; }
        });
      }
      close();
      return;
    }
    const failed: Record<string, string> = {};
    for (const row of due) {
      try {
        // 编号带确认次数：同一次确认重交不会重复建，改过再交是新的一次。
        const one = { batchId: now.id, rowKey: row.rowKey, resultId: await submitRow!(row, `${batchId}-${row.rowKey}-${row.revision}`) };
        saved.current.add(one);
        await report(one);
      } catch (rowError) {
        failed[row.rowKey] = messageOf(rowError);
        setRowErrors({ ...failed });
      }
    }
    onSubmitted?.();
    const count = Object.keys(failed).length;
    if (count > 0) throw new Error(`有 ${count} 条没提交成功，原因写在那一条上；可以改回未确认、改好再确认，或直接再点提交，已提交成功的不会重复提交`);
  });

  const rows = batch?.rows ?? [];
  const left = rows.filter((row) => !row.decision).length;
  const done = batch?.status === "done";
  // 候选行没问过 AI 的不在表里，只在个数里。
  const pending = batch?.pendingCount ?? 0;
  const unasked = pending - rows.filter((row) => !row.decision && row.suggestStatus === "pending").length;
  const noSuggestion = batch?.missingCount ?? 0;
  const missing = !fetching && (pending > 0 || noSuggestion > 0 || rows.some((row) => !row.decision && row.suggestStatus !== "suggested"));
  return (
    <div ref={root} data-testid="ai-prefill" onFocusCapture={() => { focusFrom.current = null; }}>
      <PermissionButton permissionsState={effectivePermissions} permissions={permissions} data-testid="ai-prefill-open"
        disabled={open || !target || !(current?.canStart || current?.batch)}
        disabledHint={open ? undefined : !target ? noTargetHint : current ? current.cannotStartReason ?? undefined : "正在查能不能用 AI 预填"}
        onClick={() => void openReview()}>{label}</PermissionButton>
      {open ? (
        <section className="admin-preview admin-prefill-panel" data-testid="ai-prefill-panel" aria-label="AI 预填逐条复核">
          <p className="admin-muted-action">建议由本机 AI 给出，只供参考。逐条确认或修改，全部确认后才能提交；提交后仍按原来的审批办。</p>
          {batch ? (
            <>
              <div className="admin-form-row admin-prefill-bar">
                <div role="status">
                  <button type="button" className="admin-secondary-button" ref={progress} data-testid="ai-prefill-progress" onClick={() => { focusFrom.current = ""; moveFocus(); }}>
                    {done ? `这批 ${rows.length} 条都处理完了` : left > 0 || unasked > 0
                      ? `已确认 ${rows.length - left} 条${left > 0 ? `，还有 ${left} 条没确认` : ""}${unasked > 0 ? `，${unasked} 条还没问过 AI` : ""}`
                      : `${rows.length} 条都确认完了，要提交 ${rows.filter(toSubmit).length} 条`}
                  </button>
                </div>
                {done ? null : (
                  <>
                    <PermissionButton permissionsState={effectivePermissions} permissions={permissions} data-testid="ai-prefill-submit"
                      disabled={busy || fetching || left > 0 || pending > 0} disabledHint={left > 0 ? `还有 ${left} 条没确认，全部确认后才能提交`
                        : fetching ? "正在取建议" : pending > 0 ? `还有 ${pending} 条没问过 AI，请点「没有建议的再试一次」` : undefined} onClick={submit}>
                      {fillForm ? "填到表单里" : busy ? "正在提交" : "提交"}</PermissionButton>
                    {missing ? <button type="button" className="admin-secondary-button" data-testid="ai-prefill-retry" disabled={busy} onClick={() => void fetchSuggestions(batch.id, true)}>
                      没有建议的再试一次</button> : null}
                    <HighRiskConfirm label="放弃这批" impact="已确认、还没提交的内容不会提交" irreversible={false} disabled={busy}
                      data-testid="ai-prefill-abandon" onConfirm={abandon} />
                  </>
                )}
                <button type="button" className="admin-secondary-button" data-testid="ai-prefill-close" disabled={busy} onClick={close}>关闭</button>
              </div>
              {!done && !fetching && noSuggestion > 0
                ? <p className="admin-prefill-notice">有 {noSuggestion} 个权限没取到建议，请在勾选区自己核对，或点「没有建议的再试一次」</p> : null}
              <AiPrefillTable rows={rows} options={batch.options} group={group} fetching={fetching} locked={busy} errors={rowErrors} confirmer={batch.ownerName} onDecide={done ? undefined : decide} />
            </>
          ) : (
            <>
              {start(create, busy)}
              <button type="button" className="admin-secondary-button" data-testid="ai-prefill-close" disabled={busy} onClick={close}>关闭</button>
            </>
          )}
        </section>
      ) : null}
      {error ? <p className="admin-inline-error" role="alert" data-testid="ai-prefill-error">{error}</p> : null}
    </div>
  );
}

const STATUS_LABELS: Record<AiPrefillBatch["status"], string> = { reviewing: "复核中", submitting: "提交中", done: "已完成", abandoned: "已放弃" };

/** 只读查看一批（PGM:899「谁发起、谁审批、结果是什么，都要能查到」）；看不了的写后端给的中文原因。 */
export function AiPrefillBatchView({ api, batchId, onViewed }: { api: AdminApiClient; batchId: string; onViewed?: () => void }) {
  const [batch, setBatch] = React.useState<AiPrefillBatch | null>(null);
  const [error, setError] = React.useState<string | null>(null);
  React.useEffect(() => {
    let live = true;
    api.get<AiPrefillBatch>(`${BASE}/${encodeURIComponent(batchId)}`).then(
      (found) => { if (live) { setBatch(found); onViewed?.(); } },
      (loadError) => { if (live) setError(messageOf(loadError)); },
    );
    return () => { live = false; };
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [api, batchId]);
  return (
    <AdminDataState loading={!batch && !error} error={error}>
      {batch ? (
        <div data-testid="ai-prefill-batch-view">
          <p>发起人 {batch.ownerName}；{cnDate(batch.createdAt)} 发起；{STATUS_LABELS[batch.status]}；模型 {batch.model ?? "—"}</p>
          <AiPrefillTable rows={batch.rows} confirmer={batch.ownerName} />
        </div>
      ) : null}
    </AdminDataState>
  );
}
