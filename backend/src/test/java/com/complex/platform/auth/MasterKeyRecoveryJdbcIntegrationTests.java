// 文件版本：V0.01
package com.complex.platform.auth;

import static com.complex.platform.auth.MasterKeyChangeJdbcIntegrationTests.code;
import static com.complex.platform.auth.MasterKeyChangeJdbcIntegrationTests.data;
import static com.complex.platform.auth.MasterKeyChangeJdbcIntegrationTests.keystore;
import static com.complex.platform.auth.MasterKeyChangeJdbcIntegrationTests.privateKey;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.entry.FaceVerificationResult;
import com.complex.platform.entry.FaceVerificationRouter;
import com.complex.platform.notification.ScaffoldSmsSender;
import com.complex.platform.notification.SmsMessage;
import com.complex.platform.support.MasterKeyTableResetListener;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PrivateKey;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.util.FileSystemUtils;

/**
 * 第十八批 ES 段第 751 条（PGM:868）：旧钥匙遗失或损坏时，由系统当前预留登记的本人在同一次申请里通过预留手机号短信与预留人脸双项核验，
 * 任一项不过即冻结本次恢复；新钥匙启用时旧钥匙才失效。prod 档真实 HTTP，不登录、不带 Cookie；短信、人脸供应商用替身，预留信息先走真实登记；
 * 服务器上的 U 盘是临时目录。
 */
@AutoConfigureMockMvc
@ActiveProfiles("prod")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}",
        "complex.database.credential-separation.enforced=false",
        "refund.tiered_authorization.enabled=true",
        "ticket.credential.signing.secret=prod-test-ticket-signing-secret-32-bytes-minimum",
        "bar.invitation.signing.secret=prod-test-bar-invitation-signing-secret-32-bytes-minimum",
        "compliance.wecom.webhook.signing.secret=prod-test-wecom-webhook-signing-secret-32-bytes-minimum",
        "keyvault.keys.pii=prod-test-pii-keyvault-secret-32-bytes-minimum",
        "keyvault.keys.pii-index=prod-test-pii-index-blind-secret-32-bytes-minimum",
        "complex.rate-limit.enabled=true"
})
class MasterKeyRecoveryJdbcIntegrationTests {

    private static final String RECOVERIES = "/api/v1/auth/master/recoveries";
    private static final String HOLDER_FACE = photo("预留人脸");
    private static final String LIVE_FACE = photo("现场人脸");
    private static final ObjectMapper JSON = new ObjectMapper();
    private static Path server;

    @DynamicPropertySource
    static void masterKeyEnvironment(DynamicPropertyRegistry registry) throws Exception {
        WebLoginFixture.masterPublicKey(registry);
        server = Files.createTempDirectory("complex-usb-");
        String command = ServerUsbKeyTests.fakeServer(server);
        registry.add("complex.auth.master.usb-command", () -> command);
        for (String line : keystore().split("\n")) {
            String[] pair = line.split("=", 2);
            registry.add(pair[0], () -> pair[1]);
        }
    }

    @AfterAll
    static void removeServer() throws Exception {
        FileSystemUtils.deleteRecursively(server);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private MasterAuthorityService master;
    @MockitoSpyBean private ScaffoldSmsSender sms;
    @MockitoSpyBean private FaceVerificationRouter face;
    private final String phone = "138" + String.format("%08d", System.nanoTime() % 100_000_000);
    private Path newDrive;

    @BeforeEach
    void resetKeys() throws Exception {
        MasterKeyTableResetListener.reset(jdbc);
        ((Map<?, ?>) ReflectionTestUtils.getField(master, "windows")).clear();
        FileSystemUtils.deleteRecursively(server.resolve("media"));
        newDrive = server.resolve("media/BLANK/complex-keys");
        Files.createDirectories(server.resolve("media"));
        master.publicKeyFingerprint(); // 首次用到时登记第一把
    }

    @AfterEach
    void cleanUp() {
        jdbc.update("DELETE FROM customer_otp_codes WHERE scene LIKE 'master_key.recovery:%'");
        jdbc.update("DELETE FROM access_users WHERE id = ?", SessionIssuer.MASTER_USER_ID);
    }

    /** 出厂状态短信、人脸都没接通：发起即冻结，说明是哪个通道，不白发短信；人脸接了、短信没接的同样冻结。冻结落单、留痕，按匿名访问记。 */
    @Test
    void freezesAtOnceWhileTheChannelsAreNotConnected() throws Exception {
        registerHolder();

        JsonNode frozen = data(start("203.0.113.1", "lost"));

        assertThat(frozen.path("status").asText()).isEqualTo("frozen");
        assertThat(frozen.path("frozen_reason").asText()).isEqualTo("face_channel_unavailable");
        verify(sms, never()).send(any());
        assertThat(change(frozen.path("id").asText())).isEqualTo("recovery|frozen|lost|face_channel_unavailable");
        assertThat(jdbc.queryForObject("SELECT concat_ws('|', actor_type, metadata->>'frozen_reason', metadata->>'consent_version') FROM audit_events"
                + " WHERE event_name = 'auth.master.key_recovery_frozen' AND business_id = ?", String.class, frozen.path("id").asText()))
                .isEqualTo("anonymous|face_channel_unavailable");

        doReturn(true).when(face).holderMatchAvailable();
        sms.fail("SMS_PROVIDER_NOT_CONFIGURED");
        assertThat(data(start("203.0.113.1", "damaged")).path("frozen_reason").asText()).isEqualTo("sms_not_delivered");
        sms.reset();
        assertThat(code(start("203.0.113.1", "borrowed"))).isEqualTo("400 VALIDATION_FAILED");
    }

    /** 没有预留登记：发起即冻结，不发短信。 */
    @Test
    void freezesWhenNobodyIsRegistered() throws Exception {
        doReturn(true).when(face).holderMatchAvailable();
        assertThat(data(start("203.0.113.2", "lost")).path("frozen_reason").asText()).isEqualTo("holder_not_registered");
        verify(sms, never()).send(any());
    }

    /** 两项都过：核验通过后才在服务器上插的新盘里做钥匙；没插新盘时单子不变，插好再点即启用；这时旧钥匙才失效。 */
    @Test
    void activatesANewDriveAfterBothChecksPass() throws Exception {
        connectChannels();
        registerHolder();
        String id = data(start("203.0.113.3", "damaged")).path("id").asText();
        String code = lastCode();
        for (String missing : List.of("sms_code", "face_photo", "face_consent_accepted")) {
            Map<String, Object> body = new HashMap<>(Map.of("sms_code", code, "face_photo", LIVE_FACE, "face_consent_accepted", true));
            body.remove(missing);
            assertThat(code(call("203.0.113.30", RECOVERIES + "/" + id + "/verify", body))).as(missing).isEqualTo("400 VALIDATION_FAILED");
        }

        JsonNode passed = data(check("203.0.113.3", id, code));

        assertThat(passed.path("status").asText()).isEqualTo("authorized");
        verify(face).matchHolder(HOLDER_FACE, LIVE_FACE);
        String verifyCode = passed.path("verify_code").asText();
        assertThat(data(check("203.0.113.3", id, code)).path("verify_code").asText()).isEqualTo(verifyCode);
        doReturn(FaceVerificationResult.failed("t", "mismatch", "不是同一人")).when(face).matchHolder(anyString(), anyString());
        assertThat(code(check("203.0.113.32", id, code))).as("通过后再交也要本人的脸，只凭单号拿不到核验码").isEqualTo("409 MASTER_KEY_CHANGE_NOT_READY");
        connectChannels();
        assertThat(jdbc.queryForObject("SELECT concat_ws('|', actor_id, metadata->>'consent_version', metadata->>'consent_scope') FROM audit_events"
                + " WHERE event_name = 'auth.master.key_recovery_verified' AND business_id = ?", String.class, id))
                .isEqualTo(SessionIssuer.MASTER_USER_ID + "|master_key_face_notice_v1|master_key_recovery");
        PrivateKey oldKey = WebLoginFixture.MASTER_KEY_PAIR.getPrivate();
        assertThat(login(oldKey)).as("启用前旧钥匙仍有效").isEqualTo("200 ");

        assertThat(code(activate("203.0.113.3", id, verifyCode))).isEqualTo("409 MASTER_KEY_NEW_USB_NOT_READY");
        Files.createDirectories(newDrive.getParent());
        assertThat(code(activate("203.0.113.31", id, verifyCode + "x"))).isEqualTo("409 MASTER_KEY_CHANGE_NOT_READY");
        assertThat(newDrive).doesNotExist();
        JsonNode done = data(activate("203.0.113.3", id, verifyCode));
        String made = Files.readString(newDrive.resolve("master_authority.key"));
        assertThat(data(activate("203.0.113.3", id, verifyCode))).as("回应丢了再点一次，照第一次的结果回（PGM:303）").isEqualTo(done);
        assertThat(Files.readString(newDrive.resolve("master_authority.key"))).as("新盘没有重做").isEqualTo(made);
        assertThat(code(activate("203.0.113.31", id, verifyCode + "x"))).isEqualTo("409 MASTER_KEY_CHANGE_NOT_READY");

        assertThat(done.path("status").asText()).isEqualTo("activated");
        assertThat(Files.readString(newDrive.resolve("keystore.env"))).isEqualTo(keystore());
        assertThat(login(privateKey(newDrive))).isEqualTo("200 ");
        assertThat(login(oldKey)).isEqualTo("401 MASTER_SIGNATURE_INVALID");
        assertThat(change(id)).isEqualTo("recovery|activated|damaged");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM master_key_profile WHERE holder_phone IS NOT NULL", Integer.class)).as("预留信息不因恢复改动").isOne();
        assertThat(jdbc.queryForObject("SELECT concat_ws('|', actor_id, metadata->>'change_type', metadata->>'new_fingerprint') FROM audit_events"
                + " WHERE event_name = 'auth.master.key_changed' AND business_id = ?", String.class, id))
                .isEqualTo(SessionIssuer.MASTER_USER_ID + "|recovery|" + done.path("new_fingerprint").asText());
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE metadata::text LIKE ?", Integer.class, "%" + verifyCode + "%")).isZero();
    }

    /** 短信码不对、人脸没比上或当次没比成、拿别的申请的短信码来核：任一项不过即冻结本次，再交对的也不行；旧钥匙照常，重新申请从头验能走通。 */
    @Test
    void anyFailedCheckFreezesThisApplicationOnly() throws Exception {
        connectChannels();
        registerHolder();
        String wrongCode = data(start("203.0.113.4", "lost")).path("id").asText();
        String code = lastCode();
        assertThat(data(check("203.0.113.4", wrongCode, "x" + code)).path("frozen_reason").asText()).isEqualTo("sms_code_rejected");
        assertThat(code(check("203.0.113.4", wrongCode, code))).isEqualTo("409 MASTER_KEY_CHANGE_NOT_READY");
        assertThat(change(wrongCode)).isEqualTo("recovery|frozen|lost|sms_code_rejected");
        Files.createDirectories(newDrive.getParent());
        assertThat(code(activate("203.0.113.4", wrongCode, "master-key-verify:" + wrongCode + ":null"))).isEqualTo("409 MASTER_KEY_CHANGE_NOT_READY");
        assertThat(newDrive).doesNotExist();

        String other = data(start("203.0.113.5", "lost")).path("id").asText();
        assertThat(data(check("203.0.113.5", other, code)).path("frozen_reason").asText()).as("别的申请的验证码").isEqualTo("sms_code_rejected");

        String ip = "203.0.113.6";
        for (FaceVerificationResult result : List.of(FaceVerificationResult.failed("t", "mismatch", "不是同一人"), FaceVerificationResult.reserved("未启用"))) {
            doReturn(result).when(face).matchHolder(anyString(), anyString());
            String id = data(start(ip, "lost")).path("id").asText();
            assertThat(data(check(ip, id, lastCode())).path("frozen_reason").asText()).isEqualTo("face_rejected");
            assertThat(jdbc.queryForObject("SELECT concat_ws('|', metadata->>'consent_version', metadata->>'consent_scope') FROM audit_events"
                    + " WHERE event_name = 'auth.master.key_recovery_frozen' AND business_id = ?", String.class, id))
                    .as("现场照已经送去比对，这次的同意也要留痕").isEqualTo("master_key_face_notice_v1|master_key_recovery");
        }
        assertThat(login(WebLoginFixture.MASTER_KEY_PAIR.getPrivate())).isEqualTo("200 ");

        connectChannels();
        String again = data(start("203.0.113.7", "lost")).path("id").asText();
        assertThat(data(check("203.0.113.7", again, lastCode())).path("status").asText()).isEqualTo("authorized");
    }

    /** 两次启用叠在一起：一个办成、一个拒绝，刚启用的新盘没有被改写；申请之后钥匙已经换过的，这张申请作废。 */
    @Test
    void overlappingActivationsNeverOverwriteTheDriveJustActivated() throws Exception {
        connectChannels();
        registerHolder();
        String id = data(start("203.0.113.8", "lost")).path("id").asText();
        String verifyCode = data(check("203.0.113.8", id, lastCode())).path("verify_code").asText();
        String waiting = data(start("203.0.113.9", "lost")).path("id").asText();
        String waitingCode = data(check("203.0.113.9", waiting, lastCode())).path("verify_code").asText();
        Files.createDirectories(newDrive.getParent());
        Path go = server.resolve("go");
        Files.deleteIfExists(server.resolve("args.log"));
        Files.writeString(server.resolve("bin/mount"), "#!/bin/bash\nfor i in $(seq 200); do [ -e '" + go + "' ] && break; sleep 0.1; done\nexit 0\n");
        try (var pool = Executors.newSingleThreadExecutor()) {
            var running = pool.submit(() -> activate("203.0.113.8", id, verifyCode));
            while (!running.isDone() && !Files.exists(server.resolve("args.log"))) {
                Thread.sleep(20);
            }
            String overlapped = code(activate("203.0.113.10", id, verifyCode));
            Files.createFile(go);
            assertThat(code(running.get())).isEqualTo("200 ");
            assertThat(overlapped).isEqualTo("409 MASTER_KEY_CHANGE_CONFLICT");
        } finally {
            Files.writeString(server.resolve("bin/mount"), "#!/bin/bash\nexit 0\n");
            Files.deleteIfExists(go);
        }
        PrivateKey newKey = privateKey(newDrive);
        assertThat(Files.readString(server.resolve("args.log"))).as("被签的不是一直有效的核验码").doesNotContain(verifyCode);
        assertThat(code(activate("203.0.113.9", waiting, waitingCode))).isEqualTo("409 MASTER_KEY_CHANGE_CONFLICT");
        assertThat(login(newKey)).isEqualTo("200 ");
    }

    /** 换着来源刷：同一个预留手机号一分钟最多发五次短信；同一来源连续发起第六次也拒绝。 */
    @Test
    void limitsMessagesPerPhoneAndRequestsPerSource() throws Exception {
        connectChannels();
        registerHolder();
        for (int i = 1; i <= 5; i++) {
            assertThat(data(start("198.51.100." + i, "lost")).path("status").asText()).isEqualTo("verifying");
        }
        assertThat(code(start("198.51.100.6", "lost"))).isEqualTo("429 CUSTOMER_OTP_RATE_LIMITED");
        verify(sms, times(5)).send(any());

        for (int i = 1; i <= 5; i++) {
            assertThat(code(activate("198.51.100.7", "mkc_none", "x"))).isEqualTo("409 MASTER_KEY_CHANGE_NOT_READY");
        }
        assertThat(code(activate("198.51.100.7", "mkc_none", "x"))).isEqualTo("429 MASTER_AUTH_RATE_LIMITED");
    }

    private void connectChannels() {
        doReturn(true).when(face).holderMatchAvailable();
        doReturn(FaceVerificationResult.passed("t")).when(face).matchHolder(anyString(), anyString());
    }

    /** 当前保管人插着有效的盘登记预留信息（真实入口）。 */
    private void registerHolder() throws Exception {
        String keys = "/api/v1/access/master-key/changes";
        var holder = new WebLoginFixture(mockMvc, jdbc).master();
        String challenge = data(send(post(keys + "/challenge").with(holder), Map.of("change_type", "holder_update"))).path("challenge").asText();
        data(send(post(keys).with(holder), Map.of("change_type", "holder_update", "challenge", challenge,
                "signature", WebLoginFixture.sign(WebLoginFixture.MASTER_KEY_PAIR.getPrivate(), challenge),
                "holder_phone", phone, "holder_face_photo", HOLDER_FACE, "face_consent_accepted", true)));
    }

    private MockHttpServletResponse start(String ip, String condition) throws Exception {
        return call(ip, RECOVERIES, Map.of("old_key_condition", condition));
    }

    private MockHttpServletResponse check(String ip, String id, String smsCode) throws Exception {
        return call(ip, RECOVERIES + "/" + id + "/verify", Map.of("sms_code", smsCode, "face_photo", LIVE_FACE, "face_consent_accepted", true));
    }

    private MockHttpServletResponse activate(String ip, String id, String verifyCode) throws Exception {
        return call(ip, RECOVERIES + "/" + id + "/activate", Map.of("verify_code", verifyCode));
    }

    private MockHttpServletResponse call(String ip, String path, Object body) throws Exception {
        return send(post(path).header("X-Terminal-Type", "web").header("X-Real-IP", ip), body);
    }

    private MockHttpServletResponse send(MockHttpServletRequestBuilder request, Object body) throws Exception {
        return mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(body))).andReturn().getResponse();
    }

    private String login(PrivateKey key) throws Exception {
        String ip = "192.0.2.1";
        String challenge = data(call(ip, "/api/v1/auth/master/challenge", Map.of())).path("challenge").asText();
        return code(call(ip, "/api/v1/auth/master/login", Map.of("challenge", challenge, "signature", WebLoginFixture.sign(key, challenge))));
    }

    /** 最近一次发到预留手机号的验证码。 */
    private String lastCode() {
        ArgumentCaptor<SmsMessage> sent = ArgumentCaptor.forClass(SmsMessage.class);
        verify(sms, atLeastOnce()).send(sent.capture());
        assertThat(sent.getValue().recipient()).isEqualTo(phone);
        return sent.getValue().params().get("code").toString();
    }

    private String change(String id) {
        return jdbc.queryForObject("SELECT concat_ws('|', change_type, status, old_key_condition, frozen_reason) FROM master_key_changes WHERE id = ?",
                String.class, id);
    }

    private static String photo(String text) {
        return Base64.getEncoder().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }
}
