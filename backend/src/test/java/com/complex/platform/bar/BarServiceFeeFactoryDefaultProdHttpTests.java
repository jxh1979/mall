package com.complex.platform.bar;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

/**
 * 第 1059 条 1059-R1（BSM:1077「出厂默认 10%」「只对卡座类台位收取；散台与吧台位不收」）：综合体没配收费规则时卡座账单按 10% 收服务费，配了按配的。
 */
class BarServiceFeeFactoryDefaultProdHttpTests extends BarDepositProdHttpSupport {

    @BeforeEach
    void noChargeRuleYet() {
        jdbc.update("DELETE FROM bar_payroll_rules WHERE project_id = ?", project);
    }

    @Test
    void cardSeatBillsUseTheFactoryRateUntilOneIsApproved() throws Exception {
        assertThat(payable(firstBill("card_seat"))).as("卡座 1000 元加出厂 10%").isEqualTo(110_000L);
        assertThat(payable(firstBill("loose_table"))).as("散台不收").isEqualTo(100_000L);

        jdbc.update("""
                INSERT INTO bar_payroll_rules(id, rule_kind, project_id, merchant_id, effective_from, version, rule_json, reason, status,
                    platform_company_id, created_by)
                VALUES (?, 'charge', ?, NULL, ?, 'V0.01', ?::jsonb, '服务费 8%', 'approved', ?, 'usr_dep')
                """, "bpr_fee_" + s, project, java.sql.Date.valueOf(LocalDate.of(2020, 1, 1)),
                json.writeValueAsString(new BarPayrollRequests.RuleValues(800, 0, 2000, null, null, null, List.of())), company);
        String configured = firstBill("card_seat");
        assertThat(payable(configured)).as("配了 8% 之后").isEqualTo(108_000L);
        assertThat(jdbc.queryForObject("SELECT charge_rule_id FROM bar_payroll_bill_components WHERE source_bill_id = ?", String.class, configured))
                .isEqualTo("bpr_fee_" + s);
    }

    /** 没配规则时照样能作废重开；重开前退掉一件，服务费按剩下的消费算。 */
    @Test
    void reissuedBillChargesOnWhatIsLeft() throws Exception {
        String session = open("card_seat");
        String table = jdbc.queryForObject("SELECT table_id FROM bar_table_sessions WHERE id = ?", String.class, session);
        String order = order(table, 8, 2);
        String bill = bill(order);
        assertThat(payable(bill)).isEqualTo(110_000L);

        RequestPostProcessor supervisor = web.staff("usr_dep_sup_" + s, "staff", project, bar, "bar.bill.adjust", "bar.bill.anomaly.resolve");
        String path = "/api/v1/bar/bills/" + bill + "/anomaly";
        ok(send(supervisor, path, Map.of("idempotency_key", key("raise"), "reason", "多记了一件")));
        ok(send(supervisor, path + "/resolve", Map.of("idempotency_key", key("resolve"), "resolution", "voided_reversed", "reason", "核实多记，作废重开")));
        String extra = jdbc.queryForObject("SELECT id FROM bar_order_items WHERE order_id = ? AND quantity = 2", String.class, order);
        reviewed("/api/v1/bar/orders/" + order + "/void-item", "bar.order_item_void", Map.of("idempotency_key", key("void"),
                "order_item_id", extra, "reason", "多记的一件", "return_to_stock", false, "evidence_attachment_ids", List.of()));
        assertThat(payable(bill(order))).as("剩 800 元加 10%").isEqualTo(88_000L);
    }

    private String firstBill(String tableType) throws Exception {
        String session = open(tableType);
        return bill(order(jdbc.queryForObject("SELECT table_id FROM bar_table_sessions WHERE id = ?", String.class, session), 8, 2));
    }

    /** 开一台没有最低消费的台位，返回台次。 */
    private String open(String tableType) throws Exception {
        String table = table(0L);
        jdbc.update("UPDATE bar_tables SET table_type = ? WHERE id = ?", tableType, table);
        return ok(send(clerk, "/api/v1/bar/table-sessions", Map.of("idempotency_key", key("open"), "bar_id", bar, "table_id", table, "guest_count", 2)))
                .path("id").asText();
    }

    /** 两行干红（每瓶 100 元），8 瓶加 2 瓶共 1000 元。 */
    private String order(String table, int... bottles) throws Exception {
        JsonNode order = ok(send(clerk, "/api/v1/bar/orders", Map.of("idempotency_key", key("order"), "bar_id", bar, "table_id", table,
                "items", java.util.Arrays.stream(bottles).mapToObj(n -> Map.of("product_id", wine, "quantity", n)).toList())));
        return order.path("id").asText();
    }

    private long payable(String bill) {
        return jdbc.queryForObject("SELECT payable_amount_cent FROM bar_bills WHERE id = ?", Long.class, bill);
    }
}
