package com.complex.platform.amusement;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 CV 段第 444 条 444-R1（BSM:1272「记录巡检、暂停、关闭、故障、超容和游客争议。」；BSM:1268 一体机展示故障；BSM:1271「……辅助设备只停用该台设备本身……」）：
 * 工作手机登记游乐事故与设备故障——区分事件类型（不传即事故），核项目存在且属本商户、故障须带本项目已登记的设备码；设备故障不按严重度整项目停运，
 * 一体机状态看板按项目数未结故障；事故照旧高危即停运。本商户员工真实 HTTP（工作手机登记屏的请求体，渠道 staff_work_phone）、真实授权链、蛇形键。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class AmusementFaultRegistrationJdbcTests {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = String.valueOf(System.nanoTime());
    private final String complex = "prj_cv444_" + s;
    private final String merchant = "mch_cv444_" + s;
    private final String otherMerchant = "mch_cv444o_" + s;
    private final String project = "amu_cv444_" + s;
    private final String otherProject = "amu_cv444o_" + s;
    private final String device = "RIDE-" + s;
    private RequestPostProcessor staff;
    private int keys;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','故障登记回归综合体','active',now(),now())",
                complex);
        for (String m : List.of(merchant, otherMerchant)) {
            jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at)"
                    + " VALUES(?,'故障登记回归游乐商户','amusement',?,'active',now(),now())", m, complex);
        }
        jdbc.update("INSERT INTO amusement_projects(id,project_name,capacity,open_status,eligibility_rule_json,merchant_id,created_at,updated_at)"
                + " VALUES(?,'旋转木马',30,'open','{}'::jsonb,?,now(),now())", project, merchant);
        jdbc.update("INSERT INTO amusement_projects(id,project_name,capacity,open_status,eligibility_rule_json,merchant_id,created_at,updated_at)"
                + " VALUES(?,'他家过山车',20,'open','{}'::jsonb,?,now(),now())", otherProject, otherMerchant);
        jdbc.update("INSERT INTO amusement_devices(id,project_id,device_code,name,status,safety_check_interval_hours,last_pass_inspection_at,"
                + "merchant_id,created_at,updated_at,safety_class) VALUES(?,?,?,'排队闸机','active',24,now(),?,now(),now(),'auxiliary')",
                "dev_cv444_" + s, project, device, merchant);
        staff = new StaffRequestFixture(jdbc).staff("usr_cv444_" + s, "staff", complex, merchant,
                "amusement.incident.create", "amusement.incident.view", "amusement.session.view");
    }

    /** 辅助设备故障（高危）：落 fault、游乐项目号取 project_id、项目照常开放；状态看板该项目故障 1 起。 */
    @Test
    void faultIsRecordedWithDeviceAndCountedOnTheBoardWithoutPausingTheProject() throws Exception {
        report(Map.of("project_id", project, "incident_type", "fault", "device_id", device, "severity", "high"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.incident_type").value("fault"))
                .andExpect(jsonPath("$.data.amusement_project_id").value(project))
                .andExpect(jsonPath("$.data.device_id").value(device));
        assertThat(openStatus(project)).isEqualTo("open");

        String board = mockMvc.perform(get("/api/v1/amusement/projects/status-board").with(staff))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(JsonPath.<List<Integer>>read(board, "$.data.items[?(@.project_id == '" + project + "')].fault_count")).containsExactly(1);
    }

    /**
     * 设备故障带了本项目没有的设备码 404 DEVICE_NOT_FOUND；事件类型只收事故与设备故障；都不落库。设备故障不带设备即整个项目（第十八批裁决 97⑩），
     * 见 AmusementIncidentDeviceChangeJdbcTests。
     */
    @Test
    void faultNeedsARegisteredDeviceAndTypeIsAClosedSet() throws Exception {
        report(Map.of("project_id", project, "incident_type", "fault", "device_id", "NO-SUCH-" + s, "severity", "medium"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail_code").value("DEVICE_NOT_FOUND"));
        report(Map.of("project_id", project, "incident_type", "over_capacity", "severity", "medium"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        assertThat(incidents(project)).isZero();
    }

    /** 报别家商户的项目 403 CROSS_MERCHANT_FORBIDDEN、报不存在的项目 404 PROJECT_NOT_FOUND：不落库，对方项目不因紧急事故停运。 */
    @Test
    void reportingAnotherMerchantsOrUnknownProjectIsRejected() throws Exception {
        report(Map.of("project_id", otherProject, "severity", "critical"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
        assertThat(openStatus(otherProject)).isEqualTo("open");
        assertThat(incidents(otherProject)).isZero();
        report(Map.of("project_id", "amu_cv444_none_" + s, "severity", "low"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail_code").value("PROJECT_NOT_FOUND"));
    }

    /** 不带事件类型即事故：照旧高危自动停运；游乐项目号同样取 project_id。 */
    @Test
    void accidentIsTheDefaultAndStillPausesOnHighSeverity() throws Exception {
        report(Map.of("project_id", project, "severity", "high"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.incident_type").value("accident"))
                .andExpect(jsonPath("$.data.amusement_project_id").value(project));
        assertThat(openStatus(project)).isEqualTo("paused");
    }

    /**
     * 第十八批裁决 97⑫⑬（答复 12「默认取登记当时，可改早到实际发生时刻（不能晚于登记）」；答复 13「……设备故障不再选级别」）：设备故障不带严重度照收，
     * 服务端记 high，统一异常表风险级 high；事故仍须带严重度；发生时刻晚于登记 400 VALIDATION_FAILED、不落库；改早的照存，登记时刻晚于它。
     */
    @Test
    void faultIsUnleveledAndOccurredTimeNotLaterThanRegistration() throws Exception {
        staff = new StaffRequestFixture(jdbc).staff("usr_cv444u_" + s, "staff", complex, merchant,
                "amusement.incident.create", "risk_alert.report");
        String fault = JsonPath.read(report(Map.of("project_id", project, "incident_type", "fault", "device_id", device))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.severity").value("high"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        assertThat(jdbc.queryForObject("SELECT risk_level FROM risk_alerts WHERE source_ref=?", String.class, fault)).isEqualTo("high");

        report(Map.of("project_id", project))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        report(Map.of("project_id", project, "severity", "low", "occurred_at", Instant.now().plusSeconds(600).toString()))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        assertThat(incidents(project)).isEqualTo(1);

        Instant occurred = Instant.now().minusSeconds(2400).truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
        String early = JsonPath.read(report(Map.of("project_id", project, "severity", "low", "occurred_at", occurred.toString()))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        Map<String, Object> row = jdbc.queryForMap("SELECT occurred_at, created_at FROM amusement_incidents WHERE id=?", early);
        assertThat(((java.sql.Timestamp) row.get("occurred_at")).toInstant()).isEqualTo(occurred);
        assertThat(((java.sql.Timestamp) row.get("created_at")).toInstant()).isAfter(occurred);
    }

    /** 收尾复核修复 CV-5（444-R1「merchant_id 取项目所属商户」）：不挂商户的本综合体平台账号代报本商户的项目——事件归属该商户，不取登录人的商户范围。 */
    @Test
    void platformAccountReportBelongsToTheProjectsMerchant() throws Exception {
        staff = new StaffRequestFixture(jdbc).staff("usr_cv444p_" + s, "platform_admin", complex, null, "amusement.incident.create");
        report(Map.of("project_id", project, "severity", "low")).andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT merchant_id FROM amusement_incidents WHERE project_id=?", String.class, project)).isEqualTo(merchant);
    }

    // ── 夹具 ─────────────────────────────────────────────────────────────────────────────────────

    /** 工作手机「游乐事故 / 故障登记」实发形状：标题、经过、渠道 staff_work_phone 固定，其余按用例。 */
    private ResultActions report(Map<String, String> fields) throws Exception {
        Map<String, Object> body = new HashMap<>(fields);
        body.put("idempotency_key", "cv444-" + s + "-" + (keys++));
        body.put("title", "设备异常");
        body.put("description", "现场登记");
        body.put("reported_channel", "staff_work_phone");
        return mockMvc.perform(post("/api/v1/amusement/incidents").with(staff)
                .contentType(MediaType.APPLICATION_JSON).content(JSON.writeValueAsString(body)));
    }

    private String openStatus(String id) {
        return jdbc.queryForObject("SELECT open_status FROM amusement_projects WHERE id=?", String.class, id);
    }

    private int incidents(String id) {
        return jdbc.queryForObject("SELECT count(*) FROM amusement_incidents WHERE project_id=?", Integer.class, id);
    }
}
