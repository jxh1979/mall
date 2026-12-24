package com.complex.platform.settlement;

// 文件版本：V0.07

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.catchThrowable;

import com.complex.platform.common.LocalZone;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.TestSecurityActors;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.DayOfWeek;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.YearMonth;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/**
 * FS-021-R3/R4：三个付账日配置与钱路指派规则（BSM L1673、L1683；DEC-R4-35/36/38、DEC-R8-56/57/58），
 * 结算账单出账可见、异议期（BSM L1597）与财务指定付账日推算（替换「今天+30 天」）。
 * 用例在测试事务内种规则与 2041 年起的逐日日历（周一至周五为工作日与银行工作日），结束回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
@Transactional
class InternalPayDayJdbcIntegrationTests {

    private static final LocalDate JULY_2041 = LocalDate.of(2041, 7, 1);
    private static final Instant POSTED = Instant.parse("2041-07-31T12:00:00Z");

    @Autowired private InternalPayDayService payDays;
    @Autowired private SettlementPostingService postingService;
    @Autowired private SettlementConfigScheduledActivationService activation;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private com.complex.platform.access.AccessRepository access;
    @Autowired private org.springframework.test.web.servlet.MockMvc mockMvc;

    private String project;
    private String financeA;
    private String financeB;

    @BeforeEach
    void setUp() {
        TestSecurityActors.asPlatformAdmin();
        project = "ipd_p_" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','付账日项目','active',now(),now())",
                project);
        weekdayCalendar(LocalDate.of(2041, 1, 1), LocalDate.of(2042, 3, 31));
        InternalPayDayFixtures.seed(jdbc);
        // 配置提交与审批：平台财务两人（无商户归属），持结算配置权限；三个付账日与通票分账钱路全国通用，角色勾「可以查看全部项目」（1135-R3）。
        String role = "ipd_role_" + UUID.randomUUID().toString().substring(0, 8);
        access.createRole(new com.complex.platform.access.RoleRecord(role, "平台财务", null, "project", "active", Instant.now(),
                java.util.List.of("settlement.config.view", "settlement.config.manage"), null, true, java.util.List.of()));
        financeA = financeUser(role);
        financeB = financeUser(role);
    }

    private String financeUser(String role) {
        String id = "ipd_u_" + UUID.randomUUID();
        access.createUser(new com.complex.platform.access.AccessUser(id, id, "staff", project, null, "active", Instant.now()));
        access.assignUserRole(id, role);
        return id;
    }

    private void act(String id) {
        org.springframework.security.core.context.SecurityContextHolder.getContext().setAuthentication(
                new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(
                        new com.complex.platform.access.AccessActor(id, id, "staff", project, null, "active"), "test",
                        java.util.List.of()));
    }

    @AfterEach
    void clear() {
        TestSecurityActors.clear();
    }

    // ─── R4 推算 ───────────────────────────────────────────────

    /** 财务指定第 3 个付账日（25 日）：异议 8 日届满，不提前改到 15 日；25 日是周日，顺延至下一个银行工作日 26 日。 */
    @Test
    void financeChosenTwentyFifthIsNotMovedToFifteenth() {
        routeRule("ticket_distribution", 1, 3);
        objectionDays(5);

        var s = payDays.schedule("ticket_distribution", project, JULY_2041, POSTED);

        assertThat(s.objectionDeadline()).isEqualTo(LocalDate.of(2041, 8, 8));
        assertThat(s.designatedPayDay()).isEqualTo(LocalDate.of(2041, 8, 25));
        assertThat(s.dueDate()).isEqualTo(LocalDate.of(2041, 8, 26));
    }

    /** 指定 5 日早于异议届满（8 日）→ 顺延至本账期下一个满足顺序的付账日 15 日。 */
    @Test
    void designatedFifthBeforeObjectionExpiryRollsToNextSatisfyingDay() {
        routeRule("ticket_distribution", 1, 1);
        objectionDays(5);

        var s = payDays.schedule("ticket_distribution", project, JULY_2041, POSTED);

        assertThat(s.designatedPayDay()).isEqualTo(LocalDate.of(2041, 8, 5));
        assertThat(s.dueDate()).isEqualTo(LocalDate.of(2041, 8, 15));
    }

    /** 异议 20 个工作日届满于 29 日，本账期三个付账日均不满足 → 下一账期第一个满足顺序的付账日 9 月 5 日。 */
    @Test
    void noDayInPeriodSatisfiedRollsToNextPeriodFirstSatisfying() {
        routeRule("ticket_distribution", 1, 2);
        objectionDays(20);

        var s = payDays.schedule("ticket_distribution", project, JULY_2041, POSTED);

        assertThat(s.objectionDeadline()).isEqualTo(LocalDate.of(2041, 8, 29));
        assertThat(s.dueDate()).isEqualTo(LocalDate.of(2041, 9, 5));
    }

    /** 规则生效日不可回溯、过账总在账期结束之后：按过账时刻取当时已生效的钱路规则，账期首日之后才生效的规则照样适用。 */
    @Test
    void routeRuleEffectiveAfterPeriodStartAppliesAtPosting() {
        jdbc.update("""
                INSERT INTO internal_pay_day_rules (id, kind, route, statement_day, pay_slot, effective_from, status, reason,
                    submitted_by, decided_by, decided_at)
                VALUES (?, 'route', 'ticket_distribution', 1, 3, DATE '2041-07-20', 'approved', '上线当月审批', 'fin_a', 'fin_b', now())
                """, "ipdr_t_" + UUID.randomUUID().toString().substring(0, 12));
        objectionDays(5);

        var s = payDays.schedule("ticket_distribution", project, JULY_2041, POSTED);

        assertThat(s.designatedPayDay()).as("取过账时已生效的规则（第 3 个付账日）").isEqualTo(LocalDate.of(2041, 8, 25));
        Instant early = LocalDate.of(2041, 7, 20).atTime(2, 0).atZone(LocalZone.ID).toInstant();
        Instant open = LocalDate.of(2041, 7, 20).atTime(14, 0).atZone(LocalZone.ID).toInstant();
        assertThat(payDays.schedule("ticket_distribution", project, JULY_2041, early).designatedPayDay())
                .isEqualTo(payDays.schedule("ticket_distribution", project, JULY_2041, early.minusSeconds(6 * 3600)).designatedPayDay());
        assertThat(payDays.schedule("ticket_distribution", project, JULY_2041, open).designatedPayDay())
                .isEqualTo(LocalDate.of(2041, 8, 25));
    }

    /** 商户专区整日不可用的自然日不计入异议期；部分时段不可用不顺延。 */
    @Test
    void wholeDayPortalOutageExtendsObjectionButPartialDoesNot() {
        routeRule("ticket_distribution", 1, 3);
        objectionDays(5);
        outage(LocalDateTime.of(2041, 8, 5, 0, 0), LocalDateTime.of(2041, 8, 6, 0, 0));   // 8 月 5 日全天
        outage(LocalDateTime.of(2041, 8, 6, 9, 0), LocalDateTime.of(2041, 8, 6, 11, 0));  // 8 月 6 日两小时

        var s = payDays.schedule("ticket_distribution", project, JULY_2041, POSTED);

        assertThat(s.objectionDeadline()).isEqualTo(LocalDate.of(2041, 8, 9));
    }

    /** 过账时该钱路没有已生效的已批规则 → 拒绝过账、账单保持已确认、不挂往来，不填默认日期。 */
    @Test
    void postingWithoutRouteRuleKeepsBillConfirmed() {
        jdbc.update("UPDATE internal_pay_day_rules SET status='rejected' WHERE kind='route' AND route='ticket_distribution'");
        String bill = "sb_ipd_" + System.nanoTime();
        jdbc.update("""
                INSERT INTO settlement_bills (id, project_id, period_start, period_end, ticket_revenue_cent, available_pool_cent,
                    distributed_cent, distribution_method, status)
                VALUES (?, ?, DATE '1999-05-01', DATE '1999-05-31', 5000, 5000, 5000, 'by_rank_tier', 'confirmed')
                """, bill, project);
        String item = "si_ipd_" + System.nanoTime();
        jdbc.update("""
                INSERT INTO settlement_items (id, bill_id, merchant_id, distribution_method, calculated_amount_cent,
                    final_amount_cent, status) VALUES (?, ?, 'ipd_bar', 'by_rank_tier', 5000, 5000, 'draft')
                """, item, bill);

        Throwable error = catchThrowable(() -> postingService.postBill(bill));

        assertThat(error).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo("PAY_DAY_NOT_CONFIGURED"));
        assertThat(jdbc.queryForObject("SELECT status FROM settlement_bills WHERE id=?", String.class, bill)).isEqualTo("confirmed");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE source_id=?", Integer.class, item)).isZero();
    }

    /** 过账固化：应付到期日＝推算出的有效付账日，可查看时刻、异议截止与指定付账日逐笔可查；规则取过账时刻（今天）已生效的版本。 */
    @Test
    void postedPayableCarriesScheduleInsteadOfThirtyDays() {
        jdbc.update("""
                INSERT INTO internal_pay_day_rules (id, kind, route, statement_day, pay_slot, effective_from, status, reason,
                    submitted_by, decided_by, decided_at)
                VALUES (?, 'route', 'ticket_distribution', 1, 3, DATE '2001-01-01', 'approved', '测试', 'fin_a', 'fin_b', now())
                """, "ipdr_t_" + UUID.randomUUID().toString().substring(0, 12));
        objectionDays(5);
        String bill = "sb_ipd_" + System.nanoTime();
        jdbc.update("""
                INSERT INTO settlement_bills (id, project_id, period_start, period_end, ticket_revenue_cent, available_pool_cent,
                    distributed_cent, distribution_method, status)
                VALUES (?, ?, DATE '2041-07-01', DATE '2041-07-31', 5000, 5000, 5000, 'by_rank_tier', 'confirmed')
                """, bill, project);
        String item = "si_ipd_" + System.nanoTime();
        jdbc.update("""
                INSERT INTO settlement_items (id, bill_id, merchant_id, distribution_method, calculated_amount_cent,
                    final_amount_cent, status) VALUES (?, ?, 'ipd_bar', 'by_rank_tier', 5000, 5000, 'draft')
                """, item, bill);

        postingService.postBill(bill);

        var row = jdbc.queryForMap("""
                SELECT a.due_date, s.objection_deadline, s.designated_pay_day FROM ar_ap_items a
                  JOIN internal_payable_schedules s ON s.ar_ap_item_id = a.id WHERE a.source_id = ?
                """, item);
        assertThat(((Date) row.get("due_date")).toLocalDate()).isEqualTo(LocalDate.of(2041, 8, 26));
        assertThat(((Date) row.get("objection_deadline")).toLocalDate()).isEqualTo(LocalDate.of(2041, 8, 8));
        assertThat(((Date) row.get("designated_pay_day")).toLocalDate()).isEqualTo(LocalDate.of(2041, 8, 25));
    }

    @Test
    void zeroObjectionDaysStillRequiresPaymentAfterActualVisibilityAndBankDay() {
        routeRule("ticket_distribution", 5, 1);
        objectionDays(0);
        var normal = payDays.schedule("ticket_distribution", project, JULY_2041, POSTED);
        assertThat(normal.objectionDeadline()).isEqualTo(LocalDate.of(2041, 8, 5));
        assertThat(normal.dueDate()).isEqualTo(LocalDate.of(2041, 8, 15));
        var late = payDays.schedule("ticket_distribution", project, JULY_2041, Instant.parse("2041-08-15T01:00:00Z"));
        assertThat(late.objectionDeadline()).isEqualTo(LocalDate.of(2041, 8, 15));
        assertThat(late.dueDate()).isEqualTo(LocalDate.of(2041, 8, 26));
    }

    @Test
    void evenZeroObjectionCannotApproveAStatementOnTheLastAvailablePayDay() {
        jdbc.update("UPDATE settlement_objection_period_policy SET working_days=0, min_days=0, max_days=0");
        act(financeA);
        assertThatThrownBy(() -> payDays.submit(routeRequest("ticket_distribution", 25, 1, LocalDate.of(2041, 1, 1))))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("PAY_DAY_ORDER_UNSATISFIABLE"));
    }

    @Test
    void passSettlementSharesStatementDateAndPreservesIndividualPaySlots() {
        routeRule("ticket_distribution", 3, 1);
        routeRule("ticket_distribution_recovery", 8, 2);
        routeRule("pass_drink_settlement", 17, 3);
        var tickets = payDays.schedule("ticket_distribution", project, JULY_2041, POSTED);
        var recovery = payDays.schedule("ticket_distribution_recovery", project, JULY_2041, POSTED);
        var drinks = payDays.schedule("pass_drink_settlement", project, JULY_2041, POSTED);
        assertThat(tickets.visibleAt()).isEqualTo(LocalDate.of(2041, 8, 3).atStartOfDay(com.complex.platform.common.LocalZone.ID).toInstant());
        assertThat(drinks.visibleAt()).isEqualTo(tickets.visibleAt()).isEqualTo(recovery.visibleAt());
        assertThat(drinks.objectionDeadline()).isEqualTo(tickets.objectionDeadline()).isEqualTo(recovery.objectionDeadline());
        assertThat(tickets.designatedPayDay().getDayOfMonth()).isEqualTo(5);
        assertThat(recovery.designatedPayDay().getDayOfMonth()).isEqualTo(15);
        assertThat(drinks.designatedPayDay().getDayOfMonth()).isEqualTo(25);
    }

    @Test
    void drinkPaySlotIsApprovedSeparatelyWithoutTakingASeparateStatementDay() {
        act(financeA);
        var draft = payDays.submit(new InternalPayDayService.RuleRequest(key(), "route", "pass_drink_settlement",
                null, null, null, null, 3, LocalDate.of(2041, 1, 1), "赠饮选第三个付账日", null, null, null));
        assertThat(draft.statementDay()).isEqualTo(1);
        act(financeB);
        payDays.decide(draft.id(), new InternalPayDayService.DecisionRequest(key(), "approve"));
        var before = payDays.schedule("pass_drink_settlement", project, JULY_2041, POSTED);
        act(financeA);
        var next = payDays.submit(routeRequest("ticket_distribution", 3, 1, LocalDate.of(2041, 6, 1)));
        act(financeB);
        payDays.decide(next.id(), new InternalPayDayService.DecisionRequest(key(), "approve"));
        var after = payDays.schedule("pass_drink_settlement", project, JULY_2041, POSTED);
        assertThat(after.visibleAt()).isEqualTo(payDays.schedule("ticket_distribution", project, JULY_2041, POSTED).visibleAt())
                .isAfter(before.visibleAt());
        assertThat(after.designatedPayDay()).isEqualTo(before.designatedPayDay());
    }

    @Test
    void conflictingDrinkStatementDayCannotBeSubmitted() {
        act(financeA);
        assertThatThrownBy(() -> payDays.submit(routeRequest("pass_drink_settlement", 2, 1, LocalDate.of(2041, 1, 1))))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("PAY_DAY_CONFIG_INVALID"));
    }

    @Test
    void firstPostingFreezesTheShopsStatementWithoutChangingOtherShops() {
        routeRule("ticket_distribution", 3, 1);
        String bar = "ipd_shop_" + System.nanoTime();
        String item = "ipd_old_" + System.nanoTime();
        Instant visible = LocalDate.of(2041, 8, 1).atStartOfDay(com.complex.platform.common.LocalZone.ID).toInstant();
        jdbc.update("""
                INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,paid_amount_cent,
                                        unpaid_amount_cent,currency,due_date,accounting_period,status,created_at,updated_at,project_id)
                VALUES(?,?,'payable',?,'pass_drink_settlement',?,3000,0,3000,'CNY','2041-08-15','2041-07','pending_payment',now(),now(),?)
                """, item, item, bar, item, project);
        jdbc.update("""
                INSERT INTO internal_payable_schedules(ar_ap_item_id,route,project_id,counterparty_id,billing_period_start,
                    visible_at,objection_deadline,designated_pay_day,scheduled_due_date,pay_days_rule_id,route_rule_id,objection_working_days)
                VALUES(?,'pass_drink_settlement',?,?,'2041-07-01',?,'2041-08-15','2041-08-05','2041-08-15',
                      'ipdr_initial_pay_days','ipdr_fixture_pass_drink_settlement',10)
                """, item, project, bar, java.sql.Timestamp.from(visible));
        assertThat(payDays.schedule("ticket_distribution", project, JULY_2041, POSTED, bar).visibleAt()).isEqualTo(visible);
        assertThat(payDays.schedule("ticket_distribution", project, JULY_2041, POSTED, bar + "_other").visibleAt()).isAfter(visible);
        assertThat(payDays.schedule("ticket_distribution", project, JULY_2041, visible.plusSeconds(100), bar).visibleAt())
                .isEqualTo(visible.plusSeconds(100));
        assertThat(jdbc.queryForObject("SELECT visible_at FROM internal_payable_schedules WHERE ar_ap_item_id=?",
                java.sql.Timestamp.class, item).toInstant()).isEqualTo(visible);
    }

    @Test
    void approvalRechecksSharedStatementDateAfterDistributionChanged() {
        act(financeA);
        LocalDate from = LocalDate.of(2041, 1, 1);
        var recovery = payDays.submit(routeRequest("ticket_distribution_recovery", 1, 2, from));
        var tickets = payDays.submit(routeRequest("ticket_distribution", 3, 1, from));
        act(financeB);
        payDays.decide(tickets.id(), new InternalPayDayService.DecisionRequest(key(), "approve"));
        assertThatThrownBy(() -> payDays.decide(recovery.id(), new InternalPayDayService.DecisionRequest(key(), "approve")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("PAY_DAY_CONFIG_INVALID"));
    }

    // ─── R3 配置 ───────────────────────────────────────────────

    /** 判-8：新规则可随时调整，审批分人，已固化的单据不自动跟着变化。 */
    @Test
    void routeRuleCanChangeWithinOneYearOnlyAfterSeparateApproval() {
        act(financeA);
        var first = payDays.submit(routeRequest("ticket_distribution", 1, 2, LocalDate.of(2041, 1, 1)));
        act(financeB);
        payDays.decide(first.id(), new InternalPayDayService.DecisionRequest(key(), "approve"));
        var original = payDays.schedule("ticket_distribution", project, JULY_2041, POSTED);
        act(financeA);
        var early = payDays.submit(routeRequest("ticket_distribution", 1, 3, LocalDate.of(2041, 6, 1)));
        assertThat(early.status()).isEqualTo("pending");
        assertThat(payDays.schedule("ticket_distribution", project, JULY_2041, POSTED).routeRuleId()).isEqualTo(first.id());
        assertThatThrownBy(() -> payDays.decide(early.id(), new InternalPayDayService.DecisionRequest(key(), "approve")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("SELF_APPROVAL_FORBIDDEN"));
        act(financeB);
        payDays.decide(early.id(), new InternalPayDayService.DecisionRequest(key(), "approve"));
        assertThat(payDays.schedule("ticket_distribution", project, JULY_2041, POSTED).routeRuleId()).isEqualTo(early.id());
        assertThat(original.routeRuleId()).isEqualTo(first.id());
        act(financeA);
        assertThat(payDays.submit(routeRequest("ticket_distribution", 1, 3, LocalDate.of(2042, 1, 1))).status()).isEqualTo("pending");
    }

    /** 三个付账日一个都不能满足「出账 → 异议期届满 → 付账日」顺序的配置拒绝保存。 */
    @Test
    void configWhereNoPayDaySatisfiesOrderIsRejected() {
        act(financeA);
        Throwable error = catchThrowable(() -> payDays.submit(payDaysRequest(1, 2, 3)));

        assertThat(error).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo("PAY_DAY_ORDER_UNSATISFIABLE"));
    }

    /** 只有一个付账日能满足顺序即可保存，不因单个日期不满足就整组拒绝。 */
    @Test
    void configWhereOnlyOneDaySatisfiesIsAccepted() {
        act(financeA);
        assertThat(payDays.submit(payDaysRequest(5, 6, 28)).status()).isEqualTo("pending");
    }

    @Test
    void submitterCannotApproveOwnRule() {
        act(financeA);
        var pending = payDays.submit(routeRequest("ticket_distribution", 1, 2, LocalDate.of(2041, 1, 1)));

        Throwable error = catchThrowable(() -> payDays.decide(pending.id(), new InternalPayDayService.DecisionRequest(key(), "approve")));

        assertThat(error).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo("SELF_APPROVAL_FORBIDDEN"));
    }

    /** 第十八批 CB 段第 398 条 398-R1：异议期改动只落本项目草案（须带生效起始日期），返回仍是现行异议期，草案行记新值。 */
    @Test
    void objectionPolicyRequiresBoundsAroundValue() {
        act(financeA);
        String from = LocalDate.now(LocalZone.ID).plusDays(1).toString();
        assertThatThrownBy(() -> payDays.saveObjectionPolicy(new InternalPayDayService.ObjectionPolicyRequest(
                key(), project, 12, null, null, "按项目配置异议期", from)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("VALIDATION_FAILED"));
        int current = payDays.objectionPolicy(project).workingDays();
        assertThat(payDays.saveObjectionPolicy(new InternalPayDayService.ObjectionPolicyRequest(
                key(), project, 12, 8, 15, "按项目配置异议期", from)).workingDays()).isEqualTo(current);
        assertThat(jdbc.queryForObject("SELECT working_days FROM settlement_objection_period_policy WHERE project_id = ?"
                + " AND is_draft = TRUE AND status = 'active'", Integer.class, project)).isEqualTo(12);
    }

    /** 按前端真实请求形状（adminClient.mapKeys 蛇形键）经网关提交钱路规则。 */
    @Test
    void submitRouteRuleWithFrontendSnakeCaseBody() throws Exception {
        var actor = new com.complex.platform.access.AccessActor(financeA, financeA, "staff", project, null, "active");
        mockMvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/api/v1/settlement/internal-pay-days/rules")
                        .with(request -> {
                            request.addHeader("X-Terminal-Type", "web");
                            return org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication(
                                    new org.springframework.security.authentication.UsernamePasswordAuthenticationToken(actor, null,
                                            java.util.List.of(new org.springframework.security.core.authority.SimpleGrantedAuthority("ROLE_P0_STAFF"))))
                                    .postProcessRequest(request);
                        })
                        .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                        .content("""
                                {"idempotency_key":"%s","kind":"route","route":"ticket_distribution","statement_day":1,"pay_slot":2,
                                 "effective_from":"2041-01-01","reason":"按工作负荷统一制定"}
                                """.formatted(key())))
                .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.status().isOk());

        assertThat(jdbc.queryForObject("""
                SELECT pay_slot FROM internal_pay_day_rules
                 WHERE route='ticket_distribution' AND effective_from=DATE '2041-01-01' AND status='pending' AND submitted_by=?
                """, Integer.class, financeA)).isEqualTo(2);
    }

    // ─── 第 845 条 ───────────────────────────────────────

    /** 第 845 条：改三个付账日，项目自己的出账日只配本项目的异议期上限。甲项目 15 日出账、上限 5 个工作日，推算 22 日届满。 */
    @Test
    void changingPayDaysChecksAProjectStatementAgainstItsOwnObjectionCap() {
        onlyFactoryRulesAndSixteenthSeventeenthOff();
        projectStatement(project, 15, 5);
        act(financeA);

        assertThatCode(() -> payDays.submit(payDaysRequest(5, 16, 26))).as("26 日晚于 22 日").doesNotThrowAnyException();
        assertThatThrownBy(() -> payDays.submit(payDaysRequest(5, 10, 20)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("PAY_DAY_ORDER_UNSATISFIABLE"));
    }

    /** 第 845 条：存异议期只核全公司出账日和本项目自己的出账日，不拿别的项目的出账日来挡。 */
    @Test
    void savingAnObjectionPeriodIgnoresOtherProjectsStatementDays() {
        onlyFactoryRulesAndSixteenthSeventeenthOff();
        projectStatement("other_" + project, 15, 5);
        act(financeA);
        assertThatCode(() -> payDays.saveObjectionPolicy(objection(10))).as("别的项目 15 日出账").doesNotThrowAnyException();

        projectStatement(project, 15, 5);
        assertThatThrownBy(() -> payDays.saveObjectionPolicy(objection(10)))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("PAY_DAY_ORDER_UNSATISFIABLE"));
    }

    private void onlyFactoryRulesAndSixteenthSeventeenthOff() {
        jdbc.update("UPDATE internal_pay_day_rules SET status='rejected' WHERE id<>'ipdr_initial_pay_days' AND id NOT LIKE 'ipdr_fixture_%'");
        jdbc.update("DELETE FROM settlement_objection_period_policy WHERE project_id<>'__global__'");
        LocalDate today = LocalDate.now(LocalZone.ID);
        jdbc.update("UPDATE ticket_points_calendar_days SET working_day=EXTRACT(DAY FROM calendar_date) NOT IN (16,17) WHERE calendar_date BETWEEN ? AND ?",
                today.minusDays(10), today.plusDays(150));
    }

    private void projectStatement(String target, int day, int cap) {
        jdbc.update("""
                INSERT INTO internal_pay_day_rules (id, kind, route, project_id, statement_day, min_statement_day, max_statement_day, pay_slot,
                    effective_from, status, reason, submitted_by, decided_by, decided_at)
                VALUES (?, 'route', 'merchant_fee', ?, ?, 1, 28, 3, DATE '2001-01-01', 'approved', '项目出账日', 'fin_a', 'fin_b', now())
                """, "ipdr_t_" + UUID.randomUUID().toString().substring(0, 12), target, day);
        jdbc.update("INSERT INTO settlement_objection_period_policy(project_id,working_days,min_days,max_days) VALUES(?,3,0,?)", target, cap);
    }

    private InternalPayDayService.ObjectionPolicyRequest objection(int cap) {
        return new InternalPayDayService.ObjectionPolicyRequest(key(), project, cap, 1, cap, "调整异议期",
                LocalDate.now(LocalZone.ID).plusDays(1).toString());
    }

    // ─── 第 1102 条：发薪日 ───────────────────────────────────────

    /** 1102-R1（BSM:1071、BSM:576）：一人提交、另一人批准后当天就取得到；工资月份次月的发薪日；三个付账日不受影响。 */
    @Test
    void salaryPayDayIsEffectiveOnceAnotherPersonApproves() {
        LocalDate today = activation.scopeBusinessDate(project, null, Instant.now());
        int[] before = payDays.currentPayDays();
        act(financeA);
        var draft = payDays.submit(salary(project, 10, 5, 15, today));
        assertThatThrownBy(() -> payDays.salaryPayDay(project, YearMonth.of(2041, 7), false, Instant.now())).isInstanceOfSatisfying(
                ApiException.class, e -> assertThat(e.code() + e.getMessage()).isEqualTo("PAY_DAY_NOT_CONFIGURED本综合体还没有已批准的发薪日，请财务先填"));
        assertThatThrownBy(() -> payDays.decide(draft.id(), new InternalPayDayService.DecisionRequest(key(), "approve")))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo("SELF_APPROVAL_FORBIDDEN"));
        act(financeB);
        var approved = payDays.decide(draft.id(), new InternalPayDayService.DecisionRequest(key(), "approve"));

        assertThat(approved).extracting("kind", "status", "projectId", "statementDay", "minStatementDay", "maxStatementDay", "effectiveFrom")
                .containsExactly("salary", "approved", project, 10, 5, 15, today);
        assertThat(payDays.salaryPayDay(project, YearMonth.of(2041, 7), false, Instant.now())).isEqualTo(LocalDate.of(2041, 8, 10));
        assertThat(payDays.currentPayDays()).as("三个付账日不变").isEqualTo(before);
        assertThat(jdbc.queryForList("SELECT unnest(ARRAY[day_1, day_2, day_3]) FROM internal_settlement_pay_days WHERE scope_id='global'",
                Integer.class)).as("全平台统一值不变").containsExactly(before[0], before[1], before[2]);
    }

    /** 1102-R1（BSM:1071「不得迟于次月 15 日」、BSM:521）：越界、缺项、早于当前营业日一律 400；别的综合体 403。 */
    @Test
    void salaryPayDayRejectsMissingOutOfBoundsAndOtherProjects() {
        String other = "ipd_o_" + UUID.randomUUID().toString().substring(0, 8);
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','另一个综合体','active',now(),now())", other);
        LocalDate today = activation.scopeBusinessDate(project, null, Instant.now());
        act(financeA);
        assertThatThrownBy(() -> payDays.submit(salary(project, 10, 5, 16, today))).hasMessageContaining("发薪日不得迟于次月 15 日");
        for (var request : java.util.List.of(salary(project, 10, 5, 16, today), salary(project, 4, 5, 15, today), salary(project, 13, 5, 12, today),
                salary(project, 10, 0, 15, today), salary(project, null, 5, 15, today), salary(project, 10, null, 15, today),
                salary(project, 10, 5, null, today), salary(null, 10, 5, 15, today), salary(project, 10, 5, 15, null),
                salary(project, 10, 5, 15, today.minusDays(1)),
                new InternalPayDayService.RuleRequest(key(), "salary", null, 5, 15, 25, 10, null, today, "带了三个付账日", project, 5, 15))) {
            assertThatThrownBy(() -> payDays.submit(request)).as(request.toString()).isInstanceOfSatisfying(ApiException.class,
                    e -> assertThat(e.status().value()).isEqualTo(400));
        }
        jdbc.update("UPDATE roles SET view_all_projects = FALSE WHERE id IN (SELECT role_id FROM user_roles WHERE user_id = ?)", financeA);
        assertThatThrownBy(() -> payDays.submit(salary(other, 10, 5, 15, today))).isInstanceOfSatisfying(ApiException.class,
                e -> assertThat(e.code()).isEqualTo("CROSS_PROJECT_FORBIDDEN"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM internal_pay_day_rules WHERE project_id IN (?, ?)", Integer.class, project, other)).isZero();
    }

    /** 1102-R1（BSM:576）：最高权限本人提交即批准。 */
    @Test
    void masterSubmittedSalaryPayDayIsApprovedAtOnce() {
        TestSecurityActors.asMasterAuthority();
        assertThat(payDays.submit(salary(project, 8, 1, 15, activation.scopeBusinessDate(project, null, Instant.now()))).status()).isEqualTo("approved");
    }

    /** 1102-R1：发薪日不是出账日，不参与异议期与三个付账日的先后核对。 */
    @Test
    void salaryPayDayIsNotCountedAsAStatementDay() {
        onlyFactoryRulesAndSixteenthSeventeenthOff();
        InternalPayDayFixtures.salary(jdbc, project, 12, LocalDate.of(2001, 1, 1));
        act(financeA);
        assertThatCode(() -> payDays.saveObjectionPolicy(objection(14))).as("1 日出账、14 个工作日，25 日前届满").doesNotThrowAnyException();
        assertThatCode(() -> payDays.submit(payDaysRequest(5, 10, 20))).as("1 日出账、10 个工作日，20 日前届满").doesNotThrowAnyException();
    }

    /** 1102-R1（BSM:1071、BSM:1490「列入下一次应发工资」）：平常取次月，登记晚了也不顺延；补发取当天或之后第一个发薪日。 */
    @Test
    void salaryPayDayIsNextMonthOrForSupplementTheNextOneFromToday() {
        InternalPayDayFixtures.salary(jdbc, project, 10, LocalDate.of(2001, 1, 1));
        YearMonth july = YearMonth.of(2041, 7);
        Instant tenth = LocalDateTime.of(2041, 8, 10, 14, 0).atZone(LocalZone.ID).toInstant();
        Instant eleventh = LocalDateTime.of(2041, 8, 11, 14, 0).atZone(LocalZone.ID).toInstant();

        assertThat(payDays.salaryPayDay(project, july, false, eleventh)).isEqualTo(LocalDate.of(2041, 8, 10));
        assertThat(payDays.salaryPayDay(project, july, true, tenth)).isEqualTo(LocalDate.of(2041, 8, 10));
        assertThat(payDays.salaryPayDay(project, july, true, eleventh)).isEqualTo(LocalDate.of(2041, 9, 10));
    }

    private InternalPayDayService.RuleRequest salary(String target, Integer day, Integer min, Integer max, LocalDate from) {
        return new InternalPayDayService.RuleRequest(key(), "salary", null, null, null, null, day, null, from, "按综合体定发薪日", target, min, max);
    }

    // ---- helpers ----

    @Test
    void merchantSchedulesAreBoundToTheApprovedProjectAndRequireBounds() {
        act(financeA);
        for (String route : java.util.List.of("merchant_fee", "turnover_rent")) {
            assertThatThrownBy(() -> payDays.submit(routeRequest(route, 3, 2, JULY_2041))).isInstanceOf(ApiException.class);
            assertThatThrownBy(() -> payDays.submit(projectRule(route, 3, 4, 5))).isInstanceOf(ApiException.class);
            assertThatThrownBy(() -> payDays.submit(projectRule(route, 28, 1, 28))).isInstanceOf(ApiException.class);
            var proposed = payDays.submit(projectRule(route, 3, 2, 5));
            assertThatThrownBy(() -> payDays.decide(proposed.id(), new InternalPayDayService.DecisionRequest(key(), "approve")))
                    .isInstanceOf(ApiException.class);
            assertThatThrownBy(() -> payDays.schedule(route, project, JULY_2041, POSTED)).isInstanceOf(ApiException.class);
            act(financeB);
            payDays.decide(proposed.id(), new InternalPayDayService.DecisionRequest(key(), "approve"));
            var bill = payDays.schedule(route, project, JULY_2041, POSTED);
            assertThat(bill.visibleAt().atZone(com.complex.platform.common.LocalZone.ID).toLocalDate()).isEqualTo(LocalDate.of(2041, 8, 3));
            assertThat(bill.dueDate()).isAfter(LocalDate.of(2041, 8, 3)).isAfterOrEqualTo(bill.objectionDeadline());
            assertThatThrownBy(() -> payDays.schedule(route, "other_" + project, JULY_2041, POSTED)).isInstanceOf(ApiException.class);
            act(financeA);
        }
    }

    private InternalPayDayService.RuleRequest projectRule(String route, int day, int min, int max) {
        var values = new java.util.HashMap<String, Object>();
        values.put("idempotencyKey", key());
        values.put("kind", "route");
        values.put("route", route);
        values.put("statementDay", day);
        values.put("minStatementDay", min);
        values.put("maxStatementDay", max);
        values.put("projectId", project);
        values.put("paySlot", 2);
        values.put("effectiveFrom", JULY_2041.toString());
        values.put("reason", "商户按项目出账");
        return new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules()
                .configure(com.fasterxml.jackson.databind.DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)
                .convertValue(values, InternalPayDayService.RuleRequest.class);
    }

    private InternalPayDayService.RuleRequest routeRequest(String route, int statementDay, int slot, LocalDate from) {
        return new InternalPayDayService.RuleRequest(key(), "route", route, null, null, null, statementDay, slot, from,
                "按财务工作负荷统一制定", null, null, null);
    }

    private InternalPayDayService.RuleRequest payDaysRequest(int d1, int d2, int d3) {
        return new InternalPayDayService.RuleRequest(key(), "pay_days", null, d1, d2, d3, null, null, null, "调整三个付账日",
                null, null, null);
    }

    private void routeRule(String route, int statementDay, int slot) {
        jdbc.update("""
                INSERT INTO internal_pay_day_rules (id, kind, route, statement_day, pay_slot, effective_from, status, reason,
                    submitted_by, decided_by, decided_at)
                VALUES (?, 'route', ?, ?, ?, DATE '2041-01-01', 'approved', '测试', 'fin_a', 'fin_b', now())
                """, "ipdr_t_" + UUID.randomUUID().toString().substring(0, 12), route, statementDay, slot);
    }

    private void objectionDays(int days) {
        jdbc.update("INSERT INTO settlement_objection_period_policy(project_id,working_days,min_days,max_days) VALUES(?,?,0,30)",
                project, days);
    }

    private void outage(LocalDateTime from, LocalDateTime to) {
        jdbc.update("""
                INSERT INTO ticket_points_portal_outages(id,project_id,unavailable_from,unavailable_to,reason,status,created_by,created_at,approved_at)
                VALUES(?,?,?,?,'已核实故障','approved','outage-review',now(),now())
                """, "out_" + UUID.randomUUID(), project, Timestamp.from(from.atZone(LocalZone.ID).toInstant()),
                Timestamp.from(to.atZone(LocalZone.ID).toInstant()));
    }

    private void weekdayCalendar(LocalDate from, LocalDate to) {
        jdbc.update("""
                INSERT INTO ticket_points_calendar_cases (id, days, source_note, status, created_by, created_at, approved_at)
                VALUES ('tpcc_ipd_2041', '[]', '测试给定每日事实', 'approved', 'fixture', now(), now()) ON CONFLICT (id) DO NOTHING
                """);
        for (LocalDate d = from; !d.isAfter(to); d = d.plusDays(1)) {
            boolean working = d.getDayOfWeek() != DayOfWeek.SATURDAY && d.getDayOfWeek() != DayOfWeek.SUNDAY;
            jdbc.update("""
                    INSERT INTO ticket_points_calendar_days(calendar_date,working_day,bank_working_day,case_id) VALUES(?,?,?,'tpcc_ipd_2041')
                    ON CONFLICT (calendar_date) DO NOTHING
                    """, d, working, working);
        }
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }
}
