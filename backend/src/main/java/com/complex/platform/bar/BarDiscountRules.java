package com.complex.platform.bar;

// 文件版本：V0.01

import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Component;

/** 第 1122 条（BSM:1070）：各综合体的折扣下限、岗位分档与原因分类。折数一律是最低付几成的万分比，八折＝8000。 */
@Component
public class BarDiscountRules {

    /** 能当场给折的六类岗位；配置表列名＝键＋_bps。 */
    public static final List<String> POSITIONS = List.of("store_manager", "owner", "marketing_head", "night_duty_manager",
            "entertainment_company_head", "project_head_or_above");

    private static final String IN_USE = "SELECT r.*, p.name AS project_name FROM bar_discount_rules r LEFT JOIN projects p ON p.id = r.project_id"
            + " WHERE r.status = 'active' AND NOT r.is_draft";

    private static final RowMapper<Rule> ROW = (r, n) -> {
        Map<String, Integer> floors = new LinkedHashMap<>();
        for (String position : POSITIONS) {
            floors.put(position, r.getInt(position + "_bps"));
        }
        return new Rule(r.getString("id"), r.getString("project_id"), r.getString("project_name"), r.getInt("floor_bps"),
                r.getObject("min_floor_bps", Integer.class), r.getObject("max_floor_bps", Integer.class), floors,
                List.of((String[]) r.getArray("reason_categories").getArray()), r.getObject("effective_from", LocalDate.class));
    };

    private final JdbcTemplate jdbc;

    public BarDiscountRules(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 在用的一份规则；综合体为空的是出厂那一份，没有上下限和生效日。 */
    public record Rule(String id, String projectId, String projectName, int floorBps, Integer minFloorBps, Integer maxFloorBps,
                       Map<String, Integer> positionFloors, List<String> reasonCategories, LocalDate effectiveFrom) {
    }

    /** 这个综合体现在按哪一份算：有自己的用自己的，没有用出厂的。 */
    public Rule rule(String projectId) {
        return jdbc.queryForObject(IN_USE + " AND (r.project_id = ? OR r.project_id IS NULL) ORDER BY r.project_id NULLS LAST LIMIT 1", ROW, projectId);
    }

    Rule rule(BarBillRecord bill) {
        return rule(project(bill));
    }

    /** 账单算哪个综合体的：桌台所在铺位的，没有就按酒吧所属的。 */
    String project(BarBillRecord bill) {
        return jdbc.queryForObject("SELECT COALESCE((SELECT s.project_id FROM bar_tables t JOIN spaces s ON s.id = t.space_id WHERE t.id = ?),"
                + " (SELECT project_id FROM merchants WHERE id = ?))", String.class, bill.tableId(), bill.merchantId());
    }

    /** 全部在用的，出厂那一份在最前；调用方按本人够得着的综合体过滤。 */
    public List<Rule> inUse() {
        return jdbc.query(IN_USE + " ORDER BY p.name NULLS FIRST, r.id", ROW);
    }
}
