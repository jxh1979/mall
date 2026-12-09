package com.complex.platform.amusement;

// 文件版本：V0.02

import static com.complex.platform.common.Strings.requireText;
import static com.complex.platform.common.jdbc.JdbcTimestamps.nullableInstant;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditDisplayNames;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.governance.review.SupervisorReviewDecisionRecord;
import com.complex.platform.governance.review.SupervisorReviewEvaluateRequest;
import com.complex.platform.governance.review.SupervisorReviewService;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DA 段第 435 条（第十八批裁决 99②「能改，须审批」：只有游乐公司一侧能办，填理由，经提交人的直接上级批准后生效（最高权限本人直接生效）；
 * 只管改了以后新发生的核销和结算，之前的不动；原引用的内部结算价清掉，要按新商户重新引用）：游乐项目建后改正所属游乐商户。
 * 申请进主管复核（策略 one_level_up，链上只有直接上级一个节点），批准才改项目所属商户并清掉原引用的内部结算价目录条目（指定本项目、提供方为原商户的
 * 游乐权益模板一并改为新商户），驳回只结案、可重提；
 * 最高权限本人提交即生效、不建复核单（只免审批，校验照过）。同一项目同时只能有一张待批申请。范围闸在幂等之前：项目所在综合体须在本人该权限码可触及的范围内。
 */
@Service
public class AmusementProjectMerchantChangeService {

    static final String ACTION = "amusement.project.merchant_change";
    static final String OBJECT = "amusement_project_merchant_change_request";
    static final String MANAGE = "amusement.session.manage";
    static final String VIEW = "amusement.session.view";
    private static final String EVENT = "amusement.project.merchant_change.";
    private static final String SELECT = "SELECT * FROM amusement_project_merchant_change_requests";

    /** POST /api/v1/amusement/projects/{id}/merchant-change-requests 请求体（蛇形键 idempotency_key、merchant_id、reason）。 */
    public record Request(String idempotencyKey, String merchantId, String reason) {
    }

    /** 改正所属商户申请一行：原、新所属商户，理由，申请人（列表带员工档案姓名，取不到为空）与时间，复核单与结论（审批人、时间）。 */
    public record MerchantChangeRow(String id, String amusementProjectId, String projectId, String fromMerchantId, String toMerchantId, String reason,
            String status, String requestedBy, String requestedByName, Instant requestedAt, String reviewId, String decidedBy, Instant decidedAt) {

        MerchantChangeRow withRequestedByName(String name) {
            return new MerchantChangeRow(id, amusementProjectId, projectId, fromMerchantId, toMerchantId, reason, status, requestedBy, name, requestedAt,
                    reviewId, decidedBy, decidedAt);
        }
    }

    private final JdbcTemplate jdbc;
    private final AmusementRepository repository;
    private final AmusementBusinessDayService businessDays;
    private final AmusementProjectMerchantService merchants;
    private final AuthorizationService auth;
    private final IdempotencyService idempotency;
    private final SupervisorReviewService reviews;
    private final AuditEventService audit;
    private final AuditDisplayNames displayNames;

    public AmusementProjectMerchantChangeService(JdbcTemplate jdbc, AmusementRepository repository, AmusementBusinessDayService businessDays,
            AmusementProjectMerchantService merchants, AuthorizationService auth, IdempotencyService idempotency, SupervisorReviewService reviews,
            AuditEventService audit, AuditDisplayNames displayNames) {
        this.jdbc = jdbc;
        this.repository = repository;
        this.businessDays = businessDays;
        this.merchants = merchants;
        this.auth = auth;
        this.idempotency = idempotency;
        this.reviews = reviews;
        this.audit = audit;
        this.displayNames = displayNames;
    }

    /** 申请改正所属商户：新所属游乐商户与理由必填；新商户须为游乐业态；已有待批申请 409。 */
    @Transactional
    public MerchantChangeRow request(String projectId, Request body) {
        String key = body == null ? null : body.idempotencyKey();
        try {
            AmusementProjectRecord project = requireProject(projectId);
            // 范围闸在幂等之前（同一幂等键重放也要再过）
            String complex = requireReach(project.id(), MANAGE);
            return idempotency.execute("requestAmusementProjectMerchantChange:" + project.id(), key, body,
                    () -> submit(project, complex, body, key), MerchantChangeRow.class);
        } catch (RuntimeException error) {
            audit.recordFailure(EVENT + "request_failed", MANAGE, OBJECT, "new", null, key,
                    error instanceof ApiException api ? api.code() : error.getClass().getSimpleName());
            throw error;
        }
    }

    private MerchantChangeRow submit(AmusementProjectRecord project, String complex, Request body, String key) {
        String to = requireText(body.merchantId(), "merchant_id");
        String reason = requireText(body.reason(), "reason");
        if (reason.length() > 500) {
            throw ApiException.badRequest("VALIDATION_FAILED", "reason 不能超过 500 字");
        }
        merchants.requireAmusementMerchant(to);
        if (!jdbc.queryForList("SELECT id FROM amusement_project_merchant_change_requests WHERE amusement_project_id=? AND status='pending_approval'",
                String.class, project.id()).isEmpty()) {
            throw ApiException.conflict("AMUSEMENT_PROJECT_MERCHANT_CHANGE_PENDING", "该游乐项目已有待审批的改正所属商户申请");
        }
        String id = "apmc_" + UUID.randomUUID();
        String actor = auth.currentActor().id();
        if (auth.isMasterAuthority(auth.currentActor())) {
            // 规矩 3：最高权限本人提交即生效，不进审批。
            jdbc.update("""
                    INSERT INTO amusement_project_merchant_change_requests(id, amusement_project_id, project_id, from_merchant_id, to_merchant_id,
                            reason, status, requested_by, decided_by, decided_at) VALUES (?,?,?,?,?,?,'approved',?,?,now())
                    """, id, project.id(), complex, project.merchantId(), to, reason, actor, actor);
            Map<String, Object> metadata = takeEffect(project.id(), to);
            metadata.putAll(Map.of("amusement_project_id", project.id(), "to_merchant_id", to, "reason", reason, "master_self_initiated", true));
            audit.recordSuccess(EVENT + "approved", MANAGE, OBJECT, id, null, key, metadata);
            return find(id);
        }
        var decision = reviews.evaluate(new SupervisorReviewEvaluateRequest(key + ":review", reason, List.of(), ACTION, OBJECT, id, null,
                summary(project, to, reason), null, List.of()));
        jdbc.update("""
                INSERT INTO amusement_project_merchant_change_requests(id, amusement_project_id, project_id, from_merchant_id, to_merchant_id,
                        reason, status, requested_by, review_id) VALUES (?,?,?,?,?,?,'pending_approval',?,?)
                """, id, project.id(), complex, project.merchantId(), to, reason, actor, decision.reviewId());
        audit.recordSuccess(EVENT + "requested", MANAGE, OBJECT, id, null, key,
                Map.of("amusement_project_id", project.id(), "to_merchant_id", to, "review_id", decision.reviewId(), "reason", reason));
        return find(id);
    }

    /** 审批结论回写：批准即生效并记审批人与时间；驳回只记结论，可重新申请。 */
    @EventListener
    @Transactional
    public void decided(SupervisorReviewDecisionRecord d) {
        if (!ACTION.equals(d.actionType()) || !OBJECT.equals(d.objectType())
                || !List.of("approved", "rejected").contains(d.reviewStatus())) {
            return;
        }
        var rows = jdbc.queryForList("""
                SELECT id, amusement_project_id, to_merchant_id FROM amusement_project_merchant_change_requests
                 WHERE review_id=? AND status='pending_approval' FOR UPDATE""", d.reviewId());
        if (rows.isEmpty()) {
            return;
        }
        String id = (String) rows.getFirst().get("id");
        String project = (String) rows.getFirst().get("amusement_project_id");
        String to = (String) rows.getFirst().get("to_merchant_id");
        Map<String, Object> metadata = "approved".equals(d.reviewStatus()) ? takeEffect(project, to) : new HashMap<>();
        String reviewer = auth.currentActor().id();
        jdbc.update("UPDATE amusement_project_merchant_change_requests SET status=?, decided_by=?, decided_at=now() WHERE id=?",
                d.reviewStatus(), reviewer, id);
        metadata.putAll(Map.of("review_id", d.reviewId(), "amusement_project_id", project, "to_merchant_id", to, "decided_by", reviewer));
        audit.recordSuccess(EVENT + d.reviewStatus(), MANAGE, OBJECT, id, null, null, metadata);
    }

    /**
     * 第十八批 DJ 段第 597 条 597-R1（第十八批裁决 104 第 3 题、规矩 48「没批的能撤回：申请人自己撤回，审批人那边的单子一并撤掉」；控制席判定改动 1
     * 规矩 3 最高权限「可以做所有操作」）：申请人本人或最高权限撤回待审批的申请，复核单一并撤掉记已撤回（改动 2；锁序复核单→申请行，同审批回写 decided；
     * 不发定案事件）。撤回不是审批，不记审批人与审批时间（改动 4）；项目所属商户与内部结算价引用都不动。范围闸最先；已批准、已驳回、已撤回的 409。
     */
    @Transactional
    public MerchantChangeRow withdraw(String projectId, String requestId) {
        try {
            AmusementProjectRecord project = requireProject(projectId);
            requireReach(project.id(), MANAGE);
            MerchantChangeRow row = jdbc.query(SELECT + " WHERE id=? AND amusement_project_id=?", this::map, requestId, project.id()).stream()
                    .findFirst().orElseThrow(() -> ApiException.notFound("AMUSEMENT_PROJECT_MERCHANT_CHANGE_NOT_FOUND", "改正所属商户申请不存在"));
            AccessActor actor = auth.currentActor();
            if (!row.requestedBy().equals(actor.id()) && !auth.isMasterAuthority(actor)) {
                throw ApiException.forbidden("AMUSEMENT_PROJECT_MERCHANT_CHANGE_NOT_REQUESTER", "只有申请人本人或最高权限能撤回这条申请");
            }
            if ("pending_approval".equals(row.status())) {
                reviews.cancelPendingReview(row.reviewId(), actor.id(), "改正所属商户申请已撤回", true);
            }
            if (jdbc.update("UPDATE amusement_project_merchant_change_requests SET status='withdrawn' WHERE id=? AND status='pending_approval'",
                    row.id()) == 0) {
                throw ApiException.conflict("AMUSEMENT_PROJECT_MERCHANT_CHANGE_NOT_WITHDRAWABLE", "只有待审批的申请可以撤回");
            }
            audit.recordSuccess(EVENT + "withdrawn", MANAGE, OBJECT, row.id(), null, null,
                    Map.of("amusement_project_id", project.id(), "review_id", row.reviewId()));
            return find(row.id());
        } catch (RuntimeException error) {
            audit.recordFailure(EVENT + "withdraw_failed", MANAGE, OBJECT, String.valueOf(requestId), null, null,
                    error instanceof ApiException api ? api.code() : error.getClass().getSimpleName());
            throw error;
        }
    }

    /** 该游乐项目的改正所属商户申请（新的在前），每行带申请人员工档案姓名（已-15「改成人名」，取法同审计导出操作人列），取不到为空。 */
    public PageResponse<MerchantChangeRow> list(String projectId) {
        try {
            AmusementProjectRecord project = requireProject(projectId);
            requireReach(project.id(), VIEW);
            List<MerchantChangeRow> rows = jdbc.query(SELECT + " WHERE amusement_project_id=? ORDER BY requested_at DESC, id", this::map, project.id());
            Map<String, String> names = displayNames.staffNames(rows.stream().map(MerchantChangeRow::requestedBy).toList());
            rows = rows.stream().map(row -> row.withRequestedByName(names.get(row.requestedBy()))).toList();
            audit.recordSuccess("amusement.session.viewed", VIEW, "amusement_project", project.id(), null, null, Map.of("count", rows.size()));
            return PageResponse.of(rows, 1, rows.size());
        } catch (RuntimeException error) {
            audit.recordFailure("amusement.session.view_failed", VIEW, "amusement_project", String.valueOf(projectId), null, null,
                    error instanceof ApiException api ? api.code() : error.getClass().getSimpleName());
            throw error;
        }
    }

    /**
     * 生效（批准与最高权限本人提交共用）：项目所属商户改为新商户，原引用的内部结算价目录条目清掉、须按新商户重新引用（第十八批裁决 99②）；
     * 指定本项目、提供方为原商户的游乐权益模板一并改为新商户、模板上的目录条目清掉（规矩 39「挂在旧归属上的引用（如内部结算价）清掉、按新归属重配」），
     * 已售出的权益不动（规矩 39「只对生效之后新发生的业务有效」）。项目开放状态不动。返回留痕元数据（清掉的条目、被改模板与其原条目）。
     */
    private Map<String, Object> takeEffect(String projectId, String to) {
        Map<String, Object> before = jdbc.queryForList("SELECT merchant_id, catalog_item_code FROM amusement_projects WHERE id=? FOR UPDATE", projectId)
                .stream().findFirst().orElse(Map.of());
        jdbc.update("UPDATE amusement_projects SET merchant_id=?, catalog_item_code=NULL, updated_at=now() WHERE id=?", to, projectId);
        // o 是同一行改前的值，用来记清掉的原条目。
        List<Map<String, Object>> templates = jdbc.queryForList("""
                UPDATE entitlement_templates t SET merchant_id=?, catalog_item_code=NULL, updated_at=now() FROM entitlement_templates o
                 WHERE o.id=t.id AND t.amusement_project_id=? AND t.merchant_id=? AND lower(t.entitlement_type) LIKE 'amusement%'
                RETURNING t.id AS entitlement_template_id, o.catalog_item_code AS cleared_catalog_item_code""", to, projectId, before.get("merchant_id"));
        Map<String, Object> metadata = new HashMap<>();
        if (before.get("catalog_item_code") != null) {
            metadata.put("cleared_catalog_item_code", before.get("catalog_item_code"));
        }
        if (!templates.isEmpty()) {
            metadata.put("moved_entitlement_templates", templates);
        }
        return metadata;
    }

    private AmusementProjectRecord requireProject(String projectId) {
        return repository.findProjectById(requireText(projectId, "project_id"))
                .orElseThrow(() -> ApiException.notFound("PROJECT_NOT_FOUND", "游乐项目不存在或已被删除"));
    }

    /** 项目所在综合体（没有唯一综合体的由 complexId 报 409）须在本人该权限码可触及的范围内；平台管理员、最高权限覆盖全部。 */
    private String requireReach(String projectId, String code) {
        String complex = businessDays.complexId(projectId);
        if (!auth.projectReach(auth.currentActor(), code).covers(complex)) {
            throw ApiException.forbidden("PROJECT_SCOPE_MISMATCH", "该游乐项目不在本权限可触及的项目范围内");
        }
        return complex;
    }

    /** 复核摘要：项目、原商户→新商户、将清掉的内部结算价条目、理由。 */
    private String summary(AmusementProjectRecord project, String to, String reason) {
        String item = project.catalogItemCode();
        return project.projectName() + "：" + merchantName(project.merchantId()) + " → " + merchantName(to) + "；"
                + (item == null ? "原未引用内部结算价" : "批准后原引用的内部结算价条目 " + item + " 清掉，须按新商户重新引用") + "；" + reason;
    }

    private String merchantName(String id) {
        return id == null ? "-"
                : jdbc.queryForList("SELECT merchant_name FROM merchants WHERE id=?", String.class, id).stream().findFirst().orElse(id);
    }

    private MerchantChangeRow find(String id) {
        return jdbc.query(SELECT + " WHERE id=?", this::map, id).getFirst();
    }

    private MerchantChangeRow map(ResultSet rs, int n) throws SQLException {
        return new MerchantChangeRow(rs.getString("id"), rs.getString("amusement_project_id"), rs.getString("project_id"), rs.getString("from_merchant_id"),
                rs.getString("to_merchant_id"), rs.getString("reason"), rs.getString("status"), rs.getString("requested_by"), null,
                nullableInstant(rs, "requested_at"), rs.getString("review_id"), rs.getString("decided_by"), nullableInstant(rs, "decided_at"));
    }
}
