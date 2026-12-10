package com.complex.platform.settlement;

// 文件版本：V0.09

import java.time.LocalDate;
import java.util.List;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * 批 4b 开票清单数据访问(V362:invoice_subject_rules + settlement_invoice_items)。
 *
 * <p>只做取数与落库,规则/税率解析复用既有两张配置表(见 {@link SettlementInvoiceService}):
 * 主体走 {@code revenue_stream_attribution}、费率走 {@code settlement_tax_configs}(第十八批 AR 段第 233 条 233-R2 起按开票主体与业务日期取版本)。
 */
@Repository
public class JdbcSettlementInvoiceRepository {

    /** 单头级条目(无分账行来源)在唯一键里的占位,与迁移 uq_sii_source_open 一致。 */
    static final String BILL_LEVEL_KEY = "__BILL__";

    /** 占用「已开票额度」的状态:待开票/开票中/已开票。红冲/作废/失败不占额。 */
    private static final String OPEN_STATUSES = "('pending','issuing','issued')";

    /**
     * 第十八批 DH 段第 395 条 E1-R13 二（追-63「已开票又要退的列待红冲」）：以某张单为原月单、已过账的追溯追收（差额行且为负）及其冲回（冲回行且为正）。
     * 补付另起 rta 组（{@link JdbcLedgerInvoiceRepository#RETRO_GROUPS_SQL}），不在这里。exec_months＝追溯行所在单的账期月（执行月）。
     */
    private static final String RETRO_RECOVERY_FROM = """
              FROM settlement_bill_retro_line_months mo
              JOIN settlement_bill_retro_lines l ON l.id = mo.line_id
              JOIN settlement_bills eb ON eb.id = l.bill_id
             WHERE l.status = 'posted' AND ((l.line_type = 'adjust' AND mo.amount_cent < 0) OR (l.line_type = 'reversal' AND mo.amount_cent > 0))
            """;

    /**
     * E1-R13 二：分账明细应退额，按（原月单、商户、是否专属直付）——专属直付行对 exclusive_full 明细，池分账行对其余方式。
     * 第十八批 DH 段第 395 条 E1P-R7（追-63）：通票指定本店套餐的内部结算价追溯追收（已执行、没冲回，{@link InternalPriceRetroAmounts#LIVE_COLLECT}）按单据营业日
     * 对到该月的单，并进专属直付那一组一起按金额从大到小扣；执行月取差额行的会计月。
     * 第十八批 DN 段第 502 条 502-R1（追-63「撤销追收同样的毛病登记」，JDN-25；口径同 {@link SettlementPostingService} 按明细净额过账：正额挂应付、负额挂
     * 追收应收）：另并入已过账、净额为负的撤销追收明细（exclusive_recovery 对专属直付那一组，pooled_recovery 对池分账那一组），按 settlement_item_recoveries
     * 逐原月单摊——只取负额的原月，负额最大的先扣，合计以|净额|为限；净额为正的明细已在追收月单上按净额开票，一律不回扣。各支带 kind（retro 追溯应退、
     * recovery 撤销追收），另出 retro_cent 与两类执行月（exec_months、recovery_months），供超开说明分开写各多少（JDN-26）。
     */
    private static final String MERCHANT_RETRO_RECOVERY = """
            SELECT x.bill_id, x.merchant_id, x.excl, SUM(x.cent) AS cent,
                   COALESCE(SUM(x.cent) FILTER (WHERE x.kind = 'retro'), 0) AS retro_cent,
                   string_agg(DISTINCT x.exec_month, ',' ORDER BY x.exec_month) FILTER (WHERE x.kind = 'retro') AS exec_months,
                   string_agg(DISTINCT x.exec_month, ',' ORDER BY x.exec_month) FILTER (WHERE x.kind = 'recovery' AND x.cent > 0) AS recovery_months
              FROM (SELECT mo.original_bill_id AS bill_id, l.merchant_id, l.kind = 'exclusive' AS excl, -mo.amount_cent AS cent,
                           to_char(eb.period_start, 'YYYY-MM') AS exec_month, 'retro' AS kind
            """ + RETRO_RECOVERY_FROM + """
                       AND l.kind IN ('exclusive', 'pooled')
                    UNION ALL
                    SELECT ob.id, ri.merchant_id, TRUE, -ri.impact_cent, ea.accounting_period, 'retro'
                      FROM settlement_config_retro_items ri
                      JOIN ar_ap_items ea ON ea.id = ri.adjustment_ref
                      JOIN settlement_bills ob ON ri.business_date BETWEEN ob.period_start AND ob.period_end
                                              AND (ob.project_id = ri.project_id OR ob.project_id IS NULL)
                     WHERE ri.document_type = '""" + InternalPriceRetroRecalculator.EXCLUSIVE + "' AND " + InternalPriceRetroAmounts.LIVE_COLLECT + """

                    UNION ALL
                    SELECT r.original_bill_id, i.merchant_id, i.distribution_method = 'exclusive_recovery',
                           LEAST(-r.amount_cent, GREATEST(0, -i.final_amount_cent - COALESCE(SUM(-r.amount_cent) OVER (
                               PARTITION BY r.item_id ORDER BY r.amount_cent, r.original_bill_id
                               ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING), 0))),
                           to_char(eb.period_start, 'YYYY-MM'), 'recovery'
                      FROM settlement_item_recoveries r
                      JOIN settlement_items i ON i.id = r.item_id
                      JOIN settlement_bills eb ON eb.id = i.bill_id
                     WHERE i.status = 'posted' AND i.distribution_method IN ('exclusive_recovery', 'pooled_recovery')
                       AND i.final_amount_cent < 0 AND r.amount_cent < 0
                   ) x
             GROUP BY x.bill_id, x.merchant_id, x.excl
            """;

    /**
     * E1-R13 二：各分账明细要扣的待红冲额（列 item_id、deduct_cent、exec_months）——该商户该组明细按 final_amount_cent 从大到小摊扣：
     * 本行扣 LEAST(本行, 应退额 − 之前各行合计)，不扣成负；{@link #listMerchantShares} 与 {@link #listOverIssued} 共用。
     * 502-R1：总扣额照旧，另按种类拆、先追溯后追收——本行追溯部分 retro_deduct_cent＝LEAST(本行扣额, 组内追溯合计 − 之前各行扣额合计)（不为负，之前各行扣额
     * 合计即 LEAST(应退额, 之前各行合计)），其余为撤销追收；两类执行月分列 exec_months、recovery_months。
     */
    private static final String MERCHANT_RETRO_DEDUCTION = """
            SELECT q.item_id, q.exec_months, q.recovery_months,
                   GREATEST(0, LEAST(q.final_amount_cent, q.cent - q.prior_cent)) AS deduct_cent,
                   LEAST(GREATEST(0, LEAST(q.final_amount_cent, q.cent - q.prior_cent)),
                         GREATEST(0, q.retro_cent - GREATEST(0, LEAST(q.cent, q.prior_cent)))) AS retro_deduct_cent
              FROM (SELECT i.id AS item_id, i.final_amount_cent, r.cent, r.retro_cent, r.exec_months, r.recovery_months,
                           COALESCE(SUM(GREATEST(i.final_amount_cent, 0)) OVER (
                               PARTITION BY i.bill_id, i.merchant_id, r.excl ORDER BY i.final_amount_cent DESC, i.id
                               ROWS BETWEEN UNBOUNDED PRECEDING AND 1 PRECEDING), 0) AS prior_cent
                      FROM settlement_items i
                      JOIN (""" + MERCHANT_RETRO_RECOVERY + """
                           ) r ON r.bill_id = i.bill_id AND r.merchant_id = i.merchant_id AND r.excl = (i.distribution_method = 'exclusive_full')
                     WHERE i.status <> 'reversed') q
            """;

    /** E1-R13 二：业态份额应退额，按（原月单、业态），域间份额与到期未核销归属两类合计。 */
    private static final String FORMAT_RETRO_RECOVERY = """
            SELECT mo.original_bill_id AS bill_id, l.business_format, -SUM(mo.amount_cent) AS cent,
                   string_agg(DISTINCT to_char(eb.period_start, 'YYYY-MM'), ',' ORDER BY to_char(eb.period_start, 'YYYY-MM')) AS exec_months
            """ + RETRO_RECOVERY_FROM + """
               AND l.kind IN ('inter_entity', 'unverified')
             GROUP BY mo.original_bill_id, l.business_format
            """;

    /** 业态份额应开额三列之和（f＝settlement_bill_format_shares）与要扣的待红冲额（r＝{@link #FORMAT_RETRO_RECOVERY}，不扣成负）。 */
    private static final String FORMAT_DUE = "f.inter_entity_net_cent + f.recovery_net_cent + f.unverified_net_cent";
    private static final String FORMAT_RETRO_DEDUCT = "GREATEST(0, LEAST(" + FORMAT_DUE + ", COALESCE(r.cent, 0)))";

    private final NamedParameterJdbcTemplate jdbcTemplate;

    public JdbcSettlementInvoiceRepository(NamedParameterJdbcTemplate jdbcTemplate) {
        this.jdbcTemplate = jdbcTemplate;
    }

    // ------------------------------------------------------------------
    // 规则(invoice_subject_rules):项目特例 > 平台默认 > 未配置(null)
    // ------------------------------------------------------------------

    /**
     * 第十八批 DN 段第 694 条 694-R1（BSM:1760「税率、税目、发票对象和红冲流程由系统按有效规则配置」；BSM:521「已发生的业务一律按当时生效的版本计算」）：
     * 某往来来源在业务日期（所属月末）当时生效的开票规则——已批准、生效起始日不晚于该日的最新版本，项目特例优先，出厂初值生效日为空、排最后
     * （写法同 {@link #findTaxRateVersion}）。草案、驳回、撤回的不取；没有返回 null（＝开票项目未配置）。
     */
    public InvoiceSubjectRule findRule(String projectId, String sourceKey, LocalDate date) {
        String sql = """
                SELECT source_key, income_type, revenue_stream, invoice_item_name, tax_category,
                       evidence_required, invoiceable
                  FROM invoice_subject_rules
                 WHERE source_key = :source_key AND status = 'active' AND NOT is_draft
                   AND (effective_from IS NULL OR effective_from <= :date)
                   AND (project_id = :project_id OR project_id IS NULL)
                 ORDER BY (project_id IS NOT NULL) DESC, effective_from DESC NULLS LAST
                 LIMIT 1
                """;
        var params = new MapSqlParameterSource()
                .addValue("project_id", projectId)
                .addValue("source_key", sourceKey)
                .addValue("date", date);
        return jdbcTemplate.query(sql, params, rs -> rs.next()
                ? new InvoiceSubjectRule(rs.getString("source_key"), rs.getString("income_type"), rs.getString("revenue_stream"),
                        rs.getString("invoice_item_name"), rs.getString("tax_category"),
                        rs.getString("evidence_required"), rs.getBoolean("invoiceable"))
                : null);
    }

    // ------------------------------------------------------------------
    // 税率(settlement_tax_configs,V646):主体特例 > 平台默认,取业务日期当时生效的版本(第十八批 AR 段第 233 条 233-R2)
    // ------------------------------------------------------------------

    /**
     * 某主体某收入类型某税种在业务日期当时生效的税率版本:主体特例优先,再取生效日不晚于该日的最新已生效版本(BSM:521「已发生的业务一律按当时生效的
     * 版本计算」);出厂种子生效日为空,排在有生效日的版本之后(NULLS LAST)。条件里不滤 applicable:新版本关掉这笔费用时不得退回旧版本。未配置返回 null。
     */
    public TaxRate findTaxRateVersion(String entityId, String incomeType, String taxType, LocalDate date) {
        String sql = """
                SELECT id, applicable, rate_bps, rounding_mode, effective_from FROM settlement_tax_configs
                 WHERE income_type = :income_type AND tax_type = :tax_type
                   AND status = 'active' AND is_draft = FALSE
                   AND (effective_from IS NULL OR effective_from <= :date)
                   AND (business_entity_id = :entity_id OR business_entity_id IS NULL)
                 ORDER BY (business_entity_id IS NOT NULL) DESC, effective_from DESC NULLS LAST
                 LIMIT 1
                """;
        var params = new MapSqlParameterSource()
                .addValue("entity_id", entityId)
                .addValue("income_type", incomeType)
                .addValue("tax_type", taxType)
                .addValue("date", date);
        return jdbcTemplate.query(sql, params, rs -> rs.next()
                ? new TaxRate(rs.getString("id"), rs.getBoolean("applicable"), rs.getInt("rate_bps"), rs.getString("rounding_mode"),
                        rs.getObject("effective_from", LocalDate.class))
                : null);
    }

    /** 同上;取到的版本「没有这笔费用」或未配置返回 null(= 不计这笔费用)。返回的 id 供计算依据固化所用版本(BSM:521「把所用配置版本固化在单上」)。 */
    public TaxRate findTaxRate(String entityId, String incomeType, String taxType, LocalDate date) {
        TaxRate version = findTaxRateVersion(entityId, incomeType, taxType, date);
        return version == null || !version.applicable() ? null : version;
    }

    // ------------------------------------------------------------------
    // 取数:结算单 / 分账行 / 商户结算主体
    // ------------------------------------------------------------------

    public InvoiceSource findBillSource(String billId) {
        String sql = """
                SELECT id, project_id, period_start, period_end, status,
                       -- S4:综合服务费拆两支(池链/专属,同一道费都归娱乐平台公司),开票应开额=两支合计。
                       comp_service_fee_pooled_cent + comp_service_fee_exclusive_cent AS comp_service_fee_cent
                  FROM settlement_bills WHERE id = :id
                """;
        var params = new MapSqlParameterSource().addValue("id", billId);
        return jdbcTemplate.query(sql, params, rs -> rs.next()
                ? new InvoiceSource(rs.getString("id"), rs.getString("project_id"),
                        rs.getObject("period_start", LocalDate.class), rs.getObject("period_end", LocalDate.class),
                        rs.getString("status"), rs.getLong("comp_service_fee_cent"))
                : null);
    }

    /**
     * 该结算单的各酒吧分账行(仅未冲正行进清单);第十八批 DH 段 E1-R13 二:应开额扣本单待红冲的追溯追收({@link #MERCHANT_RETRO_DEDUCTION});
     * 第十八批 DN 段 502-R1 起另扣以本单为原月、已过账且净额为负的撤销追收。
     */
    public List<BillMerchantShare> listMerchantShares(String billId) {
        String sql = """
                SELECT i.id, i.merchant_id, i.final_amount_cent - COALESCE(d.deduct_cent, 0) AS final_amount_cent,
                       COALESCE(m.settlement_entity_id, m.business_entity_id) AS entity_id,
                       m.merchant_name
                  FROM settlement_items i
                  LEFT JOIN merchants m ON m.id = i.merchant_id
                  LEFT JOIN (""" + MERCHANT_RETRO_DEDUCTION + """
                       ) d ON d.item_id = i.id
                 WHERE i.bill_id = :bill_id AND i.status <> 'reversed'
                 ORDER BY i.id
                """;
        var params = new MapSqlParameterSource().addValue("bill_id", billId);
        return jdbcTemplate.query(sql, params, (rs, i) -> new BillMerchantShare(
                rs.getString("id"), rs.getString("merchant_id"), rs.getLong("final_amount_cent"),
                rs.getString("entity_id"), rs.getString("merchant_name")));
    }

    /**
     * 第十八批 AZ 段 290-R1：结算单游乐、传媒、餐饮、零售四业态份额行的归属主体与应开额（域间份额＋追收＋到期未核销归属，月结过账同三列）。
     * 第十八批 DH 段 E1-R13 二：再扣本单该业态待红冲的追溯追收（{@link #FORMAT_RETRO_RECOVERY}）。
     */
    public List<FormatShare> listFormatShares(String billId) {
        String sql = "SELECT f.business_format, f.beneficiary_entity_id, " + FORMAT_DUE + " - " + FORMAT_RETRO_DEDUCT + " AS due_cent"
                + """

                  FROM settlement_bill_format_shares f
                  LEFT JOIN (""" + FORMAT_RETRO_RECOVERY + """
                       ) r ON r.bill_id = f.bill_id AND r.business_format = f.business_format
                 WHERE f.bill_id = :bill_id AND f.business_format IN ('amusement', 'media', 'catering', 'retail')
                 ORDER BY f.business_format
                """;
        return jdbcTemplate.query(sql, new MapSqlParameterSource().addValue("bill_id", billId), (rs, i) -> new FormatShare(
                rs.getString("business_format"), rs.getString("beneficiary_entity_id"), rs.getLong("due_cent")));
    }

    /** 290-R2：台账行应开额＝本行金额加回指它的冲正行（origin_item_id）金额；调整后的原行为 0。 */
    public long arApDueAmountCent(String arApItemId) {
        Long v = jdbcTemplate.queryForObject("""
                SELECT a.amount_cent + COALESCE((SELECT SUM(r.amount_cent) FROM ar_ap_items r WHERE r.origin_item_id = a.id), 0)
                  FROM ar_ap_items a WHERE a.id = :id
                """, new MapSqlParameterSource().addValue("id", arApItemId), Long.class);
        return v == null ? 0L : v;
    }

    /** 290-R2：该台账行已开额（占额三态合计）。 */
    public long sumOpenArApAmountCent(String arApItemId) {
        Long v = jdbcTemplate.queryForObject("""
                SELECT COALESCE(SUM(amount_cent), 0) FROM settlement_invoice_items
                 WHERE ar_ap_item_id = :id AND status IN """ + OPEN_STATUSES,
                new MapSqlParameterSource().addValue("id", arApItemId), Long.class);
        return v == null ? 0L : v;
    }

    /** 18AZ 收尾复核：补开演出结算开票行所需事实（项目、演出日取场次，收方、付方取结算行）。 */
    public record MediaInvoiceSource(String arApItemId, String projectId, LocalDate showDate, String payeeEntityId,
            String payerEntityId, String payerMerchantId) {
    }

    /**
     * 18AZ 收尾复核（BSM:1750「开票金额≤已收−已退−已开……退款后先红冲再重开」）：应开额（本行加指它的冲正行）高于占额三态合计的演出结算台账行，
     * 即开票行红冲或作废后额度释放的；调整后的原行应开为 0、冲正行不被结算行引用，都不列。
     */
    public List<MediaInvoiceSource> listMediaSettlementsToInvoice() {
        return jdbcTemplate.query("""
                SELECT a.id, s.project_id, s.show_date, st.payee_entity_id, st.payer_entity_id, st.payer_merchant_id
                  FROM ar_ap_items a
                  JOIN media_performance_settlements st ON st.ar_ap_item_id = a.id
                  JOIN media_performance_shows s ON s.id = st.show_id
                 WHERE a.source_type = 'media_performance_settlement'
                   AND a.amount_cent + COALESCE((SELECT SUM(r.amount_cent) FROM ar_ap_items r WHERE r.origin_item_id = a.id), 0)
                       > (SELECT COALESCE(SUM(i.amount_cent), 0) FROM settlement_invoice_items i
                           WHERE i.ar_ap_item_id = a.id AND i.status IN """ + OPEN_STATUSES + """
                         )
                 ORDER BY a.id
                """, new MapSqlParameterSource(), (rs, i) -> new MediaInvoiceSource(rs.getString(1), rs.getString(2),
                rs.getObject(3, LocalDate.class), rs.getString(4), rs.getString(5), rs.getString(6)));
    }

    /** 290-R2：商户收款主体（结算主体，缺了取经营主体，同 {@link #listMerchantShares}）；商户为空返回 null。 */
    public String findMerchantEntityId(String merchantId) {
        if (merchantId == null) {
            return null;
        }
        return jdbcTemplate.query("SELECT COALESCE(settlement_entity_id, business_entity_id) FROM merchants WHERE id = :id",
                new MapSqlParameterSource().addValue("id", merchantId), rs -> rs.next() ? rs.getString(1) : null);
    }

    public String findEntityName(String entityId) {
        if (entityId == null) {
            return null;
        }
        var params = new MapSqlParameterSource().addValue("id", entityId);
        return jdbcTemplate.query("SELECT entity_name FROM business_entities WHERE id = :id", params,
                rs -> rs.next() ? rs.getString("entity_name") : null);
    }

    // ------------------------------------------------------------------
    // 额度:已开票额(占额状态合计)——服务层用它算「应开 − 已开」
    // ------------------------------------------------------------------

    /** 694-R1：结算单来源的已开额按（结算单、来源键、分账行）算，同 {@code uq_sii_source_open}；规则改了收入类型也不重复生成。 */
    public long sumOpenAmountCent(String billId, String sourceKey, String settlementItemId) {
        String sql = """
                SELECT COALESCE(SUM(amount_cent), 0) FROM settlement_invoice_items
                 WHERE bill_id = :bill_id AND source_key = :source_key
                   AND COALESCE(settlement_item_id, :bill_level) = COALESCE(:item_id, :bill_level)
                   AND status IN """ + OPEN_STATUSES;
        var params = new MapSqlParameterSource()
                .addValue("bill_id", billId)
                .addValue("source_key", sourceKey)
                .addValue("item_id", settlementItemId)
                .addValue("bill_level", BILL_LEVEL_KEY);
        Long v = jdbcTemplate.queryForObject(sql, params, Long.class);
        return v == null ? 0L : v;
    }

    // ------------------------------------------------------------------
    // FS-022-R1：积分发行费月账单来源（已形成正式应收的账单；已收额取应收应付台账）
    // ------------------------------------------------------------------

    /** 锁住积分月账单行并取开票所需事实；尚未形成正式应收返回 null。同账单并发生成在此串行。 */
    public PointsBillSource lockPointsBillSource(String pointsBillId) {
        String sql = """
                SELECT b.id, b.project_id, b.billing_month, b.seller_entity_id, b.seller_merchant_id,
                       b.receiver_entity_id, a.paid_amount_cent
                  FROM ticket_points_monthly_bills b
                  JOIN ar_ap_items a ON a.id = b.ar_ap_item_id
                 WHERE b.id = :id
                   FOR UPDATE OF b
                """;
        return jdbcTemplate.query(sql, new MapSqlParameterSource().addValue("id", pointsBillId), rs -> rs.next()
                ? new PointsBillSource(rs.getString("id"), rs.getString("project_id"),
                        rs.getObject("billing_month", LocalDate.class), rs.getString("seller_entity_id"),
                        rs.getString("seller_merchant_id"), rs.getString("receiver_entity_id"),
                        rs.getLong("paid_amount_cent"))
                : null);
    }

    /** 已收额高于已开额（占额三态合计）的积分月账单，供定时作业逐张生成清单。 */
    public List<String> listPointsBillsToInvoice() {
        return jdbcTemplate.queryForList("""
                SELECT b.id FROM ticket_points_monthly_bills b
                  JOIN ar_ap_items a ON a.id = b.ar_ap_item_id
                 WHERE a.paid_amount_cent > (SELECT COALESCE(SUM(s.amount_cent), 0) FROM settlement_invoice_items s
                                              WHERE s.points_bill_id = b.id AND s.status IN """ + OPEN_STATUSES + """
                                            )
                 ORDER BY b.id
                """, new MapSqlParameterSource(), String.class);
    }

    public long sumOpenPointsAmountCent(String pointsBillId) {
        Long v = jdbcTemplate.queryForObject("""
                SELECT COALESCE(SUM(amount_cent), 0) FROM settlement_invoice_items
                 WHERE points_bill_id = :id AND status IN """ + OPEN_STATUSES,
                new MapSqlParameterSource().addValue("id", pointsBillId), Long.class);
        return v == null ? 0L : v;
    }

    // ------------------------------------------------------------------
    // 落库
    // ------------------------------------------------------------------

    public void insert(SettlementInvoiceItemRecord item) {
        String sql = """
                INSERT INTO settlement_invoice_items (
                    id, bill_id, settlement_item_id, project_id, period_start, period_end, income_type,
                    subject_entity_id, subject_name, invoice_item_name, tax_category, evidence_required,
                    amount_cent, vat_rate_bps, vat_amount_cent,
                    cultural_fee_applicable, cultural_fee_rate_bps, cultural_fee_cent,
                    status, remark, created_by, updated_by, points_bill_id, buyer_entity_id, buyer_merchant_id, ar_ap_item_id,
                    ledger_source, ledger_group_key, source_key
                ) VALUES (
                    :id, :bill_id, :settlement_item_id, :project_id, :period_start, :period_end, :income_type,
                    :subject_entity_id, :subject_name, :invoice_item_name, :tax_category, :evidence_required,
                    :amount_cent, :vat_rate_bps, :vat_amount_cent,
                    :cultural_fee_applicable, :cultural_fee_rate_bps, :cultural_fee_cent,
                    :status, :remark, :actor, :actor, :points_bill_id, :buyer_entity_id, :buyer_merchant_id, :ar_ap_item_id,
                    :ledger_source, :ledger_group_key, :source_key
                )
                """;
        jdbcTemplate.update(sql, new MapSqlParameterSource()
                .addValue("id", item.id())
                .addValue("bill_id", item.billId())
                .addValue("settlement_item_id", item.settlementItemId())
                .addValue("project_id", item.projectId())
                .addValue("period_start", item.periodStart())
                .addValue("period_end", item.periodEnd())
                .addValue("income_type", item.incomeType())
                .addValue("subject_entity_id", item.subjectEntityId())
                .addValue("subject_name", item.subjectName())
                .addValue("invoice_item_name", item.invoiceItemName())
                .addValue("tax_category", item.taxCategory())
                .addValue("evidence_required", item.evidenceRequired())
                .addValue("amount_cent", item.amountCent())
                .addValue("vat_rate_bps", item.vatRateBps())
                .addValue("vat_amount_cent", item.vatAmountCent())
                .addValue("cultural_fee_applicable", item.culturalFeeApplicable())
                .addValue("cultural_fee_rate_bps", item.culturalFeeRateBps())
                .addValue("cultural_fee_cent", item.culturalFeeCent())
                .addValue("status", item.status())
                .addValue("remark", item.remark())
                .addValue("actor", item.updatedBy())
                .addValue("points_bill_id", item.pointsBillId())
                .addValue("buyer_entity_id", item.buyerEntityId())
                .addValue("buyer_merchant_id", item.buyerMerchantId())
                .addValue("ar_ap_item_id", item.arApItemId())
                .addValue("ledger_source", item.ledgerSource())
                .addValue("ledger_group_key", item.ledgerGroupKey())
                .addValue("source_key", item.sourceKey()));
    }

    public String findStatus(String itemId) {
        var params = new MapSqlParameterSource().addValue("id", itemId);
        return jdbcTemplate.query("SELECT status FROM settlement_invoice_items WHERE id = :id", params,
                rs -> rs.next() ? rs.getString("status") : null);
    }

    /** 第十八批 DN 段 696-R1:流转到已开票时存实际开票金额、税额,流转到已红冲时存红字发票号、红冲金额、税额;其余流转不动这五列。 */
    public int updateStatus(String itemId, SettlementInvoiceService.StatusChangeRequest request, String actorId) {
        String sql = """
                UPDATE settlement_invoice_items
                   SET status = :status,
                       invoice_no = COALESCE(:invoice_no, invoice_no),
                       remark = COALESCE(:remark, remark),
                       actual_amount_cent = CASE WHEN :status = 'issued' THEN CAST(:actual_amount AS BIGINT) ELSE actual_amount_cent END,
                       actual_tax_cent = CASE WHEN :status = 'issued' THEN CAST(:actual_tax AS BIGINT) ELSE actual_tax_cent END,
                       red_invoice_no = CASE WHEN :status = 'reversed' THEN CAST(:red_invoice_no AS VARCHAR) ELSE red_invoice_no END,
                       reversed_amount_cent = CASE WHEN :status = 'reversed' THEN CAST(:reversed_amount AS BIGINT) ELSE reversed_amount_cent END,
                       reversed_tax_cent = CASE WHEN :status = 'reversed' THEN CAST(:reversed_tax AS BIGINT) ELSE reversed_tax_cent END,
                       updated_by = :actor, updated_at = now()
                 WHERE id = :id
                """;
        return jdbcTemplate.update(sql, new MapSqlParameterSource()
                .addValue("id", itemId).addValue("status", request.status())
                .addValue("invoice_no", request.invoiceNo()).addValue("remark", request.remark())
                .addValue("actual_amount", request.actualAmountCent()).addValue("actual_tax", request.actualTaxCent())
                .addValue("red_invoice_no", request.redInvoiceNo()).addValue("reversed_amount", request.reversedAmountCent())
                .addValue("reversed_tax", request.reversedTaxCent())
                .addValue("actor", actorId));
    }

    // ------------------------------------------------------------------
    // 查询:分页清单 + 按开票主体分组汇总
    // ------------------------------------------------------------------

    private static final String LIST_FILTER = """
             WHERE (CAST(:project_id AS VARCHAR) IS NULL OR project_id = CAST(:project_id AS VARCHAR))
               AND (CAST(:period_start AS DATE) IS NULL OR period_start = CAST(:period_start AS DATE))
               AND (CAST(:subject_entity_id AS VARCHAR) IS NULL OR subject_entity_id = CAST(:subject_entity_id AS VARCHAR))
               AND (CAST(:status AS VARCHAR) IS NULL OR status = CAST(:status AS VARCHAR))
            """;

    /**
     * 第十八批 DD 段第 458 条 458-R3（第十八批裁决 102「按出单那刻判」）：开票条目的出单那刻——平台单生成的行取所属结算单的建立时刻（补开、红冲重开都随原单）；
     * 非结算单来源（bill_id 为空）的不在该裁决内，取 'infinity' 使时刻条件恒真，仍按启用中的综合体判。表名限定。
     */
    private static final String ISSUED_AT = "COALESCE((SELECT sb.created_at FROM settlement_bills sb WHERE sb.id = settlement_invoice_items.bill_id),"
            + " 'infinity')";

    public List<SettlementInvoiceItemView> list(String projectId, LocalDate periodStart, String subjectEntityId,
            String status, java.util.Set<String> projects, int limit, int offset) {
        String sql = """
                SELECT id, bill_id, settlement_item_id, project_id, period_start, period_end, income_type,
                       subject_entity_id, subject_name, invoice_item_name, tax_category, evidence_required,
                       amount_cent, vat_rate_bps, vat_amount_cent,
                       cultural_fee_applicable, cultural_fee_rate_bps, cultural_fee_cent,
                       status, invoice_no, remark, points_bill_id, buyer_entity_id,
                       (SELECT be.entity_name FROM business_entities be WHERE be.id = buyer_entity_id) AS buyer_name, ar_ap_item_id,
                       ledger_source, source_key,
                       actual_amount_cent, actual_tax_cent, actual_amount_cent - amount_cent AS amount_difference_cent,
                       actual_tax_cent - vat_amount_cent AS tax_difference_cent, red_invoice_no, reversed_amount_cent, reversed_tax_cent,
                       (SELECT c.requested_by FROM settlement_invoice_corrections c
                         WHERE c.item_id = settlement_invoice_items.id AND c.status = 'pending_approval') AS pending_correction_by
                  FROM settlement_invoice_items
                """ + LIST_FILTER + com.complex.platform.access.AuditDataWindow.andPeriod("period_start", "period_end") // 372-S3-R3：外审数据时段按开票期间整段
                + SettlementProjectScope.and("project_id", ISSUED_AT, projects) // 第十八批 DD 段 458-R2：按可触及的综合体收窄（null＝不收窄）；458-R3：平台单生成的行按出单那刻判
                + """
                 ORDER BY period_start DESC, subject_name NULLS LAST, income_type, id
                 LIMIT :limit OFFSET :offset
                """;
        return jdbcTemplate.query(sql, filterParams(projectId, periodStart, subjectEntityId, status, projects)
                .addValue("limit", limit).addValue("offset", offset),
                (rs, i) -> new SettlementInvoiceItemView(
                        rs.getString("id"), rs.getString("bill_id"), rs.getString("settlement_item_id"),
                        rs.getString("project_id"), rs.getObject("period_start", LocalDate.class),
                        rs.getObject("period_end", LocalDate.class), rs.getString("income_type"),
                        rs.getString("subject_entity_id"), rs.getString("subject_name"),
                        rs.getString("invoice_item_name"), rs.getString("tax_category"),
                        rs.getString("evidence_required"), rs.getLong("amount_cent"),
                        rs.getInt("vat_rate_bps"), rs.getLong("vat_amount_cent"),
                        rs.getBoolean("cultural_fee_applicable"), rs.getInt("cultural_fee_rate_bps"),
                        rs.getLong("cultural_fee_cent"), rs.getString("status"),
                        rs.getString("invoice_no"), rs.getString("remark"), rs.getString("points_bill_id"),
                        rs.getString("buyer_entity_id"), rs.getString("buyer_name"), rs.getString("ar_ap_item_id"),
                        rs.getString("ledger_source"), rs.getString("source_key"),
                        rs.getObject("actual_amount_cent", Long.class), rs.getObject("actual_tax_cent", Long.class),
                        rs.getObject("amount_difference_cent", Long.class), rs.getObject("tax_difference_cent", Long.class),
                        rs.getString("red_invoice_no"), rs.getObject("reversed_amount_cent", Long.class),
                        rs.getObject("reversed_tax_cent", Long.class), rs.getString("pending_correction_by")));
    }

    public long count(String projectId, LocalDate periodStart, String subjectEntityId, String status, java.util.Set<String> projects) {
        String sql = "SELECT count(*) FROM settlement_invoice_items" + LIST_FILTER
                + com.complex.platform.access.AuditDataWindow.andPeriod("period_start", "period_end") // 372-S3-R3：与清单同一条件
                + SettlementProjectScope.and("project_id", ISSUED_AT, projects); // 458-R2、458-R3：与清单同一条件
        Long v = jdbcTemplate.queryForObject(sql, filterParams(projectId, periodStart, subjectEntityId, status, projects),
                Long.class);
        return v == null ? 0L : v;
    }

    /** 按开票主体分组汇总(财务拿到即按主体开票);已红冲/已作废不计入。 */
    public List<InvoiceSubjectSummary> summarizeBySubject(String projectId, LocalDate periodStart, java.util.Set<String> projects) {
        String sql = """
                SELECT subject_entity_id, subject_name,
                       COUNT(*)                        AS item_count,
                       COALESCE(SUM(amount_cent), 0)   AS amount_cent,
                       COALESCE(SUM(vat_amount_cent), 0) AS vat_amount_cent,
                       COALESCE(SUM(cultural_fee_cent), 0) AS cultural_fee_cent
                  FROM settlement_invoice_items
                """ + LIST_FILTER + com.complex.platform.access.AuditDataWindow.andPeriod("period_start", "period_end") // 第十八批 DK 段第 580 条 580-R1：与清单同口径（开票期间整段）
                + SettlementProjectScope.and("project_id", ISSUED_AT, projects) + """
                   AND status NOT IN ('reversed','voided')
                 GROUP BY subject_entity_id, subject_name
                 ORDER BY subject_name NULLS LAST
                """;
        return jdbcTemplate.query(sql, filterParams(projectId, periodStart, null, null, projects),
                (rs, i) -> new InvoiceSubjectSummary(
                        rs.getString("subject_entity_id"), rs.getString("subject_name"),
                        rs.getInt("item_count"), rs.getLong("amount_cent"),
                        rs.getLong("vat_amount_cent"), rs.getLong("cultural_fee_cent")));
    }

    /**
     * 已超开明细:同来源【已开额】(占额三态合计)> 结算单当期【应开额】。
     * 只会在结算单重跑(退款/冲正致金额下调)后出现;业务 HTML 要求「退款后先红冲再重开」。
     * 第十八批 AZ 段 290-R1:单头级行的应开额按收入类型取——ticket 取门票综合服务费两支合计,game、show、catering、retail 取该业态份额行三列之和;
     * 290-R2:传媒演出结算行(ar_ap_item_id 非空)的应开额＝该台账行加回指它的冲正行(调整后原行为 0)。
     * 第十八批 BU 段 374-R1:台账来源月度组行(ledger_group_key 非空)的应开额＝该组应开额({@link JdbcLedgerInvoiceRepository#GROUPS_SQL}),为负按 0;
     * 第十八批 DN 段第 617 条 617-R1 起该组应开额＝账面应得与已收取小。
     * 第十八批 DH 段第 395 条 E1-R13 二(追-63):分账明细与业态份额行的应开额同 {@link #listMerchantShares}、{@link #listFormatShares} 扣待红冲的追溯追收,
     * 另带本行扣掉的追溯应退额、执行月与原月(retro_cent、retro_months、original_month)供页面写说明;其余行这三列为空。
     * 第十八批 DN 段第 694 条 694-R1:结算单来源按来源键成组(门票综合服务费 ticket_service_fee、业态份额 pass_format_share:业态),同组前后两行
     * 收入类型不同也不拆组;三支都显示组内 MIN(income_type),开票项目未配置的行为空。
     * 第十八批 DN 段第 533 条 533-R1(追-63;BSM:1750「退款后先红冲再重开」;JDN2-10):三支都另带 issued_cent(其中已开票的,只有它要红冲,待开票、开票中的
     * 作废即可)、recovery_cent／recovery_months、refund_cent／refund_months(台账组的撤销追收与成功退款额及执行月)、ledger_source、project_id、
     * biz_merchant_id(换营业月用),台账组与传媒演出结算行的追溯应退额、执行月与原月也带出,供 {@link SettlementInvoiceService} 写超开原因。
     * 第十八批 DN 段第 502 条 502-R1(追-63;JDN-25、JDN-26):分账明细行的扣额拆成追溯应退(retro_cent／retro_months)与已过账撤销追收
     * (recovery_cent／recovery_months,执行月为追收明细所在单的月)两部分,分开写各多少。
     */
    public List<OverIssuedRow> listOverIssued(String projectId, LocalDate periodStart, java.util.Set<String> projects) {
        String sql = """
                SELECT * FROM (
                    SELECT s.bill_id, MIN(s.income_type) AS income_type, s.settlement_item_id,
                           MIN(s.subject_name) AS subject_name,
                           COALESCE(i.final_amount_cent - COALESCE(d.deduct_cent, 0), CASE WHEN s.source_key = 'ticket_service_fee'
                                   THEN b.comp_service_fee_pooled_cent + b.comp_service_fee_exclusive_cent
                                   ELSE COALESCE(""" + FORMAT_DUE + " - " + FORMAT_RETRO_DEDUCT + """
                                                 , 0) END) AS due_amount_cent,
                           SUM(s.amount_cent) AS open_amount_cent,
                           COALESCE(d.retro_deduct_cent, """ + FORMAT_RETRO_DEDUCT + """
                                   ) AS retro_cent, COALESCE(d.exec_months, r.exec_months) AS retro_months, b.period_start AS original_month,
                           SUM(CASE WHEN s.status = 'issued' THEN s.amount_cent ELSE 0 END) AS issued_cent,
                           COALESCE(d.deduct_cent - d.retro_deduct_cent, 0) AS recovery_cent, d.recovery_months AS recovery_months,
                           0::bigint AS refund_cent, NULL::text AS refund_months, NULL::varchar AS ledger_source,
                           NULL::varchar AS project_id, NULL::varchar AS biz_merchant_id
                      FROM settlement_invoice_items s
                      JOIN settlement_bills b ON b.id = s.bill_id
                      LEFT JOIN settlement_items i ON i.id = s.settlement_item_id
                      LEFT JOIN (""" + MERCHANT_RETRO_DEDUCTION + """
                           ) d ON d.item_id = s.settlement_item_id
                      LEFT JOIN settlement_bill_format_shares f ON f.bill_id = s.bill_id AND s.settlement_item_id IS NULL
                           AND s.source_key = 'pass_format_share:' || f.business_format
                      LEFT JOIN (""" + FORMAT_RETRO_RECOVERY + """
                           ) r ON r.bill_id = f.bill_id AND r.business_format = f.business_format
                     WHERE s.status IN ('pending','issuing','issued')
                       AND (CAST(:project_id AS VARCHAR) IS NULL OR s.project_id = CAST(:project_id AS VARCHAR))
                       AND (CAST(:period_start AS DATE) IS NULL OR s.period_start = CAST(:period_start AS DATE))
                    """ + com.complex.platform.access.AuditDataWindow.andPeriod("s.period_start", "s.period_end") // 580-R1：s. 前缀，结算单 b 也有 period_start
                    + SettlementProjectScope.and("s.project_id", "b.created_at", projects) + """
                     GROUP BY s.bill_id, s.source_key, s.settlement_item_id,
                              i.final_amount_cent, b.comp_service_fee_pooled_cent, b.comp_service_fee_exclusive_cent,
                              f.inter_entity_net_cent, f.recovery_net_cent, f.unverified_net_cent, d.deduct_cent, d.exec_months, r.cent,
                              r.exec_months, b.period_start, d.retro_deduct_cent, d.recovery_months
                    UNION ALL
                    SELECT NULL, MIN(s.income_type), NULL, MIN(s.subject_name),
                           a.amount_cent + COALESCE((SELECT SUM(r.amount_cent) FROM ar_ap_items r WHERE r.origin_item_id = a.id), 0),
                           SUM(s.amount_cent), 0, NULL, MIN(s.period_start), SUM(CASE WHEN s.status = 'issued' THEN s.amount_cent ELSE 0 END),
                           0, NULL, 0, NULL, 'media_performance_settlement', NULL, NULL
                      FROM settlement_invoice_items s
                      JOIN ar_ap_items a ON a.id = s.ar_ap_item_id
                     WHERE s.status IN ('pending','issuing','issued')
                       AND (CAST(:project_id AS VARCHAR) IS NULL OR s.project_id = CAST(:project_id AS VARCHAR))
                       AND (CAST(:period_start AS DATE) IS NULL OR s.period_start = CAST(:period_start AS DATE))
                    """ + com.complex.platform.access.AuditDataWindow.andPeriod("s.period_start", "s.period_end") // 580-R1
                    + SettlementProjectScope.and("s.project_id", projects) + """
                     GROUP BY a.id, a.amount_cent
                    UNION ALL
                    SELECT NULL, MIN(s.income_type), NULL, MIN(s.subject_name), GREATEST(g.due_cent, 0), SUM(s.amount_cent), g.cut_retro_cent,
                           g.cut_retro_months, g.period_start, SUM(CASE WHEN s.status = 'issued' THEN s.amount_cent ELSE 0 END), g.cut_recovery_cent,
                           g.cut_recovery_months, g.cut_refund_cent, g.cut_refund_months, g.ledger_source, g.project_id, g.biz_merchant_id
                      FROM settlement_invoice_items s
                      JOIN (""" + JdbcLedgerInvoiceRepository.GROUPS_SQL + """
                      ) g ON g.group_key = s.ledger_group_key
                     WHERE s.status IN ('pending','issuing','issued')
                       AND (CAST(:project_id AS VARCHAR) IS NULL OR s.project_id = CAST(:project_id AS VARCHAR))
                       AND (CAST(:period_start AS DATE) IS NULL OR s.period_start = CAST(:period_start AS DATE))
                    """ + com.complex.platform.access.AuditDataWindow.andPeriod("s.period_start", "s.period_end") // 580-R1
                    + SettlementProjectScope.and("s.project_id", projects) + """
                     GROUP BY g.group_key, g.due_cent, g.cut_retro_cent, g.cut_retro_months, g.period_start, g.cut_recovery_cent,
                              g.cut_recovery_months, g.cut_refund_cent, g.cut_refund_months, g.ledger_source, g.project_id, g.biz_merchant_id
                ) t
                 WHERE open_amount_cent > due_amount_cent
                 ORDER BY bill_id NULLS LAST, income_type
                """;
        var params = new MapSqlParameterSource()
                .addValue("project_id", projectId)
                .addValue("period_start", periodStart)
                .addValue("project_scope", projects); // 458-R2
        return jdbcTemplate.query(sql, params, (rs, i) -> new OverIssuedRow(
                rs.getString("bill_id"), rs.getString("income_type"), rs.getString("settlement_item_id"),
                rs.getString("subject_name"), rs.getLong("due_amount_cent"), rs.getLong("open_amount_cent"),
                rs.getLong("retro_cent"), rs.getString("retro_months"), rs.getObject("original_month", LocalDate.class), rs.getLong("issued_cent"),
                rs.getLong("recovery_cent"), rs.getString("recovery_months"), rs.getLong("refund_cent"), rs.getString("refund_months"),
                rs.getString("ledger_source"), rs.getString("project_id"), rs.getString("biz_merchant_id")));
    }

    private static MapSqlParameterSource filterParams(String projectId, LocalDate periodStart,
            String subjectEntityId, String status, java.util.Set<String> projects) {
        return new MapSqlParameterSource()
                .addValue("project_id", projectId)
                .addValue("period_start", periodStart)
                .addValue("subject_entity_id", subjectEntityId)
                .addValue("status", status)
                .addValue("project_scope", projects);
    }

    // ------------------------------------------------------------------
    // 投影
    // ------------------------------------------------------------------

    /**
     * 税率版本(settlement_tax_configs 一行):applicable 有没有这笔费用;rateBps 万分比;roundingMode 该版本涉税金额舍入方式(695-R1,HALF_UP/DOWN/UP,
     * 即 java.math.RoundingMode 同名常量);effectiveFrom 为空=出厂种子、自始有效。
     */
    public record TaxRate(String id, boolean applicable, int rateBps, String roundingMode, LocalDate effectiveFrom) {
    }

    /** 开票规则(invoice_subject_rules 一行;694-R1 按来源键取,incomeType 等为空即开票项目未配置)。 */
    public record InvoiceSubjectRule(String sourceKey, String incomeType, String revenueStream, String invoiceItemName,
            String taxCategory, String evidenceRequired, boolean invoiceable) {
    }

    /** 生成清单的来源结算单头。 */
    public record InvoiceSource(String billId, String projectId, LocalDate periodStart, LocalDate periodEnd,
            String status, long compServiceFeeCent) {
    }

    /** 290-R1：结算单一行业态份额（业态、归属主体、应开额）。 */
    public record FormatShare(String businessFormat, String beneficiaryEntityId, long dueAmountCent) {
    }

    /** 结算单下的一条酒吧分账(含该商户的收款主体)。 */
    public record BillMerchantShare(String settlementItemId, String merchantId, long finalAmountCent,
            String entityId, String merchantName) {
    }

    /** 清单条目只读视图。 */
    public record SettlementInvoiceItemView(String id, String billId, String settlementItemId, String projectId,
            LocalDate periodStart, LocalDate periodEnd, String incomeType, String subjectEntityId, String subjectName,
            String invoiceItemName, String taxCategory, String evidenceRequired, long amountCent, int vatRateBps,
            long vatAmountCent, boolean culturalFeeApplicable, int culturalFeeRateBps, long culturalFeeCent,
            String status, String invoiceNo, String remark,
            // FS-022-R1：积分发行费行的来源账单与购方（合同销售方）；结算单行为 null。
            String pointsBillId, String buyerEntityId, String buyerName,
            // 第十八批 AZ 段 290-R2：传媒演出结算行的来源台账行；其余为 null。
            String arApItemId,
            // 第十八批 BU 段 374-R1：台账来源月度组行的来源类型（响应键 ledger_source）；其余为 null。
            String ledgerSource,
            // 第十八批 DN 段 694-R1：往来来源键（响应键 source_key），取开票规则用；invoiceItemName、incomeType 为空即开票项目未配置。
            String sourceKey,
            // 第十八批 DN 段第 696 条 696-R1（PGM:302；JDN2-27、JDN2-35、JDN2-36）：开票平台开出的实际开票金额、实际税额，与清单金额、系统计算税额之差
            // （实际−清单，未登记为空，只显示）；红字发票号、红冲金额、红冲税额（负数）；该行待审批改正申请的申请人（没有为空）。
            Long actualAmountCent, Long actualTaxCent, Long amountDifferenceCent, Long taxDifferenceCent,
            String redInvoiceNo, Long reversedAmountCent, Long reversedTaxCent, String pendingCorrectionBy) {
    }

    /** FS-022-R1：开票所需的积分月账单事实（收款方＝开票主体，合同销售方＝购方，已收额取应收应付台账）。 */
    public record PointsBillSource(String pointsBillId, String projectId, LocalDate billingMonth, String sellerEntityId,
            String sellerMerchantId, String receiverEntityId, long paidAmountCent) {
    }

    /** 按开票主体的分组汇总。 */
    public record InvoiceSubjectSummary(String subjectEntityId, String subjectName, int itemCount,
            long amountCent, long vatAmountCent, long culturalFeeCent) {
    }

    /**
     * 已超开一行(已开额 > 应开额);retroCent、retroMonths、originalMonth 为其中追溯应退额、执行月(逗号分隔 YYYY-MM)与原月(E1-R13 二)。
     * 533-R1:issuedCent 为其中已开票的(超过应开额才要先红冲);recoveryCent／recoveryMonths、refundCent／refundMonths 为台账组的撤销追收与成功退款额及
     * 执行月(YYYY-MM 或「@纪元秒」),502-R1 起分账明细行为已过账撤销追收回扣本行的部分及其执行月;ledgerSource 为台账来源(结算单行为空)；
     * projectId、bizMerchantId 供把时刻换成营业月。
     */
    public record OverIssuedRow(String billId, String incomeType, String settlementItemId, String subjectName,
            long dueAmountCent, long openAmountCent, long retroCent, String retroMonths, LocalDate originalMonth, long issuedCent,
            long recoveryCent, String recoveryMonths, long refundCent, String refundMonths, String ledgerSource, String projectId,
            String bizMerchantId) {
    }
}
