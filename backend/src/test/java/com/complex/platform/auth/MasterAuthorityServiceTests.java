// 文件版本：V0.03
package com.complex.platform.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditEvent;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.support.InMemoryAuditEventRepository;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

/**
 * U 盘破窗登录 Ed25519 验签：正常/重放/过期/错签/未配置 全 fail-closed；按来源限速（M008-A1-05）；prod 缺公钥拒启动（M008-A1-02）；
 * 公钥指纹留痕（M008-A1-04）。纯单测（stub SessionIssuer，MockEnvironment，无 Spring 容器/DB）。
 */
class MasterAuthorityServiceTests {

    private final List<AuditEvent> auditEvents = new ArrayList<>();
    private final AuditEventService audit = new AuditEventService(event -> {
        auditEvents.add(event);
        return event;
    });
    private final AuthService.LoginResponse stubResponse = new AuthService.LoginResponse(
            "acc", "ref", "sess-1", "Bearer",
            new AuthService.ApiUser("usr_master_authority", "master-authority", SessionIssuer.MASTER_ACCOUNT_TYPE, "platform-company", null),
            null);
    private final SessionIssuer issuer = deviceId -> stubResponse;
    private final KeyPair keyPair = generateKeyPair();
    private final MemoryKeys keys = new MemoryKeys();
    private final ServerUsbKey serverUsb = mock(ServerUsbKey.class);

    /** 内存版钥匙登记表：同一个实例当作同一个库，反复构造服务即模拟改配置重启。 */
    private static final class MemoryKeys extends JdbcMasterKeyRepository {
        private final Map<String, String> registered = new LinkedHashMap<>(); // 指纹 -> 公钥
        private String active;

        private MemoryKeys() {
            super(null, null);
        }

        @Override
        Optional<RegisteredKey> findActive() {
            return Optional.ofNullable(active).map(fingerprint -> new RegisteredKey(registered.get(fingerprint), fingerprint));
        }

        @Override
        boolean isRegistered(String fingerprint) {
            return registered.containsKey(fingerprint);
        }

        @Override
        void registerFirst(RegisteredKey key) {
            if (active == null && registered.putIfAbsent(key.fingerprint(), key.publicKey()) == null) {
                active = key.fingerprint();
            }
        }

        /** 换钥匙：旧的留在登记表里失效，新的启用。 */
        private void replaceWith(KeyPair next) {
            active = MasterAuthorityService.fingerprint(next.getPublic());
            registered.put(active, pub(next));
        }
    }

    private static final class RecordingIssuer implements SessionIssuer {
        private final AuthService.LoginResponse response;
        private int revoked;

        private RecordingIssuer(AuthService.LoginResponse response) {
            this.response = response;
        }

        @Override
        public AuthService.LoginResponse issueMasterSession(String deviceId) {
            return response;
        }

        @Override
        public void revokeOutstandingMasterSessions() {
            revoked++;
        }
    }

    private MasterAuthorityService service(Duration ttl, String pubKeyBase64) {
        return new MasterAuthorityService(issuer, audit, keys, serverUsb, new MockEnvironment(), pubKeyBase64, ttl);
    }

    private String pub() {
        return pub(keyPair);
    }

    private static String pub(KeyPair pair) {
        return Base64.getEncoder().encodeToString(pair.getPublic().getEncoded());
    }

    private String sign(KeyPair kp, String challenge) throws Exception {
        Signature s = Signature.getInstance("Ed25519");
        s.initSign(kp.getPrivate());
        s.update(challenge.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(s.sign());
    }

    @Test
    void actionProofIsBoundToActorPreviewAndDigestAndCannotBeReplayed() throws Exception {
        MasterAuthorityService svc = service(Duration.ofMinutes(2), pub());
        String digest = "a".repeat(64);
        var challenge = svc.issueActionChallenge(SessionIssuer.MASTER_USER_ID, "wecom-cleanup:one", digest);
        String signature = sign(keyPair, challenge.challenge());
        svc.verifyAction(SessionIssuer.MASTER_USER_ID, "wecom-cleanup:one", digest, challenge.challenge(), signature);
        assertThatThrownBy(() -> svc.verifyAction(SessionIssuer.MASTER_USER_ID, "wecom-cleanup:one", digest,
                challenge.challenge(), signature)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo("MASTER_ACTION_CHALLENGE_INVALID"));
    }

    @Test
    void loginProofAndDifferentPreviewCannotAuthorizeCleanup() throws Exception {
        MasterAuthorityService svc = service(Duration.ofMinutes(2), pub());
        String login = svc.issueChallenge("login-only");
        String loginSignature = sign(keyPair, login);
        assertThatThrownBy(() -> svc.verifyAction(SessionIssuer.MASTER_USER_ID, "wecom-cleanup:one",
                "a".repeat(64), login, loginSignature)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo("MASTER_ACTION_CHALLENGE_INVALID"));
        var action = svc.issueActionChallenge(SessionIssuer.MASTER_USER_ID, "wecom-cleanup:one", "a".repeat(64));
        String signature = sign(keyPair, action.challenge());
        assertThatThrownBy(() -> svc.verifyAction(SessionIssuer.MASTER_USER_ID, "wecom-cleanup:other",
                "a".repeat(64), action.challenge(), signature)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo("MASTER_ACTION_CHALLENGE_INVALID"));
    }

    @Test
    void actionRejectsChangedDigestWrongKeyExpiredAndOrdinaryActor() throws Exception {
        for (String failure : List.of("digest", "signature", "expiry", "actor")) {
            MasterAuthorityService svc = service("expiry".equals(failure) ? Duration.ofMillis(1) : Duration.ofMinutes(2), pub());
            var challenge = svc.issueActionChallenge(SessionIssuer.MASTER_USER_ID, "wecom-cleanup:one", "a".repeat(64));
            String signature = sign("signature".equals(failure) ? generateKeyPair() : keyPair, challenge.challenge());
            if ("expiry".equals(failure)) Thread.sleep(15);
            assertThatThrownBy(() -> svc.verifyAction("actor".equals(failure) ? "ordinary-admin" : SessionIssuer.MASTER_USER_ID,
                    "wecom-cleanup:one", ("digest".equals(failure) ? "b" : "a").repeat(64),
                    challenge.challenge(), signature)).isInstanceOf(ApiException.class);
        }
    }

    // 4.9 / M008-A1-05：同一来源 60 秒窗口内超过 5 次尝试(challenge+login 合计)一律 429 拒并留审计。
    @Test
    void rateLimitsMasterAuthAttemptsWithinWindowPerSource() {
        MasterAuthorityService service = service(Duration.ofMinutes(5), pub());
        for (int i = 0; i < 5; i++) {
            service.issueChallenge("10.0.0.9"); // 前 5 次放行
        }
        assertThatThrownBy(() -> service.issueChallenge("10.0.0.9"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("MASTER_AUTH_RATE_LIMITED"));
        // login 与 challenge 共享同一来源窗口(离线签名暴力尝试两个入口都要压)。
        assertThatThrownBy(() -> service.login("any", "sig", "10.0.0.9"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("MASTER_AUTH_RATE_LIMITED"));
    }

    // M008-A1-05（PGM-1.15.1 破窗应急通道的可用性不由匿名方掌握）：匿名来源只耗尽自己的窗口，持钥人从另一来源仍可挑战并登录；
    // 成功登录即重置该来源窗口。
    @Test
    void anonymousFloodDoesNotStarveTheKeyHolderFromAnotherSource() throws Exception {
        MasterAuthorityService service = service(Duration.ofMinutes(5), pub());
        for (int i = 0; i < 5; i++) {
            service.issueChallenge("attacker");
        }
        assertThatThrownBy(() -> service.issueChallenge("attacker")).isInstanceOf(ApiException.class);
        String challenge = service.issueChallenge("keyholder");
        AuthService.LoginResponse response = service.login(challenge, sign(keyPair, challenge), "keyholder");
        assertThat(response.sessionId()).isEqualTo("sess-1");
        for (int i = 0; i < 5; i++) {
            service.issueChallenge("keyholder"); // 成功后窗口已重置，再 5 次不受限
        }
    }

    @Test
    void validChallengeAndSignatureIssuesMasterSession() throws Exception {
        MasterAuthorityService svc = service(Duration.ofMinutes(2), pub());
        String challenge = svc.issueChallenge("t");
        AuthService.LoginResponse resp = svc.login(challenge, sign(keyPair, challenge), "t");
        assertThat(resp.sessionId()).isEqualTo("sess-1");
        assertThat(resp.user().accountType()).isEqualTo(SessionIssuer.MASTER_ACCOUNT_TYPE);
    }

    @Test
    void replayedChallengeRejected() throws Exception {
        MasterAuthorityService svc = service(Duration.ofMinutes(2), pub());
        String challenge = svc.issueChallenge("t");
        String sig = sign(keyPair, challenge);
        svc.login(challenge, sig, "t");
        assertThatThrownBy(() -> svc.login(challenge, sig, "t"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("MASTER_CHALLENGE_INVALID"));
    }

    @Test
    void expiredChallengeRejected() throws Exception {
        MasterAuthorityService svc = service(Duration.ofMillis(1), pub());
        String challenge = svc.issueChallenge("t");
        String sig = sign(keyPair, challenge);
        Thread.sleep(15);
        assertThatThrownBy(() -> svc.login(challenge, sig, "t"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("MASTER_CHALLENGE_INVALID"));
    }

    @Test
    void wrongSignatureRejected() throws Exception {
        MasterAuthorityService svc = service(Duration.ofMinutes(2), pub());
        String challenge = svc.issueChallenge("t");
        String badSig = sign(generateKeyPair(), challenge); // 用别的私钥签
        assertThatThrownBy(() -> svc.login(challenge, badSig, "t"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("MASTER_SIGNATURE_INVALID"))
                .hasMessage("这不是当前有效的授权 U 盘");
        String digest = "a".repeat(64);
        var action = svc.issueActionChallenge(SessionIssuer.MASTER_USER_ID, "wecom-cleanup:one", digest);
        String badActionSig = sign(generateKeyPair(), action.challenge());
        assertThatThrownBy(() -> svc.verifyAction(SessionIssuer.MASTER_USER_ID, "wecom-cleanup:one", digest, action.challenge(), badActionSig))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("MASTER_SIGNATURE_INVALID"))
                .hasMessage("这不是当前有效的授权 U 盘");
    }

    // 第十八批 ES 段第 750 条 750-R3（规矩 78、79）：没带签名＝授权 U 盘插在服务器上，由后端当场读盘签；留痕写明盘插在哪边。
    @Test
    void blankSignatureIsSignedByTheUsbInsertedIntoTheServer() throws Exception {
        when(serverUsb.sign(eq(MasterAuthorityService.fingerprint(keyPair.getPublic())), anyString()))
                .thenAnswer(call -> new ServerUsbKey.KeyProof(pub(), "", sign(keyPair, call.getArgument(1))));
        MasterAuthorityService service = service(Duration.ofMinutes(2), pub());
        String onServer = service.issueChallenge("t");
        assertThatCode(() -> service.login(onServer, null, "t")).doesNotThrowAnyException();
        String inBrowser = service.issueChallenge("t");
        service.login(inBrowser, sign(keyPair, inBrowser), "t");
        assertThat(metadataOf("auth.master.login_succeeded", "usb_at")).containsExactly("server", "browser");

        String digest = "a".repeat(64);
        var action = service.issueActionChallenge(SessionIssuer.MASTER_USER_ID, "wecom-cleanup:one", digest);
        assertThatCode(() -> service.verifyAction(SessionIssuer.MASTER_USER_ID, "wecom-cleanup:one", digest, action.challenge(), " "))
                .doesNotThrowAnyException();
        assertThat(metadataOf("auth.master.action_authorized", "usb_at")).containsExactly("server");
    }

    /** 服务器上没插有效的盘：说清原因、照记失败留痕，这次的挑战已经用掉。 */
    @Test
    void missingUsbOnTheServerIsReportedAndConsumesTheChallenge() {
        when(serverUsb.sign(anyString(), anyString())).thenThrow(ApiException.conflict("MASTER_KEY_NOT_ON_SERVER", "服务器上没有插着当前有效的授权 U 盘"));
        MasterAuthorityService service = service(Duration.ofMinutes(2), pub());
        String challenge = service.issueChallenge("t");
        for (String code : List.of("MASTER_KEY_NOT_ON_SERVER", "MASTER_CHALLENGE_INVALID")) {
            assertThatThrownBy(() -> service.login(challenge, "", "t"))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(code));
        }
        assertThat(metadataOf("auth.master.login_failed", "error_code")).containsExactly("MASTER_KEY_NOT_ON_SERVER", "MASTER_CHALLENGE_INVALID");

        String digest = "a".repeat(64);
        var action = service.issueActionChallenge(SessionIssuer.MASTER_USER_ID, "wecom-cleanup:one", digest);
        for (String code : List.of("MASTER_KEY_NOT_ON_SERVER", "MASTER_ACTION_CHALLENGE_INVALID")) {
            assertThatThrownBy(() -> service.verifyAction(SessionIssuer.MASTER_USER_ID, "wecom-cleanup:one", digest, action.challenge(), null))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(code));
        }
        assertThat(metadataOf("auth.master.action_failed", "error_code")).containsExactly("MASTER_KEY_NOT_ON_SERVER", "MASTER_ACTION_CHALLENGE_INVALID");
    }

    /** 750-R1 ⑥：发挑战时已经计过一次，用有效挑战的登录和动作不再计；60 秒内插错盘点了两次，第三次插对了照样能进。 */
    @Test
    void redeemingAValidChallengeDoesNotCountTwice() throws Exception {
        MasterAuthorityService service = service(Duration.ofMinutes(2), pub());
        KeyPair old = generateKeyPair();
        String digest = "a".repeat(64);
        for (int i = 0; i < 2; i++) {
            String challenge = service.issueChallenge("t");
            String oldSignature = sign(old, challenge);
            assertThatThrownBy(() -> service.login(challenge, oldSignature, "t")).isInstanceOf(ApiException.class);
            var action = service.issueActionChallenge(SessionIssuer.MASTER_USER_ID, "wecom-cleanup:one", digest);
            String oldActionSignature = sign(old, action.challenge());
            assertThatThrownBy(() -> service.verifyAction(SessionIssuer.MASTER_USER_ID, "wecom-cleanup:one", digest, action.challenge(), oldActionSignature))
                    .isInstanceOf(ApiException.class);
        }
        String third = service.issueChallenge("t");
        String signature = sign(keyPair, third);
        assertThatCode(() -> service.login(third, signature, "t")).doesNotThrowAnyException();
        var action = service.issueActionChallenge(SessionIssuer.MASTER_USER_ID, "wecom-cleanup:one", digest);
        String actionSignature = sign(keyPair, action.challenge());
        assertThatCode(() -> service.verifyAction(SessionIssuer.MASTER_USER_ID, "wecom-cleanup:one", digest, action.challenge(), actionSignature))
                .doesNotThrowAnyException();
    }

    private List<Object> metadataOf(String eventName, String key) {
        return auditEvents.stream().filter(e -> eventName.equals(e.eventName())).map(e -> e.metadata().get(key)).toList();
    }

    @Test
    void verifiesOpensslGeneratedSignatureCrossStack() throws Exception {
        // openssl（generate-keystore/usb-key 同款）生成的 SPKI DER 公钥 + raw Ed25519 签名，
        // 必须被 Java 端验签通过——钉死 openssl→Java 跨栈格式兼容（破窗登录真实链路）。
        String pubB64 = "MCowBQYDK2VwAyEA8NqN+vgtYwBz+egN2tqblp+s9LmoP/Y2mmoS8ePaDxY=";
        String challenge = "cross-stack-check";
        String sigB64 = "TsVJAm0JfRLcCcKz9Kxfgq8LaLDIpkrEIvWGv1eg2QUnaOGLFA2qTQLdVn26uevaLzLgO1pxzHd4G8IFvKWXAw==";
        java.security.PublicKey key = MasterAuthorityService.parsePublicKey(pubB64);
        assertThat(key).isNotNull();
        Signature verifier = Signature.getInstance("Ed25519");
        verifier.initVerify(key);
        verifier.update(challenge.getBytes(StandardCharsets.UTF_8));
        assertThat(verifier.verify(Base64.getDecoder().decode(sigB64))).isTrue();
    }

    @Test
    void disabledWhenNoPublicKey() {
        MasterAuthorityService svc = service(Duration.ofMinutes(2), "");
        assertThat(svc.enabled()).isFalse();
        assertThat(svc.publicKeyFingerprint()).isNull();
        assertThatThrownBy(() -> svc.issueChallenge("t"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("MASTER_AUTHORITY_DISABLED"));
    }

    // M008-A1-02（BSM-1.26.1 U 盘托管为上线必做；PGM-1.15.1 破窗为管理员全失锁时唯一恢复通道）：
    // prod 启动缺验签公钥即拒绝启动，不因库凭证开关而豁免。
    @Test
    void productionRefusesToStartWithoutPublicKey() {
        MockEnvironment prod = new MockEnvironment();
        prod.setActiveProfiles("prod");
        assertThatThrownBy(() -> new MasterAuthorityService(issuer, audit, keys, serverUsb, prod, "", Duration.ofMinutes(2)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("COMPLEX_MASTER_AUTHORITY_PUBKEY");
        assertThat(new MasterAuthorityService(issuer, audit, keys, serverUsb, prod, pub(), Duration.ofMinutes(2)).enabled()).isTrue();
        MockEnvironment prodIntegrationTest = new MockEnvironment();
        prodIntegrationTest.setActiveProfiles("prod");
        prodIntegrationTest.setProperty("complex.database.credential-separation.enforced", "false");
        assertThatThrownBy(() -> new MasterAuthorityService(issuer, audit, keys, serverUsb, prodIntegrationTest, "", Duration.ofMinutes(2)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("COMPLEX_MASTER_AUTHORITY_PUBKEY");
    }

    // M008-A1-04 / F-02（PGM-1.15.1「更换的每一步都留痕」；BSM-1.26.1「启用 U 盘托管…都要记录」）：
    // 启动即记录当前有效钥匙的指纹（审计事件）；未配置无指纹。
    @Test
    void configuredPublicKeyFingerprintIsAuditedAtStartup() {
        MasterAuthorityService service = service(Duration.ofMinutes(2), pub());
        assertThat(service.publicKeyFingerprint()).hasSize(16)
                .isEqualTo(MasterAuthorityService.fingerprint(keyPair.getPublic()));
        assertThat(startupMetadata()).isEqualTo(Map.of("fingerprint", service.publicKeyFingerprint()));
    }

    // 第十八批 ES 段第 750 条 750-R2（PGM:868「当面验证通过、新钥匙启用时，旧钥匙才失效」）：有效钥匙登记在库里，改配置重启不等于换钥匙。
    @Test
    void changingTheConfiguredKeyAndRestartingDoesNotReplaceTheActiveKey() throws Exception {
        service(Duration.ofMinutes(2), pub());
        KeyPair other = generateKeyPair();
        MasterAuthorityService restarted = service(Duration.ofMinutes(2), pub(other));

        String challenge = restarted.issueChallenge("t");
        assertThatThrownBy(() -> restarted.login(challenge, sign(other, challenge), "t"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("MASTER_SIGNATURE_INVALID"));
        String again = restarted.issueChallenge("t");
        assertThat(restarted.login(again, sign(keyPair, again), "t").sessionId()).isEqualTo("sess-1");
    }

    @Test
    void firstStartupRegistersTheConfiguredKeyOnlyOnce() {
        service(Duration.ofMinutes(2), pub());
        service(Duration.ofMinutes(2), pub());
        assertThat(keys.registered).containsExactly(Map.entry(MasterAuthorityService.fingerprint(keyPair.getPublic()), pub()));
        assertThat(keys.active).isEqualTo(MasterAuthorityService.fingerprint(keyPair.getPublic()));
    }

    @Test
    void startupReportsTheConfiguredKeyOnlyWhenItWasNeverRegistered() {
        service(Duration.ofMinutes(2), pub());
        KeyPair next = generateKeyPair();
        keys.replaceWith(next);
        String active = MasterAuthorityService.fingerprint(next.getPublic());

        service(Duration.ofMinutes(2), pub()); // 换过钥匙后配置里仍是第一把，属正常
        assertThat(startupMetadata()).isEqualTo(Map.of("fingerprint", active));

        KeyPair stranger = generateKeyPair();
        service(Duration.ofMinutes(2), pub(stranger)); // 有人手工改了配置
        assertThat(startupMetadata()).isEqualTo(Map.of("fingerprint", active,
                "configured_fingerprint", MasterAuthorityService.fingerprint(stranger.getPublic())));
    }

    @Test
    void keyActivatedWhileRunningTakesEffectWithoutRestartAndLoginRecordsWhichKeyWasUsed() throws Exception {
        MasterAuthorityService service = service(Duration.ofMinutes(2), pub());
        String before = service.issueChallenge("t");
        KeyPair next = generateKeyPair();
        keys.replaceWith(next);

        assertThatThrownBy(() -> service.login(before, sign(keyPair, before), "t"))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("MASTER_SIGNATURE_INVALID"));
        String after = service.issueChallenge("t");
        service.login(after, sign(next, after), "t");
        AuditEvent login = auditEvents.stream().filter(e -> "auth.master.login_succeeded".equals(e.eventName())).findFirst().orElseThrow();
        assertThat(login.metadata()).containsEntry("key_fingerprint", MasterAuthorityService.fingerprint(next.getPublic()));
    }

    private Map<String, Object> startupMetadata() {
        return auditEvents.stream().filter(e -> "auth.master.public_key_configured".equals(e.eventName()))
                .reduce((first, second) -> second).orElseThrow().metadata();
    }

    @Test
    void loadingPublicKeyRevokesOutstandingMasterSessions() {
        RecordingIssuer withKey = new RecordingIssuer(stubResponse);
        new MasterAuthorityService(withKey, audit, keys, serverUsb, new MockEnvironment(), pub(), Duration.ofMinutes(2));
        assertThat(withKey.revoked).isEqualTo(1);
        RecordingIssuer withoutKey = new RecordingIssuer(stubResponse);
        new MasterAuthorityService(withoutKey, audit, new MemoryKeys(), serverUsb, new MockEnvironment(), "", Duration.ofMinutes(2));
        assertThat(withoutKey.revoked).isEqualTo(0);
    }

    @Test
    void loadingPublicKeyInvalidatesLiveMasterAccessTokens() {
        AuthService auth = new AuthService(
                "p0_admin",
                "secret",
                new AuditEventService(new InMemoryAuditEventRepository()));
        AuthService.LoginResponse master = auth.issueMasterSession("usb-master:test");
        assertThat(auth.authenticateToken(master.accessToken())).isPresent();
        new MasterAuthorityService(auth, audit, keys, serverUsb, new MockEnvironment(), pub(), Duration.ofMinutes(2));
        assertThat(auth.authenticateToken(master.accessToken())).isEmpty();
    }

    private static KeyPair generateKeyPair() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
