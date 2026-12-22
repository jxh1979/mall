package com.complex.platform.settlement;

// 文件版本：V0.03

import static com.complex.platform.settlement.InternalPriceRetroFixture.at;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.LockedBackfillFixture;
import com.complex.platform.support.PaymentConfirmationFixture;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DN 段第 505 条（追-160「差额等原单一起」；追-63「已开票又要退的列待红冲」；追-62「归执行月，另起一组」）：内部结算价追溯与开票清单——积分兑换券、
 * 游乐域内结算的追溯追收扣在核销（入场）营业月的原组，追溯补付付清后进追溯调整组（rta）。R1 意见 7：原在 InternalPriceRetroDownstream395Tests 的两条挪到
 * 本类，财务、查看人走 prod 档真实网页登录（浏览器设备编号 Cookie），提交与执行追溯的最高权限走 USB 签名破窗登录；R1 意见 6：积分兑换券一例改用固定的
 * 2026 年 6 月核销，另加游乐域内结算一例（2026 年 6 月入场），追溯起始日固定 2026-06-01，执行月是当下营业月。夹具同 {@link InternalPriceRetroFixture}，随测试事务回滚。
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
class InternalPriceRetroInvoiceJdbcTests {

    private static final YearMonth JUNE = YearMonth.of(2026, 6);
    private static final LocalDate JUNE_10 = LocalDate.of(2026, 6, 10);

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private JdbcLedgerInvoiceRepository ledger;
    @Autowired private LedgerInvoiceService ledgerInvoices;
    @Autowired private AmusementDomainSettlementJob job;

    private WebLoginFixture web;
    private InternalPriceRetroFixture f;
    private String s;
    private YearMonth execMonth;
    private YearMonth origMonth;
    private int pays;

    @BeforeEach
    void seed() throws Exception {
        web = new WebLoginFixture(mockMvc, jdbc);
        f = new InternalPriceRetroFixture(jdbc, mockMvc, businessDays, web.master(), JUNE.atDay(1));
        s = f.s;
        execMonth = YearMonth.from(f.today);
        origMonth = YearMonth.from(f.today.minusDays(3));
        f.allFinal();
    }

    /**
     * 第十八批 DN 段第 505 条 505-R1 ④（追-160「差额等原单一起」；追-63「已开票又要退的列待红冲」；JDN-21）；R1 意见 6 ②：积分兑换券 2026-06-10 核销 8000、
     * 挂对店应付并付清，6 月 pvc 原组应开 8000；执行月追溯降到 7000 后，6 月原组扣已执行的追溯追收 1000、应开 7000，执行月不另成 pvc 组。修前没有 pvc 组：
     * 取组断言即红；追溯那支的归组月若取追收台账所在月（执行月），末一处断言即红。
     */
    @Test
    void pointsVoucherRetroDeductsRedemptionMonth() throws Exception {
        String entry = f.version(f.shop, "k6_" + s, "纪念品", 8000, JUNE.minusMonths(1).atDay(1), "active");
        String voucher = f.pointsVoucher(f.shop, "k6_" + s, entry, 8000, JUNE_10, true);
        payInFull("arap_ipr_v_" + voucher);
        String pvc = pvc(f.shop, f.center, JUNE.toString());
        assertThat(groups("partner_voucher")).containsExactly(pvc + "|8000");

        f.run(f.reprice("k6_" + s, 7000));
        assertThat(groups("partner_voucher")).as("扣在核销营业月（6 月）原组，执行月不另成组").containsExactly(pvc + "|7000");
    }

    /**
     * R1 意见 6 ①（追-160「差额等原单一起」；追-63「已开票又要退的列待红冲」；BSM:1750「开票金额≤已收−已退−已开」）：碰碰车 2026-06-10 入场 3000，经入账作业
     * 挂 6 月应付、经登记付款付清；执行月把内部结算价追溯降到 2500，多付的 500 挂追收——6 月游乐域内结算原组账面 2500、已收 3000、扣追溯追收 500（追收所在月
     * 为执行月）、应开 2500，执行月不另成组。游乐域内结算一支没有扣追溯追收的那段时，原组照旧应开 3000：断言即红。
     */
    @Test
    void amusementRetroCollectDeductsEntryMonth() throws Exception {
        jdbc.update("""
                INSERT INTO internal_pay_day_rules (id, kind, route, statement_day, pay_slot, effective_from, status, reason,
                    submitted_by, decided_by, decided_at)
                VALUES (?, 'route', 'amusement_domain_settlement', 1, 1, DATE '2000-01-01', 'approved', '测试夹具', 'fixture-finance',
                    'fixture-approver', now())
                """, "ipdr_ipr_ads_" + s);
        InternalPayDayFixtures.allWorking(jdbc, LocalDate.of(2026, 7, 1), LocalDate.of(2026, 7, 31));
        String ride = f.version(f.park, "k7_" + s, "碰碰车", 3000, JUNE.minusMonths(1).atDay(1), "active");
        String line = f.amusement(f.park, ride, 3000, JUNE_10);
        job.run(at(LocalDate.of(2026, 7, 2), 10));
        payInFull(jdbc.queryForObject("SELECT ar_ap_item_id FROM amusement_domain_settlement_lines WHERE id = ?", String.class, line));

        f.run(f.reprice("k7_" + s, 2500));
        assertThat(jdbc.queryForList("SELECT g.period_start || '|' || g.book_cent || '|' || g.paid_cent || '|' || g.cut_retro_cent || '|'"
                        + " || COALESCE(g.cut_retro_months, '') || '|' || g.due_cent FROM (" + JdbcLedgerInvoiceRepository.GROUPS_SQL + ") g"
                        + " WHERE g.project_id = ? AND g.ledger_source = 'amusement_domain_settlement'", String.class, f.project))
                .containsExactly("2026-06-01|2500|3000|500|" + execMonth + "|2500");
    }

    /**
     * 第十八批 DN 段第 505 条 505-R2 ②（追-160「差额等原单一起」；追-62「归执行月，另起一组」；BSM:1750「开票金额≤已收−已退−已开」；控制席判定第 12 点）：
     * 碰碰车入场 3000 涨到 3500、积分兑换券 8000 涨到 9000，执行挂补付；补付确认后付清，执行月生成出两行追溯调整——来源键同原单（amusement_domain_settlement、
     * partner_voucher），金额＝已付 500、1000，购方＝原单出钱的公司（游乐公司、全国积分结算中心），票面摘要写所属原月。修前这两类追溯不进：生成条数断言即红。
     */
    @Test
    void amusementRetroTopUpEntersRtaAfterPaid() throws Exception {
        String horse = f.item(f.park, "k5_" + s, "旋转木马", 3000);
        f.amusement(f.park, horse, 3000, f.today.minusDays(3));
        String ride = f.run(f.reprice("k5_" + s, 3500));
        String entry = f.item(f.shop, "k6_" + s, "纪念品", 8000);
        f.pointsVoucher(f.shop, "k6_" + s, entry, 8000, f.today.minusDays(3), true);
        String voucher = f.run(f.reprice("k6_" + s, 9000));
        assertThat(f.ledger(ride)).containsExactly("payable|amusement_domain_settlement|500|" + f.park);
        assertThat(f.ledger(voucher)).containsExactly("payable|partner_voucher|1000|" + f.shop);
        payInFull(topUp(ride));
        payInFull(topUp(voucher));

        assertThat(generate()).isEqualTo(2);
        RequestPostProcessor viewer = web.staff("usr_ipr_inv_" + s, "platform_admin", null, null, "settlement.invoice.view");
        JsonNode items = f.read(mockMvc.perform(get("/api/v1/settlement/invoice-items").param("projectId", f.project)
                .param("periodStart", execMonth.atDay(1).toString()).param("size", "200").with(viewer)).andExpect(status().isOk()))
                .path("data").path("items");
        String month = RetroText.month(origMonth);
        assertThat(rows(items, "ledger_source", "source_key", "amount_cent", "buyer_entity_id", "remark")).containsExactlyInAnyOrder(
                "retro_adjustment|amusement_domain_settlement|500|" + f.amusementCo + "|游乐域内结算追溯调整（所属 " + month + "）",
                "retro_adjustment|partner_voucher|1000|" + f.center + "|内部价券结算追溯调整（所属 " + month + "）");
    }

    /**
     * 第 862 条（BSM:1750「开票金额≤已收−已退−已开」）：锁账台账连补两次后，第二次的冲正行、重述行回指第一次的重述行，仍归原付款方、原营业月那一组——
     * 积分兑换券 8000→9000→8500、碰碰车 3000→4000→3500，付清末条，两组应开 8500、3500。只上溯一级时第二次的两行归不到原组，断言即红。
     */
    @Test
    void twiceRestatedPayablesStayInTheirOriginalGroup() throws Exception {
        String entry = f.version(f.shop, "k8_" + s, "纪念品", 8000, JUNE.minusMonths(1).atDay(1), "active");
        restateTwiceAndPay("arap_ipr_v_" + f.pointsVoucher(f.shop, "k8_" + s, entry, 8000, JUNE_10, true), 9000, 8500);
        String line = f.amusement(f.park, f.version(f.park, "k9_" + s, "碰碰车", 3000, JUNE.minusMonths(1).atDay(1), "active"), 3000, JUNE_10);
        String ride = "arap_ipr_ads_" + s;
        f.payable(ride, f.park, "amusement_domain_settlement", ride, 3000, null);
        jdbc.update("UPDATE amusement_domain_settlement_lines SET ar_ap_item_id = ? WHERE id = ?", ride, line);
        restateTwiceAndPay(ride, 4000, 3500);

        assertThat(groups("partner_voucher")).containsExactly(pvc(f.shop, f.center, JUNE.toString()) + "|8500");
        assertThat(groups("amusement_domain_settlement")).singleElement().asString().endsWith("|3500");
    }

    /**
     * 第十八批 EH 段第 707 条 707-R2（追-62「归执行月，另起一组」；追-160；规矩 64「内部结算价追溯差额也由主管公司还」）：面馆有价牛肉面 5000 涨到 5600，城市项目公司还清
     * 娱乐平台公司多垫的 600；代付来源对外开票后，执行月出一行追溯调整 600，开票方娱乐平台公司、购方城市项目公司，摘要写所属原月。修前追溯组只取付的一侧：
     * 生成条数断言即红。
     */
    @Test
    void advanceRetroTopUpEntersExecutionMonthAfterRepaid() throws Exception {
        String beef = f.item(f.noodle, "k2_" + s, "牛肉面", 5000);
        f.exclusive(f.noodle, beef, 5000, 8000L, at(f.today.minusDays(3), 14));
        String app = f.run(f.reprice("k2_" + s, 5600));
        payInFull(jdbc.queryForObject("SELECT i.id FROM ar_ap_items i JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id = i.id"
                + " WHERE l.application_id = ? AND i.source_type = 'pass_domain_direct_settlement'", String.class, app));
        assertThat(generate()).as("初值不对外开票").isZero();
        allowAdvanceInvoices();
        assertThat(generate()).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT concat_ws('|', ledger_source, source_key, amount_cent, subject_entity_id, buyer_entity_id, period_start, remark)"
                + " FROM settlement_invoice_items WHERE project_id = ?", String.class, f.project)).containsExactly(
                "retro_adjustment|pass_domain_direct_settlement|600|" + f.platform + "|" + f.city + "|" + execMonth.atDay(1)
                        + "|通票指定店代付追溯调整（所属 " + RetroText.month(origMonth) + "）");
    }

    /**
     * 第十八批 EH 段第 707 条 707-R2（追-63「已开票又要退的列待红冲」；追-160；规矩 64）：6 月代付面馆 5000、纪念品店（「其他」，主管甲）4000、另一家「其他」（主管乙）3000，
     * 都已还清并开票。面馆牛肉面追溯降到 4400，只有城市项目公司那行列已超开 600、须先红冲；纪念品店套餐再降到 3500，主管甲那行列已超开 500，主管乙那行不动。
     * 修前代付不进清单：生成条数断言即红。
     */
    @Test
    void advanceRetroCutFlagsOriginalMonthOfThatCompany() throws Exception {
        allowAdvanceInvoices();
        jdbc.update("UPDATE merchants SET supervising_company_id = ? WHERE id = ?", f.center, f.shop);
        LocalDate may = JUNE.minusMonths(1).atDay(1);
        f.exclusive(f.noodle, f.version(f.noodle, "k2_" + s, "牛肉面", 5000, may, "active"), 5000, 8000L, at(JUNE_10, 14));
        f.exclusive(f.shop, f.version(f.shop, "k6_" + s, "纪念品套餐", 4000, may, "active"), 4000, 6000L, at(JUNE_10, 15));
        String bill = "sb_ipr_" + s;
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, distribution_method, status)"
                + " VALUES (?, ?, ?, ?, 'by_rank_tier', 'settled')", bill, f.project, JUNE.atDay(1), JUNE.atEndOfMonth());
        postedAdvance(bill, "catering", f.city, 5000);
        postedAdvance(bill, "other", f.center, 4000);
        postedAdvance(bill, "other", f.amusementCo, 3000);
        assertThat(generate()).isEqualTo(3);
        jdbc.update("UPDATE settlement_invoice_items SET status = 'issued' WHERE project_id = ?", f.project);

        f.run(f.reprice("k2_" + s, 4400));
        String cutTail = "，对应 2026 年 6 月|true";
        String exec = RetroText.month(execMonth);
        assertThat(overIssued()).containsExactly("5000|4400|600|" + exec + "追溯应退 6.00 元" + cutTail);
        f.run(f.reprice("k6_" + s, 3500));
        assertThat(overIssued()).containsExactlyInAnyOrder("5000|4400|600|" + exec + "追溯应退 6.00 元" + cutTail,
                "4000|3500|500|" + exec + "追溯应退 5.00 元" + cutTail);
    }

    // ---------- 夹具 ----------

    private void restateTwiceAndPay(String item, long first, long second) {
        String current = LockedBackfillFixture.restate(jdbc, LockedBackfillFixture.restate(jdbc, item, first), second);
        jdbc.update("UPDATE ar_ap_items SET paid_amount_cent = amount_cent, unpaid_amount_cent = 0, status = 'settled' WHERE id = ?", current);
    }

    /** 代付来源改成对外开票（真实提交、三审、最高确认见 InvoiceSubjectRuleJdbcTests）。 */
    private void allowAdvanceInvoices() {
        jdbc.update("UPDATE invoice_subject_rules SET invoiceable = TRUE WHERE source_key = 'pass_domain_direct_settlement'");
    }

    /** 同定时作业入口，只生成本用例综合体到执行月为止的组。 */
    private int generate() {
        int created = 0;
        for (var g : ledger.groupsToInvoice(execMonth.plusMonths(1).atDay(1))) {
            if (f.project.equals(g.projectId())) {
                created += ledgerInvoices.generate(g, "tester");
            }
        }
        return created;
    }

    /** 该单一行业态份额与照 SettlementPostingService 挂的代付应收，经真实登记收款收清。 */
    private void postedAdvance(String bill, String format, String company, long cent) throws Exception {
        jdbc.update("INSERT INTO settlement_bill_format_shares (bill_id, business_format, beneficiary_kind, beneficiary_entity_id, internal_settled_cent)"
                + " VALUES (?, ?, 'entity', ?, ?)", bill, format, company, cent);
        String id = "arap_ipr_a_" + company;
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,"
                + " unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, project_id)"
                + " VALUES (?, ?, 'receivable', ?, 'pass_domain_direct_settlement', ?, ?, 0, ?, 'CNY', DATE '2026-07-05', '2026-06', 'pending_collection',"
                + " now(), now(), ?)", id, id, company, bill + "|" + format + ("other".equals(format) ? "|" + company : ""), cent, cent, f.project);
        payInFull(id);
    }

    /** 开票清单汇总里 6 月的已超开行「已开|应开|超出|说明|是否须先红冲」。 */
    private List<String> overIssued() throws Exception {
        RequestPostProcessor viewer = web.staff("usr_ipr_sum_" + (++pays) + "_" + s, "platform_admin", null, null, "settlement.invoice.view");
        return rows(f.read(mockMvc.perform(get("/api/v1/settlement/invoice-items/summary").param("projectId", f.project)
                        .param("periodStart", JUNE.atDay(1).toString()).with(viewer)).andExpect(status().isOk())).path("data").path("over_issued"),
                "open_amount_cent", "due_amount_cent", "over_issued_cent", "retro_note", "red_reversal_required");
    }

    /**
     * 第十八批 DN 段第 617 条 617-R1 ④（BSM:1750「开票金额≤已收−已退−已开」；改-6）：先经真实登记付款付清该应付（POST /api/v1/finance/ar-ap-items/{id}/payments；
     * 出款前置已通过的付款确认，夹具）。同一用例可付多笔，经办人与请求编号逐笔不同。
     */
    private void payInFull(String payableId) throws Exception {
        PaymentConfirmationFixture.approvedArAp(jdbc, payableId);
        long cent = jdbc.queryForObject("SELECT unpaid_amount_cent FROM ar_ap_items WHERE id = ?", Long.class, payableId);
        int n = ++pays;
        RequestPostProcessor finance = web.staff("usr_ipr_pay_" + n + "_" + s, "platform_admin", null, null,
                "finance.payment.register", "finance.ar_ap.view");
        mockMvc.perform(post("/api/v1/finance/ar-ap-items/" + payableId + "/payments").with(finance).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"ipr-pay-" + n + "-" + s + "\",\"amount_cent\":" + cent
                                + ",\"payment_method\":\"bank_transfer\",\"bank_flow_ref\":\"FLOW-IPR-" + n + "-" + s + "\"}"))
                .andExpect(status().isOk());
    }

    /** 内部价券核销原组的组键（综合体、店、出钱公司、核销营业月）。 */
    private String pvc(String merchant, String payer, String period) {
        return jdbc.queryForObject("SELECT 'pvc:' || md5(concat(CAST(? AS text), '|', CAST(? AS text), '|', CAST(? AS text), '|', CAST(? AS text)))",
                String.class, f.project, merchant, payer, period);
    }

    /** 本综合体该来源各月度组「组键|应开额」。 */
    private List<String> groups(String ledgerSource) {
        return jdbc.queryForList("SELECT g.group_key || '|' || g.due_cent FROM (" + JdbcLedgerInvoiceRepository.GROUPS_SQL + ") g"
                + " WHERE g.project_id = ? AND g.ledger_source = ? ORDER BY 1", String.class, f.project, ledgerSource);
    }

    /** 该次追溯申请对店挂的补付应付。 */
    private String topUp(String app) {
        return jdbc.queryForObject("SELECT i.id FROM ar_ap_items i JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id = i.id"
                + " WHERE l.application_id = ? AND l.entry = 'adjust' AND i.direction = 'payable' AND i.origin_item_id IS NULL", String.class, app);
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
}
