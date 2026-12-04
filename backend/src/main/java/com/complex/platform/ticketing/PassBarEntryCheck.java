package com.complex.platform.ticketing;

// 文件版本：V0.01

import com.complex.platform.common.api.ApiException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 第十八批 DH 段第 395 条 EC-R7（追-127；2026-12-02 EC-Q2「凡不挂单店的票都拦：酒吧通票、组合通票，只要含某酒吧有价权益而没有它的入场都拦」；
 * BSM:755、ENUM:57「酒吧通票和组合通票包含某酒吧有价权益的，须同时包含该酒吧的入场权益，否则不得发布上架。」）：发布闸，只管未挂酒吧的票。
 *
 * <p>逐家判：酒吧业态提供方的有价权益（各业态价格大于 0，不分酒水、小食、套餐，入场类除外），票里须有同一家酒吧的入场类权益；零元权益不管（追-128）；
 * 已存档模板不算（同赠酒下限口径）；提供方业态为空的绑定（测试替身）不计。
 */
final class PassBarEntryCheck {

    private PassBarEntryCheck() {
    }

    /** 有缺返回 409 TICKET_BAR_ENTRY_REQUIRED（点名缺入场的酒吧与其有价权益，按酒吧名排序），没缺返回 null。 */
    static ApiException violation(List<TicketTypeEntitlementRecord> bindings, Map<String, TicketingRepository.TemplateProvider> providers) {
        java.util.Set<String> entered = new java.util.HashSet<>();
        Map<String, TreeSet<String>> pricedByBar = new java.util.HashMap<>();
        Map<String, String> barNames = new java.util.HashMap<>();
        for (TicketTypeEntitlementRecord binding : bindings) {
            TicketingRepository.TemplateProvider provider = providers.get(binding.entitlementTemplateId());
            if (provider == null || provider.archived() || !TicketCatalogService.MERCHANT_TYPE_BAR.equals(provider.merchantType())) {
                continue;
            }
            String bar = provider.providerMerchantId();
            if (TicketCatalogService.ENTRY_ENTITLEMENT_TYPES.contains(provider.entitlementType())) {
                entered.add(bar);
            } else if (binding.componentPriceCent() != null && binding.componentPriceCent() > 0L) {
                pricedByBar.computeIfAbsent(bar, key -> new TreeSet<>()).add("「" + provider.templateName() + "」");
                barNames.put(bar, provider.providerMerchantName() == null ? "某酒吧" : provider.providerMerchantName());
            }
        }
        Map<String, String> missing = new TreeMap<>();
        pricedByBar.forEach((bar, items) -> {
            if (!entered.contains(bar)) {
                missing.merge(barNames.get(bar), String.join("", items), (a, b) -> a + b);
            }
        });
        if (missing.isEmpty()) {
            return null;
        }
        List<String> named = missing.entrySet().stream().map(entry -> entry.getKey() + "（" + entry.getValue() + "）").toList();
        return ApiException.conflict("TICKET_BAR_ENTRY_REQUIRED", "酒吧通票、组合通票包含某酒吧有价权益的，须同时包含该酒吧的入场权益，否则不得发布上架；"
                + "还缺入场权益的：" + String.join("、", named));
    }
}
