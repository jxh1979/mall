-- 文件版本：V0.01
-- 第 1216 条（BSM:1021「经第三方团购券核销或第三方预订到店的，按回流渠道自动记（美团点评、抖音等）」「四类来源的名称和判定规则固定」；规矩 120）：开台客人来源加第四类回流渠道。
ALTER TABLE bar_table_sessions DROP CONSTRAINT chk_bar_table_sessions_guest_source;
ALTER TABLE bar_table_sessions ADD CONSTRAINT chk_bar_table_sessions_guest_source
    CHECK (guest_source IN ('platform_own', 'channel_reflow', 'marketing', 'walk_in'));
COMMENT ON COLUMN bar_table_sessions.guest_source IS '客人来源：platform_own 平台自有渠道（客人自助订台，或没订台、本营业日已核销的门票是客人在 App／小程序买的）、channel_reflow 回流渠道（没订台、本营业日已核销的门票是在美团点评、抖音等第三方渠道买的）、marketing 营销带客（有销售归属，与 sales_staff_id 成对）、walk_in 自来客（以上都不命中、未补选销售）';
