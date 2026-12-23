package com.complex.platform.terminal;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 686 条（PGM:659「所有业务数据默认按项目隔离」；2026-10-06 裁决与裁决 18：设备依次按绑定空间、商户、持有员工认综合体，认不出的只有平台管理员能管）：
 * 工作手机违规清单按设备所属综合体收范围。违规经真实上报接口登记。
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
class MdmViolationScopeProdHttpTests {

    private static final String URL = "/api/v1/terminals/mdm/violations";
    private static final String VIEW = "mdm.violation.view";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = String.valueOf(System.nanoTime());
    private final String projectA = "mvs_pa_" + s, projectB = "mvs_pb_" + s, merchantB = "mvs_mb_" + s;
    /** 甲的空间（设备另挂乙商户，空间在前）、甲的员工持有、乙商户、没登记。 */
    private final String atSpaceA = "mvs_space_" + s, heldInA = "mvs_held_" + s, ofMerchantB = "mvs_shop_" + s, unknown = "mvs_ghost_" + s;
    private WebLoginFixture web;

    @BeforeEach
    void seed() throws Exception {
        web = new WebLoginFixture(mvc, jdbc);
        for (String project : List.of(projectA, projectB)) {
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                    project, projectA.equals(project) ? "甲综合体" : "乙综合体");
        }
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, '乙店', 'catering', ?, 'active', now(), now())", merchantB, projectB);
        jdbc.update("INSERT INTO spaces (id, project_id, space_name, space_type, status, created_at, updated_at)"
                + " VALUES (?, ?, '甲铺位', 'shop', 'active', now(), now())", "mvs_sp_" + s, projectA);
        jdbc.update("INSERT INTO staff_profiles (id, project_id, user_id, name, company_id, registration_status, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, '甲员工', ?, 'approved', 'active', now(), now())", "mvs_st_" + s, projectA, "mvs_u_" + s, projectA);
        device(atSpaceA, "mvs_sp_" + s, merchantB, null);
        device(heldInA, null, null, "mvs_st_" + s);
        device(ofMerchantB, null, merchantB, null);
        RequestPostProcessor reporter = web.staff("mvs_r_" + s, "platform_admin", null, null, "mdm.device.manage");
        for (String device : List.of(atSpaceA, heldInA, ofMerchantB, unknown)) {
            mvc.perform(post(URL).with(reporter).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(Map.of(
                    "idempotency_key", "rep-" + device, "device_id", device, "violation_type", "other", "detail", "装了不许装的应用"))))
                    .andExpect(status().isOk());
        }
    }

    /** 挂甲的只见甲的两台，按乙的设备编号查为空；只剩甲一个启用综合体时没登记的那台仍不出。改前全见：断言红。 */
    @Test
    void projectStaffSeeOnlyDevicesOfTheirOwnComplex() throws Exception {
        RequestPostProcessor a = web.staff("mvs_a_" + s, "staff", projectA, null, VIEW);
        assertThat(devices(a, "")).containsExactlyInAnyOrder(atSpaceA, heldInA);
        assertThat(devices(a, "?device_id=" + ofMerchantB)).isEmpty();
        assertThat(devices(web.staff("mvs_b_" + s, "staff", projectB, null, VIEW), "")).containsExactly(ofMerchantB);
        jdbc.update("UPDATE projects SET status = 'suspended' WHERE status = 'active' AND id <> ?", projectA);
        assertThat(devices(a, "")).doesNotContain(unknown);
    }

    @Test
    void merchantAccountSeesOnlyDevicesOfItsMerchant() throws Exception {
        assertThat(devices(web.staff("mvs_m_" + s, "staff", projectB, merchantB, VIEW), "")).containsExactlyInAnyOrder(atSpaceA, ofMerchantB);
    }

    @Test
    void platformAdminAndMasterSeeAllWhileStaffWithoutProjectAreRefused() throws Exception {
        assertThat(devices(web.staff("mvs_p_" + s, "platform_admin", null, null, VIEW), "")).hasSize(4);
        assertThat(devices(web.master(), "")).containsExactlyInAnyOrder(atSpaceA, heldInA, ofMerchantB, unknown);
        mvc.perform(get(URL).with(web.staff("mvs_n_" + s, "staff", null, null, VIEW))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PROJECT_SCOPE_REQUIRED"));
    }

    private void device(String deviceId, String space, String merchant, String holder) {
        jdbc.update("INSERT INTO terminal_devices (id, device_id, device_code, terminal_type, binding_scope, bound_space_id, merchant_id, staff_id,"
                + " status, created_at, updated_at) VALUES (?, ?, ?, 'staff_work_phone', 'project', ?, ?, ?, 'bound', now(), now())",
                "dev_" + deviceId, deviceId, "DC-" + deviceId, space, merchant, holder);
    }

    /** 本用例四台设备里出现的那几台。 */
    private List<String> devices(RequestPostProcessor who, String query) throws Exception {
        List<String> ids = new ArrayList<>();
        json.readTree(mvc.perform(get(URL + query).with(who)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                .path("data").path("items").forEach(row -> ids.add(row.path("device_id").asText()));
        return ids.stream().filter(id -> id.endsWith(s)).toList();
    }
}
