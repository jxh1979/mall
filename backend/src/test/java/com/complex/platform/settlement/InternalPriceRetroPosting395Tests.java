package com.complex.platform.settlement;

// 文件版本：V0.03

import static com.complex.platform.settlement.InternalPriceRetroFixture.at;
import static com.complex.platform.settlement.InternalPriceRetroFixture.master;
import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 DH 段第 395 条 E1P-R5（追-52、追-53、追-54、追-144、追-157、追-158、追-161、追-175、追-176、追-181、追-182）：内部结算价追溯入账——
 * 每份申请每店每种单每家出钱公司补一条、退一条；钱由原来谁出就谁出；城市项目公司代付层；送酒、券、指定店套餐、游乐、补偿
 * 均走追溯补退规则并写固化行（第 636 条）；成本按承担公司记。旧码提交 400，红。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class InternalPriceRetroPosting395Tests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private PlatformTransactionManager transactions;
    @Autowired private AmusementDomainSettlementJob amusementJob;

    private InternalPriceRetroFixture f;
    private String s;
    private Instant day3;

    @BeforeEach
    void seed() throws Exception {
        f = new InternalPriceRetroFixture(jdbc, mockMvc, businessDays);
        s = f.s;
        day3 = at(f.today.minusDays(3), 14);
        f.allFinal();
    }

    @AfterEach
    void clear() {
        SecurityContextHolder.clearContext();
    }

    /** ① 酒吧两杯 3000→3500：一条应付 1000（酒吧、款项名、按追溯补退固化到期日、会计月＝执行月、原月）；两笔同指这一行；成本记娱乐平台公司（★追-161）。 */
    @Test
    void giftDrinkMerged() throws Exception {
        String entry = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        String a = f.drink(f.bar, entry, 3000, day3);
        String b = f.drink(f.bar, entry, 3000, day3.plusSeconds(600));
        String id = f.run(f.reprice("k1_" + s, 3500));

        assertThat(f.ledger(id)).containsExactly("payable|pass_drink_settlement|1000|" + f.bar);
        String item = itemOf(id, "pass_drink_settlement");
        LocalDate execDay = businessDays.merchantBusinessDate(f.project, f.bar, Instant.now());
        LocalDate due = jdbc.queryForObject("SELECT scheduled_due_date FROM internal_payable_schedules WHERE ar_ap_item_id=?",
                LocalDate.class, item);
        assertThat(jdbc.queryForObject("SELECT merchant_id || '|' || display_label || '|' || due_date || '|' || accounting_period FROM ar_ap_items"
                + " WHERE id = ?", String.class, item)).isEqualTo(f.bar + "|通票送酒（内部结算价追溯补付）|" + due + "|" + YearMonth.from(execDay));
        assertThat(schedules(item)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT array_to_string(original_months, ',') FROM settlement_config_retro_ledger WHERE ar_ap_item_id = ?",
                String.class, item)).isEqualTo(YearMonth.from(f.today.minusDays(3)).toString());
        assertThat(jdbc.queryForList("SELECT DISTINCT adjustment_ref FROM settlement_config_retro_items WHERE application_id = ? AND phase = 'executed'"
                + " AND document_id IN (?, ?)", String.class, id, a, b)).containsExactly(item);
        assertThat(costs(item)).containsExactly(f.platform + "|1000");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE source_id IN (?, ?) AND amount_cent = 3000", Integer.class, a, b))
                .isEqualTo(2);
    }

    /** ② 一杯 3000→3500（补 500）、一杯当时锁 4000（退 500）：一条应付 500、一条应收 500，不相抵（追-52）。 */
    @Test
    void payAndCollectNeverNet() throws Exception {
        String entry = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        f.drink(f.bar, entry, 3000, day3);
        f.drink(f.bar, entry, 4000, day3.plusSeconds(600));
        String id = f.run(f.reprice("k1_" + s, 3500));
        assertThat(f.ledger(id)).containsExactlyInAnyOrder("payable|pass_drink_settlement|500|" + f.bar,
                "receivable|pass_drink_settlement|500|" + f.bar);
    }

    /**
     * ③ 面馆有价牛肉面与零元餐各 5000→5600：店家一条 ticket_distribution 1200；城市项目公司一条应收 pass_domain_direct_settlement 600（零元的不进代付层）；
     * 店家行成本城市项目公司 600、娱乐平台公司 600；店家行与代付行都有付账日固化行（追-157、追-181）。
     */
    @Test
    void exclusivePricedAndFree() throws Exception {
        String entry = f.item(f.noodle, "k2_" + s, "牛肉面", 5000);
        f.exclusive(f.noodle, entry, 5000, 5000L, day3);
        f.exclusive(f.noodle, entry, 5000, null, day3.plusSeconds(600));
        String id = f.run(f.reprice("k2_" + s, 5600));

        assertThat(f.ledger(id)).containsExactlyInAnyOrder("payable|ticket_distribution|1200|" + f.noodle,
                "receivable|pass_domain_direct_settlement|600|" + f.city);
        String item = itemOf(id, "ticket_distribution");
        assertThat(costs(item)).containsExactlyInAnyOrder(f.city + "|600", f.platform + "|600");
        assertThat(costs(itemOf(id, "pass_domain_direct_settlement"))).isEmpty();
        assertThat(schedules(item)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT display_label FROM ar_ap_items WHERE id = ?", String.class, itemOf(id, "pass_domain_direct_settlement")))
                .isEqualTo("通票指定店代付（内部结算价追溯追收）");
    }

    /** ④ 酒吧有价小吃只有店家一层、成本记娱乐平台公司；餐饮有价的城市项目公司 0 家 → 提交 409 SETTLEMENT_DOMAIN_ENTITY_MISSING、不落申请（追-157、追-158）。 */
    @Test
    void barSnackAndMissingCityCompany() throws Exception {
        String snack = f.item(f.bar, "k7_" + s, "小吃", 2000);
        f.exclusive(f.bar, snack, 2000, 2000L, day3);
        String id = f.run(f.reprice("k7_" + s, 2400));
        assertThat(f.ledger(id)).containsExactly("payable|ticket_distribution|400|" + f.bar);
        assertThat(costs(itemOf(id, "ticket_distribution"))).containsExactly(f.platform + "|400");

        String entry = f.item(f.noodle, "k2_" + s, "牛肉面", 5000);
        f.exclusive(f.noodle, entry, 5000, 5000L, day3);
        jdbc.update("DELETE FROM business_entity_projects WHERE business_entity_id = ?", f.city);
        String version = f.reprice("k2_" + s, 5600);
        isolated(() -> f.submit(master(), version).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("SETTLEMENT_DOMAIN_ENTITY_MISSING")));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_config_retro_applications WHERE config_id = ?", Integer.class, version))
                .isZero();
    }

    /** ⑤ 游乐两次入场 2000→2300：一条应付 amusement_domain_settlement 600、有固化行，成本记游乐公司；结算行金额不动（追-168、追-159）。 */
    @Test
    void amusementMerged() throws Exception {
        String entry = f.item(f.park, "k3_" + s, "碰碰车一次", 2000);
        String a = f.amusement(f.park, entry, 2000, f.today.minusDays(3));
        f.amusement(f.park, entry, 2000, f.today.minusDays(2));
        String id = f.run(f.reprice("k3_" + s, 2300));
        assertThat(f.ledger(id)).containsExactly("payable|amusement_domain_settlement|600|" + f.park);
        String item = itemOf(id, "amusement_domain_settlement");
        assertThat(costs(item)).containsExactly(f.amusementCo + "|600");
        assertThat(schedules(item)).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM amusement_domain_settlement_lines WHERE id = ?", Long.class, a)).isEqualTo(2000L);
    }

    /** ⑥ 同店两笔补偿分别由两家公司决定 1500→1800：两条应付各 300，成本各记各的（追-144、追-176）。 */
    @Test
    void compensationPayersStaySeparate() throws Exception {
        String entry = f.item(f.bar, "k4_" + s, "补偿特饮", 1500);
        f.compensation(f.bar, entry, 1500, f.amusementCo, day3);
        f.compensation(f.bar, entry, 1500, f.platform, day3.plusSeconds(600));
        String id = f.run(f.reprice("k4_" + s, 1800));
        assertThat(f.ledger(id)).containsExactlyInAnyOrder("payable|compensation_fulfillment|300|" + f.bar,
                "payable|compensation_fulfillment|300|" + f.bar);
        assertThat(jdbc.queryForList("SELECT c.bearer_entity_id || '|' || c.cost_cent FROM internal_price_retro_costs c JOIN settlement_config_retro_ledger l"
                + " ON l.ar_ap_item_id = c.ar_ap_item_id WHERE l.application_id = ?", String.class, id))
                .containsExactlyInAnyOrder(f.amusementCo + "|300", f.platform + "|300");
    }

    /** ⑦ 同条目积分券 8000→9000 已核销 1 张、营销券 8000 已核销 1 张：两条 partner_voucher 各 1000（出钱公司不同），成本只有结算中心；分别固化追溯补退到期日。 */
    @Test
    void vouchersByPayer() throws Exception {
        String entry = f.item(f.noodle, "k5_" + s, "套餐券", 8000);
        f.pointsVoucher(f.noodle, "k5_" + s, entry, 8000, f.today.minusDays(3), true);
        f.giftVoucher(f.noodle, "k5_" + s, 8000, f.today.minusDays(3));
        String id = f.run(f.reprice("k5_" + s, 9000));
        assertThat(f.ledger(id)).containsExactlyInAnyOrder("payable|partner_voucher|1000|" + f.noodle, "payable|partner_voucher|1000|" + f.noodle);
        assertThat(jdbc.queryForList("SELECT c.bearer_entity_id || '|' || c.cost_cent FROM internal_price_retro_costs c JOIN settlement_config_retro_ledger l"
                + " ON l.ar_ap_item_id = c.ar_ap_item_id WHERE l.application_id = ?", String.class, id)).containsExactly(f.center + "|1000");
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM internal_payable_schedules s JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id=s.ar_ap_item_id
                  JOIN ar_ap_items a ON a.id=l.ar_ap_item_id WHERE l.application_id=? AND s.route='retro_adjustment'
                    AND a.due_date=s.scheduled_due_date AND s.objection_deadline<=a.due_date
                """, Integer.class, id)).isEqualTo(2);
    }

    /**
     * ⑤ 续：两次入场一次已并进当月应付、一次还没入账，2000→2300 只挂一条补付 600，两行结算行与已入账那行的入账时刻都不动；
     * 次月跑游乐月结（AmusementDomainSettlementJob）只把还没入账那行按原额 2000 合并，差额不被再入一次（追-168、追-159）。
     */
    @Test
    void amusementMonthlyJobTakesOriginalOnly() throws Exception {
        LocalDate day = f.today.minusDays(3);
        String entry = f.item(f.park, "k3_" + s, "碰碰车一次", 2000);
        String posted = f.amusement(f.park, entry, 2000, day);
        String pending = f.amusement(f.park, entry, 2000, day);
        String monthly = "arap_ipr_adm_" + s;
        jdbc.update("""
                INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent, unpaid_amount_cent,
                    currency, due_date, accounting_period, status, created_at, updated_at, project_id)
                VALUES (?, ?, 'payable', ?, 'amusement_domain_settlement', ?, 2000, 0, 2000, 'CNY', current_date + 30, ?, 'pending_payment', now(), now(), ?)""",
                monthly, monthly, f.park, "ads_ipr_" + s, YearMonth.from(day).toString(), f.project);
        jdbc.update("UPDATE amusement_domain_settlement_lines SET ar_ap_item_id = ?, posted_at = now() - interval '1 day' WHERE id = ?", monthly, posted);
        String postedBefore = line(posted);

        String id = f.run(f.reprice("k3_" + s, 2300));
        assertThat(f.ledger(id)).containsExactly("payable|amusement_domain_settlement|600|" + f.park);
        assertThat(line(posted)).isEqualTo(postedBefore);
        assertThat(line(pending)).isEqualTo("||2000");

        YearMonth month = YearMonth.from(day);
        markRangeFinal(jdbc, "project", f.project, month.atDay(1), month.atEndOfMonth());
        jdbc.update("""
                INSERT INTO internal_pay_day_rules (id, kind, route, statement_day, pay_slot, effective_from, status, reason, submitted_by, decided_by,
                    decided_at) VALUES (?, 'route', 'amusement_domain_settlement', 1, 1, DATE '2000-01-01', 'approved', '测试夹具', 'fixture-finance',
                    'fixture-approver', now())""", "ipdr_ipr_ads_" + s);
        amusementJob.run(at(month.plusMonths(1).atDay(5), 12));

        assertThat(line(posted)).isEqualTo(postedBefore);
        String merged = jdbc.queryForObject("SELECT ar_ap_item_id FROM amusement_domain_settlement_lines WHERE id = ?", String.class, pending);
        assertThat(merged).isNotNull().isNotEqualTo(monthly);
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM ar_ap_items WHERE id = ?", Long.class, merged)).isEqualTo(2000L);
        assertThat(jdbc.queryForObject("SELECT amount_cent FROM amusement_domain_settlement_lines WHERE id = ?", Long.class, pending)).isEqualTo(2000L);
        assertThat(f.ledger(id)).containsExactly("payable|amusement_domain_settlement|600|" + f.park);
    }

    /**
     * ⑧ 五种各一条：指定店套餐、游乐、补偿、送酒和券均写追溯补退的付款时点固化行、到期＝它推算的付款日，到出账日后在该店商户专区「门票分账」列出、带异议截止；
     * 没到出账日不列，其他商户看不到（追-181、追-161）。
     */
    @Test
    void scheduleAndPortal() throws Exception {
        String e2 = f.item(f.noodle, "k2_" + s, "牛肉面", 5000);
        f.exclusive(f.noodle, e2, 5000, null, day3);
        String e5 = f.item(f.noodle, "k5_" + s, "套餐券", 8000);
        f.pointsVoucher(f.noodle, "k5_" + s, e5, 8000, f.today.minusDays(3), true);
        String e3 = f.item(f.park, "k3_" + s, "碰碰车一次", 2000);
        f.amusement(f.park, e3, 2000, f.today.minusDays(3));
        String e4 = f.item(f.bar, "k4_" + s, "补偿特饮", 1500);
        f.compensation(f.bar, e4, 1500, f.amusementCo, day3);
        String e1 = f.item(f.bar, "k1_" + s, "莫吉托", 3000);
        f.drink(f.bar, e1, 3000, day3);
        String exclusive = itemOf(f.run(f.reprice("k2_" + s, 5600)), "ticket_distribution");
        String voucher = itemOf(f.run(f.reprice("k5_" + s, 9000)), "partner_voucher");
        String amusement = itemOf(f.run(f.reprice("k3_" + s, 2300)), "amusement_domain_settlement");
        String compensation = itemOf(f.run(f.reprice("k4_" + s, 1800)), "compensation_fulfillment");
        String drink = itemOf(f.run(f.reprice("k1_" + s, 3500)), "pass_drink_settlement");

        assertThat(jdbc.queryForList("SELECT ar_ap_item_id || '|' || route FROM internal_payable_schedules WHERE ar_ap_item_id IN (?, ?, ?, ?, ?)",
                String.class, exclusive, voucher, amusement, compensation, drink)).containsExactlyInAnyOrder(exclusive + "|retro_adjustment",
                amusement + "|retro_adjustment", compensation + "|retro_adjustment",
                drink + "|retro_adjustment", voucher + "|retro_adjustment");
        assertThat(jdbc.queryForList("SELECT (i.due_date = s.scheduled_due_date)::text FROM ar_ap_items i JOIN internal_payable_schedules s"
                + " ON s.ar_ap_item_id = i.id WHERE i.id IN (?, ?, ?, ?, ?)", String.class, exclusive, amusement, compensation, drink, voucher)).containsOnly("true");

        jdbc.update("UPDATE internal_payable_schedules SET visible_at = now() - interval '1 minute' WHERE ar_ap_item_id IN (?, ?, ?)", exclusive,
                amusement, compensation);
        StaffRequestFixture staffs = new StaffRequestFixture(jdbc);
        portalLists(staffs, f.noodle, exclusive, voucher);
        portalLists(staffs, f.park, amusement, null);
        portalLists(staffs, f.bar, compensation, drink);
        jdbc.update("UPDATE internal_payable_schedules SET visible_at=now()-interval '1 minute' WHERE ar_ap_item_id IN (?,?)", drink, voucher);
        portalLists(staffs, f.noodle, voucher, drink);
        portalLists(staffs, f.bar, drink, voucher);
    }

    /** ⑨ 最高权限提交只预览：台账与成本 0 行；点执行后才有。 */
    @Test
    void previewLeavesNothing() throws Exception {
        String entry = f.item(f.noodle, "k2_" + s, "牛肉面", 5000);
        f.exclusive(f.noodle, entry, 5000, 5000L, day3);
        String id = f.read(f.submit(master(), f.reprice("k2_" + s, 5600)).andExpect(status().isOk())).path("data").path("id").asText();
        assertThat(f.ledger(id)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM internal_price_retro_costs c JOIN ar_ap_items i ON i.id = c.ar_ap_item_id"
                + " WHERE i.counterparty_id IN (?, ?)", Integer.class, f.noodle, f.city)).isZero();
        f.execute(master(), id).andExpect(status().isOk());
        assertThat(f.ledger(id)).hasSize(2);
    }

    /** 游乐结算行「并进的应付|入账时刻|金额」。 */
    private String line(String id) {
        return jdbc.queryForObject("SELECT COALESCE(ar_ap_item_id, '') || '|' || COALESCE(posted_at::text, '') || '|' || amount_cent"
                + " FROM amusement_domain_settlement_lines WHERE id = ?", String.class, id);
    }

    /** 该店账号 GET 商户专区门票分账：列出 listed 且异议截止＝固化行那天，不列 notListed。 */
    private void portalLists(StaffRequestFixture staffs, String merchant, String listed, String notListed) throws Exception {
        String deadline = jdbc.queryForObject("SELECT objection_deadline::text FROM internal_payable_schedules WHERE ar_ap_item_id = ?", String.class,
                listed);
        JsonNode rows = f.read(mockMvc.perform(get("/api/v1/merchant-portal/ticket-settlements")
                .with(staffs.staff("usr_ipr_p_" + merchant + System.nanoTime(), "staff", null, merchant, "merchant.portal.settlement.view"))).andExpect(status().isOk()))
                .path("data");
        assertThat(rows.findValuesAsText("ar_ap_item_id")).contains(listed).doesNotContain(notListed == null ? "-" : notListed);
        for (JsonNode row : rows) {
            if (row.path("ar_ap_item_id").asText().equals(listed)) {
                assertThat(row.path("objection_deadline").asText()).isEqualTo(deadline);
            }
        }
    }

    private String itemOf(String app, String sourceType) {
        return jdbc.queryForObject("SELECT i.id FROM ar_ap_items i JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id = i.id"
                + " WHERE l.application_id = ? AND i.source_type = ? AND l.entry = 'adjust'", String.class, app, sourceType);
    }

    private List<String> costs(String item) {
        return jdbc.queryForList("SELECT bearer_entity_id || '|' || cost_cent FROM internal_price_retro_costs WHERE ar_ap_item_id = ?", String.class, item);
    }

    private int schedules(String item) {
        return jdbc.queryForObject("SELECT count(*) FROM internal_payable_schedules WHERE ar_ap_item_id = ?", Integer.class, item);
    }

    private void isolated(Call call) {
        TransactionTemplate nested = new TransactionTemplate(transactions);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        nested.executeWithoutResult(tx -> {
            try {
                call.run();
            } catch (Exception error) {
                throw new IllegalStateException(error);
            }
            tx.setRollbackOnly();
        });
    }

    private interface Call {
        void run() throws Exception;
    }
}
