package com.complex.platform.customer;

// 文件版本：V0.03

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditDisplayNames;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.gate.ActionGateAspect;
import com.complex.platform.gate.GuardedAction;
import java.time.Instant;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static com.complex.platform.common.Strings.trimToNull;

/**
 * ROOT-03 clients-R9 客人端只读展示：BSM 第 857 行「查看综合体介绍、营业时间、活动公告、票务入口」、第 878 行「连接游乐系统，展示可预定项目和场次」。
 * 综合体介绍与活动公告按第十三批裁决第 5 条「运营编辑后走审批，批准才对客人展示」：发布动作经现有准入审批（supervisor_review_policies
 * customer.home_content.publish，一级上级），批准后同一内容再提交才写入 customer_home_contents，客人端只读已发布内容。
 */
@Service
public class CustomerShowcaseService {

    static final String MANAGE_PERMISSION = "customer.home_content.manage";
    private static final String APPROVE_PERMISSION = "governance.supervisor_review.approve";
    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

    public record BusinessHours(String venueId, String venueName, int dayOfWeek, String openTime, String closeTime) {
    }

    /** intro / announcement＝已批准发布的综合体介绍与活动公告（未发布为空）。 */
    public record Project(String projectId, String projectName, String address, String intro, String announcement,
            List<BusinessHours> businessHours) {
    }

    public record AmusementSession(String sessionId, Instant startTime, Instant endTime, int capacity, int usedCapacity, String status) {
    }

    public record AmusementProject(String amusementProjectId, String projectName, String openStatus, List<AmusementSession> sessions) {
    }

    public record HomeContentRequest(String idempotencyKey, String intro, String announcement) {
    }

    /**
     * intro / announcement＝已发布（客人端可见）；draft*＝已提交待审批的原文（裁决第 5 条，审批人审批前据此核对；未提交为空）。
     * draftSubmittedByName＝提交人员工档案姓名（取不到为空）；draftReviewStatus / draftReviewComment＝这份待审原文那次送审的进度与驳回意见
     * （第十八批 CW 段第 430 条 430-R1，对不上为空）。
     */
    public record HomeContent(String projectId, String intro, String announcement, String publishedBy, Instant publishedAt,
            String draftIntro, String draftAnnouncement, String draftSubmittedBy, Instant draftSubmittedAt,
            String draftSubmittedByName, String draftReviewStatus, String draftReviewComment) {

        HomeContent withDraft(String name, String status, String comment) {
            return new HomeContent(projectId, intro, announcement, publishedBy, publishedAt, draftIntro, draftAnnouncement, draftSubmittedBy,
                    draftSubmittedAt, name, status, comment);
        }
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final AuthorizationService authorizationService;
    private final IdempotencyService idempotencyService;
    private final AuditEventService auditEventService;
    private final AuditDisplayNames displayNames;

    public CustomerShowcaseService(NamedParameterJdbcTemplate jdbc, AuthorizationService authorizationService,
            IdempotencyService idempotencyService, AuditEventService auditEventService, AuditDisplayNames displayNames) {
        this.jdbc = jdbc;
        this.authorizationService = authorizationService;
        this.idempotencyService = idempotencyService;
        this.auditEventService = auditEventService;
        this.displayNames = displayNames;
    }

    /** 客人端（匿名可读）：启用中的综合体、各场地营业时间（停用的星期不列）、已发布的介绍与公告。 */
    public List<Project> listProjects() {
        Map<String, List<BusinessHours>> hours = new LinkedHashMap<>();
        jdbc.query("""
                SELECT s.project_id, h.venue_id, s.space_name, h.day_of_week, h.open_time, h.close_time
                  FROM venue_business_hours h JOIN spaces s ON s.id = h.venue_id
                 WHERE h.is_draft = FALSE AND s.project_id IS NOT NULL
                 ORDER BY s.project_id, s.space_name, h.venue_id, h.day_of_week
                """, (org.springframework.jdbc.core.RowCallbackHandler) rs -> hours.computeIfAbsent(rs.getString("project_id"), k -> new ArrayList<>())
                .add(new BusinessHours(rs.getString("venue_id"), rs.getString("space_name"), rs.getInt("day_of_week"),
                        rs.getObject("open_time", LocalTime.class).format(HH_MM), rs.getObject("close_time", LocalTime.class).format(HH_MM))));
        return jdbc.query("""
                SELECT p.id, p.name, p.address, c.intro, c.announcement
                  FROM projects p LEFT JOIN customer_home_contents c ON c.project_id = p.id
                 WHERE p.status = 'active'
                 ORDER BY p.name, p.id
                """, (rs, i) -> new Project(rs.getString("id"), rs.getString("name"), rs.getString("address"), rs.getString("intro"),
                rs.getString("announcement"), hours.getOrDefault(rs.getString("id"), List.of())));
    }

    /** 客人端（匿名可读）：该综合体开放中的游乐项目及尚未结束的可预定场次。 */
    public List<AmusementProject> listAmusementProjects(String projectId) {
        String project = trimToNull(projectId);
        if (project == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "project_id is required");
        }
        Map<String, List<AmusementSession>> sessions = new LinkedHashMap<>();
        jdbc.query("""
                SELECT s.id, s.project_id, s.start_time, s.end_time, s.capacity, s.used_capacity, s.status
                  FROM amusement_sessions s
                 WHERE s.end_time > now() AND s.status IN ('scheduled', 'open')
                   AND s.project_id IN (SELECT ap.id FROM amusement_projects ap
                                          LEFT JOIN merchants m ON m.id = ap.merchant_id LEFT JOIN spaces sp ON sp.id = ap.space_id
                                         WHERE COALESCE(sp.project_id, m.project_id) = :project)
                 ORDER BY s.start_time, s.id
                """, new MapSqlParameterSource("project", project), (org.springframework.jdbc.core.RowCallbackHandler) rs ->
                sessions.computeIfAbsent(rs.getString("project_id"), k -> new ArrayList<>()).add(new AmusementSession(rs.getString("id"),
                        rs.getObject("start_time", OffsetDateTime.class).toInstant(), rs.getObject("end_time", OffsetDateTime.class).toInstant(),
                        rs.getInt("capacity"), rs.getInt("used_capacity"), rs.getString("status"))));
        return jdbc.query("""
                SELECT ap.id, ap.project_name, ap.open_status
                  FROM amusement_projects ap
                  LEFT JOIN merchants m ON m.id = ap.merchant_id LEFT JOIN spaces sp ON sp.id = ap.space_id
                 WHERE COALESCE(sp.project_id, m.project_id) = :project AND ap.open_status = 'open'
                 ORDER BY ap.project_name, ap.id
                """, new MapSqlParameterSource("project", project), (rs, i) -> new AmusementProject(rs.getString("id"),
                rs.getString("project_name"), rs.getString("open_status"), sessions.getOrDefault(rs.getString("id"), List.of())));
    }

    /** 后台：编辑权限＋项目范围在过准入审批前先校验（无权的人不建复核单）。 */
    public void requireManage(String projectId) {
        authorizationService.requirePermission(MANAGE_PERMISSION);
        requireProjectScope(projectId, MANAGE_PERMISSION);
    }

    /** 项目须在入口权限码可触及的范围内（含可跨项目角色勾选的项目），否则 403 CROSS_PROJECT_FORBIDDEN（第十八批 G 段 82b-R4）。 */
    private void requireProjectScope(String projectId, String permission) {
        authorizationService.requireReachableProject(projectId, permission, AuthorizationService.PROJECT_OUT_OF_REACH);
    }

    /** 已发布内容与待审原文。编辑人（编辑权限）与审批人（主管复核审批权限，裁决第 5 条审批前须看到要发布的原文）可读，均限各自权限码可触及的项目。 */
    public HomeContent getHomeContent(String projectId) {
        // 复核：审批码够不着该项目、又持编辑码的，回落按编辑码判（两个码哪个能触及该项目都能读，不新增权限）。
        if (authorizationService.currentActorHasPermission(APPROVE_PERMISSION)
                && (!authorizationService.currentActorHasPermission(MANAGE_PERMISSION)
                        || authorizationService.canReachProject(authorizationService.currentActor(), projectId, APPROVE_PERMISSION))) {
            requireProjectScope(projectId, APPROVE_PERMISSION);
        } else {
            requireManage(projectId);
        }
        HomeContent content = jdbc.query("""
                SELECT p.id AS project_id, c.intro, c.announcement, c.published_by, c.published_at,
                       d.intro AS draft_intro, d.announcement AS draft_announcement, d.submitted_by, d.submitted_at
                  FROM projects p
                  LEFT JOIN customer_home_contents c ON c.project_id = p.id
                  LEFT JOIN customer_home_content_drafts d ON d.project_id = p.id
                 WHERE p.id = :project AND (c.project_id IS NOT NULL OR d.project_id IS NOT NULL)
                """, new MapSqlParameterSource("project", projectId),
                (rs, i) -> new HomeContent(rs.getString("project_id"), rs.getString("intro"), rs.getString("announcement"),
                        rs.getString("published_by"), instant(rs.getTimestamp("published_at")), rs.getString("draft_intro"),
                        rs.getString("draft_announcement"), rs.getString("submitted_by"), instant(rs.getTimestamp("submitted_at")), null, null, null))
                .stream().findFirst().orElse(null);
        if (content == null || content.draftIntro() == null) {
            return content;
        }
        // 第十八批 CW 段第 430 条 430-R1（推出项 §1 第 2、4 处；第十八批裁决 100）：写明提交人与这份待审原文那次送审到了哪一步。
        // 用准入闸同一摘要对上被拦下的那次提交（M724-F16「批准只能被「被拦下的那次提交的同样内容」用掉」）。
        String submittedBy = content.draftSubmittedBy();
        String digest = ActionGateAspect.contentDigestOf(new Object[] {projectId,
                new HomeContentRequest(null, content.draftIntro(), content.draftAnnouncement())});
        Map<String, Object> review = draftReview(projectId, submittedBy, digest);
        return content.withDraft(displayNames.staffNames(List.of(submittedBy)).get(submittedBy), (String) review.get("review_status"),
                (String) review.get("review_comment"));
    }

    /**
     * 同提交人、同内容摘要、尚未放行的复核单（与放行判定 findApprovedUnreleasedSupervisorReview 同一组条件）。同一内容重复送审会有多张：
     * 已批准优先（有已批未放行的就能用掉），其次待审批，再次已驳回，同态取最近裁决或建单的；驳回意见取该单最近一次裁决留痕的意见。查不到为空表。
     */
    private Map<String, Object> draftReview(String projectId, String submittedBy, String digest) {
        return jdbc.queryForList("""
                SELECT r.review_status,
                       CASE WHEN r.review_status = 'rejected' THEN (SELECT e.metadata->>'comment' FROM audit_events e
                             WHERE e.event_name = 'governance.supervisor_review.decided' AND e.business_id = r.review_id
                             ORDER BY e.occurred_at DESC LIMIT 1) END AS review_comment
                  FROM supervisor_review_decisions r
                 WHERE r.action_type = 'customer.home_content.publish' AND r.object_type = 'customer_home_content'
                   AND r.object_id = :project AND r.initiated_by = :submitted_by AND r.blocked_content_digest = :digest
                   AND r.released_at IS NULL
                 ORDER BY CASE r.review_status WHEN 'approved' THEN 0 WHEN 'pending_review' THEN 1 ELSE 2 END, r.evaluated_at DESC
                 LIMIT 1
                """, new MapSqlParameterSource().addValue("project", projectId).addValue("submitted_by", submittedBy).addValue("digest", digest))
                .stream().findFirst().orElse(Map.of());
    }

    /**
     * 提交发布时先存待审原文（裁决第 5 条「运营编辑后走审批」：审批人须看到这次要发布的内容）。独立事务：随后的发布被准入闸拦下送审时原文照样留下；
     * 批准后同一内容再提交才发布并删掉待审原文。失败按发布动作留痕。
     */
    @Transactional
    public void saveDraft(String projectId, HomeContentRequest request) {
        String key = request == null ? null : request.idempotencyKey();
        try {
            requireManage(projectId);
            String intro = request == null ? null : trimToNull(request.intro());
            if (intro == null) {
                throw ApiException.badRequest("VALIDATION_FAILED", "综合体介绍不能为空");
            }
            String announcement = trimToNull(request.announcement()) == null ? "" : request.announcement().trim();
            jdbc.update("""
                    INSERT INTO customer_home_content_drafts (project_id, intro, announcement, submitted_by, submitted_at)
                    VALUES (:project, :intro, :announcement, :actor, now())
                    ON CONFLICT (project_id) DO UPDATE SET intro = EXCLUDED.intro, announcement = EXCLUDED.announcement,
                        submitted_by = EXCLUDED.submitted_by, submitted_at = EXCLUDED.submitted_at
                    """, new MapSqlParameterSource().addValue("project", projectId).addValue("intro", intro)
                    .addValue("announcement", announcement).addValue("actor", authorizationService.currentActor().id()));
        } catch (RuntimeException failure) {
            auditEventService.recordFailure("customer.home_content_publish_failed", MANAGE_PERMISSION, "customer_home_content", projectId,
                    null, key, failure instanceof ApiException api ? api.code() : "INTERNAL_ERROR");
            throw failure;
        }
    }

    private static Instant instant(java.sql.Timestamp value) {
        return value == null ? null : value.toInstant();
    }

    /**
     * 发布（裁决第 5 条「上级审批后发布」）：准入闸首次提交即建复核单并 409 ADMISSION_BLOCKED；审批通过后原样再提交才写入，客人端随即可见。
     */
    @GuardedAction(admissionAction = "customer.home_content.publish", objectType = "customer_home_content", objectIdParam = 0,
            permission = MANAGE_PERMISSION)
    @Transactional
    public HomeContent publishHomeContent(String projectId, HomeContentRequest request) {
        String key = request == null ? null : request.idempotencyKey();
        try {
            String intro = request == null ? null : trimToNull(request.intro());
            if (intro == null) {
                throw ApiException.badRequest("VALIDATION_FAILED", "综合体介绍不能为空");
            }
            String announcement = trimToNull(request.announcement()) == null ? "" : request.announcement().trim();
            return idempotencyService.execute("publishCustomerHomeContent:" + projectId, key, request, () -> {
                String actor = authorizationService.currentActor().id();
                jdbc.update("""
                        INSERT INTO customer_home_contents (project_id, intro, announcement, published_by, published_at)
                        VALUES (:project, :intro, :announcement, :actor, now())
                        ON CONFLICT (project_id) DO UPDATE SET intro = EXCLUDED.intro, announcement = EXCLUDED.announcement,
                            published_by = EXCLUDED.published_by, published_at = EXCLUDED.published_at
                        """, new MapSqlParameterSource().addValue("project", projectId).addValue("intro", intro)
                        .addValue("announcement", announcement).addValue("actor", actor));
                jdbc.update("DELETE FROM customer_home_content_drafts WHERE project_id = :project",
                        new MapSqlParameterSource("project", projectId));
                auditEventService.recordSuccess("customer.home_content_published", MANAGE_PERMISSION, "customer_home_content", projectId,
                        null, key, Map.of("intro_length", intro.length(), "announcement_length", announcement.length()));
                return new HomeContent(projectId, intro, announcement, actor, Instant.now(), null, null, null, null, null, null, null);
            }, HomeContent.class);
        } catch (RuntimeException failure) {
            auditEventService.recordFailure("customer.home_content_publish_failed", MANAGE_PERMISSION, "customer_home_content", projectId,
                    null, key, failure instanceof ApiException api ? api.code() : "INTERNAL_ERROR");
            throw failure;
        }
    }
}
