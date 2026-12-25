package com.complex.platform.access.staff;

// 文件版本：V0.04
import static org.hamcrest.Matchers.hasItem;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = { "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex", "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}" })
@AutoConfigureMockMvc
@Transactional
class M010RegistrationHttpTests {
    @Autowired MockMvc mvc;
    @Autowired JdbcTemplate jdbc;

    @Test void unregisteredEmployeeCanSubmitButReceivesOnlyPendingReceipt() throws Exception {
        // U01-001/U05-003/U11-007：私人手机通道以 staff_private_phone 声明，并携带安装时生成的设备公钥/指纹；无证明 → 400。
        String noProof = "{\"idempotency_key\":\""+UUID.randomUUID()+"\",\"company_id\":\"be_proj_changsha\",\"name\":\"自助申请\",\"phone\":\"13800138000\"}";
        mvc.perform(post("/api/v1/staff/self-registrations").header("X-Terminal-Type", "staff_private_phone").contentType(MediaType.APPLICATION_JSON).content(noProof))
                .andExpect(status().isBadRequest());
        String[] proof = StaffTestActors.deviceProof();
        String body = "{\"idempotency_key\":\""+UUID.randomUUID()+"\",\"company_id\":\"be_proj_changsha\",\"name\":\"自助申请\",\"phone\":\"13800138000\","
                + "\"device_public_key\":\""+proof[0]+"\",\"device_fingerprint_hash\":\""+proof[1]+"\"}";
        mvc.perform(post("/api/v1/staff/self-registrations").header("X-Terminal-Type", "staff_private_phone").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.registration_status").value("submitted"))
                .andExpect(jsonPath("$.data.id").isString()).andExpect(jsonPath("$.data.phone").doesNotExist())
                .andExpect(jsonPath("$.data.user_id").doesNotExist());
        mvc.perform(get("/api/v1/staff/registration-companies"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[0].name").isString());
    }

    /** 第 1134 条 1134-R3（BSM「公司自有员工由本人在私人手机 App 自助注册提交资料」）：平台自己的公司建得最早，后面又登记 500 家合作方公司，照样选得到，公司员工和它自营店的员工都注册得上。 */
    @Test void platformCompanyBehindFiveHundredNewerCompaniesStillAcceptsRegistrations() throws Exception {
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " SELECT 'be_m010_newer_' || no, '合作方公司' || no, 'management_company', 'active', now(), now() FROM generate_series(1, 500) no");
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, cooperation_form, business_entity_id, status, created_at, updated_at)"
                + " VALUES ('mch_m010_own', '长沙自营店', 'retail', 'self_operated', 'be_proj_changsha', 'active', now(), now())");
        mvc.perform(get("/api/v1/staff/registration-companies"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data[*].id", hasItem("be_proj_changsha")));
        for (String merchant : new String[] {"null", "\"mch_m010_own\""}) {
            String[] proof = StaffTestActors.deviceProof();
            mvc.perform(post("/api/v1/staff/self-registrations").header("X-Terminal-Type", "staff_private_phone").contentType(MediaType.APPLICATION_JSON)
                            .content("{\"idempotency_key\":\""+UUID.randomUUID()+"\",\"company_id\":\"be_proj_changsha\",\"merchant_id\":"+merchant
                                    + ",\"name\":\"自助申请\",\"device_public_key\":\""+proof[0]+"\",\"device_fingerprint_hash\":\""+proof[1]+"\"}"))
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.registration_status").value("submitted"));
        }
    }

    @Test void openingSelfRegistrationDoesNotOpenManagementOrApproval() throws Exception {
        mvc.perform(get("/api/v1/staff/profiles")).andExpect(status().isUnauthorized());
        mvc.perform(post("/api/v1/staff/registrations/unknown/review").contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"test\",\"decision\":\"approve\"}"))
                .andExpect(status().isUnauthorized());
    }
}
