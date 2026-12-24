package com.complex.platform.settlement;

// 文件版本：V0.04

import static com.complex.platform.common.Strings.requireText;
import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.settlement.JdbcSettlementConfigWriteRepository.CatalogEntryRow;
import com.complex.platform.settlement.JdbcSettlementConfigWriteRepository.SingleRowConfig;
import com.complex.platform.settlement.SettlementConfigWriteRequests.PoolOverflowApplicationRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.RetroIncentiveDecisionRequest;
import com.complex.platform.ticketing.PassPoolFloorPort.OverflowLine;
import com.complex.platform.ticketing.PassPoolOverflowChanges;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DP 段第 512 条 512-R2（规矩 62「方案生效后改配置会让通票第一段超池：照追溯激励开审批——……会超池时可提申请，填理由、列出哪些票每份超多少，有平台审批
 * 权限的人批了才生效，超出部分由娱乐平台公司贴；批准的超出额记下来，之后的改动不得再超过它；最高权限本人改的直接生效。」；GC-Q2；规矩 48 送审没批的能撤回；
 * 规矩 31、BSM:576 登记或处理过的人不能自己批（最高权限除外）；规矩 19 相关的人看得到；2026-12-10 18DP 控制席判定第 2、3、5 点）：超池审批申请的提交、批准、
 * 驳回、撤回与列表。样板照 {@link RetroIncentiveService}。
 *
 * <p>谁能提：按原改动发起那一步或生效那一步的权限，有其一即可，最高权限都能提——配置类（渠道费、门票综合服务费、赠送权益预估成本及其下线）
 * settlement.config.manage＋平台域，起草人也能提；内部结算价是条目起草人或审批范围内的转正审批人，限平台域；票务三类见 {@link PassPoolOverflowChanges}。
 * 分账方案本身超池走短期经营激励，不收。金额只来自守卫按生效档试算，最高权限提交的直接批准；批准后不自动生效，由被拦的人重做原动作，守卫按批准额放行。
 */
@Service
public class PassPoolOverflowService {

    static final String MANAGE = "settlement.config.manage";
    static final String VIEW = "settlement.config.view";
    /** 改动类型闭集与中文名（V862 chk_ppoa_change_type 同集）。 */
    static final Map<String, String> TYPE_LABELS = new LinkedHashMap<>();

    static {
        TYPE_LABELS.put("channel_fee", "渠道费");
        TYPE_LABELS.put("comprehensive_service_fee", "门票综合服务费");
        TYPE_LABELS.put("pass_gift_cost", "赠送权益预估成本");
        TYPE_LABELS.put("pass_gift_cost_archive", "下线赠送权益预估成本");
        TYPE_LABELS.put("internal_price_item", "内部结算价");
        TYPE_LABELS.put(PassPoolOverflowChanges.RULE_VERSION, "票种规则版本");
        TYPE_LABELS.put(PassPoolOverflowChanges.TYPE_UNARCHIVE, "票种恢复在售");
        TYPE_LABELS.put(PassPoolOverflowChanges.PRICE_RULE_UNARCHIVE, "价格规则恢复在售");
    }

    /** 申请里的一张票在一个综合体：自哪天起、最低实付价、最不利一份池、第一段应分合计、每份超出（分）。 */
    public record PoolOverflowApplicationLine(String schemeVersionId, String ticketTypeId, String ticketName, String projectId,
                                              String projectName, LocalDate fromDate, long lowestPriceCent, long poolCent,
                                              long firstSegmentCent, long excessCent) {
    }

    /** 一份超池审批申请；写到人的带姓名（页面拼「姓名（账号）」，规矩 40），改动内容由后端在落申请时写好（控制席判定第 5 点）。 */
    public record PoolOverflowApplication(String id, String changeType, String changeTypeLabel, String changeId, String changeSummary,
                                          String initiatedBy, String initiatedByName, String reason, String status, long maxExcessCent,
                                          String submittedBy, String submittedByName, Instant submittedAt, String decidedBy,
                                          String decidedByName, Instant decidedAt, String decisionNote, List<PoolOverflowApplicationLine> lines) {
    }

    /** 一项挂起的改动：发起人，与按生效档试出的超池明细（负池照报 409）。 */
    private record Pending(String initiatedBy, Supplier<List<OverflowLine>> trial) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final PassPoolFloorGuard guard;
    private final JdbcSettlementConfigWriteRepository configs;
    private final InternalPriceScope internalPriceScope;
    private final PassPoolOverflowChanges changes;
    private final PassPoolOverflowSummary summaries;
    private final AuthorizationService auth;
    private final IdempotencyService idempotency;
    private final AuditEventService audit;
    private final PiiCipher pii;
    private final SettlementConfigWriteService writeService;

    public PassPoolOverflowService(NamedParameterJdbcTemplate jdbc, PassPoolFloorGuard guard, JdbcSettlementConfigWriteRepository configs,
                                   InternalPriceScope internalPriceScope, PassPoolOverflowChanges changes, PassPoolOverflowSummary summaries,
                                   AuthorizationService auth, IdempotencyService idempotency, AuditEventService audit, PiiCipher pii,
                                   SettlementConfigWriteService writeService) {
        this.jdbc = jdbc;
        this.guard = guard;
        this.configs = configs;
        this.internalPriceScope = internalPriceScope;
        this.changes = changes;
        this.summaries = summaries;
        this.auth = auth;
        this.idempotency = idempotency;
        this.audit = audit;
        this.pii = pii;
        this.writeService = writeService;
    }

    /** 提交：权限、范围与校验在幂等之前；试算不超池 409 POOL_OVERFLOW_APPLICATION_NOT_NEEDED；最高权限提交的直接批准。不拦同一改动重复提交（JDP2-34）。 */
    @Transactional
    public PoolOverflowApplication submit(PoolOverflowApplicationRequest request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求体不能为空");
        }
        String type = requireText(request.changeType(), "change_type");
        String changeId = requireText(request.changeId(), "change_id");
        if ("distribution_scheme".equals(type)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "分账方案本身超池须在转正前提交短期经营激励申请，不能提交超池审批申请");
        }
        if (!TYPE_LABELS.containsKey(type)) {
            throw ApiException.badRequest("VALIDATION_FAILED",
                    "改动类型只能是渠道费、门票综合服务费、赠送权益预估成本及其下线、内部结算价、票种规则版本、票种或价格规则恢复在售");
        }
        String idem = requireText(request.idempotencyKey(), "idempotency_key");
        String reason = requireText(request.reason(), "reason");
        AccessActor actor = auth.currentActor();
        Pending pending = pending(type, changeId, actor);
        String id = idempotency.execute("settlementConfigSubmitPoolOverflowApplication", idem, request, () -> {
            List<OverflowLine> lines = pending.trial().get();
            if (lines.isEmpty()) {
                throw ApiException.conflict("POOL_OVERFLOW_APPLICATION_NOT_NEEDED", "这项改动不会让任何通票超池，不用申请");
            }
            String status = auth.isMasterAuthority(actor) ? "approved" : "pending";
            String landed = guard.record(type, changeId, summaries.of(type, changeId), pending.initiatedBy(), reason, status, actor.id(), idem,
                    lines);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("change_type", type);
            meta.put("change_id", changeId);
            meta.put("max_excess_cent", lines.stream().mapToLong(OverflowLine::excessCent).max().orElse(0L));
            meta.put("status", status);
            audit.recordSuccess("settlement.config.pool_overflow.submitted", MANAGE, PassPoolFloorGuard.TABLE, landed, null, idem, meta);
            return landed;
        }, String.class);
        return find(id);
    }

    private Pending pending(String type, String id, AccessActor actor) {
        switch (type) {
            case "channel_fee", "comprehensive_service_fee", "pass_gift_cost" -> {
                writeService.requireManageRow(type, id);
                SingleRowConfig cfg = SingleRowConfig.fromConfigType(type);
                String drafter = configs.singleRowDraftUpdatedBy(cfg, id);
                if (drafter == null) {
                    throw notPending();
                }
                return new Pending(drafter, () -> guard.overflowsOfConfigRow(cfg, id,
                        () -> configs.scheduleSingleRowDraft(cfg, id, actor.id(), Instant.now())));
            }
            case "pass_gift_cost_archive" -> {
                writeService.requireManageRow("pass_gift_cost", id);
                SingleRowConfig cfg = SingleRowConfig.PASS_GIFT_COST;
                if (jdbc.queryForObject("SELECT count(*) FROM pass_gift_cost_configs WHERE id = :id AND is_draft = FALSE AND status = 'active'",
                        new MapSqlParameterSource("id", id), Integer.class) == 0) {
                    throw notPending();
                }
                return new Pending(actor.id(), () -> guard.overflowsOfConfigRow(cfg, id,
                        () -> configs.softDeleteSingleRow(cfg, id, "超池试算", actor.id(), Instant.now())));
            }
            case "internal_price_item" -> {
                auth.requirePlatformScope();
                CatalogEntryRow draft = configs.findCatalogDraftById(id);
                if (draft == null) {
                    throw notPending();
                }
                String drafter = configs.singleRowDraftUpdatedBy(SingleRowConfig.INTERNAL_PRICE_ITEM, id);
                if (!actor.id().equals(drafter)) {
                    auth.requirePermission(MANAGE);
                    internalPriceScope.requireApprover(draft, actor.id());
                }
                return new Pending(drafter, () -> guard.overflows(null, null,
                        () -> configs.scheduleInternalPriceItemDraft(id, actor.id(), Instant.now())));
            }
            default -> {
                PassPoolOverflowChanges.TicketChange change = changes.resolve(type, id);
                return new Pending(change.initiatedBy(), () -> guard.overflows(null, change.ticketTypeId(), change.replay()));
            }
        }
    }

    /** 批准或驳回：只审待审的；提交人与改动发起人都不能批（最高权限除外）；同一人同一决定重放返回原结果。权限闸在控制器（同短期经营激励）。批准不重放改动。 */
    @Transactional
    public PoolOverflowApplication decide(String id, boolean approve, RetroIncentiveDecisionRequest request, String actorId) {
        String idem = requireText(request == null ? null : request.idempotencyKey(), "idempotency_key");
        Map<String, Object> row = lock(id);
        String decision = approve ? "approved" : "rejected";
        if (!"pending".equals(row.get("status"))) {
            if (decision.equals(row.get("status")) && actorId.equals(row.get("decided_by"))) {
                return find(id);
            }
            throw notPendingConflict(row, "不能再审");
        }
        if ((actorId.equals(row.get("submitted_by")) || actorId.equals(row.get("initiated_by"))) && !auth.isMasterAuthority(auth.currentActor())) {
            throw ApiException.forbidden("SELF_ACTIVATION_FORBIDDEN", "不能审批自己提交或发起的改动的超池审批申请，须另一位有平台审批权限的人审批");
        }
        settle(id, decision, actorId, request.note());
        audit.recordSuccess("settlement.config.pool_overflow." + decision, RetroIncentiveService.APPROVE, PassPoolFloorGuard.TABLE, id, null, idem,
                Map.of("status", decision));
        return find(id);
    }

    /** 撤回（规矩 48）：提交人本人或最高权限；已审批的 409；幂等同提交。 */
    @Transactional
    public PoolOverflowApplication withdraw(String id, RetroIncentiveDecisionRequest request) {
        String idem = requireText(request == null ? null : request.idempotencyKey(), "idempotency_key");
        AccessActor actor = auth.currentActor();
        Map<String, Object> row = lock(id);
        if (!actor.id().equals(row.get("submitted_by")) && !auth.isMasterAuthority(actor)) {
            throw ApiException.forbidden("POOL_OVERFLOW_SUBMITTER_ONLY", "只有提交人本人或最高权限可以撤回");
        }
        idempotency.execute("settlementConfigWithdrawPoolOverflowApplication", idem, request, () -> {
            if (!"pending".equals(row.get("status"))) {
                throw notPendingConflict(row, "不能撤回");
            }
            settle(id, "withdrawn", actor.id(), request.note());
            audit.recordSuccess("settlement.config.pool_overflow.withdrawn", MANAGE, PassPoolFloorGuard.TABLE, id, null, idem,
                    Map.of("status", "withdrawn"));
            return id;
        }, String.class);
        return find(id);
    }

    /**
     * 列表（最近 100 份，可按改动过滤）：持 settlement.config.view＋平台域的按可触及综合体列（各行综合体都可触及）；不持的只列本人提交或发起的（规矩 19）。
     * R1 修复（意见 2；控制席判定第 2、4 点）：带 change_type＋change_id 时，能为这笔改动提交申请的人另看得到这笔改动的全部申请（被拦的终审人据此看到提交人已交的待审）。
     */
    @Transactional(readOnly = true)
    public List<PoolOverflowApplication> list(String changeType, String changeId) {
        AccessActor actor = auth.currentActor();
        String type = trimToNull(changeType);
        String change = trimToNull(changeId);
        boolean viewer = viewer();
        AuthorizationService.ProjectReach reach = viewer ? auth.projectReach(actor, VIEW) : null;
        List<String> ids = jdbc.queryForList("""
                SELECT a.id FROM pass_pool_overflow_applications a
                 WHERE (CAST(:type AS TEXT) IS NULL OR a.change_type = :type) AND (CAST(:change AS TEXT) IS NULL OR a.change_id = :change)
                   AND (a.submitted_by = :me OR a.initiated_by = :me OR :everything OR :submitter
                        OR (:viewer AND NOT EXISTS (SELECT 1 FROM pass_pool_overflow_lines l
                                                     WHERE l.application_id = a.id AND NOT l.project_id = ANY (CAST(:reachable AS TEXT[])))))
                 ORDER BY a.submitted_at DESC, a.id LIMIT 100
                """, new MapSqlParameterSource().addValue("type", type).addValue("change", change)
                .addValue("me", actor.id()).addValue("viewer", viewer)
                .addValue("submitter", type != null && change != null && canSubmit(type, change, actor))
                .addValue("everything", viewer && (reach.platformAdmin() || auth.allowsPlatformScope(actor, VIEW)))
                .addValue("reachable", viewer ? reach.organizationIds().toArray(String[]::new) : new String[0]), String.class);
        return ids.stream().map(this::find).toList();
    }

    private boolean viewer() {
        if (!auth.currentActorHasPermission(VIEW)) {
            return false;
        }
        try {
            auth.requirePlatformScope();
            return true;
        } catch (ApiException merchantOrVendor) {
            return false;
        }
    }

    /** 过得了提交同一道闸（{@link #pending}：只核身份、域与改动仍待生效，不试算）即能为这笔改动提交申请；过不了的不报错，照原规则只见本人的。 */
    private boolean canSubmit(String type, String changeId, AccessActor actor) {
        if (!TYPE_LABELS.containsKey(type)) {
            return false;
        }
        try {
            pending(type, changeId, actor);
            return true;
        } catch (ApiException notThisPerson) {
            return false;
        }
    }

    PoolOverflowApplication find(String id) {
        MapSqlParameterSource params = new MapSqlParameterSource("id", id);
        RetroText text = new RetroText(jdbc.getJdbcTemplate(), pii);
        List<PoolOverflowApplicationLine> lines = jdbc.query("""
                SELECT l.scheme_version_id, l.ticket_type_id, COALESCE(tt.ticket_name, ''), l.project_id, l.from_date, l.lowest_price_cent,
                       l.pool_cent, l.first_segment_cent, l.excess_cent
                  FROM pass_pool_overflow_lines l LEFT JOIN ticket_types tt ON tt.id = l.ticket_type_id
                 WHERE l.application_id = :id ORDER BY l.from_date, l.ticket_type_id, l.project_id
                """, params, (rs, i) -> new PoolOverflowApplicationLine(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                text.project(rs.getString(4)), rs.getObject(5, LocalDate.class), rs.getLong(6), rs.getLong(7), rs.getLong(8), rs.getLong(9)));
        return jdbc.query("SELECT * FROM pass_pool_overflow_applications WHERE id = :id", params, (rs, i) -> {
            String type = rs.getString("change_type");
            String change = rs.getString("change_id");
            String decidedBy = rs.getString("decided_by");
            return new PoolOverflowApplication(rs.getString("id"), type, TYPE_LABELS.get(type), change, rs.getString("change_summary"),
                    rs.getString("initiated_by"), text.person(rs.getString("initiated_by")), rs.getString("reason"), rs.getString("status"),
                    rs.getLong("max_excess_cent"), rs.getString("submitted_by"), text.person(rs.getString("submitted_by")),
                    rs.getTimestamp("submitted_at").toInstant(), decidedBy, decidedBy == null ? null : text.person(decidedBy),
                    rs.getTimestamp("decided_at") == null ? null : rs.getTimestamp("decided_at").toInstant(), rs.getString("decision_note"), lines);
        }).stream().findFirst().orElseThrow(PassPoolOverflowService::notFound);
    }

    private void settle(String id, String status, String actorId, String note) {
        jdbc.update("""
                UPDATE pass_pool_overflow_applications SET status = :status, decided_by = :actor, decided_at = now(), decision_note = :note
                 WHERE id = :id""", new MapSqlParameterSource().addValue("id", id).addValue("status", status).addValue("actor", actorId)
                .addValue("note", trimToNull(note)));
    }

    private Map<String, Object> lock(String id) {
        return jdbc.queryForList("SELECT status, submitted_by, initiated_by, decided_by FROM pass_pool_overflow_applications WHERE id = :id FOR UPDATE",
                new MapSqlParameterSource("id", requireText(id, "id"))).stream().findFirst().orElseThrow(PassPoolOverflowService::notFound);
    }

    static ApiException notPendingConflict(Map<String, Object> row, String what) {
        return ApiException.conflict("INCENTIVE_APPLICATION_NOT_PENDING",
                ("withdrawn".equals(row.get("status")) ? "该申请已撤回，" : "该申请已审批，") + what);
    }

    private static ApiException notPending() {
        return ApiException.badRequest("VALIDATION_FAILED", "这项改动已不在待生效状态");
    }

    private static ApiException notFound() {
        return ApiException.notFound("INCENTIVE_APPLICATION_NOT_FOUND", "超池审批申请不存在");
    }
}
