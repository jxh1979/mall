package com.complex.platform.bar;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第 1054 条（BSM:1080「将同一酒吧内另一张未支付、未结算账单合入主账单」；PGM:303「同一个操作被重复提交，系统只认一次」）：
 * 合单的主单收完钱又被「作废并冲正」后，副单那部分消费没有收到钱，再点「生成账单」不是重复提交。
 */
class BarMergedBillReissueProdHttpTests extends BarDepositProdHttpSupport {

    @Test
    void theMergedOrderGetsItsOwnBillBackAfterThePrimaryIsVoided() throws Exception {
        String primary = bill(seat(0, 3).order());
        String mergedOrder = seat(0, 2).order();
        String merged = bill(mergedOrder);
        mergeBills(primary, merged);
        settle(primary, 50_000L);
        voidAndReverse(primary);

        JsonNode again = reissue(mergedOrder);
        assertThat(again.path("payable_amount_cent").asLong()).as("副单重开的账单").isEqualTo(20_000L);
        assertThat(again.path("payment_status").asText()).isEqualTo("unpaid");
        assertThat(again.path("id").asText()).isNotEqualTo(merged);

        settle(again.path("id").asText(), 20_000L);
        assertThat(jdbc.queryForMap("SELECT payment_status, paid_amount_cent FROM bar_bills WHERE id = ?", again.path("id").asText()))
                .containsEntry("payment_status", "paid").containsEntry("paid_amount_cent", 20_000L);
    }

    /**
     * BSM:1065「以该笔留款抵付的部分不重复收款」：低消 100 元的台付清 1 瓶后退掉，100 元留在本台；再点 2 瓶抵用后只应付 100 元。
     * 这张账单先并给中间单、中间单再并给主单，主单收完钱又作废并冲正，重开仍先抵那 100 元，而且只抵一次。
     */
    @Test
    void theReissuedBillStillDeductsTheRetainedAmountItHadUsed() throws Exception {
        Seat seat = seat(10_000L, 1);
        String first = bill(seat.order());
        settle(first, 10_000L);
        voidOnlyItem(seat.order(), first);
        String sideOrder = order(seat.table(), 2);
        String side = bill(sideOrder);
        assertThat(payable(side)).as("前置：200 元抵掉 100 元留款").isEqualTo(10_000L);
        String middle = bill(seat(0, 1).order());
        String primary = bill(seat(0, 3).order());
        mergeBills(middle, side);
        mergeBills(primary, middle);
        settle(primary, 50_000L);
        voidAndReverse(primary);

        String again = reissue(sideOrder).path("id").asText();
        assertThat(payable(again)).as("副单重开仍抵 100 元留款").isEqualTo(10_000L);
        settle(again, 10_000L);
        assertThat(payable(bill(order(seat.table(), 1)))).as("留款只抵一次").isEqualTo(10_000L);
    }

    /** 同上：副单没付钱就退掉 1 瓶，100 元留在应付里随合单收走；主单作废时已连同退回，本台下一单不能再拿它抵。 */
    @Test
    void theRetainedAmountRefundedWithThePrimaryIsNotDeductedAgain() throws Exception {
        Seat seat = seat(10_000L, 1);
        String side = bill(seat.order());
        voidOnlyItem(seat.order(), side);
        assertThat(payable(side)).as("前置：退掉的 100 元留在应付里").isEqualTo(10_000L);
        String primary = bill(seat(0, 3).order());
        mergeBills(primary, side);
        settle(primary, 40_000L);
        voidAndReverse(primary);

        assertThat(payable(bill(order(seat.table(), 2)))).as("新点 2 瓶全额应付").isEqualTo(20_000L);
    }

    /**
     * BSM:1065「不足最低消费的要补足」：点了 900 元的台转到低消 1000 元的包厢，补足 100 元后并给主单；主单收完钱又作废并冲正，补的 100 元也退了。
     * 副单重开只有 900 元，仍差 100 元，补足才能结。
     */
    @Test
    void theToppedUpAmountRefundedWithThePrimaryHasToBeToppedUpAgain() throws Exception {
        Seat seat = seat(0, 9);
        String side = bill(seat.order());
        transfer(seat.session(), table(100_000L));
        topUp(side, 10_000L);
        assertThat(payable(side)).as("前置：900 元加补足 100 元").isEqualTo(100_000L);
        String primary = bill(seat(0, 3).order());
        mergeBills(primary, side);
        settle(primary, 130_000L);
        voidAndReverse(primary);

        String again = reissue(seat.order()).path("id").asText();
        assertThat(payable(again)).as("副单重开的账单").isEqualTo(90_000L);
        String key = key("settle");
        rejected(send(clerk, "/api/v1/bar/bills/" + again + "/settle", Map.of("idempotency_key", key, "payment_id", key,
                "settlement_amount_cent", 90_000L, "payment_channel", "cash")), 409, "BAR_MIN_CONSUMPTION_NOT_MET");
        topUp(again, 10_000L);
        settle(again, 100_000L);
        assertThat(jdbc.queryForObject("SELECT payment_status FROM bar_bills WHERE id = ?", String.class, again)).isEqualTo("paid");
    }

    private void topUp(String bill, long amountCent) throws Exception {
        ok(send(clerk, "/api/v1/bar/bills/" + bill + "/adjustments", Map.of("idempotency_key", key("top-up"), "adjustment_type", "min_spend_top_up",
                "amount_cent", amountCent, "reason", "结账补足低消差额")));
    }

    /** 后台「转台」：接手服务员为本酒吧在岗、目标台位点位此刻有班次的员工。 */
    private void transfer(String session, String target) throws Exception {
        jdbc.update("INSERT INTO staff_profiles(id,project_id,merchant_id,user_id,name,company_id,registration_status,status,employment_status,"
                + "is_sales_position,created_at,updated_at) VALUES(?,?,?,?,?,?,'approved','active','employed',false,now(),now())",
                "pro_dep_" + s, project, bar, clerkId, "当班服务员" + s, company);
        jdbc.update("INSERT INTO staff_shift_schedules(id,user_id,work_date,start_at,end_at,point_space_ids,created_by,project_id)"
                + " VALUES(?,?,current_date,now() - interval '2 hours',now() + interval '4 hours',jsonb_build_array(?::text),?,?)",
                "sft_dep_" + s, clerkId, space, clerkId, project);
        ok(send(clerk, "/api/v1/bar/table-sessions/" + session + "/transfer", Map.of("idempotency_key", key("transfer"),
                "target_table_id", target, "target_service_staff_id", clerkId, "reason", "客人换大台", "session_version", version(session))));
    }

    private void voidAndReverse(String bill) throws Exception {
        RequestPostProcessor supervisor = web.staff("usr_dep_sup_" + s, "staff", project, bar, "bar.bill.adjust", "bar.bill.anomaly.resolve");
        String path = "/api/v1/bar/bills/" + bill + "/anomaly";
        ok(send(supervisor, path, Map.of("idempotency_key", key("raise"), "reason", "两桌记错了")));
        ok(send(supervisor, path + "/resolve", Map.of("idempotency_key", key("resolve"), "resolution", "voided_reversed", "reason", "核实记错，作废并冲正")));
    }

    private JsonNode reissue(String order) throws Exception {
        return ok(send(clerk, "/api/v1/bar/orders/" + order + "/bill", Map.of("idempotency_key", key("bill"))));
    }

    private long payable(String bill) {
        return jdbc.queryForObject("SELECT payable_amount_cent FROM bar_bills WHERE id = ?", Long.class, bill);
    }

    /** 退掉这张订单唯一的一条明细，钱算在 bill 上。 */
    private void voidOnlyItem(String order, String bill) throws Exception {
        reviewed("/api/v1/bar/orders/" + order + "/void-item", "bar.order_item_void", Map.of("idempotency_key", key("void"),
                "order_item_id", jdbc.queryForObject("SELECT id FROM bar_order_items WHERE order_id = ?", String.class, order),
                "reason", "客人退掉未上的酒", "return_to_stock", false, "bill_id", bill));
    }
}
