package com.complex.platform.facility;

// 文件版本：V0.01

import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.facility.dto.FacilityInspectionRecheckConfirmRequest;
import java.time.Instant;
import java.util.Map;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 CV 段第 427 条（第十八批裁决 97①「主管可转整改工单」：主管在等确认的轻记录上点「转整改工单」，任务转「整改中」并自动建整改工单，之后照旧复检、
 * 主管确认关闭；PGM:846「发现异常支持「轻记录/重转整改工单」分级……整改后复检、主管确认闭环」）：做法同巡检人当场选重——发 {@link FacilityInspectionAbnormalEvent}，
 * 建单与回写工单编号由 {@link FacilityWorkOrderService#onInspectionAbnormal} 在同一事务里完成（任务转整改中与建单同生同灭）；工单说明取该轻记录的异常说明，
 * 提单方记原巡检人；任务的开始与完成时刻保留原值。闸同主管确认：平台口径、项目范围在幂等之前；待办已升级给当前账号（直接上级）的不核项目范围（A-08②）。
 */
@Service
public class FacilityInspectionConvertService {

    private static final String PERM = "facility.inspection.manage";

    private final FacilityInspectionRepository repository;
    private final AuthorizationService authorizationService;
    private final IdempotencyService idempotencyService;
    private final AuditEventService auditEventService;
    private final ApplicationEventPublisher eventPublisher;

    public FacilityInspectionConvertService(FacilityInspectionRepository repository, AuthorizationService authorizationService,
            IdempotencyService idempotencyService, AuditEventService auditEventService, ApplicationEventPublisher eventPublisher) {
        this.repository = repository;
        this.authorizationService = authorizationService;
        this.idempotencyService = idempotencyService;
        this.auditEventService = auditEventService;
        this.eventPublisher = eventPublisher;
    }

    @Transactional
    public FacilityInspectionTaskRecord convertToWorkOrder(String taskId, FacilityInspectionRecheckConfirmRequest request) {
        authorizationService.requirePlatformScope();
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
        }
        boolean escalated = repository.confirmTodoEscalatedTo(taskId, authorizationService.currentActor().id());
        FacilityInspectionTaskRecord task = loadTask(taskId);
        if (!escalated) {
            requireReach(task.projectId());
        }
        return idempotencyService.execute("facilityInspectionConvert:" + taskId, request.idempotencyKey(), request,
                () -> convertOnce(taskId, request, escalated), FacilityInspectionTaskRecord.class);
    }

    private FacilityInspectionTaskRecord convertOnce(String taskId, FacilityInspectionRecheckConfirmRequest r, boolean escalated) {
        FacilityInspectionTaskRecord cur = loadTask(taskId);
        if (!escalated) {
            requireReach(cur.projectId());
        }
        if (!"abnormal".equals(cur.status())) {
            throw ApiException.badRequest("INVALID_STATE", "只有发现异常（轻记录）待确认的巡检任务才能转整改工单");
        }
        FacilityInspectionRecordRecord light = repository.listRecords(taskId).stream()
                .filter(rec -> "abnormal".equals(rec.result())).findFirst().orElseThrow();
        repository.updateTask(new FacilityInspectionTaskRecord(cur.id(), cur.templateId(), cur.inspectionType(), "rectifying",
                cur.title(), cur.scheduleMode(), cur.routePoints(), cur.assigneeId(), cur.scheduledDate(), cur.dueDate(),
                cur.startedAt(), cur.completedAt(), cur.workOrderId(), cur.projectId(), cur.spaceId(), cur.createdAt(), Instant.now()));
        eventPublisher.publishEvent(new FacilityInspectionAbnormalEvent(cur.id(), cur.title(), light.abnormalNote(), cur.projectId(),
                cur.spaceId(), light.inspectorId()));
        String note = trimToNull(r.note());
        auditEventService.recordSuccess("facility.inspection_task_converted", PERM, "facility_inspection_task", cur.id(), null,
                r.idempotencyKey(), note == null ? Map.of("status", "rectifying") : Map.of("status", "rectifying", "note", note));
        return loadTask(taskId);
    }

    private FacilityInspectionTaskRecord loadTask(String id) {
        return repository.findTaskById(id)
                .orElseThrow(() -> ApiException.notFound("NOT_FOUND", "巡检任务不存在或已被删除"));
    }

    /** 同 FacilityInspectionService.requireReach（第十八批 G 段 82b-R1）。 */
    private void requireReach(String projectId) {
        if (!authorizationService.canReachProject(authorizationService.currentActor(), projectId, PERM)) {
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "该记录不在本权限可触及的项目范围内");
        }
    }
}
