package com.complex.platform.customer;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.nullValue;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.authentication;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessActor;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.LocalZone;
import com.complex.platform.support.CustomerTicketPaymentFixture;
import com.complex.platform.support.StaffRequestFixture;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.JsonPath;
import java.time.Instant;
import java.time.LocalDate;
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
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 CT 段第 424 条，第十八批裁决 105：
 * <ul>
 *   <li>A3（J424-129 操作员选「服务台可办」：「项目公司服务台员工按手机号给已注册客人开通用卡，收现金或POS（记收款人、POS流水号），即时入账、发到账短信，
 *       钱记长沙项目公司预收款，写法同商户柜台。」；ENUM:86「充值资金由长沙项目公司统一收取并作为预收款挂账」；第十八批裁决 31、32；PGM:303）：
 *       不挂商户的账号在所选综合体办通用卡柜台开卡充值（①～⑥）与可选综合体（⑩）；</li>
 *   <li>D2（第十八批裁决 18「按业务发生地」）：商户卡柜台充值定位闸按本商户主项目与已批准经营项目任一授权范围（⑦、⑦b）；</li>
 *   <li>D7（规矩 36）、D8（规矩 19）：充值前规则回带发卡状态（⑧）与通用卡所选综合体的赠送（⑨）；</li>
 *   <li>判-7（12-01「酒吧没有商户卡」）：酒吧商户不发行商户级卡。</li>
 * </ul>
 * 真库、真实接口、真实授权链、蛇形键；本类开测试事务、结束回滚，被拒的请求放在各用例最后（被拒的请求把测试事务标成只能回滚）。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@AutoConfigureMockMvc
@Transactional
class StoredValueCounterTopupGeneralCardJdbcIntegrationTests {

    private static final String TOPUP = "/api/v1/loyalty/stored-value/counter-topup";
    private static final String RULES = "/api/v1/loyalty/stored-value/counter-topup-rules";
    private static final String PROJECTS = "/api/v1/loyalty/stored-value/counter-topup-projects";
    private static final String COMPLETED = "该操作已完成（重复提交，返回首次结果）";
    /** 圆心（31.2304, 121.4737）附近约 70 米。 */
    private static final String[] IN_RANGE = {"31.2310", "121.4740"};
    /** 远在千里之外。 */
    private static final String[] FAR_AWAY = {"39.9042", "116.4074"};

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private CustomerRepository customers;

    private CustomerTicketPaymentFixture f;
    private StaffRequestFixture staffs;
    private String s;
    /** 项目侧服务台员工：组织为本综合体、不挂商户、持充值码。 */
    private RequestPostProcessor desk;
    private String deskId;

    @BeforeEach
    void seed() {
        f = new CustomerTicketPaymentFixture(mockMvc, jdbc, json, customers, 0L);
        staffs = new StaffRequestFixture(jdbc);
        s = f.suffix;
        deskId = "usr_gc_desk_" + s;
        desk = staffs.staff(deskId, "staff", f.projectId, null, "customer.stored_value.topup");
    }

    /** ① 服务台现金办理：入本综合体通用卡（项目为本综合体、商户为空），本金与赠送金按该综合体通用卡赠送版本拆；柜台充值登记记综合体、收款人与预收台账行；
     * 写现金通路批次；预收记内部核算（platform_self、stored_value_topup、来源为本笔流水、项目为本综合体、已结清）；平台审计员看得到成功留痕。修复前 403 MERCHANT_SCOPE_REQUIRED。 */
    @Test
    void serviceDeskCashTopupCreditsGeneralCardAndBooksProjectPrepayment() throws Exception {
        String version = generalBonus(f.projectId, 1000);
        String txnId = CustomerTicketPaymentFixture.read(topup(desk, body("gc-cash-" + s, f.projectId, 10000, "cash", null), null)
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.account_id").value(f.accountId))
                .andExpect(jsonPath("$.data.principal_cent").value(10000))
                .andExpect(jsonPath("$.data.bonus_cent").value(1000))
                .andExpect(jsonPath("$.data.bonus_config_version_id").value(version))
                .andExpect(jsonPath("$.data.balance_after_cent").value(11000))
                .andExpect(jsonPath("$.data.reason").value("柜台充值")), "$.data.id");

        Map<String, Object> card = jdbc.queryForMap("SELECT project_id, merchant_id, principal_cent, bonus_cent FROM customer_stored_value_accounts"
                + " WHERE id = ?", f.accountId);
        assertThat(card).containsEntry("project_id", f.projectId).containsEntry("principal_cent", 10000L).containsEntry("bonus_cent", 1000L);
        assertThat(card.get("merchant_id")).isNull();
        Map<String, Object> counter = jdbc.queryForMap("SELECT project_id, merchant_id, payment_method, cashier_staff_id, prepaid_item_id"
                + " FROM stored_value_counter_topups WHERE txn_id = ?", txnId);
        assertThat(counter).containsEntry("project_id", f.projectId).containsEntry("payment_method", "cash")
                .containsEntry("cashier_staff_id", deskId);
        assertThat(counter.get("merchant_id")).isNull();
        assertThat(counter.get("prepaid_item_id")).isNotNull();
        assertThat(jdbc.queryForMap("SELECT project_id, payment_channel, principal_cent, remaining_principal_cent FROM stored_value_topup_batches"
                + " WHERE id = ?", txnId)).containsEntry("project_id", f.projectId).containsEntry("payment_channel", "cash")
                .containsEntry("principal_cent", 10000L).containsEntry("remaining_principal_cent", 10000L);
        assertThat(jdbc.queryForMap("SELECT direction, counterparty_id, source_type, source_id, project_id, amount_cent, status FROM ar_ap_items"
                + " WHERE id = ?", counter.get("prepaid_item_id")))
                .containsEntry("direction", "internal_accounting").containsEntry("counterparty_id", "platform_self")
                .containsEntry("source_type", "stored_value_topup").containsEntry("source_id", txnId)
                .containsEntry("project_id", f.projectId).containsEntry("amount_cent", 10000L).containsEntry("status", "settled");
        RequestPostProcessor platformAuditor = staffs.staff("usr_gc_paud_" + s, "platform_admin", null, null, "audit.operation_log.view");
        assertThat(auditActors(platformAuditor, "stored_value.counter_topup")).contains(deskId);
    }

    /** ② 不挂商户的账号：不带 project_id 400；项目侧选够不到的综合体 403 CROSS_PROJECT_FORBIDDEN；平台管理员选未启用的综合体 400「综合体不存在或未生效」；都不入账。
     * 修复前一律 403 MERCHANT_SCOPE_REQUIRED。 */
    @Test
    void generalCardNeedsReachableActiveProject() throws Exception {
        String otherProject = project("other", "active");
        String inactiveProject = project("off", "inactive");
        RequestPostProcessor platformAdmin = staffs.staff("usr_gc_pf_" + s, "platform_admin", null, null, "customer.stored_value.topup");
        topup(desk, body("gc-noproj-" + s, null, 10000, "cash", null), null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        topup(desk, body("gc-other-" + s, otherProject, 10000, "cash", null), null).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("CROSS_PROJECT_FORBIDDEN"));
        topup(platformAdmin, body("gc-off-" + s, inactiveProject, 10000, "cash", null), null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.message").value("综合体不存在或未生效"));
        assertThat(txnCount()).isZero();
    }

    /** ③ 平台管理员与最高权限（12-01「最高权限可以做所有操作」）带 project_id 办任一启用综合体的通用卡。修复前 403 MERCHANT_SCOPE_REQUIRED。 */
    @Test
    void platformAdminAndMasterTopupGeneralCard() throws Exception {
        RequestPostProcessor platformAdmin = staffs.staff("usr_gc_pfok_" + s, "platform_admin", null, null, "customer.stored_value.topup");
        topup(platformAdmin, body("gc-pf-" + s, f.projectId, 3000, "cash", null), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.account_id").value(f.accountId));
        topup(master(), body("gc-master-" + s, f.projectId, 2000, "pos", "POS-GC-M"), null).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.account_id").value(f.accountId));
        assertThat(jdbc.queryForObject("SELECT principal_cent FROM customer_stored_value_accounts WHERE id = ?", Long.class, f.accountId))
                .isEqualTo(5000L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM stored_value_counter_topups c JOIN customer_stored_value_transactions t ON t.id = c.txn_id"
                + " WHERE t.account_id = ? AND c.project_id = ?", Integer.class, f.accountId, f.projectId)).isEqualTo(2);
    }

    /** ④ PGM:303：通用卡 POS 收款同键同正文重提返回第一次结果并提示已完成、只入一笔；POS 不带流水号 400；同键改正文 409 IDEMPOTENCY_CONFLICT。 */
    @Test
    void generalCardPosReplayAndValidation() throws Exception {
        Map<String, Object> first = body("gc-replay-" + s, f.projectId, 4000, "pos", "POS-GC-1");
        String firstId = CustomerTicketPaymentFixture.read(topup(desk, first, null).andExpect(status().isOk()), "$.data.id");
        topup(desk, first, null).andExpect(status().isOk())
                .andExpect(jsonPath("$.replayed").value(true))
                .andExpect(jsonPath("$.message").value(COMPLETED))
                .andExpect(jsonPath("$.data.id").value(firstId));
        assertThat(txnCount()).isEqualTo(1);
        assertThat(jdbc.queryForObject("SELECT pos_transaction_no FROM stored_value_counter_topups WHERE txn_id = ?", String.class, firstId))
                .isEqualTo("POS-GC-1");

        topup(desk, body("gc-posmiss-" + s, f.projectId, 4000, "pos", " "), null).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"));
        topup(desk, body("gc-replay-" + s, f.projectId, 5000, "pos", "POS-GC-1"), null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("IDEMPOTENCY_CONFLICT"));
        assertThat(txnCount()).isEqualTo(1);
    }

    /** ⑤ 已销户的通用卡再办：同一张卡恢复正常后入账；销户时本金已退清，旧批次余量一并清零，只留本笔新批次。 */
    @Test
    void closedGeneralCardReopensAndOldBatchesCleared() throws Exception {
        Instant old = Instant.now().minusSeconds(86_400);
        customers.saveStoredValueTransaction(new CustomerStoredValueTransactionRecord("svtxn_gc_old_" + s, f.accountId, f.customerId, "topup",
                800, 800, null, "旧充值", "gc-old-" + s, old, old, 800L, 0L, null));
        customers.saveStoredValueTopupBatch(new StoredValueTopupBatchRecord("svtxn_gc_old_" + s, f.accountId, f.customerId, f.projectId,
                "wechat", 0, null, null, 800, 500, old));
        jdbc.update("UPDATE customer_stored_value_accounts SET status = 'closed', balance_cent = 0, principal_cent = 0, bonus_cent = 0 WHERE id = ?",
                f.accountId);

        String txnId = CustomerTicketPaymentFixture.read(topup(desk, body("gc-reopen-" + s, f.projectId, 6000, "cash", null), null)
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.account_id").value(f.accountId)), "$.data.id");
        assertThat(jdbc.queryForMap("SELECT status, principal_cent FROM customer_stored_value_accounts WHERE id = ?", f.accountId))
                .containsEntry("status", "active").containsEntry("principal_cent", 6000L);
        assertThat(jdbc.queryForObject("SELECT remaining_principal_cent FROM stored_value_topup_batches WHERE id = ?", Long.class,
                "svtxn_gc_old_" + s)).isZero();
        assertThat(jdbc.queryForObject("SELECT remaining_principal_cent FROM stored_value_topup_batches WHERE id = ?", Long.class, txnId))
                .isEqualTo(6000L);
    }

    /** ⑥ 裁决 31：所选综合体配了授权范围——范围内办理成功；同键不带定位重放仍 403（闸在幂等之前）；另一笔不带定位 403 SENSITIVE_OPERATION_LOCATION_REQUIRED。 */
    @Test
    void locationGateUsesChosenProjectBeforeIdempotency() throws Exception {
        range(f.projectId, "31.2304", "121.4737");
        Map<String, Object> request = body("gc-geo-" + s, f.projectId, 3000, "cash", null);
        topup(desk, request, IN_RANGE).andExpect(status().isOk());
        topup(desk, request, null).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("SENSITIVE_OPERATION_LOCATION_REQUIRED"));
        topup(desk, body("gc-geo-none-" + s, f.projectId, 3000, "cash", null), null).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("SENSITIVE_OPERATION_LOCATION_REQUIRED"));
        assertThat(txnCount()).isEqualTo(1);
    }

    /** ⑦ D2（第十八批裁决 18「按业务发生地」）：商户主项目配了远处的范围、已批准经营项目配了含当前位置的范围，在经营项目柜台办理商户卡照常通过。
     * 修复前只按主项目判，403 SENSITIVE_OPERATION_OUT_OF_RANGE。 */
    @Test
    void merchantCounterInOperatingProjectPassesLocationGate() throws Exception {
        String second = project("p2", "active");
        jdbc.update("INSERT INTO merchant_projects (merchant_id, project_id) VALUES (?, ?)", f.merchantId, second);
        range(f.projectId, "39.9042", "116.4074");
        range(second, "31.2304", "121.4737");
        issuance(f.merchantId);
        topup(shopCashier("d2", f.merchantId), body("gc-d2-" + s, null, 3000, "cash", null), IN_RANGE).andExpect(status().isOk());
        assertThat(merchantCards(f.merchantId)).isEqualTo(1);
    }

    /** ⑦b 裁决 32：主项目没配范围、经营项目配了，设备在经营项目范围外也放行（所列项目有一个没配就不查位置）。护栏：剔除没配范围的项目再判即变红。 */
    @Test
    void merchantCounterSkipsLocationWhenAnyOperatingProjectUnconfigured() throws Exception {
        String second = project("p2b", "active");
        jdbc.update("INSERT INTO merchant_projects (merchant_id, project_id) VALUES (?, ?)", f.merchantId, second);
        range(second, "31.2304", "121.4737");
        issuance(f.merchantId);
        topup(shopCashier("d2b", f.merchantId), body("gc-d2b-" + s, null, 3000, "cash", null), FAR_AWAY).andExpect(status().isOk());
        assertThat(merchantCards(f.merchantId)).isEqualTo(1);
    }

    /** ⑧ D7（规矩 36）：商户账号读充值前规则即知发卡状态——未开通 issuance_disabled；平台方合计持股过半 platform_majority；正常 issuable。
     * 修复前响应没有 issuance_status。 */
    @Test
    void merchantRulesCarryIssuanceStatus() throws Exception {
        RequestPostProcessor shop = shopCashier("d7", f.merchantId);
        mockMvc.perform(get(RULES).with(shop)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.card_scope").value("merchant"))
                .andExpect(jsonPath("$.data.issuance_status").value("issuance_disabled"));
        String majority = merchant("maj", "amusement");
        issuance(majority);
        jdbc.update("INSERT INTO dividend_plans (id, merchant_id, principal_user_id, principal_name, platform_share_bps, status, payout_pay_slot,"
                + " effective_from) VALUES (?, ?, ?, '主理人', 8000, 'active', 1, ?)", "dp_gc_" + majority, majority, "usr_gc_pr_" + s,
                LocalDate.now(LocalZone.ID).minusDays(1));
        mockMvc.perform(get(RULES).with(shopCashier("d7m", majority))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.issuance_status").value("platform_majority"));
        issuance(f.merchantId);
        mockMvc.perform(get(RULES).with(shop)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.issuance_status").value("issuable"));
    }

    /** 判-7（12-01「酒吧没有商户卡」）：酒吧商户发卡开关开着、无分红方案——读规则 issuance_status 为 bar_merchant；柜台开卡充值 409 MERCHANT_CARD_BAR_NOT_ISSUABLE，不建卡。
     * 修复前照常入账。 */
    @Test
    void barMerchantCannotIssueCards() throws Exception {
        String bar = merchant("bar", "bar");
        issuance(bar);
        RequestPostProcessor barCashier = shopCashier("bar", bar);
        mockMvc.perform(get(RULES).with(barCashier)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.issuance_status").value("bar_merchant"));
        topup(barCashier, body("gc-bar-" + s, null, 3000, "cash", null), null).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("MERCHANT_CARD_BAR_NOT_ISSUABLE"))
                .andExpect(jsonPath("$.message").value("酒吧商户不发行商户级卡"));
        assertThat(merchantCards(bar)).isZero();
    }

    /** ⑨ D8（规矩 19）、A3：不挂商户的账号带 project_id 读该综合体通用卡规则，赠送取该综合体此刻生效的通用卡赠送版本；通用卡无发卡闸，发卡状态为空。修复前 403。 */
    @Test
    void generalCardRulesUseChosenProjectBonus() throws Exception {
        generalBonus(f.projectId, 1500);
        mockMvc.perform(get(RULES).param("project_id", f.projectId).with(desk)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.card_scope").value("general"))
                .andExpect(jsonPath("$.data.project_id").value(f.projectId))
                .andExpect(jsonPath("$.data.merchant_id").value(nullValue()))
                .andExpect(jsonPath("$.data.bonus_bps").value(1500))
                .andExpect(jsonPath("$.data.consume_order").value("principal_first"))
                .andExpect(jsonPath("$.data.issuance_status").value(nullValue()));
    }

    /** ⑩ 可选综合体：项目侧只列本人项目；平台管理员列已启用的综合体、不含未启用的；挂商户的账号为空。修复前端点不存在。 */
    @Test
    void counterTopupProjectsListReachableActiveProjects() throws Exception {
        String inactive = project("off2", "inactive");
        mockMvc.perform(get(PROJECTS).with(desk)).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(1))
                .andExpect(jsonPath("$.data.items[0].project_id").value(f.projectId))
                .andExpect(jsonPath("$.data.items[0].project_name").value("支付组测试综合体"));
        RequestPostProcessor platformAdmin = staffs.staff("usr_gc_pfl_" + s, "platform_admin", null, null, "customer.stored_value.topup");
        List<String> all = JsonPath.read(mockMvc.perform(get(PROJECTS).with(platformAdmin)).andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(), "$.data.items[*].project_id");
        assertThat(all).contains(f.projectId).doesNotContain(inactive);
        mockMvc.perform(get(PROJECTS).with(shopCashier("lst", f.merchantId))).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.items.length()").value(0));
    }

    // ---------- 夹具与请求 ----------

    private Map<String, Object> body(String key, String projectId, long amountCent, String method, String posNo) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", key);
        body.put("phone", f.phone);
        body.put("amount_cent", amountCent);
        body.put("payment_method", method);
        if (posNo != null) {
            body.put("pos_transaction_no", posNo);
        }
        if (projectId != null) {
            body.put("project_id", projectId);
        }
        return body;
    }

    private ResultActions topup(RequestPostProcessor who, Map<String, Object> body, String[] location) throws Exception {
        MockHttpServletRequestBuilder request = post(TOPUP).with(who);
        if (location != null) {
            request.header("X-Geo-Latitude", location[0]).header("X-Geo-Longitude", location[1]);
        }
        return mockMvc.perform(request.contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private int txnCount() {
        return jdbc.queryForObject("SELECT count(*) FROM customer_stored_value_transactions WHERE customer_id = ?", Integer.class, f.customerId);
    }

    private int merchantCards(String merchantId) {
        return jdbc.queryForObject("SELECT count(*) FROM customer_stored_value_accounts WHERE customer_id = ? AND merchant_id = ?",
                Integer.class, f.customerId, merchantId);
    }

    private List<String> auditActors(RequestPostProcessor who, String eventName) throws Exception {
        String body = mockMvc.perform(get("/api/v1/audit/operation-events").param("event_name", eventName).param("size", "200").with(who))
                .andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
        return JsonPath.read(body, "$.data.items[*].actor_id");
    }

    private String project(String tag, String status) {
        String id = "project_gc_" + tag + "_" + s;
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, ?, now(), now())",
                id, "通用卡柜台测试综合体" + tag, status);
        return id;
    }

    /** 与 f.merchantId 同项目的另一家商户。 */
    private String merchant(String tag, String type) {
        String id = "merchant_gc_" + tag + "_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, status, created_at, updated_at, project_id)"
                + " VALUES (?, ?, ?, 'active', now(), now(), ?)", id, "通用卡柜台测试商户" + tag, type, f.projectId);
        return id;
    }

    private void issuance(String merchantId) {
        jdbc.update("INSERT INTO stored_value_merchant_refund_rules (merchant_id, card_issuance_enabled) VALUES (?, TRUE)", merchantId);
    }

    private RequestPostProcessor shopCashier(String tag, String merchantId) {
        return staffs.staff("usr_gc_" + tag + "_" + s, "staff", f.projectId, merchantId, "customer.stored_value.topup");
    }

    /** 授权半径 500 米（上下限 100～2000）。 */
    private void range(String projectId, String latitude, String longitude) {
        jdbc.update("INSERT INTO project_sensitive_operation_ranges (project_id, center_latitude, center_longitude, radius_meters,"
                + " min_radius_meters, max_radius_meters) VALUES (?, ?::numeric, ?::numeric, 500, 100, 2000)", projectId, latitude, longitude);
    }

    /** 综合体通用卡赠送比例（stored_value_bonus，已审批、已生效）。返回版本编号。 */
    private String generalBonus(String projectId, int bps) {
        String id = "trcv_gc_" + s;
        Instant effective = Instant.now().minusSeconds(600);
        jdbc.update("INSERT INTO ticket_reward_config_versions(id, kind, project_id, merchant_id, version, payload, effective_at, status,"
                        + " created_by, created_at, approved_at) VALUES (?, 'stored_value_bonus', ?, NULL, 'V0.01', ?::jsonb, ?, 'approved', 'test', now(), ?)",
                id, projectId, "{\"fixedValue\":" + bps + ",\"minimumValue\":0,\"maximumValue\":10000}",
                java.sql.Timestamp.from(effective), java.sql.Timestamp.from(effective.minusSeconds(60)));
        return id;
    }

    /** 最高权限本人（保留超管账号，组织 platform-company、无商户），经后台 Web 终端。 */
    private static RequestPostProcessor master() {
        AccessActor actor = new AccessActor(SessionIssuer.MASTER_USER_ID, SessionIssuer.MASTER_USERNAME,
                SessionIssuer.MASTER_ACCOUNT_TYPE, "platform-company", null, "active");
        return request -> {
            request.addHeader("X-Terminal-Type", "web");
            return authentication(new UsernamePasswordAuthenticationToken(actor, null,
                    List.of(new SimpleGrantedAuthority("ROLE_P0_STAFF")))).postProcessRequest(request);
        };
    }
}
