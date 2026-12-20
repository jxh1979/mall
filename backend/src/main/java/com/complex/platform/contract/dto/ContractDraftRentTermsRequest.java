package com.complex.platform.contract.dto;

// 文件版本：V0.02

import java.util.List;
import java.util.Map;

/**
 * 第四轮裁决第 4 条「合同草稿可编辑补录」：草拟中合同补录/修改租金条款（rentTerms，与起草同口径并入）；
 * depositCent 只给纯提成合同（约定押金，大于 0），有月租的合同押金按公式重算、不收手工值。
 * 第十八批 DV 段 583-R3（JDV-19）：spaceIds 可选，给了就整组替换该草稿的所租铺位（校验同起草），不给不动。
 */
public record ContractDraftRentTermsRequest(
        String idempotencyKey,
        Map<String, Object> rentTerms,
        Long depositCent,
        List<String> spaceIds
) {
    /** 不改铺位的构造。 */
    public ContractDraftRentTermsRequest(String idempotencyKey, Map<String, Object> rentTerms, Long depositCent) {
        this(idempotencyKey, rentTerms, depositCent, null);
    }
}
