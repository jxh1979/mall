package com.complex.platform.voucher;

// 文件版本：V0.01

import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第 886 条（BSM:1437「停车费只能用停车抵免券抵扣」；BSM:826「虚拟券默认不可转赠」）：每个综合体唯一一条停车抵免券定义，
 * 随停车参数保存生成；没有发券商户、不按券面结算、没有有效期。
 */
@Component
public class ParkingVoucherDefinitions {

    private final JdbcTemplate jdbc;

    public ParkingVoucherDefinitions(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** 本综合体停车抵免券定义的编号。 */
    public static String id(String projectId) {
        return "vdef_parking_" + UUID.nameUUIDFromBytes(projectId.getBytes(StandardCharsets.UTF_8)).toString().replace("-", "");
    }

    /** 没有就建，已有的只改名称；返回编号。 */
    public String save(String projectId, String name) {
        jdbc.update("""
                INSERT INTO voucher_definitions (id, name, voucher_kind, redeem_method, settlement_mode, status, transferable, created_at, updated_at)
                VALUES (?,?,'parking','parking_payment','none','active',FALSE,now(),now())
                ON CONFLICT (id) DO UPDATE SET name=EXCLUDED.name, updated_at=now()""", id(projectId), name);
        return id(projectId);
    }
}
