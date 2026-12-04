package com.complex.platform.settlement;

// 文件版本：V0.01

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.finance.FinanceService;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DH 段第 395 条 E1P-R4（追-1、追-2、追-32、追-34、追-36、追-145～156、追-159、追-162～168、追-195）：内部结算价（internal_price_catalog）的追溯重算器。
 *
 * <p>只认同一条价目（单据锁定的价目行与申请版本同一 item_code，追-145）；六类单据：通票送酒、通票指定本店的套餐、游乐入场、故障补偿重给的一份、
 * 积分兑换券（按发券营业日，没核销的也列，改-3、追-153、追-154）、营销赠券（按核销营业日，追-170）。只列当时真给了店家钱的（有原应付或结算记录，追-163、追-195）。
 * 每笔都是一份，重算价＝该版本的价；现在额＝单据锁定额加此前已执行的影响（追-2）。挂账、成本归属与冲回见 {@link InternalPriceRetroPosting}。
 */
@Component
public class InternalPriceRetroRecalculator implements SettlementConfigRetroRecalculator {

    static final String CONFIG_TYPE = "internal_price_item";
    static final String FEE_LABEL = "内部结算价";
    static final String DRINK = "pass_gift_drink_verification";
    static final String EXCLUSIVE = "pass_exclusive_verification";
    static final String AMUSEMENT = "amusement_domain_settlement_line";
    static final String COMPENSATION = "compensation_fulfillment";
    static final String POINTS_VOUCHER = "points_voucher";
    static final String GIFT_VOUCHER = "gift_voucher_redemption";
    static final Map<String, String> TYPE_LABELS = Map.of(DRINK, "通票送酒", EXCLUSIVE, "通票指定本店的套餐", AMUSEMENT, "游乐入场",
            COMPENSATION, "补偿给客人的", POINTS_VOUCHER, "客人拿券领的", GIFT_VOUCHER, "客人拿券领的");

    private final NamedParameterJdbcTemplate jdbc;
    private final BusinessDayResolver businessDays;
    private final FinanceService financeService;
    private final JdbcSettlementConfigRetroRepository repository;
    private final InternalPriceRetroPosting posting;
    private final InternalPriceScope priceScope;
    private final JdbcSettlementConfigWriteRepository catalog;
    private final AuthorizationService auth;

    public InternalPriceRetroRecalculator(NamedParameterJdbcTemplate jdbc, BusinessDayResolver businessDays, FinanceService financeService,
                                          JdbcSettlementConfigRetroRepository repository, InternalPriceRetroPosting posting,
                                          InternalPriceScope priceScope, JdbcSettlementConfigWriteRepository catalog, AuthorizationService auth) {
        this.jdbc = jdbc;
        this.businessDays = businessDays;
        this.financeService = financeService;
        this.repository = repository;
        this.posting = posting;
        this.priceScope = priceScope;
        this.catalog = catalog;
        this.auth = auth;
    }

    @Override
    public String configType() {
        return CONFIG_TYPE;
    }

    @Override
    public String feeLabel() {
        return FEE_LABEL;
    }

    // ================= 版本（E1P-R4 一） =================

    @Override
    public List<RetroVersion> versions() {
        return jdbc.query(VERSION_SQL + " ORDER BY c.effective_from DESC, c.id", new MapSqlParameterSource().addValue("id", null, java.sql.Types.VARCHAR),
                (rs, i) -> retroVersion(rs));
    }

    /** 曾经生效过的都能申请，待审期间被替换照申请那一版（追-32、追-1）。 */
    @Override
    public RetroVersion version(String configId) {
        List<RetroVersion> rows = jdbc.query(VERSION_SQL, new MapSqlParameterSource().addValue("id", configId, java.sql.Types.VARCHAR),
                (rs, i) -> retroVersion(rs));
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /**
     * 与价目列表同一套「看得到」：最高权限、平台管理员看全部；不挂商户的员工只看本公司可办的条目（第 355 条口径），追溯页不比价目列表看得宽。
     */
    @Override
    public boolean visibleTo(AccessActor actor, RetroVersion version) {
        if (auth.isMasterAuthority(actor)) {
            return true;
        }
        try {
            auth.currentMerchantScope();
            return true;
        } catch (ApiException error) {
            if (!"MERCHANT_SCOPE_REQUIRED".equals(error.code())) {
                throw error;
            }
        }
        List<JdbcSettlementConfigWriteRepository.CatalogEntryRow> row = catalog.listCatalogEntries(null, null, null, false, true).stream()
                .filter(c -> c.id().equals(version.configId())).toList();
        return !priceScope.handledBy(actor.id(), row).isEmpty();
    }

    // ================= 列单（E1P-R4 二、三、四） =================

    @Override
    public List<RetroDocument> documents(RetroScope scope) {
        Map<String, Object> head = jdbc.queryForMap("SELECT item_code, price_cent FROM internal_price_catalog WHERE id = :id",
                Map.of("id", scope.version().configId()));
        String code = (String) head.get("item_code");
        long price = ((Number) head.get("price_cent")).longValue();
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("code", code).addValue("from", scope.from()).addValue("to", scope.to())
                .addValue("lo", Timestamp.from(scope.from().minusDays(1).atStartOfDay(LocalZone.ID).toInstant()))
                .addValue("hi", Timestamp.from(scope.to().plusDays(2).atStartOfDay(LocalZone.ID).toInstant()));
        // 先锁后读，两句分开（READ COMMITTED 下第二句才看得到锁等待期间别人提交的结果）；与核销冲正、退票打款、券核销串行。
        jdbc.queryForList(LOCK_VERIFICATIONS, p, String.class);
        jdbc.queryForList(LOCK_VOUCHERS, p, String.class);
        Map<String, String> originals = originalLabels(code);
        List<RetroDocument> out = new ArrayList<>();
        for (Map.Entry<String, String> sql : DOCUMENT_SQL.entrySet()) {
            String type = sql.getKey();
            Map<String, Long> executed = repository.executedImpacts(type);
            jdbc.query(sql.getValue(), p, rs -> {
                String merchant = rs.getString("merchant");
                String project = rs.getString("project_id");
                Instant at = rs.getTimestamp("at").toInstant();
                LocalDate fixedDay = rs.getObject("day", LocalDate.class);
                LocalDate day = fixedDay != null ? fixedDay : businessDays.merchantBusinessDate(project, merchant, at);
                if (!scope.covers(day, at) || !scope.coversProject(project)) {
                    return;
                }
                String id = rs.getString("id");
                String config = rs.getString("config");
                boolean bar = "bar".equals(rs.getString("merchant_type"));
                String original = config == null ? RetroText.money(rs.getLong("amount")) : originals.getOrDefault(config,
                        RetroText.money(rs.getLong("amount")));
                if (POINTS_VOUCHER.equals(type)) {
                    original = original + "，发券时锁的价";
                }
                out.add(new RetroDocument(type, id, label(type, rs), day, project, merchant, null, bar ? "bar" : "project", bar ? merchant : project,
                        config, original, rs.getLong("amount") + executed.getOrDefault(id, 0L), price, null, null, false, false, List.of()));
            });
        }
        return out;
    }

    /**
     * 只查有单据的（店家, 综合体, 营业日）与发券那几天（酒吧查本店、其余查综合体，追-74）；发在范围里的券不论核销、过期、作废都查（追-156）。
     */
    @Override
    public List<String> nonFinalDays(RetroScope scope, List<RetroDocument> docs) {
        Set<List<String>> keys = new LinkedHashSet<>();
        docs.forEach(d -> keys.add(List.of(d.merchantId(), d.projectId(), d.businessDate().toString())));
        jdbc.query("""
                SELECT DISTINCT d.merchant_id, m.project_id, i.settlement_issue_date FROM voucher_instances i
                  JOIN voucher_definitions d ON d.id = i.definition_id
                  JOIN merchants m ON m.id = d.merchant_id
                  JOIN internal_price_catalog c ON c.id = :id AND c.item_code = d.catalog_item_code
                 WHERE i.settlement_issue_date BETWEEN :from AND :to
                """, new MapSqlParameterSource().addValue("id", scope.version().configId()).addValue("from", scope.from()).addValue("to", scope.to()),
                rs -> {
                    if (scope.coversProject(rs.getString(2))) {
                        keys.add(List.of(rs.getString(1), rs.getString(2), rs.getObject(3, LocalDate.class).toString()));
                    }
                });
        Set<String> out = new LinkedHashSet<>();
        // ponytail: 逐日各查一次，单据多、日子多时慢；量大了改成一次取区间再按日筛。
        keys.forEach(k -> {
            LocalDate d = LocalDate.parse(k.get(2));
            out.addAll(financeService.nonFinalDays(k.get(0), k.get(1), d, d, RetroGates.FINAL_CATEGORIES));
        });
        return new ArrayList<>(out);
    }

    // ================= 执行（E1P-R5） =================

    @Override
    public String apply(RetroExecution exec, RetroDocument doc) {
        return posting.ref(exec, doc);
    }

    @Override
    public void afterApply(RetroExecution exec, List<RetroDocument> docs) {
        posting.post(exec, docs);
    }

    @Override
    public Map<String, RetroReversed> reversed(String applicationId) {
        return posting.reversed(applicationId);
    }

    @Override
    public String settledNote(String applicationId, LocalDate executedOn) {
        return "（差额已记账，按付账日收付）";
    }

    /**
     * 批准页另列还有几张券没核销（追-155）：提交时按这次列出的，详情按申请明细里现在还没核销、没失效的重算（执行时的合计不变）。
     */
    @Override
    public List<String> notes(RetroScope scope, List<RetroDocument> docs) {
        Map<String, Long> impacts = new LinkedHashMap<>();
        if (!docs.isEmpty()) {
            docs.stream().filter(d -> POINTS_VOUCHER.equals(d.documentType()) && d.impactCent() != 0L)
                    .forEach(d -> impacts.put(d.documentId(), d.impactCent()));
        } else if (scope.applicationId() != null) {
            jdbc.query("""
                    SELECT document_id, impact_cent FROM settlement_config_retro_items
                     WHERE application_id = :app AND document_type = :type AND impact_cent <> 0
                       AND phase = CASE WHEN EXISTS (SELECT 1 FROM settlement_config_retro_items x WHERE x.application_id = :app AND x.phase = 'executed')
                                        THEN 'executed' ELSE 'submitted' END
                    """, new MapSqlParameterSource().addValue("app", scope.applicationId()).addValue("type", POINTS_VOUCHER),
                    rs -> {
                        impacts.put(rs.getString(1), rs.getLong(2));
                    });
        }
        if (impacts.isEmpty()) {
            return List.of();
        }
        long[] sum = new long[2];
        jdbc.query("""
                SELECT i.id FROM voucher_instances i
                 WHERE i.id IN (:ids) AND i.status = 'issued' AND (i.expires_at IS NULL OR i.expires_at > now())
                   AND NOT EXISTS (SELECT 1 FROM voucher_redemption_records r WHERE r.voucher_instance_id = i.id)
                """, new MapSqlParameterSource("ids", impacts.keySet()), rs -> {
            sum[0]++;
            sum[1] += impacts.get(rs.getString(1));
        });
        if (sum[0] == 0) {
            return List.of();
        }
        return List.of("其中还有 " + sum[0] + " 张券没核销，最多" + (sum[1] >= 0 ? "再补 " : "少付 ") + RetroText.money(sum[1])
                + "，以后客人核销时直接按新价付");
    }

    // ================= 文字 =================

    /** 「天台酒吧 · 莫吉托 · 通票送酒 · 订单 … · 核销 …」，商户编号、行编号不出现（已-15）。 */
    private static String label(String type, ResultSet rs) throws SQLException {
        StringBuilder text = new StringBuilder(rs.getString("merchant_name")).append(" · ").append(rs.getString("item_name")).append(" · ")
                .append(TYPE_LABELS.get(type));
        String order = rs.getString("order_no");
        if (order != null) {
            text.append(" · 订单 ").append(order);
        }
        String no = rs.getString("no");
        if (POINTS_VOUCHER.equals(type) || GIFT_VOUCHER.equals(type)) {
            text.append(" · 券 ").append(no).append(rs.getBoolean("redeemed") ? " · 已核销" : " · 还没核销");
        } else if (no != null) {
            text.append(" · 核销 ").append(no);
        }
        return text.toString();
    }

    /** 「30.00 元（2026 年 9 月 1 日起）」，没填生效日的写「30.00 元」。 */
    private Map<String, String> originalLabels(String code) {
        Map<String, String> out = new HashMap<>();
        jdbc.query("SELECT id, price_cent, pack_quantity, effective_from FROM internal_price_catalog WHERE item_code = :code AND is_draft = FALSE",
                Map.of("code", code), rs -> {
                    LocalDate from = rs.getObject("effective_from", LocalDate.class);
                    out.put(rs.getString("id"), value(rs.getLong("price_cent"), rs.getInt("pack_quantity"))
                            + (from == null ? "" : "（" + RetroText.date(from) + "起）"));
                });
        return out;
    }

    private static String value(long price, int pack) {
        return pack > 1 ? RetroText.money(price).replace(" 元", " 元／份（" + pack + " 件）") : RetroText.money(price);
    }

    /** 「长沙 · 天台酒吧 · 莫吉托 35.00 元（2026 年 11 月 6 日起）」。 */
    private static RetroVersion retroVersion(ResultSet rs) throws SQLException {
        LocalDate from = rs.getObject("effective_from", LocalDate.class);
        String value = value(rs.getLong("price_cent"), rs.getInt("pack_quantity"));
        String summary = rs.getString("project_name") + " · " + rs.getString("merchant_name") + " · " + rs.getString("item_name") + " " + value
                + "（" + RetroText.date(from) + "起）";
        Timestamp activated = rs.getTimestamp("activated_at");
        return new RetroVersion(CONFIG_TYPE, rs.getString("id"), summary, from, activated == null ? null : activated.toInstant(),
                rs.getString("project_id"), rs.getString("merchant_id"), "inactive".equals(rs.getString("status")), value);
    }

    /** 公司名下的条目（含停车抵免）不列，0 元版本不列（追-146、追-164）。 */
    private static final String VERSION_SQL = """
            SELECT c.id, c.item_code, c.item_name, c.price_cent, c.pack_quantity, c.effective_from, c.activated_at, c.status,
                   m.id AS merchant_id, m.merchant_name, m.project_id, p.name AS project_name
              FROM internal_price_catalog c
              JOIN merchants m ON m.id = c.merchant_id
              JOIN projects p ON p.id = m.project_id
             WHERE c.is_draft = FALSE AND c.status IN ('active', 'inactive') AND c.effective_from IS NOT NULL AND c.price_cent > 0
               AND (CAST(:id AS VARCHAR) IS NULL OR c.id = :id)
            """;

    private static final String LOCK_VERIFICATIONS = """
            SELECT v.id FROM ticket_verifications v
             WHERE v.id IN (SELECT v1.id FROM ticket_verifications v1
                              JOIN internal_price_catalog c ON c.id = v1.settlement_catalog_entry_id AND c.item_code = :code
                             WHERE v1.created_at >= :lo AND v1.created_at < :hi
                            UNION SELECT s.verification_id FROM amusement_domain_settlement_lines s
                              JOIN internal_price_catalog c ON c.id = s.price_catalog_entry_id AND c.item_code = :code
                             WHERE s.business_at >= :lo AND s.business_at < :hi
                            UNION SELECT f.verification_id FROM amusement_compensation_fulfillments f
                              JOIN internal_price_catalog c ON c.id = f.price_catalog_entry_id AND c.item_code = :code
                             WHERE f.fulfilled_at >= :lo AND f.fulfilled_at < :hi)
             ORDER BY v.id FOR UPDATE
            """;

    private static final String LOCK_VOUCHERS = """
            SELECT i.id FROM voucher_instances i JOIN voucher_definitions d ON d.id = i.definition_id
             WHERE d.catalog_item_code = :code AND i.settlement_issue_date BETWEEN :from AND :to
             ORDER BY i.id FOR UPDATE OF i
            """;

    /** 六类单据：列名统一为 id、no、order_no、at、day、amount、config、merchant、merchant_name、merchant_type、project_id、item_name、redeemed。 */
    private static final Map<String, String> DOCUMENT_SQL = new LinkedHashMap<>();

    static {
        DOCUMENT_SQL.put(DRINK, """
                SELECT v.id, v.verification_no AS no, o.order_no, v.created_at AS at, NULL::date AS day, v.settlement_price_cent AS amount,
                       v.settlement_catalog_entry_id AS config, a.counterparty_id AS merchant, m.merchant_name, m.merchant_type, m.project_id,
                       c.item_name, FALSE AS redeemed
                  FROM ticket_verifications v
                  JOIN internal_price_catalog c ON c.id = v.settlement_catalog_entry_id AND c.item_code = :code
                  JOIN ar_ap_items a ON a.direction = 'payable' AND a.source_type = 'pass_drink_settlement' AND a.source_id = v.id
                                    AND a.origin_item_id IS NULL
                  JOIN merchants m ON m.id = a.counterparty_id
                  JOIN issued_entitlements e ON e.id = v.entitlement_id
                  LEFT JOIN ticket_orders o ON o.id = e.order_id
                 WHERE v.status = 'success' AND v.reversed_at IS NULL AND v.settlement_price_cent > 0
                   AND v.created_at >= :lo AND v.created_at < :hi
                 ORDER BY v.id
                """);
        DOCUMENT_SQL.put(EXCLUSIVE, """
                SELECT v.id, v.verification_no AS no, o.order_no, COALESCE(st.business_at, st.created_at) AS at, NULL::date AS day,
                       st.verified_amount_cent AS amount, v.settlement_catalog_entry_id AS config, st.exclusive_merchant_id AS merchant,
                       m.merchant_name, m.merchant_type, m.project_id, c.item_name, FALSE AS redeemed
                  FROM ticket_verifications v
                  JOIN internal_price_catalog c ON c.id = v.settlement_catalog_entry_id AND c.item_code = :code
                  JOIN issued_entitlements e ON e.id = v.entitlement_id AND e.exclusive_merchant_id IS NOT NULL AND e.compensation_item_id IS NULL
                  JOIN settlement_transactions st ON st.transaction_no = 'ST-VS-' || v.id
                  JOIN merchants m ON m.id = st.exclusive_merchant_id
                  LEFT JOIN ticket_orders o ON o.id = e.order_id
                 WHERE v.status = 'success' AND v.reversed_at IS NULL AND v.settlement_price_cent > 0 AND st.verified_amount_cent > 0
                   AND NOT EXISTS (SELECT 1 FROM ticket_refund_lines l JOIN ticket_refunds r ON r.id = l.refund_id AND r.status = 'success'
                                    WHERE l.entitlement_id = e.id)
                   AND v.created_at >= :lo AND v.created_at < :hi
                 ORDER BY v.id
                """);
        DOCUMENT_SQL.put(AMUSEMENT, """
                SELECT s.id, v.verification_no AS no, NULL AS order_no, s.business_at AS at, s.business_date AS day, s.amount_cent AS amount,
                       s.price_catalog_entry_id AS config, s.provider_merchant_id AS merchant, m.merchant_name, m.merchant_type, s.project_id,
                       c.item_name, FALSE AS redeemed
                  FROM amusement_domain_settlement_lines s
                  JOIN ticket_verifications v ON v.id = s.verification_id
                  JOIN internal_price_catalog c ON c.id = s.price_catalog_entry_id AND c.item_code = :code
                  JOIN merchants m ON m.id = s.provider_merchant_id
                 WHERE s.kind = 'settled' AND s.amount_cent > 0 AND v.status = 'success' AND v.reversed_at IS NULL
                   AND s.business_at >= :lo AND s.business_at < :hi
                 ORDER BY s.id
                """);
        DOCUMENT_SQL.put(COMPENSATION, """
                SELECT f.id, v.verification_no AS no, NULL AS order_no, f.fulfilled_at AS at, NULL::date AS day, f.settlement_price_cent AS amount,
                       f.price_catalog_entry_id AS config, f.provider_merchant_id AS merchant, m.merchant_name, m.merchant_type, m.project_id,
                       c.item_name, FALSE AS redeemed
                  FROM amusement_compensation_fulfillments f
                  JOIN ticket_verifications v ON v.id = f.verification_id
                  JOIN internal_price_catalog c ON c.id = f.price_catalog_entry_id AND c.item_code = :code
                  JOIN merchants m ON m.id = f.provider_merchant_id
                 WHERE f.payable_item_id IS NOT NULL AND f.reversed_at IS NULL AND v.reversed_at IS NULL
                   AND f.fulfilled_at >= :lo AND f.fulfilled_at < :hi
                 ORDER BY f.id
                """);
        DOCUMENT_SQL.put(POINTS_VOUCHER, """
                SELECT i.id, i.code AS no, NULL AS order_no, i.issued_at AS at, i.settlement_issue_date AS day, i.settlement_price_cent AS amount,
                       i.settlement_catalog_entry_id AS config, d.merchant_id AS merchant, m.merchant_name, m.merchant_type, m.project_id,
                       c.item_name, (r.id IS NOT NULL) AS redeemed
                  FROM voucher_instances i
                  JOIN voucher_definitions d ON d.id = i.definition_id AND d.catalog_item_code = :code
                  JOIN merchants m ON m.id = d.merchant_id
                  LEFT JOIN internal_price_catalog c ON c.id = i.settlement_catalog_entry_id
                  LEFT JOIN voucher_redemption_records r ON r.voucher_instance_id = i.id
                 WHERE i.settlement_issue_date BETWEEN :from AND :to AND i.settlement_price_cent IS NOT NULL
                   AND (r.ar_ap_item_id IS NOT NULL OR (r.id IS NULL AND i.status = 'issued' AND (i.expires_at IS NULL OR i.expires_at > now())))
                 ORDER BY i.id
                """);
        DOCUMENT_SQL.put(GIFT_VOUCHER, """
                SELECT r.id, i.code AS no, NULL AS order_no, r.redeemed_at AS at, r.business_date AS day, r.settlement_amount_cent AS amount,
                       NULL AS config, d.merchant_id AS merchant, m.merchant_name, m.merchant_type, m.project_id, d.name AS item_name,
                       TRUE AS redeemed
                  FROM voucher_redemption_records r
                  JOIN voucher_instances i ON i.id = r.voucher_instance_id AND i.source_type = 'marketing_grant'
                  JOIN voucher_definitions d ON d.id = r.definition_id AND d.catalog_item_code = :code
                  JOIN merchants m ON m.id = d.merchant_id
                 WHERE r.settlement_mode = 'internal_price' AND r.ar_ap_item_id IS NOT NULL
                   AND r.redeemed_at >= :lo AND r.redeemed_at < :hi
                 ORDER BY r.id
                """);
    }
}
