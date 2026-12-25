package com.complex.platform.settlement;

// 文件版本：V0.03

import static com.complex.platform.common.Strings.requireText;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.Hashing;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.EvidenceAttachmentValidator;
import com.complex.platform.governance.review.SupervisorReviewDecisionRecord;
import com.complex.platform.governance.review.SupervisorReviewEvaluateRequest;
import com.complex.platform.governance.review.SupervisorReviewRepository;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.settlement.JdbcSettlementConfigRetroRepository.CounterpartyRow;
import com.complex.platform.settlement.JdbcSettlementConfigRetroRepository.DayRow;
import com.complex.platform.settlement.JdbcSettlementConfigRetroRepository.RetroHead;
import com.complex.platform.settlement.RetroApplicationViews.RetroApplication;
import com.complex.platform.settlement.RetroApplicationViews.RetroOverview;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.CounterpartySettled;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroDay;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroDocument;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroExecution;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroParties;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroScope;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroVersion;
import com.complex.platform.settlement.SettlementConfigWriteRequests.RetroAbandonRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.RetroApplicationRequest;
import com.complex.platform.settlement.SettlementConfigWriteRequests.RetroCounterpartySettlementRequest;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Supplier;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 CR 段第 395 条与 DH 段共用框架（BSM:521「确需追溯适用到生效日之前的，属于例外，必须单独申请、说明追溯范围与理由，经最高权限审批后才可执行，
 * 追溯的范围与影响金额逐笔留痕。」；BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」；第十八批裁决 82）：追溯适用申请的流程。
 *
 * <p>提交、改交只预览（同一段 {@link #run} 包在保存点里、取到结果即回滚，已-12、已-13）：最高权限本人提交的待其点执行（pending_execute），其余进最高权限审批；
 * 批准回写、执行、补分在全局执行锁之后跑闸再落库（E1-R2 三）。要等对方结清的类批准后停在 approved，财务登记后同一请求接着执行（E1-R21）；
 * 申请人只能撤没批的（追-6、已-14②），已批准等对方结清的由最高权限点「不执行了」（2026-12-02 E1-Q2）。取数放 {@link RetroApplicationViews}，闸放 {@link RetroGates}。
 */
@Service
public class SettlementConfigRetroService {

    /** 统一审批策略动作（SupervisorReviewService 同名策略，最高权限）。 */
    public static final String ACTION = "settlement.config.retroactive_apply";
    public static final String OBJECT = "settlement_config_retro_application";
    static final String TABLE = "settlement_config_retro_applications";
    static final String MANAGE = "settlement.config.manage";
    static final String VIEW = "settlement.config.view";
    static final String FINANCE = "finance.ar_ap.manage";
    private static final Set<String> REASONS = Set.of("late_contract", "entry_error", "missing_config");

    private final JdbcSettlementConfigRetroRepository repository;
    private final RetroScopes scopes;
    private final RetroGates gates;
    private final RetroApplicationViews views;
    private final RetroNotices notices;
    private final IdempotencyService idempotency;
    private final SupervisorReviewService reviews;
    private final SupervisorReviewRepository reviewRepository;
    private final AuthorizationService auth;
    private final AuditEventService audit;
    private final EvidenceAttachmentValidator attachments;
    private final BusinessDayResolver businessDays;
    private final JdbcTemplate jdbc;
    private final PlatformTransactionManager transactions;

    public SettlementConfigRetroService(JdbcSettlementConfigRetroRepository repository, RetroScopes scopes, RetroGates gates,
                                        RetroApplicationViews views, RetroNotices notices, IdempotencyService idempotency,
                                        SupervisorReviewService reviews, SupervisorReviewRepository reviewRepository,
                                        AuthorizationService auth, AuditEventService audit, EvidenceAttachmentValidator attachments,
                                        BusinessDayResolver businessDays, JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.repository = repository;
        this.scopes = scopes;
        this.gates = gates;
        this.views = views;
        this.notices = notices;
        this.idempotency = idempotency;
        this.reviews = reviews;
        this.reviewRepository = reviewRepository;
        this.auth = auth;
        this.audit = audit;
        this.attachments = attachments;
        this.businessDays = businessDays;
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    /** 一次 run 的结果。 */
    record RunResult(List<RetroDocument> docs, Map<String, String> refs, RetroParties parties, RetroExecution exec, List<String> hints) {
    }

    /** 带闸的模式：提交与改交跑 submitBlockers；执行（批准、执行、补分）跑 {@link RetroGates#requireExecutable}。 */
    enum Mode { SUBMIT, EXECUTE }

    // ================= 读 =================

    /** 申请页：可申请的版本（按范围过滤）与最近的申请（不带明细）。 */
    @Transactional(readOnly = true)
    public RetroOverview overview() {
        auth.requirePermission(VIEW);
        auth.requirePlatformScope();
        AccessActor actor = auth.currentActor();
        List<RetroVersion> versions = new ArrayList<>();
        for (SettlementConfigRetroRecalculator r : scopes.all()) {
            r.versions().stream().filter(v -> reaches(actor, v, RetroScopes.platformWide(v), v.projectId() == null ? Set.of()
                    : Set.of(v.projectId()), VIEW) && r.visibleTo(actor, v)).forEach(versions::add);
        }
        AuthorizationService.ProjectReach reach = auth.projectReach(actor, VIEW);
        boolean everything = reach.platformAdmin();
        List<RetroHead> heads = repository.recent(everything, auth.allowsPlatformScope(actor, VIEW), reach.organizationIds());
        return new RetroOverview(versions, heads.stream().filter(h -> visible(actor, h)).map(views::row).toList());
    }

    /** 详情；不在范围的按不存在（不泄漏别家的存在）。 */
    @Transactional(readOnly = true)
    public RetroApplication detail(String id, Integer page, Integer size) {
        auth.requirePermission(VIEW);
        auth.requirePlatformScope();
        RetroHead head = repository.find(requireText(id, "id"));
        if (head == null || !reaches(auth.currentActor(), head, VIEW) || !visible(auth.currentActor(), head)) {
            throw notFound();
        }
        return views.detail(head, page, size, List.of());
    }

    /**
     * 第十八批 DH 段第 395 条 SVC-R9（追-125）：门票综合服务费申请某计费月的每张票——权限、平台域与可见性同 {@link #detail}；不是服务费类型、月不属于该申请
     * 404 RETRO_APPLICATION_NOT_FOUND。执行过的读逐票追溯记录，没执行的按申请的范围与版本现算、不加锁、不落库。
     */
    public SingleBarServiceFeeRetro.RetroServiceFeeTicketPage serviceFeeTickets(String id, String monthId, Integer page, Integer size) {
        auth.requirePermission(VIEW);
        auth.requirePlatformScope();
        RetroHead head = repository.find(requireText(id, "id"));
        if (head == null || !reaches(auth.currentActor(), head, VIEW)
                || !ComprehensiveServiceFeeRetroRecalculator.CONFIG_TYPE.equals(head.configType())) {
            throw notFound();
        }
        SettlementConfigRetroRecalculator r = scopes.recalculator(head.configType(), head.configId());
        boolean executed = "executed".equals(head.status());
        SingleBarServiceFeeRetro.RetroServiceFeeTicketPage result = ((ComprehensiveServiceFeeRetroRecalculator) r).tickets(head.id(), executed,
                executed ? null : scopes.of(head, r), requireText(monthId, "month_id"), page == null ? 1 : Math.max(1, page),
                size == null ? 50 : Math.max(1, Math.min(200, size)));
        if (result == null) {
            throw notFound();
        }
        return result;
    }

    // ================= 写 =================

    @Transactional
    public RetroApplication submit(RetroApplicationRequest request) {
        Validated v = validate(request);
        AccessActor actor = auth.currentActor();
        List<String> hints = new ArrayList<>();
        String id = idempotency.execute("settlementConfigSubmitRetroApplication", v.idem(), request, () -> {
            String landed = "scra_" + Hashing.idempotencyCode(actor.id() + "|" + v.idem());
            boolean master = auth.isMasterAuthority(actor);
            RetroHead head = head(landed, v, master ? "pending_execute" : "pending_review", actor.id());
            repository.insertApplication(head);
            hints.addAll(submitted(head, v, actor, master, "submitted", "settlement.config.retro_application.submitted"));
            return landed;
        }, String.class);
        return views.detail(repository.find(id), null, null, hints);
    }

    /** 退回后改交：同一编号、重新预览、换掉提交时的明细与各家、重新进审批（追-7）。 */
    @Transactional
    public RetroApplication resubmit(String id, RetroApplicationRequest request) {
        RetroHead current = requireOwnOrMaster(id, MANAGE);
        Validated v = validate(request);
        AccessActor actor = auth.currentActor();
        List<String> hints = new ArrayList<>();
        idempotency.execute("settlementConfigResubmitRetroApplication", v.idem(), new Keyed(id, request), () -> {
            RetroHead locked = repository.lock(current.id());
            if (!"returned".equals(locked.status())) {
                throw ApiException.conflict("RETRO_APPLICATION_NOT_EXECUTABLE", "只有已退回的申请可以改后再交");
            }
            boolean master = auth.isMasterAuthority(actor);
            RetroHead head = head(locked.id(), v, master ? "pending_execute" : "pending_review", locked.submittedBy());
            repository.resubmit(head);
            hints.addAll(submitted(head, v, actor, master, "resubmitted", "settlement.config.retro_application.resubmitted"));
            return locked.id();
        }, String.class);
        return views.detail(repository.find(id), null, null, hints);
    }

    /** 撤回：提交人本人或最高权限；待审、待执行、已退回的可撤（已-14②；已批准或已执行的不能撤，E1-Q2）。 */
    @Transactional
    public RetroApplication withdraw(String id, RetroAbandonRequest request) {
        RetroHead current = requireOwnOrMaster(id, MANAGE);
        String idem = requireText(request == null ? null : request.idempotencyKey(), "idempotency_key");
        AccessActor actor = auth.currentActor();
        idempotency.execute("settlementConfigWithdrawRetroApplication", idem, new Keyed(id, request), () -> {
            if (current.reviewId() != null && "pending_review".equals(current.status())) {
                reviews.cancelPendingReview(current.reviewId(), actor.id(), "追溯申请已撤回", true);
            }
            RetroHead locked = repository.lock(current.id());
            if (!Set.of("pending_review", "pending_execute", "returned").contains(locked.status())) {
                throw ApiException.conflict("RETRO_APPLICATION_NOT_WITHDRAWABLE", "已批准或已执行的不能撤");
            }
            repository.setStatus(locked.id(), "withdrawn", Instant.now());
            repository.event(locked.id(), "withdrawn", actor.id(), request.note(), null, null);
            audit.recordSuccess("settlement.config.retro_application.withdrawn", MANAGE, TABLE, locked.id(), null, idem,
                    Map.of("status_before", locked.status()));
            return locked.id();
        }, String.class);
        return views.detail(repository.find(id), null, null, List.of());
    }

    /**
     * 执行：待执行（最高权限本人提交的）只有最高权限本人可点；已批准且已登记对方结清的、已执行而有还没分的登记的，持结算配置管理且在范围内的人可点
     * （后者触发补分）；其余 409（E1-R3 三 2、E1-R21 三）。
     */
    @Transactional
    public RetroApplication execute(String id, RetroAbandonRequest request) {
        RetroHead current = requireInScope(id, MANAGE);
        String idem = requireText(request == null ? null : request.idempotencyKey(), "idempotency_key");
        AccessActor actor = auth.currentActor();
        boolean master = auth.isMasterAuthority(actor);
        if ("pending_execute".equals(current.status()) && !master) {
            throw ApiException.forbidden("MASTER_AUTHORITY_REQUIRED", "最高权限本人提交的追溯申请只能由最高权限本人执行");
        }
        idempotency.execute("settlementConfigExecuteRetroApplication", idem, new Keyed(id, request), () -> {
            RetroHead locked = repository.lock(current.id());
            SettlementConfigRetroRecalculator r = scopes.recalculator(locked.configType(), locked.configId());
            boolean registered = !repository.counterparty(locked.id()).isEmpty();
            switch (locked.status()) {
                case "pending_execute" -> {
                    if (!master) {
                        throw ApiException.forbidden("MASTER_AUTHORITY_REQUIRED", "最高权限本人提交的追溯申请只能由最高权限本人执行");
                    }
                    if (!registered && awaitsCounterparty(locked, r)) {
                        throw RetroGates.counterpartyRequired();
                    }
                    executeRound(locked, r, actor.id(), idem);
                }
                case "approved" -> {
                    if (!registered) {
                        throw RetroGates.counterpartyRequired();
                    }
                    executeRound(locked, r, actor.id(), idem);
                }
                case "executed" -> {
                    if (locked.remainderClosedAt() != null || !repository.hasUnallocatedSettlement(locked.id())) {
                        throw notExecutable();
                    }
                    executeRound(locked, r, actor.id(), idem);
                }
                default -> throw notExecutable();
            }
            return locked.id();
        }, String.class);
        return views.detail(repository.find(id), null, null, List.of());
    }

    /** 登记对方结清（E1-R21 一）：approved 的同一请求接着执行，已执行的跑补分；某道闸没过则登记保留、hints 写原因。 */
    @Transactional
    public RetroApplication registerCounterparty(String id, RetroCounterpartySettlementRequest request) {
        RetroHead current = requireInScope(id, FINANCE);
        SettlementConfigRetroRecalculator r = scopes.recalculator(current.configType(), current.configId());
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求体不能为空");
        }
        String idem = requireText(request.idempotencyKey(), "idempotency_key");
        if (!awaitsCounterparty(current, r)) {
            throw ApiException.conflict("RETRO_COUNTERPARTY_SETTLEMENT_NOT_NEEDED", r.needsCounterpartySettlement()
                    ? "这份申请里都是各收款方自己收的款，不用等对方结清" : "这类追溯不用等对方结清");
        }
        boolean atRate = Boolean.TRUE.equals(request.alreadyAtRate());
        long refunded = request.refundedCent() == null ? 0L : request.refundedCent();
        long paid = request.paidCent() == null ? 0L : request.paidCent();
        if (refunded < 0 || paid < 0 || (atRate ? refunded + paid != 0 : refunded + paid <= 0)) {
            throw ApiException.badRequest("VALIDATION_FAILED", atRate ? "对方已按此费率结过的登记 0 元，退回与补付都填 0"
                    : "请填对方真退回或我们真补付的金额（分），至少一项大于 0");
        }
        LocalDate settledOn;
        try {
            settledOn = LocalDate.parse(requireText(request.settledOn(), "settled_on"));
        } catch (DateTimeParseException error) {
            throw ApiException.badRequest("VALIDATION_FAILED", "结清日期须为有效日期");
        }
        if (settledOn.isAfter(LocalDate.now(com.complex.platform.common.LocalZone.ID))) {
            throw ApiException.badRequest("VALIDATION_FAILED", "结清日期不能晚于今天");
        }
        List<String> evidence = requireEvidence(request.evidenceAttachmentIds(), "请上传对账单等凭证");
        AccessActor actor = auth.currentActor();
        List<String> hints = new ArrayList<>();
        idempotency.execute("settlementConfigRegisterRetroCounterpartySettlement", idem, new Keyed(id, request), () -> {
            RetroHead locked = repository.lock(current.id());
            boolean open = Set.of("pending_review", "pending_execute", "approved").contains(locked.status())
                    || ("executed".equals(locked.status()) && locked.remainderClosedAt() == null);
            if (!open) {
                throw notExecutable();
            }
            List<CounterpartyRow> before = repository.counterparty(locked.id());
            if (before.stream().anyMatch(c -> c.alreadyAtRate() != atRate)) {
                throw ApiException.conflict("RETRO_COUNTERPARTY_AMOUNT_MISMATCH", "「对方已按此费率结过」与按金额登记不能同时有");
            }
            repository.insertCounterparty(locked.id(), new CounterpartyRow("scrcs_" + Hashing.idempotencyCode(locked.id() + "|" + idem), atRate,
                    refunded, paid, settledOn, evidence, request.note(), actor.id(), null));
            repository.event(locked.id(), "counterparty_settled", actor.id(), request.note(), refunded - paid, null);
            audit.recordSuccess("settlement.config.retro_application.counterparty_settled", FINANCE, TABLE, locked.id(), null, idem,
                    Map.of("already_at_rate", atRate, "refunded_cent", refunded, "paid_cent", paid));
            if ("approved".equals(locked.status()) || "executed".equals(locked.status())) {
                try {
                    nested(false, () -> {
                        executeRound(locked, r, actor.id(), idem);
                        return null;
                    });
                } catch (ApiException blocked) {
                    hints.add(blocked.getMessage());
                }
            }
            return locked.id();
        }, String.class);
        return views.detail(repository.find(id), null, null, hints);
    }

    /** 「不执行了」（2026-12-02 E1-Q2）：只有最高权限本人；已批准的作废，已执行还差的关掉还差那部分。 */
    @Transactional
    public RetroApplication abandon(String id, RetroAbandonRequest request) {
        RetroHead current = requireInScope(id, MANAGE);
        String idem = requireText(request == null ? null : request.idempotencyKey(), "idempotency_key");
        AccessActor actor = auth.currentActor();
        if (!auth.isMasterAuthority(actor)) {
            throw ApiException.forbidden("MASTER_AUTHORITY_REQUIRED", "「不执行了」只能由最高权限本人点");
        }
        idempotency.execute("settlementConfigAbandonRetroApplication", idem, new Keyed(id, request), () -> {
            RetroHead locked = repository.lock(current.id());
            Instant now = Instant.now();
            if ("approved".equals(locked.status())) {
                repository.setStatus(locked.id(), "abandoned", now);
            } else if ("executed".equals(locked.status()) && locked.remainderClosedAt() == null
                    && views.remaining(locked) > 0L) {
                repository.closeRemainder(locked.id(), actor.id(), now);
            } else {
                throw ApiException.conflict("RETRO_APPLICATION_NOT_ABANDONABLE", "只有已批准等对方结清的、或已执行还差对方补来的申请可以点不执行了");
            }
            repository.event(locked.id(), "abandoned", actor.id(), request.note(), null, null);
            audit.recordSuccess("settlement.config.retro_application.abandoned", MANAGE, TABLE, locked.id(), null, idem,
                    Map.of("status_before", locked.status()));
            return locked.id();
        }, String.class);
        return views.detail(repository.find(id), null, null, List.of());
    }

    /**
     * 最高权限审批结果回写（核对象、动作、持久化状态与申请上的审批单号）：驳回退回申请人（追-7）；批准时要等对方结清而还没登记的停在 approved
     * （申请里全是各收款方自己收的款不用等，第 1113 条），
     * 否则立即执行，闸在锁后跑，不过则 409、整个批准事务回滚、复核单仍待审（裁决 82、追-94）。
     */
    @EventListener
    @Transactional
    public void decided(SupervisorReviewDecisionRecord decision) {
        if (!OBJECT.equals(decision.objectType()) || !ACTION.equals(decision.actionType())
                || !List.of("approved", "rejected").contains(decision.reviewStatus())) {
            return;
        }
        var persisted = reviewRepository.findSupervisorReviewById(decision.reviewId()).orElse(null);
        RetroHead application = repository.lock(decision.objectId());
        if (persisted == null || !Objects.equals(persisted.objectId(), decision.objectId())
                || !Objects.equals(persisted.reviewStatus(), decision.reviewStatus())
                || application == null || !"pending_review".equals(application.status())
                || !Objects.equals(application.reviewId(), decision.reviewId())) {
            return;
        }
        String actor = auth.currentActor().id();
        if ("rejected".equals(decision.reviewStatus())) {
            String note = jdbc.queryForList("""
                    SELECT metadata->>'comment' FROM audit_events WHERE event_name = 'governance.supervisor_review.decided' AND business_id = ?
                     ORDER BY occurred_at DESC LIMIT 1
                    """, String.class, decision.reviewId()).stream().filter(Objects::nonNull).findFirst().orElse(null);
            repository.setStatus(application.id(), "returned", Instant.now());
            repository.event(application.id(), "returned", actor, note, null, null);
            audit.recordSuccess("settlement.config.retro_application.returned", MANAGE, TABLE, application.id(), null, null,
                    Map.of("review_id", decision.reviewId()));
            return;
        }
        SettlementConfigRetroRecalculator r = scopes.recalculator(application.configType(), application.configId());
        repository.event(application.id(), "approved", actor, null, null, null);
        audit.recordSuccess("settlement.config.retro_application.approved", MANAGE, TABLE, application.id(), null, null,
                Map.of("review_id", decision.reviewId()));
        if (awaitsCounterparty(application, r) && repository.counterparty(application.id()).isEmpty()) {
            repository.setStatus(application.id(), "approved", Instant.now());
            return;
        }
        executeRound(application, r, actor, null);
    }

    /** 按执行时明细判，还没执行的按提交时明细判。 */
    private boolean awaitsCounterparty(RetroHead head, SettlementConfigRetroRecalculator r) {
        return RetroGates.awaitsCounterparty(r, repository.items(head.id(), head.executedAt() == null ? "submitted" : "executed"),
                JdbcSettlementConfigRetroRepository.ItemRow::impactCent, JdbcSettlementConfigRetroRepository.ItemRow::collectedByOthers);
    }

    // ================= 核心 =================

    /**
     * 同一段代码既预览也执行（E1-R2 三）：全局执行锁 → 锁内时刻 → 取单据（锁后取，另一份刚执行的看得到）→ 闸（锁后、apply 之前）→ 按登记金额分到逐单
     * → 逐笔 apply → afterApply。preview 为真时由调用方包在保存点里回滚。
     */
    RunResult run(RetroScope scope, SettlementConfigRetroRecalculator r, Mode mode, boolean preview, int round, CounterpartySettled cp,
                  long priorTarget, boolean registered) {
        repository.lockExecution();
        Instant executedAt = repository.clockTimestamp();
        List<RetroDocument> docs = r.documents(scope);
        String dayProject = new TreeSet<>(scope.projectIds()).first();
        LocalDate executionDay = businessDays.businessDate(dayProject, null, executedAt);
        YearMonth executionMonth = YearMonth.from(executionDay);
        List<String> hints = List.of();
        if (mode == Mode.SUBMIT) {
            List<String> blockers = new ArrayList<>(r.submitBlockers(scope, docs));
            blockers.addAll(gates.poolBlockers(scope, r, docs));
            if (!blockers.isEmpty()) {
                throw ApiException.conflict("RETRO_NOT_ALLOWED", String.join("；", blockers));
            }
            hints = gates.hints(scope, r, docs, executionMonth, executedAt);
        } else {
            gates.requireExecutable(scope, r, docs, executionMonth, registered, executedAt);
        }
        Map<String, Long> targets = RetroCounterpartyAllocation.allocate(docs, cp);
        RetroParties parties = new RetroParties();
        RetroExecution exec = new RetroExecution(scope.applicationId(), scope, r.feeLabel(), executedAt, preview, executionDay,
                executionMonth.toString(), round, cp, targets, priorTarget, parties);
        Map<String, String> refs = new LinkedHashMap<>();
        for (RetroDocument doc : docs) {
            if (doc.impactCent() != 0L || r.keepsUnchanged()) {
                String ref = r.apply(exec, doc);
                if (ref != null) {
                    refs.put(doc.documentId(), ref);
                }
            }
        }
        r.afterApply(exec, docs);
        return new RunResult(docs, refs, parties, exec, hints);
    }

    /** 提交、改交的公共段：保存点里预览 → 存提交时明细与各家 → 进审批（非最高权限）→ 事件与留痕。返回提示。 */
    private List<String> submitted(RetroHead head, Validated v, AccessActor actor, boolean master, String event, String auditEvent) {
        RetroScope scope = new RetroScope(head.id(), v.scope().version(), head.retroFrom(), head.retroTo(), head.retroBefore(),
                Set.copyOf(head.projectIds()));
        RunResult preview = nested(true, () -> run(scope, v.r(), Mode.SUBMIT, true, 1, null, 0L, false));
        List<RetroDocument> docs = preview.docs();
        long impact = docs.stream().mapToLong(RetroDocument::impactCent).sum();
        int count = (int) docs.stream().filter(d -> d.impactCent() != 0L).count();
        repository.replaceSubmittedItems(head.id(), docs);
        repository.replaceSubmittedParties(head.id(), preview.parties());
        repository.setSubmitted(head.id(), impact, count, docs.size() - count);
        repository.event(head.id(), event, actor.id(), null, impact, count);
        Map<String, Object> metadata = new LinkedHashMap<>(Map.of("config_type", head.configType(), "config_id", head.configId(),
                "retro_from", head.retroFrom().toString(), "retro_to", head.retroTo().toString(), "reason_category", head.reasonCategory(),
                "project_ids", String.join(",", head.projectIds()), "submitted_impact_cent", impact, "item_count", count));
        if (master) {
            metadata.put("master_self_initiated", true);
        } else {
            String snapshot = views.snapshot(head, v.scope().version(), docs, preview.parties(), v.r().notes(scope, docs));
            var decision = reviews.evaluate(new SupervisorReviewEvaluateRequest(v.idem() + ":review", snapshot, head.evidenceAttachmentIds(),
                    ACTION, OBJECT, head.id(), Math.abs(impact), snapshot, null, List.of()));
            if (!"pending_review".equals(decision.reviewStatus()) || !"top_authority".equals(decision.approvalLevel())) {
                throw ApiException.conflict("RETRO_APPLICATION_APPROVAL_REQUIRED", "追溯适用申请必须进入最高权限审批");
            }
            repository.setReview(head.id(), decision.reviewId());
            metadata.put("review_id", decision.reviewId());
        }
        audit.recordSuccess(auditEvent, MANAGE, TABLE, head.id(), null, v.idem(), metadata);
        return preview.hints();
    }

    /** 执行一轮（首轮或补分轮）：落执行时明细、各家（累计）、日结关联、事件、留痕，提交后发通知。 */
    private void executeRound(RetroHead head, SettlementConfigRetroRecalculator r, String actorId, String idem) {
        RetroScope scope = scopes.of(head, r);
        int round = repository.rounds(head.id()) + 1;
        List<CounterpartyRow> settlements = repository.counterparty(head.id());
        CounterpartySettled cp = r.needsCounterpartySettlement()
                ? new CounterpartySettled(settlements.stream().mapToLong(CounterpartyRow::refundedCent).sum(),
                        settlements.stream().mapToLong(CounterpartyRow::paidCent).sum(),
                        settlements.stream().anyMatch(CounterpartyRow::alreadyAtRate))
                : null;
        long prior = round > 1 ? repository.executedNet(head.id()) : 0L;
        RunResult result = run(scope, r, Mode.EXECUTE, false, round, cp, prior, !settlements.isEmpty());
        List<RetroDocument> docs = result.docs();
        long impact = docs.stream().mapToLong(RetroDocument::impactCent).sum();
        int count = (int) docs.stream().filter(d -> d.impactCent() != 0L).count();
        repository.upsertExecutedItems(head.id(), docs, result.refs());
        repository.addExecutedParties(head.id(), result.parties());
        repository.replaceDays(head.id(), days(head.id(), docs));
        Instant at = result.exec().executedAt();
        repository.markExecuted(head.id(), impact, count, docs.size() - count, at);
        long increment = result.parties().rows().values().stream().mapToLong(sums -> sums[0] - sums[1]).sum(); // 本轮实际写出的，自收的补分轮不写
        repository.event(head.id(), round == 1 ? "executed" : "topped_up", actorId, null, round == 1 ? impact : increment, count);
        audit.recordSuccess(round == 1 ? "settlement.config.retro_application.executed" : "settlement.config.retro_application.topped_up",
                MANAGE, TABLE, head.id(), null, idem, Map.of("config_id", head.configId(), "item_count", count, "executed_impact_cent", impact,
                        "round", round, "retro_days", repository.days(head.id()).size()));
        notices.afterExecute(r, result.exec(), docs);
    }

    /** 日结关联（追-27）：按每份单据的 days 累计，空的按 (closeScope, businessDate) 落一行。 */
    private static List<DayRow> days(String applicationId, List<RetroDocument> docs) {
        Map<List<Object>, long[]> sums = new LinkedHashMap<>();
        for (RetroDocument doc : docs) {
            if (doc.impactCent() == 0L) {
                continue;
            }
            List<RetroDay> days = doc.days().isEmpty() && doc.closeScopeType() != null
                    ? List.of(new RetroDay(doc.closeScopeType(), doc.closeScopeId(), doc.businessDate(), doc.impactCent())) : doc.days();
            for (RetroDay day : days) {
                long[] s = sums.computeIfAbsent(List.of(day.scopeType(), day.scopeId(), day.day()), k -> new long[3]);
                s[0]++;
                s[day.signedCent() > 0 ? 1 : 2] += Math.abs(day.signedCent());
            }
        }
        List<DayRow> rows = new ArrayList<>();
        sums.forEach((k, s) -> rows.add(new DayRow(applicationId, (String) k.get(0), (String) k.get(1), (LocalDate) k.get(2), (int) s[0],
                s[1], s[2])));
        return rows;
    }

    /** 包在保存点里跑；rollback 为真时取到结果即回滚（预览），否则抛错才回滚到保存点。 */
    private <T> T nested(boolean rollback, Supplier<T> action) {
        TransactionTemplate template = new TransactionTemplate(transactions);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        return template.execute(status -> {
            T result = action.get();
            if (rollback) {
                status.setRollbackOnly();
            }
            return result;
        });
    }

    // ================= 校验与闸 =================

    private record Validated(String idem, SettlementConfigRetroRecalculator r, RetroScope scope, String category, String reason,
                             List<String> evidence) {
    }

    /** 申请请求（路径编号＋请求体）的幂等载荷。 */
    private record Keyed(String id, Object request) {
    }

    /** 提交与改交共用：取重算器与范围、范围闸（在幂等之前）、原因与附件。 */
    private Validated validate(RetroApplicationRequest request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求体不能为空");
        }
        auth.requirePermission(MANAGE);
        auth.requirePlatformScope();
        String idem = requireText(request.idempotencyKey(), "idempotency_key");
        SettlementConfigRetroRecalculator r = scopes.recalculator(requireText(request.configType(), "config_type"),
                requireText(request.configId(), "config_id"));
        RetroScope scope = scopes.of(request, r);
        RetroVersion version = scope.version();
        boolean platformWide = RetroScopes.platformWide(version);
        if (!reaches(auth.currentActor(), version, platformWide, platformWide ? Set.of() : scope.projectIds(), MANAGE)
                || !r.visibleTo(auth.currentActor(), version)) {
            throw outOfScope(platformWide);
        }
        String category = request.reasonCategory() == null ? "" : request.reasonCategory().trim();
        if (!REASONS.contains(category)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请选择原因：合同晚签、录错、漏配");
        }
        String reason = requireText(request.reason(), "reason");
        List<String> evidence = requireEvidence(request.evidenceAttachmentIds(), "必须上传合同或凭证");
        return new Validated(idem, r, scope, category, reason, evidence);
    }

    private RetroHead head(String id, Validated v, String status, String submittedBy) {
        RetroScope scope = v.scope();
        return new RetroHead(id, scope.version().configType(), scope.version().configId(), scope.from(), scope.to(), scope.before(),
                RetroScopes.platformWide(scope.version()), JdbcSettlementConfigRetroRepository.sortedProjects(scope.projectIds()),
                v.category(), v.reason(), v.evidence(), status, null, 0L, 0, 0, null, null, null, scope.version().summary(),
                v.r().feeLabel(), submittedBy, Instant.now(), null, null, null, null);
    }

    private List<String> requireEvidence(List<String> ids, String message) {
        List<String> evidence = ids == null ? List.of() : ids.stream().filter(s -> s != null && !s.isBlank()).map(String::trim).distinct().toList();
        if (evidence.isEmpty()) {
            throw ApiException.badRequest("VALIDATION_FAILED", message);
        }
        attachments.requireExisting(evidence, "evidence_attachment_ids");
        return evidence;
    }

    /** 范围闸（已-11、追-40）：全平台默认的只有管全部项目的人；其余须触及涉及的全部综合体。 */
    private boolean reaches(AccessActor actor, RetroVersion version, boolean platformWide, Set<String> projects, String permission) {
        return reaches(auth, actor, platformWide, projects, permission);
    }

    private static boolean reaches(AuthorizationService auth, AccessActor actor, boolean platformWide, Set<String> projects, String permission) {
        if (platformWide) {
            return auth.allowsPlatformScope(actor, permission);
        }
        return !projects.isEmpty() && projects.stream().allMatch(p -> auth.canReachProject(actor, p, permission));
    }

    /** 追溯激励与追溯申请同一道范围闸（E1-RF5 二「范围闸与追溯提交同一个」），在幂等之前。 */
    static void requireReach(AuthorizationService auth, AccessActor actor, RetroScope scope, String permission) {
        boolean platformWide = RetroScopes.platformWide(scope.version());
        if (!reaches(auth, actor, platformWide, platformWide ? Set.of() : scope.projectIds(), permission)) {
            throw outOfScope(platformWide);
        }
    }

    /** 第十八批 DH 段第 395 条 E1P-R4（第 355 条口径）：内部结算价版本本身看不到的，那份申请在列表与详情里也按不存在；别的五类不在此处收。 */
    // ponytail: 列表每份申请各取一次版本；最近申请条数有上限，量大了改成按版本编号批量取。
    private boolean visible(AccessActor actor, RetroHead head) {
        if (!InternalPriceRetroRecalculator.CONFIG_TYPE.equals(head.configType())) {
            return true;
        }
        SettlementConfigRetroRecalculator r = scopes.recalculator(head.configType(), head.configId());
        RetroVersion version = r.version(head.configId());
        return version == null || r.visibleTo(actor, version);
    }

    private boolean reaches(AccessActor actor, RetroHead head, String permission) {
        if (head.allProjects()) {
            return auth.allowsPlatformScope(actor, permission);
        }
        return !head.projectIds().isEmpty() && head.projectIds().stream().allMatch(p -> auth.canReachProject(actor, p, permission));
    }

    /** 按权限码取申请并过范围闸（在幂等之前）：不在范围 404（不泄漏），在范围但管不了 403。 */
    private RetroHead requireInScope(String id, String permission) {
        auth.requirePermission(permission);
        auth.requirePlatformScope();
        RetroHead head = repository.find(requireText(id, "id"));
        if (head == null || !reaches(auth.currentActor(), head, VIEW.equals(permission) ? VIEW : permission)) {
            if (head != null && reaches(auth.currentActor(), head, VIEW)) {
                throw outOfScope(head.allProjects());
            }
            throw notFound();
        }
        return head;
    }

    /** 撤回、改交：只有提交人本人或最高权限。 */
    private RetroHead requireOwnOrMaster(String id, String permission) {
        RetroHead head = requireInScope(id, permission);
        AccessActor actor = auth.currentActor();
        if (!actor.id().equals(head.submittedBy()) && !auth.isMasterAuthority(actor)) {
            throw ApiException.forbidden("RETRO_APPLICATION_SUBMITTER_ONLY", "只有提交人本人或最高权限可以撤回或改后再交");
        }
        return head;
    }

    static ApiException outOfScope(boolean platformWide) {
        return ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", platformWide ? "全平台默认的费率只有管全部项目的人能办"
                : "只能办自己管的综合体的追溯申请");
    }

    private static ApiException notFound() {
        return ApiException.notFound("RETRO_APPLICATION_NOT_FOUND", "追溯申请不存在");
    }

    private static ApiException notExecutable() {
        return ApiException.conflict("RETRO_APPLICATION_NOT_EXECUTABLE", "这份追溯申请现在不能执行或登记");
    }
}
