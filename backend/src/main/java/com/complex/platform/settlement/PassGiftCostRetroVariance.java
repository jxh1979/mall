package com.complex.platform.settlement;

// 文件版本：V0.02

import java.sql.Date;
import java.time.YearMonth;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DH 段第 395 条 E1-GC-R2 四、七：预扣实付表（pass_gift_cost_variance_ledger）里追溯在执行当月补记的那一笔。
 *
 * <p>{@link #replace}：赠送权益预估成本的追溯差额按（申请, 规则）记在执行当月单上——旧版一行负、新版一行正（追-134「执行当月补一笔调整」）；
 * 撤销、退票冲回带出的差额也进同一处（已-9）。{@link #replaceInternalPricePaid}：内部结算价追溯补付（或追收）给店家的钱记一笔实付调整，预扣不动
 * （2026-12-02 SP-Q2 所选「同一张实付表执行当月记一笔……实付调整，预扣不动」，反方向「同表记负数」）。
 *
 * <p>两者都与本单同一申请已记的净额比：相同不动（重跑零膨胀），不同先写一行反向（全额取反、reversal_of 指最近一条非冲正行）再写新数行，
 * 新数为 0 的只写反向行；只插不改，同平时那条陈述行的写法（{@link TicketDistributionSettlementService} writeGiftVarianceLedger）。
 *
 * <p>第十八批 DO 段第 524 条 524-R1 {@link #replaceRecovery}：原月已结付后撤销核销或退票，按原月重算的赠付预扣与实付之差记在撤销或退款所在月单上的追收行
 * （recovery_original_month＝原月月初），原月行不改（决策台账 FS-021 裁决 4「单独列追收、按原月重算」；已-9「自动冲回」）；同一写法。
 */
@Component
public class PassGiftCostRetroVariance {

    private static final String HANDLING = "platform_absorb";
    /** 实付调整不属于哪条预扣规则，config_id（非空）记出厂规则；与预扣差额行按「组里预扣是否全为 0」分开读。 */
    static final String PAID_CONFIG = "pgc_default";

    private final NamedParameterJdbcTemplate jdbc;
    private int seq;

    public PassGiftCostRetroVariance(NamedParameterJdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** diffs＝申请 → 规则 → 本单该申请预估成本差额（预扣行 accrued＝variance＝差额、actual_paid＝0）。 */
    public void replace(String billId, String projectId, YearMonth month, String beneficiaryEntityId, Map<String, Map<String, Long>> diffs) {
        Map<String, Long> wanted = new TreeMap<>();
        diffs.forEach((app, byConfig) -> byConfig.forEach((config, cent) -> wanted.merge(app + "|" + config, cent, Long::sum)));
        Map<String, Net> current = net(billId, false);
        Map<String, Long> all = new TreeMap<>(wanted);
        current.keySet().forEach(k -> all.putIfAbsent(k, 0L));
        all.forEach((key, cent) -> write(billId, projectId, month, beneficiaryEntityId, key, current.get(key), cent, 0L, false));
    }

    /** 月结引擎各份前后两份数 → 申请 → 规则 → 预估成本之差（after − before，差额行与冲回行同一处累计，E1-GC-R2 三）。 */
    static Map<String, Map<String, Long>> diffs(List<TicketRetroEngine.AppMonthDiff> diffs) {
        Map<String, Map<String, Long>> out = new TreeMap<>();
        for (TicketRetroEngine.AppMonthDiff d : diffs) {
            Map<String, Long> after = d.after().giftCostByConfig();
            Map<String, Long> before = d.before().giftCostByConfig();
            Set<String> configs = new HashSet<>(after.keySet());
            configs.addAll(before.keySet());
            for (String config : configs) {
                long cent = after.getOrDefault(config, 0L) - before.getOrDefault(config, 0L);
                if (cent != 0L) {
                    out.computeIfAbsent(d.applicationId(), k -> new TreeMap<>()).merge(config, cent, Long::sum);
                }
            }
        }
        return out;
    }

    /** paidByApplication＝申请 → 本单内部结算价追溯实付调整（带符号；accrued＝0、actual_paid＝X、variance＝−X）。 */
    public void replaceInternalPricePaid(String billId, String projectId, YearMonth month, String beneficiaryEntityId,
                                         Map<String, Long> paidByApplication) {
        Map<String, Net> current = net(billId, true);
        Map<String, Long> all = new TreeMap<>();
        paidByApplication.forEach((app, cent) -> all.put(app + "|" + PAID_CONFIG, cent));
        current.keySet().forEach(k -> all.putIfAbsent(k, 0L));
        all.forEach((key, cent) -> write(billId, projectId, month, beneficiaryEntityId, key, current.get(key), 0L, cent, false));
    }

    /** diffs＝「原月（yyyy-MM）|规则」→ {赠付预扣之差, 赠付实付之差}（月结引擎按原月两次重算之差）。 */
    public void replaceRecovery(String billId, String projectId, YearMonth month, String beneficiaryEntityId, Map<String, long[]> diffs) {
        Map<String, Net> current = net(billId, "to_char(recovery_original_month, 'YYYY-MM')", "recovery_original_month IS NOT NULL GROUP BY 1");
        Map<String, long[]> all = new TreeMap<>(diffs);
        current.keySet().forEach(k -> all.putIfAbsent(k, new long[2]));
        all.forEach((key, d) -> write(billId, projectId, month, beneficiaryEntityId, key, current.get(key), d[0], d[1], true));
    }

    private record Net(long accrued, long paid, String latest) {
    }

    /**
     * 本单追溯行现值：「申请|规则」→ 净额与最近一条非冲正行。预估成本追溯行实付恒 0、内部结算价追溯行预扣恒 0，两类申请不同（配置类型不同），
     * 按组里有没有预扣数分开：paidRows 为真只取实付调整组。
     */
    private Map<String, Net> net(String billId, boolean paidRows) {
        return net(billId, "retro_application_id", "retro_application_id IS NOT NULL GROUP BY 1 HAVING bool_and(accrued_cost_cent = 0) = " + paidRows);
    }

    /** head 与 config_id 拼键；filter 接在 bill_id 条件后（含分组）。 */
    private Map<String, Net> net(String billId, String head, String filter) {
        Map<String, Net> out = new LinkedHashMap<>();
        jdbc.query("SELECT " + head + " || '|' || config_id, SUM(accrued_cost_cent), SUM(actual_paid_cent),"
                + " (ARRAY_AGG(id ORDER BY created_at DESC, id DESC) FILTER (WHERE reversal_of IS NULL))[1]"
                + " FROM pass_gift_cost_variance_ledger WHERE bill_id = :bill AND " + filter,
                new MapSqlParameterSource().addValue("bill", billId), rs -> {
            out.put(rs.getString(1), new Net(rs.getLong(2), rs.getLong(3), rs.getString(4)));
        });
        return out;
    }

    /** recovery 为真：键头是原月（yyyy-MM），写追收行（不挂申请）；否则键头是追溯申请。 */
    private void write(String billId, String projectId, YearMonth month, String beneficiary, String key, Net now, long accrued, long paid,
                       boolean recovery) {
        long nowAccrued = now == null ? 0L : now.accrued();
        long nowPaid = now == null ? 0L : now.paid();
        if (nowAccrued == accrued && nowPaid == paid) {
            return;
        }
        int bar = key.indexOf('|');
        String head = key.substring(0, bar);
        String app = recovery ? null : head;
        Date original = recovery ? Date.valueOf(YearMonth.parse(head).atDay(1)) : null;
        String config = key.substring(bar + 1);
        if (now != null && (nowAccrued != 0L || nowPaid != 0L)) {
            insert(billId, projectId, month, beneficiary, app, original, config, -nowAccrued, -nowPaid, now.latest());
        }
        if (accrued != 0L || paid != 0L) {
            insert(billId, projectId, month, beneficiary, app, original, config, accrued, paid, null);
        }
    }

    private void insert(String billId, String projectId, YearMonth month, String beneficiary, String app, Date original, String config, long accrued,
                        long paid, String reversalOf) {
        jdbc.update("""
                INSERT INTO pass_gift_cost_variance_ledger (id, bill_id, project_id, period_start, period_end, config_id, variance_handling,
                    accrued_cost_cent, actual_paid_cent, variance_cent, beneficiary_entity_id, reversal_of, retro_application_id,
                    recovery_original_month)
                VALUES (:id, :bill, :project, :ps, :pe, :config, :handling, :accrued, :paid, :variance, :beneficiary, :reversal_of, :app, :original)
                """, new MapSqlParameterSource().addValue("id", "pgv_" + String.format("%016x", System.nanoTime()) + "_r" + (++seq))
                .addValue("bill", billId).addValue("project", projectId).addValue("ps", Date.valueOf(month.atDay(1)))
                .addValue("pe", Date.valueOf(month.atEndOfMonth())).addValue("config", config).addValue("handling", HANDLING)
                .addValue("accrued", accrued).addValue("paid", paid).addValue("variance", accrued - paid).addValue("beneficiary", beneficiary)
                .addValue("reversal_of", reversalOf).addValue("app", app).addValue("original", original));
    }
}
