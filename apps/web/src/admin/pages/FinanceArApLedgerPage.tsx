// 文件版本：V0.27
import React from "react";
import { FinancePayrollPaymentPanel } from "./FinancePayrollPaymentPanel";
import { FinanceRefundPanel } from "./FinanceRefundPanel";
import { FinanceInternalPayablePanel, INTERNAL_PAYABLE_ROUTES } from "./FinanceInternalPayablePanel";
import { FinanceRetroBadDebtPanel } from "./FinanceRetroBadDebtPanel";
import { PaymentConfirmationPanel } from "./PaymentConfirmationPanel";
import { AdminDataState } from "../components/AdminDataState";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { HighRiskConfirm } from "../components/HighRiskConfirm";
import { useServerPagedRows } from "../hooks/useServerPagedRows";
import { useSelectedRow } from "../hooks/useSelectedRow";
import { TablePager } from "../components/TablePager";
import { useSortedRows } from "../components/useSortedRows";
import type { AdminPageProps, FinanceLedgerRow } from "../types";
import { saveDownloadedFile, type PagedResult } from "../client/adminClient";
import { formatBusinessStatus } from "../i18n/statusLabels";
import { KEY_VALUE_LABELS } from "../i18n/fieldLabels";
import { RowDetailDrawer, cnDate, type RowDetailField } from "../components/RowDetailDrawer";
import { MetricDetailLink, useMetricKpiValue } from "../components/MetricDetailEntry";
import { useCan } from "../security/Can";

// 后端写权限码（与 FinanceController.requirePermission 对齐）
const PAYMENT_PERMISSION = "finance.payment.register";
const PAGE_SIZE = 10;
const PAYMENT_METHODS = Object.entries(KEY_VALUE_LABELS.payment_method ?? {});

// 排序指示符修复：共享 useSortedRows 的「↕」在当前 UI 字体下渲染成冒号状（表头看起来是「凭证:」）。
// ponytail: 本页改用 ▲/▼ 且仅在已排序列显示（键盘可排序与 aria-sort 由 thProps 保证）；

// 凭证号：后端 ar-ap-items 返回 item_no（camel 后 itemNo）；billNo/sourceDoc 仅作旧数据兜底。
function voucherNo(row: FinanceLedgerRow): string {
  return row.itemNo ?? row.billNo ?? row.sourceDoc ?? row.id;
}

// ar_ap 来源类型中文标签：第十八批 AV 段 317-R1 起与登记核销结果区共用字段值表 KEY_VALUE_LABELS.source_type（与后端 AR_AP_SOURCE_TYPE_LABELS 同名），
// 只维护一处；未知值原样回显不吞值。
function sourceTypeLabel(v?: string): string {
  return v ? (KEY_VALUE_LABELS.source_type?.[v] ?? v) : "—";
}

// 金额列：分转元两位小数（等宽数字由 tabular-nums 保证），缺失不伪造。
function centToYuan(cent: number | undefined): string {
  if (cent === undefined || cent === null || Number.isNaN(Number(cent))) return "—";
  return new Intl.NumberFormat("zh-CN", { minimumFractionDigits: 2, maximumFractionDigits: 2 }).format(Number(cent) / 100);
}

// 第十八批 AM 段第 241 条 241-R9（第十八批裁决 69「付款方是平台主体的应收，登记收款前也须付款确认」）：付款方是平台主体、记成应收的来源
// （同后端 PaymentConfirmationService.PLATFORM_PAYER_RECEIVABLE_SOURCES），与应付一样可勾选发起付款确认。
const PLATFORM_PAYER_RECEIVABLE_SOURCES = new Set(["pass_domain_share", "pass_domain_direct_settlement", "bar_payroll_transfer", "dispatch_commission_transfer",
  "compensation_fulfillment_recovery", "ticket_distribution_recovery", "saved_bottle_remedy_recovery", "general_card_consume",
  "amusement_domain_settlement",   // 第十八批 BR 段 357-R3：游乐域内结算跨月撤销的追收应收，付款方是游乐公司
  "media_performance_settlement",   // 第 926 条：演出结算付清后改低，多付部分的应收，付款方是传媒公司
  "former_payer_transfer"]);   // 第 889 条：新公司替原公司补发的，付款方是原公司

// 第十八批 AM 段第 241 条 241-R2（BSM:1803；第十八批裁决 68「同收款方、同类型、同综合体可勾选合发；工资、退款、赔付按单发起」）：未结清、非冲正的
// 应付可勾选（工资在下方工资面板逐人发起；分红留存待释放不可付），应收只限上述来源。
function confirmable(row: FinanceLedgerRow): boolean {
  if (!((row.unpaidAmountCent ?? 0) > 0) || row.status === "reversed") return false;
  const source = row.sourceType ?? "";
  return row.direction === "payable" ? source !== "staff_payroll" && source !== "dividend_reserve_withheld"
    : row.direction === "receivable" && PLATFORM_PAYER_RECEIVABLE_SOURCES.has(source);
}

// 第十八批 DH 段第 395 条 EC-R10 八（EC-Q5a-1、EC-Q5a-2「随时能点」）：只有离职员工提成追收、未收>0、未红冲的行出「转坏账」（判法同 confirmable）。
function badDebtable(row: FinanceLedgerRow): boolean {
  return row.sourceType === "staff_retro_recovery" && (row.unpaidAmountCent ?? 0) > 0 && row.status !== "reversed";
}

export function FinanceArApLedgerPage({ api, setActionResult, setGlobalError, effectivePermissions, navigateTo, user }: AdminPageProps) {
  const [refundsOpen, setRefundsOpen] = React.useState(false);
  const [amount, setAmount] = React.useState("");
  const [paymentMethod, setPaymentMethod] = React.useState("");
  const [formError, setFormError] = React.useState("");
  const [submitting, setSubmitting] = React.useState(false);
  const [exporting, setExporting] = React.useState(false);
  // 搜索输入草稿（即时搜索降级：输入不触发请求，回车/点查询才 search() 提交跳回第 1 页）。
  const [draft, setDraft] = React.useState("");
  // 行明细抽屉：整行可点 → 该单据完整字段（方向/金额/来源/状态/日期，枚举中文·金额¥·日期中文）。
  const [detail, setDetail] = React.useState<{ title: string; fields: RowDetailField[] } | null>(null);
  // 241-R2：勾选合发付款确认的款项（同方向、同往来方、同来源即同支付类型；同综合体与应收的收款门店由后端核）。
  const [picked, setPicked] = React.useState<FinanceLedgerRow[]>([]);
  // EC-R10 八：转坏账弹框；撤销转坏账只给最高权限会话（判法同 TicketingPoliciesPage）。
  const [badDebtOpen, setBadDebtOpen] = React.useState(false);
  const canWriteOff = useCan(effectivePermissions, ["finance.ar_ap.manage"]);
  const isMaster = user?.id === "usr_master_authority" && user?.username === "master-authority";

  const fetchPage = React.useCallback(
    (page: number, size: number, keyword: string): Promise<PagedResult<FinanceLedgerRow>> => {
      const params = new URLSearchParams({ page: String(page), size: String(size) });
      if (keyword.trim()) params.set("keyword", keyword.trim());
      return api.getPaged<FinanceLedgerRow>(`/api/v1/finance/ar-ap-items?${params.toString()}`);
    },
    [api],
  );

  const ledger = useServerPagedRows<FinanceLedgerRow>(fetchPage, PAGE_SIZE, {
    onError: setGlobalError,
    fallbackMessage: "应收应付台账读取失败",
  });
  const { setSelectedId, selected } = useSelectedRow(ledger.rows);

  // 第四批接线（指标登记簿方案A）：应收欠费余额/应付欠款余额 as-of 卡走统一明细端点（本页原无余额汇总，此为余额出口）。
  // 端点失败（含无 analytics.dashboard.view 的财务账号）→ 显示「—」并隐藏「完整明细」入口（本页无本地全量余额可回退）。
  const arBalanceKpi = useMetricKpiValue(api, "finance.ar_balance", {});
  const apBalanceKpi = useMetricKpiValue(api, "finance.ap_balance", {});

  // ponytail: 排序仅作用于当前服务端页的 rows（后端 ar-ap-items 未预埋排序参数）。
  // 升级路径：后端加 sort/order 参数后，把 sort.key/direction 传入 fetchPage 即可改为全局排序。
  const sort = useSortedRows(ledger.rows, {
    voucher: (row) => voucherNo(row),
    direction: (row) => row.direction,
    dueDate: (row) => row.dueDate,
    status: (row) => row.status,
  });

  function submitSearch() {
    ledger.search(draft);
  }

  function togglePick(row: FinanceLedgerRow) {
    setPicked((current) => (current.some((item) => item.id === row.id) ? current.filter((item) => item.id !== row.id) : [...current, row]));
  }

  function pickable(row: FinanceLedgerRow) {
    const first = picked[0];
    return confirmable(row) && (!first || picked.some((item) => item.id === row.id)
      || (first.counterpartyId === row.counterpartyId && first.sourceType === row.sourceType && first.direction === row.direction));
  }

  function validatePayment() {
    if (!selected?.id) {
      setFormError("请先在台账中选择要核销/调账的凭证。");
      return false;
    }
    if (selected.sourceType === "staff_payroll") {
      setFormError("工资请使用下方工资银行付款入口。");
      return false;
    }
    const numericAmount = Number(amount);
    if (!Number.isFinite(numericAmount) || numericAmount <= 0) {
      setFormError("核销金额必须是大于 0 的数字。");
      return false;
    }
    if (!paymentMethod) {
      setFormError("请选择收付方式。");
      return false;
    }
    setFormError("");
    return true;
  }

  async function submitPayment() {
    if (!selected?.id) {
      setFormError("请先在台账中选择要核销/调账的凭证。");
      return;
    }
    if (selected.sourceType === "staff_payroll") {
      setFormError("工资请使用下方工资银行付款入口。");
      return false;
    }
    const numericAmount = Number(amount);
    setSubmitting(true);
    setFormError("");
    setGlobalError(null);
    try {
      const result = await api.post<{ item?: { status?: string } }>(`/api/v1/finance/ar-ap-items/${selected.id}/payments`, {
        amountCent: Math.round(numericAmount * 100),
        paymentMethod,
      });
      setActionResult({ action: "ledger_payment", status: result?.item?.status, ledgerItemId: selected.id, result });
      ledger.reload();
    } catch (actionError) {
      const message = actionError instanceof Error ? actionError.message : "核销/调账登记失败";
      setFormError(message);
      setGlobalError(message);
      setActionResult({ action: "ledger_payment", status: "failed", message });
    } finally {
      setSubmitting(false);
    }
  }


  // 第 23 条 23-R3（PGM:687）：下载服务端生成的带密码 PDF；结果区只记已导出，不放数据行。
  async function exportLedger() {
    if (!api.getFile) return;
    setExporting(true);
    setFormError("");
    setGlobalError(null);
    try {
      saveDownloadedFile(await api.getFile("/api/v1/finance/ar-ap-items/export"));
      setActionResult({ action: "ledger_export", status: "exported", message: "已导出（带密码的 PDF），打开密码请到「我的导出」查看" });
    } catch (actionError) {
      const message = actionError instanceof Error ? actionError.message : "应收应付导出失败";
      setFormError(message);
      setGlobalError(message);
      setActionResult({ action: "ledger_export", status: "failed", message });
    } finally {
      setExporting(false);
    }
  }

  function openLedgerDetail(row: FinanceLedgerRow) {
    setDetail({
      title: `台账单据明细 · ${voucherNo(row)}`,
      fields: [
        { label: "凭证", value: voucherNo(row) },
        { label: "方向", value: formatBusinessStatus(row.direction ?? "receivable") },
        { label: "往来单位", value: row.counterparty ?? row.counterpartyId ?? "—" },
        { label: "来源单据", value: row.sourceDoc ?? row.sourceId ?? "—" },
        // 第十八批 DH 段第 395 条 E1-R17、EC-R6（追-64）：追溯补付、追收、冲回行另列款项名；来源类型仍写类别中文名。
        ...(row.displayLabel ? [{ label: "款项名称", value: row.displayLabel }] : []),
        { label: "来源类型", value: sourceTypeLabel(row.sourceType) },
        { label: "总额", value: `¥${centToYuan(row.amountCent)}` },
        { label: "已收/已付", value: `¥${centToYuan(row.paidAmountCent)}` },
        { label: "未收/未付", value: `¥${centToYuan(row.unpaidAmountCent)}` },
        { label: "到期日", value: !row.dueDate && row.sourceType === "dealer_order" ? "待合同约定事件确定" : cnDate(row.dueDate) },
        { label: "状态", value: formatBusinessStatus(row.status) },
        { label: "单据号", value: row.id },
      ],
    });
  }

  const empty = !ledger.loading && ledger.total === 0 && ledger.keyword === "";

  return (
    <section data-testid="finance-ledger-page">
      <AdminPageHeader title="应收应付台账" description="完整台账支持应收、应付、部分核销、余额。" />
      <div className="admin-kpi-grid" data-testid="finance-ledger-summary">
        <div className="admin-kpi-card"><span>应收欠费余额（元）</span><strong className="admin-kpi-value--text" data-testid="finance-ledger-kpi-ar">{arBalanceKpi.status === "ready" && arBalanceKpi.value !== null ? centToYuan(arBalanceKpi.value) : "—"}</strong><small>逾期未清·期末时点{arBalanceKpi.status === "ready" ? <MetricDetailLink navigateTo={navigateTo} metric="finance.ar_balance" testid="finance-ledger-metric-detail-ar" /> : null}</small></div>
        <div className="admin-kpi-card"><span>应付欠款余额（元）</span><strong className="admin-kpi-value--text" data-testid="finance-ledger-kpi-ap">{apBalanceKpi.status === "ready" && apBalanceKpi.value !== null ? centToYuan(apBalanceKpi.value) : "—"}</strong><small>逾期未清·期末时点{apBalanceKpi.status === "ready" ? <MetricDetailLink navigateTo={navigateTo} metric="finance.ap_balance" testid="finance-ledger-metric-detail-ap" /> : null}</small></div>
      </div>
      <AdminDataState loading={ledger.loading} error={ledger.error} empty={empty} onRetry={ledger.reload}>
        <div className="admin-form-row">
          <label>核销金额（元）<input data-testid="finance-payment-amount" type="number" min={0} step="0.01" value={amount} onChange={(event) => setAmount(event.target.value)} placeholder="如 100.00" /></label>
          <label>收付方式<select data-testid="finance-payment-method" value={paymentMethod} onChange={(event) => setPaymentMethod(event.target.value)}><option value="">请选择</option>{PAYMENT_METHODS.map(([value, label]) => <option key={value} value={value}>{label}</option>)}</select></label>
          <HighRiskConfirm
            label="登记核销"
            impact="将对选中凭证写入部分核销/调账并落库留痕，影响应收应付余额和后续对账。"
            disabled={submitting || selected?.sourceType === "staff_payroll"}
            precheck={validatePayment}
            onConfirm={() => void submitPayment()}
            permissionsState={effectivePermissions}
            permissions={[PAYMENT_PERMISSION]}
            data-testid="finance-payment-submit"
          />
          <button type="button" data-testid="finance-export" disabled={exporting} onClick={() => void exportLedger()}>{exporting ? "导出中" : "导出台账"}</button>
        </div>
        {selected?.sourceType === "staff_payroll" ? <FinancePayrollPaymentPanel key={selected.id} api={api} effectivePermissions={effectivePermissions} setActionResult={setActionResult} row={selected} onChanged={ledger.reload} /> : null}
        {selected?.direction === "payable" && INTERNAL_PAYABLE_ROUTES.has(selected.sourceType ?? "")
          ? <FinanceInternalPayablePanel key={selected.id} api={api} effectivePermissions={effectivePermissions} setActionResult={setActionResult} row={selected} onChanged={ledger.reload} />
          : null}
        {selected?.sourceType === "staff_retro_recovery"
          ? <FinanceRetroBadDebtPanel key={selected.id} api={api} effectivePermissions={effectivePermissions} setActionResult={setActionResult} row={selected}
            open={badDebtOpen && canWriteOff && badDebtable(selected)} isMaster={isMaster} onClose={() => setBadDebtOpen(false)} onChanged={ledger.reload} />
          : null}
        {picked[0] ? <PaymentConfirmationPanel key={picked[0].id} api={api} effectivePermissions={effectivePermissions} setActionResult={setActionResult}
          objectType="ar_ap_item" objectId={picked[0].id} createPath="/api/v1/finance/ar-ap-payment-confirmations" permission={PAYMENT_PERMISSION}
          extraBody={{ arApItemIds: picked.map((row) => row.id) }}
          summary={`已勾选 ${picked.length} 笔，未收/未付合计 ¥${centToYuan(picked.reduce((sum, row) => sum + (row.unpaidAmountCent ?? 0), 0))}`} /> : null}
        {formError ? <div data-testid="finance-ledger-error" className="admin-inline-error">{formError}</div> : null}
        <div className="admin-list-toolbar" data-testid="finance-ledger-filter">
          <input
            data-testid="finance-ledger-search"
            value={draft}
            onChange={(event) => setDraft(event.target.value)}
            onKeyDown={(event) => { if (event.key === "Enter") submitSearch(); }}
            aria-label="搜索凭证 / 往来单位 / 方向 / 状态 / 来源（回车查询）"
            placeholder="搜索凭证 / 往来单位 / 方向 / 状态 / 来源（回车查询）"
          />
          <button type="button" data-testid="finance-ledger-search-submit" onClick={submitSearch}>查询</button>
          <span className="admin-muted-action" data-testid="finance-ledger-filter-count">{ledger.keyword ? `"${ledger.keyword}" 命中 ${ledger.total} 条` : `共 ${ledger.total} 条`}</span>
        </div>
        {ledger.total === 0 && ledger.keyword !== "" ? (
          <div className="admin-state admin-empty" data-testid="finance-ledger-filter-empty">无匹配凭证</div>
        ) : (
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="finance-ledger-table">
            <thead><tr><th>选择</th><th>付款确认</th><th className="admin-sort-th" data-testid="finance-ledger-sort-voucher" onClick={() => sort.toggle("voucher")} {...sort.thProps("voucher")}>凭证{sort.indicator("voucher")}</th><th>往来单位</th><th className="admin-sort-th" data-testid="finance-ledger-sort-direction" onClick={() => sort.toggle("direction")} {...sort.thProps("direction")}>方向{sort.indicator("direction")}</th><th>金额（未收 / 总额，元）</th><th className="admin-sort-th" data-testid="finance-ledger-sort-due-date" onClick={() => sort.toggle("dueDate")} {...sort.thProps("dueDate")}>到期日{sort.indicator("dueDate")}</th><th className="admin-sort-th" data-testid="finance-ledger-sort-status" onClick={() => sort.toggle("status")} {...sort.thProps("status")}>状态{sort.indicator("status")}</th><th>详情</th></tr></thead>
            <tbody>{sort.sorted.map((row) => (
              <tr key={row.id} className="admin-row-clickable" tabIndex={0} data-testid={`finance-ledger-row-${row.id}`}
                onClick={() => openLedgerDetail(row)}
                onKeyDown={(event) => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); openLedgerDetail(row); } }}>
                <td onClick={(event) => event.stopPropagation()}><input type="radio" aria-label={`选择凭证 ${voucherNo(row)}`} data-testid={`finance-ledger-select-${row.id}`} checked={(selected?.id ?? "") === row.id} onChange={() => setSelectedId(row.id)} /></td>
                <td onClick={(event) => event.stopPropagation()}><input type="checkbox" aria-label={`勾选凭证 ${voucherNo(row)} 发起付款确认`} data-testid={`finance-ledger-confirm-${row.id}`}
                  checked={picked.some((item) => item.id === row.id)} disabled={!pickable(row)} onChange={() => togglePick(row)} /></td>
                <td>{voucherNo(row)}{row.displayLabel ? <div className="admin-muted-action">{row.displayLabel}</div> : null}</td>
                <td data-testid={`finance-ledger-counterparty-${row.id}`}>{row.counterparty ?? row.counterpartyId ?? "—"}</td>
                <td>{formatBusinessStatus(row.direction ?? "receivable")}</td>
                <td className="admin-num" style={{ textAlign: "right" }}>{centToYuan(row.unpaidAmountCent)} / {centToYuan(row.amountCent)}</td>
                <td>{row.dueDate ?? (row.sourceType === "dealer_order" ? "待合同约定事件确定" : "—")}</td>
                <td>{formatBusinessStatus(row.status)}</td>
              <td className="admin-row-detail-cell"><button type="button" className="admin-row-detail-btn" aria-label="查看台账单据详情" onClick={(event) => { event.stopPropagation(); openLedgerDetail(row); }}>查看详情</button>
                {canWriteOff && badDebtable(row) ? <button type="button" data-testid={`finance-ledger-bad-debt-${row.id}`}
                  onClick={(event) => { event.stopPropagation(); setSelectedId(row.id); setBadDebtOpen(true); }}>转坏账</button> : null}</td></tr>
            ))}</tbody>
          </table>
          <TablePager testid="finance-ledger-pager" page={ledger.page} pageCount={ledger.pageCount} total={ledger.total} onPrev={ledger.prev} onNext={ledger.next} />
        </div>
        )}
      </AdminDataState>
      <button type="button" aria-expanded={refundsOpen} onClick={() => setRefundsOpen((open) => !open)}>退款办理</button>
      {refundsOpen ? <FinanceRefundPanel api={api} user={user} effectivePermissions={effectivePermissions} setActionResult={setActionResult} setGlobalError={setGlobalError} ledgerItem={selected ?? null} onChanged={() => void ledger.reload()} /> : null}
      <RowDetailDrawer open={detail !== null} title={detail?.title ?? ""} fields={detail?.fields ?? []} onClose={() => setDetail(null)} />
    </section>
  );
}
