package com.complex.platform.bar;

// 文件版本：V0.02

import java.util.List;

/**
 * 财务复核平账请求。长款须填录像查明的原因（第十八批 R 段 142-R1；BSM:1082「长款同样必须登记，并由财务调取视频录像查明差额产生的原因」）。
 * 第十八批 ED 段第 640 条（2026-12-01 看-17「要求录入补足实际金额，补款人、补款方式和凭证……金额不足不允许平账」）：短款须填实际补足金额、
 * 补款方式（cash、pos、aggregate_pay、bank_transfer）与绑定本班次的凭证。有成员（同一钱箱多人当班）的班次，补款人 responsibleUserId（须是本班次
 * 当班收银员）与当班组共同补足 shortageRepaidByGroup 二选一；没有成员的由系统记开班收银员（BSM:1082「单人当班……由该收银员补足；
 * 多人共同使用同一钱箱时，由整个当班组共同补足。」）。
 */
public record BarShiftResolveRequest(
        String idempotencyKey,
        String overageCause,
        String responsibleUserId,
        Long shortageRepaidCent,
        String shortageRepayMethod,
        Boolean shortageRepaidByGroup,
        List<String> evidenceAttachmentIds
) {
}
