-- 第十八批 DH 段第 395 条 E1-GC-R6 一（追-136、追-134）：赠送权益预估成本追溯。只加不改，无存量回填（UD-07）。
-- ① 按票计的整额补下限、上限（追-136「补上下限」；BSM:521「还必须写明取值的上限与下限，超出该区间的配置一律拒绝生效，未填写上下限的参数不得上线」）：
--    两列同空或同填；同填时只许按票计，且 0 ≤ 下限 ≤ 整额 ≤ 上限。出厂行与按件计两列为空。
ALTER TABLE pass_gift_cost_configs ADD COLUMN IF NOT EXISTS ticket_gift_amount_min_cent BIGINT;
ALTER TABLE pass_gift_cost_configs ADD COLUMN IF NOT EXISTS ticket_gift_amount_max_cent BIGINT;
ALTER TABLE pass_gift_cost_configs DROP CONSTRAINT IF EXISTS chk_pgc_bounds;
ALTER TABLE pass_gift_cost_configs ADD CONSTRAINT chk_pgc_bounds CHECK (
    (ticket_gift_amount_min_cent IS NULL) = (ticket_gift_amount_max_cent IS NULL)
    AND (ticket_gift_amount_min_cent IS NULL
         OR (prededuct_mode = 'by_ticket_amount' AND 0 <= ticket_gift_amount_min_cent
             AND ticket_gift_amount_min_cent <= ticket_gift_amount_cent AND ticket_gift_amount_cent <= ticket_gift_amount_max_cent)));
COMMENT ON COLUMN pass_gift_cost_configs.ticket_gift_amount_min_cent IS
    '按票计赠送整额下限（分）；追-136；BSM:521 未填写上下限的参数不得上线；做法同凑整允许误差的数值＋下限＋上限同填';
COMMENT ON COLUMN pass_gift_cost_configs.ticket_gift_amount_max_cent IS
    '按票计赠送整额上限（分）；追-136；BSM:521 未填写上下限的参数不得上线；做法同凑整允许误差的数值＋下限＋上限同填';

-- ② 预扣实付表的追溯调整行（追-134「执行当月补一笔调整」；2026-12-02 SP-Q2「同一张实付表执行当月记一笔……实付调整，预扣不动」）：
--    空＝平时月结行；非空＝该追溯申请在执行当月记的一笔（按规则分行），平时重跑比对与赠付差额列不含它。追加型触发器与授权不变。
ALTER TABLE pass_gift_cost_variance_ledger ADD COLUMN IF NOT EXISTS retro_application_id VARCHAR(48);
COMMENT ON COLUMN pass_gift_cost_variance_ledger.retro_application_id IS
    '空＝平时月结行；非空＝该追溯申请在执行当月补记的预扣差额或内部结算价追溯实付调整（追-134；SP-Q2），不进平时重跑比对与赠付差额列';
