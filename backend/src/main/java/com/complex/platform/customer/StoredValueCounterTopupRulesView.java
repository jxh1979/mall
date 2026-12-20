package com.complex.platform.customer;

// 文件版本：V0.02

import com.fasterxml.jackson.annotation.JsonUnwrapped;

/**
 * 第十八批 CT 段第 424 条（第十八批裁决 105 推出项 D7，规矩 36「进开卡区即知发卡状态」）：柜台开卡充值前读的规则＝客人充值前规则字段平铺，另带发卡状态
 * issuanceStatus——只给商户卡：issuable 可发卡、bar_merchant 酒吧商户不发行商户级卡（判-7）、platform_majority 平台方合计持股过半、
 * issuance_disabled 本店未开通发卡；通用卡无发卡闸，为空。写法同 inventory 包 StockBalanceView 的 @JsonUnwrapped。
 */
public record StoredValueCounterTopupRulesView(@JsonUnwrapped CustomerStoredValueTopupRulesResponse rules, String issuanceStatus,
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        String counterTopupBlockedReason) {
}
