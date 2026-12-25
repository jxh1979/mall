package com.complex.platform.inventory;

// 文件版本：V0.15

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.MerchantDataReadScope;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.inventory.dto.HighValueReviewDecisionRequest;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static com.complex.platform.common.Strings.trimToNull;
import com.complex.platform.common.Strings;
import static com.complex.platform.common.Strings.requireText;

/**
 * R5 T6（库存域内自建）高价值复核服务（inventory_high_value_reviews）。
 *
 * <p>裁决②：高价值复核 = 库存域内自建，不复用 governance/SupervisorReview。替换旧"仅校验附件数≥2、
 * 复核未接入"现状——高价值的报损 {@code damage_report}、盘点差异 {@code stock_variance}，以及全部存酒作废
 * {@code saved_bottle_void}（第 1217 条，不分价值高低）<b>不直接生效</b>，改为：
 *
 * <ol>
 *   <li><b>建复核单（pending）</b>：要求<b>照片 + 视频双证据</b>（{@code photoAttachmentIds} 与
 *       {@code videoAttachmentIds} 各非空，真正区分类型）；{@code subjectId} 关联
 *       movement/adjustment/saved_bottle。事件 {@code inventory.high_value_review_created}。</li>
 *   <li><b>主管复核 {@link #review}（approve/reject）</b>：approve → 动作生效
 *       （存酒置 {@code cancelled}；报损/盘点差异落账由对应动作回调生效）；reject → 回滚（保持原态、不扣减）。
 *       写 reviewer/reason/reviewed_at，事件 {@code inventory.high_value_review_decided}。权限
 *       {@code inventory.high_value.review}。</li>
 * </ol>
 *
 * <p>本期仅 {@code saved_bottle_void} 由 {@link InventoryService#cancelSavedBottle} 接入活跃链路
 * （approve 回调把存酒由中间态置 cancelled，reject 让存酒回到作废前的状态）；{@code damage_report}/{@code stock_variance}
 * 子类型表与复核服务已支持，但报损/盘点差异入口尚未接复核（见类尾遗留说明），作为后续。
 */
@Service
public class InventoryHighValueReviewService {

    private static final int DEFAULT_PAGE = 1;
    private static final int DEFAULT_PAGE_SIZE = 50;

    static final String SUBJECT_SAVED_BOTTLE_VOID = "saved_bottle_void";
    static final String SUBJECT_DAMAGE_REPORT = "damage_report";
    static final String SUBJECT_STOCK_VARIANCE = "stock_variance";
    /**
     * OBS-13-02（BSM L1072「转库存之后的报废、赠送、内部使用等处置必须走审批并保留操作记录」；操作员裁决补充第十四批第 4 条
     * 「门店主管与财务审批」）：存酒库房（到期/放弃存酒转入）存货的出库与报废。subject 为待审调整单；门店主管与财务两道都批才扣库存，
     * 同赔付方案审批（{@link InventoryService#approveSavedBottleRemedy}）：角色各核权限码、审批人不得是发起人、两道不得同一人；最高权限除外。
     */
    static final String SUBJECT_SAVED_BOTTLE_STOCK_DISPOSAL = "saved_bottle_stock_disposal";
    /**
     * 第十八批 T 段第 157 条 157-R4（BSM:1112「达到既有高价值标准的商品仍执行原证据和审批要求。」）：高价值挂起订单转坏账，subject 为酒吧订单；
     * 批准由 {@link BarOrderBadDebtReviewPort} 转坏账损耗处理中，驳回撤回待复核标记。
     */
    public static final String SUBJECT_BAR_ORDER_BAD_DEBT = "bar_order_bad_debt";
    private static final String REVIEW_PERMISSION = "inventory.high_value.review";
    private static final Set<String> SUBJECT_TYPES =
            Set.of(SUBJECT_SAVED_BOTTLE_VOID, SUBJECT_DAMAGE_REPORT, SUBJECT_STOCK_VARIANCE, SUBJECT_SAVED_BOTTLE_STOCK_DISPOSAL,
                    SUBJECT_BAR_ORDER_BAD_DEBT);
    private static final Set<String> ADJUSTMENT_SUBJECTS =
            Set.of(SUBJECT_DAMAGE_REPORT, SUBJECT_STOCK_VARIANCE, SUBJECT_SAVED_BOTTLE_STOCK_DISPOSAL);
    private static final Set<String> DECISIONS = Set.of("approved", "rejected");

    private final InventoryRepository repository;
    private final IdempotencyService idempotencyService;
    private final AuditEventService auditEventService;
    private final AuthorizationService authorizationService;
    /**
     * 附件文件/类型校验器；未注入时不能提交或批准高价值复核。
     * 生产由 InventoryService 构造时透传 Spring bean。
     */
    private final com.complex.platform.evidence.EvidenceAttachmentValidator evidenceAttachmentValidator;
    private final MerchantDataReadScope readScope;
    /** 157-R4：高价值挂起订单转坏账复核的生效端口（酒吧域实现），由 InventoryService 交给本域内手建的实例。 */
    BarOrderBadDebtReviewPort barOrderBadDebtPort;

    // 本类同时是 Spring bean（挂起订单转坏账建单用）与 InventoryService 手 new 的域内组件。
    public InventoryHighValueReviewService(
            InventoryRepository repository,
            IdempotencyService idempotencyService,
            AuditEventService auditEventService,
            AuthorizationService authorizationService,
            com.complex.platform.evidence.EvidenceAttachmentValidator evidenceAttachmentValidator,
            MerchantDataReadScope readScope
    ) {
        this.repository = repository;
        this.idempotencyService = idempotencyService;
        this.auditEventService = auditEventService;
        this.authorizationService = authorizationService;
        this.evidenceAttachmentValidator = evidenceAttachmentValidator;
        this.readScope = readScope;
    }

    public PageResponse<InventoryHighValueReviewRecord> listHighValueReviews() {
        return readPage(
                "inventory.high_value_review.viewed",
                "inventory.high_value_review.view_failed",
                () -> {
                    // 第十八批第 24 条 24-R2：只持财务应收应付管理码、不持主管复核码的账号只列存酒库房存货处置单（财务那一道）。
                    boolean financeOnly = !authorizationService.currentActorHasPermission(REVIEW_PERMISSION)
                            && authorizationService.currentActorHasPermission(InventoryService.REMEDY_FINANCE_APPROVE);
                    // 同 requireReviewable 的口径：商户账号只列本商户的；平台管理员、最高权限全列；不挂商户的主管、财务只列可触及综合体里的三类
                    // 库存调整单（第 568 条；PGM:659），没建档的旧库位不列。外部人员办不了复核，照旧 403。
                    MerchantDataReadScope.Read read = readScope.forWrite(financeOnly ? InventoryService.REMEDY_FINANCE_APPROVE : REVIEW_PERMISSION);
                    Map<String, String> projects = read.projectIds() == null ? Map.of() : InventoryProjectScope.projectByLocation(repository);
                    return repository.listHighValueReviews().stream()
                            .filter(review -> read.merchantId() == null || read.merchantId().equals(review.merchantId()))
                            .filter(review -> read.projectIds() == null || (ADJUSTMENT_SUBJECTS.contains(review.subjectType())
                                    && Optional.ofNullable(projects.get(review.subjectSummary().locationId())).filter(read.projectIds()::contains).isPresent()))
                            .filter(review -> !financeOnly || SUBJECT_SAVED_BOTTLE_STOCK_DISPOSAL.equals(review.subjectType()))
                            .toList();
                });
    }

    /**
     * 建高价值复核单（pending）。要求照片 + 视频双证据各非空（替换"附件数≥2 不分类型"弱校验）。
     *
     * <p>在调用方动作事务内调用（如 cancelSavedBottle）：建单后调用方把对象置中间态（不直接生效）。
     *
     * @param idempotencySeed 复核单 id 派生种子（取调用方幂等键，确保同一动作幂等）
     * @param subjectType     damage_report / stock_variance / saved_bottle_void
     * @param subjectId       关联 movement/adjustment/saved_bottle id
     * @param merchantId      被复核对象的商户，平台物料为空
     * @param photoAttachmentIds 照片证据 id（必须非空）
     * @param videoAttachmentIds 视频证据 id（必须非空）
     * @return 建好的 pending 复核单
     */
    // 157-R4：酒吧挂起订单转坏账（bar 包）跨包建单，故公开。
    public InventoryHighValueReviewRecord createPending(
            String idempotencySeed,
            String subjectType,
            String subjectId,
            String merchantId,
            List<String> photoAttachmentIds,
            List<String> videoAttachmentIds
    ) {
        return createPending(idempotencySeed, subjectType, subjectId, merchantId, photoAttachmentIds, videoAttachmentIds, true);
    }

    /**
     * {@code requireDualEvidence=false} 仅用于存酒库房存货处置中非高价值的报废与出库：照片、视频不强制；传了的随复核单留存，
     * 供门店主管与财务审批时查看；两栏都传时同样核附件（第十八批 CX 段推出项 §2-10）。
     */
    InventoryHighValueReviewRecord createPending(
            String idempotencySeed,
            String subjectType,
            String subjectId,
            String merchantId,
            List<String> photoAttachmentIds,
            List<String> videoAttachmentIds,
            boolean requireDualEvidence
    ) {
        String type = normalizeAllowed(subjectType, SUBJECT_TYPES, "subject_type");
        String subject = requireText(subjectId, "subject_id");
        List<String> photos = requireDualEvidence ? requireNonEmptyList(photoAttachmentIds, "photo_attachment_ids") : cleaned(photoAttachmentIds);
        List<String> videos = requireDualEvidence ? requireNonEmptyList(videoAttachmentIds, "video_attachment_ids") : cleaned(videoAttachmentIds);
        // 双证据闭环：附件必须**真实存在**且类型对得上（照片栏必须是照片、视频栏必须是视频）。
        // 改造前只校两栏各自非空 —— 同一个随手编的假 id 填两栏就算「照片+视频双证据」。
        // 第十八批 CX 段推出项 §2-10：低价值两栏都传时提交当场同样核附件，与批准时的复核条件一致。
        if (requireDualEvidence || (!photos.isEmpty() && !videos.isEmpty())) {
            requireEvidence(photos, videos);
        }
        Instant now = Instant.now();
        com.complex.platform.access.AccessActor creator = authorizationService.currentActor();
        InventoryHighValueReviewRecord review = repository.saveHighValueReview(new InventoryHighValueReviewRecord(
                "hvr_" + slug(idempotencySeed + ":" + type + ":" + subject),
                type,
                subject,
                photos,
                videos,
                "pending",
                null,
                null,
                now,
                null,
                merchantId,
                creator == null ? null : creator.id(),
                null,
                null));
        auditEventService.recordSuccess(
                "inventory.high_value_review_created",
                "inventory.high_value.review",
                "inventory_high_value_review",
                review.id(),
                null,
                null,
                Map.of("subject_type", type, "subject_id", subject));
        return review;
    }

    /**
     * 第 568 条（BSM:576「最高权限本人发起的操作，不需要经过任何审批」）：最高权限建的复核单当场由本人批准（存酒库房处置主管、财务两道都记本人）并生效，
     * 返回 true；别人什么都不做，返回 false。对象置为待复核之后再调；照片视频建单时已核，不重复核。
     * effect 由调用方给：挂起订单转坏账的生效端口只装在 InventoryService 手建的实例上，酒吧域传自己的方法。
     */
    public boolean approveOwnByMaster(InventoryHighValueReviewRecord review, Consumer<InventoryHighValueReviewRecord> effect) {
        if (!currentIsMaster()) {
            return false;
        }
        String master = authorizationService.currentActor().id();
        String approver = SUBJECT_SAVED_BOTTLE_STOCK_DISPOSAL.equals(review.subjectType()) ? master : null;
        InventoryHighValueReviewRecord approved = new InventoryHighValueReviewRecord(
                review.id(), review.subjectType(), review.subjectId(), review.photoAttachmentIds(), review.videoAttachmentIds(),
                "approved", master, null, review.createdAt(), Instant.now(), review.merchantId(), review.createdBy(), approver, approver);
        effect.accept(approved);
        repository.saveHighValueReview(approved);
        auditEventService.recordSuccess("inventory.high_value_review_decided", REVIEW_PERMISSION, "inventory_high_value_review",
                review.id(), null, null, Map.of("review_status", "approved"));
        return true;
    }

    private boolean currentIsMaster() {
        return authorizationService.isMasterAuthority(authorizationService.currentActor());
    }

    /**
     * 主管复核 approve/reject。approve → 动作生效（按 subject_type 回调）；reject → 回滚（不扣减；存酒回到作废前的状态）。
     *
     * <p>{@code onApprove} 由调用域注入：对 {@code saved_bottle_void} 即把存酒由中间态置 cancelled。
     * reject 不调 {@code onApprove}（保持原态、不扣减）。两路均写 reviewer/reason/reviewed_at + 事件。
     */
    // AUD-020: this service is hand-newed by InventoryService/PurchaseRequestService (not a Spring proxy),
    // so the capability annotation here was dead (the aspect never matched). The gate now lives on the
    // proxied outward entry InventoryService.reviewHighValue(); this method is only reached via it.
    @Transactional
    public InventoryHighValueReviewRecord review(String reviewId, HighValueReviewDecisionRequest request) {
        return reviewInternal(reviewId, request, this::applyDecisionEffect);
    }

    /**
     * 供同域调用方在事务内复用的复核入口（带自定义生效回调）。Controller 走 {@link #review}。
     */
    InventoryHighValueReviewRecord reviewInternal(
            String reviewId,
            HighValueReviewDecisionRequest request,
            Consumer<InventoryHighValueReviewRecord> onApprove
    ) {
        String id = requireText(reviewId, "review_id");
        return executeWrite(
                "reviewHighValue:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                "inventory.high_value_review_decided",
                "inventory.high_value_review_decide_failed",
                () -> requireReviewable(id, request),
                () -> {
                    HighValueReviewDecisionRequest actual = requireRequest(request);
                    String decision = normalizeAllowed(actual.decision(), DECISIONS, "decision");
                    InventoryHighValueReviewRecord current = requireReviewable(id, actual);
                    if (!"pending".equals(current.reviewStatus())) {
                        throw ApiException.conflict(
                                "HIGH_VALUE_REVIEW_NOT_PENDING", "该高值复核不在待处理状态");
                    }
                    if (SUBJECT_SAVED_BOTTLE_STOCK_DISPOSAL.equals(current.subjectType())) {
                        return repository.saveHighValueReview(decideDisposal(current, actual, decision, onApprove));
                    }
                    // 审批角色只用于存酒库房存货处置：其余复核对象仍只认主管复核码（Controller 按 role 选码，这里堵住持财务码裁决普通复核）。
                    authorizationService.requirePermission(REVIEW_PERMISSION);
                    // 第十八批第 24 条 24-R3（PGM:529「申请人与直接受益人不得审批与自己相关的申请，转发不构成例外」）：同存酒库房处置分支。
                    if (authorizationService.currentActor().id().equals(current.createdBy()) && !currentIsMaster()) {
                        throw ApiException.conflict("HIGH_VALUE_REVIEW_SELF_APPROVAL", "审批人不得是发起人");
                    }
                    if ("approved".equals(decision)) {
                        requireEvidence(current.photoAttachmentIds(), current.videoAttachmentIds());
                    }
                    String reviewer = authorizationService.currentActor().id();
                    Instant now = Instant.now();
                    InventoryHighValueReviewRecord resolved = new InventoryHighValueReviewRecord(
                            current.id(), current.subjectType(), current.subjectId(),
                            current.photoAttachmentIds(), current.videoAttachmentIds(),
                            decision, reviewer, trimToNull(actual.reason()), current.createdAt(), now,
                            current.merchantId());
                    // approve → 动作生效（回调）；reject → 收口（报损/盘点差异置 rejected 不扣减，存酒回到作废前的状态）。
                    if ("approved".equals(decision) && onApprove != null) {
                        onApprove.accept(resolved);
                    } else if ("rejected".equals(decision)) {
                        applyRejectEffect(resolved);
                    }
                    return repository.saveHighValueReview(resolved);
                });
    }

    /**
     * 复核单存在（404）且本人办得了；在幂等之前跑一次，写内再判一次。C3：商户账号只办本商户的（含驳回），否则 403 CROSS_MERCHANT_FORBIDDEN。
     * 第 568 条（PGM:659、PGM:664）：三类库存调整单，不挂商户的主管、财务按所走那一道的权限码办可触及综合体里的，否则 403 CROSS_PROJECT_FORBIDDEN；
     * 存酒作废、挂起订单转坏账由本店主管办，不挂商户的员工照旧 403。
     */
    private InventoryHighValueReviewRecord requireReviewable(String id, HighValueReviewDecisionRequest request) {
        InventoryHighValueReviewRecord review = repository.findHighValueReviewByIdForUpdate(id)
                .orElseThrow(() -> ApiException.notFound("HIGH_VALUE_REVIEW_NOT_FOUND", "高值复核不存在或已被删除"));
        MerchantDataReadScope.Read read;
        if (ADJUSTMENT_SUBJECTS.contains(review.subjectType())) {
            boolean finance = SUBJECT_SAVED_BOTTLE_STOCK_DISPOSAL.equals(review.subjectType()) && request != null && "finance".equals(request.role());
            read = readScope.forWrite(finance ? InventoryService.REMEDY_FINANCE_APPROVE : REVIEW_PERMISSION);
        } else {
            read = new MerchantDataReadScope.Read(authorizationService.currentMerchantScope().orElse(null), null, null);
        }
        if (read.merchantId() != null && !read.merchantId().equals(review.merchantId())) {
            throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "该高值复核不属于当前商户");
        }
        if (read.projectIds() != null && repository.findStockAdjustmentByIdForUpdate(review.subjectId())
                .flatMap(adjustment -> InventoryProjectScope.projectOf(repository, adjustment.itemId(), adjustment.locationId()))
                .filter(read.projectIds()::contains).isEmpty()) {
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", AuthorizationService.PROJECT_OUT_OF_REACH);
        }
        return review;
    }

    /**
     * 存酒库房存货处置的两道审批（同赔付方案审批 {@link InventoryService#approveSavedBottleRemedy}）：role=supervisor 核门店主管复核码、
     * role=finance 核财务应收应付管理码；审批人不得是发起人；两道不得同一人；任一道驳回即驳回（不扣）；两道都批才回调扣库存。
     * 最高权限不受前两条限制，批一次两道都算过，已有人批的那一道不改（第 568 条，BSM:576）。
     */
    private InventoryHighValueReviewRecord decideDisposal(
            InventoryHighValueReviewRecord current,
            HighValueReviewDecisionRequest actual,
            String decision,
            Consumer<InventoryHighValueReviewRecord> onApprove
    ) {
        String role = requireText(actual.role(), "role");
        boolean supervisor = "supervisor".equals(role);
        if (!supervisor && !"finance".equals(role)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "role 须为 supervisor（门店主管）或 finance（财务）");
        }
        authorizationService.requirePermission(supervisor ? InventoryService.REMEDY_SUPERVISOR_APPROVE : InventoryService.REMEDY_FINANCE_APPROVE);
        String approver = authorizationService.currentActor().id();
        boolean master = currentIsMaster();
        if (approver.equals(current.createdBy()) && !master) {
            throw ApiException.conflict("HIGH_VALUE_REVIEW_SELF_APPROVAL", "审批人不得是发起人");
        }
        String supervisorBy = current.supervisorApprovedBy();
        String financeBy = current.financeApprovedBy();
        if ("approved".equals(decision)) {
            if (approver.equals(supervisor ? financeBy : supervisorBy) && !master) {
                throw ApiException.conflict("HIGH_VALUE_REVIEW_SAME_APPROVER", "门店主管审批与财务审批不得由同一人完成");
            }
            supervisorBy = supervisor || (master && supervisorBy == null) ? approver : supervisorBy;
            financeBy = !supervisor || (master && financeBy == null) ? approver : financeBy;
        }
        boolean done = "rejected".equals(decision) || (supervisorBy != null && financeBy != null);
        InventoryHighValueReviewRecord resolved = new InventoryHighValueReviewRecord(
                current.id(), current.subjectType(), current.subjectId(),
                current.photoAttachmentIds(), current.videoAttachmentIds(),
                done ? decision : "pending", approver, trimToNull(actual.reason()), current.createdAt(), done ? Instant.now() : null,
                current.merchantId(), current.createdBy(), supervisorBy, financeBy);
        if ("rejected".equals(decision)) {
            applyRejectEffect(resolved);
        } else if (done) {
            // 两栏都有（高价值建单时强制，低价值两栏都传时建单已核）才在批准时复核附件。
            if (!current.photoAttachmentIds().isEmpty() && !current.videoAttachmentIds().isEmpty()) {
                requireEvidence(current.photoAttachmentIds(), current.videoAttachmentIds());
            }
            onApprove.accept(resolved);
        }
        return resolved;
    }

    /** 照片＋视频双证据：两栏非空、附件真实存在且类型对得上（第十八批第 24 条 24-R4 起盘点差异复用）。 */
    void requireEvidence(List<String> photos, List<String> videos) {
        requireGenuineEvidence(requireNonEmptyList(photos, "photo_attachment_ids"), requireNonEmptyList(videos, "video_attachment_ids"));
    }

    /** 第 794 条：传了的照片、视频必须真实存在且类型对得上；空栏放行——要不要传由各业务闸定。 */
    void requireGenuineEvidence(List<String> photos, List<String> videos) {
        if (photos.isEmpty() && videos.isEmpty()) {
            return;
        }
        if (evidenceAttachmentValidator == null) {
            throw ApiException.conflict("EVIDENCE_STORAGE_UNAVAILABLE", "无法核实证据文件");
        }
        evidenceAttachmentValidator.requirePhotos(photos, "photo_attachment_ids");
        evidenceAttachmentValidator.requireVideos(videos, "video_attachment_ids");
    }

    /**
     * approve 生效分发：
     * <ul>
     *   <li>{@code saved_bottle_void} → 存酒由中间态 {@code disputed_frozen} 置 {@code cancelled}；</li>
     *   <li>{@code damage_report}/{@code stock_variance} → 调整单由 {@code pending_review} 真正扣减库存并置
     *       {@code completed}（即此前未即时扣减的报损/盘点差异，approve 时才落库存变更）。</li>
     *   <li>{@code bar_order_bad_debt}（157-R4）→ 酒吧挂起订单转坏账损耗处理中（端口回调，同一事务）。</li>
     * </ul>
     */
    void applyDecisionEffect(InventoryHighValueReviewRecord resolved) {
        if (SUBJECT_SAVED_BOTTLE_VOID.equals(resolved.subjectType())) {
            SavedBottleRecord bottle = loadSavedBottleScoped(resolved.subjectId());
            SavedBottleRecord b = bottle;
            repository.saveSavedBottle(new SavedBottleRecord(
                    b.id(), b.customerId(), b.barProjectId(), b.itemId(), b.bottleName(),
                    b.initialQuantity(), b.remainingQuantity(), b.unit(), b.expireAt(),
                    "cancelled", b.evidenceAttachmentIds(), b.createdAt(), Instant.now(),
                    b.merchantId(), b.isHighValue(), b.highValueThresholdCents(),
                    b.bottleLabelValue(), b.customerNameOrNickname(),
                    b.customerPhone(), b.customerPhoneHash(), b.registrationPhotoRefs(), b.manualNote(),
                    b.transferredAt(), b.transferToNameOrNickname(), b.transferToPhone(), b.transferToPhoneHash(),
                    b.remedyOfSavedBottleId(), b.custodianEntityId(), b.pickupLocation(), b.handedOverAt(), b.handoverId()));
        } else if (ADJUSTMENT_SUBJECTS.contains(resolved.subjectType())) {
            StockAdjustmentRecord adjustment = loadAdjustmentPending(resolved.subjectId());
            // approve → 真正扣减（报损/盘点差异/存酒库房处置均为减少库存）+ 置 completed；存酒库房处置的流水类型取原出库或报损类型。
            Integer volumeMl = adjustment.volumeMl();
            int affected = repository.atomicDecreaseStockBalance(
                    adjustment.itemId(), adjustment.locationId(), adjustment.quantity(),
                    authorizationService.currentMerchantIdQuietly().orElse(null), volumeMl == null ? 0 : volumeMl);
            if (affected == 0) {
                throw ApiException.conflict("STOCK_INSUFFICIENT", volumeMl == null ? "可用库存不足" : "该库位已开瓶余量不足");
            }
            // 2e：高价值复核 approve 扣减（报损/盘点差异）也 FEFO 逐批扣批次 quantity，与 stock-movement 出库口径一致。
            int remaining = adjustment.quantity();
            for (InventoryStockBatchRecord batch : repository.listActiveBatchesForConsumption(
                    adjustment.itemId(), adjustment.locationId())) {
                if (remaining <= 0) {
                    break;
                }
                int take = Math.min(remaining, batch.quantity());
                if (repository.atomicDecreaseBatchQuantity(batch.id(), take) > 0) {
                    remaining -= take;
                }
            }
            // 裁决#7 守恒账本：高价值报损/盘点差异 approve 时才真正扣减余额，必须在同事务（@Transactional review）
            // 补写一条 inventory_stock_movements，否则此前 pending_review 阶段未写、approve 落账亦无流水，
            // "按流水重建库存"将缺这笔核减、内部人高价值报损无痕迹。
            // movement_type 忠实取 adjustment_type（报损族 loss/damage/waste、盘点差异 count_correction，均为减少 → 源库位出）。
            // 第十八批 G 段 82b-R6（第十八批裁决 18「按业务发生地」）：流水记到该库存行（物品＋库位）所在项目，不是复核人本人项目。
            String bookProject = repository.findStockBalanceProjectId(adjustment.itemId(), adjustment.locationId())
                    .orElseGet(() -> authorizationService.currentProjectScopeQuietly().orElse(null));
            repository.saveStockMovement(new StockMovementRecord(
                    "movement_" + slug(adjustment.id() + ":hv_approve"),
                    adjustment.adjustmentType(),
                    adjustment.itemId(),
                    adjustment.locationId(),
                    null,
                    adjustment.quantity(),
                    // V296：高价值报损/盘点差异为出库，成本由仓储层按移动加权均价自动定稿（不用申报单价）。
                    null,
                    null,
                    "inventory_stock_adjustment",
                    adjustment.id(),
                    null,
                    null,
                    adjustment.evidenceAttachmentIds(),
                    "completed",
                    Instant.now(),
                    adjustment.merchantId(),
                    volumeMl,
                    null
            ), bookProject);
            repository.saveStockAdjustment(withAdjustmentStatus(adjustment, "completed"));
        } else if (SUBJECT_BAR_ORDER_BAD_DEBT.equals(resolved.subjectType())) {
            barOrderBadDebtPort.approved(resolved.subjectId(), resolved.id(), resolved.reviewerUserId());
        }
    }

    /** reject 收口：报损/盘点差异调整单由 {@code pending_review} 置 {@code rejected}（不扣减）；存酒作废不生效，存酒回到作废前的状态。 */
    private void applyRejectEffect(InventoryHighValueReviewRecord resolved) {
        if (SUBJECT_SAVED_BOTTLE_VOID.equals(resolved.subjectType())) {
            // 第十八批 BD 段第 361 条 361-R1（第十八批裁决 14「必须照片＋视频＋主管复核才生效」；裁决 58 争议由门店主管二选一了结）：
            // 驳回即作废不生效——原来存酒中的回到存酒中照常可取，原来争议中的回到争议中待门店主管了结。
            SavedBottleRecord bottle = loadSavedBottleScoped(resolved.subjectId());
            repository.saveSavedBottle(InventoryService.savedBottleWith(bottle,
                    repository.findSavedBottleVoidPriorStatus(bottle.id()).orElseThrow(), bottle.remainingQuantity(), Instant.now()));
        } else if (ADJUSTMENT_SUBJECTS.contains(resolved.subjectType())) {
            StockAdjustmentRecord adjustment = loadAdjustmentPending(resolved.subjectId());
            repository.saveStockAdjustment(withAdjustmentStatus(adjustment, "rejected"));
        } else if (SUBJECT_BAR_ORDER_BAD_DEBT.equals(resolved.subjectType())) {
            barOrderBadDebtPort.rejected(resolved.subjectId(), resolved.id(), resolved.reviewerUserId());
        }
    }

    private SavedBottleRecord loadSavedBottleScoped(String subjectId) {
        SavedBottleRecord bottle = repository.findSavedBottleByIdForUpdate(subjectId)
                .orElseThrow(() -> ApiException.notFound("SAVED_BOTTLE_NOT_FOUND", "存酒记录不存在或已被删除"));
        Optional<String> scope = authorizationService.currentMerchantScope();
        if (scope.isPresent() && !scope.get().equals(bottle.merchantId())) {
            throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN",
                    "该存酒记录不属于当前商户");
        }
        return bottle;
    }

    private StockAdjustmentRecord loadAdjustmentPending(String subjectId) {
        StockAdjustmentRecord adjustment = repository.findStockAdjustmentByIdForUpdate(subjectId)
                .orElseThrow(() -> ApiException.notFound(
                        "STOCK_ADJUSTMENT_NOT_FOUND", "库存调整不存在或已被删除"));
        Optional<String> scope = authorizationService.currentMerchantIdQuietly();
        if (scope.isPresent() && !scope.get().equals(adjustment.merchantId())) {
            throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN",
                    "该库存调整不属于当前商户");
        }
        if (!"pending_review".equals(adjustment.status())) {
            throw ApiException.conflict(
                    "STOCK_ADJUSTMENT_NOT_PENDING", "该库存调整不在待审核状态");
        }
        return adjustment;
    }

    private StockAdjustmentRecord withAdjustmentStatus(StockAdjustmentRecord a, String status) {
        return new StockAdjustmentRecord(
                a.id(), a.itemId(), a.locationId(), a.adjustmentType(), a.quantity(), a.reason(),
                a.evidenceAttachmentIds(), status, a.createdAt(), a.merchantId(), a.unitCostCents(),
                a.volumeMl(), a.createdBy(), a.photoAttachmentIds(), a.videoAttachmentIds(), a.consumedBatches());
    }

    private InventoryHighValueReviewRecord executeWrite(
            String operationId,
            String idempotencyKey,
            Object request,
            String successEvent,
            String failureEvent,
            Runnable gate,
            Supplier<InventoryHighValueReviewRecord> action
    ) {
        try {
            gate.run();
            return idempotencyService.execute(
                    operationId,
                    idempotencyKey,
                    request,
                    () -> {
                        InventoryHighValueReviewRecord response = action.get();
                        auditEventService.recordSuccess(
                                successEvent,
                                "inventory.high_value.review",
                                "inventory_high_value_review",
                                response.id(),
                                null,
                                idempotencyKey,
                                Map.of("operation_id", operationId, "review_status", response.reviewStatus()));
                        return response;
                    },
                    InventoryHighValueReviewRecord.class);
        } catch (RuntimeException exception) {
            auditEventService.recordFailure(
                    failureEvent,
                    "inventory.high_value.review",
                    "inventory_high_value_review",
                    "unknown",
                    null,
                    idempotencyKey,
                    codeOf(exception));
            throw exception;
        }
    }

    private PageResponse<InventoryHighValueReviewRecord> readPage(
            String successEvent,
            String failureEvent,
            Supplier<List<InventoryHighValueReviewRecord>> supplier
    ) {
        try {
            List<InventoryHighValueReviewRecord> items = supplier.get();
            auditEventService.recordSuccess(
                    successEvent, "inventory.high_value.review", "inventory_high_value_review",
                    "all", null, null, Map.of("count", items.size()));
            return new PageResponse<>(items, DEFAULT_PAGE, DEFAULT_PAGE_SIZE, items.size());
        } catch (RuntimeException exception) {
            auditEventService.recordFailure(
                    failureEvent, "inventory.high_value.review", "inventory_high_value_review",
                    "all", null, null, codeOf(exception));
            throw exception;
        }
    }

    private <T> T requireRequest(T request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
        }
        return request;
    }

    static List<String> cleaned(List<String> value) {
        return value == null ? List.of() : value.stream().map(Strings::trimToNull).filter(java.util.Objects::nonNull).toList();
    }

    private List<String> requireNonEmptyList(List<String> value, String fieldName) {
        List<String> cleaned = cleaned(value);
        if (cleaned.isEmpty()) {
            // 第十八批 AY 段 269-R2（PGM:287）：字段键打头，写响应体时经 FieldLabels.translate 译成「照片附件／视频附件不能为空：……」，日志仍留英文键。
            throw ApiException.badRequest("HIGH_VALUE_EVIDENCE_REQUIRED",
                    fieldName + " 不能为空：须照片+视频双证据");
        }
        return cleaned;
    }

    private String normalizeAllowed(String value, Set<String> allowed, String fieldName) {
        String normalized = requireText(value, fieldName).toLowerCase(Locale.ROOT);
        if (!allowed.contains(normalized)) {
            throw ApiException.badRequest("VALIDATION_FAILED", fieldName + " is invalid");
        }
        return normalized;
    }

    private String slug(String seed) {
        return com.complex.platform.common.Hashing.idempotencyCode(requireText(seed, "seed"));
    }

    private String codeOf(RuntimeException exception) {
        if (exception instanceof ApiException apiException) {
            return apiException.code();
        }
        return "INTERNAL_ERROR";
    }
}
