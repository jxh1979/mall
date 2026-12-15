package com.complex.platform.settlement;

// 文件版本：V0.01

import static com.complex.platform.common.Strings.requireText;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.settlement.JdbcSettlementConfigWriteRepository.SingleRowConfig;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DS 段第 729 条 729-R1、729-R3（规矩 48「送审的申请没批的能撤回：申请人自己撤回，审批人那边的单子一并撤掉；已批未执行的不点执行即可、不设期限；
 * 执行完不能撤」；2026-12-15 18DS 控制席判定第 3、4 点：撤回＝起草人本人或最高权限作废自己没批的草案，挂着的复核单、超池申请、首次激励申请一并记「已撤回」，
 * 已批准待生效的不能撤；JDS-28 只限起草人本人或最高权限；JDS-29 不填理由、不另发通知，只留审计；JDS-32 激励申请写明「方案草案已撤回」）：
 * 结算配置中心待复核草案撤回。配置草案行下线（腾出草案槽，可再提交）、不动生效行；通票分账方案草案记已撤回。
 * 与「下线」不同：下线是让另一位有权限的同事把配置下线、须换人；撤回只作废自己没批的草案。
 */
@Service
public class ConfigDraftWithdrawService {

    /** 512-R1 配置类超池申请的改动类型：撤这几类草案时，挂在该草案上的待审超池申请一并撤回。 */
    private static final Set<String> POOL_TYPES = Set.of("channel_fee", "comprehensive_service_fee", "pass_gift_cost", "internal_price_item");

    private final NamedParameterJdbcTemplate jdbc;
    private final AuthorizationService auth;
    private final SupervisorReviewService reviews;
    private final AuditEventService audit;

    public ConfigDraftWithdrawService(NamedParameterJdbcTemplate jdbc, AuthorizationService auth, SupervisorReviewService reviews,
                                      AuditEventService audit) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.reviews = reviews;
        this.audit = audit;
    }

    /** 撤回请求：不填理由（JDS-29），幂等键只记进审计。 */
    public record WithdrawRequest(String idempotencyKey) {
    }

    /**
     * configType 同转正泛化的配置组码，另收 distribution_scheme（通票分账方案草案）；rank_tiers 撤该草案行所在范围的整套草案梯；
     * high_value_threshold 一并撤掉最高权限审批单。草案不存在、已批准或已撤 400 DRAFT_NOT_WITHDRAWABLE；不是起草人也不是最高权限 403 DRAFT_DRAFTER_ONLY。
     */
    @Transactional
    public void withdraw(String configType, String id, WithdrawRequest request, String actorId) {
        String type = requireText(configType, "config_type");
        String draftId = requireText(id, "id");
        String table = switch (type) {
            case "distribution_scheme" -> "ticket_distribution_scheme_versions";
            case "revenue_stream_attribution" -> "revenue_stream_attribution";
            case "attribution_rule" -> "merchant_revenue_attribution_rules";
            case "rank_tiers" -> "ticket_distribution_rank_tiers";
            default -> SingleRowConfig.fromConfigType(type).table();
        };
        MapSqlParameterSource p = new MapSqlParameterSource("id", draftId).addValue("actor", actorId).addValue("type", type);
        Map<String, Object> draft = jdbc.queryForList("distribution_scheme".equals(type)
                ? "SELECT drafted_by AS drafter, NULL AS review_id, NULL AS project_id FROM " + table + " WHERE id = :id AND status = 'draft' FOR UPDATE"
                : "SELECT updated_by AS drafter, " + ("high_value_threshold".equals(type) ? "review_id" : "NULL AS review_id")
                        + ", " + ("rank_tiers".equals(type) ? "project_id" : "NULL AS project_id")
                        + " FROM " + table + " WHERE id = :id AND is_draft = TRUE AND status = 'active' FOR UPDATE", p)
                .stream().findFirst().orElseThrow(() -> ApiException.badRequest("DRAFT_NOT_WITHDRAWABLE", "草案不存在、已批准或已撤掉"));
        if (!actorId.equals(draft.get("drafter")) && !auth.isMasterAuthority(auth.currentActor())) {
            throw ApiException.forbidden("DRAFT_DRAFTER_ONLY", "只有起草人本人或最高权限可以撤掉这份草案");
        }
        List<String> applications = List.of();
        switch (type) {
            case "distribution_scheme" -> {
                jdbc.update("UPDATE ticket_distribution_scheme_versions SET status = 'withdrawn' WHERE id = :id AND status = 'draft'", p);
                applications = jdbc.queryForList("""
                        UPDATE pass_incentive_applications SET status = 'withdrawn', decided_by = :actor, decided_at = now(), decision_note = '方案草案已撤回'
                         WHERE scheme_version_id = :id AND status = 'pending' RETURNING id""", p, String.class);
            }
            case "rank_tiers" -> jdbc.update("""
                    UPDATE ticket_distribution_rank_tiers SET status = 'inactive', updated_at = now()
                     WHERE is_draft = TRUE AND status = 'active' AND project_id IS NOT DISTINCT FROM CAST(:project_id AS VARCHAR)""",
                    p.addValue("project_id", draft.get("project_id")));
            default -> {
                if ("high_value_threshold".equals(type)) {
                    reviews.cancelPendingReview((String) draft.get("review_id"), actorId, "高价值判定阈值调整已撤回", true);
                }
                jdbc.update("UPDATE " + table + " SET status = 'inactive' WHERE id = :id AND is_draft = TRUE AND status = 'active'", p);
                if (POOL_TYPES.contains(type)) {
                    applications = jdbc.queryForList("""
                            UPDATE pass_pool_overflow_applications SET status = 'withdrawn', decided_by = :actor, decided_at = now(),
                                   decision_note = '配置草案已撤回'
                             WHERE change_type = :type AND change_id = :id AND status = 'pending' RETURNING id""", p, String.class);
                }
            }
        }
        audit.recordSuccess("settlement.config.draft.withdrawn", "settlement.config.manage", type, draftId, null,
                request == null ? null : request.idempotencyKey(),
                Map.of("config_group", type, "reason", "起草人撤回", "withdrawn_applications", String.join(",", applications)));
    }
}
