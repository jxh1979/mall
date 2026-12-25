import React from "react";
import { FIELD_LABELS } from "../i18n/fieldLabels";
import { formatBusinessStatus } from "../i18n/statusLabels";
import { COMPLIANCE_ITEM_TYPE_LABELS } from "../i18n/complianceLabels";
import { formatReviewValue } from "../i18n/reviewLabels";
import { AdminDataState } from "../components/AdminDataState";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { HighRiskConfirm } from "../components/HighRiskConfirm";
import { PermissionButton } from "../security/Can";
import { useAdminAction } from "../hooks/useAdminAction";
import { useAdminResource } from "../hooks/useAdminResource";
import type { AdminPageProps } from "../types";
import { cnDate } from "../components/RowDetailDrawer";
import { withBase } from "../../basePath";
import { RetroApplicationSummary } from "./retro/RetroApplicationSummary";
import { PoolOverflowApply, poolOverflowOf, type PoolOverflowTarget } from "./retro/PoolOverflowApply";
import { PASSED_VOID, reviewTimingText } from "./effectiveTiming";
import { methods as partialCoverMethods } from "./BarPayrollPage";
import { payrollDayKinds } from "./StaffPayrollCalendarForm";
import { componentTypes, leaveModes, methods, units, worktimeSystems } from "./StaffPayrollSchemeForm";

// 文件版本：V0.18

// M087-A-02（PGM-1.7.1「发起单据时只需指定该事项的最终审批人，系统按组织层级自动补全……逐级审批」「任一节点驳回则整单退回起草人」
// 「主线与各条平行线全部通过……才生效」）：审批链与节点裁决页——查看某复核单的主线/平行线节点，逐节点通过、驳回或转交；
// 组织层级补齐后可重生成未生成的链。

type PendingRow = {
  decision: { reviewId: string; reviewStatus: string; actionType?: string | null; objectType?: string | null; objectId?: string | null; initiatedBy?: string | null; approvalLevel?: string | null; reason?: string | null; evidenceAttachmentIds?: string[];
    effectiveFrom?: string | null; effectiveTiming?: string | null };
  schedule?: { dueAt?: string | null; escalationCount?: number | null; forwardedTo?: string | null } | null;
};
type ChainNode = {
  nodeId: string; reviewId: string; lineCode: string; seq: number; approverKind: string; approverId?: string | null; status: string;
  decidedBy?: string | null; decidedAt?: string | null; forwardedTo?: string | null; forwardedBy?: string | null; escalationCount?: number | null;
};

const VIEW_PERMISSION = "governance.supervisor_review.view";
const MANAGE_PERMISSION = "governance.supervisor_review.manage";
const APPROVE_PERMISSION = "governance.supervisor_review.approve";

const TEXT = {
  title: "审批链与节点裁决",
  description: "每张复核单按组织层级生成主线节点（发起人的直接上级逐级到最终审批人），需要平行线的另有各部门线节点；逐节点裁决，全部通过才生效，任一节点驳回整单退回起草人。组织层级未维护的单据链未生成，须先维护直接上级再重生成。",
  loadFailed: "审批链读取失败",
  actionFailed: "审批链操作失败",
  pending: "待复核单据",
  noPending: "当前没有待复核记录",
  chain: "审批链节点",
  noChain: "该单据尚未生成审批链（发起人的直接上级未维护）",
  noHrChain: "该单据尚未生成审批链：直接上级、人力会签人或该店所属经营域公司的审批人没有配齐，补齐后重新生成（薪资方案、计薪依据须重新起草提交）；仍缺什么会在下方写明",
  unselected: "请先在待复核单据中选择一张单据",
  line: "审批线",
  seq: "序号",
  kind: "节点类型",
  approver: "审批人",
  status: "状态",
  forwardedTo: "已转交给",
  escalations: "升级次数",
  decidedBy: "裁决人",
  comment: "审批意见",
  approve: "通过当前节点",
  reject: "驳回（整单退回起草人）",
  forward: "转交当前节点",
  forwardTarget: "转交给（账号）",
  regenerate: "重生成审批链",
  select: "查看链",
  chosen: "当前单据",
};

const KIND_ZH: Record<string, string> = { user: "直接上级", master: "最高权限主会话", role: "指定角色" };
const STATUS_ZH: Record<string, string> = { pending: "待审", approved: "已通过", rejected: "已驳回", cancelled: "已作废" };
// 第十八批 AM 段第 241 条 241-R2：付款确认面板（PaymentConfirmationPanel）共用本表。
export const LINE_LABELS: Record<string, string> = { business_review: "业务审核线", operation_review: "运营审核线", hr_review: "人力审核线（人力会签）", finance_review: "财务审核线", tax_review: "税务审核线", legal_review: "法务审核线", merchant_finance_review: "商户财务复核" };

const TAX_FIELD_LABELS: Record<string, string> = {
  // 第十八批 E 段第 22 条 证照宽限期申请快照。
  itemName: "证照名称", itemType: "证照类型", documentNo: "证照编号", graceDays: "宽限天数", graceUntil: "宽限截止日",
  id: "原件编号", category: "专业认定税目", version: "版本", effectiveFrom: "生效日期", applicabilityBasis: "适用依据",
  calculationBasis: "计算依据", roundingRule: "金额舍入规则", brackets: "完整税档", seq: "档次", incomeFloorCent: "收入下限",
  incomeCeilingCent: "收入上限（空为无上限）", incomeBaseBps: "收入基数", flatDeductionCent: "固定减除",
  rateBps: "税率", quickDeductionCent: "速算扣除", reason: "申请理由", userId: "员工账号", month: "工资月份",
  projectId: "原所属项目", merchantId: "原所属商户", payerCompanyId: "工资发放主体", taxDate: "税务适用日期",
  identityBasis: "纳税身份依据", transactionBasis: "交易性质依据", professionalBasis: "专业认定依据", incomeCent: "原收入",
  taxCent: "核定税额", taxVersionId: "适用税表编号", sourceLines: "原收入明细", sourceId: "业务来源编号",
  amountCent: "金额", sourceFingerprint: "原收入指纹", calculationSnapshot: "计算原件", versionId: "适用版本编号",
  bracket: "所用档位", grossCent: "计算收入", afterBaseCent: "基数后金额", taxableCent: "计税金额",
  beforeQuickCent: "速算扣除前税额", status: "提交时状态", reviewId: "复核单号", evidenceAttachmentIds: "原件附件编号",
  createdBy: "起草人", createdAt: "起草时间", decidedAt: "决定时间", decidedBy: "决定人",
  previousVersions: "变更前适用版本", proposedConfig: "拟变更配置", zoneId: "所在地时区",
  cutoffHour: "日切小时", minCutoffHour: "日切小时下限", maxCutoffHour: "日切小时上限",
  // 第十八批第 24 条：高价值判定阈值最高权限审批原件。
  highValueThresholdCent: "高价值判定阈值", highValueThresholdMinCent: "阈值下限", highValueThresholdMaxCent: "阈值上限",
  effectiveAt: "拟生效时间", finalApproverId: "组织链最终审批人", attachmentIds: "依据附件编号", idempotencyKey: "提交编号",
  contract: "供货合同原件", terms: "合同执行条款", contractSnapshot: "采购锁定的合同", purchase: "采购申请原件",
  contractNo: "合同编号", supplierId: "供应商编号", itemId: "商品编号", contractMode: "供货方式",
  supplyScope: "供货范围", priceTerms: "价格条款", paymentTermDays: "原合同账期天数", validFrom: "合同开始日期",
  validTo: "合同结束日期", summary: "合同说明", purchasableScope: "可采购商品编号", approvalStatus: "审批状态",
  updatedAt: "更新时间", purchaserEntityId: "我方采购主体编号", settlementMethod: "结算方式", priceBasis: "计价依据",
  unitPrices: "各商品锁定单价", dueAnchor: "到期起算事件", termDays: "账期天数", fixedDueDate: "明确到期日",
  signedOn: "签约日期", prepaymentAmountCent: "预付金额", consignmentSaleBasis: "寄售售出确认依据",
  prepaymentRemainderTerms: "预付余额处理约定", requestNo: "采购申请单号", quantity: "数量",
  expectedArrivalDate: "预计到货日", supplyContractId: "供货合同编号", approvedBy: "批准人", orderedAt: "下单时间",
  actualArrivalDate: "实际到货日", receivedAt: "验收时间", receivedBy: "验收人", purchaseId: "采购申请编号",
  receiptId: "入库验收编号", resolutionType: "处理方式", returnUnitPriceCent: "退货确认单价",
  confirmedAmountCent: "退货确认金额", responsibilityTerms: "费用与责任约定",
  supplierRefundDueDate: "供应商退款到期日", consignmentSaleId: "原寄售售出记录编号",
  lockedAt: "条款锁定时间", approvedAt: "原合同批准时间", contractBasis: "合同及双方确认依据",
  sourcePaymentId: "原实际付款编号", refundDueDate: "退款约定到期日", acceptedQuantity: "累计合格接收数量",
  terminatedQuantity: "已批准终止数量", remainingQuantity: "仍待处理数量", originalItemId: "原应付编号",
  payables: "关联应付原件", payments: "原付款记录", paidAmountCent: "已付金额", unpaidAmountCent: "未付金额",
  availableAmountCent: "尚未使用金额", proposedResolution: "拟处理方案", currentPrepayment: "原预付款情况",
  prepaymentResolution: "预付款余额处理原件", receipts: "历次验收原件", receipt: "原入库验收",
  consignmentSale: "原寄售售出确认", arrivedQuantity: "本次实到数量", rejectedQuantity: "本次拒收数量",
  warehouseId: "仓库编号", locationId: "库位编号", batchId: "原库存批次", movementId: "原库存变动编号",
  unitCostCent: "到货单价", payableId: "原应付编号", confirmedBy: "确认人", confirmedAt: "确认时间",
};

// 证照宽限期申请快照：valid_to 是证照有效期止，不是供货合同的「合同结束日期」。
const COMPLIANCE_FIELD_LABELS: Record<string, string> = { ...TAX_FIELD_LABELS, validTo: "有效期止" };

// 第 564 条 564-R2：薪资方案、计薪日历、计薪事实、扣分分值表、酒吧服务收入规则的原件，中文名取自各自的填写表单。
const PAYROLL_ORIGINALS = ["staff_payroll_scheme", "staff_payroll_calendar", "staff_payroll_period", "staff_performance_rule", "bar_payroll_rule"];
const PAYROLL_FIELD_LABELS: Record<string, string> = {
  ...TAX_FIELD_LABELS,
  projectId: "所属项目", merchantId: "所属商户", effectiveTo: "方案结束日期", positionCode: "适用岗位编号", paymentBasis: "工资支付约定",
  components: "逐项薪资", code: "项目编号", label: "项目名称", type: "项目类型", method: "计算方式", amountCent: "金额或单价", unit: "计量单位", leaveMode: "事假口径",
  performanceRules: "绩效规则", basePoints: "绩效基础分", minPoints: "绩效分下限", maxPoints: "绩效分上限", gradeCoefficients: "各档倍率", aCondition: "A档条件",
  aCoefficientMin: "A档倍率下限", aCoefficientMax: "A档倍率上限", cCoefficientMin: "C档倍率下限", cCoefficientMax: "C档倍率上限",
  cMissedPeriodsMin: "C档连续未达标周期下限", cMissedPeriodsMax: "C档连续未达标周期上限", assessmentPeriodMonthsMin: "绩效周期月数下限", assessmentPeriodMonthsMax: "绩效周期月数上限",
  cMissedPeriods: "C档连续未达标周期", assessmentPeriodMonths: "绩效周期月数", deductionRules: "违规扣分表", deductionRuleReviewId: "扣分表审批单号",
  worktimeTerms: "工时与计薪约定", system: "工时制度", standardDailyMinutes: "每日标准分钟", standardWeeklyMinutes: "每周标准分钟", hourlyBaseCent: "小时计薪基数",
  ordinaryOvertimeBps: "普通日加班比例", restDayOvertimeBps: "休息日加班比例", holidayOvertimeBps: "法定节假日加班比例", approvalBasis: "工时制度批准依据",
  startDate: "开始日期", endDate: "结束日期", days: "逐日性质", date: "日期", kind: "日期性质", sourceBasis: "来源依据",
  schemeVersionId: "薪资方案编号", calendarVersionId: "计薪日历编号", componentFacts: "各项核实数", componentCode: "项目编号", quantity: "已核实数量", denominator: "计算分母",
  embeddedLeaveCent: "公式内已扣事假", appliedLeaveIds: "对应请假单号", evidenceBasis: "核实依据", performanceFacts: "本期绩效事实", aConditionMet: "是否满足A档条件", targetMet: "本期是否达标",
  cycleStart: "工时周期开始日期", cycleEnd: "工时周期结束日期", cycleStandardMinutes: "周期标准分钟", restCompensatedMinutes: "各日已补休分钟",
  agreedDueDate: "约定工资支付日", statutoryDueDate: "法定最迟支付日", ownerCompanyId: "经营主体", deductions: "违规事项与分值",
  ruleKind: "规则类型", values: "规则内容", rateBps: "服务费比例", minimumRateBps: "收费比例下限", maximumRateBps: "收费比例上限", withheldBps: "商户扣留比例",
  minimumWithheldBps: "扣留比例下限", maximumWithheldBps: "扣留比例上限", participants: "参与人", shareUnits: "约定份数", partialCoverMethod: "部分顶班折算",
  platformCompanyId: "所属经营公司", merchantConfirmedBy: "商户确认人", platformConfirmedBy: "平台主管确认人",
};
// 同一个码在不同字段意思不同，按「字段名＋取值」翻，不并进下面只按取值翻的表。
const FIELD_VALUES: Record<string, Record<string, string>> = {
  type: componentTypes, method: methods, unit: units, leaveMode: leaveModes, system: worktimeSystems, kind: payrollDayKinds,
  ruleKind: { charge: "综合体卡座收费比例", allocation: "商户服务费分配" }, partialCoverMethod: partialCoverMethods,
};
const yuan = (cent: number) => `${(cent / 100).toFixed(2)} 元`;

// 第 1059 条 1059-R2：综合体营业日的出厂版本没有上下限。
const BUSINESS_DAY_BOUNDS = ["minCutoffHour", "maxCutoffHour", "minCloseHour", "maxCloseHour"];

function fieldFact(field: string, item: unknown, labels: Record<string, string>): React.ReactNode {
  if (item == null && BUSINESS_DAY_BOUNDS.includes(field)) return "还没定";
  if (typeof item === "number" && field.endsWith("Cent")) return yuan(item);
  if (typeof item === "number" && field.endsWith("Bps")) return `${item / 100}%`;
  if (field === "unitPrices" && item && typeof item === "object") return taxFact(Object.fromEntries(Object.entries(item).map(([goods, cent]) => [goods, yuan(Number(cent))])), labels);
  if (typeof item === "string" && ["status", "approvalStatus"].includes(field)) return formatBusinessStatus(item);
  return (typeof item === "string" && FIELD_VALUES[field]?.[item]) || taxFact(item, labels);
}

function taxFact(value: unknown, labels: Record<string, string> = TAX_FIELD_LABELS): React.ReactNode {
  if (Array.isArray(value)) return value.length ? <ol>{value.map((item, index) => <li key={index}>{taxFact(item, labels)}</li>)}</ol> : "无";
  if (value && typeof value === "object") return !Object.keys(value).length ? "无" : <dl>{Object.entries(value).map(([key, item]) => {
    const field = key.replace(/_([a-z])/g, (_, letter: string) => letter.toUpperCase());
    return <React.Fragment key={key}><dt>{labels[field] ?? FIELD_LABELS[field.replace(/[A-Z]/g, (letter) => `_${letter.toLowerCase()}`)] ?? key}</dt><dd>{fieldFact(field, item, labels)}</dd></React.Fragment>;
  })}</dl>;
  if (typeof value === "boolean") return value ? "是" : "否";
  if (value === "truncate_cent_each_step") return "按专业依据逐步截断到分";
  if (value === "professional_confirmed") return "按专业确认税额";
  if (value === "draft") return "草案";
  const purchaseValues: Record<string, string> = {
    cash_on_delivery: "货到付款", monthly: "按月结算", credit_term: "约定账期", prepaid: "预付款", consignment: "寄售",
    contract_unit_price: "合同固定单价", accepted_actual_unit_price: "合格接收的实际单价", contract_signed: "签约日",
    ordered: "采购下单日", each_receipt: "各次合格接收日", all_fulfilled: "全部数量处理完成日", month_end: "对应月份月末",
    fixed_date: "合同明确日期", confirmed_sale: "寄售确认售出日", replenishment: "补货跟进", terminate: "批准终止余量",
    platform_self_use: "平台自用采购", merchant_self_purchase: "商户自采", platform_purchase_distribution: "平台统采分销",
    refund_unused: "退回未用预付款", reduce_unpaid: "减少未付预付款义务",
  };
  if (typeof value === "string" && purchaseValues[value]) return purchaseValues[value];
  return value == null ? "未填写／不适用" : String(value);
}

function ReviewOriginal({ api, decision }: { api: AdminPageProps["api"]; decision: PendingRow["decision"] }) {
  const reason = decision.reason ?? "";
  let content: React.ReactNode = <p style={{ whiteSpace: "pre-wrap", overflowWrap: "anywhere" }}>{reason || "本单未记录原始说明"}</p>;
  if (["payroll_tax_version", "payroll_tax_assessment", "amusement_business_day_config", "bar_business_day_config", "high_value_threshold", "compliance_expiry_item", "supply_contract", "inventory_purchase_request", "purchase_quantity_resolution", "purchase_return", "purchase_prepayment_resolution", ...PAYROLL_ORIGINALS].includes(decision.objectType ?? "")) {
    const start = reason.indexOf("{");
    if (start >= 0) {
      try {
        const snapshot = JSON.parse(reason.slice(start));
        const compliance = decision.objectType === "compliance_expiry_item";
        if (compliance && typeof snapshot?.item_type === "string") snapshot.item_type = COMPLIANCE_ITEM_TYPE_LABELS[snapshot.item_type] ?? snapshot.item_type;
        content = <><p>{reason.slice(0, start)}</p>{taxFact(snapshot, compliance ? COMPLIANCE_FIELD_LABELS : PAYROLL_ORIGINALS.includes(decision.objectType ?? "") ? PAYROLL_FIELD_LABELS : TAX_FIELD_LABELS)}</>;
      }
      catch { /* 原说明完整保留，解析失败不得伪造或省略税务原件。 */ }
    }
  }
  // 第十八批 DH 段第 395 条 E1-R17（BSM:521「……追溯的范围与影响金额逐笔留痕。」）：追溯适用申请嵌申请摘要（各家、逐笔）。
  if (decision.objectType === "settlement_config_retro_application" && decision.objectId) {
    content = <>{content}<RetroApplicationSummary api={api} id={decision.objectId} /></>;
  }
  return <section data-testid="approval-chain-original"><h3>提交时原始内容与凭证</h3>{content}
    <div>{(decision.evidenceAttachmentIds ?? []).map((id, index) => <a key={id} href={withBase(`/api/v1/evidence/attachments/${encodeURIComponent(id)}/file`)} target="_blank" rel="noreferrer">查看原始凭证 {index + 1} </a>)}</div>
  </section>;
}

function nextKey(prefix: string) {
  return `${prefix}-${Date.now()}`;
}

function readReviewIdFromUrl(): string {
  if (typeof window === "undefined") return "";
  return new URLSearchParams(window.location.search).get("review_id") ?? "";
}

function makeResult(action: string, request: Record<string, unknown>, result: unknown) {
  const reviewId = String(request.reviewId ?? "");
  if (action === "chain_node_approved") {
    const status = result && typeof result === "object" && "reviewStatus" in result ? String((result as { reviewStatus?: unknown }).reviewStatus ?? "") : "";
    return status === "approved" ? `复核单 ${reviewId} 全部节点已通过，单据生效` : `复核单 ${reviewId} 当前节点已通过，等待后续节点审批`;
  }
  if (action === "chain_node_rejected") return `复核单 ${reviewId} 已在当前节点驳回，整单退回起草人`;
  if (action === "chain_node_forwarded") return `复核单 ${reviewId} 当前节点已转交给 ${String(request.forwardedTo ?? "")}`;
  const count = Array.isArray(result) ? result.length : 0;
  return `复核单 ${reviewId} 审批链已重生成，共 ${count} 个节点`;
}

export function ApprovalChainPage({ api, user, setActionResult, setGlobalError, effectivePermissions, focusObjectId, reportViewedObjects }: AdminPageProps) {
  const [pendingRows, setPendingRows] = React.useState<PendingRow[]>([]);
  // 第 23 条 23-R5：敏感页这一次看到的对象（PGM:687「哪个客人、哪个商户、哪些单据」）。
  React.useEffect(() => reportViewedObjects?.("supervisor_review", pendingRows.map((row) => ({ id: row.decision.reviewId }))),
    [pendingRows, reportViewedObjects]);
  const [reviewId, setReviewId] = React.useState<string>(() => focusObjectId || readReviewIdFromUrl());
  const [nodes, setNodes] = React.useState<ChainNode[]>([]);
  const [chainLoaded, setChainLoaded] = React.useState(false);
  const [comment, setComment] = React.useState("");
  const [forwardTarget, setForwardTarget] = React.useState("");
  const [original, setOriginal] = React.useState<PendingRow["decision"] | null>(null);
  const [originalError, setOriginalError] = React.useState<string | null>(null);
  // 第十八批 DP 段第 512 条 512-R4（2026-12-10 18DP 控制席判定第 1、4 点）：发起处响应带超池明细、生效那一步 409 PASS_POOL_OVERFLOW 时当场给「提交超池审批申请」。
  const [overflow, setOverflow] = React.useState<PoolOverflowTarget | null>(null);
  // 第 23 条复核：显示采购价等内容的是读到的复核单原件，已终结、不在待审列表里的也报为这一次看到的对象。
  React.useEffect(() => { if (original) reportViewedObjects?.("supervisor_review", [{ id: original.reviewId }]); }, [original, reportViewedObjects]);
  const selectedReview = original?.reviewId === reviewId ? original : null;
  const canDecide = selectedReview?.reviewStatus === "pending_review" && chainLoaded;

  async function loadOriginal(id: string) {
    setOriginal(null);
    setOriginalError(null);
    setChainLoaded(false);
    try {
      const [record, chain] = await Promise.all([
        api.get<PendingRow["decision"]>(`/api/v1/platform/supervisor-review/${encodeURIComponent(id)}`),
        api.get<ChainNode[]>(`/api/v1/platform/supervisor-review/${encodeURIComponent(id)}/chain`),
      ]);
      if (record.reviewId !== id) throw new Error("复核原件与当前单据不一致，请重新读取");
      setOriginal(record);
      setNodes(chain);
      setChainLoaded(true);
    } catch (loadError) {
      const message = loadError instanceof Error ? loadError.message : TEXT.loadFailed;
      setOriginalError(message);
      setGlobalError(message);
    }
  }

  const { loading, error, reload } = useAdminResource(
    async () => {
      setPendingRows(await api.get<PendingRow[]>("/api/v1/platform/supervisor-review/pending"));
      if (reviewId) await loadOriginal(reviewId);
    },
    { onError: setGlobalError, fallbackMessage: TEXT.loadFailed, onStart: () => setGlobalError(null) },
  );

  const { busyAction, formError, setFormError, runAction } = useAdminAction({
    reload,
    setGlobalError,
    setActionResult,
    makeResult,
    fallbackMessage: TEXT.actionFailed,
  });

  async function selectReview(id: string) {
    setReviewId(id);
    setChainLoaded(false);
    setGlobalError(null);
    await loadOriginal(id);
  }

  function requireReview() {
    if (!reviewId) {
      setFormError(TEXT.unselected);
      return false;
    }
    if (!canDecide) {
      setFormError("请先读取当前复核单原件和审批链，确认仍待审批");
      return false;
    }
    if (!comment.trim()) {
      setFormError("审批意见不能为空");
      return false;
    }
    return true;
  }

  async function decide(decision: "approved" | "rejected") {
    if (!requireReview()) return;
    const request = {
      reviewId,
      idempotencyKey: nextKey(`chain-${decision}`),
      operatorNote: comment.trim(),
      evidenceAttachmentIds: selectedReview?.evidenceAttachmentIds ?? [],
      decision,
      comment: comment.trim(),
    };
    const object = selectedReview;
    setOverflow(null);
    await runAction(decision === "approved" ? "chain_node_approved" : "chain_node_rejected", request, () =>
      api.post(`/api/v1/platform/supervisor-review/${encodeURIComponent(reviewId)}/approve`, {
        idempotencyKey: request.idempotencyKey, operatorNote: request.operatorNote, evidenceAttachmentIds: request.evidenceAttachmentIds,
        decision: request.decision, comment: request.comment,
      }).catch((e: unknown) => {
        if (object?.objectType === "ticket_type_rule_version" && object.objectId) setOverflow(poolOverflowOf(e, "ticket_rule_version", object.objectId));
        throw e;
      }));
  }

  async function forwardNode() {
    if (!reviewId || !forwardTarget.trim()) {
      setFormError("请先选择单据并填写转交账号");
      return;
    }
    const request = { reviewId, idempotencyKey: nextKey("chain-forward"), forwardedTo: forwardTarget.trim(), comment: comment.trim() };
    await runAction("chain_node_forwarded", request, () => api.post(`/api/v1/platform/supervisor-review/${encodeURIComponent(reviewId)}/forward`, {
      idempotencyKey: request.idempotencyKey, forwardedTo: request.forwardedTo, comment: request.comment,
    }));
  }

  async function regenerate() {
    if (!reviewId) {
      setFormError(TEXT.unselected);
      return;
    }
    await runAction("chain_regenerated", { reviewId }, () => api.post(`/api/v1/platform/supervisor-review/${encodeURIComponent(reviewId)}/chain/regenerate`, {}));
  }

  const lines = Array.from(new Set(nodes.map((node) => node.lineCode)));
  const currentNodeIds = new Set(lines.map((line) => nodes.filter((node) => node.lineCode === line && node.status === "pending").sort((a, b) => a.seq - b.seq)[0]?.nodeId).filter(Boolean));
  // 第十八批 DR 段第 622 条 622-R6（2026-12-15 18DR 控制席判定第 1、5 点）：后端随原件给的生效时机——已过的各节点都写（批准确认框同写），今天、以后只在当前节点是
  // 最高权限节点时写；批准、驳回不置灰。
  const effectiveTiming = reviewTimingText(selectedReview?.effectiveTiming, selectedReview?.effectiveFrom,
    nodes.some((node) => currentNodeIds.has(node.nodeId) && node.approverKind === "master"));

  // 第 830 条（规矩 74「再加域公司审批」）：人事单主线上的角色节点，由该店所属经营域的公司审批。
  const hrReview = selectedReview?.approvalLevel === "hr_three_levels_up";

  return (
    <section data-testid="approval-chain-page">
      <AdminPageHeader title={TEXT.title} description={TEXT.description} />
      <AdminDataState loading={loading} error={error} empty={false} onRetry={reload}>
        <h3>{TEXT.pending}</h3>
        {pendingRows.length === 0 ? <div className="admin-muted-action" data-testid="approval-chain-pending-empty">{TEXT.noPending}</div> : (
          <div className="admin-table-scroll">
            <table className="admin-table" data-testid="approval-chain-pending">
              <thead><tr><th>复核单</th><th>动作类型</th><th>对象</th><th>发起人</th><th>档位</th><th>到期</th><th></th></tr></thead>
              <tbody>{pendingRows.map((row) => (
                <tr key={row.decision.reviewId} data-testid={`approval-chain-pending-${row.decision.reviewId}`} className={row.decision.reviewId === reviewId ? "admin-row-selected" : undefined}>
                  <td>{row.decision.reviewId}</td>
                  <td>{formatReviewValue(row.decision.actionType)}</td>
                  <td>{formatReviewValue(row.decision.objectType)} / {row.decision.objectId ?? "-"}</td>
                  <td>{row.decision.initiatedBy ?? "-"}</td>
                  <td>{formatReviewValue(row.decision.approvalLevel)}</td>
                  <td>{row.schedule?.dueAt ? cnDate(row.schedule.dueAt) : "-"}</td>
                  <td><button type="button" data-testid={`approval-chain-select-${row.decision.reviewId}`} onClick={() => void selectReview(row.decision.reviewId)}>{TEXT.select}</button></td>
                </tr>
              ))}</tbody>
            </table>
          </div>
        )}

        <h3>{TEXT.chain}</h3>
        <div className="admin-muted-action" data-testid="approval-chain-current">{TEXT.chosen}：{reviewId || "未选择"}</div>
        {selectedReview ? <ReviewOriginal api={api} decision={selectedReview} /> : null}
        {selectedReview && effectiveTiming ? <p data-testid="approval-chain-effective-timing">{effectiveTiming}</p> : null}
        {selectedReview && selectedReview.reviewStatus !== "pending_review" ? <p>原单状态：{formatBusinessStatus(selectedReview.reviewStatus)}，不能再次裁决。</p> : null}
        {originalError ? <p role="alert" className="admin-inline-error">{originalError}</p> : null}
        {reviewId && chainLoaded && nodes.length === 0 ? (
          <div className="admin-inline-form" data-testid="approval-chain-unresolved">
            <span>{hrReview ? TEXT.noHrChain : TEXT.noChain}</span>
            <PermissionButton permissionsState={effectivePermissions} permissions={[MANAGE_PERMISSION]} disabled={busyAction !== ""} data-testid="approval-chain-regenerate" onClick={() => void regenerate()}>{TEXT.regenerate}</PermissionButton>
          </div>
        ) : null}
        {nodes.length > 0 ? (
          <div className="admin-table-scroll">
            <table className="admin-table" data-testid="approval-chain-nodes">
              <thead><tr><th>{TEXT.line}</th><th>{TEXT.seq}</th><th>{TEXT.kind}</th><th>{TEXT.approver}</th><th>{TEXT.status}</th><th>{TEXT.forwardedTo}</th><th>{TEXT.escalations}</th><th>{TEXT.decidedBy}</th></tr></thead>
              <tbody>{nodes.map((node) => (
                <tr key={node.nodeId} data-testid={`approval-chain-node-${node.lineCode}-${node.seq}`} className={currentNodeIds.has(node.nodeId) ? "admin-row-selected" : undefined}>
                  <td>{node.lineCode === "main" ? "主线" : (LINE_LABELS[node.lineCode] ?? node.lineCode)}</td>
                  <td>{node.seq}</td>
                  <td>{hrReview && node.approverKind === "role" ? "域公司审批" : (KIND_ZH[node.approverKind] ?? node.approverKind)}</td>
                  <td>{node.approverId ?? (node.approverKind === "master" ? "最高权限本人" : hrReview ? "该店所属经营域公司的审批人" : "按角色解析")}</td>
                  <td>{(node.status === "cancelled" && selectedReview?.reviewStatus === "withdrawn" ? "已撤回" : (STATUS_ZH[node.status] ?? node.status)) + (currentNodeIds.has(node.nodeId) ? "（当前）" : "")}</td>
                  <td>{node.forwardedTo ?? "-"}</td>
                  <td>{node.escalationCount ?? 0}</td>
                  <td>{node.decidedBy ? `${node.decidedBy}${node.decidedAt ? ` · ${cnDate(node.decidedAt)}` : ""}` : "-"}</td>
                </tr>
              ))}</tbody>
            </table>
          </div>
        ) : null}

        <div className="admin-form-grid" data-testid="approval-chain-form">
          <label>{TEXT.comment}<input data-testid="approval-chain-comment" value={comment} onChange={(event) => setComment(event.target.value)} /></label>
          <label>{TEXT.forwardTarget}<input data-testid="approval-chain-forward-target" value={forwardTarget} onChange={(event) => setForwardTarget(event.target.value)} /></label>
        </div>
        <div className="admin-form-row" data-testid="approval-chain-actions">
          <HighRiskConfirm
            label={TEXT.approve}
            impact={`将对复核单 ${reviewId || "未选择"} 的当前节点记录通过；全部节点通过后单据生效。${selectedReview?.effectiveTiming === "passed" ? `${PASSED_VOID}。` : ""}`}
            disabled={busyAction !== "" || !canDecide}
            precheck={requireReview}
            onConfirm={() => void decide("approved")}
            permissionsState={effectivePermissions}
            permissions={[APPROVE_PERMISSION]}
            data-testid="approval-chain-approve"
          />
          <HighRiskConfirm
            label={TEXT.reject}
            impact={`将驳回复核单 ${reviewId || "未选择"}，整单退回起草人，其余待审节点作废。`}
            disabled={busyAction !== "" || !canDecide}
            precheck={requireReview}
            onConfirm={() => void decide("rejected")}
            permissionsState={effectivePermissions}
            permissions={[APPROVE_PERMISSION]}
            data-testid="approval-chain-reject"
          />
          <PermissionButton permissionsState={effectivePermissions} permissions={[APPROVE_PERMISSION]} disabled={busyAction !== "" || !reviewId} data-testid="approval-chain-forward" onClick={() => void forwardNode()}>{TEXT.forward}</PermissionButton>
        </div>
        {formError ? <div data-testid="approval-chain-error" className="admin-inline-error">{formError}</div> : null}
        {overflow ? <PoolOverflowApply api={api} effectivePermissions={effectivePermissions} user={user} target={overflow}
          permissions={[APPROVE_PERMISSION]} /> : null}
      </AdminDataState>
    </section>
  );
}
