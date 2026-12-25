// 文件版本：V0.34
import type { AdminAccountForm, AdminNavGroup, AdminRoute, PermissionDefinitionRow } from "./types";

export const adminRoutes: AdminRoute[] = [
  { pageId: "ADM-OV-001", label: "总控驾驶舱", module: "总控", group: "overview", route: "/admin/overview", requiredPermissions: ["analytics.dashboard.view"] },
  { pageId: "ADM-ACC-001", label: "员工账号", module: "账号权限", group: "access", route: "/admin/access/users", requiredPermissions: ["access.user.view"] },
  { pageId: "ADM-ACC-002", label: "权限模板", module: "账号权限", group: "access", route: "/admin/access/permission-templates", requiredPermissions: ["access.permission_template.view"] },
  { pageId: "ADM-ACC-003", label: "访问治理工作台", module: "账号权限", group: "access", route: "/admin/access/governance", requiredPermissions: ["access.role.assign"] },
  { pageId: "ADM-ACC-004", label: "组织层级与审批线", module: "账号权限", group: "access", route: "/admin/access/org-hierarchy", requiredPermissions: ["access.role.assign"] },
  { pageId: "ADM-TKT-001", label: "票务策略", module: "票务", group: "ticketing", route: "/admin/ticketing/policies", requiredPermissions: ["ticket.product.view"] },
  { pageId: "ADM-BAR-001", label: "卡座与订台", module: "酒吧", group: "bar", route: "/admin/bar/table-sessions", requiredPermissions: ["bar.table_session.view", "bar.table.view", "bar.reservation.view", "bar.order.view"] },
  { pageId: "ADM-FIN-001", label: "应收应付台账", module: "财务", group: "finance", route: "/admin/finance/ar-ap-ledger", requiredPermissions: ["finance.ar_ap.view"] },
  { pageId: "ADM-FIN-005", label: "通票结算审阅", module: "财务", group: "finance", route: "/admin/finance/settlement-review", requiredPermissions: ["finance.settlement.view"] },
  { pageId: "ADM-INT-001", label: "供应商适配器", module: "第三方", group: "integration", route: "/admin/integrations/adapters", requiredPermissions: ["integration.provider_adapter.view"] },
  { pageId: "ADM-OPS-001", label: "上线流程", module: "运维", group: "ops", route: "/admin/ops/readiness", requiredPermissions: ["ops.production_readiness.view"] },
  { pageId: "ADM-OPS-002", label: "数据清理工具", module: "运维", group: "ops", route: "/admin/ops/data-cleanup", requiredPermissions: ["data.cleanup.request"] },
  { pageId: "ADM-GOV-001", label: "集团/综合体拓扑", module: "治理", group: "governance", route: "/admin/governance/topology", requiredPermissions: ["governance.project.view", "governance.space.view", "merchant.profile.view"] },
  { pageId: "ADM-GOV-002", label: "组织与商户档案", module: "治理", group: "governance", route: "/admin/governance/organizations", requiredPermissions: ["merchant.profile.view", "governance.project.view"] },
  { pageId: "ADM-GOV-003", label: "四类主体绑定", module: "治理", group: "governance", route: "/admin/governance/subject-bindings", requiredPermissions: ["entity.binding.view"] },
  { pageId: "ADM-CONT-001", label: "合同生命周期工作台", module: "合同", group: "governance", route: "/admin/contracts", requiredPermissions: ["contract.draft.manage"] },
  { pageId: "ADM-LEASE-001", label: "招商工作台", module: "招商租赁", group: "governance", route: "/admin/leasing/workbench", requiredPermissions: ["leasing.lead.manage", "leasing.intent.manage", "leasing.brand.manage"] },
  { pageId: "ADM-FAC-001", label: "楼宇运营工作台", module: "物业/楼宇", group: "ops", route: "/admin/facility/workbench", requiredPermissions: ["facility.equipment.manage"] },
  { pageId: "ADM-PARK-001", label: "停车场工作台", module: "停车场", group: "ops", route: "/admin/parking/workbench", requiredPermissions: ["parking.ops.view", "parking.config.manage", "parking.vehicle.manage", "parking.release.record"] },
  { pageId: "ADM-FAC-002", label: "进场审批", module: "物业/楼宇", group: "ops", route: "/admin/facility/site-entry-review", requiredPermissions: ["facility.site_entry.review"], accountForms: ["platform"] },
  { pageId: "ADM-FAC-003", label: "施工验收", module: "物业/楼宇", group: "ops", route: "/admin/facility/site-entry-acceptance", requiredPermissions: ["facility.site_entry.accept"], accountForms: ["platform"] },
  { pageId: "ADM-FAC-004", label: "楼宇巡检待确认", module: "物业/楼宇", group: "ops", route: "/admin/facility/inspection-confirm", requiredPermissions: [], accountForms: ["platform"] },
  { pageId: "ADM-ENE-001", label: "能源工作台", module: "物业/楼宇", group: "ops", route: "/admin/energy/workbench", requiredPermissions: ["energy.reading.manage", "energy.meter.manage", "energy.reading.approve"] },
  { pageId: "ADM-GOV-005", label: "商户准入审批流水", module: "治理", group: "governance", route: "/admin/governance/admission-audits", requiredPermissions: ["merchant.profile.view", "entity.binding.view", "contract.view"] },
  { pageId: "ADM-GOV-006", label: "主管复核与违规阻断", module: "治理", group: "governance", route: "/admin/governance/supervisor-review", requiredPermissions: ["governance.supervisor_review.view"] },
  { pageId: "ADM-TKT-002", label: "动态定价", module: "票务", group: "ticketing", route: "/admin/ticketing/dynamic-pricing", requiredPermissions: ["ticket.dynamic_pricing.view"] },
  { pageId: "ADM-TKT-003", label: "出票与核销追踪", module: "票务", group: "ticketing", route: "/admin/ticketing/orders", requiredPermissions: ["ticket.order.read", "ticket.entitlement.view", "ticket.verify.view"] },
  { pageId: "ADM-TKT-004", label: "门票积分配置", module: "票务", group: "ticketing", route: "/admin/ticketing/reward-configs", requiredPermissions: ["ticket.reward.config.view"] },
  // ROOT-03-R28（BSM 第 777 行「学生票要票务运营岗人工审核证件 + 学信网核验通过才可用」）。
  { pageId: "ADM-TKT-005", label: "学生认证审核", module: "票务", group: "ticketing", route: "/admin/ticketing/student-certifications", requiredPermissions: ["ticket.student_cert.review"] },
  { pageId: "ADM-BAR-002", label: "订单/出品/账单", module: "酒吧", group: "bar", route: "/admin/bar/orders", requiredPermissions: ["bar.order.view"] },
  { pageId: "ADM-BAR-003", label: "存酒", module: "酒吧", group: "bar", route: "/admin/bar/stored-wine", requiredPermissions: ["bar.saved_bottle.manage"] },
  { pageId: "ADM-BAR-004", label: "销售提成", module: "酒吧", group: "bar", route: "/admin/bar/commissions", requiredPermissions: ["bar.table_commission.calculate"] },
  { pageId: "ADM-BAR-005", label: "商品管理", module: "酒吧", group: "bar", route: "/admin/bar/products", requiredPermissions: ["bar.product.view"] },
  { pageId: "ADM-BAR-006", label: "套餐管理", module: "酒吧", group: "bar", route: "/admin/bar/combos", requiredPermissions: ["bar.combo.view"] },
  { pageId: "ADM-BAR-007", label: "酒吧小费与服务费", module: "酒吧", group: "bar", route: "/admin/bar/service-payroll", requiredPermissions: ["bar.payroll.view"] },
  { pageId: "ADM-AMU-001", label: "项目与场次", module: "游乐", group: "amusement", route: "/admin/amusement/sessions", requiredPermissions: ["amusement.session.view"] },
  { pageId: "ADM-AMU-002", label: "团体/包场", module: "游乐", group: "amusement", route: "/admin/amusement/group-bookings", requiredPermissions: ["amusement.group_booking.view"] },
  { pageId: "ADM-AMU-003", label: "安全巡检/事故", module: "游乐", group: "amusement", route: "/admin/amusement/safety-incidents", requiredPermissions: ["amusement.safety_inspection.view"] },
  { pageId: "ADM-AMU-004", label: "巡检到期任务", module: "游乐", group: "amusement", route: "/admin/amusement/inspection-tasks", requiredPermissions: ["amusement.safety_inspection.view"] },
  { pageId: "ADM-AMU-005", label: "游乐核销记录", module: "游乐", group: "amusement", route: "/admin/amusement/verification-records", requiredPermissions: ["amusement.verification.view"] },
  { pageId: "ADM-AMU-006", label: "全园故障状态", module: "游乐", group: "amusement", route: "/admin/amusement/park-wide-faults", requiredPermissions: ["amusement.park_fault.view"] },
  { pageId: "ADM-AMU-007", label: "全园故障补偿", module: "游乐", group: "amusement", route: "/admin/amusement/fault-compensation", requiredPermissions: ["amusement.park_fault.view"] },
  { pageId: "ADM-AMU-008", label: "营业日配置", module: "游乐", group: "amusement", route: "/admin/amusement/business-day-configs", requiredPermissions: ["amusement.business_day.view", "bar.business_day.view"] },
  { pageId: "ADM-INV-001", label: "库存台账", module: "库存", group: "inventory", route: "/admin/inventory/ledger", requiredPermissions: ["inventory.stock.view"] },
  { pageId: "ADM-INV-002", label: "跨主体调拨与借调", module: "库存", group: "inventory", route: "/admin/inventory/transfers", requiredPermissions: ["inventory.transfer_order.view"] },
  { pageId: "ADM-INV-003", label: "采购与退供", module: "库存", group: "inventory", route: "/admin/inventory/purchases", requiredPermissions: ["inventory.purchase_request.view"] },
  // 第十八批第 24 条 24-R2：库存高价值复核（门店主管复核码或财务应收应付管理码任一可进）。
  { pageId: "ADM-INV-004", label: "高价值复核", module: "库存", group: "inventory", route: "/admin/inventory/high-value-reviews", requiredPermissions: ["inventory.high_value.review", "finance.ar_ap.manage"] },
  // 第十八批 F 段第 14 条 14-R4：交接链与补录（原扫码五段与人工补录并列、缺扫码段发起补录）。
  { pageId: "ADM-INV-005", label: "交接链与补录", module: "库存", group: "inventory", route: "/admin/inventory/trace-handovers", requiredPermissions: ["inventory.handover.scan"] },
  // 第十八批 BF 段第 351 条 351-R1（BSM:1164「记录入库、出库、调拨、盘点、报损、报溢和库存调整。」）：库存盘点页。
  { pageId: "ADM-INV-006", label: "库存盘点", module: "库存", group: "inventory", route: "/admin/inventory/stocktakes", requiredPermissions: ["inventory.stocktake.view"] },
  { pageId: "ADM-DLR-001", label: "经销商准入与价格目录", module: "经销", group: "inventory", route: "/admin/dealers/admission", requiredPermissions: ["dealer.view"] },
  { pageId: "ADM-DLR-002", label: "经销订单与履约", module: "经销", group: "inventory", route: "/admin/dealers/orders", requiredPermissions: ["dealer.order.view"] },
  { pageId: "ADM-DLR-003", label: "经销退货与开票", module: "经销", group: "inventory", route: "/admin/dealers/returns", requiredPermissions: ["dealer.return.view"] },
  { pageId: "ADM-FIN-002", label: "对账差异", module: "财务", group: "finance", route: "/admin/finance/reconciliation", requiredPermissions: ["finance.reconciliation.view"] },
  { pageId: "ADM-FIN-003", label: "退款分级授权", module: "财务", group: "finance", route: "/admin/finance/refund-authority", requiredPermissions: ["refund.authority.view"] },
  { pageId: "ADM-FIN-004", label: "物业费管理", module: "财务", group: "finance", route: "/admin/finance/property-fee", requiredPermissions: ["finance.property_fee.manage"] },
  { pageId: "ADM-FIN-006", label: "商户费用台账", module: "财务", group: "finance", route: "/admin/finance/merchant-expenses", requiredPermissions: ["finance.merchant_expense.view"] },
  { pageId: "ADM-FIN-007", label: "持股分红", module: "财务", group: "finance", route: "/admin/finance/dividends", requiredPermissions: ["finance.dividend.view"], accountForms: ["platform"] },
  { pageId: "ADM-FIN-010", label: "税费申报登记", module: "财务", group: "finance", route: "/admin/finance/entity-taxes", requiredPermissions: ["finance.entity_tax.view"] },
  { pageId: "ADM-FIN-009", label: "积分追回与豁免", module: "财务", group: "finance", route: "/admin/finance/points-recoveries", requiredPermissions: ["finance.points_recovery.view"] },
  { pageId: "ADM-FIN-008", label: "门票积分月结", module: "财务", group: "finance", route: "/admin/finance/ticket-points-bills", requiredPermissions: ["ticket.points.billing.view"] },
  { pageId: "ADM-STL-001", label: "结算配置中心", module: "结算", group: "settlement", route: "/admin/settlement/config", requiredPermissions: ["settlement.config.view"] },
  { pageId: "ADM-STL-002", label: "开票清单", module: "结算", group: "settlement", route: "/admin/settlement/invoice-items", requiredPermissions: ["settlement.invoice.view"] },
  { pageId: "ADM-STL-003", label: "内部结算价目录", module: "结算", group: "settlement", route: "/admin/settlement/internal-price-catalog", requiredPermissions: ["settlement.config.view", "settlement.internal_price.submit"] },
  { pageId: "ADM-STL-004", label: "演出合同与履约结算", module: "结算", group: "settlement", route: "/admin/settlement/media-shows", requiredPermissions: ["media.performance.view"] },
  { pageId: "ADM-MER-001", label: "商户服务工单", module: "商户服务", group: "governance", route: "/admin/merchant-service/tickets", requiredPermissions: ["merchant.service_work_order.view"] },
  { pageId: "ADM-MER-002", label: "商户授权工作台", module: "商户门户", group: "governance", route: "/admin/merchant-portal/scope", requiredPermissions: ["merchant.service_work_order.view", "merchant.billing.view"] },
  { pageId: "ADM-VND-001", label: "外包维保工单", module: "外包工作台", group: "vendor", route: "/admin/vendor/work-orders", requiredPermissions: ["facility.work_order.view_assigned", "merchant.service_work_order.process_assigned"], accountForms: ["vendor"] },
  { pageId: "ADM-GOV-007", label: "空间类型字典", module: "治理", group: "governance", route: "/admin/governance/space-types", requiredPermissions: ["governance.space.view"] },
  { pageId: "ADM-GOV-008", label: "场地营业时间", module: "治理", group: "governance", route: "/admin/governance/venue-business-hours", requiredPermissions: ["governance.space.view"] },
  { pageId: "ADM-GOV-009", label: "审批链与节点裁决", module: "治理", group: "governance", route: "/admin/governance/approval-chain", requiredPermissions: ["governance.supervisor_review.view"] },
  { pageId: "ADM-GOV-010", label: "商户处罚记录", module: "治理", group: "governance", route: "/admin/governance/merchant-penalties", requiredPermissions: ["merchant.penalty.record"] },
  // 第十八批 GU 段 1182-R3（PGM:529「催办不成功，代批」）：升级后的上一级多半没有原审批的权限码，登录即可进，后端只列升级给本人的单。
  { pageId: "ADM-GOV-011", label: "超时待批", module: "治理", group: "governance", route: "/admin/governance/escalated-approvals", requiredPermissions: [], accountForms: ["platform", "merchant"] },
  { pageId: "ADM-VND-004", label: "外包下属账号", module: "外包工作台", group: "vendor", route: "/admin/vendor/subordinates", requiredPermissions: ["partner.subordinate.view"], accountForms: ["vendor"] },
  { pageId: "ADM-TER-001", label: "终端开关矩阵", module: "终端", group: "integration", route: "/admin/terminals/switch-matrix", requiredPermissions: ["terminal.switch.view"] },
  { pageId: "ADM-TER-002", label: "终端设备", module: "终端", group: "integration", route: "/admin/terminals/devices", requiredPermissions: ["terminal.switch.view"] },
  { pageId: "ADM-TER-003", label: "工作手机白名单", module: "终端", group: "integration", route: "/admin/terminals/mdm-whitelist", requiredPermissions: ["mdm.policy.manage"] },
  { pageId: "ADM-CUS-001", label: "客人账号管理", module: "客人", group: "governance", route: "/admin/customers/accounts", requiredPermissions: ["customer.account.manage"] },
  { pageId: "ADM-CUS-002", label: "券台账管理", module: "客人", group: "governance", route: "/admin/customers/vouchers", requiredPermissions: ["customer.voucher.view"] },
  // ADM-CUS-003「积分规则配置」已于 2026-07-28 停用下线（V352）：该页所配四项口径全被别的活表接管，
  // 改任何字段都不影响任何计算，运营改完以为生效实际无效。积分口径统一在结算配置中心配置。
  { pageId: "ADM-CUS-004", label: "会员等级与忠诚度", module: "客人", group: "governance", route: "/admin/customers/loyalty-config", requiredPermissions: ["customer.loyalty.view"] },
  { pageId: "ADM-CUS-005", label: "储值规则配置", module: "客人", group: "governance", route: "/admin/customers/stored-value-rules", requiredPermissions: ["customer.stored_value.refund"] },
  { pageId: "ADM-CUS-006", label: "储值开卡与退卡", module: "客人", group: "governance", route: "/admin/customers/stored-value-refunds", requiredPermissions: ["customer.stored_value.refund", "customer.stored_value.freeze", "customer.stored_value.topup"] },
  { pageId: "ADM-CUS-007", label: "储值台账", module: "客人", group: "governance", route: "/admin/customers/stored-value-ledger", requiredPermissions: ["customer.stored_value.view"] },
  { pageId: "ADM-INT-004", label: "短信通知开关", module: "第三方接入", group: "integration", route: "/admin/integrations/sms-switches", requiredPermissions: ["terminal.switch.view"] },
  { pageId: "ADM-LEASE-002", label: "租赁状态看板", module: "招商租赁", group: "governance", route: "/admin/leasing/rental-status", requiredPermissions: ["contract.draft.manage"] },
  { pageId: "ADM-VND-002", label: "外包巡检任务", module: "外包工作台", group: "vendor", route: "/admin/vendor/inspections", requiredPermissions: ["facility.inspection.view_assigned"], accountForms: ["vendor"] },
  { pageId: "ADM-VND-003", label: "外包进场报备", module: "外包工作台", group: "vendor", route: "/admin/vendor/site-entries", requiredPermissions: ["facility.site_entry.view_assigned"], accountForms: ["vendor"] },
  { pageId: "ADM-INT-002", label: "回调/轮询/补偿", module: "第三方", group: "integration", route: "/admin/integrations/events", requiredPermissions: ["integration.retry.view", "integration.compensation.view", "integration.order_sync.view", "integration.reconciliation.view"] },
  { pageId: "ADM-INT-003", label: "第三方开关", module: "第三方", group: "integration", route: "/admin/integrations/switches", requiredPermissions: ["terminal.switch.view"] },
  { pageId: "ADM-INT-005", label: "渠道映射维护", module: "第三方", group: "integration", route: "/admin/integrations/channel-maps", requiredPermissions: ["integration.channel_store_map.view"] },
  { pageId: "ADM-RISK-001", label: "风控预警", module: "风控", group: "risk", route: "/admin/risk/alerts", requiredPermissions: ["analytics.risk_alert.view"] },
  // 第十八批 BC 段第 369 条 369-R2（BSM:1657「新增「异常预警」页面」）：读统一风控预警队列，查看、认领、转办与处置。
  { pageId: "ADM-RISK-002", label: "异常预警", module: "风控", group: "risk", route: "/admin/risk/exception-alerts", requiredPermissions: ["risk_alert.view"] },
  { pageId: "ADM-EVD-001", label: "审计事件", module: "审计", group: "audit", route: "/admin/audit/events", requiredPermissions: ["evidence.event.view"] },
  { pageId: "ADM-SEC-001", label: "我的导出", module: "审计", group: "audit", route: "/admin/security/my-exports", requiredPermissions: [] },
  { pageId: "ADM-SEC-002", label: "暗纹与导出密码反查", module: "审计", group: "audit", route: "/admin/security/watermark-trace", requiredPermissions: ["security.watermark.trace"] },
  { pageId: "ADM-ANA-001", label: "经营分析", module: "分析", group: "overview", route: "/admin/analytics/business", requiredPermissions: ["analytics.dashboard.view"] },
  { pageId: "ADM-ANA-002", label: "集团总览", module: "分析", group: "overview", route: "/admin/analytics/group-overview", requiredPermissions: ["analytics.group.view"] },
  { pageId: "ADM-ANA-004", label: "欠费与回款", module: "分析", group: "overview", route: "/admin/analytics/receivables", requiredPermissions: ["finance.ar_ap.view"] },
  { pageId: "ADM-ANA-005", label: "出租与到期", module: "分析", group: "overview", route: "/admin/analytics/occupancy", requiredPermissions: ["contract.view"] },
  { pageId: "ADM-ANA-006", label: "工单时效", module: "分析", group: "overview", route: "/admin/analytics/work-order-sla", requiredPermissions: ["facility.work_order.manage"] },
  { pageId: "ADM-ANA-007", label: "能耗分析", module: "分析", group: "overview", route: "/admin/analytics/energy", requiredPermissions: ["energy.reading.manage"] },
  { pageId: "ADM-ANA-008", label: "月度对比", module: "分析", group: "overview", route: "/admin/analytics/monthly", requiredPermissions: ["analytics.dashboard.view"] },
  { pageId: "ADM-ANA-009", label: "只读经营分析", module: "分析", group: "overview", route: "/admin/analytics/t3a-readonly", requiredPermissions: ["analytics.dashboard.view"] },
  { pageId: "ADM-ANA-012", label: "指标明细", module: "分析", group: "overview", route: "/admin/metric-detail", requiredPermissions: ["analytics.dashboard.view"] },
  { pageId: "ADM-ANA-013", label: "放弃权益额外收入", module: "分析", group: "overview", route: "/admin/analytics/abandoned-entitlement-revenue", requiredPermissions: ["analytics.dashboard.view"] },
  { pageId: "ADM-STF-001", label: "排班与考勤", module: "人事", group: "ops", route: "/admin/staff/shifts", requiredPermissions: ["staff.shift.manage"] },
  { pageId: "ADM-STF-002", label: "薪酬与请假", module: "人事", group: "ops", route: "/admin/staff/payroll", requiredPermissions: ["staff.payroll.manage", "staff.shift.manage"] },
  { pageId: "ADM-STF-003", label: "税表与专业认定", module: "人事", group: "ops", route: "/admin/staff/tax-brackets", requiredPermissions: ["staff.payroll.manage", "staff.tax_bracket.manage"] },
  { pageId: "ADM-STF-004", label: "员工档案", module: "人事", group: "ops", route: "/admin/staff/profiles", requiredPermissions: ["staff.profile.view"] },
  { pageId: "ADM-SVC-001", label: "服务点单", module: "服务", group: "ops", route: "/admin/services/orders", requiredPermissions: ["service.catalog.manage"] },
  { pageId: "ADM-ANA-003", label: "经营参数", module: "分析", group: "overview", route: "/admin/analytics/operating-params", requiredPermissions: ["analytics.dashboard.view", "platform.sensitive_operation_range.manage"] },
  { pageId: "ADM-ANA-010", label: "AI阈值", module: "分析", group: "overview", route: "/admin/analytics/ai-thresholds", requiredPermissions: ["analytics.dashboard.view"] },
  { pageId: "ADM-ANA-011", label: "提醒与留存天数配置", module: "分析", group: "overview", route: "/admin/analytics/notification-windows", requiredPermissions: ["analytics.dashboard.view"] },
  { pageId: "ADM-MER-003", label: "我的账单", module: "商户专区", group: "merchant", route: "/admin/merchant-zone/bills", requiredPermissions: ["merchant.billing.view"], accountForms: ["merchant"] },
  { pageId: "ADM-MER-004", label: "我的工单", module: "商户专区", group: "merchant", route: "/admin/merchant-zone/work-orders", requiredPermissions: ["merchant.service_work_order.view"], accountForms: ["merchant"] },
  { pageId: "ADM-MER-005", label: "我的对账", module: "商户专区", group: "merchant", route: "/admin/merchant-zone/settlements", requiredPermissions: ["merchant.portal.settlement.view"], accountForms: ["merchant"] },
  { pageId: "ADM-MER-006", label: "我的合同", module: "商户专区", group: "merchant", route: "/admin/merchant-zone/contracts", requiredPermissions: ["contract.view"], accountForms: ["merchant"] },
  { pageId: "ADM-MER-007", label: "费用通知", module: "商户专区", group: "merchant", route: "/admin/merchant-zone/fee-recipients", requiredPermissions: ["merchant.portal.fee_recipient.manage"], accountForms: ["merchant"] },
  { pageId: "ADM-MER-008", label: "我的分红", module: "商户专区", group: "merchant", route: "/admin/merchant-zone/dividends", requiredPermissions: ["finance.dividend.view"], accountForms: ["merchant"] },
  { pageId: "ADM-MER-009", label: "员工车辆", module: "商户专区", group: "merchant", route: "/admin/merchant-zone/staff-vehicles", requiredPermissions: ["parking.vehicle.manage"], accountForms: ["merchant"] },
  { pageId: "ADM-MER-010", label: "我的证照", module: "商户专区", group: "merchant", route: "/admin/merchant-zone/licenses", requiredPermissions: ["compliance.expiry_item.view", "compliance.reminder.view"], accountForms: ["merchant"] },
  { pageId: "ADM-MER-011", label: "让利申请", module: "商户专区", group: "merchant", route: "/admin/merchant-zone/concession-applications", requiredPermissions: ["merchant.portal.concession.apply"], accountForms: ["merchant"] },
  { pageId: "ADM-FLR-001", label: "商场平面图导入", module: "地产/空间", group: "ops", route: "/admin/space/floor-plans", requiredPermissions: ["floor_plan.view"] },
  { pageId: "ADM-COMP-001", label: "合规到期提醒台账", module: "合规", group: "compliance", route: "/admin/compliance/reminders", requiredPermissions: ["compliance.reminder.view"] },
  { pageId: "ADM-COMP-002", label: "企微会话合规监察", module: "合规", group: "compliance", route: "/admin/compliance/wecom", requiredPermissions: ["wecom.risk_hit.view"] },
  // 第十八批 BE 段第 343 条 343-R1（BSM:569「后台另设「已存档内容」页」）：持任一分类的查看权限即可进入（同 ArchivedContentPage 的 ARCHIVED_CONTENT_VIEW_PERMISSIONS）；持 governance.project.view／manage 的也可进入，看、设页尾一次性存档条数上限（第 454 条 J454-04、J454-27）。
  // 放在表末：权限域到菜单模块的归并按先出现的页面算，这一行不改变各权限域原来归到的模块。
  { pageId: "ADM-OPS-003", label: "已存档内容", module: "运维", group: "ops", route: "/admin/ops/archived-content", requiredPermissions: ["merchant.profile.view", "ticket.product.view", "ticket.price_variant.view", "ticket.entitlement.view", "bar.product.view", "bar.category.view", "bar.combo.view", "bar.reservation.view", "staff.profile.view", "facility.equipment.manage", "merchant.service_work_order.view", "service.catalog.manage", "governance.space.view", "amusement.project_entitlement.manage", "access.role.assign", "governance.project.view", "governance.project.manage"] },
];

// 第 23 条：敏感页（PGM:687「凡页面上出现上述两类必须强制脱敏内容的，这个页面就是敏感页」）的页面编号，清单由 23-R5 定；
// 外壳登记打开（page-views）时按它报 sensitive。不放在路由对象上：页面矩阵校验按路由对象的固定写法解析。
// 23-R5：按页面上（含子面板、明细抽屉）出现 PGM:686 两类内容判，掩码显示也算；员工姓名、所属部门与公司不算；DEC-R8-40 已判清单外的
// 商户专区费用通知接收人手机号（ADM-MER-007）不算。逐页依据见 platform-governance-prd §15A.3。
export const SENSITIVE_PAGE_IDS = new Set<string>([
  // 个人信息（姓名、手机号、证件信息、人脸与生物特征、住址、支付账号、精确位置）
  "ADM-TKT-005", "ADM-CUS-001", "ADM-BAR-001", "ADM-BAR-002", "ADM-BAR-003", "ADM-GOV-002", "ADM-GOV-005", "ADM-STF-004",
  "ADM-LEASE-001", "ADM-FAC-001", "ADM-VND-003", "ADM-FAC-002", "ADM-FAC-003", "ADM-AMU-002", "ADM-COMP-002", "ADM-CUS-006",
  "ADM-CUS-007", // 364-R2：储值台账页上有客人掩码手机号
  // 指标明细（新增会员明细的脱敏手机号、团体预约明细的客户姓名）
  "ADM-ANA-012",
  // 个人信息与供应链价格（经销商联系人手机号、经销价目）
  "ADM-DLR-001", "ADM-DLR-002", "ADM-DLR-003",
  // 敏感经营数据（内部结算价、成本价、采购价、毛利、分账底价、域内补贴缺口、供应链价格）
  "ADM-STL-001", "ADM-STL-003", "ADM-TKT-001", "ADM-BAR-005", "ADM-BAR-006", "ADM-INV-001", "ADM-INV-002", "ADM-INV-003",
  "ADM-CUS-002", "ADM-AMU-007", "ADM-PARK-001", "ADM-GOV-009", "ADM-EVD-001", // 888-R3：审计事件页可展开 AI 预填批次里的内部结算价
]);

// 业务域分组顺序与展示文案（frontend-admin §4.3：8 业务域 + 平台域聚合）。
// 渲染顺序即此数组顺序；未在 adminRoutes 中出现的分组会被 AdminApp 自动跳过。
export const adminNavGroupOrder: AdminNavGroup[] = [
  "overview",
  "merchant",
  "ticketing",
  "bar",
  "inventory",
  "amusement",
  "finance",
  "settlement",
  "vendor",
  "governance",
  "integration",
  "access",
  "risk",
  "compliance",
  "audit",
  "ops",
];

export const adminNavGroupLabels: Record<AdminNavGroup, string> = {
  overview: "看板/分析",
  merchant: "商户专区",
  ticketing: "票务",
  bar: "酒吧",
  inventory: "库存",
  amusement: "游乐",
  finance: "财务",
  settlement: "结算配置中心",
  vendor: "外包工作台",
  governance: "治理/合同",
  integration: "第三方对接",
  access: "账号权限",
  risk: "风控",
  compliance: "合规",
  audit: "审计",
  ops: "运维",
};

export type AdminNavGroupView = {
  key: AdminNavGroup;
  label: string;
  routes: AdminRoute[];
};

/**
 * 把扁平 adminRoutes 折叠成两级分组视图，供 AdminApp 渲染可折叠菜单。
 * 缺 group 字段的路由回落到 "ops"，保证不丢项。
 */
export function groupedAdminRoutes(): AdminNavGroupView[] {
  return adminNavGroupOrder
    .map((key) => ({
      key,
      label: adminNavGroupLabels[key],
      routes: adminRoutes.filter((route) => (route.group ?? "ops") === key),
    }))
    .filter((group) => group.routes.length > 0);
}

export function findAdminRoute(pathname: string) {
  return adminRoutes.find((route) => route.route === pathname) ?? adminRoutes[0]!;
}

export function permissionCode(row: PermissionDefinitionRow) {
  return row.permissionCode ?? row.code ?? "";
}

/**
 * 权限点按左侧菜单模块分组（权限模板页、访问治理工作台新建角色共用）：从 adminRoutes 派生「权限域→菜单模块」，
 * 并按菜单模块出现顺序排列，使管理员按左侧目录的思路勾选权限。未匹配任何菜单的域归入「其他」置末。
 */
export function groupPermissionsByMenuModule(permissions: PermissionDefinitionRow[]): [string, PermissionDefinitionRow[]][] {
  const domainToModule = new Map<string, string>();
  const moduleOrder: string[] = [];
  for (const route of adminRoutes) {
    if (!moduleOrder.includes(route.module)) moduleOrder.push(route.module);
    for (const code of route.requiredPermissions ?? []) {
      const dom = code.split(".")[0];
      if (dom && !domainToModule.has(dom)) domainToModule.set(dom, route.module);
    }
  }
  const groups = new Map<string, PermissionDefinitionRow[]>();
  for (const row of permissions) {
    const domain = row.domain ?? permissionCode(row).split(".")[0] ?? "other";
    const moduleName = domainToModule.get(domain) ?? "其他";
    groups.set(moduleName, [...(groups.get(moduleName) ?? []), row]);
  }
  return [...moduleOrder, "其他"]
    .filter((m) => groups.has(m))
    .map((m) => [m, groups.get(m)!] as [string, PermissionDefinitionRow[]]);
}

/**
 * 账号形态判定（登录响应 user 字段）：
 * 外包机构账号 accountType=outsourced_vendor（后端 AuthorizationService 同口径）；
 * 平台/员工账号 accountType=platform_admin：即便种子数据挂了 merchantId 也归平台形态，
 *   否则会误当商户放行商户专区自助页（后端仍以登录主体判权 → 400 merchant_id is required）；
 * 其余带 merchantId 的账号看 merchantId（真实商户归属账号，与 merchant_portal 终端上报同口径）。
 */
export function accountFormOf(user: { accountType?: string | null; merchantId?: string | null } | null | undefined): AdminAccountForm {
  if (user?.accountType === "outsourced_vendor") return "vendor";
  if (user?.accountType === "platform_admin") return "platform";
  if (user?.merchantId) return "merchant";
  return "platform";
}

/** 该路由是否对某账号形态展示；未标 accountForms 的路由对全部形态展示。 */
export function routeAllowsAccountForm(route: AdminRoute, form: AdminAccountForm): boolean {
  return !route.accountForms || route.accountForms.includes(form);
}

/** 形态不匹配时的业务化提示（不再放请求打 403/400）。 */
export function accountFormHint(route: AdminRoute): string {
  if (route.accountForms?.includes("vendor")) return "此页面供外包机构账号使用，当前账号无需使用。";
  if (route.accountForms?.includes("merchant")) return "此页面供商户账号使用，当前账号无需使用。";
  return "此页面不适用于当前账号形态。";
}

/**
 * 第 25 条 25-R3：商户手机应用里不开的页面。BSM:1886 商户 App「在授权业务范围内移动处理本商户经营、对账、结算和看板」，
 * 比 BSM:1881 商户侧页面少「供应/库存」与「员工」：库存与经销、账号权限、人事、员工车辆在 App 里不显示、不进入。
 */
export function merchantAppExcluded(route: AdminRoute): boolean {
  return route.group === "inventory" || route.group === "access" || route.module === "人事" || route.pageId === "ADM-MER-009";
}
