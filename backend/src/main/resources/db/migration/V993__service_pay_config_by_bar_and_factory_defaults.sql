-- 文件版本：V0.01
-- 第 1085 条 1085-R1：公司收款码由全平台一份改为每家酒吧一份（BSM:1130「客人扫公司统一收款码付款，钱直接进公司账户（即该服务发生地所属酒吧商户的账户），财务可对账」）；原来那行不迁移。
-- 第 1059 条 1059-R2、1059-R3：综合体营业日与待追回积分豁免线各落一条出厂版本（BSM:1683「出厂默认起点为上午 10:00、闭店为次日 07:00」；ENUM:75「出厂默认 100 积分及以下」），
-- 出厂版本不带上下限，上线流程照旧提示补填；人配的版本生效更晚，自然以人配的为准。

DELETE FROM service_pay_config;
ALTER TABLE service_pay_config RENAME COLUMN id TO bar_id;
ALTER TABLE service_pay_config ALTER COLUMN bar_id TYPE VARCHAR(64);
ALTER TABLE service_pay_config ADD CONSTRAINT fk_service_pay_config_bar FOREIGN KEY (bar_id) REFERENCES merchants (id);
COMMENT ON TABLE service_pay_config IS '公司收款码：每家酒吧一行，服务点单按单上的酒吧出示；没有行或内容为空＝还没填';
COMMENT ON COLUMN service_pay_config.bar_id IS '酒吧编号（merchants.id，业态为酒吧）';

ALTER TABLE amusement_business_day_configs
    ALTER COLUMN min_cutoff_hour DROP NOT NULL,
    ALTER COLUMN max_cutoff_hour DROP NOT NULL,
    ALTER COLUMN min_close_hour DROP NOT NULL,
    ALTER COLUMN max_close_hour DROP NOT NULL;
COMMENT ON COLUMN amusement_business_day_configs.min_cutoff_hour IS '起点下限；四项上下限只有出厂版本为空';

-- 以后新建的综合体由 JdbcPlatformRepository.saveProject 落同样一条。
INSERT INTO amusement_business_day_configs (id, project_id, version, zone_id, cutoff_hour, close_hour, effective_at, status, reason,
        created_by, created_at, decided_by, decided_at)
SELECT 'abd_factory_' || md5(p.id), p.id, 'V0.01', 'Asia/Shanghai', 10, 7, TIMESTAMPTZ '2000-01-02 00:00:00+08', 'approved',
       '出厂默认：上午 10:00 起、次日 07:00 闭店（BSM:1683）', 'system', TIMESTAMPTZ '2000-01-01 00:00:00+08', 'system', TIMESTAMPTZ '2000-01-01 00:00:00+08'
  FROM projects p
 WHERE NOT EXISTS (SELECT 1 FROM amusement_business_day_configs c WHERE c.project_id = p.id);

INSERT INTO ticket_reward_config_versions (id, kind, version, payload, effective_at, published_at, status, created_by, created_at, approved_at)
VALUES ('trc_recovery_waiver_factory', 'recovery_waiver', 'V0.01', '{"fixedValue": 100}', TIMESTAMPTZ '2000-01-02 00:00:00+08',
        TIMESTAMPTZ '2000-01-01 00:00:00+08', 'approved', 'system', TIMESTAMPTZ '2000-01-01 00:00:00+08', TIMESTAMPTZ '2000-01-01 00:00:00+08');
