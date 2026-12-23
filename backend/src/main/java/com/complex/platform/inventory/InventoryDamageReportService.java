package com.complex.platform.inventory;

// 文件版本：V0.01

import static com.complex.platform.common.Strings.requireText;
import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuditDataWindow;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.AuthorizationService.ProjectReach;
import com.complex.platform.common.Hashing;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditDisplayNames;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import com.complex.platform.evidence.EvidenceAttachmentValidator;
import com.complex.platform.gate.GuardedAction;
import com.complex.platform.inventory.dto.DamageReportRequests;
import com.complex.platform.inventory.dto.StockAdjustmentRequest;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.BiFunction;
import java.util.function.BiPredicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 报损单登记之后的事：清单、补传现场照片视频、废弃前财务确认（第 794 条），主管更正与整笔作废（第 572 条）。
 * 依据：BSM:1197「实物废弃环节两种情形均须留存现场视频与照片，并经该酒吧对应的财务业务伙伴确认后方可废弃」；PGM:664 报损物品的财务确认由该酒吧
 * 对应的财务 BP 负责；BSM:575「纠错走冲正而不是删除」；PGM:659、PGM:948 按综合体与商户隔离；自己登记或处理过的不能自己确认、更正，最高权限除外。
 * 扣库存的时点不变：低价值登记时扣，高价值主管批准后扣。存酒库房的报废已有主管与财务两道审批，不走这里。
 */
@Service
public class InventoryDamageReportService {

    private static final String MOVE = "inventory.stock.move";
    private static final String ADJUST = "inventory.stock.adjust";
    private static final String REVIEW = "inventory.high_value.review";
    private static final String FINANCE = "finance.ar_ap.manage";
    /** 清单任持其一即可看。 */
    private static final List<String> LIST_CODES = List.of("inventory.stock.view", ADJUST, REVIEW, FINANCE);
    private static final String REPORT = "inventory_stock_adjustment";
    private static final String CORRECTION = "inventory_stock_adjustment_correction";

    /** 走到这几步就不能再补传、确认或更正；其余两步（待补现场照片视频、待财务确认）不在表里。 */
    private static final Map<String, String> SETTLED = Map.of("pending_review", "主管还没有复核", "rejected", "主管已驳回，没有扣库存",
            "corrected", "这张报损单已经更正", "confirmed", "财务已经确认");
    private static final String NOT_HERE = "只办理报损单；存酒库房的报废由主管和财务两道审批，不在这里办理";
    private static final String NOT_ENTITLED = "当前账号没有这一步的权限，或这张单不在办理范围内";

    /** disposal_status 只由已有各列推出，不另存；stock_project_id 是该库存行所在综合体。 */
    private static final String ROWS = """
              FROM (SELECT a.*, i.item_name, i.unit, b.project_id AS stock_project_id, r.id IS NOT NULL AS high_value, r.reviewer_user_id,
                           a.adjustment_type IN ('damage', 'loss', 'waste')
                               AND r.subject_type IS DISTINCT FROM 'saved_bottle_stock_disposal' AS here,
                           (SELECT c.id FROM inventory_stock_adjustments c WHERE c.corrects_adjustment_id = a.id) AS corrected_to_id,
                           CASE WHEN a.status <> 'completed' THEN a.status
                                WHEN a.disposal_confirmed_at IS NOT NULL THEN 'confirmed'
                                WHEN a.photo_attachment_ids = '[]'::jsonb OR a.video_attachment_ids = '[]'::jsonb THEN 'awaiting_evidence'
                                ELSE 'awaiting_finance' END AS disposal_status
                      FROM inventory_stock_adjustments a
                      JOIN inventory_items i ON i.id = a.item_id
                      LEFT JOIN inventory_stock_balances b ON b.item_id = a.item_id AND b.location_id = a.location_id
                      LEFT JOIN inventory_high_value_reviews r ON r.subject_id = a.id) d
            """;

    /** 清单行；人一律写「姓名（账号）」，三个 *BlockedReason 为空即可以办。不带成本与到货价（PGM:660）。 */
    public record DamageReportView(String id, String itemId, String itemName, String locationId, int quantity, String unit, Integer volumeMl,
            String adjustmentType, String reason, boolean highValue, String status, String disposalStatus, List<String> photoAttachmentIds,
            List<String> videoAttachmentIds, Instant createdAt, String createdByLabel, String reviewedByLabel, String confirmedByLabel,
            Instant confirmedAt, String confirmNote, String correctedByLabel, Instant correctedAt, String correctionReason,
            String correctsAdjustmentId, String correctedToId, boolean canAddEvidence, String addEvidenceBlockedReason, boolean canConfirm,
            String confirmBlockedReason, boolean canCorrect, String correctBlockedReason, boolean canReplace) {
    }

    public record DamageReportCorrectionView(DamageReportView original, DamageReportView replacement) {
    }

    private record Row(StockAdjustmentRecord report, String itemName, String unit, String projectId, boolean highValue, String reviewedBy,
            boolean here, String disposalStatus, List<String> evidenceAddedBy, String confirmedBy, Instant confirmedAt, String confirmNote,
            String correctedBy, Instant correctedAt, String correctionReason, String correctsId, String correctedToId) {
    }

    /** 当前人：挂的商户（派驻期取派驻酒吧），以及所持各码各自触及的综合体（没有的码不在表里）；一次请求只算一遍。 */
    private record Me(String id, String merchant, boolean master, boolean platformAdmin, Map<String, ProjectReach> reaches) {

        // 第 479 条四级范围落地后只换这一处。
        boolean covers(String code, Row row) {
            ProjectReach reach = reaches.get(code);
            return reach != null && (merchant == null ? reach.covers(row.projectId()) : merchant.equals(row.report().merchantId()));
        }

        /** 补传归属同登记：本店账号，或平台管理员。 */
        boolean registers(Row row) {
            return (reaches.containsKey(MOVE) || reaches.containsKey(ADJUST))
                    && (merchant == null ? platformAdmin : merchant.equals(row.report().merchantId()));
        }

        boolean replaces(Row row) {
            return merchant != null && merchant.equals(row.report().merchantId());
        }
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final JdbcInventoryRowMapper rowMapper;
    private final InventoryRepository repository;
    private final InventoryService inventory;
    private final AuthorizationService authorization;
    private final IdempotencyService idempotency;
    private final AuditedOperationExecutor operations;
    private final AuditEventService auditEvents;
    private final AuditDisplayNames displayNames;
    private final EvidenceAttachmentValidator attachments;

    public InventoryDamageReportService(NamedParameterJdbcTemplate jdbc, ObjectMapper objectMapper, InventoryRepository repository,
            InventoryService inventory, AuthorizationService authorization, IdempotencyService idempotency, AuditedOperationExecutor operations,
            AuditEventService auditEvents, AuditDisplayNames displayNames, EvidenceAttachmentValidator attachments) {
        this.jdbc = jdbc;
        this.rowMapper = new JdbcInventoryRowMapper(objectMapper, null); // 报损单没有密文列
        this.repository = repository;
        this.inventory = inventory;
        this.authorization = authorization;
        this.idempotency = idempotency;
        this.operations = operations;
        this.auditEvents = auditEvents;
        this.displayNames = displayNames;
        this.attachments = attachments;
    }

    public PageResponse<DamageReportView> list(String disposalStatus, int page, int pageSize) {
        String permission = LIST_CODES.stream().filter(authorization::currentActorHasPermission).findFirst().orElse(LIST_CODES.getFirst());
        return operations.readPageResult(AuditedOperation.of("inventory.damage_report.viewed", "inventory.damage_report.view_failed",
                permission, REPORT), () -> {
            authorization.requirePermission(permission);
            Me me = me();
            int safePage = Math.max(page, 1);
            int safeSize = pageSize < 1 ? 50 : Math.min(pageSize, 200);
            MapSqlParameterSource params = new MapSqlParameterSource("status", trimToNull(disposalStatus))
                    .addValue("limit", safeSize).addValue("offset", (long) (safePage - 1) * safeSize);
            String from = ROWS + visible(me, params) + " AND (CAST(:status AS text) IS NULL OR disposal_status = :status)";
            Long total = jdbc.queryForObject("SELECT COUNT(*) " + from, params, Long.class);
            List<Row> rows = jdbc.query("SELECT * " + from + " ORDER BY created_at DESC, id LIMIT :limit OFFSET :offset", params, this::row);
            return new PageResponse<>(views(me, rows), safePage, safeSize, total == null ? 0L : total);
        });
    }

    /** 不挂商户的账号回读附件：引用它的报损单有一张在本人清单里就放行。 */
    public boolean canViewEvidence(String attachmentId) {
        MapSqlParameterSource params = new MapSqlParameterSource("attachment", attachmentId);
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 " + ROWS + visible(me(), params) + """
                 AND (photo_attachment_ids @> jsonb_build_array(CAST(:attachment AS text))
                      OR video_attachment_ids @> jsonb_build_array(CAST(:attachment AS text))))
                """, params, Boolean.class));
    }

    @GuardedAction(capability = ADJUST)
    @Transactional
    public DamageReportView addEvidence(String id, DamageReportRequests.Evidence request) {
        return write("addDamageReportEvidence", "inventory.damage_report.evidence_added", "inventory.damage_report.evidence_add_failed",
                authorization.currentActorHasPermission(MOVE) ? MOVE : ADJUST, Me::registers, id, request.idempotencyKey(), request,
                DamageReportView.class, (me, row) -> {
                    List<String> photos = InventoryHighValueReviewService.cleaned(request.photoAttachmentIds());
                    List<String> videos = InventoryHighValueReviewService.cleaned(request.videoAttachmentIds());
                    if (photos.isEmpty() && videos.isEmpty()) {
                        throw ApiException.badRequest("VALIDATION_FAILED", "请至少上传一张现场照片或一段现场视频");
                    }
                    refuse(row, evidenceBlocked(row));
                    attachments.requirePhotos(photos, "photo_attachment_ids");
                    attachments.requireVideos(videos, "video_attachment_ids");
                    jdbc.update("""
                            UPDATE inventory_stock_adjustments SET photo_attachment_ids = to_jsonb(CAST(:photos AS text[])),
                                   video_attachment_ids = to_jsonb(CAST(:videos AS text[])), evidence_added_by = to_jsonb(CAST(:people AS text[]))
                             WHERE id = :id
                            """, new MapSqlParameterSource("id", id).addValue("photos", plus(row.report().photoAttachmentIds(), photos))
                            .addValue("videos", plus(row.report().videoAttachmentIds(), videos))
                            .addValue("people", plus(row.evidenceAddedBy(), List.of(me.id()))));
                    return view(me, id);
                });
    }

    @GuardedAction(capability = FINANCE)
    @Transactional
    public DamageReportView confirmDisposal(String id, DamageReportRequests.Confirmation request) {
        return write("confirmDamageReportDisposal", "inventory.damage_report.disposal_confirmed", "inventory.damage_report.disposal_confirm_failed",
                FINANCE, (me, row) -> me.covers(FINANCE, row), id, request.idempotencyKey(), request, DamageReportView.class, (me, row) -> {
                    refuse(row, confirmBlocked(me, row));
                    jdbc.update("UPDATE inventory_stock_adjustments SET disposal_confirmed_by = :me, disposal_confirmed_at = now(),"
                            + " disposal_confirm_note = :note WHERE id = :id",
                            new MapSqlParameterSource("id", id).addValue("me", me.id()).addValue("note", trimToNull(request.note())));
                    return view(me, id);
                });
    }

    /** 原单整笔冲回并标已更正；带更正后内容的再按新内容登记一张（高价值的照样先等主管复核），任一步不成整笔回滚。 */
    @GuardedAction(capability = REVIEW)
    @Transactional
    public DamageReportCorrectionView correct(String id, DamageReportRequests.Correction request) {
        return write("correctDamageReport", "inventory.damage_report.corrected", "inventory.damage_report.correct_failed",
                REVIEW, (me, row) -> me.covers(REVIEW, row), id, request.idempotencyKey(), request, DamageReportCorrectionView.class, (me, row) -> {
                    String reason = requireText(request.reason(), "reason");
                    refuse(row, correctBlocked(me, row));
                    DamageReportRequests.Replacement next = request.replacement();
                    // 登记把新单与成本记到操作人所挂商户；第 568 条放开不挂商户的写入后去掉这道限制。
                    if (next != null && !me.replaces(row)) {
                        throw ApiException.conflict("DAMAGE_REPLACEMENT_MERCHANT_REQUIRED",
                                "更正后的内容须由本店账号登记，请先整笔作废，再由本店重新登记");
                    }
                    reverse(me, row.report());
                    jdbc.update("UPDATE inventory_stock_adjustments SET status = 'corrected', corrected_by = :me, corrected_at = now(),"
                            + " correction_reason = :reason WHERE id = :id",
                            new MapSqlParameterSource("id", id).addValue("me", me.id()).addValue("reason", reason));
                    String nextId = null;
                    if (next != null) {
                        Map<String, Object> line = new LinkedHashMap<>();
                        line.put("item_id", next.itemId());
                        line.put("location_id", next.locationId());
                        line.put("quantity", next.quantity());
                        line.put("volume_ml", next.volumeMl());
                        StockAdjustmentRecord wrong = row.report();
                        nextId = inventory.createStockAdjustment(new StockAdjustmentRequest(request.idempotencyKey() + ":correct", null, null,
                                wrong.adjustmentType(), List.of(line), wrong.reason(), null, wrong.photoAttachmentIds(), wrong.videoAttachmentIds())).id();
                        // 照片视频沿用原单，交这些照片视频和登记原单的人也带过来，更正一次不能让他们变成可以确认。
                        jdbc.update("UPDATE inventory_stock_adjustments SET corrects_adjustment_id = :id,"
                                + " evidence_added_by = to_jsonb(CAST(:people AS text[])) WHERE id = :next",
                                new MapSqlParameterSource("id", id).addValue("next", nextId)
                                        .addValue("people", plus(row.evidenceAddedBy(), List.of(wrong.createdBy()))));
                    }
                    // 写完再核：库存行已由本事务锁住，同时在批的盘点差异也看得到。
                    if (countedSince(row)) {
                        refuse(row, "这张报损登记之后，盘点已按实物核过库存，再更正会重复加减；实物仍对不上的请重新盘点");
                    }
                    return new DamageReportCorrectionView(view(me, id), nextId == null ? null : view(me, nextId));
                });
    }

    /** 最初那张报损登记之后，原物料或更正后的物料所在库房已有批准的盘点差异；只看按瓶的，盘点不数已开瓶余量。 */
    private boolean countedSince(Row row) {
        Row first = row;
        while (first.correctsId() != null) {
            first = find(first.correctsId());
        }
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM inventory_stock_adjustments a
                                 JOIN inventory_stock_balances b ON b.item_id = a.item_id AND b.location_id = a.location_id
                                 JOIN stocktake s ON s.warehouse_id = b.warehouse_id
                                 JOIN inventory_variance v ON v.stocktake_id = s.id AND v.item_id = a.item_id
                                WHERE (a.id = :id OR a.corrects_adjustment_id = :id) AND a.quantity > 0
                                  AND v.review_status = 'approved' AND v.counted_at >= :registered)
                """, new MapSqlParameterSource("id", row.report().id())
                .addValue("registered", java.sql.Timestamp.from(first.report().createdAt())), Boolean.class));
    }

    /** 冲回：库存、批次、成本都回到没登记过的样子；归属与成本取原报损流水，不取更正人的，净额才减得到原店。 */
    private void reverse(Me me, StockAdjustmentRecord report) {
        Integer volumeMl = report.volumeMl();
        // 不用 atomicIncreaseStockBalance：它会改写库存行的归属综合体。
        if (jdbc.update("""
                UPDATE inventory_stock_balances SET quantity = quantity + :bottles, available_quantity = available_quantity + :bottles,
                       opened_volume_ml = opened_volume_ml + :volume, updated_at = now()
                 WHERE item_id = :item AND location_id = :location
                """, Map.of("bottles", report.quantity(), "volume", volumeMl == null ? 0 : volumeMl,
                "item", report.itemId(), "location", report.locationId())) != 1) {
            throw ApiException.conflict("STOCK_BALANCE_MISSING", "找不到原来的库存记录，不能冲回");
        }
        for (StockAdjustmentRecord.ConsumedBatch batch : report.consumedBatches()) {
            // 扣到 0 的批次已置 consumed，不改回来，取用与退供交接就找不到这批货。
            jdbc.update("UPDATE inventory_stock_batches SET quantity = quantity + :quantity, updated_at = now(),"
                    + " status = CASE status WHEN 'consumed' THEN 'active' ELSE status END WHERE id = :id",
                    Map.of("quantity", batch.quantity(), "id", batch.batchId()));
        }
        Map<String, Object> taken = jdbc.queryForMap("SELECT merchant_id, project_id, total_cost_cent FROM inventory_stock_movements"
                + " WHERE business_type = :type AND business_id = :id", Map.of("type", REPORT, "id", report.id()));
        StockMovementRecord back = new StockMovementRecord("movement_" + Hashing.idempotencyCode(report.id() + ":correction"), "return",
                report.itemId(), null, report.locationId(), report.quantity(), null, volumeMl == null ? (Long) taken.get("total_cost_cent") : null,
                CORRECTION, report.id(), null, me.id(), List.of(), "completed", Instant.now(), (String) taken.get("merchant_id"), volumeMl, null);
        String project = (String) taken.get("project_id");
        if (volumeMl == null) {
            repository.saveSourceReturnMovement(back, project);
        } else {
            repository.saveStockMovement(back, project); // 只动已开瓶余量，成本在开瓶那一刻已进出库成本，这里按 0
        }
    }

    // ── 能不能办：清单给按钮用，写动作照此拦，两边同一组判断 ──

    private static String evidenceBlocked(Row row) {
        return SETTLED.get(row.disposalStatus());
    }

    private static String confirmBlocked(Me me, Row row) {
        if (SETTLED.containsKey(row.disposalStatus())) {
            return SETTLED.get(row.disposalStatus());
        }
        boolean photo = !row.report().photoAttachmentIds().isEmpty();
        boolean video = !row.report().videoAttachmentIds().isEmpty();
        if (!photo || !video) {
            return "还缺现场" + (photo ? "视频" : video ? "照片" : "照片和视频") + "，补齐后才能确认";
        }
        boolean handled = me.id().equals(row.report().createdBy()) || me.id().equals(row.reviewedBy()) || row.evidenceAddedBy().contains(me.id());
        return handled && !me.master() ? "登记、补传或复核过这张单的人不能自己确认，须由其他财务或最高权限确认" : null;
    }

    private static String correctBlocked(Me me, Row row) {
        if (!"completed".equals(row.report().status())) {
            return SETTLED.get(row.disposalStatus());
        }
        if (row.highValue()) {
            return "高价值报损已由主管对照照片和视频复核过，不能在这里更正";
        }
        return me.id().equals(row.report().createdBy()) && !me.master() ? "登记人不能更正自己登记的单，须由其他主管或最高权限更正" : null;
    }

    private static void refuse(Row row, String blocked) {
        if (!row.here() || blocked != null) {
            throw ApiException.conflict("DAMAGE_REPORT_NOT_ALLOWED", row.here() ? blocked : NOT_HERE);
        }
    }

    /** 权限与范围在幂等之前核；失败事件带单号，成功事件不带理由与说明。 */
    private <T> T write(String operation, String event, String failedEvent, String permission, BiPredicate<Me, Row> entitled,
            String id, String key, Object request, Class<T> type, BiFunction<Me, Row, T> action) {
        return operations.recordingFailure(failedEvent, permission, REPORT, id, key, () -> {
            authorization.requirePermission(permission);
            Me me = me();
            if (!entitled.test(me, find(id))) {
                throw ApiException.forbidden(me.merchant() == null ? "CROSS_PROJECT_FORBIDDEN" : "CROSS_MERCHANT_FORBIDDEN", NOT_ENTITLED);
            }
            return idempotency.execute(operation + ":" + id, key, request, () -> {
                jdbc.queryForObject("SELECT id FROM inventory_stock_adjustments WHERE id = :id FOR UPDATE", Map.of("id", id), String.class);
                T result = action.apply(me, find(id));
                auditEvents.recordSuccess(event, permission, REPORT, id, null, key, Map.of());
                return result;
            }, type);
        });
    }

    private Me me() {
        AccessActor actor = authorization.currentActor();
        String merchant = authorization.currentMerchantIdQuietly().orElse(null);
        Map<String, ProjectReach> reaches = new HashMap<>();
        for (String code : List.of("inventory.stock.view", MOVE, ADJUST, REVIEW, FINANCE)) {
            if (authorization.currentActorHasPermission(code)) {
                reaches.put(code, merchant == null ? authorization.projectReach(actor, code) : ProjectReach.ownOnly(null));
            }
        }
        return new Me(actor.id(), merchant, authorization.isMasterAuthority(actor), authorization.isPlatformAdmin(actor), reaches);
    }

    private String visible(Me me, MapSqlParameterSource params) {
        String where = " WHERE here" + AuditDataWindow.andInstant("created_at");
        if (me.merchant() != null) {
            params.addValue("merchant", me.merchant());
            return where + " AND merchant_id = :merchant";
        }
        List<ProjectReach> reaches = LIST_CODES.stream().map(me.reaches()::get).filter(Objects::nonNull).toList();
        if (reaches.stream().anyMatch(ProjectReach::platformAdmin)) {
            return where;
        }
        params.addValue("projects", reaches.stream().flatMap(reach -> reach.organizationIds().stream()).toArray(String[]::new));
        return where + " AND stock_project_id = ANY(:projects)";
    }

    private Row find(String id) {
        return jdbc.query("SELECT * " + ROWS + " WHERE id = :id", Map.of("id", id), this::row).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("DAMAGE_REPORT_NOT_FOUND", "报损单不存在"));
    }

    private Row row(ResultSet rs, int n) throws SQLException {
        return new Row(rowMapper.mapStockAdjustment(rs, n), rs.getString("item_name"), rs.getString("unit"), rs.getString("stock_project_id"),
                rs.getBoolean("high_value"), rs.getString("reviewer_user_id"), rs.getBoolean("here"), rs.getString("disposal_status"),
                rowMapper.readList(rs.getString("evidence_added_by")), rs.getString("disposal_confirmed_by"), instant(rs, "disposal_confirmed_at"),
                rs.getString("disposal_confirm_note"), rs.getString("corrected_by"), instant(rs, "corrected_at"), rs.getString("correction_reason"),
                rs.getString("corrects_adjustment_id"), rs.getString("corrected_to_id"));
    }

    private static Instant instant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    private DamageReportView view(Me me, String id) {
        return views(me, List.of(find(id))).getFirst();
    }

    private List<DamageReportView> views(Me me, List<Row> rows) {
        Map<String, String> names = displayNames.staffNames(rows.stream()
                .flatMap(row -> Stream.of(row.report().createdBy(), row.reviewedBy(), row.confirmedBy(), row.correctedBy()))
                .filter(Objects::nonNull).collect(Collectors.toSet()));
        return rows.stream().map(row -> {
            StockAdjustmentRecord report = row.report();
            String evidence = me.registers(row) ? evidenceBlocked(row) : NOT_ENTITLED;
            String confirm = me.covers(FINANCE, row) ? confirmBlocked(me, row) : NOT_ENTITLED;
            String correct = me.covers(REVIEW, row) ? correctBlocked(me, row) : NOT_ENTITLED;
            return new DamageReportView(report.id(), report.itemId(), row.itemName(), report.locationId(), report.quantity(), row.unit(),
                    report.volumeMl(), report.adjustmentType(), report.reason(), row.highValue(), report.status(), row.disposalStatus(),
                    report.photoAttachmentIds(), report.videoAttachmentIds(), report.createdAt(), label(names, report.createdBy()),
                    label(names, row.reviewedBy()), label(names, row.confirmedBy()), row.confirmedAt(), row.confirmNote(),
                    label(names, row.correctedBy()), row.correctedAt(), row.correctionReason(), row.correctsId(), row.correctedToId(),
                    evidence == null, evidence, confirm == null, confirm, correct == null, correct, correct == null && me.replaces(row));
        }).toList();
    }

    private static String label(Map<String, String> names, String userId) {
        String name = names.get(userId);
        return name == null ? userId : name + "（" + userId + "）";
    }

    private static String[] plus(List<String> had, List<String> more) {
        return Stream.concat(had.stream(), more.stream()).distinct().toArray(String[]::new);
    }
}
