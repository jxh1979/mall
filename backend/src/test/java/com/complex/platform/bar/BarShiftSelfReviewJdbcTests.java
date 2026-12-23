package com.complex.platform.bar;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 ED 段第 639 条（2026-12-01 判-5 操作员选「三处都拦，不能自己确认自己」，最高权限除外；BSM:1082「当班收银员与接班人双方确认签字……
 * 财务跟班见证后归档」）：当班收银员不能复核自己班次的差额，交班双方不能见证自己的交班。
 * 失败的请求会把测试事务标成只回滚，之后班结的准入闸即按失败关闭——各用例先把要班结的班次都班结完再发预期失败的请求。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class BarShiftSelfReviewJdbcTests {

    private static final String[] CASHIER_AND_FINANCE = {"bar.shift.manage", "bar.shift.close", "finance.daily_close.manage",
            "evidence.attachment.create"};

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = String.valueOf(System.nanoTime());
    private final String bar = "bar_bss_" + s;
    private final String ownerId = "usr_bss_a_" + s;
    private final String memberId = "usr_bss_b_" + s;
    private final String successorId = "usr_bss_c_" + s;
    private final String adminId = "usr_bss_p_" + s;
    private RequestPostProcessor owner;
    private RequestPostProcessor member;
    private RequestPostProcessor successor;
    private RequestPostProcessor finance;
    private RequestPostProcessor admin;

    @BeforeEach
    void seed() {
        String project = "project_bss_" + s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at)"
                + " VALUES (?, 'complex', '交班互相监督综合体', 'active', now(), now())", project);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at, project_id)"
                + " VALUES (?, '交班互相监督酒吧', 'bar', 'active', now(), now(), ?)", bar, project);
        // 班结过合同准入闸：本酒吧有一份含酒吧业务的生效合同。
        jdbc.update("INSERT INTO contracts(id,merchant_id,contract_subject_id,settlement_subject_id,effective_date,expiry_date,"
                + "lifecycle_status,allowed_business_scope,created_at,updated_at) VALUES(?,?,?,?,current_date-1,current_date+365,"
                + "'effective','[\"bar\"]'::jsonb,now(),now())", "bss_ct_" + s, bar, bar, bar);
        StaffRequestFixture staffs = new StaffRequestFixture(jdbc);
        owner = staffs.staff(ownerId, "staff", project, bar, CASHIER_AND_FINANCE);
        member = staffs.staff(memberId, "staff", project, bar, CASHIER_AND_FINANCE);
        successor = staffs.staff(successorId, "staff", project, bar, CASHIER_AND_FINANCE);
        finance = staffs.staff("usr_bss_f_" + s, "staff", project, null, "finance.daily_close.manage", "evidence.attachment.create");
        admin = staffs.staff(adminId, "platform_admin", null, null, CASHIER_AND_FINANCE);
    }

    /** 开班人与钱箱成员都不能复核本班差额，交班双方与成员都不能见证；被拒不占幂等键，另一财务用同一键照办。 */
    @Test
    void cashiersCannotReviewAndHandoverPartiesCannotWitness() throws Exception {
        String shift = open(owner, ownerId);
        action(member, shift, "join", Map.of("idempotency_key", "bss-join-" + s)).andExpect(status().isOk());
        close(owner, shift, 19_900, successorId);

        String resolveKey = "bss-resolve-" + s;
        forbidden(action(owner, shift, "resolve", Map.of("idempotency_key", resolveKey)));
        forbidden(action(member, shift, "resolve", Map.of("idempotency_key", resolveKey)));
        assertThat(jdbc.queryForObject("SELECT needs_review FROM bar_shifts WHERE id = ?", Boolean.class, shift)).isTrue();
        Map<String, Object> repayment = BarShiftResolveJdbcTests.repayment(mockMvc, finance, shift, resolveKey, 100);
        repayment.put("responsible_user_id", ownerId);
        action(finance, shift, "resolve", repayment).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.needs_review").value(false));

        sign(owner, shift, "a");
        sign(member, shift, "b");
        sign(successor, shift, "c");
        Map<String, Object> witness = Map.of("idempotency_key", "bss-witness-" + s);
        forbidden(action(owner, shift, "witness", witness));
        forbidden(action(member, shift, "witness", witness));
        forbidden(action(successor, shift, "witness", witness));
        action(finance, shift, "witness", witness).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.witnessed_at").isNotEmpty());
    }

    /** 接班人兼财务可以复核上一班的差额（差额不是他的）。 */
    @Test
    void successorMayReviewThePreviousShift() throws Exception {
        String shift = open(owner, ownerId);
        close(owner, shift, 19_900, successorId);
        action(successor, shift, "resolve", BarShiftResolveJdbcTests.repayment(mockMvc, successor, shift, "bss-next-" + s, 100))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.resolved_by_user_id").value(successorId));
    }

    /** 没有接班人的最后一班：代接班人签字并见证是同一步，开班人兼财务同样不能自己办。 */
    @Test
    void lastShiftCannotBeWitnessedByItsOwnCashier() throws Exception {
        String shift = open(owner, ownerId);
        close(owner, shift, 20_000, null);
        sign(owner, shift, "last");
        Map<String, Object> witness = Map.of("idempotency_key", "bss-last-" + s);
        forbidden(action(owner, shift, "witness", witness));
        action(finance, shift, "witness", witness).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.successor_signed_at").isNotEmpty());
    }

    /** 最高权限除外：平台管理员代开代结、收银员为最高权限的班次，最高权限本人可复核并见证。 */
    @Test
    void masterAuthorityIsExempt() throws Exception {
        RequestPostProcessor master = master();
        String shift = open(admin, SessionIssuer.MASTER_USER_ID);
        close(admin, shift, 19_900, null);
        action(master, shift, "resolve", BarShiftResolveJdbcTests.repayment(mockMvc, master, shift, "bss-master-" + s, 100))
                .andExpect(status().isOk());
        sign(master, shift, "master");
        action(master, shift, "witness", Map.of("idempotency_key", "bss-master-w-" + s)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.witnessed_by_user_id").value(SessionIssuer.MASTER_USER_ID));
    }

    /** 平台管理员不在例外内。 */
    @Test
    void platformAdminIsNotExempt() throws Exception {
        String shift = open(admin, adminId);
        close(admin, shift, 19_900, null);
        forbidden(action(admin, shift, "resolve", Map.of("idempotency_key", "bss-admin-" + s)));
    }

    // ---------- helpers ----------

    private static void forbidden(ResultActions result) throws Exception {
        result.andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("SINGLE_HAND_CLOSE_FORBIDDEN"));
    }

    /** 开班（备用金 200 元，无收款），返回班次号。 */
    private String open(RequestPostProcessor who, String cashierId) throws Exception {
        return CustomerTicketPaymentFixture.read(mockMvc.perform(post("/api/v1/bar/shifts/open").with(who)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "bss-open-" + s, "bar_id", bar,
                                "cashier_user_id", cashierId, "opening_cash_cent", 20_000))))
                .andExpect(status().isOk()), "$.data.id");
    }

    private void close(RequestPostProcessor who, String shiftId, long declaredCashCent, String handoverTo) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("idempotency_key", "bss-close-" + s, "declared_cash_cent", declaredCashCent));
        if (handoverTo != null) {
            body.put("handover_to_user_id", handoverTo);
        }
        action(who, shiftId, "close", body).andExpect(status().isOk());
    }

    private void sign(RequestPostProcessor who, String shiftId, String tag) throws Exception {
        action(who, shiftId, "sign", Map.of("idempotency_key", "bss-sign-" + tag + "-" + s)).andExpect(status().isOk());
    }

    private ResultActions action(RequestPostProcessor who, String shiftId, String action, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post("/api/v1/bar/shifts/" + shiftId + "/" + action).with(who)
                .contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    /** 最高权限本人（保留超管账号，无商户），经后台 Web 终端。 */
    private static RequestPostProcessor master() {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME,
                SessionIssuer.MASTER_ACCOUNT_TYPE, "platform-company", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }
}
