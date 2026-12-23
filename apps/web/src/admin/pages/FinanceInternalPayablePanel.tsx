// 文件版本：V0.10
import React from "react";
import { ApiError } from "../../shared/apiError";
import { useScopeBusinessDate } from "../hooks/useScopeBusinessDate";
import type { AdminPageProps, FinanceLedgerRow } from "../types";
import { PermissionButton } from "../security/Can";
import { cnDate } from "../components/RowDetailDrawer";

// FS-021-R5（BSM L1683；ENUM L253 内部应付执行状态）：普通内部结算应付的付款时点与执行状态，财务登记已发起（在途）、
// 明确失败（付款失败待处理，注明原因与预计重付时间，不迟于下一个付账日）与资金不足顺延；到账仍走上方「登记核销」，成功才结清。
// 补偿新增履约结算（FS-012）同为普通内部结算钱路（与 InternalPayDaysPanel.ROUTE_LABELS、后端 InternalPayDayService.ROUTES 同词表）。
// 第十八批 AI 段 214-R1、214-R2：组合通票域间份额、餐饮零售代付（负额时为应付）、到期未核销归属三个钱路的应付同样登记执行状态。
// 第十八批 AV 段 310-R1（ENUM:252「押金退还付款状态按「内部应付执行状态」条执行」）：退租押金退还应付同样登记执行状态；它不受三个付账日约束，
// 没有异议截止与指定付账日，也不出资金不足顺延。
const ROUTES_WITH_UNSCHEDULED_ITEMS = new Set(["pass_drink_settlement", "partner_voucher", "dispatch_commission_transfer", "bar_payroll_transfer"]);
export const INTERNAL_PAYABLE_ROUTES = new Set([...ROUTES_WITH_UNSCHEDULED_ITEMS, "ticket_distribution", "platform_incentive_subsidy", "single_bar_service_fee", "compensation_fulfillment",
  "pass_domain_share", "pass_domain_direct_settlement", "pass_unverified_attribution", "deposit_refund",
  // 第十八批 AZ 段 350-R1（BSM:1704）：通用卡消费结算应付同为普通内部结算应付。
  "general_card_consume",
  // 第十八批 BR 段 357-R3（BSM:1673）：游乐公司对游乐商户的游乐域内结算应付同为普通内部结算应付。
  "amusement_domain_settlement",
  // 第 889 条：员工换公司后新公司付给原公司的往来同为普通内部结算应付。
  "former_payer_transfer"]);
const PAY = ["finance.payment.register"];
// 第 828 条（BSM:1684）：收款方是公司的，由归属该公司、持日结锁定权限的人（公司财务负责人）审批更换收款账户，后端核归属。
const COMPANY_FINANCE_LEAD = ["finance.daily_close.lock"];

type Attempt = { id: string; status: string; accountChangeId?: string | null };
// 第十八批 AZ 段 358-R1（BSM:1683「处理路径为原路重付，或更换收款账户后重付」）：收款方财务负责人已审批的换账户单。
type AccountChange = { id: string; newAccountRef: string; reason: string; approvedAt: string };
type Execution = {
  executionStatus: string; inTransit: boolean; visibleAt?: string; objectionDeadline?: string; designatedPayDay?: string; dueDate?: string;
  configuredPayDays?: number[] | null; failureReason?: string | null; expectedRepayDate?: string | null; attempts: Attempt[]; accountChanges?: AccountChange[];
  companyPayee?: boolean;
};
const approvedDay = (at: string) =>
  new Date(at).toLocaleDateString("zh-CN", { timeZone: "Asia/Shanghai", year: "numeric", month: "long", day: "numeric" });
type Props = Pick<AdminPageProps, "api" | "effectivePermissions" | "setActionResult"> & { row: FinanceLedgerRow; onChanged: () => void };

export function executionLabel(status: string, inTransit: boolean): string {
  if (status === "settled") return "已结清";
  if (status === "reversed") return "已冲正";
  if (status === "failed_pending") return "付款失败待处理";
  return inTransit ? "待付（银行在途）" : "待付";
}

export function FinanceInternalPayablePanel({ api, effectivePermissions, setActionResult, row, onChanged }: Props) {
  const [state, setState] = React.useState<Execution | null>();
  const [bankRef, setBankRef] = React.useState("");
  const [month, setMonth] = React.useState("");
  const [day, setDay] = React.useState("");
  const [original, setOriginal] = React.useState(false);
  const [failure, setFailure] = React.useState("");
  const [repayDate, setRepayDate] = React.useState("");
  const [note, setNote] = React.useState("");
  const [payeeAccount, setPayeeAccount] = React.useState("");
  const [payeeReason, setPayeeReason] = React.useState("");
  const [busy, setBusy] = React.useState(false);
  const [error, setError] = React.useState("");
  const base = `/api/v1/finance/internal-payables/${encodeURIComponent(row.id)}`;

  const reload = React.useCallback(async () => {
    setState(await api.get<Execution>(base));
  }, [api, base]);
  React.useEffect(() => {
    void reload().catch((e) => {
      // 外部伙伴券和历史未排期的单据与内部应付共用来源，仍保留它们原来的付款入口。
      if (e instanceof ApiError && e.detailCode === "INTERNAL_PAYABLE_NOT_SCHEDULED" && ROUTES_WITH_UNSCHEDULED_ITEMS.has(row.sourceType ?? "")) {
        setState(null);
      } else {
        setError(e instanceof Error ? e.message : "付款执行状态读取失败");
      }
    });
  }, [reload, row.sourceType]);
  const today = useScopeBusinessDate(api, null, null, !!state?.configuredPayDays?.length);
  if (state === null) return null;
  const visible = state?.visibleAt
    ? new Intl.DateTimeFormat("sv-SE", { timeZone: "Asia/Shanghai" }).format(new Date(state.visibleAt)) : "";
  const minMonth = (visible > (today ?? "") ? visible : today)?.slice(0, 7);
  const unavailable = (value: string) => {
    const date = month + "-" + value.padStart(2, "0");
    return !!month && (date <= visible || date < (today ?? ""));
  };

  async function run(action: string, path: string, body: Record<string, unknown>) {
    setBusy(true);
    setError("");
    try {
      const result = await api.post(path, body);
      setActionResult({ action, status: "recorded", ledgerItemId: row.id, result });
      setOriginal(false);
      setMonth("");
      setDay("");
      setPayeeAccount("");
      setPayeeReason("");
      await reload();
      onChanged();
    } catch (e) {
      setError(e instanceof Error ? e.message : "登记失败");
      // 被拒多半是页面开着时别人已改动（如收款方又批了新账户），重新读取后才选得到提示里说的那一张。
      void reload().catch(() => {});
    } finally {
      setBusy(false);
    }
  }

  const inTransitAttempt = state?.attempts.find((a) => a.status === "initiated");
  // 358-R1：换账户只在付款失败待处理时审批，有审批即收款方要求改付新账户；选空＝原收款账户（原路重付）。
  // 第 802 条：只认最近批准的一张，它付过一次后更早的也不再提供。
  const latestChange = state?.accountChanges?.at(-1);
  const change = state?.attempts.some((attempt) => attempt.accountChangeId === latestChange?.id) ? undefined : latestChange;
  const payAccount = original ? "" : change?.id ?? "";
  return (
    <div className="admin-panel" data-testid="internal-payable-panel">
      <h4>付款执行</h4>
      <div data-testid="internal-payable-status">执行状态：{state ? executionLabel(state.executionStatus, state.inTransit) : "—"}</div>
      <div>异议截止：{cnDate(state?.objectionDeadline)}　指定付账日：{cnDate(state?.designatedPayDay)}　当前付款日：{cnDate(state?.dueDate)}</div>
      {state?.executionStatus === "failed_pending" ? (
        <div>失败原因：{state.failureReason ?? "—"}　预计重付：{cnDate(state.expectedRepayDate)}</div>
      ) : null}
      <div className="admin-form-row">
        <label>银行流水号<input data-testid="internal-payable-bank-ref" value={bankRef} onChange={(e) => setBankRef(e.target.value)} /></label>
        {change ? (
          <label>付款账户<select data-testid="internal-payable-account" value={payAccount} onChange={(e) => setOriginal(!e.target.value)}>
            <option value={change.id}>新账户 {change.newAccountRef}（{approvedDay(change.approvedAt)} 审批，{change.reason}）</option>
            <option value="">原收款账户（原路重付）</option>
          </select></label>
        ) : null}
        <PermissionButton permissionsState={effectivePermissions} permissions={PAY} data-testid="internal-payable-initiate"
          disabled={busy || !state || state.inTransit || state.executionStatus === "settled" || state.executionStatus === "reversed"}
          onClick={() => void run("internal_payment_initiated", `${base}/payment-attempts`,
            { bankRef: bankRef.trim() || undefined, accountChangeId: payAccount || undefined })}>
          登记已发起付款
        </PermissionButton>
      </div>
      {state?.companyPayee && state.executionStatus === "failed_pending" ? (
        <div className="admin-form-row">
          <label>新收款账户<input data-testid="internal-payable-payee-account" value={payeeAccount} onChange={(e) => setPayeeAccount(e.target.value)} maxLength={256} /></label>
          <label>原因<input data-testid="internal-payable-payee-account-reason" value={payeeReason} onChange={(e) => setPayeeReason(e.target.value)} maxLength={500} /></label>
          <PermissionButton permissionsState={effectivePermissions} permissions={COMPANY_FINANCE_LEAD} data-testid="internal-payable-payee-account-submit"
            disabled={busy || !payeeAccount.trim() || !payeeReason.trim()}
            onClick={() => void run("merchant_zone_payee_account_approved", `${base}/account-change`,
              { newAccountRef: payeeAccount.trim(), reason: payeeReason.trim() })}>
            收款公司财务负责人审批更换收款账户
          </PermissionButton>
        </div>
      ) : null}
      {inTransitAttempt ? (
        <div className="admin-form-row">
          <label>失败原因<input data-testid="internal-payable-failure-reason" value={failure} onChange={(e) => setFailure(e.target.value)} /></label>
          <label>预计重付日<input data-testid="internal-payable-repay-date" type="date" value={repayDate} onChange={(e) => setRepayDate(e.target.value)} /></label>
          <PermissionButton permissionsState={effectivePermissions} permissions={PAY} data-testid="internal-payable-fail"
            disabled={busy || !failure.trim() || !repayDate}
            onClick={() => void run("internal_payment_failed", `${base}/payment-attempts/${encodeURIComponent(inTransitAttempt.id)}/failure`,
              { failureReason: failure.trim(), expectedRepayDate: repayDate })}>
            登记明确失败
          </PermissionButton>
        </div>
      ) : null}
      {state?.configuredPayDays?.length && !state.inTransit && state.executionStatus !== "settled" && state.executionStatus !== "reversed" ? (
        <div className="admin-form-row">
          <label>付账月份<input type="month" data-testid="internal-payable-choose-month" value={month} min={minMonth}
            onChange={(e) => { setMonth(e.target.value); setDay(""); }} /></label>
          <label>指定付账日<select data-testid="internal-payable-choose-day" value={day} onChange={(e) => setDay(e.target.value)}>
            <option value="">请选择</option>
            {state.configuredPayDays.map((d) => <option key={d} value={d} disabled={unavailable(String(d))}>{d} 日</option>)}
          </select></label>
          <PermissionButton permissionsState={effectivePermissions} permissions={PAY} data-testid="internal-payable-change-day"
            disabled={busy || !month || !day || unavailable(day)}
            onClick={() => void run("internal_payment_pay_day_changed", `${base}/pay-day`,
              { designatedPayDay: `${month}-${day.padStart(2, "0")}` })}>仅修改本笔付账日</PermissionButton>
          <span>指定日须晚于实际出账日，未过异议期或遇非银行工作日会自动顺延，以当前付款日为准。</span>
        </div>
      ) : null}
      {row.sourceType === "deposit_refund" ? null : (
        <div className="admin-form-row">
          <label>说明<input data-testid="internal-payable-funds-note" value={note} onChange={(e) => setNote(e.target.value)} placeholder="账上资金不足" /></label>
          <PermissionButton permissionsState={effectivePermissions} permissions={PAY} data-testid="internal-payable-funds-insufficient"
            disabled={busy || !note.trim() || !state || state.inTransit || state.executionStatus === "settled" || state.executionStatus === "reversed"}
            onClick={() => void run("internal_payment_postponed", `${base}/funds-insufficient`, { note: note.trim() })}>
            资金不足顺延至下一个付账日
          </PermissionButton>
        </div>
      )}
      {error ? <div className="admin-inline-error" data-testid="internal-payable-error">{error}</div> : null}
    </div>
  );
}
