package com.complex.platform.ticketing.dto;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

public record TicketPriceRuleRequest(
        String idempotencyKey,
        String operatorNote,
        List<String> evidenceAttachmentIds,
        String ticketTypeId,
        String variantType,
        String priceMode,
        Long weekdayPriceCent,
        Long weekendPriceCent,
        Long holidayPriceCent,
        BigDecimal discountRate,
        String channelId,
        Map<String, Object> eligibilityRule,
        // 第十八批 AW 段 338-R1：price_mode=amount_delta 时的加减金额（分，负数为减免、正数为加价）。
        Long adjustmentAmountCent,
        // 第 1100 条 1100-R10（BSM:2013「须同时配置上下限」）：单位跟定价方式，打折是百分数，固定价与加减金额是分；新人票、学生票、多人票必填。
        BigDecimal minValue,
        BigDecimal maxValue
) {
    /** 向后兼容构造：338-R1 前 12 参 → 加减金额与上下限为空。 */
    public TicketPriceRuleRequest(String idempotencyKey, String operatorNote, List<String> evidenceAttachmentIds, String ticketTypeId,
            String variantType, String priceMode, Long weekdayPriceCent, Long weekendPriceCent, Long holidayPriceCent,
            BigDecimal discountRate, String channelId, Map<String, Object> eligibilityRule) {
        this(idempotencyKey, operatorNote, evidenceAttachmentIds, ticketTypeId, variantType, priceMode, weekdayPriceCent,
                weekendPriceCent, holidayPriceCent, discountRate, channelId, eligibilityRule, null, null, null);
    }
}
