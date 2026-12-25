package com.complex.platform.access.staff;

// 文件版本：V0.03

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.staff.StaffPayrollModels.PerformanceFact;
import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;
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
 * 第十八批 CW 段第 446 条 446-R1（PGM:287「展示给用户的一切文字，包括……状态、枚举取值……日期时间等，必须全部为中文，不得出现任何英文（如 active/draft
 * 英文状态、mm/dd/yyyy 英文日期格式、英文按钮或提示）」；ENUM:240「员工状态」行「待入职、在职、试岗、停岗、离职」）：员工状态变更、奖惩两类审批原件
 * （复核单 reason，审批链页「提交时原始内容与凭证」原样给上一级看）写中文员工状态、北京时间到分钟与员工「姓名（账号）」（第十八批裁决 100），奖惩金额写元。
 * 经办人是酒吧人事（商户账号持 staff.payroll.manage、staff.profile.review，且是该员工直属领导）；不挂部门线，人事会签不解析，复核单照样建立。
 * 复核单由平台管理员读。真实 HTTP、蛇形键、真实授权链；夹具随测试事务回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class StaffApprovalOriginalJdbcIntegrationTests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = UUID.randomUUID().toString().substring(0, 8);
    private final String project = "prj_b121ao_" + s;
    private final String merchant = "mch_b121ao_" + s;
    private final String company = "ent_b121ao_" + s;
    private final String employee = "usr_b121ao_e_" + s;
    private final String profileId = "stf_b121ao_" + s;
    private final String managerId = "usr_b121ao_m_" + s;
    private RequestPostProcessor manager;
    private RequestPostProcessor employeeLogin;
    private RequestPostProcessor admin;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "审批原件综合体" + s);
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) "
                + "VALUES(?,'审批原件主体','management_company','active',now(),now())", company);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,contract_entity_id,settlement_entity_id,project_id,status,"
                + "created_at,updated_at) VALUES(?,'审批原件酒吧','bar',?,?,?,?,'active',now(),now())", merchant, company, company, company, project);
        employeeLogin = new StaffRequestFixture(jdbc).staff(employee, "staff", project, merchant, "staff.payroll.view_mine");
        jdbc.update("INSERT INTO staff_profiles(id,project_id,merchant_id,user_id,name,company_id,registration_status,status,employment_status,"
                + "is_sales_position,created_at,updated_at) VALUES(?,?,?,?,?,?,'approved','active','employed',false,now(),now())",
                profileId, project, merchant, employee, "赵六" + s, company);
        manager = new StaffRequestFixture(jdbc).staff(managerId, "staff", project, merchant, "staff.payroll.manage", "staff.profile.review");
        // 状态变更须由该员工直属领导发起（StaffHrRoutingService.requireDirectSupervisor）
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id, updated_by) VALUES (?, ?, ?)", employee, managerId, managerId);
        admin = new StaffRequestFixture(jdbc).staff("usr_b121ao_admin_" + s, "platform_admin", null, null, "governance.supervisor_review.view");
    }

    // 状态变更：中文员工状态、生效时间北京时间到分钟。修复前原件是「状态 employed → departed；生效时间 2099-01-01T01:00:00Z」。
    @Test
    void employmentStatusOriginalShowsChineseStatusAndBeijingMinutes() throws Exception {
        String reason = reasonOf(submit("/api/v1/staff/profiles/" + profileId + "/employment-status",
                "{\"idempotency_key\":\"b121ao-es-" + s + "\",\"employment_status\":\"departed\",\"effective_at\":\"2099-01-01T01:00:00Z\","
                        + "\"reason\":\"合同到期\"}"));
        assertThat(reason).contains("员工 赵六" + s + "（" + employee + "） 状态 在职 → 离职；生效时间 2099-01-01 09:00")
                .doesNotContain("employed").doesNotContain("departed").doesNotContain("2099-01-01T");
    }

    // 奖惩：写员工「姓名（账号）」、金额写元（第十八批裁决 100）。修复前原件是「扣罚 usr_… 2099-01 5000 分：迟到」。
    @Test
    void payrollAdjustmentOriginalShowsEmployeeName() throws Exception {
        String reason = reasonOf(submit("/api/v1/staff/payroll/adjustments",
                "{\"idempotency_key\":\"b121ao-pa-" + s + "\",\"user_id\":\"" + employee + "\",\"month\":\"2099-01\",\"adj_type\":\"penalty\","
                        + "\"amount_cent\":5000,\"reason\":\"迟到\"}"));
        assertThat(reason).contains("扣罚 赵六" + s + "（" + employee + "） 2099-01 50.00 元：迟到").doesNotContain("5000 分");
    }

    // 第 477 条 477-R1（BSM:1490「发生违规按对应分值扣分」；PGM:272「涉及的人员与角色，都必须可点击、可追溯」）：扣分原件写明扣谁、哪个月、哪条规则、几分、为什么。
    @Test
    void scoreDeductionOriginalShowsEmployeeMonthRuleAndPoints() throws Exception {
        approvedScheme();
        String reason = reasonOf(submit("/api/v1/staff/payroll/performance-adjustments",
                "{\"idempotency_key\":\"b168-sd-" + s + "\",\"user_id\":\"" + employee + "\",\"month\":\"2099-01\",\"rule_code\":\"擅自离岗\","
                        + "\"reason\":\"晚高峰离岗二十分钟\"}"));
        assertThat(reason).isEqualTo("绩效扣分 员工 赵六" + s + "（" + employee + "），2099-01，违规事项 擅自离岗，2.5 分；事由 晚高峰离岗二十分钟");
    }

    // 第 477 条 477-R2（BSM:1490「员工可对扣分提出申诉……过程与结论均留痕」）：申诉原件写明谁申诉、原扣分是哪一笔。
    @Test
    void scoreAppealOriginalShowsOriginalDeduction() throws Exception {
        String scheme = approvedScheme();
        String deduction = "psd_b168_" + s;
        jdbc.update("INSERT INTO staff_performance_score_adjustments(id,user_id,month,project_id,merchant_id,points,rule_code,scheme_version_id,reason,review_id,"
                + "status,created_by,approved_at) VALUES(?,?,'2099-01',?,?,2.5,'擅自离岗',?,'晚高峰离岗二十分钟',?,'approved',?,now())",
                deduction, employee, project, merchant, scheme, "rv_b168_" + s, managerId);
        String reason = reasonOf(submitAs(employeeLogin, "/api/v1/staff/payroll/performance-adjustments/" + deduction + "/appeals",
                "{\"idempotency_key\":\"b168-sa-" + s + "\",\"reason\":\"当时送客人上车\"}"));
        assertThat(reason).isEqualTo("员工 赵六" + s + "（" + employee + "） 申诉绩效扣分（原扣分单 " + deduction
                + "，2099-01，违规事项 擅自离岗，2.5 分，原事由 晚高峰离岗二十分钟）：当时送客人上车");
    }

    // 第 564 条 564-R1（ENUM:283「出厂默认 20%」）：扣除上限与允许的上下限写百分比，改前改后都写。
    @Test
    void penaltyCapOriginalShowsPercentBeforeAndAfter() throws Exception {
        jdbc.update("UPDATE staff_policy_settings SET numeric_value=2000,min_value=0,max_value=10000 WHERE policy_key='payroll_penalty_cap_bps' AND scope_id='global'");
        String reviewer = "usr_b168_r_" + s;
        new StaffRequestFixture(jdbc).staff(reviewer, "staff", project, null, "governance.supervisor_review.approve");
        String lines = String.join(",", List.of("hr_review", "finance_review", "legal_review").stream()
                .map(line -> "{\"line_code\":\"" + line + "\",\"final_approver_id\":\"" + reviewer + "\"}").toList());
        String reason = reasonOf(submit("/api/v1/staff/settings/payroll-penalty-cap",
                "{\"idempotency_key\":\"b168-pc-" + s + "\",\"value\":2550,\"min_value\":500,\"max_value\":10000,\"reason\":\"按新制度调整\","
                        + "\"parallel_lines\":[" + lines + "]}"));
        assertThat(reason).isEqualTo("普通扣除上限 20% → 25.5%；允许下限 0% → 5%；允许上限 100% → 100%；事由 按新制度调整");
    }

    // ── 夹具 ─────────────────────────────────────────────────────────────────────────────────────

    /** 已批薪资方案（发薪主体为本项目），本店已批绩效规则里有「擅自离岗」2.5 分。 */
    private String approvedScheme() {
        jdbc.update("UPDATE staff_profiles SET company_id=? WHERE id=?", project, profileId);
        return PayrollApprovedFactsFixture.createForSubject(jdbc, json, employee, project, merchant, project, managerId, "2099-01", 500000, 100000,
                new PerformanceFact(false, true, "测试目标达成事实"), Map.of("擅自离岗", new BigDecimal("2.50")), List.of()).scheme();
    }

    private String submit(String url, String body) throws Exception {
        return submitAs(manager, url, body);
    }

    private String submitAs(RequestPostProcessor who, String url, String body) throws Exception {
        return JsonPath.read(mockMvc.perform(post(url).with(who).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.review_id");
    }

    private String reasonOf(String reviewId) throws Exception {
        return JsonPath.read(mockMvc.perform(get("/api/v1/platform/supervisor-review/" + reviewId).with(admin))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.reason");
    }
}
