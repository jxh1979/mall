package com.complex.platform.settlement;

// 文件版本：V0.04

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.PostedPayableFixture;
import com.complex.platform.support.StaffRequestFixture;
import java.time.LocalDate;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DH 段第 395 条 E1-R13：追溯补退进开票清单。一（追-62「收到多少进清单多少」、追-160、改-6）：追溯台账（settlement_config_retro_ledger）登记、
 * 对方开给我们的一侧另起 rta 组（来源 retro_adjustment），应开额＝已收、差额与冲回同组相抵，不掺进原来那类的组；单店门票综合服务费、通票指定店代付、
 * 两家公司各自决定的补偿分开成组、各带各的购方；第十八批 DN 段第 505 条 505-R2（追-160「差额等原单一起」）起游乐域内结算与内部价券的追溯同原单一起进，
 * 来源键同原单、购方＝原单出钱的公司。二（追-63「已开票又要退的列待红冲」）：结算单分账明细与业态份额的应开额扣
 * 本单为原月单的追溯应退，商户多条明细按金额从大到小扣；已开超出的列已超开并写明执行月、应退额与原月单，红冲后按新额重开。
 *
 * <p>夹具随测试事务回滚：随机后缀的综合体、主体、酒吧，直接插台账行、追溯台账与结算单追溯行；台账组生成走定时作业同一入口
 * {@link LedgerInvoiceService#groupsToInvoice()}（只取本用例综合体的组），结算单走真实生成接口；查看走真实接口（平台侧财务，蛇形键）。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class RetroInvoiceItemsJdbcTests {

    private static final LocalDate MAY = LocalDate.of(2026, 5, 1);
    private static final LocalDate JUNE = LocalDate.of(2026, 6, 1);
    private static final String PLATFORM = "be_ent_platform";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private LedgerInvoiceService ledgerInvoices;

    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String project = "prj_rti_" + s;
    private final String barCo = "be_rti_bar_" + s;
    private final String staffCo = "be_rti_stf_" + s;
    private final String bar = "m_rti_bar_" + s;
    private RequestPostProcessor finance;
    private int seq;

    @BeforeEach
    void setUp() {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "追溯开票综合体" + s);
        entity(barCo, "追溯酒吧经营公司" + s);
        entity(staffCo, "追溯派驻人员所属公司" + s);
        merchant(bar, "追溯开票酒吧" + s, barCo);
        finance = new StaffRequestFixture(jdbc).staff("usr_rti_fin_" + s, "staff", project, null,
                "settlement.invoice.manage", "settlement.invoice.view");
    }

    /** 一：已付的补付差额行减已收回的冲回行另成 rta 组（执行月、收入类型同原分账明细行、票面摘要写所属原月）；没付的那次申请不出。 */
    @Test
    void paidRetroAdjustmentNetOfReversalEntersOwnGroupAndUnpaidWaits() throws Exception {
        String paid = app();
        retro(paid, "adjust", "payable", bar, "ticket_distribution", 1_200, 1_200, bar, PLATFORM, "2026-05");
        retro(paid, "reversal", "receivable", bar, "ticket_distribution_recovery", 200, 200, bar, PLATFORM, "2026-05");
        retro(app(), "adjust", "payable", bar, "ticket_distribution", 900, 0, bar, PLATFORM, "2026-05");

        assertThat(generate()).isEqualTo(1);

        list(JUNE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'retro_adjustment')].amount_cent", contains(1_000)))
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'retro_adjustment')].income_type", contains("spv_service")))
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'retro_adjustment')].subject_entity_id", contains(barCo)))
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'retro_adjustment')].period_start", contains("2026-06-01")))
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'retro_adjustment')].remark", contains("通票分账追溯调整（所属 2026 年 5 月）")));
        assertThat(generate()).isZero();
    }

    /**
     * 二：原月单已开 8,500.00 元，执行月单过账追溯追收 1,450.00 元 → 应开 7,050.00 元、列已超开并写明「2026 年 6 月追溯应退 1,450.00 元，对应 2026 年 5 月单」，
     * 不再生成；红冲后按 7,050.00 元重开。另一家两条明细 600.00、250.00 元追收 700.00 元 → 大的扣到 0、小的剩 150.00 元，只出一行；餐饮业态份额 300.00 元
     * 扣域间份额追收 100.00 元 → 200.00 元。
     */
    @Test
    void retroRecoveryOnOriginalBillListsPendingRedReversalAndDeductsLargestFirst() throws Exception {
        String barB = merchant("m_rti_barb_" + s, "追溯第二家酒吧" + s, entity("be_rti_barb_" + s, "第二家酒吧经营公司" + s));
        String city = entity("be_rti_city_" + s, "追溯城市项目公司" + s);
        String may = bill("sb_rti_may_" + s, MAY);
        String june = bill("sb_rti_jun_" + s, JUNE);
        String itemA = settlementItem(may, bar, "by_rank_tier", 850_000);
        generateBill(may).andExpect(status().isOk()).andExpect(jsonPath("$.data").value(1));
        jdbc.update("UPDATE settlement_invoice_items SET status = 'issued', invoice_no = ? WHERE settlement_item_id = ?", "INV-RTI-" + s, itemA);

        String itemB1 = settlementItem(may, barB, "by_rank_tier", 60_000);
        String itemB2 = settlementItem(may, barB, "by_fixed_amount", 25_000);
        jdbc.update("INSERT INTO settlement_bill_format_shares (bill_id, business_format, beneficiary_kind, beneficiary_entity_id,"
                + " inter_entity_net_cent, unverified_net_cent) VALUES (?, 'catering', 'entity', ?, 30000, 0)", may, city);
        String app = app();
        retroLine(june, app, "pooled", bar, null, -145_000, may);
        retroLine(june, app, "pooled", barB, null, -70_000, may);
        retroLine(june, app, "inter_entity", null, "catering", -10_000, may);

        generateBill(may).andExpect(status().isOk()).andExpect(jsonPath("$.data").value(2));
        list(MAY).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.settlement_item_id == '" + itemB1 + "')]").isEmpty())
                .andExpect(jsonPath("$.data.items[?(@.settlement_item_id == '" + itemB2 + "')].amount_cent", contains(15_000)))
                .andExpect(jsonPath("$.data.items[?(@.income_type == 'catering')].amount_cent", contains(20_000)));
        summary(MAY).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.over_issued[?(@.settlement_item_id == '" + itemA + "')].due_amount_cent", contains(705_000)))
                .andExpect(jsonPath("$.data.over_issued[?(@.settlement_item_id == '" + itemA + "')].over_issued_cent", contains(145_000)))
                .andExpect(jsonPath("$.data.over_issued[?(@.settlement_item_id == '" + itemA + "')].retro_note",
                        contains("2026 年 6 月追溯应退 1,450.00 元，对应 2026 年 5 月单")));

        jdbc.update("UPDATE settlement_invoice_items SET status = 'reversed' WHERE settlement_item_id = ?", itemA);
        generateBill(may).andExpect(status().isOk()).andExpect(jsonPath("$.data").value(1));
        list(MAY).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.settlement_item_id == '" + itemA + "' && @.status == 'pending')].amount_cent", contains(705_000)));
    }

    /**
     * 第十八批 EH 段第 709 条 709-R1（追-160「差额等原单一起」；追-62）：同一次申请里酒吧单店门票直付的追溯差额与池分账的追溯差额分成两组——直付那组走来源
     * 「单店门票与指定店直付（酒吧）」、收入类型门票，池那组照旧。修前两笔合成一组走可分配池来源：生成条数断言即红。
     */
    @Test
    void exclusiveRetroSplitsFromPooledRetro() throws Exception {
        String app = app();
        retro(app, "adjust", "payable", bar, "ticket_distribution", 1_200, 1_200, bar, PLATFORM, "2026-05");
        retro(app, "adjust", "payable", bar, "ticket_distribution", 500, 500, bar, PLATFORM, "2026-05");
        jdbc.update("UPDATE settlement_config_retro_ledger SET money_kind = CASE (SELECT amount_cent FROM ar_ap_items WHERE id = ar_ap_item_id)"
                + " WHEN 500 THEN 'exclusive' ELSE 'pooled' END WHERE application_id = ?", app);

        assertThat(generate()).isEqualTo(2);

        list(JUNE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.source_key == 'pass_pool_share')].amount_cent", contains(1_200)))
                .andExpect(jsonPath("$.data.items[?(@.source_key == 'pass_pool_share')].remark", contains("通票分账追溯调整（所属 2026 年 5 月）")))
                .andExpect(jsonPath("$.data.items[?(@.source_key == 'exclusive_direct_share:bar')].amount_cent", contains(500)))
                .andExpect(jsonPath("$.data.items[?(@.source_key == 'exclusive_direct_share:bar')].income_type", contains("ticket")))
                .andExpect(jsonPath("$.data.items[?(@.source_key == 'exclusive_direct_share:bar')].remark",
                        contains("单店门票与指定店直付（酒吧）追溯调整（所属 2026 年 5 月）")));
    }

    /**
     * 第十八批 EH 段第 708 条 708-R1（BSM:1804「平台内部各主体之间的往来需要开具发票」；追-160「差额等原单一起」）：同一次申请里，收款主体就是娱乐平台公司的自营酒吧与
     * 合作酒吧各有一笔已付的分账追溯差额——自营那家同原单不出行，合作那家照出、行上购方照旧为空。修前两家都出行：生成条数断言即红。
     */
    @Test
    void retroShareOfPlatformOwnedBarStaysOut() throws Exception {
        String selfBar = merchant("m_rti_self_" + s, "娱乐平台公司自营酒吧" + s, PLATFORM);
        String app = app();
        retro(app, "adjust", "payable", selfBar, "ticket_distribution", 1_200, 1_200, selfBar, PLATFORM, "2026-05");
        retro(app, "adjust", "payable", bar, "ticket_distribution", 900, 900, bar, PLATFORM, "2026-05");

        assertThat(generate()).isEqualTo(1);

        list(JUNE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].amount_cent", contains(900)))
                .andExpect(jsonPath("$.data.items[*].subject_entity_id", contains(barCo)))
                .andExpect(jsonPath("$.data.items[*].buyer_entity_id", contains((Object) null)));
    }

    /**
     * 第十八批 EH 段第 707 条 707-R2（追-160「差额等原单一起」；追-62「归执行月，另起一组」；规矩 64）：通票指定店代付的追溯补收 700 已收、冲回 200 已退，默认规则不对外
     * 开票，不出行；改成对外开票后出一行 500，开票方娱乐平台公司、购方还垫款的公司、来源键同原单。修前追溯组只取付的一侧：第二处生成条数断言即红。
     */
    @Test
    void advanceRetroTopUpFollowsAdvanceRule() throws Exception {
        String city = entity("be_rti_city_" + s, "追溯城市项目公司" + s);
        String app = app();
        retro(app, "adjust", "receivable", city, "pass_domain_direct_settlement", 700, 700, null, PLATFORM, "2026-05");
        retro(app, "reversal", "payable", city, "pass_domain_direct_settlement", 200, 200, null, PLATFORM, "2026-05");

        assertThat(generate()).as("初值不对外开票").isZero();
        jdbc.update("UPDATE invoice_subject_rules SET invoiceable = TRUE WHERE source_key = 'pass_domain_direct_settlement'");
        assertThat(generate()).isEqualTo(1);

        list(JUNE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[*].source_key", contains("pass_domain_direct_settlement")))
                .andExpect(jsonPath("$.data.items[*].amount_cent", contains(500)))
                .andExpect(jsonPath("$.data.items[*].subject_entity_id", contains(PLATFORM)))
                .andExpect(jsonPath("$.data.items[*].buyer_entity_id", contains(city)))
                .andExpect(jsonPath("$.data.items[*].remark", contains("通票指定店代付追溯调整（所属 2026 年 5 月）")));
    }

    /** 一：派驻提成拨付的追溯补付不掺进原来的人员报酬组，另成 rta 组（收入类型、购方同原组：该酒吧及其收款主体）。 */
    @Test
    void retroDispatchTransferStaysOutOfOriginalGroup() throws Exception {
        item("payable", staffCo, "dispatch_commission_transfer", 50_000, "2026-06", bar);
        retro(app(), "adjust", "payable", staffCo, "dispatch_commission_transfer", 3_000, 3_000, bar, null, "2026-05");

        assertThat(generate()).isEqualTo(2);

        list(JUNE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'dispatch_commission_transfer')].amount_cent", contains(50_000)))
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'retro_adjustment')].amount_cent", contains(3_000)))
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'retro_adjustment')].income_type", contains("staff_remuneration")))
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'retro_adjustment')].subject_entity_id", contains(staffCo)))
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'retro_adjustment')].buyer_name", contains("追溯酒吧经营公司" + s)));
    }

    /**
     * 一（追-160、改-6）：单店门票综合服务费的追溯、通票指定店代付的追溯应退（扣原月代付组）不进；补偿按决定的公司分开成组、购方各是该公司。第十八批 DN 段第 505 条 505-R2
     * （追-160「差额等原单一起」；追-62「归执行月，另起一组」；控制席判定第 12 点）：游乐域内结算、内部价券的追溯进，来源键同原单（开票项目未配置）、
     * 购方＝原单出钱的公司（追溯台账的我方主体），票面摘要写「游乐域内结算追溯调整」「内部价券结算追溯调整」。修前这两类不进：生成条数断言即红。
     */
    @Test
    void amusementAndVoucherRetroEnterOthersStayOutAndCompensationSplitsByDecidingCompany() throws Exception {
        String coA = entity("be_rti_coa_" + s, "补偿承担甲公司" + s);
        String coB = entity("be_rti_cob_" + s, "补偿承担乙公司" + s);
        String app = app();
        for (String source : new String[] {"single_bar_service_fee", "pass_domain_direct_settlement", "amusement_domain_settlement", "partner_voucher"}) {
            retro(app, "adjust", "payable", bar, source, 700, 700, bar, PLATFORM, "2026-05");
        }
        retro(app, "adjust", "payable", bar, "compensation_fulfillment", 4_000, 4_000, bar, coA, "2026-05");
        retro(app, "adjust", "payable", bar, "compensation_fulfillment", 6_000, 6_000, bar, coB, "2026-05");

        assertThat(generate()).isEqualTo(4);

        list(JUNE).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'retro_adjustment')].amount_cent", containsInAnyOrder(4_000, 6_000, 700, 700)))
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'retro_adjustment')].source_key", containsInAnyOrder("compensation_fulfillment",
                        "compensation_fulfillment", "amusement_domain_settlement", "partner_voucher")))
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'retro_adjustment' && @.amount_cent == 4000)].buyer_entity_id", contains(coA)))
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'retro_adjustment' && @.amount_cent == 6000)].buyer_entity_id", contains(coB)))
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'retro_adjustment' && @.source_key == 'compensation_fulfillment')].income_type",
                        contains("spv_service", "spv_service")))
                .andExpect(jsonPath("$.data.items[?(@.source_key == 'amusement_domain_settlement')].buyer_entity_id", contains(PLATFORM)))
                .andExpect(jsonPath("$.data.items[?(@.source_key == 'amusement_domain_settlement')].subject_entity_id", contains(barCo)))
                .andExpect(jsonPath("$.data.items[?(@.source_key == 'amusement_domain_settlement')].invoice_item_name", contains((Object) null)))
                .andExpect(jsonPath("$.data.items[?(@.source_key == 'amusement_domain_settlement')].remark",
                        contains("游乐域内结算追溯调整（所属 2026 年 5 月）")))
                .andExpect(jsonPath("$.data.items[?(@.source_key == 'partner_voucher')].buyer_entity_id", contains(PLATFORM)))
                .andExpect(jsonPath("$.data.items[?(@.source_key == 'partner_voucher')].invoice_item_name", contains((Object) null)))
                .andExpect(jsonPath("$.data.items[?(@.source_key == 'partner_voucher')].remark",
                        contains("内部价券结算追溯调整（所属 2026 年 5 月）")));
    }

    // ------------------------------------------------------------------

    /** 同定时作业入口，只生成本用例综合体的组。 */
    private int generate() {
        int created = 0;
        for (var g : ledgerInvoices.groupsToInvoice()) {
            if (project.equals(g.projectId())) {
                created += ledgerInvoices.generate(g, "tester");
            }
        }
        return created;
    }

    /** 第十八批 EH 段第 705 条 705-R1：清单按台账账面与已付取小，本单各明细、业态份额先补已过账并付清的应付，再走真实生成入口（期望值不变）。 */
    private ResultActions generateBill(String billId) throws Exception {
        PostedPayableFixture.paidBill(jdbc, billId);
        return mockMvc.perform(post("/api/v1/settlement/invoice-items/generate").param("billId", billId).with(finance));
    }

    private ResultActions list(LocalDate periodStart) throws Exception {
        return mockMvc.perform(get("/api/v1/settlement/invoice-items").param("projectId", project).param("periodStart", periodStart.toString())
                .param("size", "200").with(finance));
    }

    private ResultActions summary(LocalDate periodStart) throws Exception {
        return mockMvc.perform(get("/api/v1/settlement/invoice-items/summary").param("projectId", project)
                .param("periodStart", periodStart.toString()).with(finance));
    }

    private String entity(String id, String name) {
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", id, name);
        return id;
    }

    private String merchant(String id, String name, String settlementEntity) {
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, settlement_entity_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', ?, ?, 'active', now(), now())", id, name, project, settlementEntity);
        return id;
    }

    private String bill(String id, LocalDate periodStart) {
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, comp_service_fee_exclusive_cent, distribution_method, status)"
                + " VALUES (?, ?, ?, ?, 0, 'by_rank_tier', 'confirmed')", id, project, periodStart, periodStart.withDayOfMonth(periodStart.lengthOfMonth()));
        return id;
    }

    private String settlementItem(String billId, String merchantId, String method, long cent) {
        String id = "si_rti_" + s + "_" + (++seq);
        jdbc.update("INSERT INTO settlement_items (id, bill_id, merchant_id, distribution_method, calculated_amount_cent, final_amount_cent, status)"
                + " VALUES (?, ?, ?, ?, ?, ?, 'draft')", id, billId, merchantId, method, cent, cent);
        return id;
    }

    private String app() {
        String id = "scra_rti_" + s + "_" + (++seq);
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status, submitted_by,"
                + " reason_category, fee_label) VALUES (?, 'channel_fee', ?, DATE '2026-05-01', DATE '2026-05-31', '合同晚签', 'executed', 'tester',"
                + " 'late_contract', '支付通路费')", id, "cfc_rti_" + s);
        return id;
    }

    /** 执行月单上一条已过账的追溯行（原月单 originalBill，原月＝该单账期）。 */
    private void retroLine(String billId, String app, String kind, String merchantId, String format, long cent, String originalBill) {
        String id = "sbrl_rti_" + s + "_" + (++seq);
        jdbc.update("INSERT INTO settlement_bill_retro_lines (id, bill_id, application_id, line_type, kind, merchant_id, business_format, amount_cent, status)"
                + " VALUES (?, ?, ?, 'adjust', ?, ?, ?, ?, 'posted')", id, billId, app, kind, merchantId, format, cent);
        jdbc.update("INSERT INTO settlement_bill_retro_line_months (line_id, original_month, original_bill_id, amount_cent) VALUES (?, ?, ?, ?)",
                id, MAY, originalBill, cent);
    }

    /** 一行普通台账（会计期间 period，未付）。 */
    /** 一行已付清的台账（第十八批 DN 段第 617 条 617-R1 ④：原组按已收出，期望值不变；追溯行由 {@link #retro} 另按给定已付改写）。 */
    private String item(String direction, String counterparty, String source, long amount, String period, String merchantId) {
        String id = "arap_rti_" + s + "_" + (++seq);
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,"
                + " unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, ?, 0, 'CNY', DATE '2026-07-05', ?, 'settled', now(), now(), ?, ?)",
                id, "ARAP-RTI-" + s + "-" + seq, direction, counterparty, source, id, amount, amount, period, merchantId, project);
        return id;
    }

    /** 一条追溯台账（执行月 2026-06），base_side 同 {@link RetroLedger}：应付差额行与应收冲回行是对方开给我们的一侧。 */
    private void retro(String app, String entry, String direction, String counterparty, String source, long amount, long paid, String merchantId,
            String ourEntity, String month) {
        String id = item(direction, counterparty, source, amount, "2026-06", merchantId);
        jdbc.update("UPDATE ar_ap_items SET paid_amount_cent = ?, unpaid_amount_cent = amount_cent - ?, status = CASE WHEN ? = amount_cent THEN 'settled'"
                + " WHEN direction = 'payable' THEN 'pending_payment' ELSE 'pending_collection' END, display_label = ? WHERE id = ?",
                paid, paid, paid, "追溯夹具款项", id);
        boolean payable = "payable".equals(direction);
        boolean reversal = "reversal".equals(entry);
        jdbc.update("INSERT INTO settlement_config_retro_ledger (ar_ap_item_id, application_id, entry, base_side, original_months, our_entity_id)"
                + " VALUES (?, ?, ?, ?, ARRAY[?]::text[], ?)", id, app, entry, payable != reversal ? "pay" : "collect", month, ourEntity);
    }
}
