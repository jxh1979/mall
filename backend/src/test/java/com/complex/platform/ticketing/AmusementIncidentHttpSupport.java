package com.complex.platform.ticketing;

// 文件版本：V0.01

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 18EF 段两个 prod 档用例类共用：各岗位账号经 {@link WebLoginFixture} 真实网页登录，按页面实发形状建设备（工程岗批准分级）、登记与处理游乐事件、
 * 主管确认检修、做合格巡检（形状同 {@link AmusementDeviceStopScopeJdbcTests} 的助手）。
 */
final class AmusementIncidentHttpSupport {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final MockMvc mockMvc;
    private final JdbcTemplate jdbc;
    private final String complex;
    private final WebLoginFixture logins;
    private final String s = String.valueOf(System.nanoTime());
    private final Map<String, RequestPostProcessor> sessions = new HashMap<>();

    AmusementIncidentHttpSupport(MockMvc mockMvc, JdbcTemplate jdbc, String complex) {
        this.mockMvc = mockMvc;
        this.jdbc = jdbc;
        this.complex = complex;
        this.logins = new WebLoginFixture(mockMvc, jdbc);
    }

    String userId(String tag) {
        return "usr_ef_" + tag + "_" + s;
    }

    /** 本综合体公司员工（不挂商户），同一 tag 只登录一次。 */
    RequestPostProcessor staff(String tag, String... permissions) throws Exception {
        RequestPostProcessor known = sessions.get(tag);
        if (known == null) {
            known = logins.staff(userId(tag), "platform_admin", complex, null, permissions);
            sessions.put(tag, known);
        }
        return known;
    }

    RequestPostProcessor merchantStaff(String tag, String merchant, String... permissions) throws Exception {
        return logins.staff(userId(tag), "staff", complex, merchant, permissions);
    }

    RequestPostProcessor master() throws Exception {
        return logins.master();
    }

    ResultActions send(RequestPostProcessor who, String url, Map<String, ?> body) throws Exception {
        Map<String, Object> keyed = new HashMap<>(body);
        keyed.putIfAbsent("idempotency_key", "b156-" + UUID.randomUUID());
        return mockMvc.perform(post(url).with(who).contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(keyed)));
    }

    static <T> T read(ResultActions result, String path) throws Exception {
        return JsonPath.read(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), path);
    }

    /** 网页设备台账建档并经工程岗批准分级，最近合格巡检置为当前；返回设备码。 */
    String device(String project, String tag, String name, String safetyClass, String dependency) throws Exception {
        RequestPostProcessor manager = staff("manager", "amusement.device.manage", "amusement.device.view", "governance.supervisor_review.view");
        RequestPostProcessor engineer = staff("engineer", "amusement.device.class.approve", "governance.supervisor_review.approve",
                "governance.supervisor_review.view");
        jdbc.update("INSERT INTO org_hierarchy(user_id,superior_id) SELECT ?,? WHERE NOT EXISTS (SELECT 1 FROM org_hierarchy WHERE user_id=?)",
                userId("manager"), userId("engineer"), userId("manager"));
        jdbc.update("INSERT INTO staff_level_assignments(user_id,staff_level_id,organization_id) SELECT ?,'lvl_m3_upper',?"
                + " WHERE NOT EXISTS (SELECT 1 FROM staff_level_assignments WHERE user_id=?)", userId("engineer"), complex, userId("engineer"));
        String code = tag + "_" + s;
        Map<String, Object> request = new HashMap<>(Map.of("device_code", code, "name", name, "status", "active", "safety_check_interval_hours", 24,
                "safety_class", safetyClass, "operator_note", "按安全评估分级", "final_approver_id", userId("engineer")));
        if (dependency != null) {
            request.put("dependency", dependency);
        }
        String id = read(send(manager, "/api/v1/amusement/projects/" + project + "/devices", request).andExpect(status().isOk()), "$.data.id");
        List<String> reviews = read(mockMvc.perform(get("/api/v1/amusement/projects/" + project + "/devices/classification-changes").with(manager))
                .andExpect(status().isOk()), "$.data[?(@.device_id == '" + id + "')].review_id");
        send(engineer, "/api/v1/platform/supervisor-review/" + reviews.get(0) + "/approve", Map.of("decision", "approved", "comment", "工程岗复核同意"))
                .andExpect(status().isOk());
        jdbc.update("UPDATE amusement_devices SET last_pass_inspection_at = now() WHERE id=?", id);
        return code;
    }

    String deviceId(String code) {
        return jdbc.queryForObject("SELECT id FROM amusement_devices WHERE device_code=?", String.class, code);
    }

    /** 登记设备故障：deviceCode 为空即登记为整个项目。 */
    String fault(String project, String deviceCode) throws Exception {
        Map<String, Object> request = new HashMap<>(Map.of("project_id", project, "incident_type", "fault", "title", "设备故障", "description", "现场停机",
                "reported_channel", "web"));
        if (deviceCode != null) {
            request.put("device_id", deviceCode);
        }
        return read(register(request).andExpect(status().isOk()), "$.data.id");
    }

    ResultActions register(Map<String, ?> request) throws Exception {
        return send(staff("reporter", "amusement.incident.create"), "/api/v1/amusement/incidents", request);
    }

    ResultActions process(String incident, Map<String, ?> extra) throws Exception {
        Map<String, Object> request = new HashMap<>(Map.of("target_status", "processing", "operator_note", "已到场处理"));
        request.putAll(extra);
        return send(staff("handler", "amusement.incident.process", "amusement.incident.close"), "/api/v1/amusement/incidents/" + incident + "/actions", request);
    }

    ResultActions close(RequestPostProcessor who, String incident) throws Exception {
        return send(who, "/api/v1/amusement/incidents/" + incident + "/close", Map.of("resolution", "已处置完毕"));
    }

    RequestPostProcessor closer() throws Exception {
        return staff("closer", "amusement.incident.close");
    }

    /** 主管改故障登记设备：另一名主管把它改到 deviceCode。 */
    ResultActions changeDevice(String incident, String deviceCode) throws Exception {
        Map<String, Object> request = new HashMap<>(Map.of("reason", "现场核实登记对象"));
        if (deviceCode != null) {
            request.put("device_id", deviceCode);
        }
        return send(staff("changer", "amusement.maintenance.confirm"), "/api/v1/amusement/incidents/" + incident + "/device-change", request);
    }

    /** 工程师填检修、另一主管确认，再做合格巡检；deviceCode 为空即整个项目。 */
    void release(String project, String deviceCode) throws Exception {
        String vendor = "sup_ef_" + s;
        jdbc.update("INSERT INTO inventory_suppliers(id,supplier_name,supplier_type,status,created_at,updated_at)"
                + " VALUES(?,?,'general','active',now(),now()) ON CONFLICT DO NOTHING", vendor, "游乐检修公司" + s);
        Map<String, Object> maintenance = new HashMap<>(Map.of("project_id", project, "maintenance_vendor_id", vendor, "engineer_name", "张工",
                "result", "pass", "source_terminal", "web"));
        Map<String, Object> inspection = new HashMap<>(Map.of("project_id", project, "overall_result", "pass",
                "items", List.of(Map.of("item_code", "restraint", "item_name", "安全压杠", "result", "pass"))));
        if (deviceCode != null) {
            maintenance.put("device_id", deviceCode);
            inspection.put("device_id", deviceCode);
        }
        String record = read(send(staff("maint_eng", "amusement.maintenance.submit"), "/api/v1/amusement/maintenance-records", maintenance)
                .andExpect(status().isOk()), "$.data.id");
        send(staff("maint_sup", "amusement.maintenance.confirm"), "/api/v1/amusement/maintenance-records/" + record + "/confirm-resume", Map.of())
                .andExpect(status().isOk());
        RequestPostProcessor inspector = staff("inspector", "amusement.safety_inspection.create", "amusement.safety_inspection.submit",
                "amusement.safety_inspection.view", "evidence.attachment.create");
        String evidence = read(mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                .file(new MockMultipartFile("file", "pass.jpg", "image/jpeg", new byte[]{1, 2, 3}))
                .param("business_type", "amusement_safety_inspection").param("attachment_role", "photo").with(inspector)).andExpect(status().isOk()), "$.data.id");
        inspection.put("evidence_attachment_ids", List.of(evidence));
        String id = read(send(inspector, "/api/v1/amusement/safety-inspections", inspection).andExpect(status().isOk()), "$.data.id");
        send(inspector, "/api/v1/amusement/safety-inspections/" + id + "/submit", Map.of("comment", "巡检合格")).andExpect(status().isOk());
    }

    /** 游乐设施状态看板（listAmusementProjectStatusBoard）本项目那一行。 */
    Map<String, Object> board(String project) throws Exception {
        List<Map<String, Object>> rows = read(mockMvc.perform(get("/api/v1/amusement/projects/status-board").with(staff("board", "amusement.session.view")))
                .andExpect(status().isOk()), "$.data.items[?(@.project_id == '" + project + "')]");
        return rows.get(0);
    }
}
