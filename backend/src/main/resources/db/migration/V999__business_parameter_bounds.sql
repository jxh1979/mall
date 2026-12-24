-- 文件版本：V0.01
-- 第 1100 条 1100-R1：影响钱和业务判断的参数补上下限列（BSM:521「写明取值的上限与下限…未填写上下限的参数不得上线」；规矩 112）。
-- 已有的行和出厂行都留空，由上线流程提示补填。上下限一律同填同空；停用的行两列可以都空。

-- 物业费单价
ALTER TABLE property_fee_rates ADD COLUMN min_rate_per_square_meter_cent BIGINT, ADD COLUMN max_rate_per_square_meter_cent BIGINT;
ALTER TABLE property_fee_rates ADD CONSTRAINT chk_pfr_rate_bounds CHECK (
    num_nulls(min_rate_per_square_meter_cent, max_rate_per_square_meter_cent) = 2
    OR (num_nulls(min_rate_per_square_meter_cent, max_rate_per_square_meter_cent) = 0
        AND 0 <= min_rate_per_square_meter_cent AND rate_per_square_meter_cent BETWEEN min_rate_per_square_meter_cent AND max_rate_per_square_meter_cent));
COMMENT ON COLUMN property_fee_rates.min_rate_per_square_meter_cent IS '物业费单价下限，分每平方米每月；空＝还没填';
COMMENT ON COLUMN property_fee_rates.max_rate_per_square_meter_cent IS '物业费单价上限，分每平方米每月；空＝还没填';

-- 各公司税率；「没有这笔费用」的行两列必须为空
ALTER TABLE settlement_tax_configs ADD COLUMN min_rate_bps INTEGER, ADD COLUMN max_rate_bps INTEGER;
ALTER TABLE settlement_tax_configs ADD CONSTRAINT chk_stc_rate_bounds CHECK (
    num_nulls(min_rate_bps, max_rate_bps) = 2
    OR (num_nulls(min_rate_bps, max_rate_bps) = 0
        AND applicable AND 0 <= min_rate_bps AND rate_bps BETWEEN min_rate_bps AND max_rate_bps AND max_rate_bps <= 10000));
COMMENT ON COLUMN settlement_tax_configs.min_rate_bps IS '税率下限，万分比；空＝还没填';
COMMENT ON COLUMN settlement_tax_configs.max_rate_bps IS '税率上限，万分比；空＝还没填';

-- 通路费、销售渠道费；「通路费和指明渠道的下限要大于 0」由服务层判（BSM:749）
ALTER TABLE channel_fee_configs ADD COLUMN min_fee_value BIGINT, ADD COLUMN max_fee_value BIGINT;
ALTER TABLE channel_fee_configs ADD CONSTRAINT chk_cfc_fee_bounds CHECK (
    num_nulls(min_fee_value, max_fee_value) = 2
    OR (num_nulls(min_fee_value, max_fee_value) = 0
        AND 0 <= min_fee_value AND COALESCE(fixed_amount_cent, fee_bps) BETWEEN min_fee_value AND max_fee_value AND (fixed_amount_cent IS NOT NULL OR max_fee_value <= 10000)));
COMMENT ON COLUMN channel_fee_configs.min_fee_value IS '费用下限，按比例收是万分比、按每张票固定额收是分；空＝还没填';
COMMENT ON COLUMN channel_fee_configs.max_fee_value IS '费用上限，按比例收是万分比、按每张票固定额收是分；空＝还没填';

-- 门票综合服务费
ALTER TABLE comprehensive_service_fee_configs ADD COLUMN min_fee_value BIGINT, ADD COLUMN max_fee_value BIGINT;
ALTER TABLE comprehensive_service_fee_configs ADD CONSTRAINT chk_csfc_fee_bounds CHECK (
    num_nulls(min_fee_value, max_fee_value) = 2
    OR (num_nulls(min_fee_value, max_fee_value) = 0
        AND 0 <= min_fee_value AND COALESCE(fixed_amount_cent, fee_bps) BETWEEN min_fee_value AND max_fee_value AND (fixed_amount_cent IS NOT NULL OR max_fee_value <= 10000)));
COMMENT ON COLUMN comprehensive_service_fee_configs.min_fee_value IS '费用下限，按比例收是万分比、按固定额收是分；空＝还没填';
COMMENT ON COLUMN comprehensive_service_fee_configs.max_fee_value IS '费用上限，按比例收是万分比、按固定额收是分；空＝还没填';

-- 退款额度
ALTER TABLE refund_authority_limits ADD COLUMN min_limit_amount_cent BIGINT, ADD COLUMN max_limit_amount_cent BIGINT;
ALTER TABLE refund_authority_limits ADD CONSTRAINT chk_refund_authority_limit_bounds CHECK (
    num_nulls(min_limit_amount_cent, max_limit_amount_cent) = 2
    OR (num_nulls(min_limit_amount_cent, max_limit_amount_cent) = 0
        AND 0 <= min_limit_amount_cent AND limit_amount_cent BETWEEN min_limit_amount_cent AND max_limit_amount_cent));
COMMENT ON COLUMN refund_authority_limits.min_limit_amount_cent IS '退款额度下限，分；空＝还没填';
COMMENT ON COLUMN refund_authority_limits.max_limit_amount_cent IS '退款额度上限，分；空＝还没填';

-- 会员等级：升级门槛、积分倍率各一对
ALTER TABLE customer_member_levels
    ADD COLUMN min_upgrade_threshold BIGINT, ADD COLUMN max_upgrade_threshold BIGINT,
    ADD COLUMN min_point_multiplier_basis_points INTEGER, ADD COLUMN max_point_multiplier_basis_points INTEGER;
ALTER TABLE customer_member_levels ADD CONSTRAINT chk_cml_threshold_bounds CHECK (
    num_nulls(min_upgrade_threshold, max_upgrade_threshold) = 2
    OR (num_nulls(min_upgrade_threshold, max_upgrade_threshold) = 0
        AND 0 <= min_upgrade_threshold AND upgrade_threshold BETWEEN min_upgrade_threshold AND max_upgrade_threshold));
COMMENT ON COLUMN customer_member_levels.min_upgrade_threshold IS '升级门槛下限，成长值；空＝还没填';
COMMENT ON COLUMN customer_member_levels.max_upgrade_threshold IS '升级门槛上限，成长值；空＝还没填';
ALTER TABLE customer_member_levels ADD CONSTRAINT chk_cml_multiplier_bounds CHECK (
    num_nulls(min_point_multiplier_basis_points, max_point_multiplier_basis_points) = 2
    OR (num_nulls(min_point_multiplier_basis_points, max_point_multiplier_basis_points) = 0
        AND 1 <= min_point_multiplier_basis_points AND point_multiplier_basis_points BETWEEN min_point_multiplier_basis_points AND max_point_multiplier_basis_points));
COMMENT ON COLUMN customer_member_levels.min_point_multiplier_basis_points IS '积分倍率下限，万分比，10000＝1 倍；空＝还没填';
COMMENT ON COLUMN customer_member_levels.max_point_multiplier_basis_points IS '积分倍率上限，万分比，10000＝1 倍；空＝还没填';

-- 生日倍率；下限须大于 1 倍，同 chk_cbr_multiplier
ALTER TABLE customer_birthday_rules ADD COLUMN min_multiplier_basis_points INTEGER, ADD COLUMN max_multiplier_basis_points INTEGER;
ALTER TABLE customer_birthday_rules ADD CONSTRAINT chk_cbr_multiplier_bounds CHECK (
    num_nulls(min_multiplier_basis_points, max_multiplier_basis_points) = 2
    OR (num_nulls(min_multiplier_basis_points, max_multiplier_basis_points) = 0
        AND 10000 < min_multiplier_basis_points AND multiplier_basis_points BETWEEN min_multiplier_basis_points AND max_multiplier_basis_points));
COMMENT ON COLUMN customer_birthday_rules.min_multiplier_basis_points IS '生日倍率下限，万分比，10000＝1 倍；空＝还没填';
COMMENT ON COLUMN customer_birthday_rules.max_multiplier_basis_points IS '生日倍率上限，万分比，10000＝1 倍；空＝还没填';

-- 连续签到奖励
ALTER TABLE customer_check_in_tiers ADD COLUMN min_award_points BIGINT, ADD COLUMN max_award_points BIGINT;
ALTER TABLE customer_check_in_tiers ADD CONSTRAINT chk_ccit_award_bounds CHECK (
    num_nulls(min_award_points, max_award_points) = 2
    OR (num_nulls(min_award_points, max_award_points) = 0
        AND 0 <= min_award_points AND award_points BETWEEN min_award_points AND max_award_points));
COMMENT ON COLUMN customer_check_in_tiers.min_award_points IS '签到奖励下限，积分；空＝还没填';
COMMENT ON COLUMN customer_check_in_tiers.max_award_points IS '签到奖励上限，积分；空＝还没填';

-- 铺位到期提前天数
ALTER TABLE space_expiry_color_rules ADD COLUMN min_threshold_days INTEGER, ADD COLUMN max_threshold_days INTEGER;
ALTER TABLE space_expiry_color_rules ADD CONSTRAINT chk_secr_threshold_bounds CHECK (
    num_nulls(min_threshold_days, max_threshold_days) = 2
    OR (num_nulls(min_threshold_days, max_threshold_days) = 0
        AND 1 <= min_threshold_days AND threshold_days BETWEEN min_threshold_days AND max_threshold_days));
COMMENT ON COLUMN space_expiry_color_rules.min_threshold_days IS '提前天数下限，天；空＝还没填';
COMMENT ON COLUMN space_expiry_color_rules.max_threshold_days IS '提前天数上限，天；空＝还没填';

-- 商户服务工单处理时限
ALTER TABLE merchant_service_work_order_policies ADD COLUMN min_handle_minutes INTEGER, ADD COLUMN max_handle_minutes INTEGER;
ALTER TABLE merchant_service_work_order_policies ADD CONSTRAINT chk_mswop_handle_bounds CHECK (
    num_nulls(min_handle_minutes, max_handle_minutes) = 2
    OR (num_nulls(min_handle_minutes, max_handle_minutes) = 0
        AND 1 <= min_handle_minutes AND handle_minutes BETWEEN min_handle_minutes AND max_handle_minutes));
COMMENT ON COLUMN merchant_service_work_order_policies.min_handle_minutes IS '处理时限下限，分钟；空＝还没填';
COMMENT ON COLUMN merchant_service_work_order_policies.max_handle_minutes IS '处理时限上限，分钟；空＝还没填';

-- 设施工单响应、处理时限各一对
ALTER TABLE facility_work_order_policy
    ADD COLUMN min_response_minutes INTEGER, ADD COLUMN max_response_minutes INTEGER,
    ADD COLUMN min_handle_minutes INTEGER, ADD COLUMN max_handle_minutes INTEGER;
ALTER TABLE facility_work_order_policy ADD CONSTRAINT chk_fwop_response_bounds CHECK (
    num_nulls(min_response_minutes, max_response_minutes) = 2
    OR (num_nulls(min_response_minutes, max_response_minutes) = 0
        AND 1 <= min_response_minutes AND response_minutes BETWEEN min_response_minutes AND max_response_minutes));
COMMENT ON COLUMN facility_work_order_policy.min_response_minutes IS '响应时限下限，分钟；空＝还没填';
COMMENT ON COLUMN facility_work_order_policy.max_response_minutes IS '响应时限上限，分钟；空＝还没填';
ALTER TABLE facility_work_order_policy ADD CONSTRAINT chk_fwop_handle_bounds CHECK (
    num_nulls(min_handle_minutes, max_handle_minutes) = 2
    OR (num_nulls(min_handle_minutes, max_handle_minutes) = 0
        AND 1 <= min_handle_minutes AND handle_minutes BETWEEN min_handle_minutes AND max_handle_minutes));
COMMENT ON COLUMN facility_work_order_policy.min_handle_minutes IS '处理时限下限，分钟；空＝还没填';
COMMENT ON COLUMN facility_work_order_policy.max_handle_minutes IS '处理时限上限，分钟；空＝还没填';

-- 设备告警响应时限
ALTER TABLE facility_alarm_response_policies ADD COLUMN min_response_minutes INTEGER, ADD COLUMN max_response_minutes INTEGER;
ALTER TABLE facility_alarm_response_policies ADD CONSTRAINT chk_farp_response_bounds CHECK (
    num_nulls(min_response_minutes, max_response_minutes) = 2
    OR (num_nulls(min_response_minutes, max_response_minutes) = 0
        AND 1 <= min_response_minutes AND response_minutes BETWEEN min_response_minutes AND max_response_minutes));
COMMENT ON COLUMN facility_alarm_response_policies.min_response_minutes IS '响应时限下限，分钟；空＝还没填';
COMMENT ON COLUMN facility_alarm_response_policies.max_response_minutes IS '响应时限上限，分钟；空＝还没填';

-- 新人票、学生票、多人票的派生价：一对管平日、周末、节假日三个价，加减金额可以是负数，在不在界内由服务层逐价比
ALTER TABLE ticket_price_rules ADD COLUMN min_value NUMERIC(18, 2), ADD COLUMN max_value NUMERIC(18, 2);
ALTER TABLE ticket_price_rules ADD CONSTRAINT chk_tpr_value_bounds CHECK (
    num_nulls(min_value, max_value) = 2
    OR (num_nulls(min_value, max_value) = 0
        AND min_value <= max_value));
COMMENT ON COLUMN ticket_price_rules.min_value IS '派生价下限，打折是百分数，固定价、按金额加减是分；空＝还没填';
COMMENT ON COLUMN ticket_price_rules.max_value IS '派生价上限，打折是百分数，固定价、按金额加减是分；空＝还没填';
