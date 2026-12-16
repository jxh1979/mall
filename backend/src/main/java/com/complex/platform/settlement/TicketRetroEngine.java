package com.complex.platform.settlement;

// 文件版本：V0.02

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.Hashing;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroExecution;
import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroParties;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collection;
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
 * 第十八批 DH 段第 395 条 E1-R10：票务固化额追溯的月结引擎——原月不动，差额列在执行月的单上单列一行；本窗撤销引起的追溯冲回另列一行；
 * 按申请分开、按原月拆数（追-49、追-50、追-51、追-52、追-55、追-77）；归娱乐平台公司的三栏与超池、自收、各项收入成本各有一行（追-81、追-84、追-85）。
 *
 * <p>口径：V(m; rv, rt)＝figures(m, 撤销截止 rv, 追溯截止 rt)；一份申请一轮 k 的差 D_k(m, rv)＝V(m; rv, E_k＋1 微秒) − V(m; rv, E_k)。
 * figures 由 {@link TicketDistributionSettlementService#figures} 传入，本类不反向依赖它。执行之后才核销、才入场的份两边相同，差恒 0。
 */
@Component
public class TicketRetroEngine {

    /** 过账要挂往来的四类（其余只留痕）。 */
    static final Set<String> POSTED_KINDS = Set.of("exclusive", "pooled", "inter_entity", "unverified");

    @FunctionalInterface
    interface FiguresFn {
        MonthFigures apply(String projectId, YearMonth month, Instant recoveryCutoff, Instant retroCutoff);
    }

    /**
     * 一个月按某截止重算出的数：merchants＝「商户|exclusive 或 pooled」→ 实拿；interEntity、incomeRest、costChannel 按业态；
     * formatEntity＝业态份额行受益主体；attributedEntityId＝通票归属主体（娱乐平台公司）。
     */
    record MonthFigures(Map<String, Long> merchants, Map<String, Long> interEntity, Map<String, Long> incomeRest,
                        Map<String, Long> costChannel, long serviceFee, long giftCost, Map<String, Long> giftCostByConfig,
                        long deduction, long undistributed, long residual, long overflow, Map<String, String> formatEntity,
                        String attributedEntityId, String feeEntityId, String giftEntityId) {
    }

    /** 一份申请一轮在一个原月的前后两份数（预估成本组据 giftCostByConfig 之差补预扣实付表）。 */
    record AppMonthDiff(String applicationId, int round, YearMonth month, MonthFigures before, MonthFigures after) {
    }

    /** 某月的分账单：本综合体的项目单优先，否则平台单（projectId 空）。 */
    record BillScope(String billId, String projectId) {
    }

    /** 一个原月要按哪个口径重算（项目单＝该综合体；平台单＝空）。 */
    record ProjectMonth(String projectId, YearMonth month) {
    }

    /** 本单一行追溯行。 */
    public record RetroLine(String id, String billId, String applicationId, String lineType, String kind, String merchantId,
                     String businessFormat, String entityId, long amountCent, String status, String arApItemId, List<String> months,
                     String merchantProjectId) {
    }

    /** 别的单回头改到本单（原月）的一笔：哪份申请、执行在哪张单、哪月、哪类、金额（该原月那部分）。 */
    public record RetroOnOriginal(String applicationId, String billId, String billMonth, String lineType, String kind, String merchantId,
                           String businessFormat, long amountCent) {
    }

    private record Round(String applicationId, int round, Instant executedAt) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final BusinessDayResolver businessDays;
    private final JdbcSettlementBillRepository bills;
    private final RevenueStreamAttributionRepository attribution;

    public TicketRetroEngine(NamedParameterJdbcTemplate jdbc, BusinessDayResolver businessDays, JdbcSettlementBillRepository bills,
                             RevenueStreamAttributionRepository attribution) {
        this.jdbc = jdbc;
        this.businessDays = businessDays;
        this.bills = bills;
        this.attribution = attribution;
    }

    /** 某综合体某月的分账单：项目单、平台单任一有就算有（照 SettlementReversedConsumer 的认法；生产月结只出平台单）。 */
    BillScope billScope(String projectId, YearMonth month) {
        return jdbc.query("""
                SELECT id, project_id FROM settlement_bills
                 WHERE period_start = :ps AND (project_id = :p OR project_id IS NULL)
                 ORDER BY project_id NULLS LAST, id LIMIT 1
                """, new MapSqlParameterSource().addValue("ps", java.sql.Date.valueOf(month.atDay(1))).addValue("p", projectId),
                (rs, i) -> new BillScope(rs.getString(1), rs.getString(2))).stream().findFirst().orElse(null);
    }

    /** 本申请本轮差额所涉订单在 cutoff 前已落账的核销所属原月（按营业日），各带重算口径（追-50、E1-R10 五）。 */
    List<ProjectMonth> touchedMonths(String applicationId, int round, Instant cutoff) {
        Set<ProjectMonth> out = new LinkedHashSet<>();
        factMonths(applicationId, round, cutoff, null).forEach((month, projects) -> projects.forEach(p -> {
            BillScope scope = billScope(p, month);
            out.add(new ProjectMonth(scope == null ? p : scope.projectId(), month));
        }));
        return new ArrayList<>(out);
    }

    /** 这些订单的核销、到期落在执行月之前、而那个月还没有分账单（项目单与平台单都没有）的月份，每月一句（E1-R4 ②，追-50）。 */
    List<String> unsettledMonths(Collection<String> orderIds, YearMonth executionMonth) {
        if (orderIds.isEmpty()) {
            return List.of();
        }
        TreeSet<YearMonth> missing = new TreeSet<>();
        jdbc.query("""
                SELECT DISTINCT st.project_id, COALESCE(st.business_at, st.created_at) FROM settlement_transactions st
                 WHERE st.order_id IN (:orders) AND st.transaction_type IN ('verification_settled', 'unverified_expired')
                """, new MapSqlParameterSource("orders", orderIds), rs -> {
            String project = rs.getString(1);
            YearMonth month = monthOf(project, rs.getTimestamp(2).toInstant());
            if (month.isBefore(executionMonth) && billScope(project, month) == null) {
                missing.add(month);
            }
        });
        return missing.stream().map(m -> RetroText.month(m) + "的分账单还没出，请先标齐最终、把它出了再批").toList();
    }

    /**
     * 本单追溯行幂等重写（E1-R10 二、三）：先清本单未过账与留痕行，再按本窗 [S,T) 内执行的每份申请每轮写差额行、按本窗撤销写冲回行、
     * 按本窗执行的到期事实差额写到期行。返回本窗内执行的各份各原月前后两份数。
     */
    List<AppMonthDiff> replaceLines(String billId, String projectId, YearMonth month, Instant[] window, FiguresFn fn) {
        jdbc.update("DELETE FROM settlement_bill_retro_lines WHERE bill_id = :b AND status IN ('draft', 'memo')",
                new MapSqlParameterSource("b", billId));
        Instant s = window[0];
        Instant t = window[1];
        List<Round> rounds = rounds(projectId, t);
        if (rounds.isEmpty()) {
            return List.of();
        }
        Lines lines = new Lines();
        List<AppMonthDiff> diffs = new ArrayList<>();
        for (Round k : rounds) {
            if (k.executedAt().isBefore(s)) {
                continue;
            }
            Instant e1 = k.executedAt().plusNanos(1_000L);
            for (YearMonth m : factMonths(k.applicationId(), k.round(), k.executedAt(), projectId).keySet()) {
                if (m.isAfter(month)) {
                    continue;
                }
                Instant rv = m.equals(month) ? t : k.executedAt();
                MonthFigures before = fn.apply(projectId, m, rv, k.executedAt());
                MonthFigures after = fn.apply(projectId, m, rv, e1);
                String original = m.equals(month) ? billId : originalBill(projectId, m);
                lines.addDiff(k.applicationId(), "adjust", m, original, after, before, 1L);
                diffs.add(new AppMonthDiff(k.applicationId(), k.round(), m, before, after));
            }
        }
        // 冲回：本窗被撤销核销所属原月，对每份已执行 k 取 D_k(m, T) − D_k(m, max(S, E_k))（追-55）。
        TreeSet<YearMonth> reversed = new TreeSet<>();
        String dayProject = projectId != null ? projectId : businessDays.soleProject();
        for (Instant at : bills.findRecoveredOriginalTimes(projectId, s, t)) {
            reversed.add(YearMonth.from(businessDays.businessDate(dayProject, null, at)));
        }
        for (YearMonth m : reversed) {
            String original = originalBill(projectId, m);
            for (Round k : rounds) {
                if (!factMonths(k.applicationId(), k.round(), t, projectId).containsKey(m)) {
                    continue;
                }
                Instant e1 = k.executedAt().plusNanos(1_000L);
                Instant lo = k.executedAt().isAfter(s) ? k.executedAt() : s;
                MonthFigures tAfter = fn.apply(projectId, m, t, e1);
                MonthFigures tBefore = fn.apply(projectId, m, t, k.executedAt());
                MonthFigures loAfter = fn.apply(projectId, m, lo, e1);
                MonthFigures loBefore = fn.apply(projectId, m, lo, k.executedAt());
                lines.addDiff(k.applicationId(), "reversal", m, original, tAfter, tBefore, 1L);
                lines.addDiff(k.applicationId(), "reversal", m, original, loAfter, loBefore, -1L);
                // 第十八批 DH 段第 395 条 E1-GC-R2 三（已-9）：冲回带出的预估成本差额也交预扣实付表，两段相减＝D_k(T) − D_k(lo)。
                diffs.add(new AppMonthDiff(k.applicationId(), k.round(), m, tBefore, tAfter));
                diffs.add(new AppMonthDiff(k.applicationId(), k.round(), m, loAfter, loBefore));
            }
        }
        unverified(projectId, s, t, null, 0).forEach(u -> lines.add(u.applicationId(), "adjust", u.kind(), null, u.format(), u.entity(),
                u.month(), originalBill(projectId, u.month()), u.amount()));
        lines.write(billId);
        return diffs;
    }

    /**
     * 执行（或预览）事务里刚写完差额后按家写各家汇总（E1-R10 四，追-45）：各家、各公司实拿之差进 paid；三栏、超池（incentive_subsidy）与自收进 self，
     * 主管公司就是娱乐平台公司的「其他」已核销份额之差也进 self（第十八批 DT 段 504-R3，JDT-05）；
     * pending＝本轮目标增量 − paid − self（付了没入场、以后按登记比例分的那部分）：单店票挂该酒吧（pendingByBar：酒吧 → 该店单店票本轮
     * 没落到事实上的份），其余通票一笔「客人还没入场」。
     */
    void collect(RetroExecution exec, FiguresFn fn, Collection<ProjectMonth> months, Map<String, Long> pendingByBar) {
        RetroParties parties = exec.parties();
        Instant e = exec.executedAt();
        Instant e1 = e.plusNanos(1_000L);
        long paid = 0L;
        long self = 0L;
        for (ProjectMonth pm : months) {
            MonthFigures before = fn.apply(pm.projectId(), pm.month(), e, e);
            MonthFigures after = fn.apply(pm.projectId(), pm.month(), e, e1);
            for (String key : union(after.merchants(), before.merchants())) {
                long d = after.merchants().getOrDefault(key, 0L) - before.merchants().getOrDefault(key, 0L);
                String[] parts = key.split("\\|", 2);
                parties.add("paid", "merchant", parts[0], parts[1], d);
                paid += d;
            }
            for (String f : union(after.interEntity(), before.interEntity())) {
                long d = after.interEntity().getOrDefault(f, 0L) - before.interEntity().getOrDefault(f, 0L);
                parties.add("paid", "entity", after.formatEntity().get(f), "inter_entity", d);
                paid += d;
                if (TicketDistributionSettlementService.selfOther(f, after.attributedEntityId())) {
                    // 第十八批 DT 段 504-R3（18DT 控制席判定第 5 点「主管公司就是娱乐平台公司时份额照记在娱乐平台公司名下、不挂往来」，JDT-05；
                    //   ENUM:32；追-45）：这份域间份额恒 0，客人已核销入场，净份额之差（incomeRest − costChannel）归娱乐平台公司自己，不落「客人还没入场」。
                    long own = after.incomeRest().getOrDefault(f, 0L) - after.costChannel().getOrDefault(f, 0L)
                            - before.incomeRest().getOrDefault(f, 0L) + before.costChannel().getOrDefault(f, 0L);
                    parties.add("self", "entity", after.attributedEntityId(), "inter_entity", own);
                    self += own;
                }
            }
            long selfPooled = (after.deduction() - before.deduction()) + (after.undistributed() - before.undistributed())
                    + (after.residual() - before.residual());
            parties.add("self", "entity", after.attributedEntityId(), "pooled", selfPooled);
            long overflow = -(after.overflow() - before.overflow());
            parties.add("self", "entity", after.attributedEntityId(), "incentive_subsidy", overflow);
            self += selfPooled + overflow;
        }
        for (Unverified u : unverified(null, null, null, exec.applicationId(), exec.round())) {
            if ("unverified".equals(u.kind())) {
                parties.add("paid", "entity", u.entity(), "unverified", u.amount());
                paid += u.amount();
            } else if ("self_collected".equals(u.kind())) {
                parties.add("self", "entity", u.entity(), "unverified", u.amount());
                self += u.amount();
            }
        }
        long target = exec.targets().values().stream().mapToLong(Long::longValue).sum() - exec.priorTargetCent();
        long bars = 0L;
        for (Map.Entry<String, Long> bar : pendingByBar.entrySet()) {
            parties.add("pending", "merchant", bar.getKey(), "exclusive", bar.getValue());
            bars += bar.getValue();
        }
        parties.add("pending", "none", "", "pooled", target - paid - self - bars);
    }

    /** 本单未过账、要挂往来的追溯行（过账用）。 */
    List<RetroLine> draftLines(String billId) {
        return lines("rl.bill_id = :b AND rl.status = 'draft'", new MapSqlParameterSource("b", billId));
    }

    /** 本单全部追溯行（审阅用）。 */
    List<RetroLine> lines(String billId) {
        return lines("rl.bill_id = :b", new MapSqlParameterSource("b", billId));
    }

    /** 别的单里回头改到本单（作为原月）的追溯行，按原月那部分金额（追-68）；只取过账四类，与单头「追溯调整」同口径，只留痕的不回。 */
    List<RetroOnOriginal> onOriginalBill(String billId) {
        return jdbc.query("""
                SELECT rl.application_id, rl.bill_id, to_char(b.period_start, 'YYYY-MM') AS bill_month, rl.line_type, rl.kind,
                       rl.merchant_id, rl.business_format, mo.amount_cent
                  FROM settlement_bill_retro_line_months mo
                  JOIN settlement_bill_retro_lines rl ON rl.id = mo.line_id
                  JOIN settlement_bills b ON b.id = rl.bill_id
                 WHERE mo.original_bill_id = :b AND rl.bill_id <> :b AND rl.kind IN (:kinds)
                 ORDER BY b.period_start, rl.application_id, rl.kind, rl.merchant_id, rl.business_format
                """, new MapSqlParameterSource("b", billId).addValue("kinds", POSTED_KINDS), (rs, i) -> new RetroOnOriginal(rs.getString(1), rs.getString(2),
                rs.getString(3), rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getLong(8)));
    }

    /** 申请的费种中文名（「支付通路费」等），款项名用。 */
    String feeLabel(String applicationId) {
        return jdbc.queryForObject("SELECT fee_label FROM settlement_config_retro_applications WHERE id = :id",
                new MapSqlParameterSource("id", applicationId), String.class);
    }

    void markPosted(String lineId, String arApItemId) {
        jdbc.update("UPDATE settlement_bill_retro_lines SET status = 'posted', ar_ap_item_id = :item WHERE id = :id AND status = 'draft'",
                new MapSqlParameterSource().addValue("id", lineId).addValue("item", arApItemId));
    }

    /** 冲回行所冲的：同申请、同类、同家（同业态、同受益主体——第十八批 DT 段 504-R3，「其他」两家主管公司各冲各的）已过账、方向相反的差额行挂的往来。 */
    String reversedItem(RetroLine reversal) {
        return jdbc.queryForList("""
                SELECT ar_ap_item_id FROM settlement_bill_retro_lines
                 WHERE application_id = :app AND kind = :kind AND line_type = 'adjust' AND status = 'posted'
                   AND COALESCE(merchant_id, '') = COALESCE(:merchant, '') AND COALESCE(business_format, '') = COALESCE(:format, '')
                   AND COALESCE(entity_id, '') = COALESCE(:entity, '')
                   AND sign(amount_cent) = :sign
                 ORDER BY id LIMIT 1
                """, new MapSqlParameterSource().addValue("app", reversal.applicationId()).addValue("kind", reversal.kind())
                .addValue("merchant", reversal.merchantId()).addValue("format", reversal.businessFormat()).addValue("entity", reversal.entityId())
                .addValue("sign", reversal.amountCent() > 0 ? -1 : 1), String.class).stream().findFirst().orElse(null);
    }

    // ───────────────────────────── 内部 ─────────────────────────────

    private List<RetroLine> lines(String where, MapSqlParameterSource params) {
        Map<String, List<String>> months = new java.util.HashMap<>();
        jdbc.query("SELECT mo.line_id, to_char(mo.original_month, 'YYYY-MM') FROM settlement_bill_retro_line_months mo"
                + " JOIN settlement_bill_retro_lines rl ON rl.id = mo.line_id WHERE " + where + " ORDER BY mo.original_month", params,
                rs -> {
                    months.computeIfAbsent(rs.getString(1), k -> new ArrayList<>()).add(rs.getString(2));
                });
        return jdbc.query("SELECT rl.*, mp.project_id AS merchant_project_id FROM settlement_bill_retro_lines rl"
                + " LEFT JOIN merchants mp ON mp.id = rl.merchant_id WHERE " + where
                + " ORDER BY rl.line_type, rl.application_id, rl.kind, rl.merchant_id, rl.business_format, rl.amount_cent", params,
                (rs, i) -> new RetroLine(rs.getString("id"), rs.getString("bill_id"), rs.getString("application_id"),
                        rs.getString("line_type"), rs.getString("kind"), rs.getString("merchant_id"), rs.getString("business_format"),
                        rs.getString("entity_id"), rs.getLong("amount_cent"), rs.getString("status"), rs.getString("ar_ap_item_id"),
                        months.getOrDefault(rs.getString("id"), List.of()), rs.getString("merchant_project_id")));
    }

    /** 截止前执行过的各份申请各轮（只认差额行，不读申请状态与明细），本综合体单只取本综合体订单的。 */
    private List<Round> rounds(String projectId, Instant cutoff) {
        return jdbc.query("""
                SELECT rd.application_id, rd.round_no, MIN(rd.executed_at) FROM ticket_retro_deltas rd
                 WHERE rd.executed_at < :t
                   AND (:p::text IS NULL OR EXISTS (SELECT 1 FROM ticket_orders o WHERE o.id = rd.order_id AND o.project_id = :p))
                 GROUP BY 1, 2 ORDER BY 3, 1, 2
                """, new MapSqlParameterSource().addValue("t", Timestamp.from(cutoff)).addValue("p", projectId),
                (rs, i) -> new Round(rs.getString(1), rs.getInt(2), rs.getTimestamp(3).toInstant()));
    }

    /** 本申请本轮差额所涉订单在 cutoff 前已落账的核销所属原月 → 所在综合体。 */
    private Map<YearMonth, Set<String>> factMonths(String applicationId, int round, Instant cutoff, String projectId) {
        Map<YearMonth, Set<String>> out = new TreeMap<>();
        jdbc.query("""
                SELECT DISTINCT st.project_id, COALESCE(st.business_at, st.created_at) FROM settlement_transactions st
                 WHERE st.order_id IN (SELECT rd.order_id FROM ticket_retro_deltas rd WHERE rd.application_id = :app AND rd.round_no = :round)
                   AND st.transaction_type = 'verification_settled'
                   AND COALESCE(st.business_at, st.created_at) < :cutoff
                   AND (:p::text IS NULL OR st.project_id = :p)
                """, new MapSqlParameterSource().addValue("app", applicationId).addValue("round", round)
                .addValue("cutoff", Timestamp.from(cutoff)).addValue("p", projectId), rs -> {
            String project = rs.getString(1);
            out.computeIfAbsent(monthOf(project, rs.getTimestamp(2).toInstant()), k -> new TreeSet<>())
                    .add(project == null ? "" : project);
        });
        return out;
    }

    private record Unverified(String applicationId, String kind, String format, String entity, YearMonth month, long amount) {
    }

    /**
     * 到期未核销事实的差额（追-84、追-85）：−Σ差额按业态归行——游乐、传媒（非自收）、餐饮、零售记 unverified 归该到期事实的受益主体；
     * 自收的与酒吧票到期归娱乐平台公司自己的记 self_collected（只改收入、不挂往来）；第十八批 DT 段 504-R3（追-83「差额跟正款走」；规矩 18）：「其他」按
     * 到期作业固化的主管公司分行记 unverified，主管公司就是该综合体通票收款主体的记 self_collected。
     * 给窗口即取窗内执行的（结算单）；给申请即取该申请该轮的（各家汇总）。
     */
    private List<Unverified> unverified(String projectId, Instant s, Instant t, String applicationId, int round) {
        String format = "COALESCE(m.merchant_type, 'bar')";
        Map<String, String> attributed = new java.util.HashMap<>();
        return jdbc.query("""
                SELECT rd.application_id, %1$s AS fmt,
                       (%1$s IN ('amusement', 'media') AND %2$s) AS own,
                       st.beneficiary_entity_id, st.project_id, COALESCE(st.business_at, st.created_at) AS at, -rd.delta_cent AS amount
                  FROM ticket_retro_deltas rd
                  JOIN settlement_transactions st ON st.id = rd.target_id AND st.transaction_type = 'unverified_expired'
                  LEFT JOIN merchants m ON m.id = st.merchant_id
                 WHERE rd.target_type = 'settlement_fact' AND rd.component IN ('route_fee', 'sales_fee')
                   AND (CAST(:s AS timestamptz) IS NULL OR rd.executed_at >= :s)
                   AND (CAST(:t AS timestamptz) IS NULL OR rd.executed_at < :t)
                   AND (:app::text IS NULL OR (rd.application_id = :app AND rd.round_no = :round))
                   AND (:p::text IS NULL OR st.project_id = :p)
                 ORDER BY rd.application_id, at, st.id
                """.formatted(format, JdbcSettlementBillRepository.OWN_COLLECTED.formatted("st", format)),
                new MapSqlParameterSource().addValue("s", s == null ? null : Timestamp.from(s), java.sql.Types.TIMESTAMP)
                        .addValue("t", t == null ? null : Timestamp.from(t), java.sql.Types.TIMESTAMP)
                        .addValue("app", applicationId).addValue("round", round).addValue("p", projectId),
                (rs, i) -> {
                    String fmt = rs.getString("fmt");
                    boolean own = rs.getBoolean("own");
                    String entity = rs.getString("beneficiary_entity_id");
                    String kind = "bar".equals(fmt) || own ? "self_collected"
                            : Set.of("amusement", "media", "catering", "retail").contains(fmt) ? "unverified" : "income_rest";
                    if (TicketDistributionSettlementService.FORMAT_OTHER.equals(fmt)) {
                        String project = rs.getString("project_id");
                        String platform = attributed.computeIfAbsent(String.valueOf(project), p -> attribution.resolveManagementEntity(project,
                                TicketDistributionSettlementService.REVENUE_STREAM_ALL_PASS_TICKET));
                        kind = entity != null && entity.equals(platform) ? "self_collected" : "unverified";
                        fmt = fmt + "|" + (entity == null ? "" : entity);
                    }
                    return new Unverified(rs.getString(1), kind, fmt, entity,
                            monthOf(rs.getString("project_id"), rs.getTimestamp("at").toInstant()), rs.getLong("amount"));
                });
    }

    private YearMonth monthOf(String projectId, Instant at) {
        return YearMonth.from(businessDays.businessDate(projectId != null ? projectId : businessDays.soleProject(), null, at));
    }

    private String originalBill(String projectId, YearMonth month) {
        BillScope scope = billScope(projectId, month);
        return scope == null ? null : scope.billId();
    }

    private static Set<String> union(Map<String, Long> a, Map<String, Long> b) {
        Set<String> keys = new LinkedHashSet<>(a.keySet());
        keys.addAll(b.keySet());
        return keys;
    }

    /** 按（申请, 行类, 类别, 商户, 业态）→ 原月累计；写时按正负各成一行（补一条、退一条，追-52）。业态为份额键（「其他」带主管公司，504-R3），落库剥回业态。 */
    private final class Lines {
        private final Map<List<String>, Map<YearMonth, Long>> amounts = new LinkedHashMap<>();
        private final Map<List<String>, String> entities = new LinkedHashMap<>();
        private final Map<YearMonth, String> originals = new TreeMap<>();

        void add(String app, String lineType, String kind, String merchant, String format, String entity, YearMonth month,
                 String originalBill, long amount) {
            if (amount == 0L) {
                return;
            }
            List<String> key = java.util.Arrays.asList(app, lineType, kind, merchant, format);
            amounts.computeIfAbsent(key, k -> new TreeMap<>()).merge(month, amount, Long::sum);
            if (entity != null) {
                entities.putIfAbsent(key, entity);
            }
            if (originalBill != null) {
                originals.putIfAbsent(month, originalBill);
            }
        }

        /** factor ×（plus − minus）逐项累加。 */
        void addDiff(String app, String lineType, YearMonth m, String original, MonthFigures plus, MonthFigures minus, long factor) {
            for (String key : union(plus.merchants(), minus.merchants())) {
                String[] parts = key.split("\\|", 2);
                add(app, lineType, parts[1], parts[0], null, plus.attributedEntityId(), m, original,
                        factor * (plus.merchants().getOrDefault(key, 0L) - minus.merchants().getOrDefault(key, 0L)));
            }
            byFormat(app, lineType, "inter_entity", m, original, plus.interEntity(), minus.interEntity(), plus, factor);
            byFormat(app, lineType, "income_rest", m, original, plus.incomeRest(), minus.incomeRest(), plus, factor);
            byFormat(app, lineType, "cost_channel", m, original, plus.costChannel(), minus.costChannel(), plus, factor);
            add(app, lineType, "income_service_fee", null, null, plus.feeEntityId(), m, original,
                    factor * (plus.serviceFee() - minus.serviceFee()));
            add(app, lineType, "income_gift", null, null, plus.giftEntityId(), m, original, factor * (plus.giftCost() - minus.giftCost()));
            add(app, lineType, "self_deduction", null, null, plus.attributedEntityId(), m, original,
                    factor * (plus.deduction() - minus.deduction()));
            add(app, lineType, "self_undistributed", null, null, plus.attributedEntityId(), m, original,
                    factor * (plus.undistributed() - minus.undistributed()));
            add(app, lineType, "self_rounding", null, null, plus.attributedEntityId(), m, original,
                    factor * (plus.residual() - minus.residual()));
            // 超池额变大＝娱乐平台公司多贴（追-78、2026-12-02 超池「贴的钱由娱乐平台公司出」）：记负。
            add(app, lineType, "self_overflow", null, null, plus.attributedEntityId(), m, original,
                    -factor * (plus.overflow() - minus.overflow()));
        }

        private void byFormat(String app, String lineType, String kind, YearMonth m, String original, Map<String, Long> plus,
                              Map<String, Long> minus, MonthFigures figures, long factor) {
            for (String f : union(plus, minus)) {
                add(app, lineType, kind, null, f, figures.formatEntity().get(f), m, original,
                        factor * (plus.getOrDefault(f, 0L) - minus.getOrDefault(f, 0L)));
            }
        }

        void write(String billId) {
            amounts.forEach((key, byMonth) -> {
                for (long sign : new long[] {1L, -1L}) {
                    Map<YearMonth, Long> part = new TreeMap<>();
                    byMonth.forEach((m, a) -> {
                        if (Long.signum(a) == sign) {
                            part.put(m, a);
                        }
                    });
                    if (part.isEmpty()) {
                        continue;
                    }
                    long total = part.values().stream().mapToLong(Long::longValue).sum();
                    String id = "sbrl_" + Hashing.idempotencyCode(billId + "|" + String.join("|", key.stream()
                            .map(v -> v == null ? "" : v).toList()) + "|" + sign);
                    jdbc.update("""
                            INSERT INTO settlement_bill_retro_lines (id, bill_id, application_id, line_type, kind, merchant_id, business_format,
                                entity_id, amount_cent, status)
                            VALUES (:id, :bill, :app, :type, :kind, :merchant, :format, :entity, :amount, :status)
                            """, new MapSqlParameterSource().addValue("id", id).addValue("bill", billId).addValue("app", key.get(0))
                            .addValue("type", key.get(1)).addValue("kind", key.get(2)).addValue("merchant", key.get(3))
                            .addValue("format", TicketDistributionSettlementService.formatOf(key.get(4))).addValue("entity", entities.get(key))
                            .addValue("amount", total)
                            .addValue("status", POSTED_KINDS.contains(key.get(2)) ? "draft" : "memo"));
                    part.forEach((m, a) -> jdbc.update("""
                            INSERT INTO settlement_bill_retro_line_months (line_id, original_month, original_bill_id, amount_cent)
                            VALUES (:id, :month, :bill, :amount)
                            """, new MapSqlParameterSource().addValue("id", id).addValue("month", java.sql.Date.valueOf(m.atDay(1)))
                            .addValue("bill", originals.get(m)).addValue("amount", a)));
                }
            });
        }
    }
}
