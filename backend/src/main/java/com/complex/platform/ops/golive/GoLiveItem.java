package com.complex.platform.ops.golive;

// 文件版本：V0.01

import java.time.Instant;
import java.util.List;

/**
 * 上线流程的一项。mode：auto 系统核对、manual 人工填写；status：done 已完成、missing 还差、not_applicable 不适用。
 * pageIds 是去填写的后台页面编号，没有页面的为空；filledBy 是填结果或标不适用的人。
 */
public record GoLiveItem(String key, String category, String name, String mode, String fillWhere, List<String> pageIds, String fillOwner,
        String status, List<String> missing, String result, List<String> evidenceAttachmentIds, String notApplicableReason,
        String filledBy, String filledByName, Instant filledAt) {
}
