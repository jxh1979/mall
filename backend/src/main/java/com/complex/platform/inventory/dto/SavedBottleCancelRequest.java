package com.complex.platform.inventory.dto;

import java.util.List;

/**
 * 存酒作废请求（A1/REQ-32 + R5 T6 库存域内复核；受理争议也用它，只读原因）。
 *
 * <p>全部存酒作废（第 1217 条，不分价值高低）须提供<b>照片 + 视频双证据</b>（{@code photoAttachmentIds} 与
 * {@code videoAttachmentIds} 各非空，真正区分类型，替换旧"附件数≥2 不分类型"弱校验），
 * 提交后不直接作废，建库存域内复核（pending），主管 approve 后才真正作废。{@code evidenceAttachmentIds} 保留为兼容字段
 * （不单独作为放行判据）。
 */
public record SavedBottleCancelRequest(
        String idempotencyKey,
        String operatorNote,
        List<String> evidenceAttachmentIds,
        String reason,
        List<String> photoAttachmentIds,
        List<String> videoAttachmentIds
) {
}
