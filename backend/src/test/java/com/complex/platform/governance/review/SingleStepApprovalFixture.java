package com.complex.platform.governance.review;

// 文件版本：V0.01

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 第十八批 GU 段第 1182 条：35 类单步审批的待审单造数（真库，随测试事务回滚）。只写取数与办理用得到的列，其余必填列按类型自动补；
 * 造数期间关外键与触发器（测试库账号可设），造完恢复，办理时照常生效。
 */
final class SingleStepApprovalFixture {

    /** 一张待审单与它应当列入的样子。 */
    record Pending(SingleStepApproval kind, String step, String objectId, String applicant, String project, String merchant) {
    }

    private final JdbcTemplate jdbc;
    private final String s;
    final String project;
    final String merchant;
    /** 商户侧、平台侧单据的申请人。 */
    final String merchantApplicant;
    final String platformApplicant;

    SingleStepApprovalFixture(JdbcTemplate jdbc, String suffix) {
        this.jdbc = jdbc;
        this.s = suffix;
        project = "prj_gu_" + s;
        merchant = "mer_gu_" + s;
        merchantApplicant = "usr_gu_ma_" + s;
        platformApplicant = "usr_gu_pa_" + s;
        seeding(() -> {
            insert("projects", "id", project, "venue_type", "complex", "name", "单步审批回归综合体" + s, "status", "active");
            insert("merchants", "id", merchant, "merchant_name", "单步审批回归酒吧" + s, "merchant_type", "bar", "status", "active", "project_id", project);
        });
        user(merchantApplicant, merchant);
        user(platformApplicant, null);
    }

    /** 建一个没有任何权限码的账号与在职档案（同 StaffRequestFixture 的账号形状）。 */
    void user(String userId, String merchantId) {
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'staff', ?, ?, 'active', now()) ON CONFLICT DO NOTHING", userId, userId, project, merchantId);
        profile(userId, merchantId);
    }

    String profile(String userId, String merchantId) {
        String id = "stf_" + userId;
        jdbc.update("""
                INSERT INTO staff_profiles (id, project_id, merchant_id, user_id, name, registration_status, status, employment_status, created_at, updated_at)
                VALUES (?, ?, ?, ?, ?, 'approved', 'active', 'employed', now(), now())""", id, project, merchantId, userId, "员工" + s);
        return id;
    }

    void superior(String userId, String superiorId) {
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?) ON CONFLICT (user_id) DO UPDATE SET superior_id = EXCLUDED.superior_id",
                userId, superiorId);
    }

    /** 35 类各一张：分步的每一步一行，删除申请每张表各一张。 */
    List<Pending> all() {
        List<Pending> rows = new ArrayList<>();
        seeding(() -> {
            String platform = platformApplicant;
            String store = merchantApplicant;
            // 门票与酒吧
            insert("inventory_items", "id", id("item"), "item_name", "单步审批回归酒", "unit", "瓶", "status", "active");
            insert("bar_products", "id", id("prod"), "bar_id", merchant, "product_name", "单步审批回归酒", "price_cent", 5000, "status", "active");
            // 批准时要扣或要留的库存：平台总库一份、酒吧自己一份
            insert("inventory_stock_balances", "id", id("balw"), "item_id", id("item"), "location_id", id("wh"), "warehouse_id", id("wh"),
                    "project_id", project, "quantity", 10, "available_quantity", 10);
            insert("inventory_stock_balances", "id", id("balm"), "item_id", id("item"), "location_id", id("bin"), "merchant_id", merchant,
                    "project_id", project, "quantity", 10, "available_quantity", 10);
            order("ord");
            insert("ticket_refunds", "id", id("refund"), "target_id", id("ord"), "refund_amount_cent", 100, "reason", "客人行程有变", "refund_channel", "wechat",
                    "status", "requested", "requested_by", platform, "merchant_id", merchant);
            rows.add(new Pending(SingleStepApproval.TICKET_REFUND, "", id("refund"), platform, project, merchant));
            insert("ticket_refunds", "id", id("refundm"), "target_id", id("ord"), "refund_amount_cent", 100, "reason", "最高权限放行", "refund_channel", "wechat",
                    "status", "requested", "requested_by", platform, "merchant_id", merchant, "reason_code", "master_override");
            rows.add(new Pending(SingleStepApproval.TICKET_REFUND, "master", id("refundm"), platform, project, merchant));
            insert("business_entities", "id", id("be"), "entity_name", "单步审批回归公司" + s, "entity_role", "project_company", "status", "active");
            insert("ticket_instances", "id", id("tk"), "ticket_no", id("tk"), "order_id", id("ord"));
            insert("issued_entitlements", "id", id("ent"), "order_id", id("ord"), "parent_ticket_id", id("tk"), "entitlement_code", id("ent"),
                    "ticket_type_id", id("del_ticket_types"), "entitlement_template_id", id("del_entitlement_templates"),
                    "total_times", 1, "used_times", 0, "status", "active", "slot_index", 1);
            insert("ticket_safety_events", "id", id("safety"), "project_id", project, "order_id", id("ord"), "parent_ticket_id", id("tk"),
                    "slot_index", 1, "reason", "设备故障", "situation", "游玩中途停机", "responsible_entity_id", id("be"), "outcome", "refund", "status", "pending", "requested_by", platform);
            rows.add(new Pending(SingleStepApproval.TICKET_SAFETY, "", id("safety"), platform, project, null));
            barOrder("bo");
            insert("bar_order_item_voids", "id", id("void"), "order_item_id", id("bo_item"), "order_id", id("bo"), "bar_id", merchant, "merchant_id", merchant,
                    "void_type", "cancel", "quantity", 1, "amount_cent", 5000, "was_delivered", false, "reason", "客人不要了", "requested_by_user_id", store,
                    "status", "pending");
            rows.add(new Pending(SingleStepApproval.BAR_ITEM_VOID, "", id("void"), store, project, merchant));
            barOrder("bs");
            suspension("bs", "status", "cancel_pending_approval", "cancel_requested_by", store, "cancel_requested_at", "now", "cancel_reason", "客人已离店",
                    "cancel_reason_code", "other", "cancel_item_ids", "[]", "cancel_evidence_attachment_ids", "[]");
            rows.add(new Pending(SingleStepApproval.BAR_SUSPENSION_CANCEL, "", id("bs"), store, project, merchant));
            frozenDeposit(rows);
            // 库存
            bottle("sb", null);
            insert("saved_bottle_remedies", "id", id("remedy"), "saved_bottle_id", id("sb"), "merchant_id", merchant, "project_id", project, "remedy_type",
                    "compensation", "amount_cent", 20000, "bearer_type", "original_merchant", "customer_delivery_status", "pending_approval",
                    "created_by", store);
            for (String step : List.of("supervisor", "finance")) {
                rows.add(new Pending(SingleStepApproval.SAVED_BOTTLE_REMEDY, step, id("remedy"), store, project, merchant));
            }
            highValue("hv", "damage_report");
            rows.add(new Pending(SingleStepApproval.HIGH_VALUE_REVIEW, "", id("hv"), store, project, merchant));
            highValue("hvd", "saved_bottle_stock_disposal");
            for (String step : List.of("supervisor", "finance")) {
                rows.add(new Pending(SingleStepApproval.HIGH_VALUE_REVIEW, step, id("hvd"), store, project, merchant));
            }
            insert("warehouses", "id", id("wh"), "project_id", project, "warehouse_type", "main", "name", "平台总库" + s);
            insert("stocktake", "id", id("st"), "stocktake_no", id("st"), "warehouse_id", id("wh"), "status", "reviewing");
            insert("inventory_variance", "id", id("var"), "stocktake_id", id("st"), "item_id", id("item"), "book_qty", 10, "counted_qty", 9,
                    "variance_qty", -1, "variance_amount_cent", 1000, "reason", "shortage", "recorded_by", platform, "counted_at", "now");
            rows.add(new Pending(SingleStepApproval.STOCKTAKE_VARIANCE, "", id("var"), platform, project, null));
            transfer("to", "discrepancy");
            insert("inventory_transfer_lines", "id", id("tol"), "transfer_order_id", id("to"), "item_id", id("item"), "quantity", 1, "unit_price_cent", 1000);
            insert("inventory_transfer_dispositions", "id", id("disp"), "transfer_order_id", id("to"), "disposition_type", "loss", "line_id", id("tol"),
                    "quantity", 1, "responsible_party", "carrier", "reason", "运输途中破损", "status", "pending_review", "requested_by", platform);
            rows.add(new Pending(SingleStepApproval.TRANSFER_DISPOSITION, "", id("disp"), platform, project, null));
            transfer("tos", "pending_supplier_review");
            rows.add(new Pending(SingleStepApproval.TRANSFER_SUPPLY, "", id("tos"), platform, project, null));
            insert("saved_bottle_renewals", "id", id("renew"), "saved_bottle_id", id("sb"), "merchant_id", merchant, "project_id", project, "extension_days", 30,
                    "previous_expire_at", "2099-01-01T00:00:00Z", "new_expire_at", "2099-01-31T00:00:00Z", "renewal_count", 1, "max_renewals", 3,
                    "operator_id", store, "confirmation_method", "sms", "status", "pending_review");
            rows.add(new Pending(SingleStepApproval.SAVED_BOTTLE_RENEWAL, "", id("renew"), store, project, merchant));
            insert("saved_bottle_manual_pickups", "id", id("pickup"), "saved_bottle_id", id("sb"), "merchant_id", merchant, "project_id", project,
                    "reason", "手机号换了", "history_condition", "orders_total", "initiated_by", store, "status", "initiated");
            rows.add(new Pending(SingleStepApproval.MANUAL_PICKUP, "", id("pickup"), store, project, merchant));
            insert("inventory_trace_handovers", "id", id("ho"), "trace_code", id("tc"), "handover_result", "exception", "overall_status", "exception",
                    "merchant_id", merchant);
            insert("inventory_trace_handover_exceptions", "id", id("hoe"), "handover_id", id("ho"), "segment", "bar_to_table", "exception_type", "gap",
                    "reason", "少扫一段");
            rows.add(new Pending(SingleStepApproval.HANDOVER_EXCEPTION, "", id("hoe"), null, project, merchant));
            // 经销
            insert("dealers", "id", id("dl"), "project_id", project, "dealer_name", "单步审批回归经销商" + s, "status", "approved");
            insert("dealer_contracts", "id", id("dc"), "dealer_id", id("dl"), "contract_no", id("dc"), "valid_from", "2020-01-01", "valid_to", "2099-12-31",
                    "sales_entity_id", id("be"), "central_warehouse_id", id("wh"), "terms_version", 1, "first_payment_anchor", "payment_notified",
                    "first_payment_deadline_days", 7);
            insert("dealer_price_catalogs", "id", id("cate"), "dealer_contract_id", id("dc"), "version", 1, "status", "effective", "edited_by", platform);
            insert("dealer_price_catalog_lines", "id", id("catel"), "catalog_id", id("cate"), "item_id", id("item"), "unit_price_cent", 100000);
            insert("dealer_price_catalogs", "id", id("cat"), "dealer_contract_id", id("dc"), "version", 2, "status", "pending_approval",
                    "edited_by", platform, "submitted_by", platform, "submitted_at", "now");
            rows.add(new Pending(SingleStepApproval.DEALER_CATALOG, "", id("cat"), platform, project, null));
            insert("dealer_inquiries", "id", id("inq"), "dealer_id", id("dl"), "dealer_contract_id", id("dc"), "item_id", id("item"), "quantity", 2,
                    "status", "quote_approval", "quoted_price_cent", 9900, "quoted_by", platform, "quoted_at", "now", "quote_valid_until", "2099-12-31");
            rows.add(new Pending(SingleStepApproval.DEALER_QUOTE, "", id("inq"), platform, project, null));
            dealerOrder("do", "status", "pending_review");
            insert("dealer_order_lines", "id", id("dol"), "order_id", id("do"), "item_id", id("item"), "quantity", 1);
            rows.add(new Pending(SingleStepApproval.DEALER_ORDER, "", id("do"), platform, project, null));
            dealerOrder("doc", "status", "cancelling", "status_before_cancel", "pending_payment", "cancel_requested_by", platform, "cancel_reason", "不要了");
            rows.add(new Pending(SingleStepApproval.DEALER_ORDER_CANCEL, "", id("doc"), platform, project, null));
            insert("dealer_returns", "id", id("dr"), "return_no", id("dr"), "order_id", id("do"), "dealer_id", id("dl"), "reason_type", "quality_issue",
                    "requested_quantity", 1, "created_by", platform);
            rows.add(new Pending(SingleStepApproval.DEALER_RETURN, "", id("dr"), platform, project, null));
            insert("dealers", "id", id("dla"), "project_id", project, "dealer_name", "单步审批回归准入经销商" + s, "status", "under_review",
                    "created_by", platform);
            insert("dealer_admission_submissions", "dealer_id", id("dla"), "company_attachment_ids", attached("company"),
                    "contract_attachment_ids", attached("contract"), "invoice_attachment_ids", attached("invoice"), "bank_attachment_ids", attached("bank"),
                    "submitted_by", platform);
            rows.add(new Pending(SingleStepApproval.DEALER_ADMISSION, "", id("dla"), platform, project, null));
            // 结算与分红
            insert("ticket_distribution_scheme_versions", "id", id("sv"), "project_id", project, "status", "draft");
            insert("pass_incentive_applications", "id", id("inc"), "scheme_version_id", id("sv"), "kind", "initial", "status", "pending", "reason", "旺季拉新",
                    "term_value", 1, "term_unit", "month", "trial_result", "[]", "max_excess_cent", 100, "submitted_by", platform);
            rows.add(new Pending(SingleStepApproval.INCENTIVE, "", id("inc"), platform, null, null));
            insert("pass_retro_incentive_applications", "id", id("retro"), "config_type", "commission_rate", "config_id", id("sv"), "project_ids", "{" + project + "}",
                    "reason", "补上月", "ticket_count", 1, "subsidy_cent", 100, "status", "pending", "submitted_by", platform);
            rows.add(new Pending(SingleStepApproval.RETRO_INCENTIVE, "", id("retro"), platform, null, null));
            insert("pass_pool_overflow_applications", "id", id("pool"), "change_type", "channel_fee", "change_summary", "渠道费改动", "initiated_by", platform,
                    "reason", "临时超池", "status", "pending", "max_excess_cent", 100, "submitted_by", platform);
            rows.add(new Pending(SingleStepApproval.PASS_POOL_OVERFLOW, "", id("pool"), platform, null, null));
            insert("internal_pay_day_rules", "id", id("ipd"), "kind", "pay_days", "day_1", 5, "day_2", 15, "day_3", 25, "effective_from", "2099-01-01",
                    "status", "pending", "reason", "统一付账日", "submitted_by", platform);
            rows.add(new Pending(SingleStepApproval.INTERNAL_PAY_DAY, "", id("ipd"), platform, null, null));
            insert("dividend_statements", "id", id("div"), "merchant_id", merchant, "kind", "official", "period_label", "2099-01", "platform_share_bps", 0,
                    "tax_rate_bps", 0, "revenue_cent", 0, "cost_cent", 0, "expense_cent", 0, "net_profit_cent", 0, "distributable_cent", 0,
                    "platform_share_cent", 0, "principal_gross_cent", 0, "tax_cent", 0, "principal_net_cent", 0, "status", "pending_review",
                    "submitted_by", platform, "submitted_at", "now");
            rows.add(new Pending(SingleStepApproval.DIVIDEND_STATEMENT, "", id("div"), platform, project, null));
            // 人事
            leave("lv", store, "status", "pending");
            rows.add(new Pending(SingleStepApproval.STAFF_LEAVE, "", id("lv"), store, project, merchant));
            leave("lvr", store, "status", "revoke_requested", "revoke_requested_by", store, "revoke_requested_at", "now", "revoke_request_reason", "行程取消");
            rows.add(new Pending(SingleStepApproval.STAFF_LEAVE_REVOKE, "", id("lvr"), store, project, merchant));
            insert("staff_profiles", "id", id("reg"), "project_id", project, "name", "待注册员工" + s, "registration_status", "submitted",
                    "submitted_by", platform, "phone", "", "registration_source", "company_self", "company_id", project);
            rows.add(new Pending(SingleStepApproval.STAFF_REGISTRATION, "", id("reg"), platform, project, null));
            insert("staff_device_credentials", "id", id("dev"), "staff_profile_id", "stf_" + store, "device_fingerprint_hash", id("fp"),
                    "bind_status", "pending_review");
            rows.add(new Pending(SingleStepApproval.STAFF_DEVICE_REBIND, "", id("dev"), store, project, merchant));
            // 游乐
            amusement("ap", merchant);
            insert("amusement_sessions", "id", id("ses"), "project_id", id("ap"), "start_time", "2099-01-01T02:00:00Z", "end_time", "2099-01-01T04:00:00Z",
                    "capacity", 100, "status", "scheduled");
            insert("amusement_group_bookings", "id", id("gb"), "project_id", id("ap"), "session_id", id("ses"), "booking_type", "group",
                    "customer_name", "团体客人", "party_size", 10, "reserved_capacity", 10, "booking_status", "pending_approval");
            rows.add(new Pending(SingleStepApproval.GROUP_BOOKING, "", id("gb"), null, project, merchant));
            inspection("insp", "ap");
            rows.add(new Pending(SingleStepApproval.AMUSEMENT_REOPEN, "", id("insp"), store, project, merchant));
            // 客人、进场、清理
            insert("customers", "id", id("cus"), "status", "active", "phone", "");
            insert("customer_blacklist_requests", "id", id("bl"), "customer_id", id("cus"), "project_id", project, "action", "list", "reason", "多次闹事",
                    "status", "pending", "requested_by", platform);
            rows.add(new Pending(SingleStepApproval.CUSTOMER_BLACKLIST, "night_duty", id("bl"), platform, project, null));
            insert("customers", "id", id("cus2"), "status", "active", "phone", "");
            insert("customer_blacklist_requests", "id", id("bl2"), "customer_id", id("cus2"), "project_id", project, "action", "list", "reason", "多次闹事",
                    "status", "pending", "requested_by", platform, "night_manager_approved_by", "usr_gu_other_" + s, "night_manager_approved_at", "now");
            rows.add(new Pending(SingleStepApproval.CUSTOMER_BLACKLIST, "final", id("bl2"), platform, project, null));
            insert("customer_student_certifications", "id", id("stu"), "customer_id", id("cus"), "status", "pending");
            rows.add(new Pending(SingleStepApproval.STUDENT_CERTIFICATION, "", id("stu"), null, null, null));
            insert("site_entry_reports", "id", id("site"), "project_id", project, "work_scope", "消防管道更换", "planned_start_date", "2099-01-01",
                    "planned_end_date", "2099-01-02", "crew_count", 3, "contact_name", "施工负责人", "contact_phone", "", "vendor_user_id", platform,
                    "status", "submitted", "created_by", platform);
            rows.add(new Pending(SingleStepApproval.SITE_ENTRY, "", id("site"), platform, project, null));
            insert("data_cleanup_jobs", "id", id("clean"), "scope_type", "archived_merchants", "status", "pending_approval", "requested_by", platform,
                    "reason", "清理作废商户");
            rows.add(new Pending(SingleStepApproval.DATA_CLEANUP, "", id("clean"), platform, null, null));
            deletes(rows);
        });
        return rows;
    }

    private void deletes(List<Pending> rows) {
        Map<String, Object[]> own = new LinkedHashMap<>();
        own.put("merchants", new Object[] {"merchant_type", "bar"});
        own.put("ticket_types", new Object[0]);
        own.put("entitlement_templates", new Object[0]);
        own.put("ticket_price_rules", new Object[0]);
        own.put("bar_reservations", new Object[] {"deposit_status", "not_required"});
        own.put("bar_products", new Object[0]);
        own.put("bar_product_categories", new Object[0]);
        own.put("bar_combos", new Object[0]);
        own.put("merchant_service_work_orders", new Object[] {"work_order_type", "service", "priority", "low", "status", "closed"});
        own.put("amusement_project_entitlements", new Object[] {"project_id", id("ap")});
        own.put("staff_profiles", new Object[] {"registration_status", "approved"});
        own.put("facility_equipment", new Object[] {"equipment_type", "hvac"});
        own.put("service_catalog_items", new Object[0]);
        own.forEach((table, values) -> {
            List<Object> all = new ArrayList<>(List.of("id", id("del_" + table), "delete_status", "pending", "delete_requested_by", platformApplicant,
                    "delete_requested_at", "now", "delete_reason", "录错了"));
            all.addAll(List.of(values));
            insert(table, all.toArray());
            rows.add(new Pending(SingleStepApproval.ENTITY_DELETE, "", id("del_" + table), platformApplicant, null, null));
        });
    }

    /** 订台定金已付、所在台的账单已转坏账。 */
    private void frozenDeposit(List<Pending> rows) {
        insert("spaces", "id", id("sp"), "project_id", project, "merchant_id", merchant, "space_name", "一号卡座", "status", "active");
        insert("bar_tables", "id", id("tb"), "bar_id", merchant, "table_name", "一号卡座", "status", "available", "space_id", id("sp"));
        insert("bar_reservations", "id", id("rsv"), "bar_id", merchant, "merchant_id", merchant, "table_id", id("tb"), "deposit_amount_cent", 30000,
                "deposit_status", "paid", "deposit_channel", "wechat", "status", "arrived");
        insert("bar_table_sessions", "id", id("sess"), "bar_id", merchant, "merchant_id", merchant, "table_id", id("tb"), "reservation_id", id("rsv"),
                "status", "closed");
        barOrder("bd");
        insert("bar_order_service_sources", "order_id", id("bd"), "session_id", id("sess"), "table_id", id("tb"), "project_id", project,
                "merchant_id", merchant);
        suspension("bd", "status", "bad_debt_processing", "bad_debt_confirmed_by", merchantApplicant, "bad_debt_confirmed_at", "now");
        rows.add(new Pending(SingleStepApproval.FROZEN_DEPOSIT, "", id("rsv"), merchantApplicant, project, merchant));
    }

    void order(String tag) {
        insert("ticket_orders", "id", id(tag), "order_no", id(tag), "quantity", 1, "amount_cent", 1000, "pay_status", "paid", "issue_status", "issued",
                "status", "created", "merchant_id", merchant, "project_id", project);
    }

    void barOrder(String tag) {
        insert("bar_orders", "id", id(tag), "bar_id", merchant, "merchant_id", merchant, "table_id", id("tb"), "status", "submitted", "total_amount_cent", 5000);
        insert("bar_order_items", "id", id(tag + "_item"), "order_id", id(tag), "product_id", id("prod"), "quantity", 1, "unit_price_cent", 5000, "amount_cent", 5000,
                "delivery_status", "pending");
        insert("bar_bills", "id", id(tag + "_bill"), "bill_no", id(tag + "_bill"), "order_id", id(tag), "bar_id", merchant, "merchant_id", merchant,
                "table_id", id("tb"), "subtotal_amount_cent", 5000, "payable_amount_cent", 5000, "payment_status", "unpaid", "settlement_status", "open");
    }

    void suspension(String orderTag, Object... values) {
        List<Object> all = new ArrayList<>(List.of("id", id(orderTag + "_sus"), "order_id", id(orderTag), "bill_id", id(orderTag + "_bill"),
                "bar_id", merchant, "merchant_id", merchant, "project_id", project, "table_id", id("tb"), "amount_cent", 5000, "reason", "客人没付"));
        all.addAll(List.of(values));
        insert("bar_order_suspensions", all.toArray());
    }

    void bottle(String tag, String custodian) {
        insert("saved_bottles", "id", id(tag), "bar_project_id", project, "item_id", id("item"), "bottle_name", "单步审批回归酒", "initial_quantity", 1, "remaining_quantity", 1,
                "unit", "瓶", "status", "stored", "merchant_id", merchant, "custodian_entity_id", custodian, "expire_at", "2099-01-01T00:00:00Z");
    }

    void highValue(String tag, String subjectType) {
        insert("inventory_stock_adjustments", "id", id(tag + "_sub"), "item_id", id("item"), "adjustment_type", "damage", "quantity", 1,
                "reason", "碎瓶", "status", "pending_review", "merchant_id", merchant, "created_by", merchantApplicant, "location_id", id("bin"));
        insert("inventory_high_value_reviews", "id", id(tag), "subject_type", subjectType, "subject_id", id(tag + "_sub"), "merchant_id", merchant,
                "created_by", merchantApplicant, "photo_attachment_ids", attached("photo"), "video_attachment_ids", attached("video"));
    }

    private String attached(String role) {
        return "[\"" + id("att_" + role) + "\"]";
    }

    /** 准入四类资料、高价值复核的照片与视频，批准时要核到真文件；各条共用一个文件。 */
    void attachments(String objectKey, long size) {
        for (String role : List.of("company", "contract", "invoice", "bank", "photo", "video")) {
            insert("evidence_attachments", "id", id("att_" + role), "content_type", "video".equals(role) ? "video/mp4" : "image/png", "file_size", size,
                    "business_type", "dealer_admission", "business_id", id("dla"), "attachment_role", role, "object_key", objectKey, "status", "uploaded");
        }
    }

    void transfer(String tag, String status) {
        insert("inventory_transfer_orders", "id", id(tag), "transfer_type", "supply", "from_owner_type", "entity", "to_owner_type", "merchant",
                "to_owner_id", merchant, "status", status, "created_by", platformApplicant, "project_id", project);
    }

    void dealerOrder(String tag, Object... values) {
        List<Object> all = new ArrayList<>(List.of("id", id(tag), "order_no", id(tag), "dealer_id", id("dl"), "dealer_contract_id", id("dc"),
                "central_warehouse_id", id("wh"), "total_amount_cent", 100000, "goods_amount_cent", 100000, "created_by", platformApplicant));
        all.addAll(List.of(values));
        insert("dealer_orders", all.toArray());
    }

    void leave(String tag, String userId, Object... values) {
        List<Object> all = new ArrayList<>(List.of("id", id(tag), "user_id", userId, "leave_type", "personal", "start_date", "2099-01-01",
                "end_date", "2099-01-02", "reason", "家里有事", "project_id", project));
        all.addAll(List.of(values));
        insert("staff_leave_requests", all.toArray());
    }

    /** 游乐项目：merchantId 为空＝游乐公司自营；综合体经所在空间取得。 */
    void amusement(String tag, String merchantId) {
        insert("spaces", "id", id(tag + "_sp"), "project_id", project, "space_name", "游乐场地", "status", "active");
        insert("amusement_projects", "id", id(tag), "project_name", "碰碰车", "capacity", 100, "open_status", "maintenance", "merchant_id", merchantId,
                "space_id", id(tag + "_sp"));
    }

    void inspection(String tag, String projectTag) {
        insert("amusement_safety_inspections", "id", id(tag), "project_id", id(projectTag), "items_json", "[{\"name\":\"护栏\"}]", "overall_result", "pass",
                "inspection_status", "submitted", "rectification_status", "completed", "reopen_status", "pending_approval", "rechecked_at", "now",
                "inspector_id", merchantApplicant);
    }

    String id(String tag) {
        return tag + "_gu_" + s;
    }

    /** 造数期间关外键与触发器。 */
    void seeding(Runnable seed) {
        jdbc.execute("SET LOCAL session_replication_role = replica");
        seed.run();
        jdbc.execute("SET LOCAL session_replication_role = origin");
    }

    /** 列名、值交替；没给的必填列按类型补。 */
    void insert(String table, Object... pairs) {
        Map<String, Object> values = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            values.put((String) pairs[i], pairs[i + 1]);
        }
        List<String> columns = new ArrayList<>();
        List<String> casts = new ArrayList<>();
        List<Object> args = new ArrayList<>();
        jdbc.query("SELECT column_name, udt_name, is_nullable = 'NO' AND column_default IS NULL AS required FROM information_schema.columns"
                + " WHERE table_schema = 'public' AND table_name = ?", rs -> {
            String column = rs.getString("column_name");
            String type = rs.getString("udt_name");
            if (values.containsKey(column) || rs.getBoolean("required")) {
                Object value = values.containsKey(column) ? values.remove(column) : filler(type);
                columns.add(column);
                casts.add("CAST(? AS " + type + ")");
                args.add(value == null ? null : value.toString());
            }
        }, table);
        if (!values.isEmpty()) {
            throw new IllegalArgumentException(table + " 没有这些列：" + values.keySet());
        }
        jdbc.update("INSERT INTO " + table + " (" + String.join(", ", columns) + ") VALUES (" + String.join(", ", casts) + ")", args.toArray());
    }

    private static String filler(String type) {
        return switch (type) {
            case "timestamptz", "timestamp", "date" -> "now";
            case "jsonb", "json" -> "[]";
            case "bool" -> "false";
            case "varchar", "text", "bpchar" -> "x";
            default -> type.startsWith("_") ? "{}" : "1";
        };
    }
}
