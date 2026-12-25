package com.complex.platform.ticketing;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.complex.platform.amusement.AmusementBusinessDayService;
import com.complex.platform.amusement.AmusementRepository;
import com.complex.platform.amusement.AmusementSessionLifecycleService;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.settlement.SettlementExpiryJob;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * 第 1238 条（BSM:800「上述按对应规则办理的延期或补偿，不受本条场次终结的限制」；ENUM:148「家庭票、多人票按原票的人数与次数规则执行」「该补偿机会使用一次后即用尽」）：
 * 领了故障补偿、办了到场登记延期的多人票与凑票，换一天能用；没办的人份、延期之后新开的场次照旧同一场次。
 *
 * <p>prod 档、不开测试事务：故障两岗确认、补偿发放、刷码核销、我的票、转赠、退票都走真实 HTTP；到期归集在单独事务里跑完即回滚，不动别的用例留下的票。</p>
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
class FaultExtensionCrossSessionJdbcIntegrationTests {

    private static final String CROSS_SESSION = "MULTI_PERSON_CROSS_SESSION_FORBIDDEN";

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
    @Autowired private TicketExpiryReminderService reminders;
    @Autowired private SettlementExpiryJob expiryJob;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private MockMvc mockMvc;

    private ParkFaultTicketFixture f;

    @BeforeEach
    void setUp() throws Exception {
        f = new ParkFaultTicketFixture(mockMvc, jdbc, json, customers, repository, lifecycle, days, reviews);
        businessDays.invalidate();
    }

    @AfterEach
    void tearDown() {
        f.close();
    }

    /** ① 双人票甲故障当晚已入场、领了补偿，隔三天来用：放行；这一次用完再来被拒。 */
    @ParameterizedTest
    @ValueSource(strings = {"per_use", "unlimited_in_day"})
    void compensatedShareOfPairTicketIsUsableAnotherDay(String window) throws Exception {
        String a = f.customer();
        String b = f.customer();
        String ticket = f.ticket(a, b);
        String mine = f.right(ticket, 1, "amusement_pass", f.park, 1, window);
        f.right(ticket, 2, "amusement_pass", f.park, 1, window);
        assertThat(f.admit(mine, a)).isEqualTo("success");
        String fault = f.fault();
        f.compensate(fault);
        f.lift(fault);
        f.rewind(3);
        Object firstSession = f.instance(ticket).get("first_session_key");

        String again = f.reissued(ticket, 1, "amusement_pass");
        assertThat(f.admit(again, a)).as("补偿不受原场次终结限制").isEqualTo("success");
        assertThat(f.instance(ticket).get("first_session_key")).as("首场次键不改写").isEqualTo(firstSession);
        f.rewind(1);
        assertThat(f.admit(again, a)).as("补偿机会用一次即用尽").isEqualTo("ENTITLEMENT_USED");
    }

    /**
     * ② 三人票：甲当晚已入场，乙登记延期，丙没登记。一个月后乙的份没有作废、不归集、可转赠可领取，领到的人照样能入场；丙那份照旧作废、归集、转赠提示场次已结束。
     */
    @Test
    void extendedShareOfPairTicketSurvivesUntilItComes() throws Exception {
        String a = f.customer();
        String b = f.customer();
        String c = f.customer();
        String friend = f.customer();
        String ticket = f.ticket(a, b, c);
        String first = f.wheel(ticket, 1);
        String extended = f.wheel(ticket, 2);
        String absent = f.wheel(ticket, 3);
        assertThat(f.admit(first, a)).isEqualTo("success");
        String fault = f.fault();
        f.register(b, ticket);
        f.lift(fault);
        f.rewind(30);
        jdbc.update("UPDATE issued_entitlements SET valid_to = now() + interval '365 days' WHERE id = ?", absent);

        assertThat(f.myTicket(b, extended).path("status").asText()).isEqualTo("active");
        assertThat(f.myTicket(c, absent).path("status").asText()).isEqualTo("forfeited");
        assertThat(f.expired(transactions, expiryJob, extended, absent)).as("只归集没登记的那份").containsOnlyKeys(absent);

        assertThat(sessionEnded(transfer(c, ticket, 3))).isEqualTo("true/true");
        JsonNode gift = transfer(b, ticket, 2);
        assertThat(sessionEnded(gift)).as("延期那份不提示场次限制").isEqualTo("false/false");
        f.data(f.customerPost(friend, "/api/v1/customer/ticket-transfers/" + gift.path("id").asText() + "/claim",
                Map.of("claim_code", gift.path("claim_code").asText())));
        assertThat(f.admit(absent, c)).isEqualTo(CROSS_SESSION);
        assertThat(f.admit(extended, friend)).isEqualTo("success");
    }

    /** ②续 到期提醒：延期那份快到期照常提醒，没登记的那份场次已结束不提醒。 */
    @Test
    void extendedShareIsStillRemindedBeforeItExpires() throws Exception {
        String a = f.customer();
        String b = f.customer();
        String c = f.customer();
        String ticket = f.ticket(a, b, c);
        String first = f.wheel(ticket, 1);
        String extended = f.wheel(ticket, 2);
        String absent = f.wheel(ticket, 3);
        assertThat(f.admit(first, a)).isEqualTo("success");
        String fault = f.fault();
        f.register(b, ticket);
        f.rewind(30);
        jdbc.update("UPDATE issued_entitlements SET valid_to = now() + interval '30 minutes' WHERE id IN (?, ?)", extended, absent);

        assertThat(reminders.remindersFor(b)).extracting(TicketExpiryReminderService.Reminder::ticketId).containsExactly(extended);
        assertThat(reminders.remindersFor(c)).isEmpty();
    }

    /** ③ 双人票都没入场、都登记延期：甲某天来，乙同一天能进，隔天来被拒（人数规则照旧）；按次与按天的游乐同样。 */
    @ParameterizedTest
    @ValueSource(strings = {"per_use", "unlimited_in_day"})
    void bothExtendedStillShareTheSessionTheyOpenLater(String window) throws Exception {
        String a = f.customer();
        String b = f.customer();
        String together = f.ticket(a, b);
        String apart = f.ticket(a, b);
        String[] rights = new String[4];
        for (int i = 0; i < 4; i++) {
            rights[i] = f.right(i < 2 ? together : apart, i % 2 + 1, "amusement_pass", f.park, 1, window);
        }
        String fault = f.fault();
        for (String ticket : List.of(together, apart)) {
            f.register(a, ticket);
            f.register(b, ticket);
        }
        f.lift(fault);
        f.rewind(30);

        assertThat(f.admit(rights[0], a)).isEqualTo("success");
        assertThat(f.admit(rights[1], b)).isEqualTo("success");
        assertThat(f.admit(rights[2], a)).isEqualTo("success");
        f.rewind(1);
        assertThat(f.admit(rights[3], b)).as("延期之后新开的场次照旧同一场次").isEqualTo(CROSS_SESSION);
    }

    /** ④ 凑票：同伴当晚已入场，自己那张登记延期后换天来放行，首次使用时刻写上、首场次键不变；没登记的那张换天仍拒。按次与按天各一遍。 */
    @ParameterizedTest
    @ValueSource(strings = {"per_use", "unlimited_in_day"})
    void extendedGroupPricedTicketIsUsableAnotherDay(String window) throws Exception {
        String a = f.customer();
        String b = f.customer();
        String c = f.customer();
        List<String> tickets = groupTickets(a, b, c);
        String first = f.right(tickets.get(0), 1, "amusement_pass", f.park, 1, window);
        String extended = f.right(tickets.get(1), 1, "amusement_pass", f.park, 1, window);
        String absent = f.right(tickets.get(2), 1, "amusement_pass", f.park, 1, window);
        assertThat(f.admit(first, a)).isEqualTo("success");
        String fault = f.fault();
        f.register(b, tickets.get(1));
        f.lift(fault);
        f.rewind(2);
        Object session = f.instance(tickets.get(1)).get("first_session_key");
        assertThat(session).as("前置：同伴入场时已写上本张的首场次键").isNotNull();

        assertThat(f.admit(extended, b)).isEqualTo("success");
        assertThat(f.instance(tickets.get(1)).get("first_session_key")).isEqualTo(session);
        assertThat(((Timestamp) f.instance(tickets.get(1)).get("first_used_at")).toInstant()).isAfter(Instant.now().minusSeconds(600));
        assertThat(f.admit(absent, c)).isEqualTo(CROSS_SESSION);
    }

    /** ⑤ 通票当晚已进楼没入园、只有游乐延期：次月直接入园，不要求再检票；同一天再来第二次被拒。没登记的同样一张仍要先检票。 */
    @Test
    void extendedRideNeedsNoSecondCheckInButOnlyOneShare() throws Exception {
        String a = f.customer();
        String b = f.customer();
        String pass = f.ticket(a);
        String entry = f.right(pass, 1, "entry", null, 1, "per_use");
        String ride = f.wheel(pass, 1);
        String multi = f.ticket(b);
        f.right(multi, 1, "entry", null, 5, "per_use");
        String rides = f.right(multi, 1, "amusement_pass", f.park, 5, "per_use");
        String plain = f.ticket(a);
        f.right(plain, 1, "entry", null, 1, "per_use");
        String plainRide = f.wheel(plain, 1);
        assertThat(f.admit(entry, a)).isEqualTo("success");
        String fault = f.fault();
        f.register(a, pass);
        f.register(b, multi);
        f.lift(fault);
        f.rewind(30);
        jdbc.update("UPDATE issued_entitlements SET valid_to = now() - interval '20 days' WHERE parent_ticket_id = ? AND entitlement_type = 'entry'", multi);
        jdbc.update("UPDATE issued_entitlements SET valid_to = now() + interval '20 days' WHERE parent_ticket_id = ?", plain);

        assertThat(f.admit(ride, a)).isEqualTo("success");
        assertThat(f.admit(ride, a)).isEqualTo("ENTITLEMENT_SESSION_SHARE_USED_UP");
        assertThat(f.admit(rides, b)).isEqualTo("success");
        assertThat(f.admit(rides, b)).as("免检票，仍按本场一份封顶").isEqualTo("ENTITLEMENT_SESSION_SHARE_USED_UP");
        assertThat(f.admit(plainRide, a)).as("没登记的照旧先检票").isEqualTo("ENTITLEMENT_SESSION_NOT_CHECKED_IN");
    }

    /** ⑥ 当晚开场的酒吧比综合体闭店晚：那一场仍是登记当天开过的，延期照样不受它约束。 */
    @Test
    void barSessionClosingAfterTheComplexStillCountsAsThatNight() throws Exception {
        String a = f.customer();
        String b = f.customer();
        String ticket = f.ticket(a, b);
        String first = f.wheel(ticket, 1);
        String extended = f.wheel(ticket, 2);
        assertThat(f.admit(first, a)).isEqualTo("success");
        lateBarSession(ticket);
        String fault = f.fault();
        f.register(b, ticket);
        f.lift(fault);
        f.rewind(28);

        assertThat(f.admit(extended, b)).isEqualTo("success");
    }

    /** ⑦ 凑票同伴已入场，自己那张登记延期后申请退票：不再报场次已结束；没登记的那张照旧不能退。 */
    @Test
    void extendedGroupPricedTicketCanBeRefunded() throws Exception {
        String a = f.customer();
        List<String> tickets = groupTickets(a, a, a);
        String first = f.wheel(tickets.get(0), 1);
        f.wheel(tickets.get(1), 1);
        f.wheel(tickets.get(2), 1);
        assertThat(f.admit(first, a)).isEqualTo("success");
        String fault = f.fault();
        f.register(a, tickets.get(1));
        f.lift(fault);
        f.rewind(2);

        MvcResult refused = refund(tickets.get(2));
        assertThat(f.code(refused)).isEqualTo("TICKET_INSTANCE_VERIFIED_NO_REFUND");
        assertThat(ParkFaultTicketFixture.text(refused)).contains("所在场次已结束");
        f.data(refund(tickets.get(1)));
        assertThat(f.instance(tickets.get(1)).get("status")).isEqualTo("refund_pending");
    }

    /**
     * ⑧ 只延了游乐的人份（BSM:800「场次结束时仍未核销的权益即行终结」）：没用的酒吧入场换天仍按跨场次拒，游乐放行。一张当晚两人都进了楼；一张乙登记时没来，故障跨夜、第二天才进楼。
     */
    @Test
    void onlyTheRideOutlivesTheNightTheShareCheckedIn() throws Exception {
        String a = f.customer();
        String b = f.customer();
        String sameNight = f.ticket(a, b);
        String nextNight = f.ticket(a, b);
        String[][] mine = new String[2][];
        for (int i = 0; i < 2; i++) {
            String ticket = i == 0 ? sameNight : nextNight;
            assertThat(f.admit(f.right(ticket, 1, "entry", null, 1, "per_use"), a)).isEqualTo("success");
            mine[i] = new String[] {f.right(ticket, 2, "entry", null, 1, "per_use"), f.right(ticket, 2, "entry", f.barB, 1, "per_use"), f.wheel(ticket, 2)};
        }
        assertThat(f.admit(mine[0][0], b)).isEqualTo("success");
        String fault = f.fault();
        f.register(b, sameNight);
        f.register(b, nextNight);
        f.rewind(1);
        assertThat(f.admit(mine[1][0], b)).as("整份延的，第一次来不受同伴那一场约束").isEqualTo("success");
        f.lift(fault);
        f.rewind(1);

        for (String[] share : mine) {
            assertThat(f.admit(share[1], b)).as("酒吧入场随来过的那一晚终结").isEqualTo(CROSS_SESSION);
            assertThat(f.admit(share[2], b)).as("延期的游乐").isEqualTo("success");
        }
    }

    /**
     * ⑨ 第 1259 条（BSM:801「故障解除后才原入场的，取消该事件下的补偿资格」——解除前来的都仍受故障影响）：故障跨到第二天、两人第二天才进楼，延期的游乐之后照样能玩；
     * 没喝的酒水仍随那一晚终结。
     */
    @Test
    void overnightFaultKeepsTheRideForThoseWhoCameTheNextDay() throws Exception {
        String a = f.customer();
        String b = f.customer();
        String ticket = f.ticket(a, b);
        String entryA = f.right(ticket, 1, "entry", null, 1, "per_use");
        String entryB = f.right(ticket, 2, "entry", null, 1, "per_use");
        String drink = f.right(ticket, 1, "drink", f.barA, 1, "per_use");
        String ride = f.wheel(ticket, 1);
        f.wheel(ticket, 2);
        String fault = f.fault();
        f.register(a, ticket);
        f.register(b, ticket);
        f.rewind(1);
        assertThat(f.admit(entryA, a)).isEqualTo("success");
        assertThat(f.admit(entryB, b)).isEqualTo("success");
        f.lift(fault);
        f.rewind(5);

        assertThat(f.admit(ride, a)).as("延期的游乐").isEqualTo("success");
        assertThat(f.admit(drink, a)).as("没喝的酒水").isEqualTo(CROSS_SESSION);
    }

    /** ⑩ 故障跨夜解除之后，甲先换天来开了新场次，乙隔天再来仍按同一场次拒。 */
    @Test
    void sessionOpenedAfterAnOvernightFaultStillBindsThePair() throws Exception {
        String a = f.customer();
        String b = f.customer();
        String ticket = f.ticket(a, b);
        String first = f.wheel(ticket, 1);
        String second = f.wheel(ticket, 2);
        String fault = f.fault();
        f.register(a, ticket);
        f.register(b, ticket);
        f.rewind(1);
        f.lift(fault);
        f.rewind(3);
        assertThat(f.admit(first, a)).isEqualTo("success");
        f.rewind(1);
        assertThat(f.admit(second, b)).isEqualTo(CROSS_SESSION);
    }

    // ───────── 夹具 ─────────

    /** 一单按满三人的多人票价买的三张单人票。 */
    private List<String> groupTickets(String... holders) {
        String first = f.ticket(holders[0]);
        String order = f.orderOf(first);
        jdbc.update("INSERT INTO ticket_price_rules (id, ticket_type_id, variant_type, price_mode, discount_rate, currency, status, eligibility_rule, created_at, updated_at)"
                + " SELECT ?, ticket_type_id, 'group', 'derive_from_calendar_price', 80, 'CNY', 'active', '{\"min_people\": 3}'::jsonb, now(), now()"
                + " FROM ticket_orders WHERE id = ?", "pr_" + order, order);
        jdbc.update("UPDATE ticket_orders SET price_rule_id = ?, quantity = 3 WHERE id = ?", "pr_" + order, order);
        return List.of(first, f.parent(order, 2, holders[1]), f.parent(order, 3, holders[2]));
    }

    /** 把首场次改成一家酒吧当晚的场次：闭店在本营业日结束前一小时，晚于综合体闭店。 */
    private void lateBarSession(String ticket) {
        ZonedDateTime close = businessDays.end(f.complex, null, businessDays.businessDate(f.complex, null, Instant.now())).minus(1, ChronoUnit.HOURS)
                .atZone(ZoneId.systemDefault());
        String venue = "pft_venue_" + f.s;
        String session = "pft_vs_" + f.s;
        jdbc.update("INSERT INTO venue_sessions (id, venue_id, session_date, opened_at, status) VALUES (?, ?, ?, now(), 'closed')", session, venue,
                java.sql.Date.valueOf(close.toLocalDate().minusDays(1)));
        for (int day = 0; day < 7; day++) {
            jdbc.update("INSERT INTO venue_business_hours (id, venue_id, day_of_week, open_time, close_time) VALUES (?, ?, ?, ?, ?)",
                    "pft_vbh_" + day + "_" + f.s, venue, day, java.sql.Time.valueOf(LocalTime.of(23, 59, 59)), java.sql.Time.valueOf(close.toLocalTime().withNano(0)));
        }
        jdbc.update("UPDATE ticket_instances SET first_session_key = ? WHERE id = ?", session, ticket);
    }

    private JsonNode transfer(String holder, String ticket, int slot) throws Exception {
        return f.data(f.customerPost(holder, "/api/v1/customer/ticket-transfers", Map.of("parent_ticket_id", ticket, "slot_index", slot, "channel", "link")));
    }

    /** 受赠人看到的场次限制：有没有限制/场次结束没有。 */
    private String sessionEnded(JsonNode transfer) throws Exception {
        JsonNode preview = f.data(f.customer(f.customer(), get("/api/v1/customer/ticket-transfers/preview").param("claim_code", transfer.path("claim_code").asText())));
        return preview.path("session_restricted").asText() + "/" + preview.path("session_ended").asText();
    }

    private MvcResult refund(String ticket) throws Exception {
        return f.gate("/api/v1/ticketing/refunds", Map.of("operator_note", "活动取消退票", "evidence_attachment_ids", List.of(), "target_id", f.orderOf(ticket),
                "reason", "活动取消退票", "refund_channel", "original", "ticket_instance_ids", List.of(ticket), "reason_code", "event_cancelled",
                "responsible_entity_id", "be_amusement"));
    }
}
