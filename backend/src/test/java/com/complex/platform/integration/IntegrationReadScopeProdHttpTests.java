package com.complex.platform.integration;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.finance.FinanceRepository;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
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
 * 第 685 条（PGM:659「所有业务数据默认按项目隔离」）：第三方对接各清单按读取人可触及的综合体收范围。甲、乙两综合体各有一笔餐饮回流（同号另有一条
 * 核销回流）、一张渠道票及其退款回流，挂着重试、补偿、对账差异与停车对账差异；另有一笔归不到商户的回流。票单一行直插，其余经真实接口登记。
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
class IntegrationReadScopeProdHttpTests {

    private static final String BASE = "/api/v1/integration";
    private static final String SYNCS = "/order-syncs", UNATTRIBUTED = "/order-syncs/unattributed", RETRIES = "/retry-tasks",
            COMPENSATIONS = "/compensation-tasks", BATCHES = "/reconciliation/batches", DIFFERENCES = "/reconciliation/differences";
    private static final String[] VIEW = {"integration.order_sync.view", "integration.retry.view", "integration.compensation.view",
            "integration.reconciliation.view", "integration.provider_adapter.view", "integration.video.view"};

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @Autowired private MockMvc mvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private FinanceRepository finance;

    private final String s = String.valueOf(System.nanoTime());
    private final String provider = "irs_" + s;
    private WebLoginFixture web;
    private RequestPostProcessor integrator;
    private String batch;
    private int seq;

    @BeforeEach
    void seed() throws Exception {
        web = new WebLoginFixture(mvc, jdbc);
        integrator = web.staff("irs_i_" + s, "platform_admin", null, null, "integration.channel_store_map.manage", "integration.order_sync.manage",
                "integration.retry.manage", "integration.compensation.manage", "integration.reconciliation.manage");
        jdbc.update("UPDATE terminal_capability_switches SET enabled = TRUE WHERE capability_code = 'integration.ticket_channel.sync'");
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, status, created_at, updated_at)"
                + " VALUES (?, '渠道范围门票', 'fixed', 'active', now(), now())", "irs_tt_" + s);
        batch = send(BATCHES, Map.of("business_type", "catering", "period_start", "2026-03-01", "period_end", "2026-03-31")).path("id").asText();
        for (String side : List.of("a", "b")) {
            seed(side);
        }
        sync("catering", "order", "lost", null, Map.of("external_store_id", "没登记的门店"));
    }

    private void seed(String side) throws Exception {
        String project = project(side);
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "a".equals(side) ? "甲综合体" : "乙综合体");
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'catering', ?, 'active', now(), now())", merchant(side), "a".equals(side) ? "甲店" : "乙店", project);
        send("/channel-store-maps", Map.of("channel", "meituan", "external_store_id", "store_" + side, "merchant_id", merchant(side)));
        sync("catering", "order", "food_" + side, null, Map.of("external_store_id", "store_" + side));
        sync("catering", "voucher_verification", "food_" + side, null, Map.of("external_store_id", "store_" + side));
        // 渠道票回流出票后的落库形状：商户空、内容里写本地票单号（IntegrationOrderSyncService.createOrderSyncOnce）。
        String order = "irs_to_" + side + "_" + s;
        jdbc.update("INSERT INTO ticket_orders (id, order_no, ticket_type_id, quantity, sales_channel, amount_cent, pay_status, issue_status, status,"
                + " created_at, updated_at, project_id) VALUES (?, ?, ?, 1, 'meituan', 5000, 'paid', 'issued', 'created', now(), now(), ?)",
                order, order, "irs_tt_" + s, project);
        jdbc.update("INSERT INTO integration_order_syncs (id, provider_code, business_type, sync_type, external_business_id, status, amount_cent,"
                + " currency, channel, provider_payload_json, created_at, updated_at) VALUES (?, ?, 'ticket', 'order', ?, 'synced', 5000, 'CNY',"
                + " 'meituan', jsonb_build_object('local_ticket_order_id', ?::text), now(), now())", "irs_os_" + side + "_" + s, provider, "ticket_" + side, order);
        sync("ticket", "refund", "refund_" + side, "ticket_" + side, Map.of());
        task(RETRIES, "catering", "food_" + side);
        task(COMPENSATIONS, "ticket", "refund_" + side);
        send(DIFFERENCES, Map.of("batch_id", batch, "business_type", "catering", "external_business_id", "food_" + side, "difference_type", "count"));
        // 停车对账差异的落库形状：按综合体一批，内容里写综合体（ParkingVendorService.difference）。
        jdbc.update("INSERT INTO integration_reconciliation_batches (id, provider_code, business_type, period_start, period_end, status, created_at,"
                + " updated_at) VALUES (?, ?, 'parking', DATE '2026-03-01', DATE '2026-03-01', 'difference_found', now(), now())", parkingBatch(side), provider);
        jdbc.update("INSERT INTO integration_reconciliation_differences (id, batch_id, provider_code, business_type, external_business_id,"
                + " difference_type, internal_amount_cent, provider_amount_cent, difference_amount_cent, status, source_domain, provider_payload_json,"
                + " created_at, updated_at) VALUES (?, ?, ?, 'parking', ?, 'parking_payment_mismatch', 0, 100, 100, 'difference_found', 'thirdparty',"
                + " jsonb_build_object('project_id', ?::text), now(), now())", "irs_df_" + side + "_" + s, parkingBatch(side), provider, "park_" + side, project);
    }

    /** 挂甲（乙）的员工六个清单只见甲（乙）的，同一外部单号有两条回流时任务与差异仍各出一行；归不到综合体的不出。改前两边都出：断言红。 */
    @Test
    void projectStaffSeeOnlyTheirOwnComplex() throws Exception {
        SoftAssertions soft = new SoftAssertions();
        for (String side : List.of("a", "b")) {
            RequestPostProcessor who = web.staff("irs_" + side + "_" + s, "staff", project(side), null, VIEW);
            soft.assertThat(seen(who, SYNCS)).as("回流 " + side)
                    .containsExactlyInAnyOrder("food_" + side, "food_" + side, "ticket_" + side, "refund_" + side);
            soft.assertThat(seen(who, UNATTRIBUTED)).as("未归属回流 " + side).containsExactly("ticket_" + side);
            soft.assertThat(seen(who, RETRIES)).as("重试 " + side).containsExactly("food_" + side);
            soft.assertThat(seen(who, COMPENSATIONS)).as("补偿 " + side).containsExactly("refund_" + side);
            soft.assertThat(seen(who, DIFFERENCES)).as("差异 " + side).containsExactlyInAnyOrder("food_" + side, "park_" + side);
            soft.assertThat(ids(who, BATCHES)).as("批次 " + side).containsExactly(parkingBatch(side));
        }
        soft.assertAll();
    }

    /** 启用中的综合体都可触及的员工，另见归不到综合体的回流、对账批次、读取台账与视频锚点；已停用的乙综合体的仍不出。 */
    @Test
    void recordsWithoutComplexShowOnlyToStaffReachingEveryActiveComplex() throws Exception {
        RequestPostProcessor who = web.staff("irs_a_" + s, "staff", project("a"), null, VIEW);
        jdbc.update("INSERT INTO integration_read_ledger (id, ledger_type, provider_code, business_id, status, payload_json, created_at, updated_at)"
                + " VALUES (?, 'device', ?, 'dev', 'received', '{}'::jsonb, now(), now())", "irs_lg_" + s, provider);
        jdbc.update("INSERT INTO integration_video_anchors (id, point_id, event_time) VALUES (?, ?, now())", "irs_va_" + s, "irs_pt_" + s);
        jdbc.update("INSERT INTO integration_video_access_approvals (id, viewer_user_id, point_id, status, approved_by)"
                + " VALUES (?, ?, ?, 'approved', 'irs_boss')", "irs_ap_" + s, "irs_a_" + s, "irs_pt_" + s);
        String anchors = "/video-anchors?approval_ref=irs_ap_" + s;
        assertThat(ids(who, "/devices")).isEmpty();
        assertThat(items(who, anchors)).isEmpty();

        jdbc.update("UPDATE projects SET status = 'suspended' WHERE status = 'active' AND id <> ?", project("a"));

        assertThat(seen(who, UNATTRIBUTED)).containsExactlyInAnyOrder("ticket_a", "lost");
        assertThat(seen(who, RETRIES)).containsExactly("food_a");
        assertThat(ids(who, BATCHES)).containsExactlyInAnyOrder(batch, parkingBatch("a"));
        assertThat(ids(who, "/devices")).containsExactly("irs_lg_" + s);
        assertThat(items(who, anchors)).hasSize(1);
    }

    /** 商户账号只见本商户的回流与挂在其上的任务、差异；票、停车与没有商户的都不出。 */
    @Test
    void merchantAccountSeesOnlyItsOwnOrders() throws Exception {
        RequestPostProcessor who = web.staff("irs_m_" + s, "staff", project("a"), merchant("a"), VIEW);
        assertThat(seen(who, SYNCS)).containsExactly("food_a", "food_a");
        assertThat(seen(who, RETRIES)).containsExactly("food_a");
        assertThat(seen(who, DIFFERENCES)).containsExactly("food_a");
        for (String url : List.of(UNATTRIBUTED, COMPENSATIONS, BATCHES)) {
            assertThat(ids(who, url)).as(url).isEmpty();
        }
    }

    /** 平台管理员与最高权限不收窄；没有项目归属的员工 403。 */
    @Test
    void platformAdminAndMasterSeeAllWhileStaffWithoutProjectAreRefused() throws Exception {
        for (RequestPostProcessor who : List.of(web.staff("irs_p_" + s, "platform_admin", null, null, VIEW), web.master())) {
            assertThat(seen(who, SYNCS)).hasSize(9).contains("ticket_a", "ticket_b", "lost");
            assertThat(seen(who, DIFFERENCES)).containsExactlyInAnyOrder("food_a", "food_b", "park_a", "park_b");
            assertThat(ids(who, BATCHES)).containsExactlyInAnyOrder(batch, parkingBatch("a"), parkingBatch("b"));
        }
        RequestPostProcessor nowhere = web.staff("irs_n_" + s, "staff", null, null, VIEW);
        for (String url : List.of(SYNCS, UNATTRIBUTED, RETRIES, COMPENSATIONS, BATCHES, DIFFERENCES, "/devices", "/video-anchors")) {
            mvc.perform(get(BASE + url).with(nowhere)).andExpect(status().isForbidden())
                    .andExpect(jsonPath("$.detail_code").value("PROJECT_SCOPE_REQUIRED"));
        }
    }

    // ---------- 1211-R1 门店映射、回流单属于哪个综合体 ----------

    /** ENUM:257「营业额＝该商户当期在本综合体内……」：在几个综合体经营的商户，门店映射必须选它正在经营的综合体；只在一个综合体经营的自动取那个。 */
    @Test
    void theStoreMapOfAChainNamesTheComplex() throws Exception {
        String chain = chain();
        for (String wrong : new String[] {null, "irs_none_" + s}) {
            JsonNode refused = answer("/channel-store-maps", storeMap("chain_b", chain, wrong), 400);
            assertThat(refused.path("detail_code").asText()).isEqualTo("VALIDATION_FAILED");
            assertThat(refused.path("message").asText()).isEqualTo("这家商户在几个综合体经营的，请选这家门店所在的综合体；只能选它正在经营的");
        }
        assertThat(send("/channel-store-maps", storeMap("chain_b", chain, project("b"))).path("project_id").asText()).isEqualTo(project("b"));
        assertThat(send("/channel-store-maps", storeMap("store_a", merchant("a"), null)).path("project_id").asText()).isEqualTo(project("a"));
    }

    /** 一家商户的甲店、乙店各回流一单，各归各的综合体，重发不变；只管乙的员工看得到乙的映射和回流，看不到同一商户甲的。 */
    @Test
    void ordersOfAChainGoToTheComplexOfTheStore() throws Exception {
        String chain = chain();
        for (String side : List.of("a", "b", "a", "b")) {
            send("/channel-store-maps", storeMap("chain_" + side, chain, project(side)));
            sync("catering", "order", "chain_" + side, null, Map.of("external_store_id", "chain_" + side));
            assertThat(attribution("chain_" + side)).containsExactly(chain + "|" + project(side));
        }
        RequestPostProcessor who = web.staff("irs_cb_" + s, "staff", project("b"), null, "integration.order_sync.view", "integration.channel_store_map.view");
        assertThat(mine(who, "/channel-store-maps", "external_store_id")).containsExactlyInAnyOrder("store_b", "chain_b");
        assertThat(seen(who, SYNCS)).contains("chain_b").doesNotContain("chain_a");
    }

    /** 只带商户号、定不出是哪个综合体的整行按未归属；补了映射再带门店号重跑，商户与综合体一起补上，首次落库时间不变。 */
    @Test
    void anOrderThatNamesNoComplexStaysUnattributedUntilTheStoreIsMapped() throws Exception {
        String chain = chain();
        Map<String, Object> order = new HashMap<>(Map.of("business_type", "catering", "sync_type", "order", "external_business_id", "chain_x",
                "status", "synced", "amount_cent", 5000, "currency", "CNY", "channel", "meituan", "merchant_id", chain));
        send(SYNCS, order);
        assertThat(attribution("chain_x")).containsExactly("-|-");
        jdbc.update("UPDATE integration_order_syncs SET created_at = '2026-03-01 12:00:00+08' WHERE provider_code = ? AND external_business_id = 'chain_x'", provider);

        send("/channel-store-maps", storeMap("chain_b", chain, project("b")));
        order.put("provider_payload", Map.of("external_store_id", "chain_b"));
        send(SYNCS, order);

        assertThat(attribution("chain_x")).containsExactly(chain + "|" + project("b"));
        assertThat(jdbc.queryForObject("SELECT created_at = '2026-03-01 12:00:00+08' FROM integration_order_syncs WHERE provider_code = ?"
                + " AND external_business_id = 'chain_x'", Boolean.class, provider)).isTrue();
        order.putAll(Map.of("external_business_id", "single", "merchant_id", merchant("a"), "provider_payload", Map.of()));
        send(SYNCS, order);
        assertThat(attribution("single")).as("只在一个综合体经营的，只带商户号也定得出").containsExactly(merchant("a") + "|" + project("a"));
    }

    /**
     * 商户主项目甲，在乙签了生效合同、没补加经营项目：也算在两个综合体经营，乙的门店能登记，乙店的营业额不会算到甲合同里。
     * 改前只认甲：乙的门店登记不了，乙店 20 万元全归甲。
     */
    @Test
    void aShopSignedInAnotherComplexCountsAsTradingThere() throws Exception {
        String merchant = merchant("a");
        String contract = "irs_c_" + s;
        jdbc.update("INSERT INTO contracts (id, merchant_id, contract_subject_id, settlement_subject_id, effective_date, expiry_date, lifecycle_status,"
                + " project_id, created_at, updated_at) VALUES (?, ?, 'irs_subj', 'irs_subj', DATE '2026-01-01', DATE '2099-12-31', 'effective', ?,"
                + " now(), now())", contract, merchant, project("b"));
        reflow("order", "signed_b", null, 20_000_000, merchant, null);
        assertThat(attribution("signed_b")).containsExactly("-|-");
        assertThat(turnover(merchant, "a")).as("甲只有种子里那单 50 元").isEqualTo(5_000L);

        answer("/channel-store-maps", storeMap("signed_store_b", merchant, null), 400);
        send("/channel-store-maps", storeMap("signed_store_b", merchant, project("b")));
        reflow("order", "signed_b", null, 20_000_000, merchant, "signed_store_b");

        assertThat(attribution("signed_b")).containsExactly(merchant + "|" + project("b"));
        assertThat(turnover(merchant, "b")).isEqualTo(20_000_000L);

        jdbc.update("UPDATE contracts SET lifecycle_status = 'terminated' WHERE id = ?", contract);
        reflow("refund", "signed_b_back", "signed_b", 5_000_000, merchant, null);
        reflow("order", "signed_b_last", null, 100_000, merchant, "signed_store_b");
        assertThat(attribution("signed_b_back")).as("乙合同终止后才退的，仍归原单的乙店").containsExactly(merchant + "|" + project("b"));
        assertThat(attribution("signed_b_last")).as("乙合同终止后才到的最后一单，带着乙店的门店号，不归到甲").containsExactly(merchant + "|" + project("b"));
    }

    /**
     * 渠道退款只带商户号和原单号的，跟着所退原单归：甲店美团单 10,000 元退 2,000 元，甲的营业额是 8,000 元。改前退款没有归属，按 10,000 元算。
     */
    @Test
    void aRefundGoesToTheComplexOfItsOrder() throws Exception {
        String chain = chain();
        send("/channel-store-maps", storeMap("chain_a", chain, project("a")));
        reflow("order", "big", null, 1_000_000, chain, "chain_a");
        reflow("refund", "big_back", "big", 200_000, chain, null);

        assertThat(attribution("big_back")).containsExactly(chain + "|" + project("a"));
        assertThat(turnover(chain, "a")).isEqualTo(800_000L);
    }

    /** 原单还没归属时退款也不归；原单补了映射重跑，或映射改对后重跑，退款跟着一起归过去。退款先到、原单后到的一样。 */
    @Test
    void aRefundFollowsWhenItsOrderIsAttributedLater() throws Exception {
        String chain = chain();
        reflow("refund", "late_back", "late", 200_000, chain, null);
        reflow("order", "late", null, 1_000_000, chain, "chain_b");
        assertThat(attribution("late_back")).containsExactly("-|-");

        for (String side : List.of("b", "a")) {
            send("/channel-store-maps", storeMap("chain_b", chain, project(side)));
            reflow("order", "late", null, 1_000_000, chain, "chain_b");

            assertThat(attribution("late_back")).containsExactly(chain + "|" + project(side));
            assertThat(turnover(chain, side)).isEqualTo(800_000L);
        }
        assertThat(turnover(chain, "b")).isZero();
    }

    /** 自带商户号的餐饮回流；store 空＝没带渠道门店号。 */
    private void reflow(String syncType, String externalId, String originalId, long cent, String merchant, String store) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("business_type", "catering", "sync_type", syncType, "external_business_id", externalId,
                "status", "synced", "amount_cent", cent, "currency", "CNY", "channel", "meituan", "merchant_id", merchant,
                "provider_payload", store == null ? Map.of() : Map.of("external_store_id", store)));
        body.put("original_external_business_id", originalId);
        send(SYNCS, body);
    }

    /** 这家商户在这个综合体的合同按抽成计的回流营业额（分）。 */
    private long turnover(String merchant, String side) {
        Instant now = Instant.now();
        return finance.listMerchantReflowTurnoverRows(merchant, project(side), now.minus(Duration.ofDays(1)), now.plus(Duration.ofDays(1))).stream()
                .mapToLong(FinanceRepository.TurnoverSourceRow::amountCent).sum();
    }

    /** 主项目甲、另在乙经营的餐饮商户。 */
    private String chain() {
        String chain = "irs_chain_" + s;
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, '两处经营的连锁店', 'catering', ?, 'active', now(), now())", chain, project("a"));
        jdbc.update("INSERT INTO merchant_projects (merchant_id, project_id) VALUES (?, ?)", chain, project("b"));
        return chain;
    }

    private Map<String, Object> storeMap(String store, String merchant, String project) {
        Map<String, Object> body = new HashMap<>(Map.of("channel", "meituan", "external_store_id", store, "merchant_id", merchant));
        body.put("project_id", project);
        return body;
    }

    /** 本用例某个外部单号落库的「商户|综合体」，每行一条。 */
    private List<String> attribution(String externalId) {
        return jdbc.queryForList("SELECT COALESCE(merchant_id, '-') || '|' || COALESCE(project_id, '-') FROM integration_order_syncs"
                + " WHERE provider_code = ? AND external_business_id = ?", String.class, provider, externalId);
    }

    private String project(String side) {
        return "irs_p_" + side + "_" + s;
    }

    private String merchant(String side) {
        return "irs_m_" + side + "_" + s;
    }

    private String parkingBatch(String side) {
        return "irs_pb_" + side + "_" + s;
    }

    private void sync(String businessType, String syncType, String externalId, String originalId, Map<String, Object> payload) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("business_type", businessType, "sync_type", syncType, "external_business_id", externalId,
                "status", "synced", "amount_cent", 5000, "currency", "CNY", "channel", "meituan", "provider_payload", payload));
        body.put("original_external_business_id", originalId);
        send(SYNCS, body);
    }

    private void task(String url, String businessType, String externalId) throws Exception {
        send(url, Map.of("task_type", "order_sync", "business_type", businessType, "external_business_id", externalId, "status", "open"));
    }

    private JsonNode send(String url, Map<String, Object> fields) throws Exception {
        return answer(url, fields, 200).path("data");
    }

    private JsonNode answer(String url, Map<String, Object> fields, int status) throws Exception {
        Map<String, Object> body = new HashMap<>(fields);
        body.put("provider_code", provider);
        body.put("idempotency_key", "irs-" + (++seq) + "-" + s);
        return json.readTree(mvc.perform(post(BASE + url).with(integrator).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsBytes(body)))
                .andExpect(status().is(status)).andReturn().getResponse().getContentAsByteArray());
    }

    private List<JsonNode> items(RequestPostProcessor who, String url) throws Exception {
        List<JsonNode> rows = new ArrayList<>();
        json.readTree(mvc.perform(get(BASE + url).with(who)).andExpect(status().isOk()).andReturn().getResponse().getContentAsByteArray())
                .path("data").path("items").forEach(rows::add);
        return rows;
    }

    /** 本用例造的那几条的某个字段（清单不分用例，按合作方编号认）。 */
    private List<String> mine(RequestPostProcessor who, String url, String field) throws Exception {
        return items(who, url).stream().filter(row -> provider.equals(row.path("provider_code").asText())).map(row -> row.path(field).asText()).toList();
    }

    private List<String> seen(RequestPostProcessor who, String url) throws Exception {
        return mine(who, url, "external_business_id");
    }

    private List<String> ids(RequestPostProcessor who, String url) throws Exception {
        return mine(who, url, "id");
    }
}
