package com.complex.platform.merchantexpense;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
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
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 EY 段第 785 条 785-R1、785-R2（BSM「派驻人员的成本与报酬」：「除此之外的一切费用一律由使用方酒吧承担——包括但不限于……该酒吧要求的专用服装、
 * 专属培训、专用物料，以及其他因在该酒吧工作而发生的费用」；「每一名派驻人员的所属主体、派驻酒吧、派驻起止时间，以及……由酒吧承担并拨付的各项金额，
 * 均须分别记录、可分别统计，不得只保存合并后的净额」；BSM:1693「台账只追加、更正走红字冲销，不回改历史」；PGM:659 按项目隔离）：费用台账的「其他」费用可以
 * 记到派驻登记与费用种类，冲销行带上原来的人与种类；按派驻登记逐人统计；录入时的派驻人员选项。
 *
 * <p>prod 档：全部账号走真实网页登录（WebLoginFixture）与真实授权链，蛇形键；派驻由平台侧获授权人员经真实入口登记与结束。综合体甲有酒吧甲，综合体乙有
 * 酒吧乙；张三、李四派驻甲，王五派驻乙；费用月份写死 2026-06。综合体、酒吧、员工档案与已批准的分红单为夹具直插，随测试事务回滚。</p>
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
class DispatchPersonCostProdHttpTests {

    private static final String ROOT = "/api/v1/finance/merchant-expenses";
    private static final String VIEW = "finance.merchant_expense.view";
    private static final String MANAGE = "finance.merchant_expense.manage";
    private static final String MONTH = "2026-06";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PiiCipher piiCipher;

    private final String s = String.valueOf(System.nanoTime());
    private final String projectA = "prj_dpc_a_" + s;
    private final String projectB = "prj_dpc_b_" + s;
    private final String company = "ent_dpc_" + s;
    private final String barA = "mer_dpc_a_" + s;
    private final String barB = "mer_dpc_b_" + s;
    private final String zhangUser = "usr_dpc_zhang_" + s;
    private final String liUser = "usr_dpc_li_" + s;
    private final String wangUser = "usr_dpc_wang_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor hr;
    private RequestPostProcessor finance;
    private String zhang;
    private String li;
    private String wang;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        for (Map.Entry<String, String> project : Map.of(projectA, "甲", projectB, "乙").entrySet()) {
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active',"
                    + " TIMESTAMPTZ '2026-01-01 00:00:00+08', now())", project.getKey(), "派驻费用综合体" + project.getValue() + s);
        }
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", company, "派驻人员所属公司" + s);
        bar(barA, "派驻甲酒吧", projectA);
        bar(barB, "派驻乙酒吧", projectB);
        employee(zhangUser, "张三");
        employee(liUser, "李四");
        employee(wangUser, "王五");
        web = new WebLoginFixture(mockMvc, jdbc);
        hr = web.staff("usr_dpc_hr_" + s, "platform_admin", projectA, null, "staff.profile.review");
        zhang = dispatch(zhangUser, barA, "2026-06-01");
        li = dispatch(liUser, barA, "2026-06-02");
        wang = dispatch(wangUser, barB, "2026-06-01");
        finance = web.staff("usr_dpc_fin_" + s, "platform_admin", projectA, null, VIEW, MANAGE);
    }

    /**
     * 785-R1：财务录张三专用服装 600 元、李四专属培训 1000 元，记在「其他」类、落到各自的派驻登记与费用种类；冲销张三那笔，冲销行带上原来的人与种类；
     * 与派驻人员无关的「其他」费用照旧录、两列为空。改前两个字段不落库：响应里的派驻登记断言红。
     */
    @Test
    void costIsRecordedOnTheDispatchedPersonAndReversalKeepsPersonAndKind() throws Exception {
        String uniform = id(record(finance, barA, "other", 60_000L, zhang, "uniform").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.dispatch_record_id").value(zhang))
                .andExpect(jsonPath("$.data.dispatch_cost_kind").value("uniform")));
        String training = id(record(finance, barA, "other", 100_000L, li, "training").andExpect(status().isOk()));
        String plain = id(record(finance, barA, "other", 700L, null, null).andExpect(status().isOk()));
        String reversal = id(reverse(uniform).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.dispatch_record_id").value(zhang))
                .andExpect(jsonPath("$.data.dispatch_cost_kind").value("uniform")));

        assertThat(stored(uniform)).isEqualTo("other|60000|" + zhang + "|uniform");
        assertThat(stored(training)).isEqualTo("other|100000|" + li + "|training");
        assertThat(stored(plain)).isEqualTo("other|700|-|-");
        assertThat(stored(reversal)).isEqualTo("other|-60000|" + zhang + "|uniform");
        Map<String, JsonNode> listed = new HashMap<>();
        read(finance, ROOT + "?period=" + MONTH + "&merchant_id=" + barA).path("items").forEach(row -> listed.put(row.path("id").asText(), row));
        assertThat(listed.get(training).path("dispatch_record_id").asText()).isEqualTo(li);
        assertThat(listed.get(training).path("dispatch_cost_kind").asText()).isEqualTo("training");
        assertThat(listed.get(plain).path("dispatch_record_id").isNull()).isTrue();
    }

    /**
     * 785-R1 反例：挂别店的派驻登记、类型不是「其他」、人与种类只给一个、种类不在四种之内都 400，派驻登记不存在 404，一行都不落。改前不认这两个字段、
     * 一律 200 录成普通费用：状态断言红。
     */
    @Test
    void mismatchedDispatchFieldsAreRejected() throws Exception {
        rejected(record(finance, barA, "other", 60_000L, wang, "uniform"), "该派驻人员不在这家店");
        rejected(record(finance, barA, "labor", 60_000L, zhang, "uniform"), "派驻人员的非报酬费用记在其他类");
        rejected(record(finance, barA, "other", 60_000L, zhang, null), "选了派驻人员就要选费用种类");
        rejected(record(finance, barA, "other", 60_000L, null, "uniform"), "选了费用种类就要选派驻人员");
        record(finance, barA, "other", 60_000L, zhang, "service_fee").andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        record(finance, barA, "other", 60_000L, "dsp_none_" + s, "uniform").andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail_code").value("STAFF_DISPATCH_NOT_FOUND"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM merchant_expense_entries WHERE merchant_id = ?", Integer.class, barA)).isZero();
    }

    /** 785-R1：酒吧自己的账号可以给本店派驻人员录，录别店 403（沿用第 491 条的写范围）。改前派驻登记不落库：断言红。 */
    @Test
    void merchantAccountRecordsOnlyForItsOwnStore() throws Exception {
        RequestPostProcessor store = web.staff("usr_dpc_store_" + s, "staff", projectA, barA, VIEW, MANAGE);
        record(store, barA, "other", 30_000L, zhang, "supplies").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.dispatch_record_id").value(zhang));
        record(store, barB, "other", 30_000L, wang, "supplies").andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
    }

    /** 785-R1：派驻结束以后账单才到，照样能补录（不卡派驻起止与是否结束）。改前派驻登记不落库：断言红。 */
    @Test
    void costCanBeRecordedAfterTheDispatchEnded() throws Exception {
        end(zhang, "2026-06-20");
        record(finance, barA, "other", 88_000L, zhang, "training").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.dispatch_record_id").value(zhang));
    }

    /** 785-R1（BSM:1788 关账后已核算月份的费用不能再改）：分红单已批准的月份，给派驻人员录费用与冲销都 409。 */
    @Test
    void closedMonthRejectsRecordingAndReversal() throws Exception {
        String uniform = id(record(finance, barA, "other", 60_000L, zhang, "uniform").andExpect(status().isOk()));
        String plan = "divp_dpc_" + s;
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, period_type, revenue_domains, payout_pay_slot, status,"
                + " effective_from) VALUES (?, ?, 'usr_dpc_principal', 'monthly', 'bar', 1, 'active', DATE '2026-01-01')", plan, barA);
        jdbc.update("INSERT INTO dividend_statements (id, merchant_id, plan_id, kind, period_label, period_start, period_end,"
                + " principal_user_id, platform_share_bps, tax_rate_bps, revenue_domains, include_inventory_cost, expense_types,"
                + " revenue_cent, cost_cent, expense_cent, net_profit_cent, distributable_cent, platform_share_cent, principal_gross_cent,"
                + " tax_cent, principal_net_cent, status) VALUES (?, ?, ?, 'official', ?, DATE '2026-06-01', DATE '2026-06-30',"
                + " 'usr_dpc_principal', 8000, 2000, 'bar', TRUE, 'other', 0, 0, 0, 0, 0, 0, 0, 0, 0, 'approved')",
                "divs_dpc_" + s, barA, plan, MONTH);
        record(finance, barA, "other", 100_000L, zhang, "training").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("DIVIDEND_PERIOD_LOCKED"));
        reverse(uniform).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("DIVIDEND_PERIOD_LOCKED"));
    }

    /**
     * 785-R2：甲酒吧张三服装 600 元、李四培训 1000 元各成一行，写「姓名（账号）」、所属主体、派驻酒吧与起止；两行合计等于该店「其他」类汇总；冲销张三那笔
     * 后他那一行还在、合计为 0；别的月份没有行，不填月份取全部。改前没有逐人统计接口：状态断言红。
     */
    @Test
    void costsAreTotalledPerDispatchedPerson() throws Exception {
        String uniform = id(record(finance, barA, "other", 60_000L, zhang, "uniform").andExpect(status().isOk()));
        record(finance, barA, "other", 100_000L, li, "training").andExpect(status().isOk());
        end(li, "2026-06-25");

        List<JsonNode> rows = costs(finance, "?period=" + MONTH + "&merchant_id=" + barA);
        assertThat(rows).extracting(DispatchPersonCostProdHttpTests::line).containsExactly(
                zhang + "|张三（" + zhangUser + "）|2026-06-01|null|60000|0|0|0|60000",
                li + "|李四（" + liUser + "）|2026-06-02|2026-06-25|0|100000|0|0|100000");
        assertThat(rows).allSatisfy(row -> {
            assertThat(row.path("company_id").asText()).isEqualTo(company);
            assertThat(row.path("company_name").asText()).isEqualTo("派驻人员所属公司" + s);
            assertThat(row.path("merchant_id").asText()).isEqualTo(barA);
            assertThat(row.path("merchant_name").asText()).isEqualTo("派驻甲酒吧" + s);
            assertThat(row.path("cost_source").asText()).isEqualTo("merchant_expense");
            assertThat(row.path("unpriced_count").asInt()).isZero();
        });
        assertThat(rows.get(0).path("user_id").asText()).isEqualTo(zhangUser);
        assertThat(read(finance, ROOT + "/summary?period=" + MONTH + "&merchant_id=" + barA)).singleElement().satisfies(row -> {
            assertThat(row.path("expense_type").asText()).isEqualTo("other");
            assertThat(row.path("total_cent").asLong()).isEqualTo(160_000L);
        });

        reverse(uniform).andExpect(status().isOk());
        assertThat(costs(finance, "?period=" + MONTH + "&merchant_id=" + barA)).extracting(DispatchPersonCostProdHttpTests::line).containsExactly(
                zhang + "|张三（" + zhangUser + "）|2026-06-01|null|0|0|0|0|0",
                li + "|李四（" + liUser + "）|2026-06-02|2026-06-25|0|100000|0|0|100000");
        assertThat(costs(finance, "?period=2026-05&merchant_id=" + barA)).isEmpty();
        assertThat(costs(finance, "?merchant_id=" + barA)).hasSize(2);
        mockMvc.perform(get(ROOT + "/dispatch-costs?period=202606").with(finance)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
    }

    /** 785-R2：同一人先后派驻两家酒吧，按派驻登记各成一行、不合并；同一登记的四种费用分列。改前没有该接口：状态断言红。 */
    @Test
    void samePersonDispatchedToTwoStoresStaysOnTwoRows() throws Exception {
        end(zhang, "2026-06-15");
        String zhangAtB = dispatch(zhangUser, barB, "2026-06-16");
        record(finance, barA, "other", 60_000L, zhang, "uniform").andExpect(status().isOk());
        record(finance, barB, "other", 5_000L, zhangAtB, "supplies").andExpect(status().isOk());
        record(finance, barB, "other", 800L, zhangAtB, "other").andExpect(status().isOk());

        String person = "|张三（" + zhangUser + "）|";
        assertThat(costs(finance, "?period=" + MONTH)).filteredOn(row -> zhangUser.equals(row.path("user_id").asText()))
                .extracting(DispatchPersonCostProdHttpTests::line).containsExactlyInAnyOrder(
                        zhang + person + "2026-06-01|2026-06-15|60000|0|0|0|60000",
                        zhangAtB + person + "2026-06-16|null|0|0|5000|800|5800");
    }

    /**
     * 785-R2（PGM:659 按项目隔离；PGM:682 外审只看划定的范围与时间段）：酒吧账号只见本店；不挂商户的综合体甲财务只见甲；最高权限两家都见；没有查看权限
     * 403；划了时段的外部人员账号只见整月落在时段内的。改前没有该接口：状态断言红。
     */
    @Test
    void costsAreLimitedToTheReachOfTheReader() throws Exception {
        record(finance, barA, "other", 60_000L, zhang, "uniform").andExpect(status().isOk());
        record(finance, barA, "2026-05", "other", 1_000L, li, "uniform").andExpect(status().isOk());
        record(finance, barB, "other", 5_000L, wang, "supplies").andExpect(status().isOk());

        RequestPostProcessor store = web.staff("usr_dpc_store_" + s, "staff", projectA, barA, VIEW);
        assertThat(persons(store, "?period=" + MONTH + "&merchant_id=" + barB)).containsExactly(zhang);
        RequestPostProcessor local = web.staff("usr_dpc_local_" + s, "staff", projectA, null, VIEW);
        assertThat(persons(local, "")).containsExactlyInAnyOrder(zhang, li);
        assertThat(persons(local, "?merchant_id=" + barB)).isEmpty();
        assertThat(persons(web.master(), "?period=" + MONTH)).contains(zhang, wang);

        String auditorId = "usr_dpc_audit_" + s;
        RequestPostProcessor auditor = web.staff(auditorId, "outsourced_vendor", projectA, null, VIEW);
        jdbc.update("INSERT INTO audit_data_windows (user_id, data_from, data_to) VALUES (?, DATE '2026-06-01', DATE '2026-06-30')", auditorId);
        assertThat(persons(auditor, "")).containsExactly(zhang);

        RequestPostProcessor stranger = web.staff("usr_dpc_none_" + s, "staff", projectA, null, "finance.ar_ap.view");
        mockMvc.perform(get(ROOT + "/dispatch-costs").with(stranger)).andExpect(status().isForbidden());
    }

    /**
     * 785-R2 录入时的派驻人员选项：该店全部派驻登记（含已结束的，起始日新的在前），别店的不在；只持查看权限、外部人员账号、酒吧账号选别店都 403。
     * 改前没有该接口：状态断言红。
     */
    @Test
    void optionsListTheStoresDispatchedStaffIncludingEnded() throws Exception {
        end(zhang, "2026-06-20");
        List<JsonNode> options = rows(read(finance, options(barA)));
        assertThat(options).extracting(row -> row.path("dispatch_record_id").asText()).containsExactly(li, zhang);
        JsonNode ended = options.get(1);
        assertThat(ended.path("staff_label").asText()).isEqualTo("张三（" + zhangUser + "）");
        assertThat(ended.path("company_name").asText()).isEqualTo("派驻人员所属公司" + s);
        assertThat(ended.path("end_date").asText()).isEqualTo("2026-06-20");
        assertThat(ended.path("status").asText()).isEqualTo("ended");

        RequestPostProcessor store = web.staff("usr_dpc_store_" + s, "staff", projectA, barA, MANAGE);
        assertThat(rows(read(store, options(barA)))).hasSize(2);
        mockMvc.perform(get(options(barB)).with(store)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_MERCHANT_FORBIDDEN"));
        RequestPostProcessor viewer = web.staff("usr_dpc_view_" + s, "staff", projectA, null, VIEW);
        mockMvc.perform(get(options(barA)).with(viewer)).andExpect(status().isForbidden());
        RequestPostProcessor vendor = web.staff("usr_dpc_vendor_" + s, "outsourced_vendor", projectA, null, VIEW, MANAGE);
        mockMvc.perform(get(options(barA)).with(vendor)).andExpect(status().isForbidden());
    }

    // ---- 夹具 ----

    private void bar(String id, String name, String project) {
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', ?, 'active', TIMESTAMPTZ '2026-01-01 00:00:00+08', now())", id, name + s, project);
    }

    private void employee(String user, String name) {
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'staff', ?, NULL, 'active', now())", user, user, projectA);
        jdbc.update("INSERT INTO staff_profiles (id, project_id, user_id, name, company_id, registration_status, status, employment_status,"
                + " created_at, updated_at) VALUES (?, ?, ?, ?, ?, 'approved', 'active', 'employed', now(), now())",
                "prof_" + user, projectA, user, piiCipher.encrypt(name), company);
    }

    private String dispatch(String user, String merchant, String start) throws Exception {
        return id(send(hr, "/api/v1/staff/dispatches", Map.of("user_id", user, "merchant_id", merchant, "start_date", start,
                "note", "派驻到店")).andExpect(status().isOk()));
    }

    private void end(String dispatchId, String date) throws Exception {
        send(hr, "/api/v1/staff/dispatches/" + dispatchId + "/end", Map.of("end_date", date, "reason", "派驻期满")).andExpect(status().isOk());
    }

    private ResultActions record(RequestPostProcessor actor, String merchant, String type, long cent, String dispatchId, String kind) throws Exception {
        return record(actor, merchant, MONTH, type, cent, dispatchId, kind);
    }

    private ResultActions record(RequestPostProcessor actor, String merchant, String month, String type, long cent, String dispatchId, String kind)
            throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("merchant_id", merchant, "period", month, "expense_type", type, "amount_cent", cent,
                "note", "派驻人员费用"));
        if (dispatchId != null) {
            body.put("dispatch_record_id", dispatchId);
        }
        if (kind != null) {
            body.put("dispatch_cost_kind", kind);
        }
        return send(actor, ROOT, body);
    }

    private ResultActions reverse(String entryId) throws Exception {
        return send(finance, ROOT + "/" + entryId + "/reverse", Map.of("note", "录错了，冲销重录"));
    }

    private ResultActions send(RequestPostProcessor actor, String url, Map<String, ?> body) throws Exception {
        Map<String, Object> request = new HashMap<>(body);
        request.put("idempotency_key", "dpc-" + (++seq) + "-" + s);
        MockHttpServletRequestBuilder call = post(url).with(actor).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(request));
        return mockMvc.perform(call);
    }

    private static void rejected(ResultActions result, String message) throws Exception {
        result.andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.message").value(message));
    }

    private static String options(String merchant) {
        return ROOT + "/dispatch-options?merchant_id=" + merchant;
    }

    private List<JsonNode> costs(RequestPostProcessor actor, String query) throws Exception {
        return rows(read(actor, ROOT + "/dispatch-costs" + query));
    }

    private List<String> persons(RequestPostProcessor actor, String query) throws Exception {
        return costs(actor, query).stream().map(row -> row.path("dispatch_record_id").asText()).toList();
    }

    private JsonNode read(RequestPostProcessor actor, String url) throws Exception {
        return data(mockMvc.perform(get(url).with(actor)).andExpect(status().isOk()));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsByteArray()).path("data");
    }

    private String id(ResultActions result) throws Exception {
        return data(result).path("id").asText();
    }

    private static List<JsonNode> rows(JsonNode array) {
        List<JsonNode> rows = new ArrayList<>();
        array.forEach(rows::add);
        return rows;
    }

    /** 派驻登记|员工|起|止|专用服装|专属培训|专用物料|其他|合计。 */
    private static String line(JsonNode row) {
        return String.join("|", row.path("dispatch_record_id").asText(), row.path("staff_label").asText(), row.path("start_date").asText(),
                row.path("end_date").asText(), row.path("uniform_cent").asText(), row.path("training_cent").asText(),
                row.path("supplies_cent").asText(), row.path("other_cent").asText(), row.path("total_cent").asText());
    }

    private String stored(String entryId) {
        return jdbc.queryForObject("SELECT concat_ws('|', expense_type, amount_cent, COALESCE(dispatch_record_id, '-'),"
                + " COALESCE(dispatch_cost_kind, '-')) FROM merchant_expense_entries WHERE id = ?", String.class, entryId);
    }
}
