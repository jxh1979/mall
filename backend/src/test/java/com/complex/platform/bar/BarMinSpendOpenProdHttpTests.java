package com.complex.platform.bar;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.support.AdmissionReviewFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第十八批 EI 段第 739 条（BSM:1065、ENUM:117「最低消费是开台和提交首单的前置条件：有最低消费的台位，所选可计入最低消费的商品金额达到该台位适用的最低消费，
 * 才能确认开台并提交首单；未达到的不允许开台或提交首单。」；BSM:1080「不足部分继续消费」；BSM:1081 吧台直点「不占用台位，也不参与最低消费」）：
 * 有低消的台位开台与首单一次提交，没达标整笔不生效、占台不放；开台后加单不再逐单卡低消。
 *
 * <p>prod 档、店员真实网页登录、蛇形键真实请求。不开测试事务：要核对被拒后整笔回滚。</p>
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
class BarMinSpendOpenProdHttpTests {

    private static final long MIN = 68_000L;

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;

    private final String s = Long.toString(System.nanoTime());
    private final String project = "mso_prj_" + s;
    private final String company = "mso_be_" + s;
    private final String bar = "mso_bar_" + s;
    private final String space = "mso_space_" + s;
    private final String wine = "mso_wine_" + s;
    private final String snack = "mso_snack_" + s;
    private final String clerkId = "usr_mso_clerk_" + s;
    private final AtomicInteger seq = new AtomicInteger();
    private WebLoginFixture web;
    private RequestPostProcessor clerk;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                project, "低消开台综合体" + s);
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,?,'management_company','active',now(),now())",
                company, "低消开台经营主体" + s);
        jdbc.update("INSERT INTO business_entity_projects(business_entity_id,project_id) VALUES(?,?)", company, project);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,contract_entity_id,settlement_entity_id,project_id,status,created_at,updated_at)"
                + " VALUES(?,?,'bar',?,?,?,?,'active',now(),now())", bar, "低消开台酒吧" + s, company, company, company, project);
        jdbc.update("INSERT INTO spaces(id,project_id,merchant_id,space_name,space_type,area_square_meter,status,created_at,updated_at)"
                + " VALUES(?,?,?,'卡座区','unit',20,'active',now(),now())", space, project, bar);
        product(wine, "干红", 10_000L);
        product(snack, "果盘", 3_800L);
        // 卡座开账单要有该营业日已批准的收费规则（服务费率取 0，账单金额即消费额）。
        jdbc.update("""
                INSERT INTO bar_payroll_rules(id, rule_kind, project_id, merchant_id, effective_from, version, rule_json, reason, status,
                    platform_company_id, created_by)
                VALUES (?, 'charge', ?, NULL, ?, 'V0.01', ?::jsonb, '服务费 0', 'approved', ?, 'usr_mso')
                """, "bpr_mso_" + s, project, java.sql.Date.valueOf(LocalDate.of(2020, 1, 1)),
                json.writeValueAsString(new BarPayrollRequests.RuleValues(0, 0, 2000, null, null, null, List.of())), company);
        web = new WebLoginFixture(mockMvc, jdbc);
        clerk = new AdmissionReviewFixture(jdbc).webApplicant(web, clerkId, "usr_mso_mgr_" + s, project, bar,
                "bar.table_session.create", "bar.table_session.transfer", "bar.table.open_close", "bar.order.create",
                "finance.payment.register", "bar.order_item.void", "bar.bill.refund");
    }

    /** 739-R1①⑤：有低消的卡座不带首单开台 → 409，台位照旧空闲、没有会话；低消 0 的台照旧可以空开。 */
    @Test
    void openingAMinimumSpendTableRequiresTheFirstOrder() throws Exception {
        String seat = table("card_seat", MIN);
        rejected(open(clerk, seat, null, null), 409, "BAR_MIN_CONSUMPTION_NOT_MET");
        assertThat(sessions(seat)).isZero();
        assertThat(tableStatus(seat)).isEqualTo("active");

        String free = table("card_seat", 0L);
        JsonNode opened = ok(open(clerk, free, null, null));
        assertThat(opened.path("status").asText()).isEqualTo("open");
        assertThat(opened.hasNonNull("first_order_id")).isFalse();
    }

    /** 739-R1②：已付定金的订台带 600 元首单（低消 680 元）→ 409，订台仍占着台位、台位仍空闲、没有会话也没有订单。 */
    @Test
    void firstOrderBelowTheMinimumLeavesTheReservationHeld() throws Exception {
        String seat = table("card_seat", MIN);
        String reservation = paidReservation(seat);
        rejected(open(clerk, seat, reservation, items(wine, 6)), 409, "BAR_MIN_CONSUMPTION_NOT_MET");
        assertThat(holdStatus(reservation)).isEqualTo("held");
        assertThat(tableStatus(seat)).isEqualTo("active");
        assertThat(sessions(seat)).isZero();
        assertThat(orders(seat)).isZero();
    }

    /** 739-R1③④：首单 700 元达标 → 一次提交就开台并成单，订单落在该会话、订台退出占台；同一幂等键重放返回同一会话、同一订单，不多一张单。 */
    @Test
    void openingWithAQualifyingFirstOrderIsOneSubmissionAndReplaysAsOne() throws Exception {
        String seat = table("card_seat", MIN);
        String reservation = paidReservation(seat);
        Map<String, Object> body = openBody(seat, reservation, items(wine, 7));
        JsonNode opened = ok(send(clerk, "/api/v1/bar/table-sessions", body));
        String order = opened.path("first_order_id").asText();
        assertThat(order).isNotBlank();
        assertThat(opened.path("status").asText()).isEqualTo("open");
        assertThat(jdbc.queryForObject("SELECT session_id FROM bar_order_service_sources WHERE order_id = ?", String.class, order))
                .isEqualTo(opened.path("id").asText());
        assertThat(jdbc.queryForObject("SELECT total_amount_cent FROM bar_orders WHERE id = ?", Long.class, order)).isEqualTo(70_000L);
        assertThat(holdStatus(reservation)).isEqualTo("released");
        assertThat(tableStatus(seat)).isEqualTo("opened");

        JsonNode replay = ok(send(clerk, "/api/v1/bar/table-sessions", body));
        assertThat(replay.path("id").asText()).isEqualTo(opened.path("id").asText());
        assertThat(replay.path("first_order_id").asText()).isEqualTo(order);
        assertThat(sessions(seat)).isEqualTo(1);
        assertThat(orders(seat)).isEqualTo(1);
    }

    /** 739-R1⑥：只有开台权限、没有下单权限的员工带首单 → 403，且没有开台。 */
    @Test
    void openingWithAFirstOrderAlsoNeedsTheOrderPermission() throws Exception {
        String seat = table("card_seat", MIN);
        RequestPostProcessor opener = web.staff("usr_mso_opener_" + s, "staff", project, bar, "bar.table_session.create");
        assertThat(open(opener, seat, null, items(wine, 7)).getStatus()).isEqualTo(403);
        assertThat(sessions(seat)).isZero();
        assertThat(tableStatus(seat)).isEqualTo("active");
    }

    /** 739-R2①②：首单达标后再点小单、低消 0 的台有消费后转到低消 680 元的台再点小单，都放行。 */
    @Test
    void laterOrdersAreNotCheckedAgainstTheMinimum() throws Exception {
        String seat = table("card_seat", MIN);
        ok(open(clerk, seat, null, items(wine, 7)));
        ok(order(seat, snack, 1));

        String free = table("loose_table", 0L);
        String target = table("loose_table", MIN);
        String session = ok(open(clerk, free, null, null)).path("id").asText();
        ok(order(free, snack, 1));
        // 接手服务员：本酒吧在岗员工档案、目标台位点位此刻的班次。
        jdbc.update("INSERT INTO staff_profiles(id,project_id,merchant_id,user_id,name,company_id,registration_status,status,employment_status,"
                + "is_sales_position,created_at,updated_at) VALUES(?,?,?,?,?,?,'approved','active','employed',false,now(),now())",
                "pro_mso_" + s, project, bar, clerkId, "当班服务员" + s, company);
        jdbc.update("INSERT INTO staff_shift_schedules(id,user_id,work_date,start_at,end_at,point_space_ids,created_by,project_id)"
                + " VALUES(?,?,current_date,now() - interval '2 hours',now() + interval '4 hours',jsonb_build_array(?::text),?,?)",
                "sft_mso_" + s, clerkId, space, clerkId, project);
        Map<String, Object> transfer = new LinkedHashMap<>();
        transfer.put("idempotency_key", key("transfer"));
        transfer.put("target_table_id", target);
        transfer.put("target_service_staff_id", clerkId);
        transfer.put("reason", "客人换大台");
        transfer.put("session_version", jdbc.queryForObject("SELECT session_version FROM bar_table_sessions WHERE id = ?", Long.class, session));
        ok(send(clerk, "/api/v1/bar/table-sessions/" + session + "/transfer", transfer));
        ok(order(target, snack, 1));
    }

    /** 739-R2③④⑤：没开台的低消卡座直接下单，金额达标也 → 409 须先开台；低消 0 的散台、吧台位照旧直接下单。 */
    @Test
    void orderingOnAnUnopenedMinimumSpendTableIsRejected() throws Exception {
        String seat = table("card_seat", MIN);
        rejected(order(seat, wine, 7), 409, "BAR_TABLE_NOT_OPENED");
        assertThat(orders(seat)).isZero();
        ok(order(table("loose_table", 0L), snack, 1));
        ok(order(table("bar_counter", 0L), snack, 1));
    }

    /** 739-R2⑥：首单没付款就整单撤掉，台位等于空台，下一单 38 元重新按首单卡 → 409。 */
    @Test
    void nextOrderCountsAsTheFirstWhenTheFirstWasFullyVoidedUnpaid() throws Exception {
        String seat = table("card_seat", MIN);
        String first = ok(open(clerk, seat, null, items(wine, 7))).path("first_order_id").asText();
        voidAll(first, null);
        rejected(order(seat, snack, 1), 409, "BAR_MIN_CONSUMPTION_NOT_MET");
    }

    /** 739-R2⑦：首单付清后整单退品，低消部分留在本台账上（不退现金），再点 38 元放行，留款金额不变。 */
    @Test
    void nextOrderPassesWhenThePaidFirstOrderLeftARetainedAmount() throws Exception {
        String seat = table("card_seat", MIN);
        String first = ok(open(clerk, seat, null, items(wine, 7))).path("first_order_id").asText();
        String bill = ok(send(clerk, "/api/v1/bar/orders/" + first + "/bill", Map.of("idempotency_key", key("bill")))).path("id").asText();
        String settle = key("settle");
        ok(send(clerk, "/api/v1/bar/bills/" + bill + "/settle", Map.of("idempotency_key", settle, "payment_id", settle,
                "settlement_amount_cent", 70_000L, "payment_channel", "cash")));
        voidAll(first, bill);
        assertThat(retained(bill)).as("前置：退到低于低消的部分留款").isEqualTo(MIN);
        ok(order(seat, snack, 1));
        assertThat(retained(bill)).isEqualTo(MIN);
    }

    /** 739-R3：只改台位状态的开台接口不能绕过首单——有低消的台 409、台位与占台不变；低消 0 的台照旧。 */
    @Test
    void statusOnlyOpenIsRejectedOnMinimumSpendTables() throws Exception {
        String seat = table("card_seat", MIN);
        String reservation = paidReservation(seat);
        rejected(statusOpen(seat, reservation), 409, "BAR_MIN_CONSUMPTION_NOT_MET");
        assertThat(tableStatus(seat)).isEqualTo("active");
        assertThat(holdStatus(reservation)).isEqualTo("held");

        String free = table("card_seat", 0L);
        String freeReservation = paidReservation(free);
        assertThat(ok(statusOpen(free, freeReservation)).path("status").asText()).isEqualTo("opened");
    }

    // ---------- 夹具 ----------

    private void product(String id, String name, long priceCent) {
        jdbc.update("INSERT INTO bar_products (id, bar_id, merchant_id, product_name, product_type, price_cent, currency, stock_location_id,"
                + " stock_deduction_required, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, 'beverage', ?, 'CNY', 'default', FALSE, 'active', now(), now())", id, bar, bar, name, priceCent);
    }

    private String table(String type, long minCent) {
        String id = "mso_tbl_" + s + "_" + seq.incrementAndGet();
        jdbc.update("INSERT INTO bar_tables(id,bar_id,merchant_id,table_code,table_name,table_type,capacity,allowed_pass_free_guest_count,"
                + "min_consumption_cent,currency,status,created_at,updated_at,space_id) VALUES(?,?,?,?,'台位',?,4,4,?,'CNY','active',now(),now(),?)",
                id, bar, bar, "M" + id, type, minCent, space);
        return id;
    }

    /** 客人自助订台：200 元微信定金已付、占着台位。 */
    private String paidReservation(String table) {
        String id = "mso_res_" + s + "_" + seq.incrementAndGet();
        jdbc.update("INSERT INTO bar_reservations(id,bar_id,merchant_id,table_id,reserved_at,guest_count,deposit_amount_cent,deposit_status,deposit_channel,"
                + "deposit_paid_at,order_source,status,created_at,updated_at,latest_arrival_at,hold_status)"
                + " VALUES(?,?,?,?,now() + interval '1 hour',2,20000,'paid','wechat',now(),'miniapp','reserved',now(),now(),now() + interval '2 hours','held')",
                id, bar, bar, table);
        return id;
    }

    private List<Map<String, Object>> items(String product, int quantity) {
        return List.of(Map.of("product_id", product, "quantity", quantity));
    }

    /** 后台卡座页「开台」：体 idempotency_key、bar_id、table_id、可空 reservation_id、guest_count、可空 items。 */
    private Map<String, Object> openBody(String table, String reservation, List<Map<String, Object>> items) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", key("open"));
        body.put("bar_id", bar);
        body.put("table_id", table);
        if (reservation != null) {
            body.put("reservation_id", reservation);
        }
        body.put("guest_count", 2);
        if (items != null) {
            body.put("items", items);
        }
        return body;
    }

    private MockHttpServletResponse open(RequestPostProcessor who, String table, String reservation, List<Map<String, Object>> items) throws Exception {
        return send(who, "/api/v1/bar/table-sessions", openBody(table, reservation, items));
    }

    private MockHttpServletResponse statusOpen(String table, String reservation) throws Exception {
        return send(clerk, "/api/v1/bar/tables/" + table + "/open", Map.of("idempotency_key", key("status-open"), "reservation_id", reservation));
    }

    private MockHttpServletResponse order(String table, String product, int quantity) throws Exception {
        return send(clerk, "/api/v1/bar/orders", Map.of("idempotency_key", key("order"), "bar_id", bar, "table_id", table,
                "items", items(product, quantity)));
    }

    /** 店员退掉整张订单：退品先经上一级主管复核（首次提交 409 建复核单），批准后原样再提交。 */
    private void voidAll(String order, String bill) throws Exception {
        for (String item : jdbc.queryForList("SELECT id FROM bar_order_items WHERE order_id = ?", String.class, order)) {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("idempotency_key", key("void"));
            body.put("order_item_id", item);
            body.put("reason", "客人退掉未上的酒");
            body.put("return_to_stock", false);
            if (bill != null) {
                body.put("bill_id", bill);
            }
            body.put("evidence_attachment_ids", List.of());
            rejected(send(clerk, "/api/v1/bar/orders/" + order + "/void-item", body), 409, "ADMISSION_BLOCKED");
            assertThat(jdbc.update("UPDATE supervisor_review_decisions SET review_status = 'approved', decision = 'approved', reviewer_level = 3"
                    + " WHERE action_type = 'bar.order_item_void' AND initiated_by = ? AND review_status = 'pending_review'", clerkId))
                    .as("前置：主管批准退品复核单").isEqualTo(1);
            ok(send(clerk, "/api/v1/bar/orders/" + order + "/void-item", body));
        }
    }

    private int sessions(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM bar_table_sessions WHERE table_id = ?", Integer.class, table);
    }

    private int orders(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM bar_orders WHERE table_id = ?", Integer.class, table);
    }

    private String tableStatus(String table) {
        return jdbc.queryForObject("SELECT status FROM bar_tables WHERE id = ?", String.class, table);
    }

    private String holdStatus(String reservation) {
        return jdbc.queryForObject("SELECT hold_status FROM bar_reservations WHERE id = ?", String.class, reservation);
    }

    private long retained(String bill) {
        return jdbc.queryForObject("SELECT COALESCE(sum(amount_cent), 0) FROM bar_bill_adjustments WHERE bill_id = ? AND adjustment_type = 'min_spend_retained'",
                Long.class, bill);
    }

    private String key(String tag) {
        return "mso-" + tag + "-" + seq.incrementAndGet() + "-" + s;
    }

    private MockHttpServletResponse send(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)))
                .andReturn().getResponse();
    }

    private JsonNode ok(MockHttpServletResponse response) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(200);
        return json.readTree(text).path("data");
    }

    private void rejected(MockHttpServletResponse response, int status, String detailCode) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(status);
        assertThat(json.readTree(text).path("detail_code").asText()).isEqualTo(detailCode);
    }
}
