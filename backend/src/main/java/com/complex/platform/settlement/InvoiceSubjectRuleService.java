package com.complex.platform.settlement;

// 文件版本：V0.04

import static com.complex.platform.common.Strings.requireText;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.MerchantDataReadScope;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import com.complex.platform.evidence.EvidenceAttachmentValidator;
import com.complex.platform.finance.EntityTaxService;
import com.complex.platform.governance.review.SupervisorReviewDecisionRecord;
import com.complex.platform.governance.review.SupervisorReviewEvaluateRequest;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DN 段第 694 条 694-R2 开票规则版本（BSM:1760「税率、税目、发票对象和红冲流程由系统按有效规则配置并保留凭证关联」「所有税费规则和税费调整均须
 * 经过财务审核、税务审核、法务审核，再由顶层平台公司的老板最终确认后生效，提交人不得审批自己提交的调整」；ENUM:201「税率、税目不属于普通后台配置项」；
 * BSM:1803「开票的具体规则一律按国家财税相关规定执行」；BSM:521「每次改动生成新版本，必须填写生效起始日期……已发生的业务一律按当时生效的版本计算」）。
 * <ul>
 *   <li>开票清单的每个往来来源（{@link #SOURCES}）各有一串版本：发票项目名称、税目口径、凭证要件、是否对外开票与收入类型；V858 把原种子与原写死映射抄成
 *       各来源的初值（生效日为空＝自始有效），游乐域内结算、内部价券两类没有初值（开票项目未配置）。</li>
 *   <li>财务提交新版本（照 DividendTaxRateService）：存为草案、进财务、税务、法务三审加最高确认（{@link EntityTaxService#submitReview}），
 *       {@link #decided} 批准即转正、按生效起始日起用，驳回留痕；审批没完的版本提交人本人或最高权限可撤回（第十八批 DN 段控制席判定第 5 点，规矩 48）。</li>
 *   <li>组合通票业态份额、通用卡 8 个来源与单店门票、指定店直付 5 个来源（「其他」业态除外）按业态归收入类（ENUM:201 每类收入），收入类型固定、不可改；
 *       其余来源由财务选收入类型。</li>
 *   <li>只维护平台默认（project_id 为空）；主体归属（revenue_stream）不在本表单，新版本沿用生效日当时版本的值。</li>
 * </ul>
 */
@Service
public class InvoiceSubjectRuleService {

    static final String OBJECT = "invoice_subject_rule";
    private static final String ACTION = "finance.tax_rule.adjust";
    static final String VIEW = "settlement.invoice.view";
    static final String MANAGE = "finance.entity_tax.manage";

    /** 一个往来来源：中文名、开票主体来源说明（原开票清单页规则表那一列）、按业态固定的收入类型（其余为空）。 */
    record Source(String label, String subjectSource, String fixedIncomeType) {
    }

    /** 开票清单的全部来源键（生成路径见 SettlementInvoiceService、LedgerInvoiceService 的 sourceKey）。 */
    static final Map<String, Source> SOURCES = new LinkedHashMap<>();

    static {
        SOURCES.put("ticket_service_fee", new Source("门票综合服务费", "按收入流业态归因解析（门票综合服务费归属主体）", null));
        SOURCES.put("pass_pool_share", new Source("通票可分配池分账", "按该笔分账的商户收款主体", null));
        // 第十八批 EH 段第 709 条 709-R1（ENUM:201「每个主体 × 每类收入」）：专属直付按商户业态各一个来源，「其他」业态收入类型由财务选。
        SOURCES.put("exclusive_direct_share:bar", new Source("单店门票与指定店直付（酒吧）", "该商户收款主体（购方为娱乐平台公司）", "ticket"));
        SOURCES.put("exclusive_direct_share:amusement", new Source("单店门票与指定店直付（游乐）", "该商户收款主体（购方为娱乐平台公司）", "game"));
        SOURCES.put("exclusive_direct_share:media", new Source("单店门票与指定店直付（演出）", "该商户收款主体（购方为娱乐平台公司）", "show"));
        SOURCES.put("exclusive_direct_share:catering", new Source("单店门票与指定店直付（餐饮）", "该商户收款主体（购方为娱乐平台公司）", "catering"));
        SOURCES.put("exclusive_direct_share:retail", new Source("单店门票与指定店直付（零售）", "该商户收款主体（购方为娱乐平台公司）", "retail"));
        SOURCES.put("exclusive_direct_share:other", new Source("单店门票与指定店直付（其他）", "该商户收款主体（购方为娱乐平台公司）", null));
        SOURCES.put("pass_format_share:amusement", new Source("组合通票游乐份额", "组合通票游乐份额的归属主体（购方为娱乐平台公司）", "game"));
        SOURCES.put("pass_format_share:media", new Source("组合通票演出份额", "组合通票演出份额的归属主体（购方为娱乐平台公司）", "show"));
        SOURCES.put("pass_format_share:catering", new Source("组合通票餐饮份额", "组合通票餐饮份额的归属主体（购方为娱乐平台公司）", "catering"));
        SOURCES.put("pass_format_share:retail", new Source("组合通票零售份额", "组合通票零售份额的归属主体（购方为娱乐平台公司）", "retail"));
        // 第十八批 EH 段第 707 条 707-R1（BSM:1804「平台内部各主体之间的往来需要开具发票」）：初值不对外开票，要开由财务提交新版本。
        SOURCES.put("pass_domain_direct_settlement", new Source("通票指定店代付", "娱乐平台公司（购方为还垫款的主管公司）", null));
        SOURCES.put("media_performance_settlement", new Source("传媒演出结算", "收款的传媒公司（购方为出钱方）", null));
        SOURCES.put("points_issuance", new Source("积分发行费", "积分月账单收款方（购方为合同销售方）", null));
        SOURCES.put("single_bar_service_fee", new Source("单店门票综合服务费", "按收入流业态归因解析（购方为该酒吧）", null));
        SOURCES.put("single_bar_service_fee_retro", new Source("单店门票综合服务费追溯补收", "按收入流业态归因解析（购方为该酒吧）", null));
        SOURCES.put("inventory_transfer", new Source("门店要货货款", "按供货货款收入归属（购方为要货门店）", null));
        SOURCES.put("inventory_lending", new Source("商户借调货款与赔偿", "借出方收款主体（购方为借入方）", null));
        SOURCES.put("dispatch_commission_transfer", new Source("派驻、营销提成拨付", "人员所属主体（购方为拨付酒吧）", null));
        SOURCES.put("bar_payroll_transfer", new Source("酒吧报酬拨付", "人员所属主体（购方为拨付酒吧）", null));
        SOURCES.put("former_payer_transfer", new Source("原公司报酬往来", "收款公司（员工换公司前后两家发薪公司互为购方）", null));
        SOURCES.put("parking_credit_cost", new Source("停车抵免成本", "停车收款主体城市项目公司（购方为承担的酒吧或全国积分结算中心）", null));
        SOURCES.put("pass_drink_settlement", new Source("通票免费酒水结算", "出品酒吧收款主体（购方为娱乐平台公司）", null));
        SOURCES.put("compensation_fulfillment", new Source("补偿新增履约结算", "提供方商户收款主体（购方为补偿承担主体）", null));
        SOURCES.put("general_card_consume:bar", new Source("通用卡消费结算（酒吧收款）", "该酒吧商户收款主体（购方为城市项目公司）", "catering"));
        SOURCES.put("general_card_consume:amusement", new Source("通用卡消费结算（游乐收款）", "游乐票收入流归属主体（购方为城市项目公司）", "game"));
        SOURCES.put("general_card_consume:performance", new Source("通用卡消费结算（演出收款）", "演出票收入流归属主体（购方为城市项目公司）", "show"));
        SOURCES.put("general_card_consume:other", new Source("通用卡消费结算（其他收款）", "通票收入归属主体（购方为城市项目公司）", "ticket"));
        SOURCES.put("amusement_domain_settlement", new Source("游乐域内结算", "提供游乐的商户收款主体", null));
        SOURCES.put("partner_voucher", new Source("内部价券结算", "核销券的商户收款主体", null));
    }

    private static final String SELECT = "SELECT id, source_key, income_type, invoice_item_name, tax_category, evidence_required, invoiceable,"
            + " effective_from, CASE WHEN status = 'withdrawn' THEN 'withdrawn' WHEN status = 'inactive' THEN 'rejected' WHEN is_draft"
            + " THEN 'pending_review' ELSE 'approved' END AS review_status, reason, review_id, created_by FROM invoice_subject_rules";

    /** 一个规则版本。effectiveFrom 为空＝初值自始有效；reviewStatus：pending_review 审批中、approved 已生效、rejected 已驳回、withdrawn 已撤回。 */
    public record Version(String id, String sourceKey, String incomeType, String invoiceItemName, String taxCategory, String evidenceRequired,
                          boolean invoiceable, LocalDate effectiveFrom, String reviewStatus, String reason, String reviewId, String createdBy) {
    }

    /** 一个来源与它今天生效的版本（没有为空＝开票项目未配置）。 */
    public record SourceView(String sourceKey, String sourceLabel, String subjectSource, String fixedIncomeType, Version inForce) {
    }

    public record Rules(List<SourceView> sources, List<Version> versions) {
    }

    /**
     * 提交新版本的请求（蛇形键）：incomeType 对收入类型固定的来源可不填（取固定值），填了须等于固定值；其余来源必填。
     * parallelLines 为财务、税务、法务三条线的最终审批人。
     */
    public record InvoiceSubjectRuleRequest(String idempotencyKey, String sourceKey, String incomeType, String invoiceItemName, String taxCategory,
                                            String evidenceRequired, Boolean invoiceable, LocalDate effectiveFrom, String reason,
                                            List<String> evidenceAttachmentIds, List<SupervisorReviewEvaluateRequest.ParallelLine> parallelLines) {
    }

    /** 撤回请求（幂等键必填）。 */
    public record WithdrawRequest(String idempotencyKey) {
    }

    private final JdbcTemplate jdbc;
    private final AuthorizationService auth;
    private final AuditedOperationExecutor operations;
    private final EntityTaxService entityTaxes;
    private final SupervisorReviewService reviews;
    private final MerchantDataReadScope readScope;
    private final EvidenceAttachmentValidator attachments;
    private final JdbcSettlementInvoiceRepository repository;
    private final ObjectMapper json;

    public InvoiceSubjectRuleService(JdbcTemplate jdbc, AuthorizationService auth, AuditedOperationExecutor operations, EntityTaxService entityTaxes,
                                     SupervisorReviewService reviews, MerchantDataReadScope readScope, EvidenceAttachmentValidator attachments,
                                     JdbcSettlementInvoiceRepository repository, ObjectMapper json) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.operations = operations;
        this.entityTaxes = entityTaxes;
        this.reviews = reviews;
        this.readScope = readScope;
        this.attachments = attachments;
        this.repository = repository;
        this.json = json;
    }

    /** 各来源与今天生效的版本，加全部版本（含审批中、已驳回、已撤回）。平台口径（商户账号拒），闸同 DividendTaxRateService#list。 */
    public Rules list() {
        auth.requirePermission(VIEW);
        readScope.forPlatformReach(VIEW);
        return operations.readSingle(
                AuditedOperation.of("settlement.invoice_rules_listed", "settlement.invoice_rules_list_failed", VIEW, OBJECT),
                () -> {
                    List<Version> versions = jdbc.query(SELECT + " WHERE source_key IS NOT NULL AND project_id IS NULL"
                            + " ORDER BY source_key, effective_from DESC NULLS LAST, updated_at DESC, id", this::row);
                    LocalDate today = LocalDate.now(LocalZone.ID);
                    List<SourceView> sources = new ArrayList<>();
                    SOURCES.forEach((key, source) -> sources.add(new SourceView(key, source.label(), source.subjectSource(), source.fixedIncomeType(),
                            versions.stream().filter(v -> key.equals(v.sourceKey()) && "approved".equals(v.reviewStatus())
                                    && (v.effectiveFrom() == null || !v.effectiveFrom().isAfter(today))).findFirst().orElse(null))));
                    return new Rules(sources, versions);
                },
                rules -> "all");
    }

    /** 提交新版本：存为草案并进财务、税务、法务三审与最高确认；同来源同生效日已有审批中或已生效的版本 409。 */
    @Transactional
    public Version submit(InvoiceSubjectRuleRequest r) {
        auth.requirePermission(MANAGE);
        auth.requirePlatformScope();
        if (r == null) {
            throw invalid("请求内容不能为空");
        }
        return operations.executeWrite("submitInvoiceSubjectRule", r.idempotencyKey(), r, Version.class,
                AuditedOperation.of("settlement.invoice_rule_submitted", "settlement.invoice_rule_submit_failed", MANAGE, OBJECT), () -> {
                    String key = r.sourceKey() == null ? "" : r.sourceKey().trim();
                    Source source = SOURCES.get(key);
                    if (source == null) {
                        throw invalid("不认识的开票来源：" + key);
                    }
                    String income = blank(r.incomeType());
                    if (source.fixedIncomeType() != null) {
                        if (income != null && !income.equals(source.fixedIncomeType())) {
                            throw invalid("该来源按业态归收入类，收入类型不能改");
                        }
                        income = source.fixedIncomeType();
                    } else if (income == null || "all".equals(income) || !EntityTaxService.INCOME_LABELS.containsKey(income)) {
                        throw invalid("请选择收入类型（全部收入只用于企业所得税）");
                    }
                    String name = text(r.invoiceItemName(), 64, "发票项目名称");
                    String taxCategory = text(r.taxCategory(), 64, "税目口径");
                    String evidence = blank(r.evidenceRequired());
                    if (evidence != null && evidence.length() > 255) {
                        throw invalid("凭证要件不能超过 255 字");
                    }
                    if (r.invoiceable() == null) {
                        throw invalid("请选择是否对外开票");
                    }
                    LocalDate from = r.effectiveFrom();
                    if (from == null) {
                        throw invalid("须填写生效起始日期");
                    }
                    String reason = requireText(r.reason(), "reason").trim();
                    if (reason.length() > 500) {
                        throw invalid("理由不能超过 500 字");
                    }
                    List<String> attachmentIds = r.evidenceAttachmentIds() == null ? List.of() : List.copyOf(r.evidenceAttachmentIds());
                    attachments.requireExisting(attachmentIds, "evidence_attachment_ids");
                    jdbc.query("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))", rs -> { }, "invoice-subject-rule:" + key);
                    if (jdbc.queryForObject("SELECT count(*) FROM invoice_subject_rules WHERE project_id IS NULL AND source_key = ?"
                            + " AND COALESCE(effective_from, DATE '1900-01-01') = ? AND status = 'active'", Integer.class, key, from) > 0) {
                        throw ApiException.conflict("INVOICE_RULE_VERSION_CONFLICT",
                                "该来源在同一生效日已有待审批或已生效的开票规则版本，驳回或撤回后才能重新提交");
                    }
                    var before = repository.findRule(null, key, from);
                    String id = "isr_" + UUID.randomUUID().toString().replace("-", "");
                    String summary = "开票规则 " + source.label() + "：原生效版本 " + (before == null ? "未配置（开票项目未配置）"
                            : ruleText(before.invoiceItemName(), before.taxCategory(), before.incomeType(), before.invoiceable()))
                            + " → 新版本 " + ruleText(name, taxCategory, income, r.invoiceable()) + "，" + from + " 起生效（此前已生成的开票行不变）";
                    var review = entityTaxes.submitReview(r.idempotencyKey(), attachmentIds, r.parallelLines(), OBJECT, id, reason, summary);
                    String actor = auth.currentActor().id();
                    jdbc.update("INSERT INTO invoice_subject_rules (id, project_id, source_key, income_type, revenue_stream, invoice_item_name, tax_category,"
                                    + " evidence_required, invoiceable, status, effective_from, is_draft, reason, review_id, evidence_attachment_ids,"
                                    + " created_by, updated_by, updated_at)"
                                    + " VALUES (?, NULL, ?, ?, ?, ?, ?, ?, ?, 'active', ?, TRUE, ?, ?, ?::jsonb, ?, ?, clock_timestamp())",
                            id, key, income, before == null ? null : before.revenueStream(), name, taxCategory, evidence == null ? "" : evidence,
                            r.invoiceable(), from, reason, review.reviewId(), encode(attachmentIds), actor, actor);
                    return find(id);
                }, saved -> ((Version) saved).id(), Map.of());
    }

    /** 撤回审批中的版本：提交人本人或最高权限；关掉复核单（已撤回），该版本置已撤回，同来源同生效日可再提交。 */
    @Transactional
    public Version withdraw(String id, WithdrawRequest request) {
        auth.requirePermission(MANAGE);
        auth.requirePlatformScope();
        return operations.executeWrite("withdrawInvoiceSubjectRule", request == null ? null : request.idempotencyKey(), Map.of("id", id),
                Version.class, AuditedOperation.of("settlement.invoice_rule_withdrawn", "settlement.invoice_rule_withdraw_failed", MANAGE, OBJECT),
                () -> {
                    jdbc.query("SELECT id FROM invoice_subject_rules WHERE id = ? FOR UPDATE", rs -> { }, id);
                    Version current = find(id);
                    AccessActor actor = auth.currentActor();
                    if (!actor.id().equals(current.createdBy()) && !auth.isMasterAuthority(actor)) {
                        throw ApiException.forbidden("INVOICE_RULE_SUBMITTER_ONLY", "只有提交人本人或最高权限可以撤回");
                    }
                    if (!"pending_review".equals(current.reviewStatus())) {
                        throw ApiException.conflict("INVOICE_RULE_NOT_WITHDRAWABLE", "只有审批中的开票规则版本可以撤回");
                    }
                    reviews.cancelPendingReview(current.reviewId(), actor.id(), "开票规则版本已撤回", true);
                    jdbc.update("UPDATE invoice_subject_rules SET status = 'withdrawn', updated_by = ?, updated_at = clock_timestamp()"
                            + " WHERE id = ? AND is_draft AND status = 'active'", actor.id(), id);
                    return find(id);
                }, saved -> ((Version) saved).id(), Map.of());
    }

    /** 复核终态回写：只认本动作与对象、仍是草案且复核单号相符、复核表里确有该终态的行（照 EntityTaxService#decided 的税率分支）。 */
    @EventListener
    @Transactional
    public void decided(SupervisorReviewDecisionRecord d) {
        if (!OBJECT.equals(d.objectType()) || !ACTION.equals(d.actionType()) || !Set.of("approved", "rejected").contains(d.reviewStatus())) {
            return;
        }
        jdbc.update("UPDATE invoice_subject_rules SET is_draft = (?::text <> 'approved'),"
                        + " status = CASE WHEN ?::text = 'approved' THEN 'active' ELSE 'inactive' END, updated_at = clock_timestamp()"
                        + " WHERE id = ? AND is_draft AND status = 'active' AND review_id = ? AND EXISTS (SELECT 1 FROM supervisor_review_decisions"
                        + " WHERE review_id = ? AND action_type = ? AND object_type = ? AND object_id = ? AND review_status = ?)",
                d.reviewStatus(), d.reviewStatus(), d.objectId(), d.reviewId(), d.reviewId(), ACTION, OBJECT, d.objectId(), d.reviewStatus());
    }

    private Version find(String id) {
        return jdbc.query(SELECT + " WHERE id = ? AND source_key IS NOT NULL", this::row, id).stream().findFirst()
                .orElseThrow(() -> ApiException.notFound("INVOICE_RULE_NOT_FOUND", "开票规则版本不存在"));
    }

    private Version row(ResultSet rs, int n) throws SQLException {
        return new Version(rs.getString("id"), rs.getString("source_key"), rs.getString("income_type"), rs.getString("invoice_item_name"),
                rs.getString("tax_category"), blank(rs.getString("evidence_required")), rs.getBoolean("invoiceable"),
                rs.getObject("effective_from", LocalDate.class), rs.getString("review_status"), rs.getString("reason"), rs.getString("review_id"),
                rs.getString("created_by"));
    }

    private static String ruleText(String name, String taxCategory, String incomeType, boolean invoiceable) {
        return "「" + name + "」税目「" + taxCategory + "」收入类型「" + EntityTaxService.INCOME_LABELS.getOrDefault(incomeType, incomeType) + "」"
                + (invoiceable ? "对外开票" : "不开票");
    }

    private String encode(List<String> ids) {
        try {
            return json.writeValueAsString(ids);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    private static String text(String value, int max, String label) {
        String v = blank(value);
        if (v == null) {
            throw invalid("请填写" + label);
        }
        if (v.length() > max) {
            throw invalid(label + "不能超过 " + max + " 字");
        }
        return v;
    }

    private static String blank(String value) {
        return value == null || value.isBlank() ? null : value.trim();
    }

    private static ApiException invalid(String message) {
        return ApiException.badRequest("VALIDATION_FAILED", message);
    }
}
