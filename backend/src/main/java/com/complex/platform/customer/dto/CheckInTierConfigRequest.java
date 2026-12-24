package com.complex.platform.customer.dto;

/**
 * 后台连续签到阶梯奖励配置请求（会员忠诚度 PRD §6 连续签到）。同一综合体、同一天数再提交就是它的新版本，effectiveFrom 为生效起始日期（必填，第 1136 条 1136-R4）。
 * streakDays 须>=1、awardPoints 须>=0（对齐 V089 DB CHECK）；projectId 有全国范围授权的留空＝全平台档位，
 * 项目级管理员由 token scope 覆盖。第 1100 条 1100-R7（BSM:521；规矩 112）：奖励积分的上下限必填。
 */
public record CheckInTierConfigRequest(
        String projectId,
        Integer streakDays,
        Long awardPoints,
        Long minAwardPoints,
        Long maxAwardPoints,
        String effectiveFrom
) {
}
