-- 文件版本：V0.01
-- V863：第十八批 DS 段（队列第 11 段）组 A 第 697、698、710 条（一个文件，写成可重入，照 V859）。
-- ① 697-R1 dividend_tax_rate_versions 加舍入方式 rounding_mode（闭集 HALF_UP 四舍五入、DOWN 直接舍去、UP 见分进一，精度到分），可空、不预填任何行
--    （含出厂版本 dtrv_factory）。依据：DEC-R8-92「不得把本场景硬编码为统一向下截断，也不得以无条件 HALF_UP 替代」；第 697 条「舍入方式不写死，随分红
--    代扣税率版本由财务按扣缴端口径填写，经三审加最高确认」；分红 PRD「当前官方证据未明确本场景具体取整方式时，不得……反向推定」。出单当日已生效版本
--    没填舍入方式的，分红月度预览与正式单都不出（DividendService.runCompute），须财务另报带舍入方式的新版本。出厂税率 20% 是 BSM:1777 明写的默认，保留。
-- ② 710 送审未批的版本可由提交人本人或最高权限撤回（规矩 48）：chk_dtrv_status、chk_stc_status 加 withdrawn。
-- ③ 698-R1 主体税率出厂种子（V223 预填、V326 一次转正，未经财务、税务、法务三审与最高确认；ENUM:201「所有税费规则和税费调整均须经过财务审核、税务审核、
--    法务审核，再由顶层平台公司的老板最终确认后生效」）停用：status 置 inactive 并写明原因，review_id 为空即出厂停用（列表显示已停用）。演出票不计文化事业
--    建设费 stc_show_cf 保留（ENUM:201「演出票默认不计文化事业建设费（属文化服务）」）。用 UPDATE 不 DELETE（DEC-R6-28、UD-07）。
-- ④ 698-R2 settlement_invoice_items 增值税率、系统计算税额、文化事业建设费费率、系统计算文建费四列改可空：为空＝该税种没有已生效税率版本（税率未配置），
--    与 0% 税率、不计文建费区分（照 V858 先例）。
ALTER TABLE dividend_tax_rate_versions ADD COLUMN IF NOT EXISTS rounding_mode VARCHAR(16);
ALTER TABLE dividend_tax_rate_versions DROP CONSTRAINT IF EXISTS chk_dtrv_rounding;
ALTER TABLE dividend_tax_rate_versions ADD CONSTRAINT chk_dtrv_rounding CHECK (rounding_mode IN ('HALF_UP', 'DOWN', 'UP'));
COMMENT ON COLUMN dividend_tax_rate_versions.rounding_mode IS
    '分红代扣个税舍入方式（精度到分）：HALF_UP 四舍五入、DOWN 直接舍去、UP 见分进一；为空（出厂版本）不出分红单，须另报版本（第 697 条、DEC-R8-92）';
ALTER TABLE dividend_tax_rate_versions DROP CONSTRAINT IF EXISTS chk_dtrv_status;
ALTER TABLE dividend_tax_rate_versions ADD CONSTRAINT chk_dtrv_status CHECK (status IN ('pending_review', 'approved', 'rejected', 'withdrawn'));

ALTER TABLE settlement_tax_configs DROP CONSTRAINT IF EXISTS chk_stc_status;
ALTER TABLE settlement_tax_configs ADD CONSTRAINT chk_stc_status CHECK (status IN ('active', 'inactive', 'withdrawn'));
UPDATE settlement_tax_configs SET status = 'inactive', reason = '出厂预填未经财务、税务、法务三审与最高确认，按第 698 条停用', updated_at = now()
 WHERE id IN ('stc_ticket_vat', 'stc_ticket_cf', 'stc_spvsvc_vat', 'stc_nonstd_vat', 'stc_nonstd_cf', 'stc_catering_vat', 'stc_game_vat',
              'stc_game_cf', 'stc_show_vat', 'stc_rent_vat')
   AND review_id IS NULL AND status = 'active';

ALTER TABLE settlement_invoice_items ALTER COLUMN vat_rate_bps DROP NOT NULL;
ALTER TABLE settlement_invoice_items ALTER COLUMN vat_amount_cent DROP NOT NULL;
ALTER TABLE settlement_invoice_items ALTER COLUMN cultural_fee_rate_bps DROP NOT NULL;
ALTER TABLE settlement_invoice_items ALTER COLUMN cultural_fee_cent DROP NOT NULL;
COMMENT ON COLUMN settlement_invoice_items.vat_rate_bps IS
    '增值税率快照（万分比）；为空＝开票主体该收入类型没有已生效增值税率版本（税率未配置），没有这笔费用为 0（第 698 条）';
COMMENT ON COLUMN settlement_invoice_items.vat_amount_cent IS
    '系统计算税额＝含税额×率÷(10000＋率)，按所用税率版本的舍入方式到分；为空＝税率未配置；不是发票税额，以开票平台结果为准（PGM:302、BSM:1761）';
COMMENT ON COLUMN settlement_invoice_items.cultural_fee_rate_bps IS
    '文化事业建设费费率快照（万分比）；为空＝没有已生效文建费版本（税率未配置），没有这笔费用为 0（第 698 条）';
COMMENT ON COLUMN settlement_invoice_items.cultural_fee_cent IS
    '系统计算文化事业建设费＝含税额×率÷10000，按所用版本的舍入方式到分；为空＝税率未配置；不是发票税额，以开票平台结果为准（PGM:302、BSM:1761）';
