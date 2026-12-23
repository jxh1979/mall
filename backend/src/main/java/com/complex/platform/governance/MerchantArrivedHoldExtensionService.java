package com.complex.platform.governance;

// 文件版本：V0.01

import static com.complex.platform.common.Strings.requireText;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 第十八批 EI 段第 740 条 740-R4（BSM:1063「台位预留保持至最晚到店时间届满后顺延后台配置时长（业务参数，按酒吧可配，出厂默认 1 小时，
 * 须同时配置上下限）」）：酒吧（商户）到店顺延时长，范式同转台次数上限——值、下限、上限三者同填且 0≤下限≤值≤上限；未配置按出厂 60 分钟。
 */
@Service
public class MerchantArrivedHoldExtensionService {

    static final String VIEW = "merchant.profile.view";
    static final String MANAGE = "merchant.profile.manage";
    private static final String CONFIG_FAILED = "merchant.arrived_hold_extension_config_failed";
    private static final int FACTORY_DEFAULT_MINUTES = 60;

    public record ExtensionRequest(String idempotencyKey, Integer valueMinutes, Integer minMinutes, Integer maxMinutes) {}

    /** 未配置时值与上下限皆空，effectiveMinutes 取出厂值。 */
    public record Extension(String merchantId, Integer valueMinutes, Integer minMinutes, Integer maxMinutes, int effectiveMinutes) {}

    private final JdbcTemplate jdbc;
    private final AuthorizationService auth;
    private final PlatformService platform;
    private final AuditedOperationExecutor operations;
    private final AuditEventService audit;

    public MerchantArrivedHoldExtensionService(JdbcTemplate jdbc, AuthorizationService auth, PlatformService platform,
            AuditedOperationExecutor operations, AuditEventService audit) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.platform = platform;
        this.operations = operations;
        this.audit = audit;
    }

    public Extension view(String merchantId) {
        auth.requirePlatformScope();
        String id = requireText(merchantId, "merchant_id");
        platform.requireMerchant(id, VIEW);
        Extension result = find(id);
        audit.recordSuccess("merchant.viewed", VIEW, "merchant", id, null, null,
                Map.of("entry", "/api/v1/platform/merchants/{merchant_id}/arrived-hold-extension"));
        return result;
    }

    public Extension configure(String merchantId, ExtensionRequest request) {
        auth.requirePlatformScope();
        String id = requireText(merchantId, "merchant_id");
        String key = request == null ? null : request.idempotencyKey();
        // 范围闸在幂等之前（同一幂等键重放也要再过）
        operations.recordingFailure(CONFIG_FAILED, MANAGE, "merchant", id, key, () -> platform.requireMerchant(id, MANAGE));
        return operations.executeWrite("configureArrivedHoldExtension:" + id, key, request, Extension.class,
                AuditedOperation.of("merchant.arrived_hold_extension_configured", CONFIG_FAILED, MANAGE, "merchant"), () -> {
                    Integer value = request.valueMinutes();
                    Integer min = request.minMinutes();
                    Integer max = request.maxMinutes();
                    if (value == null || min == null || max == null || min < 0 || min > value || value > max) {
                        throw ApiException.badRequest("VALIDATION_FAILED",
                                "须同时填写到店顺延时长及其上下限（分钟，不小于 0），时长须在上下限内");
                    }
                    jdbc.update("""
                            UPDATE merchants SET arrived_hold_extension_minutes = ?, arrived_hold_extension_min_minutes = ?,
                                   arrived_hold_extension_max_minutes = ?, updated_at = now()
                             WHERE id = ?
                            """, value, min, max, id);
                    return find(id);
                }, ignored -> id, Map.of());
    }

    private Extension find(String merchantId) {
        return jdbc.queryForObject("""
                SELECT arrived_hold_extension_minutes, arrived_hold_extension_min_minutes, arrived_hold_extension_max_minutes
                  FROM merchants WHERE id = ?
                """, (rs, n) -> {
                    Integer value = (Integer) rs.getObject(1);
                    return new Extension(merchantId, value, (Integer) rs.getObject(2), (Integer) rs.getObject(3),
                            value == null ? FACTORY_DEFAULT_MINUTES : value);
                }, merchantId);
    }
}
