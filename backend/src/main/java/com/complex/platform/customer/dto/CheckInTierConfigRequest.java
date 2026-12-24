package com.complex.platform.customer.dto;

/**
 * 后台连续签到阶梯奖励配置请求（会员忠诚度 PRD §6 连续签到）。全平台一套（1127-R1），同一天数再提交就是它的新版本，effectiveFrom 为生效起始日期（必填，第 1136 条 1136-R4）。
 * streakDays 须>=1、awardPoints 须>=0（对齐 V089 DB CHECK）。仅全国范围账号可写。第 1100 条 1100-R7（BSM:521；规矩 112）：奖励积分的上下限必填。
 */
public record CheckInTierConfigRequest(
        Integer streakDays,
        Long awardPoints,
        Long minAwardPoints,
        Long maxAwardPoints,
        String effectiveFrom
) {
}
