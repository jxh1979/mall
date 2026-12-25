// 文件版本：V0.26
import React from "react";
import { Tabs } from "antd";
import { AdminDataState } from "../components/AdminDataState";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { BarDiscountRuleFields, BarDiscountRuleList, discountBody, discountError, discountForm, discountSummary, type BarDiscountRule, type DiscountForm } from "../components/BarDiscountRuleFields";
import { GuidedFlowModal, type GuidedStep, type GuidedSummaryItem } from "../components/GuidedFlowModal";
import { PermissionButton } from "../security/Can";
import { hasPermissions } from "../security/PermissionGate";
import { formatBusinessStatus } from "../i18n/statusLabels";
import { ApiError } from "../../shared/apiError";
import type { AdminPageProps, BusinessEntityRow, GovernanceProjectRow } from "../types";
import { InternalPayDaysPanel } from "./InternalPayDaysPanel";
import { DistributionSchemePanel } from "./DistributionSchemePanel";
import { RetroApplicationsPanel } from "./RetroApplicationsPanel";
import { PoolOverflowApply, PoolOverflowStatus, person, poolOverflowOf, poolOverflowSaved, type PoolOverflowSaved, type PoolOverflowTarget } from "./retro/PoolOverflowApply";
import { PASSED_RESUBMIT, effectiveTimingText, type EffectiveTiming } from "./effectiveTiming";
import { WITHDRAW_HINT, cannotHandleHint } from "./configVersions";
import { useScopeDates, type ScopeDates } from "../hooks/useScopeBusinessDate";

// 结算配置中心（新立项）总控页 —— PRD settlement-rebuild §9（ADM-STL-001）。
// 批0：①「看全局」当前生效配置一览；②草案待复核队列 + 复核转正。
// 批1（本文件）：加「通票分账」栏目（antd Tabs 外层）——8 类配置块，每块=当前生效值 + GuidedFlowModal「改」落草案；
//   + 集中的待复核草案队列（转正泛化 /{configType}/{id}/activate；软删仅 merchant_rate/revenue_stream_attribution）。
// 一切写动作走 settlement.config.manage + idempotency_key；转正/软删走后端「差人复核」（自己起草的不能自己转正）。
// 第十八批第 24 条：加「高价值判定」页签——全平台统一阈值连同上下限与理由提交最高权限审批，批准后才生效（不在本页复核转正）。
const MANAGE = ["settlement.config.manage"];
const BASE = "/api/v1/settlement/config";

type ConfigItem = { group: string; key: string; label: string; value: string };
// 第十八批 DR 段第 622 条 622-R5：带生效起始日期的九类与内部结算价另带生效起始日期与生效时机；已过的另带起草人账号与姓名。
type DraftItem = {
  id: string; configGroup: string; summary: string;
  effectiveFrom?: string | null; effectiveTiming?: EffectiveTiming | null; draftedBy?: string | null; draftedByName?: string | null;
  // 第十八批 DS 段第 729 条 729-R3：起草人账号（撤回钮据此置灰）。
  updatedBy?: string | null;
  // 第 1135 条 1135-R8：所属综合体（空＝全国通用）与本人能不能转正、下线。
  projectId?: string | null; canHandle?: boolean;
};
type EffectiveDateRange = { projectId: string; projectName: string; earliestDays: number; latestDays: number; effectiveFrom?: string | null };
type CommissionNoticePeriod = {
  merchantId: string; merchantName: string; noticeDays?: number | null; minDays?: number | null; maxDays?: number | null;
};
type Overview = {
  platformDefaults: ConfigItem[]; pendingDraftCount: number; pendingDrafts: DraftItem[]; commissionNoticePeriods?: CommissionNoticePeriod[];
  effectiveDateRanges?: EffectiveDateRange[]; barDiscountRules?: BarDiscountRule[];
};

// 通票分账配置块 + V340 卡座提成（configGroup 即转正泛化 configType，rank_tiers 例外走 /rank-tiers/activate）。
// 第十八批第 2 条：原「排名档位分账梯子」「商户每客单价 / 固定额」两块已合并为通票分账方案（DistributionSchemePanel），引擎不再读旧表。
type EditKey =
  | "distribution_method"
  | "comprehensive_service_fee"
  | "pass_gift_cost"
  | "combo_discount"
  | "channel_fee"
  | "revenue_stream_attribution"
  | "commission_rate"
  | "commission_notice_period"
  | "high_value_threshold"
  | "effective_date_range"
  | "bar_discount_rule";

type BlockDef = { key: EditKey; title: string; defaultKey?: string; note?: string; endpoint: string };

// 各块：标题 + 当前生效值取自 overview.platformDefaults 的哪个 key（无则块内提示按域/按商户维护）。
const BLOCKS: BlockDef[] = [
  { key: "distribution_method", title: "各酒吧分配方式（第二段）", defaultKey: "distribution_method", endpoint: "distribution-method", note: "两段分配：第一段名单内的酒吧每份票按固定金额或固定单价先拿（不再参与第二段）；其余覆盖酒吧按下方通票分账方案的参与家数档位表分第二段。此处配分配方式与短期经营激励单次有效期上限（按项目可配，出厂 3 个月，须同时配置上下限）。" },
  { key: "comprehensive_service_fee", title: "门票综合服务费", defaultKey: "comprehensive_service_fee", endpoint: "comprehensive-service-fee", note: "按「项目 × 商户 × 票种」配置（商户 / 票种留空 = 通用）。即娱乐平台公司留存 / 项目管理费——与原「项目公司留存比例」为同一项、只扣一次，原留存卡片已并入本费率。" },
  { key: "pass_gift_cost", title: "赠送权益预估成本", defaultKey: "pass_gift_cost", endpoint: "pass-gift-cost", note: "通票分账在进入可分配池之前预扣的一笔「赠送权益预估成本」，归娱乐平台公司。按「项目 × 票种」配置（票种留空 = 通用）：按件计 = 票面各赠送权益数量 × 可用次数 × 提供方内部结算价之和（金额由票面推导，无需手填）；按票计 = 该票种赠送部分的售价整额。商户让利型权益（在票种配置里标明）不进预扣。改动落草案、复核转正后按生效起始日期生效。" },
  // 第十八批 AW 段 293-R2（BSM:754「凑整产生的差额按各业态价格比例，与折扣一并分摊到各域，由各域主管公司按份额各自承担或取得」）：不再配折扣归属；
  // 339-R2（BSM:754「允许误差可配（业务参数，全平台统一可配，出厂默认 5 元，须同时配置上下限）」）：全平台一行，误差与上下限同填。
  { key: "combo_discount", title: "通票凑整参数（允许误差与允许尾数）", defaultKey: "rounding_tolerance_cent", endpoint: "combo-discount", note: "全平台统一配置：运营给通票填的售价与系统按各业态价格×折扣算出的售价，差额超过「通票凑整允许误差」的票一律不许开卖；允许误差须同时配置上下限。" },
  { key: "channel_fee", title: "渠道费用（通路费／销售渠道费）", endpoint: "channel-fee", note: "两层分别配、不可混用：通路费按支付通路（微信、支付宝、聚合支付、银联、刷卡及第三方回款通路，填通路码）配比例，所有付款都扣、官方渠道同样扣；销售渠道费按第三方销售渠道（美团、抖音等，填渠道码，留空＝第三方通用）配比例或每张票固定金额，只有第三方渠道售出的票才扣、官方渠道不扣。两层都在拆分各业态之前从整单扣、由各业态按份额共担。改动落草案并须填生效起始日期（按营业日，可填今天）；复核批准后，填今天的立即生效，填以后日期的到日由系统生效，旧版本留档。" },
  { key: "revenue_stream_attribution", title: "收入流业态归因", endpoint: "revenue-stream-attribution", note: "六业态收入流 → 管理公司 / 业态主体，改动落草案；可对草案「下线」。" },
];

// V340（P0-D）：卡座提成费率原本写死在代码里，收进本页统一维护（「业务策略一律可配、零硬编码全后台可改」）。
// 第十八批 CB 段第 397 条 397-R2（BSM:822「商户消费按商户所属业态的全国有效规则计算」）：积分累计率业务不读，已撤下。
const COMMISSION_POINTS_BLOCKS: BlockDef[] = [
  {
    key: "commission_notice_period",
    title: "提成费率变更通告期",
    endpoint: "commission-notice-period",
    note: "逐店配置提前天数及上下限，批准后按指定营业日生效。已发出的通告仍按原期限执行。",
  },
  {
    key: "commission_rate",
    title: "卡座销售提成费率",
    endpoint: "commission-rate",
    note: "按「项目 × 商户 × 角色档」配置提成率（万分比）；商户留空 = 该项目通用。出厂默认：销售人员 15%（1500）、非销售人员 10%（1000）。须同时填写下限和上限；费率不变、只补上下限的不用先设通告期。",
  },
];

// 第十八批第 24 条（ENUM:164「与后台配置的固定金额阈值比较（安全阈值，全平台统一可配，调整须最高权限审批并留痕，出厂默认 5000 元，
// 须同时配置上下限），大于或等于阈值即高价值」）。
const HIGH_VALUE_BLOCKS: BlockDef[] = [
  {
    key: "high_value_threshold",
    title: "高价值判定阈值（最近一次实际到货价）",
    defaultKey: "high_value_threshold_cent",
    endpoint: "high-value-threshold",
    note: "全平台统一一个金额（当前生效值以分计）：物品最近一次实际到货价大于或等于该值即高价值，退酒、报损、盘点差异共用。出厂默认 5000 元；调整须同时填写阈值的下限与上限和调整理由，提交后进最高权限审批，批准后按生效起始日期生效。",
  },
];

// 第 1139 条 1139-R4（PGM:743 切换日期按综合体配置）。
const DATE_RANGE_BLOCKS: BlockDef[] = [
  {
    key: "effective_date_range",
    title: "生效日期范围",
    endpoint: "effective-date-range",
    note: "按综合体定结算规则的生效起始日期最早、最晚能填到哪天。两头按天数算，填 0 就是当天可以起用；全国通用的配置取各综合体都允许的那几天。",
  },
];

// 第 1122 条 1122-R2（BSM:1070）。
const DISCOUNT_BLOCKS: BlockDef[] = [
  {
    key: "bar_discount_rule",
    title: "现场打折",
    endpoint: "bar-discount-rule",
    note: "按综合体定卡座、散台的折扣下限（现场打折连同代金券、打折券都不能低于它）、各岗位最低能打几折、打折时可选的原因分类。动了折扣下限或它的上下限的须最高权限批准，只改岗位档和原因分类的由另一位同事复核。",
  },
];

const ALL_BLOCKS: BlockDef[] = [...BLOCKS, ...COMMISSION_POINTS_BLOCKS, ...HIGH_VALUE_BLOCKS, ...DATE_RANGE_BLOCKS, ...DISCOUNT_BLOCKS];
// 第十八批 BQ 段第 371 条 371-R2、371-R3（BSM:521「所有涉及钱的配置一律版本化：每次改动生成新版本，必须填写生效起始日期，并先存为草案、
// 经高敏权限“转正”审批通过后按指定日期生效，不即改即生效」）：这些配置的草案须带生效起始日期（不早于今天由后端按营业日判）。
const DATED_KEYS = new Set<EditKey>([
  "distribution_method", "comprehensive_service_fee", "pass_gift_cost", "combo_discount", "channel_fee", "commission_rate", "commission_notice_period",
  "high_value_threshold", "effective_date_range", "bar_discount_rule",
]);

const ROLE_TYPE_OPTIONS: [string, string][] = [
  ["sales", "销售人员"],
  ["non_sales", "非销售人员"],
];

// S8 两段分配（2026-07-28）：可分配池先由「商户每客单价 / 固定额」卡片里配了固定规则的酒吧按绝对金额拿第一段，
//   余额由其余酒吧按排名档位分尽第二段——「按每客单价」「按固定额」已是商户级固定规则，不再是项目级方式选项，
//   本下拉只剩第二段的分配方式。
const METHOD_OPTIONS: [string, string][] = [
  ["by_rank_tier", "按销售排名档位（第二段余额分尽）"],
];
// V368：短期经营激励有效期的单位。运营配「三天的短期激励」和「三个月的短期激励」是同一个动作——
//   同一个输入框填数值，旁边选单位，不用心算 90 天。
const TERM_UNIT_OPTIONS: [string, string][] = [
  ["day", "天"],
  ["month", "月"],
];
// S6：赠送权益预扣两模式（业务系统地图「通票收入分账全流程」原文口径）。
const PREDEDUCT_MODE_OPTIONS: [string, string][] = [
  ["by_ticket_amount", "按票计（该票种赠送部分的售价整额）"],
  ["by_item", "按件计（票面各权益数量 × 可用次数 × 内部结算价之和）"],
];
// 18B 复核后裁决第 11 条「对，下线两个选项（推荐）」：预扣与实付的差额一律留娱乐平台公司（ENUM 第 52 行），不再可选。
const VARIANCE_FIXED_LABEL = "差额留娱乐平台公司";
// 第十八批第 3 条（BSM 第 749 行「渠道费用分两层、性质不同不可混用」）。
const FEE_LAYER_OPTIONS: [string, string][] = [
  ["route", "通路费（按支付通路）"],
  ["sales", "销售渠道费（按第三方销售渠道）"],
];
// V355：收入流 6 → 9，名称按业务速查表「六业态收入归属」与系统地图「通票收入分账全流程」逐字对齐。
export const REVENUE_STREAM_OPTIONS: [string, string][] = [
  ["all_pass_ticket", "通票收入"],
  ["ticket_service_fee", "门票综合服务费"],
  ["pass_gift_cost", "通票赠送权益预估成本"],
  ["table_dining", "订台低消 / 二次消费 / 额外酒水"],
  ["bar_service_fee", "非散台服务费（包厢 / 卡座）"],
  ["supply_goods", "向商户供货的货款"],
  ["amusement_ticket", "游乐票与游乐核销收入"],
  ["performance_ticket", "演出票"],
  ["venue_rent", "场地租金 / 商业租金"],
];
// 每条收入流「按业务约定该归谁」的口径提示（照抄业务口径，防止运营配反了钱的去向）。
const REVENUE_STREAM_HINT: Record<string, string> = {
  all_pass_ticket: "业务约定：归「娱乐平台公司」。",
  ticket_service_fee: "业务约定：归「娱乐平台公司」（即项目管理费 / 娱乐平台公司留存，同一项只扣一次）。",
  pass_gift_cost: "业务约定：归「娱乐平台公司」（票里加赠权益的预估成本，先扣后与提供商户结算）。",
  table_dining: "业务约定：归「各酒吧商户自己」→ 收款方类型请选「各商户自己」。",
  bar_service_fee: "业务约定：归「各酒吧商户自己」→ 收款方类型请选「各商户自己」。",
  supply_goods: "业务约定：归「中央餐饮公司」（供应链主体，向商户供货收货款）。",
  amusement_ticket: "业务约定：归「游乐公司」（游乐票与游乐核销收入统一归此主体，不分给各商户）。",
  performance_ticket: "业务约定：归「传媒公司」。",
  venue_rent: "业务约定：归「长沙项目公司」（资产公司即长沙项目公司，资产业态不单设主体）。",
};
// 收款方类型：有些收入流没有单一收款主体，钱归产生它的各商户自己（订台低消、非散台服务费）；其余只能归某一家公司（1114-R2，后端保存与复核同拦）。
const PER_MERCHANT_STREAMS = ["table_dining", "bar_service_fee"];
const BENEFICIARY_KIND_OPTIONS: [string, string][] = [
  ["entity", "某个经营主体"],
  ["per_merchant", "各商户自己"],
];
// configGroup → 中文（草案队列展示用；未列出的原样显示）。
const GROUP_LABELS: Record<string, string> = {
  distribution_method: "分配方式",
  // 第十八批 CB 段第 398 条 398-R2：通告期、异议期改动落草案，在本队列复核转正。
  distribution_notice_period: "通票分账通告期",
  objection_period: "非积分商户账单异议期",
  rank_tiers: "排名档位",
  merchant_rate: "商户每客/固定额",
  comprehensive_service_fee: "综合服务费",
  pass_gift_cost: "赠送权益预估成本",
  combo_discount: "通票凑整参数",
  channel_fee: "渠道费用",
  revenue_stream_attribution: "收入流归因",
  attribution_rule: "收入归因规则",
  commission_rate: "卡座提成费率",
  commission_notice_period: "提成费率变更通告期",
  // 第十八批第 24 条：全平台「高价值物品」判定阈值（退酒/报损/盘点差异共用一个值，比的是最近一次实际到货价）。
  high_value_threshold: "高价值判定阈值(最近一次实际到货价)",
  // V346（P0-E）：营业额抽成规则在「合同工作台」填写并落草案，在此复核转正后才对结算生效。
  turnover_rent_rule: "营业额抽成规则",
  // 批10/E：内部结算 SKU 目录条目在「内部结算价目录」页维护并落草案，此队列可直接复核转正。
  internal_price_item: "内部结算价目录条目",
  effective_date_range: "生效日期范围",
  bar_discount_rule: "现场打折",
  // 第 1136 条 1136-R8：这五类在物业费、退款分级授权、会员等级与忠诚度三个业务页提交，在此复核转正。
  property_fee_rate: "物业费单价",
  refund_authority_limit: "退款额度",
  member_level: "会员等级",
  check_in_tier: "签到奖励",
  birthday_rule: "生日加倍规则",
};
// 支持「下线」（软删）的草案类型，对齐后端 archive 白名单。
// V340 卡座提成：商户级特例条目须可下线，否则该商户被特例永久遮挡、回落不到项目/全局默认口径。
// 第十八批第 24 条：高价值判定阈值全平台只一行、只经最高权限审批调整，不可下线。
// V346 抽成规则：合同终止/换规则时须可下线，下线后该合同不再产生抽成应收。
// S6 赠送权益预扣：项目/票种特例条目可下线（回落上层默认），全局默认种子由后端守卫拦住。
const ARCHIVABLE = new Set([
  "merchant_rate",
  "revenue_stream_attribution",
  "commission_rate",
  "turnover_rent_rule",
  "pass_gift_cost",
  // 批10/E：目录条目草案可直接下线（弃草案）；生效条目的下线归档在「内部结算价目录」页做。
  "internal_price_item",
]);
// 第十八批 DP 段第 512 条 512-R4（2026-12-10 18DP 控制席判定第 4 点）：草案行写这笔改动超池审批状态的配置组（与超池审批申请的改动类型同名）。
const POOL_TYPES = new Set(["channel_fee", "comprehensive_service_fee", "pass_gift_cost", "internal_price_item"]);

// S2：票种下拉项（/api/v1/ticketing/ticket-types 分页信封的 items 元素，本页只用 id + 票名）。
type TicketTypeOption = { id: string; ticketName?: string; status?: string };
type Form = {
  projectId: string;
  methodType: string;
  specialApprovalTermValue: string;
  specialApprovalTermUnit: string;
  // 第 75 条：有效期上限这一参数的下限、上限（同一单位），与数值、单位四项同时必填。
  specialApprovalTermMinValue: string;
  specialApprovalTermMaxValue: string;
  merchantId: string;
  noticeDays: string;
  minDays: string;
  maxDays: string;
  perGuestCent: string;
  fixedAmountCent: string;
  monthlyCapAmountCent: string;
  ticketTypeId: string;
  // 渠道费用：费用层（route 通路费 / sales 销售渠道费）+ 渠道码（支付通路码或第三方销售渠道码）。
  feeLayer: string;
  channel: string;
  feeBps: string;
  // 1100-R4、1100-R5：渠道费、综合服务费的一对上下限，单位跟计费方式（feeUnit）。
  minFeeValue: string;
  maxFeeValue: string;
  // V369：综合／联合通票凑整允许误差（元，提交时换算成分）；339-R2 连同上下限（元）同填。
  roundingToleranceYuan: string;
  roundingToleranceMinYuan: string;
  roundingToleranceMaxYuan: string;
  // 第十八批 AT 段 292-R2：通票凑整允许尾数（升序数字串，如 "089"；全平台统一，只在全平台默认里提交）。
  roundingAllowedEndings: string;
  revenueStream: string;
  managementEntityId: string;
  beneficiaryKind: string;
  roleType: string;
  rateBp: string;
  minRateBp: string;
  maxRateBp: string;
  // S6 赠送权益预估成本：预扣模式 + 按票计整额（元，提交时换算成分）。
  predeductMode: string;
  ticketGiftAmountYuan: string;
  // 第十八批 DH 段第 395 条 E1-GC-R6（追-136）：按票计整额下限、上限（元）。
  ticketGiftAmountMinYuan: string;
  ticketGiftAmountMaxYuan: string;
  // 第十八批第 24 条：高价值判定阈值与其下限、上限（元，提交时换算成分）＋调整理由。
  highValueThresholdYuan: string;
  highValueThresholdMinYuan: string;
  highValueThresholdMaxYuan: string;
  reason: string;
  // 1139-R4：生效起始日期最早、最晚距今几天。
  earliestDays: string;
  latestDays: string;
  // 1122-R2：现场打折的下限、岗位档与原因分类。
  discount: DiscountForm;
  // 371-R2：生效起始日期（年-月-日）。
  effectiveFrom: string;
};
const EMPTY_FORM: Form = {
  projectId: "", methodType: "by_rank_tier",
  specialApprovalTermValue: "3", specialApprovalTermUnit: "month", specialApprovalTermMinValue: "", specialApprovalTermMaxValue: "",
  merchantId: "", noticeDays: "", minDays: "", maxDays: "",
  perGuestCent: "", fixedAmountCent: "", monthlyCapAmountCent: "", ticketTypeId: "", feeLayer: "route", channel: "", feeBps: "", minFeeValue: "", maxFeeValue: "",
  roundingToleranceYuan: "5", roundingToleranceMinYuan: "", roundingToleranceMaxYuan: "", roundingAllowedEndings: "089", revenueStream: "all_pass_ticket", managementEntityId: "",
  beneficiaryKind: "entity",
  roleType: "sales", rateBp: "", minRateBp: "", maxRateBp: "",
  predeductMode: "by_ticket_amount", ticketGiftAmountYuan: "", ticketGiftAmountMinYuan: "", ticketGiftAmountMaxYuan: "",
  highValueThresholdYuan: "", highValueThresholdMinYuan: "", highValueThresholdMaxYuan: "", reason: "",
  earliestDays: "", latestDays: "", discount: discountForm([], ""),
  effectiveFrom: "",
};

function nextKey(prefix: string) {
  return `stl-${prefix}-${Date.now()}`;
}
// 空 = 全局默认（后端 project_id 须为 NULL 才与种子默认行同 scope；空串会当成独立 scope，故省略字段）。
function orUndef(value: string): string | undefined {
  const t = value.trim();
  return t === "" ? undefined : t;
}
function isIntInRange(value: string, min: number, max: number): boolean {
  const t = value.trim();
  if (!/^-?\d+$/.test(t)) return false;
  const n = Number(t);
  return n >= min && n <= max;
}

// 第 1100 条 1100-R4、1100-R5（BSM:521；BSM:755「两种逐票计费方式互斥」；规矩 112）：填了固定额按分、否则按万分比；通路费没有固定额。
function feeUnit(key: EditKey, form: Form): "分" | "万分比" {
  return (key === "comprehensive_service_fee" || form.feeLayer === "sales") && orUndef(form.fixedAmountCent) !== undefined ? "分" : "万分比";
}
function feeBoundsError(key: EditKey, form: Form, floor: number): string | null {
  const fixed = feeUnit(key, form) === "分";
  const max = fixed ? Number.MAX_SAFE_INTEGER : 10000;
  return isIntInRange(form.minFeeValue, floor, max) && isIntInRange(form.maxFeeValue, floor, max)
    && isIntInRange(fixed ? form.fixedAmountCent : form.feeBps.trim() || "0", Number(form.minFeeValue), Number(form.maxFeeValue))
    ? null : `费用下限、上限须同时填写整数（${feeUnit(key, form)}），且 ${floor} ≤ 下限 ≤ 取值 ≤ 上限${fixed ? "" : " ≤ 10000"}。`;
}

// 草案 summary 里解析 project（rank_tiers 转正按 project 换梯，overview 未单列 projectId，只能从 summary 取）。
// ponytail: 依赖后端 summary 文案格式（'project=<id> ...'），后端改文案需同步；若 DraftItem 加 projectId 字段可去掉此解析。
function projectFromSummary(summary: string): string | undefined {
  const m = /project=(\S+)/.exec(summary);
  if (!m || m[1] === "__DEFAULT__") return undefined;
  return m[1];
}

// 第 1135 条 1135-R8（规矩 36）：够不着的草案先变灰，写明要谁来办；内部结算价由域主管公司批（ENUM:54）。
function handleHint(draft: DraftItem, isMaster: boolean): string | undefined {
  // shortcut: 认后端摘要末尾那句（discountFloorChanged 同一判断），后端改文案要同步；DraftItem 有了专门字段就换掉。
  if (!isMaster && draft.configGroup === "bar_discount_rule" && draft.summary.endsWith("须最高权限批准")) return "折扣下限须由最高权限批准";
  if (draft.canHandle !== false) return undefined;
  return draft.configGroup === "internal_price_item" ? "内部结算价由对应的域主管公司审批" : cannotHandleHint(draft.projectId);
}

export function SettlementConfigPage({ api, user, setGlobalError, effectivePermissions, reportViewedObjects }: AdminPageProps) {
  // 第十八批 CB 段第 394 条 394-R2（BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」）：最高权限本人提交高价值判定阈值即批准。
  const isMaster = user.id === "usr_master_authority" && user.username === "master-authority";
  const [data, setData] = React.useState<Overview | null>(null);
  // 第 23 条 23-R5：敏感页这一次看到的对象（PGM:687「哪个客人、哪个商户、哪些单据」）。
  React.useEffect(() => reportViewedObjects?.("settlement_config_draft", data?.pendingDrafts ?? []), [data, reportViewedObjects]);
  const [loading, setLoading] = React.useState(true);
  const [error, setError] = React.useState<string | null>(null);
  const [busy, setBusy] = React.useState<string | null>(null);

  const [editing, setEditing] = React.useState<EditKey | null>(null);
  const [form, setForm] = React.useState<Form>(EMPTY_FORM);
  const [formError, setFormError] = React.useState<string>("");
  // 第十八批 DP 段第 512 条 512-R4（2026-12-10 18DP 控制席判定第 1、4 点）：发起处响应带超池明细、生效那一步 409 PASS_POOL_OVERFLOW 时当场给「提交超池审批申请」。
  const [overflow, setOverflow] = React.useState<PoolOverflowTarget | null>(null);
  // R1 修复（意见 4）：申请块提交或撤回后，草案行的超池审批状态随这个序号重读。
  const [poolNonce, setPoolNonce] = React.useState(0);
  // 第十八批 DR 段第 622 条 622-R7、第 1139 条 1139-R4：日期框两头取该配置范围的（项目、商户与各类保存口所用范围一一对应）。
  const scopeDates = useScopeDates(api,
    editing === "combo_discount" || editing === "high_value_threshold" ? null : form.projectId.trim() || null,
    editing === "comprehensive_service_fee" || editing === "commission_rate" || editing === "commission_notice_period" ? form.merchantId.trim() || null : null,
    editing !== null && DATED_KEYS.has(editing));
  // 生效日期范围这份自己不受范围限制，只限不早于今天。
  const dateLimits: ScopeDates = editing === "effective_date_range" ? { min: scopeDates.businessDate } : scopeDates;
  const [projects, setProjects] = React.useState<GovernanceProjectRow[]>([]);

  // 归因主体下拉数据源。该端点要 entity.binding.view（与本页 settlement.config.manage 是两个权限），
  // 缺权限就别请求（403 会污染整页），降级成手填主体 id —— 与改造前行为一致。
  const [entities, setEntities] = React.useState<BusinessEntityRow[]>([]);
  const canEntityView = hasPermissions(effectivePermissions, ["entity.binding.view"]);

  // S2：综合服务费费率按【票种】配置，票种下拉数据源。该端点要 ticket.product.view（与本页 settlement.config.manage
  // 是两个权限），缺权限就别请求（403 会污染整页），降级成手填票种 id —— 同上面主体下拉的处理。
  const [ticketTypes, setTicketTypes] = React.useState<TicketTypeOption[]>([]);
  const canTicketTypeView = hasPermissions(effectivePermissions, ["ticket.product.view"]);

  const reload = React.useCallback(() => {
    setLoading(true);
    setError(null);
    api
      .get<Overview>(`${BASE}/overview`)
      .then((d) => { setData(d); setLoading(false); })
      .catch((e: unknown) => { setError((e as Error)?.message ?? "结算配置总览读取失败"); setLoading(false); });
  }, [api]);

  React.useEffect(() => { reload(); }, [reload]);
  React.useEffect(() => {
    if (!canEntityView) return;
    api.get<BusinessEntityRow[]>("/api/v1/platform/business-entities")
      .then((rows) => setEntities(Array.isArray(rows) ? rows.filter((r) => r.status !== "inactive") : []))
      .catch(() => setEntities([]));  // 主体列表拿不到不阻断配置页，回落手填
  }, [api, canEntityView]);
  React.useEffect(() => {
    if (!canTicketTypeView) return;
    api.get<{ items?: TicketTypeOption[] }>("/api/v1/ticketing/ticket-types?includeArchived=false")
      .then((page) => setTicketTypes(Array.isArray(page?.items) ? page.items : []))
      .catch(() => setTicketTypes([]));  // 票种列表拿不到不阻断配置页，回落手填
  }, [api, canTicketTypeView]);

  function openEdit(key: EditKey) {
    setForm({ ...EMPTY_FORM, discount: discountForm(data?.barDiscountRules ?? [], "") });
    setFormError("");
    setEditing(key);
    if (key === "effective_date_range" || key === "bar_discount_rule") {
      api.get<GovernanceProjectRow[]>("/api/v1/platform/projects")
        .then((rows) => setProjects(Array.isArray(rows) ? rows : [])).catch(() => setProjects([]));  // 拿不到名单就手填编号
    }
  }
  const setField = (k: keyof Form) => (e: React.ChangeEvent<HTMLInputElement | HTMLSelectElement>) =>
    setForm((prev) => ({ ...prev, ...(k === "revenueStream" ? { beneficiaryKind: "entity" } : {}), [k]: e.target.value }));

  // 差人转正/软删失败 → 友好提示（后端 SELF_ACTIVATION_FORBIDDEN 走 detail_code）。
  function friendlyError(e: unknown, fallback: string): string {
    if (e instanceof ApiError && e.detailCode === "SELF_ACTIVATION_FORBIDDEN") {
      return "该草案由你起草，需由另一位拥有结算配置管理权限的同事复核转正/下线（同一人不能自审）。";
    }
    return (e as Error)?.message ?? fallback;
  }

  async function submitEdit() {
    if (!editing) return;
    setFormError("");
    const block = ALL_BLOCKS.find((b) => b.key === editing)!;
    const idempotencyKey = nextKey(editing);
    let body: Record<string, unknown>;
    try {
      body = buildBody(editing, form, idempotencyKey);
    } catch (validationError) {
      setFormError((validationError as Error).message);
      return;
    }
    setBusy(`edit-${editing}`);
    try {
      const saved = await api.post<PoolOverflowSaved | null>(`${BASE}/${block.endpoint}`, body);
      setOverflow(poolOverflowSaved(saved, editing));
      setEditing(null);
      reload();
    } catch (e: unknown) {
      setFormError((e as Error)?.message ?? "保存草案失败");
    } finally {
      setBusy(null);
    }
  }

  async function activate(draft: DraftItem) {
    setBusy(`activate-${draft.id}`);
    setOverflow(null);
    try {
      if (draft.configGroup === "rank_tiers") {
        await api.post(`${BASE}/rank-tiers/activate`, { projectId: projectFromSummary(draft.summary) });
      } else {
        await api.post(`${BASE}/${draft.configGroup}/${draft.id}/activate`);
      }
      reload();
    } catch (e: unknown) {
      setOverflow(POOL_TYPES.has(draft.configGroup) ? poolOverflowOf(e, draft.configGroup, draft.id) : null);
      setGlobalError(friendlyError(e, "草案转正失败"));
    } finally {
      setBusy(null);
    }
  }

  async function archive(draft: DraftItem) {
    const reason = window.prompt("请填写下线原因（软删留痕，原则上需高权限复核）：");
    if (reason == null) return; // 取消
    if (reason.trim() === "") { setGlobalError("下线原因必填。"); return; }
    setBusy(`archive-${draft.id}`);
    setOverflow(null);
    try {
      await api.post(`${BASE}/${draft.configGroup}/${draft.id}/archive`, {
        idempotencyKey: nextKey(`archive-${draft.configGroup}`),
        archiveReason: reason.trim(),
      });
      reload();
    } catch (e: unknown) {
      setOverflow(draft.configGroup === "pass_gift_cost" ? poolOverflowOf(e, "pass_gift_cost_archive", draft.id) : null);
      setGlobalError(friendlyError(e, "草案下线失败"));
    } finally {
      setBusy(null);
    }
  }

  // 第十八批 DS 段第 729 条 729-R1、729-R3（规矩 48；JDS-29 不填理由）：起草人本人或最高权限撤回自己没批的草案，挂着的审批单、超池审批申请一并撤掉。
  async function withdraw(draft: DraftItem) {
    setBusy(`withdraw-${draft.id}`);
    setOverflow(null);
    try {
      await api.post(`${BASE}/${draft.configGroup}/${draft.id}/withdraw`, { idempotencyKey: nextKey(`withdraw-${draft.configGroup}`) });
      reload();
    } catch (e: unknown) {
      setGlobalError(friendlyError(e, "草案撤回失败"));
    } finally {
      setBusy(null);
    }
  }
  const canWithdraw = (draft: DraftItem) => draft.updatedBy === user.id || isMaster;

  const defaults = data?.platformDefaults ?? [];
  const defaultsByKey = new Map(defaults.map((it) => [it.key, it]));
  const drafts = data?.pendingDrafts ?? [];

  const overviewTab = (
    <>
      <h3>当前生效配置（平台默认口径）</h3>
      <div className="admin-table-scroll">
        <table className="admin-table" data-testid="settlement-config-defaults-table">
          <thead><tr><th>分组</th><th>配置项</th><th>当前生效值</th></tr></thead>
          <tbody>
            {defaults.map((it) => (
              <tr key={it.key} data-testid={`settlement-config-default-${it.key}`}>
                <td>{it.group}</td>
                <td>{it.label}</td>
                <td className="admin-num" style={{ textAlign: "right" }}>{it.value}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <p className="admin-muted-action">
        地产费用、分红、内部结算价等各组的可视化维护将随后续批次接入本页。
      </p>
    </>
  );

  // 配置块渲染（通票分账 / 卡座提成 两个栏目共用）。
  const renderBlocks = (blocks: BlockDef[]) => blocks.map((block) => {
    const current = block.defaultKey ? defaultsByKey.get(block.defaultKey) : undefined;
    return (
      <div key={block.key} className="admin-muted-action" data-testid={`settlement-config-block-${block.key}`}
        style={{ borderTop: "1px solid var(--adm-border, #eee)", padding: "10px 0" }}>
        <div style={{ display: "flex", justifyContent: "space-between", alignItems: "center", gap: 12 }}>
          <div>
            <div style={{ fontWeight: 600 }}>{block.title}</div>
            <div data-testid={`settlement-config-current-${block.key}`}>
              当前生效值：{current ? current.value : "按项目/商户维度维护，见下方草案队列与生效口径"}
            </div>
            {block.note ? <div style={{ fontSize: 12 }}>{block.note}</div> : null}
          </div>
          <PermissionButton
            permissionsState={effectivePermissions}
            permissions={MANAGE}
            data-testid={`settlement-config-edit-${block.key}`}
            onClick={() => openEdit(block.key)}
          >改</PermissionButton>
        </div>
      </div>
    );
  });

  // 待复核草案队列（两个栏目共用同一队列，配置组已在行内标明）。
  const draftQueue = (
    <>
      <h3>待复核草案（{data?.pendingDraftCount ?? 0}）</h3>
      {/* 第十八批 DS 段第 729 条（2026-12-15 18DS 控制席判定第 3、4 点）：写明撤回与下线的区别，已批准待生效的另提新版本。 */}
      <p className="admin-muted-action" data-testid="settlement-config-drafts-note">
        撤回：起草人本人或最高权限作废自己没批的草案，挂着的复核单、超池审批申请、首次短期经营激励申请一并撤掉，撤回后可重新提交；下线：由另一位有权限的同事把配置下线，须换人（最高权限除外）。
        已批准待生效的不能撤回，不要的话另提一版新版本，后批准的覆盖先批准的。
      </p>
      {drafts.length === 0 ? (
        <p className="admin-muted-action" data-testid="settlement-config-drafts-empty">
          当前无待复核草案。配置改动会先落草案、在此复核转正后方生效。
        </p>
      ) : (
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="settlement-config-drafts-table">
            <thead><tr><th>配置组</th><th>草案内容</th><th>复核</th></tr></thead>
            <tbody>
              {drafts.map((d) => (
                <tr key={d.id} data-testid={`settlement-config-draft-${d.id}`}>
                  <td>{GROUP_LABELS[d.configGroup] ?? d.configGroup}</td>
                  <td>
                    {d.summary}
                    {/* 第十八批 DR 段第 622 条 622-R5：按后端给的生效时机写明；已过的写明起草人（2026-12-15 18DR 控制席判定第 6 点）。 */}
                    {d.effectiveTiming ? (
                      <div data-testid={`settlement-config-draft-timing-${d.id}`}>
                        {d.configGroup === "commission_rate" && d.effectiveTiming !== "passed"
                          ? "批准后逐店通告，各店通告期满后生效，不早于 " + d.effectiveFrom
                          : effectiveTimingText(d.effectiveTiming, d.effectiveFrom, d.configGroup === "high_value_threshold")}
                        {d.effectiveTiming === "passed" && d.configGroup !== "high_value_threshold" && d.draftedBy
                          ? `（起草人 ${person(d.draftedByName, d.draftedBy)}）` : null}
                      </div>
                    ) : null}
                    {POOL_TYPES.has(d.configGroup) ? <PoolOverflowStatus api={api} changeType={d.configGroup} changeId={d.id} nonce={poolNonce} /> : null}
                    {d.configGroup === "turnover_rent_rule" ? (
                      <div className="admin-muted-action">
                        初始规则按填写日期生效；已有规则变更统一按实际批准次月1日生效（原规则起日更晚、还没起用的，从原规则起日起），批准当月仍按旧规则，手填起日不决定变更生效。
                      </div>
                    ) : null}
                  </td>
                  <td style={{ display: "flex", gap: 8 }}>
                    {/* 第十八批第 24 条：高价值判定阈值只经最高权限审批生效，不在此复核转正。 */}
                    {d.configGroup === "high_value_threshold" ? (
                      <span data-testid={`settlement-config-top-authority-${d.id}`}>最高权限审批中</span>
                    ) : (
                      <PermissionButton
                        permissionsState={effectivePermissions}
                        permissions={MANAGE}
                        data-testid={`settlement-config-activate-${d.id}`}
                        disabled={busy === `activate-${d.id}` || d.effectiveTiming === "passed" || handleHint(d, isMaster) !== undefined}
                        disabledHint={handleHint(d, isMaster) ?? (d.effectiveTiming === "passed" ? PASSED_RESUBMIT : undefined)}
                        onClick={() => void activate(d)}
                      >{busy === `activate-${d.id}` ? "转正中…" : "复核转正"}</PermissionButton>
                    )}
                    {ARCHIVABLE.has(d.configGroup) ? (
                      <PermissionButton
                        permissionsState={effectivePermissions}
                        permissions={MANAGE}
                        data-testid={`settlement-config-archive-${d.id}`}
                        disabled={busy === `archive-${d.id}` || handleHint(d, isMaster) !== undefined}
                        disabledHint={handleHint(d, isMaster)}
                        onClick={() => void archive(d)}
                      >{busy === `archive-${d.id}` ? "下线中…" : "下线"}</PermissionButton>
                    ) : null}
                    {handleHint(d, isMaster) ? <span className="admin-muted-action" data-testid={`settlement-config-handle-hint-${d.id}`}>{handleHint(d, isMaster)}</span> : null}
                    <PermissionButton
                      permissionsState={effectivePermissions}
                      permissions={MANAGE}
                      data-testid={`settlement-config-withdraw-${d.id}`}
                      disabled={busy === `withdraw-${d.id}` || !canWithdraw(d)}
                      disabledHint={canWithdraw(d) ? undefined : WITHDRAW_HINT}
                      onClick={() => void withdraw(d)}
                    >{busy === `withdraw-${d.id}` ? "撤回中…" : "撤回"}</PermissionButton>
                    {canWithdraw(d) ? null
                      : <span className="admin-muted-action" data-testid={`settlement-config-withdraw-hint-${d.id}`}>{WITHDRAW_HINT}</span>}
                  </td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      )}
    </>
  );

  const ticketDistributionTab = (
    <div data-testid="settlement-config-ticket-distribution">
      <p className="admin-muted-action">
        通票分账配置：改动一律先落草案，经另一位有权限的同事「复核转正」后才生效（草案不即时生效）。最高权限本人提交的即转正。
      </p>
      {renderBlocks(BLOCKS)}
      <DistributionSchemePanel api={api} effectivePermissions={effectivePermissions} onChanged={reload} user={user} />
    </div>
  );

  // V340（P0-D）：卡座提成率原写死在代码里，现收进本页；同样走「改→落草案→差人复核转正」（积分累计率第 397 条已撤下）。
  const commissionPointsTab = (
    <div data-testid="settlement-config-commission-points">
      <p className="admin-muted-action">
        先为受影响酒吧设置通告期，再提交费率草案。批准时通知主理人和相关员工，各店在通告期满且到达指定生效日后执行新费率。
        店级特例下线恢复默认费率也须提前通告，已下单的提成仍按原费率计算。
      </p>
      {renderBlocks(COMMISSION_POINTS_BLOCKS)}
      {(data?.commissionNoticePeriods ?? []).map((period) => (
        <div key={period.merchantId}>
          {period.merchantName}（{period.merchantId}）
          {period.noticeDays == null ? " 尚未设置通告期，暂不能变更费率" :
            " 提前 " + period.noticeDays + " 天通告（下限 " + period.minDays + " 天，上限 " + period.maxDays + " 天）"}
        </div>
      ))}
    </div>
  );

  // 第十八批第 24 条：高价值判定阈值全平台一个值，调整进最高权限审批（「审批链与节点裁决」页办理），批准后才生效。
  const highValueTab = (
    <div data-testid="settlement-config-high-value">
      <p className="admin-muted-action">
        高价值判定阈值全平台统一，调整须经最高权限审批并留痕：提交后在「审批链与节点裁决」页由最高权限人员审批，批准后按生效起始日期生效，驳回则维持原值。
      </p>
      {renderBlocks(HIGH_VALUE_BLOCKS)}
    </div>
  );

  const dateRangeTab = (
    <div data-testid="settlement-config-date-range">
      {renderBlocks(DATE_RANGE_BLOCKS)}
      {(data?.effectiveDateRanges ?? []).map((range) => (
        <div key={range.projectId} data-testid={`settlement-config-effective-date-range-${range.projectId}`}>
          {range.projectName}：最早距今 {range.earliestDays} 天，最晚距今 {range.latestDays} 天
        </div>
      ))}
    </div>
  );

  const discountTab = (
    <div data-testid="settlement-config-bar-discount">
      {renderBlocks(DISCOUNT_BLOCKS)}
      <BarDiscountRuleList rules={data?.barDiscountRules ?? []} />
    </div>
  );

  return (
    <section data-testid="settlement-config-page">
      <AdminPageHeader
        title="结算配置中心"
        description="统一查看结算相关配置的当前生效口径，并复核转正配置草案。配置改动一律先落草案、经复核转正后才生效（草案不即时生效）。最高权限本人提交的即转正。"
      />
      <AdminDataState loading={loading} error={error} empty={false} onRetry={reload}>
        <Tabs
          type="card"
          data-testid="settlement-config-tabs"
          // 第十八批 DH 段第 395 条 E1-R17：日结页、审阅页带 retro_application_id 点过来的直接落在追溯适用申请页签。
          defaultActiveKey={typeof window !== "undefined" && new URLSearchParams(window.location.search).has("retro_application_id") ? "retro-applications" : "overview"}
          items={[
            { key: "overview", label: "概览", children: overviewTab },
            { key: "ticket-distribution", label: "通票分账", forceRender: true, children: ticketDistributionTab },
            { key: "commission-points", label: "卡座提成", forceRender: true, children: commissionPointsTab },
            // FS-021-R3：三个付账日、钱路指派规则与非积分商户账单异议期。
            { key: "internal-pay-days", label: "付账日与钱路指派", forceRender: true,
              children: <InternalPayDaysPanel api={api} effectivePermissions={effectivePermissions} onChanged={reload} /> },
            { key: "high-value", label: "高价值判定", forceRender: true, children: highValueTab },
            { key: "date-range", label: "生效日期范围", forceRender: true, children: dateRangeTab },
            { key: "bar-discount", label: "现场打折", forceRender: true, children: discountTab },
            // 第十八批 CR 段第 395 条 395-R1（BSM:521「确需追溯适用到生效日之前的，属于例外，必须单独申请……经最高权限审批后才可执行」）。
            { key: "retro-applications", label: "追溯适用申请", forceRender: true,
              children: <RetroApplicationsPanel api={api} effectivePermissions={effectivePermissions} isMaster={isMaster} userId={user.id} /> },
          ]}
        />
        {/* 待复核草案队列各栏目共用一份（testid 唯一），放在页签下方常驻，任一栏目改动落草案后都在此复核转正。 */}
        {overflow ? <PoolOverflowApply api={api} effectivePermissions={effectivePermissions} user={user} target={overflow} permissions={MANAGE}
          onChanged={() => setPoolNonce((n) => n + 1)} /> : null}
        {draftQueue}
      </AdminDataState>

      {editing ? (
        <GuidedFlowModal
          open
          title={`修改配置 · ${ALL_BLOCKS.find((b) => b.key === editing)!.title}`}
          testId="settlement-config-guided"
          submitTestId="settlement-config-submit"
          submitLabel={editing === "high_value_threshold" ? (isMaster ? "提交（最高权限本人提交即批准）" : "提交最高权限审批") : "保存草案"}
          submitting={busy === `edit-${editing}`}
          error={formError || undefined}
          onClose={() => setEditing(null)}
          onSubmit={() => void submitEdit()}
          steps={editSteps(editing, form, setField, entities, canEntityView, ticketTypes, canTicketTypeView, dateLimits, data?.commissionNoticePeriods ?? [], projects,
            <BarDiscountRuleFields rules={data?.barDiscountRules ?? []} projects={projects} projectId={form.projectId} form={form.discount}
              onChange={(projectId, discount) => setForm((prev) => ({ ...prev, projectId, discount }))} />)}
          summary={editSummary(editing, form, ticketTypes, isMaster, projects)}
        />
      ) : null}
    </section>
  );
}

// ── 每类配置的编辑字段（GuidedFlowModal 单屏 content） ─────────────────────
function editSteps(
  key: EditKey,
  form: Form,
  setField: (k: keyof Form) => (e: React.ChangeEvent<HTMLInputElement | HTMLSelectElement>) => void,
  entities: BusinessEntityRow[],
  canEntityView: boolean,
  ticketTypes: TicketTypeOption[],
  canTicketTypeView: boolean,
  dateLimits: ScopeDates,
  periods: CommissionNoticePeriod[],
  projects: GovernanceProjectRow[],
  discountFields: React.ReactNode,
): GuidedStep[] {
  const projectField = (
    <label>项目（留空 = 全平台默认）
      <input data-testid="settlement-config-field-projectId" value={form.projectId} onChange={setField("projectId")} placeholder="项目公司编号，空=默认" />
    </label>
  );
  const feeBoundsFields = (<>
    <label>费用下限（{feeUnit(key, form)}）<input data-testid="settlement-config-field-minFeeValue" type="number" min={0} value={form.minFeeValue} onChange={setField("minFeeValue")} /></label>
    <label>费用上限（{feeUnit(key, form)}）<input data-testid="settlement-config-field-maxFeeValue" type="number" min={0} value={form.maxFeeValue} onChange={setField("maxFeeValue")} /></label></>);
  let content: React.ReactNode;
  switch (key) {
    case "distribution_method":
      content = (<>{projectField}
        <label>分配方式
          <select data-testid="settlement-config-field-methodType" value={form.methodType} onChange={setField("methodType")}>
            {METHOD_OPTIONS.map(([v, l]) => <option key={v} value={v}>{l}</option>)}
          </select>
        </label>
        <label>短期经营激励单次有效期上限（出厂 3 个月；可配到天，如 3 天）
          <input data-testid="settlement-config-field-specialApprovalTermValue" type="number" min={1}
                 value={form.specialApprovalTermValue} onChange={setField("specialApprovalTermValue")} />
        </label>
        <label>上限参数的下限
          <input data-testid="settlement-config-field-specialApprovalTermMinValue" type="number" min={1}
                 value={form.specialApprovalTermMinValue} onChange={setField("specialApprovalTermMinValue")} />
        </label>
        <label>上限参数的上限
          <input data-testid="settlement-config-field-specialApprovalTermMaxValue" type="number" min={1}
                 value={form.specialApprovalTermMaxValue} onChange={setField("specialApprovalTermMaxValue")} />
        </label>
        <label>有效期单位
          <select data-testid="settlement-config-field-specialApprovalTermUnit"
                  value={form.specialApprovalTermUnit} onChange={setField("specialApprovalTermUnit")}>
            {TERM_UNIT_OPTIONS.map(([v, l]) => <option key={v} value={v}>{l}</option>)}
          </select>
        </label></>);
      break;
    case "comprehensive_service_fee":
      content = (<>{projectField}
        <label>商户编号（留空 = 通用）<input data-testid="settlement-config-field-merchantId" value={form.merchantId} onChange={setField("merchantId")} /></label>
        {canTicketTypeView ? (
          <label>票种（留空 = 该范围内所有票种通用）
            <select data-testid="settlement-config-field-ticketTypeId" value={form.ticketTypeId} onChange={setField("ticketTypeId")}>
              <option value="">全部票种通用</option>
              {ticketTypes.map((t) => (
                <option key={t.id} value={t.id}>{t.ticketName ?? t.id}</option>
              ))}
            </select>
          </label>
        ) : (
          <label>票种编号（无票种查看权限，暂按编号手填；留空 = 全部票种通用）
            <input data-testid="settlement-config-field-ticketTypeId" value={form.ticketTypeId} onChange={setField("ticketTypeId")} />
          </label>
        )}
        <label>费率万分比（0~10000，配固定额时须 0）<input data-testid="settlement-config-field-feeBps" type="number" min={0} max={10000} value={form.feeBps} onChange={setField("feeBps")} /></label>
        <label>固定额（分，可留空；与费率二选一）<input data-testid="settlement-config-field-fixedAmountCent" type="number" min={0} value={form.fixedAmountCent} onChange={setField("fixedAmountCent")} /></label>
        {feeBoundsFields}
        <label>月度封顶（分，可留空 = 不封顶；比例/固定额都受此上限）<input data-testid="settlement-config-field-monthlyCapAmountCent" type="number" min={0} value={form.monthlyCapAmountCent} onChange={setField("monthlyCapAmountCent")} /></label></>);
      break;
    case "pass_gift_cost":
      content = (<>{projectField}
        {canTicketTypeView ? (
          <label>票种（留空 = 该范围内所有票种通用）
            <select data-testid="settlement-config-field-ticketTypeId" value={form.ticketTypeId} onChange={setField("ticketTypeId")}>
              <option value="">全部票种通用</option>
              {ticketTypes.map((t) => (
                <option key={t.id} value={t.id}>{t.ticketName ?? t.id}</option>
              ))}
            </select>
          </label>
        ) : (
          <label>票种编号（无票种查看权限，暂按编号手填；留空 = 全部票种通用）
            <input data-testid="settlement-config-field-ticketTypeId" value={form.ticketTypeId} onChange={setField("ticketTypeId")} />
          </label>
        )}
        <label>预扣模式
          <select data-testid="settlement-config-field-predeductMode" value={form.predeductMode} onChange={setField("predeductMode")}>
            {PREDEDUCT_MODE_OPTIONS.map(([v, l]) => <option key={v} value={v}>{l}</option>)}
          </select>
        </label>
        {form.predeductMode === "by_ticket_amount" ? (
          <label>该票种赠送部分的售价整额（元；0 = 预扣关闭）
            <input data-testid="settlement-config-field-ticketGiftAmountYuan" type="number" min={0} step="0.01" value={form.ticketGiftAmountYuan} onChange={setField("ticketGiftAmountYuan")} />
          </label>
        ) : null}
        {form.predeductMode === "by_ticket_amount" ? (
          <>
            <label>整额下限（元）<input data-testid="settlement-config-field-ticketGiftAmountMinYuan" type="number" min={0} step="0.01" value={form.ticketGiftAmountMinYuan} onChange={setField("ticketGiftAmountMinYuan")} /></label>
            <label>整额上限（元）<input data-testid="settlement-config-field-ticketGiftAmountMaxYuan" type="number" min={0} step="0.01" value={form.ticketGiftAmountMaxYuan} onChange={setField("ticketGiftAmountMaxYuan")} /></label>
          </>
        ) : (
          <div style={{ fontSize: 12 }} data-testid="settlement-config-by-item-hint">
            按件计的预扣金额由票面推导（各赠送权益数量 × 可用次数 × 提供方内部结算价之和），无需手填；商户让利型权益不进预扣。
          </div>
        )}
        <div style={{ fontSize: 12 }} data-testid="settlement-config-variance-fixed">预扣与实付差额：{VARIANCE_FIXED_LABEL}</div></>);
      break;
    case "combo_discount":
      content = (<>
        <label>通票凑整允许误差（元）<input data-testid="settlement-config-field-roundingToleranceYuan" type="number" min={0} step="0.01" value={form.roundingToleranceYuan} onChange={setField("roundingToleranceYuan")} /></label>
        <label>下限（元）<input data-testid="settlement-config-field-roundingToleranceMinYuan" type="number" min={0} step="0.01" value={form.roundingToleranceMinYuan} onChange={setField("roundingToleranceMinYuan")} /></label>
        <label>上限（元）<input data-testid="settlement-config-field-roundingToleranceMaxYuan" type="number" min={0} step="0.01" value={form.roundingToleranceMaxYuan} onChange={setField("roundingToleranceMaxYuan")} /></label>
        <div style={{ fontSize: 12 }} data-testid="settlement-config-rounding-tolerance-hint">
          运营为了好卖会把系统算出的 197.50 填成 199（上调下调都行），这属于凑整；填成 179 就是填错了。
          这个数就是「差多少还算凑整」的界线，超出的票直接拒绝发布。填 5 元够凑到最近的允许尾数，又拦得住一次真正的填错。
        </div>
        {/* 第十八批 AT 段 292-R2（BSM:754「尾数落在后台配置的允许尾数集合内——业务参数，全平台统一可配，出厂默认 8、9、0」）：
            勾选框的 value 放切换后的尾数串，沿用 setField 取 e.target.value。 */}
        <fieldset data-testid="settlement-config-field-roundingAllowedEndings">
            <legend>通票凑整允许尾数（全平台统一）</legend>
            {"0123456789".split("").map((d) => (
              <label key={d} style={{ marginRight: 8 }}>
                <input type="checkbox" aria-label={`尾数 ${d}`} checked={form.roundingAllowedEndings.includes(d)}
                  value={form.roundingAllowedEndings.includes(d) ? form.roundingAllowedEndings.replace(d, "") : [...form.roundingAllowedEndings, d].sort().join("")}
                  onChange={setField("roundingAllowedEndings")} />{d}
              </label>
            ))}
        </fieldset></>);
      break;
    case "channel_fee":
      content = (<>{projectField}
        <label>费用层
          <select data-testid="settlement-config-field-feeLayer" value={form.feeLayer} onChange={setField("feeLayer")}>
            {FEE_LAYER_OPTIONS.map(([v, l]) => <option key={v} value={v}>{l}</option>)}
          </select>
        </label>
        <label>{form.feeLayer === "route"
          ? "支付通路码（必填，如 wechat、alipay、aggregate_pay、unionpay、pos（刷卡）；第三方回款通路填其渠道码）"
          : "第三方销售渠道码（如 meituan、douyin；留空 = 第三方通用）"}
          <input data-testid="settlement-config-field-channel" value={form.channel} onChange={setField("channel")} />
        </label>
        <label>{form.feeLayer === "route" ? "通路费率万分比（1~10000）" : "销售渠道费率万分比（0~10000，配固定金额时须 0）"}<input data-testid="settlement-config-field-feeBps" type="number" min={form.feeLayer === "route" ? 1 : 0} max={10000} value={form.feeBps} onChange={setField("feeBps")} /></label>
        {form.feeLayer === "sales" ? (
          <label>每张票固定金额（分，可留空；与比例二选一）<input data-testid="settlement-config-field-fixedAmountCent" type="number" min={0} value={form.fixedAmountCent} onChange={setField("fixedAmountCent")} /></label>
        ) : null}
        {feeBoundsFields}</>);
      break;
    case "revenue_stream_attribution":
      content = (<>{projectField}
        <label>收入流业态
          <select data-testid="settlement-config-field-revenueStream" value={form.revenueStream} onChange={setField("revenueStream")}>
            {REVENUE_STREAM_OPTIONS.map(([v, l]) => <option key={v} value={v}>{l}</option>)}
          </select>
        </label>
        <div style={{ fontSize: 12 }} data-testid="settlement-config-revenue-stream-hint">{REVENUE_STREAM_HINT[form.revenueStream] ?? ""}</div>
        <label>收款方类型
          <select data-testid="settlement-config-field-beneficiaryKind" value={form.beneficiaryKind} onChange={setField("beneficiaryKind")}>
            {BENEFICIARY_KIND_OPTIONS.filter(([v]) => v === "entity" || PER_MERCHANT_STREAMS.includes(form.revenueStream))
              .map(([v, l]) => <option key={v} value={v}>{l}</option>)}
          </select>
        </label>
        {form.beneficiaryKind === "per_merchant" ? (
          <div style={{ fontSize: 12 }} data-testid="settlement-config-per-merchant-hint">
            这笔收入归产生它的各商户自己，没有单一收款主体，无需选主体。
          </div>
        ) : canEntityView ? (
          <label>收款主体
            <select data-testid="settlement-config-field-managementEntityId" value={form.managementEntityId} onChange={setField("managementEntityId")}>
              <option value="">请选择收款主体</option>
              {entities.map((e) => (
                <option key={e.id} value={e.id}>
                  {(e.entityName ?? e.id) + (e.entityRole ? `（${formatBusinessStatus(e.entityRole)}）` : "")}
                </option>
              ))}
            </select>
          </label>
        ) : (
          <label>收款主体编号（无经营主体查看权限，暂按编号手填）
            <input data-testid="settlement-config-field-managementEntityId" value={form.managementEntityId} onChange={setField("managementEntityId")} />
          </label>
        )}</>);
      break;
    case "commission_notice_period":
      content = (<>
        <label>酒吧<select data-testid="settlement-config-field-merchantId" value={form.merchantId} onChange={setField("merchantId")}>
          <option value="">请选择酒吧</option>
          {periods.map((p) => <option key={p.merchantId} value={p.merchantId}>{p.merchantName}（{p.merchantId}）</option>)}
        </select></label>
        <label>提前通告天数<input data-testid="settlement-config-field-noticeDays" type="number" min={1} value={form.noticeDays} onChange={setField("noticeDays")} /></label>
        <label>天数下限<input data-testid="settlement-config-field-minDays" type="number" min={1} value={form.minDays} onChange={setField("minDays")} /></label>
        <label>天数上限<input data-testid="settlement-config-field-maxDays" type="number" min={1} value={form.maxDays} onChange={setField("maxDays")} /></label>
      </>);
      break;
    case "commission_rate":
      content = (<>{projectField}
        <label>商户编号（留空 = 该项目通用）<input data-testid="settlement-config-field-merchantId" value={form.merchantId} onChange={setField("merchantId")} /></label>
        <label>提成角色档
          <select data-testid="settlement-config-field-roleType" value={form.roleType} onChange={setField("roleType")}>
            {ROLE_TYPE_OPTIONS.map(([v, l]) => <option key={v} value={v}>{l}</option>)}
          </select>
        </label>
        <label>提成率万分比（0~10000；1500 = 15%）<input data-testid="settlement-config-field-rateBp" type="number" min={0} max={10000} value={form.rateBp} onChange={setField("rateBp")} /></label>
        <label>提成率下限（万分比）<input data-testid="settlement-config-field-minRateBp" type="number" min={0} max={10000} value={form.minRateBp} onChange={setField("minRateBp")} /></label>
        <label>提成率上限（万分比）<input data-testid="settlement-config-field-maxRateBp" type="number" min={0} max={10000} value={form.maxRateBp} onChange={setField("maxRateBp")} /></label></>);
      break;
    case "high_value_threshold":
      content = (<>
        <label>高价值判定阈值（元；最近一次实际到货价大于或等于此值即高价值）<input data-testid="settlement-config-field-highValueThresholdYuan" type="number" min={0} value={form.highValueThresholdYuan} onChange={setField("highValueThresholdYuan")} /></label>
        <label>阈值下限（元）<input data-testid="settlement-config-field-highValueThresholdMinYuan" type="number" min={0} value={form.highValueThresholdMinYuan} onChange={setField("highValueThresholdMinYuan")} /></label>
        <label>阈值上限（元）<input data-testid="settlement-config-field-highValueThresholdMaxYuan" type="number" min={0} value={form.highValueThresholdMaxYuan} onChange={setField("highValueThresholdMaxYuan")} /></label>
        <label>调整理由<input data-testid="settlement-config-field-reason" value={form.reason} onChange={setField("reason")} /></label></>);
      break;
    case "effective_date_range":
      content = (<>
        <label>综合体{projects.length ? (
          <select data-testid="settlement-config-field-projectId" value={form.projectId} onChange={setField("projectId")}>
            <option value="">请选择综合体</option>
            {projects.map((p) => <option key={p.id} value={p.id}>{p.name ?? p.id}</option>)}
          </select>
        ) : <input data-testid="settlement-config-field-projectId" value={form.projectId} onChange={setField("projectId")} placeholder="综合体编号" />}</label>
        <label>最早距今几天（0＝当天可以起用）<input data-testid="settlement-config-field-earliestDays" type="number" min={0} value={form.earliestDays} onChange={setField("earliestDays")} /></label>
        <label>最晚距今几天<input data-testid="settlement-config-field-latestDays" type="number" min={0} value={form.latestDays} onChange={setField("latestDays")} /></label></>);
      break;
    case "bar_discount_rule":
      content = discountFields;
      break;
  }
  if (DATED_KEYS.has(key)) {
    content = (<>{content}
      <label>{key === "commission_rate"
        ? "生效起始日期（按营业日，可填今天，批准后还须等各店通告期满）"
        : "生效起始日期（按营业日，可填今天；填今天的批准后立即生效，填以后日期的到该日起生效）"}
        <input data-testid="settlement-config-field-effectiveFrom" type="date" min={dateLimits.min} max={dateLimits.max} value={form.effectiveFrom} onChange={setField("effectiveFrom")} />
      </label></>);
  }
  return [{ title: "配置内容", validate: () => validate(key, form), content }];
}

function editSummary(key: EditKey, form: Form, ticketTypes: TicketTypeOption[], isMaster: boolean, projects: GovernanceProjectRow[]): GuidedSummaryItem[] {
  const items = summaryFields(key, form, ticketTypes, isMaster, projects);
  return DATED_KEYS.has(key) ? [...items, { label: "生效起始日期", value: form.effectiveFrom }] : items;
}

function summaryFields(key: EditKey, form: Form, ticketTypes: TicketTypeOption[], isMaster: boolean, projects: GovernanceProjectRow[]): GuidedSummaryItem[] {
  const scope: GuidedSummaryItem = { label: "项目", value: form.projectId.trim() || "全平台默认" };
  // 确认页给票名而不是 id —— 复核的人要看得出这条费率影响的是哪个票。
  const ticketTypeLabel = (id: string) => {
    const t = id.trim();
    if (t === "") return "全部票种通用";
    return ticketTypes.find((x) => x.id === t)?.ticketName ?? t;
  };
  const feeBounds: GuidedSummaryItem = { label: `费用上下限（${feeUnit(key, form)}）`, value: `下限 ${form.minFeeValue}，上限 ${form.maxFeeValue}` };
  switch (key) {
    case "distribution_method": return [scope, { label: "分配方式", value: METHOD_OPTIONS.find(([v]) => v === form.methodType)?.[1] ?? form.methodType }, { label: "短期经营激励单次有效期上限", value: `${form.specialApprovalTermValue} ${form.specialApprovalTermUnit === "day" ? "天" : "个月"}（下限 ${form.specialApprovalTermMinValue}，上限 ${form.specialApprovalTermMaxValue}）` }];
    case "comprehensive_service_fee": return [scope, { label: "商户", value: form.merchantId.trim() || "通用" }, { label: "票种", value: ticketTypeLabel(form.ticketTypeId) }, { label: "费率万分比", value: form.feeBps || "0" }, { label: "固定额（分）", value: form.fixedAmountCent.trim() || "—" }, feeBounds, { label: "月度封顶（分）", value: form.monthlyCapAmountCent.trim() || "不封顶" }];
    case "pass_gift_cost": return [scope, { label: "票种", value: ticketTypeLabel(form.ticketTypeId) },
      { label: "预扣模式", value: PREDEDUCT_MODE_OPTIONS.find(([v]) => v === form.predeductMode)?.[1] ?? form.predeductMode },
      { label: "按票计整额", value: form.predeductMode === "by_ticket_amount" ? `${form.ticketGiftAmountYuan || "0"} 元` : "由票面推导" },
      ...(form.predeductMode === "by_ticket_amount"
        ? [{ label: "整额上下限", value: `下限 ${form.ticketGiftAmountMinYuan} 元，上限 ${form.ticketGiftAmountMaxYuan} 元` }] : []),
      { label: "差额处理", value: VARIANCE_FIXED_LABEL }];
    case "combo_discount": return [{ label: "作用范围", value: "全平台统一" },
      { label: "通票凑整允许误差", value: `${form.roundingToleranceYuan} 元（下限 ${form.roundingToleranceMinYuan} 元，上限 ${form.roundingToleranceMaxYuan} 元）` },
      { label: "通票凑整允许尾数", value: form.roundingAllowedEndings.split("").join("、") }];
    case "channel_fee": return [scope, { label: "费用层", value: FEE_LAYER_OPTIONS.find(([v]) => v === form.feeLayer)?.[1] ?? form.feeLayer },
      { label: form.feeLayer === "route" ? "支付通路" : "销售渠道", value: form.channel.trim() || (form.feeLayer === "route" ? "—" : "第三方通用") },
      { label: "费率万分比", value: form.feeBps || "—" },
      ...(form.feeLayer === "sales" ? [{ label: "每张票固定金额（分）", value: form.fixedAmountCent.trim() || "—" }] : []), feeBounds];
    case "revenue_stream_attribution": return [scope, { label: "收入流业态", value: REVENUE_STREAM_OPTIONS.find(([v]) => v === form.revenueStream)?.[1] ?? form.revenueStream }, { label: "收款方类型", value: BENEFICIARY_KIND_OPTIONS.find(([v]) => v === form.beneficiaryKind)?.[1] ?? form.beneficiaryKind }, { label: "收款主体", value: form.beneficiaryKind === "per_merchant" ? "各商户自己" : (form.managementEntityId || "—") }];
    case "commission_notice_period": return [{ label: "酒吧", value: form.merchantId },
      { label: "提前通告天数", value: form.noticeDays + " 天（下限 " + form.minDays + "，上限 " + form.maxDays + "）" }];
    case "commission_rate": return [scope, { label: "商户", value: form.merchantId.trim() || "该项目通用" }, { label: "角色档", value: ROLE_TYPE_OPTIONS.find(([v]) => v === form.roleType)?.[1] ?? form.roleType }, { label: "提成率万分比", value: `${form.rateBp}（下限 ${form.minRateBp}，上限 ${form.maxRateBp}）` }];
    case "high_value_threshold": return [{ label: "作用范围", value: "全平台统一" },
      { label: "高价值判定阈值", value: `${form.highValueThresholdYuan} 元（下限 ${form.highValueThresholdMinYuan} 元，上限 ${form.highValueThresholdMaxYuan} 元）` },
      { label: "调整理由", value: form.reason.trim() },
      { label: "生效方式", value: isMaster ? "最高权限本人提交即批准，按生效起始日期生效" : "最高权限审批批准后按生效起始日期生效" }];
    case "effective_date_range": return [{ label: "综合体", value: projects.find((p) => p.id === form.projectId)?.name ?? form.projectId },
      { label: "生效起始日期可选范围", value: `最早距今 ${form.earliestDays} 天，最晚距今 ${form.latestDays} 天` }];
    case "bar_discount_rule": return [{ label: "综合体", value: projects.find((p) => p.id === form.projectId)?.name ?? form.projectId }, ...discountSummary(form.discount)];
  }
}

// 单屏校验（返回中文错误则阻止提交，null 放行）。
function validate(key: EditKey, form: Form): string | null {
  const invalid = validateFields(key, form);
  if (invalid) return invalid;
  return DATED_KEYS.has(key) && form.effectiveFrom.trim() === "" ? "生效起始日期必填。" : null;
}

function validateFields(key: EditKey, form: Form): string | null {
  switch (key) {
    case "distribution_method":
      // 第 75 条（ENUM 第 52 行「初始有效期不超过后台配置的上限（业务参数，按项目可配，出厂默认三个月，须同时配置上下限）」）：
      //   数值、单位、下限、上限四项同时必填，1 ≤ 下限 ≤ 数值 ≤ 上限（按所选单位计，天或月）。
      return isIntInRange(form.specialApprovalTermMinValue, 1, Number.MAX_SAFE_INTEGER)
        && isIntInRange(form.specialApprovalTermMaxValue, 1, Number.MAX_SAFE_INTEGER)
        && isIntInRange(form.specialApprovalTermValue, Number(form.specialApprovalTermMinValue), Number(form.specialApprovalTermMaxValue))
        ? null : "短期经营激励单次有效期上限须同时填写数值、下限与上限（不小于 1 的整数），且下限 ≤ 数值 ≤ 上限。";
    case "comprehensive_service_fee": {
      const feeStr = form.feeBps.trim() === "" ? "0" : form.feeBps;
      if (!isIntInRange(feeStr, 0, 10000)) return "费率万分比需为 0~10000 的整数。";
      const hasFixed = orUndef(form.fixedAmountCent) !== undefined;
      if (hasFixed && !isIntInRange(form.fixedAmountCent, 0, Number.MAX_SAFE_INTEGER)) return "固定额需为不小于 0 的整数（分）。";
      if (hasFixed && Number(feeStr) !== 0) return "配固定额时费率万分比须为 0（两者二选一）。";
      if (orUndef(form.monthlyCapAmountCent) !== undefined && !isIntInRange(form.monthlyCapAmountCent, 0, Number.MAX_SAFE_INTEGER)) return "月度封顶需为不小于 0 的整数（分），留空 = 不封顶。";
      return feeBoundsError(key, form, 0);
    }
    case "pass_gift_cost": {
      if (form.predeductMode === "by_ticket_amount") {
        const yuan = Number(form.ticketGiftAmountYuan);
        if (form.ticketGiftAmountYuan.trim() === "" || !Number.isFinite(yuan) || yuan < 0) {
          return "按票计模式必须填该票种赠送部分的售价整额（元，可为 0 = 预扣关闭）。";
        }
        // E1-GC-R5、E1-GC-R6：三项同填、0 ≤ 下限 ≤ 整额 ≤ 上限（后端与库里 CHECK 同锁）。
        const min = form.ticketGiftAmountMinYuan.trim() === "" ? NaN : Number(form.ticketGiftAmountMinYuan);
        const max = form.ticketGiftAmountMaxYuan.trim() === "" ? NaN : Number(form.ticketGiftAmountMaxYuan);
        if (!Number.isFinite(min) || !Number.isFinite(max)) return "按票计须填整额下限与上限（元）。";
        if (!(min >= 0 && min <= yuan && yuan <= max)) return "整额须满足 0 ≤ 下限 ≤ 整额 ≤ 上限。";
      }
      return null;
    }
    case "combo_discount": {
      if (form.roundingAllowedEndings === "") return "至少选一个允许尾数。";
      const yuan = (v: string) => (v.trim() === "" ? NaN : Number(v));
      const tol = yuan(form.roundingToleranceYuan);
      const min = yuan(form.roundingToleranceMinYuan);
      const max = yuan(form.roundingToleranceMaxYuan);
      return [tol, min, max].every(Number.isFinite) && min >= 0 && min <= tol && tol <= max
        ? null : "误差须同时填写上下限，且在上下限之间。";
    }
    case "channel_fee": {
      if (form.feeLayer === "route") {
        if (orUndef(form.channel) === undefined) return "通路费须填写支付通路码。";
        return isIntInRange(form.feeBps, 1, 10000) ? feeBoundsError(key, form, 1) : "通路费率万分比需为 1~10000 的整数。";
      }
      const chFixed = orUndef(form.fixedAmountCent) !== undefined;
      if (chFixed && !isIntInRange(form.fixedAmountCent, 0, Number.MAX_SAFE_INTEGER)) return "每张票固定金额需为不小于 0 的整数（分）。";
      const chFee = chFixed && form.feeBps.trim() === "" ? "0" : form.feeBps;
      if (!isIntInRange(chFee, 0, 10000)) return "销售渠道费率万分比需为 0~10000 的整数。";
      if (chFixed && Number(chFee) !== 0) return "比例与每张票固定金额二选一：配了固定金额，费率万分比须为 0。";
      // 511-R8（BSM:749「不得减免」）：指明渠道的填 0 等于免收；不写渠道的通用行照旧可为 0。
      if (orUndef(form.channel) !== undefined && Number(chFee) === 0 && Number(form.fixedAmountCent) === 0) return "指明渠道的销售渠道费，比例与每张票固定金额至少一个大于 0。";
      return feeBoundsError(key, form, orUndef(form.channel) === undefined ? 0 : 1);
    }
    case "revenue_stream_attribution":
      if (form.beneficiaryKind === "per_merchant") return null;  // 归各商户自己，无单一主体
      return orUndef(form.managementEntityId) === undefined ? "收款主体必选。" : null;
    case "commission_notice_period": {
      if (!form.merchantId.trim()) return "请选择酒吧。";
      const min = Number(form.minDays), days = Number(form.noticeDays), max = Number(form.maxDays);
      if ([min, days, max].some(n => !Number.isSafeInteger(n) || n < 1)) return "提前通告天数及上下限都须填写正整数。";
      return min <= days && days <= max ? null : "提前通告天数须在上下限之间。";
    }
    case "commission_rate":
      return isIntInRange(form.minRateBp, 0, 10000) && isIntInRange(form.maxRateBp, 0, 10000)
        && isIntInRange(form.rateBp, Number(form.minRateBp), Number(form.maxRateBp))
        ? null : "提成率、下限、上限须同时填写 0~10000 的整数（1500 = 15%），且下限 ≤ 提成率 ≤ 上限。";
    case "high_value_threshold": {
      const yuan = (s: string) => (s.trim() === "" ? Number.NaN : Number(s));
      const value = yuan(form.highValueThresholdYuan);
      const min = yuan(form.highValueThresholdMinYuan);
      const max = yuan(form.highValueThresholdMaxYuan);
      if (![value, min, max].every((n) => Number.isFinite(n) && n >= 0)) return "阈值、下限、上限须同时填写不小于 0 的金额（元）。";
      if (!(min <= value && value <= max)) return "须满足 下限 ≤ 阈值 ≤ 上限。";
      return form.reason.trim() === "" ? "调整理由必填。" : null;
    }
    case "effective_date_range":
      if (!form.projectId.trim()) return "综合体必填。";
      return isIntInRange(form.earliestDays, 0, Number.MAX_SAFE_INTEGER) && isIntInRange(form.latestDays, Number(form.earliestDays), Number.MAX_SAFE_INTEGER)
        ? null : "最早、最晚天数须填不小于 0 的整数，且最早不大于最晚。";
    case "bar_discount_rule":
      return form.projectId.trim() ? discountError(form.discount) : "综合体必填。";
  }
}

// 构造落草案请求体（camelCase；adminClient 会归一为 snake_case 并注入 idempotency_key，此处仍显式带上）。
// 抛错=校验未过（提交前 GuidedFlowModal 已跑 validate，这里是二次防线）。
function buildBody(key: EditKey, form: Form, idempotencyKey: string): Record<string, unknown> {
  const body = buildFields(key, form, idempotencyKey);
  return DATED_KEYS.has(key) ? { ...body, effectiveFrom: form.effectiveFrom.trim() } : body;
}

function buildFields(key: EditKey, form: Form, idempotencyKey: string): Record<string, unknown> {
  const invalid = validate(key, form);
  if (invalid) throw new Error(invalid);
  const project = orUndef(form.projectId);
  switch (key) {
    case "distribution_method":
      return {
        idempotencyKey, projectId: project, methodType: form.methodType,
        specialApprovalTermValue: Number(form.specialApprovalTermValue),
        specialApprovalTermUnit: form.specialApprovalTermUnit || "month",
        specialApprovalTermMinValue: Number(form.specialApprovalTermMinValue),
        specialApprovalTermMaxValue: Number(form.specialApprovalTermMaxValue),
      };
    case "comprehensive_service_fee":
      return {
        idempotencyKey, projectId: project, merchantId: orUndef(form.merchantId), ticketTypeId: orUndef(form.ticketTypeId),
        feeBps: form.feeBps.trim() === "" ? 0 : Number(form.feeBps),
        fixedAmountCent: orUndef(form.fixedAmountCent) === undefined ? null : Number(form.fixedAmountCent),
        monthlyCapAmountCent: orUndef(form.monthlyCapAmountCent) === undefined ? null : Number(form.monthlyCapAmountCent),
        minFeeValue: Number(form.minFeeValue), maxFeeValue: Number(form.maxFeeValue),
      };
    case "pass_gift_cost":
      return {
        idempotencyKey, projectId: project, ticketTypeId: orUndef(form.ticketTypeId),
        predeductMode: form.predeductMode,
        // 按件计不许带整额（后端与 DB CHECK 同锁）；按票计元→分。
        ticketGiftAmountCent: form.predeductMode === "by_ticket_amount"
          ? Math.round(Number(form.ticketGiftAmountYuan || "0") * 100) : null,
        // E1-GC-R6：按票计带整额上下限（元→分）；按件计不带这两键。
        ...(form.predeductMode === "by_ticket_amount" ? {
          ticketGiftAmountMinCent: Math.round(Number(form.ticketGiftAmountMinYuan) * 100),
          ticketGiftAmountMaxCent: Math.round(Number(form.ticketGiftAmountMaxYuan) * 100),
        } : {}),
      };
    case "combo_discount":
      // 339-R2：全平台一行，不带项目；误差与上下限元→分。
      return { idempotencyKey,
        roundingToleranceCent: Math.round(Number(form.roundingToleranceYuan) * 100),
        roundingToleranceMinCent: Math.round(Number(form.roundingToleranceMinYuan) * 100),
        roundingToleranceMaxCent: Math.round(Number(form.roundingToleranceMaxYuan) * 100),
        roundingAllowedEndings: form.roundingAllowedEndings.split("").map(Number) };
    case "channel_fee":
      return {
        idempotencyKey, projectId: project, feeLayer: form.feeLayer, channel: orUndef(form.channel) ?? null,
        feeBps: form.feeBps.trim() === "" ? 0 : Number(form.feeBps),
        fixedAmountCent: form.feeLayer === "route" || orUndef(form.fixedAmountCent) === undefined ? null : Number(form.fixedAmountCent),
        minFeeValue: Number(form.minFeeValue), maxFeeValue: Number(form.maxFeeValue),
      };
    case "revenue_stream_attribution":
      return {
        idempotencyKey, projectId: project, revenueStream: form.revenueStream,
        beneficiaryKind: form.beneficiaryKind,
        // 归各商户自己时不得带主体 id（后端 CHECK 强制主体列为空）。
        managementEntityId: form.beneficiaryKind === "per_merchant" ? undefined : form.managementEntityId.trim(),
      };
    case "commission_notice_period":
      return { idempotencyKey, merchantId: form.merchantId, noticeDays: Number(form.noticeDays),
        minDays: Number(form.minDays), maxDays: Number(form.maxDays) };
    case "commission_rate":
      return { idempotencyKey, projectId: project, merchantId: orUndef(form.merchantId), roleType: form.roleType, rateBp: Number(form.rateBp),
        minRateBp: Number(form.minRateBp), maxRateBp: Number(form.maxRateBp) };
    case "high_value_threshold":
      // 全平台一行：不带项目、商户；元→分。
      return {
        idempotencyKey,
        highValueThresholdCent: Math.round(Number(form.highValueThresholdYuan) * 100),
        highValueThresholdMinCent: Math.round(Number(form.highValueThresholdMinYuan) * 100),
        highValueThresholdMaxCent: Math.round(Number(form.highValueThresholdMaxYuan) * 100),
        reason: form.reason.trim(),
      };
    case "effective_date_range":
      return { idempotencyKey, projectId: project, earliestDays: Number(form.earliestDays), latestDays: Number(form.latestDays) };
    case "bar_discount_rule":
      return { idempotencyKey, projectId: project, ...discountBody(form.discount) };
  }
}
