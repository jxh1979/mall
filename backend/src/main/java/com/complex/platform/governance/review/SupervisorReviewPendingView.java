package com.complex.platform.governance.review;

// 文件版本：V0.01

/**
 * 第十八批 DR 段第 622 条 622-R6（2026-12-15 18DR 控制席判定第 2 点，JDR2-02）：待复核清单一行＝复核单（与审批原件同形，带生效起始日期与生效时机）与排期，
 * 另带 masterNodeCurrent——当前节点里有最高权限节点（「今天」「以后」两句只在这时写，上级批了并不生效）；没有生效时机的行为空。
 */
public record SupervisorReviewPendingView(SupervisorReviewOriginalView decision, SupervisorReviewRepository.ReviewSchedule schedule,
                                          Boolean masterNodeCurrent) {
}
