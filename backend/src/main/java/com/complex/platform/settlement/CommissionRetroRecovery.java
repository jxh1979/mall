package com.complex.platform.settlement;

// 文件版本：V0.03

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.staff.FormerPayer;
import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.access.staff.StaffService;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.Hashing;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.EvidenceAttachmentValidator;
import com.complex.platform.finance.ArApItemRecord;
import com.complex.platform.finance.ArApItemSourceRecord;
import com.complex.platform.finance.FinanceRepository;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.TreeSet;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DH 段第 395 条 EC-R1～EC-R5、EC-R10：卡座提成追溯扣回的唯一取数与记账件。
 *
 * <p>扣回有多少先扣多少、没扣完的下个月接着扣（已-6）：{@link #open} 给工资单列出这名员工还没扣完、没补完的追溯台账行（负额跨月一直带着，正额只在台账行所属月；
 * 已离职的不分月份）。工资行 source_id 第一次＝台账行编号，以后＝台账行编号＋'#'＋此前已扣分数，由 uq_payroll_consumed_source 挡住同一段重复扣。
 * 离职结算办完还没扣完的记成员工应收、财务去追（已-7）：{@link #bookReceivables}；作废冲回先冲掉还没收的应收（{@link #cancelReceivable}，2026-10-19 第 5 条只取消未付部分）。
 * 财务确认收不回的转坏账（EC-Q5a～EC-Q5a-10）：{@link #writeOff}，最高权限能撤（{@link #revokeWriteOff}）。凡要写这名员工的追溯台账行或改他的追收应收，
 * 都先取员工工资锁（staff-payroll:），与工资定格同一把锁。
 */
@Component
public class CommissionRetroRecovery {

    public static final String RECEIVABLE_SOURCE = "staff_retro_recovery";
    static final String UNCOLLECTIBLE_SOURCE = "staff_retro_uncollectible";
    static final String PENDING_CODE = "RETRO_RECOVERY_PENDING";
    private static final String LEDGER = "staff_commission_ledger";
    private static final String MANAGE = "finance.ar_ap.manage";

    /** 台账行剩余＝|金额|−|已进工资单|−已记成应收（或作废时已从应收取消的额）。 */
    private static final String PAID = "COALESCE((SELECT SUM(x.amount_cent) FROM staff_payroll_statement_lines x WHERE x.source_type = 'staff_commission_ledger'"
            + " AND (x.source_id = l.id OR starts_with(x.source_id, l.id || '#'))), 0)";
    private static final String BOOKED = "COALESCE((SELECT SUM(s.amount_cent) FROM ar_ap_item_sources s WHERE s.source_type = 'staff_commission_ledger'"
            + " AND s.source_id = l.id), 0)";
    /** 台账行（别名 l）所调提成当时进的那张工资单。 */
    private static final String ORIGIN = " LEFT JOIN LATERAL (SELECT s.id AS statement_id, s.payer_company_id AS payer,"
            + " COALESCE(e.entity_name, p.name, s.payer_company_id) AS payer_name, s.project_id, s.merchant_id, COALESCE(b.merchant_id, b.bar_id) AS bar"
            + " FROM settlement_config_retro_items i JOIN bar_commission_calculations c ON c.id = i.document_id JOIN bar_bills b ON b.id = c.bill_id"
            + " JOIN staff_payroll_statement_lines x ON x.source_type = 'bar_commission' AND x.source_id = c.id"
            + " JOIN staff_payroll_statements s ON s.id = x.statement_id AND s.payer_company_id IS NOT NULL"
            + " LEFT JOIN business_entities e ON e.id = s.payer_company_id LEFT JOIN projects p ON p.id = s.payer_company_id"
            + " WHERE i.phase = 'executed' AND i.document_type = 'bar_commission_calculation'"
            + " AND (i.adjustment_ref = split_part(l.id, '~', 1) OR i.reversal_ref = l.id) LIMIT 1) o ON TRUE";
    private static final String CHAIN = "WITH RECURSIVE chain AS (SELECT id FROM ar_ap_items WHERE id = :root"
            + " UNION SELECT i.id FROM ar_ap_items i JOIN chain c ON i.origin_item_id = c.id) ";

    private final NamedParameterJdbcTemplate jdbc;
    private final JdbcStaffRepository staff;
    private final FinanceRepository finance;
    private final RetroLedger ledger;
    private final BusinessDayResolver businessDays;
    private final AuditEventService audit;
    private final RetroNotices notices;
    private final IdempotencyService idempotency;
    private final AuthorizationService authorization;
    private final EvidenceAttachmentValidator attachments;
    private final InternalPayDayService payDays;
    private final PiiCipher pii;

    public CommissionRetroRecovery(NamedParameterJdbcTemplate jdbc, JdbcStaffRepository staff, FinanceRepository finance, RetroLedger ledger,
                                   BusinessDayResolver businessDays, AuditEventService audit, RetroNotices notices, IdempotencyService idempotency,
                                   AuthorizationService authorization, EvidenceAttachmentValidator attachments,
                                   InternalPayDayService payDays, PiiCipher pii) {
        this.jdbc = jdbc;
        this.staff = staff;
        this.finance = finance;
        this.ledger = ledger;
        this.businessDays = businessDays;
        this.audit = audit;
        this.notices = notices;
        this.idempotency = idempotency;
        this.authorization = authorization;
        this.attachments = attachments;
        this.payDays = payDays;
        this.pii = pii;
    }

    /** 一行还没扣完（负）或没补完（正）的追溯台账；origin 是当时发这笔提成的工资单，没发过为空。 */
    public record Open(String id, String applicationId, long amountCent, long takenCent, long remainingCent, String month, String note,
                       Instant createdAt, FormerPayer.Origin origin) {
        /** 第 889 条：当时发这笔提成的公司不是 payer（员工换了公司）才返回那张工资单。 */
        public FormerPayer.Origin formerPayer(String payer) {
            return origin == null || origin.payer().equals(payer) ? null : origin;
        }
    }

    /** 离职结算已办完：最后一张工资单、发薪公司、综合体、商户与办完时刻。 */
    public record SettledOff(String statementId, String payerCompanyId, String projectId, String merchantId, Instant settledAt) {
    }

    public record BadDebtRequest(String idempotencyKey, Long amountCent, String reason, List<String> evidenceAttachmentIds) {
    }

    public record RevokeRequest(String idempotencyKey) {
    }

    /** 转坏账记录（listStaffRetroBadDebts、createStaffRetroBadDebt、revokeStaffRetroBadDebt 返回）。 */
    public record BadDebt(String id, long amountCent, String reason, List<String> evidenceAttachmentIds, String confirmedByName,
                          Instant confirmedAt, String revokedByName, Instant revokedAt) {
    }

    /** 与工资定格同一把员工锁（可重入）。 */
    public void lock(String userId) {
        staff.lockPayrollEmployee(userId);
    }

    /** 最新一条档案已离职。 */
    public boolean departed(String userId) {
        List<String> status = jdbc.queryForList("SELECT employment_status FROM staff_profiles WHERE user_id = :u AND delete_status <> 'approved'"
                + " ORDER BY created_at DESC, id DESC LIMIT 1", Map.of("u", userId), String.class);
        return !status.isEmpty() && "departed".equals(status.getFirst());
    }

    /** 本月工资单要处理的追溯行：负额跨月带着、正额只在所属月；已离职的不分月份（EC-R1、EC-R2）。 */
    public List<Open> open(String userId, String month) {
        return rows(userId, month, departed(userId));
    }

    private List<Open> rows(String userId, String month, boolean all) {
        List<Open> rows = new ArrayList<>();
        jdbc.query("SELECT l.id, l.source_id, l.amount_cent, l.month, l.note, l.created_at, " + PAID + " AS paid, " + BOOKED + " AS booked, o.*"
                        + " FROM staff_commission_ledger l" + ORIGIN + " WHERE l.user_id = :u AND l.source_type = 'settlement_retro'"
                        + " AND (l.month = :m OR :all OR (l.amount_cent < 0 AND l.month < :m)) ORDER BY l.created_at, l.id",
                new MapSqlParameterSource().addValue("u", userId).addValue("m", month).addValue("all", all), rs -> {
                    long amount = rs.getLong("amount_cent");
                    long taken = Math.abs(rs.getLong("paid"));
                    long remaining = Math.abs(amount) - taken - rs.getLong("booked");
                    if (remaining > 0) {
                        rows.add(new Open(rs.getString("id"), rs.getString("source_id"), amount, taken, remaining, rs.getString("month"),
                                rs.getString("note"), rs.getTimestamp("created_at").toInstant(), rs.getString("statement_id") == null ? null
                                : new FormerPayer.Origin(rs.getString("statement_id"), rs.getString("payer"), rs.getString("payer_name"),
                                        rs.getString("project_id"), rs.getString("merchant_id"), rs.getString("bar"))));
                    }
                });
        return rows;
    }

    /** 工资单待处理文字（EC-R1）。 */
    public static String pendingText(long remainingCent, boolean departed) {
        return "卡座提成追溯扣回还剩 " + RetroText.money(remainingCent) + (departed ? "，离职结算扣不完的转成应收，由财务追" : "，下个月工资接着扣");
    }

    /** 离职结算办完没有（EC-R2 一）：离职生效后有一张月薪单或离职单落在离职那个月及以后（减 1 微秒认零点生效的前一月）。 */
    public Optional<SettledOff> settledOff(String userId) {
        if (!departed(userId)) {
            return Optional.empty();
        }
        return jdbc.query("""
                SELECT s.id, s.payer_company_id, s.project_id, s.merchant_id, GREATEST(s.closed_at, r.applied_at) AS settled_at
                  FROM (SELECT review_id, effective_at, applied_at FROM staff_employment_status_revisions
                         WHERE user_id = :u AND after_status = 'departed' AND applied_at IS NOT NULL
                         ORDER BY effective_at DESC, review_id DESC LIMIT 1) r
                  JOIN staff_payroll_statements s ON s.user_id = :u
                   AND (s.origin_event_id = r.review_id OR (s.statement_kind IN ('monthly', 'termination')
                        AND s.month >= to_char((r.effective_at - interval '1 microsecond') AT TIME ZONE 'Asia/Shanghai', 'YYYY-MM')))
                 ORDER BY s.closed_at DESC, s.id DESC LIMIT 1
                """, Map.of("u", userId), (rs, n) -> new SettledOff(rs.getString("id"), rs.getString("payer_company_id"), rs.getString("project_id"),
                rs.getString("merchant_id"), rs.getTimestamp("settled_at").toInstant())).stream().findFirst();
    }

    /**
     * 离职结算办完还没扣完的记成应收（EC-R2 三）：每份申请、每家欠款公司一条（第 889 条：换过公司的记在当时发这笔提成的公司名下）staff_retro_recovery 应收，往来对方＝员工账号、不挂商户；每行台账一条来源，
     * 建行晚于离职结算办完的用 arap_src_rx_（执行时已结算完、整笔直接记应收），其余 arap_src_rr_。幂等：全部靠剩余＞0 判。
     */
    public void bookReceivables(String userId, boolean preview) {
        lock(userId);
        SettledOff so = settledOff(userId).orElse(null);
        if (so == null) {
            return;
        }
        if (!preview) {
            com.complex.platform.access.staff.BarIncomeRecovery.book(jdbc.getJdbcTemplate(), finance, userId, so,
                    businessDays, staff);
        }
        Map<String, List<Open>> debts = new TreeMap<>();
        for (Open o : rows(userId, "0000-00", true)) {
            if (o.amountCent() < 0) {
                var former = o.formerPayer(so.payerCompanyId());
                debts.computeIfAbsent(o.applicationId() + "|" + (former == null ? "" : former.payer()), k -> new ArrayList<>()).add(o);
            }
        }
        if (debts.isEmpty()) {
            return;
        }
        Instant now = Instant.now();
        LocalDate today = businessDays.merchantBusinessDate(so.projectId(), null, now);
        String month = YearMonth.from(today).toString();
        LocalDate due = StaffService.nextInternalPayDayAfter(staff.internalSettlementPayDays(), today);
        String name = staffName(userId);
        for (List<Open> rows : debts.values()) {
            String application = rows.getFirst().applicationId();
            var former = rows.getFirst().formerPayer(so.payerCompanyId());
            String payer = former == null ? so.payerCompanyId() : former.payer();
            String project = former == null ? so.projectId() : former.project();
            long total = rows.stream().mapToLong(Open::remainingCent).sum();
            String sourceId = (former == null ? so.statementId() : former.statementId()) + ":" + Hashing.idempotencyCode(String.join(",",
                    new TreeSet<>(rows.stream().map(o -> o.id() + ":" + o.remainingCent()).toList())));
            var exec = new SettlementConfigRetroRecalculator.RetroExecution(application, null, CommissionRateRetroRecalculator.FEE_LABEL, now,
                    preview, today, month, 0, null, Map.of(), 0L, new SettlementConfigRetroRecalculator.RetroParties());
            String item = ledger.post(exec, new RetroLedger.Entry(application, "commission", -total, "employee", userId, null, project,
                    project, RECEIVABLE_SOURCE, sourceId, originMonths(application, userId, rows), month, due, "离职员工" + name + "的提成", null,
                    null, payer));
            for (Open o : rows) {
                String prefix = o.createdAt().isAfter(so.settledAt()) ? "arap_src_rx_" : "arap_src_rr_";
                finance.saveArApItemSource(new ArApItemSourceRecord(prefix + Hashing.idempotencyCode(item + "|" + o.id()), item, LEDGER, o.id(),
                        o.remainingCent(), now));
            }
            if (!preview) {
                audit.recordSuccess("staff.commission_retro.receivable_booked", "staff.payroll.manage", "ar_ap_item", item, null, null,
                        Map.of("user_id", userId, "application_id", application, "amount_cent", total, "statement_id", so.statementId()));
                notices.notifyCompanyFinance(application, payer, "离职员工" + name + "应退卡座提成 " + RetroText.money(total)
                        + "，已记成应收，请财务追收", "retro-receivable:" + item);
            }
        }
    }

    /** 这些台账行所调提成的原营业日月份。 */
    private List<String> originMonths(String application, String userId, List<Open> rows) {
        List<String> ids = rows.stream().map(o -> o.id().split("~")[0]).toList();
        TreeSet<String> months = new TreeSet<>();
        jdbc.query("SELECT adjustment_ref, business_date FROM settlement_config_retro_items WHERE application_id = :a AND phase = 'executed'"
                + " AND payee_user_id = :u AND adjustment_ref IS NOT NULL", Map.of("a", application, "u", userId), rs -> {
                    String ref = rs.getString("adjustment_ref");
                    if (ids.contains(ref) || ids.contains("scrv_" + Hashing.idempotencyCode(ref))) {
                        months.add(YearMonth.from(rs.getDate("business_date").toLocalDate()).toString());
                    }
                });
        return List.copyOf(months);
    }

    /**
     * 作废时冲减应收（EC-R2 五）：只取消还没收的部分，冲正行回指现行行、额不够的再追加重述行；冲正行的来源记本次作废冲回的台账行，那行只剩其余的由工资发回。
     */
    public void cancelReceivable(String originalLedgerId, String reversalLedgerId, long amountCent) {
        String code = Hashing.idempotencyCode(reversalLedgerId);
        String reversalId = "arap_rtx_" + code;
        if (exists(reversalId)) {
            return;
        }
        List<Map<String, Object>> sources = jdbc.queryForList("SELECT ar_ap_item_id, amount_cent FROM ar_ap_item_sources"
                + " WHERE source_type = 'staff_commission_ledger' AND source_id = :l"
                + " AND (starts_with(id, 'arap_src_rr_') OR starts_with(id, 'arap_src_rx_'))",
                Map.of("l", originalLedgerId));
        if (sources.isEmpty()) {
            return;
        }
        String root = (String) sources.getFirst().get("ar_ap_item_id");
        long contributed = ((Number) sources.getFirst().get("amount_cent")).longValue();
        ArApItemRecord rootItem = finance.findArApItemById(root).orElse(null);
        ArApItemRecord current = current(root).orElse(null);
        if (rootItem == null || current == null) {
            return;
        }
        long c = Math.min(Math.min(Math.abs(amountCent), contributed), current.unpaidAmountCent());
        if (c <= 0) {
            return;
        }
        Instant now = Instant.now();
        String month = month(rootItem.projectId(), now);
        String label = rootItem.displayLabel() == null ? null : rootItem.displayLabel().replaceAll("追溯(补付|追收)）$", "追溯冲回）");
        finance.appendArApItem(reversal(current, reversalId, "追溯冲回-" + code, month, label, now));
        if (current.amountCent() > c) {
            finance.appendArApItem(restated(current, "arap_rts_" + code, "追溯调整-" + code, current.amountCent() - c, current.paidAmountCent(),
                    current.unpaidAmountCent() - c, current.id(), month, current.displayLabel(), now));
        }
        finance.saveArApItemSource(new ArApItemSourceRecord("arap_src_" + reversalId, reversalId, LEDGER, reversalLedgerId, c, now));
        audit.recordSuccess("staff.commission_retro.receivable_cancelled", "staff.payroll.manage", "ar_ap_item", root, null, null,
                Map.of("original_ledger_id", originalLedgerId, "reversal_ledger_id", reversalLedgerId, "amount_cent", c,
                        "current_item_id", current.id()));
    }

    /** 工资定格之后（EC-R2 四 c）：扣不完的转应收；原公司多发少发的挂两家公司往来（第 889 条）；剩余为 0 的待处理结清。 */
    public void afterSettle(String userId, String statementId) {
        bookReceivables(userId, false);
        FormerPayer.book(jdbc.getJdbcTemplate(), finance, payDays, statementId);
        jdbc.update("UPDATE staff_payroll_pending_sources p SET status = 'resolved', resolved_statement_id = :s, resolved_at = clock_timestamp()"
                + " WHERE p.user_id = :u AND p.source_type = '" + PENDING_CODE + "' AND p.status = 'pending'"
                + " AND EXISTS (SELECT 1 FROM staff_commission_ledger l WHERE l.id = p.source_id AND abs(l.amount_cent) - abs(" + PAID + ") - " + BOOKED
                + " <= 0)", Map.of("s", statementId, "u", userId));
    }

    /** 已执行状态后那句去向（EC-R4 第 9 点、EC-R10 七）。 */
    public String settledNote(String applicationId) {
        List<String> months = jdbc.queryForList("SELECT DISTINCT month FROM staff_commission_ledger WHERE source_type = 'settlement_retro'"
                + " AND source_id = :a AND starts_with(id, 'scr_') ORDER BY month", Map.of("a", applicationId), String.class);
        if (months.isEmpty()) {
            return "";
        }
        StringBuilder text = new StringBuilder("（已多退少补，计入 ")
                .append(String.join("、", months.stream().map(m -> RetroText.month(YearMonth.parse(m))).toList())).append("工资");
        Map<String, Object> pending = jdbc.queryForMap("SELECT count(DISTINCT l.user_id) AS people, COALESCE(SUM(abs(l.amount_cent) - abs(" + PAID
                + ") - " + BOOKED + "), 0) AS cent FROM staff_commission_ledger l WHERE l.source_type = 'settlement_retro' AND l.source_id = :a"
                + " AND l.amount_cent < 0 AND abs(l.amount_cent) - abs(" + PAID + ") - " + BOOKED + " > 0"
                + " AND EXISTS (SELECT 1 FROM staff_payroll_pending_sources p WHERE p.source_type = '" + PENDING_CODE + "' AND p.source_id = l.id"
                + " AND p.status = 'pending')", Map.of("a", applicationId));
        long pendingCent = ((Number) pending.get("cent")).longValue();
        if (pendingCent > 0) {
            text.append("；还有 ").append(pending.get("people")).append(" 人 ").append(RetroText.money(pendingCent)).append("等以后工资接着扣");
        }
        List<Map<String, Object>> receivables = jdbc.queryForList("""
                SELECT i.counterparty_id, i.amount_cent,
                       COALESCE((SELECT SUM(b.amount_cent) FROM staff_retro_bad_debts b WHERE b.receivable_item_id = i.id AND b.revoked_at IS NULL), 0) AS bad
                  FROM ar_ap_items i JOIN settlement_config_retro_ledger r ON r.ar_ap_item_id = i.id
                 WHERE r.application_id = :a AND i.source_type = 'staff_retro_recovery' AND i.origin_item_id IS NULL
                """, Map.of("a", applicationId));
        TreeSet<String> owing = new TreeSet<>();
        TreeSet<String> written = new TreeSet<>();
        long owingCent = 0;
        long writtenCent = 0;
        for (Map<String, Object> row : receivables) {
            long bad = ((Number) row.get("bad")).longValue();
            long rest = ((Number) row.get("amount_cent")).longValue() - bad;
            if (rest > 0) {
                owing.add((String) row.get("counterparty_id"));
                owingCent += rest;
            }
            if (bad > 0) {
                written.add((String) row.get("counterparty_id"));
                writtenCent += bad;
            }
        }
        if (owingCent > 0) {
            text.append("；").append(owing.size()).append(" 人已离职结算、").append(RetroText.money(owingCent)).append("记成应收由财务追");
        }
        if (writtenCent > 0) {
            text.append("；").append(written.size()).append(" 人已离职、").append(RetroText.money(writtenCent)).append("已转坏账");
        }
        return text.append("）").toString();
    }

    /** 给员工的通知（EC-R4 第 10 点）：补、退各一句。 */
    public String noticeText(String applicationId, String userId) {
        List<Map<String, Object>> rows = jdbc.queryForList("SELECT amount_cent, month FROM staff_commission_ledger WHERE source_type = 'settlement_retro'"
                + " AND source_id = :a AND user_id = :u AND starts_with(id, 'scr_') ORDER BY created_at, id", Map.of("a", applicationId, "u", userId));
        if (rows.isEmpty()) {
            return null;
        }
        long pay = 0;
        long back = 0;
        TreeSet<String> payMonths = new TreeSet<>();
        for (Map<String, Object> row : rows) {
            long amount = ((Number) row.get("amount_cent")).longValue();
            if (amount > 0) {
                pay += amount;
            } else {
                back -= amount;
            }
            payMonths.add((String) row.get("month"));
        }
        String origin = String.join("、", jdbc.queryForList("SELECT DISTINCT to_char(business_date, 'YYYY-MM') AS m FROM settlement_config_retro_items"
                + " WHERE application_id = :a AND phase = 'executed' AND payee_user_id = :u AND impact_cent <> 0 ORDER BY m",
                Map.of("a", applicationId, "u", userId), String.class).stream().map(m -> RetroText.month(YearMonth.parse(m))).toList());
        String salary = String.join("、", payMonths.stream().map(m -> RetroText.month(YearMonth.parse(m))).toList()) + "工资";
        boolean departed = departed(userId);
        boolean settled = settledOff(userId).isPresent();
        List<String> parts = new ArrayList<>();
        String head = "卡座提成追溯：" + origin + "提成";
        if (pay > 0) {
            parts.add(head + "补 " + RetroText.money(pay) + (settled ? "，在补发工资里发" : "，计入 " + salary));
        }
        if (back > 0) {
            parts.add(settled ? head + "应退 " + RetroText.money(back) + "，已记成应收，由财务联系您"
                    : departed ? head + "扣回 " + RetroText.money(back) + "，在离职结算里扣，扣不完的记成应收"
                    : head + "扣回 " + RetroText.money(back) + "，从 " + salary + "里扣，当月不够的下个月接着扣");
        }
        return String.join("；", parts);
    }

    /** 逐笔调整记录去向（EC-R4 notes 七 8、EC-R10 七）：单据编号 → 计入几月工资／离职结算里扣／离职员工应收 单号（已转坏账）。 */
    public Map<String, String> destinations(String applicationId) {
        Map<String, String> out = new LinkedHashMap<>();
        jdbc.query("""
                SELECT i.document_id, l.user_id, l.month, l.amount_cent, r.item_no,
                       EXISTS (SELECT 1 FROM ar_ap_item_sources u JOIN staff_retro_bad_debts b ON b.reversal_item_id = u.ar_ap_item_id AND b.revoked_at IS NULL
                                WHERE u.source_type = 'staff_retro_uncollectible' AND u.source_id = l.id) AS bad
                  FROM settlement_config_retro_items i
                  JOIN staff_commission_ledger l ON l.id = i.adjustment_ref
                  LEFT JOIN ar_ap_item_sources x ON x.source_type = 'staff_commission_ledger' AND x.source_id = l.id
                       AND (starts_with(x.id, 'arap_src_rr_') OR starts_with(x.id, 'arap_src_rx_'))
                  LEFT JOIN ar_ap_items r ON r.id = x.ar_ap_item_id
                 WHERE i.application_id = :a AND i.phase = 'executed'
                 ORDER BY i.document_id
                """, Map.of("a", applicationId), rs -> {
                    String text;
                    if (rs.getString("item_no") != null) {
                        text = "离职员工应收 " + rs.getString("item_no") + (rs.getBoolean("bad") ? "（已转坏账）" : "");
                    } else if (rs.getLong("amount_cent") < 0 && departed(rs.getString("user_id"))) {
                        text = "离职结算里扣";
                    } else {
                        text = "计入 " + RetroText.month(YearMonth.parse(rs.getString("month"))) + "工资";
                    }
                    out.put(rs.getString("document_id"), text);
                });
        return out;
    }

    /** 沿 origin_item_id 上溯到原始行；找不到 404。 */
    public ArApItemRecord origin(String itemId) {
        ArApItemRecord item = finance.findArApItemById(itemId)
                .orElseThrow(() -> ApiException.notFound("AR_AP_ITEM_NOT_FOUND", "应收应付款项不存在或已被删除"));
        while (item.originItemId() != null) {
            item = finance.findArApItemById(item.originItemId())
                    .orElseThrow(() -> ApiException.notFound("AR_AP_ITEM_NOT_FOUND", "应收应付款项不存在或已被删除"));
        }
        return item;
    }

    /**
     * 转坏账（EC-R10 二）：调用前 Controller 已过权限与该应收的综合体范围闸。理由必填、附件可选、金额不超过现行未收；只有离职员工提成追收能转。
     * 先锁员工再定现行行（与作废冲回同一把锁），追加冲正行（与重述行），逐台账行从前往后摊。不审批、不看到期日、日结锁定也照转（新行不继承锁）。
     */
    @Transactional
    public BadDebt writeOff(ArApItemRecord root, BadDebtRequest request) {
        String key = request == null ? null : request.idempotencyKey();
        try {
            if (request == null || request.reason() == null || request.reason().isBlank()) {
                throw ApiException.badRequest("VALIDATION_FAILED", "请填写转坏账理由");
            }
            if (request.amountCent() == null || request.amountCent() <= 0) {
                throw ApiException.badRequest("VALIDATION_FAILED", "转坏账金额须大于 0");
            }
            List<String> evidence = request.evidenceAttachmentIds() == null ? List.of() : List.copyOf(request.evidenceAttachmentIds());
            if (!evidence.isEmpty()) {
                attachments.requireExisting(evidence, "evidence_attachment_ids");
            }
            if (!RECEIVABLE_SOURCE.equals(root.sourceType())) {
                throw ApiException.conflict("AR_AP_ITEM_BAD_DEBT_NOT_ALLOWED", "只有离职员工提成追收能转坏账");
            }
            return idempotency.execute("createStaffRetroBadDebt:" + root.id(), key, request, () -> book(root, request, evidence), BadDebt.class);
        } catch (ApiException error) {
            audit.recordFailure("staff.commission_retro.receivable_bad_debt_failed", MANAGE, "ar_ap_item", root.id(), null, key, error.code());
            throw error;
        }
    }

    private BadDebt book(ArApItemRecord root, BadDebtRequest request, List<String> evidence) {
        lock(root.counterpartyId());
        ArApItemRecord current = current(root.id())
                .orElseThrow(() -> ApiException.conflict("AR_AP_ITEM_REVERSED", "该应收应付已被冲正作废，请使用当前有效款项"));
        long w = request.amountCent();
        if (current.unpaidAmountCent() <= 0) {
            throw ApiException.conflict("AR_AP_ITEM_SETTLED", "该笔应收已结清");
        }
        if (w > current.unpaidAmountCent()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "转坏账金额超过未收金额");
        }
        String recordId = "srbd_" + Hashing.idempotencyCode(root.id() + "|" + request.idempotencyKey());
        String code = Hashing.idempotencyCode(recordId);
        Instant now = Instant.now();
        String month = month(root.projectId(), now);
        String label = root.displayLabel() + "（已转坏账 " + RetroText.money(unrevoked(root.id()) + w) + "）";
        String reversalId = "arap_rux_" + code;
        finance.appendArApItem(reversal(current, reversalId, "转坏账-" + code, month, label, now));
        if (current.amountCent() > w) {
            finance.appendArApItem(restated(current, "arap_rus_" + code, "追溯调整-" + code, current.amountCent() - w, current.paidAmountCent(),
                    current.unpaidAmountCent() - w, current.id(), month, label, now));
        }
        Map<String, Long> allocated = new LinkedHashMap<>();
        long left = w;
        for (Map<String, Object> row : jdbc.queryForList("""
                SELECT x.source_id, x.amount_cent AS booked
                  FROM ar_ap_item_sources x JOIN staff_commission_ledger l ON l.id = x.source_id
                 WHERE x.ar_ap_item_id = :root AND x.source_type = 'staff_commission_ledger'
                   AND (starts_with(x.id, 'arap_src_rr_') OR starts_with(x.id, 'arap_src_rx_'))
                 ORDER BY l.created_at, l.id
                """, Map.of("root", root.id()))) {
            if (left == 0) {
                break;
            }
            String ledgerId = (String) row.get("source_id");
            long cancelled = cancelledFrom(ledgerId);
            long already = jdbc.queryForObject("SELECT COALESCE(SUM(u.amount_cent), 0) FROM ar_ap_item_sources u JOIN staff_retro_bad_debts b"
                    + " ON b.reversal_item_id = u.ar_ap_item_id AND b.revoked_at IS NULL WHERE u.source_type = 'staff_retro_uncollectible'"
                    + " AND u.source_id = :l", Map.of("l", ledgerId), Long.class);
            long available = ((Number) row.get("booked")).longValue() - cancelled - already;
            long take = Math.min(left, Math.max(0, available));
            if (take > 0) {
                finance.saveArApItemSource(new ArApItemSourceRecord("arap_src_ru_" + Hashing.idempotencyCode(reversalId + "|" + ledgerId), reversalId,
                        UNCOLLECTIBLE_SOURCE, ledgerId, take, now));
                allocated.put(ledgerId, take);
                left -= take;
            }
        }
        String actor = authorization.currentActor().id();
        jdbc.update("INSERT INTO staff_retro_bad_debts (id, receivable_item_id, amount_cent, reason, evidence_attachment_ids, confirmed_by, confirmed_at,"
                + " reversal_item_id) VALUES (:id, :root, :amount, :reason, COALESCE(string_to_array(NULLIF(:ids, ''), ','), '{}'), :by, :at, :rev)",
                new MapSqlParameterSource().addValue("id", recordId).addValue("root", root.id()).addValue("amount", w)
                        .addValue("reason", request.reason().trim()).addValue("ids", String.join(",", evidence)).addValue("by", actor)
                        .addValue("at", Timestamp.from(now)).addValue("rev", reversalId));
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("bad_debt_id", recordId);
        metadata.put("current_item_id", current.id());
        metadata.put("amount_cent", w);
        metadata.put("allocations", allocated);
        metadata.put("reason", request.reason().trim());
        metadata.put("evidence_attachment_ids", evidence);
        audit.recordSuccess("staff.commission_retro.receivable_bad_debt", MANAGE, "ar_ap_item", root.id(), null, request.idempotencyKey(), metadata);
        return record(recordId);
    }

    /** 作废冲回时已从这行台账取消的应收额（冲正行 arap_rtx_ 上 scrv_ 来源）。 */
    private long cancelledFrom(String ledgerId) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(amount_cent), 0) FROM ar_ap_item_sources WHERE source_type = 'staff_commission_ledger'"
                + " AND starts_with(ar_ap_item_id, 'arap_rtx_') AND source_id = :s", Map.of("s", "scrv_" + Hashing.idempotencyCode(ledgerId)), Long.class);
    }

    /** 撤销转坏账（EC-R10 三）：只有最高权限（Controller 已判）；整条记录一起撤，应收恢复待收款。 */
    @Transactional
    public BadDebt revokeWriteOff(ArApItemRecord root, String badDebtId, RevokeRequest request) {
        String key = request == null ? null : request.idempotencyKey();
        try {
            return idempotency.execute("revokeStaffRetroBadDebt:" + badDebtId, key, request, () -> revoke(root, badDebtId), BadDebt.class);
        } catch (ApiException error) {
            audit.recordFailure("staff.commission_retro.receivable_bad_debt_revoke_failed", MANAGE, "ar_ap_item", root.id(), null, key, error.code());
            throw error;
        }
    }

    private BadDebt revoke(ArApItemRecord root, String badDebtId) {
        lock(root.counterpartyId());
        Map<String, Object> record = jdbc.queryForList("SELECT receivable_item_id, amount_cent, reversal_item_id, revoked_at FROM staff_retro_bad_debts"
                + " WHERE id = :id FOR UPDATE", Map.of("id", badDebtId)).stream().findFirst().orElse(null);
        if (record == null || !root.id().equals(record.get("receivable_item_id"))) {
            throw ApiException.notFound("AR_AP_BAD_DEBT_NOT_FOUND", "转坏账记录不存在");
        }
        if (record.get("revoked_at") != null) {
            throw ApiException.conflict("AR_AP_BAD_DEBT_REVOKED", "该笔转坏账已撤销");
        }
        long w = ((Number) record.get("amount_cent")).longValue();
        String code = Hashing.idempotencyCode(badDebtId);
        String restateNo = "追溯调整-" + Hashing.idempotencyCode(badDebtId + "|revoke");
        Instant now = Instant.now();
        String month = month(root.projectId(), now);
        long rest = unrevoked(root.id()) - w;
        String label = rest > 0 ? root.displayLabel() + "（已转坏账 " + RetroText.money(rest) + "）" : root.displayLabel();
        String restateId = "arap_rvs_" + code;
        ArApItemRecord current = current(root.id()).orElse(null);
        if (current != null) {
            finance.appendArApItem(reversal(current, "arap_rvx_" + code, "撤销转坏账-" + code, month, current.displayLabel(), now));
            finance.appendArApItem(restated(current, restateId, restateNo, current.amountCent() + w, current.paidAmountCent(),
                    current.unpaidAmountCent() + w, current.id(), month, label, now));
        } else {
            ArApItemRecord reversal = finance.findArApItemById((String) record.get("reversal_item_id")).orElseThrow();
            finance.appendArApItem(restated(reversal, restateId, restateNo, w, 0L, w, reversal.id(), month, label, now));
        }
        jdbc.update("UPDATE staff_retro_bad_debts SET revoked_by = :by, revoked_at = :at, revoke_item_id = :item WHERE id = :id AND revoked_at IS NULL",
                new MapSqlParameterSource().addValue("by", authorization.currentActor().id()).addValue("at", Timestamp.from(now))
                        .addValue("item", restateId).addValue("id", badDebtId));
        audit.recordSuccess("staff.commission_retro.receivable_bad_debt_revoked", MANAGE, "ar_ap_item", root.id(), null, null,
                Map.of("bad_debt_id", badDebtId, "amount_cent", w, "current_item_id", current == null ? "" : current.id()));
        return record(badDebtId);
    }

    /** 该应收链全部转坏账记录，按确认时间升序（EC-R10 四）。 */
    public List<BadDebt> listWriteOffs(ArApItemRecord root) {
        return jdbc.queryForList("SELECT id FROM staff_retro_bad_debts WHERE receivable_item_id = :root ORDER BY confirmed_at, id",
                Map.of("root", root.id()), String.class).stream().map(this::record).toList();
    }

    private BadDebt record(String id) {
        return jdbc.queryForObject("""
                SELECT b.id, b.amount_cent, b.reason, array_to_string(b.evidence_attachment_ids, ',') AS ids, b.confirmed_at, b.revoked_at,
                       (SELECT p.name FROM staff_profiles p WHERE p.user_id = b.confirmed_by ORDER BY p.created_at DESC LIMIT 1) AS confirmed_name,
                       (SELECT p.name FROM staff_profiles p WHERE p.user_id = b.revoked_by ORDER BY p.created_at DESC LIMIT 1) AS revoked_name,
                       b.revoked_by
                  FROM staff_retro_bad_debts b WHERE b.id = :id
                """, Map.of("id", id), (rs, n) -> {
                    String ids = rs.getString("ids");
                    Timestamp revokedAt = rs.getTimestamp("revoked_at");
                    return new BadDebt(rs.getString("id"), rs.getLong("amount_cent"), rs.getString("reason"),
                            ids == null || ids.isEmpty() ? List.of() : List.of(ids.split(",")), name(rs.getString("confirmed_name")),
                            rs.getTimestamp("confirmed_at").toInstant(), rs.getString("revoked_by") == null ? null : name(rs.getString("revoked_name")),
                            revokedAt == null ? null : revokedAt.toInstant());
                });
    }

    private String name(String stored) {
        String value = pii.decrypt(stored);
        return value == null || value.isBlank() ? "未登记姓名" : value;
    }

    /** 本链未撤销的转坏账合计。 */
    private long unrevoked(String root) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(amount_cent), 0) FROM staff_retro_bad_debts WHERE receivable_item_id = :r AND revoked_at IS NULL",
                Map.of("r", root), Long.class);
    }

    /** 链上的现行行：没有派生行回指、不是冲正行；加行锁。 */
    private Optional<ArApItemRecord> current(String root) {
        List<String> ids = jdbc.queryForList(CHAIN + "SELECT i.id FROM ar_ap_items i JOIN chain c ON c.id = i.id WHERE i.status <> 'reversed'"
                + " AND NOT EXISTS (SELECT 1 FROM ar_ap_items d WHERE d.origin_item_id = i.id) ORDER BY i.created_at DESC, i.id DESC",
                Map.of("root", root), String.class);
        return ids.isEmpty() ? Optional.empty() : finance.findArApItemByIdForUpdate(ids.getFirst());
    }

    private static ArApItemRecord reversal(ArApItemRecord current, String id, String itemNo, String month, String label, Instant now) {
        return new ArApItemRecord(id, itemNo, current.direction(), current.counterpartyId(), current.sourceType(), current.sourceId(),
                -current.amountCent(), -current.paidAmountCent(), -current.unpaidAmountCent(), current.currency(), current.dueDate(), month,
                "reversed", now, now, current.merchantId(), current.projectId(), current.id(), null, label);
    }

    private static ArApItemRecord restated(ArApItemRecord base, String id, String itemNo, long amount, long paid, long unpaid, String origin,
                                           String month, String label, Instant now) {
        String status = unpaid == 0 ? "settled" : paid > 0 ? "partial_paid" : "pending_collection";
        return new ArApItemRecord(id, itemNo, base.direction(), base.counterpartyId(), base.sourceType(), base.sourceId(), amount, paid, unpaid,
                base.currency(), base.dueDate(), month, status, now, now, base.merchantId(), base.projectId(), origin, null, label);
    }

    /** 此刻所属该综合体营业日的月。 */
    private String month(String projectId, Instant now) {
        return YearMonth.from(businessDays.merchantBusinessDate(projectId, null, now)).toString();
    }

    private boolean exists(String id) {
        return !jdbc.queryForList("SELECT 1 FROM ar_ap_items WHERE id = :id", Map.of("id", id), Integer.class).isEmpty();
    }

    private String staffName(String userId) {
        List<String> names = jdbc.queryForList("SELECT name FROM staff_profiles WHERE user_id = :u ORDER BY updated_at DESC LIMIT 1",
                Map.of("u", userId), String.class);
        return name(names.isEmpty() ? null : names.getFirst());
    }
}
