package com.complex.platform.settlement;

// 文件版本：V0.05

import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.LocalZone;
import com.complex.platform.customer.CustomerRedemptionCatalogItemRecord;
import com.complex.platform.finance.MerchantFeePostings;
import com.complex.platform.security.BrowserDeviceRegistry;
import com.complex.platform.support.AppendOnlyTestBypass;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.LockedBackfillFixture;
import com.complex.platform.support.PaymentConfirmationFixture;
import com.complex.platform.voucher.VoucherService;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DN 段第 505 条 505-R1（BSM:1803「平台内部各主体之间的往来需要开具发票，开票的具体规则一律按国家财税相关规定执行」；BSM:1750「开票金额≤已收−已退−已开」
 * 「退款后先红冲再重开」；追-160；追-175；JDN-16、JDN-18～22、JDN-35；控制席判定第 8、12 点）：游乐域内结算与内部价券结算按已收进开票清单。开票方为提供商户
 * 收款主体；购方为出钱的公司——游乐域内结算为结算行的付款方，积分兑换券为全国积分结算中心，营销赠券为券定义的出资公司，通票所含商户券按通票类别为娱乐平台公司或游乐公司；
 * 外部合作方、开票方与购方同一主体的不进；按核销营业日所在月归组（通票所含商户券按出品店家营业日，不按自然日）；开票项目与收入类型按开票规则取，未配置照样出行。
 *
 * <p>平台财务、三线审批人、运营与商户收银走真实网页登录（prod 档，浏览器设备编号 Cookie），最高确认走 USB 签名破窗登录，都经真实授权链与真实接口；按前端蛇形键读。
 * 游乐域内结算行照入场时固化的形状直插、经真实入账作业挂应付；积分兑换券经积分兑换发券端口发券、营销赠券经发券接口发券，两张都经核销接口核销（核销记录营业日
 * 改到固定日期，同通用卡用例改流水时刻）；通票所含商户券经配置与回流导入接口导入；应付经真实登记付款入口付（出款前置已通过的付款确认，夹具）；开票清单生成走
 * 定时作业同一入口（{@link LedgerInvoiceService#groupsToInvoice()} 只取本用例综合体的组后逐组 generate）。固定在 2026 年 6～8 月，夹具随测试事务回滚。</p>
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
class AmusementVoucherInvoiceItemsJdbcTests {

    private static final LocalDate JUNE = LocalDate.of(2026, 6, 1);
    private static final String ITEMS = "/api/v1/settlement/invoice-items";
    private static final String ADS = "amusement_domain_settlement";
    private static final String VOUCHER = "partner_voucher";
    private static final String PASSWORD = "b138-amusement-voucher-probe-password";
    private static final KeyPair MASTER_KEY_PAIR = generateMasterKeyPair();

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        registry.add("complex.auth.master.public-key",
                () -> Base64.getEncoder().encodeToString(MASTER_KEY_PAIR.getPublic().getEncoded()));
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private LedgerInvoiceService ledgerInvoices;
    @Autowired private AmusementDomainSettlementJob job;
    @Autowired private MerchantFeePostings dailyPostings;
    @Autowired private VoucherService vouchers;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_b138av_" + s;
    private final String provider = "be_b138av_prv_" + s;
    private final String amusementCo = "be_b138av_amu_" + s;
    private final String platform = "be_b138av_plt_" + s;
    private final String center = "be_b138av_ctr_" + s;
    private final String media = "be_b138av_med_" + s;
    private final String restaurantCo = "be_b138av_rst_" + s;
    private final String park = "mch_b138av_park_" + s;
    private final String selfPark = "mch_b138av_self_" + s;
    private final String restaurant = "mch_b138av_rst_" + s;
    private final String finance = "usr_b138av_fin_" + s;
    private final String financeApprover = "usr_b138av_fr_" + s;
    private final String taxApprover = "usr_b138av_tr_" + s;
    private final String legalApprover = "usr_b138av_lr_" + s;
    private final String ops = "usr_b138av_ops_" + s;
    private final String cashier = "usr_b138av_csh_" + s;
    private final String lines = "\"parallel_lines\":[{\"line_code\":\"finance_review\",\"final_approver_id\":\"" + financeApprover + "\"},"
            + "{\"line_code\":\"tax_review\",\"final_approver_id\":\"" + taxApprover + "\"},"
            + "{\"line_code\":\"legal_review\",\"final_approver_id\":\"" + legalApprover + "\"}]";
    private int seq;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "游乐与内部价券开票综合体" + s);
        entity(provider, "游乐商户收款公司" + s, "management_company");
        entity(amusementCo, "游乐公司" + s, "management_company");
        entity(platform, "娱乐平台公司" + s, "management_company");
        entity(center, "全国积分结算中心" + s, "platform");
        entity(media, "传媒公司" + s, "management_company");
        entity(restaurantCo, "餐厅收款公司" + s, "management_company");
        merchant(park, "碰碰车" + s, "amusement", provider);
        merchant(selfPark, "游乐公司自营项目" + s, "amusement", amusementCo);
        merchant(restaurant, "通票合作餐厅" + s, "catering", restaurantCo);
        attribution("all_pass_ticket", platform);
        attribution("amusement_ticket", amusementCo);
        // 平台财务：开票规则维护、开票清单查看与管理、收付款登记；不挂商户。
        user(finance, "platform_admin", "platform-company", null,
                "finance.entity_tax.manage", "settlement.invoice.view", "settlement.invoice.manage", "finance.payment.register");
        for (String approver : List.of(financeApprover, taxApprover, legalApprover)) {
            user(approver, "platform_admin", "platform-company", null, "governance.supervisor_review.approve", "governance.supervisor_review.view");
        }
        // 平台运营：发营销赠券、配第三方券、导入核销回流。
        user(ops, "platform_admin", "platform-company", null, "customer.voucher.manage", "ticket.entitlement.manage", "verification.execute");
        // 餐厅收银：核销券。
        user(cashier, "staff", project, restaurant, "customer.voucher.redeem");
        for (String[] line : List.of(new String[] {"finance_review", financeApprover}, new String[] {"tax_review", taxApprover},
                new String[] {"legal_review", legalApprover})) {
            jdbc.update("INSERT INTO approval_lines(line_code,line_name,min_start_rank,entry_user_id,status) VALUES(?,?,1,?,'active')"
                    + " ON CONFLICT(line_code) DO UPDATE SET entry_user_id=EXCLUDED.entry_user_id,status='active'", line[0], line[0], line[1]);
        }
        InternalPayDayFixtures.seed(jdbc);
        InternalPayDayFixtures.allWorking(jdbc, LocalDate.of(2026, 6, 1), LocalDate.of(2026, 9, 30));
    }

    /**
     * 505-R1 ①②（JDN-16、JDN-35；追-63「已开票又要退的列待红冲」；控制席判定第 1 点）：6 月碰碰车两笔入场 3000、2000，作业挂 6 月应付 5000、付了 4000——
     * 开票清单出一行 40.00 元：开票方＝碰碰车收款公司、购方＝结算行付款方游乐公司、来源键 amusement_domain_settlement、开票项目与收入类型未配置；同月游乐公司
     * 自营项目（收款主体就是游乐公司）那组付清了也不出（同一主体不开票）。财务经三审加最高确认配上「测试项目乙」（收入类型 game）后，作废原行、付清余款再生成：
     * 出 50.00 元一行，项目名与收入类型按规则、税额按 game 的税率；登记已开票后 7 月撤销第一笔——追收并回 6 月组：6 月应开降为 20.00 元、列已超开 30.00 元，
     * 说明写「2026 年 7 月撤销追收 30.00 元，对应 2026 年 6 月」、要先红冲；7 月不另成组。修前 GROUPS_SQL 没有游乐域内结算一支：生成条数断言即红。
     */
    @Test
    void amusementDomainSettlementEntersInvoiceListUnconfiguredThenConfigured() throws Exception {
        amusementRouteReady();
        String first = settled(park, 3_000, LocalDate.of(2026, 6, 10));
        settled(park, 2_000, LocalDate.of(2026, 6, 20));
        String own = settled(selfPark, 1_500, LocalDate.of(2026, 6, 12));
        job.run(at(2026, 7, 2, 10));
        String payable = itemOf(first);
        assertThat(jdbc.queryForObject("SELECT direction || '|' || amount_cent || '|' || accounting_period FROM ar_ap_items WHERE id = ?",
                String.class, payable)).isEqualTo("payable|5000|2026-06");
        Session fin = webLogin(finance);
        pay(fin, payable, 4_000);
        pay(fin, itemOf(own), 1_500);

        assertThat(generate()).as("碰碰车那组按已收出一行；收款主体就是付款方的那组不出").isEqualTo(1);
        JsonNode row = only(where(items(fin, JUNE), "ledger_source", ADS));
        assertThat(row.path("amount_cent").asLong()).isEqualTo(4_000L);
        assertThat(row.path("source_key").asText()).isEqualTo(ADS);
        assertThat(row.path("invoice_item_name").asText(null)).as("开票项目未配置").isNull();
        assertThat(row.path("income_type").asText(null)).isNull();
        assertThat(row.path("subject_entity_id").asText()).isEqualTo(provider);
        assertThat(row.path("buyer_entity_id").asText()).isEqualTo(amusementCo);

        String review = data(submitRule(fin, ADS, "game", "测试项目乙").andExpect(status().isOk())).path("review_id").asText();
        approveAll(review);
        jdbc.update("INSERT INTO settlement_tax_configs (id, business_entity_id, income_type, tax_type, applicable, rate_bps, rounding_mode, status,"
                + " is_draft) VALUES (?, ?, 'game', 'vat', TRUE, 600, 'HALF_UP', 'active', FALSE)", "stc_b138av_" + s, provider);
        postAs(fin, ITEMS + "/" + row.path("id").asText() + "/status", "{\"status\":\"voided\",\"remark\":\"开票规则已配，作废重出\"}")
                .andExpect(status().isOk());
        pay(fin, payable, 1_000);
        assertThat(generate()).isEqualTo(1);
        JsonNode configured = only(where(where(items(fin, JUNE), "ledger_source", ADS), "status", "pending"));
        assertThat(configured.path("amount_cent").asLong()).isEqualTo(5_000L);
        assertThat(configured.path("invoice_item_name").asText()).isEqualTo("测试项目乙");
        assertThat(configured.path("income_type").asText()).isEqualTo("game");
        assertThat(configured.path("vat_rate_bps").asInt()).isEqualTo(600);
        assertThat(configured.path("vat_amount_cent").asLong()).isEqualTo(283L);
        postAs(fin, ITEMS + "/" + configured.path("id").asText() + "/status", "{\"status\":\"issued\",\"invoice_no\":\"FP-505-" + s
                + "\",\"actual_amount_cent\":5000,\"actual_tax_cent\":283}").andExpect(status().isOk());

        reversed(first, -3_000, LocalDate.of(2026, 7, 5));
        job.run(at(2026, 8, 2, 10));
        assertThat(jdbc.queryForObject("SELECT a.direction || '|' || a.amount_cent || '|' || a.accounting_period FROM ar_ap_items a"
                + " JOIN amusement_domain_settlement_lines l ON l.ar_ap_item_id = a.id WHERE l.verification_id = ? AND l.kind = 'reversed'",
                String.class, first)).isEqualTo("receivable|3000|2026-07");

        JsonNode over = only(where(data(getAs(fin, ITEMS + "/summary?projectId=" + project + "&periodStart=" + JUNE).andExpect(status().isOk()))
                .path("over_issued"), "subject_name", "游乐商户收款公司" + s));
        assertThat(over.path("due_amount_cent").asLong()).isEqualTo(2_000L);
        assertThat(over.path("over_issued_cent").asLong()).isEqualTo(3_000L);
        assertThat(over.path("retro_note").asText()).isEqualTo("2026 年 7 月撤销追收 30.00 元，对应 2026 年 6 月");
        assertThat(over.path("red_reversal_required").asBoolean()).isTrue();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM (" + JdbcLedgerInvoiceRepository.GROUPS_SQL + ") g WHERE g.ledger_source = ?"
                + " AND g.project_id = ? AND g.period_start = DATE '2026-07-01'", Integer.class, ADS, project)).isZero();
    }

    /**
     * 505-R1 ③（追-175；JDN-18～22；控制席判定第 8、12 点）：餐厅的积分兑换券与营销赠券各一张经核销接口核销（营业日 6 月 15 日）并付清，通票所含餐厅套餐券两张经
     * 回流导入（组合通票那张 7 月 1 日凌晨 1:30 核销，按出品店家营业日归 6 月 30 日；纯游乐通票那张 6 月 30 日下午核销）并付清，外部合作方的券也导入付清——
     * 6 月出四行内部价券结算：开票方都是餐厅收款公司、来源键 partner_voucher、开票项目未配置；购方分别是发券时的全国积分结算中心（第 527 条，发券后参数换了
     * 收款公司也不变）、券定义的出资公司（第 531 条）、娱乐平台公司、游乐公司；
     * 外部合作方那张不出。修前 GROUPS_SQL 没有内部价券几支：生成条数断言即红。组合通票那张锁账补录过两次（2300、再 2100），仍归原组、按 2100 开（第 862 条）。
     */
    @Test
    void voucherSettlementsEnterInvoiceListByPayerAndBusinessDay() throws Exception {
        Session fin = webLogin(finance);
        Session operator = webLogin(ops);
        Session till = webLogin(cashier);
        nationalReceiver(center);
        String definition = discountDefinition(catalog(restaurant, 2_500), 2_500);
        String points = vouchers.issueForPointsRedemption(new CustomerRedemptionCatalogItemRecord(catalogItem(definition), "积分换券", "voucher", 100,
                "inv", "loc", 1, "active", null, null, Instant.now(), Instant.now()), "cus_b138av_" + s, "red_b138av_" + s, 1, Instant.now())
                .getFirst().id();
        nationalReceiver(platform);
        String grant = data(postAs(operator, "/api/v1/vouchers/instances", json.writeValueAsString(Map.of("idempotency_key", "b138av-grant-" + s,
                "definition_id", definition, "customer_id", "cus_b138av_" + s, "quantity", 1))).andExpect(status().isOk()))
                .path("instances").get(0).path("id").asText();
        for (String instance : List.of(points, grant)) {
            postAs(till, "/api/v1/vouchers/redemptions", json.writeValueAsString(Map.of("idempotency_key", "b138av-redeem-" + instance,
                    "voucher_instance_id", instance))).andExpect(status().isOk());
        }
        AppendOnlyTestBypass.updateOnTable(jdbc, "voucher_redemption_records", "trg_append_only_ud",
                "UPDATE voucher_redemption_records SET business_date = ? WHERE voucher_instance_id IN (?, ?)", Date.valueOf(LocalDate.of(2026, 6, 15)),
                points, grant);
        for (String instance : List.of(points, grant)) {
            pay(fin, jdbc.queryForObject("SELECT ar_ap_item_id FROM voucher_redemption_records WHERE voucher_instance_id = ?", String.class, instance),
                    2_500);
        }

        String ride = template("游乐项目", park);
        String meal = template("通票含餐厅套餐券", restaurant);
        String foreign = template("通票含外部合作方套餐券", restaurant);
        config(operator, meal, "merchant", restaurant, 2_000);
        config(operator, foreign, "external_partner", "ext_b138av_" + s, 1_500);
        String combo = passVoucher("combo", meal, ride, true);
        String amusementOnly = passVoucher("amu", meal, ride, false);
        String external = passVoucher("ext", foreign, ride, false);
        importRedemption(operator, combo, at(2026, 7, 1, 1).plusSeconds(1_800));
        importRedemption(operator, amusementOnly, at(2026, 6, 30, 15));
        importRedemption(operator, external, at(2026, 6, 20, 15));
        dailyPostings.issueDue(Instant.now());
        for (String code : List.of(combo, amusementOnly, external)) {
            String item = jdbc.queryForObject("SELECT ar_ap_item_id FROM partner_voucher_redemptions WHERE entitlement_code = ?", String.class, code);
            List<LocalDate> periods = jdbc.queryForList("""
                    SELECT billing_period_start FROM internal_payable_schedules
                     WHERE ar_ap_item_id=? AND route='partner_voucher' AND scheduled_due_date>=objection_deadline
                    """, LocalDate.class, item);
            if (external.equals(code)) {
                assertThat(periods).isEmpty();
            } else {
                assertThat(periods).containsExactly(JUNE);
            }
            if (combo.equals(code)) {
                jdbc.update("UPDATE ar_ap_items SET paid_amount_cent = amount_cent, unpaid_amount_cent = 0, status = 'settled' WHERE id = ?",
                        LockedBackfillFixture.restate(jdbc, LockedBackfillFixture.restate(jdbc, item, 2_300), 2_100));
                continue;
            }
            pay(fin, item, jdbc.queryForObject("SELECT amount_cent FROM ar_ap_items WHERE id = ?", Long.class, item));
        }

        assertThat(generate()).as("积分兑换券、营销赠券、组合通票与纯游乐通票所含券各一行；外部合作方不出").isEqualTo(4);
        List<JsonNode> rows = where(items(fin, JUNE), "ledger_source", VOUCHER);
        assertThat(rows).extracting(r -> r.path("buyer_entity_id").asText(null) + "|" + r.path("amount_cent").asLong() + "|"
                + r.path("period_start").asText()).containsExactlyInAnyOrder(center + "|2500|2026-06-01", media + "|2500|2026-06-01",
                platform + "|2100|2026-06-01", amusementCo + "|2000|2026-06-01");
        assertThat(rows).extracting(r -> r.path("subject_entity_id").asText() + "|" + r.path("source_key").asText() + "|"
                + r.path("invoice_item_name").asText(null)).containsOnly(restaurantCo + "|" + VOUCHER + "|null");
    }

    // ---------------------------------------------------------------- 夹具

    /** 定时作业同一入口，只生成本用例综合体的组。 */
    private int generate() {
        int created = 0;
        for (var g : ledgerInvoices.groupsToInvoice()) {
            if (project.equals(g.projectId())) {
                created += ledgerInvoices.generate(g, "tester");
            }
        }
        return created;
    }

    /** 北京时间某日某时整点。 */
    private static Instant at(int year, int month, int day, int hour) {
        return LocalDate.of(year, month, day).atTime(hour, 0).atZone(LocalZone.ID).toInstant();
    }

    /** 游乐域内结算钱路的已批付账日规则；6～7 月该综合体两类数据都标最终。 */
    private void amusementRouteReady() {
        jdbc.update("""
                INSERT INTO internal_pay_day_rules (id, kind, route, statement_day, pay_slot, effective_from, status, reason,
                    submitted_by, decided_by, decided_at)
                VALUES (?, 'route', ?, 1, 1, DATE '2000-01-01', 'approved', '测试夹具', 'fixture-finance', 'fixture-approver', now())
                """, "ipdr_b138av_" + s, ADS);
        markRangeFinal(jdbc, "project", project, LocalDate.of(2026, 6, 1), LocalDate.of(2026, 7, 31));
    }

    /** 入场时固化的一行 settled（付款方游乐公司），返回票务核销号。 */
    private String settled(String merchant, long amount, LocalDate day) {
        String verification = "ver_b138av_" + (++seq) + "_" + s;
        line(verification, "settled", merchant, amount, day);
        return verification;
    }

    private void reversed(String verification, long amount, LocalDate day) {
        String merchant = jdbc.queryForObject("SELECT provider_merchant_id FROM amusement_domain_settlement_lines WHERE verification_id = ?",
                String.class, verification);
        line(verification, "reversed", merchant, amount, day);
    }

    private void line(String verification, String kind, String merchant, long amount, LocalDate day) {
        jdbc.update("""
                INSERT INTO amusement_domain_settlement_lines (id, verification_id, kind, amusement_project_id, project_id, provider_merchant_id,
                    payer_entity_id, amount_cent, price_catalog_entry_id, business_at, business_date)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, "adsl_b138av_" + kind + "_" + verification, verification, kind, "ap_b138av_" + s, project, merchant, amusementCo, amount,
                "ipc_b138av_" + s, Timestamp.from(at(day.getYear(), day.getMonthValue(), day.getDayOfMonth(), 14)), Date.valueOf(day));
    }

    private String itemOf(String verification) {
        return jdbc.queryForObject("SELECT ar_ap_item_id FROM amusement_domain_settlement_lines WHERE verification_id = ? AND kind = 'settled'",
                String.class, verification);
    }

    /** 真实登记付款（出款前置已通过的付款确认，夹具）。 */
    private void pay(Session fin, String itemId, long cent) throws Exception {
        PaymentConfirmationFixture.approvedArAp(jdbc, itemId);
        postAs(fin, "/api/v1/finance/ar-ap-items/" + itemId + "/payments", "{\"idempotency_key\":\"b138av-pay-" + (++seq) + "-" + s
                + "\",\"amount_cent\":" + cent + ",\"payment_method\":\"bank_transfer\",\"bank_flow_ref\":\"flow_b138av_" + seq + "_" + s + "\"}")
                .andExpect(status().isOk());
    }

    /** 全国积分参数：积分发行费收款主体（积分兑换券由它出钱，追-175）。 */
    private void nationalReceiver(String entityId) {
        Instant now = Instant.now();
        jdbc.update("INSERT INTO ticket_reward_config_versions(id,kind,version,payload,effective_at,published_at,status,created_by,created_at,approved_at)"
                + " VALUES(?,'national',?,?::jsonb,?,?,'approved','usr_b138av',now(),?)", "trc_b138av_" + (++seq) + "_" + s,
                "V" + (10000 + (int) (Math.random() * 80000)) + ".01", "{\"receiverEntityId\":\"" + entityId + "\"}",
                Timestamp.from(now.minusMillis(500)), Timestamp.from(now.minusSeconds(5)), Timestamp.from(now.minusSeconds(10)));
    }

    private String catalog(String merchant, long price) {
        String sku = "b138av_sku_" + s;
        jdbc.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, activated_at)"
                + " VALUES (?, ?, ?, 'meal', ?, ?, 'active', FALSE, now())", "ipc_" + sku, sku, merchant, "餐厅套餐" + s, price);
        return sku;
    }

    /** 按内部结算价结给餐厅的商户折扣券。 */
    private String discountDefinition(String sku, long price) {
        String id = "vdef_b138av_" + s;
        jdbc.update("INSERT INTO voucher_definitions (id, name, voucher_kind, redeem_method, settlement_mode, merchant_id, face_value_cent,"
                + " internal_price_cent, catalog_item_code, valid_days, status, funding_entity_id) VALUES (?, '内部价折扣券', 'merchant_discount',"
                + " 'in_store_staff', 'internal_price', ?, 5000, ?, ?, 30, 'active', ?)", id, restaurant, price, sku, media);
        return id;
    }

    /** 积分兑换目录项挂上该券定义。 */
    private String catalogItem(String definition) {
        String id = "crc_" + definition;
        jdbc.update("INSERT INTO customer_redemption_catalog_items (id, item_name, item_type, points_cost, inventory_item_id, stock_location_id,"
                + " stock_quantity, status, created_at, updated_at, voucher_definition_id) VALUES (?, '积分换券', 'voucher', 100, 'inv', 'loc', 1,"
                + " 'active', now(), now(), ?)", id, definition);
        return id;
    }

    private String template(String name, String merchant) {
        String id = "et_b138av_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, merchant_id,"
                + " created_at, updated_at) VALUES (?, ?, 'voucher', 1, 0, 'active', ?, now(), now())", id, name, merchant);
        return id;
    }

    /** 票务策略页「第三方券配置」的请求形状：内部价采购券。 */
    private void config(Session who, String template, String kind, String partner, long price) throws Exception {
        postAs(who, "/api/v1/ticketing/partner-vouchers/configs", json.writeValueAsString(Map.of("idempotency_key", "b138av-cfg-" + (++seq) + "-" + s,
                "entitlement_template_id", template, "settlement_mode", "internal_purchased", "partner_kind", kind, "partner_id", partner,
                "internal_price_cent", price))).andExpect(status().isOk());
    }

    /**
     * 本综合体一张已付通票：一张合作方券（不分摊收入）＋有价权益——组合通票为碰碰车 3000 与餐厅 2000，纯游乐通票只有碰碰车 5000。返回券码。
     */
    private String passVoucher(String tag, String voucherTemplate, String rideTemplate, boolean combo) {
        String type = "tt_b138av_" + tag + "_" + s;
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, status, created_at, updated_at)"
                + " VALUES (?, '含餐通票', 'fixed', 'active', now(), now())", type);
        String order = "order_b138av_" + tag + "_" + s;
        jdbc.update("INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, pay_status, issue_status, status,"
                + " created_at, updated_at, project_id) VALUES (?, ?, ?, 1, 'web', 5000, 'paid', 'issued', 'created', now(), now(), ?)",
                order, "ONO_B138AV_" + tag + "_" + s, type, project);
        String code = "PV-B138AV-" + tag + "-" + s;
        entitlement("ie_b138av_" + tag + "_" + s, type, order, voucherTemplate, code, restaurant, 0);
        entitlement("ie_b138av_" + tag + "_ride_" + s, type, order, rideTemplate, "RIDE-B138AV-" + tag + "-" + s, park, combo ? 3_000 : 5_000);
        if (combo) {
            entitlement("ie_b138av_" + tag + "_meal_" + s, type, order, rideTemplate, "MEAL-B138AV-" + tag + "-" + s, restaurant, 2_000);
        }
        return code;
    }

    private void entitlement(String id, String type, String order, String template, String code, String merchant, long revenue) {
        jdbc.update("INSERT INTO issued_entitlements (id, ticket_type_id, order_id, entitlement_template_id, entitlement_code, entitlement_type,"
                + " merchant_id, total_times, used_times, status, valid_from, valid_to, created_at, updated_at, allocated_revenue_cent)"
                + " VALUES (?, ?, ?, ?, ?, 'voucher', ?, 1, 0, 'active', now() - interval '1 day', now() + interval '30 days', now(), now(), ?)",
                id, type, order, template, code, merchant, revenue);
    }

    /** 票务策略页「核销回流导入」的请求形状，填核销时刻。 */
    private void importRedemption(Session who, String code, Instant redeemedAt) throws Exception {
        postAs(who, "/api/v1/ticketing/partner-vouchers/redemptions", json.writeValueAsString(Map.of("idempotency_key", "b138av-imp-" + (++seq) + "-" + s,
                "entitlement_code", code, "external_redemption_ref", "POS-B138AV-" + seq + "-" + s, "redeemed_at", redeemedAt.toString(),
                "source", "reconciliation_file"))).andExpect(status().isOk());
    }

    private void entity(String id, String name, String role) {
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at) VALUES (?, ?, ?, 'active', now(), now())",
                id, name, role);
    }

    private void merchant(String id, String name, String format, String settlementEntity) {
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, settlement_entity_id, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, 'active', now(), now())", id, name, format, project, settlementEntity);
    }

    private void attribution(String stream, String entityId) {
        jdbc.update("INSERT INTO revenue_stream_attribution (id, project_id, revenue_stream, management_entity_id, beneficiary_kind, status, updated_by,"
                + " updated_at) VALUES (?, ?, ?, ?, 'entity', 'active', 'tester', now())", "rsa_b138av_" + (++seq) + "_" + s, project, stream, entityId);
    }

    /** 建账号（角色名中文加纯数字后缀）；网页登录口令只用于本测试。 */
    private void user(String id, String accountType, String organization, String merchant, String... permissions) {
        String role = "role_" + id;
        jdbc.update("INSERT INTO roles (id, role_name, description, data_scope, status, created_at)"
                + " VALUES (?, ?, '第505条游乐与内部价券开票回归', 'project', 'active', now())", role, "游乐内部价券开票回归" + (++seq) + s);
        for (String code : permissions) {
            jdbc.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?)", role, code);
        }
        jdbc.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, ?, ?, ?, 'active', now())", id, id, accountType, organization, merchant);
        jdbc.update("""
                INSERT INTO auth_credentials (user_id, password_hash, password_algo, failed_attempt_count, locked_until,
                                              password_changed_at, status, created_at, updated_at)
                VALUES (?, ?, 'bcrypt', 0, NULL, now(), 'active', now(), now())
                """, id, new BCryptPasswordEncoder(10).encode(PASSWORD));
        jdbc.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", id, role);
    }

    /** 开票规则页「提交新版本」弹窗的真实请求形状（蛇形键），6 月 1 日起生效。 */
    private ResultActions submitRule(Session who, String sourceKey, String incomeType, String name) throws Exception {
        return postAs(who, "/api/v1/settlement/invoice-rules", "{\"idempotency_key\":\"b138av-rule-" + s + "\",\"source_key\":\"" + sourceKey + "\","
                + "\"income_type\":\"" + incomeType + "\",\"invoice_item_name\":\"" + name + "\",\"tax_category\":\"测试税目\","
                + "\"evidence_required\":\"对账单\",\"invoiceable\":true,\"effective_from\":\"2026-06-01\",\"reason\":\"按财税规定配置开票项目\","
                + "\"evidence_attachment_ids\":[]," + lines + "}");
    }

    private void approveAll(String review) throws Exception {
        for (String approver : List.of(financeApprover, taxApprover, legalApprover)) {
            approve(webLogin(approver), review);
        }
        approve(masterLogin(), review);
    }

    private void approve(Session who, String review) throws Exception {
        postAs(who, "/api/v1/platform/supervisor-review/" + review + "/approve",
                "{\"decision\":\"approved\",\"comment\":\"已核对开票规则\",\"idempotency_key\":\"b138av-ap-" + System.nanoTime() + "\"}")
                .andExpect(status().isOk());
    }

    private JsonNode items(Session who, LocalDate periodStart) throws Exception {
        return data(getAs(who, ITEMS + "?projectId=" + project + "&periodStart=" + periodStart + "&size=200").andExpect(status().isOk()))
                .path("items");
    }

    private static List<JsonNode> where(JsonNode array, String field, String value) {
        List<JsonNode> hits = new ArrayList<>();
        array.forEach(node -> {
            if (value.equals(node.path(field).asText(null))) {
                hits.add(node);
            }
        });
        return hits;
    }

    private static List<JsonNode> where(List<JsonNode> rows, String field, String value) {
        return rows.stream().filter(node -> value.equals(node.path(field).asText(null))).toList();
    }

    private static JsonNode only(List<JsonNode> rows) {
        assertThat(rows).hasSize(1);
        return rows.getFirst();
    }

    private ResultActions getAs(Session who, String url) throws Exception {
        return mockMvc.perform(get(url).cookie(who.cookies()).header("X-Terminal-Type", "web"));
    }

    private ResultActions postAs(Session who, String url, String content) throws Exception {
        return mockMvc.perform(post(url).cookie(who.cookies()).header("X-XSRF-TOKEN", who.csrf().getValue()).header("X-Terminal-Type", "web")
                .contentType(MediaType.APPLICATION_JSON).content(content));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    private Session webLogin(String loginName) throws Exception {
        MvcResult login = mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("login_name", loginName, "password", PASSWORD))))
                .andExpect(status().isOk())
                .andReturn();
        return new Session(login.getResponse().getCookie("admin_access_token"), login.getResponse().getCookie("XSRF-TOKEN"),
                login.getResponse().getCookie(BrowserDeviceRegistry.COOKIE));
    }

    /** 最高权限：USB 签名破窗登录（同 InvoiceSubjectRuleJdbcTests）。 */
    private Session masterLogin() throws Exception {
        MvcResult challenge = mockMvc.perform(post("/api/v1/auth/master/challenge")).andExpect(status().isOk()).andReturn();
        String text = json.readTree(challenge.getResponse().getContentAsString()).at("/data/challenge").asText();
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(MASTER_KEY_PAIR.getPrivate());
        signer.update(text.getBytes(StandardCharsets.UTF_8));
        MvcResult login = mockMvc.perform(post("/api/v1/auth/master/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("challenge", text, "signature", Base64.getEncoder().encodeToString(signer.sign())))))
                .andExpect(status().isOk())
                .andReturn();
        return new Session(login.getResponse().getCookie("admin_access_token"), login.getResponse().getCookie("XSRF-TOKEN"),
                login.getResponse().getCookie(BrowserDeviceRegistry.COOKIE));
    }

    private record Session(Cookie access, Cookie csrf, Cookie device) {
        Cookie[] cookies() {
            return new Cookie[] {access, csrf, device};
        }
    }

    private static KeyPair generateMasterKeyPair() {
        try {
            return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        } catch (Exception exception) {
            throw new IllegalStateException(exception);
        }
    }
}
