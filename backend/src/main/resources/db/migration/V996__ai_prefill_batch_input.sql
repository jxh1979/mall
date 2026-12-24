-- 文件版本：V0.01
-- 第 888 条 888-R9：预填批次加「整批输入」——岗位名称与职责、合同文字里挑出来的句子，整批共用、每次送模型都要带上。
-- PGM 第 899 行「谁发起、谁审批、结果是什么，都要能查到」：随批次留着、不清；PGM 第 686 行：只存隐去个人信息后的。
-- 应用账号已有整表的查、增、改授权（V986），不另加。

ALTER TABLE ai_prefill_batches ADD COLUMN IF NOT EXISTS input JSONB;

COMMENT ON COLUMN ai_prefill_batches.input IS '整批输入（可空）：整批共用的文字，已隐去个人信息；新建批次时写入，之后不改';
COMMENT ON COLUMN ai_prefill_batches.scene IS '场景：内部结算价 internal_price、权限勾选 permission_codes、酒吧商品 bar_product、库存物料 stock_item、合同起草 contract_draft、证照录入 expiry_item';
COMMENT ON COLUMN ai_prefill_batches.target_key IS '对象键：内部结算价 merchant:商户编号 或 entity:经营主体编号；权限勾选 template:模板编号、template:new、role:new；酒吧商品 bar:酒吧编号；库存物料、合同起草、证照录入固定 new';
COMMENT ON COLUMN ai_prefill_batches.merchant_id IS '所属商户；权限勾选、合同起草、平台自有物料、平台人员录证照的为空';
