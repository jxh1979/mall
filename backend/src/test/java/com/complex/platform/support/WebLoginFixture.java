package com.complex.platform.support;

// 文件版本：V0.03

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.security.BrowserDeviceRegistry;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.util.Base64;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第十八批 DN 段 R1 意见 7：后台账号走真实网页登录（prod 档：登录接口发的访问令牌、XSRF 与浏览器设备编号 Cookie，请求带 X-XSRF-TOKEN 与 X-Terminal-Type: web），
 * 经真实授权链；最高权限走 USB 签名破窗登录（挑战＋Ed25519 签名）。建账号同 {@link StaffRequestFixture}（accountType、organization_id、merchant_id、显式权限码），
 * 另设登录口令；角色名中文加纯数字后缀（不开测试事务的用例会把它留库）。用最高权限的测试类在 @DynamicPropertySource 里调 {@link #masterPublicKey}。
 */
public final class WebLoginFixture {

    public static final String PASSWORD = "b138-web-login-probe-password";
    public static final KeyPair MASTER_KEY_PAIR = generateMasterKeyPair();
    private static final ObjectMapper JSON = new ObjectMapper();

    private final MockMvc mockMvc;
    private final JdbcTemplate jdbc;
    private final Set<String> created = new HashSet<>();

    public WebLoginFixture(MockMvc mockMvc, JdbcTemplate jdbc) {
        this.mockMvc = mockMvc;
        this.jdbc = jdbc;
    }

    /** 本夹具最高权限破窗登录用的公钥。 */
    public static void masterPublicKey(DynamicPropertyRegistry registry) {
        registry.add("complex.auth.master.public-key", () -> Base64.getEncoder().encodeToString(MASTER_KEY_PAIR.getPublic().getEncoded()));
    }

    /** 建账号（同一编号只建一次）并真实网页登录。 */
    public RequestPostProcessor staff(String userId, String accountType, String organizationId, String merchantId, String... permissions)
            throws Exception {
        if (created.add(userId)) {
            String role = "role_" + userId;
            jdbc.update("INSERT INTO roles (id, role_name, description, data_scope, status, created_at)"
                    + " VALUES (?, ?, '网页登录回归', 'project', 'active', now())", role, "网页登录回归角色" + System.nanoTime());
            for (String code : permissions) {
                jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?)", role, code);
            }
            jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                    + " VALUES (?, ?, ?, ?, ?, 'active', now())", userId, userId, accountType, organizationId, merchantId);
            jdbc.update("""
                    INSERT INTO auth_credentials (user_id, password_hash, password_algo, failed_attempt_count, locked_until,
                                                  password_changed_at, status, created_at, updated_at)
                    VALUES (?, ?, 'bcrypt', 0, NULL, now(), 'active', now(), now())
                    """, userId, new BCryptPasswordEncoder(10).encode(PASSWORD));
            jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", userId, role);
        }
        return session(mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("login_name", userId, "password", PASSWORD))))
                .andExpect(status().isOk()).andReturn());
    }

    /** 最高权限：USB 签名破窗登录，请求头与后台登录页一致（报 web、没有会话 Cookie）。 */
    public RequestPostProcessor master() throws Exception {
        return master(MASTER_KEY_PAIR.getPrivate());
    }

    /** 换过钥匙之后，用新盘里的私钥登录。 */
    public RequestPostProcessor master(PrivateKey key) throws Exception {
        MvcResult challenge = mockMvc.perform(post("/api/v1/auth/master/challenge").header("X-Terminal-Type", "web"))
                .andExpect(status().isOk()).andReturn();
        String text = JSON.readTree(challenge.getResponse().getContentAsString()).at("/data/challenge").asText();
        return session(mockMvc.perform(post("/api/v1/auth/master/login").header("X-Terminal-Type", "web")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(JSON.writeValueAsString(Map.of("challenge", text, "signature", sign(key, text)))))
                .andExpect(status().isOk()).andReturn());
    }

    /** 网页读盘签名：Ed25519 签一段文本，返回 Base64。 */
    public static String sign(PrivateKey key, String text) throws Exception {
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(key);
        signer.update(text.getBytes(StandardCharsets.UTF_8));
        return Base64.getEncoder().encodeToString(signer.sign());
    }

    private static RequestPostProcessor session(MvcResult login) {
        Cookie access = login.getResponse().getCookie("admin_access_token");
        Cookie csrf = login.getResponse().getCookie("XSRF-TOKEN");
        Cookie device = login.getResponse().getCookie(BrowserDeviceRegistry.COOKIE);
        return request -> {
            request.setCookies(access, csrf, device);
            request.addHeader("X-XSRF-TOKEN", csrf.getValue());
            request.addHeader("X-Terminal-Type", "web");
            return request;
        };
    }

    private static KeyPair generateMasterKeyPair() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }
}
