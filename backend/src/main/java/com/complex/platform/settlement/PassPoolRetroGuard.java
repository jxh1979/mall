package com.complex.platform.settlement;

// 文件版本：V0.01

import com.complex.platform.settlement.SettlementConfigRetroRecalculator.RetroScope;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * 第十八批 DH 段第 395 条 E1-RF5 一、E1-R20：通票池类追溯（通路费、佣金、预估成本、通票服务费）共用的池闸。
 *
 * <p>用实际卖出的票逐张、逐份判（与 {@link TicketDistributionSettlementService} 逐份分账同式），快照取当前数据库时刻、别类已执行的追溯都算进：
 * 后池小于 0 一律不许（追-136；2026-12-02「报错并列出哪几张票会变负」）；第一段合计超过后池、要多贴的，须有与本申请五项全同（费种、版本、起止日、
 * 勾选综合体）的已批追溯激励且该张批的数不少于要多贴的（追-79；2026-12-02「给追溯开一种激励审批……有平台审批权限的人批了，这份追溯才能提」；
 * 原来就凭第 75 条激励卖、早已超池的票同样要批，2026-12-02 E1-Q4 类比 ENUM:52「超池的判定与审批一律在事前完成」）。到期的份不付第一段、不看。
 */
@Component
public class PassPoolRetroGuard {

    /** 一张会超池的票：units＝要多贴的份数，subsidyCent＝要多贴的合计。 */
    public record Overflow(String ticketInstanceId, String ticketName, String projectName, int units, long subsidyCent) {
    }

    /** 一张池会变负的票：shortCent＝各份不够扣的合计。 */
    record Negative(String ticketInstanceId, String ticketNo, String ticketName, String projectName, long shortCent) {
    }

    record Check(List<Negative> negatives, List<Overflow> overflows) {
    }

    private final NamedParameterJdbcTemplate jdbc;
    private final JdbcPassPoolRepository passPools;

    public PassPoolRetroGuard(NamedParameterJdbcTemplate jdbc, JdbcPassPoolRepository passPools) {
        this.jdbc = jdbc;
        this.passPools = passPools;
    }

    /** 提交、批准、执行、补分时的拦：increases＝父票编号 → 本费种将增加的分数（只看正数）。 */
    public List<String> blockers(String component, Map<String, Long> increases, RetroScope scope) {
        Check check = check(component, increases);
        List<String> out = new ArrayList<>(negativeSentences(check.negatives()));
        if (check.overflows().isEmpty()) {
            return out;
        }
        Map<String, Long> approved = approvedSubsidies(scope, check.overflows().stream().map(Overflow::ticketInstanceId).toList());
        Map<String, long[]> missing = new LinkedHashMap<>(); // 组 → [张数, 要贴]
        Map<String, long[]> short_ = new LinkedHashMap<>(); // 组 → [已批, 要贴]
        for (Overflow o : check.overflows()) {
            String group = o.ticketName() + "（" + o.projectName() + "）";
            Long granted = approved.get(o.ticketInstanceId());
            if (granted == null) {
                long[] g = missing.computeIfAbsent(group, k -> new long[2]);
                g[0]++;
                g[1] += o.subsidyCent();
            } else if (granted < o.subsidyCent()) {
                long[] g = short_.computeIfAbsent(group, k -> new long[2]);
                g[0] += granted;
                g[1] += o.subsidyCent();
            }
        }
        missing.forEach((group, g) -> out.add(group + "：" + g[0] + " 张追溯后第一段固定额超过可分配池，共要贴 " + RetroText.money(g[1])
                + "，须先提追溯激励申请、经平台审批"));
        short_.forEach((group, g) -> out.add(group + "：已批追溯激励 " + RetroText.money(g[0]) + "，现在要贴 " + RetroText.money(g[1])
                + "（批后别的追溯先执行了），须重新申请"));
        return out;
    }

    /** 逐票要多贴多少（追溯激励申请试算用）。 */
    public List<Overflow> overflows(String component, Map<String, Long> increases) {
        return check(component, increases).overflows();
    }

    Check check(String component, Map<String, Long> increases) {
        Map<String, Long> up = new LinkedHashMap<>();
        increases.forEach((ticket, inc) -> {
            if (inc != null && inc > 0L) {
                up.put(ticket, inc);
            }
        });
        List<Negative> negatives = new ArrayList<>();
        List<Overflow> overflows = new ArrayList<>();
        if (up.isEmpty()) {
            return new Check(negatives, overflows);
        }
        Map<String, String[]> names = new HashMap<>(); // 票 → [票号, 票名, 综合体名]
        jdbc.query("""
                SELECT s.ticket_instance_id, ti.ticket_no, COALESCE(tt.ticket_name, ''), COALESCE(p.name, '')
                  FROM pass_pool_snapshots s
                  JOIN ticket_instances ti ON ti.id = s.ticket_instance_id
                  LEFT JOIN ticket_types tt ON tt.id = s.ticket_type_id
                  LEFT JOIN projects p ON p.id = s.project_id
                 WHERE s.status = 'active' AND s.ticket_instance_id IN (:ids)
                 ORDER BY ti.ticket_no
                """, new MapSqlParameterSource("ids", up.keySet()), rs -> {
            names.put(rs.getString(1), new String[] {rs.getString(2), rs.getString(3), rs.getString(4)});
        });
        if (names.isEmpty()) {
            return new Check(negatives, overflows);
        }
        Map<String, Integer> expiredOpened = new HashMap<>(); // 票|人份 → 到期那一刻已开启次数
        jdbc.query("""
                SELECT ticket_instance_id, slot_index, MIN(opened) FROM ticket_pooled_expiry_shares
                 WHERE ticket_instance_id IN (:ids) GROUP BY ticket_instance_id, slot_index
                """, new MapSqlParameterSource("ids", names.keySet()),
                rs -> {
                    expiredOpened.put(rs.getString(1) + "|" + rs.getInt(2), rs.getInt(3));
                });
        Instant now = jdbc.queryForObject("SELECT clock_timestamp()", new MapSqlParameterSource(), java.sql.Timestamp.class).toInstant();
        Map<String, JdbcPassPoolRepository.Snapshot> snapshots = passPools.findSnapshots(names.keySet());
        for (var e : names.entrySet()) {
            String ticket = e.getKey();
            JdbcPassPoolRepository.Snapshot s0 = snapshots.get(ticket).asOf(now);
            JdbcPassPoolRepository.Snapshot s1 = s0.plus(component, up.get(ticket));
            long q = s0.firstSegment().stream().mapToLong(JdbcPassPoolRepository.FirstSegment::amountCent).sum();
            int units = s0.slots() * s0.visits();
            long shortCent = 0L;
            long subsidy = 0L;
            int over = 0;
            for (int slot = 1; slot <= s0.slots(); slot++) {
                Integer opened = expiredOpened.get(ticket + "|" + slot);
                for (int k = 1; k <= s0.visits(); k++) {
                    if (opened != null && k > opened) {
                        continue; // 到期的份不付第一段、不分池
                    }
                    int index = TicketDistributionSettlementService.unitIndex(units, s0.visits(), slot, k);
                    long p0 = pool(s0, units, index);
                    long p1 = pool(s1, units, index);
                    if (p1 >= p0) {
                        continue;
                    }
                    if (p1 < 0L) {
                        shortCent += -p1;
                    } else if (!s0.firstSegment().isEmpty()) {
                        long x = Math.max(0L, q - p1) - Math.max(0L, q - p0);
                        if (x > 0L) {
                            subsidy += x;
                            over++;
                        }
                    }
                }
            }
            String[] n = e.getValue();
            if (shortCent > 0L) {
                negatives.add(new Negative(ticket, n[0], n[1], n[2], shortCent));
            } else if (subsidy > 0L) {
                overflows.add(new Overflow(ticket, n[1], n[2], over, subsidy));
            }
        }
        return new Check(negatives, overflows);
    }

    private static long pool(JdbcPassPoolRepository.Snapshot s, int units, int index) {
        return TicketDistributionSettlementService.share(s.barGrossCent(), units, index)
                - TicketDistributionSettlementService.share(s.routeFeeCent(), units, index)
                - TicketDistributionSettlementService.share(s.salesChannelFeeCent(), units, index)
                - TicketDistributionSettlementService.share(s.giftCostCent(), units, index)
                - TicketDistributionSettlementService.share(s.serviceFeeCent(), units, index);
    }

    /** 池变负按票种与综合体一句，逐张列票号、不截断。 */
    static List<String> negativeSentences(List<Negative> negatives) {
        Map<String, List<Negative>> groups = new LinkedHashMap<>();
        negatives.forEach(n -> groups.computeIfAbsent(n.ticketName() + "（" + n.projectName() + "）", k -> new ArrayList<>()).add(n));
        List<String> out = new ArrayList<>();
        groups.forEach((group, list) -> out.add(group + "：" + String.join("、", list.stream().map(Negative::ticketNo).toList()) + " 共 "
                + list.size() + " 张追溯后每份可分配池不够扣，差 " + RetroText.money(list.stream().mapToLong(Negative::shortCent).sum())
                + "，不许追溯"));
        return out;
    }

    /** 与这份追溯五项全同的已批追溯激励里各张批的数（多份已批取大：须重新申请即新的一份批足全额）。 */
    private Map<String, Long> approvedSubsidies(RetroScope scope, List<String> tickets) {
        Map<String, Long> out = new HashMap<>();
        Set<String> projects = new TreeSet<>(scope.projectIds());
        jdbc.query("""
                SELECT a.project_ids, t.ticket_instance_id, t.subsidy_cent
                  FROM pass_retro_incentive_applications a
                  JOIN pass_retro_incentive_tickets t ON t.application_id = a.id
                 WHERE a.status = 'approved' AND a.config_type = :config_type AND a.config_id = :config_id
                   AND a.retro_from = :from AND a.retro_to = :to AND t.ticket_instance_id IN (:tickets)
                """, new MapSqlParameterSource().addValue("config_type", scope.version().configType())
                .addValue("config_id", scope.version().configId()).addValue("from", scope.from()).addValue("to", scope.to())
                .addValue("tickets", tickets), rs -> {
            Set<String> stored = new TreeSet<>(List.of((String[]) rs.getArray(1).getArray()));
            if (stored.equals(projects)) {
                out.merge(rs.getString(2), rs.getLong(3), Math::max);
            }
        });
        return out;
    }
}
