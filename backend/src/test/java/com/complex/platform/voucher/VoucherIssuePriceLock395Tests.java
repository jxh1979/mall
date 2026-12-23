package com.complex.platform.voucher;

// 文件版本：V0.04

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import com.complex.platform.customer.CustomerRedemptionCatalogItemRecord;
import com.complex.platform.settlement.InternalPriceScheduledActivationService;
import com.complex.platform.settlement.SettlementConfigWriteRequests.InternalPriceItemRequest;
import com.complex.platform.settlement.SettlementConfigWriteService;
import com.complex.platform.support.StaffRequestFixture;
import com.complex.platform.support.TestSecurityActors;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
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
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DH 段第 395 条 E1P-R2（改-3、追-153、追-169～171、追-175）：积分兑换券发券时锁内部结算价、价目行与发券营业日，核销按锁定价结；
 * 营销赠发不锁、按核销时的价；重放不重锁；酒吧结账抵扣同样按锁定价；核销记录写营业日与出钱公司。改价走真实路径（最高权限提交 → 到日转正）。
 * 第 527、531 条：积分券的出钱公司也在发券时锁定，营销赠券由券定义的出资公司出；出钱公司就是商户自己的经营公司时不挂应付。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class VoucherIssuePriceLock395Tests {

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private VoucherService vouchers;
    @Autowired private com.complex.platform.finance.MerchantFeePostings dailyPostings;
    @Autowired private VoucherSettlementPrice prices;
    @Autowired private BusinessDayResolver businessDays;
    @Autowired private SettlementConfigWriteService writeService;
    @Autowired private InternalPriceScheduledActivationService activation;

    private final String s = UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    private final String project = "vpl_prj_" + s;
    private final String catering = "vpl_cat_" + s;
    private final String bar = "vpl_bar_" + s;
    private final String sponsor = "be_vpl_sponsor_" + s;
    private RequestPostProcessor cashier;
    private RequestPostProcessor admin;

    @BeforeEach
    void seed() {
        com.complex.platform.support.InternalPayDayFixtures.seed(jdbc);
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','锁价综合体','active',now(),now())", project);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at) VALUES(?,'锁价餐厅','catering',?,'active',now(),now())",
                catering, project);
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,project_id,status,created_at,updated_at) VALUES(?,'锁价酒吧','bar',?,'active',now(),now())",
                bar, project);
        jdbc.update("INSERT INTO business_entities(id,entity_name,entity_role,status,created_at,updated_at) VALUES(?,?,'management_company','active',now(),now())",
                sponsor, "锁价出资公司" + s);
        StaffRequestFixture staffs = new StaffRequestFixture(jdbc);
        cashier = staffs.staff("usr_vpl_cashier_" + s, "staff", project, catering, "customer.voucher.redeem");
        admin = staffs.staff("usr_vpl_admin_" + s, "platform_admin", project, null, "customer.voucher.manage");
    }

    @AfterEach
    void clear() {
        TestSecurityActors.clear();
    }

    /** ① 积分券锁 8000、营销券不锁；价目改 9000 后积分券核销与应付都是 8000、营销券 9000。 */
    @Test
    void pointsVoucherSettlesAtLockedPrice() throws Exception {
        String sku = catalog(catering, "vpl_sku_" + s, 8000);
        String item = "vpl_item_" + s;
        String location = "vpl_loc_" + s;
        jdbc.update("INSERT INTO inventory_items (id, item_name, item_type, unit, status, merchant_id, created_at, updated_at)"
                + " VALUES (?, '招牌套餐', 'gift', '份', 'active', ?, now(), now())", item, catering);
        jdbc.update("INSERT INTO inventory_stock_balances (id, item_id, location_id, quantity, reserved_quantity, available_quantity, updated_at, merchant_id)"
                + " VALUES (?, ?, ?, 5, 0, 5, now(), ?)", "vpl_bal_" + s, item, location, catering);
        String definition = "vdef_vpl_" + s;
        jdbc.update("INSERT INTO voucher_definitions (id, name, voucher_kind, redeem_method, settlement_mode, merchant_id, inventory_item_id,"
                + " stock_location_id, stock_quantity, internal_price_cent, catalog_item_code, valid_days, status, transferable)"
                + " VALUES (?, '餐厅套餐券', 'in_store_goods', 'in_store_staff', 'internal_price', ?, ?, ?, 1, 8000, ?, 30, 'active', TRUE)",
                definition, catering, item, location, sku);
        Instant issuedAt = Instant.now();
        String points = pointsVoucher(definition, "red_vpl_" + s, issuedAt);
        String grant = grantVoucher(definition);
        assertThat(lock(points)).containsExactly(8000L, "ipc_" + sku, businessDays.merchantBusinessDate(null, catering, issuedAt).toString());
        assertThat(lock(grant)).as("营销赠发不锁").containsOnlyNulls();

        reprice(sku, catering, 9000);
        assertThat(jdbc.queryForObject("SELECT internal_price_cent FROM voucher_definitions WHERE id = ?", Long.class, definition))
                .as("券定义快照已是新价").isEqualTo(9000L);

        redeem(points, traceCode(item, "a"));
        redeem(grant, traceCode(item, "b"));
        assertThat(settled(points)).as("积分券按锁定价").containsExactly(8000L, 8000L);
        assertThat(settled(grant)).as("营销券按核销时的价").containsExactly(9000L, 9000L);
        dailyPostings.issueDue(LocalDate.now(LocalZone.ID).plusMonths(1).withDayOfMonth(1).atTime(8, 0).atZone(LocalZone.ID).toInstant());
        assertThat(jdbc.queryForObject("""
                SELECT count(*) FROM voucher_redemption_records v JOIN ar_ap_items a ON a.id=v.ar_ap_item_id
                  JOIN internal_payable_schedules s ON s.ar_ap_item_id=a.id
                 WHERE v.voucher_instance_id IN (?,?) AND s.route='partner_voucher'
                   AND s.counterparty_id=? AND s.project_id=? AND a.due_date=s.scheduled_due_date AND a.due_date>=s.objection_deadline
                """, Integer.class, points, grant, catering, project)).isEqualTo(2);
    }

    /** ② 改价后用同一兑换编号重放发券：仍是 8000 与原发券日（锁写在「已存在直接返回」之后）。 */
    @Test
    void replayKeepsLockedPrice() {
        String sku = catalog(catering, "vpl_skr_" + s, 8000);
        String definition = discountDefinition("vdef_vplr_" + s, catering, 8000, sku);
        Instant issuedAt = Instant.now();
        String instance = pointsVoucher(definition, "red_vplr_" + s, issuedAt);
        reprice(sku, catering, 9000);
        String again = pointsVoucher(definition, "red_vplr_" + s, issuedAt.plus(Duration.ofDays(3)));
        assertThat(again).isEqualTo(instance);
        assertThat(lock(instance)).containsExactly(8000L, "ipc_" + sku, businessDays.merchantBusinessDate(null, catering, issuedAt).toString());
    }

    /** ③ 发券日按结算商户营业日：当地次日 02:00 归前一营业日，10:30 归当日（追-153）。 */
    @Test
    void issueDateFollowsSettlementMerchantBusinessDay() {
        String sku = catalog(bar, "vpl_skb_" + s, 3000);
        String definition = discountDefinition("vdef_vplb_" + s, bar, 3000, sku);
        String early = pointsVoucher(definition, "red_vplb1_" + s, Instant.now());
        String late = pointsVoucher(definition, "red_vplb2_" + s, Instant.now());
        LocalDate day = LocalDate.of(2031, 5, 10);
        prices.lock(early, bar, LocalDateTime.of(day.plusDays(1), java.time.LocalTime.of(2, 0)).atZone(LocalZone.ID).toInstant());
        prices.lock(late, bar, LocalDateTime.of(day, java.time.LocalTime.of(10, 30)).atZone(LocalZone.ID).toInstant());
        assertThat(lock(early).get(2)).isEqualTo(day.toString());
        assertThat(lock(late).get(2)).isEqualTo(day.toString());
    }

    /** ④ 按内部结算价结的商户折扣券同样锁；改价后酒吧结账抵扣仍按锁定价挂应付；不结算的积分券不锁、不挂应付（追-169）。 */
    @Test
    void discountVoucherIsLockedToo() {
        String sku = catalog(bar, "vpl_skd_" + s, 4000);
        String definition = discountDefinition("vdef_vpld_" + s, bar, 4000, sku);
        String instance = pointsVoucher(definition, "red_vpld_" + s, Instant.now());
        assertThat(lock(instance).getFirst()).isEqualTo(4000L);
        reprice(sku, bar, 4500);
        TestSecurityActors.asPlatformAdmin();
        vouchers.redeemForBill(null, instance, bar, "bar_bill", "bill_vpld_" + s, 10_000);
        assertThat(settled(instance)).containsExactly(4000L, 4000L);

        String none = "vdef_vpln_" + s;
        jdbc.update("INSERT INTO voucher_definitions (id, name, voucher_kind, redeem_method, settlement_mode, merchant_id, face_value_cent, valid_days, status)"
                + " VALUES (?, '不结算折扣券', 'merchant_discount', 'in_store_staff', 'none', ?, 2000, 30, 'active')", none, bar);
        String free = pointsVoucher(none, "red_vpln_" + s, Instant.now());
        assertThat(lock(free)).containsOnlyNulls();
        vouchers.redeemForBill(null, free, bar, "bar_bill", "bill_vpln_" + s, 10_000);
        assertThat(jdbc.queryForObject("SELECT ar_ap_item_id FROM voucher_redemption_records WHERE voucher_instance_id = ?", String.class, free)).isNull();
    }

    /** ⑤ 核销记录写营业日与出钱公司：积分券＝全国积分参数的收款主体（追-175），营销券＝券定义的出资公司（第 531 条）。 */
    @Test
    void payerAndBusinessDate() throws Exception {
        nationalReceiver("be_center_" + s);
        String sku = catalog(catering, "vpl_skp_" + s, 2500);
        String definition = discountDefinition("vdef_vplp_" + s, catering, 2500, sku);
        String points = pointsVoucher(definition, "red_vplp_" + s, Instant.now());
        String grant = grantVoucher(definition);
        redeem(points, null);
        redeem(grant, null);
        Map<String, Object> p = jdbc.queryForMap("SELECT business_date, payer_entity_id FROM voucher_redemption_records WHERE voucher_instance_id = ?", points);
        assertThat(p.get("payer_entity_id")).isEqualTo("be_center_" + s);
        assertThat(String.valueOf(p.get("business_date"))).isEqualTo(businessDays.merchantBusinessDate(null, catering, Instant.now()).toString());
        Map<String, Object> g = jdbc.queryForMap("SELECT business_date, payer_entity_id FROM voucher_redemption_records WHERE voucher_instance_id = ?", grant);
        assertThat(g.get("payer_entity_id")).isEqualTo(sponsor);
        assertThat(g.get("business_date")).isNotNull();
    }

    /** ⑥ 第 527 条（ENUM:81「发券时……锁定……成本承担版本」）：发券后全国积分参数换了收款公司，旧券核销仍由发券时那家出，之后发的券由新那家出。 */
    @Test
    void payerIsLockedAtIssue() throws Exception {
        String definition = discountDefinition("vdef_vplk_" + s, catering, 2500, catalog(catering, "vpl_skk_" + s, 2500));
        nationalReceiver("be_center_a_" + s);
        String before = pointsVoucher(definition, "red_vplk1_" + s, Instant.now());
        nationalReceiver("be_center_b_" + s);
        String after = pointsVoucher(definition, "red_vplk2_" + s, Instant.now());
        redeem(before, null);
        redeem(after, null);
        assertThat(payer(before)).isEqualTo("be_center_a_" + s);
        assertThat(payer(after)).isEqualTo("be_center_b_" + s);
        assertThat(jdbc.queryForObject("SELECT settlement_payer_config_id FROM voucher_instances WHERE id = ?", String.class, before))
                .as("成本承担版本").isEqualTo("trc_vpl_1_" + s);
    }

    /** ⑦ 第 531 条（JDQ2-02「自己付给自己的两边都不计」）：全国积分结算中心就是餐厅自己的经营公司时，积分券核销不挂应付。 */
    @Test
    void pointsVoucherPaidToOwnMerchantIsNotBooked() throws Exception {
        jdbc.update("UPDATE merchants SET business_entity_id = ? WHERE id = ?", sponsor, catering);
        nationalReceiver(sponsor);
        String instance = pointsVoucher(discountDefinition("vdef_vplo_" + s, catering, 2500, catalog(catering, "vpl_sko_" + s, 2500)),
                "red_vplo_" + s, Instant.now());
        redeem(instance, null);
        assertThat(jdbc.queryForMap("SELECT ar_ap_item_id, settlement_amount_cent, payer_entity_id FROM voucher_redemption_records"
                + " WHERE voucher_instance_id = ?", instance)).containsEntry("ar_ap_item_id", null).containsEntry("settlement_amount_cent", 2500L)
                .containsEntry("payer_entity_id", sponsor);
    }

    private int receivers;

    /** 此刻起生效的全国积分参数，积分发行费收款主体＝entityId。 */
    private void nationalReceiver(String entityId) {
        Instant at = Instant.now().minusMillis(1);
        jdbc.update("INSERT INTO ticket_reward_config_versions(id,kind,version,payload,effective_at,published_at,status,created_by,created_at,approved_at)"
                + " VALUES(?,'national',?,?::jsonb,?,?,'approved','usr_vpl',now(),?)", "trc_vpl_" + (++receivers) + "_" + s,
                "V" + (10000 + (int) (Math.random() * 80000)) + ".01", "{\"receiverEntityId\":\"" + entityId + "\"}", Timestamp.from(at),
                Timestamp.from(at.minusSeconds(5)), Timestamp.from(at.minusSeconds(10)));
    }

    private String payer(String instance) {
        return jdbc.queryForObject("SELECT payer_entity_id FROM voucher_redemption_records WHERE voucher_instance_id = ?", String.class, instance);
    }

    private String catalog(String merchant, String sku, long price) {
        jdbc.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, activated_at)"
                + " VALUES (?, ?, ?, 'meal', ?, ?, 'active', FALSE, now())", "ipc_" + sku, sku, merchant, "锁价条目" + sku, price);
        return sku;
    }

    private String discountDefinition(String id, String merchant, long price, String sku) {
        jdbc.update("INSERT INTO voucher_definitions (id, name, voucher_kind, redeem_method, settlement_mode, merchant_id, face_value_cent,"
                + " internal_price_cent, catalog_item_code, valid_days, status) VALUES (?, '内部价折扣券', 'merchant_discount', 'in_store_staff',"
                + " 'internal_price', ?, 5000, ?, ?, 30, 'active')", id, merchant, price, sku);
        return id;
    }

    private String pointsVoucher(String definition, String redemptionId, Instant at) {
        String catalogItem = "crc_" + definition;
        jdbc.update("INSERT INTO customer_redemption_catalog_items (id, item_name, item_type, points_cost, inventory_item_id, stock_location_id,"
                + " stock_quantity, status, created_at, updated_at, voucher_definition_id) VALUES (?, '积分换券', 'voucher', 100, 'inv', 'loc', 1,"
                + " 'active', now(), now(), ?) ON CONFLICT (id) DO NOTHING", catalogItem, definition);
        CustomerRedemptionCatalogItemRecord record = new CustomerRedemptionCatalogItemRecord(catalogItem, "积分换券", "voucher", 100, "inv", "loc", 1,
                "active", null, null, at, at);
        return vouchers.issueForPointsRedemption(record, "cus_vpl_" + s, redemptionId, 1, at).getFirst().id();
    }

    private String grantVoucher(String definition) throws Exception {
        jdbc.update("UPDATE voucher_definitions SET funding_entity_id = ? WHERE id = ?", sponsor, definition);
        String key = "vpl-grant-" + definition;
        String body = mockMvc.perform(post("/api/v1/vouchers/instances").with(admin).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", key, "definition_id", definition,
                                "customer_id", "cus_vpl_" + s, "quantity", 1))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return json.readTree(body).path("data").path("instances").get(0).path("id").asText();
    }

    private void redeem(String instance, String traceCode) throws Exception {
        Map<String, Object> body = traceCode == null
                ? Map.of("idempotency_key", "vpl-redeem-" + instance, "voucher_instance_id", instance)
                : Map.of("idempotency_key", "vpl-redeem-" + instance, "voucher_instance_id", instance, "trace_codes", List.of(traceCode));
        mockMvc.perform(post("/api/v1/vouchers/redemptions").with(cashier).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(body)))
                .andExpect(status().isOk());
    }

    private String traceCode(String item, String tag) {
        String code = "VPL-TRC-" + tag + "-" + s;
        jdbc.update("INSERT INTO inventory_trace_codes (id, trace_code, item_id, merchant_id, status) VALUES (?, ?, ?, ?, 'registered')",
                "vpl_trc_" + tag + "_" + s, code, item, catering);
        return code;
    }

    /** 最高权限本人提交即批准，到日转正（同步券定义快照）。 */
    private void reprice(String sku, String merchant, long price) {
        TestSecurityActors.asMasterAuthority();
        writeService.saveInternalPriceItem(new InternalPriceItemRequest("vpl-reprice-" + sku, sku, merchant, "meal", "锁价条目" + sku, price, null,
                LocalDate.now(LocalZone.ID).plusDays(1).toString()), "usr_vpl_master", true);
        activation.activateDue(Instant.now().plus(Duration.ofDays(2)));
        TestSecurityActors.clear();
    }

    private List<Object> lock(String instance) {
        Map<String, Object> row = jdbc.queryForMap("SELECT settlement_price_cent, settlement_catalog_entry_id, settlement_issue_date::text AS d"
                + " FROM voucher_instances WHERE id = ?", instance);
        return java.util.Arrays.asList(row.get("settlement_price_cent"), row.get("settlement_catalog_entry_id"), row.get("d"));
    }

    private List<Long> settled(String instance) {
        Map<String, Object> row = jdbc.queryForMap("SELECT r.settlement_amount_cent, a.amount_cent FROM voucher_redemption_records r"
                + " JOIN ar_ap_items a ON a.id = r.ar_ap_item_id WHERE r.voucher_instance_id = ?", instance);
        return List.of(((Number) row.get("settlement_amount_cent")).longValue(), ((Number) row.get("amount_cent")).longValue());
    }
}
