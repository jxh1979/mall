package com.complex.platform.compliance;

// 文件版本：V0.02

import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.evidence.AuditEventService;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DB 段 440-R3（第十八批裁决 103 问 2「合同生效时自动生成一条「装修截止日」关键日期，提醒招商和商户，只提醒不阻断，提前量按类型单独配；
 * ……面积变更、位置变更、续租另约定了新装修截止日的，跟着换成新日期」；规矩 45）：合同生效、面积／位置变更与续租终审时，按约定的装修截止日建一条
 * 合同派生（source_type=contract）的合同关键日期，先把该合同变更链上有效的装修截止日存档、其提醒关闭。没约定（变更、续租没填新日期）什么都不动。
 * 入参只用基本类型与 Map，compliance 包不依赖 contract 包。
 * 第十八批 DV 段 485-R3（JDV-48；规矩 45「合同上已录的日期，提醒不让人再录一遍」；规矩 67）：合同生效时同样按约定的免租止日建一条「免租期结束」
 * 关键日期（rent_free_end），只提醒不阻断，提前量按该类型现成口径（条目提前天数，缺省扫描提前量）；没约定免租什么都不动。
 */
@Component
public class ContractFitoutKeyDates {

    public static final String DATE_TYPE = "fitout_deadline";

    private final ComplianceRepository repository;
    private final AuthorizationService authorizationService;
    private final AuditEventService auditEventService;

    public ContractFitoutKeyDates(ComplianceRepository repository, AuthorizationService authorizationService,
            AuditEventService auditEventService) {
        this.repository = repository;
        this.authorizationService = authorizationService;
        this.auditEventService = auditEventService;
    }

    /** agreed：合同租金条款或变更、续租载荷（驼峰键 fitoutDeadline）。 */
    public void replace(String contractId, String merchantId, Map<String, Object> agreed) {
        replace(contractId, merchantId, agreed, "fitoutDeadline", DATE_TYPE, "装修截止日");
    }

    /** 485-R3：agreed＝生效合同租金条款（驼峰键 rentFreeEnd，免租止日）。 */
    public void replaceRentFreeEnd(String contractId, String merchantId, Map<String, Object> agreed) {
        replace(contractId, merchantId, agreed, "rentFreeEnd", "rent_free_end", "免租期结束");
    }

    private void replace(String contractId, String merchantId, Map<String, Object> agreed, String key, String dateType, String title) {
        String due = agreed == null ? null : trimToNull(Objects.toString(agreed.get(key), null));
        if (due == null) {
            return;
        }
        int archived = repository.archiveActiveKeyDates(contractId, dateType);
        Instant now = Instant.now();
        ContractKeyDateRecord record = repository.saveContractKeyDate(new ContractKeyDateRecord("ckd_" + UUID.randomUUID(), contractId,
                merchantId, dateType, title, LocalDate.parse(due), List.of(), "active", authorizationService.currentActor().id(),
                "contract", true, List.of(), now, now));
        auditEventService.recordSuccess("compliance.contract_key_date.create", "not_applicable", "contract_key_date", record.id(),
                UUID.randomUUID().toString(), null, Map.of("date_type", dateType, "due_date", due, "source_type", "contract",
                        "contract_id", contractId, "archived_count", archived));
    }
}
