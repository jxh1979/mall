-- 第 867 条：票码存储上限 64 位（2026-12-22 操作员定）；第三方券自己的码列不动。
ALTER TABLE issued_entitlements ALTER COLUMN entitlement_code TYPE VARCHAR(64);
ALTER TABLE ticket_verifications ALTER COLUMN entitlement_code TYPE VARCHAR(64);
