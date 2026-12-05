package com.complex.platform.facility;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.StaffRequestFixture;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 455 条 455-R1（BSM:569「存档（先下线）：配错了或暂时不用，点「存档」就从各处的选择列表里隐藏，不再被新业务选用；但历史照样能查、能对账。」；
 * BSM:577「员工档案、设施设备、商户服务工单、卡座预订这类业务记录，现在也支持存档、以及审批后删除」）：季节性停用的设备存档后照常保养或改状态，
 * 存档与删除申请标记不被清掉。真实 HTTP、蛇形键；持 facility.equipment.manage、挂新项目不挂商户的员工；夹具随测试事务回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class FacilityEquipmentArchiveKeptJdbcIntegrationTests {

    private static final String BASE = "/api/v1/facility/equipment";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = Long.toString(ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L));
    private final String project = "r455_prj_" + s;
    private final String equipment = "r455_feq_" + s;
    private RequestPostProcessor engineer;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','设备存档回归综合体','active',now(),now())", project);
        jdbc.update("INSERT INTO facility_equipment(id,name,equipment_type,status,maintenance_cycle_days,project_id,created_at,updated_at)"
                + " VALUES(?,'冷却塔','hvac','normal',30,?,now(),now())", equipment, project);
        engineer = new StaffRequestFixture(jdbc).staff("usr_r455_eng_" + s, "staff", project, null, "facility.equipment.manage");
        send(BASE + "/" + equipment + "/archive", "{\"reason\":\"冬季停用\"}");
    }

    /** 已存档设备登记维保完成：默认列表仍不含它；含已存档列表里存档时间、存档理由还在，最近维保类型已记、状态回在用。修复前红：维保后存档时间被清、默认列表又出现。 */
    @Test
    void maintenanceDoneKeepsArchiveMark() throws Exception {
        mockMvc.perform(post(BASE + "/" + equipment + "/maintenance-done").with(engineer)
                        .param("idempotency_key", "r455-mt-" + s).param("maintenance_type", "scheduled_maintenance"))
                .andExpect(status().isOk());

        assertThat(JsonPath.<List<String>>read(body(BASE), "$.data.items[*].id")).doesNotContain(equipment);
        String archived = body(BASE + "?include_archived=true");
        String row = "$.data.items[?(@.id == '" + equipment + "')]";
        assertThat(JsonPath.<List<Object>>read(archived, row + ".archived_at")).singleElement().isNotNull();
        assertThat(JsonPath.<List<Object>>read(archived, row + ".archive_reason")).containsExactly("冬季停用");
        assertThat(JsonPath.<List<Object>>read(archived, row + ".last_maintenance_type")).containsExactly("scheduled_maintenance");
        assertThat(JsonPath.<List<Object>>read(archived, row + ".status")).containsExactly("normal");
    }

    /** 已存档设备改为维保中：库内存档时间、存档人不变（用维保中，不用告警、故障，免得经事件另生工单）。修复前红：两列被清空。 */
    @Test
    void statusChangeKeepsArchiveMark() throws Exception {
        Map<String, Object> before = archiveColumns();
        assertThat(before.get("archived_at")).isNotNull();
        send(BASE + "/" + equipment + "/status", "{\"status\":\"maintenance\",\"idempotency_key\":\"r455-st-" + s + "\"}");

        assertThat(archiveColumns()).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT status FROM facility_equipment WHERE id = ?", String.class, equipment)).isEqualTo("maintenance");
    }

    /** 已存档并提交删除申请的设备登记维保完成：删除申请仍待审批、删除理由不变。修复前红：删除申请被悄悄撤成 none。 */
    @Test
    void maintenanceDoneKeepsPendingDeleteRequest() throws Exception {
        send(BASE + "/" + equipment + "/delete-request", "{\"reason\":\"设备已拆除\"}");
        mockMvc.perform(post(BASE + "/" + equipment + "/maintenance-done").with(engineer)
                        .param("idempotency_key", "r455-dm-" + s).param("maintenance_type", "routine_inspection"))
                .andExpect(status().isOk());

        assertThat(jdbc.queryForMap("SELECT delete_status, delete_reason FROM facility_equipment WHERE id = ?", equipment))
                .containsEntry("delete_status", "pending").containsEntry("delete_reason", "设备已拆除");
    }

    private Map<String, Object> archiveColumns() {
        return jdbc.queryForMap("SELECT archived_at, archived_by FROM facility_equipment WHERE id = ?", equipment);
    }

    private void send(String url, String json) throws Exception {
        mockMvc.perform(post(url).with(engineer).contentType(MediaType.APPLICATION_JSON).content(json)).andExpect(status().isOk());
    }

    private String body(String url) throws Exception {
        return mockMvc.perform(get(url).with(engineer)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
    }
}
