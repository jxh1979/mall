package com.complex.platform.finance;

// 文件版本：V0.02

import static com.complex.platform.common.Strings.requireText;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.ConfigDraftSaved;
import com.complex.platform.common.ParameterBounds;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditDisplayNames;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import com.complex.platform.evidence.ConfigVersionRow;
import com.complex.platform.finance.dto.PropertyFeeRateRequest;
import com.complex.platform.gate.GuardedAction;
import com.complex.platform.settlement.SettlementConfigScheduledActivationService;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 物业费单价的维护（第 1136 条 1136-R2；BSM:521「所有涉及钱的配置一律版本化……先存为草案、经高敏权限“转正”审批通过后按指定日期生效」；BSM:1759「按项目公司设物业费
 * 单价（每平米单价，可设生效起始期）」）：保存只落草案，另一人在结算配置中心转正后按生效起始日期起用，旧版留库；最高权限本人提交的同一事务里转正。
 * 出账按账期取哪一版见 {@link FinanceRepository#findEffectivePropertyFeeRate}。
 */
@Service
public class PropertyFeeRateService {

    private static final String PERMISSION = "finance.property_fee.manage";

    private final FinanceRepository repository;
    private final AuthorizationService authorizationService;
    private final AuditedOperationExecutor operations;
    private final SettlementConfigScheduledActivationService scheduledActivation;
    private final ApplicationEventPublisher events;
    private final AuditDisplayNames displayNames;

    public PropertyFeeRateService(FinanceRepository repository, AuthorizationService authorizationService, AuditedOperationExecutor operations,
            SettlementConfigScheduledActivationService scheduledActivation, ApplicationEventPublisher events, AuditDisplayNames displayNames) {
        this.repository = repository;
        this.authorizationService = authorizationService;
        this.operations = operations;
        this.scheduledActivation = scheduledActivation;
        this.events = events;
        this.displayNames = displayNames;
    }

    /** 提交一版物业费单价，返回落库的那行（最高权限本人提交的已在用或待生效）。 */
    @GuardedAction(capability = PERMISSION)
    @Transactional
    public PropertyFeeRateRecord createPropertyFeeRate(PropertyFeeRateRequest request) {
        // 1100-R2：成功审计写明单价和上下限。
        Map<String, Object> audited = new LinkedHashMap<>();
        return operations.executeWrite(
                "createPropertyFeeRate",
                request == null ? null : request.idempotencyKey(),
                request,
                PropertyFeeRateRecord.class,
                AuditedOperation.of("finance_property_fee.rate_set", "finance_property_fee.rate_set_failed", PERMISSION, "property_fee_rate"),
                () -> {
                    PropertyFeeRateRecord saved = saveDraft(request);
                    audited.put("rate_per_square_meter_cent", saved.ratePerSquareMeterCent());
                    audited.put("min_rate_per_square_meter_cent", saved.minRatePerSquareMeterCent());
                    audited.put("max_rate_per_square_meter_cent", saved.maxRatePerSquareMeterCent());
                    audited.put("effective_from", saved.effectiveFrom().toString());
                    return saved;
                },
                saved -> ((PropertyFeeRateRecord) saved).id(),
                audited);
    }

    /**
     * 列出某项目的物业费单价各版（撤回的草案除外）。第十八批 BC 段 368-R1（PGM:659「所有业务数据默认按项目隔离……数据的项目与商户隔离不提供关闭开关」；
     * PGM:744「前端隐藏只是辅助，后端接口必须独立校验。」）：项目须在 finance.property_fee.manage 可触及范围内，否则 403 CROSS_PROJECT_FORBIDDEN。
     */
    public List<ConfigVersionRow<PropertyFeeRateRecord>> listPropertyFeeRates(String projectId) {
        return ConfigVersionRow.of(repository.listPropertyFeeRates(authorizationService.requireReachableProject(requireText(projectId, "project_id"),
                PERMISSION, "无权查看其他项目的物业费费率")), row -> row.isDraft() ? row.updatedBy() : null, displayNames);
    }

    /** 1116-R4：某月各店的计租面积分段、能不能出账与原因，与出账同一份取数。商户账号只看自己的店。 */
    public List<PropertyFeeProration.ShopArea> listPropertyFeeAreas(String projectId, String period) {
        String project = authorizationService.requireReachableProject(requireText(projectId, "project_id"), PERMISSION, "无权查看其他项目的物业费名单");
        YearMonth month = PropertyFeeProration.month(requireText(period, "period"));
        String own = authorizationService.currentMerchantIdQuietly().orElse(null);
        return repository.propertyFeeLeases(project, month).stream().filter(shop -> own == null || own.equals(shop.merchantId())).map(shop -> {
            boolean billed = shop.billedSegments() != null;
            String problem = billed ? null : shop.problem();
            return new PropertyFeeProration.ShopArea(shop.merchantId(), shop.merchantName(), billed, !billed && problem == null, problem,
                    billed ? shop.billedSegments() : PropertyFeeProration.segments(month, null, shop.leases()));
        }).toList();
    }

    private PropertyFeeRateRecord saveDraft(PropertyFeeRateRequest request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
        }
        // 第十八批 BC 段 368-R1（PGM:659、PGM:744）：费率没有商户维度，所有账号一律按 finance.property_fee.manage 可触及的项目判；
        // 闸在执行体内，失败同样落 rate_set_failed 留痕（同出账 349-R1 的位置）。
        String projectId = authorizationService.requireReachableProject(requireText(request.projectId(), "project_id"),
                PERMISSION, "无权设置其他项目的物业费费率");
        Long rate = request.ratePerSquareMeterCent();
        if (rate == null || rate < 0) {
            throw ApiException.badRequest("VALIDATION_FAILED", "每平米费率必须大于等于 0");
        }
        // 第 1100 条 1100-R2（BSM:521「超出该区间的配置一律拒绝生效，未填写上下限的参数不得上线」）。
        ParameterBounds.require("物业费单价（分每平方米每月）", 0, request.minRatePerSquareMeterCent(), rate, request.maxRatePerSquareMeterCent(), null);
        LocalDate effectiveFrom = scheduledActivation.requireNotBeforeToday(request.effectiveFrom(), projectId, null);
        Instant now = Instant.now();
        String id = repository.savePropertyFeeRate(new PropertyFeeRateRecord("pfr_" + UUID.randomUUID().toString().replace("-", ""), projectId, rate,
                request.minRatePerSquareMeterCent(), request.maxRatePerSquareMeterCent(), effectiveFrom, "active", true,
                authorizationService.currentActor().id(), now, now)).id();
        events.publishEvent(new ConfigDraftSaved("property_fee_rate", id));
        return repository.listPropertyFeeRates(projectId).stream().filter(row -> row.id().equals(id)).findFirst().orElseThrow();
    }
}
