package com.complex.platform.settlement;

// 文件版本：V0.04

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.TemporaryGrant;
import com.complex.platform.analytics.LocalLlmClient;
import com.complex.platform.analytics.LocalLlmJson;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.crypto.PiiCipher;
import com.complex.platform.inventory.InventoryRepository;
import com.complex.platform.inventory.StockMovementRecord;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Function;
import java.util.stream.IntStream;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 第 888 条 888-R2、888-R4（BSM:1634「由本地 AI 先做一遍预处理、给出建议值和理由……建议值与现有值并排显示，由人工逐条确认或修改，全部确认后才能提交……
 * AI 的结果未经人工复核不生效，提交后仍按该事项原有的审批执行……AI 不可用时，照常由人工填写」；第 888 条①「按进货价、同类商品、上一版价格给建议价和理由」；
 * BSM:1672 查看与修改分别授权、不得跨项目引用；ENUM:235 成本价查看单独授权；规矩 41 要货签收价当到货价；PGM:662 单次授权只有真正执行才扣）。
 *
 * <p>prod 档：真实网页登录、真实授权链、真库；模型用假客户端，不连本机模型服务。除单次授权一条外随测试事务回滚。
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
class InternalPricePrefillProdHttpTests {

    private static final String BASE = "/api/v1/ai-prefill/batches";
    private static final String CONFIG = "/api/v1/settlement/config";
    private static final String VIEW = "bar.internal_settlement_price.view";
    private static final String SUBMIT = InternalPriceScope.SUBMIT;
    private static final String COST = "inventory.cost.view";
    private static final String AUDIT = "audit.operation_log.view";
    private static final String ENT = "be_ent_platform";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @MockitoBean private LocalLlmClient model;
    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private PiiCipher piiCipher;
    @Autowired private InventoryRepository inventory;
    @Autowired private AccessRepository access;

    private final String s = String.valueOf(System.nanoTime());
    private final String from = LocalDate.now(LocalZone.ID).plusDays(30).toString();
    private final String project = "prj_aip_a_" + s;
    private final String otherProject = "prj_aip_b_" + s;
    private final String bar = "mer_aip_a_" + s;
    private final String otherBar = "mer_aip_b_" + s;
    private final String target = "merchant:" + bar;
    private final List<String> prompts = new ArrayList<>();
    private final List<Boolean> inTransaction = new ArrayList<>();
    /** 按提示词里的条目回话；默认每条建议 12.34 元。 */
    private Function<List<JsonNode>, LocalLlmJson> reply = entries -> answers(entries, no -> "12.34");
    private WebLoginFixture web;
    private int seq;

    @BeforeEach
    void seed() {
        for (String id : List.of(project, otherProject)) {
            jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at)"
                    + " VALUES (?, 'complex', ?, 'active', now(), now())", id, "预填综合体" + (id.equals(project) ? "甲" : "乙") + s);
        }
        merchant(bar, "星河酒吧" + s, project);
        merchant(otherBar, "月湾酒吧" + s, otherProject);
        web = new WebLoginFixture(mockMvc, jdbc);
        given(model.available()).willReturn(true);
        given(model.suggestJson(any(), any())).willAnswer(call -> {
            prompts.add(call.getArgument(1));
            inTransaction.add(TransactionSynchronizationManager.isActualTransactionActive());
            List<JsonNode> entries = new ArrayList<>();
            json.readTree(prompts.getLast()).path("条目").forEach(entries::add);
            return reply.apply(entries);
        });
    }

    /** 全程：建批→取建议（5 条一次）→逐条确认→提交→原接口落草案→回报→完成；草案不生效，本人不能转正，域主管公司的人能批；操作日志里没有价格。 */
    @Test
    void confirmedSuggestionsBecomeDraftsThatStillNeedTheUsualApproval() throws Exception {
        List<String> items = IntStream.rangeClosed(1, 25).mapToObj(i -> item(bar, "烈酒" + i, "spirit", 1_000L + i)).toList();
        RequestPostProcessor clerk = clerk(VIEW, SUBMIT);
        assertThat(current(clerk).path("can_start").asBoolean()).isTrue();

        JsonNode batch = create(clerk, items);
        String id = batch.path("id").asText();
        assertThat(batch.path("pending_count").asInt()).isEqualTo(25);
        batch = suggestAll(clerk, id);
        assertThat(prompts).hasSize(5);
        assertThat(batch.path("rows")).allSatisfy(row -> {
            assertThat(row.path("suggest_status").asText()).isEqualTo("suggested");
            assertThat(field(row, "price_cent").path("suggested").asLong()).isEqualTo(1_234L);
            assertThat(field(row, "price_cent").path("value").asLong()).isEqualTo(1_234L);
            assertThat(row.path("reason").asText()).isEqualTo("比上一版略高");
        });
        assertThat(field(batch.path("rows").get(0), "price_cent").path("current").asLong()).isEqualTo(1_001L);
        assertThat(field(batch.path("rows").get(0), "category").path("current").asText()).as("给人看的品类写中文").isEqualTo("烈酒");
        assertThat(field(batch.path("rows").get(0), "category").path("value").asText()).as("提交仍用原来的品类码").isEqualTo("spirit");

        for (int no = 1; no <= 24; no++) {
            decide(clerk, id, no, "accept", no == 2 ? Map.of("price_cent", 1_500) : no == 3 ? Map.of("price_cent", 1_003) : Map.of())
                    .andExpect(status().isOk()).andExpect(jsonPath("$.data.decision").value("accept"))
                    .andExpect(jsonPath("$.data.unchanged").value(no == 3));
        }
        call(clerk, id + "/submit", null).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("AI_PREFILL_UNCONFIRMED"))
                .andExpect(jsonPath("$.message").value("还有 1 条没确认，全部确认后才能提交"));
        decide(clerk, id, 25, "skip", null).andExpect(status().isOk());
        batch = data(call(clerk, id + "/submit", null).andExpect(status().isOk()));
        assertThat(batch.path("status").asText()).isEqualTo("submitting");

        int submitted = 0;
        for (JsonNode row : batch.path("rows")) {
            if ("accept".equals(row.path("decision").asText()) && !row.path("unchanged").asBoolean()) {
                batch = submitRow(clerk, id, row);
                submitted++;
            }
        }
        assertThat(submitted).isEqualTo(23);
        assertThat(batch.path("status").asText()).isEqualTo("done");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM internal_price_catalog WHERE merchant_id = ? AND is_draft", Integer.class, bar)).isEqualTo(23);
        assertThat(jdbc.queryForObject("SELECT price_cent FROM internal_price_catalog WHERE item_code = ? AND NOT is_draft", Long.class, items.get(0)))
                .as("未经审批不生效").isEqualTo(1_001L);

        String draft = jdbc.queryForObject("SELECT id FROM internal_price_catalog WHERE item_code = ? AND is_draft", String.class, items.get(0));
        mockMvc.perform(post(CONFIG + "/internal_price_item/" + draft + "/activate").with(clerk)).andExpect(status().isForbidden());
        RequestPostProcessor approver = web.staff("usr_aip_ent_" + s, "staff", ENT, null, "settlement.config.manage");
        mockMvc.perform(post(CONFIG + "/internal_price_item/" + draft + "/activate").with(approver)).andExpect(status().isOk());

        List<Map<String, Object>> events = jdbc.queryForList("SELECT event_name, metadata::text AS detail FROM audit_events"
                + " WHERE business_type = 'ai_prefill_batch' AND business_id = ? ORDER BY occurred_at", id);
        assertThat(events).extracting(e -> e.get("event_name")).containsExactly("ai_prefill.batch.created", "ai_prefill.batch.confirmed");
        assertThat((String) events.get(1).get("detail")).contains("\"as_suggested_count\": 22", "\"changed_count\": 2", "\"skipped_count\": 1")
                .doesNotContain("1234", "12.34", "1500", "price_cent");
    }

    /** 十条里负数、三位小数、文字、0 元、漏答各一条：只有这五条没有建议；再试一次能补上，已确认的不动。 */
    @Test
    void badAnswersOnlyLoseTheirOwnSuggestion() throws Exception {
        List<String> items = IntStream.rangeClosed(1, 10).mapToObj(i -> item(bar, "啤酒" + i, "beer", 900L)).toList();
        reply = entries -> prompts.size() == 1 ? answers(entries, no -> switch (no) {
            case 1 -> "-3";
            case 2 -> "12.345";
            case 3 -> "\"十二元\"";
            case 4 -> "0";
            default -> null;
        }) : answers(entries, no -> "8");
        RequestPostProcessor clerk = clerk(VIEW, SUBMIT);
        String id = create(clerk, items).path("id").asText();
        assertThat(statuses(suggestAll(clerk, id))).containsExactly("none", "none", "none", "none", "none", "suggested", "suggested", "suggested",
                "suggested", "suggested");
        decide(clerk, id, 1, "accept", Map.of("price_cent", 0)).andExpect(status().isOk());

        JsonNode retried = data(call(clerk, id + "/suggest", "{\"retry_missing\":true}").andExpect(status().isOk()));
        assertThat(statuses(retried)).containsExactly("none", "suggested", "suggested", "suggested", "suggested", "suggested", "suggested", "suggested",
                "suggested", "suggested");
        assertThat(field(retried.path("rows").get(0), "price_cent").path("value").asLong()).as("人可以自己填 0 元").isZero();
    }

    /** 第 1139 条（PGM:743「切换日期由后台配置（业务参数，按综合体统一可配，须同时配置上下限）」）：生效起始日期超出本综合体范围的，发起时就 400，与原录入接口同一句。 */
    @Test
    void dateOutsideTheProjectRangeIsRefused() throws Exception {
        String item = item(bar, "烈酒一", "spirit", 900L);
        jdbc.update("INSERT INTO settlement_effective_date_ranges (id, project_id, earliest_days, latest_days, effective_from, is_draft)"
                + " VALUES (?, ?, 0, 10, DATE '2020-01-01', FALSE)", "sedr_aip_" + s, project);
        createRaw(clerk(VIEW, SUBMIT), target, List.of(item), List.of()).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail_code").value("VALIDATION_FAILED"))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith("生效起始日期只能填 ")));
    }

    /** 一次多于两条就超时的慢模型：自动减半，最后每条都有建议。 */
    @Test
    void slowModelIsAskedInSmallerPieces() throws Exception {
        List<String> items = IntStream.rangeClosed(1, 7).mapToObj(i -> item(bar, "葡萄酒" + i, "wine", 900L)).toList();
        reply = entries -> entries.size() > 2 ? LocalLlmJson.unavailable("timeout", "假模型") : answers(entries, no -> "9.5");
        RequestPostProcessor clerk = clerk(VIEW, SUBMIT);
        String id = create(clerk, items).path("id").asText();
        assertThat(statuses(suggestAll(clerk, id))).containsOnly("suggested").hasSize(7);
    }

    /** 连不上模型：第一次就停，整批不报错，全部可以手填；失败留痕一条。 */
    @Test
    void unreachableModelLeavesEveryRowForHandFilling() throws Exception {
        List<String> items = IntStream.rangeClosed(1, 7).mapToObj(i -> item(bar, "鸡尾酒" + i, "cocktail", 900L)).toList();
        reply = entries -> LocalLlmJson.unavailable("connect_failed", "假模型");
        RequestPostProcessor clerk = clerk(VIEW, SUBMIT);
        String id = create(clerk, items).path("id").asText();
        JsonNode batch = data(call(clerk, id + "/suggest", null).andExpect(status().isOk()));
        assertThat(batch.path("pending_count").asInt()).isZero();
        assertThat(statuses(batch)).containsOnly("none");
        assertThat(prompts).hasSize(1);
        decide(clerk, id, 1, "accept", Map.of("price_cent", 1_100)).andExpect(status().isOk());
        assertThat(jdbc.queryForList("SELECT event_result FROM audit_events WHERE event_name = 'ai_prefill.failed' AND business_id = ?", String.class, id))
                .containsExactly("failure");
    }

    /** AI 没开：不能发起，原因写清；原录入接口照常能用。 */
    @Test
    void disabledModelOnlyBlocksThePrefill() throws Exception {
        String item = item(bar, "软饮一", "soft_drink", 900L);
        given(model.available()).willReturn(false);
        RequestPostProcessor clerk = clerk(VIEW, SUBMIT);
        JsonNode current = current(clerk);
        assertThat(current.path("ai_enabled").asBoolean()).isFalse();
        assertThat(current.path("can_start").asBoolean()).isFalse();
        assertThat(current.path("cannot_start_reason").asText()).isEqualTo("本机 AI 没开，请照常手填");
        createRaw(clerk, target, List.of(item), List.of()).andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail_code").value("AI_PREFILL_DISABLED"));
        save(clerk, Map.of("idempotency_key", "手填" + s, "item_code", item, "merchant_id", bar, "category", "soft_drink", "item_name", "软饮一",
                "price_cent", 950, "effective_from", from)).andExpect(status().isOk());
    }

    /** 关掉再开：重新登录后还是那一批，确认过的还在、次序不变；改回未确认后又要重新确认；再点发起也回到这一批。 */
    @Test
    void reopeningContinuesTheSameBatch() throws Exception {
        List<String> items = List.of(item(bar, "茶饮一", "tea", 900L), item(bar, "茶饮二", "tea", 800L));
        RequestPostProcessor clerk = clerk(VIEW, SUBMIT);
        String id = create(clerk, items).path("id").asText();
        decide(clerk, id, 1, "accept", Map.of("price_cent", 990)).andExpect(status().isOk());

        RequestPostProcessor again = clerk(VIEW, SUBMIT);
        JsonNode batch = current(again).path("batch");
        assertThat(batch.path("id").asText()).isEqualTo(id);
        assertThat(batch.path("rows")).extracting(row -> row.path("title").asText()).containsExactly("茶饮一" + s, "茶饮二" + s);
        assertThat(batch.path("rows").get(0).path("decision").asText()).isEqualTo("accept");
        assertThat(field(batch.path("rows").get(0), "price_cent").path("value").asLong()).isEqualTo(990);
        assertThat(batch.path("rows").get(1).path("decision").isNull()).isTrue();
        assertThat(create(again, items).path("id").asText()).isEqualTo(id);

        decide(again, id, 1, null, null).andExpect(status().isOk()).andExpect(jsonPath("$.data.decision").isEmpty());
        call(again, id + "/abandon", null).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("abandoned"));
        decide(again, id, 1, "skip", null).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("AI_PREFILL_BATCH_CLOSED"));
        // 另一个窗口还在循环取建议：告诉它这批结束了，不能让它一直空取。
        call(again, id + "/suggest", null).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("AI_PREFILL_BATCH_CLOSED"));
        assertThat(current(again).path("batch").isNull()).isTrue();
    }

    /** 能看批次的只有本人，和持操作日志查看权、又有价格查看权、且留痕在他范围内的人；没有进货价查看权的看不到理由。 */
    @Test
    void onlyTheOwnerOrAnAuditorWithPriceViewInReachCanReadABatch() throws Exception {
        RequestPostProcessor clerk = clerk(VIEW, SUBMIT);
        profile("usr_aip_clerk_" + s, project, "预填员工");
        String id = create(clerk, List.of(item(bar, "调饮一", "mixer", 900L))).path("id").asText();
        suggestAll(clerk, id);

        read(web.staff("usr_aip_mate_" + s, "staff", project, bar, VIEW, SUBMIT), id).andExpect(status().isForbidden())
                .andExpect(jsonPath("$.detail_code").value("AI_PREFILL_OWNER_ONLY"));
        read(web.staff("usr_aip_noprice_" + s, "staff", project, bar, AUDIT), id).andExpect(status().isForbidden());
        read(web.staff("usr_aip_otherbar_" + s, "staff", otherProject, otherBar, AUDIT, VIEW), id).andExpect(status().isForbidden());
        read(auditor("甲综合体稽核", project, AUDIT, VIEW), id).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows[0].reason").value("没有进货价查看权限，不显示理由"))
                .andExpect(jsonPath("$.data.owner_name").value("预填员工（usr_aip_clerk_" + s + "）"))
                .andExpect(jsonPath("$.data.options").isEmpty()).andExpect(jsonPath("$.data.input").isEmpty())
                .andExpect(jsonPath("$.data.missing_count").value(0));
        read(auditor("甲综合体稽核二", project, AUDIT, VIEW, COST), id).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.rows[0].reason").value("比上一版略高"));
        read(auditor("乙综合体稽核", otherProject, AUDIT, VIEW), id).andExpect(status().isForbidden());
        read(web.master(), id).andExpect(status().isOk());
        read(clerk, UUID.randomUUID().toString()).andExpect(status().isNotFound());
    }

    /** 只有提交码没有价格查看码、只有查看码没有提交码、别家商户：都不能发起，原因是中文、不带英文权限码。 */
    @Test
    void startingNeedsBothViewAndSubmitOnTheOwnProvider() throws Exception {
        String item = item(bar, "小吃一", "snack", 900L);
        RequestPostProcessor submitOnly = web.staff("usr_aip_sub_" + s, "staff", project, bar, SUBMIT);
        RequestPostProcessor viewOnly = web.staff("usr_aip_view_" + s, "staff", project, bar, VIEW);
        RequestPostProcessor neighbour = web.staff("usr_aip_nb_" + s, "staff", otherProject, otherBar, VIEW, SUBMIT);
        for (RequestPostProcessor who : List.of(submitOnly, viewOnly, neighbour)) {
            JsonNode current = current(who);
            assertThat(current.path("can_start").asBoolean()).isFalse();
            assertThat(current.path("cannot_start_reason").asText()).isNotBlank().doesNotContainPattern("[A-Za-z]");
            assertThat(current.path("batch").isNull()).isTrue();
            createRaw(who, target, List.of(item), List.of()).andExpect(status().isForbidden());
        }
        assertThat(prompts).isEmpty();
    }

    /** 有进货价查看权的才把进货成本送给模型：按最近一次到货价乘件数，按杯卖的再按出酒量折算；要货签收的货取签收价，和采购入库取较新的一笔。 */
    @Test
    void costReachesTheModelOnlyWithCostPermission() throws Exception {
        String bottle = item(bar, "整瓶酒", "spirit", 9_000L);
        jdbc.update("UPDATE internal_price_catalog SET pack_quantity = 2 WHERE item_code = ?", bottle);
        String glass = item(bar, "单杯酒", "spirit", 900L);
        String requisitioned = item(bar, "要货酒", "spirit", 900L);
        Instant t0 = Instant.now().minusSeconds(600);
        String bottleStock = stock(bottle, null, null);
        arrival(bottleStock, "inbound", "purchase_request", 8_050L, t0);
        arrival(stock(glass, 50, 700), "inbound", "purchase_request", 10_000L, t0);
        String requisitionStock = stock(requisitioned, null, null);
        arrival(requisitionStock, "inbound", "purchase_request", 7_000L, t0);
        arrival(requisitionStock, "transfer", "inventory_transfer", 6_600L, t0.plusSeconds(60));
        List<String> items = List.of(bottle, glass, requisitioned);

        RequestPostProcessor plain = clerk(VIEW, SUBMIT);
        suggestAll(plain, create(plain, items).path("id").asText());
        assertThat(prompts.getLast()).doesNotContain("进货成本", "161.00", "66.00");

        RequestPostProcessor buyer = web.staff("usr_aip_buyer_" + s, "staff", project, bar, VIEW, SUBMIT, COST);
        String id = data(createRaw(buyer, target, items, List.of(Map.of("category", "spirit", "item_name", "整瓶酒物料" + s, "pack_quantity", 3)))
                .andExpect(status().isOk())).path("id").asText();
        suggestAll(buyer, id);
        assertThat(json.readTree(prompts.getLast()).path("条目")).extracting(entry -> entry.path("每份进货成本（元）").asDouble())
                .containsExactly(161.0, 7.14, 66.0, 241.5);
    }

    /** 不送商户名称与编号、条目编码、别家条目；名称里的个人信息先隐去；同类参考只取本提供方同品类。 */
    @Test
    void theModelNeverSeesIdentitiesOrOtherProviders() throws Exception {
        String foreign = item(otherBar, "别家烈酒", "spirit", 5_555L);
        String mine = item(bar, "星河酒吧" + s + "招牌酒 联系人 张三 13800000000", "spirit", 900L);
        item(bar, "同类烈酒", "spirit", 1_800L);
        item(bar, "不同类啤酒", "beer", 700L);
        RequestPostProcessor clerk = clerk(VIEW, SUBMIT);
        createRaw(clerk, target, List.of(mine, foreign), List.of()).andExpect(status().isForbidden());
        suggestAll(clerk, create(clerk, List.of(mine)).path("id").asText());

        assertThat(prompts.getLast()).contains("招牌酒", "同类烈酒", "18.00", "烈酒", "酒吧")
                .doesNotContain("星河酒吧", bar, mine, project, "张三", "13800000000", "别家烈酒", "55.55", "不同类啤酒");
    }

    /** 新条目可以自己填品类、名称、件数，提交后落成新条目；早于营业日的生效日期、负价、空价当场拦下；另一条目的结果编号对不上不收。 */
    @Test
    void newItemsAreValidatedAndReported() throws Exception {
        String existing = item(bar, "老条目", "tea", 700L);
        RequestPostProcessor clerk = clerk(VIEW, SUBMIT);
        createRaw(clerk, target, List.of(), List.of()).andExpect(status().isBadRequest());
        createRaw(clerk, target, IntStream.rangeClosed(1, 501).mapToObj(i -> "条目" + i).toList(), List.of()).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("一批最多 500 条，这次有 501 条，请分批做"));
        String id = data(createRaw(clerk, target, List.of(), List.of(Map.of("category", "tea", "item_name", "新茶" + s))).andExpect(status().isOk()))
                .path("id").asText();
        decide(clerk, id, 1, "accept", Map.of()).andExpect(status().isBadRequest());
        decide(clerk, id, 1, "accept", Map.of("price_cent", -1)).andExpect(status().isBadRequest());
        decide(clerk, id, 1, "accept", Map.of("price_cent", 600, "effective_from", "2026-01-01")).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("生效起始日期不得早于今天（按营业日）"));
        decide(clerk, id, 1, "accept", Map.of("price_cent", 600, "pack_quantity", 4)).andExpect(status().isOk());
        JsonNode row = data(call(clerk, id + "/submit", null).andExpect(status().isOk())).path("rows").get(0);
        assertThat(row.path("object_id").isNull()).isTrue();
        String foreign = item(otherBar, "别家茶", "tea", 700L);
        report(clerk, id, "1", foreign).andExpect(status().isBadRequest());
        JsonNode done = submitRow(clerk, id, row);
        assertThat(done.path("status").asText()).isEqualTo("done");
        String created = done.path("rows").get(0).path("result_id").asText();
        assertThat(jdbc.queryForMap("SELECT item_name, pack_quantity, price_cent, is_draft FROM internal_price_catalog WHERE item_code = ?", created))
                .containsEntry("item_name", "新茶" + s).containsEntry("pack_quantity", 4).containsEntry("price_cent", 600L).containsEntry("is_draft", true);
        report(clerk, id, "1", created).andExpect(status().isOk());
        report(clerk, id, "1", existing).andExpect(status().isConflict());
    }

    /** 确认之后别人改了现有值：提交 409，只有那一条退回未确认并带出新的现有值。 */
    @Test
    void changedCurrentValueSendsOnlyThatRowBack() throws Exception {
        List<String> items = List.of(item(bar, "变价酒", "wine", 900L), item(bar, "没变酒", "wine", 900L));
        RequestPostProcessor clerk = clerk(VIEW, SUBMIT);
        String id = create(clerk, items).path("id").asText();
        decide(clerk, id, 1, "accept", Map.of("price_cent", 1_100)).andExpect(status().isOk());
        decide(clerk, id, 2, "accept", Map.of("price_cent", 1_100)).andExpect(status().isOk());
        jdbc.update("UPDATE internal_price_catalog SET price_cent = 950 WHERE item_code = ?", items.get(0));

        call(clerk, id + "/submit", null).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("AI_PREFILL_CURRENT_CHANGED"));
        JsonNode rows = data(read(clerk, id).andExpect(status().isOk())).path("rows");
        assertThat(rows.get(0).path("decision").isNull()).isTrue();
        assertThat(field(rows.get(0), "price_cent").path("current").asLong()).isEqualTo(950);
        assertThat(field(rows.get(0), "price_cent").path("value").asLong()).as("人填的值留着").isEqualTo(1_100);
        assertThat(rows.get(1).path("decision").asText()).isEqualTo("accept");

        // 已有待批草案的写明提交会替换它；价格与现有值相同也照样提交。
        save(web.staff("usr_aip_mate_" + s, "staff", project, bar, SUBMIT), Map.of("idempotency_key", "同事" + s, "item_code", items.get(1),
                "merchant_id", bar, "category", "wine", "item_name", "没变酒" + s, "price_cent", 1_300, "effective_from", from)).andExpect(status().isOk());
        decide(clerk, id, 1, "accept", Map.of()).andExpect(status().isOk());
        call(clerk, id + "/submit", null).andExpect(status().isConflict());
        JsonNode second = data(read(clerk, id)).path("rows").get(1);
        assertThat(second.path("notice").asText()).isEqualTo("已有待批草案 13.00 元，提交会替换这份草案");
        decide(clerk, id, 2, "accept", Map.of("price_cent", 900)).andExpect(status().isOk()).andExpect(jsonPath("$.data.unchanged").value(false));
        call(clerk, id + "/submit", null).andExpect(status().isOk());
    }

    /** 交到一半停在提交中，之后再点提交：剩下那条期间被同事另存了草案，先退回让人重看，不悄悄盖掉；已交的不动，重看后接着交完。 */
    @Test
    void halfSubmittedBatchIsReadAgainBeforeTheRestGoesOut() throws Exception {
        List<String> items = List.of(item(bar, "先交酒", "wine", 900L), item(bar, "没交酒", "wine", 900L));
        RequestPostProcessor clerk = clerk(VIEW, SUBMIT);
        String id = create(clerk, items).path("id").asText();
        decide(clerk, id, 1, "accept", Map.of("price_cent", 1_100)).andExpect(status().isOk());
        decide(clerk, id, 2, "accept", Map.of("price_cent", 1_100)).andExpect(status().isOk());
        submitRow(clerk, id, data(call(clerk, id + "/submit", null).andExpect(status().isOk())).path("rows").get(0));
        save(web.staff("usr_aip_mate_" + s, "staff", project, bar, SUBMIT), Map.of("idempotency_key", "同事" + s, "item_code", items.get(1),
                "merchant_id", bar, "category", "wine", "item_name", "没交酒" + s, "price_cent", 1_300, "effective_from", from)).andExpect(status().isOk());

        call(clerk, id + "/submit", null).andExpect(status().isConflict()).andExpect(jsonPath("$.detail_code").value("AI_PREFILL_CURRENT_CHANGED"));
        JsonNode batch = data(read(clerk, id));
        assertThat(batch.path("status").asText()).isEqualTo("reviewing");
        assertThat(batch.path("rows").get(0).path("result_id").asText()).as("已交的不动").isEqualTo(items.get(0));
        assertThat(batch.path("rows").get(1).path("decision").isNull()).isTrue();
        assertThat(batch.path("rows").get(1).path("notice").asText()).isEqualTo("已有待批草案 13.00 元，提交会替换这份草案");

        decide(clerk, id, 2, "accept", Map.of()).andExpect(status().isOk());
        JsonNode again = data(call(clerk, id + "/submit", null).andExpect(status().isOk()));
        assertThat(submitRow(clerk, id, again.path("rows").get(1)).path("status").asText()).isEqualTo("done");
    }

    /**
     * 录入已保存、回报没到（最高权限提交即批准，草案已不是草案）：同一编号再存，返回第一次的条目编码，不报重复、不另建；隔了几天、
     * 填的生效日期已过也一样（PGM:303「同一次操作重复提交时，返回第一次的结果」）。
     */
    @Test
    void savingAgainAfterALostReportReturnsTheFirstResult() throws Exception {
        RequestPostProcessor master = web.master();
        String id = data(createRaw(master, target, List.of(), List.of(Map.of("category", "tea", "item_name", "断线新茶" + s))).andExpect(status().isOk()))
                .path("id").asText();
        decide(master, id, 1, "accept", Map.of("price_cent", 600)).andExpect(status().isOk());
        Map<String, Object> body = saveBody(id, data(call(master, id + "/submit", null).andExpect(status().isOk())).path("rows").get(0));
        JsonNode first = data(save(master, body).andExpect(status().isOk()));

        assertThat(data(save(master, body).andExpect(status().isOk()))).isEqualTo(first);
        body.put("effective_from", LocalDate.now(LocalZone.ID).minusDays(3).toString());
        assertThat(data(save(master, body).andExpect(status().isOk()))).isEqualTo(first);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM internal_price_catalog WHERE merchant_id = ?", Integer.class, bar)).isEqualTo(1);
        report(master, id, "1", first.path("item_code").asText()).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("done"));
    }

    /** 新条目的品类照页面写中文：找得到目录里按品类码存的同类，存进目录也还是那个码，不多出一个品类。 */
    @Test
    void chineseCategoryOfANewItemMatchesTheCatalogCode() throws Exception {
        item(bar, "同类烈酒", "spirit", 1_800L);
        RequestPostProcessor clerk = clerk(VIEW, SUBMIT);
        String id = data(createRaw(clerk, target, List.of(), List.of(Map.of("category", "烈酒", "item_name", "白朗姆" + s))).andExpect(status().isOk()))
                .path("id").asText();
        suggestAll(clerk, id);
        decide(clerk, id, 1, "accept", Map.of()).andExpect(status().isOk());
        submitRow(clerk, id, data(call(clerk, id + "/submit", null).andExpect(status().isOk())).path("rows").get(0));

        SoftAssertions.assertSoftly(soft -> {
            soft.assertThat(prompts.getLast()).as("同类参考").contains("同类烈酒", "18.00");
            soft.assertThat(jdbc.queryForList("SELECT DISTINCT category FROM internal_price_catalog WHERE merchant_id = ?", String.class, bar))
                    .as("目录里的品类").containsExactly("spirit");
        });
    }

    /** 经营主体提供的条目由本公司人员发起，不能给商户发起；没有进货成本这一项。 */
    @Test
    void companyStaffPrefillsOnlyItsOwnItems() throws Exception {
        String catering = "be_central_catering";
        String item = "sku_aip_ent_" + s;
        jdbc.update("INSERT INTO internal_price_catalog (id, item_code, provider_entity_id, category, item_name, price_cent, status, is_draft, updated_by,"
                + " created_at, updated_at) VALUES (?, ?, ?, 'dining', ?, 800, 'active', FALSE, '预填夹具', now(), now())", item, item, catering, "中央小食" + s);
        RequestPostProcessor staff = web.staff("usr_aip_cater_" + s, "staff", catering, null, VIEW, SUBMIT);
        createRaw(staff, target, List.of(item), List.of()).andExpect(status().isForbidden());
        String id = data(createRaw(staff, "entity:" + catering, List.of(item), List.of()).andExpect(status().isOk())).path("id").asText();
        assertThat(statuses(suggestAll(staff, id))).containsExactly("suggested");
    }

    /** 只持一份单次提交授权的人：建批、取建议、确认、提交前后都不扣，原接口提交一条时扣一次；调用模型时没有开着的事务。 */
    @Test
    @Transactional(propagation = Propagation.NOT_SUPPORTED)
    void singleUseGrantIsSpentOnlyByTheRealSubmission() throws Exception {
        try {
            String item = item(bar, "单次授权酒", "spirit", 900L);
            String user = "usr_aip_once_" + s;
            RequestPostProcessor clerk = web.staff(user, "staff", project, bar, VIEW);
            Instant now = Instant.now();
            access.createTemporaryGrant(new TemporaryGrant(UUID.randomUUID().toString(), user, List.of(SUBMIT), now.minusSeconds(3600),
                    now.plusSeconds(86_400), true, false, "active", "AI 预填回归单次授权", "seed-admin", now, null, null));
            String id = create(clerk, List.of(item)).path("id").asText();
            suggestAll(clerk, id);
            assertThat(inTransaction).containsExactly(false);
            decide(clerk, id, 1, "accept", Map.of()).andExpect(status().isOk());
            JsonNode row = data(call(clerk, id + "/submit", null).andExpect(status().isOk())).path("rows").get(0);
            assertThat(consumed(user)).isFalse();
            assertThat(submitRow(clerk, id, row).path("status").asText()).isEqualTo("done");
            assertThat(consumed(user)).isTrue();
        } finally {
            jdbc.update("UPDATE projects SET status = 'suspended' WHERE id LIKE 'prj_aip_%'");
            jdbc.update("DELETE FROM internal_price_catalog WHERE merchant_id = ?", bar);
            jdbc.update("DELETE FROM ai_prefill_batches WHERE target_key = ?", target);
        }
    }

    /** 运行时角色对批次表能查、能增、能改，不能删。 */
    @Test
    void runtimeRoleCannotDeleteBatches() {
        for (String privilege : List.of("SELECT", "INSERT", "UPDATE", "DELETE")) {
            assertThat(jdbc.queryForObject("SELECT has_table_privilege('complex_app', 'ai_prefill_batches', ?)", Boolean.class, privilege))
                    .as(privilege).isEqualTo(!"DELETE".equals(privilege));
        }
    }

    // ── 夹具 ──

    private void merchant(String id, String name, String projectId) {
        jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                + " VALUES (?, ?, 'bar', ?, 'active', now(), now())", id, name, projectId);
    }

    /** 一条已生效的目录条目，返回条目编码。 */
    private String item(String merchantId, String name, String category, long price) {
        String code = "sku_aip_" + (++seq) + "_" + s;
        jdbc.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, updated_by,"
                + " created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, 'active', FALSE, '预填夹具', now(), now())", code, code, merchantId, category, name + s, price);
        return code;
    }

    /** 条目对应的酒吧商品与库存物料。 */
    private String stock(String itemCode, Integer pour, Integer spec) {
        String tag = (++seq) + "_" + s;
        String name = jdbc.queryForObject("SELECT item_name FROM internal_price_catalog WHERE item_code = ?", String.class, itemCode);
        jdbc.update("INSERT INTO inventory_items (id, item_name, item_type, unit, min_quantity, status, merchant_id, spec_volume_ml, created_at, updated_at)"
                + " VALUES (?, ?, 'liquor', '瓶', 0, 'active', ?, ?, now(), now())", "inv_aip_" + tag, name.replace(s, "物料" + s), bar, spec);
        jdbc.update("INSERT INTO bar_products (id, bar_id, merchant_id, product_name, product_type, price_cent, inventory_item_id, catalog_item_code,"
                + " standard_pour_volume, status, created_at, updated_at) VALUES (?, ?, ?, ?, 'spirit', 9900, ?, ?, ?, 'active', now(), now())",
                "bp_aip_" + tag, bar, bar, name, "inv_aip_" + tag, itemCode, pour);
        return "inv_aip_" + tag;
    }

    private void arrival(String itemId, String type, String businessType, long unitCost, Instant at) {
        inventory.saveStockMovement(new StockMovementRecord("mv_aip_" + (++seq) + "_" + s, type, itemId, null, "loc_aip_" + s, 1, unitCost, null,
                businessType, "单" + seq + s, null, null, List.of(), "completed", at, bar), null);
    }

    private RequestPostProcessor clerk(String... permissions) throws Exception {
        return web.staff("usr_aip_clerk_" + s, "staff", project, bar, permissions);
    }

    /** 某综合体的稽核：账号挂该综合体，员工档案所属公司为酒吧的域主管公司（看得到酒吧内部结算价）。 */
    private RequestPostProcessor auditor(String name, String projectId, String... permissions) throws Exception {
        String user = "usr_aip_aud_" + (++seq) + "_" + s;
        RequestPostProcessor session = web.staff(user, "staff", projectId, null, permissions);
        profile(user, projectId, name);
        return session;
    }

    private void profile(String user, String projectId, String name) {
        jdbc.update("INSERT INTO staff_profiles (id, project_id, user_id, name, company_id, registration_status, status, employment_status,"
                + " created_at, updated_at) VALUES (?, ?, ?, ?, ?, 'approved', 'active', 'employed', now(), now())",
                "prof_" + user, projectId, user, piiCipher.encrypt(name), ENT);
    }

    private boolean consumed(String user) {
        return jdbc.queryForObject("SELECT consumed FROM temporary_permission_grants WHERE subject_id = ? AND permission_code = ?", Boolean.class, user, SUBMIT);
    }

    private LocalLlmJson answers(List<JsonNode> entries, java.util.function.IntFunction<String> price) {
        String items = String.join(",", entries.stream().map(entry -> entry.path("序号").asInt()).filter(no -> price.apply(no) != null)
                .map(no -> "{\"no\":" + no + ",\"price\":" + price.apply(no) + ",\"reason\":\"比上一版略高\"}").toList());
        try {
            return new LocalLlmJson(true, json.readTree("{\"items\":[" + items + "]}"), null, "假模型");
        } catch (Exception error) {
            throw new IllegalStateException(error);
        }
    }

    private JsonNode current(RequestPostProcessor who) throws Exception {
        return data(mockMvc.perform(get(BASE + "/current").param("scene", "internal_price").param("target", target).with(who)).andExpect(status().isOk()));
    }

    private JsonNode create(RequestPostProcessor who, List<String> items) throws Exception {
        return data(createRaw(who, target, items, List.of()).andExpect(status().isOk()));
    }

    private ResultActions createRaw(RequestPostProcessor who, String targetKey, List<String> items, List<Map<String, Object>> added) throws Exception {
        return send(post(BASE), who, json.writeValueAsString(Map.of("scene", "internal_price", "target", targetKey,
                "input", Map.of("effective_from", from), "item_keys", items, "new_items", added)));
    }

    /** 照页面的做法循环取，直到没有待取的行。 */
    private JsonNode suggestAll(RequestPostProcessor who, String id) throws Exception {
        for (int i = 0; i < 40; i++) {
            JsonNode batch = data(call(who, id + "/suggest", null).andExpect(status().isOk()));
            if (batch.path("pending_count").asInt() == 0) {
                return batch;
            }
        }
        throw new AssertionError("取建议没有停下来");
    }

    private ResultActions decide(RequestPostProcessor who, String id, int row, String decision, Map<String, Object> values) throws Exception {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("decision", decision);
        body.put("values", values);
        return send(put(BASE + "/" + id + "/rows/" + row), who, json.writeValueAsString(body));
    }

    /** 照页面的做法提交一行：调原录入接口，成功后回报。 */
    private JsonNode submitRow(RequestPostProcessor who, String id, JsonNode row) throws Exception {
        String code = data(save(who, saveBody(id, row)).andExpect(status().isOk())).path("item_code").asText();
        return data(report(who, id, row.path("row_key").asText(), code).andExpect(status().isOk()));
    }

    private Map<String, Object> saveBody(String id, JsonNode row) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("idempotency_key", id + "-" + row.path("row_key").asText() + "-" + row.path("revision").asInt());
        body.put("item_code", row.path("object_id").isNull() ? null : row.path("object_id").asText());
        body.put("merchant_id", bar);
        for (JsonNode field : row.path("fields")) {
            body.put(field.path("key").asText(), field.path("value").isNumber() ? (Object) field.path("value").asLong() : field.path("value").asText());
        }
        return body;
    }

    private ResultActions save(RequestPostProcessor who, Map<String, Object> body) throws Exception {
        return send(post(CONFIG + "/internal-price-item"), who, json.writeValueAsString(body));
    }

    private ResultActions report(RequestPostProcessor who, String id, String row, String result) throws Exception {
        return call(who, id + "/submitted", json.writeValueAsString(Map.of("row_keys", List.of(row), "result_id", result)));
    }

    private ResultActions read(RequestPostProcessor who, String id) throws Exception {
        return mockMvc.perform(get(BASE + "/" + id).with(who));
    }

    private ResultActions call(RequestPostProcessor who, String path, String body) throws Exception {
        return send(post(BASE + "/" + path), who, body == null ? "{}" : body);
    }

    private ResultActions send(org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder request, RequestPostProcessor who, String body)
            throws Exception {
        return mockMvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON).content(body));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    private static JsonNode field(JsonNode row, String key) {
        for (JsonNode field : row.path("fields")) {
            if (field.path("key").asText().equals(key)) {
                return field;
            }
        }
        throw new AssertionError("行里没有字段 " + key);
    }

    private static List<String> statuses(JsonNode batch) {
        List<String> statuses = new ArrayList<>();
        batch.path("rows").forEach(row -> statuses.add(row.path("suggest_status").asText()));
        return statuses;
    }
}
