package com.complex.platform.voucher;

// 文件版本：V0.01

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.customer.PointsSettlementCenter;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DH 段第 395 条 E1P-R2（改-3、追-153、追-154、追-169～171）：积分兑换券发券时锁内部结算价、价目行与发券营业日，核销按锁定价结；
 * 这张券被已执行的追溯列过的，按最近一次追溯后的价（锁定三列不改，裁决 82）。不进 VoucherRepository：券实例接口不带成本价。
 */
@Component
public class VoucherSettlementPrice {

    private final NamedParameterJdbcTemplate jdbc;
    private final BusinessDayResolver businessDays;
    private final PointsSettlementCenter pointsCenter;

    public VoucherSettlementPrice(NamedParameterJdbcTemplate jdbc, BusinessDayResolver businessDays, PointsSettlementCenter pointsCenter) {
        this.jdbc = jdbc;
        this.businessDays = businessDays;
        this.pointsCenter = pointsCenter;
    }

    /** 价与价目行同一句取（券定义快照与价目转正同一事务同步），发券日按这张券结算商户的营业日（追-153）。 */
    public void lock(String instanceId, String merchantId, Instant issuedAt) {
        jdbc.update("""
                UPDATE voucher_instances i
                   SET settlement_price_cent = d.internal_price_cent,
                       settlement_catalog_entry_id = (SELECT c.id FROM internal_price_catalog c
                                                       WHERE c.item_code = d.catalog_item_code AND c.is_draft = FALSE AND c.status = 'active'),
                       settlement_issue_date = :day
                  FROM voucher_definitions d
                 WHERE i.id = :id AND d.id = i.definition_id
                """, Map.of("id", instanceId, "day", businessDate(merchantId, issuedAt)));
    }

    /** 核销结算价：最近一次已执行追溯列过这张券的取追溯后的价，否则取锁定价；没锁价返回空（追-154）。 */
    public Long price(String instanceId) {
        return jdbc.query("""
                SELECT COALESCE((SELECT x.retro_amount_cent FROM settlement_config_retro_items x
                                   JOIN settlement_config_retro_applications a ON a.id = x.application_id AND a.status = 'executed'
                                  WHERE x.phase = 'executed' AND x.document_type = 'points_voucher' AND x.document_id = v.id
                                  ORDER BY a.executed_at DESC, a.id DESC LIMIT 1), v.settlement_price_cent)
                  FROM voucher_instances v WHERE v.id = :id
                """, Map.of("id", instanceId), (rs, i) -> (Long) rs.getObject(1, Long.class)).stream().findFirst().orElse(null);
    }

    public LocalDate businessDate(String merchantId, Instant at) {
        return businessDays.merchantBusinessDate(null, merchantId, at);
    }

    /** 出这笔钱的公司：积分兑换券＝全国积分结算中心；营销赠券为空（追-175）。 */
    public String payer(String sourceType, Instant at) {
        return "points_redemption".equals(sourceType) ? pointsCenter.entityId(at) : null;
    }
}
