package com.complex.platform.finance;

// 文件版本：V0.08

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.entry;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.LockedBackfillFixture;
import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 Q 段第 138 条 138-R3（ENUM:257「未计收服务费的商户（餐饮、零售等），其通票或券核销划归本商户并已完成结算的部分计入」；
 * BSM:1347「未计收服务费的商户其已完成结算的部分计入」；BSM:751「域主管公司出资的免费权益按锁定内部结算价核销后结算，未核销不结算」；
 * DEC-R8-98-06「券核销结算金额＝平台按内部结算价付给核销商户的钱，对未计收服务费的商户按既有裁决计入其营业额」）：
 * 餐饮商户按内部结算价已付讫的统一券与通票合作方券结算金额进营业额抽成基数，按付款时点归期；未付讫、他店、外部伙伴与酒吧商户的不计。
 * 核销、登记付款与出抽成账单按后台真实请求形状（蛇形键）走真实入口与真实授权链。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class VoucherSettlementTurnoverRentJdbcTests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private FinanceService finance;

    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String project = "vst_prj_" + s;
    private final String catering = "vst_cat_" + s;
    private final String bar = "vst_bar_" + s;
    private final String contract = "vst_contract_" + s;
    private final String rule = "vst_rule_" + s;
    private final String barContract = "vst_bar_contract_" + s;

    private RequestPostProcessor cashier;
    private RequestPostProcessor admin;

    @BeforeEach
    void seed() {
        com.complex.platform.support.InternalPayDayFixtures.seed(jdbc);
        MerchantFeeScheduleFixture.seed(jdbc, project);
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','券结算抽成综合体','active',now(),now())", project);
        merchant(catering, "券结算餐厅", "catering");
        merchant(bar, "券结算酒吧", "bar");
        // 抽成规则：10%、无保底，已复核生效。
        rule(rule, contract, catering);
        rule("vst_bar_rule_" + s, barContract, bar);
        StaffRequestFixture staffs = new StaffRequestFixture(jdbc);
        cashier = staffs.staff("usr_vst_cashier_" + s, "staff", project, catering, "customer.voucher.redeem");
        admin = staffs.staff("usr_vst_admin_" + s, "platform_admin", project, null,
                "finance.payment.register", "ticket.entitlement.manage", "verification.execute",
                "finance.ar_ap.manage");
    }

    /**
     * ① 主管公司出资的店内实物券（内部结算价 3000）由餐厅店员核销 → 挂 partner_voucher 应付；未付讫时不计 → 财务 7 月付讫 →
     * 合同页出 7 月抽成账单：3000 × 10% = 300；8 月不计。
     */
    @Test
    void paidInternalPriceVoucherSettlementIsBilledAsTurnoverRent() throws Exception {
        String item = "vst_item_" + s;
        String location = "vst_loc_" + s;
        jdbc.update("INSERT INTO inventory_items (id, item_name, item_type, unit, status, merchant_id, created_at, updated_at)"
                + " VALUES (?, '招牌套餐', 'gift', '份', 'active', ?, now(), now())", item, catering);
        jdbc.update("INSERT INTO inventory_stock_balances (id, item_id, location_id, quantity, reserved_quantity, available_quantity, updated_at, merchant_id)"
                + " VALUES (?, ?, ?, 5, 0, 5, now(), ?)", "vst_bal_" + s, item, location, catering);
        String traceCode = "VST-TRC-" + s;
        jdbc.update("INSERT INTO inventory_trace_codes (id, trace_code, item_id, merchant_id, status) VALUES (?, ?, ?, ?, 'registered')",
                "vst_trc_" + s, traceCode, item, catering);
        String definition = "vdef_vst_" + s;
        jdbc.update("INSERT INTO voucher_definitions (id, name, voucher_kind, redeem_method, settlement_mode, merchant_id, inventory_item_id,"
                + " stock_location_id, stock_quantity, internal_price_cent, valid_days, status, transferable)"
                + " VALUES (?, '主管公司招待套餐券', 'in_store_goods', 'in_store_staff', 'internal_price', ?, ?, ?, 1, 3000, 30, 'active', TRUE)",
                definition, catering, item, location);
        String instance = "vi_vst_" + s;
        jdbc.update("INSERT INTO voucher_instances (id, definition_id, customer_id, code, source_type, source_ref, status, issued_at,"
                + " expires_at) VALUES (?, ?, ?, ?, 'marketing_grant', 'vgrant_vst', 'issued', now(), now() + interval '30 days')",
                instance, definition, "cust_vst_" + s, "VC" + instance);

        mockMvc.perform(post("/api/v1/vouchers/redemptions").with(cashier).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "vst-redeem-" + s,
                                "voucher_instance_id", instance, "trace_codes", List.of(traceCode)))))
                .andExpect(status().isOk());
        String payable = payableOf(catering);
        assertThat(finance.computePeriodTurnoverRent(catering, contract, "2026-07")).isZero();

        pay(payable, 3000, "2026-07-15T06:00:00Z").andExpect(status().isOk());

        contract(contract, catering);
        periodBills(contract, "2026-07").andExpect(status().isOk()).andExpect(jsonPath("$.data[0].amount_cent").value(300));
        assertThat(finance.computePeriodTurnoverRent(catering, contract, "2026-08")).isZero();
    }

    /** ② 通票内含、以内部采购价结算给本综合体餐厅的合作方券（2000）对账回流核销 → 付讫当月计入：2000 × 10% = 200。 */
    @Test
    void paidPartnerVoucherSettlementForMerchantCounts() throws Exception {
        contract(contract, catering);
        importPartnerVoucher(null, 2000);
        String payable = payableOf(catering);
        assertThat(finance.computePeriodTurnoverRent(catering, contract, "2026-07")).isZero();

        pay(payable, 2000, "2026-07-20T06:00:00Z").andExpect(status().isOk());

        assertThat(finance.computePeriodTurnoverRent(catering, contract, "2026-07")).isEqualTo(200L);
    }

    /** 配一种由本餐厅提供、按内部采购价 cent 结算的合作方券，出在 orderProject 的票单上，7 月 18 日对账回流核销。 */
    private void importPartnerVoucher(String orderProject, long cent) throws Exception {
        String template = "et_vst_" + s;
        String ticketType = "tt_vst_" + s;
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, created_at, updated_at)"
                + " VALUES (?, '通票含餐厅套餐券', 'voucher', 1, 0, 'active', now(), now())", template);
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, status, created_at, updated_at)"
                + " VALUES (?, '含餐通票', 'fixed', 'active', now(), now())", ticketType);
        jdbc.update("INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, pay_status, issue_status, status,"
                + " created_at, updated_at, project_id) VALUES (?, ?, ?, 1, 'web', 0, 'paid', 'issued', 'created', now(), now(), ?)",
                "order_vst_" + s, "ONO_VST_" + s, ticketType, orderProject);
        String code = "PV-VST-" + s;
        jdbc.update("INSERT INTO issued_entitlements (id, ticket_type_id, order_id, entitlement_template_id, entitlement_code, entitlement_type,"
                + " total_times, used_times, status, valid_from, valid_to, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, 'voucher', 1, 0, 'active', now() - interval '1 day', now() + interval '30 days', now(), now())",
                "ie_vst_" + s, ticketType, "order_vst_" + s, template, code);

        mockMvc.perform(post("/api/v1/ticketing/partner-vouchers/configs").with(admin).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "vst-pvc-" + s, "entitlement_template_id", template,
                                "settlement_mode", "internal_purchased", "partner_kind", "merchant", "partner_id", catering,
                                "internal_price_cent", cent))))
                .andExpect(status().isOk());
        mockMvc.perform(post("/api/v1/ticketing/partner-vouchers/redemptions").with(admin).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "vst-pvr-" + s, "entitlement_code", code,
                                "redeemed_at", "2026-07-18T04:00:00Z", "external_redemption_ref", "POS-VST-" + s,
                                "source", "reconciliation_file"))))
                .andExpect(status().isOk());
    }

    /**
     * 第 1211 条（ENUM:257「营业额＝该商户当期在本综合体内含税实收成交总额」）：餐厅在甲、乙两个综合体各有一份 8% 的合同。7 月票单在乙的合作方券付讫 2,000 元
     * 只进乙，全平台一张的通票月结单应付行没有综合体，3,000 元归主项目甲；8 月乙的追溯补差 600 元、对那张券的追收 500 元也只进乙。
     */
    @Test
    void settlementsOfAnotherComplexStayInItsOwnContract() throws Exception {
        String other = project + "_b";
        MerchantFeeScheduleFixture.seed(jdbc, other);
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','券结算抽成乙综合体','active',now(),now())", other);
        jdbc.update("INSERT INTO merchant_projects (merchant_id, project_id) VALUES (?, ?)", catering, other);
        contract(contract, catering);
        String second = contract + "_b";
        contract(second, catering);
        jdbc.update("UPDATE contracts SET project_id = ? WHERE id = ?", other, second);
        rule(rule + "_b", second, catering);
        jdbc.update("UPDATE turnover_rent_rules SET rate_bps = 800 WHERE merchant_id = ?", catering);
        importPartnerVoucher(other, 200_000);
        String voucher = payableOf(catering);
        pay(voucher, 200_000, "2026-07-20T06:00:00Z").andExpect(status().isOk());
        paid(item("td", "payable", catering, "ticket_distribution", 300_000), "td", 300_000, JUL);
        String topUp = retroItem("t", "payable", "partner_voucher", 60_000, null, AUG);
        String collect = voucherRetroCollect("vb", catering, voucher, 200_000, 50_000);
        jdbc.update("UPDATE ar_ap_items SET project_id = ? WHERE id IN (?, ?)", other, topUp, collect);
        paid(collect, "vb_rc", 50_000, AUG);
        for (String period : List.of("2026-07", "2026-08")) {
            periodBills(contract, period).andExpect(status().isOk());
            periodBills(second, period).andExpect(status().isOk());
        }

        assertThat(rents("2026-07", "2026-08")).containsExactly(24_000L, 0L);
        assertThat(List.of(rentBill(second, "2026-07"), rentBill(second, "2026-08"))).containsExactly(16_000L, 4_800L);
        assertThat(jdbc.queryForList("SELECT project_id || ' ' || amount_cent FROM ar_ap_items WHERE source_type = 'turnover_rent_reversal'"
                + " AND counterparty_id = ?", String.class, catering)).containsExactly(other + " 4000");
    }

    /**
     * ③ 本餐厅 7 月付讫 1000 计入；本餐厅未付讫的、他店的、外部伙伴的券结算应付与本餐厅其他来源的付款不计 → 100。
     * 酒吧计收门票综合服务费，其券结算付讫 5000 不计 → 0。
     */
    @Test
    void onlyThisNonBarMerchantsPaidVoucherSettlementCounts() {
        contract(contract, catering);
        Instant july = Instant.parse("2026-07-12T06:00:00Z");
        String other = "vst_cat_other_" + s;
        merchant(other, "他店餐厅", "catering");
        payable("own", catering, "partner_voucher", 1000, july);
        payable("unpaid", catering, "partner_voucher", 4000, null);
        payable("other", other, "partner_voucher", 6000, july);
        payable("external", "ext_partner_vst_" + s, "partner_voucher", 7000, july);
        payable("refund", catering, "refund", 8000, july);
        payable("bar", bar, "partner_voucher", 5000, july);

        assertThat(finance.computePeriodTurnoverRent(catering, contract, "2026-07")).isEqualTo(100L);
        assertThat(finance.computePeriodTurnoverRent(bar, barContract, "2026-07")).isZero();
    }

    /**
     * 第十八批 X 段第 175 条 175-R1（ENUM:257「未计收服务费的商户（餐饮、零售等），其通票或券核销划归本商户并已完成结算的部分计入」；
     * 138-R3 补记「未付讫的部分到付讫当期再计」）：本餐厅 7 月付讫的通票分账专属直付 1000 与补偿履约结算 500 计入，7 月收回的通票分账追收 300
     * 与补偿应付追收 100 相抵；7 月未付讫、8 月付讫的通票分账 2000 只进 8 月；付给酒吧的通票分账不计。
     * 7 月 (1000＋500−300−100) × 10% = 110，8 月 2000 × 10% = 200，酒吧 0。
     */
    @Test
    void paidTicketDistributionAndCompensationSettlementsCountNetOfRecoveries() {
        contract(contract, catering);
        Instant july = Instant.parse("2026-07-12T06:00:00Z");
        payable("td", catering, "ticket_distribution", 1000, july);
        payable("cf", catering, "compensation_fulfillment", 500, july);
        payable("tdr", catering, "ticket_distribution_recovery", 300, july);
        payable("cfr", catering, "compensation_fulfillment_recovery", 100, july);
        payable("td_aug", catering, "ticket_distribution", 2000, Instant.parse("2026-08-12T06:00:00Z"));
        payable("td_bar", bar, "ticket_distribution", 1000, july);

        assertThat(finance.computePeriodTurnoverRent(catering, contract, "2026-07")).isEqualTo(110L);
        assertThat(finance.computePeriodTurnoverRent(catering, contract, "2026-08")).isEqualTo(200L);
        assertThat(finance.computePeriodTurnoverRent(bar, barContract, "2026-07")).isZero();
    }

    /**
     * 第十八批 BR 段第 357 条 357-R5（ENUM:257「未计收服务费的商户（餐饮、零售等），其通票或券核销划归本商户并已完成结算的部分计入。」；PGM:430「纯游乐业务
     * 不向娱乐平台公司支付门票综合服务费。」）：游乐商户 7 月付讫的游乐域内结算应付 3000 计入，同来源追收应收 7 月收回 1000 相抵；合同页出 7 月抽成账单：
     * (3000−1000) × 10% = 200。修复前不计：账单金额断言红。
     */
    @Test
    void paidAmusementDomainSettlementIsBilledAsTurnoverRentNetOfRecovery() throws Exception {
        String amusement = "vst_amu_" + s;
        String amusementContract = "vst_amu_contract_" + s;
        merchant(amusement, "券结算游乐商户", "amusement");
        rule("vst_amu_rule_" + s, amusementContract, amusement);
        Instant july = Instant.parse("2026-07-12T06:00:00Z");
        payable("ads", amusement, "amusement_domain_settlement", 3000, july);
        String recovery = "vst_ar_ads_" + s;
        jdbc.update("INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,unpaid_amount_cent,due_date,"
                + "status,created_at,updated_at) VALUES(?,?,'receivable',?,'amusement_domain_settlement',?,1000,1000,'2026-07-31','open',now(),now())",
                recovery, recovery, amusement, recovery);
        jdbc.update("INSERT INTO ar_ap_payments(id,ar_ap_item_id,amount_cent,payment_method,payment_time,created_at)"
                + " VALUES(?,?,1000,'bank_transfer',?,now())", "vst_pay_ar_ads_" + s, recovery, Timestamp.from(july));

        contract(amusementContract, amusement);
        periodBills(amusementContract, "2026-07").andExpect(status().isOk()).andExpect(jsonPath("$.data[0].amount_cent").value(200));
    }

    // ---------- 第十八批 DH 段第 395 条 E1P-R8（追-180） ----------

    /**
     * 追-180「补按当月档，退按原月档（现在别的追收都按当月冲，改就一起改）」；ENUM:257「冲正金额一律按该笔款项在其原账期实际计费时所适用的档位与费率原额冲回，
     * 不按冲正发生当期的档位与费率重算」。档位：累计 1,000,000 分以内 8%，以上 10%。7 月付券结算 60,000（全在 8% 档）→ 出 7 月账 4,800、该笔付款留快照；
     * 8 月另付 2,000,000，8 月收回这张券的内部结算价追溯追收 50,000 → 8 月抽成 180,000（基数不减），另挂营业额抽成冲正应付 4,000（50,000 × 8%）。
     * 旧码：付款不留快照、券的追收不在取数里，没有冲正应付，红。
     */
    @Test
    void recoveryIsReversedAtOriginalMonthTier() throws Exception {
        contract(contract, catering);
        tiers(rule);
        String voucher = item("v60", "payable", catering, "partner_voucher", 60_000);
        String julyPay = paid(voucher, "v60", 60_000, JUL);
        periodBills(contract, "2026-07").andExpect(status().isOk());
        assertThat(rentBill(contract, "2026-07")).isEqualTo(4_800L);
        assertThat(jdbc.queryForList("SELECT period, net_amount_cent, segments = ?::jsonb AS segments_match FROM turnover_rent_sale_snapshots"
                + " WHERE source_kind = 'voucher_settlement' AND source_id = ?", "[{\"rate_bps\":800,\"amount_cent\":60000}]", julyPay))
                .containsExactly(Map.of("period", "2026-07", "net_amount_cent", 60_000L, "segments_match", true));

        paid(item("big", "payable", catering, "partner_voucher", 2_000_000), "big", 2_000_000, AUG);
        String collect = voucherRetroCollect("v60", catering, voucher, 60_000, 50_000);
        String receipt = paid(collect, "v60_rc", 50_000, AUG.plusSeconds(86_400 * 10));
        periodBills(contract, "2026-08").andExpect(status().isOk());

        assertThat(rentBill(contract, "2026-08")).isEqualTo(180_000L);
        assertThat(reversals(catering)).containsOnly(entry(receipt + "|" + julyPay, 4_000L));
    }

    /** 原付款与收回都在 7 月 → 从那笔里减：7 月 (3000−1000) × 10% = 200、那笔付款快照净额 2000，没有冲正应付（357-R5 同期相抵照旧）。旧码券的追收不计，300，红。 */
    @Test
    void sameMonthNetsOnTheSale() throws Exception {
        contract(contract, catering);
        String voucher = item("v3", "payable", catering, "partner_voucher", 3_000);
        String pay = paid(voucher, "v3", 3_000, JUL);
        paid(voucherRetroCollect("v3", catering, voucher, 3_000, 1_000), "v3_rc", 1_000, JUL.plusSeconds(86_400 * 5));

        periodBills(contract, "2026-07").andExpect(status().isOk());
        assertThat(rentBill(contract, "2026-07")).isEqualTo(200L);
        assertThat(jdbc.queryForObject("SELECT net_amount_cent FROM turnover_rent_sale_snapshots WHERE source_kind = 'voucher_settlement'"
                + " AND source_id = ?", Long.class, pay)).isEqualTo(2_000L);
        assertThat(reversals(catering)).isEmpty();
    }

    /** 追收找不到原付款（原单还没付）→ 在收回当月减：8 月 (5000−1000) × 10% = 400，没有冲正应付（175-R1 照旧）；8 月那笔付款快照 5000 不被减。旧码 500，红。 */
    @Test
    void unpaidOriginFallsBackToCurrentMonth() throws Exception {
        contract(contract, catering);
        String voucher = item("vu", "payable", catering, "partner_voucher", 3_000);
        String pay = paid(item("vq", "payable", catering, "partner_voucher", 5_000), "vq", 5_000, AUG);
        paid(voucherRetroCollect("vu", catering, voucher, 3_000, 1_000), "vu_rc", 1_000, AUG.plusSeconds(86_400 * 10));

        periodBills(contract, "2026-08").andExpect(status().isOk());
        assertThat(rentBill(contract, "2026-08")).isEqualTo(400L);
        assertThat(jdbc.queryForObject("SELECT net_amount_cent FROM turnover_rent_sale_snapshots WHERE source_kind = 'voucher_settlement'"
                + " AND source_id = ?", Long.class, pay)).isEqualTo(5_000L);
        assertThat(reversals(catering)).isEmpty();
    }

    /**
     * 「改就一起改」：①月结撤销追收 5,000 拆两张原月单（7 月单 −3,000、8 月单 −2,000，两笔专属直付分别在 8 月 8% 档、9 月 10% 档付出），10 月收回 → 冲回 240、200；
     * ②补偿已付追收 4,000（原补偿应付 8 月 8% 档付出）10 月收回 → 冲回 320；③游乐跨月追收 1,000（原应付 8 月付出、游乐商户 10%）10 月收回 → 冲回 100。
     * 10 月两家基数都不减。只改追溯那一类、这三类仍在收回当月减即红。
     */
    @Test
    void otherRecoveriesToo() throws Exception {
        contract(contract, catering);
        tiers(rule);
        String july = bill("jul", "2026-07-01");
        String august = bill("aug", "2026-08-01");
        String a = item("excl_jul", "payable", catering, "ticket_distribution", 3_000);
        settlementItem("excl_jul", july, catering, "exclusive_full", 3_000, a);
        String b = item("excl_aug", "payable", catering, "ticket_distribution", 2_000);
        settlementItem("excl_aug", august, catering, "exclusive_full", 2_000, b);
        String payA = paid(a, "excl_jul", 3_000, AUG);
        String comp = item("comp", "payable", catering, "compensation_fulfillment", 4_000);
        String payComp = paid(comp, "comp", 4_000, AUG.plusSeconds(3_600));
        paid(item("big", "payable", catering, "partner_voucher", 1_000_000), "big", 1_000_000, SEP);
        String payB = paid(b, "excl_aug", 2_000, SEP.plusSeconds(86_400 * 5));
        // ① 10 月单上的追收明细，按原月单拆分
        String recovery = settlementItem("rcv", bill("oct", "2026-10-01"), catering, "exclusive_recovery", -5_000, null);
        jdbc.update("INSERT INTO settlement_item_recoveries (item_id, original_bill_id, amount_cent) VALUES (?, ?, -3000), (?, ?, -2000)",
                recovery, july, recovery, august);
        String receiptMonthly = paid(item("rcv", "receivable", catering, "ticket_distribution_recovery", recovery, 5_000), "rcv", 5_000, OCT);
        // ② 冲正行回指原补偿应付，追收的来源是冲正行
        String reversal = "vst_ap_comp_rev_" + s;
        jdbc.update("INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,paid_amount_cent,unpaid_amount_cent,"
                + "due_date,status,created_at,updated_at,origin_item_id) SELECT ?,?,direction,counterparty_id,source_type,source_id,-amount_cent,"
                + "-amount_cent,0,due_date,'reversed',now(),now(),id FROM ar_ap_items WHERE id = ?", reversal, reversal, comp);
        String receiptComp = paid(item("comp_rc", "receivable", catering, "compensation_fulfillment_recovery", reversal, 4_000), "comp_rc", 4_000,
                OCT.plusSeconds(3_600));
        // ③ 游乐：8 月入场结算行挂原应付，10 月撤销行挂跨月追收
        String park = "vst_park_" + s;
        merchant(park, "券结算碰碰车", "amusement");
        rule("vst_park_rule_" + s, "vst_park_contract_" + s, park);
        contract("vst_park_contract_" + s, park);
        String amusement = item("ads", "payable", park, "amusement_domain_settlement", 1_000);
        // 第 862 条：原应付锁账后连补两次，付在第二次的重述行上（它回指第一次的重述行），照样找得到这笔付款
        String payAmusement = paid(LockedBackfillFixture.restate(jdbc, LockedBackfillFixture.restate(jdbc, amusement, 1_200), 1_000), "ads", 1_000, AUG);
        String amusementRecovery = item("adr", "receivable", park, "amusement_domain_settlement", 1_000);
        jdbc.update("INSERT INTO amusement_domain_settlement_lines (id, verification_id, kind, amusement_project_id, project_id, provider_merchant_id,"
                + " payer_entity_id, amount_cent, price_catalog_entry_id, business_at, business_date, ar_ap_item_id, posted_at)"
                + " VALUES (?, ?, 'settled', 'ap_vst', ?, ?, 'be_vst_amu', 1000, 'ipc_vst', ?, DATE '2026-07-20', ?, now()),"
                + " (?, ?, 'reversed', 'ap_vst', ?, ?, 'be_vst_amu', -1000, 'ipc_vst', ?, DATE '2026-09-20', ?, now())",
                "adsl_vst_s_" + s, "v_vst_" + s, project, park, Timestamp.from(JUL), amusement,
                "adsl_vst_r_" + s, "v_vst_" + s, project, park, Timestamp.from(SEP), amusementRecovery);
        String receiptAmusement = paid(amusementRecovery, "adr", 1_000, OCT);

        for (String month : List.of("2026-08", "2026-09", "2026-10")) {
            periodBills(contract, month).andExpect(status().isOk());
            periodBills("vst_park_contract_" + s, month).andExpect(status().isOk());
        }
        assertThat(rentBill(contract, "2026-09")).isEqualTo(80_000L + 200L);
        assertThat(reversals(catering)).containsOnly(entry(receiptMonthly + "|" + payA, 240L), entry(receiptMonthly + "|" + payB, 200L),
                entry(receiptComp + "|" + payComp, 320L));
        assertThat(reversals(park)).containsOnly(entry(receiptAmusement + "|" + payAmusement, 100L));
    }

    /** 裁决 36「原月按保底收租的，该月销售跨月退款不冲回」：7 月按保底 50,000 收 → 该笔付款快照记按保底；8 月收回追收 4,000 不冲回、也不减 8 月基数（60,000）。 */
    @Test
    void minimumMonthNotReversed() throws Exception {
        contract(contract, catering);
        jdbc.update("UPDATE turnover_rent_rules SET min_amount_cent = 50000 WHERE id = ?", rule);
        String voucher = item("vm", "payable", catering, "partner_voucher", 10_000);
        String pay = paid(voucher, "vm", 10_000, JUL);
        periodBills(contract, "2026-07").andExpect(status().isOk());
        assertThat(rentBill(contract, "2026-07")).isEqualTo(50_000L);
        assertThat(jdbc.queryForObject("SELECT billed_by_minimum FROM turnover_rent_sale_snapshots WHERE source_kind = 'voucher_settlement'"
                + " AND source_id = ?", Boolean.class, pay)).isTrue();

        paid(item("vm_aug", "payable", catering, "partner_voucher", 600_000), "vm_aug", 600_000, AUG);
        paid(voucherRetroCollect("vm", catering, voucher, 10_000, 4_000), "vm_rc", 4_000, AUG.plusSeconds(86_400 * 10));
        periodBills(contract, "2026-08").andExpect(status().isOk());
        assertThat(rentBill(contract, "2026-08")).isEqualTo(60_000L);
        assertThat(reversals(catering)).isEmpty();
    }

    /**
     * 追收 10,000 分两次收 4,000、6,000：先出 8 月 → 原付款所在 7 月还没出账，409 TURNOVER_RENT_ORIGIN_UNBILLED；出完 7 月再出 8 月 → 两次各按份额冲 320、480，
     * 合计恰为 10,000 × 8%。
     */
    @Test
    void partialReceipts() throws Exception {
        contract(contract, catering);
        tiers(rule);
        String voucher = item("vp", "payable", catering, "partner_voucher", 10_000);
        String pay = paid(voucher, "vp", 10_000, JUL);
        String collect = voucherRetroCollect("vp", catering, voucher, 10_000, 10_000);
        String first = paid(collect, "vp_rc1", 4_000, AUG);
        String second = paid(collect, "vp_rc2", 6_000, AUG.plusSeconds(86_400 * 10));

        periodBills(contract, "2026-08").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("TURNOVER_RENT_ORIGIN_UNBILLED"))
                .andExpect(jsonPath("$.message").value("退款或追收所属原账期 2026-07 的营业额抽成尚未出账，请先出原账期"));
        periodBills(contract, "2026-07").andExpect(status().isOk());
        periodBills(contract, "2026-08").andExpect(status().isOk());
        assertThat(reversals(catering)).containsOnly(entry(first + "|" + pay, 320L), entry(second + "|" + pay, 480L));
    }

    /** 酒吧计收门票综合服务费，券结算付款与同类追收都不进抽成任何一侧：7 月、8 月都是 0，不留快照、不挂冲正（追-129）。 */
    @Test
    void barUnaffected() {
        String voucher = item("vb", "payable", bar, "partner_voucher", 5_000);
        paid(voucher, "vb", 5_000, JUL);
        paid(voucherRetroCollect("vb", bar, voucher, 5_000, 2_000), "vb_rc", 2_000, AUG);

        assertThat(finance.computePeriodTurnoverRent(bar, barContract, "2026-07")).isZero();
        assertThat(finance.computePeriodTurnoverRent(bar, barContract, "2026-08")).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM turnover_rent_sale_snapshots WHERE merchant_id = ?", Integer.class, bar)).isZero();
        assertThat(reversals(bar)).isEmpty();
    }

    // ---------- 第 1221 条（ENUM:257「餐饮、零售商户因费率追溯补得的差额，按执行当月的档位计入抽成；追溯退回的，按原账期的档位冲回」） ----------

    /**
     * 7 月券结算 12,000 元，7 月执行补差 600 元、没付，7 月账就是 1,060；补差 8 月才付，8 月只按自己的 3,000 元收 240；9 月向店家收回这 600 元，按 7 月的
     * 10% 冲 60，9 月自己的 1,000 元照收 80。改前 7 月 1,000、8 月 288、9 月冲 48。
     */
    @Test
    void topUpCountsInTheMonthItIsExecuted() throws Exception {
        contract(contract, catering);
        tiers(rule);
        voucherPaid(1_200_000, JUL);
        String topUp = retroItem("t", "payable", "partner_voucher", 60_000, null, JUL.plusSeconds(86_400 * 10));
        periodBills(contract, "2026-07").andExpect(status().isOk());
        paid(topUp, "t", 60_000, AUG);
        voucherPaid(300_000, AUG);
        periodBills(contract, "2026-08").andExpect(status().isOk());
        String receipt = paid(retroItem("tr", "receivable", "partner_voucher", 60_000, topUp, SEP), "tr", 60_000, SEP);
        voucherPaid(100_000, SEP);
        periodBills(contract, "2026-09").andExpect(status().isOk());

        assertThat(rents("2026-07", "2026-08", "2026-09")).containsExactly(106_000L, 24_000L, 8_000L);
        assertThat(reversals(catering)).containsOnly(entry(receipt + "|" + topUp, 6_000L));
    }

    /** 补差 7 月执行、7 月又收回：两头抵掉，7 月只按另外的 12,000 元收 1,000，不出冲正。改前只减不加，940。 */
    @Test
    void topUpTakenBackInTheSameMonthNetsToZero() throws Exception {
        contract(contract, catering);
        tiers(rule);
        voucherPaid(1_200_000, JUL);
        String topUp = retroItem("t", "payable", "partner_voucher", 60_000, null, JUL.plusSeconds(86_400 * 10));
        paid(retroItem("tr", "receivable", "partner_voucher", 60_000, topUp, JUL.plusSeconds(86_400 * 12)), "tr", 60_000, JUL.plusSeconds(86_400 * 15));

        periodBills(contract, "2026-07").andExpect(status().isOk());
        assertThat(rents("2026-07")).containsExactly(100_000L);
        assertThat(reversals(catering)).isEmpty();
    }

    /**
     * 7 月的账出完了，8 月才执行补差 600 元：7 月账单不变，8 月收 48。9 月付在补录过的重述行上，不再算一遍；9 月付还店家的 100 元（先追收、后冲回，不是补差）
     * 照旧按付款月收 8。
     */
    @Test
    void topUpExecutedLaterLeavesTheBilledMonthAlone() throws Exception {
        contract(contract, catering);
        tiers(rule);
        voucherPaid(1_200_000, JUL);
        periodBills(contract, "2026-07").andExpect(status().isOk());
        String topUp = retroItem("t", "payable", "partner_voucher", 60_000, null, AUG);
        periodBills(contract, "2026-08").andExpect(status().isOk());
        paid(LockedBackfillFixture.restate(jdbc, topUp, 60_000), "t", 60_000, SEP);
        String collected = retroItem("c", "receivable", "partner_voucher", 10_000, null, AUG);
        paid(retroItem("cr", "payable", "partner_voucher", 10_000, collected, SEP), "cr", 10_000, SEP);
        periodBills(contract, "2026-09").andExpect(status().isOk());

        assertThat(rents("2026-07", "2026-08", "2026-09")).containsExactly(100_000L, 4_800L, 800L);
        assertThat(finance.computePeriodTurnoverRent(catering, contract, "2026-07")).isEqualTo(100_000L);
    }

    /** 补偿补差 600 元 7 月执行、没付，8 月分两次各撤销 300：按 7 月的 10% 各冲 30，8 月自己的 1,000 元照收 80。改前补差与撤销都看不见。 */
    @Test
    void cancelledUnpaidTopUpIsReversedAtTheExecutionMonthTier() throws Exception {
        contract(contract, catering);
        tiers(rule);
        voucherPaid(1_200_000, JUL);
        String topUp = retroItem("c", "payable", "compensation_fulfillment", 60_000, null, JUL.plusSeconds(86_400 * 10));
        periodBills(contract, "2026-07").andExpect(status().isOk());
        String first = cancel(topUp, "c1", 30_000, AUG);
        String second = cancel(first.replace("arap_rtx_", "arap_rtc_"), "c2", 0, AUG.plusSeconds(86_400));
        voucherPaid(100_000, AUG);
        periodBills(contract, "2026-08").andExpect(status().isOk());

        assertThat(rents("2026-07", "2026-08")).containsExactly(106_000L, 8_000L);
        assertThat(reversals(catering)).containsOnly(entry(first, 3_000L), entry(second, 3_000L));
    }

    /** 补偿补差 600 元 7 月执行，8 月付了 400，9 月撤销：没付的 200 冲 20，付过的 400 收回来冲 40，合计正好是 7 月收的 60。 */
    @Test
    void partlyPaidTopUpIsReversedOnce() throws Exception {
        contract(contract, catering);
        tiers(rule);
        voucherPaid(1_200_000, JUL);
        String topUp = retroItem("c", "payable", "compensation_fulfillment", 60_000, null, JUL.plusSeconds(86_400 * 10));
        periodBills(contract, "2026-07").andExpect(status().isOk());
        paid(topUp, "c", 40_000, AUG);
        voucherPaid(100_000, AUG);
        periodBills(contract, "2026-08").andExpect(status().isOk());
        String cancelled = cancel(topUp, "c1", 40_000, SEP);
        String receipt = paid(retroItem("cr", "receivable", "compensation_fulfillment_recovery", 40_000, topUp, SEP), "cr", 40_000, SEP);
        periodBills(contract, "2026-09").andExpect(status().isOk());

        assertThat(rents("2026-07", "2026-08")).containsExactly(106_000L, 8_000L);
        assertThat(reversals(catering)).containsOnly(entry(cancelled, 2_000L), entry(receipt + "|" + topUp, 4_000L));
    }

    /** 7 月按保底 2,000 元计租：8 月撤销 7 月执行的补差不冲，只留记录。 */
    @Test
    void cancelledTopUpOfAMinimumMonthIsOnlyRecorded() throws Exception {
        contract(contract, catering);
        tiers(rule);
        jdbc.update("UPDATE turnover_rent_rules SET min_amount_cent = 200000 WHERE id = ?", rule);
        String topUp = retroItem("c", "payable", "compensation_fulfillment", 60_000, null, JUL);
        periodBills(contract, "2026-07").andExpect(status().isOk());
        String cancelled = cancel(topUp, "c1", 0, AUG);
        periodBills(contract, "2026-08").andExpect(status().isOk());

        assertThat(rents("2026-07", "2026-08")).containsExactly(200_000L, 200_000L);
        assertThat(reversals(catering)).isEmpty();
        assertThat(jdbc.queryForList("SELECT business_id FROM audit_events WHERE event_name = 'finance.turnover_rent.reversal_skipped'"
                + " AND metadata->>'merchant_id' = ?", String.class, catering)).containsExactly(cancelled);
    }

    // ---------- helpers ----------

    /** 餐厅的一笔券结算，at 付讫。 */
    private void voucherPaid(long cent, Instant at) {
        String tag = "v" + at.getEpochSecond();
        paid(item(tag, "payable", catering, "partner_voucher", cent), tag, cent, at);
    }

    private List<Long> rents(String... periods) {
        return java.util.Arrays.stream(periods).map(period -> rentBill(contract, period)).toList();
    }

    /** 追溯挂给餐厅的一条往来（与 RetroLedger 写入同形），at 登记：reverses 为空是差额行，非空是对它的冲回行。返回编号。 */
    private String retroItem(String tag, String direction, String sourceType, long cent, String reverses, Instant at) {
        String id = item(tag, direction, catering, sourceType, cent);
        jdbc.update("INSERT INTO settlement_config_retro_ledger (ar_ap_item_id, application_id, entry, base_side, reverses_item_id, money_kind,"
                + " original_months, created_at) VALUES (?, ?, ?, ?, ?, 'voucher', '{2026-06}', ?)", id, retroApplication(tag + "_" + s),
                reverses == null ? "adjust" : "reversal", "payable".equals(direction) == (reverses == null) ? "pay" : "collect", reverses,
                Timestamp.from(at));
        return id;
    }

    /** 撤销没付的补差（与 InternalPriceRetroPosting.cancelCompensation 写入同形）：at 整条冲掉，还剩 rest 的重述一条。返回冲正行编号。 */
    private String cancel(String current, String tag, long rest, Instant at) {
        String code = tag + "_" + s;
        jdbc.update("""
                INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, unpaid_amount_cent, due_date,
                    status, created_at, updated_at, origin_item_id)
                SELECT v.id, v.id, a.direction, a.counterparty_id, a.source_type, a.source_id, v.cent, v.cent, a.due_date, v.state, now(), now(), a.id
                  FROM ar_ap_items a
                 CROSS JOIN LATERAL (VALUES ('arap_rtx_' || ?, -a.amount_cent, 'reversed'),
                                            ('arap_rtc_' || ?, CAST(? AS bigint), 'pending_payment')) v(id, cent, state)
                 WHERE a.id = ? AND v.cent <> 0
                """, code, code, rest, current);
        jdbc.update("""
                INSERT INTO settlement_config_retro_ledger (ar_ap_item_id, application_id, entry, base_side, money_kind, original_months, created_at)
                SELECT i.id, l.application_id, l.entry, l.base_side, l.money_kind, l.original_months, ?
                  FROM ar_ap_items i JOIN settlement_config_retro_ledger l ON l.ar_ap_item_id = i.origin_item_id WHERE i.origin_item_id = ?
                """, Timestamp.from(at), current);
        return "arap_rtx_" + code;
    }

    /** 一份已执行的内部结算价追溯申请。返回编号。 */
    private String retroApplication(String n) {
        String app = "scra_vst_" + n;
        jdbc.update("INSERT INTO settlement_config_retro_applications (id, config_type, config_id, retro_from, retro_to, reason, status, submitted_by,"
                + " reason_category, fee_label) VALUES (?, 'internal_price_item', ?, DATE '2026-07-01', DATE '2026-07-31', '内部结算价谈定晚',"
                + " 'executed', 'tester', 'late_contract', '内部结算价')", app, "ipc_vst_" + n);
        return app;
    }

    /**
     * 第十八批 DH 段第 395 条 SVC-R12（追-129「酒吧商户的门票票款不进营业额抽成，不管收没收过服务费、追没追溯」）：酒吧门票分账 1000 已付讫、服务费月账单
     * 5000 与追溯从 0% 追到 8% 另挂的补收 3000 7 月都已收回，追溯前后该酒吧营业额抽成都是 0。旧码本来就不含，本例防别人把门票款或服务费塞进抽成基数。
     */
    @Test
    void barTicketMoneyAndRetroServiceFeeNeverEnterTurnoverRent() {
        Instant july = Instant.parse("2026-07-12T06:00:00Z");
        payable("bar_tdx", bar, "ticket_distribution", 1000, july);
        receivable("sbf", "single_bar_service_fee", 5000, july, null);
        long before = finance.computePeriodTurnoverRent(bar, barContract, "2026-07");
        receivable("sbfr", "single_bar_service_fee", 3000, july, "单店门票综合服务费（门票综合服务费追溯追收）");

        assertThat(before).isZero();
        assertThat(finance.computePeriodTurnoverRent(bar, barContract, "2026-07")).isZero();
    }

    /** 酒吧欠平台的一笔应收（服务费），paidAt 收回。 */
    private void receivable(String tag, String sourceType, long amount, Instant paidAt, String label) {
        String id = "vst_ar_" + tag + "_" + s;
        jdbc.update("INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,unpaid_amount_cent,due_date,"
                + "status,created_at,updated_at,display_label) VALUES(?,?,'receivable',?,?,?,?,?,'2026-07-31','open',now(),now(),?)",
                id, id, bar, sourceType, "vst_src_" + tag + "_" + s, amount, amount, label);
        jdbc.update("INSERT INTO ar_ap_payments(id,ar_ap_item_id,amount_cent,payment_method,payment_time,created_at)"
                + " VALUES(?,?,?,'bank_transfer',?,now())", "vst_pay_" + tag + "_" + s, id, amount, Timestamp.from(paidAt));
    }

    private void merchant(String id, String name, String type) {
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,status,project_id,created_at,updated_at) VALUES(?,?,?,'active',?,now(),now())",
                id, name, type, project);
    }

    private void rule(String id, String contractId, String merchantId) {
        jdbc.update("""
                INSERT INTO turnover_rent_rules
                    (id, contract_id, merchant_id, rule_name, rate_bps, min_amount_cent, effective_from, effective_to, status, is_draft)
                VALUES (?, ?, ?, '券结算营业额抽成规则', 1000, 0, DATE '2020-01-01', NULL, 'active', FALSE)
                """, id, contractId, merchantId);
    }

    private String payableOf(String merchantId) {
        return jdbc.queryForObject("SELECT id FROM ar_ap_items WHERE direction = 'payable' AND source_type = 'partner_voucher' AND counterparty_id = ?",
                String.class, merchantId);
    }

    private ResultActions pay(String payable, long amount, String paymentTime) throws Exception {
        // 第十八批 AM 段第 241 条 241-R1：出款前置——该应付已有通过的付款确认（夹具）。
        com.complex.platform.support.PaymentConfirmationFixture.approvedArAp(jdbc, payable);
        return mockMvc.perform(post("/api/v1/finance/ar-ap-items/" + payable + "/payments").with(admin).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("idempotency_key", "vst-pay-" + payable, "amount_cent", amount,
                        "payment_method", "bank_transfer", "payment_time", paymentTime))));
    }

    private void payable(String tag, String counterparty, String sourceType, long amount, Instant paidAt) {
        String id = "vst_ap_" + tag + "_" + s;
        // 175-R1：两类追收台账是应收，其余是应付。
        jdbc.update("INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,unpaid_amount_cent,due_date,"
                + "status,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,'2026-07-31','open',now(),now())",
                id, id, sourceType.endsWith("_recovery") ? "receivable" : "payable", counterparty, sourceType, "vst_src_" + tag + "_" + s,
                amount, amount);
        if (paidAt != null) {
            jdbc.update("INSERT INTO ar_ap_payments(id,ar_ap_item_id,amount_cent,payment_method,payment_time,created_at)"
                    + " VALUES(?,?,?,'bank_transfer',?,now())", "vst_pay_" + tag + "_" + s, id, amount, Timestamp.from(paidAt));
        }
    }

    // ---------- E1P-R8 helpers ----------

    private static final Instant JUL = Instant.parse("2026-07-10T06:00:00Z");
    private static final Instant AUG = Instant.parse("2026-08-10T06:00:00Z");
    private static final Instant SEP = Instant.parse("2026-09-10T06:00:00Z");
    private static final Instant OCT = Instant.parse("2026-10-12T06:00:00Z");

    /** 合同工作台出账用的合同：纯抽成、月租 0，2026 全年生效（id 即抽成规则所挂合同）。 */
    private void contract(String id, String merchantId) {
        jdbc.update("""
                INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date,
                    lifecycle_status, project_id, rent_terms, created_at, updated_at)
                VALUES (?,?,?,?,DATE '2026-01-01',DATE '2026-12-31','effective',?,'{"rentBillingMode":"turnover_only","baseRentCent":0}'::jsonb,now(),now())""",
                id, merchantId, "vst_subj_" + s, "vst_subj_" + s, project);
    }

    /** 累计 1,000,000 分以内 8%，以上 10%。 */
    private void tiers(String ruleId) {
        jdbc.update("INSERT INTO turnover_rent_rule_tiers(id,rule_id,seq,upper_bound_cent,rate_bps) VALUES(?,?,1,1000000,800),(?,?,2,NULL,1000)",
                "vst_tier1_" + s, ruleId, "vst_tier2_" + s, ruleId);
    }

    /** 合同工作台「排租金AR」（ContractWorkbenchPage 发 {period}，adminClient 自动补 idempotency_key 并转蛇形）。 */
    private ResultActions periodBills(String contractId, String period) throws Exception {
        return mockMvc.perform(post("/api/v1/contracts/" + contractId + "/period-bills").with(admin).contentType(MediaType.APPLICATION_JSON)
                .content(json.writeValueAsString(Map.of("period", period, "idempotency_key", "vst-pb-" + UUID.randomUUID()))));
    }

    private Long rentBill(String contractId, String period) {
        return jdbc.queryForList("SELECT amount_cent FROM contract_rent_bills WHERE contract_id = ? AND period = ? AND fee_type = 'rent'",
                Long.class, contractId, period).stream().findFirst().orElse(null);
    }

    /** 该商户的营业额抽成冲正应付：来源（收款编号|原付款编号）→ 金额。 */
    private Map<String, Long> reversals(String merchantId) {
        Map<String, Long> out = new java.util.LinkedHashMap<>();
        jdbc.query("SELECT source_id, amount_cent FROM ar_ap_items WHERE source_type = 'turnover_rent_reversal' AND counterparty_id = ?",
                rs -> {
                    out.put(rs.getString("source_id"), rs.getLong("amount_cent"));
                }, merchantId);
        return out;
    }

    private String item(String tag, String direction, String counterparty, String sourceType, long amount) {
        return item(tag, direction, counterparty, sourceType, "vst_src_r8_" + tag + "_" + s, amount);
    }

    /** 一条往来，未付。返回编号。 */
    private String item(String tag, String direction, String counterparty, String sourceType, String sourceId, long amount) {
        String id = "vst_r8_" + tag + "_" + s;
        jdbc.update("INSERT INTO ar_ap_items(id,item_no,direction,counterparty_id,source_type,source_id,amount_cent,unpaid_amount_cent,due_date,"
                + "status,created_at,updated_at) VALUES(?,?,?,?,?,?,?,?,'2026-07-31','open',now(),now())",
                id, id, direction, counterparty, sourceType, sourceId, amount, amount);
        return id;
    }

    /** 该往来在 at 付出（收回）一笔。返回付款编号。 */
    private String paid(String itemId, String tag, long amount, Instant at) {
        String id = "vst_r8p_" + tag + "_" + s;
        jdbc.update("INSERT INTO ar_ap_payments(id,ar_ap_item_id,amount_cent,payment_method,payment_time,created_at) VALUES(?,?,?,'bank_transfer',?,now())",
                id, itemId, amount, Timestamp.from(at));
        return id;
    }

    /**
     * 一张营销赠券按内部结算价 amount 核销（原应付 originItem），已执行的内部结算价追溯把它追收 collect：申请、执行阶段明细、追收应收与追溯台账，
     * 与 InternalPriceRetroPosting 写入同形。返回追收应收编号。
     */
    private String voucherRetroCollect(String tag, String merchantId, String originItem, long amount, long collect) {
        String n = tag + "_" + s;
        String app = retroApplication(n);
        jdbc.update("INSERT INTO voucher_definitions (id, name, voucher_kind, redeem_method, settlement_mode, merchant_id, face_value_cent,"
                + " internal_price_cent, catalog_item_code, status) VALUES (?, ?, 'merchant_discount', 'in_store_staff', 'internal_price', ?, ?, ?, ?,"
                + " 'active')", "vd_vst_" + n, "追溯券" + n, merchantId, amount, amount, "k_vst_" + n);
        jdbc.update("INSERT INTO voucher_instances (id, definition_id, customer_id, code, source_type, status, issued_at, redeemed_at)"
                + " VALUES (?, ?, 'cus_vst', ?, 'marketing_grant', 'redeemed', now(), now())", "vi_vst_" + n, "vd_vst_" + n, "VR" + n);
        jdbc.update("INSERT INTO voucher_redemption_records (id, voucher_instance_id, definition_id, voucher_kind, customer_id, merchant_id,"
                + " redeem_method, settlement_mode, settlement_amount_cent, ar_ap_item_id, redeemed_at, business_date)"
                + " VALUES (?, ?, ?, 'merchant_discount', 'cus_vst', ?, 'in_store_staff', 'internal_price', ?, ?, now(), DATE '2026-07-05')",
                "vrr_vst_" + n, "vi_vst_" + n, "vd_vst_" + n, merchantId, amount, originItem);
        String receivable = item(tag + "_rc", "receivable", merchantId, "partner_voucher", app + "|rc", collect);
        jdbc.update("INSERT INTO settlement_config_retro_items (application_id, phase, document_type, document_id, business_date, original_amount_cent,"
                + " retro_amount_cent, impact_cent, adjustment_ref, project_id, merchant_id) VALUES (?, 'executed', 'gift_voucher_redemption', ?,"
                + " DATE '2026-07-05', ?, ?, ?, ?, ?, ?)", app, "vrr_vst_" + n, amount, amount - collect, -collect, receivable, project, merchantId);
        jdbc.update("INSERT INTO settlement_config_retro_ledger (ar_ap_item_id, application_id, entry, base_side, money_kind, original_months)"
                + " VALUES (?, ?, 'adjust', 'collect', 'voucher', '{2026-07}')", receivable, app);
        return receivable;
    }

    private String bill(String tag, String periodStart) {
        String id = "sb_vst_" + tag + "_" + s;
        java.time.LocalDate start = java.time.LocalDate.parse(periodStart);
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, comp_service_fee_exclusive_cent, distribution_method, status)"
                + " VALUES (?, ?, ?, ?, 0, 'by_rank_tier', 'confirmed')", id, project, start, start.withDayOfMonth(start.lengthOfMonth()));
        return id;
    }

    private String settlementItem(String tag, String billId, String merchantId, String method, long cent, String arApItemId) {
        String id = "si_vst_" + tag + "_" + s;
        jdbc.update("INSERT INTO settlement_items (id, bill_id, merchant_id, distribution_method, calculated_amount_cent, final_amount_cent, status,"
                + " ar_ap_item_id) VALUES (?, ?, ?, ?, ?, ?, 'posted', ?)", id, billId, merchantId, method, cent, cent, arApItemId);
        return id;
    }
}
