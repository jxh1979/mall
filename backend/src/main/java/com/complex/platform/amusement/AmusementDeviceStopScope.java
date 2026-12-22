package com.complex.platform.amusement;

// 文件版本：V0.03

import com.complex.platform.common.crypto.PiiCipher;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 CF 段第 407 条 407-R2：按设备分级判停机范围（BSM:1271「某台设备巡检超期、巡检不合格或发生故障时，按其类别处置：辅助设备只停用该台设备本身，
 * 项目是否可以在其余条件下继续运行，由工程岗位或安全岗位判断……没有留痕的一律按停止运行处理；关键安全设备……不存在依赖关系、且其余关键安全设备均无故障的，
 * 只停该台故障设备，项目可继续运行；存在依赖关系的，整个游乐项目停止新增核销并停止运行」「停用的设备完成合格巡检后才放行」；DEC-R3B-2026-08-04-22）。
 * 只看在役设备：巡检超期（最近合格巡检为空或加设备周期——没有用项目缺省周期——早于当前）或巡检不合格（该设备码有未复检或待主管批准的巡检）即停用；
 * 停用起点取超期到期时刻（从没合格巡检过取建档时刻）与最早那条未结巡检的建立时刻中较早者，只认这之后的判定。第十八批 CV 段第 444 条 444-R2 接入故障来源（BSM:1270「主管确认检修通过后，设施才能恢复营业。」；决策台账「……检修完成且经主管确认通过后才能恢复核销和运行」）：
 * 该设备码有登记的设备故障、且还没放行（{@link #RELEASE}，第十八批裁决 97⑦：故障之后填写并经主管确认的检修，加该检修填写之后的合格巡检）的即停用，
 * 故障单状态不影响放行（裁决 97⑧），停用起点一并取最早的未放行故障的登记时刻（阻断时间，裁决 97⑫；放行的「故障之后」仍按发生时刻）。分级未生效的设备超期照旧整项目拦（SAFETY_INSPECTION_EXPIRED），其设备级不合格仍由 {@link AmusementInspectionDayGate} 整项目拦。
 * 第十八批裁决 97⑩：登记为「整个项目」（不写设备）的设备故障未放行即整项目拦（PROJECT_FAULT_STOPPED，不进停用设备、不改营业态）；裁决 97⑮：主管改过登记设备的故障，
 * 在现登记设备上从改的那一刻起拦（{@link #BLOCK_START}），旧设备不再因本单停用。
 * 第 642 条（改-13）：「其余关键安全设备均无故障」只按有没有未放行的故障判（{@link #otherFaultSince}），其余关键设备只是巡检超期、不合格的不算，各停各台。
 */
@Component
class AmusementDeviceStopScope {

    /** 停用设备。reasons 为 expired（巡检超期）、inspection_failed（巡检不合格）、fault（设备故障，第 444 条）；latestJudgement 为停用起点之后最新一条判定（没有为空）；faultSince 为未放行故障的最早阻断起点（没有为空，不进出参）。 */
    public record Stop(String deviceId, String deviceCode, String name, String safetyClass, String dependency, List<String> reasons,
                Instant stoppedAt, Judgement latestJudgement, @JsonIgnore Instant faultSince) {}

    /** judgedByName＝判定人的员工档案姓名（第 537 条、规矩 40「姓名（账号）」；没有员工档案为空）。 */
    public record Judgement(String id, String deviceId, String conclusion, List<String> conditions, String judgedBy, String judgedByName, Instant judgedAt) {}

    /** 判定内容各列（SQL 片段，别名 j＝amusement_device_continue_judgements），由 {@link #judgement} 读出；{@link AmusementDeviceStopEventRecorder} 共用。 */
    static final String JUDGEMENT = "j.id AS j_id,j.device_id AS j_device_id,j.conclusion AS j_conclusion,j.conditions::text AS j_conditions,j.judged_by AS j_judged_by,"
            + "(SELECT p.name FROM staff_profiles p WHERE p.user_id=j.judged_by ORDER BY p.created_at DESC LIMIT 1) AS j_judged_by_name,j.judged_at AS j_judged_at";

    /**
     * 这起设备故障已放行的唯一定义（SQL 条件片段；别名 i＝amusement_incidents、m＝amusement_maintenance_record、s＝amusement_safety_inspections），
     * {@link #openFaultSince}、{@link JdbcAmusementRepository#countOpenFaultIncidentsByProject}、{@link AmusementDeviceStopEventRecorder} 共用。
     * 第十八批裁决 97⑦（J443-29、J444-19「修好后，点位齐的项目级也算」）：故障之后填写、经主管确认的本设备检修，加该检修填写之后的合格巡检（合格时刻有复检取复检时刻），
     * 须是这台的设备级巡检，或项目配了点位时的项目级巡检（373-R1 起配了点位的巡检必走完全部点位）；主管确认与巡检先后不限。裁决 97⑧：故障单状态不影响。
     * 裁决 97⑩：登记为整个项目（i.device_id 为空）的故障，认不写设备的项目级检修与其后的项目级合格巡检（不看是否配点位）。
     */
    static final String RELEASE = """
            m.project_id=i.project_id AND m.device_id IS NOT DISTINCT FROM i.device_id AND m.status='confirmed' AND m.created_at>i.occurred_at
               AND s.project_id=i.project_id AND s.overall_result='pass' AND s.inspection_status='submitted'
               AND s.reopen_status IN ('not_required','approved') AND coalesce(s.rechecked_at,s.inspected_at)>m.created_at
               AND (s.device_id IS NOT DISTINCT FROM i.device_id OR (s.device_id IS NULL AND EXISTS (SELECT 1 FROM amusement_projects p
                    WHERE p.id=i.project_id AND p.inspection_points<>'[]'::jsonb)))
            """;

    /**
     * 第十八批裁决 97⑮（D1-14）：这起故障在现登记设备上的阻断起点（SQL 表达式，别名 i）——改过登记设备的取最后一次改的时刻，否则取登记时刻（裁决 97⑫）。
     * {@link #openFaultSince} 与 {@link AmusementDeviceStopEventRecorder} 共用。
     */
    static final String BLOCK_START = "coalesce((SELECT max(a.created_at) FROM amusement_incident_actions a WHERE a.incident_id=i.id"
            + " AND a.action_type='device_changed'), i.created_at)";

    private final JdbcTemplate jdbc;
    private final AmusementRepository repository;
    private final ObjectMapper json;
    private final PiiCipher piiCipher;

    AmusementDeviceStopScope(JdbcTemplate jdbc, AmusementRepository repository, ObjectMapper json, PiiCipher piiCipher) {
        this.jdbc = jdbc;
        this.repository = repository;
        this.json = json;
        this.piiCipher = piiCipher;
    }

    List<Stop> stops(String projectId, Instant now) {
        int projectInterval = repository.findProjectSafetyCheckIntervalHours(projectId);
        List<Stop> stops = new ArrayList<>();
        for (AmusementDeviceRecord device : repository.listDevicesByProject(projectId)) {
            if (!"active".equals(device.status())) {
                continue;
            }
            List<String> reasons = new ArrayList<>();
            Instant stoppedAt = null;
            Instant due = due(device, projectInterval);
            if (due.isBefore(now)) {
                reasons.add("expired");
                stoppedAt = due;
            }
            Instant failedAt = openFailureSince(projectId, device.deviceCode());
            if (failedAt != null) {
                reasons.add("inspection_failed");
                stoppedAt = stoppedAt == null || failedAt.isBefore(stoppedAt) ? failedAt : stoppedAt;
            }
            Instant faultAt = openFaultSince(projectId, device);
            if (faultAt != null) {
                reasons.add("fault");
                stoppedAt = stoppedAt == null || faultAt.isBefore(stoppedAt) ? faultAt : stoppedAt;
            }
            if (stoppedAt != null) {
                stops.add(new Stop(device.id(), device.deviceCode(), device.name(), device.safetyClass(), device.dependency(),
                        List.copyOf(reasons), stoppedAt, latestJudgement(device.id(), stoppedAt), faultAt));
            }
        }
        return stops;
    }

    /**
     * 项目级拦截原因：整个项目故障未放行 PROJECT_FAULT_STOPPED（第十八批裁决 97⑩）；分级未生效的超期 SAFETY_INSPECTION_EXPIRED；关键设备按依赖关系 CRITICAL_DEVICE_STOPPED；
     * 辅助设备停用起点之后最新一条判定不是「可继续运行」（含没有判定）AUXILIARY_DEVICE_STOPPED。
     */
    List<String> projectReasons(String projectId, Instant now) {
        List<Stop> stops = stops(projectId, now);
        Set<String> reasons = new LinkedHashSet<>();
        if (openProjectFault(projectId)) {
            reasons.add("PROJECT_FAULT_STOPPED");
        }
        for (Stop stop : stops) {
            if (stop.safetyClass() == null) {
                if (stop.reasons().contains("expired")) reasons.add("SAFETY_INSPECTION_EXPIRED");
            } else if (stopsProject(stop, stops)) {
                reasons.add("critical".equals(stop.safetyClass()) ? "CRITICAL_DEVICE_STOPPED" : "AUXILIARY_DEVICE_STOPPED");
            }
        }
        return List.copyOf(reasons);
    }

    /**
     * 分级已生效的这台停用是否整项目停止新增核销：关键设备为依赖或另一台关键设备有未放行故障（第 642 条）；辅助设备停用起点之后最新一条判定不是
     * 「可继续运行」（含没有判定）。stops 为本项目当前全部停用设备。开放判定与停运停用事件的处置（第十八批 CV 段第 443 条）共用。
     */
    static boolean stopsProject(Stop stop, List<Stop> stops) {
        return "critical".equals(stop.safetyClass())
                ? "dependent".equals(stop.dependency()) || otherFaultSince(stop.deviceId(), stops) != null
                : stop.latestJudgement() == null || !"continue".equals(stop.latestJudgement().conclusion());
    }

    /** 第 642 条：除 deviceId 这台外，其余关键设备未放行故障的最早阻断起点；都没有未放行故障为空。 */
    static Instant otherFaultSince(String deviceId, List<Stop> stops) {
        return stops.stream().filter(stop -> "critical".equals(stop.safetyClass()) && !stop.deviceId().equals(deviceId))
                .map(Stop::faultSince).filter(Objects::nonNull).min(Instant::compareTo).orElse(null);
    }

    /**
     * 第十八批裁决 97⑥（J443-11「另记整项目停止起止」）：这台停用使整项目停止运行的起点（只记第一次，已记的由调用方沿用）——辅助设备、依赖的关键设备取停用起点；
     * 不依赖的关键设备不整项目停为空，整项目停取本台停用起点与另一台关键设备故障阻断起点（{@link #otherFaultSince}）两者较晚。
     */
    static Instant projectStopStart(Stop stop, List<Stop> stops, boolean projectStopped) {
        if (!"critical".equals(stop.safetyClass()) || "dependent".equals(stop.dependency())) {
            return stop.stoppedAt();
        }
        if (!projectStopped) {
            return null;
        }
        Instant other = otherFaultSince(stop.deviceId(), stops);
        return other.isAfter(stop.stoppedAt()) ? other : stop.stoppedAt();
    }

    /** 指定设备核销：登记设备超期（分级未生效的同现状），或分级已生效且有未结的设备级巡检，或有未放行的设备故障（不分分级，第 444 条），即该台停用。未登记的设备码不判。 */
    boolean deviceStopped(String projectId, String deviceCode, Instant now) {
        return repository.findDeviceByCode(projectId, deviceCode)
                .map(device -> due(device, repository.findProjectSafetyCheckIntervalHours(projectId)).isBefore(now)
                        || (device.safetyClass() != null && openFailureSince(projectId, deviceCode) != null)
                        || openFaultSince(projectId, device) != null)
                .orElse(false);
    }

    private static Instant due(AmusementDeviceRecord device, int projectInterval) {
        if (device.lastPassInspectionAt() == null) {
            return device.createdAt();
        }
        int hours = device.safetyCheckIntervalHours() != null ? device.safetyCheckIntervalHours() : projectInterval;
        return device.lastPassInspectionAt().plus(Duration.ofHours(hours));
    }

    private Instant openFailureSince(String projectId, String deviceCode) {
        Timestamp at = jdbc.queryForObject("""
                SELECT min(created_at) FROM amusement_safety_inspections
                 WHERE project_id=? AND device_id=? AND reopen_status IN ('pending','pending_approval')
                """, Timestamp.class, projectId, deviceCode);
        return at == null ? null : at.toInstant();
    }

    /**
     * 444-R2：该设备码未放行的设备故障中最早的阻断起点（{@link #BLOCK_START}：登记时刻，改过登记设备的取改的时刻；第十八批裁决 97⑫⑮；没有为空）。
     * 放行见 {@link #RELEASE}（第十八批裁决 97⑦）：故障前已提交、故障后才确认的例行检修不算，检修填写之前（修好前）做的合格巡检不算。
     */
    private Instant openFaultSince(String projectId, AmusementDeviceRecord device) {
        Timestamp at = jdbc.queryForObject("SELECT min(" + BLOCK_START + ")" + """
                 FROM amusement_incidents i
                 WHERE i.project_id=? AND i.device_id=? AND i.incident_type='fault'
                   AND NOT EXISTS (SELECT 1 FROM amusement_maintenance_record m, amusement_safety_inspections s WHERE
                """ + RELEASE + ")", Timestamp.class, projectId, device.deviceCode());
        return at == null ? null : at.toInstant();
    }

    /** 第十八批裁决 97⑩（D1-02、D1-03）：本项目有登记为「整个项目」（不写设备）且还没放行的设备故障。 */
    boolean openProjectFault(String projectId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM amusement_incidents i WHERE i.project_id=? AND i.device_id IS NULL AND i.incident_type='fault'
                   AND NOT EXISTS (SELECT 1 FROM amusement_maintenance_record m, amusement_safety_inspections s WHERE
                """ + RELEASE + "))", Boolean.class, projectId));
    }

    private Judgement latestJudgement(String deviceId, Instant since) {
        return jdbc.query("SELECT " + JUDGEMENT + """
                 FROM amusement_device_continue_judgements j
                 WHERE j.device_id=? AND j.judged_at>=? ORDER BY j.judged_at DESC, j.id DESC LIMIT 1
                """, (rs, n) -> judgement(rs), deviceId, Timestamp.from(since)).stream().findFirst().orElse(null);
    }

    /** 读出 {@link #JUDGEMENT} 各列（员工档案姓名加密落库，读出解密）；左联没有判定的为空。 */
    Judgement judgement(ResultSet rs) throws SQLException {
        return rs.getString("j_id") == null ? null : new Judgement(rs.getString("j_id"), rs.getString("j_device_id"), rs.getString("j_conclusion"),
                conditions(rs.getString("j_conditions")), rs.getString("j_judged_by"), piiCipher.decrypt(rs.getString("j_judged_by_name")),
                rs.getTimestamp("j_judged_at").toInstant());
    }

    private List<String> conditions(String raw) {
        try {
            return json.readValue(raw, new TypeReference<List<String>>() {});
        } catch (Exception failure) {
            throw new IllegalStateException("继续运行判定依据无法读取", failure);
        }
    }
}
