package com.complex.platform.bar;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;

import com.fasterxml.jackson.databind.JsonNode;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletResponse;

/**
 * 在账单上整张退款（BSM:1071「凡属于服务费、小费与表演报酬的部分……一律按订单最终保留收入重新计算并冲回差额」；BSM:1065「不退款——该笔金额留在本台位账上」）：
 * 退商品要一并退掉它那份服务费，退少了不放行；留在台上不退的商品，服务费也不退。包厢，出厂 10%，每瓶 100 元；「1000＋100」即 1000 元酒水加 100 元服务费。
 */
class BarBillRefundServiceFeeProdHttpTests extends BarDepositProdHttpSupport {

    @BeforeEach
    void chargeAndRefund() {
        chargeTenPercent();
        allowRefunds();
    }

    /** 1000＋100 付清：只退 200 不放行，一并退 20 才行；接着再退 300＋30，员工月结只剩 50。 */
    @Test
    void theFeeOfTheReturnedGoodsGoesBackWithThem() throws Exception {
        shareAll();
        Seat seat = seat(0, 10);
        String bill = bill(seat.order());
        settle(bill, 110_000L);

        tooLittle(requestRefund(bill, Map.of(bill, 20_000L)), "20.00", bill);
        assertThat(refundDue()).as("没放行").isZero();

        refundWithFee(bill, bill, 20_000L, 2_000L);
        assertThat(refundDue()).isEqualTo(22_000L);
        assertThat(source(bill, bill)).containsExactly(80_000L, 8_000L);
        refundWithFee(bill, bill, 30_000L, 3_000L);
        assertThat(refundDue()).isEqualTo(55_000L);

        paidBack();
        ok(close(seat.session()));
        assertThat(paidOut()).as("月结").isEqualTo(Map.of(bill, 5_000L));
    }

    /** 用券 200、商品实付 800：全退时服务费 100 也要全退。 */
    @Test
    void afterAVoucherReturningAllTheGoodsReturnsAllTheFee() throws Exception {
        String bill = bill(seat(0, 10).order());
        String key = key("settle");
        ok(send(clerk, "/api/v1/bar/bills/" + bill + "/settle", Map.of("idempotency_key", key, "payment_id", key, "settlement_amount_cent", 90_000,
                "payment_channel", "cash", "voucher_instance_id", voucher(20_000L))));

        tooLittle(requestRefund(bill, bill, 80_000L, 8_000L), "100.00", bill);
        refundWithFee(bill, bill, 80_000L, 10_000L);
        assertThat(payable(bill)).isZero();
    }

    /** 1000 拆出 500 各自付清，服务费都在原单上：原单退 500 至少退 50，子单退 500 没有服务费可退、照常办。 */
    @Test
    void aSplitBillIsMeasuredAgainstTheWholeOrder() throws Exception {
        String bill = bill(seat(0, 10).order());
        String part = split(bill, 50_000L);
        settle(bill, 60_000L);
        settle(part, 50_000L);

        assertThat(source(bill, bill)).as("拆出去的也算在内").containsExactly(100_000L, 10_000L);
        tooLittle(requestRefund(bill, Map.of(bill, 50_000L)), "50.00", bill);
        refundWithFee(bill, bill, 50_000L, 5_000L);
        refund(part, Map.of(bill, 50_000L));
        assertThat(refundDue()).isEqualTo(105_000L);
    }

    /** 拆出的 500 作废后重开，重开那张不再收服务费：原单退 200 按整张订单的 1000 算，至少退 20，不是 40。 */
    @Test
    void aReopenedPartWithoutAFeeStillCounts() throws Exception {
        Seat seat = seat(0, 10);
        String bill = bill(seat.order());
        voidAndReverse(split(bill, 50_000L));
        String again = bill(seat.order());
        settle(bill, 60_000L);
        settle(again, 50_000L);

        tooLittle(requestRefund(bill, bill, 20_000L, 1_000L), "20.00", bill);
        refundWithFee(bill, bill, 20_000L, 2_000L);
        assertThat(refundDue()).isEqualTo(22_000L);
    }

    /** 甲桌 1000、乙桌 600 合着付清：各按自己那张原账单算；多退服务费照旧可以。 */
    @Test
    void mergedTablesEachReturnTheirOwnFee() throws Exception {
        String primary = bill(seat(0, 10).order());
        String own = bill(seat(0, 6).order());
        mergeBills(primary, own);
        settle(primary, 176_000L);

        tooLittle(requestRefund(primary, Map.of(own, 20_000L)), "20.00", own);
        refundWithFee(primary, own, 20_000L, 3_000L);
        refundWithFee(primary, primary, 50_000L, 5_000L);
        assertThat(source(primary, own)).containsExactly(40_000L, 3_000L);
        assertThat(source(primary, primary)).containsExactly(50_000L, 5_000L);
        assertThat(refundDue()).isEqualTo(78_000L);
    }

    /**
     * 800＋80 付清后转到低消 1000 的台，补足 200 另开一张（补足不收服务费），再点 400＋40：首单退 300 至少退 30，按 1000 算的 24 不够；
     * 补足的钱先退过 100 也一样。
     */
    @Test
    void theMinimumSpendTopUpCarriesNoFee() throws Exception {
        Seat seat = seat(80_000L, 8);
        String bill = bill(seat.order());
        settle(bill, 88_000L);
        String bigger = table(100_000L);
        transfer(seat.session(), bigger);
        String topUp = topUp(bill, 20_000L).path("bill_id").asText();
        assertThat(topUp).as("前置：另开的补足账单").isNotEqualTo(bill);
        settle(topUp, 20_000L);
        settle(bill(order(bigger, 4)), 44_000L);

        assertThat(source(bill, bill)).containsExactly(80_000L, 8_000L);
        refund(topUp, Map.of(topUp, 10_000L));
        tooLittle(requestRefund(bill, bill, 30_000L, 2_400L), "30.00", bill);
        refundWithFee(bill, bill, 30_000L, 3_000L);
        assertThat(refundDue()).isEqualTo(43_000L);
    }

    /** 首单没付就转台，补足 200 记在同一张账单上：退 300 同样至少退 30。 */
    @Test
    void theTopUpOnTheSameBillCarriesNoFeeEither() throws Exception {
        Seat seat = seat(80_000L, 8);
        String bill = bill(seat.order());
        String bigger = table(100_000L);
        transfer(seat.session(), bigger);
        assertThat(topUp(bill, 20_000L).path("bill_id").asText()).as("前置：补在原账单上").isEqualTo(bill);
        settle(bill, 108_000L);
        settle(bill(order(bigger, 3)), 33_000L);

        assertThat(source(bill, bill)).containsExactly(80_000L, 8_000L);
        tooLittle(requestRefund(bill, bill, 30_000L, 2_400L), "30.00", bill);
        refundWithFee(bill, bill, 30_000L, 3_000L);
        assertThat(refundDue()).isEqualTo(33_000L);
    }

    /** 散台没收服务费：只退商品照常办。 */
    @Test
    void aLooseTableOnlyReturnsTheGoods() throws Exception {
        Seat seat = seat(0, 10);
        jdbc.update("UPDATE bar_tables SET table_type = 'loose_table' WHERE id = ?", seat.table());
        String bill = bill(seat.order());
        settle(bill, 100_000L);

        refund(bill, Map.of(bill, 20_000L));
        assertThat(refundDue()).isEqualTo(20_000L);
    }

    /** 低消 900，退 200＋20：退 100＋10，另外 100 留在台上；再退 100 全留下，一分服务费不退。 */
    @Test
    void goodsKeptForTheMinimumSpendKeepTheirFee() throws Exception {
        String bill = bill(seat(90_000L, 10).order());
        settle(bill, 110_000L);

        refundWithFee(bill, bill, 20_000L, 2_000L);
        assertThat(refundDue()).isEqualTo(11_000L);
        assertThat(retained()).isEqualTo(Map.of(bill, 10_000L));
        assertThat(source(bill, bill)).containsExactly(90_000L, 9_000L);

        refundWithFee(bill, bill, 10_000L, 1_000L);
        assertThat(refundDue()).as("没再退").isEqualTo(11_000L);
        assertThat(retained()).isEqualTo(Map.of(bill, 20_000L));
        assertThat(source(bill, bill)).containsExactly(90_000L, 9_000L);
    }

    // ---------- 动作与取数 ----------

    private void tooLittle(MockHttpServletResponse response, String yuan, String source) throws Exception {
        rejected(response, 409, "BAR_REFUND_SERVICE_FEE_SHORT");
        assertThat(json.readTree(response.getContentAsString(StandardCharsets.UTF_8)).path("message").asText()).contains(yuan, source);
    }

    /** 退款页上这张原账单的现净商品额与尚可退的服务费。 */
    private List<Long> source(String bill, String source) throws Exception {
        for (JsonNode row : ok(mockMvc.perform(get("/api/v1/bar/bills/" + bill + "/refund-context").with(clerk)).andReturn().getResponse()).path("sources")) {
            if (source.equals(row.path("source_bill_id").asText())) {
                return List.of(row.path("net_goods_cent").asLong(), row.path("remaining_service_fee_cent").asLong());
            }
        }
        throw new AssertionError("退款页没有这张原账单");
    }

    /** 财务把挂出的退款应付都付掉。 */
    private void paidBack() {
        jdbc.update("INSERT INTO ar_ap_payments(id,ar_ap_item_id,amount_cent,payment_method,payment_time,created_at)"
                + " SELECT 'dep_paid_' || id, id, amount_cent, 'cash', now(), now() FROM ar_ap_items WHERE merchant_id = ? AND source_type = 'refund'", bar);
    }
}
