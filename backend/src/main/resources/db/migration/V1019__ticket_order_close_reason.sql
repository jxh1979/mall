-- 文件版本：V0.01
-- 第 1145 条 1145-R1（ENUM:40「已取消（客人或商户主动撤单）、已关闭（超过支付时限系统自动关闭，无人工干预）」）：两种都是 cancelled，另记是不是超时关的。
ALTER TABLE ticket_orders ADD COLUMN close_reason VARCHAR(16) CHECK (close_reason = 'timeout');
COMMENT ON COLUMN ticket_orders.close_reason IS '超过支付时限系统自动关闭时写 timeout，其余为空';
