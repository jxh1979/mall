package com.complex.platform.finance;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.ConfigDraftSaved;
import com.complex.platform.common.ParameterBounds;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.evidence.AuditDisplayNames;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.finance.dto.RefundAuthorityLimitRequest;
import com.complex.platform.settlement.SettlementConfigScheduledActivationService;
import com.fasterxml.jackson.annotation.JsonUnwrapped;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static com.complex.platform.common.Strings.requireText;

/**
 * 退款分级授权「配置」服务（Stage C，审计 A2 闭环）：平台管理员维护 refund_authority_limits
 * 主数据（员工自助退款额度），替代手工改库；配好后打开功能标志即分级授权生效。
 * 票务、酒吧退款按它判额度，财务域的额度只供上线核对（第 1137 条）。
 *
 * <p>刻意与 {@link RefundAuthorizationService}（运行时 classify 引擎）分离：引擎被票务、酒吧退款链和上线核对注入、被多处单测
 * {@code new RefundAuthorizationService(repo)}，保持零额外依赖最稳；配置写需 {@link AuditEventService} 留痕，
 * 若塞进引擎构造会连带破坏既有单测。
 *
 * <p>配置写=安全敏感动作（决定谁能退多少），故落审计事件 {@code refund_authority.changed}。
 *
 * <p>第 1136 条 1136-R3（BSM:521「每次改动生成新版本，必须填写生效起始日期，并先存为草案、经高敏权限“转正”审批通过后按指定日期生效，不即改即生效」，点名退款与授权的
 * 额度上限）：保存只落草案，另一人在结算配置中心转正后按生效起始日期起用；落草案、成功留痕、最高权限本人的转正同一事务。收回额度也是提交新的一版。
 */
@Service
public class RefundAuthorizationConfigService {

    private final RefundAuthorizationRepository repository;
    private final AuditEventService auditEventService;
    private final SettlementConfigScheduledActivationService scheduledActivation;
    private final ApplicationEventPublisher events;
    private final AuthorizationService authorizationService;
    private final AuditDisplayNames displayNames;

    public RefundAuthorizationConfigService(
            RefundAuthorizationRepository repository, AuditEventService auditEventService,
            SettlementConfigScheduledActivationService scheduledActivation, ApplicationEventPublisher events,
            AuthorizationService authorizationService, AuditDisplayNames displayNames) {
        this.repository = repository;
        this.auditEventService = auditEventService;
        this.scheduledActivation = scheduledActivation;
        this.events = events;
        this.authorizationService = authorizationService;
        this.displayNames = displayNames;
    }

    /** 1146-R1（规矩 40「姓名（账号）」）：一版额度，另带员工档案姓名和待复核草案提交人的姓名；没有档案的为空。 */
    public record LimitRow(@JsonUnwrapped RefundAuthorityLimitRecord row, String updatedByName, String subjectName) {
    }

    /** 1135-R8：只给全国通用的加上本人够得着的综合体；指定了够不着的综合体 403。 */
    public PageResponse<LimitRow> listLimits(String requestedProject) {
        String projectId = trimToNullProject(requestedProject);
        var reach = authorizationService.projectReach(authorizationService.currentActor(), "refund.authority.view");
        if (projectId != null && !reach.covers(projectId)) {
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", AuthorizationService.PROJECT_OUT_OF_REACH);
        }
        List<RefundAuthorityLimitRecord> rows = repository.listLimits(projectId).stream()
                .filter(row -> row.projectId() == null || reach.covers(row.projectId())).toList();
        Map<String, String> names = displayNames.staffNames(rows.stream().flatMap(row -> Stream.of(row.subjectId(), drafter(row))).filter(Objects::nonNull).toList());
        return new PageResponse<>(rows.stream().map(row -> new LimitRow(row, names.get(drafter(row)), names.get(row.subjectId()))).toList(), 1, 50, rows.size());
    }

    /** 批准以后 updated_by 记的是批准人，不当成提交人给。 */
    private static String drafter(RefundAuthorityLimitRecord row) {
        return row.isDraft() ? row.updatedBy() : null;
    }

    @Transactional
    public RefundAuthorityLimitRecord upsertLimit(RefundAuthorityLimitRequest request, String actorId) {
        RefundAuthorityLimitRequest actual = requireRequest(request);
        String subjectType = requireText(actual.subjectType(), "subject_type");
        // 第 1197 条（BSM:1035 同类写法「额度由后台按店按人配置」）：判额度只查员工，别的主体存了也没人读。
        if (!"staff".equals(subjectType)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "退款额度按员工配");
        }
        String subjectId = requireText(actual.subjectId(), "subject_id");
        String refundDomain = requireText(actual.refundDomain(), "refund_domain");
        long limitAmountCent = requireNonNegative(actual.limitAmountCent(), "limit_amount_cent");
        Long min = actual.minLimitAmountCent();
        Long max = actual.maxLimitAmountCent();
        // 第 1100 条 1100-R6（BSM:521「超出该区间的配置一律拒绝生效，未填写上下限的参数不得上线」）。
        ParameterBounds.require("退款额度（分）", 0, min, limitAmountCent, max, null);
        String projectId = trimToNullProject(actual.projectId());
        LocalDate effectiveFrom = scheduledActivation.requireNotBeforeToday(actual.effectiveFrom(), projectId, null);
        String id = repository.saveLimit(new RefundAuthorityLimitRecord(newId("refund_limit_"), subjectType, subjectId, refundDomain, limitAmountCent,
                min, max, projectId, effectiveFrom, "active", true, actorId, null, null)).id();
        auditEventService.recordSuccess(
                "refund_authority.changed", "refund.authority.manage", "refund_authority_limit", id,
                null, actual.idempotencyKey(), Map.of("subject_type", subjectType, "subject_id", subjectId, "refund_domain", refundDomain,
                        "limit_amount_cent", limitAmountCent, "min_limit_amount_cent", min, "max_limit_amount_cent", max,
                        "effective_from", effectiveFrom.toString()));
        events.publishEvent(new ConfigDraftSaved("refund_authority_limit", id));
        return repository.listLimits(projectId).stream().filter(row -> row.id().equals(id)).findFirst().orElseThrow();
    }

    // ── 校验/工具（ApiRequests 仅有 requireIdempotencyKey，其余内联） ──
    private <T> T requireRequest(T request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
        }
        return request;
    }

    private long requireNonNegative(Long value, String field) {
        if (value == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", field + " is required");
        }
        if (value < 0) {
            throw ApiException.badRequest("VALIDATION_FAILED", field + " 不能为负数");
        }
        return value;
    }

    private static String newId(String prefix) {
        return prefix + UUID.randomUUID().toString().replace("-", "");
    }

    /** 空白 project_id 归一为 null（=全局/平台默认），与 DB NULL 语义对齐。 */
    private String trimToNullProject(String value) {
        String trimmed = value == null ? "" : value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }
}
