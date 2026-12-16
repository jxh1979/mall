package com.complex.platform.dividend;

// 文件版本：V0.01

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.dividend.DividendRecords.DividendPlanRecord;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import com.complex.platform.governance.review.SupervisorReviewService;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DS 段第 729 条 729-R2（规矩 48「送审的申请没批的能撤回：申请人自己撤回，审批人那边的单子一并撤掉；已批未执行的不点执行即可」；
 * 2026-12-15 18DS 控制席判定第 3、4 点；JDS-28 只限提交人本人或最高权限；JDS-29 不填理由、不另发通知，只留审计）：分红方案待审批版本撤回。
 * 版本记已撤回，审批链上没审的节点作废、复核单记已撤回（不发定案事件）；该商户随即可再提交新版本。已批准待生效的版本不能撤（不要的话另提一版晚一天的新版本）。
 */
@Service
public class DividendPlanWithdrawService {

    private final JdbcTemplate jdbc;
    private final AuthorizationService auth;
    private final AuditedOperationExecutor operations;
    private final SupervisorReviewService reviews;
    private final DividendRepository repository;

    public DividendPlanWithdrawService(JdbcTemplate jdbc, AuthorizationService auth, AuditedOperationExecutor operations,
                                       SupervisorReviewService reviews, DividendRepository repository) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.operations = operations;
        this.reviews = reviews;
        this.repository = repository;
    }

    /** 不是提交人也不是最高权限 403 DIVIDEND_PLAN_SUBMITTER_ONLY；不在待审批 409 DIVIDEND_PLAN_NOT_WITHDRAWABLE。 */
    @Transactional
    public DividendPlanRecord withdraw(String planId, DividendTaxRateService.WithdrawRequest request) {
        auth.requirePermission(DividendService.MANAGE_PERM);
        auth.requirePlatformScope();
        return operations.executeWrite("withdrawDividendPlanVersion", request == null ? null : request.idempotencyKey(), Map.of("id", planId),
                DividendPlanRecord.class,
                AuditedOperation.of("dividend.plan_withdrawn", "dividend.plan_withdraw_failed", DividendService.MANAGE_PERM, DividendService.PLAN_TYPE),
                () -> {
                    AccessActor actor = auth.currentActor();
                    Map<String, Object> row = jdbc.queryForList("SELECT status, updated_by, review_id FROM dividend_plans WHERE id = ? FOR UPDATE", planId)
                            .stream().findFirst().orElseThrow(() -> ApiException.notFound("DIVIDEND_PLAN_NOT_FOUND", "分红方案不存在：" + planId));
                    if (!actor.id().equals(row.get("updated_by")) && !auth.isMasterAuthority(actor)) {
                        throw ApiException.forbidden("DIVIDEND_PLAN_SUBMITTER_ONLY", "只有提交人本人或最高权限可以撤回");
                    }
                    if (!"pending_review".equals(row.get("status"))) {
                        throw ApiException.conflict("DIVIDEND_PLAN_NOT_WITHDRAWABLE", "只有待审批的方案版本可以撤回");
                    }
                    reviews.cancelPendingReview((String) row.get("review_id"), actor.id(), "分红方案调整已撤回", true);
                    jdbc.update("UPDATE dividend_plans SET status = 'withdrawn' WHERE id = ? AND status = 'pending_review'", planId);
                    return repository.findPlanById(planId).orElseThrow();
                },
                saved -> ((DividendPlanRecord) saved).id(), Map.of());
    }
}
