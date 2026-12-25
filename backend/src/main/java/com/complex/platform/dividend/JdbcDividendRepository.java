package com.complex.platform.dividend;
// 文件版本：V0.19

import static com.complex.platform.common.jdbc.JdbcTimestamps.nullableInstant;
import static com.complex.platform.common.jdbc.JdbcTimestamps.timestampWithTimeZone;

import com.complex.platform.access.AuditDataWindow;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.dividend.DividendRecords.DividendPlanRecord;
import com.complex.platform.dividend.DividendRecords.DividendStatementLineRecord;
import com.complex.platform.dividend.DividendRecords.DividendStatementRecord;
import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.merchantexpense.MerchantExpenseRepository;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 持股分红 JDBC 仓储。计算单头只允许状态机/审批留痕列 UPDATE（金额列冻结）；
 * 明细行仅 INSERT（V140 append-only 触发器兜底）。三来源取数谓词见各方法注释。
 */
@Repository
class JdbcDividendRepository implements DividendRepository {

    private static final String PLAN_COLS =
            "id, merchant_id, principal_user_id, principal_name, platform_share_bps, period_type, "
            + "revenue_domains, include_inventory_cost, expense_types, effective_from, status, note, updated_by, "
            + "created_at, updated_at, "
            + "loss_carryforward_enabled, arrears_offset_enabled, payout_floor_enabled, payout_floor_bps, "
            + "payout_floor_fixed_cent, reserve_release_mode, reserve_release_delay_periods, principal_type, payout_pay_slot, "
            + "stop_requested, reason, review_id, decided_by, decided_at, period_min_months, period_max_months, "
            + "platform_share_min_bps, platform_share_max_bps";

    private static final String STMT_COLS =
            "id, merchant_id, plan_id, kind, period_label, period_start, period_end, principal_user_id, "
            + "platform_share_bps, tax_rate_bps, revenue_domains, include_inventory_cost, expense_types, "
            + "revenue_cent, cost_cent, expense_cent, net_profit_cent, distributable_cent, platform_share_cent, "
            + "principal_gross_cent, tax_cent, principal_net_cent, no_cost_basis_count, status, reject_reason, "
            + "ar_ap_item_id, computed_by, submitted_by, submitted_at, approved_by, approved_at, paid_by, paid_at, "
            + "created_at, updated_at, "
            + "loss_carryforward_enabled, loss_carryforward_in_cent, loss_carryforward_applied_cent, "
            + "loss_carryforward_after_cent, arrears_offset_cent, reserve_withheld_cent, payout_cent, "
            + "principal_type, custom_deduction_cent, legal_distributable_cent, period_tax_cent, "
            + "other_shareholders_gross_cent, rounding_residual_cent, tax_rate_version_id, loan_repayment_cent";

    private final NamedParameterJdbcTemplate jdbcTemplate;

    JdbcDividendRepository(NamedParameterJdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    private static List<String> splitCsv(String csv) {
        if (csv == null || csv.isBlank()) {
            return List.of();
        }
        return Arrays.stream(csv.split(",")).map(String::trim).filter(s -> !s.isEmpty()).toList();
    }

    private static String joinCsv(List<String> values) {
        return values == null ? "" : String.join(",", values);
    }

    private static LocalDate nullableDate(ResultSet rs, String column) throws SQLException {
        java.sql.Date date = rs.getDate(column);
        return date == null ? null : date.toLocalDate();
    }

    // ── 方案配置 ──────────────────────────────────────────────

    @Override
    public List<DividendPlanRecord> listPlans(String merchantId) {
        return jdbcTemplate.query(
                "SELECT " + PLAN_COLS + " FROM dividend_plans"
                        + " WHERE (:merchant_id IS NULL OR merchant_id = :merchant_id)"
                        + " ORDER BY created_at DESC, id",
                new MapSqlParameterSource().addValue("merchant_id", merchantId, Types.VARCHAR),
                this::mapPlan);
    }

    @Override
    public Optional<DividendPlanRecord> findPlanById(String id) {
        return jdbcTemplate.query("SELECT " + PLAN_COLS + " FROM dividend_plans WHERE id = :id",
                new MapSqlParameterSource("id", id), this::mapPlan).stream().findFirst();
    }

    @Override
    public Optional<DividendPlanRecord> findPlanInForce(String merchantId, LocalDate date) {
        return jdbcTemplate.query(
                "SELECT " + PLAN_COLS + " FROM dividend_plans WHERE merchant_id = :merchant_id"
                        + " AND status IN ('active', 'ended') AND effective_from <= :date ORDER BY effective_from DESC LIMIT 1",
                new MapSqlParameterSource().addValue("merchant_id", merchantId).addValue("date", date, Types.DATE),
                this::mapPlan).stream().filter(plan -> "active".equals(plan.status())).findFirst();
    }

    @Override
    public List<DividendPlanRecord> listPlansInForce(LocalDate date) {
        return jdbcTemplate.query(
                "SELECT * FROM (SELECT DISTINCT ON (merchant_id) " + PLAN_COLS + " FROM dividend_plans"
                        + " WHERE status IN ('active', 'ended') AND effective_from <= :date"
                        + " ORDER BY merchant_id, effective_from DESC) v WHERE status = 'active' ORDER BY merchant_id",
                new MapSqlParameterSource().addValue("date", date, Types.DATE), this::mapPlan);
    }

    @Override
    public boolean insertPlan(DividendPlanRecord plan) {
        try {
            return jdbcTemplate.update("""
                    INSERT INTO dividend_plans (
                        id, merchant_id, principal_user_id, principal_name, platform_share_bps,
                        period_type, revenue_domains, include_inventory_cost, expense_types, effective_from,
                        status, note, updated_by, created_at, updated_at,
                        loss_carryforward_enabled, arrears_offset_enabled, payout_floor_enabled,
                        payout_floor_bps, payout_floor_fixed_cent,
                        reserve_release_mode, reserve_release_delay_periods, principal_type, payout_pay_slot,
                        stop_requested, reason, review_id, decided_by, decided_at, period_min_months, period_max_months,
                        platform_share_min_bps, platform_share_max_bps)
                    VALUES (:id, :merchant_id, :principal_user_id, :principal_name, :platform_share_bps,
                            :period_type, :revenue_domains, :include_inventory_cost, :expense_types,
                            :effective_from, :status, :note, :updated_by, :created_at, :updated_at,
                            :loss_carryforward_enabled, :arrears_offset_enabled, :payout_floor_enabled,
                            :payout_floor_bps, :payout_floor_fixed_cent,
                            :reserve_release_mode, :reserve_release_delay_periods, :principal_type, :payout_pay_slot,
                            :stop_requested, :reason, :review_id, :decided_by, :decided_at, :period_min_months, :period_max_months,
                            :platform_share_min_bps, :platform_share_max_bps)
                    ON CONFLICT (id) DO NOTHING
                    """, planParams(plan)) > 0 && insertShareholders(plan);
        } catch (DuplicateKeyException conflict) {
            // 234-R1 uq_dividend_plans_effective（同商户同一生效起始日已有已批准版本）或 uq_dividend_plans_pending（同商户已有待审批版本）。
            return false;
        }
    }

    /** 234-R2 版本行的其他股东名单随版本行一起落（只插不删）。 */
    private boolean insertShareholders(DividendPlanRecord plan) {
        for (DividendRecords.DividendShareholderRecord item : plan.otherShareholders()) {
            jdbcTemplate.update("INSERT INTO dividend_plan_shareholders (id, plan_id, shareholder_name, shareholder_type, share_bps, sort_order)"
                    + " VALUES (:id, :plan_id, :shareholder_name, :shareholder_type, :share_bps, :sort_order)", new MapSqlParameterSource()
                    .addValue("id", item.id())
                    .addValue("plan_id", plan.id())
                    .addValue("shareholder_name", item.shareholderName())
                    .addValue("shareholder_type", item.shareholderType())
                    .addValue("share_bps", item.shareBps())
                    .addValue("sort_order", item.sortOrder()));
        }
        return true;
    }

    private List<DividendRecords.DividendShareholderRecord> listShareholders(String planId) {
        return jdbcTemplate.query("SELECT id, plan_id, shareholder_name, shareholder_type, share_bps, sort_order"
                        + " FROM dividend_plan_shareholders WHERE plan_id = :plan_id ORDER BY sort_order, id",
                new MapSqlParameterSource("plan_id", planId),
                (rs, n) -> new DividendRecords.DividendShareholderRecord(rs.getString("id"), rs.getString("plan_id"),
                        rs.getString("shareholder_name"), rs.getString("shareholder_type"), rs.getInt("share_bps"),
                        rs.getInt("sort_order")));
    }

    @Override
    public void setPlanReviewId(String id, String reviewId) {
        jdbcTemplate.update("UPDATE dividend_plans SET review_id = :review_id WHERE id = :id",
                new MapSqlParameterSource().addValue("id", id).addValue("review_id", reviewId));
    }

    @Override
    public int decidePlan(String id, String reviewId, String status, String decidedBy, Instant decidedAt) {
        return jdbcTemplate.update("UPDATE dividend_plans SET status = :status, decided_by = :decided_by, decided_at = :decided_at,"
                        + " updated_at = :decided_at WHERE id = :id AND status = 'pending_review' AND review_id = :review_id",
                new MapSqlParameterSource().addValue("id", id).addValue("review_id", reviewId).addValue("status", status)
                        .addValue("decided_by", decidedBy).addValue("decided_at", timestampWithTimeZone(decidedAt)));
    }

    private static MapSqlParameterSource planParams(DividendPlanRecord plan) {
        return new MapSqlParameterSource()
                .addValue("id", plan.id())
                .addValue("merchant_id", plan.merchantId())
                .addValue("principal_user_id", plan.principalUserId())
                .addValue("principal_name", plan.principalName(), Types.VARCHAR)
                .addValue("platform_share_bps", plan.platformShareBps())
                .addValue("period_type", plan.periodType())
                .addValue("revenue_domains", joinCsv(plan.revenueDomains()))
                .addValue("include_inventory_cost", plan.includeInventoryCost())
                .addValue("expense_types", joinCsv(plan.expenseTypes()))
                .addValue("effective_from", plan.effectiveFrom(), Types.DATE)
                .addValue("status", plan.status())
                .addValue("note", plan.note(), Types.VARCHAR)
                .addValue("updated_by", plan.updatedBy(), Types.VARCHAR)
                .addValue("created_at", timestampWithTimeZone(plan.createdAt()))
                .addValue("updated_at", timestampWithTimeZone(plan.updatedAt()))
                .addValue("loss_carryforward_enabled", plan.lossCarryforwardEnabled())
                .addValue("arrears_offset_enabled", plan.arrearsOffsetEnabled())
                .addValue("payout_floor_enabled", plan.payoutFloorEnabled())
                .addValue("payout_floor_bps", plan.payoutFloorBps())
                .addValue("payout_floor_fixed_cent", plan.payoutFloorFixedCent())
                .addValue("reserve_release_mode", plan.reserveReleaseMode())
                .addValue("reserve_release_delay_periods", plan.reserveReleaseDelayPeriods())
                .addValue("principal_type", plan.principalType())
                .addValue("payout_pay_slot", plan.payoutPaySlot(), Types.SMALLINT)
                .addValue("stop_requested", plan.stopRequested())
                .addValue("reason", plan.reason(), Types.VARCHAR)
                .addValue("review_id", plan.reviewId(), Types.VARCHAR)
                .addValue("decided_by", plan.decidedBy(), Types.VARCHAR)
                .addValue("decided_at", timestampWithTimeZone(plan.decidedAt()), Types.TIMESTAMP_WITH_TIMEZONE)
                .addValue("period_min_months", plan.periodMinMonths(), Types.SMALLINT)
                .addValue("period_max_months", plan.periodMaxMonths(), Types.SMALLINT)
                .addValue("platform_share_min_bps", plan.platformShareMinBps(), Types.INTEGER)
                .addValue("platform_share_max_bps", plan.platformShareMaxBps(), Types.INTEGER);
    }

    private DividendPlanRecord mapPlan(ResultSet rs, int rowNum) throws SQLException {
        // ponytail: 每行各一次子查询装填自定义扣除项与其他股东（N+1，方案数量小=每商户少量版本行，可接受）；
        // 若方案量级增大改批量 IN 装填。
        return new DividendPlanRecord(
                rs.getString("id"),
                rs.getString("merchant_id"),
                rs.getString("principal_user_id"),
                rs.getString("principal_name"),
                rs.getInt("platform_share_bps"),
                rs.getString("period_type"),
                splitCsv(rs.getString("revenue_domains")),
                rs.getBoolean("include_inventory_cost"),
                splitCsv(rs.getString("expense_types")),
                nullableDate(rs, "effective_from"),
                rs.getString("status"),
                rs.getString("note"),
                rs.getString("updated_by"),
                nullableInstant(rs, "created_at"),
                nullableInstant(rs, "updated_at"),
                rs.getBoolean("loss_carryforward_enabled"),
                rs.getBoolean("arrears_offset_enabled"),
                rs.getBoolean("payout_floor_enabled"),
                rs.getInt("payout_floor_bps"),
                rs.getLong("payout_floor_fixed_cent"),
                rs.getString("reserve_release_mode"),
                rs.getInt("reserve_release_delay_periods"),
                rs.getString("principal_type"),
                listCustomDeductions(rs.getString("id")),
                rs.getObject("payout_pay_slot", Integer.class),
                rs.getBoolean("stop_requested"),
                rs.getString("reason"),
                rs.getString("review_id"),
                rs.getString("decided_by"),
                nullableInstant(rs, "decided_at"),
                null,
                rs.getObject("period_min_months", Integer.class),
                rs.getObject("period_max_months", Integer.class),
                listShareholders(rs.getString("id")),
                rs.getObject("platform_share_min_bps", Integer.class),
                rs.getObject("platform_share_max_bps", Integer.class));
    }

    // ── V309 自定义扣除项 ──────────────────────────────────────

    @Override
    public List<DividendRecords.DividendCustomDeductionRecord> listCustomDeductions(String planId) {
        return jdbcTemplate.query("""
                SELECT id, plan_id, name, source_type, amount_cent, ratio_bps, ratio_basis, enabled, sort_order
                  FROM dividend_deduction_items
                 WHERE plan_id = :plan_id
                 ORDER BY sort_order, id
                """, new MapSqlParameterSource("plan_id", planId),
                (rs, n) -> new DividendRecords.DividendCustomDeductionRecord(
                        rs.getString("id"), rs.getString("plan_id"), rs.getString("name"),
                        rs.getString("source_type"), rs.getLong("amount_cent"), rs.getInt("ratio_bps"),
                        rs.getString("ratio_basis"), rs.getBoolean("enabled"), rs.getInt("sort_order")));
    }

    @Override
    public void replaceCustomDeductions(
            String planId, List<DividendRecords.DividendCustomDeductionRecord> items) {
        // 整表替换（先删后插）：配置类，历史单靠算式明细快照留痕，不受此重置影响。
        jdbcTemplate.update("DELETE FROM dividend_deduction_items WHERE plan_id = :plan_id",
                new MapSqlParameterSource("plan_id", planId));
        for (DividendRecords.DividendCustomDeductionRecord item : items) {
            jdbcTemplate.update("""
                    INSERT INTO dividend_deduction_items (
                        id, plan_id, name, source_type, amount_cent, ratio_bps, ratio_basis, enabled, sort_order)
                    VALUES (:id, :plan_id, :name, :source_type, :amount_cent, :ratio_bps, :ratio_basis,
                            :enabled, :sort_order)
                    """, new MapSqlParameterSource()
                    .addValue("id", item.id())
                    .addValue("plan_id", planId)
                    .addValue("name", item.name())
                    .addValue("source_type", item.sourceType())
                    .addValue("amount_cent", item.amountCent())
                    .addValue("ratio_bps", item.ratioBps())
                    .addValue("ratio_basis", item.ratioBasis())
                    .addValue("enabled", item.enabled())
                    .addValue("sort_order", item.sortOrder()));
        }
    }

    // ── 计算单 ────────────────────────────────────────────────

    private static final String STMT_FILTER_WHERE = """
             WHERE (:merchant_id IS NULL OR merchant_id = :merchant_id)
               AND (:kind IS NULL OR kind = :kind)
               AND (:period_label IS NULL OR period_label = :period_label)
               AND (:status IS NULL OR status = :status)
            """;

    @Override
    public PageResponse<DividendStatementRecord> pageStatements(
            String merchantId, String kind, String periodLabel, String status, int page, int pageSize,
            java.util.Collection<String> merchantIds) {
        if (merchantIds != null && merchantIds.isEmpty()) {
            return new PageResponse<>(List.of(), page, pageSize, 0L); // 459-R2：可触及项目里没有商户
        }
        // 459-R5（第十八批裁决 77）：划了时段的外审只列账期整段落在时段内的单（同 372-S3-R1）
        String where = (merchantIds == null ? STMT_FILTER_WHERE : STMT_FILTER_WHERE + "   AND merchant_id IN (:merchant_ids)")
                + AuditDataWindow.andPeriod("period_start", "period_end");
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("merchant_ids", merchantIds)
                .addValue("merchant_id", merchantId, Types.VARCHAR)
                .addValue("kind", kind, Types.VARCHAR)
                .addValue("period_label", periodLabel, Types.VARCHAR)
                .addValue("status", status, Types.VARCHAR)
                .addValue("limit", pageSize)
                .addValue("offset", (long) (page - 1) * pageSize);
        List<DividendStatementRecord> items = jdbcTemplate.query(
                "SELECT " + STMT_COLS + " FROM dividend_statements" + where
                        + " ORDER BY period_label DESC, merchant_id, created_at DESC LIMIT :limit OFFSET :offset",
                params, this::mapStatement);
        Long total = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM dividend_statements" + where, params, Long.class);
        return new PageResponse<>(items, page, pageSize, total == null ? 0L : total);
    }

    @Override
    public Optional<DividendStatementRecord> findStatementById(String id) {
        return jdbcTemplate.query("SELECT " + STMT_COLS + " FROM dividend_statements WHERE id = :id",
                new MapSqlParameterSource("id", id), this::mapStatement).stream().findFirst();
    }

    @Override
    public Optional<DividendStatementRecord> findActiveStatement(String merchantId, String kind, String periodLabel) {
        return jdbcTemplate.query(
                "SELECT " + STMT_COLS + " FROM dividend_statements"
                        + " WHERE merchant_id = :merchant_id AND kind = :kind AND period_label = :period_label"
                        + " AND status <> 'voided'",
                new MapSqlParameterSource()
                        .addValue("merchant_id", merchantId)
                        .addValue("kind", kind)
                        .addValue("period_label", periodLabel),
                this::mapStatement).stream().findFirst();
    }

    @Override
    public long priorLossCarryforwardCent(String merchantId, LocalDate periodStart) {
        // 该商户 period_start 之前最近一张已结正式单的结转链余额（无则 0）；draft/preview/voided 不计。
        Long balance = jdbcTemplate.query("""
                SELECT loss_carryforward_after_cent
                  FROM dividend_statements
                 WHERE merchant_id = :merchant_id AND kind = 'official'
                   AND status IN ('approved', 'paid')
                   AND period_end < :period_start
                 ORDER BY period_end DESC, created_at DESC
                 LIMIT 1
                """, new MapSqlParameterSource()
                        .addValue("merchant_id", merchantId)
                        .addValue("period_start", periodStart, Types.DATE),
                (rs, n) -> rs.getLong("loss_carryforward_after_cent")).stream().findFirst().orElse(0L);
        return balance == null ? 0L : balance;
    }

    @Override
    public void insertStatement(DividendStatementRecord s) {
        jdbcTemplate.update("""
                INSERT INTO dividend_statements (
                    id, merchant_id, plan_id, kind, period_label, period_start, period_end, principal_user_id,
                    platform_share_bps, tax_rate_bps, revenue_domains, include_inventory_cost, expense_types,
                    revenue_cent, cost_cent, expense_cent, net_profit_cent, distributable_cent, platform_share_cent,
                    principal_gross_cent, tax_cent, principal_net_cent, no_cost_basis_count, status, reject_reason,
                    ar_ap_item_id, computed_by, submitted_by, submitted_at, approved_by, approved_at, paid_by,
                    paid_at, created_at, updated_at,
                    loss_carryforward_enabled, loss_carryforward_in_cent, loss_carryforward_applied_cent,
                    loss_carryforward_after_cent, arrears_offset_cent, reserve_withheld_cent, payout_cent,
                    principal_type, custom_deduction_cent, legal_distributable_cent, period_tax_cent,
                    other_shareholders_gross_cent, rounding_residual_cent, tax_rate_version_id, loan_repayment_cent)
                VALUES (:id, :merchant_id, :plan_id, :kind, :period_label, :period_start, :period_end,
                    :principal_user_id, :platform_share_bps, :tax_rate_bps, :revenue_domains,
                    :include_inventory_cost, :expense_types, :revenue_cent, :cost_cent, :expense_cent,
                    :net_profit_cent, :distributable_cent, :platform_share_cent, :principal_gross_cent, :tax_cent,
                    :principal_net_cent, :no_cost_basis_count, :status, :reject_reason, :ar_ap_item_id,
                    :computed_by, NULL, NULL, NULL, NULL, NULL, NULL, :created_at, :updated_at,
                    :loss_carryforward_enabled, :loss_carryforward_in_cent, :loss_carryforward_applied_cent,
                    :loss_carryforward_after_cent, :arrears_offset_cent, :reserve_withheld_cent, :payout_cent,
                    :principal_type, :custom_deduction_cent, :legal_distributable_cent, :period_tax_cent,
                    :other_shareholders_gross_cent, :rounding_residual_cent, :tax_rate_version_id, :loan_repayment_cent)
                """, new MapSqlParameterSource()
                .addValue("id", s.id())
                .addValue("merchant_id", s.merchantId())
                .addValue("plan_id", s.planId())
                .addValue("kind", s.kind())
                .addValue("period_label", s.periodLabel())
                .addValue("period_start", s.periodStart(), Types.DATE)
                .addValue("period_end", s.periodEnd(), Types.DATE)
                .addValue("principal_user_id", s.principalUserId())
                .addValue("platform_share_bps", s.platformShareBps())
                .addValue("tax_rate_bps", s.taxRateBps())
                .addValue("revenue_domains", joinCsv(s.revenueDomains()))
                .addValue("include_inventory_cost", s.includeInventoryCost())
                .addValue("expense_types", joinCsv(s.expenseTypes()))
                .addValue("revenue_cent", s.revenueCent())
                .addValue("cost_cent", s.costCent())
                .addValue("expense_cent", s.expenseCent())
                .addValue("net_profit_cent", s.netProfitCent())
                .addValue("distributable_cent", s.distributableCent())
                .addValue("platform_share_cent", s.platformShareCent())
                .addValue("principal_gross_cent", s.principalGrossCent())
                .addValue("tax_cent", s.taxCent())
                .addValue("principal_net_cent", s.principalNetCent())
                .addValue("no_cost_basis_count", s.noCostBasisCount())
                .addValue("status", s.status())
                .addValue("reject_reason", s.rejectReason(), Types.VARCHAR)
                .addValue("ar_ap_item_id", s.arApItemId(), Types.VARCHAR)
                .addValue("computed_by", s.computedBy(), Types.VARCHAR)
                .addValue("created_at", timestampWithTimeZone(s.createdAt()))
                .addValue("updated_at", timestampWithTimeZone(s.updatedAt()))
                .addValue("loss_carryforward_enabled", s.lossCarryforwardEnabled())
                .addValue("loss_carryforward_in_cent", s.lossCarryforwardInCent())
                .addValue("loss_carryforward_applied_cent", s.lossCarryforwardAppliedCent())
                .addValue("loss_carryforward_after_cent", s.lossCarryforwardAfterCent())
                .addValue("arrears_offset_cent", s.arrearsOffsetCent())
                .addValue("reserve_withheld_cent", s.reserveWithheldCent())
                .addValue("payout_cent", s.payoutCent())
                .addValue("principal_type", s.principalType())
                .addValue("custom_deduction_cent", s.customDeductionCent())
                .addValue("legal_distributable_cent", s.legalDistributableCent(), Types.BIGINT)
                .addValue("period_tax_cent", s.periodTaxCent())
                .addValue("other_shareholders_gross_cent", s.otherShareholdersGrossCent())
                .addValue("rounding_residual_cent", s.roundingResidualCent())
                .addValue("tax_rate_version_id", s.taxRateVersionId(), Types.VARCHAR)
                .addValue("loan_repayment_cent", s.loanRepaymentCent()));
    }

    @Override
    public void insertLine(DividendStatementLineRecord line) {
        jdbcTemplate.update("""
                INSERT INTO dividend_statement_lines (
                    id, statement_id, merchant_id, seq, line_type, amount_cent, detail, created_at)
                VALUES (:id, :statement_id, :merchant_id, :seq, :line_type, :amount_cent, :detail, :created_at)
                """, new MapSqlParameterSource()
                .addValue("id", line.id())
                .addValue("statement_id", line.statementId())
                .addValue("merchant_id", line.merchantId())
                .addValue("seq", line.seq())
                .addValue("line_type", line.lineType())
                .addValue("amount_cent", line.amountCent())
                .addValue("detail", line.detail(), Types.VARCHAR)
                .addValue("created_at", timestampWithTimeZone(line.createdAt())));
    }

    @Override
    public List<DividendStatementLineRecord> listLines(String statementId, String merchantId) {
        return jdbcTemplate.query("""
                SELECT id, statement_id, merchant_id, seq, line_type, amount_cent, detail, created_at
                  FROM dividend_statement_lines
                 WHERE statement_id = :statement_id
                   AND (:merchant_id IS NULL OR merchant_id = :merchant_id)
                 ORDER BY seq
                """, new MapSqlParameterSource()
                        .addValue("statement_id", statementId)
                        .addValue("merchant_id", merchantId, Types.VARCHAR),
                (rs, n) -> new DividendStatementLineRecord(
                        rs.getString("id"), rs.getString("statement_id"), rs.getString("merchant_id"),
                        rs.getInt("seq"), rs.getString("line_type"), rs.getLong("amount_cent"),
                        rs.getString("detail"), nullableInstant(rs, "created_at")));
    }

    // ── 状态机列更新（金额列冻结：以下 UPDATE 只触状态/审批留痕列）──────────
    // C-1 资金安全：每条 UPDATE 带期望前态谓词——READ_COMMITTED 下 approve×reject 并发若无守卫，
    // 可造出「已驳回单挂着活应付」再重算重挂=同期双付。0 行由服务层抛 DIVIDEND_STATE_INVALID。

    @Override
    public int markVoided(String id, String actor, Instant now) {
        return jdbcTemplate.update("""
                UPDATE dividend_statements SET status = 'voided', voided_by = :actor, voided_at = :now,
                       updated_at = :now
                 WHERE id = :id AND status IN ('preview', 'draft', 'rejected')
                """, statusParams(id, actor, now));
    }

    @Override
    public int markSubmitted(String id, String actor, Instant now) {
        return jdbcTemplate.update("""
                UPDATE dividend_statements SET status = 'pending_review', submitted_by = :actor,
                       submitted_at = :now, updated_at = :now
                 WHERE id = :id AND status = 'draft'
                """, statusParams(id, actor, now));
    }

    @Override
    public int markApproved(String id, String actor, String arApItemId, Instant now) {
        return jdbcTemplate.update("""
                UPDATE dividend_statements SET status = 'approved', approved_by = :actor, approved_at = :now,
                       ar_ap_item_id = :ar_ap_item_id, updated_at = :now
                 WHERE id = :id AND status = 'pending_review'
                """, statusParams(id, actor, now).addValue("ar_ap_item_id", arApItemId, Types.VARCHAR));
    }

    @Override
    public int markRejected(String id, String actor, String reason, Instant now) {
        return jdbcTemplate.update("""
                UPDATE dividend_statements SET status = 'rejected', reject_reason = :reason,
                       rejected_by = :actor, rejected_at = :now, updated_at = :now
                 WHERE id = :id AND status = 'pending_review'
                """, statusParams(id, actor, now).addValue("reason", reason));
    }

    @Override
    public int markPaid(String id, String actor, Instant now) {
        return jdbcTemplate.update("""
                UPDATE dividend_statements SET status = 'paid', paid_by = :actor, paid_at = :now,
                       updated_at = :now
                 WHERE id = :id AND status = 'approved'
                """, statusParams(id, actor, now));
    }

    private static MapSqlParameterSource statusParams(String id, String actor, Instant now) {
        return new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("actor", actor, Types.VARCHAR)
                .addValue("now", timestampWithTimeZone(now));
    }

    private DividendStatementRecord mapStatement(ResultSet rs, int rowNum) throws SQLException {
        return new DividendStatementRecord(
                rs.getString("id"),
                rs.getString("merchant_id"),
                rs.getString("plan_id"),
                rs.getString("kind"),
                rs.getString("period_label"),
                nullableDate(rs, "period_start"),
                nullableDate(rs, "period_end"),
                rs.getString("principal_user_id"),
                rs.getInt("platform_share_bps"),
                rs.getInt("tax_rate_bps"),
                splitCsv(rs.getString("revenue_domains")),
                rs.getBoolean("include_inventory_cost"),
                splitCsv(rs.getString("expense_types")),
                rs.getLong("revenue_cent"),
                rs.getLong("cost_cent"),
                rs.getLong("expense_cent"),
                rs.getLong("net_profit_cent"),
                rs.getLong("distributable_cent"),
                rs.getLong("platform_share_cent"),
                rs.getLong("principal_gross_cent"),
                rs.getLong("tax_cent"),
                rs.getLong("principal_net_cent"),
                rs.getLong("no_cost_basis_count"),
                rs.getString("status"),
                rs.getString("reject_reason"),
                rs.getString("ar_ap_item_id"),
                rs.getString("computed_by"),
                rs.getString("submitted_by"),
                nullableInstant(rs, "submitted_at"),
                rs.getString("approved_by"),
                nullableInstant(rs, "approved_at"),
                rs.getString("paid_by"),
                nullableInstant(rs, "paid_at"),
                nullableInstant(rs, "created_at"),
                nullableInstant(rs, "updated_at"),
                rs.getBoolean("loss_carryforward_enabled"),
                rs.getLong("loss_carryforward_in_cent"),
                rs.getLong("loss_carryforward_applied_cent"),
                rs.getLong("loss_carryforward_after_cent"),
                rs.getLong("arrears_offset_cent"),
                rs.getLong("reserve_withheld_cent"),
                rs.getLong("payout_cent"),
                rs.getString("principal_type"),
                rs.getLong("custom_deduction_cent"),
                rs.getObject("legal_distributable_cent", Long.class),
                rs.getLong("period_tax_cent"),
                rs.getLong("other_shareholders_gross_cent"),
                rs.getLong("rounding_residual_cent"),
                rs.getString("tax_rate_version_id"),
                rs.getLong("loan_repayment_cent"));
    }

    // ── V304 发放保护线留存·释放 ──────────────────────────────

    @Override
    public boolean insertReserveRelease(DividendRecords.DividendReserveReleaseRecord release) {
        try {
            return jdbcTemplate.update("""
                    INSERT INTO dividend_reserve_releases (
                        id, statement_id, merchant_id, principal_user_id, reserve_cent, ar_ap_item_id,
                        trigger_type, released_by, released_at, note)
                    VALUES (:id, :statement_id, :merchant_id, :principal_user_id, :reserve_cent, :ar_ap_item_id,
                        :trigger_type, :released_by, :released_at, :note)
                    ON CONFLICT (statement_id) DO NOTHING
                    """, new MapSqlParameterSource()
                    .addValue("id", release.id())
                    .addValue("statement_id", release.statementId())
                    .addValue("merchant_id", release.merchantId())
                    .addValue("principal_user_id", release.principalUserId())
                    .addValue("reserve_cent", release.reserveCent())
                    .addValue("ar_ap_item_id", release.arApItemId())
                    .addValue("trigger_type", release.triggerType())
                    .addValue("released_by", release.releasedBy(), Types.VARCHAR)
                    .addValue("released_at", timestampWithTimeZone(release.releasedAt()))
                    .addValue("note", release.note(), Types.VARCHAR)) > 0;
        } catch (DuplicateKeyException conflict) {
            // uq_dividend_reserve_releases_statement：同一计算单已释放（并发兜底）。
            return false;
        }
    }

    private static final String RESERVE_LEDGER_WHERE = """
             WHERE s.kind = 'official' AND s.status IN ('approved', 'paid') AND s.reserve_withheld_cent > 0
               AND (:merchant_id IS NULL OR s.merchant_id = :merchant_id)
               AND (:released_filter IS NULL
                    OR (:released_filter = 'released' AND r.id IS NOT NULL)
                    OR (:released_filter = 'pending' AND r.id IS NULL))
            """;

    @Override
    public PageResponse<DividendRecords.DividendReserveLedgerRecord> pageReserveLedger(
            String merchantId, String releasedFilter, int page, int pageSize, java.util.Collection<String> merchantIds) {
        if (merchantIds != null && merchantIds.isEmpty()) {
            return new PageResponse<>(List.of(), page, pageSize, 0L); // 459-R2：可触及项目里没有商户
        }
        // 459-R5：划了时段的外审只列账期整段落在时段内的单
        String where = (merchantIds == null ? RESERVE_LEDGER_WHERE : RESERVE_LEDGER_WHERE + "   AND s.merchant_id IN (:merchant_ids)")
                + AuditDataWindow.andPeriod("s.period_start", "s.period_end");
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("merchant_ids", merchantIds)
                .addValue("merchant_id", merchantId, Types.VARCHAR)
                .addValue("released_filter", releasedFilter, Types.VARCHAR)
                .addValue("limit", pageSize)
                .addValue("offset", (long) (page - 1) * pageSize);
        List<DividendRecords.DividendReserveLedgerRecord> items = jdbcTemplate.query("""
                SELECT s.id AS statement_id, s.merchant_id, s.principal_user_id, s.period_label,
                       s.period_start, s.period_end, s.status AS statement_status, s.reserve_withheld_cent,
                       r.id AS release_id, r.trigger_type, r.released_by, r.released_at
                  FROM dividend_statements s
                  LEFT JOIN dividend_reserve_releases r ON r.statement_id = s.id
                """ + where + """
                 ORDER BY (r.id IS NOT NULL), s.period_label DESC, s.merchant_id LIMIT :limit OFFSET :offset
                """, params, this::mapReserveLedger);
        Long total = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM dividend_statements s
                  LEFT JOIN dividend_reserve_releases r ON r.statement_id = s.id
                """ + where, params, Long.class);
        return new PageResponse<>(items, page, pageSize, total == null ? 0L : total);
    }

    private DividendRecords.DividendReserveLedgerRecord mapReserveLedger(ResultSet rs, int rowNum)
            throws SQLException {
        boolean released = rs.getString("release_id") != null;
        return new DividendRecords.DividendReserveLedgerRecord(
                rs.getString("statement_id"),
                rs.getString("merchant_id"),
                rs.getString("principal_user_id"),
                rs.getString("period_label"),
                nullableDate(rs, "period_start"),
                nullableDate(rs, "period_end"),
                rs.getString("statement_status"),
                rs.getLong("reserve_withheld_cent"),
                released,
                rs.getString("trigger_type"),
                rs.getString("released_by"),
                nullableInstant(rs, "released_at"));
    }

    @Override
    public List<DividendRecords.DividendReserveReleaseCandidateRecord> listReserveReleaseCandidates() {
        return jdbcTemplate.query("""
                SELECT s.id AS statement_id, s.merchant_id, s.principal_user_id, s.reserve_withheld_cent,
                       s.period_end, p.period_type, p.reserve_release_mode, p.reserve_release_delay_periods
                  FROM dividend_statements s
                  JOIN dividend_plans p ON p.id = s.plan_id
                 WHERE s.kind = 'official' AND s.status IN ('approved', 'paid') AND s.reserve_withheld_cent > 0
                   AND NOT EXISTS (SELECT 1 FROM dividend_reserve_releases r WHERE r.statement_id = s.id)
                 ORDER BY s.period_end, s.id
                """, new MapSqlParameterSource(),
                (rs, n) -> new DividendRecords.DividendReserveReleaseCandidateRecord(
                        rs.getString("statement_id"),
                        rs.getString("merchant_id"),
                        rs.getString("principal_user_id"),
                        rs.getLong("reserve_withheld_cent"),
                        nullableDate(rs, "period_end"),
                        rs.getString("period_type"),
                        rs.getString("reserve_release_mode"),
                        rs.getInt("reserve_release_delay_periods")));
    }

    // ── 三来源期间取数 ─────────────────────────────────────────

    private long sumOrZero(String sql, MapSqlParameterSource params) {
        Long total = jdbcTemplate.queryForObject(sql, params, Long.class);
        return total == null ? 0L : total;
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.complex.platform.bar.BarRevenueSourceService barRevenueSources;
    @org.springframework.beans.factory.annotation.Autowired
    private com.complex.platform.common.BusinessDayResolver businessDays;
    @org.springframework.beans.factory.annotation.Autowired
    private FinanceRepository finance;

    @Override
    public long sumBarRevenueCent(String merchantId, Instant from, Instant to) {
        return sumBarRevenueCent(merchantId, from, to, false);
    }

    /** 159-R10：preview 为真时扣留数未定（尚未月结定格或历史无来源）的服务费行暂不计、不拦；商品收入来源未定照旧拦。 */
    @Override
    public long sumBarRevenueCent(String merchantId, Instant from, Instant to, boolean preview) {
        long amount = 0L;
        for (var row : barRevenueSources.completedCollections(merchantId, from, to)) {
            if (row.goodsRevenueCent() != null) amount = Math.addExact(amount, row.goodsRevenueCent());
            else if (!"payment_pending".equals(row.status())) {
                throw com.complex.platform.common.api.ApiException.conflict("BAR_REVENUE_PENDING", "酒吧收入来源尚待核实");
            }
        }
        // 上游窗口按方案商户的营业日生成；同口径还原期间日期，再按服务费原营业日归属。
        String bar = businessDays.barOfMerchant(merchantId);
        String project = bar == null ? businessDays.projectOfMerchant(merchantId) : null;
        for (var row : barRevenueSources.withheldServiceFees(merchantId,
                businessDays.businessDate(project, bar, from), businessDays.businessDate(project, bar, to.minusNanos(1)).plusDays(1))) {
            if (row.amountCent() == null) {
                if (preview) continue;
                throw com.complex.platform.common.api.ApiException.conflict("BAR_REVENUE_PENDING", "服务费尚未月结或来源已变化，不能确认分红");
            }
            amount = Math.addExact(amount, row.amountCent());
        }
        return amount;
    }

    @Override
    public long sumBarRefundCent(String merchantId, Instant from, Instant to) {
        long amount = 0L;
        for (var row : barRevenueSources.completedGoodsRefunds(merchantId, from, to)) {
            if (row.amountCent() == null) {
                throw com.complex.platform.common.api.ApiException.conflict("BAR_REVENUE_PENDING", "实际退款分项尚待核实，不能确认分红");
            }
            amount = Math.addExact(amount, row.amountCent());
        }
        return amount;
    }

    @Override
    public long sumTicketSettledCent(String merchantId, LocalDate periodStart, LocalDate periodEnd) {
        // 与结算域同一事实源：月度分账单（生产只由月结作业按平台口径每月一张）已确认后的该商户明细终额（带符号，跨月冲正自然净额）。
        return sumOrZero("""
                SELECT COALESCE(SUM(i.final_amount_cent), 0)
                  FROM settlement_items i
                  JOIN settlement_bills b ON b.id = i.bill_id
                 WHERE i.merchant_id = :merchant_id
                   AND b.status IN ('confirmed', 'settled')
                   AND b.period_start >= :period_start AND b.period_end <= :period_end
                """, new MapSqlParameterSource()
                        .addValue("merchant_id", merchantId)
                        .addValue("period_start", periodStart, Types.DATE)
                        .addValue("period_end", periodEnd, Types.DATE));
    }

    private static final String TICKET_RETRO = """
              FROM settlement_bill_retro_lines rl
              JOIN settlement_bills b ON b.id = rl.bill_id
             WHERE rl.merchant_id = :merchant_id AND rl.kind IN ('exclusive', 'pooled')
               AND b.status IN ('confirmed', 'settled')
               AND b.period_start >= :period_start AND b.period_end <= :period_end
            """;

    @Override
    public long sumTicketRetroCent(String merchantId, LocalDate periodStart, LocalDate periodEnd) {
        return sumOrZero("SELECT COALESCE(SUM(rl.amount_cent), 0)" + TICKET_RETRO, new MapSqlParameterSource()
                .addValue("merchant_id", merchantId).addValue("period_start", periodStart, Types.DATE)
                .addValue("period_end", periodEnd, Types.DATE));
    }

    @Override
    public String ticketRetroNote(String merchantId, LocalDate periodStart, LocalDate periodEnd) {
        java.util.Set<String> fees = new java.util.LinkedHashSet<>();
        java.util.Set<String> months = new java.util.TreeSet<>();
        java.util.Set<String> apps = new java.util.HashSet<>();
        jdbcTemplate.query("SELECT rl.application_id, a.fee_label, to_char(mo.original_month, 'YYYY-MM') AS month" + TICKET_RETRO.replace(
                        "WHERE", "JOIN settlement_config_retro_applications a ON a.id = rl.application_id"
                                + " JOIN settlement_bill_retro_line_months mo ON mo.line_id = rl.id WHERE") + " ORDER BY 2, 3",
                new MapSqlParameterSource().addValue("merchant_id", merchantId).addValue("period_start", periodStart, Types.DATE)
                        .addValue("period_end", periodEnd, Types.DATE), rs -> {
                    apps.add(rs.getString(1));
                    fees.add(rs.getString(2));
                    months.add(rs.getString(3));
                });
        return String.join("、", fees) + "，所属 " + String.join("、", months.stream().map(m -> {
            java.time.YearMonth ym = java.time.YearMonth.parse(m);
            return ym.getYear() + " 年 " + ym.getMonthValue() + " 月";
        }).toList()) + "，共 " + apps.size() + " 份";
    }

    @Override
    public long sumAmusementDomainSettledCent(String merchantId, LocalDate from, LocalDate to) {
        // 第十八批 BR 段 274-R1：与 357-R3 入账同一营业日口径（business_date），跨期撤销在撤销当期冲减；分红按经营主体取，商户在哪个综合体经营的都计入。
        return sumOrZero("""
                SELECT COALESCE(SUM(amount_cent), 0) FROM amusement_domain_settlement_lines
                 WHERE provider_merchant_id = :merchant_id AND business_date BETWEEN :from AND :to
                """, new MapSqlParameterSource()
                        .addValue("merchant_id", merchantId)
                        .addValue("from", from, Types.DATE)
                        .addValue("to", to, Types.DATE));
    }

    @Override
    public long sumForfeitedBarDepositCent(String merchantId, Instant from, Instant to) {
        // 第十八批 DQ 段第 620 条：同 JdbcFinanceRepository.listForfeitedBarDepositRows 口径（deposit_settlement='forfeited' 只由三条没收路径写，必为已付定金）。
        return sumOrZero("""
                SELECT COALESCE(SUM(deposit_amount_cent), 0) FROM bar_reservations
                 WHERE merchant_id = :merchant_id AND deposit_settlement = 'forfeited'
                   AND deposit_settled_at >= :from AND deposit_settled_at < :to
                """, new MapSqlParameterSource()
                        .addValue("merchant_id", merchantId)
                        .addValue("from", timestampWithTimeZone(from))
                        .addValue("to", timestampWithTimeZone(to)));
    }

    @Override
    public long sumCompletedServiceMgmtFeeCent(String merchantId, Instant from, Instant to) {
        return sumOrZero("""
                SELECT COALESCE(SUM(mgmt_fee_cent), 0) FROM service_orders
                 WHERE bar_id = :merchant_id AND status = 'completed'
                   AND completed_at >= :from AND completed_at < :to
                """, new MapSqlParameterSource()
                        .addValue("merchant_id", merchantId)
                        .addValue("from", timestampWithTimeZone(from))
                        .addValue("to", timestampWithTimeZone(to)));
    }

    @Override
    public long sumPassDrinkSettlementCent(String merchantId, List<String> months) {
        // 第十八批 DQ 段第 530 条：兑付挂的应付与冲正挂的对冲应收（FinanceBarReceivableLedgerService，台账所属月即酒吧营业日所在月）；追溯台账行另取，
        // 原单判法同开票清单 pds 组（不在 settlement_config_retro_ledger 的行）。
        return sumOrZero("""
                SELECT COALESCE(SUM(CASE a.direction WHEN 'payable' THEN a.amount_cent ELSE -a.amount_cent END), 0)
                  FROM ar_ap_items a
                 WHERE a.source_type = 'pass_drink_settlement' AND a.counterparty_id = :merchant_id
                   AND a.accounting_period IN (:months)
                   AND NOT EXISTS (SELECT 1 FROM settlement_config_retro_ledger rl WHERE rl.ar_ap_item_id = a.id)
                """, new MapSqlParameterSource()
                        .addValue("merchant_id", merchantId)
                        .addValue("months", months));
    }

    @Override
    public List<String> listUnconfirmedTicketSettlementMonths(List<String> months) {
        return months.stream().filter(month -> !Boolean.TRUE.equals(jdbcTemplate.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM settlement_bills
                                WHERE period_start = :month_start AND status IN ('confirmed', 'settled'))
                """, new MapSqlParameterSource("month_start", java.time.YearMonth.parse(month).atDay(1)),
                Boolean.class))).toList();
    }

    @org.springframework.beans.factory.annotation.Autowired
    private com.complex.platform.settlement.SingleBarServiceFeeService singleBarServiceFees;

    @Override
    public long sumSingleBarServiceFeeCent(String merchantId, LocalDate periodStart, LocalDate periodEnd) {
        return singleBarServiceFees.barTotal(merchantId, periodStart, periodEnd);
    }

    @Override
    public long sumSingleBarServiceFeeRetroIncludedCent(String merchantId, LocalDate periodStart, LocalDate periodEnd) {
        return singleBarServiceFees.barRetroIncluded(merchantId, periodStart, periodEnd);
    }

    @Override
    public List<ServiceFeeRetroLine> listSingleBarServiceFeeRetro(String merchantId, LocalDate periodStart, LocalDate periodEnd) {
        return singleBarServiceFees.barRetroLines(merchantId, periodStart, periodEnd).stream()
                .map(l -> new ServiceFeeRetroLine(l.billingMonth(), l.kind(), l.amountCent())).toList();
    }

    @Override
    public Optional<DividendRecords.DividendLegalConfirmationRecord> findLegalConfirmation(
            String merchantId, String periodLabel) {
        return jdbcTemplate.query("""
                SELECT id, merchant_id, period_label, legal_distributable_cent, tax_accounting_ref, resolution_ref,
                       note, confirmed_by, confirmed_at
                  FROM dividend_legal_confirmations
                 WHERE merchant_id = :merchant_id AND period_label = :period_label
                """, new MapSqlParameterSource()
                        .addValue("merchant_id", merchantId)
                        .addValue("period_label", periodLabel),
                (rs, n) -> new DividendRecords.DividendLegalConfirmationRecord(
                        rs.getString("id"), rs.getString("merchant_id"), rs.getString("period_label"),
                        rs.getLong("legal_distributable_cent"), rs.getString("tax_accounting_ref"),
                        rs.getString("resolution_ref"), rs.getString("note"), rs.getString("confirmed_by"),
                        nullableInstant(rs, "confirmed_at"))).stream().findFirst();
    }

    @Override
    public void upsertLegalConfirmation(DividendRecords.DividendLegalConfirmationRecord c) {
        jdbcTemplate.update("""
                INSERT INTO dividend_legal_confirmations (id, merchant_id, period_label, legal_distributable_cent,
                    tax_accounting_ref, resolution_ref, note, confirmed_by, confirmed_at)
                VALUES (:id, :merchant_id, :period_label, :legal_distributable_cent, :tax_accounting_ref,
                    :resolution_ref, :note, :confirmed_by, :confirmed_at)
                ON CONFLICT (merchant_id, period_label) DO UPDATE SET
                    legal_distributable_cent = EXCLUDED.legal_distributable_cent,
                    tax_accounting_ref = EXCLUDED.tax_accounting_ref,
                    resolution_ref = EXCLUDED.resolution_ref,
                    note = EXCLUDED.note,
                    confirmed_by = EXCLUDED.confirmed_by,
                    confirmed_at = EXCLUDED.confirmed_at
                """, new MapSqlParameterSource()
                .addValue("id", c.id())
                .addValue("merchant_id", c.merchantId())
                .addValue("period_label", c.periodLabel())
                .addValue("legal_distributable_cent", c.legalDistributableCent())
                .addValue("tax_accounting_ref", c.taxAccountingRef())
                .addValue("resolution_ref", c.resolutionRef())
                .addValue("note", c.note(), Types.VARCHAR)
                .addValue("confirmed_by", c.confirmedBy())
                .addValue("confirmed_at", timestampWithTimeZone(c.confirmedAt())));
    }

    @Override
    public List<DividendRecords.ExpenseTypeSumRecord> sumExpenseByType(
            String merchantId, List<String> months, List<String> expenseTypes) {
        if (months == null || months.isEmpty() || expenseTypes == null || expenseTypes.isEmpty()) {
            return List.of();
        }
        return jdbcTemplate.query("""
                SELECT expense_type, SUM(amount_cent) AS total_cent
                  FROM merchant_expense_entries
                 WHERE merchant_id = :merchant_id
                   AND period IN (:months)
                   AND expense_type IN (:expense_types)
                 GROUP BY expense_type
                 ORDER BY expense_type
                """, new MapSqlParameterSource()
                        .addValue("merchant_id", merchantId)
                        .addValue("months", months)
                        .addValue("expense_types", expenseTypes),
                (rs, n) -> new DividendRecords.ExpenseTypeSumRecord(
                        rs.getString("expense_type"), rs.getLong("total_cent")));
    }

    @Override
    public List<String> retroBadDebtLaborNotes(String merchantId, List<String> months) {
        if (months == null || months.isEmpty()) {
            return List.of();
        }
        return jdbcTemplate.query("""
                SELECT note, amount_cent FROM merchant_expense_entries
                 WHERE merchant_id = :merchant_id AND period IN (:months) AND source = 'auto_payroll'
                   AND (starts_with(id, 'mex_aru_') OR starts_with(id, 'mex_arv_'))
                 ORDER BY period, created_at, id
                """, new MapSqlParameterSource().addValue("merchant_id", merchantId).addValue("months", months),
                (rs, n) -> rs.getString("note") + new java.text.DecimalFormat("#,##0.00").format(
                        java.math.BigDecimal.valueOf(Math.abs(rs.getLong("amount_cent")), 2)) + " 元");
    }

    /** 210-R3 方案商户经营主体：同 210-R1 口径（生效绑定的运营主体，否则商户档案上的经营主体）。 */
    private static final String MERCHANT_ENTITY = "COALESCE((SELECT b.operation_entity_id FROM business_entity_bindings b"
            + " WHERE b.merchant_id = :merchant_id AND b.status = 'active' ORDER BY b.created_at DESC, b.id LIMIT 1),"
            + " (SELECT m.business_entity_id FROM merchants m WHERE m.id = :merchant_id))";

    private String merchantEntityId(String merchantId) {
        return jdbcTemplate.queryForObject("SELECT " + MERCHANT_ENTITY,
                new MapSqlParameterSource("merchant_id", merchantId), String.class);
    }

    /** 626-R1：q 是被申报 d 包住的同主体同税种另一条已生效登记（所属期首末月都落在 d 之内）。 */
    private static final String WITHIN_SETTLEMENT = "q.business_entity_id = d.business_entity_id AND q.tax_type = d.tax_type AND q.status = 'approved'"
            + " AND q.id <> d.id AND q.period_start_month >= d.period_start_month AND q.period_end_month <= d.period_end_month";

    /**
     * 626-R1（18DS 控制席判定第 1 点、JDS-23）：申报 d 是企业所得税年度汇算——企业所得税、所属期首末月在同一自然年、且包住同主体另一条已生效企业所得税登记
     * （年中开业或关店按实际经营期登记的也算；年内没有其他登记的整年申报不算）。
     */
    private static final String ANNUAL_SETTLEMENT = "(d.tax_type = 'corporate_income' AND left(d.period_start_month, 4) = left(d.period_end_month, 4)"
            + " AND EXISTS (SELECT 1 FROM entity_tax_declarations q WHERE " + WITHIN_SETTLEMENT + "))";

    /**
     * 第十八批 AR 段第 233 条 233-R3（BSM:1760「原期间已经关账、开票或申报的，只能在当前开放期间生成关联原期间的差异调整单」「所有税费一律计入税费成本」）：
     * 同一条 SQL 再 UNION ALL 已生效的 period_difference 差异调整单（同主体、计入月份落在本期内，按税种），每税种申报与调整单各成一行；调整单的 periods
     * 写成「原所属期 更正（差异调整单，计入 M）」。补提、冲回调整单与实缴登记不进（实缴不混入税费成本）。
     * 第十八批 DS 段第 626 条 626-R1（看-16「需要进行处理啊，只能扣一次啊，否则交不了啊」；18DS 控制席判定第 1 点「年度汇算只认企业所得税」；JDS-21、JDS-22、
     * JDS-23）：企业所得税年度汇算（{@link #ANNUAL_SETTLEMENT}）不按所属期末月整额计入（src0 排除），改为 src2：汇算批准当天（北京时间）所在月落在本期内的，
     * 计入「汇算申报额 − 年内已登记额（被包住的已生效企业所得税登记及其已生效差异调整单）」的差额，可正可负（负数即多退）；periods 写「所属期 年度汇算差额
     * （汇算申报 X 元 − 年内已登记 Y 元，计入 M）」。汇算自己的差异调整单照旧走 src1；其他税种照旧各条按末月整额计入。
     */
    @Override
    public List<DividendRecords.PeriodTaxSumRecord> sumEntityTaxByType(String merchantId, List<String> months) {
        return jdbcTemplate.query("SELECT tax_type, total_cent, periods FROM ("
                        + "SELECT tax_type, 0 AS src, SUM(declared_amount_cent) AS total_cent,"
                        + " string_agg(CASE WHEN period_start_month = period_end_month THEN period_start_month"
                        + " ELSE period_start_month || '～' || period_end_month END, '、' ORDER BY period_end_month, period_start_month) AS periods"
                        + " FROM entity_tax_declarations d WHERE status = 'approved' AND period_end_month IN (:months)"
                        + " AND business_entity_id = :business_entity_id AND NOT " + ANNUAL_SETTLEMENT + " GROUP BY tax_type"
                        + " UNION ALL SELECT tax_type, 1 AS src, SUM(amount_cent) AS total_cent,"
                        + " string_agg(CASE WHEN origin_period_start_month = origin_period_end_month THEN origin_period_start_month"
                        + " ELSE origin_period_start_month || '～' || origin_period_end_month END || ' 更正（差异调整单，计入 ' || accounting_month || '）',"
                        + " '、' ORDER BY accounting_month, origin_period_end_month, origin_period_start_month, id) AS periods"
                        + " FROM entity_tax_adjustments WHERE status = 'approved' AND kind = 'period_difference' AND accounting_month IN (:months)"
                        + " AND business_entity_id = :business_entity_id GROUP BY tax_type"
                        + " UNION ALL SELECT d.tax_type, 2 AS src, SUM(d.declared_amount_cent - w.within_cent) AS total_cent,"
                        + " string_agg(d.period_start_month || '～' || d.period_end_month || ' 年度汇算差额（汇算申报 '"
                        + " || to_char(d.declared_amount_cent / 100.0, 'FM999999999990.00') || ' 元 − 年内已登记 '"
                        + " || to_char(w.within_cent / 100.0, 'FM999999999990.00') || ' 元，计入 '"
                        + " || to_char(d.approved_at AT TIME ZONE 'Asia/Shanghai', 'YYYY-MM') || '）', '、' ORDER BY d.period_end_month, d.id) AS periods"
                        + " FROM entity_tax_declarations d CROSS JOIN LATERAL (SELECT COALESCE(SUM(q.declared_amount_cent"
                        + " + COALESCE((SELECT SUM(a.amount_cent) FROM entity_tax_adjustments a WHERE a.declaration_id = q.id AND a.status = 'approved'"
                        + " AND a.kind = 'period_difference'), 0)), 0) AS within_cent FROM entity_tax_declarations q WHERE " + WITHIN_SETTLEMENT + ") w"
                        + " WHERE d.status = 'approved' AND d.business_entity_id = :business_entity_id AND " + ANNUAL_SETTLEMENT
                        + " AND to_char(d.approved_at AT TIME ZONE 'Asia/Shanghai', 'YYYY-MM') IN (:months) GROUP BY d.tax_type) t ORDER BY tax_type, src",
                new MapSqlParameterSource().addValue("business_entity_id", merchantEntityId(merchantId)).addValue("months", months),
                (rs, n) -> new DividendRecords.PeriodTaxSumRecord(rs.getString("tax_type"), rs.getLong("total_cent"), rs.getString("periods")));
    }

    @Override
    public List<String> listMonthsWithoutApprovedTax(String merchantId, List<String> months) {
        return jdbcTemplate.queryForList("SELECT mon.ym FROM (SELECT unnest(ARRAY[:months]::text[]) AS ym) mon"
                        + " WHERE NOT EXISTS (SELECT 1 FROM entity_tax_declarations d WHERE d.status = 'approved'"
                        + " AND d.period_start_month <= mon.ym AND d.period_end_month >= mon.ym AND d.business_entity_id = :business_entity_id)"
                        + " ORDER BY mon.ym",
                new MapSqlParameterSource().addValue("business_entity_id", merchantEntityId(merchantId)).addValue("months", months), String.class);
    }

    @Override
    public List<String> listMonthsWithUnattachedContractFees(String merchantId, List<String> months) {
        java.util.Set<String> waiting = new java.util.TreeSet<>(jdbcTemplate.queryForList("""
                SELECT DISTINCT p.period FROM contract_fee_plans p
                  LEFT JOIN merchant_expense_entries e ON e.merchant_id = p.merchant_id AND e.period = p.period AND e.source_ref = p.ar_ap_item_id
                 WHERE p.merchant_id = :merchant_id AND p.period IN (:months) AND p.fee_type IN ('rent', 'property_fee')
                   AND CASE WHEN p.voided_at IS NULL THEN e.id IS NULL
                            ELSE e.id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM merchant_expense_entries r
                                                                   WHERE r.source_ref IN ('arap_void_' || p.id, e.id)) END
                UNION
                SELECT i.accounting_period FROM ar_ap_items i
                 WHERE i.merchant_id = :merchant_id AND i.accounting_period IN (:months) AND i.direction = 'receivable'
                   AND i.source_type = 'parking_credit_cost' AND i.amount_cent <> 0
                   AND NOT EXISTS (SELECT 1 FROM merchant_expense_entries e WHERE e.merchant_id = i.merchant_id AND e.source_ref = i.id)
                UNION
                SELECT to_char(v.cost_month, 'YYYY-MM') FROM parking_vouchers v
                 WHERE v.project_id IN (SELECT project_id FROM merchants WHERE id = :merchant_id) AND v.bar_id = :merchant_id
                   AND to_char(v.cost_month, 'YYYY-MM') IN (:months)
                   AND v.used_session_id IS NOT NULL AND v.settled_at IS NULL
                UNION
                SELECT b.period FROM property_fee_bills b
                 WHERE b.merchant_id = :merchant_id AND b.period IN (:months) AND b.amount_cent <> 0
                   AND NOT EXISTS (SELECT 1 FROM merchant_expense_entries e WHERE e.merchant_id = b.merchant_id AND e.source_ref = b.id)
                """, new MapSqlParameterSource().addValue("merchant_id", merchantId).addValue("months", months), String.class));
        for (String month : months) {
            if (!waiting.contains(month) && (refundNotDeducted(merchantId, YearMonth.parse(month)) || propertyFeeNotBilled(merchantId, YearMonth.parse(month)))) {
                waiting.add(month);
            }
        }
        return List.copyOf(waiting);
    }

    /** 第 1201 条：这个营业月退成的费用退款还有没冲进费用台账的；月窗同自动挂接（按综合体营业日），不一致会挂不上又一直拦。 */
    private boolean refundNotDeducted(String merchantId, YearMonth month) {
        String project = businessDays.soleProject();
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject("SELECT EXISTS (SELECT 1" + MerchantExpenseRepository.FEE_REFUNDS
                        + " AND i.merchant_id = :merchant_id AND NOT EXISTS (SELECT 1 FROM merchant_expense_entries e"
                        + " WHERE e.merchant_id = i.merchant_id AND e.source_ref = r.id))",
                new MapSqlParameterSource("merchant_id", merchantId)
                        .addValue("from", timestampWithTimeZone(businessDays.start(project, null, month.atDay(1))))
                        .addValue("to", timestampWithTimeZone(businessDays.end(project, null, month.atEndOfMonth()))), Boolean.class));
    }

    /**
     * 第 1207 条（BSM:1775、1759）：按单价收的物业费这个月能出还没出账。能不能出照出账名单的判法，出不了的（没单价、不在租、面积为 0 或没登记）不拦，
     * 拦了没有出路；合同写死物业费的只看合同计划。
     */
    private boolean propertyFeeNotBilled(String merchantId, YearMonth month) {
        return jdbcTemplate.queryForList("SELECT DISTINCT c.project_id FROM contracts c WHERE c.merchant_id = :merchant_id AND c.project_id IS NOT NULL"
                                + " AND NOT EXISTS (SELECT 1 FROM contract_fee_plans p WHERE p.merchant_id = c.merchant_id AND p.period = :period"
                                + " AND p.fee_type = 'property_fee' AND p.voided_at IS NULL)",
                        new MapSqlParameterSource("merchant_id", merchantId).addValue("period", month.toString()), String.class).stream()
                .filter(project -> finance.findEffectivePropertyFeeRate(project, month.toString()).filter(rate -> rate.ratePerSquareMeterCent() > 0).isPresent())
                .flatMap(project -> finance.propertyFeeLeases(project, month).stream())
                .anyMatch(shop -> shop.merchantId().equals(merchantId) && shop.billedSegments() == null && shop.problem() == null);
    }

    // ── V616 211-R1 整期暂不分红／暂缓分红登记 ──────────────────────
    private static final String HOLD_COLS = "id, merchant_id, period_label, hold_type, reason, negotiation_result,"
            + " recorded_by, recorded_at, lifted_by, lifted_at, lift_result";

    @Override
    public Optional<DividendRecords.DividendPeriodHoldRecord> findOpenHold(String merchantId, String periodLabel) {
        return jdbcTemplate.query("SELECT " + HOLD_COLS + " FROM dividend_period_holds"
                        + " WHERE merchant_id = :merchant_id AND period_label = :period_label AND lifted_at IS NULL",
                new MapSqlParameterSource().addValue("merchant_id", merchantId).addValue("period_label", periodLabel),
                this::mapHold).stream().findFirst();
    }

    @Override
    public Optional<DividendRecords.DividendPeriodHoldRecord> findHoldById(String id) {
        return jdbcTemplate.query("SELECT " + HOLD_COLS + " FROM dividend_period_holds WHERE id = :id",
                new MapSqlParameterSource("id", id), this::mapHold).stream().findFirst();
    }

    @Override
    public boolean insertHold(DividendRecords.DividendPeriodHoldRecord hold) {
        return jdbcTemplate.update("INSERT INTO dividend_period_holds (id, merchant_id, period_label, hold_type, reason,"
                        + " negotiation_result, recorded_by, recorded_at) VALUES (:id, :merchant_id, :period_label, :hold_type, :reason,"
                        + " :negotiation_result, :recorded_by, :recorded_at) ON CONFLICT DO NOTHING",
                new MapSqlParameterSource()
                        .addValue("id", hold.id())
                        .addValue("merchant_id", hold.merchantId())
                        .addValue("period_label", hold.periodLabel())
                        .addValue("hold_type", hold.holdType())
                        .addValue("reason", hold.reason())
                        .addValue("negotiation_result", hold.negotiationResult())
                        .addValue("recorded_by", hold.recordedBy())
                        .addValue("recorded_at", timestampWithTimeZone(hold.recordedAt()))) > 0;
    }

    @Override
    public int liftHold(String id, String actor, String liftResult, Instant now) {
        return jdbcTemplate.update("UPDATE dividend_period_holds SET lifted_by = :actor, lifted_at = :now, lift_result = :lift_result"
                        + " WHERE id = :id AND hold_type = 'defer' AND lifted_at IS NULL",
                new MapSqlParameterSource().addValue("id", id).addValue("actor", actor)
                        .addValue("now", timestampWithTimeZone(now)).addValue("lift_result", liftResult));
    }

    @Override
    public List<DividendRecords.DividendPeriodHoldRecord> listHolds() {
        return jdbcTemplate.query("SELECT " + HOLD_COLS + " FROM dividend_period_holds ORDER BY recorded_at DESC, id",
                new MapSqlParameterSource(), this::mapHold);
    }

    @Override
    public java.util.Map<String, LocalDate> closeoutClosedDates() {
        return jdbcTemplate.query("SELECT merchant_id, closed_business_date FROM dividend_closeouts WHERE status <> 'voided'", new MapSqlParameterSource(),
                        (rs, i) -> java.util.Map.entry(rs.getString(1), rs.getObject(2, LocalDate.class)))
                .stream().collect(java.util.stream.Collectors.toMap(java.util.Map.Entry::getKey, java.util.Map.Entry::getValue));
    }

    @Override
    public boolean hasUnverifiedCloseout(String merchantId) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject("SELECT EXISTS (SELECT 1 FROM dividend_closeouts WHERE merchant_id = :merchant"
                + " AND (status IN ('open', 'pending_review') OR exit_review_required))", new MapSqlParameterSource("merchant", merchantId), Boolean.class));
    }

    private DividendRecords.DividendPeriodHoldRecord mapHold(ResultSet rs, int rowNum) throws SQLException {
        return new DividendRecords.DividendPeriodHoldRecord(rs.getString("id"), rs.getString("merchant_id"),
                rs.getString("period_label"), rs.getString("hold_type"), rs.getString("reason"), rs.getString("negotiation_result"),
                rs.getString("recorded_by"), nullableInstant(rs, "recorded_at"), rs.getString("lifted_by"),
                nullableInstant(rs, "lifted_at"), rs.getString("lift_result"));
    }
}
