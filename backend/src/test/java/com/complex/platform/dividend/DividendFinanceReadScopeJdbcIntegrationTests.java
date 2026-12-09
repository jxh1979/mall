package com.complex.platform.dividend;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.support.StaffRequestFixture;
import com.jayway.jsonpath.JsonPath;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DF 段第 459 条 459-R2、459-R3（真库、真实入口、真实授权链、蛇形键）：BSM:1793「平台财务：出分红单、审阅、把关净利润基数、发起发放。」；
 * PGM:659「所有业务数据默认按项目隔离，普通岗位没有跨项目查看权；只有项目之上的获授权岗位才可以跨项目汇总。」；PGM:682「内部稽核可查看本综合体全部数据」；
 * 第十八批裁决 71「既然是最高权限，不应该什么都能看到吗？」。不挂商户的员工账号读分红方案、分红单清单与详情、留存台账、商户费用台账清单、期间汇总、关账锁，
 * 按入口权限码可触及的项目读在该项目经营的商户；修复前一律 403 MERCHANT_SCOPE_REQUIRED（商户费用三处连最高权限也 403）。
 * 459-R5（2026-12-01 判-3②「划了哪些就给哪些」，逐项放开、全部加时段；第十八批裁决 77）：外部人员账号（外审）同样按授权读、只到本人项目，划了时段的
 * 只看账期整段（费用按整月）落在时段内的。459-R6（第 492 条）：同页暂不分红登记、关停结算、税率按可触及项目与时段读，商户账号仍 403 PLATFORM_SCOPE_REQUIRED。
 * 491-R1（BSM:1692「台账只追加、更正走红字冲销，不回改历史。」；裁决 71；PGM:682 外部人员只能查看）：商户费用手工录入与红字冲销按 manage 码可触及项目办，
 * 外部人员账号一律 403 MERCHANT_SCOPE_REQUIRED。回归：商户账号只看本商户、主理人视图不外发计算人。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class DividendFinanceReadScopeJdbcIntegrationTests {

    /** 分红期间与费用月份取远期，共享库里别的用例不会落在这一期。 */
    private static final String QUARTER = "2097-Q4";
    private static final String MONTH = "2097-10";
    private static final String DIVIDEND_VIEW = "finance.dividend.view";
    private static final String EXPENSE_VIEW = "finance.merchant_expense.view";
    private static final String EXPENSE_MANAGE = "finance.merchant_expense.manage";
    /** 未关账的月份（种子分红单只覆盖 2097 年第四季度）。 */
    private static final String OPEN_MONTH = "2097-07";
    private static final String EXPENSE_ROOT = "/api/v1/finance/merchant-expenses";
    private static final String HOLDS = "/api/v1/finance/dividends/holds";
    private static final String CLOSEOUTS = "/api/v1/finance/dividends/closeouts";
    private static final String TAX_RATES = "/api/v1/finance/dividends/tax-rates";
    private static final String STATEMENT = "/api/v1/finance/dividends/statements/";
    private static final String PLANS = "/api/v1/finance/dividends/plans";
    private static final String STATEMENTS = "/api/v1/finance/dividends/statements?period_label=" + QUARTER + "&page=1&page_size=200";
    private static final String RESERVES = "/api/v1/finance/dividends/reserve-releases?page=1&page_size=200";
    private static final String EXPENSES = "/api/v1/finance/merchant-expenses?period=" + MONTH + "&page=1&page_size=200";
    private static final String SUMMARY = "/api/v1/finance/merchant-expenses/summary?period=" + MONTH;
    private static final String LOCKS = "/api/v1/finance/merchant-expenses/period-locks?period=" + MONTH;

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = Long.toString(ThreadLocalRandom.current().nextLong(1_000_000_000L, 10_000_000_000L));
    private StaffRequestFixture staffs;
    private String p1;
    private String p3;
    private String m1;
    private String m2;
    private String st1;
    private String st2;

    @BeforeEach
    void seed() {
        staffs = new StaffRequestFixture(jdbc);
        p1 = project("1", "甲");
        String p2 = project("2", "乙");
        p3 = project("3", "丙"); // 不挂任何商户
        m1 = merchant("1", p1);
        m2 = merchant("2", p2);
        st1 = approvedStatement(m1);
        st2 = approvedStatement(m2);
        for (String merchant : List.of(m1, m2)) {
            expense(merchant, "a", MONTH);
            expense(merchant, "b", MONTH);
        }
    }

    @AfterEach
    void signOut() {
        SecurityContextHolder.clearContext();
    }

    /** ① 平台财务（不挂商户，角色勾了「可以查看全部项目」）：方案、分红单清单与详情（平台视图照常返回计算人）、留存台账都看两家。修复前 403。 */
    @Test
    void allProjectsFinanceReadsEveryMerchantsDividends() throws Exception {
        RequestPostProcessor finance = allProjectsFinance();
        assertThat(this.<String>read(finance, PLANS, "$.data[*].merchant_id")).contains(m1, m2);
        assertThat(this.<String>read(finance, STATEMENTS, "$.data.items[*].merchant_id")).contains(m1, m2);
        mockMvc.perform(get("/api/v1/finance/dividends/statements/" + st2).with(finance)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.statement.merchant_id").value(m2))
                .andExpect(jsonPath("$.data.statement.computed_by").value("r459_computer"));
        assertThat(this.<String>read(finance, RESERVES, "$.data.items[*].merchant_id")).contains(m1, m2);
    }

    /** ② 本项目员工（不挂商户、普通角色持查看码）：只看本项目经营的商户；读别项目商户的分红单 403 CROSS_PROJECT_FORBIDDEN。修复前 403 MERCHANT_SCOPE_REQUIRED。 */
    @Test
    void projectStaffReadsOnlyDividendsOfReachableProjects() throws Exception {
        RequestPostProcessor staff = staffs.staff("r459usr_p1_" + s, "staff", p1, null, DIVIDEND_VIEW);
        assertThat(this.<String>read(staff, PLANS, "$.data[*].merchant_id")).containsOnly(m1);
        assertThat(this.<String>read(staff, STATEMENTS, "$.data.items[*].merchant_id")).containsOnly(m1);
        mockMvc.perform(get(STATEMENTS).with(staff)).andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(1));
        mockMvc.perform(get("/api/v1/finance/dividends/statements/" + st1).with(staff)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.statement.computed_by").value("r459_computer"));
        mockMvc.perform(get("/api/v1/finance/dividends/statements/" + st2).with(staff)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        assertThat(this.<String>read(staff, RESERVES, "$.data.items[*].merchant_id")).containsOnly(m1);
    }

    /** ③ 所在项目没有商户的员工：一家都读不到（空集合不退化为看全部）。修复前 403。 */
    @Test
    void staffOfProjectWithoutMerchantsReadsNothing() throws Exception {
        RequestPostProcessor staff = staffs.staff("r459usr_p3_" + s, "staff", p3, null, DIVIDEND_VIEW, EXPENSE_VIEW);
        mockMvc.perform(get(PLANS).with(staff)).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
        mockMvc.perform(get(STATEMENTS).with(staff)).andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(0));
        mockMvc.perform(get(RESERVES).with(staff)).andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(0));
        mockMvc.perform(get(EXPENSES).with(staff)).andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(0));
        mockMvc.perform(get(SUMMARY).with(staff)).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
        mockMvc.perform(get(LOCKS).with(staff)).andExpect(status().isOk()).andExpect(jsonPath("$.data").isEmpty());
    }

    /** ④ 没有项目归属的账号（普通员工与外部人员账号）403 PROJECT_SCOPE_REQUIRED。修复前外部人员账号 403 MERCHANT_SCOPE_REQUIRED。 */
    @Test
    void noProjectAccountsNeedProjectScope() throws Exception {
        for (String type : List.of("staff", "outsourced_vendor")) {
            RequestPostProcessor homeless = staffs.staff("r459usr_np_" + type + "_" + s, type, null, null, DIVIDEND_VIEW, EXPENSE_VIEW);
            for (String url : List.of(PLANS, STATEMENTS, EXPENSES)) {
                mockMvc.perform(get(url).with(homeless)).andExpect(status().isForbidden())
                        .andExpect(jsonPath("$.detail_code").value("PROJECT_SCOPE_REQUIRED"));
            }
        }
    }

    /**
     * 459-R5（判-3②；第十八批裁决 77「外审账号在各清单、明细和导出里只看得到这段时间内发生的记录；没有发生日期的资料（规则设置……）照常显示」）：外部人员账号
     * 按本人项目读分红与商户费用；划了时段的，分红单与留存台账只列账期整段落在时段内的，单张详情先判范围（CROSS_PROJECT_FORBIDDEN）、后判时段
     * （OUT_OF_AUDIT_DATA_WINDOW）；方案照常显示；商户费用清单只列整月在时段内的月份，所选月份不整月在时段内时汇总与关账锁为空。修复前 403 MERCHANT_SCOPE_REQUIRED。
     * 时段起日取月中（2097-02-15），钉住「整段在时段内」的起日一侧：2097-02 账期止日在时段内、起日在时段外，分红单与留存台账不列、详情 403
     * OUT_OF_AUDIT_DATA_WINDOW，费用清单不列 2097-02，该月汇总与关账锁为空。
     */
    @Test
    void windowedExternalAuditorReadsOwnProjectInsideWindowOnly() throws Exception {
        String a01 = statement(m1, "2097-01", "2097-01-01", "2097-01-31");
        String a02 = statement(m1, "2097-02", "2097-02-01", "2097-02-28");
        String a03 = statement(m1, "2097-03", "2097-03-01", "2097-03-31");
        String a06 = statement(m1, "2097-06", "2097-06-01", "2097-06-30");
        String a08 = statement(m1, "2097-08", "2097-08-01", "2097-08-31");
        String b08 = statement(m2, "2097-08", "2097-08-01", "2097-08-31");
        for (String month : List.of("2097-01", "2097-02", "2097-03", "2097-06")) {
            expense(m1, "w" + month, month);
        }
        expense(m2, "w2097-03", "2097-03");
        String extId = "r459usr_ext_" + s;
        RequestPostProcessor ext = staffs.staff(extId, "outsourced_vendor", p1, null, DIVIDEND_VIEW, EXPENSE_VIEW);
        setWindow(extId, "2097-02-15", "2097-06-15");

        String statements = "/api/v1/finance/dividends/statements?page=1&page_size=200";
        assertThat(this.<String>read(ext, statements, "$.data.items[*].id")).containsExactly(a03);
        mockMvc.perform(get(statements).with(ext)).andExpect(jsonPath("$.data.total").value(1));
        assertThat(this.<String>read(ext, RESERVES, "$.data.items[*].statement_id")).containsExactly(a03);
        mockMvc.perform(get(STATEMENT + a03).with(ext)).andExpect(status().isOk());
        for (String outside : List.of(a01, a02, a06, a08)) {
            mockMvc.perform(get(STATEMENT + outside).with(ext)).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.detail_code").value("OUT_OF_AUDIT_DATA_WINDOW"));
        }
        mockMvc.perform(get(STATEMENT + b08).with(ext)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        assertThat(this.<String>read(ext, PLANS, "$.data[*].merchant_id")).contains(m1).doesNotContain(m2);

        String expenses = EXPENSE_ROOT + "?page=1&page_size=200";
        assertThat(this.<String>read(ext, expenses, "$.data.items[*].merchant_id")).containsExactly(m1);
        assertThat(this.<String>read(ext, expenses, "$.data.items[*].period")).containsExactly("2097-03");
        mockMvc.perform(get(expenses).with(ext)).andExpect(jsonPath("$.data.total").value(1));
        assertThat(this.<String>read(ext, EXPENSE_ROOT + "/summary?period=2097-03", "$.data[*].merchant_id")).containsOnly(m1);
        assertThat(this.<String>read(ext, EXPENSE_ROOT + "/summary?period=2097-06", "$.data[*].merchant_id")).isEmpty();
        assertThat(this.<String>read(ext, EXPENSE_ROOT + "/summary?period=2097-02", "$.data[*].merchant_id")).isEmpty();
        assertThat(this.<String>read(ext, EXPENSE_ROOT + "/period-locks?period=2097-03", "$.data")).containsExactly(m1);
        assertThat(this.<String>read(ext, EXPENSE_ROOT + "/period-locks?period=2097-06", "$.data")).isEmpty();
        assertThat(this.<String>read(ext, EXPENSE_ROOT + "/period-locks?period=2097-02", "$.data")).isEmpty();
    }

    /**
     * 459-R6（第 492 条；J459-14 暂不分红登记按所暂停的账期判（裁决 43），不按登记那天；J459-15 关停结算按关店最后营业日；J459-18 税率全平台统一，
     * BSM:1776）：划了时段的外审读暂不分红登记、关停结算只到本人项目且在时段内的，税率照常显示。修复前 403 PLATFORM_SCOPE_REQUIRED。
     * 时段起日取月中（2097-02-15）：所暂停的 2097-02 那期起日在时段外，不列；p1 另一家 m3 关店最后营业日 2097-07-31 在时段外，外审不列，
     * 同项目未划时段的员工与最高权限照列。
     */
    @Test
    void windowedExternalAuditorReadsDividendSidePanelsInsideWindow() throws Exception {
        String holdIn = hold(m1, "2097-03", "2097-07-03 12:00:00+08");
        hold(m1, "2097-08", "2097-03-10 12:00:00+08");
        hold(m1, "2097-02", "2097-03-10 12:00:00+08");
        hold(m2, "2097-03", "2097-03-10 12:00:00+08");
        String m3 = merchant("3", p1);
        plan(m3);
        closeout(m1, "2097-03-31");
        closeout(m2, "2097-03-31");
        closeout(m3, "2097-07-31");
        String extId = "r459usr_sx_" + s;
        RequestPostProcessor ext = staffs.staff(extId, "outsourced_vendor", p1, null, DIVIDEND_VIEW);
        setWindow(extId, "2097-02-15", "2097-06-15");

        assertThat(this.<String>read(ext, HOLDS, "$.data[*].id")).containsExactly(holdIn);
        assertThat(this.<String>read(ext, CLOSEOUTS, "$.data[*].merchant_id")).containsExactly(m1);
        mockMvc.perform(get(TAX_RATES).with(ext)).andExpect(status().isOk()).andExpect(jsonPath("$.data").isNotEmpty());
        RequestPostProcessor staff = staffs.staff("r459usr_sxp_" + s, "staff", p1, null, DIVIDEND_VIEW);
        assertThat(this.<String>read(staff, CLOSEOUTS, "$.data[*].merchant_id")).containsExactlyInAnyOrder(m1, m3);
        assertThat(this.<String>read(master(), CLOSEOUTS, "$.data[*].merchant_id")).contains(m1, m2, m3);
    }

    /**
     * 459-R6（第 492 条，PGM:659「普通岗位没有跨项目查看权」）：不挂商户的本项目员工读暂不分红登记、关停结算只到可触及项目经营的商户（时段与他无关，
     * 内外都在）；商户账号三块仍 403 PLATFORM_SCOPE_REQUIRED；最高权限两家都在。修复前本项目员工列全平台。
     */
    @Test
    void projectStaffSidePanelsNarrowToReachableProjectsMerchantStaysForbidden() throws Exception {
        String holdIn = hold(m1, "2097-03", "2097-07-03 12:00:00+08");
        String holdOut = hold(m1, "2097-08", "2097-03-10 12:00:00+08");
        String holdOther = hold(m2, "2097-03", "2097-03-10 12:00:00+08");
        closeout(m1, "2097-03-31");
        closeout(m2, "2097-03-31");
        RequestPostProcessor staff = staffs.staff("r459usr_sp_" + s, "staff", p1, null, DIVIDEND_VIEW);
        assertThat(this.<String>read(staff, HOLDS, "$.data[*].id")).containsExactlyInAnyOrder(holdIn, holdOut);
        assertThat(this.<String>read(staff, CLOSEOUTS, "$.data[*].merchant_id")).containsExactly(m1);
        RequestPostProcessor merchant = staffs.staff("r459usr_sm_" + s, "staff", p1, m1, DIVIDEND_VIEW);
        for (String url : List.of(HOLDS, CLOSEOUTS, TAX_RATES)) {
            mockMvc.perform(get(url).with(merchant)).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.detail_code").value("PLATFORM_SCOPE_REQUIRED"));
        }
        assertThat(this.<String>read(master(), HOLDS, "$.data[*].id")).contains(holdIn, holdOut, holdOther);
        assertThat(this.<String>read(master(), CLOSEOUTS, "$.data[*].merchant_id")).contains(m1, m2);
    }

    /** ⑥ 回归：商户账号只看本商户、详情为主理人视图（不外发计算人）；最高权限看两家方案。 */
    @Test
    void merchantKeepsOwnScopeAndMasterReadsEveryPlan() throws Exception {
        RequestPostProcessor merchant = staffs.staff("r459usr_m1_" + s, "staff", p1, m1, DIVIDEND_VIEW);
        assertThat(this.<String>read(merchant, PLANS, "$.data[*].merchant_id")).containsOnly(m1);
        mockMvc.perform(get("/api/v1/finance/dividends/statements/" + st1).with(merchant)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.statement.computed_by").doesNotExist());
        assertThat(this.<String>read(master(), PLANS, "$.data[*].merchant_id")).contains(m1, m2);
    }

    /** 459-R3 ① 本项目员工读商户费用台账清单、期间汇总、关账锁：只看本项目经营的商户。修复前 403 MERCHANT_SCOPE_REQUIRED。 */
    @Test
    void projectStaffReadsOnlyMerchantExpensesOfReachableProjects() throws Exception {
        RequestPostProcessor staff = staffs.staff("r459usr_e1_" + s, "staff", p1, null, EXPENSE_VIEW);
        assertThat(this.<String>read(staff, EXPENSES, "$.data.items[*].merchant_id")).containsOnly(m1);
        mockMvc.perform(get(EXPENSES).with(staff)).andExpect(status().isOk()).andExpect(jsonPath("$.data.total").value(2));
        assertThat(this.<String>read(staff, SUMMARY, "$.data[*].merchant_id")).containsOnly(m1);
        assertThat(this.<String>read(staff, LOCKS, "$.data")).containsExactly(m1);
    }

    /** 459-R3 ② 平台财务（可查看全部项目）两家都在；③ 最高权限看全部（修复前连最高权限也 403）；⑤ 商户账号只看本商户。 */
    @Test
    void financeAndMasterReadEveryMerchantsExpensesMerchantKeepsOwn() throws Exception {
        RequestPostProcessor finance = allProjectsFinance();
        assertThat(this.<String>read(finance, EXPENSES, "$.data.items[*].merchant_id")).contains(m1, m2);
        assertThat(this.<String>read(finance, SUMMARY, "$.data[*].merchant_id")).contains(m1, m2);
        assertThat(this.<String>read(finance, LOCKS, "$.data")).contains(m1, m2);
        assertThat(this.<String>read(master(), EXPENSES, "$.data.items[*].merchant_id")).contains(m1, m2);
        RequestPostProcessor merchant = staffs.staff("r459usr_em1_" + s, "staff", p1, m1, EXPENSE_VIEW);
        assertThat(this.<String>read(merchant, EXPENSES, "$.data.items[*].merchant_id")).containsOnly(m1);
    }

    /**
     * 491-R1 ③（PGM:659；BSM:1692「更正走红字冲销」）：本项目不挂商户的员工按 manage 码可触及的项目录入、冲销；越界 403 CROSS_PROJECT_FORBIDDEN，排在 409
     * 关账锁之前（r459mex_a_ 那行所在月份已关账）；没有项目归属 403 PROJECT_SCOPE_REQUIRED；被拒的那笔落一条录入失败留痕。修复前一律 403 MERCHANT_SCOPE_REQUIRED。
     */
    @Test
    void projectStaffWritesOnlyReachableMerchants() throws Exception {
        RequestPostProcessor staff = staffs.staff("r491usr_p1_" + s, "staff", p1, null, EXPENSE_VIEW, EXPENSE_MANAGE);
        String own = JsonPath.read(create(staff, "p1own", m1).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        create(staff, "p1other", m2).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        reverse(staff, "p1rev", own).andExpect(status().isOk());
        reverse(staff, "p1revother", "r459mex_a_" + m2).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        RequestPostProcessor homeless = staffs.staff("r491usr_np_" + s, "staff", null, null, EXPENSE_VIEW, EXPENSE_MANAGE);
        create(homeless, "np", m1).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PROJECT_SCOPE_REQUIRED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'merchant_expense.manual_create_failed'"
                + " AND idempotency_key = ?", Integer.class, key("p1other"))).isEqualTo(1);
    }

    /**
     * 491-R1 ④（裁决 71「最高权限可以做所有操作」；BSM:1793 平台财务；PGM:682「两类都只能查看、不能修改任何业务数据」）：最高权限与可查看全部项目的平台财务
     * 给任一商户录入、冲销；外部人员账号录入、冲销一律 403 MERCHANT_SCOPE_REQUIRED、不落行。修复前最高权限与平台财务 403。
     */
    @Test
    void masterAndAllProjectsFinanceWriteAnyMerchantVendorForbidden() throws Exception {
        String entry = JsonPath.read(create(master(), "mst", m2).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8), "$.data.id");
        reverse(master(), "mstrev", entry).andExpect(status().isOk());
        create(allProjectsFinance(), "fin", m2).andExpect(status().isOk());
        RequestPostProcessor vendor = staffs.staff("r491usr_vd_" + s, "outsourced_vendor", p1, null, EXPENSE_VIEW, EXPENSE_MANAGE);
        create(vendor, "vd", m1).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("MERCHANT_SCOPE_REQUIRED"));
        reverse(vendor, "vdrev", "r459mex_a_" + m1).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("MERCHANT_SCOPE_REQUIRED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM merchant_expense_entries WHERE merchant_id = ? AND period = ?",
                Integer.class, m1, OPEN_MONTH)).isZero();
    }

    // ---------- 夹具 ----------

    private String project(String tag, String label) {
        String id = "r459prj_" + tag + "_" + s;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                id, "第459条回归综合体" + label + s);
        return id;
    }

    private String merchant(String tag, String project) {
        String id = "r459bar_" + tag + "_" + s;
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,status,project_id,created_at,updated_at)"
                + " VALUES(?,?,'bar','active',?,now(),now())", id, "第459条回归酒吧" + tag + s, project);
        return id;
    }

    /** 一张已批准的季度正式分红单，覆盖 2097 年 10 月（关账锁）。 */
    private String approvedStatement(String merchant) {
        return statement(merchant, QUARTER, "2097-10-01", "2097-12-31");
    }

    /** 一张已批准的正式分红单（留存 10 元、实发 70 元，各恒等式成立）；方案每商户一条。留存台账行就是这张单本身，不插释放台账（插了即「已释放」）。 */
    private String statement(String merchant, String label, String start, String end) {
        String plan = plan(merchant);
        String id = "r459ds_" + label + "_" + merchant;
        jdbc.update("INSERT INTO dividend_statements (id, merchant_id, plan_id, kind, period_label, period_start, period_end,"
                + " principal_user_id, platform_share_bps, tax_rate_bps, revenue_domains, include_inventory_cost, expense_types,"
                + " revenue_cent, cost_cent, expense_cent, net_profit_cent, distributable_cent, platform_share_cent,"
                + " principal_gross_cent, tax_cent, principal_net_cent, reserve_withheld_cent, payout_cent, status, computed_by)"
                + " VALUES (?, ?, ?, 'official', ?, ?::date, ?::date, ?, 2000, 0, 'bar,ticket', TRUE, 'labor',"
                + " 10000, 0, 0, 10000, 10000, 2000, 8000, 0, 8000, 1000, 7000, 'approved', 'r459_computer')",
                id, merchant, plan, label, start, end, "r459pr_" + merchant);
        return id;
    }

    /** 分红方案每商户一条（关停结算按关店最后营业日取方案，没有方案 404）。 */
    private String plan(String merchant) {
        String plan = "r459dp_" + merchant;
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, principal_name, status, payout_pay_slot, effective_from)"
                + " VALUES (?, ?, ?, '主理人', 'active', 1, DATE '2000-01-01') ON CONFLICT (id) DO NOTHING", plan, merchant, "r459pr_" + merchant);
        return plan;
    }

    private void expense(String merchant, String tag, String period) {
        jdbc.update("INSERT INTO merchant_expense_entries (id, merchant_id, period, expense_type, amount_cent, source, note, operator_user_id, created_at)"
                + " VALUES (?, ?, ?, 'labor', 10000, 'manual', '第459条回归人工费', 'r459_op', now())", "r459mex_" + tag + "_" + merchant, merchant, period);
    }

    /** 暂不分红登记（skip），recordedAt 为北京时间的登记时刻。 */
    private String hold(String merchant, String periodLabel, String recordedAt) {
        String id = "r459dph_" + periodLabel + "_" + merchant;
        jdbc.update("INSERT INTO dividend_period_holds (id, merchant_id, period_label, hold_type, reason, negotiation_result, recorded_by, recorded_at)"
                + " VALUES (?, ?, ?, 'skip', '第459条回归整期暂不分红', '主理人与平台公司协商一致', 'r459_op', ?::timestamptz)", id, merchant, periodLabel, recordedAt);
        return id;
    }

    /** 关停结算登记（待提交核实）。 */
    private void closeout(String merchant, String closedBusinessDate) {
        jdbc.update("INSERT INTO dividend_closeouts (id, merchant_id, closed_business_date, reason, status, created_by)"
                + " VALUES (?, ?, ?::date, '第459条回归关店', 'open', 'r459_op')", "r459dco_" + merchant, merchant, closedBusinessDate);
    }

    /** 平台财务：不挂商户，角色勾了「可以查看全部项目」并持分红与商户费用查看码、商户费用管理码。 */
    private RequestPostProcessor allProjectsFinance() {
        String id = "r459usr_fin_" + s;
        RequestPostProcessor finance = staffs.staff(id, "staff", p1, null, DIVIDEND_VIEW, EXPENSE_VIEW, EXPENSE_MANAGE);
        jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", "role_" + id);
        return finance;
    }

    // ---------- 请求 ----------

    /** 最高权限在「账号与权限」页给外部人员账号划外审数据时段（照 BarProjectSideReadJdbcIntegrationTests）。 */
    private void setWindow(String user, String from, String to) throws Exception {
        mockMvc.perform(put("/api/v1/access/users/" + user + "/audit-data-window").with(master())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"r459-" + UUID.randomUUID() + "\",\"data_from\":\"" + from + "\",\"data_to\":\"" + to + "\"}"))
                .andExpect(status().isOk());
    }

    private String key(String tag) {
        return "r491-" + tag + "-" + s;
    }

    /** 商户费用台账页「手工录入」的真实请求形状（后端全局蛇形键）。 */
    private ResultActions create(RequestPostProcessor who, String tag, String merchant) throws Exception {
        return mockMvc.perform(post(EXPENSE_ROOT).with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"" + key(tag) + "\",\"merchant_id\":\"" + merchant + "\",\"period\":\"" + OPEN_MONTH
                        + "\",\"expense_type\":\"labor\",\"amount_cent\":10000,\"note\":\"第491条回归人工费\"}"));
    }

    /** 商户费用台账页「红字冲销」的真实请求形状。 */
    private ResultActions reverse(RequestPostProcessor who, String tag, String entry) throws Exception {
        return mockMvc.perform(post(EXPENSE_ROOT + "/" + entry + "/reverse").with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"" + key(tag) + "\",\"note\":\"第491条回归红字冲销\"}"));
    }

    private <T> List<T> read(RequestPostProcessor who, String url, String path) throws Exception {
        String body = mockMvc.perform(get(url).with(who)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return JsonPath.read(body, path);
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
