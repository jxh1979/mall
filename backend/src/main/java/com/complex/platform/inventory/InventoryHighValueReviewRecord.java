package com.complex.platform.inventory;

// 文件版本：V0.04

import java.time.Instant;
import java.util.List;

/**
 * R5 T6（库存域内自建）高价值复核（inventory_high_value_reviews）。
 *
 * <p>裁决②：高价值复核 = 库存域内自建，不走 governance/SupervisorReview。报损（damage_report）/
 * 盘点差异（stock_variance）/存酒作废（saved_bottle_void）命中 {@code is_high_value} 时，<b>不直接生效</b>，
 * 改为建本复核（{@code pending}）并要求<b>照片 + 视频双证据</b>（{@code photoAttachmentIds} 与
 * {@code videoAttachmentIds} 各非空）。主管 approve 后动作才生效，reject 则回滚（保持原态/不扣减）。
 *
 * <p>{@code subjectType} 取值：{@code damage_report}/{@code stock_variance}/{@code saved_bottle_void}/
 * {@code saved_bottle_stock_disposal}（OBS-13-02 存酒库房存货处置，门店主管与财务两道审批）；
 * {@code subjectId} 关联 movement/adjustment/saved_bottle。{@code reviewStatus}：pending/approved/rejected。
 * <p>{@code subjectSummary}（第十八批第 24 条 24-R2，只读）：后台复核页列表连表取的复核对象摘要，写入不落库。
 */
public record InventoryHighValueReviewRecord(
        String id,
        String subjectType,
        String subjectId,
        List<String> photoAttachmentIds,
        List<String> videoAttachmentIds,
        String reviewStatus,
        String reviewerUserId,
        String reason,
        Instant createdAt,
        Instant reviewedAt,
        // C3：复核单归属商户（建单时由 createPending 从 currentMerchantScope 落库），
        // reviewInternal 据此拒绝跨商户翻转他人复核单（含 reject 分支）。历史行由 V237 从 subject 回填。
        String merchantId,
        // OBS-13-02：发起人与两道审批人（审批人不得是发起人、两道不得同一人，同赔付方案审批）。
        String createdBy,
        String supervisorApprovedBy,
        String financeApprovedBy,
        SubjectSummary subjectSummary
) {
    /** 复核对象摘要：报损、盘点差异、存酒库房处置取调整单的物品、数量、单位、库位、调整类型与原因；存酒作废取存酒编号、物品、剩余量与作废原因（第十八批 AP 段 252-R1）；报已开瓶余量的带毫升数、数量为 0（第 570 条）。 */
    public record SubjectSummary(String itemName, Integer quantity, String unit, String locationId, String adjustmentType,
            String reason, String savedBottleId, Integer volumeMl) {
    }

    public InventoryHighValueReviewRecord(String id, String subjectType, String subjectId, List<String> photoAttachmentIds,
            List<String> videoAttachmentIds, String reviewStatus, String reviewerUserId, String reason, Instant createdAt,
            Instant reviewedAt, String merchantId, String createdBy, String supervisorApprovedBy, String financeApprovedBy) {
        this(id, subjectType, subjectId, photoAttachmentIds, videoAttachmentIds, reviewStatus, reviewerUserId, reason, createdAt,
                reviewedAt, merchantId, createdBy, supervisorApprovedBy, financeApprovedBy, null);
    }

    InventoryHighValueReviewRecord withSubjectSummary(SubjectSummary summary) {
        return new InventoryHighValueReviewRecord(id, subjectType, subjectId, photoAttachmentIds, videoAttachmentIds, reviewStatus,
                reviewerUserId, reason, createdAt, reviewedAt, merchantId, createdBy, supervisorApprovedBy, financeApprovedBy, summary);
    }

    public InventoryHighValueReviewRecord(String id, String subjectType, String subjectId, List<String> photoAttachmentIds,
            List<String> videoAttachmentIds, String reviewStatus, String reviewerUserId, String reason, Instant createdAt,
            Instant reviewedAt, String merchantId) {
        this(id, subjectType, subjectId, photoAttachmentIds, videoAttachmentIds, reviewStatus, reviewerUserId, reason, createdAt,
                reviewedAt, merchantId, null, null, null);
    }
}
