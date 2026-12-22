package com.complex.platform.amusement;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.contains;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.amusement.dto.CompensationBatchConfirmRequest;
import com.complex.platform.amusement.dto.CompensationBatchInitiateRequest;
import com.complex.platform.amusement.dto.ParkWideFaultConfirmRequest;
import com.complex.platform.amusement.dto.ParkWideFaultInitiateRequest;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.governance.review.SupervisorReviewService;
import com.complex.platform.settlement.LedgerInvoiceService;
import com.complex.platform.settlement.RetroText;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.PaymentConfirmationFixture;
import com.complex.platform.support.TestSecurityActors;
import com.complex.platform.support.WebLoginFixture;
import com.complex.platform.ticketing.CompensationFulfillmentPort;
import com.complex.platform.ticketing.EntitlementTemplateRecord;
import com.complex.platform.ticketing.InternalSettlementPriceResolver;
import com.complex.platform.ticketing.IssuedEntitlementRecord;
import com.complex.platform.ticketing.TicketCodeFixture;
import com.complex.platform.ticketing.TicketInstanceRecord;
import com.complex.platform.ticketing.TicketOrderRecord;
import com.complex.platform.ticketing.TicketTypeEntitlementRecord;
import com.complex.platform.ticketing.TicketTypeRecord;
import com.complex.platform.ticketing.TicketingRepository;
import com.complex.platform.ticketing.TicketingService;
import com.complex.platform.ticketing.VerificationResponse;
import com.complex.platform.ticketing.dto.VerificationRequest;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DN 段第 617 条、第 533 条（BSM:1750「开票金额≤已收−已退−已开」「退款后先红冲再重开」；改-6；JDN-05「付多少开多少，余款到账后另出差额行」）：
 * 补偿新增履约结算按已收进开票清单，撤销后列待红冲。R1 意见 7：原在 ParkWideFaultCompensationJdbcIntegrationTests 的一条挪到本类，承担方财务（登记收付款）与
 * 开票清单查看人走 prod 档真实网页登录（浏览器设备编号 Cookie）与真实授权链，断言与造数照旧（全园故障、补偿批次、核销与撤销仍走服务入口、以负责人与工程岗、
 * 平台管理员身份办）。夹具随测试事务回滚，同原类：一张已入场核销的通票、补发酒水权益挂内部结算价目录 1200。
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
class ParkWideFaultCompensationInvoiceJdbcTests {

    private static final String HEAD = AmusementParkWideFaultService.ROLE_HEAD;
    private static final String ENG = AmusementParkWideFaultService.ROLE_ENGINEERING_SAFETY;
    /** 承担主体：游乐公司（V354 主体主数据种子，active）。 */
    private static final String BEARER = "be_amusement";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private LedgerInvoiceService ledgerInvoices;
    @Autowired private AmusementFaultCompensationService compensationService;
    @Autowired private AmusementParkWideFaultService faultService;
    @Autowired private TicketingRepository ticketingRepository;
    @Autowired private TicketingService ticketingService;
    @Autowired private JdbcTemplate jdbcTemplate;
    @Autowired private AmusementBusinessDayService businessDays;
    @Autowired private AmusementSessionLifecycleService lifecycle;
    @Autowired private AmusementRepository amusementRepository;
    @Autowired private SupervisorReviewService reviews;
    @Autowired private CompensationFulfillmentPort compensationFulfillmentPort;
    @Autowired private BusinessDayResolver businessDayResolver;

    private String suffix;
    private String projectId;
    private String amusementProjectId;
    private String sessionId;
    private String ticketTypeId;
    private String orderId;
    private String headUser;
    private String engineeringUser;
    private String deviceCode;
    private String providerMerchantId;      // 补发权益的实际提供方商户
    private String drinkItemCode;           // 酒水权益的内部结算价目录条目
    private WebLoginFixture web;
    private RequestPostProcessor finance;   // 承担方财务：登记收付款（finance.payment.register）

    @BeforeEach
    void seed() throws Exception {
        suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        InternalPayDayFixtures.seed(jdbcTemplate); // 补偿应付按付账日规则与日历推算到期日
        projectId = "prj_cg08b_" + suffix;
        jdbcTemplate.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at)"
                + " VALUES (?, 'complex', '补偿测试综合体', 'active', now(), now())", projectId);
        Instant now = Instant.now();
        amusementProjectId = "amp_cg08b_" + suffix;
        jdbcTemplate.update("INSERT INTO amusement_projects (id, project_name, capacity, open_status, created_at, updated_at)"
                + " VALUES (?, '补偿测试项目', 100, 'open', ?, ?)", amusementProjectId, Timestamp.from(now), Timestamp.from(now));
        AmusementBusinessDayTestFixture.bind(jdbcTemplate, amusementProjectId, projectId);
        AmusementBusinessDayTestFixture.approve(jdbcTemplate, businessDays, reviews, projectId,
                "Asia/Shanghai", 10, now.minus(3, ChronoUnit.DAYS));
        jdbcTemplate.update("UPDATE amusement_projects SET location_point_id=? WHERE id=?", "point_cg08b_" + suffix, amusementProjectId);
        sessionId = "ses_cg08b_" + suffix;
        jdbcTemplate.update("INSERT INTO amusement_sessions (id, project_id, start_time, end_time, capacity, used_capacity, status,"
                + " created_at, updated_at) VALUES (?, ?, ?, ?, 100, 1, 'open', ?, ?)", sessionId, amusementProjectId,
                Timestamp.from(now.minus(30, ChronoUnit.MINUTES)), Timestamp.from(now.plus(60, ChronoUnit.MINUTES)),
                Timestamp.from(now), Timestamp.from(now));
        lifecycle.lockSessionWindow(amusementRepository.findSessionById(sessionId).orElseThrow());
        ticketTypeId = "tt_cg08b_" + suffix;
        ticketingRepository.saveTicketType(new TicketTypeRecord(ticketTypeId, "补偿测试通票", "flat", 8800L, 8800L, 8800L, false,
                "published", 1, 60, now, now, null, 0, null, false, null, TicketTypeRecord.NO_COMBO_DISCOUNT));
        String amusementTemplate = template("amusement_pass", 5500L);
        String drinkTemplate = template("bar_drink", 3300L);
        providerMerchantId = "mch_cg08b_" + suffix;
        jdbcTemplate.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at)"
                + " VALUES (?, '补偿测试提供方', 'bar', 'active', now(), now())", providerMerchantId);
        drinkItemCode = catalog("drink", 1200L);
        jdbcTemplate.update("UPDATE entitlement_templates SET catalog_item_code=? WHERE id=?", drinkItemCode, drinkTemplate);
        orderId = "ord_cg08b_" + suffix;
        ticketingRepository.saveTicketOrder(new TicketOrderRecord(orderId, "ON-" + suffix, "cus_cg08b_" + suffix, ticketTypeId, null, 1,
                LocalDate.now(), "web", null, 8800L, null, 8800L, 0L, "CNY", "paid", "issued", "created", now, now, null, null, null));
        jdbcTemplate.update("UPDATE ticket_orders SET project_id=? WHERE id=?", projectId, orderId);
        String parentTicket = "tkt_cg08b_" + suffix;
        ticketingRepository.saveTicketInstance(new TicketInstanceRecord(parentTicket, "T-" + suffix, orderId,
                ticketTypeId, 1, 3, 1, "cus_cg08b_" + suffix, "cus_cg08b_" + suffix, "active", null, null, now, now, null));
        String verifiedEntitlementId = entitlement("a", amusementTemplate, "amusement_pass", 1, 1, now.minus(2, ChronoUnit.DAYS),
                now.plus(5, ChronoUnit.DAYS), parentTicket, 1);
        entitlement("b", amusementTemplate, "amusement_pass", 1, 0, now.minus(2, ChronoUnit.DAYS), now.plus(5, ChronoUnit.DAYS), parentTicket, 2);
        entitlement("c", amusementTemplate, "amusement_pass", 1, 0, now.minus(10, ChronoUnit.DAYS), now.minus(1, ChronoUnit.DAYS), parentTicket, 3);
        entitlement("d", drinkTemplate, "bar_drink", 1, 0, now.minus(2, ChronoUnit.DAYS), now.plus(5, ChronoUnit.DAYS), parentTicket, 1);
        String entryVerificationId = "amv_cg08b_" + suffix;
        jdbcTemplate.update("INSERT INTO amusement_verifications (id, project_id, session_id, credential_payload, device_id, staff_id,"
                + " verification_result, failure_reason, evidence_attachment_ids, created_at, verified_people, direction, entitlement_id)"
                + " VALUES (?, ?, ?, 'payload', 'dev', NULL, 'success', NULL, '[]'::jsonb, ?, 1, 'entry', ?)",
                entryVerificationId, amusementProjectId, sessionId, Timestamp.from(now.minus(20, ChronoUnit.MINUTES)), verifiedEntitlementId);
        lifecycle.recordEntryWindow(entryVerificationId, businessDays.requireWindow(amusementProjectId, now.minus(20, ChronoUnit.MINUTES)));
        headUser = user("head", List.of("amusement.park_fault.confirm_as_head", "amusement.park_fault.view",
                "amusement.compensation_policy.manage"));
        engineeringUser = user("eng", List.of("amusement.park_fault.confirm_as_engineering_safety", "amusement.park_fault.view"));
        web = new WebLoginFixture(mockMvc, jdbcTemplate);
        finance = web.staff("usr_cg08b_fin_" + suffix, "platform_admin", "org_1", null, "finance.payment.register");
    }

    @AfterEach
    void tearDown() {
        TestSecurityActors.clear();
    }

    /**
     * 第十八批 DN 段第 617 条 617-R1 ①与第 533 条 533-R1（BSM:1750「开票金额≤已收−已退−已开」「退款后先红冲再重开」；改-6；JDN-05「付多少开多少，余款到账后
     * 另出差额行」；JDN-34；控制席判定第 7 点）：上月两份补偿应付 A、B 各 1200。A 付 500 后只出 500；开出后 A 再付 700、B 付 1200，另出差额 1900；
     * 再撤销 B 的核销（已付清：冲正、重述并挂追收）——该组账面 1200、已收 2400，应开 1200、已开 2400，列已超开 1200，说明写补偿冲正所在营业月与对应原月、
     * 要先红冲；两行红冲后按 1200 重开。修前按账面出 2400，第一处断言即红。
     */
    @Test
    void partiallyPaidCompensationInvoicesPaidAndReversalListsPendingRedReversal() throws Exception {
        invoiceableProvider();
        String itemId = issueFullReissue();
        VerificationResponse a = verify("dn617-a-" + suffix, compensationEntitlement(itemId, "bar_drink"));
        String other = compensationEntitlement(itemId, "amusement_pass");
        markEntryVerified(other);
        compensationFulfillmentPort.recordFulfillment(itemId, other, "ver_" + other, providerMerchantId, Instant.now(),
                new InternalSettlementPriceResolver.VersionedPrice(1200L, drinkItemCode + "_v1"));
        String payableA = payableOf(a.id());
        String payableB = payableOf("ver_" + other);
        YearMonth lastMonth = moveCompensationPayableToLastMonth();
        RequestPostProcessor viewer = web.staff("usr_cg08b_inv_" + suffix, "platform_admin", "org_1", null, "settlement.invoice.view");

        payCompensation(payableA, 500L, "a1");
        assertThat(generateLedgerInvoices()).isEqualTo(1);
        invoiceView(viewer, "/api/v1/settlement/invoice-items", lastMonth).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.ledger_source == 'compensation_fulfillment')].amount_cent", contains(500)));
        jdbcTemplate.update("UPDATE settlement_invoice_items SET status = 'issued' WHERE project_id = ?", projectId);

        payCompensation(payableA, 700L, "a2");
        payCompensation(payableB, 1_200L, "b");
        assertThat(generateLedgerInvoices()).isEqualTo(1);
        invoiceView(viewer, "/api/v1/settlement/invoice-items", lastMonth).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.status == 'pending')].amount_cent", contains(1900)));
        jdbcTemplate.update("UPDATE settlement_invoice_items SET status = 'issued' WHERE project_id = ?", projectId);

        TestSecurityActors.asPlatformAdmin(); // 上一个 MockMvc 请求结束时清掉了安全上下文，撤销核销回到平台管理员身份。
        compensationFulfillmentPort.reverseFulfillment("ver_" + other, Instant.now());
        String reversedIn = RetroText.month(providerBusinessMonth());
        invoiceView(viewer, "/api/v1/settlement/invoice-items/summary", lastMonth).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.over_issued[?(@.income_type == 'spv_service')].due_amount_cent", contains(1200)))
                .andExpect(jsonPath("$.data.over_issued[?(@.income_type == 'spv_service')].open_amount_cent", contains(2400)))
                .andExpect(jsonPath("$.data.over_issued[?(@.income_type == 'spv_service')].over_issued_cent", contains(1200)))
                .andExpect(jsonPath("$.data.over_issued[?(@.income_type == 'spv_service')].retro_note",
                        contains(reversedIn + "补偿冲正 12.00 元，对应 " + RetroText.month(lastMonth))))
                .andExpect(jsonPath("$.data.over_issued[?(@.income_type == 'spv_service')].red_reversal_required", contains(true)));

        jdbcTemplate.update("UPDATE settlement_invoice_items SET status = 'reversed' WHERE project_id = ?", projectId);
        assertThat(generateLedgerInvoices()).isEqualTo(1);
        invoiceView(viewer, "/api/v1/settlement/invoice-items", lastMonth).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items[?(@.status == 'pending')].amount_cent", contains(1200)));
    }

    // ---------- 夹具（同 ParkWideFaultCompensationJdbcIntegrationTests） ----------

    /** 该次核销形成的补偿应付编号。 */
    private String payableOf(String verificationId) {
        return jdbcTemplate.queryForObject("SELECT payable_item_id FROM amusement_compensation_fulfillments WHERE verification_id = ?",
                String.class, verificationId);
    }

    /** 承担方财务经登记收付款接口（蛇形键，统一回写点 settleArApItem）付补偿应付；出款前置已通过的付款确认（夹具，第十八批裁决 55）。 */
    private void payCompensation(String payableId, long cent, String tag) throws Exception {
        PaymentConfirmationFixture.approvedArAp(jdbcTemplate, payableId);
        mockMvc.perform(post("/api/v1/finance/ar-ap-items/" + payableId + "/payments").with(finance).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"idempotency_key\":\"dn617-pay-" + tag + "-" + suffix + "\",\"amount_cent\":" + cent
                                + ",\"payment_method\":\"bank_transfer\",\"bank_flow_ref\":\"BANK-DN617-" + tag + "-" + suffix + "\"}"))
                .andExpect(status().isOk());
    }

    /** 给补偿提供方配收款主体（开票主体取商户收款主体）；返回该主体。 */
    private String invoiceableProvider() {
        String entity = "be_cd402_" + suffix;
        jdbcTemplate.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", entity, "补偿提供方经营公司" + suffix);
        jdbcTemplate.update("UPDATE merchants SET settlement_entity_id = ? WHERE id = ?", entity, providerMerchantId);
        return entity;
    }

    /** 本项目的补偿应付改记上月（开票清单只出已结束月份）；返回上月。 */
    private YearMonth moveCompensationPayableToLastMonth() {
        YearMonth lastMonth = YearMonth.now(com.complex.platform.common.LocalZone.ID).minusMonths(1);
        jdbcTemplate.update("UPDATE ar_ap_items SET accounting_period = ? WHERE source_type = 'compensation_fulfillment' AND project_id = ?",
                lastMonth.toString(), projectId);
        return lastMonth;
    }

    /** 同定时作业入口（LedgerInvoiceService.groupsToInvoice 后逐组 generate），只生成本用例综合体的组。 */
    private int generateLedgerInvoices() {
        int created = 0;
        for (var g : ledgerInvoices.groupsToInvoice()) {
            if (projectId.equals(g.projectId())) {
                created += ledgerInvoices.generate(g, "tester");
            }
        }
        return created;
    }

    private ResultActions invoiceView(RequestPostProcessor viewer, String path, YearMonth month) throws Exception {
        return mockMvc.perform(get(path).param("projectId", projectId).param("periodStart", month.atDay(1).toString()).param("size", "200")
                .with(viewer));
    }

    /** 提供方此刻所属营业日的月（262-R1：补偿应付与追收按提供方营业日定月）。 */
    private YearMonth providerBusinessMonth() {
        return YearMonth.from(businessDayResolver.merchantBusinessDate(projectId, providerMerchantId, Instant.now()));
    }

    private AmusementParkWideFaultRecord activateFault() {
        actAs(headUser);
        AmusementParkWideFaultRecord fault = faultService.initiate(new ParkWideFaultInitiateRequest(
                "cg08b-f-" + suffix + "-" + System.nanoTime(), projectId, HEAD, "供电故障，游乐园整体关闭"));
        actAs(engineeringUser);
        return faultService.confirmActivation(fault.id(), new ParkWideFaultConfirmRequest(
                "cg08b-f-ok-" + suffix + "-" + System.nanoTime(), ENG, "工程岗确认"));
    }

    private String template(String type, long valueCent) {
        Instant now = Instant.now();
        String id = "tpl_cg08b_" + type + "_" + suffix;
        ticketingRepository.saveEntitlementTemplate(new EntitlementTemplateRecord(id, "权益-" + type, type, 1, valueCent, "active",
                null, null, null, null, now, now, "virtual", null, "per_use", null));
        ticketingRepository.saveTicketTypeEntitlement(new TicketTypeEntitlementRecord("bind_" + id, ticketTypeId, id, 1, 1,
                valueCent, "default", 1, valueCent, now, now));
        return id;
    }

    private String entitlement(String key, String templateId, String type, int total, int used, Instant from, Instant to,
            String parentTicketId, int slot) {
        Instant now = Instant.now();
        String id = "ent_cg08b_" + key + "_" + suffix;
        ticketingRepository.saveIssuedEntitlement(new IssuedEntitlementRecord(id, "CODE-" + key + "-" + suffix, ticketTypeId, orderId,
                templateId, type, "mch_cg08b_" + suffix, null, null, total, used, 5500L, "active", from, to, now, now, 1, 0L,
                "virtual", null, "per_use", null, parentTicketId, slot, null, null));
        return id;
    }

    /** 负责人发起、工程岗确认全园故障补偿；返回已入场人份的完整补发补偿记录，随后以平台管理员在提供方设备上核销。 */
    private String issueFullReissue() {
        AmusementParkWideFaultRecord fault = activateFault();
        actAs(headUser);
        AmusementFaultCompensationBatchRecord batch = compensationService.initiateBatch(fault.id(),
                new CompensationBatchInitiateRequest("fs012-init-" + suffix, HEAD, "供电故障，游乐园整体关闭", BEARER));
        actAs(engineeringUser);
        compensationService.confirmBatch(batch.id(), new CompensationBatchConfirmRequest("fs012-ok-" + suffix, ENG, "确认"));
        TestSecurityActors.asPlatformAdmin();
        deviceCode = "device_cg08b_" + suffix;
        Timestamp ts = Timestamp.from(Instant.now());
        // 设备绑提供方商户：赠饮须在提供它的商户核销（S5 K16）。
        jdbcTemplate.update("INSERT INTO terminal_devices (id, device_id, device_code, terminal_type, binding_scope, status,"
                + " merchant_id, created_at, updated_at) VALUES (?, ?, ?, 'kiosk', 'venue', 'bound', ?, ?, ?)",
                deviceCode, "dev-" + deviceCode, "DC-" + deviceCode, providerMerchantId, ts, ts);
        return jdbcTemplate.queryForObject("SELECT id FROM amusement_fault_compensation_items WHERE batch_id = ? AND kind = 'full_reissue'",
                String.class, batch.id());
    }

    private String compensationEntitlement(String itemId, String type) {
        return jdbcTemplate.queryForObject("SELECT id FROM issued_entitlements WHERE compensation_item_id = ? AND entitlement_type = ?",
                String.class, itemId, type);
    }

    /** 补发的这家酒吧入场已核——直接落一条核销成功记录（不经核销服务，不产生补偿履约）。 */
    private void markEntryVerified(String entitlementId) {
        jdbcTemplate.update("INSERT INTO ticket_verifications (id, verification_no, entitlement_id, entitlement_code, credential_type,"
                + " credential_payload, device_id, point_id, status, source_type, created_at, merchant_id, verified_people)"
                + " SELECT 'ver_' || id, 'V-' || id, id, entitlement_code, 'qr', entitlement_code, ?, ?, 'success',"
                + " 'android_terminal_online', now(), merchant_id, 1 FROM issued_entitlements WHERE id = ?",
                deviceCode, "point_cg08b_" + suffix, entitlementId);
    }

    private VerificationResponse verify(String key, String entitlementId) {
        String code = jdbcTemplate.queryForObject("SELECT entitlement_code FROM issued_entitlements WHERE id = ?", String.class, entitlementId);
        return ticketingService.createVerification(new VerificationRequest(key, "qr",
                TicketCodeFixture.dynamic(jdbcTemplate, code, TicketCodeFixture.PROD_SECRET), deviceCode, "point_cg08b_" + suffix, Map.of()));
    }

    /** 内部结算价目录生效条目（item_code 稳定，行 id＝价格版本）。 */
    private String catalog(String key, long priceCent) {
        String code = "sku_cg08b_" + key + "_" + suffix;
        jdbcTemplate.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status,"
                + " is_draft, updated_by, created_at, updated_at) VALUES (?, ?, ?, 'beverage', '补偿测试条目', ?, 'active', FALSE,"
                + " 'seed_fs012', now(), now())", code + "_v1", code, providerMerchantId, priceCent);
        return code;
    }

    private String user(String key, List<String> permissions) {
        String userId = "usr_cg08b_" + key + "_" + suffix;
        String roleId = "role_cg08b_" + key + "_" + suffix;
        jdbcTemplate.update("INSERT INTO access_users (id, username, account_type, organization_id, merchant_id, status, created_at)"
                + " VALUES (?, ?, 'platform_admin', 'org_1', NULL, 'active', now())", userId, "u_" + userId);
        jdbcTemplate.update("INSERT INTO roles (id, role_name, created_at) VALUES (?, ?, now())", roleId,
                "全园故障补偿测试角色" + System.nanoTime());
        for (String code : permissions) {
            jdbcTemplate.update("INSERT INTO role_permissions (role_id, permission_code) VALUES (?, ?)", roleId, code);
        }
        jdbcTemplate.update("INSERT INTO user_roles (user_id, role_id) VALUES (?, ?)", userId, roleId);
        return userId;
    }

    private void actAs(String userId) {
        AccessActor actor = new AccessActor(userId, "u_" + userId, "platform_admin", "org_1", null, "active");
        SecurityContextHolder.getContext().setAuthentication(new UsernamePasswordAuthenticationToken(actor, "token", List.of()));
    }
}
