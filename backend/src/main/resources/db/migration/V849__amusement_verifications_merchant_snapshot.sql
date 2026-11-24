-- 文件版本：V0.01
-- 第十八批 DA 段第 435 条：游乐核销记录记下核销当时项目的所属游乐商户。
-- 第十八批裁决 99②「只管改了以后新发生的核销和结算，之前的不动」：改正所属商户生效后，改前的核销仍归原商户账号看，新商户看不到；
-- 场次、巡检等其余记录仍跟项目现在的所属商户。落库时取 amusement_projects.merchant_id；不回填（UD-07）。

ALTER TABLE amusement_verifications ADD COLUMN IF NOT EXISTS merchant_id VARCHAR(64);

CREATE INDEX IF NOT EXISTS idx_amusement_verifications_merchant
    ON amusement_verifications (merchant_id);

COMMENT ON COLUMN amusement_verifications.merchant_id IS '核销当时游乐项目的所属游乐商户（落库时取 amusement_projects.merchant_id）；商户账号的核销记录按此列归属，项目改正所属商户后改前的核销仍归原商户（第十八批裁决 99②）';
