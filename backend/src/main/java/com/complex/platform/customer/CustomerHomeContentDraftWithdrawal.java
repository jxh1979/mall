package com.complex.platform.customer;

// 文件版本：V0.01

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.governance.review.SupervisorReviewService;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DJ 段第 558 条：首页内容待审稿提交人撤回送审或放弃待审稿。依据：第十八批裁决 104 第 3 题（规矩 48）「没批的能撤回：申请人自己撤回，
 * 审批人那边的单子一并撤掉；已批未执行的不点执行即可、不设期限」；PGM:528 驳回整单退回起草人、由起草人定；控制席判定改动 1（规矩 3：12-01
 * 「它是可以做所有操作的……他不需要任何人批准，可以直接操作」）最高权限撤的是该综合体当前待审稿提交人的。
 */
@Service
public class CustomerHomeContentDraftWithdrawal {

    private final NamedParameterJdbcTemplate jdbc;
    private final AuthorizationService authorizationService;
    private final SupervisorReviewService reviews;
    private final AuditEventService auditEventService;
    private final CustomerShowcaseService showcase;

    public CustomerHomeContentDraftWithdrawal(NamedParameterJdbcTemplate jdbc, AuthorizationService authorizationService,
            SupervisorReviewService reviews, AuditEventService auditEventService, CustomerShowcaseService showcase) {
        this.jdbc = jdbc;
        this.authorizationService = authorizationService;
        this.reviews = reviews;
        this.auditEventService = auditEventService;
        this.showcase = showcase;
    }

    /**
     * 撤掉提交人在该综合体首页内容的全部待审单（复核单记已撤回，审批人待办里消失、再批报复核单不存在），删掉此人的待审稿；已批未用的批准不动，
     * 原样再交照样发布。编辑码与项目范围最先校验；锁序复核单→待审稿，与发布一致。别人的、什么都没有的 404。返回刷新后的首页内容（与查询同一结构）。
     */
    @Transactional
    public CustomerShowcaseService.HomeContent withdraw(String projectId) {
        try {
            showcase.requireManage(projectId);
            AccessActor actor = authorizationService.currentActor();
            MapSqlParameterSource params = new MapSqlParameterSource("project", projectId);
            String submitter = authorizationService.isMasterAuthority(actor)
                    ? jdbc.queryForList("SELECT submitted_by FROM customer_home_content_drafts WHERE project_id = :project", params, String.class)
                            .stream().findFirst().orElse(actor.id())
                    : actor.id();
            params.addValue("submitter", submitter);
            // 按被拦下先后撤（待审单的 evaluated_at 即被拦下时刻）：最近一次送审最后撤、撤回时刻最晚，withdrawnDraft 按 evaluated_at 取到的就是它。
            List<String> cancelled = jdbc.queryForList("""
                    SELECT review_id FROM supervisor_review_decisions
                     WHERE action_type = 'customer.home_content.publish' AND object_type = 'customer_home_content'
                       AND object_id = :project AND initiated_by = :submitter AND review_status = 'pending_review'
                     ORDER BY evaluated_at, review_id FOR UPDATE
                    """, params, String.class);
            String reason = submitter.equals(actor.id()) ? "提交人撤回送审" : "最高权限撤回送审";
            cancelled.forEach(reviewId -> reviews.cancelPendingReview(reviewId, actor.id(), reason, true));
            boolean draftRemoved = jdbc.update("DELETE FROM customer_home_content_drafts WHERE project_id = :project AND submitted_by = :submitter",
                    params) > 0;
            if (cancelled.isEmpty() && !draftRemoved) {
                throw ApiException.notFound("CUSTOMER_HOME_CONTENT_DRAFT_NOT_FOUND", "这个综合体没有你的送审或待审稿");
            }
            auditEventService.recordSuccess("customer.home_content_draft_withdrawn", CustomerShowcaseService.MANAGE_PERMISSION,
                    "customer_home_content", projectId, null, null, Map.of("project_id", projectId, "draft_submitted_by", submitter,
                            "cancelled_review_ids", String.join(",", cancelled), "draft_removed", draftRemoved));
            return showcase.getHomeContent(projectId, null);
        } catch (RuntimeException failure) {
            auditEventService.recordFailure("customer.home_content_draft_withdraw_failed", CustomerShowcaseService.MANAGE_PERMISSION,
                    "customer_home_content", projectId, null, null, failure instanceof ApiException api ? api.code() : "INTERNAL_ERROR");
            throw failure;
        }
    }
}
