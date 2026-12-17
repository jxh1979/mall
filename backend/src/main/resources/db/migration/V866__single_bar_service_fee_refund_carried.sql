-- 文件版本：V0.01
-- V866：第十八批 DU 段第 517 条 517-R1（BSM:755「跨月退款仍重算原计费月，在当前账期生成关联原计费月的调整，不改变当前计费月的封顶额度」；BSM:1761
--   「已封账历史账单不回改，跨月退款和调整在当期生成冲正」；附一类比追-124「算退票当月；现在退票改回原月的旧毛病登记」；18DU 控制席判定第 517 条）：
--   整张退票、退款成功时刻所属该酒吧营业月不是计费月的（不论原月过没过账），原锁定费那部分（不含追溯；追溯部分照旧记 carried_cent）改计到
--   accounting_period 那个月，分红、主体收入与利润在那个月单列退票调整，原月数不动。
--   研发期没有存量（DEC-R6-28 / UD-07），不回填。写成可重入（照 V859）。
-- 同一迁移另含第十八批 DU 段第 513 条 513-R1（18DU 控制席判定第 513 条第 3、4 点；JDU-18～JDU-20；BSM:521、BSM:805）：美团、抖音回流带客人付款时刻的单，
--   锁费率、计费月与通票分账方案都按那一刻（ticket_orders.customer_paid_at 改写列注释）；晚到的单落进已过账月份的，改计额记 late_carried_cent，
--   在 accounting_period 那个月单列「渠道晚到补收」，原月数不动（附一类比追-61、追-49、追-124）。
ALTER TABLE single_bar_service_fee_adjustments ADD COLUMN IF NOT EXISTS refund_carried_cent BIGINT NOT NULL DEFAULT 0;
COMMENT ON COLUMN single_bar_service_fee_adjustments.refund_carried_cent IS
    '整张退票，退票当月不是计费月时，原锁定费那部分（不含追溯）改计到 accounting_period 那个月；减少记负数（第 517 条，附一类比追-124、BSM:755）';
ALTER TABLE single_bar_service_fee_adjustments ADD COLUMN IF NOT EXISTS late_carried_cent BIGINT NOT NULL DEFAULT 0;
COMMENT ON COLUMN single_bar_service_fee_adjustments.late_carried_cent IS
    '渠道晚到的单按客人付款时刻落进已过账的计费月，月额增加的那部分改计到 accounting_period（收到那个月）（第 513 条，JDU-19）';
COMMENT ON COLUMN single_bar_service_fee_adjustments.retro_application_id IS
    '空＝退款行或渠道晚到行（refund_id 存 sbfl_…，第 513 条）；非空＝追溯行（refund_id 存调整编号 sbfr_…）';
COMMENT ON COLUMN ticket_orders.customer_paid_at IS
    '客人在第三方平台付款成功的时刻，由渠道回流报文给出，晚于系统收到的按收到存；空＝没有给，或不是第三方回流单。判追溯范围（第 395 条 追-71），并且锁通路费、佣金、门票综合服务费与通票池配置版本、单店票服务费计费月与通票分账方案都按这一刻（第 513 条，JDU-18；BSM:805『支付时间是这笔钱支付成功的时刻』）；不改 paid_at';
