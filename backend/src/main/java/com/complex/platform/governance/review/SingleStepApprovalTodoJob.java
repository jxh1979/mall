package com.complex.platform.governance.review;

// 文件版本：V0.01

import com.complex.platform.access.AuthorizationService.ProjectReach;
import com.complex.platform.access.staff.EmployeeNoticeRecord;
import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.access.staff.StaffProfileRecord;
import com.complex.platform.common.LocalZone;
import com.complex.platform.complaint.ComplaintRecipients;
import com.complex.platform.complaint.ComplaintRecipients.Recipient;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.governance.review.SingleStepApproval.Side;
import com.complex.platform.governance.review.SingleStepApproval.Trait;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.format.DateTimeFormatter;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

/**
 * 第十八批 GU 段 1182-R2（PGM:529「超过后台配置的时限……未处理的，系统自动提醒并升级到该节点的上一级，不得默认通过，也不得默认拒绝」「不再有上一级可升后
 * 仍然超时的，单据保持待审」）：{@link SingleStepApproval} 各类单步审批的待办。同 FacilityInspectionConfirmTodoJob 范式：逻辑在可直接调用的 {@link #run}，
 * 定时入口只做薄包装，默认关闭，prod 开启（默认每分钟一轮）。
 * 每轮两段：①对账——新出现的待审单加一行（到期时刻按审批时限算好存下），已不在待审状态的关闭；请假、销假的申请人自己就能批自己这张单的，当轮就交给他的
 * 直接上级（清单第 1027 条「本人的交给上一级批」）。②到下次提醒时刻仍未处理的，提醒此刻批得了的人（每次重算，换了人、换了班的也提醒得到；先后批得了的
 * 都记为原审批人）与已升级到的人，并升级到他们的直接上级，一轮升一级；没有上一级可升的只提醒。提醒由条件更新抢到才发，同一时刻再跑不重发。只认最高权限本人批的几类只列入，不提醒、不升级。
 * shortcut: 每轮扫全部待审单、按权限码逐个账号核持有人（同一轮同一个码只算一次）；量大再按权限码一次查持有人。
 */
@Component
public class SingleStepApprovalTodoJob {

    private static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(LocalZone.ID);

    private final NamedParameterJdbcTemplate jdbc;
    private final SupervisorReviewService reviews;
    private final SupervisorReviewRepository reviewRepository;
    private final ComplaintRecipients recipients;
    private final JdbcStaffRepository staff;
    private final AuditEventService audit;
    private final boolean scheduledEnabled;

    public SingleStepApprovalTodoJob(NamedParameterJdbcTemplate jdbc, SupervisorReviewService reviews, SupervisorReviewRepository reviewRepository,
            ComplaintRecipients recipients, JdbcStaffRepository staff, AuditEventService audit,
            @Value("${governance.single-step-approval-todo.scheduled.enabled:false}") boolean scheduledEnabled) {
        this.jdbc = jdbc;
        this.reviews = reviews;
        this.reviewRepository = reviewRepository;
        this.recipients = recipients;
        this.staff = staff;
        this.audit = audit;
        this.scheduledEnabled = scheduledEnabled;
    }

    /** @Scheduled 薄包装：默认关闭，仅在 governance.single-step-approval-todo.scheduled.enabled=true 时执行（默认每分钟一轮）。 */
    @Scheduled(fixedDelayString = "${governance.single-step-approval-todo.scheduled.fixed-delay-ms:60000}")
    public void scheduledRun() {
        if (scheduledEnabled) {
            run(Instant.now());
        }
    }

    private record Todo(String id, SingleStepApproval kind, String objectId, String step, String projectId, String merchantId, String applicant,
            String summary, Instant dueAt, Instant nextRemindAt, List<String> approvers, List<String> escalatedTo) {
    }

    /** 对 now 时刻跑一轮；返回本轮发出的通知条数。 */
    public int run(Instant now) {
        Map<String, List<Recipient>> holders = new HashMap<>();
        return reconcile(now, holders) + remind(now, holders);
    }

    /** 待审单与未关闭待办在同一条查询里对账：代批与关闭同事务提交，不会把刚代批掉的又列进来。 */
    private int reconcile(Instant now, Map<String, List<Recipient>> holders) {
        int sent = 0;
        for (Map<String, Object> row : jdbc.queryForList("SELECT t.id AS todo_id, p.* FROM (" + SingleStepApproval.pendingSql() + ") p FULL JOIN"
                + " (SELECT id, action_type, object_id, step FROM single_step_approval_todos WHERE closed_at IS NULL) t"
                + " ON t.action_type = p.action_type AND t.object_id = p.object_id AND t.step = p.step"
                + " WHERE t.id IS NULL OR p.object_id IS NULL", Map.of())) {
            if (row.get("todo_id") != null) {
                jdbc.update("UPDATE single_step_approval_todos SET closed_at = :now WHERE id = :id AND closed_at IS NULL",
                        new MapSqlParameterSource("id", row.get("todo_id")).addValue("now", Timestamp.from(now)));
                continue;
            }
            SingleStepApproval kind = SingleStepApproval.of((String) row.get("action_type")).orElseThrow();
            String step = (String) row.get("step");
            Instant submitted = row.get("submitted_at") == null ? now : ((Timestamp) row.get("submitted_at")).toInstant();
            Instant due = reviews.deadlineFrom(kind.actionType(), submitted);
            Todo todo = new Todo("ssat_" + UUID.randomUUID().toString().replace("-", ""), kind, (String) row.get("object_id"), step,
                    (String) row.get("project_id"), (String) row.get("merchant_id"), (String) row.get("applicant_user_id"), (String) row.get("summary"),
                    due, kind.masterOnly(step) ? null : due, List.of(), List.of());
            List<String> superior = kind.has(Trait.OWN_TO_SUPERIOR) && approvers(todo, now, holders).contains(todo.applicant())
                    ? reviewRepository.findDirectSuperior(todo.applicant()).stream().toList() : List.of();
            MapSqlParameterSource params = new MapSqlParameterSource("id", todo.id()).addValue("type", kind.actionType()).addValue("object", todo.objectId())
                    .addValue("parent", row.get("parent_object_id")).addValue("step", step).addValue("project", todo.projectId())
                    .addValue("merchant", todo.merchantId()).addValue("applicant", todo.applicant()).addValue("summary", todo.summary())
                    .addValue("submitted", Timestamp.from(submitted)).addValue("due", Timestamp.from(due))
                    .addValue("next", todo.nextRemindAt() == null ? null : Timestamp.from(due)).addValue("superior", String.join(",", superior));
            if (jdbc.update("""
                    INSERT INTO single_step_approval_todos (id, action_type, object_id, parent_object_id, step, project_id, merchant_id, applicant_user_id,
                        summary, submitted_at, due_at, next_remind_at, approver_user_ids, escalated_to)
                    VALUES (:id, :type, :object, :parent, :step, :project, :merchant, :applicant, :summary, :submitted, :due, CAST(:next AS timestamptz),
                        string_to_array(:superior, ','), string_to_array(:superior, ',')) ON CONFLICT DO NOTHING""", params) == 1 && !superior.isEmpty()) {
                sent += notify(todo, "escalated", superior, superior, "本人的申请交由您审批：" + kind.label(),
                        todo.summary() + "。申请人自己也能批这类单，按规矩交由您审批，请到「超时待批」办理。", now);
            }
        }
        return sent;
    }

    private int remind(Instant now, Map<String, List<Recipient>> holders) {
        int sent = 0;
        for (Todo todo : jdbc.query("SELECT * FROM single_step_approval_todos WHERE closed_at IS NULL AND next_remind_at <= :now ORDER BY next_remind_at, id",
                new MapSqlParameterSource("now", Timestamp.from(now)), (rs, n) -> todo(rs))) {
            List<String> current = List.of();
            Set<String> superiors = new LinkedHashSet<>();
            // 本人的请假、销假已交给上一级的不重算，免得同级主管开始收提醒
            if (!todo.kind().has(Trait.OWN_TO_SUPERIOR) || todo.approvers().isEmpty() || !todo.escalatedTo().containsAll(todo.approvers())) {
                current = approvers(todo, now, holders);
                if (current.isEmpty() && todo.kind().nightDutyStep(todo.step())) {
                    continue; // 这会儿没人当夜班：不推迟，等有人当班那一轮再提醒、升级
                }
                current = current.stream().filter(user -> !user.equals(todo.applicant())).toList();
                if (current.isEmpty() && todo.escalatedTo().isEmpty() && todo.applicant() != null) {
                    // 除申请人外没有人能批：他的直接上级就是原审批人，本轮不再往上升
                    current = reviewRepository.findDirectSuperior(todo.applicant()).stream().toList();
                    superiors.addAll(current);
                }
            }
            List<String> handling = Stream.concat(current.stream(), todo.escalatedTo().stream()).distinct().toList();
            if (superiors.isEmpty()) {
                handling.stream().map(user -> superiorOf(user, todo.applicant())).flatMap(Optional::stream)
                        .filter(user -> !handling.contains(user)).forEach(superiors::add);
            }
            if (jdbc.update("""
                    UPDATE single_step_approval_todos SET approver_user_ids = string_to_array(:approvers, ','),
                           escalated_to = escalated_to || string_to_array(:superiors, ','), next_remind_at = :next
                     WHERE id = :id AND closed_at IS NULL AND next_remind_at = :seen""", new MapSqlParameterSource("id", todo.id())
                    .addValue("approvers", Stream.concat(todo.approvers().stream(), current.stream()).distinct().collect(Collectors.joining(",")))
                    .addValue("superiors", String.join(",", superiors))
                    .addValue("next", Timestamp.from(reviews.deadlineFrom(todo.kind().actionType(), now)))
                    .addValue("seen", Timestamp.from(todo.nextRemindAt()))) == 1) {
                Set<String> to = new LinkedHashSet<>(handling);
                to.addAll(superiors);
                sent += notify(todo, superiors.isEmpty() ? "reminded" : "escalated", to, superiors, "审批超时未处理：" + todo.kind().label(),
                        todo.summary() + "。" + overdue(todo.dueAt(), now) + "（到期 " + TIME.format(todo.dueAt()) + "），单据仍待审。原审批人请到「"
                                + todo.kind().page() + "」办理；上一级请先催办原审批人，仍不处理的到「超时待批」写明催办方式后代批。", now);
            }
        }
        return sent;
    }

    /** 此刻批得了这张单这一步的人（含申请人本人）。 */
    private List<String> approvers(Todo todo, Instant now, Map<String, List<Recipient>> holders) {
        return todo.kind().nightDutyStep(todo.step()) ? nightDuty(todo.projectId(), now)
                : holders.computeIfAbsent(todo.kind().permission(todo.step()), recipients::holders).stream()
                        .filter(holder -> canDecide(holder, todo)).map(Recipient::userId).toList();
    }

    private static boolean canDecide(Recipient holder, Todo todo) {
        if (holder.merchantId() != null) {
            return holder.merchantId().equals(todo.merchantId());
        }
        ProjectReach reach = holder.reach();
        if (todo.kind().side() == Side.MERCHANT) {
            return todo.merchantId() == null && reach.platformAdmin();
        }
        return todo.projectId() != null ? reach.covers(todo.projectId())
                : todo.kind().has(Trait.ANY_PROJECT) || (todo.kind().has(Trait.ALL_PROJECTS) ? reach.allProjects() : reach.platformAdmin());
    }

    /** 本项目此刻在班的夜班值班经理（含顶班人）。 */
    private List<String> nightDuty(String projectId, Instant now) {
        return jdbc.queryForList("SELECT id FROM staff_shift_schedules WHERE night_duty_project_id = :project AND start_at <= :now AND end_at > :now",
                new MapSqlParameterSource("project", projectId).addValue("now", Timestamp.from(now)), String.class).stream()
                .flatMap(shift -> staff.findEffectiveShiftHolders(shift, now).stream()).map(holder -> holder.userId()).distinct().toList();
    }

    /** 直接上级；上级就是申请人本人的，换成申请人的直接上级。 */
    private Optional<String> superiorOf(String user, String applicant) {
        return reviewRepository.findDirectSuperior(user)
                .flatMap(superior -> superior.equals(applicant) ? reviewRepository.findDirectSuperior(superior) : Optional.of(superior));
    }

    private String overdue(Instant due, Instant now) {
        int days = 0;
        for (Instant next = reviews.addWorkingDays(due, 1); !next.isAfter(now); next = reviews.addWorkingDays(next, 1)) {
            days++;
        }
        return days == 0 ? "已超过审批时限" : "已超过审批时限 " + days + " 个工作日";
    }

    /** 发员工系统通知并留痕；没有员工档案的（最高权限）收不到通知，到页面看。 */
    private int notify(Todo todo, String stage, Collection<String> users, Collection<String> superiors, String title, String body, Instant now) {
        List<String> profiles = users.stream().map(staff::findProfileByUserId).flatMap(Optional::stream).map(StaffProfileRecord::id).distinct().toList();
        for (String profile : profiles) {
            staff.saveNotice(new EmployeeNoticeRecord("notice_" + UUID.randomUUID().toString().replace("-", ""), profile, "system_notice",
                    title, body, false, "pending", null, "system", now, now));
        }
        audit.recordSuccess("governance.single_step_approval." + stage, Optional.ofNullable(todo.kind().permission(todo.step())).orElse("night_duty"),
                "single_step_approval_todo", todo.id(), null, null, Map.of("action_type", todo.kind().actionType(), "object_id", todo.objectId(),
                        "step", todo.step(), "due_at", todo.dueAt().toString(), "escalated_to", List.copyOf(superiors), "notified", profiles.size()));
        return profiles.size();
    }

    private static Todo todo(ResultSet rs) throws SQLException {
        return new Todo(rs.getString("id"), SingleStepApproval.of(rs.getString("action_type")).orElseThrow(), rs.getString("object_id"),
                rs.getString("step"), rs.getString("project_id"), rs.getString("merchant_id"), rs.getString("applicant_user_id"), rs.getString("summary"),
                rs.getTimestamp("due_at").toInstant(), rs.getTimestamp("next_remind_at").toInstant(),
                List.of((String[]) rs.getArray("approver_user_ids").getArray()), List.of((String[]) rs.getArray("escalated_to").getArray()));
    }
}
