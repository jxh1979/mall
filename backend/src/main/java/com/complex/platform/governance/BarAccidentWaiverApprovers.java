package com.complex.platform.governance;

// 文件版本：V0.01

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.governance.chain.ApprovalChainNode;
import com.complex.platform.governance.review.SupervisorReviewRepository;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.stream.Stream;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/** 第 745 条（BSM:1070「须经店长、夜班值班经理与娱乐平台公司负责人三方批准」）：一张酒吧账单的事故免单由哪三位、按什么顺序批。 */
@Component
public class BarAccidentWaiverApprovers {

    public static final String ACTION = "bar.bill_accident_waiver";
    private static final String[] REVIEW = {"governance.supervisor_review.view", "governance.supervisor_review.approve"};

    private final NamedParameterJdbcTemplate jdbc;
    private final AccessRepository access;
    private final AuthorizationService auth;
    private final JdbcStaffRepository staff;
    private final TicketPrincipalReview ticketReview;
    private final SupervisorReviewRepository reviews;

    public BarAccidentWaiverApprovers(NamedParameterJdbcTemplate jdbc, AccessRepository access, AuthorizationService auth,
            JdbcStaffRepository staff, TicketPrincipalReview ticketReview, SupervisorReviewRepository reviews) {
        this.jdbc = jdbc;
        this.access = access;
        this.auth = auth;
        this.staff = staff;
        this.ticketReview = ticketReview;
        this.reviews = reviews;
    }

    /** 主线上依次三个指定到人的节点；三位互不相同，都不是提交人，缺一方就不送审。 */
    public List<ApprovalChainNode> nodes(String reviewId, String applicant) {
        Map<String, Object> bill = jdbc.queryForMap("""
                SELECT b.merchant_id AS bar, COALESCE(s.project_id, m.project_id) AS project
                  FROM supervisor_review_decisions d JOIN bar_bills b ON b.id = d.object_id JOIN merchants m ON m.id = b.merchant_id
                  LEFT JOIN bar_tables t ON t.id = b.table_id LEFT JOIN spaces s ON s.id = t.space_id
                 WHERE d.review_id = :review""", Map.of("review", reviewId));
        String bar = (String) bill.get("bar");
        Predicate<String> eligible = user -> !user.equals(applicant) && holds(user, REVIEW);
        String night = nightDuty((String) bill.get("project")).filter(eligible).findFirst().orElseThrow(() -> missing("在班的夜班值班经理"));
        String store = storeManager(applicant, activeUsers("merchant_id = :bar", bar).filter(eligible.and(user -> !user.equals(night)))
                .filter(user -> holds(user, "bar.bill.hang_escalation")).toList()).orElseThrow(() -> missing("本店店长"));
        // shortcut: 逐个不挂店的在用账号判一次，这类账号上千、送审变慢时改成先按持码角色筛。
        String head = activeUsers("merchant_id IS NULL", bar).filter(user -> !user.equals(night))
                .filter(user -> ticketReview.eligible(bar, ACTION, user, "customer.blacklist.approve", 0)).filter(eligible)
                .max(Comparator.comparingInt(auth::levelRankOf)).orElseThrow(() -> missing("本店所属娱乐平台公司负责人"));
        List<ApprovalChainNode> nodes = new ArrayList<>();
        for (String approver : List.of(store, night, head)) {
            nodes.add(new ApprovalChainNode("node_" + UUID.randomUUID(), reviewId, ApprovalChainNode.MAIN_LINE, nodes.size() + 1,
                    ApprovalChainNode.KIND_USER, approver, ApprovalChainNode.PENDING, null, null, null, null, 0, null));
        }
        return nodes;
    }

    /** 多位店长时取提交人直接上级链上最近的那位，链上没有取编号最小的。 */
    private Optional<String> storeManager(String applicant, List<String> managers) {
        Set<String> seen = new HashSet<>(Set.of(applicant));
        for (String up = reviews.findDirectSuperior(applicant).orElse(null); up != null && seen.add(up); up = reviews.findDirectSuperior(up).orElse(null)) {
            if (managers.contains(up)) {
                return Optional.of(up);
            }
        }
        return managers.stream().findFirst();
    }

    /** 本综合体此刻在班的夜班值班经理，有人顶班的是顶班人。 */
    private Stream<String> nightDuty(String project) {
        Instant now = Instant.now();
        return project == null ? Stream.empty() : jdbc.queryForList("""
                SELECT id FROM staff_shift_schedules WHERE night_duty_project_id = :project AND start_at <= :now AND end_at > :now ORDER BY id""",
                Map.of("project", project, "now", Timestamp.from(now)), String.class).stream()
                .flatMap(shift -> staff.findEffectiveShiftHolders(shift, now).stream()).map(JdbcStaffRepository.ShiftHolder::userId);
    }

    private Stream<String> activeUsers(String where, String bar) {
        return jdbc.queryForList("SELECT id FROM access_users WHERE status = 'active' AND " + where + " ORDER BY id", Map.of("bar", bar), String.class).stream();
    }

    private boolean holds(String userId, String... permissions) {
        return access.findUserById(userId).map(u -> new AccessActor(u.id(), u.username(), u.accountType(), u.organizationId(), u.merchantId(), u.status()))
                .filter(actor -> Stream.of(permissions).allMatch(code -> auth.hasEffectivePermission(actor, code))).isPresent();
    }

    private static ApiException missing(String party) {
        return ApiException.conflict("BAR_WAIVER_APPROVER_MISSING",
                "现在没有" + party + "，不能免单；审批人须有主管复核的查看和审批权限，且不是提交人本人");
    }
}
