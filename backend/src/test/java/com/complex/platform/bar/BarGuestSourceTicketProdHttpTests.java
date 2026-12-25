package com.complex.platform.bar;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.customer.CustomerOtpVerifier;
import com.complex.platform.customer.CustomerRecord;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.customer.CustomerSessionRecord;
import com.complex.platform.support.TicketSalesContractTestFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 1216 条（规矩 120「他在美团买了票哪怕是走进酒吧坐下开台，那他也是美团来的。所以应该继承回流渠道。」；BSM:1021「经第三方团购券核销……按回流渠道自动记」「经平台自有渠道
 * 订台或购票到店的，自动记平台自有渠道」「以上都不命中的直接到店开台默认记自来客——此时现场可人工补选营销带客」；PGM:878「一律只能输入手机号……查了谁、谁查的都留痕」；BSM:780
 * 「其中「当天」「每天」一律按营业日计算」）：没订台的开台报客人手机号，按本营业日已核销门票的购买渠道记来源；带订台的只看订台。
 *
 * <p>prod 档：服务员、售票员、验票员真实网页登录，第三方回流、客人小程序下单、一体机售票、收款、出票、转赠、核销、冲正、开台、点单、开单、计提都是真实 HTTP、蛇形键。
 * 核销时刻改到本酒吧本营业日起点前后一分钟，不看跑的钟点。短信验证码核验用替身。夹具随测试事务回滚。</p>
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
class BarGuestSourceTicketProdHttpTests {

    private static final String ORDERS = "/api/v1/ticketing/orders";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private CustomerRepository customers;
    @Autowired private BusinessDayResolver days;
    @MockitoBean private CustomerOtpVerifier otp;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "gst_prj_" + s;
    private final String entity = "gst_be_" + s;
    private final String bar = "gst_bar_" + s;
    private final String space = "gst_space_" + s;
    private final String wine = "gst_wine_" + s;
    private final String device = "gst_dev_" + s;
    private final String jia = "gst_jia_" + s;
    private final String yi = "gst_yi_" + s;
    private final String sales = "usr_gst_sales_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor clerk;
    private RequestPostProcessor seller;
    private RequestPostProcessor gate;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "开台来源综合体" + s);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", entity, "开台来源经营主体" + s);
        jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", entity, project);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, business_entity_id, contract_entity_id, settlement_entity_id, project_id, status,"
                + " created_at, updated_at) VALUES (?, ?, 'bar', ?, ?, ?, ?, 'active', now(), now())", bar, "开台来源酒吧" + s, entity, entity, entity, project);
        jdbc.update("INSERT INTO spaces (id, project_id, merchant_id, space_name, space_type, area_square_meter, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, '散台区', 'unit', 20, 'active', now(), now())", space, project, bar);
        jdbc.update("INSERT INTO bar_products (id, bar_id, merchant_id, product_name, product_type, price_cent, currency, stock_location_id,"
                + " stock_deduction_required, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, '干红', 'beverage', 10000, 'CNY', 'default', FALSE, 'active', now(), now())", wine, bar, bar);
        jdbc.update("INSERT INTO terminal_devices (id, device_id, device_code, terminal_type, binding_scope, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'kiosk', 'venue', 'bound', now(), now())", device, device, device);
        member(jia, phone(1));
        member(yi, phone(2));
        web = new WebLoginFixture(mockMvc, jdbc);
        clerk = web.staff("usr_gst_clerk_" + s, "staff", project, bar, "bar.table_session.create", "bar.order.create", "bar.table_commission.calculate",
                "evidence.attachment.create");
        web.staff("usr_gst_mgr_" + s, "staff", project, bar);
        jdbc.update("INSERT INTO org_hierarchy (user_id, superior_id) VALUES (?, ?)", "usr_gst_clerk_" + s, "usr_gst_mgr_" + s);
        seller = web.staff("usr_gst_seller_" + s, "staff", project, null, "ticket.order.create", "finance.payment_intent.create",
                "finance.payment.register", "ticket.ticket.issue");
        gate = web.staff("usr_gst_gate_" + s, "platform_admin", project, null, "verification.execute", "ticket.credential.view", "ticket.verify.reverse");
        web.staff(sales, "staff", project, bar);
        jdbc.update("INSERT INTO staff_profiles (id, project_id, merchant_id, user_id, name, company_id, registration_status, status, employment_status,"
                + " is_sales_position, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, 'approved', 'active', 'employed', TRUE, now(), now())",
                "gst_pro_" + s, project, bar, sales, "销售员工" + s, entity);
    }

    // ── 1216-R2：没订台的看门票 ────────────────────────────────────────────────────────

    /** 美团买的票本人已入场：填了现场销售也记回流渠道、不记销售，点单开单后计不出提成。 */
    @Test
    void aGuestWithAnAdmittedMeituanTicketIsAChannelReflow() throws Exception {
        String ticket = tickets(meituan(ticketType(1), phone(1))).getFirst();
        today(admit(ticket, 1, jia));

        String table = table();
        opened(open(table, phone(1), sales), "channel_reflow", null);

        String order = ok(send(clerk, "/api/v1/bar/orders", Map.of("idempotency_key", key("order"), "bar_id", bar, "table_id", table,
                "items", List.of(Map.of("product_id", wine, "quantity", 2))))).path("id").asText();
        String bill = ok(send(clerk, "/api/v1/bar/orders/" + order + "/bill", Map.of("idempotency_key", key("bill")))).path("id").asText();
        rejected(send(clerk, "/api/v1/bar/bills/" + bill + "/commissions/calculate", Map.of("idempotency_key", key("commission"))), 409,
                "BAR_COMMISSION_NO_SALES");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM bar_commission_calculations WHERE bill_id = ?", Integer.class, bill)).as("提成行").isZero();
    }

    /** 小程序自己买的票：平台自有渠道、不记现场销售。 */
    @Test
    void aGuestWhoBoughtInTheMiniappIsThePlatformsOwn() throws Exception {
        String type = ticketType(1);
        String key = key("mini");
        String order = payAndIssue(key, ok(mockMvc.perform(customerPost("/api/v1/customer/ticket-orders", jia,
                Map.of("idempotency_key", key, "ticket_type_id", type, "quantity", 1, "contact_phone", phone(1)))).andReturn().getResponse()));
        assertThat(jdbc.queryForObject("SELECT sales_channel FROM ticket_orders WHERE id = ?", String.class, order)).as("前置：渠道").isEqualTo("miniapp");
        today(admit(tickets(order).getFirst(), 1, jia));

        opened(open(table(), phone(1), sales), "platform_own", null);
    }

    /** 甲在美团买的双人票送给乙一份，乙自己入场：乙也是美团来的；甲没入场，不算。 */
    @Test
    void aTransferredTicketKeepsTheChannelItWasBoughtFrom() throws Exception {
        String ticket = tickets(meituan(ticketType(2), phone(1))).getFirst();
        transfer(ticket, 2);
        today(admit(ticket, 2, yi));

        opened(open(table(), phone(2), null), "channel_reflow", null);
        opened(open(table(), phone(1), null), "walk_in", null);
    }

    /** 没注册的美团客人，验票员代出码入场：报购票手机号就认得出，号码带空格横线也行。 */
    @Test
    void anUnregisteredMeituanBuyerIsFoundByThePhoneOnTheOrder() throws Exception {
        String order = meituan(ticketType(1), phone(3));
        assertThat(jdbc.queryForObject("SELECT customer_id FROM ticket_orders WHERE id = ?", String.class, order)).as("前置：还不是会员").isNull();
        today(admitForGuest(order));

        String number = phone(3);
        opened(open(table(), " " + number.substring(0, 3) + " " + number.substring(3, 7) + "-" + number.substring(7), null), "channel_reflow", null);
    }

    /** 门口一体机、后台由工作人员代卖的票照直接到店：可以现场补选营销带客。 */
    @Test
    void ticketsSoldByStaffLeaveTheOnSitePick() throws Exception {
        String type = ticketType(1);
        today(admitForGuest(kiosk(type, phone(3))));
        String key = key("admin");
        String order = payAndIssue(key, ok(send(seller, ORDERS, Map.of("idempotency_key", key, "ticket_type_id", type, "quantity", 1,
                "sales_channel", "admin", "customer_id", jia))));
        today(admit(tickets(order).getFirst(), 1, jia));

        opened(open(table(), phone(3), sales), "marketing", sales);
        opened(open(table(), phone(1), sales), "marketing", sales);
        opened(open(table(), phone(1), null), "walk_in", null);
    }

    /** 美团的票买了没入场、上一营业日入的场、入场已冲正：都不算，照旧按销售或自来客。 */
    @Test
    void onlyAnEntryOfThisBusinessDayCounts() throws Exception {
        String ticket = tickets(meituan(ticketType(1), phone(1))).getFirst();
        opened(open(table(), phone(1), null), "walk_in", null);

        String entry = admit(ticket, 1, jia);
        at(entry, Duration.ofMinutes(-1));
        opened(open(table(), phone(1), sales), "marketing", sales);

        today(entry);
        opened(open(table(), phone(1), sales), "channel_reflow", null);

        ok(send(gate, "/api/v1/ticketing/verifications/" + entry + "/reverse", Map.of("idempotency_key", key("reverse"), "reason", "复核误刷入场")));
        opened(open(table(), phone(1), null), "walk_in", null);
    }

    /** 员工代订的订台，客人手里也有美团的票：先看订台，仍是营销带客并带出代订的员工。 */
    @Test
    void theReservationComesBeforeTheTicket() throws Exception {
        today(admit(tickets(meituan(ticketType(1), phone(1))).getFirst(), 1, jia));
        String table = table();
        String reservation = "gst_res_" + s;
        jdbc.update("INSERT INTO bar_reservations (id, bar_id, merchant_id, table_id, reserved_at, guest_count, deposit_status, order_source, sales_staff_id,"
                + " status, created_at, updated_at) VALUES (?, ?, ?, ?, now(), 2, 'staff_waived', 'staff', ?, 'reserved', now(), now())",
                reservation, bar, bar, table, sales);

        Map<String, Object> body = body(table, phone(1), null);
        body.put("reservation_id", reservation);
        opened(send(clerk, "/api/v1/bar/table-sessions", body), "marketing", sales);
    }

    /** 补选销售不填手机号、手机号不足 11 位：都不让开，台位没动。 */
    @Test
    void theOnSitePickNeedsAProperPhone() throws Exception {
        String table = table();
        rejected(open(table, null, sales), 400, "VALIDATION_FAILED");
        rejected(open(table, phone(1).substring(0, 10), sales), 400, "VALIDATION_FAILED");
        rejected(open(table, phone(1).substring(0, 10), null), 400, "VALIDATION_FAILED");

        assertThat(jdbc.queryForObject("SELECT status FROM bar_tables WHERE id = ?", String.class, table)).as("台位").isEqualTo("active");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM bar_table_sessions WHERE table_id = ?", Integer.class, table)).as("会话").isZero();
    }

    /** 什么都不填照常开台、不查客人；填了手机号的留一条查询痕迹，不写手机号明文，会话上也不记是哪位客人。 */
    @Test
    void lookingUpTheGuestLeavesATraceWithoutThePhone() throws Exception {
        Map<String, Object> nobody = body(table(), null, null);
        opened(send(clerk, "/api/v1/bar/table-sessions", nobody), "walk_in", null);
        assertThat(lookups(nobody)).isEmpty();

        String table = table();
        Map<String, Object> asked = body(table, phone(1), null);
        JsonNode session = opened(send(clerk, "/api/v1/bar/table-sessions", asked), "walk_in", null);
        assertThat(session.path("customer_id").isNull()).as("会话不带客人").isTrue();
        assertThat(lookups(asked)).singleElement().satisfies(trace -> {
            assertThat(trace).containsEntry("permission_code", "bar.table_session.create").containsEntry("business_id", jia)
                    .containsEntry("actor_id", "usr_gst_clerk_" + s);
            assertThat((String) trace.get("metadata")).contains("bar_table_session_source", table).doesNotContain(phone(1));
        });
    }

    // ── 1247-R1：来源已由门票或订台定下的不能补成营销带客 ─────────────────────────────────────

    /** 自己在小程序买的票、美团买的票、客人在平台上订的台：开台后都补不了销售，不留补录单，也不进主管复核。 */
    @Test
    void aGuestWhoseSourceIsFixedCannotBeBackfilled() throws Exception {
        String type = ticketType(1);
        String key = key("mini");
        today(admit(tickets(payAndIssue(key, ok(mockMvc.perform(customerPost("/api/v1/customer/ticket-orders", jia,
                Map.of("idempotency_key", key, "ticket_type_id", type, "quantity", 1, "contact_phone", phone(1)))).andReturn().getResponse()))).getFirst(), 1, jia));
        today(admitForGuest(meituan(type, phone(3))));
        String booked = table();
        String reservation = "gst_res_" + s;
        jdbc.update("INSERT INTO bar_reservations (id, bar_id, merchant_id, table_id, reserved_at, guest_count, deposit_status, order_source,"
                + " status, created_at, updated_at) VALUES (?, ?, ?, ?, now(), 2, 'staff_waived', 'miniapp', 'reserved', now(), now())",
                reservation, bar, bar, booked);
        Map<String, Object> fromReservation = body(booked, null, null);
        fromReservation.put("reservation_id", reservation);

        for (JsonNode session : List.of(opened(open(table(), phone(1), null), "platform_own", null), opened(open(table(), phone(3), null), "channel_reflow", null),
                opened(send(clerk, "/api/v1/bar/table-sessions", fromReservation), "platform_own", null))) {
            rejected(backfill(session), 409, "SALES_BACKFILL_SOURCE_FIXED");
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM manual_backfills WHERE merchant_id = ?", Integer.class, bar)).as("补录单").isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM supervisor_review_decisions WHERE action_type = 'bar.sales.backfill' AND initiated_by = ?",
                Integer.class, "usr_gst_clerk_" + s)).as("复核单").isZero();
    }

    /** 工作人员代卖的票、直接到店的自来客：照旧可以补录，进主管复核。 */
    @Test
    void aWalkInCanStillBeBackfilled() throws Exception {
        today(admitForGuest(kiosk(ticketType(1), phone(3))));

        for (JsonNode session : List.of(opened(open(table(), phone(3), null), "walk_in", null), opened(open(table(), null, null), "walk_in", null))) {
            assertThat(ok(backfill(session)).path("status").asText()).isEqualTo("pending");
        }
    }

    /** 服务员提交销售归属补录，附微信截图。 */
    private MockHttpServletResponse backfill(JsonNode session) throws Exception {
        String photo = ok(mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                .file(new MockMultipartFile("file", "wechat.png", "image/png", new byte[]{1, 2, 3})).param("business_type", "manual_backfill").with(clerk))
                .andReturn().getResponse()).path("id").asText();
        return send(clerk, "/api/v1/bar/table-sessions/" + session.path("id").asText() + "/sales-backfill", Map.of("idempotency_key", key("backfill"),
                "sales_staff_id", sales, "reason", "客人由销售接待，开台漏记", "responsible_staff_id", "usr_gst_clerk_" + s,
                "evidence_attachment_ids", List.of(photo)));
    }

    // ── 夹具：开台 ─────────────────────────────────────────────────────────────────

    /** 没有最低消费的散台。 */
    private String table() {
        String id = "gst_tbl_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO bar_tables (id, bar_id, merchant_id, table_code, table_name, table_type, capacity, allowed_pass_free_guest_count,"
                + " min_consumption_cent, currency, status, created_at, updated_at, space_id)"
                + " VALUES (?, ?, ?, ?, '散台', 'loose_table', 4, 4, 0, 'CNY', 'active', now(), now(), ?)", id, bar, bar, "S" + id, space);
        return id;
    }

    private Map<String, Object> body(String table, String phone, String salesStaff) {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("idempotency_key", key("open"), "bar_id", bar, "table_id", table, "guest_count", 2));
        if (phone != null) {
            body.put("customer_phone", phone);
        }
        if (salesStaff != null) {
            body.put("sales_staff_id", salesStaff);
        }
        return body;
    }

    private MockHttpServletResponse open(String table, String phone, String salesStaff) throws Exception {
        return send(clerk, "/api/v1/bar/table-sessions", body(table, phone, salesStaff));
    }

    private JsonNode opened(MockHttpServletResponse response, String source, String salesStaff) throws Exception {
        JsonNode session = ok(response);
        assertThat(jdbc.queryForMap("SELECT guest_source, sales_staff_id FROM bar_table_sessions WHERE id = ?", session.path("id").asText()))
                .containsEntry("guest_source", source).containsEntry("sales_staff_id", salesStaff);
        assertThat(session.path("guest_source").asText()).isEqualTo(source);
        return session;
    }

    private List<Map<String, Object>> lookups(Map<String, Object> request) {
        return jdbc.queryForList("SELECT permission_code, business_id, actor_id, metadata::text AS metadata FROM audit_events"
                + " WHERE event_name = 'customer.account.viewed' AND idempotency_key = ?", request.get("idempotency_key"));
    }

    // ── 夹具：门票 ─────────────────────────────────────────────────────────────────

    /** 不挂单一酒吧、已发布的门票，每张 100.00 元、people 人份、每人 1 次。 */
    private String ticketType(int people) {
        String type = "gst_tt_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, weekday_price_cent, weekend_price_cent, holiday_price_cent,"
                + " stock_required, status, validity_days, refundable, created_at, updated_at)"
                + " VALUES (?, ?, 'flat', 10000, 10000, 10000, FALSE, 'published', 7, TRUE, now(), now())", type, "开台来源测试票" + seq + s);
        String template = "gst_et_" + seq + "_" + s;
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, entitlement_kind,"
                + " consumption_window, merchant_id, created_at, updated_at) VALUES (?, ?, 'ticket', 1, 10000, 'active', 'virtual', 'per_use', ?, now(), now())",
                template, "开台来源测试权益" + seq + s, bar);
        jdbc.update("INSERT INTO ticket_type_entitlements (id, ticket_type_id, entitlement_template_id, quantity, total_times, num_people,"
                + " value_amount_cent, component_price_cent, created_at, updated_at) VALUES (?, ?, ?, 1, 1, ?, 10000, 10000, now(), now())",
                "gst_b_" + seq + "_" + s, type, template, people);
        TicketSalesContractTestFixtures.approvedPublished(jdbc, json, type, project, null);
        return type;
    }

    /** 美团卖出 1 张、回流出票；返回本地订单号。 */
    private String meituan(String type, String buyerPhone) throws Exception {
        jdbc.update("UPDATE terminal_capability_switches SET enabled = TRUE WHERE capability_code = 'integration.ticket_channel.sync'");
        RequestPostProcessor integrator = web.staff("usr_gst_int_" + s, "platform_admin", project, null, "integration.channel_store_map.manage",
                "integration.order_sync.manage", "ticket.order.create", "finance.payment_intent.create", "finance.payment.register", "ticket.ticket.issue");
        String provider = "gst-mt-" + s;
        ok(send(integrator, "/api/v1/integration/channel-store-maps", Map.of("idempotency_key", key("store"), "provider_code", provider,
                "channel", "meituan", "external_store_id", "gst-store-" + s, "merchant_id", bar)));
        ok(send(integrator, "/api/v1/integration/channel-ticket-type-maps", Map.of("idempotency_key", key("map"), "provider_code", provider,
                "channel", "meituan", "external_product_id", "gst-prd-" + s, "ticket_type_id", type)));
        Map<String, Object> body = new LinkedHashMap<>(Map.of("idempotency_key", key("sync"), "provider_code", provider, "business_type", "ticket",
                "sync_type", "order", "external_business_id", "gst-order-" + s, "status", "received", "amount_cent", 10000, "currency", "CNY",
                "channel", "meituan"));
        body.put("external_channel_order_id", "gst-ord-" + s);
        body.put("provider_payload", Map.of("external_store_id", "gst-store-" + s, "external_product_id", "gst-prd-" + s, "quantity", 1,
                "buyer_phone", buyerPhone));
        JsonNode sync = ok(send(integrator, "/api/v1/integration/order-syncs", body));
        assertThat(sync.path("status").asText()).as(sync.toString()).isEqualTo("synced");
        return sync.path("provider_payload").path("local_ticket_order_id").asText();
    }

    /** 一体机售票：客人手机号当场核验（核验用替身），还没注册的不归会员。 */
    private String kiosk(String type, String buyerPhone) throws Exception {
        String kiosk = "gst_kiosk_" + s;
        jdbc.update("INSERT INTO terminal_devices (id, device_id, device_code, terminal_type, binding_scope, kiosk_mode, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'kiosk', 'venue', 'ticketing', 'bound', now(), now())", kiosk, kiosk, kiosk);
        jdbc.update("INSERT INTO terminal_capability_switches (id, terminal_type, capability_code, scope_type, scope_id, enabled, reason, created_at,"
                + " updated_at) VALUES (?, 'kiosk', 'ticketing', 'device', ?, TRUE, '开启本机售票', now(), now())", "tcs_" + kiosk, kiosk);
        RequestPostProcessor atKiosk = request -> {
            MockHttpServletRequest actual = seller.postProcessRequest(request);
            actual.removeHeader("X-Terminal-Type");
            actual.addHeader("X-Terminal-Type", "kiosk");
            actual.addHeader("X-Device-Id", kiosk);
            return actual;
        };
        String key = key("kiosk");
        return payAndIssue(key, ok(send(atKiosk, ORDERS, Map.of("idempotency_key", key, "ticket_type_id", type, "quantity", 1,
                "sales_channel", "kiosk", "buyer_phone", buyerPhone, "sms_code", "123456", "operator_note", "客人到店补票"))));
    }

    /** 售票员收现金、确认收款、出票；返回订单号。 */
    private String payAndIssue(String key, JsonNode order) throws Exception {
        String id = order.path("id").asText();
        String intent = ok(send(seller, ORDERS + "/" + id + "/pay-intents", Map.of("idempotency_key", key + "-intent", "business_order_type",
                "ticket_order", "business_order_id", id, "amount_cent", order.path("amount_cent").asLong(), "currency", "CNY", "channel", "cash")))
                .path("id").asText();
        ok(send(seller, ORDERS + "/" + id + "/confirm-payment", Map.of("idempotency_key", key + "-confirm", "payment_intent_id", intent)));
        ok(send(seller, ORDERS + "/" + id + "/issue", Map.of("idempotency_key", key + "-issue", "reason", "客人购票")));
        return id;
    }

    private List<String> tickets(String order) {
        return jdbc.queryForList("SELECT id FROM ticket_instances WHERE order_id = ? ORDER BY seq_in_order", String.class, order);
    }

    /** 甲把这一人份送给乙，乙领取。 */
    private void transfer(String ticket, int slot) throws Exception {
        JsonNode sent = ok(mockMvc.perform(customerPost("/api/v1/customer/ticket-transfers", jia, Map.of("idempotency_key", key("give"),
                "parent_ticket_id", ticket, "slot_index", slot, "channel", "link"))).andReturn().getResponse());
        ok(mockMvc.perform(customerPost("/api/v1/customer/ticket-transfers/" + sent.path("id").asText() + "/claim", yi,
                Map.of("idempotency_key", key("claim"), "claim_code", sent.path("claim_code").asText()))).andReturn().getResponse());
    }

    /** 持有人在客人端出示动态码，验票员扫码入场；返回核销编号。 */
    private String admit(String ticket, int slot, String holder) throws Exception {
        String entitlement = jdbc.queryForObject("SELECT id FROM issued_entitlements WHERE parent_ticket_id = ? AND slot_index = ?", String.class, ticket, slot);
        return verify(ok(mockMvc.perform(get("/api/v1/customer/tickets/" + entitlement + "/qr").header("X-Terminal-Type", "miniapp")
                .header("X-Customer-Token", "tok_" + holder)).andReturn().getResponse()));
    }

    /** 没注册的客人由验票员代出码入场；返回核销编号。 */
    private String admitForGuest(String order) throws Exception {
        String entitlement = jdbc.queryForObject("SELECT id FROM issued_entitlements WHERE order_id = ?", String.class, order);
        return verify(ok(mockMvc.perform(get("/api/v1/ticketing/tickets/" + entitlement + "/credential").with(gate)).andReturn().getResponse()));
    }

    private String verify(JsonNode credential) throws Exception {
        JsonNode result = ok(send(gate, "/api/v1/ticketing/verifications", Map.of("idempotency_key", key("verify"), "credential_type", "qr",
                "credential_payload", credential.path("credential_token").asText(), "device_id", device, "point_id", "gst_gate_" + s,
                "business_context", Map.of("scenario", "ticket_checkin", "staff_id", "gate"))));
        assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("success");
        return result.path("id").asText();
    }

    /** 核销时刻改到本酒吧本营业日起点后 1 分钟。 */
    private void today(String verification) {
        at(verification, Duration.ofMinutes(1));
    }

    private void at(String verification, Duration afterDayStart) {
        Instant start = days.start(null, bar, days.businessDate(null, bar, Instant.now()));
        assertThat(jdbc.update("UPDATE ticket_verifications SET created_at = ? WHERE id = ?", Timestamp.from(start.plus(afterDayStart)), verification))
                .as("核销记录").isEqualTo(1);
    }

    private String phone(int n) {
        return "13" + n + String.format("%08d", Math.floorMod(s.hashCode(), 100_000_000));
    }

    private void member(String id, String phone) {
        Instant now = Instant.now();
        customers.saveCustomer(new CustomerRecord(id, phone, "***", "active", null, now, now, now));
        customers.saveSession(new CustomerSessionRecord("sess_" + id, id, "tok_" + id, "miniapp", now, now.plusSeconds(3600), "active"));
    }

    // ── 夹具：请求 ─────────────────────────────────────────────────────────────────

    private String key(String tag) {
        return "gst-" + tag + "-" + (++seq) + "-" + s;
    }

    private MockHttpServletRequestBuilder customerPost(String path, String customer, Map<String, Object> body) throws Exception {
        return post(path).header("X-Terminal-Type", "miniapp").header("X-Customer-Token", "tok_" + customer)
                .header("Idempotency-Key", body.get("idempotency_key")).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body));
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
        assertThat(json.readTree(text).path("detail_code").asText()).as(text).isEqualTo(detailCode);
    }
}
