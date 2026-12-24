package com.complex.platform.customer.dto;

/**
 * 后台连续签到阶梯奖励配置请求（会员忠诚度 PRD §6 连续签到）。id 为空=新增、非空=更新。
 * streakDays 须>=1、awardPoints 须>=0（对齐 V089 DB CHECK）；projectId 有全国范围授权的留空＝全平台档位，
 * 项目级管理员由 token scope 覆盖。第 1100 条 1100-R7（BSM:521；规矩 112）：状态为在用时奖励积分的上下限必填。
 */
public record CheckInTierConfigRequest(
        String id,
        String projectId,
        Integer streakDays,
        Long awardPoints,
        Long minAwardPoints,
        Long maxAwardPoints,
        String status
) {
}
