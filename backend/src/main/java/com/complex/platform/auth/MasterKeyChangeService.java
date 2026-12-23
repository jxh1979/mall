// 文件版本：V0.01
package com.complex.platform.auth;

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.auth.JdbcMasterKeyRepository.Change;
import com.complex.platform.auth.JdbcMasterKeyRepository.Holder;
import com.complex.platform.auth.JdbcMasterKeyRepository.Recovery;
import com.complex.platform.auth.JdbcMasterKeyRepository.RegisteredKey;
import com.complex.platform.auth.JdbcMasterKeyRepository.Status;
import com.complex.platform.auth.ServerUsbKey.KeyProof;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.ratelimit.RateLimitProperties;
import com.complex.platform.common.ratelimit.RateLimiter;
import com.complex.platform.customer.CustomerOtpVerifier;
import com.complex.platform.entry.FaceVerificationPort;
import com.complex.platform.entry.FaceVerificationResult;
import com.complex.platform.evidence.AuditEventService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BiConsumer;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 最高权限钥匙的更换、移交、登记预留信息、遗失恢复与更新提醒（第十八批 ES 段第 750、751、752 条，PGM:868）。
 *
 * <p>更换、移交：持有效旧钥匙插盘授权，一次提交办完——旧钥匙签本次挑战、做新盘、当面验证四项、启用，旧钥匙同时失效。没有「已授权待启用」的中间状态，
 * 验证不过时库里什么都不改。新盘插在服务器上由 {@link ServerUsbKey} 当场做，插在操作员电脑上由网页做好带三样来，两种走同一段核验。
 * <p>四项功能用同一把钥匙、同一个验签方法：新钥匙签得对，破窗登录、留痕清理、逐笔放行可用；盘上业务密钥与服务器正在用的一致，密钥托管可用。
 * <p>业务密钥全文与摘要不写日志、不留痕、不回给前端；预留手机号、人脸照只存密文，不提供查看接口。
 */
@Service
public class MasterKeyChangeService {

    private static final Logger log = LoggerFactory.getLogger(MasterKeyChangeService.class);
    private static final String ACTION = "master-key-change";
    private static final String PERMISSION = "auth.master";
    private static final String BUSINESS_TYPE = "master_key_change";
    private static final String OTP_SCENE_PREFIX = "master_key.recovery:";
    private static final String FACE_NOTICE_VERSION = "master_key_face_notice_v1";
    private static final String FACE_CONSENT_SCOPE = "master_key_recovery";
    // 预留信息全系统一行、换人即覆盖，每次采集人脸的同意要另外留痕（BSM:844、890）。
    private static final Map<String, Object> CONSENT = Map.of("consent_version", FACE_NOTICE_VERSION, "consent_scope", FACE_CONSENT_SCOPE);
    private static final int MAX_PHOTO_BASE64_CHARS = 14_000_000;
    // 恢复不登录也能办，核验通过起按最高权限本人记操作人。
    private static final AccessActor MASTER = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME,
            SessionIssuer.MASTER_ACCOUNT_TYPE, "platform-company", null, "active");

    /** 与 ops/keyvault/keys.list 同一份名单、同一顺序：后端拼出的业务密钥全文要与盘上 keystore.env 逐字节相同。 */
    static final List<String> KEYSTORE_KEYS = List.of("COMPLEX_KEYVAULT_PII_KEY", "COMPLEX_KEYVAULT_PII_INDEX_KEY",
            "COMPLEX_TICKET_SIGNING_SECRET", "COMPLEX_BAR_INVITATION_SIGNING_SECRET", "COMPLEX_WECOM_WEBHOOK_SIGNING_SECRET",
            "COMPLEX_EXPORT_PASSWORD_SECRET");

    private final AuthorizationService authorization;
    private final MasterAuthorityService master;
    private final JdbcMasterKeyRepository keys;
    private final ServerUsbKey serverUsb;
    private final SessionIssuer sessionIssuer;
    private final CustomerOtpVerifier otp;
    private final FaceVerificationPort face;
    private final RateLimiter rateLimiter;
    private final RateLimitProperties rateLimits;
    private final AuditEventService audit;
    private final Environment environment;
    private final TransactionTemplate tx;
    private final SecureRandom random = new SecureRandom();
    // 两次更换叠着做，后一次会把刚启用的新盘改写掉，两张盘都进不去。
    // shortcut: 进程内的锁只管单台后端，多台部署时改成库里的锁。
    private final ReentrantLock changing = new ReentrantLock();
    Clock clock = Clock.systemUTC();

    public MasterKeyChangeService(AuthorizationService authorization, MasterAuthorityService master, JdbcMasterKeyRepository keys,
                                  ServerUsbKey serverUsb, SessionIssuer sessionIssuer, CustomerOtpVerifier otp, FaceVerificationPort face,
                                  RateLimiter rateLimiter, RateLimitProperties rateLimits, AuditEventService audit,
                                  Environment environment, PlatformTransactionManager transactions) {
        this.authorization = authorization;
        this.master = master;
        this.keys = keys;
        this.serverUsb = serverUsb;
        this.sessionIssuer = sessionIssuer;
        this.otp = otp;
        this.face = face;
        this.rateLimiter = rateLimiter;
        this.rateLimits = rateLimits;
        this.audit = audit;
        this.environment = environment;
        this.tx = new TransactionTemplate(transactions);
    }

    public record KeyView(ActiveKey activeKey, HolderView holder, Reminder reminder, List<Change> changes) {
    }

    public record ActiveKey(String fingerprint, Instant activatedAt) {
    }

    public record HolderView(boolean registered, Instant registeredAt) {
    }

    public record Reminder(Integer days, Integer minDays, Integer maxDays, boolean due, long activeDays) {
    }

    public record Challenge(String challenge, Instant expiresAt) {
    }

    public record ChangeRequest(String changeType, String challenge, String signature, KeyProof newKey,
                                String holderPhone, String holderFacePhoto, Boolean faceConsentAccepted) {
    }

    public record ChangeResult(String id, String status, String newFingerprint) {
    }

    public record RecoveryResult(String id, String status, String frozenReason, String verifyCode) {
    }

    /** 当前钥匙、预留信息登记状态（不含手机号和照片）、提醒参数与全部办理记录。 */
    public KeyView view() {
        requireMaster();
        Status status = keys.status();
        return new KeyView(new ActiveKey(status.fingerprint(), status.activatedAt()),
                new HolderView(status.holderRegisteredAt() != null, status.holderRegisteredAt()), reminder(status), keys.changes());
    }

    // ---- 更换、移交、登记预留信息（第 750 条） ----

    public Challenge issueChallenge(String changeType) {
        requireMaster();
        requireChangeType(changeType);
        var issued = master.issueActionChallenge(SessionIssuer.MASTER_USER_ID, ACTION,
                scopeDigest(changeType, master.requireEnabled().fingerprint()));
        return new Challenge(issued.challenge(), issued.expiresAt());
    }

    public ChangeResult change(ChangeRequest request) {
        requireMaster();
        String type = requireChangeType(request.changeType());
        String oldUsbAt = MasterAuthorityService.usbAt(request.signature());
        // 安全线，不能只靠网页拦：收了，别人就能趁旧盘插在服务器上，从网上带一把自己的钥匙进来换掉这把。
        if ("server".equals(oldUsbAt) && request.newKey() != null) {
            throw invalid("新 U 盘插在电脑上时，旧 U 盘也要插在电脑上");
        }
        Holder holder = "replace".equals(type) ? null : requireHolder(request);
        String keystore = "holder_update".equals(type) ? null : runningKeystore();
        return exclusively(() -> {
            String oldFingerprint = master.requireEnabled().fingerprint();
            master.verifyAction(SessionIssuer.MASTER_USER_ID, ACTION, scopeDigest(type, oldFingerprint), request.challenge(), request.signature());
            String id = newId();
            if (keystore == null) {
                return updateHolder(id, holder, oldFingerprint);
            }
            KeyProof proof = request.newKey() != null ? request.newKey() : makeOnServer(oldFingerprint, request.challenge(), keystore);
            Map<String, Object> trace = new HashMap<>(holder == null ? Map.of() : CONSENT);
            trace.putAll(Map.of("change_type", type, "old_usb_at", oldUsbAt, "new_usb_at", request.newKey() != null ? "browser" : "server"));
            return activate(id, oldFingerprint, request.challenge(), keystore, proof, trace, (newFingerprint, now) -> {
                if (holder != null) {
                    keys.saveHolder(holder, FACE_NOTICE_VERSION, FACE_CONSENT_SCOPE, now);
                }
                keys.insertChange(id, type, "activated", oldFingerprint, newFingerprint, null, null, now);
            });
        });
    }

    private ChangeResult updateHolder(String id, Holder holder, String fingerprint) {
        tx.executeWithoutResult(status -> {
            Instant now = clock.instant();
            keys.saveHolder(holder, FACE_NOTICE_VERSION, FACE_CONSENT_SCOPE, now);
            keys.insertChange(id, "holder_update", "activated", fingerprint, null, null, null, now);
            audit.recordSuccess("auth.master.key_holder_updated", PERMISSION, BUSINESS_TYPE, id, null, null,
                    Map.of("key_fingerprint", fingerprint, "consent_version", FACE_NOTICE_VERSION, "consent_scope", FACE_CONSENT_SCOPE));
        });
        return new ChangeResult(id, "activated", null);
    }

    private KeyProof makeOnServer(String oldFingerprint, String text, String keystore) {
        try {
            return serverUsb.make(oldFingerprint, text, keystore);
        } catch (ApiException exception) {
            throw rejected(exception.code(), exception);
        }
    }

    /** 新钥匙验过才启用，旧钥匙同时失效、已登录的最高权限会话全部退出；更换、移交与遗失恢复共用。saveRecord 收新指纹与启用时间，落办理单。 */
    private ChangeResult activate(String id, String oldFingerprint, String text, String keystore, KeyProof proof,
                                  Map<String, Object> trace, BiConsumer<String, Instant> saveRecord) {
        PublicKey key = verifyNewKey(proof, text, keystore);
        String newFingerprint = MasterAuthorityService.fingerprint(key);
        tx.executeWithoutResult(status -> {
            Instant now = clock.instant();
            if (!keys.retire(oldFingerprint, now)) {
                throw alreadyChanged();
            }
            keys.activate(new RegisteredKey(Base64.getEncoder().encodeToString(key.getEncoded()), newFingerprint), now);
            saveRecord.accept(newFingerprint, now);
            sessionIssuer.revokeOutstandingMasterSessions();
            Map<String, Object> metadata = new HashMap<>(trace);
            metadata.putAll(Map.of("old_fingerprint", oldFingerprint, "new_fingerprint", newFingerprint,
                    "verified", "密钥托管、破窗登录、留痕清理、逐笔放行"));
            audit.recordSuccess("auth.master.key_changed", PERMISSION, BUSINESS_TYPE, id, null, null, metadata, MASTER);
        });
        return new ChangeResult(id, "activated", newFingerprint);
    }

    /** 当面验证：四项功能全部可用才返回新公钥，任一不过写明是哪几项。 */
    private PublicKey verifyNewKey(KeyProof proof, String text, String keystore) {
        PublicKey key = MasterAuthorityService.parsePublicKey(proof.publicKey());
        if (key != null && keys.isRegistered(MasterAuthorityService.fingerprint(key))) {
            throw rejected("KEY_ALREADY_REGISTERED", ApiException.conflict("MASTER_KEY_ALREADY_USED",
                    "这把钥匙以前登记过，不能再当新钥匙；请在新 U 盘上重新做一把"));
        }
        if (key == null || !MasterAuthorityService.verifySignature(key, text, proof.signature())) {
            throw rejected("SIGNATURE_MISMATCH", ApiException.forbidden("MASTER_KEY_VERIFY_FAILED",
                    "新钥匙没有通过当面验证：破窗登录、留痕清理、逐笔放行不可用；新钥匙不启用，旧钥匙仍然有效"));
        }
        if (!sha256(keystore).equals(proof.keystoreDigest())) {
            throw rejected("KEYSTORE_MISMATCH", ApiException.forbidden("MASTER_KEY_VERIFY_FAILED",
                    "新钥匙没有通过当面验证：密钥托管不可用，盘里的业务密钥与服务器正在用的不一致；新钥匙不启用，旧钥匙仍然有效。"
                            + "请把新 U 盘插到服务器上再办"));
        }
        return key;
    }

    private ApiException rejected(String reason, ApiException exception) {
        audit.recordFailure("auth.master.key_verify_failed", PERMISSION, BUSINESS_TYPE, null, null, null, reason);
        return exception;
    }

    /** 服务器正在用的业务密钥全文，写法与 generate-keystore.sh 相同；不从配置文件抄（同一台机器上的配置文件可能不止一份）。 */
    private String runningKeystore() {
        StringBuilder text = new StringBuilder();
        for (String name : KEYSTORE_KEYS) {
            String value = environment.getProperty(name);
            if (value == null || value.isBlank()) {
                log.error("[master-authority] 运行配置里缺业务密钥 {}，不能做新的最高权限钥匙", name);
                throw ApiException.conflict("MASTER_KEY_VERIFY_FAILED", "服务器运行配置里缺业务密钥，请联系 IT");
            }
            text.append(name).append('=').append(value).append('\n');
        }
        return text.toString();
    }

    private <T> T exclusively(Supplier<T> work) {
        if (!changing.tryLock()) {
            throw ApiException.conflict("MASTER_KEY_CHANGE_CONFLICT", "正在办理，请等结果出来再点");
        }
        try {
            return work.get();
        } finally {
            changing.unlock();
        }
    }

    // ---- 遗失或损坏恢复（第 751 条）：公开入口，没有钥匙登不进去 ----

    /** 发起：没有预留登记、人脸或短信通道不可用的当场冻结；否则发短信到预留手机号，等双项核验。 */
    public RecoveryResult startRecovery(String oldKeyCondition, String sourceKey) {
        master.enforceRateLimit("recovery_start", sourceKey);
        if (!"lost".equals(oldKeyCondition) && !"damaged".equals(oldKeyCondition)) {
            throw invalid("请选择钥匙是丢了还是坏了");
        }
        String oldFingerprint = master.requireEnabled().fingerprint();
        String id = newId();
        String frozen = requestCode(id);
        String recoveryStatus = frozen == null ? "verifying" : "frozen";
        tx.executeWithoutResult(status -> {
            keys.insertChange(id, "recovery", recoveryStatus, oldFingerprint, null, oldKeyCondition, frozen, clock.instant());
            audit.recordSuccess("auth.master.key_recovery_started", PERMISSION, BUSINESS_TYPE, id, null, null,
                    Map.of("old_fingerprint", oldFingerprint, "old_key_condition", oldKeyCondition));
            if (frozen != null) {
                recordFrozen(id, frozen, Map.of());
            }
        });
        return new RecoveryResult(id, recoveryStatus, frozen, null);
    }

    /** 发短信到预留手机号；发不成返回冻结原因。先判人脸，免得白发短信。 */
    private String requestCode(String id) {
        Optional<Holder> holder = keys.findHolder();
        if (holder.isEmpty()) {
            return "holder_not_registered";
        }
        if (!face.holderMatchAvailable()) {
            return "face_channel_unavailable";
        }
        enforceOtpRateLimit(holder.get().phone());
        try {
            otp.requestCode(holder.get().phone(), OTP_SCENE_PREFIX + id);
            return null;
        } catch (ApiException exception) {
            return "sms_not_delivered";
        }
    }

    /** 双项核验：缺项只报错、可补齐再交；短信码或人脸任一项不过即冻结本次，不能解冻，只能重新发起。现场照只比对、不留存。 */
    public RecoveryResult verifyRecovery(String id, String smsCode, String facePhoto, Boolean faceConsentAccepted, String sourceKey) {
        master.enforceRateLimit("recovery_verify", sourceKey);
        if (smsCode == null || smsCode.isBlank()) {
            throw invalid("请填写短信验证码");
        }
        requireFace(facePhoto, faceConsentAccepted);
        return tx.execute(status -> {
            Recovery recovery = keys.findRecovery(id, true).orElseThrow(MasterKeyChangeService::notReady);
            if ("authorized".equals(recovery.status())) { // 回应丢了再交一次；短信码已用掉，仍须本人的脸，单号在留痕里看得到
                if (!faceMatches(keys.findHolder().orElseThrow(MasterKeyChangeService::notReady), facePhoto)) {
                    throw notReady();
                }
                return new RecoveryResult(id, "authorized", null, verifyCode(id, recovery.verifyNonce()));
            }
            if (!"verifying".equals(recovery.status())) {
                throw notReady();
            }
            String frozen = failedCheck(id, smsCode, facePhoto);
            if (frozen != null) {
                keys.freezeRecovery(id, frozen);
                recordFrozen(id, frozen, CONSENT);
                return new RecoveryResult(id, "frozen", frozen, null);
            }
            String nonce = randomText();
            keys.authorizeRecovery(id, nonce, clock.instant());
            audit.recordSuccess("auth.master.key_recovery_verified", PERMISSION, BUSINESS_TYPE, id, null, null, CONSENT, MASTER);
            return new RecoveryResult(id, "authorized", null, verifyCode(id, nonce));
        });
    }

    private String failedCheck(String id, String smsCode, String facePhoto) {
        Holder holder = keys.findHolder().orElseThrow(MasterKeyChangeService::notReady);
        try {
            otp.verify(holder.phone(), smsCode, OTP_SCENE_PREFIX + id);
        } catch (ApiException exception) {
            return "sms_code_rejected";
        }
        return faceMatches(holder, facePhoto) ? null : "face_rejected";
    }

    private boolean faceMatches(Holder holder, String facePhoto) {
        return face.matchHolder(holder.face(), facePhoto).status() == FaceVerificationResult.Status.PASSED;
    }

    /** 核验通过后在服务器上插着的新盘里做钥匙并启用，验证与启用同更换；旧钥匙到这时才失效。 */
    public ChangeResult activateRecovery(String id, String verifyCode, String sourceKey) {
        master.enforceRateLimit("recovery_activate", sourceKey);
        ChangeResult result = exclusively(() -> {
            Recovery recovery = keys.findRecovery(id, false)
                    .filter(row -> verifyCode(id, row.verifyNonce()).equals(verifyCode))
                    .orElseThrow(MasterKeyChangeService::notReady);
            if ("activated".equals(recovery.status())) {
                return new ChangeResult(id, "activated", recovery.newFingerprint()); // 回应丢了再点一次，照第一次的结果回（PGM:303）
            }
            if (!"authorized".equals(recovery.status())) {
                throw notReady();
            }
            String oldFingerprint = master.requireEnabled().fingerprint();
            if (!oldFingerprint.equals(recovery.oldFingerprint())) {
                throw alreadyChanged();
            }
            String keystore = runningKeystore();
            String text = randomText(); // 不签核验码：它启用前一直有效，不能进系统日志
            return activate(id, oldFingerprint, text, keystore, makeOnServer(oldFingerprint, text, keystore),
                    Map.of("change_type", "recovery", "old_key_condition", recovery.oldKeyCondition(), "new_usb_at", "server"),
                    (newFingerprint, now) -> keys.activateRecovery(id, newFingerprint, now));
        });
        master.clearRateLimit(sourceKey);
        return result;
    }

    /** consent：核验时已采集现场照的带上当次同意，发起即冻结的没有采集。 */
    private void recordFrozen(String id, String reason, Map<String, Object> consent) {
        Map<String, Object> metadata = new HashMap<>(consent);
        metadata.put("frozen_reason", reason);
        audit.recordSuccess("auth.master.key_recovery_frozen", PERMISSION, BUSINESS_TYPE, id, null, null, metadata);
    }

    /** 按预留手机号限频，写法与键同 InventoryService、CustomerService。 */
    private void enforceOtpRateLimit(String phone) {
        if (!rateLimits.isEnabled()) {
            return;
        }
        RateLimitProperties.Rule rule = rateLimits.getOtpPhone();
        RateLimiter.Decision decision = rateLimiter.tryAcquire("otp:phone:" + phone, rule.getLimit(), rule.getWindow());
        if (!decision.allowed()) {
            throw ApiException.tooManyRequests("CUSTOMER_OTP_RATE_LIMITED", "验证尝试次数过多，请稍后再试", decision.retryAfterSeconds());
        }
    }

    // ---- 更新提醒（第 752 条）：只作提示，不发起更换、不碰钥匙状态 ----

    /** 三项同填即按天数提醒，三项全空即不提醒；立即生效。 */
    public Reminder setReminder(Integer days, Integer minDays, Integer maxDays) {
        requireMaster();
        boolean off = days == null && minDays == null && maxDays == null;
        if (!off && (days == null || minDays == null || maxDays == null || minDays < 1 || minDays > days || days > maxDays)) {
            throw invalid("提醒天数、下限、上限要一起填写，下限至少 1 天，提醒天数要在下限和上限之间");
        }
        tx.executeWithoutResult(status -> {
            keys.saveReminder(days, minDays, maxDays);
            audit.recordSuccess("auth.master.key_reminder_updated", PERMISSION, BUSINESS_TYPE, null, null, null,
                    off ? Map.of() : Map.of("days", days, "min_days", minDays, "max_days", maxDays));
        });
        return reminder(keys.status());
    }

    /** 点「知道了」：从现在起再满一个周期才提醒。 */
    public Reminder acknowledgeReminder() {
        requireMaster();
        tx.executeWithoutResult(status -> {
            keys.acknowledgeReminder(clock.instant());
            audit.recordSuccess("auth.master.key_reminder_acknowledged", PERMISSION, BUSINESS_TYPE, null, null, null, Map.of());
        });
        return reminder(keys.status());
    }

    private Reminder reminder(Status status) {
        Instant now = clock.instant();
        Instant from = status.remindedAt() != null && status.remindedAt().isAfter(status.activatedAt()) ? status.remindedAt() : status.activatedAt();
        boolean due = status.remindDays() != null && !now.isBefore(from.plus(status.remindDays(), ChronoUnit.DAYS));
        return new Reminder(status.remindDays(), status.remindMinDays(), status.remindMaxDays(), due,
                ChronoUnit.DAYS.between(status.activatedAt(), now));
    }

    // ---- 公用 ----

    private void requireMaster() {
        if (!authorization.isMasterAuthority(authorization.currentActor())) {
            throw ApiException.forbidden("MASTER_AUTHORITY_REQUIRED", "只有最高权限本人可以办理");
        }
        master.requireEnabled();
    }

    private static String requireChangeType(String changeType) {
        if (!"replace".equals(changeType) && !"handover".equals(changeType) && !"holder_update".equals(changeType)) {
            throw invalid("请选择办理类型");
        }
        return changeType;
    }

    private static Holder requireHolder(ChangeRequest request) {
        String phone = request.holderPhone() == null ? "" : request.holderPhone().replaceAll("[\\s-]", "");
        if (!phone.matches("1\\d{10}")) {
            throw invalid("请填写保管人本人的 11 位手机号");
        }
        return new Holder(phone, requireFace(request.holderFacePhoto(), request.faceConsentAccepted()));
    }

    private static String requireFace(String photo, Boolean consentAccepted) {
        if (!Boolean.TRUE.equals(consentAccepted)) {
            throw invalid("采集人脸前请先勾选同意");
        }
        String payload = photo == null ? "" : photo.trim();
        try {
            if (!payload.isEmpty() && payload.length() <= MAX_PHOTO_BASE64_CHARS && Base64.getDecoder().decode(payload).length > 0) {
                return payload;
            }
        } catch (IllegalArgumentException ignored) {
            // 不是合法的图片编码，与没拍照同一句提示
        }
        throw invalid("请拍摄或选择一张不超过 10 MB 的人脸照片");
    }

    /** 把当前有效指纹绑进挑战范围：前一次更换一启用，之前取的挑战自动作废。 */
    private static String scopeDigest(String changeType, String activeFingerprint) {
        return sha256(changeType + ":" + activeFingerprint);
    }

    private static String verifyCode(String id, String nonce) {
        return "master-key-verify:" + id + ":" + nonce;
    }

    private String randomText() {
        byte[] raw = new byte[32];
        random.nextBytes(raw);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    private static String newId() {
        return "mkc_" + UUID.randomUUID().toString().replace("-", "");
    }

    private static String sha256(String text) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    private static ApiException invalid(String message) {
        return ApiException.badRequest("VALIDATION_FAILED", message);
    }

    private static ApiException notReady() {
        return ApiException.conflict("MASTER_KEY_CHANGE_NOT_READY", "这次恢复不能继续，请重新发起");
    }

    private static ApiException alreadyChanged() {
        return ApiException.conflict("MASTER_KEY_CHANGE_CONFLICT", "有效钥匙已经换过，请重新办理");
    }
}
