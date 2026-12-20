package com.complex.platform.merchantportal;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.contract.ContractRepository;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.StaffRequestFixture;
import com.complex.platform.support.TestSecurityActors;
import java.time.YearMonth;
import org.junit.jupiter.api.AfterEach;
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
 * 第十八批 DH 段第 395 条 E1-R14：商户专区里的追溯调整。追-116：冲正链根行在追溯台账（settlement_config_retro_ledger）登记的，综合账单按款项中文名单成一行
 * 「通票分账（支付通路费追溯追收）（所属 2026 年 5 月）」、费用总表追加同一行；服务费作废重开后的冲正行、重述行随根行、不回原名目。追-64：门票分账照款项中文名显示，
 * 异议截止日、指定付账日照列。走真实入口与真实授权链，按蛇形键读。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=jdbc:postgresql://127.0.0.1:5432/complex_test",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}",
        "spring.task.scheduling.enabled=false"
})
@AutoConfigureMockMvc
@Transactional
class RetroMerchantBillJdbcIntegrationTests {

    private static final String RECOVERY_LABEL = "通票分账（支付通路费追溯追收）";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ContractRepository contracts;

    private final String sfx = Long.toString(System.nanoTime(), 36);
    private final String merchant = "mch_rtb_" + sfx;
    private StaffRequestFixture staffs;
    private String app;
    private int seq;

    @BeforeEach
    void seed() {
        InternalPayDayFixtures.seed(jdbc);
        staffs = new StaffRequestFixture(jdbc);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at) VALUES (?, ?, 'bar', 'active', now(), now())",
                merchant, "追溯账单店" + sfx);
        app = "scra_rtb_" + sfx;
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status, submitted_by,"
                + " reason_category, fee_label) VALUES (?, 'channel_fee', ?, DATE '2026-05-01', DATE '2026-05-31', '合同晚签', 'executed', 'tester',"
                + " 'late_contract', '支付通路费')", app, "cfc_rtb_" + sfx);
    }

    @AfterEach
    void clear() {
        TestSecurityActors.clear();
    }

    /** 综合账单：追溯追收单成一行，名为款项中文名加所属原月，该交、未付照列。 */
    @Test
    void feeStatementListsRetroRecoveryAsOwnLineWithOriginalMonth() throws Exception {
        retro(item("receivable", "ticket_distribution_recovery", 2_000, null, RECOVERY_LABEL), "collect");

        feeStatement("2026-06").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bill.lines[?(@.fee_name == '" + RECOVERY_LABEL + "（所属 2026 年 5 月）')].amount_cent", contains(2_000)))
                .andExpect(jsonPath("$.data.bill.lines[?(@.fee_name == '" + RECOVERY_LABEL + "（所属 2026 年 5 月）')].unpaid_amount_cent", contains(2_000)));
    }

    /** 费用总表：追加同一行（承担方本商户、金额同综合账单）。 */
    @Test
    void feeSummaryTableAddsSameRetroLine() throws Exception {
        retro(item("receivable", "ticket_distribution_recovery", 2_000, null, RECOVERY_LABEL), "collect");

        feeStatement("2026-06").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.fee_items[?(@.fee_name == '" + RECOVERY_LABEL + "（所属 2026 年 5 月）')].amount_cent", contains(2_000)))
                .andExpect(jsonPath("$.data.fee_items[?(@.fee_name == '" + RECOVERY_LABEL + "（所属 2026 年 5 月）')].bearer", contains("追溯账单店" + sfx)));
    }

    /** 门票分账：追溯补付照款项中文名显示，异议截止日、指定付账日照列。 */
    @Test
    void ticketSettlementsShowRetroDisplayLabel() throws Exception {
        jdbc.update("""
                INSERT INTO internal_pay_day_rules (id, kind, route, statement_day, pay_slot, effective_from, status, reason, submitted_by, decided_by, decided_at)
                VALUES ('ipdr_fixture_retro_adjustment', 'route', 'retro_adjustment', 1, 1, DATE '2000-01-01', 'approved', '测试夹具', 'fixture-finance',
                        'fixture-approver', now())
                ON CONFLICT (id) DO NOTHING
                """);
        String paid = item("payable", "ticket_distribution", 1_200, null, "通票分账（支付通路费追溯补付）");
        retro(paid, "pay");
        jdbc.update("INSERT INTO internal_payable_schedules (ar_ap_item_id, route, counterparty_id, billing_period_start, visible_at, objection_deadline,"
                + " designated_pay_day, scheduled_due_date, pay_days_rule_id, route_rule_id, objection_working_days) VALUES (?, 'retro_adjustment', ?,"
                + " DATE '2026-06-01', now() - interval '1 hour', DATE '2026-07-15', DATE '2026-07-25', DATE '2026-07-25', 'ipdr_initial_pay_days',"
                + " 'ipdr_fixture_retro_adjustment', 10)", paid, merchant);
        RequestPostProcessor shop = staffs.staff("usr_rtb_t_" + sfx, "staff", null, merchant, "merchant.billing.view", "merchant.portal.settlement.view");

        mockMvc.perform(get("/api/v1/merchant-portal/ticket-settlements").with(shop)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[?(@.ar_ap_item_id == '" + paid + "')].display_label", contains("通票分账（支付通路费追溯补付）")))
                .andExpect(jsonPath("$.data[?(@.ar_ap_item_id == '" + paid + "')].objection_deadline", contains("2026-07-15")))
                .andExpect(jsonPath("$.data[?(@.ar_ap_item_id == '" + paid + "')].designated_pay_day", contains("2026-07-25")));
    }

    /**
     * 作废重开冲小：根行在追溯台账的服务费追收被冲正（同向负额）并重述成小额，冲正行、重述行随根行留在追溯那一行，净额 800，不回「门票综合服务费」；
     * 退租清退（追-23、追-56）按整链未付相加 800、逐笔只抵重述行（已被冲正的原行不列），截止月之前的不算。
     */
    @Test
    void voidedAndReissuedRetroServiceFeeStaysOnRetroLine() throws Exception {
        String label = "门票综合服务费（门票综合服务费追溯追收）";
        String root = item("receivable", "single_bar_service_fee", 1_000, null, label);
        retro(root, "collect");
        item("receivable", "single_bar_service_fee", -1_000, root, null);
        String restated = item("receivable", "single_bar_service_fee", 800, root, null);

        feeStatement("2026-06").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.bill.lines[?(@.fee_name == '" + label + "（所属 2026 年 5 月）')].amount_cent", contains(800)))
                .andExpect(jsonPath("$.data.bill.lines[?(@.fee_name == '门票综合服务费')]").isEmpty());
        assertThat(contracts.sumUnpaidSettlementArForMerchant(merchant, YearMonth.of(2026, 6))).isEqualTo(800L);
        assertThat(contracts.unpaidSettlementArForMerchant(merchant, YearMonth.of(2026, 6)).keySet()).containsExactly(restated);
        assertThat(contracts.sumUnpaidSettlementArForMerchant(merchant, YearMonth.of(2026, 5))).isZero();
    }

    // ── 请求与造数 ─────────────────────────────────────────────────────────────────────────

    private ResultActions feeStatement(String month) throws Exception {
        RequestPostProcessor shop = staffs.staff("usr_rtb_" + sfx + "_" + (++seq), "staff", null, merchant, "merchant.billing.view");
        return mockMvc.perform(get("/api/v1/merchant-portal/fee-statement").param("month", month).with(shop));
    }

    /** 往来对方为本商户的台账行（执行月 2026-06、未付）；origin 非空即冲正链上的冲正或重述行。 */
    private String item(String direction, String source, long amount, String origin, String label) {
        String id = "arap_rtb_" + sfx + "_" + (++seq);
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,"
                + " unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, origin_item_id, display_label)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, 'CNY', DATE '2026-07-25', '2026-06', ?, now(), now(), ?, ?, ?)",
                id, id, direction, merchant, source, id, amount, amount,
                "receivable".equals(direction) ? "pending_collection" : "pending_payment", merchant, origin, label);
        return id;
    }

    /** 追溯台账一行（差额行、所属 2026-05）。 */
    private void retro(String itemId, String baseSide) {
        jdbc.update("INSERT INTO settlement_config_retro_ledger (ar_ap_item_id, application_id, entry, base_side, original_months)"
                + " VALUES (?, ?, 'adjust', ?, ARRAY['2026-05']::text[])", itemId, app, baseSide);
    }
}
