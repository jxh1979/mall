package com.complex.platform.settlement;

// 文件版本：V0.01

import static com.complex.platform.settlement.RouteFeeRetroFixture.at;
import static com.complex.platform.settlement.RouteFeeRetroFixture.parts;
import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.support.AppendOnlyTestBypass;
import com.complex.platform.support.WebLoginFixture;
import com.complex.platform.ticketing.SettlementSettledEvent;
import com.complex.platform.ticketing.VerificationReversedEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DT 段第 504 条 504-R1～504-R3 与第 525 条 525-R1（ENUM:32「其余各域份额自收款之日起即为应付给对应域主管公司的款项」；ENUM:195「选“其他”的商户，
 * 必须在商户档案里指定一家主管公司并说明理由，未指定的不得开通任何结算与分账」；BSM:1311；BSM:751；BSM:755「不得轧差」；规矩 18；10 月 19 日第 7 条；追-83「差额跟
 * 正款走」；追-157「照原单」；18DT 控制席判定 JDT-08「按核销那一刻商户档案的主管公司归属」、JDT-09）：组合通票里「其他」业态的份额、到期款、代付回收与追溯差额
 * 按商户档案主管公司分行、分别挂往来；主管公司就是娱乐平台公司（通票收款主体）时只记在它名下、不挂往来。
 *
 * <p>prod 档：财务与平台管理员走真实网页登录（WebLoginFixture），审阅、过账、主体收入成本利润、支付通路费追溯与内部结算价追溯都经真实接口与真实授权链（蛇形键）。
 * 结算事实直调真实结算消费者与冲正消费者（生产在提交后另开事务跑，直调本体留在测试事务里看得到夹具），到期走真实到期作业、月结走真实引擎；支付通路费追溯照
 * SettlementConfigRetroRouteFee395Tests 的走法经真实接口提交、登记对方结清、最高权限批准即执行。上月取夹具建档那一刻营业日所属月的前一个月，各营业日写死该月的
 * 几号几点。夹具随测试事务回滚。</p>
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
class OtherFormatSupervisingProdHttpTests {

    private static final String SHARE_SOURCES = "('pass_domain_share', 'pass_domain_direct_settlement', 'pass_unverified_attribution')";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private SettlementSettledConsumer settled;
    @Autowired private SettlementReversedConsumer reversed;
    @Autowired private RouteFeeShares shares;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private TicketDistributionSettlementService settlement;
    @Autowired private SettlementExpiryJob expiry;
    private int seq;

    /**
     * 504-R1：上月一张通票三份各 10,000（付款固化通路费 300），「其他」店 O1（主管 S1）、O2（主管 S2）、O3（主管 P＝娱乐平台公司）各一份指定本店的有价套餐、
     * 按内部结算价 2,000 直付；另一单 O1、O3 各一份 10,000（通路费 200）到期没核销。财务读上月单审阅明细：「其他」三行各归主管公司、kind=entity；S1 行域间份额
     * 9,900、到期未核销 9,900，S2 行域间份额 9,900，P 行域间份额与到期都记 0。改前三行合成一行 per_merchant、受益主体为空：断言红。
     */
    @Test
    void otherShareSplitsBySupervisingCompany() throws Exception {
        World w = world();
        RequestPostProcessor finance = w.web.staff("usr_ofs_fin_" + w.f.s, "platform_admin", "org", null, "finance.settlement.view");

        assertThat(otherRows(finance, w.bill)).containsExactlyInAnyOrderEntriesOf(Map.of(
                w.s1, "entity|10000|100|9900|2000|9900",
                w.s2, "entity|10000|100|9900|2000|0",
                w.platform, "entity|10000|100|0|2000|0"));
    }

    /**
     * 504-R2、525-R1：平台管理员网页登录过账上月单：娱乐平台公司对 S1、S2 各挂域间份额应付 9,900 与代付回收应收 2,000（来源号「单号|other|主管公司」），
     * 对 S1 另挂到期未核销归属应付 9,900；对 P 不挂任何往来；对 O1～O3 的指定店直付照旧各 2,000；每笔都按该钱路付账日规则固化到期日。改前对 S1、S2 没有往来：断言红。
     */
    @Test
    void otherSharePostedToSupervisingCompany() throws Exception {
        World w = world();
        postBill(w, w.bill);

        String b = w.bill;
        assertThat(jdbc.queryForList("SELECT source_type || '|' || direction || '|' || counterparty_id || '|' || amount_cent || '|' || source_id"
                + " FROM ar_ap_items WHERE source_type IN " + SHARE_SOURCES + " AND source_id LIKE ?", String.class, b + "|%"))
                .containsExactlyInAnyOrder(
                        "pass_domain_share|payable|" + w.s1 + "|9900|" + b + "|other|" + w.s1,
                        "pass_domain_share|payable|" + w.s2 + "|9900|" + b + "|other|" + w.s2,
                        "pass_domain_direct_settlement|receivable|" + w.s1 + "|2000|" + b + "|other|" + w.s1,
                        "pass_domain_direct_settlement|receivable|" + w.s2 + "|2000|" + b + "|other|" + w.s2,
                        "pass_unverified_attribution|payable|" + w.s1 + "|9900|" + b + "|other|" + w.s1 + "|ue");
        assertThat(jdbc.queryForList("SELECT i.source_type || '|' || (s.route = i.source_type) || '|' || (s.scheduled_due_date = i.due_date)"
                + " FROM ar_ap_items i JOIN internal_payable_schedules s ON s.ar_ap_item_id = i.id WHERE i.source_type IN " + SHARE_SOURCES
                + " AND i.source_id LIKE ?", String.class, b + "|%")).as("各笔按该钱路付账日规则固化到期日").hasSize(5)
                .allMatch(v -> v.endsWith("|true|true"));
        assertThat(jdbc.queryForList("SELECT i.source_type || '|' || i.counterparty_id || '|' || i.amount_cent FROM ar_ap_items i"
                + " JOIN settlement_items s ON s.ar_ap_item_id = i.id WHERE s.bill_id = ?", String.class, b))
                .containsExactlyInAnyOrder("ticket_distribution|" + w.o1 + "|2000", "ticket_distribution|" + w.o2 + "|2000",
                        "ticket_distribution|" + w.o3 + "|2000");
    }

    /**
     * JDT-08：O1 月中由 S1 改归 S2，改前核销的一份归 S1、改后核销的一份归 S2，各自一行。改前合成一行 per_merchant：断言红。
     */
    @Test
    void otherShareFollowsSupervisorAtVerification() throws Exception {
        RouteFeeRetroFixture f = fixture();
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        String platform = entity(f, "p", "娱乐平台公司");
        attribute(f, platform);
        String s1 = entity(f, "s1", "主管公司甲");
        String s2 = entity(f, "s2", "主管公司乙");
        String o1 = other(f, "1", s1);
        YearMonth m0 = YearMonth.from(f.today).minusMonths(1);
        String route = f.route(100, 1, "active", m0.atDay(1));
        String early = f.order(at(m0.atDay(3), 14), 10_000L, 100L, route);
        String t1 = f.ticket(early, 1, 1, parts(o1, 10_000L));
        f.issue(early);
        exclusiveByPrice(f, early, t1, o1, 10_000L, 2_000L, at(m0.atDay(5), 21));
        jdbc.update("UPDATE merchants SET supervising_company_id = ? WHERE id = ?", s2, o1);
        String late = f.order(at(m0.atDay(10), 14), 10_000L, 100L, route);
        String t2 = f.ticket(late, 1, 1, parts(o1, 10_000L));
        f.issue(late);
        exclusiveByPrice(f, late, t2, o1, 10_000L, 2_000L, at(m0.atDay(15), 21));
        String bill = settlement.settleMonth(f.project, m0);
        RequestPostProcessor finance = web.staff("usr_ofs_fin_" + f.s, "platform_admin", "org", null, "finance.settlement.view");

        assertThat(otherRows(finance, bill)).containsExactlyInAnyOrderEntriesOf(Map.of(
                s1, "entity|10000|100|9900|2000|0",
                s2, "entity|10000|100|9900|2000|0"));
    }

    /**
     * 504-R3（追-83）：上月单已过账后，财务网页登录提交支付通路费第 2 版（2%）自上月起的追溯、登记我们真补付 500，最高权限网页登录批准即执行——三份核销与两份
     * 到期事实的通路费各加 100。各家汇总（追-45；JDT-05）：S1、S2 域间份额与 S1 到期在「付给各家各公司的」，P（娱乐平台公司）那份已核销份额与到期在「归娱乐平台
     * 公司自己的」，三块合计＝目标差额 −500、没有「客人还没入场」。随后撤销 O1、O2 的核销。本月单：「其他」差额行按主管公司各一行（S1、S2 域间份额各 −100，
     * S1 到期 −100 记 unverified，P 到期 −100 记 self_collected 只留痕）；冲回行 S1、S2 各 +100，过账时各自冲回自己那条差额往来。
     * 改前 P 那份已核销份额之差落在「客人还没入场」：各家汇总断言红。
     */
    @Test
    void otherRetroDifferenceFollowsPrincipal() throws Exception {
        World w = world();
        postBill(w, w.bill);
        String app = routeRetro(w, 200, 500L);

        Map<String, Long> parties = new TreeMap<>();
        jdbc.query("SELECT bucket, party_type, party_id, money_kind, pay_cent - collect_cent FROM settlement_config_retro_parties"
                + " WHERE application_id = ? AND phase = 'executed'", rs -> {
            parties.put(rs.getString(1) + "|" + rs.getString(2) + "|" + rs.getString(3) + "|" + rs.getString(4), rs.getLong(5));
        }, app);
        assertThat(parties).as("各家汇总：P 那份已核销份额归娱乐平台公司自己，不挂「客人还没入场」").containsExactlyInAnyOrderEntriesOf(Map.of(
                "paid|entity|" + w.s1 + "|inter_entity", -100L,
                "paid|entity|" + w.s2 + "|inter_entity", -100L,
                "paid|entity|" + w.s1 + "|unverified", -100L,
                "self|entity|" + w.platform + "|inter_entity", -100L,
                "self|entity|" + w.platform + "|unverified", -100L));
        reverse(w.facts[0], w.o1);
        reverse(w.facts[1], w.o2);
        String now = settleNow(w);
        postBill(w, now);

        Map<String, Long> lines = new TreeMap<>();
        jdbc.query("SELECT line_type, kind, business_format, entity_id, amount_cent, status FROM settlement_bill_retro_lines WHERE bill_id = ?"
                + " AND application_id = ? AND kind IN ('inter_entity', 'unverified', 'self_collected')", rs -> {
            lines.put(rs.getString(1) + "|" + rs.getString(2) + "|" + rs.getString(3) + "|" + rs.getString(4) + "|" + rs.getString(6), rs.getLong(5));
        }, now, app);
        assertThat(lines).containsExactlyInAnyOrderEntriesOf(Map.of(
                "adjust|inter_entity|other|" + w.s1 + "|posted", -100L,
                "adjust|inter_entity|other|" + w.s2 + "|posted", -100L,
                "adjust|unverified|other|" + w.s1 + "|posted", -100L,
                "adjust|self_collected|other|" + w.platform + "|memo", -100L,
                "reversal|inter_entity|other|" + w.s1 + "|posted", 100L,
                "reversal|inter_entity|other|" + w.s2 + "|posted", 100L));
        assertThat(jdbc.queryForList("SELECT i.source_type || '|' || i.direction || '|' || i.counterparty_id || '|' || i.amount_cent"
                + " FROM settlement_bill_retro_lines rl JOIN ar_ap_items i ON i.id = rl.ar_ap_item_id WHERE rl.bill_id = ? AND rl.application_id = ?"
                + " AND rl.line_type = 'adjust'", String.class, now, app)).containsExactlyInAnyOrder(
                "pass_domain_share|receivable|" + w.s1 + "|100", "pass_domain_share|receivable|" + w.s2 + "|100",
                "pass_unverified_attribution|receivable|" + w.s1 + "|100");
        assertThat(jdbc.queryForList("SELECT rv.entity_id || '|' || (l.reverses_item_id = ad.ar_ap_item_id) FROM settlement_bill_retro_lines rv"
                + " JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id = rv.ar_ap_item_id"
                + " JOIN settlement_bill_retro_lines ad ON ad.bill_id = rv.bill_id AND ad.application_id = rv.application_id AND ad.line_type = 'adjust'"
                + " AND ad.kind = rv.kind AND ad.entity_id = rv.entity_id"
                + " WHERE rv.bill_id = ? AND rv.application_id = ? AND rv.line_type = 'reversal' AND rv.kind = 'inter_entity'", String.class, now, app))
                .as("冲回各自对上本家的差额往来").containsExactlyInAnyOrder(w.s1 + "|true", w.s2 + "|true");
    }

    /**
     * 525-R1（追-157「照原单」；规矩 39；JDT-08、JDT-16）：「其他」店 shop 核销那一刻主管公司是 S1（记在结算流水的受益主体上），执行追溯前商户档案主管公司改成 S2；
     * shop 与 O3（主管＝娱乐平台公司）各一份指定本店的有价套餐，内部结算价 2,000 → 2,500，最高权限经网页登录提交并执行追溯：shop 那份娱乐平台公司补付店家 500、
     * 另挂原单那家 S1 代付回收应收 500，成本记 S1，对 S2 不挂任何往来；O3 那份只补付店家 500，成本记娱乐平台公司，不挂代付层。
     * 改前 shop 那份成本记娱乐平台公司、没有对 S1 的代付回收：断言红。
     */
    @Test
    void otherExclusiveInternalPriceRetroBorneBySupervisor() throws Exception {
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        InternalPriceRetroFixture f = new InternalPriceRetroFixture(jdbc, mockMvc, businessDays, web.master(), null);
        String s1 = "be_ofs_s1_" + f.s;
        String s2 = "be_ofs_s2_" + f.s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now()), (?, ?, 'management_company', 'active', now(), now())",
                s1, "主管公司甲" + f.s, s2, "主管公司乙" + f.s);
        supervise(f.shop, s1);
        String o3 = f.merchantNamed("自营纪念品店", "other");
        supervise(o3, f.platform);
        String a = f.item(f.shop, "ofs_a_" + f.s, "指定店套餐甲", 2_000L);
        String b = f.item(o3, "ofs_b_" + f.s, "指定店套餐乙", 2_000L);
        String va = f.exclusive(f.shop, a, 2_000L, 6_000L, InternalPriceRetroFixture.at(f.today.minusDays(3), 14));
        // 核销那一刻的主管公司记在结算流水的受益主体上（同生产 JdbcSettlementTransactionRepository.insertFact；夹具直插的不带，补写成生产形状）。
        AppendOnlyTestBypass.update(jdbc, "UPDATE settlement_transactions SET beneficiary_entity_id = ? WHERE transaction_no = ?", s1, "ST-VS-" + va);
        f.exclusive(o3, b, 2_000L, 6_000L, InternalPriceRetroFixture.at(f.today.minusDays(3), 15));
        f.allFinal();
        supervise(f.shop, s2); // 规矩 39：执行追溯前改了主管公司，之前核销的不动
        String appA = f.run(f.reprice("ofs_a_" + f.s, 2_500L));
        String appB = f.run(f.reprice("ofs_b_" + f.s, 2_500L));

        assertThat(f.ledger(appA)).containsExactlyInAnyOrder("payable|ticket_distribution|500|" + f.shop,
                "receivable|pass_domain_direct_settlement|500|" + s1);
        assertThat(costs(appA)).containsExactly(s1 + "|500");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE counterparty_id = ?", Integer.class, s2)).as("对 S2 没有任何往来").isZero();
        assertThat(jdbc.queryForObject("SELECT l.our_entity_id FROM settlement_config_retro_ledger l JOIN ar_ap_items i ON i.id = l.ar_ap_item_id"
                + " WHERE l.application_id = ? AND i.source_type = 'ticket_distribution'", String.class, appA)).isEqualTo(f.platform);
        assertThat(f.ledger(appB)).containsExactly("payable|ticket_distribution|500|" + o3);
        assertThat(costs(appB)).containsExactly(f.platform + "|500");
    }

    /**
     * 504-R1（规矩 64：内部结算价追溯差额走同一层；ENUM:32）：上月单过账后本月撤销 O1 的核销。财务查 S1：上月门票收入＝份额 10,000＋到期未核销 9,900、专属直付
     * 成本 2,000、渠道费 100；本月门票收入＝追收 −9,900 与原月重算之差 −100、专属直付 −2,000、渠道费 −100。改前 S1 名下没有份额项与专属直付成本：断言红。
     */
    @Test
    void otherShareInSupervisorProfit() throws Exception {
        World w = world();
        postBill(w, w.bill);
        reverse(w.facts[0], w.o1);
        String now = settleNow(w);
        postBill(w, now);
        RequestPostProcessor viewer = w.web.staff("usr_ofs_tax_" + w.f.s, "staff", w.f.project, null, "finance.entity_tax.view");

        JsonNode before = profit(viewer, w.s1, w.m0);
        assertThat(amount(before.path("revenue_items"), "income_type", "ticket")).isEqualTo(19_900L);
        assertThat(amount(before.path("cost_items"), "cost_type", "exclusive_direct_settlement")).isEqualTo(2_000L);
        assertThat(amount(before.path("cost_items"), "cost_type", "channel_fee")).isEqualTo(100L);
        YearMonth m1 = w.m0.plusMonths(1);
        JsonNode after = profit(viewer, w.s1, m1);
        assertThat(amount(after.path("revenue_items"), "income_type", "ticket")).isEqualTo(-10_000L);
        assertThat(after.path("revenue_items").toString()).contains("跨月撤销核销按原月重算之差在当期冲减（所属 " + RetroText.month(w.m0) + "）");
        assertThat(amount(after.path("cost_items"), "cost_type", "exclusive_direct_settlement")).isEqualTo(-2_000L);
        assertThat(amount(after.path("cost_items"), "cost_type", "channel_fee")).isEqualTo(-100L);
        assertThat(jdbc.queryForList("SELECT source_type || '|' || direction || '|' || counterparty_id || '|' || amount_cent FROM ar_ap_items"
                + " WHERE source_type IN " + SHARE_SOURCES + " AND source_id = ?", String.class, now + "|other|" + w.s1 + "|rcv"))
                .containsExactlyInAnyOrder("pass_domain_share|receivable|" + w.s1 + "|9900",
                        "pass_domain_direct_settlement|payable|" + w.s1 + "|2000");
    }

    /**
     * JDT-09（ENUM:195「未指定的不得开通任何结算与分账」）：「其他」店没填主管公司，月结照出、该行受益主体为空；过账 409 SETTLEMENT_DOMAIN_ENTITY_MISSING。
     * 改前该行不挂、过账 200：断言红。
     */
    @Test
    void otherWithoutSupervisorBlocksPosting() throws Exception {
        RouteFeeRetroFixture f = fixture();
        f.retroRoute();
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        String o4 = f.merchant("4", "other");
        YearMonth m0 = YearMonth.from(f.today).minusMonths(1);
        String route = f.route(100, 1, "active", m0.atDay(1));
        String order = f.order(at(m0.atDay(3), 14), 10_000L, 100L, route);
        String ticket = f.ticket(order, 1, 1, parts(o4, 10_000L));
        f.issue(order);
        exclusiveByPrice(f, order, ticket, o4, 10_000L, 2_000L, at(m0.atDay(5), 21));
        String bill = settlement.settleMonth(f.project, m0);
        RequestPostProcessor finance = web.staff("usr_ofs_fin_" + f.s, "platform_admin", "org", null, "finance.settlement.view");
        assertThat(otherRows(finance, bill)).containsExactlyEntriesOf(Map.of("", "entity|10000|100|9900|2000|0"));

        RequestPostProcessor admin = web.staff("usr_ofs_post_" + f.s, "platform_admin", "org", null, "settlement.bill.post");
        f.isolated(() -> mockMvc.perform(post("/api/v1/settlement/bills/" + bill + "/post").with(admin))
                .andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("SETTLEMENT_DOMAIN_ENTITY_MISSING")));
    }

    // ---------- 夹具 ----------

    private record World(RouteFeeRetroFixture f, WebLoginFixture web, YearMonth m0, String platform, String s1, String s2, String o1,
                         String o2, String o3, String route, String order, String later, String[] facts, String bill) {
    }

    /** 上月造数并出上月单（见 otherShareSplitsBySupervisingCompany 说明）。 */
    private World world() throws Exception {
        RouteFeeRetroFixture f = fixture();
        f.retroRoute();
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        String platform = entity(f, "p", "娱乐平台公司");
        attribute(f, platform);
        String s1 = entity(f, "s1", "主管公司甲");
        String s2 = entity(f, "s2", "主管公司乙");
        String o1 = other(f, "1", s1);
        String o2 = other(f, "2", s2);
        String o3 = other(f, "3", platform);
        YearMonth m0 = YearMonth.from(f.today).minusMonths(1);
        String route = f.route(100, 1, "active", m0.atDay(1));
        String order = f.order(at(m0.atDay(3), 14), 30_000L, 300L, route);
        String ticket = f.ticket(order, 1, 1, parts(o1, 10_000L, o2, 10_000L, o3, 10_000L));
        f.issue(order);
        String[] facts = {
                exclusiveByPrice(f, order, ticket, o1, 10_000L, 2_000L, at(m0.atDay(5), 21)),
                exclusiveByPrice(f, order, ticket, o2, 10_000L, 2_000L, at(m0.atDay(6), 21)),
                exclusiveByPrice(f, order, ticket, o3, 10_000L, 2_000L, at(m0.atDay(7), 21))};
        String later = f.order(at(m0.atDay(3), 15), 20_000L, 200L, route);
        f.ticket(later, 1, 1, parts(o1, 10_000L, o3, 10_000L));
        f.issue(later);
        jdbc.update("UPDATE issued_entitlements SET valid_to = ? WHERE order_id = ?", Timestamp.from(at(m0.atDay(20), 23)), later);
        expiry.expireUnverified(at(m0.atDay(21), 3));
        String bill = settlement.settleMonth(f.project, m0);
        return new World(f, web, m0, platform, s1, s2, o1, o2, o3, route, order, later, facts, bill);
    }

    private RouteFeeRetroFixture fixture() throws Exception {
        return new RouteFeeRetroFixture(jdbc, null, events, settled, shares, reviews, transactions, businessDays);
    }

    private String entity(RouteFeeRetroFixture f, String tag, String name) {
        String id = "be_ofs_" + tag + "_" + f.s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", id, name + f.s);
        return id;
    }

    /** 本综合体通票收入归属（项目级直插）。 */
    private void attribute(RouteFeeRetroFixture f, String entity) {
        jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status,"
                + " updated_by, updated_at) VALUES (?, ?, 'all_pass_ticket', ?, 'entity', 'active', 'tester', now())", "rsa_ofs_" + f.s, f.project,
                entity);
    }

    /** 「其他」商户与商户档案主管公司。 */
    private String other(RouteFeeRetroFixture f, String tag, String supervisor) {
        String id = f.merchant(tag, "other");
        supervise(id, supervisor);
        return id;
    }

    private void supervise(String merchant, String supervisor) {
        jdbc.update("UPDATE merchants SET supervising_company_id = ?, supervising_company_reason = '商户档案指定主管公司' WHERE id = ?", supervisor,
                merchant);
    }

    /** 组合通票指定本店的有价套餐：专属本店、按内部结算价直付（真实结算消费者直调本体）。返回事实编号。 */
    private String exclusiveByPrice(RouteFeeRetroFixture f, String order, String ticket, String merchant, long share, long price, Instant at) {
        String entitlement = "ent_" + ticket + "_" + merchant;
        String type = jdbc.queryForObject("SELECT entitlement_type FROM issued_entitlements WHERE id = ?", String.class, entitlement);
        jdbc.update("UPDATE issued_entitlements SET used_times = 1 WHERE id = ?", entitlement);
        String vid = "v_ofs_x" + (++seq) + "_" + f.s;
        SettlementSettledConsumer target = AopTestUtils.getUltimateTargetObject(settled);
        target.onSettlementSettled(new SettlementSettledEvent(vid, at, entitlement, order, f.type, type, merchant, 1, 1, 1, share,
                at.plusSeconds(86_400L * 30), merchant, price, null, f.project, ticket));
        return "st_vs_" + vid;
    }

    /** 此刻撤销一次核销（真实冲正消费者直调本体）。 */
    private void reverse(String fact, String merchant) {
        String vid = fact.substring("st_vs_".length());
        Map<String, Object> st = jdbc.queryForMap("SELECT entitlement_id, order_id FROM settlement_transactions WHERE id = ?", fact);
        SettlementReversedConsumer target = AopTestUtils.getUltimateTargetObject(reversed);
        target.onVerificationReversed(new VerificationReversedEvent(vid, "rv_" + vid, (String) st.get("entitlement_id"), (String) st.get("order_id"),
                merchant, 1));
    }

    /**
     * 支付通路费追溯（照 SettlementConfigRetroRouteFee395Tests 的走法）：第 1 版停用、第 2 版 bps 万分比今天生效；财务网页登录提交自上月 1 日起的追溯，财务登记我们
     * 真补付 paid 与凭证，最高权限网页登录批准即执行。返回申请编号。
     */
    private String routeRetro(World w, int bps, long paid) throws Exception {
        jdbc.update("UPDATE channel_fee_configs SET status = 'inactive' WHERE id = ?", w.route);
        String v2 = w.f.route(bps, 2, "active", w.f.today);
        RequestPostProcessor master = w.web.master();
        String evidence = data(mockMvc.perform(multipart("/api/v1/evidence/attachments/upload")
                .file(new MockMultipartFile("file", "statement.pdf", "application/pdf", "%PDF-1.4 ofs".getBytes(StandardCharsets.UTF_8)))
                .param("business_type", "settlement_config_retro_application").with(master))).path("id").asText();
        RequestPostProcessor drafter = w.web.staff("usr_ofs_cfg_" + w.f.s, "staff", w.f.project, null, "settlement.config.manage",
                "settlement.config.view");
        String app = data(postJson(drafter, RouteFeeRetroFixture.BASE + "/retro-applications", """
                {"idempotency_key": "%s", "config_type": "channel_fee", "config_id": "%s", "retro_from": "%s",
                 "reason_category": "entry_error", "reason": "通路费录错", "evidence_attachment_ids": ["%s"]}"""
                .formatted(key(w), v2, w.m0.atDay(1), evidence))).path("id").asText();
        RequestPostProcessor payables = w.web.staff("usr_ofs_ar_" + w.f.s, "staff", w.f.project, null, "finance.ar_ap.manage");
        data(postJson(payables, RouteFeeRetroFixture.BASE + "/retro-applications/" + app + "/counterparty-settlements", """
                {"idempotency_key": "%s", "already_at_rate": false, "refunded_cent": 0, "paid_cent": %d, "settled_on": "%s",
                 "evidence_attachment_ids": ["%s"]}""".formatted(key(w), paid, w.f.today.minusDays(1), evidence)));
        String review = jdbc.queryForObject("SELECT review_id FROM settlement_config_retro_applications WHERE id = ?", String.class, app);
        data(postJson(master, "/api/v1/platform/supervisor-review/" + review + "/approve", """
                {"decision": "approved", "comment": "已核对", "idempotency_key": "%s"}""".formatted(key(w))));
        assertThat(jdbc.queryForObject("SELECT status FROM settlement_config_retro_applications WHERE id = ?", String.class, app)).isEqualTo("executed");
        return app;
    }

    private ResultActions postJson(RequestPostProcessor who, String path, String body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    /** 200 才取 data（不是 200 时连响应体一起报出来）。 */
    private JsonNode data(ResultActions call) throws Exception {
        MvcResult result = call.andReturn();
        String body = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result.getResponse().getStatus()).as(body).isEqualTo(200);
        return json.readTree(body).path("data");
    }

    private String key(World w) {
        return "ofs-" + (++seq) + "-" + w.f.s;
    }

    /** 本月今天起到月底综合体标齐最终后出本月单。返回单号。 */
    private String settleNow(World w) {
        YearMonth m1 = YearMonth.from(w.f.today);
        markRangeFinal(jdbc, "project", w.f.project, w.f.today, m1.atEndOfMonth());
        return settlement.settleMonth(w.f.project, m1);
    }

    /** 平台管理员网页登录过账。 */
    private void postBill(World w, String bill) throws Exception {
        RequestPostProcessor admin = w.web.staff("usr_ofs_post_" + w.f.s, "platform_admin", "org", null, "settlement.bill.post");
        mockMvc.perform(post("/api/v1/settlement/bills/" + bill + "/post").with(admin)).andExpect(status().isOk());
    }

    /** 审阅明细里「其他」各行：受益主体（空写空串）→「kind|毛额|通路费|域间份额|内部结算价直付|到期未核销」。 */
    private Map<String, String> otherRows(RequestPostProcessor who, String bill) throws Exception {
        JsonNode data = json.readTree(mockMvc.perform(get("/api/v1/settlement/bills/" + bill + "/review").with(who))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
        Map<String, String> out = new TreeMap<>();
        for (JsonNode s : data.path("domain_shares")) {
            if ("other".equals(s.path("business_format").asText())) {
                out.put(s.path("beneficiary_entity_id").asText(""), s.path("beneficiary_kind").asText() + "|" + s.path("gross_revenue_cent").asLong()
                        + "|" + s.path("route_fee_cent").asLong() + "|" + s.path("inter_entity_net_cent").asLong() + "|"
                        + s.path("internal_settled_cent").asLong() + "|" + s.path("unverified_net_cent").asLong());
            }
        }
        return out;
    }

    /** 本申请追溯台账挂的成本「承担方|金额」。 */
    private List<String> costs(String app) {
        return jdbc.queryForList("SELECT c.bearer_entity_id || '|' || c.cost_cent FROM internal_price_retro_costs c JOIN settlement_config_retro_ledger l"
                + " ON l.ar_ap_item_id = c.ar_ap_item_id WHERE l.application_id = ?", String.class, app);
    }

    /** 财务查「主体收入成本利润」（真实请求形状，蛇形键），返回 data。 */
    private JsonNode profit(RequestPostProcessor who, String entity, YearMonth month) throws Exception {
        return json.readTree(mockMvc.perform(get("/api/v1/finance/entity-taxes/profits").param("business_entity_id", entity)
                        .param("start_month", month.toString()).param("end_month", month.toString()).with(who))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    private static long amount(JsonNode items, String key, String type) {
        for (JsonNode n : items) {
            if (type.equals(n.path(key).asText())) {
                return n.path("amount_cent").asLong();
            }
        }
        return 0L;
    }
}
