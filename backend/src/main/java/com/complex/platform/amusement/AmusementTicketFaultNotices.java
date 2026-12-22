package com.complex.platform.amusement;

import com.complex.platform.ticketing.TicketFaultNotices;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 第 476 条购票故障提示（只读，不依赖 ticketing 其他 bean，避免初始化环）：只提示故障，巡检超期、不合格不提示。 */
@Component
class AmusementTicketFaultNotices implements TicketFaultNotices {

    private final JdbcTemplate jdbc;
    private final AmusementDeviceStopScope scope;

    AmusementTicketFaultNotices(JdbcTemplate jdbc, AmusementDeviceStopScope scope) {
        this.jdbc = jdbc;
        this.scope = scope;
    }

    @Override
    public Map<String, List<String>> notices(Collection<String> ticketTypeIds) {
        if (ticketTypeIds.isEmpty()) {
            return Map.of();
        }
        // 已存档的权益模板照算：出票取数同样不滤。
        List<String[]> rows = jdbc.query("""
                SELECT DISTINCT tte.ticket_type_id, p.id, p.project_name FROM ticket_type_entitlements tte
                  JOIN entitlement_templates et ON et.id=tte.entitlement_template_id
                  JOIN amusement_projects p ON p.id=et.amusement_project_id
                 WHERE et.entitlement_type LIKE 'amusement%' AND tte.ticket_type_id = ANY(?)
                 ORDER BY p.project_name, p.id
                """, (rs, n) -> new String[] {rs.getString(1), rs.getString(2), rs.getString(3)}, (Object) ticketTypeIds.toArray(String[]::new));
        Instant now = Instant.now();
        Map<String, List<String>> byProject = new HashMap<>();
        Map<String, List<String>> byTicketType = new HashMap<>();
        for (String[] row : rows) {
            byTicketType.computeIfAbsent(row[0], id -> new ArrayList<>())
                    .addAll(byProject.computeIfAbsent(row[1], id -> projectNotices(id, row[2], now)));
        }
        return byTicketType;
    }

    /** 因故障整项目停的只出项目一句，否则有未放行故障的设备各一句。 */
    private List<String> projectNotices(String projectId, String projectName, Instant now) {
        List<AmusementDeviceStopScope.Stop> stops = scope.stops(projectId, now);
        // 不依赖的关键设备自己没故障却整项目停，必因另一台关键设备有故障。
        if (scope.openProjectFault(projectId) || stops.stream().anyMatch(stop -> stop.safetyClass() != null
                && AmusementDeviceStopScope.stopsProject(stop, stops)
                && (stop.faultSince() != null || ("critical".equals(stop.safetyClass()) && !"dependent".equals(stop.dependency()))))) {
            return List.of("「" + projectName + "」当前因故障停止运行，恢复前不能玩");
        }
        return stops.stream().filter(stop -> stop.faultSince() != null)
                .map(stop -> "「" + projectName + "」的「" + Objects.requireNonNullElse(stop.name(), stop.deviceCode()) + "」当前因故障停用，恢复前不能使用")
                .toList();
    }
}
