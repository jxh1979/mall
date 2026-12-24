package com.complex.platform.bar;

// 文件版本：V0.01

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.MerchantDataReadScope;
import com.complex.platform.aiprefill.PrefillBatch;
import com.complex.platform.aiprefill.PrefillRow;
import com.complex.platform.aiprefill.PrefillRow.Field;
import com.complex.platform.aiprefill.PrefillRow.Suggestion;
import com.complex.platform.aiprefill.PrefillScene;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.contract.ContractScopeGuard;
import com.complex.platform.inventory.StockItemPrefillScene;
import com.complex.platform.settlement.JdbcSettlementConfigWriteRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第 888 条 888-R6（第 888 条③「从菜单文字填好名称、分类、规格，对客售价仍由商户自己填」；BSM:1035「对客零售价由店长或主理人填写维护」）：酒吧商品的 AI 预填，
 * 粘贴的菜单文字一行一个商品。对象键 bar:酒吧编号；逐条提交走 {@link BarOrderService#createProduct} 原接口。
 * 内部结算价条目、扣哪个库存按同名由系统带出，不送模型；各要本人持原来的查看权限才有（BSM:1672「查看与修改分别授权」）。
 */
@Component
public class BarProductPrefillScene implements PrefillScene {

    private static final String MANAGE = "bar.product.manage";
    private static final String VIEW = "bar.product.view";
    private static final String NAME = "product_name";
    private static final String TYPE = "category";
    private static final String MENU = "category_id";
    private static final String POUR = "standard_pour_volume";
    private static final String CATALOG = "catalog_item_code";
    private static final String STOCK = "stock";
    /** 同 {@link BarOrderService} 建商品收的 8 个粗类别，次序同商品管理页。 */
    private static final List<Map<String, String>> TYPES = Stream.of("spirit", "wine", "beer", "cocktail", "soft_drink", "mixer", "tea", "snack")
            .map(code -> PrefillRow.choice(code, ContractScopeGuard.label(code))).toList();
    private static final String SYSTEM = "你帮酒吧把菜单或货品清单整理成商品。" + StockItemPrefillScene.RULES
            + "{\"items\":[{\"no\":1,\"kind\":\"item\",\"name\":\"某某威士忌 700 毫升瓶装\",\"category\":\"烈酒\",\"menu_category\":\"威士忌\",\"pour_ml\":45,"
            + "\"reason\":\"不超过30字的中文理由\"}]}。no 是原文的序号；category 只能从「粗类别」里挑，menu_category 只能从「菜单分类」里挑；"
            + "pour_ml 是每杯多少毫升，原文写明按杯卖、一杯多少毫升才写。";

    private final BarRepository bars;
    private final JdbcBarPosCatalogRepository menus;
    private final JdbcSettlementConfigWriteRepository prices;
    private final AuthorizationService auth;
    private final MerchantDataReadScope reads;
    private final NamedParameterJdbcTemplate jdbc;
    private final ObjectMapper json;

    public BarProductPrefillScene(BarRepository bars, JdbcBarPosCatalogRepository menus, JdbcSettlementConfigWriteRepository prices,
                                  AuthorizationService auth, MerchantDataReadScope reads, NamedParameterJdbcTemplate jdbc, ObjectMapper json) {
        this.bars = bars;
        this.menus = menus;
        this.prices = prices;
        this.auth = auth;
        this.reads = reads;
        this.jdbc = jdbc;
        this.json = json;
    }

    @Override
    public String code() {
        return "bar_product";
    }

    @Override
    public String permissionCode(String target) {
        return MANAGE;
    }

    @Override
    public int callSize() {
        return 5;
    }

    @Override
    public Owner requireAccess(String target) {
        String bar = target == null || !target.startsWith("bar:") ? "" : target.substring("bar:".length()).trim();
        if (bar.isEmpty()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "请先选定酒吧");
        }
        if (!auth.currentActorHasPermission(MANAGE)) {
            throw ApiException.forbidden("PERMISSION_DENIED", "当前账号没有录入酒吧商品的权限");
        }
        if (auth.currentMerchantScope().filter(mine -> !mine.equals(bar)).isPresent()) {
            throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "无权操作其他商户的数据");
        }
        return new Owner(bar, null);
    }

    @Override
    public void requireViewable(PrefillBatch batch) {
        String held = Stream.of(VIEW, MANAGE).filter(auth::currentActorHasPermission).findFirst()
                .orElseThrow(() -> ApiException.forbidden("PERMISSION_DENIED", "当前账号没有查看酒吧商品的权限"));
        reads.requireReadable(reads.forReach(held), batch.merchantId());
    }

    @Override
    public List<PrefillRow> rows(Owner owner, String target, Start start) {
        List<Field> fields = new ArrayList<>(List.of(new Field(NAME, "名称", "text", true, false, null, null, null),
                new Field(TYPE, "粗类别", "choice", true, false, null, null, null),
                new Field(MENU, "菜单分类", "choice", false, false, null, null, null),
                new Field(POUR, "每杯出酒量（毫升）", "number", false, false, null, null, null),
                new Field("price_cent", "对客售价", "amount", true, false, null, null, null)));
        Set<String> selectable = choices(owner.merchantId()).keySet();
        if (selectable.contains(CATALOG)) {
            fields.add(new Field(CATALOG, "内部结算价条目", "choice", false, false, null, null, null));
        }
        if (selectable.contains(STOCK)) {
            fields.add(new Field(STOCK, "扣哪个库存", "choice", false, false, null, null, null));
        }
        return StockItemPrefillScene.rows(start, fields);
    }

    @Override
    public Map<String, List<Map<String, String>>> choices(PrefillBatch batch) {
        return choices(batch.merchantId());
    }

    /** 本人没有查看权限的那两项不给；扣库存的值是「物料编号|库位编号」，库位是整间库房的写库房名。 */
    private Map<String, List<Map<String, String>>> choices(String bar) {
        Map<String, List<Map<String, String>>> choices = new LinkedHashMap<>();
        choices.put(TYPE, TYPES);
        choices.put(MENU, menus.listCategories(Optional.empty(), bar, false).stream().filter(one -> "none".equals(one.deleteStatus()))
                .map(one -> PrefillRow.choice(one.id(), one.categoryName())).toList());
        if (auth.currentActorHasPermission("bar.internal_settlement_price.view")) {
            // 草案排在前面，同一条目有生效版的取生效版的名称。
            Map<String, String> names = new LinkedHashMap<>();
            prices.listCatalogEntries(bar, null, null, true, false).forEach(one -> names.put(one.itemCode(), one.itemName()));
            choices.put(CATALOG, names.entrySet().stream().map(one -> PrefillRow.choice(one.getKey(), one.getValue())).toList());
        }
        if (auth.currentActorHasPermission("inventory.stock.view")) {
            choices.put(STOCK, jdbc.query("SELECT b.item_id, b.location_id, i.item_name, COALESCE(w.name, b.location_id) AS location_name"
                    + " FROM inventory_stock_balances b JOIN inventory_items i ON i.id = b.item_id LEFT JOIN warehouses w ON w.id = b.location_id"
                    + " WHERE b.merchant_id = :bar ORDER BY i.item_name, b.location_id", Map.of("bar", bar),
                    (rs, n) -> PrefillRow.choice(rs.getString("item_id") + "|" + rs.getString("location_id"),
                            rs.getString("item_name") + "，库位 " + rs.getString("location_name"))));
        }
        return choices;
    }

    @Override
    public String systemPrompt() {
        return SYSTEM;
    }

    @Override
    public String prompt(PrefillBatch batch, List<PrefillRow> rows) {
        Map<String, List<Map<String, String>>> choices = choices(batch);
        return StockItemPrefillScene.prompt(json, Map.of("粗类别", StockItemPrefillScene.labels(TYPES), "菜单分类",
                StockItemPrefillScene.labels(choices.get(MENU))), rows);
    }

    /** 模型就算给了售价也不收。 */
    @Override
    public Map<String, Suggestion> parse(PrefillBatch batch, List<PrefillRow> rows, JsonNode content) {
        Map<String, List<Map<String, String>>> choices = choices(batch);
        Set<String> taken = bars.listProducts(Optional.of(batch.merchantId())).stream().filter(one -> one.archivedAt() == null)
                .map(one -> PrefillScene.plain(one.productName())).collect(Collectors.toSet());
        return StockItemPrefillScene.parse(rows, content, (line, item) -> {
            Map<String, Object> values = new HashMap<>();
            Integer pour = line.contains("杯") ? StockItemPrefillScene.volume(line, item.path("pour_ml")) : null;
            String name = StockItemPrefillScene.name(line, item, pour);
            StockItemPrefillScene.put(values, NAME, name);
            StockItemPrefillScene.put(values, TYPE, ContractScopeGuard.productTypeCode(item.path("category").asText("")));
            StockItemPrefillScene.put(values, POUR, pour);
            String menu = PrefillScene.plain(item.path("menu_category").asText(""));
            StockItemPrefillScene.put(values, MENU, only(choices.get(MENU), menu::equals));
            if (name == null) {
                return new Suggestion(values, StockItemPrefillScene.reason(item, ""));
            }
            String plain = PrefillScene.plain(name);
            StockItemPrefillScene.put(values, CATALOG, only(choices.get(CATALOG), plain::equals));
            StockItemPrefillScene.put(values, STOCK, only(choices.get(STOCK), label -> label.startsWith(plain + PrefillScene.plain("，库位"))));
            return new Suggestion(values, StockItemPrefillScene.reason(item, taken.contains(plain) ? "本店已有同名商品；" : ""));
        });
    }

    /** 名称对得上、又只有一个的那一项；没有这一项权限的选项为空。 */
    private static String only(List<Map<String, String>> choices, Predicate<String> fits) {
        List<String> found = choices == null ? List.of() : choices.stream().filter(one -> fits.test(PrefillScene.plain(one.get("label"))))
                .map(one -> one.get("value")).toList();
        return found.size() == 1 ? found.getFirst() : null;
    }

    @Override
    public PrefillRow accept(PrefillBatch batch, PrefillRow row, Map<String, Object> values) {
        return StockItemPrefillScene.positive(PrefillScene.super.accept(batch, row, values), POUR);
    }

    @Override
    public void requireResult(PrefillBatch batch, PrefillRow row, String resultId) {
        if (menus.findProduct(resultId).filter(one -> batch.merchantId().equals(one.barId())).isEmpty()) {
            throw StockItemPrefillScene.mismatch(row);
        }
    }
}
