package com.complex.platform.settlement;

// 文件版本：V0.01

import static com.complex.platform.settlement.RouteFeeRetroFixture.at;
import static com.complex.platform.settlement.RouteFeeRetroFixture.parts;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.governance.review.SupervisorReviewService;
import java.time.LocalDate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DH 段第 395 条 E1-RF5 一、E1-R20：通票池类追溯共用的池闸，用通路费追溯真实请求测。逐张逐份判（追-79「试算会超池就不让提，先走短期激励审批」）；
 * 池变负一律不许（追-136；2026-12-02「报错并列出哪几张票会变负」）；凭第 75 条激励卖的票同样要批（2026-12-02 E1-Q4 类比 ENUM:52「超池的判定与审批一律在
 * 事前完成」）；到期的份不看；批准时在全局执行锁之后再判。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class PassPoolRetroGuardJdbcTests {

    static final String OVER = "通路费追溯通票（通路费追溯综合体）：1 张追溯后第一段固定额超过可分配池，共要贴 ";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ApplicationEventPublisher events;
    @Autowired private SettlementSettledConsumer settled;
    @Autowired private RouteFeeShares shares;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private BusinessDayResolver businessDays;

    private RouteFeeRetroFixture f;
    private String a;
    private String v1;
    private String scheme;
    private String order;
    private LocalDate yesterday;

    @BeforeEach
    void seed() throws Exception {
        f = new RouteFeeRetroFixture(jdbc, mockMvc, events, settled, shares, reviews, transactions, businessDays);
        a = f.merchant("a", "bar");
        v1 = f.route(60, 1, "inactive", f.today.minusDays(400));
        yesterday = f.today.minusDays(1);
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    /** ①（追-79）全酒吧通票毛额 12000、通路费 72，第一段 A 固定 11900；60→100 万分比（增 48，后池 11880）→ 要贴 0.20 元，提交 409、不落申请。 */
    @Test
    void overflowBlocksSubmitWithoutIncentive() throws Exception {
        sold(12_000L, 72L, 11_900L, 1);
        String v2 = f.route(100, 2, "active", f.today);

        f.isolated(() -> f.submit(f.staff, v2, yesterday)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_NOT_ALLOWED"))
                .andExpect(jsonPath("$.message").value(containsString(OVER + "0.20 元，须先提追溯激励申请、经平台审批")));
        assertThat(f.applications(v2)).isZero();
    }

    /** ②（2026-12-02 E1-Q4）方案版本有已批第 75 条激励照拦；有五项全同、该票批足 0.20 元的已批追溯激励才放行。 */
    @Test
    void schemeIncentiveDoesNotCountOnlyMatchingRetroIncentive() throws Exception {
        String ticket = sold(12_000L, 72L, 11_900L, 1);
        jdbc.update("""
                INSERT INTO pass_incentive_applications (id, scheme_version_id, project_id, kind, status, reason, term_value, term_unit,
                    trial_result, max_excess_cent, submitted_by, decided_by, decided_at, valid_from, valid_until)
                SELECT ?, v.id, v.project_id, 'initial', 'approved', '开业季保底', 2, 'month', '[]'::jsonb, 100000, 'tester_a', 'tester_b',
                       now(), v.effective_at, now() + interval '400 days'
                  FROM ticket_distribution_scheme_versions v WHERE v.id = ?""", "pia_" + scheme, scheme);
        String v2 = f.route(100, 2, "active", f.today);

        f.isolated(() -> f.submit(f.staff, v2, yesterday)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString(OVER + "0.20 元")));
        approvedIncentive(v2, yesterday, yesterday, ticket, 20L);
        f.submit(f.staff, v2, yesterday).andExpect(status().isOk());
    }

    /** ③ 调低（60→38，池变大）不拦，即使第一段 12000 本来就大于池。 */
    @Test
    void loweringTheFeeIsNeverBlocked() throws Exception {
        sold(12_000L, 72L, 12_000L, 1);
        String v2 = f.route(38, 2, "active", f.today);

        f.submit(f.staff, v2, yesterday).andExpect(status().isOk());
    }

    /** ④ 逐份：两次入场、两份池 5964、5964（share 先给 0 号份），第一段每份 5964；61 万分比（73）→ 0 号份池 5963，要贴 0.01 元。 */
    @Test
    void judgedPerUnit() throws Exception {
        sold(12_000L, 72L, 5_964L, 2);
        String v2 = f.route(61, 2, "active", f.today);

        f.isolated(() -> f.submit(f.staff, v2, yesterday)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value(containsString(OVER + "0.01 元")));
    }

    /** ⑤（追-136）池变负：毛额 5000、预估成本 4950、通路费 30（池 20），增 30 → 列票号、差 0.10 元；有已批追溯激励照拦。 */
    @Test
    void negativePoolIsNeverAllowedAndListsTicketNumbers() throws Exception {
        f.giftCost(4_950L);
        String ticket = sold(5_000L, 30L, 0L, 1);
        String v2 = f.route(120, 2, "active", f.today);
        approvedIncentive(v2, yesterday, yesterday, ticket, 10_000L);

        f.isolated(() -> f.submit(f.staff, v2, yesterday)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_NOT_ALLOWED"))
                .andExpect(jsonPath("$.message").value(containsString("通路费追溯通票（通路费追溯综合体）：NO" + ticket
                        + " 共 1 张追溯后每份可分配池不够扣，差 0.10 元，不许追溯")));
        assertThat(f.applications(v2)).isZero();
    }

    /** ⑥ 到期的份不付第一段、不看：①的票按 opened=0 落了到期拆法 → 不拦。 */
    @Test
    void expiredUnitsAreNotJudged() throws Exception {
        String ticket = sold(12_000L, 72L, 11_900L, 1);
        jdbc.update("INSERT INTO ticket_pooled_expiry_shares (fact_id, ticket_instance_id, slot_index, opened, seq, weight_cent)"
                + " VALUES (?, ?, 1, 0, 0, 12000)", "st_ue_rf395_" + f.s, ticket);
        String v2 = f.route(100, 2, "active", f.today);

        f.submit(f.staff, v2, yesterday).andExpect(status().isOk());
    }

    /** ⑥ 已退票（快照 void）不看。 */
    @Test
    void voidSnapshotsAreNotJudged() throws Exception {
        String ticket = sold(12_000L, 72L, 11_900L, 1);
        jdbc.update("UPDATE pass_pool_snapshots SET status = 'void' WHERE ticket_instance_id = ?", ticket);
        String v2 = f.route(100, 2, "active", f.today);

        f.submit(f.staff, v2, yesterday).andExpect(status().isOk());
    }

    /**
     * ⑦ 批准时在全局执行锁之后再判：第一段 11832，提交时后池 11880 够、收下；另一份预估成本追溯先执行（该票 +60，池 11868 仍够），
     * 批准时后池 11820 不够 → 409 RETRO_NOT_ALLOWED、申请仍待审、没有通路费差额行。
     */
    @Test
    void approvalRejudgesAfterAnotherRetro() throws Exception {
        String ticket = sold(12_000L, 72L, 11_832L, 1);
        String v2 = f.route(100, 2, "active", f.today);
        String app = f.read(f.submit(f.staff, v2, yesterday).andExpect(status().isOk())).path("data").path("id").asText();
        f.register(app, 0L, 48L).andExpect(status().isOk());
        f.executedDelta("gift_cost", "pool_snapshot", ticket, order, 60L);
        String review = jdbc.queryForObject("SELECT review_id FROM settlement_config_retro_applications WHERE id = ?", String.class, app);

        assertThatThrownBy(() -> f.approve(review)).isInstanceOfSatisfying(ApiException.class, error -> {
            assertThat(error.code()).isEqualTo("RETRO_NOT_ALLOWED");
            assertThat(error.getMessage()).contains(OVER + "0.12 元");
        });
        assertThat(f.appStatus(app)).isEqualTo("pending_review");
        assertThat(f.routeDeltas(app)).isZero();
    }

    // ---------- 夹具 ----------

    /** 昨天 14:00 微信付清的全酒吧通票（1 人、times 次），A 第一段固定 firstSegment（0＝出厂方案、无第一段），出票。返回票号。 */
    private String sold(long gross, long fee, long firstSegment, int times) {
        if (firstSegment > 0L) {
            scheme = f.scheme(a, firstSegment);
        }
        order = f.order(at(f.today.minusDays(1), 14), gross, fee, v1);
        String ticket = f.ticket(order, 1, times, parts(a, gross));
        f.issue(order);
        return ticket;
    }

    /** 五项全同的已批追溯激励（夹具直插）。 */
    private void approvedIncentive(String configId, LocalDate from, LocalDate to, String ticket, long subsidy) {
        String id = "pri_rf395_" + configId + "_" + subsidy;
        jdbc.update("""
                INSERT INTO pass_retro_incentive_applications (id, config_type, config_id, retro_from, retro_to, project_ids, reason, ticket_count,
                    subsidy_cent, status, submitted_by, decided_by, decided_at)
                VALUES (?, 'channel_fee', ?, ?, ?, ARRAY[?], '合同晚签补扣', 1, ?, 'approved', 'usr_a', 'usr_b', now())""",
                id, configId, from, to, f.project, subsidy);
        jdbc.update("INSERT INTO pass_retro_incentive_tickets (application_id, ticket_instance_id, subsidy_cent) VALUES (?, ?, ?)", id, ticket, subsidy);
    }
}
