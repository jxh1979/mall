package com.complex.platform.amusement;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DE 段第 462 条 462-R8（第 462 条补记一②「全园故障那边……可照搬」、补记三；看-38；PGM:659「在所分配的权限内可以查看、处理该角色可查看项目的数据」
 * 「逐个勾选的只能查看被选中的项目」；PGM:682「两类都只能查看、不能修改任何业务数据」；第十八批裁决 71「既然是最高权限，不应该什么都能看到吗？」）：
 * 游乐事件登记、处理、关闭的范围闸——商户账号照旧只办本商户；平台管理员、最高权限不核；其余不挂商户的账号按入口权限码可触及该游乐项目所属综合体
 * （含可跨项目角色勾选的），越界 403 CROSS_PROJECT_FORBIDDEN，范围闸在幂等之前。最高权限与不挂商户员工登记的事件照常双写统一风险预警
 * （RiskAlertService.report 取商户不再抛；测试事务里看不到生产上的只回滚 500，靠 risk_alerts 计数兜住）。修复前一律 403 MERCHANT_SCOPE_REQUIRED。
 * 462-R9（补记二①、补记一②、补记三；第十八批裁决 71、97⑪「登记可附现场照片」）：游乐事件照片（amusement_incident）商户账号照旧记本商户，
 * 最高权限与不挂商户的员工也可上传、记空商户；游乐巡检证据（amusement_safety_inspection）只对最高权限放开、记空商户。修复前两类 403 MERCHANT_SCOPE_REQUIRED。
 * 真库＋真实接口＋真实授权链，夹具随测试事务回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class AmusementIncidentWriteScopeJdbcIntegrationTests {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String CREATE = "amusement.incident.create";
    private static final String PROCESS = "amusement.incident.process";
    private static final String CLOSE = "amusement.incident.close";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = Long.toString(ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L));
    private int seq;
    private StaffRequestFixture staffs;
    private Park a;
    private Park b;

    /** 一个综合体里一家游乐商户的一个游乐项目（不挂铺位，商户只在本综合体经营即解析到本综合体）。 */
    private record Park(String complex, String merchant, String amusement) {
    }

    @BeforeEach
    void seed() {
        staffs = new StaffRequestFixture(jdbc);
        a = park("a", "甲");
        b = park("b", "乙");
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    /** ① 甲园不挂商户的员工登记（归甲商户、进统一预警）、看清单（只见本综合体）、处理、关闭本综合体的事件都 200。 */
    @Test
    void projectSideStaffRegistersProcessesAndClosesWithinReach() throws Exception {
        RequestPostProcessor registrar = staffs.staff("r462wreg_" + s, "staff", a.complex(), null, CREATE, "amusement.incident.view");
        RequestPostProcessor processor = staffs.staff("r462wpro_" + s, "staff", a.complex(), null, PROCESS);
        RequestPostProcessor closer = staffs.staff("r462wclo_" + s, "staff", a.complex(), null, CLOSE);
        String other = incident(b);

        String id = data(register(registrar, a.amusement(), key())
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.project_id").value(a.amusement())));
        assertThat(merchantOf(id)).isEqualTo(a.merchant());
        assertThat(alerts(id)).isEqualTo(1);

        String list = mockMvc.perform(get("/api/v1/amusement/incidents").with(registrar)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(JsonPath.<List<String>>read(list, "$.data.items[*].id")).contains(id).doesNotContain(other);

        process(processor, id, key()).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("processing"));
        close(closer, id, key()).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("closed"));
    }

    /** ② 乙园员工登记、处理、关闭甲园的都 403 CROSS_PROJECT_FORBIDDEN，范围闸在幂等之前：事件不变、无处置、无幂等占位。 */
    @Test
    void outOfReachStaffRejectedBeforeIdempotency() throws Exception {
        RequestPostProcessor outsider = staffs.staff("r462wout_" + s, "staff", b.complex(), null, CREATE, PROCESS, CLOSE);
        String fixture = incident(a);
        String k1 = key();
        String k2 = key();
        String k3 = key();
        // 关闭排第一：测试事务里前一笔 403 会把共用事务标成只回滚，关闭入口准入闸（amusement.incident_close）在保存点里求值会因此失败、
        // 按 fail-closed 报 409 ADMISSION_BLOCKED；生产上每个请求各自一笔事务，不受影响。
        forbidden(close(outsider, fixture, k3), "CROSS_PROJECT_FORBIDDEN");
        forbidden(process(outsider, fixture, k2), "CROSS_PROJECT_FORBIDDEN");
        forbidden(register(outsider, a.amusement(), k1), "CROSS_PROJECT_FORBIDDEN");
        assertThat(jdbc.queryForObject("SELECT status FROM amusement_incidents WHERE id=?", String.class, fixture)).isEqualTo("created");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM amusement_incident_actions WHERE incident_id=?", Integer.class, fixture)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM idempotency_records WHERE idempotency_key IN (?,?,?)", Integer.class, k1, k2, k3))
                .isZero();
    }

    /** ③ 最高权限登记乙园事件（归乙商户、进统一预警）、处理、再关闭自己登记处理过的单（判-5 最高权限除外）都 200。 */
    @Test
    void masterRegistersProcessesAndClosesInAnyComplex() throws Exception {
        String id = data(register(master(), b.amusement(), key()).andExpect(status().isOk()));
        assertThat(merchantOf(id)).isEqualTo(b.merchant());
        assertThat(alerts(id)).isEqualTo(1);
        process(master(), id, key()).andExpect(status().isOk());
        close(master(), id, key()).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("closed"));
    }

    /** ④ 甲商户员工：登记、处理乙商户的照旧 403 CROSS_MERCHANT_FORBIDDEN；登记本商户的 200。 */
    @Test
    void merchantAccountUnchanged() throws Exception {
        RequestPostProcessor merchant = merchantStaff();
        forbidden(register(merchant, b.amusement(), key()), "CROSS_MERCHANT_FORBIDDEN");
        forbidden(process(merchant, incident(b), key()), "CROSS_MERCHANT_FORBIDDEN");
        register(merchant, a.amusement(), key()).andExpect(status().isOk());
    }

    /** ⑤ 内部稽核（真种子角色 role_auditor_internal）登记 403 PERMISSION_DENIED（PGM:682 不能修改任何业务数据）。 */
    @Test
    void internalAuditorCannotWrite() throws Exception {
        String id = "r462waud_" + s;
        RequestPostProcessor auditor = staffs.staff(id, "staff", a.complex(), null);
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, 'role_auditor_internal')", id);
        forbidden(register(auditor, a.amusement(), key()), "PERMISSION_DENIED");
    }

    /** ⑥ 乙园员工经只勾了甲综合体的可跨项目角色持处理码：处理甲园事件 200，处理本人项目乙园的 403 CROSS_PROJECT_FORBIDDEN（PGM:659）。 */
    @Test
    void crossProjectRoleStaffReachesTickedComplexOnly() throws Exception {
        String id = "r462wxp_" + s;
        RequestPostProcessor ticked = staffs.staff(id, "staff", b.complex(), null, PROCESS);
        jdbc.update("INSERT INTO role_viewable_projects (role_id, viewable_id) VALUES (?, ?)", "role_" + id, a.complex());
        process(ticked, incident(a), key()).andExpect(status().isOk());
        forbidden(process(ticked, incident(b), key()), "CROSS_PROJECT_FORBIDDEN");
    }

    /** ⑦ 462-R9：最高权限上传巡检证据 200、附件不记商户，带它新建甲园合格巡检 200（修复前上传 403 MERCHANT_SCOPE_REQUIRED）。 */
    @Test
    void masterUploadsInspectionEvidenceAndCreatesPassInspection() throws Exception {
        String attachment = upload(master(), "amusement_safety_inspection");
        assertThat(attachmentMerchant(attachment)).isNull();
        send(master(), "/api/v1/amusement/safety-inspections", Map.of("idempotency_key", key(), "project_id", a.amusement(),
                "overall_result", "pass", "evidence_attachment_ids", List.of(attachment),
                "items", List.of(Map.of("item_code", "guardrail", "item_name", "开放前护栏检查", "result", "pass", "severity", "high"))))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.evidence_attachment_ids[0]").value(attachment));
    }

    /** ⑧ 462-R9：最高权限上传事件照片 200、附件不记商户，带它登记乙园事件 200 并进统一预警（修复前上传 403 MERCHANT_SCOPE_REQUIRED）。 */
    @Test
    void masterUploadsIncidentPhotoAndRegisters() throws Exception {
        String attachment = upload(master(), "amusement_incident");
        assertThat(attachmentMerchant(attachment)).isNull();
        String id = data(register(master(), b.amusement(), key(), attachment)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.evidence_attachment_ids[0]").value(attachment)));
        assertThat(alerts(id)).isEqualTo(1);
    }

    /** ⑨ 462-R9：甲园不挂商户的员工上传事件照片 200、附件不记商户，带它登记甲园事件 200；上传巡检证据仍 403 MERCHANT_SCOPE_REQUIRED。 */
    @Test
    void projectSideStaffUploadsIncidentPhoto() throws Exception {
        RequestPostProcessor staff = staffs.staff("r462wupl_" + s, "staff", a.complex(), null, CREATE, "evidence.attachment.create");
        String attachment = upload(staff, "amusement_incident");
        assertThat(attachmentMerchant(attachment)).isNull();
        register(staff, a.amusement(), key(), attachment).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.evidence_attachment_ids[0]").value(attachment));
        forbidden(sendFile(staff, "amusement_safety_inspection"), "MERCHANT_SCOPE_REQUIRED");
    }

    /** ⑩ 462-R9：甲商户员工上传巡检证据与事件照片都 200、附件记甲商户（不变）。 */
    @Test
    void merchantUploadsUnchanged() throws Exception {
        RequestPostProcessor merchant = merchantStaff();
        for (String type : List.of("amusement_safety_inspection", "amusement_incident")) {
            assertThat(attachmentMerchant(upload(merchant, type))).as(type).isEqualTo(a.merchant());
        }
    }

    // ---------- 夹具 ----------

    private Park park(String tag, String label) {
        String n = tag + "_" + s;
        String complex = "r462wprj_" + n;
        String merchant = "r462wmch_" + n;
        String amusement = "r462wamp_" + n;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                complex, "游乐事件范围回归综合体" + label);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'amusement', ?, 'active', now(), now())", merchant, "游乐事件范围回归商户" + label + s, complex);
        jdbc.update("INSERT INTO amusement_projects (id, project_name, capacity, open_status, merchant_id, created_at, updated_at)"
                + " VALUES (?, ?, 10, 'open', ?, now(), now())", amusement, "游乐事件范围回归项目" + label + s, merchant);
        return new Park(complex, merchant, amusement);
    }

    /** 夹具直接落库的事故，status created，列同 JdbcAmusementSafetyRepository.saveIncident。 */
    private String incident(Park park) {
        String id = "r462winc_" + s + "_" + (++seq);
        jdbc.update("INSERT INTO amusement_incidents (id, project_id, amusement_project_id, severity, incident_type, status, title, description,"
                + " reported_by_user_id, reported_channel, occurred_at, evidence_attachment_ids, created_at, updated_at, merchant_id)"
                + " VALUES (?, ?, ?, 'low', 'accident', 'created', '游客擦伤', '夹具登记的游乐事故', ?, 'web', now(), '[]'::jsonb, now(), now(), ?)",
                id, park.amusement(), park.amusement(), "r462wrep_" + s, park.merchant());
        return id;
    }

    /** 甲商户员工：持事件登记、处理、关闭与证据上传码。 */
    private RequestPostProcessor merchantStaff() {
        return staffs.staff("r462wmer_" + s, "staff", a.complex(), a.merchant(), CREATE, PROCESS, CLOSE, "evidence.attachment.create");
    }

    // ---------- 请求与断言 ----------

    private ResultActions register(RequestPostProcessor who, String amusementProject, String key, String... evidence) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("idempotency_key", key, "project_id", amusementProject,
                "incident_type", "accident", "severity", "low", "title", "游客滑倒", "description", "排队区地面湿滑，游客滑倒擦伤",
                "reported_channel", "web"));
        if (evidence.length > 0) {
            body.put("evidence_attachment_ids", List.of(evidence));
        }
        return send(who, "/api/v1/amusement/incidents", body);
    }

    private ResultActions process(RequestPostProcessor who, String incident, String key) throws Exception {
        return send(who, "/api/v1/amusement/incidents/" + incident + "/actions",
                Map.of("idempotency_key", key, "target_status", "processing", "operator_note", "已到场处理"));
    }

    private ResultActions close(RequestPostProcessor who, String incident, String key) throws Exception {
        return send(who, "/api/v1/amusement/incidents/" + incident + "/close", Map.of("idempotency_key", key, "resolution", "已处置完毕"));
    }

    private ResultActions send(RequestPostProcessor who, String url, Map<String, ?> body) throws Exception {
        return mockMvc.perform(post(url).with(who).contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(body)));
    }

    private static void forbidden(ResultActions result, String code) throws Exception {
        result.andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value(code));
    }

    private static String data(ResultActions result) throws Exception {
        return JsonPath.read(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
    }

    private String key() {
        return "r462w-" + s + "-" + (++seq);
    }

    private String merchantOf(String incident) {
        return jdbc.queryForObject("SELECT merchant_id FROM amusement_incidents WHERE id=?", String.class, incident);
    }

    /** 真实文件上传（不带业务编号，同网页先传后建）。 */
    private ResultActions sendFile(RequestPostProcessor who, String businessType) throws Exception {
        return mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                .file(new MockMultipartFile("file", "guardrail.jpg", "image/jpeg", new byte[]{1, 2, 3}))
                .param("business_type", businessType).param("attachment_role", "photo").with(who));
    }

    private String upload(RequestPostProcessor who, String businessType) throws Exception {
        String id = data(sendFile(who, businessType).andExpect(status().isOk()));
        assertThat(id).startsWith("att_");
        return id;
    }

    private String attachmentMerchant(String attachment) {
        return jdbc.queryForObject("SELECT merchant_id FROM evidence_attachments WHERE id=?", String.class, attachment);
    }

    private int alerts(String incident) {
        return jdbc.queryForObject("SELECT count(*) FROM risk_alerts WHERE source_ref=?", Integer.class, incident);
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
