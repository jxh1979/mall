// 文件版本：V0.01
import React from "react";
import type { AdminPageProps } from "../types";
import { CnDatePicker } from "../components/CnDatePicker";
import { cnDate } from "../components/RowDetailDrawer";
import { KEY_VALUE_LABELS } from "../i18n/fieldLabels";
import { PermissionButton } from "../security/Can";
import { hasPermissions } from "../security/PermissionGate";

// 第十八批 ET 段第 753 条 753-R4（BSM:1804「四流的四个核对项及各自的核对方法，由财务按业务类型逐类配置，经审批后生效」；BSM:521「每次改动生成新版本，必须填写
// 生效起始日期……审批通过后按指定日期生效」；第十八批裁决 65 业务类型由系统按来源固定）：后台「财务 → 对账差异」页的封账四流核对配置区块——全平台一套，
// 逐类填四个核对项与方法，整份提交经直接上级批准后按生效日起用；没批的由提交人本人或最高权限撤回（规矩 48）。持 finance.four_flow_config.manage 才显示。
type TypeItems = { type: string; items: Array<{ name: string; method: string }> };
type Version = {
  id: string; types: TypeItems[]; effectiveFrom: string; status: string; submittedBy: string; submittedByName?: string | null; submittedAt: string;
  decidedBy?: string | null; decidedByName?: string | null; decidedAt?: string | null;
};
type Configs = { current?: Version | null; versions?: Version[]; types?: Array<{ type: string; typeLabel: string }> };
type Props = Pick<AdminPageProps, "api" | "user" | "effectivePermissions">;

const BASE = "/api/v1/finance/four-flow-configs";
const MANAGE = ["finance.four_flow_config.manage"];
const WITHDRAW_HINT = "只有提交人本人或最高权限能撤回";
const STATUS_LABELS: Record<string, string> = { pending_review: "审批中", approved: "已批准", rejected: "已驳回", withdrawn: "已撤回" };

/** 人名写「姓名（账号）」（规矩 40），取不到姓名的只写账号。 */
export const personText = (name?: string | null, id?: string | null) => (name ? `${name}（${id}）` : id ?? "—");

/** 类型名旁写明数取自哪边：「酒吧」（日结）与「酒吧账单挂账」（台账）是两件事，分别核。 */
export const flowTypeText = (type: string, label = "—") =>
  `${label}（${type === "stored_value_topup" ? "按充值流水" : KEY_VALUE_LABELS.source_stream?.[type] ? "按日结汇总" : "按应收应付台账"}）`;

// 预填取生效日最晚的已批准版本，不取今天生效的，免得把已批、还没到生效日的改动丢掉。
const latestApproved = (versions: Version[] = []) => versions.filter((v) => v.status === "approved")
  .sort((a, b) => b.effectiveFrom.localeCompare(a.effectiveFrom) || (b.decidedAt ?? "").localeCompare(a.decidedAt ?? ""))[0];

export function FinanceFourFlowConfigPanel(props: Props) {
  return hasPermissions(props.effectivePermissions, MANAGE) ? <FourFlowConfigPanel {...props} /> : null;
}

function FourFlowConfigPanel({ api, user, effectivePermissions }: Props) {
  const isMaster = user.id === "usr_master_authority" && user.username === "master-authority";
  const [configs, setConfigs] = React.useState<Configs>({});
  const [draft, setDraft] = React.useState<TypeItems[]>([]);
  // 默认今天（北京日历日，与后端同一口径）。
  const [effectiveFrom, setEffectiveFrom] = React.useState(() => new Intl.DateTimeFormat("en-CA", { timeZone: "Asia/Shanghai" }).format(new Date()));
  const [reason, setReason] = React.useState("");
  const [busy, setBusy] = React.useState(false);
  const [error, setError] = React.useState("");

  const load = React.useCallback(async () => {
    const data = (await api.get<Configs | null>(BASE)) ?? {};
    setConfigs(data);
    return data;
  }, [api]);
  React.useEffect(() => {
    load().then((data) => {
      const base = latestApproved(data.versions);
      if (!base) return;
      setDraft(base.types.map(({ type, items }) => ({ type, items })));
      // 默认生效日不早于它的生效日，否则新版到那天又被它盖回去。
      setEffectiveFrom((today) => (base.effectiveFrom > today ? base.effectiveFrom : today));
    }).catch((e: unknown) => setError(e instanceof Error ? e.message : "封账四流核对配置读取失败"));
  }, [load]);

  async function write(path: string, body: Record<string, unknown>, fallback: string) {
    setBusy(true); setError("");
    try { await api.post(path, body); await load(); return true; }
    catch (e) { setError(e instanceof Error ? e.message : fallback); return false; }
    finally { setBusy(false); }
  }
  async function submit() {
    if (await write(BASE, { types: draft, effectiveFrom, reason }, "提交失败")) setReason("");
  }
  function setItem(type: string, index: number, change: Partial<TypeItems["items"][number]>) {
    setDraft((rows) => rows.map((row) => (row.type === type
      ? { ...row, items: row.items.map((item, i) => (i === index ? { ...item, ...change } : item)) } : row)));
  }

  const catalog = configs.types ?? [];
  const typeText = (type: string) => flowTypeText(type, catalog.find((option) => option.type === type)?.typeLabel);
  const current = configs.current;

  return <section data-testid="four-flow-config-panel" aria-label="封账四流核对配置">
    <div className="admin-section-title">封账四流核对配置</div>
    <p className="admin-muted-action">四流的四个核对项及各自的核对方法，按业务类型逐类配置，全平台一套；提交后由直接上级批准，自生效起始日期起用。业务类型由系统按来源列出，不能自己增减。</p>
    <div data-testid="four-flow-config-current">
      {current ? <details>
        <summary>今天生效的配置：{cnDate(current.effectiveFrom)}起，共 {current.types.length} 类</summary>
        <div className="admin-table-scroll">
          <table className="admin-table">
            <thead><tr><th>业务类型</th><th>核对项</th><th>核对方法</th></tr></thead>
            <tbody>{current.types.flatMap(({ type, items }) => items.map((item, i) => <tr key={`${type}-${i}`}>
              <td>{typeText(type)}</td><td>{item.name}</td><td>{item.method}</td>
            </tr>))}</tbody>
          </table>
        </div>
      </details> : "还没有已生效的配置。"}
    </div>
    {draft.map(({ type, items }) => <fieldset key={type} data-testid={`four-flow-config-type-${type}`}>
      <legend>{typeText(type)}</legend>
      {items.map((item, i) => <div key={i} className="admin-form-grid">
        <label>第 {i + 1} 个核对项<input data-testid={`four-flow-config-name-${type}-${i + 1}`} value={item.name} onChange={(e) => setItem(type, i, { name: e.target.value })} /></label>
        <label>核对方法<textarea rows={2} data-testid={`four-flow-config-method-${type}-${i + 1}`} value={item.method} onChange={(e) => setItem(type, i, { method: e.target.value })} /></label>
      </div>)}
      <button type="button" className="admin-secondary-button" data-testid={`four-flow-config-remove-${type}`}
        onClick={() => setDraft((rows) => rows.filter((row) => row.type !== type))}>去掉这一类</button>
    </fieldset>)}
    <div className="admin-form-row">
      <label>加一类业务<select data-testid="four-flow-config-add" value=""
        onChange={(e) => setDraft([...draft, { type: e.target.value, items: Array.from({ length: 4 }, () => ({ name: "", method: "" })) }])}>
        <option value="">请选择业务类型</option>
        {catalog.filter((option) => !draft.some((row) => row.type === option.type)).map((option) => <option key={option.type} value={option.type}>{typeText(option.type)}</option>)}
      </select></label>
      <label>生效起始日期<CnDatePicker aria-label="四流核对配置生效起始日期" data-testid="four-flow-config-from" value={effectiveFrom} onChange={setEffectiveFrom} /></label>
      <label>理由<input data-testid="four-flow-config-reason" value={reason} onChange={(e) => setReason(e.target.value)} /></label>
      <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} disabled={busy} data-testid="four-flow-config-submit" onClick={() => void submit()}>提交新版本</PermissionButton>
    </div>
    {error ? <p role="alert" className="admin-inline-error" data-testid="four-flow-config-error">{error}</p> : null}
    <div className="admin-table-scroll">
      <table className="admin-table" data-testid="four-flow-config-versions">
        <thead><tr><th>生效起始日期</th><th>状态</th><th>提交人</th><th>提交时间</th><th>审批人</th><th>审批时间</th><th>操作</th></tr></thead>
        <tbody>{(configs.versions ?? []).map((v) => {
          const mine = v.submittedBy === user.id || isMaster;
          return <tr key={v.id} data-testid={`four-flow-config-version-${v.id}`}>
            <td>{cnDate(v.effectiveFrom)}</td><td>{STATUS_LABELS[v.status] ?? "状态待核实"}</td>
            <td>{personText(v.submittedByName, v.submittedBy)}</td><td>{cnDate(v.submittedAt)}</td>
            <td>{personText(v.decidedByName, v.decidedBy)}</td><td>{cnDate(v.decidedAt)}</td>
            <td>{v.status === "pending_review" ? <>
              <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} disabled={busy || !mine} data-testid={`four-flow-config-withdraw-${v.id}`}
                onClick={() => void write(`${BASE}/${encodeURIComponent(v.id)}/withdraw`, {}, "撤回失败")}>撤回</PermissionButton>
              {mine ? null : <span className="admin-muted-action">{WITHDRAW_HINT}</span>}
            </> : null}</td>
          </tr>;
        })}</tbody>
      </table>
    </div>
  </section>;
}
