package com.complex.platform.ticketing;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.amusement.AmusementBusinessDayService;
import com.complex.platform.amusement.AmusementRepository;
import com.complex.platform.amusement.AmusementSessionLifecycleService;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.customer.CustomerSessionRecord;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.settlement.SettlementExpiryJob;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 1214、1238 条两个测试类共用：一个综合体（游乐项目、终端、两家酒吧）、几位客人、按人份配权益的票；故障两岗确认、解除、到场登记、补偿发放与刷码核销都走真实 HTTP。
 *
 * <p>游乐核销只能按真实当下，所以把综合体时区取成此刻正好下午三点的那一个，离 10:00 换日、07:00 闭店都远；「隔几天再来」用 {@link #rewind} 把已发生的事整体往回挪。
 * 客人不留手机号，没有加密字段，留库不影响别的用例。</p>
 */
final class ParkFaultTicketFixture {

    static final String HEAD = "amusement_head";
    static final String ENGINEERING = "engineering_safety";
    /** 综合体定位范围的圆心，半径 500 米。 */
    static final double LATITUDE = 30.0;
    static final double LONGITUDE = 120.0;

    final AmusementTicketJdbcFixture.Data ride;
    final String complex;
    final String zone;
    final String s = String.valueOf(System.nanoTime());
    final String barA = "pft_bar_a_" + s;
    final String barB = "pft_bar_b_" + s;
    final String park = "pft_park_" + s;
    final WebLoginFixture web;

    private final MockMvc mockMvc;
    private final JdbcTemplate jdbc;
    private final ObjectMapper json;
    private final CustomerRepository customers;
    private final RequestPostProcessor gate;
    private final RequestPostProcessor head;
    private final RequestPostProcessor engineering;
    private int seq;

    ParkFaultTicketFixture(MockMvc mockMvc, JdbcTemplate jdbc, ObjectMapper json, CustomerRepository customers, AmusementRepository repository,
            AmusementSessionLifecycleService lifecycle, AmusementBusinessDayService days, SupervisorReviewService reviews) throws Exception {
        this.mockMvc = mockMvc;
        this.jdbc = jdbc;
        this.json = json;
        this.customers = customers;
        int ahead = 15 - Instant.now().atOffset(ZoneOffset.UTC).getHour();
        ahead = ahead > 14 ? ahead - 24 : ahead;
        this.zone = "Etc/GMT" + (ahead < 0 ? "+" : "-") + Math.abs(ahead);
        this.ride = AmusementTicketJdbcFixture.seed(jdbc, repository, lifecycle, days, reviews, 1, "per_use", 100, zone,
                Instant.now().minus(500, ChronoUnit.DAYS));
        SecurityContextHolder.clearContext();
        this.complex = ride.complex();
        for (String[] merchant : List.of(new String[] {barA, "bar"}, new String[] {barB, "bar"}, new String[] {park, "amusement"})) {
            jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                    + " VALUES (?, ?, ?, 'active', ?, now(), now())", merchant[0], "故障延期测试商户" + (++seq) + s, merchant[1], complex);
        }
        locationRange(complex);
        this.web = new WebLoginFixture(mockMvc, jdbc);
        this.gate = web.staff("usr_pft_gate_" + s, "platform_admin", complex, null, "verification.execute", "amusement.verification.execute",
                "ticket.refund.request");
        this.head = headOf(complex);
        this.engineering = engineeringOf(complex);
    }

    private RequestPostProcessor headOf(String project) throws Exception {
        return web.staff("usr_pft_head_" + (++seq) + "_" + s, "staff", project, null, "amusement.park_fault.confirm_as_head", "amusement.park_fault.view",
                "amusement.compensation_policy.manage");
    }

    private RequestPostProcessor engineeringOf(String project) throws Exception {
        return web.staff("usr_pft_eng_" + (++seq) + "_" + s, "staff", project, null, "amusement.park_fault.confirm_as_engineering_safety",
                "amusement.park_fault.view");
    }

    void locationRange(String project) {
        jdbc.update("INSERT INTO project_sensitive_operation_ranges (project_id, center_latitude, center_longitude, radius_meters, min_radius_meters,"
                + " max_radius_meters) VALUES (?, ?, ?, 500, 50, 5000)", project, LATITUDE, LONGITUDE);
    }

    /** 不回滚的用例收尾：停用本综合体，免得别的用例按综合体数数；在场的人记作离场，免得别的用例跑全库日切时，挪过日子的入场撞上已有的清场记录。 */
    void close() {
        jdbc.update("UPDATE amusement_verifications SET released_at = now(), release_source = 'exit' WHERE project_id = ? AND direction = 'entry'"
                + " AND released_at IS NULL", ride.project());
        jdbc.update("UPDATE projects SET status = 'suspended' WHERE id = ?", complex);
        SecurityContextHolder.clearContext();
    }

    // ───────── 客人与票 ─────────

    String customer() {
        String id = "pft_mem_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO customers (id, phone, masked_phone, status, created_at, updated_at) VALUES (?, NULL, '***', 'active', now(), now())", id);
        Instant now = Instant.now();
        customers.saveSession(new CustomerSessionRecord("sess_" + id, id, "tok_" + id, "miniapp", now, now.plusSeconds(3600), "active"));
        return id;
    }

    /** 两小时前付款出票的一张票，每个持有人一个人份；返回父票编号。 */
    String ticket(String... holders) {
        String key = (++seq) + "_" + s;
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, status, created_at, updated_at)"
                + " VALUES (?, '故障延期测试票', 'fixed', 'active', now(), now())", "pft_tt_" + key);
        jdbc.update("INSERT INTO ticket_orders (id, order_no, customer_id, ticket_type_id, project_id, quantity, sales_channel, amount_cent, pay_status,"
                + " issue_status, status, paid_at, created_at, updated_at) VALUES (?, ?, ?, ?, ?, 1, 'web', 9000, 'paid', 'issued', 'created',"
                + " now() - interval '2 hours', now() - interval '2 hours', now())", "pft_to_" + key, "PFT" + key, holders[0], "pft_tt_" + key, complex);
        return parent("pft_to_" + key, 1, holders);
    }

    /** 同一订单再添一张票。 */
    String parent(String order, int seqInOrder, String... holders) {
        String ticket = "pft_ti_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO ticket_instances (id, ticket_no, order_id, ticket_type_id, seq_in_order, num_people, total_times, status, created_at, updated_at)"
                + " SELECT ?, ?, id, ticket_type_id, ?, ?, 1, 'active', created_at, created_at FROM ticket_orders WHERE id = ?",
                ticket, ticket, seqInOrder, holders.length, order);
        for (int slot = 1; slot <= holders.length; slot++) {
            jdbc.update("INSERT INTO ticket_slot_holders (parent_ticket_id, slot_index, holder_customer_id, created_at, updated_at) VALUES (?, ?, ?, now(), now())",
                    ticket, slot, holders[slot - 1]);
        }
        return ticket;
    }

    String orderOf(String ticket) {
        return jdbc.queryForObject("SELECT order_id FROM ticket_instances WHERE id = ?", String.class, ticket);
    }

    /** 给某人份配一行权益：票面 10 元，7 天后到期；返回权益编号。 */
    String right(String ticket, int slot, String type, String merchant, int times, String window) {
        String id = "pft_e_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, merchant_id, created_at,"
                + " updated_at) VALUES (?, '故障延期测试权益', ?, ?, 1000, 'active', ?, now(), now())", "tpl_" + id, type, times, merchant);
        jdbc.update("""
                INSERT INTO issued_entitlements (id, ticket_type_id, order_id, entitlement_template_id, entitlement_code, entitlement_type, merchant_id,
                    total_times, used_times, value_amount_cent, allocated_revenue_cent, status, consumption_window, valid_from, valid_to, parent_ticket_id,
                    slot_index, created_at, updated_at)
                SELECT ?, ticket_type_id, order_id, ?, ?, ?, ?, ?, 0, 1000, 1000, 'active', ?, created_at, created_at + interval '170 hours', id, ?, created_at,
                    created_at FROM ticket_instances WHERE id = ?""", id, "tpl_" + id, "code_" + id, type, merchant, times, window, slot, ticket);
        return id;
    }

    String wheel(String ticket, int slot) {
        return right(ticket, slot, "amusement_pass", park, 1, "per_use");
    }

    Instant validTo(String entitlement) {
        return jdbc.queryForObject("SELECT valid_to FROM issued_entitlements WHERE id = ?", Timestamp.class, entitlement).toInstant();
    }

    Map<String, Object> instance(String ticket) {
        return jdbc.queryForMap("SELECT first_session_key, first_used_at, status FROM ticket_instances WHERE id = ?", ticket);
    }

    // ───────── 故障与补偿 ─────────

    String fault() throws Exception {
        return fault(complex, head, engineering);
    }

    /** 另一个综合体的全园故障，两岗各建一个该综合体的账号。 */
    String faultAt(String project) throws Exception {
        return fault(project, headOf(project), engineeringOf(project));
    }

    private String fault(String project, RequestPostProcessor head, RequestPostProcessor engineering) throws Exception {
        String id = data(staff(head, "/api/v1/amusement/park-wide-faults", Map.of("project_id", project, "role", HEAD, "reason", "供电故障，全园停运")))
                .path("id").asText();
        data(staff(engineering, "/api/v1/amusement/park-wide-faults/" + id + "/confirm-activation", Map.of("role", ENGINEERING, "note", "现场确认")));
        return id;
    }

    void lift(String fault) throws Exception {
        data(staff(head, "/api/v1/amusement/park-wide-faults/" + fault + "/initiate-lift", Map.of("role", HEAD, "reason", "供电恢复")));
        data(staff(engineering, "/api/v1/amusement/park-wide-faults/" + fault + "/confirm-lift", Map.of("role", ENGINEERING, "note", "现场确认")));
    }

    /** 两岗发放补偿，返回批次编号。 */
    String compensate(String fault) throws Exception {
        String batch = data(staff(head, "/api/v1/amusement/park-wide-faults/" + fault + "/compensation-batches",
                Map.of("role", HEAD, "reason", "全园故障补偿", "bearer_company_id", "be_amusement"))).path("id").asText();
        data(staff(engineering, "/api/v1/amusement/compensation-batches/" + batch + "/confirm", Map.of("role", ENGINEERING, "note", "同意发放")));
        return batch;
    }

    /** 持票人在现场登记这张票。 */
    JsonNode register(String holder, String ticket) throws Exception {
        return data(registerAt(holder, ticket, "pft-reg-" + (++seq) + "-" + s, LATITUDE, LONGITUDE));
    }

    MvcResult registerAt(String holder, String ticket, String key, Double latitude, Double longitude) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("idempotency_key", key);
        body.put("latitude", latitude);
        body.put("longitude", longitude);
        return customerPost(holder, "/api/v1/customer/my-tickets/" + ticket + "/fault-arrival", body);
    }

    /** 该人份补发的那行。 */
    String reissued(String ticket, int slot, String type) {
        return jdbc.queryForObject("SELECT id FROM issued_entitlements WHERE parent_ticket_id = ? AND slot_index = ? AND entitlement_type = ?"
                + " AND compensation_item_id IS NOT NULL", String.class, ticket, slot, type);
    }

    // ───────── 核销与客人端 ─────────

    /** 持有人取动态码、验票员扫码；成功返回 success，被拒返回错误码。 */
    String admit(String entitlement, String holder) throws Exception {
        return admitAt(entitlement, holder, ride.device(), ride.point());
    }

    String admitAt(String entitlement, String holder, String device, String point) throws Exception {
        MvcResult qr = customer(holder, get("/api/v1/customer/tickets/" + entitlement + "/qr"));
        if (qr.getResponse().getStatus() != 200) {
            return code(qr);
        }
        MvcResult result = staff(gate, "/api/v1/ticketing/verifications", Map.of("credential_type", "qr", "credential_payload",
                data(qr).path("credential_token").asText(), "device_id", device, "point_id", point,
                "business_context", Map.of("scenario", "ticket_checkin", "staff_id", "gate")));
        return result.getResponse().getStatus() == 200 ? data(result).path("status").asText() : code(result);
    }

    MvcResult gate(String path, Map<String, Object> body) throws Exception {
        return staff(gate, path, body);
    }

    MvcResult head(String path, Map<String, Object> body) throws Exception {
        return staff(head, path, body);
    }

    MvcResult staff(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        Map<String, Object> actual = new HashMap<>(body);
        actual.putIfAbsent("idempotency_key", "pft-" + (++seq) + "-" + s);
        return mockMvc.perform(post(path).with(who).header("X-Geo-Latitude", LATITUDE).header("X-Geo-Longitude", LONGITUDE).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(actual))).andReturn();
    }

    MvcResult customerPost(String holder, String path, Map<String, Object> body) throws Exception {
        Map<String, Object> actual = new HashMap<>(body);
        actual.putIfAbsent("idempotency_key", "pft-" + (++seq) + "-" + s);
        return customer(holder, post(path).header("Idempotency-Key", actual.get("idempotency_key")).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(actual)));
    }

    MvcResult customer(String holder, MockHttpServletRequestBuilder request) throws Exception {
        return mockMvc.perform(request.header("X-Terminal-Type", "miniapp").header("X-Customer-Token", "tok_" + holder)).andReturn();
    }

    /** 我的票里这一行权益。 */
    JsonNode myTicket(String holder, String entitlement) throws Exception {
        for (JsonNode row : data(customer(holder, get("/api/v1/customer/my-tickets"))).path("items")) {
            if (entitlement.equals(row.path("id").asText())) {
                return row;
            }
        }
        throw new AssertionError("我的票里没有 " + entitlement);
    }

    JsonNode data(MvcResult result) throws Exception {
        assertThat(result.getResponse().getStatus()).as(result.getRequest().getRequestURI() + "：" + text(result)).isEqualTo(200);
        return json.readTree(text(result)).path("data");
    }

    String code(MvcResult result) throws Exception {
        return json.readTree(text(result)).path("detail_code").asText();
    }

    static String text(MvcResult result) throws Exception {
        return result.getResponse().getContentAsString(StandardCharsets.UTF_8);
    }

    /** 此刻跑一次到期归集，返回这几份里被归集的各记在什么时刻；整笔回滚，别的用例留下的票先挡在外面。 */
    Map<String, Instant> expired(PlatformTransactionManager transactions, SettlementExpiryJob job, String... entitlements) {
        return new TransactionTemplate(transactions).execute(status -> {
            status.setRollbackOnly();
            jdbc.update("UPDATE issued_entitlements SET allocated_revenue_cent = NULL WHERE order_id IS NULL OR order_id NOT IN"
                    + " (SELECT id FROM ticket_orders WHERE project_id = ?)", complex);
            job.expireUnverified(Instant.now());
            job.expireUnverified(Instant.now());
            Map<String, Instant> booked = new HashMap<>();
            jdbc.query("SELECT entitlement_id, business_at FROM settlement_transactions WHERE transaction_type = 'unverified_expired' AND unverified_amount_cent > 0"
                    + " AND entitlement_id = ANY(?)", (org.springframework.jdbc.core.RowCallbackHandler) row -> assertThat(
                    booked.put(row.getString(1), row.getTimestamp(2).toInstant())).as("同一份只归集一次").isNull(), (Object) entitlements);
            return booked;
        });
    }

    // ───────── 时间 ─────────

    /** 本综合体已发生的票、核销、故障与补偿整体往回挪 days 天，等于过了 days 天。 */
    void rewind(int days) {
        String orders = "order_id IN (SELECT id FROM ticket_orders WHERE project_id = '" + complex + "')";
        String rights = "entitlement_id IN (SELECT id FROM issued_entitlements WHERE " + orders + ")";
        shift("ticket_verifications", rights, days);
        shift("amusement_verifications", rights, days);
        shift("entitlement_business_day_activations", rights, days);
        shift("issued_entitlements", orders, days);
        shift("ticket_instances", orders, days);
        jdbc.update("UPDATE ticket_instances SET first_session_key = (CAST(first_session_key AS DATE) - ?)::text WHERE first_session_key ~ '^\\d{4}-\\d{2}-\\d{2}$' AND "
                + orders, days);
        shift("ticket_orders", "project_id = '" + complex + "'", days);
        shift("amusement_park_wide_faults", "project_id = '" + complex + "'", days);
        shift("amusement_fault_compensation_batches", "project_id = '" + complex + "'", days);
        shift("amusement_fault_compensation_items", "project_id = '" + complex + "'", days);
        shift("venue_sessions", "venue_id LIKE '%" + s + "'", days);
    }

    private void shift(String table, String where, int days) {
        List<String> sets = jdbc.queryForList("SELECT column_name || ' = ' || column_name || CASE data_type WHEN 'date' THEN ' - ' || ? ELSE ' - make_interval(days => ' || ? || ')' END"
                + " FROM information_schema.columns WHERE table_schema = 'public' AND table_name = ? AND data_type IN ('date', 'timestamp with time zone')",
                String.class, String.valueOf(days), String.valueOf(days), table);
        jdbc.update("UPDATE " + table + " SET " + String.join(", ", sets) + " WHERE " + where);
    }
}
