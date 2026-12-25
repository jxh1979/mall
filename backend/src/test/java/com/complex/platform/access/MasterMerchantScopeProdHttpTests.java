package com.complex.platform.access;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.bar.BarPayrollRequests;
import com.complex.platform.common.crypto.BlindIndex;
import com.complex.platform.finance.MerchantFeeScheduleFixture;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.complex.platform.ticketing.IssuedEntitlementRecord;
import com.complex.platform.ticketing.TicketCodeFixture;
import com.complex.platform.ticketing.TicketOrderRecord;
import com.complex.platform.ticketing.TicketingRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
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
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批第 490、594、1129、1055 条（第十八批裁决 71「既然是最高权限，不应该什么都能看到吗？」；BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，
 * 不需要经过任何审批」；BSM:707「第④类看不到别的商户和别的项目的数据，不约束持授权 U 盘密钥的最高权限」）：最高权限不挂商户，凡按商户范围取数的查询都看全部商户；
 * 商户员工只看本家，不挂商户的员工与外部人员照旧被拒。平台侧代办的订单、订台、班次、赠饮往来、存酒与供应商单据，归到所属商户（BSM:1933）。
 * prod 档、真实网页登录；甲乙两个综合体各一家酒吧、一家游乐商户。回滚：最高权限登录落下的账号会撞别的登录用例。
 */
@AutoConfigureMockMvc
@ActiveProfiles("prod")
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}",
        "complex.database.credential-separation.enforced=false",
        "ticket.credential.signing.secret=prod-test-ticket-signing-secret-32-bytes-minimum",
        "bar.invitation.signing.secret=prod-test-bar-invitation-signing-secret-32-bytes-minimum",
        "compliance.wecom.webhook.signing.secret=prod-test-wecom-webhook-signing-secret-32-bytes-minimum",
        "keyvault.keys.pii=prod-test-pii-keyvault-secret-32-bytes-minimum",
        "keyvault.keys.pii-index=prod-test-pii-index-blind-secret-32-bytes-minimum"
})
@Transactional
class MasterMerchantScopeProdHttpTests {

    /** 没有后台页面的查询接口：只有最高权限、平台管理员与商户员工读得到。 */
    private static final List<String> WITHOUT_PAGE = List.of(
            "/api/v1/amusement/device-statuses", "/api/v1/amusement/entitlement-sessions",
            "/api/v1/amusement/projects/without-device-registry", "/api/v1/amusement/projects/without-space",
            "/api/v1/amusement/queue-entries", "/api/v1/amusement/reservations", "/api/v1/amusement/safety-notices",
            "/api/v1/bar/entitlement-redemptions", "/api/v1/bar/production-tickets", "/api/v1/bar/tables/availability",
            "/api/v1/bar/tables/without-space",
            "/api/v1/inventory/cost-ledger?size=200", "/api/v1/inventory/stock-batches", "/api/v1/inventory/saved-bottles/handovers",
            "/api/v1/inventory/supplier-qualifications", "/api/v1/inventory/supplier-reconciliations",
            "/api/v1/inventory/supplier-settlement-methods");
    private static final List<String> WITH_PAGE = List.of(
            "/api/v1/amusement/projects/{ride}/capacity-config", "/api/v1/amusement/projects/{ride}/entitlements",
            "/api/v1/amusement/projects/{ride}/open-eligibility",
            "/api/v1/bar/catalog/products?bar_id={bar}", "/api/v1/bar/tables/space-options?bar_id={bar}",
            "/api/v1/inventory/risk-alerts", "/api/v1/inventory/suppliers", "/api/v1/inventory/trace-codes",
            "/api/v1/merchant-billing/bills",
            "/api/v1/vouchers/definitions?page_size=200", "/api/v1/vouchers/funding-entities", "/api/v1/vouchers/instances",
            "/api/v1/vouchers/overview", "/api/v1/vouchers/redemptions");
    /** 甲乙两家都有数据的清单，五个域都有。 */
    private static final List<String> FILLED = List.of(
            "/api/v1/amusement/safety-notices", "/api/v1/amusement/projects/without-space", "/api/v1/bar/tables/availability",
            "/api/v1/inventory/suppliers", "/api/v1/inventory/stock-batches", "/api/v1/inventory/cost-ledger?size=200",
            "/api/v1/vouchers/definitions?page_size=200", "/api/v1/merchant-billing/bills");
    /** 上面各接口的权限码。 */
    private static final String[] CODES = {"amusement.device_status.view", "amusement.entitlement_session.view", "amusement.session.manage",
            "amusement.capacity_config.manage", "amusement.project_entitlement.manage", "amusement.safety_inspection.view",
            "amusement.queue.view", "amusement.reservation.view", "amusement.safety_notice.view", "amusement.safety_notice.manage",
            "bar.product.view", "bar.entitlement.read", "bar.production_ticket.view", "bar.table.manage", "bar.reservation.view",
            "bar.table_session.create", "bar.order.create", "finance.payment.register",
            "inventory.cost.view", "inventory.risk_alert.view", "bar.saved_bottle.manage", "inventory.stock.view",
            "inventory.supplier.qualification.manage", "inventory.supplier.reconcile", "inventory.supplier.settlement.manage",
            "inventory.supplier.view", "inventory.supplier.manage", "inventory.trace_code.view", "inventory.stock.batch.manage",
            "inventory.stock.move", "merchant.billing.view", "customer.voucher.view", "customer.voucher.manage"};
    private static final long DRINK = 4_200L;
    private static final String GUEST = "13600000000";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private TicketingRepository ticketing;
    @Autowired private BlindIndex blindIndex;

    private final String s = Long.toString(System.nanoTime());
    private WebLoginFixture web;
    private Side a;
    private Side b;
    private int seq;

    /** 一个综合体：一家酒吧（一个包厢、一款干红、一个库位、一种物料）与一家游乐商户（一个没挂铺位的项目）；tag 写进每条编号和名称。 */
    private record Side(String tag, String project, String bar, String table, String wine, String shelf, String item, String park, String ride) {
        String url(String path) {
            return path.replace("{ride}", ride).replace("{bar}", bar);
        }
    }

    @BeforeEach
    void seed() throws Exception {
        web = new WebLoginFixture(mockMvc, jdbc);
        a = side("a");
        b = side("b");
    }

    static Stream<String> lists() {
        return Stream.concat(WITH_PAGE.stream(), WITHOUT_PAGE.stream());
    }

    @ParameterizedTest
    @MethodSource("lists")
    void theMasterReadsEveryMerchantScopedList(String path) throws Exception {
        ok(read(web.master(), a.url(path)));
    }

    /** 安全告知、供应商、批次、入库流水、券、账单都由各家员工或平台财务经接口录入。 */
    @Test
    void theMasterSeesBothMerchantsInEveryDomain() throws Exception {
        fill(a);
        fill(b);
        RequestPostProcessor master = web.master();
        for (String path : FILLED) {
            assertThat(ok(read(master, path)).toString()).as(path).contains(a.tag(), b.tag());
        }
    }

    @Test
    void merchantStaffSeeOnlyTheirOwnMerchant() throws Exception {
        fill(a);
        fill(b);
        RequestPostProcessor rider = parkStaff(a);
        RequestPostProcessor bartender = barStaff(a);
        for (String path : lists().toList()) {
            RequestPostProcessor who = path.contains("/amusement/") ? rider : bartender;
            assertThat(ok(read(who, a.url(path))).toString()).as(path).doesNotContain(b.tag());
            if (FILLED.contains(path)) {
                assertThat(ok(read(who, path)).toString()).as(path).contains(a.tag());
            }
        }
        rejected(read(rider, b.url("/api/v1/amusement/projects/{ride}/entitlements")), "CROSS_MERCHANT_FORBIDDEN");
    }

    /** 不挂商户的普通员工与外部人员：给了权限码也读不了没有页面的查询接口。 */
    @ParameterizedTest
    @ValueSource(strings = {"staff", "outsourced_vendor"})
    void peopleWithoutAMerchantAreStillRefused(String accountType) throws Exception {
        RequestPostProcessor who = web.staff("usr_mms_" + accountType + "_" + s, accountType, a.project(), null, CODES);
        for (String path : WITHOUT_PAGE) {
            rejected(read(who, path), "MERCHANT_SCOPE_REQUIRED");
        }
    }

    /** 第 490 条：「项目绑定权益」页与「已存档内容」页读的是同一接口。 */
    @Test
    void theMasterReadsTheEntitlementsOfAnyRide() throws Exception {
        RequestPostProcessor master = web.master();
        for (Side side : List.of(a, b)) {
            String path = side.url("/api/v1/amusement/projects/{ride}/entitlements");
            ok(read(master, path));
            ok(read(master, path + "?include_archived=true"));
        }
    }

    /** 第 1055 条：甲吧开台后，平台侧给这台代下的单，甲吧收银开得了账单、收得了款；乙吧收银碰不到。 */
    @ParameterizedTest
    @ValueSource(strings = {"最高权限", "平台管理员"})
    void aBarBillsTheOrderPlacedForItsTable(String who) throws Exception {
        ok(send(barStaff(a), "/api/v1/bar/table-sessions", Map.of("bar_id", a.bar(), "table_id", a.table(), "guest_count", 2)));
        String order = ok(send(platform(who), "/api/v1/bar/orders", Map.of("bar_id", a.bar(), "table_id", a.table(),
                "items", List.of(Map.of("product_id", a.wine(), "quantity", 2))))).path("id").asText();

        rejected(send(barStaff(b), "/api/v1/bar/orders/" + order + "/bill", Map.of()), "CROSS_MERCHANT_FORBIDDEN");
        String bill = ok(send(barStaff(a), "/api/v1/bar/orders/" + order + "/bill", Map.of())).path("id").asText();
        assertThat(ok(send(barStaff(a), "/api/v1/bar/bills/" + bill + "/settle", Map.of("payment_id", "mms_pay_" + s,
                "settlement_amount_cent", 20_000, "payment_channel", "cash"))).path("settlement_status").asText()).isEqualTo("settled");
        assertThat(jdbc.queryForObject("SELECT merchant_id FROM bar_orders WHERE id = ?", String.class, order)).isEqualTo(a.bar());
    }

    @ParameterizedTest
    @ValueSource(strings = {"最高权限", "平台管理员"})
    void aBarSeesTheReservationMadeForIt(String who) throws Exception {
        Instant arrival = Instant.now().plus(Duration.ofHours(1));
        String reservation = ok(send(platform(who), "/api/v1/bar/reservations", Map.of("bar_id", a.bar(), "table_id", a.table(),
                "reservation_time", arrival.toString(), "latest_arrival_at", arrival.plus(Duration.ofHours(1)).toString(), "guest_count", 2,
                "customer_phone", GUEST))).path("id").asText();

        assertThat(ok(read(barStaff(a), "/api/v1/bar/reservations")).toString()).contains(reservation);
        assertThat(ok(read(barStaff(b), "/api/v1/bar/reservations")).toString()).doesNotContain(reservation);
    }

    @ParameterizedTest
    @ValueSource(strings = {"最高权限", "平台管理员"})
    void aShiftOpenedForABarBelongsToIt(String who) throws Exception {
        String shift = ok(send(platform(who), "/api/v1/bar/shifts/open", Map.of("bar_id", a.bar(), "cashier_user_id", "usr_mms_cashier_" + s,
                "opening_cash_cent", 50_000))).path("id").asText();

        assertThat(jdbc.queryForObject("SELECT merchant_id FROM bar_shifts WHERE id = ?", String.class, shift)).isEqualTo(a.bar());
    }

    /** 第 568 条：平台侧替甲吧登记的存酒，甲吧查得到、取得出；乙吧查不到。 */
    @ParameterizedTest
    @ValueSource(strings = {"最高权限", "平台管理员"})
    void aBarHandsOutTheBottleRegisteredForIt(String who) throws Exception {
        smsCode("deposit");
        String bottle = ok(send(platform(who), "/api/v1/inventory/saved-bottles", Map.of("bar_id", a.bar(), "items",
                List.of(Map.of("item_id", a.item(), "quantity", 1, "bottle_name", "寄存干红", "unit", "瓶")), "bottle_label_value", "L" + s,
                "customer_phone", GUEST, "customer_name_or_nickname", "散客", "registration_photo_refs", List.of("photo"), "manual_note", "吧台代登记",
                "verification_code", "000000"))).path("id").asText();

        assertThat(ok(read(barStaff(a), "/api/v1/inventory/saved-bottles")).toString()).contains(bottle);
        assertThat(ok(read(barStaff(b), "/api/v1/inventory/saved-bottles")).toString()).doesNotContain(bottle);
        smsCode("claim");
        ok(send(barStaff(a), "/api/v1/inventory/saved-bottles/" + bottle + "/claim", Map.of("claim_items", List.of(Map.of("quantity", 1)),
                "bottle_label_value", "L" + s, "verification_code", "000000")));
        assertThat(jdbc.queryForObject("SELECT status FROM saved_bottles WHERE id = ?", String.class, bottle)).isEqualTo("claimed");
    }

    /** 第 568 条：平台侧替乙吧登记的供应商资质、结算方式、对账单跟供应商走，批次、风险预警跟货物走，乙吧看得到；批次记在库位所在的综合体。 */
    @ParameterizedTest
    @ValueSource(strings = {"最高权限", "平台管理员"})
    void suppliesPapersBelongToTheirOwner(String who) throws Exception {
        RequestPostProcessor platform = platform(who);
        RequestPostProcessor owner = barStaff(b);
        String supplier = ok(send(owner, "/api/v1/inventory/suppliers", Map.of("supplier_name", "乙吧供应商" + s))).path("id").asText();
        jdbc.update("UPDATE inventory_items SET min_quantity = 10 WHERE id = ?", b.item());
        Map<String, String> made = new LinkedHashMap<>();
        made.put("/api/v1/inventory/supplier-qualifications", ok(send(platform, "/api/v1/inventory/supplier-qualifications", Map.of("supplier_id", supplier,
                "qualification_type", "business_license", "qualification_no", "Q" + s))).path("id").asText());
        made.put("/api/v1/inventory/supplier-settlement-methods", ok(send(platform, "/api/v1/inventory/supplier-settlement-methods", Map.of(
                "supplier_id", supplier, "settlement_method", "monthly"))).path("id").asText());
        made.put("/api/v1/inventory/supplier-reconciliations", ok(send(platform, "/api/v1/inventory/supplier-reconciliations", Map.of(
                "supplier_id", supplier, "period_start", "2026-06-01", "period_end", "2026-06-30", "expected_amount_cent", 100,
                "actual_amount_cent", 100, "status", "matched"))).path("id").asText());
        made.put("/api/v1/inventory/stock-batches", ok(send(platform, "/api/v1/inventory/stock-batches", Map.of("item_id", b.item(),
                "location_id", b.shelf(), "batch_no", "P" + s, "supplier_id", supplier, "quantity", 2))).path("id").asText());
        ok(send(owner, "/api/v1/inventory/stock-in", Map.of("source_type", "initial", "warehouse_id", b.shelf(),
                "items", List.of(Map.of("item_id", b.item(), "quantity", 2)))));
        JsonNode scanned = ok(send(platform, "/api/v1/inventory/risk-alerts/scan", Map.of()));
        for (JsonNode alert : scanned.path("alerts")) {
            if (b.item().equals(alert.path("item_id").asText())) {
                made.put("/api/v1/inventory/risk-alerts", alert.path("id").asText());
            }
        }
        assertThat(made).as("五类单据都建成，乙吧物料低于安全库存有预警").hasSize(5);
        for (Map.Entry<String, String> paper : made.entrySet()) {
            assertThat(ok(read(owner, paper.getKey())).toString()).as(paper.getKey()).contains(paper.getValue());
            assertThat(ok(read(barStaff(a), paper.getKey())).toString()).as(paper.getKey()).doesNotContain(paper.getValue());
        }
        assertThat(jdbc.queryForObject("SELECT project_id FROM inventory_stock_batches WHERE id = ?", String.class, made.get("/api/v1/inventory/stock-batches")))
                .isEqualTo(b.project());
    }

    /** 通票赠饮由最高权限核销：平台应付给酒吧的 42 元记在这家酒吧和它的综合体名下。 */
    @Test
    void theDrinkPayableBelongsToTheBarThatServedIt() throws Exception {
        String verification = verifyDrink(web.master());

        assertThat(jdbc.queryForList("SELECT merchant_id, project_id, amount_cent FROM ar_ap_items WHERE source_type = 'pass_drink_settlement'"
                + " AND source_id = ?", verification))
                .containsExactly(Map.of("merchant_id", a.bar(), "project_id", a.project(), "amount_cent", DRINK));
    }

    // ---------- 造数 ----------

    /** prod 档存酒按平台发码核验：先照发码留存的形状落一条已发出、未用的码（库里只存手机号与「编号:验证码」盲索引）。 */
    private void smsCode(String scene) {
        String id = "otp_mms_" + ++seq + "_" + s;
        jdbc.update("INSERT INTO customer_otp_codes (id, phone_index, scene, code_hash, expires_at, send_status, created_at)"
                + " VALUES (?, ?, ?, ?, now() + interval '5 minutes', 'sent', now())", id, blindIndex.hash(GUEST), "inventory.saved_bottle." + scene,
                blindIndex.hash(id + ":000000"));
    }

    private Side side(String letter) throws Exception {
        String tag = letter + s;
        Side side = new Side(tag, "mms_prj_" + tag, "mms_bar_" + tag, "mms_tbl_" + tag, "mms_wine_" + tag, "mms_shelf_" + tag, "mms_item_" + tag,
                "mms_park_" + tag, "mms_ride_" + tag);
        String company = "mms_be_" + tag;
        String space = "mms_space_" + tag;
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                side.project(), "范围综合体" + tag);
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,?,'management_company','active',now(),now())",
                company, "范围经营主体" + tag);
        jdbc.update("INSERT INTO business_entity_projects(business_entity_id,project_id) VALUES(?,?)", company, side.project());
        for (Map.Entry<String, String> merchant : Map.of(side.bar(), "bar", side.park(), "amusement").entrySet()) {
            jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,contract_entity_id,settlement_entity_id,project_id,status,created_at,updated_at)"
                    + " VALUES(?,?,?,?,?,?,?,'active',now(),now())", merchant.getKey(), "范围商户" + merchant.getKey(), merchant.getValue(), company, company,
                    company, side.project());
        }
        jdbc.update("INSERT INTO spaces(id,project_id,merchant_id,space_name,space_type,area_square_meter,status,created_at,updated_at)"
                + " VALUES(?,?,?,'包厢区','unit',20,'active',now(),now())", space, side.project(), side.bar());
        jdbc.update("INSERT INTO bar_tables(id,bar_id,merchant_id,table_code,table_name,table_type,capacity,allowed_pass_free_guest_count,"
                + "min_consumption_cent,currency,status,created_at,updated_at,space_id) VALUES(?,?,?,?,'包厢','vip',4,4,0,'CNY','active',now(),now(),?)",
                side.table(), side.bar(), side.bar(), "M" + tag, space);
        jdbc.update("INSERT INTO bar_products (id, bar_id, merchant_id, product_name, product_type, price_cent, currency, stock_location_id,"
                + " stock_deduction_required, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, '干红', 'beverage', 10000, 'CNY', 'default', FALSE, 'active', now(), now())", side.wine(), side.bar(), side.bar());
        // 包厢开账单要有该营业日已批准的收费规则（服务费率取 0，账单金额即消费额）。
        jdbc.update("""
                INSERT INTO bar_payroll_rules(id, rule_kind, project_id, merchant_id, effective_from, version, rule_json, reason, status,
                    platform_company_id, created_by)
                VALUES (?, 'charge', ?, NULL, DATE '2020-01-01', 'V0.01', ?::jsonb, '服务费 0', 'approved', ?, 'usr_mms')
                """, "bpr_mms_" + tag, side.project(),
                json.writeValueAsString(new BarPayrollRequests.RuleValues(0, 0, 2000, null, null, null, List.of())), company);
        jdbc.update("INSERT INTO warehouses(id,project_id,warehouse_type,name,status,merchant_id) VALUES(?,?,'bar',?,'active',?)",
                "mms_wh_" + tag, side.project(), "范围库房" + tag, side.bar());
        jdbc.update("INSERT INTO warehouse_locations(id,warehouse_id) VALUES(?,?)", side.shelf(), "mms_wh_" + tag);
        jdbc.update("INSERT INTO inventory_items(id,item_name,item_type,unit,min_quantity,status,merchant_id,created_at,updated_at)"
                + " VALUES(?,?,'liquor','瓶',0,'active',?,now(),now())", side.item(), "范围酒水" + tag, side.bar());
        jdbc.update("INSERT INTO amusement_projects (id, project_name, capacity, open_status, merchant_id, created_at, updated_at)"
                + " VALUES (?, ?, 10, 'open', ?, now(), now())", side.ride(), "范围游乐项目" + tag, side.park());
        return side;
    }

    /** 这一边的安全告知、供应商、批次、入库、券由本家员工录，费用账单由平台财务开。 */
    private void fill(Side side) throws Exception {
        String tag = side.tag();
        RequestPostProcessor staff = barStaff(side);
        ok(send(parkStaff(side), "/api/v1/amusement/safety-notices", Map.of("project_id", side.ride(), "notice_type", "safety_notice",
                "title", "乘坐须知" + tag, "content_version", "v1", "content_text", "乘坐前请系好安全带", "status", "active")));
        String supplier = ok(send(staff, "/api/v1/inventory/suppliers", Map.of("supplier_name", "范围供应商" + tag))).path("id").asText();
        ok(send(staff, "/api/v1/inventory/stock-batches", Map.of("item_id", side.item(), "location_id", side.shelf(), "batch_no", "B" + tag,
                "supplier_id", supplier, "quantity", 2)));
        ok(send(staff, "/api/v1/inventory/stock-in", Map.of("source_type", "initial", "warehouse_id", side.shelf(),
                "items", List.of(Map.of("item_id", side.item(), "quantity", 2, "unit_cost_cent", 3_000)))));
        ok(send(staff, "/api/v1/vouchers/definitions", Map.of("name", "满减券" + tag, "voucher_kind", "merchant_discount",
                "redeem_method", "in_store_staff", "settlement_mode", "none", "merchant_id", side.bar(), "face_value_cent", 1_000, "valid_days", 30)));
        String item = "mms_arap_" + tag;
        jdbc.update("INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,merchant_id,source_type,source_id,amount_cent,paid_amount_cent,"
                + "unpaid_amount_cent,currency,due_date,accounting_period,status,created_at,updated_at)"
                + " VALUES(?,?,'receivable',?,?,'other_fee',?,8800,0,8800,'CNY',DATE '2026-07-05','2026-06','pending_collection',now(),now())",
                item, item, side.bar(), side.bar(), item);
        ok(send(web.staff("usr_mms_fin_" + s, "platform_admin", a.project(), null, "merchant.billing.manage"), "/api/v1/merchant-billing/bills",
                Map.of("merchant_id", side.bar(), "ar_ap_item_id", item, "bill_period_start", "2026-06-01", "bill_period_end", "2026-06-30",
                        "due_date", "2026-07-05", "total_amount_cent", 8_800, "source_type", "ar_ap", "source_id", item,
                        "lines", List.of(Map.of("fee_type", "other", "description", "六月杂费", "amount_cent", 8_800)))));
    }

    private RequestPostProcessor barStaff(Side side) throws Exception {
        return web.staff("usr_mms_bar_" + side.tag(), "staff", side.project(), side.bar(), CODES);
    }

    private RequestPostProcessor parkStaff(Side side) throws Exception {
        return web.staff("usr_mms_park_" + side.tag(), "staff", side.project(), side.park(), CODES);
    }

    private RequestPostProcessor platform(String who) throws Exception {
        return "最高权限".equals(who) ? web.master() : web.staff("usr_mms_adm_" + s, "platform_admin", a.project(), null,
                "bar.order.create", "bar.reservation.create", "bar.shift.manage", "bar.saved_bottle.manage",
                "inventory.supplier.qualification.manage", "inventory.supplier.settlement.manage", "inventory.supplier.reconcile",
                "inventory.stock.batch.manage", "inventory.risk.scan");
    }

    /**
     * who 在甲吧核销终端核销一杯通票赠饮，返回核销编号：赠饮商品不扣库存、内部结算价 42 元，同票同人已进场（同 DividendBarExtraRevenueProdHttpTests）。
     */
    private String verifyDrink(RequestPostProcessor who) throws Exception {
        MerchantFeeScheduleFixture.seed(jdbc, a.project());
        InternalPayDayFixtures.seed(jdbc);
        String device = "mms_dev_" + s;
        String product = "mms_drink_" + s;
        String sku = "mms_sku_" + s;
        jdbc.update("INSERT INTO terminal_devices (id, device_id, device_code, terminal_type, binding_scope, status, merchant_id, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'kiosk', 'venue', 'bound', ?, now(), now())", device, "d-" + device, "DC-" + device, a.bar());
        jdbc.update("INSERT INTO bar_products (id, bar_id, merchant_id, product_name, product_type, price_cent, currency, stock_location_id,"
                + " stock_deduction_required, status, internal_settlement_price_cent, catalog_item_code, created_at, updated_at)"
                + " VALUES (?, ?, ?, '莫吉托', 'beverage', 5000, 'CNY', 'default', FALSE, 'active', ?, ?, now(), now())",
                product, a.bar(), a.bar(), DRINK, sku);
        jdbc.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, updated_by,"
                + " created_at, updated_at) VALUES (?, ?, ?, 'beverage', '莫吉托', ?, 'active', FALSE, 'seed_mms', now(), now())", sku, sku, a.bar(), DRINK);
        String code = "mms-gift-" + s;
        String entry = "mms-entry-" + s;
        String type = "tt_" + code;
        String ticket = "ti_" + code;
        Instant now = Instant.now();
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, stock_required, status, created_at, updated_at)"
                + " VALUES (?, '赠饮通票', 'fixed', FALSE, 'active', now(), now())", type);
        ticketing.saveTicketOrder(new TicketOrderRecord("order_" + code, "ON-" + code, "cust_" + code, type, null, 1,
                LocalDate.parse("2026-06-18"), "web", null, 0L, null, 0L, 0L, "CNY", "paid", "issued", "created", now, now, null, null, null));
        jdbc.update("INSERT INTO ticket_instances (id, ticket_no, order_id, ticket_type_id, seq_in_order, num_people, total_times,"
                + " status, created_at, updated_at) VALUES (?, ?, ?, ?, 1, 1, 1, 'active', now(), now())", ticket, "T-" + code, "order_" + code, type);
        entitlement(code, type, "order_" + code, ticket, "gift_drink", product, 0, now);
        entitlement(entry, type, "order_" + code, ticket, "admission", null, 1, now);
        jdbc.update("INSERT INTO ticket_verifications (id, verification_no, entitlement_id, entitlement_code, credential_type,"
                + " credential_payload, device_id, point_id, status, source_type, created_at, merchant_id, verified_people)"
                + " VALUES (?, ?, ?, ?, 'qr', ?, ?, ?, 'success', 'android_terminal_online', ?, ?, 1)",
                "ver_" + entry, "V-" + entry, "ent_" + entry, entry, entry, device, a.bar(), Timestamp.from(now), a.bar());
        JsonNode verified = ok(send(who, "/api/v1/ticketing/verifications", Map.of("credential_type", "qr",
                "credential_payload", TicketCodeFixture.dynamic(jdbc, code, TicketCodeFixture.PROD_SECRET), "device_id", device, "point_id", a.bar(),
                "business_context", Map.of())));
        assertThat(verified.path("status").asText()).as("前置：核销成功").isEqualTo("success");
        return verified.path("id").asText();
    }

    /** 甲吧提供、可核 1 次的一条权益；used 为已核次数。 */
    private void entitlement(String code, String type, String order, String ticket, String kind, String product, int used, Instant now) {
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, bar_item_ref,"
                + " created_at, updated_at) VALUES (?, '通票权益', ?, 1, 0, 'active', ?, now(), now())", "et_" + code, kind, product);
        ticketing.saveIssuedEntitlement(new IssuedEntitlementRecord("ent_" + code, code, type, order, "et_" + code, kind,
                a.bar(), null, a.bar(), 1, used, 0L, "active", now.minusSeconds(60), now.plusSeconds(3600), now, now, 1, null,
                null, null, null, null, ticket, 1, null, null));
    }

    // ---------- 请求 ----------

    private MockHttpServletResponse read(RequestPostProcessor who, String path) throws Exception {
        return mockMvc.perform(get(path).with(who)).andReturn().getResponse();
    }

    private MockHttpServletResponse send(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        Map<String, Object> keyed = new LinkedHashMap<>(body);
        keyed.put("idempotency_key", "mms-" + ++seq + "-" + s);
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(keyed)))
                .andReturn().getResponse();
    }

    private JsonNode ok(MockHttpServletResponse response) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(200);
        return json.readTree(text).path("data");
    }

    private void rejected(MockHttpServletResponse response, String code) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(403);
        assertThat(json.readTree(text).path("detail_code").asText()).as(text).isEqualTo(code);
    }
}
