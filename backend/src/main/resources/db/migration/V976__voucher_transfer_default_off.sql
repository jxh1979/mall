-- 文件版本：V0.01
-- 780（BSM:826 / ENUM:82）：虚拟券默认不可转赠，券种可明确开放；资格限定的券强制不可转赠。
ALTER TABLE voucher_definitions
    ALTER COLUMN transferable SET DEFAULT false,
    ADD COLUMN qualification_limited boolean NOT NULL DEFAULT false,
    ADD CONSTRAINT chk_voucher_definition_qualification_transfer CHECK (NOT (qualification_limited AND transferable));
COMMENT ON COLUMN voucher_definitions.transferable IS '该券种发出的券能否由持券客人转赠；默认不可，建券时可明确开放';
COMMENT ON COLUMN voucher_definitions.qualification_limited IS '资格限定券（限实名、年龄、会员等级等）；为真即不可转赠';
