package com.complex.platform.common.api;

// 文件版本：V0.90

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 接口报错「出口翻译层」：把校验类报错里的英文字段键换成业务人员看得懂的中文名。
 *
 * <p>为什么放在 GlobalExceptionHandler 而不是各个抛点：全仓 975 处 {@code Strings.requireText}
 * 调用 + 95 处手写 {@code order_id is required} 字面量 + 6 份本地复制的必填校验助手，唯一必经之路
 * 就是这里（异常转 HTTP 响应体的那一步）。在此收口＝一处改动、全部抛点同时受益，且后台 Web、
 * 客人端、安卓终端三端零改动就都拿到中文（安卓端没有任何翻译层，此前英文原样上屏到运营现场）。
 *
 * <p>抛点保留英文键（{@code order_id is required}）不动：那串是给日志/排障看的机读信息，
 * 只在写响应体的一瞬间换成中文，两边都不牺牲。
 */
public final class FieldLabels {

    private FieldLabels() {
    }

    /** 认不出字段键时的兜底：绝不回退成英文键名（英文键名本身就是展示文字违规）。 */
    public static final String FALLBACK = "提交内容有误，请检查后重新提交";

    /** 机读键：不套「XX 未填写」模板，直接给整句用户话术（与 apps/web/src/shared/apiError.ts 保持一致）。 */
    private static final Map<String, String> WHOLE_MESSAGES = Map.of(
            "idempotency_key", "请勿重复提交，请刷新后再试");

    /** 形态一：{@code field is required} / {@code field is invalid}。 */
    private static final Pattern REQUIRED_OR_INVALID =
            Pattern.compile("^([A-Za-z][A-Za-z0-9_./]*) is (required|invalid)$");

    /** 形态二：英文字段键打头、后面已是中文正文（如 {@code quantity 必须大于 0}、{@code merchant_id：M001}）。 */
    private static final Pattern KEY_PREFIXED =
            Pattern.compile("^([A-Za-z][A-Za-z0-9_.]*)([\\s:：].*)$", Pattern.DOTALL);

    private static final Pattern CJK = Pattern.compile("[\\u4e00-\\u9fff]");

    private static final Pattern CAMEL_BOUNDARY = Pattern.compile("([a-z0-9])([A-Z])");

    /** Spring Bean 校验默认英文文案 → 中文原因（有序，先匹配先用）。 */
    private static final Map<Pattern, String> BEAN_REASONS = new LinkedHashMap<>(Map.of());

    static {
        BEAN_REASONS.put(Pattern.compile("must not be (null|empty|blank)", Pattern.CASE_INSENSITIVE), "未填写");
        BEAN_REASONS.put(Pattern.compile("must be greater than 0|must be positive", Pattern.CASE_INSENSITIVE), "必须大于 0");
        BEAN_REASONS.put(Pattern.compile("size must be between", Pattern.CASE_INSENSITIVE), "长度不符合要求");
    }

    private static final Map<String, String> LABELS = new HashMap<>(512);

    private static void p(String key, String label) {
        LABELS.put(key, label);
    }

    static {
        p("applicability_basis", "税目适用依据");
        p("calculation_basis", "计税依据");
        p("failure_reason", "失败原因");
        p("new_account_ref", "新收款账户");   // FS-021-R5：收款方财务负责人审批更换收款账户
        p("identity_basis", "身份认定依据");
        p("manual_reason", "人工抄表原因");
        p("new_meter_name", "新表名称");
        p("professional_basis", "专业认定依据");
        p("reference_no", "结果凭证编号");
        p("supplier_bill_reference", "供能账单编号");
        p("transaction_basis", "交易认定依据");
        p("verifier_id", "核实人员");
        // ── 第十一批 TK-05 通票安全例外 ──────────────────
        p("responsible_entity_id", "责任主体");
        p("safety_event_id", "安全事件");
        p("situation", "当时情形");
        p("ticket_instance_id", "票");
        // ── 第十一批 TK-04 商户消费奖励 ──────────────────
        p("business_format", "商户业态");
        // ── 第十批（储值 / 酒吧台位 / 传媒演出）复核 html B2a 补齐 ──────────────────
        p("adjust_reason", "调整理由");
        p("adjusting_settlement_id", "调整结算行");
        p("bar_merchant_id", "演出酒吧");
        p("basis", "依据");
        p("completed_content", "已完成内容");
        p("consume_txn_id", "原储值消费流水");
        p("dispute_reason", "争议理由");
        p("media_merchant_id", "传媒公司");
        p("origin_item_id", "原应收应付款项");
        p("payee_entity_id", "收款主体");
        p("reversal_txn_id", "回冲流水");
        p("show_id", "演出场次");
        p("show_kind", "场次类型");
        p("split_session_id", "拆出的原台会话");
        // ── 组织 / 主体 ──────────────────────────────────────────────
        p("project_id", "项目");
        p("project_name", "项目名称");
        p("operating_project_ids", "经营项目");
        p("merchant_id", "商户");
        p("merchant_ids", "商户");
        p("merchant_name", "商户名称");
        p("merchant_type", "商户类型");
        p("management_entity_id", "管理公司");
        p("operation_entity_id", "运营主体");
        p("organization_id", "组织");
        p("org_name", "组织名称");
        p("org_category", "组织类别");
        p("entity_name", "主体名称");
        p("to_status", "新状态");
        p("entity_role", "主体角色");
        p("business_entity_id", "经营主体");
        p("supervising_company_id", "主管公司");
        p("supervising_company_reason", "主管公司指定理由");
        p("subject_id", "主体");
        p("subject_type", "主体类型");
        // 第十八批第 24 条 高价值判定阈值上下限、物料手工标记高价值、后台高价值复核页复核对象摘要。
        p("high_value_threshold_min_cent", "高价值阈值下限");
        p("high_value_threshold_max_cent", "高价值阈值上限");
        p("manual_high_value", "人工认定高价值");
        p("subject_summary", "复核对象摘要");
        p("partner_id", "合作方");
        p("partner_kind", "合作方类别");
        p("counterparty_id", "往来单位");
        p("supplier_id", "供应商");
        p("supplier_name", "供应商名称");
        p("provider", "供应商");
        p("provider_code", "供应商编码");
        p("brand_id", "品牌");
        p("brand_name", "品牌名称");
        p("brand_type", "品牌类型");
        p("intended_business_type", "意向业态");
        // 第十八批第 30 条 招商黑名单例外放行与意向关键阶段主管确认。
        p("blacklist_exception_id", "黑名单例外放行单");
        p("pending_stage", "待确认阶段");
        p("pending_review_id", "待确认复核单");
        p("used_lead_id", "放行关联线索");
        p("used_intent_id", "放行所建意向");
        p("bar_id", "酒吧");
        p("venue_id", "场地");
        p("venue_type", "场地类型");
        p("maintenance_vendor_id", "维保供应商");

        // ── 账号 / 权限 / 认证 ───────────────────────────────────────
        p("user_id", "用户");
        p("username", "用户名");
        p("login_name", "登录名");
        p("password", "密码");
        p("authentication", "登录凭证");
        p("access_token", "登录凭证");
        p("refresh_token", "登录凭证");
        p("request", "请求");
        p("invitation_token", "邀请码");
        p("sms_code", "短信验证码");
        p("verification_code", "验证码");
        p("role_id", "角色");
        p("capability_code", "能力编码");
        p("capability_name", "能力名称");
        p("capabilities", "能力项");
        p("approver_permission_code", "审批权限");
        p("principal_user_id", "负责人");
        p("owner_user_id", "负责人");
        p("owner_person", "责任人");
        p("owner_department", "责任部门");
        p("operator_user_id", "操作人");
        p("actor_user_id", "操作人");
        p("operator_note", "操作说明");
        p("assignee_id", "处理人");
        p("confirmer_id", "提单确认人");
        p("target_handler_id", "目标处理人");
        p("target_user_id", "目标用户");
        p("viewer_user_id", "查看人");
        p("closed_by_user_id", "关闭人");
        p("reported_by_user_id", "上报人");
        p("cashier_user_id", "收银员");
        p("reviewer_id", "复核人");
        p("reviewed_by", "复核人");
        p("supervisor_confirmed_by", "主管确认人");
        p("acceptance_by", "验收人");
        p("inspector_id", "巡检人");
        p("signer_name", "签署人");
        p("public_key", "公钥");
        p("app_key", "应用标识");
        p("nonce", "随机串");
        p("signature", "签名");
        p("checksum", "校验值");
        p("seed", "随机种子");

        // ── 客人 / 会员 ──────────────────────────────────────────────
        p("customer_id", "客户");
        p("customer_name", "客户姓名");
        p("customer_name_or_nickname", "客户姓名或昵称");
        p("to_name_or_nickname", "姓名或昵称");
        p("visitor_name", "访客姓名");
        p("contact_name", "联系人");
        p("contact_phone", "联系电话");
        // 第十八批第 31 条 经销合同指定经办人与停用后对方确认留证。
        p("counterparty_confirmation_id", "对方确认留证记录");
        p("designated_handler_at", "经办人指定时间");
        p("designated_handler_by", "经办人指定人");
        p("designated_handler_user_id", "指定经办人");
        p("handler_user_id", "经办人");
        p("matter_type", "确认事项");
        p("related_object_id", "关联单号");
        p("used_by_id", "使用人");
        p("phone", "手机号");
        p("receiver_phone", "接收人手机号");
        p("recipient", "接收人");
        p("recipient_name", "接收人姓名");
        p("recipient_phone", "接收人手机号");
        p("guest_count", "客人人数");
        p("guest_source", "客人来源");
        p("crew_count", "人员数量");
        p("level_code", "等级编码");
        p("level_name", "等级名称");
        p("level_rank", "层级");
        p("upgrade_threshold", "升级门槛");
        p("point_multiplier_basis_points", "积分倍率（万分比）");
        p("streak_days", "连续天数");
        p("award_points", "奖励积分");
        p("multiplier_basis_points", "倍率（万分比）");
        p("staff_level_id", "员工职级");
        p("sales_position", "销售岗位");
        p("position_code", "岗位编码");
        p("work_scope", "工作范围");
        p("shift_id", "班次");
        p("fault_id", "全园故障记录");
        p("dispatch_id", "派驻记录");
        p("station_code", "工位编码");
        p("registration_photo_refs", "登记照片");
        p("manual_note", "人工备注");   // 第十八批 AP 段 254-R1（BSM:1170「填写人工备注」）
        p("consent_type", "授权类型");

        // ── 订单 / 账单 / 支付 ───────────────────────────────────────
        p("order_id", "订单");
        p("order_item_id", "订单明细");
        p("bill_id", "账单号");
        p("merged_bill_id", "合并后账单");
        p("business_id", "业务单号");
        p("business_ref", "业务关联单");
        p("business_order_id", "业务单号");
        p("business_order_type", "业务单类型");
        p("business_type", "业务类型");
        p("business_date", "业务日期");
        p("payment_id", "支付单号");
        p("pos_transaction_no", "POS 流水号");
        p("payment_intent_id", "支付意向单");
        p("payment_method", "支付方式");
        // 第十八批 CT 段第 424 条（第十八批裁决 105）：柜台开卡充值发卡状态、储值台账收款人、柜台充值撤销申请
        p("issuance_status", "发卡状态");
        p("counter_cashier", "收款人");
        p("reversal_request_id", "撤销申请编号");
        p("reversal_request_status", "撤销申请状态");
        p("reversible", "可撤销");
        // 第 1184 条：柜台充值录错手机号更正
        p("correct_phone", "正确手机号");
        p("finance_reviewer_id", "财务复核人账号");
        p("correctable", "可更正");
        p("sales_channel", "销售渠道");
        p("customer_paid_at", "客人付款时间");
        p("fee_layer", "费用层");
        p("route_fee_cent", "通路费");
        p("participant_count", "第二段参与家数");
        p("rank_no", "名次");
        p("period_value", "通告期");
        p("period_unit", "通告期单位");
        p("refund_id", "退款单号");
        p("refund_domain", "退款业务域");
        p("refund_amount_cent", "退款金额");
        p("void_id", "作废单号");
        p("session_id", "场次");
        p("merged_session_id", "合并后场次");
        p("table_id", "桌台");
        p("table_name", "桌台名称");
        p("table_type", "桌台类型");
        p("target_table_id", "目标桌台");
        p("reservation_id", "预订");
        p("reservation_time", "预订时间");
        p("group_booking_id", "团体预订");
        p("queue_entry_id", "排队号");
        p("saved_bottle_id", "存酒记录");
        p("renewal_id", "转存记录");
        p("manual_pickup_id", "人工例外取酒申请");
        p("present_in_person", "客户本人到场");   // 18AP 收尾复核修正：人工例外取酒放酒请求键
        p("remedy_id", "补存/赔付记录");
        p("remedy_type", "补存/赔付方式");
        p("bearer_type", "承担方类型");
        p("bearer_id", "承担方");
        p("original_merchant_id", "原门店商户");
        p("pickup_location", "领取地点");
        p("received_quantity", "实收数量");
        p("condition", "接收状态");
        p("staff_user_id", "责任员工");
        p("role", "审批角色");
        p("scene", "验证码用途");
        p("to_phone", "受让人手机号");
        p("customer_phone", "客户手机号");
        p("bottle_label_value", "存酒标签");
        p("combo_name", "套餐名称");
        p("package_name", "套餐名称");
        p("catalog_item_id", "商品目录项");
        p("product_id", "商品");
        p("product_name", "商品名称");
        p("item_id", "明细项");
        p("item_name", "明细名称");
        p("items", "明细项");
        p("line", "明细行");
        p("line.amount_cent", "明细行金额");
        p("delivered_items", "交付明细");
        p("quantity", "数量");
        // 第十八批第 33 条：物料安全库存（采购建议量算式用）。
        p("min_quantity", "安全库存");
        p("unit", "单位");
        p("variant_type", "人群/渠道");
        p("tip_amount_cent", "小费金额");
        p("minimum_spend_cent", "最低消费");
        p("additional_min_consumption_cent", "追加最低消费");
        p("additional_deposit_amount_cent", "追加押金");
        p("additional_service_fee_cent", "追加服务费");
        p("opening_cash_cent", "备用金");
        p("declared_cash_cent", "申报现金金额");
        // 第十八批 R 段第 142 条 142-R1：财务复核平账的长款原因（BSM:1081「由财务调取视频录像查明差额产生的原因」）。
        p("overage_cause", "长款原因（录像查明）");
        // 第十八批 R 段第 142 条 142-R4：复核平账带的短款责任人不是本班次当班收银员时报错的字段键（与前端 fieldLabels.ts 同名）。
        p("responsible_user_id", "责任人");
        // 第十八批 R 段第 142 条 142-R2：班结填的接班人账号不存在时报错的字段键（与前端 fieldLabels.ts 同名）。
        p("handover_to_user_id", "交接给");
        // 第十八批 R 段第 152 条 152-R2：邀请函扫码预览返回的「订台尚无订台人、可选「我是订台人」」（第十八批裁决 34）。
        p("holder_claimable", "可认领为订台人");
        p("daily_close_id", "日结单号");
        p("handover_id", "交接单号");

        // ── 票务 / 权益 / 券 ────────────────────────────────────────
        p("ticket_id", "票券");
        p("ticket_name", "票种名称");
        p("ticket_type_id", "票种");
        p("entitlement_content", "让利权益内容");
        p("ticket_category", "票务类别");
        p("entitlement_id", "权益");
        p("entitlement_code", "权益编码");
        p("entitlement_type", "权益类型");
        p("entitlement_ref", "权益关联单");
        p("entitlement_template_id", "权益模板");
        p("allowed_free_entry_count", "免费入场次数");
        p("voucher_instance_id", "券");
        p("voucher_kind", "券类别");
        p("voucher_count", "所用停车抵免券张数");
        p("claim_code", "领取码");
        p("redeem_method", "兑换方式");
        p("redemption_id", "兑换单号");
        p("redemption_voucher_no", "兑换券号");
        p("verification_id", "核销记录");
        p("entry_id", "入场记录");
        p("qr_content", "二维码内容");
        p("credential_type", "凭据类型");
        p("credential_payload", "凭据内容");

        // ── 财务 / 结算 / 合同 ──────────────────────────────────────
        p("amount_cent", "金额");
        p("actual_amount_cent", "实际金额");
        p("total_amount_cent", "合计金额");
        p("split_amount_cent", "拆分金额");
        p("settlement_amount_cent", "结算金额");
        p("payout_cent", "结算金额");
        p("payout_pay_slot", "发放付账日");   // 211-R2 分红方案发放付账日（BSM:1787）
        p("effective_from", "生效起");   // 234-R1 分红方案版本生效起始日期（BSM:521），与前端字典同名
        p("period_min_months", "周期下限");   // 244-R1 分红周期下限（ENUM:299「须同时配置上下限」）
        p("period_max_months", "周期上限");   // 244-R1 分红周期上限
        p("platform_share_min_bps", "平台比例下限");   // 272-R1 分红方案平台（参股方）比例下限（BSM:1775「须同时配置上下限」）
        p("platform_share_max_bps", "平台比例上限");   // 272-R1 分红方案平台（参股方）比例上限
        // 第十八批 AX 段 273-R1 酒吧借款登记（PGM:436「出借时须写明金额、利率、还款期限与还款顺序」）。
        p("lender_name", "出借方");
        p("lender_entity_id", "出借方主体");
        p("principal_cent", "本金");
        p("annual_rate_bps", "年利率（万分比）");
        p("interest_cent", "到期应付利息");
        p("lent_on", "出借日");
        p("due_date", "到期日期");
        p("repay_order", "还款顺序");
        p("price_cent", "价格");
        p("pack_quantity", "每份件数");
        p("price_mode", "计价方式");
        p("base_calendar_price_mode", "基础日历定价方式");
        p("dynamic_pricing_rule_id", "动态定价规则");
        p("adjustment_id", "调整单号");
        p("adjustment_type", "调整类型");
        p("payable_ratio_bps", "打几折");   // 第 1122 条
        p("adjustment_amount_cent", "调整金额");
        p("adjustment_rate", "调整比例");
        p("commission_mode", "分成方式");
        p("commission_ids", "提成记录编号");
        p("accrual_days", "计提营业日");
        p("order_days", "下单营业日");
        p("settlement_id", "结算单号");
        p("settlement_mode", "结算方式");
        p("settlement_entity_id", "结算主体");
        p("settlement_subject_id", "结算主体");
        p("settlement_catalog_entry_id", "内部结算价版本");   // 236-R1 核销所用内部结算价目录行（ENUM:54）
        p("statement_id", "对账单号");
        // 第 75 条：短期经营激励申请与单次有效期上限（须同时配置上下限）。
        p("special_approval_term_value", "短期经营激励单次有效期上限");
        p("special_approval_term_unit", "短期经营激励有效期单位");
        p("special_approval_term_min_value", "有效期上限参数的下限");
        p("special_approval_term_max_value", "有效期上限参数的上限");
        p("incentive_applications", "短期经营激励申请");
        p("incentive_submittable", "可提交短期经营激励"); // 第十八批 DP 段第 619 条 619-R2
        p("term_value", "激励期限");
        p("term_unit", "激励期限单位");
        p("max_excess_cent", "最大超出额");
        // 第十八批 DP 段第 512 条 512-R1：保存草案、提交改价响应里的逐票超池明细。
        p("pool_overflow", "超池明细");
        p("lowest_price_cent", "最低实付价");
        p("first_segment_cent", "第一段应分合计");
        p("pool_cent", "可分配池");
        p("excess_cent", "每份超出额");
        p("approved_excess_cent", "已批超出额");
        p("from_date", "起始日期");
        // 第十八批 DP 段第 512 条 512-R2：超池审批申请（改动内容由后端写好、写到人的带姓名）。
        p("change_type_label", "变更类型名称");
        p("change_summary", "改动内容");
        p("initiated_by", "发起人");
        p("initiated_by_name", "发起人姓名");
        p("lines", "明细行");
        // 第十八批 DP 段第 512 条 512-R4：草案编号、待审版本编号，连同 512-R1、512-R2 响应里的票种、试算与赠送权益预估成本整行列。
        p("draft_id", "草案编号");
        p("pending_rule_version_id", "待审版本编号");
        p("ticket_type", "票种");
        p("trial", "试算");
        p("prededuct_mode", "预扣方式");
        p("ticket_gift_amount_cent", "赠送整额");
        p("monthly_cap_amount_cent", "每月封顶金额");
        p("variance_handling", "差额处理规则");
        p("trial_result", "逐票种试算结果");
        p("subsidy_cent", "要贴金额");
        p("ticket_count", "票数");
        p("incentives", "追溯激励");
        p("tickets", "逐张明细");
        p("decided_by", "审批人");
        p("decided_by_name", "审批人姓名");
        p("decision_note", "审批意见");
        p("ar_ap_item_id", "应收应付明细");
        p("ledger_source", "台账来源");
        p("retro_note", "超开原因说明");   // 第十八批 DH 段第 395 条 E1-R13；DN 段 533-R1 起写各类超开原因
        p("red_reversal_required", "需先红冲");   // 第十八批 DN 段 533-R1：已开票的超过应开额，须先红冲再重开
        // 第十八批 AM 段第 241 条 241-R1（BSM:1803 付款确认；第十八批裁决 65「按台账来源逐个分」、68 台账勾选合发）。
        p("ar_ap_item_ids", "应收应付款项");
        p("payment_type", "支付类型");
        p("payment_type_label", "支付类型名称");
        p("confirmation_id", "付款确认单号");
        p("object_ids", "对象标识列表");
        p("confirmations", "付款确认记录");
        p("expense_type", "费用类型");
        // 第十八批 EY 段第 785 条：派驻人员非报酬费用（费用台账录入与逐人统计）。
        p("dispatch_record_id", "派驻登记");
        p("dispatch_cost_kind", "费用种类");
        p("cost_source", "费用来源");
        p("cost_kind", "费用种类");
        p("movement_id", "库存流水");
        p("fee_event", "费用事件");
        p("fee_items", "费用总表");
        p("fee_name", "费用名目");
        p("billing_basis", "计费基数");
        p("bearer", "承担方");
        p("period", "期间");
        p("period_label", "期间名称");
        p("period_type", "期间类型");
        p("period_month", "月份");
        p("contract_id", "合同");
        // CG-11a 经销
        p("dealer_id", "经销商");
        p("dealer_contract_id", "经销合同");
        p("contract_no", "合同编号");
        p("sales_entity_id", "销售主体");
        p("central_warehouse_id", "中心仓");
        p("catalog_id", "价格目录");
        p("inquiry_id", "询价单");
        p("overpayment_id", "超收记录");
        p("target_order_id", "抵扣订单");
        p("return_id", "退货单");
        p("legal_representative", "法定代表人");
        p("invoice_id", "发票");
        p("invoice_no", "发票号");
        p("reason_type", "退货原因");
        p("result", "结果");
        p("return_freight_bearer", "退回运费承担方");
        // method 键招商跟进（电话/拜访/微信）、经销收款、考勤打卡共用，取中性名；取值由结果区按键取值表各自翻译。
        p("method", "方式");
        p("usage", "用途");
        p("parent_contract_id", "主合同");
        p("contract_entity_id", "合同主体");
        p("contract_subject_id", "合同签约主体");
        p("supply_contract_id", "供货合同");
        p("contract_basis", "合同及双方确认依据");
        p("source_payment_id", "原实际付款");
        p("is_current", "当前有效账款");
        p("purchase_id", "采购申请");
        p("source_reference", "售出依据单号");
        p("responsibility_terms", "费用与责任约定");
        p("amusement_project_id", "游乐项目");
        p("complex_id", "所属综合体");
        p("zone_id", "所在地时区");
        p("close_hour", "闭店时点");
        p("min_close_hour", "最早闭店时点");
        p("max_close_hour", "最晚闭店时点");
        p("renewed_until", "续约至");
        p("valid_until", "有效期至");
        // 第十八批 GU 段 1182-R3 超时待批页代批（同前端 fieldLabels.ts）。
        p("urged_user_ids", "催过的原审批人");
        p("urge_method", "催办方式");
        p("initial_password", "初始密码");
        p("dealer_documents_reviewed", "四项资料已核对");
        p("parent_object_id", "上级单据编号");
        p("step", "审批步骤");
        p("applicant", "申请人");
        p("original_approvers", "原审批人");
        p("urge_required", "是否须先催办");
        p("can_decide", "能否在本页办理");
        p("can_reject", "能否驳回");
        p("extra_input", "批准时另填的内容");
        p("page_label", "原办理页面");
        p("data_from", "数据起始日期");
        p("data_to", "数据截止日期");
        p("data_window", "外审数据时段");
        p("expires_at", "到期时间");
        p("expiry_action", "到期处理方式");
        p("lead_id", "线索");
        p("intent_id", "意向单号");
        p("candidate_ids", "招商对象");
        p("operating_area_sqm", "经营面积");
        p("total_difference_cent", "差额合计");
        p("difference_id", "差异单号");
        p("difference_type", "差异类型");
        p("difference_count", "差异数量");
        p("variance_id", "差异单号");

        // ── 库存 / 调拨 / 盘点 ──────────────────────────────────────
        p("inventory_item_id", "库存商品");
        p("inventory_variance_id", "库存差异单");
        p("stocktake_id", "盘点单号");
        p("stock_location_id", "库位");
        p("location_id", "库位");
        // 第十八批 M 段第 117 条：工单用料费用承担方与承担方争议（BSM:1380）。
        p("cost_bearer", "费用承担方");
        p("claimed_cost_bearer", "主张的费用承担方");
        p("claimed_merchant_id", "主张承担的商户");
        p("from_location_id", "调出库位");
        p("to_location_id", "调入库位");
        p("warehouse_id", "仓库");
        p("transfer_id", "调拨单号");
        p("transfer_type", "调拨类型");
        p("movement_type", "出入库类型");
        p("from_owner_id", "原归属方");
        p("from_owner_type", "原归属方类型");
        p("to_owner_id", "新归属方");
        p("to_owner_type", "新归属方类型");
        p("batch_id", "批次号");
        p("batch_no", "批次号");
        p("trace_code", "溯源码");
        p("trace_code_id", "溯源码");
        p("trace_codes", "溯源码");
        p("expected_count", "应有数量");
        p("actual_count", "实际数量");
        p("source_count", "来源数量");
        p("pending_count", "待处理数量");
        p("open_count", "未处理条数");
        p("capacity", "容量");

        // ── 空间 / 楼宇 / 设备 / 巡检 ───────────────────────────────
        p("space_id", "空间");
        p("space_ids", "空间");
        p("space_name", "空间名称");
        p("space_type", "空间类型");
        p("signed_pending_contract_id", "已签待交合同");
        p("signed_pending_effective_date", "约定起租日");
        p("floor_no", "楼层");
        p("floor_plan_id", "平面图");
        p("point_id", "点位");
        p("endpoint_key", "点位标识");
        p("checked_endpoints", "巡检点位");
        p("check_scope", "巡检范围");
        p("inspection_id", "巡检单号");
        // 第十八批 BS 段第 373 条 373-R5：游乐巡检走点扫到的点位码（POST /api/v1/amusement/projects/{id}/inspection-points/{seq}/check）。
        p("point_code", "点位码");
        // 第十八批 CF 段第 404 条 404-R1：主管复核通过的点位补录落的走点行带补录单编号。
        p("backfill_id", "人工补录单");
        p("equipment_name", "设备名称");
        p("equipment_type", "设备类型");
        p("disposal_method", "处置方式");
        p("scrap_id", "报废单");
        p("residual_counterparty_id", "残值回收方");
        p("alarm_type", "告警类型");
        p("priority", "优先级");
        p("duty_role", "接警值守角色");
        p("fault_scenario", "故障场景");
        p("handling_requirement", "处置要求");
        p("judgement", "处置判定");
        // HP-P01 停车场
        p("plate_no", "车牌");
        p("temp_code", "临时码");
        p("vehicle_kind", "车辆类型");
        p("parking_session_id", "停车记录");
        p("session_ref", "停车系统记录号");
        p("payment_ref", "停车系统缴费单号");
        p("entered_at", "入场时间");
        p("exited_at", "出场时间");
        p("paid_at", "缴费时间");
        p("reported_at", "回传时间");
        p("total_spaces", "车位总数");
        p("occupied_total", "在场车辆数");
        p("occupied_monthly", "在场月租车辆数");
        p("occupied_staff", "在场员工车辆数");
        p("fee_cent", "停车费");
        p("paid_cent", "已缴金额");
        p("release_reason", "放行原因");
        p("waive_type", "免费或减免");
        p("reduction_cent", "减免金额");
        p("provider_entity_id", "提供主体");
        p("meter_id", "表计");
        p("parent_meter_id", "上级表计");
        p("meter_type", "表计类型");
        p("reading_id", "抄表记录");
        p("read_mode", "抄表方式");
        p("energy_fee_basis", "能耗计费口径");
        p("gather_object", "采集对象");
        p("gps_lat", "纬度");
        p("gps_lng", "经度");
        p("device_id", "设备");
        p("device_code", "设备编码");
        // 第十八批 CF 段第 407 条：游乐设备分级与依赖关系、辅助设备停用后继续运行判定。
        p("safety_class", "设备分级");
        p("dependency", "依赖关系");
        p("conclusion", "判定结论");
        p("conditions", "判定依据条件");
        p("judged_by", "判定人");
        p("judged_at", "判定时间");
        p("reasons", "停用原因");
        p("stopped_at", "停用起点");
        p("latest_judgement", "最近判定");
        p("from_class", "原分级");
        p("from_dependency", "原依赖关系");
        p("to_class", "申请分级");
        p("to_dependency", "申请依赖关系");
        p("operating_capacity_reached", "已达运营容量");
        p("device_model", "设备型号");
        p("repair_work_order_id", "维修工单");
        p("bound_space_id", "绑定空间");
        p("staff_id", "员工");
        p("terminal_type", "终端类型");
        p("kiosk_mode", "自助机模式");
        p("fallback_mode", "降级模式");
        p("max_concurrent", "最大并发");
        p("adapter_type", "适配类型");
        p("environment", "环境");
        p("rollout_id", "灰度批次");

        // ── 工单 / 风控 / 合规 ──────────────────────────────────────
        p("parent_ticket_id", "父工单");
        p("incident_id", "事件单号");
        p("incident_type", "事件类型");
        p("evacuation_required", "需要组织退场");
        p("evacuation_required_from", "需要组织退场（改前）");
        p("evacuation_required_to", "需要组织退场（改后）");
        p("onsite_people_count", "当时场内人数");
        p("evacuated_at", "全部人员实际退出时刻");
        p("evacuation_note", "应急处置经过");
        p("exception_id", "异常单号");
        p("abnormal_note", "异常说明");
        p("abnormal_level", "异常分级");
        p("alert_id", "告警编号");
        p("alert_type", "告警类型");
        p("hit_id", "命中记录");
        p("violation_id", "违规记录");
        p("violation_type", "违规类型");
        p("risk_level", "风险等级");
        p("policy_status", "策略状态");
        p("blocking_scope", "阻断范围");
        p("disposition", "处置结论");
        p("decision", "处理决定");
        p("resolution", "处理结论");
        p("resolution_conclusion", "处理结论");
        p("resolution_note", "处理说明");
        p("review_id", "复核单号");
        p("forwarded_to", "转交对象");
        p("final_approver_id", "最终审批人");
        p("line_code", "审批线");
        p("line_name", "审批线名称");
        p("required_line_codes", "必需审批线");
        // 第十八批 AM 段第 241 条 241-R8：付款确认流程（两线之外的必带线）。
        p("line_codes", "必带审批线");
        p("parallel_lines.line_code", "并行审批线");
        p("min_start_rank", "最低起点层级");
        p("entry_user_id", "起点人");
        p("superior_id", "直接上级");
        p("review_result", "复核结果");
        p("request_type", "申请类型");
        p("approval_note", "审批意见");
        p("archive_reason", "归档原因");
        // 第十八批 CY 段第 454 条：批量存档所选对象、一次性存档条数上限（值与上下限）。
        p("item_ids", "存档对象");
        p("limit_count", "一次性存档条数上限");
        p("limit_min", "条数上限下限");
        p("limit_max", "条数上限上限");
        p("close_reason", "关闭原因");
        p("close_method", "关单方式");
        // 第十八批 M 段第 111 条 111-R4、第 118 条 118-R1：客诉跟进的涉及门店与投诉类别。
        p("complaint_class", "投诉类别");
        p("store_merchant_id", "涉及门店");
        // 第十八批 M 段第 116 条：员工 App 本端可用功能（GET /api/v1/terminals/staff-app-functions）。
        p("functions", "可用功能");
        p("handle_minutes", "处理时长");
        p("response_minutes", "响应时长");
        p("remind_minutes", "最晚到店前提醒分钟数");
        p("limit_minutes", "支付时限（分钟）");
        p("min_minutes", "分钟数下限");
        p("max_minutes", "分钟数上限");
        // 第十八批 AB 段第 190 条 190-R1：酒吧转台次数上限（值与上下限同配，单位：次；与前端 fieldLabels.ts 同名）。
        p("value_count", "取值（次）");
        p("min_count", "下限（次）");
        p("max_count", "上限（次）");
        p("effective_count", "生效值（次）");
        // 第十八批 F 段第 14 条：人工补录（原因、责任人、凭证、录音起始）与补录参数（时限、录音提前量，值与上下限同配）。
        p("responsible_staff_id", "责任人");
        p("evidence_attachment_ids", "证据附件");
        // 第十八批 T 段第 157 条 157-R4：高价值挂起订单转坏账的照片、视频双证据。
        p("photo_attachment_ids", "照片附件");
        p("video_attachment_ids", "视频附件");
        // 第十八批 T 段第 157 条 157-R6：挂起订单发起取消所列的已出品明细。
        p("order_item_ids", "订单明细");
        p("recording_started_at", "录音起始时间");
        p("window_min_days", "补录时限下限（天）");
        p("window_max_days", "补录时限上限（天）");
        p("recording_lead_minutes", "录音提前分钟数");
        p("lead_min_minutes", "录音提前分钟数下限");
        p("lead_max_minutes", "录音提前分钟数上限");
        // 第十八批 F 段第 14 条 14-R3：销售归属补录的拟归属人（与前端 fieldLabels.ts 同名）。
        p("sales_staff_id", "销售员工");
        p("pour_device_equipped", "是否配有出酒量采集设备");
        // 第十八批 I 段第 76 条 76-R1：物料规格容量（与前端 fieldLabels.ts 同名）。
        p("spec_volume_ml", "规格容量（毫升）");
        p("volume_ml", "出酒或报损量（毫升）");
        p("suspension_id", "代订权限停用记录");
        p("penalty_points", "扣分");
        p("min_penalty_points", "单次扣分下限");
        p("max_penalty_points", "单次扣分上限");
        p("reported_channel", "上报渠道");
        p("robot_task_ref", "机器人任务号");
        p("scenario", "场景");
        p("stage_name", "阶段名称");
        p("target_stage", "目标阶段");

        // ── 对接 / 第三方 / 任务 ────────────────────────────────────
        p("channel", "渠道");
        p("external_business_id", "外部单号");
        // 第十八批 U 段第 155 条 155-R3（PGM:287「界面全中文（所有终端零英文）」）：回流退款所退原订单。
        p("original_external_business_id", "原订单外部单号");
        p("external_store_id", "外部门店号");
        p("external_product_id", "外部商品号");
        p("external_conversation_id", "外部会话号");
        p("conversation_id", "会话编号");
        p("import_task_id", "导入任务");
        p("client_task_id", "客户端任务号");
        p("task_id", "任务");
        p("tasks", "任务");
        p("task_type", "任务类型");
        p("sync_type", "同步类型");
        p("source", "来源");
        p("source_name", "来源名称");
        p("source_type", "来源类型");
        p("source_domain", "来源业务域");
        p("source_payload", "来源报文");
        p("binding_scope", "绑定范围");
        p("window_key", "窗口标识");
        p("window_type", "窗口类型");
        p("message_id", "消息");
        p("preview_id", "清理预览");
        p("message_template", "短信模板");
        p("notice_id", "公告");
        p("template_id", "模板");
        p("template_code", "模板编码");
        p("template_name", "模板名称");
        p("definition_id", "定义编号");
        p("plan_id", "方案");
        p("plan_name", "方案名称");
        p("rule_id", "规则");
        p("rule_name", "规则名称");
        p("rule_type", "规则类型");
        p("rule_value", "规则取值");
        p("config_id", "配置编号");
        p("config_type", "配置类型");
        // 第十八批 CR 段第 395 条 395-R1：结算配置追溯适用申请（BSM:521「必须单独申请、说明追溯范围与理由」），与前端字典同名。
        p("retro_from", "追溯起始日期");
        p("retro_to", "追溯截止日期");
        p("impact_cent", "影响金额");
        // 第十八批 DH 段第 395 条 E1-R18：追溯申请详情、逐笔、各家、对方结清、日结差额与款项中文名（同前端 fieldLabels.ts）。
        p("status_label", "状态说明");
        p("submitted_by", "提交人");
        p("submitted_at", "提交时间");
        p("decided_at", "审批时间");
        p("executed_at", "执行时间");
        p("document_type", "单据类型");
        p("document_id", "单据编号");
        p("original_config_id", "原配置版本");
        p("original_amount_cent", "原金额");
        p("retro_amount_cent", "重算金额");
        p("adjustment_ref", "调整记录");
        p("bucket", "账龄段");
        p("page", "页码");
        p("size", "大小");
        p("item_count", "明细数");
        p("registered_by", "登记人");
        p("registered_at", "登记时间");
        p("refunded_cent", "已退金额");
        p("fee_label", "费用名称");
        p("version_label", "版本说明");
        p("version_replaced", "版本已被替换");
        p("retro_before", "截止时刻");
        p("range_text", "追溯范围");
        p("all_projects", "全平台");
        p("project_names", "所涉综合体");
        p("reason_category", "原因分类");
        p("reason_category_label", "原因分类名称");
        p("submitted_impact_cent", "提交时影响合计");
        p("submitted_item_count", "提交时影响笔数");
        p("submitted_unaffected_count", "提交时无影响笔数");
        p("executed_impact_cent", "执行时影响合计");
        p("executed_item_count", "执行时影响笔数");
        p("executed_unaffected_count", "执行时无影响笔数");
        p("reversed_cent", "已冲回金额");
        p("never_posted_cent", "已退票未补退金额");
        p("net_impact_cent", "现在净额");
        p("submitted_by_name", "提交人姓名");
        p("remainder_closed_at", "还差部分关闭时间");
        p("submitted_summary", "提交时汇总");
        p("executed_summary", "执行时汇总");
        p("changes", "执行时变动");
        p("by_original", "按原版分列");
        p("parties", "各家补退");
        p("months", "所涉月份");
        p("items_total", "逐笔总笔数");
        p("unaffected_note", "无影响说明");
        p("counterparty", "对方结清");
        p("notes", "补充说明");
        p("hints", "提示");
        p("daily_closes", "所挂日结");
        p("scope_name", "范围名称");
        p("doc_count", "笔数");
        p("pay_cent", "补付金额");
        p("collect_cent", "追收金额");
        p("text", "说明");
        p("directions", "结清方向");
        p("already_at_rate", "对方已按此费率结过");
        p("settled_on", "结清日期");
        p("registered_by_name", "登记人姓名");
        p("direction_label", "方向名称");
        p("system_cent", "系统金额");
        p("registered_cent", "登记金额");
        p("allocated_cent", "已分金额");
        p("over_cent", "多登金额");
        p("closed", "已关闭");
        p("document_label", "单据名称");
        p("original_label", "原版本");
        p("impact_label", "影响说明");
        p("original_fee_cent", "原费用额");
        p("retro_fee_cent", "重算费用额");
        // 第十八批 DH 段第 395 条 SVC-R9（追-125）：门票综合服务费追溯每张票。
        p("month_id", "计费月");
        p("ticket_no", "票号");
        p("sold_on", "卖出日");
        p("base_cent", "基数");
        p("locks_month_cap", "月封顶跟这张票");
        p("refunded", "已退票");
        p("self_only", "自收");
        p("destination", "差额去向");
        p("reversed_note", "冲回说明");
        p("month_label", "月份名称");
        p("dividend", "已分红");
        p("cross_year", "跨年");
        p("bucket_label", "分块名称");
        p("party_type", "对方类型");
        p("party_id", "对方");
        p("party_name", "对方名称");
        p("money_kind", "款项类别");
        p("money_kind_label", "款项类别名称");
        p("has_open_dispute", "有未结异议");
        p("change", "变动");
        p("unaffected_count", "无影响笔数");
        p("event_label", "事件名称");
        p("actor_name", "操作人姓名");
        p("replaced", "已被替换");
        p("value_label", "取值");
        p("application_id", "申请编号");
        p("display_label", "款项名称");
        // 第十八批 DH 段第 395 条 E1-R11：结算单列表追溯净额、审阅追溯明细与回头改到本单的追溯（同前端 fieldLabels.ts）。
        p("retro_net_cent", "追溯调整净额");
        p("gift_retro_adjust_cent", "赠付追溯调整");
        p("gift_recovery_cent", "赠付预扣撤销追收"); // 第十八批 DO 段第 524 条 524-R2
        p("retro_application_id", "追溯申请");
        p("retro_lines", "追溯明细");
        p("retro_of_this_bill", "回头改到本单的追溯");
        p("internal_price_retro_by_provider", "内部结算价追溯调整（按实际提供方）");
        p("internal_price_retro_of_this_bill", "回头改到本单的内部结算价追溯");
        p("gift_drink_retro_cent", "送酒内部结算价追溯");
        p("exclusive_item_retro_cent", "指定店套餐内部结算价追溯");
        p("bill_month", "所在单月份");
        p("merchant_project_id", "商户所属综合体");
        p("change_id", "变更单号");
        p("change_type", "变更类型");
        p("trigger_type", "触发方式");
        p("steps", "步骤");
        p("reserve_release_delay_periods", "保留释放延迟期数");

        p("agreement_basis", "双方确认依据");
        p("boot_id", "手机本次启动标识");
        p("buyer_contact", "买方联系人");
        p("context_id", "手机领用记录");
        p("proposed_context_id", "待复核的手机领用记录");
        p("contract_number", "合同编号");
        p("delivery_batch_id", "交付批次");
        p("disposition_type", "处置方式");
        p("entity_id", "主体");
        p("event_id", "事件编号");
        p("handover_evidence", "交接依据");
        p("lot_id", "库存批次");
        p("old_device_code", "原工作手机编码");
        p("physical_route", "实物处理方式");
        p("replacement_device_id", "更换后的工作手机");
        p("resolution_type", "差异处理方式");
        p("responsibility_party", "责任承担方");
        p("source_note", "来源说明");
        p("tag_ref", "标签引用");

        // ── 通用 ────────────────────────────────────────────────────
        p("id", "标识");
        p("code", "编码");
        p("name", "名称");
        p("title", "标题");
        p("label", "标签");
        p("kind", "类别");
        p("mode", "模式");
        p("status", "状态");
        p("target_status", "目标状态");
        p("active", "启用状态");
        p("enabled", "启用开关");
        p("accepted", "确认结果");
        p("action", "操作");
        p("action_type", "操作类型");
        p("action_result", "操作结果");
        p("event", "事件");
        p("events", "事件");
        p("event_type", "事件类型");
        p("domain", "业务域");
        p("segment", "分段");
        p("scope_id", "范围标识");
        p("policy_key", "业务参数键");
        p("scope_type", "范围类型");
        p("category", "分类");
        p("category_name", "分类名称");
        p("type_code", "类型编码");
        p("type_name", "类型名称");
        p("target_id", "目标对象");
        p("target_type", "目标类型");
        p("target_date", "目标日期");
        p("object_id", "对象标识");
        p("object_type", "对象类型");
        p("ref_id", "关联单据");
        p("ref_type", "关联单据类型");
        // 第 23 条 23-R2 页面暗纹（PGM:687）。
        p("page_id", "页面");
        // 第 23 条 23-R4 可编辑版申请（PGM:687「说明用途与接收方」）与复核单说明里导出筛选条件的中文名（同前端 fieldLabels.ts）。
        p("purpose", "用途");
        p("scope", "范围");
        p("period_start", "期初");
        // 第十八批 K 段 97-R3 吧台消耗统计（同前端 fieldLabels.ts）。
        p("period_end", "期末");
        // 第十八批 AC 段第 210 条 210-R2 税费申报登记（同前端 fieldLabels.ts）。
        p("tax_type", "税种");
        p("period_start_month", "所属期首月");
        p("period_end_month", "所属期末月");
        p("declared_amount_cent", "实际申报金额");
        // 第十八批 AR 段第 233 条 233-R1、233-R3 实际缴纳登记与差异调整单（同前端 fieldLabels.ts）。
        p("payment_difference_cent", "缴税差异");
        p("difference_breakdown", "缴税差异分类");
        p("accounting_month", "计入月份");
        // 233-R2 税率版本（同前端 fieldLabels.ts）。
        p("income_type", "收入类型");
        // 233-R6 主体收入成本利润的起止月（同前端 fieldLabels.ts）。
        p("start_month", "起始月份");
        p("end_month", "截止月份");
        p("sale_form", "销售形式");
        p("pour_volume_ml", "出酒量（毫升）");
        p("subject_entity_id", "主体");
        p("actor_id", "操作人");
        p("event_name", "事件名称");
        // 第十八批 AN 段第 227 条 227-R2 操作留痕标签接口的各节（同前端 fieldLabels.ts）。
        p("business_types", "业务类型");
        p("actor_types", "操作人类型");
        p("event_names", "事件名称");
        p("permissions", "权限");
        p("from", "起始");
        p("to", "截止");
        p("limit", "条数上限");
        p("project_ids", "项目");
        p("request_id", "请求标识");
        p("reason", "原因");
        p("reflow_missing_reason", "没按约定回传的理由");
        // 第十八批 E 段第 22 条 证照宽限期与预警提前量（PGM:531）。
        p("valid_to", "有效期止");
        p("grace_days", "宽限天数");
        p("grace_min_days", "宽限天数下限");
        p("grace_max_days", "宽限天数上限");
        p("warning_months", "预警提前月数");
        p("warning_min_months", "预警提前月数下限");
        p("warning_max_months", "预警提前月数上限");
        // 第 1119 条 1119-R1 欠费清退月数（BSM:1348）。
        p("arrears_months", "欠费清退月数");
        p("min_arrears_months", "欠费清退月数下限");
        p("max_arrears_months", "欠费清退月数上限");
        // 第十八批 AH 段第 218 条 218-R2 高频出入场预警阈值（BSM:800）。
        p("night_threshold", "一晚出入阈值");
        p("night_min", "一晚阈值下限");
        p("night_max", "一晚阈值上限");
        p("two_day_threshold", "连续两日出入阈值");
        p("two_day_min", "连续两日阈值下限");
        p("two_day_max", "连续两日阈值上限");
        // 第十八批 AH 段第 215 条 215-R2 通票最低赠酒杯数（ENUM:34）。
        p("min_gift_cups", "最低赠酒杯数");
        p("min_gift_cups_lower", "最低赠酒杯数下限");
        p("min_gift_cups_upper", "最低赠酒杯数上限");
        // 第十八批 AH 段第 256 条 256-R1 门票退款确认拨付的原路退回结果（BSM:806）。
        p("payout_result", "原路退回结果");
        p("reason_code", "原因编码");
        p("note", "备注");
        p("comment", "备注");
        p("description", "说明");
        p("summary", "摘要");
        p("content", "内容");
        p("content_text", "内容正文");
        p("content_type", "内容类型");
        p("content_version", "内容版本");
        p("custom_deduction.name", "自定义扣减项名称");
        p("other_shareholders", "其他股东");   // 234-R2 分红方案其他股东（BSM:1775）
        p("other_shareholders.shareholder_name", "其他股东名称");
        p("other_shareholders.shareholder_type", "股东类型");
        p("other_shareholders.share_bps", "持股比例");
        p("expected_entry.amount_cent", "预期分录金额");
        p("expected_entry.external_business_id", "预期分录外部单号");
        p("attachment_id", "附件");
        p("attachment_ids", "附件");
        p("file_name", "文件名");
        p("image_url", "图片地址");
        p("image_width", "图片宽度");
        p("image_height", "图片高度");
        p("color", "颜色");
        p("url", "链接地址");
        p("direction", "方向");
        p("fixed", "固定值");
        p("version_no", "版本号");
        p("now", "当前时间");
        p("timestamp", "时间戳");
        p("occurred_at", "发生时间");
        p("holiday", "节假日");
        p("holiday_name", "节假日名称");
        p("acknowledgement_method", "确认方式");
        p("error_code", "错误码");
        p("error_message", "错误信息");
        p("account_id", "账户编号");
        // ── 第六批：工资完整模型 / 酒吧服务收入 / 个税 ───────────────────
        p("month", "月份");
        p("scheme_version_id", "薪资方案版本");
        p("calendar_version_id", "工资日历版本");
        p("facts_id", "计薪依据");
        p("calculation_id", "工资计算单");
        p("tax_assessment_id", "个税核定");
        p("origin_event_id", "原始事件");
        p("component_code", "薪资项目编码");
        p("payment_basis", "发放依据");
        p("source_basis", "来源依据");
        p("evidence_basis", "凭证依据");
        p("approval_basis", "审批依据");
        p("a_condition", "A档条件");
        p("professional_calculation_reference", "专业计算参考");
        p("owner_company_id", "经营主体");
        p("payer_company_id", "发薪主体");
        p("platform_company_id", "平台公司");
        p("next_user_id", "接手人员");
        p("target_service_staff_id", "目标服务人员");
        // ── 第八批：内部要货差异处理 / 分红依法可分配金额 ───────────────
        p("disposition_id", "差异处理登记");
        p("responsible_party", "责任方");
        p("legal_distributable_cent", "依法可分配金额");
        p("tax_accounting_ref", "财税核算依据");
        p("resolution_ref", "分配决议");
        p("period_tax_cent", "该期税费");   // 第十八批 AC 段 210-R3 分红单该期税费（BSM:1774，同前端 fieldLabels.ts）
        // 第十八批 AC 段 211-R1 整期暂不分红／暂缓分红登记（第十八批裁决 43，同前端 fieldLabels.ts）。
        p("hold_id", "暂不分红／暂缓分红登记");
        p("hold_type", "登记类别");
        p("negotiation_result", "协商结果");
        p("lift_result", "恢复协商结果");
        // 第十八批 AQ 段第 243 条 243-R1 酒吧关停结算（BSM:1787，同前端 fieldLabels.ts）。
        p("closeout_id", "关停结算登记");
        p("source_settlement_id", "原退租结算单");
        p("closed_business_date", "关店最后营业日");
        p("legal_nature", "法律性质");
        p("handling", "处理方式");
        p("handled_note", "处理说明");
        // ── 第十三批 B 段 ROOT-03-R3：会员注册 ───────────────
        p("birth_date", "生日");
        p("member_terms_version", "会员条款版本");
        p("privacy_terms_version", "隐私条款版本");
        // 第十三批 B 段 ROOT-03 订台与扫码点单（R19、R6、R7）。
        p("latest_arrival_at", "最晚到店时间");
        p("member_id", "被邀请人");
        p("scan_order_id", "扫码点单");
        // 第十三批 B 段 ROOT-03 账户注销、学生认证、投诉与票（R21、R28、clients-R8、R26、R29）。
        p("abandon_saved_bottles", "放弃存酒");
        p("saved_bottles", "名下存酒");
        p("chsi_verification_code", "学信网验证码");
        p("consent_id", "证件采集同意");
        p("certification_id", "学生认证申请");
        p("work_order_id", "投诉单");
        p("score", "满意度");
        p("customer_feedback", "客人反馈");
        p("buyer_phone", "客人手机号");
        // 第 123 条 123-R1 项目敏感操作授权范围（同前端 fieldLabels.ts）。
        p("center_latitude", "中心纬度");
        p("center_longitude", "中心经度");
        p("radius_meters", "授权半径（米）");
        p("min_radius_meters", "半径下限（米）");
        p("max_radius_meters", "半径上限（米）");
        // 第 1214 条：全园故障当天到场登记延期（同前端 fieldLabels.ts）。
        p("latitude", "纬度");
        p("longitude", "经度");
        p("fault_arrival_open", "可到场登记延期");
        p("shares", "人份");
        p("slot_indexes", "人份序号");
        // 第 1100 条：影响钱和业务判断的参数的上下限（同前端 fieldLabels.ts）；费用、层级的单位跟着所在那一项走。
        p("min_rate_per_square_meter_cent", "每平方米单价下限");
        p("max_rate_per_square_meter_cent", "每平方米单价上限");
        p("min_rate_bps", "比例下限（万分比）");
        p("max_rate_bps", "比例上限（万分比）");
        p("rate_bps_min", "抽成比例下限（万分比）");
        p("rate_bps_max", "抽成比例上限（万分比）");
        p("min_amount_min_cent", "保底额下限");
        p("min_amount_max_cent", "保底额上限");
        p("tier_upper_min_cent", "分档金额下限");
        p("tier_upper_max_cent", "分档金额上限");
        p("min_fee_value", "费用下限");
        p("max_fee_value", "费用上限");
        p("min_limit_amount_cent", "单笔额度下限");
        p("max_limit_amount_cent", "单笔额度上限");
        p("min_upgrade_threshold", "升级门槛下限");
        p("max_upgrade_threshold", "升级门槛上限");
        p("min_point_multiplier_basis_points", "积分倍率下限（万分比）");
        p("max_point_multiplier_basis_points", "积分倍率上限（万分比）");
        p("min_multiplier_basis_points", "倍率下限（万分比）");
        p("max_multiplier_basis_points", "倍率上限（万分比）");
        p("min_award_points", "奖励积分下限");
        p("max_award_points", "奖励积分上限");
        p("min_threshold_days", "提前天数下限");
        p("max_threshold_days", "提前天数上限");
        p("min_handle_minutes", "处理时长下限（分钟）");
        p("max_handle_minutes", "处理时长上限（分钟）");
        p("min_response_minutes", "响应时长下限（分钟）");
        p("max_response_minutes", "响应时长上限（分钟）");
        p("min_level", "层级下限");
        p("max_level", "层级上限");
        // 第 124 条 124-R4 结算单人工过账留痕（同前端 fieldLabels.ts）。
        p("posted_count", "过账笔数");
        // 第十八批 Y 段第 181 条 181-R1 对账差异四态（同前端 fieldLabels.ts）。
        p("cause_note", "差异原因");
        p("identified_cause", "差异原因");
        p("stage_entered_at", "本阶段起始时间");
        // 第 1121 条 对账差异请渠道说明与单方认定（同前端 fieldLabels.ts）。
        p("explanation", "说明");
        p("explanation_channel", "说明渠道");
        p("explanation_requested_at", "请渠道说明时间");
        p("explanation_due_at", "渠道说明期限");
        p("channel_explanation", "渠道说明");
        p("unilateral", "单方认定");
        // 第十八批 Y 段第 181 条 181-R2 对账差异停留时限与超时升级（同前端 fieldLabels.ts）。
        p("stage", "阶段");
        p("working_days", "工作日数");
        p("earliest_days", "最早距今天数");
        p("latest_days", "最晚距今天数");
        p("min_working_days", "时限下限（工作日）");
        p("max_working_days", "时限上限（工作日）");
        // 第十八批 AD 段第 204 条 204-R1 审批时限（同前端 fieldLabels.ts 现值）。
        p("deadline_working_days", "截止工作日数");
        p("stage_escalated_at", "本阶段超时升级时刻");
        // 第十八批 Y 段第 183 条 183-R2 复核修复：演出场次列表逐行结算待处理条数（同前端 fieldLabels.ts）。
        p("pending_settlement_count", "结算待处理条数");
        // 第十八批 AK 段第 221 条 221-R1 酒吧商品沽清两档（ENUM:111；同前端 fieldLabels.ts）。
        p("sold_out_type", "沽清档位");
        p("sold_out_until", "临时沽清到期时间");
        // 第十八批 AT 段第 292 条 292-R1 通票凑整允许尾数（BSM:754；同前端 fieldLabels.ts）。
        p("rounding_allowed_endings", "凑整允许尾数");
        // 第十八批 AW 段第 339 条 339-R1 通票凑整允许误差上下限（BSM:754；同前端 fieldLabels.ts）。
        p("rounding_tolerance_min_cent", "凑整允许误差下限");
        p("rounding_tolerance_max_cent", "凑整允许误差上限");
        // 第十八批 DH 段第 395 条 E1-GC-R5 赠送权益预估成本按票计整额上下限（追-136；同前端 fieldLabels.ts）。
        p("ticket_gift_amount_min_cent", "赠送整额下限");
        p("ticket_gift_amount_max_cent", "赠送整额上限");
        // 第十八批 AW 段第 299 条 299-R1 票种售卖设置（ENUM:30；同前端 fieldLabels.ts）。
        p("sale_starts_at", "开售时间");
        p("sale_ends_at", "停售时间");
        p("sale_paused", "暂停售卖");
        // 第十八批 DL 段 JDL-24 单一酒吧门票定价范围（GET /api/v1/ticketing/pricing-scope；同前端 fieldLabels.ts）。
        p("all_bars", "可给全部酒吧定价");
        p("bar_ids", "可定价的酒吧");
        p("projects", "项目"); // 第十八批 EN 段 581-R1 建票可选的综合体
        // 第十八批 DU 段第 517 条（JDU-06）主体利润成本项：跨月退票改计到本期的门票综合服务费原锁定费部分（同前端 fieldLabels.ts cost_type）。
        p("expense_ticket_service_fee_refund_adjust", "费用·门票综合服务费退票调整（单店门票）");
        // 第十八批 DU 段第 513 条（JDU-19）主体利润成本项：渠道晚到的单落进已过账月份、改计到本期的门票综合服务费（同前端 fieldLabels.ts cost_type）。
        p("expense_ticket_service_fee_late_arrival", "费用·门票综合服务费渠道晚到补收（单店门票）");
        // 第 888 条 AI 预填批次（/api/v1/ai-prefill；同前端 fieldLabels.ts）。
        p("ai_enabled", "本机 AI 可用");
        p("can_start", "可以发起");
        p("cannot_start_reason", "不能发起的原因");
        p("target", "对象");
        p("owner_name", "发起人");
        p("fields", "填写项");
        p("row_key", "行号");
        p("suggested", "建议值");
        p("suggest_status", "取建议情况");
        p("notice", "提醒");
        p("unchanged", "与现有相同");
        p("required", "必填");
        p("revision", "确认次数");
        p("item_keys", "勾选的条目");
        p("new_items", "新条目");
        p("row_keys", "提交成功的行");
        p("retry_missing", "没有建议的再试一次");
        p("batch", "批次");
        p("read_only", "只读");
        p("result_id", "结果记录");
        p("rows", "行");
        p("confirmed_at", "确认时间");
        p("options", "下拉选项");
        p("field_key", "字段");
        p("choices", "可选值");
        p("value", "取值");
        p("missing_count", "没取到建议的条数");
        p("input", "整批输入");
        p("optional", "候选");
        p("position_name", "岗位或角色名称");
        p("duties", "职责说明");
        p("party_text", "写着公司和店的句子");
        p("date_text", "写着日期的句子");
        p("checked", "勾选");
    }

    /** 字段键（snake 或 camel）→ 中文业务名；认不出返回 null。 */
    public static String label(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        String normalized = CAMEL_BOUNDARY.matcher(key).replaceAll("$1_$2").toLowerCase(Locale.ROOT);
        String label = LABELS.get(normalized);
        // 明细项校验会把同义键拼成 `product_id/productId` 传进来，取第一个别名查即可。
        if (label == null && normalized.indexOf('/') > 0) {
            label = LABELS.get(normalized.substring(0, normalized.indexOf('/')));
        }
        return label;
    }

    /** 单条报错消息 → 中文；已是中文或无法识别的照旧返回，纯英文识别不出的走中文兜底。 */
    public static String translate(String message) {
        if (message == null || message.isBlank()) {
            return message;
        }
        Matcher required = REQUIRED_OR_INVALID.matcher(message);
        if (required.matches()) {
            String whole = WHOLE_MESSAGES.get(required.group(1));
            if (whole != null) {
                return whole;
            }
            String label = label(required.group(1));
            return label == null
                    ? FALLBACK
                    : label + ("required".equals(required.group(2)) ? "未填写" : "格式不正确");
        }
        Matcher prefixed = KEY_PREFIXED.matcher(message);
        if (prefixed.matches()) {
            String label = label(prefixed.group(1));
            if (label != null) {
                String rest = prefixed.group(2);
                // 「quantity 必须大于 0」→「数量必须大于 0」：中文正文前的分隔空格去掉，标点原样保留。
                return label + (rest.startsWith(" ") ? rest.substring(1) : rest);
            }
        }
        // 已含中文 → 是业务话术，原样透传；纯英文 → 无法安全翻译，走中文兜底（绝不外泄英文）。
        return CJK.matcher(message).find() ? message : FALLBACK;
    }

    /** Bean 校验的字段错误（字段名 + 英文默认文案）→ 中文。 */
    public static String beanFieldError(String field, String defaultMessage) {
        String label = label(field);
        if (label == null) {
            return FALLBACK;
        }
        String reason = defaultMessage == null ? "" : defaultMessage;
        for (Map.Entry<Pattern, String> entry : BEAN_REASONS.entrySet()) {
            if (entry.getKey().matcher(reason).find()) {
                return label + entry.getValue();
            }
        }
        return label + "格式不正确";
    }
}
