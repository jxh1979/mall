package com.complex.platform.amusement;

// 文件版本：V0.02

import static com.complex.platform.common.Strings.requireText;
import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.amusement.dto.AmusementIncidentDeviceChangeRequest;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批裁决 97⑮（2026-12-04 操作员答复 15 J444-26，更正为「主管可以修改登记的设备」）、97⑩（答复 10「保留按设备登记，另可选「整个项目」」）：
 * 持确认检修码（amusement.maintenance.confirm）的主管修改设备故障的登记设备——改成本项目另一台已登记设备，或整个项目（device_id 为空）。改的那一刻起旧设备不再因本单停用，
 * 新设备（或整个项目）从改的那一刻起拦（{@link AmusementDeviceStopScope#BLOCK_START}），放行照旧按 {@link AmusementDeviceStopScope#RELEASE}。
 * 理由必填、写进处置记录（device_changed，记前后设备码），不进审计详情；登记或处理过本单的人不能改（{@link AmusementSafetyService#handledIncident}），
 * 最高权限本人除外、平台管理员不例外；已关闭的故障单也可改（答复 8「故障单什么时候关不影响这些」）；改了即生效，不另审批、不另发通知。
 */
@Service
public class AmusementIncidentDeviceChangeService {

    private static final String PERMISSION = "amusement.maintenance.confirm";

    private final AmusementSafetyRepository repository;
    private final AmusementRepository amusementRepository;
    private final IdempotencyService idempotencyService;
    private final AuditEventService auditEventService;
    private final AuthorizationService authorizationService;

    public AmusementIncidentDeviceChangeService(AmusementSafetyRepository repository, AmusementRepository amusementRepository,
            IdempotencyService idempotencyService, AuditEventService auditEventService, AuthorizationService authorizationService) {
        this.repository = repository;
        this.amusementRepository = amusementRepository;
        this.idempotencyService = idempotencyService;
        this.auditEventService = auditEventService;
        this.authorizationService = authorizationService;
    }

    /** changeAmusementIncidentDevice：缺理由、单据不存在、非设备故障、跨商户、设备不属本项目在幂等之前拒；经手人与「同一台」在幂等之内判。 */
    @com.complex.platform.gate.GuardedAction(capability = PERMISSION)
    @Transactional
    public AmusementIncidentRecord changeDevice(String incidentId, AmusementIncidentDeviceChangeRequest request) {
        String id = requireText(incidentId, "incident_id");
        String key = request == null ? null : request.idempotencyKey();
        try {
            if (request == null) {
                throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
            }
            requireText(request.idempotencyKey(), "idempotency_key");
            requireText(request.reason(), "reason");
            AmusementIncidentRecord incident = find(id);
            if (!"fault".equals(incident.incidentType())) {
                throw ApiException.badRequest("VALIDATION_FAILED", "只有设备故障能修改登记设备");
            }
            boolean master = authorizationService.isMasterAuthority(authorizationService.currentActor());
            if (!master) { // 最高权限不挂商户，不核商户归属（同 closeIncidentOnce）
                authorizationService.currentMerchantScope().ifPresent(merchantId -> {
                    if (!merchantId.equals(incident.merchantId())) {
                        throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "该事件不属于当前商户");
                    }
                });
            }
            String target = trimToNull(request.deviceId());
            if (target != null && amusementRepository.findDeviceByCode(incident.projectId(), target).isEmpty()) {
                throw ApiException.notFound("DEVICE_NOT_FOUND", "该游乐项目没有这台设备");
            }
            return idempotencyService.execute("changeAmusementIncidentDevice:" + id, key, request,
                    () -> changeOnce(id, target, request, master), AmusementIncidentRecord.class);
        } catch (RuntimeException exception) {
            auditEventService.recordFailure("amusement.incident.device_change_failed", PERMISSION, "amusement_incident", id,
                    UUID.randomUUID().toString(), key, exception instanceof ApiException api ? api.code() : "INTERNAL_ERROR");
            throw exception;
        }
    }

    private AmusementIncidentRecord changeOnce(String id, String target, AmusementIncidentDeviceChangeRequest request, boolean master) {
        AmusementIncidentRecord incident = find(id);
        AccessActor operator = authorizationService.currentActor();
        if (!master && AmusementSafetyService.handledIncident(operator.id(), incident, repository.findIncidentActionsByIncidentId(id))) {
            throw ApiException.conflict("SINGLE_HAND_CLOSE_FORBIDDEN", "登记或处理过本单的人不能自己修改登记设备，须由其他主管或最高权限修改");
        }
        if (Objects.equals(target, incident.deviceId())) {
            throw ApiException.badRequest("VALIDATION_FAILED", "修改后的设备与现登记设备相同");
        }
        Instant now = Instant.now();
        repository.saveIncident(new AmusementIncidentRecord(incident.id(), incident.projectId(), incident.amusementProjectId(), incident.sessionId(),
                target, incident.customerId(), incident.severity(), incident.incidentType(), incident.status(), incident.title(), incident.description(),
                incident.reportedByUserId(), incident.reportedChannel(), incident.occurredAt(), incident.resolution(), incident.closedAt(),
                incident.evidenceAttachmentIds(), incident.createdAt(), now, incident.merchantId(), incident.evacuationRequired(),
                incident.onsitePeopleCount(), incident.evacuatedAt(), incident.evacuationNote()));
        repository.saveIncidentAction(new AmusementIncidentActionRecord(UUID.randomUUID().toString(), id, "device_changed", incident.status(),
                incident.status(), operator.id(), request.reason().trim(), List.of(), now, incident.deviceId(), target));
        // 详情只放前后设备码（空串＝整个项目），理由不进审计
        auditEventService.recordSuccess("amusement.incident.device_changed", PERMISSION, "amusement_incident", id,
                UUID.randomUUID().toString(), request.idempotencyKey(), Map.of("from_device_id", Objects.requireNonNullElse(incident.deviceId(), ""),
                        "to_device_id", Objects.requireNonNullElse(target, "")));
        return find(id);
    }

    private AmusementIncidentRecord find(String id) {
        return repository.findIncidentById(id)
                .orElseThrow(() -> ApiException.notFound("INCIDENT_NOT_FOUND", "游乐事件不存在或已被删除"));
    }
}
