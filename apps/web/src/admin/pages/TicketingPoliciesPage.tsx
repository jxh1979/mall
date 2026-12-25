// 文件版本：V0.27
import React from "react";
import { AdminDataState } from "../components/AdminDataState";
import { AdminPageHeader } from "../components/AdminPageHeader";
import { BoundsInputs, inBounds, inWholeBounds } from "../components/BoundsInputs";
import { useAdminResource } from "../hooks/useAdminResource";
import type { AdminPageProps } from "../types";
import { PermissionButton } from "../security/Can";
import { CnDatePicker } from "../components/CnDatePicker";
import { formatBusinessStatus } from "../i18n/statusLabels";
import { TraceLink } from "../components/TraceLink";
import { RowDetailDrawer, type RowDetailField } from "../components/RowDetailDrawer";
import { GuidedFlowModal } from "../components/GuidedFlowModal";
import { Tabs } from "antd";
import { RowActions, type RowAction } from "../components/RowActions";
import { BarArrivalReminderSection, TicketExpiryReminderSection, TicketPaymentLimitSection } from "./CustomerFacingSettingsSections";
import { dynamicAdjustment, dynamicConditions } from "./DynamicPricingPage";
import { TicketRefundableRequest } from "./TicketRefundableRequest";
import { priceBounds, priceModeLabel, priceModeValue, type MinPeopleRule } from "./ticketPriceModes";
import { TICKET_SALE_STATUS_LABELS, TicketTypeSaleSettings, saleTimeLabel } from "./TicketTypeSaleSettings";
import { ConcessionApplicationSelect } from "./TicketConcessionApplicationSelect";
import { TicketFinalApproverField } from "./TicketFinalApproverField";
import { merchantTicketGate, ownTickets, pricingGate, projectHint, useTicketPricingScope } from "./ticketPricingScope";
import { ComboMerchantOptions, canJoinTicket, type ComboMerchant } from "./ComboMerchantOptions";
import { TicketTypeProjectField } from "./TicketTypeProjectField";
import { PoolOverflowApply, PoolOverflowStatus, poolOverflowOf, poolOverflowSaved, type PoolOverflowSaved, type PoolOverflowTarget } from "./retro/PoolOverflowApply";

// 3.10 票务策略配置化：票种/通票、权益模板、票种↔权益组装（通票）、派生价规则全部后台可配，
// 替代旧骨架页（名称写死、派生规则只是文案）。请求字段对齐后端真实契约（snake_case）。
// 组合式配置策略（用户 2026-07-06 拍板）：一张通票 = 组合多个权益绑定（跨酒吧/游乐/餐饮），
// 前端一次性编排既有端点完成：createEntitlementTemplate → bindTicketTypeEntitlement，
// 游乐额外 POST /amusement/projects/{id}/entitlements（收紧核销绑定）。零新增后端端点/迁移。
// 餐饮结算（用户 2026-07-06 拍板）：餐饮权益 entitlement_type='dining'，钱归餐厅商户——核销按【内部结算价】
//   (agreement_price_cent) 全额直付餐厅(exclusive_merchant_id，走 §6.4 不分摊)，价格可 0、折扣仅售卖口径不影响结算。
//   不再把折扣率/面值当结算价乱记（此前 discount_rate/dining_exchange 会被通用路当面值记账，故 #16 曾移除）。
type TicketTypeRow = {
  id: string;
  ticketName: string;
  weekdayPriceCent: number | null;
  weekendPriceCent: number | null;
  holidayPriceCent: number | null;
  status: string;
  stockQuantity: number | null;
  // V260 存档/删除范式：archivedAt 非空=已存档；deleteStatus none|pending|approved。
  archivedAt?: string | null;
  deleteStatus?: string;
  // AUD-004/022：有效期/可退/单店酒吧在列表与详情贯通展示。
  validityDays?: number | null;
  refundable?: boolean;
  barId?: string | null;
  // 第十八批 AW 段 299-R2（ENUM:30 票务策略六态）：后端按草稿、上架、暂停、存档加开售与停售时间派生的售卖状态，及售卖设置三项。
  saleStatus?: string;
  saleStartsAt?: string | null;
  saleEndsAt?: string | null;
  salePausedAt?: string | null;
  // 第十八批 EN 段 581-R2：票种所属综合体（空＝尚未定下）。
  projectId?: string | null;
};
type EntitlementTemplateRow = {
  id: string;
  name: string;
  entitlementType: string;
  status: string;
  // 配置中心批5：签约价（=内部结算价）与结算类别贯通到列表/详情，改价前运营先看得见现值。
  entitlementKind?: string | null;
  agreementPriceCent?: number | null;
  // 第十八批 BV 段 264-R4：提供商户（选商户让利型时按它筛让利申请）。
  merchantId?: string | null;
  archivedAt?: string | null;
  deleteStatus?: string;
};
type PriceRuleRow = {
  id: string;
  ticketTypeId: string;
  variantType: string;
  priceMode: string;
  discountRate: number | null;
  weekdayPriceCent: number | null;
  // 第十八批 AW 段 338-R3：按基础价加减金额（分，负数为减免），只在 amount_delta 时有值。
  adjustmentAmountCent?: number | null;
  // 1100-R10：下限、上限，折扣是百分数，固定价与加减金额是分；空＝没填过。
  minValue?: number | null;
  maxValue?: number | null;
  eligibilityRule?: MinPeopleRule | null;
  status: string;
  archivedAt?: string | null;
  deleteStatus?: string;
};
type MerchantRow = ComboMerchant;
// 第十八批 CC 段 399-R3：项目所属游乐商户（第十八批裁决 99①：每个项目必挂一家），游乐权益的提供方按它取。
type AmusementProjectRow = { id: string; projectName: string; merchantId: string };

// V230：票种资格/定价档分类的中文名（全终端零英文）。
const TICKET_CATEGORY_LABELS: Record<string, string> = { standard: "标准票", new_person: "新人票", student: "学生票" };

const MANAGE = ["ticket.product.manage"];
// 第十八批 BY 段第 383 条 383-R5：票种、派生价规则、权益模板三类的存档与删除共用页内四个函数，按 kind 取结果键前缀、testId 前缀与管理、批准权限码。
type CatalogKind = "ticket-types" | "price-rules" | "entitlement-templates";
const CATALOG_KINDS: Record<CatalogKind, { result: string; testId: string; manage: string[]; approve: string[] }> = {
  "ticket-types": { result: "ticket_type", testId: "ticket-type", manage: MANAGE, approve: ["ticket.type.approve"] },
  "price-rules": { result: "price_rule", testId: "price-rule", manage: ["ticket.price_variant.manage"], approve: ["ticket.price_rule.approve"] },
  "entitlement-templates": { result: "entitlement_template", testId: "entitlement-template", manage: ["ticket.entitlement.manage"], approve: ["ticket.entitlement.approve"] },
};
// #172(2026-07-19 拍板)：全场统一动态码刷新间隔——5 秒为单位、最长 60 秒。
const QR_REFRESH_OPTIONS = [5, 10, 15, 20, 25, 30, 35, 40, 45, 50, 55, 60];
const VARIANT_TYPES = ["new_customer", "student", "group", "channel", "member"];
export const VARIANT_LABELS: Record<string, string> = {
  new_customer: "新人票",
  student: "学生票",
  group: "多人票",
  channel: "渠道价",
  member: "会员价",
};
// 第十八批 W 段 177-R1（控制席并入）：通用「新建模板」不含赠饮——赠饮须选赠送商品，在「组合式套票配置」酒吧行建（该处可选任一票种含单店票、选该吧商品与成本承担方）。
// 第十八批 AH 段 217-R1 并入第 217 条补充：只留 ENUM:36 有、契约 EntitlementTemplateRequest.entitlement_type 有、后端收的类型；
//   ride（游乐项目）即 ENUM:36「游乐」＝amusement，bar（酒吧）在 ENUM:36 权益类型里无对应项，均去掉。
const ENTITLEMENT_TYPES = ["entry", "amusement"];

// 组合式配置策略：酒吧权益种类（对应 entitlement_type）。gift_drink=酒水兑换，admission=入场资格。
const BAR_ENTITLEMENT_KINDS = [
  { value: "gift_drink", label: "酒水兑换" },
  { value: "admission", label: "入场资格" },
];

// V376（2026-08-01 拍板）：赠送权益的成本承担方必选——漏标后端拒保存/拒发布，前端先拦。
// 平台出资型=平台按内部结算价与提供商户结算（计入赠送权益预估成本）；商户让利型=平台不承担成本、不与商户结算。
const COST_BEARER_OPTIONS = [
  { value: "platform_funded", label: "平台出资型（平台按内部结算价与商户结算）" },
  { value: "merchant_concession", label: "商户让利型（平台不结算）" },
];
// 第十八批裁决 80（BSM:751「商户让利的零元免费权益不结算」）：填了价格的权益行出资方不列「商户让利型」，先选了再填价格即清空并提示。
const CONCESSION_ZERO_PRICE_ONLY = "只有零元权益才能选商户让利：这一项填了价格，已清空所选的商户让利型。";

// 组合表单里的酒吧权益行。
// barItemRef：酒水兑换必填——指向该酒吧的商品，成本按这件商品的内部结算价与这家酒吧结算。
// costBearer：酒水兑换为赠送（票面价 0）时必选——这杯酒的成本谁出（V376）。
// applicationId：第十八批 BV 段 264-R4，商户让利型须选该商户为本票已确认的让利申请（第十八批裁决 78）。
type BarLine = { merchantId: string; kind: string; totalTimes: string; valueYuan: string; barItemRef: string; costBearer: string; applicationId: string };
// 提供方商品（下拉数据源：该酒吧自己的商品）。
type BarProductRow = { id: string; barId: string; productName: string };
// 票面赠酒清单行（按酒吧分组，售票时写明票面）。
type GiftCoverageRow = {
  barId: string;
  barName: string;
  giftName: string;
  quantity: number;
  cups: number;
  barTotalCups: number;
};
// 第十八批 AH 段 215-R2 票种最低赠酒杯数（后端 GET /ticketing/ticket-types/{id}/min-gift-cups，adminClient 已 snake→camel）；没配过的上下限为空＝出厂 1 杯。
type GiftFloorRow = { minGiftCups: number; minGiftCupsLower: number | null; minGiftCupsUpper: number | null };
// 餐饮权益行（用户2026-07-06 拍板）：选餐厅商户 + 价格(可0) + 折扣 + 内部结算价。
// 第十八批 AH 段 217-R1：同一行也配零售券——所选商户业态为零售时建 retail 权益（ENUM:36「餐饮券、零售券」），其余建 dining。
//   结算按【内部结算价】全额归餐厅商户(exclusive_merchant_id + agreement_price_cent，走 §6.4 不分摊直付)；
//   价格(面值,可0)与折扣仅为售卖/展示口径，不参与结算(核销结算价=内部结算价，不再把折扣当面值乱记)。
// costBearer：价格 0（纯赠送）时必选——这份赠品的成本谁出（V376）。
type DiningLine = { merchantId: string; valueYuan: string; discount: string; catalogCode: string; costBearer: string; totalTimes: string; applicationId: string };

function toRows<T>(data: unknown): T[] {
  if (Array.isArray(data)) return data as T[];
  const items = (data as { items?: T[] } | null)?.items;
  return Array.isArray(items) ? items : [];
}

function yuan(cent: number | null): string {
  return cent == null ? "—" : (cent / 100).toFixed(2);
}

// V369 票种定价核算（后端 GET /ticketing/ticket-types/{id}/price-check，adminClient 已 snake→camel）。
type PriceCheckRow = {
  ticketTypeId: string;
  componentTotalCent: number;
  comboDiscountRate: number | string;
  computedPriceCent: number;
  filledPriceCent: number | null;
  diffCent: number | null;
  toleranceCent: number;
  withinTolerance: boolean;
  roundingSuggested: number;
  // 第十八批 AW 段 341-R1：凑整后的价尾数合不合规，与后台配置的允许尾数（升序）。
  endingAllowed?: boolean;
  roundingAllowedEndings?: number[];
};

// 第十八批 AJ 段 236-R5 跨域组合通票票种规则版本（后端 GET /ticketing/ticket-types/{id}/rule-versions，adminClient 已 snake→camel；ENUM:32「跨域组合通票的
//   定价与域间结算规则由项目之上的平台权限统一审批」；BSM:754「每次发布时把凑整差额金额及各域分摊数额记入票种规则版本」）。
type RuleVersionRow = {
  id: string;
  versionNo: number;
  status: string;
  weekdayPriceCent: number | null;
  weekendPriceCent: number | null;
  holidayPriceCent: number | null;
  comboDiscountRate: number | string | null;
  minGiftCups: number | null;
  minGiftCupsLower: number | null;
  minGiftCupsUpper: number | null;
  entitlements: Array<{ bindingId: string; templateName: string | null; providerMerchantName: string | null; businessFormat: string | null;
    quantity: number; totalTimes: number; numPeople: number; componentPriceCent: number | null; costBearer: string | null }>;
  componentTotalCent: number;
  computedPriceCent: number;
  roundingDiffCent: number | null;
  domainAllocations: Array<{ domain: string; domainName: string | null; componentTotalCent: number; discountShareCent: number; roundingShareCent: number }>;
  // 第十八批 AS 段 297-R4（第十八批裁决 63「跨域组合通票的派生价、动态价规则也要经项目之上的平台权限审批，并记入票种规则版本。」）：版本另记的两份清单。
  priceRules: Array<{ id: string; variantType: string; priceMode: string; weekdayPriceCent: number | null; weekendPriceCent: number | null;
    holidayPriceCent: number | null; discountRate: number | string | null; channelId: string | null; adjustmentAmountCent?: number | null;
    minValue?: number | string | null; maxValue?: number | string | null; eligibilityRule?: MinPeopleRule | null }>;
  dynamicPricingRules: Array<{ id: string; ruleName: string; priority: number; effectiveFrom: string; effectiveTo: string; salesChannel: string | null;
    adjustmentType: string; adjustmentRate: number | string | null; adjustmentAmountCent: number | null;
    conditionRule?: { timeFrom?: string; timeTo?: string; daySoldMin?: number } | null }>;
  reviewId: string | null;
  // 票种已上架时其未结版本的定价核算（草稿价、草稿组成）；其余为空。
  priceCheck: PriceCheckRow | null;
};

// 236-R5⑧（第十八批裁决 62）：业态 → 主管公司（ENUM:49「酒吧域 → 娱乐平台公司；游乐域 → 游乐公司；餐饮域与零售域 → 城市项目公司；演出传媒域 → 传媒公司」，
//   同后端 TicketCatalogService 口径）；第十八批 EN 段 764-R1：「其他」业态归哪家公司看商户档案，这里不预判，由后端判。
const FORMAT_COMPANIES: Record<string, string> = {
  bar: "entertainment_platform_company", amusement: "amusement_company", media: "media_company",
  catering: "city_project_company", retail: "city_project_company",
};
// 236-R5④⑩（第十八批裁决 61「审批期间照旧版卖，获批后自动换成新版」）：已上架跨域组合通票的改价、加权益、改最低赠酒杯数存入草稿版；
//   第十八批 BP 段 300-R2（第十八批裁决 74）起凡未挂酒吧的已上架票都如此。
const DRAFT_VERSION_NOTE = "已上架的未挂酒吧的票改动存入草稿版，旧版照常售卖，提交审批获批后自动换成新版";

export function TicketingPoliciesPage({ api, user, setActionResult, setGlobalError, effectivePermissions, focusObjectId, navigateTo, reportViewedObjects }: AdminPageProps) {
  // 第十八批 AO 段第 249 条 249-R8：持授权 U 盘密钥的最高权限本人发起的删除不需要审批（BSM:576），按钮与提示照员工档案页判最高权限。
  const isMaster = user.id === "usr_master_authority" && user.username === "master-authority";
  // 第十八批 DL 段 JDL-24（规矩 36；第 615 条、规矩 57、58）：单一酒吧门票本人定不了价的，建票提交、改价、新建派生价与派生价存档／取消存档／申请删除预先变灰并写明谁能办。
  const pricingScope = useTicketPricingScope(api);
  const [allTickets, setAllTickets] = React.useState<TicketTypeRow[]>([]);
  // V260 存档/删除范式：显示已存档票种/价规开关。权益模板与派生价由后端按 includeArchived 过滤；票种恒取含已存档的、页内过滤，派生价行才认得出所属票种是通票（688-R1）。
  const [showArchived, setShowArchived] = React.useState(false);
  const tickets = React.useMemo(() => showArchived ? allTickets : allTickets.filter((ticket) => !ticket.archivedAt), [allTickets, showArchived]);
  const [templates, setTemplates] = React.useState<EntitlementTemplateRow[]>([]);
  const [rules, setRules] = React.useState<PriceRuleRow[]>([]);
  // 第 23 条 23-R5：敏感页这一次看到的对象（PGM:687「哪个客人、哪个商户、哪些单据」）。
  React.useEffect(() => reportViewedObjects?.("ticket_type", tickets), [tickets, reportViewedObjects]);
  React.useEffect(() => reportViewedObjects?.("ticket_price_rule", rules), [rules, reportViewedObjects]);
  const [merchants, setMerchants] = React.useState<MerchantRow[]>([]);
  // 第十八批 BP 段 354-R3（ENUM:32「单一酒吧门票由对应酒吧商户定价」）：商户账号建票、建权益模板默认并锁定本店；商户列表对商户账号取不到时名称显示「本店」。
  const ownBarName = merchants.find((m) => m.id === user.merchantId)?.merchantName ?? "本店";
  const [projects, setProjects] = React.useState<AmusementProjectRow[]>([]);

  // 区1 新建票种（保留既有 e2e 锚点：三档价 + ticket-publish + ticket-policy-error）
  const [ticketName, setTicketName] = React.useState("后台通票策略");
  const [weekday, setWeekday] = React.useState("");
  const [weekend, setWeekend] = React.useState("");
  const [holiday, setHoliday] = React.useState("");
  const [stock, setStock] = React.useState("");
  // AUD-004/022：有效期天数/动态码刷新/单店酒吧 建票直配（第十八批 AW 段 295-R2 起可退不在建票时配，建后在票种行逐个申请开启）。
  const [validityDays, setValidityDays] = React.useState("1");
  // #172：全场统一动态码刷新间隔（秒）——页级配置，不再按票种各配一套。
  const [qrRefresh, setQrRefresh] = React.useState<number>(15);
  // 结算重构批4（V230）：票种资格/定价档分类（标准/新人/学生）。仅分类与报表口径，不碰定价。
  const [ticketCategory, setTicketCategory] = React.useState("standard");
  const [barId, setBarId] = React.useState(user.merchantId ?? "");
  const [projectId, setProjectId] = React.useState(""); // 581-R2 所属综合体
  // AUD-015：建票=草稿→绑权益→带理由发布，一个向导内完成；createKey 固定一次，失败重试幂等复用同一草稿。
  const [createTemplateId, setCreateTemplateId] = React.useState("");
  // V369 建票时的票种折扣（百分数，100=不打折）。系统按「各业态票面原价合计 × 折扣」算出售价。
  const [createDiscount, setCreateDiscount] = React.useState("100");
  // V369 组合配置页的定价核算：系统算出售价 vs 运营填的售价，差多少、超没超。
  const [priceCheck, setPriceCheck] = React.useState<PriceCheckRow | null>(null);
  const [pricingDiscount, setPricingDiscount] = React.useState("100");
  const [pricingWeekday, setPricingWeekday] = React.useState("");
  const [pricingWeekend, setPricingWeekend] = React.useState("");
  const [pricingHoliday, setPricingHoliday] = React.useState("");
  const [pricingReason, setPricingReason] = React.useState("");
  const [pricingError, setPricingError] = React.useState("");
  const [pricingBusy, setPricingBusy] = React.useState(false);
  const [publishReason, setPublishReason] = React.useState("");
  const [createKey, setCreateKey] = React.useState("");
  const [error, setError] = React.useState("");
  const [busy, setBusy] = React.useState(false);
  // 引导式流程 phase-2：新建票种收起为主按钮，点击弹出分步引导（GuidedFlowModal）。
  const [createOpen, setCreateOpen] = React.useState(false);
  // 第十八批 AJ 段 236-R5⑦（第十八批裁决 62「还得改向导（先建草稿不立即上架）」）：向导先存为草稿、不立即上架。
  const [draftOnly, setDraftOnly] = React.useState(false);
  // 第十八批 BP 段 300-R2（第十八批裁决 74）：没挂酒吧的票发布要填最终审批人（最高权限本人发起不填，BSM:576）。
  const [finalApprover, setFinalApprover] = React.useState("");
  const needsApprover = !draftOnly && !barId && !isMaster;

  // 区2 新建权益模板
  // 第十八批 W 段 177-R1（BSM:1754「每项权益都必须绑定实际提供方和审批版本，避免悬空账。」）：提供方商户必选。
  const [tplForm, setTplForm] = React.useState({ name: "", entitlementType: "entry", totalTimes: "1", valueYuan: "", merchantId: user.merchantId ?? "", amusementProjectId: "" });
  // 配置中心批5：改虚拟权益签约价（=内部结算价）。资金口径，理由必填。
  // 区3 通票组装（票种绑权益）
  const [bindForm, setBindForm] = React.useState({ ticketTypeId: "", templateId: "", quantity: "1", totalTimes: "1", numPeople: "1", componentPriceYuan: "", costBearer: "", applicationId: "" });
  // 区4 派生价规则
  const [ruleForm, setRuleForm] = React.useState({ ticketTypeId: "", variantType: "new_customer", priceMode: "derive_from_calendar_price", discount: "80", fixedYuan: "", amountYuan: "", min: "", max: "", minPeople: "", minPeopleLower: "", minPeopleUpper: "" }); // 第十八批 AT 段 334-R1：折扣按百分数（80＝八折），同后端 0～100。
  // 批3 第三方券:把权益模板配成第三方券 + 对账文件核销回流导入。
  const [pvConfig, setPvConfig] = React.useState({ templateId: "", settlementMode: "free_marketing", partnerKind: "merchant", partnerId: "", internalYuan: "" });
  const [pvRedeem, setPvRedeem] = React.useState({ code: "", redeemedDate: "", externalRef: "" });
  const submitPvConfig = async () => {
    if (!pvConfig.templateId || !pvConfig.partnerId.trim()) { setGlobalError("第三方券配置需选权益模板并填第三方"); return; }
    if (pvConfig.settlementMode === "internal_purchased" && !pvConfig.internalYuan.trim()) { setGlobalError("内部价采购券需填内部结算价"); return; }
    try {
      await api.post("/api/v1/ticketing/partner-vouchers/configs", {
        entitlementTemplateId: pvConfig.templateId,
        settlementMode: pvConfig.settlementMode,
        partnerKind: pvConfig.partnerKind,
        partnerId: pvConfig.partnerId.trim(),
        internalPriceCent: pvConfig.settlementMode === "internal_purchased" ? Math.round(Number(pvConfig.internalYuan) * 100) : null,
      });
      setActionResult({ action: "partner_voucher_config_created", templateId: pvConfig.templateId });
    } catch (e) { setGlobalError(e instanceof Error ? e.message : String(e)); }
  };
  const submitPvRedeem = async () => {
    if (!pvRedeem.code.trim() || !pvRedeem.externalRef.trim()) { setGlobalError("核销回流需填券码和外部核销单号"); return; }
    try {
      await api.post("/api/v1/ticketing/partner-vouchers/redemptions", {
        entitlementCode: pvRedeem.code.trim(),
        redeemedAt: pvRedeem.redeemedDate ? `${pvRedeem.redeemedDate}T00:00:00Z` : null,
        externalRedemptionRef: pvRedeem.externalRef.trim(),
        source: "reconciliation_file",
      });
      setActionResult({ action: "partner_voucher_redeemed", code: pvRedeem.code.trim() });
      setPvRedeem({ code: "", redeemedDate: "", externalRef: "" });
    } catch (e) { setGlobalError(e instanceof Error ? e.message : String(e)); }
  };

  // 组合式配置策略（新）：选一张通票 → 多选酒吧（每个配权益：兑换/次数/面值）+ 多选游乐设施 → 一次性组合创建。
  const [comboTicketId, setComboTicketId] = React.useState("");
  const [barLines, setBarLines] = React.useState<BarLine[]>([]);
  // 各酒吧的商品（按商户 id 缓存，选中酒吧时按需拉一次）。
  const [barProducts, setBarProducts] = React.useState<Record<string, BarProductRow[]>>({});
  // 票面赠酒清单（各酒吧分别赠几杯）。
  const [giftCoverage, setGiftCoverage] = React.useState<GiftCoverageRow[]>([]);
  // 215-R2 最低赠酒杯数（按票种，值与上下限同配）。
  const [giftFloor, setGiftFloor] = React.useState<GiftFloorRow | null>(null);
  const [floorCups, setFloorCups] = React.useState("");
  const [floorLower, setFloorLower] = React.useState("");
  const [floorUpper, setFloorUpper] = React.useState("");
  const [giftFloorError, setGiftFloorError] = React.useState("");
  const [diningLines, setDiningLines] = React.useState<DiningLine[]>([]);
  const [selectedProjects, setSelectedProjects] = React.useState<Record<string, boolean>>({});
  const [projectTimes, setProjectTimes] = React.useState("1");
  // S11：游乐权益的票面原价（元）。整票的钱按各业态票面原价占比拆，游乐没填价就分不到钱。
  const [amusementPriceYuan, setAmusementPriceYuan] = React.useState("");
  const [comboBusy, setComboBusy] = React.useState(false);
  const [comboError, setComboError] = React.useState("");
  // 第十八批 AJ 段 236-R5② 选中通票的票种规则版本（新版在前）与草稿版提交审批表单。
  const [ruleVersions, setRuleVersions] = React.useState<RuleVersionRow[]>([]);
  // 第十八批 DP 段第 512 条 512-R4：提交上架或改动响应带超池明细、恢复在售被拦 409 PASS_POOL_OVERFLOW 时当场给「提交超池审批申请」。
  const [poolOverflow, setPoolOverflow] = React.useState<PoolOverflowTarget | null>(null);
  // R1 修复（意见 4）：申请块提交或撤回后，待审版本行的超池审批状态随这个序号重读。
  const [poolNonce, setPoolNonce] = React.useState(0);
  const [ruleSubmitReason, setRuleSubmitReason] = React.useState("");
  const [ruleSubmitApprover, setRuleSubmitApprover] = React.useState("");

  // 行明细抽屉：三张业务表（票种/权益模板/派生价规则）整行可点 → 该行完整字段（金额¥·枚举中文·引用 TraceLink）。
  const [detail, setDetail] = React.useState<{ title: string; fields: RowDetailField[] } | null>(null);

  function openTicketTypeDetail(row: TicketTypeRow) {
    setDetail({
      title: `票种明细 · ${row.ticketName}`,
      fields: [
        { label: "票种名称", value: row.ticketName },
        { label: "平日价", value: `¥${yuan(row.weekdayPriceCent)}` },
        { label: "周末价", value: `¥${yuan(row.weekendPriceCent)}` },
        { label: "节假日价", value: `¥${yuan(row.holidayPriceCent)}` },
        { label: "限量", value: row.stockQuantity ?? "不限" },
        { label: "状态", value: TICKET_SALE_STATUS_LABELS[row.saleStatus ?? ""] ?? formatBusinessStatus(row.status) },
        { label: "开售时间", value: saleTimeLabel(row.saleStartsAt) },
        { label: "停售时间", value: saleTimeLabel(row.saleEndsAt) },
        { label: "所属综合体", value: row.projectId ? pricingScope?.projects?.find((p) => p.projectId === row.projectId)?.projectName ?? row.projectId : "未定" },
        { label: "票种编号", value: row.id },
      ],
    });
  }

  function openTemplateDetail(row: EntitlementTemplateRow) {
    setDetail({
      title: `权益模板明细 · ${row.name}`,
      fields: [
        { label: "模板名称", value: row.name },
        { label: "权益类型", value: formatBusinessStatus(row.entitlementType) },
        { label: "签约价", value: row.agreementPriceCent != null ? `¥${yuan(row.agreementPriceCent)}` : "未设（按面值结算）" },
        { label: "状态", value: formatBusinessStatus(row.status) },
        { label: "模板编号", value: row.id },
      ],
    });
  }

  function openRuleDetail(row: PriceRuleRow) {
    setDetail({
      title: `派生价规则明细 · ${VARIANT_LABELS[row.variantType] ?? row.variantType}`,
      fields: [
        { label: "票种", value: <TraceLink navigateTo={navigateTo} pageId="ADM-TKT-001" objectId={row.ticketTypeId}>{tickets.find((t) => t.id === row.ticketTypeId)?.ticketName ?? row.ticketTypeId}</TraceLink> },
        { label: "人群/渠道", value: VARIANT_LABELS[row.variantType] ?? row.variantType },
        { label: "定价方式", value: priceModeLabel(row.priceMode) },
        { label: "折扣/价格", value: priceModeValue(row) + priceBounds(row) },
        { label: "状态", value: formatBusinessStatus(row.status) },
        { label: "规则编号", value: row.id },
      ],
    });
  }

  const { loading, error: loadError, reload } = useAdminResource(
    async () => {
      const [ticketRows, templateRows, ruleRows, merchantRows, projectRows, qrConfig] = await Promise.all([
        api.get<unknown>("/api/v1/ticketing/ticket-types?includeArchived=true"),
        api.get<unknown>(`/api/v1/ticketing/entitlement-templates?includeArchived=${showArchived}`),
        api.get<unknown>(`/api/v1/ticketing/price-rules?includeArchived=${showArchived}`),
        // 数据源（组合式配置多选）：商户（酒吧）+ 游乐设施。读失败不阻断本页主体，降级为空列表。
        api.get<unknown>("/api/v1/platform/merchants").catch(() => ({ items: [] })),
        api.get<unknown>("/api/v1/amusement/projects").catch(() => ({ items: [] })),
        // #172：全场统一动态码刷新间隔（读失败不阻断本页，回退默认 15）。
        api.get<{ refreshIntervalSeconds?: number }>("/api/v1/ticketing/qr-refresh-config").catch(() => ({})),
      ]);
      setAllTickets(toRows<TicketTypeRow>(ticketRows));
      setTemplates(toRows<EntitlementTemplateRow>(templateRows));
      setRules(toRows<PriceRuleRow>(ruleRows));
      setMerchants(toRows<MerchantRow>(merchantRows));
      setProjects(toRows<AmusementProjectRow>(projectRows));
      setQrRefresh(Number((qrConfig as { refreshIntervalSeconds?: number })?.refreshIntervalSeconds) || 15);
    },
    { onError: setGlobalError, fallbackMessage: "票务策略配置读取失败" },
  );

  // 切换「显示已存档」后重新拉取（后端按 includeArchived 过滤），首次挂载不触发。
  const firstArchivedToggle = React.useRef(true);
  React.useEffect(() => {
    if (firstArchivedToggle.current) {
      firstArchivedToggle.current = false;
      return;
    }
    void reload();
    // eslint-disable-next-line react-hooks/exhaustive-deps
  }, [showArchived]);

  async function archiveCatalog(kind: CatalogKind, id: string, archive: boolean) {
    setGlobalError(null);
    let reason: string | undefined;
    if (archive) {
      const r = window.prompt("存档（下线）理由：");
      if (r === null) return;
      if (!r.trim()) { setGlobalError("存档理由必填"); return; }
      reason = r.trim();
    }
    try {
      await api.post(`/api/v1/ticketing/${kind}/${id}/${archive ? "archive" : "unarchive"}`, {
        idempotencyKey: `${kind}-${archive ? "archive" : "unarchive"}-${id}-${Date.now()}`,
        ...(reason ? { reason } : {}),
      });
      setPoolOverflow(null);
      setActionResult({ action: `${CATALOG_KINDS[kind].result}_${archive ? "archived" : "unarchived"}`, id });
      await reload();
    } catch (e) {
      // 18BY 收尾复核意见 5（PGM:303「没有返回确认的不算完成」）：存档、取消存档被拒或请求失败报中文原因，不静默（同 requestDeleteCatalog）。
      setPoolOverflow(poolOverflowOf(e, kind === "ticket-types" ? "ticket_type_unarchive" : "ticket_price_rule_unarchive", id));
      setGlobalError(e instanceof Error ? e.message : "存档操作失败");
    }
  }

  async function requestDeleteCatalog(kind: CatalogKind, id: string) {
    const reason = window.prompt(isMaster ? "删除理由（最高权限本人发起即删除）：" : "删除理由（提交后需最高权限审批）：");
    if (reason === null) {
      return; // 用户点「取消」= 中止申请，不提交空理由。
    }
    setGlobalError(null);
    try {
      await api.post(`/api/v1/ticketing/${kind}/${id}/delete-request`, {
        idempotencyKey: `${kind}-delete-request-${id}-${Date.now()}`,
        reason,
      });
      if (isMaster) {
        setActionResult({ action: `${CATALOG_KINDS[kind].result}_delete_approved`, id, deleted: true });
      } else {
        setActionResult({ action: `${CATALOG_KINDS[kind].result}_delete_requested`, id });
      }
      await reload();
    } catch (e) {
      // 18AO 收尾复核意见 5：被拒（仍被订单引用 409 等）报中文原因，不静默。
      setGlobalError(e instanceof Error ? e.message : "删除申请失败");
    }
  }

  async function approveDeleteCatalog(kind: CatalogKind, id: string, decision: "approved" | "rejected") {
    setGlobalError(null);
    try {
      const decided = await api.post<{ deleted?: boolean }>(`/api/v1/ticketing/${kind}/${id}/delete-approve`, {
        idempotencyKey: `${kind}-delete-approve-${id}-${decision}-${Date.now()}`,
        decision,
      });
      setActionResult({ action: `${CATALOG_KINDS[kind].result}_delete_${decision}`, id, deleted: decided?.deleted ?? false });
      await reload();
    } catch (e) {
      // 18AO 收尾复核意见 5：非最高权限批准、驳回被 403 等报中文原因，不静默。
      setGlobalError(e instanceof Error ? e.message : "删除审批失败");
    }
  }

  function archiveLabel(row: { archivedAt?: string | null; deleteStatus?: string }): string {
    if (row.deleteStatus === "pending") return "待审批删除";
    if (row.archivedAt) return "已存档";
    return "生效中";
  }

  function catalogActions(kind: CatalogKind, row: { id: string; archivedAt?: string | null; deleteStatus?: string; status?: string; ticketTypeId?: string; barId?: string | null }) {
    const { manage, approve, testId: prefix } = CATALOG_KINDS[kind];
    // JDL-24（规矩 57）：单一酒吧门票的派生价存档、取消存档、申请删除算动票价；688-R1：商户账号办不了通票；删除审批不改。
    const gate = kind === "price-rules" ? pricingGate(pricingScope, allTickets.find((t) => t.id === row.ticketTypeId)?.barId)
      : kind === "ticket-types" ? merchantTicketGate(pricingScope, row.barId) : {};
    const actions: RowAction[] = row.deleteStatus === "pending"
      ? [
          { key: "approve", label: "批准删除", permissions: approve, onClick: () => void approveDeleteCatalog(kind, row.id, "approved"), testId: `${prefix}-delete-approve-${row.id}` },
          { key: "reject", label: "驳回", permissions: approve, danger: true, onClick: () => void approveDeleteCatalog(kind, row.id, "rejected"), testId: `${prefix}-delete-reject-${row.id}` },
        ]
      : row.archivedAt
      ? [
          { key: "unarchive", label: "取消存档", permissions: manage, onClick: () => void archiveCatalog(kind, row.id, false), testId: `${prefix}-unarchive-${row.id}`, ...gate },
          { key: "delete-request", label: isMaster ? "直接删除" : "申请删除", permissions: manage, danger: true, onClick: () => void requestDeleteCatalog(kind, row.id), testId: `${prefix}-delete-request-${row.id}`, ...gate },
        ]
      : [
          // 第十八批 AJ 段 236-R5①（关闭第 287 条）：草稿票种行「发布」。
          ...(kind === "ticket-types" && row.status === "draft"
            ? [{ key: "publish", label: "发布", permissions: MANAGE, onClick: () => void publishDraftTicket(row.id), testId: `ticket-type-publish-${row.id}`, ...gate }]
            : []),
          { key: "archive", label: "存档", permissions: manage, onClick: () => void archiveCatalog(kind, row.id, true), testId: `${prefix}-archive-${row.id}`, ...gate },
        ];
    return <RowActions actions={actions} permissionsState={effectivePermissions} testId={`${prefix}-actions-${row.id}`} />;
  }

  // 第十八批 AJ 段 236-R5①（关闭第 287 条）：草稿票种行「发布」——向导先存的草稿票配齐组合后、被退回草稿的票补齐后都从这里发布；跨域组合通票须填
  //   最终审批人，后端提交项目之上的平台权限审批，返回仍为草稿、获批即上架（ENUM:32；PGM:528「发起单据时只需指定该事项的最终审批人」）。
  //   第十八批 BP 段 300-R2（第十八批裁决 74）：未挂酒吧的域内票同样要填，审批人为对应域主管公司的人。
  async function publishDraftTicket(id: string) {
    const reason = window.prompt("发布理由：");
    if (reason === null) return;
    if (!reason.trim()) { setGlobalError("发布理由必填"); return; }
    // 297-R3（BSM:576）：最高权限本人发起不要求最终审批人、提交即生效。
    const approver = window.prompt(isMaster ? "最终审批人用户编号（最高权限本人发起可不填，提交即生效）："
      : "最终审批人用户编号（单一酒吧门票留空；酒吧通票、游乐票等填对应域主管公司的审批人；跨域组合通票填项目之上的平台审批人）：");
    if (approver === null) return;
    setGlobalError(null);
    try {
      const saved = await api.post<{ status?: string } & PoolOverflowSaved>(`/api/v1/ticketing/ticket-types/${encodeURIComponent(id)}/publish`, {
        idempotency_key: crypto.randomUUID(),
        reason: reason.trim(),
        final_approver_id: approver.trim() || null,
      });
      const published = saved?.status === "published";
      setPoolOverflow(poolOverflowSaved(saved, "ticket_rule_version"));
      setActionResult({
        action: published ? "ticket_type_published" : "ticket_type_publish_submitted",
        ticketTypeId: id,
        note: published ? "已发布" : "已提交发布审批，审批通过后自动上架",
      });
      if (id === comboTicketId) void loadRuleVersions(id);
      await reload();
    } catch (err) {
      setGlobalError(err instanceof Error ? err.message : "发布失败");
    }
  }

  async function publish() {
    if (!weekday || !weekend || !holiday) {
      setError("平日、周末、节假日基础价必须全部填写，缺少节假日价不可发布。");
      return;
    }
    const prices = { 平日价: Number(weekday), 周末价: Number(weekend), 节假日价: Number(holiday) };
    const invalid = Object.entries(prices).find(([, value]) => !Number.isFinite(value) || value <= 0);
    if (invalid) {
      setError(`${invalid[0]}必须是大于 0 的数字。`);
      return;
    }
    if (!ticketName.trim()) {
      setError("票种名称必填。");
      return;
    }
    if (!draftOnly && !createTemplateId) {
      setError("必须绑定一个权益模板——公开可售的票必须能出票。");
      return;
    }
    if (!draftOnly && !publishReason.trim()) {
      setError("发布理由必填。");
      return;
    }
    if (needsApprover && !finalApprover.trim()) {
      setError("没挂酒吧的票发布须填最终审批人用户编号。");
      return;
    }
    setError("");
    setBusy(true);
    try {
      // AUD-015：草稿建票 → 绑权益 → 带理由发布（服务端发布闸校验≥1个绑定）。createKey 全程复用，失败重试不产生重复草稿。
      const ticket = await api.post<{ id: string }>("/api/v1/ticketing/ticket-types", {
        idempotency_key: createKey,
        ticket_name: ticketName.trim(),
        base_calendar_price_mode: "weekday_weekend_holiday",
        weekday_price_cent: Math.round(prices.平日价 * 100),
        weekend_price_cent: Math.round(prices.周末价 * 100),
        holiday_price_cent: Math.round(prices.节假日价 * 100),
        stock_quantity: stock.trim() ? Number(stock) : null,
        // V369 票种折扣：系统按「各业态票面原价合计 × 折扣」算出售价，运营填的价与它差太多不许开卖。
        combo_discount_rate: Number(createDiscount || "100"),
        validity_days: Number(validityDays) || 1,
        bar_id: barId || null,
        ...(projectId ? { project_id: projectId } : {}),
        // V230：资格/定价档分类（新人票/学生票等）。仅分类与报表用，价照样在本页三档价与派生价规则里配。
        ticket_category: ticketCategory,
      });
      // 236-R5⑦：只建草稿票，不绑权益、不发布（向导绑定会把这条权益的业态价格写死为平日价，对要配组合的草稿票不成立）。
      if (draftOnly) {
        setActionResult({ action: "ticket_type_draft_created", ticketTypeId: ticket.id });
        setCreateOpen(false);
        reload();
        return;
      }
      const ticketId = ticket.id ?? "ticket-1";
      await api.post(`/api/v1/ticketing/ticket-types/${ticketId}/entitlements`, {
        idempotency_key: `${createKey}-bind-${createTemplateId}`,
        entitlement_template_id: createTemplateId,
        quantity: 1,
        total_times: 1,
        num_people: 1,
        // S11 票面原价：这张票只有这一条权益，它的票面原价就是这张票的平日价（占比 100%，钱全归这条权益的业态）。
        component_price_cent: Math.round(prices.平日价 * 100),
      });
      const published = await api.post<{ status?: string } & PoolOverflowSaved>(`/api/v1/ticketing/ticket-types/${ticketId}/publish`, {
        idempotency_key: `${createKey}-publish`,
        reason: publishReason.trim(),
        // 300-R2：没挂酒吧的票带最终审批人，后端提交审批、返回仍为草稿（获批即上架）。
        ...(needsApprover ? { final_approver_id: finalApprover.trim() } : {}),
      });
      setActionResult(published?.status === "published"
        ? { action: "ticket_policy_publish", status: "published", published, note: "已发布" }
        : { action: "ticket_type_publish_submitted", ticketTypeId: ticketId, note: "已提交发布审批，审批通过后自动上架" });
      setPoolOverflow(poolOverflowSaved(published, "ticket_rule_version"));
      setCreateOpen(false);
      reload();
    } catch (publishError) {
      setError(publishError instanceof Error ? publishError.message : "发布失败");
    } finally {
      setBusy(false);
    }
  }

  async function createTemplate() {
    if (!tplForm.name.trim()) {
      setGlobalError("权益模板名称必填");
      return;
    }
    // 第十八批 CC 段 399-R3（BSM:784「游乐（指定项目/次数/场次）」）：游乐权益须指定游乐项目。
    if (tplForm.entitlementType === "amusement" && !tplForm.amusementProjectId) {
      setGlobalError("游乐权益须指定游乐项目");
      return;
    }
    if (!tplForm.merchantId) {
      setGlobalError("请选择权益的提供方商户");
      return;
    }
    try {
      await api.post("/api/v1/ticketing/entitlement-templates", {
        idempotency_key: crypto.randomUUID(),
        name: tplForm.name.trim(),
        entitlement_type: tplForm.entitlementType,
        default_total_times: Number(tplForm.totalTimes) || 1,
        default_value_cent: tplForm.valueYuan.trim() ? Math.round(Number(tplForm.valueYuan) * 100) : null,
        status: "active",
        merchant_id: tplForm.merchantId,
        amusement_project_id: tplForm.entitlementType === "amusement" ? tplForm.amusementProjectId : null,
      });
      setActionResult({ action: "entitlement_template_created", name: tplForm.name.trim() });
      setTplForm({ name: "", entitlementType: "entry", totalTimes: "1", valueYuan: "", merchantId: user.merchantId ?? "", amusementProjectId: "" });
      reload();
    } catch (e) { setGlobalError(e instanceof Error ? e.message : "新建权益模板失败"); }
  }

  async function bindEntitlement() {
    if (!bindForm.ticketTypeId || !bindForm.templateId) {
      setGlobalError("请选择票种与权益模板");
      return;
    }
    // V376 前置拦：赠送权益（票面原价 0/未填 且 赠饮/实物类模板）必须标成本承担方，漏标后端也会拒。
    //   模板列表拿不到「专属商户」信息的（如餐饮专属直付类），由后端兜底点名报错。
    const boundTemplate = templates.find((t) => t.id === bindForm.templateId);
    const looksLikeGift = boundTemplate
      && (boundTemplate.entitlementType === "gift_drink" || boundTemplate.entitlementKind === "physical")
      && !(Number(bindForm.componentPriceYuan) > 0);
    if (looksLikeGift && !bindForm.costBearer) {
      setGlobalError(`「${boundTemplate.name}」是赠送权益（各业态价格 0），请选择成本承担方（商户让利型/平台出资型）。`);
      return;
    }
    // 第十八批 BV 段 264-R4（第十八批裁决 78「运营配票种时只能从已确认的申请里选商户让利型」）。
    if (bindForm.costBearer === "merchant_concession" && !bindForm.applicationId) {
      setGlobalError("选了商户让利型，请选择该商户已在商户专区提交并确认的让利申请。");
      return;
    }
    // 第十八批 AJ 段 236-R5⑩：后端拒绝（如第十八批裁决 62 的「另建票种」、待审期间改动）把中文报错显示出来，不再成未处理的拒绝。
    try {
      await api.post(`/api/v1/ticketing/ticket-types/${bindForm.ticketTypeId}/entitlements`, {
        idempotency_key: crypto.randomUUID(),
        entitlement_template_id: bindForm.templateId,
        quantity: Number(bindForm.quantity) || 1,
        total_times: Number(bindForm.totalTimes) || 1,
        num_people: Number(bindForm.numPeople) || 1,
        // S11：票面原价（元→分）。这份权益按票面值多少钱，决定客人这笔钱有多少分给它所属的业态。
        //   免费的填 0（0=免费=不分钱）；留空=还没定价，票种发布时会被拦下不许开卖。
        component_price_cent: bindForm.componentPriceYuan.trim() === ""
          ? null
          : Math.round(Number(bindForm.componentPriceYuan) * 100),
        // V376：成本承担方（赠送权益必选；非赠送类可空）。
        cost_bearer: bindForm.costBearer || null,
        concession_application_id: bindForm.costBearer === "merchant_concession" ? bindForm.applicationId : null,
      });
      setActionResult({ action: "ticket_entitlement_bound", ticketTypeId: bindForm.ticketTypeId, note: DRAFT_VERSION_NOTE });
      // 已上架跨域组合通票加权益存进草稿版：② 已选这张票时当场重读规则版本。
      if (bindForm.ticketTypeId === comboTicketId) void loadRuleVersions(comboTicketId);
      reload();
    } catch (err) {
      setGlobalError(err instanceof Error ? err.message : "绑定权益失败");
    }
  }

  async function createRule() {
    if (!ruleForm.ticketTypeId) {
      setGlobalError("请选择派生价所属票种");
      return;
    }
    const fixed = ruleForm.priceMode === "fixed_price";
    if (fixed && !ruleForm.fixedYuan.trim()) {
      setGlobalError("固定价模式必须填价格（元）");
      return;
    }
    // 第十八批 AW 段 338-R3（BSM:782「按打折/减免/加价/固定额派生」）：按基础价加减金额，负数为减免、正数为加价，不能为 0。
    const amountDelta = ruleForm.priceMode === "amount_delta";
    if (amountDelta && !(Number.isFinite(Number(ruleForm.amountYuan)) && Number(ruleForm.amountYuan) !== 0)) {
      setGlobalError("按基础价加减金额须填不为 0 的加减金额（元，负数为减免）");
      return;
    }
    // 1100-R10（BSM:2013「新人优惠、学生票、多人票……须同时配置上下限」）：这三种必填；会员价、渠道价可不填，填了照核。
    const percent = !fixed && !amountDelta;
    const bounded = ["new_customer", "student", "group"].includes(ruleForm.variantType) || ruleForm.min.trim() !== "" || ruleForm.max.trim() !== "";
    if (bounded && !(inBounds(fixed ? ruleForm.fixedYuan : amountDelta ? ruleForm.amountYuan : ruleForm.discount, ruleForm.min, ruleForm.max, amountDelta ? null : 0)
      && (!percent || Number(ruleForm.max) <= 100))) {
      setGlobalError(`派生价、下限、上限（${percent ? "%" : "元"}）须同时填写，且 ${amountDelta ? "" : "0 ≤ "}下限 ≤ 派生价 ≤ 上限${percent ? " ≤ 100" : ""}`);
      return;
    }
    // 第 1138 条（BSM:2013；BSM:778 双人票起）：多人票价另填满几人可用及其下限、上限。
    const group = ruleForm.variantType === "group";
    if (group && !inWholeBounds(ruleForm.minPeople, ruleForm.minPeopleLower, ruleForm.minPeopleUpper, 2)) {
      setGlobalError("满几人可用、下限、上限（人）须同时填写整数，且 2 ≤ 下限 ≤ 满几人可用 ≤ 上限");
      return;
    }
    const bound = (value: string) => (!bounded ? null : percent ? Number(value) : Math.round(Number(value) * 100));
    try {
      const saved = await api.post<{ status?: string }>("/api/v1/ticketing/price-rules", {
        idempotency_key: crypto.randomUUID(),
        ticket_type_id: ruleForm.ticketTypeId,
        variant_type: ruleForm.variantType,
        price_mode: ruleForm.priceMode,
        discount_rate: fixed || amountDelta ? null : Number(ruleForm.discount) || null,
        ...(amountDelta ? { adjustment_amount_cent: Math.round(Number(ruleForm.amountYuan) * 100) } : {}),
        weekday_price_cent: fixed ? Math.round(Number(ruleForm.fixedYuan) * 100) : null,
        weekend_price_cent: fixed ? Math.round(Number(ruleForm.fixedYuan) * 100) : null,
        holiday_price_cent: fixed ? Math.round(Number(ruleForm.fixedYuan) * 100) : null,
        min_value: bound(ruleForm.min),
        max_value: bound(ruleForm.max),
        ...(group ? { eligibility_rule: { min_people: Number(ruleForm.minPeople), min_people_lower: Number(ruleForm.minPeopleLower),
          min_people_upper: Number(ruleForm.minPeopleUpper) } } : {}),
      });
      // 第十八批 AS 段 297-R4（第十八批裁决 63、61）：已上架跨域组合通票的派生价只存进规则草稿版（后端回 draft），提交审批获批后生效。
      if (saved?.status === "draft") {
        setActionResult({ action: "ticket_price_rule_staged", ticketTypeId: ruleForm.ticketTypeId,
          note: `${DRAFT_VERSION_NOTE}；请在「② 组合式套票配置」选这张票，到规则版本区提交审批` });
        // ② 已选这张票时当场重读规则版本（重选同一项不触发 change），草稿版与「提交审批」随即出现。
        if (ruleForm.ticketTypeId === comboTicketId) void loadRuleVersions(comboTicketId);
      } else {
        setActionResult({ action: "ticket_price_rule_created", variantType: ruleForm.variantType });
      }
      reload();
    } catch (err) {
      setGlobalError(err instanceof Error ? err.message : "新建派生价失败");
    }
  }

  // ---- 组合式配置策略编排 ----
  function merchantName(id: string): string {
    return merchants.find((m) => m.id === id)?.merchantName ?? id;
  }
  // 选中酒吧后按需拉该吧商品（一家拉一次；读失败降级为空，不阻断本页）。
  const loadBarProducts = React.useCallback(async (merchantId: string) => {
    if (!merchantId || barProducts[merchantId]) return;
    const rows = await api
      .get<unknown>(`/api/v1/bar/catalog/products?bar_id=${encodeURIComponent(merchantId)}`)
      .catch(() => []);
    setBarProducts((prev) => ({ ...prev, [merchantId]: toRows<BarProductRow>(rows) }));
  }, [api, barProducts]);

  // 票面赠酒清单：选中通票后拉一次，配置完再刷新。
  const loadGiftCoverage = React.useCallback(async (ticketTypeId: string) => {
    if (!ticketTypeId) { setGiftCoverage([]); return; }
    const rows = await api
      .get<unknown>(`/api/v1/ticketing/ticket-types/${encodeURIComponent(ticketTypeId)}/gift-coverage`)
      .catch(() => ({ items: [] }));
    setGiftCoverage(toRows<GiftCoverageRow>(rows));
  }, [api]);

  // 215-R2 最低赠酒杯数：选中通票后拉一次，回显到三个输入框。
  const loadGiftFloor = React.useCallback(async (ticketTypeId: string) => {
    setGiftFloorError("");
    if (!ticketTypeId) { setGiftFloor(null); return; }
    const row = await api
      .get<GiftFloorRow>(`/api/v1/ticketing/ticket-types/${encodeURIComponent(ticketTypeId)}/min-gift-cups`)
      .catch(() => null);
    setGiftFloor(row);
  }, [api]);

  // 215-R2 保存最低赠酒杯数（ENUM:34「须同时配置上下限」）：三个值都填才发；已上架通票跌破新下限后端退回草稿，刷新票种列表。
  async function saveGiftFloor() {
    if (!comboTicketId) { setGiftFloorError("请先选择要配置的通票。"); return; }
    if (!floorCups.trim() || !floorLower.trim() || !floorUpper.trim()) {
      setGiftFloorError("最低赠酒杯数须与其下限、上限同时填写。");
      return;
    }
    setGiftFloorError("");
    try {
      const saved = await api.put<GiftFloorRow>(`/api/v1/ticketing/ticket-types/${encodeURIComponent(comboTicketId)}/min-gift-cups`, {
        idempotency_key: crypto.randomUUID(),
        min_gift_cups: Number(floorCups),
        min_gift_cups_lower: Number(floorLower),
        min_gift_cups_upper: Number(floorUpper),
      });
      setGiftFloor(saved);
      setActionResult({ action: "ticket_type_min_gift_cups_saved", ticketTypeId: comboTicketId, minGiftCups: saved?.minGiftCups, note: DRAFT_VERSION_NOTE });
      void loadRuleVersions(comboTicketId);
      reload();
    } catch (err) {
      setGiftFloorError(err instanceof Error ? err.message : "最低赠酒杯数保存失败");
    }
  }

  // V369 定价核算：选中通票后拉一次，配完权益/改完价再刷新。运营看到的和发布闸判的是同一份计算。
  const loadPriceCheck = React.useCallback(async (ticketTypeId: string) => {
    if (!ticketTypeId) { setPriceCheck(null); return; }
    const row = await api
      .get<PriceCheckRow>(`/api/v1/ticketing/ticket-types/${encodeURIComponent(ticketTypeId)}/price-check`)
      .catch(() => null);
    setPriceCheck(row);
  }, [api]);

  // 第十八批 AJ 段 236-R5② 票种规则版本：选中通票后拉一次，发布、提交、撤回与各处保存后再刷新（读失败按没有版本显示）。
  const loadRuleVersions = React.useCallback(async (ticketTypeId: string) => {
    if (!ticketTypeId) { setRuleVersions([]); return; }
    const rows = await api
      .get<unknown>(`/api/v1/ticketing/ticket-types/${encodeURIComponent(ticketTypeId)}/rule-versions`)
      .catch(() => ({ items: [] }));
    setRuleVersions(toRows<RuleVersionRow>(rows));
  }, [api]);

  const comboTicket = tickets.find((t) => t.id === comboTicketId);
  const effectiveVersion = ruleVersions.find((v) => v.status === "effective") ?? null;
  // 每个票种至多一份未结版本（草稿或待审）。
  const openVersion = ruleVersions.find((v) => v.status === "draft" || v.status === "pending_review") ?? null;
  const currentVersions = [effectiveVersion, openVersion].filter((v): v is RuleVersionRow => v != null);
  const historyVersions = ruleVersions.filter((v) => v.status === "superseded" || v.status === "withdrawn");
  // 236-R5③：票种已上架且有未结版本时，定价核算、改价与最低赠酒杯数读草稿版；其余照旧读现表（未上架票种的现表本就是草稿）。
  const draftVersion = comboTicket?.status === "published" ? openVersion : null;
  const shownCheck = draftVersion ? draftVersion.priceCheck : priceCheck;
  const shownFloor = React.useMemo<GiftFloorRow | null>(() => (draftVersion
    ? { minGiftCups: draftVersion.minGiftCups ?? 1, minGiftCupsLower: draftVersion.minGiftCupsLower, minGiftCupsUpper: draftVersion.minGiftCupsUpper }
    : giftFloor), [draftVersion, giftFloor]);
  // 改价与最低赠酒杯数表单回显所读的那一份（现表或草稿版），读到新数据才回显。
  React.useEffect(() => {
    if (!shownCheck) return;
    setPricingDiscount(String(shownCheck.comboDiscountRate ?? 100));
    setPricingWeekday(shownCheck.filledPriceCent == null ? "" : (shownCheck.filledPriceCent / 100).toFixed(2));
  }, [shownCheck]);
  React.useEffect(() => {
    setFloorCups(shownFloor ? String(shownFloor.minGiftCups) : "");
    setFloorLower(shownFloor?.minGiftCupsLower == null ? "" : String(shownFloor.minGiftCupsLower));
    setFloorUpper(shownFloor?.minGiftCupsUpper == null ? "" : String(shownFloor.minGiftCupsUpper));
  }, [shownFloor]);

  // 运营边填边看：填的这个数离系统算出的售价差多少、超没超允许误差（提交前就知道，不用等报错）。
  const pricingLiveDiffCent = React.useMemo(() => {
    if (!shownCheck || pricingWeekday.trim() === "") return null;
    const filled = Math.round(Number(pricingWeekday) * 100);
    if (!Number.isFinite(filled)) return null;
    const rate = Number(pricingDiscount);
    const computed = Number.isFinite(rate)
      ? Math.round(shownCheck.componentTotalCent * rate / 100)
      : shownCheck.computedPriceCent;
    return { filled, computed, diff: filled - computed };
  }, [shownCheck, pricingWeekday, pricingDiscount]);

  // V369 改售价／折扣：保存当场比对允许误差，超出后端直接拒（前端提示与后端同一口径）。
  async function savePricing() {
    if (!comboTicketId) { setPricingError("请先选择要配置的通票。"); return; }
    if (!pricingReason.trim()) { setPricingError("改价理由必填（只做必填校验，不保存）。"); return; }
    setPricingError("");
    setPricingBusy(true);
    try {
      await api.put(`/api/v1/ticketing/ticket-types/${encodeURIComponent(comboTicketId)}/pricing`, {
        idempotency_key: crypto.randomUUID(),
        reason: pricingReason.trim(),
        combo_discount_rate: Number(pricingDiscount || "100"),
        weekday_price_cent: pricingWeekday.trim() ? Math.round(Number(pricingWeekday) * 100) : null,
        weekend_price_cent: pricingWeekend.trim() ? Math.round(Number(pricingWeekend) * 100) : null,
        holiday_price_cent: pricingHoliday.trim() ? Math.round(Number(pricingHoliday) * 100) : null,
      });
      setActionResult({ action: "ticket_type_pricing_updated", ticketTypeId: comboTicketId, note: DRAFT_VERSION_NOTE });
      await loadPriceCheck(comboTicketId);
      void loadRuleVersions(comboTicketId);
      reload();
    } catch (err) {
      setPricingError(err instanceof Error ? err.message : "改售价失败");
    } finally {
      setPricingBusy(false);
    }
  }

  function updateBarLine(index: number, patch: Partial<BarLine>) {
    setBarLines(barLines.map((l, i) => (i === index ? { ...l, ...patch } : l)));
    if (patch.merchantId) void loadBarProducts(patch.merchantId);
  }

  function addBarLine() {
    const merchantId = merchants.find(canJoinTicket)?.id ?? "";
    setBarLines([...barLines, { merchantId, kind: "gift_drink", totalTimes: "1", valueYuan: "", barItemRef: "", costBearer: "", applicationId: "" }]);
    if (merchantId) void loadBarProducts(merchantId);
  }
  function addDiningLine() {
    setDiningLines([...diningLines, { merchantId: merchants.find(canJoinTicket)?.id ?? "", valueYuan: "", discount: "", catalogCode: "", costBearer: "", totalTimes: "1", applicationId: "" }]);
  }

  // 创建单条权益模板并绑定到目标通票。merchantId 必填（后端强制）。
  async function createAndBind(payload: {
    name: string;
    entitlementType: string;
    totalTimes: number;
    valueCent: number | null;
    merchantId: string;
    // 批10/E：内部结算价收编进 SKU 目录——此处只挂目录条目引用；专属餐厅商户(可选，仅餐饮传)。核销按目录生效价全额归餐厅。
    catalogItemCode?: string | null;
    exclusiveMerchantId?: string | null;
    // 酒水兑换：提供方商品（成本按该商品的内部结算价与这家酒吧结算）。
    barItemRef?: string | null;
    // 第十八批 CC 段 399-R3：游乐权益指定的游乐项目；其余传 null。
    amusementProjectId?: string | null;
    // S11 票面原价（分）：这份权益在票面上值多少钱，决定客人这笔钱按什么比例分给它所属的业态。
    //   免费/赠送填 0（不分钱，成本另按内部结算价与提供方结算）。与内部结算价是两条价线，不可互相顶替。
    componentPriceCent: number;
    // V376 成本承担方：赠送权益（票面价 0 的提供方兑付类）必填，漏标后端拒保存；非赠送类传 null。
    costBearer?: string | null;
    // 第十八批 BV 段 264-R4：商户让利型所选的让利申请；其余传 null。
    concessionApplicationId?: string | null;
  }, ticketTypeId: string) {
    const tpl = await api.post<{ id: string }>("/api/v1/ticketing/entitlement-templates", {
      idempotency_key: crypto.randomUUID(),
      name: payload.name,
      entitlement_type: payload.entitlementType,
      default_total_times: payload.totalTimes,
      default_value_cent: payload.valueCent,
      status: "active",
      merchant_id: payload.merchantId,
      catalog_item_code: payload.catalogItemCode ?? null,
      exclusive_merchant_id: payload.exclusiveMerchantId ?? null,
      bar_item_ref: payload.barItemRef ?? null,
      amusement_project_id: payload.amusementProjectId ?? null,
    });
    await api.post(`/api/v1/ticketing/ticket-types/${ticketTypeId}/entitlements`, {
      idempotency_key: crypto.randomUUID(),
      entitlement_template_id: tpl.id,
      quantity: 1,
      total_times: payload.totalTimes,
      num_people: 1,
      component_price_cent: payload.componentPriceCent,
      // V376：赠送权益必须标成本承担方（商户让利型/平台出资型），漏标后端拒保存/拒发布。
      cost_bearer: payload.costBearer ?? null,
      concession_application_id: payload.concessionApplicationId ?? null,
    });
  }

  async function submitCombo() {
    if (!comboTicketId) {
      setComboError("请先选择要配置的通票。");
      return;
    }
    const chosenProjects = projects.filter((p) => selectedProjects[p.id]);
    if (barLines.length === 0 && chosenProjects.length === 0 && diningLines.length === 0) {
      setComboError("至少选择一个酒吧权益、游乐设施或餐饮/零售项。");
      return;
    }
    // 酒水兑换必须指明是哪件商品：成本按该商品的内部结算价与这家酒吧结算，不指明就没法结账。
    const missingProduct = barLines.find((line) => line.merchantId && line.kind === "gift_drink" && !line.barItemRef);
    if (missingProduct) {
      setComboError(`${merchantName(missingProduct.merchantId)} 的酒水兑换请选择赠送的商品。`);
      return;
    }
    // V376：赠送权益（票面价 0）必须标成本承担方——这杯酒/这份赠品的成本谁出，漏标后端也会拒。
    const missingBarBearer = barLines.find((line) =>
      line.merchantId && line.kind === "gift_drink" && !(Number(line.valueYuan) > 0) && !line.costBearer);
    if (missingBarBearer) {
      setComboError(`${merchantName(missingBarBearer.merchantId)} 的酒水兑换是赠送权益，请选择成本承担方（商户让利型/平台出资型）。`);
      return;
    }
    const missingDiningBearer = diningLines.find((line) =>
      line.merchantId && !(Number(line.valueYuan) > 0) && !line.costBearer);
    if (missingDiningBearer) {
      setComboError(`${merchantName(missingDiningBearer.merchantId)} 的餐饮/零售项是纯赠送（价格 0），请选择成本承担方（商户让利型/平台出资型）。`);
      return;
    }
    // 第十八批 BV 段 264-R4（第十八批裁决 78）：商户让利型须选让利申请，一份申请只用于一项权益（组合逐行先建模板再绑定，后端只能挡在半途，这里整体先拦）。
    const concessionLines = [
      ...barLines.filter((line) => line.merchantId && line.kind === "gift_drink" && line.costBearer === "merchant_concession"),
      ...diningLines.filter((line) => line.merchantId && line.costBearer === "merchant_concession"),
    ];
    const missingApplication = concessionLines.find((line) => !line.applicationId);
    if (missingApplication) {
      setComboError(`${merchantName(missingApplication.merchantId)} 选了商户让利型，请选择该商户已在商户专区提交并确认的让利申请。`);
      return;
    }
    if (new Set(concessionLines.map((line) => line.applicationId)).size < concessionLines.length) {
      setComboError("同一份让利申请只能用于一项权益。");
      return;
    }
    setComboError("");
    setComboBusy(true);
    try {
      // 第十八批 AJ 段 236-R5⑧：先按原顺序把三段收成写入任务（paid＝该行写入的各业态价格大于 0），再按需预判、改序后逐条写入。
      const tasks: Array<{ paid: boolean; merchantId: string; run: () => Promise<void> }> = [];
      // 酒吧权益：每行一条模板（gift_drink=酒水兑换 / admission=入场资格），绑定该商户。
      for (const line of barLines) {
        if (!line.merchantId) continue;
        const kindLabel = BAR_ENTITLEMENT_KINDS.find((k) => k.value === line.kind)?.label ?? line.kind;
        // 票面原价 = 这一行填的价格；赠送/免费的留空即 0（不参与分钱）。
        const componentPriceCent = line.valueYuan.trim() ? Math.round(Number(line.valueYuan) * 100) : 0;
        tasks.push({ paid: componentPriceCent > 0, merchantId: line.merchantId, run: () => createAndBind({
          name: `${merchantName(line.merchantId)} · ${kindLabel}`,
          entitlementType: line.kind,
          totalTimes: Number(line.totalTimes) || 1,
          valueCent: line.valueYuan.trim() ? Math.round(Number(line.valueYuan) * 100) : null,
          merchantId: line.merchantId,
          barItemRef: line.kind === "gift_drink" ? line.barItemRef : null,
          componentPriceCent,
          // V376：酒水兑换的成本承担方（赠送时必选，上方已前置拦）。入场资格无此概念。
          costBearer: line.kind === "gift_drink" ? (line.costBearer || null) : null,
          concessionApplicationId: line.kind === "gift_drink" && line.costBearer === "merchant_concession" ? line.applicationId : null,
        }, comboTicketId) });
      }
      // 游乐设施：每个项目一条 amusement 类权益模板（指定该项目）+ 绑定通票 + 收紧项目核销绑定。提供方取项目经营商户（399-R3；BSM:783「联合通票里的权益可分属不同商户，各自核销、各自结算。」）。
      // 游乐票面原价：游乐份额就是按它在整票里的占比分给游乐公司的，留空即 0=不分。
      const amusementPriceCent = amusementPriceYuan.trim() ? Math.round(Number(amusementPriceYuan) * 100) : 0;
      for (const project of chosenProjects) {
        tasks.push({ paid: amusementPriceCent > 0, merchantId: project.merchantId, run: async () => {
          await createAndBind({
            name: `${project.projectName} · 游乐`,
            entitlementType: "amusement",
            totalTimes: Number(projectTimes) || 1,
            valueCent: null,
            merchantId: project.merchantId,
            amusementProjectId: project.id,
            componentPriceCent: amusementPriceCent,
          }, comboTicketId);
          // 项目↔权益类型绑定（V082）：配置后该项目核销收紧为「仅接受 amusement 类权益」。
          await api.post(`/api/v1/amusement/projects/${project.id}/entitlements`, {
            idempotency_key: crypto.randomUUID(),
            entitlement_type: "amusement",
          }).catch(() => undefined); // 已绑定（唯一键冲突）时忽略。
        } });
      }
      // 餐饮/零售权益：每行一条权益模板，所选商户业态为零售时 entitlement_type='retail'（零售券），其余 'dining'（餐饮券）（217-R1，ENUM:36）。
      //   价格(面值,可0)→default_value_cent；内部结算价→agreement_price_cent；专属餐厅→exclusive_merchant_id。
      //   核销结算全额按内部结算价归该餐厅(§6.4 不分摊)，不把折扣/面值当结算价乱记。折扣仅记入名称备注(售卖口径，不影响结算)。
      for (const line of diningLines) {
        if (!line.merchantId) continue;
        const discountNote = line.discount.trim() ? ` · ${line.discount}折` : "";
        const retail = merchants.find((m) => m.id === line.merchantId)?.merchantType === "retail";
        // 票面原价 = 这一行填的价格（0=纯赠送，不参与分钱）。内部结算价是另一条线，不能拿来当票面原价。
        const componentPriceCent = line.valueYuan.trim() ? Math.round(Number(line.valueYuan) * 100) : 0;
        tasks.push({ paid: componentPriceCent > 0, merchantId: line.merchantId, run: () => createAndBind({
          name: `${merchantName(line.merchantId)} · ${retail ? "零售" : "餐饮"}${discountNote}`,
          entitlementType: retail ? "retail" : "dining",
          totalTimes: Number(line.totalTimes) || 1,
          // 价格(面值)可为 0：留空=0（纯赠送/兑换）。
          valueCent: componentPriceCent,
          merchantId: line.merchantId,
          // 批10/E：内部结算价唯一可编辑处 = 内部结算 SKU 目录；此处只挂目录条目引用（留空=未配价）。
          catalogItemCode: line.catalogCode.trim() || null,
          // 专属餐厅商户：使核销结算全额归该餐厅、不进池分摊。
          exclusiveMerchantId: line.merchantId,
          componentPriceCent,
          // V376：纯赠送（价格 0）的餐饮项必须标成本承担方（上方已前置拦）；有价格的选填。
          costBearer: line.costBearer || null,
          concessionApplicationId: line.costBearer === "merchant_concession" ? line.applicationId : null,
        }, comboTicketId) });
      }
      // 236-R5⑧（第十八批裁决 62「已上架的非跨域票一律不许加别的经营域收费权益，要做跨域组合通票就另建票种」）：已上架、非单店、没有生效版（即不是
      //   跨域组合通票）的票逐条写入时，可能先被 V369／215-R1 退回草稿、其后各行再写进别域收费权益，绕过「另建票种」。写入前现取规则版本，本次有价行
      //   已分属两个及以上主管公司的整体拦下、不发任何请求；否则有价行先写——第一条有价行写入时票仍为已上架，由后端按裁决 62 判定。零元行不参与。
      const ticket = tickets.find((row) => row.id === comboTicketId);
      let ordered = tasks;
      if (ticket?.status === "published" && !ticket.barId) {
        const versions = await api
          .get<unknown>(`/api/v1/ticketing/ticket-types/${encodeURIComponent(comboTicketId)}/rule-versions`)
          .catch(() => ({ items: [] }));
        if (!toRows<RuleVersionRow>(versions).some((v) => v.status === "effective")) {
          const companies = new Set(tasks.filter((task) => task.paid).map((task) =>
            FORMAT_COMPANIES[merchants.find((m) => m.id === task.merchantId)?.merchantType ?? ""]).filter(Boolean));
          if (companies.size >= 2) {
            setComboError("已上架的票不能加别的经营域收费权益；要做跨域组合通票请另建票种（新建票种时勾选「先存为草稿、不立即上架」，配齐组合后在票种行点「发布」提交审批）");
            return;
          }
          ordered = [...tasks.filter((task) => task.paid), ...tasks.filter((task) => !task.paid)];
        }
      }
      for (const task of ordered) await task.run();
      setActionResult({
        action: "pass_config_strategy_composed",
        ticketTypeId: comboTicketId,
        bars: barLines.length,
        amusementProjects: chosenProjects.length,
        dining: diningLines.length,
        // 236-R5④：已上架跨域组合通票的改动进草稿版（第十八批裁决 61）；其余已上架通票照 V369／215-R1 退回草稿，补齐后用票种行「发布」重新上架。
        // 第十八批 BP 段 300-R2（第十八批裁决 74）：未挂酒吧的已上架票都进草稿版；已上架的单一酒吧门票改了组成后售价对不上照 V369 退回草稿。
        note: "已上架的未挂酒吧的票改动已存入草稿版，旧版照常售卖，提交审批获批后自动换成新版；已上架的单一酒吧门票改了组成后售价对不上的会退回草稿，补齐后用票种行的「发布」重新上架。",
      });
      setBarLines([]);
      setSelectedProjects({});
      setDiningLines([]);
      void loadGiftCoverage(comboTicketId);
      void loadPriceCheck(comboTicketId);
      void loadRuleVersions(comboTicketId);
      reload();
    } catch (composeError) {
      setComboError(composeError instanceof Error ? composeError.message : "组合配置失败");
    } finally {
      setComboBusy(false);
    }
  }

  // 第十八批 AJ 段 236-R5② 已上架跨域组合通票的草稿版提交审批：走发布接口，后端用草稿内容跑全部发布闸后提交项目之上的平台权限审批，票保持上架、旧版照卖。
  async function submitRuleVersion() {
    if (!ruleSubmitReason.trim()) { setGlobalError("发布理由必填"); return; }
    setGlobalError(null);
    try {
      const submitted = await api.post<PoolOverflowSaved>(`/api/v1/ticketing/ticket-types/${encodeURIComponent(comboTicketId)}/publish`, {
        idempotency_key: crypto.randomUUID(),
        reason: ruleSubmitReason.trim(),
        final_approver_id: ruleSubmitApprover.trim() || null,
      });
      // 297-R4（BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」）：最高权限本人提交即生效。
      setActionResult(isMaster
        ? { action: "ticket_type_rule_version_applied", ticketTypeId: comboTicketId, note: "最高权限本人发起，新版已直接生效" }
        : { action: "ticket_type_rule_version_submitted", ticketTypeId: comboTicketId, note: "已提交审批，获批后自动换成新版" });
      setRuleSubmitReason("");
      setPoolOverflow(poolOverflowSaved(submitted, "ticket_rule_version"));
      await loadRuleVersions(comboTicketId);
      // 297-R3：最高权限本人提交即生效会改现表，派生价列表、票种价格与状态、定价核算、最低赠酒杯数与票面赠酒清单一并重读。
      void loadPriceCheck(comboTicketId);
      void loadGiftFloor(comboTicketId);
      void loadGiftCoverage(comboTicketId);
      reload();
    } catch (err) {
      setGlobalError(err instanceof Error ? err.message : "提交审批失败");
    }
  }

  // 236-R5② 放弃草稿版或撤回待审提交（待审的同时作废复核单），现表不变、旧版照卖。
  async function withdrawRuleVersion(pending: boolean) {
    const reason = window.prompt(pending ? "撤回提交理由：" : "放弃草稿理由：");
    if (reason === null) return;
    if (!reason.trim()) { setGlobalError("理由必填"); return; }
    setGlobalError(null);
    try {
      await api.post(`/api/v1/ticketing/ticket-types/${encodeURIComponent(comboTicketId)}/rule-versions/withdraw`, {
        idempotency_key: crypto.randomUUID(),
        reason: reason.trim(),
      });
      setActionResult({ action: "ticket_type_rule_version_withdrawn", ticketTypeId: comboTicketId });
      void loadGiftFloor(comboTicketId);
      await loadRuleVersions(comboTicketId);
    } catch (err) {
      setGlobalError(err instanceof Error ? err.message : "撤回失败");
    }
  }

  // 236-R5② 规则版本表：每列一版（生效版与未结版本并列看差异），行是版本内容（BSM:754 凑整差额与各域分摊；BSM:1754 每项权益的实际提供方）。
  function ruleVersionTable(versions: RuleVersionRow[], testId: string) {
    const rows: Array<[string, (v: RuleVersionRow) => React.ReactNode]> = [
      ["状态", (v) => formatBusinessStatus(v.status)],
      ["平日价（填的售价）", (v) => `¥${yuan(v.weekdayPriceCent)}`],
      ["周末价", (v) => `¥${yuan(v.weekendPriceCent)}`],
      ["节假日价", (v) => `¥${yuan(v.holidayPriceCent)}`],
      ["票种折扣", (v) => `${String(v.comboDiscountRate ?? 100)}%`],
      ["各业态价格合计", (v) => `¥${yuan(v.componentTotalCent)}`],
      ["系统算出售价", (v) => `¥${yuan(v.computedPriceCent)}`],
      ["凑整差额", (v) => (v.roundingDiffCent == null ? "—" : `¥${yuan(v.roundingDiffCent)}`)],
      ["各域分摊", (v) => v.domainAllocations.map((d) => (
        <div key={d.domain}>{`${d.domainName ?? d.domain}：业态价格合计 ¥${yuan(d.componentTotalCent)}，折扣分摊 ¥${yuan(d.discountShareCent)}，`
          + `凑整分摊 ¥${yuan(d.roundingShareCent)}`}</div>
      ))],
      ["权益组成", (v) => v.entitlements.map((e) => (
        <div key={e.bindingId}>{`${e.templateName ?? "—"}（提供方 ${e.providerMerchantName ?? "—"}，${formatBusinessStatus(e.businessFormat ?? "—")}，`
          + `${e.quantity} 份、每份 ${e.totalTimes} 次、${e.numPeople} 人，业态价格 ¥${yuan(e.componentPriceCent)}，`
          + `出资方 ${COST_BEARER_OPTIONS.find((o) => o.value === e.costBearer)?.label.split("（")[0] ?? "—"}）`}</div>
      ))],
      // 297-R4：派生价（人群 · 按基础价折扣或固定价三档 · 渠道）与动态价（规则名 · 生效期 · 渠道 · 加减 · 优先级），空写「无」。
      ["派生价规则", (v) => (v.priceRules.length === 0 ? "无" : v.priceRules.map((p) => (
        <div key={p.id}>{`${VARIANT_LABELS[p.variantType] ?? p.variantType} · ${p.priceMode === "fixed_price"
          ? `固定价 平日 ¥${yuan(p.weekdayPriceCent)}、周末 ¥${yuan(p.weekendPriceCent)}、节假日 ¥${yuan(p.holidayPriceCent)}`
          : p.priceMode === "amount_delta" ? `按基础价${priceModeValue(p)}`
          : `按基础价 ${String(p.discountRate ?? "—")}%`}${priceBounds(p)} · ${p.channelId ? formatBusinessStatus(p.channelId) : "全部渠道"}`}</div>
      )))],
      ["动态价规则", (v) => (v.dynamicPricingRules.length === 0 ? "无" : v.dynamicPricingRules.map((d) => (
        <div key={d.id}>{`${d.ruleName} · ${d.effectiveFrom}～${d.effectiveTo} · ${d.salesChannel ? formatBusinessStatus(d.salesChannel) : "全部渠道"} · `
          + `${dynamicConditions(d.conditionRule) ? `${dynamicConditions(d.conditionRule)} · ` : ""}${dynamicAdjustment(d)} · 优先级 ${d.priority}`}</div>
      )))],
      ["最低赠酒杯数", (v) => (v.minGiftCups == null ? "出厂 1 杯"
        : `${v.minGiftCups} 杯（下限 ${v.minGiftCupsLower ?? "—"} 杯、上限 ${v.minGiftCupsUpper ?? "—"} 杯）`)],
    ];
    return (
      <div className="admin-table-scroll">
        <table className="admin-table" data-testid={testId}>
          <thead><tr><th>版本</th>{versions.map((v) => <th key={v.id}>{`第 ${v.versionNo} 版`}</th>)}</tr></thead>
          <tbody>
            {rows.map(([label, cell]) => (
              <tr key={label}><th>{label}</th>{versions.map((v) => <td key={v.id}>{cell(v)}</td>)}</tr>
            ))}
          </tbody>
        </table>
      </div>
    );
  }

  // #172(2026-07-19 拍板)：保存全场统一动态码刷新间隔（出示验证类二维码全场一套设置）。
  async function saveQrRefresh() {
    setGlobalError(null);
    try {
      const saved = await api.put<{ refreshIntervalSeconds?: number }>(
        "/api/v1/ticketing/qr-refresh-config", { refreshIntervalSeconds: qrRefresh });
      setQrRefresh(Number(saved?.refreshIntervalSeconds) || qrRefresh);
      setActionResult({ action: "qr_refresh_config_updated", refreshIntervalSeconds: qrRefresh });
    } catch (err) {
      setGlobalError(err instanceof Error ? err.message : "动态码刷新间隔保存失败");
    }
  }

  return (
    <section data-testid="ticketing-policies-page">
      <AdminPageHeader
        title="票务策略"
        description="票种/通票、权益、适用范围与派生价规则全部在此配置：先建票种并发布，再用「组合式配置策略」给通票配同一经营域的权益；要做跨经营域（酒吧/游乐/餐饮等）的组合通票，新建票种时勾选「先存为草稿、不立即上架」，用「组合式配置策略」配齐后在票种行点「发布」提交审批，获批即上架；最后配派生价（新人/学生/多人/渠道/会员）。"
      />

      {poolOverflow ? <PoolOverflowApply api={api} effectivePermissions={effectivePermissions} user={user} target={poolOverflow}
        permissions={poolOverflow.changeType === "ticket_price_rule_unarchive" ? CATALOG_KINDS["price-rules"].manage : MANAGE}
        onChanged={() => setPoolNonce((n) => n + 1)} /> : null}
      {focusObjectId && (
        <div className="admin-state" data-testid="ticketing-policies-focus">已从下钻定位到票种：{focusObjectId}（下表高亮行）</div>
      )}
      <div className="admin-preview" data-testid="ticketing-workflow-guide">
        <strong>怎么用这一页（票务策略配置流程）：</strong>① 先在「票种 / 通票」建好票种并发布（要做跨经营域的组合通票，新建时勾选「先存为草稿、不立即上架」）→ ② 建「权益模板」（入场 / 酒水兑换 / 游乐等可复用的权益）→ ③ 用「通票组装」把票种绑上权益，或用「组合式套票配置」一次性给一张通票配好套票权益（已上架的票只能加同一经营域的收费权益；没挂酒吧的票发布要提交审批、获批即上架，上架后的改动存入草稿版、获批换成新版）→ ④ 最后配「派生价规则」（新人 / 学生 / 多人 / 渠道 / 会员的折扣或固定价）。切换下方标签逐步配置。
      </div>
      <div className="admin-preview" data-testid="ticketing-qr-refresh-config">
        <strong>动态验证码刷新间隔（全场统一）：</strong>
        凡「出示验证类」二维码（门票核销码 / 权益核销码 / 入场码 / 付款出示码）都按此间隔自动刷新——全场一套统一设置、以 5 秒为单位、最长 60 秒；截图 / 转发的旧码过间隔即作废。（纯「扫码打开链接」类二维码不受影响。）
        <div style={{ marginTop: 8 }}>
          <label>刷新间隔（秒）
            <select data-testid="ticket-qr-refresh-config-select" aria-label="动态验证码刷新间隔（秒）"
              value={String(qrRefresh)} onChange={(event) => setQrRefresh(Number(event.target.value))}>
              {QR_REFRESH_OPTIONS.map((s) => (
                <option key={s} value={s}>{s} 秒{s === 15 ? "（默认）" : ""}</option>
              ))}
            </select>
          </label>
          <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid="ticket-qr-refresh-config-save" onClick={() => void saveQrRefresh()}>
            保存刷新间隔
          </PermissionButton>
        </div>
      </div>
      <TicketExpiryReminderSection api={api} setActionResult={setActionResult} setGlobalError={setGlobalError} effectivePermissions={effectivePermissions} />
      <BarArrivalReminderSection api={api} setActionResult={setActionResult} setGlobalError={setGlobalError} effectivePermissions={effectivePermissions} />
      <TicketPaymentLimitSection api={api} setActionResult={setActionResult} setGlobalError={setGlobalError} effectivePermissions={effectivePermissions} />
      <Tabs
        type="card"
        data-testid="ticketing-tabs"
        items={[
          { key: "types", label: "① 票种 / 通票", forceRender: true, children: (<>
      <h3>票种 / 通票</h3>
      <label className="admin-inline-check" data-testid="ticket-catalog-show-archived">
        <input type="checkbox" checked={showArchived} onChange={(event) => setShowArchived(event.target.checked)} />
        显示已存档票种与派生价规则
      </label>
      <AdminDataState loading={loading} error={loadError} empty={false} onRetry={reload}>
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="ticket-types-table">
            <thead>
              <tr>
                <th>票种名称</th>
                <th>平日（元）</th>
                <th>周末（元）</th>
                <th>节假日（元）</th>
                <th>限量</th>
                <th>有效期</th>
                <th>可退</th>
                <th>单店酒吧</th>
                <th>状态</th>
                <th>存档状态</th>
                <th>操作</th>
                <th>详情</th>
              </tr>
            </thead>
            <tbody>
              {tickets.map((row) => (
                <tr key={row.id} data-testid={`ticket-type-${row.id}`}
                  className={`admin-row-clickable${focusObjectId === row.id ? " admin-row-selected" : ""}`} tabIndex={0}
                  onClick={() => openTicketTypeDetail(row)}
                  onKeyDown={(event) => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); openTicketTypeDetail(row); } }}>
                  <td>{row.ticketName}</td>
                  <td>{yuan(row.weekdayPriceCent)}</td>
                  <td>{yuan(row.weekendPriceCent)}</td>
                  <td>{yuan(row.holidayPriceCent)}</td>
                  <td>{row.stockQuantity ?? "不限"}</td>
                  <td>{row.validityDays ?? 1} 天</td>
                  <td>{row.refundable ? "可退" : <TicketRefundableRequest api={api} ticketTypeId={row.id} ticketName={row.ticketName} isMaster={isMaster} gate={merchantTicketGate(pricingScope, row.barId)}
                    effectivePermissions={effectivePermissions} setActionResult={setActionResult} onDone={reload} />}</td>
                  <td>{row.barId ? (merchants.find((m) => m.id === row.barId)?.merchantName ?? row.barId) : "通票"}</td>
                  <td>{TICKET_SALE_STATUS_LABELS[row.saleStatus ?? ""] ?? formatBusinessStatus(row.status)}</td>
                  <td>{archiveLabel(row)}</td>
                  <td onClick={(event) => event.stopPropagation()}>{catalogActions("ticket-types", row)}
                    <TicketTypeSaleSettings api={api} row={row} gate={merchantTicketGate(pricingScope, row.barId)} permissionsState={effectivePermissions} setActionResult={setActionResult} onDone={reload} /></td>
                  <td className="admin-row-detail-cell"><button type="button" className="admin-row-detail-btn" aria-label="查看票种详情" onClick={(event) => { event.stopPropagation(); openTicketTypeDetail(row); }}>查看详情</button></td>
                </tr>
              ))}
            </tbody>
          </table>
        </div>
      </AdminDataState>
      {/* 引导式流程 phase-2：新建票种入口按钮（权限门在入口），点击弹出分步引导。 */}
      <div className="admin-form-row">
        <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid="ticket-create-open" onClick={() => { setError(""); setCreateKey(crypto.randomUUID()); setDraftOnly(false); setCreateOpen(true); }}>
          ＋ 新建票种
        </PermissionButton>
      </div>
      <GuidedFlowModal
        open={createOpen}
        title="新建票种"
        testId="ticket-policy"
        submitTestId="ticket-publish"
        submitLabel={draftOnly ? "保存草稿" : "发布策略"}
        submitting={busy}
        submitBlockedHint={pricingGate(pricingScope, barId).disabledHint ?? projectHint(pricingScope, barId, projectId)}
        error={error}
        onClose={() => setCreateOpen(false)}
        onSubmit={() => void publish()}
        steps={[
          {
            title: "填写票种信息",
            description: "票种名称与平日/周末/节假日基础价必填（价格大于 0），限量可空表示不限。填完点下一步核对信息再发布。",
            validate: () => {
              if (!ticketName.trim()) return "票种名称必填。";
              if (!weekday || !weekend || !holiday) return "平日、周末、节假日基础价必须全部填写，缺少节假日价不可发布。";
              const prices: Record<string, number> = { 平日价: Number(weekday), 周末价: Number(weekend), 节假日价: Number(holiday) };
              const invalid = Object.entries(prices).find(([, value]) => !Number.isFinite(value) || value <= 0);
              return invalid ? `${invalid[0]}必须是大于 0 的数字。` : null;
            },
            content: (
              <>
                <label>票种名称<input data-testid="ticket-name" value={ticketName} onChange={(event) => setTicketName(event.target.value)} placeholder="票种名称" aria-label="票种名称" /></label>
                <label>平日价（元）<input data-testid="ticket-weekday-price" type="number" min={0} step="0.01" value={weekday} onChange={(event) => setWeekday(event.target.value)} placeholder="平日价" /></label>
                <label>周末价（元）<input data-testid="ticket-weekend-price" type="number" min={0} step="0.01" value={weekend} onChange={(event) => setWeekend(event.target.value)} placeholder="周末价" /></label>
                <label>节假日价（元）<input data-testid="ticket-holiday-price" type="number" min={0} step="0.01" value={holiday} onChange={(event) => setHoliday(event.target.value)} placeholder="节假日价" /></label>
                <label>票种折扣（%，100=不打折）<input data-testid="ticket-combo-discount" type="number" min={0} max={100} step="0.01" value={createDiscount} onChange={(event) => setCreateDiscount(event.target.value)} placeholder="100" aria-label="票种折扣" /></label>
                <label>限量<input data-testid="ticket-stock" type="number" min={0} value={stock} onChange={(event) => setStock(event.target.value)} placeholder="限量（可空=不限）" aria-label="限量" /></label>
                <label>有效期（天）
                  <select data-testid="ticket-validity-days" aria-label="有效期（天）" value={validityDays} onChange={(event) => setValidityDays(event.target.value)}>
                    <option value="1">当日（1天）</option>
                    <option value="7">周票（7天）</option>
                    <option value="30">月票（30天）</option>
                    <option value="365">年票（365天）</option>
                  </select>
                </label>
                <label>票种分类
                  <select data-testid="ticket-category" aria-label="票种分类" value={ticketCategory} onChange={(event) => setTicketCategory(event.target.value)}>
                    <option value="standard">标准票</option>
                    <option value="new_person">新人票</option>
                    <option value="student">学生票</option>
                  </select>
                </label>
                <label>单店票绑定酒吧（可空=通票）
                  <select data-testid="ticket-bar-select" aria-label="单店票绑定酒吧" value={barId} disabled={Boolean(user.merchantId)} onChange={(event) => setBarId(event.target.value)}>
                    {user.merchantId ? <option value={user.merchantId}>{ownBarName}</option> : <>
                      <option value="">不绑定（通票）</option>
                      {merchants.filter((m) => m.merchantType === "bar").map((m) => (
                        <option key={m.id} value={m.id}>{m.merchantName}</option>
                      ))}
                    </>}
                  </select>
                </label>
                <TicketTypeProjectField scope={pricingScope} barId={barId} value={projectId} onChange={setProjectId} />
                <div data-testid="ticket-derived-preview" className="admin-preview">
                  新人票、学生票、多人票、渠道价、会员价在下方「派生价规则」区配置：按基础价折扣派生或固定价。
                </div>
              </>
            ),
          },
          {
            // 236-R5⑦：标题固定（GuidedFlowModal 以标题作该步 key，标题一变该步整块重挂），说明按「先存为草稿」切换。
            title: "绑定权益并发布，或先存为草稿",
            description: draftOnly
              ? "只建草稿票，不绑权益、不上架：到「组合式套票配置」配齐各业态权益与价格、在「定价核算」核对售价，再在票种行点「发布」提交审批。"
              : "公开可售的票必须能出票：至少绑定一个权益模板，填写发布理由后上架；没挂酒吧的票还要填最终审批人，提交审批、获批即上架。同一经营域的分项权益可发布后在「组合式套票配置」补充；要做跨域组合通票请勾选「先存为草稿、不立即上架」。",
            validate: () => {
              if (draftOnly) return null;
              if (!createTemplateId) return "必须选择一个权益模板。";
              if (!publishReason.trim()) return "发布理由必填。";
              if (needsApprover && !finalApprover.trim()) return "没挂酒吧的票发布须填最终审批人用户编号。";
              return null;
            },
            content: (
              <>
                <label>
                  <input data-testid="ticket-create-draft-only" type="checkbox" checked={draftOnly} onChange={(event) => setDraftOnly(event.target.checked)} aria-label="先存为草稿、不立即上架" />
                  先存为草稿、不立即上架
                </label>
                {draftOnly ? null : (
                  <>
                    <label>权益模板（必选）
                      <select data-testid="ticket-create-template" aria-label="权益模板" value={createTemplateId} onChange={(event) => setCreateTemplateId(event.target.value)}>
                        <option value="">选择权益模板</option>
                        {templates.filter((t) => !t.archivedAt).map((t) => (
                          <option key={t.id} value={t.id}>{t.name}</option>
                        ))}
                      </select>
                    </label>
                    <label>发布理由（必填）<input data-testid="ticket-publish-reason" value={publishReason} onChange={(event) => setPublishReason(event.target.value)} placeholder="如：暑期档新票上架" aria-label="发布理由" /></label>
                    {needsApprover ? <TicketFinalApproverField value={finalApprover} onChange={setFinalApprover} /> : null}
                  </>
                )}
              </>
            ),
          },
        ]}
        summary={[
          { label: "票种名称", value: ticketName.trim() || "未填写" },
          { label: "平日价（元）", value: weekday || "未填写" },
          { label: "周末价（元）", value: weekend || "未填写" },
          { label: "节假日价（元）", value: holiday || "未填写" },
          { label: "限量", value: stock.trim() || "不限" },
          { label: "有效期（天）", value: validityDays },
          { label: "票种分类", value: TICKET_CATEGORY_LABELS[ticketCategory] ?? "标准票" },
          { label: "单店酒吧", value: barId ? (barId === user.merchantId ? ownBarName : merchants.find((m) => m.id === barId)?.merchantName ?? barId) : "通票" },
          ...(projectId ? [{ label: "所属综合体", value: pricingScope?.projects?.find((p) => p.projectId === projectId)?.projectName ?? projectId }] : []),
          ...(draftOnly ? [] : [
            { label: "权益模板", value: createTemplateId ? (templates.find((t) => t.id === createTemplateId)?.name ?? createTemplateId) : "未选择" },
            { label: "发布理由", value: publishReason.trim() || "未填写" },
          ]),
          { label: "建完是否上架", value: draftOnly ? "否，先存为草稿" : "是" },
        ]}
      />

          </>) },
          { key: "combo", label: "② 组合式套票配置", forceRender: true, children: (<>
      <h3>组合式配置策略（一次性给通票配跨酒吧/游乐/餐饮/零售的权益）</h3>
      <div className="admin-preview">
        选一张通票，勾选多个酒吧并为每个配权益（酒水兑换/次数/面值）、多选游乐设施、加餐饮/零售项（餐饮或零售商户/价格/折扣/内部结算价），点「组合配置到通票」一次性写入。
      </div>
      <div className="admin-inline-form" data-testid="pass-combo-form">
        <select aria-label="配置通票" data-testid="combo-ticket-select" value={comboTicketId} onChange={(event) => { setComboTicketId(event.target.value); void loadGiftCoverage(event.target.value); void loadGiftFloor(event.target.value); void loadPriceCheck(event.target.value); void loadRuleVersions(event.target.value); }}>
          <option value="">选择要配置的通票</option>
          {ownTickets(pricingScope, tickets).map((t) => (
            <option key={t.id} value={t.id}>{t.ticketName}</option>
          ))}
        </select>
      </div>

      {/* 第十八批 AJ 段 236-R5②（ENUM:32；BSM:754；第十八批裁决 61）：跨域组合通票规则版本——生效版与未结版本并列，提交审批、放弃草稿或撤回提交，历史版本列在下方。 */}
      <h4>规则版本</h4>
      {!comboTicketId ? null : ruleVersions.length === 0 ? (
        <div className="admin-preview" data-testid="rule-versions-empty">这张票没有规则版本（未挂酒吧的票提交发布审批后才有）。</div>
      ) : (
        <>
          {currentVersions.length > 0 ? ruleVersionTable(currentVersions, "rule-versions-table") : null}
          {openVersion ? (
            <div className="admin-preview" data-testid="rule-version-open-note">
              {[draftVersion ? "审批前不生效，旧版照常售卖" : "",
                openVersion.status === "draft" && openVersion.reviewId ? "上次提交已被驳回，已退回草稿" : "",
                openVersion.status === "pending_review" ? "审批中，须先撤回提交才能再改" : ""].filter(Boolean).join("；")}
              {openVersion.status === "pending_review" ? <PoolOverflowStatus api={api} changeType="ticket_rule_version" changeId={openVersion.id} nonce={poolNonce} /> : null}
            </div>
          ) : null}
          {openVersion ? (
            <div className="admin-inline-form" data-testid="rule-version-actions">
              {draftVersion?.status === "draft" ? (
                <>
                  <label>发布理由
                    <input aria-label="发布理由" data-testid="rule-version-submit-reason" value={ruleSubmitReason}
                      onChange={(event) => setRuleSubmitReason(event.target.value)} />
                  </label>
                  <label>最终审批人（用户编号）
                    <input aria-label="最终审批人" data-testid="rule-version-submit-approver" value={ruleSubmitApprover}
                      placeholder={isMaster ? "最高权限本人发起可不填，提交即生效" : "单一酒吧门票不用此处；酒吧通票、游乐票等填对应域主管公司的审批人；跨域组合通票填项目之上的平台审批人（用户编号，不是登录名）"}
                      onChange={(event) => setRuleSubmitApprover(event.target.value)} />
                  </label>
                  <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid="rule-version-submit"
                    onClick={() => void submitRuleVersion()}>提交审批</PermissionButton>
                </>
              ) : null}
              <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid="rule-version-withdraw"
                onClick={() => void withdrawRuleVersion(openVersion.status === "pending_review")}>
                {openVersion.status === "pending_review" ? "撤回提交" : "放弃草稿"}
              </PermissionButton>
            </div>
          ) : null}
          {historyVersions.length > 0 ? ruleVersionTable(historyVersions, "rule-versions-history") : null}
        </>
      )}

      <h4 data-testid="combo-price-check-title">定价核算{draftVersion ? "（草稿版）" : ""}（系统算出售价对比你填的售价）</h4>
      <div className="admin-preview">
        通票的售价不用自己拍脑袋：各业态价格加起来、再按票种折扣打一下，系统就算出该卖多少。
        你可以在这个数上下调一点凑个好卖的整数（尾数按后台配置），但差得太多就是填错了——超过后台配的允许误差，这张票不许开卖。
        免费权益（各业态价格 0）不计入价值。允许误差在「结算配置中心 → 通票分账」维护。
      </div>
      {!comboTicketId ? (
        <div className="admin-preview" data-testid="combo-price-check-empty">请先选择要配置的通票。</div>
      ) : !shownCheck ? (
        <div className="admin-preview" data-testid="combo-price-check-empty">定价核算读取中或暂不可用。</div>
      ) : (
        <div className="admin-table-scroll">
          <table className="admin-table" data-testid="combo-price-check-table">
            <tbody>
              <tr><th>各业态价格合计</th><td data-testid="price-check-component-total">¥{yuan(shownCheck.componentTotalCent)}</td></tr>
              <tr><th>票种折扣</th><td data-testid="price-check-discount">{String(shownCheck.comboDiscountRate ?? 100)}%</td></tr>
              <tr><th>系统算出售价</th><td data-testid="price-check-computed">¥{yuan(shownCheck.computedPriceCent)}</td></tr>
              <tr><th>当前填的售价（平日价）</th><td data-testid="price-check-filled">{shownCheck.filledPriceCent == null ? "还没填" : `¥${yuan(shownCheck.filledPriceCent)}`}</td></tr>
              <tr><th>允许误差</th><td data-testid="price-check-tolerance">¥{yuan(shownCheck.toleranceCent)}</td></tr>
              <tr><th>凑整建议</th><td data-testid="price-check-suggested">¥{yuan(shownCheck.roundingSuggested)}（整元、尾数落在后台配置的允许尾数内）</td></tr>
            </tbody>
          </table>
        </div>
      )}
      <div className="admin-inline-form" data-testid="combo-pricing-form">
        <label>票种折扣（%，100=不打折）
          <input aria-label="票种折扣" data-testid="combo-pricing-discount" type="number" min={0} max={100} step="0.01"
            value={pricingDiscount} onChange={(event) => setPricingDiscount(event.target.value)} />
        </label>
        <label>平日售价（元，凑整后的近似售价）
          <input aria-label="平日售价" data-testid="combo-pricing-weekday" type="number" min={0} step="0.01"
            value={pricingWeekday} onChange={(event) => setPricingWeekday(event.target.value)} />
        </label>
        <label>周末售价（元，可空）
          <input aria-label="周末售价" data-testid="combo-pricing-weekend" type="number" min={0} step="0.01"
            value={pricingWeekend} onChange={(event) => setPricingWeekend(event.target.value)} />
        </label>
        <label>节假日售价（元，可空）
          <input aria-label="节假日售价" data-testid="combo-pricing-holiday" type="number" min={0} step="0.01"
            value={pricingHoliday} onChange={(event) => setPricingHoliday(event.target.value)} />
        </label>
        <label>改价理由
          <input aria-label="改价理由" data-testid="combo-pricing-reason" value={pricingReason}
            onChange={(event) => setPricingReason(event.target.value)} placeholder="例如：按新的业态构成重新定价" />
        </label>
        <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid="combo-pricing-save"
          {...pricingGate(pricingScope, comboTicket?.barId, pricingBusy)} onClick={() => void savePricing()}>保存售价</PermissionButton>
      </div>
      {shownCheck && pricingLiveDiffCent ? (
        <div className="admin-preview" data-testid="combo-pricing-live-hint">
          {/* 第十八批 AW 段 341-R2（BSM:754「使最终售价为整数，且尾数落在后台配置的允许尾数集合内」）：误差内但凑整后的价不是整元或尾数不在集合内，也发不出去。 */}
          {Math.abs(pricingLiveDiffCent.diff) <= shownCheck.toleranceCent && pricingLiveDiffCent.diff !== 0
            && (pricingLiveDiffCent.filled % 100 !== 0
              || !(shownCheck.roundingAllowedEndings ?? []).includes(Math.floor(pricingLiveDiffCent.filled / 100) % 10))
            ? `尾数不对：凑整后的售价须为整元且尾数为 ${(shownCheck.roundingAllowedEndings ?? []).join("、")} 之一，你填 ¥${yuan(pricingLiveDiffCent.filled)}，`
              + `这张票发不出去。凑整可填 ¥${yuan(shownCheck.roundingSuggested)}。`
            : Math.abs(pricingLiveDiffCent.diff) <= shownCheck.toleranceCent
            ? `没问题：系统算出 ¥${yuan(pricingLiveDiffCent.computed)}，你填 ¥${yuan(pricingLiveDiffCent.filled)}，`
              + `${pricingLiveDiffCent.diff >= 0 ? "上调" : "下调"} ¥${yuan(Math.abs(pricingLiveDiffCent.diff))}，`
              + `在允许误差 ¥${yuan(shownCheck.toleranceCent)} 之内。`
            : `超了：系统算出 ¥${yuan(pricingLiveDiffCent.computed)}，你填 ¥${yuan(pricingLiveDiffCent.filled)}，`
              + `${pricingLiveDiffCent.diff >= 0 ? "上调" : "下调"} ¥${yuan(Math.abs(pricingLiveDiffCent.diff))}，`
              + `超出允许误差 ¥${yuan(shownCheck.toleranceCent)} 达 ¥${yuan(Math.abs(pricingLiveDiffCent.diff) - shownCheck.toleranceCent)}，`
              + `这张票发不出去。凑整可填 ¥${yuan(shownCheck.roundingSuggested)}。`}
        </div>
      ) : null}
      {pricingError ? <div className="admin-error" data-testid="combo-pricing-error">{pricingError}</div> : null}

      <h4>酒吧权益（多选）</h4>
      <div className="admin-table-scroll">
        <table className="admin-table" data-testid="combo-bar-table">
          <thead>
            <tr><th>酒吧/商户</th><th>权益</th><th>赠送商品</th><th>成本承担方</th><th>次数</th><th>面值（元）</th><th>操作</th></tr>
          </thead>
          <tbody>
            {barLines.map((line, index) => (
              <tr key={index} data-testid={`combo-bar-line-${index}`}>
                <td>
                  <select aria-label="酒吧" value={line.merchantId} onChange={(event) => updateBarLine(index, { merchantId: event.target.value, barItemRef: "" })}>
                    <option value="">选择商户</option>
                    <ComboMerchantOptions merchants={merchants} />
                  </select>
                </td>
                <td>
                  <select aria-label="权益" value={line.kind} onChange={(event) => updateBarLine(index, { kind: event.target.value })}>
                    {BAR_ENTITLEMENT_KINDS.map((k) => (<option key={k.value} value={k.value}>{k.label}</option>))}
                  </select>
                </td>
                <td>
                  {line.kind === "gift_drink" ? (
                    <select aria-label="赠送商品" data-testid={`combo-bar-product-${index}`} value={line.barItemRef} onChange={(event) => updateBarLine(index, { barItemRef: event.target.value })}>
                      <option value="">选择该酒吧的商品</option>
                      {(barProducts[line.merchantId] ?? []).map((product) => (
                        <option key={product.id} value={product.id}>{product.productName}</option>
                      ))}
                    </select>
                  ) : <span>—</span>}
                </td>
                <td>
                  {line.kind === "gift_drink" ? (<>
                    <select aria-label="成本承担方" data-testid={`combo-bar-cost-bearer-${index}`} value={line.costBearer} onChange={(event) => updateBarLine(index, { costBearer: event.target.value })}>
                      <option value="">这杯酒的成本谁出（必选）</option>
                      {COST_BEARER_OPTIONS.filter((o) => o.value !== "merchant_concession" || !(Number(line.valueYuan) > 0)).map((o) => (<option key={o.value} value={o.value}>{o.label}</option>))}
                    </select>
                    {line.costBearer === "merchant_concession" ? <ConcessionApplicationSelect api={api} ticketTypeId={comboTicketId} merchantId={line.merchantId} value={line.applicationId} testId={`combo-bar-concession-${index}`}
                      onChange={(applicationId) => setBarLines((lines) => lines.map((l, i) => (i === index ? { ...l, applicationId } : l)))} /> : null}
                  </>) : <span>—</span>}
                </td>
                <td><input aria-label="次数" type="number" min={1} value={line.totalTimes} onChange={(event) => updateBarLine(index, { totalTimes: event.target.value })} /></td>
                <td><input aria-label="面值（元）" type="number" min={0} step="0.01" value={line.valueYuan} placeholder="可空" onChange={(event) => {
                  const cleared = Number(event.target.value) > 0 && line.costBearer === "merchant_concession";
                  updateBarLine(index, cleared ? { valueYuan: event.target.value, costBearer: "", applicationId: "" } : { valueYuan: event.target.value });
                  if (cleared) setComboError(CONCESSION_ZERO_PRICE_ONLY);
                }} /></td>
                <td><button type="button" className="admin-secondary-button" onClick={() => setBarLines(barLines.filter((_, i) => i !== index))}>移除</button></td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <button type="button" className="admin-secondary-button" data-testid="combo-add-bar" onClick={addBarLine} disabled={merchants.length === 0}>+ 添加酒吧权益</button>
      <div className="admin-preview">
        酒水兑换要指明赠送的是哪件商品：客人只能到这家酒吧核销，平台按这件商品的内部结算价与这家酒吧结算。
        这张通票让客人能进的每个酒吧赠酒不得少于本票最低赠酒杯数（出厂 1 杯，多次票按每次入场一份计），最低杯数以内的赠酒须选平台出资型；各吧几杯写在票面上（下方清单即票面写明的内容）。
      </div>

      <h4>票面赠酒清单（各酒吧分别赠几杯）</h4>
      <div className="admin-table-scroll">
        <table className="admin-table" data-testid="combo-gift-coverage-table">
          <thead>
            <tr><th>酒吧</th><th>赠品</th><th>份数</th><th>杯数</th><th>该吧合计</th></tr>
          </thead>
          <tbody>
            {giftCoverage.length === 0 ? (
              <tr><td colSpan={5}>{comboTicketId ? "该票种还没有赠酒权益" : "请先选择要配置的通票"}</td></tr>
            ) : giftCoverage.map((row) => (
              <tr key={`${row.barId}-${row.giftName}`}>
                <td>{row.barName}</td>
                <td>{row.giftName}</td>
                <td>{row.quantity}</td>
                <td>{row.cups}</td>
                <td>{row.barTotalCups}</td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>

      <h4>最低赠酒杯数（按票种）{draftVersion ? "（草稿版）" : ""}</h4>
      <div className="admin-preview" data-testid="combo-gift-floor-current">
        {!comboTicketId ? "请先选择要配置的通票。"
          : !shownFloor ? "最低赠酒杯数读取中或暂不可用。"
          : shownFloor.minGiftCupsLower == null ? `本票最低赠酒杯数：出厂默认 ${shownFloor.minGiftCups} 杯`
          : `本票最低赠酒杯数：${shownFloor.minGiftCups} 杯（下限 ${shownFloor.minGiftCupsLower} 杯、上限 ${shownFloor.minGiftCupsUpper} 杯）`}
      </div>
      <div className="admin-inline-form" data-testid="combo-gift-floor-form">
        <label>最低赠酒杯数
          <input aria-label="最低赠酒杯数" data-testid="combo-gift-floor-cups" type="number" min={1} step={1}
            value={floorCups} onChange={(event) => setFloorCups(event.target.value)} />
        </label>
        <label>下限
          <input aria-label="最低赠酒杯数下限" data-testid="combo-gift-floor-lower" type="number" min={1} step={1}
            value={floorLower} onChange={(event) => setFloorLower(event.target.value)} />
        </label>
        <label>上限
          <input aria-label="最低赠酒杯数上限" data-testid="combo-gift-floor-upper" type="number" min={1} step={1}
            value={floorUpper} onChange={(event) => setFloorUpper(event.target.value)} />
        </label>
        <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid="combo-gift-floor-save"
          {...merchantTicketGate(pricingScope, comboTicket?.barId)} onClick={() => void saveGiftFloor()}>保存最低赠酒杯数</PermissionButton>
      </div>
      {giftFloorError ? <div className="admin-error" data-testid="combo-gift-floor-error">{giftFloorError}</div> : null}

      <h4>游乐设施（多选）</h4>
      <div className="admin-inline-form" data-testid="combo-amusement-list">
        {projects.length === 0 ? <span>暂无游乐设施</span> : projects.map((p) => (
          <label key={p.id} className="admin-checkbox" data-testid={`combo-project-${p.id}`}>
            <input type="checkbox" checked={!!selectedProjects[p.id]} onChange={(event) => setSelectedProjects({ ...selectedProjects, [p.id]: event.target.checked })} />
            {p.projectName}
          </label>
        ))}
        <input aria-label="游乐次数" type="number" min={1} value={projectTimes} onChange={(event) => setProjectTimes(event.target.value)} placeholder="游乐次数（每设施）" />
        <input aria-label="游乐业态价格（元）" type="number" min={0} step="0.01" value={amusementPriceYuan} data-testid="combo-amusement-price" onChange={(event) => setAmusementPriceYuan(event.target.value)} placeholder="游乐业态价格（元，每设施）" />
      </div>

      <h4>餐饮/零售（多选）</h4>
      <div className="admin-preview">
        餐饮券、零售券的钱归所选的餐饮或零售商户所有：选零售商户即配零售券，其余配餐饮券；核销时按「内部结算价」全额结算给该商户（不进池、不分摊）。价格可设为 0（纯赠送/兑换）；也可同时配价格、折扣与内部结算价。折扣仅为售卖口径，不影响结算金额。
      </div>
      <div className="admin-table-scroll">
        <table className="admin-table" data-testid="combo-dining-table">
          <thead>
            <tr><th>餐饮/零售商户</th><th>价格（元，可 0）</th><th>折扣（如 8=八折，选填）</th><th>内部结算价（元）</th><th>成本承担方（价格 0 必选）</th><th>次数</th><th>操作</th></tr>
          </thead>
          <tbody>
            {diningLines.map((line, index) => (
              <tr key={index} data-testid={`combo-dining-line-${index}`}>
                <td>
                  <select aria-label="餐饮/零售商户" value={line.merchantId} onChange={(event) => setDiningLines(diningLines.map((l, i) => i === index ? { ...l, merchantId: event.target.value } : l))}>
                    <option value="">选择餐饮/零售商户</option>
                    <ComboMerchantOptions merchants={merchants} />
                  </select>
                </td>
                <td>
                  <input aria-label="价格（元）" type="number" min={0} step="0.01" value={line.valueYuan} placeholder="0=纯赠送" onChange={(event) => {
                    const cleared = Number(event.target.value) > 0 && line.costBearer === "merchant_concession";
                    setDiningLines(diningLines.map((l, i) => i === index ? { ...l, valueYuan: event.target.value, ...(cleared ? { costBearer: "", applicationId: "" } : {}) } : l));
                    if (cleared) setComboError(CONCESSION_ZERO_PRICE_ONLY);
                  }} />
                </td>
                <td>
                  <input aria-label="折扣" type="number" min={0} max={10} step="0.5" value={line.discount} placeholder="选填，如 8" onChange={(event) => setDiningLines(diningLines.map((l, i) => i === index ? { ...l, discount: event.target.value } : l))} />
                </td>
                <td>
                  <input aria-label="内部结算价目录条目编码" value={line.catalogCode} placeholder="目录条目编码（结算→内部结算价目录）" onChange={(event) => setDiningLines(diningLines.map((l, i) => i === index ? { ...l, catalogCode: event.target.value } : l))} />
                </td>
                <td>
                  <select aria-label="餐饮成本承担方" data-testid={`combo-dining-cost-bearer-${index}`} value={line.costBearer} onChange={(event) => setDiningLines(diningLines.map((l, i) => i === index ? { ...l, costBearer: event.target.value } : l))}>
                    <option value="">纯赠送时必选</option>
                    {COST_BEARER_OPTIONS.filter((o) => o.value !== "merchant_concession" || !(Number(line.valueYuan) > 0)).map((o) => (<option key={o.value} value={o.value}>{o.label}</option>))}
                  </select>
                  {line.costBearer === "merchant_concession" ? <ConcessionApplicationSelect api={api} ticketTypeId={comboTicketId} merchantId={line.merchantId} value={line.applicationId} testId={`combo-dining-concession-${index}`}
                    onChange={(applicationId) => setDiningLines((lines) => lines.map((l, i) => (i === index ? { ...l, applicationId } : l)))} /> : null}
                </td>
                <td><input aria-label="餐饮次数" type="number" min={1} value={line.totalTimes} onChange={(event) => setDiningLines(diningLines.map((l, i) => i === index ? { ...l, totalTimes: event.target.value } : l))} /></td>
                <td><button type="button" className="admin-secondary-button" onClick={() => setDiningLines(diningLines.filter((_, i) => i !== index))}>移除</button></td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <button type="button" className="admin-secondary-button" data-testid="combo-add-dining" onClick={addDiningLine} disabled={merchants.length === 0}>+ 添加餐饮/零售项</button>

      <div className="admin-form-row">
        <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid="combo-submit"
          {...merchantTicketGate(pricingScope, comboTicket?.barId, comboBusy)} onClick={() => void submitCombo()}>
          组合配置到通票
        </PermissionButton>
      </div>
      {comboError ? <div data-testid="combo-error" className="admin-inline-error">{comboError}</div> : null}

          </>) },
          { key: "templates", label: "③ 权益模板", forceRender: true, children: (<>
      <h3>权益模板</h3>
      <label className="admin-inline-check" data-testid="entitlement-template-show-archived">
        <input type="checkbox" checked={showArchived} onChange={(event) => setShowArchived(event.target.checked)} />
        显示已存档权益模板
      </label>
      <div className="admin-table-scroll">
        <table className="admin-table" data-testid="entitlement-templates-table">
          <thead>
            <tr>
              <th>模板名称</th>
              <th>权益类型</th>
              <th>签约价</th>
              <th>状态</th>
              <th>操作</th>
              <th>详情</th>
            </tr>
          </thead>
          <tbody>
            {templates.map((row) => (
              <tr key={row.id} className="admin-row-clickable" tabIndex={0} data-testid={`entitlement-template-${row.id}`}
                onClick={() => openTemplateDetail(row)}
                onKeyDown={(event) => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); openTemplateDetail(row); } }}>
                <td>{row.name}</td>
                <td>{formatBusinessStatus(row.entitlementType)}</td>
                <td>{row.agreementPriceCent != null ? `¥${yuan(row.agreementPriceCent)}` : "未设（按面值结算）"}</td>
                <td>{row.archivedAt ? archiveLabel(row) : formatBusinessStatus(row.status)}</td>
                <td onClick={(event) => event.stopPropagation()}>{catalogActions("entitlement-templates", row)}</td>
                <td className="admin-row-detail-cell"><button type="button" className="admin-row-detail-btn" aria-label="查看权益模板详情" onClick={(event) => { event.stopPropagation(); openTemplateDetail(row); }}>查看详情</button></td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <div className="admin-inline-form" data-testid="entitlement-template-form">
        <input aria-label="模板名称" placeholder="模板名称（如 入场1次）" value={tplForm.name} onChange={(event) => setTplForm({ ...tplForm, name: event.target.value })} />
        <select aria-label="提供方商户" data-testid="entitlement-template-merchant" value={tplForm.merchantId} disabled={Boolean(user.merchantId)} onChange={(event) => setTplForm({ ...tplForm, merchantId: event.target.value })}>
          {user.merchantId ? <option value={user.merchantId}>{ownBarName}</option> : <>
            <option value="">选择提供方商户</option>
            {merchants.map((m) => (<option key={m.id} value={m.id}>{m.merchantName}</option>))}
          </>}
        </select>
        <select aria-label="权益类型" value={tplForm.entitlementType} onChange={(event) => setTplForm({ ...tplForm, entitlementType: event.target.value })}>
          {ENTITLEMENT_TYPES.map((t) => (
            <option key={t} value={t}>{formatBusinessStatus(t)}</option>
          ))}
        </select>
        {/* 第十八批 CC 段 399-R3：游乐权益指定游乐项目，提供方随之设为该项目的经营商户。 */}
        {tplForm.entitlementType === "amusement" ? (
          <select aria-label="指定游乐项目" data-testid="entitlement-template-amusement-project" value={tplForm.amusementProjectId}
            onChange={(event) => setTplForm({ ...tplForm, amusementProjectId: event.target.value,
              merchantId: projects.find((p) => p.id === event.target.value)?.merchantId || tplForm.merchantId })}>
            <option value="">选择游乐项目</option>
            {projects.map((p) => (<option key={p.id} value={p.id}>{p.projectName}</option>))}
          </select>
        ) : null}
        <input aria-label="默认次数" type="number" min={1} value={tplForm.totalTimes} onChange={(event) => setTplForm({ ...tplForm, totalTimes: event.target.value })} placeholder="默认次数" />
        <input aria-label="默认面值（元）" type="number" min={0} step="0.01" value={tplForm.valueYuan} onChange={(event) => setTplForm({ ...tplForm, valueYuan: event.target.value })} placeholder="默认面值（元，可空）" />
        <PermissionButton permissionsState={effectivePermissions} permissions={["ticket.entitlement.manage"]} data-testid="entitlement-template-create" onClick={() => void createTemplate()}>
          新建模板
        </PermissionButton>
      </div>

      <h3>签约价（虚拟权益 · 内部结算价）</h3>
      <p style={{ color: "var(--adm-text-3)", fontSize: 13 }} data-testid="agreement-price-scope-hint">
        签约价（内部结算价）已收编进「结算 → 内部结算价目录」，那里是唯一可改价处：改价先存草案、由具备高敏权限的他人复核转正后才对<strong>之后的核销/结算</strong>生效；已核销的账按核销当时固化的价，一分不会被改动。本页列表里的签约价是目录价快照，只读展示。
      </p>

      <h3>第三方券（餐厅券 · 通票包含）</h3>
      <p style={{ color: "var(--adm-text-3)", fontSize: 13 }}>把某个权益模板配成第三方券：免费营销券核销不结算；内部价采购券每核销一张按内部结算价给第三方挂应付。客人买含该权益的通票即附赠此券，到餐厅由餐厅自己系统核销，再经对账文件回流。</p>
      <div className="admin-inline-form" data-testid="partner-voucher-config-form">
        <select aria-label="第三方券-权益模板" value={pvConfig.templateId} onChange={(e) => setPvConfig({ ...pvConfig, templateId: e.target.value })}>
          <option value="">选择权益模板</option>
          {templates.filter((t) => !t.archivedAt).map((t) => (<option key={t.id} value={t.id}>{t.name}</option>))}
        </select>
        <select aria-label="结算模式" value={pvConfig.settlementMode} onChange={(e) => setPvConfig({ ...pvConfig, settlementMode: e.target.value })}>
          <option value="free_marketing">免费营销券（核销不结算）</option>
          <option value="internal_purchased">内部价采购券（核销挂应付）</option>
        </select>
        <select aria-label="第三方类型" value={pvConfig.partnerKind} onChange={(e) => setPvConfig({ ...pvConfig, partnerKind: e.target.value, partnerId: "" })}>
          <option value="merchant">入驻商户</option>
          <option value="external_partner">外部合作餐厅</option>
        </select>
        {pvConfig.partnerKind === "merchant" ? (
          <select aria-label="第三方商户" value={pvConfig.partnerId} onChange={(e) => setPvConfig({ ...pvConfig, partnerId: e.target.value })}>
            <option value="">选择商户</option>
            {merchants.map((m) => (<option key={m.id} value={m.id}>{m.merchantName}</option>))}
          </select>
        ) : (
          <input aria-label="外部餐厅编号" placeholder="外部合作餐厅编号" value={pvConfig.partnerId} onChange={(e) => setPvConfig({ ...pvConfig, partnerId: e.target.value })} />
        )}
        {pvConfig.settlementMode === "internal_purchased" ? (
          <input aria-label="内部结算价（元）" type="number" min={0} step="0.01" placeholder="内部结算价（元）" value={pvConfig.internalYuan} onChange={(e) => setPvConfig({ ...pvConfig, internalYuan: e.target.value })} />
        ) : null}
        <PermissionButton permissionsState={effectivePermissions} permissions={["ticket.entitlement.manage"]} data-testid="partner-voucher-config-submit" onClick={() => void submitPvConfig()}>
          配为第三方券
        </PermissionButton>
      </div>
      <h4>核销回流导入（餐厅对账文件）</h4>
      <div className="admin-inline-form" data-testid="partner-voucher-redeem-form">
        <input aria-label="券码" placeholder="券码" value={pvRedeem.code} onChange={(e) => setPvRedeem({ ...pvRedeem, code: e.target.value })} />
        <label>核销日期<CnDatePicker aria-label="核销日期" value={pvRedeem.redeemedDate} onChange={(v) => setPvRedeem({ ...pvRedeem, redeemedDate: v })} /></label>
        <input aria-label="外部核销单号" placeholder="餐厅侧核销单号" value={pvRedeem.externalRef} onChange={(e) => setPvRedeem({ ...pvRedeem, externalRef: e.target.value })} />
        <PermissionButton permissionsState={effectivePermissions} permissions={["verification.execute"]} data-testid="partner-voucher-redeem-submit" onClick={() => void submitPvRedeem()}>
          导入核销
        </PermissionButton>
      </div>

          </>) },
          { key: "assemble", label: "④ 通票组装", forceRender: true, children: (<>
      <h3>通票组装（票种绑权益）</h3>
      <div className="admin-inline-form" data-testid="ticket-bind-form">
        <select aria-label="票种" value={bindForm.ticketTypeId} onChange={(event) => setBindForm({ ...bindForm, ticketTypeId: event.target.value })}>
          <option value="">选择票种</option>
          {ownTickets(pricingScope, tickets).map((t) => (
            <option key={t.id} value={t.id}>{t.ticketName}</option>
          ))}
        </select>
        <select aria-label="权益模板" value={bindForm.templateId} onChange={(event) => setBindForm({ ...bindForm, templateId: event.target.value })}>
          <option value="">选择权益模板</option>
          {templates.filter((t) => !t.archivedAt).map((t) => (
            <option key={t.id} value={t.id}>{t.name}</option>
          ))}
        </select>
        <input aria-label="份数" type="number" min={1} value={bindForm.quantity} onChange={(event) => setBindForm({ ...bindForm, quantity: event.target.value })} placeholder="份数" />
        <input aria-label="每份次数" type="number" min={1} value={bindForm.totalTimes} onChange={(event) => setBindForm({ ...bindForm, totalTimes: event.target.value })} placeholder="每份次数" />
        <input aria-label="每份核销人数" type="number" min={1} value={bindForm.numPeople} onChange={(event) => setBindForm({ ...bindForm, numPeople: event.target.value })} placeholder="每份人数（多人票>1）" />
        <input aria-label="各业态价格（元）" type="number" min={0} step="0.01" value={bindForm.componentPriceYuan} onChange={(event) => {
          const cleared = Number(event.target.value) > 0 && bindForm.costBearer === "merchant_concession";
          setBindForm({ ...bindForm, componentPriceYuan: event.target.value, ...(cleared ? { costBearer: "", applicationId: "" } : {}) });
          if (cleared) setGlobalError(CONCESSION_ZERO_PRICE_ONLY);
        }} placeholder="各业态价格（元，免费填0）" data-testid="ticket-bind-component-price" />
        <select aria-label="成本承担方" data-testid="ticket-bind-cost-bearer" value={bindForm.costBearer} onChange={(event) => setBindForm({ ...bindForm, costBearer: event.target.value })}>
          <option value="">成本承担方（赠送权益必选）</option>
          {COST_BEARER_OPTIONS.filter((o) => o.value !== "merchant_concession" || !(Number(bindForm.componentPriceYuan) > 0)).map((o) => (<option key={o.value} value={o.value}>{o.label}</option>))}
        </select>
        {bindForm.costBearer === "merchant_concession" ? <ConcessionApplicationSelect api={api} ticketTypeId={bindForm.ticketTypeId} testId="ticket-bind-concession"
          merchantId={templates.find((t) => t.id === bindForm.templateId)?.merchantId ?? ""} value={bindForm.applicationId}
          onChange={(applicationId) => setBindForm((form) => ({ ...form, applicationId }))} /> : null}
        <PermissionButton permissionsState={effectivePermissions} permissions={MANAGE} data-testid="ticket-bind-submit"
          {...merchantTicketGate(pricingScope, tickets.find((t) => t.id === bindForm.ticketTypeId)?.barId)} onClick={() => void bindEntitlement()}>
          绑定权益
        </PermissionButton>
      </div>

          </>) },
          { key: "pricing", label: "⑤ 派生价规则", forceRender: true, children: (<>
      <h3>派生价规则</h3>
      <div className="admin-table-scroll">
        <table className="admin-table" data-testid="price-rules-table">
          <thead>
            <tr>
              <th>票种</th>
              <th>人群/渠道</th>
              <th>定价方式</th>
              <th>折扣/价格</th>
              <th>状态</th>
              <th>存档状态</th>
              <th>操作</th>
              <th>详情</th>
            </tr>
          </thead>
          <tbody>
            {rules.map((row) => (
              <tr key={row.id} className="admin-row-clickable" tabIndex={0} data-testid={`price-rule-${row.id}`}
                onClick={() => openRuleDetail(row)}
                onKeyDown={(event) => { if (event.key === "Enter" || event.key === " ") { event.preventDefault(); openRuleDetail(row); } }}>
                <td onClick={(event) => event.stopPropagation()}><TraceLink navigateTo={navigateTo} pageId="ADM-TKT-001" objectId={row.ticketTypeId}>{tickets.find((t) => t.id === row.ticketTypeId)?.ticketName ?? row.ticketTypeId}</TraceLink></td>
                <td>{VARIANT_LABELS[row.variantType] ?? row.variantType}</td>
                <td>{priceModeLabel(row.priceMode)}</td>
                <td>{priceModeValue(row)}{priceBounds(row)}</td>
                <td>{formatBusinessStatus(row.status)}</td>
                <td>{archiveLabel(row)}</td>
                <td onClick={(event) => event.stopPropagation()}>{catalogActions("price-rules", row)}</td>
                <td className="admin-row-detail-cell"><button type="button" className="admin-row-detail-btn" aria-label="查看派生价规则详情" onClick={(event) => { event.stopPropagation(); openRuleDetail(row); }}>查看详情</button></td>
              </tr>
            ))}
          </tbody>
        </table>
      </div>
      <div className="admin-inline-form" data-testid="price-rule-form">
        <select aria-label="派生票种" value={ruleForm.ticketTypeId} onChange={(event) => setRuleForm({ ...ruleForm, ticketTypeId: event.target.value })}>
          <option value="">选择票种</option>
          {ownTickets(pricingScope, tickets).map((t) => (
            <option key={t.id} value={t.id}>{t.ticketName}</option>
          ))}
        </select>
        <select aria-label="人群/渠道" value={ruleForm.variantType} onChange={(event) => setRuleForm({ ...ruleForm, variantType: event.target.value })}>
          {VARIANT_TYPES.map((v) => (
            <option key={v} value={v}>{VARIANT_LABELS[v]}</option>
          ))}
        </select>
        <select aria-label="定价方式" value={ruleForm.priceMode} onChange={(event) => setRuleForm({ ...ruleForm, priceMode: event.target.value, min: "", max: "" })}>
          <option value="derive_from_calendar_price">按基础价折扣</option>
          <option value="fixed_price">固定价</option>
          <option value="amount_delta">按基础价加减金额</option>
        </select>
        {ruleForm.priceMode === "fixed_price" ? (
          <input aria-label="固定价（元）" type="number" min={0} step="0.01" value={ruleForm.fixedYuan} onChange={(event) => setRuleForm({ ...ruleForm, fixedYuan: event.target.value })} placeholder="固定价（元）" />
        ) : ruleForm.priceMode === "amount_delta" ? (
          <input aria-label="加减金额（元，负数为减免）" type="number" step="0.01" value={ruleForm.amountYuan} onChange={(event) => setRuleForm({ ...ruleForm, amountYuan: event.target.value })} placeholder="加减金额（元，负数为减免）" />
        ) : (
          <input aria-label="折扣率" type="number" min={0} max={100} step="0.01" value={ruleForm.discount} onChange={(event) => setRuleForm({ ...ruleForm, discount: event.target.value })} placeholder="折扣率（%，80＝8 折，100＝不打折）" />
        )}
        <BoundsInputs name="派生价" unit={ruleForm.priceMode === "derive_from_calendar_price" ? "%" : "元"} min={ruleForm.min} max={ruleForm.max}
          testId="price-rule-bounds" onChange={(min, max) => setRuleForm({ ...ruleForm, min, max })} />
        {ruleForm.variantType === "group" ? (
          <>
            <input aria-label="满几人可用（人）" type="number" min={2} step={1} value={ruleForm.minPeople} onChange={(event) => setRuleForm({ ...ruleForm, minPeople: event.target.value })} placeholder="满几人可用（人）" />
            <BoundsInputs name="满几人可用" unit="人" min={ruleForm.minPeopleLower} max={ruleForm.minPeopleUpper} testId="price-rule-people"
              onChange={(minPeopleLower, minPeopleUpper) => setRuleForm({ ...ruleForm, minPeopleLower, minPeopleUpper })} />
          </>
        ) : null}
        <PermissionButton permissionsState={effectivePermissions} permissions={["ticket.price_variant.manage"]} data-testid="price-rule-create"
          {...pricingGate(pricingScope, tickets.find((t) => t.id === ruleForm.ticketTypeId)?.barId)} onClick={() => void createRule()}>
          新建派生价
        </PermissionButton>
      </div>
          </>) },
        ]}
      />
      <RowDetailDrawer open={detail !== null} title={detail?.title ?? ""} fields={detail?.fields ?? []} onClose={() => setDetail(null)} />
    </section>
  );
}
