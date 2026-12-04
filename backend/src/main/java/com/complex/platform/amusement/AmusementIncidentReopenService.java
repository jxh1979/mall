package com.complex.platform.amusement;

// 文件版本：V0.01

import static com.complex.platform.common.Strings.requireText;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.ticketing.dto.StatusChangeRequest;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批裁决 97⑭（2026-12-04 操作员答复 14 J444-34「主管批准恢复营业」）：阻断、重大事故（high、critical）自动暂停的项目，由持批准恢复营业码
 * （amusement.safety_inspection.approve_reopen，同巡检批准恢复营业）的主管填恢复理由批准恢复营业并留痕；系统同时核开放条件（与硬超容自动恢复同一套开放判定：
 * 当天有合格巡检、没有未复检阻断项、没有未放行的设备停用等）；登记或处理过这起事故的人不能自己批（{@link AmusementSafetyService#handledIncident}），
 * 最高权限本人除外、平台管理员不例外；关单、批准恢复都不算经手。批准后事故单状态不变，处置记录记一行 reopen_approved；只把因事故自动暂停的项目改回开放。
 * 工作手机不开放（答复 9「工作手机照旧」）；不发通知、不做撤销。
 */
@Service
public class AmusementIncidentReopenService {

    private static final String PERMISSION = "amusement.safety_inspection.approve_reopen";

    private final AmusementSafetyRepository repository;
    private final AmusementRepository amusementRepository;
    private final AmusementService amusementService;
    private final AmusementSessionLifecycleService scope;
    private final IdempotencyService idempotencyService;
    private final AuditEventService auditEventService;
    private final AuthorizationService authorizationService;

    public AmusementIncidentReopenService(AmusementSafetyRepository repository, AmusementRepository amusementRepository,
            AmusementService amusementService, AmusementSessionLifecycleService scope, IdempotencyService idempotencyService,
            AuditEventService auditEventService, AuthorizationService authorizationService) {
        this.repository = repository;
        this.amusementRepository = amusementRepository;
        this.amusementService = amusementService;
        this.scope = scope;
        this.idempotencyService = idempotencyService;
        this.auditEventService = auditEventService;
        this.authorizationService = authorizationService;
    }

    /** approveAmusementIncidentReopen：缺理由 400、单据不存在 404、范围 403 在幂等之前；级别、经手人、开放条件、项目是否因事故暂停在幂等之内依次判。 */
    @com.complex.platform.gate.GuardedAction(capability = PERMISSION, admissionAction = "amusement.reopen", objectType = "amusement_incident")
    @Transactional
    public AmusementIncidentRecord approve(String incidentId, StatusChangeRequest request) {
        String id = requireText(incidentId, "incident_id");
        String key = request == null ? null : request.idempotencyKey();
        try {
            if (request == null) {
                throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
            }
            requireText(request.idempotencyKey(), "idempotency_key");
            requireText(request.reason(), "reason");
            AmusementIncidentRecord incident = find(id);
            scope.requireProjectScope(incident.projectId(), PERMISSION);
            return idempotencyService.execute("approveAmusementIncidentReopen:" + id, key, request,
                    () -> approveOnce(id, request), AmusementIncidentRecord.class);
        } catch (RuntimeException exception) {
            auditEventService.recordFailure("amusement.incident.reopen_rejected", PERMISSION, "amusement_incident", id,
                    UUID.randomUUID().toString(), key, exception instanceof ApiException api ? api.code() : "INTERNAL_ERROR");
            throw exception;
        }
    }

    private AmusementIncidentRecord approveOnce(String id, StatusChangeRequest request) {
        AmusementIncidentRecord incident = find(id);
        amusementRepository.lockProjectForSafety(incident.projectId());
        if (!"accident".equals(incident.incidentType()) || !"high".equals(incident.severity()) && !"critical".equals(incident.severity())) {
            throw ApiException.conflict("INCIDENT_REOPEN_NOT_APPLICABLE", "只有阻断、重大级别事故自动暂停的项目才需批准恢复营业");
        }
        AccessActor approver = authorizationService.currentActor();
        if (!authorizationService.isMasterAuthority(approver)
                && AmusementSafetyService.handledIncident(approver.id(), incident, repository.findIncidentActionsByIncidentId(id))) {
            throw ApiException.conflict("SINGLE_HAND_CLOSE_FORBIDDEN", "登记或处理过这起事故的人不能批准恢复营业，须由其他主管或最高权限批准");
        }
        if (!amusementService.evaluateOpenEligibility(incident.projectId(), null, null, true).allowed()) {
            throw ApiException.conflict("SAFETY_BLOCKED", "开放条件未满足，暂不能恢复营业");
        }
        if (!repository.reopenProjectIfIncidentPaused(incident.projectId())) {
            throw ApiException.conflict("PROJECT_NOT_INCIDENT_PAUSED", "该项目当前不在事故自动暂停中");
        }
        List<String> evidence = request.evidenceAttachmentIds() == null ? List.of() : request.evidenceAttachmentIds().stream()
                .filter(Objects::nonNull).map(String::trim).filter(value -> !value.isEmpty()).distinct().toList();
        repository.saveIncidentAction(new AmusementIncidentActionRecord(UUID.randomUUID().toString(), id, "reopen_approved", incident.status(),
                incident.status(), approver.id(), request.reason().trim(), evidence, Instant.now()));
        auditEventService.recordSuccess("amusement.incident.reopened", PERMISSION, "amusement_incident", id,
                UUID.randomUUID().toString(), request.idempotencyKey(), Map.of("project_id", incident.projectId()));
        return find(id);
    }

    private AmusementIncidentRecord find(String id) {
        return repository.findIncidentById(id)
                .orElseThrow(() -> ApiException.notFound("INCIDENT_NOT_FOUND", "游乐事件不存在或已被删除"));
    }
}
