package com.complex.platform.customer;

// 文件版本：V0.02

import java.time.Instant;

/** 门票奖励一行（第 884 条）：kind=points 积分行归付款人、含 useCount 个次份、没有核销；kind=growth 成长值行归实际使用的会员、没有付款时点与等待期。 */
public record TicketUseRewardRecord(String id,String orderId,String parentTicketId,int slotIndex,int useIndex,
        String verificationId,String customerId,String projectId,String pointsRuleId,String growthRuleId,
        String waitRuleId,long points,long growth,int waitingHours,Instant verifiedAt,Instant availableAt,
        String status,Instant confirmedAt,long confirmedPoints,Instant reversedAt,String reversalSource,
        String kind,Instant paidAt,int useCount) {}
