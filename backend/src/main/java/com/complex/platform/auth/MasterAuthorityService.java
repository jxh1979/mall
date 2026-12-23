// 文件版本：V0.03
package com.complex.platform.auth;

import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditEventService;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Service;

/**
 * U 盘破窗（最终验证器）登录：挑战—Ed25519 签名—放行。用途=系统刚装好无账号 / 管理员被误删 / 危急兜底时，
 * 凭 U 盘私钥登入并拿最高权限（不依赖 access_users 任何账号）。与普通管理员密码彻底分离。
 *
 * <p>R-004（2026-09-07 操作员裁定）：系统启动、破窗登录、手动清理留存数据等最高权限动作相关密钥都不保留在服务器上；
 * 服务器只留验签用的公钥（无法执行任何最高权限操作）。运行时不依赖 U 盘。
 * <p>默认关：未配置 {@code complex.auth.master.public-key} 时 dev/test 关闭，challenge/login 一律拒绝；
 * prod 缺公钥即拒绝启动（M008-A1-02：BSM-1.26.1 U 盘托管为上线必做，PGM-1.15.1 破窗是管理员全失锁时唯一恢复通道，不得静默缺省）。
 * <p>fail-closed：挑战一次性 + 短时效；错签名 / 过期 / 重放 / 未配置 全部拒绝并留痕。
 * <p>没带签名＝授权 U 盘插在服务器上，由 {@link ServerUsbKey} 当场读盘签；带了＝盘插在操作员电脑上，网页读盘签好（第 750 条，规矩 78、79）。
 * <p>限速按来源（M008-A1-05）：匿名方刷挑战只耗尽自己来源的窗口，持钥人从另一来源仍可破窗；成功登录即重置该来源。
 * <p>有效钥匙以库里登记的为准（第十八批 ES 段第 750 条 750-R2，PGM:868「当面验证通过、新钥匙启用时，旧钥匙才失效」）：配置里的公钥只在
 * 库里还没有钥匙时登记为第一把，之后改配置重启不等于换钥匙。
 * <p>留痕（M008-A1-04 / F-02，PGM-1.15.1「更换的每一步都留痕」）：每次启动记录当前有效钥匙指纹
 * {@code auth.master.public_key_configured}，登录与动作授权记所用钥匙指纹。
 */
@Service
public class MasterAuthorityService {

    private static final Logger log = LoggerFactory.getLogger(MasterAuthorityService.class);

    private final SessionIssuer sessionIssuer;
    private final AuditEventService auditEventService;
    private final JdbcMasterKeyRepository keys;
    private final ServerUsbKey serverUsb;
    private final PublicKey configuredKey;        // 只用来登记第一把有效钥匙；null = 未配置（prod 不允许）
    private final Duration challengeTtl;
    private final SecureRandom secureRandom = new SecureRandom();
    private final Map<String, Instant> challenges = new ConcurrentHashMap<>(); // challenge -> 过期时刻（一次性）

    private final Map<String, ActionChallenge> actionChallenges = new ConcurrentHashMap<>();

    public record ActionChallenge(String challenge, Instant expiresAt, String actorId,
                                  String action, String scopeDigest) {}

    // 4.9 破窗登录限速：每个来源 60 秒窗口内最多 5 次 challenge/login 尝试，超限 429 拒并审计留痕（防离线签名暴力尝试）。
    // 用有效挑战登录或授权动作不另计，发挑战时已经计过一次。
    // ponytail: 来源 = nginx 写入的真实来源地址；来源数超过上限整体清空，防匿名来源撑爆内存。
    private static final int RATE_LIMIT_MAX_ATTEMPTS = 5;
    private static final Duration RATE_LIMIT_WINDOW = Duration.ofSeconds(60);
    private static final int RATE_LIMIT_SOURCE_CAP = 10_000;
    private final Map<String, Window> windows = new ConcurrentHashMap<>();

    private record Window(Instant startedAt, int attempts) {
    }

    private static String sourceOf(String sourceKey) {
        return sourceKey == null || sourceKey.isBlank() ? "unknown" : sourceKey.trim();
    }

    void enforceRateLimit(String action, String sourceKey) {
        String source = sourceOf(sourceKey);
        Instant now = Instant.now();
        if (windows.size() > RATE_LIMIT_SOURCE_CAP) {
            windows.clear();
        }
        Window window = windows.compute(source, (key, old) ->
                old == null || now.isAfter(old.startedAt().plus(RATE_LIMIT_WINDOW))
                        ? new Window(now, 1)
                        : new Window(old.startedAt(), old.attempts() + 1));
        if (window.attempts() > RATE_LIMIT_MAX_ATTEMPTS) {
            auditEventService.recordFailure("master_auth." + action + "_rate_limited", "not_applicable",
                    "master_auth", source, null, null, "MASTER_AUTH_RATE_LIMITED");
            throw ApiException.tooManyRequests("MASTER_AUTH_RATE_LIMITED",
                    "主授权尝试次数过多，请稍后再试");
        }
    }

    /** 办成了就把该来源的限速窗口清掉。 */
    void clearRateLimit(String sourceKey) {
        windows.remove(sourceOf(sourceKey));
    }

    public MasterAuthorityService(
            SessionIssuer sessionIssuer,
            AuditEventService auditEventService,
            JdbcMasterKeyRepository keys,
            ServerUsbKey serverUsb,
            Environment environment,
            @Value("${complex.auth.master.public-key:}") String publicKeyBase64,
            @Value("${complex.auth.master.challenge-ttl:PT2M}") Duration challengeTtl) {
        this.sessionIssuer = sessionIssuer;
        this.auditEventService = auditEventService;
        this.keys = keys;
        this.serverUsb = serverUsb;
        this.challengeTtl = (challengeTtl == null || challengeTtl.isNegative() || challengeTtl.isZero())
                ? Duration.ofMinutes(2) : challengeTtl;
        this.configuredKey = parsePublicKey(publicKeyBase64);
        boolean production = environment != null && environment.acceptsProfiles(Profiles.of("prod"));
        if (production && configuredKey == null) {
            // M008-A1-02：生产缺验签公钥 = 应急恢复通道不存在，且无人知晓；fail-closed 阻止启动（与 ProductionDatabaseCredentialGuard 同范式）。
            throw new IllegalStateException(
                    "生产环境必须配置 U 盘破窗验签公钥 COMPLEX_MASTER_AUTHORITY_PUBKEY（应急恢复通道不可缺省）");
        }
        ActiveKey active = activeKey();
        if (active != null) {
            Map<String, Object> metadata = new HashMap<>(Map.of("fingerprint", active.fingerprint()));
            // 换过钥匙后配置里仍留着第一把，属正常；从没登记过的才是有人手工改了配置。
            if (configuredKey != null && !keys.isRegistered(fingerprint(configuredKey))) {
                metadata.put("configured_fingerprint", fingerprint(configuredKey));
                log.warn("[master-authority] 配置的公钥（指纹 {}）没有登记过，不生效；有效钥匙仍是库里登记的（指纹 {}）",
                        fingerprint(configuredKey), active.fingerprint());
            }
            auditEventService.recordSuccess("auth.master.public_key_configured", "auth.master", "auth-session",
                    "master-public-key", null, null, metadata);
            // 每次启动都作废库里已签发的最高权限登录，旧票不能无盘继续用。
            sessionIssuer.revokeOutstandingMasterSessions();
        }
    }

    record ActiveKey(PublicKey publicKey, String fingerprint) {
    }

    /** 当前有效钥匙，每次现读库；库里还没有时把配置里的公钥登记为第一把，库和配置都没有为 null（未启用）。 */
    ActiveKey activeKey() {
        var registered = keys.findActive();
        if (registered.isEmpty() && configuredKey != null) {
            keys.registerFirst(new JdbcMasterKeyRepository.RegisteredKey(
                    Base64.getEncoder().encodeToString(configuredKey.getEncoded()), fingerprint(configuredKey)));
            registered = keys.findActive();
        }
        return registered.map(key -> new ActiveKey(parsePublicKey(key.publicKey()), key.fingerprint())).orElse(null);
    }

    public boolean enabled() {
        return activeKey() != null;
    }

    /** 当前有效钥匙的公钥指纹（SPKI DER 的 SHA-256 前 16 位十六进制）；未启用为 null。 */
    public String publicKeyFingerprint() {
        ActiveKey active = activeKey();
        return active == null ? null : active.fingerprint();
    }

    /** 发一次性短时效挑战码；未启用则拒绝。sourceKey = 请求来源（限速分桶）。 */
    public String issueChallenge(String sourceKey) {
        enforceRateLimit("challenge", sourceKey);
        requireEnabled();
        pruneExpired();
        byte[] raw = new byte[32];
        secureRandom.nextBytes(raw);
        String challenge = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        challenges.put(challenge, Instant.now().plus(challengeTtl));
        auditEventService.recordSuccess("auth.master.challenge_issued", "auth.master", "auth-session",
                "challenge", null, null, Map.of("source", sourceOf(sourceKey)));
        return challenge;
    }

    /** 校验挑战（存在/未过期/一次性）+ Ed25519 验签，通过则签发最高权限会话并重置该来源的限速窗口。 */
    public AuthService.LoginResponse login(String challenge, String signatureBase64, String sourceKey) {
        ActiveKey key = requireEnabled();
        Instant expiry = challenge == null ? null : challenges.remove(challenge); // 一次性：取出即消费
        if (expiry == null || Instant.now().isAfter(expiry)) {
            enforceRateLimit("login", sourceKey);
            fail("MASTER_CHALLENGE_INVALID", "challenge missing, expired or already used");
            throw ApiException.unauthorized("MASTER_CHALLENGE_INVALID", "授权挑战不存在、已过期或已被使用");
        }
        try {
            if (!verifySignature(key.publicKey(), challenge, signatureOrServerUsb(key, challenge, signatureBase64))) {
                throw ApiException.unauthorized("MASTER_SIGNATURE_INVALID", "这不是当前有效的授权 U 盘");
            }
        } catch (ApiException exception) {
            fail(exception.code(), exception.getMessage());
            throw exception;
        }
        AuthService.LoginResponse response = sessionIssuer.issueMasterSession("usb-master:" + sourceOf(sourceKey));
        clearRateLimit(sourceKey);
        auditEventService.recordSuccess("auth.master.login_succeeded", "auth.master", "auth-session",
                SessionIssuer.MASTER_USER_ID, null, null,
                Map.of("session_id", response.sessionId(), "source", sourceOf(sourceKey), "key_fingerprint", key.fingerprint(),
                        "usb_at", usbAt(signatureBase64)),
                // 第十八批 CH 段第 412 条 412-R1（PGM:899）：破窗登录成功按最高权限本人记操作人。
                new com.complex.platform.access.AccessActor(response.user().id(), response.user().username(),
                        response.user().accountType(), response.user().organizationId(), response.user().merchantId(), "active"));
        return response;
    }

    /** 每次高敏动作单独签名；登录挑战不能用于动作授权。 */
    public ActionChallenge issueActionChallenge(String actorId, String action, String scopeDigest) {
        requireEnabled();
        requireActionBinding(actorId, action, scopeDigest);
        enforceRateLimit("action_challenge", "action:" + actorId);
        pruneExpired();
        byte[] raw = new byte[32];
        secureRandom.nextBytes(raw);
        String challenge = "master-action:" + Base64.getUrlEncoder().withoutPadding().encodeToString(raw)
                + ":" + actorId + ":" + action + ":" + scopeDigest;
        ActionChallenge value = new ActionChallenge(challenge, Instant.now().plus(challengeTtl),
                actorId, action, scopeDigest);
        actionChallenges.put(challenge, value);
        auditEventService.recordSuccess("auth.master.action_challenge_issued", "auth.master",
                "master_action", action, null, null, Map.of("actor_id", actorId, "scope_digest", scopeDigest));
        return value;
    }

    public void verifyAction(String actorId, String action, String scopeDigest,
                             String challenge, String signatureBase64) {
        ActiveKey key = requireEnabled();
        requireActionBinding(actorId, action, scopeDigest);
        ActionChallenge issued = challenge == null ? null : actionChallenges.remove(challenge);
        boolean usable = issued != null && Instant.now().isBefore(issued.expiresAt())
                && actorId.equals(issued.actorId()) && action.equals(issued.action())
                && scopeDigest.equals(issued.scopeDigest());
        if (!usable) {
            enforceRateLimit("action_verify", "action:" + actorId);
        }
        try {
            if (!usable) {
                throw ApiException.forbidden("MASTER_ACTION_CHALLENGE_INVALID", "本次动作授权不存在、已失效、范围不符或签名错误");
            }
            if (!verifySignature(key.publicKey(), challenge, signatureOrServerUsb(key, challenge, signatureBase64))) {
                throw ApiException.forbidden("MASTER_SIGNATURE_INVALID", "这不是当前有效的授权 U 盘");
            }
        } catch (ApiException exception) {
            auditEventService.recordFailure("auth.master.action_failed", "auth.master", "master_action",
                    action, null, null, exception.code());
            throw exception;
        }
        windows.remove("action:" + actorId);
        auditEventService.recordSuccess("auth.master.action_authorized", "auth.master", "master_action",
                action, null, null, Map.of("actor_id", actorId, "scope_digest", scopeDigest,
                        "key_fingerprint", key.fingerprint(), "usb_at", usbAt(signatureBase64)));
    }

    /** 盘插在哪边：带了签名是操作员电脑（网页读盘），没带是服务器。 */
    static String usbAt(String signatureBase64) {
        return signatureBase64 == null || signatureBase64.isBlank() ? "server" : "browser";
    }

    private String signatureOrServerUsb(ActiveKey key, String challenge, String signatureBase64) {
        return "server".equals(usbAt(signatureBase64)) ? serverUsb.sign(key.fingerprint(), challenge).signature() : signatureBase64;
    }

    private void requireActionBinding(String actorId, String action, String scopeDigest) {
        if (!SessionIssuer.MASTER_USER_ID.equals(actorId) || action == null || action.isBlank()
                || scopeDigest == null || !scopeDigest.matches("[0-9a-f]{64}")) {
            throw ApiException.forbidden("MASTER_ACTION_BINDING_INVALID", "最高权限动作必须绑定本人和明确范围");
        }
    }

    ActiveKey requireEnabled() {
        ActiveKey active = activeKey();
        if (active == null) {
            throw ApiException.forbidden("MASTER_AUTHORITY_DISABLED", "主授权尚未配置");
        }
        return active;
    }

    static boolean verifySignature(PublicKey publicKey, String text, String signatureBase64) {
        if (signatureBase64 == null || signatureBase64.isBlank()) {
            return false;
        }
        try {
            byte[] signature = Base64.getDecoder().decode(signatureBase64.trim());
            Signature verifier = Signature.getInstance("Ed25519");
            verifier.initVerify(publicKey);
            verifier.update(text.getBytes(StandardCharsets.UTF_8));
            return verifier.verify(signature);
        } catch (GeneralSecurityException | IllegalArgumentException exception) {
            return false;
        }
    }

    private void fail(String code, String reason) {
        auditEventService.recordFailure("auth.master.login_failed", "auth.master", "auth-session",
                null, null, null, code);
        log.warn("[master-authority] break-glass login rejected: {} ({})", code, reason);
    }

    private void pruneExpired() {
        Instant now = Instant.now();
        challenges.entrySet().removeIf(e -> now.isAfter(e.getValue()));
        actionChallenges.entrySet().removeIf(e -> !now.isBefore(e.getValue().expiresAt()));
    }

    static PublicKey parsePublicKey(String base64) {
        if (base64 == null || base64.isBlank()) {
            return null; // 未 provision → 功能关闭（prod 由构造函数拒绝启动）
        }
        try {
            byte[] der = Base64.getDecoder().decode(base64.trim());
            return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(der));
        } catch (Exception exception) {
            log.error("[master-authority] 配置的 public-key 无法解析（Ed25519 SPKI base64），功能保持关闭", exception);
            return null;
        }
    }

    static String fingerprint(PublicKey key) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(key.getEncoded())).substring(0, 16);
        } catch (Exception exception) {
            throw new IllegalStateException("SHA-256 digest unavailable", exception);
        }
    }
}
