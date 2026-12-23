package com.complex.platform.ticketing;

// 文件版本：V0.18

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.amusement.AmusementEntryRequest;
import com.complex.platform.amusement.AmusementService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotentReplayContext;
import com.complex.platform.terminal.MdmService;
import com.complex.platform.ticketing.dto.VerificationRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Set;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import static com.complex.platform.common.Strings.trimToNull;
import static com.complex.platform.common.Strings.requireText;

@Service
public class TicketVerificationService {

    // R5 T15：赠饮权益类型——核销成功后触发 ticket.gift_verified，由 bar 域生成 0 元单并扣库存。
    private static final String GIFT_DRINK_ENTITLEMENT_TYPE = "gift_drink";

    // 阶段1：游乐类权益前缀（与 amusement 域 AMUSEMENT_ENTITLEMENT_TYPE_PREFIX 同口径；
    // entitlement_type 以 "amusement" 开头视为游乐类，分流进游乐正路）。
    private static final String AMUSEMENT_ENTITLEMENT_TYPE_PREFIX = "amusement";

    // #172(2026-07-19 拍板)：动态码刷新间隔改为全场统一配置（ticket_qr_refresh_config），发凭证时读它决定刷新窗口，
    // 不再按票种各配（DEFAULT/票种级取值已下线）；缺行时仓库读回退 15。

    // 跨模块闭环②a：核销高风险动作类型（MDM 门控 actionType）。
    private static final String VERIFY_ACTION_TYPE = "ticket.verify";

    private final TicketingRepository repository;
    private final ApplicationEventPublisher eventPublisher;
    // 跨模块闭环②a：MDM 高风险门控（terminal 模块 public 服务）。依赖方向 ticketing→terminal 无环
    // （terminal 不引用 ticketing；finance 已先有 terminal 引用为证）。可为 null=门控未接（旧构造/兼容路径）。
    private final MdmService mdmService;
    // P0 越权修复：员工侧凭证刷新/核销冲正需按调用者商户范围校验权益归属。可为 null=旧构造/兼容路径（不强制，
    // 仅在 Spring 主构造注入后生效；平台管理员 scope 为空=放行，商户用户必须匹配权益 merchant_id）。
    private final AuthorizationService authorizationService;
    // P0-3/X-01 门票二维码 HMAC 签名器：签发时对凭证关键字段签名、核销时校验。可为 null=旧构造/兼容测试
    // （不签名不校验，沿用 signature_value/signature_valid 占位 NULL 语义）；生产由 Spring 注入 @Component 后一律签名+校验。
    private final TicketCredentialSigner credentialSigner;
    // 阶段1（2026-07-05 用户拍板）游乐核销分流：检出游乐类权益 → 直调 AmusementService 走游乐正路
    // （定位项目/当前场次 + 三维容量原子扣减 + 写 amusement_verifications，并在同事务内消费本权益）。
    // 原为单实现、单消费者的分流端口，2026-08-02 收编为 @Lazy 直注，语义不变。
    // 生产由 Spring 注入；游乐必须定位实际项目，无服务或无项目时明确拒绝。
    // @Lazy 破除潜在初始化环（ticketing→amusement→TicketingAmusementEntitlementGateway→TicketingRepository 本无环，
    // @Lazy 仅为稳妥）。
    private final AmusementService amusementService;
    @org.springframework.beans.factory.annotation.Autowired
    TicketAmusementAdmissionService amusementAdmissions;
    // S5：赠送权益内部结算价的唯一解析口径（预扣与兑付同源）。由 repository 直接构造——它无状态、无外部依赖，
    // 各兼容构造点无须逐个补参，且永不为 null（免掉一层空判分支）。
    private final InternalSettlementPriceResolver priceResolver;
    // CG-08b（ENUM「全园故障与补偿通票」）：补偿补发权益核销成功 → 履约锁定到补偿记录（用一次即用尽）。
    // 字段注入免改构造点；旧构造/未注入的单测为 null（不回写）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    CompensationFulfillmentPort compensationFulfillmentPort;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    ParkWideFaultSalesGate parkWideFaultSalesGate;

    // TK-06 一人多次票首次核销留脸、后续按留存人脸核对同一使用人。字段注入免改构造点；旧构造/未注入的单测为 null（不涉及人脸）。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    TicketFacePhotoService facePhotoService;

    // 第十八批 P 段 134-R1：在线规则拒绝的 rejected 核销记录在业务事务结束后另起事务写（同 AmusementService 硬超容留痕）。
    // 字段注入免改构造点；内存仓单测（无 Spring）为 null 则就地写。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    PlatformTransactionManager transactionManager;

    // 第十八批 Q 段 148-R1（BSM:780「「当天」「每天」一律按营业日计算……酒吧仍按每家酒吧配置」）：核赠饮前按这家酒吧的营业日判已核入场。
    // 字段注入免改构造点；内存仓单测（无 Spring）取出厂起点。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.common.BusinessDayResolver businessDays = new com.complex.platform.common.BusinessDayResolver();

    // 第十八批 AH 段 238-R1：核销与预检取「现在」的时钟（字段注入免改构造点；用例换固定时钟验跨零点同场次，生产恒系统时钟）。
    java.time.Clock clock = java.time.Clock.systemUTC();

    // 第十八批 AH 段 218-R1：检票成功后按人份数一晚、连续两日出入次数，达阈值写高频出入场预警（同一事务、不阻断入场）。
    // 字段注入免改构造点；内存仓单测（无 Spring）为 null 不预警。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    TicketFrequentEntryAlertService frequentEntryAlerts;

    // 第十八批 CF 段第 409 条 409-R3：游乐入场放行后是否已达运营容量，随核销结果带回现场提示。字段注入免改构造点；未注入（内存单测）为空。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    com.complex.platform.amusement.AmusementOperatingCapacityNotice operatingCapacityNotice;

    // 第十八批 DA 段第 435 条（第十八批裁决 99②）：模板指定了游乐项目的游乐权益，核销商户闸按该项目现所属商户判。字段注入免改构造点；
    // 未注入（内存单测）照旧比权益上的提供方。
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    AmusementTemplateProjectGuard amusementTemplateProjects;

    // CG-05 核销记录状态闭集（ENUM「核销记录状态」：成功、拒绝（规则不允许）、失败（设备或网络原因）、已冲正、异常）。
    // 落记录的非成功结果按 result_reason 归类：规则不允许 → rejected；设备 / 网络 / 凭证技术原因 → failed。
    // 第十八批 P 段 134-R1（CG 裁决第 46 项）：在线规则拒绝由 createVerification 落 rejected；第十八批 Q 段 145-R1（ENUM:43）：在线抛错的
    // 技术失败同样由 createVerification 落 failed（设备未登记除外）；未归类的按 CG 裁决第 48 项不落核销记录。
    // 「异常」（anomaly）只由主管核实前的异常复核提起写入（TK-14，见 raiseVerificationAnomaly），核销链不写。manual_overridden 历史保留、不再写入。
    static final String STATUS_SUCCESS = "success";
    static final String STATUS_REJECTED = "rejected";
    static final String STATUS_FAILED = "failed";
    static final String STATUS_ANOMALY = "anomaly";
    /** 规则不允许（票不可用、次数用尽、场次/时段不符、归属不符、项目/场次状态、安全阻断等业务规则）→ rejected。 */
    static final Set<String> RULE_REJECTION_CODES = Set.of(
            "ENTITLEMENT_NOT_ACTIVE", "ENTITLEMENT_NOT_YET_VALID", "ENTITLEMENT_EXPIRED", "ENTITLEMENT_USED_UP", "ENTITLEMENT_USED",
            "TICKET_INSTANCE_REFUND_IN_PROGRESS", "MULTI_PERSON_CROSS_SESSION_FORBIDDEN",
            "ENTITLEMENT_PROVIDER_MISMATCH", "ENTITLEMENT_NOT_AMUSEMENT", "ENTITLEMENT_NOT_FOR_PROJECT",
            "AMUSEMENT_PROJECT_UNRESOLVED", "AMUSEMENT_BUSINESS_DAY_REQUIRED",
            "PARK_WIDE_FAULT_VERIFICATION_SUSPENDED", "PROJECT_NOT_OPEN", "SAFETY_BLOCKED", "SESSION_NOT_OPEN", "SESSION_CAPACITY_EXHAUSTED", "SESSION_PROJECT_MISMATCH",
            // 134-R1：场馆不在营业场次、已在上一场次入场（ENUM:46 场次结束时未核销的权益即行终结）、当前没有开放中的游乐场次。
            "VENUE_NOT_IN_SESSION", "ENTRY_PASS_PAST_SESSION_VOID", "AMUSEMENT_NO_OPEN_SESSION",
            // TK-06 一人多次票留脸 / 核对同一使用人。
            "MULTI_USE_FACE_CONSENT_REQUIRED", "MULTI_USE_FACE_CAPTURE_REQUIRED", "MULTI_USE_HOLDER_MISMATCH",
            // 148-R1（ENUM:55「未先核入场即核酒水一律拒绝」）：未先核这家酒吧的入场即核酒水（赠饮）。
            "BAR_ENTRY_NOT_VERIFIED",
            // 第十八批 S 段 165-R1（BSM:800「后续场次的附带权益也不得提前到当前场次使用」）：本场这家酒吧的赠饮已按单次份用完。
            "GIFT_DRINK_SESSION_SHARE_USED_UP",
            // 第十八批 X 段 197-R1（BSM:800）：票内餐饮、零售券本场未检票、本场一份已用完。
            "ENTITLEMENT_SESSION_NOT_CHECKED_IN", "ENTITLEMENT_SESSION_SHARE_USED_UP");
    /** 设备、网络、凭证技术原因（签名无效、窗口过期、凭证不存在/已用、设备未登记/未纳管、归属无法解析）→ failed；在线抛错的同样由 createVerification 落 failed（设备未登记除外，145-R1）。 */
    static final Set<String> TECHNICAL_FAILURE_CODES = Set.of(
            "CREDENTIAL_NOT_FOUND", "CREDENTIAL_EXPIRED", "ENTITLEMENT_NOT_FOUND", "DEVICE_NOT_REGISTERED", "DEVICE_NOT_MANAGED",
            "DEVICE_BLOCKED", "DEVICE_NOT_FOUND", "VERIFY_DEVICE_MERCHANT_UNRESOLVED", "ENTITLEMENT_PROVIDER_UNRESOLVED",
            "PROJECT_NOT_FOUND", "TICKET_NOT_FOUND");

    /** 错误码 → 记录状态；未归类（如越权、参数错误）返回 null，按 CG 裁决第 48 项不落核销记录、维持原异常。 */
    static String outcomeStatusForCode(String code) {
        if (code == null) {
            return null;
        }
        if (RULE_REJECTION_CODES.contains(code)) {
            return STATUS_REJECTED;
        }
        if (TECHNICAL_FAILURE_CODES.contains(code)) {
            return STATUS_FAILED;
        }
        return null;
    }

    @org.springframework.beans.factory.annotation.Autowired
    public TicketVerificationService(
            TicketingRepository repository,
            ApplicationEventPublisher eventPublisher,
            MdmService mdmService,
            AuthorizationService authorizationService,
            TicketCredentialSigner credentialSigner,
            @org.springframework.context.annotation.Lazy AmusementService amusementService) {
        this.priceResolver = new InternalSettlementPriceResolver(repository);
        this.repository = repository;
        this.eventPublisher = eventPublisher;
        this.mdmService = mdmService;
        this.authorizationService = authorizationService;
        this.credentialSigner = credentialSigner;
        this.amusementService = amusementService;
    }

    /**
     * P0 越权修复统一范式：取出记录后按调用者商户范围校验归属。
     * 平台管理员 scope 为空 → 放行（可见全部）；商户用户 → 必须等于记录 merchant_id，否则 CROSS_MERCHANT_FORBIDDEN。
     * authorizationService 为 null（旧构造/兼容测试）时不强制。
     */
    private void enforceMerchantScope(String merchantId) {
        if (authorizationService == null) {
            return;
        }
        authorizationService.currentMerchantScope().ifPresent(scope -> {
            if (!scope.equals(merchantId)) {
                throw ApiException.forbidden(
                        "CROSS_MERCHANT_FORBIDDEN", "无权操作其他商户的权益");
            }
        });
    }

    /**
     * 健壮性修复：核销落库前校验 device_id 已注册（terminal_devices.id）。未注册设备写 ticket_verifications
     * 会违反 FK fk_ticket_verifications_device 使事务中止，连带失败留痕(audit)也在已中止事务里级联失败，
     * 返回脏 500 掩盖原始业务错。此处先抛干净业务错 DEVICE_NOT_REGISTERED(400)，避免 FK 违反污染事务。
     */
    private void requireRegisteredDevice(VerificationRequest request) {
        String deviceId = requireText(request == null ? null : request.deviceId(), "device_id");
        if (!repository.terminalDeviceExists(deviceId)) {
            throw ApiException.badRequest(
                    "DEVICE_NOT_REGISTERED", "设备未登记：" + deviceId);
        }
    }

    TicketCredentialResponse refreshCredential(String ticketId, String customerId) {
        IssuedEntitlementRecord entitlement = repository.findIssuedEntitlementById(requireText(ticketId, "ticket_id"))
                .orElseThrow(() -> ApiException.notFound("ENTITLEMENT_NOT_FOUND", "权益不存在或已被删除"));
        if (customerId != null) {
            // AUD-077 取码授权按"当前持有人"(slot holder),非订单归属:转出后原持票人取码 403、受赠人可取。
            // 无 slot holder(存量/直发未分组)回退订单归属校验;新发放 holder 初始=购票人,故未转赠票行为不变。
            // 复核修正(AUD-012):共享锁读持有人,取码(读 holder→插新凭证)与 claim(改 holder+撤销凭证)串行化,
            // 否则 claim 的撤销可能扫不到并发在飞的新凭证=转出后原持有人留下一个有效动态码。
            String holder = entitlement.parentTicketId() == null ? null
                    : repository.findSlotHolderForShare(entitlement.parentTicketId(), entitlement.slotIndex())
                            .map(TicketSlotHolderRecord::holderCustomerId).orElse(null);
            if (holder != null) {
                if (!customerId.equals(holder)) {
                    throw ApiException.forbidden("CUSTOMER_ORDER_FORBIDDEN", "该票不属于当前客人");
                }
            } else {
                TicketOrderRecord order = repository.findTicketOrderById(entitlement.orderId())
                        .orElseThrow(() -> ApiException.notFound("TICKET_ORDER_NOT_FOUND", "票务订单不存在或已被删除"));
                if (!customerId.equals(order.customerId())) {
                    throw ApiException.forbidden("CUSTOMER_ORDER_FORBIDDEN", "该票不属于当前客人");
                }
            }
        } else {
            // P0 越权修复：员工侧（customerId==null）此前完全跳过归属校验，可对任意权益 id 签发动态核销凭证（跨租户 IDOR）。
            // 改为按调用者商户范围校验权益归属。
            enforceMerchantScope(entitlement.merchantId());
        }
        // 第 891 条：签名取毫秒、入库按微秒四舍五入，先截到毫秒，两边才一定对得上。
        Instant now = Instant.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        String token = "cred_" + UUID.randomUUID().toString().replace("-", "");
        String nonce = UUID.randomUUID().toString().replace("-", "");
        // #172(2026-07-19 拍板)：刷新窗口读全场统一配置（ticket_qr_refresh_config），不再按票种各配一套；
        // 取值以 5 秒为单位、最长 60 秒、默认 15 秒。window_started_at=now，
        // 截图离线展示的旧 token 超过本窗口即过期被拒。
        int refreshIntervalSeconds = repository.findQrRefreshIntervalSeconds();
        Instant expiresAt = now.plusSeconds(refreshIntervalSeconds);
        // P0-3/X-01 二维码防伪签名：对凭证关键字段（token/权益/nonce/窗口锚点/有效期）计算 HMAC-SHA256，
        // 写入 signature_value/signature_version。signer 未注入的兼容测试路径下为 null（沿用占位 NULL 语义）。
        String signatureValue = credentialSigner == null
                ? null
                : credentialSigner.sign(credentialSigner.canonical(token, entitlement.id(), nonce, now, expiresAt));
        String signatureVersion = credentialSigner == null ? null : credentialSigner.version();
        TicketCredentialRecord saved = repository.saveTicketCredential(new TicketCredentialRecord(
                "credential_" + UUID.randomUUID().toString().replace("-", ""),
                entitlement.id(),
                entitlement.orderId(),
                token,
                nonce,
                hash(token),
                "dynamic_qr",
                now,
                expiresAt,
                "active",
                1,
                now,
                now,
                refreshIntervalSeconds,
                now,
                signatureValue,
                signatureVersion
        ));
        eventPublisher.publishEvent(new TicketRewardFacts.CredentialPresented(saved.id(), customerId));
        return toCredentialResponse(saved);
    }

    VerificationPreviewResponse previewVerification(VerificationRequest request) {
        IssuedEntitlementRecord entitlement = entitlementByCredential(request);
        if(isAmusementEntitlement(entitlement)) {
            requireAmusementActorMerchantScope(entitlement);
            if(amusementService==null)
                throw ApiException.conflict("AMUSEMENT_PROJECT_UNRESOLVED","游乐项目无法定位");
            Instant at=Instant.now();
            var window=amusementService.requireEntryWindow(request.pointId(),request.deviceId(),at);
            boolean allowed=amusementAdmissions.preview(entitlement.id(),window,at);
            return new VerificationPreviewResponse(allowed,allowed?"ok":"not_allowed",
                    TicketEntitlementMapper.toOfflineEntitlementResponse(entitlement), null);
        }
        // P0-2 越权修复：预览同样会泄露他商户权益明细（剩余次数/人数/有效期），按调用者商户范围校验归属（平台 scope 放行）。
        enforceMerchantScope(entitlement.merchantId());
        Instant now = Instant.now(clock);
        // 第十八批 AH 段 239-R1（ENUM:46）：有效期只决定能否开启新场次，本场已检票的票本场内不受票面有效期截断。
        boolean withinValidity = (entitlement.validFrom() == null || !now.isBefore(entitlement.validFrom()))
                && !expiredForNewSession(entitlement, now);
        // 第十八批 X 段 196-R1：同场次再入场放行不扣次，预检同样放行、不要求留脸或比对（§G-1 同场次重复进出不校验同一性）。
        boolean reentry = sessionReentry(entitlement, now);
        boolean allowed = (entitlement.remainingTimes() > 0 || reentry)
                && "active".equals(entitlement.status())
                && withinValidity;
        return new VerificationPreviewResponse(
                allowed,
                allowed ? "ok" : "not_allowed",
                TicketEntitlementMapper.toOfflineEntitlementResponse(entitlement),
                // TK-06：告诉检票终端本次入场要不要留脸（capture）或比对（match）；供应商不可用时为空。
                allowed && !reentry && facePhotoService != null ? facePhotoService.faceBinding(entitlement) : null
        );
    }

    VerificationResponse createVerification(VerificationRequest request) {
        VerificationResponse response;
        try {
            response = verifyEntitlement(request, "android_terminal_online", null);
        } catch (ApiException error) {
            // 134-R1（CG 裁决第 46 项「正常在线核销的业务规则拒绝也记录为rejected并留痕」）：响应、状态码、错误码不变，
            // 请求事务照旧整体回滚（不扣次、单次授权不扣），另落一条 rejected 核销记录；145-R1（ENUM:43）：技术失败同样另落 failed。
            recordRuleRejection(request, error);
            throw error;
        }
        if (frequentEntryAlerts != null && STATUS_SUCCESS.equals(response.status())) {
            frequentEntryAlerts.afterEntry(response.id());
        }
        if ("failed".equals(response.status())) {
            // M723-F08（第 656 行「操作被拒绝或失败的不算用掉」）：在线核销以正常返回报告失败（过刷新窗口、签名失配，
            // verifyEntitlement 里落 failed 核销记录的两支），本次请求记为业务失败，请求事务切面据此撤回这次请求新用掉的
            // 单次核销授权（失败核销记录照常提交，响应形状不变）。
            IdempotentReplayContext.markBusinessFailed();
        }
        return response;
    }

    /**
     * 134-R1：规则拒绝（outcomeStatusForCode 为 rejected）落一条 rejected 核销记录；145-R1（ENUM:43「明确的设备或网络失败仍记「失败」」）：
     * 在线抛错的技术失败（outcomeStatusForCode 为 failed）同样落一条 failed 核销记录，设备未登记除外（设备不在 terminal_devices，
     * 写入必违反设备外键）；查不到权益的不落；未归类的鉴权/越权/校验错误（CG 裁决第 48 项）与配置缺失不落。
     * 不扣次、不落结算价，不发积分、结算、赠饮事件。
     * 记录在拒绝当下组好，等业务事务结束放开权益行锁后另起事务写：游乐分流对该权益行持 FOR UPDATE，当场另起事务插入时
     * 外键要对同一行取 KEY SHARE 锁，会与外层互等。写法同 AmusementService 硬超容留痕。
     */
    private void recordRuleRejection(VerificationRequest request, ApiException error) {
        String status = outcomeStatusForCode(error.code());
        if (status == null || "DEVICE_NOT_REGISTERED".equals(error.code())) {
            return;
        }
        IssuedEntitlementRecord entitlement = requestEntitlement(request).orElse(null);
        if (entitlement == null) {
            return;
        }
        // 第十八批 DA 段第 435 条（推出项 §6 第 1 题「按核销当时的商户」）：游乐权益被拒或失败另落的记录与 recordAmusementAdmission 同一取值——
        // 模板指定了游乐项目的记该项目现所属商户，取不到回退权益上出票时定格的提供方；非游乐权益照旧。
        String owner = isAmusementEntitlement(entitlement) && amusementTemplateProjects != null
                ? amusementTemplateProjects.currentProjectMerchantOfTemplate(entitlement.entitlementTemplateId()) : null;
        String payload = request.credentialPayload();
        VerificationRecord outcome = new VerificationRecord(
                "ver_" + UUID.randomUUID().toString().replace("-", ""),
                "V" + System.currentTimeMillis() + UUID.randomUUID().toString().substring(0, 4).toUpperCase(Locale.ROOT),
                entitlement.id(),
                entitlement.entitlementCode(),
                request.credentialType(),
                // 同 verificationPayload 口径：动态码只存散列，权益码存原文。
                payload.startsWith("cred_") ? "sha256:" + hash(payload) : payload,
                request.deviceId(),
                request.pointId(),
                status,
                error.code().toLowerCase(Locale.ROOT),
                "android_terminal_online",
                null,
                Instant.now(),
                null,
                null,
                owner != null ? owner : entitlement.merchantId(),
                null,
                null,
                entitlement.numPeople(),
                null,
                null,
                null,
                null);
        if (transactionManager == null) {
            repository.saveVerification(outcome);
            return;
        }
        TransactionTemplate durable = new TransactionTemplate(transactionManager);
        durable.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        Runnable persist = () -> durable.executeWithoutResult(tx -> repository.saveVerification(outcome));
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCompletion(int status) { persist.run(); }
            });
        } else {
            persist.run();
        }
    }

    /**
     * R5 T5 核销冲正：对 status=success 的核销记录做冲正——回滚 issued_entitlements.used_times、
     * 原记录置 reversed/reversed_by/reversed_at、新建一条 status=reversed 的核销记录 reverses_verification_id=原id。
     * 不存在/非 success/已冲正 → 拒绝（幂等/重复冲正拒绝）。reason 必填、权限 ticket.verify.reverse、幂等键在端点层。
     */
    VerificationResponse reverseVerification(String verificationId, String reason, String reversedBy) {
        String id = requireText(verificationId, "verification_id");
        String reverseReason = requireText(reason, "reason");
        VerificationRecord original = repository.findVerificationById(id)
                .orElseThrow(() -> ApiException.notFound("VERIFICATION_NOT_FOUND", "核销记录不存在或已被删除"));
        // P0 越权修复：此前冲正全程不比对核销记录归属，可冲正他商户核销并回补其赠饮库存（跨租户 IDOR）。
        if ("amusement_online".equals(original.sourceType())) {
            amusementAdmissions.lockForReversal(original);
        } else {
            enforceMerchantScope(original.merchantId());
        }
        if (!"success".equals(original.status())) {
            throw ApiException.conflict("VERIFICATION_NOT_REVERSIBLE", "只有核销成功的记录才能冲正");
        }
        if (original.reversedAt() != null) {
            throw ApiException.conflict("VERIFICATION_ALREADY_REVERSED", "该核销记录已冲正，请勿重复操作");
        }
        // TK-14（ENUM「异常状态的统一出口」）：异常待主管处置期间不走普通冲正，须由主管选「作废并冲正」出口。
        if (repository.openVerificationAnomalyExists(original.id())) {
            throw ApiException.conflict("VERIFICATION_ANOMALY_OPEN", "该核销记录有待主管处置的异常复核，请先处置异常");
        }
        Instant now = Instant.now();
        // F-TXN-04 并发双花修复：先以"原 success 记录 → reversed"的状态 CAS 作为并发唯一闸（markVerificationReversed
        // 仅当 status='success' 且 reversed_at IS NULL 才翻转并返回 1）。并发两路冲正只一路得 1（胜出），另一路得 0 →
        // 抛 ALREADY_REVERSED 立即返回、且【尚未】回滚 used_times，杜绝同一核销被回滚两次（多次票权益虚增）。
        // 必须置于 atomicReverseEntitlement 之前：此前先回滚再翻转，存在并发双方都已回滚 used_times 才到状态翻转的窗口。
        int reversedRows = repository.markVerificationReversed(original.id(), reversedBy, now);
        if (reversedRows == 0) {
            throw ApiException.conflict("VERIFICATION_ALREADY_REVERSED", "该核销记录已冲正，请勿重复操作");
        }
        // 闸已得手（本路独占该核销的冲正权）→ 回滚权益核销次数（used_times-1，曾用满恢复 active）。
        // 原记录此前核销失败则无可回滚 → 拒绝（事务回滚，状态翻转一并撤销）。
        if (!passThrough(original)) {
            repository.atomicReverseEntitlement(original.entitlementId(), now)
                    .orElseThrow(() -> ApiException.conflict("ENTITLEMENT_REVERSE_FAILED", "该权益没有已使用次数可冲正"));
            if ("amusement_online".equals(original.sourceType()))
                amusementAdmissions.reverseFirstActivation(original,now);
        }
        // 新建一条 status=reversed 的核销记录，reverses_verification_id 指向原记录，可追溯。
        VerificationRecord reversal = repository.saveVerification(new VerificationRecord(
                "ver_" + UUID.randomUUID().toString().replace("-", ""),
                "V" + System.currentTimeMillis() + UUID.randomUUID().toString().substring(0, 4).toUpperCase(Locale.ROOT),
                original.entitlementId(),
                original.entitlementCode(),
                original.credentialType(),
                original.credentialPayload(),
                original.deviceId(),
                original.pointId(),
                "reversed",
                reverseReason,
                "amusement_online".equals(original.sourceType()) ? "amusement_online_reversal" : "verification_reverse",
                null,
                now,
                original.nonce(),
                original.staffId(),
                original.merchantId(),
                null,
                null,
                original.verifiedPeople(),
                original.id(),
                reversedBy,
                now,
                // 冲正核销记录不落结算价（冲正对账走原 success 记录的 settlement_price 反向）。
                null
        ));
        // R5 T15 赠饮库存回补联动：若原核销系赠饮权益，发 bar.gift_reversed → bar 域将赠饮单置 reversed 并回补已扣库存。
        // 以原核销 verification_id 关联 bar_gift_redemptions（唯一键），未触发过赠饮兑换则消费者幂等跳过。
        IssuedEntitlementRecord reversedEntitlement = repository.findIssuedEntitlementById(original.entitlementId()).orElse(null);
        boolean giftDrink = reversedEntitlement != null
                && GIFT_DRINK_ENTITLEMENT_TYPE.equals(reversedEntitlement.entitlementType());
        if (giftDrink) {
            // S5：把原核销当时固化的内部结算价带下去，冲正按「当时那个价」逐分对冲，
            // 不再回头重查目录（业务 HTML §内部结算价目录「已发生的不可改」）。
            eventPublisher.publishEvent(new GiftReversedEvent(original.id(), original.settlementPriceCent()));
        }
        // 发 VerificationReversedEvent，作为 ticketing 域"核销已冲正"权威信号。现有消费者（同步、同事务）：
        //   - customer 域 LoyaltyPointsConsumer（F-TXN-03 裁决#3）：全额冲减该订单已 confirmed 积分（与"核销→confirm"对称，
        //     冲正专用幂等键 (ticket_verification_reversal, verificationId)，不与退款 deduct 冲突）；
        //   - finance 域 VerificationReversedConsumer（P1#19）：落"冲正已通知"审计留痕（无独立财务冲销对象，仅留痕）。
        // 消费者均按各自 source_doc 幂等；下游异常将随同事务回滚本次冲正（与既有 confirm 链同语义）。
        if (!passThrough(original)) {
        // FS-012-R5：补偿补发权益的核销被冲正 → 对冲该次补偿履约已形成的承担方补偿应付。
        if (reversedEntitlement != null && reversedEntitlement.compensationItemId() != null && compensationFulfillmentPort != null) {
            compensationFulfillmentPort.reverseFulfillment(original.id(), now);
        }
        eventPublisher.publishEvent(new VerificationReversedEvent(
                original.id(),
                reversal.id(),
                original.entitlementId(),
                reversedEntitlement == null ? null : reversedEntitlement.orderId(),
                original.merchantId(),
                original.verifiedPeople()
        ));
        eventPublisher.publishEvent(new TicketRewardFacts.Reversed(original.id()));
        }
        return new VerificationResponse(reversal.id(), reversal.verificationNo(), reversal.status(), reversal.resultReason());
    }

    /**
     * TK-14 提起异常复核（ENUM「核销记录状态」：平台已记成功并扣次，但现场未放行或实际权益交付有争议、需主管核实时进入异常复核，
     * 保留原成功记录与扣次事实；普通拒绝、失败不得改为异常）：只对成功核销提起，新增一条 status=anomaly 的记录指向原记录，
     * 复制原权益、设备、点位、商户与人数；不改次数，不发积分、结算、退款事件。提起人记在 staff_id。
     */
    VerificationRecord raiseVerificationAnomaly(String verificationId, String reason, String raisedBy) {
        String anomalyReason = requireText(reason, "reason");
        VerificationRecord original = repository.findVerificationById(requireText(verificationId, "verification_id"))
                .orElseThrow(() -> ApiException.notFound("VERIFICATION_NOT_FOUND", "核销记录不存在或已被删除"));
        enforceMerchantScope(original.merchantId());
        if (!STATUS_SUCCESS.equals(original.status())) {
            throw ApiException.conflict("VERIFICATION_ANOMALY_SOURCE_NOT_SUCCESS", "只有核销成功（未冲正）的记录才能提起异常复核");
        }
        if (repository.openVerificationAnomalyExists(original.id())) {
            throw ApiException.conflict("VERIFICATION_ANOMALY_OPEN", "该核销记录已有待主管处置的异常复核");
        }
        return repository.saveVerification(new VerificationRecord(
                "ver_" + UUID.randomUUID().toString().replace("-", ""),
                "V" + System.currentTimeMillis() + UUID.randomUUID().toString().substring(0, 4).toUpperCase(Locale.ROOT),
                original.entitlementId(), original.entitlementCode(), original.credentialType(), original.credentialPayload(),
                original.deviceId(), original.pointId(), STATUS_ANOMALY, anomalyReason, "verification_anomaly", null, Instant.now(),
                null, raisedBy, original.merchantId(), null, null, original.verifiedPeople(), null, null, null, null, null,
                original.id(), null, null, null, null, null));
    }

    private static final Set<String> ANOMALY_RESOLUTIONS = Set.of("restored", "voided_reversed");

    /**
     * TK-14「作废并冲正」与直接冲正同一合同准入闸（PGM:707「不符合合同或基础定义的后续流程必须先被卡住，再按审批链逐级审批放行」；
     * V099 ticketing_verify_reverse_over_scope）：闸由切面在进入本方法前按原核销记录判定（拦截即建复核单并 409），方法体无事可做。
     * 须经代理调用（由 TicketingService 在处置前调用），同类内自调用不过闸。
     */
    @com.complex.platform.gate.GuardedAction(admissionAction = "ticketing.verification_reverse", objectType = "verification", objectIdParam = 0)
    public void admitAnomalyVoidReversal(String originalVerificationId, String reason) {
    }

    /**
     * TK-14 异常统一出口（ENUM「异常状态的统一出口」：主管选「更正后恢复」或「作废并冲正」之一处置，填写原因并留痕）：
     * restored——只写处置留痕，原成功记录与扣次不动；voided_reversed——同事务走既有冲正（恢复次数、原记录置已冲正）。
     * 两种处置都不生成退款（ENUM「核销记录状态」「不自动退款」）。处置先做 CAS，再冲正，故冲正内的待处置闸不挡本出口。
     */
    VerificationRecord resolveVerificationAnomaly(String anomalyId, String resolution, String reason, String resolvedBy) {
        String resolveReason = requireText(reason, "reason");
        String outcome = requireText(resolution, "resolution");
        if (!ANOMALY_RESOLUTIONS.contains(outcome)) {
            throw ApiException.badRequest("VALIDATION_FAILED", "resolution 只能是更正后恢复或作废并冲正");
        }
        VerificationRecord anomaly = repository.findVerificationById(requireText(anomalyId, "verification_id"))
                .filter(record -> STATUS_ANOMALY.equals(record.status()))
                .orElseThrow(() -> ApiException.notFound("VERIFICATION_ANOMALY_NOT_FOUND", "核销异常记录不存在"));
        enforceMerchantScope(anomaly.merchantId());
        if (repository.markVerificationAnomalyResolved(anomaly.id(), outcome, resolvedBy, Instant.now(), resolveReason) == 0) {
            throw ApiException.conflict("VERIFICATION_ANOMALY_ALREADY_RESOLVED", "该异常已处置，请勿重复操作");
        }
        if ("voided_reversed".equals(outcome)) {
            reverseVerification(anomaly.anomalyOfVerificationId(), "异常复核作废：" + resolveReason, resolvedBy);
        }
        return repository.findVerificationById(anomaly.id()).orElseThrow();
    }

    /**
     * F-TXN-03 按核销张数：聚合该订单全部已发权益的 Σused_times / Σtotal_times（张=use），
     * 作为积分确认事件的 verifiedUnits / totalUnits（核销/冲正后读到的最新值；customer 域据此对齐确认份额）。
     */
    /** CG-08b：补偿履约只记到补偿记录，不改原核销/原结算，不产生积分。FS-012：逐笔记录并锁定履约时目录价与版本。 */
    private void recordCompensationFulfillment(IssuedEntitlementRecord entitlement, VerificationRecord verification,
            Instant now, InternalSettlementPriceResolver.VersionedPrice price) {
        if (compensationFulfillmentPort != null) {
            compensationFulfillmentPort.recordFulfillment(entitlement.compensationItemId(), entitlement.id(), verification.id(),
                    providerMerchantId(entitlement), now, price);
        }
    }

    /**
     * FS-012（BSM L800 / ENUM L148「本次完整补偿新增实际履约所用的内部结算价及其规则版本，按补偿实际履约时生效的版本计算并锁定到该笔
     * 补偿履约记录」；台账 Q15「不沿用原售票或原履约价格」）：补偿补发权益一律按履约时目录生效价锁价并带目录行版本，不取票面值。
     * 模板无任何目录引用（如酒吧入场资格，BSM L750 不设内部结算价）→ 返回 null，只留履约记录；有引用而无生效价、
     * 或提供方兑付类（赠酒/实物/专属直付，与普通核销同口径）取不到价 → fail-closed。
     */
    private InternalSettlementPriceResolver.VersionedPrice compensationPrice(IssuedEntitlementRecord entitlement) {
        EntitlementTemplateRecord template = repository.findEntitlementTemplateById(entitlement.entitlementTemplateId()).orElse(null);
        String barItemRef = template == null ? null : template.barItemRef();
        String catalogItemCode = template == null ? null : template.catalogItemCode();
        if (barItemRef == null && catalogItemCode == null && !InternalSettlementPriceResolver.providerRedeemed(
                entitlement.entitlementType(), entitlement.entitlementKind(), entitlement.exclusiveMerchantId())) {
            return null;
        }
        return priceResolver.requireVersioned(barItemRef, providerMerchantId(entitlement), catalogItemCode);
    }

    /**
     * AUD-066 多人票同场次核销守卫（用户口径）：同一父票的各人份额必须在同一场次内核销——
     * 同场次内不同人可不同时间分别入场（不要求同一时刻），但不能跨场次/日期。
     * 无父票（存量/直发手造）或单人票（父票 num_people&lt;=1）不约束。
     * 场次键：优先取 venue 当前 open 场次；无场次配置的票取订单综合体营业日（第十八批 AH 段 238-R1：BSM:800 跨夜场次不按自然日切分）。
     * ponytail：读父票首场次键→比对（读在消费前，写用 COALESCE 写一次）；并发极端下可能双放行两场次，
     *   频度极低、可接受上限；若需强一致改为父票行加锁。
     */
    private void enforceMultiPersonSameSession(IssuedEntitlementRecord entitlement, Instant now) {
        String parentId = entitlement.parentTicketId();
        if (parentId == null) {
            return;
        }
        TicketInstanceRecord parent = repository.findTicketInstanceById(parentId).orElse(null);
        if (parent == null || parent.numPeople() <= 1) {
            return;
        }
        String firstKey = parent.firstSessionKey();
        if (firstKey != null && !firstKey.equals(sessionKeyFor(entitlement, now))) {
            throw ApiException.conflict("MULTI_PERSON_CROSS_SESSION_FORBIDDEN",
                    "多人票各人份额必须在同一场次内核销，不能跨场次/日期");
        }
    }

    /**
     * AUD-066 场次键：venue 当前 open 场次 id；无场次配置取订单综合体营业日（无订单按出厂口径）。第十八批 AH 段 238-R1（BSM:800「一个场次＝一次开门到关门；
     * 跨夜场次以该场次的实际闭店时间为准，不按自然日切分」；BSM:780「其中「当天」「每天」一律按营业日计算……时区一律取项目所在地时间，禁止使用服务器默认时区」）。
     */
    private String sessionKeyFor(IssuedEntitlementRecord entitlement, Instant now) {
        return repository.resolveOpenSessionForVenue(entitlement.venueId(), now)
                .orElseGet(() -> businessDays.businessDate(orderProject(entitlement), null, now).toString());
    }

    /** AUD-066：首次成功核销定格父票 first_used_at 与首场次键（写一次，COALESCE）。无父票跳过。 */
    private void markTicketInstanceFirstUse(IssuedEntitlementRecord entitlement, Instant now) {
        String parentId = entitlement.parentTicketId();
        if (parentId == null) {
            return;
        }
        // AUD 复核 P2-6：原子抢占父票首场次键——CAS 命中 0 行=同父票已被别的场次抢占（多人票各人份额并发首刷跨场次），
        // 抛错回滚本次消费（本方法在 TicketingService.createVerification 的 @Transactional 事务内，回滚 atomicUseEntitlement）。
        // 与 enforceMultiPersonSameSession 的读检查构成「读快拒 + 写原子闸」双闸，封死并发窗口。
        if (repository.markTicketInstanceFirstUse(parentId, sessionKeyFor(entitlement, now), now) == 0) {
            throw ApiException.conflict("MULTI_PERSON_CROSS_SESSION_FORBIDDEN",
                    "多人票各人份额必须在同一场次内核销，不能跨场次/日期");
        }
    }

    /**
     * 方案2 申请即冻结守卫：父票非 active（退款申请中/已退/转赠中）→ 拒核销，防冻结中的票照常入场。
     * 无父票（存量/直发权益 parent 为空）跳过。
     */
    private void requireParentTicketActive(IssuedEntitlementRecord entitlement) {
        String parentId = entitlement.parentTicketId();
        if (parentId == null) {
            return;
        }
        repository.findTicketInstanceById(parentId).ifPresent(parent -> {
            if (!"active".equals(parent.status())) {
                throw ApiException.conflict("TICKET_INSTANCE_REFUND_IN_PROGRESS",
                        "该票已被冻结（退款中、已退款或转赠中），不能核销");
            }
        });
    }

    private VerificationResponse verifyEntitlement(VerificationRequest request, String sourceType, String clientTaskId) {
        // 健壮性修复：先校验核销设备已注册，未注册直接干净 400，杜绝 FK 违反中止事务后的脏 500。
        requireRegisteredDevice(request);
        // P1 清单#19：动态二维码核销取凭证不在此处因过窗口抛异常，改由下方按 window_started_at+refresh_interval
        // 真实判定刷新窗口，过窗口落 status=failed/result_reason=window_expired、window_valid=false（截图重放被拒、可追溯）。
        TicketCredentialRecord credential = credentialForVerification(request == null ? null : request.credentialPayload()).orElse(null);
        IssuedEntitlementRecord entitlement = credential == null
                ? entitlementByCredential(request)
                : repository.findIssuedEntitlementById(credential.entitlementId())
                .orElseThrow(() -> ApiException.notFound("ENTITLEMENT_NOT_FOUND", "权益不存在或已被删除"));
        // 两入口以同一请求原件幂等；已完成的游乐请求可返回原事实，新入场仍由事务内回调验证动态凭证。
        if (isAmusementEntitlement(entitlement)) {
            requireAmusementSourceScope(entitlement);
            requireManagedDeviceForVerification(request);
            return verifyAmusementEntitlement(request, sourceType, Instant.now());
        }
        // P0-2 越权修复：在线核销主链此前未做商户归属校验，A 商户核销端可凭票号/权益码核销 B 商户客人的票
        // （跨租户烧票 IDOR）。消费权益前按调用者商户范围校验归属（与 refresh/reverse 同范式；平台 scope 放行）。
        enforceMerchantScope(entitlement.merchantId());
        // 145-R1：凭证已用或已作废放在归属校验之后，落 failed 的记录都已过商户归属校验；跨商户扫到已用码报越权、不落记录（CG 裁决第 48 项）。
        if (credential != null && !"active".equals(credential.status())) {
            throw ApiException.conflict("CREDENTIAL_EXPIRED", "核销凭证已过期，请刷新后重试");
        }
        // S5 K16：业务不变量——赠送权益只能在提供它的那家商户核销。读快拒，置于消费权益/落任何记录之前。
        enforceProviderMerchantMatch(entitlement, request);
        Instant now = Instant.now(clock);
        // P1 清单#19：动态二维码 window_valid 真实计算——非动态凭证（直接凭权益码）无刷新窗口概念，window_valid=null。
        Boolean windowValid = credential == null ? null : isCredentialWindowValid(credential, now);
        if (Boolean.FALSE.equals(windowValid)) {
            // 过窗口：不消费权益，落一条 failed/window_expired 核销记录（事后核对与离线截图重放拒绝留痕）。
            VerificationRecord expired = repository.saveVerification(new VerificationRecord(
                    "ver_" + UUID.randomUUID().toString().replace("-", ""),
                    "V" + System.currentTimeMillis() + UUID.randomUUID().toString().substring(0, 4).toUpperCase(Locale.ROOT),
                    entitlement.id(),
                    entitlement.entitlementCode(),
                    requireText(request.credentialType(), "credential_type"),
                    verificationPayload(request.credentialPayload(), credential),
                    requireText(request.deviceId(), "device_id"),
                    requireText(request.pointId(), "point_id"),
                    "failed",
                    "window_expired",
                    sourceType,
                    clientTaskId,
                    now,
                    credential.nonce(),
                    null,
                    entitlement.merchantId(),
                    Boolean.FALSE,
                    null,
                    entitlement.numPeople(),
                    null,
                    null,
                    null,
                    // 失败核销(过窗口)不消费权益、不落结算价。
                    null
            ));
            return new VerificationResponse(expired.id(), expired.verificationNo(), expired.status(), expired.resultReason());
        }
        // P0-3/X-01 二维码防伪签名校验：动态凭证若带签名（signer 已注入签发），核销端按相同规范串重算并常量时间比对。
        // 失配=离线截图重放/凭证字段篡改（如延长有效期）→ 不消费权益，落一条 failed/signature_invalid 核销记录（可追溯）。
        // 非动态凭证（credential==null，直接凭权益码）/signer 未注入（兼容测试）→ signature_valid=null，不校验。
        // B2⑦：signer 已注入（生产）下动态凭证无签名（存量未签名码/被剥离签名）→ signature_valid=false 强制拒绝。
        Boolean signatureValid = credentialSignatureValid(credential, request.credentialPayload());
        if (Boolean.FALSE.equals(signatureValid)) {
            VerificationRecord invalid = repository.saveVerification(new VerificationRecord(
                    "ver_" + UUID.randomUUID().toString().replace("-", ""),
                    "V" + System.currentTimeMillis() + UUID.randomUUID().toString().substring(0, 4).toUpperCase(Locale.ROOT),
                    entitlement.id(),
                    entitlement.entitlementCode(),
                    requireText(request.credentialType(), "credential_type"),
                    verificationPayload(request.credentialPayload(), credential),
                    requireText(request.deviceId(), "device_id"),
                    requireText(request.pointId(), "point_id"),
                    "failed",
                    "signature_invalid",
                    sourceType,
                    clientTaskId,
                    now,
                    credential.nonce(),
                    null,
                    entitlement.merchantId(),
                    windowValid,
                    Boolean.FALSE,
                    entitlement.numPeople(),
                    null,
                    null,
                    null,
                    // 失败核销(签名失配)不消费权益、不落结算价。
                    null
            ));
            return new VerificationResponse(invalid.id(), invalid.verificationNo(), invalid.status(), invalid.resultReason());
        }
        // 跨模块闭环②a：核销=高风险动作，过窗口判定通过、真正消费权益前接入 MDM 门控。
        // 核销主链确实携带操作设备标识（VerificationRequest.deviceId，即在线核销设备 deviceId），
        // 故此条链路【已强制门控】：开关开+未纳管/blocked/lost 设备硬拒绝（DEVICE_NOT_MANAGED/DEVICE_BLOCKED）。
        // 置于扣减前，确保被拒时不消费权益、不落 success 核销记录。
        requireManagedDeviceForVerification(request);
        if (!"active".equals(entitlement.status())) {
            throw ApiException.conflict("ENTITLEMENT_NOT_ACTIVE", "该权益未生效");
        }
        // 方案2 申请即冻结：父票非 active（退款申请中 refund_pending / 已退 refunded / 转赠中 transferring）→ 拒核销。
        // 与方案3 转赠冻结共用同一守卫；单人票/无父票不约束（parent 为空跳过）。
        requireParentTicketActive(entitlement);
        // clients-R40（BSM 第 809 行「发起转赠后不冻结该权益」）：在途转赠不挡核销，消费成功即作废该人份在途转赠（atomicUseEntitlement）。
        if (entitlement.validFrom() != null && now.isBefore(entitlement.validFrom())) {
            throw ApiException.conflict("ENTITLEMENT_NOT_YET_VALID", "该权益尚未到生效时间");
        }
        // 第十八批 AH 段 239-R1（ENUM:46「上述有效期类型决定的是「这张票在多长时间内可以开始使用」；一经完成检票环节……该票即绑定至当前场次，
        // 其全部权益的可用窗口收窄为该场次」）：票面有效期只拦开新场次，本场已检票的票本场内再入场、附带权益与同票他人首入不受截断。
        if (expiredForNewSession(entitlement, now)) {
            throw ApiException.conflict("ENTITLEMENT_EXPIRED", "该权益已过期");
        }
        // AUD-066 多人票同场次核销守卫（用户口径）：同一父票的各人份额必须在同一场次内核销——
        // 同场次内不同人可不同时间分别入场，但不能跨场次/日期。单人票/无父票不约束。
        enforceMultiPersonSameSession(entitlement, now);
        // 148-R1：赠饮须这家酒吧本营业日内已核同票同人份的入场；165-R1：本营业日内只能核本场一份。置于人脸与扣次之前，被拒不扣次、不发赠饮与结算事件。
        if (GIFT_DRINK_ENTITLEMENT_TYPE.equals(entitlement.entitlementType())) {
            requireBarEntryVerified(entitlement, now);
        }
        // 第十八批 X 段 197-R1：票内餐饮、零售券（专属直付）须本场已检票、本场只能核一份。置于人脸与扣次之前，被拒不扣次、不发结算事件。
        if (entitlement.exclusiveMerchantId() != null) {
            requireSessionCheckedIn(entitlement, now, "餐饮、零售券");
        }
        // 第十八批 X 段 196-R1：入园与酒吧入场资格本场已入过场 → 放行不扣次（落 success/session_reentry），不落结算价、
        // 不发积分与结算事件、不留脸不比对（§G-1 同场次重复进出不校验同一性）；首入照旧落到下方扣一次。
        if (sessionReentry(entitlement, now)) {
            VerificationRecord reentry = repository.saveVerification(sessionVerificationRecord(
                    entitlement, request, credential, sourceType, clientTaskId, windowValid, signatureValid, now,
                    SESSION_REENTRY_REASON));
            return new VerificationResponse(reentry.id(), reentry.verificationNo(), reentry.status(), reentry.resultReason());
        }
        // TK-06：一人多次票（供应商可用时）——未绑定须同意 + 拍照，已绑定按留存人脸比对；不合规 → 拒、不扣次。
        //   置于场次 / 当天入场记录写入之前，被拒不留任何副作用。
        TicketFacePhotoService.PendingFace pendingFace = facePhotoService == null ? null
                : facePhotoService.requireMultiUseHolder(entitlement, request.faceCapture(), request.faceConsentAccepted());
        // 结算重构批3-2(PRD §6.2)：入场资格「场次规则」——仅 consumption_window=per_session 的权益走场次判定；
        // 其余(NULL/per_use/per_day/unlimited_in_day)零改动、走下方现状逐次扣。若返回非 null 即已在本方法内落 success 记录并返回。
        if (SESSION_WINDOW.equals(entitlement.consumptionWindow())) {
            VerificationResponse sessionResponse =
                    verifyPerSessionEntry(entitlement, request, credential, sourceType, clientTaskId, windowValid, signatureValid, now);
            if (sessionResponse != null) {
                return sessionResponse; // 放行不消耗(本场次二次入场) → 直接返回；首入场则 fall-through 走下方正常消耗。
            }
        }
        // 非游乐既有 unlimited_in_day 口径保留；游乐已在上方按真实综合体营业日分流。
        // 其余零改动。返回非 null=当天已激活放行不消耗(短路)；null=当天首刷/剩余为 0 fall-through 走下方正常消耗
        // (剩余为 0 时 atomicUseEntitlement 失败 → ENTITLEMENT_USED_UP,即单人票跨日作废/多次票天天各扣尽后作废)。
        if (DAY_WINDOW.equals(entitlement.consumptionWindow())) {
            VerificationResponse dayResponse =
                    verifyUnlimitedInDay(entitlement, request, credential, sourceType, clientTaskId, windowValid, signatureValid, now);
            if (dayResponse != null) {
                return dayResponse; // 当天已激活/并发抢输 → 放行不消耗直接返回；当天首刷则 fall-through 正常消耗。
            }
        }
        IssuedEntitlementRecord updated = repository.atomicUseEntitlement(entitlement.id(), now)
                .orElseThrow(() -> ApiException.conflict("ENTITLEMENT_USED_UP", "该权益剩余次数已用完"));
        // 发放已 fan-out 成单人权益（TicketOrderService：每张 num_people=1），每次核销一人；
        // 故本次核销人数恒 = 该权益 num_people(=1)，落 verified_people 记录。
        // （批4：原「verifiedPeople > num_people」是 fan-out 前的恒假死检查，已移除，核销语义不变。）
        int verifiedPeople = updated.numPeople();
        // AUD-066：首次成功核销定格父票 first_used_at + 首场次键（方案2 整票退款闸门、方案3 绑定人锚点）。
        markTicketInstanceFirstUse(updated, now);
        // 结算重构批3-1(PRD §6.1)：核销成功 → 判定本次结算价并写入核销记录 settlement_price_cent（供对账/by_entitlement_price 分账）。
        // FS-012：补偿补发权益按履约时目录生效价锁价（含版本），其余照旧。
        // 第十八批 AI 段 236-R1（ENUM:54「核销或结算时锁定当时版本」；BSM:1754「每项权益都必须绑定实际提供方和审批版本」）：
        //   提供方兑付类按内部结算价核销时，所用目录行（＝审批版本）随核销记录落库。
        InternalSettlementPriceResolver.VersionedPrice lockedPrice =
                updated.compensationItemId() == null ? resolveSettlementPrice(updated) : compensationPrice(updated);
        Long settlementPriceCent = lockedPrice == null ? null : lockedPrice.priceCent();
        VerificationRecord verification = repository.saveVerification(new VerificationRecord(
                "ver_" + UUID.randomUUID().toString().replace("-", ""),
                "V" + System.currentTimeMillis() + UUID.randomUUID().toString().substring(0, 4).toUpperCase(Locale.ROOT),
                updated.id(),
                updated.entitlementCode(),
                requireText(request.credentialType(), "credential_type"),
                verificationPayload(request.credentialPayload(), credential),
                requireText(request.deviceId(), "device_id"),
                requireText(request.pointId(), "point_id"),
                "success",
                null,
                sourceType,
                clientTaskId,
                now,
                credential == null ? null : credential.nonce(),
                null,
                updated.merchantId(),
                // P1 清单#19：window_valid 真实计算结果（动态二维码=窗口内 true；非动态凭证=null），不再恒 TRUE。
                windowValid,
                // P0-3/X-01：签名校验结果（带签名动态凭证=校验通过 true；无签名/非动态凭证/兼容路径=null）。
                signatureValid,
                verifiedPeople,
                null,
                null,
                null,
                settlementPriceCent
        ).withSettlementCatalogEntryId(lockedPrice == null ? null : lockedPrice.catalogEntryId()));
        // TK-06：扣次成功后同事务——首次留脸落同意并加密绑定父票；该票用完（或已到期）即删除人脸。
        if (facePhotoService != null) {
            facePhotoService.afterUse(updated, pendingFace, verification.id(), verification.deviceId(), now);
        }
        // P0 清单#2 / F-TXN-03 按核销张数：核销成功 → 发积分确认事件，带该订单最新 Σused/Σtotal；
        // customer 域据此把已确认份额对齐 floor(总额 × Σused / Σtotal)（多次/多人票部分核销按张数比例确认）。
        // CG-08b：补偿补发权益的使用不重复产生原人份/次份的积分与成长值（不发积分确认事件），履约锁定到补偿记录。
        if (updated.compensationItemId() != null) {
            recordCompensationFulfillment(updated, verification, now, lockedPrice);
        } else if (updated.orderId() != null && !updated.orderId().isBlank()) {
            eventPublisher.publishEvent(new TicketRewardFacts.Used(verification.id(), credential == null ? null : credential.id()));
        }
        // 结算重构批１：核销成功 → 发 settlement.settled，settlement 域 AFTER_COMMIT 双写 settlement_transactions
        // （核销结算逐笔流水,观察期与旧 allocated 快照口径对账）。异步、不属核销主链——下游失败不回滚核销。
        eventPublisher.publishEvent(new SettlementSettledEvent(
                verification.id(), // AUD-012：本次核销记录 id → 不可变增量结算幂等键
                now,               // AUD-012：核销业务时刻 → account 月窗聚合基准
                updated.id(),
                updated.orderId(),
                updated.ticketTypeId(),
                updated.entitlementType(),
                updated.merchantId(),
                updated.totalTimes(),
                updated.usedTimes(),
                updated.numPeople(),
                updated.allocatedRevenueCent(),
                updated.validTo(),
                // 批3-4：把该权益专属商户带入结算事件，双写时定格进 settlement_transactions（空=非专属分池）。
                updated.exclusiveMerchantId(),
                // 餐饮结算(用户2026-07-06)：本次核销结算价随事件带下游；专属餐饮权益按此价×核销数直付餐厅(内部结算价)，非专属仍按 allocated。
                settlementPriceCent,
                // D6：本权益满额份额随事件带下游，消费者算折扣增量；为空=无折扣。
                updated.componentFullPriceCent(),
                // S2：本次核销所属项目公司（综合体）scope，由核销人 token 派生（不取请求体）。
                //   下游用它解析综合服务费费率规则的项目维度 + 落 settlement_transactions.project_id——
                //   原先消费者两处各写死 null，后台配的项目级费率特例永远命中不了。
                //   平台级操作者返回空 → null → 平台默认口径（与提成费率 / 高价值阈值同一取数范式）。
                authorizationService == null ? null : authorizationService.currentProjectScopeQuietly().orElse(null),
                // S3：本次核销的权益属于哪一张票 —— 门票综合服务费「一张票只收一道」的判定锚点。
                updated.parentTicketId(),
                // FS-012：补偿补发权益不写普通核销结算事实（消费者据此跳过）。
                updated.compensationItemId()
        ));
        if (credential != null) {
            // AUD-012 凭证消费 CAS(仅 active→consumed):0 行=该凭证已被并发撤销(转赠领取撤销原持有人旧码)
            // 或已消费 → 响亮拒绝并回滚本次核销(本方法在 @Transactional 事务内,success 记录/扣减一并回滚)。
            if (repository.markTicketCredentialConsumed(credential.id(), now) == 0) {
                throw ApiException.conflict("CREDENTIAL_EXPIRED", "核销凭证已过期，请刷新后重试");
            }
        }
        // R5 T15：赠饮权益核销成功 → 发同步事件 ticket.gift_verified，bar 域据此生成 0 元单并扣库存。
        // AUD-015：同步发布且与本核销同事务——赠饮履约缺配置/缺库存时消费者抛异常，会回滚整笔核销(fail-closed)、
        // 票权益保留可用；严禁在消费者里 try/catch 吞异常放行（否则权益已消费却无出品/无扣库/无结算，重犯 AUD-015）。
        if (GIFT_DRINK_ENTITLEMENT_TYPE.equals(updated.entitlementType())) {
            // S5：itemRef 语义定死 = bar_products.id（建模板时已校验存在且属本提供方）。
            String barItemRef = repository.findEntitlementTemplateById(updated.entitlementTemplateId())
                    .map(EntitlementTemplateRecord::barItemRef)
                    .orElse(null);
            eventPublisher.publishEvent(new GiftVerifiedEvent(
                    updated.id(),
                    verification.id(),
                    barItemRef,
                    // S5：出品吧台 = 提供方商户（K16 已保证本次核销就发生在这家）。此前误用 point_id，
                    // 而赠饮权益的 point_id 多为空 → 赠饮履约恒报「无吧台归属」。
                    providerMerchantId(updated),
                    null,
                    updated.merchantId(),
                    // S5：本次内部结算价随事件带下游，兑付与预扣同源、不再由 bar 域另查一遍（口径不可能漂）。
                    settlementPriceCent,
                    // S6：成本承担方随事件带下游——商户让利型不挂商户应付（HTML:737「不与商户结算」），
                    //   履约（0 元单/出品/扣库）照常。取自票面 binding 配置（发放来源的同一份配置）。
                    // FS-012：补偿补发的赠饮由承担主体经补偿应付结算，不挂平台赠饮应付。
                    updated.compensationItemId() != null ? GiftVerifiedEvent.COST_BEARER_COMPENSATION : costBearer(updated)
            ));
        }
        return new VerificationResponse(verification.id(), verification.verificationNo(), verification.status(), verification.resultReason());
    }

    /** 阶段1：游乐类权益判定——entitlement_type 以 "amusement" 开头（与 amusement 域同口径）。 */
    private boolean isAmusementEntitlement(IssuedEntitlementRecord entitlement) {
        String type = entitlement.entitlementType();
        return type != null && type.trim().toLowerCase(Locale.ROOT).startsWith(AMUSEMENT_ENTITLEMENT_TYPE_PREFIX);
    }

    private VerificationResponse verifyAmusementEntitlement(
            VerificationRequest request, String sourceType, Instant now) {
        if(amusementService==null)
            throw ApiException.conflict("AMUSEMENT_PROJECT_UNRESOLVED","游乐核销服务不可用，不能转用通用核销");
        String key=requireText(request.idempotencyKey(),"idempotency_key");
        var admission=amusementService.verifyAmusementEntry(new AmusementEntryRequest(
                requireText(request.credentialPayload(),"credential_payload"),
                request.pointId(),request.deviceId(),trimToNull(textFromBusinessContext(request,"staff_id","staffId")),key,now))
            .orElseThrow(()->ApiException.conflict("AMUSEMENT_PROJECT_UNRESOLVED",
                    "核销点或设备未关联真实游乐项目，不能核销游乐权益"));
        VerificationRecord fact=repository.findVerificationById(ticketIdForAmusement(admission.id()))
            .orElseThrow(()->ApiException.conflict("AMUSEMENT_ADMISSION_FACT_REQUIRED","游乐入场未生成对应票务核销事实"));
        return new VerificationResponse(fact.id(),fact.verificationNo(),fact.status(),fact.resultReason(),
                operatingCapacityNotice==null?null:operatingCapacityNotice.reached(admission.projectId()));
    }


    /** 游乐已经完成的入场原件，两个入口共用；不再次消费权益。 */
    VerificationRecord recordAmusementAdmission(
            com.complex.platform.amusement.AmusementVerificationRecord admission,
            com.complex.platform.amusement.AmusementBusinessDayService.Window window,
            com.complex.platform.amusement.AmusementEntitlementGateway.Consumption consumption) {
        String ticketId=ticketIdForAmusement(admission.id());
        Optional<VerificationRecord> existing=repository.findVerificationById(ticketId);
        if(existing.isPresent()) {
            if(!admission.id().equals(existing.get().amusementVerificationId()))
                throw ApiException.conflict("AMUSEMENT_ADMISSION_FACT_MISMATCH","入场原件与票务事实不一致");
            return existing.get();
        }
        Instant now=admission.createdAt();
        IssuedEntitlementRecord consumed=repository.findIssuedEntitlementById(admission.entitlementId())
                .orElseThrow(()->ApiException.notFound("ENTITLEMENT_NOT_FOUND","权益不存在"));
        requireAmusementConsumption(consumed,now);
        TicketCredentialRecord credential=credentialForVerification(admission.credentialPayload()).orElse(null);
        Boolean windowValid=credential==null?null:isCredentialWindowValid(credential,now);
        Boolean signatureValid=credentialSignatureValid(credential, admission.credentialPayload());
        if(credential!=null && (!"active".equals(credential.status()) || !consumed.id().equals(credential.entitlementId()) || !Boolean.TRUE.equals(windowValid)
                || now.isAfter(credential.expiresAt())))
            throw ApiException.conflict("CREDENTIAL_EXPIRED","核销凭证已过期或不属于本次权益，请刷新后重试");
        if(Boolean.FALSE.equals(signatureValid))
            throw ApiException.conflict("CREDENTIAL_SIGNATURE_INVALID","核销凭证签名无效");
        String terminalDeviceId=amusementAdmissions.terminalDeviceId(admission);
        requireManagedDeviceForVerification(new VerificationRequest(admission.id(),"qr",admission.credentialPayload(),
                terminalDeviceId,admission.locationPointId(),Map.of()));
        if(!DAY_WINDOW.equals(consumed.consumptionWindow())) {
            markTicketInstanceFirstUse(consumed,now);
        } else if(consumed.parentTicketId()!=null) {
            var parent=repository.findTicketInstanceById(consumed.parentTicketId()).orElseThrow();
            // 已有大楼检票场次不被场内游乐改写；纯游乐首入场以入场营业日为键（第十八批 CC 段 400-R1 复核修复：同 sessionKeyFor 无场次配置的 238-R1 回退口径，
            // 门票转赠场次限制与到期处理据此取该营业日闭店时点，ENUM:48、BSM:809）。
            String key=parent.firstSessionKey()!=null?parent.firstSessionKey():window.businessDate().toString();
            if(repository.markTicketInstanceFirstUse(parent.id(),key,now)==0)
                throw ApiException.conflict("MULTI_PERSON_CROSS_SESSION_FORBIDDEN","多人票不允许跨场次使用");
        }
        boolean dayReplay=consumption==com.complex.platform.amusement.AmusementEntitlementGateway.Consumption.DAY_REPLAY;
        // FS-012：游乐补偿入场同样按履约时目录生效价锁价（含版本），不取票面值。
        InternalSettlementPriceResolver.VersionedPrice compensationPrice=dayReplay||consumed.compensationItemId()==null?null:compensationPrice(consumed);
        Long settlementPriceCent=dayReplay?null:consumed.compensationItemId()==null?consumed.valueAmountCent()
                :compensationPrice==null?null:compensationPrice.priceCent();
        // 第十八批 DA 段第 435 条（第十八批裁决 99②；推出项 §6 第 1 题「按核销当时的商户」）：票务核销记录的商户与核销商户闸同一取值——模板指定了游乐项目的
        // 记该项目现所属商户，取不到回退权益上出票时定格的提供方；冲正、异常、核销列表等据此随核销当时的商户。结算事件仍带权益提供方（设计 B-D09）。
        String owner=amusementTemplateProjects==null?null:amusementTemplateProjects.currentProjectMerchantOfTemplate(consumed.entitlementTemplateId());
        VerificationRecord verification=repository.saveVerification(new VerificationRecord(
                ticketId,"VA"+hash(admission.id()).substring(0,48),consumed.id(),consumed.entitlementCode(),
                credential==null?"entitlement_code":"dynamic_qr",verificationPayload(admission.credentialPayload(),credential),
                terminalDeviceId,admission.locationPointId(),"success",dayReplay?DAY_REPLAY_REASON:"amusement_verified",
                "amusement_online",null,now,credential==null?null:credential.nonce(),admission.staffId(),
                owner!=null?owner:consumed.merchantId(),windowValid,signatureValid,admission.verifiedPeople(),null,null,null,
                settlementPriceCent,admission.id())
                .withSettlementCatalogEntryId(compensationPrice==null?null:compensationPrice.catalogEntryId()));
        if(!dayReplay) {
            if(consumed.compensationItemId()!=null)
                recordCompensationFulfillment(consumed,verification,now,compensationPrice);
            else if(consumed.orderId()!=null && !consumed.orderId().isBlank())
                eventPublisher.publishEvent(new TicketRewardFacts.Used(verification.id(),credential==null?null:credential.id()));
            eventPublisher.publishEvent(new SettlementSettledEvent(
                verification.id(),now,consumed.id(),consumed.orderId(),consumed.ticketTypeId(),
                consumed.entitlementType(),consumed.merchantId(),consumed.totalTimes(),consumed.usedTimes(),
                consumed.numPeople(),consumed.allocatedRevenueCent(),consumed.validTo(),consumed.exclusiveMerchantId(),
                settlementPriceCent,consumed.componentFullPriceCent(),window.complexId(),consumed.parentTicketId(),
                consumed.compensationItemId()));
        }
        if(credential!=null && repository.markTicketCredentialConsumed(credential.id(),now)==0)
            throw ApiException.conflict("CREDENTIAL_EXPIRED","核销凭证已过期，请刷新后重试");
        return verification;
    }

    void requireAmusementConsumption(IssuedEntitlementRecord entitlement,Instant now) {
        if(!isAmusementEntitlement(entitlement))
            throw ApiException.conflict("ENTITLEMENT_NOT_AMUSEMENT","该权益不是游乐类权益");
        requireAmusementActorMerchantScope(entitlement);
        if(!"active".equals(entitlement.status()))
            throw ApiException.conflict("ENTITLEMENT_NOT_ACTIVE","该权益未生效");
        requireParentTicketActive(entitlement);
        if(!DAY_WINDOW.equals(entitlement.consumptionWindow())) enforceMultiPersonSameSession(entitlement,now);
        if(entitlement.validFrom()!=null && now.isBefore(entitlement.validFrom()))
            throw ApiException.conflict("ENTITLEMENT_NOT_YET_VALID","该权益尚未到生效时间");
        // 第十八批 AH 段 239-R1（ENUM:46）：游乐入场的票面到期在此复核（AmusementService 只拦未生效），本场已检票的票本场内不受截断。
        if(expiredForNewSession(entitlement,now))
            throw ApiException.conflict("ENTITLEMENT_EXPIRED","该权益已过期");
    }

    /** 外层幂等也须复核当前来源范围；只读凭证原件，不重做其时效或已消费判定。 */
    void requireAmusementRequestScope(VerificationRequest request) {
        requestEntitlement(request).filter(this::isAmusementEntitlement).ifPresent(this::requireAmusementSourceScope);
    }

    /** 第十八批 N 段第 123 条 123-R2：核销请求所指权益的订单综合体，供定位闸在幂等之前取项目；查不到为 null。 */
    String requestProjectId(VerificationRequest request) {
        return requestEntitlement(request).map(IssuedEntitlementRecord::orderId).flatMap(repository::findTicketOrderById)
                .map(TicketOrderRecord::projectId).orElse(null);
    }

    /** 只读凭证原件找权益，不判时效或已消费。 */
    private Optional<IssuedEntitlementRecord> requestEntitlement(VerificationRequest request) {
        String payload=trimToNull(request==null?null:request.credentialPayload());
        if(payload==null) return Optional.empty();
        return payload.startsWith("cred_")
                ? repository.findTicketCredentialByToken(payload)
                    .flatMap(credential->repository.findIssuedEntitlementById(credential.entitlementId()))
                : repository.findIssuedEntitlementByCode(payload);
    }

    /** 冲正重放只核原成功入场的实时范围，不要求原件仍处于未冲正状态。 */
    void requireAmusementReversalScope(String verificationId) {
        String id=trimToNull(verificationId);
        if(id==null) return;
        repository.findVerificationById(id)
                .filter(original->"amusement_online".equals(original.sourceType()))
                .ifPresent(original -> amusementAdmissions.requireReversalScope(original));
    }

    private void requireAmusementSourceScope(IssuedEntitlementRecord entitlement) {
        String project=entitlement.orderId()==null?null:repository.findTicketOrderById(entitlement.orderId())
                .map(TicketOrderRecord::projectId).orElse(null);
        if(project==null || project.isBlank())
            throw ApiException.conflict("TICKET_PROJECT_REQUIRED","原游乐票订单缺少真实综合体，不能核销或写入核销结果");
        if(authorizationService!=null) {
            authorizationService.requirePermission("verification.execute");
            if(!authorizationService.projectReach(authorizationService.currentActor(),"verification.execute").covers(project))
                throw ApiException.forbidden("FORBIDDEN","无权核销或写入该综合体门票的核销结果");
        }
        requireAmusementActorMerchantScope(entitlement);
    }

    /**
     * 商户账号只能核本商户的游乐权益。第十八批 DA 段第 435 条（第十八批裁决 99②「只管改了以后新发生的核销和结算」；PGM:772-773 游乐商户办本项目核销）：
     * 模板指定了游乐项目的按该项目现所属商户判（改正所属商户生效后新商户能核、原商户不能），否则比权益上出票时定格的提供方。
     */
    private void requireAmusementActorMerchantScope(IssuedEntitlementRecord entitlement) {
        if(authorizationService==null) return;
        String limitedMerchant=authorizationService.currentActor().merchantId();
        if(limitedMerchant==null) return;
        String owner=amusementTemplateProjects==null?null:amusementTemplateProjects.currentProjectMerchantOfTemplate(entitlement.entitlementTemplateId());
        if(!limitedMerchant.equals(owner!=null?owner:entitlement.merchantId()))
            throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN","无权操作其他商户的权益");
    }

    // 第十八批 Q 段 154-R1（BSM:1689「通票权益核销后才按所属域的已生效规则与实际提供方结算」）：前缀＋SHA-256 前 32 位共 40 字符，
    // 拼「st_vs_」后的结算流水编号（settlement_transactions.id VARCHAR(64)）不超长。
    private String ticketIdForAmusement(String admissionId) {
        return "ver_amu_"+hash(admissionId).substring(0,32);
    }


    /** 阶段1：从核销请求 businessContext 取文本值（游乐分流需要的 staff_id 等），无则返回 null。 */
    private String textFromBusinessContext(VerificationRequest request, String... keys) {
        Map<String, Object> ctx = request == null ? null : request.businessContext();
        if (ctx == null) {
            return null;
        }
        for (String key : keys) {
            Object value = ctx.get(key);
            if (value != null && !value.toString().isBlank()) {
                return value.toString();
            }
        }
        return null;
    }

    // 结算重构批3-1(PRD §6.1)：结算类别常量。physical 的判定已收进 InternalSettlementPriceResolver（S5 统一口径）。
    private static final String KIND_VIRTUAL = "virtual";

    // 结算重构批3-2(PRD §6.2)：入场资格消耗单位——按场次核销(入过场当场次持续进出不重复消耗、过场作废)。
    private static final String SESSION_WINDOW = "per_session";

    // 结算重构批3-3(PRD §6.3)：游乐消耗单位——按自然日激活(每自然日首刷消耗一次、当天无限、跨日新扣一次)。
    private static final String DAY_WINDOW = "unlimited_in_day";
    private static final String DAY_REPLAY_REASON = "day_replay";
    private static final String SESSION_REENTRY_REASON = "session_reentry";

    /** 放行不扣次的成功记录（游乐当天重放、196-R1 同场次再入场）：冲正时不回补次数、不发冲正事件。 */
    private static boolean passThrough(VerificationRecord verification) {
        return DAY_REPLAY_REASON.equals(verification.resultReason()) || SESSION_REENTRY_REASON.equals(verification.resultReason());
    }

    /**
     * 第十八批 X 段第 196 条 196-R1（BSM:800「同一场次内可以不限次数进出……同一场次内的重复进出仍须按上述三道环节依次通过，
     * 但不再重复扣减票面入场次数。」；ENUM:46「该场次内可不限次数进出」；DEC-R4-2026-08-04-89「通票在当前场次内可以不限次数进出」；
     * BSM:780「其中『当天』『每天』一律按营业日计算……按综合体分别配置……酒吧仍按每家酒吧配置」）：入园与酒吧入场资格
     * （per_session、unlimited_in_day 两条既有窗口除外）本场已核销成功（已冲正的不算）即同场次再入场。「当场」沿用 165-R1：
     * 酒吧入场按这家酒吧本营业日，入园按订单综合体本营业日（无订单取出厂起点）。
     */
    private boolean sessionReentry(IssuedEntitlementRecord entitlement, Instant now) {
        if (!TicketFacePhotoService.ENTRY_TYPES.contains(entitlement.entitlementType())
                || SESSION_WINDOW.equals(entitlement.consumptionWindow()) || DAY_WINDOW.equals(entitlement.consumptionWindow())) {
            return false;
        }
        String bar = entitlement.barId() != null || "admission".equals(entitlement.entitlementType())
                ? providerMerchantId(entitlement) : null;
        String project = bar != null ? null : Optional.ofNullable(entitlement.orderId())
                .flatMap(repository::findTicketOrderById).map(TicketOrderRecord::projectId).orElse(null);
        Instant since = businessDays.start(project, bar, businessDays.businessDate(project, bar, now));
        return repository.countSuccessfulVerificationsSince(entitlement.id(), since) > 0;
    }

    /**
     * 结算重构批3-2(PRD §6.2)：入场资格「场次规则」核销判定（consumption_window=per_session）。
     * <ul>
     *   <li>非营业时段（无当前 open 场次）→ 抛 {@code VENUE_NOT_IN_SESSION}。</li>
     *   <li>本场次已入过场 → 放行【不消耗】：落一条 success/session_reentry 记录(不 atomicUseEntitlement、不落结算价、
     *       不发积分/结算事件)，返回该 response（调用方据此短路返回）。</li>
     *   <li>曾在别的场次入过场（过了首入场场次）→ 抛 {@code ENTRY_PASS_PAST_SESSION_VOID}。</li>
     *   <li>本场次首入（且从未入过任何场次）→ 建入场记录(唯一键防并发重复)，返回 null → 调用方 fall-through 走
     *       正常消耗一次(atomicUseEntitlement + 批3-1 settlement_price + 积分/结算事件)。</li>
     * </ul>
     * ponytail：惰性开场——核销时按营业时间表判当前是否营业并取/开当日场次，不做后台定时开歇场 job。
     * 若日后要精确歇业关场（把过场作废落到墙钟歇业时刻而非"下一场次开启前不再判过场"），再加定时 job 置 closed。
     */
    private VerificationResponse verifyPerSessionEntry(
            IssuedEntitlementRecord entitlement,
            com.complex.platform.ticketing.dto.VerificationRequest request,
            TicketCredentialRecord credential,
            String sourceType,
            String clientTaskId,
            Boolean windowValid,
            Boolean signatureValid,
            Instant now) {
        String sessionId = repository.resolveOpenSessionForVenue(entitlement.venueId(), now)
                .orElseThrow(() -> ApiException.conflict(
                        "VENUE_NOT_IN_SESSION", "场馆当前不在营业场次内"));
        // 本场次已入过场 → 放行不消耗（持续进出）。
        if (repository.hasEntitlementEntryInSession(entitlement.id(), sessionId)) {
            VerificationRecord reentry = repository.saveVerification(sessionVerificationRecord(
                    entitlement, request, credential, sourceType, clientTaskId, windowValid, signatureValid, now,
                    "session_reentry"));
            return new VerificationResponse(reentry.id(), reentry.verificationNo(), reentry.status(), reentry.resultReason());
        }
        // 曾在别的场次入过场 → 过了首入场场次，本场次作废拒绝。
        if (repository.hasEntitlementEntryInOtherSession(entitlement.id(), sessionId)) {
            throw ApiException.conflict(
                    "ENTRY_PASS_PAST_SESSION_VOID", "入场凭证已失效：已在上一场次入场");
        }
        // 本场次首入（且从未入过任何场次）→ 建入场记录（并发唯一键：若并发另一路抢先插入本场次记录，本路得 false=改判二次入场放行）。
        if (!repository.recordEntitlementEntry(entitlement.id(), sessionId, now)) {
            VerificationRecord reentry = repository.saveVerification(sessionVerificationRecord(
                    entitlement, request, credential, sourceType, clientTaskId, windowValid, signatureValid, now,
                    "session_reentry"));
            return new VerificationResponse(reentry.id(), reentry.verificationNo(), reentry.status(), reentry.resultReason());
        }
        return null; // 首入 → 调用方 fall-through 正常消耗一次。
    }

    /** 批3-2：场次入场"放行不消耗"的 success 核销记录（settlement_price 为 null，不落新结算收入）。 */
    private VerificationRecord sessionVerificationRecord(
            IssuedEntitlementRecord entitlement,
            com.complex.platform.ticketing.dto.VerificationRequest request,
            TicketCredentialRecord credential,
            String sourceType,
            String clientTaskId,
            Boolean windowValid,
            Boolean signatureValid,
            Instant now,
            String resultReason) {
        return new VerificationRecord(
                "ver_" + UUID.randomUUID().toString().replace("-", ""),
                "V" + System.currentTimeMillis() + UUID.randomUUID().toString().substring(0, 4).toUpperCase(Locale.ROOT),
                entitlement.id(),
                entitlement.entitlementCode(),
                requireText(request.credentialType(), "credential_type"),
                verificationPayload(request.credentialPayload(), credential),
                requireText(request.deviceId(), "device_id"),
                requireText(request.pointId(), "point_id"),
                "success",
                resultReason,
                sourceType,
                clientTaskId,
                now,
                credential == null ? null : credential.nonce(),
                null,
                entitlement.merchantId(),
                windowValid,
                signatureValid,
                entitlement.numPeople(),
                null,
                null,
                null,
                // 放行不消耗：不落结算价（本场次首入已在正常消耗路径落过一次，二次进出不再重复计收入）。
                null);
    }

    /**
     * 结算重构批3-3(PRD §6.3)：游乐「当天无限」核销判定(consumption_window=unlimited_in_day)。
     * 口径(2026-07-04 用户拍板)：每次核销激活「一个整天无限」——每自然日首刷消耗一次(扣次+落当天结算价+积分/结算事件);
     * 同一权益当天再刷判「已激活」放行、不重复扣次不重复计费;跨自然日=新的一天再消耗一次(从剩余次数再扣)。
     * <ul>
     *   <li>当天已激活(day_activations 有本权益本 usage_date 记录) → 放行【不消耗】：落 success/day_replay 记录
     *       (不 atomicUseEntitlement、不落结算价、不发积分/结算事件),返回 response(调用方短路)。</li>
     *   <li>当天未激活且剩余 > 0 → INSERT ON CONFLICT DO NOTHING：真插(rows>0)→ 返回 null → 调用方 fall-through 正常消耗一次;
     *       并发抢输(rows=0)→ 放行不消耗(落 day_replay)。</li>
     *   <li>当天未激活且剩余 = 0 → 不插激活(不留孤儿放行位)、返回 null → fall-through → atomicUseEntitlement 失败
     *       → ENTITLEMENT_USED_UP。单人票 total=1 次日即此路(跨日作废);多次票 total=N 天天各扣一次、扣尽后此路。</li>
     * </ul>
     * ponytail：不做跨日作废报错——跨日=新自然日再消耗,单人靠 total=1 自然 used_up、多次靠 total=N 保留,复用现有次数模型。
     * 自然日用系统默认时区落墙钟本地日(与批3-2 一致);若日后按各 venue 独立时区,在此换算即可,接口不变。
     */
    private VerificationResponse verifyUnlimitedInDay(
            IssuedEntitlementRecord entitlement,
            com.complex.platform.ticketing.dto.VerificationRequest request,
            TicketCredentialRecord credential,
            String sourceType,
            String clientTaskId,
            Boolean windowValid,
            Boolean signatureValid,
            Instant now) {
        java.time.LocalDate usageDate = now.atZone(java.time.ZoneId.systemDefault()).toLocalDate();
        // 当天已激活 → 放行不消耗。
        if (repository.hasEntitlementDayActivation(entitlement.id(), usageDate)) {
            return saveDayReplay(entitlement, request, credential, sourceType, clientTaskId, windowValid, signatureValid, now);
        }
        // 当天未激活但剩余为 0 → 不插激活(避免落孤儿放行位使已尽权益当天再被放行),fall-through 让 atomicUseEntitlement 报 used_up。
        if (entitlement.remainingTimes() <= 0) {
            return null;
        }
        // 当天首刷:唯一键(entitlement_id,usage_date)防并发。真插=本自然日首刷 → fall-through 正常消耗一次;
        // 并发另一路抢先插=本路 false → 放行不消耗(与"当天已激活"同)。
        if (!repository.recordEntitlementDayActivation(entitlement.id(), usageDate, now)) {
            return saveDayReplay(entitlement, request, credential, sourceType, clientTaskId, windowValid, signatureValid, now);
        }
        return null; // 当天首刷 → 调用方 fall-through 正常消耗一次。
    }

    /** 批3-3：当天无限"放行不消耗"的 success 核销记录(settlement_price 为 null,不落新结算收入)。 */
    private VerificationResponse saveDayReplay(
            IssuedEntitlementRecord entitlement,
            com.complex.platform.ticketing.dto.VerificationRequest request,
            TicketCredentialRecord credential,
            String sourceType,
            String clientTaskId,
            Boolean windowValid,
            Boolean signatureValid,
            Instant now) {
        VerificationRecord replay = repository.saveVerification(sessionVerificationRecord(
                entitlement, request, credential, sourceType, clientTaskId, windowValid, signatureValid, now,
                DAY_REPLAY_REASON));
        return new VerificationResponse(replay.id(), replay.verificationNo(), replay.status(), replay.resultReason());
    }

    /**
     * S5：该权益的提供方商户——发放时定格的值，票面上写着「这杯酒是哪家吧请的」。
     * 单店票出票会把酒吧写进 bar_id，通票走模板归属商户；两者按 AUD-076/绑定校验本就一致，取先有的那个。
     */
    private static String providerMerchantId(IssuedEntitlementRecord entitlement) {
        return entitlement.barId() != null ? entitlement.barId() : entitlement.merchantId();
    }

    /**
     * 第十八批 Q 段 148-R1（ENUM:55「同一酒吧商户，客人须先核销这家酒吧的入场权益、再核销这家酒吧的酒水（赠饮）权益，不能跳过入场直接核酒水；
     * 未先核入场即核酒水一律拒绝。……在 A 店核销入场不影响在 B、C 店另行核销各自的入场权益。」；BSM:780「……仅限当场消耗……酒吧仍按每家酒吧配置」）：
     * 同一张票、同一人份、这家酒吧（提供方商户）的入场权益须在这家酒吧本营业日内核销成功；已冲正的不算。
     * 第十八批 S 段 165-R1（BSM:800「该窗口内票面附带的各项权益（酒水、各酒吧入场等）按完整一份配足、完整可用，但仅限当场消耗……
     * 后续场次的附带权益也不得提前到当前场次使用。」）：「当场」同上＝这家酒吧本营业日；「一份」按 TK-10 单次份口径（PRD §8.3.3：
     * 多次票按这家酒吧入场次数折算、至少 1，与 AmusementFaultCompensationService 完整补发同式；补偿补发行本身就是一个次份，取它的全部次数）。
     * 本营业日内该赠饮核销成功（已冲正的不算）已达一份即拒绝。
     */
    private void requireBarEntryVerified(IssuedEntitlementRecord entitlement, Instant now) {
        String provider = providerMerchantId(entitlement);
        Instant since = businessDays.start(null, provider, businessDays.businessDate(null, provider, now));
        if (!repository.hasVerifiedBarEntrySince(entitlement.parentTicketId(), entitlement.slotIndex(), provider, since)) {
            throw ApiException.conflict("BAR_ENTRY_NOT_VERIFIED", "须先核销这家酒吧的入场权益，再核销酒水（赠饮）权益");
        }
        int share = entitlement.totalTimes();
        if (entitlement.compensationItemId() == null) {
            int entries = repository.maxBarEntryTotalTimes(entitlement.parentTicketId(), entitlement.slotIndex(), provider);
            share = entries <= 1 ? entitlement.totalTimes() : Math.max(1, entitlement.totalTimes() / entries);
        }
        if (repository.countSuccessfulVerificationsSince(entitlement.id(), since) >= share) {
            throw ApiException.conflict("GIFT_DRINK_SESSION_SHARE_USED_UP", "本场次这家酒吧的酒水（赠饮）已按票面一份用完，之后场次的份额不能提前使用");
        }
    }

    /**
     * 第十八批 X 段第 197 条 197-R1（BSM:800「该票所含的各项权益（各酒吧入场、酒水赠饮、游乐、餐饮券、零售券等），只能在完成检票环节所在的那一个
     * 场次内核销」「该窗口内票面附带的各项权益（酒水、各酒吧入场等）按完整一份配足、完整可用，但仅限当场消耗……后续场次的附带权益也不得提前到当前场次使用。」；
     * BSM:780「其中『当天』『每天』一律按营业日计算……按综合体分别配置」）：票内餐饮、零售券（专属直付）须同票同人份在本场（订单综合体本营业日，
     * 无订单取出厂起点）已有入场类核销成功（已冲正的不算；同 SettlementExpiryJob 有入场的营业日口径）；「一份」同 165-R1（总次数 ÷ 入场次数、
     * 至少 1，补偿补发行取它的全部次数），本场该券核销成功已达一份即拒绝。label＝报错里的权益称谓（第十八批 AH 段 219-R1 游乐共用）。
     */
    private void requireSessionCheckedIn(IssuedEntitlementRecord entitlement, Instant now, String label) {
        Instant since = sessionStart(entitlement, now);
        if (!repository.hasVerifiedEntrySince(entitlement.parentTicketId(), entitlement.slotIndex(), since)) {
            throw ApiException.conflict("ENTITLEMENT_SESSION_NOT_CHECKED_IN", "须先完成本场次检票入场，才能核销票内的" + label);
        }
        int share = entitlement.totalTimes();
        if (entitlement.compensationItemId() == null) {
            int visits = repository.maxEntryTotalTimes(entitlement.parentTicketId(), entitlement.slotIndex());
            share = visits <= 1 ? entitlement.totalTimes() : Math.max(1, entitlement.totalTimes() / visits);
        }
        if (repository.countSuccessfulVerificationsSince(entitlement.id(), since) >= share) {
            throw ApiException.conflict("ENTITLEMENT_SESSION_SHARE_USED_UP", "本场次的" + label + "已按票面一份用完，之后场次的份额不能提前使用");
        }
    }

    /**
     * 第十八批 AH 段第 219 条 219-R1（BSM:800「该票所含的各项权益（各酒吧入场、酒水赠饮、游乐、餐饮券、零售券等），只能在完成检票环节所在的那一个场次内核销」
     * 「后续场次的附带权益也不得提前到当前场次使用」；ENUM:46「该窗口内附带权益按完整一份配足、仅限当场消耗」）：票内游乐同 197-R1 餐饮——本场已检票、
     * 本场只能用一份（总次数 ÷ 同人份入场次数）。无父票或同人份没有检票类权益（纯游乐票，首次游乐即开场次）不加闸。游乐消费回调扣次前调用。
     */
    void requireAmusementSessionShare(IssuedEntitlementRecord entitlement, Instant now) {
        if (entitlement.parentTicketId() == null
                || repository.maxEntryTotalTimes(entitlement.parentTicketId(), entitlement.slotIndex()) == 0) {
            return;
        }
        requireSessionCheckedIn(entitlement, now, "游乐");
    }

    /** 订单锁定的综合体；无订单为 null（按出厂营业日）。 */
    private String orderProject(IssuedEntitlementRecord entitlement) {
        return Optional.ofNullable(entitlement.orderId()).flatMap(repository::findTicketOrderById)
                .map(TicketOrderRecord::projectId).orElse(null);
    }

    /** 本场起点：订单综合体本营业日起始时刻（无订单取出厂起点）。 */
    private Instant sessionStart(IssuedEntitlementRecord entitlement, Instant now) {
        String project = orderProject(entitlement);
        return businessDays.start(project, null, businessDays.businessDate(project, null, now));
    }

    /**
     * 第十八批 AH 段 239-R1（ENUM:46「一经完成检票环节……该票即绑定至当前场次，其全部权益的可用窗口收窄为该场次」；BSM:778「同一场次内不同人可在不同时间
     * 分别入场」）：同父票任一人份本场（订单综合体本营业日）已有入场类核销成功。无父票为 false。到期作废作业（TicketingService）同口径。
     */
    boolean ticketCheckedInThisSession(IssuedEntitlementRecord entitlement, Instant now) {
        return entitlement.parentTicketId() != null
                && repository.hasVerifiedTicketEntrySince(entitlement.parentTicketId(), sessionStart(entitlement, now));
    }

    /** 239-R1：票面有效期已过且本票本场未检票——有效期只拦开新场次。 */
    private boolean expiredForNewSession(IssuedEntitlementRecord entitlement, Instant now) {
        return entitlement.validTo() != null && now.isAfter(entitlement.validTo()) && !ticketCheckedInThisSession(entitlement, now);
    }

    /**
     * S6：该权益的成本承担方——查它所属票种上同模板的 binding 配置（{@code ticket_type_entitlements.cost_bearer}）。
     * 查不到 binding（direct 出票等无票面来源）回退 platform_funded（=改造前唯一行为）。
     * ponytail: 读当下票面配置而非发放时快照——运营中途改承担方会影响未兑付赠品的结算口径，
     * 需要「已发放不追溯」时把 cost_bearer 复制进 issued_entitlements 即可。
     */
    private String costBearer(IssuedEntitlementRecord entitlement) {
        if (entitlement.ticketTypeId() == null) {
            return TicketTypeEntitlementRecord.COST_BEARER_PLATFORM_FUNDED;
        }
        for (TicketTypeEntitlementRecord binding : repository.listTicketTypeEntitlements(entitlement.ticketTypeId())) {
            if (binding.entitlementTemplateId().equals(entitlement.entitlementTemplateId())) {
                return binding.costBearer();
            }
        }
        return TicketTypeEntitlementRecord.COST_BEARER_PLATFORM_FUNDED;
    }

    /**
     * S5 K16 跨提供方核销守卫（业务不变量，<b>不是</b>权限）：
     * 「A 酒吧的赠酒只能在 A 酒吧核销，不能拿到其他酒吧核销」（业务 HTML §通票赠酒按酒吧分配）。
     *
     * <p>为什么必须与角色无关：这条是给酒吧店长看的账——B 吧的机器核掉了 A 吧的赠酒，月底 A 吧的成本
     * 记在 B 吧头上，两家都对不平。平台管理员用平台账号核也一样错，所以平台 scope 同样受约束
     * （{@code enforceMerchantScope} 对空 scope 放行，那是权限层，管不了这件事）。
     *
     * <p>核销上下文 = 核销设备绑定的商户。设备没绑商户就说不清这杯酒是在哪家核的 → 一律拒绝（fail-closed），
     * 让运营先去把设备归属配好，而不是先记一笔说不清的账。
     */
    private void enforceProviderMerchantMatch(IssuedEntitlementRecord entitlement, VerificationRequest request) {
        if (!InternalSettlementPriceResolver.providerRedeemed(
                entitlement.entitlementType(), entitlement.entitlementKind(), entitlement.exclusiveMerchantId())) {
            return; // 入场/游乐等非「到提供方兑付」类权益不受此约束。
        }
        String provider = providerMerchantId(entitlement);
        if (provider == null) {
            throw ApiException.conflict("ENTITLEMENT_PROVIDER_UNRESOLVED",
                    "该赠送权益未绑定提供方商户，无法核销");
        }
        String context = repository
                .findTerminalDeviceMerchantId(trimToNull(request == null ? null : request.deviceId()))
                .orElse(null);
        if (context == null) {
            throw ApiException.conflict("VERIFY_DEVICE_MERCHANT_UNRESOLVED",
                    "核销设备未绑定商户，无法判定本次核销发生在哪家门店");
        }
        if (!provider.equals(context)) {
            throw ApiException.conflict("ENTITLEMENT_PROVIDER_MISMATCH",
                    "该权益只能在发放它的商户核销");
        }
    }

    /**
     * 核销时判定该次结算价（分）。S5 起分两条口径，<b>各按各的性质取值，绝不互相回退</b>：
     * <ul>
     *   <li><b>提供方兑付类（逐项赠送权益）</b>：成本一律走 {@link InternalSettlementPriceResolver}
     *       （提供方商品内部结算价 → 模板签约内部结算价）；取不到就 <b>fail-closed</b> 拒绝核销，
     *       不再静默回退票面价——业务 HTML 明写「票面原价与内部结算价两者不可混用」，回退会让预扣基数
     *       悄悄用成售价，账面平、钱全错。</li>
     *   <li><b>其余（入场/游乐等）</b>：票面价即分账基准、本就不是成本口径，维持现状（虚拟取签约单价、
     *       否则回退 value_amount_cent），逐分不变。</li>
     * </ul>
     * 第十八批 AI 段 236-R1：连同所用目录行（＝审批版本）一起返回；非目录取价（商户让利 0、票面价）版本为空，没有票面价时返回 null。
     */
    private InternalSettlementPriceResolver.VersionedPrice resolveSettlementPrice(IssuedEntitlementRecord entitlement) {
        if (InternalSettlementPriceResolver.providerRedeemed(
                entitlement.entitlementType(), entitlement.entitlementKind(), entitlement.exclusiveMerchantId())) {
            // 第十八批 S 段 156-R1（BSM:751「商户让利的零元免费权益不结算」，BSM:1689 同义）：专属直付的餐饮、零售权益
            //   成本承担方为商户让利型 → 结算价 0、不查目录（不结算就不需要内部结算价，未配目录价也不拒核销）。
            //   赠饮没有专属商户，商户让利由 BarGiftConsumer 不挂应付，不走这里。
            if (entitlement.exclusiveMerchantId() != null
                    && TicketTypeEntitlementRecord.COST_BEARER_MERCHANT_CONCESSION.equals(costBearer(entitlement))) {
                return new InternalSettlementPriceResolver.VersionedPrice(0L, null);
            }
            // 批10/E:两支取价统一收口目录——商品支经商品的目录引用,餐饮/零售支经模板的目录引用;
            // 核销时固化的即「当时的目录生效价」(改价转正只影响此后核销,已核销流水一分不动)。
            EntitlementTemplateRecord template = repository
                    .findEntitlementTemplateById(entitlement.entitlementTemplateId()).orElse(null);
            return priceResolver.requireVersioned(
                    template == null ? null : template.barItemRef(),
                    providerMerchantId(entitlement),
                    template == null ? null : template.catalogItemCode());
        }
        if (KIND_VIRTUAL.equals(entitlement.entitlementKind()) && entitlement.agreementPriceCent() != null) {
            return new InternalSettlementPriceResolver.VersionedPrice(entitlement.agreementPriceCent(), null);
        }
        return entitlement.valueAmountCent() == null ? null
                : new InternalSettlementPriceResolver.VersionedPrice(entitlement.valueAmountCent(), null);
    }

    /**
     * 跨模块闭环②a：核销前置 MDM 高风险门控。
     * device_id 在核销主链为必填（在线核销设备 deviceId），故正常路径必有设备标识。
     * mdmService 未注入（兼容构造，mdmService=null）或 device 缺失时安全跳过（不伪造假值），其余情形委托
     * {@link MdmService#requireManagedForHighRiskAction}：开关开+未纳管硬拒绝；blocked/lost 设备无论开关均硬拒绝。
     */
    private void requireManagedDeviceForVerification(VerificationRequest request) {
        if (mdmService == null) {
            return;
        }
        String deviceId = trimToNull(request == null ? null : request.deviceId());
        if (deviceId == null) {
            return;
        }
        // 第十八批 S 段第 166 条：核销请求带的是设备台账行 id（terminal_devices.id），纳管状态按设备号（device_id 列）记，先换成设备号再查。
        mdmService.requireManagedForHighRiskAction(
                repository.findTerminalDeviceCode(deviceId).orElse(deviceId), VERIFY_ACTION_TYPE);
    }

    private IssuedEntitlementRecord entitlementByCredential(VerificationRequest request) {
        String entitlementCode = requireText(request == null ? null : request.credentialPayload(), "credential_payload");
        if (entitlementCode.startsWith("cred_")) {
            TicketCredentialRecord credential = credentialByPayload(entitlementCode)
                    .orElseThrow(() -> ApiException.notFound("CREDENTIAL_NOT_FOUND", "核销凭证不存在或已失效"));
            return repository.findIssuedEntitlementById(credential.entitlementId())
                    .orElseThrow(() -> ApiException.notFound("ENTITLEMENT_NOT_FOUND", "权益不存在或已被删除"));
        }
        return repository.findIssuedEntitlementByCode(entitlementCode)
                .orElseThrow(() -> ApiException.notFound("ENTITLEMENT_NOT_FOUND", "权益不存在或已被删除"));
    }

    private Optional<TicketCredentialRecord> credentialByPayload(String credentialPayload) {
        String payload = requireText(credentialPayload, "credential_payload");
        if (!payload.startsWith("cred_")) {
            return Optional.empty();
        }
        TicketCredentialRecord credential = repository.findTicketCredentialByToken(payload)
                .orElseThrow(() -> ApiException.notFound("CREDENTIAL_NOT_FOUND", "核销凭证不存在或已失效"));
        if (!"active".equals(credential.status()) || credential.expiresAt().isBefore(Instant.now())) {
            throw ApiException.conflict("CREDENTIAL_EXPIRED", "核销凭证已过期，请刷新后重试");
        }
        return Optional.of(credential);
    }

    /**
     * P1 清单#19：核销专用动态凭证解析——与 {@link #credentialByPayload} 不同，过窗口/已消费不在此抛异常，
     * 而是返回凭证本体，交由 {@code verifyEntitlement} 用 {@link #isCredentialWindowValid} 真实判定 window_valid，
     * 过窗口落 status=failed/result_reason=window_expired 可追溯。非动态凭证（不以 cred_ 开头）返回空。
     */
    private Optional<TicketCredentialRecord> credentialForVerification(String credentialPayload) {
        String payload = requireText(credentialPayload, "credential_payload");
        if (!payload.startsWith("cred_")) {
            return Optional.empty();
        }
        return Optional.of(repository.findTicketCredentialByToken(payload)
                .orElseThrow(() -> ApiException.notFound("CREDENTIAL_NOT_FOUND", "核销凭证不存在或已失效")));
    }

    /**
     * P1 清单#19：二维码刷新窗口真实判定。窗口 = [window_started_at, window_started_at + refresh_interval_seconds]；
     * 凭证须 active 且当前时间未越过窗口末端（含等于末端为有效）。越窗口（如离线截图重放旧 token）即 false。
     */
    private boolean isCredentialWindowValid(TicketCredentialRecord credential, Instant now) {
        if (!"active".equals(credential.status())) {
            return false;
        }
        Instant windowStart = credential.windowStartedAt() != null
                ? credential.windowStartedAt()
                : credential.issuedAt();
        Instant windowEnd = windowStart.plusSeconds(credential.refreshIntervalSeconds());
        return !now.isAfter(windowEnd);
    }

    /**
     * P0-3/X-01 校验动态凭证 HMAC 签名。返回 null=不适用/不强制（非动态凭证、存量未签名凭证、或 signer 未注入的兼容测试）；
     * 否则按签发时相同的规范串重算并常量时间比对，返回 true/false。返回 false 时核销端落 failed/signature_invalid 拒绝。
     */
    private Boolean credentialSignatureValid(TicketCredentialRecord credential, String presentedToken) {
        if (credential == null || credentialSigner == null) {
            return null;
        }
        String signature = credential.signatureValue();
        if (signature == null || signature.isBlank()) {
            // B2⑦ 门票 HMAC 对存量码强制：signer 已注入=生产签发一律带防伪签名；动态凭证却无签名
            // =存量未签名码（早已过秒级窗口）或被剥离签名的伪造码 → 拒绝核销（不再放行向后兼容）。
            return Boolean.FALSE;
        }
        // 数据库只保存token散列；用已匹配该散列的本次出示原文验签，不恢复持久化明文。
        String canonical = credentialSigner.canonical(
                presentedToken,
                credential.entitlementId(),
                credential.nonce(),
                credential.windowStartedAt(),
                credential.expiresAt());
        return credentialSigner.matches(canonical, signature);
    }

    private String verificationPayload(String credentialPayload, TicketCredentialRecord credential) {
        String payload = requireText(credentialPayload, "credential_payload");
        if (credential == null) {
            return payload;
        }
        return "sha256:" + hash(payload);
    }

    private TicketCredentialResponse toCredentialResponse(TicketCredentialRecord credential) {
        return new TicketCredentialResponse(
                credential.id(),
                credential.entitlementId(),
                credential.orderId(),
                credential.credentialToken(),
                credential.credentialType(),
                credential.issuedAt(),
                credential.expiresAt(),
                credential.refreshedCount()
        );
    }

    private String hash(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception exception) {
            throw new IllegalStateException("credential hashing unavailable", exception);
        }
    }
}
