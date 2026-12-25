package com.complex.platform.bar;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.complex.platform.analytics.LocalLlmClient;
import com.complex.platform.analytics.LocalLlmJson;
import com.complex.platform.inventory.InventoryRepository;
import com.complex.platform.support.WebLoginFixture;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.IntStream;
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
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 888 条 888-R6（BSM:1634「凡需要大面积人工填写或判断的」由本地 AI 预处理、「由人工逐条确认或修改，全部确认后才能提交」；第 888 条③「从菜单文字填好名称、分类、规格，
 * 对客售价仍由商户自己填」；BSM:1035「对客零售价由店长或主理人填写」；ENUM:79 一律按商品规格逐项进行）：酒吧商品、库存物料的 AI 预填。
 * 经真实网页登录、真实授权链，提交走两个原新建接口；模型用假客户端。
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
class ProductPrefillProdHttpTests {

    private static final String BASE = "/api/v1/ai-prefill/batches";
    private static final String PRODUCTS = "/api/v1/bar/products";
    private static final String ITEMS = "/api/v1/inventory/items";
    private static final String MANAGE = "bar.product.manage";
    private static final String VIEW = "bar.product.view";
    private static final String PRICE = "bar.internal_settlement_price.view";
    private static final String STOCK = "inventory.stock.view";
    private static final String MOVE = "inventory.stock.move";
    private static final String AUDIT = "audit.operation_log.view";
    private static final String MERCHANT_ONLY = "此操作必须在商户范围内进行";

    @DynamicPropertySource
    static void masterPublicKey(DynamicPropertyRegistry registry) {
        WebLoginFixture.masterPublicKey(registry);
    }

    @MockitoBean private LocalLlmClient model;
    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;
    @Autowired private ObjectMapper json;
    @Autowired private InventoryRepository inventory;
    @Autowired private JdbcBarRepository bars;

    private final String s = String.valueOf(System.nanoTime());
    private final String project = "prj_gpf_" + s;
    private final String bar = "mer_gpf_a_" + s;
    private final String otherBar = "mer_gpf_b_" + s;
    private final String counter = "wh_gpf_" + s;
    private final String target = "bar:" + bar;
    /** 假模型对各行原文的回答；没列的不答。 */
    private final Map<String, Map<String, Object>> knows = new HashMap<>();
    private final List<String> prompts = new ArrayList<>();
    private Function<List<JsonNode>, LocalLlmJson> reply = this::answers;
    private WebLoginFixture web;
    private RequestPostProcessor clerk;

    @BeforeEach
    void seed() throws Exception {
        jdbc.update("INSERT INTO projects (id, venue_type, name, status, created_at, updated_at) VALUES (?, 'complex', ?, 'active', now(), now())",
                project, "货品预填综合体" + s);
        for (String id : List.of(bar, otherBar)) {
            jdbc.update("INSERT INTO merchants (id, merchant_name, merchant_type, project_id, status, created_at, updated_at)"
                    + " VALUES (?, ?, 'bar', ?, 'active', now(), now())", id, (id.equals(bar) ? "星河酒吧" : "月湾酒吧") + s, project);
        }
        jdbc.update("INSERT INTO warehouses (id, project_id, merchant_id, warehouse_type, name) VALUES (?, ?, ?, 'bar_counter', '一号吧台')", counter, project, bar);
        web = new WebLoginFixture(mockMvc, jdbc);
        clerk = web.staff("usr_gpf_clerk_" + s, "staff", project, bar, MANAGE, VIEW, PRICE, STOCK, MOVE, "bar.category.manage", "bar.order.create");
        given(model.available()).willReturn(true);
        given(model.suggestJson(any(), any())).willAnswer(call -> {
            prompts.add(call.getArgument(1));
            List<JsonNode> entries = new ArrayList<>();
            json.readTree(prompts.getLast()).path("条目").forEach(entries::add);
            return reply.apply(entries);
        });
    }

    /** 一行一个商品：空行不算；模型给了没有或已存档的分类，那条分类没有建议；漏答的行照列、标题是原文，可再试一次。 */
    @Test
    void everyPastedLineBecomesARow() throws Exception {
        String beer = category("啤酒专区");
        String gone = category("旧分类");
        send(post("/api/v1/bar/catalog/categories/" + gone + "/archive"), clerk, Map.of("reason", "不卖了")).andExpect(status().isOk());
        List<String> lines = IntStream.rangeClosed(1, 12).mapToObj(i -> "精酿 " + i + " 号").toList();
        for (int i = 1; i <= 9; i++) {
            knows.put(lines.get(i - 1), Map.of("name", "精酿" + i, "category", i == 5 ? "饮料" : "啤酒",
                    "menu_category", i == 3 ? "没有的分类" : i == 4 ? "旧分类" : "啤酒专区", "reason", "菜单上写着"));
        }
        JsonNode batch = data(create(clerk, "bar_product", target, "\n " + String.join("\r\n\r\n  ", lines) + "\n").andExpect(status().isOk()));
        assertThat(batch.path("pending_count").asInt()).isEqualTo(12);
        assertThat(batch.path("options").toString()).contains("啤酒专区", "烈酒").doesNotContain("旧分类");
        batch = suggestAll(clerk, batch.path("id").asText());

        assertThat(prompts).hasSize(3);
        assertThat(batch.path("rows")).extracting(row -> row.path("title").asText()).containsExactlyElementsOf(lines);
        assertThat(statuses(batch)).containsExactly("suggested", "suggested", "suggested", "suggested", "suggested", "suggested", "suggested", "suggested",
                "suggested", "none", "none", "none");
        JsonNode rows = batch.path("rows");
        assertThat(field(rows.get(0), "product_name").path("suggested").asText()).isEqualTo("精酿1");
        assertThat(field(rows.get(0), "product_name").path("current").isNull()).isTrue();
        assertThat(field(rows.get(0), "category").path("suggested")).isEqualTo(json.valueToTree(Map.of("value", "beer", "label", "啤酒")));
        assertThat(field(rows.get(0), "category_id").path("suggested")).isEqualTo(json.valueToTree(Map.of("value", beer, "label", "啤酒专区")));
        assertThat(field(rows.get(2), "category_id").path("suggested").isNull()).isTrue();
        assertThat(field(rows.get(3), "category_id").path("suggested").isNull()).isTrue();
        assertThat(field(rows.get(4), "category").path("suggested").isNull()).isTrue();

        lines.subList(9, 12).forEach(line -> knows.put(line, Map.of("name", line, "category", "啤酒", "reason", "想起来了")));
        JsonNode retried = data(send(post(BASE + "/" + batch.path("id").asText() + "/suggest"), clerk, Map.of("retry_missing", true)).andExpect(status().isOk()));
        assertThat(statuses(retried)).hasSize(12).containsOnly("suggested");
    }

    /** 模型超时一次：自动减半重取，一行不少。 */
    @Test
    void slowModelLosesNoLine() throws Exception {
        List<String> lines = List.of("可乐", "雪碧", "芬达", "红茶", "绿茶", "乌龙茶");
        lines.forEach(line -> knows.put(line, Map.of("name", line, "category", "软饮")));
        reply = entries -> prompts.size() == 1 ? LocalLlmJson.unavailable("timeout", "假模型") : answers(entries);
        JsonNode batch = suggestAll(clerk, id(create(clerk, "bar_product", target, String.join("\n", lines))));
        assertThat(batch.path("rows")).extracting(row -> row.path("title").asText()).containsExactlyElementsOf(lines);
        assertThat(statuses(batch)).containsOnly("suggested");
    }

    /** BSM:1035「对客零售价由店长或主理人填写」：原文带了价格、模型硬回了售价，也没有建议；没填不能确认。 */
    @Test
    void sellingPriceIsNeverSuggested() throws Exception {
        String line = "莫吉托 58 元";
        knows.put(line, Map.of("name", "莫吉托", "category", "鸡尾酒", "price", 58, "price_cent", 5_800, "reason", "菜单上写着"));
        String id = id(create(clerk, "bar_product", target, line));
        JsonNode row = suggestAll(clerk, id).path("rows").get(0);
        assertThat(field(row, "price_cent").path("suggested").isNull()).isTrue();
        assertThat(field(row, "price_cent").path("value").isNull()).isTrue();
        decide(clerk, id, 1, "accept", Map.of()).andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("请填对客售价"));
        decide(clerk, id, 1, "accept", Map.of("price_cent", 5_800)).andExpect(status().isOk());
    }

    /** BSM:1672 价格查看单独授权：没有价格查看码的看不到内部结算价条目，没有库存查看码的看不到扣哪个库存；条目只写名称、不写价格。 */
    @Test
    void sensitiveFieldsNeedTheirOwnPermission() throws Exception {
        catalog("某某金酒", 8_888L);
        List<String> basic = List.of("product_name", "category", "category_id", "standard_pour_volume", "price_cent");
        assertThat(keys(create(web.staff("usr_gpf_plain_" + s, "staff", project, bar, MANAGE), "bar_product", target, "某某金酒"))).isEqualTo(basic);
        assertThat(keys(create(web.staff("usr_gpf_price_" + s, "staff", project, bar, MANAGE, PRICE), "bar_product", target, "某某金酒")))
                .isEqualTo(concat(basic, "catalog_item_code"));
        assertThat(keys(create(web.staff("usr_gpf_stock_" + s, "staff", project, bar, MANAGE, STOCK), "bar_product", target, "某某金酒")))
                .isEqualTo(concat(basic, "stock"));
        JsonNode batch = data(create(clerk, "bar_product", target, "某某金酒"));
        assertThat(batch.path("options").toString()).contains("某某金酒").doesNotContain("8888", "88.88");
    }

    /**
     * 全程：同名物料、同名结算价条目由系统带出（不经模型）→ 确认 → 原接口建商品，同一条重交不多建 → 出品真的按标准出酒量扣库存；
     * 库位卖空后再看批次，当时选的物料与库位名还在。
     */
    @Test
    void confirmedProductReallyDeductsTheMatchedStock() throws Exception {
        String name = "某某威士忌 700 毫升瓶装";
        String whisky = category("威士忌");
        String item = stockItem(name, 700);
        stock(item, counter, 10);
        String code = catalog(name, 3_000L);
        String line = name + " 单杯 45 毫升 58 元";
        knows.put(line, Map.of("name", name, "category", "烈酒", "menu_category", "威士忌", "pour_ml", 45, "reason", "菜单上写着"));
        String id = id(create(clerk, "bar_product", target, line));
        JsonNode row = suggestAll(clerk, id).path("rows").get(0);
        assertThat(field(row, "standard_pour_volume").path("suggested").asInt()).isEqualTo(45);
        assertThat(field(row, "stock").path("suggested"))
                .isEqualTo(json.valueToTree(Map.of("value", item + "|" + counter, "label", name + "，库位 一号吧台")));
        assertThat(field(row, "catalog_item_code").path("suggested")).isEqualTo(json.valueToTree(Map.of("value", code, "label", name)));
        assertThat(prompts.getLast()).as("库存、结算价条目不送模型").doesNotContain(item, counter, code, "一号吧台", "3000", "30.00");

        decide(clerk, id, 1, "accept", Map.of("price_cent", 5_800)).andExpect(status().isOk());
        Map<String, Object> body = productBody(id, data(call(clerk, id + "/submit").andExpect(status().isOk())).path("rows").get(0));
        String product = id(send(post(PRODUCTS), clerk, body));
        assertThat(id(send(post(PRODUCTS), clerk, body))).isEqualTo(product);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM bar_products WHERE bar_id = ?", Integer.class, bar)).isEqualTo(1);
        assertThat(jdbc.queryForMap("SELECT product_name, product_type, price_cent, category_id, inventory_item_id, stock_location_id,"
                + " stock_deduction_required, standard_pour_volume, catalog_item_code FROM bar_products WHERE id = ?", product))
                .containsEntry("product_name", name).containsEntry("product_type", "spirit").containsEntry("price_cent", 5_800L)
                .containsEntry("category_id", whisky).containsEntry("inventory_item_id", item).containsEntry("stock_location_id", counter)
                .containsEntry("stock_deduction_required", true).containsEntry("standard_pour_volume", 45).containsEntry("catalog_item_code", code);
        report(clerk, id, product).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("done"));

        deliverTwo(product);
        assertThat(jdbc.queryForMap("SELECT quantity, volume_ml FROM inventory_stock_movements WHERE item_id = ? AND movement_type = 'outbound'", item))
                .containsEntry("quantity", 1).containsEntry("volume_ml", 90);
        assertThat(inventory.atomicDecreaseStockBalance(item, counter, 9, bar)).isEqualTo(1);
        assertThat(field(data(read(clerk, id).andExpect(status().isOk())).path("rows").get(0), "stock").path("value").path("label").asText())
                .isEqualTo(name + "，库位 一号吧台");
    }

    /** ENUM:79「商品名加上型号规格」：同名不同容量各是各的商品、各带出自己的物料；建议名称丢了原文容量的不给名称；同名物料有两个库位的由人选。 */
    @Test
    void volumesKeepProductsApart() throws Exception {
        String can = stockItem("某某啤酒 330 毫升罐", 330);
        String bottle = stockItem("某某啤酒 500 毫升瓶", 500);
        String two = stockItem("1664 330毫升", 330);
        stock(can, counter, 24);
        stock(bottle, "A-01", 24);
        stock(two, counter, 24);
        stock(two, "A-02", 24);
        knows.put("某某啤酒 330 毫升罐", Map.of("name", "某某啤酒 330 毫升罐", "category", "啤酒"));
        knows.put("某某啤酒 500 毫升瓶", Map.of("name", "某某啤酒500毫升瓶", "category", "啤酒"));
        knows.put("某某啤酒 1.5L 桶", Map.of("name", "某某啤酒", "category", "啤酒", "pour_ml", 1_500));
        knows.put("1664 330ml", Map.of("name", "1664 330毫升", "category", "啤酒"));
        knows.put("金酒 单杯", Map.of("name", "金酒", "category", "烈酒", "pour_ml", 30));
        JsonNode rows = suggestAll(clerk, id(create(clerk, "bar_product", target, "某某啤酒 330 毫升罐\n某某啤酒 500 毫升瓶\n某某啤酒 1.5L 桶\n1664 330ml\n金酒 单杯")))
                .path("rows");
        assertThat(field(rows.get(0), "product_name").path("suggested").asText()).isEqualTo("某某啤酒 330 毫升罐");
        assertThat(field(rows.get(0), "stock").path("suggested").path("value").asText()).isEqualTo(can + "|" + counter);
        assertThat(field(rows.get(1), "product_name").path("suggested").asText()).isEqualTo("某某啤酒500毫升瓶");
        assertThat(field(rows.get(1), "stock").path("suggested").path("label").asText()).isEqualTo("某某啤酒 500 毫升瓶，库位 A-01");
        assertThat(field(rows.get(2), "product_name").path("suggested").isNull()).as("丢了 1.5L").isTrue();
        assertThat(field(rows.get(2), "standard_pour_volume").path("suggested").isNull()).as("没说是一杯多少").isTrue();
        assertThat(field(rows.get(2), "category").path("suggested").path("value").asText()).isEqualTo("beer");
        assertThat(field(rows.get(3), "product_name").path("suggested").asText()).isEqualTo("1664 330毫升");
        assertThat(field(rows.get(3), "stock").path("suggested").isNull()).as("两个库位").isTrue();
        assertThat(field(rows.get(4), "standard_pour_volume").path("suggested").isNull()).as("原文没写多少毫升").isTrue();
    }

    /** 物料没登记规格容量又填了出酒量：原接口用中文拒绝，改回未确认、清掉出酒量再交就能建；出酒量不收 0。 */
    @Test
    void originalSaveRejectionCanBeCorrected() throws Exception {
        String item = stockItem("某某朗姆", null);
        stock(item, counter, 3);
        String line = "某某朗姆 单杯 30 毫升";
        knows.put(line, Map.of("name", "某某朗姆", "category", "烈酒", "pour_ml", 30));
        String id = id(create(clerk, "bar_product", target, line));
        suggestAll(clerk, id);
        decide(clerk, id, 1, "accept", Map.of("price_cent", 4_000, "standard_pour_volume", 0)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("每杯出酒量（毫升）须大于 0，没有就留空"));
        decide(clerk, id, 1, "accept", Map.of("price_cent", 4_000)).andExpect(status().isOk());
        send(post(PRODUCTS), clerk, productBody(id, data(call(clerk, id + "/submit")).path("rows").get(0))).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("按杯扣库存的商品，所挂库存商品规格须登记规格容量（毫升）"));

        decide(clerk, id, 1, null, null).andExpect(status().isOk());
        Map<String, Object> bottleOnly = new HashMap<>();
        bottleOnly.put("standard_pour_volume", null);
        decide(clerk, id, 1, "accept", bottleOnly).andExpect(status().isOk());
        String product = id(send(post(PRODUCTS), clerk, productBody(id, data(call(clerk, id + "/submit")).path("rows").get(0))));
        report(clerk, id, product).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("done"));
    }

    /** 只能给自己的酒吧做，平台管理员和最高权限可以选任一家；不挂商户的员工不能发起，原因与原新建接口一样；别家的商品不能拿来回报。 */
    @Test
    void onlyTheBarItselfOrThePlatformAdminCanStart() throws Exception {
        refused(clerk, "bar_product", "bar:" + otherBar, "无权操作其他商户的数据");
        refused(web.staff("usr_gpf_view_" + s, "staff", project, bar, VIEW), "bar_product", target, "当前账号没有录入酒吧商品的权限");
        RequestPostProcessor drifter = web.staff("usr_gpf_drift_" + s, "staff", project, null, MANAGE, MOVE);
        refused(drifter, "bar_product", target, MERCHANT_ONLY);
        send(post(PRODUCTS), drifter, Map.of("idempotency_key", "manual-" + s, "bar_id", bar, "product_name", "水", "category", "soft_drink", "price_cent", 1))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value(MERCHANT_ONLY));
        create(web.master(), "bar_product", target, "水").andExpect(status().isOk());
        create(clerk, "bar_product", "new", "水").andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("请先选定酒吧"));

        RequestPostProcessor admin = web.staff("usr_gpf_admin_" + s, "platform_admin", null, null, MANAGE);
        String id = id(create(admin, "bar_product", target, "苏打水"));
        decide(admin, id, 1, "accept", Map.of("product_name", "苏打水", "category", "soft_drink", "price_cent", 1_000)).andExpect(status().isOk());
        Map<String, Object> body = productBody(id, data(call(admin, id + "/submit").andExpect(status().isOk())).path("rows").get(0));
        String foreign = id(send(post(PRODUCTS), admin, Map.of("idempotency_key", "foreign-" + s, "bar_id", otherBar, "product_name", "苏打水",
                "category", "soft_drink", "price_cent", 1_000)));
        report(admin, id, foreign).andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("提交结果对不上「苏打水」，请刷新后再试"));
        report(admin, id, id(send(post(PRODUCTS), admin, body))).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("done"));
    }

    /** 库存物料的归属照原接口：商户账号建的归本商户，平台管理员、最高权限和不挂商户的库管建的是平台自有；同名只比同一归属的。 */
    @Test
    void stockItemsBelongToWhoeverTheOriginalSaveSays() throws Exception {
        String line = "某某威士忌 0.7L 瓶装 一箱六瓶";
        stockItem("某某威士忌 0.7L 瓶装", 700);
        knows.put(line, Map.of("name", "某某威士忌 0.7L 瓶装", "category", "酒类", "unit", "瓶", "spec_ml", 700, "min_quantity", 12, "reason", "清单上写着"));
        String id = id(create(clerk, "stock_item", "new", line));
        JsonNode row = suggestAll(clerk, id).path("rows").get(0);
        assertThat(keys(row)).containsExactly("item_name", "category", "unit", "spec_volume_ml", "min_quantity");
        assertThat(row.path("reason").asText()).isEqualTo("已有同名物料；清单上写着");
        assertThat(field(row, "min_quantity").path("suggested").isNull()).as("安全库存不给建议").isTrue();
        decide(clerk, id, 1, "accept", Map.of("spec_volume_ml", 0)).andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("规格容量（毫升）须大于 0，没有就留空"));
        decide(clerk, id, 1, "accept", Map.of("min_quantity", 6)).andExpect(status().isOk());
        JsonNode submitted = data(call(clerk, id + "/submit").andExpect(status().isOk())).path("rows").get(0);
        String mine = id(send(post(ITEMS), clerk, itemBody(id, submitted)));
        assertThat(jdbc.queryForMap("SELECT item_name, item_type, unit, spec_volume_ml, min_quantity, merchant_id FROM inventory_items WHERE id = ?", mine))
                .containsEntry("item_name", "某某威士忌 0.7L 瓶装").containsEntry("item_type", "酒类").containsEntry("unit", "瓶")
                .containsEntry("spec_volume_ml", 700).containsEntry("min_quantity", 6).containsEntry("merchant_id", bar);

        RequestPostProcessor admin = web.staff("usr_gpf_admin_" + s, "platform_admin", null, null, MOVE);
        String platform = id(create(admin, "stock_item", "new", line));
        assertThat(suggestAll(admin, platform).path("rows").get(0).path("reason").asText()).as("别人名下的不算同名").isEqualTo("清单上写着");
        decide(admin, platform, 1, "accept", Map.of()).andExpect(status().isOk());
        String own = id(send(post(ITEMS), admin, itemBody(platform, data(call(admin, platform + "/submit").andExpect(status().isOk())).path("rows").get(0))));
        assertThat(jdbc.queryForObject("SELECT merchant_id FROM inventory_items WHERE id = ?", String.class, own)).isNull();
        report(admin, platform, mine).andExpect(status().isBadRequest());
        report(admin, platform, own).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("done"));
        report(clerk, id, mine).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("done"));

        RequestPostProcessor drifter = web.staff("usr_gpf_drift_" + s, "staff", project, null, MANAGE, MOVE);
        for (RequestPostProcessor who : List.of(drifter, web.master())) {
            String batch = id(create(who, "stock_item", "new", line));
            suggestAll(who, batch);
            decide(who, batch, 1, "accept", Map.of()).andExpect(status().isOk());
            String common = id(send(post(ITEMS), who, itemBody(batch, data(call(who, batch + "/submit").andExpect(status().isOk())).path("rows").get(0))));
            assertThat(jdbc.queryForObject("SELECT merchant_id FROM inventory_items WHERE id = ?", String.class, common)).isNull();
            report(who, batch, common).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("done"));
        }
        RequestPostProcessor outsider = web.staff("usr_gpf_ext_" + s, "outsourced_vendor", project, null, MOVE);
        refused(outsider, "stock_item", "new", MERCHANT_ONLY);
        send(post(ITEMS), outsider, Map.of("idempotency_key", "manual-" + s, "item_name", "水", "category", "消耗品", "unit", "瓶"))
                .andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value(MERCHANT_ONLY));
        refused(web.staff("usr_gpf_view_" + s, "staff", project, bar, STOCK), "stock_item", "new", "当前账号没有新建库存物料的权限");
    }

    /** 送模型的只有这几行原文和允许的类别：「签字笔」不当人名隐去，手机号隐去；没有酒吧名称与编号。大类不在四个里的没有建议。 */
    @Test
    void theModelSeesOnlyTheLines() throws Exception {
        category("招牌");
        knows.put("签字笔 黑色", Map.of("name", "签字笔 黑色", "category", "文具", "unit", "支"));
        JsonNode batch = suggestAll(clerk, id(create(clerk, "stock_item", "new", "签字笔 黑色\n纸巾 供货电话 13800000000")));
        assertThat(field(batch.path("rows").get(0), "category").path("suggested").isNull()).isTrue();
        assertThat(field(batch.path("rows").get(0), "unit").path("suggested").asText()).isEqualTo("支");
        assertThat(batch.path("rows").get(1).path("title").asText()).isEqualTo("纸巾 供货电话 （已隐去手机号）");
        assertThat(prompts.getLast()).contains("签字笔 黑色", "其他物料");
        suggestAll(clerk, id(create(clerk, "bar_product", target, "签字笔 黑色\n可乐")));
        assertThat(prompts.getLast()).contains("签字笔 黑色", "招牌", "鸡尾酒");
        assertThat(String.join("\n", prompts)).doesNotContain("13800000000", "星河酒吧", bar, project, "usr_gpf_");
    }

    /** 已有同名商品只提醒、不拦，也不会被当成现有值变了；标题行、套餐行写明怎么办，由人点「不要这条」。 */
    @Test
    void duplicatesTitlesAndCombosAreLeftToPeople() throws Exception {
        send(post(PRODUCTS), clerk, Map.of("idempotency_key", "first-" + s, "bar_id", bar, "product_name", "长岛 冰茶", "category", "cocktail", "price_cent", 6_800))
                .andExpect(status().isOk());
        String retired = id(send(post(PRODUCTS), clerk, Map.of("idempotency_key", "retired-" + s, "bar_id", bar, "product_name", "旧款特调", "category", "cocktail",
                "price_cent", 5_000)));
        send(post("/api/v1/bar/catalog/products/" + retired + "/archive"), clerk, Map.of("reason", "不卖了")).andExpect(status().isOk());
        knows.put("旧款特调", Map.of("name", "旧款特调", "category", "鸡尾酒", "reason", "菜单上写着"));
        knows.put("长岛冰茶", Map.of("name", "长岛冰茶", "category", "鸡尾酒", "reason", "菜单上写着"));
        knows.put("【鸡尾酒】", Map.of("kind", "title", "name", "鸡尾酒", "category", "鸡尾酒"));
        knows.put("双人欢聚套餐", Map.of("kind", "combo", "name", "双人欢聚套餐"));
        String id = id(create(clerk, "bar_product", target, "长岛冰茶\n【鸡尾酒】\n双人欢聚套餐\n旧款特调"));
        JsonNode batch = suggestAll(clerk, id);
        assertThat(statuses(batch)).containsExactly("suggested", "none", "none", "suggested");
        assertThat(batch.path("rows")).extracting(row -> row.path("reason").asText())
                .containsExactly("本店已有同名商品；菜单上写着", "像是标题，请点不要这条", "像是套餐，请到套餐页建", "菜单上写着");
        decide(clerk, id, 1, "accept", Map.of("price_cent", 6_800)).andExpect(status().isOk());
        decide(clerk, id, 2, "skip", null).andExpect(status().isOk());
        decide(clerk, id, 3, "skip", null).andExpect(status().isOk());
        decide(clerk, id, 4, "skip", null).andExpect(status().isOk());
        JsonNode submitted = data(call(clerk, id + "/submit").andExpect(status().isOk()));
        String again = id(send(post(PRODUCTS), clerk, productBody(id, submitted.path("rows").get(0))));
        report(clerk, id, again).andExpect(status().isOk()).andExpect(jsonPath("$.data.status").value("done"));
    }

    @Test
    void pasteIsLimited() throws Exception {
        String many = String.join("\n", IntStream.rangeClosed(1, 501).mapToObj(i -> "商品" + i).toList());
        for (String[] scene : List.of(new String[] {"bar_product", target}, new String[] {"stock_item", "new"})) {
            create(clerk, scene[0], scene[1], many).andExpect(status().isBadRequest())
                    .andExpect(jsonPath("$.message").value("一次最多 500 行，这次有 501 行，请分次粘贴"));
            create(clerk, scene[0], scene[1], " \n ").andExpect(status().isBadRequest()).andExpect(jsonPath("$.message").value("请填写菜单或货品清单文字"));
        }
    }

    /** 看别人做过的批次：除操作日志查看权外，还要能看酒吧商品或库存。 */
    @Test
    void viewersNeedTheProductOrStockPermission() throws Exception {
        String products = id(create(clerk, "bar_product", target, "可乐"));
        String items = id(create(clerk, "stock_item", "new", "纸巾"));
        RequestPostProcessor plain = web.staff("usr_gpf_aud1_" + s, "staff", project, null, AUDIT);
        read(plain, products).andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value("当前账号没有查看酒吧商品的权限"));
        read(plain, items).andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value("当前账号没有查看库存的权限"));
        read(web.staff("usr_gpf_aud2_" + s, "staff", project, null, AUDIT, VIEW), products).andExpect(status().isOk());
        read(web.staff("usr_gpf_aud3_" + s, "staff", project, null, AUDIT, STOCK), items).andExpect(status().isOk());
    }

    // ── 夹具 ──

    private String category(String name) throws Exception {
        return id(send(post("/api/v1/bar/catalog/categories"), clerk, Map.of("bar_id", bar, "category_name", name)));
    }

    /** 走原接口建本酒吧的物料。 */
    private String stockItem(String name, Integer spec) throws Exception {
        Map<String, Object> body = new HashMap<>(Map.of("idempotency_key", name + s, "item_name", name, "category", "酒类", "unit", "瓶"));
        body.put("spec_volume_ml", spec);
        return id(send(post(ITEMS), clerk, body));
    }

    private void stock(String item, String location, int quantity) {
        inventory.atomicIncreaseStockBalance(item, location, quantity, "bal_gpf_" + System.nanoTime(), bar, counter, project);
    }

    /** 本酒吧一条已生效的内部结算价条目，返回条目编码。 */
    private String catalog(String name, long price) {
        String code = "sku_gpf_" + s;
        jdbc.update("INSERT INTO internal_price_catalog (id, item_code, merchant_id, category, item_name, price_cent, status, is_draft, updated_by,"
                + " created_at, updated_at) VALUES (?, ?, ?, 'spirit', ?, ?, 'active', FALSE, '货品预填夹具', now(), now())", code, code, bar, name, price);
        return code;
    }

    /** 下两杯并登记送达；下单不在本条范围，直接落库。 */
    private void deliverTwo(String product) throws Exception {
        Instant now = Instant.now();
        String order = "ord_gpf_" + s;
        String line = "oi_gpf_" + s;
        bars.saveTable(new BarTableRecord("tbl_gpf_" + s, bar, bar, "T" + s, "吧台位", "bar_counter", 4, 0, 0L, "CNY", "active", now, now));
        bars.saveOrder(new BarOrderRecord(order, bar, bar, "tbl_gpf_" + s, null, null, "staff", "created", 11_600L, "CNY", "web", null, null, now, now,
                "standard", null));
        bars.saveOrderItem(new BarOrderItemRecord(line, order, product, "威士忌", 2, 5_800L, 11_600L, "pending", now, now, null, 0L, false, null, null,
                null, false, false, null));
        send(post("/api/v1/bar/orders/" + order + "/deliver"), clerk, Map.of("idempotency_key", "deliver-" + s, "operator_note", "已送达",
                "delivery_photo_attachment_ids", List.of(), "delivered_items", List.of(Map.of("order_item_id", line, "quantity", 2)))).andExpect(status().isOk());
    }

    private LocalLlmJson answers(List<JsonNode> entries) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (JsonNode entry : entries) {
            Map<String, Object> known = knows.get(entry.path("原文").asText());
            if (known != null) {
                Map<String, Object> item = new HashMap<>(known);
                item.put("no", entry.path("序号").asInt());
                items.add(item);
            }
        }
        return new LocalLlmJson(true, json.valueToTree(Map.of("items", items)), null, "假模型");
    }

    /** 查能不能用、建批，两处说的原因一样。 */
    private void refused(RequestPostProcessor who, String scene, String key, String reason) throws Exception {
        JsonNode current = data(mockMvc.perform(get(BASE + "/current").param("scene", scene).param("target", key).with(who)).andExpect(status().isOk()));
        assertThat(current.path("can_start").asBoolean()).isFalse();
        assertThat(current.path("cannot_start_reason").asText()).isEqualTo(reason);
        create(who, scene, key, "水").andExpect(status().isForbidden()).andExpect(jsonPath("$.message").value(reason));
    }

    private ResultActions create(RequestPostProcessor who, String scene, String key, String text) throws Exception {
        return send(post(BASE), who, Map.of("scene", scene, "target", key, "input", Map.of("text", text)));
    }

    private JsonNode suggestAll(RequestPostProcessor who, String id) throws Exception {
        for (int i = 0; i < 40; i++) {
            JsonNode batch = data(call(who, id + "/suggest").andExpect(status().isOk()));
            if (batch.path("pending_count").asInt() == 0) {
                return batch;
            }
        }
        throw new AssertionError("取建议没有停下来");
    }

    private ResultActions decide(RequestPostProcessor who, String id, int row, String decision, Map<String, Object> values) throws Exception {
        Map<String, Object> body = new HashMap<>();
        body.put("decision", decision);
        body.put("values", values);
        return send(put(BASE + "/" + id + "/rows/" + row), who, body);
    }

    /** 照页面的做法把确认值拼成原新建接口的请求体。 */
    private Map<String, Object> productBody(String id, JsonNode row) {
        String stock = text(row, "stock");
        Map<String, Object> body = body(id, row);
        body.put("bar_id", bar);
        body.put("product_name", text(row, "product_name"));
        body.put("category", text(row, "category"));
        body.put("category_id", text(row, "category_id"));
        body.put("price_cent", number(row, "price_cent"));
        body.put("status", "active");
        body.put("catalog_item_code", text(row, "catalog_item_code"));
        body.put("stock_deduction_required", stock != null);
        body.put("inventory_item_id", stock == null ? null : stock.substring(0, stock.indexOf('|')));
        body.put("stock_location_id", stock == null ? null : stock.substring(stock.indexOf('|') + 1));
        body.put("standard_pour_volume", number(row, "standard_pour_volume"));
        return body;
    }

    private static Map<String, Object> itemBody(String id, JsonNode row) {
        Map<String, Object> body = body(id, row);
        body.put("item_name", text(row, "item_name"));
        body.put("category", text(row, "category"));
        body.put("unit", text(row, "unit"));
        body.put("spec_volume_ml", number(row, "spec_volume_ml"));
        body.put("min_quantity", number(row, "min_quantity"));
        return body;
    }

    private static Map<String, Object> body(String id, JsonNode row) {
        return new LinkedHashMap<>(Map.of("idempotency_key", id + "-" + row.path("row_key").asText() + "-" + row.path("revision").asInt()));
    }

    private ResultActions report(RequestPostProcessor who, String id, String result) throws Exception {
        return send(post(BASE + "/" + id + "/submitted"), who, Map.of("row_keys", List.of("1"), "result_id", result));
    }

    private ResultActions read(RequestPostProcessor who, String id) throws Exception {
        return mockMvc.perform(get(BASE + "/" + id).with(who));
    }

    private ResultActions call(RequestPostProcessor who, String path) throws Exception {
        return send(post(BASE + "/" + path), who, Map.of());
    }

    private ResultActions send(MockHttpServletRequestBuilder request, RequestPostProcessor who, Map<String, Object> body) throws Exception {
        return mockMvc.perform(request.with(who).contentType(MediaType.APPLICATION_JSON).content(json.writeValueAsString(body)));
    }

    private JsonNode data(ResultActions result) throws Exception {
        return json.readTree(result.andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8)).path("data");
    }

    private String id(ResultActions result) throws Exception {
        return data(result.andExpect(status().isOk())).path("id").asText();
    }

    private List<String> keys(ResultActions created) throws Exception {
        return keys(data(created.andExpect(status().isOk())).path("rows").get(0));
    }

    private static List<String> keys(JsonNode row) {
        List<String> keys = new ArrayList<>();
        row.path("fields").forEach(field -> keys.add(field.path("key").asText()));
        return keys;
    }

    private static List<String> concat(List<String> keys, String more) {
        List<String> all = new ArrayList<>(keys);
        all.add(more);
        return all;
    }

    /** 确认值里的文字或单选原值；没有这个字段或没填的为空。 */
    private static String text(JsonNode row, String key) {
        if (!keys(row).contains(key)) {
            return null;
        }
        JsonNode value = field(row, key).path("value");
        return value.isNull() ? null : value.isObject() ? value.path("value").asText() : value.asText();
    }

    private static Long number(JsonNode row, String key) {
        JsonNode value = field(row, key).path("value");
        return value.isNull() ? null : value.asLong();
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
