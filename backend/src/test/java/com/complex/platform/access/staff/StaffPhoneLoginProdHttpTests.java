package com.complex.platform.access.staff;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.api.ApiException;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.assertj.core.api.Assertions;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/** 第十八批 FJ 段第 852 条（规矩 81）：员工用档案里的手机号登录，换号即换登录号，一个手机号只归一个在职员工账号；库里不落明文号码（PGM:876）。 */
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
@Transactional
class StaffPhoneLoginProdHttpTests {

    private static final String INITIAL = "b186-initial-password";
    private static final String[] HR = {"staff.profile.review", "staff.profile.view", "access.user.view"};

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private JdbcStaffRepository staff;
    @Autowired private StaffApprovalService approvals;
    @Autowired private StaffLoginNames loginNames;
    @Autowired private PlatformTransactionManager transactions;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_phl_" + s;
    private final String tail = s.substring(s.length() - 7);
    private final String phone = "1390" + tail;
    private final String newPhone = "1371" + tail;

    /** 批准入职后用档案手机号（登记与输入都可带国别码、空格、横线）登录，账号编号照旧能登；登录结果、账号列表、通知与整个库里都没有明文号码。 */
    @Test
    void approvedEmployeeLogsInWithTheProfilePhoneOrTheAccountNumber() throws Exception {
        RequestPostProcessor hr = hr();
        String written = "+86 " + phone.substring(0, 3) + "-" + phone.substring(3, 7) + "-" + phone.substring(7);
        String profile = registered(written);

        approve(hr, profile).andExpect(status().isOk());

        String login = body(login(phone).andExpect(status().isOk()).andExpect(jsonPath("$.data.user.id").value("usr_" + profile))
                .andExpect(jsonPath("$.data.user.username").value("staff_" + profile)));
        login(written).andExpect(status().isOk());
        login("staff_" + profile).andExpect(status().isOk()).andExpect(jsonPath("$.data.user.id").value("usr_" + profile));
        // 第 963、1025 条：账号列表带员工档案姓名（解密后的），没有档案的账号不带这一项
        String users = body(mockMvc.perform(get("/api/v1/access/users").with(hr)).andExpect(status().isOk()));
        assertThat(JsonPath.<List<String>>read(users, "$.data.items[?(@.username == 'staff_" + profile + "')].staff_name")).containsExactly("收银员甲");
        assertThat(JsonPath.<List<Map<String, Object>>>read(users, "$.data.items[?(@.id == 'usr_phl_hr_" + s + "')]"))
                .singleElement().satisfies(row -> assertThat(row).doesNotContainKey("staff_name"));
        String token = json.readTree(login).at("/data/access_token").asText();
        assertThat(body(mockMvc.perform(get("/api/v1/staff/notices").header("Authorization", "Bearer " + token)).andExpect(status().isOk())))
                .contains("手机号登录");
        assertNoPlaintext(phone);
    }

    /** 同一手机号已有在职员工账号：第二张入职单批不了；前一位离职后不占号，新员工批准后用这个号登录的是新账号。 */
    @Test
    void onePhoneBelongsToOneEmployeeInService() throws Exception {
        RequestPostProcessor hr = hr();
        String first = registered(phone);
        String second = registered(phone);
        approve(hr, first).andExpect(status().isOk());

        approve(hr, second).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("STAFF_PHONE_IN_USE"))
                .andExpect(jsonPath("$.message").value(containsString("在职员工")));
        jdbc.update("UPDATE staff_profiles SET employment_status = 'departed' WHERE id = ?", first);
        // 离职员工的号、没登记过的号、密码错，报同一个错，看不出号码有没有登记
        login(phone).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.detail_code").value("INVALID_CREDENTIALS"));
        login(newPhone).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.detail_code").value("INVALID_CREDENTIALS"));
        approve(hr, second).andExpect(status().isOk());

        login(phone).andExpect(status().isOk()).andExpect(jsonPath("$.data.user.id").value("usr_" + second));
        login(phone, "wrong-password").andExpect(status().isUnauthorized()).andExpect(jsonPath("$.detail_code").value("INVALID_CREDENTIALS"));

        // 离职员工复职：原号已归新员工，不许抢回；先在档案里换号再复职，用新号登录
        Assertions.assertThatThrownBy(() -> reinstate(first)).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo("STAFF_PHONE_IN_USE"));
        changePhone(hr, first, newPhone).andExpect(status().isOk());
        login(newPhone).andExpect(status().isUnauthorized());
        reinstate(first);
        login(newPhone).andExpect(status().isOk()).andExpect(jsonPath("$.data.user.id").value("usr_" + first));
    }

    /** 在档案里换手机号：旧号登不进、新号能登；换成别的在职员工的号、不是手机号的都拒绝且不改档案；留痕只写脱敏号码。 */
    @Test
    void changingThePhoneInTheProfileChangesTheLoginPhone() throws Exception {
        RequestPostProcessor hr = hr();
        String profile = registered(phone);
        String other = registered(newPhone);
        approve(hr, profile).andExpect(status().isOk());
        approve(hr, other).andExpect(status().isOk());

        changePhone(hr, profile, newPhone).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("STAFF_PHONE_IN_USE"));
        changePhone(hr, profile, "12345").andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("STAFF_PHONE_INVALID"));
        changePhone(new WebLoginFixture(mockMvc, jdbc).staff("usr_phl_o_" + s, "staff", "prj_phl_o_" + s, null, HR), profile, "1382" + tail)
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("CROSS_ORG_FORBIDDEN"));
        login(phone).andExpect(status().isOk());

        changePhone(hr, profile, "1382-" + tail).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.phone").value("138****" + tail.substring(3)));

        login(phone).andExpect(status().isUnauthorized());
        login("1382" + tail).andExpect(status().isOk()).andExpect(jsonPath("$.data.user.id").value("usr_" + profile));
        String audit = jdbc.queryForObject("SELECT metadata::text FROM audit_events WHERE event_name = 'staff.profile.phone_changed' AND business_id = ?",
                String.class, profile);
        assertThat(audit).contains("本人换号");
        assertNoPlaintext(phone, "1382" + tail);
    }

    /** 没登记手机号的入职单批不了，提示去档案补手机号；补上后即可批准并登录。 */
    @Test
    void registrationWithoutPhoneMustBeCompletedBeforeApproval() throws Exception {
        RequestPostProcessor hr = hr();
        String profile = registered(null);

        approve(hr, profile).andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("STAFF_PHONE_INVALID"))
                .andExpect(jsonPath("$.message").value(containsString("手机号")));
        changePhone(hr, profile, phone).andExpect(status().isOk());
        approve(hr, profile).andExpect(status().isOk());
        login(phone).andExpect(status().isOk());
    }

    /** 同一刻给两个人登记同一个号：后到的等前一笔提交后再核，只有一个成。 */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void twoEmployeesCannotTakeOnePhoneAtTheSameMoment() throws Exception {
        String first = "usr_并发员工" + s + "1";
        String second = "usr_并发员工" + s + "2";
        TransactionTemplate tx = new TransactionTemplate(transactions);
        try {
            for (String user : List.of(first, second)) {
                jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, status, created_at) VALUES (?, ?, 'staff', ?, 'active', now())",
                        user, user, project);
                staff.saveProfile(new StaffProfileRecord("staff_" + user, project, null, user, "并发员工", null, null, null,
                        "approved", null, null, null, "active", Instant.now(), Instant.now()));
            }
            CompletableFuture<Throwable> later = tx.execute(status -> {
                loginNames.assign(first, phone);
                CompletableFuture<Throwable> waiting = CompletableFuture.supplyAsync(() -> Assertions.catchThrowable(
                        () -> tx.executeWithoutResult(inner -> loginNames.assign(second, phone))));
                Assertions.assertThatThrownBy(() -> waiting.get(1, TimeUnit.SECONDS)).isInstanceOf(TimeoutException.class);
                return waiting;
            });
            assertThat(later.get(20, TimeUnit.SECONDS)).isInstanceOfSatisfying(ApiException.class,
                    e -> assertThat(e.code()).isEqualTo("STAFF_PHONE_IN_USE"));
        } finally {
            jdbc.update("DELETE FROM staff_profiles WHERE user_id IN (?, ?)", first, second);
            jdbc.update("DELETE FROM access_users WHERE id IN (?, ?)", first, second);
        }
    }

    /** 手工开外部协作账号，登录名填成手机号（带横线也算）的拒绝。 */
    @Test
    void manualAccountCannotUseAPhoneAsLoginName() throws Exception {
        RequestPostProcessor manager = new WebLoginFixture(mockMvc, jdbc).staff("usr_phl_m_" + s, "staff", project, null, "access.user.manage");

        send(manager, "/api/v1/access/users", Map.of("idempotency_key", "phl-" + s, "username", "1390-" + tail, "password", INITIAL,
                "account_type", "outsourced_vendor", "organization_id", project))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("登录名不能填手机号"));
    }

    /** 直接翻全库每张表的每一列。 */
    private void assertNoPlaintext(String... phones) {
        for (String table : jdbc.queryForList("SELECT quote_ident(tablename) FROM pg_tables WHERE schemaname = 'public'", String.class)) {
            for (String number : phones) {
                assertThat(jdbc.queryForObject("SELECT count(*) FROM " + table + " t WHERE t::text LIKE ?", Integer.class, "%" + number + "%"))
                        .as("%s 里的明文手机号", table).isZero();
            }
        }
    }

    private RequestPostProcessor hr() throws Exception {
        return new WebLoginFixture(mockMvc, jdbc).staff("usr_phl_hr_" + s, "staff", project, null, HR);
    }

    private String registered(String staffPhone) {
        Instant now = Instant.now();
        return staff.saveProfile(new StaffProfileRecord("staff_phl_" + System.nanoTime(), project, null, null, "收银员甲", staffPhone, null, null,
                "submitted", null, null, null, "active", now, now)).id();
    }

    /** 复职：状态变更复核已通过、到点落地。 */
    private void reinstate(String profile) {
        String review = "rev_phl_" + System.nanoTime();
        jdbc.update("""
                INSERT INTO supervisor_review_decisions (review_id, policy_code, action_type, object_type, object_id, blocked, review_status,
                                                         required_level, evaluated_at)
                VALUES (?, 'staff_employment_status', 'staff.employment_status.change', 'staff_profile', ?, TRUE, 'approved', 1, now())
                """, review, profile);
        staff.saveEmploymentStatusRevision(review, profile, "usr_" + profile, "departed", "employed", "复职", "usr_phl_hr_" + s,
                Instant.now().minusSeconds(60));
        approvals.applyEmploymentStatus(review, Instant.now());
    }

    private ResultActions approve(RequestPostProcessor who, String profile) throws Exception {
        return send(who, "/api/v1/staff/registrations/" + profile + "/review",
                Map.of("idempotency_key", "phl-" + System.nanoTime(), "decision", "approve", "initial_password", INITIAL));
    }

    private ResultActions changePhone(RequestPostProcessor who, String profile, String to) throws Exception {
        return send(who, "/api/v1/staff/profiles/" + profile + "/phone", Map.of("phone", to, "reason", "本人换号"));
    }

    private ResultActions login(String loginName) throws Exception {
        return login(loginName, INITIAL);
    }

    private ResultActions login(String loginName, String password) throws Exception {
        return mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("login_name", loginName, "password", password))));
    }

    private ResultActions send(RequestPostProcessor who, String path, Map<String, String> body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(new HashMap<>(body))));
    }

    private static String body(ResultActions result) throws Exception {
        return result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}
