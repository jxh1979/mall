-- 文件版本：V0.01
-- 573 新库位申请。沿用审批策略与审批单，申请仅记录当时的业务来源和货权，批准时复核并登记库位。
INSERT INTO supervisor_review_policies
    (policy_code, action_type, object_type, trigger_mode, outcome, approval_level, required_level, enabled)
VALUES ('inventory_location_registration', 'inventory.warehouse_location.register', 'warehouse_location_request',
        'always', 'block', 'two_levels_up', 2, true);

CREATE TABLE warehouse_location_requests (
    id VARCHAR(64) PRIMARY KEY,
    review_id VARCHAR(64) NOT NULL UNIQUE REFERENCES supervisor_review_decisions(review_id),
    source_type VARCHAR(16) NOT NULL CHECK (source_type IN ('purchase', 'transfer', 'movement')),
    source_id VARCHAR(128) NOT NULL,
    from_location_id VARCHAR(128),
    project_id VARCHAR(64) NOT NULL REFERENCES projects(id),
    merchant_id VARCHAR(64) REFERENCES merchants(id),
    warehouse_id VARCHAR(64) NOT NULL REFERENCES warehouses(id),
    location_id VARCHAR(64) NOT NULL,
    registered_at TIMESTAMPTZ,
    CHECK ((source_type = 'movement') = (from_location_id IS NOT NULL))
);
CREATE INDEX idx_location_requests_open ON warehouse_location_requests(location_id) WHERE registered_at IS NULL;
