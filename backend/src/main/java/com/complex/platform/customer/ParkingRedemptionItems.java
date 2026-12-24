package com.complex.platform.customer;

// 文件版本：V0.01

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** 第 886 条（BSM:1437「用积分兑换」）：每个综合体唯一一条停车抵免券兑换目录项，随停车参数保存生成；虚拟券没有货品。 */
@Component
public class ParkingRedemptionItems {

    private final JdbcTemplate jdbc;

    public ParkingRedemptionItems(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 本综合体停车抵免券兑换目录项的编号。 */
    public static String id(String projectId) {
        return "crci_parking_" + UUID.nameUUIDFromBytes(projectId.getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
    }

    /** 没有就建，已有的只改名称与所需积分。 */
    public void save(String projectId, String voucherDefinitionId, String name, long pointsCost) {
        jdbc.update("""
                INSERT INTO customer_redemption_catalog_items (id, item_name, item_type, points_cost, status, project_id, voucher_definition_id, created_at, updated_at)
                VALUES (?,?,'parking_voucher',?,'active',?,?,now(),now())
                ON CONFLICT (id) DO UPDATE SET item_name=EXCLUDED.item_name, points_cost=EXCLUDED.points_cost, updated_at=now()""",
                id(projectId), name, pointsCost, projectId, voucherDefinitionId);
    }
}
