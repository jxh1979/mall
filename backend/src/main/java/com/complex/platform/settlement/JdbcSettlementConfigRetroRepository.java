package com.complex.platform.settlement;

// 文件版本：V0.04

import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroDocument;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroParties;
import java.sql.Array;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 第十八批 CR 段第 395 条 395-R1（V771）与 DH 段共用框架（V772）：结算配置追溯适用申请、逐笔明细（提交时与执行时两份）、各家汇总、事件、对方结清登记、
 * 日结关联。全平台配置的申请，读写只在结算配置中心（平台域）；列表按申请涉及的综合体过滤（已-11、追-40）。
 */
@Repository
public class JdbcSettlementConfigRetroRepository {

    private final NamedParameterJdbcTemplate jdbc;

    public JdbcSettlementConfigRetroRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 申请头（定格的费种、版本说明与两份合计）。 */
    public record RetroHead(String id, String configType, String configId, LocalDate retroFrom, LocalDate retroTo, Instant retroBefore,
                            boolean allProjects, List<String> projectIds, String reasonCategory, String reason,
                            List<String> evidenceAttachmentIds, String status, String reviewId, long submittedImpactCent,
                            int submittedItemCount, int submittedUnaffectedCount, Long executedImpactCent, Integer executedItemCount,
                            Integer executedUnaffectedCount, String versionLabel, String feeLabel, String submittedBy, Instant submittedAt,
                            Instant decidedAt, Instant executedAt, Instant remainderClosedAt, String remainderClosedBy) {
    }

    /** 逐笔明细的一行。 */
    public record ItemRow(String phase, String documentType, String documentId, String documentLabel, LocalDate businessDate,
                          String projectId, String merchantId, String payeeUserId, String closeScopeType, String closeScopeId,
                          String originalConfigId, String originalLabel, long originalAmountCent, long retroAmountCent, long impactCent,
                          Long originalFeeCent, Long retroFeeCent, boolean selfOnly, boolean collectedByOthers, String adjustmentRef,
                          String reversalRef) {
    }

    public record PartyRow(String bucket, String partyType, String partyId, String moneyKind, long payCent, long collectCent) {
    }

    public record EventRow(String event, String actorId, String note, Long impactCent, Integer itemCount, Instant createdAt) {
    }

    public record CounterpartyRow(String id, boolean alreadyAtRate, long refundedCent, long paidCent, LocalDate settledOn,
                                  List<String> evidenceAttachmentIds, String note, String registeredBy, Instant registeredAt) {
    }

    public record DayRow(String applicationId, String scopeType, String scopeId, LocalDate businessDate, int docCount, long payCent,
                         long collectCent) {
    }

    /** 已执行的一次追溯：申请、影响、调整记录编号（按执行先后）。 */
    public record ExecutedDocument(String applicationId, String configId, long impactCent, String adjustmentRef, Instant executedAt) {
    }

    /** 全局执行锁（锁顺序：复核单 → 申请行 → 本锁 → 业务单据行 → 员工工资锁 → 台账行）。 */
    public void lockExecution() {
        jdbc.getJdbcTemplate().query("SELECT pg_advisory_xact_lock(hashtext('settlement_config_retro'))", rs -> {
        });
    }

    /** 锁内取时刻（严格递增，不用事务开始时刻）。 */
    Instant clockTimestamp() {
        return jdbc.getJdbcTemplate().queryForObject("SELECT clock_timestamp()", Timestamp.class).toInstant();
    }

    void insertApplication(RetroHead h) {
        jdbc.update("""
                INSERT INTO settlement_config_retro_applications
                    (id, config_type, config_id, retro_from, retro_to, retro_before, all_projects, project_ids, reason_category, reason,
                     evidence_attachment_ids, status, version_label, fee_label, submitted_impact_cent, submitted_by, submitted_at)
                VALUES (:id, :type, :config, :from, :to, :before, :all, :projects, :category, :reason, :evidence, :status, :version, :fee, 0,
                        :by, :at)
                """, head(h));
    }

    /** 退回后改交：换掉申请内容，状态回待审（审批单号另写）。 */
    void resubmit(RetroHead h) {
        jdbc.update("""
                UPDATE settlement_config_retro_applications SET config_type = :type, config_id = :config, retro_from = :from, retro_to = :to,
                       retro_before = :before, all_projects = :all, project_ids = :projects, reason_category = :category, reason = :reason,
                       evidence_attachment_ids = :evidence, status = :status, version_label = :version, fee_label = :fee,
                       submitted_by = :by, submitted_at = :at, decided_at = NULL, review_id = NULL
                 WHERE id = :id
                """, head(h));
    }

    private static MapSqlParameterSource head(RetroHead h) {
        return new MapSqlParameterSource().addValue("id", h.id()).addValue("type", h.configType()).addValue("config", h.configId())
                .addValue("from", Date.valueOf(h.retroFrom())).addValue("to", Date.valueOf(h.retroTo()))
                .addValue("before", h.retroBefore() == null ? null : Timestamp.from(h.retroBefore()), java.sql.Types.TIMESTAMP)
                .addValue("all", h.allProjects()).addValue("projects", h.projectIds().toArray(String[]::new))
                .addValue("category", h.reasonCategory()).addValue("reason", h.reason())
                .addValue("evidence", h.evidenceAttachmentIds().toArray(String[]::new)).addValue("status", h.status())
                .addValue("version", h.versionLabel()).addValue("fee", h.feeLabel()).addValue("by", h.submittedBy())
                .addValue("at", Timestamp.from(h.submittedAt()));
    }

    void setSubmitted(String id, long impact, int count, int unaffected) {
        jdbc.update("""
                UPDATE settlement_config_retro_applications SET submitted_impact_cent = :impact, submitted_item_count = :count,
                       submitted_unaffected_count = :unaffected WHERE id = :id
                """, new MapSqlParameterSource().addValue("id", id).addValue("impact", impact).addValue("count", count)
                .addValue("unaffected", unaffected));
    }

    void setReview(String id, String reviewId) {
        jdbc.update("UPDATE settlement_config_retro_applications SET review_id = :review WHERE id = :id",
                Map.of("id", id, "review", reviewId));
    }

    void setStatus(String id, String status, Instant decidedAt) {
        jdbc.update("""
                UPDATE settlement_config_retro_applications SET status = :status, decided_at = COALESCE(:at, decided_at) WHERE id = :id
                """, new MapSqlParameterSource().addValue("id", id).addValue("status", status)
                .addValue("at", decidedAt == null ? null : Timestamp.from(decidedAt), java.sql.Types.TIMESTAMP));
    }

    /** 执行（含补分轮）：只写执行时三列，不碰提交时的；首轮记执行时刻。 */
    void markExecuted(String id, long impact, int count, int unaffected, Instant executedAt) {
        jdbc.update("""
                UPDATE settlement_config_retro_applications SET status = 'executed', executed_impact_cent = :impact,
                       executed_item_count = :count, executed_unaffected_count = :unaffected,
                       decided_at = COALESCE(decided_at, :at), executed_at = COALESCE(executed_at, :at)
                 WHERE id = :id
                """, new MapSqlParameterSource().addValue("id", id).addValue("impact", impact).addValue("count", count)
                .addValue("unaffected", unaffected).addValue("at", Timestamp.from(executedAt)));
    }

    void closeRemainder(String id, String actorId, Instant at) {
        jdbc.update("""
                UPDATE settlement_config_retro_applications SET remainder_closed_at = :at, remainder_closed_by = :by WHERE id = :id
                """, new MapSqlParameterSource().addValue("id", id).addValue("by", actorId).addValue("at", Timestamp.from(at)));
    }

    /** 申请行锁（锁顺序第二位）；不存在返回 null。 */
    RetroHead lock(String id) {
        return jdbc.query(SELECT + " WHERE id = :id FOR UPDATE", Map.of("id", id), rs -> rs.next() ? head(rs) : null);
    }

    RetroHead find(String id) {
        return jdbc.query(SELECT + " WHERE id = :id", Map.of("id", id), rs -> rs.next() ? head(rs) : null);
    }

    /**
     * 最近 100 条：平台管理员与管全部项目的人看全部；其余只看非全平台、涉及综合体全部在可触及范围内的（过滤在 SQL 里，不先取 100 再滤）。
     */
    List<RetroHead> recent(boolean everything, boolean platformWide, Collection<String> reachable) {
        return jdbc.query(SELECT + """
                 WHERE (:everything OR (:platform AND all_projects) OR (NOT all_projects AND project_ids <@ CAST(:reachable AS TEXT[])))
                 ORDER BY submitted_at DESC, id LIMIT 100
                """, new MapSqlParameterSource().addValue("everything", everything).addValue("platform", platformWide)
                .addValue("reachable", reachable.toArray(String[]::new)), (rs, i) -> head(rs));
    }

    // ---------- 逐笔明细 ----------

    /** 提交时一份：先删后插（改交换掉）。 */
    void replaceSubmittedItems(String applicationId, List<RetroDocument> docs) {
        jdbc.update("DELETE FROM settlement_config_retro_items WHERE application_id = :app AND phase = 'submitted'", Map.of("app", applicationId));
        docs.forEach(doc -> jdbc.update(ITEM_UPSERT, item(applicationId, "submitted", doc, null)));
    }

    /** 执行时一份：按最近一轮刷新，已有的调整记录编号保留。 */
    void upsertExecutedItems(String applicationId, List<RetroDocument> docs, Map<String, String> refs) {
        docs.forEach(doc -> jdbc.update(ITEM_UPSERT, item(applicationId, "executed", doc, refs.get(doc.documentId()))));
    }

    private static final String ITEM_UPSERT = """
            INSERT INTO settlement_config_retro_items (application_id, phase, document_type, document_id, document_label, business_date,
                project_id, merchant_id, payee_user_id, close_scope_type, close_scope_id, original_config_id, original_label,
                original_amount_cent, retro_amount_cent, impact_cent, original_fee_cent, retro_fee_cent, self_only, collected_by_others,
                adjustment_ref)
            VALUES (:app, :phase, :type, :doc, :label, :day, :project, :merchant, :payee, :scope_type, :scope_id, :config, :original_label,
                    :original, :retro, :impact, :original_fee, :retro_fee, :self_only, :collected, :ref)
            ON CONFLICT (application_id, phase, document_type, document_id) DO UPDATE SET document_label = EXCLUDED.document_label,
                original_label = EXCLUDED.original_label, original_amount_cent = EXCLUDED.original_amount_cent,
                retro_amount_cent = EXCLUDED.retro_amount_cent, impact_cent = EXCLUDED.impact_cent,
                original_fee_cent = EXCLUDED.original_fee_cent, retro_fee_cent = EXCLUDED.retro_fee_cent,
                adjustment_ref = COALESCE(EXCLUDED.adjustment_ref, settlement_config_retro_items.adjustment_ref)
            """;

    private static MapSqlParameterSource item(String applicationId, String phase, RetroDocument doc, String ref) {
        return new MapSqlParameterSource().addValue("app", applicationId).addValue("phase", phase)
                .addValue("type", doc.documentType()).addValue("doc", doc.documentId())
                .addValue("label", doc.documentLabel() == null ? "" : doc.documentLabel())
                .addValue("day", Date.valueOf(doc.businessDate())).addValue("project", doc.projectId(), java.sql.Types.VARCHAR)
                .addValue("merchant", doc.merchantId(), java.sql.Types.VARCHAR).addValue("payee", doc.payeeUserId(), java.sql.Types.VARCHAR)
                .addValue("scope_type", doc.closeScopeType(), java.sql.Types.VARCHAR)
                .addValue("scope_id", doc.closeScopeId(), java.sql.Types.VARCHAR)
                .addValue("config", doc.originalConfigId(), java.sql.Types.VARCHAR)
                .addValue("original_label", doc.originalLabel(), java.sql.Types.VARCHAR)
                .addValue("original", doc.currentAmountCent()).addValue("retro", doc.retroAmountCent()).addValue("impact", doc.impactCent())
                .addValue("original_fee", doc.originalFeeCent(), java.sql.Types.BIGINT)
                .addValue("retro_fee", doc.retroFeeCent(), java.sql.Types.BIGINT).addValue("self_only", doc.selfOnly())
                .addValue("collected", doc.collectedByOthers())
                .addValue("ref", ref, java.sql.Types.VARCHAR);
    }

    List<ItemRow> items(String applicationId, String phase) {
        return jdbc.query("""
                SELECT * FROM settlement_config_retro_items WHERE application_id = :app AND phase = :phase
                 ORDER BY business_date, document_type, document_id
                """, Map.of("app", applicationId, "phase", phase), (rs, i) -> new ItemRow(rs.getString("phase"), rs.getString("document_type"),
                rs.getString("document_id"), rs.getString("document_label"), rs.getDate("business_date").toLocalDate(),
                rs.getString("project_id"), rs.getString("merchant_id"), rs.getString("payee_user_id"), rs.getString("close_scope_type"),
                rs.getString("close_scope_id"), rs.getString("original_config_id"), rs.getString("original_label"),
                rs.getLong("original_amount_cent"), rs.getLong("retro_amount_cent"), rs.getLong("impact_cent"),
                rs.getObject("original_fee_cent", Long.class), rs.getObject("retro_fee_cent", Long.class), rs.getBoolean("self_only"),
                rs.getBoolean("collected_by_others"), rs.getString("adjustment_ref"), rs.getString("reversal_ref")));
    }

    // ---------- 各家汇总 ----------

    void replaceSubmittedParties(String applicationId, RetroParties parties) {
        jdbc.update("DELETE FROM settlement_config_retro_parties WHERE application_id = :app AND phase = 'submitted'", Map.of("app", applicationId));
        writeParties(applicationId, "submitted", parties);
    }

    /** 执行阶段各轮累计：同一家同一类加上去。 */
    void addExecutedParties(String applicationId, RetroParties parties) {
        writeParties(applicationId, "executed", parties);
    }

    private void writeParties(String applicationId, String phase, RetroParties parties) {
        parties.rows().forEach((key, sums) -> jdbc.update("""
                INSERT INTO settlement_config_retro_parties (application_id, phase, bucket, party_type, party_id, money_kind, pay_cent, collect_cent)
                VALUES (:app, :phase, :bucket, :type, :party, :kind, :pay, :collect)
                ON CONFLICT (application_id, phase, bucket, party_type, party_id, money_kind) DO UPDATE SET
                    pay_cent = settlement_config_retro_parties.pay_cent + EXCLUDED.pay_cent,
                    collect_cent = settlement_config_retro_parties.collect_cent + EXCLUDED.collect_cent
                """, new MapSqlParameterSource().addValue("app", applicationId).addValue("phase", phase).addValue("bucket", key.get(0))
                .addValue("type", key.get(1)).addValue("party", key.get(2)).addValue("kind", key.get(3)).addValue("pay", sums[0])
                .addValue("collect", sums[1])));
    }

    List<PartyRow> parties(String applicationId, String phase) {
        return jdbc.query("""
                SELECT * FROM settlement_config_retro_parties WHERE application_id = :app AND phase = :phase
                 ORDER BY bucket, party_type, party_id, money_kind
                """, Map.of("app", applicationId, "phase", phase), (rs, i) -> new PartyRow(rs.getString("bucket"), rs.getString("party_type"),
                rs.getString("party_id"), rs.getString("money_kind"), rs.getLong("pay_cent"), rs.getLong("collect_cent")));
    }

    /** 本申请执行阶段三块净额之和（＝此前各轮目标之和，E1-R21）。 */
    long executedNet(String applicationId) {
        Long net = jdbc.queryForObject("""
                SELECT COALESCE(SUM(pay_cent - collect_cent), 0) FROM settlement_config_retro_parties
                 WHERE application_id = :app AND phase = 'executed' AND money_kind NOT IN ('dispatch', 'incentive_subsidy')
                """, Map.of("app", applicationId), Long.class);
        return net == null ? 0L : net;
    }

    // ---------- 日结关联 ----------

    void replaceDays(String applicationId, Collection<DayRow> rows) {
        jdbc.update("DELETE FROM settlement_config_retro_days WHERE application_id = :app", Map.of("app", applicationId));
        rows.forEach(row -> jdbc.update("""
                INSERT INTO settlement_config_retro_days (application_id, scope_type, scope_id, business_date, doc_count, pay_cent, collect_cent)
                VALUES (:app, :type, :scope, :day, :count, :pay, :collect)
                """, new MapSqlParameterSource().addValue("app", applicationId).addValue("type", row.scopeType()).addValue("scope", row.scopeId())
                .addValue("day", Date.valueOf(row.businessDate())).addValue("count", row.docCount()).addValue("pay", row.payCent())
                .addValue("collect", row.collectCent())));
    }

    List<DayRow> days(String applicationId) {
        return jdbc.query("SELECT * FROM settlement_config_retro_days WHERE application_id = :app ORDER BY business_date, scope_type, scope_id",
                Map.of("app", applicationId), (rs, i) -> day(rs));
    }

    private static DayRow day(ResultSet rs) throws SQLException {
        return new DayRow(rs.getString("application_id"), rs.getString("scope_type"), rs.getString("scope_id"),
                rs.getDate("business_date").toLocalDate(), rs.getInt("doc_count"), rs.getLong("pay_cent"), rs.getLong("collect_cent"));
    }

    // ---------- 事件 ----------

    void event(String applicationId, String event, String actorId, String note, Long impactCent, Integer itemCount) {
        jdbc.update("""
                INSERT INTO settlement_config_retro_events (application_id, event, actor_id, note, impact_cent, item_count)
                VALUES (:app, :event, :actor, :note, :impact, :count)
                """, new MapSqlParameterSource().addValue("app", applicationId).addValue("event", event).addValue("actor", actorId)
                .addValue("note", note, java.sql.Types.VARCHAR).addValue("impact", impactCent, java.sql.Types.BIGINT)
                .addValue("count", itemCount, java.sql.Types.INTEGER));
    }

    List<EventRow> events(String applicationId) {
        return jdbc.query("SELECT * FROM settlement_config_retro_events WHERE application_id = :app ORDER BY created_at, id",
                Map.of("app", applicationId), (rs, i) -> new EventRow(rs.getString("event"), rs.getString("actor_id"), rs.getString("note"),
                        rs.getObject("impact_cent", Long.class), rs.getObject("item_count", Integer.class), instant(rs, "created_at")));
    }

    /** 已跑过的执行轮数（executed 与 topped_up 事件数）。 */
    int rounds(String applicationId) {
        Integer n = jdbc.queryForObject("""
                SELECT count(*) FROM settlement_config_retro_events WHERE application_id = :app AND event IN ('executed', 'topped_up')
                """, Map.of("app", applicationId), Integer.class);
        return n == null ? 0 : n;
    }

    /** 有没有最近一轮执行之后才登记、还没分的对方结清。 */
    boolean hasUnallocatedSettlement(String applicationId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM settlement_config_retro_counterparty_settlements s WHERE s.application_id = :app
                   AND s.registered_at > COALESCE((SELECT max(created_at) FROM settlement_config_retro_events e
                                                    WHERE e.application_id = :app AND e.event IN ('executed', 'topped_up')), '-infinity'))
                """, Map.of("app", applicationId), Boolean.class));
    }

    // ---------- 对方结清 ----------

    void insertCounterparty(String applicationId, CounterpartyRow row) {
        jdbc.update("""
                INSERT INTO settlement_config_retro_counterparty_settlements (id, application_id, already_at_rate, refunded_cent, paid_cent,
                    settled_on, evidence_attachment_ids, note, registered_by)
                VALUES (:id, :app, :rate, :refunded, :paid, :on, :evidence, :note, :by)
                """, new MapSqlParameterSource().addValue("id", row.id()).addValue("app", applicationId).addValue("rate", row.alreadyAtRate())
                .addValue("refunded", row.refundedCent()).addValue("paid", row.paidCent()).addValue("on", Date.valueOf(row.settledOn()))
                .addValue("evidence", row.evidenceAttachmentIds().toArray(String[]::new)).addValue("note", row.note(), java.sql.Types.VARCHAR)
                .addValue("by", row.registeredBy()));
    }

    List<CounterpartyRow> counterparty(String applicationId) {
        return jdbc.query("""
                SELECT * FROM settlement_config_retro_counterparty_settlements WHERE application_id = :app ORDER BY registered_at, id
                """, Map.of("app", applicationId), (rs, i) -> new CounterpartyRow(rs.getString("id"), rs.getBoolean("already_at_rate"),
                rs.getLong("refunded_cent"), rs.getLong("paid_cent"), rs.getDate("settled_on").toLocalDate(), texts(rs, "evidence_attachment_ids"),
                rs.getString("note"), rs.getString("registered_by"), instant(rs, "registered_at")));
    }

    // ---------- 共用判法 ----------

    /** 某类单据各笔已执行的追溯影响合计（只取执行时那份）。 */
    Map<String, Long> executedImpacts(String documentType) {
        Map<String, Long> sums = new HashMap<>();
        jdbc.query("""
                SELECT i.document_id, SUM(i.impact_cent + COALESCE(x.cent, 0)) AS total FROM settlement_config_retro_items i
                  JOIN settlement_config_retro_applications a ON a.id = i.application_id
                  -- 第 822 条。提成重结后补的追溯行接在原追溯行编号后面。
                  LEFT JOIN (SELECT split_part(id, '~', 1) AS ref, SUM(amount_cent) AS cent FROM staff_commission_ledger
                              WHERE source_type = 'settlement_retro' AND strpos(id, '~') > 0 GROUP BY 1) x ON x.ref = i.adjustment_ref
                 WHERE a.status = 'executed' AND i.phase = 'executed' AND i.document_type = :type
                 GROUP BY i.document_id
                """, Map.of("type", documentType), rs -> {
                    sums.put(rs.getString("document_id"), rs.getLong("total"));
                });
        return sums;
    }

    /** 单据现在归哪一版管：最近一次已执行追溯申请的 config_id（影响为 0 的也算；追-38、追-39）。 */
    public Map<String, String> governingConfigs(String documentType) {
        return governingConfigs(documentType, null);
    }

    /** 同上，不看 exceptApplicationId 这份自己的（补分轮重算时，原来按的仍是它之前那版）。 */
    public Map<String, String> governingConfigs(String documentType, String exceptApplicationId) {
        Map<String, String> configs = new HashMap<>();
        jdbc.query("""
                SELECT DISTINCT ON (i.document_id) i.document_id, a.config_id FROM settlement_config_retro_items i
                  JOIN settlement_config_retro_applications a ON a.id = i.application_id AND a.status = 'executed'
                 WHERE i.phase = 'executed' AND i.document_type = :type AND a.id IS DISTINCT FROM :except
                 ORDER BY i.document_id, a.executed_at DESC, a.id DESC
                """, new MapSqlParameterSource("type", documentType).addValue("except", exceptApplicationId, java.sql.Types.VARCHAR), rs -> {
                    configs.put(rs.getString("document_id"), rs.getString("config_id"));
                });
        return configs;
    }

    /** 一张单被执行过的追溯（按执行先后），冲回用（E1-R8）。 */
    public List<ExecutedDocument> executedDocuments(String documentType, String documentId) {
        return jdbc.query("""
                SELECT a.id, a.config_id, i.impact_cent, i.adjustment_ref, a.executed_at FROM settlement_config_retro_items i
                  JOIN settlement_config_retro_applications a ON a.id = i.application_id AND a.status = 'executed'
                 WHERE i.phase = 'executed' AND i.document_type = :type AND i.document_id = :doc
                 ORDER BY a.executed_at, a.id
                """, Map.of("type", documentType, "doc", documentId), (rs, i) -> new ExecutedDocument(rs.getString("id"),
                rs.getString("config_id"), rs.getLong("impact_cent"), rs.getString("adjustment_ref"), instant(rs, "executed_at")));
    }

    private static final String SELECT = "SELECT * FROM settlement_config_retro_applications";

    private static RetroHead head(ResultSet rs) throws SQLException {
        return new RetroHead(rs.getString("id"), rs.getString("config_type"), rs.getString("config_id"),
                rs.getDate("retro_from").toLocalDate(), rs.getDate("retro_to").toLocalDate(), instant(rs, "retro_before"),
                rs.getBoolean("all_projects"), texts(rs, "project_ids"), rs.getString("reason_category"), rs.getString("reason"),
                texts(rs, "evidence_attachment_ids"), rs.getString("status"), rs.getString("review_id"), rs.getLong("submitted_impact_cent"),
                rs.getInt("submitted_item_count"), rs.getInt("submitted_unaffected_count"), rs.getObject("executed_impact_cent", Long.class),
                rs.getObject("executed_item_count", Integer.class), rs.getObject("executed_unaffected_count", Integer.class),
                rs.getString("version_label"), rs.getString("fee_label"), rs.getString("submitted_by"), instant(rs, "submitted_at"),
                instant(rs, "decided_at"), instant(rs, "executed_at"), instant(rs, "remainder_closed_at"), rs.getString("remainder_closed_by"));
    }

    private static List<String> texts(ResultSet rs, String column) throws SQLException {
        Array array = rs.getArray(column);
        return array == null ? List.of() : List.of((String[]) array.getArray());
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    /** 逐笔明细按单据编号建索引（详情变动单用）。 */
    static Map<String, ItemRow> byDocument(List<ItemRow> rows) {
        Map<String, ItemRow> map = new LinkedHashMap<>();
        rows.forEach(row -> map.put(row.documentType() + "|" + row.documentId(), row));
        return map;
    }

    static List<String> sortedProjects(Collection<String> ids) {
        List<String> list = new ArrayList<>(ids);
        list.sort(null);
        return list;
    }
}
