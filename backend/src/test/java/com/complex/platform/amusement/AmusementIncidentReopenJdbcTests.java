package com.complex.platform.amusement;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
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
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第十八批裁决 97⑭（2026-12-04 操作员答复 14 J444-34「主管批准恢复营业」：阻断、重大事故自动暂停的项目，由主管填恢复理由批准恢复营业并留痕，系统同时核开放条件
 * （当天有合格巡检、没有未放行的设备停用），登记或处理过这起事故的人不能自己批，最高权限除外）：approveAmusementIncidentReopen 只收阻断、重大事故，
 * 开放条件与硬超容自动恢复同一套判定，经手人闸与关单共用，批准后事故单状态不变、记一行 reopen_approved，关单与批准互不算经手。
 * 夹具：本商户游乐项目（所在空间由本商户生效合同租着，过「越界空间」准入闸；空间类型取 amusement，不回滚也不进商铺可租面积口径）、一台关键依赖设备；登记人甲、处理人丙、主管乙都是本商户员工。
 * 真库、真实 HTTP、真实授权链、蛇形键。本类不开测试事务、不回滚（各用例唯一后缀隔离，角色中文名、后缀纯数字）：同一测试事务里前一笔请求失败会把事务标成只能回滚，
 * 之后经准入闸的请求在保存点里求值失败、一律按越界进复核，与线上每笔请求各自一个事务不同。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
class AmusementIncidentReopenJdbcTests {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String APPROVE = "amusement.safety_inspection.approve_reopen";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.valueOf(System.nanoTime());
    private final String complex = "prj_cv97r_" + s;
    private final String otherComplex = "prj_cv97ro_" + s;
    private final String merchant = "mch_cv97r_" + s;
    private final String space = "spc_cv97r_" + s;
    private final String project = "amu_cv97r_" + s;
    private final String deviceA = "RIDE-A-" + s;
    private final String supervisorId = "usr_cv97r_supervisor_" + s;
    private StaffRequestFixture fixture;
    private RequestPostProcessor reporter;
    private RequestPostProcessor handler;
    private RequestPostProcessor supervisor;
    private RequestPostProcessor inspector;
    private int keys;

    @BeforeEach
    void seed() {
        fixture = new StaffRequestFixture(jdbc);
        for (String c : List.of(complex, otherComplex)) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','批准恢复营业回归综合体','active',now(),now())", c);
        }
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at)"
                + " VALUES(?,'批准恢复营业回归游乐商户','amusement',?,'active',now(),now())", merchant, complex);
        jdbc.update("INSERT INTO spaces(id,project_id,space_name,space_type,status,created_at,updated_at)"
                + " VALUES(?,?,'游乐场地','amusement','active',now(),now())", space, complex);
        LocalDate today = LocalDate.now(ZoneOffset.UTC);
        jdbc.update("INSERT INTO contracts(id,merchant_id,contract_subject_id,settlement_subject_id,effective_date,expiry_date,"
                + "lifecycle_status,project_id,created_at,updated_at) VALUES(?,?,?,?,?,?,'effective',?,now(),now())",
                "ct_cv97r_" + s, merchant, "subj_cv97r_" + s, "subj_cv97r_" + s, today.minusDays(5), today.plusDays(30), complex);
        jdbc.update("INSERT INTO contract_spaces(contract_id,space_id) VALUES(?,?)", "ct_cv97r_" + s, space);
        jdbc.update("INSERT INTO amusement_projects(id,project_name,capacity,open_status,eligibility_rule_json,merchant_id,space_id,created_at,updated_at)"
                + " VALUES(?,'过山车',30,'open','{}'::jsonb,?,?,now(),now())", project, merchant, space);
        jdbc.update("INSERT INTO amusement_devices(id,project_id,device_code,name,status,safety_check_interval_hours,last_pass_inspection_at,"
                + "merchant_id,created_at,updated_at,safety_class,dependency) VALUES(?,?,?,'主轨道','active',24,now(),?,now(),now(),'critical','dependent')",
                "dev_cv97ra_" + s, project, deviceA, merchant);
        reporter = merchantStaff("reporter", "amusement.incident.create", "amusement.incident.view");
        handler = merchantStaff("handler", "amusement.incident.process", "amusement.incident.close", APPROVE);
        supervisor = fixture.staff(supervisorId, "staff", complex, merchant, APPROVE, "amusement.incident.close");
        inspector = fixture.staff("usr_cv97r_inspector_" + s, "platform_admin", complex, null, "amusement.safety_inspection.create",
                "amusement.safety_inspection.submit", "amusement.safety_inspection.view", "evidence.attachment.create");
    }

    /**
     * 答复 14：严重级事故登记后项目自动暂停；当天还没有合格巡检时主管批准 409 SAFETY_BLOCKED、项目仍暂停；补当天合格巡检再批 200——营业态恢复开放、
     * 暂停原因清空，处置记录一行 reopen_approved（批准人、理由，事故单状态不变），审计一条 amusement.incident.reopened。
     */
    @Test
    void accidentPauseReopensOnlyWithTodayPassInspection() throws Exception {
        String accident = accident(reporter, "critical");
        assertThat(projectStatus()).isEqualTo("paused");

        approve(supervisor, accident, "现场已处理完毕")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("SAFETY_BLOCKED"));
        assertThat(projectStatus()).isEqualTo("paused");

        passInspection();
        approve(supervisor, accident, "现场已处理完毕")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.id").value(accident))
                .andExpect(jsonPath("$.data.status").value("created"));
        assertThat(jdbc.queryForMap("SELECT open_status, auto_paused_reason FROM amusement_projects WHERE id=?", project))
                .containsEntry("open_status", "open").containsEntry("auto_paused_reason", null);
        assertThat(jdbc.queryForMap("SELECT from_status, to_status, operator_user_id, operator_note FROM amusement_incident_actions"
                + " WHERE incident_id=? AND action_type='reopen_approved'", accident))
                .containsEntry("from_status", "created").containsEntry("to_status", "created")
                .containsEntry("operator_user_id", supervisorId).containsEntry("operator_note", "现场已处理完毕");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name='amusement.incident.reopened' AND business_id=?",
                Integer.class, accident)).isEqualTo(1);
    }

    /** 答复 14「没有未放行的设备停用」：关键依赖设备登记了设备故障、还没放行，当天有合格巡检也 409 SAFETY_BLOCKED。 */
    @Test
    void unreleasedCriticalDeviceStopBlocksReopen() throws Exception {
        String accident = accident(reporter, "high");
        report(reporter, Map.of("incident_type", "fault", "device_id", deviceA)).andExpect(status().isOk());
        passInspection();
        approve(supervisor, accident, "事故已处理")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("SAFETY_BLOCKED"));
        assertThat(projectStatus()).isEqualTo("paused");
    }

    /**
     * 答复 14「登记或处理过这起事故的人不能自己批」：登记人（另授批准码）批 409 SINGLE_HAND_CLOSE_FORBIDDEN；处理人处理后批 409；项目两次都仍暂停。
     * 「最高权限除外」：单据登记人改成最高权限账号后，最高权限本人批 200。
     */
    @Test
    void registrantAndHandlerCannotApprove() throws Exception {
        RequestPostProcessor registrant = merchantStaff("registrant", "amusement.incident.create", APPROVE);
        String accident = accident(registrant, "critical");
        passInspection();
        approve(registrant, accident, "我登记的我来批")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("SINGLE_HAND_CLOSE_FORBIDDEN"));
        assertThat(projectStatus()).isEqualTo("paused");
        process(handler, accident);
        approve(handler, accident, "我处理的我来批")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("SINGLE_HAND_CLOSE_FORBIDDEN"));
        assertThat(projectStatus()).isEqualTo("paused");

        jdbc.update("UPDATE amusement_incidents SET reported_by_user_id=? WHERE id=?", SessionIssuer.MASTER_USER_ID, accident);
        approve(master(), accident, "最高权限批准").andExpect(status().isOk());
        assertThat(projectStatus()).isEqualTo("open");
    }

    /** 关单与批准恢复都是确认步骤、互不算经手：主管先关单再批 200；另一起先批再关 200；处理过的人关单照旧 409。 */
    @Test
    void closerMayApproveAndApproverMayClose() throws Exception {
        String first = accident(reporter, "critical");
        passInspection();
        close(supervisor, first).andExpect(status().isOk());
        approve(supervisor, first, "已关单，恢复营业").andExpect(status().isOk());
        assertThat(projectStatus()).isEqualTo("open");

        String second = accident(reporter, "high");
        assertThat(projectStatus()).isEqualTo("paused");
        approve(supervisor, second, "现场处理完毕").andExpect(status().isOk());
        assertThat(projectStatus()).isEqualTo("open");
        process(handler, second);
        close(handler, second)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("SINGLE_HAND_CLOSE_FORBIDDEN"));
        close(supervisor, second).andExpect(status().isOk());
    }

    /**
     * 只收阻断、重大事故，且项目正因事故自动暂停：批准后再批 409 PROJECT_NOT_INCIDENT_PAUSED；警告级事故与设备故障 409 INCIDENT_REOPEN_NOT_APPLICABLE。
     */
    @Test
    void onlyBlockingAccidentWhileIncidentPaused() throws Exception {
        String accident = accident(reporter, "critical");
        passInspection();
        approve(supervisor, accident, "恢复营业").andExpect(status().isOk());
        approve(supervisor, accident, "再批一次")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("PROJECT_NOT_INCIDENT_PAUSED"));

        String warning = accident(reporter, "medium");
        assertThat(projectStatus()).isEqualTo("open");
        approve(supervisor, warning, "恢复营业")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("INCIDENT_REOPEN_NOT_APPLICABLE"));
        String fault = JsonPath.read(report(reporter, Map.of("incident_type", "fault", "device_id", deviceA))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        approve(supervisor, fault, "恢复营业")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("INCIDENT_REOPEN_NOT_APPLICABLE"));
    }

    /** 范围：别的综合体的员工（持批准码）403；没有批准码 403；理由空 400；项目都仍暂停。 */
    @Test
    void scopeAndPermission() throws Exception {
        String accident = accident(reporter, "critical");
        passInspection();
        approve(fixture.staff("usr_cv97r_stranger_" + s, "staff", otherComplex, null, APPROVE), accident, "恢复营业")
                .andExpect(status().isForbidden());
        approve(merchantStaff("nobody", "amusement.incident.view"), accident, "恢复营业").andExpect(status().isForbidden());
        approve(supervisor, accident, " ")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        assertThat(projectStatus()).isEqualTo("paused");
    }

    // ── 夹具 ─────────────────────────────────────────────────────────────────────────────────────

    /** 本商户员工（中文角色名、后缀纯数字）。 */
    private RequestPostProcessor merchantStaff(String tag, String... permissions) {
        return fixture.staff("usr_cv97r_" + tag + "_" + s, "staff", complex, merchant, permissions);
    }

    /** 最高权限本人（保留超管账号，无商户），经后台 Web 终端。 */
    private RequestPostProcessor master() {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME,
                SessionIssuer.MASTER_ACCOUNT_TYPE, "platform-company", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }

    /** 后台网页「安全巡检/事故」页登记实发形状：标题、经过、渠道固定，其余按用例。 */
    private ResultActions report(RequestPostProcessor who, Map<String, String> fields) throws Exception {
        Map<String, Object> body = new HashMap<>(fields);
        body.put("idempotency_key", key());
        body.put("project_id", project);
        body.put("title", "游客受伤");
        body.put("description", "现场登记");
        body.put("reported_channel", "web");
        return send(who, post("/api/v1/amusement/incidents"), body);
    }

    private String accident(RequestPostProcessor who, String severity) throws Exception {
        return JsonPath.read(report(who, Map.of("incident_type", "accident", "severity", severity))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
    }

    /** 批准恢复营业实发形状（同巡检批准恢复营业的 StatusChange 请求体）。 */
    private ResultActions approve(RequestPostProcessor who, String incident, String reason) throws Exception {
        return send(who, post("/api/v1/amusement/incidents/" + incident + "/approve-reopen"),
                Map.of("idempotency_key", key(), "action", "approve", "reason", reason));
    }

    private void process(RequestPostProcessor who, String incident) throws Exception {
        send(who, post("/api/v1/amusement/incidents/" + incident + "/actions"), Map.of("idempotency_key", key(), "operator_note", "已到场处置",
                "target_status", "processing")).andExpect(status().isOk());
    }

    private ResultActions close(RequestPostProcessor who, String incident) throws Exception {
        return send(who, post("/api/v1/amusement/incidents/" + incident + "/close"), Map.of("idempotency_key", key(), "resolution", "已处置"));
    }

    /** 后台安全巡检页：项目级合格巡检（附证据）建单并提交。 */
    private void passInspection() throws Exception {
        String evidence = JsonPath.read(mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                        .file(new MockMultipartFile("file", "pass.jpg", "image/jpeg", new byte[]{1, 2, 3}))
                        .param("business_type", "amusement_safety_inspection").param("attachment_role", "photo").with(inspector))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        String id = JsonPath.read(send(inspector, post("/api/v1/amusement/safety-inspections"), Map.of("idempotency_key", key(), "project_id", project,
                        "overall_result", "pass", "evidence_attachment_ids", List.of(evidence),
                        "items", List.of(Map.of("item_code", "restraint", "item_name", "安全压杠", "result", "pass"))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        send(inspector, post("/api/v1/amusement/safety-inspections/" + id + "/submit"), Map.of("idempotency_key", key(), "comment", "巡检合格"))
                .andExpect(status().isOk());
    }

    private String projectStatus() {
        return jdbc.queryForObject("SELECT open_status FROM amusement_projects WHERE id=?", String.class, project);
    }

    private ResultActions send(RequestPostProcessor who, org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request,
            Map<String, ?> body) throws Exception {
        return mockMvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(body)));
    }

    private String key() {
        return "cv97r-" + s + "-" + (keys++);
    }
}
