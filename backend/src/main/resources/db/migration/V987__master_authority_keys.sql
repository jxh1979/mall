-- 文件版本：V0.01
-- 第十八批 ES 段第 750 条 750-R2：最高权限钥匙登记表、更换办理单、保管人预留信息与更新提醒参数。
-- 依据：PGM:868「当面验证通过、新钥匙启用时，旧钥匙才失效，旧U盘立即不能再用于密钥托管、破窗登录、留痕清理和逐笔放行」
--   「持有效旧钥匙插盘授权即可办理更换或移交」。有效钥匙以库里登记的为准，运行配置里的公钥只在首次启动时登记为第一把。
-- 研发阶段无存量、不回填（UD-07）；本迁移不插行。

CREATE TABLE master_authority_keys (
    id           VARCHAR(64)  PRIMARY KEY,
    public_key   VARCHAR(256) NOT NULL,
    fingerprint  VARCHAR(16)  NOT NULL UNIQUE,
    status       VARCHAR(16)  NOT NULL CHECK (status IN ('active', 'retired')),
    activated_at TIMESTAMPTZ  NOT NULL,
    retired_at   TIMESTAMPTZ,
    CONSTRAINT chk_master_authority_keys_retired CHECK ((status = 'active') = (retired_at IS NULL))
);
-- 全表至多一把有效钥匙。
CREATE UNIQUE INDEX uq_master_authority_keys_active ON master_authority_keys (status) WHERE status = 'active';
COMMENT ON TABLE master_authority_keys IS '最高权限钥匙登记表：只存 U 盘钥匙的公钥，全表至多一把有效，验签一律以有效那把为准（PGM:868）';
COMMENT ON COLUMN master_authority_keys.fingerprint IS '公钥指纹：SPKI DER 的 SHA-256 前 16 位十六进制';

CREATE TABLE master_key_changes (
    id                VARCHAR(64) PRIMARY KEY,
    change_type       VARCHAR(16) NOT NULL CHECK (change_type IN ('replace', 'handover', 'holder_update', 'recovery')),
    status            VARCHAR(16) NOT NULL CHECK (status IN ('verifying', 'authorized', 'activated', 'frozen')),
    old_key_id        VARCHAR(64) NOT NULL REFERENCES master_authority_keys(id),
    new_key_id        VARCHAR(64) REFERENCES master_authority_keys(id),
    old_key_condition VARCHAR(16) CHECK (old_key_condition IN ('lost', 'damaged')),
    verify_nonce      VARCHAR(64),
    frozen_reason     VARCHAR(32),
    created_at        TIMESTAMPTZ NOT NULL,
    authorized_at     TIMESTAMPTZ,
    activated_at      TIMESTAMPTZ,
    CONSTRAINT chk_master_key_changes_condition CHECK ((change_type = 'recovery') = (old_key_condition IS NOT NULL)),
    CONSTRAINT chk_master_key_changes_status CHECK (change_type = 'recovery' OR status = 'activated'),
    CONSTRAINT chk_master_key_changes_new_key CHECK ((status = 'activated' AND change_type <> 'holder_update') = (new_key_id IS NOT NULL)),
    CONSTRAINT chk_master_key_changes_frozen CHECK ((status = 'frozen') = (frozen_reason IS NOT NULL))
);
COMMENT ON TABLE master_key_changes IS '最高权限钥匙办理单：更换、移交、登记或更新预留信息、遗失恢复，一次办理一行（PGM:868）';
COMMENT ON COLUMN master_key_changes.old_key_condition IS '旧钥匙情形，只有遗失恢复才填：lost 已遗失、damaged 已损坏无法插盘授权';

CREATE TABLE master_key_profile (
    id                   SMALLINT PRIMARY KEY CHECK (id = 1),
    holder_phone         TEXT,
    holder_face          TEXT,
    face_consent_version VARCHAR(64),
    face_consent_scope   VARCHAR(64),
    face_consent_at      TIMESTAMPTZ,
    holder_registered_at TIMESTAMPTZ,
    remind_days          INTEGER,
    remind_min_days      INTEGER,
    remind_max_days      INTEGER,
    reminded_at          TIMESTAMPTZ,
    CONSTRAINT chk_master_key_profile_holder_phone_pii CHECK (holder_phone IS NULL OR holder_phone LIKE 'enc:v1:%'),
    CONSTRAINT chk_master_key_profile_holder_face_pii CHECK (holder_face IS NULL OR holder_face LIKE 'enc:v1:%'),
    CONSTRAINT chk_master_key_profile_holder CHECK (
        (holder_phone IS NULL AND holder_face IS NULL AND holder_registered_at IS NULL)
        OR (holder_phone IS NOT NULL AND holder_face IS NOT NULL AND holder_registered_at IS NOT NULL)),
    CONSTRAINT chk_master_key_profile_remind CHECK (
        (remind_days IS NULL AND remind_min_days IS NULL AND remind_max_days IS NULL)
        OR (remind_days IS NOT NULL AND remind_min_days IS NOT NULL AND remind_max_days IS NOT NULL
            AND 1 <= remind_min_days AND remind_min_days <= remind_days AND remind_days <= remind_max_days))
);
COMMENT ON TABLE master_key_profile IS '最高权限钥匙当前保管人的预留信息与更新提醒参数，全系统一行（PGM:868）';
COMMENT ON COLUMN master_key_profile.remind_days IS '钥匙启用满多少天提醒更新，出厂为空即不提醒，由最高权限本人连同上下限一起设置';
COMMENT ON COLUMN master_key_profile.reminded_at IS '最近一次点「知道了」的时间，从这时起重新计天';

DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app') THEN
        EXECUTE 'GRANT SELECT, INSERT, UPDATE ON master_authority_keys, master_key_changes, master_key_profile TO complex_app';
        EXECUTE 'REVOKE DELETE ON master_authority_keys, master_key_changes, master_key_profile FROM complex_app';
    END IF;
END $$;
