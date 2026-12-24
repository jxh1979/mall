// 文件版本：V0.14
import React from "react";
import { PermissionButton } from "../security/Can";
import { cnDate } from "../components/RowDetailDrawer";
import { useScopeDates } from "../hooks/useScopeBusinessDate";
import { cannotHandleHint } from "./configVersions";
import type { AdminPageProps } from "../types";

// FS-021-R3（BSM L1673「三个付账日为业务参数（全平台统一可配，初始为每月 5 日、15 日、25 日），各笔普通内部结算应付只在配置的付账日
// 中选定……系统在保存配置时校验：三个付账日中至少须有一个能满足该顺序」；第十八批裁决 87，财务可随时调整规则、已挂未付逐笔改；BSM L1597 非积分类商户账单异议期按项目可配、须同时配置上下限）。
// 提交后须另一位有权限的同事审批（提交人不得自审）。
const MANAGE = ["settlement.config.manage"];
const BASE = "/api/v1/settlement/internal-pay-days";
const ROUTE_LABELS: Record<string, string> = {
  ticket_distribution: "通票分账应付",
  merchant_fee: "商户费用汇总结算",
  turnover_rent: "营业额抽成租金",
  pass_drink_settlement: "通票送酒",
  partner_voucher: "内部价券结算",
  dispatch_commission_transfer: "派驻提成月结拨付",
  bar_payroll_transfer: "酒吧报酬月结拨付",
  former_payer_transfer: "原公司报酬往来",
  ticket_distribution_recovery: "通票分账追收",
  // 第十八批 DH 段第 395 条 E1-R17（追-54）：追溯补退的钱路一条规则（后端 InternalPayDayService.ROUTE_RETRO_ADJUSTMENT）。
  retro_adjustment: "追溯补退",
  platform_incentive_subsidy: "平台激励补贴",
  single_bar_service_fee: "单店门票综合服务费",
  compensation_fulfillment: "补偿新增履约结算",
  compensation_fulfillment_recovery: "补偿应付已付追收",
  parking_credit_cost: "停车抵免成本",
  // 第十八批 AI 段 214-R1、214-R2：组合通票各域份额的主体间往来（与后端 InternalPayDayService.ROUTES 同词表），须先定规则才能过账。
  pass_domain_share: "通票域间份额",
  pass_domain_direct_settlement: "通票指定店代付",
  pass_unverified_attribution: "通票到期未核销归属",
  // 第十八批 AZ 段 350-R1（BSM:1704「按三个付账日结清」）：通用卡消费结算，须先定规则才能月度入账。
  general_card_consume: "通用卡消费结算",
  // 第十八批 BR 段 357-R3（BSM:1673「游乐域内结算……付款落在三个付账日上」）：游乐域内结算，须先定规则才能月度入账。
  amusement_domain_settlement: "游乐域内结算",
};
const STATUS_LABELS: Record<string, string> = { pending: "待审批", approved: "已批准", rejected: "已驳回" };

type Rule = {
  id: string; kind: string; route?: string | null; firstPayDay?: number | null; secondPayDay?: number | null; thirdPayDay?: number | null;
  projectId?: string; minStatementDay?: number; maxStatementDay?: number;
  statementDay?: number | null; paySlot?: number | null; effectiveFrom?: string; status: string; reason?: string; submittedBy?: string;
  // 第 1135 条 1135-R8：本人能不能批准、驳回。
  canHandle?: boolean;
};

function sharesPassStatement(route?: string | null) {
  return route === "pass_drink_settlement" || route === "ticket_distribution_recovery";
}

function ruleText(rule: Rule): string {
  if (rule.kind === "pay_days") return `三个付账日：每月 ${rule.firstPayDay}/${rule.secondPayDay}/${rule.thirdPayDay} 日`;
  if (rule.kind === "salary") return `发薪日：次月 ${rule.statementDay} 日（综合体 ${rule.projectId}，范围 ${rule.minStatementDay} 至 ${rule.maxStatementDay} 日）`;
  const statement = sharesPassStatement(rule.route) ? "与通票分账共用出账日" : `次月 ${rule.statementDay} 日出账`;
  const scope = rule.projectId ? `（项目 ${rule.projectId}，出账日范围 ${rule.minStatementDay} 至 ${rule.maxStatementDay} 日）` : "";
  return `${ROUTE_LABELS[rule.route ?? ""] ?? rule.route}${scope}，${statement}，指定第 ${rule.paySlot} 个付账日`;
}

// 第十八批 CB 段第 398 条 398-R2（BSM:521「必须填写生效起始日期」）：onChanged＝异议期草案存完通知所在页刷新待复核队列。
export function InternalPayDaysPanel({ api, effectivePermissions, onChanged }:
  Pick<AdminPageProps, "api" | "effectivePermissions"> & { onChanged?: () => void }) {
  const [rules, setRules] = React.useState<Rule[]>([]);
  const [kind, setKind] = React.useState("route");
  const [route, setRoute] = React.useState("ticket_distribution");
  const [statementDay, setStatementDay] = React.useState("");
  const [project, setProject] = React.useState("");
  const [minimum, setMinimum] = React.useState("");
  const [maximum, setMaximum] = React.useState("");
  // 第 1102 条 1102-R3（BSM:1071）：发薪日按综合体填，借用出账日和上下限三格，最迟次月 15 日。
  const salary = kind === "salary";
  const dayName = salary ? "发薪日" : "出账日";
  const dayMax = salary ? 15 : 28;
  const scoped = salary || (kind === "route" && (route === "merchant_fee" || route === "turnover_rent"));
  const routeDates = useScopeDates(api, scoped ? project.trim() || null : null, null, scoped && !!project.trim());
  const [slot, setSlot] = React.useState("1");
  const [effectiveFrom, setEffectiveFrom] = React.useState("");
  const [days, setDays] = React.useState(["", "", ""]);
  const [reason, setReason] = React.useState("");
  const [policy, setPolicy] = React.useState({ projectId: "", workingDays: "", minDays: "", maxDays: "", effectiveFrom: "" });
  // 第十八批 DR 段第 622 条 622-R7、第 1139 条 1139-R4：日期框两头取所填项目的，全国通用的钱路取各综合体都允许的。
  const nationwideDates = useScopeDates(api, null, null, true);
  const businessDate = nationwideDates.businessDate;
  const projectDates = useScopeDates(api, policy.projectId.trim() || null, null, !!policy.projectId.trim());
  const ruleDates = scoped ? routeDates : nationwideDates;
  // 异议期项目留空＝账号自己的项目，页面不知道是哪家，只限不早于今天，超出范围由后端拒绝。
  const objectionDates = policy.projectId.trim() ? projectDates : { min: businessDate, max: undefined };
  const expired = (rule: Rule) => rule.kind !== "pay_days" && rule.status === "pending"
    && !!businessDate && !!rule.effectiveFrom && rule.effectiveFrom < businessDate;
  const [busy, setBusy] = React.useState(false);
  const [error, setError] = React.useState("");

  const reload = React.useCallback(async () => {
    const data = await api.get<Rule[]>(`${BASE}/rules`);
    setRules(Array.isArray(data) ? data : []);
  }, [api]);
  React.useEffect(() => { void reload().catch((e) => setError(e instanceof Error ? e.message : "付账日配置读取失败")); }, [reload]);

  async function run(action: () => Promise<unknown>) {
    setBusy(true);
    setError("");
    try {
      await action();
      await reload();
    } catch (e) {
      setError(e instanceof Error ? e.message : "提交失败");
    } finally {
      setBusy(false);
    }
  }

  function submitRule() {
    if (!reason.trim()) { setError("原因必填。"); return; }
    if (scoped && !project.trim()) { setError(salary ? "请填写综合体编号。" : "请填写计费项目编号。"); return; }
    if (scoped && (![statementDay, minimum, maximum].every(x => x && Number.isInteger(Number(x))) ||
        Number(minimum) < 1 || Number(maximum) > dayMax || Number(statementDay) < Number(minimum) || Number(statementDay) > Number(maximum))) {
      setError(`请同时填写${dayName}和上下限，范围为每月 1 至 ${dayMax} 日。`); return;
    }
    const body = salary
      ? { kind, projectId: project.trim(), statementDay: Number(statementDay), minStatementDay: Number(minimum), maxStatementDay: Number(maximum), effectiveFrom, reason: reason.trim() }
      : kind === "route"
      ? { kind, route, ...(scoped ? { projectId: project.trim(), minStatementDay: Number(minimum), maxStatementDay: Number(maximum) } : {}),
          ...(sharesPassStatement(route) ? {} : { statementDay: Number(statementDay) }),
          paySlot: Number(slot), effectiveFrom, reason: reason.trim() }
      : { kind, firstPayDay: Number(days[0]), secondPayDay: Number(days[1]), thirdPayDay: Number(days[2]), reason: reason.trim() };
    void run(() => api.post(`${BASE}/rules`, body));
  }

  function savePolicy() {
    if (policy.effectiveFrom.trim() === "") { setError("生效起始日期必填。"); return; }
    void run(async () => {
      await api.post(`${BASE}/objection-period`, {
        projectId: policy.projectId.trim() || undefined, workingDays: Number(policy.workingDays),
        minDays: Number(policy.minDays), maxDays: Number(policy.maxDays), effectiveFrom: policy.effectiveFrom,
      });
      onChanged?.();
    });
  }

  return (
    <div data-testid="internal-pay-days-panel">
      <p className="admin-muted-action">
        普通内部结算应付按「月结定格 → 账单出账 → 异议期届满 → 付账日」顺序付款：财务可随时调整各钱路指定的付账日。新规则只用于生效后新挂的账，已挂账的未付款项逐笔调整。
        付款到期日须晚于实际出账日。通票分账、赠饮与扣回同日出账，每店每月合发一条通知，各自的付账日可分别指定。
        指定日不满足顺序的顺延至本账期下一个满足的付账日，本账期均不满足的顺延至下一账期第一个满足的付账日。规则提交后须由另一名财务审批（最高权限本人提交的即批准）。
        发薪日按综合体填，不得晚于次月 15 日，遇休息日提前。
      </p>
      <div className="admin-table-scroll">
        <table className="admin-table" data-testid="internal-pay-day-rules">
          <thead><tr><th>配置</th><th>生效起始日</th><th>状态</th><th>原因</th><th>审批</th></tr></thead>
          <tbody>{rules.map((rule) => (
            <tr key={rule.id} data-testid={`internal-pay-day-rule-${rule.id}`}>
              <td>{ruleText(rule)}</td>
              <td>{rule.kind === "pay_days" && rule.status === "pending" ? "审批之日" : cnDate(rule.effectiveFrom)}</td>
              <td>{STATUS_LABELS[rule.status] ?? rule.status}{expired(rule) ? "（生效起始日已过，请驳回后重新提交）" : ""}</td>
              <td>{rule.reason ?? "—"}</td>
              <td>{rule.status === "pending" ? (<>
                <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid={`internal-pay-day-approve-${rule.id}`}
                  disabled={busy || expired(rule) || rule.canHandle === false} disabledHint={rule.canHandle === false ? cannotHandleHint(rule.projectId) : undefined} onClick={() => void run(() => api.post(`${BASE}/rules/${encodeURIComponent(rule.id)}/decision`, { decision: "approve" }))}>批准</PermissionButton>
                <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid={`internal-pay-day-reject-${rule.id}`}
                  disabled={busy || rule.canHandle === false} disabledHint={rule.canHandle === false ? cannotHandleHint(rule.projectId) : undefined} onClick={() => void run(() => api.post(`${BASE}/rules/${encodeURIComponent(rule.id)}/decision`, { decision: "reject" }))}>驳回</PermissionButton>
                {rule.canHandle === false ? <span className="admin-muted-action" data-testid={`internal-pay-day-handle-hint-${rule.id}`}>{cannotHandleHint(rule.projectId)}</span> : null}
              </>) : "—"}</td>
            </tr>
          ))}</tbody>
        </table>
      </div>
      <div className="admin-form-row" data-testid="internal-pay-day-form">
        <label>类别<select data-testid="internal-pay-day-kind" value={kind} onChange={(e) => setKind(e.target.value)}>
          <option value="route">钱路指派规则</option>
          <option value="pay_days">三个付账日</option>
          <option value="salary">发薪日</option>
        </select></label>
        {kind !== "pay_days" ? (<>
          {salary ? null : <label>钱路<select data-testid="internal-pay-day-route" value={route} onChange={(e) => setRoute(e.target.value)}>
            {Object.entries(ROUTE_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
          </select></label>}
          {scoped && <>
            <label>{salary ? "综合体编号" : "项目编号"}<input data-testid="internal-pay-day-project" value={project} onChange={e => setProject(e.target.value)} /></label>
            <label>{dayName}下限<input data-testid="internal-pay-day-statement-min" type="number" min={1} max={dayMax} value={minimum} onChange={e => setMinimum(e.target.value)} /></label>
            <label>{dayName}上限<input data-testid="internal-pay-day-statement-max" type="number" min={1} max={dayMax} value={maximum} onChange={e => setMaximum(e.target.value)} /></label>
            {salary ? null : <p>记账后商户即可查看明细。月结后按配置日汇总，付款日须在出账日之后且不早于异议期届满日。</p>}
          </>}
          {!salary && sharesPassStatement(route) ? <span>与通票分账共用出账日，请在通票分账应付规则中调整。</span> : (
            <label>次月{dayName}<input data-testid="internal-pay-day-statement-day" type="number" min={1} max={dayMax}
              value={statementDay} onChange={(e) => setStatementDay(e.target.value)} /></label>
          )}
          {salary ? null : <label>指定付账日<select data-testid="internal-pay-day-slot" value={slot} onChange={(e) => setSlot(e.target.value)}>
            <option value="1">第 1 个</option><option value="2">第 2 个</option><option value="3">第 3 个</option>
          </select></label>}
          <label>生效起始日<input data-testid="internal-pay-day-effective-from" type="date" min={ruleDates.min} max={ruleDates.max} value={effectiveFrom} onChange={(e) => setEffectiveFrom(e.target.value)} /></label>
        </>) : days.map((day, index) => (
          <label key={index}>第 {index + 1} 个付账日<input data-testid={`internal-pay-day-day-${index + 1}`} type="number" min={1} max={28} value={day}
            onChange={(e) => setDays((prev) => prev.map((v, i) => (i === index ? e.target.value : v)))} /></label>
        ))}
        <label>原因<input data-testid="internal-pay-day-reason" value={reason} onChange={(e) => setReason(e.target.value)} /></label>
        <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid="internal-pay-day-submit" disabled={busy} onClick={submitRule}>提交审批</PermissionButton>
      </div>
      <h4>非积分商户账单异议期（按项目）</h4>
      <p className="admin-muted-action">改动落草案，在待复核草案里复核转正后按生效起始日期生效（最高权限本人提交的即转正）。</p>
      <div className="admin-form-row" data-testid="internal-pay-day-objection-form">
        <label>项目<input data-testid="internal-pay-day-objection-project" value={policy.projectId} onChange={(e) => setPolicy({ ...policy, projectId: e.target.value })} placeholder="项目账号可留空＝本项目" /></label>
        <label>工作日数<input data-testid="internal-pay-day-objection-days" type="number" min={0} value={policy.workingDays} onChange={(e) => setPolicy({ ...policy, workingDays: e.target.value })} /></label>
        <label>下限<input data-testid="internal-pay-day-objection-min" type="number" min={0} value={policy.minDays} onChange={(e) => setPolicy({ ...policy, minDays: e.target.value })} /></label>
        <label>上限<input data-testid="internal-pay-day-objection-max" type="number" min={0} value={policy.maxDays} onChange={(e) => setPolicy({ ...policy, maxDays: e.target.value })} /></label>
        <label>生效起始日期<input data-testid="internal-pay-day-objection-effective-from" type="date" min={objectionDates.min} max={objectionDates.max} value={policy.effectiveFrom} onChange={(e) => setPolicy({ ...policy, effectiveFrom: e.target.value })} /></label>
        <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid="internal-pay-day-objection-save" disabled={busy} onClick={savePolicy}>保存异议期草案</PermissionButton>
      </div>
      {error ? <div className="admin-inline-error" data-testid="internal-pay-day-error">{error}</div> : null}
    </div>
  );
}
