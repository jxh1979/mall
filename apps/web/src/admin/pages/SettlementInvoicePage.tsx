// 文件版本：V0.12
import React from "react";
import { AdminDataState } from "../components/AdminDataState";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { CnDatePicker } from "../components/CnDatePicker";
import { PermissionButton } from "../security/Can";
import { KEY_VALUE_LABELS } from "../i18n/fieldLabels";
import { saveDownloadedFile } from "../client/adminClient";
import type { AdminPageProps } from "../types";
import { SettlementInvoiceRulePanel } from "./SettlementInvoiceRulePanel";

// 开票清单（ADM-STL-002）—— 结算重构 PRD 附录 B.1 / 附录 D、财务底稿 23_开票清单模板。
// 系统只生成清单交财务：按开票主体分组、带税率与税额、可导出；不接税控盘、不自建开票引擎、不生成发票号。
// 金额铁律（BSM:1751）：开票金额 ≤ 已收 − 已退 − 已开；已开票又超开的先红冲再重开（追-63）。
const BASE = "/api/v1/settlement/invoice-items";
const MANAGE = ["settlement.invoice.manage"];
// 第 23 条 23-R3：开票清单导出单独授权（PGM:685「导出须单独授权、逐次留痕」），不预授。
const EXPORT = ["settlement.invoice.export"];

type Item = {
  id: string; billId?: string | null; settlementItemId?: string | null; projectId?: string | null;
  // 第十八批 DN 段 694-R1：来源没有开票规则的行收入类型、开票项目为空（标「开票项目未配置」）。
  periodStart: string; periodEnd: string; incomeType: string | null; sourceKey?: string | null;
  subjectEntityId?: string | null; subjectName?: string | null;
  invoiceItemName: string | null; taxCategory?: string | null; evidenceRequired?: string | null;
  // 第十八批 DS 段第 698 条 698-R2（JDS-14）：增值税率、系统计算税额、文建费率、系统计算文建费为空即开票主体该收入类型没有已生效税率版本（税率未配置）。
  amountCent: number; vatRateBps: number | null; vatAmountCent: number | null;
  culturalFeeApplicable: boolean; culturalFeeRateBps: number | null; culturalFeeCent: number | null;
  status: string; invoiceNo?: string | null; remark?: string | null;
  // FS-022-R1：积分发行费月账单行的来源账单与购方（合同销售方）；结算单行为空。
  pointsBillId?: string | null; buyerName?: string | null;
  // 第十八批 BU 段 374-R7：台账来源月度组行的来源类型（单店门票综合服务费、门店要货货款、提成与报酬拨付、停车抵免成本、通用卡消费结算）；其余行为空。
  ledgerSource?: string | null;
  // 第十八批 EH 段 705-R5：该行往来来源的中文名（后端按 source_key 给出），来源没有中文名时为空。
  sourceLabel?: string | null;
  // 第十八批 DN 段第 696 条 696-R1：开票平台开出的实际开票金额、税额与清单金额、系统计算税额之差（实际−清单，只显示）；红字发票号、红冲金额、
  // 红冲税额（负数）；该行待审批改正申请的申请人（没有为空）。
  actualAmountCent?: number | null; actualTaxCent?: number | null; amountDifferenceCent?: number | null; taxDifferenceCent?: number | null;
  redInvoiceNo?: string | null; reversedAmountCent?: number | null; reversedTaxCent?: number | null; pendingCorrectionBy?: string | null;
};
type Subject = {
  subjectEntityId?: string | null; subjectName?: string | null;
  itemCount: number; amountCent: number; vatAmountCent: number; culturalFeeCent: number;
};
type OverIssued = {
  billId: string; incomeType: string | null; settlementItemId?: string | null; subjectName?: string | null;
  dueAmountCent: number; openAmountCent: number; overIssuedCent: number;
  // 第十八批 DH 段第 395 条 E1-R13（追-63）：其中追溯应退的说明（「2026 年 12 月追溯应退 1,450.00 元，对应 2026 年 11 月单」）；
  // 第十八批 DN 段第 533 条 533-R1 起后端按实际款项写各类原因（撤销追收、派驻提成追回、报酬退款差额、补偿冲正、退款），页面不再兜底。
  retroNote?: string | null;
  // 533-R1（BSM:1750「退款后先红冲再重开」；状态机只有已开票能红冲）：已开票的超过应开额，须先红冲；否则作废没开出的行后重出。
  redReversalRequired?: boolean;
};
// 第十八批 DN 段 694-R3：开票规则改由 SettlementInvoiceRulePanel 读 GET /api/v1/settlement/invoice-rules，汇总不再带规则。
type Summary = { subjects: Subject[]; overIssued: OverIssued[] };
type Page<T> = { items: T[]; page: number; pageSize: number; total: number };

export const STATUS_LABELS: Record<string, string> = {
  pending: "待开票", issuing: "开票中", issued: "已开票",
  reversed: "已红冲", voided: "已作废", failed: "开票失败",
};

// 收入类型 → 业务人员看得懂的说法（与底稿 23「业务模块」列一致）。
const INCOME_LABELS: Record<string, string> = {
  ticket: "平台通票 / 门票综合服务费",
  spv_service: "通票可分配池分账",
  nonstd_service: "非散台服务费",
  catering: "订台低消 / 二次消费 / 额外酒水",
  rent: "商业租赁 / 市集摊位",
  game: "游乐收入",
  show: "演出票",
  giveaway_transfer: "通票赠送权益兑付（内部转付）",
  points_issuance: "积分发行费",
  retail: "零售",
  // 第十八批 BU 段 374-R7：门店要货货款、停车抵免成本、派驻提成与酒吧报酬拨付开票行（同税率配置的收入类型）。
  goods: "供货货款",
  parking: "停车费",
  property_fee: "物业费",
  dealer_goods: "经销货款",
  card_waiver: "放弃的储值卡余额",
  staff_remuneration: "人员报酬拨付",
};
// 374-R7：台账来源中文名同应收应付台账页（字典 KEY_VALUE_LABELS.source_type）。
const SOURCE_LABELS: Record<string, string> = KEY_VALUE_LABELS.source_type ?? {};

const yuan = (cent?: number | null) => ((cent ?? 0) / 100).toFixed(2);
// 698-R2：与 0% 税率、「不计」文建费区分（同导出 SettlementInvoiceController.exportRow）。
const RATE_NOT_CONFIGURED = "税率未配置";
const pct = (bps?: number | null) => `${((bps ?? 0) / 100).toFixed(2)}%`;
const label = (map: Record<string, string>, key?: string | null) => (key ? map[key] ?? key : "—");
// 696-R1：按元填的金额（最多两位小数，可带负号）转分；格式不对为 null。
const toCent = (text: string) => (/^-?\d+(\.\d{1,2})?$/.test(text.trim()) ? Math.round(Number(text.trim()) * 100) : null);

export function SettlementInvoicePage({ api, user, setActionResult, setGlobalError, effectivePermissions }: AdminPageProps) {
  // 696 控制席判定第 4 点（规矩 48）：待批改正申请只有申请人本人或最高权限能撤回。
  const isMaster = user.id === "usr_master_authority" && user.username === "master-authority";
  const [month, setMonth] = React.useState("");
  const [statusFilter, setStatusFilter] = React.useState("");
  const [summary, setSummary] = React.useState<Summary | null>(null);
  const [items, setItems] = React.useState<Item[]>([]);
  const [loading, setLoading] = React.useState(true);
  const [error, setError] = React.useState<string | null>(null);
  const [billId, setBillId] = React.useState("");
  const [busy, setBusy] = React.useState(false);

  // 结算月 YYYY-MM → 期间起日 YYYY-MM-01（清单按结算单期间落库，起日即结算月）。
  const periodStart = month ? `${month}-01` : "";

  const reload = React.useCallback(() => {
    setLoading(true);
    setError(null);
    const q = new URLSearchParams();
    if (periodStart) q.set("periodStart", periodStart);
    const listQuery = new URLSearchParams(q);
    if (statusFilter) listQuery.set("status", statusFilter);
    listQuery.set("size", "200");
    Promise.all([
      api.get<Summary>(`${BASE}/summary?${q.toString()}`),
      api.get<Page<Item> | Item[]>(`${BASE}?${listQuery.toString()}`),
    ])
      .then(([s, p]) => {
        setSummary(s);
        // 第十八批 DN 段 696-R1 接线时查出：真实 AdminApi 把带 items 的分页信封拍平成条目数组（adminClient unwrap），原先只取 p.items 列表恒空。
        setItems(Array.isArray(p) ? p : p.items ?? []);
        setLoading(false);
      })
      .catch((e: unknown) => {
        setError((e as Error)?.message ?? "开票清单读取失败");
        setLoading(false);
      });
  }, [api, periodStart, statusFilter]);

  React.useEffect(() => { reload(); }, [reload]);

  const runAction = async <T,>(fn: () => Promise<T>, okText: string | ((result: T) => string)) => {
    setBusy(true);
    try {
      const result = await fn();
      setActionResult({ ok: true, message: typeof okText === "function" ? okText(result) : okText });
      reload();
    } catch (e) {
      setGlobalError(e instanceof Error ? e.message : "操作失败");
    } finally {
      setBusy(false);
    }
  };

  const generate = () => {
    if (!billId.trim()) {
      setGlobalError("请先填写要生成开票清单的结算单编号");
      return;
    }
    return runAction(
      () => api.post<number>(`${BASE}/generate?billId=${encodeURIComponent(billId.trim())}`, {}),
      (created) => (created ? `已生成 ${created} 条开票项（已开满的不重复生成）` : "没有新的开票项：往来还没付款、已按已付开满，或收付双方是同一主体、规则定为不对外开票"),
    );
  };

  const changeStatus = (item: Item, status: string, prompt: string) => {
    const remark = window.prompt(prompt, "");
    if (remark === null) return;
    return runAction(
      () => api.post(`${BASE}/${encodeURIComponent(item.id)}/status`, { status, remark: remark || null }),
      `已置为「${label(STATUS_LABELS, status)}」`,
    );
  };

  // 第十八批 DN 段第 696 条 696-R1 与控制席判定第 2、3 点（PGM:302「平台必须原样保存依法形成的涉税结果」；JDN2-27、JDN2-35）：问开票平台开出的
  // 一张票的发票号、金额、税额（按元填），三项必填；蓝字票金额大于 0、税额不小于 0，红字票金额小于 0、税额不大于 0。取消或填错返回 null。
  const askResult = (red: boolean, current?: { no?: string | null; amount?: number | null; tax?: number | null }) => {
    const noLabel = red ? "红字发票号" : "发票号";
    const no = window.prompt(`填写税务／电子发票平台开出的${noLabel}（本系统不生成发票号）`, current?.no ?? "");
    if (no === null) return null;
    const amount = window.prompt(red ? "填写红字发票的红冲金额（元，原样填负数）" : "填写开票平台开出的实际开票金额（元）",
      current?.amount == null ? "" : yuan(current.amount));
    if (amount === null) return null;
    const tax = window.prompt(red ? "填写红字发票的红冲税额（元，原样填负数或 0）" : "填写开票平台开出的实际税额（元）",
      current?.tax == null ? "" : yuan(current.tax));
    if (tax === null) return null;
    const amountCent = toCent(amount);
    const taxCent = toCent(tax);
    if (!no.trim()) {
      setGlobalError(`请填写开票平台开出的${noLabel}`);
    } else if (amountCent === null || (red ? amountCent >= 0 : amountCent <= 0)) {
      setGlobalError(red ? "红冲金额按红字发票原样填负数（元，最多两位小数）" : "实际开票金额须大于 0（元，最多两位小数）");
    } else if (taxCent === null || (red ? taxCent > 0 : taxCent < 0)) {
      setGlobalError(red ? "红冲税额按红字发票原样填负数或 0（元，最多两位小数）" : "实际税额须填、不能为负（元，最多两位小数）");
    } else {
      return { no: no.trim(), amountCent, taxCent };
    }
    return null;
  };

  const markIssued = (item: Item) => {
    const result = askResult(false);
    if (!result) return;
    return runAction(
      () => api.post(`${BASE}/${encodeURIComponent(item.id)}/status`,
        { status: "issued", invoiceNo: result.no, actualAmountCent: result.amountCent, actualTaxCent: result.taxCent }),
      "已登记为「已开票」",
    );
  };

  const markReversed = (item: Item) => {
    const red = askResult(true);
    if (!red) return;
    const remark = window.prompt("填写红冲理由（如：客人退款）", "");
    if (remark === null) return;
    return runAction(
      () => api.post(`${BASE}/${encodeURIComponent(item.id)}/status`, { status: "reversed", remark: remark || null,
        redInvoiceNo: red.no, reversedAmountCent: red.amountCent, reversedTaxCent: red.taxCent }),
      `已置为「${label(STATUS_LABELS, "reversed")}」`,
    );
  };

  // 696 控制席判定第 4 点（JDN2-36；规矩 32、53、14、3）：已开票、已红冲行登记录错的，填改后三项与理由提交，直接上级批准后改正；最高权限本人直接改正。
  // 已红冲行先选改哪张票的登记（蓝字票登记／红字票登记），再按所选预填三项；已开票行只改蓝字票登记。
  const requestCorrection = (item: Item) => {
    let red = false;
    if (item.status === "reversed") {
      const pick = window.prompt("改正哪张票的登记？填「蓝字」改蓝字票登记（发票号、实际开票金额、实际税额），填「红字」改红字票登记（红字发票号、红冲金额、红冲税额）", "红字");
      if (pick === null) return;
      if (pick.trim() !== "蓝字" && pick.trim() !== "红字") {
        setGlobalError("请填「蓝字」或「红字」");
        return;
      }
      red = pick.trim() === "红字";
    }
    const next = askResult(red, red ? { no: item.redInvoiceNo, amount: item.reversedAmountCent, tax: item.reversedTaxCent }
      : { no: item.invoiceNo, amount: item.actualAmountCent, tax: item.actualTaxCent });
    if (!next) return;
    const reason = window.prompt("填写改正理由（如：税额录错）", "");
    if (reason === null) return;
    if (!reason.trim()) {
      setGlobalError("请填写改正理由");
      return;
    }
    return runAction(
      () => api.post<{ status?: string } | null>(`${BASE}/${encodeURIComponent(item.id)}/corrections`,
        { reason: reason.trim(), registration: red ? "reversed" : "issued", invoiceNo: next.no, invoiceAmountCent: next.amountCent,
          invoiceTaxCent: next.taxCent }),
      (saved) => (saved?.status === "approved" ? "已改正登记" : "改正申请已提交，待直接上级批准"),
    );
  };

  const withdrawCorrection = (item: Item) =>
    runAction(() => api.post(`${BASE}/${encodeURIComponent(item.id)}/corrections/withdraw`, {}), "已撤回改正申请");

  // 第 23 条 23-R3（PGM:687）：按当前筛选调后端导出，下载服务端生成的带密码、不可复制不可编辑、带暗纹的 PDF（二十一列，696-R1 加实际开票与红冲七列）。
  const exportFile = async () => {
    if (!api.getFile) return;
    const q = new URLSearchParams();
    if (periodStart) q.set("periodStart", periodStart);
    if (statusFilter) q.set("status", statusFilter);
    const query = q.toString();
    setBusy(true);
    try {
      saveDownloadedFile(await api.getFile(`${BASE}/export${query ? `?${query}` : ""}`));
      setActionResult({ ok: true, message: "已导出（带密码的 PDF），打开密码请到「我的导出」查看" });
    } catch (e) {
      setGlobalError(e instanceof Error ? e.message : "导出失败");
    } finally {
      setBusy(false);
    }
  };

  const grouped = React.useMemo(() => {
    const map = new Map<string, Item[]>();
    for (const item of items) {
      const key = item.subjectName ?? "（归属未配置）";
      const list = map.get(key);
      if (list) list.push(item); else map.set(key, [item]);
    }
    return [...map.entries()];
  }, [items]);

  return (
    <section data-testid="settlement-invoice-page">
      <AdminPageHeader
        title="开票清单"
        description="按结算单出到「开票主体 × 开票项目 × 税率 × 系统计算税额 × 凭证要件」粒度。开票动作由税务／电子发票第三方平台完成，本系统只出清单与留痕、不生成发票号。各类都按收到多少开多少，开票金额不超过「已收 − 已退 − 已开」；余款到账后系统自动补一行。已开票的超开须先红冲、再重开，没开出的作废后重出。"
      />

      <div className="admin-toolbar" data-testid="settlement-invoice-toolbar">
        <label>
          结算月
          <CnDatePicker mode="month" value={month} onChange={setMonth} data-testid="settlement-invoice-month"
            aria-label="结算月" placeholder="全部结算月" />
        </label>
        <label>
          开票状态
          <select value={statusFilter} onChange={(e) => setStatusFilter(e.target.value)}
            data-testid="settlement-invoice-status-filter" aria-label="开票状态">
            <option value="">全部状态</option>
            {Object.entries(STATUS_LABELS).map(([k, v]) => <option key={k} value={k}>{v}</option>)}
          </select>
        </label>
        <label>
          结算单编号
          <input value={billId} onChange={(e) => setBillId(e.target.value)} placeholder="填结算单编号后生成清单"
            data-testid="settlement-invoice-bill-input" aria-label="结算单编号" />
        </label>
        <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} onClick={generate} disabled={busy}
          data-testid="settlement-invoice-generate">按结算单生成开票清单</PermissionButton>
        <PermissionButton permissionsState={effectivePermissions} permissions={EXPORT} onClick={() => void exportFile()}
          disabled={items.length === 0 || busy} data-testid="settlement-invoice-export">导出清单（带密码）</PermissionButton>
      </div>

      <AdminDataState loading={loading} error={error} empty={false} onRetry={reload}>
        {summary && summary.overIssued.length > 0 ? (
          <div className="admin-inline-error" data-testid="settlement-invoice-over-issued">
            <strong>已超开：</strong>
            <ul>
              {summary.overIssued.map((o, index) => (
                <li key={`${o.billId ?? "arap"}-${o.incomeType}-${o.settlementItemId ?? "bill"}-${index}`}>
                  {o.subjectName ?? "（归属未配置）"} · {label(INCOME_LABELS, o.incomeType)}：
                  应开 {yuan(o.dueAmountCent)} 元、已开 {yuan(o.openAmountCent)} 元，
                  超出 {yuan(o.overIssuedCent)} 元{o.retroNote ? `（${o.retroNote}）` : ""}，{o.redReversalRequired ? "需先红冲再重开" : "需作废未开出的行后重出"}。
                </li>
              ))}
            </ul>
          </div>
        ) : null}

        <h3>按开票主体汇总</h3>
        <p className="admin-muted-action" data-testid="settlement-invoice-tax-note">
          系统计算税额、系统计算文建费是系统按税率版本（含舍入方式）算出的数，不是发票税额，以开票平台结果为准。
        </p>
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="settlement-invoice-subject-table">
            <thead>
              <tr>
                <th>开票主体</th><th>开票项数</th><th>开票金额(元)</th>
                <th>其中系统计算税额(元)</th><th>系统计算文建费(元)</th>
              </tr>
            </thead>
            <tbody>
              {(summary?.subjects ?? []).map((s) => (
                <tr key={s.subjectEntityId ?? "unassigned"}>
                  <td>{s.subjectName ?? "（归属未配置，请到结算配置中心配收入流业态归因）"}</td>
                  <td>{s.itemCount}</td>
                  <td>{yuan(s.amountCent)}</td>
                  <td>{yuan(s.vatAmountCent)}</td>
                  <td>{yuan(s.culturalFeeCent)}</td>
                </tr>
              ))}
              {(summary?.subjects ?? []).length === 0 ? (
                <tr><td colSpan={5}>该结算月还没有开票清单。往来付款后系统自动出行，还没付款的不出；也可填结算单编号后点「按结算单生成开票清单」。</td></tr>
              ) : null}
            </tbody>
          </table>
        </div>

        <h3>开票明细（按主体分组）</h3>
        {grouped.map(([subjectName, rows]) => (
          <div key={subjectName} className="admin-table-scroll">
            <h4>{subjectName}</h4>
            <table className="admin-table" data-testid="settlement-invoice-item-table">
              <thead>
                <tr>
                  <th>结算月</th><th>开票项目</th><th>收入类型</th><th>来源</th><th>开票金额(元)</th>
                  <th>税率</th><th>系统计算税额(元)</th><th>系统计算文建费(元)</th><th>凭证要件</th>
                  <th>开票状态</th><th>发票号</th><th>购方</th><th>实际开票（元）</th><th>红字发票</th><th>操作</th>
                </tr>
              </thead>
              <tbody>
                {rows.map((i) => (
                  <tr key={i.id}>
                    <td>{i.periodStart}</td>
                    <td>{i.invoiceItemName ?? <span data-testid={`settlement-invoice-item-unconfigured-${i.id}`}>开票项目未配置</span>}</td>
                    <td>{label(INCOME_LABELS, i.incomeType)}</td>
                    <td>{i.ledgerSource ? label(SOURCE_LABELS, i.ledgerSource) : i.sourceLabel ?? "—"}</td>
                    <td>{yuan(i.amountCent)}</td>
                    <td data-testid={`settlement-invoice-vat-${i.id}`}>{!i.incomeType ? "—" : i.vatRateBps == null ? RATE_NOT_CONFIGURED : pct(i.vatRateBps)}</td>
                    <td data-testid={`settlement-invoice-vat-amount-${i.id}`}>{!i.incomeType ? "—" : i.vatAmountCent == null ? RATE_NOT_CONFIGURED : yuan(i.vatAmountCent)}</td>
                    <td data-testid={`settlement-invoice-cultural-fee-${i.id}`}>
                      {!i.incomeType ? "—" : i.culturalFeeRateBps == null ? RATE_NOT_CONFIGURED : i.culturalFeeApplicable ? yuan(i.culturalFeeCent) : "不计"}
                    </td>
                    <td>{i.evidenceRequired}</td>
                    <td>{label(STATUS_LABELS, i.status)}</td>
                    <td>{i.invoiceNo ?? "—"}</td>
                    <td>{i.buyerName ?? "—"}</td>
                    {/* 696-R1：开票平台结果与系统计算数之差只显示（实际−清单）。 */}
                    <td data-testid={`settlement-invoice-actual-${i.id}`}>
                      {i.actualAmountCent == null ? "—" : (
                        <>
                          金额 {yuan(i.actualAmountCent)}、税额 {yuan(i.actualTaxCent)}
                          <br />
                          {/* 698-R2（JDS-14）：税率未配置的行系统计算税额为空，税额差异随之为空，不写「无差异」。 */}
                          {i.vatAmountCent == null ? `差异：金额 ${yuan(i.amountDifferenceCent)}、税额 ${RATE_NOT_CONFIGURED}`
                            : i.amountDifferenceCent || i.taxDifferenceCent
                              ? `差异：金额 ${yuan(i.amountDifferenceCent)}、税额 ${yuan(i.taxDifferenceCent)}` : "无差异"}
                        </>
                      )}
                    </td>
                    <td data-testid={`settlement-invoice-red-${i.id}`}>
                      {i.redInvoiceNo ? `${i.redInvoiceNo}：金额 ${yuan(i.reversedAmountCent)}、税额 ${yuan(i.reversedTaxCent)}` : "—"}
                    </td>
                    <td>
                      {i.status === "pending" || i.status === "issuing" ? (
                        <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} onClick={() => markIssued(i)} disabled={busy}
                          data-testid={`settlement-invoice-issue-${i.id}`}>
                          登记已开票
                        </PermissionButton>
                      ) : null}
                      {i.status === "issued" ? (
                        <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} disabled={busy}
                          onClick={() => markReversed(i)} data-testid={`settlement-invoice-reverse-${i.id}`}>
                          红冲
                        </PermissionButton>
                      ) : null}
                      {(i.status === "issued" || i.status === "reversed") && !i.pendingCorrectionBy ? (
                        <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} disabled={busy}
                          onClick={() => requestCorrection(i)} data-testid={`settlement-invoice-correct-${i.id}`}>
                          改正登记
                        </PermissionButton>
                      ) : null}
                      {i.pendingCorrectionBy ? (
                        <>
                          <span data-testid={`settlement-invoice-correction-pending-${i.id}`}>改正待直接上级批准</span>
                          <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE}
                            disabled={busy || (i.pendingCorrectionBy !== user.id && !isMaster)}
                            onClick={() => withdrawCorrection(i)} data-testid={`settlement-invoice-correction-withdraw-${i.id}`}>
                            撤回改正
                          </PermissionButton>
                        </>
                      ) : null}
                      {i.status === "pending" || i.status === "failed" ? (
                        <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} disabled={busy}
                          onClick={() => changeStatus(i, "voided", "填写作废理由")}>
                          作废
                        </PermissionButton>
                      ) : null}
                    </td>
                  </tr>
                ))}
              </tbody>
            </table>
          </div>
        ))}
        {items.length === 0 ? <p>该结算月没有符合筛选条件的开票项。</p> : null}

      </AdminDataState>

      <SettlementInvoiceRulePanel api={api} user={user} effectivePermissions={effectivePermissions} setActionResult={setActionResult}
        setGlobalError={setGlobalError} />
    </section>
  );
}
