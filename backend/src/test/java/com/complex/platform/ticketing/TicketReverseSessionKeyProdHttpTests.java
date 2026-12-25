package com.complex.platform.ticketing;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.amusement.AmusementBusinessDayService;
import com.complex.platform.amusement.AmusementRepository;
import com.complex.platform.amusement.AmusementSessionLifecycleService;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.settlement.SettlementExpiryJob;
import com.complex.platform.support.AppendOnlyTestBypass;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Instant;
import java.util.List;
import java.util.Map;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 1240 条（BSM:778「多人票……必须在同一场次内核销」）：误刷冲正后没有一次有效核销，也就没有已开启的场次，客人可以换天来。凑够人数按多人票价买的几张当一张多人票看（规矩 115）。
 *
 * <p>prod 档、不开测试事务：登录、取码、刷码核销、冲正、退款申请都走真实 HTTP；「换一天」用夹具把已发生的整体往回挪一天。</p>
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
class TicketReverseSessionKeyProdHttpTests {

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

    private ParkFaultTicketFixture f;
    private String a;
    private String b;
    private RequestPostProcessor supervisor;

    @BeforeEach
    void setUp() throws Exception {
        f = new ParkFaultTicketFixture(mockMvc, jdbc, json, customers, repository, lifecycle, days, reviews);
        businessDays.invalidate();
        a = f.customer();
        b = f.customer();
        supervisor = f.web.staff("usr_rsk_" + f.s, "platform_admin", f.complex, null, "ticket.verify.reverse");
    }

    @AfterEach
    void tearDown() {
        f.close();
    }

    /** ① 双人票甲被误刷、当场冲正：两人换一天来都能进。 */
    @Test
    void bothCanComeAnotherDayAfterTheMistakenScanIsReversed() throws Exception {
        String ticket = f.ticket(a, b);
        String entryA = entry(ticket, 1);
        String entryB = entry(ticket, 2);
        assertThat(f.admit(entryA, a)).isEqualTo("success");
        reverse(entryA);
        f.rewind(1);

        assertThat(f.admit(entryB, b)).isEqualTo("success");
        assertThat(f.admit(entryA, a)).isEqualTo("success");
    }

    /** ② 凑票的两张都进过：只冲正一张，那一场还开着；两张都冲正才一起放开。 */
    @Test
    void combinedTicketsAreReleasedTogether() throws Exception {
        String first = f.ticket(a);
        String order = f.orderOf(first);
        String second = f.parent(order, 2, b);
        jdbc.update("INSERT INTO ticket_price_rules (id, ticket_type_id, variant_type, price_mode, discount_rate, currency, status, eligibility_rule, created_at, updated_at)"
                + " SELECT ?, ticket_type_id, 'group', 'derive_from_calendar_price', 80, 'CNY', 'active', '{\"min_people\": 2}'::jsonb, now(), now()"
                + " FROM ticket_orders WHERE id = ?", "pr_" + order, order);
        jdbc.update("UPDATE ticket_orders SET price_rule_id = ?, quantity = 2 WHERE id = ?", "pr_" + order, order);
        String entryA = entry(first, 1);
        String entryB = entry(second, 1);
        assertThat(f.admit(entryA, a)).isEqualTo("success");
        assertThat(f.admit(entryB, b)).isEqualTo("success");

        reverse(entryB);
        assertThat(List.of(sessionOpen(first), sessionOpen(second))).as("甲还在里面").containsExactly(true, true);
        reverse(entryA);
        assertThat(List.of(sessionOpen(first), sessionOpen(second))).as("都冲正了").containsExactly(false, false);
    }

    /** ③ 双人票两人都进过，只冲正甲：那一场还是乙开着的，甲隔天来照旧被拒。 */
    @Test
    void theSessionStaysOpenWhileTheOtherPersonsEntryStands() throws Exception {
        String ticket = f.ticket(a, b);
        String entryA = entry(ticket, 1);
        String entryB = entry(ticket, 2);
        assertThat(f.admit(entryA, a)).isEqualTo("success");
        assertThat(f.admit(entryB, b)).isEqualTo("success");
        reverse(entryA);
        f.rewind(1);

        assertThat(sessionOpen(ticket)).isTrue();
        assertThat(f.admit(entryA, a)).isEqualTo("MULTI_PERSON_CROSS_SESSION_FORBIDDEN");
    }

    /** ④ 乙没来的份额已随那一场归集入账，事后才冲正甲：不放开，否则乙换天核销会把同一份钱记两遍。 */
    @Test
    void theSessionIsNotReleasedOnceTheAbsentShareIsBooked() throws Exception {
        String ticket = f.ticket(a, b);
        String entryA = entry(ticket, 1);
        String entryB = entry(ticket, 2);
        assertThat(f.admit(entryA, a)).isEqualTo("success");
        f.rewind(2);

        // 别的用例留下的票先挡在外面；整笔回滚，不留归集事实。
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            tx.setRollbackOnly();
            jdbc.update("UPDATE issued_entitlements SET allocated_revenue_cent = NULL WHERE order_id IS NULL OR order_id NOT IN"
                    + " (SELECT id FROM ticket_orders WHERE project_id = ?)", f.complex);
            expiryJob.expireUnverified(Instant.now());
            assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_transactions WHERE entitlement_id = ? AND transaction_type = 'unverified_expired'",
                    Integer.class, entryB)).as("前置：乙的份额已入账").isEqualTo(1);
            reverse(entryA);
            assertThat(sessionOpen(ticket)).isTrue();
        });
    }

    /**
     * ④续 单人票没有同伴要等：没吃的餐饮 50.00 元已随那一场入账，事后才冲正误刷，照样放开，隔天再来大楼、甲酒吧、餐饮都能用；下一轮归集把已入账的那笔冲回，
     * 吃掉的与没吃的合起来还是 50.00 元。改前场次放不开，每一项都被拒，断言即红。
     */
    @Test
    void aSingleGuestCanStillComeBackAfterTheLeftoverIsBooked() throws Exception {
        String ticket = f.ticket(a);
        String order = f.orderOf(ticket);
        String restaurant = "pft_dining_" + f.s;
        String company = "be_pft_" + f.s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'catering', 'active', ?, now(), now())", restaurant, "误刷冲正测试餐厅" + f.s, f.complex);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at) VALUES (?, ?, 'project_company', 'active', now(), now())",
                company, "误刷冲正测试项目公司" + f.s);
        jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", company, f.complex);
        String hall = f.right(ticket, 1, "entry", null, 1, "per_use");
        String bar = entry(ticket, 1);
        String meal = f.right(ticket, 1, "dining", restaurant, 1, "per_use");
        jdbc.update("UPDATE issued_entitlements SET allocated_revenue_cent = 5000 WHERE id = ?", meal);
        try {
            assertThat(f.admit(hall, a)).isEqualTo("success");
            assertThat(f.admit(bar, a)).isEqualTo("success");
            f.rewind(2);
            settle();
            assertThat(money(meal)).as("前置：没吃的已入账").isEqualTo("0|5000");

            reverse(bar);
            assertThat(sessionOpen(ticket)).as("大楼那次还在").isTrue();
            reverse(hall);
            assertThat(sessionOpen(ticket)).isFalse();
            for (String right : List.of(hall, bar, meal)) {
                assertThat(f.admit(right, a)).isEqualTo("success");
            }
            settle();
            settle();
            assertThat(money(meal)).as("核销、未核销").isEqualTo("5000|0");
        } finally {
            AppendOnlyTestBypass.update(jdbc, "DELETE FROM settlement_transactions WHERE order_id = ?", order);
            jdbc.update("DELETE FROM business_entity_projects WHERE business_entity_id = ?", company);
            jdbc.update("DELETE FROM business_entities WHERE id = ?", company);
        }
    }

    /** ⑤ BSM:804「一经开始核销……即不可退款」：冲正只放开场次，首次使用时刻不变，普通退款照旧被拒。 */
    @Test
    void aReversedScanStillCannotBeRefunded() throws Exception {
        String ticket = f.ticket(a);
        String entry = entry(ticket, 1);
        assertThat(f.admit(entry, a)).isEqualTo("success");
        Object firstUsed = f.instance(ticket).get("first_used_at");
        reverse(entry);

        assertThat(sessionOpen(ticket)).isFalse();
        assertThat(f.instance(ticket).get("first_used_at")).isNotNull().isEqualTo(firstUsed);
        assertThat(f.code(f.gate("/api/v1/ticketing/refunds", Map.of("operator_note", "活动取消退票", "evidence_attachment_ids", List.of(), "target_id",
                f.orderOf(ticket), "reason", "活动取消退票", "refund_channel", "original", "ticket_instance_ids", List.of(ticket), "reason_code", "event_cancelled",
                "responsible_entity_id", "be_amusement")))).isEqualTo("TICKET_INSTANCE_VERIFIED_NO_REFUND");
    }

    // ───────── 夹具 ─────────

    private String entry(String ticket, int slot) {
        return f.right(ticket, slot, "entry", f.barA, 1, "per_use");
    }

    /** 主管冲正这条权益那次成功的核销。 */
    private void reverse(String entitlement) {
        String verification = jdbc.queryForObject("SELECT id FROM ticket_verifications WHERE entitlement_id = ? AND status = 'success'",
                String.class, entitlement);
        try {
            f.data(f.staff(supervisor, "/api/v1/ticketing/verifications/" + verification + "/reverse", Map.of("reason", "误刷入场，当场冲正")));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    /** 跑一轮到期归集并提交；别的用例留下的票先挡在外面，跑完放回。 */
    private void settle() {
        new TransactionTemplate(transactions).executeWithoutResult(tx -> {
            jdbc.update("CREATE TEMP TABLE others ON COMMIT DROP AS SELECT id, allocated_revenue_cent AS cent FROM issued_entitlements WHERE allocated_revenue_cent IS NOT NULL"
                    + " AND (order_id IS NULL OR order_id NOT IN (SELECT id FROM ticket_orders WHERE project_id = '" + f.complex + "'))");
            jdbc.update("UPDATE issued_entitlements SET allocated_revenue_cent = NULL WHERE id IN (SELECT id FROM others)");
            expiryJob.expireUnverified(Instant.now());
            jdbc.update("UPDATE issued_entitlements e SET allocated_revenue_cent = o.cent FROM others o WHERE o.id = e.id");
        });
    }

    /** 这份权益已入账的核销净额与未核销合计。 */
    private String money(String entitlement) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(verified_amount_cent) FILTER (WHERE transaction_type <> 'unverified_expired'), 0) || '|' || COALESCE(SUM(unverified_amount_cent), 0)"
                + " FROM settlement_transactions WHERE entitlement_id = ?", String.class, entitlement);
    }

    private boolean sessionOpen(String ticket) {
        return f.instance(ticket).get("first_session_key") != null;
    }
}
