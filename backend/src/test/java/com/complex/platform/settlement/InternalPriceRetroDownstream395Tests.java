package com.complex.platform.settlement;

// 文件版本：V0.05

import static com.complex.platform.settlement.InternalPriceRetroFixture.at;
import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.finance.EntityIncomeService;
import com.complex.platform.finance.EntityProfitService;
import com.complex.platform.support.EntityTaxFixture;
import com.complex.platform.support.PostedPayableFixture;
import com.complex.platform.support.StaffRequestFixture;
import com.complex.platform.ticketing.VerificationReversedEvent;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DH 段第 395 条 E1P-R7（追-59、追-61、追-63、追-67、追-68、追-139、追-175、追-176、追-179，SP-Q2 类比追-134）：内部结算价追溯差额的下游——
 * 分红与主体收入在执行当期另起一行（第十八批 DQ 段第 530 条起送酒原单与差额也进酒吧分红与主体收入，追-179「原单该进，登记另改；差额跟原单」）、
 * 公司成本单列一行、积分兑换券核销进出钱公司成本、开票原组扣待红冲的追溯追收、
 * 原单取数一分不变、结算单审阅页按提供方与原月单列追溯、送酒与零元指定店权益记进通票赠送预扣实付表执行当月的实付调整。旧码没有这些，红。
 * 第十八批 DN 段第 505 条（追-160「差额等原单一起」）：积分兑换券的追溯追收扣在核销营业月的内部价券原组（pvc），游乐域内结算与内部价券的追溯补付
 * 付清后进追溯调整组（rta）——这两条在 {@link InternalPriceRetroInvoiceJdbcTests}（prod 档真实登录，R1 意见 7）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class InternalPriceRetroDownstream395Tests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private EntityProfitService profits;
    @Autowired private InternalPriceRetroPosting posting;
    @Autowired private InternalPriceRetroAmounts amounts;
    @Autowired private TicketDistributionSettlementService settlement;
    @Autowired private EntityIncomeService incomes;
    @Autowired private JdbcSettlementBillRepository bills;
    @Autowired private JdbcSettlementInvoiceRepository invoices;

    private InternalPriceRetroFixture f;
    private String s;
    private Instant day3;
    private YearMonth execMonth;
    private YearMonth origMonth;
    private int pays;

    @BeforeEach
    void seed() throws Exception {
        f = new InternalPriceRetroFixture(jdbc, mockMvc, businessDays);
        s = f.s;
        day3 = at(f.today.minusDays(3), 14);
        execMonth = YearMonth.from(f.today);
        origMonth = YearMonth.from(f.today.minusDays(3));
        f.allFinal();
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    /** ③ 送酒 +1000 记娱乐平台公司、零元面馆指定店套餐 +600 记城市项目公司（代付层不再记）、补偿 +300 记补偿公司，单列 internal_price_retro、写所属原月；冲回一杯后回落 500。 */
    @Test
    void profitCostPerBearer() throws Exception {
        String wine = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        String a = f.drink(f.bar, wine, 3000, day3);
        f.drink(f.bar, wine, 3000, day3.plusSeconds(600));
        f.run(f.reprice("k1_" + s, 3500));
        String noodle = f.item(f.noodle, "k2_" + s, "牛肉面", 5000);
        f.exclusive(f.noodle, noodle, 5000, 5000L, day3);
        f.run(f.reprice("k2_" + s, 5600));

        assertThat(cost(f.platform).get("internal_price_retro")).isEqualTo(1000L);
        assertThat(cost(f.city).get("internal_price_retro")).isEqualTo(600L);
        assertThat(note(f.platform)).isEqualTo("所属 " + RetroText.month(YearMonth.from(f.today.minusDays(3))));

        reverse(a);
        assertThat(cost(f.platform).get("internal_price_retro")).isEqualTo(500L);
    }

    /** ④ 结算中心核销积分券 8000、执行后再按新价核销一张 9000 → points_voucher_settlement 17000；营销券 4000 不进任何公司。 */
    @Test
    void pointsVoucherCostToCenter() throws Exception {
        String entry = f.item(f.shop, "k6_" + s, "纪念品", 8000);
        f.pointsVoucher(f.shop, "k6_" + s, entry, 8000, f.today.minusDays(3), true);
        String later = f.pointsVoucher(f.shop, "k6_" + s, entry, 8000, f.today.minusDays(2), false);
        f.giftVoucher(f.shop, "k6_" + s, 4000, f.today.minusDays(2));
        f.run(f.reprice("k6_" + s, 9000));
        f.redeem(later, 9000, f.today);

        assertThat(cost(f.center).get("points_voucher_settlement")).isEqualTo(17_000L);
        assertThat(cost(f.platform).get("points_voucher_settlement")).isNull();
    }

    /** 第 531 条（BSM:1757「费用承担方必须锁定到具体法律主体」）：营销赠券核销记出资公司「营销赠券内部结算」，改价追溯的差额也记它，不混进积分兑换券那一项。 */
    @Test
    void giftVoucherCostToFundingEntity() throws Exception {
        f.item(f.shop, "k8_" + s, "纪念品", 4000);
        f.giftVoucher(f.shop, "k8_" + s, 4000, f.today.minusDays(3), f.platform);
        f.run(f.reprice("k8_" + s, 4500));

        assertThat(cost(f.platform)).containsEntry("gift_voucher_settlement", 4000L).containsEntry("internal_price_retro", 500L)
                .doesNotContainKey("points_voucher_settlement");
    }

    /** ⑧ 送酒 +1000、零元指定店 +600 → 执行月平台单预扣实付表一行 accrued 0、actual_paid 1600；有价的 600 不进；重跑不增行；冲回一杯后该行改 1100。 */
    @Test
    void giftPaidIntoVarianceLedger() throws Exception {
        String wine = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        String a = f.drink(f.bar, wine, 3000, day3);
        f.drink(f.bar, wine, 3000, day3.plusSeconds(600));
        String drinkApp = f.run(f.reprice("k1_" + s, 3500));
        String noodle = f.item(f.noodle, "k2_" + s, "牛肉面", 5000);
        f.exclusive(f.noodle, noodle, 5000, 5000L, day3);
        f.exclusive(f.noodle, noodle, 5000, null, day3.plusSeconds(600));
        String noodleApp = f.run(f.reprice("k2_" + s, 5600));

        assertThat(amounts.giftPaidByApplication(f.project, execMonth)).isEqualTo(Map.of(drinkApp, 1000L, noodleApp, 600L));
        markRangeFinal(jdbc, "project", f.project, execMonth.atDay(1), execMonth.atEndOfMonth());
        markRangeFinal(jdbc, "bar", f.bar, execMonth.atDay(1), execMonth.atEndOfMonth());
        String bill = settlement.settleMonth(f.project, execMonth);
        assertThat(paid(bill)).isEqualTo(Map.of(drinkApp, 1000L, noodleApp, 600L));
        settlement.settleMonth(f.project, execMonth);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pass_gift_cost_variance_ledger WHERE bill_id = ? AND retro_application_id IS NOT NULL",
                Integer.class, bill)).isEqualTo(2);

        reverse(a);
        settlement.settleMonth(f.project, execMonth);
        assertThat(paid(bill)).isEqualTo(Map.of(drinkApp, 500L, noodleApp, 600L));
    }

    /**
     * ⑧ 平台单（生产月结 SettlementMonthlyJob 只出平台单，settleMonth(null, 月)）：同上的送酒 +1000、零元指定店 +600 记进执行月平台单预扣实付表；
     * 冲回一杯后该申请回落 500。取数按 project_id = 空精确匹配时平台单一行不出，红。
     */
    @Test
    void giftPaidIntoPlatformBillVarianceLedger() throws Exception {
        String wine = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        String a = f.drink(f.bar, wine, 3000, day3);
        f.drink(f.bar, wine, 3000, day3.plusSeconds(600));
        String drinkApp = f.run(f.reprice("k1_" + s, 3500));
        String noodle = f.item(f.noodle, "k2_" + s, "牛肉面", 5000);
        f.exclusive(f.noodle, noodle, 5000, 5000L, day3);
        f.exclusive(f.noodle, noodle, 5000, null, day3.plusSeconds(600));
        String noodleApp = f.run(f.reprice("k2_" + s, 5600));
        allUnitsFinal(execMonth);

        String bill = settlement.settleMonth(null, execMonth);
        assertThat(paid(bill)).containsEntry(drinkApp, 1000L).containsEntry(noodleApp, 600L);
        reverse(a);
        settlement.settleMonth(null, execMonth);
        assertThat(paid(bill)).containsEntry(drinkApp, 500L).containsEntry(noodleApp, 600L);
    }

    /**
     * ① 酒吧小吃（指定本店）+400、引进参股游乐商户入场 +600、酒吧送酒 +1000 执行后，执行月正式分红单：酒吧多一行 revenue_ticket 400、收入合计 +400；
     * 游乐商户多一行 revenue_amusement 600、原 revenue_amusement 行不变；第十八批 DQ 段第 530 条（追-179「原单该进，登记另改；差额跟原单」）起送酒追溯
     * 1000 另起一行「通票送酒内部结算价追溯调整」、收入合计再 +1000，送酒原单在执行月时另起「通票送酒结算款」行；原月（与执行月不同时）分红单没有追溯行。
     */
    @Test
    void dividendLinesInExecutionMonth() throws Exception {
        snackRideAndDrink();
        RequestPostProcessor finance = new StaffRequestFixture(jdbc).staff("usr_ipr_fin_" + s, "platform_admin", null, null,
                "finance.dividend.manage", "finance.dividend.view");
        plan(f.bar, "ticket");
        plan(f.park, "amusement");
        String bar = statement(finance, f.bar, execMonth);
        String park = statement(finance, f.park, execMonth);

        String month = RetroText.month(origMonth);
        assertThat(lines(bar, "revenue_ticket")).contains("400|通票指定本店套餐的内部结算价追溯调整（所属 " + month + "）",
                "1000|通票送酒内部结算价追溯调整（所属 " + month + "）");
        long drink = drinkOriginal(execMonth);
        if (drink != 0L) {
            assertThat(lines(bar, "revenue_ticket")).anyMatch(l -> l.startsWith(drink + "|通票送酒结算款"));
        }
        assertThat(revenue(bar)).isEqualTo(400L + 1000L + settledTicket(bar));
        long settled = jdbc.queryForObject("SELECT COALESCE(SUM(amount_cent), 0) FROM amusement_domain_settlement_lines WHERE provider_merchant_id = ?"
                + " AND business_date BETWEEN ? AND ?", Long.class, f.park, execMonth.atDay(1), execMonth.atEndOfMonth());
        assertThat(lines(park, "revenue_amusement")).hasSize(2).contains("600|游乐入场内部结算价追溯调整（所属 " + month + "）")
                .anyMatch(l -> l.startsWith(settled + "|游乐域内结算收入"));
        assertThat(revenue(park)).isEqualTo(settled + 600L);
        if (!origMonth.equals(execMonth)) {
            assertThat(lines(statement(finance, f.bar, origMonth), "revenue_ticket")).noneMatch(l -> l.contains("内部结算价追溯"));
            assertThat(lines(statement(finance, f.park, origMonth), "revenue_amusement")).noneMatch(l -> l.contains("内部结算价追溯"));
        }
    }

    /**
     * ② 同①的数据：酒吧经营主体执行月 ticket 收入多一条 400、引进参股游乐商户主体 game 多一条 600，写所属原月；第十八批 DQ 段第 530 条（追-179）起送酒追溯
     * 1000 记 spv_service 一条、写所属原月，送酒原单在执行月时另记 spv_service「通票送酒结算款」，收入成本利润的 spv_service 项带这条追溯说明（第十八批
     * DQ 段第 711 条，JDQ2-24）；原月收入没有追溯这几条。
     */
    @Test
    void incomeItemsInExecutionMonth() throws Exception {
        snackRideAndDrink();
        String barCo = entity("酒吧经营公司");
        String parkCo = entity("碰碰车经营公司");
        jdbc.update("UPDATE merchants SET business_entity_id = ? WHERE id = ?", barCo, f.bar);
        jdbc.update("UPDATE merchants SET business_entity_id = ? WHERE id = ?", parkCo, f.park);
        jdbc.update("INSERT INTO amusement_projects (id, project_name, capacity, open_status, merchant_id, created_at, updated_at)"
                + " VALUES (?, '引进碰碰车', 10, 'open', ?, now(), now())", "ap_ipr_" + s, f.park);
        monthReady(execMonth);

        String month = RetroText.month(origMonth);
        assertThat(income(barCo, execMonth)).contains("ticket|400|天台酒吧：通票指定本店套餐内部结算价追溯调整（所属 " + month + "）",
                "spv_service|1000|天台酒吧：通票送酒内部结算价追溯调整（所属 " + month + "）");
        long drink = drinkOriginal(execMonth);
        if (drink != 0L) {
            assertThat(income(barCo, execMonth)).contains("spv_service|" + drink + "|天台酒吧：通票送酒结算款");
        }
        assertThat(profits.profit(barCo, execMonth, execMonth).revenueItems()).filteredOn(r -> r.incomeType().equals("spv_service"))
                .singleElement().satisfies(r -> assertThat(r.note()).contains("天台酒吧：通票送酒内部结算价追溯调整（所属 " + month + "）"));
        assertThat(income(parkCo, execMonth)).contains("game|600|碰碰车：游乐入场内部结算价追溯调整（所属 " + month + "）");
        if (!origMonth.equals(execMonth)) {
            monthReady(origMonth);
            assertThat(income(barCo, origMonth)).noneMatch(i -> i.contains("内部结算价追溯"));
            assertThat(income(parkCo, origMonth)).noneMatch(i -> i.contains("内部结算价追溯"));
        }
    }

    /** ⑤ 送酒退 400 执行（原月该组已开 3000）→ pds 组应开 2600、列入已超开；冲回那笔退 → 回 3000、不再超开（追-63）。 */
    @Test
    void invoiceDrinkPendingRedReversal() throws Exception {
        String wine = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        String a = f.drink(f.bar, wine, 3000, day3);
        String period = origMonth.toString();
        jdbc.update("UPDATE ar_ap_items SET accounting_period = ? WHERE id = ?", period, "arap_ipr_d_" + a);
        payInFull("arap_ipr_d_" + a);
        String key = jdbc.queryForObject("SELECT 'pds:' || md5(concat(CAST(? AS text), '|', CAST(? AS text)))", String.class, f.bar, period);
        issued(key, 3000);
        assertThat(due(key)).isEqualTo(3000L);

        f.run(f.reprice("k1_" + s, 2600));
        assertThat(due(key)).isEqualTo(2600L);
        assertThat(overIssued()).containsExactly("2600|3000");

        reverse(a);
        assertThat(due(key)).isEqualTo(3000L);
        assertThat(overIssued()).isEmpty();
    }

    /**
     * ⑤ 补偿 3000→2700（游乐公司决定的补偿）：cpf 组应开 2700；酒吧小吃（指定本店）2000→1600：原月单该店专属直付应开 1600；各冲回后回原额。
     * 第十八批 DN 段第 505 条 505-R1 ⑤（追-160「差额等原单一起」；BSM:1750「开票金额≤已收−已退−已开」）：积分兑换券 8000→7000 的追溯追收扣在核销营业月的
     * pvc 原组——对店应付没付时应开 0，付清后＝8000 减已执行的追溯追收 1000＝7000。修前没有 pvc 组：取组断言即红。
     */
    @Test
    void invoiceCompensationAndExclusiveAndOthersStayOut() throws Exception {
        String period = origMonth.toString();
        String ride = f.item(f.park, "k4_" + s, "碰碰车", 3000);
        String comp = f.compensation(f.park, ride, 3000, f.amusementCo, day3);
        jdbc.update("UPDATE ar_ap_items SET accounting_period = ? WHERE source_type = 'compensation_fulfillment' AND source_id = ?", period, comp);
        payInFull(jdbc.queryForObject("SELECT payable_item_id FROM amusement_compensation_fulfillments WHERE id = ?", String.class, comp));
        String cpf = jdbc.queryForObject("SELECT 'cpf:' || md5(concat(CAST(? AS text), '|', CAST(? AS text), '|', CAST(? AS text), '|', CAST(? AS text)))",
                String.class, f.project, f.park, f.amusementCo, period);
        String snack = f.item(f.bar, "k3_" + s, "小吃拼盘", 2000);
        String v = f.exclusive(f.bar, snack, 2000, 2000L, day3);
        String bill = "sb_ipr_inv_" + s;
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, comp_service_fee_exclusive_cent, distribution_method, status)"
                + " VALUES (?, ?, ?, ?, 0, 'by_rank_tier', 'confirmed')", bill, f.project, origMonth.atDay(1), origMonth.atEndOfMonth());
        jdbc.update("INSERT INTO settlement_items (id, bill_id, merchant_id, distribution_method, calculated_amount_cent, final_amount_cent, status)"
                + " VALUES (?, ?, ?, 'exclusive_full', 2000, 2000, 'draft')", "si_ipr_" + s, bill, f.bar);
        PostedPayableFixture.paidBill(jdbc, bill);   // 第十八批 EH 段第 705 条 705-R1：清单按台账账面与已付取小
        assertThat(due(cpf)).isEqualTo(3000L);
        assertThat(share(bill)).isEqualTo(2000L);

        f.run(f.reprice("k4_" + s, 2700));
        f.run(f.reprice("k3_" + s, 1600));
        assertThat(due(cpf)).isEqualTo(2700L);
        assertThat(share(bill)).isEqualTo(1600L);

        String horse = f.item(f.park, "k5_" + s, "旋转木马", 3000);
        f.amusement(f.park, horse, 3000, f.today.minusDays(3));
        String gift = f.item(f.shop, "k6_" + s, "纪念品", 8000);
        String voucher = f.pointsVoucher(f.shop, "k6_" + s, gift, 8000, f.today.minusDays(3), true);
        f.run(f.reprice("k5_" + s, 2500));
        f.run(f.reprice("k6_" + s, 7000));
        String pvc = pvc(f.shop, f.center, period);
        assertThat(groups()).as("对店应付没付：应开 0").contains(pvc + "|0");
        payInFull("arap_ipr_v_" + voucher);
        assertThat(due(pvc)).as("付清后＝8000 减已执行的追溯追收 1000").isEqualTo(7000L);

        reverse(jdbc.queryForObject("SELECT verification_id FROM amusement_compensation_fulfillments WHERE id = ?", String.class, comp));
        reverse(v);
        assertThat(due(cpf)).isEqualTo(3000L);
        assertThat(share(bill)).isEqualTo(2000L);
    }

    /**
     * ⑥ 送酒 +500、面馆零元与有价指定店套餐各 +600 执行前后：原月 aggregateInternalPriceByProvider、aggregateGiftPaid、原月结算单分账明细与份额行、
     * 通票池快照（预扣，追-139）逐分相同——追溯行 source_id 若写成核销编号就会被联进赠付实付，红。
     */
    @Test
    void originalFiguresUntouched() throws Exception {
        String wine = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        fact(f.drink(f.bar, wine, 3000, day3), 0L, null, null);
        String noodle = f.item(f.noodle, "k2_" + s, "牛肉面", 5000);
        fact(f.verification(f.noodle, noodle, 5000, day3, f.noodle), 5000L, f.noodle, null);
        fact(f.verification(f.noodle, noodle, 5000, day3.plusSeconds(600), f.noodle), 5000L, f.noodle, 5000L);
        monthFinal(origMonth);
        monthFinal(execMonth);
        String bill = settlement.settleMonth(f.project, origMonth);
        String before = figures(bill);
        assertThat(before).contains("businessFormat=bar, paidCent=3000", "businessFormat=catering, paidCent=5000");

        f.run(f.reprice("k1_" + s, 3500));
        f.run(f.reprice("k2_" + s, 5600));
        assertThat(settlement.settleMonth(f.project, origMonth)).isEqualTo(bill);
        assertThat(figures(bill)).isEqualTo(before);
    }

    /**
     * ⑦ 送酒两杯 +1000、面馆指定店套餐 +1200（其中零元 600）执行后：执行月单 internal_price_retro_by_provider 天台酒吧送酒 1000、面馆指定店套餐 1200；
     * 原月单 internal_price_retro_of_this_bill 两条指向执行月的两份申请；原 internal_price_by_provider 逐分相同；冲回一杯后执行月单酒吧那行回落 500。
     */
    @Test
    void reviewShowsRetroByProviderAndOnOriginalBill() throws Exception {
        String wine = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        String a = f.drink(f.bar, wine, 3000, day3);
        f.drink(f.bar, wine, 3000, day3.plusSeconds(600));
        String noodle = f.item(f.noodle, "k2_" + s, "牛肉面", 5000);
        f.exclusive(f.noodle, noodle, 5000, 5000L, day3);
        f.exclusive(f.noodle, noodle, 5000, null, day3.plusSeconds(600));
        monthFinal(origMonth);
        monthFinal(execMonth);
        String origBill = settlement.settleMonth(f.project, origMonth);
        JsonNode before = review(origBill).path("internal_price_by_provider");
        String drinkApp = f.run(f.reprice("k1_" + s, 3500));
        String noodleApp = f.run(f.reprice("k2_" + s, 5600));
        String execBill = settlement.settleMonth(f.project, execMonth);

        assertThat(rows(review(execBill).path("internal_price_retro_by_provider"), "merchant_id", "gift_drink_retro_cent", "exclusive_item_retro_cent"))
                .containsExactlyInAnyOrder(f.bar + "|1000|0", f.noodle + "|0|1200");
        assertThat(rows(review(origBill).path("internal_price_retro_of_this_bill"), "application_id", "bill_month", "merchant_id", "impact_cent"))
                .containsExactlyInAnyOrder(drinkApp + "|" + execMonth + "|" + f.bar + "|1000", noodleApp + "|" + execMonth + "|" + f.noodle + "|1200");
        assertThat(review(origBill).path("internal_price_by_provider")).isEqualTo(before);

        reverse(a);
        assertThat(rows(review(execBill).path("internal_price_retro_by_provider"), "merchant_id", "gift_drink_retro_cent", "exclusive_item_retro_cent"))
                .containsExactlyInAnyOrder(f.bar + "|500|0", f.noodle + "|0|1200");
    }

    // ---------- 夹具 ----------

    /** ①② 共用：酒吧小吃（指定本店、有价）2000→2400 一份、碰碰车入场 3000→3600 一次、送酒 3000→3500 两杯，三份申请各自执行。 */
    private void snackRideAndDrink() throws Exception {
        String snack = f.item(f.bar, "k3_" + s, "小吃拼盘", 2000);
        f.exclusive(f.bar, snack, 2000, 2000L, day3);
        f.run(f.reprice("k3_" + s, 2400));
        String ride = f.item(f.park, "k4_" + s, "碰碰车", 3000);
        f.amusement(f.park, ride, 3000, f.today.minusDays(3));
        f.run(f.reprice("k4_" + s, 3600));
        String wine = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        f.drink(f.bar, wine, 3000, day3);
        f.drink(f.bar, wine, 3000, day3.plusSeconds(600));
        f.run(f.reprice("k1_" + s, 3500));
    }

    /** 该月整月各店五类标最终（酒吧查本店、其余查综合体）。 */
    private void monthFinal(YearMonth m) {
        markRangeFinal(jdbc, "project", f.project, m.atDay(1), m.atEndOfMonth());
        markRangeFinal(jdbc, "bar", f.bar, m.atDay(1), m.atEndOfMonth());
    }

    /** 整月标最终，另补一张该月已确认的空票务分账单（分红正式单、主体收入都要求当月分账已确认）。 */
    private void monthReady(YearMonth m) {
        monthFinal(m);
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed')"
                + " ON CONFLICT DO NOTHING", "sb_ipr_" + m + "_" + s, f.project, m.atDay(1), m.atEndOfMonth());
    }

    /** 月度方案（已生效），收入域 domains；经营主体各月税费登记已生效（裁决 42）。 */
    private void plan(String merchant, String domains) {
        EntityTaxFixture.taxDeclaredForAllMonths(jdbc, merchant);
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, platform_share_bps, period_type, revenue_domains,"
                + " include_inventory_cost, status, payout_pay_slot, effective_from, reason, period_min_months, period_max_months, principal_type,"
                + " arrears_offset_enabled, platform_share_min_bps, platform_share_max_bps) VALUES (?, ?, 'usr_ipr_principal', 6000, 'monthly', ?, TRUE,"
                + " 'active', 1, DATE '2000-01-01', '工商登记持股比例', 1, 12, 'individual', FALSE, 5000, 9000)", "divp_ipr_" + merchant, merchant, domains);
    }

    /** 分红页期间作业「正式单」的真实请求（蛇形键），返回单号；有跳过即失败并带原因。 */
    private String statement(RequestPostProcessor finance, String merchant, YearMonth month) throws Exception {
        monthReady(month);
        JsonNode data = f.read(mockMvc.perform(post("/api/v1/finance/dividends/statements/compute").with(finance).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"ipr-div-" + merchant + "-" + month + "\",\"period_label\":\"" + month
                                + "\",\"kind\":\"official\",\"merchant_id\":\"" + merchant + "\"}"))
                .andExpect(status().isOk())).path("data");
        assertThat(data.path("computed")).as(data.toString()).hasSize(1);
        return data.path("computed").get(0).path("id").asText();
    }

    private List<String> lines(String statement, String type) {
        return jdbc.queryForList("SELECT amount_cent || '|' || detail FROM dividend_statement_lines WHERE statement_id = ? AND line_type = ?",
                String.class, statement, type);
    }

    private long revenue(String statement) {
        return jdbc.queryForObject("SELECT revenue_cent FROM dividend_statements WHERE id = ?", Long.class, statement);
    }

    /** 分红单上除内部结算价追溯外的 revenue_ticket 各行合计（已核销门票结算额与门票追溯，本夹具都是 0；送酒原单）。 */
    private long settledTicket(String statement) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(amount_cent), 0) FROM dividend_statement_lines WHERE statement_id = ? AND line_type = 'revenue_ticket'"
                + " AND detail NOT LIKE '%内部结算价追溯%'", Long.class, statement);
    }

    /** 夹具送酒原应付（InternalPriceRetroFixture.drink，台账所属月取当天）落在该月的合计；追溯台账行不在内。 */
    private long drinkOriginal(YearMonth month) {
        return jdbc.queryForObject("SELECT COALESCE(SUM(amount_cent), 0) FROM ar_ap_items WHERE id LIKE 'arap_ipr_d_%' AND counterparty_id = ?"
                + " AND accounting_period = ?", Long.class, f.bar, month.toString());
    }

    private String entity(String name) {
        String id = "be_ipr_" + name.length() + "_" + s;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", id, name + s);
        return id;
    }

    private List<String> income(String entity, YearMonth month) {
        return incomes.income(entity, month).stream().map(i -> i.incomeType() + "|" + i.amountCent() + "|" + i.source()).toList();
    }

    /**
     * 第十八批 DN 段第 617 条 617-R1 ④（BSM:1750「开票金额≤已收−已退−已开」；改-6）：台账组应开额按账面与已收取小，先经真实登记付款付清该应付
     * （POST /api/v1/finance/ar-ap-items/{id}/payments；出款前置已通过的付款确认，夹具），原期望值不变。
     */
    private void payInFull(String payableId) throws Exception {
        com.complex.platform.support.PaymentConfirmationFixture.approvedArAp(jdbc, payableId);
        long cent = jdbc.queryForObject("SELECT unpaid_amount_cent FROM ar_ap_items WHERE id = ?", Long.class, payableId);
        // 第十八批 DN 段第 505 条：同一用例可付多笔，经办人与请求编号逐笔不同。
        int n = ++pays;
        RequestPostProcessor finance = new StaffRequestFixture(jdbc).staff("usr_ipr_pay_" + n + "_" + s, "platform_admin", null, null,
                "finance.payment.register", "finance.ar_ap.view");
        mockMvc.perform(post("/api/v1/finance/ar-ap-items/" + payableId + "/payments").with(finance).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"ipr-pay-" + n + "-" + s + "\",\"amount_cent\":" + cent
                                + ",\"payment_method\":\"bank_transfer\",\"bank_flow_ref\":\"FLOW-IPR-" + n + "-" + s + "\"}"))
                .andExpect(status().isOk());
    }

    /** 原月该台账组已开票（占额）。 */
    private void issued(String groupKey, long cent) {
        jdbc.update("INSERT INTO settlement_invoice_items (id, project_id, period_start, period_end, income_type, subject_name, invoice_item_name,"
                + " amount_cent, status, ledger_source, ledger_group_key) VALUES (?, ?, ?, ?, 'ticket', ?, '酒水', ?, 'issued', 'pass_drink_settlement', ?)",
                "sii_ipr_" + s, f.project, origMonth.atDay(1), origMonth.atEndOfMonth(), "ipr_" + s, cent, groupKey);
    }

    private long due(String groupKey) {
        return jdbc.queryForObject("SELECT due_cent FROM (" + JdbcLedgerInvoiceRepository.GROUPS_SQL + ") g WHERE g.group_key = ?", Long.class, groupKey);
    }

    /** 本用例已开票的那行在已超开清单里的「应开|已开」。 */
    private List<String> overIssued() {
        return invoices.listOverIssued(f.project, origMonth.atDay(1), null).stream().filter(r -> ("ipr_" + s).equals(r.subjectName()))
                .map(r -> r.dueAmountCent() + "|" + r.openAmountCent()).toList();
    }

    private long share(String bill) {
        return invoices.listMerchantShares(bill).stream().filter(x -> x.settlementItemId().equals("si_ipr_" + s)).findFirst().orElseThrow()
                .finalAmountCent();
    }

    /** 第十八批 DN 段第 505 条：内部价券核销原组的组键（综合体、店、出钱公司、核销营业月）。 */
    private String pvc(String merchant, String payer, String period) {
        return jdbc.queryForObject("SELECT 'pvc:' || md5(concat(CAST(? AS text), '|', CAST(? AS text), '|', CAST(? AS text), '|', CAST(? AS text)))",
                String.class, f.project, merchant, payer, period);
    }

    /** 本综合体各台账来源月度组「组键|应开额」。 */
    private List<String> groups() {
        return jdbc.queryForList("SELECT g.group_key || '|' || g.due_cent FROM (" + JdbcLedgerInvoiceRepository.GROUPS_SQL + ") g WHERE g.project_id = ?"
                + " ORDER BY 1", String.class, f.project);
    }

    /**
     * 核销的结算事实行（verification_settled，带核销编号与票种，同生产）：送酒（exclusive 空）供 aggregateGiftPaid 第一支联送酒应付；指定本店套餐
     * （ST-VS-核销号，share 空＝零元）供第二支与内部结算价追溯取单。
     */
    private void fact(String v, long amount, String exclusive, Long share) {
        jdbc.update("""
                INSERT INTO settlement_transactions (id, transaction_no, transaction_type, verification_id, entitlement_id, entitlement_type, verified_count,
                    total_times, allocated_revenue_cent, verified_amount_cent, beneficiary_type, merchant_id, project_id, settlement_status,
                    entitlement_valid_to, exclusive_merchant_id, domain_share_cent, ticket_type_id, business_at, created_at, updated_at)
                SELECT ?, ?, 'verification_settled', t.id, e.id, 'meal', 1, 1, ?, ?, 'merchant', t.merchant_id, ?, 'posted', e.valid_to, ?, ?,
                       e.ticket_type_id, t.created_at, t.created_at, t.created_at
                  FROM ticket_verifications t JOIN issued_entitlements e ON e.id = t.entitlement_id WHERE t.id = ?""", "st_ipr_f_" + v,
                (exclusive == null ? "ST-VD-" : "ST-VS-") + v, amount, amount, f.project, exclusive, share, v);
    }

    /** 原月的原单取数：按提供方内部结算价权益、赠付实付、分账明细、份额行、通票池快照。 */
    private String figures(String bill) {
        Instant[] w = settlement.monthWindow(f.project, origMonth);
        return bills.aggregateInternalPriceByProvider(f.project, w[0], w[1]) + "\n" + bills.aggregateGiftPaid(f.project, w[0], w[1], null)
                + "\n" + jdbc.queryForList("SELECT (to_jsonb(i) - 'id' - 'created_at' - 'updated_at')::text FROM settlement_items i WHERE i.bill_id = ?"
                        + " ORDER BY i.merchant_id, i.distribution_method", String.class, bill)
                + "\n" + jdbc.queryForList("SELECT (to_jsonb(x) - 'created_at' - 'updated_at')::text FROM settlement_bill_format_shares x WHERE x.bill_id = ?"
                        + " ORDER BY x.business_format", String.class, bill)
                + "\n" + jdbc.queryForList("SELECT to_jsonb(p)::text FROM pass_pool_snapshots p WHERE p.project_id = ? ORDER BY p.ticket_instance_id",
                        String.class, f.project);
    }

    private JsonNode review(String bill) throws Exception {
        return f.read(mockMvc.perform(get("/api/v1/settlement/bills/" + bill + "/review").with(InternalPriceRetroFixture.master()))
                .andExpect(status().isOk())).path("data");
    }

    private static List<String> rows(JsonNode array, String... fields) {
        List<String> out = new ArrayList<>();
        array.forEach(row -> {
            List<String> values = new ArrayList<>();
            for (String field : fields) {
                values.add(row.path(field).asText());
            }
            out.add(String.join("|", values));
        });
        return out;
    }


    /** 主体收入按月要求当月票务分账已确认（EntityIncomeService.income），这里每月补一张空的已确认单。 */
    private Map<String, Long> cost(String entity) {
        for (YearMonth m = YearMonth.from(f.from); !m.isAfter(execMonth); m = m.plusMonths(1)) {
            jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed')"
                    + " ON CONFLICT DO NOTHING", "sb_ipr_" + m + "_" + s, f.project, m.atDay(1), m.atEndOfMonth());
        }
        return profits.profit(entity, YearMonth.from(f.from), execMonth).costItems().stream()
                .collect(Collectors.toMap(EntityProfitService.CostItem::costType, EntityProfitService.CostItem::amountCent));
    }

    private String note(String entity) {
        return profits.profit(entity, YearMonth.from(f.from), execMonth).costItems().stream()
                .filter(c -> c.costType().equals("internal_price_retro")).findFirst().orElseThrow().note();
    }

    private Map<String, Long> paid(String bill) {
        return jdbc.query("SELECT retro_application_id, SUM(actual_paid_cent), SUM(accrued_cost_cent) FROM pass_gift_cost_variance_ledger"
                + " WHERE bill_id = ? AND retro_application_id IS NOT NULL GROUP BY 1", rs -> {
            Map<String, Long> out = new java.util.HashMap<>();
            while (rs.next()) {
                assertThat(rs.getLong(3)).isZero();
                out.put(rs.getString(1), rs.getLong(2));
            }
            return out;
        }, bill);
    }

    /** 平台单查全部酒吧与启用综合体（FinanceService.nonFinalDaysAllUnits）：本事务里把它们该月逐日五类全标最终，随事务回滚。 */
    private void allUnitsFinal(YearMonth month) {
        String units = "SELECT 'bar' AS t, id FROM merchants WHERE merchant_type = 'bar' UNION ALL SELECT 'project', id FROM projects WHERE status = 'active'";
        jdbc.update("INSERT INTO finance_daily_closes (id, business_date, scope_type, scope_id, status, created_at)"
                + " SELECT 'dcfx_' || md5(u.t || '|' || u.id || '|' || (CAST(? AS date) + i)), CAST(? AS date) + i, u.t, u.id, 'pending_confirm', now()"
                + " FROM (" + units + ") u, generate_series(0, ?) i ON CONFLICT (business_date, scope_type, scope_id) DO NOTHING",
                month.atDay(1), month.atDay(1), month.lengthOfMonth() - 1);
        jdbc.update("INSERT INTO finance_daily_close_final_marks (daily_close_id, category, marked_at) SELECT c.id, k, now()"
                + " FROM finance_daily_closes c JOIN (" + units + ") u ON u.t = c.scope_type AND u.id = c.scope_id"
                + " CROSS JOIN unnest(string_to_array(?, ',')) k WHERE c.business_date BETWEEN ? AND ? ON CONFLICT DO NOTHING",
                String.join(",", com.complex.platform.support.DailyCloseFixture.FINAL_MARK_CATEGORIES), month.atDay(1), month.atEndOfMonth());
    }

    private void reverse(String verification) {
        jdbc.update("UPDATE ticket_verifications SET reversed_at = COALESCE(reversed_at, now()) WHERE id = ?", verification);
        String ent = jdbc.queryForObject("SELECT entitlement_id FROM ticket_verifications WHERE id = ?", String.class, verification);
        posting.onReversed(new VerificationReversedEvent(verification, "rev_" + verification, ent, null, null, 1));
    }
}
