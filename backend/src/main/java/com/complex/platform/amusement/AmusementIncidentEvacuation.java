package com.complex.platform.amusement;

// 文件版本：V0.01

import com.complex.platform.amusement.dto.AmusementIncidentActionRequest;
import com.complex.platform.common.api.ApiException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 EF 段第 475 条 475-R1、475-R2（BSM:1264「发生需要组织退场的设备或项目故障时，须留存故障与阻断时刻、当时场内人数、应急处置经过、全部人员实际退出时刻、
 * 检修结论与恢复审批；场次或营业日结束的系统自动清零不替代人员实际退出记录。」）：设备故障的退场留存。放行、恢复核销不看这一项（第十八批裁决 97⑦⑧）。
 */
@Component
class AmusementIncidentEvacuation {

    private final JdbcTemplate jdbc;

    AmusementIncidentEvacuation(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 发生时刻的场内人数：那时已入场、还没出场的人数（BSM:1265「在玩人数不允许人工调整」，不收客户端所填）。 */
    int onsitePeople(String projectId, Instant occurredAt) {
        Timestamp at = Timestamp.from(occurredAt);
        return jdbc.queryForObject("""
                SELECT COALESCE(SUM(verified_people), 0) FROM amusement_verifications
                 WHERE project_id=? AND direction='entry' AND verification_result='success' AND created_at<=? AND (released_at IS NULL OR released_at>?)
                """, Integer.class, projectId, at, at);
    }

    /** 处理时带退场两项的校验：只有设备故障能带；退出时刻不早于发生时刻、不晚于现在。 */
    static void validate(AmusementIncidentRecord incident, AmusementIncidentActionRequest request) {
        Instant evacuatedAt = request.evacuatedAt();
        if ((request.evacuationRequired() != null || evacuatedAt != null) && !"fault".equals(incident.incidentType())) {
            throw ApiException.badRequest("VALIDATION_FAILED", "只有设备故障登记是否需要组织退场与全部人员实际退出时刻");
        }
        if (evacuatedAt == null) {
            return;
        }
        if (Boolean.FALSE.equals(request.evacuationRequired())) {
            throw ApiException.badRequest("VALIDATION_FAILED", "登记了全部人员实际退出时刻，不能同时选不需要组织退场");
        }
        // 退出时刻按分钟填，与发生时刻同一分钟的收
        if (evacuatedAt.isBefore(incident.occurredAt().truncatedTo(ChronoUnit.MINUTES))) {
            throw ApiException.badRequest("VALIDATION_FAILED", "全部人员实际退出时刻不能早于故障发生时刻");
        }
        if (evacuatedAt.isAfter(Instant.now())) {
            throw ApiException.badRequest("VALIDATION_FAILED", "全部人员实际退出时刻不能晚于现在");
        }
    }

    /** 处理后是否需要组织退场：登记了退出时刻即需要；没带就不改。 */
    static boolean requiredAfter(AmusementIncidentRecord incident, AmusementIncidentActionRequest request) {
        if (request.evacuatedAt() != null) {
            return true;
        }
        return request.evacuationRequired() == null ? incident.evacuationRequired() : request.evacuationRequired();
    }

    /** 关单前：需要组织退场的，须已登记全部人员实际退出时刻（关单后处理入口关闭，补不进去）；最高权限同样。 */
    static void requireRecorded(AmusementIncidentRecord incident) {
        if (incident.evacuationRequired() && incident.evacuatedAt() == null) {
            throw ApiException.conflict("EVACUATION_NOT_RECORDED", "需要组织退场的故障，须先登记全部人员实际退出时刻再关闭");
        }
    }
}
