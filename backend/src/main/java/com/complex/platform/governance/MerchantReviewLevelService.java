package com.complex.platform.governance;

// 文件版本：V0.01

import static com.complex.platform.common.Strings.requireText;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.ParameterBounds;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 第 1100 条 1100-R12（BSM:2019「免单、需业务审批的退款、调账按可配置层级主管复核（业务参数，按酒吧可配，须同时配置上下限）」）：
 * 酒吧账单调整的复核层级，1 上一级、2 上两级、3 最高权限；没配三个都空，准入闸照上一级送审。写法同到店顺延时长。
 */
@Service
public class MerchantReviewLevelService {

    static final String VIEW = "merchant.profile.view";
    static final String MANAGE = "merchant.profile.manage";
    private static final String CONFIG_FAILED = "merchant.adjustment_review_level_config_failed";

    public record ReviewLevelRequest(String idempotencyKey, Integer level, Integer minLevel, Integer maxLevel) {}

    public record ReviewLevel(String merchantId, Integer level, Integer minLevel, Integer maxLevel) {}

    private final JdbcTemplate jdbc;
    private final AuthorizationService auth;
    private final PlatformService platform;
    private final AuditedOperationExecutor operations;
    private final AuditEventService audit;

    public MerchantReviewLevelService(JdbcTemplate jdbc, AuthorizationService auth, PlatformService platform,
            AuditedOperationExecutor operations, AuditEventService audit) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.platform = platform;
        this.operations = operations;
        this.audit = audit;
    }

    public ReviewLevel view(String merchantId) {
        auth.requirePlatformScope();
        String id = requireText(merchantId, "merchant_id");
        platform.requireMerchant(id, VIEW);
        ReviewLevel result = find(id);
        audit.recordSuccess("merchant.viewed", VIEW, "merchant", id, null, null,
                Map.of("entry", "/api/v1/platform/merchants/{merchant_id}/adjustment-review-level"));
        return result;
    }

    public ReviewLevel configure(String merchantId, ReviewLevelRequest request) {
        auth.requirePlatformScope();
        String id = requireText(merchantId, "merchant_id");
        String key = request == null ? null : request.idempotencyKey();
        // 范围闸在幂等之前（同一幂等键重放也要再过）
        operations.recordingFailure(CONFIG_FAILED, MANAGE, "merchant", id, key, () -> platform.requireMerchant(id, MANAGE));
        return operations.executeWrite("configureAdjustmentReviewLevel:" + id, key, request, ReviewLevel.class,
                AuditedOperation.of("merchant.adjustment_review_level_configured", CONFIG_FAILED, MANAGE, "merchant"), () -> {
                    ParameterBounds.require("账单调整复核层级（1 上一级、2 上两级、3 最高权限）", 1, request.minLevel(), request.level(),
                            request.maxLevel(), 3);
                    jdbc.update("UPDATE merchants SET adjustment_review_level = ?, adjustment_review_min_level = ?,"
                            + " adjustment_review_max_level = ?, updated_at = now() WHERE id = ?",
                            request.level(), request.minLevel(), request.maxLevel(), id);
                    return find(id);
                }, ignored -> id, Map.of());
    }

    private ReviewLevel find(String merchantId) {
        return jdbc.queryForObject("SELECT adjustment_review_level, adjustment_review_min_level, adjustment_review_max_level FROM merchants WHERE id = ?",
                (rs, n) -> new ReviewLevel(merchantId, (Integer) rs.getObject(1), (Integer) rs.getObject(2), (Integer) rs.getObject(3)), merchantId);
    }
}
