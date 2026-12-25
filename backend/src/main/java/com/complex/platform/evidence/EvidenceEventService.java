package com.complex.platform.evidence;

// 文件版本：V0.24

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.dto.EvidenceAttachmentBindRequest;
import com.complex.platform.evidence.dto.EvidenceAttachmentCompleteRequest;
import com.complex.platform.evidence.dto.EvidenceAttachmentUploadIntentRequest;
import com.complex.platform.evidence.dto.EvidenceReviewRequest;
import com.complex.platform.evidence.dto.EventBatchRequest;
import com.complex.platform.evidence.dto.TerminalEventItemRequest;
import java.time.Instant;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Pattern;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static com.complex.platform.common.Strings.trimToNull;
import static com.complex.platform.common.Strings.requireText;

@Service
public class EvidenceEventService {

    private static final String CREATE_PERMISSION = "evidence.event.create";
    private static final String VIEW_PERMISSION = "evidence.event.view";
    private static final int DEFAULT_LIMIT = 20;
    private static final int MAX_LIMIT = 200;

    private final EvidenceEventRepository repository;
    private final IdempotencyService idempotencyService;
    private final AuditEventService auditEventService;
    private final AuthorizationService authorizationService;
    private final AuditedOperationExecutor executor;

    /** 证据文件本地存储。字段注入免改既有构造点；单测未注入=null（上传端点报存储不可用）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    EvidenceFileStorage fileStorage;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.dealer.JdbcDealerRepository dealerRepository;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.dealer.JdbcDealerOrderRepository dealerOrders;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.finance.FinanceRepository dealerFinance;

    @org.springframework.beans.factory.annotation.Autowired
    com.complex.platform.facility.SiteEntryReportRepository siteEntries;
    @org.springframework.beans.factory.annotation.Autowired
    com.complex.platform.dealer.JdbcDealerPortalRepository dealerPortalAccounts;
    @org.springframework.beans.factory.annotation.Autowired
    com.complex.platform.customer.TicketRewardConfigService ticketRewardConfigs;
    @org.springframework.beans.factory.annotation.Autowired
    com.complex.platform.inventory.InventoryQuarantineService quarantines;
    @org.springframework.beans.factory.annotation.Autowired
    com.complex.platform.dealer.DealerReturnFinancialService dealerReturns;
    @org.springframework.beans.factory.annotation.Autowired
    com.complex.platform.energy.EnergyService energy;
    @org.springframework.beans.factory.annotation.Autowired
    com.complex.platform.access.staff.PayrollTaxService payrollTaxes;
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.beans.factory.ObjectProvider<com.complex.platform.access.staff.StaffPayrollService> staffPayroll;
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.beans.factory.ObjectProvider<com.complex.platform.bar.BarPayrollRuleService> barPayrollRules;
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.beans.factory.ObjectProvider<com.complex.platform.finance.FinancePayrollService> payrollFinance;
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.beans.factory.ObjectProvider<com.complex.platform.amusement.AmusementBusinessDayService> amusementBusinessDays;
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.beans.factory.ObjectProvider<com.complex.platform.bar.BarBusinessDayService> barBusinessDays;
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.beans.factory.ObjectProvider<com.complex.platform.bar.BarShiftService> barShifts;
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.beans.factory.ObjectProvider<com.complex.platform.inventory.PurchaseWorkflowService> purchaseWorkflows;
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.beans.factory.ObjectProvider<com.complex.platform.amusement.AmusementSessionLifecycleService> amusementSessions;
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.beans.factory.ObjectProvider<com.complex.platform.facility.FacilityEquipmentScrapService> facilityScraps;
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.beans.factory.ObjectProvider<com.complex.platform.finance.FinanceReconciliationDifferenceService> reconciliationDifferences;
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.beans.factory.ObjectProvider<com.complex.platform.finance.FinanceService> lockedBackfills;
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.beans.factory.ObjectProvider<ManualBackfillService> manualBackfills;
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.beans.factory.ObjectProvider<com.complex.platform.dividend.DividendCloseoutService> dividendCloseouts;
    // 第十八批 BK 段第 384 条 384-R3：盘点差异证据按盘点单范围闸（不挂商户的财务 BP、平台库管也能传、能看）。
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.beans.factory.ObjectProvider<com.complex.platform.inventory.InventoryProjectScope> stocktakeScopes;
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.beans.factory.ObjectProvider<com.complex.platform.inventory.InventoryDamageReportService> damageReports;
    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.beans.factory.ObjectProvider<com.complex.platform.customer.StoredValueCounterTopupCorrectionService> counterTopupCorrections;

    public EvidenceEventService(
            EvidenceEventRepository repository,
            IdempotencyService idempotencyService,
            AuditEventService auditEventService,
            AuthorizationService authorizationService
    ) {
        this.repository = repository;
        this.idempotencyService = idempotencyService;
        this.auditEventService = auditEventService;
        this.authorizationService = authorizationService;
        this.executor = new AuditedOperationExecutor(idempotencyService, auditEventService);
    }

    @Transactional
    public EventBatchResponse createEvents(EventBatchRequest request) {
        return executeWrite(
                "createEvidenceEvents",
                request == null ? null : request.idempotencyKey(),
                request,
                EventBatchResponse.class,
                () -> create(request)
        );
    }

    public com.complex.platform.common.api.PageResponse<EvidenceEventRecord> listEvents(int page, int size) {
        int safeSize = size <= 0 ? DEFAULT_LIMIT : Math.min(size, MAX_LIMIT);
        int safePage = page < 1 ? 1 : page;
        // 第十八批 BA 段第 324 条 324-R2：读范围同操作留痕（AuditEventService.ReadScope）。
        AuditEventService.ReadScope scope = AuditEventService.ReadScope.of(authorizationService, VIEW_PERMISSION);
        return executor.readPageResult(
                AuditedOperation.of("evidence.event_viewed", "evidence.event_view_failed", VIEW_PERMISSION, "evidence_event"),
                () -> repository.listPage(safePage, safeSize, scope.merchantId(), scope.projectIds()));
    }

    /**
     * 真·上传：收 multipart 字节 → 落盘 → 一步写成 {@code uploaded} 态的附件行，返回可直接引用的附件 id。
     *
     * <p>与既有 upload-intent/bind/complete 三段式的关系：那三段是给「客户端直传对象存储」准备的，
     * 但仓里从来没有对象存储实现（{@code upload_url} 是硬编码假串），后台也没有任何上传 UI，
     * 结果就是「高价值报损/盘点差异/存酒作废必须照片+视频双证据」在业务人员侧无法执行、附件 id 全是假串。
     * 本方法是业务人员真正能用的那条路：一次请求传完，服务端认字节、服务端定 content_type。
     *
     * <p>{@code content_type} 由扩展名在服务端判定（不信客户端自报），照片/视频的区分靠它——
     * 否则同一个文件可以被同时当成「照片证据」和「视频证据」交上来。
     */
    @Transactional
    public EvidenceAttachmentRecord uploadAttachment(
            org.springframework.web.multipart.MultipartFile file,
            String businessType,
            String businessId,
            String attachmentRole
    ) {
        try {
            return storeAttachment(file, businessType, businessId, attachmentRole);
        } catch (RuntimeException error) {
            auditEventService.recordFailure("evidence.attachment_upload_failed", "evidence.attachment.create",
                    businessType, businessId, null, null,
                    error instanceof ApiException api ? api.code() : error.getClass().getSimpleName());
            throw error;
        }
    }

    private EvidenceAttachmentRecord storeAttachment(org.springframework.web.multipart.MultipartFile file,
            String businessType, String businessId, String attachmentRole) {
        if (fileStorage == null) {
            throw ApiException.badRequest("EVIDENCE_FILE_STORAGE_UNAVAILABLE", "证据文件存储不可用");
        }
        String type = requireText(businessType, "business_type");
        // 第 611 条（BSM:1184；BSM:1197「高价值报损、盘点差异……必须以照片+视频双证据并经主管复核」；PGM:659）：巡检、报损的照片视频，不挂商户的员工也可直接上传、
        //   记空商户，绑到巡检、报损单时由写入口按单据核范围（做法同游乐事件照片 462-R9）。只放开上传这一步；外部人员账号、绑定、补传完成与复核照旧。
        String merchantId = (java.util.Set.of("amusement_safety_inspection", "inventory_stock_adjustment").contains(type)
                && !authorizationService.isOutsourcedVendor(authorizationService.currentActor()) ? authorizationService.currentMerchantIdQuietly()
                : evidenceScope(type, businessId, "dealer.manage", "evidence.attachment.create")).orElse(null);
        // 第十八批 F 段第 14 条 14-R1（BSM:1642「补录必须附原始记录凭证（微信截图、通话录音等）」）：人工补录凭证另收语音。
        // 18Y 复核修复（ENUM:202「上传渠道提供的对账单原件」，原件即渠道给的文件本身）：对账差异原件另收 pdf、xlsx、csv。
        // 第十八批 AL 段第 253 条 253-R1（第十八批裁决 56「上传原始凭证（银行回单、转账截图、异议处理结论等）」）：锁账补录凭证同收 pdf、xlsx、csv。
        EvidenceFileStorage.StoredFile stored = "manual_backfill".equals(type) ? fileStorage.storeComplaintMedia(file)
                : "finance_reconciliation_difference".equals(type) || "finance_locked_backfill".equals(type)
                        || "settlement_config_retro_application".equals(type) ? fileStorage.storeReconciliationStatement(file)
                : fileStorage.store(file);
        Instant now = Instant.now();
        String id = "att_" + slug(stored.objectKey());
        EvidenceAttachmentRecord saved = repository.saveAttachment(new EvidenceAttachmentRecord(
                id,
                trimToNull(file.getOriginalFilename()),
                stored.contentType(),
                stored.fileSize(),
                type,
                trimToNull(businessId),
                trimToDefault(attachmentRole, "other"),
                stored.objectKey(),
                // 回读走受控端点（鉴权走既有 API 会话），不开公共静态目录。
                "/api/v1/evidence/attachments/" + id + "/file",
                "uploaded",
                null,
                now,
                now,
                merchantId));
        auditEventService.recordSuccess(
                "evidence.attachment_uploaded",
                "evidence.attachment.create",
                "evidence_attachment",
                saved.id(),
                null,
                null,
                java.util.Map.of("business_type", type, "content_type", stored.contentType(),
                        "file_size", String.valueOf(stored.fileSize())));
        return saved;
    }

    /** 回读一个附件的字节（含归属校验：有商户 scope 时只能读本商户的证据）。 */
    public java.nio.file.Path resolveAttachmentFile(String attachmentId) {
        EvidenceAttachmentRecord attachment = repository.findAttachmentById(requireText(attachmentId, "attachment_id"))
                .orElseThrow(() -> ApiException.notFound("ATTACHMENT_NOT_FOUND", "证据附件不存在"));
        // 18Y 复核修复：对账单原件上传时差异还没建、不带业务编号，按附件编号找引用它的差异过范围闸。
        // 第十八批 AL 段 253-R1：锁账补录凭证同样先于补录上传、不带业务编号。
        // 第十八批 AV 段 307-R1：人工补录凭证同上。
        // 第 794 条：报损照片视频先于报损单上传，同上。第 1184 条：柜台充值更正的原收款凭据同上。
        String scopeId = java.util.Set.of("finance_reconciliation_difference", "finance_locked_backfill", "manual_backfill", "dividend_closeout", "inventory_stock_adjustment",
                "stored_value_counter_topup_correction")
                .contains(attachment.businessType()) ? attachment.id() : attachment.businessId();
        evidenceScope(attachment.businessType(), scopeId, "dealer.view", "evidence.timeline.view").ifPresent(scope -> {
            if (!scope.equals(attachment.merchantId())) {
                throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "证据附件不属于本商户");
            }
        });
        if (fileStorage == null) {
            throw ApiException.badRequest("EVIDENCE_FILE_STORAGE_UNAVAILABLE", "证据文件存储不可用");
        }
        return fileStorage.resolveForRead(attachment.objectKey());
    }

    /** 附件的 content_type（受控 GET 端点回包用）。 */
    public String attachmentContentType(String attachmentId) {
        return repository.findAttachmentById(attachmentId)
                .map(EvidenceAttachmentRecord::contentType)
                .orElse("application/octet-stream");
    }

    @Transactional
    public EvidenceAttachmentRecord createAttachmentUploadIntent(EvidenceAttachmentUploadIntentRequest request) {
        EvidenceAttachmentUploadIntentRequest input = requireRequest(request);
        requireDirectUpload(input.businessType());
        Optional<String> scope = evidenceScope(input.businessType(), input.businessId(), "dealer.manage", "evidence.attachment.create");
        return executeEvidenceWrite(
                "createEvidenceAttachmentUploadIntent",
                request == null ? null : request.idempotencyKey(),
                request,
                EvidenceAttachmentRecord.class,
                "evidence.upload_intent_created",
                "evidence.upload_intent_failed",
                "evidence.attachment.create",
                EvidenceAttachmentRecord::businessType,
                EvidenceAttachmentRecord::businessId,
                () -> {
                    EvidenceAttachmentUploadIntentRequest actual = requireRequest(request);
                    String fileName = requireText(actual.fileName(), "file_name");
                    String contentType = requireText(actual.contentType(), "content_type");
                    String businessType = requireText(actual.businessType(), "business_type");
                    String merchantId = scope.orElse(null);
                    Instant now = Instant.now();
                    String id = "att_" + (java.util.Set.of("dealer_admission", "dealer_overpayment").contains(businessType)
                            ? UUID.randomUUID().toString().replace("-", "") : slug(actual.idempotencyKey()));
                    // F-CROSS-05 跨租户覆盖修复：object key 必须纳入 merchant scope 前缀，
                    // 否则商户 A/B 用相同 idempotency_key + file_name 会算出同一 object key，互相覆盖证据对象。
                    // 商户用户 → 其 merchantId 命名空间；平台管理员（无 scope）→ _platform 占位（避免字面 "null" 前缀）。
                    String scopeSegment = merchantId == null ? "_platform" : merchantId;
                    String objectKey = "evidence/" + scopeSegment + "/pending/" + id + "/" + slug(fileName);
                    return repository.saveAttachment(new EvidenceAttachmentRecord(
                            id,
                            fileName,
                            contentType,
                            actual.fileSize(),
                            businessType,
                            trimToNull(actual.businessId()),
                            null,
                            objectKey,
                            "https://object-storage.local/upload/" + id,
                            "pending",
                            null,
                            now,
                            now,
                            merchantId
                    ));
                }
        );
    }

    @Transactional
    public EvidenceAttachmentRecord bindAttachment(String attachmentId, EvidenceAttachmentBindRequest request) {
        String id = requireText(attachmentId, "attachment_id");
        EvidenceAttachmentBindRequest input = requireRequest(request);
        EvidenceAttachmentRecord source = repository.findAttachmentById(id)
                .orElseThrow(() -> ApiException.notFound("ATTACHMENT_NOT_FOUND", "附件不存在或已被删除"));
        Optional<String> scope = evidenceScope(source.businessType(), source.businessId(), "dealer.manage", "evidence.attachment.create");
        evidenceScope(input.businessType(), input.businessId(), "dealer.manage", "evidence.attachment.create");
        requireDirectUpload(source.businessType());
        requireDirectUpload(input.businessType());
        return executeEvidenceWrite(
                "bindEvidenceAttachment:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                EvidenceAttachmentRecord.class,
                "evidence.attachment_bound",
                "evidence.attachment_bind_failed",
                "evidence.attachment.create",
                EvidenceAttachmentRecord::businessType,
                EvidenceAttachmentRecord::businessId,
                () -> {
                    EvidenceAttachmentBindRequest actual = requireRequest(request);
                    EvidenceAttachmentRecord existing = repository.findAttachmentById(id)
                            .orElseThrow(() -> ApiException.notFound("ATTACHMENT_NOT_FOUND", "附件不存在或已被删除"));

                    // P1: state machine guard — can only bind a pending attachment
                    if (!"pending".equals(existing.status())) {
                        throw ApiException.conflict("INVALID_STATE",
                                "附件当前状态不可绑定：" + existing.status());
                    }

                    // P0: ownership check — merchant users can only bind their own attachments
                    if (scope.isPresent() && !scope.get().equals(existing.merchantId())) {
                        throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN",
                                "附件不属于当前商户");
                    }

                    return repository.saveAttachment(new EvidenceAttachmentRecord(
                            existing.id(),
                            existing.fileName(),
                            existing.contentType(),
                            existing.fileSize(),
                            requireText(actual.businessType(), "business_type"),
                            requireText(actual.businessId(), "business_id"),
                            trimToDefault(actual.attachmentRole(), "other"),
                            existing.objectKey(),
                            existing.uploadUrl(),
                            "bound",
                            existing.checksum(),
                            existing.createdAt(),
                            Instant.now(),
                            existing.merchantId()
                    ));
                }
        );
    }

    @Transactional
    public EvidenceAttachmentRecord completeAttachment(String attachmentId, EvidenceAttachmentCompleteRequest request) {
        String id = requireText(attachmentId, "attachment_id");
        EvidenceAttachmentRecord source = repository.findAttachmentById(id)
                .orElseThrow(() -> ApiException.notFound("ATTACHMENT_NOT_FOUND", "附件不存在或已被删除"));
        requireDirectUpload(source.businessType());
        Optional<String> scope = evidenceScope(source.businessType(), source.businessId(), "dealer.manage", "evidence.attachment.create");
        return executeEvidenceWrite(
                "completeEvidenceAttachmentUpload:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                EvidenceAttachmentRecord.class,
                "evidence.attachment_completed",
                "evidence.attachment_complete_failed",
                "evidence.attachment.create",
                EvidenceAttachmentRecord::businessType,
                EvidenceAttachmentRecord::businessId,
                () -> {
                    EvidenceAttachmentCompleteRequest actual = requireRequest(request);
                    EvidenceAttachmentRecord existing = repository.findAttachmentById(id)
                            .orElseThrow(() -> ApiException.notFound("ATTACHMENT_NOT_FOUND", "附件不存在或已被删除"));

                    // P1: state machine guard — can only complete a pending or bound attachment
                    if (!"pending".equals(existing.status()) && !"bound".equals(existing.status())) {
                        throw ApiException.conflict("INVALID_STATE",
                                "附件当前状态不可完成上传：" + existing.status());
                    }

                    // P0: ownership check — merchant users can only complete their own attachments
                    if (scope.isPresent() && !scope.get().equals(existing.merchantId())) {
                        throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN",
                                "附件不属于当前商户");
                    }

                    return repository.saveAttachment(new EvidenceAttachmentRecord(
                            existing.id(),
                            existing.fileName(),
                            existing.contentType(),
                            actual.fileSize() == null ? existing.fileSize() : actual.fileSize(),
                            existing.businessType(),
                            existing.businessId(),
                            existing.attachmentRole(),
                            // F-CROSS-05 跨租户覆盖修复（complete 阶段）：忽略客户端提交的 object_key，
                            // 用 upload-intent 已签发的原 key（existing.objectKey()，已含 merchant scope 前缀），
                            // 防客户端对自己的 attachment 提交他商户命名空间 key、越权指向/覆盖他商户存储对象。
                            existing.objectKey(),
                            existing.uploadUrl(),
                            "uploaded",
                            requireChecksum(actual.checksum()),
                            existing.createdAt(),
                            Instant.now(),
                            existing.merchantId()
                    ));
                }
        );
    }

    @Transactional
    public EvidenceReviewRecord createEvidenceReview(EvidenceReviewRequest request) {
        EvidenceReviewRequest input = requireRequest(request);
        Optional<String> scope = evidenceScope(input.businessType(), input.businessId(), "dealer.review", "evidence.review.create");
        return executeEvidenceWrite(
                "createEvidenceReview",
                request == null ? null : request.idempotencyKey(),
                request,
                EvidenceReviewRecord.class,
                "evidence.review_created",
                "evidence.review_create_failed",
                "evidence.review.create",
                EvidenceReviewRecord::businessType,
                EvidenceReviewRecord::businessId,
                () -> {
                    EvidenceReviewRequest actual = requireRequest(request);
                    String reqBusinessType = requireText(actual.businessType(), "business_type");
                    String reqBusinessId = requireText(actual.businessId(), "business_id");
                    String merchantId = scope.orElse(null);
                    Instant now = Instant.now();

                    // P1: validate each attachment ID exists, belongs to the correct business object,
                    //     and has been fully uploaded
                    List<String> attachmentIds = actual.evidenceAttachmentIds() == null
                            ? List.of()
                            : List.copyOf(actual.evidenceAttachmentIds());
                    for (String attachmentId : attachmentIds) {
                        EvidenceAttachmentRecord att = repository.findAttachmentById(attachmentId)
                                .orElseThrow(() -> ApiException.badRequest("VALIDATION_FAILED",
                                        "附件不存在：" + attachmentId));
                        // P1 越权修复：评审引用附件此前不校验附件归属（bindAttachment/completeAttachment 均有），
                        // 可把他商户 attachment_id 写入自己 review，跨租户引用/泄露证据。
                        Optional<String> attScope = scope;
                        if (attScope.isPresent() && !attScope.get().equals(att.merchantId())) {
                            throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN",
                                    "附件属于其他商户：" + attachmentId);
                        }
                        if (!reqBusinessType.equals(att.businessType()) || !reqBusinessId.equals(att.businessId())) {
                            throw ApiException.badRequest("VALIDATION_FAILED",
                                    "附件不属于指定的业务对象：" + attachmentId);
                        }
                        if (!"uploaded".equals(att.status())) {
                            throw ApiException.badRequest("VALIDATION_FAILED",
                                    "附件不在已上传状态：" + attachmentId);
                        }
                    }

                    return repository.saveReview(new EvidenceReviewRecord(
                            "rev_" + slug(actual.idempotencyKey()),
                            reqBusinessType,
                            reqBusinessId,
                            "medium",
                            requireText(actual.reviewResult(), "review_result"),
                            trimToNull(actual.comment()),
                            attachmentIds,
                            "created",
                            now,
                            now,
                            merchantId
                    ));
                }
        );
    }

    public List<EvidenceTimelineItem> getTimeline(String objectType, String objectId) {
        String type = requireText(objectType, "object_type");
        String id = requireText(objectId, "object_id");
        try {
            String merchantId = evidenceScope(type, id, "dealer.view", "evidence.timeline.view").orElse(null);
            List<EvidenceTimelineItem> timeline = repository.listTimeline(type, id, merchantId);
            auditEventService.recordSuccess(
                    "evidence.timeline_viewed",
                    "evidence.timeline.view",
                    type,
                    id,
                    null,
                    null,
                    Map.of("count", timeline.size())
            );
            return timeline;
        } catch (RuntimeException exception) {
            auditEventService.recordFailure(
                    "evidence.timeline_view_failed",
                    "evidence.timeline.view",
                    type,
                    id,
                    null,
                    null,
                    codeOf(exception)
            );
            throw exception;
        }
    }

    private Optional<String> evidenceScope(String businessType, String businessId, String dealerPermission, String evidencePermission) {
        String type = trimToNull(businessType);
        boolean reading = "evidence.timeline.view".equals(evidencePermission);
        if (java.util.Set.of("supply_contract", "inventory_purchase_request", "purchase_quantity_resolution", "purchase_return", "purchase_prepayment_resolution").contains(type == null ? "" : type)) {
            return Optional.ofNullable(purchaseWorkflows.getObject().requireEvidenceScope(type, businessId, evidencePermission));
        }
        if ("amusement_session".equals(type)) {
            return Optional.ofNullable(amusementSessions.getObject().requireEvidenceScope(businessId, evidencePermission));
        }
        if ("amusement_business_day_config".equals(type)) {
            amusementBusinessDays.getObject().requireEvidenceScope(businessId, evidencePermission);
            return Optional.empty();
        }
        if ("bar_business_day_config".equals(type)) {
            barBusinessDays.getObject().requireEvidenceScope(businessId, evidencePermission);
            return Optional.empty();
        }
        if ("bar_shift".equals(type)) {
            // 第十八批 ED 段第 640 条：返回空＝附件不记商户，否则综合体财务传的、本酒吧账号读不回。
            barShifts.getObject().requireEvidenceScope(businessId, evidencePermission);
            return Optional.empty();
        }
        if (java.util.Set.of("staff_payroll_scheme", "staff_payroll_calendar", "staff_payroll_period", "staff_performance_rule").contains(type == null ? "" : type)) {
            return Optional.ofNullable(staffPayroll.getObject().requireEvidenceScope(type, businessId, evidencePermission));
        }
        if ("bar_payroll_rule".equals(type)) {
            return Optional.ofNullable(barPayrollRules.getObject().requireEvidenceScope(type, businessId, evidencePermission));
        }
        if ("staff_payroll_payment".equals(type)) {
            return Optional.ofNullable(payrollFinance.getObject().requireEvidenceScope(businessId, evidencePermission));
        }
        if ("payroll_tax_version".equals(type) || "payroll_tax_assessment".equals(type)) {
            return Optional.ofNullable(payrollTaxes.requireEvidenceScope(type, businessId, evidencePermission));
        }
        if ("dealer_return".equals(type)) {
            dealerReturns.requireEvidenceScope(businessId, evidencePermission);
            return Optional.empty();
        }
        if ("dealer_invoice".equals(type)) {
            dealerReturns.requireInvoiceEvidenceScope(businessId, evidencePermission);
            return Optional.empty();
        }
        if ("energy_meter".equals(type)) {
            energy.requireEvidenceScope(businessId, evidencePermission);
            return Optional.empty();
        }
        if ("facility_equipment_scrap".equals(type)) {
            // HP-F03（BSM L1408「记录……实际处置凭证」）：报废单凭证按报废单项目定界，只收真实文件上传。
            facilityScraps.getObject().requireEvidenceScope(businessId, evidencePermission);
            return Optional.empty();
        }
        if ("inventory_quarantine".equals(type)) {
            quarantines.requireEvidenceScope(businessId, evidencePermission);
            return authorizationService.currentMerchantIdQuietly();
        }
        if ("go_live_entry".equals(type)) {
            // 第 1058 条 1058-R1（BSM「上线前必须指定的工作」「由负责人填写结果并附凭证」）：业务编号即综合体编号，按上线流程的填写、查看权限与附件权限
            //   都可触及该综合体定界；同上线流程页，商户账号、外包账号不能传也不能看，附件不记商户。
            authorizationService.requirePlatformScope();
            String project = requireText(businessId, "business_id");
            authorizationService.requireReachableProject(project, reading ? "ops.production_readiness.view" : "ops.production_readiness.manage",
                    AuthorizationService.PROJECT_OUT_OF_REACH);
            authorizationService.requireReachableProject(project, evidencePermission, AuthorizationService.PROJECT_OUT_OF_REACH);
            return Optional.empty();
        }
        if ("ticket_sales_contract".equals(type)) {
            ticketRewardConfigs.requireEvidenceScope(businessId, reading);
            authorizationService.requirePermission(evidencePermission);
            String projectId = businessId.substring(0, businessId.indexOf(':'));
            if (!authorizationService.canReachProject(authorizationService.currentActor(), projectId, evidencePermission)) {
                throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "门票销售合同凭证不在附件权限的项目范围内");
            }
            return authorizationService.currentMerchantIdQuietly();
        }
        if ("facility_site_entry_report".equals(type)) {
            var actor = authorizationService.currentActor();
            var report = siteEntries.findById(requireText(businessId, "business_id"))
                    .orElseThrow(() -> ApiException.notFound("NOT_FOUND", "进场报备不存在"));
            boolean vendor = authorizationService.isOutsourcedVendor(actor);
            String permission = vendor
                    ? (reading ? "facility.site_entry.view_assigned" : "facility.site_entry.upload_completion_assigned")
                    : (authorizationService.currentActorHasPermission("facility.site_entry.accept")
                            && authorizationService.canReachProject(actor, report.projectId(), "facility.site_entry.accept")
                            ? "facility.site_entry.accept" : "facility.site_entry.review");
            if (!reading && !vendor) throw ApiException.forbidden("FORBIDDEN", "完工材料须由报备供应商提交");
            authorizationService.requirePermission(permission);
            authorizationService.enforceOutsourcedAssigneeScope(actor, report.vendorUserId(), report.projectId());
            if (!vendor && !authorizationService.canReachProject(actor, report.projectId(), permission)) {
                throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "进场报备不在授权项目范围内");
            }
            if (!reading && !java.util.Set.of("in_progress", "rectifying").contains(report.status())) {
                throw ApiException.conflict("INVALID_STATE", "当前报备不可提交完工材料");
            }
            return Optional.empty();
        }
        if ("dealer_delivery".equals(type)) {
            var actor = authorizationService.currentActor();
            if (dealerOrders == null || dealerRepository == null) {
                throw ApiException.conflict("DEALER_EVIDENCE_UNAVAILABLE", "经销交付范围暂不可核验");
            }
            var order = dealerOrders.findOrder(requireText(businessId, "business_id"))
                    .orElseThrow(() -> ApiException.notFound("DEALER_ORDER_NOT_FOUND", "经销订单不存在"));
            if ("dealer".equals(actor.accountType())) {
                authorizationService.requirePermission("dealer_portal.order.manage");
                String terminal = null;
                if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes()
                        instanceof org.springframework.web.context.request.ServletRequestAttributes attrs) {
                    terminal = attrs.getRequest().getHeader("X-Terminal-Type");
                }
                if (!"dealer_portal".equals(com.complex.platform.gate.TerminalIdentityHolder.trustedTerminalType(terminal))) {
                    throw ApiException.forbidden("TERMINAL_NOT_ALLOWED", "经销凭证须从经销商门户访问");
                }
                var account = dealerPortalAccounts.findByUser(actor.id())
                        .orElseThrow(() -> ApiException.forbidden("DEALER_PORTAL_ACCOUNT_REQUIRED", "账号没有经销商归属"));
                var dealer = dealerRepository.findDealer(account.dealerId())
                        .orElseThrow(() -> ApiException.notFound("DEALER_NOT_FOUND", "经销商不存在"));
                if (!"active".equals(account.status()) || !"approved".equals(dealer.status()) || !dealer.portalEnabled()
                        || !dealer.id().equals(order.dealerId())) {
                    throw ApiException.forbidden("DEALER_PORTAL_NOT_ENABLED", "无权访问该订单交付凭证");
                }
            } else {
                String projectId = dealerOrders.findOrderProjectId(order.id())
                        .orElseThrow(() -> ApiException.conflict("DEALER_ORDER_PROJECT_MISSING", "合同中心仓项目缺失或冲突"));
                String permission = reading ? "dealer.order.view"
                        : (authorizationService.canReachProject(actor, projectId, "dealer.order.manage", evidencePermission)
                                ? "dealer.order.manage" : "dealer.order.ship");
                authorizationService.requirePermissions(permission, evidencePermission);
                if (!authorizationService.canReachProject(actor, projectId, permission, evidencePermission)) {
                    throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "交付凭证不在授权项目范围内");
                }
            }
            return Optional.empty();
        }
        if ("finance_refund".equals(type) && dealerFinance != null) {
            var refund = dealerFinance.findRefundById(requireText(businessId, "business_id"), false).orElse(null);
            if (refund != null && "dealer_order_refund".equals(refund.sourceType())) {
                String permission = "evidence.timeline.view".equals(evidencePermission) ? "finance.ar_ap.view" : "finance.refund.create";
                authorizationService.requirePermissions(permission, evidencePermission);
                if (!authorizationService.canReachProject(authorizationService.currentActor(), refund.projectId(), permission, evidencePermission)) {
                    throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "经销退款凭证不在授权项目范围内");
                }
                return authorizationService.currentMerchantIdQuietly();
            }
            // FS-021-R6（BSM L1673「所有数据默认按项目隔离」）：共享财务退款的凭证按退款所属项目办理，项目财务无商户编号也可上传/查看；
            //   商户账号仍只限本商户的退款。
            // 第十八批 AV 段 316-R1（BSM:806「原路退回结果」）：口径由原收款退款扩到经销退款以外的全部来源（通用卡储值本金、票务与渠道拒收、
            //   订台定金与扫码点单拒收待退）；通用卡退款不挂商户，商户账号一律 403（ENUM:86「余额管理与退款均由长沙项目公司负责」）。
            if (refund != null) {
                String permission = "evidence.timeline.view".equals(evidencePermission) ? "finance.ar_ap.view" : "finance.refund.create";
                authorizationService.requirePermissions(permission, evidencePermission);
                String merchant = authorizationService.currentMerchantIdQuietly().orElse(null);
                if (merchant != null && !merchant.equals(refund.merchantId())) {
                    throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "无权操作其他商户的退款凭证");
                }
                // 第十八批 E 段 20-R4 扫尾：查看凭据与退款详情（FinanceService.scopedRefund）同口径，商户账号只按商户；上传仍须可触及退款所属项目
                if (!(reading && merchant != null)
                        && !authorizationService.canReachProject(authorizationService.currentActor(), refund.projectId(), permission, evidencePermission)) {
                    throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "退款凭证不在授权项目范围内");
                }
                return Optional.ofNullable(merchant);
            }
        }
        // 第十八批 Y 段控制席并入（PGM:664「跨主体与平台层面的财务工作——三方对账……由财务中心负责」）：对账差异登记、提交复核所附渠道对账单原件，
        //   平台侧财务员工不带商户编号也可上传（同 FS-021-R6）；商户账号照旧记本商户。
        // 18Y 复核修复（ENUM:202「复核人须比对原件与录入值后签字」）：回读原件时（businessId 为附件编号）不带商户编号的账号按引用该原件的对账差异过范围闸
        //   （FinanceReconciliationDifferenceService#canViewStatement）；都不满足的、商户账号照旧。
        if ("finance_reconciliation_difference".equals(type) && (!reading || (authorizationService.currentMerchantIdQuietly().isEmpty()
                && reconciliationDifferences.getObject().canViewStatement(businessId)))) {
            return authorizationService.currentMerchantIdQuietly();
        }
        // 第十八批 AL 段第 253 条 253-R1（BSM:1642「补录必须附原始记录凭证……并经审核」）：锁账补录原始凭证，无商户编号的项目财务也可上传（同对账差异原件）；
        //   回读时不带商户编号的账号按引用该凭证的锁账补录过闸（FinanceService#canViewLockedBackfillEvidence：链上审批人或可触及该日结）；都不满足的、商户账号照旧。
        if ("finance_locked_backfill".equals(type) && (!reading || (authorizationService.currentMerchantIdQuietly().isEmpty()
                && lockedBackfills.getObject().canViewLockedBackfillEvidence(businessId)))) {
            return authorizationService.currentMerchantIdQuietly();
        }
        // 第十八批 DH 段第 395 条 E1-R1（已-14③「必须上传合同或凭证」；E1-R21 对账单等凭证）：追溯适用申请与对方结清登记的凭证由平台侧账号上传，
        //   不带商户编号也可上传（同锁账补录凭证）；商户账号与回读照旧。
        if ("settlement_config_retro_application".equals(type) && !reading && authorizationService.currentMerchantIdQuietly().isEmpty()) {
            return Optional.empty();
        }
        // 第 813 条：酒吧关停单登记法定清算的凭证，同锁账补录凭证；回读看 DividendCloseoutService#canViewEvidence。
        if ("dividend_closeout".equals(type) && (!reading || (authorizationService.currentMerchantIdQuietly().isEmpty()
                && dividendCloseouts.getObject().canViewEvidence(businessId)))) {
            return authorizationService.currentMerchantIdQuietly();
        }
        // 第十八批 AV 段第 307 条 307-R1（BSM:1642「补录必须附原始记录凭证（微信截图、通话录音等）并经审核」）：人工补录凭证，无商户编号的账号也可上传
        //   （同锁账补录凭证）；回读时不带商户编号的账号按引用该凭证的补录单过闸（ManualBackfillService#canViewEvidence：复核链上审批人或可查看该补录对象）；
        //   都不满足的、商户账号照旧。
        if ("manual_backfill".equals(type) && (!reading || (authorizationService.currentMerchantIdQuietly().isEmpty()
                && manualBackfills.getObject().canViewEvidence(businessId)))) {
            return authorizationService.currentMerchantIdQuietly();
        }
        // 第 794 条（BSM:1197「经该酒吧对应的财务业务伙伴确认后方可废弃」）：回读报损照片视频，按引用它的报损单在不在本人清单里过闸
        //   （InventoryDamageReportService#canViewEvidence）；不满足的照旧。第 611 条：平台库管替本店报损所传的照片不挂商户，本店主管复核时要能看，
        //   所以本店账号对不挂商户的附件同此；报损单登记时不核附件是谁传的，别家商户的附件照旧不放。
        if (reading && "inventory_stock_adjustment".equals(type)
                && (authorizationService.currentMerchantIdQuietly().isEmpty()
                        || repository.findAttachmentById(businessId).filter(attachment -> attachment.merchantId() == null).isPresent())
                && damageReports.getObject().canViewEvidence(businessId)) {
            return Optional.empty();
        }
        // 第 1184 条（BSM:833「凭原收款凭据发起」）：柜台充值更正的凭据，不挂商户的账号也可上传；回读时挂商户的只看本商户的，不挂商户的（含最高权限，
        //   第十八批裁决 79 看不到商户卡单据）只看通用卡更正申请所附、且与本人有关的，其余一律不放行，不走下方「最高权限不按商户」。
        if ("stored_value_counter_topup_correction".equals(type)) {
            Optional<String> merchant = authorizationService.currentMerchantIdQuietly();
            if (reading && merchant.isEmpty() && !counterTopupCorrections.getObject().canViewEvidence(businessId)) {
                throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "只有该更正申请的发起人、审批人和本综合体储值办理人可以查看该凭据");
            }
            return merchant;
        }
        // 第十八批 BK 段第 384 条 384-R3（BSM:1183「高价值酒水报损、盘点差异、存酒作废必须拍照和视频留证，并主管复核。」；BSM:1687；
        //   PGM:659「在所分配的权限内可以查看、处理该角色可查看项目的数据」）：盘点差异证据带盘点单编号时，先核盘点码与附件码，再按两码可触及
        //   盘点库房所在综合体过盘点单范围闸（商户账号只限本商户的）；上传记上传人商户（不挂商户的记空），回读不再比附件商户
        //   （平台侧账号传的附件不挂商户，酒吧主管复核时要能看）。不带盘点单编号的照旧走下方商户分支。
        if ("inventory_variance".equals(type) && trimToNull(businessId) != null) {
            String stocktakePermission = reading ? "inventory.stocktake.view" : "inventory.stocktake.variance_record";
            authorizationService.requirePermissions(stocktakePermission, evidencePermission);
            stocktakeScopes.getObject().requireStocktake(businessId, stocktakePermission, evidencePermission);
            return reading ? Optional.empty() : authorizationService.currentMerchantIdQuietly();
        }
        // 第十八批 DE 段第 462 条 462-R9（第 462 条补记一②、补记三；第十八批裁决 71、97⑪「登记可附现场照片」）：游乐事件照片上传时不带业务编号，
        //   商户账号照旧记本商户；平台管理员、最高权限与不挂商户的员工也可上传、记空商户（同 settlement_config_retro_application、411-R1）。
        //   附件经事件登记、处理、关闭入口才绑到事件上，那三处已核范围（462-R8）。回读照旧。
        if (!reading && "amusement_incident".equals(type)) {
            return authorizationService.currentMerchantIdQuietly();
        }
        if (!java.util.Set.of("dealer_admission", "dealer_overpayment").contains(type == null ? "" : type)) {
            // 第十八批 AY 段第 344 条 344-R3（第十八批裁决 71「既然是最高权限，不应该什么都能看到吗？」；BSM:576）：回读附件与证据时间线时最高权限不按商户；上传、绑定等写入照旧。
            return reading && authorizationService.isMasterAuthority(authorizationService.currentActor()) ? Optional.empty()
                    : authorizationService.currentMerchantScope();
        }
        String dealerId = requireText(businessId, "business_id");
        if ("dealer_overpayment".equals(type)) {
            if (dealerOrders == null) throw ApiException.badRequest("DEALER_EVIDENCE_UNAVAILABLE", "经销资金资料范围暂不可核验");
            var overpayment = dealerOrders.findOverpayment(dealerId)
                    .orElseThrow(() -> ApiException.notFound("OVERPAYMENT_NOT_FOUND", "超收记录不存在"));
            String projectId = dealerOrders.findOrderProjectId(overpayment.orderId())
                    .orElseThrow(() -> ApiException.conflict("DEALER_ORDER_PROJECT_MISSING", "原收款订单的中心仓项目缺失或冲突"));
            dealerPermission = "evidence.timeline.view".equals(evidencePermission) ? "dealer.order.view" : "dealer.order.payment.verify";
            authorizationService.requirePermissions(dealerPermission, evidencePermission);
            if (!authorizationService.canReachProject(authorizationService.currentActor(), projectId, dealerPermission, evidencePermission)) {
                throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "超收款凭证不在授权项目范围内");
            }
            return authorizationService.currentMerchantIdQuietly();
        }
        authorizationService.requirePermissions(dealerPermission, evidencePermission);
        if (dealerRepository == null) throw ApiException.badRequest("DEALER_EVIDENCE_UNAVAILABLE", "经销资料范围暂不可核验");
        var dealer = dealerRepository.findDealer(dealerId)
                .orElseThrow(() -> ApiException.notFound("DEALER_NOT_FOUND", "经销商不存在"));
        if (!authorizationService.canReachProject(authorizationService.currentActor(), dealer.projectId(), dealerPermission, evidencePermission)) {
            throw ApiException.forbidden("CROSS_PROJECT_FORBIDDEN", "经销资料不在授权项目范围内");
        }
        return authorizationService.currentMerchantIdQuietly();
    }

    private void requireDirectUpload(String businessType) {
        if (java.util.Set.of("supply_contract", "inventory_purchase_request", "purchase_quantity_resolution", "purchase_return", "purchase_prepayment_resolution", "amusement_session", "amusement_business_day_config", "bar_business_day_config", "dealer_delivery", "dealer_return", "dealer_invoice", "energy_meter", "payroll_tax_version", "payroll_tax_assessment", "staff_payroll_scheme", "staff_payroll_calendar", "staff_payroll_period", "staff_performance_rule", "bar_payroll_rule", "staff_payroll_payment", "facility_site_entry_report", "inventory_quarantine", "ticket_sales_contract", "facility_equipment_scrap", "manual_backfill", "finance_locked_backfill", "stored_value_counter_topup_correction").contains(businessType == null ? "" : businessType.trim())) {
            throw ApiException.badRequest("REAL_UPLOAD_REQUIRED", "该业务凭证须通过文件上传接口提交实际文件");
        }
    }

    private EventBatchResponse create(EventBatchRequest request) {
        EventBatchRequest actual = requireRequest(request);
        String deviceCode = requireText(actual.deviceCode(), "device_code");
        List<TerminalEventItemRequest> events = actual.events() == null ? List.of() : actual.events();
        if (events.isEmpty()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "events is required");
        }
        // 第十八批 CH 段第 411 条 411-R1（PGM:683；BSM:576）：登记人不挂商户的记空商户（最高权限与不挂商户的稽核、治理账号不再 403）。
        String merchantId = authorizationService.currentMerchantIdQuietly().orElse(null);
        Instant receivedAt = Instant.now();
        List<EvidenceEventRecord> records = events.stream()
                .map(event -> toRecord(deviceCode, trimToNull(actual.staffId()), event, receivedAt, merchantId))
                .toList();
        repository.saveAll(records);
        return new EventBatchResponse(records.size(), receivedAt);
    }

    private EvidenceEventRecord toRecord(
            String deviceCode,
            String staffId,
            TerminalEventItemRequest event,
            Instant receivedAt,
            String merchantId
    ) {
        if (event == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "event is required");
        }
        return new EvidenceEventRecord(
                "evt_" + UUID.randomUUID().toString().replace("-", ""),
                deviceCode,
                staffId,
                requireText(event.eventType(), "event_type"),
                trimToDefault(event.eventCategory(), "android_terminal"),
                trimToDefault(event.result(), "success"),
                requireText(event.summary(), "summary"),
                event.payload() == null ? Map.of() : Map.copyOf(event.payload()),
                requireInstant(event.occurredAt(), "occurred_at"),
                receivedAt,
                merchantId
        );
    }

    private <T> T executeWrite(
            String operationId,
            String idempotencyKey,
            Object request,
            Class<T> responseType,
            Supplier<T> action
    ) {
        // P0: scope idempotency key to the current actor to prevent cross-user cache sharing
        String actorId = authorizationService.currentActor().id();
        String scopedOperationId = actorId + ":" + operationId;
        try {
            return idempotencyService.execute(
                    scopedOperationId,
                    idempotencyKey,
                    request,
                    () -> {
                        T response = action.get();
                        auditEventService.recordSuccess(
                                "evidence.events_reported",
                                CREATE_PERMISSION,
                                "evidence_event",
                                businessId(request),
                                null,
                                idempotencyKey,
                                metadata(response)
                        );
                        return response;
                    },
                    responseType
            );
        } catch (RuntimeException exception) {
            auditEventService.recordFailure(
                    "evidence.events_report_failed",
                    CREATE_PERMISSION,
                    "evidence_event",
                    null,
                    null,
                    idempotencyKey,
                    codeOf(exception)
            );
            throw exception;
        }
    }

    private <T> T executeEvidenceWrite(
            String operationId,
            String idempotencyKey,
            Object request,
            Class<T> responseType,
            String successEvent,
            String failureEvent,
            String permissionCode,
            Function<T, String> businessType,
            Function<T, String> businessId,
            Supplier<T> action
    ) {
        // P0: scope idempotency key to the current actor to prevent cross-user cache sharing
        String actorId = authorizationService.currentActor().id();
        String scopedOperationId = actorId + ":" + operationId;
        try {
            return idempotencyService.execute(
                    scopedOperationId,
                    idempotencyKey,
                    request,
                    () -> {
                        T response = action.get();
                        auditEventService.recordSuccess(
                                successEvent,
                                permissionCode,
                                businessType.apply(response),
                                businessId.apply(response),
                                null,
                                idempotencyKey,
                                Map.of()
                        );
                        return response;
                    },
                    responseType
            );
        } catch (RuntimeException exception) {
            auditEventService.recordFailure(
                    failureEvent,
                    permissionCode,
                    "evidence",
                    null,
                    null,
                    idempotencyKey,
                    codeOf(exception)
            );
            throw exception;
        }
    }

    private Map<String, Object> metadata(Object response) {
        if (response instanceof EventBatchResponse batchResponse) {
            return Map.of("accepted", batchResponse.accepted());
        }
        return Map.of();
    }

    private String businessId(Object request) {
        if (request instanceof EventBatchRequest eventBatchRequest) {
            return trimToNull(eventBatchRequest.deviceCode());
        }
        return null;
    }

    private static final Pattern SHA256_CHECKSUM = Pattern.compile("^sha256:[0-9a-f]{64}$");

    /**
     * The completed attachment checksum is the tamper-evidence digest stored against the object. There is
     * no object store in this slice to recompute the hash from bytes, but the digest must at least be a
     * well-formed, normalized SHA-256 value so a structurally-invalid/garbage token cannot be stored and
     * later trusted as integrity proof. Combined with the state machine (an uploaded attachment cannot be
     * re-completed), the stored checksum is well-formed, immutable and audited.
     */
    private String requireChecksum(String value) {
        String normalized = requireText(value, "checksum").toLowerCase(Locale.ROOT);
        if (!SHA256_CHECKSUM.matcher(normalized).matches()) {
            throw ApiException.badRequest(
                    "EVIDENCE_CHECKSUM_INVALID",
                    "校验和格式不正确，应为 sha256:<64位十六进制> 形式");
        }
        return normalized;
    }

    private Instant requireInstant(Instant value, String fieldName) {
        if (value == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", fieldName + " is required");
        }
        return value;
    }

    private <T> T requireRequest(T request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
        }
        return request;
    }

    private String trimToDefault(String value, String defaultValue) {
        String trimmed = trimToNull(value);
        return trimmed == null ? defaultValue : trimmed;
    }

    private String slug(String value) {
        String slug = trimToDefault(value, UUID.randomUUID().toString())
                .toLowerCase(Locale.ROOT)
                .replaceAll("[^a-z0-9]+", "_")
                .replaceAll("^_+|_+$", "");
        String resolved = slug.isEmpty() ? UUID.randomUUID().toString().replace("-", "") : slug;
        return resolved.length() > 56 ? resolved.substring(0, 56) : resolved;
    }

    private String codeOf(RuntimeException exception) {
        if (exception instanceof ApiException apiException) {
            return apiException.code();
        }
        return exception.getClass().getSimpleName();
    }
}
