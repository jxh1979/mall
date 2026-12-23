package com.complex.platform.facility;

// 文件版本：V0.01

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import java.util.List;

/**
 * 第十八批 EM 段第 473 条：楼宇巡检「主管确认」「转整改工单」由谁办。能办的三种人——持 facility.inspection.manage 或 facility.work_order.manage 且该码的
 * 项目范围覆盖本任务（待办发给持工单管理权的物业主管，收到的人须能办，第十八批裁决 97②「列进楼宇主管的待办」），或待办已升级给本人的直接上级
 * （不核权限码与项目范围，PGM:529「升级到该节点的上一级」）。
 */
final class FacilityInspectionConfirmGate {

    /** 放行的权限码，按此顺序取第一个够得着任务项目的。 */
    static final List<String> PERMS = List.of("facility.inspection.manage", "facility.work_order.manage");

    private final FacilityInspectionRepository repository;
    private final AuthorizationService authorizationService;

    FacilityInspectionConfirmGate(FacilityInspectionRepository repository, AuthorizationService authorizationService) {
        this.repository = repository;
        this.authorizationService = authorizationService;
    }

    void requireCanHandle(String taskId) {
        authorizationService.requirePlatformScope();
        AccessActor actor = authorizationService.currentActor();
        if (repository.confirmTodoEscalatedTo(taskId, actor.id())) {
            return;
        }
        List<String> held = PERMS.stream().filter(authorizationService::currentActorHasPermission).toList();
        if (held.isEmpty()) {
            authorizationService.requirePermission(PERMS.getFirst()); // 由它抛 403 并留痕
            held = PERMS.subList(0, 1);
        }
        String projectId = repository.findTaskById(taskId)
                .orElseThrow(() -> ApiException.notFound("NOT_FOUND", "巡检任务不存在或已被删除")).projectId();
        for (String code : held) {
            // 逐码判：几个码一起传，范围取交集；单次授权只有 requirePermission 才扣
            if (authorizationService.canReachProject(actor, projectId, code)) {
                authorizationService.requirePermission(code);
                return;
            }
        }
        throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "该记录不在本权限可触及的项目范围内");
    }

    /**
     * 当前账号是不是本任务的经手人。巡检人不能确认自己巡检的任务，最高权限除外（操作员 2026-12-01 判-5「三处都拦，不能自己确认自己」）；
     * 整改人（整改工单的处理人）、复检人也算，是比照游乐安全巡检推出（AmusementSingleHandCloseGuard）。
     */
    boolean selfHandled(String taskId) {
        AccessActor actor = authorizationService.currentActor();
        return repository.handlers(taskId).contains(actor.id()) && !authorizationService.isMasterAuthority(actor);
    }

    void requireNotHandler(String taskId) {
        if (selfHandled(taskId)) {
            throw ApiException.conflict("SINGLE_HAND_CLOSE_FORBIDDEN", "本任务的巡检人、整改人、复检人不能自己主管确认，须由其他主管或最高权限确认");
        }
    }
}
