package com.complex.platform.settlement;

// 文件版本：V0.02

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.money.MoneyRounding;
import com.complex.platform.finance.FinanceService;
import com.complex.platform.finance.PaymentConfirmationService;
import com.complex.platform.ticketing.TicketCustomerPaidAt;
import java.math.BigInteger;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DH 段第 395 条 E1C-R2、E1C-R3：第三方平台佣金（channel_fee_configs.fee_layer＝sales）的追溯重算器。
 *
 * <p>一张已付清的第三方平台订单一行（追-73 付清的才列、取消的不列；官方渠道没有固化行不列，BSM:749）；时刻取客人付款时间、没存的取佣金固化那一刻
 * （追-70、追-71），营业日按综合体（追-72），起止日、启用时刻与勾选综合体由范围判（追-34、追-35）；更细的版本管着的不动（追-37、追-38、追-99）；
 * 只算没退的（追-15、追-16、追-90）；自收的标出（追-84）。执行时按池快照、执行时已落账的事实、还没落账的非池部分（逐票 ticket 行）三种目标写差额，
 * 按登记比例缩放（2026-12-02 E1-Q1、E1-Q3、RF-Q3、E1C-Q4），原单、快照、事实一列不改（裁决 82）；归到各家由 {@link TicketRetroEngine} 按执行当月分账单列。
 */
@Component
public class SalesChannelFeeRetroRecalculator implements SettlementConfigRetroRecalculator {

    static final String CONFIG_TYPE = "channel_fee";
    static final String DOCUMENT_TYPE = "ticket_order";
    static final String COMPONENT = "sales_fee";
    static final String FEE_LABEL = "第三方平台佣金";

    private final NamedParameterJdbcTemplate jdbc;
    private final JdbcTemplate plain;
    private final BusinessDayResolver businessDays;
    private final FinanceService financeService;
    private final JdbcSettlementConfigRetroRepository repository;
    private final JdbcPassPoolRepository passPools;
    private final TicketRetroDeltas deltas;
    private final TicketRetroEngine engine;
    private final TicketDistributionSettlementService settlement;

    public SalesChannelFeeRetroRecalculator(NamedParameterJdbcTemplate jdbc, JdbcTemplate plain, BusinessDayResolver businessDays,
                                            FinanceService financeService, JdbcSettlementConfigRetroRepository repository,
                                            JdbcPassPoolRepository passPools, TicketRetroDeltas deltas, TicketRetroEngine engine,
                                            TicketDistributionSettlementService settlement) {
        this.jdbc = jdbc;
        this.plain = plain;
        this.businessDays = businessDays;
        this.financeService = financeService;
        this.repository = repository;
        this.passPools = passPools;
        this.deltas = deltas;
        this.engine = engine;
        this.settlement = settlement;
    }

    @Override
    public String configType() {
        return CONFIG_TYPE;
    }

    /** 渠道费两层同一配置类型，按配置行的 fee_layer 认领（不看 status，等批期间被换掉也认得，追-1）。 */
    @Override
    public boolean owns(String configId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM channel_fee_configs WHERE id = :id AND fee_layer = 'sales')",
                new MapSqlParameterSource("id", configId), Boolean.class));
    }

    @Override
    public String feeLabel() {
        return FEE_LABEL;
    }

    /** 合同晚签、录错、漏配都等财务登记对方结清（追-94、追-102；2026-12-02 E1C-Q1 录错、漏配可登 0 元「对方已按此费率结过」）。 */
    @Override
    public boolean needsCounterpartySettlement() {
        return true;
    }

    @Override
    public String poolComponent() {
        return COMPONENT;
    }

    @Override
    public List<RetroVersion> versions() {
        return jdbc.query(VERSION_SQL + " ORDER BY c.effective_from DESC, c.id",
                new MapSqlParameterSource().addValue("id", null, java.sql.Types.VARCHAR), (rs, i) -> cfg(rs)).stream()
                .map(SalesChannelFeeRetroRecalculator::retroVersion).toList();
    }

    @Override
    public RetroVersion version(String configId) {
        Cfg v = find(configId);
        return v == null ? null : retroVersion(v);
    }

    // ================= 列单（E1C-R2 二） =================

    @Override
    public List<RetroDocument> documents(RetroScope scope) {
        Cfg v = find(scope.version().configId());
        if (v == null || scope.projectIds().isEmpty()) {
            return List.of();
        }
        Map<String, String> governing = repository.governingConfigs(DOCUMENT_TYPE);
        Map<String, Cfg> configs = allConfigs();
        List<Map<String, Object>> rows = new ArrayList<>();
        jdbc.query(DOCUMENT_SQL, new MapSqlParameterSource().addValue("channel", v.channel(), java.sql.Types.VARCHAR)
                .addValue("projects", scope.projectIds())
                .addValue("lo", Timestamp.from(scope.from().minusDays(1).atStartOfDay(LocalZone.ID).toInstant()))
                .addValue("hi", Timestamp.from(scope.to().plusDays(2).atStartOfDay(LocalZone.ID).toInstant())), rs -> {
            String projectId = rs.getString("project_id");
            Instant paid = rs.getTimestamp("paid").toInstant();
            LocalDate day = businessDays.businessDate(projectId, null, paid);
            if (!scope.covers(day, paid) || !scope.coversProject(projectId)) {
                return;
            }
            String gov = governing.getOrDefault(rs.getString("id"), rs.getString("locked_id"));
            Cfg g = configs.get(gov);
            if (g != null && g.specificity() > v.specificity()) {
                return; // 更细的版本管着的不动（追-37、追-38、追-99）
            }
            Map<String, Object> row = new LinkedHashMap<>();
            for (String k : List.of("id", "order_no", "project_id", "project_name", "sales_channel", "bar_id", "bar_name", "ticket_name", "locked_id")) {
                row.put(k, rs.getString(k));
            }
            row.put("gov", gov);
            row.put("day", day);
            row.put("own", rs.getBoolean("own"));
            row.put("expired_own", rs.getBoolean("expired_own"));
            rows.add(row);
        });
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<String, long[]> amounts = new HashMap<>(); // 单 → [base, 有未退部分的票数]
        Map<String, Long> effective = new HashMap<>(); // 单 → 别的申请已生效的佣金差额
        List<String> ids = rows.stream().map(r -> (String) r.get("id")).toList();
        for (int i = 0; i < ids.size(); i += 1000) {
            List<String> batch = ids.subList(i, Math.min(ids.size(), i + 1000));
            jdbc.query(TICKET_AMOUNT_SQL, new MapSqlParameterSource("ids", batch), rs -> {
                long[] a = amounts.computeIfAbsent(rs.getString(1), k -> new long[2]);
                long live = rs.getLong(4);
                a[0] += live;
                a[1] += live > 0L ? 1 : 0;
            });
            batch.forEach(o -> effective.put(o, effectiveDeltas(o, scope.applicationId())));
        }
        List<RetroDocument> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            String orderId = (String) row.get("id");
            long[] a = amounts.getOrDefault(orderId, new long[2]);
            if (a[0] == 0L) {
                continue; // 整单退光（追-90）
            }
            Cfg locked = configs.get((String) row.get("locked_id"));
            long originalFee = fee(locked, a[0], a[1]) + effective.getOrDefault(orderId, 0L);
            long retroFee = fee(v, a[0], a[1]);
            String gov = (String) row.get("gov");
            Cfg g = configs.get(gov);
            String bar = (String) row.get("bar_id");
            String label = "订单 " + row.get("order_no") + " · " + channelName((String) row.get("sales_channel")) + " · "
                    + (bar != null ? row.get("bar_name") : row.get("project_name")) + " · " + row.get("ticket_name");
            String originalLabel = g == null || g.factory() ? "原来没配费率（出厂默认 0%）"
                    : g.value() + "（" + versionText(g.versionNo()) + "）" + (gov.equals(row.get("locked_id")) ? "" : "，已追溯过");
            boolean own = (Boolean) row.get("own");
            String projectId = (String) row.get("project_id");
            out.add(new RetroDocument(DOCUMENT_TYPE, orderId, label, (LocalDate) row.get("day"), projectId, bar, null, "project", projectId,
                    (String) row.get("locked_id"), originalLabel, a[0] - originalFee, a[0] - retroFee, originalFee, retroFee,
                    own || (Boolean) row.get("expired_own"), own, List.of()));
        }
        return out;
    }

    /** 每个出现过的营业日、该综合体及其下全部单位（追-74、追-75；没单的日子不查，追-19）。 */
    @Override
    public List<String> nonFinalDays(RetroScope scope, List<RetroDocument> docs) {
        // ponytail: 逐日逐单位各查一次，一段 34 天、一个综合体 31 个单位约一千条；量大了改成一次取区间再按日筛。
        Map<String, Set<LocalDate>> days = new TreeMap<>();
        docs.forEach(d -> days.computeIfAbsent(d.projectId(), k -> new TreeSet<>()).add(d.businessDate()));
        Set<String> out = new LinkedHashSet<>();
        days.forEach((project, set) -> set.forEach(d ->
                out.addAll(financeService.nonFinalDaysAllUnits(project, d, d, RetroGates.FINAL_CATEGORIES))));
        return new ArrayList<>(out);
    }

    /** 前面月份的单没出（追-50）；池闸由框架统一接。 */
    @Override
    public List<String> executeBlockers(RetroScope scope, List<RetroDocument> docs, YearMonth executionMonth) {
        return engine.unsettledMonths(changed(docs), executionMonth);
    }

    /** 本次各池快照将增加的佣金（按全额试算，佣金降低、池变大的不传；追-79、追-80）。 */
    @Override
    public Map<String, Long> poolIncreases(RetroScope scope, List<RetroDocument> docs) {
        Cfg v = find(scope.version().configId());
        Map<String, Long> out = new LinkedHashMap<>();
        for (String orderId : changed(docs)) {
            for (Target t : targets(load(orderId, scope.applicationId()), v)) {
                if ("pool_snapshot".equals(t.type) && t.full > 0L) {
                    out.merge(t.id, t.full, Long::sum);
                }
            }
        }
        return out;
    }

    // ================= 执行（E1C-R3） =================

    /** 一单：锁本单固化行，按本版本拆成三种目标、各算全额差，按本单本轮目标缩放后只写增量。 */
    @Override
    public String apply(RetroExecution exec, RetroDocument doc) {
        // ponytail: 每单 5～8 条语句，一次追溯上万单会锁全局执行锁几十秒；量大了改成按申请集合式 INSERT…SELECT。
        String orderId = doc.documentId();
        MapSqlParameterSource keys = new MapSqlParameterSource().addValue("o", orderId).addValue("app", exec.applicationId());
        jdbc.queryForList("SELECT order_id FROM ticket_order_channel_fees WHERE order_id = :o FOR UPDATE", keys, String.class);
        String ref = "month:" + exec.executionMonth();
        if (exec.round() > 1 && Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM ticket_retro_deltas d WHERE d.component = 'sales_fee' AND d.order_id = :o
                                  AND d.application_id <> :app
                                  AND d.executed_at > (SELECT MIN(x.executed_at) FROM ticket_retro_deltas x WHERE x.application_id = :app))
                """, keys, Boolean.class))) {
            return ref; // 后执行的为准（追-2）
        }
        Order order = load(orderId, exec.applicationId());
        List<Target> targets = targets(order, find(exec.scope().version().configId()));
        if (targets.isEmpty()) {
            return ref;
        }
        long full = -doc.impactCent();
        long fsum = targets.stream().mapToLong(t -> t.full).sum();
        if (fsum != full) { // 取整尾差：进 ticket 行，没有进最大的池快照，再没有进最大的事实
            Target sink = targets.stream().filter(t -> "ticket".equals(t.type)).max(Comparator.comparingLong(t -> Math.abs(t.full)))
                    .orElse(targets.stream().filter(t -> "pool_snapshot".equals(t.type)).max(Comparator.comparingLong(t -> Math.abs(t.full)))
                            .orElse(targets.stream().max(Comparator.comparingLong(t -> Math.abs(t.full))).orElseThrow()));
            sink.full += full - fsum;
            fsum = full;
        }
        long goal = -exec.targets().getOrDefault(orderId, doc.impactCent());
        scale(targets, goal, fsum);
        boolean later = false;
        Map<String, Long> snapshotAfter = new HashMap<>();
        for (Target t : targets) {
            long write = t.goal - t.own;
            deltas.insert(exec, COMPONENT, t.type, t.id, orderId, doc, write, "ticket".equals(t.type) ? t.base : null);
            later |= "ticket".equals(t.type) && t.base > 0L;
            if ("pool_snapshot".equals(t.type)) {
                snapshotAfter.put(t.id, t.current + t.goal);
            }
        }
        pooledExpiry(exec, doc, order, snapshotAfter);
        return later ? ref + "+later" : ref;
    }

    /**
     * 到期进池行（追-85、追-86）：按到期那一刻记下的已开启次数与拆分权重，用本轮之后的快照佣金逐份重算，与现扣（含各申请已写）之差写到期事实。
     * 它们是池快照里未开启那几份的已落账部分，不另进本单目标（否则与快照差额重复计）；记账表之前到期的没有拆法，不改（UD-07）。
     */
    private void pooledExpiry(RetroExecution exec, RetroDocument doc, Order o, Map<String, Long> snapshotAfter) {
        Map<String, List<Fact>> groups = new LinkedHashMap<>();
        o.facts().stream().filter(f -> f.expired() && f.pooled() && f.shared() && snapshotAfter.containsKey(f.ticket()))
                .forEach(f -> groups.computeIfAbsent(f.ticket() + "|" + f.slot(), k -> new ArrayList<>()).add(f));
        groups.values().forEach(group -> {
            group.sort(Comparator.comparingInt(Fact::seq));
            Fact first = group.getFirst();
            JdbcPassPoolRepository.Snapshot s = o.snapshots().get(first.ticket());
            long total = SettlementExpiryJob.unopenedShare(snapshotAfter.get(first.ticket()), s.slots(), s.visits(), first.slot(), first.opened());
            long[] split = SettlementExpiryJob.split(total, group.stream().mapToLong(Fact::weight).toArray());
            for (int i = 0; i < group.size(); i++) {
                Fact f = group.get(i);
                deltas.insert(exec, COMPONENT, "settlement_fact", f.id(), o.id(), doc, split[i] - (f.fee() + o.written("settlement_fact", f.id())[0]));
            }
        });
    }

    /** 各家、自收、还没入场三块由月结引擎按执行当月分账单汇总（追-45）；单店票没落到事实上的份挂该酒吧。 */
    @Override
    public void afterApply(RetroExecution exec, List<RetroDocument> docs) {
        Map<String, String> barOf = new HashMap<>();
        docs.forEach(d -> {
            if (d.merchantId() != null) {
                barOf.put(d.documentId(), d.merchantId());
            }
        });
        Map<String, Long> pendingByBar = new TreeMap<>();
        if (!barOf.isEmpty()) {
            jdbc.query("""
                    SELECT order_id, SUM(delta_cent) FROM ticket_retro_deltas
                     WHERE application_id = :app AND round_no = :round AND component = 'sales_fee' AND target_type = 'ticket'
                     GROUP BY order_id
                    """, new MapSqlParameterSource().addValue("app", exec.applicationId()).addValue("round", exec.round()), rs -> {
                String bar = barOf.get(rs.getString(1));
                if (bar != null) {
                    pendingByBar.merge(bar, -rs.getLong(2), Long::sum);
                }
            });
        }
        engine.collect(exec, settlement::figures, engine.touchedMonths(exec.applicationId(), exec.round(), exec.executedAt().plusNanos(1_000L)),
                pendingByBar);
    }

    /**
     * 后来冲回的（追-17）：A＝执行时已核销、之后撤销或退票冲正的核销额；B＝执行后退款成功、执行前没核销也没到期的权益额；
     * 按执行时整单（净额＋佣金）折本申请对本单已写的差额（已按登记比例缩放）。执行之后才核销再撤销的不标。
     */
    @Override
    public Map<String, RetroReversed> reversed(String applicationId) {
        Map<String, RetroReversed> out = new LinkedHashMap<>();
        jdbc.query("""
                WITH mine AS (
                    SELECT d.order_id, -SUM(d.delta_cent) AS impact, MIN(d.executed_at) AS e FROM ticket_retro_deltas d
                     WHERE d.application_id = :app AND d.component = 'sales_fee' AND %s GROUP BY d.order_id),
                     a AS (
                    SELECT m.order_id, COALESCE(SUM(COALESCE(st.domain_share_cent, st.verified_amount_cent)), 0) AS a,
                           ARRAY_AGG(st.entitlement_id) AS ents
                      FROM mine m JOIN settlement_transactions st ON st.order_id = m.order_id AND st.transaction_type = 'verification_settled'
                       AND COALESCE(st.business_at, st.created_at) < m.e
                       AND EXISTS (SELECT 1 FROM settlement_transactions rv WHERE rv.transaction_type = 'verification_reversed'
                                     AND rv.verification_id = st.verification_id AND rv.created_at >= m.e)
                     GROUP BY m.order_id)
                SELECT m.order_id, m.impact,
                       (SELECT i.original_amount_cent + COALESCE(i.original_fee_cent, 0) FROM settlement_config_retro_items i
                         WHERE i.application_id = :app AND i.phase = 'executed' AND i.document_type = 'ticket_order'
                           AND i.document_id = m.order_id) AS base0,
                       COALESCE(a.a, 0) AS a,
                       COALESCE((SELECT SUM(e.allocated_revenue_cent) FROM issued_entitlements e
                                  WHERE e.order_id = m.order_id AND e.compensation_item_id IS NULL
                                    AND NOT (e.id = ANY (COALESCE(a.ents, ARRAY[]::varchar[])))
                                    AND EXISTS (SELECT 1 FROM ticket_refund_lines l JOIN ticket_refunds r ON r.id = l.refund_id AND r.status = 'success'
                                                 WHERE l.entitlement_id = e.id AND COALESCE(r.succeeded_at, r.updated_at) >= m.e)
                                    AND NOT EXISTS (SELECT 1 FROM settlement_transactions x WHERE x.entitlement_id = e.id
                                                      AND x.transaction_type IN ('verification_settled', 'unverified_expired')
                                                      AND x.created_at < m.e)), 0) AS b
                  FROM mine m LEFT JOIN a ON a.order_id = m.order_id
                """.formatted(NOT_DERIVED), new MapSqlParameterSource("app", applicationId), rs -> {
            long base0 = rs.getLong("base0");
            long impact = rs.getLong("impact");
            long a = rs.getLong("a");
            long b = rs.getLong("b");
            if (base0 > 0L && (a > 0L || b > 0L)) {
                out.put(rs.getString("order_id"), new RetroReversed(MoneyRounding.prorate(impact, a, base0),
                        MoneyRounding.prorate(impact, b, base0), null));
            }
        });
        return out;
    }

    @Override
    public String settledNote(String applicationId, LocalDate executedOn) {
        return "（差额列入 " + RetroText.month(YearMonth.from(executedOn)) + "分账单，按付账日收付）";
    }

    // ================= 目标（E1C-R3 〇、一、二） =================

    /** 一个差额目标：全额差 full、本轮累计目标 goal、本申请此前已写（含 settlement_fact 已从本申请 ticket 行摊到的）own；ticket 行另带本轮 base。 */
    private static final class Target {
        final String type;
        final String id;
        long full;
        long goal;
        long own;
        long base;
        long current;

        Target(String type, String id, long full, long own, long base) {
            this.type = type;
            this.id = id;
            this.full = full;
            this.own = own;
            this.base = base;
        }
    }

    private record Ent(String id, String ticket, boolean pooled, long alloc, boolean refunded) {
    }

    /** pooled：进池酒吧行（佣金在池快照上）；shared：到期进池行在 ticket_pooled_expiry_shares 有拆法（记账表之前到期的没有，不改，UD-07）。 */
    private record Fact(String id, String entitlementId, String ticket, boolean expired, boolean pooled, boolean shared, long amount,
                        Instant createdAt, long fee, long residual, Integer slot, Integer opened, Integer seq, long weight) {
    }

    private record TicketRow(String applicationId, String ticket, long delta, long base, Instant executedAt) {
    }

    /** 一单执行时的现状：固化配置、权益、活着的事实、池快照、已写差额。 */
    private record Order(String id, Cfg locked, List<Ent> ents, List<Fact> facts, Map<String, JdbcPassPoolRepository.Snapshot> snapshots,
                         Map<String, long[]> deltaByTarget, List<TicketRow> ticketRows, String applicationId) {

        /** 某目标已生效差额 [全部, 本申请]。 */
        long[] written(String type, String id) {
            return deltaByTarget.getOrDefault(type + "|" + id, new long[2]);
        }

        Set<String> tickets() {
            Set<String> out = new TreeSet<>();
            ents.forEach(e -> out.add(e.ticket()));
            return out;
        }

        long ticketAlloc(String ticket) {
            return ents.stream().filter(e -> e.ticket().equals(ticket)).mapToLong(Ent::alloc).sum();
        }

        boolean liveVerification(String ticket) {
            return facts.stream().anyMatch(f -> !f.expired() && f.ticket().equals(ticket));
        }
    }

    private Order load(String orderId, String applicationId) {
        MapSqlParameterSource p = new MapSqlParameterSource().addValue("o", orderId).addValue("app", applicationId);
        String lockedId = jdbc.queryForObject("SELECT sales_fee_config_id FROM ticket_order_channel_fees WHERE order_id = :o", p, String.class);
        Cfg locked = allConfigs().get(lockedId);
        List<Ent> ents = jdbc.query("""
                SELECT e.id, COALESCE(e.parent_ticket_id, e.id) AS ticket,
                       (COALESCE(m.merchant_type, 'bar') = 'bar' AND e.exclusive_merchant_id IS NULL
                        AND EXISTS (SELECT 1 FROM pass_pool_snapshots s WHERE s.ticket_instance_id = e.parent_ticket_id)) AS pooled,
                       COALESCE(e.allocated_revenue_cent, 0) AS alloc,
                       EXISTS (SELECT 1 FROM ticket_refund_lines l JOIN ticket_refunds r ON r.id = l.refund_id AND r.status = 'success'
                                WHERE l.entitlement_id = e.id) AS refunded
                  FROM issued_entitlements e LEFT JOIN merchants m ON m.id = e.merchant_id
                 WHERE e.order_id = :o AND e.compensation_item_id IS NULL
                 ORDER BY 2, 1
                """, p, (rs, i) -> new Ent(rs.getString(1), rs.getString(2), rs.getBoolean(3), rs.getLong(4), rs.getBoolean(5)));
        List<Fact> facts = jdbc.query("""
                SELECT st.id, st.entitlement_id, COALESCE(st.parent_ticket_id, e.parent_ticket_id, st.entitlement_id) AS ticket,
                       st.transaction_type = 'unverified_expired' AS expired,
                       (COALESCE(m.merchant_type, 'bar') = 'bar'
                        AND (st.transaction_type = 'verification_settled' OR e.exclusive_merchant_id IS NULL)
                        AND EXISTS (SELECT 1 FROM pass_pool_snapshots ps
                                     WHERE ps.ticket_instance_id = COALESCE(st.parent_ticket_id, e.parent_ticket_id))) AS pooled,
                       s.fact_id IS NOT NULL AS shared,
                       CASE WHEN st.transaction_type = 'unverified_expired' THEN st.unverified_amount_cent
                            ELSE COALESCE(st.domain_share_cent, st.verified_amount_cent) END AS amount,
                       st.created_at, COALESCE(st.channel_fee_cent, 0), COALESCE(st.channel_fee_residual_cent, 0),
                       s.slot_index, s.opened, s.seq, COALESCE(s.weight_cent, 0)
                  FROM settlement_transactions st
                  LEFT JOIN issued_entitlements e ON e.id = st.entitlement_id
                  LEFT JOIN merchants m ON m.id = st.merchant_id
                  LEFT JOIN ticket_pooled_expiry_shares s ON s.fact_id = st.id
                 WHERE st.order_id = :o
                   AND (st.transaction_type = 'unverified_expired'
                        OR (st.transaction_type = 'verification_settled' AND st.verification_id IS NOT NULL
                            AND (st.exclusive_merchant_id IS NULL OR st.domain_share_cent IS NOT NULL
                                 OR EXISTS (SELECT 1 FROM ticket_orders so WHERE so.id = st.order_id AND so.bar_id = st.exclusive_merchant_id))
                            AND NOT EXISTS (SELECT 1 FROM settlement_transactions r WHERE r.transaction_type = 'verification_reversed'
                                              AND r.verification_id = st.verification_id)))
                 ORDER BY COALESCE(st.business_at, st.created_at), st.id
                """, p, (rs, i) -> new Fact(rs.getString(1), rs.getString(2), rs.getString(3), rs.getBoolean(4), rs.getBoolean(5),
                rs.getBoolean(6), rs.getLong(7), rs.getTimestamp(8).toInstant(), rs.getLong(9), rs.getLong(10), (Integer) rs.getObject(11),
                (Integer) rs.getObject(12), (Integer) rs.getObject(13), rs.getLong(14)));
        List<String> active = jdbc.queryForList(
                "SELECT ticket_instance_id FROM pass_pool_snapshots WHERE order_id = :o AND status = 'active'", p, String.class);
        Map<String, long[]> byTarget = new HashMap<>();
        List<TicketRow> rows = new ArrayList<>();
        jdbc.query("""
                SELECT target_type, target_id, delta_cent, base_cent, executed_at, application_id FROM ticket_retro_deltas
                 WHERE component = 'sales_fee' AND order_id = :o ORDER BY executed_at, application_id, round_no
                """, p, rs -> {
            long[] w = byTarget.computeIfAbsent(rs.getString(1) + "|" + rs.getString(2), k -> new long[2]);
            w[0] += rs.getLong(3);
            boolean mine = rs.getString(6).equals(applicationId); // 激励试算时申请编号为空：全算别的申请
            w[1] += mine ? rs.getLong(3) : 0L;
            if ("ticket".equals(rs.getString(1))) {
                rows.add(new TicketRow(rs.getString(6), rs.getString(2), rs.getLong(3), rs.getLong(4), rs.getTimestamp(5).toInstant()));
            }
        });
        return new Order(orderId, locked, ents, facts, passPools.findSnapshots(active), byTarget, rows, applicationId);
    }

    /**
     * 按版本 v 把这单拆成池快照、执行时已落账的事实、还没落账的非池部分三种目标，各给全额差（新额 − 不含本申请的现行额）与本申请已写。
     * 固定额锚点扣回的快照佣金按出票时原额（同月结），所以非池剩余之差＝（新固定额 − 新快照额）−（原固定额 − 原快照额）。
     */
    private List<Target> targets(Order o, Cfg v) {
        List<Target> out = new ArrayList<>();
        Cfg l = o.locked();
        Map<String, Long> sNew = new HashMap<>();
        Map<String, Long> sRaw = new HashMap<>();
        o.snapshots().forEach((ticket, s) -> {
            long n = PassPoolSnapshotService.salesChannelFeeOf(v.fee(), s.barGrossCent(), o.ticketAlloc(ticket));
            sNew.put(ticket, n);
            sRaw.put(ticket, s.salesChannelFeeCent());
            long[] w = o.written("pool_snapshot", ticket);
            long current = s.asOf(Instant.MAX).salesChannelFeeCent() - w[1];
            Target t = new Target("pool_snapshot", ticket, n - current, w[1], 0L);
            t.current = current;
            out.add(t);
        });
        // b① 活着的核销：比例按金额；固定额的非池剩余只落在锚点（该票最早一笔活着的核销）。
        Map<String, String> anchor = new HashMap<>();
        o.facts().stream().filter(f -> !f.expired()).forEach(f -> anchor.putIfAbsent(f.ticket(), f.id()));
        Map<String, long[]> absorbed = absorbed(o);
        for (Fact f : o.facts()) {
            if (f.expired()) {
                continue;
            }
            boolean isAnchor = f.id().equals(anchor.get(f.ticket()));
            long nw = verificationFee(v, f, isAnchor, sNew.getOrDefault(f.ticket(), 0L));
            long cur = verificationFee(l, f, isAnchor, sRaw.getOrDefault(f.ticket(), 0L));
            if (f.pooled() && !isAnchor) {
                continue;
            }
            addFact(out, o, f, nw, cur, absorbed);
        }
        // b② 到期非池事实：比例按未核销额、固定额只给最早那一批（到期进池行随池快照派生，见 pooledExpiry）。
        Map<String, List<Fact>> fixedBatches = new LinkedHashMap<>();
        for (Fact f : o.facts()) {
            if (!f.expired() || f.pooled()) {
                continue;
            }
            if (v.fixed() != null) {
                fixedBatches.computeIfAbsent(f.ticket(), k -> new ArrayList<>()).add(f);
            } else {
                addFact(out, o, f, MoneyRounding.bpsOf(f.amount(), v.bps()), f.fee(), absorbed);
            }
        }
        fixedBatches.forEach((ticket, group) -> {
            Instant first = group.stream().map(Fact::createdAt).min(Comparator.naturalOrder()).orElseThrow();
            List<Fact> batch = group.stream().filter(f -> f.createdAt().equals(first))
                    .sorted(Comparator.comparing(Fact::entitlementId).thenComparing(f -> f.id().startsWith("st_us_"))).toList();
            long total = o.liveVerification(ticket) ? 0L : v.fixed() - sNew.getOrDefault(ticket, 0L);
            long[] split = SettlementExpiryJob.split(total, batch.stream().mapToLong(Fact::amount).toArray());
            for (int i = 0; i < batch.size(); i++) {
                addFact(out, o, batch.get(i), split[i] - batch.get(i).residual(), batch.get(i).fee(), absorbed);
            }
            group.stream().filter(f -> !f.createdAt().equals(first)).forEach(f -> addFact(out, o, f, 0L, f.fee(), absorbed));
        });
        // c 还没落账的非池部分：每张票一行。
        Map<String, Long> posted = new HashMap<>();
        o.facts().forEach(f -> posted.merge(f.entitlementId(), f.amount(), Long::sum));
        for (String ticket : o.tickets()) {
            long base = 0L;
            for (Ent e : o.ents()) {
                if (e.ticket().equals(ticket) && !e.pooled() && !e.refunded()) {
                    base += Math.max(0L, e.alloc() - posted.getOrDefault(e.id(), 0L));
                }
            }
            if (base <= 0L) {
                continue;
            }
            boolean anchorPosted = anchor.containsKey(ticket)
                    || o.facts().stream().anyMatch(f -> f.expired() && !f.pooled() && f.ticket().equals(ticket));
            long nw = remainderFee(v, base, anchorPosted, sNew.getOrDefault(ticket, 0L));
            long cur = remainderFee(l, base, anchorPosted, sRaw.getOrDefault(ticket, 0L));
            long all = 0L;
            long own = 0L;
            for (TicketRow r : o.ticketRows()) {
                if (r.ticket().equals(ticket)) {
                    long left = MoneyRounding.prorate(r.delta(), base, r.base());
                    all += left;
                    own += r.applicationId().equals(o.applicationId()) ? left : 0L;
                }
            }
            out.add(new Target("ticket", ticket, nw - (cur + all - own), own, base));
        }
        return out;
    }

    /**
     * settlement_fact 目标：现行＝原扣＋已生效差额＋已从 ticket 行摊到的（到期事实落账时已并进 channel_fee_cent，不再加）；
     * 全额差与本申请已写都不含本申请。
     */
    private static void addFact(List<Target> out, Order o, Fact f, long nw, long original, Map<String, long[]> absorbed) {
        long[] w = o.written("settlement_fact", f.id());
        long[] a = absorbed.getOrDefault(f.id(), new long[2]);
        long own = w[1] + a[1];
        long current = original + w[0] + (f.expired() ? 0L : a[0]);
        out.add(new Target("settlement_fact", f.id(), nw - (current - own), own, 0L));
    }

    /** 执行之后才落账的非池事实已从 ticket 行摊到的差额 [全部, 本申请]（与月结 TICKET_DELTA 同式）。 */
    private static Map<String, long[]> absorbed(Order o) {
        Map<String, long[]> out = new HashMap<>();
        for (Fact f : o.facts()) {
            if (f.pooled()) {
                continue;
            }
            for (TicketRow r : o.ticketRows()) {
                if (r.ticket().equals(f.ticket()) && r.executedAt().isBefore(f.createdAt())) {
                    long share = MoneyRounding.prorate(r.delta(), f.amount(), r.base());
                    long[] a = out.computeIfAbsent(f.id(), k -> new long[2]);
                    a[0] += share;
                    a[1] += r.applicationId().equals(o.applicationId()) ? share : 0L;
                }
            }
        }
        return out;
    }

    /** 一笔活着的核销按配置 c 应扣的佣金：进池行比例为 0（在快照上）；固定额只锚点那笔扣「固定额 − 快照额」。 */
    private static long verificationFee(Cfg c, Fact f, boolean anchor, long snapshotFee) {
        if (c == null) {
            return 0L;
        }
        if (c.fixed() == null) {
            return f.pooled() ? 0L : MoneyRounding.bpsOf(f.amount(), c.bps());
        }
        return anchor ? c.fixed() - snapshotFee : 0L;
    }

    /** 还没落账的非池部分按配置 c 应扣的佣金：比例按 base；固定额在锚点还没落账时扣「固定额 − 快照额」。 */
    private static long remainderFee(Cfg c, long base, boolean anchorPosted, long snapshotFee) {
        if (c == null) {
            return 0L;
        }
        return c.fixed() == null ? MoneyRounding.bpsOf(base, c.bps()) : anchorPosted ? 0L : c.fixed() - snapshotFee;
    }

    /** 本单本轮累计目标 goal 按各目标全额差的占比分（最大余数法，余数相同按目标类型、编号先得），Σ 恰＝goal。 */
    private static void scale(List<Target> targets, long goal, long fsum) {
        if (goal == fsum || fsum == 0L) {
            targets.forEach(t -> t.goal = fsum == 0L ? 0L : t.full);
            return;
        }
        BigInteger g = BigInteger.valueOf(goal);
        BigInteger total = BigInteger.valueOf(fsum);
        long given = 0L;
        List<Object[]> rem = new ArrayList<>();
        for (Target t : targets) {
            BigInteger[] qr = g.multiply(BigInteger.valueOf(t.full)).divideAndRemainder(total);
            long q = qr[0].longValueExact();
            BigInteger r = qr[1];
            if (r.signum() != 0 && r.signum() != total.signum()) { // 向下取整，余数与分母同号
                q -= 1;
                r = r.add(total);
            }
            t.goal = q;
            given += q;
            rem.add(new Object[] {t, r.abs()});
        }
        rem.sort(Comparator.<Object[], BigInteger>comparing(x -> (BigInteger) x[1]).reversed()
                .thenComparing(x -> ((Target) x[0]).type).thenComparing(x -> ((Target) x[0]).id));
        long left = goal - given;
        for (int i = 0; i < left; i++) {
            ((Target) rem.get(i % rem.size())[0]).goal += 1;
        }
    }

    /**
     * 到期进池行的差额由池快照差额派生（pooledExpiry），与快照差额是同一笔钱：合计本单差额时不另计（与 targets 排除到期进池事实同口径，追-2）。
     */
    private static final String NOT_DERIVED = """
            NOT (d.target_type = 'settlement_fact' AND EXISTS (SELECT 1 FROM ticket_pooled_expiry_shares s WHERE s.fact_id = d.target_id))""";

    /** 别的申请已生效、还用着的佣金差额：活着的快照、活着的事实（随快照派生的到期进池行不另计）、没退的票的 ticket 行（已摊走的连同没摊走的整笔算，退掉的部分不算）。 */
    private long effectiveDeltas(String orderId, String applicationId) {
        Long sum = jdbc.queryForObject("""
                SELECT COALESCE(SUM(CASE
                         WHEN d.target_type = 'pool_snapshot' THEN
                              CASE WHEN EXISTS (SELECT 1 FROM pass_pool_snapshots s WHERE s.ticket_instance_id = d.target_id AND s.status = 'active')
                                   THEN d.delta_cent ELSE 0 END
                         WHEN d.target_type = 'settlement_fact' THEN
                              CASE WHEN EXISTS (SELECT 1 FROM settlement_transactions st WHERE st.id = d.target_id
                                                  AND (st.transaction_type = 'unverified_expired'
                                                       OR NOT EXISTS (SELECT 1 FROM settlement_transactions r
                                                                       WHERE r.transaction_type = 'verification_reversed'
                                                                         AND r.verification_id = st.verification_id)))
                                   THEN d.delta_cent ELSE 0 END
                         ELSE ROUND(d.delta_cent::numeric * GREATEST(0, LEAST(d.base_cent,
                                  COALESCE((SELECT SUM(e.allocated_revenue_cent) FROM issued_entitlements e LEFT JOIN merchants m ON m.id = e.merchant_id
                                             WHERE COALESCE(e.parent_ticket_id, e.id) = d.target_id AND e.compensation_item_id IS NULL
                                               AND NOT (COALESCE(m.merchant_type, 'bar') = 'bar' AND e.exclusive_merchant_id IS NULL
                                                        AND EXISTS (SELECT 1 FROM pass_pool_snapshots s WHERE s.ticket_instance_id = e.parent_ticket_id))
                                               AND NOT EXISTS (SELECT 1 FROM ticket_refund_lines l JOIN ticket_refunds r ON r.id = l.refund_id
                                                                AND r.status = 'success' WHERE l.entitlement_id = e.id)), 0)
                                  - COALESCE((SELECT SUM(CASE WHEN st.transaction_type = 'unverified_expired' THEN st.unverified_amount_cent
                                                              ELSE COALESCE(st.domain_share_cent, st.verified_amount_cent) END)
                                                FROM settlement_transactions st
                                               WHERE COALESCE(st.parent_ticket_id, st.entitlement_id) = d.target_id AND st.order_id = d.order_id
                                                 AND st.transaction_type IN ('verification_settled', 'unverified_expired')
                                                 AND st.created_at < d.executed_at
                                                 AND NOT EXISTS (SELECT 1 FROM settlement_transactions r
                                                                  WHERE r.transaction_type = 'verification_reversed'
                                                                    AND r.verification_id = st.verification_id)), 0))) / d.base_cent)
                         END), 0)
                  FROM ticket_retro_deltas d
                 WHERE d.component = 'sales_fee' AND d.order_id = :o AND d.application_id IS DISTINCT FROM :app AND %s
                """.formatted(NOT_DERIVED), new MapSqlParameterSource().addValue("o", orderId).addValue("app", applicationId, java.sql.Types.VARCHAR), Long.class);
        return sum == null ? 0L : sum;
    }

    // ================= 内部 =================

    private static List<String> changed(List<RetroDocument> docs) {
        return docs.stream().filter(d -> d.impactCent() != 0L).map(RetroDocument::documentId).sorted().toList();
    }

    /** 整单佣金：比例按基数；固定额按有未退部分的票数逐张整张算（两人票只退一人的照整张，2026-12-02 E1C-Q5）。 */
    private static long fee(Cfg c, long base, long liveTickets) {
        if (c == null) {
            return 0L;
        }
        return c.fixed() == null ? MoneyRounding.bpsOf(base, c.bps()) : c.fixed() * liveTickets;
    }

    private record Cfg(String id, String projectId, String projectName, String channel, int bps, Long fixed, Integer versionNo,
                       LocalDate effectiveFrom, Instant activatedAt, String status) {

        /** 具体度：综合体 2 分＋渠道 1 分（同 findChannelFee 排序，综合体优先）。 */
        int specificity() {
            return (projectId != null ? 2 : 0) + (channel != null ? 1 : 0);
        }

        /** 出厂行：全平台、不分渠道、0%、没有生效起始日期（cfc_default）。 */
        boolean factory() {
            return effectiveFrom == null && projectId == null && channel == null && fixed == null && bps == 0;
        }

        JdbcSettlementBillRepository.ChannelFeeConfig fee() {
            return new JdbcSettlementBillRepository.ChannelFeeConfig(id, bps, fixed);
        }

        /** 比例「8%」、固定「每张 3.00 元」。 */
        String value() {
            return fixed == null ? RetroText.bps(bps) : "每张 " + RetroText.money(fixed);
        }
    }

    private static Cfg cfg(java.sql.ResultSet rs) throws java.sql.SQLException {
        Timestamp activated = rs.getTimestamp("activated_at");
        return new Cfg(rs.getString("id"), rs.getString("project_id"), rs.getString("project_name"), rs.getString("channel"),
                rs.getInt("fee_bps"), (Long) rs.getObject("fixed_amount_cent"), (Integer) rs.getObject("version_no"),
                rs.getObject("effective_from", LocalDate.class), activated == null ? null : activated.toInstant(), rs.getString("status"));
    }

    private Cfg find(String configId) {
        List<Cfg> rows = jdbc.query(VERSION_SQL, new MapSqlParameterSource().addValue("id", configId, java.sql.Types.VARCHAR),
                (rs, i) -> cfg(rs));
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /** 佣金层全部配置行（含出厂、草案外各状态）：编号 → 行。 */
    private Map<String, Cfg> allConfigs() {
        Map<String, Cfg> out = new HashMap<>();
        jdbc.query("""
                SELECT c.id, c.project_id, p.name AS project_name, c.channel, c.fee_bps, c.fixed_amount_cent, c.version_no, c.effective_from,
                       c.activated_at, c.status
                  FROM channel_fee_configs c LEFT JOIN projects p ON p.id = c.project_id WHERE c.fee_layer = 'sales'
                """, rs -> {
            Cfg c = cfg(rs);
            out.put(c.id(), c);
        });
        return out;
    }

    private static String versionText(Integer versionNo) {
        return versionNo == null ? "版本号未记" : "第 " + versionNo + " 版";
    }

    /** 渠道中文名：空写「其他第三方平台」，channel 写「没写哪家的第三方」（追-66、追-12）；超池审批申请的改动内容同用（512-R2）。 */
    static String channelName(String code) {
        return code == null ? "其他第三方平台" : "channel".equals(code) ? "没写哪家的第三方" : PaymentConfirmationService.channelLabel(code);
    }

    /** 「第三方平台佣金 · 长沙综合体 · 美团 · 8%（第 2 版）」，没有综合体写「全平台默认」（追-66、已-15）。 */
    private static RetroVersion retroVersion(Cfg v) {
        String summary = FEE_LABEL + " · " + (v.projectId() == null ? "全平台默认" : v.projectName()) + " · " + channelName(v.channel()) + " · "
                + v.value() + "（" + versionText(v.versionNo()) + "）";
        return new RetroVersion(CONFIG_TYPE, v.id(), summary, v.effectiveFrom(), v.activatedAt(), v.projectId(), null,
                "inactive".equals(v.status()), v.value());
    }

    private static final String VERSION_SQL = """
            SELECT c.id, c.project_id, p.name AS project_name, c.channel, c.fee_bps, c.fixed_amount_cent, c.version_no, c.effective_from,
                   c.activated_at, c.status
              FROM channel_fee_configs c LEFT JOIN projects p ON p.id = c.project_id
             WHERE c.fee_layer = 'sales' AND c.is_draft = FALSE AND c.status IN ('active', 'inactive') AND c.effective_from IS NOT NULL
               AND (CAST(:id AS VARCHAR) IS NULL OR c.id = :id)
            """;

    private static final String PAID_AT = TicketCustomerPaidAt.SQL.formatted("o", "fx.sales_fixed_at");

    /** 已退＝打款成功的退款行涉及的权益（追-15）。 */
    private static final String REFUNDED = """
            EXISTS (SELECT 1 FROM ticket_refund_lines l JOIN ticket_refunds r ON r.id = l.refund_id AND r.status = 'success'
                     WHERE l.entitlement_id = e.id)""";

    private static final String TICKET_AMOUNT_SQL = """
            SELECT e.order_id, COALESCE(e.parent_ticket_id, e.id) AS ticket, SUM(e.allocated_revenue_cent) AS alloc,
                   SUM(CASE WHEN %1$s THEN 0 ELSE e.allocated_revenue_cent END) AS live
              FROM issued_entitlements e
             WHERE e.order_id IN (:ids) AND e.compensation_item_id IS NULL AND e.allocated_revenue_cent IS NOT NULL
             GROUP BY 1, 2
            """.formatted(REFUNDED);

    private static final String DOCUMENT_SQL = """
            SELECT o.id, o.order_no, o.project_id, pj.name AS project_name, o.sales_channel, o.bar_id, bm.merchant_name AS bar_name,
                   tt.ticket_name, %1$s AS paid, fx.sales_fee_config_id AS locked_id,
                   COALESCE((SELECT COUNT(DISTINCT COALESCE(m.merchant_type, 'bar')) = 1
                                    AND bool_and(COALESCE(m.merchant_type, 'bar') IN ('amusement', 'media'))
                               FROM issued_entitlements e LEFT JOIN merchants m ON m.id = e.merchant_id
                              WHERE e.order_id = o.id AND e.compensation_item_id IS NULL AND COALESCE(e.allocated_revenue_cent, 0) > 0), FALSE) AS own,
                   COALESCE((SELECT COUNT(*) > 0 AND bool_and(COALESCE(m.merchant_type, 'bar') = 'bar' AND e.used_times = 0
                                    AND EXISTS (SELECT 1 FROM settlement_transactions x WHERE x.entitlement_id = e.id
                                                  AND x.transaction_type = 'unverified_expired'))
                               FROM issued_entitlements e LEFT JOIN merchants m ON m.id = e.merchant_id
                              WHERE e.order_id = o.id AND e.compensation_item_id IS NULL AND COALESCE(e.allocated_revenue_cent, 0) > 0
                                AND NOT %2$s), FALSE) AS expired_own
              FROM ticket_order_channel_fees fx
              JOIN ticket_orders o ON o.id = fx.order_id AND o.pay_status = 'paid' AND o.status <> 'cancelled'
              JOIN ticket_types tt ON tt.id = o.ticket_type_id
              LEFT JOIN projects pj ON pj.id = o.project_id
              LEFT JOIN merchants bm ON bm.id = o.bar_id
             WHERE fx.sales_fee_config_id IS NOT NULL AND o.project_id IN (:projects)
               AND (CAST(:channel AS varchar) IS NULL OR o.sales_channel = :channel)
               AND %1$s >= :lo AND %1$s < :hi
             ORDER BY fx.order_id
            """.formatted(PAID_AT, REFUNDED);
}
