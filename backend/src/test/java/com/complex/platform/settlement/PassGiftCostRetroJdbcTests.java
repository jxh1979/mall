package com.complex.platform.settlement;

// 文件版本：V0.02

import static com.complex.platform.settlement.RouteFeeRetroFixture.at;
import static com.complex.platform.settlement.RouteFeeRetroFixture.master;
import static java.util.Map.entry;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.amusement.AmusementBusinessDayTestFixture;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.governance.review.SupervisorReviewApprovalRequest;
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
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DH 段第 395 条 E1-GC-R1～E1-GC-R4：赠送权益预估成本追溯，真实请求、真实授权链、真实月结与过账，夹具随测试事务回滚。
 * 综合体 P 下酒吧 A、B，票种「豪华通票」；P0＝综合体级按票计 3000（60 天前生效）；T1＝M0 第 10 日 14:00 付清的 1 人 1 次票，A、B 入场各 10000，
 * 第 12 日 21:00 两家都入场（池 17000）；v＝综合体×票种级按票计（今天生效、15:00 启用），出票之后才建（出票取当时生效那版）。
 * 依据：追-1～追-143（赠送权益预估成本追溯各条）、2026-12-02 GC-Q1、GC-Q2、SP-Q2、E1-Q4 类比；总案定影响按池之差。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class PassGiftCostRetroJdbcTests {

    private static final String GROUP = "豪华通票（通路费追溯综合体）：";
    private static final String BY_TICKET = "by_ticket_amount";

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
    @Autowired private PassGiftCostRetroVariance variance;
    @Autowired private JdbcSettlementBillRepository bills;

    private RouteFeeRetroFixture f;
    private String a;
    private String b;
    private String p0;
    private YearMonth m0;
    private YearMonth m1;
    private YearMonth m2;
    private Instant entry;
    private String t1;
    private String[] t1Facts;
    private int seq;
    private final Map<String, String> templates = new HashMap<>();
    private String drinkTpl;

    @BeforeEach
    void seed() throws Exception {
        f = new RouteFeeRetroFixture(jdbc, mockMvc, events, settled, shares, reviews, transactions, businessDays);
        jdbc.update("UPDATE ticket_types SET ticket_name = '豪华通票' WHERE id = ?", f.type);
        a = f.merchant("a", "bar");
        b = f.merchant("b", "bar");
        f.retroRoute();
        m2 = YearMonth.from(f.today);
        m1 = m2.minusMonths(1);
        m0 = m2.minusMonths(2);
        p0 = gift(f.project, null, BY_TICKET, 3_000L, "active", f.today.minusDays(60), at(f.today.minusDays(60), 11));
        entry = at(m0.atDay(12), 21);
        t1 = sold(at(m0.atDay(10), 14), 1, 1, 20_000L);
        t1Facts = enter(t1, 1, 1, entry);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    // ================= E1-GC-R1 列单与执行 =================

    /** ① 员工提交：待审；一张票一行，按池之差 17000→14100、影响 −2900，费用 3000→5900；中文说明不露编号；快照一分不动。 */
    @Test
    void staffSubmitListsTheTicketByPoolDifference() throws Exception {
        String v = v(5_900L);
        Map<String, Object> before = snapshot(t1);

        JsonNode data = submitData(f.staff, v, m0.atDay(1), null);

        assertThat(data.path("status").asText()).isEqualTo("pending_review");
        JsonNode items = data.path("items");
        assertThat(items).hasSize(1);
        JsonNode item = items.get(0);
        assertThat(item.path("document_type").asText()).isEqualTo("pass_pool_snapshot");
        assertThat(item.path("document_id").asText()).isEqualTo(t1);
        assertThat(item.path("original_config_id").asText()).isEqualTo(p0);
        assertThat(amounts(item)).containsExactly(17_000L, 14_100L, -2_900L, 3_000L, 5_900L);
        assertThat(item.path("document_label").asText()).contains("豪华通票", "已入场").doesNotContain("pgc_", "tt_");
        assertThat(snapshot(t1)).isEqualTo(before);
    }

    /**
     * ② 不列的票：整张退款（快照 void）、别的票种、一次没用就到期、不含酒吧入场（没有快照）；固化版本更细（综合体×票种级 4000）的票对综合体级版本不列，
     * 对同级版本照列。
     */
    @Test
    void excludedTicketsAreNotListed() throws Exception {
        Instant sale = at(m0.atDay(10), 15);
        String refunded = sold(sale, 1, 1, 20_000L);
        jdbc.update("UPDATE pass_pool_snapshots SET status = 'void' WHERE ticket_instance_id = ?", refunded);
        String other = sell(f.project, type("别的通票"), sale, 1, 1, 20_000L);
        String forfeited = sold(sale, 1, 1, 20_000L);
        forfeit(forfeited, 1);
        String noPool = sell(f.project, f.type, sale, 1, 1, 20_000L, f.merchant("park", "amusement"));
        String finer = gift(f.project, f.type, BY_TICKET, 4_000L, "active", f.today.minusDays(30), at(f.today.minusDays(30), 11));
        String fixed = sold(sale, 1, 1, 20_000L);
        retire(finer);
        String v = v(5_900L);
        String vp = gift(f.project, null, BY_TICKET, 5_900L, "inactive", f.today, at(f.today, 15));

        assertThat(documentIds(submitData(f.staff, v, m0.atDay(1), null))).containsExactlyInAnyOrder(t1, fixed)
                .doesNotContain(refunded, other, forfeited, noPool);
        assertThat(documentIds(submitData(f.staff, vp, m0.atDay(1), null))).containsExactlyInAnyOrder(t1, other)
                .doesNotContain(fixed, refunded, forfeited, noPool);
    }

    /** ③ 4 人票、2 人来 2 人没来：只算来的两份，2×(10000−750)=18500 → 2×(10000−1475)=17050，影响 −1450。 */
    @Test
    void fourPeopleOnlyTheUnitsThatCame() throws Exception {
        String t = sold(at(m0.atDay(10), 15), 4, 1, 40_000L);
        enter(t, 1, 1, entry);
        enter(t, 2, 1, entry);
        forfeit(t, 3);
        forfeit(t, 4);
        String v = v(5_900L);

        JsonNode item = item(submitData(f.staff, v, m0.atDay(1), null), t);

        assertThat(amounts(item)).containsExactly(18_500L, 17_050L, -1_450L, 3_000L, 5_900L);
        assertThat(item.path("document_label").asText()).contains("4 人票：2 人已入场、2 人没来");
    }

    /**
     * ④ 3 次票：a 用了 1 次、后两次到期 → 9000→8033＝−967；b 后两次还能来 → 27000→24100、去向「本月单＋以后入场」；c 一次没用还能来 → 只「以后入场」。
     */
    @Test
    void threeVisitsCountUsedAndStillUsableVisits() throws Exception {
        Instant sale = at(m0.atDay(10), 15);
        String ta = sold(sale, 1, 3, 30_000L);
        enter(ta, 1, 1, entry);
        forfeit(ta, 1);
        String tb = sold(sale, 1, 3, 30_000L);
        enter(tb, 1, 1, entry);
        String tc = sold(sale, 1, 3, 30_000L);
        settle(m0);
        String v = v(5_900L);

        JsonNode data = submitData(master(), v, m0.atDay(1), null);
        assertThat(amounts(item(data, ta))).containsExactly(9_000L, 8_033L, -967L, 3_000L, 5_900L);
        assertThat(item(data, ta).path("document_label").asText()).contains("3 次票：1 次已入场、2 次没用");
        assertThat(amounts(item(data, tb))).containsExactly(27_000L, 24_100L, -2_900L, 3_000L, 5_900L);
        assertThat(amounts(item(data, tc))).containsExactly(27_000L, 24_100L, -2_900L, 3_000L, 5_900L);
        String app = data.path("id").asText();
        f.execute(master(), app).andExpect(status().isOk());

        assertThat(ref(app, ta)).isEqualTo("month:" + m2);
        assertThat(ref(app, tb)).isEqualTo("month:" + m2 + "+later");
        assertThat(ref(app, tc)).isEqualTo("later");
    }

    /**
     * ⑤ 起止与时刻：起始日 02:00 属前一营业日不列、10:30 列；截止到生效起始日期时 14:00 列、15:30（启用之后）不列；截止缺省时当天的都不列；
     * 按客人付款时间判（E1C-Q3）：客人昨天付、系统今天收的列，客人起始日前一天付、系统起始日收的不列。
     */
    @Test
    void rangeFollowsBusinessDayActivationAndCustomerPaidAt() throws Exception {
        LocalDate d = f.today.minusDays(20);
        String early = sold(at(d, 2), 1, 1, 20_000L);
        String morning = sold(at(d, 10).plusSeconds(1_800L), 1, 1, 20_000L);
        String noon = sold(at(f.today, 14), 1, 1, 20_000L);
        String late = sold(at(f.today, 15).plusSeconds(1_800L), 1, 1, 20_000L);
        String paidIn = sold(at(f.today, 11), 1, 1, 20_000L);
        customerPaid(paidIn, at(f.today.minusDays(1), 20));
        String paidOut = sold(at(d, 11), 1, 1, 20_000L);
        customerPaid(paidOut, at(d.minusDays(1), 20));
        String v = v(5_900L);

        assertThat(documentIds(submitData(master(), v, d, f.today))).containsExactlyInAnyOrder(morning, noon, paidIn)
                .doesNotContain(early, late, paidOut);
        assertThat(documentIds(submitData(master(), v, d, null))).containsExactlyInAnyOrder(morning, paidIn);
    }

    /** ⑥ 全平台默认版只列勾选的综合体：P、Q 各一张出厂默认的票，只勾 P → 只列 P 那张；P0 管的 T1 更细不列。 */
    @Test
    void platformVersionOnlyCoversChosenProjects() throws Exception {
        retire(p0);
        String q = project("另一综合体");
        String qa = "m_k6_qa_" + f.s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, created_at, updated_at)"
                + " VALUES (?, '另一综合体酒吧', 'bar', 'active', ?, now(), now())", qa, q);
        String mine = sold(at(m0.atDay(10), 15), 1, 1, 20_000L);
        String theirs = sell(q, f.type, at(m0.atDay(10), 15), 1, 1, 20_000L, qa);
        String v0 = gift(null, null, BY_TICKET, 5_900L, "inactive", f.today, at(f.today, 15));

        assertThat(documentIds(submitData(master(), v0, m0.atDay(1), null, f.project))).containsExactly(mine).doesNotContain(theirs, t1);
    }

    /** ⑦ 待审期被替换：v 停用、换 v2 6500 后批准，仍按申请那版 5900 执行；已停用的 v 还能再申请。 */
    @Test
    void replacedWhilePendingStillExecutesTheAppliedVersion() throws Exception {
        settle(m0);
        String v = v(5_900L);
        String app = submitted(f.staff, v, m0.atDay(1), null);
        retire(v);
        v(6_500L);

        f.approve(review(app));

        assertThat(f.appStatus(app)).isEqualTo("executed");
        assertThat(giftDeltas(app)).containsExactly(entry(t1, 2_900L));
        assertThat(executedImpact(app, t1)).isEqualTo(-2_900L);
        submit(master(), v, m0.atDay(1), null).andExpect(status().isOk());
    }

    /** ⑧ 二次申请：v 执行后对 v2 6500 申请同一段，原数含已执行差额：14100 → 13500、影响 −600。 */
    @Test
    void secondApplicationStartsFromExecutedDelta() throws Exception {
        settle(m0);
        String v = v(5_900L);
        executed(v, m0.atDay(1), null);
        retire(v);
        String v2 = v(6_500L);

        JsonNode item = item(submitData(master(), v2, m0.atDay(1), null), t1);

        assertThat(amounts(item)).containsExactly(14_100L, 13_500L, -600L, 5_900L, 6_500L);
        assertThat(item.path("original_config_id").asText()).isEqualTo(v);
    }

    /** ⑨ 细的已追溯：T1 按 v（综合体×票种）执行后，综合体级 5000 不再列 T1，同综合体别的票种照列。 */
    @Test
    void finerExecutedRetroGovernsTheTicket() throws Exception {
        String other = sell(f.project, type("别的通票"), at(m0.atDay(10), 15), 1, 1, 20_000L);
        settle(m0);
        executed(v(5_900L), m0.atDay(1), null);
        String vp = gift(f.project, null, BY_TICKET, 5_000L, "inactive", f.today, at(f.today, 15));

        assertThat(documentIds(submitData(master(), vp, m0.atDay(1), null))).containsExactly(other);
    }

    /** ⑨ 影响恰为 0 的细版（3000）执行后，T1 归它管（执行阶段 0 行），综合体级不再列。 */
    @Test
    void zeroImpactExecutionStillGovernsTheTicket() throws Exception {
        String other = sell(f.project, type("别的通票"), at(m0.atDay(10), 15), 1, 1, 20_000L);
        String v4 = v(3_000L);
        String app = executed(v4, m0.atDay(1), null);
        assertThat(executedImpact(app, t1)).isZero();
        String vp = gift(f.project, null, BY_TICKET, 5_000L, "inactive", f.today, at(f.today, 15));

        assertThat(documentIds(submitData(master(), vp, m0.atDay(1), null))).containsExactly(other);
    }

    /**
     * ⑩（E1-Q4 类比）第一段 A 固定 10000：原来就超池的票（毛额 11000、池 8000）按池之差 −2900、要多贴的增加 29.00 元，没有已批追溯激励 409；
     * 批足后可提交。第一段不超池的票（毛额 20000）照池之差 −2900。
     */
    @Test
    void alreadyOverflowingTicketsNeedRetroIncentive() throws Exception {
        f.scheme(a, 10_000L);
        LocalDate d = m0.atDay(11);
        String over = sold(at(d, 14), 1, 1, 11_000L);
        String fine = sold(at(d, 15), 1, 1, 20_000L);
        String v = v(5_900L);

        f.isolated(() -> submit(f.staff, v, d, d)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_NOT_ALLOWED"))
                .andExpect(jsonPath("$.message").value(containsString(GROUP + "1 张追溯后第一段固定额超过可分配池，共要贴 29.00 元")));
        incentive(v, d, d, "approved", Map.of(over, 2_900L));
        JsonNode data = submitData(f.staff, v, d, d);

        assertThat(amounts(item(data, over))).containsExactly(8_000L, 5_100L, -2_900L, 3_000L, 5_900L);
        assertThat(amounts(item(data, fine))).containsExactly(17_000L, 14_100L, -2_900L, 3_000L, 5_900L);
    }

    /**
     * ⑪ 权限与范围：别的综合体的员工 403 CROSS_PROJECT_FORBIDDEN，商户账号 403 PLATFORM_SCOPE_REQUIRED；卖票那天 B 缺「当日退款与冲正记录」→
     * 提交照收、提示写明该日，批准 409 SETTLEMENT_DATA_NOT_FINAL、仍待审、没有差额；补标后批准即执行（范围内没卖票的日子未标不拦）。
     */
    @Test
    void permissionsScopeAndFinalDays() throws Exception {
        settle(m0);
        String v = v(5_900L);
        String q = project("另一综合体");
        RequestPostProcessor otherStaff = f.staffs.staff("usr_k6_o_" + f.s, "staff", q, null, "settlement.config.manage", "settlement.config.view");
        RequestPostProcessor merchantStaff = f.staffs.staff("usr_k6_m_" + f.s, "merchant_staff", f.project, a, "settlement.config.manage",
                "settlement.config.view");
        f.isolated(() -> submit(otherStaff, v, m0.atDay(1), null)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        f.isolated(() -> submit(merchantStaff, v, m0.atDay(1), null)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PLATFORM_SCOPE_REQUIRED"));
        assertThat(f.applications(v)).isZero();

        LocalDate day = m0.atDay(10);
        jdbc.update("UPDATE projects SET created_at = now() - interval '100 days' WHERE id = ?", f.project);
        jdbc.update("UPDATE merchants SET created_at = now() - interval '100 days' WHERE id IN (?, ?)", a, b);
        DailyCloseFixture.markRangeFinal(jdbc, "project", f.project, day, day);
        DailyCloseFixture.markRangeFinal(jdbc, "bar", a, day, day);
        DailyCloseFixture.closeWithMarks(jdbc, "bar", b, day, List.of("orders_verifications", "production_handover", "attendance",
                "anomaly_resolutions"));
        JsonNode data = submitData(f.staff, v, m0.atDay(1), null);
        assertThat(data.path("hints").toString()).contains(day.getYear() + " 年 " + day.getMonthValue() + " 月 " + day.getDayOfMonth() + " 日");
        String app = data.path("id").asText();

        assertThatThrownBy(() -> f.approve(review(app))).isInstanceOfSatisfying(ApiException.class,
                error -> assertThat(error.code()).isEqualTo("SETTLEMENT_DATA_NOT_FINAL"));
        assertThat(f.appStatus(app)).isEqualTo("pending_review");
        assertThat(giftDeltas(app)).isEmpty();

        DailyCloseFixture.closeWithMarks(jdbc, "bar", b, day, List.of("refunds_reversals"));
        f.approve(review(app));
        assertThat(f.appStatus(app)).isEqualTo("executed");
    }

    /**
     * ⑫ 先算再执行（最高权限本人）：提交后待执行、预览不落差额，A、B 已结各追收 1450、待入场与自收为 0；执行后一条 gift_cost 差额 +2900，
     * 去向「差额列入 M2 通票分账单」，快照一分不动。
     */
    @Test
    void previewThenExecuteRecordsOneDelta() throws Exception {
        settle(m0);
        String v = v(5_900L);
        Map<String, Object> before = snapshot(t1);
        String app = submitted(master(), v, m0.atDay(1), null);
        assertThat(f.appStatus(app)).isEqualTo("pending_execute");
        assertThat(giftDeltas(app)).isEmpty();
        Map<String, Long> parties = parties(app);
        assertThat(sum(parties, "paid|", a)).isEqualTo(-1_450L);
        assertThat(sum(parties, "paid|", b)).isEqualTo(-1_450L);
        assertThat(sum(parties, "pending|", "")).isZero();
        assertThat(sum(parties, "self|", "")).isZero();

        f.execute(master(), app).andExpect(status().isOk());

        assertThat(f.appStatus(app)).isEqualTo("executed");
        assertThat(jdbc.queryForList("SELECT component || '|' || target_type || '|' || target_id || '|' || delta_cent FROM ticket_retro_deltas"
                + " WHERE application_id = ?", String.class, app)).containsExactly("gift_cost|pool_snapshot|" + t1 + "|2900");
        assertThat(ref(app, t1)).isEqualTo("month:" + m2);
        assertThat(f.detail(app).path("items").get(0).path("destination").asText()).isEqualTo("差额列入 " + RetroText.month(m2) + "通票分账单");
        assertThat(snapshot(t1)).isEqualTo(before);
    }

    /** ⑬ 付了没入场：T2 照列，合计 −5800；A、B 已结各 1450（只含 T1），没入场的 2900 挂待入场。 */
    @Test
    void paidButNotEnteredIsListedAndPending() throws Exception {
        String t2 = sold(at(m0.atDay(10), 15), 1, 1, 20_000L);
        settle(m0);
        String v = v(5_900L);

        JsonNode data = submitData(master(), v, m0.atDay(1), null);

        assertThat(documentIds(data)).containsExactlyInAnyOrder(t1, t2);
        assertThat(data.path("submitted_impact_cent").asLong()).isEqualTo(-5_800L);
        Map<String, Long> parties = parties(data.path("id").asText());
        assertThat(sum(parties, "paid|", a)).isEqualTo(-1_450L);
        assertThat(sum(parties, "paid|", b)).isEqualTo(-1_450L);
        assertThat(sum(parties, "pending|", "")).isEqualTo(-2_900L);
        assertThat(sum(parties, "self|", "")).isZero();
    }

    // ================= E1-GC-R2 月结、预扣实付表与过账 =================

    /**
     * R2 ④ 执行月单：M2 单 A、B 各一条通票追溯行 −1450（原月 M0），M0 单逐字不变；预扣实付表本单追溯行 P0 −3000、v +5900；
     * 单据列表「赠付追溯调整」2900，赠付差额不含它。
     */
    @Test
    void executionMonthBillCarriesRetroLinesAndVarianceRows() throws Exception {
        String m0Bill = settle(m0);
        List<String> m0Rows = billRows(m0Bill);
        String v = v(5_900L);
        String app = executed(v, m0.atDay(1), null);
        settle(m1);
        String bill = settle(m2);

        assertThat(merchantLines(bill, app)).containsOnly(entry("adjust|pooled|" + a, -1_450L), entry("adjust|pooled|" + b, -1_450L));
        assertThat(lineMonths(bill, app)).containsExactlyInAnyOrder(a + "|" + m0 + "|-1450", b + "|" + m0 + "|-1450");
        assertThat(billRows(m0Bill)).isEqualTo(m0Rows);
        assertThat(rankTier(m0Bill)).containsExactlyInAnyOrder(a + "|8500", b + "|8500");
        assertThat(retroLedger(bill)).containsOnly(entry(app + "|" + p0 + "|-3000|0", -3_000L), entry(app + "|" + v + "|5900|0", 5_900L));
        JsonNode listed = listed(bill, m2);
        assertThat(listed.path("gift_retro_adjust_cent").asLong()).isEqualTo(2_900L);
        assertThat(listed.path("gift_variance_cent").asLong()).isZero();
    }

    /** R2 ⑤ 重跑不增行；再执行一份 v2（6500）后重跑，v 那组不动，v2 的申请另一组（v −5900、v2 +6500），赠付追溯调整 3500。 */
    @Test
    void rerunIsIdempotentAndSecondApplicationAddsItsOwnGroup() throws Exception {
        settle(m0);
        String v = v(5_900L);
        String app = executed(v, m0.atDay(1), null);
        settle(m1);
        String bill = settle(m2);
        int rows = ledgerRows(bill);
        settlement.settleMonth(f.project, m2);
        assertThat(ledgerRows(bill)).isEqualTo(rows);

        retire(v);
        String v2 = v(6_500L);
        String app2 = executed(v2, m0.atDay(1), null);
        settlement.settleMonth(f.project, m2);

        assertThat(retroLedger(bill)).containsOnly(entry(app + "|" + p0 + "|-3000|0", -3_000L), entry(app + "|" + v + "|5900|0", 5_900L),
                entry(app2 + "|" + v + "|-5900|0", -5_900L), entry(app2 + "|" + v2 + "|6500|0", 6_500L));
        assertThat(listed(bill, m2).path("gift_retro_adjust_cent").asLong()).isEqualTo(3_500L);
    }

    /** R2 ⑥ 执行后才入场：T2 按新数在 M2 分（A、B 各 7050），平时那条预扣行归 v；追溯行只有 T1 的。 */
    @Test
    void entryAfterExecutionSettlesAtTheNewFigure() throws Exception {
        String t2 = sold(at(m0.atDay(10), 15), 1, 1, 20_000L);
        settle(m0);
        String v = v(5_900L);
        String app = executed(v, m0.atDay(1), null);
        assertThat(ref(app, t2)).isEqualTo("later");
        enter(t2, 1, 1, Instant.now());
        settle(m1);
        String bill = settle(m2);

        assertThat(rankTier(bill)).containsExactlyInAnyOrder(a + "|7050", b + "|7050");
        assertThat(merchantLines(bill, app)).containsOnly(entry("adjust|pooled|" + a, -1_450L), entry("adjust|pooled|" + b, -1_450L));
        assertThat(baseLedger(bill)).containsEntry(v, 5_900L).doesNotContainKey(p0);
        assertThat(retroLedger(bill)).containsOnly(entry(app + "|" + p0 + "|-3000|0", -3_000L), entry(app + "|" + v + "|5900|0", 5_900L));
    }

    /**
     * R2 ⑦ 按原月名次：M0 里范围外另一张票只到 A，A 多一位客人排第 1（57%、43%），T1 原分 A 9690、B 7310；M2 里另一张只到 B 使名次反过来；
     * 追溯行按原月名次 A −1653、B −1247（14100×57%＝8037、×43%＝6063）。
     */
    @Test
    void retroLinesFollowTheOriginalMonthRanking() throws Exception {
        String onlyA = sold(at(m0.atDay(20), 14), 1, 1, 20_000L);
        verify(onlyA, a, 1, 1, at(m0.atDay(20), 21));
        String m0Bill = settle(m0);
        assertThat(rankTier(m0Bill)).containsExactlyInAnyOrder(a + "|19380", b + "|7310");
        String app = executed(v(5_900L), m0.atDay(1), m0.atDay(15));
        String onlyB = sold(Instant.now(), 1, 1, 20_000L);
        verify(onlyB, b, 1, 1, Instant.now());
        settle(m1);
        String bill = settle(m2);

        assertThat(merchantLines(bill, app)).containsOnly(entry("adjust|pooled|" + a, -1_653L), entry("adjust|pooled|" + b, -1_247L));
    }

    /** R2 ⑧ 第一段 A 固定 5000：A 不出行，B −2900（第二段 12000→9100），自收各栏为 0，预估成本 +2900。 */
    @Test
    void firstSegmentBarHasNoRetroLine() throws Exception {
        f.scheme(a, 5_000L);
        LocalDate d = m0.atDay(11);
        String t = sold(at(d, 14), 1, 1, 20_000L);
        enter(t, 1, 1, entry);
        settle(m0);
        String app = executed(v(5_900L), d, d);
        settle(m1);
        String bill = settle(m2);

        assertThat(merchantLines(bill, app)).containsOnly(entry("adjust|pooled|" + b, -2_900L));
        Map<String, Long> lines = lines(bill, app);
        assertThat(lines).containsEntry("adjust|income_gift|", 2_900L);
        assertThat(lines.keySet()).noneMatch(k -> k.contains("|self_"));
    }

    /** R2 ⑧ 只有 B 到店的票：B 名次第 1 −1653，A 没来那份记未核销减除 −1247，预估成本 +2900。 */
    @Test
    void unvisitedBarShareGoesToSelfDeduction() throws Exception {
        LocalDate d = m0.atDay(11);
        String t = sold(at(d, 14), 1, 1, 20_000L);
        verify(t, b, 1, 1, entry);
        settle(m0);
        String app = executed(v(5_900L), d, d);
        settle(m1);
        String bill = settle(m2);

        assertThat(merchantLines(bill, app)).containsOnly(entry("adjust|pooled|" + b, -1_653L));
        assertThat(lines(bill, app)).containsEntry("adjust|self_deduction|", -1_247L).containsEntry("adjust|income_gift|", 2_900L);
    }

    /**
     * R2 ⑧ 新超池票：T4 第一段 A 10000、毛额 15000（池 12000、B 2000），凭已批追溯激励 900 执行 5900：A 不出行、B −2000、平台激励补贴（追溯）−900；
     * 收付方 B 追收 2000、娱乐平台公司激励补贴 900、待入场 0。
     */
    @Test
    void newOverflowIsBorneByIncentiveSubsidy() throws Exception {
        f.scheme(a, 10_000L);
        LocalDate d = m0.atDay(11);
        String t4 = sold(at(d, 14), 1, 1, 15_000L);
        enter(t4, 1, 1, entry);
        settle(m0);
        String v = v(5_900L);
        incentive(v, d, d, "approved", Map.of(t4, 900L));
        String app = submitted(master(), v, d, d);
        Map<String, Long> parties = parties(app);
        assertThat(sum(parties, "paid|", b)).isEqualTo(-2_000L);
        assertThat(sum(parties, "paid|", a)).isZero();
        assertThat(parties.entrySet().stream().filter(e -> e.getKey().startsWith("self|") && e.getKey().endsWith("|incentive_subsidy"))
                .mapToLong(Map.Entry::getValue).sum()).isEqualTo(-900L);
        assertThat(sum(parties, "pending|", "")).isZero();
        f.execute(master(), app).andExpect(status().isOk());
        settle(m1);
        String bill = settle(m2);

        assertThat(merchantLines(bill, app)).containsOnly(entry("adjust|pooled|" + b, -2_000L));
        assertThat(lines(bill, app)).containsEntry("adjust|income_rest|", -2_900L).containsEntry("adjust|income_gift|", 2_900L)
                .containsEntry("adjust|self_overflow|", -900L);
    }

    /**
     * R2 ⑨ 冲回：M2 单已过账，次月撤销 T1 两次入场 → 追收原结付额各 −8500，另列冲回各 +1450；新单预扣实付表追溯行 P0 +3000、v −5900。
     * 第十八批 DO 段第 524 条 524-R1（追-55「自动冲：原额一行、追溯差额一行」；追-113「拆两行：退票、追溯冲回」）：新单另有一条追收行只冲入场时那版的原额
     * （原月 M0、P0 −3000），追溯部分由追溯冲回行冲，不重不漏——这张票在各单预扣实付表上的预扣合计归零。
     */
    @Test
    void reversalNextMonthWritesItsOwnReversalLines() throws Exception {
        InternalPayDayFixtures.allWorking(jdbc, m0.atDay(1), f.today.plusDays(150));
        postBill(settle(m0));
        String v = v(5_900L);
        String app = executed(v, m0.atDay(1), null);
        settle(m1);
        postBill(settle(m2));
        YearMonth m3 = m2.plusMonths(1);
        String order = orderOf(t1);
        String[] bars = {a, b};
        for (int i = 0; i < 2; i++) {
            String rv = reverse(t1Facts[i], ent(t1, bars[i], 1), order, bars[i]);
            AppendOnlyTestBypass.update(jdbc, "UPDATE settlement_transactions SET business_at = ? WHERE id = ?", Timestamp.from(at(m3.atDay(8), 14)),
                    rv);
        }
        String next = settle(m3);

        assertThat(jdbc.queryForList("SELECT merchant_id || '|' || final_amount_cent FROM settlement_items WHERE bill_id = ?"
                + " AND distribution_method = 'pooled_recovery'", String.class, next)).containsExactlyInAnyOrder(a + "|-8500", b + "|-8500");
        assertThat(merchantLines(next, app)).containsOnly(entry("reversal|pooled|" + a, 1_450L), entry("reversal|pooled|" + b, 1_450L));
        assertThat(retroLedger(next)).containsOnly(entry(app + "|" + p0 + "|3000|0", 3_000L), entry(app + "|" + v + "|-5900|0", -5_900L));
        assertThat(jdbc.queryForList("SELECT recovery_original_month || '|' || config_id || '|' || SUM(accrued_cost_cent) || '|' || SUM(actual_paid_cent)"
                + " FROM pass_gift_cost_variance_ledger WHERE bill_id = ? AND recovery_original_month IS NOT NULL"
                + " GROUP BY recovery_original_month, config_id", String.class, next)).containsExactly(m0.atDay(1) + "|" + p0 + "|-3000|0");
        assertThat(jdbc.queryForObject("SELECT SUM(accrued_cost_cent) FROM pass_gift_cost_variance_ledger WHERE project_id = ?", Long.class,
                f.project)).as("各单预扣合计归零").isZero();
    }

    /** R2 ⑩ 过账：A、B 各一条应收「通票分账（赠送权益预估成本追溯追收）」1450、会计月 M2、到期按追溯补退。 */
    @Test
    void postingCollectsTheRetroRecovery() throws Exception {
        InternalPayDayFixtures.allWorking(jdbc, m0.atDay(1), f.today.plusDays(150));
        settle(m0);
        String app = executed(v(5_900L), m0.atDay(1), null);
        settle(m1);
        String bill = settle(m2);
        postBill(bill);

        assertThat(arAp(bill, app)).containsExactlyInAnyOrder(
                a + "|receivable|ticket_distribution_recovery|1450|通票分账（赠送权益预估成本追溯追收）|" + m2 + "|retro_adjustment",
                b + "|receivable|ticket_distribution_recovery|1450|通票分账（赠送权益预估成本追溯追收）|" + m2 + "|retro_adjustment");
    }

    /** R2 ⑩ 反向：调成 1000（影响 +2000）→ A、B 各一条应付「通票分账（赠送权益预估成本追溯补付）」1000。 */
    @Test
    void postingPaysTheRetroTopUp() throws Exception {
        InternalPayDayFixtures.allWorking(jdbc, m0.atDay(1), f.today.plusDays(150));
        settle(m0);
        String app = executed(v(1_000L), m0.atDay(1), null);
        settle(m1);
        String bill = settle(m2);
        postBill(bill);

        assertThat(arAp(bill, app)).containsExactlyInAnyOrder(
                a + "|payable|ticket_distribution|1000|通票分账（赠送权益预估成本追溯补付）|" + m2 + "|retro_adjustment",
                b + "|payable|ticket_distribution|1000|通票分账（赠送权益预估成本追溯补付）|" + m2 + "|retro_adjustment");
    }

    /** R2 ⑪（追-139）内部结算价追溯不牵动：先有一份执行过的内部结算价追溯覆盖 M0，T1 照算 −2900。 */
    @Test
    void internalPriceRetroDoesNotMoveGiftCost() throws Exception {
        executedApp("internal_price_item", "ipc_k6_" + f.s, m0.atDay(1), m0.atEndOfMonth(), "内部结算价");
        String v = v(5_900L);

        assertThat(amounts(item(submitData(f.staff, v, m0.atDay(1), null), t1))).containsExactly(17_000L, 14_100L, -2_900L, 3_000L, 5_900L);
    }

    /** R2 ⑫ 撤回、驳回的申请：没有差额、月结不记追溯行。 */
    @Test
    void withdrawnAndReturnedApplicationsLeaveNothing() throws Exception {
        String v = v(5_900L);
        String withdrawn = submitted(f.staff, v, m0.atDay(1), null);
        action(f.staff, withdrawn, "withdraw").andExpect(status().isOk());
        String returned = submitted(f.staff, v, m0.atDay(1), null);
        AmusementBusinessDayTestFixture.master();
        try {
            reviews.approve(review(returned), new SupervisorReviewApprovalRequest("k6-" + UUID.randomUUID(), "复核", List.of(), null, "rejected",
                    "起始日填错"));
        } finally {
            SecurityContextHolder.clearContext();
        }
        settle(m0);
        settle(m1);
        String bill = settle(m2);

        assertThat(giftDeltas(withdrawn)).isEmpty();
        assertThat(giftDeltas(returned)).isEmpty();
        assertThat(retroLedger(bill)).isEmpty();
    }

    /**
     * R2 ⑬（SP-Q2 类比）内部结算价追溯实付调整：记一行预扣 0、实付 1000；重跑不增行；改成 600 → 反向一行、新数一行；列表实付随之、赠付追溯调整不变，
     * 平时重跑比对不含它。
     */
    @Test
    void internalPricePaidAdjustmentIsAppendOnly() throws Exception {
        String bill = "sb_k6_" + f.s;
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status, created_at, updated_at)"
                + " VALUES (?, ?, DATE '2091-05-01', DATE '2091-05-31', 'confirmed', now(), now())", bill, f.project);
        YearMonth may = YearMonth.of(2091, 5);
        String app = "scra_k6_ip_" + f.s;

        variance.replaceInternalPricePaid(bill, f.project, may, null, Map.of(app, 1_000L));
        variance.replaceInternalPricePaid(bill, f.project, may, null, Map.of(app, 1_000L));
        assertThat(paidRows(bill)).containsExactly("0|1000|-1000|" + app + "|false");
        assertThat(listed(bill, may).path("gift_actual_paid_cent").asLong()).isEqualTo(1_000L);

        variance.replaceInternalPricePaid(bill, f.project, may, null, Map.of(app, 600L));
        assertThat(paidRows(bill)).containsExactly("0|1000|-1000|" + app + "|false", "0|-1000|1000|" + app + "|true", "0|600|-600|" + app + "|false");
        JsonNode listed = listed(bill, may);
        assertThat(listed.path("gift_actual_paid_cent").asLong()).isEqualTo(600L);
        assertThat(listed.path("gift_retro_adjust_cent").asLong()).isZero();
        assertThat(bills.findVarianceNetByBill(bill)).isEmpty();
    }

    // ================= E1-GC-R3 按件计 =================

    /**
     * ⑭ 按件计：发出平台出资赠饮 2 份，卖票 11:00 时的目录价 1200（15:00 才换 1500）→ 2400、影响 −2400；商户让利小食、收费餐券不进。
     * 出票时取出厂 0 元。
     */
    @Test
    void byItemUsesIssuedPiecesAndThePriceAtSale() throws Exception {
        retire(p0);
        drinks(2, 1);
        String snack = giftTemplate("snack", "sku_k6_s_" + f.s);
        bind(snack, 1, 1, 0L, "merchant_concession");
        String coupon = giftTemplate("coupon", null);
        bind(coupon, 1, 1, 5_000L, "platform_funded");
        String t = sold(at(m0.atDay(10), 11), 1, 1, 20_000L);
        pieces(t, drinkTpl, 1, 2);
        pieces(t, snack, 1, 1);
        pieces(t, coupon, 1, 1);
        String vb = gift(f.project, f.type, "by_item", null, "active", f.today, at(f.today, 15));

        assertThat(amounts(item(submitData(f.staff, vb, m0.atDay(1), null), t))).containsExactly(20_000L, 17_600L, -2_400L, 0L, 2_400L);
    }

    /** ⑮ 一张能用 3 次的赠饮计 3 杯（追-142）：3 次票三份都还能来，3×1200＝3600、影响 −3600。 */
    @Test
    void byItemCountsEveryUsableTime() throws Exception {
        retire(p0);
        drinks(1, 3);
        String t = sold(at(m0.atDay(10), 11), 1, 3, 30_000L);
        pieces(t, drinkTpl, 3, 1);
        String vb = gift(f.project, f.type, "by_item", null, "active", f.today, at(f.today, 15));

        assertThat(amounts(item(submitData(f.staff, vb, m0.atDay(1), null), t))).containsExactly(30_000L, 26_400L, -3_600L, 0L, 3_600L);
    }

    /** ⑯ 售后加绑同一赠饮：当时只发了 2 份，仍按 2400。 */
    @Test
    void bindingAddedAfterSaleDoesNotCount() throws Exception {
        retire(p0);
        drinks(2, 1);
        String t = sold(at(m0.atDay(10), 11), 1, 1, 20_000L);
        pieces(t, drinkTpl, 1, 2);
        bind(drinkTpl, 1, 1, 0L, "platform_funded");
        String vb = gift(f.project, f.type, "by_item", null, "active", f.today, at(f.today, 15));

        assertThat(item(submitData(f.staff, vb, m0.atDay(1), null), t).path("retro_fee_cent").asLong()).isEqualTo(2_400L);
    }

    /** ⑰ 同日改价：11:00 卖的取 1200、16:00 卖的取 1500（15:00 换价）。 */
    @Test
    void sameDayPriceChangeIsTakenAtTheSaleMoment() throws Exception {
        retire(p0);
        drinks(2, 1);
        String morning = sold(at(m0.atDay(10), 11), 1, 1, 20_000L);
        pieces(morning, drinkTpl, 1, 2);
        String afternoon = sold(at(m0.atDay(10), 16), 1, 1, 20_000L);
        pieces(afternoon, drinkTpl, 1, 2);
        String vb = gift(f.project, f.type, "by_item", null, "active", f.today, at(f.today, 15));

        JsonNode data = submitData(f.staff, vb, m0.atDay(1), null);
        assertThat(item(data, morning).path("retro_fee_cent").asLong()).isEqualTo(2_400L);
        assertThat(item(data, afternoon).path("retro_fee_cent").asLong()).isEqualTo(3_000L);
    }

    /** ⑱ 现归按件计：对按件计新版影响 0 不列；按件计执行后再追按票计 5900，按 5900 与现在的 3000 之差 −2900。 */
    @Test
    void currentByItemStaysAndLaterByTicketStartsFromIt() throws Exception {
        retire(p0);
        drinks(2, 1);
        String pb = gift(f.project, f.type, "by_item", null, "active", f.today.minusDays(30), at(f.today.minusDays(30), 11));
        String t = sold(at(m0.atDay(10), 11), 1, 1, 20_000L);
        pieces(t, drinkTpl, 1, 2);
        assertThat(snapshot(t)).containsEntry("gift_cost_cent", 3_000L).containsEntry("gift_cost_config_id", pb);
        retire(pb);
        settle(m0);
        String vb = gift(f.project, f.type, "by_item", null, "active", f.today, at(f.today, 15));

        JsonNode data = submitData(master(), vb, m0.atDay(1), null);
        assertThat(documentIds(data)).doesNotContain(t);
        String app = data.path("id").asText();
        f.execute(master(), app).andExpect(status().isOk());
        assertThat(executedImpact(app, t)).isZero();
        retire(vb);
        String v = v(5_900L);

        JsonNode item = item(submitData(master(), v, m0.atDay(1), null), t);
        assertThat(amounts(item)).containsExactly(17_000L, 14_100L, -2_900L, 3_000L, 5_900L);
        assertThat(item.path("original_config_id").asText()).isEqualTo(vb);
    }

    /** ⑲ 内部结算价已追溯覆盖 M0：按件计新数照卖票那一刻的价，仍 2400。 */
    @Test
    void byItemIgnoresInternalPriceRetro() throws Exception {
        retire(p0);
        drinks(2, 1);
        String t = sold(at(m0.atDay(10), 11), 1, 1, 20_000L);
        pieces(t, drinkTpl, 1, 2);
        executedApp("internal_price_item", "ipc_k6_d2_" + f.s, m0.atDay(1), m0.atEndOfMonth(), "内部结算价");
        String vb = gift(f.project, f.type, "by_item", null, "active", f.today, at(f.today, 15));

        assertThat(item(submitData(f.staff, vb, m0.atDay(1), null), t).path("retro_fee_cent").asLong()).isEqualTo(2_400L);
    }

    // ================= E1-GC-R4 池闸 =================

    /** ⑳ 池变负一律不许：毛额 5000、池 2000，调成 5900 差 9.00 元，列票号；带已批追溯激励照拦；换成 5000（池 0）可提交。 */
    @Test
    void negativePoolIsRefusedWithTicketNumbers() throws Exception {
        LocalDate d = m0.atDay(10);
        String t3 = sold(at(d, 15), 1, 1, 5_000L);
        String v = v(5_900L);

        f.isolated(() -> submit(f.staff, v, d, d)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_NOT_ALLOWED"))
                .andExpect(jsonPath("$.message").value(containsString(GROUP + "NO" + t3 + " 共 1 张追溯后每份可分配池不够扣，差 9.00 元，不许追溯")));
        assertThat(f.applications(v)).isZero();
        incentive(v, d, d, "approved", Map.of(t3, 10_000L));
        f.isolated(() -> submit(f.staff, v, d, d)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString("不许追溯")));
        retire(v);
        String v5 = v(5_000L);
        submit(f.staff, v5, d, d).andExpect(status().isOk());
    }

    /** ⑳ 0 元票：毛额 0、预估成本 0，调成 5900 → 整份拦住（不剔单）。 */
    @Test
    void zeroPriceTicketIsRefusedWhole() throws Exception {
        LocalDate d = m0.atDay(11);
        String zero = sold(at(d, 15), 1, 1, 0L);
        jdbc.update("UPDATE pass_pool_snapshots SET gift_cost_cent = 0, gift_cost_config_id = 'pgc_default', pool_cent = 0 WHERE ticket_instance_id = ?",
                zero);
        String v = v(5_900L);

        f.isolated(() -> submit(f.staff, v, d, d)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString(GROUP + "NO" + zero + " 共 1 张追溯后每份可分配池不够扣，差 59.00 元，不许追溯")));
        assertThat(f.applications(v)).isZero();
    }

    /** ㉑ 超池要追溯激励（GC-Q2）：T4 每份要贴 9.00 元；没有 409，已批 8.00 元 409，待审、驳回的 409，已批 9.00 元放行（影响按池之差 −2900）。 */
    @Test
    void overflowNeedsAnApprovedRetroIncentiveCoveringTheSubsidy() throws Exception {
        f.scheme(a, 10_000L);
        LocalDate d = m0.atDay(11);
        String t4 = sold(at(d, 14), 1, 1, 15_000L);
        String v = v(5_900L);

        f.isolated(() -> submit(f.staff, v, d, d)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_NOT_ALLOWED"))
                .andExpect(jsonPath("$.message").value(containsString(GROUP + "1 张追溯后第一段固定额超过可分配池，共要贴 9.00 元，须先提追溯激励申请、经平台审批")));
        incentive(v, d, d.plusDays(1), "approved", Map.of(t4, 800L));
        f.isolated(() -> submit(f.staff, v, d, d.plusDays(1))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString(GROUP + "已批追溯激励 8.00 元，现在要贴 9.00 元")));
        incentive(v, d, d.plusDays(2), "pending", Map.of(t4, 900L));
        f.isolated(() -> submit(f.staff, v, d, d.plusDays(2))).andExpect(status().isConflict());
        incentive(v, d, d.plusDays(3), "rejected", Map.of(t4, 900L));
        f.isolated(() -> submit(f.staff, v, d, d.plusDays(3))).andExpect(status().isConflict());
        incentive(v, d, d.plusDays(4), "approved", Map.of(t4, 900L));

        assertThat(amounts(item(submitData(f.staff, v, d, d.plusDays(4)), t4))).containsExactly(12_000L, 9_100L, -2_900L, 3_000L, 5_900L);
    }

    /** ㉑（E1-Q4 类比）第一段恰等于池、原来就超池的两张：影响各 −2900、要多贴各 29.00 元，没有批足 409；批足放行。 */
    @Test
    void equalAndAlreadyOverflowingTicketsEachNeedTheirIncrease() throws Exception {
        f.scheme(a, 10_000L);
        LocalDate d = m0.atDay(11);
        String equal = sold(at(d, 14), 1, 1, 13_000L);
        String over = sold(at(d, 15), 1, 1, 11_000L);
        String v = v(5_900L);

        f.isolated(() -> submit(f.staff, v, d, d)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString(GROUP + "2 张追溯后第一段固定额超过可分配池，共要贴 58.00 元")));
        incentive(v, d, d, "approved", Map.of(equal, 2_900L, over, 2_900L));
        JsonNode data = submitData(f.staff, v, d, d);

        assertThat(amounts(item(data, equal))).containsExactly(10_000L, 7_100L, -2_900L, 3_000L, 5_900L);
        assertThat(amounts(item(data, over))).containsExactly(8_000L, 5_100L, -2_900L, 3_000L, 5_900L);
    }

    /**
     * ㉒ 执行时再核：T5 池 7000、调成 9500 剩 500 可提交；批准前别的追溯已执行 +1000（剩 −500）→ 批准 409、仍待审、没有差额；
     * 另一张只执行了 +400（剩 100）批准成功。T4 凭已批 900 提交后，另一份通路费追溯先执行使池再少 50 → 批准 409。
     */
    @Test
    void approvalRejudgesThePoolWithOtherExecutedRetros() throws Exception {
        LocalDate d5 = m0.atDay(11);
        LocalDate d6 = m0.atDay(12);
        LocalDate d4 = m0.atDay(13);
        String t5 = sold(at(d5, 14), 1, 1, 10_000L);
        String t6 = sold(at(d6, 14), 1, 1, 10_000L);
        f.scheme(a, 10_000L);
        String t4 = sold(at(d4, 14), 1, 1, 15_000L);
        String v95 = v(9_500L);
        String app5 = submitted(f.staff, v95, d5, d5);
        String app6 = submitted(f.staff, v95, d6, d6);
        f.executedDelta("sales_fee", "pool_snapshot", t5, orderOf(t5), 1_000L);
        f.executedDelta("sales_fee", "pool_snapshot", t6, orderOf(t6), 400L);

        assertThatThrownBy(() -> f.approve(review(app5))).isInstanceOfSatisfying(ApiException.class,
                error -> assertThat(error.code()).isEqualTo("RETRO_NOT_ALLOWED"));
        assertThat(f.appStatus(app5)).isEqualTo("pending_review");
        assertThat(giftDeltas(app5)).isEmpty();
        f.approve(review(app6));
        assertThat(f.appStatus(app6)).isEqualTo("executed");

        retire(v95);
        String v = v(5_900L);
        incentive(v, d4, d4, "approved", Map.of(t4, 900L));
        String app4 = submitted(f.staff, v, d4, d4);
        f.executedDelta("route_fee", "pool_snapshot", t4, orderOf(t4), 50L);
        assertThatThrownBy(() -> f.approve(review(app4))).isInstanceOfSatisfying(ApiException.class, error -> {
            assertThat(error.code()).isEqualTo("RETRO_NOT_ALLOWED");
            assertThat(error.getMessage()).contains("已批追溯激励 9.00 元，现在要贴 9.50 元");
        });
        assertThat(f.appStatus(app4)).isEqualTo("pending_review");
    }

    // ================= 夹具 =================

    /** 一版赠送权益预估成本（非草案，启用时刻照给）。 */
    private String gift(String project, String type, String mode, Long amount, String status, LocalDate from, Instant activated) {
        String id = "pgc_k6_" + (++seq) + "_" + f.s;
        jdbc.update("""
                INSERT INTO pass_gift_cost_configs (id, project_id, ticket_type_id, prededuct_mode, ticket_gift_amount_cent, status, is_draft,
                    updated_by, effective_from, activated_at, updated_at)
                VALUES (?, ?, ?, ?, ?, ?, FALSE, 'tester', ?, ?, ?)""", id, project, type, mode, amount, status, from, Timestamp.from(activated),
                Timestamp.from(activated));
        return id;
    }

    /** 本综合体本票种按票计一版：今天生效、15:00 启用。 */
    private String v(long amount) {
        return gift(f.project, f.type, BY_TICKET, amount, "active", f.today, at(f.today, 15));
    }

    private void retire(String config) {
        jdbc.update("UPDATE pass_gift_cost_configs SET status = 'inactive' WHERE id = ?", config);
    }

    private String type(String name) {
        String id = "tt_k6_" + (++seq) + "_" + f.s;
        jdbc.update("""
                INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, stock_required, status, created_at, updated_at)
                VALUES (?, ?, 'fixed_price', FALSE, 'published', now(), now())""", id, name);
        jdbc.update("""
                INSERT INTO comprehensive_service_fee_configs (id, project_id, merchant_id, ticket_type_id, fee_bps, monthly_cap_amount_cent, status, is_draft)
                VALUES (?, ?, NULL, ?, 0, NULL, 'active', FALSE)""", "csfc_k6_" + (++seq) + "_" + f.s, f.project, id);
        return id;
    }

    private String project(String name) {
        String id = "prj_k6_" + (++seq) + "_" + f.s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                id, name);
        return id;
    }

    private String order(String project, String type, Instant paidAt, long amount) {
        String id = "o_k6_" + (++seq) + "_" + f.s;
        Timestamp at = Timestamp.from(paidAt);
        jdbc.update("""
                INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, currency, pay_status,
                    issue_status, status, created_at, updated_at, project_id, paid_at)
                VALUES (?, ?, ?, 1, 'app', ?, 'CNY', 'paid', 'issued', 'created', ?, ?, ?, ?)""", id, "K6" + seq + f.s, type, amount, at, at, project, at);
        shares.fixSalesChannelFee(id);
        return id;
    }

    private String sold(Instant paidAt, int people, int times, long gross) {
        return sell(f.project, f.type, paidAt, people, times, gross);
    }

    /**
     * 一张付清的通票：people 人、times 次，每人份各覆盖酒吧入场一条（毛额按家、按人份均分；不给酒吧时 A、B）；出票走真实监听，
     * 快照写入时刻对齐付款时刻（生产在付款出票同一事务写）。返回票号。
     */
    private String sell(String project, String type, Instant paidAt, int people, int times, long gross, String... bars) {
        String o = order(project, type, paidAt, gross);
        String t = "tk_" + o;
        Timestamp at = Timestamp.from(paidAt);
        jdbc.update("""
                INSERT INTO ticket_instances (id, ticket_no, order_id, ticket_type_id, seq_in_order, num_people, total_times, status, created_at, updated_at)
                VALUES (?, ?, ?, ?, 1, ?, ?, 'active', ?, ?)""", t, "NO" + t, o, type, people, times, at, at);
        String[] covering = bars.length == 0 ? new String[] {a, b} : bars;
        long each = gross / ((long) covering.length * people);
        for (int slot = 1; slot <= people; slot++) {
            for (String bar : covering) {
                insertEntitlement(ent(t, bar, slot), template("entry", bar), "entry", o, t, type, bar, times, each, slot, at);
            }
        }
        f.issue(o);
        jdbc.update("UPDATE pass_pool_snapshots SET created_at = ? WHERE ticket_instance_id = ?", at, t);
        return t;
    }

    private static String ent(String ticket, String bar, int slot) {
        return "e" + slot + "_" + bar + "_" + ticket.substring(3);
    }

    private String template(String entType, String merchant) {
        return templates.computeIfAbsent(entType + "|" + merchant, k -> {
            String id = "et_k6_" + (++seq) + "_" + f.s;
            jdbc.update("""
                    INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status,
                        merchant_id, created_at, updated_at) VALUES (?, '入场', ?, 1, 0, 'active', ?, now(), now())""", id, entType, merchant);
            return id;
        });
    }

    private void insertEntitlement(String id, String template, String entType, String o, String t, String type, String merchant, int times,
                                   long allocated, int slot, Timestamp at) {
        jdbc.update("""
                INSERT INTO issued_entitlements (id, ticket_type_id, order_id, entitlement_template_id, entitlement_code,
                    entitlement_type, merchant_id, total_times, used_times, status, valid_from, valid_to, created_at, updated_at,
                    allocated_revenue_cent, parent_ticket_id, slot_index)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, 'active', ?, ?, now(), now(), ?, ?, ?)""",
                id, type, o, template, id, entType, merchant, times, at, Timestamp.from(at.toInstant().plusSeconds(86_400L * 365)), allocated, t,
                slot);
    }

    /** 某人份在某家第 used 次入场（真实核销消费者本体）。返回事实编号。 */
    private String verify(String t, String bar, int slot, int used, Instant at) {
        String id = ent(t, bar, slot);
        Map<String, Object> e = jdbc.queryForMap("SELECT order_id, ticket_type_id, total_times, allocated_revenue_cent FROM issued_entitlements"
                + " WHERE id = ?", id);
        jdbc.update("UPDATE issued_entitlements SET used_times = ? WHERE id = ?", used, id);
        String project = jdbc.queryForObject("SELECT project_id FROM ticket_orders WHERE id = ?", String.class, e.get("order_id"));
        String vid = "v_k6_" + (++seq) + "_" + f.s;
        SettlementSettledConsumer target = AopTestUtils.getUltimateTargetObject(settled);
        target.onSettlementSettled(new SettlementSettledEvent(vid, at, id, (String) e.get("order_id"), (String) e.get("ticket_type_id"), "entry", bar,
                ((Number) e.get("total_times")).intValue(), used, 1, ((Number) e.get("allocated_revenue_cent")).longValue(),
                at.plusSeconds(86_400L * 365), null, null, null, project, t));
        return "st_vs_" + vid;
    }

    /** 某人份 A、B 都第 visit 次入场。返回两条事实编号。 */
    private String[] enter(String t, int slot, int visit, Instant at) {
        return new String[] {verify(t, a, slot, visit, at), verify(t, b, slot, visit, at)};
    }

    /** 某人份到期作废（再也来不了）。 */
    private void forfeit(String t, int slot) {
        jdbc.update("UPDATE issued_entitlements SET valid_to = now() - interval '1 day' WHERE parent_ticket_id = ? AND slot_index = ?", t, slot);
    }

    private void customerPaid(String t, Instant at) {
        jdbc.update("UPDATE ticket_orders SET customer_paid_at = ? WHERE id = ?", Timestamp.from(at), orderOf(t));
    }

    private String orderOf(String t) {
        return jdbc.queryForObject("SELECT order_id FROM ticket_instances WHERE id = ?", String.class, t);
    }

    private Map<String, Object> snapshot(String t) {
        return jdbc.queryForMap("SELECT gift_cost_cent, gift_cost_config_id, pool_cent, status FROM pass_pool_snapshots WHERE ticket_instance_id = ?", t);
    }

    /** 赠饮目录两版（1200：M0 第 5 日 10:00 启用、第 10 日 15:00 换版停用；1500：第 10 日 15:00 启用）与票种一项平台出资赠饮绑定。 */
    private void drinks(int quantity, int totalTimes) {
        String code = drinkCode();
        catalog("ipc_k6_d1_" + f.s, code, 1_200L, "inactive", at(m0.atDay(5), 10), at(m0.atDay(10), 15));
        catalog("ipc_k6_d2_" + f.s, code, 1_500L, "active", at(m0.atDay(10), 15), at(m0.atDay(10), 15));
        drinkTpl = giftTemplate("drink", code);
        bind(drinkTpl, quantity, totalTimes, 0L, "platform_funded");
    }

    private String drinkCode() {
        return "sku_k6_d_" + f.s;
    }

    private void catalog(String id, String code, long price, String status, Instant activated, Instant updated) {
        jdbc.update("""
                INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, updated_by,
                    created_at, updated_at, activated_at) VALUES (?, ?, ?, 'gift_item', '赠饮', ?, ?, FALSE, 'tester', ?, ?, ?)""",
                id, code, a, price, status, Timestamp.from(activated), Timestamp.from(updated), Timestamp.from(activated));
    }

    /** 提供方 A 的实物赠送权益模板（目录码可空）。 */
    private String giftTemplate(String tag, String code) {
        String id = "et_k6_" + tag + "_" + f.s;
        jdbc.update("""
                INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, merchant_id,
                    entitlement_kind, agreement_price_cent, catalog_item_code, created_at, updated_at)
                VALUES (?, ?, 'gift_item', 1, 0, 'active', ?, 'physical', NULL, ?, now(), now())""", id, "赠送" + tag, a, code);
        return id;
    }

    private void bind(String template, int quantity, int totalTimes, long componentPrice, String bearer) {
        jdbc.update("""
                INSERT INTO ticket_type_entitlements (id, ticket_type_id, entitlement_template_id, quantity, total_times, value_amount_cent, num_people,
                    component_price_cent, cost_bearer, created_at, updated_at) VALUES (?, ?, ?, ?, ?, 0, 1, ?, ?, now(), now())""",
                String.format("tte_k6_%03d_%s", ++seq, f.s), f.type, template, quantity, totalTimes, componentPrice, bearer);
    }

    /** 这张票当时发出的赠送权益 n 份（每份可用 times 次）。 */
    private void pieces(String t, String template, int times, int n) {
        String o = orderOf(t);
        Timestamp at = jdbc.queryForObject("SELECT paid_at FROM ticket_orders WHERE id = ?", Timestamp.class, o);
        for (int i = 0; i < n; i++) {
            insertEntitlement("g_k6_" + (++seq) + "_" + f.s, template, "gift_item", o, t, f.type, a, times, 0L, 1, at);
        }
    }

    /** 五项全同的追溯激励（夹具直插）。 */
    private void incentive(String config, LocalDate from, LocalDate to, String status, Map<String, Long> tickets) {
        String id = "pri_k6_" + (++seq) + "_" + f.s;
        jdbc.update("""
                INSERT INTO pass_retro_incentive_applications (id, config_type, config_id, retro_from, retro_to, project_ids, reason, ticket_count,
                    subsidy_cent, status, submitted_by, decided_by, decided_at)
                VALUES (?, 'pass_gift_cost', ?, ?, ?, ARRAY[?], '合同晚签补扣', ?, ?, ?, 'usr_a', 'usr_b', now())""",
                id, config, from, to, f.project, tickets.size(), tickets.values().stream().mapToLong(Long::longValue).sum(), status);
        tickets.forEach((t, cent) -> jdbc.update("INSERT INTO pass_retro_incentive_tickets (application_id, ticket_instance_id, subsidy_cent)"
                + " VALUES (?, ?, ?)", id, t, cent));
    }

    /** 另一类已执行的追溯申请（只要它在，不要差额）。 */
    private void executedApp(String configType, String configId, LocalDate from, LocalDate to, String feeLabel) {
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status,"
                + " submitted_by, reason_category, fee_label) VALUES (?, ?, ?, ?, ?, '内部结算价追溯', 'executed', 'usr_k6', 'late_contract', ?)",
                "scra_k6_x" + (++seq) + "_" + f.s, configType, configId, from, to, feeLabel);
    }

    // ---------- 请求 ----------

    private ResultActions submit(RequestPostProcessor who, String config, LocalDate from, LocalDate to, String... projects) throws Exception {
        String chosen = projects.length == 0 ? "null" : "[\"" + String.join("\", \"", projects) + "\"]";
        return mockMvc.perform(post(RouteFeeRetroFixture.BASE + "/retro-applications").with(who).contentType(MediaType.APPLICATION_JSON).content("""
                {"idempotency_key": "%s", "config_type": "pass_gift_cost", "config_id": "%s", "retro_from": "%s", "retro_to": %s,
                 "project_ids": %s, "reason_category": "entry_error", "reason": "录错", "evidence_attachment_ids": ["%s"]}"""
                .formatted(f.key(), config, from, to == null ? "null" : "\"" + to + "\"", chosen, f.evidence)));
    }

    private JsonNode submitData(RequestPostProcessor who, String config, LocalDate from, LocalDate to, String... projects) throws Exception {
        return f.read(submit(who, config, from, to, projects).andExpect(status().isOk())).path("data");
    }

    private String submitted(RequestPostProcessor who, String config, LocalDate from, LocalDate to) throws Exception {
        return submitData(who, config, from, to).path("id").asText();
    }

    /** 最高权限本人提交并执行。返回申请编号。 */
    private String executed(String config, LocalDate from, LocalDate to) throws Exception {
        String app = submitted(master(), config, from, to);
        f.execute(master(), app).andExpect(status().isOk());
        assertThat(f.appStatus(app)).isEqualTo("executed");
        return app;
    }

    private ResultActions action(RequestPostProcessor who, String app, String action) throws Exception {
        return mockMvc.perform(post(RouteFeeRetroFixture.BASE + "/retro-applications/" + app + "/" + action).with(who)
                .contentType(MediaType.APPLICATION_JSON).content("{\"idempotency_key\": \"" + f.key() + "\"}"));
    }

    private String review(String app) {
        return jdbc.queryForObject("SELECT review_id FROM settlement_config_retro_applications WHERE id = ?", String.class, app);
    }

    private static List<String> documentIds(JsonNode data) {
        List<String> out = new ArrayList<>();
        data.path("items").forEach(i -> out.add(i.path("document_id").asText()));
        return out;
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

    /** 收付方：桶|对象类|对象|钱类 → 付−收（只留非 0）。 */
    private Map<String, Long> parties(String app) throws Exception {
        Map<String, Long> out = new TreeMap<>();
        f.detail(app).path("parties").forEach(p -> out.merge(p.path("bucket").asText() + "|" + p.path("party_type").asText() + "|"
                + p.path("party_id").asText() + "|" + p.path("money_kind").asText(), p.path("pay_cent").asLong() - p.path("collect_cent").asLong(),
                Long::sum));
        out.values().removeIf(x -> x == 0L);
        return out;
    }

    private static long sum(Map<String, Long> parties, String bucket, String party) {
        return parties.entrySet().stream().filter(e -> e.getKey().startsWith(bucket) && e.getKey().contains("|" + party))
                .mapToLong(Map.Entry::getValue).sum();
    }

    private String ref(String app, String document) {
        return jdbc.queryForObject("SELECT adjustment_ref FROM settlement_config_retro_items WHERE application_id = ? AND document_id = ?"
                + " AND phase = 'executed'", String.class, app, document);
    }

    private long executedImpact(String app, String document) {
        return jdbc.queryForObject("SELECT impact_cent FROM settlement_config_retro_items WHERE application_id = ? AND document_id = ?"
                + " AND phase = 'executed'", Long.class, app, document);
    }

    private Map<String, Long> giftDeltas(String app) {
        Map<String, Long> out = new TreeMap<>();
        jdbc.query("SELECT target_id, SUM(delta_cent) FROM ticket_retro_deltas WHERE application_id = ? AND component = 'gift_cost' GROUP BY target_id",
                rs -> {
                    out.put(rs.getString(1), rs.getLong(2));
                }, app);
        return out;
    }

    // ---------- 月结与过账 ----------

    /** 出某月单；本月起（建档后）的营业日先给综合体与各酒吧标齐最终。返回单号。 */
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

    /** 本单预扣实付表追溯行：申请|规则|预扣|实付 → 赠付差额合计。 */
    private Map<String, Long> retroLedger(String bill) {
        Map<String, Long> out = new TreeMap<>();
        jdbc.query("""
                SELECT retro_application_id, config_id, SUM(accrued_cost_cent), SUM(actual_paid_cent), SUM(variance_cent)
                  FROM pass_gift_cost_variance_ledger WHERE bill_id = ? AND retro_application_id IS NOT NULL
                 GROUP BY retro_application_id, config_id""", rs -> {
            out.put(rs.getString(1) + "|" + rs.getString(2) + "|" + rs.getLong(3) + "|" + rs.getLong(4), rs.getLong(5));
        }, bill);
        return out;
    }

    /** 本单平时那几行：规则 → 预扣合计。 */
    private Map<String, Long> baseLedger(String bill) {
        Map<String, Long> out = new TreeMap<>();
        jdbc.query("SELECT config_id, SUM(accrued_cost_cent) FROM pass_gift_cost_variance_ledger WHERE bill_id = ? AND retro_application_id IS NULL"
                + " GROUP BY config_id", rs -> {
            out.put(rs.getString(1), rs.getLong(2));
        }, bill);
        out.values().removeIf(x -> x == 0L);
        return out;
    }

    private int ledgerRows(String bill) {
        return jdbc.queryForObject("SELECT count(*) FROM pass_gift_cost_variance_ledger WHERE bill_id = ?", Integer.class, bill);
    }

    /** 实付调整行（按写入先后）：预扣|实付|差额|申请|是否冲正。 */
    private List<String> paidRows(String bill) {
        return jdbc.queryForList("SELECT accrued_cost_cent || '|' || actual_paid_cent || '|' || variance_cent || '|' || retro_application_id || '|'"
                + " || (reversal_of IS NOT NULL) FROM pass_gift_cost_variance_ledger WHERE bill_id = ? ORDER BY id", String.class, bill);
    }

    /** 单据列表（listSettlementBills）里本单那一行。 */
    private JsonNode listed(String bill, YearMonth month) throws Exception {
        JsonNode data = f.read(mockMvc.perform(get("/api/v1/settlement/bills").param("projectId", f.project).param("month", month.toString())
                .with(master())).andExpect(status().isOk())).path("data");
        for (JsonNode row : data) {
            if (bill.equals(row.path("id").asText())) {
                return row;
            }
        }
        throw new AssertionError("单据列表里没有 " + bill + "：" + data);
    }

    /** 本单本申请追溯行过账出的应收应付：商户|方向|来源|金额|显示名|会计月|付账路由。 */
    private List<String> arAp(String bill, String app) {
        return jdbc.queryForList("""
                SELECT l.merchant_id || '|' || i.direction || '|' || i.source_type || '|' || i.amount_cent || '|' || i.display_label || '|'
                       || i.accounting_period || '|' || s.route
                  FROM settlement_bill_retro_lines l
                  JOIN ar_ap_items i ON i.id = l.ar_ap_item_id
                  JOIN internal_payable_schedules s ON s.ar_ap_item_id = i.id
                 WHERE l.bill_id = ? AND l.application_id = ? AND l.merchant_id IS NOT NULL AND l.status = 'posted'""", String.class, bill, app);
    }
}
