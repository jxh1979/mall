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
import java.time.Instant;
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
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批裁决 97⑩（2026-12-04 操作员答复 10 J444-06「加「整个项目」一项」：保留按设备登记，另可选「整个项目」；选了整个项目立即停止新增核销；
 * 检修单写项目，经主管确认并完成合格巡检后放行）、97⑮（答复 15 J444-26，操作员更正「主管可以修改登记的设备」）：设备故障不带设备码即整个项目，
 * 开放判定报 PROJECT_FAULT_STOPPED、不改营业态，故障之后填写的项目级检修经另一主管确认、加该检修填写之后的项目级合格巡检才放行；持确认检修码的主管可把
 * 设备故障改到本项目另一台设备或整个项目（理由必填），旧设备从改的那一刻起不再因本单停用；登记或处理过本单的人不能改，最高权限本人除外；已关闭的故障单也可改。
 * 夹具：本商户游乐项目两台已分级设备（A 关键、依赖；B 辅助）与一个没登记设备的项目。真库、真实 HTTP、真实授权链、蛇形键。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class AmusementIncidentDeviceChangeJdbcTests {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.valueOf(System.nanoTime());
    private final String complex = "prj_cv97d_" + s;
    private final String merchant = "mch_cv97d_" + s;
    private final String otherMerchant = "mch_cv97do_" + s;
    private final String project = "amu_cv97d_" + s;
    private final String bare = "amu_cv97db_" + s;
    private final String deviceA = "RIDE-A-" + s;
    private final String deviceB = "GATE-B-" + s;
    private final String vendor = "sup_cv97d_" + s;
    private StaffRequestFixture fixture;
    private RequestPostProcessor reporter;
    private RequestPostProcessor viewer;
    private RequestPostProcessor engineer;
    private RequestPostProcessor supervisor;
    private RequestPostProcessor confirmer;
    private RequestPostProcessor inspector;
    private int keys;

    @BeforeEach
    void seed() {
        fixture = new StaffRequestFixture(jdbc);
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','改登记设备回归综合体','active',now(),now())",
                complex);
        for (String m : List.of(merchant, otherMerchant)) {
            jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at)"
                    + " VALUES(?,'改登记设备回归游乐商户','amusement',?,'active',now(),now())", m, complex);
        }
        for (String p : List.of(project, bare)) {
            jdbc.update("INSERT INTO amusement_projects(id,project_name,capacity,open_status,eligibility_rule_json,merchant_id,created_at,updated_at)"
                    + " VALUES(?,'旋转木马',30,'open','{}'::jsonb,?,now(),now())", p, merchant);
        }
        jdbc.update("INSERT INTO amusement_devices(id,project_id,device_code,name,status,safety_check_interval_hours,last_pass_inspection_at,"
                + "merchant_id,created_at,updated_at,safety_class,dependency) VALUES(?,?,?,'主转盘','active',24,now(),?,now(),now(),'critical','dependent')",
                "dev_cv97da_" + s, project, deviceA, merchant);
        jdbc.update("INSERT INTO amusement_devices(id,project_id,device_code,name,status,safety_check_interval_hours,last_pass_inspection_at,"
                + "merchant_id,created_at,updated_at,safety_class) VALUES(?,?,?,'排队闸机','active',24,now(),?,now(),now(),'auxiliary')",
                "dev_cv97db_" + s, project, deviceB, merchant);
        jdbc.update("INSERT INTO inventory_suppliers(id,supplier_name,supplier_type,status,created_at,updated_at)"
                + " VALUES(?,'游乐检修公司','general','active',now(),now())", vendor);
        reporter = merchantStaff("reporter", "amusement.incident.create", "amusement.incident.view", "amusement.maintenance.confirm");
        viewer = merchantStaff("viewer", "amusement.safety_inspection.view", "amusement.device.view", "amusement.session.view");
        engineer = platformStaff("engineer", "amusement.maintenance.submit");
        supervisor = platformStaff("supervisor", "amusement.maintenance.confirm", "amusement.incident.close");
        confirmer = platformStaff("confirmer", "amusement.maintenance.confirm");
        inspector = platformStaff("inspector", "amusement.safety_inspection.create", "amusement.safety_inspection.submit",
                "amusement.safety_inspection.view", "evidence.attachment.create");
    }

    /**
     * 答复 10：设备故障不带设备码即整个项目——200、设备码为空；开放判定报 PROJECT_FAULT_STOPPED、营业态仍开放，一体机看板该项目故障 1 起。
     * 检修之前的项目级合格巡检、设备级检修经确认加其后的项目级合格巡检、项目级检修经另一主管确认但其后没有巡检，都仍拦；项目级检修填写之后再做项目级合格巡检才放行，
     * 看板归零。没登记设备的项目也能登记整个项目故障。
     */
    @Test
    void wholeProjectFaultStopsNewVerificationUntilProjectMaintenanceAndLaterProjectPass() throws Exception {
        report(Map.of("project_id", project, "incident_type", "fault"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.incident_type").value("fault"))
                .andExpect(jsonPath("$.data.device_id").doesNotExist());
        assertThat(blockedReasons()).contains("PROJECT_FAULT_STOPPED");
        assertThat(jdbc.queryForObject("SELECT open_status FROM amusement_projects WHERE id=?", String.class, project)).isEqualTo("open");
        assertThat(faultCount()).isEqualTo(1);

        passInspection(null);
        assertThat(blockedReasons()).contains("PROJECT_FAULT_STOPPED");
        confirm(maintenance(deviceA));
        passInspection(null);
        assertThat(blockedReasons()).contains("PROJECT_FAULT_STOPPED");
        confirm(maintenance(null));
        assertThat(blockedReasons()).contains("PROJECT_FAULT_STOPPED");
        passInspection(null);
        assertThat(blockedReasons()).doesNotContain("PROJECT_FAULT_STOPPED");
        assertThat(faultCount()).isZero();

        report(Map.of("project_id", bare, "incident_type", "fault"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.device_id").doesNotExist());
    }

    /**
     * 答复 15：故障登在关键依赖设备 A（报 CRITICAL_DEVICE_STOPPED），另一位主管改到辅助设备 B 并填理由——200、登记设备为 B；停用设备里 A 不在、B 在，
     * B 的原因含 fault、停用起点＝改设备时刻；处置记录一行 device_changed（前后设备码、理由、操作人）。
     */
    @Test
    void supervisorMovesFaultToTheRightDevice() throws Exception {
        String fault = fault(deviceA);
        assertThat(blockedReasons()).contains("CRITICAL_DEVICE_STOPPED");
        change(supervisor, fault, deviceB, "现场核实是闸机故障，主转盘正常")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.device_id").value(deviceB));
        Map<String, Object> action = jdbc.queryForMap("SELECT from_device_id, to_device_id, operator_user_id, operator_note, created_at"
                + " FROM amusement_incident_actions WHERE incident_id=? AND action_type='device_changed'", fault);
        assertThat(action).containsEntry("from_device_id", deviceA).containsEntry("to_device_id", deviceB)
                .containsEntry("operator_user_id", "usr_cv97d_supervisor_" + s).containsEntry("operator_note", "现场核实是闸机故障，主转盘正常");
        String stops = stops();
        assertThat(JsonPath.<List<String>>read(stops, "$.data[*].device_code")).containsExactly(deviceB);
        assertThat(JsonPath.<List<String>>read(stops, "$.data[0].reasons")).contains("fault");
        assertThat(Instant.parse(JsonPath.read(stops, "$.data[0].stopped_at")))
                .isEqualTo(((java.sql.Timestamp) action.get("created_at")).toInstant());
        assertThat(blockedReasons()).doesNotContain("CRITICAL_DEVICE_STOPPED");
    }

    /** 答复 10、15：改设备时设备码留空即改成整个项目——报 PROJECT_FAULT_STOPPED，A 不再因本单停用。 */
    @Test
    void moveToWholeProject() throws Exception {
        String fault = fault(deviceA);
        change(supervisor, fault, null, "全线控制柜跳闸，不是单台设备")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.device_id").doesNotExist());
        assertThat(blockedReasons()).contains("PROJECT_FAULT_STOPPED").doesNotContain("CRITICAL_DEVICE_STOPPED");
        assertThat(JsonPath.<List<String>>read(stops(), "$.data[*].device_code")).doesNotContain(deviceA);
    }

    /**
     * 闸门：没有确认检修码 403；理由空 400；设备不属本项目 404 DEVICE_NOT_FOUND；对事故改 400；改成同一台 400；别家商户主管 403 CROSS_MERCHANT_FORBIDDEN 且不落库；
     * 登记人、处理过本单的人（都持确认检修码）409 SINGLE_HAND_CLOSE_FORBIDDEN；最高权限本人登记的单自己改 200；同一请求编号同正文重提返回第一次的结果。
     */
    @Test
    void deviceChangeGates() throws Exception {
        String fault = fault(deviceA);
        change(merchantStaff("nobody", "amusement.incident.view"), fault, deviceB, "改到闸机").andExpect(status().isForbidden());
        change(supervisor, fault, deviceB, " ")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        change(supervisor, fault, "NO-SUCH-" + s, "改到闸机")
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail_code").value("DEVICE_NOT_FOUND"));
        String accident = JsonPath.read(report(Map.of("project_id", project, "severity", "low", "device_id", deviceA))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        change(supervisor, accident, deviceB, "改到闸机")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        change(supervisor, fault, deviceA, "还是主转盘")
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        RequestPostProcessor stranger = fixture.staff("usr_cv97d_stranger_" + s, "staff", complex, otherMerchant, "amusement.maintenance.confirm");
        change(stranger, fault, deviceB, "改到闸机")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
        change(reporter, fault, deviceB, "改到闸机")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("SINGLE_HAND_CLOSE_FORBIDDEN"));
        RequestPostProcessor handler = merchantStaff("handler", "amusement.incident.process", "amusement.maintenance.confirm");
        send(handler, post("/api/v1/amusement/incidents/" + fault + "/actions"), Map.of("idempotency_key", key(), "operator_note", "已到场",
                "target_status", "processing")).andExpect(status().isOk());
        change(handler, fault, deviceB, "改到闸机")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("SINGLE_HAND_CLOSE_FORBIDDEN"));
        assertThat(jdbc.queryForObject("SELECT device_id FROM amusement_incidents WHERE id=?", String.class, fault)).isEqualTo(deviceA);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM amusement_incident_actions WHERE incident_id=? AND action_type='device_changed'",
                Integer.class, fault)).isZero();

        String own = fault(deviceA);
        jdbc.update("UPDATE amusement_incidents SET reported_by_user_id=? WHERE id=?", SessionIssuer.MASTER_USER_ID, own);
        change(master(), own, deviceB, "最高权限更正").andExpect(status().isOk()).andExpect(jsonPath("$.data.device_id").value(deviceB));

        Map<String, Object> body = Map.of("idempotency_key", key(), "device_id", deviceB, "reason", "改到闸机");
        String first = send(supervisor, post("/api/v1/amusement/incidents/" + fault + "/device-change"), body)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        String again = send(supervisor, post("/api/v1/amusement/incidents/" + fault + "/device-change"), body)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.replayed").value(true))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(JsonPath.<Object>read(again, "$.data")).isEqualTo(JsonPath.read(first, "$.data"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM amusement_incident_actions WHERE incident_id=? AND action_type='device_changed'",
                Integer.class, fault)).isEqualTo(1);
    }

    /** 答复 8、15：已关闭的故障单仍可改设备；改过登记设备的主管算处理过本单，之后自己关单 409 SINGLE_HAND_CLOSE_FORBIDDEN。 */
    @Test
    void closedFaultCanBeMovedAndTheMoverCannotCloseIt() throws Exception {
        String closed = fault(deviceA);
        close(platformStaff("closer", "amusement.incident.close"), closed).andExpect(status().isOk());
        change(supervisor, closed, deviceB, "关单后发现登记错设备").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("closed"))
                .andExpect(jsonPath("$.data.device_id").value(deviceB));

        String open = fault(deviceA);
        change(supervisor, open, deviceB, "改到闸机").andExpect(status().isOk());
        close(supervisor, open)
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("SINGLE_HAND_CLOSE_FORBIDDEN"));
    }

    // ── 夹具 ─────────────────────────────────────────────────────────────────────────────────────

    /** 本商户员工（中文角色名、后缀纯数字）。 */
    private RequestPostProcessor merchantStaff(String tag, String... permissions) {
        return fixture.staff("usr_cv97d_" + tag + "_" + s, "staff", complex, merchant, permissions);
    }

    /** 本综合体平台账号（不挂商户）。 */
    private RequestPostProcessor platformStaff(String tag, String... permissions) {
        return fixture.staff("usr_cv97d_" + tag + "_" + s, "platform_admin", complex, null, permissions);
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

    /** 工作手机「游乐事故 / 故障登记」实发形状：标题、经过、渠道固定，其余按用例。 */
    private ResultActions report(Map<String, String> fields) throws Exception {
        Map<String, Object> body = new HashMap<>(fields);
        body.put("idempotency_key", key());
        body.put("title", "设备异常");
        body.put("description", "现场登记");
        body.put("reported_channel", "staff_work_phone");
        return send(reporter, post("/api/v1/amusement/incidents"), body);
    }

    private String fault(String device) throws Exception {
        return JsonPath.read(report(Map.of("project_id", project, "incident_type", "fault", "device_id", device))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
    }

    /** 修改登记设备实发形状：device 为空即整个项目（不传 device_id）。 */
    private ResultActions change(RequestPostProcessor who, String incident, String device, String reason) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("idempotency_key", key(), "reason", reason));
        if (device != null) body.put("device_id", device);
        return send(who, post("/api/v1/amusement/incidents/" + incident + "/device-change"), body);
    }

    private ResultActions close(RequestPostProcessor who, String incident) throws Exception {
        return send(who, post("/api/v1/amusement/incidents/" + incident + "/close"), Map.of("idempotency_key", key(), "resolution", "已处置"));
    }

    /** 工程师填一条检修合格记录（device 为空即项目级），返回记录号。 */
    private String maintenance(String device) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("idempotency_key", key(), "project_id", project, "maintenance_vendor_id", vendor,
                "engineer_name", "张工", "result", "pass", "source_terminal", "web"));
        if (device != null) body.put("device_id", device);
        return JsonPath.read(send(engineer, post("/api/v1/amusement/maintenance-records"), body)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
    }

    /** 另一主管确认检修恢复营业。 */
    private void confirm(String record) throws Exception {
        send(confirmer, post("/api/v1/amusement/maintenance-records/" + record + "/confirm-resume"), Map.of("idempotency_key", key()))
                .andExpect(status().isOk());
    }

    /** 后台安全巡检页：合格巡检（附证据）建单并提交；device 为空即项目级。 */
    private void passInspection(String device) throws Exception {
        String evidence = JsonPath.read(mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                        .file(new MockMultipartFile("file", "pass.jpg", "image/jpeg", new byte[]{1, 2, 3}))
                        .param("business_type", "amusement_safety_inspection").param("attachment_role", "photo").with(inspector))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        Map<String, Object> body = new HashMap<>(Map.of("idempotency_key", key(), "project_id", project, "overall_result", "pass",
                "evidence_attachment_ids", List.of(evidence), "items", List.of(Map.of("item_code", "restraint", "item_name", "安全压杠", "result", "pass"))));
        if (device != null) body.put("device_id", device);
        String id = JsonPath.read(send(inspector, post("/api/v1/amusement/safety-inspections"), body)
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        send(inspector, post("/api/v1/amusement/safety-inspections/" + id + "/submit"), Map.of("idempotency_key", key(), "comment", "巡检合格"))
                .andExpect(status().isOk());
    }

    private List<String> blockedReasons() throws Exception {
        return JsonPath.read(mockMvc.perform(get("/api/v1/amusement/projects/" + project + "/open-eligibility").with(viewer))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.blocked_reasons");
    }

    private String stops() throws Exception {
        return mockMvc.perform(get("/api/v1/amusement/projects/" + project + "/devices/stops").with(viewer))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    /** 一体机游乐设施状态看板本项目那一行的未结故障数。 */
    private int faultCount() throws Exception {
        String board = mockMvc.perform(get("/api/v1/amusement/projects/status-board").with(viewer))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.<List<Integer>>read(board, "$.data.items[?(@.project_id == '" + project + "')].fault_count").get(0);
    }

    private ResultActions send(RequestPostProcessor who, org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request,
            Map<String, ?> body) throws Exception {
        return mockMvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(body)));
    }

    private String key() {
        return "cv97d-" + s + "-" + (keys++);
    }
}
