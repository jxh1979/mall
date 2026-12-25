package com.complex.platform.ticketing;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.customer.CustomerRecord;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.customer.CustomerStoredValueAccountRecord;
import com.complex.platform.customer.StoredValueService;
import com.complex.platform.customer.TicketRewardConfig;
import com.complex.platform.support.PaymentConfirmationFixture;
import com.complex.platform.support.TestSecurityActors;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 1183 条（BSM:804「多人通票已按安全例外退过部分客人的人均分摊额后，整票从未核销，又遇到五种普通退款情形之一的，其余客人的余额按普通退款审批一次退清，金额为整票实付
 * 减去已成功退还的人均分摊额；之前的退款还没到账或者失败的，先处理完再办理」「最高权限逐笔放行不解除已开始核销后的退款禁止」）：安全例外退过一位客人的 4 人通票，其余客人的
 * 余额一次退清；反过来整张票已在退或已退的，不能再批安全例外。
 *
 * <p>prod 档：员工与最高权限都是真实网页登录，登记、批准、确认拨付、扫码核销都走 HTTP；付款确认用夹具补。预期失败的请求放进保存点发，夹具随测试事务回滚。</p>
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
class TicketSafetyThenOrdinaryRefundProdHttpTests {

    private static final String REFUNDS = "/api/v1/ticketing/refunds";
    private static final String EVENTS = "/api/v1/ticketing/safety-events";
    private static final String MASTER = SessionIssuer.MASTER_USER_ID;
    private static final Timestamp PAID = Timestamp.from(Instant.parse("2026-01-16T12:00:00Z"));
    private static final Timestamp RULES = Timestamp.from(Instant.parse("2026-01-01T00:00:00Z"));
    private static final Timestamp VALID_TO = Timestamp.from(Instant.parse("2099-12-31T16:00:00Z"));

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private CustomerRepository customers;
    @Autowired private StoredValueService storedValue;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "sor_p_" + s;
    private final String bar = "sor_bar_" + s;
    private final String member = "sor_mem_" + s;
    private final String entity = "sor_be_" + s;
    private final String device = "sor_dev_" + s;
    private final String type = "sor_tt_" + s;
    private final String order = "sor_o_" + s;
    private RequestPostProcessor clerk;
    private RequestPostProcessor reviewer;
    private RequestPostProcessor master;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "余额退票综合体" + s);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', 'active', ?, now(), now())", bar, "余额退票酒吧" + s, project);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, '余额退票责任公司', 'project_company', 'active', now(), now())", entity);
        jdbc.update("INSERT INTO terminal_devices (id, device_id, device_code, terminal_type, binding_scope, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'kiosk', 'venue', 'bound', now(), now())", device, device, device);
        Instant now = Instant.now();
        customers.saveCustomer(new CustomerRecord(member, "139" + String.format("%08d", Math.floorMod(s.hashCode(), 100_000_000)), "***", "active", null,
                now, now, now));
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, status, created_at, updated_at)"
                + " VALUES (?, '余额退票测试四人通票', 'fixed', 'active', now(), now())", type);
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, merchant_id, created_at,"
                + " updated_at) VALUES (?, '酒吧入场', 'admission', 1, 0, 'active', ?, now(), now()), (?, '酒水', 'drink', 1, 0, 'active', ?, now(), now())",
                "sor_tpl_admission_" + s, bar, "sor_tpl_drink_" + s, bar);
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        clerk = web.staff("usr_sor_clerk_" + s, "platform_admin", project, null, "ticket.refund.request", "verification.execute");
        reviewer = web.staff("usr_sor_review_" + s, "platform_admin", project, null, "ticket.refund.approve");
        master = web.master();
    }

    @AfterEach
    void clearActor() {
        TestSecurityActors.clear();
    }

    /**
     * 1183-R1①：4 人票实付 400.00 元，1 人按安全例外退的 100.00 元已到账，场次取消后其余客人退 300.00 元，到账后整张票已退，两单合计 400.00 元；四份待确认积分
     * 按两张退款单各冲各的，票池快照只在整张退完时作废。改前指定不指定这张票都是「没有可退的票」：断言红。
     */
    @Test
    void restOfThePassIsRefundedOnceAfterSafetyRefundArrived() throws Exception {
        String ticket = pass(1, 40_000L, 1);
        rule("points", type, project, new TicketRewardConfig.Values(100L, 0L, 100000L, null, null, null, null, null, null, null, null, null, null, List.of()));
        rule("national", null, null, new TicketRewardConfig.Values(null, null, null, 24, 1, 720, BigDecimal.ONE, new BigDecimal("0.001"),
                new BigDecimal("100"), "sor_receiver", null, null, null, List.of()));
        events.publishEvent(new TicketRewardFacts.Issued(order));
        assertThat(poolSnapshots()).as("前置：出票时入了票池").containsExactly("active");

        String first = safetyRefund(ticket, 1);
        assertThat(amount(first)).isEqualTo(10_000L);
        confirmPayout(first);
        assertThat(poolSnapshots()).as("只退了一位客人，票池照旧").containsExactly("active");

        JsonNode rest = data(refund(null, null, "event_cancelled"));
        assertThat(rest.path("refund_amount_cent").asLong()).isEqualTo(30_000L);
        String second = rest.path("id").asText();
        assertThat(status("ticket_instances", ticket)).isEqualTo("refund_pending");
        data(send(reviewer, REFUNDS + "/" + second + "/approve", approval()));
        confirmPayout(second);

        assertThat(status("ticket_instances", ticket)).isEqualTo("refunded");
        assertThat(entitlements(ticket)).containsOnly("refunded|0");
        assertThat(jdbc.queryForObject("SELECT sum(refund_amount_cent) FROM ticket_refunds WHERE target_id = ? AND status = 'success'", Long.class, order))
                .isEqualTo(40_000L);
        assertThat(jdbc.queryForList("SELECT slot_index || '|' || status || '|' || reversal_source FROM ticket_use_rewards WHERE parent_ticket_id = ?"
                + " AND kind = 'points' ORDER BY slot_index", String.class, ticket))
                .containsExactly("1|cancelled|ticket_refund:" + first, "2|cancelled|ticket_refund:" + second, "3|cancelled|ticket_refund:" + second,
                        "4|cancelled|ticket_refund:" + second);
        assertThat(poolSnapshots()).containsExactly("void");
    }

    /** 1183-R1②：安全例外批了、钱还没到账，指定这张票和不指定各申请一次都拦下，票和其余客人的权益不变、没有新退款单。改前报的是「没有可退的票」：断言红。 */
    @Test
    void unsettledSafetyRefundIsHandledFirst() throws Exception {
        String ticket = pass(1, 40_000L, 1);
        safetyRefund(ticket, 1);
        List<String> before = entitlements(ticket);

        for (List<String> chosen : java.util.Arrays.asList(List.of(ticket), null)) {
            MvcResult refused = isolated(() -> refund(chosen, null, "event_cancelled"));
            assertRefused(refused, 409, "TICKET_SAFETY_REFUND_UNSETTLED");
            assertThat(body(refused).path("message").asText()).isEqualTo("票 " + ticket + " 按安全例外退的钱还没到账，先处理完再办理");
        }
        assertThat(status("ticket_instances", ticket)).isEqualTo("active");
        assertThat(entitlements(ticket)).isEqualTo(before);
        assertThat(refundCount()).isEqualTo(1);
    }

    /** 1183-R1③（守护，BSM:804「最高权限逐笔放行不解除已开始核销后的退款禁止」）：其余客人里有一位已入场，普通退款和最高权限逐笔放行都不行。 */
    @Test
    void anotherGuestAlreadyInsideBlocksTheRest() throws Exception {
        String ticket = pass(1, 40_000L, 1);
        confirmPayout(safetyRefund(ticket, 1));
        enter(ticket, 2);

        assertRefused(isolated(() -> refund(List.of(ticket), null, "event_cancelled")), 409, "TICKET_INSTANCE_VERIFIED_NO_REFUND");
        assertRefused(isolated(() -> refund(null, null, "event_cancelled")), 409, "TICKET_INSTANCE_VERIFIED_NO_REFUND");
        assertRefused(isolated(() -> refund(List.of(ticket), null, "master_override")), 409, "TICKET_INSTANCE_VERIFIED_NO_REFUND");
    }

    /** 1183-R1④（守护，BSM:804 前提是「整票从未核销」）：出事客人本人先入了场，其余客人没用过，余额也不能退。 */
    @Test
    void safetyGuestWhoEnteredBlocksTheRest() throws Exception {
        String ticket = pass(1, 40_000L, 1);
        enter(ticket, 1);
        confirmPayout(safetyRefund(ticket, 1));

        assertThat(entitlements(ticket)).as("出事客人用过的入场权益照旧留着").startsWith("active|1", "refunded|0", "active|0");
        assertRefused(isolated(() -> refund(List.of(ticket), null, "event_cancelled")), 409, "TICKET_INSTANCE_VERIFIED_NO_REFUND");
        assertRefused(isolated(() -> refund(null, null, "event_cancelled")), 409, "TICKET_INSTANCE_VERIFIED_NO_REFUND");
    }

    /** 1183-R1⑤：储值卡付的 400.00 元，两次退款都当场回原卡，100.00＋300.00 合计正好是原扣款，本金、赠送金都回到原数。改前第二次退不了：断言红。 */
    @Test
    void storedValuePaymentGoesBackToTheSameCard() throws Exception {
        String ticket = pass(1, 40_000L, 1);
        String account = "sor_sv_" + s;
        Instant now = Instant.now();
        customers.saveStoredValueAccount(new CustomerStoredValueAccountRecord(account, member, project, null, 45_000L, "active", now, now, null,
                30_000L, 15_000L));
        TestSecurityActors.asPlatformAdmin("usr_sor_cashier_" + s);
        String paid = storedValue.consumeInternal(member, project, null, 40_000L, "票务订单储值支付 " + order, "ticketsv_" + order).id();
        TestSecurityActors.clear();
        jdbc.update("INSERT INTO ticket_payment_intents (id, business_order_type, business_order_id, amount_cent, currency, channel, status, created_at, updated_at)"
                + " VALUES (?, 'ticket_order', ?, 40000, 'CNY', 'stored_value', 'succeeded', now(), now())", paid, order);

        assertThat(status("ticket_refunds", safetyRefund(ticket, 1))).as("回卡即到账").isEqualTo("success");
        JsonNode rest = data(refund(List.of(ticket), 30_000L, "event_cancelled"));
        data(send(reviewer, REFUNDS + "/" + rest.path("id").asText() + "/approve", approval()));

        assertThat(status("ticket_refunds", rest.path("id").asText())).isEqualTo("success");
        assertThat(status("ticket_instances", ticket)).isEqualTo("refunded");
        assertThat(jdbc.queryForList("SELECT principal_cent + bonus_cent FROM customer_stored_value_transactions WHERE account_id = ?"
                + " AND txn_type = 'consume_reversal' AND original_txn_id = ? ORDER BY 1", Long.class, account, paid)).containsExactly(10_000L, 30_000L);
        assertThat(jdbc.queryForMap("SELECT principal_cent, bonus_cent FROM customer_stored_value_accounts WHERE id = ?", account))
                .containsEntry("principal_cent", 30_000L).containsEntry("bonus_cent", 15_000L);
    }

    /** 1183-R1⑥（守护）：同单两张票，甲票有人入过场、安全例外还没到账，乙票没用过：不指定票申请只退乙票 400.00 元，不被甲票拦住。 */
    @Test
    void otherTicketOfTheOrderIsNotHeldUp() throws Exception {
        String used = pass(1, 80_000L, 2);
        String unused = ticket(2);
        enter(used, 2);
        safetyRefund(used, 1);

        JsonNode saved = data(refund(null, null, "event_cancelled"));

        assertThat(saved.path("refund_amount_cent").asLong()).isEqualTo(40_000L);
        assertThat(status("ticket_instances", unused)).isEqualTo("refund_pending");
        assertThat(status("ticket_instances", used)).isEqualTo("active");
    }

    /** 1183-R1⑦：余额只有 300.00 元，请求里按整票写 400.00 元的拒绝。改前报的是「没有可退的票」：断言红。 */
    @Test
    void wholeTicketAmountIsRefusedForTheRest() throws Exception {
        String ticket = pass(1, 40_000L, 1);
        confirmPayout(safetyRefund(ticket, 1));

        assertRefused(isolated(() -> refund(List.of(ticket), 40_000L, "event_cancelled")), 400, "REFUND_AMOUNT_MISMATCH");
    }

    /** 1183-R2①：安全事件登记后没批，整张票先按普通退款退了（到账前、到账后各批一次）：都批不了，没有第二张退款单，事件仍待批准。改前会再退 100.00 元：断言红。 */
    @Test
    void safetyEventCannotBeApprovedAfterWholeTicketRefund() throws Exception {
        String ticket = pass(1, 40_000L, 1);
        String event = safetyEvent(ticket, 1);
        String whole = data(refund(null, null, "event_cancelled")).path("id").asText();
        data(send(reviewer, REFUNDS + "/" + whole + "/approve", approval()));
        assertThat(amount(whole)).isEqualTo(40_000L);

        assertRefused(isolated(() -> approveEvent(event)), 409, "TICKET_INSTANCE_REFUND_IN_PROGRESS");
        confirmPayout(whole);
        assertRefused(isolated(() -> approveEvent(event)), 409, "TICKET_INSTANCE_REFUND_IN_PROGRESS");

        assertThat(refundCount()).isEqualTo(1);
        assertThat(status("ticket_safety_events", event)).isEqualTo("pending");
    }

    /** 1183-R2②：整张票的普通退款还在待审，安全事件批不了；普通退款驳回后再批就过，父票仍可用，另一位客人照常入场。改前待审时也能批：断言红。 */
    @Test
    void safetyEventWaitsForTheWholeTicketDecision() throws Exception {
        String ticket = pass(1, 40_000L, 1);
        String event = safetyEvent(ticket, 1);
        String whole = data(refund(null, null, "event_cancelled")).path("id").asText();
        assertRefused(isolated(() -> approveEvent(event)), 409, "TICKET_INSTANCE_REFUND_IN_PROGRESS");

        data(send(reviewer, REFUNDS + "/" + whole + "/reject", approval()));
        assertThat(amount(data(approveEvent(event)).path("refund_id").asText())).isEqualTo(10_000L);

        assertThat(status("ticket_instances", ticket)).isEqualTo("active");
        enter(ticket, 2);
    }

    // ───────── 最高权限本人办理 ─────────

    /**
     * 1223-R1（BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批」）：老板给没用过的 388.00 元票提退款，当场已批准、等原路打款，审批人记本人；
     * 同一张票再提被拒。改前停在待审批，谁也批不了：断言红。
     */
    @Test
    void masterOwnRefundIsApprovedOnTheSpot() throws Exception {
        String ticket = pass(1, 38_800L, 1);

        JsonNode refund = data(refundBy(master, List.of(ticket), null, "master_override"));

        assertThat(refund.path("status").asText()).isEqualTo("approved");
        assertThat(refund.path("refund_amount_cent").asLong()).isEqualTo(38_800L);
        assertThat(refund.path("requested_by").asText()).isEqualTo(MASTER);
        assertThat(refund.path("approved_by").asText()).isEqualTo(MASTER);
        assertThat(refund.path("approved_at").isTextual()).isTrue();
        assertThat(status("ticket_instances", ticket)).isEqualTo("refunded");
        assertThat(isolated(() -> refundBy(master, List.of(ticket), null, "event_cancelled")).getResponse().getStatus()).isEqualTo(409);
        assertThat(refundCount()).isEqualTo(1);
        assertThat(audits("ticket_refund", refund.path("id").asText())).as("申请、批准各一条").containsExactly("ticket_refund.approved|" + MASTER, "ticket_refund.requested|" + MASTER);
        confirmPayout(refund.path("id").asText());
    }

    /** 1223-R1（守护，BSM:804「最高权限逐笔放行不解除已开始核销后的退款禁止」）：有人入过场的票，最高权限本人提普通退款也不行。 */
    @Test
    void masterOwnRefundOfAUsedTicketIsStillRefused() throws Exception {
        String ticket = pass(1, 38_800L, 1);
        enter(ticket, 2);

        for (String reason : List.of("event_cancelled", "master_override")) {
            assertRefused(isolated(() -> refundBy(master, List.of(ticket), null, reason)), 409, "TICKET_INSTANCE_VERIFIED_NO_REFUND");
        }
    }

    /** 1223-R2①②：老板当晚登记安全事件，返回就是已批准、依据最高权限，那位客人的 97.00 元退款单同时生成；登记与批准各留一条痕，同一请求重发不多出来。改前停在待批准：断言红。 */
    @Test
    void masterOwnSafetyEventIsApprovedOnTheSpot() throws Exception {
        String ticket = pass(1, 38_800L, 1);
        Map<String, Object> request = safetyRequest(ticket, 1);

        JsonNode event = data(send(master, EVENTS, request));

        assertThat(event.path("status").asText()).isEqualTo("approved");
        assertThat(event.path("approver_basis").asText()).isEqualTo("master");
        assertThat(event.path("approved_by").asText()).isEqualTo(MASTER);
        assertThat(amount(event.path("refund_id").asText())).isEqualTo(9_700L);
        String id = event.path("id").asText();
        assertThat(audits("ticket_safety_event", id)).containsExactly("ticket_safety_event.approved|" + MASTER, "ticket_safety_event.requested|" + MASTER);

        assertThat(data(send(master, EVENTS, request)).path("id").asText()).isEqualTo(id);
        assertThat(refundCount()).isEqualTo(1);
        assertThat(audits("ticket_safety_event", id)).hasSize(2);
    }

    /** 1223-R2③：多次票由最高权限登记，当场恢复 1 次，不退钱。 */
    @Test
    void masterOwnSafetyEventRestoresOneVisitOfAMultiVisitPass() throws Exception {
        String ticket = pass(1, 38_800L, 1);
        jdbc.update("UPDATE ticket_instances SET total_times = 3 WHERE id = ?", ticket);
        enter(ticket, 1);

        JsonNode event = data(send(master, EVENTS, safetyRequest(ticket, 1)));

        assertThat(event.path("status").asText() + "|" + event.path("outcome").asText()).isEqualTo("approved|restore");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM amusement_fault_compensation_items WHERE safety_event_id = ? AND status = 'issued'", Integer.class,
                event.path("id").asText())).isEqualTo(1);
        assertThat(refundCount()).isZero();
    }

    // ───────── 办理 ─────────

    /** 普通退款申请；chosen 为空＝不指定票，amountCent 为空＝不带金额。 */
    private MvcResult refund(List<String> chosen, Long amountCent, String reasonCode) throws Exception {
        return refundBy(clerk, chosen, amountCent, reasonCode);
    }

    private MvcResult refundBy(RequestPostProcessor who, List<String> chosen, Long amountCent, String reasonCode) throws Exception {
        Map<String, Object> request = new HashMap<>(Map.of("idempotency_key", key(), "target_id", order, "reason", "场次取消退票",
                "reason_code", reasonCode, "responsible_entity_id", entity));
        if (chosen != null) {
            request.put("ticket_instance_ids", chosen);
        }
        if (amountCent != null) {
            request.put("refund_amount_cent", amountCent);
        }
        return send(who, REFUNDS, request);
    }

    private String safetyEvent(String ticket, int slot) throws Exception {
        return data(send(clerk, EVENTS, safetyRequest(ticket, slot))).path("id").asText();
    }

    private Map<String, Object> safetyRequest(String ticket, int slot) {
        return Map.of("idempotency_key", key(), "ticket_instance_id", ticket, "slot_index", slot, "reason", "客人情绪不稳定",
                "situation", "入场前身体不适，家属接走", "responsible_entity_id", entity);
    }

    /** 这条安全事件的留痕：事件名|操作人。 */
    private List<String> audits(String kind, String id) {
        return jdbc.queryForList("SELECT event_name || '|' || actor_id FROM audit_events WHERE business_id = ? AND event_name LIKE ? ORDER BY event_name",
                String.class, id, kind + ".%");
    }

    private MvcResult approveEvent(String event) throws Exception {
        return send(master, EVENTS + "/" + event + "/approve", approval());
    }

    /** 登记并由最高权限批准一位客人的安全例外，返回退款单编号。 */
    private String safetyRefund(String ticket, int slot) throws Exception {
        return data(approveEvent(safetyEvent(ticket, slot))).path("refund_id").asText();
    }

    private void confirmPayout(String refund) throws Exception {
        PaymentConfirmationFixture.approved(jdbc, "ticket_refund", refund, amount(refund), "ticket_refund");
        data(send(reviewer, REFUNDS + "/" + refund + "/confirm-payout", Map.of("idempotency_key", key(), "reason", "原路退回成功")));
        assertThat(status("ticket_refunds", refund)).isEqualTo("success");
    }

    /** 该人份扫码入酒吧一次。 */
    private void enter(String ticket, int slot) throws Exception {
        JsonNode result = data(send(clerk, "/api/v1/ticketing/verifications", Map.of("idempotency_key", key(), "credential_type", "qr",
                "credential_payload", TicketCodeFixture.dynamic(jdbc, "code_" + entitlement(ticket, slot, "admission"), TicketCodeFixture.PROD_SECRET),
                "device_id", device, "point_id", bar, "business_context", Map.of())));
        assertThat(result.path("status").asText()).as(result.toString()).isEqualTo("success");
    }

    private Map<String, Object> approval() {
        return Map.of("idempotency_key", key(), "action", "approve", "reason", "核对属实");
    }

    // ───────── 夹具 ─────────

    /** 会员名下已付款的通票订单（quantity 张四人票，共 amountCent 分），先出第 seqInOrder 张；返回父票编号。 */
    private String pass(int seqInOrder, long amountCent, int quantity) {
        jdbc.update("INSERT INTO ticket_orders (id, order_no, customer_id, ticket_type_id, project_id, quantity, sales_channel, amount_cent, pay_status,"
                + " issue_status, status, paid_at, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, 'web', ?, 'paid', 'issued', 'created', ?, ?, now())",
                order, order, member, type, project, quantity, amountCent, PAID, PAID);
        return ticket(seqInOrder);
    }

    /** 本单一张 4 人单次票：每人份一条酒吧入场（分摊 60.00 元）、一条酒水（分摊 40.00 元）。 */
    private String ticket(int seqInOrder) {
        String ticket = "sor_t" + seqInOrder + "_" + s;
        jdbc.update("INSERT INTO ticket_instances (id, ticket_no, order_id, ticket_type_id, seq_in_order, num_people, total_times, status, created_at,"
                + " updated_at) VALUES (?, ?, ?, ?, ?, 4, 1, 'active', now(), now())", ticket, ticket, order, type, seqInOrder);
        for (int slot = 1; slot <= 4; slot++) {
            jdbc.update("INSERT INTO ticket_slot_holders (parent_ticket_id, slot_index, holder_customer_id, created_at, updated_at) VALUES (?, ?, ?, now(), now())",
                    ticket, slot, member);
            for (String kind : List.of("admission", "drink")) {
                String id = entitlement(ticket, slot, kind);
                jdbc.update("""
                        INSERT INTO issued_entitlements (id, ticket_type_id, order_id, entitlement_template_id, entitlement_code, entitlement_type, merchant_id,
                            total_times, used_times, value_amount_cent, allocated_revenue_cent, status, valid_from, valid_to, parent_ticket_id, slot_index,
                            created_at, updated_at)
                        VALUES (?, ?, ?, ?, ?, ?, ?, 1, 0, 0, ?, 'active', ?, ?, ?, ?, now(), now())""", id, type, order, "sor_tpl_" + kind + "_" + s,
                        "code_" + id, kind, bar, "admission".equals(kind) ? 6_000L : 4_000L, RULES, VALID_TO, ticket, slot);
            }
        }
        return ticket;
    }

    private static String entitlement(String ticket, int slot, String kind) {
        return ticket + "_" + slot + "_" + kind;
    }

    private void rule(String kind, String ticketType, String ruleProject, TicketRewardConfig.Values values) throws Exception {
        jdbc.update("INSERT INTO ticket_reward_config_versions (id, kind, ticket_type_id, project_id, version, payload, effective_at, published_at, status,"
                + " created_by, created_at, approved_at) VALUES (?, ?, ?, ?, ?, ?::jsonb, ?, ?, 'approved', 'test-reviewer', ?, ?)",
                "sor_rc_" + UUID.randomUUID().toString().replace("-", ""), kind, ticketType, ruleProject, "V" + (System.nanoTime() % 1_000_000) + ".01",
                json.writeValueAsString(values), RULES, before(60), before(120), before(90));
    }

    private static Timestamp before(int seconds) {
        return Timestamp.from(RULES.toInstant().minusSeconds(seconds));
    }

    private String status(String table, String id) {
        return jdbc.queryForObject("SELECT status FROM " + table + " WHERE id = ?", String.class, id);
    }

    private long amount(String refund) {
        return jdbc.queryForObject("SELECT refund_amount_cent FROM ticket_refunds WHERE id = ?", Long.class, refund);
    }

    private int refundCount() {
        return jdbc.queryForObject("SELECT count(*) FROM ticket_refunds WHERE target_id = ?", Integer.class, order);
    }

    /** 这张票的权益，按人份、先入场后酒水：状态|已用次数。 */
    private List<String> entitlements(String ticket) {
        return jdbc.queryForList("SELECT status || '|' || used_times FROM issued_entitlements WHERE parent_ticket_id = ? ORDER BY slot_index, entitlement_type",
                String.class, ticket);
    }

    private List<String> poolSnapshots() {
        return jdbc.queryForList("SELECT status FROM pass_pool_snapshots WHERE order_id = ?", String.class, order);
    }

    private String key() {
        return "sor-" + (++seq) + "-" + s;
    }

    private MvcResult send(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))).andReturn();
    }

    /** 预期失败的请求放在保存点里发，失败即退回，不把测试事务标成只能回滚。 */
    private MvcResult isolated(Request call) {
        TransactionTemplate savepoint = new TransactionTemplate(transactions);
        savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        return savepoint.execute(tx -> {
            try {
                MvcResult result = call.perform();
                tx.setRollbackOnly();
                return result;
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
        });
    }

    interface Request {
        MvcResult perform() throws Exception;
    }

    private void assertRefused(MvcResult result, int status, String code) throws Exception {
        assertThat(result.getResponse().getStatus() + " " + body(result).path("detail_code").asText()).as(body(result).toString()).isEqualTo(status + " " + code);
    }

    private JsonNode body(MvcResult result) throws Exception {
        return json.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode data(MvcResult result) throws Exception {
        assertThat(result.getResponse().getStatus()).as(result.getRequest().getRequestURI() + "：" + body(result)).isEqualTo(200);
        return body(result).path("data");
    }
}
