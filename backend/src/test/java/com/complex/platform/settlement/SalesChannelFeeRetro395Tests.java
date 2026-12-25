package com.complex.platform.settlement;

// 文件版本：V0.02

import static com.complex.platform.settlement.RouteFeeRetroFixture.at;
import static com.complex.platform.settlement.RouteFeeRetroFixture.master;
import static com.complex.platform.settlement.RouteFeeRetroFixture.parts;
import static com.complex.platform.settlement.SalesFeeRetroFixture.ent;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.AppendOnlyTestBypass;
import com.complex.platform.support.DailyCloseFixture;
import com.complex.platform.ticketing.VerificationReversedEvent;
import com.fasterxml.jackson.databind.JsonNode;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DH 段第 395 条 E1C-R2：第三方平台佣金能申请追溯适用，列单、口径、闸与分派。真实请求、真实授权链，夹具随测试事务回滚。
 * 基准：本综合体美团第 1 版 8%（停用、没填生效起始日期）、第 2 版 10%（今天营业日 D 生效）；组合票 8000＝酒吧 4000、游乐 1000、另一游乐 3000
 * （设计稿此行为餐饮；列单与口径不看业态，本类以游乐代）；订单不走支付通路。
 * 依据：追-12、追-16、追-17、追-19、追-31～追-38、追-66、追-71、追-74、追-75、追-79、追-80、追-84、追-90、追-99、追-100；
 * 2026-12-02 E1C-Q1、E1C-Q3、E1C-Q5、E1-Q4。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class SalesChannelFeeRetro395Tests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private SettlementSettledConsumer settled;
    @Autowired private RouteFeeShares shares;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private SettlementReversedConsumer reversedConsumer;

    private RouteFeeRetroFixture f;
    private SalesFeeRetroFixture sf;
    private String bar;
    private String park;
    private String ride;
    private String v1;
    private String v2;
    private LocalDate d;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        f = new RouteFeeRetroFixture(jdbc, mockMvc, events, settled, shares, reviews, transactions, businessDays);
        sf = new SalesFeeRetroFixture(f);
        bar = f.merchant("bar", "bar");
        park = f.merchant("amuse", "amusement");
        ride = f.merchant("ride", "amusement");
        jdbc.update("UPDATE ticket_types SET ticket_name = '跨域组合通票' WHERE id = ?", f.type);
        v1 = sf.sales(f.project, "meituan", 800, null, 1, "inactive", null);
        v2 = sf.sales(f.project, "meituan", 1000, null, 2, "active", f.today);
        d = f.today;
        f.retroRoute();
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    /** (a) 只列本综合体美团、已付清的两单：640→800、7360→7200、影响各 −160；中文标签不露编码与万分比。抖音、官方渠道、别的综合体不列。 */
    @Test
    void itemizesThirdPartyOrders() throws Exception {
        String a1 = comboOrder(at(d.minusDays(5), 14), "meituan", v1);
        String a2 = comboOrder(at(d.minusDays(5), 15), "meituan", v1);
        comboOrder(at(d.minusDays(5), 16), "douyin", sf.sales(f.project, "douyin", 800, null, 1, "active", null));
        String mini = f.orderOnly(at(d.minusDays(5), 17), 8_000L);
        jdbc.update("UPDATE ticket_orders SET sales_channel = 'miniapp' WHERE id = ?", mini);
        f.ticket(mini, 1, 1, combo());
        String elsewhere = "prj_sf395o_" + f.s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', '别的综合体', 'active', now(), now())",
                elsewhere);
        f.ticket(sf.order(elsewhere, at(d.minusDays(5), 18), 8_000L, "meituan", v1), 1, 1, combo());

        String app = submitted(f.staff, v2, d.minusDays(10));

        assertThat(f.appStatus(app)).isEqualTo("pending_review");
        Map<String, JsonNode> items = items(app);
        assertThat(items.keySet()).containsExactlyInAnyOrder(a1, a2);
        long total = 0L;
        for (JsonNode item : items.values()) {
            assertThat(item.path("document_type").asText()).isEqualTo("ticket_order");
            assertThat(item.path("original_fee_cent").asLong()).isEqualTo(640L);
            assertThat(item.path("retro_fee_cent").asLong()).isEqualTo(800L);
            assertThat(item.path("original_amount_cent").asLong()).isEqualTo(7_360L);
            assertThat(item.path("retro_amount_cent").asLong()).isEqualTo(7_200L);
            assertThat(item.path("impact_cent").asLong()).isEqualTo(-160L);
            assertThat(item.path("original_label").asText()).isEqualTo("8%（第 1 版）");
            assertThat(item.path("document_label").asText() + item.path("original_label").asText()).doesNotContain("cfc_", "meituan", "万分比");
            total += item.path("impact_cent").asLong();
        }
        assertThat(total).isEqualTo(-320L);
        assertThat(items.get(a1).path("document_label").asText()).contains(orderNo(a1), "美团", "跨域组合通票");
    }

    /** (b)（追-71、E1C-Q3）：有客人付款时间按它判、营业日取它；没有的按收到那一刻。 */
    @Test
    void customerPaidTimeDecidesTheRange() throws Exception {
        String x = comboOrder(at(d, 14), "meituan", v1);
        jdbc.update("UPDATE ticket_orders SET customer_paid_at = ? WHERE id = ?", Timestamp.from(at(d.minusDays(3), 14)), x);
        comboOrder(at(d, 14), "meituan", v1);
        String z = comboOrder(at(d.minusDays(5), 14), "meituan", v1);
        jdbc.update("UPDATE ticket_orders SET customer_paid_at = ? WHERE id = ?", Timestamp.from(at(d.minusDays(20), 14)), z);

        Map<String, JsonNode> items = items(submitted(f.staff, v2, d.minusDays(10)));

        assertThat(items.keySet()).containsExactly(x);
        assertThat(items.get(x).path("business_date").asText()).isEqualTo(d.minusDays(3).toString());
    }

    /** (c) 营业日：凌晨 2 点属前一营业日；截止日取今天时，版本启用那一刻之后收到的不列（追-34）。 */
    @Test
    void businessDayDecidesTheRange() throws Exception {
        comboOrder(at(d.minusDays(10), 2), "meituan", v1);
        String in1 = comboOrder(at(d.minusDays(10), 14), "meituan", v1);
        String in2 = comboOrder(at(d, 2), "meituan", v1);
        comboOrder(at(d, 14), "meituan", v1);

        assertThat(items(submitted(f.staff, v2, d.minusDays(10))).keySet()).containsExactlyInAnyOrder(in1, in2);
    }

    @Test
    void ordersAfterActivationAreLeftOut() throws Exception {
        jdbc.update("UPDATE channel_fee_configs SET activated_at = ? WHERE id = ?", Timestamp.from(at(d, 15)), v2);
        String before = comboOrder(at(d, 14), "meituan", v1);
        comboOrder(at(d, 15).plusSeconds(1_800L), "meituan", v1);

        String app = f.read(f.submit(f.staff, v2, d, d).andExpect(status().isOk())).path("data").path("id").asText();

        assertThat(items(app).keySet()).containsExactly(before);
    }

    /** (d)（追-16、追-90）：退款成功的票不算、只到 approved 的照算；两人票退一人份按剩下的算；整单退光、未付、已取消的不列。 */
    @Test
    void refundsAndUnsettledOrdersAreNetted() throws Exception {
        String a = twoTickets(at(d.minusDays(5), 14));
        refund("success", a, ent("tk2_" + a, park));
        String b = twoTickets(at(d.minusDays(5), 15));
        refund("approved", b, ent("tk2_" + b, park));
        String c = sf.order(at(d.minusDays(5), 16), 8_000L, "meituan", v1);
        String ct = f.ticket(c, 2, 1, parts(park, 4_000L));
        String second = f.entitlement("ent2_" + ct, "amusement_entry", c, ct, park, 1, 4_000L, Timestamp.from(at(d.minusDays(5), 16)));
        refund("success", c, second);
        String gone = twoTickets(at(d.minusDays(5), 17));
        refund("success", gone, ent("tk_" + gone, park), ent("tk2_" + gone, park));
        String unpaid = twoTickets(at(d.minusDays(5), 18));
        jdbc.update("UPDATE ticket_orders SET pay_status = 'unpaid' WHERE id = ?", unpaid);
        String cancelled = twoTickets(at(d.minusDays(5), 19));
        jdbc.update("UPDATE ticket_orders SET status = 'cancelled' WHERE id = ?", cancelled);

        String app = submitted(f.staff, v2, d.minusDays(10));

        Map<String, JsonNode> items = items(app);
        assertThat(items.keySet()).containsExactlyInAnyOrder(a, b, c);
        assertThat(items.get(a).path("original_fee_cent").asLong()).isEqualTo(320L);
        assertThat(items.get(a).path("retro_fee_cent").asLong()).isEqualTo(400L);
        assertThat(items.get(a).path("impact_cent").asLong()).isEqualTo(-80L);
        assertThat(items.get(b).path("impact_cent").asLong()).isEqualTo(-160L);
        assertThat(items.get(c).path("impact_cent").asLong()).isEqualTo(-80L);
        assertThat(jdbc.queryForObject("SELECT submitted_unaffected_count FROM settlement_config_retro_applications WHERE id = ?", Integer.class, app))
                .isZero();
    }

    /** (e)（追-37、追-38、追-99）：更细的版本管着的不动：本项目「其他第三方平台」版本不动本项目抖音专属卖的；全平台美团版本不动本项目「其他」卖的。 */
    @Test
    void moreSpecificVersionsAreLeftAlone() throws Exception {
        String other = sf.sales(f.project, null, 600, null, 3, "active", d);
        String douyin = sf.sales(f.project, "douyin", 800, null, 1, "active", null);
        String koubei = comboOrder(at(d.minusDays(5), 14), "koubei", "cfc_default");
        comboOrder(at(d.minusDays(5), 15), "douyin", douyin);

        Map<String, JsonNode> items = items(submitted(f.staff, other, d.minusDays(10)));
        assertThat(items.keySet()).containsExactly(koubei);
        assertThat(items.get(koubei).path("impact_cent").asLong()).isEqualTo(-480L);
        assertThat(items.get(koubei).path("original_label").asText()).isEqualTo("原来没配费率（出厂默认 0%）");

        String byOther = comboOrder(at(d.minusDays(4), 14), "meituan", other);
        String byFactory = comboOrder(at(d.minusDays(4), 15), "meituan", "cfc_default");
        String platform = sf.sales(null, "meituan", 900, null, 7, "inactive", d);
        Map<String, JsonNode> chosen = items(f.read(f.submit(master(), platform, d.minusDays(10), null, f.project).andExpect(status().isOk()))
                .path("data").path("id").asText());
        assertThat(chosen.keySet()).containsExactly(byFactory).doesNotContain(byOther);
    }

    /** (f)（追-37）：本项目美团专属版本追溯执行过的单，之后更新的全平台美团版本不列。 */
    @Test
    void retroedBySpecificVersionIsLeftAlone() throws Exception {
        String platformOther = sf.sales(null, null, 800, null, 8, "inactive", d.minusDays(400));
        String o = comboOrder(at(d.minusDays(5), 14), "meituan", platformOther);
        executed(v2, d.minusDays(10), 0L, 160L);

        String platform = sf.sales(null, "meituan", 1200, null, 9, "inactive", d);
        assertThat(items(f.read(f.submit(master(), platform, d.minusDays(10), null, f.project).andExpect(status().isOk()))
                .path("data").path("id").asText())).doesNotContainKey(o);
    }

    /** (f) 影响恰为 0 的也算追溯过：V2 与原来同为 8%，执行后全平台美团版本仍不列。 */
    @Test
    void zeroImpactRetroStillGoverns() throws Exception {
        jdbc.update("UPDATE channel_fee_configs SET fee_bps = 800 WHERE id = ?", v2);
        String platformOther = sf.sales(null, null, 800, null, 8, "inactive", d.minusDays(400));
        String o = comboOrder(at(d.minusDays(5), 14), "meituan", platformOther);
        String app = submitted(master(), v2, d.minusDays(10));
        assertThat(items(app)).doesNotContainKey(o);
        assertThat(jdbc.queryForObject("SELECT submitted_unaffected_count FROM settlement_config_retro_applications WHERE id = ?", Integer.class, app))
                .isEqualTo(1);
        f.register(app, true, 0L, 0L).andExpect(status().isOk());
        f.execute(master(), app).andExpect(status().isOk());

        String platform = sf.sales(null, "meituan", 1200, null, 9, "inactive", d);
        assertThat(items(f.read(f.submit(master(), platform, d.minusDays(10), null, f.project).andExpect(status().isOk()))
                .path("data").path("id").asText())).doesNotContainKey(o);
    }

    /** (g)（追-2）：二次追溯从追溯后的佣金起算（800→400、+400）；两次之间退掉一张票，那张票的差额不再算（400→200、+200）。 */
    @Test
    void secondRetroStartsFromTheRetroedFee() throws Exception {
        String o = twoTickets(at(d.minusDays(5), 14));
        // 单里只有游乐自己收的款，不用登记对方结清（2026-12-02 RF-Q3「游乐公司等自收那部分不等登记」；第 1113 条）。
        f.execute(master(), submitted(master(), v2, d.minusDays(10))).andExpect(status().isOk());
        jdbc.update("UPDATE channel_fee_configs SET status = 'inactive' WHERE id = ?", v2);
        String v3 = sf.sales(f.project, "meituan", 500, null, 3, "active", d.plusDays(1));

        JsonNode item = items(submitted(f.staff, v3, d.minusDays(10))).get(o);
        assertThat(item.path("original_fee_cent").asLong()).isEqualTo(800L);
        assertThat(item.path("retro_fee_cent").asLong()).isEqualTo(400L);
        assertThat(item.path("impact_cent").asLong()).isEqualTo(400L);
        assertThat(item.path("original_label").asText()).isEqualTo("10%（第 2 版），已追溯过");

        refund("success", o, ent("tk2_" + o, park));
        JsonNode after = items(submitted(f.staff, v3, d.minusDays(10))).get(o);
        assertThat(after.path("original_fee_cent").asLong()).isEqualTo(400L);
        assertThat(after.path("retro_fee_cent").asLong()).isEqualTo(200L);
        assertThat(after.path("impact_cent").asLong()).isEqualTo(200L);
    }

    /** (h)（追-1）：提交后该版下线、新版 3% 启用，批准后仍按申请那版 10% 执行，version_replaced=true；曾用版填了生效起始日期也能申请。 */
    @Test
    void replacedVersionStillExecutesAtTheSubmittedRate() throws Exception {
        String o = comboOrder(at(d.minusDays(5), 14), "meituan", v1);
        f.issue(o);
        String app = submitted(f.staff, v2, d.minusDays(10));
        jdbc.update("UPDATE channel_fee_configs SET status = 'inactive' WHERE id = ?", v2);
        sf.sales(f.project, "meituan", 300, null, 3, "active", d.plusDays(1));

        f.register(app, 0L, 160L).andExpect(status().isOk());
        f.approve(review(app));

        assertThat(f.appStatus(app)).isEqualTo("executed");
        assertThat(sf.deltas(app).values().stream().mapToLong(Long::longValue).sum()).isEqualTo(160L);
        assertThat(f.detail(app).path("version_replaced").asBoolean()).isTrue();

        jdbc.update("UPDATE channel_fee_configs SET effective_from = ? WHERE id = ?", d.minusDays(400), v1);
        f.submit(master(), v1, d.minusDays(420)).andExpect(status().isOk());
    }

    /** (i)（追-74、追-75、追-19）：卖票那天另一家没有单据的酒吧未标最终 → 提交照过、提示写明；批准 409；没卖票的日子未标不拦。 */
    @Test
    void nonFinalDaysWithSalesBlockApproval() throws Exception {
        comboOrder(at(d.minusDays(5), 14), "meituan", v1);
        String other = f.merchant("other", "bar");
        jdbc.update("UPDATE merchants SET created_at = now() - interval '60 days' WHERE id = ?", other);

        JsonNode body = f.read(f.submit(f.staff, v2, d.minusDays(10)).andExpect(status().isOk()));
        assertThat(body.toString()).contains("通路费追溯other", RetroText.date(d.minusDays(5)));
        String app = body.path("data").path("id").asText();
        f.register(app, 0L, 160L).andExpect(status().isOk());
        assertThatThrownBy(() -> f.approve(review(app))).isInstanceOfSatisfying(ApiException.class,
                error -> assertThat(error.code()).isEqualTo("SETTLEMENT_DATA_NOT_FINAL"));
        assertThat(f.appStatus(app)).isEqualTo("pending_review");
        assertThat(sf.deltas(app)).isEmpty();

        DailyCloseFixture.markRangeFinal(jdbc, "bar", other, d.minusDays(5), d.minusDays(5));
        f.approve(review(app));
        assertThat(f.appStatus(app)).isEqualTo("executed");
    }

    /** (j)（追-79、追-80、2026-12-02 E1-Q4）：酒吧通票 4000、第一段固定 3640；8% 池 3680 够，10% 池 3600 差 0.40 元 → 提交 409；方案激励不算，五项全同的追溯激励放行；到期的票不计。 */
    @Test
    void poolOverflowNeedsAMatchingRetroIncentive() throws Exception {
        String scheme = f.scheme(bar, 3_640L);
        String o = sf.order(at(d.minusDays(1), 14), 4_000L, "meituan", v1);
        String t = sf.issued(o, 1, 1, parts(bar, 4_000L));
        String expired = sf.order(at(d.minusDays(1), 15), 4_000L, "meituan", v1);
        String te = sf.issued(expired, 1, 1, parts(bar, 4_000L));
        jdbc.update("INSERT INTO ticket_pooled_expiry_shares (fact_id, ticket_instance_id, slot_index, opened, seq, weight_cent)"
                + " VALUES (?, ?, 1, 0, 0, 4000)", "st_ue_sf395_" + f.s, te);
        jdbc.update("""
                INSERT INTO pass_incentive_applications (id, scheme_version_id, project_id, kind, status, reason, term_value, term_unit,
                    trial_result, max_excess_cent, submitted_by, decided_by, decided_at, valid_from, valid_until)
                SELECT ?, v.id, v.project_id, 'initial', 'approved', '开业季保底', 2, 'month', '[]'::jsonb, 100000, 'tester_a', 'tester_b',
                       now(), v.effective_at, now() + interval '400 days'
                  FROM ticket_distribution_scheme_versions v WHERE v.id = ?""", "pia_" + scheme, scheme);

        f.isolated(() -> f.submit(f.staff, v2, d.minusDays(1))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_NOT_ALLOWED"))
                .andExpect(jsonPath("$.message").value(containsString("1 张")))
                .andExpect(jsonPath("$.message").value(containsString("0.40 元")));
        assertThat(f.applications(v2)).isZero();

        approvedIncentive(v2, d.minusDays(1), d.minusDays(1), t, 40L);
        f.submit(f.staff, v2, d.minusDays(1)).andExpect(status().isOk());
    }

    /** (j)（追-79、追-2）：这单已执行过一次佣金追溯（已有佣金差额），再提到 12% 会超池 → 追溯激励照常试算：1 张、多贴 0.70 元（第一段固定 3590，池 3600→3520）。 */
    @Test
    void retroIncentiveTrialsOrdersThatWereRetroedBefore() throws Exception {
        f.scheme(bar, 3_590L);
        String o = sf.order(at(d.minusDays(1), 14), 4_000L, "meituan", v1);
        sf.issued(o, 1, 1, parts(bar, 4_000L));
        executed(v2, d.minusDays(10), 0L, 80L);
        jdbc.update("UPDATE channel_fee_configs SET status = 'inactive' WHERE id = ?", v2);
        String v3 = sf.sales(f.project, "meituan", 1200, null, 3, "active", d.plusDays(1));

        JsonNode app = f.read(f.incentive(f.staff, v3, d.minusDays(1)).andExpect(status().isOk())).path("data");
        assertThat(app.path("ticket_count").asInt()).isEqualTo(1);
        assertThat(app.path("subsidy_cent").asLong()).isEqualTo(70L);
    }

    /** (j)（追-136）池变负：预估成本 3610，8% 池 70、10% 池 −10 → 差 0.10 元、有获批追溯激励也 409「不许追溯」。 */
    @Test
    void negativePoolIsNeverAllowed() throws Exception {
        f.giftCost(3_610L);
        String o = sf.order(at(d.minusDays(1), 14), 4_000L, "meituan", v1);
        String t = sf.issued(o, 1, 1, parts(bar, 4_000L));
        approvedIncentive(v2, d.minusDays(1), d.minusDays(1), t, 10_000L);

        f.isolated(() -> f.submit(f.staff, v2, d.minusDays(1))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_NOT_ALLOWED"))
                .andExpect(jsonPath("$.message").value(containsString("差 0.10 元，不许追溯")));
        assertThat(f.applications(v2)).isZero();
    }

    /** (k)（追-100、2026-12-02 E1C-Q5）：比例→每张 300：两张票 640→600、+40；两人票退一人份仍按整张 300。 */
    @Test
    void rateToFixedCountsWholeTickets() throws Exception {
        jdbc.update("UPDATE channel_fee_configs SET fee_bps = 0, fixed_amount_cent = 300 WHERE id = ?", v2);
        String two = twoTickets(at(d.minusDays(5), 14));
        String pair = sf.order(at(d.minusDays(5), 15), 8_000L, "meituan", v1);
        String pt = f.ticket(pair, 2, 1, parts(park, 4_000L));
        refund("success", pair, f.entitlement("ent2_" + pt, "amusement_entry", pair, pt, park, 1, 4_000L, Timestamp.from(at(d.minusDays(5), 15))));

        Map<String, JsonNode> items = items(submitted(f.staff, v2, d.minusDays(10)));

        assertThat(items.get(two).path("original_fee_cent").asLong()).isEqualTo(640L);
        assertThat(items.get(two).path("retro_fee_cent").asLong()).isEqualTo(600L);
        assertThat(items.get(two).path("impact_cent").asLong()).isEqualTo(40L);
        assertThat(items.get(pair).path("original_fee_cent").asLong()).isEqualTo(320L);
        assertThat(items.get(pair).path("retro_fee_cent").asLong()).isEqualTo(300L);
    }

    /** (k) 每张 300→比例 10%：两张票 600→800、−200。 */
    @Test
    void fixedToRateCountsAmounts() throws Exception {
        String old = sf.sales(f.project, "meituan", 0, 300L, 1, "inactive", null);
        String two = sf.order(at(d.minusDays(5), 14), 8_000L, "meituan", old);
        f.ticket(two, 1, 1, parts(park, 4_000L));
        extraTicket(two, parts(park, 4_000L));

        JsonNode item = items(submitted(f.staff, v2, d.minusDays(10))).get(two);

        assertThat(item.path("original_fee_cent").asLong()).isEqualTo(600L);
        assertThat(item.path("retro_fee_cent").asLong()).isEqualTo(800L);
        assertThat(item.path("impact_cent").asLong()).isEqualTo(-200L);
        assertThat(item.path("original_label").asText()).isEqualTo("每张 3.00 元（第 1 版）");
    }

    /** (l)（追-84）：纯游乐票、单店票全部到期没用的 self_only=true；组合通票 false。 */
    @Test
    void selfCollectedOrdersAreMarked() throws Exception {
        String pure = sf.order(at(d.minusDays(5), 14), 2_000L, "meituan", v1);
        f.ticket(pure, 1, 1, parts(park, 2_000L));
        String single = sf.order(at(d.minusDays(5), 15), 4_000L, "meituan", v1);
        jdbc.update("UPDATE ticket_orders SET bar_id = ? WHERE id = ?", bar, single);
        String st = f.ticket(single, 1, 1, parts(bar, 4_000L));
        expired(ent(st, bar), single, bar);
        String mixed = comboOrder(at(d.minusDays(5), 16), "meituan", v1);

        Map<String, JsonNode> items = items(submitted(f.staff, v2, d.minusDays(10)));

        assertThat(items.get(pure).path("self_only").asBoolean()).isTrue();
        assertThat(items.get(pure).path("impact_cent").asLong()).isEqualTo(-40L);
        assertThat(items.get(single).path("self_only").asBoolean()).isTrue();
        assertThat(items.get(mixed).path("self_only").asBoolean()).isFalse();
    }

    /**
     * (m)（追-17）：两张组合票 16000 一单（影响 −320）执行后：执行前核销的 3000 撤销 → 已冲回 −60；另一张没核销的整张退款成功 → 未发生补退 −160；
     * 净额 −100。执行之后才核销又撤销的不标。
     */
    @Test
    void reversedAndNeverPostedAreMarked() throws Exception {
        String o = sf.order(at(d.minusDays(1), 14), 16_000L, "meituan", v1);
        String t1 = f.ticket(o, 1, 1, combo());
        String t2 = extraTicket(o, combo());
        f.issue(o);
        String verified = f.verify(t1, ride, 1, at(d.minusDays(1), 16)); // 与执行同月（前面月份没出单会拦执行，追-50）
        String app = executed(v2, d.minusDays(10), 0L, 320L);

        writtenNow(reverse(verified, ent(t1, ride), o, ride));
        String late = writtenNow(f.verify(t1, park, 1, Instant.now()));
        writtenNow(reverse(late, ent(t1, park), o, park));
        refund("success", o, ent(t2, bar), ent(t2, park), ent(t2, ride));

        JsonNode item = items(app).get(o);
        assertThat(item.path("impact_cent").asLong()).isEqualTo(-320L);
        assertThat(item.path("reversed_cent").asLong()).isEqualTo(-60L);
        assertThat(item.path("never_posted_cent").asLong()).isEqualTo(-160L);
        assertThat(item.path("impact_cent").asLong() - item.path("reversed_cent").asLong() - item.path("never_posted_cent").asLong()).isEqualTo(-100L);
        assertThat(item.path("reversed_note").asText()).contains("已冲回", "未发生补退");
    }

    /** (n) 分派：同为 channel_fee，传通路费层版本不落到本类（没有 ticket_order 明细）；商户账号 POST 403 PLATFORM_SCOPE_REQUIRED、不落申请。 */
    @Test
    void routeVersionsAndMerchantsAreNotServedHere() throws Exception {
        comboOrder(at(d.minusDays(5), 14), "meituan", v1);
        f.route(60, 1, "inactive", d.minusDays(400));
        String route = f.route(38, 2, "active", d);

        JsonNode route395 = f.detail(submitted(f.staff, route, d.minusDays(10)));
        route395.path("items").forEach(i -> assertThat(i.path("document_type").asText()).isNotEqualTo("ticket_order"));

        RequestPostProcessor merchant = f.staffs.staff("usr_sf395_m_" + f.s, "merchant", f.project, bar, "settlement.config.manage",
                "settlement.config.view");
        f.isolated(() -> f.submit(merchant, v2, d.minusDays(10))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PLATFORM_SCOPE_REQUIRED"));
        assertThat(f.applications(v2)).isZero();
    }

    // ---------- 夹具 ----------

    private Map<String, Long> combo() {
        return parts(bar, 4_000L, park, 1_000L, ride, 3_000L);
    }

    /** 一单组合票 8000（不出票、没有池快照；列单不看）。返回订单号。 */
    private String comboOrder(Instant receivedAt, String channel, String config) {
        String o = sf.order(receivedAt, 8_000L, channel, config);
        f.ticket(o, 1, 1, combo());
        return o;
    }

    /** 一单两张游乐票各 4000（票号 tk_、tk2_）。返回订单号。 */
    private String twoTickets(Instant receivedAt) {
        String o = sf.order(receivedAt, 8_000L, "meituan", v1);
        f.ticket(o, 1, 1, parts(park, 4_000L));
        extraTicket(o, parts(park, 4_000L));
        return o;
    }

    /** 同单第二张票（票号 tk2_单号）。返回票号。 */
    private String extraTicket(String o, Map<String, Long> parts) {
        String t = "tk2_" + o;
        Timestamp at = jdbc.queryForObject("SELECT paid_at FROM ticket_orders WHERE id = ?", Timestamp.class, o);
        jdbc.update("""
                INSERT INTO ticket_instances (id, ticket_no, order_id, ticket_type_id, seq_in_order, num_people, total_times, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, 2, 1, 1, 'active', ?, ?)""", t, "NO" + t, o, f.type, at, at);
        parts.forEach((merchant, allocated) -> f.entitlement(o, t, merchant, 1, allocated, at));
        return t;
    }

    /** 一笔退款（status）退掉这些权益；success 的生效时刻取写入那一刻。 */
    private void refund(String status, String o, String... entitlements) {
        String id = "rf_sf395_" + (++seq) + "_" + f.s;
        jdbc.update("INSERT INTO ticket_refunds (id, target_id, refund_amount_cent, reason, refund_channel, status, requested_by, created_at, updated_at,"
                + " succeeded_at) VALUES (?, ?, 4000, '退票', 'original', ?, 'tester', now(), now(), "
                + ("success".equals(status) ? "clock_timestamp()" : "NULL") + ")", id, o, status);
        for (int i = 0; i < entitlements.length; i++) {
            jdbc.update("INSERT INTO ticket_refund_lines (id, refund_id, order_id, entitlement_id, line_type, refund_amount_cent, status, created_at,"
                    + " updated_at) VALUES (?, ?, ?, ?, 'entitlement', 1, 'approved', now(), now())", id + "_" + i, id, o, entitlements[i]);
        }
    }

    private String submitted(RequestPostProcessor who, String config, LocalDate from) throws Exception {
        return f.read(f.submit(who, config, from).andExpect(status().isOk())).path("data").path("id").asText();
    }

    /** 最高权限提交、财务登记对方退回 refunded／补付 paid、最高权限执行。返回申请编号。 */
    private String executed(String config, LocalDate from, long refunded, long paid) throws Exception {
        String app = submitted(master(), config, from);
        f.register(app, refunded, paid).andExpect(status().isOk());
        f.execute(master(), app).andExpect(status().isOk());
        assertThat(f.appStatus(app)).isEqualTo("executed");
        return app;
    }

    private Map<String, JsonNode> items(String app) throws Exception {
        Map<String, JsonNode> out = new TreeMap<>();
        f.detail(app).path("items").forEach(i -> out.put(i.path("document_id").asText(), i));
        return out;
    }

    private String orderNo(String o) {
        return jdbc.queryForObject("SELECT order_no FROM ticket_orders WHERE id = ?", String.class, o);
    }

    private String review(String app) {
        return jdbc.queryForObject("SELECT review_id FROM settlement_config_retro_applications WHERE id = ?", String.class, app);
    }

    /** 该权益到期未核销事实（直插，从没入场）。 */
    private void expired(String entitlement, String o, String merchant) {
        String id = "st_sf395_ue_" + (++seq) + "_" + f.s;
        AppendOnlyTestBypass.update(jdbc, """
                INSERT INTO settlement_transactions (id, transaction_no, transaction_type, entitlement_id, entitlement_type, verified_count,
                    total_times, num_people, allocated_revenue_cent, verified_amount_cent, unverified_amount_cent, beneficiary_type,
                    project_id, settlement_status, entitlement_valid_to, business_at, discount_amount_cent, created_at, updated_at, order_id, merchant_id)
                VALUES (?, ?, 'unverified_expired', ?, 'entry', 0, 1, 1, 4000, 0, 4000, 'merchant', ?, 'confirmed', now(), now(), 0, now(), now(), ?, ?)
                """, id, id.toUpperCase(), entitlement, f.project, o, merchant);
    }

    /** 五项全同的已批追溯激励（夹具直插，同 PassPoolRetroGuardJdbcTests）。 */
    private void approvedIncentive(String configId, LocalDate from, LocalDate to, String ticket, long subsidy) {
        String id = "pri_sf395_" + configId + "_" + subsidy;
        jdbc.update("""
                INSERT INTO pass_retro_incentive_applications (id, config_type, config_id, retro_from, retro_to, project_ids, reason, ticket_count,
                    subsidy_cent, status, submitted_by, decided_by, decided_at)
                VALUES (?, 'channel_fee', ?, ?, ?, ARRAY[?], '合同晚签补扣', 1, ?, 'approved', 'usr_a', 'usr_b', now())""",
                id, configId, from, to, f.project, subsidy);
        jdbc.update("INSERT INTO pass_retro_incentive_tickets (application_id, ticket_instance_id, subsidy_cent) VALUES (?, ?, ?)", id, ticket, subsidy);
    }

    /** 撤销某次核销（冲正消费者本体）。返回冲正事实编号。 */
    private String reverse(String fact, String entitlement, String o, String merchant) {
        String vid = fact.substring("st_vs_".length());
        SettlementReversedConsumer target = AopTestUtils.getUltimateTargetObject(reversedConsumer);
        target.onVerificationReversed(new VerificationReversedEvent(vid, "rv_" + vid, entitlement, o, merchant, 1));
        return "st_vr_rv_" + vid;
    }

    private String writtenNow(String fact) {
        AppendOnlyTestBypass.update(jdbc, "UPDATE settlement_transactions SET created_at = clock_timestamp() WHERE id = ?", fact);
        return fact;
    }
}
