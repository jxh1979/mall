package com.complex.platform.facility;

// 文件版本：V0.01

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.staff.EmployeeNoticeRecord;
import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.access.staff.StaffProfileRecord;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.governance.review.SupervisorReviewRepository;
import com.complex.platform.governance.review.SupervisorReviewService;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 第十八批 CV 段第 427 条：楼宇巡检轻记录待主管确认的待办、提醒与升级。依据：第十八批裁决 97②「待办＋可配期限升级」：列进楼宇主管的待办；超过可配天数
 * （出厂默认例如 3 天）先提醒主管，再超期升级给他的直接上级；PGM:529「任一业务审批节点超过后台配置的时限（业务参数，按审批类型可配，出厂默认 3 个工作日……）
 * 未处理的，系统自动提醒并升级到该节点的上一级……不得默认通过，也不得默认拒绝」。同 BarUnpaidCloseEscalationJob 范式：逻辑在可直接调用的 {@link #run}，
 * 定时入口只做薄包装，默认关闭，prod 开启（默认每分钟一轮）。
 * 每轮三段：①停在发现异常、还没有待办的任务列进待办（提醒期限＝巡检人提交时刻加审批时限 facility.inspection.supervisor_confirm，升级期限＝提醒期限再加
 * 同样时限，列入时算好存下），给覆盖该项目的物业主管（{@link FacilityWorkOrderService#supervisors}，第十二批裁决第 9 条落地）各发一条员工系统通知；
 * ②到提醒期限仍停在发现异常的提醒同一批物业主管；③到升级期限仍停在发现异常的，记下这些物业主管的直接上级（escalated_to，这些账号在该任务上可直接主管确认或
 * 转整改工单）并各发一条通知，没有上级的不另发。提醒、升级各只一次（条件写入抢到才发）；任务确认或转工单后离开发现异常即停，不发结束通知。三段逐任务留痕。
 * ponytail: 每轮扫全部发现异常的任务、物业主管名单逐个账号核权限（有通知要发的一轮只算一次）；量大再按权限码一次查持有人。
 */
@Component
public class FacilityInspectionConfirmTodoJob {

    private static final String PERM = "facility.inspection.manage";
    private static final String ACTION = SupervisorReviewService.FACILITY_INSPECTION_CONFIRM_ACTION;

    private final NamedParameterJdbcTemplate jdbc;
    private final FacilityWorkOrderService workOrders;
    private final SupervisorReviewService reviews;
    private final SupervisorReviewRepository reviewRepository;
    private final JdbcStaffRepository staff;
    private final AuditEventService audit;
    private final boolean scheduledEnabled;

    public FacilityInspectionConfirmTodoJob(NamedParameterJdbcTemplate jdbc, FacilityWorkOrderService workOrders, SupervisorReviewService reviews,
            SupervisorReviewRepository reviewRepository, JdbcStaffRepository staff, AuditEventService audit,
            @Value("${facility.inspection-confirm-todo.scheduled.enabled:false}") boolean scheduledEnabled) {
        this.jdbc = jdbc;
        this.workOrders = workOrders;
        this.reviews = reviews;
        this.reviewRepository = reviewRepository;
        this.staff = staff;
        this.audit = audit;
        this.scheduledEnabled = scheduledEnabled;
    }

    /** @Scheduled 薄包装：默认关闭，仅在 facility.inspection-confirm-todo.scheduled.enabled=true 时执行（默认每分钟一轮）。 */
    @Scheduled(fixedDelayString = "${facility.inspection-confirm-todo.scheduled.fixed-delay-ms:60000}")
    public void scheduledRun() {
        if (scheduledEnabled) {
            run(Instant.now());
        }
    }

    private record Task(String id, String projectId, String title, String note, Instant since, Instant due) {}

    /** 对 now 时刻跑一轮列入、提醒、升级；返回本轮发出的通知条数。 */
    public int run(Instant now) {
        String abnormalNote = "(SELECT r.abnormal_note FROM facility_inspection_records r WHERE r.task_id = t.id AND r.result = 'abnormal'"
                + " ORDER BY r.recorded_at DESC LIMIT 1) AS note";
        List<Task> fresh = tasks("SELECT t.id, t.project_id, t.title, " + abnormalNote + ", COALESCE(t.completed_at, t.updated_at) AS since,"
                + " NULL::timestamptz AS due FROM facility_inspection_tasks t WHERE t.status = 'abnormal'"
                + " AND NOT EXISTS (SELECT 1 FROM facility_inspection_confirm_todos d WHERE d.task_id = t.id) ORDER BY t.id", now);
        List<Task> remind = tasks("SELECT t.id, t.project_id, t.title, " + abnormalNote + ", NULL::timestamptz AS since, d.remind_due_at AS due"
                + " FROM facility_inspection_confirm_todos d JOIN facility_inspection_tasks t ON t.id = d.task_id"
                + " WHERE t.status = 'abnormal' AND d.reminded_at IS NULL AND d.remind_due_at <= :now ORDER BY t.id", now);
        List<Task> escalate = tasks("SELECT t.id, t.project_id, t.title, " + abnormalNote + ", NULL::timestamptz AS since, d.escalate_due_at AS due"
                + " FROM facility_inspection_confirm_todos d JOIN facility_inspection_tasks t ON t.id = d.task_id"
                + " WHERE t.status = 'abnormal' AND d.escalated_at IS NULL AND d.escalate_due_at <= :now ORDER BY t.id", now);
        if (fresh.isEmpty() && remind.isEmpty() && escalate.isEmpty()) {
            return 0;
        }
        Map<String, AuthorizationService.ProjectReach> supervisors = workOrders.supervisors();
        int sent = 0;
        for (Task task : fresh) {
            Instant remindDue = reviews.deadlineFrom(ACTION, task.since());
            Instant escalateDue = reviews.deadlineFrom(ACTION, remindDue);
            if (jdbc.update("""
                    INSERT INTO facility_inspection_confirm_todos (task_id, project_id, listed_at, remind_due_at, escalate_due_at)
                    VALUES (:task, :project, :now, :remind, :escalate) ON CONFLICT (task_id) DO NOTHING""",
                    params(task.id(), now).addValue("project", task.projectId()).addValue("remind", Timestamp.from(remindDue))
                            .addValue("escalate", Timestamp.from(escalateDue))) == 1) {
                sent += notify(task, "listed", supervisorsOf(supervisors, task), "楼宇巡检轻记录待主管确认：" + task.title(),
                        "巡检发现异常（轻记录）：" + task.note() + "。请在确认期限（" + FacilityAlarmService.DUE_FORMAT.format(remindDue)
                                + "）前到「楼宇运营工作台」点主管确认或转整改工单。", now);
            }
        }
        for (Task task : remind) {
            if (claim("reminded_at", task.id(), now, null)) {
                sent += notify(task, "reminded", supervisorsOf(supervisors, task), "楼宇巡检轻记录已超过确认期限仍未确认：" + task.title(),
                        "巡检发现异常（轻记录）：" + task.note() + "。已超过确认期限（" + FacilityAlarmService.DUE_FORMAT.format(task.due())
                                + "）仍未确认，请到「楼宇运营工作台」点主管确认或转整改工单。", now);
            }
        }
        for (Task task : escalate) {
            Set<String> superiors = new LinkedHashSet<>();
            for (String profileId : supervisorsOf(supervisors, task)) {
                staff.findProfileById(profileId).map(StaffProfileRecord::userId).flatMap(reviewRepository::findDirectSuperior)
                        .ifPresent(superiors::add);
            }
            if (claim("escalated_at", task.id(), now, String.join(",", superiors))) {
                List<String> recipients = superiors.stream().map(user -> staff.findProfileByUserId(user).map(StaffProfileRecord::id).orElse(null))
                        .filter(Objects::nonNull).distinct().toList();
                sent += notify(task, "escalated", recipients, "楼宇巡检轻记录待确认已超期，升级由您处理：" + task.title(),
                        "巡检发现异常（轻记录）：" + task.note() + "。物业主管在确认期限（" + FacilityAlarmService.DUE_FORMAT.format(task.due())
                                + "）内仍未确认，升级由您处理：可在「楼宇运营工作台」该任务上点主管确认或转整改工单。", now);
            }
        }
        return sent;
    }

    private List<Task> tasks(String sql, Instant now) {
        return jdbc.query(sql, new MapSqlParameterSource("now", Timestamp.from(now)), (rs, n) -> new Task(rs.getString("id"),
                rs.getString("project_id"), rs.getString("title"), rs.getString("note"), instant(rs.getTimestamp("since")),
                instant(rs.getTimestamp("due"))));
    }

    private static Instant instant(Timestamp ts) {
        return ts == null ? null : ts.toInstant();
    }

    private MapSqlParameterSource params(String taskId, Instant now) {
        return new MapSqlParameterSource("task", taskId).addValue("now", Timestamp.from(now));
    }

    /** 提醒或升级只赢一次（条件写入）；升级同时记下升级对象账号。 */
    private boolean claim(String column, String taskId, Instant now, String escalatedTo) {
        String set = escalatedTo == null ? column + " = :now" : column + " = :now, escalated_to = string_to_array(:to, ',')";
        return jdbc.update("UPDATE facility_inspection_confirm_todos SET " + set + " WHERE task_id = :task AND " + column + " IS NULL",
                params(taskId, now).addValue("to", escalatedTo)) == 1;
    }

    private List<String> supervisorsOf(Map<String, AuthorizationService.ProjectReach> supervisors, Task task) {
        return supervisors.entrySet().stream().filter(entry -> entry.getValue().covers(task.projectId())).map(Map.Entry::getKey).toList();
    }

    private int notify(Task task, String stage, List<String> profileIds, String title, String body, Instant now) {
        for (String profileId : profileIds) {
            staff.saveNotice(new EmployeeNoticeRecord("notice_" + UUID.randomUUID().toString().replace("-", ""), profileId, "system_notice",
                    title, body, false, "pending", null, "system", now, now));
        }
        audit.recordSuccess("facility.inspection_confirm_todo_notified", PERM, "facility_inspection_task", task.id(), null, null,
                Map.of("stage", stage, "project_id", Objects.toString(task.projectId(), ""), "notified", profileIds.size()));
        return profileIds.size();
    }
}
