package com.complex.platform.finance;

import java.time.Instant;
import java.time.LocalDate;

/**
 * 退款自助额度（refund_authority_limits，V156）：某主体（员工/职级）在某退款域的单笔自助额度（分）。
 * 退款金额 ≤ limitAmountCent 时该主体可自助自动退（无需人工复核）；超过则进复核。min、max 为额度的下限、上限（分），空＝还没填。
 * 第 1136 条起按版本留存：effectiveFrom 生效起始日期（空＝自始有效），status 为 active 在用或在审草案、scheduled 待生效、inactive 已被替换，updatedBy 起草人（批准后为批准人）。
 */
public record RefundAuthorityLimitRecord(
        String id,
        String subjectType,
        String subjectId,
        String refundDomain,
        long limitAmountCent,
        Long minLimitAmountCent,
        Long maxLimitAmountCent,
        String projectId,
        LocalDate effectiveFrom,
        String status,
        boolean isDraft,
        String updatedBy,
        Instant createdAt,
        Instant updatedAt
) {
    /** 在用的一版，不带上下限（还没填）、自始有效。 */
    public RefundAuthorityLimitRecord(String id, String subjectType, String subjectId, String refundDomain, long limitAmountCent, String projectId,
            String status, Instant createdAt, Instant updatedAt) {
        this(id, subjectType, subjectId, refundDomain, limitAmountCent, null, null, projectId, null, status, false, null, createdAt, updatedAt);
    }
}
