package com.complex.platform.amusement;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.amusement.dto.AmusementIncidentActionRequest;
import com.complex.platform.amusement.dto.AmusementIncidentCloseRequest;
import com.complex.platform.amusement.dto.AmusementIncidentCreateRequest;
import com.complex.platform.amusement.dto.AmusementSafetyNoticeCreateRequest;
import com.complex.platform.amusement.dto.AmusementWaiverAcknowledgementRequest;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.RiskAlertService;
import com.complex.platform.evidence.dto.RiskAlertReportRequest;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import static com.complex.platform.common.Strings.trimToNull;
import static com.complex.platform.common.Strings.requireText;

@Service
public class AmusementSafetyService {

    private static final Set<String> NOTICE_TYPES = Set.of("safety_notice", "waiver", "risk_disclosure");
    private static final Set<String> STATUSES = Set.of("active", "inactive", "archived");
    private static final Set<String> SEVERITIES = Set.of("low", "medium", "high", "critical");
    private static final Set<String> ACTION_TARGET_STATUSES = Set.of("processing", "pending_external", "resolved");
    private static final Set<String> TERMINAL_STATUSES = Set.of("closed", "cancelled");
    // 第十八批 CV 段第 444 条 444-R1、EF 段第 474 条 474-R1（BSM:1273「记录巡检、暂停、关闭、故障、超容和游客争议。」）：登记入口收事故（accident）、设备故障
    // （fault）与游客争议（complaint）；超容（over_capacity）只由系统写。
    private static final Set<String> INCIDENT_TYPES = Set.of("accident", "fault", "complaint");
    /** 经手本单的处置类型（{@link #handledIncident}）：确认类（closed 等）不算。 */
    private static final Set<String> HANDLING_ACTIONS = Set.of("created", "commented", "status_changed", "device_changed");

    private final AmusementSafetyRepository repository;
    private final IdempotencyService idempotencyService;
    private final AuditEventService auditEventService;
    private final AuthorizationService authorizationService;
    // P1：evidence 统一异常责任链服务。安全事件除写孤岛 amusement_incidents 外，
    // 再接入统一 risk_alerts（source_domain='amusement'）。
    // 可为 null（向后兼容/单测无 SecurityContext 环境）；接入为 fail-safe，不阻塞事件创建主链。
    private final RiskAlertService riskAlertService;

    /** 第十八批 CV 段第 444 条 444-R1：登记时核游乐项目与设备（字段注入免改构造点；单测未注入即不核）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    AmusementRepository amusementRepository;

    /** 第十八批 DE 段第 462 条 462-R7、462-R8：解析游乐项目所属综合体（字段注入免改构造点；单测未注入即写入只核商户）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    AmusementBusinessDayService businessDays;

    /** 第十八批 EF 段第 475 条 475-R1：按发生时刻算场内人数（字段注入免改构造点；单测未注入即不算）。 */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    AmusementIncidentEvacuation evacuation;
    /** 462-R7、462-R8：不挂商户账号按可触及综合体的范围（同 AmusementService 的 projectReadScope）。 */
    private final AmusementProjectReadScope readScope;

    @org.springframework.beans.factory.annotation.Autowired
    public AmusementSafetyService(
            AmusementSafetyRepository repository,
            IdempotencyService idempotencyService,
            AuditEventService auditEventService,
            AuthorizationService authorizationService,
            RiskAlertService riskAlertService
    ) {
        this.repository = repository;
        this.idempotencyService = idempotencyService;
        this.auditEventService = auditEventService;
        this.authorizationService = authorizationService;
        this.riskAlertService = riskAlertService;
        this.readScope = new AmusementProjectReadScope(authorizationService, () -> businessDays);
    }

    public PageResponse<AmusementSafetyNoticeRecord> listSafetyNotices() {
        Optional<String> scope = authorizationService.currentMerchantScope();
        List<AmusementSafetyNoticeRecord> records = scope.isPresent()
                ? repository.findSafetyNoticesByMerchant(scope.get())
                : repository.findAllSafetyNotices();
        auditEventService.recordSuccess(
                "amusement.safety_notice.list",
                "amusement.safety_notice.view",
                "amusement_safety_notice",
                "all",
                requestId(),
                null,
                Map.of("count", records.size())
        );
        return new PageResponse<>(records, 1, 50, records.size());
    }

    @com.complex.platform.gate.GuardedAction(capability = "amusement.safety_notice.manage")
    @Transactional
    public AmusementSafetyNoticeRecord createSafetyNotice(AmusementSafetyNoticeCreateRequest request) {
        return executeNoticeWrite(
                "createAmusementSafetyNotice",
                request == null ? null : request.idempotencyKey(),
                request,
                "amusement.safety_notice.create_failed",
                "amusement.safety_notice.manage",
                "new",
                () -> {
                    validateNoticeRequest(request);
                    checkNoticeScope(request);
                },
                () -> createSafetyNoticeOnce(request)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "amusement.waiver.acknowledge")
    @Transactional
    public AmusementWaiverAcknowledgementRecord acknowledgeWaiver(
            String noticeId,
            AmusementWaiverAcknowledgementRequest request
    ) {
        String id = requireText(noticeId, "notice_id");
        return executeAcknowledgementWrite(
                "acknowledgeAmusementWaiver:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                "amusement.waiver.acknowledge_failed",
                "amusement.waiver.acknowledge",
                id,
                () -> {
                    ensureNoticeExists(id);
                    validateAcknowledgementRequest(request);
                },
                () -> acknowledgeWaiverOnce(id, request)
        );
    }

    public PageResponse<AmusementIncidentRecord> listIncidents() {
        // 第十八批 DE 段第 462 条 462-R7（PGM:682「内部稽核可查看本综合体全部数据，外部审计/监管只能查看划定的范围与时间段」；第十八批裁决 71、77；
        // 第十八批裁决 97⑨⑫）：商户账号照旧只看本商户；平台管理员、最高权限看全部；其余账号（内部稽核、不挂商户的项目侧员工、外审）按
        // amusement.incident.view 可触及的综合体列出，解析不到唯一综合体的游乐项目不列，外审按发生时刻 occurred_at 筛时段。
        Optional<String> scope = authorizationService.currentMerchantIdQuietly();
        List<AmusementIncidentRecord> records = scope.isPresent()
                ? repository.findIncidentsByMerchant(scope.get())
                : readScope.rows(repository.findAllIncidents(), AmusementIncidentRecord::projectId, AmusementIncidentRecord::occurredAt,
                        "amusement.incident.view");
        auditEventService.recordSuccess(
                "amusement.incident.list",
                "amusement.incident.view",
                "amusement_incident",
                "all",
                requestId(),
                null,
                Map.of("count", records.size())
        );
        return new PageResponse<>(records, 1, 50, records.size());
    }

    @com.complex.platform.gate.GuardedAction(capability = "amusement.incident.create")
    @Transactional
    public AmusementIncidentRecord createIncident(AmusementIncidentCreateRequest request) {
        return executeIncidentWrite(
                "createAmusementIncident",
                request == null ? null : request.idempotencyKey(),
                request,
                "amusement.incident.create_failed",
                "amusement.incident.create",
                "new",
                () -> validateIncidentCreateRequest(request),
                () -> createIncidentOnce(request)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "amusement.incident.process")
    @Transactional
    public AmusementIncidentRecord addIncidentAction(String incidentId, AmusementIncidentActionRequest request) {
        String id = requireText(incidentId, "incident_id");
        return executeIncidentWrite(
                "addAmusementIncidentAction:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                "amusement.incident.action_failed",
                "amusement.incident.process",
                id,
                () -> {
                    validateIncidentActionRequest(request);
                    AmusementIncidentRecord incident = findIncident(id);
                    // 第十八批 DE 段第 462 条 462-R8（PRD §12 M724-F10 重复提交先核范围）：范围闸在幂等之前。
                    readScope.requireReachable(incident.projectId(), incident.merchantId(), "amusement.incident.process", "该事件不属于当前商户");
                    rejectClosed(incident);
                    AmusementIncidentEvacuation.validate(incident, request);
                },
                () -> addIncidentActionOnce(id, request)
        );
    }

    @com.complex.platform.gate.GuardedAction(capability = "amusement.incident.close", admissionAction = "amusement.incident_close", objectType = "amusement_incident")
    @Transactional
    public AmusementIncidentRecord closeIncident(String incidentId, AmusementIncidentCloseRequest request) {
        String id = requireText(incidentId, "incident_id");
        return executeIncidentWrite(
                "closeAmusementIncident:" + id,
                request == null ? null : request.idempotencyKey(),
                request,
                "amusement.incident.close_failed",
                "amusement.incident.close",
                id,
                () -> {
                    validateIncidentCloseRequest(request);
                    // M724-F11（治理地图第 303 行「同一次操作重复提交时，返回第一次的结果并提示已完成。」）：这里只核对事故存在，
                    // 不再核对「已关闭」——关闭成功后同一提交编号、同一正文重提要由幂等层返回第一次的结果，排在幂等层之前的
                    // 「已关闭」校验会先把它拒掉（409 INCIDENT_CLOSED）。首次执行的「已关闭」校验在幂等层之内（closeIncidentOnce）：
                    // 换新编号再关已关闭的事故照旧被拒。
                    AmusementIncidentRecord incident = findIncident(id);
                    // 第十八批 DE 段第 462 条 462-R8：范围闸在幂等之前；平台管理员、最高权限不核（见 AmusementProjectReadScope.requireReachable）。
                    readScope.requireReachable(incident.projectId(), incident.merchantId(), "amusement.incident.close", "该事件不属于当前商户");
                },
                () -> closeIncidentOnce(id, request)
        );
    }

    private AmusementSafetyNoticeRecord createSafetyNoticeOnce(AmusementSafetyNoticeCreateRequest request) {
        Instant now = Instant.now();
        AmusementSafetyNoticeRecord record = repository.saveSafetyNotice(new AmusementSafetyNoticeRecord(
                "asn_" + slug(request.idempotencyKey()),
                requireText(request.projectId(), "project_id"),
                trimToNull(request.amusementProjectId()),
                normalizeAllowed(request.noticeType(), "notice_type", NOTICE_TYPES),
                requireText(request.title(), "title"),
                requireText(request.contentVersion(), "content_version"),
                requireText(request.contentText(), "content_text"),
                normalizeAllowed(request.status(), "status", STATUSES),
                request.effectiveFrom(),
                request.effectiveTo(),
                authorizationService.currentActor().id(), // 第十八批 AG 段 255-R3（PGM:899）：取登录人，请求体所填不采信
                evidenceIds(request.evidenceAttachmentIds()),
                now,
                now,
                noticeMerchant(trimToNull(request.amusementProjectId()))
        ));
        auditEventService.recordSuccess(
                "amusement.safety_notice.create",
                "amusement.safety_notice.manage",
                "amusement_safety_notice",
                record.id(),
                requestId(),
                request.idempotencyKey(),
                Map.of("status", record.status())
        );
        return record;
    }

    private AmusementWaiverAcknowledgementRecord acknowledgeWaiverOnce(
            String noticeId,
            AmusementWaiverAcknowledgementRequest request
    ) {
        Instant now = Instant.now();
        AmusementWaiverAcknowledgementRecord record = repository.saveWaiverAcknowledgement(
                new AmusementWaiverAcknowledgementRecord(
                        "awa_" + slug(request.idempotencyKey()),
                        noticeId,
                        requireText(request.projectId(), "project_id"),
                        trimToNull(request.amusementProjectId()),
                        trimToNull(request.sessionId()),
                        requireText(request.customerId(), "customer_id"),
                        requireText(request.visitorName(), "visitor_name"),
                        requireText(request.signerName(), "signer_name"),
                        requireText(request.acknowledgementMethod(), "acknowledgement_method"),
                        requireText(request.contentVersion(), "content_version"),
                        trimToNull(request.contentHash()),
                        request.acknowledgedAt() == null ? now : request.acknowledgedAt(),
                        authorizationService.currentActor().id(), // 第十八批 AG 段 255-R3（PGM:899）：取登录人，请求体所填不采信
                        evidenceIds(request.evidenceAttachmentIds()),
                        now
                )
        );
        auditEventService.recordSuccess(
                "amusement.waiver.acknowledge",
                "amusement.waiver.acknowledge",
                "amusement_waiver_acknowledgement",
                record.id(),
                requestId(),
                request.idempotencyKey(),
                Map.of("notice_id", noticeId)
        );
        return record;
    }

    private AmusementIncidentRecord createIncidentOnce(AmusementIncidentCreateRequest request) {
        Instant now = Instant.now();
        String projectId = requireText(request.projectId(), "project_id");
        String type = incidentType(request);
        Instant occurredAt = request.occurredAt() == null ? now : request.occurredAt();
        AmusementIncidentRecord record = repository.saveIncident(new AmusementIncidentRecord(
                "ami_" + slug(request.idempotencyKey()),
                projectId,
                projectId, // 第十八批 CV 段第 444 条 444-R1：游乐项目号取 project_id（同超容事件），看板按它数未结故障；请求体 amusement_project_id 不再读取
                trimToNull(request.sessionId()),
                trimToNull(request.deviceId()),
                trimToNull(request.customerId()),
                // 第十八批裁决 97⑬（答复 13「……设备故障不再选级别」）：设备故障不分级，服务端统一记 high 只供统一异常表风险级与审计，客户端所带不采信。
                // 474-R1：游客争议不分级，记 low 只为满足非空约束、不显示。
                "accident".equals(type) ? normalizeAllowed(request.severity(), "severity", SEVERITIES) : "fault".equals(type) ? "high" : "low",
                type,
                "created",
                requireText(request.title(), "title"),
                requireText(request.description(), "description"),
                authorizationService.currentActor().id(), // 第十八批 AG 段 255-R3（PGM:899）：取登录人，请求体所填不采信
                requireText(request.reportedChannel(), "reported_channel"),
                occurredAt,
                null,
                null,
                evidenceIds(request.evidenceAttachmentIds()),
                now,
                now,
                incidentMerchant(projectId),
                Boolean.TRUE.equals(request.evacuationRequired()),
                "fault".equals(type) && evacuation != null ? evacuation.onsitePeople(projectId, occurredAt) : null,
                null,
                null
        ));
        repository.saveIncidentAction(action(
                record.id(),
                "created",
                null,
                "created",
                record.reportedByUserId(),
                defaultNote(request.operatorNote(), "created"),
                record.evidenceAttachmentIds(),
                null
        ));
        // 双写统一责任链（fail-safe，不阻塞事件创建主链；孤岛 amusement_incidents 仍权威）。474-R1：游客争议只记录，不进统一异常表（BSM:1618、1284 没列争议）。
        if (!"complaint".equals(type)) {
            reportToUnifiedRiskAlerts(record);
        }
        // 事故停运联动：high/critical 安全事故自动停运停售（项目 open→paused，CAS 幂等：仅当前为 open 才流转，
        // 已 paused/maintenance/closed 不重复动作、不报错）。消除"出事故仍照常售票/核销"的安全敞口；
        // 恢复营业经 approveAmusementIncidentReopen 主管批准恢复（第十八批裁决 97⑭，AmusementIncidentReopenService），不在此自动恢复。
        // CG-02：记原因 safety_incident（V443）——与硬超容自动停运区分开，出场人数回落的自动恢复只认 hard_capacity；
        // 项目正处硬超容自动停运时发生高危事故，原因升级为 safety_incident，回落后同样不自动恢复。
        boolean autoPaused = false;
        // 第十八批 CV 段第 444 条 444-R1（BSM:1271「……辅助设备只停用该台设备本身……」）：设备故障不按严重度整项目停运，停用范围由 AmusementDeviceStopScope 按设备分级判。
        if ("accident".equals(record.incidentType()) && ("high".equals(record.severity()) || "critical".equals(record.severity()))) {
            autoPaused = repository.autoPauseProject(record.projectId(), "safety_incident");
            if (!autoPaused) {
                repository.escalateAutoPausedReasonToSafetyIncident(record.projectId());
            }
        }
        auditEventService.recordSuccess(
                "amusement.incident.create",
                "amusement.incident.create",
                "amusement_incident",
                record.id(),
                requestId(),
                request.idempotencyKey(),
                Map.of("status", record.status(), "severity", record.severity(),
                        "project_auto_paused", autoPaused)
        );
        return record;
    }

    /**
     * 把安全事件双写到统一 risk_alerts（source_domain='amusement'，alert_type='safety_incident'）。
     *
     * <p>fail-safe：未注入服务（单测/无 SecurityContext）或上报异常都不阻塞事件创建主链——
     * 孤岛 amusement_incidents 仍是落地权威，统一表为汇聚镜像。
     * idempotencyKey 用 incidentId+":unified" 稳定唯一，重复创建不重复上报。
     */
    private void reportToUnifiedRiskAlerts(AmusementIncidentRecord incident) {
        if (riskAlertService == null) {
            return;
        }
        try {
            riskAlertService.report(new RiskAlertReportRequest(
                    incident.id() + ":unified",
                    "amusement",
                    incident.id(),
                    "safety_incident",
                    mapRiskLevel(incident.severity()),
                    "amusement safety incident: " + incident.title(),
                    incident.projectId(),
                    "incident=" + incident.id() + "; severity=" + incident.severity(),
                    List.of()));
        } catch (RuntimeException exception) {
            // 统一表上报失败不影响事件创建主链（incident 已落孤岛表 amusement_incidents）。
            auditEventService.recordFailure(
                    "amusement.risk.unified_alert_failed",
                    "amusement.incident.create",
                    "risk_alert",
                    incident.id(),
                    requestId(),
                    incident.id() + ":unified",
                    exception instanceof ApiException api ? api.code() : exception.getClass().getSimpleName());
        }
    }

    /**
     * 把游乐域 severity 映射到统一表合法 risk_level（仅 normal/suspicious/high/critical）。
     * medium → suspicious（否则统一表 VALIDATION_FAILED 被吞=丢数据）；high/critical 直透；low → normal。
     */
    private String mapRiskLevel(String severity) {
        String normalized = severity == null ? "" : severity.trim().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "medium" -> "suspicious";
            case "high" -> "high";
            case "critical" -> "critical";
            case "low", "normal" -> "normal";
            default -> "suspicious";
        };
    }

    private AmusementIncidentRecord addIncidentActionOnce(String incidentId, AmusementIncidentActionRequest request) {
        AmusementIncidentRecord existing = findIncident(incidentId);
        rejectClosed(existing);
        String targetStatus = normalizeAllowed(request.targetStatus(), "target_status", ACTION_TARGET_STATUSES);
        boolean evacuationRequired = AmusementIncidentEvacuation.requiredAfter(existing, request);
        AmusementIncidentRecord saved = repository.saveIncident(existing.transitionTo(targetStatus, evacuationRequired, Instant.now()));
        repository.saveIncidentAction(action(
                incidentId,
                existing.status().equals(targetStatus) ? "commented" : "status_changed",
                existing.status(),
                saved.status(),
                authorizationService.currentActor().id(), // 第十八批 AG 段 255-R3（PGM:899）：取登录人，请求体所填不采信
                requireText(request.operatorNote(), "operator_note"),
                evidenceIds(request.evidenceAttachmentIds()),
                request.evacuatedAt()
        ));
        auditEventService.recordSuccess(
                "amusement.incident.action",
                "amusement.incident.process",
                "amusement_incident",
                saved.id(),
                requestId(),
                request.idempotencyKey(),
                evacuationRequired == existing.evacuationRequired() ? Map.of("status", saved.status())
                        : Map.of("status", saved.status(), "evacuation_required_from", existing.evacuationRequired(),
                                "evacuation_required_to", evacuationRequired)
        );
        return findIncident(incidentId); // 退出时刻、处置经过取自刚写的处置记录，重读才有
    }

    private AmusementIncidentRecord closeIncidentOnce(String incidentId, AmusementIncidentCloseRequest request) {
        AmusementIncidentRecord existing = findIncident(incidentId);
        AccessActor closer = authorizationService.currentActor();
        boolean master = authorizationService.isMasterAuthority(closer);
        rejectClosed(existing);
        // 判-5（2026-12-01 操作员选「三处都拦：不能自己确认自己」，最高权限除外；控制席落法：做过前面一步的人不能做最后确认那一步）：
        // 登记本单或在本单做过处理动作的人（见 handledIncident，含改过登记设备的人，第十八批裁决 97⑮）不能自己结案；最高权限本人放行，平台管理员不在例外内。
        if (!master && handledIncident(closer.id(), existing, repository.findIncidentActionsByIncidentId(incidentId))) {
            throw ApiException.conflict("SINGLE_HAND_CLOSE_FORBIDDEN", "登记或处理过本单的人不能自己结案，须由其他人或最高权限关闭");
        }
        AmusementIncidentEvacuation.requireRecorded(existing);
        AmusementIncidentRecord closed = repository.saveIncident(existing.close(
                requireText(request.resolution(), "resolution"),
                Instant.now()
        ));
        repository.saveIncidentAction(action(
                incidentId,
                "closed",
                existing.status(),
                "closed",
                authorizationService.currentActor().id(), // 第十八批 AG 段 255-R3（PGM:899）：取登录人，请求体所填不采信
                defaultNote(request.operatorNote(), "closed"),
                evidenceIds(request.evidenceAttachmentIds()),
                null
        ));
        auditEventService.recordSuccess(
                "amusement.incident.close",
                "amusement.incident.close",
                "amusement_incident",
                closed.id(),
                requestId(),
                request.idempotencyKey(),
                Map.of("status", closed.status())
        );
        return closed;
    }

    /**
     * 判-5、第十八批裁决 97⑮（D1-12）：userId 是否经手过本单——登记人，或本单 created、commented、status_changed、device_changed 处置的操作人
     * （关单等主管确认类不算经手）。关单（closeIncidentOnce）、改登记设备（{@link AmusementIncidentDeviceChangeService}）与批准恢复营业
     * （{@link AmusementIncidentReopenService}，裁决 97⑭；reopen_approved 同属确认类、不算经手）共用。
     */
    static boolean handledIncident(String userId, AmusementIncidentRecord incident, List<AmusementIncidentActionRecord> actions) {
        return userId.equals(incident.reportedByUserId())
                || actions.stream().anyMatch(done -> HANDLING_ACTIONS.contains(done.actionType()) && userId.equals(done.operatorUserId()));
    }

    private AmusementIncidentRecord findIncident(String id) {
        return repository.findIncidentById(id)
                .orElseThrow(() -> ApiException.notFound("INCIDENT_NOT_FOUND", "游乐事件不存在或已被删除"));
    }

    private void ensureNoticeExists(String id) {
        AmusementSafetyNoticeRecord notice = repository.findSafetyNoticeById(id)
                .orElseThrow(() -> ApiException.notFound("SAFETY_NOTICE_NOT_FOUND", "安全告示不存在或已被删除"));
        authorizationService.currentMerchantScope().ifPresent(merchantId -> {
            if (!merchantId.equals(notice.merchantId())) {
                throw ApiException.forbidden(
                        "CROSS_MERCHANT_FORBIDDEN", "该安全告示不属于当前商户");
            }
        });
    }

    private void validateNoticeRequest(AmusementSafetyNoticeCreateRequest request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
        }
        requireText(request.idempotencyKey(), "idempotency_key");
        requireText(request.projectId(), "project_id");
        normalizeAllowed(request.noticeType(), "notice_type", NOTICE_TYPES);
        requireText(request.title(), "title");
        requireText(request.contentVersion(), "content_version");
        requireText(request.contentText(), "content_text");
        normalizeAllowed(request.status(), "status", STATUSES);
    }

    /**
     * 第 484 条（BSM:1933「……都必须知道自己属于哪个综合体、哪个项目、哪个空间、哪个商户、由谁负责」；PGM:659）：选了游乐项目的按该项目过闸；
     * 没选的是全场提示，不挂商户的员工按 project_id 那个综合体可触及，商户账号照旧。单测未注入项目仓储与营业日服务时不核。
     */
    private void checkNoticeScope(AmusementSafetyNoticeCreateRequest request) {
        String amusementProjectId = trimToNull(request.amusementProjectId());
        if (amusementRepository != null && amusementProjectId != null) {
            readScope.requireOperable(amusementRepository.findProjectById(amusementProjectId), "amusement.safety_notice.manage");
        } else if (businessDays != null && authorizationService.currentMerchantIdQuietly().isEmpty()) {
            readScope.rejectExternalWithoutMerchant();
            authorizationService.requireReachableProject(request.projectId(), "amusement.safety_notice.manage",
                    AuthorizationService.PROJECT_OUT_OF_REACH);
        }
    }

    /** 第 484 条：安全提示归所选游乐项目的商户；全场提示商户账号记本商户，平台侧留空。 */
    private String noticeMerchant(String amusementProjectId) {
        return amusementRepository == null || amusementProjectId == null ? authorizationService.currentMerchantIdQuietly().orElse(null)
                : amusementRepository.findProjectById(amusementProjectId).map(AmusementProjectRecord::merchantId).orElse(null);
    }

    private void validateAcknowledgementRequest(AmusementWaiverAcknowledgementRequest request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
        }
        requireText(request.idempotencyKey(), "idempotency_key");
        requireText(request.projectId(), "project_id");
        requireText(request.customerId(), "customer_id");
        requireText(request.visitorName(), "visitor_name");
        requireText(request.signerName(), "signer_name");
        requireText(request.acknowledgementMethod(), "acknowledgement_method");
        requireText(request.contentVersion(), "content_version");
    }

    private void validateIncidentCreateRequest(AmusementIncidentCreateRequest request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
        }
        requireText(request.idempotencyKey(), "idempotency_key");
        requireText(request.projectId(), "project_id");
        // 第十八批裁决 97⑬（答复 13「……设备故障不再选级别」）、474-R1：严重度只有事故必填。
        String type = incidentType(request);
        boolean fault = "fault".equals(type);
        if ("accident".equals(type)) {
            normalizeAllowed(request.severity(), "severity", SEVERITIES);
        }
        if (Boolean.TRUE.equals(request.evacuationRequired()) && !fault) {
            throw ApiException.badRequest("VALIDATION_FAILED", "只有设备故障登记是否需要组织退场");
        }
        requireText(request.title(), "title");
        requireText(request.description(), "description");
        requireText(request.reportedChannel(), "reported_channel");
        // 第十八批裁决 97⑫（答复 12「默认取登记当时，可改早到实际发生时刻（不能晚于登记）」）。
        if (request.occurredAt() != null && request.occurredAt().isAfter(Instant.now())) {
            throw ApiException.badRequest("VALIDATION_FAILED", "发生时刻不能晚于登记时刻");
        }
        // 第十八批 CV 段第 444 条 444-R1（BSM:1272「记录巡检、暂停、关闭、故障、超容和游客争议。」）：项目须是已登记的
        // 游乐项目且属本商户、设备故障带了设备码的须是该项目已登记的设备码（在幂等之前，同巡检 checkProjectOwnership 口径）。
        // 第十八批裁决 97⑩（答复 10「保留按设备登记，另可选「整个项目」」）：设备故障不带设备码即整个项目（库里 device_id 为空）。
        String projectId = requireText(request.projectId(), "project_id");
        if (amusementRepository == null) {
            return;
        }
        AmusementProjectRecord project = amusementRepository.findProjectById(projectId)
                .orElseThrow(() -> ApiException.notFound("PROJECT_NOT_FOUND", "游乐项目不存在或已被删除"));
        readScope.requireReachable(projectId, project.merchantId(), "amusement.incident.create", "该游乐项目不属于当前商户"); // 462-R8
        if (fault && trimToNull(request.deviceId()) != null && amusementRepository.findDeviceByCode(projectId, request.deviceId().trim()).isEmpty()) {
            throw ApiException.notFound("DEVICE_NOT_FOUND", "该游乐项目没有这台设备");
        }
    }

    /** 444-R1：事件类型——不传即事故（accident，现行默认），只收 INCIDENT_TYPES。 */
    private String incidentType(AmusementIncidentCreateRequest request) {
        return trimToNull(request.incidentType()) == null ? "accident" : normalizeAllowed(request.incidentType(), "incident_type", INCIDENT_TYPES);
    }

    /** 444-R1：事件归属取项目所属商户（平台账号代报商户的项目，该商户也看得到）；单测未注入项目仓储时照旧取登录人的商户范围。 */
    private String incidentMerchant(String projectId) {
        return amusementRepository == null ? authorizationService.currentMerchantScope().orElse(null)
                : amusementRepository.findProjectById(projectId).map(AmusementProjectRecord::merchantId).orElse(null);
    }

    private void validateIncidentActionRequest(AmusementIncidentActionRequest request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
        }
        requireText(request.idempotencyKey(), "idempotency_key");
        requireText(request.operatorNote(), "operator_note");
        normalizeAllowed(request.targetStatus(), "target_status", ACTION_TARGET_STATUSES);
    }

    private void validateIncidentCloseRequest(AmusementIncidentCloseRequest request) {
        if (request == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请求内容不能为空");
        }
        requireText(request.idempotencyKey(), "idempotency_key");
        requireText(request.resolution(), "resolution");
    }

    private AmusementIncidentActionRecord action(
            String incidentId,
            String actionType,
            String fromStatus,
            String toStatus,
            String operatorUserId,
            String operatorNote,
            List<String> evidenceAttachmentIds,
            Instant evacuatedAt
    ) {
        return new AmusementIncidentActionRecord(
                UUID.randomUUID().toString(),
                incidentId,
                actionType,
                fromStatus,
                toStatus,
                operatorUserId,
                operatorNote,
                evidenceAttachmentIds,
                Instant.now(),
                null,
                null,
                evacuatedAt
        );
    }

    private AmusementSafetyNoticeRecord executeNoticeWrite(
            String operationId,
            String idempotencyKey,
            Object request,
            String failureEvent,
            String permissionCode,
            String businessId,
            Runnable preValidation,
            Supplier<AmusementSafetyNoticeRecord> action
    ) {
        try {
            preValidation.run();
            return idempotencyService.execute(
                    operationId,
                    idempotencyKey,
                    request,
                    action,
                    AmusementSafetyNoticeRecord.class
            );
        } catch (RuntimeException exception) {
            recordFailure(failureEvent, permissionCode, "amusement_safety_notice", businessId, idempotencyKey, exception);
            throw exception;
        }
    }

    private AmusementWaiverAcknowledgementRecord executeAcknowledgementWrite(
            String operationId,
            String idempotencyKey,
            Object request,
            String failureEvent,
            String permissionCode,
            String businessId,
            Runnable preValidation,
            Supplier<AmusementWaiverAcknowledgementRecord> action
    ) {
        try {
            preValidation.run();
            return idempotencyService.execute(
                    operationId,
                    idempotencyKey,
                    request,
                    action,
                    AmusementWaiverAcknowledgementRecord.class
            );
        } catch (RuntimeException exception) {
            recordFailure(failureEvent, permissionCode, "amusement_waiver_acknowledgement", businessId, idempotencyKey, exception);
            throw exception;
        }
    }

    private AmusementIncidentRecord executeIncidentWrite(
            String operationId,
            String idempotencyKey,
            Object request,
            String failureEvent,
            String permissionCode,
            String businessId,
            Runnable preValidation,
            Supplier<AmusementIncidentRecord> action
    ) {
        try {
            preValidation.run();
            return idempotencyService.execute(operationId, idempotencyKey, request, action, AmusementIncidentRecord.class);
        } catch (RuntimeException exception) {
            recordFailure(failureEvent, permissionCode, "amusement_incident", businessId, idempotencyKey, exception);
            throw exception;
        }
    }

    private void recordFailure(
            String failureEvent,
            String permissionCode,
            String businessType,
            String businessId,
            String idempotencyKey,
            RuntimeException exception
    ) {
        auditEventService.recordFailure(
                failureEvent,
                permissionCode,
                businessType,
                businessId,
                requestId(),
                idempotencyKey,
                errorCode(exception)
        );
    }

    private void rejectClosed(AmusementIncidentRecord incident) {
        if (TERMINAL_STATUSES.contains(incident.status())) {
            throw ApiException.conflict("INCIDENT_CLOSED", "已关闭或已取消的事件不能再变更");
        }
    }

    private String normalizeAllowed(String value, String field, Set<String> allowed) {
        String normalized = requireText(value, field).toLowerCase(Locale.ROOT);
        if (!allowed.contains(normalized)) {
            throw ApiException.badRequest("VALIDATION_FAILED", field + " is invalid");
        }
        return normalized;
    }

    private String defaultNote(String value, String fallback) {
        String trimmed = trimToNull(value);
        return trimmed == null ? fallback : trimmed;
    }

    private List<String> evidenceIds(List<String> values) {
        if (values == null || values.isEmpty()) {
            return List.of();
        }
        LinkedHashSet<String> cleaned = new LinkedHashSet<>();
        for (String value : values) {
            String trimmed = trimToNull(value);
            if (trimmed != null) {
                cleaned.add(trimmed);
            }
        }
        return List.copyOf(cleaned);
    }

    private String slug(String value) {
        String source = requireText(value, "idempotency_key");
        UUID uuid = UUID.nameUUIDFromBytes(source.getBytes(StandardCharsets.UTF_8));
        return HexFormat.of().formatHex(asBytes(uuid)).substring(0, 24);
    }

    private byte[] asBytes(UUID uuid) {
        byte[] bytes = new byte[16];
        long most = uuid.getMostSignificantBits();
        long least = uuid.getLeastSignificantBits();
        for (int index = 0; index < 8; index++) {
            bytes[index] = (byte) (most >>> (8 * (7 - index)));
            bytes[index + 8] = (byte) (least >>> (8 * (7 - index)));
        }
        return bytes;
    }

    private String requestId() {
        return UUID.randomUUID().toString();
    }

    private String errorCode(RuntimeException exception) {
        return exception instanceof ApiException apiException ? apiException.code() : "INTERNAL_ERROR";
    }
}
