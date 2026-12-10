package com.complex.platform.settlement;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.TemporaryGrant;
import com.complex.platform.support.StaffRequestFixture;
import com.jayway.jsonpath.JsonPath;
import jakarta.servlet.http.Cookie;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DD 段第 458 条 458-R1、458-R2（PGM:659「所有业务数据默认按项目隔离，普通岗位没有跨项目查看权；只有项目之上的获授权岗位才可以跨项目汇总。」；
 * PGM:682「外部审计/监管只能查看划定的范围与时间段」；PGM:744「前端隐藏只是辅助，后端接口必须独立校验。」；PGM:686「每一次导出……都记录……导出内容范围与筛选条件」；
 * 第十八批裁决 71；第 370 条 370-R1；第十八批裁决 102；PGM:448）：通票结算流水、月度结算单头、结算单审阅明细，以及开票清单列表、汇总与导出，按可触及的综合体收窄；
 * 综合体为空的平台单与其开票条目按出单那刻启用的综合体判（出单那刻已启用的综合体都在可触及范围内才出现），综合体为空的流水只在启用中的综合体都在可触及范围内时出现；平台管理员不限。
 * 真库＋真实接口＋真实角色授权链；夹具与下面的 UPDATE projects 随测试事务回滚（必须带 @Transactional）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class SettlementProjectScopeJdbcIntegrationTests {

    static {
        System.setProperty("java.awt.headless", "true");
    }

    private static final String[] PERMISSIONS = {"finance.settlement.view", "settlement.invoice.view", "settlement.invoice.export"};
    /** 本类独有的远期账期（结算单有项目×账期唯一索引，平台单按 __DEFAULT__ 计）。 */
    private static final String P1_MONTH = "2087-03";
    private static final String P2_MONTH = "2087-04";
    private static final String PLATFORM_MONTH = "2087-05";
    private static final String EARLY_MONTH = "2087-06";
    private static final String LATE_MONTH = "2087-07";
    private static final String INVOICE_PERIOD = "2088-07-01";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private AccessRepository access;

    private final String s = String.valueOf(System.nanoTime());
    private final String p1 = "sps_p1_" + s;
    private final String p2 = "sps_p2_" + s;
    private final String m1 = "sps_m1_" + s;
    private final String m2 = "sps_m2_" + s;
    private final String staffId = "usr_sps_staff_" + s;
    private final String adminId = "usr_sps_padm_" + s;
    private RequestPostProcessor staff;
    private RequestPostProcessor vendor;
    private RequestPostProcessor admin;
    private StaffRequestFixture staffs;

    @BeforeEach
    void setUp() {
        for (String project : List.of(p1, p2)) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','结算清单隔离综合体','active',now(),now())",
                    project);
        }
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at) "
                + "VALUES (?, '结算清单隔离商户', 'amusement', ?, 'active', now(), now())", m1, p1);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at) "
                + "VALUES (?, '结算清单隔离别项目商户', 'amusement', ?, 'active', now(), now())", m2, p2);
        staffs = new StaffRequestFixture(jdbc);
        staff = staffs.staff(staffId, "staff", p1, null, PERMISSIONS);
        vendor = staffs.staff("usr_sps_vendor_" + s, "outsourced_vendor", p1, null, PERMISSIONS);
        admin = staffs.staff(adminId, "platform_admin", "platform-company", null, PERMISSIONS);
    }

    // ---------- 458-R1 结算流水 ----------

    @Test
    void settlementTransactionsListOnlyReachableComplexForProjectStaffAndExternalAuditor() throws Exception {
        String tx1 = transaction("p1", p1, m1);
        String tx2 = transaction("p2", p2, m2);
        String txNone = transaction("none", null, m1);
        for (RequestPostProcessor who : List.of(staff, vendor)) {
            assertThat(ids(read("/api/v1/settlement/transactions?page=1&size=100", who), "$.data.items[*].id"))
                    .contains(tx1).doesNotContain(tx2, txNone);
            assertThat(total(read("/api/v1/settlement/transactions?page=1&size=100&projectId=" + p2, who))).isZero();
        }
        assertThat(ids(read("/api/v1/settlement/transactions?page=1&size=100&projectId=" + p1, admin), "$.data.items[*].id")).contains(tx1);
        assertThat(ids(read("/api/v1/settlement/transactions?page=1&size=100&projectId=" + p2, admin), "$.data.items[*].id")).contains(tx2);
    }

    // ---------- 458-R1 月度结算单头 ----------

    @Test
    void settlementBillsListOnlyReachableComplexAndPlatformBillOnlyWhenEveryActiveComplexIsReachable() throws Exception {
        String bill1 = bill(p1, P1_MONTH);
        String bill2 = bill(p2, P2_MONTH);
        String platform = bill(null, PLATFORM_MONTH);
        assertThat(ids(read(bills(P1_MONTH), staff), "$.data[*].id")).contains(bill1);
        assertThat(ids(read(bills(P2_MONTH), staff), "$.data[*].id")).isEmpty();
        assertThat(ids(read(bills(PLATFORM_MONTH), staff), "$.data[*].id")).isEmpty();
        assertThat(ids(read(bills(P1_MONTH), admin), "$.data[*].id")).contains(bill1);
        assertThat(ids(read(bills(P2_MONTH), admin), "$.data[*].id")).contains(bill2);
        assertThat(ids(read(bills(PLATFORM_MONTH), admin), "$.data[*].id")).contains(platform);

        jdbc.update("UPDATE projects SET status = 'suspended' WHERE status = 'active' AND id <> ?", p1);
        assertThat(ids(read(bills(PLATFORM_MONTH), staff), "$.data[*].id")).contains(platform);
    }

    // ---------- 458-R1 结算单审阅明细 ----------

    @Test
    void billReviewNeedsBillComplexWithinReach() throws Exception {
        String bill1 = bill(p1, P1_MONTH);
        String bill2 = bill(p2, P2_MONTH);
        mockMvc.perform(get("/api/v1/settlement/bills/" + bill2 + "/review").with(staff))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        mockMvc.perform(get("/api/v1/settlement/bills/" + bill1 + "/review").with(staff)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/settlement/bills/" + bill2 + "/review").with(admin)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/settlement/bills/sb_sps_none_" + s + "/review").with(staff))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail_code").value("SETTLEMENT_BILL_NOT_FOUND"));
    }

    // ---------- 458-R2 开票清单列表与汇总 ----------

    @Test
    void invoiceItemsAndSummaryListOnlyReachableComplex() throws Exception {
        String item1 = invoiceItem("p1", p1);
        String item2 = invoiceItem("p2", p2);
        String item0 = invoiceItem("none", null);
        String list = "/api/v1/settlement/invoice-items?periodStart=" + INVOICE_PERIOD + "&page=1&size=200";
        String summary = "/api/v1/settlement/invoice-items/summary?periodStart=" + INVOICE_PERIOD;
        assertThat(ids(read(list, staff), "$.data.items[*].id")).contains(item1).doesNotContain(item2, item0);
        assertThat(total(read(list, staff))).isEqualTo(1);
        assertThat(ids(read(summary, staff), "$.data.subjects[*].subject_entity_id")).contains(subject("p1"))
                .doesNotContain(subject("p2"), subject("none"));
        // 已超开：本类条目挂的结算单门票综合服务费两支按默认 0，应开额 0＜已开额 10000，三张单都进已超开明细
        assertThat(ids(read(summary, staff), "$.data.over_issued[*].bill_id")).contains(invoiceBill(p1))
                .doesNotContain(invoiceBill(p2), invoiceBill(null));
        assertThat(ids(read(list, admin), "$.data.items[*].id")).contains(item1, item2, item0);
        assertThat(ids(read(summary, admin), "$.data.subjects[*].subject_entity_id"))
                .contains(subject("p1"), subject("p2"), subject("none"));
        assertThat(ids(read(summary, admin), "$.data.over_issued[*].bill_id"))
                .contains(invoiceBill(p1), invoiceBill(p2), invoiceBill(null));
    }

    // ---------- 458-R2 开票清单导出 ----------

    @Test
    void invoiceExportCountsOnlyReachableItemsAndRecordsActualScope() throws Exception {
        invoiceItem("p1", p1);
        invoiceItem("p2", p2);
        invoiceItem("none", null);
        export(staffId, staff, "WBSPS");
        assertThat(exportFilter(staffId, "scope")).isEqualTo("可触及综合体");
        assertThat(jdbc.queryForList("SELECT jsonb_array_elements_text(filters->'project_ids') FROM export_files"
                + " WHERE exporter_id = ? AND export_type = 'settlement_invoice_items'", String.class, staffId)).containsExactly(p1);
        assertThat(jdbc.queryForObject("SELECT metadata->>'row_count' FROM audit_events WHERE event_name = 'settlement.invoice.exported'"
                + " AND actor_id = ?", String.class, staffId)).isEqualTo("1");

        export(adminId, admin, "WBSPA");
        assertThat(exportFilter(adminId, "scope")).isEqualTo("全平台");
    }

    // ---------- 可跨项目角色（PGM:659「被分配了可跨项目角色的员工（含经岗位得到），在所分配的权限内可以查看、处理该角色可查看项目的数据。」
    // 「勾选全部项目的可以查看全部项目（含以后新建的项目），逐个勾选的只能查看被选中的项目」） ----------

    @Test
    void crossProjectRoleSeesTickedComplexesAndInvoiceExportTakesReachOfViewCode() throws Exception {
        String tx1 = transaction("p1", p1, m1);
        String tx2 = transaction("p2", p2, m2);
        invoiceItem("p1", p1);
        invoiceItem("p2", p2);
        String allId = "usr_sps_all_" + s;
        RequestPostProcessor all = crossProjectStaff(allId, null);
        RequestPostProcessor onlyP1 = crossProjectStaff("usr_sps_onep1_" + s, p1);
        String transactions = "/api/v1/settlement/transactions?page=1&size=100&projectId=";
        assertThat(ids(read(transactions + p1, all), "$.data.items[*].id")).contains(tx1);
        assertThat(ids(read(transactions + p2, all), "$.data.items[*].id")).contains(tx2);
        assertThat(ids(read(transactions + p1, onlyP1), "$.data.items[*].id")).contains(tx1);
        assertThat(total(read(transactions + p2, onlyP1))).isZero();

        // 开票导出码按单次授予（同 ExportFileJdbcIntegrationTests）：取数范围仍按查看码经可跨项目角色可触及的综合体
        Instant now = Instant.now();
        access.createTemporaryGrant(new TemporaryGrant(UUID.randomUUID().toString(), allId, List.of("settlement.invoice.export"),
                now.minusSeconds(3600), now.plusSeconds(86_400), true, false, "active", "开票清单导出单次授权", "seed-admin", now, null, null));
        export(allId, all, "WBSPX");
        assertThat(exportFilter(allId, "scope")).isEqualTo("可触及综合体");
        assertThat(jdbc.queryForObject("SELECT metadata->>'row_count' FROM audit_events WHERE event_name = 'settlement.invoice.exported'"
                + " AND actor_id = ?", String.class, allId)).isEqualTo("2");
    }

    // ---------- 458-R3 出单那刻（第十八批裁决 102「按出单那刻判」；PGM:448「全平台合计只给平台管理员和勾选了「可以查看全部项目」的人看」） ----------

    @Test
    void platformBillsAndTheirInvoiceItemsFollowComplexesOpenAtIssuance() throws Exception {
        // 平台上只剩甲（p1，三天前建）、乙（p2，一天前建）两个启用中的综合体
        jdbc.update("UPDATE projects SET status = 'suspended' WHERE status = 'active' AND id NOT IN (?, ?)", p1, p2);
        jdbc.update("UPDATE projects SET created_at = now() - INTERVAL '3 days' WHERE id = ?", p1);
        jdbc.update("UPDATE projects SET created_at = now() - INTERVAL '1 day' WHERE id = ?", p2);
        String early = bill(null, EARLY_MONTH); // 开乙之前出的全平台单
        jdbc.update("UPDATE settlement_bills SET created_at = now() - INTERVAL '2 days' WHERE id = ?", early);
        String late = bill(null, LATE_MONTH); // 开乙之后出的全平台单
        // 两条开票条目都在开乙之后生成：按所属结算单的出单那刻判，不按条目自己的时刻
        String earlyItem = invoiceItem("early", null, early);
        String lateItem = invoiceItem("late", null, late);
        String list = "/api/v1/settlement/invoice-items?periodStart=" + INVOICE_PERIOD + "&page=1&size=200";
        String summary = "/api/v1/settlement/invoice-items/summary?periodStart=" + INVOICE_PERIOD;

        // 只能触及甲的项目员工：开乙之前出的单与其开票条目照看，开乙之后的不给
        assertThat(ids(read(bills(EARLY_MONTH), staff), "$.data[*].id")).contains(early);
        assertThat(ids(read(bills(LATE_MONTH), staff), "$.data[*].id")).isEmpty();
        mockMvc.perform(get("/api/v1/settlement/bills/" + early + "/review").with(staff)).andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/settlement/bills/" + late + "/review").with(staff))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        assertThat(ids(read(list, staff), "$.data.items[*].id")).contains(earlyItem).doesNotContain(lateItem);
        assertThat(total(read(list, staff))).isEqualTo(1);
        assertThat(ids(read(summary, staff), "$.data.subjects[*].subject_entity_id")).contains(subject("early"))
                .doesNotContain(subject("late"));
        // 已超开：两张单门票综合服务费两支按默认 0，应开额 0＜已开额 10000，都进已超开明细
        assertThat(ids(read(summary, staff), "$.data.over_issued[*].bill_id")).contains(early).doesNotContain(late);

        // 勾了「可以查看全部项目」的可跨项目角色与平台管理员：两张单与其开票条目都看得到
        for (RequestPostProcessor who : List.of(crossProjectStaff("usr_sps_all_" + s, null), admin)) {
            assertThat(ids(read(bills(EARLY_MONTH), who), "$.data[*].id")).contains(early);
            assertThat(ids(read(bills(LATE_MONTH), who), "$.data[*].id")).contains(late);
            mockMvc.perform(get("/api/v1/settlement/bills/" + late + "/review").with(who)).andExpect(status().isOk());
            assertThat(ids(read(list, who), "$.data.items[*].id")).contains(earlyItem, lateItem);
            assertThat(ids(read(summary, who), "$.data.over_issued[*].bill_id")).contains(early, late);
        }
    }

    // ---------- helpers ----------

    private String read(String url, RequestPostProcessor who) throws Exception {
        return mockMvc.perform(get(url).with(who)).andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
    }

    private static List<String> ids(String body, String path) {
        return JsonPath.read(body, path);
    }

    private static long total(String body) {
        return ((Number) JsonPath.read(body, "$.data.total")).longValue();
    }

    private static String bills(String month) {
        return "/api/v1/settlement/bills?month=" + month;
    }

    private void export(String userId, RequestPostProcessor who, String devicePrefix) throws Exception {
        String device = devicePrefix + s.substring(s.length() - 10);
        jdbc.update("INSERT INTO browser_devices (device_no, first_user_id) VALUES (?, ?)", device, userId);
        mockMvc.perform(get("/api/v1/settlement/invoice-items/export").param("periodStart", INVOICE_PERIOD).with(who)
                        .cookie(new Cookie("complex_device_no", device)))
                .andExpect(status().isOk());
    }

    /** 平台公司名下、不挂商户的账号，持可跨项目角色（两个查看码，不含导出码）：ticked 为空＝勾了「可以查看全部项目」，否则只勾该综合体。 */
    private RequestPostProcessor crossProjectStaff(String userId, String ticked) {
        RequestPostProcessor who = staffs.staff(userId, "staff", "platform-company", null, "finance.settlement.view", "settlement.invoice.view");
        if (ticked == null) {
            jdbc.update("UPDATE roles SET view_all_projects = TRUE WHERE id = ?", "role_" + userId);
        } else {
            jdbc.update("INSERT INTO role_viewable_projects (role_id, viewable_id) VALUES (?, ?)", "role_" + userId, ticked);
        }
        return who;
    }

    private String exportFilter(String userId, String key) {
        return jdbc.queryForObject("SELECT filters->>? FROM export_files WHERE exporter_id = ? AND export_type = 'settlement_invoice_items'",
                String.class, key, userId);
    }

    /** 通票核销结算流水（项目可空＝平台流水）。 */
    private String transaction(String tag, String project, String merchant) {
        String id = "st_sps_" + tag + "_" + s;
        jdbc.update("""
                INSERT INTO settlement_transactions (id, transaction_no, transaction_type, entitlement_id, entitlement_type, verified_count,
                    total_times, num_people, allocated_revenue_cent, verified_amount_cent, unverified_amount_cent, beneficiary_type, merchant_id,
                    project_id, settlement_status, entitlement_valid_to, business_at, created_at, updated_at)
                VALUES (?, ?, 'verification_settled', ?, 'ticket', 1, 1, 1, 100, 100, 0, 'merchant', ?, ?, 'draft', now(), now(), now(), now())
                """, id, id, id, merchant, project);
        return id;
    }

    /** 月度结算单（项目可空＝平台单），账期为整月。 */
    private String bill(String project, String month) {
        String id = billId(project, month);
        String start = month + "-01";
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status, created_at, updated_at)"
                + " VALUES (?, ?, CAST(? AS date), (CAST(? AS date) + INTERVAL '1 month' - INTERVAL '1 day')::date, 'confirmed', now(), now())",
                id, project, start, start);
        return id;
    }

    private String billId(String project, String month) {
        return "sb_sps_" + (project == null ? "platform_" + s : project) + "_" + month;
    }

    /** 本类开票条目所挂的结算单。 */
    private String invoiceBill(String project) {
        return billId(project, INVOICE_PERIOD.substring(0, 7));
    }

    private String subject(String tag) {
        return "be_sps_" + tag + "_" + s;
    }

    /** 本类开票期间的开票条目（待开票），各挂一张同项目同期间的结算单，开票主体本类独有。 */
    private String invoiceItem(String tag, String project) {
        return invoiceItem(tag, project, bill(project, INVOICE_PERIOD.substring(0, 7)));
    }

    /** 同上，挂指定结算单（458-R3 用早、晚两张平台单）。 */
    private String invoiceItem(String tag, String project, String billId) {
        String id = "sii_sps_" + tag + "_" + s;
        jdbc.update("""
                INSERT INTO settlement_invoice_items (id, bill_id, project_id, period_start, period_end, income_type, subject_entity_id,
                    subject_name, invoice_item_name, amount_cent, status, source_key)
                VALUES (?, ?, ?, CAST(? AS date), (CAST(? AS date) + INTERVAL '1 month' - INTERVAL '1 day')::date, 'ticket', ?, ?,
                    '综合体验服务费', 10000, 'pending', 'ticket_service_fee')
                """, id, billId, project, INVOICE_PERIOD, INVOICE_PERIOD, subject(tag),
                "结算清单隔离开票主体" + tag);
        return id;
    }
}
