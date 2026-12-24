package com.complex.platform.finance.dto;

/**
 * F-OPS-08 提交一版物业费单价（落草案，另一人转正后按 effectiveFrom 起用；年-月-日，不早于该项目当前营业日）。
 * ratePerSquareMeterCent：每平米单价（分 / ㎡ / 期，&gt;= 0），连同下限、上限必填。
 */
public record PropertyFeeRateRequest(
        String idempotencyKey,
        String projectId,
        Long ratePerSquareMeterCent,
        Long minRatePerSquareMeterCent,
        Long maxRatePerSquareMeterCent,
        String effectiveFrom
) {
}
