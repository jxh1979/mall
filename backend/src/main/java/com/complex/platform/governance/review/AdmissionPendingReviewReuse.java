package com.complex.platform.governance.review;

// 文件版本：V0.02

import java.util.Optional;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DJ 段第 566 条（PGM:303「同一个操作被重复提交，系统只认一次」；PGM:528 红线⑤「同一笔操作重复提交不重复生效」）：准入闸拦下送审前，
 * 在调用方事务里按「动作、对象类型、对象、发起人、被拦下那次提交的内容摘要」五键加事务级咨询锁，再查同五键的待审批复核单。
 * 查到就由准入闸原样报那张单的单号，不另建。锁随调用方事务结束释放：并发的后一笔等前一笔建单提交、事务回滚后才查，看得到前一笔的单。
 * 内容不同照常另建（M724-F16「内容不同的另一笔照常拦截送审」）；驳回、批准或放行之后再交是新的一次送审（只认 pending_review）。
 */
@Component
public class AdmissionPendingReviewReuse {

    private final NamedParameterJdbcTemplate jdbc;

    public AdmissionPendingReviewReuse(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 没有本次受闸提交的内容摘要（不在过闸期间）或没有发起人时不去重，返回空。对象类型、对象为空时按动作补齐，同 blockForAdmission。 */
    public Optional<String> lockAndFindPending(String actionType, String objectType, String objectId, String initiatedBy) {
        SupervisorReviewService.GatedRequest gated = SupervisorReviewService.GATED_REQUEST_CONTENT.get();
        if (gated == null || initiatedBy == null) {
            return Optional.empty();
        }
        String content = gated.contentDigest();
        String type = objectType == null || objectType.isBlank() ? actionType : objectType;
        String id = objectId == null || objectId.isBlank() ? actionType : objectId;
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("key", "admission-review:" + String.join("|", actionType, type, id, initiatedBy, content))
                .addValue("action", actionType).addValue("type", type).addValue("id", id)
                .addValue("initiated_by", initiatedBy).addValue("content", content);
        jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(:key, 0))", params, rs -> { });
        return jdbc.queryForList("""
                SELECT review_id FROM supervisor_review_decisions
                 WHERE action_type = :action AND object_type = :type AND object_id = :id AND initiated_by = :initiated_by
                   AND blocked_content_digest = :content AND review_status = 'pending_review'
                 ORDER BY evaluated_at
                 LIMIT 1
                """, params, String.class).stream().findFirst();
    }
}
