package com.complex.platform.settlement;

// 文件版本：V0.03

import com.complex.platform.access.staff.EmployeeNoticeRecord;
import com.complex.platform.access.staff.JdbcStaffRepository;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.Hashing;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.merchantportal.MerchantZoneNoticeService;
import com.complex.platform.settlement.SettlementConfigWriteRequests.CommissionNoticePeriodRequest;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/** 第 727 条。审批时按实际发生店和岗位档确定受影响人，通告和逐店生效计划随费率版本一起提交。 */
@Component
class CommissionRateNotices {
    private static final String PERM = "settlement.config.manage";
    private static final String TABLE = "bar_commission_rate_configs";
    private final JdbcTemplate jdbc;
    private final BusinessDayResolver days;
    private final MerchantZoneNoticeService zone;
    private final JdbcStaffRepository staff;
    private final AuditEventService audit;

    CommissionRateNotices(JdbcTemplate jdbc, BusinessDayResolver days, MerchantZoneNoticeService zone,
                          JdbcStaffRepository staff, AuditEventService audit) {
        this.jdbc = jdbc;
        this.days = days;
        this.zone = zone;
        this.staff = staff;
        this.audit = audit;
    }

    String savePeriod(String id, String bar, CommissionNoticePeriodRequest req, LocalDate date, String actor) {
        if (req.minDays() == null || req.maxDays() == null || req.noticeDays() == null || req.minDays() <= 0
                || req.noticeDays() < req.minDays() || req.noticeDays() > req.maxDays()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "提前通告天数和上下限须同时填写正整数，天数须在上下限之间");
        }
        return jdbc.query("""
                INSERT INTO bar_commission_notice_periods(id, merchant_id, project_id, notice_days, min_days, max_days,
                        effective_from, is_draft, updated_by)
                SELECT ?, m.id, m.project_id, ?, ?, ?, ?, true, ? FROM merchants m
                 WHERE m.id=? AND m.merchant_type='bar' AND m.status='active'
                ON CONFLICT (merchant_id, is_draft) WHERE status='active' DO UPDATE
                   SET notice_days=EXCLUDED.notice_days, min_days=EXCLUDED.min_days, max_days=EXCLUDED.max_days,
                       effective_from=EXCLUDED.effective_from, updated_by=EXCLUDED.updated_by, updated_at=now()
                RETURNING id
                """, (r,n) -> r.getString(1), id, req.noticeDays(), req.minDays(), req.maxDays(), date, actor, bar)
                .stream().findFirst().orElseThrow(() -> ApiException.badRequest("VALIDATION_FAILED", "请选择正常营业的酒吧"));
    }

    /** 一家店换版前后的费率。rank 是换版前那一版的范围具体程度，大于本版的，换版那天这家店归别的版本管。 */
    private record BarRateChange(String bar, String name, String project, String role,
                          int from, int to, String periodId, int noticeDays, int rank) {
        BarRateChange next(int rate) {
            return new BarRateChange(bar, name, project, role, to, rate, periodId, noticeDays, rank);
        }
    }

    private record Withdrawn(BarRateChange store, String config, LocalDate date) {}

    /** 保存和审批都检查，防止两次之间新增受影响的店。下线草案不改实际费率。 */
    void validateDraft(String project, String bar, String role, int rate, LocalDate requested) {
        affected(new CommissionRateVersion(null, project, bar, role, rate, requested), false);
    }

    private record CommissionRateVersion(String id, String project, String bar, String role, int rate, LocalDate date) {
        int rank() {
            return (project != null ? 2 : 0) + (bar != null ? 1 : 0);
        }
    }

    /** 范围具体程度，与下单取数同序：先比项目再比店。 */
    private static final String RANK = "((%1$s.project_id IS NOT NULL)::int*2+(%1$s.merchant_id IS NOT NULL)::int)";
    private static final String REPLACED = "已被后批准的版本取代";

    /** 归这一版管的店，费率没变的也返回。 */
    private List<BarRateChange> affected(CommissionRateVersion rate, boolean archive) {
        List<BarRateChange> changes = changes(rate, null, rate.date(), archive).stream().filter(c -> c.rank() <= rate.rank()).toList();
        changes.stream().filter(c -> c.from() != c.to()).forEach(CommissionRateNotices::requirePeriod);
        return changes;
    }

    /**
     * day 那天换版，各店费率由多少变成多少，bar 为空取范围内全部店。那天归别的版本管的店，本版换不动它，前后费率相同。
     * 还在等待的版本按本店实际起日算。同一天到的，更具体的压过本版，同范围申请日更晚的随后转正，也压过本版。
     */
    private List<BarRateChange> changes(CommissionRateVersion rate, String bar, LocalDate day, boolean archive) {
        // 与下单查询一致，先比较项目再比较店。项目通用配置不能覆盖已经有更具体费率的店。
        return jdbc.query("""
                SELECT m.id, m.merchant_name, m.project_id, other.rate_bp, p.id, p.notice_days, other.rank
                  FROM (VALUES (?::varchar,?::varchar,?::varchar,?::varchar,?::date,?::date,?::integer))
                       d(id,project_id,merchant_id,role_type,requested,day,rank)
                  JOIN merchants m ON m.merchant_type='bar' AND m.status='active' AND m.id=COALESCE(?::varchar,m.id)
                   AND (d.project_id IS NULL OR d.project_id=m.project_id)
                   AND (d.merchant_id IS NULL OR d.merchant_id=m.id)
                  LEFT JOIN bar_commission_notice_periods p ON p.merchant_id=m.id AND p.status='active' AND NOT p.is_draft
                  JOIN LATERAL (
                      SELECT c.rate_bp, k.rank FROM bar_commission_rate_configs c
                        LEFT JOIN bar_commission_rate_notices t ON t.config_id=c.id AND t.merchant_id=m.id AND NOT t.is_archive
                         AND t.archive_reason IS NULL
                       CROSS JOIN LATERAL (SELECT COALESCE(t.effective_from, CASE WHEN NOT EXISTS (
                              SELECT 1 FROM bar_commission_rate_notices x WHERE x.config_id=c.id) THEN c.effective_from END) AS starts) s
                       CROSS JOIN LATERAL (SELECT %1$s + CASE WHEN s.starts=d.day AND c.effective_from>d.requested
                              AND (t.config_id IS NOT NULL OR d.merchant_id IS NOT NULL) THEN 1 ELSE 0 END AS rank) k
                       WHERE c.id IS DISTINCT FROM d.id AND NOT c.is_draft AND c.role_type=d.role_type
                         AND (c.status='active' OR (c.status='scheduled' AND (t.applied_at IS NOT NULL
                              OR (NOT ? AND (s.starts<d.day OR (s.starts=d.day AND k.rank>d.rank))
                                  AND (k.rank>d.rank OR t.notified_at IS DISTINCT FROM 'epoch')))))
                         AND (c.project_id IS NULL OR c.project_id=m.project_id)
                         AND (c.merchant_id IS NULL OR c.merchant_id=m.id)
                         AND NOT EXISTS (SELECT 1 FROM bar_commission_rate_notices a WHERE a.config_id=c.id
                              AND a.merchant_id=m.id AND a.is_archive AND (a.applied_at IS NOT NULL
                              OR a.effective_from<=d.day OR %1$s>d.rank))
                       ORDER BY (c.project_id IS NOT NULL) DESC, (c.merchant_id IS NOT NULL) DESC,
                                COALESCE(s.starts,c.effective_from) DESC NULLS LAST,
                                COALESCE(t.notified_at,c.updated_at) DESC,c.id DESC
                       LIMIT 1
                  ) other ON true
                 ORDER BY m.id
                """.formatted(RANK.formatted("c")), (r,n) -> {
                    int other = r.getInt(7) > rate.rank() ? rate.rate() : r.getInt(4);
                    return new BarRateChange(r.getString(1), r.getString(2), r.getString(3), rate.role(), archive ? rate.rate() : other,
                            archive ? other : rate.rate(), r.getString(5), r.getInt(6), r.getInt(7));
                }, rate.id(), rate.project(), rate.bar(), rate.role(), rate.date(), day, rate.rank(), bar, archive);
    }

    private static void requirePeriod(BarRateChange c) {
        if (c.periodId() == null) {
            throw ApiException.conflict("COMMISSION_NOTICE_PERIOD_REQUIRED", "请先为" + c.name() + "设置并启用提成通告期，再变更费率");
        }
    }

    /**
     * 第 818 条。同范围先批的还没到期、新版的申请日已经轮到，先批的就不再执行。一家店都没换过的当场停用；
     * 有的店已经换过的先留着，等新版转正时一并停用，这些店才不会没有通告就换费率。作废原因记在通告行的 archive_reason。
     */
    private List<Withdrawn> replaceEarlier(CommissionRateVersion rate, String actor, Instant now) {
        List<Withdrawn> withdrawn = jdbc.query("""
                UPDATE bar_commission_rate_notices n SET archive_reason=?
                  FROM bar_commission_rate_configs r, bar_commission_rate_configs d, merchants m
                 WHERE d.id=? AND r.id=n.config_id AND m.id=n.merchant_id AND r.id<>d.id AND r.status='scheduled'
                   AND r.role_type=d.role_type AND r.project_id IS NOT DISTINCT FROM d.project_id
                   AND r.merchant_id IS NOT DISTINCT FROM d.merchant_id AND r.effective_from<=d.effective_from
                   AND NOT n.is_archive AND n.applied_at IS NULL AND n.archive_reason IS NULL AND n.effective_from>=d.effective_from
                RETURNING m.id, m.merchant_name, m.project_id, CASE WHEN n.notified_at='epoch' THEN n.next_bp ELSE n.previous_bp END,
                          n.next_bp, n.config_id, n.effective_from
                """, (r,n) -> new Withdrawn(new BarRateChange(r.getString(1), r.getString(2), r.getString(3), rate.role(), r.getInt(4), r.getInt(5),
                        null, 0, rate.rank()), r.getString(6), r.getObject(7, LocalDate.class)), REPLACED, rate.id());
        for (String old : withdrawn.stream().map(Withdrawn::config).distinct().toList()) {
            jdbc.update("""
                    UPDATE bar_commission_rate_configs r SET status='inactive', archive_reason=?, updated_by=?, updated_at=?
                     WHERE r.id=? AND NOT EXISTS (SELECT 1 FROM bar_commission_rate_notices n WHERE n.config_id=r.id AND n.archive_reason IS NULL)
                    """, REPLACED, actor, Timestamp.from(now), old);
        }
        return withdrawn;
    }

    /** 新版在本店接手当天或之后才到期的上层变更，以及之后才到期的同范围旧版下线，本店都轮不到了。通告取消，记作没发过。 */
    private List<Withdrawn> overtaken(CommissionRateVersion rate, BarRateChange c, LocalDate start) {
        return jdbc.query("""
                UPDATE bar_commission_rate_notices n SET notified_at='epoch'
                  FROM bar_commission_rate_configs r
                 WHERE r.id=n.config_id AND n.merchant_id=? AND r.role_type=? AND r.id<>? AND r.status IN ('active','scheduled')
                   AND n.applied_at IS NULL AND n.notified_at<>'epoch' AND (n.is_archive OR n.archive_reason IS NULL)
                   AND (n.effective_from>? OR (n.effective_from=? AND NOT n.is_archive))
                   AND (%1$s<? OR (n.is_archive AND %1$s=?))
                RETURNING n.previous_bp, n.next_bp, n.config_id, n.effective_from
                """.formatted(RANK.formatted("r")), (r,n) -> new Withdrawn(new BarRateChange(c.bar(), c.name(), c.project(), c.role(), r.getInt(1),
                        r.getInt(2), null, 0, c.rank()), r.getString(3), r.getObject(4, LocalDate.class)),
                c.bar(), c.role(), rate.id(), start, start, rate.rank(), rate.rank());
    }

    private record LaterVersion(String id, int rate, LocalDate date, boolean announced) {}

    /** 本店后面还会轮到的待生效版。批准时本店费率没变化所以没发过通告的，前一版一换或一下线就有变化了。 */
    private List<LaterVersion> following(CommissionRateVersion rate, boolean archive, BarRateChange c, LocalDate start) {
        return jdbc.query("""
                SELECT r.id, r.rate_bp, r.effective_from, n.config_id IS NOT NULL AND NOT (? AND %1$s<?)
                  FROM bar_commission_rate_configs r
                  LEFT JOIN bar_commission_rate_notices n ON n.config_id=r.id AND n.merchant_id=? AND NOT n.is_archive
                 WHERE r.status='scheduled' AND NOT r.is_draft AND r.role_type=? AND r.id<>? AND n.applied_at IS NULL
                   AND (r.project_id IS NULL OR r.project_id=?) AND (r.merchant_id IS NULL OR r.merchant_id=?)
                   AND %1$s>=? AND (? OR r.effective_from>?)
                   AND NOT EXISTS (SELECT 1 FROM bar_commission_rate_notices x
                                    WHERE x.config_id=r.id AND NOT x.is_archive AND x.archive_reason IS NOT NULL)
                 ORDER BY COALESCE(n.effective_from,r.effective_from), r.updated_at
                """.formatted(RANK.formatted("r")), (r,n) -> new LaterVersion(r.getString(1), r.getInt(2), r.getObject(3, LocalDate.class), r.getBoolean(4)),
                archive, rate.rank(), c.bar(), c.role(), rate.id(), c.project(), c.bar(), archive ? c.rank() : rate.rank(), archive, start);
    }

    private List<CommissionRateVersion> find(String id, String status) {
        return jdbc.query("""
                SELECT id,project_id,merchant_id,role_type,rate_bp,effective_from FROM bar_commission_rate_configs
                 WHERE id=? AND status=? AND NOT is_draft FOR UPDATE
                """, (r,n) -> new CommissionRateVersion(r.getString(1), r.getString(2), r.getString(3), r.getString(4),
                        r.getInt(5), r.getObject(6, LocalDate.class)), id, status);
    }

    /** 有实际费率变更才推迟，无实际变化仍按原生效流程。重复下线不能跳过未满的通告期。 */
    boolean announce(String id, String actor, Instant now, String reason) {
        boolean archive = reason != null;
        List<CommissionRateVersion> versions = find(id, archive ? "active" : "scheduled");
        if (versions.isEmpty()) return false;
        if (archive && countPending(id, true) > 0) return true;
        CommissionRateVersion rate = versions.getFirst();
        String key = "rate:" + id + ":" + archive + ":";
        List<Withdrawn> withdrawn = new ArrayList<>(archive ? List.of() : replaceEarlier(rate, actor, now));
        boolean deferred = false;
        int bars = 0;
        int employees = 0;
        for (BarRateChange asked : affected(rate, archive)) {
            BarRateChange c = asked;
            LocalDate earliest = days.merchantBusinessDate(c.project(), c.bar(), now).plusDays(c.noticeDays());
            LocalDate start = rate.date();
            if (c.from() != c.to()) {
                start = archive || earliest.isAfter(start) ? earliest : start;
                // 要不要等通告期按申请日判，通告写的是实际起日那天的变化。
                if (!archive) c = changes(rate, c.bar(), start, false).getFirst();
                employees += schedule(key, id, archive, c, start, actor, now, reason);
                if (c.from() != c.to()) bars++;
                deferred = true;
            }
            if (c.rank() > rate.rank()) continue;
            if (!archive) withdrawn.addAll(overtaken(rate, c, start));
            BarRateChange last = c;
            for (LaterVersion p : following(rate, archive, c, start)) {
                BarRateChange next = last.next(p.rate());
                if (!p.announced() && next.from() != next.to()) {
                    requirePeriod(next);
                    employees += schedule(key, p.id(), false, next, earliest.isAfter(p.date()) ? earliest : p.date(), actor, now, null);
                    bars++;
                }
                last = next;
            }
        }
        withdrawn.removeIf(w -> w.store().from() == w.store().to());
        for (Withdrawn w : withdrawn) {
            BarRateChange c = w.store();
            employees += post(key + "withdrawn:" + w.config(), w.config(), c, days.merchantBusinessDate(c.project(), c.bar(), now),
                    c.name() + "卡座提成费率变更取消通知", c.name() + "原定自 " + w.date() + " 营业日起，" + roleName(c) + "卡座提成由 "
                            + RetroText.bps(c.from()) + " 调整为 " + RetroText.bps(c.to()) + " 的安排已取消。", actor, now);
        }
        if (bars + withdrawn.size() > 0) {
            audit.recordSuccess("settlement.config.commission_rate.notice_sent", PERM, TABLE, id, null, null,
                    Map.of("bars", bars, "employees", employees, "archived", archive, "withdrawn", withdrawn.size()));
        }
        return deferred;
    }

    /** 记下本店的生效日并发通告，费率没有变化的只记不发。被专属费率盖住过的旧通告行，专属费率下线后按新的通告期重发。 */
    private int schedule(String key, String config, boolean archive, BarRateChange c, LocalDate date, String actor, Instant now, String reason) {
        LocalDate today = days.merchantBusinessDate(c.project(), c.bar(), now);
        jdbc.update("""
                INSERT INTO bar_commission_rate_notices(config_id, merchant_id, project_id, is_archive, period_id,
                     notice_days, notified_on, effective_from, previous_bp, next_bp, approved_by, notified_at, archive_reason)
                VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                ON CONFLICT (config_id, merchant_id, is_archive) DO UPDATE SET period_id=EXCLUDED.period_id, notice_days=EXCLUDED.notice_days,
                     notified_on=EXCLUDED.notified_on, effective_from=EXCLUDED.effective_from, previous_bp=EXCLUDED.previous_bp,
                     next_bp=EXCLUDED.next_bp, approved_by=EXCLUDED.approved_by, notified_at=EXCLUDED.notified_at
                """, config, c.bar(), c.project(), archive, c.periodId(), c.noticeDays(), today, date, c.from(), c.to(),
                actor, Timestamp.from(c.from() == c.to() ? Instant.EPOCH : now), reason);
        return c.from() == c.to() ? 0 : post(key + config, config, c, date, c.name() + "卡座提成费率变更通告", c.name() + "自 " + date + " 营业日起，" + roleName(c)
                + "卡座提成由 " + RetroText.bps(c.from()) + " 调整为 " + RetroText.bps(c.to()) + "。已下单的仍按下单时费率计算。", actor, now);
    }

    private static String roleName(BarRateChange c) {
        return "sales".equals(c.role()) ? "销售岗" : "非销售岗";
    }

    /** 商户专区一份、受影响员工各一份，返回员工份数。 */
    private int post(String key, String config, BarRateChange c, LocalDate date, String title, String body, String actor, Instant now) {
        zone.post("mzn_" + Hashing.idempotencyCode(key + ":" + c.bar()), c.bar(), config, title, body, date);
        List<String> profiles = recipients(c, days.merchantBusinessDate(c.project(), c.bar(), now));
        for (String profile : profiles) {
            staff.saveNotice(new EmployeeNoticeRecord("notice_" + Hashing.idempotencyCode(key + ":" + c.bar() + ":" + profile),
                    profile, "system_notice", title, body, false, "pending", null, actor, now, now));
        }
        return profiles.size();
    }

    /** 归属人沿用在岗标准。销售可跨店，无需历史接单，非销售仅限本店与当天有效派驻。主理人以该店现行方案为准。 */
    private List<String> recipients(BarRateChange c, LocalDate today) {
        return jdbc.queryForList("""
                WITH principal AS (
                    SELECT principal_user_id, status FROM dividend_plans WHERE merchant_id=? AND effective_from<=?
                       AND status IN ('active','ended') ORDER BY effective_from DESC, updated_at DESC, id LIMIT 1
                )
                SELECT DISTINCT ON (p.user_id) p.id
                  FROM staff_profiles p JOIN access_users u ON u.id=p.user_id AND u.status='active'
                 WHERE p.status='active' AND p.registration_status='approved' AND p.archived_at IS NULL
                   AND p.delete_status<>'approved' AND p.employment_status IN ('employed','trial')
                   AND (p.user_id IN (SELECT principal_user_id FROM principal WHERE status='active')
                     OR (?='sales' AND p.is_sales_position AND NOT EXISTS (
                         SELECT 1 FROM bar_staff_booking_suspensions b WHERE b.merchant_id=? AND b.staff_user_id=p.user_id AND b.status='suspended'))
                     OR (?='non_sales' AND NOT p.is_sales_position AND (p.merchant_id=? OR EXISTS (
                         SELECT 1 FROM staff_dispatch_records d WHERE d.user_id=p.user_id AND d.merchant_id=?
                          AND d.start_date<=? AND (d.end_date IS NULL OR d.end_date>=?)))))
                 ORDER BY p.user_id,p.created_at DESC,p.id
                """, String.class, c.bar(), today, c.role(), c.bar(), c.role(), c.bar(), c.bar(), today, today);
    }

    private int countPending(String id, boolean archive) {
        return jdbc.queryForObject("SELECT count(*) FROM bar_commission_rate_notices WHERE config_id=? AND is_archive=? AND applied_at IS NULL",
                Integer.class, id, archive);
    }

    /** 有店的通告被作废的旧版也一直算没到期，留给新版转正时停用。 */
    boolean waiting(String id) {
        return countPending(id, false) > 0;
    }

    private record Target(String id, String bar, String project, boolean archive, LocalDate date, String reason, String actor, boolean silent) {}

    /** 没给本店发过通告的版本到期时，管着本店的版本已经取消，这版真会换费率的，先发通告重新计期。 */
    private boolean announceLate(Target t, Instant now) {
        CommissionRateVersion rate = find(t.id(), "scheduled").getFirst();
        List<BarRateChange> late = changes(rate, t.bar(), t.date(), false).stream().filter(c -> c.from() != c.to()).toList();
        for (BarRateChange c : late) {
            LocalDate start = days.merchantBusinessDate(c.project(), c.bar(), now).plusDays(c.noticeDays());
            BarRateChange next = changes(rate, c.bar(), start, false).getFirst();
            int employees = schedule("rate:" + start + ":", t.id(), false, next, start, t.actor(), now, null);
            if (next.from() != next.to()) {
                audit.recordSuccess("settlement.config.commission_rate.notice_sent", PERM, TABLE, t.id(), null, null,
                        Map.of("bars", 1, "employees", employees, "archived", false, "withdrawn", 0));
            }
        }
        return !late.isEmpty();
    }

    /** 同一项目不同酒吧可以分日生效。最后一店期满后才允许整个范围换版，期间下单由逐店生效记录判定。 */
    @Transactional
    public int releaseDue(Instant now) {
        int archived = 0;
        List<Target> due = jdbc.query("""
                SELECT n.config_id,n.merchant_id,n.project_id,n.is_archive,n.effective_from,n.archive_reason,n.approved_by,
                       NOT n.is_archive AND n.archive_reason IS NULL AND n.notified_at='epoch'
                  FROM bar_commission_rate_notices n JOIN bar_commission_rate_configs c ON c.id=n.config_id
                 WHERE n.applied_at IS NULL AND c.status IN ('active','scheduled')
                 ORDER BY n.effective_from,n.notified_at,n.config_id,n.merchant_id
                """, (r,n) -> new Target(r.getString(1), r.getString(2), r.getString(3), r.getBoolean(4),
                        r.getObject(5, LocalDate.class), r.getString(6), r.getString(7), r.getBoolean(8)));
        for (Target t : due) {
            if (days.merchantBusinessDate(t.project(), t.bar(), now).isBefore(t.date()) || (t.silent() && announceLate(t, now))) continue;
            if (jdbc.update("""
                    UPDATE bar_commission_rate_notices SET applied_at=?
                     WHERE config_id=? AND merchant_id=? AND is_archive=? AND applied_at IS NULL AND (is_archive OR archive_reason IS NULL)
                    """, Timestamp.from(now), t.id(), t.bar(), t.archive()) == 0) continue;
            if (t.archive() && countPending(t.id(), true) == 0) {
                archived += jdbc.update("""
                        UPDATE bar_commission_rate_configs SET status='inactive',archive_reason=?,updated_by=?,updated_at=?
                         WHERE id=? AND status='active' AND NOT is_draft
                        """, t.reason(), t.actor(), Timestamp.from(now), t.id());
            }
            audit.recordSuccess("settlement.config.commission_rate.effective", PERM, TABLE, t.id(), null, null,
                    Map.of("merchant_id", t.bar(), "effective_from", t.date().toString(), "archived", t.archive()));
        }
        return archived;
    }
}
