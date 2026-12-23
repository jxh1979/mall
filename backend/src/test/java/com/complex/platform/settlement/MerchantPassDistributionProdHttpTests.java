package com.complex.platform.settlement;

// 文件版本：V0.01

import static com.complex.platform.settlement.RouteFeeRetroFixture.at;
import static com.complex.platform.settlement.RouteFeeRetroFixture.parts;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.PassPoolFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 FB 段第 660 条 660-R1（ENUM:52「通票分账的计算规则对该酒吧主理人完全可见，包括本店当期核销入场人数、本店在第二段的排名与流量名次、本店适用的
 * 第一段固定额或单价、以及每一张票本店能分到多少；仅其他酒吧分得的具体金额不对其开放」；BSM:1796「主理人侧只看不改」）：商户专区「我的对账」通票分账明细。
 *
 * <p>prod 档：商户账号与过账人走真实网页登录（WebLoginFixture），过账与读取都经真实接口。售票固化、核销走真实监听与消费者，月结走真实引擎；账期取当前营业月往前
 * 两个月，各时刻写死到该月几号几点。放在本包是为了直接用 {@link RouteFeeRetroFixture}。夹具随测试事务回滚。</p>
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
class MerchantPassDistributionProdHttpTests {

    private static final String PATH = "/api/v1/merchant-portal/pass-distributions";
    private static final String VIEW = "merchant.portal.settlement.view";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private SettlementSettledConsumer settled;
    @Autowired private RouteFeeShares shares;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private TicketDistributionSettlementService settlement;

    private RouteFeeRetroFixture f;
    private WebLoginFixture web;
    private YearMonth month;
    /** 甲在第一段，乙（本店）、丙在第二段。 */
    private String first;
    private String mine;
    private String other;
    private String dining;
    private RequestPostProcessor owner;

    @BeforeEach
    void seed() throws Exception {
        InternalPayDayFixtures.seed(jdbc);
        f = new RouteFeeRetroFixture(jdbc, null, events, settled, shares, reviews, transactions, businessDays);
        web = new WebLoginFixture(mockMvc, jdbc);
        month = YearMonth.from(f.today).minusMonths(2);
        first = f.merchant("甲", "bar");
        mine = f.merchant("乙", "bar");
        other = f.merchant("丙", "bar");
        dining = f.merchant("餐饮", "catering");
        owner = account("mine", mine, VIEW);
    }

    /**
     * 甲第一段每份固定 10.00 元，乙、丙第二段。票款 100／200／100／6 元，各扣 1% 通路费；乙入场三次、丙两次、甲四次：
     * 前四张票乙都排第一、占 57%，全月流量名次第二；逐票之和＝该单乙的通票应付。第四张池只有 5.94 元，甲那份超池由补贴行补足、第二段没有余额。
     * 前四张第二段只有乙、丙两家，占比与余额回空，免得配上本店分得算出丙的金额（结算 PRD §5.1a）；第五张第二段三家，两项照给。
     */
    @Test
    void barSeesHowEachTicketIsSplit() throws Exception {
        f.scheme(first, 1_000L);
        String t1 = sell(month.atDay(3), 10_000L, first, mine, other);
        String t2 = sell(month.atDay(4), 20_000L, first, mine, other);
        String t3 = sell(month.atDay(5), 10_000L, first, mine, other);
        String t4 = sell(month.atDay(6), 600L, first, mine, other);
        String fourth = f.merchant("丁", "bar");
        String t5 = sell(month.atDay(7), 10_000L, mine, other, fourth);
        enter(t1, month.atDay(7), first, mine, other);
        enter(t2, month.atDay(8), first, mine);
        enter(t3, month.atDay(9), first, other);
        enter(t4, month.atDay(10), first, mine);
        enter(t5, month.atDay(11), fourth);
        String bill = settlement.settleMonth(f.project, month);

        assertHidden(bill, "没过账");
        postBill(bill);
        visibleAt("now() + interval '1 day'");
        assertHidden(bill, "过账了但没到可查看日");
        visibleAt("now() - interval '1 day'");

        MvcResult result = mockMvc.perform(get(PATH).with(owner)).andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as(body).isEqualTo(200);
        JsonNode data = json.readTree(body).path("data");
        assertThat(bills(data)).containsExactly(bill + "|" + month + "|通路费追溯综合体");
        assertThat(data.path("bill_id").asText()).isEqualTo(bill);
        assertThat(data.path("guest_count").asInt()).as("本店当期核销入场人数").isEqualTo(3);
        assertThat(data.path("flow_rank").asInt()).as("流量名次是全月各店一起排").isEqualTo(2);
        assertThat(rows(data)).containsExactlyInAnyOrderEntriesOf(Map.of(
                no(t1), "通路费追溯通票|1|1|2|||2|1|||5073|settled",
                no(t2), "通路费追溯通票|1|1|2|||2|1|||10716|settled",
                no(t3), "通路费追溯通票|1|1|2|||2|1|||0|unverified",
                no(t4), "通路费追溯通票|1|1|2|||2|1|||0|settled",
                no(t5), "通路费追溯通票|1|1|2|||3|1|40.0|9900|0|unverified"));
        assertThat(data.path("total_amount_cent").asLong()).isEqualTo(15_789L).isEqualTo(pooledPayable(bill, mine));
        // 丙的编号、名称与分得（89.00×43%＝38.27、188.00×43%＝80.84）都不回。
        assertThat(body).doesNotContain(other, "通路费追溯丙", ":3827", ":8084");

        JsonNode second = read(owner, "?bill_id=" + bill + "&page=2&size=3");
        assertThat(second.path("items").path("total").asLong()).isEqualTo(5L);
        Map<String, String> paged = rows(second);
        assertThat(paged).hasSize(2);
        paged.putAll(rows(read(owner, "?page=1&size=3")));
        assertThat(paged).as("两页合起来不重不漏").hasSize(5);

        RequestPostProcessor firstOwner = account("first", first, VIEW);
        String subsidy = " WHERE route = 'platform_incentive_subsidy' AND counterparty_id = ?";
        jdbc.update("UPDATE internal_payable_schedules SET visible_at = now() + interval '1 day'" + subsidy, first);
        assertThat(read(firstOwner, "").path("bills")).as("超池补贴那笔还没到可查看日，合计对不上，先不列").isEmpty();
        jdbc.update("UPDATE internal_payable_schedules SET visible_at = now() - interval '1 day'" + subsidy, first);
        JsonNode firstBar = read(firstOwner, "");
        assertThat(rows(firstBar)).containsEntry(no(t1), "通路费追溯通票|1|1|1|fixed|1000|||||1000|settled").hasSize(4);
        assertThat(firstBar.path("guest_count").asInt()).isEqualTo(4);
        assertThat(firstBar.path("total_amount_cent").asLong()).as("第一段含超池补贴").isEqualTo(4_000L).isEqualTo(pooledPayable(bill, first));

        RequestPostProcessor diner = account("dining", dining, VIEW);
        JsonNode empty = read(diner, "");
        assertThat(empty.path("bills").isArray()).isTrue();
        assertThat(empty.path("bills")).isEmpty();
        assertThat(empty.path("items").isNull()).isTrue();
        mockMvc.perform(get(PATH).param("bill_id", bill).with(diner)).andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail_code").value("SETTLEMENT_BILL_NOT_FOUND"));
    }

    /**
     * 上上月方案缺「两家」档位行，整单第二段暂挂：人数照实、名次为空、合计 0，本店没有应付也过账即可看。上月补配后续算，同单又有单店门票直付、一张本店没核销的票：
     * 人数只算本月通票入场一次，续算行写补配后续算并计入合计，没核销的本店分得 0。
     */
    @Test
    void suspendedTicketsAreListedAndResumedNextMonth() throws Exception {
        PassPoolFixtures.scheme(jdbc, "tdsv_mpd_" + f.s, f.project, Map.of(1, new int[] {10_000}, 3, new int[] {4_000, 3_000, 3_000}));
        String t1 = sell(month.atDay(3), 10_000L, mine, other);
        String t2 = sell(month.atDay(4), 10_000L, mine, other);
        enter(t1, month.atDay(5), mine, other);
        enter(t2, month.atDay(6), mine);
        String suspended = settlement.settleMonth(f.project, month);
        postBill(suspended);

        JsonNode held = read(owner, "");
        assertThat(bills(held)).containsExactly(suspended + "|" + month + "|通路费追溯综合体");
        assertThat(held.path("guest_count").asInt()).isEqualTo(2);
        assertThat(held.path("flow_rank").isNull()).isTrue();
        assertThat(held.path("total_amount_cent").asLong()).isZero();
        assertThat(rows(held)).containsExactlyInAnyOrderEntriesOf(Map.of(
                no(t1), "通路费追溯通票|1|1|2|||2||||0|suspended",
                no(t2), "通路费追溯通票|1|1|2|||2||||0|suspended"));

        YearMonth next = month.plusMonths(1);
        jdbc.update("UPDATE ticket_distribution_scheme_versions SET effective_at = ? WHERE id = ?", Timestamp.from(at(next.atDay(2), 14)),
                f.scheme(first, 1_000L));
        String single = f.order(at(next.atDay(3), 14), 5_000L, 50L, null);
        jdbc.update("UPDATE ticket_orders SET bar_id = ? WHERE id = ?", mine, single);
        f.verify(f.ticket(single, 1, 1, parts(mine, 5_000L)), mine, 1, at(next.atDay(3), 21));
        String t3 = sell(next.atDay(4), 10_000L, mine, other);
        String t4 = sell(next.atDay(5), 10_000L, mine, other);
        enter(t3, next.atDay(6), mine, other);
        enter(t4, next.atDay(7), other);
        String resumed = settlement.settleMonth(f.project, next);
        postBill(resumed);
        visibleAt("now() - interval '1 day'");

        JsonNode data = read(owner, "");
        assertThat(bills(data)).containsExactly(resumed + "|" + next + "|通路费追溯综合体", suspended + "|" + month + "|通路费追溯综合体");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_items WHERE bill_id = ? AND merchant_id = ?", Integer.class, resumed, mine))
                .as("前置：本店在该单有第二段、续算、单店直付三行").isEqualTo(3);
        assertThat(data.path("guest_count").asInt()).isEqualTo(1);
        assertThat(data.path("flow_rank").asInt()).isEqualTo(2);
        assertThat(rows(data)).containsExactlyInAnyOrderEntriesOf(Map.of(
                no(t1), "通路费追溯通票|1|1|2|||2|1|||5643|resumed",
                no(t2), "通路费追溯通票|1|1|2|||2|1|||5643|resumed",
                no(t3), "通路费追溯通票|1|1|2|||2|2|||4257|settled",
                no(t4), "通路费追溯通票|1|1|2|||2|2|||0|unverified"));
        assertThat(data.path("total_amount_cent").asLong()).isEqualTo(15_543L).isEqualTo(pooledPayable(resumed, mine));
        assertThat(rows(read(owner, "?bill_id=" + suspended))).as("换看上一张单").hasSize(2);
    }

    /** 没有商户归属的平台财务、没有查看码的本店员工都 403。 */
    @Test
    void onlyMerchantAccountsWithViewPermission() throws Exception {
        mockMvc.perform(get(PATH).with(web.staff("usr_mpd_fin_" + f.s, "platform_admin", "org", null, VIEW))).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("MERCHANT_SCOPE_REQUIRED"));
        mockMvc.perform(get(PATH).with(account("clerk", mine, "merchant.billing.view"))).andExpect(status().isForbidden());
    }

    // ---------- 夹具 ----------

    private RequestPostProcessor account(String tag, String merchant, String permission) throws Exception {
        return web.staff("usr_mpd_" + tag + "_" + f.s, "staff", f.project, merchant, permission);
    }

    /** 当天 14:00 付清、按 1% 固化通路费的一张单人单次通票，票款由各家均分（余数给第一家）。返回父票编号。 */
    private String sell(LocalDate day, long amount, String... bars) {
        String order = f.order(at(day, 14), amount, amount / 100, null);
        Object[] pairs = new Object[bars.length * 2];
        for (int i = 0; i < bars.length; i++) {
            pairs[i * 2] = bars[i];
            pairs[i * 2 + 1] = amount / bars.length + (i == 0 ? amount % bars.length : 0);
        }
        String ticket = f.ticket(order, 1, 1, parts(pairs));
        f.issue(order);
        return ticket;
    }

    private void enter(String ticket, LocalDate day, String... bars) {
        for (String bar : bars) {
            f.verify(ticket, bar, 1, at(day, 21));
        }
    }

    private void postBill(String bill) throws Exception {
        RequestPostProcessor admin = web.staff("usr_mpd_post_" + f.s, "platform_admin", "org", null, "settlement.bill.post");
        mockMvc.perform(post("/api/v1/settlement/bills/" + bill + "/post").with(admin)).andExpect(status().isOk());
    }

    /** 真实过账的可查看时刻不早于过账时刻，晚于测试事务的 now()，这里挪到指定时刻。 */
    private void visibleAt(String sql) {
        jdbc.update("UPDATE internal_payable_schedules SET visible_at = " + sql + " WHERE counterparty_id IN (?, ?, ?)", first, mine, other);
    }

    private void assertHidden(String bill, String why) throws Exception {
        assertThat(read(owner, "").path("bills")).as(why).isEmpty();
        mockMvc.perform(get(PATH).param("bill_id", bill).with(owner)).andExpect(status().isNotFound());
    }

    private JsonNode read(RequestPostProcessor who, String query) throws Exception {
        MvcResult result = mockMvc.perform(get(PATH + query).with(who)).andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as(body).isEqualTo(200);
        return json.readTree(body).path("data");
    }

    private static List<String> bills(JsonNode data) {
        List<String> out = new ArrayList<>();
        data.path("bills").forEach(b -> out.add(b.path("bill_id").asText() + "|" + b.path("month").asText() + "|" + b.path("project_name").asText()));
        return out;
    }

    /** 票号 → 「票种|人份|入场次数|第几段|第一段规则|第一段金额|参与家数|本票名次|比例|第二段余额|本店分得|状态」。 */
    private static Map<String, String> rows(JsonNode data) {
        Map<String, String> out = new HashMap<>();
        for (JsonNode n : data.path("items").path("items")) {
            List<String> cells = new ArrayList<>();
            for (String key : List.of("ticket_name", "person_no", "visit_no", "segment", "rule_type", "rule_amount_cent", "participant_count",
                    "rank_no", "share_pct", "segment_pool_cent", "amount_cent", "status")) {
                assertThat(n.has(key)).as(key).isTrue();
                cells.add(n.path(key).asText(""));
            }
            out.put(n.path("ticket_no").asText(), String.join("|", cells));
        }
        return out;
    }

    private static String no(String ticket) {
        return "NO" + ticket;
    }

    /** 该单本店的通票应付：分账主行加超池补贴行，不含单店门票那笔。 */
    private long pooledPayable(String bill, String merchant) {
        return jdbc.queryForObject("SELECT sum(a.amount_cent) FROM ar_ap_items a JOIN settlement_items i ON i.id = a.source_id"
                + " WHERE i.bill_id = ? AND i.merchant_id = ? AND i.distribution_method <> 'exclusive_full'"
                + " AND a.source_type IN ('ticket_distribution', 'platform_incentive_subsidy')", Long.class, bill, merchant);
    }
}
