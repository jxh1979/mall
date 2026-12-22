-- 文件版本：V0.01
-- 第十八批 ED 段第 641 条（操作员 2026-12-01 看-21「允许当班收银当场退现金，并进班结」；BSM:1750「现金现场退（双人或上级复核）」）：
-- 现金定金当场退的登记与确认。每笔订台一行；登记班次交班后仍未确认的，由下一班改写登记；confirmed_at 有值即已退，从 shift_id 那一班的现金应收扣减。
CREATE TABLE bar_deposit_cash_refunds (
    reservation_id VARCHAR(64) PRIMARY KEY REFERENCES bar_reservations(id),
    shift_id VARCHAR(64) NOT NULL REFERENCES bar_shifts(id),
    amount_cent BIGINT NOT NULL CHECK (amount_cent > 0),
    registered_by VARCHAR(64) NOT NULL,
    registered_at TIMESTAMPTZ NOT NULL,
    confirmed_by VARCHAR(64),
    confirmed_at TIMESTAMPTZ,
    CHECK (num_nulls(confirmed_by, confirmed_at) IN (0, 2))
);
CREATE INDEX idx_bar_deposit_cash_refunds_shift ON bar_deposit_cash_refunds (shift_id);

DO $$
BEGIN
    IF EXISTS (SELECT FROM pg_roles WHERE rolname='complex_app') THEN
        GRANT SELECT, INSERT, UPDATE ON bar_deposit_cash_refunds TO complex_app;
    END IF;
END $$;
