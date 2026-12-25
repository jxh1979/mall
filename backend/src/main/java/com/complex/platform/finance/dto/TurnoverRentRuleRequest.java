package com.complex.platform.finance.dto;

import java.time.LocalDate;
import java.util.List;

/**
 * 建提成租金规则请求（填合同条款时）：挂合同 contractId + 阶梯超额累进 tiers（按 upperBoundCent 升序、末档 upper 为空=无上限）。
 * 保底 minAmountCent 可空=无保底。无封顶（不接受 max）。
 * 第 1120 条：referenceMonths 及上下限＝没按约定回传时的参照期（月），餐饮、零售店必填，别的店不收。
 * 第 1210 条（BSM:521）：抽成比例上下限必填，每一档都按它核；保底额与它的上下限一起填；分档金额上下限两档以上必填，只有一档时填了不存。
 */
public record TurnoverRentRuleRequest(
        String idempotencyKey,
        String operatorNote,
        List<String> evidenceAttachmentIds,
        String contractId,
        String merchantId,
        String ruleName,
        Long minAmountCent,
        LocalDate effectiveFrom,
        LocalDate effectiveTo,
        List<TierInput> tiers,
        Integer referenceMonths,
        Integer referenceMonthsMin,
        Integer referenceMonthsMax,
        Integer rateBpsMin,
        Integer rateBpsMax,
        Long minAmountMinCent,
        Long minAmountMaxCent,
        Long tierUpperMinCent,
        Long tierUpperMaxCent
) {
    public record TierInput(Long upperBoundCent, Integer rateBps) {
    }
}
