package com.complex.platform.settlement;

// 文件版本：V0.04

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.security.BrowserDeviceRegistry;
import com.complex.platform.support.PostedPayableFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.http.Cookie;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Base64;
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
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DN 段第 694 条（694-R1、694-R2）：开票项目、税目与「哪类往来对应哪条开票规则」由财务按来源维护，经财务、税务、法务三审加最高确认、按生效起始日起用；
 * 来源没有规则的照样出行、标「开票项目未配置」。依据：BSM:1760「税率、税目、发票对象和红冲流程由系统按有效规则配置并保留凭证关联」「所有税费规则和税费调整均须
 * 经过财务审核、税务审核、法务审核，再由顶层平台公司的老板最终确认后生效」；BSM:1803「平台内部各主体之间的往来需要开具发票，开票的具体规则一律按国家财税相关
 * 规定执行」；BSM:521「每次改动生成新版本，必须填写生效起始日期……已发生的业务一律按当时生效的版本计算」；第十八批 DN 段控制席判定第 1 点（未配置行照样能登记
 * 开票中、已开票）、第 5 点（审批未完的版本申请人能撤回，规矩 48）。
 *
 * <p>平台财务、三线审批人、商户账号走真实网页登录（prod 档，浏览器设备编号 Cookie），最高确认走 USB 签名破窗登录，都经真实授权链与真实复核接口；按前端蛇形键读。
 * 停车抵免成本月行照 ParkingVoucherSettlement.postMonth 的形状直造（月行与应收互指），应收经真实收款登记入口收清；开票清单生成走定时作业同一入口
 * （{@link LedgerInvoiceService#groupsToInvoice()} 只取本用例综合体的组后逐组 generate），结算单行走真实生成接口。固定在 2026 年 5～8 月，夹具随测试事务回滚。</p>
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
class InvoiceSubjectRuleJdbcTests {

    private static final LocalDate JUNE = LocalDate.of(2026, 6, 1);
    private static final LocalDate JULY = LocalDate.of(2026, 7, 1);
    private static final String RULES = "/api/v1/settlement/invoice-rules";
    private static final String ITEMS = "/api/v1/settlement/invoice-items";
    private static final String PASSWORD = "b138-invoice-rule-probe-password";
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
    @Autowired private JdbcSettlementInvoiceRepository invoiceRepository;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_b138isr_" + s;
    private final String city = "be_b138isr_city_" + s;
    private final String barCo = "be_b138isr_bar_" + s;
    private final String bar = "mch_b138isr_" + s;
    private final String finance = "usr_b138isr_fin_" + s;
    private final String financeApprover = "usr_b138isr_fr_" + s;
    private final String taxApprover = "usr_b138isr_tr_" + s;
    private final String legalApprover = "usr_b138isr_lr_" + s;
    private final String merchantUser = "usr_b138isr_mch_" + s;
    private final String manageOnly = "usr_b138isr_mgo_" + s;
    private final String lines = "\"parallel_lines\":[{\"line_code\":\"finance_review\",\"final_approver_id\":\"" + financeApprover + "\"},"
            + "{\"line_code\":\"tax_review\",\"final_approver_id\":\"" + taxApprover + "\"},"
            + "{\"line_code\":\"legal_review\",\"final_approver_id\":\"" + legalApprover + "\"}]";
    private int seq;

    @BeforeEach
    void seed() {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "开票规则综合体" + s);
        entity(city, "开票规则城市项目公司" + s, "project_company");
        entity(barCo, "开票规则酒吧经营公司" + s, "management_company");
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, settlement_entity_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', ?, ?, 'active', now(), now())", bar, "开票规则酒吧" + s, project, barCo);
        // 平台财务：持开票规则维护（税费规则同一批人）、开票清单查看与管理、收款登记；不挂商户。
        user(finance, "platform_admin", "platform-company", null,
                "finance.entity_tax.manage", "settlement.invoice.view", "settlement.invoice.manage", "finance.payment.register");
        for (String approver : List.of(financeApprover, taxApprover, legalApprover)) {
            user(approver, "platform_admin", "platform-company", null, "governance.supervisor_review.approve", "governance.supervisor_review.view");
        }
        user(merchantUser, "staff", project, bar, "settlement.invoice.view");
        user(manageOnly, "platform_admin", "platform-company", null, "settlement.invoice.manage", "settlement.invoice.view");
        for (String[] line : List.of(new String[] {"finance_review", financeApprover}, new String[] {"tax_review", taxApprover},
                new String[] {"legal_review", legalApprover})) {
            jdbc.update("INSERT INTO approval_lines(line_code,line_name,min_start_rank,entry_user_id,status) VALUES(?,?,1,?,'active')"
                    + " ON CONFLICT(line_code) DO UPDATE SET entry_user_id=EXCLUDED.entry_user_id,status='active'", line[0], line[0], line[1]);
        }
    }

    // ---------------------------------------------------------------- 694-R1

    /**
     * 694-R1 ①：停车抵免成本的开票规则停用后，该来源照样出行、标「开票项目未配置」（收入类型为空、不计税，来源键 parking_credit_cost）；导出同一取行方法
     * 开票项目列写「开票项目未配置」、收入类型与税率税额文建费列写「—」；未配置行照样能登记开票中、已开票（控制席判定第 1 点，不加闸）。
     * 修前没有规则即不生成：生成条数断言即红。
     */
    @Test
    void unconfiguredLedgerSourceStillListsRow() throws Exception {
        parkingMonth(JUNE, 1_200);
        jdbc.update("UPDATE invoice_subject_rules SET status = 'inactive' WHERE income_type = 'parking'");

        assertThat(generate()).as("没有规则的来源照样出行").isEqualTo(1);

        Session fin = webLogin(finance);
        List<JsonNode> rows = where(items(fin, JUNE), "ledger_source", "parking_credit_cost");
        assertThat(rows).hasSize(1);
        JsonNode row = rows.getFirst();
        assertThat(row.path("source_key").asText()).isEqualTo("parking_credit_cost");
        assertThat(row.path("invoice_item_name").isNull()).as("开票项目未配置").isTrue();
        assertThat(row.path("income_type").isNull()).isTrue();
        assertThat(row.path("amount_cent").asLong()).isEqualTo(1_200L);
        assertThat(row.path("vat_amount_cent").asLong()).isZero();

        List<String> exported = SettlementInvoiceController.exportRow(invoiceRepository.list(project, JUNE, null, null, null, 50, 0).getFirst());
        assertThat(exported.get(2)).isEqualTo("开票项目未配置");
        assertThat(List.of(exported.get(4), exported.get(6), exported.get(7), exported.get(8))).containsOnly("—");

        String id = row.path("id").asText();
        postAs(fin, ITEMS + "/" + id + "/status", "{\"status\":\"issuing\"}").andExpect(status().isOk());
        postAs(fin, ITEMS + "/" + id + "/status", "{\"status\":\"issued\",\"invoice_no\":\"FP-B138ISR-" + s
                + "\",\"actual_amount_cent\":1200,\"actual_tax_cent\":0}").andExpect(status().isOk());
        assertThat(jdbc.queryForObject("SELECT status FROM settlement_invoice_items WHERE id = ?", String.class, id)).isEqualTo("issued");
    }

    /**
     * 694-R1 ②（绿回归）：不改规则时，门票综合服务费、业态份额餐饮与通用卡酒吧收款三类行的发票项目、税目与收入类型与迁移前种子
     * （isr_ticket、isr_catering）逐字相同。
     */
    @Test
    void seedsKeepCurrentRules() throws Exception {
        String bill = bill(JUNE, 10_000);
        formatShare(bill, "catering", city, 6_000);
        String card = ledgerItem("payable", bar, "general_card_consume", 6_000, "2026-06", null);
        Session fin = webLogin(finance);
        // 第十八批 DN 段第 617 条 617-R1 ④（BSM:1750；改-6）：台账组按已收出，先经真实登记付款付清（出款前置已通过的付款确认，夹具）。
        com.complex.platform.support.PaymentConfirmationFixture.approvedArAp(jdbc, card);
        postAs(fin, "/api/v1/finance/ar-ap-items/" + card + "/payments", "{\"idempotency_key\":\"isr-pay-card-" + s
                + "\",\"amount_cent\":6000,\"payment_method\":\"bank_transfer\",\"bank_flow_ref\":\"flow_isr_card_" + s + "\"}")
                .andExpect(status().isOk());

        assertThat(data(postAs(fin, ITEMS + "/generate?billId=" + bill, "{}").andExpect(status().isOk())).asInt()).isEqualTo(2);
        assertThat(generate()).isEqualTo(1);

        Map<String, Object> ticket = jdbc.queryForMap("SELECT invoice_item_name, tax_category FROM invoice_subject_rules WHERE id = 'isr_ticket'");
        Map<String, Object> catering = jdbc.queryForMap("SELECT invoice_item_name, tax_category FROM invoice_subject_rules WHERE id = 'isr_catering'");
        JsonNode items = items(fin, JUNE);
        JsonNode ticketRow = only(where(where(items, "bill_id", bill), "income_type", "ticket"));
        assertThat(ticketRow.path("invoice_item_name").asText()).isEqualTo(ticket.get("invoice_item_name")).isEqualTo("综合体验服务费");
        assertThat(ticketRow.path("tax_category").asText()).isEqualTo(ticket.get("tax_category"));
        JsonNode shareRow = only(where(where(items, "bill_id", bill), "income_type", "catering"));
        assertThat(shareRow.path("invoice_item_name").asText()).isEqualTo(catering.get("invoice_item_name"));
        assertThat(shareRow.path("tax_category").asText()).isEqualTo(catering.get("tax_category"));
        JsonNode cardRow = only(where(items, "ledger_source", "general_card_consume"));
        assertThat(cardRow.path("income_type").asText()).isEqualTo("catering");
        assertThat(cardRow.path("invoice_item_name").asText()).isEqualTo(catering.get("invoice_item_name"));
        assertThat(cardRow.path("tax_category").asText()).isEqualTo(catering.get("tax_category"));
    }

    /**
     * 694-R1 ③：结算单已出门票综合服务费行后，ticket_service_fee 新版本把收入类型改成 spv_service、生效日早于该单月份并经三审加最高确认；
     * 再按该单生成不重复出行（已开额按来源键算）。修前没有开票规则维护入口：提交断言即红。
     */
    @Test
    void changedIncomeTypeDoesNotDuplicateBillLine() throws Exception {
        String bill = bill(JUNE, 10_000);
        Session fin = webLogin(finance);
        assertThat(data(postAs(fin, ITEMS + "/generate?billId=" + bill, "{}").andExpect(status().isOk())).asInt()).isEqualTo(1);

        JsonNode version = data(submit(fin, "isr-chg-" + s, "ticket_service_fee", "spv_service", "测试项目乙", "2026-05-01")
                .andExpect(status().isOk()));
        approveAll(version.path("review_id").asText());

        assertThat(data(postAs(fin, ITEMS + "/generate?billId=" + bill, "{}").andExpect(status().isOk())).asInt()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM settlement_invoice_items WHERE bill_id = ?", Integer.class, bill)).isEqualTo(1);
    }

    /**
     * 第十八批 EH 段第 705、709 条 705-R5（PGM:287「界面全中文」；BSM:522「可追溯到来源单据」）：结算单行的清单返回来源中文名 source_label，
     * 导出「来源单号」列写「来源中文名 单号」；来源改挂专属直付酒吧后写「单店门票与指定店直付（酒吧） 单号」。修前清单没有该键、导出只写单号：断言即红。
     */
    @Test
    void billLineShowsSourceLabelInListAndExport() throws Exception {
        String bill = bill(JUNE, 10_000);
        Session fin = webLogin(finance);
        assertThat(data(postAs(fin, ITEMS + "/generate?billId=" + bill, "{}").andExpect(status().isOk())).asInt()).isEqualTo(1);

        assertThat(only(where(items(fin, JUNE), "bill_id", bill)).path("source_label").asText(null)).isEqualTo("门票综合服务费");
        assertThat(exportedSource()).isEqualTo("门票综合服务费 " + bill);

        jdbc.update("UPDATE settlement_invoice_items SET source_key = 'exclusive_direct_share:bar' WHERE bill_id = ?", bill);
        assertThat(exportedSource()).isEqualTo("单店门票与指定店直付（酒吧） " + bill);
    }

    /**
     * 第十八批 EH 段第 709 条 709-R1（BSM:1761「税率、税目……按有效规则配置」；BSM:521「已发生的业务一律按当时生效的版本计算」）：财务给来源「单店门票与指定店直付
     * （酒吧）」提交 7 月 1 日起的新版本并批准后，7 月酒吧直付行用新项目名，同单餐饮店直付行与 6 月酒吧直付行仍用初值。修前没有这个来源：提交断言即红。
     */
    @Test
    void exclusiveBarRuleVersionAppliesOnlyToBarFromNextPeriod() throws Exception {
        Session fin = webLogin(finance);
        JsonNode version = data(submit(fin, "isr-exb-" + s, "exclusive_direct_share:bar", null, "酒吧直付新项目", "2026-07-01")
                .andExpect(status().isOk()));
        assertThat(version.path("income_type").asText()).isEqualTo("ticket");
        approveAll(version.path("review_id").asText());

        String restaurant = "mch_b138isr_rest_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'catering', ?, 'active', now(), now())", restaurant, "开票规则餐厅" + s, project);
        for (LocalDate month : List.of(JUNE, JULY)) {
            String bill = bill(month, 0);
            exclusiveItem(bill, bar, 5_000);
            exclusiveItem(bill, restaurant, 3_000);
            PostedPayableFixture.paidBill(jdbc, bill);
            assertThat(data(postAs(fin, ITEMS + "/generate?billId=" + bill, "{}").andExpect(status().isOk())).asInt()).isEqualTo(2);
        }
        assertThat(only(where(items(fin, JULY), "source_key", "exclusive_direct_share:bar")).path("invoice_item_name").asText()).isEqualTo("酒吧直付新项目");
        assertThat(only(where(items(fin, JUNE), "source_key", "exclusive_direct_share:bar")).path("invoice_item_name").asText()).isEqualTo("综合体验服务费");
        assertThat(only(where(items(fin, JULY), "source_key", "exclusive_direct_share:catering")).path("invoice_item_name").asText())
                .isNotBlank().isEqualTo(only(where(items(fin, JUNE), "source_key", "exclusive_direct_share:catering")).path("invoice_item_name").asText());
    }

    /**
     * 第十八批 EH 段第 707 条 707-R1（BSM:1804「平台内部各主体之间的往来需要开具发票，开票的具体规则一律按国家财税相关规定执行」；BSM:1761「税率、税目……按有效规则配置」；
     * 规矩 9「收到多少进清单多少」；规矩 64）：6 月单娱乐平台公司代付餐饮 100.00 元、「其他」50.00 元，城市项目公司还 60%、「其他」主管公司还清。初值不对外开票，
     * 不出行；财务把该来源改成对外开票并经三审、最高确认后，两家各出一行已还的钱——开票方娱乐平台公司、购方各是那家公司；城市项目公司还清后补一行。
     * 修前没有这个来源：提交断言即红。
     */
    @Test
    void domainAdvanceListsRepaidPartOnceRuleAllows() throws Exception {
        String supervisor = "be_b138isr_sup_" + s;
        entity(supervisor, "开票规则其他主管公司" + s, "management_company");
        String bill = bill(JUNE, 0);
        String cityAdvance = advance(bill + "|catering", city, 10_000);
        String otherAdvance = advance(bill + "|other|" + supervisor, supervisor, 5_000);
        Session fin = webLogin(finance);
        repay(fin, cityAdvance, 6_000);
        repay(fin, otherAdvance, 5_000);

        assertThat(generate()).as("初值不对外开票").isZero();

        JsonNode version = data(submit(fin, "isr-adv-" + s, "pass_domain_direct_settlement", "ticket", "代付垫款结算", "2026-06-01")
                .andExpect(status().isOk()));
        approveAll(version.path("review_id").asText());
        assertThat(generate()).isEqualTo(2);
        assertThat(advanceRows(fin)).containsExactlyInAnyOrder("be_ent_platform|" + city + "|6000|代付垫款结算|通票指定店代付",
                "be_ent_platform|" + supervisor + "|5000|代付垫款结算|通票指定店代付");

        repay(fin, cityAdvance, 4_000);
        assertThat(generate()).isEqualTo(1);
        assertThat(advanceRows(fin)).hasSize(3).contains("be_ent_platform|" + city + "|4000|代付垫款结算|通票指定店代付");
    }

    /** 照 SettlementPostingService 的代付应收（source_id＝单号|业态[|主管公司]），未收。 */
    private String advance(String sourceId, String company, long cent) {
        String id = ledgerItem("receivable", company, "pass_domain_direct_settlement", cent, "2026-06", null);
        jdbc.update("UPDATE ar_ap_items SET source_id = ? WHERE id = ?", sourceId, id);
        return id;
    }

    /** 真实登记收款（付款方是平台主体，先补已通过的付款确认）。 */
    private void repay(Session who, String item, long cent) throws Exception {
        com.complex.platform.support.PaymentConfirmationFixture.approvedArAp(jdbc, item);
        String key = (++seq) + "-" + s;
        postAs(who, "/api/v1/finance/ar-ap-items/" + item + "/payments", "{\"idempotency_key\":\"isr-repay-" + key + "\",\"amount_cent\":" + cent
                + ",\"payment_method\":\"bank_transfer\",\"bank_flow_ref\":\"flow_isr_repay_" + key + "\"}").andExpect(status().isOk());
    }

    private List<String> advanceRows(Session who) throws Exception {
        return where(items(who, JUNE), "ledger_source", "pass_domain_direct_settlement").stream().map(row -> String.join("|",
                row.path("subject_entity_id").asText(), row.path("buyer_entity_id").asText(), row.path("amount_cent").asText(),
                row.path("invoice_item_name").asText(), row.path("source_label").asText())).toList();
    }

    private void exclusiveItem(String bill, String merchant, long cent) {
        jdbc.update("INSERT INTO settlement_items (id, bill_id, merchant_id, distribution_method, calculated_amount_cent, final_amount_cent, status)"
                + " VALUES (?, ?, ?, 'exclusive_full', ?, ?, 'draft')", "si_b138isr_" + (++seq) + "_" + s, bill, merchant, cent, cent);
    }

    /** 本综合体 6 月第一行导出的「来源单号」列。 */
    private String exportedSource() {
        return SettlementInvoiceController.exportRow(invoiceRepository.list(project, JUNE, null, null, null, 50, 0).getFirst()).get(12);
    }

    // ---------------------------------------------------------------- 694-R2

    /**
     * 694-R2 ①：财务提交停车抵免成本新版本（7 月 1 日起），审批中不生效；三线批准、最高确认后，今天生效的版本为新版本，7 月组（作废原行后重出）用新项目名，
     * 6 月组仍是种子项目名。修前 404：提交断言即红。
     */
    @Test
    void submitApproveAndApplyByEffectiveDate() throws Exception {
        parkingMonth(JUNE, 1_200);
        parkingMonth(JULY, 800);
        String seedName = jdbc.queryForObject("SELECT invoice_item_name FROM invoice_subject_rules WHERE id = 'isr_parking'", String.class);
        Session fin = webLogin(finance);

        JsonNode version = data(submit(fin, "isr-ok-" + s, "parking_credit_cost", "parking", "测试项目甲", "2026-07-01")
                .andExpect(status().isOk()));
        assertThat(version.path("review_status").asText()).isEqualTo("pending_review");
        assertThat(version.path("invoice_item_name").asText()).isEqualTo("测试项目甲");
        String id = version.path("id").asText();
        assertThat(only(where(rules(fin).path("versions"), "id", id)).path("review_status").asText()).isEqualTo("pending_review");

        assertThat(generate()).isEqualTo(2);
        assertThat(parkingNames(fin, JULY)).as("草案不生效").containsExactly(seedName);

        approveAll(version.path("review_id").asText());
        JsonNode parking = only(where(rules(fin).path("sources"), "source_key", "parking_credit_cost"));
        assertThat(parking.path("subject_source").asText()).isEqualTo("停车收款主体城市项目公司（购方为承担的酒吧或全国积分结算中心）");
        assertThat(parking.path("in_force").path("id").asText()).isEqualTo(id);
        assertThat(only(where(rules(fin).path("versions"), "id", id)).path("review_status").asText()).isEqualTo("approved");

        String julyRow = only(where(items(fin, JULY), "ledger_source", "parking_credit_cost")).path("id").asText();
        postAs(fin, ITEMS + "/" + julyRow + "/status", "{\"status\":\"voided\",\"remark\":\"开票规则已配，作废重出\"}").andExpect(status().isOk());
        assertThat(generate()).isEqualTo(1);
        assertThat(parkingNames(fin, JULY)).containsExactly("测试项目甲");
        assertThat(parkingNames(fin, JUNE)).containsExactly(seedName);
    }

    /** 694-R2 ②：任一线驳回后显示已驳回，生成仍取种子。修前 404：提交断言即红。 */
    @Test
    void rejectedVersionNeverApplies() throws Exception {
        parkingMonth(JULY, 800);
        String seedName = jdbc.queryForObject("SELECT invoice_item_name FROM invoice_subject_rules WHERE id = 'isr_parking'", String.class);
        Session fin = webLogin(finance);
        JsonNode version = data(submit(fin, "isr-rej-" + s, "parking_credit_cost", "parking", "测试项目丙", "2026-07-01")
                .andExpect(status().isOk()));

        approve(webLogin(taxApprover), version.path("review_id").asText(), "rejected").andExpect(status().isOk());

        assertThat(only(where(rules(fin).path("versions"), "id", version.path("id").asText())).path("review_status").asText())
                .isEqualTo("rejected");
        assertThat(generate()).isEqualTo(1);
        assertThat(parkingNames(fin, JULY)).containsExactly(seedName);
    }

    /** 694-R2 ③：同来源同生效日已有审批中的版本，再提交 409。修前 404：断言即红。 */
    @Test
    void sameDateConflict() throws Exception {
        Session fin = webLogin(finance);
        submit(fin, "isr-dup1-" + s, "parking_credit_cost", "parking", "测试项目丁", "2026-08-01").andExpect(status().isOk());
        JsonNode error = body(submit(fin, "isr-dup2-" + s, "parking_credit_cost", "parking", "测试项目戊", "2026-08-01")
                .andExpect(status().isConflict()));
        assertThat(error.path("detail_code").asText()).isEqualTo("INVOICE_RULE_VERSION_CONFLICT");
    }

    /**
     * 694-R2 ④：商户账号看不了（403）；只有开票清单管理码的账号提交不了（403）；不认识的来源、非业态来源收入类型填「全部收入」或不填一律 400；
     * 业态来源填了不同的收入类型 400；三条线缺税务部门起点 409。修前 404：断言即红。
     */
    @Test
    void gatesRejectMerchantMissingPermissionAndInvalidInput() throws Exception {
        getAs(webLogin(merchantUser), RULES).andExpect(status().isForbidden());
        submit(webLogin(manageOnly), "isr-mgo-" + s, "parking_credit_cost", "parking", "测试项目己", "2026-08-01")
                .andExpect(status().isForbidden());

        Session fin = webLogin(finance);
        expectInvalid(submit(fin, "isr-foo-" + s, "foo", "parking", "测试项目己", "2026-08-01"));
        expectInvalid(submit(fin, "isr-all-" + s, "parking_credit_cost", "all", "测试项目己", "2026-08-01"));
        expectInvalid(submit(fin, "isr-none-" + s, "parking_credit_cost", null, "测试项目己", "2026-08-01"));
        expectInvalid(submit(fin, "isr-fix-" + s, "pass_format_share:catering", "ticket", "测试项目己", "2026-08-01"));

        jdbc.update("UPDATE approval_lines SET entry_user_id = NULL WHERE line_code = 'tax_review'");
        JsonNode error = body(submit(fin, "isr-route-" + s, "parking_credit_cost", "parking", "测试项目己", "2026-08-01")
                .andExpect(status().isConflict()));
        assertThat(error.path("detail_code").asText()).isEqualTo("TAX_DEPARTMENT_ROUTING_REQUIRED");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM invoice_subject_rules WHERE invoice_item_name = '测试项目己'", Integer.class)).isZero();
    }

    /**
     * 694-R2 ④（业态来源）：组合通票餐饮份额不填收入类型即取固定的 catering；批准后 8 月结算单的餐饮份额行收入类型仍为 catering、项目名用新版本、
     * 税率按 catering 取。修前 404：提交断言即红。
     */
    @Test
    void formatShareSourceKeepsFixedIncomeType() throws Exception {
        Session fin = webLogin(finance);
        JsonNode version = data(submit(fin, "isr-cat-" + s, "pass_format_share:catering", null, "测试餐饮项目", "2026-08-01")
                .andExpect(status().isOk()));
        assertThat(version.path("income_type").asText()).isEqualTo("catering");
        assertThat(only(where(rules(fin).path("versions"), "id", version.path("id").asText())).path("income_type").asText())
                .isEqualTo("catering");
        approveAll(version.path("review_id").asText());

        LocalDate august = LocalDate.of(2026, 8, 1);
        jdbc.update("INSERT INTO settlement_tax_configs (id, business_entity_id, income_type, tax_type, applicable, rate_bps, rounding_mode, status,"
                + " is_draft) VALUES (?, ?, 'catering', 'vat', TRUE, 600, 'HALF_UP', 'active', FALSE)", "stc_b138isr_" + s, city);
        String bill = bill(august, 0);
        formatShare(bill, "catering", city, 6_000);
        assertThat(data(postAs(fin, ITEMS + "/generate?billId=" + bill, "{}").andExpect(status().isOk())).asInt()).isEqualTo(1);
        JsonNode row = only(where(items(fin, august), "bill_id", bill));
        assertThat(row.path("income_type").asText()).isEqualTo("catering");
        assertThat(row.path("invoice_item_name").asText()).isEqualTo("测试餐饮项目");
        assertThat(row.path("vat_rate_bps").asInt()).isEqualTo(600);
    }

    /**
     * 694-R2 ⑤：迁来的规则——没有营销成本与赠送权益兑付；门票综合服务费今天生效的项目名为「综合体验服务费」；演出份额按业态固定为 show；
     * 游乐域内结算没有初值（开票项目未配置）。修前 404：断言即红。
     */
    @Test
    void migratedRulesListedPerSource() throws Exception {
        JsonNode rules = rules(webLogin(finance));
        List<String> incomes = new ArrayList<>();
        rules.path("versions").forEach(v -> incomes.add(v.path("income_type").asText()));
        rules.path("sources").forEach(v -> incomes.add(v.path("in_force").path("income_type").asText()));
        assertThat(incomes).isNotEmpty().doesNotContain("marketing", "giveaway_transfer");
        assertThat(only(where(rules.path("sources"), "source_key", "ticket_service_fee")).path("in_force").path("invoice_item_name").asText())
                .isEqualTo("综合体验服务费");
        assertThat(only(where(rules.path("sources"), "source_key", "pass_format_share:media")).path("fixed_income_type").asText())
                .isEqualTo("show");
        // 第十八批 EH 段第 709 条 709-R1：单店门票与指定店直付按商户业态各一个来源，初值抄各业态现行规则；「其他」的收入类型由财务选。
        for (String[] seed : List.of(new String[] {"bar", "ticket", "ticket_service_fee"}, new String[] {"amusement", "game", "pass_format_share:amusement"},
                new String[] {"media", "show", "pass_format_share:media"}, new String[] {"catering", "catering", "pass_format_share:catering"},
                new String[] {"retail", "retail", "pass_format_share:retail"}, new String[] {"other", null, "ticket_service_fee"})) {
            JsonNode source = only(where(rules.path("sources"), "source_key", "exclusive_direct_share:" + seed[0]));
            JsonNode origin = only(where(rules.path("sources"), "source_key", seed[2]));
            assertThat(source.path("fixed_income_type").asText(null)).isEqualTo(seed[1]);
            assertThat(source.path("in_force").path("invoice_item_name")).isEqualTo(origin.path("in_force").path("invoice_item_name"));
            assertThat(source.path("in_force").path("income_type")).isEqualTo(origin.path("in_force").path("income_type"));
        }
        // 第十八批 EH 段第 707 条 707-R1（BSM:1804「平台内部各主体之间的往来需要开具发票」）：代付单列一个来源，初值不对外开票，收入类型由财务选。
        JsonNode advance = only(where(rules.path("sources"), "source_key", "pass_domain_direct_settlement"));
        assertThat(advance.path("source_label").asText()).isEqualTo("通票指定店代付");
        assertThat(advance.path("fixed_income_type").isNull()).isTrue();
        assertThat(advance.path("in_force").path("invoiceable").asBoolean(true)).as("初值不对外开票").isFalse();
        JsonNode amusement = only(where(rules.path("sources"), "source_key", "amusement_domain_settlement"));
        assertThat(amusement.path("in_force").isNull()).isTrue();
        // 第 889 条：原公司报酬往来与派驻提成拨付同一类收入，初值随迁移带出。
        assertThat(where(rules.path("sources"), "source_key", "former_payer_transfer")).singleElement()
                .satisfies(v -> assertThat(v.path("in_force").path("income_type").asText()).isEqualTo("staff_remuneration"));
        assertThat(amusement.path("fixed_income_type").isNull()).isTrue();
    }

    /**
     * 控制席判定第 5 点（规矩 48）：审批没完的版本，提交人本人能撤回（复核单关为已撤回），别人撤不了；撤回后同来源同生效日可以重新提交。修前 404：断言即红。
     * R1 意见 2：别人用同样持开票规则维护权限的平台财务乙——乙撤甲的版本 403 INVOICE_RULE_SUBMITTER_ONLY，版本仍审批中、复核单仍待审。
     */
    @Test
    void submitterWithdrawsPendingVersion() throws Exception {
        Session fin = webLogin(finance);
        JsonNode version = data(submit(fin, "isr-wd-" + s, "parking_credit_cost", "parking", "测试项目庚", "2026-09-01")
                .andExpect(status().isOk()));
        String id = version.path("id").asText();

        String financeB = "usr_b138isr_fin2_" + s;
        user(financeB, "platform_admin", "platform-company", null, "finance.entity_tax.manage", "settlement.invoice.view");
        assertThat(body(postAs(webLogin(financeB), RULES + "/" + id + "/withdraw", "{\"idempotency_key\":\"isr-wd-x-" + s + "\"}")
                .andExpect(status().isForbidden())).path("detail_code").asText()).isEqualTo("INVOICE_RULE_SUBMITTER_ONLY");
        assertThat(only(where(rules(fin).path("versions"), "id", id)).path("review_status").asText()).as("乙撤不了，版本仍审批中")
                .isEqualTo("pending_review");
        assertThat(jdbc.queryForObject("SELECT review_status FROM supervisor_review_decisions WHERE review_id = ?", String.class,
                version.path("review_id").asText())).as("复核单仍待审").isEqualTo("pending_review");
        JsonNode withdrawn = data(postAs(fin, RULES + "/" + id + "/withdraw", "{\"idempotency_key\":\"isr-wd-ok-" + s + "\"}")
                .andExpect(status().isOk()));
        assertThat(withdrawn.path("review_status").asText()).isEqualTo("withdrawn");
        assertThat(jdbc.queryForObject("SELECT review_status FROM supervisor_review_decisions WHERE review_id = ?", String.class,
                version.path("review_id").asText())).isEqualTo("withdrawn");
        assertThat(only(where(rules(fin).path("versions"), "id", id)).path("review_status").asText()).isEqualTo("withdrawn");

        submit(fin, "isr-wd-again-" + s, "parking_credit_cost", "parking", "测试项目辛", "2026-09-01").andExpect(status().isOk());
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

    /**
     * 照 ParkingVoucherSettlement.postMonth：城市项目公司对承担商户的停车抵免成本月度应收（月行 pccm_…，应收 arap_pcc_＋月行号去前缀，两行互指），
     * 再经真实收款登记入口收清（停车应收不过付款确认闸）。
     */
    private void parkingMonth(LocalDate month, long amountCent) throws Exception {
        String code = UUID.randomUUID().toString().replace("-", "");
        String monthId = "pccm_" + code;
        String itemId = "arap_pcc_" + code;
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,"
                        + " unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id)"
                        + " VALUES (?, ?, 'receivable', ?, 'parking_credit_cost', ?, ?, 0, ?, 'CNY', ?, ?, 'pending_collection', now(), now(), ?, ?)",
                itemId, "ARAP-PCC-" + code.substring(0, 12), bar, monthId, amountCent, amountCent, month.plusMonths(1).withDayOfMonth(5),
                month.toString().substring(0, 7), bar, project);
        jdbc.update("INSERT INTO parking_credit_cost_months (id, project_id, merchant_id, bearer_entity_id, receiver_entity_id, cost_month, amount_cent,"
                + " ar_ap_item_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?)", monthId, project, bar, barCo, city, month, amountCent, itemId);
        postAs(webLogin(finance), "/api/v1/finance/ar-ap-items/" + itemId + "/payments", "{\"idempotency_key\":\"isr-pay-" + code
                + "\",\"amount_cent\":" + amountCent + ",\"payment_method\":\"bank_transfer\",\"bank_flow_ref\":\"flow_isr_" + code + "\"}")
                .andExpect(status().isOk());
    }

    /** 一张已确认的月度结算单（门票综合服务费 compFee）。 */
    private String bill(LocalDate month, long compFee) {
        String id = "sb_b138isr_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, comp_service_fee_exclusive_cent, distribution_method, status)"
                + " VALUES (?, ?, ?, ?, ?, 'by_rank_tier', 'confirmed')", id, project, month, month.withDayOfMonth(month.lengthOfMonth()), compFee);
        return id;
    }

    private void formatShare(String bill, String format, String entity, long cent) {
        jdbc.update("INSERT INTO settlement_bill_format_shares (bill_id, business_format, beneficiary_kind, beneficiary_entity_id,"
                + " inter_entity_net_cent, unverified_net_cent) VALUES (?, ?, 'entity', ?, ?, 0)", bill, format, entity, cent);
        PostedPayableFixture.paidBill(jdbc, bill);   // 第十八批 EH 段第 705 条 705-R1：清单按台账账面与已付取小
    }

    private String ledgerItem(String direction, String counterparty, String source, long amount, String period, String merchant) {
        String id = "arap_b138isr_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,"
                + " unpaid_amount_cent, currency, due_date, accounting_period, status, created_at, updated_at, merchant_id, project_id)"
                + " VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, 'CNY', ?, ?, ?, now(), now(), ?, ?)",
                id, "ARAP-ISR-" + seq + "-" + s, direction, counterparty, source, id, amount, amount, LocalDate.of(2026, 7, 5), period,
                "payable".equals(direction) ? "pending_payment" : "pending_collection", merchant, project);
        return id;
    }

    private void entity(String id, String name, String role) {
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at) VALUES (?, ?, ?, 'active', now(), now())",
                id, name, role);
    }

    /** 建账号（角色名中文加纯数字后缀）；网页登录口令只用于本测试。 */
    private void user(String id, String accountType, String organization, String merchant, String... permissions) {
        String role = "role_" + id;
        jdbc.update("INSERT INTO roles (id, role_name, description, data_scope, status, created_at)"
                + " VALUES (?, ?, '第694条开票规则回归', 'project', 'active', now())", role, "开票规则回归" + (++seq) + s);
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

    /** 开票规则页「提交新版本」弹窗的真实请求形状（蛇形键）；incomeType 为空即不带该键。 */
    private ResultActions submit(Session who, String key, String sourceKey, String incomeType, String name, String effectiveFrom) throws Exception {
        return postAs(who, RULES, "{\"idempotency_key\":\"" + key + "\",\"source_key\":\"" + sourceKey + "\","
                + (incomeType == null ? "" : "\"income_type\":\"" + incomeType + "\",")
                + "\"invoice_item_name\":\"" + name + "\",\"tax_category\":\"测试税目\",\"evidence_required\":\"对账单\",\"invoiceable\":true,"
                + "\"effective_from\":\"" + effectiveFrom + "\",\"reason\":\"按财税规定调整开票项目\",\"evidence_attachment_ids\":[]," + lines + "}");
    }

    private void approveAll(String review) throws Exception {
        for (String approver : List.of(financeApprover, taxApprover, legalApprover)) {
            approve(webLogin(approver), review, "approved").andExpect(status().isOk());
        }
        approve(masterLogin(), review, "approved").andExpect(status().isOk());
    }

    private ResultActions approve(Session who, String review, String decision) throws Exception {
        return postAs(who, "/api/v1/platform/supervisor-review/" + review + "/approve",
                "{\"decision\":\"" + decision + "\",\"comment\":\"已核对开票规则\",\"idempotency_key\":\"isr-ap-" + System.nanoTime() + "\"}");
    }

    private void expectInvalid(ResultActions result) throws Exception {
        assertThat(body(result.andExpect(status().isBadRequest())).path("detail_code").asText()).isEqualTo("VALIDATION_FAILED");
    }

    private JsonNode rules(Session who) throws Exception {
        return data(getAs(who, RULES).andExpect(status().isOk()));
    }

    private JsonNode items(Session who, LocalDate periodStart) throws Exception {
        return data(getAs(who, ITEMS + "?projectId=" + project + "&periodStart=" + periodStart + "&size=200").andExpect(status().isOk()))
                .path("items");
    }

    /** 该月停车抵免成本在占额三态（待开票、开票中、已开票）的行的项目名。 */
    private List<String> parkingNames(Session who, LocalDate month) throws Exception {
        List<String> names = new ArrayList<>();
        for (JsonNode row : where(items(who, month), "ledger_source", "parking_credit_cost")) {
            if (List.of("pending", "issuing", "issued").contains(row.path("status").asText())) {
                names.add(row.path("invoice_item_name").asText());
            }
        }
        return names;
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

    private JsonNode body(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return body(result).path("data");
    }

    private Session webLogin(String loginName) throws Exception {
        MvcResult login = mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("login_name", loginName, "password", PASSWORD))))
                .andExpect(status().isOk())
                .andReturn();
        return new Session(login.getResponse().getCookie("admin_access_token"), login.getResponse().getCookie("XSRF-TOKEN"),
                login.getResponse().getCookie(BrowserDeviceRegistry.COOKIE));
    }

    /** 最高权限：USB 签名破窗登录（同 ExportFileJdbcIntegrationTests）。 */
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
