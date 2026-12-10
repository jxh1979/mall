package com.complex.platform.settlement;

// 文件版本：V0.01

import static com.complex.platform.common.Strings.requireText;
import static com.complex.platform.common.jdbc.JdbcTimestamps.nullableInstant;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.governance.review.SupervisorReviewDecisionRecord;
import com.complex.platform.governance.review.SupervisorReviewEvaluateRequest;
import com.complex.platform.governance.review.SupervisorReviewRepository;
import com.complex.platform.governance.review.SupervisorReviewService;
import java.math.BigDecimal;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DN 段第 696 条 696-R1 控制席判定第 4 点（JDN2-36；规矩 32「登记错了：主管可以修改」、规矩 53「办理人填理由、直接上级批准后撤销该笔」、
 * 规矩 14「重要动作填理由并审批，批准人取提交人直接上级」、规矩 3 最高权限「不需要任何人批准，可以直接操作」；PGM:302「平台必须原样保存依法形成的涉税结果」）：
 * 已开票、已红冲行登记的发票号与金额、税额录错的改正。写法照柜台充值录错撤销（{@code StoredValueCounterTopupReversalService}）：
 * <ul>
 *   <li>改哪一次登记由请求体 registration 选：issued 改蓝字票登记（发票号、实际开票金额、实际税额），reversed 改红字票登记（红字发票号、红冲金额、红冲税额）；已开票行只能改蓝字票登记，已红冲行两次都可改，不填按该行当前状态；新值同登记时一样校验。</li>
 *   <li>提交即进统一审批（策略 one_level_up，链上只有申请人的直接上级），没有直接上级的不建单（409）；最高权限本人申请即改正、不建复核单。</li>
 *   <li>批准即在同一事务内改正；改前改后都记在改正申请里并留痕（事件挂该开票行）。驳回只结案、可重新申请；批准前申请人或最高权限可撤回（规矩 48，复核单一并撤掉）。</li>
 *   <li>同一行同时只能有一个待审申请（开票行行锁串行，V860 部分唯一索引兜底）。</li>
 * </ul>
 */
@Service
public class SettlementInvoiceCorrectionService {

    static final String ACTION = "settlement.invoice.registration_correction";
    static final String OBJECT = "settlement_invoice_correction";
    private static final String PERMISSION = "settlement.invoice.manage";
    private static final String BUSINESS_TYPE = "settlement_invoice_item";
    private static final String EVENT = "settlement.invoice.";
    private static final String SELECT = "SELECT id, item_id, registration, before_invoice_no, before_invoice_amount_cent, before_invoice_tax_cent, after_invoice_no,"
            + " after_invoice_amount_cent, after_invoice_tax_cent, reason, status, requested_by, review_id, decided_by, decided_at, created_at"
            + " FROM settlement_invoice_corrections";
    // 两次登记的三项都取，按所选登记用其中一组（R1 意见 4）。
    private static final String ITEM = """
            SELECT id, project_id, status, subject_name, period_start, invoice_no, actual_amount_cent, actual_tax_cent,
                   red_invoice_no, reversed_amount_cent, reversed_tax_cent
              FROM settlement_invoice_items WHERE id = ? FOR UPDATE""";
    private static final List<String> REGISTRATIONS = List.of("issued", "reversed");

    /**
     * 改正请求（蛇形键）：理由与改后的发票号、金额、税额都必填；registration 选改哪一次登记——issued 蓝字票登记、reversed 红字票登记（填红字票的号与负数
     * 金额、税额）。已开票行只能改蓝字票登记，已红冲行两次都可改，不填按该行当前状态（第十八批 DN 段 R1 意见 4）。
     */
    public record CorrectionRequest(String idempotencyKey, String reason, String invoiceNo, Long invoiceAmountCent, Long invoiceTaxCent,
            String registration) {
    }

    /** 撤回请求（幂等键必填）。 */
    public record WithdrawRequest(String idempotencyKey) {
    }

    /** 一条改正申请：registration 为 issued（已开票登记）或 reversed（已红冲登记），改前改后各三项。 */
    public record Correction(String id, String itemId, String registration, String beforeInvoiceNo, Long beforeInvoiceAmountCent, Long beforeInvoiceTaxCent,
            String afterInvoiceNo, long afterInvoiceAmountCent, long afterInvoiceTaxCent, String reason, String status, String requestedBy, String reviewId,
            String decidedBy, Instant decidedAt, Instant createdAt) {
    }

    /** 开票行与所选那次登记（registration）的三项。 */
    private record Item(String id, String projectId, String status, String registration, String subjectName, LocalDate periodStart, String invoiceNo,
            Long amountCent, Long taxCent) {
    }

    private final JdbcTemplate jdbc;
    private final AuthorizationService auth;
    private final IdempotencyService idempotency;
    private final SupervisorReviewService reviews;
    private final SupervisorReviewRepository reviewRepository;
    private final AuditEventService audit;

    public SettlementInvoiceCorrectionService(JdbcTemplate jdbc, AuthorizationService auth, IdempotencyService idempotency,
            SupervisorReviewService reviews, SupervisorReviewRepository reviewRepository, AuditEventService audit) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.idempotency = idempotency;
        this.reviews = reviews;
        this.reviewRepository = reviewRepository;
        this.audit = audit;
    }

    /** 申请改正该行的登记；普通账号进直接上级复核，最高权限本人当场改正。 */
    @Transactional
    public Correction request(String itemId, CorrectionRequest body) {
        auth.requirePermission(PERMISSION);
        auth.requirePlatformScope();
        if (body == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
        }
        return idempotency.execute("requestSettlementInvoiceCorrection:" + itemId, body.idempotencyKey(), body,
                () -> submit(itemId, body), Correction.class);
    }

    private Correction submit(String itemId, CorrectionRequest body) {
        String reason = requireText(body.reason(), "reason").trim();
        if (reason.length() > 500) {
            throw ApiException.badRequest("VALIDATION_FAILED", "理由不能超过 500 字");
        }
        if (body.registration() != null && !REGISTRATIONS.contains(body.registration())) {
            throw ApiException.badRequest("VALIDATION_FAILED", "改正的登记只能选蓝字票登记（issued）或红字票登记（reversed）");
        }
        Item item = jdbc.query(ITEM, (rs, n) -> item(rs, body.registration()), itemId).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("INVOICE_ITEM_NOT_FOUND", "开票清单条目不存在:" + itemId));
        if (!REGISTRATIONS.contains(item.status())) {
            throw ApiException.conflict("INVOICE_CORRECTION_NOT_REGISTERED", "只有已开票、已红冲的行可以改正登记");
        }
        if ("issued".equals(item.status()) && "reversed".equals(item.registration())) {
            throw ApiException.badRequest("VALIDATION_FAILED", "已开票的行还没有红字票登记，只能改正蓝字票登记");
        }
        SettlementInvoiceService.requirePlatformResult(item.registration(), body.invoiceNo(), body.invoiceAmountCent(), body.invoiceTaxCent());
        if (jdbc.queryForObject("SELECT count(*) FROM settlement_invoice_corrections WHERE item_id = ? AND status = 'pending_approval'",
                Integer.class, itemId) > 0) {
            throw ApiException.conflict("INVOICE_CORRECTION_PENDING", "该行已有待审批的改正申请");
        }
        String id = "sic_" + UUID.randomUUID().toString().replace("-", "");
        String invoiceNo = body.invoiceNo().trim();
        AccessActor actor = auth.currentActor();
        Timestamp now = Timestamp.from(Instant.now());
        if (auth.isMasterAuthority(actor)) {
            // 规矩 3：最高权限本人申请即改正，不进审批。
            insert(id, item, invoiceNo, body, reason, "approved", actor.id(), null, actor.id(), now);
            apply(item.id(), item.registration(), invoiceNo, body.invoiceAmountCent(), body.invoiceTaxCent());
            Correction saved = find(id);
            audit.recordSuccess(EVENT + "corrected", PERMISSION, BUSINESS_TYPE, item.id(), null, body.idempotencyKey(),
                    metadata(saved, Map.of("master_self_initiated", true)));
            return saved;
        }
        // 审批链只有直接上级一个节点：没有直接上级就无人可批，不建单（同柜台充值录错撤销）。
        if (reviewRepository.findDirectSuperior(actor.id()).filter(superior -> !superior.equals(actor.id())).isEmpty()) {
            throw ApiException.conflict("INVOICE_CORRECTION_NO_APPROVER", "你没有直接上级，改正申请无人审批");
        }
        String reviewId = reviews.evaluate(new SupervisorReviewEvaluateRequest(body.idempotencyKey() + ":review", reason, List.of(), ACTION, OBJECT,
                id, null, summary(item, invoiceNo, body.invoiceAmountCent(), body.invoiceTaxCent(), reason), null, List.of())).reviewId();
        insert(id, item, invoiceNo, body, reason, "pending_approval", actor.id(), reviewId, null, now);
        Correction saved = find(id);
        audit.recordSuccess(EVENT + "correction_requested", PERMISSION, BUSINESS_TYPE, item.id(), null, body.idempotencyKey(),
                metadata(saved, Map.of("review_id", reviewId)));
        return saved;
    }

    /** 规矩 48：申请人本人（或最高权限）撤回该行待审批的改正申请，复核单一并撤掉（锁序复核单→申请行，同审批回写）；登记不动。 */
    @Transactional
    public Correction withdraw(String itemId, WithdrawRequest body) {
        auth.requirePermission(PERMISSION);
        auth.requirePlatformScope();
        return idempotency.execute("withdrawSettlementInvoiceCorrection:" + itemId, body == null ? null : body.idempotencyKey(), body, () -> {
            Correction pending = jdbc.query(SELECT + " WHERE item_id = ? AND status = 'pending_approval'", this::map, itemId).stream().findFirst()
                    .orElseThrow(() -> ApiException.notFound("INVOICE_CORRECTION_NOT_FOUND", "该行没有待审批的改正申请"));
            AccessActor actor = auth.currentActor();
            if (!actor.id().equals(pending.requestedBy()) && !auth.isMasterAuthority(actor)) {
                throw ApiException.forbidden("INVOICE_CORRECTION_NOT_REQUESTER", "只有申请人本人或最高权限能撤回这条改正申请");
            }
            reviews.cancelPendingReview(pending.reviewId(), actor.id(), "开票登记改正申请已撤回", true);
            if (jdbc.update("UPDATE settlement_invoice_corrections SET status = 'withdrawn', decided_by = ?, decided_at = ?"
                    + " WHERE id = ? AND status = 'pending_approval'", actor.id(), Timestamp.from(Instant.now()), pending.id()) == 0) {
                throw ApiException.conflict("INVOICE_CORRECTION_NOT_PENDING", "只有待审批的改正申请可以撤回");
            }
            Correction saved = find(pending.id());
            audit.recordSuccess(EVENT + "correction_withdrawn", PERMISSION, BUSINESS_TYPE, itemId, null, body.idempotencyKey(),
                    metadata(saved, Map.of("review_id", pending.reviewId())));
            return saved;
        }, Correction.class);
    }

    /** 审批定案回写：批准即在同一事务内改正该行登记；驳回只结案。 */
    @EventListener
    @Transactional
    public void decided(SupervisorReviewDecisionRecord d) {
        if (!ACTION.equals(d.actionType()) || !OBJECT.equals(d.objectType()) || !List.of("approved", "rejected").contains(d.reviewStatus())) {
            return;
        }
        Correction pending = jdbc.query(SELECT + " WHERE review_id = ? AND status = 'pending_approval' FOR UPDATE", this::map, d.reviewId())
                .stream().findFirst().orElse(null);
        if (pending == null) {
            return;
        }
        String reviewer = auth.currentActor().id();
        boolean approved = "approved".equals(d.reviewStatus());
        if (approved) {
            apply(pending.itemId(), pending.registration(), pending.afterInvoiceNo(), pending.afterInvoiceAmountCent(), pending.afterInvoiceTaxCent());
        }
        jdbc.update("UPDATE settlement_invoice_corrections SET status = ?, decided_by = ?, decided_at = ? WHERE id = ?",
                d.reviewStatus(), reviewer, Timestamp.from(Instant.now()), pending.id());
        audit.recordSuccess(approved ? EVENT + "corrected" : EVENT + "correction_rejected", PERMISSION, BUSINESS_TYPE, pending.itemId(), null, null,
                metadata(find(pending.id()), Map.of("review_id", d.reviewId())));
    }

    /** 改正该行的一次登记：已开票登记改发票号与实际开票金额、税额，已红冲登记改红字发票号与红冲金额、税额。 */
    private void apply(String itemId, String registration, String invoiceNo, long amountCent, long taxCent) {
        jdbc.update("issued".equals(registration)
                        ? "UPDATE settlement_invoice_items SET invoice_no = ?, actual_amount_cent = ?, actual_tax_cent = ? WHERE id = ?"
                        : "UPDATE settlement_invoice_items SET red_invoice_no = ?, reversed_amount_cent = ?, reversed_tax_cent = ? WHERE id = ?",
                invoiceNo, amountCent, taxCent, itemId);
    }

    private void insert(String id, Item item, String invoiceNo, CorrectionRequest body, String reason, String status, String actor, String reviewId,
            String decidedBy, Timestamp now) {
        jdbc.update("""
                INSERT INTO settlement_invoice_corrections (id, item_id, project_id, registration, before_invoice_no, before_invoice_amount_cent, before_invoice_tax_cent,
                    after_invoice_no, after_invoice_amount_cent, after_invoice_tax_cent, reason, status, requested_by, review_id, decided_by, decided_at, created_at)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)
                """, id, item.id(), item.projectId(), item.registration(), item.invoiceNo(), item.amountCent(), item.taxCent(), invoiceNo, body.invoiceAmountCent(),
                body.invoiceTaxCent(), reason, status, actor, reviewId, decidedBy, decidedBy == null ? null : now, now);
    }

    /** 复核摘要：开票主体、结算月、改哪一次登记、改前改后各三项与理由。 */
    private static String summary(Item item, String invoiceNo, long amountCent, long taxCent, String reason) {
        boolean issued = "issued".equals(item.registration());
        return "改正开票登记：" + (item.subjectName() == null ? "（归属未配置）" : item.subjectName()) + " " + item.periodStart().toString().substring(0, 7)
                + " 开票行 " + item.id() + " 的" + (issued ? "已开票登记——发票号 " : "已红冲登记——红字发票号 ") + item.invoiceNo() + " → " + invoiceNo
                + (issued ? "，实际开票金额 " : "，红冲金额 ") + yuan(item.amountCent()) + " → " + yuan(amountCent) + " 元"
                + (issued ? "，实际税额 " : "，红冲税额 ") + yuan(item.taxCent()) + " → " + yuan(taxCent) + " 元；理由：" + reason;
    }

    private static String yuan(Long cent) {
        return cent == null ? "—" : BigDecimal.valueOf(cent, 2).toPlainString();
    }

    private static Map<String, Object> metadata(Correction c, Map<String, Object> extra) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("correction_id", c.id());
        metadata.put("registration", c.registration());
        metadata.put("before_invoice_no", c.beforeInvoiceNo());
        metadata.put("before_invoice_amount_cent", c.beforeInvoiceAmountCent());
        metadata.put("before_invoice_tax_cent", c.beforeInvoiceTaxCent());
        metadata.put("after_invoice_no", c.afterInvoiceNo());
        metadata.put("after_invoice_amount_cent", c.afterInvoiceAmountCent());
        metadata.put("after_invoice_tax_cent", c.afterInvoiceTaxCent());
        metadata.put("reason", c.reason());
        metadata.put("decided_by", c.decidedBy());
        metadata.putAll(extra);
        metadata.values().removeIf(java.util.Objects::isNull); // 留痕载荷不收空值（AuditEventService 用 Map.copyOf）
        return metadata;
    }

    private Correction find(String id) {
        return jdbc.query(SELECT + " WHERE id = ?", this::map, id).getFirst();
    }

    private Correction map(ResultSet rs, int n) throws SQLException {
        return new Correction(rs.getString("id"), rs.getString("item_id"), rs.getString("registration"), rs.getString("before_invoice_no"),
                rs.getObject("before_invoice_amount_cent", Long.class), rs.getObject("before_invoice_tax_cent", Long.class), rs.getString("after_invoice_no"),
                rs.getLong("after_invoice_amount_cent"), rs.getLong("after_invoice_tax_cent"), rs.getString("reason"), rs.getString("status"),
                rs.getString("requested_by"), rs.getString("review_id"), rs.getString("decided_by"), nullableInstant(rs, "decided_at"),
                nullableInstant(rs, "created_at"));
    }

    /** registration 为空按该行当前状态（已红冲行改红字票登记，其余改蓝字票登记）。 */
    private static Item item(ResultSet rs, String registration) throws SQLException {
        String status = rs.getString("status");
        String reg = registration == null ? ("reversed".equals(status) ? "reversed" : "issued") : registration;
        boolean red = "reversed".equals(reg);
        return new Item(rs.getString("id"), rs.getString("project_id"), status, reg, rs.getString("subject_name"),
                rs.getObject("period_start", LocalDate.class), rs.getString(red ? "red_invoice_no" : "invoice_no"),
                rs.getObject(red ? "reversed_amount_cent" : "actual_amount_cent", Long.class),
                rs.getObject(red ? "reversed_tax_cent" : "actual_tax_cent", Long.class));
    }
}
