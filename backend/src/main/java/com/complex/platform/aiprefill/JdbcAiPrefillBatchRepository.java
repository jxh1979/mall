package com.complex.platform.aiprefill;

// 文件版本：V0.02

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/** 第 888 条 888-R2：AI 预处理批次的存取（ai_prefill_batches）。 */
@Repository
class JdbcAiPrefillBatchRepository {

    private static final String SELECT = "SELECT id, scene, target_key, owner_user_id, merchant_id, provider_entity_id, status, rows, model, call_size,"
            + " single_failures, confirmed_at, created_at, input FROM ai_prefill_batches";

    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;

    JdbcAiPrefillBatchRepository(NamedParameterJdbcTemplate jdbc, ObjectMapper json) {
        this.jdbc = jdbc;
        this.json = json;
    }

    /** 本人在这个对象上没做完的批次。 */
    Optional<PrefillBatch> findOpen(String ownerUserId, String scene, String target) {
        return one(SELECT + " WHERE owner_user_id = :owner_user_id AND scene = :scene AND target_key = :target_key"
                + " AND status IN ('reviewing', 'submitting')", new MapSqlParameterSource("owner_user_id", ownerUserId)
                .addValue("scene", scene).addValue("target_key", target));
    }

    /** 按编号取，不分是谁的；能不能看由服务层判。 */
    Optional<PrefillBatch> find(String id) {
        return one(SELECT + " WHERE id = :id", new MapSqlParameterSource("id", id));
    }

    /** 锁住本人的批次再改，取建议回写与逐条确认不会互相盖掉。 */
    PrefillBatch lock(String id, String ownerUserId) {
        return one(SELECT + " WHERE id = :id AND owner_user_id = :owner_user_id FOR UPDATE",
                new MapSqlParameterSource("id", id).addValue("owner_user_id", ownerUserId)).orElseThrow();
    }

    void insert(PrefillBatch batch) {
        jdbc.update("INSERT INTO ai_prefill_batches (id, scene, target_key, owner_user_id, merchant_id, provider_entity_id, status, rows, call_size,"
                + " created_at, input) VALUES (:id, :scene, :target_key, :owner_user_id, :merchant_id, :provider_entity_id, :status, CAST(:rows AS JSONB),"
                + " :call_size, :created_at, CAST(:input AS JSONB))",
                params(batch).addValue("scene", batch.scene()).addValue("target_key", batch.target())
                        .addValue("owner_user_id", batch.ownerUserId()).addValue("merchant_id", batch.merchantId())
                        .addValue("provider_entity_id", batch.providerEntityId())
                        .addValue("created_at", Timestamp.from(batch.createdAt())).addValue("input", batch.input() == null ? null : write(batch.input())));
    }

    void update(PrefillBatch batch) {
        jdbc.update("UPDATE ai_prefill_batches SET status = :status, rows = CAST(:rows AS JSONB), model = :model, call_size = :call_size,"
                + " single_failures = :single_failures, confirmed_at = :confirmed_at, updated_at = now() WHERE id = :id",
                params(batch).addValue("model", batch.model()).addValue("single_failures", batch.singleFailures())
                        .addValue("confirmed_at", batch.confirmedAt() == null ? null : Timestamp.from(batch.confirmedAt())));
    }

    private MapSqlParameterSource params(PrefillBatch batch) {
        return new MapSqlParameterSource("id", batch.id()).addValue("status", batch.status()).addValue("call_size", batch.callSize())
                .addValue("rows", write(batch.rows()));
    }

    private String write(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException(error);
        }
    }

    private Optional<PrefillBatch> one(String sql, MapSqlParameterSource params) {
        return jdbc.query(sql, params, (rs, i) -> map(rs)).stream().findFirst();
    }

    private PrefillBatch map(ResultSet rs) throws SQLException {
        String input = rs.getString("input");
        try {
            return new PrefillBatch(rs.getString("id"), rs.getString("scene"), rs.getString("target_key"), rs.getString("owner_user_id"),
                    rs.getString("merchant_id"), rs.getString("provider_entity_id"), rs.getString("status"),
                    json.readValue(rs.getString("rows"), new TypeReference<List<PrefillRow>>() { }), rs.getString("model"),
                    rs.getInt("call_size"), rs.getInt("single_failures"), instant(rs, "confirmed_at"), instant(rs, "created_at"),
                    input == null ? null : json.readValue(input, new TypeReference<Map<String, Object>>() { }));
        } catch (JsonProcessingException error) {
            throw new IllegalStateException(error);
        }
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp at = rs.getTimestamp(column);
        return at == null ? null : at.toInstant();
    }
}
