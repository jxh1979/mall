package com.complex.platform.inventory.dto;

// 文件版本：V0.01

import java.util.List;

/** 报损单登记之后各动作的请求体：补传现场照片视频、废弃前财务确认、主管更正。 */
public final class DamageReportRequests {
    private DamageReportRequests() {
    }

    /** 两栏至少一栏非空；追加，不覆盖已有的。 */
    public record Evidence(String idempotencyKey, List<String> photoAttachmentIds, List<String> videoAttachmentIds) {
    }

    public record Confirmation(String idempotencyKey, String note) {
    }

    /** replacement 为空就是整笔作废。 */
    public record Correction(String idempotencyKey, String reason, Replacement replacement) {
    }

    /** 更正后的内容：瓶数与毫升二选一；报损情形、说明、照片视频沿用原单。 */
    public record Replacement(String itemId, String locationId, Integer quantity, Integer volumeMl) {
    }
}
