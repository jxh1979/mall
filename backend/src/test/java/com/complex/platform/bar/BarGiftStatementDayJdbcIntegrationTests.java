package com.complex.platform.bar;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

import com.complex.platform.common.LocalZone;
import com.complex.platform.finance.FinanceVoucherService;
import com.complex.platform.finance.MerchantFeePostings;
import com.complex.platform.settlement.SettlementPostingService;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.TestSecurityActors;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

/** 第 839、848 条：赠饮和内部价券核销时只挂账，出账日由每日出账排。同店同月的分账与赠饮同一天出账。夹具规则为次月 1 日出账。 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class BarGiftStatementDayJdbcIntegrationTests {

    @Autowired private BarReceivableLedgerService giftLedger;
    @Autowired private FinanceVoucherService voucherLedger;
    @Autowired private SettlementPostingService postingService;
    @Autowired private MerchantFeePostings dailyPostings;
    @Autowired private JdbcTemplate jdbc;

    @BeforeEach
    void seed() {
        InternalPayDayFixtures.seed(jdbc);
        TestSecurityActors.asPlatformAdmin();
    }

    @AfterEach
    void signOut() {
        TestSecurityActors.clear();
    }

    /** 次年日历还没录，赠饮、赠饮撤销、内部价券照常挂账。日历补上后，下一轮每日出账排好日子，再跑不改。 */
    @Test
    void redemptionBooksWithoutNextYearsCalendarAndTheDailyPostingSchedulesItLater() {
        jdbc.update("DELETE FROM ticket_points_calendar_days WHERE calendar_date>?", LocalDate.now(LocalZone.ID));
        String shop = shop("缺日历酒吧");
        String verification = "ver_" + System.nanoTime();
        List<String> items = new ArrayList<>();
        assertThatCode(() -> {
            items.add(giftLedger.createPayableForGiftSettlement(verification, shop, 3_000));
            items.add(giftLedger.reverseGiftSettlementPayable(verification, shop, 3_000));
            items.add(voucherLedger.createPartnerVoucherPayable(shop, 2_000, "red_" + System.nanoTime(), Instant.now()));
        }).as("核销不依赖次年日历").doesNotThrowAnyException();
        assertThat(items).hasSize(3).allSatisfy(id -> assertThat(schedule(id)).isNull());

        LocalDate first = statementDay(items.getFirst());
        runDailyPosting(first);
        assertThat(items).as("日历还没补上").allSatisfy(id -> assertThat(schedule(id)).isNull());
        InternalPayDayFixtures.allWorking(jdbc, first, first.plusDays(60));
        runDailyPosting(first.plusDays(1));
        assertThat(items).allSatisfy(id -> {
            assertThat(schedule(id)).as("同店同月的几笔同一轮全部排上").isNotNull();
            assertThat(schedule(id).visible()).isEqualTo(first.plusDays(1));
            assertThat(schedule(id).due()).isAfterOrEqualTo(schedule(id).deadline());
        });
        List<Scheduled> scheduled = items.stream().map(this::schedule).toList();
        runDailyPosting(first.plusDays(2));
        assertThat(items.stream().map(this::schedule).toList()).isEqualTo(scheduled);
    }

    /** 真实挂赠饮、真实过账分账。同店同月谁先定下出账日，另一笔就跟着，期间改规则也不拆开。没有在先单据的店用新规则。 */
    @Test
    void realGiftAndDistributionOfOneShopKeepOneStatementDay() {
        String distributedFirst = shop("先过分账酒吧");
        String giftFirst = shop("先排赠饮酒吧");
        String onlyDistribution = shop("只有分账酒吧");
        String gift1 = giftLedger.createPayableForGiftSettlement("ver_a_" + System.nanoTime(), distributedFirst, 3_000);
        String gift2 = giftLedger.createPayableForGiftSettlement("ver_b_" + System.nanoTime(), giftFirst, 3_000);
        LocalDate first = statementDay(gift1);

        String distribution1 = postDistribution(distributedFirst, first.minusMonths(1));
        distributionStatementDay(3);
        runDailyPosting(first);
        assertThat(schedule(gift1)).as("分账已定 1 日，赠饮跟着 1 日").isNotNull();
        assertThat(schedule(gift1).visible()).isEqualTo(schedule(distribution1).visible()).isEqualTo(first);
        assertThat(schedule(gift1).deadline()).isEqualTo(schedule(distribution1).deadline());
        assertThat(schedule(gift2)).as("没有在先单据，按新规则 3 日").isNull();

        runDailyPosting(first.plusDays(2));
        distributionStatementDay(6);
        String distribution2 = postDistribution(giftFirst, first.minusMonths(1));
        assertThat(schedule(distribution2).visible()).as("赠饮已定 3 日，分账跟着 3 日").isEqualTo(schedule(gift2).visible())
                .isEqualTo(first.plusDays(2));
        assertThat(schedule(distribution2).deadline()).isEqualTo(schedule(gift2).deadline());
        assertThat(schedule(postDistribution(onlyDistribution, first.minusMonths(1))).visible()).isEqualTo(first.plusDays(5));
    }

    private record Scheduled(LocalDate visible, LocalDate deadline, LocalDate due) {
    }

    /** 固化排期。到期日和排期行须同有同无。 */
    private Scheduled schedule(String item) {
        return jdbc.query("""
                SELECT a.due_date, s.visible_at, s.objection_deadline, s.scheduled_due_date
                  FROM ar_ap_items a LEFT JOIN internal_payable_schedules s ON s.ar_ap_item_id=a.id WHERE a.id=?
                """, (rs, n) -> {
            assertThat(rs.getObject(1, LocalDate.class)).isEqualTo(rs.getObject(4, LocalDate.class));
            return rs.getTimestamp(2) == null ? null : new Scheduled(rs.getTimestamp(2).toInstant().atZone(LocalZone.ID).toLocalDate(),
                    rs.getObject(3, LocalDate.class), rs.getObject(4, LocalDate.class));
        }, item).getFirst();
    }

    /** 月份取挂账的营业月。 */
    private LocalDate statementDay(String item) {
        return YearMonth.parse(jdbc.queryForObject("SELECT accounting_period FROM ar_ap_items WHERE id=?", String.class, item))
                .plusMonths(1).atDay(1);
    }

    /** 真实时钟带纳秒，写库进位到微秒后比原时刻晚。 */
    private void runDailyPosting(LocalDate day) {
        dailyPostings.issueDue(day.atTime(8, 0, 0, 1_500).atZone(LocalZone.ID).toInstant());
    }

    /** 每家店各在自己的项目里，结算单按项目与账期只能一张。 */
    private String shop(String name) {
        String id = "shop_" + System.nanoTime();
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex',?,'active',now(),now())",
                "p_" + id, name + "项目");
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,status,project_id,created_at,updated_at) VALUES(?,?,'bar','active',?,now(),now())",
                id, name, "p_" + id);
        return id;
    }

    private String postDistribution(String shop, LocalDate month) {
        String bill = "sb_" + System.nanoTime();
        jdbc.update("""
                INSERT INTO settlement_bills (id, project_id, period_start, period_end, ticket_revenue_cent, available_pool_cent,
                    distributed_cent, distribution_method, status)
                VALUES (?, ?, ?, ?, 5000, 5000, 5000, 'by_rank_tier', 'confirmed')
                """, bill, "p_" + shop, month, month.plusMonths(1).minusDays(1));
        jdbc.update("""
                INSERT INTO settlement_items (id, bill_id, merchant_id, distribution_method, calculated_amount_cent,
                    final_amount_cent, status) VALUES (?, ?, ?, 'by_rank_tier', 5000, 5000, 'draft')
                """, "si_" + bill, bill, shop);
        postingService.postBill(bill);
        return jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE source_id=? AND source_type='ticket_distribution'", String.class,
                "si_" + bill);
    }

    /** 财务改通票分账出账日，立即生效。 */
    private void distributionStatementDay(int day) {
        jdbc.update("""
                INSERT INTO internal_pay_day_rules (id, kind, route, statement_day, pay_slot, effective_from, status, reason,
                    submitted_by, decided_by, decided_at)
                VALUES (?, 'route', 'ticket_distribution', ?, 1, ?, 'approved', '期间改规则', 'fin_a', 'fin_b', now())
                """, "ipdr_t_" + System.nanoTime(), day, LocalDate.of(2001, 1, day));
    }
}
