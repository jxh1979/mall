package com.complex.platform.bar;

// 文件版本：V0.06

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.common.LocalZone;
import com.complex.platform.support.AdmissionReviewFixture;
import com.complex.platform.support.WebLoginFixture;
import com.complex.platform.voucher.VoucherDefinitionRecord;
import com.complex.platform.voucher.VoucherInstanceRecord;
import com.complex.platform.voucher.VoucherRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第十八批 EI 段第 741 条订台定金用例共用底座：prod 档、店员真实网页登录、蛇形键真实请求；造一家酒吧，凭已付 200 元微信定金的订台开包厢，
 * 走开账单、收款、挂单、转坏账、并台并单与关台的真实接口。不开测试事务，造数留库、用完停用综合体，编号带纳秒后缀。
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
abstract class BarDepositProdHttpSupport {

    /** 台位最低消费 680 元；干红每瓶 100 元，7 瓶即达标。 */
    static final long MIN = 68_000L;
    static final long DEPOSIT = 20_000L;

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired MockMvc mockMvc;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper json;
    @Autowired VoucherRepository vouchers;

    final String s = Long.toString(System.nanoTime());
    final String project = "dep_prj_" + s;
    final String company = "dep_be_" + s;
    final String bar = "dep_bar_" + s;
    final String space = "dep_space_" + s;
    final String wine = "dep_wine_" + s;
    final String clerkId = "usr_dep_clerk_" + s;
    /** 事故免单的三位审批人（第 745 条），见 {@link #waiverApprovers}。 */
    static final String[] REVIEW_CODES = {"governance.supervisor_review.view", "governance.supervisor_review.approve"};
    final String storeManager = "usr_dep_store_" + s;
    final String nightManager = "usr_dep_night_" + s;
    final String platformHead = "usr_dep_head_" + s;
    final AtomicInteger seq = new AtomicInteger();
    WebLoginFixture web;
    RequestPostProcessor clerk;

    @BeforeEach
    void seedBar() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                project, "定金综合体" + s);
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,?,'management_company','active',now(),now())",
                company, "定金经营主体" + s);
        jdbc.update("INSERT INTO business_entity_projects(business_entity_id,project_id) VALUES(?,?)", company, project);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,contract_entity_id,settlement_entity_id,project_id,status,created_at,updated_at)"
                + " VALUES(?,?,'bar',?,?,?,?,'active',now(),now())", bar, "定金酒吧" + s, company, company, company, project);
        jdbc.update("INSERT INTO spaces(id,project_id,merchant_id,space_name,space_type,area_square_meter,status,created_at,updated_at)"
                + " VALUES(?,?,?,'包厢区','unit',20,'active',now(),now())", space, project, bar);
        // 包厢开账单要有该营业日已批准的收费规则（服务费率取 0，账单金额即消费额）。
        jdbc.update("""
                INSERT INTO bar_payroll_rules(id, rule_kind, project_id, merchant_id, effective_from, version, rule_json, reason, status,
                    platform_company_id, created_by)
                VALUES (?, 'charge', ?, NULL, ?, 'V0.01', ?::jsonb, '服务费 0', 'approved', ?, 'usr_dep')
                """, "bpr_dep_" + s, project, java.sql.Date.valueOf(LocalDate.of(2020, 1, 1)),
                json.writeValueAsString(new BarPayrollRequests.RuleValues(0, 0, 2000, null, null, null, List.of())), company);
        jdbc.update("INSERT INTO bar_products (id, bar_id, merchant_id, product_name, product_type, price_cent, currency, stock_location_id,"
                + " stock_deduction_required, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, '干红', 'beverage', 10000, 'CNY', 'default', FALSE, 'active', now(), now())", wine, bar, bar);
        web = new WebLoginFixture(mockMvc, jdbc);
        clerk = new AdmissionReviewFixture(jdbc).webApplicant(web, clerkId, "usr_dep_mgr_" + s, project, bar,
                "bar.table_session.create", "bar.table_session.transfer", "bar.table_session.merge", "bar.table_session.split",
                "bar.table.open_close", "bar.order.create", "finance.payment.register", "bar.order_item.void", "bar.bill.adjust",
                "bar.bill.split_merge", "bar.bill.hang", "bar.bill.hang_cancel", "bar.reservation.cancel");
    }

    /** 留库的综合体不停用，会被别的用例跑的定时任务扫到。 */
    @AfterEach
    void suspendProject() {
        jdbc.update("UPDATE projects SET status = 'suspended' WHERE id = ?", project);
    }

    // ---------- 造数 ----------

    String table(long minCent) {
        String id = "dep_tbl_" + s + "_" + seq.incrementAndGet();
        jdbc.update("INSERT INTO bar_tables(id,bar_id,merchant_id,table_code,table_name,table_type,capacity,allowed_pass_free_guest_count,"
                + "min_consumption_cent,currency,status,created_at,updated_at,space_id) VALUES(?,?,?,?,'包厢','vip',4,4,?,'CNY','active',now(),now(),?)",
                id, bar, bar, "D" + id, minCent, space);
        return id;
    }

    /** 客人自助订台：200 元微信定金已付、占着台位。 */
    String reservation(String table) {
        String id = "dep_res_" + s + "_" + seq.incrementAndGet();
        jdbc.update("INSERT INTO bar_reservations(id,bar_id,merchant_id,table_id,reserved_at,guest_count,deposit_amount_cent,deposit_status,deposit_channel,"
                + "deposit_paid_at,order_source,status,created_at,updated_at,latest_arrival_at,hold_status)"
                + " VALUES(?,?,?,?,now() + interval '1 hour',2,?,'paid','wechat',now(),'miniapp','reserved',now(),now(),now() + interval '2 hours','held')",
                id, bar, bar, table, DEPOSIT);
        return id;
    }

    /** 凭订台开的一台；order 为开台首单（没带首单为空）。 */
    record Seat(String table, String reservation, String session, String order) {
    }

    Seat seat(long minCent, int... bottles) throws Exception {
        String table = table(minCent);
        String reservation = reservation(table);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", key("open"));
        body.put("bar_id", bar);
        body.put("table_id", table);
        body.put("reservation_id", reservation);
        body.put("guest_count", 2);
        List<Map<String, Object>> items = items(bottles);
        if (!items.isEmpty()) {
            body.put("items", items);
        }
        JsonNode opened = ok(send(clerk, "/api/v1/bar/table-sessions", body));
        return new Seat(table, reservation, opened.path("id").asText(), opened.path("first_order_id").asText(null));
    }

    /** 干红，每个数字一行；0 瓶不成行。 */
    List<Map<String, Object>> items(int... bottles) {
        return java.util.Arrays.stream(bottles).filter(n -> n > 0).mapToObj(n -> Map.<String, Object>of("product_id", wine, "quantity", n)).toList();
    }

    /** 这个综合体不配收费规则，包厢按出厂 10% 收服务费。 */
    void chargeTenPercent() {
        jdbc.update("DELETE FROM bar_payroll_rules WHERE project_id = ?", project);
    }

    /** 服务费全部分给当班的这名店员，不扣留。 */
    void shareAll() throws Exception {
        jdbc.update("INSERT INTO bar_payroll_rules(id,rule_kind,project_id,merchant_id,effective_from,version,rule_json,reason,status,platform_company_id,created_by)"
                + " VALUES(?,'allocation',?,?,'2020-01-01','V0.01',?::jsonb,'当班的都分','approved',?,'usr_dep')", "bpr_share_" + s, project, bar,
                json.writeValueAsString(new BarPayrollRequests.RuleValues(null, null, null, 0, 0, 5_000,
                        List.of(new BarPayrollRequests.Participant(clerkId, 1, "actual_shift_fraction", company)))), company);
        onDuty();
    }

    /** 本酒吧发的一张满减券。 */
    String voucher(long faceCent) {
        Instant now = Instant.now();
        String id = s + "_" + seq.incrementAndGet();
        vouchers.insertDefinition(new VoucherDefinitionRecord("vdef_dep_" + id, "满减券" + id, "merchant_discount", "in_store_staff", "none", bar,
                faceCent, null, null, null, null, 30, null, "active", true, now, now));
        vouchers.insertInstance(new VoucherInstanceRecord("vi_dep_" + id, "vdef_dep_" + id, "cus_dep_" + s, "VCDEP" + id, "marketing_grant", "vgrant_dep_" + id,
                "issued", now, now.plusSeconds(86_400L), null, null, null, false, now, now));
        return "vi_dep_" + id;
    }

    /** 由一名销售现场带来的一桌客人，提成 15%。 */
    Seat sold(int... bottles) throws Exception {
        grant("bar.table_commission.calculate");
        String sales = "usr_dep_sales_" + s;
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'staff', ?, ?, 'active', now())", sales, sales, project, bar);
        jdbc.update("INSERT INTO staff_profiles(id,project_id,merchant_id,user_id,name,company_id,registration_status,status,employment_status,"
                + "is_sales_position,created_at,updated_at) VALUES(?,?,?,?,?,?,'approved','active','employed',true,now(),now())",
                "pro_sales_" + s, project, bar, sales, "销售员工" + s, company);
        jdbc.update("INSERT INTO bar_commission_rate_configs(id,project_id,merchant_id,role_type,rate_bp,effective_from,status,is_draft)"
                + " VALUES(?,?,?,'sales',1500,DATE '2020-01-01','active',false)", "dep_rate_" + s, project, bar);
        String table = table(0);
        JsonNode opened = ok(send(clerk, "/api/v1/bar/table-sessions", Map.of("idempotency_key", key("open"), "bar_id", bar, "table_id", table,
                "guest_count", 2, "items", items(bottles), "sales_staff_id", sales, "customer_phone", "13600000000")));
        return new Seat(table, null, opened.path("id").asText(), opened.path("first_order_id").asText());
    }

    // ---------- 收银 ----------

    String order(String table, int bottles) throws Exception {
        return ok(send(clerk, "/api/v1/bar/orders", Map.of("idempotency_key", key("order"), "bar_id", bar, "table_id", table,
                "items", List.of(Map.of("product_id", wine, "quantity", bottles))))).path("id").asText();
    }

    String bill(String order) throws Exception {
        return ok(send(clerk, "/api/v1/bar/orders/" + order + "/bill", Map.of("idempotency_key", key("bill")))).path("id").asText();
    }

    void settle(String bill, long amountCent) throws Exception {
        ok(requestSettle(bill, amountCent));
    }

    MockHttpServletResponse requestSettle(String bill, long amountCent) throws Exception {
        String key = key("settle");
        return send(clerk, "/api/v1/bar/bills/" + bill + "/settle", Map.of("idempotency_key", key, "payment_id", key,
                "settlement_amount_cent", amountCent, "payment_channel", "cash"));
    }

    /** 带一张券结账，另付 amountCent 现金。 */
    MockHttpServletResponse settleWith(String bill, String voucher, long amountCent) throws Exception {
        String key = key("settle");
        return send(clerk, "/api/v1/bar/bills/" + bill + "/settle", Map.of("idempotency_key", key, "payment_id", key,
                "settlement_amount_cent", amountCent, "payment_channel", "cash", "voucher_instance_id", voucher));
    }

    /** 本店店长：能当场打折（第 1122 条）。 */
    RequestPostProcessor manager() throws Exception {
        return web.staff(storeManager, "staff", project, bar, "bar.bill.hang_escalation");
    }

    /** 整单现场打折，付的比例按万分比：九折 9000，撤销 10000。 */
    MockHttpServletResponse discount(RequestPostProcessor who, String bill, int payableRatioBps) throws Exception {
        return send(who, adjustments(bill), discountBody(payableRatioBps));
    }

    Map<String, Object> discountBody(int payableRatioBps) {
        return Map.of("idempotency_key", key("discount"), "adjustment_type", "on_site_discount", "payable_ratio_bps", payableRatioBps,
                "reason_category", "招待", "reason", "老客人生日");
    }

    static String adjustments(String bill) {
        return "/api/v1/bar/bills/" + bill + "/adjustments";
    }

    /** 补足低消差额，返回补足记录。 */
    JsonNode topUp(String bill, long amountCent) throws Exception {
        return ok(requestTopUp(bill, amountCent, key("top-up")));
    }

    MockHttpServletResponse requestTopUp(String bill, long amountCent, String key) throws Exception {
        return send(clerk, "/api/v1/bar/bills/" + bill + "/adjustments", Map.of("idempotency_key", key, "adjustment_type", "min_spend_top_up",
                "amount_cent", amountCent, "reason", "结账补足低消差额"));
    }

    /** 把这笔定金改成现金付的。 */
    void paidInCash(String reservation) {
        jdbc.update("UPDATE bar_reservations SET deposit_channel = 'cash' WHERE id = ?", reservation);
    }

    /** 收银台退现金定金：当班收银开班、登记，另一名收银确认；再确认一次与再登记一次都被拒。 */
    void refundAtTheCounter(String reservation) throws Exception {
        jdbc.update("INSERT INTO contracts(id,merchant_id,contract_subject_id,settlement_subject_id,effective_date,expiry_date,lifecycle_status,"
                + "allowed_business_scope,created_at,updated_at) VALUES(?,?,?,?,current_date-1,current_date+365,'effective','[\"bar\"]'::jsonb,now(),now())",
                "dep_ctb_" + s, bar, bar, bar);
        String cashierId = "usr_dep_cash_" + s;
        RequestPostProcessor cashier = web.staff(cashierId, "staff", project, bar, "bar.shift.manage");
        RequestPostProcessor colleague = web.staff("usr_dep_cash2_" + s, "staff", project, bar, "bar.shift.manage");
        ok(send(cashier, "/api/v1/bar/shifts/open", Map.of("idempotency_key", key("shift"), "bar_id", bar,
                "cashier_user_id", cashierId, "opening_cash_cent", 50_000)));
        String path = "/api/v1/bar/reservations/" + reservation + "/deposit-cash-refund";
        ok(send(cashier, path, Map.of("idempotency_key", key("cash-register"))));
        assertThat(ok(send(colleague, path + "/confirm", Map.of("idempotency_key", key("cash-confirm")))).path("amount_cent").asLong())
                .isEqualTo(DEPOSIT);
        rejected(send(colleague, path + "/confirm", Map.of("idempotency_key", key("cash-confirm"))), 409, "BAR_DEPOSIT_CASH_REFUND_UNAVAILABLE");
        rejected(send(cashier, path, Map.of("idempotency_key", key("cash-register"))), 409, "BAR_DEPOSIT_CASH_REFUND_UNAVAILABLE");
    }

    void suspend(String order) throws Exception {
        ok(send(clerk, "/api/v1/bar/orders/" + order + "/suspend", Map.of("idempotency_key", key("hang"), "reason", "客人称明天来付")));
    }

    void badDebt(RequestPostProcessor who, String order) throws Exception {
        ok(send(who, "/api/v1/bar/orders/" + order + "/suspension/bad-debt",
                Map.of("idempotency_key", key("bad-debt"), "reason", "客人失联，确认无法收回")));
    }

    void mergeBills(String primary, String secondary) throws Exception {
        ok(send(clerk, "/api/v1/bar/bills/" + primary + "/merge",
                Map.of("idempotency_key", key("bill-merge"), "merged_bill_id", secondary, "reason", "客人要求合并结账")));
    }

    String split(String bill, long amountCent) throws Exception {
        return split(bill, amountCent, key("split"));
    }

    String split(String bill, long amountCent, String key) throws Exception {
        return ok(send(clerk, "/api/v1/bar/bills/" + bill + "/split", Map.of("idempotency_key", key, "split_amount_cent", amountCent,
                "reason", "客人分开付款"))).path("generated_bill_id").asText();
    }

    /** 事故免单：把这张账单没付的全部免掉，三方批准后原样再提交。 */
    void waive(String bill) throws Exception {
        waiverApprovers();
        reviewed("/api/v1/bar/bills/" + bill + "/adjustments", "bar.bill_accident_waiver", waiver(jdbc.queryForObject(
                "SELECT payable_amount_cent - paid_amount_cent FROM bar_bills WHERE id = ?", Long.class, bill)));
    }

    Map<String, Object> waiver(long amountCent) {
        return Map.of("idempotency_key", key("waive"), "adjustment_type", "waiver", "circumstance", "guest_injury", "amount_cent", amountCent,
                "reason", "客人在包厢里滑倒受伤", "evidence_attachment_ids", List.of("att_" + s));
    }

    /** 本店店长、此刻在班的夜班值班经理、本店所属娱乐平台公司负责人，按审批顺序返回各自的登录。 */
    List<RequestPostProcessor> waiverApprovers() throws Exception {
        jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status, updated_by, updated_at)"
                + " VALUES (?, ?, 'all_pass_ticket', ?, 'entity', 'active', 'usr_dep', now()) ON CONFLICT DO NOTHING", "rsa_dep_" + s, project, company);
        RequestPostProcessor store = web.staff(storeManager, "staff", project, bar, "bar.bill.hang_escalation", REVIEW_CODES[0], REVIEW_CODES[1]);
        RequestPostProcessor night = web.staff(nightManager, "staff", project, null, REVIEW_CODES);
        jdbc.update("INSERT INTO staff_shift_schedules(id,user_id,work_date,start_at,end_at,project_id,night_duty_project_id)"
                + " VALUES(?,?,current_date,now() - interval '2 hours',now() + interval '4 hours',?,?) ON CONFLICT DO NOTHING",
                "sft_dep_night_" + s, nightManager, project, project);
        RequestPostProcessor head = web.staff(platformHead, "staff", project, null, "customer.blacklist.approve", REVIEW_CODES[0], REVIEW_CODES[1]);
        employ(platformHead, company);
        return List.of(store, night, head);
    }

    /** 不挂商户的人员，员工档案在 employer 这家公司。 */
    void employ(String user, String employer) {
        jdbc.update("INSERT INTO staff_profiles (id, project_id, merchant_id, user_id, name, company_id, registration_status, status, employment_status,"
                + " created_at, updated_at) VALUES (?, ?, NULL, ?, ?, ?, 'approved', 'active', 'employed', now(), now()) ON CONFLICT DO NOTHING",
                "pro_" + user, project, user, "平台人员" + seq.incrementAndGet() + s, employer);
    }

    void mergeTables(Seat primary, Seat merged) throws Exception {
        ok(send(clerk, "/api/v1/bar/table-sessions/" + primary.session() + "/merge", Map.of("idempotency_key", key("table-merge"),
                "merged_session_id", merged.session(), "reason", "两桌拼在一起", "primary_session_version", version(primary.session()),
                "merged_session_version", version(merged.session()))));
    }

    /** 店员本人在岗、包厢区此刻有班次。 */
    void onDuty() {
        jdbc.update("INSERT INTO staff_profiles(id,project_id,merchant_id,user_id,name,company_id,registration_status,status,employment_status,"
                + "is_sales_position,created_at,updated_at) VALUES(?,?,?,?,?,?,'approved','active','employed',false,now(),now()) ON CONFLICT DO NOTHING",
                "pro_dep_" + s, project, bar, clerkId, "当班服务员" + s, company);
        jdbc.update("INSERT INTO staff_shift_schedules(id,user_id,work_date,start_at,end_at,point_space_ids,created_by,project_id)"
                + " VALUES(?,?,current_date,now() - interval '2 hours',now() + interval '4 hours',jsonb_build_array(?::text),?,?) ON CONFLICT DO NOTHING",
                "sft_dep_" + s, clerkId, space, clerkId, project);
    }

    /** 把本店的服务收入挪到前月（当月没结束不能月结），办一次报酬月结，返回这次每张账单的结果。 */
    JsonNode monthlyServicePay() throws Exception {
        LocalDate month = LocalDate.now(LocalZone.ID).withDayOfMonth(1).minusMonths(2);
        jdbc.update("UPDATE bar_payroll_bill_components SET business_date = ? WHERE merchant_id = ?", month, bar);
        RequestPostProcessor payroll = web.staff("usr_dep_pay_" + s, "staff", project, bar, "bar.payroll.manage");
        return ok(send(payroll, "/api/v1/bar/payroll-runs/close", Map.of("idempotency_key", key("month"), "project_id", project, "merchant_id", bar,
                "month", month.toString().substring(0, 7))));
    }

    /** 办一次月结：都没有待处理来源，返回每张原账单应发的服务费。 */
    Map<String, Long> paidOut() throws Exception {
        Map<String, Long> paid = new TreeMap<>();
        for (JsonNode run : monthlyServicePay()) {
            assertThat(run.path("unresolved_sources")).as(run.toString()).isEmpty();
            String bill = jdbc.queryForObject("SELECT source_snapshot->>'source_bill_id' FROM bar_payroll_runs WHERE id = ?", String.class, run.path("id").asText());
            paid.put(bill, run.path("payable_service_fee_cent").asLong());
        }
        return paid;
    }

    /** 后台「转台」：接手服务员为本酒吧在岗、目标台位点位此刻有班次的员工。 */
    void transfer(String session, String target) throws Exception {
        onDuty();
        ok(send(clerk, "/api/v1/bar/table-sessions/" + session + "/transfer", Map.of("idempotency_key", key("transfer"),
                "target_table_id", target, "target_service_staff_id", clerkId, "reason", "客人换大台", "session_version", version(session))));
    }

    MockHttpServletResponse close(String session) throws Exception {
        return send(clerk, "/api/v1/bar/table-sessions/" + session + "/service-close",
                Map.of("idempotency_key", key("close"), "session_version", version(session), "reason", "客人离开"));
    }

    MockHttpServletResponse cancel(String reservation) throws Exception {
        return send(clerk, "/api/v1/bar/reservations/" + reservation + "/cancel",
                Map.of("idempotency_key", key("cancel"), "reason", "客人来电取消"));
    }

    /** 店员可以办退款：有退款权限和授权额度。 */
    void allowRefunds() {
        grant("bar.bill.refund");
        jdbc.update("INSERT INTO refund_authority_limits(id,subject_type,subject_id,refund_domain,limit_amount_cent) VALUES(?,'staff',?,'bar',100000000)",
                "dep_limit_" + s, clerkId);
    }

    void grant(String... codes) {
        for (String code : codes) {
            jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?)", "role_" + clerkId, code);
        }
    }

    /** 退商品的钱；goods 为「客人原账单 → 退多少」。 */
    void refund(String bill, Map<String, Long> goods) throws Exception {
        ok(requestRefund(bill, goods));
    }

    MockHttpServletResponse requestRefund(String bill, Map<String, Long> goods) throws Exception {
        return resent("/api/v1/bar/bills/" + bill + "/adjustments", "bar.bill_waiver", Map.of("idempotency_key", key("refund"),
                "adjustment_type", "refund", "amount_cent", goods.values().stream().mapToLong(Long::longValue).sum(), "reason", "客人退款",
                "evidence_attachment_ids", List.of("att_" + s), "refund_lines", goods.entrySet().stream().map(line ->
                        Map.of("source_bill_id", line.getKey(), "component_type", "goods", "amount_cent", line.getValue())).toList()));
    }

    /** 退款时商品和服务费分开填；source 是客人原账单。 */
    void refundWithFee(String bill, String source, long goodsCent, long feeCent) throws Exception {
        ok(requestRefund(bill, source, goodsCent, feeCent));
    }

    MockHttpServletResponse requestRefund(String bill, String source, long goodsCent, long feeCent) throws Exception {
        return resent("/api/v1/bar/bills/" + bill + "/adjustments", "bar.bill_waiver", Map.of("idempotency_key", key("refund"),
                "adjustment_type", "refund", "amount_cent", goodsCent + feeCent, "reason", "客人退款", "evidence_attachment_ids", List.of("att_" + s),
                "refund_lines", List.of(Map.of("source_bill_id", source, "component_type", "goods", "amount_cent", goodsCent),
                        Map.of("source_bill_id", source, "component_type", "service_fee", "amount_cent", feeCent))));
    }

    /** 退掉订单里那行 bottles 瓶的干红，先减 bill 那张（空＝不选账单）；返回撤单编号。 */
    String voidLine(String order, String bill, int bottles) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("idempotency_key", key("void"),
                "order_item_id", jdbc.queryForObject("SELECT id FROM bar_order_items WHERE order_id = ? AND quantity = ?", String.class, order, bottles),
                "reason", "客人退掉未上的酒", "return_to_stock", false));
        if (bill != null) {
            body.put("bill_id", bill);
        }
        return reviewed("/api/v1/bar/orders/" + order + "/void-item", "bar.order_item_void", body).path("id").asText();
    }

    String upload(String name, String contentType) throws Exception {
        return upload(clerk, name, contentType);
    }

    String upload(RequestPostProcessor who, String name, String contentType) throws Exception {
        return ok(mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                .file(new MockMultipartFile("file", name, contentType, "现场证据".getBytes(StandardCharsets.UTF_8)))
                .param("business_type", "bar_order_item_void").param("attachment_role", contentType.startsWith("video") ? "video" : "photo")
                .with(who)).andReturn().getResponse()).path("id").asText();
    }

    void rejectVoid(String request) throws Exception {
        decideVoid(request, "rejected");
    }

    void decideVoid(String request, String decision) throws Exception {
        RequestPostProcessor reviewer = web.staff("usr_dep_rev_" + s, "staff", project, bar, "bar.order_item.void_decide");
        ok(send(reviewer, "/api/v1/bar/order-item-voids/" + request + "/decision",
                Map.of("idempotency_key", key("decide"), "decision", decision, "reason", "核对过现场")));
    }

    void voidAndReverse(String bill) throws Exception {
        RequestPostProcessor supervisor = web.staff("usr_dep_sup_" + s, "staff", project, bar, "bar.bill.adjust", "bar.bill.anomaly.resolve");
        String path = "/api/v1/bar/bills/" + bill + "/anomaly";
        ok(send(supervisor, path, Map.of("idempotency_key", key("raise"), "reason", "两桌记错了")));
        ok(send(supervisor, path + "/resolve", Map.of("idempotency_key", key("resolve"), "resolution", "voided_reversed", "reason", "核实记错，作废并冲正")));
    }

    long payable(String bill) {
        return jdbc.queryForObject("SELECT payable_amount_cent FROM bar_bills WHERE id = ?", Long.class, bill);
    }

    /** 账单的小计、优惠、应付。 */
    Map<String, Object> amounts(String bill) {
        return jdbc.queryForMap("SELECT subtotal_amount_cent, discount_amount_cent, payable_amount_cent FROM bar_bills WHERE id = ?", bill);
    }

    static Map<String, Object> amounts(long subtotalCent, long discountCent, long payableCent) {
        return Map.of("subtotal_amount_cent", subtotalCent, "discount_amount_cent", discountCent, "payable_amount_cent", payableCent);
    }

    /** 计提一次，返回这张账单的提成基数。 */
    long commissionBase(String bill) throws Exception {
        ok(send(clerk, "/api/v1/bar/bills/" + bill + "/commissions/calculate", Map.of("idempotency_key", key("commission"))));
        return jdbc.queryForObject("SELECT commission_base_cent FROM bar_commission_current WHERE bill_id = ?", Long.class, bill);
    }

    /** 须主管复核的动作：首次提交 409 建复核单，批准后原样再提交。 */
    JsonNode reviewed(String path, String actionType, Map<String, Object> body) throws Exception {
        return ok(resent(path, actionType, body));
    }

    MockHttpServletResponse resent(String path, String actionType, Map<String, Object> body) throws Exception {
        rejected(send(clerk, path, body), 409, "ADMISSION_BLOCKED");
        assertThat(jdbc.update("UPDATE supervisor_review_decisions SET review_status = 'approved', decision = 'approved', reviewer_level = 3"
                + " WHERE action_type = ? AND initiated_by = ? AND review_status = 'pending_review'", actionType, clerkId))
                .as("前置：主管批准复核单").isEqualTo(1);
        return send(clerk, path, body);
    }

    // ---------- 断言 ----------

    /** 本店还在收的各张账单应付合计。 */
    long collected() {
        return jdbc.queryForObject("SELECT sum(payable_amount_cent) FROM bar_bills WHERE bar_id = ? AND settlement_status NOT IN ('void', 'merged')",
                Long.class, bar);
    }

    /** 本店挂出的退款应付合计（不含订台定金）。 */
    long refundDue() {
        return jdbc.queryForObject("SELECT COALESCE(sum(amount_cent), 0) FROM ar_ap_items WHERE merchant_id = ? AND direction = 'payable'"
                + " AND source_type = 'refund'", Long.class, bar);
    }

    /** 每张原账单名下的留款。 */
    Map<String, Long> retained() {
        return applied("min_spend_retained");
    }

    /** 每张账单名下 type 这一类调整的合计。 */
    Map<String, Long> applied(String type) {
        Map<String, Long> kept = new java.util.TreeMap<>();
        jdbc.query("SELECT a.bill_id, sum(a.amount_cent) AS amount FROM bar_bill_adjustments a JOIN bar_bills b ON b.id = a.bill_id"
                + " WHERE b.bar_id = ? AND a.adjustment_type = ? AND a.status = 'applied' GROUP BY a.bill_id",
                rs -> { kept.put(rs.getString("bill_id"), rs.getLong("amount")); }, bar, type);
        return kept;
    }

    Map<String, Object> deposit(String reservation) {
        return jdbc.queryForMap("SELECT deposit_status, deposit_settlement, deposit_channel, customer_id FROM bar_reservations WHERE id = ?", reservation);
    }

    void depositStillPaid(String reservation) {
        assertThat(deposit(reservation)).containsEntry("deposit_status", "paid").containsEntry("deposit_settlement", null);
    }

    /** 达标原路退款应付的笔数（一笔定金至多一笔）。 */
    int refundPayables(String reservation) {
        return jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE source_type = 'bar_deposit_refund' AND source_id = ?", Integer.class, reservation);
    }

    /** 订单列表里这张订单的（唯一）账单摘要。 */
    JsonNode listed(String order) throws Exception {
        JsonNode orders = ok(mockMvc.perform(get("/api/v1/bar/orders").with(clerk)).andReturn().getResponse()).path("items");
        for (JsonNode row : orders) {
            if (order.equals(row.path("id").asText())) {
                return row.path("bills").path(0);
            }
        }
        throw new AssertionError("订单列表里没有这张订单");
    }

    int audits(String event, String reservation) {
        return jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = ? AND business_id = ?", Integer.class, event, reservation);
    }

    long version(String session) {
        return jdbc.queryForObject("SELECT session_version FROM bar_table_sessions WHERE id = ?", Long.class, session);
    }

    // ---------- 请求 ----------

    String key(String tag) {
        return "dep-" + tag + "-" + seq.incrementAndGet() + "-" + s;
    }

    MockHttpServletResponse send(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andReturn().getResponse();
    }

    JsonNode ok(MockHttpServletResponse response) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(200);
        return json.readTree(text).path("data");
    }

    void rejected(MockHttpServletResponse response, int status, String detailCode) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(status);
        assertThat(json.readTree(text).path("detail_code").asText()).as(text).isEqualTo(detailCode);
    }
}
