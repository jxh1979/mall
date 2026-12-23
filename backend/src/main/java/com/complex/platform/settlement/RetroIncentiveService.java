package com.complex.platform.settlement;

// 文件版本：V0.02

import static com.complex.platform.common.Strings.requireText;
import static com.complex.platform.common.Strings.trimToNull;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.Hashing;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroDocument;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroScope;
import com.complex.platform.settlement.SettlementConfigWriteRequests.RetroApplicationRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.RetroIncentiveApplicationRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.RetroIncentiveDecisionRequest;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DH 段第 395 条 E1-RF5 二、E1-R20：追溯激励审批（2026-12-02「给追溯开一种激励审批：申请人填理由、列出多少张要贴多少，有平台审批权限的人批了，
 * 这份追溯才能提；贴的钱由娱乐平台公司出」）。与追溯申请按费种、版本、起止日、勾选综合体五项全同对上（{@link PassPoolRetroGuard}）。
 *
 * <p>审批人取第 75 条激励审批现行取法（settlement.bill.special_approve＋项目之上的平台权限，DEC-R3-2026-08-04-13；BSM:752），不得自批（BSM:576），
 * 最高权限本人提交的直接批准（BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」）。不设有效期（答复没说期限）。
 */
@Service
public class RetroIncentiveService {

    static final String TABLE = "pass_retro_incentive_applications";
    static final String APPROVE = "settlement.bill.special_approve";

    /** 一张要贴多少。 */
    public record RetroIncentiveTicket(String ticketInstanceId, String ticketName, String projectName, long subsidyCent) {
    }

    /** 一份追溯激励申请。 */
    public record RetroIncentiveApplication(String id, String configType, String configId, String feeLabel, String versionLabel,
                                            LocalDate retroFrom, LocalDate retroTo, List<String> projectIds, String reason, int ticketCount,
                                            long subsidyCent, String status, String submittedBy, Instant submittedAt, String decidedBy,
                                            Instant decidedAt, String decisionNote, List<RetroIncentiveTicket> tickets) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final RetroScopes scopes;
    private final PassPoolRetroGuard guard;
    private final AuthorizationService auth;
    private final IdempotencyService idempotency;
    private final AuditEventService audit;

    public RetroIncentiveService(NamedParameterJdbcTemplate jdbc, RetroScopes scopes, PassPoolRetroGuard guard, AuthorizationService auth,
                                 IdempotencyService idempotency, AuditEventService audit) {
        this.jdbc = jdbc;
        this.scopes = scopes;
        this.guard = guard;
        this.auth = auth;
        this.idempotency = idempotency;
        this.audit = audit;
    }

    /** 提交：试算这份追溯里逐张要多贴多少，逐张落、合计落头；最高权限本人提交的直接批准。权限、范围闸在幂等之前。 */
    @Transactional
    public RetroIncentiveApplication submit(RetroIncentiveApplicationRequest request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求体不能为空");
        }
        auth.requirePermission(SettlementConfigRetroService.MANAGE);
        auth.requirePlatformScope();
        String idem = requireText(request.idempotencyKey(), "idempotency_key");
        SettlementConfigRetroRecalculator r = scopes.recalculator(requireText(request.configType(), "config_type"),
                requireText(request.configId(), "config_id"));
        RetroScope scope = scopes.of(new RetroApplicationRequest(idem, request.configType(), request.configId(), request.retroFrom(),
                request.retroTo(), request.projectIds(), null, null, null), r);
        AccessActor actor = auth.currentActor();
        SettlementConfigRetroService.requireReach(auth, actor, scope, SettlementConfigRetroService.MANAGE);
        if (!r.visibleTo(actor, scope.version())) {
            throw SettlementConfigRetroService.outOfScope(RetroScopes.platformWide(scope.version()));
        }
        String reason = requireText(request.reason(), "reason");
        String id = idempotency.execute("settlementConfigSubmitRetroIncentive", idem, request, () -> {
            String landed = "pri_" + Hashing.idempotencyCode(actor.id() + "|" + idem);
            List<RetroDocument> docs = r.documents(scope);
            Map<String, Long> increases = r.poolComponent() == null ? Map.of() : r.poolIncreases(scope, docs);
            PassPoolRetroGuard.Check check = r.poolComponent() == null ? new PassPoolRetroGuard.Check(List.of(), List.of())
                    : guard.check(r.poolComponent(), increases);
            List<String> negatives = PassPoolRetroGuard.negativeSentences(check.negatives());
            if (!negatives.isEmpty()) {
                throw ApiException.conflict("RETRO_NOT_ALLOWED", String.join("；", negatives));
            }
            if (check.overflows().isEmpty()) {
                throw ApiException.conflict("RETRO_INCENTIVE_NOT_NEEDED", "这份追溯不会让任何票超池，不用申请");
            }
            boolean master = auth.isMasterAuthority(actor);
            long total = check.overflows().stream().mapToLong(PassPoolRetroGuard.Overflow::subsidyCent).sum();
            jdbc.update("""
                    INSERT INTO pass_retro_incentive_applications (id, config_type, config_id, retro_from, retro_to, project_ids, reason,
                        ticket_count, subsidy_cent, status, submitted_by, decided_by, decided_at)
                    VALUES (:id, :type, :config, :from, :to, CAST(:projects AS TEXT[]), :reason, :count, :subsidy, :status, :actor,
                            :decided_by, CASE WHEN :master THEN now() END)
                    """, new MapSqlParameterSource().addValue("id", landed).addValue("type", scope.version().configType())
                    .addValue("config", scope.version().configId()).addValue("from", scope.from()).addValue("to", scope.to())
                    .addValue("projects", JdbcSettlementConfigRetroRepository.sortedProjects(scope.projectIds()).toArray(String[]::new))
                    .addValue("reason", reason).addValue("count", check.overflows().size()).addValue("subsidy", total)
                    .addValue("status", master ? "approved" : "pending").addValue("actor", actor.id())
                    .addValue("decided_by", master ? actor.id() : null).addValue("master", master));
            for (PassPoolRetroGuard.Overflow o : check.overflows()) {
                jdbc.update("""
                        INSERT INTO pass_retro_incentive_tickets (application_id, ticket_instance_id, subsidy_cent) VALUES (:app, :ticket, :subsidy)
                        """, new MapSqlParameterSource().addValue("app", landed).addValue("ticket", o.ticketInstanceId())
                        .addValue("subsidy", o.subsidyCent()));
            }
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("config_type", scope.version().configType());
            meta.put("config_id", scope.version().configId());
            meta.put("ticket_count", check.overflows().size());
            meta.put("subsidy_cent", total);
            meta.put("status", master ? "approved" : "pending");
            audit.recordSuccess("settlement.config.retro_incentive.submitted", SettlementConfigRetroService.MANAGE, TABLE, landed, null, idem, meta);
            return landed;
        }, String.class);
        return find(id);
    }

    /** 批准或驳回：只审待审的；不得自批（最高权限除外）；同一人同一决定重放返回原结果。权限闸在控制器（与第 75 条同一取法）。 */
    @Transactional
    public RetroIncentiveApplication decide(String id, boolean approve, RetroIncentiveDecisionRequest request, String actorId) {
        String idem = requireText(request == null ? null : request.idempotencyKey(), "idempotency_key");
        Map<String, Object> row = lock(id);
        String decision = approve ? "approved" : "rejected";
        if (!"pending".equals(row.get("status"))) {
            if (decision.equals(row.get("status")) && actorId.equals(row.get("decided_by"))) {
                return find(id);
            }
            throw PassPoolOverflowService.notPendingConflict(row, "不能再审");
        }
        if (actorId.equals(row.get("submitted_by")) && !auth.isMasterAuthority(auth.currentActor())) {
            throw ApiException.forbidden("SELF_ACTIVATION_FORBIDDEN", "不能审批自己提交的追溯激励申请，须另一位有平台审批权限的人审批");
        }
        return settle(id, decision, actorId, request.note(), APPROVE, idem);
    }

    /**
     * 第十八批 EN 段第 713 条（规矩 48「送审的申请没批的能撤回」；同 {@link PassPoolOverflowService#withdraw}）：提交人本人或最高权限撤回待审的申请，不认权限码；
     * 已审批的 409；同一人重放返回原结果。
     */
    @Transactional
    public RetroIncentiveApplication withdraw(String id, RetroIncentiveDecisionRequest request) {
        String idem = requireText(request == null ? null : request.idempotencyKey(), "idempotency_key");
        AccessActor actor = auth.currentActor();
        Map<String, Object> row = lock(id);
        if (!actor.id().equals(row.get("submitted_by")) && !auth.isMasterAuthority(actor)) {
            throw ApiException.forbidden("INCENTIVE_SUBMITTER_ONLY", "只有提交人本人或最高权限可以撤回");
        }
        if (!"pending".equals(row.get("status"))) {
            if ("withdrawn".equals(row.get("status")) && actor.id().equals(row.get("decided_by"))) {
                return find(id);
            }
            throw PassPoolOverflowService.notPendingConflict(row, "不能撤回");
        }
        return settle(id, "withdrawn", actor.id(), request.note(), SettlementConfigRetroService.MANAGE, idem);
    }

    private Map<String, Object> lock(String id) {
        return jdbc.queryForList("SELECT status, submitted_by, decided_by FROM pass_retro_incentive_applications WHERE id = :id FOR UPDATE",
                new MapSqlParameterSource("id", requireText(id, "id"))).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("INCENTIVE_APPLICATION_NOT_FOUND", "追溯激励申请不存在"));
    }

    private RetroIncentiveApplication settle(String id, String status, String actorId, String note, String permission, String idem) {
        jdbc.update("""
                UPDATE pass_retro_incentive_applications SET status = :s, decided_by = :actor, decided_at = now(), decision_note = :note WHERE id = :id
                """, new MapSqlParameterSource().addValue("id", id).addValue("s", status).addValue("actor", actorId)
                .addValue("note", trimToNull(note)));
        audit.recordSuccess("settlement.config.retro_incentive." + status, permission, TABLE, id, null, idem, Map.of("status", status));
        return find(id);
    }

    /** 列表：按范围过滤（同追溯申请列表，过滤在 SQL 里），最近 100 份。 */
    @Transactional(readOnly = true)
    public List<RetroIncentiveApplication> list() {
        auth.requirePermission(SettlementConfigRetroService.VIEW);
        auth.requirePlatformScope();
        AccessActor actor = auth.currentActor();
        AuthorizationService.ProjectReach reach = auth.projectReach(actor, SettlementConfigRetroService.VIEW);
        List<String> ids = jdbc.queryForList("""
                SELECT id FROM pass_retro_incentive_applications
                 WHERE :everything OR project_ids <@ CAST(:reachable AS TEXT[])
                 ORDER BY submitted_at DESC, id LIMIT 100
                """, new MapSqlParameterSource().addValue("everything", reach.platformAdmin()
                        || auth.allowsPlatformScope(actor, SettlementConfigRetroService.VIEW))
                .addValue("reachable", reach.organizationIds().toArray(String[]::new)), String.class);
        return ids.stream().map(this::find).toList();
    }

    RetroIncentiveApplication find(String id) {
        List<RetroIncentiveTicket> tickets = jdbc.query("""
                SELECT t.ticket_instance_id, COALESCE(tt.ticket_name, ''), COALESCE(p.name, ''), t.subsidy_cent
                  FROM pass_retro_incentive_tickets t
                  LEFT JOIN pass_pool_snapshots s ON s.ticket_instance_id = t.ticket_instance_id
                  LEFT JOIN ticket_types tt ON tt.id = s.ticket_type_id
                  LEFT JOIN projects p ON p.id = s.project_id
                 WHERE t.application_id = :id ORDER BY t.ticket_instance_id
                """, new MapSqlParameterSource("id", id),
                (rs, i) -> new RetroIncentiveTicket(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4)));
        return jdbc.query("SELECT * FROM pass_retro_incentive_applications WHERE id = :id", new MapSqlParameterSource("id", id), (rs, i) -> {
            String type = rs.getString("config_type");
            String config = rs.getString("config_id");
            SettlementConfigRetroRecalculator r = scopes.recalculator(type, config);
            var version = r.version(config);
            return new RetroIncentiveApplication(rs.getString("id"), type, config, r.feeLabel(), version == null ? "" : version.summary(),
                    rs.getDate("retro_from").toLocalDate(), rs.getDate("retro_to").toLocalDate(),
                    new ArrayList<>(Arrays.asList((String[]) rs.getArray("project_ids").getArray())), rs.getString("reason"),
                    rs.getInt("ticket_count"), rs.getLong("subsidy_cent"), rs.getString("status"), rs.getString("submitted_by"),
                    rs.getTimestamp("submitted_at").toInstant(), rs.getString("decided_by"),
                    rs.getTimestamp("decided_at") == null ? null : rs.getTimestamp("decided_at").toInstant(), rs.getString("decision_note"),
                    tickets);
        }).stream().findFirst().orElseThrow(() -> ApiException.notFound("INCENTIVE_APPLICATION_NOT_FOUND", "追溯激励申请不存在"));
    }
}
