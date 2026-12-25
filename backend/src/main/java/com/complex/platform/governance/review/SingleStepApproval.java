package com.complex.platform.governance.review;

// 文件版本：V0.01

import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 第十八批 GU 段第 1182 条（PGM:529「任一业务审批节点超过后台配置的时限……未处理的，系统自动提醒并升级到该节点的上一级」「适用于……其他一切业务审批」）：
 * 不走统一复核单、只由一个人批准或驳回的 35 类审批的唯一登记处。时限清单（{@link SupervisorReviewService#listApprovalDeadlines}）、
 * 提醒与升级（{@link SingleStepApprovalTodoJob}）、上一级代批（{@link SingleStepApprovalService}）都读它；新加一类单步审批只在这里加一行，
 * 能代批的再到代批服务加一行转给原办理方法。
 * 取数片段的八列依次是：单据号、上级单据号、审批步、所属项目、所属商户、申请人账号、摘要、提交时刻；商户只在「谁能批」含商户侧时给；
 * 摘要只写单号、金额、理由，不带手机号，也不带内部结算价。
 */
public enum SingleStepApproval {

    TICKET_REFUND("ticketing.refund_approve", "门票退款审批", true, Side.BOTH, "ticket.refund.approve", "出票与核销追踪", """
            SELECT r.id, NULL::text, CASE WHEN r.reason_code = 'master_override' THEN 'master' ELSE '' END, o.project_id,
                   COALESCE(o.merchant_id, r.merchant_id), r.requested_by,
                   concat_ws('；', '订单 ' || COALESCE(o.order_no, r.target_id), '退款 ' || %s, r.reason), r.created_at
              FROM ticket_refunds r LEFT JOIN ticket_orders o ON o.id = r.target_id WHERE r.status = 'requested'"""
            .formatted(yuan("r.refund_amount_cent"))),

    TICKET_SAFETY("ticketing.safety_exception_approve", "通票安全例外审批", true, Side.PLATFORM, "ticket.refund.approve", "出票与核销追踪", """
            SELECT e.id, NULL::text, '', e.project_id, NULL::text, e.requested_by, concat_ws('；', '订单 ' || o.order_no, e.reason), e.requested_at
              FROM ticket_safety_events e JOIN ticket_orders o ON o.id = e.order_id WHERE e.status = 'pending'""",
            Trait.NIGHT_DUTY, Trait.APPROVE_ONLY),

    BAR_ITEM_VOID("bar.order_item.void_decide", "退菜退酒审批", true, Side.MERCHANT, "bar.order_item.void_decide", "订单/出品/账单", """
            SELECT v.id, NULL::text, '', NULL::text, v.merchant_id, v.requested_by_user_id,
                   concat_ws('；', '点单 ' || v.order_id, '金额 ' || %s, v.reason), v.created_at
              FROM bar_order_item_voids v WHERE v.status = 'pending'""".formatted(yuan("v.amount_cent"))),

    /** 经理批准后状态不变、在等明细高价值复核，故另看取消裁定时刻；办理方法认订单号，单据号就用订单号。 */
    BAR_SUSPENSION_CANCEL("bar.order_suspension.cancel_decide", "挂起订单取消审批", true, Side.MERCHANT, "bar.bill.hang_cancel", "订单/出品/账单", """
            SELECT s.order_id, NULL::text, '', s.project_id, s.merchant_id, s.cancel_requested_by,
                   concat_ws('；', '订单 ' || s.order_id, '未付 ' || %s, s.cancel_reason), s.cancel_requested_at
              FROM bar_order_suspensions s WHERE s.status = 'cancel_pending_approval' AND s.cancel_decided_at IS NULL"""
            .formatted(yuan("s.amount_cent"))),

    /** 主管、财务两步并行；存酒已交平台公司保管的，门店不得再办理，只有平台管理员批得了，商户留空。 */
    SAVED_BOTTLE_REMEDY("inventory.saved_bottle_remedy.approve", "存酒赔付审批", true, Side.MERCHANT, "inventory.high_value.review", "存酒", """
            SELECT r.id, NULL::text, st.step, r.project_id, CASE WHEN b.custodian_entity_id IS NULL THEN r.merchant_id END, r.created_by,
                   concat_ws('；', '存酒 ' || r.saved_bottle_id, '赔付 ' || %s, r.reason), r.created_at
              FROM saved_bottle_remedies r JOIN saved_bottles b ON b.id = r.saved_bottle_id
              JOIN (VALUES ('supervisor'), ('finance')) AS st(step)
                ON CASE st.step WHEN 'supervisor' THEN r.supervisor_approved_by ELSE r.finance_approved_by END IS NULL
             WHERE r.customer_delivery_status = 'pending_approval'""".formatted(yuan("r.amount_cent")), Trait.APPROVE_ONLY),

    /** 只有「存酒库房存货处置」分主管、财务两步。 */
    HIGH_VALUE_REVIEW("inventory.high_value.review", "高价值物料复核", true, Side.MERCHANT, "inventory.high_value.review", "高价值复核", """
            SELECT v.id, NULL::text, st.step, NULL::text, v.merchant_id, v.created_by, concat_ws('；', '单据 ' || v.subject_id, v.reason), v.created_at
              FROM inventory_high_value_reviews v JOIN (VALUES (''), ('supervisor'), ('finance')) AS st(step)
                ON CASE WHEN v.subject_type <> 'saved_bottle_stock_disposal' THEN st.step = ''
                        WHEN st.step = 'supervisor' THEN v.supervisor_approved_by IS NULL
                        ELSE st.step = 'finance' AND v.finance_approved_by IS NULL END
             WHERE v.review_status = 'pending'"""),

    STOCKTAKE_VARIANCE("inventory.stocktake.variance_review", "盘点差异复核", true, Side.BOTH, "inventory.stocktake.variance_review", "库存盘点", """
            SELECT v.id, v.stocktake_id, '', w.project_id, s.merchant_id, v.recorded_by,
                   concat_ws('；', '盘点单 ' || s.stocktake_no, '差异数量 ' || v.variance_qty::text), v.created_at
              FROM inventory_variance v JOIN stocktake s ON s.id = v.stocktake_id LEFT JOIN warehouses w ON w.id = s.warehouse_id
             WHERE v.review_status = 'pending'"""),

    TRANSFER_DISPOSITION("inventory.transfer_disposition.review", "要货差异处理财务复核", true, Side.PLATFORM, "finance.ar_ap.manage", "跨主体调拨与借调", """
            SELECT d.id, d.transfer_order_id, '', o.project_id, NULL::text, d.requested_by,
                   concat_ws('；', '要货单 ' || d.transfer_order_id, d.reason), d.requested_at
              FROM inventory_transfer_dispositions d JOIN inventory_transfer_orders o ON o.id = d.transfer_order_id
             WHERE d.status = 'pending_review'"""),

    DEALER_CATALOG("dealer.price_catalog.decide", "经销价格目录审批", true, Side.PLATFORM, "dealer.price_catalog.approve", "经销商准入与价格目录", """
            SELECT g.id, NULL::text, '', d.project_id, NULL::text, g.submitted_by,
                   concat_ws('；', '合同 ' || c.contract_no, '第 ' || g.version || ' 版', g.note), g.submitted_at
              FROM dealer_price_catalogs g JOIN dealer_contracts c ON c.id = g.dealer_contract_id JOIN dealers d ON d.id = c.dealer_id
             WHERE g.status = 'pending_approval'"""),

    /** 摘要只给总额：报价单价属供应链价格，要脱敏。 */
    DEALER_QUOTE("dealer.inquiry.decide", "经销报价审批", true, Side.PLATFORM, "dealer.inquiry.approve", "经销商准入与价格目录", """
            SELECT q.id, NULL::text, '', d.project_id, NULL::text, q.quoted_by,
                   concat_ws('；', '询价 ' || q.id, '金额 ' || %s, q.note), q.quoted_at
              FROM dealer_inquiries q JOIN dealers d ON d.id = q.dealer_id WHERE q.status = 'quote_approval'"""
            .formatted(yuan("q.quoted_price_cent * q.quantity"))),

    /** 经销订单没有送审时刻列，取列入那一刻的更新时间（下面取消、要货单供货审核、员工注册同）。 */
    DEALER_ORDER("dealer.order.review", "经销订单审核", true, Side.PLATFORM, "dealer.order.review", "经销订单与履约", """
            SELECT o.id, NULL::text, '', d.project_id, NULL::text, o.created_by,
                   concat_ws('；', '订单 ' || o.order_no, '金额 ' || %s, o.note), o.updated_at
              FROM dealer_orders o JOIN dealers d ON d.id = o.dealer_id WHERE o.status = 'pending_review'"""
            .formatted(yuan("o.total_amount_cent"))),

    DEALER_ORDER_CANCEL("dealer.order.cancel_decide", "经销订单取消审批", true, Side.PLATFORM, "dealer.order.review", "经销订单与履约", """
            SELECT o.id, NULL::text, '', d.project_id, NULL::text, o.cancel_requested_by,
                   concat_ws('；', '订单 ' || o.order_no, '金额 ' || %s, o.cancel_reason), o.updated_at
              FROM dealer_orders o JOIN dealers d ON d.id = o.dealer_id WHERE o.status = 'cancelling'"""
            .formatted(yuan("o.total_amount_cent"))),

    DEALER_RETURN("dealer.return.decide", "经销退货审批", true, Side.PLATFORM, "dealer.return.review", "经销退货与开票", """
            SELECT t.id, NULL::text, '', d.project_id, NULL::text, t.created_by,
                   concat_ws('；', '退货单 ' || t.return_no, '数量 ' || t.requested_quantity, t.note), t.created_at
              FROM dealer_returns t JOIN dealers d ON d.id = t.dealer_id WHERE t.status = 'pending_approval'"""),

    INCENTIVE("settlement.incentive.decide", "短期经营激励审批", true, Side.PLATFORM, "settlement.bill.special_approve", "结算配置中心",
            application("pass_incentive_applications"), Trait.ALL_PROJECTS),

    RETRO_INCENTIVE("settlement.retro_incentive.decide", "追溯激励审批", true, Side.PLATFORM, "settlement.bill.special_approve", "结算配置中心",
            application("pass_retro_incentive_applications"), Trait.ALL_PROJECTS),

    PASS_POOL_OVERFLOW("settlement.pass_pool_overflow.decide", "超池审批", true, Side.PLATFORM, "settlement.bill.special_approve", "结算配置中心",
            application("pass_pool_overflow_applications"), Trait.ALL_PROJECTS),

    INTERNAL_PAY_DAY("settlement.internal_pay_day.decide", "付账日规则审批", true, Side.PLATFORM, "settlement.config.manage", "结算配置中心", """
            SELECT p.id, NULL::text, '', p.project_id, NULL::text, p.submitted_by, concat_ws('；', '规则 ' || p.id, p.reason), p.submitted_at
              FROM internal_pay_day_rules p WHERE p.status = 'pending'""", Trait.ALL_PROJECTS),

    DIVIDEND_STATEMENT("finance.dividend_statement.approve", "分红单审批", true, Side.PLATFORM, null, "持股分红", """
            SELECT s.id, NULL::text, '', m.project_id, NULL::text, s.submitted_by, '分红单 ' || s.id || '（' || s.period_label || '）',
                   COALESCE(s.submitted_at, s.updated_at)
              FROM dividend_statements s LEFT JOIN merchants m ON m.id = s.merchant_id WHERE s.status = 'pending_review'""", Trait.MASTER_ONLY),

    /** 冻结口径同 BarFrozenDepositService：已支付、还没挂退款，且所在台组有账单（含并入的主单）已转坏账。 */
    FROZEN_DEPOSIT("bar.frozen_deposit.decide", "坏账冻结定金处置", true, Side.BOTH, "finance.ar_ap.manage", "订单/出品/账单", """
            SELECT r.id, NULL::text, '', COALESCE(sp.project_id, m.project_id), r.merchant_id, bad.confirmed_by,
                   concat_ws('；', '订台 ' || r.id, '定金 ' || %s, '台组账单已转坏账'), bad.confirmed_at
              FROM bar_reservations r
              JOIN LATERAL (SELECT x.id, x.table_id FROM bar_table_sessions x WHERE x.reservation_id = r.id ORDER BY x.opened_at DESC LIMIT 1) s ON true
              LEFT JOIN bar_tables t ON t.id = s.table_id
              LEFT JOIN spaces sp ON sp.id = t.space_id
              LEFT JOIN merchants m ON m.id = r.bar_id
              JOIN LATERAL (
                  WITH RECURSIVE up(id, source_id, moved) AS (
                      SELECT x.id, x.source_session_id, x.status IN ('merged', 'merged_transferred') FROM bar_table_sessions x WHERE x.id = s.id
                      UNION
                      SELECT x.id, x.source_session_id, x.status IN ('merged', 'merged_transferred')
                        FROM up JOIN bar_table_sessions x ON x.id = up.source_id WHERE up.moved
                  ), family(id) AS (
                      SELECT id FROM up
                      UNION
                      SELECT x.id FROM family JOIN bar_table_sessions x ON x.source_session_id = family.id
                       WHERE x.status IN ('merged', 'merged_transferred')
                  ), bills(id, order_id, settlement_status) AS (
                      SELECT b.id, b.order_id, b.settlement_status FROM bar_bills b JOIN bar_order_service_sources o ON o.order_id = b.order_id
                       WHERE o.session_id IN (SELECT id FROM family)
                      UNION
                      SELECT b.id, b.order_id, b.settlement_status FROM bills
                        JOIN bar_bill_operations p ON p.operation_type = 'merge' AND p.secondary_bill_id = bills.id
                        JOIN bar_bills b ON b.id = p.primary_bill_id
                       WHERE bills.settlement_status = 'merged'
                  )
                  SELECT x.bad_debt_confirmed_at AS confirmed_at, x.bad_debt_confirmed_by AS confirmed_by FROM bar_order_suspensions x
                   WHERE x.bad_debt_confirmed_at IS NOT NULL
                     AND EXISTS (SELECT 1 FROM bills WHERE bills.order_id = x.order_id OR bills.id = x.bill_id)
                   ORDER BY x.bad_debt_confirmed_at LIMIT 1
              ) bad ON true
             WHERE r.deposit_status = 'paid' AND r.deposit_amount_cent > 0
               AND EXISTS (SELECT 1 FROM bar_order_suspensions x WHERE x.bar_id = r.bar_id AND x.bad_debt_confirmed_at IS NOT NULL)
               AND NOT EXISTS (SELECT 1 FROM ar_ap_items a WHERE a.direction = 'payable' AND a.source_type = 'bar_deposit_refund' AND a.source_id = r.id)
               AND NOT EXISTS (SELECT 1 FROM finance_refunds f WHERE f.source_type = 'bar_deposit_rejection' AND f.target_id = r.id)"""
            .formatted(yuan("r.deposit_amount_cent"))),

    STAFF_LEAVE("staff.leave.review", "请假审批", false, Side.BOTH, "staff.shift.manage", "薪酬与请假",
            leave("pending", "created_at", "reason"), Trait.OWN_TO_SUPERIOR),

    STAFF_LEAVE_REVOKE("staff.leave.revoke_review", "销假审批", false, Side.BOTH, "staff.shift.manage", "薪酬与请假",
            leave("revoke_requested", "revoke_requested_at", "revoke_request_reason"), Trait.OWN_TO_SUPERIOR),

    STAFF_REGISTRATION("staff.registration.review", "员工注册审批", false, Side.PLATFORM, "staff.profile.review", "员工档案", """
            SELECT p.id, NULL::text, '', p.project_id, NULL::text, p.submitted_by, '员工档案 ' || p.id, p.updated_at
              FROM staff_profiles p WHERE p.registration_status = 'submitted' AND p.delete_status <> 'approved'""", Trait.INITIAL_PASSWORD),

    STAFF_DEVICE_REBIND("staff.device.rebind_review", "员工换机审批", false, Side.BOTH, "staff.device.review", "员工档案", """
            SELECT c.id, NULL::text, '', p.project_id, p.merchant_id, p.user_id, '换机申请 ' || c.id, c.created_at
              FROM staff_device_credentials c JOIN staff_profiles p ON p.id = c.staff_profile_id WHERE c.bind_status = 'pending_review'""",
            Trait.APPROVE_ONLY),

    SAVED_BOTTLE_RENEWAL("inventory.saved_bottle_renewal.review", "代办存酒转存复核", false, Side.MERCHANT, "bar.saved_bottle.renewal.review", "存酒", """
            SELECT r.id, NULL::text, '', r.project_id, CASE WHEN b.custodian_entity_id IS NULL THEN r.merchant_id END, r.operator_id,
                   concat_ws('；', '存酒 ' || r.saved_bottle_id, '延期 ' || r.extension_days || ' 天'), r.created_at
              FROM saved_bottle_renewals r JOIN saved_bottles b ON b.id = r.saved_bottle_id WHERE r.status = 'pending_review'"""),

    MANUAL_PICKUP("inventory.manual_pickup.review", "人工例外取酒复核", false, Side.MERCHANT, "bar.saved_bottle.manual_pickup.review", "存酒", """
            SELECT p.id, NULL::text, '', p.project_id, p.merchant_id, p.initiated_by, concat_ws('；', '存酒 ' || p.saved_bottle_id, p.reason), p.initiated_at
              FROM saved_bottle_manual_pickups p WHERE p.status = 'initiated'""", Trait.APPROVE_ONLY),

    HANDOVER_EXCEPTION("inventory.handover_exception.review", "溯源交接异常复核", false, Side.MERCHANT, "inventory.handover.review", "交接链与补录", """
            SELECT e.id, NULL::text, '', NULL::text, h.merchant_id, NULL::text, concat_ws('；', '交接单 ' || e.handover_id, e.reason), e.created_at
              FROM inventory_trace_handover_exceptions e JOIN inventory_trace_handovers h ON h.id = e.handover_id WHERE e.review_status = 'pending'"""),

    TRANSFER_SUPPLY("inventory.transfer_order.supplier_review", "要货单供货主体审核", false, Side.PLATFORM, "inventory.transfer_order.manage",
            "跨主体调拨与借调", """
            SELECT o.id, NULL::text, '', o.project_id, NULL::text, o.created_by, concat_ws('；', '要货单 ' || o.id, o.operator_note), o.updated_at
              FROM inventory_transfer_orders o WHERE o.status = 'pending_supplier_review'"""),

    /** 这张表和巡检表的 project_id 是游乐项目编号：商户取游乐项目的（空＝自营，只有平台管理员批得了），综合体取游乐项目所在空间的。 */
    GROUP_BOOKING("amusement.group_booking_approve", "游乐团体预订审批", false, Side.MERCHANT, "amusement.group_booking.approve", "团体/包场", """
            SELECT b.id, NULL::text, '', sp.project_id, a.merchant_id, NULL::text,
                   concat_ws('；', a.project_name, '预订 ' || b.id, b.party_size || ' 人'), b.created_at
              FROM amusement_group_bookings b JOIN amusement_projects a ON a.id = b.project_id LEFT JOIN spaces sp ON sp.id = a.space_id
             WHERE b.booking_status = 'pending_approval'""", Trait.APPROVE_ONLY),

    AMUSEMENT_REOPEN("amusement.reopen", "游乐复开", false, Side.MERCHANT, "amusement.safety_inspection.approve_reopen", "安全巡检/事故", """
            SELECT i.id, NULL::text, '', sp.project_id, a.merchant_id, i.inspector_id,
                   concat_ws('；', a.project_name, '巡检 ' || i.id), COALESCE(i.rechecked_at, i.inspected_at)
              FROM amusement_safety_inspections i JOIN amusement_projects a ON a.id = i.project_id LEFT JOIN spaces sp ON sp.id = a.space_id
             WHERE i.reopen_status = 'pending_approval' AND i.overall_result = 'pass'""", Trait.APPROVE_ONLY),

    /** 先后两步各自计时：第一步认此刻夜班值班经理（没有权限码），第二步从第一步批准时刻起算。 */
    CUSTOMER_BLACKLIST("customer.blacklist.decide", "客人黑名单审批", false, Side.PLATFORM, "customer.blacklist.approve", "客人账号管理", """
            SELECT q.id, NULL::text, CASE WHEN q.night_manager_approved_by IS NULL THEN 'night_duty' ELSE 'final' END, q.project_id, NULL::text,
                   q.requested_by, concat_ws('；', CASE q.action WHEN 'list' THEN '加入黑名单' ELSE '解除黑名单' END, '客人 ' || q.customer_id, q.reason),
                   COALESCE(q.night_manager_approved_at, q.requested_at)
              FROM customer_blacklist_requests q WHERE q.status = 'pending'"""),

    STUDENT_CERTIFICATION("customer.student_cert.review", "学生认证审核", false, Side.PLATFORM, "ticket.student_cert.review", "学生认证审核", """
            SELECT c.id, NULL::text, '', NULL::text, NULL::text, NULL::text, '认证申请 ' || c.id, c.created_at
              FROM customer_student_certifications c WHERE c.status = 'pending'""", Trait.ANY_PROJECT, Trait.VALID_UNTIL),

    DEALER_ADMISSION("dealer.admission.review", "经销商准入审批", false, Side.PLATFORM, "dealer.review", "经销商准入与价格目录", """
            SELECT d.id, NULL::text, '', d.project_id, NULL::text, s.submitted_by, '经销商 ' || d.dealer_name, s.submitted_at
              FROM dealers d JOIN dealer_admission_submissions s ON s.dealer_id = d.id WHERE d.status = 'under_review'""", Trait.DEALER_DOCUMENTS),

    SITE_ENTRY("facility.site_entry.review", "进场审批", false, Side.PLATFORM, "facility.site_entry.review", "进场审批", """
            SELECT e.id, NULL::text, '', e.project_id, NULL::text, e.created_by, concat_ws('；', '进场报备 ' || e.id, e.work_scope), e.created_at
              FROM site_entry_reports e WHERE e.status = 'submitted' AND e.deleted_at IS NULL"""),

    DATA_CLEANUP("governance.data_cleanup.approve", "数据清理审批", false, Side.PLATFORM, null, "数据清理工具", """
            SELECT j.id, NULL::text, '', NULL::text, NULL::text, j.requested_by, concat_ws('；', '清理任务 ' || j.id, j.reason), j.requested_at
              FROM data_cleanup_jobs j WHERE j.status = 'pending_approval'""", Trait.MASTER_ONLY),

    ENTITY_DELETE("governance.entity_delete.approve", "资料删除审批", false, Side.PLATFORM, null, "该资料所在页面",
            entityDeletes(), Trait.MASTER_ONLY);

    /** 谁能批，照各办理方法现有的闸：商户侧平台员工来办是 403（没有商户的只有平台管理员批得了），平台侧商户的人来办是 403。 */
    enum Side { MERCHANT, PLATFORM, BOTH }

    /** 与普通一类不同的地方。 */
    enum Trait {
        /** 只有批准，没有驳回。 */
        APPROVE_ONLY,
        /** 由本项目此刻的夜班值班经理批。 */
        NIGHT_DUTY,
        /** 只认最高权限本人：不提醒、不升级、不代批，只列给最高权限看。 */
        MASTER_ONLY,
        /** 单上没有项目时须能看全部项目的人批。 */
        ALL_PROJECTS,
        /** 单上本来就没有项目，持码的平台员工都能批。 */
        ANY_PROJECT,
        /** 第 1027 条「本人的交给上一级批」：申请人自己就能批的，提交后当轮就到他的直接上级。 */
        OWN_TO_SUPERIOR,
        INITIAL_PASSWORD, VALID_UNTIL, DEALER_DOCUMENTS
    }

    private static final String FINANCE = "finance.ar_ap.manage";

    private final String actionType;
    private final String label;
    private final boolean money;
    private final Side side;
    private final String permission;
    private final String page;
    private final String pendingSql;
    private final Set<Trait> traits;

    SingleStepApproval(String actionType, String label, boolean money, Side side, String permission, String page, String pendingSql, Trait... traits) {
        this.actionType = actionType;
        this.label = label;
        this.money = money;
        this.side = side;
        this.permission = permission;
        this.page = page;
        this.pendingSql = pendingSql;
        this.traits = Set.of(traits);
    }

    public String actionType() {
        return actionType;
    }

    String label() {
        return label;
    }

    Side side() {
        return side;
    }

    String page() {
        return page;
    }

    boolean has(Trait trait) {
        return traits.contains(trait);
    }

    /** 该步要的权限码；黑名单第一步只认夜班值班经理、只认最高权限的几类，都没有权限码。 */
    String permission(String step) {
        return nightDutyStep(step) && this == CUSTOMER_BLACKLIST ? null : "finance".equals(step) ? FINANCE : permission;
    }

    boolean nightDutyStep(String step) {
        return has(Trait.NIGHT_DUTY) || "night_duty".equals(step);
    }

    /** 退款理由为「最高权限放行」的也只认最高权限。 */
    boolean masterOnly(String step) {
        return has(Trait.MASTER_ONLY) || "master".equals(step);
    }

    /** 批准时要多带的一项。 */
    String extraInput() {
        return has(Trait.INITIAL_PASSWORD) ? "initial_password" : has(Trait.VALID_UNTIL) ? "valid_until"
                : has(Trait.DEALER_DOCUMENTS) ? "dealer_documents" : "none";
    }

    static Optional<SingleStepApproval> of(String actionType) {
        return Arrays.stream(values()).filter(kind -> kind.actionType.equals(actionType)).findFirst();
    }

    static boolean isMoney(String actionType) {
        return of(actionType).map(kind -> kind.money).orElse(false);
    }

    /** 全部待审单据：各类取数片段拼成一份，单上没写项目的取商户所在项目。 */
    static String pendingSql() {
        return "SELECT p.action_type, p.object_id, p.parent_object_id, p.step, COALESCE(p.project_id, m.project_id) AS project_id, p.merchant_id,"
                + " p.applicant_user_id, p.summary, p.submitted_at FROM (" + Arrays.stream(values())
                .map(kind -> "SELECT '" + kind.actionType + "'::text, x.* FROM (" + kind.pendingSql + ") x").collect(Collectors.joining(" UNION ALL "))
                + ") p(action_type, object_id, parent_object_id, step, project_id, merchant_id, applicant_user_id, summary, submitted_at)"
                + " LEFT JOIN merchants m ON m.id = p.merchant_id";
    }

    private static String yuan(String centColumn) {
        return "'¥' || to_char(" + centColumn + " / 100.0, 'FM999999999990.00')";
    }

    /** 三种结算申请单的申请人、理由、送审时刻列名相同；一律须能看全部项目的人批，项目留空。 */
    private static String application(String table) {
        return "SELECT a.id, NULL::text, '', NULL::text, NULL::text, a.submitted_by, concat_ws('；', '申请 ' || a.id, a.reason), a.submitted_at FROM "
                + table + " a WHERE a.status = 'pending'";
    }

    private static String leave(String status, String submittedAt, String reason) {
        return """
                SELECT l.id, NULL::text, '', COALESCE(p.project_id, l.project_id), p.merchant_id, l.user_id,
                       concat_ws('；', '请假 ' || l.start_date || ' 至 ' || l.end_date, l.%s), l.%s
                  FROM staff_leave_requests l
                  LEFT JOIN LATERAL (SELECT s.project_id, s.merchant_id FROM staff_profiles s
                                      WHERE s.user_id = l.user_id AND s.delete_status <> 'approved' ORDER BY s.created_at DESC LIMIT 1) p ON true
                 WHERE l.status = '%s'""".formatted(reason, submittedAt, status);
    }

    /** 带删除状态列的资料表都在这里：删除申请只认最高权限本人批。 */
    private static String entityDeletes() {
        return List.of("merchants:商户", "ticket_types:票种", "entitlement_templates:权益模板", "ticket_price_rules:票价规则", "bar_reservations:订台",
                "bar_products:商品", "bar_product_categories:商品分类", "bar_combos:套餐", "merchant_service_work_orders:商户服务工单",
                "amusement_project_entitlements:游乐项目权益", "staff_profiles:员工档案", "facility_equipment:设施设备", "service_catalog_items:服务项目")
                .stream().map(entry -> entry.split(":")).map(entry -> "SELECT t.id, NULL::text, '', NULL::text, NULL::text, t.delete_requested_by,"
                        + " concat_ws('；', '" + entry[1] + " ' || t.id, t.delete_reason), t.delete_requested_at FROM " + entry[0]
                        + " t WHERE t.delete_status = 'pending'").collect(Collectors.joining(" UNION ALL "));
    }
}
