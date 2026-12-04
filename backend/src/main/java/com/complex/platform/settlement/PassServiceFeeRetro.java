package com.complex.platform.settlement;

// 文件版本：V0.01

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import com.complex.platform.finance.FinanceService;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroDocument;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroExecution;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroReversed;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroScope;
import com.complex.platform.ticketing.TicketCustomerPaidAt;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DH 段第 395 条 SVC-R10（追-12、追-16、追-37、追-73、追-76、追-79、追-84、追-126、追-136）：酒吧通票、组合通票里的门票综合服务费追溯（版本没写酒吧的那种，
 * 池快照固化时只认这一种）。一张通票一行（池快照）；新费＝新版按酒吧部分毛额逐票算、不套月封顶（地图 755「不得封顶」）；只算没退的人份（追-16）；
 * 执行只另记整张票的服务费差额，快照一分不动（追-76），差额随执行月分账单补退各酒吧（追-65）；池变负与超池由框架接共用闸 {@link PassPoolRetroGuard}（追-79、追-136）。
 */
@Component
public class PassServiceFeeRetro {

    static final String DOCUMENT_TYPE = "pass_pool_service_fee";
    static final String COMPONENT = "service_fee";

    private final NamedParameterJdbcTemplate jdbc;
    private final BusinessDayResolver businessDays;
    private final JdbcPassPoolRepository passPools;
    private final TicketRetroDeltas deltas;
    private final TicketRetroEngine engine;
    private final TicketDistributionSettlementService settlement;
    private final JdbcSettlementConfigRetroRepository repository;
    private final FinanceService financeService;

    public PassServiceFeeRetro(NamedParameterJdbcTemplate jdbc, BusinessDayResolver businessDays, JdbcPassPoolRepository passPools,
                               TicketRetroDeltas deltas, TicketRetroEngine engine, TicketDistributionSettlementService settlement,
                               JdbcSettlementConfigRetroRepository repository, FinanceService financeService) {
        this.jdbc = jdbc;
        this.businessDays = businessDays;
        this.passPools = passPools;
        this.deltas = deltas;
        this.engine = engine;
        this.settlement = settlement;
        this.repository = repository;
        this.financeService = financeService;
    }

    private static final String SOLD_AT = TicketCustomerPaidAt.SQL.formatted("o", "s.created_at");

    /** 付清、没整张退款的通票（快照 active，追-73）；单店票没有快照，天然不在内。 */
    private static final String CANDIDATE_SQL = """
            SELECT s.ticket_instance_id, s.order_id, s.project_id, s.ticket_type_id, s.service_fee_config_id, %1$s AS sold_at,
                   COALESCE(ti.ticket_no, s.ticket_instance_id) AS ticket_no, tt.ticket_name
              FROM pass_pool_snapshots s
              JOIN ticket_orders o ON o.id = s.order_id
              LEFT JOIN ticket_instances ti ON ti.id = s.ticket_instance_id
              LEFT JOIN ticket_types tt ON tt.id = s.ticket_type_id
             WHERE s.status = 'active' AND s.project_id IN (:projects)
               AND (CAST(:project AS VARCHAR) IS NULL OR s.project_id = :project)
               AND (CAST(:ticket_type AS VARCHAR) IS NULL OR s.ticket_type_id = :ticket_type)
               AND %1$s >= :lo AND %1$s < :hi
             ORDER BY s.ticket_instance_id
            """.formatted(SOLD_AT);

    List<RetroDocument> documents(RetroScope scope, SingleBarServiceFeeRetro.FeeVersion v) {
        if (scope.projectIds().isEmpty()) {
            return List.of();
        }
        Map<String, SingleBarServiceFeeRetro.FeeVersion> configs = configs();
        Map<String, String> governing = repository.governingConfigs(DOCUMENT_TYPE);
        record Sold(String ticket, String orderId, String projectId, LocalDate day, String config, String ticketNo, String ticketName) {
        }
        List<Sold> candidates = new ArrayList<>();
        jdbc.query(CANDIDATE_SQL, new MapSqlParameterSource().addValue("project", v.projectId(), java.sql.Types.VARCHAR)
                .addValue("ticket_type", v.ticketTypeId(), java.sql.Types.VARCHAR).addValue("projects", scope.projectIds())
                .addValue("lo", Timestamp.from(scope.from().minusDays(1).atStartOfDay(LocalZone.ID).toInstant()))
                .addValue("hi", Timestamp.from(scope.to().plusDays(2).atStartOfDay(LocalZone.ID).toInstant())), rs -> {
            String ticket = rs.getString("ticket_instance_id");
            String projectId = rs.getString("project_id");
            Instant soldAt = rs.getTimestamp("sold_at").toInstant();
            LocalDate day = businessDays.businessDate(projectId, null, soldAt); // 通票按综合体营业日（追-72）
            if (!scope.covers(day, soldAt) || !scope.coversProject(projectId)) {
                return;
            }
            String gov = governing.getOrDefault(ticket, rs.getString("service_fee_config_id"));
            SingleBarServiceFeeRetro.FeeVersion cur = configs.get(gov);
            if (cur != null && cur.rank() > v.rank()) {
                return; // 细的不动（追-37、追-38）
            }
            candidates.add(new Sold(ticket, rs.getString("order_id"), projectId, day, gov, rs.getString("ticket_no"), rs.getString("ticket_name")));
        });
        if (candidates.isEmpty()) {
            return List.of();
        }
        List<String> ids = candidates.stream().map(Sold::ticket).toList();
        Map<String, JdbcPassPoolRepository.Snapshot> snapshots = passPools.findSnapshots(ids);
        Map<String, Set<Integer>> refunded = refundedSlots(ids);
        List<RetroDocument> out = new ArrayList<>();
        for (Sold c : candidates) {
            JdbcPassPoolRepository.Snapshot s0 = snapshots.get(c.ticket()).asOf(Instant.MAX);
            Set<Integer> gone = refunded.getOrDefault(c.ticket(), Set.of());
            if (gone.size() >= s0.slots()) {
                continue;
            }
            long curFee = s0.serviceFeeCent();
            long newFee = ComprehensiveServiceFee.perTicketCent(v.config(), s0.barGrossCent(), 1);
            long current = 0L;
            long retro = 0L;
            int all = s0.slots() * s0.visits();
            for (int slot = 1; slot <= s0.slots(); slot++) {
                if (gone.contains(slot)) {
                    continue; // 退掉的人份不算（追-16）
                }
                for (int k = 1; k <= s0.visits(); k++) {
                    int index = TicketDistributionSettlementService.unitIndex(all, s0.visits(), slot, k);
                    current += pool(s0, curFee, all, index);
                    retro += pool(s0, newFee, all, index);
                }
            }
            SingleBarServiceFeeRetro.FeeVersion cur = configs.get(c.config());
            String label = (c.ticketName() == null || c.ticketName().isBlank() ? "通票" : c.ticketName()) + " · 票号 " + c.ticketNo();
            out.add(new RetroDocument(DOCUMENT_TYPE, c.ticket(), label, c.day(), c.projectId(), null, null, "project", c.projectId(), c.config(),
                    cur == null ? "原来没配" : cur.valueLabel(), current, retro, curFee, newFee, false, false, List.of()));
        }
        return out;
    }

    /** 有成功退款行的人份（按 slot_index）。 */
    private Map<String, Set<Integer>> refundedSlots(List<String> tickets) {
        Map<String, Set<Integer>> out = new HashMap<>();
        jdbc.query("""
                SELECT DISTINCT e.parent_ticket_id, COALESCE(e.slot_index, 1) FROM ticket_refund_lines l
                  JOIN ticket_refunds r ON r.id = l.refund_id AND r.status = 'success'
                  JOIN issued_entitlements e ON e.id = l.entitlement_id
                 WHERE e.parent_ticket_id IN (:ids)
                """, new MapSqlParameterSource("ids", tickets), rs -> {
            out.computeIfAbsent(rs.getString(1), k -> new HashSet<>()).add(rs.getInt(2));
        });
        return out;
    }

    /** 某份可分配池：毛额、通路费、佣金、预估成本取快照现行值，服务费取给定值，各按份拆（与逐份分账、共用池闸同式）。 */
    private static long pool(JdbcPassPoolRepository.Snapshot s, long serviceFee, int units, int index) {
        return TicketDistributionSettlementService.share(s.barGrossCent(), units, index)
                - TicketDistributionSettlementService.share(s.routeFeeCent(), units, index)
                - TicketDistributionSettlementService.share(s.salesChannelFeeCent(), units, index)
                - TicketDistributionSettlementService.share(s.giftCostCent(), units, index)
                - TicketDistributionSettlementService.share(serviceFee, units, index);
    }

    /** 有单据的综合体在卖票那几天才查（追-74、追-75）。 */
    List<String> nonFinalDays(List<RetroDocument> docs) {
        Map<String, Set<LocalDate>> days = new TreeMap<>();
        docs.forEach(d -> days.computeIfAbsent(d.projectId(), k -> new TreeSet<>()).add(d.businessDate()));
        Set<String> out = new LinkedHashSet<>();
        days.forEach((project, set) -> set.forEach(d ->
                out.addAll(financeService.nonFinalDaysAllUnits(project, d, d, RetroGates.FINAL_CATEGORIES))));
        return new ArrayList<>(out);
    }

    /** 前面月份的单没出（追-50）；池复核由框架统一接共用闸。 */
    List<String> executeBlockers(List<RetroDocument> docs, YearMonth executionMonth) {
        Set<String> changed = new TreeSet<>();
        docs.stream().filter(d -> d.impactCent() != 0L).forEach(d -> changed.add(d.documentId()));
        if (changed.isEmpty()) {
            return List.of();
        }
        return engine.unsettledMonths(jdbc.queryForList("SELECT DISTINCT order_id FROM pass_pool_snapshots WHERE ticket_instance_id IN (:ids)",
                new MapSqlParameterSource("ids", changed), String.class), executionMonth);
    }

    /** 各池快照将增加的服务费：只取真会写差额（影响≠0）且调高的票（四类共用闸的入参）。 */
    Map<String, Long> poolIncreases(List<RetroDocument> docs) {
        Map<String, Long> out = new LinkedHashMap<>();
        docs.stream().filter(d -> d.impactCent() != 0L && d.retroFeeCent() - d.originalFeeCent() > 0L)
                .forEach(d -> out.put(d.documentId(), d.retroFeeCent() - d.originalFeeCent()));
        return out;
    }

    /** 一张票：先锁快照行，锁内重算现行服务费，另记整张票的差额（快照一概不改，追-76）；返回去向。 */
    String apply(RetroExecution exec, RetroDocument doc) {
        String ticket = doc.documentId();
        String orderId = jdbc.queryForObject("SELECT order_id FROM pass_pool_snapshots WHERE ticket_instance_id = :t FOR UPDATE",
                new MapSqlParameterSource("t", ticket), String.class);
        long current = passPools.findSnapshots(List.of(ticket)).get(ticket).asOf(Instant.MAX).serviceFeeCent();
        deltas.insert(exec, COMPONENT, "pool_snapshot", ticket, orderId, doc, doc.retroFeeCent() - current);
        return "month:" + exec.executionMonth();
    }

    /** 各家、娱乐平台公司三栏、还没入场先挂着的由月结引擎按原月新旧各算一遍得出（追-76～追-78）。 */
    void afterApply(RetroExecution exec) {
        engine.collect(exec, settlement::figures, engine.touchedMonths(exec.applicationId(), exec.round(), exec.executedAt().plusNanos(1_000L)),
                Map.of());
    }

    /** 后来整张退票的（追-17）：差额由引擎按家冲回，逐票不拆。 */
    Map<String, RetroReversed> reversed(String applicationId) {
        Map<String, RetroReversed> out = new LinkedHashMap<>();
        jdbc.query("""
                SELECT i.document_id FROM settlement_config_retro_items i
                  JOIN pass_pool_snapshots s ON s.ticket_instance_id = i.document_id AND s.status = 'void'
                 WHERE i.application_id = :app AND i.phase = 'executed' AND i.document_type = :type AND i.impact_cent <> 0
                """, new MapSqlParameterSource().addValue("app", applicationId).addValue("type", DOCUMENT_TYPE),
                rs -> {
                    out.put(rs.getString(1), new RetroReversed(0L, 0L, "已退票，差额随退票当月分账单冲回"));
                });
        return out;
    }

    private Map<String, SingleBarServiceFeeRetro.FeeVersion> configs() {
        Map<String, SingleBarServiceFeeRetro.FeeVersion> out = new HashMap<>();
        jdbc.query("SELECT id, project_id, merchant_id, ticket_type_id, fee_bps, fixed_amount_cent, monthly_cap_amount_cent FROM comprehensive_service_fee_configs",
                rs -> {
                    out.put(rs.getString(1), new SingleBarServiceFeeRetro.FeeVersion(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4),
                            rs.getInt(5), rs.getObject(6, Long.class), null));
                });
        return out;
    }
}
