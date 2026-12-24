package com.complex.platform.finance;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

@Repository
class JdbcRefundAuthorizationRepository implements RefundAuthorizationRepository {

    private final NamedParameterJdbcTemplate jdbcTemplate;

    JdbcRefundAuthorizationRepository(NamedParameterJdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    @Override
    public Optional<RefundAuthorityLimitRecord> findActiveLimit(
            String subjectType, String subjectId, String refundDomain, String projectId) {
        // AUD-008 综合体隔离：只命中「本综合体行 OR 全局(NULL)行」，精确综合体优先（ORDER BY (project_id IS NULL)：
        // 精确行 false=0 排前、全局行 true=1 排后），LIMIT 1 取最具体一条。projectId 为空时 `project_id = :pid`
        // 为 unknown、仅 `project_id IS NULL` 命中 → 只回退全局，绝不跨到其它综合体。
        return jdbcTemplate.query("""
                SELECT * FROM refund_authority_limits
                 WHERE subject_type = :st AND subject_id = :sid AND refund_domain = :dom AND status = 'active' AND NOT is_draft
                   AND (project_id = :pid OR project_id IS NULL)
                 ORDER BY (project_id IS NULL)
                 LIMIT 1
                """, new MapSqlParameterSource()
                .addValue("st", subjectType).addValue("sid", subjectId).addValue("dom", refundDomain)
                .addValue("pid", projectId),
                this::mapLimit).stream().findFirst();
    }

    @Override
    public RefundAuthorityLimitRecord saveLimit(RefundAuthorityLimitRecord limit) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO refund_authority_limits (
                    id, subject_type, subject_id, refund_domain, limit_amount_cent, min_limit_amount_cent, max_limit_amount_cent,
                    project_id, effective_from, status, is_draft, updated_by, created_at, updated_at
                )
                VALUES (:id, :st, :sid, :dom, :lim, :min_lim, :max_lim, :pid, :from, 'active', TRUE, :by, now(), now())
                ON CONFLICT (subject_type, subject_id, refund_domain, COALESCE(project_id, '__global__'), is_draft) WHERE status = 'active' DO UPDATE SET
                    limit_amount_cent = EXCLUDED.limit_amount_cent,
                    min_limit_amount_cent = EXCLUDED.min_limit_amount_cent,
                    max_limit_amount_cent = EXCLUDED.max_limit_amount_cent,
                    effective_from = EXCLUDED.effective_from,
                    updated_by = EXCLUDED.updated_by,
                    updated_at = now()
                RETURNING *
                """, new MapSqlParameterSource()
                .addValue("id", limit.id()).addValue("st", limit.subjectType()).addValue("sid", limit.subjectId())
                .addValue("dom", limit.refundDomain()).addValue("lim", limit.limitAmountCent())
                .addValue("min_lim", limit.minLimitAmountCent()).addValue("max_lim", limit.maxLimitAmountCent())
                .addValue("pid", limit.projectId()).addValue("from", limit.effectiveFrom()).addValue("by", limit.updatedBy()), this::mapLimit);
    }

    @Override
    public List<RefundAuthorityLimitRecord> listLimits(String projectId) {
        // B1d② 按综合体隔离：pid 非空→该综合体行 + 全局(NULL)行；pid 为空→全部（平台口径）。
        return jdbcTemplate.query("""
                SELECT * FROM refund_authority_limits
                 WHERE (CAST(:pid AS VARCHAR) IS NULL OR project_id = :pid OR project_id IS NULL) AND NOT (is_draft AND status = 'inactive')
                 ORDER BY subject_type, subject_id, refund_domain, project_id NULLS FIRST, effective_from DESC NULLS LAST, COALESCE(activated_at, updated_at) DESC, id
                """, new MapSqlParameterSource().addValue("pid", projectId), this::mapLimit);
    }

    private RefundAuthorityLimitRecord mapLimit(ResultSet rs, int rowNum) throws SQLException {
        return new RefundAuthorityLimitRecord(
                rs.getString("id"), rs.getString("subject_type"), rs.getString("subject_id"),
                rs.getString("refund_domain"), rs.getLong("limit_amount_cent"),
                rs.getObject("min_limit_amount_cent", Long.class), rs.getObject("max_limit_amount_cent", Long.class), rs.getString("project_id"),
                rs.getObject("effective_from", LocalDate.class), rs.getString("status"), rs.getBoolean("is_draft"), rs.getString("updated_by"),
                rs.getTimestamp("created_at").toInstant(), rs.getTimestamp("updated_at").toInstant());
    }
}
