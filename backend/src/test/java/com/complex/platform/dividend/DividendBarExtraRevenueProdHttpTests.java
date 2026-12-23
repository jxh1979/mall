package com.complex.platform.dividend;

// 文件版本：V0.04

import static com.complex.platform.support.DailyCloseFixture.markRangeFinal;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.support.EntityTaxFixture;
import com.complex.platform.support.WebLoginFixture;
import com.complex.platform.ticketing.IssuedEntitlementRecord;
import com.complex.platform.ticketing.TicketCodeFixture;
import com.complex.platform.ticketing.TicketOrderRecord;
import com.complex.platform.ticketing.TicketingRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.assertj.core.api.SoftAssertions;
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
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 DQ 段第 620 条 620-R1、第 530 条 530-R1（看-13「没收的酒吧定金是酒吧收入，应该做分红净利润」；追-179「原单该进，登记另改；差额跟原单」；
 * BSM:1062「因爽约、超时取消或到店未达最低消费而没收的定金，按爽约发生当日所属的营业日归属账期」「全额归该卡座所属的酒吧商户」；BSM:1774 分红「经营收入
 * （按含税实收口径）」；BSM:1760「跨月退款和调整在当期生成冲正」；ENUM:257「凡已计收过门票综合服务费的部分——包括通票或券核销划归本商户的部分……一律不再计入
 * 营业额抽成基数」）：没收的订台定金进酒吧持股分红酒吧域与经营主体收入「订台低消 / 二次消费 / 额外酒水」，通票送酒结算款进分红门票域与主体收入「通票可分配池分账」，
 * 跨月冲正在冲正所在月为负，送酒款不进营业额抽成基数。
 *
 * <p>prod 档：酒吧店员、财务与平台管理员走真实网页登录（浏览器设备编号 Cookie，WebLoginFixture），店员按爽约取消订台与核销赠饮、平台管理员冲正核销与出抽成账单、
 * 财务出正式分红单、查分红单详情与查主体收入成本利润都经真实接口与真实授权链（蛇形键）。已付定金的订台、赠饮权益、分红方案、税费登记、各月已确认的分账单与五类最终标记为夹具直插。
 * 落月按系统实际落账时点换算（没收时点所属酒吧营业日、送酒应付与对冲应收的台账所属月），不随运行时刻变红。夹具随测试事务回滚。</p>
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
class DividendBarExtraRevenueProdHttpTests {

    private static final long DEPOSIT = 20_000L;
    private static final long DRINK = 4_200L;

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private BusinessDayResolver days;
    @Autowired private TicketingRepository ticketing;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "dbx_prj_" + s;
    private final String bar = "dbx_bar_" + s;
    private final String entity = "dbx_be_" + s;
    private final String table = "dbx_table_" + s;
    private final String device = "dbx_dev_" + s;
    private final String product = "dbx_product_" + s;
    private final String rule = "dbx_rule_" + s;
    private RequestPostProcessor barStaff;
    private RequestPostProcessor finance;
    private RequestPostProcessor platformAdmin;

    @BeforeEach
    void seed() throws Exception {
        com.complex.platform.finance.MerchantFeeScheduleFixture.seed(jdbc, project);
        com.complex.platform.support.InternalPayDayFixtures.seed(jdbc);
        jdbc.update("INSERT INTO projects(id,venue_type,name,status,created_at,updated_at) VALUES(?,'complex','分红收入综合体','active',now(),now())", project);
        jdbc.update("INSERT INTO business_entities (id, entity_name, entity_role, status, created_at, updated_at)"
                + " VALUES (?, ?, 'management_company', 'active', now(), now())", entity, "分红收入酒吧公司" + s);
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, project_id, business_entity_id, created_at, updated_at)"
                + " VALUES (?, '天台酒吧', 'bar', 'active', ?, ?, now(), now())", bar, project, entity);
        jdbc.update("INSERT INTO bar_tables (id, bar_id, merchant_id, table_code, table_name, table_type, capacity, allowed_pass_free_guest_count,"
                + " min_consumption_cent, currency, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, '卡座', 'card_seat', 6, 2, 50000, 'CNY', 'active', now(), now())", table, bar, bar, "DBX-" + s);
        jdbc.update("INSERT INTO terminal_devices (id, device_id, device_code, terminal_type, binding_scope, status, merchant_id, created_at, updated_at)"
                + " VALUES (?, ?, ?, 'kiosk', 'venue', 'bound', ?, now(), now())", device, "d-" + device, "DC-" + device, bar);
        // 赠饮商品：不扣库存，内部结算价 42 元（目录生效条目＋商品挂引用）。
        String itemCode = "sku_dbx_" + s;
        jdbc.update("INSERT INTO bar_products (id, bar_id, merchant_id, product_name, product_type, price_cent, currency, stock_location_id,"
                + " stock_deduction_required, status, internal_settlement_price_cent, catalog_item_code, created_at, updated_at)"
                + " VALUES (?, ?, ?, '莫吉托', 'beverage', 5000, 'CNY', 'default', FALSE, 'active', ?, ?, now(), now())",
                product, bar, bar, DRINK, itemCode);
        jdbc.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, updated_by,"
                + " created_at, updated_at) VALUES (?, ?, ?, 'beverage', '莫吉托', ?, 'active', FALSE, 'seed_dbx', now(), now())",
                itemCode, itemCode, bar, DRINK);
        // 抽成规则：本酒吧 10%、无保底，已生效。
        jdbc.update("INSERT INTO turnover_rent_rules (id, contract_id, merchant_id, rule_name, rate_bps, min_amount_cent, effective_from, effective_to,"
                + " status, is_draft) VALUES (?, ?, ?, '分红收入回归抽成规则', 1000, 0, DATE '2020-01-01', NULL, 'active', FALSE)",
                rule, "dbx_contract_" + s, bar);
        // 月度分红方案（已生效），收入域酒吧与门票；经营主体各月税费登记已生效（第十八批裁决 42）。
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, platform_share_bps, period_type, revenue_domains,"
                + " include_inventory_cost, status, payout_pay_slot, effective_from, reason, period_min_months, period_max_months, principal_type,"
                + " arrears_offset_enabled, platform_share_min_bps, platform_share_max_bps) VALUES (?, ?, 'usr_dbx_principal', 6000, 'monthly',"
                + " 'bar,ticket', TRUE, 'active', 1, DATE '2000-01-01', '工商登记持股比例', 1, 12, 'individual', FALSE, 5000, 9000)", "divp_dbx_" + s, bar);
        EntityTaxFixture.taxDeclaredForAllMonths(jdbc, bar);
        WebLoginFixture web = new WebLoginFixture(mockMvc, jdbc);
        // 第十八批 AK 段第 230 条：人工取消订台须持 bar.reservation.cancel（店长及以上），原因必填。
        barStaff = web.staff("usr_dbx_bar_" + s, "staff", project, bar, "bar.reservation.cancel", "bar.reservation.manage",
                "bar.reservation.view", "verification.execute");
        finance = web.staff("usr_dbx_fin_" + s, "staff", project, null, "finance.dividend.manage", "finance.dividend.view",
                "finance.entity_tax.view");
        // 平台管理员：出抽成账单（同 BarForfeitedDepositTurnoverRentJdbcTests）、冲正核销（同 BarGiftPourStandardLossJdbcIntegrationTests）。
        platformAdmin = web.staff("usr_dbx_adm_" + s, "platform_admin", project, null, "finance.turnover_rent.bill", "ticket.verify.reverse");
    }

    /**
     * 当月组：店员按爽约取消已付 200 元定金的订台（没收），同月核销一杯通票赠饮（内部结算价 42 元，平台挂对本店的送酒应付）。财务出没收所在月的正式分红单：
     * 酒吧域另起一行「没收的订台定金」200 元、门票域另起一行「通票送酒结算款」42 元，经营收入 242 元；主体收入成本利润「订台低消 / 二次消费 / 额外酒水」200 元、
     * 「通票可分配池分账」42 元；抽成账单仍只按 200 元 × 10%＝20 元（送酒款不进抽成基数，ENUM:257）。改前分红单没有这两行、主体收入两项都是 0：断言红。
     */
    @Test
    void forfeitedDepositAndPassDrinkCountInDividendAndEntityIncome() throws Exception {
        String booking = paidReservation();
        mockMvc.perform(post("/api/v1/bar/reservations/" + booking + "/cancel").with(barStaff).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "dbx-cancel-" + s, "no_show", true, "reason", "客人爽约"))))
                .andExpect(status().isOk());
        Timestamp settledAt = jdbc.queryForObject("SELECT deposit_settled_at FROM bar_reservations WHERE id = ? AND deposit_settlement = 'forfeited'",
                Timestamp.class, booking);
        YearMonth month = YearMonth.from(days.businessDate(null, bar, settledAt.toInstant()));
        String drink = verifyGift("cur");
        // 前置：兑付即按内部结算价挂对本店的送酒应付（真实同步监听）；没收与兑付恰跨营业月边界时，把应付对齐到没收所在月（平时即原值）。
        assertThat(jdbc.update("UPDATE ar_ap_items SET accounting_period = ? WHERE source_type = 'pass_drink_settlement' AND source_id = ?"
                + " AND direction = 'payable' AND amount_cent = ?", month.toString(), drink, DRINK)).as("前置：送酒应付").isEqualTo(1);
        monthReady(month);

        JsonNode statement = statement(month);
        long revenue = statement.path("statement").path("revenue_cent").asLong();
        List<String> barLines = lines(statement, "revenue_bar");
        List<String> ticketLines = lines(statement, "revenue_ticket");
        JsonNode profit = profit(month);
        long rent = json.readTree(mockMvc.perform(post("/api/v1/finance/turnover-rent/bills").with(platformAdmin).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "dbx-bill-" + s, "rule_id", rule,
                                "period_start", month.atDay(1).toString(), "period_end", month.atEndOfMonth().toString(),
                                "due_date", month.atEndOfMonth().plusDays(10).toString()))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).at("/data/amount_cent").asLong();

        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(barLines).as("分红酒吧域另起一行没收的订台定金").anyMatch(l -> l.startsWith(DEPOSIT + "|没收的订台定金"));
            soft.assertThat(ticketLines).as("分红门票域另起一行通票送酒结算款").anyMatch(l -> l.startsWith(DRINK + "|通票送酒结算款"));
            soft.assertThat(revenue).as("经营收入含没收定金与送酒款").isEqualTo(DEPOSIT + DRINK);
            soft.assertThat(revenue(profit, "catering")).as("主体收入「订台低消 / 二次消费 / 额外酒水」含没收定金").isEqualTo(DEPOSIT);
            soft.assertThat(revenue(profit, "spv_service")).as("主体收入「通票可分配池分账」含送酒款").isEqualTo(DRINK);
            soft.assertThat(rent).as("抽成只按没收定金，送酒款不进抽成基数").isEqualTo(DEPOSIT / 10);
        });
    }

    /**
     * 跨月组：一杯通票赠饮上月兑付（送酒应付的台账所属月回拨到冲正所在月的上一月）、本月平台管理员经真实冲正入口冲正，酒吧域同步挂本月对冲应收。上月正式分红单
     * 「通票送酒结算款」+42 元、本月 −42 元；主体收入「通票可分配池分账」上月 42 元、本月 −42 元（BSM:1760「跨月退款和调整在当期生成冲正」，不回改上月）。
     * 改前两张单都没有送酒行、主体收入都是 0：断言红。
     */
    @Test
    void passDrinkReversedNextMonthIsNegativeInReversalMonth() throws Exception {
        String drink = verifyGift("rev");
        mockMvc.perform(post("/api/v1/ticketing/verifications/" + drink + "/reverse").with(platformAdmin).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "dbx-reverse-" + s, "reason", "客人未取酒"))))
                .andExpect(status().isOk());
        YearMonth m1 = YearMonth.parse(jdbc.queryForObject("SELECT accounting_period FROM ar_ap_items WHERE source_type = 'pass_drink_settlement'"
                + " AND source_id = ? AND direction = 'receivable' AND amount_cent = ?", String.class, drink, DRINK));
        YearMonth m0 = m1.minusMonths(1);
        assertThat(jdbc.update("UPDATE ar_ap_items SET accounting_period = ? WHERE source_type = 'pass_drink_settlement' AND source_id = ?"
                + " AND direction = 'payable' AND amount_cent = ?", m0.toString(), drink, DRINK)).as("前置：上月兑付的送酒应付").isEqualTo(1);
        monthReady(m0);
        monthReady(m1);

        List<String> before = lines(statement(m0), "revenue_ticket");
        List<String> after = lines(statement(m1), "revenue_ticket");
        long incomeBefore = revenue(profit(m0), "spv_service");
        long incomeAfter = revenue(profit(m1), "spv_service");
        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(before).as("上月分红送酒款为正").anyMatch(l -> l.startsWith(DRINK + "|通票送酒结算款"));
            soft.assertThat(after).as("冲正所在月分红送酒款为负").anyMatch(l -> l.startsWith(-DRINK + "|通票送酒结算款"));
            soft.assertThat(incomeBefore).as("上月主体收入送酒款").isEqualTo(DRINK);
            soft.assertThat(incomeAfter).as("冲正所在月主体收入送酒款为负").isEqualTo(-DRINK);
        });
    }

    // ---------- 夹具 ----------

    /** 客人订台已付 200 元现金定金、尚未到店（前置态直插）。 */
    private String paidReservation() {
        String id = "res_dbx_" + s;
        jdbc.update("INSERT INTO bar_reservations (id, bar_id, merchant_id, table_id, reserved_at, guest_count, deposit_amount_cent, deposit_status,"
                + " deposit_channel, deposit_paid_at, order_source, status, created_at, updated_at)"
                + " VALUES (?, ?, ?, ?, ?, 2, ?, 'paid', 'cash', ?, 'customer', 'reserved', now(), now())", id, bar, bar, table,
                Timestamp.from(Instant.parse("2026-08-15T12:00:00Z")), DEPOSIT, Timestamp.from(Instant.parse("2026-08-15T04:00:00Z")));
        return id;
    }

    /**
     * 店员在本吧核销终端核销一杯通票赠饮（终端请求体，蛇形键），返回核销编号。权益模板绑本吧赠饮商品、提供方＝本吧、可核 1 次；同票同人份本吧入场已核
     * （第十八批 Q 段第 148 条，直插一条核销成功记录）。
     */
    private String verifyGift(String tag) throws Exception {
        String code = "dbx-gift-" + tag + "-" + s;
        Instant now = Instant.now();
        Timestamp ts = Timestamp.from(now);
        String typeId = "tt_" + code;
        String templateId = "et_" + code;
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, stock_required, status, created_at, updated_at)"
                + " VALUES (?, '赠饮通票', 'fixed', FALSE, 'active', ?, ?)", typeId, ts, ts);
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status, bar_item_ref,"
                + " created_at, updated_at) VALUES (?, '赠饮', 'gift_drink', 1, 0, 'active', ?, ?, ?)", templateId, product, ts, ts);
        ticketing.saveTicketOrder(new TicketOrderRecord("order_" + code, "ON-" + code, "cust_" + code, typeId, null, 1,
                LocalDate.parse("2026-06-18"), "web", null, 0L, null, 0L, 0L, "CNY", "paid", "issued", "created", now, now, null, null, null));
        String parent = "ti_" + code;
        jdbc.update("INSERT INTO ticket_instances (id, ticket_no, order_id, ticket_type_id, seq_in_order, num_people, total_times,"
                + " status, created_at, updated_at) VALUES (?, ?, ?, ?, 1, 1, 1, 'active', now(), now())", parent, "T-" + code, "order_" + code, typeId);
        ticketing.saveIssuedEntitlement(new IssuedEntitlementRecord("ent_" + code, code, typeId, "order_" + code, templateId, "gift_drink",
                bar, null, bar, 1, 0, 0L, "active", now.minusSeconds(60), now.plusSeconds(3600), now, now, 1, null,
                null, null, null, null, parent, 1, null, null));
        String entry = "en-" + code;
        jdbc.update("INSERT INTO entitlement_templates (id, name, entitlement_type, default_total_times, default_value_cent, status,"
                + " created_at, updated_at) VALUES (?, '酒吧入场', 'admission', 1, 0, 'active', now(), now())", "et_" + entry);
        ticketing.saveIssuedEntitlement(new IssuedEntitlementRecord("ent_" + entry, entry, typeId, "order_" + code, "et_" + entry, "admission",
                bar, null, bar, 1, 1, 0L, "active", now.minusSeconds(60), now.plusSeconds(3600), now, now, 1, null,
                null, null, null, null, parent, 1, null, null));
        jdbc.update("INSERT INTO ticket_verifications (id, verification_no, entitlement_id, entitlement_code, credential_type,"
                + " credential_payload, device_id, point_id, status, source_type, created_at, merchant_id, verified_people)"
                + " VALUES (?, ?, ?, ?, 'qr', ?, ?, ?, 'success', 'android_terminal_online', now(), ?, 1)",
                "ver_" + entry, "V-" + entry, "ent_" + entry, entry, entry, device, bar, bar);
        String body = mockMvc.perform(post("/api/v1/ticketing/verifications").with(barStaff).contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "dbx-verify-" + tag + "-" + s, "credential_type", "qr",
                                "credential_payload", TicketCodeFixture.dynamic(jdbc, code, TicketCodeFixture.PROD_SECRET), "device_id", device, "point_id", bar, "business_context", Map.of()))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("success"))
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8);
        return json.readTree(body).at("/data/id").asText();
    }

    /** 该月本吧整月五类标最终，另补一张该月已确认的空票务分账单（正式分红单与主体收入都要求当月分账已确认）。 */
    private void monthReady(YearMonth month) {
        markRangeFinal(jdbc, "bar", bar, month.atDay(1), month.atEndOfMonth());
        jdbc.update("INSERT INTO settlement_bills (id, project_id, period_start, period_end, status) VALUES (?, ?, ?, ?, 'confirmed')",
                "sb_dbx_" + month + "_" + s, project, month.atDay(1), month.atEndOfMonth());
    }

    /** 财务在分红页对本吧出该月正式单（真实请求，蛇形键），再查单据详情；有跳过即失败并带原因。返回详情 data。 */
    private JsonNode statement(YearMonth month) throws Exception {
        JsonNode data = json.readTree(mockMvc.perform(post("/api/v1/finance/dividends/statements/compute").with(finance)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(json.writeValueAsString(Map.of("idempotency_key", "dbx-div-" + month + "-" + s, "period_label", month.toString(),
                                "kind", "official", "merchant_id", bar))))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
        assertThat(data.path("computed")).as(data.toString()).hasSize(1);
        String id = data.path("computed").get(0).path("id").asText();
        return json.readTree(mockMvc.perform(get("/api/v1/finance/dividends/statements/" + id).with(finance))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    /** 分红单某类明细行的「金额|说明」。 */
    private static List<String> lines(JsonNode statement, String type) {
        List<String> out = new ArrayList<>();
        statement.path("lines").forEach(line -> {
            if (type.equals(line.path("line_type").asText())) {
                out.add(line.path("amount_cent").asLong() + "|" + line.path("detail").asText());
            }
        });
        return out;
    }

    /** 财务查本吧经营主体该月「主体收入成本利润」（真实请求，蛇形键），返回 data。 */
    private JsonNode profit(YearMonth month) throws Exception {
        return json.readTree(mockMvc.perform(get("/api/v1/finance/entity-taxes/profits").param("business_entity_id", entity)
                        .param("start_month", month.toString()).param("end_month", month.toString()).with(finance))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    /** 收入分项里某收入类型的金额（没有这一项为 0）。 */
    private static long revenue(JsonNode profit, String incomeType) {
        for (JsonNode item : profit.path("revenue_items")) {
            if (incomeType.equals(item.path("income_type").asText())) {
                return item.path("amount_cent").asLong();
            }
        }
        return 0L;
    }
}
