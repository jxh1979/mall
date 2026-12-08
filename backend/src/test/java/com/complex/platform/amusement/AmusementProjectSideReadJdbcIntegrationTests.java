package com.complex.platform.amusement;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.support.StaffRequestFixture;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DE 段第 462 条 462-R1、462-R2、462-R7、462-R10（PGM:682「审计人员分两类：内部稽核可查看本综合体全部数据，外部审计/监管只能查看划定的范围与时间段；
 * 两类都只能查看、不能修改任何业务数据。」；PGM:659；第十八批裁决 71「既然是最高权限，不应该什么都能看到吗？」；第十八批裁决 77）：
 * 安全巡检、维保记录、巡检到期任务、团体预订四张清单与事件清单（462-R7）对最高权限看全部、对内部稽核（真种子角色 role_auditor_internal）与不挂商户的项目侧账号
 * 按可触及综合体列出，外审按时段筛（巡检时刻、维保时刻、到期时刻、建立时刻、事件发生时刻）；设备台账、超容策略单项目读取走同区现成的项目读闸，属资料照常显示；
 * 安全模板清单最高权限看全部（462-R10）；商户账号读法不变。修复前一律 403 MERCHANT_SCOPE_REQUIRED。团体预订客户名称只对本商户账号与最高权限给原文（J462-38）。
 * 真库＋真实接口＋真实授权链，夹具随测试事务回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class AmusementProjectSideReadJdbcIntegrationTests {

    private static final String[] CODES = {"amusement.safety_inspection.view", "amusement.maintenance.read", "amusement.group_booking.view",
            "amusement.device.view", "amusement.over_capacity_policy.view", "amusement.incident.view"};
    private static final String[] LISTS = {"/api/v1/amusement/safety-inspections", "/api/v1/amusement/maintenance-records",
            "/api/v1/amusement/inspection-tasks", "/api/v1/amusement/group-bookings?size=200", "/api/v1/amusement/incidents"};
    private static final String BEFORE = "2025-12-31T23:30:00+08:00";
    private static final String INSIDE = "2026-01-01T00:10:00+08:00";
    private static final String AFTER = "2026-07-01T00:00:00+08:00";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = Long.toString(ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L));
    private final String now = Instant.now().toString();
    private final String vendor = "r462ven_" + s;
    private int seq;
    private StaffRequestFixture staffs;
    private Park a;
    private Park b;

    /** 一个综合体里一家游乐商户的一个游乐项目（不挂铺位，商户只在本综合体经营即解析到本综合体）、一个场次与一台设备。 */
    private record Park(String complex, String merchant, String amusement, String session, String device) {
    }

    @BeforeEach
    void seed() {
        staffs = new StaffRequestFixture(jdbc);
        jdbc.update("INSERT INTO inventory_suppliers (id, supplier_name, supplier_type, status, created_at, updated_at)"
                + " VALUES (?, ?, 'general', 'active', now(), now())", vendor, "游乐检修回归公司" + s);
        a = park("a", "甲");
        b = park("b", "乙");
        for (Park park : List.of(a, b)) {
            inspection(park, now);
            maintenance(park, now);
            task(park, now);
            booking(park, now);
            incident(park, now);
        }
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    /** ① 462-R1、462-R7：内部稽核（本人项目甲）读五张清单 200，只含甲综合体的游乐项目；团体预订总数同口径。 */
    @Test
    void internalAuditorSeesOwnComplexSafetyMaintenanceTasksAndGroupBookings() throws Exception {
        RequestPostProcessor auditor = internalAuditor();
        for (String url : LISTS) {
            assertThat(projectIds(body(auditor, url))).as(url).isNotEmpty().containsOnly(a.amusement());
        }
        assertThat(total(body(auditor, LISTS[3]))).isEqualTo(1L);
    }

    /** ② 462-R1、462-R7：最高权限五张清单都含两个综合体的行。 */
    @Test
    void masterSeesAllFourListsAcrossComplexes() throws Exception {
        for (String url : LISTS) {
            assertThat(projectIds(body(master(), url))).as(url).contains(a.amusement(), b.amusement());
        }
    }

    /** ③ 游乐商户账号只见本商户的行（读法不变）。 */
    @Test
    void merchantUnchanged() throws Exception {
        RequestPostProcessor merchant = staffs.staff("r462mer_" + s, "staff", a.complex(), a.merchant(), CODES);
        for (String url : LISTS) {
            assertThat(projectIds(body(merchant, url))).as(url).isNotEmpty().containsOnly(a.amusement());
        }
    }

    /** ④ 462-R1：划定 2026-01-01～2026-06-30 的外审，巡检按巡检时刻、维保按维保时刻、到期任务按到期时刻、团体预订按建立时刻、事件按发生时刻（462-R7，不按登记时刻）筛。 */
    @Test
    void windowedExternalAuditor() throws Exception {
        Park c = park("c", "丙");
        inspection(c, BEFORE);
        String inspection = inspection(c, INSIDE);
        inspection(c, AFTER);
        maintenance(c, BEFORE);
        String maintenance = maintenance(c, INSIDE);
        maintenance(c, AFTER);
        task(c, BEFORE);
        String task = task(c, INSIDE);
        task(c, AFTER);
        booking(c, BEFORE);
        String booking = booking(c, INSIDE);
        booking(c, AFTER);
        incident(c, BEFORE);
        String incident = incident(c, INSIDE);
        incident(c, AFTER);
        RequestPostProcessor auditor = windowedAuditor(c);

        assertThat(ids(body(auditor, LISTS[0]))).containsExactly(inspection);
        assertThat(ids(body(auditor, LISTS[1]))).containsExactly(maintenance);
        assertThat(ids(body(auditor, LISTS[2]))).containsExactly(task);
        String bookings = body(auditor, LISTS[3]);
        assertThat(ids(bookings)).containsExactly(booking);
        assertThat(total(bookings)).isEqualTo(1L);
        assertThat(ids(body(auditor, LISTS[4]))).containsExactly(incident);
    }

    /** ⑤ 462-R2：内部稽核读本综合体游乐项目的设备台账与超容策略 200；读别的综合体的设备台账与超容策略都 403 FORBIDDEN。 */
    @Test
    void internalAuditorReadsDevicesAndOverCapacityPolicyOfOwnComplexOnly() throws Exception {
        RequestPostProcessor auditor = internalAuditor();
        String devices = body(auditor, "/api/v1/amusement/projects/" + a.amusement() + "/devices");
        assertThat(JsonPath.<String>read(devices, "$.data.items[0].device_code")).isNotBlank();
        String policy = body(auditor, "/api/v1/amusement/projects/" + a.amusement() + "/over-capacity-policy");
        assertThat(JsonPath.<Object>read(policy, "$.data.enabled")).isInstanceOf(Boolean.class);
        assertThat(JsonPath.<String>read(policy, "$.data.project_id")).isEqualTo(a.amusement());
        mockMvc.perform(get("/api/v1/amusement/projects/" + b.amusement() + "/devices").with(auditor))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("FORBIDDEN"));
        mockMvc.perform(get("/api/v1/amusement/projects/" + b.amusement() + "/over-capacity-policy").with(auditor))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("FORBIDDEN"));
    }

    /** ⑥ 462-R2：最高权限读两个综合体游乐项目的设备台账与超容策略都 200。 */
    @Test
    void masterReadsAnyProjectDevicesAndPolicy() throws Exception {
        for (Park park : List.of(a, b)) {
            assertThat(ids(body(master(), "/api/v1/amusement/projects/" + park.amusement() + "/devices"))).contains(park.device());
            body(master(), "/api/v1/amusement/projects/" + park.amusement() + "/over-capacity-policy");
        }
    }

    /** ⑦ 462-R2：划定时段的外审读设备台账与超容策略 200，设备建立时刻在时段外也照常返回（资料）。 */
    @Test
    void windowedExternalAuditorStillSeesDeviceLedgerAndPolicy() throws Exception {
        Park c = park("c", "丙");
        RequestPostProcessor auditor = windowedAuditor(c);
        assertThat(ids(body(auditor, "/api/v1/amusement/projects/" + c.amusement() + "/devices"))).containsExactly(c.device());
        body(auditor, "/api/v1/amusement/projects/" + c.amusement() + "/over-capacity-policy");
    }

    /** ⑧ 商户账号读别的商户游乐项目的设备台账与超容策略仍 403 CROSS_MERCHANT_FORBIDDEN。 */
    @Test
    void merchantCrossProjectUnchanged() throws Exception {
        RequestPostProcessor merchant = staffs.staff("r462mer_" + s, "staff", a.complex(), a.merchant(), CODES);
        mockMvc.perform(get("/api/v1/amusement/projects/" + b.amusement() + "/devices").with(merchant))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
        mockMvc.perform(get("/api/v1/amusement/projects/" + b.amusement() + "/over-capacity-policy").with(merchant))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
    }

    /** ⑨ 462-R10（第十八批裁决 71）：最高权限读安全模板清单 200、含甲乙两家商户的模板；甲商户账号只见本商户的（读法不变）。 */
    @Test
    void masterSeesAllSafetyTemplates() throws Exception {
        String ta = template(a);
        String tb = template(b);
        assertThat(ids(body(master(), "/api/v1/amusement/safety-templates"))).contains(ta, tb);
        RequestPostProcessor merchant = staffs.staff("r462mer_" + s, "staff", a.complex(), a.merchant(), "amusement.safety_template.view");
        assertThat(ids(body(merchant, "/api/v1/amusement/safety-templates"))).contains(ta).doesNotContain(tb);
    }

    /**
     * ⑩ J462-38（PGM:686「客人的姓名与手机号默认脱敏；例外：商户查询与导出属于本商户的客户信息不脱敏」「未脱敏原文只允许持授权 U 盘密钥的最高权限本人导出」）：
     * 团体预订客户名称本商户账号与最高权限看原文；内部稽核、不挂商户的项目侧员工、平台管理员看打码（只留首字）。
     */
    @Test
    void groupBookingCustomerNameMaskedExceptOwnMerchantAndMaster() throws Exception {
        RequestPostProcessor merchant = staffs.staff("r462mer_" + s, "staff", a.complex(), a.merchant(), CODES);
        RequestPostProcessor projectSide = staffs.staff("r462stf_" + s, "staff", a.complex(), null, "amusement.group_booking.view");
        RequestPostProcessor admin = staffs.staff("r462adm_" + s, "platform_admin", a.complex(), null, "amusement.group_booking.view");
        assertThat(customerNames(merchant)).containsExactly("团体客");
        assertThat(customerNames(master())).containsExactly("团体客");
        for (RequestPostProcessor who : List.of(internalAuditor(), projectSide, admin)) {
            assertThat(customerNames(who)).containsExactly("团**");
        }
    }

    /**
     * ⑪ J462-38（PGM:686「客人的姓名与手机号默认脱敏」）：团体/包场页 KPI 卡的指标明细（团体预约数、已确认预约人数）是同一团体预订记录的读出口，
     * 客户名称口径同清单：内部稽核、不挂商户的项目侧员工、平台管理员看打码，最高权限看原文（该接口先拒商户账号）。
     */
    @Test
    void groupBookingMetricDetailCustomerNameMaskedExceptMaster() throws Exception {
        jdbc.update("UPDATE amusement_group_bookings SET booking_status = 'approved', approved_at = now(), paid_at = now() WHERE project_id = ?",
                a.amusement());
        String[] codes = {"analytics.dashboard.view", "amusement.group_booking.view"};
        RequestPostProcessor projectSide = staffs.staff("r462stf_" + s, "staff", a.complex(), null, codes);
        RequestPostProcessor admin = staffs.staff("r462adm_" + s, "platform_admin", a.complex(), null, codes);
        RequestPostProcessor auditor = internalAuditor();
        for (String metric : List.of("amusement.group_booking_count", "amusement.group_reserved_capacity")) {
            assertThat(metricCustomerNames(master(), metric)).as(metric).containsExactly("团体客");
            for (RequestPostProcessor who : List.of(auditor, projectSide, admin)) {
                assertThat(metricCustomerNames(who, metric)).as(metric).containsExactly("团**");
            }
        }
    }

    // ---------- 夹具 ----------

    private Park park(String tag, String label) {
        String n = tag + "_" + s;
        String complex = "r462prj_" + n;
        String merchant = "r462mch_" + n;
        String amusement = "r462amp_" + n;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                complex, "内部稽核读游乐回归综合体" + label);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'amusement', ?, 'active', now(), now())", merchant, "内部稽核读游乐回归商户" + label + s, complex);
        jdbc.update("INSERT INTO amusement_projects (id, project_name, capacity, open_status, merchant_id, created_at, updated_at)"
                + " VALUES (?, ?, 10, 'open', ?, now(), now())", amusement, "内部稽核读游乐回归项目" + label + s, merchant);
        String session = "r462ses_" + n;
        jdbc.update("INSERT INTO amusement_sessions (id, project_id, start_time, end_time, capacity, used_capacity, status, created_at, updated_at)"
                + " VALUES (?, ?, now() - interval '1 hour', now() + interval '1 hour', 10, 0, 'closed', now(), now())", session, amusement);
        String device = "r462dev_" + n;
        jdbc.update("INSERT INTO amusement_devices (id, project_id, device_code, status, safety_check_interval_hours, last_pass_inspection_at,"
                + " created_at, updated_at) VALUES (?, ?, ?, 'active', 24, now(), now(), now())", device, amusement, "R462-" + n);
        return new Park(complex, merchant, amusement, session, device);
    }

    /** 安全巡检：巡检时刻 inspectedAt，建立时刻取现在。 */
    private String inspection(Park park, String inspectedAt) {
        String id = "r462ins_" + s + "_" + (++seq);
        jdbc.update("INSERT INTO amusement_safety_inspections (id, project_id, items_json, overall_result, inspection_status,"
                + " rectification_status, reopen_status, inspected_at, submitted_at, created_at, updated_at)"
                + " VALUES (?, ?, '[{\"item_code\":\"point_1\",\"result\":\"pass\"}]'::jsonb, 'pass', 'submitted', 'not_required',"
                + " 'not_required', CAST(? AS timestamptz), CAST(? AS timestamptz), now(), now())", id, park.amusement(), inspectedAt, inspectedAt);
        return id;
    }

    /** 维保记录：维保时刻 maintenanceAt，建立时刻取现在。 */
    private String maintenance(Park park, String maintenanceAt) {
        String id = "r462mnt_" + s + "_" + (++seq);
        jdbc.update("INSERT INTO amusement_maintenance_record (id, project_id, maintenance_vendor_id, maintenance_at, result, source_terminal,"
                + " status, merchant_id, created_at) VALUES (?, ?, ?, CAST(? AS timestamptz), 'pass', 'web', 'submitted', ?, now())",
                id, park.amusement(), vendor, maintenanceAt, park.merchant());
        return id;
    }

    /** 巡检到期任务：到期时刻 dueAt，生成与建立时刻取现在。 */
    private String task(Park park, String dueAt) {
        String id = "r462tsk_" + s + "_" + (++seq);
        jdbc.update("INSERT INTO amusement_inspection_tasks (id, project_id, due_at, status, generated_at, merchant_id, created_at, updated_at)"
                + " VALUES (?, ?, CAST(? AS timestamptz), 'pending', now(), ?, now(), now())", id, park.amusement(), dueAt, park.merchant());
        return id;
    }

    /** 团体预订：建立时刻 createdAt。 */
    private String booking(Park park, String createdAt) {
        String id = "r462grp_" + s + "_" + (++seq);
        jdbc.update("INSERT INTO amusement_group_bookings (id, project_id, session_id, booking_type, customer_name, party_size, reserved_capacity,"
                + " booking_status, created_at, updated_at) VALUES (?, ?, ?, 'group', '团体客', 2, 2, 'pending_approval', CAST(? AS timestamptz), now())",
                id, park.amusement(), park.session(), createdAt);
        return id;
    }

    /** 462-R7 游乐事件：发生时刻 occurredAt，登记与建立时刻取现在；列同 JdbcAmusementSafetyRepository.saveIncident。 */
    private String incident(Park park, String occurredAt) {
        String id = "r462inc_" + s + "_" + (++seq);
        jdbc.update("INSERT INTO amusement_incidents (id, project_id, amusement_project_id, severity, incident_type, status, title, description,"
                + " reported_by_user_id, reported_channel, occurred_at, evidence_attachment_ids, created_at, updated_at, merchant_id)"
                + " VALUES (?, ?, ?, 'low', 'accident', 'created', '游客擦伤', '夹具登记的游乐事故', ?, 'web', CAST(? AS timestamptz), '[]'::jsonb,"
                + " now(), now(), ?)", id, park.amusement(), park.amusement(), "r462rep_" + s, occurredAt, park.merchant());
        return id;
    }

    /** 462-R10 安全模板：挂本园商户。 */
    private String template(Park park) {
        String id = "r462tpl_" + s + "_" + (++seq);
        jdbc.update("INSERT INTO amusement_safety_templates (id, template_name, items_json, status, merchant_id, created_at, updated_at)"
                + " VALUES (?, ?, '[{\"name\":\"guardrail\"}]'::jsonb, 'active', ?, now(), now())", id, "开放前巡检模板" + s, park.merchant());
        return id;
    }

    /** 内部稽核：本人项目甲、不挂商户，只挂真种子角色 role_auditor_internal（不是可跨项目角色）。 */
    private RequestPostProcessor internalAuditor() {
        String id = "r462aud_" + s;
        RequestPostProcessor auditor = staffs.staff(id, "staff", a.complex(), null);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, 'role_auditor_internal')", id);
        return auditor;
    }

    /** 外审：外部人员、本人项目为该综合体，由最高权限划定 2026-01-01～2026-06-30。 */
    private RequestPostProcessor windowedAuditor(Park park) throws Exception {
        String id = "r462ext_" + s;
        RequestPostProcessor auditor = staffs.staff(id, "outsourced_vendor", park.complex(), null, CODES);
        mockMvc.perform(put("/api/v1/access/users/" + id + "/audit-data-window").with(master())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"r462-" + UUID.randomUUID() + "\",\"data_from\":\"2026-01-01\",\"data_to\":\"2026-06-30\"}"))
                .andExpect(status().isOk());
        return auditor;
    }

    // ---------- 断言与请求 ----------

    private String body(RequestPostProcessor who, String url) throws Exception {
        return mockMvc.perform(get(url).with(who)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    private static List<String> ids(String body) {
        return JsonPath.read(body, "$.data.items[*].id");
    }

    private static List<String> projectIds(String body) {
        return JsonPath.read(body, "$.data.items[*].project_id");
    }

    /** 团体预订清单里甲园那一行的客户名称。 */
    private List<String> customerNames(RequestPostProcessor who) throws Exception {
        return JsonPath.read(body(who, LISTS[3]), "$.data.items[?(@.project_id == '" + a.amusement() + "')].customer_name");
    }

    /** 指标明细里甲园那一行的客户名称。 */
    private List<String> metricCustomerNames(RequestPostProcessor who, String metric) throws Exception {
        return JsonPath.read(body(who, "/api/v1/analytics/metric-detail?metric=" + metric + "&page=1&size=200"),
                "$.data.rows[?(@.projectId == '" + a.amusement() + "')].customerName");
    }

    private static long total(String body) {
        return ((Number) JsonPath.read(body, "$.data.total")).longValue();
    }

    /** 最高权限本人（保留超管账号，组织 platform-company、无商户），经后台 Web 终端。 */
    private RequestPostProcessor master() {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME,
                SessionIssuer.MASTER_ACCOUNT_TYPE, "platform-company", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }
}
