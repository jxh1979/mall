package com.complex.platform.terminal;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.staff.StaffWorkPhoneAttendanceService;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 856 条 856-R1（操作员 2026-12-22「安卓设备只要不点退出，那么就一直保持登录状态。但是，如果工作人员点了下班打卡，或者交还了工作手机，
 * 那么所有的他登录的设备就自动退出了。」）：安卓四类终端的常驻登录不随时长失效，网页登录照旧 30 分钟；归还工作手机（同一笔记下班打卡）后
 * 持有人在所有设备上的登录立即失效，班中故障换机不算下班。
 */
@AutoConfigureMockMvc
@ActiveProfiles("prod")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}",
        "complex.database.credential-separation.enforced=false",
        "refund.tiered_authorization.enabled=true",
        "complex.auth.production.seed-admin.username=p0_prod_test_admin",
        "complex.auth.production.seed-admin.password=p0_prod_test_password",
        "ticket.credential.signing.secret=prod-test-ticket-signing-secret-32-bytes-minimum",
        "bar.invitation.signing.secret=prod-test-bar-invitation-signing-secret-32-bytes-minimum",
        "compliance.wecom.webhook.signing.secret=prod-test-wecom-webhook-signing-secret-32-bytes-minimum",
        "keyvault.keys.pii=prod-test-pii-keyvault-secret-32-bytes-minimum",
        "keyvault.keys.pii-index=prod-test-pii-index-blind-secret-32-bytes-minimum"
})
@Transactional
class AndroidStaySignedInProdHttpTests {

    private static final String MINE = "/api/v1/access/effective-permissions";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper objectMapper;
    @Autowired private SessionIssuer sessions;
    @Autowired private StaffWorkPhoneAttendanceService attendance;
    @Autowired private TerminalDeviceRepository devices;

    private final String digits = String.valueOf(System.nanoTime());
    private final String project = "常驻登录综合体" + digits;
    private final String holder = "常驻登录员工" + digits;
    private final String deviceId = "WP" + digits;
    private WebLoginFixture accounts;
    private RequestPostProcessor receiver;

    @BeforeEach
    void seed() throws Exception {
        accounts = new WebLoginFixture(mockMvc, jdbc);
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                project, project);
        accounts.staff(holder, "staff", project, null);
        receiver = accounts.staff("设备接收人" + digits, "staff", project, null, "terminal.device.bind");
        jdbc.update("""
                INSERT INTO staff_profiles (id, project_id, merchant_id, user_id, name, company_id,
                        registration_status, status, employment_status, created_at, updated_at)
                VALUES (?, ?, NULL, ?, '常驻登录员工', ?, 'approved', 'active', 'employed', now(), now())
                """, "档案" + digits, project, holder, project);
        jdbc.update("""
                INSERT INTO terminal_devices (id, device_id, device_code, terminal_type, binding_scope, staff_id, status,
                    bound_at, created_at, updated_at)
                VALUES (?, ?, ?, 'staff_work_phone', 'space', ?, 'bound', ?, now(), now())
                """, "设备" + digits, deviceId, deviceId, "档案" + digits, Timestamp.from(Instant.now().minusSeconds(7200)));
    }

    @Test
    void androidLoginOutlivesTheWebTimeoutAndStillEndsAtOnceWhenRevoked() throws Exception {
        List<String> android = List.of(login("staff_work_phone"), login("tablet"), login("kiosk"), login("staff_private_phone"));
        String web = login("web");
        jdbc.update("UPDATE auth_sessions SET access_expires_at = access_expires_at - interval '30 days',"
                + " refresh_expires_at = refresh_expires_at - interval '30 days' WHERE user_id = ?", holder);

        for (String token : android) {
            assertThat(statusWith(token)).isEqualTo(200);
        }
        assertThat(statusWith(web)).isEqualTo(401);

        sessions.revokeUserSessions(holder);
        for (String token : android) {
            assertThat(statusWith(token)).isEqualTo(401);
        }
    }

    @Test
    void returningTheWorkPhoneSignsTheHolderOutEverywhereButNotTheReceiver() throws Exception {
        List<String> everywhere = List.of(login("staff_work_phone"), login("staff_private_phone"), login("web"));

        mockMvc.perform(post("/api/v1/terminals/devices/return").with(receiver).contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("idempotency_key", "交还" + digits, "device_code", deviceId,
                                "has_pending_tasks", false, "reason", "本班手机实物归还"))))
                .andExpect(status().isOk());

        for (String token : everywhere) {
            assertThat(statusWith(token)).isEqualTo(401);
        }
        mockMvc.perform(get(MINE).with(receiver)).andExpect(status().isOk());
    }

    @Test
    void faultSwapDuringTheShiftKeepsTheHolderSignedIn() throws Exception {
        String phone = login("staff_work_phone");

        attendance.returned(devices.findByDeviceId(deviceId).orElseThrow(), Instant.now(), true);

        assertThat(statusWith(phone)).isEqualTo(200);
    }

    private String login(String terminalType) throws Exception {
        return objectMapper.readTree(mockMvc.perform(post("/api/v1/auth/login").header("X-Terminal-Type", terminalType)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("login_name", holder, "password", WebLoginFixture.PASSWORD,
                                "terminal_type", terminalType))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString()).at("/data/access_token").asText();
    }

    private int statusWith(String token) throws Exception {
        return mockMvc.perform(get(MINE).header("Authorization", "Bearer " + token)).andReturn().getResponse().getStatus();
    }
}
