package com.complex.platform.leasing;
// 文件版本：V0.16

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.PhoneMask;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.common.idempotency.IdempotentReplayContext;
import com.complex.platform.contract.ContractRecord;
import com.complex.platform.contract.ContractService;
import com.complex.platform.contract.SpaceRentalStatusRecord;
import com.complex.platform.contract.dto.ContractDraftRequest;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.governance.MerchantRecord;
import com.complex.platform.governance.PlatformService;
import com.complex.platform.governance.dto.BusinessEntityBindingRequest;
import com.complex.platform.governance.dto.MerchantProfileRequest;
import com.complex.platform.governance.review.SupervisorReviewDecisionRecord;
import com.complex.platform.governance.review.SupervisorReviewEvaluateRequest;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.leasing.dto.LeasingBrandBlacklistRequest;
import com.complex.platform.leasing.dto.LeasingBrandRequest;
import com.complex.platform.leasing.dto.LeasingFollowUpRequest;
import com.complex.platform.leasing.dto.LeasingIntentAdvanceRequest;
import com.complex.platform.leasing.dto.LeasingIntentRequest;
import com.complex.platform.leasing.dto.LeasingLeadAssignRequest;
import com.complex.platform.leasing.dto.LeasingLeadRequest;
import com.complex.platform.leasing.dto.LeasingLeadStatusRequest;
import com.complex.platform.leasing.dto.LeasingSignRequest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import com.complex.platform.common.NotificationWindowConfig;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static com.complex.platform.common.Strings.trimToNull;
import static com.complex.platform.common.Strings.requireText;

/**
 * 招商获客（V161 重建，据 leasing-acquisition-prd-v1.0 + 业务 HTML §10 + M1 需求采集 §1）。
 * 纠正旧版：线索 7 态、意向 5 阶段独立流转、品牌库 4 类+黑名单拦截、跟进+3 天提醒、签约转合同四类主体默认同公司。
 */
@Service
public class LeasingService implements com.complex.platform.contract.ContractEffectiveLeadPort {

    private static final Set<String> LEAD_SOURCES = Set.of("outbound", "online_inquiry", "referral", "exhibition");
    private static final Set<String> LEAD_STATUSES = Set.of("pending_follow_up", "following_up",
            "converted_to_intent", "negotiating", "signed", "lost", "on_hold");
    private static final Set<String> LEAD_REASON_REQUIRED = Set.of("lost", "on_hold");
    private static final Set<String> INTENT_STAGES = Set.of("initial_contact", "requirement_confirmed",
            "proposal_quoted", "negotiation", "pending_signing");
    private static final Set<String> INTENT_KEY_STAGES = Set.of("proposal_quoted", "negotiation");
    // 第十八批第 30 条：五阶段推进顺序（PGM L500、ENUM L249），阶段中文名用于提示。
    private static final List<String> INTENT_STAGE_ORDER = List.of("initial_contact", "requirement_confirmed",
            "proposal_quoted", "negotiation", "pending_signing");
    private static final Map<String, String> STAGE_NAMES = Map.of("initial_contact", "初步接触",
            "requirement_confirmed", "需求确认", "proposal_quoted", "方案报价", "negotiation", "商务谈判",
            "pending_signing", "待签约");
    static final String KEY_STAGE_ACTION = "leasing.intent.key_stage";
    static final String KEY_STAGE_OBJECT = "leasing_intent";
    private static final Set<String> BRAND_TYPES = Set.of("intentional", "prospective", "partner", "blacklist");
    private static final Set<String> FOLLOW_UP_REF_TYPES = Set.of("lead", "intent");
    // V219:招商跟进提醒窗天数迁入 notification_windows(key=leasing.lead_follow_up),缺配置兜底 3(行为不变)。
    private static final int FOLLOW_UP_REMINDER_DAYS = 3;
    private static final String FOLLOW_UP_WINDOW_KEY = "leasing.lead_follow_up";
    private static final int DEFAULT_PAGE_SIZE = 500;

    private final LeasingRepository repository;
    private final AuditEventService auditEventService;
    private final AuthorizationService authorizationService;
    private final ContractService contractService;
    private final PlatformService platformService;
    private final NotificationWindowConfig windowConfig;
    private final SupervisorReviewService reviews;
    private final LeasingBlacklistExceptionService blacklistExceptions;
    // 第十八批 BG 段第 261 条 261-B20-R1：签约接幂等层、读已签约的合同（字段注入免改构造点；单测未注入即直接办理）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.common.idempotency.IdempotencyService idempotencyService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.contract.ContractRepository contractRepository;

    @org.springframework.beans.factory.annotation.Autowired
    public LeasingService(LeasingRepository repository, AuditEventService auditEventService,
            AuthorizationService authorizationService, ContractService contractService,
            PlatformService platformService, NotificationWindowConfig windowConfig,
            SupervisorReviewService reviews, LeasingBlacklistExceptionService blacklistExceptions) {
        this.repository = repository;
        this.auditEventService = auditEventService;
        this.authorizationService = authorizationService;
        this.contractService = contractService;
        this.platformService = platformService;
        this.windowConfig = windowConfig;
        this.reviews = reviews;
        this.blacklistExceptions = blacklistExceptions;
    }

    /** 测试便捷构造:提醒窗回落默认。 */
    public LeasingService(LeasingRepository repository, AuditEventService auditEventService,
            AuthorizationService authorizationService, ContractService contractService,
            PlatformService platformService, SupervisorReviewService reviews,
            LeasingBlacklistExceptionService blacklistExceptions) {
        this(repository, auditEventService, authorizationService, contractService, platformService,
                new NotificationWindowConfig(), reviews, blacklistExceptions);
    }

    // ============ 线索 ============
    public PageResponse<LeasingLeadRecord> listLeads() {
        return listLeads(1, DEFAULT_PAGE_SIZE);
    }

    // AUD-005 真分页: controller 传 page/size, 仓储 SQL COUNT + LIMIT/OFFSET, total 取真值。
    public PageResponse<LeasingLeadRecord> listLeads(int page, int size) {
        authorizationService.requirePlatformScope();
        // 3.2 跨项目读隔离：项目员工只见本项目，平台管理员/全局平台员工全量。
        PageResponse<LeasingLeadRecord> result = scoped("leasing.lead.manage",
                scope -> repository.listLeadsPaged(scope, page, size), projects -> repository.listLeadsPaged(projects, page, size));
        auditEventService.recordSuccess("leasing.lead.viewed", "leasing.lead.manage", "leasing_lead", "all",
                null, null, Map.of("count", result.items().size(), "total", result.total()));
        return result;
    }

    /** 3 天未跟进的活跃线索（负责人待办提醒）。 */
    public PageResponse<LeasingLeadRecord> listLeadsNeedingFollowUp() {
        return listLeadsNeedingFollowUp(1, DEFAULT_PAGE_SIZE);
    }

    public PageResponse<LeasingLeadRecord> listLeadsNeedingFollowUp(int page, int size) {
        authorizationService.requirePlatformScope();
        Instant cutoff = Instant.now().minus(
                windowConfig.days(FOLLOW_UP_WINDOW_KEY, FOLLOW_UP_REMINDER_DAYS), ChronoUnit.DAYS);
        // 3.6：下沉仓储层 WHERE due，不再拉全表内存过滤。
        return scoped("leasing.lead.manage", scope -> repository.listLeadsNeedingFollowUpPaged(cutoff, scope, page, size),
                projects -> repository.listLeadsNeedingFollowUpPaged(cutoff, projects, page, size));
    }

    private Instant reference(LeasingLeadRecord l) {
        return l.lastFollowUpAt() != null ? l.lastFollowUpAt() : l.createdAt();
    }

    /**
     * 新建线索。黑名单品牌拦截同品牌新线索；确需继续的凭本人已批准的黑名单例外放行单放行（第十八批第 30 条，PGM L502），
     * 同一事务记该单已用与所建线索。
     */
    @Transactional
    public LeasingLeadRecord createLead(LeasingLeadRequest request) {
        authorizationService.requirePlatformScope();
        LeasingLeadRequest actual = requireRequest(request);
        String source = requireEnum(actual.source(), LEAD_SOURCES, "source");
        // 第 1117 条 1117-R3（ENUM:195「每个商户必须归入一种业态」；PGM:502 签约转商户自动带入意向业态）：建线索时必选。
        String businessType = requireEnum(actual.intendedBusinessType(), PlatformService.MERCHANT_BUSINESS_FORMATS, "intended_business_type");
        String brandId = trimToNull(actual.brandId());
        String spaceId = trimToNull(actual.intendedSpaceId());
        // 18E（第 19 条 19-R2），待开发清单第 79 条：线索落地项目＝请求 project_id，不带时有意向铺位的取铺位所在项目，否则取本人项目
        String projectId = landingProject(actual.projectId(), spaceId == null ? null : platformService.spaceProjectId(spaceId),
                "leasing.lead.manage");
        String leadId = "lead_" + UUID.randomUUID();
        if (findBlacklistedBrand(brandId).isPresent()) {
            String exceptionId = trimToNull(actual.blacklistExceptionId());
            if (exceptionId == null) {
                throw ApiException.conflict("LEASING_BRAND_BLACKLISTED",
                        "该品牌已列入黑名单，不能新建招商线索；确需继续须由具备黑名单例外放行权限的人员申请并经主管审批");
            }
            blacklistExceptions.consume(exceptionId, LeasingBlacklistExceptionService.LEAD_CREATE, brandId, leadId, null);
        }
        requireSpaceExistsIfPresent(spaceId, projectId);
        Instant now = Instant.now();
        LeasingLeadRecord saved = repository.saveLead(new LeasingLeadRecord(
                leadId, requireText(actual.contactName(), "contact_name"),
                trimToNull(actual.contactPhone()), source, businessType,
                trimToNull(actual.intendedSpaceId()), actual.intendedAreaSqm(), brandId, null,
                "pending_follow_up", null, null, projectId, now, now));
        auditEventService.recordSuccess("leasing.lead.created", "leasing.lead.manage", "leasing_lead", saved.id(),
                null, actual.idempotencyKey(), Map.of("source", source));
        return saved;
    }

    @Transactional
    public LeasingLeadRecord assignLead(String leadId, LeasingLeadAssignRequest request) {
        authorizationService.requirePlatformScope();
        LeasingLeadAssignRequest actual = requireRequest(request);
        String ownerUserId = requireText(actual.ownerUserId(), "owner_user_id");
        LeasingLeadRecord ex = requireLeadForUpdate(leadId, "leasing.lead.manage");
        LeasingLeadRecord saved = repository.saveLead(new LeasingLeadRecord(ex.id(), ex.contactName(),
                ex.contactPhone(), ex.source(), ex.intendedBusinessType(), ex.intendedSpaceId(), ex.intendedAreaSqm(),
                ex.brandId(), ownerUserId, ex.status(), ex.lostOrHoldReason(), ex.lastFollowUpAt(), ex.projectId(),
                ex.createdAt(), Instant.now()));
        auditEventService.recordSuccess("leasing.lead.assigned", "leasing.lead.manage", "leasing_lead", ex.id(),
                null, actual.idempotencyKey(), Map.of("owner_user_id", ownerUserId));
        return saved;
    }

    @Transactional
    public LeasingLeadRecord updateLeadStatus(String leadId, LeasingLeadStatusRequest request) {
        authorizationService.requirePlatformScope();
        LeasingLeadStatusRequest actual = requireRequest(request);
        String status = requireEnum(actual.status(), LEAD_STATUSES, "status");
        if ("signed".equals(status)) {
            throw ApiException.conflict("LEASING_SIGNED_REQUIRES_EFFECTIVE_CONTRACT",
                    "已签约状态只能由合同审批生效后自动更新");
        }
        String reason = trimToNull(actual.reason());
        if (LEAD_REASON_REQUIRED.contains(status) && reason == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "流转到该状态必须填写理由：" + status);
        }
        LeasingLeadRecord ex = requireLeadForUpdate(leadId, "leasing.lead.manage");
        // CG-01（PGM「招商运营细则」）：「已签约后不得回退至未签约状态」——已签约线索改任何其他状态一律拒绝。
        if ("signed".equals(ex.status()) && !"signed".equals(status)) {
            throw ApiException.conflict("LEASING_LEAD_ALREADY_SIGNED", "已签约的线索不得回退至未签约状态");
        }
        LeasingLeadRecord saved = repository.saveLead(new LeasingLeadRecord(ex.id(), ex.contactName(),
                ex.contactPhone(), ex.source(), ex.intendedBusinessType(), ex.intendedSpaceId(), ex.intendedAreaSqm(),
                ex.brandId(), ex.ownerUserId(), status, reason, ex.lastFollowUpAt(), ex.projectId(),
                ex.createdAt(), Instant.now()));
        auditEventService.recordSuccess("leasing.lead.status_changed", "leasing.lead.manage", "leasing_lead", ex.id(),
                null, actual.idempotencyKey(), Map.of("status", status));
        return saved;
    }

    /**
     * M724（治理地图第 871 行，操作员 2026-10-07 确认：「招商线索联系人的手机号另按本句处理：线索列表和操作结果一律只显示脱敏号码；
     * 经单独授权且查看权限有效的人员，可以在某一条线索上点“查看完整号码”，只显示这一条的完整号码，每点一次算查看一次并留痕，
     * 单次授权看一次即用掉。」）：查看某一条线索的完整联系人手机号。
     * 顺序：平台口径 → 线索须存在 → 项目员工只能看本项目的线索（与线索列表同一口径，平台管理员全量）→ 线索确有电话才核验明文码
     * （单次来源在这里消耗，长期来源不产生消耗；没有电话返回空号码、不碰明文码）→ 留痕。范围与存在性都排在消耗之前，被拒不扣。
     * 没有明文码的人 403、不退回掩码；被拒（越项目、无明文码）留失败痕（独立事务，不随请求事务回滚）。留痕元数据不含号码。
     */
    public LeasingLeadContactPhoneRecord viewLeadContactPhone(String leadId) {
        authorizationService.requirePlatformScope();
        LeasingLeadRecord lead = requireLead(leadId);
        // 18E（第 19 条 19-R3）（治理地图第 659 行「在所分配的权限内可以查看、处理该角色可查看项目的数据」）：线索须在线索码可触及的项目内
        // （平台管理员不限）；有电话时明文码也须由覆盖该线索项目的来源授予——排在消耗之前，不覆盖同样 403、留失败痕、不扣。
        var actor = authorizationService.currentActor();
        if (!authorizationService.canReachProject(actor, lead.projectId(), "leasing.lead.manage")) {
            throw contactPhoneViewDenied(lead.id(),
                    ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "招商线索属于其他综合体项目"));
        }
        if (lead.contactPhone() == null || lead.contactPhone().isBlank()) {
            return new LeasingLeadContactPhoneRecord(lead.id(), lead.contactPhone());
        }
        if (!authorizationService.canReachProject(actor, lead.projectId(), PhoneMask.VIEW_PLAINTEXT_PERMISSION)) {
            throw contactPhoneViewDenied(lead.id(),
                    ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "招商线索属于其他综合体项目"));
        }
        try {
            authorizationService.requirePermission(PhoneMask.VIEW_PLAINTEXT_PERMISSION);
        } catch (ApiException denied) {
            throw contactPhoneViewDenied(lead.id(), denied);
        }
        // 本请求只是返回第一次的结果、新用掉的单次来源会被回滚（不算用掉）时不给明文
        if (IdempotentReplayContext.replayDiscardsConsumption()) {
            return new LeasingLeadContactPhoneRecord(lead.id(), PhoneMask.mask(lead.contactPhone()));
        }
        auditEventService.recordSuccess("leasing.lead.contact_phone_viewed", PhoneMask.VIEW_PLAINTEXT_PERMISSION,
                "leasing_lead", lead.id(), null, null, Map.of());
        return new LeasingLeadContactPhoneRecord(lead.id(), lead.contactPhone());
    }

    // M724：「查看完整号码」被拒的失败留痕（AuditEventService.recordFailure 走独立事务），返回原异常供调用处抛出
    private ApiException contactPhoneViewDenied(String leadId, ApiException denied) {
        auditEventService.recordFailure("leasing.lead.contact_phone_view_failed", PhoneMask.VIEW_PLAINTEXT_PERMISSION,
                "leasing_lead", leadId, null, null, denied.code());
        return denied;
    }

    // ============ 意向 ============
    public PageResponse<LeasingIntentRecord> listIntents() {
        return listIntents(1, DEFAULT_PAGE_SIZE);
    }

    public PageResponse<LeasingIntentRecord> listIntents(int page, int size) {
        authorizationService.requirePlatformScope();
        PageResponse<LeasingIntentRecord> result = scoped("leasing.intent.manage",
                scope -> repository.listIntentsPaged(scope, page, size), projects -> repository.listIntentsPaged(projects, page, size));
        auditEventService.recordSuccess("leasing.intent.viewed", "leasing.intent.manage", "leasing_intent", "all",
                null, null, Map.of("count", result.items().size(), "total", result.total()));
        return result;
    }

    /** 线索转意向：lead → converted_to_intent，生成意向（stage 起始 initial_contact）。 */
    @Transactional
    public LeasingIntentRecord createIntent(LeasingIntentRequest request) {
        authorizationService.requirePlatformScope();
        LeasingIntentRequest actual = requireRequest(request);
        LeasingLeadRecord lead = requireLeadForUpdate(actual.leadId(), "leasing.intent.manage");
        if ("signed".equals(lead.status())) {
            throw ApiException.conflict("LEASING_LEAD_ALREADY_SIGNED", "已签约的线索不能再次创建意向");
        }
        String intentId = "intent_" + UUID.randomUUID();
        // 第十八批第 30 条（PGM L502「黑名单品牌拦截……由拉黑前既有线索新建意向」）：线索建于品牌本次拉黑之前即拉黑前既有线索，拦截；
        // 确需继续的凭本人已批准的例外放行单放行。拉黑后经例外放行建的线索、已解黑品牌的线索不拦；再次拉黑以新的拉黑时点为准。
        if (createdBeforeBlacklisted(lead)) {
            String exceptionId = trimToNull(actual.blacklistExceptionId());
            if (exceptionId == null) {
                throw ApiException.conflict("LEASING_BRAND_BLACKLISTED",
                        "该品牌已列入黑名单，拉黑前的既有线索不能新建意向；确需继续须由具备黑名单例外放行权限的人员申请并经主管审批");
            }
            blacklistExceptions.consume(exceptionId, LeasingBlacklistExceptionService.INTENT_CREATE, lead.brandId(), lead.id(),
                    intentId);
        }
        requireSpaceExistsIfPresent(trimToNull(actual.intendedSpaceId()), lead.projectId());
        Instant now = Instant.now();
        LeasingIntentRecord saved = repository.saveIntent(new LeasingIntentRecord(
                intentId, lead.id(), "initial_contact",
                trimToNull(actual.intendedSpaceId()) != null ? trimToNull(actual.intendedSpaceId()) : lead.intendedSpaceId(),
                actual.intendedAreaSqm() != null ? actual.intendedAreaSqm() : lead.intendedAreaSqm(),
                actual.rentTerms() == null ? Map.of() : actual.rentTerms(), now, null, lead.projectId(), now, now));
        repository.saveLead(new LeasingLeadRecord(lead.id(), lead.contactName(), lead.contactPhone(), lead.source(),
                lead.intendedBusinessType(), lead.intendedSpaceId(), lead.intendedAreaSqm(), lead.brandId(),
                lead.ownerUserId(), "converted_to_intent", lead.lostOrHoldReason(), lead.lastFollowUpAt(),
                lead.projectId(), lead.createdAt(), now));
        auditEventService.recordSuccess("leasing.intent.created", "leasing.intent.manage", "leasing_intent", saved.id(),
                null, actual.idempotencyKey(), Map.of("lead_id", lead.id()));
        return saved;
    }

    /**
     * 意向阶段推进（第十八批第 30 条）：须逐级推进、不得向前跳级（PGM L500 五阶段顺序；回退与原地维持现状）；
     * 进入方案报价、商务谈判须主管确认（PGM L502）——不直接改阶段，送统一审批（发起人沿直接上级到其指定的最终审批人，PGM L540），
     * 记下待确认阶段，审批通过才进入（{@link #keyStageDecided}）；已有待确认的不能再推进。
     */
    @Transactional
    public LeasingIntentRecord advanceIntent(String intentId, LeasingIntentAdvanceRequest request) {
        authorizationService.requirePlatformScope();
        LeasingIntentAdvanceRequest actual = requireRequest(request);
        String target = requireEnum(actual.targetStage(), INTENT_STAGES, "target_stage");
        LeasingIntentRecord ex = requireIntent(intentId);
        int current = INTENT_STAGE_ORDER.indexOf(ex.stage());
        if (INTENT_STAGE_ORDER.indexOf(target) > current + 1) {
            throw ApiException.conflict("LEASING_INTENT_STAGE_SKIP", "意向阶段须逐级推进：当前" + STAGE_NAMES.get(ex.stage())
                    + "，下一阶段为" + STAGE_NAMES.get(INTENT_STAGE_ORDER.get(current + 1)));
        }
        if (ex.pendingReviewId() != null) {
            throw ApiException.conflict("LEASING_INTENT_STAGE_PENDING_REVIEW", "该意向已有待主管确认的阶段推进，主管确认后再推进");
        }
        Instant now = Instant.now();
        if (INTENT_KEY_STAGES.contains(target)) {
            String summary = "意向 " + ex.id() + " 推进到 " + STAGE_NAMES.get(target);
            var decision = reviews.evaluate(new SupervisorReviewEvaluateRequest(
                    requireText(actual.idempotencyKey(), "idempotency_key") + ":review", summary, List.of(),
                    KEY_STAGE_ACTION, KEY_STAGE_OBJECT, ex.id(), null, summary, trimToNull(actual.finalApproverId()), List.of()));
            LeasingIntentRecord pending = repository.saveIntent(new LeasingIntentRecord(ex.id(), ex.leadId(), ex.stage(),
                    ex.intendedSpaceId(), ex.intendedAreaSqm(), ex.rentTerms(), ex.lastStageChangeAt(), ex.lastStageChangeBy(),
                    ex.projectId(), ex.createdAt(), now, target, decision.reviewId()));
            auditEventService.recordSuccess("leasing.intent.key_stage_requested", "leasing.intent.manage", "leasing_intent",
                    ex.id(), null, actual.idempotencyKey(), Map.of("review_id", decision.reviewId(), "pending_stage", target));
            return pending;
        }
        LeasingIntentRecord saved = repository.saveIntent(new LeasingIntentRecord(ex.id(), ex.leadId(), target,
                ex.intendedSpaceId(), ex.intendedAreaSqm(), ex.rentTerms(), now, null, ex.projectId(),
                ex.createdAt(), now));
        auditEventService.recordSuccess("leasing.intent.advanced", "leasing.intent.manage", "leasing_intent", ex.id(),
                null, actual.idempotencyKey(), Map.of("stage", target));
        return saved;
    }

    /** 关键阶段主管确认结论回写：批准进入待确认阶段并记确认人（终审人）与时间；驳回阶段不变。两种结论都清空待确认。 */
    @EventListener
    @Transactional
    public void keyStageDecided(SupervisorReviewDecisionRecord d) {
        if (!KEY_STAGE_ACTION.equals(d.actionType()) || !KEY_STAGE_OBJECT.equals(d.objectType())
                || !List.of("approved", "rejected").contains(d.reviewStatus())) {
            return;
        }
        Optional<LeasingIntentRecord> found = repository.findIntentByPendingReviewId(d.reviewId());
        if (found.isEmpty()) {
            return;
        }
        LeasingIntentRecord ex = found.get();
        boolean approved = "approved".equals(d.reviewStatus());
        String reviewer = authorizationService.currentActor().id();
        Instant now = Instant.now();
        repository.saveIntent(new LeasingIntentRecord(ex.id(), ex.leadId(), approved ? ex.pendingStage() : ex.stage(),
                ex.intendedSpaceId(), ex.intendedAreaSqm(), ex.rentTerms(), approved ? now : ex.lastStageChangeAt(),
                approved ? reviewer : ex.lastStageChangeBy(), ex.projectId(), ex.createdAt(), now));
        auditEventService.recordSuccess("leasing.intent.key_stage_" + d.reviewStatus(), "leasing.intent.manage",
                "leasing_intent", ex.id(), null, null, Map.of("review_id", d.reviewId(),
                        approved ? "approved_by" : "rejected_by", reviewer, "stage", approved ? ex.pendingStage() : ex.stage()));
    }

    /**
     * 签约：pending_signing 意向 → 喂入合同 draft（V162 合同域 ContractService），并把合同绑到来源意向。
     * <b>线索状态不在此变更</b>（CG-01，PGM「招商运营细则」：「合同审批全部通过、生效后转为已签约」）——
     * 已签约由合同生效 {@code ContractService.activate} 经 {@link #markSourceLeadSigned} 置入。
     * 四类主体默认同一公司：operation/settlement 缺省指向 contractSubjectId，后续可拆。
     * 合同后续在合同域走 提交→分组并行审批→生效固化；本入口只把意向条款喂入 draft（带 projectId 隔离）。
     * AUD-002：整入口开事务——商户/四主体绑定/合同/意向绑定/审计一次业务转换，任一步失败全回滚，无半成品。
     * 审计事件 {@code leasing.intent.signed} 语义 = 「签约动作已执行：合同草稿已起草」（事件名沿用，不表示线索已签约）。
     */
    @Transactional
    public ContractRecord signIntent(String intentId, LeasingSignRequest request) {
        authorizationService.requirePlatformScope();
        LeasingSignRequest actual = requireRequest(request);
        LeasingIntentRecord intent = requireIntent(intentId);
        requireInReach(intent.projectId(), "leasing.convert", "签约意向不在本权限可触及的项目范围内");
        // 第十八批 BG 段第 261 条 261-B20-R1（PGM:528「⑤同一笔操作重复提交不重复生效」；PGM:303「同一次操作重复提交时，返回第一次的结果并提示已完成。」）：
        // 意向已绑定合同（只由签约写入）即已签约——重发或别人再签都返回首次起草的合同并提示已完成，不再建商户与绑定、不重复留痕。
        // 放在幂等层之外：幂等层里执行过动作的请求不算重复提交，在其内标记不生效。
        if (contractRepository != null) {
            Optional<ContractRecord> signed = repository.findIntentContractId(intent.id()).flatMap(contractRepository::findContractById);
            if (signed.isPresent()) {
                IdempotentReplayContext.markCurrentReplayed();
                return signed.get();
            }
        }
        String key = actual.idempotencyKey();
        if (idempotencyService == null || key == null || key.isBlank()) {
            return doSignIntent(intent, actual);
        }
        // 同一编号在途重发在幂等层串行，先到者提交后返回首次合同。
        return idempotencyService.execute("signIntent:" + intent.id(), key, actual, () -> doSignIntent(intent, actual), ContractRecord.class);
    }

    /** 第 773 条 773-R2（JDV-16）：签约可选的铺位——意向所在综合体的全部商铺与摊位，不按租赁状态过滤，与生效合同重叠由起草校验拦。 */
    public List<SpaceRentalStatusRecord> signSpaces(String intentId) {
        authorizationService.requirePlatformScope();
        LeasingIntentRecord intent = requireIntent(intentId);
        requireInReach(intent.projectId(), "leasing.convert", "签约意向不在本权限可触及的项目范围内");
        return contractRepository.listSpaceRentalRaw(intent.projectId(), LocalDate.now(LocalZone.ID));
    }

    /**
     * 第 773 条 773-R1（ENUM:259「看板对已签合同但尚未交付的铺位另加「已签待交」标注并关联合同与交付依据」；JDV-15、JDV-17）：合同必须带铺位。
     * 意向已有铺位的照用；没有的取签约时补选的，只用在本次建档与起草，不回写意向。
     */
    private LeasingIntentRecord withSignSpace(LeasingIntentRecord intent, String requestedSpaceId) {
        if (intent.intendedSpaceId() != null) {
            return intent;
        }
        String spaceId = trimToNull(requestedSpaceId);
        if (spaceId == null) {
            throw ApiException.badRequest("LEASING_SIGN_SPACE_REQUIRED", "请选择签约铺位");
        }
        SpaceRentalStatusRecord space = contractRepository.listSpaceRentalRaw(intent.projectId(), LocalDate.now(LocalZone.ID)).stream()
                .filter(row -> spaceId.equals(row.spaceId())).findFirst()
                .orElseThrow(() -> ApiException.badRequest("LEASING_SIGN_SPACE_NOT_ALLOWED", "签约铺位只能选本综合体的商铺或摊位"));
        return new LeasingIntentRecord(intent.id(), intent.leadId(), intent.stage(), spaceId, intent.intendedAreaSqm(), intent.rentTerms(),
                intent.lastStageChangeAt(), intent.lastStageChangeBy(), space.projectId(), intent.createdAt(), intent.updatedAt());
    }

    private ContractRecord doSignIntent(LeasingIntentRecord source, LeasingSignRequest actual) {
        if (!"pending_signing".equals(source.stage())) {
            throw ApiException.conflict("LEASING_INTENT_NOT_PENDING_SIGNING",
                    "只有待签约状态的意向才能签约");
        }
        LeasingIntentRecord intent = withSignSpace(source, actual.spaceId());
        String contractSubjectId = requireText(actual.contractSubjectId(), "contract_subject_id");
        String operationSubjectId = trimToNull(actual.operationSubjectId());
        String settlementSubjectId = trimToNull(actual.settlementSubjectId());
        // 1.4 决策A：merchant_id 空 → 签约自动建正式商户档案（带入线索/意向信息，四类主体默认同一公司=contractSubjectId）。
        String merchantId = trimToNull(actual.merchantId());
        if (merchantId == null) {
            merchantId = autoCreateMerchantForSign(intent, actual.cooperationForm());
            // AUD-003：签约建"四主体"权威绑定——与商户/合同/线索同一事务原子落库；缺此则权威表(business_entity_bindings)恒空、
            // 主体绑定页/结算/权限按权威表读取时会把正式商户当未绑定。经营/结算主体缺省=合同主体（默认同一公司，后续走既有变更流拆分）。
            createFourPartyBinding(intent, merchantId, contractSubjectId, operationSubjectId, settlementSubjectId,
                    actual.effectiveDate());
        }
        // 3.13：签约草稿带意向空间 → 起草即校验存在性+与生效合同冲突（早反馈，不等生效）。
        // 第三轮裁决第 1 条：纯提成意向签约录入的约定押金随草稿喂入（校验在 ContractService.createDraft）。
        ContractRecord contract = contractService.createDraft(new ContractDraftRequest(
                "lease-sign-" + intent.id(),
                merchantId, contractSubjectId,
                operationSubjectId != null ? operationSubjectId : contractSubjectId,
                settlementSubjectId != null ? settlementSubjectId : contractSubjectId,
                actual.effectiveDate(), actual.expiryDate(), intent.rentTerms(),
                null, null, actual.depositCent(), null, null, List.of(), intent.projectId(), null, List.of(intent.intendedSpaceId())),
                "leasing.convert"); // 复核：起草落地项目按签约码核一次（入口已按它核过意向项目），不另要 contract.draft.manage
        // CG-01：把起草的合同绑到来源意向（V442 leasing_intents.contract_id），合同生效后据此反查线索置已签约；
        // 线索状态此处不动（合同未经审批、未生效，不是已签约）。
        repository.bindIntentContract(intent.id(), contract.id());
        auditEventService.recordSuccess("leasing.intent.signed", "leasing.convert", "leasing_intent", intent.id(),
                null, actual.idempotencyKey(), Map.of("contract_id", contract.id(), "lead_id", intent.leadId(),
                        "contract_status", contract.lifecycleStatus()));
        return contract;
    }

    /**
     * CG-01（PGM「招商运营细则」：「合同审批全部通过、生效后转为已签约」）：合同生效后由合同域经端口调用，
     * 按合同反查签约起草时绑定的来源意向 → 线索，CAS 置 {@code signed} 并留痕 {@code leasing.lead.signed}。
     * 合同不是招商签约起草的（无绑定意向）或线索已是已签约时无事发生（幂等、不重复留痕）。
     * 在合同生效事务内执行（调用方 {@code ContractService.activate} 为 @Transactional），生效失败则线索不动。
     */
    @Override
    public void markSourceLeadSigned(String contractId, String idempotencyKey) {
        Optional<LeasingIntentRecord> intent = repository.findIntentByContractId(contractId);
        if (intent.isEmpty()) {
            return;
        }
        String leadId = intent.get().leadId();
        if (!repository.markLeadSignedIfNotSigned(leadId, Instant.now())) {
            return;
        }
        auditEventService.recordSuccess("leasing.lead.signed", "contract.lifecycle.activate", "leasing_lead", leadId,
                null, idempotencyKey, Map.of("contract_id", contractId, "intent_id", intent.get().id()));
    }

    /**
     * 1.4 决策A：签约无既有商户 → 自动建正式商户档案，带入线索联系人/业态/空间/面积（四类主体默认同一公司=contractSubjectId）。
     * 稳定 idempotency key（按意向）→ 重签命中同一商户、不重复建；租金条款随合同 draft 带入，商户档案后续可完善。
     */
    private String autoCreateMerchantForSign(LeasingIntentRecord intent, String cooperationForm) {
        LeasingLeadRecord lead = repository.findLeadById(intent.leadId()).orElse(null);
        String contactName = lead != null ? trimToNull(lead.contactName()) : null;
        String contactPhone = lead != null ? trimToNull(lead.contactPhone()) : null;
        String spaceCode = intent.intendedSpaceId() != null ? intent.intendedSpaceId()
                : (lead != null ? lead.intendedSpaceId() : null);
        java.math.BigDecimal area = intent.intendedAreaSqm() != null ? intent.intendedAreaSqm()
                : (lead != null ? lead.intendedAreaSqm() : null);
        MerchantRecord merchant = platformService.createMerchantOnLeasingSign(new MerchantProfileRequest(
                "lease-sign-merchant-" + intent.id(),
                "auto-created on leasing sign", List.of(),
                contactName != null ? contactName : ("招商签约商户-" + intent.id()),
                // V348 业态必填：线索意向业态直接带入（建线索时必选，1117-R3）。
                // FS-024：选「其他」时档案里还没有主管公司可填，走不触发必填的签约建档入口；补填前由结算/分账写口 409 守住。
                lead != null ? lead.intendedBusinessType() : null,
                null, null, null,
                contactName, contactPhone, contactName,
                spaceCode, area, area,
                // M009-003：合作方式只能是 HTML 六类之一，签约阶段未定＝空，不发明「leasing_auto」值；第十八批 DQ 段第 716 条 716-R3c：签约时选了合作方式的照登记
                //   （规矩 63：非自营〔含未定〕商户的运营主体不能是平台自己的公司，新建四类主体绑定时拦，整笔回滚）。
                null, null, null, cooperationForm, "active", intent.projectId()));
        return merchant.id();
    }

    /**
     * AUD-003：招商签约建立"四主体"权威绑定，复用治理域既有绑定能力（每商户唯一 active + 版本化变更）。
     * 稳定 idempotency key（按意向）→ 重签命中同一 active 绑定、不重复建。经营/结算主体缺省=合同主体（默认同一公司，后续可拆）。
     */
    private void createFourPartyBinding(LeasingIntentRecord intent, String merchantId, String contractSubjectId,
            String operationSubjectId, String settlementSubjectId, LocalDate effectiveFrom) {
        platformService.createBusinessEntityBinding(new BusinessEntityBindingRequest(
                "lease-sign-binding-" + intent.id(),
                "auto-created on leasing sign",
                List.of(),
                merchantId,
                operationSubjectId != null ? operationSubjectId : contractSubjectId,
                contractSubjectId,
                settlementSubjectId != null ? settlementSubjectId : contractSubjectId,
                effectiveFrom,
                "招商签约自动建立四主体权威绑定"), "leasing.convert");
    }

    // ============ 品牌库 ============
    public PageResponse<LeasingBrandRecord> listBrands() {
        return listBrands(1, DEFAULT_PAGE_SIZE);
    }

    public PageResponse<LeasingBrandRecord> listBrands(int page, int size) {
        authorizationService.requirePlatformScope();
        PageResponse<LeasingBrandRecord> result = scoped("leasing.brand.manage",
                scope -> repository.listBrandsPaged(scope, page, size), projects -> repository.listBrandsPaged(projects, page, size));
        auditEventService.recordSuccess("leasing.brand.viewed", "leasing.brand.manage", "leasing_brand", "all",
                null, null, Map.of("count", result.items().size(), "total", result.total()));
        return result;
    }

    public LeasingBrandRecord createBrand(LeasingBrandRequest request) {
        authorizationService.requirePlatformScope();
        LeasingBrandRequest actual = requireRequest(request);
        String type = requireEnum(actual.brandType(), BRAND_TYPES, "brand_type");
        // 18E（第 19 条 19-R2）：品牌落地项目＝请求 project_id，不带取本人项目（原先落空，本项目员工看不到）
        String projectId = landingProject(actual.projectId(), null, "leasing.brand.manage");
        Instant now = Instant.now();
        LeasingBrandRecord saved = repository.saveBrand(new LeasingBrandRecord(
                "brand_" + UUID.randomUUID(), requireText(actual.brandName(), "brand_name"), type,
                trimToNull(actual.businessType()), null, null, null, projectId, now, now));
        auditEventService.recordSuccess("leasing.brand.created", "leasing.brand.manage", "leasing_brand", saved.id(),
                null, actual.idempotencyKey(), Map.of("brand_type", type));
        return saved;
    }

    /** 拉黑/解黑品牌（高危需审批 leasing.brand.blacklist）。拉黑后同品牌新线索被 createLead 拦截。 */
    public LeasingBrandRecord blacklistBrand(String brandId, LeasingBrandBlacklistRequest request) {
        authorizationService.requirePlatformScope();
        LeasingBrandBlacklistRequest actual = requireRequest(request);
        LeasingBrandRecord ex = repository.findBrandById(requireText(brandId, "brand_id"))
                .orElseThrow(() -> ApiException.notFound("LEASING_BRAND_NOT_FOUND", "品牌不存在或已被删除"));
        requireInReach(ex.projectId(), "leasing.brand.blacklist", "品牌不在本权限可触及的项目范围内");
        Instant now = Instant.now();
        LeasingBrandRecord saved;
        if (actual.blacklist()) {
            String reason = requireText(actual.reason(), "reason");
            saved = repository.saveBrand(new LeasingBrandRecord(ex.id(), ex.brandName(), "blacklist",
                    ex.businessType(), reason, authorizationService.currentActor().id(), now, ex.projectId(),
                    ex.createdAt(), now));
        } else {
            saved = repository.saveBrand(new LeasingBrandRecord(ex.id(), ex.brandName(), "prospective",
                    ex.businessType(), null, null, null, ex.projectId(), ex.createdAt(), now));
        }
        auditEventService.recordSuccess("leasing.brand.blacklist_changed", "leasing.brand.blacklist", "leasing_brand",
                ex.id(), null, actual.idempotencyKey(), Map.of("blacklist", actual.blacklist()));
        return saved;
    }

    // ============ 跟进 ============
    public PageResponse<LeasingFollowUpRecord> listFollowUps(String refType, String refId) {
        return listFollowUps(refType, refId, 1, DEFAULT_PAGE_SIZE);
    }

    public PageResponse<LeasingFollowUpRecord> listFollowUps(String refType, String refId, int page, int size) {
        authorizationService.requirePlatformScope();
        // 招商工作台首屏无参加载=全量跟进；带 ref_type+ref_id=精确下钻（原语义保留）。
        boolean drillDown = trimToNull(refType) != null || trimToNull(refId) != null;
        if (drillDown) {
            String type = requireEnum(refType, FOLLOW_UP_REF_TYPES, "ref_type");
            String ref = requireText(refId, "ref_id");
            return scoped("leasing.lead.manage", scope -> repository.listFollowUpsByRefPaged(type, ref, scope, page, size),
                    projects -> repository.listFollowUpsByRefPaged(type, ref, projects, page, size));
        }
        return scoped("leasing.lead.manage", scope -> repository.listAllFollowUpsPaged(scope, page, size),
                projects -> repository.listAllFollowUpsPaged(projects, page, size));
    }

    @Transactional
    public LeasingFollowUpRecord createFollowUp(LeasingFollowUpRequest request) {
        authorizationService.requirePlatformScope();
        LeasingFollowUpRequest actual = requireRequest(request);
        String type = requireEnum(actual.refType(), FOLLOW_UP_REF_TYPES, "ref_type");
        String refId = requireText(actual.refId(), "ref_id");
        String leadId = "lead".equals(type) ? refId : requireIntent(refId).leadId();
        LeasingLeadRecord lead = requireLeadForUpdate(leadId, "leasing.lead.manage");
        Instant now = Instant.now();
        LeasingFollowUpRecord saved = repository.saveFollowUp(new LeasingFollowUpRecord(
                "follow_" + UUID.randomUUID(), type, refId, trimToNull(actual.method()),
                requireText(actual.content(), "content"), actual.nextPlanAt(),
                authorizationService.currentActor().id(), lead.projectId(), now));
        repository.saveLead(new LeasingLeadRecord(
                lead.id(), lead.contactName(), lead.contactPhone(), lead.source(), lead.intendedBusinessType(),
                lead.intendedSpaceId(), lead.intendedAreaSqm(), lead.brandId(), lead.ownerUserId(),
                "pending_follow_up".equals(lead.status()) ? "following_up" : lead.status(),
                lead.lostOrHoldReason(), now, lead.projectId(), lead.createdAt(), now));
        auditEventService.recordSuccess("leasing.follow_up.created", "leasing.lead.manage", "leasing_follow_up",
                saved.id(), null, actual.idempotencyKey(), Map.of("ref_type", type, "ref_id", refId));
        return saved;
    }

    // ============ helpers ============
    /** 3.2：项目员工读取按本项目过滤（organizationId=项目），平台管理员/全局平台员工 null=全量。 */
    private String currentProjectScope() {
        return authorizationService.currentProjectScopeQuietly().orElse(null);
    }

    /**
     * 18E（第 19 条 19-R2）（治理地图第 659 行「在所分配的权限内可以查看、处理该角色可查看项目的数据」）：列表按入口权限码可触及的项目取——
     * 平台管理员全量（scope 传空）；恰好只到本人项目的走原来的单项目查询；其余按可触及项目集合取。
     */
    private <T> PageResponse<T> scoped(String code, java.util.function.Function<String, PageResponse<T>> single,
            java.util.function.Function<java.util.Collection<String>, PageResponse<T>> reachable) {
        if (currentProjectScope() == null) {
            return single.apply(null);
        }
        var reach = authorizationService.projectReach(authorizationService.currentActor(), code);
        return reach.onlyOwnProject().map(single).orElseGet(() -> reachable.apply(reach.organizationIds()));
    }

    /**
     * 18E（第 19 条 19-R2）（治理地图第 659 行「角色能查看哪些项目，持有这类角色的员工就能在哪些项目新建记录」）：新建线索、品牌的落地项目＝请求 project_id，
     * 不带时取 fallback（线索的意向铺位所在项目），再不带取本人项目；须是项目且在该码可触及范围内，否则 403。平台管理员可不填（照旧落空）。
     */
    private String landingProject(String requested, String fallback, String code) {
        var actor = authorizationService.currentActor();
        boolean admin = authorizationService.isPlatformAdmin(actor);
        String landing = trimToNull(requested) != null ? trimToNull(requested) : fallback != null ? fallback
                : admin ? null : actor.organizationId();
        if (landing == null && admin) {
            return null;
        }
        if (landing == null || !platformService.projectExists(landing)
                || !(admin || authorizationService.canReachProject(actor, landing, code))) {
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "所选项目不在本权限可触及的项目范围内");
        }
        return landing;
    }

    private Optional<LeasingBrandRecord> findBlacklistedBrand(String brandId) {
        return brandId == null ? Optional.empty()
                : repository.findBrandById(brandId).filter(b -> "blacklist".equals(b.brandType()));
    }

    /** 拉黑前既有线索：品牌现为黑名单，且线索建于本次拉黑时点之前。 */
    private boolean createdBeforeBlacklisted(LeasingLeadRecord lead) {
        return findBlacklistedBrand(trimToNull(lead.brandId()))
                .map(b -> b.blacklistedAt() != null && lead.createdAt() != null && lead.createdAt().isBefore(b.blacklistedAt()))
                .orElse(false);
    }

    /** 3.13：意向空间传了就必须真实存在（空间=地产主数据，不允许挂空编号；不传=尚未定位，放行）；18E：且须属线索所在项目。 */
    private void requireSpaceExistsIfPresent(String spaceId, String projectId) {
        if (spaceId != null && !platformService.spaceExists(spaceId, projectId)) {
            throw ApiException.badRequest("LEASING_SPACE_NOT_FOUND", "意向铺位不存在：" + spaceId);
        }
    }

    private LeasingLeadRecord requireLead(String leadId) {
        return repository.findLeadById(requireText(leadId, "lead_id"))
                .orElseThrow(() -> ApiException.notFound("LEASING_LEAD_NOT_FOUND", "招商线索不存在或已被删除"));
    }

    private LeasingLeadRecord requireLeadForUpdate(String leadId, String permission) {
        authorizationService.requirePermission(permission);
        LeasingLeadRecord lead = repository.findLeadByIdForUpdate(requireText(leadId, "lead_id"))
                .orElseThrow(() -> ApiException.notFound("LEASING_LEAD_NOT_FOUND", "招商线索不存在或已被删除"));
        var actor = authorizationService.currentActor();
        if (!authorizationService.isPlatformAdmin(actor) && !authorizationService.isMasterAuthority(actor)
                && (lead.projectId() == null || !authorizationService.canReachProject(actor, lead.projectId(), permission))) {
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "招商线索不在本权限可触及的项目范围内");
        }
        return lead;
    }

    /**
     * 第十八批 G 段第 82 条 82a-R1（治理地图第 528 行「在该角色所含权限内」、第 659 行「逐个勾选的只能查看被选中的项目」）：
     * 既有对象所在项目须在该入口权限码可触及的范围内，否则 403 CROSS_PROJECT_FORBIDDEN；平台管理员与最高权限本人不受此限。
     */
    private void requireInReach(String projectId, String permission, String message) {
        var actor = authorizationService.currentActor();
        if (!authorizationService.isPlatformAdmin(actor) && !authorizationService.isMasterAuthority(actor)
                && (projectId == null || !authorizationService.canReachProject(actor, projectId, permission))) {
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", message);
        }
    }

    private LeasingIntentRecord requireIntent(String intentId) {
        return repository.findIntentById(requireText(intentId, "intent_id"))
                .orElseThrow(() -> ApiException.notFound("LEASING_INTENT_NOT_FOUND", "签约意向不存在或已被删除"));
    }

    private <T> T requireRequest(T request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
        }
        return request;
    }

    private String requireEnum(String value, Set<String> allowed, String field) {
        String t = requireText(value, field);
        if (!allowed.contains(t)) {
            throw ApiException.badRequest("VALIDATION_FAILED", field + " is invalid");
        }
        return t;
    }
}
