// 文件版本：V0.14
import React from "react";
import { AdminDataState } from "../components/AdminDataState";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { GuidedFlowModal } from "../components/GuidedFlowModal";
import { RowDetailDrawer, cnDate, type RowDetailField } from "../components/RowDetailDrawer";
import { TablePager } from "../components/TablePager";
import { PermissionButton } from "../security/Can";
import { useAdminAction } from "../hooks/useAdminAction";
import { useAdminResource } from "../hooks/useAdminResource";
import { useServerPagedRows } from "../hooks/useServerPagedRows";
import { useScopeBusinessDate } from "../hooks/useScopeBusinessDate";
import { PASSED_VOID } from "./effectiveTiming";
import { FinanceDividendCloseoutPanel } from "./FinanceDividendCloseoutPanel";
import { FinanceDividendTaxRatePanel } from "./FinanceDividendTaxRatePanel";
import { FinanceDividendLoansPanel, loanRepaymentText } from "./FinanceDividendLoansPanel";
import type { PagedResult } from "../client/adminClient";
import type {
  AdminPageProps,
  DividendBarLoanRow,
  DividendComputeResult,
  DividendHoldRow,
  DividendPlanRow,
  DividendReserveLedgerRow,
  DividendStatementDetail,
  DividendStatementRow,
  MerchantAdmissionRow,
} from "../types";

// 持股分红（V299）：方案配置（80/20 仅新建预填建议值；代扣税率全平台统一，见页末税率配置，271-R2）+ 期间作业（按方案周期出正式单/月度预览）
// + 计算单审阅审批（draft→pending_review→approved 挂应付→paid；预览只读）。
const VIEW_PERMS = ["finance.dividend.view"];
const MANAGE_PERMS = ["finance.dividend.manage"];
const PAGE_SIZE = 20;

export const DIVIDEND_KIND_LABELS: Record<string, string> = {
  official: "正式单",
  preview: "月度预览",
};

export const DIVIDEND_STATUS_LABELS: Record<string, string> = {
  preview: "预览（只读）",
  draft: "草稿",
  pending_review: "待审批",
  approved: "已审批",
  paid: "已发放",
  rejected: "已驳回",
  voided: "已作废",
};

// BSM L1777「分红周期一律取月及月的整数倍粒度（如月、季、半年、年）……默认周期为半年」。
export const PERIOD_TYPE_LABELS: Record<string, string> = {
  monthly: "月度（正式单按月）",
  quarterly: "季度（正式单按季，月度出预览）",
  semiannual: "半年（正式单按半年，月度出预览）",
  annual: "年度（正式单按年，月度出预览）",
};

// 244-R1（ENUM:299「分红周期可配置……须同时配置上下限」；BSM:521「超出该区间的配置一律拒绝生效」）：上下限按月数，与周期同一粒度（月、季、半年、年）。
const PERIOD_MONTHS: Record<string, number> = { monthly: 1, quarterly: 3, semiannual: 6, annual: 12 };
const PERIOD_BOUND_LABELS: Record<string, string> = { "1": "月", "3": "季", "6": "半年", "12": "年" };

/** 周期带上下限显示，如「半年（季～年）」；没有上下限时显示周期全称。 */
function periodText(periodType: string | undefined, min: number | string | null | undefined, max: number | string | null | undefined): string {
  if (!min || !max) return PERIOD_TYPE_LABELS[periodType ?? ""] ?? periodType ?? "—";
  return `${PERIOD_BOUND_LABELS[String(PERIOD_MONTHS[periodType ?? ""])] ?? periodType}（${PERIOD_BOUND_LABELS[String(min)]}～${PERIOD_BOUND_LABELS[String(max)]}）`;
}

// V304 发放保护线留存·释放时点。
export const RESERVE_RELEASE_MODE_LABELS: Record<string, string> = {
  manual: "手动释放",
  next_period: "下期返还",
  fixed_delay: "固定延后 N 期",
  annual: "年度末清算",
};

const DOMAIN_LABELS: Record<string, string> = {
  bar: "酒吧",
  ticket: "售票",
  // 第十八批 BR 段 274-R1（ENUM:297「引进参股的游乐项目的参股方为引进该项目的域主管公司」；BSM:753）。
  amusement: "游乐域内结算",
};

// 211-R2（BSM:1787「发放走应付款项，落在三个付账日之一，具体哪一个由该公司在分红周期配置中指定」）：全平台统一的每月三个付账日。
const PAY_SLOT_LABELS: Record<string, string> = {
  "1": "第一个付账日",
  "2": "第二个付账日",
  "3": "第三个付账日",
};

// 211-R1（BSM:1777「若因特殊情况需要整期暂不分红或暂缓分红的，须由主理人与娱乐平台公司协商一致后执行，并记录原因与协商结果」）：登记类别。
const HOLD_TYPE_LABELS: Record<string, string> = {
  skip: "暂不分红",
  defer: "暂缓分红",
};

// 234-R1（BSM:521「每次改动生成新版本……经高敏权限“转正”审批通过后按指定日期生效」）：方案版本状态（后端按该商户当前营业日判）。
const VERSION_STATE_LABELS: Record<string, string> = {
  pending: "待审批",
  scheduled: "待生效",
  in_force: "生效中",
  superseded: "已被新版本取代",
  rejected: "已驳回",
  withdrawn: "已撤回",
  expired: "审批时已过生效日，须重新提交",
};
// 第十八批 DS 段第 729 条 729-R2（JDS-28；规矩 36 事先知道必被拒的先变灰）：待审批版本只有提交人本人或最高权限能撤回。
const PLAN_WITHDRAW_HINT = "只有提交人本人或最高权限能撤回";

function versionStateText(plan: DividendPlanRow): string {
  if (plan.versionState === "in_force" && plan.status === "ended") return "已停用";
  return VERSION_STATE_LABELS[plan.versionState ?? ""] ?? "—";
}

export const DIVIDEND_LINE_LABELS: Record<string, string> = {
  revenue_bar: "酒吧实收",
  revenue_bar_refund: "酒吧退款",
  revenue_ticket: "已核销门票结算收入",
  revenue_ticket_refund: "售票退款（历史单）",
  revenue_amusement: "游乐域内结算收入",   // 第十八批 BR 段 274-R1
  revenue_dealer: "经销货款",   // 第 1110 条
  cost_inventory: "销货成本",
  expense_rent_allocation: "费用·房租分摊",
  expense_energy: "费用·能耗",
  expense_property_fee: "费用·物业费",
  expense_labor: "费用·人工",
  expense_amortization: "费用·摊销",
  expense_other: "费用·其他",
  expense_ticket_service_fee: "费用·门票综合服务费（单店门票）",
  tax_period: "该期税费",
  net_profit: "净利润",
  loss_carryforward: "亏损结转（往期未弥补亏损）",
  legal_cap: "依法可分配金额（核定）",
  platform_share: "平台分成",
  principal_gross: "主理人应得",
  tax_withheld: "代扣个税",
  principal_net: "税后应得",
  arrears_offset: "欠款抵扣（主理人本人欠款）",
  reserve_withheld: "发放保护线留存",
  payout: "实发额（挂应付）",
  // 234-R2 其他股东与多方分配尾差（BSM:1757「多方分配产生的非涉税尾差单独留痕」）。
  shareholder_gross: "其他股东应得",
  shareholder_tax_withheld: "其他股东代扣个税",
  shareholder_payout: "其他股东实发（挂应付）",
  // 第十八批 BR 段 274-R2：与商户专区共用、拿不到业态，用对酒吧也成立的中性措辞（酒吧公司即酒吧的经营主体）。
  rounding_residual: "分配尾差（经营主体承担）",
  // 273-R2 分红前置借款清偿（PGM:436「酒吧当期可分配利润必须先偿还全部到期借款本息」；商户专区明细共用）。
  loan_repayment: "借款清偿（分红前置）",
};

// 234-R2（BSM:1775「娱乐平台公司、主理人和其他股东按每家酒吧工商登记的真实持股比例分配」；BSM:1776 个人股东代扣、公司股东不代扣）。
const SHAREHOLDER_TYPE_LABELS: Record<string, string> = {
  individual: "个人股东",
  company: "公司股东",
};

/** 234-R2：平台、主理人（100% − 平台 − 其他股东合计）与其他股东合计（及人数）。 */
export function shareSplitText(platformBps: number | undefined, others: { shareBps?: number }[] | undefined): string {
  if (platformBps === undefined) return "—";
  const list = others ?? [];
  const otherBps = list.reduce((sum, item) => sum + (item.shareBps ?? 0), 0);
  const base = `平台 ${bpsToPercentText(platformBps)} / 主理人 ${bpsToPercentText(10000 - platformBps - otherBps)}`;
  return list.length > 0 ? `${base} / 其他股东 ${bpsToPercentText(otherBps)}（${list.length} 人）` : base;
}

/** 234-R2：按方案版本逐个列出平台、主理人与各其他股东的比例（主理人可见全部股东的分配，BSM:1795）。 */
export function shareholdersDetailText(plan: DividendPlanRow): string {
  const others = plan.otherShareholders ?? [];
  const platformBps = plan.platformShareBps ?? 0;
  const otherBps = others.reduce((sum, item) => sum + (item.shareBps ?? 0), 0);
  return [
    `平台 ${bpsToPercentText(platformBps)}`,
    `主理人 ${bpsToPercentText(10000 - platformBps - otherBps)}`,
    ...others.map((item) => `${item.shareholderName ?? "—"}（${SHAREHOLDER_TYPE_LABELS[item.shareholderType ?? ""] ?? "—"}）${bpsToPercentText(item.shareBps)}`),
  ].join(" / ");
}

const TEXT = {
  title: "持股分红",
  description:
    "平台持股 + 主理人经营的分红周期作业：期间收入 − 销货成本（成本台账）− 费用（费用台账）− 该期税费（已生效的税费实际申报金额）= 净利润，参股方（酒吧为娱乐平台公司，引进参股的游乐项目为引进该项目的域主管公司）、主理人和其他股东按工商登记持股比例分配（各方各自四舍五入，尾差单列由该经营主体承担），个人股东按全平台统一税率代扣股息红利个税（见页末税率配置）、公司股东不代扣，主理人与其他股东的净额各挂应付发放。比例/周期/计入收入域按方案配，销货成本、全部费用与该期税费一律扣减，80/20 仅为新建预填建议值；每期算式逐项留痕可追溯。",
  loadFailed: "分红数据读取失败",
  detailFailed: "计算单明细读取失败",
  merchantRequired: "请选择商户。",
  principalRequired: "请填写主理人账户编号（工商登记持股的真实股东）。",
  shareInvalid: "平台比例须在 0~100 之间。",
  shareBoundsInvalid: "平台（参股方）比例须同时配置上下限，且比例须在上下限之内",
  domainRequired: "至少勾选一个计入收入域。",
  paySlotRequired: "请选择发放付账日。",
  periodBoundsRequired: "请同时选择分红周期的下限与上限",
  periodOutOfBounds: "分红周期须在下限与上限之内",
  effectiveFromRequired: "请填写生效起始日期",
  changeReasonRequired: "请填写调整理由",
  planPendingNotice: "已提交最高权限审批，批准后自生效起始日起生效",
  planRegisteredNotice: "已登记，自生效起始日起生效",
  periodLabelRequired: "请填写期间标签（月份如 2026-07，季度如 2026-Q3，半年如 2026-H1，年度如 2026，改周期留下的过渡期如 2026-01~2026-02）。",
  reasonRequired: "驳回理由必填（存为分红单的驳回理由，不写入审计事件）。",
  floorPercentInvalid: "留存比例须在 0~100 之间。",
  floorFixedInvalid: "留存固定额须为不小于 0 的金额（元）。",
  legalAmountInvalid: "依法可分配金额须为不小于 0 的金额（元）。",
  legalTaxRefRequired: "请填写专业财税核算结果依据。",
  legalResolutionRequired: "请填写公司有效分配决议。",
  holdPeriodRequired: "请填写期间标签（须与该商户分红方案的周期一致；改周期留下过渡期的按过渡期标签，如 2026-01~2026-02）。",
  holdTypeRequired: "请选择暂不分红或暂缓分红。",
  holdReasonRequired: "请填写原因。",
  holdNegotiationRequired: "请填写协商结果。",
  liftResultRequired: "请填写恢复分红的协商结果。",
  shareholdersOver: "平台与其他股东持股比例合计不能超过 100%（主理人比例为余下部分）",
  shareholderNameRequired: "请填写其他股东名称",
  shareholderShareInvalid: "其他股东持股比例须大于 0、不超过 100",
};

const EMPTY_HOLD_FORM = { merchantId: "", periodLabel: "", holdType: "", reason: "", negotiationResult: "" };

function centToYuan(cent: number | undefined | null): string {
  if (cent === undefined || cent === null || Number.isNaN(Number(cent))) return "—";
  return new Intl.NumberFormat("zh-CN", { minimumFractionDigits: 2, maximumFractionDigits: 2 }).format(Number(cent) / 100);
}

function nextKey(prefix: string) {
  return `${prefix}-${Date.now()}`;
}

function makeResult(action: string, request: Record<string, unknown>, result: unknown) {
  // 第十八批 BA 段第 314 条 314-R1（BSM:576）：最高权限本人提交即审批通过，提交返回已审批的单时按「分红已批准」提示。
  const approvedAtOnce = action === "dividend_submitted" && (result as { status?: string } | null)?.status === "approved";
  return { action: approvedAtOnce ? "dividend_approved" : action, idempotencyKey: request.idempotencyKey, result };
}

function merchantLabel(merchant: MerchantAdmissionRow): string {
  return merchant.merchantName ?? merchant.displayName ?? merchant.companyName ?? merchant.id;
}

function bpsToPercentText(bps: number | undefined): string {
  return bps === undefined ? "—" : `${(bps / 100).toFixed(bps % 100 === 0 ? 0 : 2)}%`;
}

type PlanForm = {
  merchantId: string;
  principalUserId: string;
  principalName: string;
  platformSharePercent: string;
  // 272-R1 平台（参股方）比例上下限（%，新建必填，修改带出改前版本）。
  platformShareMinPercent: string;
  platformShareMaxPercent: string;
  periodType: string;
  // 244-R1 周期上下限（"1"/"3"/"6"/"12"，未选为空）。
  periodMinMonths: string;
  periodMaxMonths: string;
  revenueDomains: string[];
  // 211-R2 发放付账日（"1"～"3"，未选为空）。
  payoutPaySlot: string;
  // 234-R1 新版本的生效起始日期（yyyy-MM-dd）与调整理由，均必填。
  effectiveFrom: string;
  reason: string;
  status: string;
  note: string;
  // V303 扣除项三开关（默认全关=不改现有口径）+ 发放保护线参数。
  lossCarryforwardEnabled: boolean;
  arrearsOffsetEnabled: boolean;
  payoutFloorEnabled: boolean;
  payoutFloorPercent: string;
  payoutFloorFixedYuan: string;
  // V304 留存释放规则。
  reserveReleaseMode: string;
  reserveReleaseDelayPeriods: string;
  // 234-R2 其他股东（名称、类型 individual/company、持股比例 %）。
  otherShareholders: ShareholderForm[];
};

type ShareholderForm = { name: string; type: string; percent: string };

const DEFAULT_PLAN_FORM: PlanForm = {
  merchantId: "",
  principalUserId: "",
  principalName: "",
  platformSharePercent: "80",
  platformShareMinPercent: "",
  platformShareMaxPercent: "",
  periodType: "semiannual",
  periodMinMonths: "",
  periodMaxMonths: "",
  revenueDomains: ["bar", "ticket"],
  payoutPaySlot: "",
  effectiveFrom: "",
  reason: "",
  status: "active",
  note: "",
  lossCarryforwardEnabled: false,
  arrearsOffsetEnabled: false,
  payoutFloorEnabled: false,
  payoutFloorPercent: "0",
  payoutFloorFixedYuan: "0",
  reserveReleaseMode: "manual",
  reserveReleaseDelayPeriods: "1",
  otherShareholders: [],
};

export function FinanceDividendsPage({ api, user, setActionResult, setGlobalError, effectivePermissions, navigateTo }: AdminPageProps) {
  const [merchants, setMerchants] = React.useState<MerchantAdmissionRow[]>([]);
  const [plans, setPlans] = React.useState<DividendPlanRow[]>([]);
  const [detail, setDetail] = React.useState<{ title: string; fields: RowDetailField[] } | null>(null);

  // 计算单筛选
  const [merchantFilter, setMerchantFilter] = React.useState("");
  const [kindFilter, setKindFilter] = React.useState("");
  const [statusFilter, setStatusFilter] = React.useState("");
  const [periodFilter, setPeriodFilter] = React.useState("");

  // 期间作业输入
  const [computeLabel, setComputeLabel] = React.useState("");
  const [computeKind, setComputeKind] = React.useState("official");
  const [computeNotice, setComputeNotice] = React.useState<DividendComputeResult | null>(null);

  // 方案表单（新建/编辑共用引导式弹窗；编辑=同弹窗预填 + PUT）
  const [planModalOpen, setPlanModalOpen] = React.useState(false);
  const [editingPlan, setEditingPlan] = React.useState<DividendPlanRow | null>(null);
  const [planForm, setPlanForm] = React.useState<PlanForm>(DEFAULT_PLAN_FORM);
  const [planNotice, setPlanNotice] = React.useState("");
  // 第十八批 DR 段第 622 条 622-R9③（JDR-11）：生效起始日期框最早可选该商户当前营业日（后端营业日读口按所选商户给）。
  const planMinDate = useScopeBusinessDate(api, null, planForm.merchantId || null, planModalOpen && Boolean(planForm.merchantId));

  // 驳回理由弹窗
  const [rejectTarget, setRejectTarget] = React.useState<DividendStatementRow | null>(null);
  const [rejectReason, setRejectReason] = React.useState("");

  // FS-014 依法可分配金额登记弹窗（BSM L1785：由财务依据财税核算结果及有效分配决议确认）
  const [legalTarget, setLegalTarget] = React.useState<DividendStatementRow | null>(null);
  const [legalForm, setLegalForm] = React.useState({ amountYuan: "", taxAccountingRef: "", resolutionRef: "", note: "" });

  // 211-R1 整期暂不分红／暂缓分红登记（第十八批裁决 43）：列表、登记弹窗、暂缓行恢复弹窗。
  const [holds, setHolds] = React.useState<DividendHoldRow[]>([]);
  const [holdModalOpen, setHoldModalOpen] = React.useState(false);
  const [holdForm, setHoldForm] = React.useState(EMPTY_HOLD_FORM);
  const [liftTarget, setLiftTarget] = React.useState<DividendHoldRow | null>(null);
  const [liftResult, setLiftResult] = React.useState("");

  // 第十八批 DF 段 459-R5 J459-28：商户名单只给商户一栏与筛选下拉配名称；读不到（外审、只授分红查看权的平台财务）不拖垮主表，
  // 只在表上方写明，商户一栏先显示编号。
  const merchantsResource = useAdminResource(
    async () => {
      const rows = await api.get<MerchantAdmissionRow[]>("/api/v1/platform/merchants");
      setMerchants(rows);
    },
    { onError: () => {}, fallbackMessage: TEXT.loadFailed, onStart: () => setGlobalError(null) },
  );

  const plansResource = useAdminResource(
    async () => {
      setPlans(await api.get<DividendPlanRow[]>("/api/v1/finance/dividends/plans"));
    },
    { onError: setGlobalError, fallbackMessage: TEXT.loadFailed },
  );

  const holdsResource = useAdminResource(
    async () => {
      setHolds(await api.get<DividendHoldRow[]>("/api/v1/finance/dividends/holds"));
    },
    { onError: setGlobalError, fallbackMessage: TEXT.loadFailed },
  );

  const fetchPage = React.useCallback(
    (page: number, size: number): Promise<PagedResult<DividendStatementRow>> => {
      const params = new URLSearchParams({ page: String(page), page_size: String(size) });
      if (merchantFilter) params.set("merchant_id", merchantFilter);
      if (kindFilter) params.set("kind", kindFilter);
      if (statusFilter) params.set("status", statusFilter);
      if (periodFilter) params.set("period_label", periodFilter.trim());
      return api.getPaged<DividendStatementRow>(`/api/v1/finance/dividends/statements?${params.toString()}`);
    },
    [api, merchantFilter, kindFilter, statusFilter, periodFilter],
  );

  const rows = useServerPagedRows<DividendStatementRow>(fetchPage, PAGE_SIZE, {
    onError: setGlobalError,
    fallbackMessage: TEXT.loadFailed,
  });

  React.useEffect(() => {
    rows.reload();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [merchantFilter, kindFilter, statusFilter, periodFilter]);

  // V304 待释放留存台账（默认只看待释放）。
  const [reserveFilter, setReserveFilter] = React.useState("pending");
  const fetchReservePage = React.useCallback(
    (page: number, size: number): Promise<PagedResult<DividendReserveLedgerRow>> => {
      const params = new URLSearchParams({ page: String(page), page_size: String(size) });
      if (reserveFilter) params.set("released", reserveFilter);
      return api.getPaged<DividendReserveLedgerRow>(`/api/v1/finance/dividends/reserve-releases?${params.toString()}`);
    },
    [api, reserveFilter],
  );
  const reserveRows = useServerPagedRows<DividendReserveLedgerRow>(fetchReservePage, PAGE_SIZE, {
    onError: setGlobalError,
    fallbackMessage: TEXT.loadFailed,
  });
  React.useEffect(() => {
    reserveRows.reload();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [reserveFilter]);

  const { busyAction, formError, setFormError, runAction } = useAdminAction({
    reload: async () => {
      rows.reload();
      await plansResource.reload();
      await holdsResource.reload();
    },
    setGlobalError,
    setActionResult,
    makeResult,
    fallbackMessage: TEXT.loadFailed,
  });

  // ── 方案配置 ─────────────────────────────────────────────

  function openCreatePlan() {
    setFormError("");
    setPlanNotice("");
    setEditingPlan(null);
    setPlanForm({ ...DEFAULT_PLAN_FORM, merchantId: merchants[0]?.id ?? "" });
    setPlanModalOpen(true);
  }

  function openEditPlan(plan: DividendPlanRow) {
    setFormError("");
    setPlanNotice("");
    setEditingPlan(plan);
    setPlanForm({
      merchantId: plan.merchantId ?? "",
      principalUserId: plan.principalUserId ?? "",
      principalName: plan.principalName ?? "",
      platformSharePercent: plan.platformShareBps === undefined ? "80" : String(plan.platformShareBps / 100),
      platformShareMinPercent: plan.platformShareMinBps == null ? "" : String(plan.platformShareMinBps / 100),
      platformShareMaxPercent: plan.platformShareMaxBps == null ? "" : String(plan.platformShareMaxBps / 100),
      periodType: plan.periodType ?? "semiannual",
      periodMinMonths: plan.periodMinMonths ? String(plan.periodMinMonths) : "",
      periodMaxMonths: plan.periodMaxMonths ? String(plan.periodMaxMonths) : "",
      revenueDomains: plan.revenueDomains ?? ["bar", "ticket"],
      payoutPaySlot: plan.payoutPaySlot ? String(plan.payoutPaySlot) : "",
      effectiveFrom: "",
      reason: "",
      status: plan.status ?? "active",
      note: plan.note ?? "",
      lossCarryforwardEnabled: plan.lossCarryforwardEnabled === true,
      arrearsOffsetEnabled: plan.arrearsOffsetEnabled === true,
      payoutFloorEnabled: plan.payoutFloorEnabled === true,
      payoutFloorPercent: plan.payoutFloorBps === undefined ? "0" : String(plan.payoutFloorBps / 100),
      payoutFloorFixedYuan: plan.payoutFloorFixedCent === undefined ? "0" : String(plan.payoutFloorFixedCent / 100),
      reserveReleaseMode: plan.reserveReleaseMode ?? "manual",
      reserveReleaseDelayPeriods: plan.reserveReleaseDelayPeriods === undefined ? "1" : String(plan.reserveReleaseDelayPeriods),
      otherShareholders: (plan.otherShareholders ?? []).map((item) => ({
        name: item.shareholderName ?? "",
        type: item.shareholderType ?? "individual",
        percent: item.shareBps === undefined ? "" : String(item.shareBps / 100),
      })),
    });
    setPlanModalOpen(true);
  }

  /** 244-R1：上下限两个都要选，分红周期须落在其间。 */
  function periodBoundsError(form: PlanForm): string | null {
    if (!form.periodMinMonths || !form.periodMaxMonths) return TEXT.periodBoundsRequired;
    const months = PERIOD_MONTHS[form.periodType] ?? 0;
    return months < Number(form.periodMinMonths) || months > Number(form.periodMaxMonths) ? TEXT.periodOutOfBounds : null;
  }

  /** 272-R1（BSM:1775「须同时配置上下限」；BSM:521「超出该区间的配置一律拒绝生效」）：上下限都要填，下限不大于上限，平台比例须在其间。 */
  function shareBoundsError(form: PlanForm): string | null {
    const share = percentToBps(form.platformSharePercent);
    const min = form.platformShareMinPercent.trim() ? percentToBps(form.platformShareMinPercent) : null;
    const max = form.platformShareMaxPercent.trim() ? percentToBps(form.platformShareMaxPercent) : null;
    return share === null || min === null || max === null || min > max || share < min || share > max ? TEXT.shareBoundsInvalid : null;
  }

  function shareholderShares(form: PlanForm): { shareBps: number }[] {
    return form.otherShareholders.map((row) => ({ shareBps: percentToBps(row.percent) ?? 0 }));
  }

  /** 234-R2：平台与其他股东合计超过 100%（主理人比例为余下部分）。 */
  function sharesOverLimit(form: PlanForm): boolean {
    return (percentToBps(form.platformSharePercent) ?? 0) + shareholderShares(form).reduce((sum, row) => sum + row.shareBps, 0) > 10000;
  }

  /** 234-R2：其他股东名称必填、比例大于 0；平台与其他股东合计不超过 100%。 */
  function shareholdersError(form: PlanForm): string | null {
    for (const row of form.otherShareholders) {
      if (!row.name.trim()) return TEXT.shareholderNameRequired;
      const bps = percentToBps(row.percent);
      if (bps === null || bps <= 0) return TEXT.shareholderShareInvalid;
    }
    return sharesOverLimit(form) ? TEXT.shareholdersOver : null;
  }

  function updateShareholder(index: number, patch: Partial<ShareholderForm>) {
    setPlanForm({ ...planForm, otherShareholders: planForm.otherShareholders.map((row, i) => (i === index ? { ...row, ...patch } : row)) });
  }

  function toggleToken(list: string[], token: string): string[] {
    return list.includes(token) ? list.filter((item) => item !== token) : [...list, token];
  }

  function percentToBps(text: string): number | null {
    const value = Number(text);
    if (!Number.isFinite(value) || value < 0 || value > 100) return null;
    return Math.round(value * 100);
  }

  function fixedYuanToCent(text: string): number | null {
    const value = Number(text);
    if (!Number.isFinite(value) || value < 0) return null;
    return Math.round(value * 100);
  }

  async function submitPlan() {
    const shareBps = percentToBps(planForm.platformSharePercent);
    if (!planForm.merchantId) return setFormError(TEXT.merchantRequired);
    if (!planForm.principalUserId.trim()) return setFormError(TEXT.principalRequired);
    if (shareBps === null) return setFormError(TEXT.shareInvalid);
    const holdersError = shareholdersError(planForm);
    if (holdersError) return setFormError(holdersError);
    if (!planForm.payoutPaySlot) return setFormError(TEXT.paySlotRequired);
    const boundsError = periodBoundsError(planForm);
    if (boundsError) return setFormError(boundsError);
    const shareBoundsMessage = shareBoundsError(planForm);
    if (shareBoundsMessage) return setFormError(shareBoundsMessage);
    if (!planForm.effectiveFrom) return setFormError(TEXT.effectiveFromRequired);
    if (!planForm.reason.trim()) return setFormError(TEXT.changeReasonRequired);
    // V303 发放保护线参数校验（仅开启时）。
    const floorBps = planForm.payoutFloorEnabled ? percentToBps(planForm.payoutFloorPercent) : 0;
    const floorFixedCent = planForm.payoutFloorEnabled ? fixedYuanToCent(planForm.payoutFloorFixedYuan) : 0;
    if (floorBps === null) return setFormError(TEXT.floorPercentInvalid);
    if (floorFixedCent === null) return setFormError(TEXT.floorFixedInvalid);
    const request = {
      idempotencyKey: nextKey("dividend-plan"),
      merchantId: planForm.merchantId,
      principalUserId: planForm.principalUserId.trim(),
      principalName: planForm.principalName.trim() || null,
      platformShareBps: shareBps,
      platformShareMinBps: percentToBps(planForm.platformShareMinPercent),
      platformShareMaxBps: percentToBps(planForm.platformShareMaxPercent),
      periodType: planForm.periodType,
      periodMinMonths: Number(planForm.periodMinMonths),
      periodMaxMonths: Number(planForm.periodMaxMonths),
      revenueDomains: planForm.revenueDomains,
      payoutPaySlot: Number(planForm.payoutPaySlot),
      effectiveFrom: planForm.effectiveFrom,
      reason: planForm.reason.trim(),
      status: planForm.status,
      note: planForm.note.trim() || null,
      lossCarryforwardEnabled: planForm.lossCarryforwardEnabled,
      arrearsOffsetEnabled: planForm.arrearsOffsetEnabled,
      payoutFloorEnabled: planForm.payoutFloorEnabled,
      payoutFloorBps: floorBps,
      payoutFloorFixedCent: floorFixedCent,
      reserveReleaseMode: planForm.reserveReleaseMode,
      reserveReleaseDelayPeriods: Math.max(1, Math.round(Number(planForm.reserveReleaseDelayPeriods) || 1)),
      otherShareholders: planForm.otherShareholders.map((row) => ({
        shareholderName: row.name.trim(),
        shareholderType: row.type,
        shareBps: percentToBps(row.percent),
      })),
    };
    const saved: { plan?: DividendPlanRow } = {};
    const ok = await runAction(editingPlan ? "dividend_plan_updated" : "dividend_plan_created", request, async () => {
      saved.plan = editingPlan
        ? await api.put<DividendPlanRow>(`/api/v1/finance/dividends/plans/${encodeURIComponent(editingPlan.id)}`, request)
        : await api.post<DividendPlanRow>("/api/v1/finance/dividends/plans", request);
      return saved.plan;
    });
    if (ok) {
      setPlanModalOpen(false);
      setPlanNotice(saved.plan?.status === "pending_review" ? TEXT.planPendingNotice : TEXT.planRegisteredNotice);
    }
  }

  // ── 期间作业 ─────────────────────────────────────────────

  async function runCompute() {
    if (!computeLabel.trim()) {
      setFormError(TEXT.periodLabelRequired);
      return;
    }
    const request = {
      idempotencyKey: nextKey("dividend-compute"),
      periodLabel: computeLabel.trim(),
      kind: computeKind,
    };
    await runAction("dividend_computed", request, async () => {
      const result = await api.post<DividendComputeResult>("/api/v1/finance/dividends/statements/compute", request);
      setComputeNotice(result ?? null);
      return result;
    });
  }

  // ── 211-R1 暂不分红／暂缓分红登记 ──────────────────────────

  function validateHold(): string | null {
    if (!holdForm.merchantId) return TEXT.merchantRequired;
    if (!holdForm.periodLabel.trim()) return TEXT.holdPeriodRequired;
    if (!holdForm.holdType) return TEXT.holdTypeRequired;
    if (!holdForm.reason.trim()) return TEXT.holdReasonRequired;
    if (!holdForm.negotiationResult.trim()) return TEXT.holdNegotiationRequired;
    return null;
  }

  async function submitHold() {
    const invalid = validateHold();
    if (invalid) return setFormError(invalid);
    const request = {
      idempotencyKey: nextKey("dividend-hold"),
      merchantId: holdForm.merchantId,
      periodLabel: holdForm.periodLabel.trim(),
      holdType: holdForm.holdType,
      reason: holdForm.reason.trim(),
      negotiationResult: holdForm.negotiationResult.trim(),
    };
    const ok = await runAction("dividend_hold_recorded", request, () => api.post("/api/v1/finance/dividends/holds", request));
    if (ok) setHoldModalOpen(false);
  }

  async function submitLift() {
    if (!liftTarget) return;
    if (!liftResult.trim()) return setFormError(TEXT.liftResultRequired);
    const request = { idempotencyKey: nextKey("dividend-hold-lift"), liftResult: liftResult.trim() };
    const ok = await runAction("dividend_hold_lifted", request, () =>
      api.post(`/api/v1/finance/dividends/holds/${encodeURIComponent(liftTarget.id)}/lift`, request));
    if (ok) setLiftTarget(null);
  }

  // ── 状态机动作 ────────────────────────────────────────────

  // 第十八批 DS 段第 729 条 729-R2（规矩 48；JDS-29 不填理由）：撤回待审批版本，审批人那边的复核单一并撤掉。
  const isMaster = user.id === "usr_master_authority" && user.username === "master-authority";
  const canWithdrawPlan = (plan: DividendPlanRow) => plan.updatedBy === user.id || isMaster;
  async function withdrawPlan(plan: DividendPlanRow) {
    const request = { idempotencyKey: nextKey("dividend-plan-withdraw") };
    await runAction("dividend_plan_withdrawn", request, () =>
      api.post(`/api/v1/finance/dividends/plans/${encodeURIComponent(plan.id)}/withdraw`, request));
  }

  async function runTransition(row: DividendStatementRow, action: string, path: string) {
    const request = { idempotencyKey: nextKey(`dividend-${action}`) };
    await runAction(action, request, () =>
      api.post(`/api/v1/finance/dividends/statements/${encodeURIComponent(row.id)}/${path}`, request));
  }

  // V304 手动释放该期留存（re-tag 待释放→已释放，全额返还主理人）。
  async function releaseReserve(row: DividendReserveLedgerRow) {
    if (!row.statementId) return;
    // 资金动作二次确认（释放非放款、只转可付，但不可撤销，故补确认）。
    if (!window.confirm(`确认释放「${row.periodLabel ?? row.statementId}」的发放保护线留存（¥${centToYuan(row.reserveWithheldCent)}）？释放后转为可发放、主理人经应付流程收款，不可撤销。`)) return;
    const request = { idempotencyKey: nextKey("dividend-release") };
    const ok = await runAction("dividend_reserve_released", request, () =>
      api.post(`/api/v1/finance/dividends/statements/${encodeURIComponent(row.statementId!)}/release-reserve`, request));
    if (ok) reserveRows.reload();
  }

  async function submitReject() {
    if (!rejectTarget) return;
    if (!rejectReason.trim()) {
      setFormError(TEXT.reasonRequired);
      return;
    }
    const request = { idempotencyKey: nextKey("dividend-reject"), note: rejectReason.trim() };
    const ok = await runAction("dividend_rejected", request, () =>
      api.post(`/api/v1/finance/dividends/statements/${encodeURIComponent(rejectTarget.id)}/reject`, request));
    if (ok) {
      setRejectTarget(null);
    }
  }

  function validateLegal(): string | null {
    if (fixedYuanToCent(legalForm.amountYuan) === null || !legalForm.amountYuan.trim()) return TEXT.legalAmountInvalid;
    if (!legalForm.taxAccountingRef.trim()) return TEXT.legalTaxRefRequired;
    if (!legalForm.resolutionRef.trim()) return TEXT.legalResolutionRequired;
    return null;
  }

  async function submitLegal() {
    if (!legalTarget) return;
    const invalid = validateLegal();
    if (invalid) return setFormError(invalid);
    const request = {
      idempotencyKey: nextKey("dividend-legal"),
      legalDistributableCent: fixedYuanToCent(legalForm.amountYuan),
      taxAccountingRef: legalForm.taxAccountingRef.trim(),
      resolutionRef: legalForm.resolutionRef.trim(),
      note: legalForm.note.trim() || null,
    };
    const ok = await runAction("dividend_legal_confirmed", request, () =>
      api.post(`/api/v1/finance/dividends/statements/${encodeURIComponent(legalTarget.id)}/legal-confirmation`, request));
    if (ok) {
      setLegalTarget(null);
    }
  }

  // ── 明细抽屉 ─────────────────────────────────────────────

  async function openDetail(row: DividendStatementRow) {
    try {
      const data = await api.get<DividendStatementDetail>(
        `/api/v1/finance/dividends/statements/${encodeURIComponent(row.id)}`);
      const statement = data.statement ?? row;
      const merchant = merchants.find((m) => m.id === statement.merchantId);
      // 234-R2：按该单所用方案版本列各方比例。
      const version = plans.find((plan) => plan.id === statement.planId);
      // 273-R3（PGM:436「分红方案提交时须附借款清偿情况」）：逐笔列借款清偿情况（读不到不阻断详情）。
      // 第十八批 DF 段 459-R6 J459-17：按该单取，随单列出出借日不晚于该单提交日的借款，未还本息与状态按提交时（草稿按今天）。
      const loans = await api.get<DividendBarLoanRow[]>(`/api/v1/finance/dividends/loans?statement_id=${encodeURIComponent(row.id)}`)
        .catch(() => null);
      const fields: RowDetailField[] = [
        { label: "商户", value: merchant ? merchantLabel(merchant) : statement.merchantId ?? "—" },
        { label: "期间", value: `${statement.periodLabel ?? "—"}（${cnDate(statement.periodStart)} ~ ${cnDate(statement.periodEnd)}）` },
        { label: "类别 / 状态", value: `${DIVIDEND_KIND_LABELS[statement.kind ?? ""] ?? statement.kind} / ${DIVIDEND_STATUS_LABELS[statement.status ?? ""] ?? statement.status}` },
        { label: "主理人", value: statement.principalUserId ?? "—" },
        { label: "分成比例", value: version ? shareholdersDetailText(version) : shareSplitText(statement.platformShareBps, []) },
        { label: "代扣税率", value: bpsToPercentText(statement.taxRateBps) },
        { label: "基数构成", value: `收入域：${(statement.revenueDomains ?? []).map((d) => DOMAIN_LABELS[d] ?? d).join("、") || "—"}；扣减销货成本、全部费用与该期税费` },
        { label: "该期税费合计", value: `¥${centToYuan(statement.periodTaxCent)}` },
        { label: "其他股东应得合计", value: `¥${centToYuan(statement.otherShareholdersGrossCent ?? 0)}` },
        { label: "分配尾差", value: `¥${centToYuan(statement.roundingResidualCent ?? 0)}（多方按比例各自四舍五入的差额，由本经营主体承担）` },
        { label: "借款清偿", value: `¥${centToYuan(statement.loanRepaymentCent ?? 0)}（出单时先偿的到期未还借款本息，逐笔见借款清偿明细行）` },
        { label: "借款清偿情况", value: loans ? loanRepaymentText(Array.isArray(loans) ? loans : []) : "借款清偿情况读取失败" },
        ...(data.lines ?? []).map((line) => ({
          label: DIVIDEND_LINE_LABELS[line.lineType ?? ""] ?? line.lineType ?? "—",
          value: `¥${centToYuan(line.amountCent)}${line.detail ? `（${line.detail}）` : ""}`,
        })),
        { label: "应付款项", value: statement.arApItemId ?? "（审批通过后生成）" },
        ...(statement.rejectReason ? [{ label: "驳回理由", value: statement.rejectReason }] : []),
        { label: "算单时间", value: cnDate(statement.createdAt) },
        { label: "计算单号", value: statement.id },
      ];
      setDetail({ title: `分红计算单 · ${statement.periodLabel ?? statement.id}`, fields });
    } catch (detailError) {
      setGlobalError(detailError instanceof Error ? detailError.message : TEXT.detailFailed);
    }
  }

  const merchantOptions = merchants.filter((m) => m.status === "active" || m.status === undefined);
  // 234-R1：同商户已有待审批版本时，各版本行的「修改」禁用（后端同时只收一个待审批版本）。
  const pendingMerchants = new Set(plans.filter((plan) => plan.versionState === "pending").map((plan) => plan.merchantId));
  // 第十八批 DF 段收尾复核（规矩 36；BSM:1794「有最高权限的管理者：审批分红单」）：审批通过、驳回后端只认最高权限本人（314-R1，其余 403
  // MASTER_APPROVAL_REQUIRED）；459-R5 放开分红单读取后平台财务等也看得到待审批单，最高权限以外先置灰写明原因（判法同 WecomComplianceReviewPage）。
  const masterOnlyReason = user.id === "usr_master_authority" && user.accountType === "master_authority" ? "" : "分红单须由最高权限本人审批";
  const empty = !rows.loading && rows.total === 0 && !merchantFilter && !kindFilter && !statusFilter && !periodFilter;

  return (
    <section data-testid="finance-dividends-page">
      <AdminPageHeader title={TEXT.title} description={TEXT.description} />

      {/* ── 分红方案配置 ─────────────────────────────────────── */}
      <h3>分红方案</h3>
      <div className="admin-form-row">
        <PermissionButton
          permissionsState={effectivePermissions}
          permissions={MANAGE_PERMS}
          data-testid="dividend-plan-create-open"
          onClick={openCreatePlan}
        >＋ 新建分红方案</PermissionButton>
        <span className="admin-muted-action">每次调整生成新版本，经最高权限审批后自生效起始日起生效；每期正式单按该期期末日已生效的版本出单，历史单按单内所记版本追溯。待审批的版本提交人本人或最高权限可以撤回，审批人那边的复核单一并撤掉；已批准的不能撤回，不要的话另提一版新版本，同一生效起始日会被拒，只能填晚一天的日期。</span>
        {planNotice ? <span className="admin-muted-action" data-testid="dividend-plan-notice">{planNotice}</span> : null}
      </div>
      <div className="admin-table-scroll">
        <table className="admin-table" data-testid="dividend-plan-table">
          <thead><tr><th>商户</th><th>主理人</th><th>持股比例</th><th>周期</th><th>发放付账日</th><th>基数构成</th><th>生效起始日</th><th>理由</th><th>版本状态</th><th>操作</th></tr></thead>
          <tbody>
            {plans.length === 0 ? (
              <tr data-testid="dividend-plan-table-empty"><td colSpan={10} className="admin-muted-action">暂无分红方案，点「新建分红方案」配置。</td></tr>
            ) : plans.map((plan) => (
              <tr key={plan.id} data-testid={`dividend-plan-row-${plan.id}`}>
                <td>{merchants.find((m) => m.id === plan.merchantId) ? merchantLabel(merchants.find((m) => m.id === plan.merchantId)!) : plan.merchantId}</td>
                <td>{plan.principalName ? `${plan.principalName}（${plan.principalUserId}）` : plan.principalUserId}</td>
                <td>{shareSplitText(plan.platformShareBps, plan.otherShareholders)}{plan.platformShareMinBps == null ? "" : `（平台上下限 ${bpsToPercentText(plan.platformShareMinBps)}～${bpsToPercentText(plan.platformShareMaxBps ?? undefined)}）`}</td>
                <td>
                  {periodText(plan.periodType, plan.periodMinMonths, plan.periodMaxMonths)}
                  {/* 第十八批 DS 段第 624 条 624-R2（看-14「系统需要出一张过渡期单补期」；JDS-05；规矩 19）：改周期类型的版本留下过渡期时写明按过渡期标签出单。 */}
                  {plan.transitionPeriodLabel ? (
                    <div className="admin-muted-action" data-testid={`dividend-plan-transition-${plan.id}`}>改周期留下过渡期 {plan.transitionPeriodLabel}，请按此标签出单</div>
                  ) : null}
                </td>
                <td>{PAY_SLOT_LABELS[String(plan.payoutPaySlot ?? "")] ?? "—"}</td>
                <td>{(plan.revenueDomains ?? []).map((d) => DOMAIN_LABELS[d] ?? d).join("、")}</td>
                <td>{plan.effectiveFrom ?? "—"}</td>
                <td>{plan.reason ?? "—"}</td>
                <td>
                  {versionStateText(plan)}
                  {/* 第十八批 DR 段第 622 条（2026-12-15 18DR 控制席判定第 7 点，JDR2-03；规矩 19）：待审批版本的生效起始日期已早于该商户当前营业日
                      （后端判，与批准时记已过期同一判断）时写明。 */}
                  {plan.versionState === "pending" && plan.effectiveTiming === "passed" ? (
                    <div className="admin-muted-action" data-testid={`dividend-plan-timing-${plan.id}`}>{PASSED_VOID}</div>
                  ) : null}
                </td>
                <td>
                  {plan.versionState === "in_force" || plan.versionState === "scheduled" ? (
                    <PermissionButton
                      permissionsState={effectivePermissions}
                      permissions={MANAGE_PERMS}
                      data-testid={`dividend-plan-edit-${plan.id}`}
                      disabled={pendingMerchants.has(plan.merchantId)}
                      onClick={() => openEditPlan(plan)}
                    >修改</PermissionButton>
                  ) : null}
                  {plan.versionState === "pending" ? (
                    <>
                      <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE_PERMS}
                        data-testid={`dividend-plan-withdraw-${plan.id}`}
                        disabled={busyAction !== "" || !canWithdrawPlan(plan)}
                        disabledHint={canWithdrawPlan(plan) ? undefined : PLAN_WITHDRAW_HINT}
                        onClick={() => void withdrawPlan(plan)}>撤回</PermissionButton>
                      {canWithdrawPlan(plan) ? null
                        : <span className="admin-muted-action" data-testid={`dividend-plan-withdraw-hint-${plan.id}`}>{PLAN_WITHDRAW_HINT}</span>}
                    </>
                  ) : null}
                  {plan.reviewId ? (
                    <button type="button" data-testid={`dividend-plan-review-${plan.id}`}
                      onClick={() => navigateTo?.("ADM-GOV-009", plan.reviewId ?? undefined)}>查看审批原件</button>
                  ) : null}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>

      {/* ── 期间作业 ─────────────────────────────────────────── */}
      <h3>期间作业</h3>
      <div className="admin-form-row" data-testid="dividend-compute-row">
        <label>期间标签<input data-testid="dividend-compute-label" type="text" placeholder="月份 2026-07 / 季度 2026-Q3 / 半年 2026-H1 / 年度 2026 / 过渡期 2026-01~2026-02" value={computeLabel} onChange={(event) => setComputeLabel(event.target.value)} /></label>
        <label>类别<select data-testid="dividend-compute-kind" value={computeKind} onChange={(event) => setComputeKind(event.target.value)}>
          <option value="official">正式单（进入审批发放）</option>
          <option value="preview">月度预览（只看不发）</option>
        </select></label>
        <PermissionButton
          permissionsState={effectivePermissions}
          permissions={MANAGE_PERMS}
          data-testid="dividend-compute-run"
          disabled={busyAction === "dividend_computed"}
          onClick={runCompute}
        >生成分红计算单</PermissionButton>
        <span className="admin-muted-action">对期末日已生效的方案各算一张；重跑幂等：草稿/预览/已驳回作废重算，已进入审批流跳过。请先完成该期费用自动挂接，费用不全会低估扣减。</span>
      </div>
      {computeNotice ? (
        <div className="admin-form-row" data-testid="dividend-compute-notice">
          <span>本次生成 {computeNotice.computed?.length ?? 0} 张计算单{(computeNotice.skipped?.length ?? 0) > 0 ? `，跳过 ${computeNotice.skipped!.length} 家：` : "。"}</span>
          {(computeNotice.skipped ?? []).map((skip) => (
            <span key={`${skip.merchantId}-${skip.reason}`} className="admin-muted-action">{skip.merchantId}（{skip.reason}）</span>
          ))}
        </div>
      ) : null}

      {/* ── 暂不分红／暂缓分红登记（211-R1，第十八批裁决 43）──────── */}
      <h3>暂不分红／暂缓分红登记</h3>
      <div className="admin-form-row">
        <PermissionButton
          permissionsState={effectivePermissions}
          permissions={MANAGE_PERMS}
          data-testid="dividend-hold-open"
          onClick={() => { setFormError(""); setHoldForm({ ...EMPTY_HOLD_FORM, merchantId: merchants[0]?.id ?? "" }); setHoldModalOpen(true); }}
        >＋ 登记暂不分红／暂缓分红</PermissionButton>
        <span className="admin-muted-action">须主理人与娱乐平台公司协商一致后登记。该期正式单已提交审批或已发放的不能登记，草稿随登记作废；暂不分红该期不出正式单、利润不补分；暂缓分红协商恢复后登记恢复，再照常出单；月度预览照常。</span>
      </div>
      <div className="admin-table-scroll">
        <table className="admin-table" data-testid="dividend-hold-table">
          <thead><tr><th>商户</th><th>期间</th><th>类别</th><th>原因</th><th>协商结果</th><th>登记人 / 时间</th><th>恢复情况</th><th>操作</th></tr></thead>
          <tbody>
            {holds.length === 0 ? (
              <tr data-testid="dividend-hold-table-empty"><td colSpan={8} className="admin-muted-action">暂无暂不分红或暂缓分红登记。</td></tr>
            ) : holds.map((hold) => (
              <tr key={hold.id} data-testid={`dividend-hold-row-${hold.id}`}>
                <td>{merchants.find((m) => m.id === hold.merchantId) ? merchantLabel(merchants.find((m) => m.id === hold.merchantId)!) : hold.merchantId ?? "—"}</td>
                <td>{hold.periodLabel ?? "—"}</td>
                <td>{HOLD_TYPE_LABELS[hold.holdType ?? ""] ?? hold.holdType ?? "—"}</td>
                <td>{hold.reason ?? "—"}</td>
                <td>{hold.negotiationResult ?? "—"}</td>
                <td>{hold.recordedBy ?? "—"} / {cnDate(hold.recordedAt)}</td>
                <td>{hold.liftedAt ? `已恢复（${hold.liftResult ?? "—"}；${hold.liftedBy ?? "—"} / ${cnDate(hold.liftedAt)}）` : hold.holdType === "defer" ? "暂缓中" : "该期不分红"}</td>
                <td className="admin-row-detail-cell">
                  {hold.holdType === "defer" && !hold.liftedAt ? (
                    <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE_PERMS}
                      data-testid={`dividend-hold-lift-open-${hold.id}`}
                      onClick={() => { setFormError(""); setLiftResult(""); setLiftTarget(hold); }}>恢复分红</PermissionButton>
                  ) : null}
                </td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>

      {/* ── 计算单列表 ───────────────────────────────────────── */}
      <h3>分红计算单</h3>
      <div className="admin-form-row" data-testid="dividend-statement-filter">
        <label>商户<select data-testid="dividend-filter-merchant" value={merchantFilter} onChange={(event) => setMerchantFilter(event.target.value)}>
          <option value="">全部商户</option>
          {merchantOptions.map((m) => <option key={m.id} value={m.id}>{merchantLabel(m)}</option>)}
        </select></label>
        <label>类别<select data-testid="dividend-filter-kind" value={kindFilter} onChange={(event) => setKindFilter(event.target.value)}>
          <option value="">全部类别</option>
          {Object.entries(DIVIDEND_KIND_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
        </select></label>
        <label>状态<select data-testid="dividend-filter-status" value={statusFilter} onChange={(event) => setStatusFilter(event.target.value)}>
          <option value="">全部状态</option>
          {Object.entries(DIVIDEND_STATUS_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
        </select></label>
        <label>期间<input data-testid="dividend-filter-period" type="text" placeholder="2026-07 / 2026-Q3 / 2026-H1 / 2026" value={periodFilter} onChange={(event) => setPeriodFilter(event.target.value)} /></label>
      </div>

      {merchantsResource.error ? <div className="admin-state" data-testid="finance-dividends-merchants-degraded">商户名单读取失败：{merchantsResource.error.message}；商户一栏先显示编号</div> : null}
      <AdminDataState loading={rows.loading || merchantsResource.loading || plansResource.loading} error={rows.error ?? plansResource.error} empty={empty} onRetry={rows.reload}>
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="dividend-statement-table">
            <thead><tr><th>期间</th><th>商户</th><th>类别</th><th>净利润（元）</th><th>主理人应得（元）</th><th>代扣税（元）</th><th>实发（元）</th><th>状态</th><th>操作</th></tr></thead>
            <tbody>
              {rows.rows.length === 0 ? (
                <tr data-testid="dividend-statement-table-empty"><td colSpan={9} className="admin-muted-action">当前筛选下暂无计算单。</td></tr>
              ) : rows.rows.map((row) => (
                <tr key={row.id} className="admin-row-clickable" tabIndex={0} data-testid={`dividend-statement-row-${row.id}`}
                  onClick={() => void openDetail(row)}
                  onKeyDown={(event) => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); void openDetail(row); } }}>
                  <td>{row.periodLabel ?? "—"}</td>
                  <td>{merchants.find((m) => m.id === row.merchantId) ? merchantLabel(merchants.find((m) => m.id === row.merchantId)!) : row.merchantId ?? "—"}</td>
                  <td>{DIVIDEND_KIND_LABELS[row.kind ?? ""] ?? row.kind ?? "—"}</td>
                  <td className="admin-num" style={{ textAlign: "right" }}>{centToYuan(row.netProfitCent)}</td>
                  <td className="admin-num" style={{ textAlign: "right" }}>{centToYuan(row.principalGrossCent)}</td>
                  <td className="admin-num" style={{ textAlign: "right" }}>{centToYuan(row.taxCent)}</td>
                  <td className="admin-num" style={{ textAlign: "right" }}>{centToYuan(row.payoutCent ?? row.principalNetCent)}</td>
                  <td>
                    {DIVIDEND_STATUS_LABELS[row.status ?? ""] ?? row.status ?? "—"}
                    {row.kind !== "preview" && (row.status === "approved" || row.status === "paid") ? (
                      <span className="admin-muted-action" data-testid={`dividend-period-locked-${row.id}`}
                        title="该期间已完成分红核算：费用台账（含自动挂接）已冻结、不能再录入/冲销（费用侧冻结；营收/成本源头不锁，本单金额已快照冻结）">
                        {" "}· 费用侧已关账
                      </span>
                    ) : null}
                  </td>
                  <td className="admin-row-detail-cell" onClick={(event) => event.stopPropagation()}>
                    <button type="button" className="admin-row-detail-btn" aria-label="查看分红计算单明细" onClick={(event) => { event.stopPropagation(); void openDetail(row); }}>查看详情</button>
                    {row.status === "draft" ? (
                      <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE_PERMS}
                        data-testid={`dividend-legal-open-${row.id}`}
                        onClick={() => { setFormError(""); setLegalForm({ amountYuan: "", taxAccountingRef: "", resolutionRef: "", note: "" }); setLegalTarget(row); }}>登记依法可分配金额</PermissionButton>
                    ) : null}
                    {row.status === "draft" && row.legalDistributableCent != null ? (
                      <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE_PERMS}
                        data-testid={`dividend-submit-${row.id}`}
                        onClick={() => void runTransition(row, "dividend_submitted", "submit")}>提交审阅</PermissionButton>
                    ) : null}
                    {row.status === "draft" && row.legalDistributableCent == null ? (
                      <span className="admin-muted-action">须先登记依法可分配金额</span>
                    ) : null}
                    {row.status === "pending_review" ? (
                      <>
                        <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE_PERMS}
                          data-testid={`dividend-approve-${row.id}`}
                          disabled={masterOnlyReason !== ""} disabledHint={masterOnlyReason || undefined}
                          onClick={() => void runTransition(row, "dividend_approved", "approve")}>审批通过</PermissionButton>
                        <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE_PERMS}
                          data-testid={`dividend-reject-open-${row.id}`}
                          disabled={masterOnlyReason !== ""} disabledHint={masterOnlyReason || undefined}
                          onClick={() => { setFormError(""); setRejectReason(""); setRejectTarget(row); }}>驳回</PermissionButton>
                      </>
                    ) : null}
                    {row.status === "approved" ? (
                      <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE_PERMS}
                        data-testid={`dividend-mark-paid-${row.id}`}
                        onClick={() => void runTransition(row, "dividend_paid_marked", "mark-paid")}>标记发放</PermissionButton>
                    ) : null}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          <TablePager testid="dividend-statement-pager" page={rows.page} pageCount={rows.pageCount} total={rows.total} onPrev={rows.prev} onNext={rows.next} />
        </div>
      </AdminDataState>

      {/* ── 发放保护线留存·待释放台账（V304）───────────────────── */}
      <h3>发放保护线留存·待释放台账</h3>
      <div className="admin-form-row" data-testid="dividend-reserve-filter">
        <span className="admin-muted-action">发放保护线留存=暂扣待释放（欠主理人、非平台白拿）。到期由系统自动释放或此处手动释放后，留存转为可发放，主理人经应付流程收款。</span>
        <label>释放状态<select data-testid="dividend-reserve-filter-status" value={reserveFilter} onChange={(event) => setReserveFilter(event.target.value)}>
          <option value="pending">待释放</option>
          <option value="released">已释放</option>
          <option value="">全部</option>
        </select></label>
      </div>
      <AdminDataState loading={reserveRows.loading} error={reserveRows.error} empty={!reserveRows.loading && reserveRows.total === 0} onRetry={reserveRows.reload}>
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="dividend-reserve-table">
            <thead><tr><th>期间</th><th>商户</th><th>留存额（元）</th><th>状态</th><th>释放方式 / 操作人 / 时间</th><th>操作</th></tr></thead>
            <tbody>
              {reserveRows.rows.length === 0 ? (
                <tr data-testid="dividend-reserve-table-empty"><td colSpan={6} className="admin-muted-action">当前筛选下暂无留存记录。</td></tr>
              ) : reserveRows.rows.map((row) => (
                <tr key={row.statementId} data-testid={`dividend-reserve-row-${row.statementId}`}>
                  <td>{row.periodLabel ?? "—"}</td>
                  <td>{merchants.find((m) => m.id === row.merchantId) ? merchantLabel(merchants.find((m) => m.id === row.merchantId)!) : row.merchantId ?? "—"}</td>
                  <td className="admin-num" style={{ textAlign: "right" }}>{centToYuan(row.reserveWithheldCent)}</td>
                  <td>{row.released ? "已释放" : "待释放"}</td>
                  <td>{row.released ? `${row.triggerType === "scheduled" ? "定时自动" : "手动"}${row.releasedBy ? ` / ${row.releasedBy}` : ""}${row.releasedAt ? ` / ${cnDate(row.releasedAt)}` : ""}` : "—"}</td>
                  <td className="admin-row-detail-cell">
                    {!row.released ? (
                      <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE_PERMS}
                        data-testid={`dividend-reserve-release-${row.statementId}`}
                        onClick={() => void releaseReserve(row)}>释放留存</PermissionButton>
                    ) : null}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
          <TablePager testid="dividend-reserve-pager" page={reserveRows.page} pageCount={reserveRows.pageCount} total={reserveRows.total} onPrev={reserveRows.prev} onNext={reserveRows.next} />
        </div>
      </AdminDataState>

      {formError && !planModalOpen && !rejectTarget && !legalTarget && !holdModalOpen && !liftTarget ? (
        <div className="admin-form-error" data-testid="dividend-form-error">{formError}</div>
      ) : null}
      <RowDetailDrawer open={detail !== null} title={detail?.title ?? ""} fields={detail?.fields ?? []} onClose={() => setDetail(null)} />

      {/* ── 方案配置（引导式，新建/修改共用）───────────────────── */}
      <GuidedFlowModal
        open={planModalOpen}
        title={editingPlan ? `修改分红方案 · ${editingPlan.id}` : "新建分红方案"}
        testId="dividend-plan-guided"
        submitTestId="dividend-plan-save"
        submitLabel="提交最高权限审批"
        submitting={busyAction === "dividend_plan_created" || busyAction === "dividend_plan_updated"}
        error={formError || undefined}
        onClose={() => setPlanModalOpen(false)}
        onSubmit={submitPlan}
        steps={[
          {
            title: "商户与主理人",
            description: "主理人=工商登记持股的真实股东（税目按股息红利代扣）；发放走应付台账挂到该账户。",
            validate: () => {
              if (!planForm.merchantId) return TEXT.merchantRequired;
              if (!planForm.principalUserId.trim()) return TEXT.principalRequired;
              return null;
            },
            content: (
              <>
                <label>经营商户<select data-testid="dividend-plan-merchant" value={planForm.merchantId} disabled={editingPlan !== null} onChange={(event) => setPlanForm({ ...planForm, merchantId: event.target.value })}>
                  {merchantOptions.length === 0 ? <option value="">（暂无商户）</option> : null}
                  {merchantOptions.map((m) => <option key={m.id} value={m.id}>{merchantLabel(m)}</option>)}
                </select></label>
                <label>主理人账户编号<input data-testid="dividend-plan-principal" type="text" value={planForm.principalUserId} onChange={(event) => setPlanForm({ ...planForm, principalUserId: event.target.value })} placeholder="如 usr_xxx（系统内账户）" /></label>
                <label>主理人姓名（选填）<input data-testid="dividend-plan-principal-name" type="text" value={planForm.principalName} onChange={(event) => setPlanForm({ ...planForm, principalName: event.target.value })} /></label>
              </>
            ),
          },
          {
            title: "比例与周期",
            description: "80/20 仅为新建预填建议值；代扣税率全平台统一，见页末「分红代扣个税税率」。每次调整生成新版本，经最高权限审批后自生效起始日起生效；每期正式单按该期期末日已生效的版本出单，已出历史单按单内所记版本追溯，不受影响。",
            validate: () => {
              if (percentToBps(planForm.platformSharePercent) === null) return TEXT.shareInvalid;
              const holdersError = shareholdersError(planForm);
              if (holdersError) return holdersError;
              if (!planForm.payoutPaySlot) return TEXT.paySlotRequired;
              const boundsError = periodBoundsError(planForm);
              if (boundsError) return boundsError;
              const shareBoundsMessage = shareBoundsError(planForm);
              if (shareBoundsMessage) return shareBoundsMessage;
              if (!planForm.effectiveFrom) return TEXT.effectiveFromRequired;
              if (!planForm.reason.trim()) return TEXT.changeReasonRequired;
              return null;
            },
            content: (
              <>
                <label>平台比例（%）<input data-testid="dividend-plan-share" type="number" step="0.01" min="0" max="100" value={planForm.platformSharePercent} onChange={(event) => setPlanForm({ ...planForm, platformSharePercent: event.target.value })} /></label>
                <label>平台比例下限（%）<input data-testid="dividend-plan-share-min" type="number" step="0.01" min="0" max="100" value={planForm.platformShareMinPercent} onChange={(event) => setPlanForm({ ...planForm, platformShareMinPercent: event.target.value })} /></label>
                <label>平台比例上限（%）<input data-testid="dividend-plan-share-max" type="number" step="0.01" min="0" max="100" value={planForm.platformShareMaxPercent} onChange={(event) => setPlanForm({ ...planForm, platformShareMaxPercent: event.target.value })} /></label>
                <span>其他股东（工商登记在册的真实股东，个人股东按全平台统一代扣税率代扣、公司股东不代扣）：</span>
                {planForm.otherShareholders.map((row, index) => (
                  <div key={index} className="admin-form-row" data-testid={`dividend-plan-shareholder-${index}`}>
                    <label>名称<input data-testid={`dividend-plan-shareholder-name-${index}`} type="text" value={row.name} onChange={(event) => updateShareholder(index, { name: event.target.value })} /></label>
                    <label>类型<select data-testid={`dividend-plan-shareholder-type-${index}`} value={row.type} onChange={(event) => updateShareholder(index, { type: event.target.value })}>
                      {Object.entries(SHAREHOLDER_TYPE_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
                    </select></label>
                    <label>持股比例（%）<input data-testid={`dividend-plan-shareholder-percent-${index}`} type="number" step="0.01" min="0" max="100" value={row.percent} onChange={(event) => updateShareholder(index, { percent: event.target.value })} /></label>
                    <button type="button" data-testid={`dividend-plan-shareholder-remove-${index}`} onClick={() => setPlanForm({ ...planForm, otherShareholders: planForm.otherShareholders.filter((_, i) => i !== index) })}>删除</button>
                  </div>
                ))}
                <button type="button" data-testid="dividend-plan-shareholder-add" onClick={() => setPlanForm({ ...planForm, otherShareholders: [...planForm.otherShareholders, { name: "", type: "individual", percent: "" }] })}>＋ 添加其他股东</button>
                <span className="admin-muted-action" data-testid="dividend-plan-principal-share">主理人比例 = 100% − 平台比例 − 其他股东合计 = {bpsToPercentText(10000 - (percentToBps(planForm.platformSharePercent) ?? 0) - shareholderShares(planForm).reduce((sum, row) => sum + row.shareBps, 0))}（各方按比例各自四舍五入到分，尾差单列由经营主体承担）。</span>
                {sharesOverLimit(planForm) ? <span className="admin-form-error" data-testid="dividend-plan-shareholder-over">{TEXT.shareholdersOver}</span> : null}
                <label>分红周期<select data-testid="dividend-plan-period-type" value={planForm.periodType} onChange={(event) => setPlanForm({ ...planForm, periodType: event.target.value })}>
                  {Object.entries(PERIOD_TYPE_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
                </select></label>
                <label>周期下限<select data-testid="dividend-plan-period-min" value={planForm.periodMinMonths} onChange={(event) => setPlanForm({ ...planForm, periodMinMonths: event.target.value })}>
                  <option value="">请选择</option>
                  {Object.entries(PERIOD_BOUND_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
                </select></label>
                <label>周期上限<select data-testid="dividend-plan-period-max" value={planForm.periodMaxMonths} onChange={(event) => setPlanForm({ ...planForm, periodMaxMonths: event.target.value })}>
                  <option value="">请选择</option>
                  {Object.entries(PERIOD_BOUND_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
                </select></label>
                <label>发放付账日<select data-testid="dividend-plan-pay-slot" value={planForm.payoutPaySlot} onChange={(event) => setPlanForm({ ...planForm, payoutPaySlot: event.target.value })}>
                  <option value="">请选择</option>
                  {Object.entries(PAY_SLOT_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
                </select></label>
                <span className="admin-muted-action">全平台统一的每月三个付账日之一（出厂为 5、15、25 日，遇非银行工作日顺延）；审批通过后给主理人的应付、留存释放后的应付都落在当天或之后第一个该付账日。</span>
                <label>生效起始日期<input data-testid="dividend-plan-effective-from" type="date" min={planMinDate} value={planForm.effectiveFrom} onChange={(event) => setPlanForm({ ...planForm, effectiveFrom: event.target.value })} /></label>
                <label>调整理由<textarea data-testid="dividend-plan-reason" value={planForm.reason} onChange={(event) => setPlanForm({ ...planForm, reason: event.target.value })} placeholder="如：工商登记持股比例变更" /></label>
                <span className="admin-muted-action">生效起始日期可填今天；提交后经最高权限审批，批准后自该日起生效（填今天的批准即生效）。</span>
                {editingPlan ? (
                  <label>本版本自生效起始日起<select data-testid="dividend-plan-status" value={planForm.status} onChange={(event) => setPlanForm({ ...planForm, status: event.target.value })}>
                    <option value="active">继续出单</option>
                    <option value="ended">停用（不再出单）</option>
                  </select></label>
                ) : null}
              </>
            ),
          },
          {
            title: "分红基数构成",
            description: "净利润 = 计入收入域合计 − 销货成本 − 全部费用类别净额 − 该期税费（已生效的税费实际申报金额）；销货成本、费用与税费一律扣减，不可关闭。",
            validate: () => {
              if (planForm.revenueDomains.length === 0) return TEXT.domainRequired;
              return null;
            },
            content: (
              <>
                <span>计入收入域：</span>
                {Object.entries(DOMAIN_LABELS).map(([value, label]) => (
                  <label key={value}><input data-testid={`dividend-plan-domain-${value}`} type="checkbox" checked={planForm.revenueDomains.includes(value)} onChange={() => setPlanForm({ ...planForm, revenueDomains: toggleToken(planForm.revenueDomains, value) })} />{label}</label>
                ))}
                <label>备注（选填）<textarea data-testid="dividend-plan-note" value={planForm.note} onChange={(event) => setPlanForm({ ...planForm, note: event.target.value })} placeholder="如：与主理人协议约定 80/20" /></label>
              </>
            ),
          },
          {
            title: "扣除项（可选，默认全关）",
            description: "三个可选扣除只削减「发放额」，不改净利润/劈分/代扣口径。默认全关=按税后应得全额发放（与现有口径一致）。",
            validate: () => {
              if (planForm.payoutFloorEnabled) {
                if (percentToBps(planForm.payoutFloorPercent) === null) return TEXT.floorPercentInvalid;
                if (fixedYuanToCent(planForm.payoutFloorFixedYuan) === null) return TEXT.floorFixedInvalid;
              }
              return null;
            },
            content: (
              <>
                <label><input data-testid="dividend-plan-loss-carryforward" type="checkbox" checked={planForm.lossCarryforwardEnabled} onChange={() => setPlanForm({ ...planForm, lossCarryforwardEnabled: !planForm.lossCarryforwardEnabled })} />亏损结转：本期可分配额先扣减该商户往期未弥补亏损累计（关闭仅暂停本期抵扣，历史亏损累计保留、不清零，后续开启继续抵减）</label>
                <label><input data-testid="dividend-plan-arrears-offset" type="checkbox" checked={planForm.arrearsOffsetEnabled} onChange={() => setPlanForm({ ...planForm, arrearsOffsetEnabled: !planForm.arrearsOffsetEnabled })} />欠款抵扣：主理人应得先抵扣主理人本人欠该经营主体尚未结清的款项（台账里往来方为主理人账户的未清应收），抵扣后余额才发放（审批时逐项结算）</label>
                <label><input data-testid="dividend-plan-payout-floor" type="checkbox" checked={planForm.payoutFloorEnabled} onChange={() => setPlanForm({ ...planForm, payoutFloorEnabled: !planForm.payoutFloorEnabled })} />发放保护线：留存一定比例或固定额作为风险准备金暂不发放（留存记为欠主理人的待释放款、非平台白拿，按下方释放规则全额返还主理人）</label>
                {planForm.payoutFloorEnabled ? (
                  <>
                    <label>留存比例（%）<input data-testid="dividend-plan-floor-percent" type="number" step="0.01" min="0" max="100" value={planForm.payoutFloorPercent} onChange={(event) => setPlanForm({ ...planForm, payoutFloorPercent: event.target.value })} /></label>
                    <label>留存固定额（元）<input data-testid="dividend-plan-floor-fixed" type="number" step="0.01" min="0" value={planForm.payoutFloorFixedYuan} onChange={(event) => setPlanForm({ ...planForm, payoutFloorFixedYuan: event.target.value })} /></label>
                    <span className="admin-muted-action">留存 = 抵扣后余额 与（余额×比例与固定额取较大者）取小（钳到可发额上限，实发不为负）。</span>
                    <label>留存释放时点<select data-testid="dividend-plan-release-mode" value={planForm.reserveReleaseMode} onChange={(event) => setPlanForm({ ...planForm, reserveReleaseMode: event.target.value })}>
                      {Object.entries(RESERVE_RELEASE_MODE_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
                    </select></label>
                    {planForm.reserveReleaseMode === "fixed_delay" ? (
                      <label>延后周期数（期）<input data-testid="dividend-plan-release-delay" type="number" step="1" min="1" value={planForm.reserveReleaseDelayPeriods} onChange={(event) => setPlanForm({ ...planForm, reserveReleaseDelayPeriods: event.target.value })} /></label>
                    ) : null}
                    <span className="admin-muted-action">手动释放=仅后台手动放款；下期返还/固定延后/年度末=到期由系统自动释放（全额返还主理人）。释放后留存即转为可发放，主理人经应付流程收款。</span>
                  </>
                ) : null}
              </>
            ),
          },
        ]}
        summary={[
          { label: "经营商户", value: merchantOptions.find((m) => m.id === planForm.merchantId) ? merchantLabel(merchantOptions.find((m) => m.id === planForm.merchantId)!) : (planForm.merchantId || "未选择") },
          { label: "主理人", value: planForm.principalName ? `${planForm.principalName}（${planForm.principalUserId}）` : (planForm.principalUserId || "未填写") },
          { label: "持股比例", value: `${shareSplitText(percentToBps(planForm.platformSharePercent) ?? undefined, shareholderShares(planForm))}（平台上下限 ${planForm.platformShareMinPercent || "?"}%～${planForm.platformShareMaxPercent || "?"}%）` },
          { label: "周期", value: periodText(planForm.periodType, planForm.periodMinMonths, planForm.periodMaxMonths) },
          { label: "发放付账日", value: PAY_SLOT_LABELS[planForm.payoutPaySlot] ?? "未选择" },
          { label: "基数构成", value: `收入域：${planForm.revenueDomains.map((d) => DOMAIN_LABELS[d] ?? d).join("、") || "无"}；扣减销货成本与全部费用` },
          {
            label: "扣除项",
            value: [
              planForm.lossCarryforwardEnabled ? "亏损结转" : null,
              planForm.arrearsOffsetEnabled ? "欠款抵扣" : null,
              planForm.payoutFloorEnabled
                ? `发放保护线（留 ${planForm.payoutFloorPercent || "0"}% 或 ${planForm.payoutFloorFixedYuan || "0"} 元取大，${RESERVE_RELEASE_MODE_LABELS[planForm.reserveReleaseMode] ?? planForm.reserveReleaseMode}${planForm.reserveReleaseMode === "fixed_delay" ? ` ${planForm.reserveReleaseDelayPeriods} 期` : ""}释放）`
                : null,
            ].filter(Boolean).join("、") || "全关（按税后应得全额发放）",
          },
          { label: "生效起始日期", value: planForm.effectiveFrom || "未填写" },
          { label: "调整理由", value: planForm.reason.trim() || "未填写" },
          ...(editingPlan ? [{ label: "本版本自生效起始日起", value: planForm.status === "ended" ? "停用（不再出单）" : "继续出单" }] : []),
        ]}
      />

      {/* ── 依法可分配金额登记（FS-014）────────────────────────── */}
      <GuidedFlowModal
        open={legalTarget !== null}
        title={`登记依法可分配金额 · ${legalTarget?.periodLabel ?? ""}`}
        testId="dividend-legal-guided"
        submitTestId="dividend-legal-save"
        submitLabel="确认登记"
        submitting={busyAction === "dividend_legal_confirmed"}
        error={formError || undefined}
        onClose={() => setLegalTarget(null)}
        onSubmit={submitLegal}
        steps={[
          {
            title: "依法可分配金额与依据",
            description: "依据专业财税核算结果及公司有效分配决议登记。本次分配取「经营算出的可分配额」与本金额中较小者，被压下的部分留在公司、以后不单独补分；当期可分配利润必须先偿还全部到期借款本息，剩余部分才可用于分红；登记后本单作废并按核定额重算出新草稿。",
            validate: validateLegal,
            content: (
              <>
                <label>依法可分配金额（元）<input data-testid="dividend-legal-amount" type="number" step="0.01" min="0" value={legalForm.amountYuan} onChange={(event) => setLegalForm({ ...legalForm, amountYuan: event.target.value })} /></label>
                <label>财税核算依据<input data-testid="dividend-legal-tax-ref" type="text" value={legalForm.taxAccountingRef} onChange={(event) => setLegalForm({ ...legalForm, taxAccountingRef: event.target.value })} placeholder="如：财税核算报告编号" /></label>
                <label>公司分配决议<input data-testid="dividend-legal-resolution-ref" type="text" value={legalForm.resolutionRef} onChange={(event) => setLegalForm({ ...legalForm, resolutionRef: event.target.value })} placeholder="如：股东会决议编号 / 日期" /></label>
                <label>说明（选填）<textarea data-testid="dividend-legal-note" value={legalForm.note} onChange={(event) => setLegalForm({ ...legalForm, note: event.target.value })} placeholder="如：已弥补亏损、已提取法定公积" /></label>
              </>
            ),
          },
        ]}
        summary={[
          { label: "计算单", value: legalTarget ? `${legalTarget.periodLabel}（${legalTarget.id}）` : "—" },
          { label: "经营口径净利润", value: `¥${centToYuan(legalTarget?.netProfitCent)}` },
          { label: "依法可分配金额", value: legalForm.amountYuan ? `¥${legalForm.amountYuan}` : "未填写" },
          { label: "财税核算依据", value: legalForm.taxAccountingRef.trim() || "未填写" },
          { label: "分配决议", value: legalForm.resolutionRef.trim() || "未填写" },
        ]}
      />

      {/* ── 暂不分红／暂缓分红登记（211-R1）────────────────────── */}
      <GuidedFlowModal
        open={holdModalOpen}
        title="登记暂不分红／暂缓分红"
        testId="dividend-hold-guided"
        submitTestId="dividend-hold-save"
        submitLabel="确认登记"
        submitting={busyAction === "dividend_hold_recorded"}
        error={formError || undefined}
        onClose={() => setHoldModalOpen(false)}
        onSubmit={submitHold}
        steps={[
          {
            title: "商户、期间与协商结果",
            description: "须主理人与娱乐平台公司协商一致后登记，原因与协商结果必填，不另走审批。期间标签须与该商户分红方案的周期一致（改周期留下过渡期的按过渡期标签，如 2026-01~2026-02）；该期正式草稿随登记作废。",
            validate: validateHold,
            content: (
              <>
                <label>经营商户<select data-testid="dividend-hold-merchant" value={holdForm.merchantId} onChange={(event) => setHoldForm({ ...holdForm, merchantId: event.target.value })}>
                  {merchantOptions.length === 0 ? <option value="">（暂无商户）</option> : null}
                  {merchantOptions.map((m) => <option key={m.id} value={m.id}>{merchantLabel(m)}</option>)}
                </select></label>
                <label>期间标签<input data-testid="dividend-hold-period" type="text" placeholder="月份 2026-07 / 季度 2026-Q3 / 半年 2026-H1 / 年度 2026 / 过渡期 2026-01~2026-02" value={holdForm.periodLabel} onChange={(event) => setHoldForm({ ...holdForm, periodLabel: event.target.value })} /></label>
                <label>类别<select data-testid="dividend-hold-type" value={holdForm.holdType} onChange={(event) => setHoldForm({ ...holdForm, holdType: event.target.value })}>
                  <option value="">请选择</option>
                  {Object.entries(HOLD_TYPE_LABELS).map(([value, label]) => <option key={value} value={value}>{label}</option>)}
                </select></label>
                <label>原因<textarea data-testid="dividend-hold-reason" value={holdForm.reason} onChange={(event) => setHoldForm({ ...holdForm, reason: event.target.value })} /></label>
                <label>协商结果<textarea data-testid="dividend-hold-negotiation" value={holdForm.negotiationResult} onChange={(event) => setHoldForm({ ...holdForm, negotiationResult: event.target.value })} /></label>
              </>
            ),
          },
        ]}
        summary={[
          { label: "经营商户", value: merchantOptions.find((m) => m.id === holdForm.merchantId) ? merchantLabel(merchantOptions.find((m) => m.id === holdForm.merchantId)!) : (holdForm.merchantId || "未选择") },
          { label: "期间", value: holdForm.periodLabel.trim() || "未填写" },
          { label: "类别", value: HOLD_TYPE_LABELS[holdForm.holdType] ?? "未选择" },
          { label: "原因", value: holdForm.reason.trim() || "未填写" },
          { label: "协商结果", value: holdForm.negotiationResult.trim() || "未填写" },
        ]}
      />

      {/* ── 恢复暂缓分红（211-R1）────────────────────────────── */}
      <GuidedFlowModal
        open={liftTarget !== null}
        title={`恢复分红 · ${liftTarget?.periodLabel ?? ""}`}
        testId="dividend-hold-lift-guided"
        submitTestId="dividend-hold-lift-save"
        submitLabel="确认恢复"
        submitting={busyAction === "dividend_hold_lifted"}
        error={formError || undefined}
        onClose={() => setLiftTarget(null)}
        onSubmit={submitLift}
        steps={[
          {
            title: "恢复分红的协商结果（必填）",
            description: "双方协商恢复后登记，之后该期照常出正式单。",
            validate: () => (liftResult.trim() ? null : TEXT.liftResultRequired),
            content: (
              <label>协商结果<textarea data-testid="dividend-hold-lift-result" value={liftResult} onChange={(event) => setLiftResult(event.target.value)} /></label>
            ),
          },
        ]}
        summary={[
          { label: "期间", value: liftTarget?.periodLabel ?? "—" },
          { label: "暂缓原因", value: liftTarget?.reason ?? "—" },
          { label: "恢复协商结果", value: liftResult.trim() || "未填写" },
        ]}
      />

      {/* ── 驳回（理由必填）─────────────────────────────────── */}
      <GuidedFlowModal
        open={rejectTarget !== null}
        title={`驳回分红计算单 · ${rejectTarget?.periodLabel ?? ""}`}
        testId="dividend-reject-guided"
        submitTestId="dividend-reject-save"
        submitLabel="确认驳回"
        submitting={busyAction === "dividend_rejected"}
        error={formError || undefined}
        onClose={() => setRejectTarget(null)}
        onSubmit={submitReject}
        steps={[
          {
            title: "驳回理由（必填）",
            description: "驳回后可修正数据（如补挂费用）再重算：旧单作废、按当前口径出新草稿单。",
            validate: () => (rejectReason.trim() ? null : TEXT.reasonRequired),
            content: (
              <label>理由<textarea data-testid="dividend-reject-note" value={rejectReason} onChange={(event) => setRejectReason(event.target.value)} placeholder="如：能耗费未挂接完整，费用低估" /></label>
            ),
          },
        ]}
        summary={[
          { label: "计算单", value: rejectTarget ? `${rejectTarget.periodLabel}（${rejectTarget.id}）` : "—" },
          { label: "理由", value: rejectReason.trim() || "未填写" },
        ]}
      />

      {/* ── 243-R1 酒吧关停结算（BSM:1787）──────────────────── */}
      <FinanceDividendCloseoutPanel api={api} effectivePermissions={effectivePermissions} setActionResult={setActionResult}
        setGlobalError={setGlobalError} plans={plans} merchants={merchants} />

      {/* ── 271-R2 分红代扣个税税率（BSM:1776 全平台统一）──────── */}
      <FinanceDividendTaxRatePanel api={api} user={user} effectivePermissions={effectivePermissions} setActionResult={setActionResult} setGlobalError={setGlobalError} />

      {/* ── 273-R3 酒吧借款（PGM:436 分红前置）──────────────── */}
      <FinanceDividendLoansPanel api={api} effectivePermissions={effectivePermissions} setActionResult={setActionResult} setGlobalError={setGlobalError} merchants={merchants} />
    </section>
  );
}
