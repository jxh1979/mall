package com.complex.platform.finance;

// 文件版本：V0.06

import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.support.StaffRequestFixture;
import com.jayway.jsonpath.JsonPath;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;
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
 * 第十八批 V 段第 159 条 159-R4 营业额抽成出账闸真库回归。依据：ENUM:190「非最终快照的数据一律不得进入结算、分红、正式提成计算和对账关账」；
 * ENUM:257「营业额＝该商户当期在本综合体内含税实收成交总额，减去当期已成功的退款金额」；第十八批裁决 35「酒吧逐店逐日查；游乐等按综合体逐日查」。
 *
 * <p>夹具随测试事务回滚：综合体与酒吧 B 都建档 2026-06-01；B 有营业额抽成合同（turnover_only，规则 10%）与固定租金合同（fixed_only，月租 100000），
 * 2026-08-10 结清整单 10000。B 的 8 月日结除 08-20 外五类全标；08-20 的日结经真实生成、标记接口（蛇形键）由持 finance.daily_close.lock、
 * 负责范围覆盖该综合体的财务 BP 生成并标除「当日退款与冲正记录」外四类。合同工作台「排租金AR」按前端蛇形键走真实入口与授权链。</p>
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class TurnoverRentFinalSnapshotGateJdbcTests {

    private static final LocalDate AUG_1 = LocalDate.of(2026, 8, 1);
    private static final LocalDate AUG_20 = LocalDate.of(2026, 8, 20);
    private static final LocalDate AUG_31 = LocalDate.of(2026, 8, 31);

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String project = "trg_prj_" + s;
    private final String space = "trg_space_" + s;

    @org.junit.jupiter.api.BeforeEach
    void seedPayDays() {
        MerchantFeeScheduleFixture.seed(jdbc, project);
    }

    // 修复前出账不判五类标记：第一条 409 断言即红（返回 200）。
    @Test
    void turnoverRentIsNotBilledUntilEveryBusinessDayInPeriodHasOrdersAndRefundsMarkedFinal() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at)"
                + " VALUES(?,'complex','抽成闸综合体',?,TIMESTAMPTZ '2026-06-01 00:00:00+08',now())", project, "active");
        jdbc.update("INSERT INTO spaces (id, project_id, space_name, space_type, status, created_at, updated_at)"
                + " VALUES (?, ?, '抽成闸吧台区', 'shop', 'active', now(), now())", space, project);
        String bar = "trg_bar_" + s;
        String barName = "抽成闸酒吧" + s;
        bar(bar, barName, Instant.parse("2026-05-31T16:00:00Z"));
        String turnoverContract = contract("trg_ct_" + s, bar, "turnover_only", 0);
        rule(turnoverContract, bar);
        String fixedContract = contract("trg_cf_" + s, bar, "fixed_only", 100_000);
        seededBill("b", bar, 10_000, Instant.parse("2026-08-10T06:00:00Z"));

        markRangeFinal(jdbc, "bar", bar, AUG_1, AUG_20.minusDays(1));
        markRangeFinal(jdbc, "bar", bar, AUG_20.plusDays(1), AUG_31);
        StaffRequestFixture staffs = new StaffRequestFixture(jdbc);
        RequestPostProcessor financeBp = staffs.staff("usr_trg_bp_" + s, "staff", project, null, "finance.daily_close.lock");
        String close20 = JsonPath.read(mockMvc.perform(post("/api/v1/finance/daily-closes").with(financeBp)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"trg-gen-" + s + "\",\"business_date\":\"" + AUG_20
                                + "\",\"scope_type\":\"bar\",\"scope_id\":\"" + bar + "\"}"))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(), "$.data.id");
        for (String category : List.of("orders_verifications", "production_handover", "attendance", "anomaly_resolutions")) {
            finalMark(financeBp, close20, category, "trg-" + category + "-" + s);
        }

        String notFinal = "以下营业日数据尚未标记为最终，不能出营业额抽成账单：2026-08-20 " + barName + "：当日退款与冲正记录";
        RequestPostProcessor contractBiller = staffs.staff("usr_trg_fin_" + s, "staff", project, null, "finance.ar_ap.manage");
        periodBills(contractBiller, turnoverContract, "2026-08")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("TURNOVER_DATA_NOT_FINAL"))
                .andExpect(jsonPath("$.message").value(notFinal));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM contract_rent_bills WHERE contract_id = ? AND period = '2026-08'",
                Integer.class, turnoverContract)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM turnover_rent_sale_snapshots WHERE merchant_id = ? AND period = '2026-08'",
                Integer.class, bar)).isZero();
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM ar_ap_items WHERE source_type = 'turnover_rent_reversal' AND counterparty_id = ?",
                Integer.class, bar)).isZero();

        assertThat(jdbc.queryForList("SELECT metadata->>'error_code' FROM audit_events WHERE event_name = 'contract.period_bill_failed'"
                + " AND event_result = 'failure' AND business_id = ?", String.class, turnoverContract)).containsExactly("TURNOVER_DATA_NOT_FINAL");

        // 固定租金合同不取营业额，不受本闸影响。
        periodBills(contractBiller, fixedContract, "2026-08").andExpect(status().isOk());
        assertThat(rentBill(fixedContract, "2026-08")).isEqualTo(100_000L);

        finalMark(financeBp, close20, "refunds_reversals", "trg-refunds-" + s);
        periodBills(contractBiller, turnoverContract, "2026-08").andExpect(status().isOk());
        assertThat(rentBill(turnoverContract, "2026-08")).isEqualTo(1_000L);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM turnover_rent_sale_snapshots WHERE merchant_id = ? AND period = '2026-08'",
                Integer.class, bar)).isEqualTo(1);
    }

    /** 建档 2026-08-15T03:00:00Z（北京 11:00，8-14 营业日在 8-15 10:00 结束、不查）的酒吧：只标 08-15～08-31 即可出 8 月抽成。 */
    @Test
    void businessDaysBeforeOnboardingAreNotRequiredToBeFinal() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at)"
                + " VALUES(?,'complex','抽成闸综合体',?,TIMESTAMPTZ '2026-06-01 00:00:00+08',now())", project, "active");
        jdbc.update("INSERT INTO spaces (id, project_id, space_name, space_type, status, created_at, updated_at)"
                + " VALUES (?, ?, '抽成闸吧台区', 'shop', 'active', now(), now())", space, project);
        String bar = "trg_late_" + s;
        bar(bar, "抽成闸新开酒吧" + s, Instant.parse("2026-08-15T03:00:00Z"));
        String turnoverContract = contract("trg_ctl_" + s, bar, "turnover_only", 0);
        rule(turnoverContract, bar);
        seededBill("late", bar, 10_000, Instant.parse("2026-08-20T06:00:00Z"));
        markRangeFinal(jdbc, "bar", bar, LocalDate.of(2026, 8, 15), AUG_31);

        RequestPostProcessor contractBiller = new StaffRequestFixture(jdbc).staff("usr_trg_finl_" + s, "staff", project, null,
                "finance.ar_ap.manage");
        periodBills(contractBiller, turnoverContract, "2026-08").andExpect(status().isOk());
        assertThat(rentBill(turnoverContract, "2026-08")).isEqualTo(1_000L);
    }

    /**
     * 第十八批 AZ 段 349-R1（PGM:420 城市项目公司「只负责资产、场地、物业、租赁、直接管理的第三方商户」；PGM:664）：不挂商户的项目财务
     * 在合同工作台给本项目合同建抽成规则 200（只落草案）；给别的项目的合同建 403 CROSS_PROJECT_FORBIDDEN。
     * 修复前不挂商户的账号一律 403 MERCHANT_SCOPE_REQUIRED，第一条 200 断言即红。
     */
    @Test
    void projectFinanceWithoutMerchantCreatesTurnoverRuleOnlyForOwnProjectContracts() throws Exception {
        String otherProject = "trg_prjo_" + s;
        for (String p : List.of(project, otherProject)) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at)"
                    + " VALUES(?,'complex','抽成规则范围综合体','active',now(),now())", p);
        }
        String bar = "trg_rbar_" + s;
        bar(bar, "抽成规则范围酒吧" + s, Instant.parse("2026-05-31T16:00:00Z"));
        String own = contract("trg_cr_" + s, bar, "turnover_only", 0);
        String foreign = "trg_cro_" + s;
        jdbc.update("""
                INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date,
                    lifecycle_status, project_id, rent_terms, created_at, updated_at)
                VALUES (?,?,?,?,DATE '2026-01-01',DATE '2026-12-31','effective',?,'{}'::jsonb,now(),now())""",
                foreign, bar, "trg_subj_" + foreign, "trg_subj_" + foreign, otherProject);
        RequestPostProcessor projectFinance = new StaffRequestFixture(jdbc).staff("usr_trg_rule_" + s, "staff", project, null,
                "finance.turnover_rent.bill");

        createRule(projectFinance, own, bar, "own")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.contract_id").value(own));
        assertThat(jdbc.queryForObject("SELECT is_draft FROM turnover_rent_rules WHERE contract_id = ?", Boolean.class, own)).isTrue();

        createRule(projectFinance, foreign, bar, "foreign")
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM turnover_rent_rules WHERE contract_id = ?", Integer.class, foreign)).isZero();
    }

    /**
     * 第十八批 BH 段第 261 条 261-B14-R4（BSM:1673「影响结算的规则由各自责任主体在系统中配置、审批和版本化」；ENUM:257 营业额抽成账单）：
     * 商户号按建档的真实格式（「mch_」＋UUID，40 个字符），名下两份合同各建一条抽成规则，请求编号按后台真实格式、互不相同。
     * 两次都成功，规则两行、各带自己的阶梯行。修复前规则号由「商户号＋请求编号」截到 40 个字符，只剩商户号，第二条 409。
     */
    @Test
    void oneMerchantCanHaveSeveralTurnoverRules() throws Exception {
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at)"
                + " VALUES(?,'complex','抽成规则多条综合体','active',now(),now())", project);
        String bar = "mch_" + UUID.randomUUID();
        bar(bar, "抽成规则多条酒吧" + s, Instant.parse("2026-05-31T16:00:00Z"));
        String first = contract("trg_cm1_" + s, bar, "turnover_only", 0);
        String second = contract("trg_cm2_" + s, bar, "turnover_only", 0);
        RequestPostProcessor finance = new StaffRequestFixture(jdbc).staff("usr_trg_multi_" + s, "staff", project, null,
                "finance.turnover_rent.bill");

        keyedRule(finance, first, bar, "admin-web-1794000000123-abcdefgh").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.contract_id").value(first));
        keyedRule(finance, second, bar, "admin-web-1794050000456-zyxwvuts").andExpect(status().isOk())
                .andExpect(jsonPath("$.data.contract_id").value(second));

        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM turnover_rent_rules WHERE merchant_id = ?", Integer.class, bar)).isEqualTo(2);
        assertThat(jdbc.queryForList("SELECT contract_id FROM turnover_rent_rules WHERE merchant_id = ?", String.class, bar))
                .containsExactlyInAnyOrder(first, second);
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM turnover_rent_rule_tiers WHERE rule_id IN "
                + "(SELECT id FROM turnover_rent_rules WHERE merchant_id = ?)", Integer.class, bar)).isEqualTo(2);
    }

    private ResultActions keyedRule(RequestPostProcessor who, String contractId, String merchantId, String key) throws Exception {
        return mockMvc.perform(post("/api/v1/finance/turnover-rent/rules").with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"" + key + "\",\"contract_id\":\"" + contractId
                        + "\",\"merchant_id\":\"" + merchantId + "\",\"rule_name\":\"抽成规则多条回归\",\"min_amount_cent\":null,"
                        + "\"effective_from\":\"2026-08-01\",\"effective_to\":null,"
                        + "\"rate_bps_min\":0,\"rate_bps_max\":10000,\"tiers\":[{\"upper_bound_cent\":null,\"rate_bps\":500}]}"));
    }

    /**
     * 第 1211 条（ENUM:257「营业额＝该商户当期在本综合体内含税实收成交总额」）：同一家餐厅在甲（10:00 起）、乙（06:00 起）各有一份抽成合同。甲 8 月 20 日没标最终
     * 只拦甲；乙照出，并按乙自己的营业日切月——8 月 1 日 07:30 的回流 100 元算 8 月。
     */
    @Test
    void anUnmarkedDayOnlyBlocksTheContractOfItsOwnComplex() throws Exception {
        String other = "trg_prjb_" + s;
        MerchantFeeScheduleFixture.seed(jdbc, other);
        for (String p : List.of(project, other)) {
            jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at)"
                    + " VALUES(?,'complex',?,'active',TIMESTAMPTZ '2026-06-01 00:00:00+08',now())", p, "抽成闸综合体" + p);
        }
        jdbc.update("""
                INSERT INTO amusement_business_day_configs (id, project_id, version, zone_id, cutoff_hour, min_cutoff_hour, max_cutoff_hour, close_hour,
                    min_close_hour, max_close_hour, effective_at, status, reason, created_by, created_at, decided_by, decided_at)
                VALUES (?, ?, 'V0.01', 'Asia/Shanghai', 6, 0, 23, 5, 0, 23, TIMESTAMPTZ '2026-06-01 00:00:00+08', 'approved', '乙六点起', 'tester',
                    TIMESTAMPTZ '2026-05-30 00:00:00+08', 'tester', TIMESTAMPTZ '2026-05-31 00:00:00+08')""", "abd_trg_" + s, other);
        String shop = "trg_shop_" + s;
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,status,project_id,created_at,updated_at)"
                + " VALUES(?,'抽成闸连锁餐厅','catering','active',?,now(),now())", shop, project);
        jdbc.update("INSERT INTO merchant_projects (merchant_id, project_id) VALUES (?, ?)", shop, other);
        String first = contract("trg_cha_" + s, shop, "turnover_only", 0);
        rule(first, shop);
        String second = contract("trg_chb_" + s, shop, "turnover_only", 0);
        jdbc.update("UPDATE contracts SET project_id = ? WHERE id = ?", other, second);
        rule(second, shop);
        jdbc.update("INSERT INTO integration_order_syncs (id, provider_code, business_type, sync_type, external_business_id, status, amount_cent, currency,"
                + " merchant_id, project_id, created_at, updated_at) VALUES (?, 'pos_trg', 'catering', 'order', ?, 'synced', 10000, 'CNY', ?, ?,"
                + " TIMESTAMPTZ '2026-08-01 07:30:00+08', now())", "trg_ios_" + s, "trg_ext_" + s, shop, other);
        markRangeFinal(jdbc, "project", project, AUG_1, AUG_20.minusDays(1));
        markRangeFinal(jdbc, "project", project, AUG_20.plusDays(1), AUG_31);
        markRangeFinal(jdbc, "project", other, AUG_1, AUG_31);
        RequestPostProcessor biller = new StaffRequestFixture(jdbc).staff("usr_trg_chain_" + s, "platform_admin", project, null, "finance.ar_ap.manage");

        periodBills(biller, second, "2026-08").andExpect(status().isOk());
        assertThat(rentBill(second, "2026-08")).isEqualTo(1_000L);
        periodBills(biller, first, "2026-08").andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("TURNOVER_DATA_NOT_FINAL"));
    }

    // ---------- helpers ----------

    /** 合同工作台「营业额抽成规则」提交（adminClient 自动补 idempotency_key 并转蛇形）。 */
    private ResultActions createRule(RequestPostProcessor who, String contractId, String merchantId, String tag) throws Exception {
        return mockMvc.perform(post("/api/v1/finance/turnover-rent/rules").with(who).contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"trg-rule-" + tag + "-" + s + "\",\"contract_id\":\"" + contractId
                        + "\",\"merchant_id\":\"" + merchantId + "\",\"rule_name\":\"抽成规则范围回归\",\"min_amount_cent\":null,"
                        + "\"effective_from\":\"2026-08-01\",\"effective_to\":null,"
                        + "\"rate_bps_min\":0,\"rate_bps_max\":10000,\"tiers\":[{\"upper_bound_cent\":null,\"rate_bps\":500}]}"));
    }

    private void bar(String id, String name, Instant created) {
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,status,project_id,created_at,updated_at)"
                + " VALUES(?,?,'bar','active',?,?,now())", id, name, project, Timestamp.from(created));
    }

    /** 本酒吧合同：收租方式 mode、月租 baseRent，2026 全年生效。 */
    private String contract(String id, String bar, String mode, long baseRent) {
        jdbc.update("""
                INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date,
                    lifecycle_status, project_id, rent_terms, created_at, updated_at)
                VALUES (?,?,?,?,DATE '2026-01-01',DATE '2026-12-31','effective',?,?::jsonb,now(),now())""",
                id, bar, "trg_subj_" + id, "trg_subj_" + id, project,
                "{\"rentBillingMode\":\"" + mode + "\",\"baseRentCent\":" + baseRent + "}");
        return id;
    }

    /** 抽成规则：10%、无保底，已复核生效。 */
    private String rule(String contractId, String bar) {
        String id = contractId + "_rule";
        jdbc.update("""
                INSERT INTO turnover_rent_rules
                    (id, contract_id, merchant_id, rule_name, rate_bps, min_amount_cent, effective_from, effective_to, status, is_draft)
                VALUES (?, ?, ?, '抽成闸回归规则', 1000, 0, DATE '2020-01-01', NULL, 'active', FALSE)
                """, id, contractId, bar);
        return id;
    }

    /** 前置态：本酒吧吧台位一张整单结清的账单（带一笔未冲正收款流水）。 */
    private void seededBill(String tag, String bar, long amountCent, Instant settledAt) {
        String table = "trg_table_" + tag + "_" + s;
        jdbc.update("INSERT INTO bar_tables (id, bar_id, merchant_id, table_code, table_name, table_type, capacity, allowed_pass_free_guest_count,"
                + " min_consumption_cent, currency, status, created_at, updated_at, space_id)"
                + " VALUES (?, ?, ?, ?, '抽成闸台位', 'bar_counter', 4, 0, 0, 'CNY', 'active', now(), now(), ?)",
                table, bar, bar, "TRG-" + tag.toUpperCase() + "-" + s, space);
        String order = "trg_order_" + tag + "_" + s;
        String bill = "trg_bill_" + tag + "_" + s;
        Timestamp at = Timestamp.from(settledAt);
        jdbc.update("INSERT INTO bar_orders(id,bar_id,merchant_id,table_id,order_source,status,total_amount_cent,currency,created_at,updated_at)"
                + " VALUES(?,?,?,?,'staff','created',?,'CNY',?,?)", order, bar, bar, table, amountCent, at, at);
        jdbc.update("INSERT INTO bar_bills(id,bill_no,order_id,bar_id,merchant_id,table_id,subtotal_amount_cent,discount_amount_cent,"
                + "deposit_deduct_amount_cent,payable_amount_cent,paid_amount_cent,currency,payment_status,settlement_status,tip_amount_cent,created_at,updated_at)"
                + " VALUES(?,?,?,?,?,?,?,0,0,?,?,'CNY','paid','settled',0,?,?)", bill, "TRG" + tag + s, order, bar, bar, table,
                amountCent, amountCent, amountCent, at, at);
        jdbc.update("INSERT INTO bar_bill_settlements(id,bill_id,settle_channel,settlement_amount_cent,merchant_id,settled_at)"
                + " VALUES(?,?,'aggregate_pay',?,?,?)", "trg_pay_" + tag + "_" + s, bill, amountCent, bar, at);
    }

    /** 合同工作台「排租金AR」（ContractWorkbenchPage 发 {period}，adminClient 自动补 idempotency_key 并转蛇形）。 */
    private ResultActions periodBills(RequestPostProcessor who, String contractId, String period) throws Exception {
        return mockMvc.perform(post("/api/v1/contracts/" + contractId + "/period-bills").with(who)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"idempotency_key\":\"trg-pb-" + UUID.randomUUID() + "\",\"period\":\"" + period + "\"}"));
    }

    private Long rentBill(String contractId, String period) {
        return jdbc.queryForList("SELECT amount_cent FROM contract_rent_bills WHERE contract_id = ? AND period = ? AND fee_type = 'rent'",
                Long.class, contractId, period).stream().findFirst().orElse(null);
    }

    /** 143-R2 五类最终标记的真实请求形状（蛇形键）。 */
    private void finalMark(RequestPostProcessor who, String dailyCloseId, String category, String key) throws Exception {
        mockMvc.perform(post("/api/v1/finance/daily-closes/" + dailyCloseId + "/final-marks").with(who)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"" + key + "\",\"category\":\"" + category + "\"}"))
                .andExpect(status().isOk());
    }
}
