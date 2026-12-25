package com.complex.platform.bar;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;

import com.complex.platform.support.AdmissionReviewFixture;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第 680 条（规矩 3「它是可以做所有操作的……他不需要任何人批准，可以直接操作」；BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批」）：
 * 最高权限不挂商户，也能给任一酒吧开单、结账、反结、退品、沽清、关掉免到 0 的账单；别家酒吧的收银照旧 403。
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
        ok(send(master, "/api/v1/bar/orders/" + seat.order() + "/void-item", returned(seat, bill)));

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

    /** 另一家酒吧的收银：开单、结账、反结、退品、沽清、减免都办不了，账单与商品没动。 */
    @Test
    void aCashierOfAnotherBarIsStillRefused() throws Exception {
        String elsewhere = "dep_bar2_" + s;
        jdbc.update("INSERT INTO merchants(id,merchant_name,merchant_type,business_entity_id,contract_entity_id,settlement_entity_id,project_id,status,created_at,updated_at)"
                + " VALUES(?,?,'bar',?,?,?,?,'active',now(),now())", elsewhere, "隔壁酒吧" + s, company, company, company, project);
        String id = "usr_dep_next_" + s;
        RequestPostProcessor other = new AdmissionReviewFixture(jdbc).webApplicant(web, id, "usr_dep_nmgr_" + s, project, elsewhere, "bar.order.create",
                "finance.payment.register", "bar.bill.reopen", "bar.order_item.void", "bar.product.sold_out", "bar.bill.adjust");
        Seat seat = seat(0, 2, 1);
        refused(other, id, "/api/v1/bar/orders/" + seat.order() + "/bill", Map.of("idempotency_key", key("bill")));
        String bill = bill(seat.order());
        refused(other, id, "/api/v1/bar/bills/" + bill + "/adjustments", waiver(30_000L));
        refused(other, id, "/api/v1/bar/bills/" + bill + "/settle", cash(30_000L));
        settle(bill, 30_000L);
        refused(other, id, "/api/v1/bar/bills/" + bill + "/reopen", Map.of("idempotency_key", key("reopen"), "reason", "重开"));
        refused(other, id, "/api/v1/bar/orders/" + seat.order() + "/void-item", returned(seat, bill));
        refused(other, id, "/api/v1/bar/products/" + wine + "/sold-out", soldOut());

        assertThat(payable(bill)).isEqualTo(30_000L);
        assertThat(jdbc.queryForObject("SELECT sold_out FROM bar_products WHERE id = ?", Boolean.class, wine)).isFalse();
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
