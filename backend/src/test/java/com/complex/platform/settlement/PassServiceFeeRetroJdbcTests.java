package com.complex.platform.settlement;

// 文件版本：V0.01

import static com.complex.platform.settlement.RouteFeeRetroFixture.at;
import static com.complex.platform.settlement.RouteFeeRetroFixture.master;
import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.AppendOnlyTestBypass;
import com.complex.platform.support.DailyCloseFixture;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.TestSecurityActors;
import com.complex.platform.ticketing.SettlementSettledEvent;
import com.complex.platform.ticketing.VerificationReversedEvent;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DH 段第 395 条 SVC-R10：酒吧通票、组合通票里的门票综合服务费追溯（版本没写酒吧的那种）。真实请求、真实授权链、真实月结与过账，夹具随测试事务回滚。
 * 综合体 P 下酒吧 A、B，票种「酒吧通票」；本综合体本票种服务费 10%，通路费、佣金、预估成本都为 0；一张通票酒吧部分毛额 10000、服务费 1000，A、B 当月各一位客人
 * （名次并列、均分）：原池 9000，A、B 各 4500；追溯到 12%：池 8800，A、B 各 −100、服务费收入 ＋200。
 * 依据：追-12、追-16、追-37、追-65、追-73、追-76、追-79、追-136；2026-12-02 E1-Q4 类比（原来就超池的票要多贴的部分须有已批追溯激励）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class PassServiceFeeRetroJdbcTests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private SettlementSettledConsumer settled;
    @Autowired private RouteFeeShares shares;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private TicketDistributionSettlementService settlement;
    @Autowired private SettlementPostingService posting;
    @Autowired private SettlementReversedConsumer reversedConsumer;

    private RouteFeeRetroFixture f;
    private String a;
    private String b;
    private String base;
    private YearMonth m0;
    private YearMonth m1;
    private YearMonth m2;
    private LocalDate d;
    private int seq;
    private final Map<String, String> templates = new HashMap<>();

    @BeforeEach
    void seed() throws Exception {
        f = new RouteFeeRetroFixture(jdbc, mockMvc, events, settled, shares, reviews, transactions, businessDays);
        jdbc.update("UPDATE ticket_types SET ticket_name = '酒吧通票' WHERE id = ?", f.type);
        a = f.merchant("a", "bar");
        b = f.merchant("b", "bar");
        f.retroRoute();
        f.giftCost(0L);
        base = "csfc_rf395_" + f.s;
        jdbc.update("UPDATE comprehensive_service_fee_configs SET fee_bps = 1000 WHERE id = ?", base);
        m2 = YearMonth.from(f.today);
        m1 = m2.minusMonths(1);
        m0 = m2.minusMonths(2);
        d = m0.atDay(10);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    /** 列单与执行月分账单：池之差 9000→8800、影响 −200；差额行一条（service_fee、pool_snapshot、＋200）；执行月单 A、B 各 −100、服务费收入 ＋200，原月单与快照不动。 */
    @Test
    void differenceFlowsIntoExecutionMonthBill() throws Exception {
        String t = enteredTicket(1, 10_000L);
        String m0Bill = settle(m0);
        List<String> m0Rows = billRows(m0Bill);
        assertThat(rankTier(m0Bill)).containsExactlyInAnyOrder(a + "|4500", b + "|4500");
        String v = v(f.type, 1200);

        JsonNode data = submitData(master(), v, m0.atDay(1), null);
        JsonNode item = item(data, t);
        assertThat(item.path("document_type").asText()).isEqualTo("pass_pool_service_fee");
        assertThat(amounts(item)).containsExactly(9_000L, 8_800L, -200L, 1_000L, 1_200L);
        String app = data.path("id").asText();
        f.execute(master(), app).andExpect(status().isOk());

        assertThat(jdbc.queryForList("SELECT component || '|' || target_type || '|' || target_id || '|' || delta_cent FROM ticket_retro_deltas"
                + " WHERE application_id = ?", String.class, app)).containsExactly("service_fee|pool_snapshot|" + t + "|200");
        settle(m1);
        String bill = settle(m2);
        assertThat(merchantLines(bill, app)).containsOnly(entry("adjust|pooled|" + a, -100L), entry("adjust|pooled|" + b, -100L));
        assertThat(lines(bill, app)).containsEntry("adjust|income_service_fee|", 200L);
        assertThat(lineMonths(bill, app)).containsExactlyInAnyOrder(a + "|" + m0 + "|-100", b + "|" + m0 + "|-100");
        assertThat(billRows(m0Bill)).isEqualTo(m0Rows);
        assertThat(jdbc.queryForObject("SELECT service_fee_cent FROM pass_pool_snapshots WHERE ticket_instance_id = ?", Long.class, t)).isEqualTo(1_000L);
    }

    /** 两人票退掉一人份：单据影响 −200（一份）不是 −400，差额行按整张票 ＋400；执行月 A、B 只含那一份的差额。 */
    @Test
    void partialRefund() throws Exception {
        String t = sold(at(d, 14), 2, 1, 20_000L);
        verify(t, a, 1, 1, at(m0.atDay(12), 21));
        verify(t, b, 1, 1, at(m0.atDay(12), 22));
        refundSlot(t, 2);
        settle(m0);
        String v = v(f.type, 1200);

        JsonNode data = submitData(master(), v, m0.atDay(1), null);
        assertThat(amounts(item(data, t))).containsExactly(9_000L, 8_800L, -200L, 2_000L, 2_400L);
        String app = data.path("id").asText();
        f.execute(master(), app).andExpect(status().isOk());

        assertThat(jdbc.queryForObject("SELECT delta_cent FROM ticket_retro_deltas WHERE application_id = ?", Long.class, app)).isEqualTo(400L);
        settle(m1);
        assertThat(merchantLines(settle(m2), app).values().stream().mapToLong(Long::longValue).sum()).isEqualTo(-200L);
    }

    /** 综合体下 B 卖票那天没标最终 → 执行 409 SETTLEMENT_DATA_NOT_FINAL、差额行 0；补标后成功。 */
    @Test
    void notFinalAndGate() throws Exception {
        enteredTicket(1, 10_000L);
        settle(m0);
        jdbc.update("UPDATE projects SET created_at = now() - interval '100 days' WHERE id = ?", f.project);
        jdbc.update("UPDATE merchants SET created_at = now() - interval '100 days' WHERE id IN (?, ?)", a, b);
        DailyCloseFixture.markRangeFinal(jdbc, "project", f.project, d, d);
        DailyCloseFixture.markRangeFinal(jdbc, "bar", a, d, d);
        DailyCloseFixture.closeWithMarks(jdbc, "bar", b, d, List.of("orders_verifications", "production_handover", "attendance",
                "anomaly_resolutions"));
        String v = v(f.type, 1200);
        String app = submitData(master(), v, m0.atDay(1), null).path("id").asText();

        f.isolated(() -> f.execute(master(), app)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("SETTLEMENT_DATA_NOT_FINAL"));
        assertThat(deltas(app)).isZero();

        DailyCloseFixture.closeWithMarks(jdbc, "bar", b, d, List.of("refunds_reversals"));
        f.execute(master(), app).andExpect(status().isOk());
        assertThat(deltas(app)).isEqualTo(1);
    }

    /**
     * 共用池闸（追-79、追-136；E1-Q4 类比）：第一段 A 固定 8900——毛额 10000 的票追溯后池 8800 新超 1.00 元，毛额 9800 的票原来就超、要多贴的增加 1.96 元：
     * 没有追溯激励 409 RETRO_NOT_ALLOWED、不落申请；五项全同、批足的已批追溯激励才可提交。另一票种池会变负（预估成本 9000、服务费 5%→20%）一律 409。
     */
    @Test
    void submitBlockers() throws Exception {
        f.scheme(a, 8_900L);
        String fresh = enteredTicket(1, 10_000L);
        String over = sold(at(d, 15), 1, 1, 9_800L);
        String v = v(f.type, 1200);

        f.isolated(() -> submit(f.staff, v, d, d)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_NOT_ALLOWED"));
        assertThat(f.applications(v)).isZero();
        incentive(v, d, d, Map.of(fresh, 100L));
        f.isolated(() -> submit(f.staff, v, d, d)).andExpect(status().isConflict());
        incentive(v, d, d, Map.of(fresh, 100L, over, 196L));
        JsonNode data = submitData(f.staff, v, d, d);
        assertThat(amounts(item(data, over))).containsExactly(8_820L, 8_624L, -196L, 980L, 1_176L);

        String type2 = type("赠送多的通票");
        jdbc.update("INSERT INTO pass_gift_cost_configs (id, project_id, ticket_type_id, prededuct_mode, ticket_gift_amount_cent, monthly_cap_amount_cent,"
                + " status, is_draft, updated_by) VALUES (?, ?, ?, 'by_ticket_amount', 9000, NULL, 'active', FALSE, 'tester')", "pgc_sv395_" + f.s,
                f.project, type2);
        jdbc.update("UPDATE comprehensive_service_fee_configs SET fee_bps = 500 WHERE ticket_type_id = ?", type2);
        sell(f.project, type2, at(d, 16), 1, 1, 10_000L);
        String v2 = v(type2, 2000);
        f.isolated(() -> submit(master(), v2, d, d)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_NOT_ALLOWED"));
    }

    /** 具体度（追-37、追-38）：综合体通用 12% 不列按本票种固化的票；本票种先追溯过，再追溯通用照样不列。 */
    @Test
    void specificTicketTypeRuleStays() throws Exception {
        enteredTicket(1, 10_000L);
        settle(m0);
        String general = config(null, 1200, "inactive", f.today);
        assertThat(submitData(master(), general, m0.atDay(1), null).path("items")).isEmpty();

        String app = submitData(master(), v(f.type, 1100), m0.atDay(1), null).path("id").asText();
        f.execute(master(), app).andExpect(status().isOk());
        String general2 = config(null, 1300, "inactive", f.today);
        assertThat(submitData(master(), general2, m0.atDay(1), null).path("items")).isEmpty();
    }

    /** 一次没检票就到期的票：执行月没有补退各家的行；没入场的票执行后才入场，直接按 12% 结付、不进追溯行。 */
    @Test
    void expiredAndUnverified() throws Exception {
        String expired = sold(at(d, 14), 1, 1, 10_000L);
        forfeit(expired, 1);
        String later = sold(at(d, 15), 1, 1, 10_000L);
        settle(m0);
        String app = submitData(master(), v(f.type, 1200), m0.atDay(1), null).path("id").asText();
        f.execute(master(), app).andExpect(status().isOk());
        Instant now = Instant.now();
        verify(later, a, 1, 1, now);
        verify(later, b, 1, 1, now);

        settle(m1);
        String bill = settle(m2);

        assertThat(merchantLines(bill, app)).isEmpty();
        assertThat(rankTier(bill)).containsExactlyInAnyOrder(a + "|4400", b + "|4400");
    }

    /** 执行后 A、B 的入场都被撤销：次月单 A、B 各「追溯冲回」＋100。 */
    @Test
    void reversal() throws Exception {
        InternalPayDayFixtures.allWorking(jdbc, m0.atDay(1), f.today.plusDays(150));
        String t = sold(at(d, 14), 1, 1, 10_000L);
        String fa = verify(t, a, 1, 1, at(m0.atDay(12), 21));
        String fb = verify(t, b, 1, 1, at(m0.atDay(12), 22));
        postBill(settle(m0));
        String app = submitData(master(), v(f.type, 1200), m0.atDay(1), null).path("id").asText();
        f.execute(master(), app).andExpect(status().isOk());
        settle(m1);
        postBill(settle(m2));
        YearMonth m3 = m2.plusMonths(1);
        for (String[] fact : new String[][] {{fa, a}, {fb, b}}) {
            String rv = reverse(fact[0], ent(t, fact[1], 1), orderOf(t), fact[1]);
            AppendOnlyTestBypass.update(jdbc, "UPDATE settlement_transactions SET business_at = ? WHERE id = ?", Timestamp.from(at(m3.atDay(8), 14)),
                    rv);
        }

        String next = settle(m3);

        assertThat(merchantLines(next, app)).containsOnly(entry("reversal|pooled|" + a, 100L), entry("reversal|pooled|" + b, 100L));
    }

    // ---------- 夹具 ----------

    /** A、B 都入场的一张 people 人票（毛额 gross）。返回票号。 */
    private String enteredTicket(int people, long gross) {
        String t = sold(at(d, 14), people, 1, gross);
        for (int slot = 1; slot <= people; slot++) {
            verify(t, a, slot, 1, at(m0.atDay(12), 21));
            verify(t, b, slot, 1, at(m0.atDay(12), 22));
        }
        return t;
    }

    /** 本综合体某票种服务费一版（ticketType 空＝综合体通用）：今天生效。 */
    private String config(String ticketType, int bps, String status, LocalDate effective) {
        String id = "csfc_sv395p_" + (++seq) + "_" + f.s;
        jdbc.update("""
                INSERT INTO comprehensive_service_fee_configs (id, project_id, merchant_id, ticket_type_id, fee_bps, monthly_cap_amount_cent, status,
                    is_draft, effective_from) VALUES (?, ?, NULL, ?, ?, NULL, ?, FALSE, ?)""", id, f.project, ticketType, bps, status, effective);
        return id;
    }

    /** 停掉该票种现行的、换上新一版（今天生效、现在启用）。 */
    private String v(String ticketType, int bps) {
        jdbc.update("UPDATE comprehensive_service_fee_configs SET status = 'inactive' WHERE project_id = ? AND ticket_type_id = ? AND status = 'active'",
                f.project, ticketType);
        return config(ticketType, bps, "active", f.today);
    }

    private String type(String name) {
        String id = "tt_sv395p_" + (++seq) + "_" + f.s;
        jdbc.update("""
                INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, stock_required, status, created_at, updated_at)
                VALUES (?, ?, 'fixed_price', FALSE, 'published', now(), now())""", id, name);
        jdbc.update("""
                INSERT INTO comprehensive_service_fee_configs (id, project_id, merchant_id, ticket_type_id, fee_bps, monthly_cap_amount_cent, status, is_draft)
                VALUES (?, ?, NULL, ?, 1000, NULL, 'active', FALSE)""", "csfc_" + id, f.project, id);
        return id;
    }

    private String sold(Instant paidAt, int people, int times, long gross) {
        return sell(f.project, f.type, paidAt, people, times, gross);
    }

    /** 一张付清的通票：每人份 A、B 酒吧入场各一条（毛额按家、按人份均分）；出票走真实监听，快照写入时刻对齐付款时刻。返回票号。 */
    private String sell(String project, String type, Instant paidAt, int people, int times, long gross) {
        String o = "o_sv395p_" + (++seq) + "_" + f.s;
        Timestamp at = Timestamp.from(paidAt);
        jdbc.update("""
                INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, currency, pay_status,
                    issue_status, status, created_at, updated_at, project_id, paid_at)
                VALUES (?, ?, ?, 1, 'app', ?, 'CNY', 'paid', 'issued', 'created', ?, ?, ?, ?)""", o, "SP" + seq + f.s, type, gross, at, at, project, at);
        shares.fixSalesChannelFee(o);
        String t = "tk_" + o;
        jdbc.update("""
                INSERT INTO ticket_instances (id, ticket_no, order_id, ticket_type_id, seq_in_order, num_people, total_times, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, 1, ?, ?, 'active', ?, ?)""", t, "NO" + t, o, type, people, times, at, at);
        long each = gross / (2L * people);
        for (int slot = 1; slot <= people; slot++) {
            for (String bar : new String[] {a, b}) {
                String id = ent(t, bar, slot);
                jdbc.update("""
                        INSERT INTO issued_entitlements (id, ticket_type_id, order_id, entitlement_template_id, entitlement_code,
                            entitlement_type, merchant_id, total_times, used_times, status, valid_from, valid_to, created_at, updated_at,
                            allocated_revenue_cent, parent_ticket_id, slot_index)
                        VALUES (?, ?, ?, ?, ?, 'entry', ?, ?, 0, 'active', ?, ?, now(), now(), ?, ?, ?)""",
                        id, type, o, template(bar), id, bar, times, at, Timestamp.from(paidAt.plusSeconds(86_400L * 365)), each, t, slot);
            }
        }
        f.issue(o);
        jdbc.update("UPDATE pass_pool_snapshots SET created_at = ? WHERE ticket_instance_id = ?", at, t);
        return t;
    }

    private static String ent(String ticket, String bar, int slot) {
        return "e" + slot + "_" + bar + "_" + ticket.substring(3);
    }

    private String template(String merchant) {
        return templates.computeIfAbsent(merchant, k -> {
            String id = "et_sv395p_" + (++seq) + "_" + f.s;
            jdbc.update("""
                    INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status,
                        merchant_id, created_at, updated_at) VALUES (?, '入场', 'entry', 1, 0, 'active', ?, now(), now())""", id, merchant);
            return id;
        });
    }

    /** 某人份在某家第 used 次入场（真实核销消费者本体）。返回事实编号。 */
    private String verify(String t, String bar, int slot, int used, Instant at) {
        String id = ent(t, bar, slot);
        Map<String, Object> e = jdbc.queryForMap("SELECT order_id, ticket_type_id, total_times, allocated_revenue_cent FROM issued_entitlements"
                + " WHERE id = ?", id);
        jdbc.update("UPDATE issued_entitlements SET used_times = ? WHERE id = ?", used, id);
        String vid = "v_sv395p_" + (++seq) + "_" + f.s;
        SettlementSettledConsumer target = AopTestUtils.getUltimateTargetObject(settled);
        target.onSettlementSettled(new SettlementSettledEvent(vid, at, id, (String) e.get("order_id"), (String) e.get("ticket_type_id"), "entry", bar,
                ((Number) e.get("total_times")).intValue(), used, 1, ((Number) e.get("allocated_revenue_cent")).longValue(),
                at.plusSeconds(86_400L * 365), null, null, null, f.project, t));
        return "st_vs_" + vid;
    }

    private void forfeit(String t, int slot) {
        jdbc.update("UPDATE issued_entitlements SET valid_to = now() - interval '1 day' WHERE parent_ticket_id = ? AND slot_index = ?", t, slot);
    }

    /** 某人份退款成功（成功的退款行，夹具直插）。 */
    private void refundSlot(String t, int slot) {
        String refund = "r_sv395p_" + (++seq) + "_" + f.s;
        jdbc.update("""
                INSERT INTO ticket_refunds (id, target_id, refund_amount_cent, reason, refund_channel, status, succeeded_at, created_at, updated_at)
                VALUES (?, ?, 10000, '一人没来退一份', 'original', 'success', now(), now(), now())""", refund, orderOf(t));
        for (String bar : new String[] {a, b}) {
            jdbc.update("""
                    INSERT INTO ticket_refund_lines (id, refund_id, order_id, entitlement_id, entitlement_type, line_type, refund_amount_cent,
                        remaining_times_before, used_times_before, status, created_at, updated_at)
                    VALUES (?, ?, ?, ?, 'entry', 'entitlement', 5000, 1, 0, 'approved', now(), now())""", refund + "_" + bar, refund, orderOf(t),
                    ent(t, bar, slot));
        }
    }

    private String orderOf(String t) {
        return jdbc.queryForObject("SELECT order_id FROM ticket_instances WHERE id = ?", String.class, t);
    }

    /** 五项全同的已批追溯激励（夹具直插）。 */
    private void incentive(String config, LocalDate from, LocalDate to, Map<String, Long> tickets) {
        String id = "pri_sv395_" + (++seq) + "_" + f.s;
        jdbc.update("""
                INSERT INTO pass_retro_incentive_applications (id, config_type, config_id, retro_from, retro_to, project_ids, reason, ticket_count,
                    subsidy_cent, status, submitted_by, decided_by, decided_at)
                VALUES (?, 'comprehensive_service_fee', ?, ?, ?, ARRAY[?], '合同晚签补扣', ?, ?, 'approved', 'usr_a', 'usr_b', now())""",
                id, config, from, to, f.project, tickets.size(), tickets.values().stream().mapToLong(Long::longValue).sum());
        tickets.forEach((t, cent) -> jdbc.update("INSERT INTO pass_retro_incentive_tickets (application_id, ticket_instance_id, subsidy_cent)"
                + " VALUES (?, ?, ?)", id, t, cent));
    }

    private int deltas(String app) {
        return jdbc.queryForObject("SELECT count(*) FROM ticket_retro_deltas WHERE application_id = ?", Integer.class, app);
    }

    private ResultActions submit(RequestPostProcessor who, String config, LocalDate from, LocalDate to) throws Exception {
        return mockMvc.perform(post(RouteFeeRetroFixture.BASE + "/retro-applications").with(who).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key": "%s", "config_type": "comprehensive_service_fee", "config_id": "%s", "retro_from": "%s", "retro_to": %s,
                 "reason_category": "entry_error", "reason": "录错", "evidence_attachment_ids": ["%s"]}"""
                .formatted(f.key(), config, from, to == null ? "null" : "\"" + to + "\"", f.evidence)));
    }

    private JsonNode submitData(RequestPostProcessor who, String config, LocalDate from, LocalDate to) throws Exception {
        return f.read(submit(who, config, from, to).andExpect(status().isOk())).path("data");
    }

    private static JsonNode item(JsonNode data, String document) {
        for (JsonNode i : data.path("items")) {
            if (document.equals(i.path("document_id").asText())) {
                return i;
            }
        }
        throw new AssertionError("明细里没有 " + document + "：" + data.path("items"));
    }

    /** 原额、重算、影响、原费用、新费用。 */
    private static List<Long> amounts(JsonNode item) {
        return List.of(item.path("original_amount_cent").asLong(), item.path("retro_amount_cent").asLong(), item.path("impact_cent").asLong(),
                item.path("original_fee_cent").asLong(), item.path("retro_fee_cent").asLong());
    }

    // ---------- 月结与过账（照 PassGiftCostRetroJdbcTests） ----------

    private String settle(YearMonth month) {
        if (!month.isBefore(m2)) {
            LocalDate from = month.equals(m2) ? f.today : month.atDay(1);
            DailyCloseFixture.markRangeFinal(jdbc, "project", f.project, from, month.atEndOfMonth());
            for (String m : jdbc.queryForList("SELECT id FROM merchants WHERE project_id = ? AND merchant_type = 'bar'", String.class, f.project)) {
                DailyCloseFixture.markRangeFinal(jdbc, "bar", m, from, month.atEndOfMonth());
            }
        }
        return settlement.settleMonth(f.project, month);
    }

    private void postBill(String bill) {
        TestSecurityActors.asPlatformAdmin();
        try {
            posting.postBill(bill);
        } finally {
            SecurityContextHolder.clearContext();
        }
    }

    private String reverse(String fact, String entitlement, String order, String bar) {
        String vid = fact.substring("st_vs_".length());
        SettlementReversedConsumer target = AopTestUtils.getUltimateTargetObject(reversedConsumer);
        target.onVerificationReversed(new VerificationReversedEvent(vid, "rv_" + vid, entitlement, order, bar, 1));
        return "st_vr_rv_" + vid;
    }

    private List<String> billRows(String bill) {
        List<String> out = new ArrayList<>(jdbc.queryForList("SELECT row_to_json(b)::text FROM settlement_bills b WHERE id = ?", String.class, bill));
        out.addAll(jdbc.queryForList("SELECT row_to_json(i)::text FROM settlement_items i WHERE bill_id = ? ORDER BY id", String.class, bill));
        out.addAll(jdbc.queryForList("SELECT row_to_json(l)::text FROM settlement_bill_retro_lines l WHERE bill_id = ? ORDER BY id", String.class, bill));
        return out;
    }

    private List<String> rankTier(String bill) {
        return jdbc.queryForList("SELECT merchant_id || '|' || final_amount_cent FROM settlement_items WHERE bill_id = ? AND distribution_method = 'by_rank_tier'",
                String.class, bill);
    }

    /** 本单本申请追溯行：行类|类别|商户 → 合计。 */
    private Map<String, Long> lines(String bill, String app) {
        Map<String, Long> out = new TreeMap<>();
        jdbc.query("SELECT line_type, kind, COALESCE(merchant_id, ''), amount_cent FROM settlement_bill_retro_lines WHERE bill_id = ? AND application_id = ?",
                rs -> {
                    out.merge(rs.getString(1) + "|" + rs.getString(2) + "|" + rs.getString(3), rs.getLong(4), Long::sum);
                }, bill, app);
        return out;
    }

    private Map<String, Long> merchantLines(String bill, String app) {
        Map<String, Long> out = new TreeMap<>(lines(bill, app));
        out.keySet().removeIf(k -> k.endsWith("|"));
        return out;
    }

    private List<String> lineMonths(String bill, String app) {
        return jdbc.queryForList("""
                SELECT l.merchant_id || '|' || to_char(m.original_month, 'YYYY-MM') || '|' || m.amount_cent
                  FROM settlement_bill_retro_lines l JOIN settlement_bill_retro_line_months m ON m.line_id = l.id
                 WHERE l.bill_id = ? AND l.application_id = ? AND l.merchant_id IS NOT NULL""", String.class, bill, app);
    }
}
