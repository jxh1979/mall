package com.complex.platform.parking;

// 文件版本：V0.06

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;
import static org.assertj.core.api.Assertions.tuple;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.LocalZone;
import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.customer.TicketRewardConfig;
import com.complex.platform.finance.FinanceVoucherService;
import com.complex.platform.finance.MerchantFeePostings;
import com.complex.platform.settlement.MerchantSettlementStatementNoticeJob;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 886 条 R9：停车抵免券的内部结算（BSM:1437「获赠券的成本由该卡座所属酒吧承担，按内部结算价与城市项目公司按月结算；兑换券按积分兑换的既有规则结算；购买券的款项
 * 归城市项目公司」；规矩 100「每张券各自记抵了几小时、各自结算」；规矩 90 同店当月换公司拆两份；第 839 条内部价券次月出账日补定到期日）。赠券按酒吧、承担主体、月
 * 合成一笔应收，到期日按付账日规则推算并固化；兑换券出场后一张一笔应付；重跑不重复入账。用券记账走真实的 {@link ParkingVoucherService}。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}",
        ParkingFixture.SECRET_PROPERTY
})
@AutoConfigureMockMvc
@Transactional
class ParkingCreditCostMonthlyJdbcIntegrationTests {

    private static final Instant JUNE_20 = Instant.parse("2026-06-20T12:00:00Z");
    private static final LocalDate JUNE = LocalDate.of(2026, 6, 1);

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ParkingVoucherService vouchers;
    @Autowired private ParkingCreditCostMonthlyJob job;
    @Autowired private FinanceVoucherService partnerVouchers;
    @Autowired private MerchantFeePostings dailyPostings;
    @Autowired private MerchantSettlementStatementNoticeJob notice;
    @Autowired private PiiCipher cipher;

    private ParkingFixture f;
    private String[] a;
    private String[] b;
    private String company;
    private String customer;
    private int seq;

    @BeforeEach
    void seed() {
        InternalPayDayFixtures.seed(jdbc);
        f = new ParkingFixture(jdbc, "pcm");
        f.policy();
        company = f.company();
        f.hourPrice(company, 1_000);
        a = f.merchant("a", "bar");
        b = f.merchant("b", "bar");
        customer = "pcm_cus_" + f.suffix;
        jdbc.update("INSERT INTO customers (id, phone, masked_phone, status, created_at, updated_at) VALUES (?, ?, '***', 'active', now(), now())",
                customer, "enc:v1:" + customer);
    }

    /** ①⑤⑦：两家酒吧各一笔应收，金额＝各自抵掉的小时×每小时价；购买券没有台账；重跑不多一条。 */
    @Test
    void giftsPostOneReceivablePerBarWithPayDaySchedule() {
        park(JUNE_20, 2, gift(a, 10));
        park(JUNE_20, 2, gift(a, 11));
        park(JUNE_20, 1, gift(b, 12));
        park(JUNE_20, 2, f.voucher(customer, "purchase"));
        assertThat(job.run(Instant.now())).isPositive();
        job.run(Instant.now());

        assertThat(items("receivable")).extracting(r -> r.get("counterparty_id"), r -> r.get("amount_cent"), r -> r.get("source_type"),
                r -> r.get("accounting_period")).containsExactly(tuple(a[0], 4_000L, "parking_credit_cost", "2026-06"),
                tuple(b[0], 1_000L, "parking_credit_cost", "2026-06"));
        assertThat(items("receivable")).allSatisfy(r -> assertThat(r.get("due_date")).isNotNull());
        assertThat(items("payable")).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM internal_payable_schedules WHERE project_id=? AND route='parking_credit_cost'",
                Integer.class, f.project)).isEqualTo(2);
        assertThat(months()).extracting(r -> r.get("merchant_id"), r -> r.get("bearer_entity_id"), r -> r.get("receiver_entity_id"),
                r -> r.get("amount_cent")).containsExactly(tuple(a[0], a[1], company, 4_000L), tuple(b[0], b[1], company, 1_000L));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM parking_vouchers v JOIN parking_credit_cost_months m ON m.id=v.settlement_ref"
                + " WHERE v.project_id=? AND v.settled_at IS NOT NULL AND m.merchant_id=v.bar_id", Integer.class, f.project)).isEqualTo(3);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name='parking.credit_cost.posted' AND business_id IN"
                + " (SELECT id FROM parking_credit_cost_months WHERE project_id=?)", Integer.class, f.project)).isEqualTo(2);
    }

    /**
     * ②③④⑦：兑换券只抵掉 1 小时也按整张锁定额挂应付，往来方是城市项目公司、商户为空；车还在场的不挂，出场后下一轮挂上，一张一笔；当月到期日为空，
     * 次月出账日补定，排程的综合体是券所属的（修前公司作往来方取不到综合体）；往来方是商户的普通内部价券出账不变。
     */
    @Test
    void redeemedVoucherPostsOnePayableAfterExitAndIsScheduledNextMonth() {
        InternalPayDayFixtures.allWorking(jdbc, LocalDate.of(2026, 7, 1), LocalDate.of(2026, 9, 30));
        String center = entity("center", "全国积分结算中心");
        String first = redeemed(center, 2_000), second = redeemed(center, 2_000);
        String session = parkInLot(JUNE_20, 1, first);
        String other = parkInLot(JUNE_20, 2, second);
        job.run(Instant.now());
        assertThat(items("payable")).as("车还在场").isEmpty();

        exit(session, JUNE_20);
        exit(other, Instant.parse("2026-07-10T12:00:00Z"));
        job.run(Instant.now());
        job.run(Instant.now());
        assertThat(items("payable")).extracting(r -> r.get("counterparty_id"), r -> r.get("source_type"), r -> r.get("source_id"),
                r -> r.get("amount_cent"), r -> r.get("merchant_id"), r -> r.get("project_id"), r -> r.get("accounting_period"),
                r -> r.get("due_date")).containsExactlyInAnyOrder(
                tuple(company, "partner_voucher", first, 2_000L, null, f.project, "2026-06", null),
                tuple(company, "partner_voucher", second, 2_000L, null, f.project, "2026-07", null));
        String item = settled(first).get("settlement_ref").toString();
        assertThat(items("payable")).extracting(r -> r.get("id")).contains(item);
        assertThat(settled(first).get("bearer_entity_id")).isEqualTo(center);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM audit_events WHERE event_name='parking.voucher.settled' AND business_id IN (?,?)",
                Integer.class, first, second)).isEqualTo(2);

        String ordinary = partnerVouchers.createPartnerVoucherPayable(a[0], 700, "red_pcm_" + f.suffix, JUNE_20);
        Instant statement = Instant.parse("2026-07-01T01:00:00Z");
        dailyPostings.issueDue(statement);
        dailyPostings.issueDue(statement);
        for (String id : List.of(item, ordinary)) {
            assertThat(jdbc.queryForList("SELECT s.project_id FROM internal_payable_schedules s JOIN ar_ap_items i ON i.id=s.ar_ap_item_id"
                    + " WHERE i.id=? AND i.due_date=s.scheduled_due_date AND i.due_date>=s.objection_deadline", String.class, id))
                    .as("出账日补定到期日并固化一条排程").containsExactly(f.project);
        }
        assertThat(jdbc.queryForObject("SELECT due_date FROM ar_ap_items WHERE id=?", LocalDate.class,
                settled(second).get("settlement_ref"))).as("七月出场的等八月出账").isNull();
    }

    /** ⑥（JDQ2-02「自己付给自己两边都不计」）：结算中心就是城市项目公司的不挂账，券标已结算。 */
    @Test
    void sameCompanyOnBothSidesOnlyMarksTheVoucherSettled() {
        String own = redeemed(company, 2_000);
        park(JUNE_20, 2, own);
        assertThat(job.run(Instant.now())).isPositive();
        assertThat(items("payable")).isEmpty();
        assertThat(settled(own).get("settled_at")).isNotNull();
        assertThat(settled(own).get("settlement_ref")).isNull();
    }

    /** ⑨：兑换后内部价调高、结算中心换了公司，仍按发券时锁定的价与公司；发券时没有全国积分参数的，取结算当时的。 */
    @Test
    void redeemedVoucherKeepsThePriceAndCompanyLockedAtRedemption() throws Exception {
        String old = entity("old", "原结算中心"), current = entity("cur", "现结算中心");
        String locked = redeemed(old, 2_000), late = redeemed(null, 1_500);
        jdbc.update("UPDATE internal_price_catalog SET price_cent=9000 WHERE provider_entity_id=?", company);
        nationalCenter(current);
        park(JUNE_20, 2, locked);
        park(JUNE_20, 2, late);
        job.run(Instant.now());
        assertThat(items("payable")).extracting(r -> r.get("source_id"), r -> r.get("amount_cent"))
                .containsExactlyInAnyOrder(tuple(locked, 2_000L), tuple(late, 1_500L));
        assertThat(settled(locked).get("bearer_entity_id")).isEqualTo(old);
        assertThat(settled(late).get("bearer_entity_id")).isEqualTo(current);
    }

    /** ⑧（ENUM:187）：月末营业日凌晨用掉的赠券归上月；次月 1 日 04:30 上月营业日还没过完，不入账，2 日入账。 */
    @Test
    void giftUsedBeforeDawnBelongsToTheMonthOfItsBusinessDay() {
        InternalPayDayFixtures.allWorking(jdbc, LocalDate.of(2026, 7, 1), LocalDate.of(2026, 9, 30));
        park(Instant.parse("2026-06-30T19:00:00Z"), 2, gift(a, 10));
        job.run(Instant.parse("2026-06-30T20:30:00Z"));
        assertThat(items("receivable")).isEmpty();
        job.run(Instant.parse("2026-07-01T20:30:00Z"));
        assertThat(items("receivable")).extracting(r -> r.get("accounting_period"), r -> r.get("amount_cent"))
                .containsExactly(tuple("2026-06", 2_000L));
    }

    /**
     * ⑩⑭：没有承担主体的跳过，同店主体、价都齐的照常入账不被拖住；补上后下一轮再入一笔，旧的那笔不改。补取与赠券时同一取法：开台营业日当天生效的绑定
     * （后来换了主体、已收尾的也算）优先于商户自己的合同主体。
     */
    @Test
    void giftWithoutBearerWaitsWithoutHoldingUpTheRestOfTheBar() {
        String ready = gift(a, 10), waiting = gift(a, 11);
        jdbc.update("UPDATE parking_vouchers SET bearer_entity_id=NULL WHERE voucher_instance_id=?", waiting);
        jdbc.update("UPDATE merchants SET contract_entity_id=NULL WHERE id=?", a[0]);
        park(JUNE_20, 2, ready);
        park(JUNE_20, 1, waiting);
        job.run(Instant.now());
        assertThat(months()).extracting(r -> r.get("amount_cent")).containsExactly(2_000L);
        assertThat(settled(waiting).get("settled_at")).isNull();

        binding(a[1], "inactive", "2026-06-11", "2026-06-11");
        binding(b[1], "active", "2026-06-12", null);
        jdbc.update("UPDATE merchants SET contract_entity_id=? WHERE id=?", b[1], a[0]);
        job.run(Instant.now());
        job.run(Instant.now());
        assertThat(months()).extracting(r -> r.get("merchant_id"), r -> r.get("bearer_entity_id"), r -> r.get("amount_cent"))
                .containsExactlyInAnyOrder(tuple(a[0], a[1], 2_000L), tuple(a[0], a[1], 1_000L));
        assertThat(items("receivable")).hasSize(2);
    }

    /** 第一家酒吧的一条主体绑定。 */
    private void binding(String entity, String status, String from, String to) {
        jdbc.update("INSERT INTO business_entity_bindings (id, source_entity_type, source_entity_id, target_entity_type, target_entity_id, binding_type,"
                + " status, created_at, merchant_id, operation_entity_id, contract_entity_id, settlement_entity_id, effective_from, effective_to, updated_at)"
                + " VALUES (gen_random_uuid(), 'merchant', ?, 'business_entity', ?, 'four_party', ?, now(), ?, ?, ?, ?, ?::date, ?::date, now())",
                a[0], entity, status, a[0], entity, entity, entity, from, to);
    }

    /** ⑪：用掉时城市项目公司没有每小时内部价的赠券先不入账，配价后下一轮按这个价入账并锁定价目。 */
    @Test
    void giftWithoutHourPriceIsPricedOnceTheCatalogHasOne() {
        jdbc.update("UPDATE internal_price_catalog SET status='inactive' WHERE provider_entity_id=?", company);
        String waiting = gift(a, 10);
        park(JUNE_20, 2, waiting);
        job.run(Instant.now());
        assertThat(items("receivable")).isEmpty();
        jdbc.update("UPDATE internal_price_catalog SET status='active', price_cent=800 WHERE provider_entity_id=?", company);
        job.run(Instant.now());
        assertThat(items("receivable")).extracting(r -> r.get("amount_cent")).containsExactly(1_600L);
        assertThat(settled(waiting)).containsEntry("hour_price_cent", 800L).containsEntry("price_entry_id", "ipc_pk_" + f.suffix)
                .containsEntry("settlement_cent", 1_600L);
    }

    /** ⑫（规矩 100）：一次停车用了一张赠券加一张兑换券、共抵 3 小时，赠券占 2 小时；另一次停车用了另一家酒吧的赠券：应收按各自抵掉的小时，应付按整张。 */
    @Test
    void eachVoucherSettlesOnItsOwn() {
        exit(parkInLot(JUNE_20, 3, 2, gift(a, 10), redeemed(entity("center", "全国积分结算中心"), 2_000)), JUNE_20);
        park(JUNE_20, 2, gift(b, 11));
        job.run(Instant.now());
        assertThat(items("receivable")).extracting(r -> r.get("counterparty_id"), r -> r.get("amount_cent"))
                .containsExactly(tuple(a[0], 2_000L), tuple(b[0], 2_000L));
        assertThat(items("payable")).extracting(r -> r.get("amount_cent")).containsExactly(2_000L);
    }

    /** ⑬（规矩 90）：同店当月换公司，换前换后各用一张赠券：两笔应收、月表两行，各由当时那家公司承担；抵掉 0 小时的不挂账只标已结算。 */
    @Test
    void companyChangeWithinTheMonthSplitsTheCostByBearer() {
        String successor = entity("next", "接手公司");
        String before = gift(a, 10);
        jdbc.update("UPDATE merchants SET contract_entity_id=? WHERE id=?", successor, a[0]);
        String after = gift(new String[] {a[0], successor}, 16);
        String capped = gift(b, 17);
        park(JUNE_20, 2, before);
        park(JUNE_20, 1, after);
        park(JUNE_20, 0, capped);
        job.run(Instant.now());
        assertThat(months()).extracting(r -> r.get("merchant_id"), r -> r.get("bearer_entity_id"), r -> r.get("amount_cent"))
                .containsExactlyInAnyOrder(tuple(a[0], a[1], 2_000L), tuple(a[0], successor, 1_000L));
        assertThat(items("receivable")).extracting(r -> r.get("counterparty_id")).containsExactly(a[0], a[0]);
        assertThat(settled(capped).get("settled_at")).isNotNull();
        assertThat(settled(capped).get("settlement_ref")).isNull();
    }

    /**
     * 第 101 条（BSM:1597「异议期自该账单在商户专区可查看之日的次日起算」、BSM:1673「月结定格 → 账单出账 → 异议期届满 → 付账日」、DEC-R8-55）：
     * 停车抵免成本到出账日（internal_payable_schedules.visible_at）才列入商户专区综合账单与未读月份，与门票分账、异议截止日同一时刻；没列出不记已读。
     */
    @Test
    void merchantPortalListsCostFromStatementDayOnly() throws Exception {
        park(JUNE_20, 2, gift(a, 10));
        park(JUNE_20, 1, gift(a, 11));
        assertThat(job.run(Instant.now())).isPositive();
        String item = jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE source_type='parking_credit_cost' AND project_id=? AND counterparty_id=?",
                String.class, f.project, a[0]);
        String month = "2026-06";
        RequestPostProcessor shop = new StaffRequestFixture(jdbc).staff("usr_pcm_" + f.suffix, "staff", null, a[0],
                "merchant.billing.view", "merchant.portal.settlement.view");

        // 出账日未到（夹具出账日为 1 日，改配置造未来出账日会随当天日期漂移，故直接改 visible_at）。
        jdbc.update("UPDATE internal_payable_schedules SET visible_at = now() + interval '1 day' WHERE ar_ap_item_id=?", item);
        JsonNode before = portal(get("/api/v1/merchant-portal/fee-statement").param("month", month), shop);
        assertThat(cost(before)).as("出账日未到，综合账单不列").isZero();
        assertThat(before.path("bill").path("lines").findValuesAsText("fee_name")).doesNotContain("停车抵免成本");
        assertThat(portal(get("/api/v1/merchant-portal/ticket-settlements"), shop).findValuesAsText("ar_ap_item_id")).doesNotContain(item);
        assertThat(billMonths(shop)).doesNotContainKey(month);
        assertThat(reads(item)).as("没列出不记已读").isZero();

        // 出账日到。
        jdbc.update("UPDATE internal_payable_schedules SET visible_at = now() - interval '1 minute' WHERE ar_ap_item_id=?", item);
        assertThat(billMonths(shop)).containsExactly(entry(month, 1L));
        JsonNode after = portal(get("/api/v1/merchant-portal/fee-statement").param("month", month), shop);
        assertThat(cost(after)).isEqualTo(3_000L);
        assertThat(after.path("fee_items").findValuesAsText("billing_basis")).contains("获赠的停车抵免券由该卡座所属酒吧承担成本，按内部结算价与城市项目公司按月结算");
        assertThat(after.path("bill").path("total_amount_cent").asLong()).isEqualTo(3_000L);
        JsonNode listed = portal(get("/api/v1/merchant-portal/ticket-settlements"), shop);
        assertThat(listed.findValuesAsText("ar_ap_item_id")).containsExactly(item);
        assertThat(listed.get(0).hasNonNull("objection_deadline")).isTrue();
        assertThat(billMonths(shop)).isEmpty();
        assertThat(reads(item)).isEqualTo(1);
    }

    /**
     * 第 110 条（BSM:1597「结算金额出账与调整……通知中写明金额、原因与异议截止日期」「异议期自该账单在商户专区可查看之日的次日起算」、
     * BSM:1673「月结定格 → 账单出账 → 异议期届满 → 付账日」、DEC-R8-55）：停车抵免成本入账不发短信，到出账日（visible_at）随结算金额出账
     * 短信通知承担商户，写明金额、原因与异议截止日（与商户专区门票分账列表同一截止日），重跑不重发。通知在提交后才发，本例不回滚。
     */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void costStatementSmsSentOnStatementDayWithReasonAndDeadline() throws Exception {
        String phone = "136" + String.format("%08d", Math.floorMod(f.suffix.hashCode(), 100_000_000));
        jdbc.update("UPDATE merchants SET contact_phone=? WHERE id=?", cipher.encrypt(phone), a[0]);
        park(JUNE_20, 2, gift(a, 10));
        park(JUNE_20, 1, gift(a, 11));
        assertThat(job.run(Instant.now())).isPositive();
        String item = jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE source_type='parking_credit_cost' AND project_id=? AND counterparty_id=?",
                String.class, f.project, a[0]);
        String monthId = jdbc.queryForObject("SELECT id FROM parking_credit_cost_months WHERE ar_ap_item_id=?", String.class, item);
        String[] requests = {"parking-credit-cost:" + monthId, "mamt:settlement_statement:" + item};
        assertThat(sms(requests)).as("入账不发").isEmpty();

        jdbc.update("UPDATE internal_payable_schedules SET visible_at = now() + interval '1 day' WHERE ar_ap_item_id=?", item);
        notice.notifyVisibleStatements(Instant.now());
        assertThat(sms(requests)).as("出账日未到不发").isEmpty();

        jdbc.update("UPDATE internal_payable_schedules SET visible_at = now() - interval '1 minute' WHERE ar_ap_item_id=?", item);
        notice.notifyVisibleStatements(Instant.now());
        notice.notifyVisibleStatements(Instant.now());
        String deadline = jdbc.queryForObject("SELECT objection_deadline::text FROM internal_payable_schedules WHERE ar_ap_item_id=?",
                String.class, item);
        String user = "usr_pcs_" + f.suffix;
        RequestPostProcessor shop = new StaffRequestFixture(jdbc).staff(user, "staff", null, a[0], "merchant.portal.settlement.view");
        jdbc.update("UPDATE roles SET role_name=? WHERE id=?", "停车抵免出账短信回归" + Long.parseLong(f.suffix, 16), "role_" + user);
        JsonNode listed = portal(get("/api/v1/merchant-portal/ticket-settlements"), shop);
        assertThat(listed.findValuesAsText("ar_ap_item_id")).containsExactly(item);
        assertThat(listed.get(0).path("objection_deadline").asText()).isEqualTo(deadline);
        assertThat(sms(requests)).singleElement().satisfies(r -> {
            assertThat(r.get("request_id")).isEqualTo(requests[1]);
            assertThat(r.get("domain")).isEqualTo("merchant_amount");
            assertThat(r.get("event_key")).isEqualTo("settlement_statement");
            assertThat(r.get("template_code")).isEqualTo("sms.merchant_amount.settlement_statement");
            assertThat(cipher.decrypt((String) r.get("recipient"))).isEqualTo(phone);
            assertThat(r.get("amount")).isEqualTo("3000");
            assertThat((String) r.get("reason")).contains("停车抵免成本出账：商户应付");
            assertThat(r.get("deadline")).isEqualTo(deadline);
        });
        // 本例已提交：换了加密密钥的别的用例解不开这里的密文。
        jdbc.update("DELETE FROM notification_send_log WHERE request_id=?", requests[1]);
        jdbc.update("UPDATE merchants SET contact_phone=NULL WHERE id=?", a[0]);
        jdbc.update("UPDATE customers SET phone=NULL WHERE id=?", customer);
        jdbc.update("UPDATE projects SET status='inactive' WHERE id=?", f.project);
    }

    private List<Map<String, Object>> sms(String[] requests) {
        return jdbc.queryForList("""
                SELECT request_id, domain, event_key, template_code, recipient, params->>'amount_cent' AS amount, params->>'reason' AS reason,
                       params->>'objection_deadline' AS deadline FROM notification_send_log WHERE request_id IN (?,?)""", requests[0], requests[1]);
    }

    private JsonNode portal(MockHttpServletRequestBuilder request, RequestPostProcessor who) throws Exception {
        String body = mockMvc.perform(request.with(who)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString(StandardCharsets.UTF_8);
        return new ObjectMapper().readTree(body).path("data");
    }

    private Map<String, Long> billMonths(RequestPostProcessor who) throws Exception {
        Map<String, Long> months = new LinkedHashMap<>();
        portal(get("/api/v1/merchant-portal/unread-bills"), who).path("bill_months")
                .forEach(n -> months.put(n.path("month").asText(), n.path("unread_count").asLong()));
        return months;
    }

    private static long cost(JsonNode statement) {
        for (JsonNode fee : statement.path("fee_items")) {
            if ("停车抵免成本".equals(fee.path("fee_name").asText())) {
                return fee.path("amount_cent").asLong();
            }
        }
        throw new AssertionError("费用总表缺停车抵免成本");
    }

    private int reads(String item) {
        return jdbc.queryForObject("SELECT count(*) FROM merchant_bill_reads WHERE merchant_id=? AND bill_id=?", Integer.class, a[0], item);
    }

    /** 开台赠券：六月 day 日的场次。 */
    private String gift(String[] bar, int day) {
        Instant from = LocalDate.of(2026, 6, day).atTime(12, 0).atZone(LocalZone.ID).toInstant();
        return f.gift(customer, bar, from, from.plusSeconds(86_400));
    }

    /** 积分兑换券：发券时锁定的出钱公司与整张结算额。 */
    private String redeemed(String payer, long cent) {
        String id = f.voucher(customer, "points_redemption");
        jdbc.update("UPDATE voucher_instances SET settlement_payer_entity_id=?, settlement_price_cent=?, settlement_catalog_entry_id=?,"
                + " settlement_issue_date=DATE '2026-06-01' WHERE id=?", payer, cent, "ipc_pk_" + f.suffix, id);
        return id;
    }

    /** 一次停车在 at 用掉这张券、抵 hours 小时，随后出场。 */
    private void park(Instant at, int hours, String used) {
        exit(parkInLot(at, hours, used), at);
    }

    private String parkInLot(Instant at, int hours, String used) {
        boolean gift = jdbc.queryForObject("SELECT bar_id IS NOT NULL FROM parking_vouchers WHERE voucher_instance_id=?", Boolean.class, used);
        return parkInLot(at, hours, gift ? hours : 0, used);
    }

    /** 合计抵 hours 小时，其中赠券占 giftHours 小时。 */
    private String parkInLot(Instant at, int hours, int giftHours, String... used) {
        String k = "pcm_" + ++seq + "_" + f.suffix;
        String session = f.session(k, "粤M1000" + seq, at.minusSeconds(18_000).toString());
        jdbc.update("INSERT INTO parking_payments (id, project_id, session_id, customer_id, amount_cent, status, paid_at, grace_until, receiver_entity_id,"
                + " idempotency_key, voucher_count, credit_minutes, credit_offset_hours) VALUES (?,?,?,?,0,'paid',?,?,?,?,?,?,?)", k, f.project, session,
                customer, Timestamp.from(at), Timestamp.from(at.plusSeconds(900)), company, k, used.length, 120 * used.length, hours);
        vouchers.reserve(session, k, Arrays.asList(used));
        vouchers.use(f.project, session, k, used.length, hours, giftHours, company, at);
        return session;
    }

    private void exit(String session, Instant at) {
        jdbc.update("UPDATE parking_sessions SET status='exited', exited_at=? WHERE id=?", Timestamp.from(at), session);
    }

    private String entity(String tag, String name) {
        String id = "pcm_be_" + tag + "_" + f.suffix;
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,?,'platform','active',now(),now())",
                id, name);
        return id;
    }

    /** 现行全国积分参数的积分发行费收款主体。 */
    private void nationalCenter(String receiver) throws Exception {
        Instant at = Instant.now().minusSeconds(60);
        jdbc.update("INSERT INTO ticket_reward_config_versions (id, kind, version, payload, effective_at, published_at, status, created_by, created_at, approved_at)"
                        + " VALUES (?, 'national', ?, ?::jsonb, ?, ?, 'approved', 'pcm', ?, ?)", "trc_pcm_" + f.suffix,
                "V" + Long.parseLong(f.suffix, 16) + ".01", new ObjectMapper().writeValueAsString(new TicketRewardConfig.Values(null, null, null, 24, 1, 720,
                        new BigDecimal("0.01"), new BigDecimal("0.001"), new BigDecimal("100"), receiver, null, null, null, List.of())),
                Timestamp.from(at), Timestamp.from(at.minusSeconds(60)), Timestamp.from(at.minusSeconds(120)), Timestamp.from(at.minusSeconds(60)));
    }

    private Map<String, Object> settled(String voucher) {
        return jdbc.queryForMap("SELECT settled_at, settlement_ref, bearer_entity_id, hour_price_cent, price_entry_id, settlement_cent"
                + " FROM parking_vouchers WHERE voucher_instance_id=?", voucher);
    }

    private List<Map<String, Object>> months() {
        return jdbc.queryForList("SELECT merchant_id, bearer_entity_id, receiver_entity_id, amount_cent FROM parking_credit_cost_months"
                + " WHERE project_id=? ORDER BY merchant_id, amount_cent DESC", f.project);
    }

    /** 本综合体停车券结算挂出的台账。 */
    private List<Map<String, Object>> items(String direction) {
        return jdbc.queryForList("""
                SELECT id, counterparty_id, source_type, source_id, amount_cent, merchant_id, project_id, accounting_period, due_date FROM ar_ap_items
                 WHERE direction=? AND source_type IN ('parking_credit_cost','partner_voucher') AND project_id=? ORDER BY counterparty_id, amount_cent DESC""",
                direction, f.project);
    }
}
