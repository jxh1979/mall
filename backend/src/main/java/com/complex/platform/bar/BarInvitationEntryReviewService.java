package com.complex.platform.bar;

// 文件版本：V0.01

import static com.complex.platform.common.Strings.requireText;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import com.complex.platform.gate.GuardedAction;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EI 段第 742 条（BSM:1037「该订台最终未开台的……已入场的被邀请人保留入场记录并转异常复核，系统不自动向其补收票款，也不撤销其与本次订台
 * 无关的其他入场资格」；ENUM:221 异常单据由主管「更正后恢复」或「作废并冲正」二选一，填写原因并留痕）：权限与范围同酒吧账单异常处置
 * （{@link BarBillAnomalyService#requireResolveScope}）。凭邀请入场没有收款、没有扣次，两种结论都只记处置人、原因、时间。
 */
@Service
public class BarInvitationEntryReviewService {

    static final String RESOLVE = "bar.bill.anomaly.resolve";
    private static final String MEMBER = "bar_reservation_invitation_member";
    private static final String RESOLVE_FAILED = "bar.invitation_entry_review.resolve_failed";

    /** 待复核一行：isHolder 为订台人本人；reviewCause 为没开台的原因（cancelled／timeout_released／arrived_min_spend_not_met）。 */
    public record EntryReview(String memberId, String reservationId, String barName, String tableName, boolean isHolder, String maskedPhone,
            Instant enteredAt, String reviewCause) {
    }

    public record ReviewResolution(String memberId, String resolution) {
    }

    private final JdbcTemplate jdbc;
    private final AuthorizationService authorization;
    private final AuditEventService audit;
    private final AuditedOperationExecutor operations;

    public BarInvitationEntryReviewService(JdbcTemplate jdbc, AuthorizationService authorization, AuditEventService audit,
            AuditedOperationExecutor operations) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.audit = audit;
        this.operations = operations;
    }

    /** 订台没开成台：已进场的成员（含订台人）转待复核，入场状态与时间不动。与取消、释放同一事务。 */
    void raise(String reservationId, String cause, String idempotencyKey) {
        int entered = jdbc.update("""
                UPDATE bar_reservation_invitation_members SET review_status = 'pending', review_cause = ?, updated_at = now()
                 WHERE reservation_id = ? AND status = 'entered'""", cause, reservationId);
        if (entered > 0) {
            audit.recordSuccess("bar.invitation_entry_review.raised", "bar.reservation.manage", "bar_reservation", reservationId, null,
                    idempotencyKey, Map.of("entered_count", entered, "review_cause", cause));
        }
    }

    /** 本人可处置范围内的待复核名单。 */
    public PageResponse<EntryReview> list() {
        return operations.readPage(AuditedOperation.of("bar.invitation_entry_review.viewed", "bar.invitation_entry_review.view_failed",
                RESOLVE, MEMBER), () -> {
            Optional<String> merchant = authorization.currentMerchantIdQuietly();
            AuthorizationService.ProjectReach reach = authorization.projectReach(authorization.currentActor(), RESOLVE);
            List<EntryReview> rows = new ArrayList<>();
            jdbc.query("""
                    SELECT m.id, m.reservation_id, m.is_holder, m.entered_at, m.review_cause, r.merchant_id, b.project_id, b.merchant_name,
                           t.table_name, c.masked_phone
                      FROM bar_reservation_invitation_members m
                      JOIN bar_reservations r ON r.id = m.reservation_id
                      JOIN merchants b ON b.id = r.bar_id
                      LEFT JOIN bar_tables t ON t.id = r.table_id
                      LEFT JOIN customers c ON c.id = m.member_customer_id
                     WHERE m.review_status = 'pending'
                     ORDER BY m.entered_at, m.id""", rs -> {
                String project = rs.getString("project_id");
                String owner = rs.getString("merchant_id");
                if (merchant.map(id -> id.equals(owner)).orElseGet(() -> reach.covers(project))) {
                    rows.add(new EntryReview(rs.getString("id"), rs.getString("reservation_id"), rs.getString("merchant_name"),
                            rs.getString("table_name"), rs.getBoolean("is_holder"), rs.getString("masked_phone"),
                            rs.getTimestamp("entered_at").toInstant(), rs.getString("review_cause")));
                }
            });
            return rows;
        });
    }

    @GuardedAction(capability = RESOLVE)
    @Transactional
    public ReviewResolution resolve(String memberId, BarBillAnomalyResolveRequest request) {
        // 范围闸在幂等之前（同一幂等键重放也要再过）
        operations.recordingFailure(RESOLVE_FAILED, RESOLVE, MEMBER, memberId, request.idempotencyKey(), () -> requireScope(memberId));
        Map<String, Object> detail = new LinkedHashMap<>();
        return operations.executeWrite("resolveBarInvitationEntryReview:" + memberId, request.idempotencyKey(), request, ReviewResolution.class,
                AuditedOperation.of("bar.invitation_entry_review.resolved", RESOLVE_FAILED, RESOLVE, MEMBER), () -> {
                    String resolution = requireText(request.resolution(), "resolution");
                    if (!BarBillAnomalyService.RESOLUTIONS.contains(resolution)) {
                        throw ApiException.badRequest("VALIDATION_FAILED", "处置方式只能是更正后恢复或作废并冲正");
                    }
                    String reason = requireText(request.reason(), "reason");
                    if (jdbc.update("""
                            UPDATE bar_reservation_invitation_members
                               SET review_status = ?, review_reason = ?, reviewed_by = ?, reviewed_at = now(), updated_at = now()
                             WHERE id = ? AND review_status = 'pending'""", resolution, reason, authorization.currentActor().id(), memberId) == 0) {
                        throw ApiException.conflict("BAR_INVITATION_ENTRY_NOT_PENDING", "这条入场记录没有待复核或已处置，请刷新后再看");
                    }
                    detail.put("resolution", resolution);
                    detail.put("reason", reason);
                    return new ReviewResolution(memberId, resolution);
                }, ignored -> memberId, detail);
    }

    private Void requireScope(String memberId) {
        Map<String, Object> bar = jdbc.queryForList("""
                SELECT r.merchant_id, b.project_id
                  FROM bar_reservation_invitation_members m
                  JOIN bar_reservations r ON r.id = m.reservation_id
                  JOIN merchants b ON b.id = r.bar_id
                 WHERE m.id = ?""", memberId).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("BAR_INVITATION_MEMBER_NOT_FOUND", "入场记录不存在"));
        Optional<String> merchant = authorization.currentMerchantIdQuietly();
        if (merchant.isPresent()) {
            if (!merchant.get().equals(bar.get("merchant_id"))) {
                throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "无权操作其他商户的数据");
            }
        } else if (!authorization.canReachProject(authorization.currentActor(), (String) bar.get("project_id"), RESOLVE)) {
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "无权处置其他综合体酒吧的入场复核");
        }
        return null;
    }
}
