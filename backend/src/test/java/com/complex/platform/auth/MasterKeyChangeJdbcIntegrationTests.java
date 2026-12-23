// 文件版本：V0.01
package com.complex.platform.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.support.MasterKeyTableResetListener;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.core.io.support.PropertiesLoaderUtils;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.util.FileSystemUtils;

/**
 * 第十八批 ES 段第 750、752 条（PGM:868）：最高权限钥匙以库里登记的为准，持有效旧钥匙插盘一次办完更换、移交、登记预留信息，按周期提醒更新。
 * prod 档真实 HTTP，最高权限走真实插盘网页登录；服务器上的 U 盘是临时目录，找盘挂载用假命令（ServerUsbKeyTests.fakeServer）；
 * 不开测试事务（启用、作废要看提交后的结果），每条用例前清空钥匙三表，用例后删掉登录时建的最高权限账号行（会话随之删除）。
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
        "keyvault.keys.pii-index=prod-test-pii-index-blind-secret-32-bytes-minimum"
})
class MasterKeyChangeJdbcIntegrationTests {

    private static final String KEYS = "/api/v1/access/master-key";
    private static final String PHONE = "13800000001";
    private static final String FACE = Base64.getEncoder().encodeToString("新保管人现场照".getBytes(StandardCharsets.UTF_8));
    private static final ObjectMapper JSON = new ObjectMapper();
    private static Path server;

    /** 运行中的业务密钥按 keys.list 的名字给值，与盘上 keystore.env 是同一组。 */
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
    @Autowired private JdbcMasterKeyRepository keys;
    @Autowired private SessionIssuer sessionIssuer;
    @Autowired private AuditEventService auditEventService;
    @Autowired private PiiCipher piiCipher;
    private WebLoginFixture web;

    @BeforeEach
    void resetKeys() throws Exception {
        MasterKeyTableResetListener.reset(jdbc);
        // 同一来源 60 秒 5 次的限速窗口在内存里，用例之间不累计。
        ((Map<?, ?>) ReflectionTestUtils.getField(master, "windows")).clear();
        FileSystemUtils.deleteRecursively(server.resolve("media"));
        Files.createDirectories(server.resolve("media"));
        web = new WebLoginFixture(mockMvc, jdbc);
    }

    @AfterEach
    void removeAccounts() {
        for (String table : List.of("auth_credentials", "user_roles")) {
            jdbc.update("DELETE FROM " + table + " WHERE user_id LIKE 'usr_mk_admin_%'");
        }
        jdbc.update("DELETE FROM roles WHERE id LIKE 'role_usr_mk_admin_%'");
        jdbc.update("DELETE FROM access_users WHERE id = ? OR id LIKE 'usr_mk_admin_%'", SessionIssuer.MASTER_USER_ID);
    }

    /** 750-R2：首次用到时登记配置里的公钥；之后改配置重启，仍以库里登记的那把为准，登录留痕写明用的是哪一把。 */
    @Test
    void registeredKeyStaysActiveWhenTheConfiguredKeyChanges() throws Exception {
        web.master();
        List<String> registered = jdbc.queryForList("SELECT fingerprint FROM master_authority_keys WHERE status = 'active'", String.class);
        assertThat(registered).hasSize(1);

        String other = Base64.getEncoder().encodeToString(
                KeyPairGenerator.getInstance("Ed25519").generateKeyPair().getPublic().getEncoded());
        MasterAuthorityService restarted = new MasterAuthorityService(sessionIssuer, auditEventService, keys,
                new ServerUsbKey("/bin/false"), new MockEnvironment(), other, Duration.ofMinutes(2));

        assertThat(restarted.publicKeyFingerprint()).isEqualTo(registered.get(0));
        assertThat(jdbc.queryForList("SELECT fingerprint FROM master_authority_keys", String.class)).isEqualTo(registered);
        web.master();
        assertThat(jdbc.queryForObject("SELECT metadata->>'key_fingerprint' FROM audit_events"
                + " WHERE event_name = 'auth.master.login_succeeded' ORDER BY occurred_at DESC LIMIT 1", String.class))
                .isEqualTo(registered.get(0));
    }

    /** 750-R1：限速认 nginx 写入的真实来源，请求方自己填的 X-Forwarded-For 换来换去绕不过。 */
    @Test
    void rateLimitCountsTheRealSourceNotTheForgedOne() throws Exception {
        for (int i = 1; i <= 6; i++) {
            mockMvc.perform(post("/api/v1/auth/master/challenge").header("X-Terminal-Type", "web")
                            .header("X-Real-IP", "203.0.113.7").header("X-Forwarded-For", "198.51.100." + i))
                    .andExpect(status().is(i <= 5 ? 200 : 429));
        }
    }

    /** 750-R3：没带签名即由后端读服务器上的盘，没插有效的盘 409；测试默认的读盘命令是 /bin/false，不去碰真盘。 */
    @Test
    void loginWithoutSignatureReadsTheUsbOnTheServer() throws Exception {
        assertThat(PropertiesLoaderUtils.loadAllProperties("application.properties").getProperty("complex.auth.master.usb-command")).isEqualTo("/bin/false");
        String challenge = master.issueChallenge("t");
        mockMvc.perform(post("/api/v1/auth/master/login").header("X-Terminal-Type", "web")
                        .contentType(MediaType.APPLICATION_JSON).content("{\"challenge\":\"" + challenge + "\"}"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("MASTER_KEY_NOT_ON_SERVER"));
    }

    /** 750-R2：运行账号对三张表能读、能增改、不能删（V140 的默认权限会自动带上删除）。 */
    @Test
    void runtimeRoleCannotDeleteKeyRecords() {
        if (!Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM pg_roles WHERE rolname = 'complex_app')", Boolean.class))) {
            return; // 没有运行账号的库：授权块按设计跳过。
        }
        for (String table : List.of("master_authority_keys", "master_key_changes", "master_key_profile")) {
            for (String privilege : List.of("SELECT", "INSERT", "UPDATE", "DELETE")) {
                assertThat(jdbc.queryForObject("SELECT has_table_privilege('complex_app', ?, ?)", Boolean.class, table, privilege))
                        .as("%s %s", table, privilege).isEqualTo(!"DELETE".equals(privilege));
            }
        }
    }

    /** 750-R2：至多一把有效；手机号、人脸只收密文；提醒天数与上下限三项同填。 */
    @Test
    void tablesRejectSecondActiveKeyPlaintextHolderAndPartialReminder() {
        String insertKey = "INSERT INTO master_authority_keys (id, public_key, fingerprint, status, activated_at) VALUES (?, 'x', ?, 'active', now())";
        jdbc.update(insertKey, "mak_1", "0000000000000001");
        assertRejected("uq_master_authority_keys_active", insertKey, "mak_2", "0000000000000002");

        String insertHolder = "INSERT INTO master_key_profile (id, holder_phone, holder_face, holder_registered_at) VALUES (1, ?, ?, now())";
        assertRejected("chk_master_key_profile_holder_phone_pii", insertHolder, "10000000000", "enc:v1:x");
        assertRejected("chk_master_key_profile_holder_face_pii", insertHolder, "enc:v1:x", "照片");
        assertRejected("chk_master_key_profile_holder", "INSERT INTO master_key_profile (id, holder_phone) VALUES (1, ?)", "enc:v1:x");
        assertRejected("chk_master_key_profile_remind", "INSERT INTO master_key_profile (id, remind_days) VALUES (1, ?)", 180);

    }

    /** 750-R2：更换、移交、登记一次办完，没有中间状态；启用了才有新钥匙；冻结必写原因；旧钥匙情形只有遗失恢复才填。 */
    @Test
    void changeRecordsRejectStatesThatCannotHappen() {
        jdbc.update("INSERT INTO master_authority_keys (id, public_key, fingerprint, status, activated_at) VALUES ('mak_1', 'x', '0000000000000001', 'active', now())");
        String insert = "INSERT INTO master_key_changes (id, change_type, status, old_key_id, new_key_id, old_key_condition, frozen_reason, created_at)"
                + " VALUES (?, ?, ?, 'mak_1', ?, ?, ?, now())";
        assertRejected("chk_master_key_changes_status", insert, "mkc_1", "replace", "verifying", null, null, null);
        assertRejected("chk_master_key_changes_new_key", insert, "mkc_1", "handover", "activated", null, null, null);
        assertRejected("chk_master_key_changes_new_key", insert, "mkc_1", "holder_update", "activated", "mak_1", null, null);
        assertRejected("chk_master_key_changes_condition", insert, "mkc_1", "recovery", "verifying", null, null, null);
        assertRejected("chk_master_key_changes_condition", insert, "mkc_1", "replace", "activated", "mak_1", "lost", null);
        assertRejected("chk_master_key_changes_frozen", insert, "mkc_1", "recovery", "frozen", null, "lost", null);
        assertThat(jdbc.update(insert, "mkc_1", "replace", "activated", "mak_1", null, null)).isOne();
        assertThat(jdbc.update(insert, "mkc_2", "holder_update", "activated", null, null, null)).isOne();
        assertThat(jdbc.update(insert, "mkc_3", "recovery", "authorized", null, "damaged", null)).isOne();
        assertThat(jdbc.update(insert, "mkc_4", "recovery", "frozen", null, "lost", "face_rejected")).isOne();
    }

    /**
     * 750-R4 旧盘、新盘都插在服务器上：一次提交办完，新盘由服务器做好、当面验过即启用，旧盘和旧会话当场失效；新盘接着能清理企微消息。
     * 常量名单、业务密钥拼法与 ops/keyvault/keys.list、generate-keystore.sh 对不上时，这里做不成新盘。
     */
    @Test
    void replacesTheKeyInOneStepWithBothDrivesOnTheServer() throws Exception {
        ServerUsbKeyTests.insertDrive(server, "OLD", WebLoginFixture.MASTER_KEY_PAIR, keystore());
        Path newDrive = Files.createDirectories(server.resolve("media/BLANK")).resolve("complex-keys");
        RequestPostProcessor old = web.master();
        String oldFingerprint = master.publicKeyFingerprint();

        JsonNode done = data(change(old, "replace", challenge -> Map.of()));

        String newFingerprint = done.path("new_fingerprint").asText();
        assertThat(done.path("status").asText()).isEqualTo("activated");
        assertThat(Files.readString(newDrive.resolve("keystore.env"))).isEqualTo(keystore());
        assertThat(activeFingerprints()).containsExactly(newFingerprint).doesNotContain(oldFingerprint);
        mockMvc.perform(get(KEYS).with(old)).andExpect(status().isUnauthorized());
        assertThat(jdbc.queryForObject("SELECT concat_ws('|', metadata->>'change_type', metadata->>'old_fingerprint', metadata->>'new_fingerprint',"
                + " metadata->>'old_usb_at', metadata->>'new_usb_at', metadata->>'verified') FROM audit_events"
                + " WHERE event_name = 'auth.master.key_changed' AND business_id = ?", String.class, done.path("id").asText()))
                .isEqualTo("replace|" + oldFingerprint + "|" + newFingerprint + "|server|server|密钥托管、破窗登录、留痕清理、逐笔放行");

        RequestPostProcessor fresh = web.master(privateKey(newDrive));
        JsonNode view = data(call(get(KEYS).with(fresh), null));
        assertThat(view.at("/active_key/fingerprint").asText()).isEqualTo(newFingerprint);
        assertThat(view.at("/holder/registered").asBoolean()).isFalse();
        assertThat(view.path("changes")).hasSize(1);
        assertThat(view.at("/changes/0/change_type").asText()).isEqualTo("replace");
        assertThat(view.at("/changes/0/old_fingerprint").asText()).isEqualTo(oldFingerprint);
        assertThat(view.at("/changes/0/new_fingerprint").asText()).isEqualTo(newFingerprint);
        assertCleansWecomMessage(fresh);

        FileSystemUtils.deleteRecursively(newDrive.getParent());
        assertThat(login(null)).isEqualTo("409 MASTER_KEY_NOT_ON_SERVER");
        assertThat(login(WebLoginFixture.MASTER_KEY_PAIR.getPrivate())).isEqualTo("401 MASTER_SIGNATURE_INVALID");
    }

    /** 750-R4：新旧两张盘都插在操作员电脑上（网页做好新盘、带来三样）；旧盘插电脑、新盘插服务器。两种都办得成。 */
    @Test
    void replacesTheKeyWithTheOldDriveOnTheOperatorsComputer() throws Exception {
        KeyPair second = keyPair();
        data(change(web.master(), "replace", challenge -> Map.of(
                "signature", WebLoginFixture.sign(WebLoginFixture.MASTER_KEY_PAIR.getPrivate(), challenge),
                "new_key", newKey(second, second.getPrivate(), keystore(), challenge))));
        RequestPostProcessor holder = web.master(second.getPrivate());

        Path blank = Files.createDirectories(server.resolve("media/BLANK")).resolve("complex-keys");
        data(change(holder, "replace", challenge -> Map.of("signature", WebLoginFixture.sign(second.getPrivate(), challenge))));

        web.master(privateKey(blank));
        assertThat(jdbc.queryForList("SELECT concat_ws('|', metadata->>'old_usb_at', metadata->>'new_usb_at') FROM audit_events e"
                + " JOIN master_key_changes c ON c.id = e.business_id WHERE event_name = 'auth.master.key_changed' ORDER BY c.created_at", String.class))
                .containsExactly("browser|browser", "browser|server");
    }

    /** 750-R4 安全线：旧盘插在服务器上时，不收从网上带来的新钥匙，签名和摘要全对也不收。 */
    @Test
    void refusesANewKeyBroughtFromTheWebWhileTheOldDriveIsOnTheServer() throws Exception {
        ServerUsbKeyTests.insertDrive(server, "OLD", WebLoginFixture.MASTER_KEY_PAIR, keystore());
        RequestPostProcessor old = web.master();
        List<String> before = activeFingerprints();
        KeyPair brought = keyPair();

        assertThat(code(change(old, "replace", challenge -> Map.of("new_key", newKey(brought, brought.getPrivate(), keystore(), challenge)))))
                .isEqualTo("400 VALIDATION_FAILED");

        assertThat(activeFingerprints()).isEqualTo(before);
        assertThat(login(null)).isEqualTo("200 ");
    }

    /** 750-R4 当面验证：新钥匙签得不对，破窗登录等三项不可用；盘上业务密钥差一位，密钥托管不可用。都不启用，旧钥匙仍然有效。 */
    @Test
    void keepsTheOldKeyWhenTheNewOneFailsVerification() throws Exception {
        KeyPair next = keyPair();
        KeyPair stranger = keyPair();
        PrivateKey oldKey = WebLoginFixture.MASTER_KEY_PAIR.getPrivate();
        RequestPostProcessor old = web.master();

        MockHttpServletResponse wrongSignature = change(old, "replace", challenge -> Map.of("signature", WebLoginFixture.sign(oldKey, challenge),
                "new_key", newKey(next, stranger.getPrivate(), keystore(), challenge)));
        assertThat(code(wrongSignature)).isEqualTo("403 MASTER_KEY_VERIFY_FAILED");
        assertThat(message(wrongSignature)).contains("破窗登录、留痕清理、逐笔放行", "旧钥匙仍然有效");
        MockHttpServletResponse wrongKeystore = change(old, "replace", challenge -> Map.of("signature", WebLoginFixture.sign(oldKey, challenge),
                "new_key", newKey(next, next.getPrivate(), keystore() + "x", challenge)));
        assertThat(code(wrongKeystore)).isEqualTo("403 MASTER_KEY_VERIFY_FAILED");
        assertThat(message(wrongKeystore)).contains("密钥托管", "旧钥匙仍然有效");

        assertThat(jdbc.queryForList("SELECT metadata->>'error_code' FROM audit_events WHERE event_name = 'auth.master.key_verify_failed'"
                + " ORDER BY occurred_at DESC LIMIT 2", String.class)).containsExactly("KEYSTORE_MISMATCH", "SIGNATURE_MISMATCH");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM master_key_changes", Integer.class)).isZero();
        assertThat(login(next.getPrivate())).isEqualTo("401 MASTER_SIGNATURE_INVALID");
        assertThat(login(oldKey)).isEqualTo("200 ");
    }

    /** 750-R4：没有有效旧钥匙的签名不办；同一个挑战只能用一次。 */
    @Test
    void requiresTheActiveKeyAndAFreshChallenge() throws Exception {
        KeyPair next = keyPair();
        RequestPostProcessor old = web.master();
        String challenge = challenge(old, "replace");
        assertThat(code(submit(old, "replace", challenge, Map.of("signature", WebLoginFixture.sign(next.getPrivate(), challenge),
                "new_key", newKey(next, next.getPrivate(), keystore(), challenge))))).isEqualTo("403 MASTER_SIGNATURE_INVALID");
        assertThat(code(submit(old, "replace", challenge, Map.of(
                "signature", WebLoginFixture.sign(WebLoginFixture.MASTER_KEY_PAIR.getPrivate(), challenge),
                "new_key", newKey(next, next.getPrivate(), keystore(), challenge))))).isEqualTo("403 MASTER_ACTION_CHALLENGE_INVALID");
    }

    /** 750-R4 移交：新保管人当场登记手机号、人脸并同意，缺一样不办；两样只存密文、替换原预留信息，响应和留痕里都没有；换过钥匙仍解得开。 */
    @Test
    void handoverRegistersTheNewHolderInPlaceOfTheOldOne() throws Exception {
        Instant started = Instant.now();
        PrivateKey oldKey = WebLoginFixture.MASTER_KEY_PAIR.getPrivate();
        KeyPair second = keyPair();
        RequestPostProcessor old = web.master();
        String challenge = challenge(old, "handover");
        Map<String, Object> complete = Map.of("signature", WebLoginFixture.sign(oldKey, challenge),
                "new_key", newKey(second, second.getPrivate(), keystore(), challenge),
                "holder_phone", " 138-0000 0001", "holder_face_photo", FACE, "face_consent_accepted", true);
        for (var wrong : List.of(Map.entry("holder_phone", "1380000000"), Map.entry("holder_face_photo", "不是照片"),
                Map.entry("holder_face_photo", " "), Map.entry("face_consent_accepted", false))) {
            Map<String, Object> body = new HashMap<>(complete);
            body.put(wrong.getKey(), wrong.getValue());
            assertThat(code(submit(old, "handover", challenge, body))).as(wrong.toString()).isEqualTo("400 VALIDATION_FAILED");
        }

        MockHttpServletResponse handedOver = submit(old, "handover", challenge, complete);
        data(handedOver);
        Map<String, Object> first = holderRow();
        assertThat(first.get("holder_phone").toString()).startsWith("enc:v1:");
        assertThat(first.get("holder_face").toString()).startsWith("enc:v1:");
        assertThat(first.get("face_consent_version")).isEqualTo("master_key_face_notice_v1");
        assertThat(first.get("face_consent_scope")).isEqualTo("master_key_recovery");
        assertThat(first.get("face_consent_at")).isNotNull();
        RequestPostProcessor holder = web.master(second.getPrivate());
        MockHttpServletResponse view = call(get(KEYS).with(holder), null);
        assertThat(data(view).at("/holder/registered").asBoolean()).isTrue();
        assertThat(handedOver.getContentAsString(StandardCharsets.UTF_8) + view.getContentAsString(StandardCharsets.UTF_8)).doesNotContain(PHONE).doesNotContain(FACE);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE occurred_at >= ? AND (metadata::text LIKE ? OR metadata::text LIKE ?)",
                Integer.class, Timestamp.from(started), "%" + PHONE + "%", "%" + FACE + "%")).isZero();

        KeyPair third = keyPair();
        data(change(holder, "handover", next -> Map.of("signature", WebLoginFixture.sign(second.getPrivate(), next),
                "new_key", newKey(third, third.getPrivate(), keystore(), next),
                "holder_phone", "13800000002", "holder_face_photo", FACE, "face_consent_accepted", true)));
        assertThat(piiCipher.decrypt(holderRow().get("holder_phone").toString())).isEqualTo("13800000002");
        assertThat(piiCipher.decrypt(holderRow().get("holder_face").toString())).isEqualTo(FACE);
        assertThat(jdbc.queryForObject("SELECT concat_ws('|', metadata->>'consent_version', metadata->>'consent_scope') FROM audit_events"
                + " WHERE event_name = 'auth.master.key_changed' AND business_id = ?", String.class, data(handedOver).path("id").asText()))
                .as("预留信息已换成后一位的，前一位的同意仍查得到（BSM:844、890）").isEqualTo("master_key_face_notice_v1|master_key_recovery");
    }

    /** 750-R4 登记或更新预留信息：不换钥匙、当前会话照常，但同样要插着有效的盘。 */
    @Test
    void registersTheHolderWithoutChangingTheKey() throws Exception {
        RequestPostProcessor holder = web.master();
        List<String> before = activeFingerprints();
        Map<String, Object> info = Map.of("holder_phone", PHONE, "holder_face_photo", FACE, "face_consent_accepted", true);
        assertThat(code(change(holder, "holder_update", challenge -> info))).isEqualTo("409 MASTER_KEY_NOT_ON_SERVER");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM master_key_profile", Integer.class)).isZero();

        ServerUsbKeyTests.insertDrive(server, "OLD", WebLoginFixture.MASTER_KEY_PAIR, keystore());
        JsonNode done = data(change(holder, "holder_update", challenge -> info));

        assertThat(done.path("new_fingerprint").isNull()).isTrue();
        assertThat(activeFingerprints()).isEqualTo(before);
        JsonNode view = data(call(get(KEYS).with(holder), null));
        assertThat(view.at("/holder/registered_at").asText()).isNotBlank();
        assertThat(view.at("/changes/0/change_type").asText()).isEqualTo("holder_update");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'auth.master.key_holder_updated' AND business_id = ?",
                Integer.class, done.path("id").asText())).isOne();
    }

    /** 750-R4：已失效的钥匙不能再当新钥匙登记；办理只放行最高权限本人。 */
    @Test
    void refusesARetiredKeyAndAnyoneButTheMaster() throws Exception {
        PrivateKey first = WebLoginFixture.MASTER_KEY_PAIR.getPrivate();
        KeyPair second = keyPair();
        data(change(web.master(), "replace", challenge -> Map.of("signature", WebLoginFixture.sign(first, challenge),
                "new_key", newKey(second, second.getPrivate(), keystore(), challenge))));
        assertThat(code(change(web.master(second.getPrivate()), "replace", challenge -> Map.of(
                "signature", WebLoginFixture.sign(second.getPrivate(), challenge),
                "new_key", newKey(WebLoginFixture.MASTER_KEY_PAIR, first, keystore(), challenge))))).isEqualTo("409 MASTER_KEY_ALREADY_USED");

        RequestPostProcessor admin = web.staff("usr_mk_admin_" + System.nanoTime(), "platform_admin", "platform-company", null);
        for (MockHttpServletRequestBuilder request : List.of(get(KEYS), post(KEYS + "/changes/challenge"), post(KEYS + "/changes"),
                put(KEYS + "/reminder"), post(KEYS + "/reminder/acknowledge"))) {
            assertThat(code(call(request.with(admin), Map.of("change_type", "replace", "challenge", "x")))).isEqualTo("403 MASTER_AUTHORITY_REQUIRED");
        }
    }

    /** 750-R4：两次更换叠在一起，后来的直接拒绝；办完后刚启用的那张新盘登得进（叠着做会把它改写掉，两张盘都进不去）。 */
    @Test
    void overlappingChangesNeverOverwriteTheDriveJustActivated() throws Exception {
        ServerUsbKeyTests.insertDrive(server, "OLD", WebLoginFixture.MASTER_KEY_PAIR, keystore());
        Path blank = Files.createDirectories(server.resolve("media/BLANK")).resolve("complex-keys");
        RequestPostProcessor old = web.master();
        String first = challenge(old, "replace");
        String second = challenge(old, "replace");
        Path go = server.resolve("go");
        Files.deleteIfExists(server.resolve("args.log"));
        Files.writeString(server.resolve("bin/mount"), "#!/bin/bash\nfor i in $(seq 200); do [ -e '" + go + "' ] && break; sleep 0.1; done\nexit 0\n");
        try (var pool = Executors.newSingleThreadExecutor()) {
            var running = pool.submit(() -> submit(old, "replace", first, Map.of()));
            while (!running.isDone() && !(Files.exists(server.resolve("args.log")) && Files.readString(server.resolve("args.log")).startsWith("make"))) {
                Thread.sleep(20);
            }
            String overlapped = code(submit(old, "replace", second, Map.of()));
            Files.createFile(go);
            assertThat(code(running.get())).isEqualTo("200 ");
            assertThat(overlapped).isEqualTo("409 MASTER_KEY_CHANGE_CONFLICT");
        } finally {
            Files.writeString(server.resolve("bin/mount"), "#!/bin/bash\nexit 0\n");
            Files.deleteIfExists(go);
        }
        web.master(privateKey(blank));
    }

    /** 750-R4：换过钥匙之后，换之前取的挑战不能再用，两张盘都不会被改写。 */
    @Test
    void challengeIssuedBeforeAChangeIsVoidAfterIt() throws Exception {
        Path oldDrive = ServerUsbKeyTests.insertDrive(server, "OLD", WebLoginFixture.MASTER_KEY_PAIR, keystore());
        Path newDrive = Files.createDirectories(server.resolve("media/BLANK")).resolve("complex-keys");
        RequestPostProcessor old = web.master();
        String used = challenge(old, "replace");
        String waiting = challenge(old, "replace");
        data(submit(old, "replace", used, Map.of()));
        String drives = Files.readString(oldDrive.resolve("master_authority.key")) + Files.readString(newDrive.resolve("master_authority.key"));

        assertThat(code(submit(web.master(privateKey(newDrive)), "replace", waiting, Map.of()))).isEqualTo("403 MASTER_ACTION_CHALLENGE_INVALID");

        assertThat(Files.readString(oldDrive.resolve("master_authority.key")) + Files.readString(newDrive.resolve("master_authority.key"))).isEqualTo(drives);
    }

    /** 752-R1（PGM:868「不设出厂默认，启用提醒前必须填写，须同时配置上下限」「提醒只作提示……也不使旧钥匙失效」）。 */
    @Test
    void remindsTheMasterOnceThePeriodIsUpWithoutTouchingTheKey() throws Exception {
        RequestPostProcessor holder = web.master();
        JsonNode factory = data(call(get(KEYS).with(holder), null)).path("reminder");
        assertThat(factory.path("days").isNull()).isTrue();
        assertThat(factory.path("due").asBoolean()).isFalse();
        for (String wrong : List.of("{\"days\":180,\"min_days\":90}", "{\"days\":180,\"min_days\":365,\"max_days\":90}",
                "{\"days\":400,\"min_days\":90,\"max_days\":365}", "{\"days\":1,\"min_days\":0,\"max_days\":365}")) {
            assertThat(code(call(put(KEYS + "/reminder").with(holder), JSON.readTree(wrong)))).as(wrong).isEqualTo("400 VALIDATION_FAILED");
        }
        JsonNode set = data(call(put(KEYS + "/reminder").with(holder), Map.of("days", 180, "min_days", 90, "max_days", 365)));
        assertThat(set.path("days").asInt()).isEqualTo(180);
        assertThat(set.path("due").asBoolean()).isFalse();

        jdbc.update("UPDATE master_authority_keys SET activated_at = '2020-01-01T00:00:00Z'");
        JsonNode due = data(call(get(KEYS).with(holder), null)).path("reminder");
        assertThat(due.path("due").asBoolean()).isTrue();
        assertThat(due.path("active_days").asInt()).isGreaterThan(2000);
        web.master();
        assertThat(data(call(post(KEYS + "/reminder/acknowledge").with(holder), null)).path("due").asBoolean()).isFalse();
        assertThat(data(call(get(KEYS).with(holder), null)).at("/reminder/due").asBoolean()).isFalse();

        assertThat(data(call(put(KEYS + "/reminder").with(holder), JSON.readTree("{\"days\":null,\"min_days\":null,\"max_days\":null}")))
                .path("days").isNull()).isTrue();
        assertThat(jdbc.queryForList("SELECT event_name FROM audit_events WHERE event_name LIKE 'auth.master.key_reminder_%'"
                + " ORDER BY occurred_at DESC LIMIT 3", String.class)).containsExactly("auth.master.key_reminder_updated",
                "auth.master.key_reminder_acknowledged", "auth.master.key_reminder_updated");
    }

    private interface Extra {
        Map<String, Object> of(String challenge) throws Exception;
    }

    private MockHttpServletResponse change(RequestPostProcessor who, String type, Extra extra) throws Exception {
        String challenge = challenge(who, type);
        return submit(who, type, challenge, extra.of(challenge));
    }

    private String challenge(RequestPostProcessor who, String type) throws Exception {
        return data(call(post(KEYS + "/changes/challenge").with(who), Map.of("change_type", type))).path("challenge").asText();
    }

    private MockHttpServletResponse submit(RequestPostProcessor who, String type, String challenge, Map<String, Object> extra) throws Exception {
        Map<String, Object> body = new HashMap<>(extra);
        body.put("change_type", type);
        body.put("challenge", challenge);
        return call(post(KEYS + "/changes").with(who), body);
    }

    /** 新盘在电脑上做好时，网页带来的三样。 */
    private static Map<String, Object> newKey(KeyPair pair, PrivateKey signer, String keystore, String challenge) throws Exception {
        return Map.of("public_key", Base64.getEncoder().encodeToString(pair.getPublic().getEncoded()),
                "keystore_digest", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(keystore.getBytes(StandardCharsets.UTF_8))),
                "signature", WebLoginFixture.sign(signer, challenge));
    }

    /** 插盘登录：key 为 null 即盘插在服务器上。返回「状态码 失败码」。 */
    private String login(PrivateKey key) throws Exception {
        String challenge = data(call(post("/api/v1/auth/master/challenge").header("X-Terminal-Type", "web"), null)).path("challenge").asText();
        Map<String, Object> body = new HashMap<>(Map.of("challenge", challenge));
        if (key != null) {
            body.put("signature", WebLoginFixture.sign(key, challenge));
        }
        return code(call(post("/api/v1/auth/master/login").header("X-Terminal-Type", "web"), body));
    }

    private void assertCleansWecomMessage(RequestPostProcessor who) throws Exception {
        String s = String.valueOf(System.nanoTime());
        String base = "/api/v1/compliance/wecom/cleanup-previews";
        jdbc.update("INSERT INTO wecom_conversations (id, external_conversation_id, project_id) VALUES (?, ?, 'proj_cleanup')", "mkc_c_" + s, "mkc_c_" + s);
        jdbc.update("INSERT INTO wecom_messages (id, conversation_id, content_raw_ref, content_redacted, sent_at) VALUES (?, ?, '原文', '脱敏消息', now())",
                "mkc_m_" + s, "mkc_c_" + s);
        String preview = data(call(post(base).with(who), Map.of("items", List.of(Map.of("message_id", "mkc_m_" + s, "reason", "测试清理理由")))))
                .path("id").asText();
        try {
            String challenge = data(call(post(base + "/" + preview + "/challenge").with(who), null)).path("challenge").asText();
            data(call(post(base + "/" + preview + "/execute").with(who), Map.of("challenge", challenge)));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM wecom_messages WHERE id = ?", Integer.class, "mkc_m_" + s)).isZero();
        } finally {
            jdbc.update("DELETE FROM wecom_cleanup_previews WHERE id = ?", preview);
            jdbc.update("DELETE FROM wecom_messages WHERE id = ?", "mkc_m_" + s);
            jdbc.update("DELETE FROM wecom_conversations WHERE id = ?", "mkc_c_" + s);
        }
    }

    private MockHttpServletResponse call(MockHttpServletRequestBuilder request, Object body) throws Exception {
        if (body != null) {
            request.contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(body));
        }
        return mockMvc.perform(request).andReturn().getResponse();
    }

    static JsonNode data(MockHttpServletResponse response) throws Exception {
        assertThat(response.getStatus()).as(response.getContentAsString(StandardCharsets.UTF_8)).isEqualTo(200);
        return JSON.readTree(response.getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    /** 「状态码 失败码」，成功时失败码为空。 */
    static String code(MockHttpServletResponse response) throws Exception {
        return response.getStatus() + " " + JSON.readTree(response.getContentAsString(StandardCharsets.UTF_8)).path("detail_code").asText("");
    }

    private static String message(MockHttpServletResponse response) throws Exception {
        return JSON.readTree(response.getContentAsString(StandardCharsets.UTF_8)).path("message").asText();
    }

    private List<String> activeFingerprints() {
        return jdbc.queryForList("SELECT fingerprint FROM master_authority_keys WHERE status = 'active'", String.class);
    }

    private Map<String, Object> holderRow() {
        return jdbc.queryForMap("SELECT * FROM master_key_profile");
    }

    static String keystore() throws java.io.IOException {
        return ServerUsbKeyTests.keystore("现");
    }

    private static KeyPair keyPair() throws Exception {
        return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    static PrivateKey privateKey(Path drive) throws Exception {
        String pem = Files.readString(drive.resolve("master_authority.key")).replaceAll("-----[A-Z ]+-----|\\s", "");
        return KeyFactory.getInstance("Ed25519").generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(pem)));
    }

    private void assertRejected(String constraint, String sql, Object... args) {
        assertThatThrownBy(() -> jdbc.update(sql, args)).isInstanceOf(DataIntegrityViolationException.class)
                .hasMessageContaining("\"" + constraint + "\"");
    }
}
