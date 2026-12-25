package com.complex.platform.ticketing;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.complex.platform.amusement.AmusementBusinessDayService;
import com.complex.platform.amusement.AmusementRepository;
import com.complex.platform.amusement.AmusementSessionLifecycleService;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.finance.gateway.PaymentGatewayRouter;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.settlement.SettlementExpiryJob;
import com.complex.platform.support.CustomerProjectSwitchRequests;
import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 第 1214 条（ENUM:148「以及当时尚未核销、对应门票或权益仍在有效期内，并且故障当天本人到场、在手机上完成现场登记的持票客人（登记时系统核对手机定位在综合体范围内）；
 * 没有登记的不延期，原票仍按原有效期使用」；BSM:800、801）：没入园的客人当天到场自己登记，票就延期；解除当天又入场的取消，以后用掉一次即收回。
 *
 * <p>prod 档、不开测试事务：下单付款、故障两岗确认与解除、登记、刷码核销、我的票都走真实 HTTP；支付渠道用替身。客人不留手机号的留库，留手机号的那一单收尾删掉。</p>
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
class ParkFaultArrivalProdHttpTests {

    private static final String NOT_ELIGIBLE = "PARK_FAULT_ARRIVAL_NOT_ELIGIBLE";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private AmusementRepository repository;
    @Autowired private AmusementSessionLifecycleService lifecycle;
    @Autowired private AmusementBusinessDayService days;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private CustomerRepository customers;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private SettlementExpiryJob expiryJob;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private MockMvc mockMvc;
    @MockitoBean private PaymentGatewayRouter gateway;

    private ParkFaultTicketFixture f;
    private CustomerTicketPaymentFixture shop;

    @BeforeEach
    void setUp() throws Exception {
        f = new ParkFaultTicketFixture(mockMvc, jdbc, json, customers, repository, lifecycle, days, reviews);
        businessDays.invalidate();
    }

    @AfterEach
    void tearDown() {
        f.close();
        if (shop != null) {
            // 订单与客人手机号按本类密钥加密，留库会让别的用例列订单时解不开。
            jdbc.update("UPDATE ticket_orders SET buyer_phone = NULL, buyer_phone_hash = NULL WHERE customer_id = ?", shop.customerId);
            jdbc.update("UPDATE customers SET phone = NULL, phone_hash = NULL WHERE id = ?", shop.customerId);
            jdbc.update("UPDATE ticket_types SET status = 'draft' WHERE id = ?", shop.ticketTypeId);
            jdbc.update("UPDATE projects SET status = 'suspended' WHERE id = ?", shop.projectId);
        }
    }

    // ───────── 登记 ─────────

    /** ① 真实下单付款出票，全园故障当天在范围内登记：我的票有效期变为登记时刻加 365 天。 */
    @Test
    void paidTicketRegisteredOnSiteLastsAnotherYear() throws Exception {
        shop = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        shop.stubGateway(gateway);
        f.locationRange(shop.projectId);
        String order = shop.createOrderId(1);
        String intent = CustomerTicketPaymentFixture.read(shop.startOnlinePayment(order, "wechat"), "$.data.payment_intent_id");
        shop.markPaid(intent);
        shop.confirmOnlinePayment(order, intent);
        Map<String, Object> ride = jdbc.queryForMap("SELECT id, parent_ticket_id FROM issued_entitlements WHERE order_id = ?", order);
        String ticket = (String) ride.get("parent_ticket_id");
        f.faultAt(shop.projectId);

        MvcResult registered = shop.customerPost("/api/v1/customer/my-tickets/" + ticket + "/fault-arrival", Map.of("idempotency_key", "pft-real-" + f.s,
                "latitude", ParkFaultTicketFixture.LATITUDE, "longitude", ParkFaultTicketFixture.LONGITUDE)).andReturn();
        assertThat(registered.getResponse().getStatus()).as(ParkFaultTicketFixture.text(registered)).isEqualTo(200);
        JsonNode mine = f.data(mockMvc.perform(get("/api/v1/customer/my-tickets").header("X-Terminal-Type", "miniapp").header("X-Customer-Token", shop.token))
                .andReturn()).path("items").path(0);
        assertThat(mine.path("id").asText()).isEqualTo(ride.get("id"));
        assertThat(Instant.parse(mine.path("valid_to").asText())).isEqualTo(registeredAt(ticket, 1).plus(365, ChronoUnit.DAYS));
    }

    /** ②③ 只延登记的那张；同一提交编号换了位置、换新提交编号再点，结果一样，只有一条记录。 */
    @Test
    void onlyTheRegisteredTicketIsExtendedAndRepeatsReturnTheSameResult() throws Exception {
        String a = f.customer();
        String ticket = f.ticket(a);
        String ride = f.wheel(ticket, 1);
        String drink = f.right(ticket, 1, "drink", f.barA, 1, "per_use");
        String other = f.wheel(f.ticket(a), 1);
        Instant untouched = f.validTo(other);
        f.fault();

        JsonNode first = f.data(f.registerAt(a, ticket, "pft-same-" + f.s, ParkFaultTicketFixture.LATITUDE, ParkFaultTicketFixture.LONGITUDE));
        assertThat(first.path("parent_ticket_id").asText()).isEqualTo(ticket);
        assertThat(first.path("shares").path(0).path("slot_index").asInt()).isEqualTo(1);
        Instant until = registeredAt(ticket, 1).plus(365, ChronoUnit.DAYS);
        assertThat(Instant.parse(first.path("shares").path(0).path("valid_to").asText())).isEqualTo(until);
        assertThat(List.of(f.validTo(ride), f.validTo(drink))).as("一次没用过的整份延").containsOnly(until);
        assertThat(f.validTo(other)).as("没登记的那张照原有效期").isEqualTo(untouched);

        assertThat(f.data(f.registerAt(a, ticket, "pft-same-" + f.s, 30.001, 120.001))).isEqualTo(first);
        assertThat(f.register(a, ticket)).isEqualTo(first);
        assertThat(items(ticket)).containsExactly("issued");
        assertThat(jdbc.queryForObject("SELECT item_count FROM amusement_fault_compensation_batches WHERE project_id = ?", Integer.class, f.complex)).isEqualTo(1);
    }

    /** ④ 没带定位、坐标不成立、在范围外、综合体没配范围：各报各的，票不变，留痕里没有坐标。 */
    @Test
    void locationMustBeKnownAndInsideTheComplex() throws Exception {
        String a = f.customer();
        String ticket = f.ticket(a);
        String ride = f.wheel(ticket, 1);
        Instant before = f.validTo(ride);
        f.fault();

        refused(f.registerAt(a, ticket, "pft-l1-" + f.s, null, null), 403, "CUSTOMER_LOCATION_REQUIRED", "没有取到手机定位，请打开定位权限后再登记");
        refused(f.registerAt(a, ticket, "pft-l2-" + f.s, 91.0, 120.0), 403, "CUSTOMER_LOCATION_REQUIRED", "没有取到手机定位，请打开定位权限后再登记");
        refused(f.registerAt(a, ticket, "pft-l3-" + f.s, 30.123456, 120.0), 403, "CUSTOMER_LOCATION_OUT_OF_RANGE", "您现在不在综合体范围内，请到现场后再登记");
        jdbc.update("DELETE FROM project_sensitive_operation_ranges WHERE project_id = ?", f.complex);
        refused(f.registerAt(a, ticket, "pft-l4-" + f.s, 30.123456, 120.0), 409, "PARK_FAULT_ARRIVAL_RANGE_MISSING",
                "本综合体还没设置定位范围，暂时不能登记，请找现场工作人员");
        assertThat(f.validTo(ride)).isEqualTo(before);
        assertThat(items(ticket)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE occurred_at > now() - interval '10 minutes' AND metadata::text LIKE '%30.123456%'",
                Integer.class)).as("坐标不进留痕").isZero();
    }

    /** ⑤ 别人的票不能登记。 */
    @Test
    void onlyTheHolderCanRegister() throws Exception {
        String ticket = f.ticket(f.customer());
        f.wheel(ticket, 1);
        f.fault();
        MvcResult stranger = f.registerAt(f.customer(), ticket, "pft-other-" + f.s, ParkFaultTicketFixture.LATITUDE, ParkFaultTicketFixture.LONGITUDE);
        assertThat(stranger.getResponse().getStatus() + f.code(stranger)).isEqualTo("403CUSTOMER_ORDER_FORBIDDEN");
    }

    /** ⑥⑦⑧ 当天解除后，解除前买的还能登记，解除后买的不能；故障跨夜没解除第二天还能登记，解除后的第二天不能；没有故障不能。 */
    @Test
    void faultDayRunsFromActivationToTheEndOfTheLiftDay() throws Exception {
        String a = f.customer();
        String early = ride(f.ticket(a));
        String next = ride(f.ticket(a));
        String afterwards = ride(f.ticket(a));
        notEligible(a, early, "今天没有全园故障");
        String fault = f.fault();
        f.rewind(1);
        f.register(a, early);
        f.lift(fault);
        f.register(a, next);
        String late = ride(f.ticket(a));
        jdbc.update("UPDATE ticket_instances SET created_at = now() WHERE id = ?", late);
        notEligible(a, late, "这张票是故障解除后买的");
        f.rewind(1);
        notEligible(a, afterwards, "今天没有全园故障");
    }

    /** ⑨ 当天已入园的不用登记，仍由两岗补偿；解除后才进楼的、没有游乐的、过期的、已经补偿过的、同伴那一场已经结束的各有原因。 */
    @Test
    void everyRefusalSaysWhy() throws Exception {
        String a = f.customer();
        String rode = f.ticket(a);
        String wheel = f.right(rode, 1, "amusement_pass", f.park, 2, "per_use");
        String barOnly = f.ticket(a);
        f.right(barOnly, 1, "drink", f.barA, 1, "per_use");
        String expired = f.ticket(a);
        jdbc.update("UPDATE issued_entitlements SET valid_to = now() - interval '1 day' WHERE id = ?", f.wheel(expired, 1));
        String checkedIn = f.ticket(a);
        String oldEntry = f.right(checkedIn, 1, "entry", null, 1, "per_use");
        f.wheel(checkedIn, 1);
        String b = f.customer();
        String pair = f.ticket(a, b);
        String partner = f.wheel(pair, 1);
        f.wheel(pair, 2);
        assertThat(f.admit(oldEntry, a)).isEqualTo("success");
        assertThat(f.admit(partner, a)).isEqualTo("success");
        f.rewind(1);
        String upstairs = f.ticket(a);
        String entry = f.right(upstairs, 1, "entry", null, 1, "per_use");
        f.wheel(upstairs, 1);
        assertThat(f.admit(wheel, a)).isEqualTo("success");

        String fault = f.fault();
        notEligible(a, rode, "今天已经入园，不用登记");
        notEligible(a, barOnly, "这张票没有还能用的游乐权益");
        notEligible(a, expired, "这张票已经过期");
        notEligible(a, checkedIn, "这张票没有还能用的游乐权益");
        notEligible(b, pair, "这张票已经过期");
        f.compensate(fault);
        assertThat(f.reissued(rode, 1, "amusement_pass")).as("已入园的照旧由补偿批次补发").isNotNull();
        f.rewind(1);
        notEligible(a, rode, "这次故障已经补偿过这张票");
        f.lift(fault);
        jdbc.update("UPDATE ticket_instances SET created_at = created_at - interval '1 day' WHERE id = ?", upstairs);
        assertThat(f.admit(entry, a)).isEqualTo("success");
        notEligible(a, upstairs, "故障解除后才到场入场，不再延期");
    }

    /** ⑩ 原有效期比新算的还晚：不缩短。 */
    @Test
    void laterOriginalExpiryIsNotShortened() throws Exception {
        String a = f.customer();
        String ticket = f.ticket(a);
        String ride = f.wheel(ticket, 1);
        jdbc.update("UPDATE issued_entitlements SET valid_to = date_trunc('milliseconds', now() + interval '500 days') WHERE id = ?", ride);
        Instant original = f.validTo(ride);
        f.fault();
        assertThat(Instant.parse(f.register(a, ticket).path("shares").path(0).path("valid_to").asText())).isEqualTo(original);
        assertThat(f.validTo(ride)).isEqualTo(original);
    }

    /** ⑪ 已进楼、进过酒吧、没入园的通票客人：只有游乐延期。⑫ 补偿有效期配成 30 天按 30 天。 */
    @Test
    void guestAlreadyInTheBuildingOnlyGetsTheRideExtended() throws Exception {
        f.data(f.head("/api/v1/amusement/compensation-policies/" + f.complex, Map.of("validity_days", 30, "min_days", 1, "max_days", 365)));
        String a = f.customer();
        String ticket = f.ticket(a);
        String entry = f.right(ticket, 1, "entry", null, 1, "per_use");
        String bar = f.right(ticket, 1, "entry", f.barA, 1, "per_use");
        String drink = f.right(ticket, 1, "drink", f.barA, 1, "per_use");
        String ride = f.wheel(ticket, 1);
        Instant original = f.validTo(drink);
        assertThat(f.admit(entry, a)).isEqualTo("success");
        assertThat(f.admit(bar, a)).isEqualTo("success");
        f.fault();
        f.register(a, ticket);
        assertThat(f.validTo(ride)).isEqualTo(registeredAt(ticket, 1).plus(30, ChronoUnit.DAYS));
        assertThat(f.validTo(drink)).isEqualTo(original);
    }

    /** ⑬ 该综合体的客人端终端开关关掉：被拒，且不占用提交编号。 */
    @Test
    void closedCustomerTerminalRefusesWithoutUsingTheKey() throws Exception {
        String a = f.customer();
        String ticket = ride(f.ticket(a));
        f.fault();
        String key = "pft-closed-" + f.s;
        new CustomerProjectSwitchRequests(mockMvc, jdbc, json).close(f.complex);
        MvcResult closed = f.registerAt(a, ticket, key, ParkFaultTicketFixture.LATITUDE, ParkFaultTicketFixture.LONGITUDE);
        assertThat(closed.getResponse().getStatus() + f.code(closed)).isEqualTo("403TERMINAL_DISABLED");
        jdbc.update("DELETE FROM terminal_capability_switches WHERE scope_type = 'project' AND scope_id = ?", f.complex);
        f.data(f.registerAt(a, ticket, key, ParkFaultTicketFixture.LATITUDE, ParkFaultTicketFixture.LONGITUDE));
    }

    /** ⑭ 两个客人同时登记同一起故障：只有一条到场登记批次、两条记录。 */
    @Test
    void simultaneousGuestsShareOneBatch() throws Exception {
        String a = f.customer();
        String b = f.customer();
        String first = ride(f.ticket(a));
        String second = ride(f.ticket(b));
        f.fault();
        List<CompletableFuture<MvcResult>> both = List.of(together(a, first), together(b, second));
        for (CompletableFuture<MvcResult> each : both) {
            f.data(each.get());
        }
        assertThat(jdbc.queryForList("SELECT item_count FROM amusement_fault_compensation_batches WHERE project_id = ? AND event_type = 'arrival_registration'",
                Integer.class, f.complex)).containsExactly(2);
        assertThat(List.of(items(first), items(second))).containsOnly(List.of("issued"));
    }

    /** ⑮ 延期票过了原有效期不归集，过了新有效期只归集一次，记在新的到期时刻。 */
    @Test
    void moneyIsBookedAtTheNewExpiryOnly() throws Exception {
        String a = f.customer();
        String ticket = f.ticket(a);
        String ride = f.wheel(ticket, 1);
        String fault = f.fault();
        f.register(a, ticket);
        f.lift(fault);
        f.rewind(30);
        assertThat(f.expired(transactions, expiryJob, ride)).isEmpty();
        f.rewind(340);
        assertThat(f.expired(transactions, expiryJob, ride)).containsExactly(Map.entry(ride, f.validTo(ride)));
    }

    /** ⑯ 第 1259 条：故障跨到第二天，甲第二天才进楼、乙还没来，两人延期的游乐都不提前归集，我的票照旧可用。 */
    @Test
    void overnightFaultLeavesExtendedRidesUsableAndUnbooked() throws Exception {
        String a = f.customer();
        String b = f.customer();
        String ticket = f.ticket(a, b);
        String entry = f.right(ticket, 1, "entry", null, 1, "per_use");
        String rideA = f.wheel(ticket, 1);
        String rideB = f.wheel(ticket, 2);
        String fault = f.fault();
        f.register(a, ticket);
        f.register(b, ticket);
        f.rewind(1);
        assertThat(f.admit(entry, a)).isEqualTo("success");
        f.lift(fault);
        f.rewind(3);
        assertThat(List.of(f.myTicket(a, rideA).path("status").asText(), f.myTicket(b, rideB).path("status").asText())).containsOnly("active");
        assertThat(f.expired(transactions, expiryJob, rideA, rideB)).isEmpty();
    }

    // ───────── 登记之后 ─────────

    /** R2 ① 登记后故障解除，当晚刷码入园：恢复原有效期、记录已取消，这次入园照常成功；再登记不行。 */
    @Test
    void comingInAfterTheLiftCancelsTheExtension() throws Exception {
        String a = f.customer();
        String ticket = f.ticket(a);
        String ride = f.wheel(ticket, 1);
        String drink = f.right(ticket, 1, "drink", f.barA, 1, "per_use");
        Instant original = f.validTo(ride);
        String fault = f.fault();
        f.register(a, ticket);
        f.lift(fault);
        assertThat(f.admit(ride, a)).isEqualTo("success");
        assertThat(List.of(f.validTo(ride), f.validTo(drink))).containsOnly(original);
        assertThat(items(ticket)).containsExactly("cancelled");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name = 'amusement.fault_compensation.arrival_cancelled' AND business_id = ?",
                Integer.class, ticket)).isEqualTo(1);
    }

    /** R2 ②③ 登记后故障没解除就进酒吧：酒吧、酒水恢复原有效期，游乐仍延期；解除后只在酒吧领酒，游乐仍延期。 */
    @Test
    void goingToTheBarDuringTheFaultKeepsOnlyTheRideExtended() throws Exception {
        String a = f.customer();
        String ticket = f.ticket(a);
        String entry = f.right(ticket, 1, "entry", null, 1, "per_use");
        String bar = f.right(ticket, 1, "entry", f.barA, 1, "per_use");
        String drink = f.right(ticket, 1, "drink", f.barA, 1, "per_use");
        String ride = f.wheel(ticket, 1);
        Instant original = f.validTo(ride);
        String fault = f.fault();
        f.register(a, ticket);
        Instant extended = f.validTo(ride);
        assertThat(extended).isAfter(original);
        assertThat(f.admit(entry, a)).isEqualTo("success");
        assertThat(List.of(f.validTo(bar), f.validTo(drink))).containsOnly(original);
        assertThat(f.validTo(ride)).isEqualTo(extended);
        f.lift(fault);
        assertThat(f.admit(bar, a)).isEqualTo("success");
        assertThat(f.admit(drink, a)).isEqualTo("success");
        assertThat(f.validTo(ride)).isEqualTo(extended);
        assertThat(items(ticket)).containsExactly("issued");
    }

    /** R2 ④ 故障到第二天还没解除，第二天进酒吧：游乐仍延期。 */
    @Test
    void faultStillOnTheNextDayKeepsTheRideExtended() throws Exception {
        String a = f.customer();
        String ticket = f.ticket(a);
        String entry = f.right(ticket, 1, "entry", null, 1, "per_use");
        String ride = f.wheel(ticket, 1);
        f.fault();
        f.register(a, ticket);
        f.rewind(1);
        Instant extended = f.validTo(ride);
        assertThat(f.admit(entry, a)).isEqualTo("success");
        assertThat(f.validTo(ride)).isEqualTo(extended).isAfter(Instant.now().plus(300, ChronoUnit.DAYS));
        assertThat(items(ticket)).containsExactly("issued");
    }

    /** R2 ④续 当天到期的票登记后第二天才来（故障还没解除、今天刚解除各一张）：原有效期已过，没用的酒水留到今晚闭店，人还在场时不归集。 */
    @Test
    void ticketExpiredOvernightKeepsTonightsDrinksUntilClosing() throws Exception {
        String a = f.customer();
        String during = f.ticket(a);
        String after = f.ticket(a);
        String entryDuring = f.right(during, 1, "entry", null, 1, "per_use");
        String entryAfter = f.right(after, 1, "entry", null, 1, "per_use");
        String drinkDuring = f.right(during, 1, "drink", f.barA, 1, "per_use");
        String drinkAfter = f.right(after, 1, "drink", f.barA, 1, "per_use");
        ride(during);
        ride(after);
        jdbc.update("UPDATE issued_entitlements SET valid_to = now() + interval '1 hour' WHERE parent_ticket_id IN (?, ?)", during, after);
        String fault = f.fault();
        f.register(a, during);
        f.register(a, after);
        f.rewind(1);
        assertThat(f.admit(entryDuring, a)).isEqualTo("success");
        f.lift(fault);
        assertThat(f.admit(entryAfter, a)).isEqualTo("success");
        assertThat(List.of(items(during), items(after))).containsExactly(List.of("issued"), List.of("cancelled"));

        assertThat(f.expired(transactions, expiryJob, drinkDuring, drinkAfter)).as("人还在场").isEmpty();
        Instant close = businessDays.closeAt(f.complex, null, businessDays.businessDate(f.complex, null, Instant.now())).toInstant();
        assertThat(List.of(f.validTo(drinkDuring), f.validTo(drinkAfter))).as("今晚闭店收回").containsOnly(close);
    }

    /** R2 ⑤ 没登记过的票核销：有效期不变。 */
    @Test
    void unregisteredTicketsAreUntouched() throws Exception {
        String a = f.customer();
        String ticket = f.ticket(a);
        String entry = f.right(ticket, 1, "entry", null, 1, "per_use");
        String ride = f.wheel(ticket, 1);
        Instant original = f.validTo(ride);
        f.lift(f.fault());
        assertThat(f.admit(entry, a)).isEqualTo("success");
        assertThat(f.admit(ride, a)).isEqualTo("success");
        assertThat(List.of(f.validTo(entry), f.validTo(ride))).containsOnly(original);
    }

    /** R2 ⑥⑦ 单次通票一个月后来用：检票、甲酒吧、入园都成功；第二天去乙酒吧被拒，没用的酒水钱记在来用的那个营业日。 */
    @Test
    void singlePassIsUsedUpTheDayItComes() throws Exception {
        String a = f.customer();
        String ticket = f.ticket(a);
        String entry = f.right(ticket, 1, "entry", null, 1, "per_use");
        String barA = f.right(ticket, 1, "entry", f.barA, 1, "per_use");
        String barB = f.right(ticket, 1, "entry", f.barB, 1, "per_use");
        String drink = f.right(ticket, 1, "drink", f.barB, 1, "per_use");
        String ride = f.wheel(ticket, 1);
        String fault = f.fault();
        f.register(a, ticket);
        f.lift(fault);
        f.rewind(30);
        assertThat(f.admit(entry, a)).isEqualTo("success");
        assertThat(f.admit(barA, a)).isEqualTo("success");
        assertThat(f.admit(ride, a)).isEqualTo("success");
        assertThat(items(ticket)).containsExactly("used");
        f.rewind(1);
        assertThat(f.admit(barB, a)).isEqualTo("ENTITLEMENT_EXPIRED");
        assertThat(businessDays.businessDate(f.complex, null, f.expired(transactions, expiryJob, drink).get(drink)))
                .isEqualTo(businessDays.businessDate(f.complex, null, Instant.now()).minusDays(1));
    }

    /** R2 ⑦续 原有效期还在年底的单次票同样来用一晚就收回：入场故障当晚用过，十天后玩一项，第二天另一项被拒，没用的钱记在来用的那个营业日。 */
    @Test
    void ticketStillInItsOwnValidityIsAlsoUsedUpTheDayItComes() throws Exception {
        String a = f.customer();
        String ticket = f.ticket(a);
        String entry = f.right(ticket, 1, "entry", null, 1, "per_use");
        String coaster = f.wheel(ticket, 1);
        String bumper = f.wheel(ticket, 1);
        jdbc.update("UPDATE issued_entitlements SET valid_to = now() + interval '200 days' WHERE parent_ticket_id = ?", ticket);
        assertThat(f.admit(entry, a)).isEqualTo("success");
        String fault = f.fault();
        f.register(a, ticket);
        f.lift(fault);
        f.rewind(10);
        assertThat(f.admit(coaster, a)).isEqualTo("success");
        assertThat(items(ticket)).containsExactly("used");
        f.rewind(1);
        assertThat(f.admit(bumper, a)).isEqualTo("ENTITLEMENT_EXPIRED");
        assertThat(f.expired(transactions, expiryJob, bumper)).containsExactly(Map.entry(bumper,
                businessDays.closeAt(f.complex, null, businessDays.businessDate(f.complex, null, Instant.now()).minusDays(1)).toInstant()));
    }

    /**
     * 通票的大楼与每家酒吧各有一条入场，单次票来过一次就都算用掉（BSM:800「场次结束时仍未核销的权益即行终结」）：三天前来过的今天不能登记；当晚只去了甲酒吧的，原有效期内回来直接入园；
     * 再遇上一次故障，仍只延游乐，乙酒吧的入场不跟着延。
     */
    @Test
    void oneVisitUsesUpEveryCheckInOfASingleVisitPass() throws Exception {
        String a = f.customer();
        String[] early = pass(a);
        assertThat(f.admit(early[1], a)).isEqualTo("success");
        f.rewind(3);
        String[] back = pass(a);
        String[] again = pass(a);
        for (String[] tonight : List.of(back, again)) {
            assertThat(f.admit(tonight[1], a)).isEqualTo("success");
            assertThat(f.admit(tonight[2], a)).isEqualTo("success");
        }
        String fault = f.fault();
        notEligible(a, early[0], "这张票没有还能用的游乐权益");
        f.register(a, back[0]);
        f.register(a, again[0]);
        f.lift(fault);
        f.rewind(3);
        assertThat(f.admit(back[4], a)).as("直接入园，不用再检票").isEqualTo("success");
        Instant barB = f.validTo(again[3]);
        f.fault();
        Instant until = Instant.parse(f.register(a, again[0]).path("shares").path(0).path("valid_to").asText());
        assertThat(List.of(f.validTo(again[4]), f.validTo(again[3]))).containsExactly(until, barB);
    }

    /** R2 ⑧ 五次票在原有效期内用一次，延期仍在；过了原有效期再用一次成功，次日再用被拒。只有游乐、没有入场的五次票同样。 */
    @Test
    void multiVisitTicketKeepsTheExtensionUntilItIsUsedPastTheOriginalExpiry() throws Exception {
        String a = f.customer();
        String ticket = f.ticket(a);
        String entry = f.right(ticket, 1, "entry", null, 5, "per_use");
        String ride = f.right(ticket, 1, "amusement_pass", f.park, 5, "per_use");
        String ridesOnly = f.ticket(a);
        String onlyRide = f.right(ridesOnly, 1, "amusement_pass", f.park, 5, "per_use");
        String fault = f.fault();
        f.register(a, ticket);
        f.register(a, ridesOnly);
        f.lift(fault);
        f.rewind(2);
        assertThat(f.admit(entry, a)).isEqualTo("success");
        assertThat(f.admit(ride, a)).isEqualTo("success");
        assertThat(f.admit(onlyRide, a)).isEqualTo("success");
        assertThat(List.of(items(ticket), items(ridesOnly))).containsOnly(List.of("issued"));
        assertThat(f.validTo(ride)).isAfter(Instant.now().plus(300, ChronoUnit.DAYS));
        assertThat(f.validTo(onlyRide)).isAfter(Instant.now().plus(300, ChronoUnit.DAYS));
        f.rewind(20);
        assertThat(f.admit(entry, a)).isEqualTo("success");
        assertThat(f.admit(ride, a)).isEqualTo("success");
        assertThat(f.admit(onlyRide, a)).isEqualTo("success");
        assertThat(List.of(items(ticket), items(ridesOnly))).containsOnly(List.of("used"));
        f.rewind(1);
        assertThat(f.admit(entry, a)).isEqualTo("ENTITLEMENT_EXPIRED");
    }

    // ───────── 我的票 ─────────

    /** R3 能登记时只有游乐行给出「能登记」；同一父票两个人份只有登记的那份标延期，来用过就不再标；没有故障的日子、订单票列表都不标。 */
    @Test
    void myTicketsSayWhoCanRegisterAndWhoIsExtended() throws Exception {
        String a = f.customer();
        String b = f.customer();
        String ticket = f.ticket(a, b);
        String entry = f.right(ticket, 1, "entry", null, 1, "per_use");
        String ride = f.wheel(ticket, 1);
        String companion = f.wheel(ticket, 2);
        assertThat(mark(f.myTicket(a, ride))).as("没有故障").isEqualTo("false/");
        String fault = f.fault();
        assertThat(mark(f.myTicket(a, ride))).isEqualTo("true/");
        assertThat(mark(f.myTicket(a, entry))).isEqualTo("false/");
        f.register(a, ticket);
        assertThat(mark(f.myTicket(a, ride))).isEqualTo("false/extend");
        assertThat(mark(f.myTicket(a, entry))).isEqualTo("false/extend");
        assertThat(mark(f.myTicket(b, companion))).isEqualTo("true/");
        for (JsonNode row : f.data(f.customer(a, get("/api/v1/customer/orders/" + f.orderOf(ticket) + "/tickets"))).path("items")) {
            assertThat(mark(row)).as("订单票列表不标").isEqualTo("false/");
        }
        f.lift(fault);
        f.rewind(1);
        assertThat(mark(f.myTicket(b, companion))).as("解除后的第二天").isEqualTo("false/");
        assertThat(mark(f.myTicket(a, ride))).isEqualTo("false/extend");
        assertThat(f.admit(entry, a)).isEqualTo("success");
        assertThat(mark(f.myTicket(a, ride))).as("来用了就不再标延期").isEqualTo("false/");
    }

    // ───────── 辅助 ─────────

    private static String mark(JsonNode row) {
        return row.path("fault_arrival_open").asText() + "/" + row.path("compensation_kind").asText("");
    }

    private String ride(String ticket) {
        f.wheel(ticket, 1);
        return ticket;
    }

    /** 一张单次通票：父票、大楼入场、甲酒吧入场、乙酒吧入场、游乐。 */
    private String[] pass(String holder) {
        String ticket = f.ticket(holder);
        return new String[] {ticket, f.right(ticket, 1, "entry", null, 1, "per_use"), f.right(ticket, 1, "entry", f.barA, 1, "per_use"),
                f.right(ticket, 1, "entry", f.barB, 1, "per_use"), f.wheel(ticket, 1)};
    }

    private Instant registeredAt(String ticket, int slot) {
        return jdbc.queryForObject("SELECT created_at FROM amusement_fault_compensation_items WHERE parent_ticket_id = ? AND slot_index = ? AND kind = 'extend'",
                java.sql.Timestamp.class, ticket, slot).toInstant();
    }

    private List<String> items(String ticket) {
        return jdbc.queryForList("SELECT status FROM amusement_fault_compensation_items WHERE parent_ticket_id = ? AND kind = 'extend'", String.class, ticket);
    }

    private void notEligible(String holder, String ticket, String reason) throws Exception {
        refused(f.registerAt(holder, ticket, "pft-no-" + System.nanoTime(), ParkFaultTicketFixture.LATITUDE, ParkFaultTicketFixture.LONGITUDE), 409, NOT_ELIGIBLE, reason);
    }

    private void refused(MvcResult result, int status, String code, String message) throws Exception {
        assertThat(result.getResponse().getStatus() + f.code(result)).as(ParkFaultTicketFixture.text(result)).isEqualTo(status + code);
        assertThat(ParkFaultTicketFixture.text(result)).contains(message);
    }

    private CompletableFuture<MvcResult> together(String holder, String ticket) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                return f.registerAt(holder, ticket, "pft-both-" + holder, ParkFaultTicketFixture.LATITUDE, ParkFaultTicketFixture.LONGITUDE);
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
    }
}
