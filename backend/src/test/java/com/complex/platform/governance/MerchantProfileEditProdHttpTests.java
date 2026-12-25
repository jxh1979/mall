package com.complex.platform.governance;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;

import com.complex.platform.settlement.SettlementSettledConsumer;
import com.complex.platform.support.WebLoginFixture;
import com.complex.platform.ticketing.SettlementSettledEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.util.AopTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 1117 条 1117-R1、1117-R2（ENUM:195「选“其他”的商户，必须在商户档案里指定一家主管公司并说明理由，未指定的不得开通任何结算与分账」；PGM:659 各经营项目员工
 * 「可以修改、存档、删除这份商户主档案」；PGM:498「所有调整一律只对生效时间之后的业务有效，不追溯改变历史合同、订单、票据和结算快照」；规矩 39）：改商户档案——
 * 店名、联系人随时能改；业态在记过账以后先不能改（各月口径现取当前业态）；主管公司能补填，记过账后换另一家只有最高权限本人能改。
 *
 * <p>prod 档：平台员工与最高权限走真实网页登录（WebLoginFixture），建档与改档案经真实接口与真实授权链；核销流水由真实结算消费者写（直调本体，留在测试事务里
 * 看得到夹具）；其余记账事实为夹具直插。预期被拒的请求放进保存点；夹具随测试事务回滚。</p>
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
class MerchantProfileEditProdHttpTests {

    private static final String PLATFORM = "be_ent_platform";
    private static final String PHONE = "13800000000";
    private static final String LOCKED = "MERCHANT_FORMAT_CHANGE_LOCKED";
    private static final String COMPANY_REVIEW = "MERCHANT_SUPERVISING_COMPANY_CHANGE_REQUIRES_REVIEW";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private ObjectMapper json;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformRepository merchants;
    @Autowired private SettlementSettledConsumer settled;
    @Autowired private PlatformTransactionManager transactions;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_mpe_" + s;
    private final String city = "be_mpe_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor ops;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "改档案综合体" + s);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at) VALUES (?, ?, 'project_company', 'active', now(), now())",
                city, "改档案城市项目公司" + s);
        for (String entity : List.of(city, PLATFORM)) {
            jdbc.update("INSERT INTO business_entity_projects (business_entity_id, project_id) VALUES (?, ?)", entity, project);
        }
        web = new WebLoginFixture(mockMvc, jdbc);
        ops = web.staff("usr_mpe_" + s, "staff", project, null, "merchant.profile.manage", "merchant.profile.view");
    }

    /** 1117-R1：项目员工改店名、联系人，重新读到新值；电话回传掩码，库里仍是原号。现码已对，守护。 */
    @Test
    void nameAndContactAreEditableAndMaskedPhoneIsKept() throws Exception {
        String store = create("retail", null);

        assertThat(ok(edit(ops, store, Map.of("merchant_name", "改名后的店" + s, "contact_name", "新联系人", "contact_phone", "138****0000",
                "secondary_contact_name", "第二联系人"))).path("contact_phone").asText()).isEqualTo("138****0000");

        JsonNode row = row(store);
        assertThat(row.path("merchant_name").asText()).isEqualTo("改名后的店" + s);
        assertThat(row.path("contact_name").asText()).isEqualTo("新联系人");
        assertThat(row.path("secondary_contact_name").asText()).isEqualTo("第二联系人");
        assertThat(merchants.findMerchantById(store).orElseThrow().contactPhone()).isEqualTo(PHONE);
    }

    /**
     * 1117-R2 ①②③：没记过账的零售店改餐饮 200；核销过一张指定店套餐后再改业态，员工与最高权限都 409，库里不变、留失败审计；改店名联系人照样 200。
     * 改前核销后改业态 200：断言红。
     */
    @Test
    void formatIsLockedOnceTheStoreHasBookings() throws Exception {
        String store = create("retail", null);
        ok(edit(ops, store, Map.of("merchant_type", "catering")));
        assertThat(type(store)).isEqualTo("catering");
        verify(store);

        rejected(edit(ops, store, Map.of("merchant_type", "retail")), LOCKED);
        String key = lastKey();
        rejected(edit(web.master(), store, Map.of("merchant_type", "retail")), LOCKED);
        assertThat(type(store)).isEqualTo("catering");
        assertThat(jdbc.queryForList("SELECT metadata->>'error_code' FROM audit_events WHERE event_name = 'merchant.update_failed'"
                + " AND event_result = 'failure' AND idempotency_key = ?", String.class, key)).containsExactly(LOCKED);

        ok(edit(ops, store, Map.of("merchant_type", "catering", "merchant_name", "照常改名" + s, "contact_name", "照常改联系人")));
        assertThat(row(store).path("merchant_name").asText()).isEqualTo("照常改名" + s);
    }

    /**
     * 1117-R2 ④⑤：招商签约留下的「其他」店没填主管公司、已有核销，员工补填甲公司 200；之后换乙公司，员工 409、只改理由 200、最高权限 200；补填后的那笔核销归属仍是甲。
     * 改前员工换乙公司 200：断言红。
     */
    @Test
    void supervisingCompanyCanBeFilledInButOnlyMasterSwitchesIt() throws Exception {
        String store = create("other", city);
        jdbc.update("UPDATE merchants SET supervising_company_id = NULL, supervising_company_reason = NULL WHERE id = ?", store);
        verify(store);

        ok(edit(ops, store, supervised(city, "无对应经营域，由城市项目公司主管")));
        assertThat(row(store).path("supervising_company_id").asText()).isEqualTo(city);
        String fact = verify(store);

        rejected(edit(ops, store, supervised(PLATFORM, "换成娱乐平台公司")), COMPANY_REVIEW);
        ok(edit(ops, store, supervised(city, "理由写清楚一点")));
        assertThat(row(store).path("supervising_company_reason").asText()).isEqualTo("理由写清楚一点");
        ok(edit(web.master(), store, supervised(PLATFORM, "换成娱乐平台公司")));
        assertThat(row(store).path("supervising_company_id").asText()).isEqualTo(PLATFORM);
        assertThat(jdbc.queryForObject("SELECT beneficiary_entity_id FROM settlement_transactions WHERE verification_id = ?", String.class, fact))
                .as("以前的核销不改归属").isEqualTo(city);
    }

    /** 1117-R2：没记过账的「其他」店，员工换主管公司、改成别的业态都放行。守护。 */
    @Test
    void untouchedStoreSwitchesFreely() throws Exception {
        String store = create("other", city);
        ok(edit(ops, store, supervised(PLATFORM, "选错了，改娱乐平台公司")));
        ok(edit(ops, store, Map.of("merchant_type", "retail")));
        assertThat(row(store).path("supervising_company_id").isNull()).isTrue();
    }

    /**
     * 1117-R2 ⑥～⑨：只有一笔同步过来的收银订单、名下只有还没卖过的游乐项目、有酒吧账单、有按抽成规则出的租金账单、有直接出的抽成应收、有通票送酒应付的店，
     * 改业态都 409；只有退押金、押金调整应付和作废的抽成账单的店照样能改。改前都 200：断言红。
     */
    @Test
    void everyKindOfBookingLocksTheFormatExceptDepositRefunds() throws Exception {
        Map<String, Consumer<String>> facts = new LinkedHashMap<>();
        facts.put("第三方收银回流订单", this::reflowOrder);
        facts.put("还没卖过的游乐项目", this::amusementProject);
        facts.put("酒吧账单", this::barBill);
        facts.put("按抽成规则出的租金账单", store -> turnoverRentBill(store, false));
        facts.put("直接出的抽成应收", store -> ledger(store, "receivable", "turnover_rent"));
        facts.put("通票送酒应付", store -> ledger(store, "payable", "pass_drink_settlement"));
        for (Map.Entry<String, Consumer<String>> fact : facts.entrySet()) {
            String store = create("retail", null);
            fact.getValue().accept(store);
            assertThat(edit(ops, store, Map.of("merchant_type", "media")).getContentAsString(StandardCharsets.UTF_8)).as(fact.getKey()).contains(LOCKED);
            assertThat(type(store)).as(fact.getKey()).isEqualTo("retail");
        }

        String free = create("retail", null);
        ledger(free, "payable", "deposit_refund");
        ledger(free, "payable", "deposit_adjustment");
        ledger(free, "receivable", "contract_rent");
        turnoverRentBill(free, true);
        ok(edit(ops, free, Map.of("merchant_type", "media")));
        assertThat(type(free)).isEqualTo("media");
    }

    // ---------- 请求 ----------

    /** 后台建商户（租赁）；业态为其他时带主管公司与理由。返回商户号。 */
    private String create(String type, String company) throws Exception {
        Map<String, Object> body = profile(type);
        if (company != null) {
            body.putAll(supervised(company, "无对应经营域"));
        }
        body.put("project_id", project);
        return ok(send(ops, post("/api/v1/platform/merchants"), body)).path("id").asText();
    }

    private Map<String, Object> profile(String type) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", "mpe-" + (++seq) + "-" + s);
        body.put("merchant_name", "改档案商户" + s);
        body.put("merchant_type", type);
        body.put("contact_name", "王");
        body.put("contact_phone", PHONE);
        body.put("cooperation_form", "lease");
        body.put("status", "active");
        return body;
    }

    private static Map<String, Object> supervised(String company, String reason) {
        return Map.of("merchant_type", "other", "supervising_company_id", company, "supervising_company_reason", reason);
    }

    /** 改档案（整份提交，业态缺省照旧）；放在保存点里，被拒即回滚到请求前。 */
    private MockHttpServletResponse edit(RequestPostProcessor who, String store, Map<String, Object> changes) throws Exception {
        Map<String, Object> body = profile(type(store));
        body.putAll(changes);
        TransactionTemplate nested = new TransactionTemplate(transactions);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        return nested.execute(tx -> {
            try {
                MockHttpServletResponse response = send(who, put("/api/v1/platform/merchants/" + store), body);
                if (response.getStatus() != 200) {
                    tx.setRollbackOnly();
                }
                return response;
            } catch (Exception failure) {
                throw new IllegalStateException(failure);
            }
        });
    }

    private String lastKey() {
        return "mpe-" + seq + "-" + s;
    }

    private MockHttpServletResponse send(RequestPostProcessor who, MockHttpServletRequestBuilder request, Map<String, Object> body) throws Exception {
        return mockMvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body))).andReturn().getResponse();
    }

    private JsonNode ok(MockHttpServletResponse response) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(200);
        return json.readTree(text).path("data");
    }

    private void rejected(MockHttpServletResponse response, String code) throws Exception {
        String text = response.getContentAsString(StandardCharsets.UTF_8);
        assertThat(response.getStatus()).as(text).isEqualTo(409);
        assertThat(json.readTree(text).path("detail_code").asText()).isEqualTo(code);
    }

    private JsonNode row(String store) throws Exception {
        for (JsonNode row : ok(mockMvc.perform(get("/api/v1/platform/merchants").with(ops)).andReturn().getResponse()).path("items")) {
            if (store.equals(row.path("id").asText())) {
                return row;
            }
        }
        throw new AssertionError("商户列表里没有这家店");
    }

    private String type(String store) {
        return jdbc.queryForObject("SELECT merchant_type FROM merchants WHERE id = ?", String.class, store);
    }

    // ---------- 记账事实 ----------

    /** 核销一张指定本店的套餐（按内部结算价直付），返回核销号。 */
    private String verify(String store) {
        String tag = (++seq) + "_" + s;
        SettlementSettledConsumer target = AopTestUtils.getUltimateTargetObject(settled);
        target.onSettlementSettled(new SettlementSettledEvent("v_mpe_" + tag, Instant.parse("2026-07-10T06:00:00Z"), "ent_mpe_" + tag, "o_mpe_" + tag,
                "tt_mpe_" + s, "catering_package", store, 1, 1, 1, 10_000L, Instant.parse("2026-08-10T06:00:00Z"), store, 2_000L, null, project,
                "tk_mpe_" + tag));
        return "v_mpe_" + tag;
    }

    private void reflowOrder(String store) {
        jdbc.update("INSERT INTO integration_order_syncs (id, provider_code, business_type, sync_type, external_business_id, status, amount_cent, currency,"
                + " merchant_id, created_at, updated_at) VALUES (?, 'pos_mpe', 'retail', 'order', ?, 'synced', 100, 'CNY', ?, now(), now())",
                "ios_mpe_" + (++seq) + "_" + s, "ext_mpe_" + seq + "_" + s, store);
    }

    private void amusementProject(String store) {
        jdbc.update("INSERT INTO amusement_projects (id, project_name, capacity, open_status, merchant_id, created_at, updated_at)"
                + " VALUES (?, '改档案游乐项目', 10, 'open', ?, now(), now())", "ap_mpe_" + (++seq) + "_" + s, store);
    }

    private void barBill(String store) {
        String id = "bb_mpe_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO spaces (id, project_id, space_name, space_type, status, created_at, updated_at)"
                + " VALUES (?, ?, '改档案铺位', 'shop', 'active', now(), now())", id, project);
        jdbc.update("INSERT INTO bar_tables (id, bar_id, merchant_id, table_code, table_name, table_type, status, created_at, updated_at, space_id)"
                + " VALUES (?, ?, ?, ?, '改档案台位', 'bar_counter', 'available', now(), now(), ?)", id, store, store, id, id);
        jdbc.update("INSERT INTO bar_orders (id, bar_id, merchant_id, table_id, order_source, status, total_amount_cent, currency, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, 'staff', 'created', 100, 'CNY', now(), now())", id, store, store, id);
        jdbc.update("INSERT INTO bar_bills (id, bill_no, order_id, bar_id, merchant_id, table_id, subtotal_amount_cent, payable_amount_cent, currency,"
                + " payment_status, settlement_status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, ?, 100, 100, 'CNY', 'unpaid', 'unsettled', now(), now())", id, id, id, store, store, id);
    }

    private void turnoverRentBill(String store, boolean voided) {
        String id = "crb_mpe_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date, lifecycle_status,"
                + " project_id, rent_terms, created_at, updated_at) VALUES (?, ?, ?, ?, DATE '2026-01-01', DATE '2099-12-31', 'effective', ?, '{}'::jsonb, now(), now())",
                id, store, city, city, project);
        jdbc.update("INSERT INTO turnover_rent_rules (id, contract_id, merchant_id, rule_name, rate_bps, min_amount_cent, effective_from, status, is_draft)"
                + " VALUES (?, ?, ?, '改档案抽成规则', 1000, 0, DATE '2026-01-01', 'active', FALSE)", "trr_" + id, id, store);
        jdbc.update("INSERT INTO contract_rent_bills (id, contract_id, merchant_id, project_id, period, fee_type, amount_cent, turnover_rule_id, voided_at, void_reason)"
                + " VALUES (?, ?, ?, ?, '2026-07', 'rent', 100, ?, CASE WHEN ? THEN now() END, CASE WHEN ? THEN '面积变更重出' END)",
                id, id, store, project, "trr_" + id, voided, voided);
    }

    private void ledger(String store, String direction, String sourceType) {
        String id = "ar_mpe_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO ar_ap_items (id, item_no, direction, counterparty_id, source_type, source_id, amount_cent, paid_amount_cent,"
                + " unpaid_amount_cent, due_date, status, created_at, updated_at, project_id, merchant_id)"
                + " VALUES (?, ?, ?, ?, ?, ?, 100, 0, 100, DATE '2099-01-01', ?, now(), now(), ?, ?)", id, id, direction, store, sourceType, id,
                "receivable".equals(direction) ? "pending_collection" : "pending_payment", project, store);
    }
}
