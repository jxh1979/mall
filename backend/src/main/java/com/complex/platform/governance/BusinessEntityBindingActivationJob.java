package com.complex.platform.governance;

// 文件版本：V0.01

import com.complex.platform.common.LocalZone;
import com.complex.platform.evidence.AuditEventService;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 770 条 770-R1（规矩 1；PGM:498「所有调整一律只对生效时间之后的业务有效」）：待生效的四类主体绑定到生效日（北京日历日）自动启用并写入商户档案。
 * 逐家商户独立事务，一家不成不影响别家；商户已存档、主体不在用、运营主体不合规矩 63 的保持待生效，下一轮再试。默认关闭，prod 开启。
 */
@Component
public class BusinessEntityBindingActivationJob {

    private static final Logger log = LoggerFactory.getLogger(BusinessEntityBindingActivationJob.class);

    private final JdbcTemplate jdbc;
    private final PlatformRepository repository;
    private final PlatformService platform;
    private final AuditEventService audit;
    private final TransactionTemplate transaction;
    private final boolean scheduledEnabled;

    public BusinessEntityBindingActivationJob(JdbcTemplate jdbc, PlatformRepository repository, PlatformService platform, AuditEventService audit,
            PlatformTransactionManager transactions,
            @Value("${governance.entity-binding-activation.scheduled.enabled:false}") boolean scheduledEnabled) {
        this.jdbc = jdbc;
        this.repository = repository;
        this.platform = platform;
        this.audit = audit;
        this.transaction = new TransactionTemplate(transactions);
        this.scheduledEnabled = scheduledEnabled;
    }

    @ConditionalOnProperty(name = "governance.entity-binding-activation.scheduled.enabled", havingValue = "true")
    @Scheduled(cron = "${governance.entity-binding-activation.scheduled.cron:2 0/5 * * * *}")
    public void scheduledActivate() {
        if (scheduledEnabled) {
            activateDue(LocalDate.now(LocalZone.ID));
        }
    }

    public void activateDue(LocalDate today) {
        List<String> due = jdbc.queryForList("SELECT id::text FROM business_entity_bindings WHERE status = 'inactive' AND effective_to IS NULL"
                + " AND effective_from <= ? ORDER BY effective_from, id", String.class, today);
        for (String id : due) {
            try {
                transaction.executeWithoutResult(tx -> activate(id));
            } catch (RuntimeException error) {
                log.warn("主体绑定到生效日未能自动启用，下一轮再试 binding={} reason={}", id, error.getMessage());
            }
        }
    }

    private void activate(String id) {
        String merchantId = repository.findBusinessEntityBindingById(id).orElseThrow().merchantId();
        repository.lockMerchant(merchantId);
        BusinessEntityBindingRecord binding = repository.findBusinessEntityBindingById(id).orElseThrow();
        if (!"inactive".equals(binding.status()) || binding.effectiveTo() != null) {
            return;
        }
        MerchantRecord merchant = PlatformService.requireActive(repository.findMerchantById(merchantId).orElseThrow());
        MerchantOperationEntityGate.requireInUse(repository, binding.operationEntityId(), binding.contractEntityId(), binding.settlementEntityId());
        platform.requireUnchangedFinancialSubjects(merchant, binding.operationEntityId(), binding.contractEntityId(), binding.settlementEntityId());
        MerchantOperationEntityGate.require(repository, merchant.cooperationForm(), binding.operationEntityId());
        BusinessEntityBindingRecord active = repository.saveBusinessEntityBinding(new BusinessEntityBindingRecord(binding.id(), merchantId,
                binding.operationEntityId(), binding.contractEntityId(), binding.settlementEntityId(), "active", binding.effectiveFrom(), null,
                binding.changeReason(), binding.createdAt(), Instant.now()));
        platform.syncMerchantEntities(active);
        audit.recordSuccess("entity_binding.changed", "entity.binding.manage", "business_entity_binding", id, null, null,
                Map.of("scheduled", true, "merchant_id", merchantId, "effective_from", String.valueOf(binding.effectiveFrom())));
    }
}
