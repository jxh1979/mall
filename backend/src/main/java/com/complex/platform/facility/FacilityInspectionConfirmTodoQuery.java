package com.complex.platform.facility;

// 文件版本：V0.01

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.evidence.AuditDisplayNames;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 EM 段第 473 条 473-R3（第十八批裁决 97②「列进楼宇主管的待办」、升级给直接上级）：当前账号能办的待主管确认巡检任务（发现异常、已复检）。
 * 列哪些与 {@link FacilityInspectionConfirmGate#requireCanHandle} 三种放行条件一致；查看不扣单次授权。
 */
@Component
class FacilityInspectionConfirmTodoQuery {

    /** confirmDueAt：当前状态那一行待办的提醒期限，作业还没列入时为空；selfHandled：本人是经手人，不能确认。 */
    record Item(String taskId, String title, String inspectionType, String status, String abnormalNote, String inspectorName,
            String recheckedByName, Instant submittedAt, Instant confirmDueAt, boolean escalatedToMe, boolean selfHandled) {}

    private final NamedParameterJdbcTemplate jdbc;
    private final AuthorizationService authorizationService;
    private final AuditDisplayNames names;
    private final FacilityInspectionConfirmGate gate;

    FacilityInspectionConfirmTodoQuery(NamedParameterJdbcTemplate jdbc, FacilityInspectionRepository repository,
            AuthorizationService authorizationService, AuditDisplayNames names) {
        this.jdbc = jdbc;
        this.authorizationService = authorizationService;
        this.names = names;
        this.gate = new FacilityInspectionConfirmGate(repository, authorizationService);
    }

    List<Item> list() {
        authorizationService.requirePlatformScope();
        AccessActor actor = authorizationService.currentActor();
        List<AuthorizationService.ProjectReach> reaches = FacilityInspectionConfirmGate.PERMS.stream()
                .filter(authorizationService::currentActorHasPermission).map(code -> authorizationService.projectReach(actor, code)).toList();
        List<Map<String, Object>> rows = jdbc.queryForList("""
                SELECT t.id, t.project_id, t.title, t.inspection_type, t.status, t.rechecked_by, r.abnormal_note, r.inspector_id, r.recorded_at,
                       d.remind_due_at,
                       EXISTS (SELECT 1 FROM facility_inspection_confirm_todos e WHERE e.task_id = t.id AND e.escalated_at IS NOT NULL
                                  AND :me = ANY (e.escalated_to)) AS escalated_to_me
                  FROM facility_inspection_tasks t
                  LEFT JOIN LATERAL (SELECT abnormal_note, inspector_id, recorded_at FROM facility_inspection_records
                                      WHERE task_id = t.id AND result = 'abnormal' ORDER BY recorded_at DESC LIMIT 1) r ON TRUE
                  LEFT JOIN facility_inspection_confirm_todos d ON d.task_id = t.id AND d.task_status = t.status
                 WHERE t.status IN ('abnormal', 'rechecked')
                 ORDER BY r.recorded_at, t.id
                """, new MapSqlParameterSource("me", actor.id())).stream()
                .filter(row -> (Boolean) row.get("escalated_to_me")
                        || reaches.stream().anyMatch(reach -> reach.covers((String) row.get("project_id")))).toList();
        Map<String, String> staffNames = names.staffNames(rows.stream().flatMap(row -> Stream.of(row.get("inspector_id"), row.get("rechecked_by")))
                .filter(Objects::nonNull).map(String.class::cast).collect(Collectors.toSet()));
        // 经手人逐行查：等确认的任务量小
        return rows.stream().map(row -> new Item((String) row.get("id"), (String) row.get("title"), (String) row.get("inspection_type"),
                (String) row.get("status"), (String) row.get("abnormal_note"), named(staffNames, (String) row.get("inspector_id")),
                named(staffNames, (String) row.get("rechecked_by")), instant(row.get("recorded_at")), instant(row.get("remind_due_at")),
                (Boolean) row.get("escalated_to_me"), gate.selfHandled((String) row.get("id")))).toList();
    }

    private static Instant instant(Object timestamp) {
        return timestamp == null ? null : ((Timestamp) timestamp).toInstant();
    }

    /** 人名写「姓名（账号）」（裁决 100）；没有档案姓名的只写账号。 */
    private static String named(Map<String, String> staffNames, String userId) {
        return staffNames.containsKey(userId) ? staffNames.get(userId) + "（" + userId + "）" : userId;
    }
}
