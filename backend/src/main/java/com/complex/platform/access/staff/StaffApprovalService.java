package com.complex.platform.access.staff;

// 文件版本：V0.17

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.staff.dto.StaffAdjustmentAppealRequest;
import com.complex.platform.access.staff.dto.StaffEmploymentStatusRequest;
import com.complex.platform.access.staff.dto.StaffPayrollAdjustmentRequest;
import com.complex.platform.access.staff.dto.StaffShiftBatchResult;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.governance.review.SupervisorReviewDecisionRecord;
import com.complex.platform.governance.review.SupervisorReviewEvaluateRequest;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.settlement.RetroText;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 员工业务复用现有审批链；审批记录与实际发布处于同一事务。
 *
 * <p>CG-12（BSM:1478 / BSM:1487 / ENUM:283 / PRD:757、779「须经 HR 与该员工直属领导、向上三级复核后生效」「员工可对扣分提出申诉，
 * 申诉同样报至 HR 与直属领导向上三级裁定，过程与结论均留痕」）：员工状态变更、奖惩入账、员工申诉三类都发起
 * {@code hr_three_levels_up} 档复核（主线＝该员工直属上级链前三级，平行线 hr_review＝人力会签人，须经角色持有 staff.hr.review），
 * 全部通过才写入；申诉链通过＝撤销（冲回原调整，原记录保留），任一节点驳回＝维持。
 */
@Service
public class StaffApprovalService {
    static final String HR_PERMISSION = "staff.hr.review";

    @org.springframework.beans.factory.annotation.Autowired private org.springframework.context.ApplicationEventPublisher events;
    // 第 96 条 96-R2（第十八批裁决 23）：停岗、离职生效时名下在用的设备转待归还
    @org.springframework.beans.factory.annotation.Autowired private com.complex.platform.terminal.TerminalDeviceService terminalDevices;
    // 第十八批 CJ 段第 416 条 416-R2：排班发布审批原件的点位写空间名。
    @org.springframework.beans.factory.annotation.Autowired private com.complex.platform.governance.PlatformRepository platform;
    // 第十八批 FJ 段第 852 条：离职后手机号可能已归别的在职员工，复职时重新登记。
    @org.springframework.beans.factory.annotation.Autowired private StaffLoginNames loginNames;
    /** 第十八批 CJ 段第 416 条 416-R2（PGM:287 日期时间全中文）：排班发布审批原件的起止按北京时间到分钟。 */
    static final java.time.format.DateTimeFormatter TIME =
            java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(com.complex.platform.common.LocalZone.ID);
    /** 第十八批 CW 段第 446 条 446-R1（ENUM:240「员工状态」行「待入职、在职、试岗、停岗、离职」；PGM:287）：状态变更审批原件写中文员工状态。 */
    private static final Map<String, String> EMPLOYMENT_ZH = Map.of("pending_entry", "待入职", "employed", "在职", "trial", "试岗",
            "suspended", "停岗", "departed", "离职");
    private final JdbcStaffRepository repository;
    private final SupervisorReviewService reviews;
    private final AuthorizationService authorization;
    private final ObjectMapper json;
    private final AuditEventService audit;
    private final com.complex.platform.access.AccessService access;
    private final com.complex.platform.auth.SessionIssuer sessions;

    public StaffApprovalService(JdbcStaffRepository repository, SupervisorReviewService reviews,
            AuthorizationService authorization, ObjectMapper json, AuditEventService audit,
            com.complex.platform.access.AccessService access, com.complex.platform.auth.SessionIssuer sessions) {
        this.repository = repository;
        this.reviews = reviews;
        this.authorization = authorization;
        this.json = json;
        this.audit = audit;
        this.access = access;
        this.sessions = sessions;
    }

    /** CG-12：发起员工状态变更复核（不写入 staff_profiles），返回复核单。 */
    SupervisorReviewDecisionRecord submitEmploymentStatus(StaffProfileRecord profile, StaffEmploymentStatusRequest request, String reason) {
        repository.lockEmploymentStatusSubmission(profile.id());
        String before = profile.employmentStatus() == null ? "" : profile.employmentStatus();
        Instant effectiveAt = request.effectiveAt() == null ? Instant.now() : request.effectiveAt();
        var review = reviews.evaluate(new SupervisorReviewEvaluateRequest(request.idempotencyKey() + ":review", reason,
                List.of(), SupervisorReviewService.STAFF_EMPLOYMENT_STATUS_ACTION, "staff_profile", profile.id(), 0L,
                "员工 " + displayName(profile) + " 状态 " + EMPLOYMENT_ZH.getOrDefault(before, before) + " → "
                        + EMPLOYMENT_ZH.getOrDefault(request.employmentStatus(), request.employmentStatus())
                        + "；生效时间 " + TIME.format(effectiveAt) + "（须审批通过）：" + reason,
                null, List.of(), profile.userId()));
        repository.saveEmploymentStatusRevision(review.reviewId(), profile.id(), profile.userId(), before, request.employmentStatus(),
                reason, authorization.currentActor().id(), effectiveAt);
        if ("approved".equals(review.reviewStatus())) afterDecision(review); // 最高权限本人发起，不经审批
        return review;
    }

    /** CG-12：发起奖惩复核（不入账），奖惩记录 id 预分配为复核对象 id，通过后以同一 id 入账。 */
    SupervisorReviewDecisionRecord submitPayrollAdjustment(StaffPayrollAdjustmentRequest request) {
        String id = "adj_" + UUID.randomUUID();
        String userId = request.userId().trim();
        String reason = request.reason().trim();
        var review = reviews.evaluate(new SupervisorReviewEvaluateRequest(request.idempotencyKey() + ":review", reason,
                List.of(), SupervisorReviewService.STAFF_ADJUSTMENT_ACTION, "staff_payroll_adjustment", id, request.amountCent(),
                ("bonus".equals(request.adjType()) ? "奖励 " : "扣罚 ") + nameOf(repository, userId) + " " + request.month() + " "
                        + java.math.BigDecimal.valueOf(request.amountCent(), 2).toPlainString() + " 元："
                        + reason, null, List.of(), userId));
        repository.saveAdjustmentRequest(id, review.reviewId(), userId, request.month(), request.adjType(), request.amountCent(), reason,
                authorization.currentActor().id());
        if ("approved".equals(review.reviewStatus())) afterDecision(review);
        return review;
    }

    /** CG-12：员工对已生效扣罚提出申诉，同链裁定。 */
    StaffAdjustmentAppealRecord submitAdjustmentAppeal(JdbcStaffRepository.AdjustmentRow adjustment, StaffAdjustmentAppealRequest request,
            String employeeId) {
        String id = "apl_" + UUID.randomUUID();
        String reason = request.reason().trim();
        var review = reviews.evaluate(new SupervisorReviewEvaluateRequest(request.idempotencyKey() + ":review", reason,
                List.of(), SupervisorReviewService.STAFF_ADJUSTMENT_APPEAL_ACTION, "staff_payroll_adjustment_appeal", id, adjustment.amountCent(),
                "员工 " + nameOf(repository, employeeId) + " 申诉扣罚（原扣罚单 " + adjustment.id() + "，" + adjustment.month() + "，"
                        + java.math.BigDecimal.valueOf(adjustment.amountCent(), 2).toPlainString() + " 元，原事由 " + adjustment.reason() + "）：" + reason, null, List.of(), employeeId));
        var record = new StaffAdjustmentAppealRecord(id, adjustment.id(), employeeId, adjustment.month(), adjustment.adjType(),
                adjustment.amountCent(), reason, review.reviewId(), "pending", null, employeeId, Instant.now(), null);
        repository.saveAppeal(record);
        audit.recordSuccess("staff.payroll.adjustment_appeal_submitted", "staff.payroll.view_mine", "staff_payroll_adjustment_appeal", id,
                null, request.idempotencyKey(), Map.of("adjustment_id", adjustment.id(), "user_id", employeeId, "review_id", review.reviewId(),
                        "reason", reason));
        return record;
    }

    private static String displayName(StaffProfileRecord profile) {
        return profile.name() == null || profile.name().isBlank() ? profile.userId() : profile.name() + "（" + profile.userId() + "）";
    }

    /** 第十八批裁决 100（规矩 40）：审批原件写到人写「姓名（账号）」，取不到档案或姓名为空的只写账号编号（同 AuditController.exportRow 操作人列、18DA 改正申请页提交人）。 */
    static String nameOf(JdbcStaffRepository repository, String userId) {
        return repository.findProfileByUserId(userId).map(StaffApprovalService::displayName).orElse(userId);
    }

    StaffShiftBatchResult submitShifts(List<StaffShiftRecord> drafts, String key) {
        repository.requireDistinctNightDutyDrafts(drafts);
        String actor = authorization.currentActor().id();
        // 第十八批 CJ 段第 416 条 416-R2（BSM:1474「排班表最终发布须经该主管的上一级审批后生效。」；PGM:287）：上一级看得懂的原件——起止为北京时间
        // 到分钟，点位为空间名（取不到的照写编号，未选写「未指定」），夜班职责写职责句（项目恒为员工登记项目，不写编号）。单条与按周批量都经此处。
        Map<String, String> spaceNames = new java.util.HashMap<>();
        String proposal = drafts.stream().map(draft -> {
            var before = repository.findShiftById(draft.id()).orElse(null);
            String name = nameOf(repository, draft.userId());
            return name + "：" + (before == null ? "新增" : TIME.format(before.startAt()) + " 至 " + TIME.format(before.endAt()))
                    + " → " + TIME.format(draft.startAt()) + " 至 " + TIME.format(draft.endAt())
                    + "；夜班值班职责：" + (draft.nightDutyProjectId() == null ? "无" : "承担所属项目本日夜班值班经理职责")
                    + "；点位：" + (draft.pointSpaceIds().isEmpty() ? "未指定" : draft.pointSpaceIds().stream()
                            .map(id -> spaceNames.computeIfAbsent(id, spaceId -> platform.findSpaceById(spaceId)
                                    .map(com.complex.platform.governance.SpaceRecord::spaceName)
                                    .filter(spaceName -> !spaceName.isBlank()).orElse(spaceId)))
                            .collect(java.util.stream.Collectors.joining("、")))
                    + "；缘由：" + (draft.note() == null ? "新排班" : draft.note());
        }).collect(java.util.stream.Collectors.joining("\n"));
        var review = reviews.evaluate(new SupervisorReviewEvaluateRequest(key + ":review", "排班发布审批",
                List.of(), "staff.shift.publish", "staff_shift_batch", "batch_" + UUID.randomUUID(),
                0L, proposal, null, List.of()));
        int created = 0;
        for (var draft : drafts) {
            var before = repository.findShiftById(draft.id()).orElse(null);
            if (before == null) created++;
            repository.saveShiftRevision(draft.id(), review.reviewId(), encode(before), encode(draft), actor);
        }
        return new StaffShiftBatchResult(created, drafts.size() - created,
                drafts.stream().map(row -> row.awaitingReview(review.reviewId())).toList(),
                review.reviewId(), "pending_review");
    }

    SupervisorReviewDecisionRecord submitPenaltyCap(StaffNumericSetting value,
            com.complex.platform.access.staff.dto.StaffPenaltyCapRequest request) {
        var before = repository.numericSetting("payroll_penalty_cap_bps", "global");
        var review = reviews.evaluate(new SupervisorReviewEvaluateRequest(request.idempotencyKey()+":review", request.reason(),
                List.of(), "staff.payroll.penalty_cap.adjust", "staff_penalty_cap", "cap_"+UUID.randomUUID(),
                0L, "普通扣除上限 " + RetroText.bps(before.value()) + " → " + RetroText.bps(value.value())
                        + "；允许下限 " + RetroText.bps(before.minValue()) + " → " + RetroText.bps(value.minValue())
                        + "；允许上限 " + RetroText.bps(before.maxValue()) + " → " + RetroText.bps(value.maxValue()) + "；事由 " + request.reason(),
                null, request.parallelLines()));
        repository.savePenaltyCapRevision(review.reviewId(), before, value, authorization.currentActor().id());
        return review;
    }

    @EventListener
    @Transactional
    public void afterDecision(SupervisorReviewDecisionRecord decision) {
        if (SupervisorReviewService.STAFF_ADJUSTMENT_APPEAL_ACTION.equals(decision.actionType())) {
            decideAppeal(decision);
            return;
        }
        if (!"approved".equals(decision.reviewStatus())) return;
        if (SupervisorReviewService.STAFF_EMPLOYMENT_STATUS_ACTION.equals(decision.actionType())) {
            applyEmploymentStatus(decision.reviewId(), Instant.now());
            return;
        }
        if (SupervisorReviewService.STAFF_ADJUSTMENT_ACTION.equals(decision.actionType())) {
            applyAdjustment(decision.reviewId());
            return;
        }
        if ("staff.payroll.penalty_cap.adjust".equals(decision.actionType())) {
            repository.applyPenaltyCapRevision(decision.reviewId());
            return;
        }
        if (!"staff.shift.publish".equals(decision.actionType())) return;
        for (var revision : repository.shiftRevisions(decision.reviewId(), null, true)) {
            if (revision.appliedAt() == null) {
                repository.publishShiftRevision(revision, decode(revision.beforeValue()), decode(revision.afterValue()));
            }
        }
    }

    // 第十八批 DH 段第 395 条 EC-R2 四 d：离职生效时转卡座提成追溯扣回应收；字段注入，单测未注入不调。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    org.springframework.beans.factory.ObjectProvider<com.complex.platform.settlement.CommissionRetroRecovery> retroRecovery;

    // 1103-R3：字段注入，单测未注入不调。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PlatformAdminService platformAdmins;

    /** CG-12：全部通过 → 写入员工状态（departed 即「生效即转离职」）；复核期间状态已被别的已生效复核改动则拒绝，须重新发起。 */
    @Transactional
    public void applyEmploymentStatus(String reviewId, Instant checkedAt) {
        var row = repository.lockPendingEmploymentStatusRevision(reviewId).orElse(null);
        if (row == null || ((java.sql.Timestamp) row.get("effective_at")).toInstant().isAfter(checkedAt)) return;
        String profileId = row.get("profile_id").toString();
        String before = row.get("before_status").toString();
        String after = row.get("after_status").toString();
        StaffProfileRecord profile = repository.findProfileById(profileId)
                .orElseThrow(() -> ApiException.notFound("STAFF_PROFILE_NOT_FOUND", "员工档案不存在"));
        String current = profile.employmentStatus() == null ? "" : profile.employmentStatus();
        if (!current.equals(before)) {
            throw ApiException.conflict("EMPLOYMENT_STATUS_CHANGED", "员工状态在复核期间已被其他已生效复核变更，请重新发起");
        }
        if ("departed".equals(before) && !"departed".equals(after)) loginNames.assign(profile.userId(), profile.phone());
        repository.saveProfile(profile.withEmploymentStatus(after, checkedAt));
        if (java.util.Set.of("suspended", "departed").contains(after)) {
            access.revokeEmploymentGrants(profile.userId(), reviewId, String.valueOf(row.get("initiated_by")), checkedAt);
            // 1103-R3（BSM:588、PGM:581）：权限判定认账号类型，只撤角色的话复职后会原样恢复平台管理员
            if (platformAdmins != null) platformAdmins.revokeOnEmploymentStop(profile.userId(), reviewId);
            sessions.revokeUserSessions(profile.userId());
            // 第 96 条 96-R2（ENUM:240、PGM:581 设备交接继续办理；第十八批裁决 23「停岗离职转待归还」）
            terminalDevices.markHeldDevicesPendingReturn(profileId, reviewId,
                    "suspended".equals(after) ? "员工停岗生效" : "员工离职生效", checkedAt);
        }
        repository.markEmploymentStatusRevisionApplied(reviewId);
        // EC-R2 四 d（已-7「已结算完的记成应收，财务去追」）：离职那个月的月薪单早已定格、上面还有没扣完的追溯扣回，只有这里能接住。
        if ("departed".equals(after) && retroRecovery != null) {
            retroRecovery.ifAvailable(r -> r.bookReceivables(profile.userId(), false));
        }
        audit.recordSuccess("staff.profile.employment_status_changed", "staff.profile.review", "staff_profile", profileId, null, null,
                Map.of("before", before, "after", after, "reason", String.valueOf(row.get("reason")), "review_id", reviewId,
                        "initiated_by", String.valueOf(row.get("initiated_by"))));
    }

    /** CG-12：全部通过 → 奖惩入账。 */
    private void applyAdjustment(String reviewId) {
        var row = repository.lockPendingAdjustmentRequest(reviewId).orElse(null);
        if (row == null) return;
        String id = row.get("id").toString();
        String userId = row.get("user_id").toString();
        repository.insertPayrollAdjustment(id, userId, row.get("month").toString(), row.get("adj_type").toString(),
                ((Number) row.get("amount_cent")).longValue(), row.get("reason").toString(), row.get("initiated_by").toString(), Instant.now());
        repository.markAdjustmentRequestApplied(reviewId);
        audit.recordSuccess("staff.payroll.adjustment_added", "staff.payroll.manage", "staff_payroll_adjustment", id, null, null,
                Map.of("user_id", userId, "month", row.get("month").toString(), "adj_type", row.get("adj_type").toString(),
                        "amount_cent", ((Number) row.get("amount_cent")).longValue(), "reason", row.get("reason").toString(),
                        "review_id", reviewId));
    }

    /** CG-12：申诉裁定——链全部通过＝撤销（冲回原调整，原记录保留）；任一节点驳回＝维持。过程（节点裁决）与结论均留痕。 */
    private void decideAppeal(SupervisorReviewDecisionRecord decision) {
        var appeal = repository.lockPendingAppealByReview(decision.reviewId()).orElse(null);
        if (appeal == null) return;
        Instant now = Instant.now();
        String decidedBy = authorization.currentActor() == null ? null : authorization.currentActor().id();
        if ("approved".equals(decision.reviewStatus())) {
            String reversalId = "adj_" + UUID.randomUUID();
            repository.insertPayrollAdjustment(reversalId, appeal.userId(), appeal.month(), "penalty_reversal", appeal.amountCent(),
                    "申诉撤销冲回：" + appeal.adjustmentId(), decidedBy, now, appeal.adjustmentId());
            repository.decideAppeal(appeal.id(), "revoked", reversalId, now);
            events.publishEvent(new StaffPayrollService.CorrectionRequested(appeal.userId(),appeal.month(),decision.reviewId(),appeal.adjustmentId()));
            audit.recordSuccess("staff.payroll.adjustment_reversed", "staff.payroll.manage", "staff_payroll_adjustment", reversalId, null, null,
                    Map.of("reversal_of", appeal.adjustmentId(), "appeal_id", appeal.id(), "amount_cent", appeal.amountCent(),
                            "user_id", appeal.userId(), "month", appeal.month()));
            audit.recordSuccess("staff.payroll.adjustment_appeal_decided", "staff.payroll.manage", "staff_payroll_adjustment_appeal", appeal.id(),
                    null, null, Map.of("conclusion", "revoked", "review_id", decision.reviewId(), "reversal_adjustment_id", reversalId));
        } else if ("rejected".equals(decision.reviewStatus())) {
            repository.decideAppeal(appeal.id(), "upheld", null, now);
            audit.recordSuccess("staff.payroll.adjustment_appeal_decided", "staff.payroll.manage", "staff_payroll_adjustment_appeal", appeal.id(),
                    null, null, Map.of("conclusion", "upheld", "review_id", decision.reviewId()));
        }
    }

    public record History(String revisionId, String reviewId, StaffShiftRecord before, StaffShiftRecord after,
            java.time.Instant appliedAt) {}

    List<History> history(String shiftId) {
        return repository.shiftRevisions(null, shiftId, false).stream()
                .map(row -> new History(row.id(), row.reviewId(), decode(row.beforeValue()), decode(row.afterValue()), row.appliedAt())).toList();
    }

    private String encode(StaffShiftRecord record) {
        if (record == null) return null;
        try { return json.writeValueAsString(record); }
        catch (java.io.IOException e) { throw ApiException.conflict("SHIFT_SNAPSHOT_FAILED", "排班记录保存失败"); }
    }

    private StaffShiftRecord decode(String value) {
        if (value == null) return null;
        try { return json.readValue(value, StaffShiftRecord.class); }
        catch (java.io.IOException e) { throw ApiException.conflict("SHIFT_SNAPSHOT_FAILED", "排班历史记录读取失败"); }
    }
}
