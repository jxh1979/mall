package com.complex.platform.floorplan.dto;

import java.util.List;

/** candidateReviews：第 586 条 586-R1 人工复核结果（类型、对应铺位）；没给的候选照来源文件里的类型与对应对象算。 */
public record FloorPlanImportPublishRequest(
        String idempotencyKey,
        String operatorNote,
        List<String> candidateIds,
        List<CandidateReview> candidateReviews
) {
    public FloorPlanImportPublishRequest {
        candidateIds = candidateIds == null ? List.of() : List.copyOf(candidateIds);
        candidateReviews = candidateReviews == null ? List.of() : List.copyOf(candidateReviews);
    }

    /** 向后兼容构造（无 candidateReviews）。 */
    public FloorPlanImportPublishRequest(String idempotencyKey, String operatorNote, List<String> candidateIds) {
        this(idempotencyKey, operatorNote, candidateIds, null);
    }

    public record CandidateReview(String candidateId, String shapeType, String spaceId) {
    }
}
