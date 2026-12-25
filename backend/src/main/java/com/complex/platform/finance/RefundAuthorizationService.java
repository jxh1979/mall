package com.complex.platform.finance;

import org.springframework.stereotype.Service;

/**
 * 退款分级授权引擎（审计 A2 升级），管票务、酒吧两域的退款。用户 2026-08-09 裁决删掉「既定规则自动退」，只剩两档。
 *
 * <p>把一笔退款判到两档之一：
 * <ol>
 *   <li>{@link RefundTier#WITHIN_LIMIT}：金额 ≤ 发起人在该域该综合体的自助额度 → 员工当场自助、自动完成。</li>
 *   <li>{@link RefundTier#REVIEW_REQUIRED}：超额度/无额度 → 进人工复核（复核时强制审批人≠发起人，由调用方落实，见 Stage B）。</li>
 * </ol>
 *
 * <p>默认（无任何额度配置）→ 一律 REVIEW_REQUIRED，最安全（不自动放行任何退款）。
 * 额度查找：先精确域，再回退 all 域；每次查找内部按综合体「精确 projectId → 全局(NULL)」优先（仓储层保证）。
 *
 * <p>AUD-008：{@code projectId} 为权威综合体归属，由调用方从原订单/账单/支付/操作者 scope 推导（不信任请求体）。
 * 不同综合体的同一员工各自独立命中，绝不跨综合体串配置。
 *
 * <p>第 1137 条 1137-R2：财务退款不按额度拒，由付款确认把关；finance 域的额度只供上线核对（BSM:1970）。
 */
@Service
public class RefundAuthorizationService {

    public enum RefundTier { WITHIN_LIMIT, REVIEW_REQUIRED }

    private final RefundAuthorizationRepository repository;

    public RefundAuthorizationService(RefundAuthorizationRepository repository) {
        this.repository = repository;
    }

    /**
     * @param refundDomain  退款域：ticket/bar/finance
     * @param amountCent    退款金额（分）
     * @param actorId       发起人 id（可空：无上下文/系统发起 → 不享额度自助）
     * @param projectId     权威综合体 id（可空=全局/无综合体上下文；由调用方从业务对象/操作者 scope 推导，不信任请求体）
     */
    public RefundTier classify(String refundDomain, long amountCent, String actorId, String projectId) {
        if (actorId != null && !actorId.isBlank()) {
            long limit = repository.findActiveLimit("staff", actorId, refundDomain, projectId)
                    .or(() -> repository.findActiveLimit("staff", actorId, "all", projectId))
                    .map(RefundAuthorityLimitRecord::limitAmountCent)
                    .orElse(-1L);
            if (limit >= 0 && amountCent <= limit) {
                return RefundTier.WITHIN_LIMIT;
            }
        }
        return RefundTier.REVIEW_REQUIRED;
    }
}
