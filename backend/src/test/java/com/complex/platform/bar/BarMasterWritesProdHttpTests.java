package com.complex.platform.bar;

// 文件版本：V0.02

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

import com.complex.platform.support.AdmissionReviewFixture;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 680 条（规矩 3「它是可以做所有操作的……他不需要任何人批准，可以直接操作」；BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批」）：
 * 最高权限不挂商户，也能给任一酒吧开单、结账、反结、退品、沽清、关掉免到 0 的账单，本人退品当场批准；别家酒吧的收银照旧 403。
 * 第 594、1129 条：商品、分类、套餐、订台的存档与取消存档，商品、分类、套餐的新建与维护，最高权限同样直接办。
 * 回滚：最高权限登录落下的账号会撞别的登录用例。
 */
@Transactional
class BarMasterWritesProdHttpTests extends BarDepositProdHttpSupport {

    /** 300 元一单从开单办到退品：开单、结账、反结、再结、退 100。 */
    @Test
    void theMasterRunsABillFromOpeningToReturn() throws Exception {
        RequestPostProcessor master = web.master();
        Seat seat = seat(0, 2, 1);

        String bill = ok(send(master, "/api/v1/bar/orders/" + seat.order() + "/bill", Map.of("idempotency_key", key("bill")))).path("id").asText();
        assertThat(ok(send(master, "/api/v1/bar/bills/" + bill + "/settle", cash(30_000L))).path("settlement_status").asText()).isEqualTo("settled");
        ok(send(master, "/api/v1/bar/bills/" + bill + "/reopen", Map.of("idempotency_key", key("reopen"), "reason", "收错渠道，重开再收")));
        ok(send(master, "/api/v1/bar/bills/" + bill + "/settle", cash(30_000L)));
        assertThat(ok(send(master, "/api/v1/bar/orders/" + seat.order() + "/void-item", returned(seat, bill))).path("status").asText())
                .as("本人退品不等别人批").isEqualTo("approved");

        assertThat(payable(bill)).isEqualTo(20_000L);
        assertThat(refundDue()).isEqualTo(10_000L);
    }

    /** 300 元付清后收银退 1 瓶 100、当场生效；最高权限驳回，应付加回 300，对冲应收落在这家酒吧和它的综合体名下。 */
    @Test
    void theMasterRejectsAReturnOnAPaidBill() throws Exception {
        Seat seat = seat(0, 2, 1);
        String bill = bill(seat.order());
        settle(bill, 30_000L);
        allowRefunds();
        String request = voidLine(seat.order(), bill, 1);
        assertThat(payable(bill)).as("前置：退品当场生效").isEqualTo(20_000L);

        ok(send(web.master(), "/api/v1/bar/order-item-voids/" + request + "/decision",
                Map.of("idempotency_key", key("decide"), "decision", "rejected", "reason", "核对过现场")));

        assertThat(payable(bill)).isEqualTo(30_000L);
        assertThat(jdbc.queryForList("SELECT merchant_id, project_id, amount_cent FROM ar_ap_items WHERE direction = 'receivable' AND source_type = 'refund'"
                + " AND source_id IN (SELECT id FROM bar_bill_adjustments WHERE bill_id = ?)", bill))
                .containsExactly(Map.of("merchant_id", bar, "project_id", project, "amount_cent", 10_000L));
    }

    /** 整单免到 0：再点一次结账把单关掉。 */
    @Test
    void theMasterClosesABillWaivedToNothing() throws Exception {
        RequestPostProcessor master = web.master();
        String bill = bill(seat(0, 2).order());
        ok(send(master, "/api/v1/bar/bills/" + bill + "/adjustments", waiver(20_000L)));

        assertThat(ok(send(master, "/api/v1/bar/bills/" + bill + "/settle", cash(0L))).path("settlement_status").asText()).isEqualTo("settled");
    }

    /** 临时沽清当场生效。 */
    @Test
    void theMasterMarksAProductSoldOut() throws Exception {
        assertThat(ok(send(web.master(), "/api/v1/bar/products/" + wine + "/sold-out", soldOut())).path("sold_out").asBoolean()).isTrue();
    }

    /** 已送达的高价值酒：最高权限凭照片和视频退 1 瓶，减额、回库、明细作废当场生效。 */
    @Test
    void theMasterReturnsAHighValueBottleOnTheSpot() throws Exception {
        Seat seat = servedFromStock();
        String bill = bill(seat.order());
        int stock = stock();
        RequestPostProcessor master = web.master();

        JsonNode done = ok(send(master, "/api/v1/bar/orders/" + seat.order() + "/void-item", highValue(seat, bill,
                upload(master, "现场照片.jpg", "image/jpeg"), upload(master, "现场视频.mp4", "video/mp4"))));

        assertThat(done.path("approval_mode").asText()).as("前置：高价值退品").isEqualTo("approval_first");
        assertThat(done.path("status").asText()).as("本人退品不等别人批").isEqualTo("approved");
        assertThat(payable(bill)).isEqualTo(20_000L);
        assertThat(stock()).as("回库 1 瓶").isEqualTo(stock + 1);
        assertThat(jdbc.queryForObject("SELECT sum(quantity) FROM inventory_stock_movements WHERE item_id = ? AND business_type = 'bar_order_item_void'",
                Integer.class, "dep_item_" + s)).isEqualTo(1);
        assertThat(voided(seat)).isTrue();
    }

    /** 高价值退品缺视频，最高权限也退不了，什么都不动。 */
    @Test
    void theMasterStillNeedsTheVideoForAHighValueReturn() throws Exception {
        Seat seat = servedFromStock();
        String bill = bill(seat.order());
        int stock = stock();
        RequestPostProcessor master = web.master();

        rejected(send(master, "/api/v1/bar/orders/" + seat.order() + "/void-item", highValue(seat, bill,
                upload(master, "现场照片.jpg", "image/jpeg"))), 400, "EVIDENCE_PHOTO_VIDEO_REQUIRED");

        assertThat(payable(bill)).isEqualTo(30_000L);
        assertThat(stock()).isEqualTo(stock);
        assertThat(voided(seat)).isFalse();
    }

    /** 收银自己退、自己批，照旧不行。 */
    @Test
    void aCashierStillCannotApproveTheirOwnReturn() throws Exception {
        Seat seat = seat(0, 2, 1);
        String request = voidLine(seat.order(), bill(seat.order()), 1);
        grant("bar.order_item.void_decide");

        rejected(send(clerk, "/api/v1/bar/order-item-voids/" + request + "/decision",
                Map.of("idempotency_key", key("decide"), "decision", "approved", "reason", "核对过现场")), 409, "BAR_ORDER_ITEM_VOID_SELF_APPROVAL");
    }

    /** 商品、分类、套餐、订台各存档一次再取消存档；前三类再走一次批量存档。 */
    @Test
    void theMasterArchivesAndRestoresTheCatalogOfAnyBar() throws Exception {
        RequestPostProcessor master = web.master();
        String category = "dep_cat_" + s;
        String combo = "dep_combo_" + s;
        jdbc.update("INSERT INTO bar_product_categories(id,bar_id,merchant_id,category_name,sort_order,status,created_at,updated_at)"
                + " VALUES(?,?,?,'葡萄酒',0,'active',now(),now())", category, bar, bar);
        jdbc.update("INSERT INTO bar_combos(id,bar_id,merchant_id,combo_name,price_cent,status,created_at,updated_at)"
                + " VALUES(?,?,?,'双人套餐',18000,'active',now(),now())", combo, bar, bar);
        Map<String, String> catalog = new LinkedHashMap<>();
        catalog.put("/api/v1/bar/catalog/products/" + wine, "bar_products");
        catalog.put("/api/v1/bar/catalog/categories/" + category, "bar_product_categories");
        catalog.put("/api/v1/bar/catalog/combos/" + combo, "bar_combos");
        catalog.put("/api/v1/bar/reservations/" + reservation(table(0)), "bar_reservations");
        for (Map.Entry<String, String> one : catalog.entrySet()) {
            ok(send(master, one.getKey() + "/archive", Map.of("reason", "换季下架")));
            assertThat(archived(one.getValue(), one.getKey())).as(one.getKey()).isTrue();
            ok(send(master, one.getKey() + "/unarchive", Map.of()));
            assertThat(archived(one.getValue(), one.getKey())).as(one.getKey()).isFalse();
        }

        for (Map.Entry<String, String> batch : Map.of("bar_product", wine, "bar_category", category, "bar_combo", combo).entrySet()) {
            assertThat(ok(send(master, "/api/v1/ops/batch-archives", Map.of("idempotency_key", key("batch"), "kind", batch.getKey(),
                    "item_ids", List.of(batch.getValue()), "reason", "换季下架"))).path("status").asText()).as(batch.getKey()).isEqualTo("executed");
        }
        assertThat(archived("bar_products", wine) && archived("bar_product_categories", category) && archived("bar_combos", combo)).isTrue();
    }

    /** 最高权限选了这家酒吧：新建分类和商品、给商品设分类和图片、建套餐，都归这家酒吧，本店员工看得到。 */
    @Test
    void theMasterBuildsTheCatalogOfTheChosenBar() throws Exception {
        RequestPostProcessor master = web.master();
        String category = ok(send(master, "/api/v1/bar/catalog/categories", Map.of("bar_id", bar, "category_name", "威士忌" + s))).path("id").asText();
        String product = ok(send(master, "/api/v1/bar/products", Map.of("idempotency_key", key("product"), "bar_id", bar, "product_name", "单一麦芽" + s,
                "category", "spirit", "price_cent", 8_800))).path("id").asText();
        ok(send(master, "/api/v1/bar/catalog/products/" + product + "/category", Map.of("category_id", category)));
        byte[] png = {(byte) 0x89, 'P', 'N', 'G', '\r', '\n', 0x1a, '\n', 1, 2, 3};
        ok(mockMvc.perform(multipart("/api/v1/bar/catalog/images").file(new MockMultipartFile("file", "malt.png", "image/png", png))
                .param("product_id", product).with(master)).andReturn().getResponse());
        String combo = ok(send(master, "/api/v1/bar/catalog/combos", Map.of("bar_id", bar, "combo_name", "双人套餐" + s, "price_cent", 15_000,
                "items", List.of(Map.of("product_id", product, "quantity", 2))))).path("id").asText();

        assertThat(jdbc.queryForList("SELECT merchant_id FROM bar_product_categories WHERE id = ? UNION ALL SELECT merchant_id FROM bar_products WHERE id = ?"
                + " UNION ALL SELECT merchant_id FROM bar_combos WHERE id = ?", String.class, category, product, combo)).containsExactly(bar, bar, bar);
        grant("bar.product.view", "bar.category.view", "bar.combo.view");
        JsonNode shown = ok(mockMvc.perform(get("/api/v1/bar/catalog/products").param("bar_id", bar).param("category_id", category).with(clerk))
                .andReturn().getResponse());
        assertThat(shown.path(0).path("id").asText()).isEqualTo(product);
        assertThat(shown.path(0).path("image_url").asText()).startsWith("bar-images/");
        assertThat(ok(mockMvc.perform(get("/api/v1/bar/catalog/categories").with(clerk)).andReturn().getResponse()).toString()).contains(category);
        assertThat(ok(mockMvc.perform(get("/api/v1/bar/catalog/combos").with(clerk)).andReturn().getResponse()).toString()).contains(combo);
    }

    /** 另一家酒吧的收银：开单、结账、反结、退品、沽清、减免、存档都办不了，账单与商品没动。 */
    @Test
    void aCashierOfAnotherBarIsStillRefused() throws Exception {
        String elsewhere = "dep_bar2_" + s;
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,contract_entity_id,settlement_entity_id,project_id,status,created_at,updated_at)"
                + " VALUES(?,?,'bar',?,?,?,?,'active',now(),now())", elsewhere, "隔壁酒吧" + s, company, company, company, project);
        String id = "usr_dep_next_" + s;
        RequestPostProcessor other = new AdmissionReviewFixture(jdbc).webApplicant(web, id, "usr_dep_nmgr_" + s, project, elsewhere, "bar.order.create",
                "finance.payment.register", "bar.bill.reopen", "bar.order_item.void", "bar.product.sold_out", "bar.bill.adjust", "bar.product.manage");
        Seat seat = seat(0, 2, 1);
        refused(other, id, "/api/v1/bar/orders/" + seat.order() + "/bill", Map.of("idempotency_key", key("bill")));
        String bill = bill(seat.order());
        refused(other, id, "/api/v1/bar/bills/" + bill + "/adjustments", waiver(30_000L));
        refused(other, id, "/api/v1/bar/bills/" + bill + "/settle", cash(30_000L));
        settle(bill, 30_000L);
        refused(other, id, "/api/v1/bar/bills/" + bill + "/reopen", Map.of("idempotency_key", key("reopen"), "reason", "重开"));
        refused(other, id, "/api/v1/bar/orders/" + seat.order() + "/void-item", returned(seat, bill));
        refused(other, id, "/api/v1/bar/products/" + wine + "/sold-out", soldOut());
        rejected(send(other, "/api/v1/bar/catalog/products/" + wine + "/archive", Map.of("reason", "换季下架")), 403, "BAR_MERCHANT_SCOPE");

        assertThat(payable(bill)).isEqualTo(30_000L);
        assertThat(jdbc.queryForObject("SELECT sold_out FROM bar_products WHERE id = ?", Boolean.class, wine)).isFalse();
        assertThat(archived("bar_products", wine)).isFalse();
    }

    /** 干红挂上库存（10 瓶、没录到货价，按高价值办）；开一台点 2 瓶加 1 瓶，1 瓶那行已送到。 */
    private Seat servedFromStock() throws Exception {
        String goods = "dep_item_" + s;
        String shelf = "dep_shelf_" + s;
        jdbc.update("INSERT INTO inventory_items(id,item_name,item_type,unit,min_quantity,status,merchant_id,created_at,updated_at)"
                + " VALUES(?,'干红','liquor','瓶',0,'active',?,now(),now())", goods, bar);
        jdbc.update("INSERT INTO inventory_stock_balances(id,item_id,location_id,quantity,reserved_quantity,available_quantity,merchant_id,project_id,updated_at)"
                + " VALUES(?,?,?,10,0,10,?,?,now())", "dep_bal_" + s, goods, shelf, bar, project);
        jdbc.update("UPDATE bar_products SET inventory_item_id = ?, stock_location_id = ?, stock_deduction_required = TRUE WHERE id = ?", goods, shelf, wine);
        Seat seat = seat(0, 2, 1);
        jdbc.update("UPDATE bar_order_items SET delivery_status = 'delivered', delivered_at = now() WHERE order_id = ? AND quantity = 1", seat.order());
        return seat;
    }

    private Map<String, Object> highValue(Seat seat, String bill, String... evidence) {
        Map<String, Object> body = returned(seat, bill);
        body.put("reason_code", "customer_change");
        body.put("return_to_stock", true);
        body.put("evidence_attachment_ids", List.of(evidence));
        return body;
    }

    private int stock() {
        return jdbc.queryForObject("SELECT quantity FROM inventory_stock_balances WHERE item_id = ?", Integer.class, "dep_item_" + s);
    }

    private boolean voided(Seat seat) {
        return jdbc.queryForObject("SELECT voided FROM bar_order_items WHERE order_id = ? AND quantity = 1", Boolean.class, seat.order());
    }

    /** idOrPath 的末段是编号。 */
    private boolean archived(String table, String idOrPath) {
        return jdbc.queryForObject("SELECT archived_at IS NOT NULL FROM " + table + " WHERE id = ?", Boolean.class,
                idOrPath.substring(idOrPath.lastIndexOf('/') + 1));
    }

    // ---------- 请求 ----------

    private Map<String, Object> cash(long amountCent) {
        String key = key("settle");
        return Map.of("idempotency_key", key, "payment_id", key, "settlement_amount_cent", amountCent, "payment_channel", "cash");
    }

    /** 退掉那行 1 瓶的干红，从 bill 上减。 */
    private Map<String, Object> returned(Seat seat, String bill) {
        return new LinkedHashMap<>(Map.of("idempotency_key", key("void"), "reason", "客人退掉未上的酒", "return_to_stock", false, "bill_id", bill,
                "order_item_id", jdbc.queryForObject("SELECT id FROM bar_order_items WHERE order_id = ? AND quantity = 1", String.class, seat.order())));
    }

    private Map<String, Object> soldOut() {
        return Map.of("idempotency_key", key("sold-out"), "sold_out", true, "sold_out_type", "temporary", "reason", "今天卖完了");
    }

    /** 须主管复核的先批准再原样提交，最后都落在商户归属这一关。 */
    private void refused(RequestPostProcessor who, String id, String path, Map<String, Object> body) throws Exception {
        MockHttpServletResponse response = send(who, path, body);
        if (response.getStatus() == 409) {
            assertThat(jdbc.update("UPDATE supervisor_review_decisions SET review_status = 'approved', decision = 'approved', reviewer_level = 3"
                    + " WHERE initiated_by = ? AND review_status = 'pending_review'", id)).as(path).isEqualTo(1);
            response = send(who, path, body);
        }
        rejected(response, 403, "CROSS_MERCHANT_FORBIDDEN");
    }
}
