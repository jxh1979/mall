package com.complex.platform.settlement;

// 文件版本：V0.01

import static com.complex.platform.settlement.RouteFeeRetroFixture.at;
import static com.complex.platform.settlement.RouteFeeRetroFixture.master;
import static com.complex.platform.settlement.RouteFeeRetroFixture.parts;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.fasterxml.jackson.databind.JsonNode;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DH 段第 395 条 E1-RF5 二、E1-RF6（2026-12-02「给追溯开一种激励审批：申请人填理由、列出多少张要贴多少，有平台审批权限的人批了，这份追溯才能提；
 * 贴的钱由娱乐平台公司出」）：追溯激励申请的提交、审批与对上，真实请求、真实授权链。审批人取第 75 条激励审批同一取法（DEC-R3-2026-08-04-13），不得自批
 * （BSM:576 最高权限本人除外）。夹具同 {@link PassPoolRetroGuardJdbcTests} ①：毛额 12000、通路费 72、第一段 A 固定 11900，60→100 万分比要贴 0.20 元。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class RetroIncentiveJdbcTests {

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
    private String order;
    private String ticket;
    private LocalDate yesterday;
    private RequestPostProcessor head;

    @BeforeEach
    void seed() throws Exception {
        f = new RouteFeeRetroFixture(jdbc, mockMvc, events, settled, shares, reviews, transactions, businessDays);
        a = f.merchant("a", "bar");
        v1 = f.route(60, 1, "inactive", f.today.minusDays(400));
        yesterday = f.today.minusDays(1);
        head = f.platform("head", "settlement.config.view", "settlement.config.manage", "settlement.bill.special_approve");
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    /** ⑧ 走通：员工提交 → pending、1 张、0.20 元、逐张一行；另一位有平台审批权限的人批准 → approved；员工再提交追溯 → 200。 */
    @Test
    void submitApproveThenTheRetroPasses() throws Exception {
        String v2 = overflowing();
        JsonNode app = f.read(f.incentive(f.staff, v2, yesterday).andExpect(status().isOk())).path("data");
        assertThat(app.path("status").asText()).isEqualTo("pending");
        assertThat(app.path("ticket_count").asInt()).isEqualTo(1);
        assertThat(app.path("subsidy_cent").asLong()).isEqualTo(20L);
        assertThat(app.path("tickets")).hasSize(1);
        assertThat(app.path("tickets").get(0).path("ticket_instance_id").asText()).isEqualTo(ticket);
        assertThat(app.path("reason").asText()).isEqualTo("合同晚签补扣");

        JsonNode decided = f.read(f.decide(head, app.path("id").asText(), true).andExpect(status().isOk())).path("data");
        assertThat(decided.path("status").asText()).isEqualTo("approved");
        assertThat(decided.path("decided_by").asText()).isEqualTo("usr_rf395_head_" + f.s);

        String retro = f.read(f.submit(f.staff, v2, yesterday).andExpect(status().isOk())).path("data").path("id").asText();
        assertThat(f.detail(retro).path("incentives").get(0).path("subsidy_cent").asLong()).isEqualTo(20L);
    }

    /** ⑨ 同一份才认：批过后把 retro_from 提前一天（票仍在范围内）再提交追溯 → 仍 409。 */
    @Test
    void onlyTheSameRetroMatches() throws Exception {
        String v2 = overflowing();
        String app = f.read(f.incentive(f.staff, v2, yesterday).andExpect(status().isOk())).path("data").path("id").asText();
        f.decide(head, app, true).andExpect(status().isOk());

        f.isolated(() -> f.submit(f.staff, v2, yesterday.minusDays(1))).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_NOT_ALLOWED"));
    }

    /** ⑩ 审批人：本人批 403 SELF_ACTIVATION_FORBIDDEN；只有 manage 的 403 PERMISSION_DENIED；最高权限本人提交直接 approved；商户账号 403 PLATFORM_SCOPE_REQUIRED。 */
    @Test
    void approverRules() throws Exception {
        String v2 = overflowing();
        String own = f.read(f.incentive(head, v2, yesterday).andExpect(status().isOk())).path("data").path("id").asText();
        f.isolated(() -> f.decide(head, own, true)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("SELF_ACTIVATION_FORBIDDEN"));
        RequestPostProcessor manager = f.platform("mgr", "settlement.config.view", "settlement.config.manage");
        f.isolated(() -> f.decide(manager, own, true)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PERMISSION_DENIED"));

        JsonNode byMaster = f.read(f.incentive(master(), v2, yesterday).andExpect(status().isOk())).path("data");
        assertThat(byMaster.path("status").asText()).isEqualTo("approved");
        assertThat(byMaster.path("decided_by").asText()).isEqualTo(SessionIssuer.MASTER_USER_ID);

        String shop = f.merchant("shop", "bar");
        RequestPostProcessor merchant = f.staffs.staff("usr_rf395_shop_" + f.s, "merchant", f.project, shop,
                "settlement.config.manage", "settlement.config.view");
        f.isolated(() -> f.incentive(merchant, v2, yesterday)).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("PLATFORM_SCOPE_REQUIRED"));
    }

    /** ⑪ 不用申请与救不了：调低版本 409 RETRO_INCENTIVE_NOT_NEEDED；池变负的票 409 RETRO_NOT_ALLOWED；都不落行。 */
    @Test
    void notNeededAndNegativeAreRefused() throws Exception {
        f.giftCost(11_910L); // 池 18
        sold(12_000L, 72L, 12_000L);
        String lower = f.route(38, 2, "active", f.today);
        f.isolated(() -> f.incentive(f.staff, lower, yesterday)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_INCENTIVE_NOT_NEEDED"));

        jdbc.update("UPDATE channel_fee_configs SET fee_bps = 100 WHERE id = ?", lower); // 增 48，池变负
        f.isolated(() -> f.incentive(f.staff, lower, yesterday)).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("RETRO_NOT_ALLOWED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pass_retro_incentive_applications WHERE config_id = ?", Integer.class, lower)).isZero();
    }

    /**
     * ⑫ 已批不够：批了 0.20 元后员工提交追溯、财务登记；另一份预估成本追溯先执行（该票 +20，池 11908 仍不超池），批准通路费时后池 11860、要贴 0.40 元
     * → 409 RETRO_NOT_ALLOWED「已批追溯激励 0.20 元，现在要贴 0.40 元」、申请仍待审。
     */
    @Test
    void approvedButTooSmallAfterAnotherRetro() throws Exception {
        String v2 = overflowing();
        String app = f.read(f.incentive(f.staff, v2, yesterday).andExpect(status().isOk())).path("data").path("id").asText();
        f.decide(head, app, true).andExpect(status().isOk());
        String retro = f.read(f.submit(f.staff, v2, yesterday).andExpect(status().isOk())).path("data").path("id").asText();
        f.register(retro, 0L, 48L).andExpect(status().isOk());
        f.executedDelta("gift_cost", "pool_snapshot", ticket, order, 20L);
        String review = jdbc.queryForObject("SELECT review_id FROM settlement_config_retro_applications WHERE id = ?", String.class, retro);

        assertThatThrownBy(() -> f.approve(review)).isInstanceOfSatisfying(ApiException.class, error -> {
            assertThat(error.code()).isEqualTo("RETRO_NOT_ALLOWED");
            assertThat(error.getMessage()).contains("已批追溯激励 0.20 元，现在要贴 0.40 元");
        });
        assertThat(f.appStatus(retro)).isEqualTo("pending_review");
        assertThat(f.routeDeltas(retro)).isZero();
    }

    // ---------- 夹具 ----------

    /** ①的票与 100 万分比的第 2 版。返回第 2 版编号。 */
    private String overflowing() {
        sold(12_000L, 72L, 11_900L);
        return f.route(100, 2, "active", f.today);
    }

    private void sold(long gross, long fee, long firstSegment) {
        f.scheme(a, firstSegment);
        order = f.order(at(yesterday, 14), gross, fee, v1);
        ticket = f.ticket(order, 1, 1, parts(a, gross));
        f.issue(order);
    }
}
