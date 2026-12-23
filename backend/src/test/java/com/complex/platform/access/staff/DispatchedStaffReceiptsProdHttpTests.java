package com.complex.platform.access.staff;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.gate.TerminalIdentityHolder;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 第十八批 ER 段第 561 条 561-R1（BSM:1144「其他公司的人员派驻到某家酒吧工作期间，由该酒吧负责排班、现场考勤和履约调度」；第十八批裁决 46 按该酒吧营业日判）：
 * 派驻结束后，酒吧仍能查、核派驻期内本店设备上的领取事件；派驻结束之后发生的、别家设备上的照旧不给。派驻期按事件发生的时刻判：有核实时间用核实时间，
 * 否则用该次领用手机的时刻。第 560 条 560-R1（PGM:272）：领取事件与核时审批历史带班次起止。
 *
 * <p>prod 档真实网页登录、真库、真接口（蛇形键），日期固定；代补报在员工机上办，直调服务。夹具随测试事务回滚。派驻 2025 年 7 月 1 日至 5 日，
 * 本店营业日起点为出厂 10:00；事件都在派驻结束后的 7 月 8 日才传到。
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
@Transactional
class DispatchedStaffReceiptsProdHttpTests {

    private static final String EVENTS = "/api/v1/staff/attendance/receipt-events";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private StaffWorkPhoneAttendanceService phones;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_dsr_" + s;
    private final String barCompany = "be_dsr_bar_" + s;
    private final String staffCompany = "be_dsr_emp_" + s;
    private final String bar = "bar_dsr_a_" + s;
    private final String otherBar = "bar_dsr_b_" + s;
    private final String dispatched = "usr_dsr_e_" + s;
    private final String own = "usr_dsr_o_" + s;
    private final String managerId = "usr_dsr_m_" + s;
    private RequestPostProcessor manager;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "派驻核时综合体" + s);
        for (String company : List.of(barCompany, staffCompany)) {
            jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at) VALUES (?, ?, 'management_company',"
                    + " 'active', now(), now())", company, "派驻核时公司" + (++seq) + s);
        }
        jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", barCompany, project);
        for (String store : List.of(bar, otherBar)) {
            jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, business_entity_id, contract_entity_id, settlement_entity_id, project_id,"
                    + " status, created_at, updated_at) VALUES (?, ?, 'bar', ?, ?, ?, ?, 'active', now(), now())", store, "派驻核时酒吧" + (++seq) + s,
                    barCompany, barCompany, barCompany, project);
        }
        employee(dispatched, staffCompany, null, staffCompany);
        employee(own, project, bar, barCompany);
        dispatch(dispatched, staffCompany);
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        manager = web.staff(managerId, "staff", project, bar, "staff.shift.manage", "staff.attendance.view");
        String superior = "usr_dsr_s_" + s;
        web.staff(superior, "staff", project, bar, "governance.supervisor_review.approve");
        for (String user : List.of(managerId, superior)) {
            jdbc.update("INSERT INTO staff_level_assignments (user_id, staff_level_id, organization_id) VALUES (?, 'lvl_m3_upper', ?)", user, project);
        }
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", managerId, superior);
    }

    /** 列表只出派驻期内本店设备上的：含结束日当晚过零点后的，不含次日营业日起点后的与别家设备上的。 */
    @Test
    void endedDispatchStillListsItsOwnReceipts() throws Exception {
        String inside = receipt(dispatched, bar, "2025-07-03T21:50", null);
        String lastNight = receipt(dispatched, bar, "2025-07-06T00:30", null);
        receipt(dispatched, bar, "2025-07-06T10:30", null);
        receipt(dispatched, otherBar, "2025-07-03T21:50", null);

        // 修复前红：按此刻判派驻，403 STAFF_SCOPE_MISMATCH
        assertThat(rows(EVENTS + "?user_id=" + dispatched).findValuesAsText("id")).containsExactlyInAnyOrder(inside, lastNight);
    }

    @Test
    void endedDispatchStillSubmitsItsOwnReceipts() throws Exception {
        String night = shift(dispatched, "2025-07-03", "22:00", "2025-07-04T06:00");
        String last = shift(dispatched, "2025-07-05", "22:00", "2025-07-06T06:00");
        String inside = receipt(dispatched, bar, "2025-07-03T21:50", null);
        String lastNight = receipt(dispatched, bar, "2025-07-06T00:30", null);
        String after = receipt(dispatched, bar, "2025-07-06T10:30", null);
        String elsewhere = receipt(dispatched, otherBar, "2025-07-03T21:50", null);

        // 修复前红：403 STAFF_SCOPE_MISMATCH
        review(inside, night, "2025-07-03T21:55").andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("pending"));
        review(lastNight, last, "2025-07-06T00:35").andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("pending"));
        mockMvc.perform(get(EVENTS + "/" + inside + "/reviews").with(manager)).andExpect(status().isOk());
        denied(review(after, last, "2025-07-06T10:35"));
        denied(review(elsewhere, night, "2025-07-03T21:55"));
        denied(mockMvc.perform(get(EVENTS + "/" + after + "/reviews").with(manager)));
    }

    /** PGM:659 商户隔离：同公司别家店的员工不算本店管理范围内的人，派驻过来的照样只给派驻期内本店设备上的，没派驻过来的不给。 */
    @Test
    void sisterBarStaffOfTheSameCompanyIsLimitedToTheDispatch() throws Exception {
        String sister = "usr_dsr_w_" + s;
        String idle = "usr_dsr_i_" + s;
        employee(sister, project, otherBar, barCompany);
        employee(idle, project, otherBar, barCompany);
        dispatch(sister, barCompany);
        String inside = receipt(sister, bar, "2025-07-03T21:50", null);
        receipt(sister, bar, "2025-07-07T21:50", null);
        String elsewhere = receipt(sister, otherBar, "2025-07-03T21:50", null);

        // 修复前红：只比账号归属与公司，三条全列出
        assertThat(rows(EVENTS + "?user_id=" + sister).findValuesAsText("id")).containsExactly(inside);
        denied(review(elsewhere, shift(sister, "2025-07-03", "22:00", "2025-07-04T06:00"), "2025-07-03T21:55"));
        denied(mockMvc.perform(get(EVENTS + "?user_id=" + idle).with(manager)));
    }

    /** 派驻结束后在原工作手机上：只列派驻期内的历史领用，只能代补报派驻期内的事件。 */
    @Test
    void endedDispatchStillRecoversItsOwnReceiptsOnTheOriginalPhone() {
        String device = phone(bar);
        String inside = context(dispatched, device, "2025-07-03T21:50");
        String after = context(dispatched, device, "2025-07-07T21:50");
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(
                new AccessActor(managerId, managerId, "staff", project, bar, "active"), null, List.of()));
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.setAttribute("com.complex.platform.gate.verified_terminal",
                new TerminalIdentityHolder.VerifiedTerminal("staff_work_phone", device, true));
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        try {
            // 修复前红：按此刻判派驻，STAFF_SCOPE_MISMATCH
            assertThatCode(() -> phones.historicalContexts(dispatched)).doesNotThrowAnyException();
            assertThat(phones.historicalContexts(dispatched)).extracting(StaffWorkPhoneAttendanceService.Context::id).containsExactly(inside);
            assertThat(phones.recover(recovery(device, inside)).status()).isEqualTo("pending_review");
            assertThatThrownBy(() -> phones.recover(recovery(device, after)))
                    .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("STAFF_SCOPE_MISMATCH"));
        } finally {
            RequestContextHolder.resetRequestAttributes();
            SecurityContextHolder.clearContext();
        }
    }

    /** 560-R1：领取事件、核时提交返回与审批历史带班次起止；没关联班次的为空。 */
    @Test
    void receiptEventsAndReviewsCarryShiftTimes() throws Exception {
        String shift = shift(own, "2025-07-03", "22:00", "2025-07-04T06:00");
        String linked = receipt(own, bar, "2025-07-03T21:50", shift);
        String unlinked = receipt(own, bar, "2025-07-03T21:50", null);

        for (JsonNode row : rows(EVENTS + "?user_id=" + own)) {
            if (linked.equals(row.path("id").asText())) {
                // 修复前红：只有班次编号
                assertThat(row.path("shift_start_at").asText()).isEqualTo("2025-07-03T14:00:00Z");
                assertThat(row.path("shift_end_at").asText()).isEqualTo("2025-07-03T22:00:00Z");
            } else {
                assertThat(row.path("id").asText()).isEqualTo(unlinked);
                assertThat(row.path("shift_start_at").asText(null)).isNull();
            }
        }
        review(unlinked, shift, "2025-07-03T21:55").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.shift_start_at").value("2025-07-03T14:00:00Z"));
        JsonNode history = rows(EVENTS + "/" + unlinked + "/reviews");
        assertThat(history.findValuesAsText("shift_start_at")).containsExactly("2025-07-03T14:00:00Z");
        assertThat(history.findValuesAsText("shift_end_at")).containsExactly("2025-07-03T22:00:00Z");
    }

    // ── 夹具 ─────────────────────────────────────────────────────────────────────────────────────

    private void employee(String user, String organization, String merchant, String company) {
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'staff', ?, ?, 'active', now())", user, user, organization, merchant);
        jdbc.update("INSERT INTO staff_profiles (id, project_id, merchant_id, user_id, name, company_id, registration_status, status, employment_status,"
                + " created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, 'approved', 'active', 'employed', now(), now())",
                "stf_" + user, organization, merchant, user, "派驻核时员工" + (++seq) + s, company);
    }

    private void dispatch(String user, String company) {
        jdbc.update("INSERT INTO staff_dispatch_records (id, user_id, company_id, merchant_id, project_id, start_date, end_date, status, note, created_by,"
                + " created_at) VALUES (?, ?, ?, ?, ?, DATE '2025-07-01', DATE '2025-07-05', 'ended', '派驻到酒吧', 'fixture-dsr', now())",
                "dsp_dsr_" + (++seq) + "_" + s, user, company, bar, project);
    }

    private String shift(String user, String day, String start, String end) {
        String id = "shf_dsr_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO staff_shift_schedules (id, user_id, work_date, start_at, end_at, created_by, created_at, updated_at, project_id)"
                + " VALUES (?, ?, ?, ?, ?, 'fixture-dsr', now(), now(), ?)", id, user, LocalDate.parse(day), ts(day + "T" + start), ts(end), project);
        return id;
    }

    private String phone(String merchant) {
        String n = (++seq) + "_" + s;
        jdbc.update("INSERT INTO spaces (id, project_id, merchant_id, space_name, space_type, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, '卡座区', 'unit', 'active', now(), now())", "spc_dsr_" + n, project, merchant);
        jdbc.update("INSERT INTO terminal_devices (id, device_id, device_code, terminal_type, binding_scope, bound_space_id, location_point_id, status,"
                + " bound_at, created_at, updated_at, merchant_id) VALUES (?, ?, ?, 'staff_work_phone', 'space', ?, ?, 'bound', now(), now(), now(), ?)",
                "td_dsr_" + n, "phone_dsr_" + n, "phone_dsr_" + n, "spc_dsr_" + n, "spc_dsr_" + n, merchant);
        return "phone_dsr_" + n;
    }

    private String context(String user, String device, String bindingAt) {
        String id = "ctx_dsr_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO staff_work_phone_contexts (id, device_id, binding_at, staff_profile_id, user_id, created_at) VALUES (?, ?, ?, ?, ?, now())",
                id, device, ts(bindingAt), "stf_" + user, user);
        return id;
    }

    /** 该员工某刻领用某店工作手机后留下的一条待核领取事件。 */
    private String receipt(String user, String merchant, String bindingAt, String shift) {
        String device = phone(merchant);
        String context = context(user, device, bindingAt);
        String id = "wpe_dsr_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO staff_work_phone_events (id, submitted_by, device_id, context_id, method, payload, user_id, shift_id, status, received_at)"
                + " VALUES (?, ?, ?, ?, 'nfc', '{}'::jsonb, ?, ?, 'pending_review', ?)", id, user, device, context, user, shift, ts("2025-07-08T12:00"));
        return id;
    }

    private StaffWorkPhoneAttendanceService.RecoveryRequest recovery(String device, String context) {
        return new StaffWorkPhoneAttendanceService.RecoveryRequest(new StaffWorkPhoneAttendanceService.ReceiptRequest("wpr_dsr_" + (++seq) + "_" + s, device,
                context, null, "boot", 1000L, Instant.parse("2025-07-03T13:50:00Z"), "charging_disconnect", null, null), "交班未传", "原手机交接核实");
    }

    private ResultActions review(String event, String shift, String actualAt) throws Exception {
        return mockMvc.perform(post(EVENTS + "/" + event + "/review").with(manager).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("idempotency_key", "dsr-" + (++seq) + "-" + s, "shift_id", shift, "actual_at",
                        ts(actualAt).toInstant().toString(), "reason", "离线领取核时", "handover_evidence", "核对领用登记与交接人员"))));
    }

    private JsonNode rows(String url) throws Exception {
        return json.readTree(mockMvc.perform(get(url).with(manager)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray()).at("/data");
    }

    private static void denied(ResultActions result) throws Exception {
        result.andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("STAFF_SCOPE_MISMATCH"));
    }

    private static Timestamp ts(String beijing) {
        return Timestamp.from(LocalDateTime.parse(beijing).atZone(LocalZone.ID).toInstant());
    }
}
