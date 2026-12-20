package com.complex.platform.ops;

// 文件版本：V0.03

import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.staff.StaffService;
import com.complex.platform.bar.BarPosCatalogService;
import com.complex.platform.bar.BarService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.facility.FacilityEquipmentService;
import com.complex.platform.governance.PlatformService;
import com.complex.platform.governance.dto.MerchantArchiveRequest;
import com.complex.platform.governance.review.SupervisorReviewDecisionRecord;
import com.complex.platform.governance.review.SupervisorReviewEvaluateRequest;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.merchantservice.MerchantServiceService;
import com.complex.platform.ticketing.TicketCatalogArchiveRequest;
import com.complex.platform.ticketing.TicketTypeWriteScope;
import com.complex.platform.ticketing.TicketingRepository;
import com.complex.platform.ticketing.TicketingService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 CY 段第 454 条 454-R2（BSM:569「逐条存档属日常操作，不用审批；但一次性存档超过后台配置条数的，或整店、整类存档的，须经审批后执行」；
 * BSM:571「所有存档与删除的数据都按分类（票种、商品、商户、员工、设备、工单、预订等）分门别类归拢」；BSM:576、BSM:577「超过配置条数、整店或整类存档
 * 依前述例外审批。……持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」；PGM:528「发起单据时只需指定该事项的最终审批人，系统按组织层级
 * 自动补全从发起人到该最终审批人之间的全部直接上级节点，逐级审批」；决策台账 DEC-R3B-2026-08-04-35）：批量存档申请。
 * 只选 1 条按逐条直接执行（不判整店整类）；最高权限本人直接执行（不判条数、整店整类与综合体）；其余所选里取得到综合体的须同一综合体（含取不到的，
 * 整笔按未配置），不超本综合体条数上限（BatchArchiveLimitService，未配置按 1 条）且非整店、非整类的直接执行，否则走统一审批（发起人可指定最终审批人，
 * 未指定到直接上级），对象不动，批准后由申请人执行（审批人未必持该分类存档权限，同超限转台 BarTransferLimitApprovalService）；待审批的由申请人本人撤回，
 * 复核单一并撤掉（第十八批裁决 104 ③）。逐条存档照各分类既有服务办理，各服务的权限与范围闸照走；票种、票价规则另在提交时（幂等之前）与执行时逐条过
 * TicketTypeWriteScope（第 354 条）。票种按所属综合体（恰属一个才算），票价规则按所属票种。
 * 整店＝该类有店列、所选同店且条数等于该店该类未存档条数；整类＝条数等于该综合体该类未存档条数（票种、票价规则只计只属该综合体的），或（酒吧商品）
 * 所选同一商品分类且条数等于该分类未存档条数（第十八批裁决 104 ②）。
 */
@Service
public class BatchArchiveService {

    static final String ACTION = "data.batch_archive";
    static final String OBJECT = "archive_batch_request";
    private static final String BAR_PROJECT = "(SELECT m.project_id FROM merchants m WHERE m.id = t.bar_id)";
    // 票价规则名称：票种名 · 价格档，叫法同 TicketingPoliciesPage.VARIANT_LABELS（ArchivedContentPage 票价规则名称），加价格档要两边一起改。
    private static final String PRICE_RULE_NAME = "(SELECT tt.ticket_name FROM ticket_types tt WHERE tt.id = t.ticket_type_id) || ' · ' ||"
            + " CASE t.variant_type WHEN 'member' THEN '会员价' WHEN 'new_customer' THEN '新人票' WHEN 'student' THEN '学生票' WHEN 'group' THEN '多人票'"
            + " WHEN 'channel' THEN '渠道价' ELSE t.variant_type END";
    // 卡座预订名称：桌台 · 到店时间（北京时间）· 人数，同 ArchivedContentPage loadBarReservations。
    private static final String RESERVATION_NAME = "(SELECT bt.table_code FROM bar_tables bt WHERE bt.id = t.table_id) || ' · ' ||"
            + " to_char(t.reserved_at AT TIME ZONE 'Asia/Shanghai', 'YYYY\"年\"FMMM\"月\"FMDD\"日\" HH24:MI') || ' · ' || t.guest_count || ' 人'";
    // J454-28（规矩 19）：已驳回时的驳回意见（同 CustomerShowcaseService.draftReview）。
    private static final String COLUMNS = "id, project_id, kind, item_ids::text AS item_ids, item_count, limit_count, whole_store_id, whole_kind,"
            + " summary, reason, requested_by, review_id, status, decided_at, executed_at, created_at,"
            + " CASE WHEN r.status = 'rejected' THEN (SELECT e.metadata->>'comment' FROM audit_events e"
            + " WHERE e.event_name = 'governance.supervisor_review.decided' AND e.business_id = r.review_id ORDER BY e.occurred_at DESC LIMIT 1)"
            + " END AS reject_comment";

    @FunctionalInterface
    interface Archiver {
        void archive(String id, String idempotencyKey, String reason);
    }

    /**
     * 一类可批量存档的对象：中文名、表、店列（无店列为空）、取综合体的 SQL（表别名 t）、存档权限码（与该类存档接口、已存档内容页恢复同码）、逐条存档；
     * 商品分类列（只有酒吧商品）、所属票种的 SQL（只有票种、票价规则，综合体按票种取）、对象名称的 SQL、写到人的账号列（只有员工档案）。
     */
    record Kind(String label, String table, String storeColumn, String projectSql, String permission, Archiver archiver, String categoryColumn,
            String ticketTypeSql, String nameSql, String accountColumn) {
    }

    private record ArchiveTarget(String id, boolean archived, String storeId, String projectId, String categoryId, String ticketTypeId, String name,
            String account, String storeName) {
    }

    private final Map<String, Kind> kinds;
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;
    private final AuthorizationService auth;
    private final AuditEventService audit;
    private final IdempotencyService idempotency;
    private final SupervisorReviewService reviews;
    private final BatchArchiveLimitService limits;
    private final TicketingRepository ticketingRepository;
    private final TicketTypeWriteScope writeScope;
    private final PiiCipher piiCipher;

    public BatchArchiveService(NamedParameterJdbcTemplate jdbc, ObjectMapper json, AuthorizationService auth, AuditEventService audit,
            IdempotencyService idempotency, SupervisorReviewService reviews, BatchArchiveLimitService limits, PlatformService platform,
            TicketingService ticketing, BarPosCatalogService barCatalog, BarService bar, StaffService staff, FacilityEquipmentService equipment,
            MerchantServiceService merchantService, TicketingRepository ticketingRepository, TicketTypeWriteScope writeScope, PiiCipher piiCipher) {
        this.jdbc = jdbc;
        this.json = json;
        this.auth = auth;
        this.audit = audit;
        this.idempotency = idempotency;
        this.reviews = reviews;
        this.limits = limits;
        this.ticketingRepository = ticketingRepository;
        this.writeScope = writeScope;
        this.piiCipher = piiCipher;
        // BSM:567、577 点名的十类（BSM:571 存档归拢的分类）；其余分类只能逐条存档。
        this.kinds = Map.of(
                "merchant", new Kind("商户档案", "merchants", null, "t.project_id", "merchant.profile.manage",
                        (id, key, reason) -> platform.archiveMerchant(id, new MerchantArchiveRequest(key, reason)), null, null, "t.merchant_name", null),
                "ticket_type", new Kind("票种", "ticket_types", null, "NULL", "ticket.product.manage",
                        (id, key, reason) -> ticketing.archiveTicketType(id, new TicketCatalogArchiveRequest(key, reason)), null, "t.id", "t.ticket_name",
                        null),
                "price_rule", new Kind("票价规则", "ticket_price_rules", null, "NULL", "ticket.price_variant.manage",
                        (id, key, reason) -> ticketing.archivePriceRule(id, new TicketCatalogArchiveRequest(key, reason)), null, "t.ticket_type_id",
                        PRICE_RULE_NAME, null),
                "bar_category", new Kind("酒吧商品分类", "bar_product_categories", "bar_id", BAR_PROJECT, "bar.category.manage",
                        (id, key, reason) -> barCatalog.archiveCategory(id, true, reason), null, null, "t.category_name", null),
                "bar_product", new Kind("酒吧商品", "bar_products", "bar_id", BAR_PROJECT, "bar.product.manage",
                        (id, key, reason) -> barCatalog.archiveProduct(id, true, reason), "category_id", null, "t.product_name", null),
                "bar_combo", new Kind("酒吧套餐", "bar_combos", "bar_id", BAR_PROJECT, "bar.combo.manage",
                        (id, key, reason) -> barCatalog.archiveCombo(id, true, reason), null, null, "t.combo_name", null),
                "staff_profile", new Kind("员工档案", "staff_profiles", "merchant_id", "t.project_id", "staff.profile.submit",
                        (id, key, reason) -> staff.archiveProfile(id, true, reason), null, null, "t.name", "user_id"),
                "facility_equipment", new Kind("设施设备", "facility_equipment", "merchant_id", "t.project_id", "facility.equipment.manage",
                        (id, key, reason) -> equipment.archive(id, true, reason), null, null, "t.name", null),
                "merchant_work_order", new Kind("商户服务工单", "merchant_service_work_orders", "merchant_id",
                        "(SELECT m.project_id FROM merchants m WHERE m.id = t.merchant_id)", "merchant.service_work_order.close",
                        (id, key, reason) -> merchantService.archiveWorkOrder(id, true, reason), null, null, "t.title", null),
                "bar_reservation", new Kind("卡座预订", "bar_reservations", "bar_id", BAR_PROJECT, "bar.reservation.manage",
                        (id, key, reason) -> bar.archiveReservation(id, true, reason), null, null, RESERVATION_NAME, null));
    }

    @Transactional
    public BatchArchiveRecord submit(BatchArchiveRequest request) {
        String key = request == null ? null : request.idempotencyKey();
        try {
            if (request != null) {
                requireTicketScope(request.kind(), request.itemIds());
            }
            return idempotency.execute("submitBatchArchive", key, request, () -> doSubmit(request), BatchArchiveRecord.class);
        } catch (RuntimeException exception) {
            Kind kind = request == null ? null : kindOf(request.kind());
            audit.recordFailure("data.batch_archive.submit_failed", kind == null ? null : kind.permission(), OBJECT, null, null, key, codeOf(exception));
            throw exception;
        }
    }

    private BatchArchiveRecord doSubmit(BatchArchiveRequest request) {
        Kind kind = kindOf(request.kind());
        if (kind == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "kind is invalid");
        }
        List<String> ids = request.itemIds() == null ? List.of()
                : request.itemIds().stream().map(itemId -> trimToNull(itemId)).filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "item_ids is required");
        }
        String reason = trimToNull(request.reason());
        if (reason == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "reason is required");
        }
        auth.requirePermission(kind.permission());
        List<ArchiveTarget> items = load(kind, ids);
        if (items.size() < ids.size()) {
            throw ApiException.notFound("BATCH_ARCHIVE_ITEM_NOT_FOUND", "所选" + kind.label() + "有的不存在或已被删除，请刷新后重选");
        }
        if (items.stream().anyMatch(ArchiveTarget::archived)) {
            throw ApiException.conflict("BATCH_ARCHIVE_ITEM_ARCHIVED", "所选" + kind.label() + "有的已存档，请刷新后重选");
        }
        // J454-14：票种按所属综合体、票价规则按所属票种；所选里有取不到综合体的，整笔按未配置（project 为空）。
        List<String> itemProjects = items.stream().map(item -> projectOf(kind, item)).toList();
        Set<String> projects = itemProjects.stream().filter(Objects::nonNull).collect(Collectors.toSet());
        String project = projects.size() == 1 && !itemProjects.contains(null) ? projects.iterator().next() : null;
        String id = "abr_" + UUID.randomUUID();
        AccessActor actor = auth.currentActor();
        // BSM:569 逐条存档免审批（不判整店整类）；BSM:576、第十八批裁决 71 最高权限本人发起不需要任何审批。
        if (ids.size() == 1 || auth.isMasterAuthority(actor)) {
            return executeNow(kind, request.kind(), id, project, ids, null, summary(kind, items, null, null, null, false, null, reason), reason,
                    actor.id(), request.idempotencyKey());
        }
        if (projects.size() > 1) {
            throw ApiException.badRequest("BATCH_ARCHIVE_MIXED_PROJECTS", "一次批量存档只能选同一综合体的对象");
        }
        String wholeStore = whole(kind, kind.storeColumn(), items.stream().map(ArchiveTarget::storeId).toList());
        boolean wholeKindAll = kind.ticketTypeSql() == null
                ? ids.size() == countUnarchived(kind, "(" + kind.projectSql() + ") IS NOT DISTINCT FROM CAST(:v AS VARCHAR)", project)
                : project != null && ids.size() == countTicketKind(kind, project);
        // 第十八批裁决 104 ②（规矩 47）：酒吧商品所选正好是某商品分类剩下的全部也算整类；夹了别的分类或未分类的不算（同整店，J454-16）。
        String wholeCategory = whole(kind, kind.categoryColumn(), items.stream().map(ArchiveTarget::categoryId).toList());
        boolean wholeKind = wholeKindAll || wholeCategory != null;
        Integer configured = limits.configuredLimit(project);
        int limit = configured == null ? 1 : configured;
        if (ids.size() <= limit && wholeStore == null && !wholeKind) {
            return executeNow(kind, request.kind(), id, project, ids, limit, summary(kind, items, limit, configured, null, false, null, reason), reason,
                    actor.id(), request.idempotencyKey());
        }
        String categoryName = wholeCategory == null || wholeKindAll ? null : jdbc.queryForObject(
                "SELECT category_name FROM bar_product_categories WHERE id = :id", Map.of("id", wholeCategory), String.class);
        String summary = summary(kind, items, limit, configured, wholeStore, wholeKindAll, categoryName, reason);
        var review = new SupervisorReviewEvaluateRequest(request.idempotencyKey() + ":batch_archive", reason, List.of(),
                ACTION, OBJECT, id, null, summary, trimToNull(request.finalApproverId()), List.of());
        String reviewId = ("ticket_type".equals(request.kind())
                ? reviews.evaluateTicketArchive(review, ids) : reviews.evaluate(review)).reviewId();
        insert(id, project, request.kind(), ids, limit, wholeStore, wholeKind, summary, reason, actor.id(), reviewId, "pending_approval");
        audit.recordSuccess("data.batch_archive.submitted", kind.permission(), "archive_batch_request", id, null, request.idempotencyKey(),
                Map.of("kind", request.kind(), "item_count", ids.size(), "status", "pending_approval", "review_id", reviewId));
        return find(id, false).orElseThrow();
    }

    /** 申请人执行已批准的申请：执行时已存档的跳过，其余照各分类逐条存档；任一条出错整笔回滚。 */
    @Transactional
    public BatchArchiveRecord execute(String id) {
        try {
            BatchArchiveRecord request = find(id, true)
                    .orElseThrow(() -> ApiException.notFound("BATCH_ARCHIVE_NOT_FOUND", "批量存档申请不存在"));
            if (!request.requestedBy().equals(auth.currentActor().id())) {
                throw ApiException.forbidden("BATCH_ARCHIVE_NOT_REQUESTER", "只有申请人本人能执行这笔批量存档");
            }
            if (!"approved".equals(request.status())) {
                throw ApiException.conflict("BATCH_ARCHIVE_NOT_APPROVED", "这笔批量存档申请未审批通过（或已执行、已驳回、已撤回），不能执行");
            }
            Kind kind = kinds.get(request.kind());
            auth.requirePermission(kind.permission());
            List<String> todo = load(kind, request.itemIds()).stream().filter(item -> !item.archived()).map(ArchiveTarget::id).toList();
            requireTicketScope(request.kind(), todo);
            todo.forEach(itemId -> kind.archiver().archive(itemId, id + ":" + itemId, request.reason()));
            jdbc.update("UPDATE archive_batch_requests SET status = 'executed', executed_at = now(), updated_at = now() WHERE id = :id",
                    Map.of("id", id));
            audit.recordSuccess("data.batch_archive.executed", kind.permission(), "archive_batch_request", id, null, null,
                    Map.of("kind", request.kind(), "item_count", todo.size()));
            return find(id, false).orElseThrow();
        } catch (RuntimeException exception) {
            audit.recordFailure("data.batch_archive.execute_failed", null, OBJECT, id, null, null, codeOf(exception));
            throw exception;
        }
    }

    /**
     * 第十八批裁决 104 ③（规矩 48）：申请人本人撤回待审批的申请，统一审批里的复核单一并撤掉（锁序复核单→申请行，同审批回写 decided；不发定案事件）；
     * 已批准未执行的不点执行即不生效，已批准、已执行、已驳回、已撤回的 409。
     */
    @Transactional
    public BatchArchiveRecord withdraw(String id) {
        try {
            BatchArchiveRecord request = find(id, false)
                    .orElseThrow(() -> ApiException.notFound("BATCH_ARCHIVE_NOT_FOUND", "批量存档申请不存在"));
            String actor = auth.currentActor().id();
            if (!request.requestedBy().equals(actor)) {
                throw ApiException.forbidden("BATCH_ARCHIVE_NOT_REQUESTER", "只有申请人本人能撤回这笔批量存档申请");
            }
            if ("pending_approval".equals(request.status())) {
                reviews.cancelPendingReview(request.reviewId(), actor, "批量存档申请已撤回", true);
            }
            if (jdbc.update("UPDATE archive_batch_requests SET status = 'withdrawn', updated_at = now() WHERE id = :id AND status = 'pending_approval'",
                    Map.of("id", id)) == 0) {
                throw ApiException.conflict("BATCH_ARCHIVE_NOT_WITHDRAWABLE", "只有待审批的批量存档申请可以撤回");
            }
            audit.recordSuccess("data.batch_archive.withdrawn", kinds.get(request.kind()).permission(), OBJECT, id, null, null,
                    Map.of("kind", request.kind(), "review_id", request.reviewId()));
            return find(id, false).orElseThrow();
        } catch (RuntimeException exception) {
            audit.recordFailure("data.batch_archive.withdraw_failed", null, OBJECT, id, null, null, codeOf(exception));
            throw exception;
        }
    }

    /** 本人的批量存档申请，按提交时间倒序最近 100 条。 */
    public List<BatchArchiveRecord> listMine() {
        return jdbc.query("SELECT " + COLUMNS + " FROM archive_batch_requests r WHERE requested_by = :me ORDER BY created_at DESC, id LIMIT 100",
                Map.of("me", auth.currentActor().id()), this::map);
    }

    /** 审批定案回写：待审批的申请改为已通过或已驳回，记定案时刻。 */
    @EventListener
    @Transactional
    public void decided(SupervisorReviewDecisionRecord d) {
        if (ACTION.equals(d.actionType()) && OBJECT.equals(d.objectType()) && List.of("approved", "rejected").contains(d.reviewStatus())) {
            jdbc.update("UPDATE archive_batch_requests SET status = :status, decided_at = now(), updated_at = now()"
                    + " WHERE review_id = :review AND status = 'pending_approval'", Map.of("status", d.reviewStatus(), "review", d.reviewId()));
        }
    }

    private BatchArchiveRecord executeNow(Kind kind, String code, String id, String project, List<String> ids, Integer limit, String summary,
            String reason, String actorId, String key) {
        ids.forEach(itemId -> kind.archiver().archive(itemId, id + ":" + itemId, reason));
        insert(id, project, code, ids, limit, null, false, summary, reason, actorId, null, "executed");
        audit.recordSuccess("data.batch_archive.submitted", kind.permission(), "archive_batch_request", id, null, key,
                Map.of("kind", code, "item_count", ids.size(), "status", "executed"));
        return find(id, false).orElseThrow();
    }

    private void insert(String id, String project, String code, List<String> ids, Integer limit, String wholeStore, boolean wholeKind,
            String summary, String reason, String actorId, String reviewId, String status) {
        String itemIds;
        try {
            itemIds = json.writeValueAsString(ids);
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException(exception);
        }
        jdbc.update("""
                INSERT INTO archive_batch_requests (id, project_id, kind, item_ids, item_count, limit_count, whole_store_id, whole_kind, summary,
                    reason, requested_by, review_id, status, executed_at)
                VALUES (:id, :project, :kind, CAST(:items AS jsonb), :count, :limit, :store, :whole_kind, :summary, :reason, :by, :review, :status,
                    :executed)
                """, new MapSqlParameterSource().addValue("id", id).addValue("project", project).addValue("kind", code)
                .addValue("items", itemIds).addValue("count", ids.size()).addValue("limit", limit).addValue("store", wholeStore)
                .addValue("whole_kind", wholeKind).addValue("summary", summary).addValue("reason", reason).addValue("by", actorId).addValue("review", reviewId)
                .addValue("status", status).addValue("executed", "executed".equals(status) ? Timestamp.from(Instant.now()) : null));
    }

    /** 按编号读所选对象（按所选顺序）：是否已存档、店、综合体、商品分类、所属票种、名称（员工姓名先解密）、账号、店名；已审批删除的不算。 */
    private List<ArchiveTarget> load(Kind kind, List<String> ids) {
        return jdbc.query("SELECT t.id, t.archived_at IS NOT NULL AS archived, " + column(kind.storeColumn()) + " AS store_id, " + kind.projectSql()
                        + " AS project_id, " + column(kind.categoryColumn()) + " AS category_id, " + Objects.requireNonNullElse(kind.ticketTypeSql(), "NULL")
                        + " AS ticket_type_id, " + kind.nameSql() + " AS name, " + column(kind.accountColumn()) + " AS account, "
                        + (kind.storeColumn() == null ? "NULL" : "(SELECT s.merchant_name FROM merchants s WHERE s.id = t." + kind.storeColumn() + ")")
                        + " AS store_name FROM " + kind.table() + " t WHERE t.id IN (:ids) AND t.delete_status <> 'approved'", Map.of("ids", ids),
                (rs, n) -> new ArchiveTarget(rs.getString("id"), rs.getBoolean("archived"), rs.getString("store_id"), rs.getString("project_id"),
                        rs.getString("category_id"), rs.getString("ticket_type_id"), piiCipher.decrypt(rs.getString("name")), rs.getString("account"),
                        rs.getString("store_name")))
                .stream().sorted(Comparator.comparingInt(item -> ids.indexOf(item.id()))).toList();
    }

    private static String column(String name) {
        return name == null ? "NULL" : "t." + name;
    }

    /** 整店、整分类：该类有该列、所选同一值，且条数等于该值下未存档未审批删除的条数；返回该值，否则 null。 */
    private String whole(Kind kind, String column, List<String> values) {
        String value = values.get(0);
        if (column == null || value == null || values.stream().anyMatch(other -> !value.equals(other))) {
            return null;
        }
        return values.size() == countUnarchived(kind, "t." + column + " = :v", value) ? value : null;
    }

    /** 票种所属综合体：恰属一个才算（同 PassPoolTrialService.trialOf），否则 null。 */
    private String ticketProject(String ticketTypeId) {
        List<String> projects = ticketingRepository.listTicketTypeProjectIds(ticketTypeId);
        return projects.size() == 1 ? projects.get(0) : null;
    }

    /** J454-14：票种按所属综合体，票价规则按所属票种，其余按该类取综合体的 SQL。 */
    private String projectOf(Kind kind, ArchiveTarget item) {
        return kind.ticketTypeSql() == null ? item.projectId() : ticketProject(item.ticketTypeId());
    }

    /** 票种、票价规则一大类整类的条数：未存档未审批删除、所属票种只属该综合体的。 */
    private long countTicketKind(Kind kind, String project) {
        // ponytail: 每个票种查一次所属综合体，票种几百个以内无碍；多了再并成一条 SQL
        return jdbc.queryForList("SELECT " + kind.ticketTypeSql() + " AS type_id, count(*) AS n FROM " + kind.table() + " t"
                        + " WHERE t.archived_at IS NULL AND t.delete_status <> 'approved' GROUP BY 1", Map.of()).stream()
                .filter(row -> project.equals(ticketProject((String) row.get("type_id"))))
                .mapToLong(row -> ((Number) row.get("n")).longValue()).sum();
    }

    /** 第 354 条（收尾复核 F1）：票种、票价规则逐条先过与逐条存档接口同一道范围闸（先权限后范围，同 TicketingController.archiveTicketType／archivePriceRule）。 */
    private void requireTicketScope(String code, Collection<String> ids) {
        Consumer<String> gate = "ticket_type".equals(code) ? writeScope::requireWrite : "price_rule".equals(code) ? writeScope::requirePriceRule : null;
        if (gate == null || ids == null) {
            return;
        }
        auth.requirePermission(kinds.get(code).permission());
        ids.stream().map(itemId -> trimToNull(itemId)).filter(Objects::nonNull).distinct().forEach(gate);
    }

    /**
     * J454-23（已-15、规矩 19、35、40）：申请内容——分类、条数与所选对象名称（有店的按店分组写店名，写到人的写「姓名（账号）」，全部列出不截断），
     * 判过条数上限的写判定所用上限（单条与最高权限本人 limit 为空，不写），整店、整类照写，商品分类整类写分类名，末尾理由。
     */
    private static String summary(Kind kind, List<ArchiveTarget> items, Integer limit, Integer configured, String wholeStore, boolean wholeKindAll,
            String categoryName, String reason) {
        Map<String, List<ArchiveTarget>> stores = new LinkedHashMap<>();
        items.forEach(item -> stores.computeIfAbsent(item.storeId(), store -> new ArrayList<>()).add(item));
        String objects = stores.values().stream().map(group -> (group.get(0).storeName() == null ? "" : group.get(0).storeName() + "：")
                + group.stream().map(BatchArchiveService::nameOf).collect(Collectors.joining("、"))).collect(Collectors.joining("；"));
        return kind.label() + " " + items.size() + " 条（" + objects + "）"
                + (limit == null ? "" : "，本综合体一次性存档上限 " + (configured == null ? "未配置（按 1 条）" : limit + " 条"))
                + (wholeStore != null ? "，整店存档" : "")
                + (wholeKindAll ? "，整类存档" : categoryName != null ? "，整类存档（商品分类「" + categoryName + "」）" : "")
                + "，理由：" + reason;
    }

    private static String nameOf(ArchiveTarget item) {
        String name = item.name() == null || item.name().isBlank() ? item.id() : item.name();
        return item.account() == null ? name : name + "（" + item.account() + "）";
    }

    private long countUnarchived(Kind kind, String condition, String value) {
        return jdbc.queryForObject("SELECT count(*) FROM " + kind.table() + " t WHERE t.archived_at IS NULL AND t.delete_status <> 'approved' AND "
                + condition, new MapSqlParameterSource("v", value), Long.class);
    }

    private Optional<BatchArchiveRecord> find(String id, boolean lock) {
        return jdbc.query("SELECT " + COLUMNS + " FROM archive_batch_requests r WHERE id = :id" + (lock ? " FOR UPDATE" : ""), Map.of("id", id), this::map)
                .stream().findFirst();
    }

    private BatchArchiveRecord map(ResultSet rs, int row) throws SQLException {
        List<String> itemIds;
        try {
            itemIds = json.readValue(rs.getString("item_ids"), new TypeReference<List<String>>() { });
        } catch (JsonProcessingException exception) {
            throw new IllegalStateException(exception);
        }
        return new BatchArchiveRecord(rs.getString("id"), rs.getString("project_id"), rs.getString("kind"), itemIds, rs.getInt("item_count"),
                (Integer) rs.getObject("limit_count"), rs.getString("whole_store_id"), rs.getBoolean("whole_kind"), rs.getString("summary"),
                rs.getString("reason"), rs.getString("requested_by"), rs.getString("review_id"), rs.getString("status"), instant(rs, "decided_at"),
                instant(rs, "executed_at"), instant(rs, "created_at"), rs.getString("reject_comment"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        Timestamp value = rs.getTimestamp(column);
        return value == null ? null : value.toInstant();
    }

    private Kind kindOf(String code) {
        return code == null ? null : kinds.get(code);
    }

    private static String codeOf(RuntimeException exception) {
        return exception instanceof ApiException api ? api.code() : exception.getClass().getSimpleName();
    }

    /** 批量存档请求：kind 为十类之一，item_ids 所选对象编号，reason 存档理由，final_approver_id 走审批时的最终审批人（可空）。 */
    public record BatchArchiveRequest(String kind, List<String> itemIds, String reason, String finalApproverId, String idempotencyKey) {
    }

    /**
     * 批量存档申请（status：executed 已执行、pending_approval 待审批、approved 已通过待执行、rejected 已驳回、withdrawn 已撤回；summary 申请内容摘要；
     * reject_comment 已驳回时的驳回意见）。
     */
    public record BatchArchiveRecord(String id, String projectId, String kind, List<String> itemIds, int itemCount, Integer limitCount,
            String wholeStoreId, boolean wholeKind, String summary, String reason, String requestedBy, String reviewId, String status,
            Instant decidedAt, Instant executedAt, Instant createdAt, String rejectComment) {
    }
}
