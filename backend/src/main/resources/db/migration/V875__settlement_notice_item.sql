-- 文件版本：V0.01
-- 第 798、799 条：这一行并进了哪条汇总出账短信（该条短信的代表单据）。空表示还没汇总过，或钱路按逐笔通知。
ALTER TABLE internal_payable_schedules ADD COLUMN notice_item_id VARCHAR(128) REFERENCES ar_ap_items(id);
