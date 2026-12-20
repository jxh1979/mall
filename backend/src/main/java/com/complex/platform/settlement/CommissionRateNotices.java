package com.complex.platform.settlement;

// 文件版本：V0.02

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

    private record BarRateChange(String bar, String name, String project, String role, LocalDate requested,
                          int from, int to, String periodId, int noticeDays) {}

    /** 保存和审批都检查，防止两次之间新增受影响的店。下线草案不改实际费率。 */
    void validateDraft(String project, String bar, String role, int rate, LocalDate requested) {
        affected(new CommissionRateVersion(null, project, bar, role, rate, requested), false);
    }

    private record CommissionRateVersion(String id, String project, String bar, String role, int rate, LocalDate date) {}

    private List<BarRateChange> affected(CommissionRateVersion rate, boolean archive) {
        // 与下单查询一致，先比较项目再比较店。项目通用配置不能覆盖已经有更具体费率的店。
        List<BarRateChange> changes = jdbc.query("""
                SELECT m.id, m.merchant_name, m.project_id, d.role_type, d.effective_from, d.rate_bp, other.rate_bp,
                       p.id, p.notice_days
                  FROM (VALUES (?::varchar,?::varchar,?::varchar,?::varchar,?::integer,?::date))
                       d(id,project_id,merchant_id,role_type,rate_bp,effective_from)
                  JOIN merchants m ON m.merchant_type='bar' AND m.status='active'
                   AND (d.project_id IS NULL OR d.project_id=m.project_id)
                   AND (d.merchant_id IS NULL OR d.merchant_id=m.id)
                  LEFT JOIN bar_commission_notice_periods p ON p.merchant_id=m.id AND p.status='active' AND NOT p.is_draft
                  JOIN LATERAL (
                      SELECT c.rate_bp, c.project_id, c.merchant_id FROM bar_commission_rate_configs c
                        LEFT JOIN bar_commission_rate_notices t ON t.config_id=c.id AND t.merchant_id=m.id AND NOT t.is_archive
                       WHERE c.id IS DISTINCT FROM d.id AND NOT c.is_draft AND c.role_type=d.role_type
                         AND (c.status='active' OR (c.status='scheduled' AND (t.applied_at IS NOT NULL
                              OR (NOT ? AND t.effective_from<=d.effective_from))))
                         AND (c.project_id IS NULL OR c.project_id=m.project_id)
                         AND (c.merchant_id IS NULL OR c.merchant_id=m.id)
                         AND NOT EXISTS (SELECT 1 FROM bar_commission_rate_notices a WHERE a.config_id=c.id
                              AND a.merchant_id=m.id AND a.is_archive AND a.applied_at IS NOT NULL)
                       ORDER BY (c.project_id IS NOT NULL) DESC, (c.merchant_id IS NOT NULL) DESC,
                                COALESCE(t.effective_from,c.effective_from) DESC NULLS LAST,
                                COALESCE(t.notified_at,c.updated_at) DESC,c.id DESC
                       LIMIT 1
                  ) other ON (d.project_id IS NOT NULL, d.merchant_id IS NOT NULL)
                          >= (other.project_id IS NOT NULL, other.merchant_id IS NOT NULL)
                 WHERE d.rate_bp<>other.rate_bp
                 ORDER BY m.id
                """, (r,n) -> new BarRateChange(r.getString(1), r.getString(2), r.getString(3), r.getString(4), r.getObject(5, LocalDate.class),
                        archive ? r.getInt(6) : r.getInt(7), archive ? r.getInt(7) : r.getInt(6), r.getString(8), r.getInt(9)),
                rate.id(), rate.project(), rate.bar(), rate.role(), rate.rate(), rate.date(), archive);
        for (var c : changes) {
            if (c.periodId() == null) {
                throw ApiException.conflict("COMMISSION_NOTICE_PERIOD_REQUIRED", "请先为" + c.name() + "设置并启用提成通告期，再变更费率");
            }
        }
        return changes;
    }

    /** 有实际费率变更才推迟，无实际变化仍按原生效流程。重复下线不能跳过未满的通告期。 */
    boolean announce(String id, String actor, Instant now, String reason) {
        boolean archive = reason != null;
        List<CommissionRateVersion> versions = jdbc.query("""
                SELECT id,project_id,merchant_id,role_type,rate_bp,effective_from FROM bar_commission_rate_configs
                 WHERE id=? AND status=? AND NOT is_draft FOR UPDATE
                """, (r,n) -> new CommissionRateVersion(r.getString(1), r.getString(2), r.getString(3), r.getString(4),
                        r.getInt(5), r.getObject(6, LocalDate.class)), id, archive ? "active" : "scheduled");
        if (versions.isEmpty()) return false;
        if (archive && countPending(id, true) > 0) return true;
        List<BarRateChange> changes = affected(versions.getFirst(), archive);
        if (changes.isEmpty()) return false;
        int employees = 0;
        for (BarRateChange c : changes) {
            LocalDate today = days.merchantBusinessDate(c.project(), c.bar(), now);
            LocalDate expiry = today.plusDays(c.noticeDays());
            LocalDate date = archive || expiry.isAfter(c.requested()) ? expiry : c.requested();
            jdbc.update("""
                    INSERT INTO bar_commission_rate_notices(config_id, merchant_id, project_id, is_archive, period_id,
                         notice_days, notified_on, effective_from, previous_bp, next_bp, approved_by, notified_at, archive_reason)
                    VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)
                    """, id, c.bar(), c.project(), archive, c.periodId(), c.noticeDays(), today, date, c.from(), c.to(),
                    actor, Timestamp.from(now), reason);
            String key = "rate:" + id + ":" + archive + ":" + c.bar();
            String role = "sales".equals(c.role()) ? "销售岗" : "非销售岗";
            String title = c.name() + "卡座提成费率变更通告";
            String body = c.name() + "自 " + date + " 营业日起，" + role + "卡座提成由 " + RetroText.bps(c.from())
                    + " 调整为 " + RetroText.bps(c.to()) + "。已下单的仍按下单时费率计算。";
            zone.post("mzn_" + Hashing.idempotencyCode(key), c.bar(), id, title, body, date);
            for (String profile : recipients(c, today)) {
                staff.saveNotice(new EmployeeNoticeRecord("notice_" + Hashing.idempotencyCode(key + ":" + profile),
                        profile, "system_notice", title, body, false, "pending", null, actor, now, now));
                employees++;
            }
        }
        audit.recordSuccess("settlement.config.commission_rate.notice_sent", PERM, TABLE, id, null, null,
                Map.of("bars", changes.size(), "employees", employees, "archived", archive));
        return true;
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

    boolean waiting(String id) {
        return countPending(id, false) > 0;
    }

    private record Target(String id, String bar, String project, boolean archive, LocalDate date, String reason, String actor) {}

    /** 同一项目不同酒吧可以分日生效。最后一店期满后才允许整个范围换版，期间下单由逐店生效记录判定。 */
    @Transactional
    public int releaseDue(Instant now) {
        int archived = 0;
        List<Target> due = jdbc.query("""
                SELECT n.config_id,n.merchant_id,n.project_id,n.is_archive,n.effective_from,n.archive_reason,n.approved_by
                  FROM bar_commission_rate_notices n JOIN bar_commission_rate_configs c ON c.id=n.config_id
                 WHERE n.applied_at IS NULL AND c.status IN ('active','scheduled')
                 ORDER BY n.effective_from,n.notified_at,n.config_id,n.merchant_id
                """, (r,n) -> new Target(r.getString(1), r.getString(2), r.getString(3), r.getBoolean(4),
                        r.getObject(5, LocalDate.class), r.getString(6), r.getString(7)));
        for (Target t : due) {
            if (days.merchantBusinessDate(t.project(), t.bar(), now).isBefore(t.date())) continue;
            if (jdbc.update("""
                    UPDATE bar_commission_rate_notices SET applied_at=?
                     WHERE config_id=? AND merchant_id=? AND is_archive=? AND applied_at IS NULL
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
