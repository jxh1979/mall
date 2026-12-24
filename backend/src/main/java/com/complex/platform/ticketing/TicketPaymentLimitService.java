package com.complex.platform.ticketing;

// 文件版本：V0.01

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1101 条：门票下单支付时限（ENUM:40「支付时限为业务参数，全平台统一可配，出厂默认 5 分钟，上下限出厂为 1 至 30 分钟」；BSM:521 上下限与留痕）。
 * 全平台一份，与二维码刷新间隔同一行；关单作业每轮读一次，已经下的单也按最新的算。
 */
@Service
public class TicketPaymentLimitService {

    private static final String VIEW = "ticket.product.view";
    private static final String MANAGE = "ticket.product.manage";

    public record PaymentLimit(int limitMinutes, int minMinutes, int maxMinutes) {
    }

    public record LimitRequest(String idempotencyKey, Integer limitMinutes, Integer minMinutes, Integer maxMinutes, String reason) {
    }

    private final JdbcTemplate jdbc;
    private final AuthorizationService authorizationService;
    private final IdempotencyService idempotencyService;
    private final AuditEventService auditEventService;

    public TicketPaymentLimitService(JdbcTemplate jdbc, AuthorizationService authorizationService, IdempotencyService idempotencyService,
            AuditEventService auditEventService) {
        this.jdbc = jdbc;
        this.authorizationService = authorizationService;
        this.idempotencyService = idempotencyService;
        this.auditEventService = auditEventService;
    }

    public PaymentLimit get() {
        authorizationService.requirePermission(VIEW);
        return current();
    }

    @Transactional
    public PaymentLimit save(LimitRequest request) {
        String key = request.idempotencyKey();
        try {
            authorizationService.requirePermission(MANAGE);
            if (!authorizationService.allowsPlatformScope(authorizationService.currentActor(), MANAGE)) {
                throw ApiException.forbidden("PLATFORM_SCOPE_REQUIRED", "下单支付时限全平台统一，须有全部项目范围的授权");
            }
            PaymentLimit next = valid(request);
            return idempotencyService.execute("saveTicketPaymentLimit", key, request, () -> {
                PaymentLimit before = current();
                jdbc.update("UPDATE ticket_qr_refresh_config SET payment_limit_minutes = ?, payment_limit_min_minutes = ?,"
                        + " payment_limit_max_minutes = ? WHERE id = 'default'", next.limitMinutes(), next.minMinutes(), next.maxMinutes());
                auditEventService.recordSuccess("ticket.payment_limit_updated", MANAGE, "ticket_payment_limit", "global", null, key,
                        Map.of("before", values(before), "after", values(next), "reason", request.reason().trim()));
                return next;
            }, PaymentLimit.class);
        } catch (RuntimeException failure) {
            auditEventService.recordFailure("ticket.payment_limit_update_failed", MANAGE, "ticket_payment_limit", "global", null, key,
                    failure instanceof ApiException api ? api.code() : "INTERNAL_ERROR");
            throw failure;
        }
    }

    /** 当前时限，不核权限，只给关单作业用。 */
    PaymentLimit current() {
        return jdbc.queryForObject("SELECT payment_limit_minutes, payment_limit_min_minutes, payment_limit_max_minutes"
                + " FROM ticket_qr_refresh_config WHERE id = 'default'", (rs, n) -> new PaymentLimit(rs.getInt(1), rs.getInt(2), rs.getInt(3)));
    }

    private static PaymentLimit valid(LimitRequest request) {
        int limit = required(request.limitMinutes(), "支付时限");
        int min = required(request.minMinutes(), "时限下限");
        int max = required(request.maxMinutes(), "时限上限");
        if (min < 1) {
            throw invalid("时限下限不能小于 1 分钟");
        }
        if (limit < min || limit > max) {
            throw invalid("支付时限 " + limit + " 分钟不在上下限 " + min + " 至 " + max + " 分钟内");
        }
        if (request.reason() == null || request.reason().isBlank()) {
            throw invalid("请填写修改缘由");
        }
        return new PaymentLimit(limit, min, max);
    }

    private static int required(Integer value, String item) {
        if (value == null) {
            throw invalid("请填写" + item);
        }
        return value;
    }

    private static ApiException invalid(String message) {
        return ApiException.badRequest("VALIDATION_FAILED", message);
    }

    private static Map<String, Object> values(PaymentLimit limit) {
        return Map.of("limit_minutes", limit.limitMinutes(), "min_minutes", limit.minMinutes(), "max_minutes", limit.maxMinutes());
    }
}
