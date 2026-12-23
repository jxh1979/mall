package com.complex.platform.access.staff;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批第 563 条（PGM:272；规矩 40「姓名（账号）」；第 445 条先例）：薪酬页按姓名选员工与取名用的员工清单，范围同录奖惩（staff.payroll.manage）；商户账号另列
 * 本商户其他经营项目的员工，只供取名与看申诉，不能录奖惩（adjustable 为 false）。prod 档真实网页登录，夹具随测试事务回滚。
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
class StaffPayrollStaffOptionsProdHttpTests {

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PiiCipher piiCipher;

    private final ObjectMapper json = new ObjectMapper();
    private final String s = String.valueOf(System.nanoTime());

    /** 发薪公司的薪资人员：本公司在职、停岗、离职、已存档的都在，带解密后的姓名与员工状态；别的公司的与没有账号的不在。改前接口不存在：200 断言红。 */
    @Test
    void payrollOfficerListsOwnCompanyStaffIncludingLeavers() throws Exception {
        // 别的测试类真提交留下的档案用另一把密钥加密，读全部档案时会解密报错；在本事务里先排除，随事务回滚。
        jdbc.update("UPDATE staff_profiles SET delete_status = 'approved'");
        String company = company("a");
        String other = company("b");
        employee("on", company, null, company, "employed", "张三");
        employee("off", company, null, company, "suspended", "李四");
        employee("left", company, null, company, "departed", "王五");
        employee("filed", company, null, company, "departed", "赵六");
        jdbc.update("UPDATE staff_profiles SET archived_at = now(), archived_by = 'usr_pso' WHERE user_id = ?", id("filed"));
        employee("other", other, null, other, "employed", "孙七");
        jdbc.update("INSERT INTO staff_profiles (id, project_id, user_id, name, company_id, registration_status, status, created_at, updated_at)"
                + " VALUES (?, ?, NULL, ?, ?, 'submitted', 'active', now(), now())", "stf_pso_reg_" + s, company, "周八", company);

        assertThat(options(web().staff(id("hr"), "staff", company, null, "staff.payroll.manage"))).containsExactlyInAnyOrder(
                id("on") + "|张三|employed|true", id("off") + "|李四|suspended|true", id("left") + "|王五|departed|true",
                id("filed") + "|赵六|departed|true");
    }

    /** 商户账号：本商户的员工都在，账号所在项目以外的只供取名（adjustable 为 false）；他商户的不在。改前接口不存在：200 断言红。 */
    @Test
    void merchantAccountGetsItsOtherProjectStaffForNamesOnly() throws Exception {
        String company = company("m");
        String home = project("1");
        String second = project("2");
        String bar = merchant("a", home, company);
        String neighbour = merchant("b", home, company);
        employee("home", home, bar, company, "employed", "张三");
        employee("second", second, bar, company, "employed", "李四");
        employee("neighbour", home, neighbour, company, "employed", "王五");

        assertThat(options(web().staff(id("bm"), "staff", home, bar, "staff.payroll.manage"))).containsExactlyInAnyOrder(
                id("home") + "|张三|employed|true", id("second") + "|李四|employed|false");
    }

    /** 只持排班权限的：403 PERMISSION_DENIED。改前接口不存在：403 断言红。 */
    @Test
    void shiftManagerWithoutPayrollPermissionIsForbidden() throws Exception {
        MockHttpServletResponse response = call(web().staff(id("shift"), "staff", company("s"), null, "staff.shift.manage"));
        assertThat(response.getStatus()).isEqualTo(403);
        assertThat(json.readTree(response.getContentAsString(StandardCharsets.UTF_8)).path("detail_code").asText()).isEqualTo("PERMISSION_DENIED");
    }

    private WebLoginFixture web() {
        return new WebLoginFixture(mockMvc, jdbc);
    }

    private MockHttpServletResponse call(RequestPostProcessor who) throws Exception {
        return mockMvc.perform(get("/api/v1/staff/payroll/staff-options").with(who)).andReturn().getResponse();
    }

    /** 清单各行「账号|姓名|员工状态|能否录奖惩」。 */
    private List<String> options(RequestPostProcessor who) throws Exception {
        MockHttpServletResponse response = call(who);
        String body = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(body).isEqualTo(200);
        List<String> rows = new ArrayList<>();
        for (JsonNode row : json.readTree(body).at("/data/items")) {
            rows.add(row.path("user_id").asText() + "|" + row.path("name").asText() + "|" + row.path("employment_status").asText() + "|"
                    + row.path("adjustable").asText());
        }
        return rows;
    }

    private String id(String tag) {
        return "usr_pso_" + tag + "_" + s;
    }

    private String company(String tag) {
        String company = "be_pso_" + tag + "_" + s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", company, "薪酬选员工公司" + System.nanoTime());
        return company;
    }

    private String project(String tag) {
        String project = "prj_pso_" + tag + "_" + s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "薪酬选员工综合体" + System.nanoTime());
        return project;
    }

    private String merchant(String tag, String project, String company) {
        String merchant = "mch_pso_" + tag + "_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, business_entity_id, contract_entity_id, settlement_entity_id, project_id,"
                + " status, created_at, updated_at) VALUES (?, ?, 'bar', ?, ?, ?, ?, 'active', now(), now())",
                merchant, "薪酬选员工酒吧" + System.nanoTime(), company, company, company, project);
        return merchant;
    }

    /** 一名员工：账号加已通过登记的档案，姓名按落库口径加密。 */
    private void employee(String tag, String project, String merchant, String company, String employmentStatus, String name) {
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'staff', ?, ?, 'active', now())", id(tag), id(tag), project, merchant);
        jdbc.update("INSERT INTO staff_profiles (id, project_id, merchant_id, user_id, name, company_id, registration_status, status,"
                + " employment_status, is_sales_position, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, 'approved', 'active', ?, false, now(), now())",
                "stf_pso_" + tag + "_" + s, project, merchant, id(tag), piiCipher.encrypt(name), company, employmentStatus);
    }
}
