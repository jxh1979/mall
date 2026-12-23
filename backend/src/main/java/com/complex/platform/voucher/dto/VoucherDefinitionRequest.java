package com.complex.platform.voucher.dto;

import java.time.Instant;

/** 新建券定义请求。类型形状校验见 VoucherService.createDefinition。 */
public record VoucherDefinitionRequest(
        String idempotencyKey,
        String name,
        String voucherKind,
        String redeemMethod,
        String settlementMode,
        String merchantId,
        Long faceValueCent,
        String inventoryItemId,
        String stockLocationId,
        Integer stockQuantity,
        // ⚠️ 批10/E(V380)起本字段已封写:内部结算价唯一可编辑处 = 内部结算 SKU 目录;携带非空值一律 400。
        Long internalPriceCent,
        Integer validDays,
        Instant validUntil,
        // 券种能否转赠（BSM:826「虚拟券默认不可转赠，券种可明确开放」）：null＝不可转赠；true＝开放。
        Boolean transferable,
        // 批10/E(V380)：内部结算 SKU 目录引用(internal_price_catalog.item_code)。
        //   internal_price 结算口径必填(条目须已复核转正且生效价>0);其余口径不得填。
        String catalogItemCode,
        // 第 780 条（BSM:826「资格类券强制不可转赠」）：限实名、年龄、会员等级等的券；null＝否，为真时不能开放转赠。
        Boolean qualificationLimited,
        // 第 531 条（BSM:1757）：营销赠发由哪家公司出钱（在用的登记主体；商户账号只能填自己的经营公司）；null＝只用于积分兑换，或不按内部结算价结。
        String fundingEntityId
) {
    /** 向后兼容构造器（批10/E 目录引用前的 14 字段签名）：既有调用方零改动，引用置空。 */
    public VoucherDefinitionRequest(String idempotencyKey, String name, String voucherKind, String redeemMethod,
            String settlementMode, String merchantId, Long faceValueCent, String inventoryItemId,
            String stockLocationId, Integer stockQuantity, Long internalPriceCent, Integer validDays,
            Instant validUntil, Boolean transferable) {
        this(idempotencyKey, name, voucherKind, redeemMethod, settlementMode, merchantId, faceValueCent,
                inventoryItemId, stockLocationId, stockQuantity, internalPriceCent, validDays, validUntil,
                transferable, null, null, null);
    }
}
