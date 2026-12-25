package com.complex.platform.settlement;

// 文件版本：V0.30

import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.LocalZone;
import java.time.LocalDate;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

/**
 * 结算配置中心批1 写入面仓储(§2/§3/§5):配置类型的落草案(Path 2 并存)+ 复核转正 + 软删 + 待复核草案聚合。
 * 批1 收 8 类;V340(P0-D/CFG-01)追加「卡座提成费率 / 积分累计率」2 类(积分累计率第十八批 CB 段第 397 条已撤下,表留库、无读写)。
 *
 * <p><b>Path 2 落草案</b>:INSERT is_draft=TRUE,ON CONFLICT(scope 表达式, is_draft) WHERE status='active' DO UPDATE ——
 * 命中「同 scope 的草案槽」则覆盖草案,<b>不动生效行</b>(is_draft=FALSE);读侧 finder 仍读生效行 → 编辑期保值。
 * upsert 一律 RETURNING id 返回<b>真实落地行 id</b>(ON CONFLICT 命中时保留首行 id),供审计 business_id 用(§7)。
 * <p><b>Path 2 转正</b>(activateSingleRowDraft)= @Transactional 换行:旧生效行<b>软替换</b>(status→inactive,留库不物理删)
 * → 翻草案为生效;非草案/不存在 → 0 行。<p>表名 + scope 列均取自内部白名单枚举(非用户输入),无注入面。
 * <p>抽成规则变更按批准所在地月份的次月首日生效；初始规则保留合同起始日期，其他配置日期行为不变。
 */
// ponytail: 单写入面仓储,无接口(one impl);6 张单行表用显式 upsert(payload 各异),转正走 scope 列驱动的通用换行。
@Repository
public class JdbcSettlementConfigWriteRepository {

    /** 单行 scope 配置类型 → 白名单表名 + scope 列(用于通用转正换行的「同 scope」匹配)。 */
    public enum SingleRowConfig {
        // S4:原 RETENTION(platform_retention_rules)已下线——留存与门票综合服务费为同一项,表随 V370 停用。
        DISTRIBUTION_METHOD("ticket_distribution_configs", "distribution_method", List.of("project_id")),
        MERCHANT_RATE("ticket_distribution_merchant_rates", "merchant_rate", List.of("project_id", "merchant_id")),
        // S2(V365):第三维换成票种(原权益类型)——业务人员按票种谈费率、按票种对账。
        COMPREHENSIVE_SERVICE_FEE("comprehensive_service_fee_configs", "comprehensive_service_fee",
                List.of("project_id", "merchant_id", "ticket_type_id")),
        COMBO_DISCOUNT("ticket_combo_discount_configs", "combo_discount", List.of("project_id")),
        // 第十八批第 3 条(V555):渠道费用分通路费/销售渠道费两层,同项目同渠道码两层各一行。
        CHANNEL_FEE("channel_fee_configs", "channel_fee", List.of("project_id", "fee_layer", "channel")),
        // V340（P0-D/CFG-01）：提成费率按 项目 × 商户 × 角色档。同 Path 2 草案/转正范式。
        //   第十八批 CB 段第 397 条（BSM:822「商户消费按商户所属业态的全国有效规则计算」）：积分累计率业务不读，已撤下（表与种子留库）。
        COMMISSION_RATE("bar_commission_rate_configs", "commission_rate",
                List.of("project_id", "merchant_id", "role_type")),
        // 第十八批第 24 条：全平台统一「高价值物品」判定阈值（退酒/报损/盘点差异共用）只一行（项目、商户为空）；
        //   草案经最高权限审批批准后由本通用换行转正（SettlementConfigWriteService.highValueThresholdDecided）。
        HIGH_VALUE_THRESHOLD("high_value_thresholds", "high_value_threshold",
                List.of("project_id", "merchant_id")),
        // V346（P0-E）：营业额抽成规则收进配置中心草案闸。scope = 合同 × 商户
        //（同合同同商户的旧生效规则在转正时软替换；写面在 FinanceService.createTurnoverRentRule，本处只做转正/软删）。
        TURNOVER_RENT_RULE("turnover_rent_rules", "turnover_rent_rule",
                List.of("contract_id", "merchant_id")),
        // S6（V373）：赠送权益预扣规则按 项目 × 票种（留空=该层通用）。同 Path 2 草案/转正范式。
        PASS_GIFT_COST("pass_gift_cost_configs", "pass_gift_cost",
                List.of("project_id", "ticket_type_id")),
        // 批10/E（V379）：内部结算 SKU 目录条目。scope = item_code（条目稳定业务键，业务表引用它）；
        // 同 code 旧生效行在转正时软替换 inactive（留库即价格版本史）。转正后的快照传播见
        // SettlementConfigWriteService.activateDraft 专案分支（propagateCatalogPriceToSnapshots）。
        INTERNAL_PRICE_ITEM("internal_price_catalog", "internal_price_item",
                List.of("item_code")),
        // 第十八批 CB 段第 398 条 398-R1（BSM:521「必须填写生效起始日期，并先存为草案、经高敏权限“转正”审批通过后按指定日期生效」；
        //   「无法判断是否涉及钱的，一律按涉及钱处理。」）：通票分账通告期全平台一行（无范围列）、非积分商户账单异议期按项目。
        COMMISSION_NOTICE_PERIOD("bar_commission_notice_periods", "commission_notice_period", List.of("merchant_id")),
        NOTICE_PERIOD("ticket_distribution_notice_period", "distribution_notice_period", List.of()),
        OBJECTION_PERIOD("settlement_objection_period_policy", "objection_period", List.of("project_id")),
        // 第 1139 条 1139-R1：结算规则生效日期范围，一个综合体一份。
        EFFECTIVE_DATE_RANGE("settlement_effective_date_ranges", "effective_date_range", List.of("project_id")),
        // 第 1136 条：在业务页维护的钱数，草案由各自的保存口落，本处管转正、撤回与到日起用。
        PROPERTY_FEE_RATE("property_fee_rates", "property_fee_rate", List.of("project_id")),
        REFUND_AUTHORITY_LIMIT("refund_authority_limits", "refund_authority_limit",
                List.of("subject_type", "subject_id", "refund_domain", "project_id")),
        MEMBER_LEVEL("customer_member_levels", "member_level", List.of("level_code")),
        CHECK_IN_TIER("customer_check_in_tiers", "check_in_tier", List.of("project_id", "streak_days")),
        BIRTHDAY_RULE("customer_birthday_rules", "birthday_rule", List.of()),
        // 第 1122 条 1122-R2：现场打折的下限、岗位分档与原因分类，一个综合体一份。
        BAR_DISCOUNT_RULE("bar_discount_rules", "bar_discount_rule", List.of("project_id")),
        // NEW4-R1：收入归属，草案由 RevenueStreamAttributionRepository 落。
        REVENUE_STREAM_ATTRIBUTION("revenue_stream_attribution", "revenue_stream_attribution", List.of("project_id", "revenue_stream"));

        private final String table;
        private final String configType;
        private final List<String> scopeColumns;

        SingleRowConfig(String table, String configType, List<String> scopeColumns) {
            this.table = table;
            this.configType = configType;
            this.scopeColumns = scopeColumns;
        }

        /** 白名单表名(供 V340 软删/审计取表名;非用户输入)。 */
        public String table() {
            return table;
        }

        /** 转正端点用的配置类型（下划线）；第十八批 DP 段第 512 条 512-R1 另作超池审批申请的改动类型。 */
        public String configType() {
            return configType;
        }

        /** 转正泛化端点 configType(下划线)→ 白名单枚举;未知→400(不含 giveaway)。 */
        public static SingleRowConfig fromConfigType(String configType) {
            for (SingleRowConfig c : values()) {
                if (c.configType.equals(configType)) {
                    return c;
                }
            }
            throw ApiException.badRequest("UNKNOWN_CONFIG_TYPE", "未知/不支持转正的配置类型:" + configType);
        }
    }

    /** 1122-R2：草案 d 动了折扣下限或它的上下限——和它起用时要替下的那一版比，还没有自己的规则的一律算动了（出厂那份没有上下限）。 */
    private static final String DISCOUNT_FLOOR_CHANGED = """
            NOT EXISTS (SELECT 1 FROM (SELECT v.floor_bps, v.min_floor_bps, v.max_floor_bps FROM bar_discount_rules v
                          WHERE v.project_id = d.project_id AND NOT v.is_draft AND v.status IN ('active', 'scheduled') AND v.effective_from <= d.effective_from
                          ORDER BY v.effective_from DESC, v.updated_at DESC LIMIT 1) replaced
                WHERE (replaced.floor_bps, replaced.min_floor_bps, replaced.max_floor_bps) = (d.floor_bps, d.min_floor_bps, d.max_floor_bps))""";

    private final NamedParameterJdbcTemplate jdbcTemplate;

    public JdbcSettlementConfigWriteRepository(NamedParameterJdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    // ================= §2 落草案(Path 2 upsert:草案槽覆盖,不动生效行;RETURNING 真实 id)=================

    public String upsertDistributionMethodDraft(String id, String projectId, String methodType,
                                                int specialApprovalTermValue, String specialApprovalTermUnit,
                                                int specialApprovalTermMinValue, int specialApprovalTermMaxValue,
                                                LocalDate effectiveFrom, String updatedBy) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO ticket_distribution_configs
                    (id, project_id, method_type, special_approval_term_value, special_approval_term_unit,
                     special_approval_term_min_value, special_approval_term_max_value,
                     effective_from, status, is_draft, updated_by, updated_at)
                VALUES (:id, :project_id, :method_type, :term_value, :term_unit, :term_min, :term_max,
                        :effective_from, 'active', TRUE, :updated_by, now())
                ON CONFLICT (COALESCE(project_id, '__DEFAULT__'), is_draft) WHERE status = 'active' DO UPDATE SET
                    method_type = EXCLUDED.method_type,
                    special_approval_term_value = EXCLUDED.special_approval_term_value,
                    special_approval_term_unit = EXCLUDED.special_approval_term_unit,
                    special_approval_term_min_value = EXCLUDED.special_approval_term_min_value,
                    special_approval_term_max_value = EXCLUDED.special_approval_term_max_value,
                    effective_from = EXCLUDED.effective_from,
                    updated_by = EXCLUDED.updated_by,
                    updated_at = now()
                RETURNING id
                """, new MapSqlParameterSource()
                .addValue("id", id).addValue("project_id", projectId).addValue("method_type", methodType)
                .addValue("term_value", specialApprovalTermValue).addValue("term_unit", specialApprovalTermUnit)
                .addValue("term_min", specialApprovalTermMinValue).addValue("term_max", specialApprovalTermMaxValue)
                .addValue("effective_from", effectiveFrom)
                .addValue("updated_by", updatedBy), String.class);
    }

    public String upsertMerchantRateDraft(String id, String projectId, String merchantId, String ruleType,
                                          Long perGuestCent, Long fixedAmountCent, String updatedBy) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO ticket_distribution_merchant_rates
                    (id, project_id, merchant_id, rule_type, per_guest_cent, fixed_amount_cent, status, is_draft, updated_by, updated_at)
                VALUES (:id, :project_id, :merchant_id, :rule_type, :per_guest_cent, :fixed_amount_cent, 'active', TRUE, :updated_by, now())
                ON CONFLICT (COALESCE(project_id, '__DEFAULT__'), merchant_id, is_draft) WHERE status = 'active' DO UPDATE SET
                    rule_type = EXCLUDED.rule_type,
                    per_guest_cent = EXCLUDED.per_guest_cent,
                    fixed_amount_cent = EXCLUDED.fixed_amount_cent,
                    updated_by = EXCLUDED.updated_by,
                    updated_at = now()
                RETURNING id
                """, new MapSqlParameterSource()
                .addValue("id", id).addValue("project_id", projectId).addValue("merchant_id", merchantId)
                .addValue("rule_type", ruleType)
                .addValue("per_guest_cent", perGuestCent).addValue("fixed_amount_cent", fixedAmountCent)
                .addValue("updated_by", updatedBy), String.class);
    }

    public String upsertComprehensiveServiceFeeDraft(String id, String projectId, String merchantId,
                                                     String ticketTypeId, int feeBps, Long fixedAmountCent,
                                                     Long monthlyCapAmountCent, Long minFeeValue, Long maxFeeValue,
                                                     LocalDate effectiveFrom, String updatedBy) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO comprehensive_service_fee_configs
                    (id, project_id, merchant_id, ticket_type_id, fee_bps, fixed_amount_cent,
                     monthly_cap_amount_cent, min_fee_value, max_fee_value, effective_from, status, is_draft, updated_by, updated_at)
                VALUES (:id, :project_id, :merchant_id, :ticket_type_id, :fee_bps, :fixed_amount_cent,
                        :monthly_cap_amount_cent, :min_fee_value, :max_fee_value, :effective_from, 'active', TRUE, :updated_by, now())
                ON CONFLICT (COALESCE(project_id, '__DEFAULT__'), COALESCE(merchant_id, '__ANY__'),
                             COALESCE(ticket_type_id, '__ANY__'), is_draft) WHERE status = 'active' DO UPDATE SET
                    fee_bps = EXCLUDED.fee_bps,
                    fixed_amount_cent = EXCLUDED.fixed_amount_cent,
                    monthly_cap_amount_cent = EXCLUDED.monthly_cap_amount_cent,
                    min_fee_value = EXCLUDED.min_fee_value,
                    max_fee_value = EXCLUDED.max_fee_value,
                    effective_from = EXCLUDED.effective_from,
                    updated_by = EXCLUDED.updated_by,
                    updated_at = now()
                RETURNING id
                """, new MapSqlParameterSource()
                .addValue("id", id).addValue("project_id", projectId).addValue("merchant_id", merchantId)
                .addValue("ticket_type_id", ticketTypeId).addValue("fee_bps", feeBps).addValue("effective_from", effectiveFrom)
                .addValue("fixed_amount_cent", fixedAmountCent)
                .addValue("monthly_cap_amount_cent", monthlyCapAmountCent)
                .addValue("min_fee_value", minFeeValue).addValue("max_fee_value", maxFeeValue)
                .addValue("updated_by", updatedBy), String.class);
    }

    /** S2:票种存在性(供综合服务费费率规则写入前校验,把坏 id 拦成中文 400 而不是撞 FK 抛 500)。 */
    public boolean ticketTypeExists(String ticketTypeId) {
        Integer hit = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM ticket_types WHERE id = :id",
                new MapSqlParameterSource().addValue("id", ticketTypeId), Integer.class);
        return hit != null && hit > 0;
    }

    /**
     * 通票凑整参数草案（全平台一行）：V369 凑整允许误差(分)、V661 误差上下限(第十八批 AW 段 339-R1)、V648 允许尾数(第十八批 AT 段 292-R1)。
     */
    public String upsertComboDiscountDraft(String id, long roundingToleranceCent, long roundingToleranceMinCent,
                                           long roundingToleranceMaxCent, String roundingAllowedEndings, LocalDate effectiveFrom,
                                           String updatedBy) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO ticket_combo_discount_configs
                    (id, project_id, rounding_tolerance_cent, rounding_tolerance_min_cent, rounding_tolerance_max_cent,
                     rounding_allowed_endings, effective_from, status, is_draft, updated_by, updated_at)
                VALUES (:id, NULL, :rounding_tolerance_cent, :rounding_tolerance_min_cent, :rounding_tolerance_max_cent,
                     :rounding_allowed_endings, :effective_from, 'active', TRUE, :updated_by, now())
                ON CONFLICT (COALESCE(project_id, '__DEFAULT__'), is_draft) WHERE status = 'active' DO UPDATE SET
                    rounding_tolerance_cent = EXCLUDED.rounding_tolerance_cent,
                    rounding_tolerance_min_cent = EXCLUDED.rounding_tolerance_min_cent,
                    rounding_tolerance_max_cent = EXCLUDED.rounding_tolerance_max_cent,
                    rounding_allowed_endings = EXCLUDED.rounding_allowed_endings,
                    effective_from = EXCLUDED.effective_from,
                    updated_by = EXCLUDED.updated_by,
                    updated_at = now()
                RETURNING id
                """, new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("rounding_tolerance_cent", roundingToleranceCent)
                .addValue("rounding_tolerance_min_cent", roundingToleranceMinCent)
                .addValue("rounding_tolerance_max_cent", roundingToleranceMaxCent)
                .addValue("rounding_allowed_endings", roundingAllowedEndings)
                .addValue("effective_from", effectiveFrom)
                .addValue("updated_by", updatedBy), String.class);
    }

    /** V381:同一草案槽再带「每张票固定金额」(分,与 fee_bps 二选一,写入面与 chk_cfc_fee_mode 双闸);V555 草案槽按费用层分开。 */
    public String upsertChannelFeeDraft(String id, String projectId, String feeLayer, String channel, int feeBps,
                                        Long fixedAmountCent, Long minFeeValue, Long maxFeeValue, LocalDate effectiveFrom, String updatedBy) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO channel_fee_configs
                    (id, project_id, fee_layer, channel, fee_bps, fixed_amount_cent, min_fee_value, max_fee_value, effective_from, status, is_draft, updated_by, updated_at)
                VALUES (:id, :project_id, :fee_layer, :channel, :fee_bps, :fixed_amount_cent, :min_fee_value, :max_fee_value, :effective_from, 'active', TRUE, :updated_by, now())
                ON CONFLICT (COALESCE(project_id, '__DEFAULT__'), fee_layer, COALESCE(channel, '__ALL__'), is_draft) WHERE status = 'active' DO UPDATE SET
                    fee_bps = EXCLUDED.fee_bps,
                    fixed_amount_cent = EXCLUDED.fixed_amount_cent,
                    min_fee_value = EXCLUDED.min_fee_value,
                    max_fee_value = EXCLUDED.max_fee_value,
                    effective_from = EXCLUDED.effective_from,
                    updated_by = EXCLUDED.updated_by,
                    updated_at = now()
                RETURNING id
                """, new MapSqlParameterSource()
                .addValue("id", id).addValue("project_id", projectId).addValue("fee_layer", feeLayer)
                .addValue("effective_from", effectiveFrom)
                .addValue("channel", channel)
                .addValue("fee_bps", feeBps).addValue("fixed_amount_cent", fixedAmountCent)
                .addValue("min_fee_value", minFeeValue).addValue("max_fee_value", maxFeeValue)
                .addValue("updated_by", updatedBy), String.class);
    }

    /** V340 卡座提成费率落草案(项目 × 商户 × 角色档;merchant_id NULL=该项目通用)。 */
    public String upsertCommissionRateDraft(String id, String projectId, String merchantId,
                                            String roleType, int rateBp, int minRateBp, int maxRateBp,
                                            LocalDate effectiveFrom, String updatedBy) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO bar_commission_rate_configs
                    (id, project_id, merchant_id, role_type, rate_bp, min_rate_bp, max_rate_bp, effective_from, status, is_draft, updated_by, updated_at)
                VALUES (:id, :project_id, :merchant_id, :role_type, :rate_bp, :min_rate_bp, :max_rate_bp, :effective_from, 'active', TRUE, :updated_by, now())
                ON CONFLICT (COALESCE(project_id, '__DEFAULT__'), COALESCE(merchant_id, '__ANY__'),
                             role_type, is_draft) WHERE status = 'active' DO UPDATE SET
                    rate_bp = EXCLUDED.rate_bp,
                    min_rate_bp = EXCLUDED.min_rate_bp,
                    max_rate_bp = EXCLUDED.max_rate_bp,
                    effective_from = EXCLUDED.effective_from,
                    updated_by = EXCLUDED.updated_by,
                    updated_at = now()
                RETURNING id
                """, new MapSqlParameterSource()
                .addValue("id", id).addValue("project_id", projectId).addValue("merchant_id", merchantId)
                .addValue("role_type", roleType).addValue("rate_bp", rateBp).addValue("min_rate_bp", minRateBp)
                .addValue("max_rate_bp", maxRateBp).addValue("effective_from", effectiveFrom)
                .addValue("updated_by", updatedBy), String.class);
    }

    /**
     * S6(V373)赠送权益预扣规则落草案(项目 × 票种;两留空=平台默认)。两模式二选一:
     * by_item 按件计(整额必 NULL,票面推导);by_ticket_amount 按票计(整额必填 ≥0)——服务层已校验,DB CHECK 兜底。
     */
    public String upsertPassGiftCostDraft(String id, String projectId, String ticketTypeId,
                                          String predeductMode, Long ticketGiftAmountCent,
                                          Long ticketGiftAmountMinCent, Long ticketGiftAmountMaxCent,
                                          String varianceHandling, LocalDate effectiveFrom,
                                          String updatedBy) {
        // 第十八批 DH 段第 395 条 E1-GC-R5（追-136）：按票计整额的下限、上限随草案落库（V776 chk_pgc_bounds 兜底）。
        // 第十八批 DO 段第 521 条 521-R1（追-143「格子删掉」）：每月封顶不再写（列留着，V861 注释已下线）。
        return jdbcTemplate.queryForObject("""
                INSERT INTO pass_gift_cost_configs
                    (id, project_id, ticket_type_id, prededuct_mode, ticket_gift_amount_cent,
                     ticket_gift_amount_min_cent, ticket_gift_amount_max_cent,
                     variance_handling, effective_from, status, is_draft, updated_by, updated_at)
                VALUES (:id, :project_id, :ticket_type_id, :prededuct_mode, :ticket_gift_amount_cent,
                     :ticket_gift_amount_min_cent, :ticket_gift_amount_max_cent,
                     :variance_handling, :effective_from, 'active', TRUE, :updated_by, now())
                ON CONFLICT (COALESCE(project_id, '__DEFAULT__'), COALESCE(ticket_type_id, '__ANY__'),
                             is_draft) WHERE status = 'active' DO UPDATE SET
                    prededuct_mode = EXCLUDED.prededuct_mode,
                    ticket_gift_amount_cent = EXCLUDED.ticket_gift_amount_cent,
                    ticket_gift_amount_min_cent = EXCLUDED.ticket_gift_amount_min_cent,
                    ticket_gift_amount_max_cent = EXCLUDED.ticket_gift_amount_max_cent,
                    variance_handling = EXCLUDED.variance_handling,
                    effective_from = EXCLUDED.effective_from,
                    updated_by = EXCLUDED.updated_by,
                    updated_at = now()
                RETURNING id
                """, new MapSqlParameterSource()
                .addValue("id", id).addValue("project_id", projectId).addValue("ticket_type_id", ticketTypeId)
                .addValue("prededuct_mode", predeductMode)
                .addValue("ticket_gift_amount_cent", ticketGiftAmountCent)
                .addValue("ticket_gift_amount_min_cent", ticketGiftAmountMinCent)
                .addValue("ticket_gift_amount_max_cent", ticketGiftAmountMaxCent)
                .addValue("variance_handling", varianceHandling)
                .addValue("effective_from", effectiveFrom)
                .addValue("updated_by", updatedBy), String.class);
    }

    /**
     * 第十八批第 24 条 全平台高价值判定阈值落草案（只一行全平台作用域，项目、商户为空）。单位：分，比的是最近一次实际到货价。
     * 已有一条在审草案即不写、返回 null（服务层据此 409，不覆盖在审草案）。
     */
    public String insertHighValueThresholdDraft(String id, long highValueThresholdCent, long minCent, long maxCent,
                                                LocalDate effectiveFrom, String updatedBy) {
        return jdbcTemplate.query("""
                INSERT INTO high_value_thresholds
                    (id, project_id, merchant_id, high_value_threshold_cent, high_value_threshold_min_cent,
                     high_value_threshold_max_cent, effective_from, status, is_draft, updated_by, updated_at)
                VALUES (:id, NULL, NULL, :high_value_threshold_cent, :min_cent, :max_cent, :effective_from, 'active', TRUE,
                        :updated_by, now())
                ON CONFLICT (COALESCE(project_id, '__DEFAULT__'), COALESCE(merchant_id, '__ANY__'),
                             is_draft) WHERE status = 'active' DO NOTHING
                RETURNING id
                """, new MapSqlParameterSource()
                .addValue("id", id)
                .addValue("high_value_threshold_cent", highValueThresholdCent)
                .addValue("min_cent", minCent).addValue("max_cent", maxCent).addValue("effective_from", effectiveFrom)
                .addValue("updated_by", updatedBy), rs -> rs.next() ? rs.getString(1) : null);
    }

    /** 第十八批第 24 条：草案回写最高权限审批单号。 */
    public void setHighValueThresholdReviewId(String id, String reviewId) {
        jdbcTemplate.update("UPDATE high_value_thresholds SET review_id = :review_id WHERE id = :id",
                new MapSqlParameterSource().addValue("id", id).addValue("review_id", reviewId));
    }

    /** 第十八批第 24 条：锁住在审草案并取其审批单号（不存在或已非在审草案返回 null）。 */
    public String lockHighValueThresholdDraftReviewId(String id) {
        return jdbcTemplate.query("""
                SELECT review_id FROM high_value_thresholds
                 WHERE id = :id AND is_draft = TRUE AND status = 'active'
                   FOR UPDATE
                """, new MapSqlParameterSource().addValue("id", id), rs -> rs.next() ? rs.getString(1) : null);
    }

    /** 第十八批第 24 条：当前生效的全平台阈值（审批原件的「变更前适用版本」）。 */
    public List<java.util.Map<String, Object>> listActiveHighValueThresholds() {
        return jdbcTemplate.queryForList("""
                SELECT id, high_value_threshold_cent, high_value_threshold_min_cent, high_value_threshold_max_cent
                  FROM high_value_thresholds
                 WHERE status = 'active' AND is_draft = FALSE AND project_id IS NULL AND merchant_id IS NULL
                """, new MapSqlParameterSource());
    }

    /**
     * 排名档位梯子落草案(§2:@Transactional 整套替换草案梯,不动生效梯)。
     * 先删该 scope 全部草案档位,再逐行插入新草案档位(is_draft=TRUE)。草案=未提交编辑,物理删无历史价值。
     */
    @Transactional
    public void replaceRankTierDrafts(String projectId, List<TierRow> tiers, String updatedBy) {
        jdbcTemplate.update("""
                DELETE FROM ticket_distribution_rank_tiers
                 WHERE is_draft = TRUE AND status = 'active'
                   AND COALESCE(project_id, '__DEFAULT__') = COALESCE(:project_id, '__DEFAULT__')
                """, new MapSqlParameterSource().addValue("project_id", projectId));
        for (TierRow t : tiers) {
            jdbcTemplate.update("""
                    INSERT INTO ticket_distribution_rank_tiers
                        (id, project_id, rank_from, rank_to, share_bps, status, is_draft, updated_by, updated_at)
                    VALUES (:id, :project_id, :rank_from, :rank_to, :share_bps, 'active', TRUE, :updated_by, now())
                    """, new MapSqlParameterSource()
                    .addValue("id", t.id()).addValue("project_id", projectId)
                    .addValue("rank_from", t.rankFrom()).addValue("rank_to", t.rankTo())
                    .addValue("share_bps", t.shareBps()).addValue("updated_by", updatedBy));
        }
    }

    // ================= 批10/E 内部结算 SKU 目录(V379/V380) =================

    /** 目录条目落草案(Path 2:草案槽覆盖,不动生效行)。新建与改价同一入口:item_code 新码=新建,既有码=改价草案。 */
    public String upsertInternalPriceItemDraft(String id, String itemCode, String merchantId, String providerEntityId, String category,
                                               String itemName, long priceCent, java.time.LocalDate effectiveFrom, String updatedBy) {
        return upsertInternalPriceItemDraft(id, itemCode, merchantId, providerEntityId, category, itemName, priceCent, effectiveFrom, updatedBy, null);
    }

    /** 第十八批 DH 段第 395 条 E1P-R3（追-172）：packQuantity 空＝新建为 1、已有草案沿用。 */
    public String upsertInternalPriceItemDraft(String id, String itemCode, String merchantId, String providerEntityId, String category,
                                               String itemName, long priceCent, java.time.LocalDate effectiveFrom, String updatedBy,
                                               Integer packQuantity) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO internal_price_catalog
                    (id, item_code, merchant_id, provider_entity_id, category, item_name, price_cent, status, is_draft, updated_by,
                     created_at, updated_at, effective_from, pack_quantity)
                VALUES (:id, :item_code, :merchant_id, :provider_entity_id, :category, :item_name, :price_cent, 'active', TRUE, :updated_by,
                        now(), now(), :effective_from, COALESCE(:pack_quantity, 1))
                ON CONFLICT (item_code, is_draft) WHERE status = 'active' DO UPDATE SET
                    merchant_id = EXCLUDED.merchant_id,
                    provider_entity_id = EXCLUDED.provider_entity_id,
                    category = EXCLUDED.category,
                    item_name = EXCLUDED.item_name,
                    price_cent = EXCLUDED.price_cent,
                    effective_from = EXCLUDED.effective_from,
                    pack_quantity = COALESCE(:pack_quantity, internal_price_catalog.pack_quantity),
                    updated_by = EXCLUDED.updated_by,
                    updated_at = now()
                RETURNING id
                """, new MapSqlParameterSource()
                .addValue("id", id).addValue("item_code", itemCode).addValue("merchant_id", merchantId)
                .addValue("provider_entity_id", providerEntityId).addValue("category", category).addValue("item_name", itemName).addValue("price_cent", priceCent)
                .addValue("effective_from", effectiveFrom).addValue("updated_by", updatedBy)
                .addValue("pack_quantity", packQuantity, java.sql.Types.INTEGER), String.class);
    }

    /** 第十八批 DH 段第 395 条 E1P-R3（追-172）：条目批过的每份件数（生效、待生效或已停用的非草案行）；空＝只有草案或没有此条目。 */
    public Integer catalogItemPack(String itemCode) {
        return jdbcTemplate.query("""
                SELECT pack_quantity FROM internal_price_catalog WHERE item_code = :item_code AND is_draft = FALSE
                 ORDER BY updated_at DESC LIMIT 1
                """, new MapSqlParameterSource().addValue("item_code", itemCode), rs -> rs.next() ? rs.getInt(1) : null);
    }

    /** 这一版是否已批过（生效、待生效或已停用的非草案行）。 */
    public boolean catalogVersionApproved(String id) {
        return Boolean.TRUE.equals(jdbcTemplate.queryForObject("SELECT EXISTS (SELECT 1 FROM internal_price_catalog WHERE id = :id AND is_draft = FALSE)",
                new MapSqlParameterSource().addValue("id", id), Boolean.class));
    }

    /**
     * 同 code 生效、待生效或草案行是否已被别的商户(或经营主体)占用(引用/新建守卫:一码一提供方,不得跨提供方复用)。
     * 第十八批 BA 段第 355 条 355-R1：待生效（scheduled）行也算，新条目第一版批准后、生效前同样可被引用。
     */
    public String catalogItemMerchant(String itemCode) {
        return jdbcTemplate.query("""
                SELECT COALESCE(merchant_id, provider_entity_id) FROM internal_price_catalog
                 WHERE item_code = :item_code AND status IN ('active', 'scheduled')
                 ORDER BY is_draft LIMIT 1
                """, new MapSqlParameterSource().addValue("item_code", itemCode),
                rs -> rs.next() ? rs.getString(1) : null);
    }

    /**
     * 目录三维筛选列表(商家硬绑定;业态 = merchants.merchant_type 随商家带出,V348 五值;品类独立标签)。
     * includeDrafts/includeArchived 供目录页草案队列与归档档查看;默认只看生效行。
     * 读端敏感:price 是否可见由 controller 层权限闸决定(无权限根本进不来本查询)。
     */
    public List<CatalogEntryRow> listCatalogEntries(String merchantId, String businessFormat, String category,
                                                    boolean includeDrafts, boolean includeArchived) {
        StringBuilder sql = new StringBuilder("""
                SELECT c.id, c.item_code, c.merchant_id, c.provider_entity_id, m.merchant_type AS business_format, c.category, c.item_name,
                       c.price_cent, c.status, c.is_draft, c.updated_by, c.updated_at, c.effective_from, c.pack_quantity
                  FROM internal_price_catalog c
                  LEFT JOIN merchants m ON m.id = c.merchant_id
                 WHERE 1 = 1
                """);
        MapSqlParameterSource params = new MapSqlParameterSource();
        if (!includeArchived) {
            sql.append(" AND c.status IN ('active', 'scheduled')"); // 355-R1：待生效版本随生效行列出
        }
        if (!includeDrafts) {
            sql.append(" AND c.is_draft = FALSE");
        }
        if (merchantId != null) {
            sql.append(" AND c.merchant_id = :merchant_id");
            params.addValue("merchant_id", merchantId);
        }
        if (businessFormat != null) {
            sql.append(" AND m.merchant_type = :business_format");
            params.addValue("business_format", businessFormat);
        }
        if (category != null) {
            sql.append(" AND c.category = :category");
            params.addValue("category", category);
        }
        sql.append(" ORDER BY c.is_draft DESC, c.updated_at DESC, c.item_code");
        return jdbcTemplate.query(sql.toString(), params, CATALOG_ROW_MAPPER);
    }

    /**
     * 目录转正后快照传播(V380 收编契约):四张业务表按引用码同步快照列 = 「改一次,对后续核销/结算生效」。
     * 只动快照列,不动任何流水级固化(ticket_verifications/voucher_redemptions/结算账单行) —— 已发生的账碰不到。
     * 与转正同事务(调用方 @Transactional):要么一起生效,要么一起回滚,不存在"目录已转正、快照还是旧价"的窗口。
     */
    public void propagateCatalogPriceToSnapshots(String itemCode, long priceCent) {
        MapSqlParameterSource params = new MapSqlParameterSource()
                .addValue("item_code", itemCode).addValue("price_cent", priceCent);
        jdbcTemplate.update("UPDATE bar_products SET internal_settlement_price_cent = :price_cent,"
                + " updated_at = now() WHERE catalog_item_code = :item_code", params);
        jdbcTemplate.update("UPDATE bar_combos SET internal_settlement_price_cent = :price_cent,"
                + " updated_at = now() WHERE catalog_item_code = :item_code", params);
        jdbcTemplate.update("UPDATE entitlement_templates SET agreement_price_cent = :price_cent,"
                + " updated_at = now() WHERE catalog_item_code = :item_code", params);
        jdbcTemplate.update("UPDATE voucher_definitions SET internal_price_cent = :price_cent,"
                + " updated_at = now() WHERE catalog_item_code = :item_code", params);
    }

    /** 草案行读取(id 定位;转正专案分支要拿 item_code/price 做 0 价守卫与快照传播)。 */
    public CatalogEntryRow findCatalogDraftById(String id) {
        return catalogRow(id, " AND c.is_draft = TRUE");
    }

    /** 1135-R2：目录条目在用行或在审草案（下线前按它核域主管公司）。 */
    public CatalogEntryRow findActiveCatalogRow(String id) {
        return catalogRow(id, "");
    }

    private CatalogEntryRow catalogRow(String id, String condition) {
        List<CatalogEntryRow> rows = jdbcTemplate.query("""
                SELECT c.id, c.item_code, c.merchant_id, c.provider_entity_id, m.merchant_type AS business_format, c.category, c.item_name,
                       c.price_cent, c.status, c.is_draft, c.updated_by, c.updated_at, c.effective_from, c.pack_quantity
                  FROM internal_price_catalog c
                  LEFT JOIN merchants m ON m.id = c.merchant_id
                 WHERE c.id = :id AND c.status = 'active'
                """ + condition, new MapSqlParameterSource().addValue("id", id), CATALOG_ROW_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /** HP-P01：经营主体存在性（提供方为经营主体的目录条目落草案先验）。 */
    public boolean businessEntityExists(String entityId) {
        Integer n = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM business_entities WHERE id = :id",
                new MapSqlParameterSource().addValue("id", entityId), Integer.class);
        return n != null && n > 0;
    }

    /** 商户存在性(落草案先验:给明确 400 而不是 FK 违约 500)。 */
    public boolean merchantExists(String merchantId) {
        Integer n = jdbcTemplate.queryForObject("SELECT COUNT(*) FROM merchants WHERE id = :id",
                new MapSqlParameterSource().addValue("id", merchantId), Integer.class);
        return n != null && n > 0;
    }

    public boolean projectExists(String projectId) {
        return !jdbcTemplate.queryForList("SELECT id FROM projects WHERE id = :id", new MapSqlParameterSource("id", projectId), String.class).isEmpty();
    }

    /** 第 1139 条 1139-R1：某综合体的生效日期范围落草案槽，返回落地行编号。 */
    public String upsertEffectiveDateRangeDraft(String id, String projectId, int earliestDays, int latestDays, LocalDate effectiveFrom,
                                                String updatedBy) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO settlement_effective_date_ranges (id, project_id, earliest_days, latest_days, effective_from, updated_by)
                VALUES (:id, :project_id, :earliest, :latest, :effective_from, :updated_by)
                ON CONFLICT (project_id, is_draft) WHERE status = 'active' DO UPDATE SET
                    earliest_days = EXCLUDED.earliest_days, latest_days = EXCLUDED.latest_days, effective_from = EXCLUDED.effective_from,
                    updated_by = EXCLUDED.updated_by, updated_at = now()
                RETURNING id
                """, new MapSqlParameterSource("id", id).addValue("project_id", projectId).addValue("earliest", earliestDays)
                .addValue("latest", latestDays).addValue("effective_from", effectiveFrom).addValue("updated_by", updatedBy), String.class);
    }

    /** 第 1139 条 1139-R2：某综合体在用的生效日期范围 {最早, 最晚} 天；不带综合体取全部综合体的共同部分。没配返回 null。 */
    public int[] effectiveDateRange(String projectId) {
        return jdbcTemplate.query("""
                SELECT MAX(earliest_days), MIN(latest_days) FROM settlement_effective_date_ranges
                 WHERE status = 'active' AND NOT is_draft AND (CAST(:project_id AS TEXT) IS NULL OR project_id = :project_id)
                """, new MapSqlParameterSource("project_id", projectId),
                rs -> rs.next() && rs.getObject(1) != null ? new int[] {rs.getInt(1), rs.getInt(2)} : null);
    }

    /** 第 1122 条 1122-R2：某综合体的现场打折规则落草案槽，返回落地行编号。 */
    public String upsertBarDiscountRuleDraft(String id, String projectId, int floorBps, int minFloorBps, int maxFloorBps, Map<String, Integer> positionFloors,
                                             List<String> reasonCategories, LocalDate effectiveFrom, String updatedBy) {
        return jdbcTemplate.queryForObject("""
                INSERT INTO bar_discount_rules
                    (id, project_id, floor_bps, min_floor_bps, max_floor_bps, store_manager_bps, owner_bps, marketing_head_bps, night_duty_manager_bps,
                     entertainment_company_head_bps, project_head_or_above_bps, reason_categories, effective_from, updated_by)
                VALUES (:id, :project_id, :floor, :min, :max, :store_manager, :owner, :marketing_head, :night_duty_manager,
                        :entertainment_company_head, :project_head_or_above, :reasons, :effective_from, :updated_by)
                ON CONFLICT (COALESCE(project_id, '__DEFAULT__'), is_draft) WHERE status = 'active' DO UPDATE SET
                    floor_bps = EXCLUDED.floor_bps, min_floor_bps = EXCLUDED.min_floor_bps, max_floor_bps = EXCLUDED.max_floor_bps,
                    store_manager_bps = EXCLUDED.store_manager_bps, owner_bps = EXCLUDED.owner_bps, marketing_head_bps = EXCLUDED.marketing_head_bps,
                    night_duty_manager_bps = EXCLUDED.night_duty_manager_bps, entertainment_company_head_bps = EXCLUDED.entertainment_company_head_bps,
                    project_head_or_above_bps = EXCLUDED.project_head_or_above_bps, reason_categories = EXCLUDED.reason_categories,
                    effective_from = EXCLUDED.effective_from, updated_by = EXCLUDED.updated_by, updated_at = now()
                RETURNING id
                """, new MapSqlParameterSource(positionFloors).addValue("id", id).addValue("project_id", projectId).addValue("floor", floorBps)
                .addValue("min", minFloorBps).addValue("max", maxFloorBps).addValue("reasons", reasonCategories.toArray(String[]::new))
                .addValue("effective_from", effectiveFrom).addValue("updated_by", updatedBy), String.class);
    }

    /** 1122-R2：这份草案要不要最高权限批。顺带锁住草案行，免得核完到批准之间被起草人改掉下限。 */
    public boolean discountFloorChanged(String draftId) {
        return jdbcTemplate.queryForList("SELECT " + DISCOUNT_FLOOR_CHANGED + " FROM bar_discount_rules d WHERE d.id = :id FOR UPDATE",
                new MapSqlParameterSource("id", draftId), Boolean.class).contains(true);
    }

    /** 第 1135 条 1135-R2：一行配置所属的综合体、商户；两项都空＝全国通用。 */
    public record ConfigScope(String projectId, String merchantId) {
    }

    /**
     * 1135-R2：按转正端点的配置类型取一行配置（草案、在用、待生效都取）的范围，转正、撤回、下线与草案队列共用；取不到行返回 null，未知类型 400。
     * 营业额抽成按合同所属综合体，合同没写综合体的才按商户；收入归属规则的默认行没有商户，即全国通用。
     */
    public ConfigScope findConfigScope(String configType, String id) {
        String from = switch (configType) {
            case "turnover_rent_rule" -> "c.project_id, CASE WHEN c.project_id IS NULL THEN r.merchant_id END AS merchant_id"
                    + " FROM turnover_rent_rules r LEFT JOIN contracts c ON c.id = r.contract_id WHERE r.id = :id";
            case "rank_tiers" -> "project_id, NULL AS merchant_id FROM ticket_distribution_rank_tiers WHERE id = :id";
            case "distribution_scheme" -> "project_id, NULL AS merchant_id FROM ticket_distribution_scheme_versions WHERE id = :id";
            case "attribution_rule" -> "NULL AS project_id, merchant_id FROM merchant_revenue_attribution_rules WHERE id = :id";
            case "internal_price_item" -> "NULL AS project_id, merchant_id FROM internal_price_catalog WHERE id = :id";
            default -> {
                SingleRowConfig cfg = SingleRowConfig.fromConfigType(configType);
                yield (cfg.scopeColumns.contains("project_id") ? "project_id, " : "NULL AS project_id, ")
                        + (cfg.scopeColumns.contains("merchant_id") ? "merchant_id" : "NULL AS merchant_id") + " FROM " + cfg.table + " WHERE id = :id";
            }
        };
        return jdbcTemplate.query("SELECT " + from, new MapSqlParameterSource("id", id),
                (rs, i) -> new ConfigScope(rs.getString("project_id"), rs.getString("merchant_id"))).stream().findFirst().orElse(null);
    }

    /** FS-024:业态为「其他」且档案未指定主管公司(V511 supervising_company_id)的商户 → true(写入口据此拒绝开通结算/分账)。 */
    public boolean otherFormatWithoutSupervisingCompany(String merchantId) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM merchants WHERE id = :id AND merchant_type = 'other' AND supervising_company_id IS NULL",
                new MapSqlParameterSource().addValue("id", merchantId), Integer.class);
        return n != null && n > 0;
    }

    /** 第十八批 BA 段第 355 条 355-R1：草案批准后置待生效（is_draft=FALSE、status=scheduled），旧生效行与业务快照不动。返回翻转行数。 */
    public int scheduleInternalPriceItemDraft(String id, String updatedBy, Instant now) {
        return jdbcTemplate.update("""
                UPDATE internal_price_catalog SET is_draft = FALSE, status = 'scheduled', updated_by = :updated_by, updated_at = :now
                 WHERE id = :id AND is_draft = TRUE AND status = 'active'
                """, new MapSqlParameterSource().addValue("id", id).addValue("updated_by", updatedBy)
                .addValue("now", java.sql.Timestamp.from(now)));
    }

    /** 355-R1：全部待生效版本，按生效起始日期、批准先后排（到日逐条转正，同一生效日后批准的覆盖先批准的）。 */
    public List<CatalogEntryRow> listScheduledInternalPrices() {
        return jdbcTemplate.query("""
                SELECT c.id, c.item_code, c.merchant_id, c.provider_entity_id, m.merchant_type AS business_format, c.category, c.item_name,
                       c.price_cent, c.status, c.is_draft, c.updated_by, c.updated_at, c.effective_from, c.pack_quantity
                  FROM internal_price_catalog c
                  LEFT JOIN merchants m ON m.id = c.merchant_id
                 WHERE c.status = 'scheduled'
                 ORDER BY c.effective_from NULLS FIRST, c.updated_at, c.id
                """, new MapSqlParameterSource(), CATALOG_ROW_MAPPER);
    }

    /**
     * 355-R1：待生效版本到日转正 + 快照传播，一个事务（🔴 资金级原子性，不留「目录已新价、快照还旧价」的窗口）：同条目旧生效行软替换 inactive、
     * 本行生效、四表快照同步为本行价。返回翻转行数（0＝已不是待生效）。须经 Spring 代理从服务层调进来（勿仓储内自调）。
     */
    @Transactional
    public int promoteScheduledInternalPrice(String id, String itemCode, long priceCent, Instant now) {
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("id", id).addValue("now", java.sql.Timestamp.from(now));
        jdbcTemplate.update("""
                UPDATE internal_price_catalog l SET status = 'inactive', updated_by = d.updated_by, updated_at = :now
                  FROM internal_price_catalog d
                 WHERE d.id = :id AND d.status = 'scheduled'
                   AND l.item_code = d.item_code AND l.is_draft = FALSE AND l.status = 'active'
                """, params);
        int rows = jdbcTemplate.update("UPDATE internal_price_catalog SET status = 'active', updated_at = :now"
                + " WHERE id = :id AND status = 'scheduled'", params);
        if (rows > 0) {
            propagateCatalogPriceToSnapshots(itemCode, priceCent);
        }
        return rows;
    }

    /** 引用该条目的券定义数(转正 0 价守卫:券 internal_price 口径要求 >0,V301 chk_vd_internal_price)。 */
    public int countVoucherRefs(String itemCode) {
        Integer n = jdbcTemplate.queryForObject(
                "SELECT COUNT(*) FROM voucher_definitions WHERE catalog_item_code = :item_code",
                new MapSqlParameterSource().addValue("item_code", itemCode), Integer.class);
        return n == null ? 0 : n;
    }

    private static final org.springframework.jdbc.core.RowMapper<CatalogEntryRow> CATALOG_ROW_MAPPER = (rs, i) ->
            new CatalogEntryRow(rs.getString("id"), rs.getString("item_code"), rs.getString("merchant_id"),
                    rs.getString("business_format"), rs.getString("category"), rs.getString("item_name"),
                    rs.getLong("price_cent"), rs.getString("status"), rs.getBoolean("is_draft"),
                    rs.getString("updated_by"),
                    rs.getTimestamp("updated_at") == null ? null : rs.getTimestamp("updated_at").toInstant(),
                    rs.getString("provider_entity_id"), rs.getObject("effective_from", java.time.LocalDate.class), rs.getInt("pack_quantity"), null, null);

    /**
     * 目录条目一行(读端投影;business_format 随商家带出;355-R1 effectiveFrom 为空＝自始有效)。
     * 第十八批 DR 段第 622 条 622-R5：effectiveTiming 只有列表读口给待复核草案填（passed／today／future），其余为空。
     * 第十八批第 733 条（规矩 40「姓名（账号）」）：updatedByName 起草人档案姓名，同样只给待复核草案填，没有档案的为空。
     */
    public record CatalogEntryRow(String id, String itemCode, String merchantId, String businessFormat,
                                  String category, String itemName, long priceCent, String status, boolean isDraft,
                                  String updatedBy, java.time.Instant updatedAt, String providerEntityId,
                                  java.time.LocalDate effectiveFrom, int packQuantity, String effectiveTiming,
                                  String updatedByName) {

        public CatalogEntryRow forReview(String timing, String drafterName) {
            return new CatalogEntryRow(id, itemCode, merchantId, businessFormat, category, itemName, priceCent, status, isDraft,
                    updatedBy, updatedAt, providerEntityId, effectiveFrom, packQuantity, timing, drafterName);
        }
    }

    // ================= 第十八批 BQ 段第 371 条：单行涉钱配置按生效起始日期生效(待生效 scheduled + 到日转正)=================

    /** 371-R1：草案或待生效行的范围（项目、商户；范围列没有商户的取空）与生效起始日期。 */
    public record DatedRow(String id, String projectId, String merchantId, LocalDate effectiveFrom) {
    }

    private static String datedColumns(SingleRowConfig cfg) {
        // 398-R1：通告期全平台一行，表上没有项目列，取空。
        return "id, " + (cfg.scopeColumns.contains("project_id") ? "project_id" : "NULL AS project_id") + ", "
                + (cfg.scopeColumns.contains("merchant_id") ? "merchant_id" : "NULL") + " AS merchant_id, effective_from";
    }

    private static final org.springframework.jdbc.core.RowMapper<DatedRow> DATED_ROW_MAPPER = (rs, i) ->
            new DatedRow(rs.getString("id"), rs.getString("project_id"), rs.getString("merchant_id"),
                    rs.getObject("effective_from", LocalDate.class));

    /** 371-R1：在审草案（is_draft=TRUE、status=active）的范围与生效起始日期；不存在返回 null。 */
    public DatedRow findDatedDraft(SingleRowConfig cfg, String id) {
        List<DatedRow> rows = jdbcTemplate.query("SELECT " + datedColumns(cfg) + " FROM " + cfg.table
                + " WHERE id = :id AND is_draft = TRUE AND status = 'active'", new MapSqlParameterSource().addValue("id", id), DATED_ROW_MAPPER);
        return rows.isEmpty() ? null : rows.get(0);
    }

    /**
     * 371-R1：草案批准后置待生效（is_draft=FALSE、status=scheduled），同范围旧生效行不动。返回翻转行数。
     * 第十八批 BQ 段第 360 条 360-R1（第十八批裁决 72「渠道费配置须按版本保存（新版本、生效日、旧版保留），每单记录所用版本号」）：
     * 渠道费批准时取版本号＝同范围（项目、费用层、渠道）非草案行最大版本号加一（草案可反复覆盖，不算版本；每范围只一个草案槽）。
     */
    public int scheduleSingleRowDraft(SingleRowConfig cfg, String id, String updatedBy, Instant now) {
        String versionNo = cfg == SingleRowConfig.CHANNEL_FEE
                ? ", version_no = (SELECT COALESCE(MAX(v.version_no), 0) + 1 FROM channel_fee_configs v WHERE v.is_draft = FALSE"
                        + " AND v.project_id IS NOT DISTINCT FROM channel_fee_configs.project_id AND v.fee_layer = channel_fee_configs.fee_layer"
                        + " AND v.channel IS NOT DISTINCT FROM channel_fee_configs.channel)"
                : "";
        return jdbcTemplate.update("UPDATE " + cfg.table + " SET is_draft = FALSE, status = 'scheduled', updated_by = :updated_by, updated_at = :now"
                + versionNo + " WHERE id = :id AND is_draft = TRUE AND status = 'active'", new MapSqlParameterSource().addValue("id", id)
                .addValue("updated_by", updatedBy).addValue("now", java.sql.Timestamp.from(now)));
    }

    /** 371-R1：全部待生效版本，按生效起始日期、批准先后排（到日逐条转正，同一生效日后批准的覆盖先批准的）。 */
    public List<DatedRow> listScheduledSingleRows(SingleRowConfig cfg) {
        return jdbcTemplate.query("SELECT " + datedColumns(cfg) + " FROM " + cfg.table
                + " WHERE status = 'scheduled' ORDER BY effective_from NULLS FIRST, updated_at, id", new MapSqlParameterSource(), DATED_ROW_MAPPER);
    }

    /**
     * 371-R1：待生效版本到日转正（@Transactional）：同范围旧生效行软替换 inactive（留库）、本行生效。返回本行翻转行数（0＝已不是待生效）。
     * 第 818 条：先批准、生效起始日期不晚于本行的待生效版一并停用，免得它以后转正又把本行顶掉（待生效行的 updated_at 即批准时刻）。
     * d.status = 'scheduled' 防作业重入把刚转正的行停掉；l.is_draft = FALSE 防把同范围在审草案停掉。须经 Spring 代理从服务层调进来。
     */
    @Transactional
    public int promoteScheduledSingleRow(SingleRowConfig cfg, String id, Instant now) {
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("id", id).addValue("now", java.sql.Timestamp.from(now));
        StringBuilder scopeEq = new StringBuilder();
        for (String col : cfg.scopeColumns) {
            scopeEq.append(" AND l.").append(col).append(" IS NOT DISTINCT FROM d.").append(col);
        }
        jdbcTemplate.update("UPDATE " + cfg.table + " l SET status = 'inactive', updated_by = d.updated_by, updated_at = :now"
                + " FROM " + cfg.table + " d WHERE d.id = :id AND d.status = 'scheduled' AND l.is_draft = FALSE AND l.id <> d.id"
                + " AND (l.status = 'active' OR (l.status = 'scheduled' AND l.effective_from <= d.effective_from AND l.updated_at < d.updated_at))"
                + scopeEq, params);
        return jdbcTemplate.update("UPDATE " + cfg.table + " SET status = 'active', updated_at = :now WHERE id = :id AND status = 'scheduled'",
                params);
    }

    // ================= §3 复核转正(旧生效行软替换 status→inactive,不物理删)=================

    /**
     * 单行 scope 类型转正(Path 2 换行,@Transactional):
     * ① 旧生效行(is_draft=FALSE, status=active)软替换 status→inactive(留库);② 翻草案行为生效;③ 返回②行数(0=非草案/不存在)。
     * scope「同一」用 null 安全等价 IS NOT DISTINCT FROM(免 COALESCE 哨兵);表名+scope 列来自白名单枚举。
     */
    @Transactional
    public int activateSingleRowDraft(SingleRowConfig cfg, String id, String updatedBy, Instant now) {
        MapSqlParameterSource params = new MapSqlParameterSource().addValue("id", id)
                .addValue("updated_by", updatedBy).addValue("now", java.sql.Timestamp.from(now));
        String activationSequenceUpdate = "";
        if (cfg == SingleRowConfig.TURNOVER_RENT_RULE) {
            // 同合同、商户的转正串行；锁后重读，重复批准不能停用已转正的规则。
            jdbcTemplate.query("""
                    SELECT pg_advisory_xact_lock(hashtextextended(
                        'turnover_rent_rule:' || jsonb_build_array(contract_id, merchant_id)::text, 0))
                      FROM turnover_rent_rules WHERE id = :id
                    """, params, rs -> { });
            List<LocalDate> draftEndDates = jdbcTemplate.query("""
                    SELECT effective_to FROM turnover_rent_rules
                     WHERE id = :id AND is_draft = TRUE AND status = 'active'
                     FOR UPDATE
                    """, params, (rs, rowNum) -> rs.getObject("effective_to", LocalDate.class));
            if (draftEndDates.isEmpty()) {
                return 0;
            }
            params.addValue("next_month", now.atZone(LocalZone.ID).toLocalDate().withDayOfMonth(1).plusMonths(1));
            // 第 824 条：出账按起日最晚的取，改版起日不能排到还没起用的旧版前面。第一版没有旧版，取到空。
            LocalDate effectiveFrom = jdbcTemplate.queryForObject("""
                    SELECT CASE WHEN count(*) > 0 THEN GREATEST(CAST(:next_month AS date),
                               max(approved.effective_from) FILTER (WHERE approved.archive_reason IS NULL)) END
                      FROM turnover_rent_rules approved
                      JOIN turnover_rent_rules draft ON draft.id = :id
                     WHERE approved.contract_id IS NOT DISTINCT FROM draft.contract_id
                       AND approved.merchant_id IS NOT DISTINCT FROM draft.merchant_id
                       AND approved.is_draft = FALSE AND approved.id <> draft.id
                    """, params, LocalDate.class);
            if (effectiveFrom != null) {
                LocalDate effectiveTo = draftEndDates.get(0);
                if (effectiveTo != null && effectiveTo.isBefore(effectiveFrom)) {
                    throw ApiException.badRequest("VALIDATION_FAILED",
                            "变更规则自 " + effectiveFrom + " 起生效（批准次月1日，原规则起日更晚的从原规则起日起），结束日期不能早于该日期");
                }
                params.addValue("effective_from", effectiveFrom);
                activationSequenceUpdate = ", effective_from = :effective_from";
            }
            params.addValue("activation_sequence", jdbcTemplate.queryForObject(
                    "SELECT nextval('turnover_rent_rule_activation_seq')", params, Long.class));
            activationSequenceUpdate += ", activation_sequence = :activation_sequence";
        }
        StringBuilder scopeEq = new StringBuilder();
        for (String col : cfg.scopeColumns) {
            scopeEq.append(" AND l.").append(col).append(" IS NOT DISTINCT FROM d.").append(col);
        }
        // ① 旧生效行软替换 → inactive(仅 active 生效行;已 inactive 历史行不动)
        jdbcTemplate.update("UPDATE " + cfg.table + " l"
                + " SET status = 'inactive', updated_by = :updated_by, updated_at = :now"
                + " FROM " + cfg.table + " d"
                + " WHERE d.id = :id AND d.is_draft = TRUE AND d.status = 'active'"
                + " AND l.is_draft = FALSE AND l.status = 'active' AND l.id <> d.id" + scopeEq, params);
        // ② 翻草案为生效；抽成规则同时固化审批先后，之后替换和归档均不修改该序号。
        return jdbcTemplate.update("UPDATE " + cfg.table
                + " SET is_draft = FALSE, updated_by = :updated_by, updated_at = :now" + activationSequenceUpdate
                + " WHERE id = :id AND is_draft = TRUE AND status = 'active'", params);
    }

    /**
     * 排名档位梯子整体转正(§3:@Transactional 换梯):旧生效梯软替换 status→inactive → 翻草案梯为生效。返回翻转行数(0=无草案梯)。
     */
    @Transactional
    public int activateRankTierDrafts(String projectId, String updatedBy, Instant now) {
        // ① 旧生效梯软替换 → inactive;EXISTS 守卫:仅当存在待转正草案梯才停用(对齐 activateSingleRowDraft 自连接,
        //    根除"无草案却把生效梯停用致 by_rank_tier 0 分账"——服务层空草案守卫 + @Transactional 之外的第三重 DB 级纵深)。
        jdbcTemplate.update("""
                UPDATE ticket_distribution_rank_tiers
                   SET status = 'inactive', updated_by = :updated_by, updated_at = :now
                 WHERE is_draft = FALSE AND status = 'active'
                   AND COALESCE(project_id, '__DEFAULT__') = COALESCE(:project_id, '__DEFAULT__')
                   AND EXISTS (SELECT 1 FROM ticket_distribution_rank_tiers d
                                WHERE d.is_draft = TRUE AND d.status = 'active'
                                  AND COALESCE(d.project_id, '__DEFAULT__') = COALESCE(:project_id, '__DEFAULT__'))
                """, new MapSqlParameterSource().addValue("project_id", projectId)
                .addValue("updated_by", updatedBy).addValue("now", java.sql.Timestamp.from(now)));
        return jdbcTemplate.update("""
                UPDATE ticket_distribution_rank_tiers
                   SET is_draft = FALSE, updated_by = :updated_by, updated_at = :now
                 WHERE is_draft = TRUE AND status = 'active'
                   AND COALESCE(project_id, '__DEFAULT__') = COALESCE(:project_id, '__DEFAULT__')
                """, new MapSqlParameterSource().addValue("project_id", projectId)
                .addValue("updated_by", updatedBy).addValue("now", java.sql.Timestamp.from(now)));
    }

    // ================= §5 差人转正:草案起草人(updated_by)读取 =================

    /** 单行草案起草人(不存在/非草案返 null)。 */
    public String singleRowDraftUpdatedBy(SingleRowConfig cfg, String id) {
        return jdbcTemplate.query("SELECT updated_by FROM " + cfg.table
                + " WHERE id = :id AND is_draft = TRUE AND status = 'active'",
                new MapSqlParameterSource().addValue("id", id),
                rs -> rs.next() ? rs.getString(1) : null);
    }

    /** 排名档位草案起草人(取该 project 任一草案档 updated_by;无草案返 null)。 */
    public String rankTierDraftUpdatedBy(String projectId) {
        return jdbcTemplate.query("""
                SELECT updated_by FROM ticket_distribution_rank_tiers
                 WHERE is_draft = TRUE AND status = 'active'
                   AND (project_id = :project_id OR (project_id IS NULL AND CAST(:project_id AS text) IS NULL))
                 LIMIT 1
                """, new MapSqlParameterSource().addValue("project_id", projectId),
                rs -> rs.next() ? rs.getString(1) : null);
    }

    /** merchant-rate active 行最后编辑人(供软删差人守卫;不存在返 null)。 */
    public String merchantRateActiveUpdatedBy(String id) {
        return jdbcTemplate.query(
                "SELECT updated_by FROM ticket_distribution_merchant_rates WHERE id = :id AND status = 'active'",
                new MapSqlParameterSource().addValue("id", id),
                rs -> rs.next() ? rs.getString(1) : null);
    }

    /** 单行 scope 表 active 行最后编辑人(V340 软删差人守卫用;表名取自白名单枚举,无注入面)。 */
    public String singleRowActiveUpdatedBy(SingleRowConfig cfg, String id) {
        return jdbcTemplate.query(
                "SELECT updated_by FROM " + cfg.table + " WHERE id = :id AND status = 'active'",
                new MapSqlParameterSource().addValue("id", id),
                rs -> rs.next() ? rs.getString(1) : null);
    }

    /** 读该 project 的草案档位(供转正前区间覆盖复校,§2)。 */
    public List<TierRow> listDraftRankTiers(String projectId) {
        return jdbcTemplate.query("""
                SELECT id, rank_from, rank_to, share_bps FROM ticket_distribution_rank_tiers
                 WHERE is_draft = TRUE AND status = 'active'
                   AND (project_id = :project_id OR (project_id IS NULL AND CAST(:project_id AS text) IS NULL))
                 ORDER BY rank_from
                """, new MapSqlParameterSource().addValue("project_id", projectId),
                (rs, i) -> new TierRow(rs.getString("id"), rs.getInt("rank_from"),
                        rs.getInt("rank_to"), rs.getInt("share_bps")));
    }

    // ================= §2 软删(每客单价/固定额条目)=================

    /** merchant-rate 软删铁律:status→inactive + archive_reason(仅 active 行)。返回更新行数。 */
    public int softDeleteMerchantRate(String id, String archiveReason, String updatedBy, Instant now) {
        return jdbcTemplate.update("""
                UPDATE ticket_distribution_merchant_rates
                   SET status = 'inactive', archive_reason = :archive_reason,
                       updated_by = :updated_by, updated_at = :now
                 WHERE id = :id AND status = 'active'
                """, new MapSqlParameterSource()
                .addValue("id", id).addValue("archive_reason", archiveReason)
                .addValue("updated_by", updatedBy).addValue("now", java.sql.Timestamp.from(now)));
    }

    /**
     * V340 单行 scope 表软删(用于 commission_rate 等的<b>商户级特例条目</b>):
     * status→inactive + archive_reason(留库不物理删),使该商户回落到项目/全局默认口径。表名取自白名单枚举。
     * 返回更新行数(0=不存在或已下线)。全局默认种子不该被软删——由服务层守卫拦(见 SettlementConfigWriteService.archive)。
     */
    public int softDeleteSingleRow(SingleRowConfig cfg, String id, String archiveReason,
                                   String updatedBy, Instant now) {
        return jdbcTemplate.update("UPDATE " + cfg.table
                + " SET status = 'inactive', archive_reason = :archive_reason,"
                + "     updated_by = :updated_by, updated_at = :now"
                + " WHERE id = :id AND status = 'active'",
                new MapSqlParameterSource()
                .addValue("id", id).addValue("archive_reason", archiveReason)
                .addValue("updated_by", updatedBy).addValue("now", java.sql.Timestamp.from(now)));
    }

    // ================= §5 待复核草案聚合(各配置表 is_draft=TRUE AND status='active' 的 UNION)=================

    /**
     * 全部结算配置表的待复核草案(供 overview 草案队列)。giveaway(废)/settlement_tax(零消费)不入。
     *
     * <p><b>本方法不按综合体过滤，由调用方逐行过滤</b>（第 1135 条 1135-R8）：{@code SettlementConfigService.overview()} 按
     * {@link #findConfigScope} 取每份草案所属的综合体，只把全国通用的和本人够得着的给出去；综合体的财务也进得了总览，别的地方要用须同样过滤。
     * {@code SettlementConfigWriteService.myDrafts()} 只给本人自己提交的（第 1152 条）。
     * 静态扫描器(verify:tenant-isolation)不识别端点级 scope 闸,同 revenue_stream_attribution 的
     * SEC-P2-TENANT-ISOLATION-BATCH1-PLATFORM-READ-001 台账口径;本表族的 scoped 读通道由
     * {@link JdbcCommissionPointsConfigRepository} / {@link JdbcSettlementBillRepository} 的 finder 提供。
     */
    public List<PendingConfigDraft> listPendingConfigDrafts() {
        return jdbcTemplate.query("""
                SELECT id, config_group, summary, updated_by FROM (
                    SELECT id, 'distribution_method' AS config_group,
                           'project=' || COALESCE(project_id, '__DEFAULT__') || ' 分配方式 ' || method_type
                               || ' 短期经营激励有效期上限 ' || special_approval_term_value
                               || CASE special_approval_term_unit WHEN 'day' THEN ' 天' ELSE ' 个月' END
                               || '（下限 ' || special_approval_term_min_value || '，上限 ' || special_approval_term_max_value || '）'
                               || ' 生效起=' || effective_from
                               AS summary,
                           updated_at, updated_by
                      FROM ticket_distribution_configs WHERE is_draft = TRUE AND status = 'active'
                    UNION ALL
                    SELECT id, 'merchant_rate',
                           'project=' || COALESCE(project_id, '__DEFAULT__') || ' 商户=' || merchant_id
                               || CASE rule_type WHEN 'per_guest' THEN ' 第一段固定规则=每客单价 ' || per_guest_cent || ' 分'
                                                 ELSE ' 第一段固定规则=固定额 ' || fixed_amount_cent || ' 分' END,
                           updated_at, updated_by
                      FROM ticket_distribution_merchant_rates WHERE is_draft = TRUE AND status = 'active'
                    UNION ALL
                    -- S2:票种维度。复核人要判断「这条费率影响哪个票」,故 join 出票种名而不是给一串 id。
                    SELECT c.id, 'comprehensive_service_fee',
                           'project=' || COALESCE(c.project_id, '__DEFAULT__') || ' 商户=' || COALESCE(c.merchant_id, '__ANY__')
                               || ' 票种=' || COALESCE(tt.ticket_name, '__ANY__')
                               || ' 费=' || CASE WHEN c.fixed_amount_cent IS NULL THEN c.fee_bps || 'bps' ELSE c.fixed_amount_cent || '分' END
                               || COALESCE('（下限 ' || c.min_fee_value || '，上限 ' || c.max_fee_value || '）', '')
                               || CASE WHEN c.monthly_cap_amount_cent IS NULL THEN '' ELSE ' 封顶' || c.monthly_cap_amount_cent || '分' END
                               || ' 生效起=' || c.effective_from,
                           c.updated_at, c.updated_by
                      FROM comprehensive_service_fee_configs c
                      LEFT JOIN ticket_types tt ON tt.id = c.ticket_type_id
                     WHERE c.is_draft = TRUE AND c.status = 'active'
                    UNION ALL
                    SELECT id, 'combo_discount',
                           'project=' || COALESCE(project_id, '__DEFAULT__')
                               || ' 凑整允许误差 ' || rounding_tolerance_cent || '分（下限 ' || COALESCE(rounding_tolerance_min_cent::text, '—')
                               || '分～上限 ' || COALESCE(rounding_tolerance_max_cent::text, '—') || '分）'
                               || ' 允许尾数 ' || array_to_string(string_to_array(rounding_allowed_endings, NULL), '、')
                               || ' 生效起=' || effective_from,
                           updated_at, updated_by
                      FROM ticket_combo_discount_configs WHERE is_draft = TRUE AND status = 'active'
                    UNION ALL
                    SELECT id, 'channel_fee',
                           'project=' || COALESCE(project_id, '__DEFAULT__')
                               || CASE fee_layer WHEN 'route' THEN ' 通路费 支付通路=' ELSE ' 销售渠道费 渠道=' END
                               || COALESCE(channel, '第三方通用')
                               || CASE WHEN fixed_amount_cent IS NOT NULL
                                       THEN ' 每张票固定 ' || fixed_amount_cent || '分'
                                       ELSE ' 费率 ' || fee_bps || 'bps' END
                               || COALESCE('（下限 ' || min_fee_value || '，上限 ' || max_fee_value || '）', '')
                               || ' 生效起=' || effective_from,
                           updated_at, updated_by
                      FROM channel_fee_configs WHERE is_draft = TRUE AND status = 'active'
                    UNION ALL
                    SELECT p.id, 'commission_notice_period',
                           m.merchant_name || ' 提成通告期 ' || p.notice_days || ' 天（下限 ' || p.min_days
                             || '，上限 ' || p.max_days || '） 生效起=' || p.effective_from, p.updated_at, p.updated_by
                      FROM bar_commission_notice_periods p JOIN merchants m ON m.id=p.merchant_id
                     WHERE p.is_draft AND p.status='active'
                    UNION ALL
                    SELECT id, 'commission_rate',
                           'project=' || COALESCE(project_id, '__DEFAULT__') || ' 商户=' || COALESCE(merchant_id, '__ANY__')
                               || ' 角色=' || role_type || ' 提成 ' || rate_bp || 'bps'
                               || COALESCE('（下限 ' || min_rate_bp || '，上限 ' || max_rate_bp || '）', '')
                               || ' 生效起=' || effective_from,
                           updated_at, updated_by
                      FROM bar_commission_rate_configs WHERE is_draft = TRUE AND status = 'active'
                    UNION ALL
                    -- 第十八批 CB 段第 398 条 398-R1：通票分账通告期（全平台一行）与非积分商户账单异议期（按项目）草案。
                    SELECT id, 'distribution_notice_period',
                           '通告期 ' || period_value || CASE period_unit WHEN 'day' THEN ' 天' ELSE ' 个月' END
                               || '（下限 ' || min_value || '，上限 ' || max_value || '）'
                               || ' 生效起=' || effective_from,
                           updated_at, updated_by
                      FROM ticket_distribution_notice_period WHERE is_draft = TRUE AND status = 'active'
                    UNION ALL
                    SELECT id, 'objection_period',
                           'project=' || project_id || ' 异议期 ' || working_days || ' 个工作日（下限 ' || min_days
                               || '，上限 ' || max_days || '）' || ' 生效起=' || effective_from,
                           updated_at, updated_by
                      FROM settlement_objection_period_policy WHERE is_draft = TRUE AND status = 'active'
                    UNION ALL
                    SELECT r.id, 'effective_date_range',
                           p.name || ' 生效日期范围 最早今天后 ' || r.earliest_days || ' 天、最晚今天后 ' || r.latest_days || ' 天 生效起=' || r.effective_from,
                           r.updated_at, r.updated_by
                      FROM settlement_effective_date_ranges r JOIN projects p ON p.id = r.project_id
                     WHERE r.is_draft AND r.status = 'active'
                    UNION ALL
                    SELECT d.id, 'bar_discount_rule',
                           p.name || ' 现场打折最低 ' || trim_scale(d.floor_bps / 1000.0) || ' 折（可填 ' || trim_scale(d.min_floor_bps / 1000.0) || '～'
                               || trim_scale(d.max_floor_bps / 1000.0) || ' 折）；店长 ' || trim_scale(d.store_manager_bps / 1000.0)
                               || ' 折、主理人 ' || trim_scale(d.owner_bps / 1000.0) || ' 折、营销负责人 ' || trim_scale(d.marketing_head_bps / 1000.0)
                               || ' 折、夜班值班经理 ' || trim_scale(d.night_duty_manager_bps / 1000.0) || ' 折、娱乐平台公司负责人 '
                               || trim_scale(d.entertainment_company_head_bps / 1000.0) || ' 折、项目负责人及更高层级 '
                               || trim_scale(d.project_head_or_above_bps / 1000.0) || ' 折；原因分类 ' || array_to_string(d.reason_categories, '、')
                               || ' 生效起=' || d.effective_from || CASE WHEN\s""" + DISCOUNT_FLOOR_CHANGED + """
                                THEN '，须最高权限批准' ELSE '' END,
                           d.updated_at, d.updated_by
                      FROM bar_discount_rules d JOIN projects p ON p.id = d.project_id
                     WHERE d.is_draft AND d.status = 'active'
                    UNION ALL
                    SELECT r.id, 'property_fee_rate',
                           COALESCE(p.name, r.project_id) || ' 物业费单价 每平方米每月 '
                               || (r.rate_per_square_meter_cent / 100.0)::numeric(14, 2) || ' 元（下限 '
                               || (r.min_rate_per_square_meter_cent / 100.0)::numeric(14, 2) || '，上限 '
                               || (r.max_rate_per_square_meter_cent / 100.0)::numeric(14, 2) || '） 生效起=' || r.effective_from,
                           r.updated_at, r.updated_by
                      FROM property_fee_rates r LEFT JOIN projects p ON p.id = r.project_id
                     WHERE r.is_draft AND r.status = 'active'
                    UNION ALL
                    -- 员工姓名是密文，由 SettlementConfigService.draftItem 补在最前面。
                    SELECT l.id, 'refund_authority_limit',
                           COALESCE(p.name, l.project_id, '全国')
                               || CASE l.refund_domain WHEN 'ticket' THEN ' 票务退款' WHEN 'bar' THEN ' 酒吧退款' WHEN 'finance' THEN ' 财务退款'
                                                       ELSE ' 全部退款' END
                               || ' 单笔额度 ' || (l.limit_amount_cent / 100.0)::numeric(14, 2) || ' 元（下限 '
                               || (l.min_limit_amount_cent / 100.0)::numeric(14, 2) || '，上限 '
                               || (l.max_limit_amount_cent / 100.0)::numeric(14, 2) || '） 生效起=' || l.effective_from,
                           l.updated_at, l.updated_by
                      FROM refund_authority_limits l LEFT JOIN projects p ON p.id = l.project_id
                     WHERE l.is_draft AND l.status = 'active'
                    UNION ALL
                    SELECT id, 'member_level',
                           '全国 会员等级「' || level_name || '」 排序 ' || level_rank || ' 升级门槛 ' || upgrade_threshold || ' 成长值（下限 '
                               || min_upgrade_threshold || '，上限 ' || max_upgrade_threshold || '） 积分倍率 '
                               || trim_scale(point_multiplier_basis_points / 10000.0) || ' 倍（下限 '
                               || trim_scale(min_point_multiplier_basis_points / 10000.0) || ' 倍，上限 '
                               || trim_scale(max_point_multiplier_basis_points / 10000.0) || ' 倍） 生效起=' || effective_from,
                           updated_at, updated_by
                      FROM customer_member_levels WHERE is_draft AND status = 'active'
                    UNION ALL
                    SELECT t.id, 'check_in_tier',
                           COALESCE(p.name, t.project_id, '全国') || ' 连续签到 ' || t.streak_days || ' 天奖励 ' || t.award_points || ' 积分（下限 '
                               || t.min_award_points || '，上限 ' || t.max_award_points || '） 生效起=' || t.effective_from,
                           t.updated_at, t.updated_by
                      FROM customer_check_in_tiers t LEFT JOIN projects p ON p.id = t.project_id
                     WHERE t.is_draft AND t.status = 'active'
                    UNION ALL
                    SELECT id, 'birthday_rule',
                           '全国 生日加倍规则「' || rule_name || '」 生日当天 '
                               || trim_scale(multiplier_basis_points / 10000.0) || ' 倍（下限 '
                               || trim_scale(min_multiplier_basis_points / 10000.0) || ' 倍，上限 '
                               || trim_scale(max_multiplier_basis_points / 10000.0) || ' 倍） 生效起=' || effective_from,
                           updated_at, updated_by
                      FROM customer_birthday_rules WHERE is_draft AND status = 'active'
                    UNION ALL
                    SELECT id, 'high_value_threshold',
                           '高价值判定阈值(最近一次实际到货价) ' || high_value_threshold_cent || ' 分，上下限 '
                               || COALESCE(high_value_threshold_min_cent::text, '-') || '～'
                               || COALESCE(high_value_threshold_max_cent::text, '-') || ' 分'
                               || ' 生效起=' || effective_from,
                           updated_at, updated_by
                      FROM high_value_thresholds WHERE is_draft = TRUE AND status = 'active'
                    UNION ALL
                    SELECT MIN(id) AS id, 'rank_tiers',
                           'project=' || COALESCE(project_id, '__DEFAULT__') || ' 排名档位草案(' || COUNT(*) || ' 档)',
                           MAX(updated_at) AS updated_at, MAX(updated_by) AS updated_by
                      FROM ticket_distribution_rank_tiers WHERE is_draft = TRUE AND status = 'active'
                      GROUP BY project_id
                    UNION ALL
                    -- V355:per_merchant 归属主体列为空,直接 || NULL 会把整条 summary 变成 NULL(草案队列显示空白)。
                    SELECT id, 'revenue_stream_attribution',
                           'project=' || COALESCE(project_id, '__DEFAULT__') || ' ' || revenue_stream || ' → '
                           || CASE WHEN beneficiary_kind = 'per_merchant' THEN '各商户自己'
                                   ELSE COALESCE(management_entity_id, '(未指定主体)') END
                           || ' 生效起=' || effective_from,
                           updated_at, updated_by
                      FROM revenue_stream_attribution WHERE is_draft = TRUE AND status = 'active'
                    UNION ALL
                    SELECT id, 'attribution_rule',
                           rule_scope || ' / ' || revenue_source || ' · ' || attribution_mode || ' · ' || share_bps || 'bps',
                           updated_at, updated_by
                      FROM merchant_revenue_attribution_rules WHERE is_draft = TRUE AND status = 'active'
                    UNION ALL
                    -- S6 赠送权益预扣规则草案:项目 × 票种。复核人要看得出两模式与金额,join 出票名。
                    SELECT g.id, 'pass_gift_cost',
                           'project=' || COALESCE(g.project_id, '__DEFAULT__')
                               || ' 票种=' || COALESCE(tt.ticket_name, '__ANY__')
                               || ' 模式=' || CASE g.prededuct_mode WHEN 'by_item' THEN '按件计' ELSE '按票计' END
                               || COALESCE(' 整额' || g.ticket_gift_amount_cent || '分', '')
                               || COALESCE(' 下限 ' || (g.ticket_gift_amount_min_cent / 100.0)::numeric(14, 2) || ' 元 上限 '
                                           || (g.ticket_gift_amount_max_cent / 100.0)::numeric(14, 2) || ' 元', '')
                               || ' 生效起=' || g.effective_from,
                           g.updated_at, g.updated_by
                      FROM pass_gift_cost_configs g
                      LEFT JOIN ticket_types tt ON tt.id = g.ticket_type_id
                     WHERE g.is_draft = TRUE AND g.status = 'active'
                    UNION ALL
                    -- V346（P0-E）营业额抽成规则草案：合同 × 商户，档位明细挂 turnover_rent_rule_tiers（随规则行整体转正）。
                    SELECT id, 'turnover_rent_rule',
                           '合同=' || COALESCE(contract_id, '-') || ' 商户=' || merchant_id
                               || ' 规则=' || rule_name
                               || ' 抽成=' || (SELECT string_agg('第 ' || t.seq || ' 档 ' || (t.rate_bps / 100.0)::numeric(14, 2) || '%'
                                           || COALESCE('（至 ' || (t.upper_bound_cent / 100.0)::numeric(14, 2) || ' 元）', ''), '、' ORDER BY t.seq)
                                      FROM turnover_rent_rule_tiers t WHERE t.rule_id = turnover_rent_rules.id)
                               || COALESCE('（抽成比例下限 ' || (rate_bps_min / 100.0)::numeric(14, 2) || '%，上限 '
                                           || (rate_bps_max / 100.0)::numeric(14, 2) || '%）', '')
                               || COALESCE('（分档金额下限 ' || (tier_upper_min_cent / 100.0)::numeric(14, 2) || ' 元，上限 '
                                           || (tier_upper_max_cent / 100.0)::numeric(14, 2) || ' 元）', '')
                               || COALESCE(' 保底=' || (min_amount_cent / 100.0)::numeric(14, 2) || ' 元', '')
                               || COALESCE('（下限 ' || (min_amount_min_cent / 100.0)::numeric(14, 2) || ' 元，上限 '
                                           || (min_amount_max_cent / 100.0)::numeric(14, 2) || ' 元）', '')
                               || COALESCE(' 参照期=近 ' || reference_months || ' 个月（下限 ' || reference_months_min
                                           || '，上限 ' || reference_months_max || '）', '')
                               || ' 生效起=' || effective_from,
                           updated_at, updated_by
                      FROM turnover_rent_rules WHERE is_draft = TRUE AND status = 'active'
                    UNION ALL
                    -- 批10/E 内部结算 SKU 目录条目草案:复核人要看清「哪家商户的哪个 SKU 改成多少钱」。
                    SELECT c.id, 'internal_price_item',
                           '提供方=' || COALESCE(m.merchant_name, c.merchant_id, c.provider_entity_id) || ' 品类=' || c.category
                               || ' 条目=' || c.item_name || ' 内部结算价 ' || c.price_cent || '分'
                               || CASE WHEN c.pack_quantity > 1 THEN '（每份 ' || c.pack_quantity || ' 件）' ELSE '' END
                               || ' 生效起=' || c.effective_from,
                           c.updated_at, c.updated_by
                      FROM internal_price_catalog c
                      LEFT JOIN merchants m ON m.id = c.merchant_id
                     WHERE c.is_draft = TRUE AND c.status = 'active'
                ) q
                ORDER BY updated_at DESC NULLS LAST, config_group, id
                """, new MapSqlParameterSource(), (rs, i) ->
                new PendingConfigDraft(rs.getString("id"), rs.getString("config_group"), rs.getString("summary"),
                        rs.getString("updated_by")));
    }

    /** 排名档位一行(落草案 / 读草案用)。 */
    public record TierRow(String id, int rankFrom, int rankTo, int shareBps) {
    }

    /** 待复核草案条目(供 overview 展示)。updatedBy:起草人(第十八批 DS 段第 729 条 729-R3:撤回只限起草人本人或最高权限,队列据此置灰)。 */
    public record PendingConfigDraft(String id, String configGroup, String summary, String updatedBy) {
    }
}
