package com.complex.platform.ticketing;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.amusement.AmusementBusinessDayService;
import com.complex.platform.amusement.AmusementRepository;
import com.complex.platform.amusement.AmusementSessionLifecycleService;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.customer.CustomerRecord;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.customer.CustomerSessionRecord;
import com.complex.platform.customer.TicketRewardConfig;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 495、658 条（BSM:746「多次票按每次实际核销次份归属」「同一人次不得重复计算」；BSM:780「每完成一次检票环节（刷码核销成功）消耗一次入场次数并开启一个独立场次窗口」
 * 「其中「当天」「每天」一律按营业日计算」；第十八批裁决 83「也就多天不同场次入内」）：一张票同一人份的次份按营业日统一编号，游乐与各酒吧入场进同一序列——
 * 同一营业日各处核销并为一份，隔天另记一份，冲回的仍占号。
 *
 * <p>prod 档：验票员真实网页登录，客人端取动态码、核销与冲正都是真实 HTTP。酒吧入场把核销取的「现在」定在 2026-01-16（周五）、01-17；游乐与入园只能按真实当下核销，
 * 核销后把这几笔的营业日与时刻整体挪到该日。票内游乐须先完成本场检票（第 219 条），故游乐场景的票面带入园。夹具随测试事务回滚。</p>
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
class PassNightReward495ProdHttpTests {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final LocalDate FRIDAY = LocalDate.of(2026, 1, 16);
    private static final LocalDate SATURDAY = FRIDAY.plusDays(1);

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private AmusementRepository repository;
    @Autowired private AmusementSessionLifecycleService lifecycle;
    @Autowired private AmusementBusinessDayService days;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private TicketVerificationService verifications;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private CustomerRepository customers;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private MockMvc mockMvc;

    private final String s = String.valueOf(System.nanoTime());
    private final String barA = "pnr_bar_a_" + s;
    private final String barB = "pnr_bar_b_" + s;
    private final String member = "pnr_mem_" + s;
    private AmusementTicketJdbcFixture.Data ride;
    private RequestPostProcessor gate;
    private int seq;

    @BeforeEach
    void setUp() throws Exception {
        ride = AmusementTicketJdbcFixture.seed(jdbc, repository, lifecycle, days, reviews, 1, "per_use", 10);
        SecurityContextHolder.clearContext();
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', 'active', ?, now(), now()), (?, ?, 'bar', 'active', ?, now(), now())",
                barA, "通票甲吧" + s, ride.complex(), barB, "通票乙吧" + s, ride.complex());
        Instant now = Instant.now();
        customers.saveCustomer(new CustomerRecord(member, "139" + String.format("%08d", Math.floorMod(s.hashCode(), 100_000_000)), "***", "active", null,
                now, now, now));
        customers.saveSession(new CustomerSessionRecord("sess_" + member, member, "tok_" + member, "miniapp", now, now.plusSeconds(3600), "active"));
        rule("national", null, null, new TicketRewardConfig.Values(null, null, null, 24, 1, 720, BigDecimal.ONE, new BigDecimal("0.001"),
                new BigDecimal("100"), "pnr_receiver", null, null, null, List.of()));
        gate = new WebLoginFixture(mockMvc, jdbc).staff("usr_pnr_" + s, "platform_admin", ride.complex(), null,
                "verification.execute", "amusement.verification.execute", "ticket.verify.reverse");
    }

    @AfterEach
    void systemClock() {
        at(null);
        businessDays.invalidate();
        SecurityContextHolder.clearContext();
    }

    /**
     * 495①：两次票周五 22:00 甲吧、周六 22:00 乙吧，两晚各记一份，编号 1、2（单次票第二晚不能再进，第 1239 条）。改前两条权益各自第 1 次核销都编 1、第二晚并进
     * 第一晚：断言红。
     */
    @Test
    void eachNightAtAnotherBarEarnsItsOwnShare() throws Exception {
        String ticket = pass(1);
        String first = entitlement(ticket, 1, "admission", barA, 2, null);
        String second = entitlement(ticket, 1, "admission", barB, 2, null);

        admitAt(first, FRIDAY, 22, 0);
        String saturday = admitAt(second, SATURDAY, 22, 0);

        assertThat(shares(ticket)).as("第二晚另记一份").containsExactly("1|1", "1|2");
        assertThat(shareOf(saturday)).isEqualTo(2);
        assertThat(growth()).isEqualTo(14);
    }

    /** 495②（守护）：周五 22:00 甲吧、周六 01:30 乙吧属同一营业日，一份奖励挂两笔核销。 */
    @Test
    void sameBusinessNightAtTwoBarsIsOneShare() throws Exception {
        String ticket = pass(1);
        String first = entitlement(ticket, 1, "admission", barA, 1, null);
        String second = entitlement(ticket, 1, "admission", barB, 1, null);

        String friday = admitAt(first, FRIDAY, 22, 0);
        String afterMidnight = admitAt(second, SATURDAY, 1, 30);

        assertThat(shares(ticket)).containsExactly("1|1");
        assertThat(shareOf(friday)).isEqualTo(1);
        assertThat(shareOf(afterMidnight)).isEqualTo(1);
        assertThat(growth()).isEqualTo(7);
    }

    /** 495③（守护）：周五甲吧核销后冲正再刷，之后同晚去乙吧：仍归第 1 份，有效奖励只有一份。 */
    @Test
    void readmissionAfterReversalKeepsThatNightsShare() throws Exception {
        String ticket = pass(1);
        String first = entitlement(ticket, 1, "admission", barA, 1, null);
        String second = entitlement(ticket, 1, "admission", barB, 1, null);

        String mistaken = admitAt(first, FRIDAY, 22, 0);
        data(postJson("/api/v1/ticketing/verifications/" + mistaken + "/reverse", Map.of("idempotency_key", "pnr-rev-" + s, "reason", "扫错客人，冲正重刷")));
        assertThat(shares(ticket)).as("前置：误刷那份已冲回").isEmpty();
        String again = admitAt(first, FRIDAY, 22, 10);
        String other = admitAt(second, FRIDAY, 23, 30);

        assertThat(shares(ticket)).containsExactly("1|1");
        assertThat(shareOf(again)).isEqualTo(1);
        assertThat(shareOf(other)).isEqualTo(1);
        assertThat(growth()).isEqualTo(7);
    }

    /**
     * 495④（ENUM:187 营业日起止「按每个项目、每家酒吧可配」）：甲吧按出厂 10:00 切换、乙吧配成 08:00。周六 09:00 在乙吧已是周六，另记第 2 份；另一张票周六 09:00
     * 在甲吧仍是周五，与前晚乙吧并为一份。改前第一张票只有一份：断言红。
     */
    @Test
    void eachBarUsesItsOwnBusinessDayCutoff() throws Exception {
        Instant effective = Instant.parse("2020-01-01T00:00:00Z");
        jdbc.update("""
                INSERT INTO bar_business_day_configs(id,bar_id,project_id,version,cutoff_hour,min_cutoff_hour,max_cutoff_hour,
                  close_hour,min_close_hour,max_close_hour,effective_at,status,reason,created_by,created_at,decided_by,decided_at)
                VALUES(?,?,?,'V0.01',8,0,23,7,0,23,?,'approved','测试已批准版本','pnr_requester',?,'usr_master',?)
                """, "bbd_pnr_" + s, barB, ride.complex(), Timestamp.from(effective), Timestamp.from(effective.minusSeconds(7200)),
                Timestamp.from(effective.minusSeconds(3600)));
        businessDays.invalidate();
        String ticket = pass(1);
        String ticket2 = pass(1);

        admitAt(entitlement(ticket, 1, "admission", barA, 1, null), FRIDAY, 22, 0);
        admitAt(entitlement(ticket, 1, "admission", barB, 1, null), SATURDAY, 9, 0);
        admitAt(entitlement(ticket2, 1, "admission", barB, 1, null), FRIDAY, 22, 0);
        admitAt(entitlement(ticket2, 1, "admission", barA, 1, null), SATURDAY, 9, 0);

        assertThat(shares(ticket)).as("乙吧 08:00 起已是周六").containsExactly("1|1", "1|2");
        assertThat(shares(ticket2)).as("甲吧 10:00 前仍是周五").containsExactly("1|1");
    }

    /** 658①：跨域组合票周五下午入园玩游乐日票、周六 22:00 去甲吧：两份，编号 1、2。改前酒吧那条第 1 次核销也编 1、并进周五：断言红。 */
    @Test
    void amusementDayThenBarNightAreTwoShares() throws Exception {
        String ticket = pass(1);
        String park = entitlement(ticket, 1, "entry", null, 2, null);
        String wheel = entitlement(ticket, 1, "amusement_pass", null, 2, "unlimited_in_day");
        String bar = entitlement(ticket, 1, "admission", barA, 1, null);

        admitToday(park);
        admitToday(wheel);
        moveTodayTo(ticket, FRIDAY);
        String saturday = admitAt(bar, SATURDAY, 22, 0);

        assertThat(shares(ticket)).containsExactly("1|1", "1|2");
        assertThat(shareOf(saturday)).isEqualTo(2);
        assertThat(growth()).isEqualTo(14);
    }

    /** 658②（守护）：周五下午玩两个游乐项目、周五 22:00 去甲吧，同一营业日只有一份。 */
    @Test
    void twoRidesAndBarInOneBusinessDayAreOneShare() throws Exception {
        String ticket = pass(1);
        String park = entitlement(ticket, 1, "entry", null, 2, null);
        String wheel = entitlement(ticket, 1, "amusement_pass", null, 2, "unlimited_in_day");
        String coaster = entitlement(ticket, 1, "amusement_pass", null, 2, "unlimited_in_day");
        String bar = entitlement(ticket, 1, "admission", barA, 1, null);

        admitToday(park);
        admitToday(wheel);
        admitToday(coaster);
        moveTodayTo(ticket, FRIDAY);
        String night = admitAt(bar, FRIDAY, 22, 0);

        assertThat(shares(ticket)).containsExactly("1|1");
        assertThat(shareOf(night)).isEqualTo(1);
        assertThat(growth()).isEqualTo(7);
    }

    /** 658③：周五游乐、周六游乐、周六晚甲吧：两份，酒吧那笔并进周六第 2 份。改前酒吧那笔并进周五第 1 份：断言红。 */
    @Test
    void barNightJoinsThatDaysAmusementShare() throws Exception {
        String ticket = pass(1);
        String park = entitlement(ticket, 1, "entry", null, 2, null);
        String wheel = entitlement(ticket, 1, "amusement_pass", null, 2, "unlimited_in_day");
        String bar = entitlement(ticket, 1, "admission", barA, 1, null);

        admitToday(park);
        admitToday(wheel);
        moveTodayTo(ticket, FRIDAY);
        admitToday(park);
        String secondRide = admitToday(wheel);
        moveTodayTo(ticket, SATURDAY);
        String night = admitAt(bar, SATURDAY, 22, 0);

        assertThat(shares(ticket)).containsExactly("1|1", "1|2");
        assertThat(shareOf(secondRide)).isEqualTo(2);
        assertThat(shareOf(night)).as("并进周六那一份").isEqualTo(2);
    }

    /** 658④（守护）：两人份通票，第二人份的编号独立从 1 起。 */
    @Test
    void secondPersonNumbersFromOne() throws Exception {
        String ticket = pass(2);
        String mine = entitlement(ticket, 1, "admission", barA, 1, null);
        String other = entitlement(ticket, 2, "admission", barA, 1, null);

        admitAt(mine, FRIDAY, 22, 0);
        admitAt(other, FRIDAY, 22, 10);

        assertThat(shares(ticket)).containsExactly("1|1", "2|1");
    }

    // ───────── 夹具 ─────────

    /** 会员名下已付款出票的通票（people 人），票种配了积分 100、成长值 7；返回父票编号。 */
    private String pass(int people) throws Exception {
        String key = (++seq) + "_" + s;
        String type = "pnr_tt_" + key;
        String order = "pnr_to_" + key;
        String ticket = "pnr_ti_" + key;
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, status, created_at, updated_at)"
                + " VALUES (?, '次份编号测试通票', 'fixed', 'active', now(), now())", type);
        jdbc.update("INSERT INTO ticket_orders (id, order_no, customer_id, ticket_type_id, project_id, quantity, sales_channel, amount_cent, pay_status,"
                + " issue_status, status, paid_at, created_at, updated_at) VALUES (?, ?, ?, ?, ?, 1, 'web', 0, 'paid', 'issued', 'created', ?, ?, now())",
                order, order, member, type, ride.complex(), Timestamp.from(RULES), Timestamp.from(RULES));
        jdbc.update("INSERT INTO ticket_instances (id, ticket_no, order_id, ticket_type_id, seq_in_order, num_people, total_times, status, created_at,"
                + " updated_at) VALUES (?, ?, ?, ?, 1, ?, 2, 'active', now(), now())", ticket, ticket, order, type, people);
        for (int slot = 1; slot <= people; slot++) {
            jdbc.update("INSERT INTO ticket_slot_holders (parent_ticket_id, slot_index, holder_customer_id, created_at, updated_at) VALUES (?, ?, ?, now(), now())",
                    ticket, slot, member);
        }
        rule("points", type, ride.complex(), fixed(100L));
        rule("growth", type, ride.complex(), fixed(7L));
        return ticket;
    }

    private String entitlement(String ticket, int slot, String entitlementType, String merchant, int times, String window) {
        String id = "pnr_e_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, merchant_id, created_at,"
                + " updated_at) VALUES (?, '次份编号测试权益', ?, ?, 5500, 'active', ?, now(), now())", "tpl_" + id, entitlementType, times, merchant);
        jdbc.update("""
                INSERT INTO issued_entitlements (id, ticket_type_id, order_id, entitlement_template_id, entitlement_code, entitlement_type, merchant_id,
                    total_times, used_times, value_amount_cent, allocated_revenue_cent, status, consumption_window, valid_from, valid_to, parent_ticket_id,
                    slot_index, created_at, updated_at)
                SELECT ?, ticket_type_id, order_id, ?, ?, ?, ?, ?, 0, 5500, 0, 'active', ?, ?, now() + interval '30 days', id, ?, now(), now()
                  FROM ticket_instances WHERE id = ?""", id, "tpl_" + id, "code_" + id, entitlementType, merchant, times,
                window == null ? "per_use" : window, Timestamp.from(RULES), slot, ticket);
        return id;
    }

    private static final Instant RULES = Instant.parse("2026-01-01T00:00:00Z");

    private static TicketRewardConfig.Values fixed(long value) {
        return new TicketRewardConfig.Values(value, 0L, 100000L, null, null, null, null, null, null, null, null, null, null, List.of());
    }

    private void rule(String kind, String type, String project, TicketRewardConfig.Values values) throws Exception {
        jdbc.update("INSERT INTO ticket_reward_config_versions (id, kind, ticket_type_id, project_id, version, payload, effective_at, published_at, status,"
                + " created_by, created_at, approved_at) VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, 'approved', 'test-reviewer', ?, ?)",
                "pnr_rc_" + UUID.randomUUID().toString().replace("-", ""), kind, type, project, "V" + (System.nanoTime() % 1_000_000) + ".01",
                json.writeValueAsString(values), Timestamp.from(RULES), Timestamp.from(RULES.minusSeconds(60)), Timestamp.from(RULES.minusSeconds(120)),
                Timestamp.from(RULES.minusSeconds(90)));
    }

    /** 把核销取的「现在」定在 when（null 复原系统时钟）。 */
    private void at(Instant when) {
        ReflectionTestUtils.setField((Object) AopTestUtils.getTargetObject(verifications), "clock",
                when == null ? Clock.systemUTC() : Clock.fixed(when, ZoneOffset.UTC));
    }

    private String admitAt(String entitlement, LocalDate date, int hour, int minute) throws Exception {
        at(date.atTime(hour, minute).atZone(ZONE).toInstant());
        return admit(entitlement);
    }

    private String admitToday(String entitlement) throws Exception {
        at(null);
        return admit(entitlement);
    }

    /** 会员在客人端取动态码，验票员扫码核销，返回核销编号。 */
    private String admit(String entitlement) throws Exception {
        String code = data(mockMvc.perform(get("/api/v1/customer/tickets/" + entitlement + "/qr").header("X-Terminal-Type", "miniapp")
                .header("X-Customer-Token", "tok_" + member)).andReturn()).path("credential_token").asText();
        JsonNode result = data(postJson("/api/v1/ticketing/verifications", Map.of("idempotency_key", "pnr-ver-" + (++seq) + "-" + s, "credential_type", "qr",
                "credential_payload", code, "device_id", ride.device(), "point_id", ride.point(),
                "business_context", Map.of("scenario", "ticket_checkin", "staff_id", "gate"))));
        assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("success");
        return result.path("id").asText();
    }

    /** 把这张票刚按真实当下核销的入园与游乐整体挪到 date 那个营业日。 */
    private void moveTodayTo(String ticket, LocalDate date) {
        LocalDate today = businessDays.businessDate(ride.complex(), null, Instant.now());
        int shift = Math.toIntExact(ChronoUnit.DAYS.between(date, today));
        String mine = "entitlement_id IN (SELECT id FROM issued_entitlements WHERE parent_ticket_id = ?)";
        jdbc.update("UPDATE ticket_verifications SET created_at = created_at - make_interval(days => ?) WHERE created_at > now() - interval '1 day' AND " + mine,
                shift, ticket);
        jdbc.update("UPDATE amusement_verifications SET business_date = CAST(? AS date) WHERE business_date = CAST(? AS date) AND " + mine,
                date.toString(), today.toString(), ticket);
        jdbc.update("""
                UPDATE entitlement_business_day_activations SET business_date = business_date - ?,
                    business_start_at = business_start_at - make_interval(days => ?), business_end_at = business_end_at - make_interval(days => ?),
                    first_activated_at = first_activated_at - make_interval(days => ?)
                 WHERE business_date = CAST(? AS date) AND\s""" + mine, shift, shift, shift, shift, today.toString(), ticket);
    }

    /** 这张票有效的成长值份：人份|次份编号。 */
    private List<String> shares(String ticket) {
        return jdbc.queryForList("SELECT slot_index || '|' || use_index FROM ticket_use_rewards WHERE parent_ticket_id = ? AND growth > 0"
                + " AND status IN ('pending', 'confirmed') ORDER BY slot_index, use_index", String.class, ticket);
    }

    private Integer shareOf(String verification) {
        return jdbc.queryForObject("SELECT r.use_index FROM ticket_reward_uses u JOIN ticket_use_rewards r ON r.id = u.reward_id WHERE u.verification_id = ?",
                Integer.class, verification);
    }

    private long growth() {
        return customers.findPointsByCustomerId(member).orElseThrow().keepThresholdProgress();
    }

    private MvcResult postJson(String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post(path).with(gate).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))).andReturn();
    }

    private JsonNode data(MvcResult result) throws Exception {
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as(result.getRequest().getRequestURI() + "：" + body).isEqualTo(200);
        return json.readTree(body).path("data");
    }
}
