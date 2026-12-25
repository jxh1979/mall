// 文件版本：V0.34
// 第十八批 I 段第 87 条（PGM:287「界面全中文（所有终端零英文）」）：主管复核的动作码、对象码、档位码与证据类型中文名，
// 主管复核页与审批链页（ADM-GOV-009）共用（展示层翻译，提交仍原码）。原表与 formatReviewValue 自 SupervisorReviewPage.tsx 搬入。
import { formatBusinessStatus } from "./statusLabels";

// 第十八批 AM 段第 241 条 241-R1（第十八批裁决 65「按台账来源逐个分」）：付款确认 41 种支付类型的中文名（同后端 PaymentConfirmationService.PAYMENT_TYPES），
// 每种一个审批类型（动作码 finance.payment_confirm.＜支付类型＞）。
export const PAYMENT_TYPE_LABELS: Record<string, string> = {
  dividend_payout: "持股分红发放", dividend_reserve_released: "分红留存已释放", staff_payroll: "员工工资", deposit_refund: "退租押金退还",
  deposit_adjustment: "变更押金补退差额", purchase_inbound: "采购入库", purchase_consignment: "寄售结算", purchase_prepayment: "采购预付款",
  ticket_distribution: "门票分销", platform_incentive_subsidy: "平台激励补贴", single_bar_service_fee: "单店门票综合服务费",
  compensation_fulfillment: "补偿新增履约结算", pass_domain_share: "通票域间份额", pass_domain_direct_settlement: "通票指定店代付",
  pass_unverified_attribution: "通票到期未核销归属", dispatch_commission_transfer: "派驻提成月结拨付", bar_payroll_transfer: "酒吧报酬月结拨付", former_payer_transfer: "原公司报酬往来",
  inventory_transfer: "门店要货货款", pass_drink_settlement: "通票酒水结算", media_performance_settlement: "传媒演出结算", refund: "退款",
  bar_deposit_refund: "订台定金达标退回", stored_value_consume: "平台代收商户卡消费", partner_voucher: "内部价券结算",
  reconciliation_difference: "对账差异", inventory_difference: "库存差异", turnover_rent_reversal: "营业额抽成冲正", manual: "手工录入",
  bar_loan: "借款还款",   // 第十八批 AX 段 273-R1 酒吧借款还款（PGM:436）
  general_card_consume: "通用卡消费结算",   // 第十八批 AZ 段 350-R1（BSM:1704）
  amusement_domain_settlement: "游乐域内结算",   // 第十八批 BR 段 357-R3（BSM:753、1673）
  compensation_fulfillment_recovery: "补偿应付已付追收", ticket_distribution_recovery: "通票分账追收", saved_bottle_remedy_recovery: "存酒退出承接垫付追收",
  finance_refund_ar_ap_payment: "财务退款（原收款退款）", finance_refund_stored_value_account: "财务退款（通用卡储值本金退款）",
  finance_refund_ticket_payment_rejection: "财务退款（票务拒收待退）", finance_refund_channel_ticket_rejection: "财务退款（渠道回流拒收待退）",
  finance_refund_dealer_order_refund: "财务退款（经销订单退款）", finance_refund_bar_deposit_rejection: "财务退款（订台定金冲突待退）",
  finance_refund_bar_scan_order_rejection: "财务退款（扫码点单拒收待退）", finance_refund_parking_refund: "财务退款（停车费退款）", ticket_refund: "门票退款打款", saved_bottle_compensation: "存酒对客赔付",
};

export const REVIEW_LABELS: Record<string, string> = {
  "staff.shift.publish": "发布排班", "staff.payroll.penalty_cap.adjust": "调整工资扣罚上限",
  // 第十八批裁决 47：酒吧收银的免单审批叫「酒吧账单免单」，与主管复核页手动发起的免单复核（bill_waiver）分开。
  // 第 745 条：免单改走 bar.bill_accident_waiver，这个名字跟着走；bar.bill_waiver 只剩退款、服务费、挂账。
  bill_waiver: "免单", "bar.bill_accident_waiver": "酒吧账单免单", "bar.bill_waiver": "酒吧账单调整", refund: "退款", ar_ap_adjustment: "调账",
  permission_grant_l1: "一级权限授权", permission_grant_l2: "二级权限授权", permission_grant_l3: "三级权限授权",
  "finance.tax_rule.adjust": "调整税费规则",
  // 第十八批 AD 段第 204 条 204-R2：审批时限清单里另一个审批类型（包厢关台未付清待办，第十八批裁决 37）。
  "bar.bill.unpaid_close": "包厢关台未付清确认",
  // 第十八批 CV 段第 427 条（第十八批裁决 97②）：楼宇巡检轻记录待主管确认的待办按此类型定提醒与升级期限。
  "facility.inspection.supervisor_confirm": "楼宇巡检主管确认",
  reason: "原因说明", before_after: "变更前后资料", operator_note: "操作说明",
  evidence_attachment: "证据附件", violation_summary: "违规说明",
  contract_snapshot: "合同快照", definition_snapshot: "基础定义快照",
  one_level_up: "一级上级审批", two_levels_up: "两级上级审批",
  top_authority: "最高权限审批", specific_role: "指定岗位审批",
  hr_three_levels_up: "人力会签＋直属领导向上三级复核",
  "staff.profile.employment_status.change": "员工状态变更", "staff.payroll.adjustment.add": "员工奖惩入账",
  "staff.payroll.adjustment.appeal": "员工扣罚申诉", staff_profile: "员工档案", staff_payroll_adjustment: "员工奖惩记录",
  staff_payroll_adjustment_appeal: "员工扣罚申诉单",
  contract: "合同", bar_bill: "酒吧账单", access_grant_request: "权限授权申请",
  "facility.equipment.scrap": "楼宇设备报废", facility_equipment_scrap: "楼宇设备报废单",
  // 第十八批 Y 段第 181 条 181-R1（ENUM:191「复核环节属业务审批」）：对账差异关闭复核。
  "finance.reconciliation_difference.close": "对账差异关闭复核", finance_reconciliation_difference: "对账差异",
  // 第十八批 AL 段第 245 条 245-R1（ENUM:190「日结锁定后的补录须上级审批」）：日结锁定后补录改走统一审批（对象 ar_ap_adjustment 沿用「调账」）。
  "finance.locked_backfill.review": "日结锁定后补录",
  // 第十八批 M 段第 117 条（BSM:1380「承担方有争议的，工单挂起转上级判定」）：设施工单与商户服务工单共用。
  "work_order.bearer_dispute": "工单费用承担方争议", work_order_bearer_dispute: "工单费用承担方争议单",
  // 第十八批 AB 段第 190 条 190-R2（BSM:1079「达到上限后须主管审批才能继续转台」）：超限转台申请。
  "bar.table_session.transfer_over_limit": "转台超过次数上限", bar_table_transfer_limit_approval: "超限转台申请",
  // 第十八批 CY 段第 454 条 454-R2（BSM:569「一次性存档超过后台配置条数的，或整店、整类存档的，须经审批后执行」）：批量存档申请。
  "data.batch_archive": "一次性存档", archive_batch_request: "批量存档申请",
  // 第十八批 AK 段第 221 条 221-R1（ENUM:111「沽清分两档……沽清与解除同样须审批留痕」）：三动作分开，主管从动作名看出批的是哪一种。
  "bar.product_sold_out": "酒吧商品临时沽清", "bar.product_delist": "酒吧商品长期下架", "bar.product_sold_out_release": "酒吧商品解除沽清",
  bar_product: "酒吧商品",
  // 第十八批 AJ 段第 236 条 236-R3（ENUM:32「跨域组合通票的定价与域间结算规则由项目之上的平台权限统一审批」）：跨域组合通票票种规则发布审批。
  "ticket.type.rule.publish": "票种规则审批", ticket_type_rule_version: "票种规则版本",
  // 第十八批 AW 段第 295 条 295-R1（BSM:785「要让某一个票种可以退款，必须逐个票种单独开启，每次开启都须经高敏权限审批并留痕」）：票种开启可退审批。
  "ticket.type.refundable.enable": "票种开启可退", ticket_type: "票种",
  // 第十八批 AC 段第 210 条 210-R2（第十八批裁决 42）：税费实际申报金额登记走财务、税务、法务审核与最高确认。
  entity_tax_declaration: "税费申报登记",
  // 第十八批 AR 段第 233 条 233-R1、233-R3：实际缴纳登记与差异调整单同走财务、税务、法务审核与最高确认。
  entity_tax_payment: "税费实际缴纳登记", entity_tax_adjustment: "税费差异调整单",
  // 233-R2：税率版本同走财务、税务、法务审核与最高确认。
  entity_tax_rate: "税率版本",
  "parking.release.waive": "停车免费放行与减免", parking_manual_release: "停车人工放行",
  "leasing.blacklist_exception": "黑名单例外放行", leasing_blacklist_exception: "黑名单例外放行单",
  "leasing.intent.key_stage": "招商意向关键阶段确认", leasing_intent: "招商意向",
  "merchant.project.add": "商户加经营项目", merchant_project_request: "加经营项目申请",
  // 第 775 条 775-R2（规矩 101）：公司改状态，暂停与黑名单走运营审核线，其余走直接上级。
  "governance.business_entity.suspend": "公司暂停或列入黑名单", "governance.business_entity.status_change": "公司改状态", business_entity_status_request: "公司改状态申请",
  amusement_project_merchant_change_request: "游乐项目所属商户改正申请",   // 第十八批 DA 段第 435 条 435-R2（第十八批裁决 99②）
  "compliance.expiry_item.grace": "证照宽限期申请", compliance_expiry_item: "证照",
  // 第十八批 H 段第 23 条 23-R4（PGM:687）：导出文件可编辑版申请。
  "security.export.editable_copy": "可编辑版导出申请", export_file: "导出文件",
  // 第十八批 F 段第 14 条 14-R8（BSM 第 1642 行「补录一律进入主管复核队列」）：人工补录三类复核动作与补录单。
  "inventory.trace.scan_backfill": "交接扫码补录", "bar.sales.backfill": "销售归属补录", "bar.service.backfill": "服务责任补录",
  // 第十八批 CF 段第 404 条 404-R1：游乐巡检点位补录复核动作。
  "amusement.inspection.point_backfill": "游乐巡检点位补录",
  "amusement.project.merchant_change": "改正游乐项目所属商户",   // 第十八批 DA 段第 435 条 435-R2（第十八批裁决 99②）
  "customer.stored_value.counter_topup_reversal": "柜台充值撤销", stored_value_counter_topup_reversal_request: "柜台充值撤销或更正申请",   // 第十八批 CT 段第 424 条（第十八批裁决 105 A4）
  "customer.stored_value.counter_topup_correction": "柜台充值更正",   // 第 1184 条：录错手机号更正，对象与撤销同一张申请
  "customer.stored_value.freeze_change": "冻结/解冻客人通用卡", stored_value_freeze_request: "通用卡冻结或解冻申请",   // 第十八批 EC 段第 638 条（看-26）
  manual_backfill: "人工补录单",
  // 第十八批 I 段第 87 条 87-R1：会建复核单的其余动作码。码闭集三路：① evaluate（SupervisorReviewService 策略表）；
  // ② 准入闸（V068/V099/V541 中 outcome=block 且有 @GuardedAction(admissionAction) 的行）；③ AccessService 直接建单。
  "staff.payroll.scheme.change": "工资方案变更", "staff.payroll.period.confirm": "工资期间确认", "staff.performance.points.deduct": "绩效扣分",
  "staff.performance.points.appeal": "绩效扣分申诉", "staff.payroll.calendar.publish": "计薪日历发布", "staff.performance.rule.publish": "绩效规则发布",
  "bar.payroll_rule.adjust": "酒吧薪酬规则调整", "amusement.business_day.configure": "游乐营业日配置", "amusement.device.class.change": "游乐设备分级变更", "bar.business_day.configure": "酒吧营业日配置",
  "settlement.high_value_threshold.configure": "高价值判定阈值调整", "inventory.purchase_request": "采购申请", "inventory.purchase_terminate": "采购余量终止",
  // 第十八批 CR 段第 395 条 395-R1（BSM:521「经最高权限审批后才可执行」）：结算配置追溯适用申请。
  "settlement.config.retroactive_apply": "结算配置追溯适用申请", settlement_config_retro_application: "结算配置追溯适用申请单",
  "inventory.warehouse_location.register": "新库位登记", warehouse_location_request: "新库位申请单",   // 第 837 条
  "inventory.supply_contract": "供货合同审批", "inventory.purchase_return": "采购退货", "inventory.purchase_prepayment_resolution": "预付款余额处理",
  "contract.new": "新建合同", "contract.expiry_termination": "合同到期终止", "contract.change": "合同变更", "energy.reading_anomaly_confirm": "能耗异常读数核实",
  "energy.review_settings": "能耗核实期限设置", "dealer.delivery_resolution": "经销交付差异处理", "inventory.quarantine_disposition": "隔离实物处置",
  "inventory.transfer_order.cancel": "要货未出库取消", "inventory.transfer_order.unreturnable": "借用物无法归还", "ticket.reward.rule": "积分规则",
  "ticket.reward.national": "全国积分事项", "ticket.reward.sales_contract": "积分销售合同", "staff.attendance.receipt.review": "领取时刻补证",
  "amusement.reopen": "游乐复开", "bar.bill_reopen": "酒吧账单重开", "amusement.incident_close": "游乐事故关闭", "amusement.group_booking_approve": "游乐团体预订审批",
  "bar.order_item_void": "酒吧订单明细作废", "bar.shift_close": "酒吧交班", "ticketing.refund_approve": "门票退款审批", "ticketing.dynamic_pricing_publish": "动态定价发布",
  "ticketing.verification_reverse": "核销冲正", "inventory.stock_adjust": "库存调整", "inventory.purchase_receive": "采购入库验收",
  "inventory.saved_bottle_claim": "存酒领取", "finance.refund": "财务退款", "finance.offline_payment_confirm": "线下收款确认",
  "customer.home_content.publish": "首页内容发布", "access.position_role_template.delete": "删除岗位模板",
  "access.scope_change": "员工任职范围变更", "access.scope_change.money": "员工任职范围变更（涉钱）", "access.grant_request": "权限授权申请",
  "access.grant_request.money": "权限授权申请（涉钱）",
  // 87-R2：三路调用处传入的对象码（不放进全局 STATUS_LABELS：inspection 在合规提醒页另有「复检」之意）。
  contract_change: "合同变更单", contract_settlement: "合同到期结算单", ticket_reward_config: "积分规则版本", ticket_points_billing_rule: "积分结算规则",
  ticket_points_calendar: "积分结算日历", ticket_points_portal_outage: "积分平台故障登记", ticket_points_objection_resolution: "积分账单异议处理",
  purchase_prepayment_resolution: "预付款余额处理单", inventory_transfer_order: "流转单", inventory_quarantine_disposition: "隔离处置单", supply_contract: "供货合同",
  inventory_purchase_request: "采购申请单", purchase_quantity_resolution: "采购余量处理单", purchase_return: "采购退货单", amusement_business_day_config: "游乐营业日配置", amusement_device_class_change: "游乐设备分级申请",
  energy_reading_verification: "能耗读数核实单", energy_review_settings: "能耗核实设置", high_value_threshold: "高价值判定阈值", dealer_return_freight: "经销首程运费调减",
  dealer_return: "经销退货单", dealer_order_refund: "经销订单退款", dealer_delivery_resolution: "经销交付差异处理单", staff_performance_score: "绩效扣分记录",
  staff_payroll_scheme: "工资方案", staff_payroll_calendar: "计薪日历", staff_payroll_period: "工资期间", staff_performance_rule: "绩效规则",
  staff_attendance_receipt_review: "领取时刻补证单", payroll_tax_version: "税表版本", payroll_tax_assessment: "专业税务认定", staff_shift_batch: "排班发布批次",
  staff_penalty_cap: "工资扣罚上限", bar_payroll_rule: "酒吧薪酬规则", bar_business_day_config: "酒吧营业日配置", inspection: "游乐安全检查",
  amusement_maintenance_record: "游乐维修记录", amusement_incident: "游乐事故", amusement_group_booking: "游乐团体预订", bar_order_item: "酒吧订单明细", bar_shift: "酒吧班次",
  ticket_refund: "门票退款单", ticket_dynamic_pricing_rule: "动态定价规则", verification: "核销记录", inventory_stock_adjustment: "库存调整单", saved_bottle: "存酒",
  finance_refund: "财务退款单", finance_offline_payment_confirmation: "线下收款确认单", customer_home_content: "首页内容", position_role_template: "岗位模板",
  // 第十八批 AM 段第 241 条 241-R1：付款确认的 41 个审批类型与复核对象（付款确认单）。
  ...Object.fromEntries(Object.entries(PAYMENT_TYPE_LABELS).map(([type, label]) => [`finance.payment_confirm.${type}`, `付款确认（${label}）`])),
  payment_confirmation: "付款确认单",
  // 第十八批 AQ 段第 234 条 234-R1（PGM:666）：分红方案调整的审批动作与复核对象（方案版本）。
  "finance.dividend.plan.change": "分红方案调整", dividend_plan: "分红方案",
  // 第十八批 AQ 段第 243 条 243-R1（BSM:1787「由财务、法务核实」）：酒吧关停结算核实的审批动作与复核对象。
  "finance.dividend.closeout.verify": "酒吧关停结算核实", dividend_closeout: "酒吧关停结算",
  "finance.bar_closeout.resume": "酒吧继续经营、恢复分红计期",
  // 第十八批 AX 段第 271 条 271-R1（BSM:1776「调整须经财务、税务、法务三审并由顶层平台公司最终确认」）：分红代扣税率版本同走税费三审与最高确认。
  dividend_tax_rate: "分红代扣税率",
  // 第十八批 DN 段第 694 条 694-R2（BSM:1760「所有税费规则和税费调整均须经过财务审核、税务审核、法务审核，再由顶层平台公司的老板最终确认后生效」）：开票规则版本同走税费三审与最高确认。
  invoice_subject_rule: "开票规则版本",
  // 第十八批 DN 段第 696 条（控制席判定第 4 点，JDN2-36；规矩 53、14）：开票登记录错的改正，申请人的直接上级复核。
  "settlement.invoice.registration_correction": "改正开票登记", settlement_invoice_correction: "开票登记改正申请",
  // 第十八批 ET 段第 753 条 753-R1（BSM:1804「由财务按业务类型逐类配置，经审批后生效」）：封账四流核对配置版本，提交人的直接上级批准。
  "finance.four_flow_config.adjust": "调整封账四流核对配置", finance_four_flow_config: "封账四流核对配置",
  // 第十八批 GU 段 1182-R1（PGM:529「及其他一切业务审批」）：各业务页上一步批的单步审批（同后端 SingleStepApproval）；
  // 门票退款、游乐团体预订、游乐复开三类沿用上面已有的名字。
  "ticketing.safety_exception_approve": "通票安全例外审批", "bar.order_item.void_decide": "退菜退酒审批",
  "bar.order_suspension.cancel_decide": "挂起订单取消审批", "inventory.saved_bottle_remedy.approve": "存酒赔付审批",
  "inventory.high_value.review": "高价值物料复核", "inventory.stocktake.variance_review": "盘点差异复核",
  "inventory.transfer_disposition.review": "要货差异处理财务复核", "dealer.price_catalog.decide": "经销价格目录审批",
  "dealer.inquiry.decide": "经销报价审批", "dealer.order.review": "经销订单审核", "dealer.order.cancel_decide": "经销订单取消审批",
  "dealer.return.decide": "经销退货审批", "settlement.incentive.decide": "短期经营激励审批", "settlement.retro_incentive.decide": "追溯激励审批",
  "settlement.pass_pool_overflow.decide": "超池审批", "settlement.internal_pay_day.decide": "付账日规则审批",
  "finance.dividend_statement.approve": "分红单审批", "bar.frozen_deposit.decide": "坏账冻结定金处置",
  "staff.leave.review": "请假审批", "staff.leave.revoke_review": "销假审批", "staff.registration.review": "员工注册审批",
  "staff.device.rebind_review": "员工换机审批", "inventory.saved_bottle_renewal.review": "代办存酒转存复核",
  "inventory.manual_pickup.review": "人工例外取酒复核", "inventory.handover_exception.review": "溯源交接异常复核",
  "inventory.transfer_order.supplier_review": "要货单供货主体审核", "customer.blacklist.decide": "客人黑名单审批",
  "customer.student_cert.review": "学生认证审核", "dealer.admission.review": "经销商准入审批", "facility.site_entry.review": "进场审批",
  "governance.data_cleanup.approve": "数据清理审批", "governance.entity_delete.approve": "资料删除审批",
};

export function formatReviewValue(value?: string | null) {
  if (!value) return "-";
  const label = REVIEW_LABELS[value] ?? formatBusinessStatus(value);
  return /[a-zA-Z]/.test(label) ? "未识别类型" : label;
}
