package com.complex.platform.voucher;

// 文件版本：V0.03

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.customer.PointsSettlementCenter;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DH 段第 395 条 E1P-R2（改-3、追-153、追-154、追-169～171）：积分兑换券发券时锁内部结算价、价目行与发券营业日，核销按锁定价结；
 * 这张券被已执行的追溯列过的，按最近一次追溯后的价（锁定三列不改，裁决 82）。不进 VoucherRepository：券实例接口不带成本价。
 * 第 527、531 条：出钱公司——积分兑换券也在发券时锁定，营销赠券随券定义的出资公司。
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

    /** 可选的出资公司。 */
    public record FundingEntity(String id, String name) {
    }

    /**
     * 价与价目行同一句取（券定义快照与价目转正同一事务同步），发券日按这张券结算商户的营业日（追-153）；出钱公司与当时生效的全国积分参数一并锁
     * （第 527 条，ENUM:81「发券时……锁定项目、价格、方案和成本承担版本」）。
     */
    public void lock(String instanceId, String merchantId, Instant issuedAt) {
        var center = pointsCenter.effective(issuedAt);
        jdbc.update("""
                UPDATE voucher_instances i
                   SET settlement_price_cent = d.internal_price_cent,
                       settlement_catalog_entry_id = (SELECT c.id FROM internal_price_catalog c
                                                       WHERE c.item_code = d.catalog_item_code AND c.is_draft = FALSE AND c.status = 'active'),
                       settlement_issue_date = :day,
                       settlement_payer_entity_id = :payer,
                       settlement_payer_config_id = :config
                  FROM voucher_definitions d
                 WHERE i.id = :id AND d.id = i.definition_id
                """, new MapSqlParameterSource().addValue("id", instanceId).addValue("day", businessDate(merchantId, issuedAt))
                .addValue("payer", center.map(c -> c.values().receiverEntityId()).orElse(null))
                .addValue("config", center.map(c -> c.id()).orElse(null)));
    }

    /** 停车抵免兑换券同样发券即锁（886-R5）：结算额由停车场按抵扣时长与每小时价算好给出，发券日按综合体营业日。 */
    public void lockParking(String instanceId, long amountCent, String priceEntryId, LocalDate issueDate, Instant issuedAt) {
        var center = pointsCenter.effective(issuedAt);
        jdbc.update("""
                UPDATE voucher_instances
                   SET settlement_price_cent = :amount, settlement_catalog_entry_id = :entry, settlement_issue_date = :day,
                       settlement_payer_entity_id = :payer, settlement_payer_config_id = :config
                 WHERE id = :id
                """, new MapSqlParameterSource().addValue("id", instanceId).addValue("amount", amountCent).addValue("entry", priceEntryId)
                .addValue("day", issueDate).addValue("payer", center.map(c -> c.values().receiverEntityId()).orElse(null))
                .addValue("config", center.map(c -> c.id()).orElse(null)));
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

    /** 积分兑换券由哪家公司出钱（追-175）：发券时锁定的全国积分结算中心；发券时没有生效的全国积分参数的，取核销时的。 */
    public String pointsPayer(String instanceId, Instant at) {
        return jdbc.queryForList("SELECT settlement_payer_entity_id FROM voucher_instances WHERE id = :id AND settlement_payer_entity_id IS NOT NULL",
                Map.of("id", instanceId), String.class).stream().findFirst().orElseGet(() -> pointsCenter.entityId(at));
    }

    /** 出钱公司就是该商户的经营公司：自己付给自己（JDQ2-02「两边都不计」）。 */
    public boolean ownCompany(String payerEntityId, String merchantId) {
        return payerEntityId != null && Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS (SELECT 1 FROM merchants WHERE id = :merchant AND business_entity_id = :payer)",
                Map.of("merchant", merchantId, "payer", payerEntityId), Boolean.class));
    }

    /** 新建券定义可选的出资公司：平台侧（merchantId 空）为全部在用的登记主体（BSM:1757），商户账号只有自己的经营公司。 */
    public List<FundingEntity> fundingEntities(String merchantId) {
        return jdbc.query("""
                SELECT id, entity_name FROM business_entities
                 WHERE status = 'active' AND (CAST(:merchant AS varchar) IS NULL
                    OR id = (SELECT m.business_entity_id FROM merchants m WHERE m.id = :merchant))
                 ORDER BY entity_name, id
                """, new MapSqlParameterSource("merchant", merchantId), (rs, i) -> new FundingEntity(rs.getString(1), rs.getString(2)));
    }
}
