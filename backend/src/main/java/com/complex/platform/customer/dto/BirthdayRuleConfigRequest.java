package com.complex.platform.customer.dto;

/**
 * 后台生日加倍规则配置请求（会员忠诚度 PRD §6 生日加倍）。全国只一份，再提交（改名、改窗口、改倍率）就是新版本，effectiveFrom 为生效起始日期（必填，第 1136 条 1136-R4）。
 * windowType=birthday_day（仅生日当天）/birthday_month（生日当月）；multiplierBasisPoints 须>10000（即>1.0x，对齐 V089 DB CHECK）。
 * 第十八批第 12 条同根：生日加倍规则全平台一套（BSM L831），不带综合体，仅全国范围账号可写。
 * 第 1100 条 1100-R7（BSM:521；规矩 112）：倍率的上下限必填，下限也要大于 1 倍。
 */
public record BirthdayRuleConfigRequest(
        String ruleName,
        String windowType,
        Integer multiplierBasisPoints,
        Integer minMultiplierBasisPoints,
        Integer maxMultiplierBasisPoints,
        String effectiveFrom
) {
}
