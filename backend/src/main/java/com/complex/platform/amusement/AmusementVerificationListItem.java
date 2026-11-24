package com.complex.platform.amusement;

import com.fasterxml.jackson.annotation.JsonIgnore;
import java.time.Instant;

/**
 * 游乐核销记录 只读列表项（阶段3 后台展示）。
 *
 * <p>在核销记录本体列上叠加「关联通票号」：经 ticket_verifications.amusement_verification_id
 * 反查 verification_no（D3 交叉引用）。非游乐正路核销/历史记录该列为 null。
 * 只读投影，不参与任何写路径（核销/容量/释放主逻辑均不经过本记录）。
 * merchantId 为核销当时项目的所属游乐商户（第十八批 DA 段第 435 条，第十八批裁决 99②），只用于商户账号过滤，不出接口。
 * projectName 为核销所属游乐项目的名称（按 project_id 取 amusement_projects）：项目改正所属商户后原商户已查不到该项目，页面按它写项目名、不写编号。
 */
public record AmusementVerificationListItem(
        String id,
        String projectId,
        String sessionId,
        String deviceId,
        String staffId,
        String verificationResult,
        int verifiedPeople,
        String direction,
        Instant createdAt,
        Instant releasedAt,
        String entryVerificationId,
        String entitlementId,
        String locationPointId,
        String linkedTicketNo,
        String projectName,
        @JsonIgnore
        String merchantId
) {
}
