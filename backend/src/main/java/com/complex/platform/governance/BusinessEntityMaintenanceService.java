package com.complex.platform.governance;

// 文件版本：V0.02

import static com.complex.platform.common.Strings.requireText;
import static com.complex.platform.common.Strings.trimToNull;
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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 775 条：公司（经营主体）改资料、改状态。改资料（PGM:353「管理商户、运营主体、联系人、合作方式和业务范围。」；规矩 14 填理由）直接生效，不改角色与状态。
 * 改状态要批（ENUM:238「暂停与列入黑名单由运营部门决定」；规矩 101）：暂停、黑名单只要运营审核线同意，其余目标状态由申请人直接上级批，最高权限本人提交即生效
 * （规矩 3）；没批的申请人能撤回（规矩 48）。名下还有店在用的公司不能改终止，批准时再核一次。范围闸在幂等之前。
 */
@Service
public class BusinessEntityMaintenanceService {

    static final String MANAGE = "entity.binding.manage";
    static final String VIEW = "entity.binding.view";
    static final String CHANGE_ACTION = "governance.business_entity.status_change";
    static final String OBJECT = "business_entity_status_request";
    private static final String EVENT = "business_entity.status_change.";
    private static final String OPERATION_LINE = "operation_review";
    private static final int SHOP_NAMES = 5;
    /** 当前等谁批：该单审批链上序号最小的待审节点（两种申请都只有一条线）。 */
    private static final String SELECT = """
            SELECT r.*, (SELECT COALESCE(n.forwarded_to, n.approver_id) FROM supervisor_review_nodes n
                          WHERE n.review_id = r.review_id AND n.status = 'pending' AND r.status = 'pending_approval' ORDER BY n.seq LIMIT 1) AS pending_approver_id
              FROM business_entity_status_requests r""";

    /** PUT /api/v1/platform/business-entities/{entity_id} 请求体；四个资料字段整份替换，空＝清空（名称必填）。 */
    public record ProfileRequest(String idempotencyKey, String reason, String entityName, String unifiedSocialCreditCode, String legalRepresentative,
            String bankAccountRef) {
    }

    /** 改状态申请；finalApproverId：改成暂停、黑名单时必填，为运营审核线的审批人；其余不填即直接上级。 */
    public record StatusRequest(String idempotencyKey, String toStatus, String reason, String finalApproverId) {
    }

    /** 改状态申请一行；pendingApprover 只在待审批时有，姓名取员工档案，取不到为空。 */
    public record StatusRequestRow(String id, String businessEntityId, String fromStatus, String toStatus, String reason, String status, String reviewId,
            String requestedBy, Instant requestedAt, String decidedBy, Instant decidedAt, String pendingApproverId, String pendingApproverName) {
    }

    /** 名下在用这家公司的店；shops 只列操作者能触及的综合体里的店名，其余只报家数。 */
    public record ShopsInUse(boolean inUse, String shops) {
    }

    public record LinkedProject(String id, String name) {
    }

    private final JdbcTemplate jdbc;
    private final PlatformRepository platform;
    private final AuthorizationService auth;
    private final IdempotencyService idempotency;
    private final SupervisorReviewService reviews;
    private final AuditEventService audit;
    private final AuditDisplayNames displayNames;

    public BusinessEntityMaintenanceService(JdbcTemplate jdbc, PlatformRepository platform, AuthorizationService auth, IdempotencyService idempotency,
            SupervisorReviewService reviews, AuditEventService audit, AuditDisplayNames displayNames) {
        this.jdbc = jdbc;
        this.platform = platform;
        this.auth = auth;
        this.idempotency = idempotency;
        this.reviews = reviews;
        this.audit = audit;
        this.displayNames = displayNames;
    }

    @Transactional
    public BusinessEntityRecord updateProfile(String entityId, ProfileRequest r) {
        requireReach(entityId, MANAGE);
        return idempotency.execute("updateBusinessEntity:" + entityId, r.idempotencyKey(), r, () -> {
            String reason = requireText(r.reason(), "reason");
            BusinessEntityRecord before = lock(entityId);
            BusinessEntityRecord after = platform.saveBusinessEntity(new BusinessEntityRecord(before.id(), requireText(r.entityName(), "entity_name"),
                    before.entityRole(), trimToNull(r.unifiedSocialCreditCode()), trimToNull(r.legalRepresentative()), trimToNull(r.bankAccountRef()),
                    before.status(), before.createdAt(), Instant.now()));
            // 整份覆盖、没有历史表，原值只有留痕查得到（775-J1「改前改后留痕」）；银行账户只记已改，不记值。
            List<String> changed = new ArrayList<>();
            Map<String, String> old = new LinkedHashMap<>();
            Map<String, String> now = new LinkedHashMap<>();
            for (String[] field : List.of(new String[] {"entity_name", before.entityName(), after.entityName()},
                    new String[] {"unified_social_credit_code", before.unifiedSocialCreditCode(), after.unifiedSocialCreditCode()},
                    new String[] {"legal_representative", before.legalRepresentative(), after.legalRepresentative()})) {
                if (!Objects.equals(field[1], field[2])) {
                    changed.add(field[0]);
                    old.put(field[0], Objects.toString(field[1], ""));
                    now.put(field[0], Objects.toString(field[2], ""));
                }
            }
            if (!Objects.equals(before.bankAccountRef(), after.bankAccountRef())) changed.add("bank_account_ref");
            audit.recordSuccess("business_entity.updated", MANAGE, "business_entity", entityId, null, r.idempotencyKey(),
                    Map.of("changed_fields", changed, "before", old, "after", now, "reason", reason));
            return after;
        }, BusinessEntityRecord.class);
    }

    @Transactional
    public StatusRequestRow requestStatus(String entityId, StatusRequest r) {
        requireReach(entityId, MANAGE);
        return idempotency.execute("requestBusinessEntityStatus:" + entityId, r.idempotencyKey(), r, () -> submit(entityId, r), StatusRequestRow.class);
    }

    private StatusRequestRow submit(String entityId, StatusRequest r) {
        String to = requireText(r.toStatus(), "to_status");
        String toName = MerchantOperationEntityGate.STATUS_NAMES.get(to);
        String reason = requireText(r.reason(), "reason");
        BusinessEntityRecord entity = lock(entityId);
        if (toName == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "状态必须为 待准入/正常/暂停/终止/黑名单 之一");
        }
        if (to.equals(entity.status())) {
            throw ApiException.badRequest("VALIDATION_FAILED", "公司「" + entity.entityName() + "」现在就是" + toName);
        }
        if (reason.length() > 500) {
            throw ApiException.badRequest("VALIDATION_FAILED", "理由不能超过 500 字");
        }
        if (jdbc.queryForObject("SELECT count(*) FROM business_entity_status_requests WHERE business_entity_id=? AND status='pending_approval'",
                Integer.class, entityId) > 0) {
            throw ApiException.conflict("BUSINESS_ENTITY_STATUS_REQUEST_PENDING", "公司「" + entity.entityName() + "」已有待审批的改状态申请");
        }
        requireNotInUse(entity, to);
        String id = "besr_" + UUID.randomUUID();
        AccessActor actor = auth.currentActor();
        if (auth.isMasterAuthority(actor)) {
            jdbc.update("""
                    INSERT INTO business_entity_status_requests(id, business_entity_id, from_status, to_status, reason, status, requested_by, decided_by, decided_at)
                    VALUES (?,?,?,?,?,'approved',?,?,now())""", id, entityId, entity.status(), to, reason, actor.id(), actor.id());
            changeStatus(entityId, to);
            audit.recordSuccess(EVENT + "approved", MANAGE, OBJECT, id, null, r.idempotencyKey(), Map.of("business_entity_id", entityId,
                    "from_status", entity.status(), "to_status", to, "reason", reason, "master_self_initiated", true));
            return find(id);
        }
        boolean operationOnly = "suspended".equals(to) || "blacklisted".equals(to);
        String approver = trimToNull(r.finalApproverId());
        if (operationOnly && (approver == null || approver.equals(actor.id()))) {
            throw ApiException.badRequest("APPROVAL_LINE_FINAL_APPROVER_REQUIRED", "改成" + toName + "须由运营部门同意，请选本人以外的运营审核线审批人");
        }
        // 起点人空着时，这条线只剩申请人自己指定的那一个人，保证不了是运营部门在批（规矩 101、PGM:528）。
        if (operationOnly && jdbc.queryForObject("SELECT count(*) FROM approval_lines WHERE line_code=? AND status='active' AND btrim(entry_user_id)<>''",
                Integer.class, OPERATION_LINE) == 0) {
            throw ApiException.conflict("APPROVAL_LINE_NOT_CONFIGURED", "运营审核线还没配起点人，请平台管理员先在组织层级与审批线页配置");
        }
        var review = reviews.evaluate(new SupervisorReviewEvaluateRequest(r.idempotencyKey() + ":review", reason, List.of(),
                operationOnly ? SupervisorReviewService.BUSINESS_ENTITY_SUSPEND_ACTION : CHANGE_ACTION, OBJECT, id, null,
                "公司「" + entity.entityName() + "」由" + MerchantOperationEntityGate.STATUS_NAMES.get(entity.status()) + "改为" + toName + "；理由：" + reason,
                operationOnly ? null : approver,
                operationOnly ? List.of(new SupervisorReviewEvaluateRequest.ParallelLine(OPERATION_LINE, approver)) : List.of()));
        jdbc.update("""
                INSERT INTO business_entity_status_requests(id, business_entity_id, from_status, to_status, reason, status, requested_by, review_id)
                VALUES (?,?,?,?,?,'pending_approval',?,?)""", id, entityId, entity.status(), to, reason, actor.id(), review.reviewId());
        audit.recordSuccess(EVENT + "requested", MANAGE, OBJECT, id, null, r.idempotencyKey(), Map.of("business_entity_id", entityId,
                "from_status", entity.status(), "to_status", to, "reason", reason, "review_id", review.reviewId()));
        return find(id);
    }

    /** 审批结论回写：批准即改状态（终止再核一次名下有没有店在用），驳回只记结论、可重新申请。 */
    @EventListener
    @Transactional
    public void decided(SupervisorReviewDecisionRecord d) {
        if (!OBJECT.equals(d.objectType()) || !List.of("approved", "rejected").contains(d.reviewStatus())) {
            return;
        }
        var rows = jdbc.query("SELECT r.*, NULL AS pending_approver_id FROM business_entity_status_requests r"
                + " WHERE r.review_id=? AND r.status='pending_approval' FOR UPDATE", this::map, d.reviewId());
        if (rows.isEmpty()) {
            return;
        }
        StatusRequestRow row = rows.getFirst();
        if ("approved".equals(d.reviewStatus())) {
            requireNotInUse(lock(row.businessEntityId()), row.toStatus());
            changeStatus(row.businessEntityId(), row.toStatus());
        }
        String reviewer = auth.currentActor().id();
        jdbc.update("UPDATE business_entity_status_requests SET status=?, decided_by=?, decided_at=now() WHERE id=?", d.reviewStatus(), reviewer, row.id());
        audit.recordSuccess(EVENT + d.reviewStatus(), MANAGE, OBJECT, row.id(), null, null, Map.of("business_entity_id", row.businessEntityId(),
                "from_status", row.fromStatus(), "to_status", row.toStatus(), "review_id", d.reviewId(), "decided_by", reviewer));
    }

    /** 申请人本人或最高权限撤回待审批的申请，复核单一并撤掉（锁序复核单→申请行，同 {@link #decided}）；公司状态不动。 */
    @Transactional
    public StatusRequestRow withdraw(String requestId) {
        StatusRequestRow row = jdbc.query(SELECT + " WHERE r.id=?", this::map, requestId).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("BUSINESS_ENTITY_STATUS_REQUEST_NOT_FOUND", "改状态申请不存在"));
        requireReach(row.businessEntityId(), MANAGE);
        AccessActor actor = auth.currentActor();
        if (!row.requestedBy().equals(actor.id()) && !auth.isMasterAuthority(actor)) {
            throw ApiException.forbidden("BUSINESS_ENTITY_STATUS_REQUEST_NOT_REQUESTER", "只有申请人本人或最高权限能撤回这条申请");
        }
        if ("pending_approval".equals(row.status())) {
            reviews.cancelPendingReview(row.reviewId(), actor.id(), "公司改状态申请已撤回", true);
        }
        if (jdbc.update("UPDATE business_entity_status_requests SET status='withdrawn' WHERE id=? AND status='pending_approval'", row.id()) == 0) {
            throw ApiException.conflict("BUSINESS_ENTITY_STATUS_REQUEST_NOT_WITHDRAWABLE", "只有待审批的申请可以撤回");
        }
        audit.recordSuccess(EVENT + "withdrawn", MANAGE, OBJECT, row.id(), null, null,
                Map.of("business_entity_id", row.businessEntityId(), "review_id", row.reviewId()));
        return find(row.id());
    }

    /** 本人能触及的公司的改状态申请，新的在前。 */
    public PageResponse<StatusRequestRow> list(int page, int size) {
        var reach = auth.projectReach(auth.currentActor(), VIEW);
        List<StatusRequestRow> rows = jdbc.query(SELECT + " ORDER BY r.requested_at DESC, r.id", this::map).stream()
                .filter(row -> reach.platformAdmin() || reach.organizationIds().stream().anyMatch(p -> platform.businessEntityInProject(row.businessEntityId(), p)))
                .toList();
        audit.recordSuccess("business_entity.viewed", VIEW, OBJECT, "all", null, null, Map.of("count", rows.size()));
        PageResponse<StatusRequestRow> found = PageResponse.of(rows, page, size);
        return new PageResponse<>(withNames(found.items()), found.page(), found.pageSize(), found.total());
    }

    /** 名下在用这家公司的店，改状态弹窗用。 */
    public ShopsInUse shopsInUse(String entityId) {
        requireReach(entityId, VIEW);
        return shops(entityId, VIEW);
    }

    /** 第 1058 条 1058-R4（BSM「哪家公司管哪个综合体」）：这家公司已关联的综合体，只列操作者够得着的（PGM:659 按项目隔离）。 */
    public List<LinkedProject> linkedProjects(String entityId) {
        requireReach(entityId, VIEW);
        var reach = auth.projectReach(auth.currentActor(), VIEW);
        return jdbc.query("SELECT p.id, p.name FROM business_entity_projects ep JOIN projects p ON p.id = ep.project_id"
                        + " WHERE ep.business_entity_id = ? ORDER BY p.name, p.id",
                (row, n) -> new LinkedProject(row.getString("id"), row.getString("name")), entityId).stream()
                .filter(one -> reach.covers(one.id())).toList();
    }

    private void requireNotInUse(BusinessEntityRecord entity, String to) {
        if (!"terminated".equals(to)) {
            return;
        }
        ShopsInUse shops = shops(entity.id(), MANAGE);
        if (shops.inUse()) {
            throw ApiException.conflict("BUSINESS_ENTITY_IN_USE", "公司「" + entity.entityName() + "」名下还有在营的店，不能终止：" + shops.shops());
        }
    }

    /** 未存档、未删除、未终止，且运营、合同、结算主体任一是这家公司的店（待生效的绑定也算）。店名只列触及范围内的，最多 5 家（PGM:659 按项目隔离）。 */
    private ShopsInUse shops(String entityId, String code) {
        var reach = auth.projectReach(auth.currentActor(), code);
        List<String> names = new ArrayList<>();
        int elsewhere = 0;
        for (Map<String, Object> shop : jdbc.queryForList("""
                SELECT m.id, m.merchant_name FROM merchants m
                 WHERE m.archived_at IS NULL AND m.delete_status IS DISTINCT FROM 'approved' AND m.status <> 'terminated'
                   AND (? IN (m.business_entity_id, m.contract_entity_id, m.settlement_entity_id)
                        OR EXISTS (SELECT 1 FROM business_entity_bindings b WHERE b.merchant_id = m.id AND b.status = 'inactive' AND b.effective_to IS NULL
                                      AND ? IN (b.operation_entity_id, b.contract_entity_id, b.settlement_entity_id)))
                 ORDER BY m.merchant_name, m.id""", entityId, entityId)) {
            if (platform.listMerchantOperatingProjectIds((String) shop.get("id")).stream().anyMatch(reach::covers)) {
                names.add((String) shop.get("merchant_name"));
            } else {
                elsewhere++;
            }
        }
        String listed = names.stream().limit(SHOP_NAMES).collect(Collectors.joining("、"))
                + (names.size() > SHOP_NAMES ? "等 " + names.size() + " 家" : "");
        return new ShopsInUse(!names.isEmpty() || elsewhere > 0, Stream.of(listed, elsewhere == 0 ? "" : "另有 " + elsewhere + " 家在其他综合体")
                .filter(part -> !part.isEmpty()).collect(Collectors.joining("；")));
    }

    private void changeStatus(String entityId, String to) {
        jdbc.update("UPDATE business_entities SET status=?, updated_at=now() WHERE id=?", to, entityId);
    }

    private BusinessEntityRecord lock(String entityId) {
        jdbc.queryForList("SELECT id FROM business_entities WHERE id=? FOR UPDATE", String.class, entityId);
        return platform.findBusinessEntityById(entityId).orElseThrow(() -> ApiException.notFound("BUSINESS_ENTITY_NOT_FOUND", "主体不存在"));
    }

    /** 平台管理员、最高权限不限；其余须公司关联了本人该权限码可触及的任一综合体。 */
    private void requireReach(String entityId, String code) {
        if (!platform.businessEntityExists(entityId)) {
            throw ApiException.notFound("BUSINESS_ENTITY_NOT_FOUND", "主体不存在");
        }
        var reach = auth.projectReach(auth.currentActor(), code);
        if (!reach.platformAdmin() && reach.organizationIds().stream().noneMatch(p -> platform.businessEntityInProject(entityId, p))) {
            throw ApiException.forbidden("PROJECT_SCOPE_MISMATCH", "该公司没有关联本人可管理的综合体");
        }
    }

    private StatusRequestRow find(String id) {
        return withNames(jdbc.query(SELECT + " WHERE r.id=?", this::map, id)).getFirst();
    }

    private List<StatusRequestRow> withNames(List<StatusRequestRow> rows) {
        Map<String, String> names = displayNames.staffNames(rows.stream().map(StatusRequestRow::pendingApproverId).filter(Objects::nonNull).toList());
        return rows.stream().map(r -> new StatusRequestRow(r.id(), r.businessEntityId(), r.fromStatus(), r.toStatus(), r.reason(), r.status(), r.reviewId(),
                r.requestedBy(), r.requestedAt(), r.decidedBy(), r.decidedAt(), r.pendingApproverId(), names.get(r.pendingApproverId()))).toList();
    }

    private StatusRequestRow map(ResultSet rs, int n) throws SQLException {
        return new StatusRequestRow(rs.getString("id"), rs.getString("business_entity_id"), rs.getString("from_status"), rs.getString("to_status"),
                rs.getString("reason"), rs.getString("status"), rs.getString("review_id"), rs.getString("requested_by"), nullableInstant(rs, "requested_at"),
                rs.getString("decided_by"), nullableInstant(rs, "decided_at"), rs.getString("pending_approver_id"), null);
    }
}
