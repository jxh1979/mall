-- 文件版本：V0.01
-- 第 847 条：过账与每日出账按「商户＋账期」取最早一行的出账日，不再逐行翻该店全部历史。
CREATE INDEX idx_ips_counterparty_period ON internal_payable_schedules (counterparty_id, billing_period_start, created_at);
