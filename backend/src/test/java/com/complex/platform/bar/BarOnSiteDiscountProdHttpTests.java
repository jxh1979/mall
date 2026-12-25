package com.complex.platform.bar;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.complex.platform.auth.SessionIssuer;
import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第 1122 条（BSM:1070「现场打折，由店长、主理人、营销负责人、夜班值班经理、娱乐平台公司负责人、项目负责人及更高层级当场给予」「最高折扣额度设下限，
 * 含代金券与打折券在内一律不得低于该下限」「现场打折按整单执行」）：打折、改折、撤销，用券时一起核下限。包厢每瓶 100 元，出厂下限八折。
 */
class BarOnSiteDiscountProdHttpTests extends BarDepositProdHttpSupport {

    @Autowired private BarRevenueSourceService revenues;

    private RequestPostProcessor manager;

    @BeforeEach
    void storeManagerLogsIn() throws Exception {
        manager = manager();
    }

    /** 最高权限登录写进库的账号行不清，后面直接拼最高权限会话的用例会被判成账号归属已变更。 */
    @AfterEach
    void dropMaster() {
        jdbc.update("DELETE FROM access_users WHERE id = ?", SessionIssuer.MASTER_USER_ID);
    }

    // ── 1122-R1 谁能打 ──────────────────────────────────────────────────────────────

    private record Giver(String position, String user, RequestPostProcessor login) {
    }

    /** 六类岗位和最高权限各给一张 1000 元的账单打九折，都付 900；谁打的、什么岗位、原因、折前金额、成本都记下来。 */
    @Test
    void everyPositionMayDiscountTheWholeBill() throws Exception {
        jdbc.update("UPDATE bar_products SET internal_settlement_price_cent = 3000 WHERE id = ?", wine);
        List<RequestPostProcessor> approvers = waiverApprovers();
        employ(nightManager, company);
        String owner = "usr_dep_owner_" + s, marketing = "usr_dep_mkt_" + s, projectHead = "usr_dep_ph_" + s;
        RequestPostProcessor ownerLogin = web.staff(owner, "staff", project, bar, "bar.order.view");
        jdbc.update("UPDATE merchants SET owner_user_id = ? WHERE id = ?", owner, bar);

        for (Giver giver : List.of(new Giver("store_manager", storeManager, manager), new Giver("owner", owner, ownerLogin),
                new Giver("marketing_head", marketing, web.staff(marketing, "staff", project, bar, "bar.bill.on_site_discount")),
                new Giver("night_duty_manager", nightManager, approvers.get(1)),
                new Giver("entertainment_company_head", platformHead, approvers.get(2)),
                new Giver("project_head_or_above", projectHead, web.staff(projectHead, "staff", project, null, "bar.bill.on_site_discount")),
                new Giver("project_head_or_above", SessionIssuer.MASTER_USER_ID, web.master()))) {
            String bill = tenBottles();
            JsonNode given = ok(discount(giver.login(), bill, 9000));

            assertThat(given.path("adjustment_type").asText()).as(giver.position()).isEqualTo("on_site_discount");
            assertThat(given.path("amount_cent").asLong()).isEqualTo(10_000L);
            assertThat(given.path("requested_by_user_id").asText()).as("责任人").isEqualTo(giver.user());
            assertThat(given.path("reason").asText()).isEqualTo("招待：老客人生日");
            assertThat(amounts(bill)).isEqualTo(amounts(100_000L, 10_000L, 90_000L));
            JsonNode snapshot = json.readTree(given.path("snapshot_json").asText());
            assertThat(snapshot.path("position").asText()).isEqualTo(giver.position());
            assertThat(snapshot.path("approved_by").asText()).as("批准人").isEqualTo(giver.user());
            assertThat(snapshot.path("reason_category").asText()).isEqualTo("招待");
            assertThat(snapshot.path("payable_ratio_bps").asInt()).isEqualTo(9000);
            assertThat(snapshot.path("floor_bps").asInt()).isEqualTo(8000);
            assertThat(snapshot.path("rule_id").asText()).isEqualTo("bdr_default");
            assertThat(snapshot.path("goods_amount_cent").asLong()).isEqualTo(100_000L);
            assertThat(snapshot.path("internal_cost_cent").asLong()).isEqualTo(30_000L);
            assertThat(audits("bar.bill_on_site_discounted", bill)).isEqualTo(1);
        }
    }

    /** 收银员、别店店长、没排班的夜班经理、只管别的综合体的项目负责人都不行；拿店长用过的幂等键重放也不行。 */
    @Test
    void nobodyElseMayDiscountNotEvenByReplaying() throws Exception {
        String bill = tenBottles();
        Map<String, Object> body = discountBody(9000);
        ok(send(manager, adjustments(bill), body));
        String otherBar = "dep_bar2_" + s, otherProject = "dep_prj2_" + s;
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,contract_entity_id,settlement_entity_id,project_id,status,created_at,updated_at)"
                + " VALUES(?,?,'bar',?,?,?,?,'active',now(),now())", otherBar, "隔壁酒吧" + s, company, company, company, project);
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'suspended',now(),now())", otherProject, "别的综合体" + s);
        employ(nightManager, company);

        for (RequestPostProcessor who : List.of(clerk, web.staff("usr_dep_other_" + s, "staff", project, otherBar, "bar.bill.hang_escalation"),
                web.staff(nightManager, "staff", project, null, "bar.order.view"),
                web.staff("usr_dep_far_" + s, "staff", otherProject, null, "bar.bill.on_site_discount"))) {
            rejected(discount(who, bill, 9500), 403, "BAR_DISCOUNT_POSITION_REQUIRED");
            rejected(send(who, adjustments(bill), body), 403, "BAR_DISCOUNT_POSITION_REQUIRED");
        }
        assertThat(payable(bill)).isEqualTo(90_000L);
        assertThat(audits("bar.bill.adjust_failed", bill)).as("被拒也留痕").isEqualTo(8);
    }

    /** 凭一次性授权打折的：打成一次就用掉，重发同一次返回第一次的结果，再打一张不行；打不成的不算用掉。 */
    @Test
    void aSingleUseGrantIsGoodForOneDiscount() throws Exception {
        String once = "usr_dep_once_" + s;
        RequestPostProcessor who = web.staff(once, "staff", project, bar, "bar.order.view");
        String bill = tenBottles(), next = tenBottles();
        grantOnce(once);
        Map<String, Object> body = discountBody(9000);
        String given = ok(send(who, adjustments(bill), body)).path("id").asText();
        assertThat(ok(send(who, adjustments(bill), body)).path("id").asText()).as("重发").isEqualTo(given);
        assertThat(applied("on_site_discount")).isEqualTo(Map.of(bill, 10_000L));

        rejected(discount(who, next, 9000), 403, "BAR_DISCOUNT_POSITION_REQUIRED");
        assertThat(payable(next)).isEqualTo(100_000L);

        grantOnce(once);
        rejected(discount(who, next, 7999), 409, "BAR_DISCOUNT_BELOW_POSITION");
        ok(discount(who, next, 8000));
        rejected(discount(who, next, 9000), 403, "BAR_DISCOUNT_POSITION_REQUIRED");
        assertThat(payable(next)).isEqualTo(80_000L);
    }

    private void grantOnce(String user) {
        jdbc.update("INSERT INTO temporary_permission_grants (id, grant_group_id, subject_type, subject_id, permission_code, reason, granted_at, valid_from,"
                + " expires_at, single_use) VALUES (gen_random_uuid(), ?, 'user', ?, 'bar.bill.on_site_discount', '今晚代营销负责人', now(), now(),"
                + " now() + interval '1 day', TRUE)", "grp_dep_" + seq.incrementAndGet() + s, user);
    }

    // ── 1122-R1 能打多少 ─────────────────────────────────────────────────────────────

    /** 出厂八折：7999 拒、8000 过；店长收到九折后，打八五折拒、九折过。 */
    @Test
    void nobodyGoesBelowTheLowestOfHisPosition() throws Exception {
        String bill = tenBottles();
        refused(discount(manager, bill, 7999), 409, "BAR_DISCOUNT_BELOW_POSITION", "8 折");
        ok(discount(manager, bill, 8000));
        assertThat(payable(bill)).isEqualTo(80_000L);

        rule(8000, 9000, "招待");
        String next = tenBottles();
        refused(discount(manager, next, 8500), 409, "BAR_DISCOUNT_BELOW_POSITION", "9 折");
        ok(discount(manager, next, 9000));
        assertThat(payable(next)).isEqualTo(90_000L);
    }

    /** 1000 元先用 50 的券付了 450：再打八折连券就破八折，还能减 150；八五折正好付到 800。 */
    @Test
    void theCouponAlreadyUsedCountsTowardsTheFloor() throws Exception {
        String bill = tenBottles();
        ok(settleWith(bill, voucher(5_000L), 45_000L));

        refused(discount(manager, bill, 8000), 409, "BAR_DISCOUNT_BELOW_FLOOR", "150.00");
        ok(discount(manager, bill, 8500));
        assertThat(amounts(bill)).isEqualTo(amounts(100_000L, 20_000L, 80_000L));
    }

    /** 333.33 元八折付 266.66，不会差一分破线。 */
    @Test
    void anOddAmountStillReachesTheFloor() throws Exception {
        jdbc.update("UPDATE bar_products SET price_cent = 33333 WHERE id = ?", wine);
        String bill = bill(seat(0, 1).order());
        ok(discount(manager, bill, 8000));
        assertThat(payable(bill)).isEqualTo(26_666L);
        rejected(discount(manager, bill, 8000), 400, "VALIDATION_FAILED");
    }

    /** 付过 300 再打八折，还要付 500；打过折又收过款的不能再改，也不能撤。 */
    @Test
    void theDiscountIsLockedOnceMoneyIsTaken() throws Exception {
        String bill = tenBottles();
        settle(bill, 30_000L);
        ok(discount(manager, bill, 8000));
        assertThat(ok(requestSettle(bill, 50_000L)).path("settlement_status").asText()).isEqualTo("settled");

        String part = tenBottles();
        ok(discount(manager, part, 9000));
        settle(part, 10_000L);
        rejected(discount(manager, part, 8000), 409, "BAR_DISCOUNT_LOCKED");
        rejected(discount(manager, part, 10_000), 409, "BAR_DISCOUNT_LOCKED");
        assertThat(payable(part)).isEqualTo(90_000L);
    }

    /** 九折改八折付 800（不是折上折的 720），改回九折付 900，撤销付 1000；每次多减、加回多少都有一条。 */
    @Test
    void changingTheDiscountReplacesTheOldOne() throws Exception {
        String bill = tenBottles();
        ok(discount(manager, bill, 9000));
        ok(discount(manager, bill, 8000));
        assertThat(payable(bill)).isEqualTo(80_000L);
        assertThat(applied("on_site_discount")).isEqualTo(Map.of(bill, 20_000L));

        assertThat(ok(discount(manager, bill, 9000)).path("adjustment_type").asText()).isEqualTo("on_site_discount_reversal");
        assertThat(payable(bill)).isEqualTo(90_000L);
        ok(send(manager, adjustments(bill), Map.of("idempotency_key", key("discount"), "adjustment_type", "on_site_discount", "payable_ratio_bps", 10_000)));
        assertThat(amounts(bill)).isEqualTo(amounts(100_000L, 0L, 100_000L));
        assertThat(applied("on_site_discount_reversal")).isEqualTo(Map.of(bill, 20_000L));
    }

    /** 结清后不能直接改，反结后可以。 */
    @Test
    void aReopenedBillCanBeDiscountedAgain() throws Exception {
        grant("bar.bill.reopen");
        String bill = tenBottles();
        ok(discount(manager, bill, 9000));
        settle(bill, 90_000L);
        rejected(discount(manager, bill, 8000), 409, "BAR_BILL_NOT_ADJUSTABLE");

        reviewed("/api/v1/bar/bills/" + bill + "/reopen", "bar.bill_reopen", Map.of("idempotency_key", key("reopen"), "reason", "折扣打错了，重开再结"));
        ok(discount(manager, bill, 8000));
        settle(bill, 80_000L);
        assertThat(amounts(bill)).isEqualTo(amounts(100_000L, 20_000L, 80_000L));
    }

    /** 九折再用 100 的券付 800，退掉一半：带走的优惠券和现场打折各一半。反结后还是九折，撤销只加回 50。 */
    @Test
    void aReturnTakesItsShareOfBothTheDiscountAndTheCoupon() throws Exception {
        allowRefunds();
        grant("bar.bill.reopen");
        Seat seat = seat(0, 5, 3, 2);
        String bill = bill(seat.order());
        ok(discount(manager, bill, 9000));
        ok(settleWith(bill, voucher(10_000L), 80_000L));
        voidLine(seat.order(), bill, 5);
        assertThat(payable(bill)).as("前置：退 400").isEqualTo(40_000L);
        reviewed("/api/v1/bar/bills/" + bill + "/reopen", "bar.bill_reopen", Map.of("idempotency_key", key("reopen"), "reason", "折扣打错了，重开再结"));

        refused(discount(manager, bill, 9000), 400, "VALIDATION_FAILED", "没有变化");
        assertThat(ok(discount(manager, bill, 10_000)).path("amount_cent").asLong()).isEqualTo(5_000L);
        assertThat(payable(bill)).isEqualTo(45_000L);
    }

    /** 八折的账单拆出 400：两张都已是八折，再提交八折是没有变化，七九折照样拒。 */
    @Test
    void splittingDoesNotOpenAnotherDiscount() throws Exception {
        String bill = tenBottles();
        ok(discount(manager, bill, 8000));
        String part = split(bill, 40_000L);

        for (String each : List.of(bill, part)) {
            refused(discount(manager, each, 8000), 400, "VALIDATION_FAILED", "没有变化");
            rejected(discount(manager, each, 7900), 409, "BAR_DISCOUNT_BELOW_POSITION");
            assertThat(payable(each)).isEqualTo(40_000L);
        }
    }

    // ── 1122-R1 折了以后怎么算 ────────────────────────────────────────────────────────

    /** 低消 1000、10% 服务费：八折后付 900，服务费还是 100，低消算达标，付清后定金照退。 */
    @Test
    void theServiceFeeAndTheMinimumSpendGoByTheOriginalPrice() throws Exception {
        chargeTenPercent();
        Seat seat = seat(100_000L, 10);
        String bill = bill(seat.order());
        ok(discount(manager, bill, 8000));
        assertThat(payable(bill)).isEqualTo(90_000L);
        settle(bill, 90_000L);

        assertThat(jdbc.queryForObject("SELECT sum(amount_cent) FROM bar_payroll_bill_components WHERE source_bill_id = ? AND component_type = 'service_fee'",
                Long.class, bill)).as("服务费").isEqualTo(10_000L);
        assertThat(refundPayables(seat.reservation())).as("定金").isEqualTo(1);
    }

    /** 八折付清：提成基数和营业额都是 800。积分见 {@link BarRewardPayerProdHttpTests}。 */
    @Test
    void commissionAndRevenueGoByWhatWasPaid() throws Exception {
        String bill = bill(sold(10).order());
        ok(discount(manager, bill, 8000));
        settle(bill, 80_000L);

        assertThat(commissionBase(bill)).isEqualTo(80_000L);
        assertThat(revenues.completedCollections(bar, Instant.EPOCH, Instant.now().plusSeconds(60)))
                .extracting(BarRevenueSourceService.CollectionRevenue::goodsRevenueCent).containsExactly(80_000L);
    }

    /** 吧台位不设综合体下限：用 300 的券以后还能再打九折；但店长自己的最低折照样管。 */
    @Test
    void theBarCounterHasNoFloorOnlyThePositionLimit() throws Exception {
        rule(8000, 9000, "招待");
        String bill = tenBottles("bar_counter");
        rejected(discount(manager, bill, 8500), 409, "BAR_DISCOUNT_BELOW_POSITION");
        ok(settleWith(bill, voucher(30_000L), 10_000L));
        ok(discount(manager, bill, 9000));
        assertThat(amounts(bill)).isEqualTo(amounts(100_000L, 40_000L, 60_000L));
    }

    /** 用 500 留款抵过的 1000 元账单打八折：减 200，还要付 300。 */
    @Test
    void theRetainedMoneyIsPartOfTheDiscountedAmount() throws Exception {
        allowRefunds();
        Seat seat = seat(50_000L, 5);
        String first = bill(seat.order());
        settle(first, 50_000L);
        voidLine(seat.order(), first, 5);
        String next = bill(order(seat.table(), 10));
        assertThat(payable(next)).as("前置：抵掉 500").isEqualTo(50_000L);

        ok(discount(manager, next, 8000));
        assertThat(payable(next)).isEqualTo(30_000L);
    }

    // 低消 1000 的台点 500＋300＋200：第一张八折付 800，退掉 500 的酒全留在台上（实付 400）；第二张 800 抵 500，应付 300。

    private record Retained(Seat seat, String first, String order, String next) {
    }

    /** firstRatioBps＝10000 时第一张没打折、也没付。 */
    private Retained retainedFrom(int firstRatioBps) throws Exception {
        allowRefunds();
        Seat seat = seat(100_000L, 5, 3, 2);
        String first = bill(seat.order());
        if (firstRatioBps < 10_000) {
            ok(discount(manager, first, firstRatioBps));
            settle(first, 80_000L);
        }
        voidLine(seat.order(), first, 5);
        assertThat(retained()).as("前置：500 全留下").isEqualTo(Map.of(first, 50_000L));
        String order = ok(send(clerk, "/api/v1/bar/orders", Map.of("idempotency_key", key("order"), "bar_id", bar, "table_id", seat.table(),
                "items", items(7, 1)))).path("id").asText();
        String next = bill(order);
        assertThat(payable(next)).as("前置：抵掉 500").isEqualTo(30_000L);
        return new Retained(seat, first, order, next);
    }

    /** 留款里已经打过八折：第二张再打八折只减没打过的 60，付 240，两张合计 1040 正好是 1300 的八折；再退 100 的酒退 80。 */
    @Test
    void theRetainedMoneyIsNotDiscountedTwice() throws Exception {
        grant("bar.order.view");
        jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'bar.order.view')", "role_" + storeManager);
        Retained two = retainedFrom(8000);
        JsonNode before = options(manager, two.next());
        assertThat(before.path("remaining_discount_cent").asLong()).isEqualTo(6_000L);
        assertThat(before.path("retained_discount_cent").asLong()).as("留款里打过的").isEqualTo(10_000L);

        ok(discount(manager, two.next(), 8000));
        assertThat(amounts(two.next())).isEqualTo(amounts(80_000L, 6_000L, 24_000L));
        assertThat(options(manager, two.next()).path("remaining_discount_cent").asLong(-1)).isZero();

        settle(two.next(), 24_000L);
        voidLine(two.order(), two.next(), 1);
        assertThat(refundDue()).isEqualTo(8_000L);
    }

    /** 同上，第二张不打折、用 200 的券：只抵 60。 */
    @Test
    void theRetainedMoneyCountsWhenACouponIsUsed() throws Exception {
        Retained two = retainedFrom(8000);
        ok(settleWith(two.next(), voucher(20_000L), 24_000L));
        assertThat(deducted(two.next())).containsExactly(6_000L);
    }

    /** 倒过来先给第二张打（付 140），再给第一张打：第一张只再减 100，合计还是 1040；用券也不能再减。 */
    @Test
    void theOrderOfTheTwoDiscountsDoesNotMatter() throws Exception {
        Retained two = retainedFrom(10_000);
        ok(discount(manager, two.next(), 8000));
        assertThat(payable(two.next())).isEqualTo(14_000L);
        ok(discount(manager, two.first(), 8000));
        assertThat(payable(two.first())).isEqualTo(90_000L);
        rejected(settleWith(two.first(), voucher(5_000L), 90_000L), 409, "BAR_DISCOUNT_BELOW_FLOOR");
    }

    /** 两张合成一张再打八折：留款抵来抵去的 500 不算两遍，1300 付 1040。 */
    @Test
    void mergingTheTwoBillsDoesNotCountTheRetainedMoneyTwice() throws Exception {
        Retained two = retainedFrom(10_000);
        mergeBills(two.first(), two.next());
        assertThat(payable(two.first())).as("前置").isEqualTo(130_000L);
        ok(discount(manager, two.first(), 8000));
        assertThat(payable(two.first())).isEqualTo(104_000L);
    }

    /** 同一次提交重发只减一次；两个人同时打八折，账单也只减一次。 */
    @Test
    void theDiscountIsGivenOnce() throws Exception {
        String bill = tenBottles();
        Map<String, Object> body = discountBody(8000);
        String given = ok(send(manager, adjustments(bill), body)).path("id").asText();
        assertThat(ok(send(manager, adjustments(bill), body)).path("id").asText()).isEqualTo(given);
        assertThat(applied("on_site_discount")).isEqualTo(Map.of(bill, 20_000L));

        String contested = tenBottles();
        CyclicBarrier together = new CyclicBarrier(2);
        Callable<Integer> once = () -> {
            together.await();
            return discount(manager, contested, 8000).getStatus();
        };
        try (ExecutorService two = Executors.newFixedThreadPool(2)) {
            List<Future<Integer>> sent = List.of(two.submit(once), two.submit(once));
            assertThat(List.of(sent.get(0).get(), sent.get(1).get())).containsExactlyInAnyOrder(200, 400);
        }
        assertThat(amounts(contested)).isEqualTo(amounts(100_000L, 20_000L, 80_000L));
    }

    /** 填了金额、比例不对、没选原因分类、选了停用的分类，都不收。 */
    @Test
    void theRequestMustBeComplete() throws Exception {
        String bill = tenBottles();
        for (Map<String, Object> wrong : List.of(Map.<String, Object>of("amount_cent", 1_000), Map.<String, Object>of("payable_ratio_bps", 0),
                Map.<String, Object>of("payable_ratio_bps", 10_001), Map.<String, Object>of("reason_category", ""))) {
            Map<String, Object> body = new HashMap<>(discountBody(9000));
            body.putAll(wrong);
            rejected(send(manager, adjustments(bill), body), 400, "VALIDATION_FAILED");
        }
        rule(8000, 8000, "客诉补偿");
        refused(discount(manager, bill, 9000), 400, "VALIDATION_FAILED", "客诉补偿");
        assertThat(payable(bill)).isEqualTo(100_000L);
    }

    /** 记错待处置、挂单、挂账、已并入别单的都不能打折。 */
    @Test
    void onlyAnOpenBillCanBeDiscounted() throws Exception {
        String abnormal = tenBottles();
        ok(send(clerk, "/api/v1/bar/bills/" + abnormal + "/anomaly", Map.of("idempotency_key", key("raise"), "reason", "酒水数量记错了")));
        rejected(discount(manager, abnormal, 9000), 409, "BAR_BILL_ABNORMAL");

        Seat hung = seat(0, 10);
        String unpaid = bill(hung.order());
        suspend(hung.order());
        refused(discount(manager, unpaid, 9000), 409, "BAR_BILL_NOT_ADJUSTABLE", "挂单");

        String credit = tenBottles();
        ok(resent(adjustments(credit), "bar.bill_waiver", Map.of("idempotency_key", key("on-account"), "adjustment_type", "on_account", "amount_cent", 0,
                "reason", "熟客挂账月结", "evidence_attachment_ids", List.of("att_" + s))));
        refused(discount(manager, credit, 9000), 409, "BAR_BILL_NOT_ADJUSTABLE", "挂账");

        String merged = tenBottles();
        mergeBills(tenBottles(), merged);
        rejected(discount(manager, merged, 9000), 409, "BAR_BILL_NOT_ADJUSTABLE");
    }

    /** 收银台先看能打多少：收银员只知道自己不能打；店长看到最低折、商品额、已打多少、还能减多少；收过款后说明不能改。 */
    @Test
    void theOptionsTellWhatCanStillBeGiven() throws Exception {
        grant("bar.order.view");
        jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, 'bar.order.view')", "role_" + storeManager);
        String bill = tenBottles();
        JsonNode cashier = options(clerk, bill);
        assertThat(cashier.path("allowed").asBoolean(true)).isFalse();
        assertThat(cashier.path("goods_amount_cent").asText("")).isIn("", "null");

        JsonNode fresh = options(manager, bill);
        assertThat(fresh.path("allowed").asBoolean()).isTrue();
        assertThat(fresh.path("lowest_ratio_bps").asInt()).isEqualTo(8000);
        assertThat(fresh.path("goods_amount_cent").asLong()).isEqualTo(100_000L);
        assertThat(fresh.path("on_site_discount_cent").asLong(-1)).isZero();
        assertThat(fresh.path("remaining_discount_cent").asLong()).isEqualTo(20_000L);
        assertThat(json.convertValue(fresh.path("reason_categories"), String[].class)).containsExactly("招待", "客诉补偿", "活动执行", "员工亲友", "其他");
        assertThat(fresh.hasNonNull("locked_reason")).isFalse();

        ok(discount(manager, bill, 9000));
        settle(bill, 10_000L);
        JsonNode locked = options(manager, bill);
        assertThat(locked.path("on_site_discount_cent").asLong()).isEqualTo(10_000L);
        assertThat(locked.path("remaining_discount_cent").asLong()).isEqualTo(10_000L);
        assertThat(locked.path("locked_reason").asText()).contains("反结");
    }

    // ── 1122-R3 用券时一起核下限 ───────────────────────────────────────────────────────

    /** 1000 元：券 100 付 900；券 300 只抵 200 付 800；九折加券 50 付 850；九折加券 150 只抵 100 付 800。 */
    @Test
    void theCouponStopsAtTheFloor() throws Exception {
        couponed(10_000, 10_000L, 10_000L, 90_000L);
        couponed(10_000, 30_000L, 20_000L, 80_000L);
        couponed(9_000, 5_000L, 5_000L, 85_000L);
        couponed(9_000, 15_000L, 10_000L, 80_000L);
    }

    /** 八折以后不能再用券，券没用掉。 */
    @Test
    void aBillAtTheFloorTakesNoCoupon() throws Exception {
        String bill = tenBottles("loose_table");
        ok(discount(manager, bill, 8000));
        String voucher = voucher(5_000L);
        rejected(settleWith(bill, voucher, 80_000L), 409, "BAR_DISCOUNT_BELOW_FLOOR");

        assertThat(jdbc.queryForObject("SELECT status FROM voucher_instances WHERE id = ?", String.class, voucher)).isEqualTo("issued");
        assertThat(deducted(bill)).isEmpty();
        assertThat(payable(bill)).isEqualTo(80_000L);
    }

    /** 1000 加 100 服务费，300 的券只抵 200：付 900。 */
    @Test
    void theFloorLeavesTheServiceFeeOut() throws Exception {
        chargeTenPercent();
        String bill = tenBottles("card_seat");
        ok(settleWith(bill, voucher(30_000L), 90_000L));
        assertThat(amounts(bill)).isEqualTo(amounts(100_000L, 20_000L, 90_000L));
    }

    /** 分两次付各用一张券，合计还是付到 800；已付 850 再用 300 的券，只抵没付的 150。 */
    @Test
    void severalCouponsShareOneFloor() throws Exception {
        String bill = tenBottles();
        ok(settleWith(bill, voucher(10_000L), 40_000L));
        ok(settleWith(bill, voucher(30_000L), 40_000L));
        assertThat(deducted(bill)).containsExactlyInAnyOrder(10_000L, 10_000L);
        assertThat(payable(bill)).isEqualTo(80_000L);

        String almost = tenBottles();
        settle(almost, 85_000L);
        assertThat(ok(settleWith(almost, voucher(30_000L), 0L)).path("settlement_status").asText()).isEqualTo("settled");
        assertThat(deducted(almost)).containsExactly(15_000L);
    }

    /** 吧台位不管下限：300 的券抵 300。 */
    @Test
    void theBarCounterTakesTheWholeCoupon() throws Exception {
        String bill = tenBottles("bar_counter");
        ok(settleWith(bill, voucher(30_000L), 70_000L));
        assertThat(deducted(bill)).containsExactly(30_000L);
    }

    /** 卡座的账单并进吧台位那张来收，一样受下限管。 */
    @Test
    void mergingIntoTheBarCounterDoesNotLiftTheFloor() throws Exception {
        String counter = tenBottles("bar_counter");
        mergeBills(counter, tenBottles("card_seat"));
        ok(discount(manager, counter, 8000));
        assertThat(payable(counter)).isEqualTo(160_000L);
        rejected(settleWith(counter, voucher(5_000L), 160_000L), 409, "BAR_DISCOUNT_BELOW_FLOOR");
    }

    /** 打过八折以后综合体把下限改成九折：已打的不追，再用券按新下限拒。 */
    @Test
    void raisingTheFloorLeavesTheGivenDiscountAlone() throws Exception {
        String bill = tenBottles();
        ok(discount(manager, bill, 8000));
        rule(9000, 9000, "招待");
        assertThat(payable(bill)).isEqualTo(80_000L);
        rejected(settleWith(bill, voucher(5_000L), 80_000L), 409, "BAR_DISCOUNT_BELOW_FLOOR");
        settle(bill, 80_000L);
    }

    // ---------- 造数与取数 ----------

    /** 1000 元、没有低消的一张账单。 */
    private String tenBottles() throws Exception {
        return tenBottles("vip");
    }

    private String tenBottles(String tableType) throws Exception {
        Seat seat = seat(0, 10);
        jdbc.update("UPDATE bar_tables SET table_type = ? WHERE id = ?", tableType, seat.table());
        return bill(seat.order());
    }

    /** 本综合体另配一份：下限 floorBps、店长最低 managerBps，其余岗位可打到下限。 */
    private void rule(int floorBps, int managerBps, String reason) {
        jdbc.update("INSERT INTO bar_discount_rules(id, project_id, floor_bps, min_floor_bps, max_floor_bps, store_manager_bps, owner_bps, marketing_head_bps,"
                + " night_duty_manager_bps, entertainment_company_head_bps, project_head_or_above_bps, reason_categories, effective_from, is_draft)"
                + " VALUES (?, ?, ?, 5000, 10000, ?, ?, ?, ?, ?, ?, ARRAY[?], DATE '2020-01-01', FALSE)", "bdr_dep_" + s, project, floorBps, managerBps,
                floorBps, floorBps, floorBps, floorBps, floorBps, reason);
    }

    private void couponed(int ratioBps, long faceCent, long deductedCent, long paidCent) throws Exception {
        String bill = tenBottles();
        if (ratioBps < 10_000) {
            ok(discount(manager, bill, ratioBps));
        }
        ok(settleWith(bill, voucher(faceCent), paidCent));
        assertThat(deducted(bill)).as("券抵了多少").containsExactly(deductedCent);
        assertThat(amounts(bill)).isEqualTo(amounts(100_000L, 100_000L - paidCent, paidCent));
    }

    private List<Long> deducted(String bill) {
        return jdbc.queryForList("SELECT deduction_amount_cent FROM voucher_redemption_records WHERE bill_type = 'bar_bill' AND bill_id = ?", Long.class, bill);
    }

    private JsonNode options(RequestPostProcessor who, String bill) throws Exception {
        return ok(mockMvc.perform(get("/api/v1/bar/bills/" + bill + "/discount-options").with(who)).andReturn().getResponse());
    }

    private void refused(MockHttpServletResponse response, int status, String code, String says) throws Exception {
        rejected(response, status, code);
        assertThat(response.getContentAsString(StandardCharsets.UTF_8)).contains(says);
    }
}
