-- 文件版本：V0.01
-- 第十八批 DX 段第 628 条：商户档案指定老板账号，酒吧优先使用当日生效方案的主理人。
ALTER TABLE merchants ADD COLUMN IF NOT EXISTS owner_user_id VARCHAR(64) REFERENCES access_users(id);

-- 第 629 条：发起时确认的票种所属酒吧只由业务入口写入，待审期间不允许通过转交改变所属域。
ALTER TABLE supervisor_review_decisions ADD COLUMN ticket_review_bar_id VARCHAR(64);
