package com.complex.platform.common;

// 文件版本：V0.01

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第 1100 条 1100-R1 真库结构：13 张表的上下限列可空、没有默认值（出厂行留空、不回填），上下限同空或同填，填了就须「最小边界≤下限≤取值≤上限≤最大边界」
 * （BSM:521；规矩 112）。写入放在保存点里，整个用例回滚。
 */
@SpringBootTest(properties = {
        "spring.datasource.url=${SETTLE_TEST_DB_URL:jdbc:postgresql://127.0.0.1:5432/complex_test}",
        "spring.datasource.username=complex",
        "spring.datasource.password=${COMPLEX_DATABASE_PASSWORD:complex_dev_pwd}"
})
@Transactional
class BusinessParameterBoundsSchemaJdbcTests {

    @Autowired private JdbcTemplate jdbc;
    @Autowired private PlatformTransactionManager transactions;

    /** columns、values 是造一行的最少列；inside、outside 是「下限, 上限」。 */
    record Pair(String table, String min, String max, String columns, String values, List<String> inside, List<String> outside) {
        @Override
        public String toString() {
            return table + "." + min + "（" + values + "）";
        }
    }

    static List<Pair> pairs() {
        String tax = "id, business_entity_id, income_type, tax_type, rounding_mode, applicable, rate_bps";
        String level = "id, level_code, level_name, level_rank, upgrade_threshold, point_multiplier_basis_points";
        String facility = "id, work_order_type, priority, response_minutes, handle_minutes";
        String price = "id, ticket_type_id, variant_type, price_mode, status, created_at, updated_at";
        return List.of(
                new Pair("property_fee_rates", "min_rate_per_square_meter_cent", "max_rate_per_square_meter_cent",
                        "id, project_id, rate_per_square_meter_cent", "'pb', 'pb', 500", List.of("0, 500", "500, 900"), List.of("-1, 500", "501, 900", "0, 499")),
                new Pair("settlement_tax_configs", "min_rate_bps", "max_rate_bps", tax, "'pb', 'pb', 'rent', 'vat', 'HALF_UP', TRUE, 600",
                        List.of("0, 10000", "600, 600"), List.of("-1, 600", "601, 900", "0, 599", "0, 10001")),
                new Pair("settlement_tax_configs", "min_rate_bps", "max_rate_bps", tax, "'pb', 'pb', 'rent', 'vat', 'HALF_UP', FALSE, 0",
                        List.of(), List.of("0, 0")),
                new Pair("channel_fee_configs", "min_fee_value", "max_fee_value", "id, channel, fee_bps", "'pb', 'pb', 60",
                        List.of("0, 10000", "60, 60"), List.of("-1, 60", "61, 90", "0, 59", "0, 10001")),
                new Pair("channel_fee_configs", "min_fee_value", "max_fee_value", "id, channel, fixed_amount_cent", "'pb', 'pb', 20000",
                        List.of("0, 30000"), List.of("0, 19999", "20001, 30000")),
                new Pair("comprehensive_service_fee_configs", "min_fee_value", "max_fee_value", "id, project_id, fee_bps", "'pb', 'pb', 2000",
                        List.of("0, 10000", "2000, 2000"), List.of("-1, 2000", "2001, 3000", "0, 1999", "0, 10001")),
                new Pair("comprehensive_service_fee_configs", "min_fee_value", "max_fee_value", "id, project_id, fixed_amount_cent", "'pb', 'pb', 20000",
                        List.of("0, 30000"), List.of("0, 19999", "20001, 30000")),
                new Pair("refund_authority_limits", "min_limit_amount_cent", "max_limit_amount_cent",
                        "id, subject_type, subject_id, refund_domain, limit_amount_cent", "'pb', 'staff', 'pb', 'all', 50000",
                        List.of("0, 50000"), List.of("-1, 50000", "50001, 90000", "0, 49999")),
                new Pair("customer_member_levels", "min_upgrade_threshold", "max_upgrade_threshold", level, "'pb', 'pb', '金卡', 99, 0, 12000",
                        List.of("0, 0", "0, 90000"), List.of("-1, 0", "1, 90000")),
                new Pair("customer_member_levels", "min_point_multiplier_basis_points", "max_point_multiplier_basis_points", level,
                        "'pb', 'pb', '金卡', 99, 0, 12000", List.of("1, 12000"), List.of("0, 12000", "12001, 20000", "1, 11999")),
                new Pair("customer_birthday_rules", "min_multiplier_basis_points", "max_multiplier_basis_points",
                        "id, rule_name, window_type, multiplier_basis_points", "'pb', '上下限回归', 'birthday_day', 20000",
                        List.of("10001, 20000"), List.of("10000, 20000", "20001, 30000", "10001, 19999")),
                new Pair("customer_check_in_tiers", "min_award_points", "max_award_points", "id, project_id, streak_days, award_points",
                        "'pb', 'pb', 7, 100", List.of("0, 100"), List.of("-1, 100", "101, 200", "0, 99")),
                new Pair("space_expiry_color_rules", "min_threshold_days", "max_threshold_days", "id, project_id, category_name, color, threshold_days",
                        "'pb', 'pb', '即将到期', '#F59E0B', 30", List.of("1, 30"), List.of("0, 30", "31, 60", "1, 29")),
                new Pair("merchant_service_work_order_policies", "min_handle_minutes", "max_handle_minutes", "work_order_type, priority, handle_minutes",
                        "'repair', 'low', 240", List.of("1, 240"), List.of("0, 240", "241, 300", "1, 239")),
                new Pair("facility_work_order_policy", "min_response_minutes", "max_response_minutes", facility, "'pb', 'cleaning', 'urgent', 30, 240",
                        List.of("1, 30"), List.of("0, 30", "31, 60", "1, 29")),
                new Pair("facility_work_order_policy", "min_handle_minutes", "max_handle_minutes", facility, "'pb', 'cleaning', 'urgent', 30, 240",
                        List.of("1, 240"), List.of("0, 240", "241, 300", "1, 239")),
                new Pair("facility_alarm_response_policies", "min_response_minutes", "max_response_minutes", "alarm_type, priority, response_minutes",
                        "'hvac', 'normal', 30", List.of("1, 30"), List.of("0, 30", "31, 60", "1, 29")),
                // 固定价按分存，299 元就是 29900，列宽要装得下；加减金额是负数。
                new Pair("ticket_price_rules", "min_value", "max_value", price, "'pb', 'pb', 'student', 'fixed_price', 'active', now(), now()",
                        List.of("29900, 500000.50", "-5000, -1000"), List.of("2, 1")));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("pairs")
    void boundsAreBothEmptyOrBothFilledAndHoldTheValue(Pair pair) {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM information_schema.columns WHERE table_name = ? AND column_name IN (?, ?)"
                + " AND is_nullable = 'YES' AND column_default IS NULL", Integer.class, pair.table(), pair.min(), pair.max())).isEqualTo(2);
        // 这三张表的键是固定的几格，先清空，免得撞上已有的行。
        for (String table : List.of("merchant_service_work_order_policies", "facility_work_order_policy", "facility_alarm_response_policies")) {
            jdbc.update("DELETE FROM " + table);
        }
        jdbc.update("INSERT INTO ticket_types (id, ticket_name, base_calendar_price_mode, status, created_at, updated_at)"
                + " VALUES ('pb', '上下限回归票', 'fixed', 'active', now(), now())");
        assertThatCode(() -> insert(pair, "NULL, NULL")).as("两列都空").doesNotThrowAnyException();
        for (String inside : pair.inside()) {
            assertThatCode(() -> insert(pair, inside)).as(inside).doesNotThrowAnyException();
        }
        for (String rejected : Stream.concat(Stream.of("1, NULL", "NULL, 1"), pair.outside().stream()).toList()) {
            assertThatThrownBy(() -> insert(pair, rejected)).as(rejected).hasMessageContaining("_bounds");
        }
    }

    private void insert(Pair pair, String bounds) {
        TransactionTemplate nested = new TransactionTemplate(transactions);
        nested.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        nested.executeWithoutResult(status -> {
            jdbc.update("INSERT INTO " + pair.table() + " (" + pair.columns() + ", " + pair.min() + ", " + pair.max() + ") VALUES ("
                    + pair.values() + ", " + bounds + ")");
            status.setRollbackOnly();
        });
    }
}
