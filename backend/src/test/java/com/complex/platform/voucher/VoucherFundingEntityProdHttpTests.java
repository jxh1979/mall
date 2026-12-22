package com.complex.platform.voucher;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.customer.CustomerPointsAccountRecord;
import com.complex.platform.customer.CustomerRepository;
import com.complex.platform.support.AppendOnlyTestBypass;
import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.InternalPayDayFixtures;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Date;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 527、531 条（ENUM:81「发券时扣积分、锁定项目、价格、方案和成本承担版本」；BSM:1757「费用承担方必须锁定到具体法律主体」；BSM:1070；JDQ2-02）：
 * 后台账号真实网页登录选出资公司、建券、赠发、核销、查主体利润，客人在小程序里用积分换券。核销营业日改到 2026 年 6 月 15 日。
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
class VoucherFundingEntityProdHttpTests {

    private static final String OPTIONS = "/api/v1/vouchers/funding-entities";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private CustomerRepository customers;
    private CustomerTicketPaymentFixture f;
    private WebLoginFixture logins;
    private String media;
    private String closed;
    private String restaurantCo;
    private String restaurant;
    private String sku;
    private RequestPostProcessor manager;
    private RequestPostProcessor cashier;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        f = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        logins = new WebLoginFixture(mockMvc, jdbc);
        InternalPayDayFixtures.seed(jdbc);
        media = entity("med", "星河传媒公司", "active");
        closed = entity("cls", "已停用赞助公司", "inactive");
        restaurantCo = entity("rst", "餐厅经营公司", "active");
        restaurant = "m_vfe_" + f.suffix;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, business_entity_id, status, created_at, updated_at)"
                + " VALUES (?, '出资测试餐厅', 'catering', ?, ?, 'active', now(), now())", restaurant, f.projectId, restaurantCo);
        sku = "vfe_sku_" + f.suffix;
        jdbc.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, activated_at)"
                + " VALUES (?, ?, ?, 'meal', '双人套餐', 2500, 'active', FALSE, now())", "ipc_" + sku, sku, restaurant);
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status)"
                + " VALUES (?, ?, DATE '2026-06-01', DATE '2026-06-30', 'confirmed')", "sb_vfe_" + f.suffix, f.projectId);
        // 平台侧账号只有券管理一个权限点。
        manager = logins.staff("usr_vfe_mgr_" + f.suffix, "platform_admin", "platform-company", null, "customer.voucher.manage");
        cashier = logins.staff("usr_vfe_csh_" + f.suffix, "staff", f.projectId, restaurant, "customer.voucher.redeem");
    }

    /** 选传媒公司出钱 → 赠发 → 核销：餐厅挂应付 25 元，成本记传媒公司「营销赠券内部结算」，不记进积分兑换券那一项。 */
    @Test
    void grantedVoucherIsPaidByFundingEntity() throws Exception {
        String definition = CustomerTicketPaymentFixture.read(create(manager, media).andExpect(status().isOk()), "$.data.id");
        String voucher = grant(definition);
        redeem(voucher);
        assertThat(jdbc.queryForMap("SELECT payer_entity_id, settlement_amount_cent, ar_ap_item_id IS NOT NULL AS booked"
                + " FROM voucher_redemption_records WHERE voucher_instance_id = ?", voucher))
                .containsEntry("payer_entity_id", media).containsEntry("settlement_amount_cent", 2500L).containsEntry("booked", true);
        assertThat(costs(media)).containsEntry("gift_voucher_settlement", 2500L).doesNotContainKey("points_voucher_settlement");
        assertThat(jdbc.queryForObject("SELECT funding_entity_id FROM voucher_definitions WHERE id = ?", String.class, definition)).isEqualTo(media);
    }

    /** 出钱的就是餐厅自己的经营公司：核销照留价与出钱公司，不挂应付，也不计成本（JDQ2-02）。 */
    @Test
    void selfFundedVoucherIsNotBooked() throws Exception {
        String voucher = grant(CustomerTicketPaymentFixture.read(create(manager, restaurantCo).andExpect(status().isOk()), "$.data.id"));
        redeem(voucher);
        Map<String, Object> row = jdbc.queryForMap("SELECT id, payer_entity_id, settlement_amount_cent, ar_ap_item_id FROM voucher_redemption_records"
                + " WHERE voucher_instance_id = ?", voucher);
        assertThat(row).containsEntry("payer_entity_id", restaurantCo).containsEntry("settlement_amount_cent", 2500L).containsEntry("ar_ap_item_id", null);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM ar_ap_items WHERE source_id = ?", Integer.class, row.get("id"))).isZero();
        assertThat(costs(restaurantCo)).doesNotContainKeys("gift_voucher_settlement", "points_voucher_settlement");
    }

    /** 没选出钱公司的内部结算价券不让赠发、库里没有新券；选了停用的公司不让建。 */
    @Test
    void grantNeedsFundingEntity() throws Exception {
        String definition = CustomerTicketPaymentFixture.read(create(manager, null).andExpect(status().isOk()), "$.data.id");
        grantRaw(definition).andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("VOUCHER_FUNDING_ENTITY_REQUIRED"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM voucher_instances WHERE definition_id = ?", Integer.class, definition)).isZero();
        create(manager, closed).andExpect(status().isBadRequest()).andExpect(jsonPath("$.detail_code").value("VOUCHER_FUNDING_ENTITY_INVALID"));
    }

    /** 可选公司：平台侧为全部在用公司；商户账号只有自己那家、填别家 403 不建券；没有券管理权的 403。 */
    @Test
    void merchantAccountCanOnlyFundFromOwnCompany() throws Exception {
        assertThat(options(manager)).contains(media + "|星河传媒公司" + f.suffix, restaurantCo + "|餐厅经营公司" + f.suffix)
                .noneMatch(o -> o.startsWith(closed));
        RequestPostProcessor owner = logins.staff("usr_vfe_own_" + f.suffix, "staff", f.projectId, restaurant, "customer.voucher.manage");
        assertThat(options(owner)).containsExactly(restaurantCo + "|餐厅经营公司" + f.suffix);
        create(owner, media).andExpect(status().isForbidden()).andExpect(jsonPath("$.detail_code").value("VOUCHER_FUNDING_ENTITY_FORBIDDEN"));
        assertThat(jdbc.queryForObject("SELECT count(*) FROM voucher_definitions WHERE merchant_id = ?", Integer.class, restaurant)).isZero();
        create(owner, restaurantCo).andExpect(status().isOk());
        mockMvc.perform(get(OPTIONS).with(cashier)).andExpect(status().isForbidden());
    }

    /**
     * 第 527 条：客人用积分换两张券后，全国积分参数换了收款公司、目录改了积分价与件数——旧券核销仍由换券时那家出钱，兑换记录的件数与积分不变；新换的券由新那家出。
     */
    @Test
    void pointsVoucherKeepsPayerAndPlanOfIssue() throws Exception {
        String first = entity("ca", "积分结算中心甲", "active");
        String second = entity("cb", "积分结算中心乙", "active");
        String definition = CustomerTicketPaymentFixture.read(create(manager, null).andExpect(status().isOk()), "$.data.id");
        String catalog = "crc_vfe_" + f.suffix;
        jdbc.update("INSERT INTO customer_redemption_catalog_items (id, item_name, item_type, points_cost, inventory_item_id, stock_location_id,"
                + " stock_quantity, status, created_at, updated_at, voucher_definition_id) VALUES (?, '双人套餐券', 'voucher', 100, 'inv', 'loc', 1,"
                + " 'active', now(), now(), ?)", catalog, definition);
        Instant now = Instant.now();
        customers.savePoints(new CustomerPointsAccountRecord("points_" + f.customerId, f.customerId, 1000L, "base", Map.of(), 0L, "active", now, 0L,
                null, null, 0, now, now));

        nationalReceiver(first);
        List<String> old = redeemPoints(catalog, 2);
        nationalReceiver(second);
        jdbc.update("UPDATE customer_redemption_catalog_items SET points_cost = 300, stock_quantity = 5 WHERE id = ?", catalog);
        List<String> fresh = redeemPoints(catalog, 1);
        for (String voucher : List.of(old.get(0), old.get(1), fresh.get(0))) {
            redeem(voucher);
        }

        assertThat(payer(old.get(0))).isEqualTo(first);
        assertThat(payer(old.get(1))).isEqualTo(first);
        assertThat(payer(fresh.get(0))).isEqualTo(second);
        assertThat(costs(first)).containsEntry("points_voucher_settlement", 5000L);
        assertThat(jdbc.queryForObject("SELECT DISTINCT r.quantity || '|' || r.points_cost || '|' || r.total_points FROM voucher_instances i"
                + " JOIN customer_points_redemptions r ON r.id = i.source_ref WHERE i.id IN (?, ?)", String.class, old.get(0), old.get(1)))
                .as("旧券回指的兑换方案").isEqualTo("2|100|200");
    }

    // ---------- 夹具与请求 ----------

    private String entity(String tag, String name, String status) {
        String id = "be_vfe_" + tag + "_" + f.suffix;
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', ?, now(), now())", id, name + f.suffix, status);
        return id;
    }

    /** 此刻起生效的全国积分参数，积分发行费收款主体＝entityId。 */
    private void nationalReceiver(String entityId) {
        Instant at = Instant.now().minusMillis(1);
        jdbc.update("INSERT INTO ticket_reward_config_versions(id,kind,version,payload,effective_at,published_at,status,created_by,created_at,approved_at)"
                + " VALUES(?,'national',?,?::jsonb,?,?,'approved','usr_vfe',now(),?)", "trc_vfe_" + (++seq) + "_" + f.suffix,
                "V" + (10000 + (int) (Math.random() * 80000)) + ".01", "{\"receiverEntityId\":\"" + entityId + "\"}",
                Timestamp.from(at), Timestamp.from(at.minusSeconds(5)), Timestamp.from(at.minusSeconds(10)));
    }

    private ResultActions create(RequestPostProcessor who, String fundingEntityId) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>(Map.of("idempotency_key", key(), "name", "双人套餐抵扣券", "voucher_kind", "merchant_discount",
                "redeem_method", "in_store_staff", "settlement_mode", "internal_price", "merchant_id", restaurant, "face_value_cent", 5000,
                "catalog_item_code", sku, "valid_days", 30));
        body.put("funding_entity_id", fundingEntityId);
        return staffPost(who, "/api/v1/vouchers/definitions", body);
    }

    private ResultActions grantRaw(String definition) throws Exception {
        return staffPost(manager, "/api/v1/vouchers/instances", Map.of("idempotency_key", key(), "definition_id", definition,
                "customer_id", f.customerId, "quantity", 1));
    }

    private String grant(String definition) throws Exception {
        return CustomerTicketPaymentFixture.read(grantRaw(definition).andExpect(status().isOk()), "$.data.instances[0].id");
    }

    /** 餐厅收银核销，核销营业日改到 6 月 15 日。 */
    private void redeem(String voucher) throws Exception {
        staffPost(cashier, "/api/v1/vouchers/redemptions", Map.of("idempotency_key", key(), "voucher_instance_id", voucher)).andExpect(status().isOk());
        AppendOnlyTestBypass.updateOnTable(jdbc, "voucher_redemption_records", "trg_append_only_ud",
                "UPDATE voucher_redemption_records SET business_date = ? WHERE voucher_instance_id = ?", Date.valueOf(LocalDate.of(2026, 6, 15)), voucher);
    }

    /** 客人在小程序里用积分换券，返回本次换到的券。 */
    private List<String> redeemPoints(String catalog, int quantity) throws Exception {
        String redemption = CustomerTicketPaymentFixture.read(f.customerPost("/api/v1/customer/points/redemptions",
                Map.of("idempotency_key", key(), "catalog_item_id", catalog, "quantity", quantity)).andExpect(status().isOk()), "$.data.id");
        return jdbc.queryForList("SELECT id FROM voucher_instances WHERE source_ref = ?", String.class, redemption);
    }

    private String payer(String voucher) {
        return jdbc.queryForObject("SELECT payer_entity_id FROM voucher_redemption_records WHERE voucher_instance_id = ?", String.class, voucher);
    }

    private List<String> options(RequestPostProcessor who) throws Exception {
        List<String> out = new ArrayList<>();
        data(mockMvc.perform(get(OPTIONS).with(who)).andExpect(status().isOk())).forEach(n -> out.add(n.path("id").asText() + "|" + n.path("name").asText()));
        return out;
    }

    /** 财务查「主体收入成本利润」2026 年 6 月的成本分项。 */
    private Map<String, Long> costs(String entity) throws Exception {
        RequestPostProcessor finance = logins.staff("usr_vfe_fin_" + f.suffix, "staff", f.projectId, null, "finance.entity_tax.view");
        Map<String, Long> out = new LinkedHashMap<>();
        data(mockMvc.perform(get("/api/v1/finance/entity-taxes/profits").param("business_entity_id", entity).param("start_month", "2026-06")
                .param("end_month", "2026-06").with(finance)).andExpect(status().isOk())).path("cost_items")
                .forEach(n -> out.put(n.path("cost_type").asText(), n.path("amount_cent").asLong()));
        return out;
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    private ResultActions staffPost(RequestPostProcessor who, String path, Map<String, Object> body) throws Exception {
        return mockMvc.perform(post(path).with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private String key() {
        return "vfe-" + (++seq) + "-" + f.suffix;
    }
}
