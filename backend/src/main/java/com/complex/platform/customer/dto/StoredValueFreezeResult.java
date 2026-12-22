package com.complex.platform.customer.dto;

// 文件版本：V0.01

/** 第十八批 EC 段第 464、638 条：冻结、解冻与撤回申请的结果；商户卡当场生效，申请三项为空。 */
public record StoredValueFreezeResult(
        String accountId,
        String accountStatus,
        String requestId,
        String requestStatus,
        String reviewId
) {
}
