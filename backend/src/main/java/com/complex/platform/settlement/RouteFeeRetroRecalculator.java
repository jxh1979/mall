package com.complex.platform.settlement;

// 文件版本：V0.02

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.Hashing;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.money.MoneyRounding;
import com.complex.platform.finance.ArApRouteFeeSources;
import com.complex.platform.finance.ArApRouteFeeSources.FeeReceipt;
import com.complex.platform.finance.EntityIncomeService;
import com.complex.platform.finance.FinanceService;
import com.complex.platform.finance.PaymentConfirmationService;
import com.complex.platform.merchantexpense.RouteFeeExpenseRepository;
import com.complex.platform.settlement.JdbcSettlementConfigRetroRepository.ItemRow;
import com.complex.platform.settlement.JdbcSettlementConfigRetroRepository.RetroHead;
import com.complex.platform.ticketing.TicketCustomerPaidAt;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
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
 * 第十八批 DH 段第 395 条 E1-RF3、E1-RF4：支付通路费层（channel_fee_configs.fee_layer＝route）的追溯重算器。
 *
 * <p>一笔票款一行（追-73 付清的才列、追-87 停售拒收与取消的不列、追-91 卡付与充值批次不追、追-93 凡配了费率的通路都追）；时刻取客人付款时间、没存的取通路费
 * 固化那一刻（追-70、追-71）；营业日按综合体、起止日与启用时刻与勾选综合体由范围判（追-34、追-35）；细的不动（追-37、追-38）；扣掉已退的（追-16、追-90）；
 * 自收的标出（追-84）。执行时付款写差额、已分摊各份按整单重摊写差额、到期进池份按当初同一套逐份重算（追-76、追-85、追-86、追-88），原单一分不动（裁决 82）；
 * 归到各家由 {@link TicketRetroEngine} 按执行当月分账单列（追-45、追-77、追-81、追-82、追-84）。要等对方结清（追-94；2026-12-02 RF-Q1 录错、漏配可登记 0 元），
 * 按登记数等比例分、补来再补（2026-12-02 E1-Q1、E1-Q3、RF-Q3）。
 *
 * <p>第 1113 条（BSM:521「逐笔留痕」；BSM:749「门票与储值卡充值以外……由收款的一方承担，计入其成本……退掉部分的通路费一并冲回」）：门票以外的第三方支付收款也逐笔
 * 列单，取数与费用台账、公司渠道费同一段。差额归收款方自己，不产生补退、不进分账单：酒吧收的由费用台账归集、公司收的进手续费成本，都记执行当月；钱不是娱乐平台公司收的
 * 不等对方结清、取全额（RF-Q3）。</p>
 */
@Component
public class RouteFeeRetroRecalculator implements SettlementConfigRetroRecalculator {

    static final String CONFIG_TYPE = "channel_fee";
    static final String DOCUMENT_TYPE = "ticket_payment_route_fee";
    static final String RECEIPT_TYPE = "route_fee_receipt";
    static final String RECEIPT_MONEY = "receipt_fee";
    private static final String RECEIPT = "receipt";
    static final String COMPONENT = "route_fee";
    static final String FEE_LABEL = "支付通路费";

    private final NamedParameterJdbcTemplate jdbc;
    private final JdbcTemplate plain;
    private final BusinessDayResolver businessDays;
    private final FinanceService financeService;
    private final JdbcSettlementConfigRetroRepository repository;
    private final JdbcPassPoolRepository passPools;
    private final TicketRetroDeltas deltas;
    private final TicketRetroEngine engine;
    private final TicketDistributionSettlementService settlement;
    private final EntityIncomeService incomes;
    private final RouteFeeExpenseRepository barFees;
    private final RevenueStreamAttributionRepository attribution;

    public RouteFeeRetroRecalculator(NamedParameterJdbcTemplate jdbc, JdbcTemplate plain, BusinessDayResolver businessDays,
                                     FinanceService financeService, JdbcSettlementConfigRetroRepository repository,
                                     JdbcPassPoolRepository passPools, TicketRetroDeltas deltas, TicketRetroEngine engine,
                                     TicketDistributionSettlementService settlement, EntityIncomeService incomes,
                                     RouteFeeExpenseRepository barFees, RevenueStreamAttributionRepository attribution) {
        this.jdbc = jdbc;
        this.plain = plain;
        this.businessDays = businessDays;
        this.financeService = financeService;
        this.repository = repository;
        this.passPools = passPools;
        this.deltas = deltas;
        this.engine = engine;
        this.settlement = settlement;
        this.incomes = incomes;
        this.barFees = barFees;
        this.attribution = attribution;
    }

    @Override
    public String configType() {
        return CONFIG_TYPE;
    }

    /** 渠道费两层同一配置类型，按配置行的 fee_layer 认领（不看 status，等批期间被换掉也认得）。 */
    @Override
    public boolean owns(String configId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("SELECT EXISTS (SELECT 1 FROM channel_fee_configs WHERE id = :id AND fee_layer = 'route')",
                new MapSqlParameterSource("id", configId), Boolean.class));
    }

    @Override
    public String feeLabel() {
        return FEE_LABEL;
    }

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
                new MapSqlParameterSource().addValue("id", null, java.sql.Types.VARCHAR), (rs, i) -> row(rs)).stream()
                .map(RouteFeeRetroRecalculator::retroVersion).toList();
    }

    @Override
    public RetroVersion version(String configId) {
        RouteVersion v = find(configId);
        return v == null ? null : retroVersion(v);
    }

    // ================= 列单（E1-RF3 三） =================

    @Override
    public List<RetroDocument> documents(RetroScope scope) {
        RouteVersion v = find(scope.version().configId());
        if (v == null || scope.projectIds().isEmpty()) {
            return List.of();
        }
        Map<String, String> governing = repository.governingConfigs(DOCUMENT_TYPE);
        Map<String, ConfigRow> configs = new HashMap<>();
        int applied = v.projectId() != null ? 1 : 0;
        RetroText text = new RetroText(plain);
        List<RetroDocument> out = new ArrayList<>();
        jdbc.query(DOCUMENT_SQL, new MapSqlParameterSource().addValue("app", scope.applicationId(), java.sql.Types.VARCHAR)
                .addValue("channel", v.channel()).addValue("projects", scope.projectIds())
                .addValue("lo", Timestamp.from(scope.from().minusDays(1).atStartOfDay(LocalZone.ID).toInstant()))
                .addValue("hi", Timestamp.from(scope.to().plusDays(2).atStartOfDay(LocalZone.ID).toInstant())), rs -> {
            String paymentId = rs.getString("payment_intent_id");
            String projectId = rs.getString("project_id");
            Instant paidAt = rs.getTimestamp("paid_at").toInstant();
            LocalDate day = businessDays.businessDate(projectId, null, paidAt);
            if (!scope.covers(day, paidAt) || !scope.coversProject(projectId)) {
                return;
            }
            boolean retried = governing.containsKey(paymentId);
            String gov = retried ? governing.get(paymentId) : rs.getString("config_id");
            ConfigRow cfg = gov == null ? null : configs.computeIfAbsent(gov, this::config);
            if ((cfg != null && cfg.projectId() != null ? 1 : 0) > applied) {
                return; // 细的不动（追-37、追-38）
            }
            long amount = rs.getLong("amount_cent");
            long orderPaid = rs.getLong("order_paid");
            long net = amount - MoneyRounding.prorate(amount, Math.min(rs.getLong("refunded"), orderPaid), orderPaid);
            if (net == 0L) {
                return; // 整单退光（追-90）
            }
            long originalFee = MoneyRounding.prorate(rs.getLong("fee_eff"), net, amount);
            long retroFee = MoneyRounding.prorate(MoneyRounding.bpsOf(amount, v.feeBps()), net, amount);
            String bar = rs.getString("bar_id");
            String label = (bar != null ? text.merchant(bar) : text.project(projectId)) + " · 票款 · 订单 " + rs.getString("order_no") + " · "
                    + channelName(rs.getString("payment_channel")) + "付 " + RetroText.money(amount);
            String originalLabel = originalLabel(cfg, retried);
            boolean own = rs.getBoolean("own");
            out.add(new RetroDocument(DOCUMENT_TYPE, paymentId, label, day, projectId, bar, null, "project", projectId, gov, originalLabel,
                    net - originalFee, net - retroFee, originalFee, retroFee, own || rs.getBoolean("expired_own"), own, List.of()));
        });
        receiptDocuments(scope, v, applied, configs, text, out);
        return out;
    }

    /** 1113-R1：门票以外的收款各一行，按扣掉已退的净额算；追溯过的原费按上次执行后的数。 */
    private void receiptDocuments(RetroScope scope, RouteVersion v, int applied, Map<String, ConfigRow> configs, RetroText text, List<RetroDocument> out) {
        List<FeeReceipt> receipts = receipts(v.channel(), scope.projectIds(), scope.from(), scope.to());
        Map<String, List<ReceiptDelta>> earlier = receiptDeltas(receipts.stream().map(FeeReceipt::id).toList(), scope.applicationId(), false);
        Map<String, String> governing = repository.governingConfigs(RECEIPT_TYPE, scope.applicationId());
        Map<String, java.util.Optional<String>> platforms = new HashMap<>();
        for (FeeReceipt r : receipts) {
            LocalDate day = businessDays.businessDate(r.projectId(), r.merchantId(), r.paidAt());
            String gov = governing.getOrDefault(r.id(), r.configId());
            ConfigRow cfg = gov == null ? null : configs.computeIfAbsent(gov, this::config);
            if (r.netCent() == 0L || !scope.covers(day, r.paidAt()) || (cfg != null && cfg.projectId() != null ? 1 : 0) > applied) {
                continue;
            }
            long originalFee = r.feeCent(r.feeBps()) + remaining(earlier.get(r.id()), r.netCent());
            long retroFee = r.feeCent(v.feeBps());
            boolean bar = r.merchantId() != null;
            boolean others = bar || !r.entityId().equals(platforms.computeIfAbsent(r.projectId(),
                    p -> java.util.Optional.ofNullable(attribution.resolveManagementEntity(p, "all_pass_ticket"))).orElse(null));
            out.add(new RetroDocument(RECEIPT_TYPE, r.id(), (bar ? text.merchant(r.merchantId()) : text.entity(r.entityId())) + " · " + r.docName() + " · "
                    + r.docNo() + " · " + channelName(v.channel()) + "付 " + RetroText.money(r.cent()), day, r.projectId(), r.merchantId(), null,
                    bar ? "bar" : "project", bar ? r.merchantId() : r.projectId(), gov, originalLabel(cfg, governing.containsKey(r.id())),
                    r.netCent() - originalFee, r.netCent() - retroFee, originalFee, retroFee, true, others, List.of()));
        }
    }

    /** 每个出现过的营业日、该综合体及其下全部单位（追-74、追-75；没单的日子不查，追-19）。 */
    @Override
    public List<String> nonFinalDays(RetroScope scope, List<RetroDocument> docs) {
        // ponytail: 逐日逐单位各查一次，一个综合体 31 个单位、一段 34 天约一千条；量大了改成一次取区间再按日筛。
        Map<String, Set<LocalDate>> days = new TreeMap<>();
        docs.forEach(d -> days.computeIfAbsent(d.projectId(), k -> new TreeSet<>()).add(d.businessDate()));
        Set<String> out = new LinkedHashSet<>();
        days.forEach((project, set) -> set.forEach(d ->
                out.addAll(financeService.nonFinalDaysAllUnits(project, d, d, RetroGates.FINAL_CATEGORIES))));
        return new ArrayList<>(out);
    }

    /** 前面月份的单没出（追-50）；池闸由框架统一接（E1-R20 三）。 */
    @Override
    public List<String> executeBlockers(RetroScope scope, List<RetroDocument> docs, YearMonth executionMonth) {
        return engine.unsettledMonths(orders(changed(docs)).values(), executionMonth);
    }

    /** 本次各池快照将增加的通路费（按全额试算，不看登记比例；E1-RF3 五）。 */
    @Override
    public Map<String, Long> poolIncreases(RetroScope scope, List<RetroDocument> docs) {
        Set<String> changed = changed(docs);
        if (changed.isEmpty()) {
            return Map.of();
        }
        int bps = find(scope.version().configId()).feeBps();
        Map<String, long[]> byOrder = new LinkedHashMap<>(); // 单 → [P, T0, T1]
        jdbc.query("""
                SELECT f.payment_intent_id, f.order_id, f.amount_cent, f.fee_cent + COALESCE((SELECT SUM(d.delta_cent) FROM ticket_retro_deltas d
                        WHERE d.component = 'route_fee' AND d.target_type = 'payment' AND d.target_id = f.payment_intent_id), 0) AS fee_now
                  FROM ticket_payment_route_fees f
                 WHERE f.order_id IN (SELECT order_id FROM ticket_payment_route_fees WHERE payment_intent_id IN (:ids))
                 ORDER BY f.order_id, f.payment_intent_id
                """, new MapSqlParameterSource("ids", changed), rs -> {
            long[] t = byOrder.computeIfAbsent(rs.getString(2), k -> new long[3]);
            long amount = rs.getLong(3);
            t[0] += amount;
            t[1] += rs.getLong(4);
            t[2] += changed.contains(rs.getString(1)) ? MoneyRounding.bpsOf(amount, bps) : rs.getLong(4);
        });
        Map<String, Long> out = new LinkedHashMap<>();
        for (Part p : parts(byOrder.keySet())) {
            long[] t = byOrder.get(p.orderId());
            long d = p.share(t[2], t[0]) - p.share(t[1], t[0]);
            if ("pool_snapshot".equals(p.targetType()) && d > 0L) {
                out.merge(p.targetId(), d, Long::sum);
            }
        }
        return out;
    }

    // ================= 执行（E1-RF4） =================

    /** 一笔票款：锁本单、取锁后读现行费，写本轮付款差额（目标 − 本申请此前已写）。 */
    @Override
    public String apply(RetroExecution exec, RetroDocument doc) {
        if (RECEIPT_TYPE.equals(doc.documentType())) {
            return applyReceipt(exec, doc);
        }
        String paymentId = doc.documentId();
        Map<String, Object> pay = jdbc.queryForMap("SELECT order_id, project_id, amount_cent FROM ticket_payment_route_fees WHERE payment_intent_id = :p",
                new MapSqlParameterSource("p", paymentId));
        String orderId = (String) pay.get("order_id");
        long amount = ((Number) pay.get("amount_cent")).longValue();
        MapSqlParameterSource keys = new MapSqlParameterSource().addValue("o", orderId).addValue("p", pay.get("project_id"))
                .addValue("pid", paymentId).addValue("app", exec.applicationId());
        jdbc.update("INSERT INTO ticket_order_channel_fees (order_id, project_id) VALUES (:o, :p) ON CONFLICT (order_id) DO NOTHING", keys);
        jdbc.queryForList("SELECT order_id FROM ticket_order_channel_fees WHERE order_id = :o FOR UPDATE", keys, String.class);
        String ref = "trf_" + Hashing.idempotencyCode(exec.applicationId() + "|" + paymentId);
        if (exec.round() > 1 && overtaken(exec.applicationId(), "payment", paymentId)) {
            return ref;
        }
        Map<String, Object> fees = jdbc.queryForMap("""
                SELECT f.fee_cent + COALESCE((SELECT SUM(d.delta_cent) FROM ticket_retro_deltas d
                        WHERE d.component = 'route_fee' AND d.target_type = 'payment' AND d.target_id = f.payment_intent_id), 0) AS fee_eff,
                       COALESCE((SELECT SUM(d.delta_cent) FROM ticket_retro_deltas d WHERE d.component = 'route_fee' AND d.target_type = 'payment'
                                  AND d.target_id = f.payment_intent_id AND d.application_id = :app), 0) AS own
                  FROM ticket_payment_route_fees f WHERE f.payment_intent_id = :pid
                """, keys);
        long feeEff = ((Number) fees.get("fee_eff")).longValue();
        long own = ((Number) fees.get("own")).longValue();
        long full = MoneyRounding.bpsOf(amount, find(exec.scope().version().configId()).feeBps()) - (feeEff - own);
        long t = exec.targets().getOrDefault(paymentId, doc.impactCent());
        long net = doc.currentAmountCent() + (doc.originalFeeCent() == null ? 0L : doc.originalFeeCent());
        long target = t == doc.impactCent() || net == 0L ? full : MoneyRounding.prorate(-t, amount, net);
        deltas.insert(exec, COMPONENT, "payment", paymentId, orderId, doc, target - own);
        return ref;
    }

    /** 本申请首轮之后别的申请又追过这一笔：后执行的为准（追-2）。 */
    private boolean overtaken(String applicationId, String targetType, String targetId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM ticket_retro_deltas d WHERE d.component = 'route_fee' AND d.target_type = :type AND d.target_id = :target
                                  AND d.application_id <> :app
                                  AND d.executed_at > (SELECT MIN(x.executed_at) FROM ticket_retro_deltas x WHERE x.application_id = :app))
                """, new MapSqlParameterSource().addValue("app", applicationId).addValue("type", targetType).addValue("target", targetId), Boolean.class));
    }

    /**
     * 1113-R2：门票以外的一笔收款只写它自己那行差额（目标 − 本申请此前写的、还没被退款冲掉的），记下此刻净额供以后退款按比例冲回。
     * 补分轮只补娱乐平台公司自己收的，别家的首轮已取全额。
     */
    private String applyReceipt(RetroExecution exec, RetroDocument doc) {
        String id = doc.documentId();
        String ref = "trf_" + Hashing.idempotencyCode(exec.applicationId() + "|" + id);
        if (exec.round() > 1 && (doc.collectedByOthers() || overtaken(exec.applicationId(), RECEIPT, id))) {
            return ref;
        }
        long net = doc.currentAmountCent() + doc.originalFeeCent();
        List<ReceiptDelta> own = receiptDeltas(List.of(id), exec.applicationId(), true).get(id);
        deltas.insert(exec, COMPONENT, RECEIPT, id, id, doc, -exec.targets().getOrDefault(id, doc.impactCent()) - remaining(own, net), net);
        return ref;
    }

    /** 已分摊各份按整单重摊、到期进池份逐份重算，再按家汇总（E1-RF4 二、三、四）；门票以外的差额归各收款方自己（1113-R2）。 */
    @Override
    public void afterApply(RetroExecution exec, List<RetroDocument> docs) {
        Map<String, RetroDocument> byId = new HashMap<>();
        docs.forEach(d -> byId.put(d.documentId(), d));
        Map<String, Long> thisRound = new TreeMap<>(); // 单 → 本轮付款差额
        Map<String, RetroDocument> firstDoc = new HashMap<>();
        jdbc.query("""
                SELECT order_id, target_id, delta_cent FROM ticket_retro_deltas
                 WHERE application_id = :app AND round_no = :round AND component = 'route_fee' AND target_type = 'payment'
                 ORDER BY order_id, target_id
                """, new MapSqlParameterSource().addValue("app", exec.applicationId()).addValue("round", exec.round()), rs -> {
            thisRound.merge(rs.getString(1), rs.getLong(3), Long::sum);
            firstDoc.putIfAbsent(rs.getString(1), byId.get(rs.getString(2)));
        });
        if (!thisRound.isEmpty()) {
            Map<String, long[]> totals = new HashMap<>(); // 单 → [P, T1]
            jdbc.query("""
                    SELECT f.order_id, SUM(f.amount_cent), SUM(f.fee_cent) + COALESCE((SELECT SUM(d.delta_cent) FROM ticket_retro_deltas d
                            WHERE d.component = 'route_fee' AND d.target_type = 'payment'
                              AND d.target_id IN (SELECT x.payment_intent_id FROM ticket_payment_route_fees x WHERE x.order_id = f.order_id)), 0)
                      FROM ticket_payment_route_fees f WHERE f.order_id IN (:orders) GROUP BY f.order_id
                    """, new MapSqlParameterSource("orders", thisRound.keySet()),
                    rs -> {
                        totals.put(rs.getString(1), new long[] {rs.getLong(2), rs.getLong(3)});
                    });
            Set<String> pools = new TreeSet<>();
            for (Part p : parts(thisRound.keySet())) {
                long[] t = totals.get(p.orderId());
                long t1 = t[1];
                long t0 = t1 - thisRound.get(p.orderId());
                long d = p.share(t1, t[0]) - p.share(t0, t[0]);
                deltas.insert(exec, COMPONENT, p.targetType(), p.targetId(), p.orderId(), firstDoc.get(p.orderId()), d);
                if ("pool_snapshot".equals(p.targetType()) && d != 0L) {
                    pools.add(p.targetId());
                }
            }
            expiredShares(exec, pools, firstDoc);
        }
        engine.collect(ticketsOnly(exec, docs), settlement::figures,
                engine.touchedMonths(exec.applicationId(), exec.round(), exec.executedAt().plusNanos(1_000L)), pendingByBar(exec, docs));
        receiptParties(exec);
    }

    /** 「客人还没入场、先挂着的」是票款目标减去已落到各家的，门票以外的目标与此前已写的都不算进去。 */
    private RetroExecution ticketsOnly(RetroExecution exec, List<RetroDocument> docs) {
        Map<String, Long> targets = new LinkedHashMap<>(exec.targets());
        docs.stream().filter(d -> RECEIPT_TYPE.equals(d.documentType())).forEach(d -> targets.remove(d.documentId()));
        long prior = repository.parties(exec.applicationId(), "executed").stream().filter(p -> RECEIPT_MONEY.equals(p.moneyKind()))
                .mapToLong(p -> p.payCent() - p.collectCent()).sum();
        return new RetroExecution(exec.applicationId(), exec.scope(), exec.feeLabel(), exec.executedAt(), exec.preview(), exec.executionDay(),
                exec.executionMonth(), exec.round(), exec.counterparty(), targets, exec.priorTargetCent() - prior, exec.parties());
    }

    private void receiptParties(RetroExecution exec) {
        Map<String, Long> written = new LinkedHashMap<>();
        jdbc.query("SELECT target_id, delta_cent FROM ticket_retro_deltas WHERE application_id = :app AND round_no = :round AND component = 'route_fee'"
                + " AND target_type = 'receipt'", new MapSqlParameterSource().addValue("app", exec.applicationId()).addValue("round", exec.round()), rs -> {
            written.put(rs.getString(1), rs.getLong(2));
        });
        if (written.isEmpty()) {
            return;
        }
        RetroScope scope = exec.scope();
        for (FeeReceipt r : receipts(find(scope.version().configId()).channel(), scope.projectIds(), scope.from(), scope.to())) {
            if (written.containsKey(r.id())) {
                boolean bar = r.merchantId() != null;
                exec.parties().add("self", bar ? "merchant" : "entity", bar ? r.merchantId() : r.entityId(), RECEIPT_MONEY, -written.get(r.id()));
            }
        }
    }

    /**
     * 酒吧 → 该店单店票本轮没落到事实上的份（E1-R10 四「单店票挂该酒吧」），与引擎 collect 的目标同口径（净额，已扣退款，追-16、追-90）：
     * 该店单店票本申请累计目标＋本申请各轮已写到事实上的差额（费用差，取反即已落地的影响）− 此前各轮已挂该店的，三项都按累计取、相减即本轮增量。
     */
    private Map<String, Long> pendingByBar(RetroExecution exec, List<RetroDocument> docs) {
        Map<String, Long> out = new TreeMap<>();
        docs.stream().filter(d -> d.merchantId() != null && DOCUMENT_TYPE.equals(d.documentType()))
                .forEach(d -> out.merge(d.merchantId(), exec.targets().getOrDefault(d.documentId(), 0L), Long::sum));
        MapSqlParameterSource app = new MapSqlParameterSource("app", exec.applicationId());
        jdbc.query("""
                SELECT o.bar_id, SUM(d.delta_cent) FROM ticket_retro_deltas d JOIN ticket_orders o ON o.id = d.order_id
                 WHERE d.application_id = :app AND d.component = 'route_fee' AND d.target_type <> 'payment' AND o.bar_id IS NOT NULL
                 GROUP BY o.bar_id
                """, app, rs -> {
            out.merge(rs.getString(1), rs.getLong(2), Long::sum);
        });
        jdbc.query("""
                SELECT party_id, SUM(pay_cent - collect_cent) FROM settlement_config_retro_parties
                 WHERE application_id = :app AND phase = 'executed' AND bucket = 'pending' AND party_type = 'merchant'
                 GROUP BY party_id
                """, app, rs -> {
            out.merge(rs.getString(1), -rs.getLong(2), Long::sum);
        });
        return out;
    }

    /** 到期进池份：按到期那一刻记下的已开启次数与拆分权重，用含本笔的新快照逐份重算，与原扣之差写到期事实（追-85、追-86）。 */
    private void expiredShares(RetroExecution exec, Set<String> tickets, Map<String, RetroDocument> firstDoc) {
        if (tickets.isEmpty()) {
            return;
        }
        Map<String, JdbcPassPoolRepository.Snapshot> snapshots = passPools.findSnapshots(tickets);
        Map<String, List<Object[]>> groups = new LinkedHashMap<>(); // 票|人份 → [事实, 开启, 权重, 现扣, 单]
        jdbc.query("""
                SELECT s.ticket_instance_id, s.slot_index, s.fact_id, s.opened, s.weight_cent, st.order_id,
                       st.route_fee_cent + COALESCE((SELECT SUM(d.delta_cent) FROM ticket_retro_deltas d
                           WHERE d.component = 'route_fee' AND d.target_type = 'settlement_fact' AND d.target_id = s.fact_id), 0) AS route_now
                  FROM ticket_pooled_expiry_shares s JOIN settlement_transactions st ON st.id = s.fact_id
                 WHERE s.ticket_instance_id IN (:tickets)
                 ORDER BY s.ticket_instance_id, s.slot_index, s.seq
                """, new MapSqlParameterSource("tickets", tickets), rs -> {
            groups.computeIfAbsent(rs.getString(1) + "|" + rs.getInt(2), k -> new ArrayList<>()).add(new Object[] {rs.getString(3),
                    rs.getInt(4), rs.getLong(5), rs.getLong(7), rs.getString(6)});
        });
        Instant after = exec.executedAt().plusNanos(1_000L);
        groups.forEach((key, rows) -> {
            String ticket = key.substring(0, key.lastIndexOf('|'));
            int slot = Integer.parseInt(key.substring(key.lastIndexOf('|') + 1));
            JdbcPassPoolRepository.Snapshot s = snapshots.get(ticket).asOf(after);
            long total = SettlementExpiryJob.unopenedShare(s.routeFeeCent(), s.slots(), s.visits(), slot, (Integer) rows.getFirst()[1]);
            long[] split = SettlementExpiryJob.split(total, rows.stream().mapToLong(r -> (Long) r[2]).toArray());
            for (int i = 0; i < rows.size(); i++) {
                Object[] r = rows.get(i);
                deltas.insert(exec, COMPONENT, "settlement_fact", (String) r[0], (String) r[4], firstDoc.get((String) r[4]),
                        split[i] - (Long) r[3]);
            }
        });
    }

    /**
     * 后来冲回的（追-17）：A＝执行前已核销、执行后被撤销或退票冲正的核销额；B＝执行后退款成功、执行前既没核销也没到期的权益额；按执行时净额折本申请对本笔的影响。
     * 冲正「执行后」按冲正事实写入时刻认：原核销月的单没过账时冲正事实的营业时刻回填到原核销时刻（SettlementReversedConsumer），按它认会漏。
     */
    @Override
    public Map<String, RetroReversed> reversed(String applicationId) {
        Map<String, RetroReversed> out = new LinkedHashMap<>();
        jdbc.query("""
                WITH mine AS (
                    SELECT d.target_id, d.order_id, -SUM(d.delta_cent) AS impact, MIN(d.executed_at) AS e FROM ticket_retro_deltas d
                     WHERE d.application_id = :app AND d.component = 'route_fee' AND d.target_type = 'payment' GROUP BY d.target_id, d.order_id)
                SELECT m.target_id, m.impact,
                       (SELECT SUM(f.amount_cent) FROM ticket_payment_route_fees f WHERE f.order_id = m.order_id)
                         - COALESCE((SELECT SUM(r.refund_amount_cent) FROM ticket_refunds r WHERE r.target_id = m.order_id AND r.status = 'success'
                                       AND r.updated_at < m.e), 0) AS base0,
                       COALESCE((SELECT SUM(st.verified_amount_cent) FROM settlement_transactions st
                                  WHERE st.order_id = m.order_id AND st.transaction_type = 'verification_settled'
                                    AND COALESCE(st.business_at, st.created_at) < m.e
                                    AND EXISTS (SELECT 1 FROM settlement_transactions rv WHERE rv.transaction_type = 'verification_reversed'
                                                  AND rv.verification_id = st.verification_id AND rv.created_at >= m.e)), 0) AS a,
                       COALESCE((SELECT SUM(e.allocated_revenue_cent) FROM issued_entitlements e
                                  WHERE e.order_id = m.order_id AND e.status = 'refunded' AND e.updated_at >= m.e
                                    AND NOT EXISTS (SELECT 1 FROM settlement_transactions x WHERE x.entitlement_id = e.id
                                                      AND x.transaction_type IN ('verification_settled', 'unverified_expired')
                                                      AND COALESCE(x.business_at, x.created_at) < m.e)), 0) AS b
                  FROM mine m
                """, new MapSqlParameterSource("app", applicationId), rs -> {
            long base0 = rs.getLong("base0");
            long impact = rs.getLong("impact");
            long a = rs.getLong("a");
            long b = rs.getLong("b");
            if (base0 > 0L && (a > 0L || b > 0L)) {
                out.put(rs.getString("target_id"), new RetroReversed(MoneyRounding.prorate(impact, a, base0),
                        MoneyRounding.prorate(impact, b, base0), null));
            }
        });
        reversedReceipts(applicationId, out);
        return out;
    }

    /** 1113-R5：门票以外的收款自最近一轮执行以后又退掉（或反结作废）的部分，按比例冲回的差额。 */
    private void reversedReceipts(String applicationId, Map<String, RetroReversed> out) {
        Map<String, ItemRow> items = receiptItems(applicationId);
        if (items.isEmpty()) {
            return;
        }
        RetroHead head = repository.find(applicationId);
        Map<String, Long> nets = new HashMap<>();
        receipts(find(head.configId()).channel(), Set.copyOf(head.projectIds()), head.retroFrom(), head.retroTo())
                .forEach(r -> nets.put(r.id(), r.netCent()));
        receiptDeltas(items.keySet(), applicationId, true).forEach((id, rows) -> {
            ItemRow item = items.get(id);
            long reversed = remaining(rows, nets.getOrDefault(id, 0L)) - remaining(rows, item.originalAmountCent() + item.originalFeeCent());
            if (reversed != 0L) {
                out.put(id, new RetroReversed(reversed, 0L, null));
            }
        });
    }

    /** 1113-R2 去向：酒吧的看费用台账实际挂在哪个月，公司的记执行当月手续费成本。 */
    @Override
    public Map<String, String> destinations(String applicationId) {
        Map<String, ItemRow> items = receiptItems(applicationId);
        if (items.isEmpty()) {
            return Map.of();
        }
        Map<String, YearMonth> booked = barFees.retroMonths(applicationId);
        String company = "计入 " + RetroText.month(YearMonth.from(businessDays.businessDate(businessDays.soleProject(), null,
                repository.find(applicationId).executedAt()))) + "手续费成本";
        Map<String, String> out = new LinkedHashMap<>();
        items.forEach((id, item) -> out.put(id, item.merchantId() == null ? company
                : booked.containsKey(item.merchantId()) ? "计入 " + RetroText.month(booked.get(item.merchantId())) + "费用台账"
                : "等费用台账自动挂接，计入执行当月；执行当月已关账的计入后面第一个没关账的月份"));
        return out;
    }

    @Override
    public String settledNote(String applicationId, LocalDate executedOn) {
        String tickets = "差额列入 " + RetroText.month(YearMonth.from(executedOn)) + "分账单，按付账日收付";
        String receipts = "门票以外收款的手续费差额计入各收款方自己的费用，不产生收付";
        List<String> types = jdbc.queryForList("SELECT DISTINCT document_type FROM settlement_config_retro_items WHERE application_id = :app"
                + " AND phase = 'executed' AND impact_cent <> 0", new MapSqlParameterSource("app", applicationId), String.class);
        return "（" + (!types.contains(RECEIPT_TYPE) ? tickets : types.size() == 1 ? receipts : tickets + "；" + receipts) + "）";
    }

    // ================= 内部 =================

    /** 门票以外、该通路的第三方支付收款：酒吧收的与公司收的，同费用台账、公司渠道费的取数。时间窗两头放宽，起止由范围判。 */
    private List<FeeReceipt> receipts(String channel, Set<String> projects, LocalDate from, LocalDate to) {
        Instant lo = from.minusDays(1).atStartOfDay(LocalZone.ID).toInstant();
        Instant hi = to.plusDays(2).atStartOfDay(LocalZone.ID).toInstant();
        List<FeeReceipt> out = new ArrayList<>(barFees.receipts(channel, projects, lo, hi));
        out.addAll(incomes.receipts(channel, projects, lo, hi));
        return out;
    }

    private record ReceiptDelta(long deltaCent, long baseCent) {
    }

    /** 这些收款已写的追溯差额（收款编号 → 逐行）：own 为真只取本申请的，否则只取别的申请的。 */
    private Map<String, List<ReceiptDelta>> receiptDeltas(java.util.Collection<String> receiptIds, String applicationId, boolean own) {
        Map<String, List<ReceiptDelta>> out = new HashMap<>();
        if (!receiptIds.isEmpty()) {
            jdbc.query("SELECT target_id, delta_cent, base_cent FROM ticket_retro_deltas WHERE component = 'route_fee'"
                    + " AND target_type = 'receipt' AND target_id IN (:ids) AND (application_id IS NOT DISTINCT FROM :app) = :own",
                    new MapSqlParameterSource("ids", receiptIds).addValue("app", applicationId, java.sql.Types.VARCHAR).addValue("own", own), rs -> {
                        out.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(new ReceiptDelta(rs.getLong(2), rs.getLong(3)));
                    });
        }
        return out;
    }

    /** 收款只剩净额 net 时，这几行差额还剩多少。 */
    private static long remaining(List<ReceiptDelta> rows, long net) {
        return rows == null ? 0L : rows.stream().mapToLong(d -> d.deltaCent() + ArApRouteFeeSources.retroReversed(d.deltaCent(), d.baseCent(), net)).sum();
    }

    /** 本申请执行过、有影响的门票以外收款。 */
    private Map<String, ItemRow> receiptItems(String applicationId) {
        Map<String, ItemRow> out = new LinkedHashMap<>();
        repository.items(applicationId, "executed").stream().filter(i -> RECEIPT_TYPE.equals(i.documentType()) && i.impactCent() != 0L)
                .forEach(i -> out.put(i.documentId(), i));
        return out;
    }

    /** 一份分摊记账：本份按整单费 fee、实付 paid 分得的数（累计额差分，与 {@link RouteFeeShares#shareOf} 同式）。 */
    private record Part(String targetType, String targetId, String orderId, long part, long partTo) {
        long share(long fee, long paid) {
            return MoneyRounding.prorate(fee, partTo, paid) - MoneyRounding.prorate(fee, partTo - part, paid);
        }
    }

    private List<Part> parts(Set<String> orders) {
        if (orders.isEmpty()) {
            return List.of();
        }
        return jdbc.query("""
                SELECT target_type, target_id, order_id, part_cent, part_to_cent FROM ticket_route_fee_parts
                 WHERE order_id IN (:orders) ORDER BY order_id, part_to_cent
                """, new MapSqlParameterSource("orders", orders),
                (rs, i) -> new Part(rs.getString(1), rs.getString(2), rs.getString(3), rs.getLong(4), rs.getLong(5)));
    }

    private static Set<String> changed(List<RetroDocument> docs) {
        Set<String> out = new TreeSet<>();
        docs.stream().filter(d -> d.impactCent() != 0L && DOCUMENT_TYPE.equals(d.documentType())).forEach(d -> out.add(d.documentId()));
        return out;
    }

    /** 付款编号 → 订单编号。 */
    private Map<String, String> orders(Set<String> paymentIds) {
        Map<String, String> out = new TreeMap<>();
        if (!paymentIds.isEmpty()) {
            jdbc.query("SELECT payment_intent_id, order_id FROM ticket_payment_route_fees WHERE payment_intent_id IN (:ids)",
                    new MapSqlParameterSource("ids", paymentIds), rs -> {
                        out.put(rs.getString(1), rs.getString(2));
                    });
        }
        return out;
    }

    private record ConfigRow(String projectId, int feeBps, Integer versionNo) {
    }

    private ConfigRow config(String id) {
        return jdbc.query("SELECT project_id, fee_bps, version_no FROM channel_fee_configs WHERE id = :id", new MapSqlParameterSource("id", id),
                (rs, i) -> new ConfigRow(rs.getString(1), rs.getInt(2), (Integer) rs.getObject(3))).stream().findFirst().orElse(null);
    }

    /** 通路费率写成两位小数的百分比：60→「0.60%」、38→「0.38%」（E1-RF3 原费率与版本摘要）。 */
    private static String rate(int bps) {
        return java.math.BigDecimal.valueOf(bps, 2).toPlainString() + "%";
    }

    /** 「0.60%（第 1 版）」；追溯过的写它现在按的那版。 */
    private static String originalLabel(ConfigRow cfg, boolean retried) {
        return cfg == null ? "原来没配费率" : rate(cfg.feeBps()) + "（" + versionText(cfg.versionNo()) + (retried ? "，追溯过" : "") + "）";
    }

    private static String versionText(Integer versionNo) {
        return versionNo == null ? "版本号未记" : "第 " + versionNo + " 版";
    }

    /** 通路中文名：没写哪家的第三方（channel）单独一句（追-66）。 */
    private static String channelName(String code) {
        return "channel".equals(code) ? "没写哪家的第三方" : PaymentConfirmationService.channelLabel(code);
    }

    private static final String VERSION_SQL = """
            SELECT c.id, c.project_id, p.name AS project_name, c.channel, c.fee_bps, c.version_no, c.effective_from, c.activated_at, c.status
              FROM channel_fee_configs c LEFT JOIN projects p ON p.id = c.project_id
             WHERE c.fee_layer = 'route' AND c.is_draft = FALSE AND c.status IN ('active', 'inactive') AND c.effective_from IS NOT NULL
               AND (CAST(:id AS VARCHAR) IS NULL OR c.id = :id)
            """;

    private static final String PAID_AT = TicketCustomerPaidAt.SQL.formatted("o", "f.fixed_at");

    private static final String DOCUMENT_SQL = """
            SELECT f.payment_intent_id, f.order_id, f.project_id, f.payment_channel, f.amount_cent, f.config_id, %1$s AS paid_at,
                   f.fee_cent + COALESCE((SELECT SUM(d.delta_cent) FROM ticket_retro_deltas d WHERE d.component = 'route_fee'
                                            AND d.target_type = 'payment' AND d.target_id = f.payment_intent_id
                                            AND d.application_id IS DISTINCT FROM :app), 0) AS fee_eff,
                   (SELECT SUM(x.amount_cent) FROM ticket_payment_route_fees x WHERE x.order_id = f.order_id) AS order_paid,
                   COALESCE((SELECT SUM(r.refund_amount_cent) FROM ticket_refunds r WHERE r.target_id = f.order_id AND r.status = 'success'), 0) AS refunded,
                   o.order_no, o.bar_id,
                   COALESCE((SELECT COUNT(DISTINCT COALESCE(m.merchant_type, 'bar')) = 1 AND bool_and(COALESCE(m.merchant_type, 'bar') IN ('amusement', 'media'))
                               FROM issued_entitlements e LEFT JOIN merchants m ON m.id = e.merchant_id
                              WHERE e.order_id = f.order_id AND COALESCE(e.allocated_revenue_cent, 0) > 0), FALSE) AS own,
                   COALESCE((SELECT COUNT(*) > 0 AND bool_and(COALESCE(m.merchant_type, 'bar') = 'bar' AND e.used_times = 0
                                    AND EXISTS (SELECT 1 FROM settlement_transactions x WHERE x.entitlement_id = e.id
                                                  AND x.transaction_type = 'unverified_expired'))
                               FROM issued_entitlements e LEFT JOIN merchants m ON m.id = e.merchant_id
                              WHERE e.order_id = f.order_id AND COALESCE(e.allocated_revenue_cent, 0) > 0 AND e.status <> 'refunded'), FALSE) AS expired_own
              FROM ticket_payment_route_fees f
              JOIN ticket_orders o ON o.id = f.order_id AND o.pay_status = 'paid' AND o.status <> 'cancelled'
             WHERE f.payment_channel = :channel AND f.payment_channel <> 'stored_value' AND f.project_id IN (:projects)
               AND %1$s >= :lo AND %1$s < :hi
             ORDER BY f.order_id, f.payment_intent_id
            """.formatted(PAID_AT);

    private record RouteVersion(String id, String projectId, String projectName, String channel, int feeBps, Integer versionNo,
                                LocalDate effectiveFrom, Instant activatedAt, String status) {
    }

    private static RouteVersion row(java.sql.ResultSet rs) throws java.sql.SQLException {
        Timestamp activated = rs.getTimestamp("activated_at");
        return new RouteVersion(rs.getString("id"), rs.getString("project_id"), rs.getString("project_name"), rs.getString("channel"),
                rs.getInt("fee_bps"), (Integer) rs.getObject("version_no"), rs.getObject("effective_from", LocalDate.class),
                activated == null ? null : activated.toInstant(), rs.getString("status"));
    }

    private RouteVersion find(String configId) {
        List<RouteVersion> rows = jdbc.query(VERSION_SQL, new MapSqlParameterSource().addValue("id", configId, java.sql.Types.VARCHAR),
                (rs, i) -> row(rs));
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /** 「支付通路费：长沙 · 微信 0.38%（第 4 版，2026 年 12 月 5 日生效）」，没有综合体写「全平台默认」（已-15、追-66）。 */
    private static RetroVersion retroVersion(RouteVersion v) {
        String value = rate(v.feeBps());
        String summary = FEE_LABEL + "：" + (v.projectId() == null ? "全平台默认" : v.projectName()) + " · " + channelName(v.channel()) + " " + value
                + "（" + versionText(v.versionNo()) + "，" + RetroText.date(v.effectiveFrom()) + "生效）";
        return new RetroVersion(CONFIG_TYPE, v.id(), summary, v.effectiveFrom(), v.activatedAt(), v.projectId(), null,
                "inactive".equals(v.status()), value);
    }
}
