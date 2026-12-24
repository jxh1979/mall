package com.complex.platform.governance;
// 文件版本：V0.30

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import com.complex.platform.governance.dto.BusinessEntityBindingRequest;
import com.complex.platform.governance.dto.BusinessEntityRequest;
import com.complex.platform.governance.dto.MerchantProfileRequest;
import com.complex.platform.governance.dto.MerchantDeleteApprovalRequest;
import com.complex.platform.governance.dto.MerchantDeleteRequest;
import com.complex.platform.governance.dto.MerchantArchiveRequest;
import com.complex.platform.governance.dto.ProjectRequest;
import com.complex.platform.governance.dto.ProjectAssociationRequest;
import com.complex.platform.governance.dto.SpaceRequest;
import com.complex.platform.governance.dto.StatusChangeRequest;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import static com.complex.platform.common.Strings.trimToNull;
import static com.complex.platform.common.Strings.requireText;

@Service
public class PlatformService {

    private static final int DEFAULT_PAGE = 1;
    // AUD-005: 列表端点默认页大小(保留既有一次拉取上限, 供下拉/客户端分页); total 已取真值。
    private static final int LIST_MAX_PAGE_SIZE = 500;

    /**
     * V348 + V384 商户业态六值（真源 HTML §商户管理 + §收入归属：酒吧/餐饮/零售/游乐/传媒/其他，
     * 每个商户必归其一、招商录入必填）。传媒＝演出提供方，其收入按「演出票 → 传媒公司」归传媒公司。
     * 业态＝通票分账按业态拆份额与分流结算的依据；业态主体「娱乐平台公司」即酒吧业态，不另设「娱乐」业态。
     * 与迁移 V348 的 chk_merchants_business_format 同词表：应用层给业务人员看得懂的报错，数据库兜底封口。
     */
    public static final Set<String> MERCHANT_BUSINESS_FORMATS =
            Set.of("bar", "catering", "retail", "amusement", "media", "other");

    /** M009-003：BEQR-148/BSM-028/PGM-026 合作方式六类（自营/租赁/联营/代运营/服务商接入/其他）的技术代码；空＝招商签约阶段尚未确定。 */
    public static final Set<String> MERCHANT_COOPERATION_FORMS =
            Set.of("self_operated", "lease", "joint_operation", "managed_operation", "service_provider", "other");

    /** M009-004：BEQR-155 商户/运营主体可设状态（待准入/正常/暂停/终止/黑名单）；「归档」只经存档端点（archived_at 轴），不作可设代码。 */
    public static final Set<String> SUBJECT_STATUSES =
            Set.of("pending_admission", "active", "suspended", "terminated", "blacklisted");

    /** M009-004：BEQR-154 综合体项目状态六态（草稿/待启用/已启用/暂停/终止/归档）。 */
    public static final Set<String> PROJECT_STATUSES =
            Set.of("draft", "pending_activation", "active", "suspended", "terminated", "archived");

    /** M009-005：PGM-018/019 主体角色——顶层平台 / 城市项目公司 / 域主管公司（业态主体）。 */
    public static final Set<String> BUSINESS_ENTITY_ROLES = Set.of("platform", "project_company", "management_company");

    /** M009-036：空间状态闭集来自已发布迁移 V203 的 chk_spaces_status（active/unavailable），服务层前置校验以中文 400 安全失败。 */
    public static final Set<String> SPACE_STATUSES = Set.of("active", "unavailable");

    private final PlatformRepository repository;
    private final AuditedOperationExecutor operations;
    private final AuditEventService auditEventService;
    // F-AUTHZ-02 治理写仅平台：治理写方法（建商户/法律实体绑定/合同/项目空间等）首行经
    // requirePlatformScope() fail-closed 拒 merchant-scoped 主体，防权限被下放给商户角色后越权治理。
    private final AuthorizationService authorizationService;
    // 第十八批 BG 段第 261 条 261-B21-R2：空间种类删除审批接幂等层（字段注入免改构造点；单测未注入即直接办理）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.common.idempotency.IdempotencyService idempotencyService;
    // 第 1117 条 1117-R2：改业态、换主管公司的闸（字段注入免改构造点；单测未注入即不核）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    MerchantFormatGate merchantFormatGate;

    public PlatformService(
            PlatformRepository repository,
            AuditedOperationExecutor operations,
            AuditEventService auditEventService,
            AuthorizationService authorizationService
    ) {
        this.repository = repository;
        this.operations = operations;
        this.auditEventService = auditEventService;
        this.authorizationService = authorizationService;
    }

    public PageResponse<BusinessEntityRecord> listBusinessEntities() {
        return listBusinessEntities(DEFAULT_PAGE, LIST_MAX_PAGE_SIZE);
    }

    // AUD-005 真分页: SQL COUNT + LIMIT/OFFSET, total 取真值; 默认 500 保留既有前端一次拉取(下拉源)契约。
    public PageResponse<BusinessEntityRecord> listBusinessEntities(int page, int size) {
        PageResponse<BusinessEntityRecord> result = scopedPage("entity.binding.view",
                () -> repository.listBusinessEntitiesPaged(page, size),
                project -> repository.listBusinessEntitiesPaged(project, page, size),
                projects -> repository.listBusinessEntitiesPaged(projects, page, size));
        auditEventService.recordSuccess(
                "business_entity.viewed",
                "entity.binding.view",
                "business_entity",
                "all",
                null,
                null,
                Map.of("count", result.items().size(), "total", result.total())
        );
        return result;
    }

    public BusinessEntityRecord createBusinessEntity(BusinessEntityRequest request) {
        authorizationService.requirePlatformScope();
        return executeWrite(
                "createBusinessEntity",
                idempotencyKey(request),
                request,
                BusinessEntityRecord.class,
                "business_entity.changed",
                "business_entity.change_failed",
                "entity.binding.manage",
                "business_entity",
                () -> {
                    String entityName = requireText(request == null ? null : request.entityName(), "entity_name");
                    String entityRole = requireBusinessEntityRole(request == null ? null : request.entityRole());
                    String status = requireSubjectStatus(request.status());
                    Instant now = Instant.now();
                    String projectId = creationProject(request.projectId(), true, "entity.binding.manage");
                    BusinessEntityRecord saved = repository.saveBusinessEntity(new BusinessEntityRecord(
                            "be_" + UUID.randomUUID(),
                            entityName,
                            entityRole,
                            trimToNull(request.unifiedSocialCreditCode()),
                            trimToNull(request.legalRepresentative()),
                            trimToNull(request.bankAccountRef()),
                            status,
                            now,
                            now
                    ));
                    repository.associateBusinessEntityProject(saved.id(), projectId);
                    return saved;
                }
        );
    }

    public PageResponse<MerchantRecord> listMerchants(boolean includeArchived) {
        return listMerchants(includeArchived, null, DEFAULT_PAGE, LIST_MAX_PAGE_SIZE);
    }

    /** V348 businessFormat 非空＝只看该业态的商户（分账按业态拆份额、招商/财务按业态筛商户）。 */
    public PageResponse<MerchantRecord> listMerchants(boolean includeArchived, String businessFormat, int page, int size) {
        String format = trimToNull(businessFormat);
        if (format != null && !MERCHANT_BUSINESS_FORMATS.contains(format)) {
            throw ApiException.badRequest("MERCHANT_BUSINESS_FORMAT_INVALID",
                    "商户业态必须为 酒吧/餐饮/零售/游乐/传媒/其他 之一");
        }
        boolean allProjects = platformWide();
        // 18E（第 19 条 19-R2）：按 merchant.profile.view 可触及的项目取；恰好只到本人项目的走原来的单项目查询
        AuthorizationService.ProjectReach reach = allProjects ? null : reachOf("merchant.profile.view");
        boolean ownOnly = reach != null && reach.onlyOwnProject().isPresent();
        String projectId = ownOnly ? currentProject() : null;
        PageResponse<MerchantRecord> result = allProjects
                ? repository.listMerchantsPaged(includeArchived, format, page, size)
                : ownOnly ? repository.listMerchantsPaged(projectId, includeArchived, format, page, size)
                : repository.listMerchantsPaged(reach.organizationIds(), includeArchived, format, page, size);
        auditEventService.recordSuccess(
                "merchant.viewed",
                "merchant.profile.view",
                "merchant",
                "all",
                null,
                null,
                Map.of("count", result.items().size(), "total", result.total(),
                        "merchantIds", result.items().stream().map(MerchantRecord::id).toList(),
                        "entry", "/api/v1/platform/merchants",
                        "projectId", projectId != null ? projectId
                                : reach == null || ownOnly ? "" : String.join(",", new java.util.TreeSet<>(reach.organizationIds())),
                        "includeArchived", includeArchived, "businessFormat", format == null ? "" : format,
                        "page", result.page(), "pageSize", result.pageSize())
        );
        return result;
    }

    public MerchantRecord createMerchant(MerchantProfileRequest request) {
        authorizationService.requirePlatformScope();
        return saveMerchant(
                "createMerchant",
                "mch_" + UUID.randomUUID(),
                request,
                false,
                true,
                "merchant.profile.manage"
        );
    }

    /**
     * 招商签约自动建档入口（LeasingService.autoCreateMerchantForSign）：意向业态选「其他」的，此时档案里还没有主管公司可填，
     * 故不触发 FS-024 的必填（MERCHANT_SUPERVISING_COMPANY_REQUIRED）；填了则照常校验主体有效性，其他业态不得填写也照常。
     * ENUM L195 规定的后果只是「未指定的不得开通任何结算与分账」，由结算/分账写口 409 与到期作业逐商户记错守住；
     * 招商随后在档案里补填时经 {@link #updateMerchant} 仍按必填。
     */
    public MerchantRecord createMerchantOnLeasingSign(MerchantProfileRequest request) {
        authorizationService.requirePlatformScope();
        return saveMerchant(
                "createMerchant",
                "mch_" + UUID.randomUUID(),
                request,
                false,
                false,
                "leasing.convert"
        );
    }

    /** M009-001/002：更新只覆盖档案字段；商户须已存在（404），存档/删除申请状态与 createdAt 原样保留。 */
    public MerchantRecord updateMerchant(String merchantId, MerchantProfileRequest request) {
        authorizationService.requirePlatformScope();
        return saveMerchant(
                "updateMerchant:" + merchantId,
                requireText(merchantId, "merchant_id"),
                request,
                true,
                true,
                "merchant.profile.manage"
        );
    }

    // ================= V260 商户存档与审批后删除范式 =================

    /** 当前操作者 id（存档/删除申请留痕与自审校验）；无鉴权上下文（测试/内部）回退 null。 */
    private String actorId() {
        if (authorizationService == null) {
            return null;
        }
        try {
            return authorizationService.currentActor().id();
        } catch (RuntimeException unauthenticated) {
            return null;
        }
    }

    /** 存档/取消存档商户（软标记，可逆；列表默认过滤已存档）。取消存档时把 pending 删除申请回退 none。 */
    public MerchantRecord archiveMerchant(String merchantId, MerchantArchiveRequest request) {
        authorizationService.requirePlatformScope();
        String id = requireText(merchantId, "merchant_id");
        return executeWrite(
                "archiveMerchant:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                MerchantRecord.class,
                "merchant.archived",
                "merchant.archive_failed",
                "merchant.profile.manage",
                "merchant",
                () -> requireMerchant(id, "merchant.profile.manage"),
                () -> {
                    String r = requireText(request == null ? null : request.reason(), "reason");
                    MerchantRecord merchant = findMerchant(id);
                    Instant now = Instant.now();
                    // M009-011：存档＝可逆软下线（BSM-004），不是商户退出；退出缓冲期与停票不在此触发（BEQR-155）。
                    MerchantRecord saved = repository.saveMerchant(merchant.withArchive(now, actorId(), now));
                    repository.setMerchantArchiveReason(id, r);
                    return saved;
                }
        );
    }

    public MerchantRecord unarchiveMerchant(String merchantId, MerchantArchiveRequest request) {
        authorizationService.requirePlatformScope();
        String id = requireText(merchantId, "merchant_id");
        return executeWrite(
                "unarchiveMerchant:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                MerchantRecord.class,
                "merchant.unarchived",
                "merchant.unarchive_failed",
                "merchant.profile.manage",
                "merchant",
                () -> requireMerchant(id, "merchant.profile.manage"),
                () -> {
                    MerchantRecord merchant = findMerchant(id);
                    Instant now = Instant.now();
                    // 取消存档=保留该商户,顺带撤销待审批删除,避免"生效可见却挂着待删"的迷惑态。
                    MerchantRecord saved = repository.saveMerchant(
                            merchant.withArchive(null, null, now).withDelete("none", null, null, null, now));
                    repository.setMerchantArchiveReason(id, null);
                    return saved;
                }
        );
    }

    /** 发起删除申请：须先存档（防误删在用商户），记 requested_by/at/reason，状态置 pending。 */
    public MerchantRecord requestDeleteMerchant(String merchantId, MerchantDeleteRequest request) {
        authorizationService.requirePlatformScope();
        String id = requireText(merchantId, "merchant_id");
        return executeWrite(
                "requestDeleteMerchant:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                MerchantRecord.class,
                "merchant.delete_requested",
                "merchant.delete_request_failed",
                "merchant.profile.manage",
                "merchant",
                () -> {
                    if (!isMasterAuthority()) {
                        requireMerchant(id, "merchant.profile.manage");
                    }
                },
                () -> {
                    MerchantRecord merchant = findMerchant(id);
                    if (merchant.archivedAt() == null) {
                        throw ApiException.badRequest("MERCHANT_NOT_ARCHIVED",
                                "商户必须先存档才能申请删除");
                    }
                    if ("pending".equals(merchant.deleteStatus())) {
                        throw ApiException.conflict("MERCHANT_DELETE_ALREADY_PENDING",
                                "该商户已有待审批的删除申请");
                    }
                    if ("approved".equals(merchant.deleteStatus())) {
                        throw ApiException.badRequest("MERCHANT_ALREADY_DELETED",
                                "该商户已删除，不能再申请删除");
                    }
                    Instant now = Instant.now();
                    String reason = requireText(request == null ? null : request.reason(), "reason");
                    String actor = actorId();
                    // M009-009：BSM-004「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批」——直接按软删执行，仍查占用并留痕。
                    if (isMasterAuthority()) {
                        long refs = repository.countMerchantReferences(id);
                        if (refs > 0) {
                            throw ApiException.conflict("MERCHANT_IN_USE",
                                    "商户仍被 " + refs + " 条业务记录引用（合同/账单/工单/员工/酒吧等），不可删除");
                        }
                        MerchantRecord deleted = merchant.withDelete("approved", actor, now, reason, now);
                        repository.saveMerchant(deleted);
                        repository.deleteMerchant(id);
                        return deleted;
                    }
                    return repository.saveMerchant(merchant.withDelete("pending", actor, now, reason, now));
                }
        );
    }

    /**
     * 审批删除申请。approved 且无活引用 → 软删除标记（delete_status=approved，行保留、默认列表不显示，BSM-004）；rejected → 回 none。
     * M009-009：审批人须为最高权限（持授权 U 盘密钥者，BSM-004/BSM-007）；禁自审：审批人不得为删除申请发起人。
     */
    public MerchantDeleteDecision approveDeleteMerchant(String merchantId, MerchantDeleteApprovalRequest request) {
        authorizationService.requirePlatformScope();
        String id = requireText(merchantId, "merchant_id");
        return executeWrite(
                "approveDeleteMerchant:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                MerchantDeleteDecision.class,
                request != null && "rejected".equalsIgnoreCase(request.decision() == null ? "" : request.decision().trim())
                        ? "merchant.delete_rejected" : "merchant.delete_approved",
                "merchant.delete_approve_failed",
                "merchant.profile.approve",
                "merchant",
                () -> {
                    if (!isMasterAuthority()) {
                        requireMerchant(id, "merchant.profile.approve");
                    }
                },
                () -> {
                    MerchantRecord merchant = findMerchant(id);
                    if (!"pending".equals(merchant.deleteStatus())) {
                        throw ApiException.badRequest("MERCHANT_DELETE_NOT_PENDING",
                                "该商户没有待审批的删除申请");
                    }
                    String decision = request == null || request.decision() == null
                            ? null : request.decision().trim().toLowerCase(Locale.ROOT);
                    if (!"approved".equals(decision) && !"rejected".equals(decision)) {
                        throw ApiException.badRequest("VALIDATION_FAILED", "审批结论必须为通过或驳回");
                    }
                    if (!isMasterAuthority()) {
                        throw ApiException.forbidden("MERCHANT_DELETE_APPROVER_NOT_MASTER", "商户删除只能由最高权限审批通过");
                    }
                    // 职责分离：删除申请发起人不能审批自己的申请。actorId 为 null（无鉴权/测试）时跳过该闸。
                    String actor = actorId();
                    if (actor != null && actor.equals(merchant.deleteRequestedBy())) {
                        throw ApiException.forbidden("MERCHANT_SELF_APPROVE_FORBIDDEN",
                                "删除申请发起人不能审批自己的申请");
                    }
                    if ("rejected".equals(decision)) {
                        Instant now = Instant.now();
                        repository.saveMerchant(merchant.withDelete("none", null, null, null, now));
                        return new MerchantDeleteDecision(id, "rejected", false);
                    }
                    // approved：先校验商户无核心运营表活引用，有则拒绝删除（防连锁孤儿）。
                    long refs = repository.countMerchantReferences(id);
                    if (refs > 0) {
                        throw ApiException.conflict("MERCHANT_IN_USE",
                                "商户仍被 " + refs + " 条业务记录引用（合同/账单/工单/员工/酒吧等），不可删除");
                    }
                    repository.deleteMerchant(id);
                    return new MerchantDeleteDecision(id, "approved", true);
                }
        );
    }

    public MerchantRecord assignMerchantProject(String merchantId, ProjectAssociationRequest request) {
        requireProjectConfigurationAuthority();
        String id = requireText(merchantId, "merchant_id");
        return executeWrite("assignMerchantProject:" + id, request == null ? null : request.idempotencyKey(),
                request, MerchantRecord.class, "merchant.project_assigned", "merchant.project_assign_failed",
                "merchant.profile.manage", "merchant", () -> {
                    String projectId = associationProject(request);
                    findMerchant(id);
                    if (!repository.assignMerchantProject(id, projectId)) {
                        throw ApiException.conflict("MERCHANT_PROJECT_ALREADY_ASSIGNED", "商户已有明确项目归属，不能迁移");
                    }
                    return findMerchant(id);
                });
    }

    /** 第十批 TK-27（BSM L1058）：读酒吧（商户）待清台提醒时限；未配置返回出厂 15。 */
    public MerchantPendingClearAlertRecord getPendingClearAlert(String merchantId) {
        authorizationService.requirePlatformScope();
        String id = requireText(merchantId, "merchant_id");
        requireMerchant(id, "merchant.profile.view");
        MerchantPendingClearAlertRecord result = repository.findPendingClearAlert(id);
        auditEventService.recordSuccess("merchant.viewed", "merchant.profile.view", "merchant", id, null, null,
                Map.of("entry", "/api/v1/platform/merchants/{merchant_id}/pending-clear-alert"));
        return result;
    }

    /**
     * 第十批 TK-27（BSM L1058「业务参数，按酒吧可配，出厂默认 15 分钟，须同时配置上下限」；按仓库「值与上下限同配」范式，
     * 同 TicketRewardConfigService 的 range 校验）：值、下限、上限三者同填且值在闭区间内，否则 400；不另设硬上下限。
     */
    public MerchantPendingClearAlertRecord configurePendingClearAlert(String merchantId,
                                                                      com.complex.platform.governance.dto.MerchantPendingClearAlertRequest request) {
        authorizationService.requirePlatformScope();
        String id = requireText(merchantId, "merchant_id");
        return executeWrite("configurePendingClearAlert:" + id, request == null ? null : request.idempotencyKey(),
                request, MerchantPendingClearAlertRecord.class, "merchant.pending_clear_alert_configured",
                "merchant.pending_clear_alert_config_failed", "merchant.profile.manage", "merchant",
                () -> requireMerchant(id, "merchant.profile.manage"), () -> {
                    findMerchant(id);
                    Integer value = request == null ? null : request.valueMinutes();
                    Integer min = request == null ? null : request.minMinutes();
                    Integer max = request == null ? null : request.maxMinutes();
                    if (value == null || min == null || max == null || min < 0 || min > value || value > max) {
                        throw ApiException.badRequest("VALIDATION_FAILED",
                                "须同时填写待清台提醒时限及其上下限（分钟，不小于 0），时限须在上下限内");
                    }
                    repository.savePendingClearAlert(id, value, min, max);
                    return repository.findPendingClearAlert(id);
                });
    }

    /** 第十八批 AB 段第 190 条 190-R1（BSM:1079）：读酒吧（商户）转台次数上限；未配置返回出厂 10 次。 */
    public MerchantTableTransferLimitRecord getTableTransferLimit(String merchantId) {
        authorizationService.requirePlatformScope();
        String id = requireText(merchantId, "merchant_id");
        requireMerchant(id, "merchant.profile.view");
        MerchantTableTransferLimitRecord result = repository.findTableTransferLimit(id);
        auditEventService.recordSuccess("merchant.viewed", "merchant.profile.view", "merchant", id, null, null,
                Map.of("entry", "/api/v1/platform/merchants/{merchant_id}/table-transfer-limit"));
        return result;
    }

    /**
     * 第十八批 AB 段第 190 条 190-R1（BSM:1079「同一会话的转台次数不得超过后台配置的上限（业务参数，按酒吧可配，出厂默认 10 次，须同时配置上下限）」；
     * 决策台账 DEC-R6-19 同句）：范式同 TK-27 待清台提醒时限——值、下限、上限三者同填且 0≤下限≤值≤上限，否则 400；不另设硬上下限。
     */
    public MerchantTableTransferLimitRecord configureTableTransferLimit(String merchantId,
                                                                        com.complex.platform.governance.dto.MerchantTableTransferLimitRequest request) {
        authorizationService.requirePlatformScope();
        String id = requireText(merchantId, "merchant_id");
        return executeWrite("configureTableTransferLimit:" + id, request == null ? null : request.idempotencyKey(),
                request, MerchantTableTransferLimitRecord.class, "merchant.table_transfer_limit_configured",
                "merchant.table_transfer_limit_config_failed", "merchant.profile.manage", "merchant",
                () -> requireMerchant(id, "merchant.profile.manage"), () -> {
                    findMerchant(id);
                    Integer value = request == null ? null : request.valueCount();
                    Integer min = request == null ? null : request.minCount();
                    Integer max = request == null ? null : request.maxCount();
                    if (value == null || min == null || max == null || min < 0 || min > value || value > max) {
                        throw ApiException.badRequest("VALIDATION_FAILED",
                                "须同时填写转台次数上限及其上下限（次，不小于 0），上限值须在上下限内");
                    }
                    repository.saveTableTransferLimit(id, value, min, max);
                    return repository.findTableTransferLimit(id);
                });
    }

    /** 第十八批 C 段：读酒吧（商户）百分比参数（第 15 条员工代订爽约率上限 BSM:1468；第 17 条损耗率阈值 BSM:2015）。 */
    public MerchantPercentParamRecord getPercentParam(String merchantId, MerchantPercentParamRecord.Param param) {
        try {
            authorizationService.requirePlatformScope();
            String id = requireText(merchantId, "merchant_id");
            requireMerchant(id, "merchant.profile.view");
            MerchantPercentParamRecord result = repository.findPercentParam(id, param);
            auditEventService.recordSuccess("merchant.viewed", "merchant.profile.view", "merchant", id, null, null,
                    Map.of("entry", "/api/v1/platform/merchants/{merchant_id}/" + param.path()));
            return result;
        } catch (RuntimeException exception) {
            // OpenAPI 两个读口声明 x-audit-event-failure: merchant.view_failed。
            auditEventService.recordFailure("merchant.view_failed", "merchant.profile.view", "merchant", merchantId, null, null,
                    codeOf(exception));
            throw exception;
        }
    }

    /**
     * 第十八批 C 段：配置酒吧（商户）百分比参数。BSM:1468、BSM:2015「须同时配置上下限」，按仓库「值与上下限同配」范式（同 TK-27）：
     * 值、下限、上限三者同填，下限不小于该参数的下限底线（损耗率阈值为 1，见 {@link MerchantPercentParamRecord.Param}）、上限不大于 100，值在闭区间内，否则 400。
     * 不涉钱（爽约率上限只决定是否停用代订权限；损耗量不进任何金额计算），不走版本审批。员工代订爽约率上限是业务参数（BSM:1468），只要商户资料写权限。
     * 第十八批 CG 段第 408 条：损耗率阈值是安全阈值（BSM:2015、DEC-R3-2026-08-04-29），按 DEC-CFG-2026-08-03-01「安全阈值可配但须最高权限审批并留痕」
     * 由最高权限本人办理（范式同 InventoryService.configureManualPickupPolicy、ManualBackfillService.savePolicy；BSM:576 本人发起的操作不需要经过任何审批），
     * 其他账号 403 MASTER_APPROVAL_REQUIRED，闸在幂等之前、被拒记失败审计；留痕即 executeWrite 审计事件。
     */
    public MerchantPercentParamRecord configurePercentParam(String merchantId, MerchantPercentParamRecord.Param param,
                                                            com.complex.platform.governance.dto.MerchantPercentParamRequest request) {
        authorizationService.requirePlatformScope();
        String id = requireText(merchantId, "merchant_id");
        String event = "merchant." + param.column();
        return executeWrite("configurePercentParam:" + param.column() + ":" + id, request == null ? null : request.idempotencyKey(),
                request, MerchantPercentParamRecord.class, event + "_configured", event + "_config_failed",
                "merchant.profile.manage", "merchant", () -> {
                    requireMerchant(id, "merchant.profile.manage");
                    if (param == MerchantPercentParamRecord.Param.POUR_LOSS_RATE && !isMasterAuthority()) {
                        throw ApiException.forbidden("MASTER_APPROVAL_REQUIRED", "损耗率阈值是安全阈值，调整须由最高权限本人办理");
                    }
                }, () -> {
                    findMerchant(id);
                    Integer value = request == null ? null : request.valuePct();
                    Integer min = request == null ? null : request.minPct();
                    Integer max = request == null ? null : request.maxPct();
                    if (value == null || min == null || max == null || min < param.minFloor() || min > value || value > max || max > 100) {
                        throw ApiException.badRequest("VALIDATION_FAILED", "须同时填写" + param.label() + "及其上下限（整数百分比，下限不小于 "
                                + param.minFloor() + "、上限不大于 100），值须在上下限内");
                    }
                    repository.savePercentParam(id, param, value, min, max);
                    return repository.findPercentParam(id, param);
                });
    }

    public BusinessEntityRecord associateBusinessEntityProject(String entityId, ProjectAssociationRequest request) {
        requireProjectConfigurationAuthority();
        String id = requireText(entityId, "business_entity_id");
        return executeWrite("associateBusinessEntityProject:" + id, request == null ? null : request.idempotencyKey(),
                request, BusinessEntityRecord.class, "business_entity.project_associated", "business_entity.project_associate_failed",
                "entity.binding.manage", "business_entity", () -> {
                    String projectId = associationProject(request);
                    BusinessEntityRecord entity = repository.findBusinessEntityById(id)
                            .orElseThrow(() -> ApiException.notFound("BUSINESS_ENTITY_NOT_FOUND", "主体不存在"));
                    repository.associateBusinessEntityProject(id, projectId);
                    return entity;
                });
    }

    private void requireProjectConfigurationAuthority() {
        authorizationService.requirePlatformScope();
        if (!isMasterAuthority()) {
            throw ApiException.forbidden("MASTER_AUTHORITY_REQUIRED", "项目归属配置须由持授权密钥的最高权限执行");
        }
    }

    private String associationProject(ProjectAssociationRequest request) {
        ProjectAssociationRequest actual = requireRequest(request);
        String projectId = requireText(actual.projectId(), "project_id");
        requireText(actual.reason(), "reason");
        if (!repository.projectExists(projectId)) {
            throw ApiException.notFound("PROJECT_NOT_FOUND", "项目不存在");
        }
        return projectId;
    }

    private MerchantRecord findMerchant(String id) {
        return repository.findMerchantById(id)
                .orElseThrow(() -> ApiException.notFound("MERCHANT_NOT_FOUND", "商户不存在或已被删除"));
    }

    /**
     * 18E（第 19 条 19-R2）（治理地图第 659 行「在所分配的权限内可以查看、处理该角色可查看项目的数据」）：商户须在该入口权限码可触及的项目里，
     * 平台管理员不限。写入口在幂等之前调用（范围闸在幂等之前），执行体内只按编号取行。
     * 18E（第 20 条 20-R2）（同行「商户在多个项目经营的，各经营项目的员工和主项目的员工一样，可以修改、存档、删除这份商户主档案」）：
     * 判据为该商户的经营项目（主项目加已批准追加的项目）里任一在可触及范围内。
     */
    public MerchantRecord requireMerchant(String id, String code) {
        MerchantRecord merchant = findMerchant(id);
        if (!platformWide()) {
            AuthorizationService.ProjectReach reach = reachOf(code);
            if (repository.listMerchantOperatingProjectIds(id).stream().noneMatch(reach::covers)) {
                throw ApiException.forbidden("PROJECT_SCOPE_MISMATCH", "无权访问该项目的数据");
            }
        }
        return merchant;
    }

    /** 18E 组间遗漏（第 20 条连带）：商户的经营项目（主项目加已批准追加的项目），供控制器逐行判联系人手机号明文。 */
    public List<String> merchantOperatingProjectIds(String merchantId) {
        return repository.listMerchantOperatingProjectIds(merchantId);
    }

    /** 18E（第 19 条 19-R2）：入口权限码可触及的项目范围（平台口径闸照旧先过）。 */
    AuthorizationService.ProjectReach reachOf(String code) {
        authorizationService.requirePlatformScope();
        return authorizationService.projectReach(authorizationService.currentActor(), code);
    }

    /** 18E（第 19 条 19-R2）：列表按入口权限码可触及的项目取——平台管理员全量；恰好只到本人项目的走原来的单项目查询；其余按可触及项目集合取。 */
    private <T> PageResponse<T> scopedPage(String code, Supplier<PageResponse<T>> all,
            java.util.function.Function<String, PageResponse<T>> own,
            java.util.function.Function<java.util.Collection<String>, PageResponse<T>> reachable) {
        if (platformWide()) {
            return all.get();
        }
        AuthorizationService.ProjectReach reach = reachOf(code);
        return reach.onlyOwnProject().isPresent() ? own.apply(currentProject()) : reachable.apply(reach.organizationIds());
    }

    /** D-032：平台管理员（项目范围为空＝全量）不受当前项目限定；普通项目岗位按真实项目校验（M009-038）。 */
    boolean platformWide() {
        authorizationService.requirePlatformScope();
        return authorizationService.currentProjectScopeQuietly().isEmpty();
    }

    private String currentProject() {
        authorizationService.requirePlatformScope();
        String scope = authorizationService.currentProjectScopeQuietly().orElse(null);
        return scope != null && repository.projectExists(scope) ? scope : null;
    }

    private String requireCurrentProject(String projectId) {
        if (platformWide()) {
            if (projectId == null || !repository.projectExists(projectId)) {
                throw ApiException.notFound("PROJECT_NOT_FOUND", "项目不存在");
            }
            return projectId;
        }
        String current = currentProject();
        if (current == null || !current.equals(projectId)) {
            throw ApiException.forbidden("PROJECT_SCOPE_MISMATCH", "无权访问该项目的数据");
        }
        return current;
    }

    /**
     * 新建记录的落地项目。平台管理员与最高权限分支不变；其余按18E（第 19 条 19-R2）（治理地图第 659 行「角色能查看哪些项目，持有这类角色的员工
     * 就能在哪些项目新建记录」）：落地项目＝请求 project_id，不带取本人项目；为空、不是项目或不在该码可触及范围内一律 403。
     */
    private String creationProject(String requested, boolean allowMasterConfiguration, String code) {
        String explicit = trimToNull(requested);
        if (allowMasterConfiguration && isMasterAuthority() && explicit != null) {
            if (!repository.projectExists(explicit)) {
                throw ApiException.notFound("PROJECT_NOT_FOUND", "项目不存在");
            }
            return explicit;
        }
        if (platformWide()) {
            // 平台管理员新建须显式给出已存在的项目，不按「当前项目」隐式填。
            return requireCurrentProject(requireText(explicit, "project_id"));
        }
        String landing = explicit == null ? currentProject() : explicit;
        if (landing == null || !repository.projectExists(landing) || !reachOf(code).covers(landing)) {
            throw ApiException.forbidden("PROJECT_SCOPE_MISMATCH", "无权访问该项目的数据");
        }
        return landing;
    }

    /** M009-028：BSM-004「下线就不能再用」——新项目/空间/绑定只能引用未存档且未审批删除的商户；档案更新、存档/恢复与删除流程仍经 requireMerchant 命中已存档行。 */
    MerchantRecord requireActiveMerchant(String id, String code) {
        return requireActive(requireMerchant(id, code));
    }

    static MerchantRecord requireActive(MerchantRecord merchant) {
        if (merchant.archivedAt() != null || "approved".equals(merchant.deleteStatus())) {
            throw ApiException.badRequest("MERCHANT_ARCHIVED", "商户已存档或已删除，不能再用于新的项目、空间或主体绑定");
        }
        return merchant;
    }

    public PageResponse<ProjectRecord> listProjects() {
        return listProjects(DEFAULT_PAGE, LIST_MAX_PAGE_SIZE);
    }

    public PageResponse<ProjectRecord> listProjects(int page, int size) {
        PageResponse<ProjectRecord> result = scopedPage("governance.project.view",
                () -> repository.listProjectsPaged(page, size),
                project -> repository.listProjectsPaged(project, page, size),
                projects -> repository.listProjectsPaged(projects, page, size));
        auditEventService.recordSuccess(
                "project.viewed",
                "governance.project.view",
                "project",
                "all",
                null,
                null,
                Map.of("count", result.items().size(), "total", result.total())
        );
        return result;
    }

    public ProjectRecord createProject(ProjectRequest request) {
        authorizationService.requirePlatformScope();
        return executeWrite(
                "createProject",
                idempotencyKey(request),
                request,
                ProjectRecord.class,
                "project.created",
                "project.create_failed",
                "governance.project.manage",
                "project",
                () -> {
                    String name = requireText(request == null ? null : request.name(), "name");
                    String venueType = requireText(request == null ? null : request.venueType(), "venue_type");
                    String merchantId = trimToNull(request.merchantId());
                    if (merchantId != null) {
                        requireActiveMerchant(merchantId, "governance.project.manage");
                    }
                    String status = requireProjectStatus(request.status());
                    if (request.capacity() != null && request.capacity() < 0) {
                        throw ApiException.badRequest("VALIDATION_FAILED", "容量不得为负数");
                    }
                    Instant now = Instant.now();
                    return repository.saveProject(new ProjectRecord(
                            "prj_" + UUID.randomUUID(),
                            merchantId,
                            venueType,
                            name,
                            trimToNull(request.code()),
                            trimToNull(request.floor()),
                            request.capacity(),
                            status,
                            now,
                            now,
                            trimToNull(request.ownerPerson()),
                            trimToNull(request.address()),
                            trimToNull(request.businessScope())
                    ));
                }
        );
    }

    /**
     * 3.13：空间存在性（招商线索/意向的意向铺位校验用）。18E（第 19 条 19-R2）：空间须归属给定项目（招商按线索的落地项目核，项目范围由招商入口按码核过）；
     * 项目为空时只有平台管理员只核存在。
     */
    public boolean spaceExists(String spaceId, String projectId) {
        if (spaceId == null) {
            return false;
        }
        java.util.Optional<SpaceRecord> space = repository.findSpaceById(spaceId);
        return projectId == null ? platformWide() && space.isPresent()
                : space.filter(found -> projectId.equals(found.projectId())).isPresent();
    }

    /** 18E（第 19 条 19-R2）：空间所在项目（招商新建线索不带 project_id 时按意向铺位取落地项目）；空间不存在返回空。 */
    public String spaceProjectId(String spaceId) {
        return spaceId == null ? null : repository.findSpaceById(spaceId).map(SpaceRecord::projectId).orElse(null);
    }

    /** 18E（第 19 条 19-R2）：项目是否存在（招商新建线索、品牌核落地项目用）。 */
    public boolean projectExists(String projectId) {
        return projectId != null && repository.projectExists(projectId);
    }

    public PageResponse<SpaceRecord> listSpaces() {
        return listSpaces(DEFAULT_PAGE, LIST_MAX_PAGE_SIZE);
    }

    public PageResponse<SpaceRecord> listSpaces(int page, int size) {
        PageResponse<SpaceRecord> result = scopedPage("governance.space.view",
                () -> repository.listSpacesPaged(page, size),
                project -> repository.listSpacesPaged(project, page, size),
                projects -> repository.listSpacesPaged(projects, page, size));
        auditEventService.recordSuccess(
                "space.viewed",
                "governance.space.view",
                "space",
                "all",
                null,
                null,
                Map.of("count", result.items().size(), "total", result.total())
        );
        return result;
    }

    public PageResponse<SpaceTypeRecord> listSpaceTypes() {
        List<SpaceTypeRecord> records = repository.listSpaceTypes();
        auditEventService.recordSuccess(
                "space_type.viewed", "governance.space.view", "space_type", "all", null, null,
                Map.of("count", records.size()));
        return PageResponse.of(records, DEFAULT_PAGE, LIST_MAX_PAGE_SIZE);
    }

    public SpaceTypeRecord createSpaceType(com.complex.platform.governance.dto.SpaceTypeRequest request) {
        authorizationService.requirePlatformScope();
        return executeWrite(
                "createSpaceType",
                request == null ? null : request.idempotencyKey(),
                request,
                SpaceTypeRecord.class,
                "space_type.updated",
                "space_type.update_failed",
                "governance.space.manage",
                "space_type",
                () -> {
                    String typeCode = requireText(request == null ? null : request.typeCode(), "type_code");
                    String typeName = requireText(request == null ? null : request.typeName(), "type_name");
                    Instant now = Instant.now();
                    java.util.Optional<SpaceTypeRecord> existing = repository.listSpaceTypes().stream()
                            .filter(item -> typeCode.equals(item.typeCode()))
                            .findFirst();
                    if (existing.isPresent()) {
                        throw ApiException.conflict("SPACE_TYPE_CODE_EXISTS",
                                "该种类编码已存在，不能用新增改已有种类");
                    }
                    return repository.saveSpaceType(new SpaceTypeRecord(
                            "sptype_" + typeCode, typeCode, typeName,
                            request.sortOrder() == null ? 100 : request.sortOrder(),
                            "active", now, now));
                });
    }

    public void deleteSpaceType(String id) {
        authorizationService.requirePlatformScope();
        repository.findSpaceTypeById(id)
                .orElseThrow(() -> ApiException.notFound("SPACE_TYPE_NOT_FOUND", "空间种类不存在或已被删除"));
        throw ApiException.badRequest("SPACE_TYPE_DELETE_REQUIRES_APPROVAL", "删除须先存档，再申请并由最高权限审批");
    }

    public void archiveSpaceType(String id, String reason) {
        authorizationService.requirePlatformScope();
        requireText(reason, "reason");
        SpaceTypeRecord existing = repository.findSpaceTypeById(id)
                .orElseThrow(() -> ApiException.notFound("SPACE_TYPE_NOT_FOUND", "空间种类不存在或已被删除"));
        if ("pending_delete".equals(existing.status())) {
            throw ApiException.badRequest("SPACE_TYPE_ARCHIVE_NOT_ALLOWED", "待审批的删除申请不能用存档撤回，请驳回");
        }
        if ("disabled".equals(existing.status())) {
            throw ApiException.badRequest("SPACE_TYPE_ALREADY_DELETED", "该种类已删除");
        }
        Instant now = Instant.now();
        repository.saveSpaceType(new SpaceTypeRecord(
                existing.id(), existing.typeCode(), existing.typeName(), existing.sortOrder(),
                "archived", existing.createdAt(), now, now, actorId(), reason.trim()));
        auditEventService.recordSuccess(
                "space_type.archived", "governance.space.manage", "space_type", id, null, null,
                Map.of("type_code", existing.typeCode(), "reason", reason.trim()));
    }

    public void unarchiveSpaceType(String id) {
        authorizationService.requirePlatformScope();
        SpaceTypeRecord existing = repository.findSpaceTypeById(id)
                .orElseThrow(() -> ApiException.notFound("SPACE_TYPE_NOT_FOUND", "空间种类不存在或已被删除"));
        if (!Set.of("archived", "disabled").contains(existing.status())) {
            throw ApiException.badRequest("SPACE_TYPE_NOT_ARCHIVED", "只有已存档或已删除的种类可以恢复");
        }
        Instant now = Instant.now();
        repository.saveSpaceType(new SpaceTypeRecord(
                existing.id(), existing.typeCode(), existing.typeName(), existing.sortOrder(),
                "active", existing.createdAt(), now));
        auditEventService.recordSuccess(
                "space_type.unarchived", "governance.space.manage", "space_type", id, null, null,
                Map.of("type_code", existing.typeCode()));
    }

    @org.springframework.transaction.annotation.Transactional
    public void requestDeleteSpaceType(String id, String reason) {
        authorizationService.requirePlatformScope();
        SpaceTypeRecord existing = repository.findSpaceTypeById(id)
                .orElseThrow(() -> ApiException.notFound("SPACE_TYPE_NOT_FOUND", "空间种类不存在或已被删除"));
        if (!"archived".equals(existing.status())) {
            throw ApiException.badRequest("SPACE_TYPE_NOT_ARCHIVED", "要删除须先存档");
        }
        String text = requireText(reason, "reason");
        long used = repository.countSpacesByTypeCode(existing.typeCode());
        if (used > 0) {
            throw ApiException.conflict("SPACE_TYPE_IN_USE", "还有空间在用这个种类，不能删除");
        }
        String actor = actorId() == null ? "unknown" : actorId();
        if (isMasterAuthority()) {
            repository.saveSpaceTypeDeleteRequest(existing.id(), text, actor);
            repository.completeSpaceTypeDeleteRequest(existing.id(), "approved");
            repository.saveSpaceType(new SpaceTypeRecord(
                    existing.id(), existing.typeCode(), existing.typeName(), existing.sortOrder(),
                    "disabled", existing.createdAt(), Instant.now(),
                    existing.archivedAt(), existing.archivedBy(), existing.archiveReason()));
            auditEventService.recordSuccess(
                    "space_type.deleted", "governance.space.manage", "space_type", id, null, null,
                    Map.of("type_code", existing.typeCode(), "reason", text));
            return;
        }
        repository.saveSpaceType(new SpaceTypeRecord(
                existing.id(), existing.typeCode(), existing.typeName(), existing.sortOrder(),
                "pending_delete", existing.createdAt(), Instant.now(),
                existing.archivedAt(), existing.archivedBy(), existing.archiveReason()));
        repository.saveSpaceTypeDeleteRequest(existing.id(), text, actor);
        auditEventService.recordSuccess(
                "space_type.delete_requested", "governance.space.manage", "space_type", id, null, null,
                Map.of("type_code", existing.typeCode(), "reason", text));
    }

    @org.springframework.transaction.annotation.Transactional
    public void approveDeleteSpaceType(String id, String decision) {
        approveDeleteSpaceType(id, decision, null, null);
    }

    /**
     * 第十八批 BG 段第 261 条 261-B21-R2（PGM:528「⑤同一笔操作重复提交不重复生效」；PGM:303「同一次操作重复提交时，返回第一次的结果并提示已完成。」）：
     * 最高权限闸在幂等之前；取种类、待审批闸、禁自审、结论校验、写回与成功留痕在幂等层里，同一请求编号重发返回首次结果、不重复留痕。
     */
    @org.springframework.transaction.annotation.Transactional
    public void approveDeleteSpaceType(String id, String decision, String idempotencyKey, Object request) {
        authorizationService.requirePlatformScope();
        if (!isMasterAuthority()) {
            throw ApiException.forbidden("SPACE_TYPE_DELETE_APPROVER_NOT_MASTER", "空间种类删除只能由最高权限审批通过");
        }
        if (idempotencyService == null || idempotencyKey == null || idempotencyKey.isBlank()) {
            doApproveDeleteSpaceType(id, decision);
            return;
        }
        idempotencyService.execute("approveDeleteSpaceType:" + id, idempotencyKey, request,
                () -> doApproveDeleteSpaceType(id, decision), String.class);
    }

    /** 返回审批结论（approved／rejected），供幂等层存首次结果。 */
    private String doApproveDeleteSpaceType(String id, String decision) {
        SpaceTypeRecord existing = repository.findSpaceTypeById(id)
                .orElseThrow(() -> ApiException.notFound("SPACE_TYPE_NOT_FOUND", "空间种类不存在或已被删除"));
        if (!"pending_delete".equals(existing.status())) {
            throw ApiException.badRequest("SPACE_TYPE_DELETE_NOT_PENDING", "该种类没有待审批的删除申请");
        }
        String actor = actorId();
        String requestedBy = repository.findSpaceTypeDeleteRequestedBy(id);
        if (actor != null && actor.equals(requestedBy)) {
            throw ApiException.forbidden("SPACE_TYPE_SELF_APPROVE_FORBIDDEN", "删除申请发起人不能审批自己的申请");
        }
        String verdict = decision == null ? "" : decision.trim().toLowerCase(Locale.ROOT);
        if (!"approved".equals(verdict) && !"rejected".equals(verdict)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "审批结论必须为通过或驳回");
        }
        Instant now = Instant.now();
        String next = "approved".equals(verdict) ? "disabled" : "archived";
        repository.completeSpaceTypeDeleteRequest(existing.id(), verdict);
        repository.saveSpaceType(new SpaceTypeRecord(
                existing.id(), existing.typeCode(), existing.typeName(), existing.sortOrder(),
                next, existing.createdAt(), now, existing.archivedAt(), existing.archivedBy(), existing.archiveReason()));
        auditEventService.recordSuccess(
                "approved".equals(verdict) ? "space_type.delete_approved" : "space_type.delete_rejected", "governance.space.manage", "space_type", id, null, null,
                Map.of("decision", verdict, "type_code", existing.typeCode()));
        return verdict;
    }

    public SpaceRecord createSpace(SpaceRequest request) {
        authorizationService.requirePlatformScope();
        return executeWrite(
                "createSpace",
                idempotencyKey(request),
                request,
                SpaceRecord.class,
                "space.updated",
                "space.update_failed",
                "governance.space.manage",
                "space",
                () -> {
                    String spaceName = requireText(request == null ? null : request.spaceName(), "space_name");
                    String spaceType = requireText(request == null ? null : request.spaceType(), "space_type");
                    // 条目3 硬校验：space_type 必须是空间类型字典中处于 active 的取值（前端走下拉、后台可维护字典）。
                    if (!repository.listActiveSpaceTypeCodes().contains(spaceType)) {
                        throw com.complex.platform.common.api.ApiException.badRequest("VALIDATION_FAILED",
                                "空间种类必须是空间种类表中的启用值");
                    }
                    String projectId = requireText(request.projectId(), "project_id");
                    if (!repository.projectExists(projectId)) {
                        throw ApiException.notFound("PROJECT_NOT_FOUND", "项目不存在");
                    }
                    // 18E（第 19 条 19-R2）：项目须在 governance.space.manage 可触及范围内（平台管理员不限）
                    if (!platformWide() && !reachOf("governance.space.manage").covers(projectId)) {
                        throw ApiException.forbidden("PROJECT_SCOPE_MISMATCH", "无权访问该项目的数据");
                    }
                    String merchantId = trimToNull(request.merchantId());
                    if (merchantId != null) {
                        requireActiveMerchant(merchantId, "governance.space.manage");
                    }
                    String parentSpaceId = trimToNull(request.parentSpaceId());
                    if (parentSpaceId != null) {
                        SpaceRecord parent = repository.findSpaceById(parentSpaceId)
                                .orElseThrow(() -> ApiException.notFound("SPACE_NOT_FOUND", "上级空间不存在"));
                        if (!projectId.equals(parent.projectId())) {
                            throw ApiException.forbidden("PROJECT_SCOPE_MISMATCH", "上级空间须属于同一项目");
                        }
                    }
                    requireNonNegative(request.areaSquareMeter(), "空间面积");
                    Instant now = Instant.now();
                    return repository.saveSpace(new SpaceRecord(
                            "sp_" + UUID.randomUUID(),
                            projectId,
                            merchantId,
                            parentSpaceId,
                            spaceName,
                            spaceType,
                            trimToNull(request.floorNo()),
                            request.areaSquareMeter(),
                            request.polygonPoints() == null ? List.of() : request.polygonPoints(),
                            requireSpaceStatus(request.status()),
                            now,
                            now,
                            trimToNull(request.purpose()),
                            trimToNull(request.ownerUserId())
                    ));
                }
        );
    }

    public PageResponse<BusinessEntityBindingRecord> listBusinessEntityBindings() {
        return listBusinessEntityBindings(DEFAULT_PAGE, LIST_MAX_PAGE_SIZE);
    }

    public PageResponse<BusinessEntityBindingRecord> listBusinessEntityBindings(int page, int size) {
        try {
            PageResponse<BusinessEntityBindingRecord> result = scopedPage("entity.binding.view",
                    () -> repository.listBusinessEntityBindingsPaged(page, size),
                    project -> repository.listBusinessEntityBindingsPaged(project, page, size),
                    projects -> repository.listBusinessEntityBindingsPaged(projects, page, size));
            auditEventService.recordSuccess(
                    "entity_binding.viewed",
                    "entity.binding.view",
                    "business_entity_binding",
                    "all",
                    null,
                    null,
                    Map.of("count", result.items().size(), "total", result.total())
            );
            return result;
        } catch (RuntimeException exception) {
            auditEventService.recordFailure(
                    "entity_binding.view_failed",
                    "entity.binding.view",
                    "business_entity_binding",
                    "all",
                    null,
                    null,
                    codeOf(exception)
            );
            throw exception;
        }
    }

    public BusinessEntityBindingRecord createBusinessEntityBinding(BusinessEntityBindingRequest request) {
        return createBusinessEntityBinding(request, "entity.binding.manage");
    }

    /** 18E（第 19 条 19-R2）：scopeCode＝商户范围按哪个入口权限码判（招商签约自动建立绑定按 leasing.convert）。 */
    public BusinessEntityBindingRecord createBusinessEntityBinding(BusinessEntityBindingRequest request, String scopeCode) {
        authorizationService.requirePlatformScope();
        return executeWrite(
                "createBusinessEntityBinding",
                idempotencyKey(request),
                request,
                BusinessEntityBindingRecord.class,
                "entity_binding.changed",
                "entity_binding.change_failed",
                "entity.binding.manage",
                "business_entity_binding",
                () -> {
                    BusinessEntityBindingRequest actual = requireRequest(request);
                    String merchantId = requireText(actual.merchantId(), "merchant_id");
                    // M009-006：四类主体绑定的经营对象与三个主体都必须真实存在（BEQR-143/PGM-026）；M009-028：且商户未下线。
                    repository.lockMerchant(merchantId);
                    MerchantRecord merchant = requireActiveMerchant(merchantId, scopeCode);
                    String operationEntityId = requireBusinessEntity(actual.operationEntityId(), "operation_entity_id", merchant.projectId());
                    String contractEntityId = requireBusinessEntity(actual.contractEntityId(), "contract_entity_id", merchant.projectId());
                    String settlementEntityId = requireBusinessEntity(actual.settlementEntityId(), "settlement_entity_id", merchant.projectId());
                    MerchantOperationEntityGate.require(repository, merchant.cooperationForm(), operationEntityId);
                    requireUnfinishedBindingSlot(merchantId, null);
                    requireUnchangedFinancialSubjects(merchant, operationEntityId, contractEntityId, settlementEntityId);
                    LocalDate today = LocalDate.now(LocalZone.ID);
                    LocalDate effectiveFrom = actual.effectiveFrom() == null ? today : actual.effectiveFrom();
                    boolean effective = !effectiveFrom.isAfter(today);
                    Instant now = Instant.now();
                    BusinessEntityBindingRecord saved = repository.saveBusinessEntityBinding(new BusinessEntityBindingRecord(
                            UUID.randomUUID().toString(),
                            merchantId,
                            operationEntityId,
                            contractEntityId,
                            settlementEntityId,
                            effective ? "active" : "inactive",
                            effectiveFrom,
                            null,
                            trimToNull(actual.changeReason()),
                            now,
                            now
                    ));
                    if (effective) {
                        syncMerchantEntities(saved);
                    }
                    return saved;
                }
        );
    }

    public BusinessEntityBindingRecord changeBusinessEntityBinding(String id, StatusChangeRequest request) {
        authorizationService.requirePlatformScope();
        String bindingId = requireText(id, "id");
        return executeWrite(
                "changeBusinessEntityBinding:" + bindingId,
                idempotencyKey(request),
                request,
                BusinessEntityBindingRecord.class,
                "entity_binding.changed",
                "entity_binding.change_failed",
                "entity.binding.manage",
                "business_entity_binding",
                () -> requireMerchant(repository.findBusinessEntityBindingById(bindingId)
                        .orElseThrow(() -> ApiException.notFound("BINDING_NOT_FOUND", "主体绑定不存在或已被删除"))
                        .merchantId(), "entity.binding.manage"),
                () -> {
                    StatusChangeRequest actual = requireRequest(request);
                    String status = requireText(actual.action(), "action");
                    if (!Set.of("active", "inactive", "suspended").contains(status)) {
                        throw ApiException.badRequest("VALIDATION_FAILED", "操作必须为启用、停用或暂停");
                    }
                    String reason = requireText(actual.reason(), "reason");
                    BusinessEntityBindingRecord located = repository.findBusinessEntityBindingById(bindingId)
                            .orElseThrow(() -> ApiException.notFound("BINDING_NOT_FOUND", "主体绑定不存在或已被删除"));
                    repository.lockMerchant(located.merchantId());
                    BusinessEntityBindingRecord existing = repository.findBusinessEntityBindingById(bindingId).orElseThrow();
                    MerchantRecord merchant = findMerchant(existing.merchantId());
                    LocalDate today = LocalDate.now(LocalZone.ID);
                    if (existing.effectiveTo() != null) {
                        throw ApiException.conflict("BINDING_PERIOD_ENDED", "已结束的主体绑定不能重新打开或改写历史期间");
                    }
                    if ("active".equals(existing.status()) && !"active".equals(status)) {
                        throw ApiException.conflict("BINDING_FINANCIAL_CHANGE_REQUIRES_REVIEW",
                                "停用生效中的主体绑定须经过财税权责变更审核");
                    }
                    if (existing.effectiveFrom() != null && existing.effectiveFrom().isAfter(today)) {
                        throw ApiException.conflict("BINDING_NOT_EFFECTIVE", "主体绑定尚未到生效日期，不能提前启用或结束");
                    }
                    if ("active".equals(status)) {
                        requireActive(merchant);
                        requireBusinessEntity(existing.operationEntityId(), "operation_entity_id", merchant.projectId());
                        requireBusinessEntity(existing.contractEntityId(), "contract_entity_id", merchant.projectId());
                        requireBusinessEntity(existing.settlementEntityId(), "settlement_entity_id", merchant.projectId());
                        requireUnfinishedBindingSlot(existing.merchantId(), existing.id());
                        requireUnchangedFinancialSubjects(merchant, existing.operationEntityId(),
                                existing.contractEntityId(), existing.settlementEntityId());
                        MerchantOperationEntityGate.require(repository, merchant.cooperationForm(), existing.operationEntityId());
                    }
                    Instant now = Instant.now();
                    BusinessEntityBindingRecord saved = repository.saveBusinessEntityBinding(new BusinessEntityBindingRecord(
                            existing.id(),
                            existing.merchantId(),
                            existing.operationEntityId(),
                            existing.contractEntityId(),
                            existing.settlementEntityId(),
                            status,
                            existing.effectiveFrom(),
                            "active".equals(status) ? null : LocalDate.now(LocalZone.ID),
                            reason,
                            existing.createdAt(),
                            now
                    ));
                    if ("active".equals(status)) {
                        syncMerchantEntities(saved);
                    }
                    return saved;
                }
        );
    }




    /** V348+V384 业态必填且必须是六值之一；招商自动建档与后台手工建档同一入口、同一校验。 */
    /**
     * FS-024（ENUM L195；操作员裁决 2026-10-19 第二轮第 7 条「本批补字段与闸」）：业态为「其他」的商户必须指定一家主管公司并说明理由，
     * 主管公司只能是在用（status=active）的城市项目公司或域主管公司。第十八批 DV 段第 722 条 722-R1（JDV-37）：按「平台自己的公司」认——城市项目公司按角色认，
     * 娱乐平台、游乐、传媒、中央餐饮四家域主管公司按出厂编号认（{@link MerchantOperationEntityGate#platformOwnCompany}）；登记为 management_company 的对方公司
     * 不可选。缺失 400 MERCHANT_SUPERVISING_COMPANY_REQUIRED；
     * 主体不存在／不在用／角色不符 400 MERCHANT_SUPERVISING_COMPANY_INVALID；项目范围操作者填未关联当前项目的主体 403 PROJECT_SCOPE_MISMATCH
     * （与 requireBusinessEntity 同一项目关联闸，M009-006）。
     */
    private void requireSupervisingCompany(String entityId, String reason, String projectId) {
        if (entityId == null || reason == null) {
            throw ApiException.badRequest("MERCHANT_SUPERVISING_COMPANY_REQUIRED",
                    "业态为「其他」的商户必须在商户档案里指定一家主管公司并说明理由");
        }
        BusinessEntityRecord entity = repository.findBusinessEntityById(entityId).orElse(null);
        if (entity == null || !"active".equals(entity.status())
                || !MerchantOperationEntityGate.platformOwnCompany(entity)) {
            throw ApiException.badRequest("MERCHANT_SUPERVISING_COMPANY_INVALID",
                    "主管公司只能从在用的城市项目公司或域主管公司中选择：" + entityId);
        }
        if (!platformWide() && !repository.businessEntityInProject(entityId, projectId)) {
            throw ApiException.forbidden("PROJECT_SCOPE_MISMATCH", "该主体未关联该商户所在项目");
        }
    }

    private static String requireBusinessFormat(String raw) {
        String value = requireText(raw, "merchant_type");
        if (!MERCHANT_BUSINESS_FORMATS.contains(value)) {
            throw ApiException.badRequest("MERCHANT_BUSINESS_FORMAT_INVALID",
                    "商户业态必须为 酒吧/餐饮/零售/游乐/传媒/其他 之一");
        }
        return value;
    }

    /** M009-003：合作方式非空时须为六类之一；空＝尚未确定（招商签约阶段）。 */
    private static String requireCooperationForm(String raw) {
        String value = trimToNull(raw);
        if (value != null && !MERCHANT_COOPERATION_FORMS.contains(value)) {
            throw ApiException.badRequest("MERCHANT_COOPERATION_FORM_INVALID",
                    "合作方式必须为 自营/租赁/联营/代运营/服务商接入/其他 之一");
        }
        return value;
    }

    /** M009-004：商户/运营主体状态白名单（BEQR-155）；缺省正常（active）。 */
    private String requireSubjectStatus(String raw) {
        String value = trimToDefault(raw, "active");
        if (!SUBJECT_STATUSES.contains(value)) {
            throw ApiException.badRequest("VALIDATION_FAILED",
                    "状态必须为 待准入/正常/暂停/终止/黑名单 之一"
                            + "；归档请使用存档操作");
        }
        return value;
    }

    /** M009-004：综合体项目状态白名单（BEQR-154）；缺省已启用（active）。 */
    private String requireProjectStatus(String raw) {
        String value = trimToDefault(raw, "active");
        if (!PROJECT_STATUSES.contains(value)) {
            throw ApiException.badRequest("VALIDATION_FAILED",
                    "项目状态必须为 草稿/待启用/已启用/暂停/终止/归档 之一");
        }
        return value;
    }

    /** M009-036：空间状态白名单＝已发布 V203 chk_spaces_status 二值（active/unavailable），缺省 active；不引入其它状态。 */
    String requireSpaceStatus(String raw) {
        String value = trimToDefault(raw, "active");
        if (!SPACE_STATUSES.contains(value)) {
            throw ApiException.badRequest("VALIDATION_FAILED",
                    "空间状态必须为 可用/不可用 之一");
        }
        return value;
    }

    /** M009-005：主体角色白名单（PGM-018/019）；非法值在服务层以中文 400 拒绝，不落到数据库 CHECK。 */
    private static String requireBusinessEntityRole(String raw) {
        String value = requireText(raw, "entity_role");
        if (!BUSINESS_ENTITY_ROLES.contains(value)) {
            throw ApiException.badRequest("VALIDATION_FAILED",
                    "主体角色必须为 顶层平台/城市项目公司/域主管公司 之一");
        }
        return value;
    }

    /** M009-006：绑定引用的主体必须存在；18E（第 19 条 19-R2）：项目范围操作者引用的主体须关联该商户所在项目（新建商户按落地项目）。 */
    private String requireBusinessEntity(String raw, String fieldName, String projectId) {
        String id = requireText(raw, fieldName);
        if (!repository.businessEntityExists(id)) {
            throw ApiException.notFound("BUSINESS_ENTITY_NOT_FOUND", "主体不存在：" + id);
        }
        if (!platformWide() && !repository.businessEntityInProject(id, projectId)) {
            throw ApiException.forbidden("PROJECT_SCOPE_MISMATCH", "该主体未关联该商户所在项目");
        }
        MerchantOperationEntityGate.requireInUse(repository, id);
        return id;
    }

    void requireUnchangedFinancialSubjects(MerchantRecord merchant, String operationId,
            String contractId, String settlementId) {
        boolean unbound = merchant.businessEntityId() == null && merchant.contractEntityId() == null
                && merchant.settlementEntityId() == null;
        if (!unbound && (!java.util.Objects.equals(merchant.businessEntityId(), operationId)
                || !java.util.Objects.equals(merchant.contractEntityId(), contractId)
                || !java.util.Objects.equals(merchant.settlementEntityId(), settlementId))) {
            throw ApiException.conflict("BINDING_FINANCIAL_CHANGE_REQUIRES_REVIEW",
                    "变更已有经营、合同或结算主体须经过财税权责变更审核");
        }
    }

    private void requireUnfinishedBindingSlot(String merchantId, String excludedId) {
        if (repository.hasUnfinishedBusinessEntityBinding(merchantId, excludedId)) {
            throw ApiException.conflict("ACTIVE_BINDING_EXISTS", "该商户已存在生效或待生效的主体绑定，不能重复绑定");
        }
    }

    /** M009-008：PGM-026「合同、结算、权限、看板、第三方接入都引用同一组绑定」——生效绑定是商户三个主体列的唯一来源，激活时同步投影。 */
    void syncMerchantEntities(BusinessEntityBindingRecord binding) {
        repository.findMerchantById(binding.merchantId()).ifPresent(merchant -> repository.saveMerchant(
                merchant.withEntities(binding.operationEntityId(), binding.contractEntityId(),
                        binding.settlementEntityId(), Instant.now())));
    }

    /** M009-009：当前操作者是否为持授权 U 盘密钥的最高权限；无鉴权上下文回退 false。 */
    private boolean isMasterAuthority() {
        if (authorizationService == null) {
            return false;
        }
        try {
            return authorizationService.isMasterAuthority(authorizationService.currentActor());
        } catch (RuntimeException unauthenticated) {
            return false;
        }
    }

    private MerchantRecord saveMerchant(
            String operationId,
            String merchantId,
            MerchantProfileRequest request,
            boolean update,
            boolean supervisingCompanyRequired,
            String scopeCode
    ) {
        return executeWrite(
                operationId,
                idempotencyKey(request),
                request,
                MerchantRecord.class,
                "merchant.updated",
                "merchant.update_failed",
                "merchant.profile.manage",
                "merchant",
                () -> {
                    if (update) {
                        requireMerchant(merchantId, scopeCode);
                    }
                },
                () -> {
                    String merchantName = requireText(request == null ? null : request.merchantName(), "merchant_name");
                    String merchantType = requireBusinessFormat(request == null ? null : request.merchantType());
                    String cooperationForm = requireCooperationForm(request.cooperationForm());
                    String status = requireSubjectStatus(request.status());
                    // M009-001/002：更新须命中已有商户，并保留存档/删除申请状态与 createdAt；
                    // M009-008：三个主体列以生效绑定为准，档案更新不覆盖。
                    MerchantRecord existing = update ? findMerchant(merchantId) : null;
                    String projectId = existing == null ? creationProject(request.projectId(), false, scopeCode) : existing.projectId();
                    if (existing != null && trimToNull(request.projectId()) != null
                            && !java.util.Objects.equals(projectId, request.projectId().trim())) {
                        throw ApiException.forbidden("PROJECT_SCOPE_MISMATCH", "普通档案更新不能变更商户的项目归属");
                    }
                    // FS-024（ENUM L195「选“其他”的商户，必须在商户档案里指定一家主管公司并说明理由」）：仅业态为其他时必填，其他业态不得填写；
                    // 招商签约自动建档（supervisingCompanyRequired=false）不触发必填、填了才校验，见 createMerchantOnLeasingSign。
                    String supervisingCompanyId = trimToNull(request.supervisingCompanyId());
                    String supervisingCompanyReason = trimToNull(request.supervisingCompanyReason());
                    if ("other".equals(merchantType)) {
                        if (supervisingCompanyRequired || supervisingCompanyId != null || supervisingCompanyReason != null) {
                            requireSupervisingCompany(supervisingCompanyId, supervisingCompanyReason, projectId);
                        }
                    } else if (supervisingCompanyId != null || supervisingCompanyReason != null) {
                        throw ApiException.badRequest("MERCHANT_SUPERVISING_COMPANY_NOT_ALLOWED",
                                "只有业态为「其他」的商户才在档案里指定主管公司与理由");
                    }
                    if (existing != null && merchantFormatGate != null) {
                        merchantFormatGate.require(existing, merchantType, supervisingCompanyId, isMasterAuthority());
                    }
                    if (existing == null) {
                        if (trimToNull(request.businessEntityId()) != null) requireBusinessEntity(request.businessEntityId(), "business_entity_id", projectId);
                        if (trimToNull(request.contractEntityId()) != null) requireBusinessEntity(request.contractEntityId(), "contract_entity_id", projectId);
                        if (trimToNull(request.settlementEntityId()) != null) requireBusinessEntity(request.settlementEntityId(), "settlement_entity_id", projectId);
                    }
                    MerchantOperationEntityGate.require(repository, cooperationForm, existing == null ? trimToNull(request.businessEntityId()) : existing.businessEntityId());
                    if (existing != null && "terminated".equals(existing.status()) && trimToNull(request.status()) == null) {
                        status = existing.status();
                    }
                    if ("terminated".equals(status) && (existing == null || !"terminated".equals(existing.status()))) {
                        throw ApiException.conflict("MERCHANT_EXIT_REQUIRES_BUFFER", "商户退出须经过退出缓冲流程，不能直接终止");
                    }
                    requireNonNegative(request.areaSquareMeter(), "面积");
                    requireNonNegative(request.leasedAreaSquareMeter(), "租赁面积");
                    requireNonNegative(request.rentPerSquareMeter(), "每平方米租金");
                    Instant now = Instant.now();
                    return repository.saveMerchant(new MerchantRecord(
                            merchantId,
                            merchantName,
                            merchantType,
                            existing == null ? trimToNull(request.businessEntityId()) : existing.businessEntityId(),
                            existing == null ? trimToNull(request.contractEntityId()) : existing.contractEntityId(),
                            existing == null ? trimToNull(request.settlementEntityId()) : existing.settlementEntityId(),
                            trimToNull(request.contactName()),
                            com.complex.platform.common.PhoneMask.keepIfMasked(trimToNull(request.contactPhone()), existing == null ? null : existing.contactPhone()),
                            trimToNull(request.ownerPerson()),
                            trimToNull(request.mallBlockCode()),
                            request.areaSquareMeter(),
                            request.leasedAreaSquareMeter(),
                            trimToNull(request.secondaryContactName()),
                            com.complex.platform.common.PhoneMask.keepIfMasked(trimToNull(request.secondaryContactPhone()), existing == null ? null : existing.secondaryContactPhone()),
                            request.rentPerSquareMeter(),
                            cooperationForm,
                            status,
                            existing == null ? now : existing.createdAt(),
                            now,
                            existing == null ? null : existing.archivedAt(),
                            existing == null ? null : existing.archivedBy(),
                            existing == null ? "none" : existing.deleteStatus(),
                            existing == null ? null : existing.deleteRequestedBy(),
                            existing == null ? null : existing.deleteRequestedAt(),
                            existing == null ? null : existing.deleteReason(),
                            projectId,
                            supervisingCompanyId,
                            supervisingCompanyReason
                    ));
                }
        );
    }

    private <T> T executeWrite(
            String operationId,
            String idempotencyKey,
            Object request,
            Class<T> responseType,
            String successEvent,
            String failureEvent,
            String permissionCode,
            String businessType,
            Supplier<T> action
    ) {
        return executeWrite(operationId, idempotencyKey, request, responseType, successEvent, failureEvent, permissionCode,
                businessType, () -> { }, action);
    }

    /** 18E（第 19 条 19-R2）：scopeGate＝既有对象的范围闸，在幂等之前跑（同一幂等键重放也要再过），被拒照旧记失败留痕。 */
    <T> T executeWrite(
            String operationId,
            String idempotencyKey,
            Object request,
            Class<T> responseType,
            String successEvent,
            String failureEvent,
            String permissionCode,
            String businessType,
            Runnable scopeGate,
            Supplier<T> action
    ) {
        try {
            scopeGate.run();
        } catch (RuntimeException exception) {
            auditEventService.recordFailure(failureEvent, permissionCode, businessType, null, null, idempotencyKey, codeOf(exception));
            throw exception;
        }
        return operations.executeWrite(
                operationId,
                idempotencyKey,
                request,
                responseType,
                AuditedOperation.of(successEvent, failureEvent, permissionCode, businessType),
                action,
                this::businessId,
                auditMetadata(request)
        );
    }

    private Map<String, Object> auditMetadata(Object request) {
        Map<String, Object> metadata = new java.util.LinkedHashMap<>();
        String reason = null;
        if (request instanceof ProjectAssociationRequest value) {
            reason = value.reason();
            if (value.projectId() != null) metadata.put("projectId", value.projectId().trim());
        } else if (request instanceof MerchantArchiveRequest value) {
            reason = value.reason();
        } else if (request instanceof MerchantDeleteRequest value) {
            reason = value.reason();
        } else if (request instanceof StatusChangeRequest value) {
            reason = value.reason();
        } else if (request instanceof BusinessEntityBindingRequest value) {
            reason = value.changeReason();
        } else if (request instanceof MerchantDeleteApprovalRequest value) {
            if (value.decision() != null) metadata.put("decision", value.decision().trim().toLowerCase(Locale.ROOT));
            if (value.comment() != null) metadata.put("comment", value.comment().trim());
        }
        if (reason != null) metadata.put("reason", reason.trim());
        return Map.copyOf(metadata);
    }

    void requireNonNegative(java.math.BigDecimal value, String label) {
        if (value != null && value.signum() < 0) {
            throw ApiException.badRequest("VALIDATION_FAILED", label + "不得为负数");
        }
    }

    private String trimToDefault(String value, String defaultValue) {
        String trimmed = value == null ? "" : value.trim();
        return trimmed.isEmpty() ? defaultValue : trimmed;
    }

    private <T> T requireRequest(T request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
        }
        return request;
    }

    private String idempotencyKey(BusinessEntityRequest request) {
        return request == null ? null : request.idempotencyKey();
    }

    private String idempotencyKey(MerchantProfileRequest request) {
        return request == null ? null : request.idempotencyKey();
    }

    private String idempotencyKey(ProjectRequest request) {
        return request == null ? null : request.idempotencyKey();
    }

    private String idempotencyKey(SpaceRequest request) {
        return request == null ? null : request.idempotencyKey();
    }

    private String idempotencyKey(BusinessEntityBindingRequest request) {
        return request == null ? null : request.idempotencyKey();
    }

    private String idempotencyKey(StatusChangeRequest request) {
        return request == null ? null : request.idempotencyKey();
    }



    private String businessId(Object value) {
        if (value instanceof SpaceTypeRecord record) return record.id();
        if (value instanceof MerchantDeleteDecision decision) return decision.merchantId();
        if (value instanceof BusinessEntityRecord record) {
            return record.id();
        }
        if (value instanceof MerchantRecord record) {
            return record.id();
        }
        if (value instanceof MerchantPendingClearAlertRecord record) {
            return record.merchantId();
        }
        if (value instanceof MerchantTableTransferLimitRecord record) {
            return record.merchantId();
        }
        if (value instanceof MerchantPercentParamRecord record) {
            return record.merchantId();
        }
        if (value instanceof ProjectRecord record) {
            return record.id();
        }
        if (value instanceof SpaceRecord record) {
            return record.id();
        }
        if (value instanceof BusinessEntityBindingRecord record) {
            return record.id();
        }
        return null;
    }

    private String codeOf(RuntimeException exception) {
        if (exception instanceof ApiException apiException) {
            return apiException.code();
        }
        return exception.getClass().getSimpleName();
    }
}
