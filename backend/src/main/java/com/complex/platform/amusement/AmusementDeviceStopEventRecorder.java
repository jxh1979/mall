package com.complex.platform.amusement;

// 文件版本：V0.02

import com.complex.platform.access.AuditDataWindow;
import com.complex.platform.common.crypto.PiiCipher;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import static com.complex.platform.common.Strings.requireText;

/**
 * 第十八批 CV 段第 443 条 443-R1、443-R2（决策台账「关键设备停运事件与辅助设备停用事件必须分别记录设备、原因、时间、处置和恢复审批」；BSM:1272「记录巡检、
 * 暂停、关闭、故障、超容和游客争议。」；BSM:1271「……停用的设备完成合格巡检后才放行。」；决策台账「……检修完成且经主管确认通过后才能恢复核销和运行」）：
 * 游乐巡检到期作业每轮按 {@link AmusementDeviceStopScope#stops} 补记分级已生效、且做过第一次合格巡检（last_pass_inspection_at 非空）设备的停运（关键）与停用（辅助）事件——
 * 新停用的插一条，仍停用的原因取并集、刷新处置与判定，已不在停用里的置恢复：恢复所依巡检取停用起点之后最早生效的合格巡检（批准恢复的取批准时刻，否则取提交时刻）；
 * 含故障的改取本次停用中登记（登记时刻不早于停用起点）的最后一次故障最早具备的放行配对（{@link AmusementDeviceStopScope#RELEASE}，第十八批裁决 97⑦；
 * 按检修确认与巡检生效两者较晚排序；所认巡检可早于停用起点即登记时刻，裁决 97⑫）：
 * 恢复依据取配对巡检、另取配对检修；原因含巡检不合格的改取该设备码批准恢复营业时刻不早于停用起点、批准最晚的那张设备级巡检（项目级合格巡检解除不了不合格停用）；
 * 恢复时刻取各放行条件最后满足者；恢复审批人故障取配对检修的确认人、巡检不合格取批准恢复营业人。找不到合格巡检或放行配对（如设备停役）的恢复时刻取当前。
 * 第十八批裁决 97⑮（D1-14、D1-15）：「本次停用中登记」按 {@link AmusementDeviceStopScope#BLOCK_START} 判（改过登记设备的取改的时刻，新设备改设备前已对它填的检修照算）；
 * 故障被主管改到别的设备或整个项目、这台找不到放行配对的，恢复审批人取改设备的主管，只因故障停的恢复时刻取改设备时刻、不记依据巡检，另有超期或不合格的与各自放行时刻取较晚。
 * 第十八批裁决 97⑤（J443-02、J443-06）：投用前（建档到第一次合格巡检）的设备不记，照旧由开放判定拦。第十八批裁决 97⑥（J443-11）：处置照记最后一次，另记整项目停止运行起止——
 * 起点只记第一次（{@link AmusementDeviceStopScope#projectStopStart}）；解除只记最后一次：辅助设备取由停止改为「可继续运行」的那条判定时刻（重复判可继续运行不改），不依赖的关键设备取另一台关键设备
 * 故障的放行时刻（第 642 条、改-13，{@link #otherFaultReleasedAt}），恢复时仍整项目停的取恢复时刻，又整项目停时清空；全部取业务时刻，取不到才退回作业时刻。
 * 只由作业写，读路径（核销、开放判定）不写。
 */
@Component
public class AmusementDeviceStopEventRecorder {

    /**
     * stopKind＝critical 关键设备停运、auxiliary 辅助设备停用；reasons 为 expired、inspection_failed、fault；projectStopped 为真＝整个项目停止新增核销并停止运行。
     * projectStopped 为最后一次处置；projectStopStartedAt、projectStopEndedAt＝整项目停止运行起点（只记第一次）与解除（只记最后一次，仍整项目停止为空；第十八批裁决 97⑥）。
     * judgement＝judgementId 那条判定的内容（第 537 条，PGM:272 可点击、可追溯；没有判定为空）。
     * recoveryApprovedByName＝恢复审批人的员工档案姓名（加密落库，读出解密；J443-26，PGM:272「……涉及的人员与角色，都必须可点击、可追溯」；没有员工档案为空，页面退回显示账号编号）。
     */
    public record Event(String id, String deviceId, String deviceCode, String stopKind, List<String> reasons, Instant stoppedAt,
            boolean projectStopped, Instant projectStopStartedAt, Instant projectStopEndedAt, String judgementId,
            AmusementDeviceStopScope.Judgement judgement, Instant recoveredAt,
            String recoveryInspectionId, String recoveryApprovedBy, String recoveryApprovedByName) {}

    /** 恢复所依的一条记录：巡检（编号、生效时刻）或检修（确认人、确认时刻）。 */
    private record Stamp(String who, Instant at) {}

    /** 第十八批裁决 97⑦：故障的放行配对——经主管确认的检修与其填写之后的合格巡检。 */
    private record FaultRelease(Stamp maintenance, Stamp inspection) {}

    /** 巡检生效时刻（别名 s）：批准恢复的取批准时刻，否则取提交时刻。 */
    private static final String EFFECTIVE = "CASE WHEN s.reopen_status='approved' THEN s.approved_at ELSE s.submitted_at END";

    private static final String SELECT = "SELECT e.id,e.device_id,e.device_code,e.stop_kind,e.reasons::text AS reasons,e.stopped_at,e.project_stopped,e.project_stop_started_at,"
            + "e.project_stop_ended_at,e.judgement_id,e.recovered_at,e.recovery_inspection_id,e.recovery_approved_by,(SELECT p.name FROM staff_profiles p"
            + " WHERE p.user_id=e.recovery_approved_by ORDER BY p.created_at DESC LIMIT 1) AS recovery_approved_by_name," + AmusementDeviceStopScope.JUDGEMENT
            + " FROM amusement_device_stop_events e LEFT JOIN amusement_device_continue_judgements j ON j.id=e.judgement_id";

    private final JdbcTemplate jdbc;
    private final AmusementDeviceStopScope stopScope;
    private final AmusementSessionLifecycleService scope;
    private final ObjectMapper json;
    private final PiiCipher piiCipher;

    AmusementDeviceStopEventRecorder(JdbcTemplate jdbc, AmusementDeviceStopScope stopScope, AmusementSessionLifecycleService scope, ObjectMapper json,
            PiiCipher piiCipher) {
        this.jdbc = jdbc; this.stopScope = stopScope; this.scope = scope; this.json = json; this.piiCipher = piiCipher;
    }

    /** 处理有在役且分级已生效设备的项目，加上有未恢复事件的项目；先置恢复再插入或刷新。 */
    @Transactional
    public void sync(Instant now) {
        for (String project : jdbc.queryForList("""
                SELECT project_id FROM amusement_devices WHERE status='active' AND safety_class IS NOT NULL
                UNION SELECT project_id FROM amusement_device_stop_events WHERE recovered_at IS NULL
                """, String.class)) {
            List<AmusementDeviceStopScope.Stop> stops = stopScope.stops(project, now).stream().filter(stop -> stop.safetyClass() != null).toList();
            // 第十八批裁决 97⑤（J443-02、J443-06）：投用前——建档到第一次合格巡检——不记，照旧由开放判定拦（另一台有没有未放行故障仍看全部分级已生效的停用设备）。
            Set<String> inService = Set.copyOf(jdbc.queryForList(
                    "SELECT id FROM amusement_devices WHERE project_id=? AND last_pass_inspection_at IS NOT NULL", String.class, project));
            Map<String, Event> open = new HashMap<>();
            jdbc.query(SELECT + " WHERE e.project_id=? AND e.recovered_at IS NULL", this::row, project).forEach(event -> open.put(event.deviceId(), event));
            Set<String> stopped = new HashSet<>();
            stops.forEach(stop -> stopped.add(stop.deviceId()));
            open.values().stream().filter(event -> !stopped.contains(event.deviceId())).toList().forEach(event -> recover(project, event, stops, now));
            for (AmusementDeviceStopScope.Stop stop : stops) {
                if (!inService.contains(stop.deviceId())) {
                    continue;
                }
                boolean projectStopped = AmusementDeviceStopScope.stopsProject(stop, stops);
                String judgement = stop.latestJudgement() == null ? null : stop.latestJudgement().id();
                Event existing = open.get(stop.deviceId());
                // 第十八批裁决 97⑥：起点只记第一次；又整项目停时解除清空，再解除写新的。
                Instant start = existing != null && existing.projectStopStartedAt() != null ? existing.projectStopStartedAt()
                        : AmusementDeviceStopScope.projectStopStart(stop, stops, projectStopped);
                Instant end = projectStopped || start == null ? null : projectStopEnd(project, stop, existing, start, now);
                if (existing == null) {
                    jdbc.update("""
                            INSERT INTO amusement_device_stop_events(id,project_id,device_id,device_code,stop_kind,reasons,stopped_at,project_stopped,
                              project_stop_started_at,project_stop_ended_at,judgement_id,recorded_at) VALUES(?,?,?,?,?,CAST(? AS jsonb),?,?,?,?,?,?)
                            """, "ase_" + UUID.randomUUID().toString().replace("-", ""), project, stop.deviceId(), stop.deviceCode(),
                            stop.safetyClass(), encode(stop.reasons()), Timestamp.from(stop.stoppedAt()), projectStopped, at(start), at(end), judgement,
                            Timestamp.from(now));
                } else {
                    Set<String> reasons = new LinkedHashSet<>(existing.reasons());
                    reasons.addAll(stop.reasons());
                    jdbc.update("UPDATE amusement_device_stop_events SET reasons=CAST(? AS jsonb),project_stopped=?,judgement_id=?,project_stop_started_at=?,"
                            + "project_stop_ended_at=? WHERE id=?", encode(List.copyOf(reasons)), projectStopped, judgement, at(start), at(end), existing.id());
                }
            }
        }
    }

    /**
     * 第十八批裁决 97⑥：整项目停止解除——已记的沿用（又整项目停时 sync 已清空，非空即上次解除后没再整项目停过；辅助设备重复判可继续运行不往后挪）；
     * 否则辅助设备取最新一条判定（此时必是「可继续运行」）的时刻，不依赖的关键设备取另一台关键设备故障的放行时刻（取不到为作业时刻）。
     */
    private Instant projectStopEnd(String project, AmusementDeviceStopScope.Stop stop, Event existing, Instant start, Instant now) {
        if (existing != null && existing.projectStopEndedAt() != null) {
            return existing.projectStopEndedAt();
        }
        if (!"critical".equals(stop.safetyClass())) {
            return stop.latestJudgement().judgedAt();
        }
        Instant released = otherFaultReleasedAt(project, stop.deviceId(), start);
        return released == null ? now : released;
    }

    /**
     * 第 642 条（改-13 补记「解除时刻取那台故障的放行时刻」；第十八批裁决 97⑦⑮）：除 deviceId 这台外，其余关键设备各起故障的放行时刻（最早具备的放行配对里检修确认与
     * 巡检生效两者较晚）与被主管改登记走的时刻，取不早于 start 的最晚一个，没有为空。
     */
    private Instant otherFaultReleasedAt(String project, String deviceId, Instant start) {
        Timestamp at = jdbc.queryForObject("SELECT max(r.at) FROM (SELECT (SELECT min(greatest(m.confirmed_at, " + EFFECTIVE
                + ")) FROM amusement_maintenance_record m, amusement_safety_inspections s WHERE " + AmusementDeviceStopScope.RELEASE + """
                ) AS at FROM amusement_incidents i JOIN amusement_devices d ON d.project_id=i.project_id AND d.device_code=i.device_id
                 WHERE i.incident_type='fault' AND i.project_id=? AND d.safety_class='critical' AND d.id<>?
                UNION ALL SELECT a.created_at FROM amusement_incident_actions a JOIN amusement_incidents i ON i.id=a.incident_id
                  JOIN amusement_devices d ON d.project_id=i.project_id AND d.device_code=a.from_device_id
                 WHERE a.action_type='device_changed' AND i.project_id=? AND d.safety_class='critical' AND d.id<>?) r WHERE r.at>=?
                """, Timestamp.class, project, deviceId, project, deviceId, Timestamp.from(start));
        return at == null ? null : at.toInstant();
    }

    /** listAmusementDeviceStopEvents：与停用设备同权限同范围，外审账号只看停用起点落在其数据时段内的记录；停用起点倒序。 */
    public List<Event> list(String projectId) {
        String project = requireText(projectId, "project_id");
        scope.requireReadScope(project, "amusement.device.view");
        return jdbc.query(SELECT + " WHERE e.project_id=?" + AuditDataWindow.andInstant("e.stopped_at") + " ORDER BY e.stopped_at DESC, e.id", this::row, project);
    }

    private void recover(String project, Event event, List<AmusementDeviceStopScope.Stop> stops, Instant now) {
        boolean fault = event.reasons().contains("fault");
        Timestamp since = Timestamp.from(event.stoppedAt());
        FaultRelease release = null;
        if (fault) {
            String lastFault = jdbc.queryForList("SELECT i.id FROM amusement_incidents i WHERE i.project_id=? AND i.device_id=? AND i.incident_type='fault' AND "
                    + AmusementDeviceStopScope.BLOCK_START + ">=? ORDER BY i.occurred_at DESC, i.id DESC LIMIT 1",
                    String.class, project, event.deviceCode(), since).stream().findFirst().orElse(null);
            release = lastFault == null ? null : jdbc.query("SELECT m.supervisor_confirmed_by, m.confirmed_at, s.id, " + EFFECTIVE
                    + " FROM amusement_incidents i, amusement_maintenance_record m, amusement_safety_inspections s WHERE i.id=? AND "
                    + AmusementDeviceStopScope.RELEASE + " ORDER BY greatest(m.confirmed_at, " + EFFECTIVE + "), s.id LIMIT 1",
                    (rs, n) -> new FaultRelease(new Stamp(rs.getString(1), rs.getTimestamp(2).toInstant()),
                            new Stamp(rs.getString(3), rs.getTimestamp(4).toInstant())), lastFault).stream().findFirst().orElse(null);
        }
        // 裁决 97⑮：这台没有放行配对、而有本设备码改出去的处置记录（不早于停用起点，取最晚）——故障按改设备放行。
        Stamp moved = fault && release == null ? jdbc.query("""
                SELECT a.operator_user_id, a.created_at FROM amusement_incident_actions a JOIN amusement_incidents i ON i.id=a.incident_id
                 WHERE i.project_id=? AND a.action_type='device_changed' AND a.from_device_id=? AND a.created_at>=? ORDER BY a.created_at DESC LIMIT 1
                """, (rs, n) -> new Stamp(rs.getString(1), rs.getTimestamp(2).toInstant()), project, event.deviceCode(), since)
                .stream().findFirst().orElse(null) : null;
        boolean movedNoExpiry = moved != null && !event.reasons().contains("expired");
        Stamp inspection = fault && moved == null ? (release == null ? null : release.inspection()) : movedNoExpiry ? null : jdbc.query("""
                SELECT id, CASE WHEN reopen_status='approved' THEN approved_at ELSE submitted_at END AS effective_at FROM amusement_safety_inspections
                 WHERE project_id=? AND (device_id=? OR device_id IS NULL) AND overall_result='pass' AND inspection_status='submitted'
                   AND reopen_status IN ('not_required','approved') AND CASE WHEN reopen_status='approved' THEN approved_at ELSE submitted_at END>=?
                 ORDER BY effective_at, id LIMIT 1
                """, (rs, n) -> new Stamp(rs.getString(1), rs.getTimestamp(2).toInstant()), project, event.deviceCode(), since)
                .stream().findFirst().orElse(null);
        Instant recoveredAt = inspection != null ? inspection.at() : movedNoExpiry ? moved.at() : now;
        String inspectionId = inspection == null ? null : inspection.who();
        if (event.reasons().contains("inspection_failed")) {
            // 收尾复核修复 CV-1、CV-6：巡检不合格要等该设备码的不合格单经主管批准恢复营业才放行，项目级合格巡检解除不了——恢复依据取批准时刻不早于停用起点、
            // 批准最晚的那张设备级巡检，恢复时刻取它的批准时刻；同时超期或故障的，与上面那条合格巡检取较晚。
            Stamp approved = jdbc.query("""
                    SELECT id, approved_at FROM amusement_safety_inspections
                     WHERE project_id=? AND device_id=? AND reopen_status='approved' AND approved_at>=? ORDER BY approved_at DESC, id DESC LIMIT 1
                    """, (rs, n) -> new Stamp(rs.getString(1), rs.getTimestamp(2).toInstant()), project, event.deviceCode(), Timestamp.from(event.stoppedAt()))
                    .stream().findFirst().orElse(null);
            boolean passCounts = inspection != null && (fault || event.reasons().contains("expired"));
            recoveredAt = approved == null ? now : passCounts && inspection.at().isAfter(approved.at()) ? inspection.at() : approved.at();
            inspectionId = approved == null ? null : approved.who();
        }
        String approver = null;
        if (fault) {
            if (release != null) {
                approver = release.maintenance().who();
                recoveredAt = release.maintenance().at().isAfter(recoveredAt) ? release.maintenance().at() : recoveredAt;
            } else if (moved != null) {
                approver = moved.who();
                recoveredAt = moved.at().isAfter(recoveredAt) ? moved.at() : recoveredAt;
            }
        } else if (inspectionId != null) {
            approver = jdbc.queryForList("""
                    SELECT operator_id FROM amusement_safety_actions WHERE inspection_id=? AND action_type='approve_reopen' ORDER BY created_at DESC LIMIT 1
                    """, String.class, inspectionId).stream().findFirst().orElse(null);
        }
        // 第十八批裁决 97⑥：恢复时仍整项目停止的，解除取恢复时刻；处置照记最后一次。
        Instant ended = event.projectStopEndedAt();
        if (ended == null && event.projectStopStartedAt() != null) {
            // 第 642 条：不依赖的关键设备，另一台的故障更早放行（且其余关键设备此刻都没有未放行故障）的，解除取那个放行时刻；依赖的停的是它自己，不截短。
            boolean byOtherFault = "critical".equals(event.stopKind()) && AmusementDeviceStopScope.otherFaultSince(event.deviceId(), stops) == null
                    && !"dependent".equals(jdbc.queryForObject("SELECT dependency FROM amusement_devices WHERE id=?", String.class, event.deviceId()));
            Instant released = byOtherFault ? otherFaultReleasedAt(project, event.deviceId(), event.projectStopStartedAt()) : null;
            ended = released != null && released.isBefore(recoveredAt) ? released : recoveredAt;
        }
        jdbc.update("UPDATE amusement_device_stop_events SET recovered_at=?,recovery_inspection_id=?,recovery_approved_by=?,project_stop_ended_at=? WHERE id=?",
                Timestamp.from(recoveredAt), inspectionId, approver, at(ended), event.id());
    }

    private Event row(ResultSet rs, int n) throws SQLException {
        return new Event(rs.getString("id"), rs.getString("device_id"), rs.getString("device_code"), rs.getString("stop_kind"),
                decode(rs.getString("reasons")), rs.getTimestamp("stopped_at").toInstant(), rs.getBoolean("project_stopped"),
                instant(rs.getTimestamp("project_stop_started_at")), instant(rs.getTimestamp("project_stop_ended_at")),
                rs.getString("judgement_id"), stopScope.judgement(rs), instant(rs.getTimestamp("recovered_at")), rs.getString("recovery_inspection_id"),
                rs.getString("recovery_approved_by"), piiCipher.decrypt(rs.getString("recovery_approved_by_name")));
    }

    private static Instant instant(Timestamp at) {
        return at == null ? null : at.toInstant();
    }

    private static Timestamp at(Instant instant) {
        return instant == null ? null : Timestamp.from(instant);
    }

    private List<String> decode(String raw) {
        try {
            return json.readValue(raw, new TypeReference<List<String>>() {});
        } catch (Exception failure) {
            throw new IllegalStateException("停用原因无法读取", failure);
        }
    }

    private String encode(List<String> reasons) {
        try {
            return json.writeValueAsString(reasons);
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }
}
