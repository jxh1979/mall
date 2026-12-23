-- 文件版本：V0.01
-- 第 1091 条：没处填上限和下限的参数补上下限列（BSM:521「写明取值的上限与下限…未填写上下限的参数不得上线」；规矩 112）。
-- 已有的行都留空：出厂版本不带上下限，由上线流程提示补填。上下限一律同填同空。

-- 1091-R8 卡座提成费率（BSM:1071、ENUM:108）
ALTER TABLE bar_commission_rate_configs ADD COLUMN min_rate_bp INTEGER, ADD COLUMN max_rate_bp INTEGER;
ALTER TABLE bar_commission_rate_configs ADD CONSTRAINT chk_bcrc_rate_bounds CHECK (
    num_nulls(min_rate_bp, max_rate_bp) = 2
    OR (num_nulls(min_rate_bp, max_rate_bp) = 0
        AND 0 <= min_rate_bp AND min_rate_bp <= rate_bp AND rate_bp <= max_rate_bp AND max_rate_bp <= 10000));
COMMENT ON COLUMN bar_commission_rate_configs.min_rate_bp IS '提成率下限，万分比；空＝还没填';
COMMENT ON COLUMN bar_commission_rate_configs.max_rate_bp IS '提成率上限，万分比；空＝还没填';

-- 1091-R9 线索未跟进、合同续约提醒天数（PGM:502、BSM:1598）；其他键不要求
ALTER TABLE notification_windows ADD COLUMN min_days INTEGER, ADD COLUMN max_days INTEGER;
ALTER TABLE notification_windows ADD CONSTRAINT chk_notif_window_bounds CHECK (
    num_nulls(min_days, max_days) = 2
    OR (num_nulls(min_days, max_days) = 0 AND 1 <= min_days AND min_days <= days AND days <= max_days));
COMMENT ON COLUMN notification_windows.min_days IS '天数下限；空＝还没填';
COMMENT ON COLUMN notification_windows.max_days IS '天数上限；空＝还没填';

-- 1091-R9 经营指标异常提醒灵敏度（BSM:1834）：一对上下限同时管可疑线和高风险线
ALTER TABLE analytics_anomaly_config ADD COLUMN min_pct NUMERIC(6, 4), ADD COLUMN max_pct NUMERIC(6, 4);
ALTER TABLE analytics_anomaly_config ADD CONSTRAINT chk_anomaly_pct_bounds CHECK (
    num_nulls(min_pct, max_pct) = 2
    OR (num_nulls(min_pct, max_pct) = 0 AND 0 < min_pct AND min_pct <= surge_pct AND high_pct <= max_pct));
COMMENT ON COLUMN analytics_anomaly_config.min_pct IS '灵敏度下限，0.5＝50%；空＝还没填';
COMMENT ON COLUMN analytics_anomaly_config.max_pct IS '灵敏度上限，0.8＝80%；空＝还没填';

-- 1091-R10 订台定金数额、免费取消时限（BSM:1063）
ALTER TABLE bar_deposit_rules
    ADD COLUMN min_deposit_value BIGINT, ADD COLUMN max_deposit_value BIGINT,
    ADD COLUMN min_cancel_free_minutes INTEGER, ADD COLUMN max_cancel_free_minutes INTEGER;
ALTER TABLE bar_deposit_rules ADD CONSTRAINT chk_bar_deposit_value_bounds CHECK (
    num_nulls(min_deposit_value, max_deposit_value) = 2
    OR (num_nulls(min_deposit_value, max_deposit_value) = 0 AND 0 <= min_deposit_value
        AND COALESCE(CASE mode WHEN 'fixed' THEN fixed_amount_cent ELSE ratio_bps END, 0)
            BETWEEN min_deposit_value AND max_deposit_value));
ALTER TABLE bar_deposit_rules ADD CONSTRAINT chk_bar_deposit_free_minutes_bounds CHECK (
    num_nulls(min_cancel_free_minutes, max_cancel_free_minutes) = 2
    OR (num_nulls(min_cancel_free_minutes, max_cancel_free_minutes) = 0 AND 0 <= min_cancel_free_minutes
        AND cancel_free_before_minutes BETWEEN min_cancel_free_minutes AND max_cancel_free_minutes));
COMMENT ON COLUMN bar_deposit_rules.min_deposit_value IS '定金下限：固定额按分，按低消比例按万分比，跟着 mode 走；空＝还没填';
COMMENT ON COLUMN bar_deposit_rules.max_deposit_value IS '定金上限：单位同下限；空＝还没填';
COMMENT ON COLUMN bar_deposit_rules.min_cancel_free_minutes IS '免费取消时限下限，分钟；空＝还没填';
COMMENT ON COLUMN bar_deposit_rules.max_cancel_free_minutes IS '免费取消时限上限，分钟；空＝还没填';

-- 1091-R11 能耗异常阈值（PGM:834），跟核实期限同一份、同一道审批；这张表批准后不可改写，新列自动受保护
ALTER TABLE energy_review_settings ADD COLUMN anomaly_thresholds JSONB;
ALTER TABLE energy_review_settings ADD CONSTRAINT chk_energy_review_anomaly_thresholds CHECK (
    anomaly_thresholds IS NULL
    OR (anomaly_thresholds ?& ARRAY['electricity','water','gas','heat_cold']
        AND NOT jsonb_path_exists(anomaly_thresholds,
            '$.* ? (!(@.min_pct >= 0 && @.min_pct <= @.surge_pct && @.min_pct <= @.drop_pct && @.surge_pct <= @.max_pct && @.drop_pct <= @.max_pct))')));
COMMENT ON COLUMN energy_review_settings.anomaly_thresholds IS
    '四类表计各一组 {"surge_pct","drop_pct","min_pct","max_pct"}，数为百分比（50＝50%），一对上下限同时管突增和突降；空＝这一份没带阈值';
