package com.complex.platform.merchantportal;

// 文件版本：V0.01

import com.complex.platform.contract.ContractRecord;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * 商户专区「我的合同」只读关键信息(PRD 3.18 §3:租期/空间/状态):
 * 最小披露——不含平台侧审批链、收益固化快照、报表口径等内部字段。
 * 第十八批 DB 段 440-R3（推出项 J440-04；BSM:1323「我的合同（关键条款、租期、到期情况）」）：带合同约定的装修截止日（只读，未约定为 null）。
 * 第十八批 DV 段 485-R1（JDV-29，与 J440-04 同类）：另带免租起止日与租金递增（rent_terms.increase 原样：mode、value、everyMonths；未约定为 null）。
 */
public record MerchantContractView(
        String id,
        String merchantId,
        LocalDate effectiveDate,
        LocalDate expiryDate,
        String fitoutDeadline,
        String rentFreeStart,
        String rentFreeEnd,
        Map<String, Object> increase,
        String lifecycleStatus,
        Long depositCent,
        String projectId,
        List<String> spaceIds,
        String renewedFromContractId,
        Instant createdAt,
        Instant updatedAt
) {
    @SuppressWarnings("unchecked")
    public static MerchantContractView of(ContractRecord contract, List<String> spaceIds) {
        Map<String, Object> terms = contract.rentTerms() == null ? Map.of() : contract.rentTerms();
        return new MerchantContractView(
                contract.id(),
                contract.merchantId(),
                contract.effectiveDate(),
                contract.expiryDate(),
                Objects.toString(terms.get("fitoutDeadline"), null),
                Objects.toString(terms.get("rentFreeStart"), null),
                Objects.toString(terms.get("rentFreeEnd"), null),
                terms.get("increase") instanceof Map<?, ?> increase ? (Map<String, Object>) increase : null,
                contract.lifecycleStatus(),
                contract.depositCent(),
                contract.projectId(),
                spaceIds == null ? List.of() : List.copyOf(spaceIds),
                contract.renewedFromContractId(),
                contract.createdAt(),
                contract.updatedAt()
        );
    }
}
