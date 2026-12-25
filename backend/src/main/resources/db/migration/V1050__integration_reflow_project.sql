-- 文件版本：V0.01
-- 第 1211 条 1211-R1（ENUM:257「营业额＝该商户当期在本综合体内含税实收成交总额」；PGM:413「所有基础对象都要带“综合体项目归属”」）：第三方回流单与门店映射记下属于
-- 哪个综合体。定不出的留空，同商户归属的口径（V334）；改映射只影响以后回流或重跑的单。研发阶段无存量（UD-07），不回填。
ALTER TABLE integration_channel_store_map ADD COLUMN project_id VARCHAR(64) REFERENCES projects(id);
ALTER TABLE integration_order_syncs ADD COLUMN project_id VARCHAR(64) REFERENCES projects(id);

COMMENT ON COLUMN integration_channel_store_map.project_id IS '这家渠道门店所在的综合体';
COMMENT ON COLUMN integration_order_syncs.project_id IS '这笔回流的店所在的综合体；定不出归属的为空';
