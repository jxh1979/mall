package com.complex.platform.settlement;

// 文件版本：V0.01

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.LocalZone;
import com.complex.platform.finance.FinanceService;
import com.complex.platform.ticketing.InternalSettlementPriceResolver;
import com.complex.platform.ticketing.TicketCustomerPaidAt;
import com.complex.platform.ticketing.TicketingRepository;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DH 段第 395 条 E1-GC-R1、E1-GC-R3、E1-GC-R4：赠送权益预估成本（pass_gift_cost_configs）的追溯重算器。
 *
 * <p>一张通票一行（池快照，document_id＝票号实例）：付清、没整张退款的（追-73，快照 active）；卖票时刻取客人付款时间、没存的取快照写入那一刻
 * （追-70、追-71、E1C-Q3），营业日按综合体，起止日、启用时刻与勾选综合体由范围判（追-34、追-35、追-72）；细的不动、同级与更粗的照列（追-36～追-38）。
 * 每一份（人 × 次）只算已入场与没入场还能来的，作废的不列（追-16、追-86、追-133）；影响＝这几份可分配池之差（总案定按池之差，追-78、追-80）。
 * 按件计按当时发出的张数 × 可用次数 × 卖票那一刻的内部结算价（追-137、追-138、追-142）。执行只另记差额、快照一分不动（追-76）；
 * 池变负与超池由框架接共用闸 {@link PassPoolRetroGuard}（追-79、追-136；GC-Q2）。
 */
@Component
public class PassGiftCostRetroRecalculator implements SettlementConfigRetroRecalculator {

    static final String CONFIG_TYPE = "pass_gift_cost";
    static final String DOCUMENT_TYPE = "pass_pool_snapshot";
    static final String COMPONENT = "gift_cost";
    static final String FEE_LABEL = "赠送权益预估成本";
    private static final String BY_ITEM = "by_item";
    private static final String ENTRY_TYPES = "(%1$s.entitlement_type IN ('ticket', 'entry', 'admission') OR %1$s.entitlement_type LIKE 'amusement%%')";

    private final NamedParameterJdbcTemplate jdbc;
    private final BusinessDayResolver businessDays;
    private final FinanceService financeService;
    private final JdbcSettlementConfigRetroRepository repository;
    private final JdbcPassPoolRepository passPools;
    private final TicketRetroDeltas deltas;
    private final TicketRetroEngine engine;
    private final TicketDistributionSettlementService settlement;
    private final InternalSettlementPriceResolver prices;

    public PassGiftCostRetroRecalculator(NamedParameterJdbcTemplate jdbc, BusinessDayResolver businessDays, FinanceService financeService,
                                         JdbcSettlementConfigRetroRepository repository, JdbcPassPoolRepository passPools,
                                         TicketRetroDeltas deltas, TicketRetroEngine engine, TicketDistributionSettlementService settlement,
                                         InternalSettlementPriceResolver prices) {
        this.jdbc = jdbc;
        this.businessDays = businessDays;
        this.financeService = financeService;
        this.repository = repository;
        this.passPools = passPools;
        this.deltas = deltas;
        this.engine = engine;
        this.settlement = settlement;
        this.prices = prices;
    }

    @Override
    public String configType() {
        return CONFIG_TYPE;
    }

    @Override
    public String feeLabel() {
        return FEE_LABEL;
    }

    @Override
    public String poolComponent() {
        return COMPONENT;
    }

    @Override
    public List<RetroVersion> versions() {
        return jdbc.query(VERSION_SQL + " ORDER BY g.effective_from DESC, g.id",
                new MapSqlParameterSource().addValue("id", null, java.sql.Types.VARCHAR), (rs, i) -> retroVersion(rs));
    }

    /** 与执行时取版本同一条，不看是否还在生效（等批期间被替换照申请那一版，追-1）。 */
    @Override
    public RetroVersion version(String configId) {
        List<RetroVersion> rows = jdbc.query(VERSION_SQL, new MapSqlParameterSource().addValue("id", configId, java.sql.Types.VARCHAR),
                (rs, i) -> retroVersion(rs));
        return rows.isEmpty() ? null : rows.getFirst();
    }

    // ================= 列单（E1-GC-R1 三） =================

    @Override
    public List<RetroDocument> documents(RetroScope scope) {
        Map<String, Cfg> configs = configs();
        Cfg v = configs.get(scope.version().configId());
        if (v == null || scope.projectIds().isEmpty()) {
            return List.of();
        }
        Map<String, String> governing = repository.governingConfigs(DOCUMENT_TYPE);
        List<SoldTicket> candidates = new ArrayList<>();
        jdbc.query(CANDIDATE_SQL, new MapSqlParameterSource().addValue("project", v.projectId(), java.sql.Types.VARCHAR)
                .addValue("ticket_type", v.ticketTypeId(), java.sql.Types.VARCHAR).addValue("projects", scope.projectIds())
                .addValue("lo", Timestamp.from(scope.from().minusDays(1).atStartOfDay(LocalZone.ID).toInstant()))
                .addValue("hi", Timestamp.from(scope.to().plusDays(2).atStartOfDay(LocalZone.ID).toInstant())), rs -> {
            String ticket = rs.getString("ticket_instance_id");
            String projectId = rs.getString("project_id");
            Instant soldAt = rs.getTimestamp("sold_at").toInstant();
            LocalDate day = businessDays.businessDate(projectId, null, soldAt);
            if (!scope.covers(day, soldAt) || !scope.coversProject(projectId)) {
                return;
            }
            String gov = governing.getOrDefault(ticket, rs.getString("gift_cost_config_id"));
            if (rank(configs.get(gov)) > rank(v)) {
                return; // 细的不动（追-37、追-38、已-4）
            }
            candidates.add(new SoldTicket(ticket, rs.getString("order_id"), projectId, rs.getString("ticket_type_id"), soldAt, day, gov,
                    rs.getString("ticket_no"), rs.getString("ticket_name")));
        });
        List<RetroDocument> out = new ArrayList<>();
        for (int from = 0; from < candidates.size(); from += 5_000) {
            List<SoldTicket> batch = candidates.subList(from, Math.min(candidates.size(), from + 5_000));
            List<String> ids = batch.stream().map(SoldTicket::ticket).toList();
            Map<String, JdbcPassPoolRepository.Snapshot> snapshots = passPools.findSnapshots(ids);
            Map<String, Units> units = unitStates(snapshots);
            ByItem byItem = BY_ITEM.equals(v.mode()) ? new ByItem(ids) : null;
            for (SoldTicket c : batch) {
                JdbcPassPoolRepository.Snapshot s0 = snapshots.get(c.ticket()).asOf(Instant.MAX);
                Units u = units.get(c.ticket());
                if (u.entered() + u.later() == 0) {
                    continue; // 一份都没用就作废（追-16、追-133）
                }
                Cfg cur = configs.get(c.config());
                long curG = s0.giftCostCent();
                long newG = !BY_ITEM.equals(v.mode()) ? v.amountCent()
                        : cur != null && BY_ITEM.equals(cur.mode()) ? curG : byItem.cost(c);
                long current = 0L;
                long retro = 0L;
                int all = s0.slots() * s0.visits();
                for (int slot = 1; slot <= s0.slots(); slot++) {
                    for (int k = 1; k <= s0.visits(); k++) {
                        if (u.state(slot, k) == VOID) {
                            continue;
                        }
                        int index = TicketDistributionSettlementService.unitIndex(all, s0.visits(), slot, k);
                        current += pool(s0, curG, all, index);
                        retro += pool(s0, newG, all, index);
                    }
                }
                out.add(new RetroDocument(DOCUMENT_TYPE, c.ticket(), label(c, s0, u), c.day(), c.projectId(), null, null, "project",
                        c.projectId(), c.config(), originalLabel(cur), current, retro, curG, newG, false, false, List.of()));
            }
        }
        return out;
    }

    /** 只查卖票那几天、该综合体及其下全部单位（追-74、追-75；没卖票的日子不查，追-19）。 */
    @Override
    public List<String> nonFinalDays(RetroScope scope, List<RetroDocument> docs) {
        // ponytail: 逐日各查一次，段长、综合体多时慢；量大了改成一次取区间再按日筛。
        Map<String, Set<LocalDate>> days = new TreeMap<>();
        docs.forEach(d -> days.computeIfAbsent(d.projectId(), k -> new TreeSet<>()).add(d.businessDate()));
        Set<String> out = new LinkedHashSet<>();
        days.forEach((project, set) -> set.forEach(d ->
                out.addAll(financeService.nonFinalDaysAllUnits(project, d, d, RetroGates.FINAL_CATEGORIES))));
        return new ArrayList<>(out);
    }

    /** 前面月份的单没出（追-50）；池变负与超池由框架统一接共用闸（E1-GC-R4）。 */
    @Override
    public List<String> executeBlockers(RetroScope scope, List<RetroDocument> docs, YearMonth executionMonth) {
        Set<String> changed = changed(docs);
        if (changed.isEmpty()) {
            return List.of();
        }
        return engine.unsettledMonths(jdbc.queryForList("SELECT DISTINCT order_id FROM pass_pool_snapshots WHERE ticket_instance_id IN (:ids)",
                new MapSqlParameterSource("ids", changed), String.class), executionMonth);
    }

    /** 各池快照将增加的预估成本：只取真会写差额（影响≠0）且调高的票（E1-GC-R4 一）。 */
    @Override
    public Map<String, Long> poolIncreases(RetroScope scope, List<RetroDocument> docs) {
        Map<String, Long> out = new LinkedHashMap<>();
        docs.stream().filter(d -> d.impactCent() != 0L && d.retroFeeCent() - d.originalFeeCent() > 0L)
                .forEach(d -> out.put(d.documentId(), d.retroFeeCent() - d.originalFeeCent()));
        return out;
    }

    // ================= 执行（E1-GC-R1 六、七） =================

    /** 一张票：先锁快照行，另记预估成本差额（快照、池、版本号一概不改，追-76）；返回去向。 */
    @Override
    public String apply(RetroExecution exec, RetroDocument doc) {
        String ticket = doc.documentId();
        String orderId = jdbc.queryForObject("SELECT order_id FROM pass_pool_snapshots WHERE ticket_instance_id = :t FOR UPDATE",
                new MapSqlParameterSource("t", ticket), String.class);
        deltas.insert(exec, COMPONENT, "pool_snapshot", ticket, orderId, doc, doc.retroFeeCent() - doc.originalFeeCent());
        Units u = unitStates(passPools.findSnapshots(List.of(ticket))).get(ticket);
        String month = "month:" + exec.executionMonth();
        // ponytail: 每张票两三条小查询，一次上万张要几十秒且占全局执行锁；量大了改成批量取状态后一条 INSERT … SELECT。
        return u.entered() > 0 && u.later() > 0 ? month + "+later" : u.entered() > 0 ? month : "later";
    }

    /** 各家汇总、还没入场先挂着的与归娱乐平台公司三栏都由月结引擎按原月名次、原到店情况新旧各算一遍得出（追-76～追-78、追-81）。 */
    @Override
    public void afterApply(RetroExecution exec, List<RetroDocument> docs) {
        engine.collect(exec, settlement::figures, engine.touchedMonths(exec.applicationId(), exec.round(), exec.executedAt().plusNanos(1_000L)),
                Map.of());
    }

    /**
     * 后来整张退票的（追-17）：执行前入过场的写「已退票，差额随退票当月分账单冲回」，金额由引擎按家冲回、逐票不拆；从没入过场的整笔未发生补退。
     * 撤销核销后票仍有效的不标。
     */
    @Override
    public Map<String, RetroReversed> reversed(String applicationId) {
        Map<String, RetroReversed> out = new LinkedHashMap<>();
        jdbc.query("""
                SELECT i.document_id, i.impact_cent,
                       EXISTS (SELECT 1 FROM settlement_transactions st WHERE st.parent_ticket_id = i.document_id
                                  AND st.transaction_type = 'verification_settled' AND %s
                                  AND COALESCE(st.business_at, st.created_at) < a.executed_at) AS entered
                  FROM settlement_config_retro_items i
                  JOIN settlement_config_retro_applications a ON a.id = i.application_id
                  JOIN pass_pool_snapshots s ON s.ticket_instance_id = i.document_id AND s.status = 'void'
                 WHERE i.application_id = :app AND i.phase = 'executed' AND i.document_type = :type AND i.impact_cent <> 0
                """.formatted(ENTRY_TYPES.formatted("st")), new MapSqlParameterSource().addValue("app", applicationId)
                .addValue("type", DOCUMENT_TYPE), rs -> {
            out.put(rs.getString("document_id"), rs.getBoolean("entered") ? new RetroReversed(0L, 0L, "已退票，差额随退票当月分账单冲回")
                    : new RetroReversed(0L, rs.getLong("impact_cent"), null));
        });
        return out;
    }

    @Override
    public String settledNote(String applicationId, LocalDate executedOn) {
        return "（差额列入 " + RetroText.month(YearMonth.from(executedOn)) + "分账单，按付账日收付）";
    }

    // ================= 每一份的状态（E1-GC-R1 三 7） =================

    private static final int ENTERED = 1;
    private static final int LATER = 2;
    private static final int VOID = 3;

    /** 一张票各人份：已开启次数与还能不能再来；第 k 次 ≤ 已开启＝已入场，否则还能来＝没入场，否则作废。 */
    private record Units(int slots, int visits, Map<Integer, Integer> opened, Set<Integer> canCome) {
        int state(int slot, int k) {
            return k <= opened.getOrDefault(slot, 0) ? ENTERED : canCome.contains(slot) ? LATER : VOID;
        }

        int entered() {
            return count(ENTERED);
        }

        int later() {
            return count(LATER);
        }

        int count(int state) {
            int n = 0;
            for (int slot = 1; slot <= slots; slot++) {
                for (int k = 1; k <= visits; k++) {
                    n += state(slot, k) == state ? 1 : 0;
                }
            }
            return n;
        }
    }

    /**
     * 已开启＝该人份未被撤销的入场类核销所属营业日去重数（封顶次数，与 {@link TicketDistributionSettlementService} settleUnits 同口径；补发的核销不写结算事实，
     * 原来那次照追，追-131）；还能来＝该人份有一条非补偿、入场类、active、没过期、没有到期事实的权益。
     */
    private Map<String, Units> unitStates(Map<String, JdbcPassPoolRepository.Snapshot> snapshots) {
        Map<String, Set<String>> days = new HashMap<>(); // 票|人份 → 营业日
        Set<String> canCome = new HashSet<>();
        if (!snapshots.isEmpty()) {
            MapSqlParameterSource ids = new MapSqlParameterSource("ids", snapshots.keySet());
            jdbc.query("""
                    SELECT st.parent_ticket_id, COALESCE(e.slot_index, 1), st.project_id, COALESCE(st.business_at, st.created_at)
                      FROM settlement_transactions st LEFT JOIN issued_entitlements e ON e.id = st.entitlement_id
                     WHERE st.parent_ticket_id IN (:ids) AND st.transaction_type = 'verification_settled' AND st.verification_id IS NOT NULL
                       AND %s
                       AND NOT EXISTS (SELECT 1 FROM settlement_transactions r WHERE r.transaction_type = 'verification_reversed'
                                         AND r.verification_id = st.verification_id)
                    """.formatted(ENTRY_TYPES.formatted("st")), ids, rs -> {
                days.computeIfAbsent(rs.getString(1) + "|" + rs.getInt(2), k -> new HashSet<>())
                        .add(businessDays.businessDate(rs.getString(3), null, rs.getTimestamp(4).toInstant()).toString());
            });
            jdbc.query("""
                    SELECT e.parent_ticket_id, COALESCE(e.slot_index, 1) FROM issued_entitlements e
                     WHERE e.parent_ticket_id IN (:ids) AND e.compensation_item_id IS NULL AND %s
                       AND e.status = 'active' AND e.valid_to > now()
                       AND NOT EXISTS (SELECT 1 FROM settlement_transactions x WHERE x.entitlement_id = e.id
                                         AND x.transaction_type = 'unverified_expired')
                    """.formatted(ENTRY_TYPES.formatted("e")), ids, rs -> {
                canCome.add(rs.getString(1) + "|" + rs.getInt(2));
            });
        }
        Map<String, Units> out = new HashMap<>();
        snapshots.forEach((ticket, s) -> {
            Map<Integer, Integer> opened = new HashMap<>();
            Set<Integer> come = new HashSet<>();
            for (int slot = 1; slot <= s.slots(); slot++) {
                opened.put(slot, Math.min(s.visits(), days.getOrDefault(ticket + "|" + slot, Set.of()).size()));
                if (canCome.contains(ticket + "|" + slot)) {
                    come.add(slot);
                }
            }
            out.put(ticket, new Units(s.slots(), s.visits(), opened, come));
        });
        return out;
    }

    /** 某份可分配池：毛额、通路费、佣金、服务费取快照现行值，预估成本取 gift，各按份拆（与逐份分账、共用池闸同式）。 */
    private static long pool(JdbcPassPoolRepository.Snapshot s, long gift, int units, int index) {
        return TicketDistributionSettlementService.share(s.barGrossCent(), units, index)
                - TicketDistributionSettlementService.share(s.routeFeeCent(), units, index)
                - TicketDistributionSettlementService.share(s.salesChannelFeeCent(), units, index)
                - TicketDistributionSettlementService.share(gift, units, index)
                - TicketDistributionSettlementService.share(s.serviceFeeCent(), units, index);
    }

    // ================= 按件计（E1-GC-R3） =================

    /** 按件计新预估成本：这张票当时发出的各模板权益（按发出先后）× 可用次数 × 卖票那一刻的目录价；目录按条目缓存整条时间线。 */
    private final class ByItem {
        private final Map<String, Map<String, List<Integer>>> issued = new HashMap<>(); // 票 → 模板 → 各张可用次数
        private final Map<String, List<CatalogRow>> timelines = new HashMap<>();

        ByItem(List<String> tickets) {
            jdbc.query("""
                    SELECT parent_ticket_id, entitlement_template_id, total_times FROM issued_entitlements
                     WHERE parent_ticket_id IN (:ids) AND compensation_item_id IS NULL
                     ORDER BY parent_ticket_id, created_at, id
                    """, new MapSqlParameterSource("ids", tickets), rs -> {
                issued.computeIfAbsent(rs.getString(1), k -> new HashMap<>()).computeIfAbsent(rs.getString(2), k -> new ArrayList<>())
                        .add(rs.getInt(3));
            });
        }

        long cost(SoldTicket c) {
            Map<String, Deque<Integer>> queues = new HashMap<>();
            issued.getOrDefault(c.ticket(), Map.of()).forEach((template, times) -> queues.put(template, new ArrayDeque<>(times)));
            return prices.byItemGiftCostCent(c.ticketTypeId(), binding -> {
                Deque<Integer> queue = queues.getOrDefault(binding.entitlementTemplateId(), new ArrayDeque<>());
                long n = 0L;
                for (int i = 0; i < binding.quantity() * Math.max(1, binding.numPeople()) && !queue.isEmpty(); i++) {
                    n += queue.poll(); // 一张能用 3 次的赠饮计 3 杯（追-142）
                }
                return n;
            }, code -> priceAt(code, c.soldAt()));
        }

        /** 卖票那一刻的目录价：启用不晚于该刻、且那时还没停用（停用行的 updated_at 即停用那一刻）。 */
        private Optional<TicketingRepository.CatalogPriceRef> priceAt(String code, Instant at) {
            return timelines.computeIfAbsent(code, k -> jdbc.query("""
                    SELECT id, merchant_id, price_cent, status, activated_at, updated_at FROM internal_price_catalog
                     WHERE item_code = :code AND is_draft = FALSE AND status IN ('active', 'inactive')
                     ORDER BY activated_at DESC NULLS LAST, id DESC
                    """, new MapSqlParameterSource("code", k), (rs, i) -> new CatalogRow(new TicketingRepository.CatalogPriceRef(
                    rs.getString("merchant_id"), rs.getLong("price_cent"), rs.getString("id")), "active".equals(rs.getString("status")),
                    instant(rs.getTimestamp("activated_at")), instant(rs.getTimestamp("updated_at")))))
                    .stream().filter(r -> (r.activatedAt() == null || !r.activatedAt().isAfter(at)) && (r.active() || r.updatedAt().isAfter(at)))
                    .map(CatalogRow::ref).findFirst();
        }
    }

    private record CatalogRow(TicketingRepository.CatalogPriceRef ref, boolean active, Instant activatedAt, Instant updatedAt) {
    }

    private static Instant instant(Timestamp t) {
        return t == null ? null : t.toInstant();
    }

    // ================= 版本与文字 =================

    private record SoldTicket(String ticket, String orderId, String projectId, String ticketTypeId, Instant soldAt, LocalDate day, String config,
                             String ticketNo, String ticketName) {
    }

    private record Cfg(String id, String projectId, String ticketTypeId, String mode, long amountCent, LocalDate effectiveFrom) {
    }

    /** 粗细：项目 2 ＋ 票种 1，与 {@link JdbcSettlementBillRepository#findPassGiftCostConfig} 的排序同义。 */
    private static int rank(Cfg c) {
        return c == null ? 0 : (c.projectId() != null ? 2 : 0) + (c.ticketTypeId() != null ? 1 : 0);
    }

    private Map<String, Cfg> configs() {
        Map<String, Cfg> out = new HashMap<>();
        jdbc.query("SELECT id, project_id, ticket_type_id, prededuct_mode, ticket_gift_amount_cent, effective_from FROM pass_gift_cost_configs",
                rs -> {
                    out.put(rs.getString(1), new Cfg(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4), rs.getLong(5),
                            rs.getObject(6, LocalDate.class)));
                });
        return out;
    }

    /** 「30.00 元／张（2026 年 10 月 1 日起）」「0.00 元／张（出厂默认）」「按件计（…起）」。 */
    private static String originalLabel(Cfg c) {
        if (c == null) {
            return "原来没配";
        }
        return value(c.mode(), c.amountCent()) + "（" + (c.effectiveFrom() == null ? "出厂默认" : RetroText.date(c.effectiveFrom()) + "起") + "）";
    }

    private static String value(String mode, long amountCent) {
        return BY_ITEM.equals(mode) ? "按件计" : RetroText.money(amountCent) + "／张";
    }

    /** 「豪华通票 · 票号 T1764 · 已入场」；多人票、多次票写各份情况，没来、作废的只写数目。 */
    private static String label(SoldTicket c, JdbcPassPoolRepository.Snapshot s, Units u) {
        int entered = u.entered();
        int later = u.later();
        int gone = s.slots() * s.visits() - entered - later;
        String state;
        if (s.slots() == 1 && s.visits() == 1) {
            state = entered > 0 ? "已入场" : "没入场";
        } else if (s.visits() == 1) {
            state = s.slots() + " 人票：" + parts(entered, "人已入场", later, "人没入场", gone, "人没来");
        } else if (s.slots() == 1) {
            state = s.visits() + " 次票：" + parts(entered, "次已入场", later, "次没入场", gone, "次没用");
        } else {
            state = s.slots() + " 人×" + s.visits() + " 次，共 " + s.slots() * s.visits() + " 份：" + parts(entered, "份已入场", later, "份没入场",
                    gone, "份作废");
        }
        return (c.ticketName() == null || c.ticketName().isBlank() ? "通票" : c.ticketName()) + " · 票号 " + c.ticketNo() + " · " + state;
    }

    private static String parts(int a, String aText, int b, String bText, int c, String cText) {
        List<String> out = new ArrayList<>();
        if (a > 0) {
            out.add(a + " " + aText);
        }
        if (b > 0) {
            out.add(b + " " + bText);
        }
        if (c > 0) {
            out.add(c + " " + cText);
        }
        return String.join("、", out);
    }

    private static Set<String> changed(List<RetroDocument> docs) {
        Set<String> out = new TreeSet<>();
        docs.stream().filter(d -> d.impactCent() != 0L).forEach(d -> out.add(d.documentId()));
        return out;
    }

    /** 「赠送权益预估成本：长沙综合体 · 豪华通票 · 按票计每张 59.00 元」，没有综合体写「全平台默认」、没有票种写「全部票种通用」（已-15、追-12）。 */
    private static RetroVersion retroVersion(java.sql.ResultSet rs) throws java.sql.SQLException {
        String mode = rs.getString("prededuct_mode");
        long amount = rs.getLong("ticket_gift_amount_cent");
        String project = rs.getString("project_id");
        String type = rs.getString("ticket_type_id");
        Timestamp activated = rs.getTimestamp("activated_at");
        String summary = FEE_LABEL + "：" + (project == null ? "全平台默认" : rs.getString("project_name")) + " · "
                + (type == null ? "全部票种通用" : rs.getString("ticket_name")) + " · "
                + (BY_ITEM.equals(mode) ? "按件计" : "按票计每张 " + RetroText.money(amount));
        return new RetroVersion(CONFIG_TYPE, rs.getString("id"), summary, rs.getObject("effective_from", LocalDate.class), instant(activated),
                project, null, "inactive".equals(rs.getString("status")), value(mode, amount));
    }

    private static final String VERSION_SQL = """
            SELECT g.id, g.project_id, p.name AS project_name, g.ticket_type_id, tt.ticket_name, g.prededuct_mode, g.ticket_gift_amount_cent,
                   g.effective_from, g.activated_at, g.status
              FROM pass_gift_cost_configs g
              LEFT JOIN projects p ON p.id = g.project_id
              LEFT JOIN ticket_types tt ON tt.id = g.ticket_type_id
             WHERE g.is_draft = FALSE AND g.status IN ('active', 'inactive') AND g.effective_from IS NOT NULL
               AND (CAST(:id AS VARCHAR) IS NULL OR g.id = :id)
            """;

    private static final String SOLD_AT = TicketCustomerPaidAt.SQL.formatted("o", "s.created_at");

    /** 付清、没整张退款的通票（快照 active，追-73、追-15）；不含酒吧入场的票与单店票没有快照，天然不在内（追-132）。 */
    private static final String CANDIDATE_SQL = """
            SELECT s.ticket_instance_id, s.order_id, s.project_id, s.ticket_type_id, s.gift_cost_config_id, %1$s AS sold_at,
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
}
