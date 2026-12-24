package com.complex.platform.customer;

// 文件版本：V0.16
import static com.complex.platform.common.jdbc.JdbcTimestamps.nullableInstant;
import static com.complex.platform.common.jdbc.JdbcTimestamps.timestampWithTimeZone;

import com.complex.platform.bar.BarDepositRuleRecord;
import com.complex.platform.bar.BarPayrollRuleService;
import com.complex.platform.bar.BarReservationRecord;
import com.complex.platform.bar.BarTableRecord;
import com.complex.platform.settlement.ConfigVersionAt;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class JdbcCustomerRepository implements CustomerRepository {

    private static final TypeReference<Map<String, Object>> OBJECT_MAP_TYPE = new TypeReference<>() {
    };

    /** 用过或在用的版本；停用又没有启用时刻的，是批了没到起用日就被顶掉的，从没用过。 */
    private static final String EVER_USED = " NOT is_draft AND (status = 'active' OR status = 'inactive' AND activated_at IS NOT NULL) ";

    private final NamedParameterJdbcTemplate jdbcTemplate;
    private final ObjectMapper objectMapper;
    private final com.complex.platform.common.crypto.PiiCipher piiCipher;
    private final com.complex.platform.common.crypto.BlindIndex blindIndex;

    JdbcCustomerRepository(NamedParameterJdbcTemplate jdbcTemplate, ObjectMapper objectMapper,
            com.complex.platform.common.crypto.PiiCipher piiCipher,
            com.complex.platform.common.crypto.BlindIndex blindIndex) {
        this.jdbcTemplate = jdbcTemplate;
        this.objectMapper = objectMapper.copy().findAndRegisterModules();
        this.piiCipher = piiCipher;
        this.blindIndex = blindIndex;
    }

    @Override
    public Optional<CustomerRecord> findCustomerByPhone(String phone) {
        return jdbcTemplate.query("""
                SELECT id, phone, masked_phone, status, birth_date, last_login_at, created_at, updated_at, suspended_until
                  FROM customers
                 WHERE phone_hash = :phone_hash
                """, Map.of("phone_hash", blindIndex.hash(phone)), this::mapCustomer).stream().findFirst();
    }

    @Override
    public Optional<CustomerRecord> findCustomerById(String customerId) {
        return jdbcTemplate.query("""
                SELECT id, phone, masked_phone, status, birth_date, last_login_at, created_at, updated_at, suspended_until
                  FROM customers
                 WHERE id = :id
                """, Map.of("id", customerId), this::mapCustomer).stream().findFirst();
    }

    @Override
    public CustomerRecord saveCustomer(CustomerRecord customer) {
        jdbcTemplate.update("""
                INSERT INTO customers (id, phone, phone_hash, masked_phone, status, birth_date, last_login_at, created_at, updated_at, suspended_until)
                VALUES (:id, :phone, :phone_hash, :masked_phone, :status, :birth_date, :last_login_at, :created_at, :updated_at, :suspended_until)
                ON CONFLICT (id) DO UPDATE SET
                    phone = EXCLUDED.phone,
                    phone_hash = EXCLUDED.phone_hash,
                    masked_phone = EXCLUDED.masked_phone,
                    status = EXCLUDED.status,
                    suspended_until = EXCLUDED.suspended_until,
                    birth_date = EXCLUDED.birth_date,
                    last_login_at = EXCLUDED.last_login_at,
                    updated_at = EXCLUDED.updated_at
                """, customerParameters(customer));
        return customer;
    }

    @Override
    public CustomerSessionRecord saveSession(CustomerSessionRecord session) {
        jdbcTemplate.update("""
                INSERT INTO customer_sessions (id, customer_id, customer_token, customer_token_hash, scene, issued_at, expires_at, status)
                VALUES (:id, :customer_id, :customer_token, :customer_token_hash, :scene, :issued_at, :expires_at, :status)
                ON CONFLICT (id) DO UPDATE SET
                    customer_token = NULL,
                    customer_token_hash = EXCLUDED.customer_token_hash,
                    expires_at = EXCLUDED.expires_at,
                    status = EXCLUDED.status
                """, sessionParameters(session));
        return session;
    }

    @Override
    public boolean reRegisteredWithinOneYear(String customerId) {
        Boolean within = jdbcTemplate.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM customers c JOIN customer_deregistration_marks m ON m.phone_hash = c.phone_hash
                                WHERE c.id = :id AND m.deregistered_at <= c.created_at
                                  AND m.deregistered_at > c.created_at - INTERVAL '1 year')
                """, Map.of("id", customerId), Boolean.class);
        return Boolean.TRUE.equals(within);
    }

    @Override
    public Optional<CustomerSessionRecord> findSessionByToken(String token) {
        if (token == null || token.isBlank()) {
            return Optional.empty();
        }
        return jdbcTemplate.query("""
                SELECT id, customer_id, customer_token_hash AS customer_token, scene, issued_at, expires_at, status
                  FROM customer_sessions
                 WHERE customer_token_hash = :customer_token_hash
                """, Map.of("customer_token_hash", sha256(token)), this::mapSession).stream().findFirst();
    }

    @Override
    public int revokeSessionsOfCustomer(String customerId) {
        return jdbcTemplate.update("UPDATE customer_sessions SET status = 'revoked' WHERE customer_id = :id AND status = 'active'",
                Map.of("id", customerId));
    }

    @Override
    public int revokeSessionByToken(String token) {
        if (token == null || token.isBlank()) {
            return 0;
        }
        return jdbcTemplate.update("""
                UPDATE customer_sessions
                   SET status = 'logged_out'
                 WHERE customer_token_hash = :customer_token_hash
                   AND status = 'active'
                """, Map.of("customer_token_hash", sha256(token)));
    }

    @Override
    public CustomerConsentRecord saveConsent(CustomerConsentRecord consent) {
        jdbcTemplate.update("""
                INSERT INTO customer_consents (
                    id, customer_id, consent_type, accepted, version, source_terminal,
                    accepted_at, withdrawn_at, created_at, updated_at
                )
                VALUES (
                    :id, :customer_id, :consent_type, :accepted, :version, :source_terminal,
                    :accepted_at, :withdrawn_at, :created_at, :updated_at
                )
                ON CONFLICT (id) DO UPDATE SET
                    accepted = EXCLUDED.accepted,
                    version = EXCLUDED.version,
                    source_terminal = EXCLUDED.source_terminal,
                    accepted_at = EXCLUDED.accepted_at,
                    withdrawn_at = EXCLUDED.withdrawn_at,
                    updated_at = EXCLUDED.updated_at
                """, consentParameters(consent));
        return consent;
    }

    @Override
    public Optional<CustomerPointsAccountRecord> findPointsByCustomerId(String customerId) {
        return jdbcTemplate.query(POINTS_SELECT + " WHERE customer_id = :customer_id",
                Map.of("customer_id", customerId), this::mapPoints).stream().findFirst();
    }

    @Override
    public Optional<CustomerPointsAccountRecord> findPointsByCustomerIdForUpdate(String customerId) {
        return jdbcTemplate.query(POINTS_SELECT + " WHERE customer_id = :customer_id FOR UPDATE",
                Map.of("customer_id", customerId), this::mapPoints).stream().findFirst();
    }

    @Override
    public List<CustomerPointsAccountRecord> listAllPointsAccounts() {
        return jdbcTemplate.query(POINTS_SELECT + " ORDER BY customer_id", this::mapPoints);
    }

    @Override
    public List<String> listPointsAccountCustomerIdsAfter(String afterCustomerId, int limit) {
        return jdbcTemplate.query("""
                SELECT customer_id FROM customer_points_accounts
                 WHERE (CAST(:after AS VARCHAR) IS NULL OR customer_id > :after)
                 ORDER BY customer_id
                 LIMIT :limit
                """, new org.springframework.jdbc.core.namedparam.MapSqlParameterSource()
                .addValue("after", afterCustomerId).addValue("limit", Math.max(1, limit)),
                (rs, n) -> rs.getString("customer_id"));
    }

    private static final String POINTS_SELECT = """
            SELECT id, customer_id, balance, level, recent_summary::text AS recent_summary,
                   frozen_points, account_status, level_period_start, keep_threshold_progress,
                   protection_until, last_check_in_date, check_in_streak, created_at, updated_at
              FROM customer_points_accounts
            """;

    @Override
    public CustomerPointsAccountRecord savePoints(CustomerPointsAccountRecord account) {
        jdbcTemplate.update("""
                INSERT INTO customer_points_accounts (
                    id, customer_id, balance, level, recent_summary, frozen_points, account_status,
                    level_period_start, keep_threshold_progress, protection_until, last_check_in_date,
                    check_in_streak, created_at, updated_at
                )
                VALUES (
                    :id, :customer_id, :balance, :level, CAST(:recent_summary AS jsonb), :frozen_points, :account_status,
                    :level_period_start, :keep_threshold_progress, :protection_until, :last_check_in_date,
                    :check_in_streak, :created_at, :updated_at
                )
                ON CONFLICT (customer_id) DO UPDATE SET
                    balance = EXCLUDED.balance,
                    level = EXCLUDED.level,
                    recent_summary = EXCLUDED.recent_summary,
                    frozen_points = EXCLUDED.frozen_points,
                    account_status = EXCLUDED.account_status,
                    level_period_start = EXCLUDED.level_period_start,
                    keep_threshold_progress = EXCLUDED.keep_threshold_progress,
                    protection_until = EXCLUDED.protection_until,
                    last_check_in_date = EXCLUDED.last_check_in_date,
                    check_in_streak = EXCLUDED.check_in_streak,
                    updated_at = EXCLUDED.updated_at
                """, pointsParameters(account));
        return account;
    }

    @Override
    public CustomerPointsLedgerRecord savePointsLedger(CustomerPointsLedgerRecord ledger) {
        jdbcTemplate.update("""
                INSERT INTO customer_points_ledger (
                    id, customer_id, points_delta, balance_after, source_type,
                    source_id, description, expire_at, remaining_points, expired, created_at,
                    change_type, status, source_doc_type, source_doc_id, confirmed_amount
                )
                VALUES (
                    :id, :customer_id, :points_delta, :balance_after, :source_type,
                    :source_id, :description, :expire_at, :remaining_points, :expired, :created_at,
                    :change_type, :status, :source_doc_type, :source_doc_id, :confirmed_amount
                )
                ON CONFLICT (id) DO UPDATE SET
                    points_delta = EXCLUDED.points_delta,
                    balance_after = EXCLUDED.balance_after,
                    source_type = EXCLUDED.source_type,
                    source_id = EXCLUDED.source_id,
                    description = EXCLUDED.description,
                    expire_at = EXCLUDED.expire_at,
                    remaining_points = EXCLUDED.remaining_points,
                    expired = EXCLUDED.expired,
                    change_type = EXCLUDED.change_type,
                    status = EXCLUDED.status,
                    source_doc_type = EXCLUDED.source_doc_type,
                    source_doc_id = EXCLUDED.source_doc_id,
                    confirmed_amount = EXCLUDED.confirmed_amount
                """, pointsLedgerParameters(ledger));
        return ledger;
    }

    @Override
    public List<CustomerPointsLedgerRecord> listPointsLedgerByCustomerId(String customerId) {
        return jdbcTemplate.query("""
                SELECT id, customer_id, points_delta, balance_after, source_type,
                       source_id, description, expire_at, remaining_points, expired, created_at,
                       change_type, status, source_doc_type, source_doc_id, confirmed_amount
                  FROM customer_points_ledger
                 WHERE customer_id = :customer_id
                 ORDER BY created_at DESC, id DESC
                """, Map.of("customer_id", customerId), this::mapPointsLedger);
    }

    @Override
    public List<CustomerPointsLedgerRecord> listExpirableBatches(String customerId, Instant now) {
        return jdbcTemplate.query("""
                SELECT id, customer_id, points_delta, balance_after, source_type,
                       source_id, description, expire_at, remaining_points, expired, created_at,
                       change_type, status, source_doc_type, source_doc_id, confirmed_amount
                  FROM customer_points_ledger
                 WHERE customer_id = :customer_id
                   AND points_delta > 0
                   AND expired = FALSE
                   AND status <> 'pending'
                   AND expire_at IS NOT NULL
                   AND expire_at <= :now
                   AND COALESCE(remaining_points, 0) > 0
                 ORDER BY expire_at ASC, created_at ASC, id ASC
                """, Map.of("customer_id", customerId, "now", timestampWithTimeZone(now)), this::mapPointsLedger);
    }

    @Override
    public List<CustomerPointsLedgerRecord> listOpenBatches(String customerId) {
        return jdbcTemplate.query("""
                SELECT id, customer_id, points_delta, balance_after, source_type,
                       source_id, description, expire_at, remaining_points, expired, created_at,
                       change_type, status, source_doc_type, source_doc_id, confirmed_amount
                  FROM customer_points_ledger
                 WHERE customer_id = :customer_id
                   AND points_delta > 0
                   AND expired = FALSE
                   AND status <> 'pending'
                   AND expire_at IS NOT NULL
                   AND COALESCE(remaining_points, 0) > 0
                 ORDER BY expire_at ASC, created_at ASC, id ASC
                """, Map.of("customer_id", customerId), this::mapPointsLedger);
    }

    @Override
    public void markBatchExpired(String ledgerId) {
        jdbcTemplate.update("""
                UPDATE customer_points_ledger
                   SET expired = TRUE, remaining_points = 0
                 WHERE id = :id
                """, Map.of("id", ledgerId));
    }

    @Override
    public void consumeBatchRemaining(String ledgerId, long remainingPoints) {
        jdbcTemplate.update("""
                UPDATE customer_points_ledger
                   SET remaining_points = :remaining
                 WHERE id = :id
                """, Map.of("id", ledgerId, "remaining", remainingPoints));
    }

    @Override
    public java.util.Optional<CustomerPointsLedgerRecord> findPointsLedgerBySourceDoc(
            String sourceDocType, String sourceDocId, String changeType) {
        return jdbcTemplate.query("""
                SELECT id, customer_id, points_delta, balance_after, source_type,
                       source_id, description, expire_at, remaining_points, expired, created_at,
                       change_type, status, source_doc_type, source_doc_id, confirmed_amount
                  FROM customer_points_ledger
                 WHERE source_doc_type = :source_doc_type
                   AND source_doc_id = :source_doc_id
                   AND change_type = :change_type
                 ORDER BY created_at ASC, id ASC
                 LIMIT 1
                """, Map.of(
                "source_doc_type", sourceDocType,
                "source_doc_id", sourceDocId,
                "change_type", changeType), this::mapPointsLedger).stream().findFirst();
    }

    @Override
    public java.util.Optional<CustomerPointsLedgerRecord> findPointsLedgerBySourceDocForUpdate(
            String sourceDocType, String sourceDocId, String changeType) {
        // AUD-014：earn 行 FOR UPDATE 行锁 → 串行化并发确认/冲正（锁序 earn→account）；
        // FOR UPDATE 置于 ORDER BY/LIMIT 之后（PostgreSQL 语法）。
        return jdbcTemplate.query("""
                SELECT id, customer_id, points_delta, balance_after, source_type,
                       source_id, description, expire_at, remaining_points, expired, created_at,
                       change_type, status, source_doc_type, source_doc_id, confirmed_amount
                  FROM customer_points_ledger
                 WHERE source_doc_type = :source_doc_type
                   AND source_doc_id = :source_doc_id
                   AND change_type = :change_type
                 ORDER BY created_at ASC, id ASC
                 LIMIT 1
                 FOR UPDATE
                """, Map.of(
                "source_doc_type", sourceDocType,
                "source_doc_id", sourceDocId,
                "change_type", changeType), this::mapPointsLedger).stream().findFirst();
    }

    @Override
    public List<CustomerPointsLedgerRecord> listPointsLedgerBySourceDoc(
            String sourceDocType, String sourceDocId, String changeType) {
        return jdbcTemplate.query("""
                SELECT id, customer_id, points_delta, balance_after, source_type,
                       source_id, description, expire_at, remaining_points, expired, created_at,
                       change_type, status, source_doc_type, source_doc_id, confirmed_amount
                  FROM customer_points_ledger
                 WHERE source_doc_type = :source_doc_type
                   AND source_doc_id = :source_doc_id
                   AND change_type = :change_type
                 ORDER BY created_at ASC, id ASC
                """, Map.of(
                "source_doc_type", sourceDocType,
                "source_doc_id", sourceDocId,
                "change_type", changeType), this::mapPointsLedger);
    }

    @Override
    public long sumConfirmedPointsBySourceDoc(String sourceDocType, String sourceDocId) {
        // P0-B（V344）：已确认份额 = 该单 confirm 分录净额和（正=确认、负=冲正）。
        // 调用方已先对 earn 行 FOR UPDATE（AUD-014 锁序 earn→account），故本次求和与后续追加天然串行化。
        Long sum = jdbcTemplate.queryForObject("""
                SELECT COALESCE(SUM(points_delta), 0)
                  FROM customer_points_ledger
                 WHERE source_doc_type = :source_doc_type
                   AND source_doc_id = :source_doc_id
                   AND change_type = :change_type
                """, Map.of(
                "source_doc_type", sourceDocType,
                "source_doc_id", sourceDocId,
                "change_type", CustomerPointsLedgerRecord.CHANGE_CONFIRM), Long.class);
        return sum == null ? 0L : sum;
    }

    @Override
    public void updatePointsLedgerLifecycle(String ledgerId, String status, Long remainingPoints) {
        // F-TXN-03 按核销张数：确认份额变动后同步 earn 行生命周期列。
        // P0-B（V344）：confirmed_amount 已被 trg_points_ledger_freeze_facts 冻结，此处只动
        // status 与 remaining_points（FIFO 批次运行态）；已确认份额靠追加 confirm 分录表达。
        // remainingPoints 为 null 时不动该列（无有效期批次）；非 null 时令其 = 已确认份额。
        jdbcTemplate.update("""
                UPDATE customer_points_ledger
                   SET status = :status,
                       remaining_points = COALESCE(:remaining_points, remaining_points)
                 WHERE id = :id
                """, new MapSqlParameterSource()
                .addValue("id", ledgerId)
                .addValue("status", status)
                .addValue("remaining_points", remainingPoints));
    }

    @Override
    public Optional<CustomerRedemptionCatalogItemRecord> findRedemptionCatalogItemById(String itemId) {
        return jdbcTemplate.query("""
                SELECT id, item_name, item_type, points_cost, inventory_item_id,
                       stock_location_id, stock_quantity, status, available_from,
                       available_until, created_at, updated_at
                  FROM customer_redemption_catalog_items
                 WHERE id = :id
                """, Map.of("id", itemId), this::mapRedemptionCatalogItem).stream().findFirst();
    }

    @Override
    public List<CustomerRedemptionCatalogItemRecord> listActiveRedemptionCatalogItems(Instant now) {
        return jdbcTemplate.query("""
                SELECT id, item_name, item_type, points_cost, inventory_item_id,
                       stock_location_id, stock_quantity, status, available_from,
                       available_until, created_at, updated_at
                  FROM customer_redemption_catalog_items
                 WHERE status = 'active'
                   AND (available_from IS NULL OR available_from <= :now)
                   AND (available_until IS NULL OR available_until > :now)
                 ORDER BY points_cost ASC, item_name ASC, id ASC
                """, Map.of("now", timestampWithTimeZone(now)), this::mapRedemptionCatalogItem);
    }

    @Override
    public CustomerPointsRedemptionRecord savePointsRedemption(CustomerPointsRedemptionRecord redemption) {
        jdbcTemplate.update("""
                INSERT INTO customer_points_redemptions (
                    id, customer_id, catalog_item_id, item_name, quantity,
                    points_cost, total_points, inventory_item_id, stock_location_id,
                    stock_quantity, source_terminal, status, created_at, updated_at
                )
                VALUES (
                    :id, :customer_id, :catalog_item_id, :item_name, :quantity,
                    :points_cost, :total_points, :inventory_item_id, :stock_location_id,
                    :stock_quantity, :source_terminal, :status, :created_at, :updated_at
                )
                ON CONFLICT (id) DO UPDATE SET
                    status = EXCLUDED.status,
                    updated_at = EXCLUDED.updated_at
                """, pointsRedemptionParameters(redemption));
        return redemption;
    }

    @Override
    public List<CustomerPointsRedemptionRecord> listPointsRedemptionsByCustomerId(String customerId) {
        return jdbcTemplate.query("""
                SELECT id, customer_id, catalog_item_id, item_name, quantity,
                       points_cost, total_points, inventory_item_id, stock_location_id,
                       stock_quantity, source_terminal, status, created_at, updated_at
                  FROM customer_points_redemptions
                 WHERE customer_id = :customer_id
                 ORDER BY created_at DESC, id DESC
                """, Map.of("customer_id", customerId), this::mapPointsRedemption);
    }

    @Override
    public java.util.Optional<CustomerPointsRedemptionRecord> findPointsRedemptionById(String id) {
        return jdbcTemplate.query("""
                SELECT id, customer_id, catalog_item_id, item_name, quantity,
                       points_cost, total_points, inventory_item_id, stock_location_id,
                       stock_quantity, source_terminal, status, created_at, updated_at
                  FROM customer_points_redemptions
                 WHERE id = :id
                """, Map.of("id", id), this::mapPointsRedemption).stream().findFirst();
    }

    @Override
    public List<CustomerBarReservationOptionResponse> listBarReservationOptions() {
        return jdbcTemplate.query("""
                SELECT t.bar_id, t.id AS table_id, t.table_type, t.table_name, t.capacity,
                       t.allowed_pass_free_guest_count, t.min_consumption_cent, t.currency, t.status,
                       EXISTS (SELECT 1 FROM bar_reservations r WHERE r.table_id = t.id AND r.hold_status = 'held') AS reserved,
                       (SELECT m.project_id FROM merchants m WHERE m.id = t.bar_id) AS project_id,
                       CASE WHEN t.table_type IN ('card_seat', 'vip') THEN COALESCE((
                           SELECT (r.rule_json ->> 'rateBps')::int FROM bar_payroll_rules r JOIN merchants bm ON bm.id = t.bar_id
                            WHERE r.rule_kind = 'charge' AND r.project_id = bm.project_id AND r.merchant_id IS NULL AND r.status = 'approved'
                              AND r.effective_from <= (now() AT TIME ZONE 'Asia/Shanghai')::date
                            ORDER BY r.effective_from DESC, r.id DESC LIMIT 1), :factory_rate) ELSE 0 END AS service_fee_rate_bps
                  FROM bar_tables t
                 WHERE t.status = 'active'
                 ORDER BY t.bar_id, t.table_name, t.id
                """, Map.of("factory_rate", BarPayrollRuleService.FACTORY_CHARGE_RATE_BPS), this::mapBarReservationOption);
    }

    @Override
    public Optional<BarTableRecord> findActiveBarTableForReservation(String barId, String tableId, String tableType) {
        return jdbcTemplate.query("""
                SELECT id, bar_id, merchant_id, table_code, table_name, table_type, capacity,
                       allowed_pass_free_guest_count, min_consumption_cent, currency,
                       status, created_at, updated_at
                  FROM bar_tables
                 WHERE bar_id = :bar_id
                   AND id = :table_id
                   AND table_type = :table_type
                   AND status = 'active'
                """, Map.of(
                "bar_id", barId,
                "table_id", tableId,
                "table_type", tableType
        ), this::mapBarTable).stream().findFirst();
    }

    @Override
    public Optional<String> findMerchantProjectId(String merchantId) {
        return jdbcTemplate.queryForList("SELECT project_id FROM merchants WHERE id = :id AND project_id IS NOT NULL",
                Map.of("id", merchantId), String.class).stream().findFirst();
    }

    @Override
    public List<BarDepositRuleRecord> listDepositRules(String barId) {
        return jdbcTemplate.query("""
                SELECT id, bar_id, merchant_id, scope_type, scope_id, mode,
                       fixed_amount_cent, ratio_bps, cancel_free_before_minutes, enabled,
                       created_at, updated_at
                  FROM bar_deposit_rules
                 WHERE bar_id = :bar_id AND enabled = TRUE
                 ORDER BY scope_type DESC, created_at DESC, id
                """, Map.of("bar_id", barId), this::mapDepositRule);
    }

    private BarDepositRuleRecord mapDepositRule(ResultSet resultSet, int rowNumber) throws SQLException {
        Long fixedAmount = resultSet.getObject("fixed_amount_cent") == null
                ? null : resultSet.getLong("fixed_amount_cent");
        Integer ratioBps = resultSet.getObject("ratio_bps") == null
                ? null : resultSet.getInt("ratio_bps");
        return new BarDepositRuleRecord(
                resultSet.getString("id"),
                resultSet.getString("bar_id"),
                resultSet.getString("merchant_id"),
                resultSet.getString("scope_type"),
                resultSet.getString("scope_id"),
                resultSet.getString("mode"),
                fixedAmount,
                ratioBps,
                resultSet.getInt("cancel_free_before_minutes"),
                resultSet.getBoolean("enabled"),
                nullableInstant(resultSet, "created_at"),
                nullableInstant(resultSet, "updated_at")
        );
    }

    @Override
    public BarReservationRecord saveCustomerBarReservation(BarReservationRecord reservation) {
        jdbcTemplate.update("""
                INSERT INTO bar_reservations (
                    id, bar_id, merchant_id, table_id, customer_id, reserved_at, guest_count,
                    allowed_pass_free_guest_count, deposit_amount_cent, deposit_status,
                    order_source, sales_staff_id, status, created_terminal, device_id,
                    evidence_attachment_ids, created_at, updated_at, latest_arrival_at
                )
                VALUES (
                    :id, :bar_id, :merchant_id, :table_id, :customer_id, :reserved_at, :guest_count,
                    :allowed_pass_free_guest_count, :deposit_amount_cent, :deposit_status,
                    :order_source, :sales_staff_id, :status, :created_terminal, :device_id,
                    CAST(:evidence_attachment_ids AS jsonb), :created_at, :updated_at, :latest_arrival_at
                )
                ON CONFLICT (id) DO UPDATE SET
                    bar_id = EXCLUDED.bar_id,
                    merchant_id = EXCLUDED.merchant_id,
                    table_id = EXCLUDED.table_id,
                    customer_id = EXCLUDED.customer_id,
                    reserved_at = EXCLUDED.reserved_at,
                    guest_count = EXCLUDED.guest_count,
                    allowed_pass_free_guest_count = EXCLUDED.allowed_pass_free_guest_count,
                    deposit_amount_cent = EXCLUDED.deposit_amount_cent,
                    deposit_status = EXCLUDED.deposit_status,
                    order_source = EXCLUDED.order_source,
                    sales_staff_id = EXCLUDED.sales_staff_id,
                    status = EXCLUDED.status,
                    created_terminal = EXCLUDED.created_terminal,
                    device_id = EXCLUDED.device_id,
                    evidence_attachment_ids = EXCLUDED.evidence_attachment_ids,
                    updated_at = EXCLUDED.updated_at,
                    latest_arrival_at = EXCLUDED.latest_arrival_at
                """, barReservationParameters(reservation));
        return reservation;
    }

    // 积分规则引擎 CRUD(savePointsRule/listPointsRules/findPointsRuleById/mapPointsRule)已于 2026-07-28
    // 随 customer_points_rules 停用一并删除(V352):该表零读取方,后台页 ADM-CUS-003 同批下线。表留库不物删。

    private MapSqlParameterSource customerParameters(CustomerRecord customer) {
        return new MapSqlParameterSource()
                .addValue("id", customer.id())
                .addValue("phone", piiCipher.encrypt(customer.phone()))
                .addValue("phone_hash", blindIndex.hash(customer.phone()))
                .addValue("masked_phone", customer.maskedPhone())
                .addValue("status", customer.status())
                .addValue("birth_date", sqlDate(customer.birthDate()))
                .addValue("last_login_at", timestampWithTimeZone(customer.lastLoginAt()))
                .addValue("created_at", timestampWithTimeZone(customer.createdAt()))
                .addValue("updated_at", timestampWithTimeZone(customer.updatedAt()))
                .addValue("suspended_until", timestampWithTimeZone(customer.suspendedUntil()));
    }

    private MapSqlParameterSource sessionParameters(CustomerSessionRecord session) {
        return new MapSqlParameterSource()
                .addValue("id", session.id())
                .addValue("customer_id", session.customerId())
                .addValue("customer_token", null)
                .addValue("customer_token_hash", sha256(session.customerToken()))
                .addValue("scene", session.scene())
                .addValue("issued_at", timestampWithTimeZone(session.issuedAt()))
                .addValue("expires_at", timestampWithTimeZone(session.expiresAt()))
                .addValue("status", session.status());
    }

    private MapSqlParameterSource consentParameters(CustomerConsentRecord consent) {
        return new MapSqlParameterSource()
                .addValue("id", consent.id())
                .addValue("customer_id", consent.customerId())
                .addValue("consent_type", consent.consentType())
                .addValue("accepted", consent.accepted())
                .addValue("version", consent.version())
                .addValue("source_terminal", consent.sourceTerminal())
                .addValue("accepted_at", timestampWithTimeZone(consent.acceptedAt()))
                .addValue("withdrawn_at", timestampWithTimeZone(consent.withdrawnAt()))
                .addValue("created_at", timestampWithTimeZone(consent.createdAt()))
                .addValue("updated_at", timestampWithTimeZone(consent.updatedAt()));
    }

    private MapSqlParameterSource pointsParameters(CustomerPointsAccountRecord account) {
        return new MapSqlParameterSource()
                .addValue("id", account.id())
                .addValue("customer_id", account.customerId())
                .addValue("balance", account.balance())
                .addValue("level", account.level())
                .addValue("recent_summary", writeJson(account.recentSummary()))
                .addValue("frozen_points", account.frozenPoints())
                .addValue("account_status", account.accountStatus() == null ? "active" : account.accountStatus())
                .addValue("level_period_start", timestampWithTimeZone(account.levelPeriodStart()))
                .addValue("keep_threshold_progress", account.keepThresholdProgress())
                .addValue("protection_until", timestampWithTimeZone(account.protectionUntil()))
                .addValue("last_check_in_date", sqlDate(account.lastCheckInDate()))
                .addValue("check_in_streak", account.checkInStreak())
                .addValue("created_at", timestampWithTimeZone(account.createdAt()))
                .addValue("updated_at", timestampWithTimeZone(account.updatedAt()));
    }

    private MapSqlParameterSource pointsLedgerParameters(CustomerPointsLedgerRecord ledger) {
        return new MapSqlParameterSource()
                .addValue("id", ledger.id())
                .addValue("customer_id", ledger.customerId())
                .addValue("points_delta", ledger.pointsDelta())
                .addValue("balance_after", ledger.balanceAfter())
                .addValue("source_type", ledger.sourceType())
                .addValue("source_id", ledger.sourceId())
                .addValue("description", ledger.description())
                .addValue("expire_at", timestampWithTimeZone(ledger.expireAt()))
                .addValue("remaining_points", ledger.remainingPoints())
                .addValue("expired", ledger.expired())
                .addValue("created_at", timestampWithTimeZone(ledger.createdAt()))
                .addValue("change_type", ledger.changeType())
                .addValue("status", ledger.status())
                .addValue("source_doc_type", ledger.sourceDocType())
                .addValue("source_doc_id", ledger.sourceDocId())
                .addValue("confirmed_amount", ledger.confirmedAmount());
    }

    private MapSqlParameterSource pointsRedemptionParameters(CustomerPointsRedemptionRecord redemption) {
        return new MapSqlParameterSource()
                .addValue("id", redemption.id())
                .addValue("customer_id", redemption.customerId())
                .addValue("catalog_item_id", redemption.catalogItemId())
                .addValue("item_name", redemption.itemName())
                .addValue("quantity", redemption.quantity())
                .addValue("points_cost", redemption.pointsCost())
                .addValue("total_points", redemption.totalPoints())
                .addValue("inventory_item_id", redemption.inventoryItemId())
                .addValue("stock_location_id", redemption.stockLocationId())
                .addValue("stock_quantity", redemption.stockQuantity())
                .addValue("source_terminal", redemption.sourceTerminal())
                .addValue("status", redemption.status())
                .addValue("created_at", timestampWithTimeZone(redemption.createdAt()))
                .addValue("updated_at", timestampWithTimeZone(redemption.updatedAt()));
    }

    private MapSqlParameterSource barReservationParameters(BarReservationRecord reservation) {
        return new MapSqlParameterSource()
                .addValue("id", reservation.id())
                .addValue("bar_id", reservation.barId())
                .addValue("merchant_id", reservation.merchantId())
                .addValue("table_id", reservation.tableId())
                .addValue("customer_id", reservation.customerId())
                .addValue("reserved_at", timestampWithTimeZone(reservation.reservedAt()))
                .addValue("guest_count", reservation.guestCount())
                .addValue("allowed_pass_free_guest_count", reservation.allowedPassFreeGuestCount())
                .addValue("deposit_amount_cent", reservation.depositAmountCent())
                .addValue("deposit_status", reservation.depositStatus())
                .addValue("order_source", reservation.orderSource())
                .addValue("sales_staff_id", reservation.salesStaffId())
                .addValue("status", reservation.status())
                .addValue("created_terminal", reservation.createdTerminal())
                .addValue("device_id", reservation.deviceId())
                .addValue("evidence_attachment_ids", writeJson(reservation.evidenceAttachmentIds()))
                .addValue("created_at", timestampWithTimeZone(reservation.createdAt()))
                .addValue("updated_at", timestampWithTimeZone(reservation.updatedAt()))
                .addValue("latest_arrival_at", timestampWithTimeZone(reservation.latestArrivalAt()));
    }

    private CustomerRecord mapCustomer(ResultSet resultSet, int rowNumber) throws SQLException {
        return new CustomerRecord(
                resultSet.getString("id"),
                piiCipher.decrypt(resultSet.getString("phone")),
                resultSet.getString("masked_phone"),
                resultSet.getString("status"),
                localDate(resultSet, "birth_date"),
                nullableInstant(resultSet, "last_login_at"),
                nullableInstant(resultSet, "created_at"),
                nullableInstant(resultSet, "updated_at"),
                nullableInstant(resultSet, "suspended_until")
        );
    }

    private CustomerSessionRecord mapSession(ResultSet resultSet, int rowNumber) throws SQLException {
        return new CustomerSessionRecord(
                resultSet.getString("id"),
                resultSet.getString("customer_id"),
                resultSet.getString("customer_token"),
                resultSet.getString("scene"),
                nullableInstant(resultSet, "issued_at"),
                nullableInstant(resultSet, "expires_at"),
                resultSet.getString("status")
        );
    }

    private CustomerPointsAccountRecord mapPoints(ResultSet resultSet, int rowNumber) throws SQLException {
        return new CustomerPointsAccountRecord(
                resultSet.getString("id"),
                resultSet.getString("customer_id"),
                resultSet.getLong("balance"),
                resultSet.getString("level"),
                readObjectMap(resultSet.getString("recent_summary")),
                resultSet.getLong("frozen_points"),
                resultSet.getString("account_status"),
                nullableInstant(resultSet, "level_period_start"),
                resultSet.getLong("keep_threshold_progress"),
                nullableInstant(resultSet, "protection_until"),
                localDate(resultSet, "last_check_in_date"),
                resultSet.getInt("check_in_streak"),
                nullableInstant(resultSet, "created_at"),
                nullableInstant(resultSet, "updated_at")
        );
    }

    private CustomerPointsLedgerRecord mapPointsLedger(ResultSet resultSet, int rowNumber) throws SQLException {
        Long remaining = resultSet.getObject("remaining_points", Long.class);
        return new CustomerPointsLedgerRecord(
                resultSet.getString("id"),
                resultSet.getString("customer_id"),
                resultSet.getLong("points_delta"),
                resultSet.getLong("balance_after"),
                resultSet.getString("source_type"),
                resultSet.getString("source_id"),
                resultSet.getString("description"),
                nullableInstant(resultSet, "expire_at"),
                remaining,
                resultSet.getBoolean("expired"),
                nullableInstant(resultSet, "created_at"),
                resultSet.getString("change_type"),
                resultSet.getString("status"),
                resultSet.getString("source_doc_type"),
                resultSet.getString("source_doc_id"),
                resultSet.getLong("confirmed_amount")
        );
    }

    private CustomerRedemptionCatalogItemRecord mapRedemptionCatalogItem(ResultSet resultSet, int rowNumber) throws SQLException {
        return new CustomerRedemptionCatalogItemRecord(
                resultSet.getString("id"),
                resultSet.getString("item_name"),
                resultSet.getString("item_type"),
                resultSet.getLong("points_cost"),
                resultSet.getString("inventory_item_id"),
                resultSet.getString("stock_location_id"),
                resultSet.getObject("stock_quantity", Integer.class),
                resultSet.getString("status"),
                nullableInstant(resultSet, "available_from"),
                nullableInstant(resultSet, "available_until"),
                nullableInstant(resultSet, "created_at"),
                nullableInstant(resultSet, "updated_at")
        );
    }

    private CustomerPointsRedemptionRecord mapPointsRedemption(ResultSet resultSet, int rowNumber) throws SQLException {
        return new CustomerPointsRedemptionRecord(
                resultSet.getString("id"),
                resultSet.getString("customer_id"),
                resultSet.getString("catalog_item_id"),
                resultSet.getString("item_name"),
                resultSet.getInt("quantity"),
                resultSet.getLong("points_cost"),
                resultSet.getLong("total_points"),
                resultSet.getString("inventory_item_id"),
                resultSet.getString("stock_location_id"),
                resultSet.getObject("stock_quantity", Integer.class),
                resultSet.getString("source_terminal"),
                resultSet.getString("status"),
                nullableInstant(resultSet, "created_at"),
                nullableInstant(resultSet, "updated_at")
        );
    }

    private CustomerBarReservationOptionResponse mapBarReservationOption(ResultSet resultSet, int rowNumber) throws SQLException {
        return new CustomerBarReservationOptionResponse(
                resultSet.getString("bar_id"),
                resultSet.getString("table_id"),
                resultSet.getString("table_type"),
                resultSet.getString("table_name"),
                resultSet.getInt("capacity"),
                resultSet.getInt("allowed_pass_free_guest_count"),
                resultSet.getLong("min_consumption_cent"),
                resultSet.getString("currency"),
                resultSet.getString("status"),
                resultSet.getBoolean("reserved"),
                resultSet.getObject("service_fee_rate_bps", Integer.class),
                0L,
                resultSet.getString("project_id")
        );
    }

    private BarTableRecord mapBarTable(ResultSet resultSet, int rowNumber) throws SQLException {
        return new BarTableRecord(
                resultSet.getString("id"),
                resultSet.getString("bar_id"),
                resultSet.getString("merchant_id"),
                resultSet.getString("table_code"),
                resultSet.getString("table_name"),
                resultSet.getString("table_type"),
                resultSet.getInt("capacity"),
                resultSet.getInt("allowed_pass_free_guest_count"),
                resultSet.getLong("min_consumption_cent"),
                resultSet.getString("currency"),
                resultSet.getString("status"),
                nullableInstant(resultSet, "created_at"),
                nullableInstant(resultSet, "updated_at")
        );
    }



    // ---- V089 会员忠诚度：等级配置 / 签到阶梯 / 生日规则 / 签到记录 ----

    @Override
    public CustomerMemberLevelRecord saveMemberLevel(CustomerMemberLevelRecord level) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO customer_member_levels (
                    id, level_code, level_name, level_rank, upgrade_threshold, min_upgrade_threshold, max_upgrade_threshold,
                    point_multiplier_basis_points, min_point_multiplier_basis_points, max_point_multiplier_basis_points,
                    effective_from, status, is_draft, updated_by, created_at, updated_at
                )
                VALUES (
                    :id, :level_code, :level_name, :level_rank, :upgrade_threshold, :min_upgrade_threshold, :max_upgrade_threshold,
                    :point_multiplier_basis_points, :min_point_multiplier_basis_points, :max_point_multiplier_basis_points,
                    :effective_from, 'active', TRUE, :updated_by, now(), now()
                )
                ON CONFLICT (level_code, is_draft) WHERE status = 'active' DO UPDATE SET
                    level_name = EXCLUDED.level_name,
                    level_rank = EXCLUDED.level_rank,
                    upgrade_threshold = EXCLUDED.upgrade_threshold,
                    min_upgrade_threshold = EXCLUDED.min_upgrade_threshold,
                    max_upgrade_threshold = EXCLUDED.max_upgrade_threshold,
                    point_multiplier_basis_points = EXCLUDED.point_multiplier_basis_points,
                    min_point_multiplier_basis_points = EXCLUDED.min_point_multiplier_basis_points,
                    max_point_multiplier_basis_points = EXCLUDED.max_point_multiplier_basis_points,
                    effective_from = EXCLUDED.effective_from,
                    updated_by = EXCLUDED.updated_by,
                    updated_at = now()
                RETURNING *
                """, new MapSqlParameterSource()
                .addValue("id", level.id())
                .addValue("level_code", level.levelCode())
                .addValue("level_name", level.levelName())
                .addValue("level_rank", level.levelRank())
                .addValue("upgrade_threshold", level.upgradeThreshold())
                .addValue("min_upgrade_threshold", level.minUpgradeThreshold())
                .addValue("max_upgrade_threshold", level.maxUpgradeThreshold())
                .addValue("point_multiplier_basis_points", level.pointMultiplierBasisPoints())
                .addValue("min_point_multiplier_basis_points", level.minPointMultiplierBasisPoints())
                .addValue("max_point_multiplier_basis_points", level.maxPointMultiplierBasisPoints())
                .addValue("effective_from", level.effectiveFrom())
                .addValue("updated_by", level.updatedBy()), this::mapMemberLevel);
    }

    @Override
    public List<CustomerMemberLevelRecord> listMemberLevels() {
        return jdbcTemplate.query("""
                SELECT * FROM customer_member_levels
                 WHERE status = 'active' AND NOT is_draft
                 ORDER BY level_rank ASC, id ASC
                """, this::mapMemberLevel);
    }

    @Override
    public CustomerCheckInTierRecord saveCheckInTier(CustomerCheckInTierRecord tier) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO customer_check_in_tiers (
                    id, project_id, streak_days, award_points, min_award_points, max_award_points, effective_from, status, is_draft, updated_by,
                    created_at, updated_at
                )
                VALUES (:id, :project_id, :streak_days, :award_points, :min_award_points, :max_award_points, :effective_from, 'active', TRUE, :updated_by,
                    now(), now())
                ON CONFLICT (COALESCE(project_id, '__global__'), streak_days, is_draft) WHERE status = 'active' DO UPDATE SET
                    award_points = EXCLUDED.award_points,
                    min_award_points = EXCLUDED.min_award_points,
                    max_award_points = EXCLUDED.max_award_points,
                    effective_from = EXCLUDED.effective_from,
                    updated_by = EXCLUDED.updated_by,
                    updated_at = now()
                RETURNING *
                """, new MapSqlParameterSource()
                .addValue("id", tier.id())
                .addValue("project_id", tier.projectId())
                .addValue("streak_days", tier.streakDays())
                .addValue("award_points", tier.awardPoints())
                .addValue("min_award_points", tier.minAwardPoints())
                .addValue("max_award_points", tier.maxAwardPoints())
                .addValue("effective_from", tier.effectiveFrom())
                .addValue("updated_by", tier.updatedBy()), this::mapCheckInTier);
    }

    @Override
    public List<CustomerCheckInTierRecord> listCheckInTiers(String projectId) {
        return jdbcTemplate.query("""
                SELECT * FROM customer_check_in_tiers
                 WHERE status = 'active' AND NOT is_draft
                   AND (project_id IS NOT DISTINCT FROM :project_id OR project_id IS NULL)
                 ORDER BY streak_days ASC, id ASC
                """, new MapSqlParameterSource("project_id", projectId), this::mapCheckInTier);
    }

    @Override
    public CustomerBirthdayRuleRecord saveBirthdayRule(CustomerBirthdayRuleRecord rule) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO customer_birthday_rules (
                    id, rule_name, window_type, multiplier_basis_points, min_multiplier_basis_points, max_multiplier_basis_points,
                    effective_from, status, is_draft, updated_by, created_at, updated_at
                )
                VALUES (:id, :rule_name, :window_type, :multiplier_basis_points, :min_multiplier_basis_points, :max_multiplier_basis_points,
                    :effective_from, 'active', TRUE, :updated_by, now(), now())
                ON CONFLICT (is_draft) WHERE status = 'active' DO UPDATE SET
                    rule_name = EXCLUDED.rule_name,
                    window_type = EXCLUDED.window_type,
                    multiplier_basis_points = EXCLUDED.multiplier_basis_points,
                    min_multiplier_basis_points = EXCLUDED.min_multiplier_basis_points,
                    max_multiplier_basis_points = EXCLUDED.max_multiplier_basis_points,
                    effective_from = EXCLUDED.effective_from,
                    updated_by = EXCLUDED.updated_by,
                    updated_at = now()
                RETURNING *
                """, new MapSqlParameterSource()
                .addValue("id", rule.id())
                .addValue("rule_name", rule.ruleName())
                .addValue("window_type", rule.windowType())
                .addValue("multiplier_basis_points", rule.multiplierBasisPoints())
                .addValue("min_multiplier_basis_points", rule.minMultiplierBasisPoints())
                .addValue("max_multiplier_basis_points", rule.maxMultiplierBasisPoints())
                .addValue("effective_from", rule.effectiveFrom())
                .addValue("updated_by", rule.updatedBy()), this::mapBirthdayRule);
    }

    @Override
    public Optional<CustomerMemberLevelRecord> findMemberLevelAt(String levelCode, Instant at) {
        return jdbcTemplate.query("SELECT * FROM customer_member_levels WHERE level_code = :level_code AND" + EVER_USED + "AND" + ConfigVersionAt.inForce(":at")
                        + " ORDER BY activated_at DESC NULLS LAST LIMIT 1",
                new MapSqlParameterSource("level_code", levelCode).addValue("at", timestampWithTimeZone(at)), this::mapMemberLevel).stream().findFirst();
    }

    @Override
    public Optional<CustomerBirthdayRuleRecord> findBirthdayRuleAt(Instant at) {
        return jdbcTemplate.query("SELECT * FROM customer_birthday_rules WHERE" + EVER_USED + "AND" + ConfigVersionAt.inForce(":at")
                        + " ORDER BY activated_at DESC NULLS LAST LIMIT 1",
                new MapSqlParameterSource("at", timestampWithTimeZone(at)), this::mapBirthdayRule).stream().findFirst();
    }

    @Override
    public List<MemberLevelVersion> listMemberLevelVersions() {
        return jdbcTemplate.query("SELECT * FROM customer_member_levels WHERE" + EVER_USED, (rs, rowNum) -> {
            CustomerMemberLevelRecord level = mapMemberLevel(rs, rowNum);
            return new MemberLevelVersion(level, nullableInstant(rs, "activated_at"), "active".equals(level.status()) ? null : level.updatedAt());
        });
    }

    @Override
    public CustomerCheckInRecord saveCheckIn(CustomerCheckInRecord checkIn, String tierId) {
        jdbcTemplate.update("""
                INSERT INTO customer_check_ins (
                    id, customer_id, check_in_date, streak, awarded_points, tier_id, source_terminal, created_at
                )
                VALUES (:id, :customer_id, :check_in_date, :streak, :awarded_points, :tier_id, :source_terminal, :created_at)
                ON CONFLICT (customer_id, check_in_date) DO NOTHING
                """, new MapSqlParameterSource()
                .addValue("id", checkIn.id())
                .addValue("customer_id", checkIn.customerId())
                .addValue("check_in_date", sqlDate(checkIn.checkInDate()))
                .addValue("streak", checkIn.streak())
                .addValue("awarded_points", checkIn.awardedPoints())
                .addValue("tier_id", tierId)
                .addValue("source_terminal", checkIn.sourceTerminal())
                .addValue("created_at", timestampWithTimeZone(checkIn.createdAt())));
        return checkIn;
    }

    @Override
    public Optional<CustomerCheckInRecord> findCheckIn(String customerId, java.time.LocalDate checkInDate) {
        return jdbcTemplate.query("""
                SELECT id, customer_id, check_in_date, streak, awarded_points, source_terminal, created_at
                  FROM customer_check_ins
                 WHERE customer_id = :customer_id AND check_in_date = :check_in_date
                """, Map.of("customer_id", customerId, "check_in_date", sqlDate(checkInDate)),
                this::mapCheckIn).stream().findFirst();
    }

    @Override
    public List<CustomerCheckInRecord> listCheckIns(String customerId) {
        return jdbcTemplate.query("""
                SELECT id, customer_id, check_in_date, streak, awarded_points, source_terminal, created_at
                  FROM customer_check_ins
                 WHERE customer_id = :customer_id
                 ORDER BY check_in_date DESC, id DESC
                """, Map.of("customer_id", customerId), this::mapCheckIn);
    }

    // ───────────────────────── P2 多综合体 project_id scoped 读通道 ─────────────────────────
    // 收紧租户隔离至 strict-0：以下方法以真实 project_id 列做行级过滤（`project_id = :project_id`），
    // 为多综合体就绪提供按 token scope 的 scoped 读取通道（AC-ISO-1，§4）。既有查询保持不变、向后兼容。

    @Override
    public List<CustomerMemberLevelRecord> listAllMemberLevels() {
        return jdbcTemplate.query("""
                SELECT * FROM customer_member_levels
                 WHERE NOT (is_draft AND status = 'inactive')
                 ORDER BY level_rank, level_code, effective_from DESC NULLS LAST, COALESCE(activated_at, updated_at) DESC, id
                """, this::mapMemberLevel);
    }

    public List<CustomerCheckInTierRecord> listCheckInTiersByProject(String projectId) {
        return jdbcTemplate.query("""
                SELECT * FROM customer_check_in_tiers
                 WHERE (project_id = :project_id OR project_id IS NULL) AND NOT (is_draft AND status = 'inactive')
                 ORDER BY streak_days, project_id NULLS FIRST, effective_from DESC NULLS LAST, COALESCE(activated_at, updated_at) DESC, id
                """, new MapSqlParameterSource("project_id", projectId), this::mapCheckInTier);
    }

    @Override
    public List<CustomerBirthdayRuleRecord> listAllBirthdayRules() {
        return jdbcTemplate.query("""
                SELECT * FROM customer_birthday_rules
                 WHERE NOT (is_draft AND status = 'inactive')
                 ORDER BY effective_from DESC NULLS LAST, COALESCE(activated_at, updated_at) DESC, id
                """, this::mapBirthdayRule);
    }

    private CustomerMemberLevelRecord mapMemberLevel(ResultSet rs, int rowNumber) throws SQLException {
        return new CustomerMemberLevelRecord(
                rs.getString("id"),
                rs.getString("level_code"),
                rs.getString("level_name"),
                rs.getInt("level_rank"),
                rs.getLong("upgrade_threshold"),
                rs.getObject("min_upgrade_threshold", Long.class),
                rs.getObject("max_upgrade_threshold", Long.class),
                rs.getInt("point_multiplier_basis_points"),
                rs.getObject("min_point_multiplier_basis_points", Integer.class),
                rs.getObject("max_point_multiplier_basis_points", Integer.class),
                rs.getObject("effective_from", java.time.LocalDate.class),
                rs.getString("status"),
                rs.getBoolean("is_draft"),
                rs.getString("updated_by"),
                nullableInstant(rs, "created_at"),
                nullableInstant(rs, "updated_at"));
    }

    private CustomerCheckInTierRecord mapCheckInTier(ResultSet rs, int rowNumber) throws SQLException {
        return new CustomerCheckInTierRecord(
                rs.getString("id"),
                rs.getString("project_id"),
                rs.getInt("streak_days"),
                rs.getLong("award_points"),
                rs.getObject("min_award_points", Long.class),
                rs.getObject("max_award_points", Long.class),
                rs.getObject("effective_from", java.time.LocalDate.class),
                rs.getString("status"),
                rs.getBoolean("is_draft"),
                rs.getString("updated_by"),
                nullableInstant(rs, "created_at"),
                nullableInstant(rs, "updated_at"));
    }

    private CustomerBirthdayRuleRecord mapBirthdayRule(ResultSet rs, int rowNumber) throws SQLException {
        return new CustomerBirthdayRuleRecord(
                rs.getString("id"),
                rs.getString("rule_name"),
                rs.getString("window_type"),
                rs.getInt("multiplier_basis_points"),
                rs.getObject("min_multiplier_basis_points", Integer.class),
                rs.getObject("max_multiplier_basis_points", Integer.class),
                rs.getObject("effective_from", java.time.LocalDate.class),
                rs.getString("status"),
                rs.getBoolean("is_draft"),
                rs.getString("updated_by"),
                nullableInstant(rs, "created_at"),
                nullableInstant(rs, "updated_at"));
    }

    private CustomerCheckInRecord mapCheckIn(ResultSet rs, int rowNumber) throws SQLException {
        return new CustomerCheckInRecord(
                rs.getString("id"),
                rs.getString("customer_id"),
                localDate(rs, "check_in_date"),
                rs.getInt("streak"),
                rs.getLong("awarded_points"),
                rs.getString("source_terminal"),
                nullableInstant(rs, "created_at"));
    }

    private java.sql.Date sqlDate(java.time.LocalDate date) {
        return date == null ? null : java.sql.Date.valueOf(date);
    }

    private java.time.LocalDate localDate(ResultSet rs, String column) throws SQLException {
        java.sql.Date value = rs.getDate(column);
        return value == null ? null : value.toLocalDate();
    }

    private String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception exception) {
            throw new IllegalStateException("customer token hashing unavailable", exception);
        }
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value == null ? Map.of() : value);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("customer JSON value is not serializable", exception);
        }
    }

    private Map<String, Object> readObjectMap(String value) {
        try {
            return value == null ? Map.of() : objectMapper.readValue(value, OBJECT_MAP_TYPE);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException("customer JSON payload is not readable", exception);
        }
    }

    // ---- V090 会员忠诚度 第2部分：储值 / 付费会员 / 积分转赠 ----

    private static final String STORED_VALUE_ACCOUNT_SELECT = """
            SELECT id, customer_id, project_id, merchant_id, balance_cent, status, created_at, updated_at, fund_ownership,
                   principal_cent, bonus_cent
              FROM customer_stored_value_accounts
            """;

    // B1d⑤：无 merchantId 的查找=综合体通用卡（merchant_id IS NULL），不得命中商户级卡。
    @Override
    public Optional<CustomerStoredValueAccountRecord> findStoredValueAccount(String customerId, String projectId) {
        return findStoredValueAccount(customerId, projectId, null);
    }

    @Override
    public Optional<CustomerStoredValueAccountRecord> findStoredValueAccountForUpdate(String customerId, String projectId) {
        return findStoredValueAccountForUpdate(customerId, projectId, null);
    }

    // B1d⑤ 卡范围查找：merchantId 非空=商户级卡（按 merchant_id 精确匹配）；为空=综合体通用卡（merchant_id IS NULL）。
    @Override
    public Optional<CustomerStoredValueAccountRecord> findStoredValueAccount(String customerId, String projectId, String merchantId) {
        return jdbcTemplate.query(STORED_VALUE_ACCOUNT_SELECT
                        + " WHERE customer_id = :customer_id AND project_id IS NOT DISTINCT FROM :project_id"
                        + " AND merchant_id IS NOT DISTINCT FROM :merchant_id",
                storedValueScopeParams(customerId, projectId, merchantId),
                this::mapStoredValueAccount).stream().findFirst();
    }

    @Override
    public Optional<CustomerStoredValueAccountRecord> findStoredValueAccountForUpdate(String customerId, String projectId, String merchantId) {
        return jdbcTemplate.query(STORED_VALUE_ACCOUNT_SELECT
                        + " WHERE customer_id = :customer_id AND project_id IS NOT DISTINCT FROM :project_id"
                        + " AND merchant_id IS NOT DISTINCT FROM :merchant_id FOR UPDATE",
                storedValueScopeParams(customerId, projectId, merchantId),
                this::mapStoredValueAccount).stream().findFirst();
    }

    private MapSqlParameterSource storedValueScopeParams(String customerId, String projectId, String merchantId) {
        return new MapSqlParameterSource()
                .addValue("customer_id", customerId)
                .addValue("project_id", projectId)
                .addValue("merchant_id", merchantId);
    }

    @Override
    public CustomerStoredValueAccountRecord saveStoredValueAccount(CustomerStoredValueAccountRecord account) {
        jdbcTemplate.update("""
                INSERT INTO customer_stored_value_accounts (
                    id, customer_id, project_id, merchant_id, balance_cent, status, created_at, updated_at, fund_ownership,
                    principal_cent, bonus_cent
                )
                VALUES (:id, :customer_id, :project_id, :merchant_id, :balance_cent, :status, :created_at, :updated_at, :fund_ownership,
                        :principal_cent, :bonus_cent)
                ON CONFLICT (id) DO UPDATE SET
                    balance_cent = EXCLUDED.balance_cent,
                    principal_cent = EXCLUDED.principal_cent,
                    bonus_cent = EXCLUDED.bonus_cent,
                    status = EXCLUDED.status,
                    updated_at = EXCLUDED.updated_at
                """, new MapSqlParameterSource()
                .addValue("id", account.id())
                .addValue("customer_id", account.customerId())
                .addValue("project_id", account.projectId())
                .addValue("merchant_id", account.merchantId())
                .addValue("balance_cent", account.balanceCent())
                .addValue("status", account.status())
                .addValue("created_at", timestampWithTimeZone(account.createdAt()))
                .addValue("updated_at", timestampWithTimeZone(account.updatedAt()))
                .addValue("fund_ownership", account.fundOwnership())
                .addValue("principal_cent", account.principalCent())
                .addValue("bonus_cent", account.bonusCent()));
        return account;
    }

    @Override
    public CustomerStoredValueTransactionRecord saveStoredValueTransaction(CustomerStoredValueTransactionRecord txn) {
        jdbcTemplate.update("""
                INSERT INTO customer_stored_value_transactions (
                    id, account_id, customer_id, txn_type, amount_cent, balance_after_cent,
                    payment_intent_id, reason, idempotency_key, created_at, paid_at, principal_cent, bonus_cent,
                    bonus_config_version_id
                )
                VALUES (
                    :id, :account_id, :customer_id, :txn_type, :amount_cent, :balance_after_cent,
                    :payment_intent_id, :reason, :idempotency_key, :created_at, :paid_at, :principal_cent, :bonus_cent,
                    :bonus_config_version_id
                )
                """, new MapSqlParameterSource()
                .addValue("principal_cent", txn.principalCent())
                .addValue("bonus_cent", txn.bonusCent())
                .addValue("bonus_config_version_id", txn.bonusConfigVersionId())
                .addValue("id", txn.id())
                .addValue("account_id", txn.accountId())
                .addValue("customer_id", txn.customerId())
                .addValue("txn_type", txn.txnType())
                .addValue("amount_cent", txn.amountCent())
                .addValue("balance_after_cent", txn.balanceAfterCent())
                .addValue("payment_intent_id", txn.paymentIntentId())
                .addValue("reason", txn.reason())
                .addValue("idempotency_key", txn.idempotencyKey())
                .addValue("created_at", timestampWithTimeZone(txn.createdAt()))
                .addValue("paid_at", timestampWithTimeZone(txn.paidAt())));
        return txn;
    }

    @Override
    public List<CustomerStoredValueTransactionRecord> listStoredValueTransactions(
            String customerId, String accountId, int page, int size) {
        return jdbcTemplate.query("""
                SELECT id, account_id, customer_id, txn_type, amount_cent, balance_after_cent,
                       payment_intent_id, reason, idempotency_key, created_at, paid_at, principal_cent, bonus_cent,
                       bonus_config_version_id
                  FROM customer_stored_value_transactions
                 WHERE customer_id = :customer AND account_id = :account
                 ORDER BY created_at DESC, id DESC LIMIT :size OFFSET :offset
                """, new MapSqlParameterSource().addValue("customer", customerId).addValue("account", accountId)
                .addValue("size", size).addValue("offset", (long) (page - 1) * size), this::mapStoredValueTransaction);
    }

    @Override
    public List<CustomerStoredValueTransactionView> listStoredValueTransactionViews(String customerId, String accountId, int page, int size) {
        return jdbcTemplate.query("""
                SELECT t.id, t.account_id, t.customer_id, t.txn_type, t.amount_cent, t.balance_after_cent, t.payment_intent_id, t.reason,
                       t.idempotency_key, t.created_at, t.paid_at, t.principal_cent, t.bonus_cent, t.original_txn_id,
                       CASE WHEN t.txn_type = 'topup' THEN COALESCE(b.payment_channel, fpi.channel, ct.payment_method) END AS payment_channel,
                       m.id AS merchant_id, m.merchant_name
                  FROM customer_stored_value_transactions t
                  LEFT JOIN customer_stored_value_accounts a ON a.id = t.account_id
                  LEFT JOIN stored_value_topup_batches b ON b.id = t.id
                  LEFT JOIN finance_payment_intents fpi ON fpi.id = t.payment_intent_id
                  LEFT JOIN stored_value_counter_topups ct ON ct.txn_id = t.id
                  LEFT JOIN ticket_payment_intents tpi ON tpi.id = t.id
                  LEFT JOIN ticket_orders o ON o.id = tpi.business_order_id
                  LEFT JOIN bar_bill_settlements bs ON t.txn_type = 'consume' AND a.merchant_id IS NULL
                        AND left(t.idempotency_key, 6) = 'barsv_' AND bs.id = 'settle_' || substr(t.idempotency_key, 7)
                  LEFT JOIN merchants m ON t.txn_type = 'consume' AND m.id = COALESCE(a.merchant_id, o.bar_id, bs.merchant_id)
                 WHERE t.customer_id = :customer AND t.account_id = :account
                 ORDER BY t.created_at DESC, t.id DESC LIMIT :size OFFSET :offset
                """, new MapSqlParameterSource().addValue("customer", customerId).addValue("account", accountId)
                .addValue("size", size).addValue("offset", (long) (page - 1) * size), (rs, n) -> new CustomerStoredValueTransactionView(
                rs.getString("id"), rs.getString("account_id"), rs.getString("customer_id"), rs.getString("txn_type"),
                rs.getLong("amount_cent"), rs.getLong("balance_after_cent"), rs.getString("payment_intent_id"), rs.getString("reason"),
                rs.getString("idempotency_key"), nullableInstant(rs, "created_at"), nullableInstant(rs, "paid_at"),
                rs.getLong("principal_cent"), rs.getLong("bonus_cent"), rs.getString("payment_channel"), rs.getString("merchant_id"),
                rs.getString("merchant_name"), rs.getString("original_txn_id")));
    }

    @Override
    public Optional<CustomerStoredValueTransactionRecord> findStoredValueTransactionByIdempotencyKey(String key) {
        if (key == null) {
            return Optional.empty();
        }
        return jdbcTemplate.query("""
                SELECT id, account_id, customer_id, txn_type, amount_cent, balance_after_cent,
                       payment_intent_id, reason, idempotency_key, created_at, paid_at, principal_cent, bonus_cent,
                       bonus_config_version_id
                  FROM customer_stored_value_transactions
                 WHERE idempotency_key = :key
                """, Map.of("key", key), this::mapStoredValueTransaction).stream().findFirst();
    }

    @Override
    public boolean storedValueTransactionExistsForPaymentIntent(String paymentIntentId) {
        if (paymentIntentId == null) {
            return false;
        }
        Integer count = jdbcTemplate.queryForObject("""
                SELECT COUNT(*) FROM customer_stored_value_transactions
                 WHERE payment_intent_id = :pi AND txn_type = 'topup'
                """, Map.of("pi", paymentIntentId), Integer.class);
        return count != null && count > 0;
    }

    // AUD-058 充值支付意图 ↔ 卡范围绑定（V284 stored_value_topup_intents）。
    @Override
    public int bindStoredValueTopupIntent(String paymentIntentId, String customerId, String projectId,
                                          String merchantId, Instant createdAt) {
        // AUD 复核 P1-1②：冲突即校验一致，不再 DO UPDATE 静默改绑。ON CONFLICT 时仅当已绑卡范围与本次完全一致才更新（返回 1=幂等放过），
        // 卡范围不同则 WHERE 不命中 → 更新 0 行，调用方据此抛 409。IS NOT DISTINCT FROM 兼容 project/merchant 为空。
        return jdbcTemplate.update("""
                INSERT INTO stored_value_topup_intents (payment_intent_id, customer_id, project_id, merchant_id, created_at)
                VALUES (:payment_intent_id, :customer_id, :project_id, :merchant_id, :created_at)
                ON CONFLICT (payment_intent_id) DO UPDATE SET
                    customer_id = EXCLUDED.customer_id
                 WHERE EXCLUDED.customer_id = stored_value_topup_intents.customer_id
                   AND EXCLUDED.project_id IS NOT DISTINCT FROM stored_value_topup_intents.project_id
                   AND EXCLUDED.merchant_id IS NOT DISTINCT FROM stored_value_topup_intents.merchant_id
                """, new MapSqlParameterSource()
                .addValue("payment_intent_id", paymentIntentId)
                .addValue("customer_id", customerId)
                .addValue("project_id", projectId)
                .addValue("merchant_id", merchantId)
                .addValue("created_at", timestampWithTimeZone(createdAt)));
    }

    @Override
    public Optional<StoredValueTopupIntentScope> findStoredValueTopupIntent(String paymentIntentId) {
        if (paymentIntentId == null) {
            return Optional.empty();
        }
        return jdbcTemplate.query("""
                SELECT payment_intent_id, customer_id, project_id, merchant_id
                  FROM stored_value_topup_intents
                 WHERE payment_intent_id = :payment_intent_id
                """, Map.of("payment_intent_id", paymentIntentId),
                (rs, rowNumber) -> new StoredValueTopupIntentScope(
                        rs.getString("payment_intent_id"),
                        rs.getString("customer_id"),
                        rs.getString("project_id"),
                        rs.getString("merchant_id"))).stream().findFirst();
    }

    // B1d⑤ phase3 商户级卡退款规则
    @Override
    public Optional<StoredValueMerchantRefundRuleRecord> findStoredValueMerchantRefundRule(String merchantId) {
        return jdbcTemplate.query("""
                SELECT merchant_id, refund_allowed, refund_ratio_bps, card_issuance_enabled, fund_ownership, created_at, updated_at,
                       consume_order
                  FROM stored_value_merchant_refund_rules WHERE merchant_id = :merchant_id
                """, new MapSqlParameterSource().addValue("merchant_id", merchantId),
                this::mapMerchantRefundRule).stream().findFirst();
    }

    @Override
    public StoredValueMerchantRefundRuleRecord saveStoredValueMerchantRefundRule(StoredValueMerchantRefundRuleRecord rule) {
        jdbcTemplate.update("""
                INSERT INTO stored_value_merchant_refund_rules (merchant_id, refund_allowed, refund_ratio_bps, card_issuance_enabled, fund_ownership, created_at, updated_at, consume_order)
                VALUES (:merchant_id, :refund_allowed, :refund_ratio_bps, :card_issuance_enabled, :fund_ownership, :created_at, :updated_at, :consume_order)
                ON CONFLICT (merchant_id) DO UPDATE SET
                    refund_allowed = EXCLUDED.refund_allowed,
                    refund_ratio_bps = EXCLUDED.refund_ratio_bps,
                    refund_rule_version = stored_value_merchant_refund_rules.refund_rule_version
                        + CASE WHEN (stored_value_merchant_refund_rules.refund_allowed, stored_value_merchant_refund_rules.refund_ratio_bps)
                                    IS DISTINCT FROM (EXCLUDED.refund_allowed, EXCLUDED.refund_ratio_bps) THEN 1 ELSE 0 END,
                    card_issuance_enabled = EXCLUDED.card_issuance_enabled,
                    fund_ownership = EXCLUDED.fund_ownership,
                    consume_order = EXCLUDED.consume_order,
                    updated_at = EXCLUDED.updated_at
                """, new MapSqlParameterSource()
                .addValue("consume_order", rule.consumeOrder() == null
                        ? StoredValueMerchantRefundRuleRecord.CONSUME_PRINCIPAL_FIRST : rule.consumeOrder())
                .addValue("merchant_id", rule.merchantId())
                .addValue("refund_allowed", rule.refundAllowed())
                .addValue("refund_ratio_bps", rule.refundRatioBps())
                .addValue("card_issuance_enabled", rule.cardIssuanceEnabled())
                .addValue("fund_ownership", rule.fundOwnership())
                .addValue("created_at", timestampWithTimeZone(rule.createdAt() == null ? java.time.Instant.now() : rule.createdAt()))
                .addValue("updated_at", timestampWithTimeZone(rule.updatedAt() == null ? java.time.Instant.now() : rule.updatedAt())));
        return rule;
    }

    private StoredValueMerchantRefundRuleRecord mapMerchantRefundRule(ResultSet rs, int rowNumber) throws SQLException {
        return new StoredValueMerchantRefundRuleRecord(
                rs.getString("merchant_id"),
                rs.getBoolean("refund_allowed"),
                rs.getInt("refund_ratio_bps"),
                rs.getBoolean("card_issuance_enabled"),
                rs.getString("fund_ownership"),
                nullableInstant(rs, "created_at"),
                nullableInstant(rs, "updated_at"),
                rs.getString("consume_order"));
    }

    // 第十八批第 11 条：储值充值赠送比例的生效版本（ticket_reward_config_versions；payload 由 TicketRewardConfigService 以驼峰键写入）。
    // 与会员等级参数同口径：已审批、批准不晚于生效、已到生效时间的最新一版。
    @Override
    public Optional<StoredValueBonusVersion> findEffectiveStoredValueBonus(String kind, String projectId, String merchantId, Instant at) {
        return jdbcTemplate.query("""
                SELECT id, (payload->>'fixedValue')::int AS bps
                  FROM ticket_reward_config_versions
                 WHERE kind = :kind
                   AND project_id IS NOT DISTINCT FROM :project_id
                   AND merchant_id IS NOT DISTINCT FROM :merchant_id
                   AND status = 'approved' AND approved_at <= effective_at AND effective_at <= :at
                 ORDER BY effective_at DESC LIMIT 1
                """, new MapSqlParameterSource().addValue("kind", kind).addValue("project_id", projectId)
                        .addValue("merchant_id", merchantId).addValue("at", timestampWithTimeZone(at)),
                (rs, n) -> new StoredValueBonusVersion(rs.getString("id"), rs.getInt("bps"))).stream().findFirst();
    }

    @Override
    public List<CustomerStoredValueAccountRecord> listStoredValueAccountsByCustomer(String customerId) {
        return jdbcTemplate.query(STORED_VALUE_ACCOUNT_SELECT
                        + " WHERE customer_id = :customer_id ORDER BY merchant_id NULLS FIRST, created_at",
                new MapSqlParameterSource().addValue("customer_id", customerId),
                this::mapStoredValueAccount);
    }

    private CustomerStoredValueAccountRecord mapStoredValueAccount(ResultSet rs, int rowNumber) throws SQLException {
        return new CustomerStoredValueAccountRecord(
                rs.getString("id"),
                rs.getString("customer_id"),
                rs.getString("project_id"),
                rs.getString("merchant_id"),
                rs.getLong("balance_cent"),
                rs.getString("status"),
                nullableInstant(rs, "created_at"),
                nullableInstant(rs, "updated_at"),
                rs.getString("fund_ownership"),
                rs.getLong("principal_cent"),
                rs.getLong("bonus_cent"));
    }

    // ---------- TK-19 / TK-20（V517）：充值批次、消费分摊、退款恢复、消费退款回冲 ----------

    @Override
    public StoredValueRouteFee findStoredValueRouteFee(String projectId, String channel) {
        // 与 JdbcSettlementBillRepository.findRouteFee 同口径（通路费层、生效、非草稿、项目特例 > 全局默认），只认该支付通路的专属配置；未配置 = (null, 0, null)。
        // 第十八批 CB 段第 396 条 396-R1（第十八批裁决 72「每单记录所用版本号」）：配置行、费率与版本号同一条查询取出。
        StoredValueRouteFee fee = jdbcTemplate.query("""
                SELECT id, fee_bps, version_no FROM channel_fee_configs
                 WHERE status = 'active' AND is_draft = FALSE AND fee_layer = 'route' AND channel = :channel
                   AND COALESCE(project_id, '__DEFAULT__') IN (COALESCE(:project_id, '__DEFAULT__'), '__DEFAULT__')
                 ORDER BY (project_id IS NOT NULL) DESC
                 LIMIT 1
                """, new MapSqlParameterSource().addValue("project_id", projectId).addValue("channel", channel),
                rs -> rs.next() ? new StoredValueRouteFee(rs.getString("id"), rs.getInt("fee_bps"), rs.getInt("version_no")) : null);
        return fee == null ? new StoredValueRouteFee(null, 0, null) : fee;
    }

    // 第十八批 EC 段第 467 条 467-R2（ENUM:86「每笔充值固化当时的……退款规则版本。」）：商户卡的退款规则在同一条语句里抄入，不会抄到别的版本；
    // 发卡商户没设过规则记版本 0、可退、10000（V176 默认）；通用卡三列为空。
    @Override
    public void saveStoredValueTopupBatch(StoredValueTopupBatchRecord batch) {
        jdbcTemplate.update("""
                INSERT INTO stored_value_topup_batches (id, account_id, customer_id, project_id, payment_channel, fee_bps,
                    fee_config_id, fee_config_version, principal_cent, remaining_principal_cent, paid_at,
                    refund_rule_version, refund_allowed, refund_ratio_bps)
                SELECT :id, a.id, :customer_id, :project_id, :payment_channel, :fee_bps,
                       :fee_config_id, :fee_config_version, :principal_cent, :remaining_principal_cent, :paid_at,
                       CASE WHEN a.merchant_id IS NOT NULL THEN COALESCE(r.refund_rule_version, 0) END,
                       CASE WHEN a.merchant_id IS NOT NULL THEN COALESCE(r.refund_allowed, TRUE) END,
                       CASE WHEN a.merchant_id IS NOT NULL THEN COALESCE(r.refund_ratio_bps, 10000) END
                  FROM customer_stored_value_accounts a
                  LEFT JOIN stored_value_merchant_refund_rules r ON r.merchant_id = a.merchant_id
                 WHERE a.id = :account_id
                """, new MapSqlParameterSource()
                .addValue("id", batch.id())
                .addValue("account_id", batch.accountId())
                .addValue("customer_id", batch.customerId())
                .addValue("project_id", batch.projectId())
                .addValue("payment_channel", batch.paymentChannel())
                .addValue("fee_bps", batch.feeBps())
                .addValue("fee_config_id", batch.feeConfigId())
                .addValue("fee_config_version", batch.feeConfigVersion(), java.sql.Types.INTEGER)
                .addValue("principal_cent", batch.principalCent())
                .addValue("remaining_principal_cent", batch.remainingPrincipalCent())
                .addValue("paid_at", timestampWithTimeZone(batch.paidAt())));
    }

    @Override
    public List<StoredValueTopupBatchRecord> listOpenStoredValueTopupBatchesForUpdate(String accountId) {
        return jdbcTemplate.query("""
                SELECT id, account_id, customer_id, project_id, payment_channel, fee_bps, fee_config_id, fee_config_version, principal_cent,
                       remaining_principal_cent, paid_at
                  FROM stored_value_topup_batches
                 WHERE account_id = :account_id AND remaining_principal_cent > 0
                 ORDER BY paid_at, id
                 FOR UPDATE
                """, Map.of("account_id", accountId), this::mapTopupBatch);
    }

    @Override
    public void addStoredValueTopupBatchRemaining(String batchId, long deltaCent) {
        jdbcTemplate.update("UPDATE stored_value_topup_batches SET remaining_principal_cent = remaining_principal_cent + :delta WHERE id = :id",
                new MapSqlParameterSource().addValue("delta", deltaCent).addValue("id", batchId));
    }

    @Override
    public void saveStoredValueConsumeAllocation(StoredValueConsumeAllocationRecord allocation) {
        jdbcTemplate.update("""
                INSERT INTO stored_value_consume_allocations (id, consume_txn_id, batch_id, principal_cent, restored_principal_cent,
                    fee_bps, fee_cent, created_at)
                VALUES (:id, :consume_txn_id, :batch_id, :principal_cent, :restored_principal_cent, :fee_bps, :fee_cent, :created_at)
                """, new MapSqlParameterSource()
                .addValue("id", allocation.id())
                .addValue("consume_txn_id", allocation.consumeTxnId())
                .addValue("batch_id", allocation.batchId())
                .addValue("principal_cent", allocation.principalCent())
                .addValue("restored_principal_cent", allocation.restoredPrincipalCent())
                .addValue("fee_bps", allocation.feeBps())
                .addValue("fee_cent", allocation.feeCent())
                .addValue("created_at", timestampWithTimeZone(allocation.createdAt())));
    }

    @Override
    public List<StoredValueConsumeAllocationRecord> listStoredValueConsumeAllocationsForUpdate(String consumeTxnId) {
        return jdbcTemplate.query("""
                SELECT id, consume_txn_id, batch_id, principal_cent, restored_principal_cent, fee_bps, fee_cent, created_at
                  FROM stored_value_consume_allocations
                 WHERE consume_txn_id = :consume_txn_id
                 ORDER BY created_at, id
                 FOR UPDATE
                """, Map.of("consume_txn_id", consumeTxnId), (rs, rowNumber) -> new StoredValueConsumeAllocationRecord(
                rs.getString("id"), rs.getString("consume_txn_id"), rs.getString("batch_id"), rs.getLong("principal_cent"),
                rs.getLong("restored_principal_cent"), rs.getInt("fee_bps"), rs.getLong("fee_cent"), nullableInstant(rs, "created_at")));
    }

    @Override
    public void addStoredValueAllocationRestored(String allocationId, long deltaCent) {
        jdbcTemplate.update("UPDATE stored_value_consume_allocations SET restored_principal_cent = restored_principal_cent + :delta WHERE id = :id",
                new MapSqlParameterSource().addValue("delta", deltaCent).addValue("id", allocationId));
    }

    @Override
    public void saveStoredValueConsumeRestoration(String id, String reversalTxnId, String allocationId, long principalCent,
                                                  int feeBps, long feeAdjustCent, Instant createdAt) {
        jdbcTemplate.update("""
                INSERT INTO stored_value_consume_restorations (id, reversal_txn_id, allocation_id, principal_cent, fee_bps, fee_adjust_cent, created_at)
                VALUES (:id, :reversal_txn_id, :allocation_id, :principal_cent, :fee_bps, :fee_adjust_cent, :created_at)
                """, new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("reversal_txn_id", reversalTxnId)
                .addValue("allocation_id", allocationId)
                .addValue("principal_cent", principalCent)
                .addValue("fee_bps", feeBps)
                .addValue("fee_adjust_cent", feeAdjustCent)
                .addValue("created_at", timestampWithTimeZone(createdAt)));
    }

    @Override
    public Optional<CustomerStoredValueTransactionRecord> findStoredValueTransactionByIdForUpdate(String id) {
        if (id == null) {
            return Optional.empty();
        }
        return jdbcTemplate.query("""
                SELECT id, account_id, customer_id, txn_type, amount_cent, balance_after_cent,
                       payment_intent_id, reason, idempotency_key, created_at, paid_at, principal_cent, bonus_cent,
                       bonus_config_version_id
                  FROM customer_stored_value_transactions
                 WHERE id = :id
                 FOR UPDATE
                """, Map.of("id", id), this::mapStoredValueTransaction).stream().findFirst();
    }

    @Override
    public CustomerStoredValueTransactionRecord saveStoredValueReversalTransaction(CustomerStoredValueTransactionRecord txn,
                                                                                   String originalTxnId) {
        jdbcTemplate.update("""
                INSERT INTO customer_stored_value_transactions (
                    id, account_id, customer_id, txn_type, amount_cent, balance_after_cent,
                    payment_intent_id, reason, idempotency_key, created_at, paid_at, principal_cent, bonus_cent, original_txn_id
                )
                VALUES (
                    :id, :account_id, :customer_id, :txn_type, :amount_cent, :balance_after_cent,
                    :payment_intent_id, :reason, :idempotency_key, :created_at, :paid_at, :principal_cent, :bonus_cent, :original_txn_id
                )
                """, new MapSqlParameterSource()
                .addValue("id", txn.id())
                .addValue("account_id", txn.accountId())
                .addValue("customer_id", txn.customerId())
                .addValue("txn_type", txn.txnType())
                .addValue("amount_cent", txn.amountCent())
                .addValue("balance_after_cent", txn.balanceAfterCent())
                .addValue("payment_intent_id", txn.paymentIntentId())
                .addValue("reason", txn.reason())
                .addValue("idempotency_key", txn.idempotencyKey())
                .addValue("created_at", timestampWithTimeZone(txn.createdAt()))
                .addValue("paid_at", timestampWithTimeZone(txn.paidAt()))
                .addValue("principal_cent", txn.principalCent())
                .addValue("bonus_cent", txn.bonusCent())
                .addValue("original_txn_id", originalTxnId));
        return txn;
    }

    @Override
    public long[] sumStoredValueReversals(String originalTxnId) {
        return jdbcTemplate.query("""
                SELECT COALESCE(SUM(principal_cent), 0) AS principal_cent, COALESCE(SUM(bonus_cent), 0) AS bonus_cent
                  FROM customer_stored_value_transactions
                 WHERE txn_type = 'consume_reversal' AND original_txn_id = :original
                """, Map.of("original", originalTxnId),
                rs -> rs.next() ? new long[] {rs.getLong("principal_cent"), rs.getLong("bonus_cent")} : new long[] {0L, 0L});
    }

    @Override
    public Optional<String> findStoredValueOriginalTxnId(String txnId) {
        return jdbcTemplate.query("SELECT original_txn_id FROM customer_stored_value_transactions WHERE id = :id",
                Map.of("id", txnId), (rs, n) -> rs.getString(1)).stream().filter(java.util.Objects::nonNull).findFirst();
    }

    @Override
    public void undoStoredValueRestorations(String reversalTxnId, String undoTxnId) {
        jdbcTemplate.update("""
                UPDATE stored_value_consume_allocations a SET restored_principal_cent = a.restored_principal_cent - r.principal_cent
                  FROM stored_value_consume_restorations r
                 WHERE r.reversal_txn_id = :id AND r.allocation_id = a.id
                """, Map.of("id", reversalTxnId));
        jdbcTemplate.update("""
                UPDATE stored_value_topup_batches b SET remaining_principal_cent = b.remaining_principal_cent - x.principal_cent
                  FROM (SELECT a.batch_id, SUM(r.principal_cent) AS principal_cent
                          FROM stored_value_consume_restorations r JOIN stored_value_consume_allocations a ON a.id = r.allocation_id
                         WHERE r.reversal_txn_id = :id GROUP BY a.batch_id) x
                 WHERE b.id = x.batch_id
                """, Map.of("id", reversalTxnId));
        jdbcTemplate.update("""
                INSERT INTO stored_value_consume_restorations (id, reversal_txn_id, allocation_id, principal_cent, fee_bps, fee_adjust_cent, created_at)
                SELECT 'svrest_' || gen_random_uuid(), t.id, r.allocation_id, -r.principal_cent, r.fee_bps, -r.fee_adjust_cent, t.created_at
                  FROM stored_value_consume_restorations r, customer_stored_value_transactions t
                 WHERE r.reversal_txn_id = :id AND t.id = :undo
                """, Map.of("id", reversalTxnId, "undo", undoTxnId));
    }

    private StoredValueTopupBatchRecord mapTopupBatch(ResultSet rs, int rowNumber) throws SQLException {
        return new StoredValueTopupBatchRecord(
                rs.getString("id"), rs.getString("account_id"), rs.getString("customer_id"), rs.getString("project_id"),
                rs.getString("payment_channel"), rs.getInt("fee_bps"), rs.getString("fee_config_id"),
                rs.getObject("fee_config_version", Integer.class), rs.getLong("principal_cent"),
                rs.getLong("remaining_principal_cent"), nullableInstant(rs, "paid_at"));
    }

    private CustomerStoredValueTransactionRecord mapStoredValueTransaction(ResultSet rs, int rowNumber) throws SQLException {
        return new CustomerStoredValueTransactionRecord(
                rs.getString("id"),
                rs.getString("account_id"),
                rs.getString("customer_id"),
                rs.getString("txn_type"),
                rs.getLong("amount_cent"),
                rs.getLong("balance_after_cent"),
                rs.getString("payment_intent_id"),
                rs.getString("reason"),
                rs.getString("idempotency_key"),
                nullableInstant(rs, "created_at"),
                nullableInstant(rs, "paid_at"),
                rs.getLong("principal_cent"),
                rs.getLong("bonus_cent"),
                rs.getString("bonus_config_version_id"));
    }

}
