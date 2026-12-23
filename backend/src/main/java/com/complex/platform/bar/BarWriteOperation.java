package com.complex.platform.bar;

// 文件版本：V0.12

import com.complex.platform.evidence.AuditedOperation;

enum BarWriteOperation implements AuditedOperation {
    CREATE_ORDER("bar.order_created", "bar.order_create_failed", "bar.order.create", "bar_order"),
    SCAN_ORDER("bar.scan_order_created", "bar.scan_order_create_failed", "bar.order.create", "bar_order"),
    CREATE_ORDER_BILL("bar.bill.created", "bar.bill.created_failed", "bar.order.create", "bar_bill"),
    DELIVER_ORDER("bar.order_delivered", "bar.order_deliver_failed", "bar.order.create", "bar_order"),
    ADD_ORDER_ITEM("bar.order_item.created", "bar.order_item.created_failed", "bar.order.create", "bar_order_item"),
    TRANSITION_PRODUCTION_TICKET("bar.production_ticket.transition", "bar.production_ticket.transition_failed", "bar.production_ticket.manage", "bar_production_ticket"),
    CREATE_PRODUCT("bar.product.created", "bar.product.created_failed", "bar.order.create", "bar_product"),
    CREATE_RESERVATION("bar.reservation.created", "bar.reservation.create_failed", "bar.reservation.create", "bar_reservation"),
    PAY_RESERVATION_DEPOSIT("bar.reservation_deposit_paid", "bar.reservation_deposit_pay_failed", "bar.reservation.manage", "bar_reservation"),
    // 第十批 TK-24-R1：到店只留痕、定金不再抵扣（原 bar.reservation_deposit_deducted 事件停用）。
    CHECK_IN_RESERVATION_DEPOSIT("bar.reservation_checked_in", "bar.reservation_checkin_failed", "bar.reservation.manage", "bar_reservation"),
    // 第十八批 AK 段第 230 条 230-R1（BSM:1058「店长及以上可人工取消预留，必须填原因并留痕。」）：人工取消订台改用单独的权限码。
    CANCEL_RESERVATION("bar.reservation.cancelled", "bar.reservation.cancel_failed", "bar.reservation.cancel", "bar_reservation"),
    CREATE_DEPOSIT_RULE("bar.deposit_rule.created", "bar.deposit_rule.create_failed", "bar.deposit_rule.manage", "bar_deposit_rule"),
    CREATE_TABLE("bar.table.changed", "bar.table.change_failed", "bar.table.manage", "bar_table"),
    ASSIGN_TABLE_SPACE("bar.table_space.assigned", "bar.table_space.assign_failed", "bar.table.manage", "bar_table"),
    OPEN_TABLE("bar.table.opened", "bar.table.open_failed", "bar.table.open_close", "bar_table"),
    // 第十批 TK-27-R2：清台登记恢复空闲（BSM L1058）。
    CLEAR_TABLE("bar.table.cleared", "bar.table.clear_failed", "bar.table.open_close", "bar_table"),
    // 第十八批 AA 段第 206 条 206-R1：台位停用与恢复（ENUM:100、BSM:1058「台位停用与恢复由店长及以上操作，填原因留痕」）。
    DISABLE_TABLE("bar.table.disabled", "bar.table.disable_failed", "bar.table.disable", "bar_table"),
    ENABLE_TABLE("bar.table.enabled", "bar.table.enable_failed", "bar.table.disable", "bar_table"),
    // 第十八批 AK 段第 226 条 226-R1：台位登记异常与当班主管确认恢复（ENUM:100、BSM:1058「异常由系统告警或人工登记进入，处置完成后由当班主管确认恢复，全程留痕。」）。
    MARK_TABLE_ABNORMAL("bar.table.abnormal_marked", "bar.table.abnormal_mark_failed", "bar.table.open_close", "bar_table"),
    RESOLVE_TABLE_ABNORMAL("bar.table.abnormal_resolved", "bar.table.abnormal_resolve_failed", "bar.table.open_close", "bar_table"),
    CREATE_TABLE_SESSION("bar.table_session.create", "bar.table_session.create_failed", "bar.table_session.create", "bar_table_session"),
    TRANSFER_TABLE_SESSION("bar.table.transferred", "bar.table_session.transfer_failed", "bar.table_session.transfer", "bar_table_session_adjustment"),
    // 第十八批 AB 段第 190 条 190-R3：撤销转台（BSM:1079「每次……撤销转台均须留痕」），沿用转台权限。
    UNDO_TABLE_TRANSFER("bar.table.transfer_undone", "bar.table_session.transfer_undo_failed", "bar.table_session.transfer",
            "bar_table_session_adjustment"),
    MERGE_TABLE_SESSIONS("bar.table_session.merge", "bar.table_session.merge_failed", "bar.table_session.merge", "bar_table_session_adjustment"),
    // 第十批 TK-27-R3：拆台（BSM L1079）。
    SPLIT_TABLE_SESSIONS("bar.table.split", "bar.table.split_failed", "bar.table_session.split", "bar_table_session_adjustment"),
    // 第十八批 K 段 95-R2（BSM 第 1021 行「来源与销售人员的事后改派须店长复核并留痕」）。
    REASSIGN_TABLE_SESSION_ATTRIBUTION("bar.table_session.attribution_reassigned", "bar.table_session.attribution_reassign_failed",
            "bar.table_session.attribution_reassign", "bar_table_session"),
    CREATE_BILL_PAY_INTENT("payment.intent_created", "payment.intent_failed", "finance.payment_intent.create", "finance_payment_intent"),
    SETTLE_BILL("bar.bill.settled", "bar.bill.settle_failed", "finance.payment.register", "bar_bill"),
    APPLY_BILL_ADJUSTMENT("bar.bill.adjust", "bar.bill.adjust_failed", "bar.bill.adjust", "bar_bill_adjustment"),
    SPLIT_BILL("bar.bill.split", "bar.bill.split_failed", "bar.bill.split_merge", "bar_bill_operation"),
    MERGE_BILLS("bar.bill.merge", "bar.bill.merge_failed", "bar.bill.split_merge", "bar_bill_operation"),
    CALCULATE_COMMISSION("bar.table_commission.calculated", "bar.table_commission.calculate_failed", "bar.table_commission.calculate", "bar_commission_calculation"),
    VOID_ORDER_ITEM("bar.order_item_voided", "bar.order_item_void_failed", "bar.order_item.void", "bar_order_item"),
    DECIDE_ORDER_ITEM_VOID("bar.order_item_void_decided", "bar.order_item_void.decide_failed", "bar.order_item.void", "bar_order_item_void"),
    REOPEN_BILL("bar.bill_reopened", "bar.bill_reopen_failed", "bar.bill.reopen", "bar_bill"),
    // 第十六批第 16 条：客人争议员工登记置异常（沿用账单调整权限）／主管二选一处置（ENUM「异常状态的统一出口」）。
    RAISE_BILL_ANOMALY("bar.bill_anomaly_raised", "bar.bill_anomaly_raise_failed", "bar.bill.adjust", "bar_bill"),
    RESOLVE_BILL_ANOMALY("bar.bill_anomaly_resolved", "bar.bill_anomaly_resolve_failed", "bar.bill.anomaly.resolve", "bar_bill"),
    // 第十八批 T 段第 157 条 157-R2：收银员挂起包厢未付款订单（BSM:1106；第十八批裁决 37 只限包厢）。
    SUSPEND_ORDER("bar.order_suspended", "bar.order_suspend_failed", "bar.bill.hang", "bar_order_suspension"),
    // 157-R3：经理确认挂起订单无法收款转坏账（BSM:1109）、财务核销结案（BSM:1111）。
    CONFIRM_SUSPENSION_BAD_DEBT("bar.order_suspension_bad_debt", "bar.order_suspension_bad_debt_failed", "bar.bill.hang_cancel",
            "bar_order_suspension"),
    WRITE_OFF_SUSPENSION("bar.order_suspension_written_off", "bar.order_suspension_write_off_failed", "finance.ar_ap.manage",
            "bar_order_suspension"),
    // 157-R6：收银员发起取消挂起订单、经理审批取消（BSM:1107、BSM:1108；PGM:699）。
    REQUEST_SUSPENSION_CANCEL("bar.order_suspension_cancel_requested", "bar.order_suspension_cancel_request_failed", "bar.bill.hang",
            "bar_order_suspension"),
    DECIDE_SUSPENSION_CANCEL("bar.order_suspension_cancel_decided", "bar.order_suspension_cancel_decide_failed", "bar.bill.hang_cancel",
            "bar_order_suspension"),
    // 第十八批 AK 段第 221 条 221-R1（ENUM:111「沽清分两档……沽清与解除同样须审批留痕」）：临时沽清、长期下架、解除沽清各记各的事件。
    MARK_PRODUCT_SOLD_OUT("bar.product_sold_out", "bar.product_sold_out_failed", "bar.product.sold_out", "bar_product"),
    DELIST_PRODUCT("bar.product_delisted", "bar.product_delist_failed", "bar.product.sold_out", "bar_product"),
    RELEASE_PRODUCT_SOLD_OUT("bar.product_sold_out_released", "bar.product_sold_out_release_failed", "bar.product.sold_out", "bar_product"),
    ADD_BILL_TIP("bar.bill_tip_added", "bar.bill_tip_failed", "bar.bill.tip", "bar_bill"),
    OPEN_SHIFT("bar.shift_opened", "bar.shift_open_failed", "bar.shift.manage", "bar_shift"),
    CLOSE_SHIFT("bar.shift_closed", "bar.shift_close_failed", "bar.shift.close", "bar_shift"),
    // 第十八批 R 段第 142 条 142-R1：财务复核平账（BSM:1081、PGM:664）。
    RESOLVE_SHIFT("bar.shift_resolved", "bar.shift_resolve_failed", "finance.daily_close.manage", "bar_shift"),
    // 第十八批 R 段第 142 条 142-R2：交班单签字、财务见证归档（BSM:1081）。
    SIGN_SHIFT("bar.shift_signed", "bar.shift_sign_failed", "bar.shift.manage", "bar_shift"),
    WITNESS_SHIFT("bar.shift_witnessed", "bar.shift_witness_failed", "finance.daily_close.manage", "bar_shift"),
    // 第十八批 R 段第 142 条 142-R4：加入同一钱箱（BSM:1081「多人共同使用同一钱箱时，由整个当班组共同补足」）。
    JOIN_SHIFT("bar.shift_joined", "bar.shift_join_failed", "bar.shift.manage", "bar_shift"),
    // 第十八批 ED 段第 641 条：现金定金当班收银当场退，登记与第二人确认（看-21；BSM:1750）。
    REGISTER_DEPOSIT_CASH_REFUND("bar.deposit_cash_refund_registered", "bar.deposit_cash_refund_register_failed", "bar.shift.manage", "bar_reservation"),
    CONFIRM_DEPOSIT_CASH_REFUND("bar.deposit_cash_refund_confirmed", "bar.deposit_cash_refund_confirm_failed", "bar.shift.manage", "bar_reservation"),
    REDEEM_DRINK_ENTITLEMENT("bar.entitlement_redeemed", "bar.entitlement_redeem_failed", "bar.entitlement.redeem", "bar_gift_redemption"),
    ISSUE_INVITATION("bar.reservation_invitation_issued", "bar.reservation_invitation_issue_failed", "bar.reservation.invitation.manage", "bar_reservation"),
    REVOKE_INVITATION("bar.reservation_invitation_revoked", "bar.reservation_invitation_revoke_failed", "bar.reservation.invitation.manage", "bar_reservation"),
    ENTER_INVITATION("bar.reservation_invitation_entered", "bar.reservation_invitation_entry_failed", "bar.table.guest_checkin", "bar_reservation"),
    // 第十八批 AK 段第 248 条 248-R1（PGM:966「所有有过程的业务动作都必须留痕」；BSM:576「存档及删除都需要填写理由」）：分类、商品、套餐与订台的
    // 存档、取消存档各落成功与失败事件，存档事件记理由。
    ARCHIVE_BAR_CATEGORY("bar.category.archived", "bar.category.archive_failed", "bar.category.manage", "bar_product_category"),
    UNARCHIVE_BAR_CATEGORY("bar.category.unarchived", "bar.category.unarchive_failed", "bar.category.manage", "bar_product_category"),
    ARCHIVE_BAR_PRODUCT("bar.product.archived", "bar.product.archive_failed", "bar.product.manage", "bar_product"),
    UNARCHIVE_BAR_PRODUCT("bar.product.unarchived", "bar.product.unarchive_failed", "bar.product.manage", "bar_product"),
    ARCHIVE_BAR_COMBO("bar.combo.archived", "bar.combo.archive_failed", "bar.combo.manage", "bar_combo"),
    UNARCHIVE_BAR_COMBO("bar.combo.unarchived", "bar.combo.unarchive_failed", "bar.combo.manage", "bar_combo"),
    ARCHIVE_BAR_RESERVATION("bar.reservation.archived", "bar.reservation.archive_failed", "bar.reservation.manage", "bar_reservation"),
    UNARCHIVE_BAR_RESERVATION("bar.reservation.unarchived", "bar.reservation.unarchive_failed", "bar.reservation.manage", "bar_reservation"),
    REQUEST_DELETE_BAR_CATEGORY("bar.category.delete_requested", "bar.category.delete_request_failed", "bar.category.manage", "bar_product_category"),
    APPROVE_DELETE_BAR_CATEGORY("bar.category.delete_approved", "bar.category.delete_approve_failed", "bar.category.approve", "bar_product_category"),
    REQUEST_DELETE_BAR_PRODUCT("bar.product.delete_requested", "bar.product.delete_request_failed", "bar.product.manage", "bar_product"),
    APPROVE_DELETE_BAR_PRODUCT("bar.product.delete_approved", "bar.product.delete_approve_failed", "bar.product.approve", "bar_product"),
    REQUEST_DELETE_BAR_COMBO("bar.combo.delete_requested", "bar.combo.delete_request_failed", "bar.combo.manage", "bar_combo"),
    APPROVE_DELETE_BAR_COMBO("bar.combo.delete_approved", "bar.combo.delete_approve_failed", "bar.combo.approve", "bar_combo"),
    REQUEST_DELETE_BAR_RESERVATION("bar.reservation.delete_requested", "bar.reservation.delete_request_failed", "bar.reservation.manage", "bar_reservation"),
    APPROVE_DELETE_BAR_RESERVATION("bar.reservation.delete_approved", "bar.reservation.delete_approve_failed", "bar.reservation.approve", "bar_reservation"),
    // 第十八批 C 段第 15 条：店长复核恢复员工代订权限（BSM 第 1468 行）。
    RESTORE_STAFF_BOOKING("bar.staff_booking_restored", "bar.staff_booking_restore_failed", "bar.staff_booking.restore", "bar_staff_booking_suspension");

    private final String successEvent;
    private final String failureEvent;
    private final String permissionCode;
    private final String businessType;

    BarWriteOperation(String successEvent, String failureEvent, String permissionCode, String businessType) {
        this.successEvent = successEvent;
        this.failureEvent = failureEvent;
        this.permissionCode = permissionCode;
        this.businessType = businessType;
    }

    public String successEvent() {
        return successEvent;
    }

    public String failureEvent() {
        return failureEvent;
    }

    public String permissionCode() {
        return permissionCode;
    }

    public String businessType() {
        return businessType;
    }
}
