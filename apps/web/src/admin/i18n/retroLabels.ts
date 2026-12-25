// 文件版本：V0.03
// 第十八批 DH 段第 395 条 E1-R17（PGM:287「界面全中文（所有终端零英文）」；追-12、追-66「单据、渠道也写看得懂的名字」）：追溯申请各闭集的中文名，
// 一处维护、页面不再各写一份；与后端 OpenAPI 枚举、RetroText 码表逐值对照见 SettlementConfigRetroApplicationContractTests.retroLabelsCoverEveryClosedSet。
export const RETRO_CONFIG_TYPE_LABELS: Record<string, string> = {
  commission_rate: "卡座提成费率",
  channel_fee: "渠道费（支付通路费、第三方平台佣金）",
  comprehensive_service_fee: "门票综合服务费",
  pass_gift_cost: "赠送权益预估成本",
  internal_price_item: "内部结算价",
};

export const RETRO_STATUS_LABELS: Record<string, string> = {
  pending_execute: "已算好，待最高权限执行",
  pending_review: "待最高权限审批",
  approved: "已批准，等登记对方结清后执行",
  returned: "已退回，改好再交",
  withdrawn: "已撤回",
  executed: "已执行",
  abandoned: "已作废（最高权限点了不执行）",
};

// 追-10：原因分类三选一。
export const RETRO_REASON_LABELS: Record<string, string> = {
  late_contract: "合同晚签",
  entry_error: "录错",
  missing_config: "漏配",
};

// 追-45：每家每公司分三块。
export const RETRO_BUCKET_LABELS: Record<string, string> = {
  paid: "付给各家各公司的",
  self: "归各收款方自己的，不产生补退",
  pending: "客人还没入场、先挂着的",
};

export const RETRO_MONEY_KIND_LABELS: Record<string, string> = {
  exclusive: "单店门票结付",
  pooled: "通票分账",
  inter_entity: "组合通票域间份额",
  unverified: "到期未核销票款归属",
  service_fee: "服务费",
  gift_drink: "通票送酒",
  exclusive_item: "通票指定本店的套餐",
  amusement_entry: "游乐入场",
  compensation: "补偿给客人的",
  voucher: "客人拿券领的",
  commission: "提成",
  dispatch: "派驻、营销人员提成拨付",
  receipt_fee: "门票以外收款的手续费",
  incentive_subsidy: "超池补贴（娱乐平台公司出）",
};

// 结算单追溯行款项（库 chk_sbrl_kind 十三值；E1-R11 审阅明细「追溯明细」用，叫法与审阅页既有列名、后端 EntityIncomeService 一致）。
export const RETRO_BILL_LINE_KIND_LABELS: Record<string, string> = {
  exclusive: "单店门票结付",
  pooled: "通票分账",
  inter_entity: "组合通票域间份额",
  unverified: "到期未核销票款归属",
  self_collected: "到期未核销票款（自收）",
  self_deduction: "通票未核销减除额",
  self_undistributed: "未分配池余额",
  self_rounding: "分账尾差",
  self_overflow: "超池（娱乐平台公司承担）",
  income_rest: "业态份额",
  income_service_fee: "门票综合服务费",
  income_gift: "赠送权益预估成本",
  cost_channel: "销售渠道费",
};

// 单据类型十二值（追-66、追-182：内部页面与给店家看的用同一套叫法；两种券括号里用券台账页的来源叫法）。
export const RETRO_DOCUMENT_TYPE_LABELS: Record<string, string> = {
  bar_commission_calculation: "卡座提成计提",
  pass_pool_snapshot: "通票（可分配池）",
  ticket_payment_route_fee: "票款",
  route_fee_receipt: "门票以外的收款",
  ticket_order: "第三方平台订单",
  single_bar_service_fee_month: "单店门票服务费计费月",
  pass_pool_service_fee: "通票（服务费）",
  pass_gift_drink_verification: "通票送酒",
  pass_exclusive_verification: "通票指定本店的套餐",
  amusement_domain_settlement_line: "游乐入场",
  compensation_fulfillment: "补偿给客人的",
  points_voucher: "客人拿券领的（积分兑换）",
  gift_voucher_redemption: "客人拿券领的（营销赠发）",
};

// 逐笔「原费→新费」前面写的费名（该类有单独费用额时）。
export const RETRO_FEE_NAMES: Record<string, string> = {
  bar_commission_calculation: "提成",
  pass_pool_snapshot: "预估成本",
  ticket_payment_route_fee: "通路费",
  route_fee_receipt: "通路费",
  ticket_order: "佣金",
  single_bar_service_fee_month: "服务费",
  pass_pool_service_fee: "服务费",
};

// 追溯激励状态（E1-RF6 二）。
export const RETRO_INCENTIVE_STATUS_LABELS: Record<string, string> = {
  pending: "待审批",
  approved: "已批准",
  rejected: "已驳回",
  withdrawn: "已撤回",
};

// 追-97：差额随分账单走的票款类，逐笔下方写「以分账单为准」。
export const RETRO_SPLIT_BILL_DOCUMENT_TYPES = new Set(["ticket_payment_route_fee", "ticket_order", "pass_pool_snapshot", "pass_pool_service_fee"]);

/** 金额一律「¥」两位小数、不带负号（方向由「少补」「多退」写）。 */
export const retroYuan = (cent?: number | null) => `¥${(Math.abs(cent ?? 0) / 100).toFixed(2)}`;
export const retroImpact = (cent?: number | null) =>
  (cent ?? 0) > 0 ? `少补 ${retroYuan(cent)}` : (cent ?? 0) < 0 ? `多退 ${retroYuan(cent)}` : "没差";
