package com.complex.platform.bar;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 EI 段第 740 条 740-R2、R3（BSM:1063「无论是否支付定金，每一笔订台都必须填写最晚到店时间」「客人已到店但所选商品未达该台位最低消费、
 * 未能开台的，台位预留保持至最晚到店时间届满后顺延……系统保留其到店记录，并单独记录「到店未达最低消费」原因」；规矩 77：订台人请的朋友先凭
 * 入场码进场，也算客人已到店）：员工登记到店与凭动态入场码进场两条路都记到店时刻，顺延期内凭订台开台照常。
 *
 * <p>prod 档、店员真实网页登录、蛇形键真实请求。</p>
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
class BarReservationArrivalProdHttpTests {

    private static final long MIN = 68_000L;

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private BarRepository bars;
    @Autowired private BarEntryService entry;
    @Autowired private BarInvitationTokenSigner signer;
    @Autowired private PlatformTransactionManager transactions;

    private final String s = Long.toString(System.nanoTime());
    private final String project = "arp_prj_" + s;
    private final String company = "arp_be_" + s;
    private final String bar = "arp_bar_" + s;
    private final String space = "arp_space_" + s;
    private final String wine = "arp_wine_" + s;
    private final AtomicInteger seq = new AtomicInteger();
    private WebLoginFixture web;
    private RequestPostProcessor clerk;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                project, "到店登记综合体" + s);
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,?,'management_company','active',now(),now())",
                company, "到店登记经营主体" + s);
        jdbc.update("INSERT INTO business_entity_projects(business_entity_id,project_id) VALUES(?,?)", company, project);
        merchant(bar, "到店登记酒吧" + s);
        jdbc.update("INSERT INTO spaces(id,project_id,merchant_id,space_name,space_type,area_square_meter,status,created_at,updated_at)"
                + " VALUES(?,?,?,'卡座区','unit',20,'active',now(),now())", space, project, bar);
        // 卡座开账单要有该营业日已批准的收费规则（服务费率取 0，账单金额即消费额）。
        jdbc.update("""
                INSERT INTO bar_payroll_rules(id, rule_kind, project_id, merchant_id, effective_from, version, rule_json, reason, status,
                    platform_company_id, created_by)
                VALUES (?, 'charge', ?, NULL, ?, 'V0.01', ?::jsonb, '服务费 0', 'approved', ?, 'usr_arp')
                """, "bpr_arp_" + s, project, java.sql.Date.valueOf(LocalDate.of(2020, 1, 1)),
                json.writeValueAsString(new BarPayrollRequests.RuleValues(0, 0, 2000, null, null, null, List.of())), company);
        jdbc.update("INSERT INTO bar_products (id, bar_id, merchant_id, product_name, product_type, price_cent, currency, stock_location_id,"
                + " stock_deduction_required, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, '干红', 'beverage', 10000, 'CNY', 'default', FALSE, 'active', now(), now())", wine, bar, bar);
        web = new WebLoginFixture(mockMvc, jdbc);
        clerk = web.staff("usr_arp_clerk_" + s, "staff", project, bar, "bar.reservation.manage", "bar.reservation.view",
                "bar.reservation.invitation.manage", "bar.table.guest_checkin", "bar.table_session.create", "bar.order.create");
    }

    /** 740-R2①④：员工代订没有定金也能登记到店，到店时刻取服务端；再登记一次返回第一次的时刻。 */
    @Test
    void staffBookingCanBeCheckedInAndRepeatsReturnTheFirstMoment() throws Exception {
        String reservation = reservation(table(MIN), "staff", "staff_waived", Duration.ofHours(2));
        Instant before = Instant.now();
        JsonNode first = ok(checkin(clerk, reservation));
        assertThat(Instant.parse(first.path("arrived_at").asText())).isBetween(before.minusSeconds(1), Instant.now().plusSeconds(1));

        JsonNode second = ok(checkin(clerk, reservation));
        assertThat(second.path("arrived_at").asText()).isEqualTo(first.path("arrived_at").asText());
    }

    /** 740-R2②：已付定金的自助订台登记到店，定金保持已支付，不在此时扣转或退回。 */
    @Test
    void paidDepositStaysPaidAfterCheckIn() throws Exception {
        String reservation = reservation(table(MIN), "miniapp", "paid", Duration.ofHours(2));
        JsonNode checked = ok(checkin(clerk, reservation));
        assertThat(checked.hasNonNull("arrived_at")).isTrue();
        assertThat(checked.path("deposit_status").asText()).isEqualTo("paid");
        assertThat(checked.hasNonNull("deposit_settlement")).isFalse();
    }

    /** 740-R2③：已过最晚到店时间的不能再登记到店，按未到店等超时释放。 */
    @Test
    void checkInAfterTheLatestArrivalTimeIsRejected() throws Exception {
        String reservation = reservation(table(MIN), "miniapp", "paid", Duration.ofMinutes(-1));
        rejected(checkin(clerk, reservation), 409, "BAR_RESERVATION_ARRIVAL_OVERDUE");
        assertThat(found(reservation).arrivedAt()).isNull();
    }

    /** 740-R2⑤：已取消、已凭订台开台（占台已退出）的不能登记到店。 */
    @Test
    void cancelledOrAlreadyOpenedReservationsCannotBeCheckedIn() throws Exception {
        String cancelled = reservation(table(MIN), "miniapp", "paid", Duration.ofHours(2));
        jdbc.update("UPDATE bar_reservations SET status = 'cancelled', hold_status = 'released' WHERE id = ?", cancelled);
        rejected(checkin(clerk, cancelled), 409, "BAR_RESERVATION_NOT_CHECKINABLE");

        String table = table(0L);
        String opened = reservation(table, "miniapp", "paid", Duration.ofHours(2));
        ok(open(table, opened, 0));
        rejected(checkin(clerk, opened), 409, "BAR_RESERVATION_NOT_CHECKINABLE");
    }

    /** 740-R2⑥：别家酒吧的员工不能登记本酒吧的订台。 */
    @Test
    void staffOfAnotherBarCannotCheckIn() throws Exception {
        String other = "arp_other_" + s;
        merchant(other, "隔壁酒吧" + s);
        RequestPostProcessor outsider = web.staff("usr_arp_other_" + s, "staff", project, other, "bar.reservation.manage");
        String reservation = reservation(table(MIN), "staff", "staff_waived", Duration.ofHours(2));
        assertThat(checkin(outsider, reservation).getStatus()).isEqualTo(403);
        assertThat(found(reservation).arrivedAt()).isNull();
    }

    /** 740-R2⑧（规矩 77「算到店」）：订台人还没到，他请的朋友先凭入场码进场，这笔订台就算已到店；过了最晚到店时间才进场的只记入场。 */
    @Test
    void anInvitedFriendEnteringFirstCountsAsArrival() throws Exception {
        String reservation = reservation(table(MIN), "miniapp", "paid", Duration.ofHours(2));
        JsonNode entered = ok(friendEnters(reservation));
        assertThat(entered.path("status").asText()).isEqualTo("entered");
        assertThat(entered.path("is_holder").asBoolean()).isFalse();
        assertThat(found(reservation).arrivedAt()).isCloseTo(Instant.parse(entered.path("entered_at").asText()), within(1, ChronoUnit.MILLIS));

        String late = reservation(table(MIN), "miniapp", "paid", Duration.ofMinutes(-1));
        assertThat(ok(friendEnters(late)).path("status").asText()).isEqualTo("entered");
        assertThat(found(late).arrivedAt()).as("过了最晚到店时间").isNull();
    }

    /** 740-R3⑤：顺延期内凭订台带达标首单开台成功，占台退出，超时作业不再处理，定金保持已支付。 */
    @Test
    void openingDuringTheExtensionStopsTheTimeoutRelease() throws Exception {
        String table = table(MIN);
        String reservation = reservation(table, "miniapp", "paid", Duration.ofHours(2));
        ok(checkin(clerk, reservation));
        jdbc.update("UPDATE bar_reservations SET latest_arrival_at = now() - interval '10 minutes' WHERE id = ?", reservation);
        assertThat(timeoutJobAt(reservation, Instant.now())).as("顺延期内不释放").isFalse();

        ok(open(table, reservation, 7));

        assertThat(timeoutJobAt(reservation, Instant.now().plus(Duration.ofHours(2)))).isFalse();
        assertThat(found(reservation).status()).isEqualTo("reserved");
        assertThat(found(reservation).depositStatus()).isEqualTo("paid");
    }

    /** 740-R3：登记到店 → 顺延届满释放 → 后台订台列表带出到店时刻与释放原因。 */
    @Test
    void theReservationListShowsTheArrivalAndWhyTheTableWasReleased() throws Exception {
        String reservation = reservation(table(MIN), "miniapp", "paid", Duration.ofHours(2));
        String arrivedAt = ok(checkin(clerk, reservation)).path("arrived_at").asText();
        assertThat(timeoutJobAt(reservation, Instant.now().plus(Duration.ofMinutes(181)))).isTrue();

        JsonNode rows = ok(mockMvc.perform(get("/api/v1/bar/reservations").with(clerk)).andReturn().getResponse()).path("items");
        assertThat(rows).hasSize(1);
        assertThat(rows.get(0).path("status").asText()).isEqualTo("cancelled");
        assertThat(rows.get(0).path("deposit_settlement").asText()).isEqualTo("forfeited");
        assertThat(rows.get(0).path("arrived_at").asText()).isEqualTo(arrivedAt).isNotBlank();
        assertThat(rows.get(0).path("hold_release_reason").asText()).isEqualTo("arrived_min_spend_not_met");
    }

    // ---------- 夹具 ----------

    private void merchant(String id, String name) {
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,contract_entity_id,settlement_entity_id,project_id,status,created_at,updated_at)"
                + " VALUES(?,?,'bar',?,?,?,?,'active',now(),now())", id, name, company, company, company, project);
    }

    private String table(long minCent) {
        String id = "arp_tbl_" + s + "_" + seq.incrementAndGet();
        jdbc.update("INSERT INTO bar_tables(id,bar_id,merchant_id,table_code,table_name,table_type,capacity,allowed_pass_free_guest_count,"
                + "min_consumption_cent,currency,status,created_at,updated_at,space_id) VALUES(?,?,?,?,'卡座','card_seat',4,4,?,'CNY','active',now(),now(),?)",
                id, bar, bar, "P" + id, minCent, space);
        return id;
    }

    /** 占着台位的有效订台；最晚到店时间＝此刻加 latest。 */
    private String reservation(String table, String source, String depositStatus, Duration latest) {
        String id = "arp_res_" + s + "_" + seq.incrementAndGet();
        boolean paid = "paid".equals(depositStatus);
        jdbc.update("INSERT INTO bar_reservations(id,bar_id,merchant_id,table_id,reserved_at,guest_count,deposit_amount_cent,deposit_status,deposit_channel,"
                + "deposit_paid_at,order_source,sales_staff_id,status,created_at,updated_at,latest_arrival_at,hold_status)"
                + " VALUES(?,?,?,?,now(),2,?,?,?,CASE WHEN ? THEN now() END,?,?,'reserved',now(),now(),now() + ? * interval '1 second','held')",
                id, bar, bar, table, paid ? 20_000L : 0L, depositStatus, paid ? "wechat" : null, paid, source,
                "staff".equals(source) ? "usr_arp_clerk_" + s : null, latest.toSeconds());
        return id;
    }

    /** 后台「登记到店」。 */
    private MockHttpServletResponse checkin(RequestPostProcessor who, String reservation) throws Exception {
        return send(who, "/api/v1/bar/reservations/" + reservation + "/checkin", Map.of("idempotency_key", key("checkin")));
    }

    /** 后台卡座页「开台」：带订台号与首单（quantity 瓶 100 元的干红；0 瓶即不带首单）。 */
    private MockHttpServletResponse open(String table, String reservation, int quantity) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", key("open"));
        body.put("bar_id", bar);
        body.put("table_id", table);
        body.put("reservation_id", reservation);
        body.put("guest_count", 2);
        if (quantity > 0) {
            body.put("items", List.of(Map.of("product_id", wine, "quantity", quantity)));
        }
        return send(clerk, "/api/v1/bar/table-sessions", body);
    }

    /** 员工签发邀请函，一位朋友已接受，门口扫他本人的动态入场码。 */
    private MockHttpServletResponse friendEnters(String reservation) throws Exception {
        ok(send(clerk, "/api/v1/bar/reservations/" + reservation + "/invitation", Map.of("idempotency_key", key("issue"))));
        String member = "invm_arp_" + s + "_" + seq.incrementAndGet();
        jdbc.update("INSERT INTO bar_reservation_invitation_members(id,reservation_id,bar_id,member_identifier,is_holder,status,confirmed_at,created_at,updated_at)"
                + " VALUES(?,?,?,?,FALSE,'confirmed',now(),now(),now())", member, reservation, bar, "friend_" + member);
        return send(clerk, "/api/v1/bar/reservations/" + reservation + "/invitation/entry-verify", Map.of(
                "idempotency_key", key("entry"),
                "credential_payload", signer.entryCode(member, reservation, Instant.now().plusSeconds(60)),
                "point_id", bar, "business_context", Map.of("bar_id", bar)));
    }

    /** 超时作业对单笔订台的处理（BarReservationTimeoutJob 逐笔一个事务），时刻由用例传入。 */
    private boolean timeoutJobAt(String reservation, Instant at) {
        return Boolean.TRUE.equals(new TransactionTemplate(transactions).execute(status -> entry.expireOverdue(reservation, at)));
    }

    private BarReservationRecord found(String reservation) {
        return bars.findReservationById(reservation).orElseThrow();
    }

    private String key(String tag) {
        return "arp-" + tag + "-" + seq.incrementAndGet() + "-" + s;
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
