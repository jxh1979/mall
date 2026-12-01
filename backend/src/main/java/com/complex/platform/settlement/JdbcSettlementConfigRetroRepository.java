package com.complex.platform.settlement;

// 文件版本：V0.01

import com.complex.platform.settlement.SettlementConfigRetroService.RetroApplication;
import com.complex.platform.settlement.SettlementConfigRetroService.RetroItem;
import java.sql.Date;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 第十八批 CR 段第 395 条 395-R1：结算配置追溯适用申请与逐笔明细（V771）。全平台配置的申请，读写只在结算配置中心（平台域）。
 */
@Repository
public class JdbcSettlementConfigRetroRepository {

    private final NamedParameterJdbcTemplate jdbc;

    public JdbcSettlementConfigRetroRepository(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    void insertApplication(String id, String configType, String configId, LocalDate retroFrom, LocalDate retroTo, String reason,
                           String submittedBy, long impactTotalCent) {
        jdbc.update("""
                INSERT INTO settlement_config_retro_applications
                    (id, config_type, config_id, retro_from, retro_to, reason, impact_total_cent, submitted_by)
                VALUES (:id, :type, :config, :from, :to, :reason, :total, :by)
                """, new MapSqlParameterSource().addValue("id", id).addValue("type", configType).addValue("config", configId)
                .addValue("from", Date.valueOf(retroFrom)).addValue("to", Date.valueOf(retroTo)).addValue("reason", reason)
                .addValue("total", impactTotalCent).addValue("by", submittedBy));
    }

    void insertItem(String applicationId, RetroItem item) {
        jdbc.update("""
                INSERT INTO settlement_config_retro_items (application_id, document_type, document_id, business_date, original_config_id,
                    original_amount_cent, retro_amount_cent, impact_cent, adjustment_ref)
                VALUES (:app, :type, :doc, :day, :config, :original, :retro, :impact, :ref)
                """, new MapSqlParameterSource().addValue("app", applicationId).addValue("type", item.documentType())
                .addValue("doc", item.documentId()).addValue("day", Date.valueOf(item.businessDate()))
                .addValue("config", item.originalConfigId(), java.sql.Types.VARCHAR)
                .addValue("original", item.originalAmountCent()).addValue("retro", item.retroAmountCent())
                .addValue("impact", item.impactCent()).addValue("ref", item.adjustmentRef(), java.sql.Types.VARCHAR));
    }

    void deleteItems(String applicationId) {
        jdbc.update("DELETE FROM settlement_config_retro_items WHERE application_id = :app", Map.of("app", applicationId));
    }

    void setReview(String id, String reviewId) {
        jdbc.update("UPDATE settlement_config_retro_applications SET review_id = :review WHERE id = :id",
                Map.of("id", id, "review", reviewId));
    }

    void markExecuted(String id, long impactTotalCent, Instant now) {
        jdbc.update("""
                UPDATE settlement_config_retro_applications SET status = 'executed', impact_total_cent = :total,
                       decided_at = :now, executed_at = :now WHERE id = :id
                """, new MapSqlParameterSource().addValue("id", id).addValue("total", impactTotalCent)
                .addValue("now", Timestamp.from(now)));
    }

    void markRejected(String id, Instant now) {
        jdbc.update("UPDATE settlement_config_retro_applications SET status = 'rejected', decided_at = :now WHERE id = :id",
                new MapSqlParameterSource().addValue("id", id).addValue("now", Timestamp.from(now)));
    }

    /** 待最高权限审批的申请（行锁，与审批回写串行）；不存在或已不在待审返回 null。 */
    RetroApplication lockPending(String id) {
        return jdbc.query(SELECT + " WHERE id = :id AND status = 'pending_review' FOR UPDATE", Map.of("id", id),
                rs -> rs.next() ? application(rs, List.of()) : null);
    }

    /** 某类单据各笔已执行的追溯调整合计（单据编号 → 影响金额之和）。 */
    Map<String, Long> executedImpacts(String documentType) {
        Map<String, Long> sums = new HashMap<>();
        jdbc.query("""
                SELECT i.document_id, SUM(i.impact_cent) AS total FROM settlement_config_retro_items i
                  JOIN settlement_config_retro_applications a ON a.id = i.application_id
                 WHERE a.status = 'executed' AND i.document_type = :type
                 GROUP BY i.document_id
                """, Map.of("type", documentType), rs -> {
                    sums.put(rs.getString("document_id"), rs.getLong("total"));
                });
        return sums;
    }

    RetroApplication find(String id) {
        return list(" WHERE id = :id", Map.of("id", id)).stream().findFirst().orElse(null);
    }

    /** 最近 100 条申请连同逐笔明细，新到旧。 */
    List<RetroApplication> recent() {
        return list(" ORDER BY submitted_at DESC, id LIMIT 100", Map.of());
    }

    private List<RetroApplication> list(String where, Map<String, ?> params) {
        Map<String, RetroApplication> apps = new LinkedHashMap<>();
        jdbc.query(SELECT + where, params, rs -> {
            apps.put(rs.getString("id"), application(rs, new java.util.ArrayList<>()));
        });
        if (apps.isEmpty()) {
            return List.of();
        }
        jdbc.query("""
                SELECT application_id, document_type, document_id, business_date, original_config_id, original_amount_cent,
                       retro_amount_cent, impact_cent, adjustment_ref
                  FROM settlement_config_retro_items WHERE application_id IN (:ids)
                 ORDER BY business_date, document_type, document_id
                """, Map.of("ids", apps.keySet()), rs -> {
                    apps.get(rs.getString("application_id")).items().add(new RetroItem(rs.getString("document_type"),
                            rs.getString("document_id"), rs.getDate("business_date").toLocalDate(), rs.getString("original_config_id"),
                            rs.getLong("original_amount_cent"), rs.getLong("retro_amount_cent"), rs.getLong("impact_cent"),
                            rs.getString("adjustment_ref")));
                });
        return List.copyOf(apps.values());
    }

    private static final String SELECT = """
            SELECT id, config_type, config_id, retro_from, retro_to, reason, status, review_id, impact_total_cent, submitted_by,
                   submitted_at, decided_at, executed_at
              FROM settlement_config_retro_applications""";

    private static RetroApplication application(ResultSet rs, List<RetroItem> items) throws SQLException {
        return new RetroApplication(rs.getString("id"), rs.getString("config_type"), rs.getString("config_id"),
                rs.getDate("retro_from").toLocalDate(), rs.getDate("retro_to").toLocalDate(), rs.getString("reason"),
                rs.getString("status"), rs.getString("review_id"), rs.getLong("impact_total_cent"), rs.getString("submitted_by"),
                instant(rs, "submitted_at"), instant(rs, "decided_at"), instant(rs, "executed_at"), items);
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }
}
