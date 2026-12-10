package com.complex.platform.settlement;

// 文件版本：V0.02

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.Hashing;
import com.complex.platform.common.LocalZone;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.settlement.JdbcSettlementConfigWriteRepository.DatedRow;
import com.complex.platform.settlement.JdbcSettlementConfigWriteRepository.SingleRowConfig;
import com.complex.platform.settlement.PassPoolTrialService.UnitPool;
import com.complex.platform.ticketing.PassPoolFloorPort;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 第十八批 DH 段第 395 条 E1-GC-R5（追-136；2026-12-02 GC-Q1「这次都拦」；ENUM:52「试算不通过的配置无效、不得生效」）：改预估成本、渠道费两层、
 * 门票综合服务费、内部结算价、上架票种与改票价活动价、恢复在售，一律先试算，会让可售通票最不利的一张票可分配池变负的不让改，409 PASS_POOL_NEGATIVE。
 *
 * <p>在保存点里先跑本次改动（配置草案置待生效、票种版本套回现表、下线特例等），现在试一次；再按生效日依次把待生效的赠送权益预估成本、渠道费、
 * 门票综合服务费与内部结算价目录行临时转正（次序同两个 activateDue：生效日、批准先后；内部结算价只翻目录行，试算按目录生效价取价、不读业务快照），
 * 每个生效日各试一次；试完回滚保存点。
 * 待审的票种版本不算（它被批准时自己再试一次）；预览与到日自动转正不调。
 *
 * <p>第十八批 DP 段第 512 条 512-R1（规矩 62；ENUM:52「试算不通过的配置无效、不得生效；超池的判定与审批一律在事前完成」；JDP-14、JDP2-21、JDP2-24；
 * 2026-12-10 18DP 控制席判定第 1、3、6、8 点）：同一保存点里另试超池——逐日（今天、各排期生效日、已通告方案的生效营业日、每期已批激励的到期营业日）
 * 取当天在用方案版本第一段对每张票的应分合计，超过最不利一份池且超过该版该票该综合体批准额的即超池。负池优先；发起那一步（保存草案、提交改价）
 * 只返回超池明细、照存照送审；生效那一步（复核转正、终审批准、恢复在售、下线）超池 409 PASS_POOL_OVERFLOW，最高权限本人直接生效并自动记一份
 * 已批准申请。自动记的批准行写在调用方事务里，调用方须有外层事务（与排期、软删同进同退）。
 *
 * <p>第十八批 DP 段第 512 条 512-R3（2026-12-10 18DP 控制席判定第 3、6 点）：分账方案转正（改动类型 distribution_scheme）也走生效档，但方案本身超池
 * 须带激励期限（BSM:752「期限届满须重新提交审批，不得自动续期」），最高权限与他人一样 409 PASS_POOL_OVERFLOW、不自动记批准，结尾另给。
 */
@Service
public class PassPoolFloorGuard implements PassPoolFloorPort {

    private static final List<SingleRowConfig> POOL_CONFIGS =
            List.of(SingleRowConfig.PASS_GIFT_COST, SingleRowConfig.CHANNEL_FEE, SingleRowConfig.COMPREHENSIVE_SERVICE_FEE);
    private static final List<SingleRowConfig> PROMOTED = List.of(SingleRowConfig.PASS_GIFT_COST, SingleRowConfig.CHANNEL_FEE,
            SingleRowConfig.COMPREHENSIVE_SERVICE_FEE, SingleRowConfig.INTERNAL_PRICE_ITEM);
    private static final int LISTED = 5;
    /** 第十八批 DP 段第 512 条 512-R1（2026-12-10 18DP 控制席判定第 6 点）：生效那一步被拦的结尾。 */
    static final String EFFECTIVE_ENDING = "须先提交超池审批申请，经平台审批后才能生效（超出部分由娱乐平台公司承担）";
    static final String TABLE = "pass_pool_overflow_applications";
    /** 第十八批 DP 段第 512 条 512-R3（2026-12-10 18DP 控制席判定第 3、6 点）：分账方案转正的改动类型与被拦结尾。 */
    static final String SCHEME = "distribution_scheme";
    static final String SCHEME_ENDING = "可调低第一段另起草案，或等该日的配置改动生效后再转正";

    private final PassPoolTrialService trial;
    private final JdbcSettlementConfigWriteRepository configs;
    private final PlatformTransactionManager transactions;
    private final JdbcTemplate jdbc;
    private final AuthorizationService auth;
    private final AuditEventService audit;
    // 摘要经票务规则版本服务读版本，那个服务又注入本守卫：按需取，免初始化环。
    private final ObjectProvider<PassPoolOverflowSummary> summaries;

    public PassPoolFloorGuard(PassPoolTrialService trial, JdbcSettlementConfigWriteRepository configs,
                              PlatformTransactionManager transactions, JdbcTemplate jdbc, AuthorizationService auth,
                              AuditEventService audit, ObjectProvider<PassPoolOverflowSummary> summaries) {
        this.trial = trial;
        this.configs = configs;
        this.transactions = transactions;
        this.jdbc = jdbc;
        this.auth = auth;
        this.audit = audit;
        this.summaries = summaries;
    }

    /** 一次试算：变负的按「票种|综合体」留最早一天；超池且超过批准额的按「版本|票种|综合体」留最大超出额，记最早那天。 */
    private record Found(Map<String, UnitPool> negative, Map<String, UnitPool> overflow) {
    }

    @Override
    public void requireNonNegative(String projectId, String ticketTypeId, Runnable change) {
        requireNoNegative(run(projectId, ticketTypeId, change));
    }

    @Override
    public List<OverflowLine> overflows(String projectId, String ticketTypeId, Runnable change) {
        Found found = run(projectId, ticketTypeId, change);
        requireNoNegative(found);
        return found == null ? List.of() : lines(found.overflow().values());
    }

    @Override
    public void requireWithinPool(String changeType, String changeId, String projectId, String ticketTypeId, Runnable change) {
        List<OverflowLine> lines = overflows(projectId, ticketTypeId, change);
        if (lines.isEmpty()) {
            return;
        }
        if (SCHEME.equals(changeType)) {
            throw ApiException.conflict("PASS_POOL_OVERFLOW", overflowText(lines, SCHEME_ENDING));
        }
        AccessActor actor = auth.currentActor();
        if (!auth.isMasterAuthority(actor)) {
            throw ApiException.conflict("PASS_POOL_OVERFLOW", overflowText(lines, EFFECTIVE_ENDING));
        }
        // JDP2-21：最高权限本人改的直接生效，自动记一份已批准申请（发起人、提交人、审批人都是本人）；批准额照记，之后的改动不得再超过它。
        //   改动内容在调用方套用改动之前取（R1 修复意见 1）。
        String id = record(changeType, changeId, summaries.getObject().of(changeType, changeId), actor.id(), "最高权限本人改动，直接生效",
                "approved", actor.id(), changeType + "|" + changeId + "|" + Instant.now(), lines);
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("change_type", changeType);
        meta.put("change_id", changeId);
        meta.put("max_excess_cent", lines.stream().mapToLong(OverflowLine::excessCent).max().orElse(0L));
        meta.put("master_self_initiated", true);
        audit.recordSuccess("settlement.config.pool_overflow.approved", RetroIncentiveService.APPROVE, TABLE, id, null, null, meta);
    }

    /**
     * 落一份超池审批申请（头与逐票行），返回编号（ppo_＋种子摘要）；守卫自动记与提交申请共用这一处插入。status＝approved 时审批人即提交人、审批时刻即此刻。
     * summary 是此刻这笔改动的内容（{@link PassPoolOverflowSummary}），落库后不随现数据变（R1 修复意见 1）。
     */
    String record(String changeType, String changeId, String summary, String initiatedBy, String reason, String status, String actorId,
                  String idSeed, List<OverflowLine> lines) {
        String id = "ppo_" + Hashing.idempotencyCode(actorId + "|" + idSeed);
        boolean approved = "approved".equals(status);
        jdbc.update("""
                INSERT INTO pass_pool_overflow_applications (id, change_type, change_id, change_summary, initiated_by, reason, status,
                    max_excess_cent, submitted_by, decided_by, decided_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, CASE WHEN ? THEN now() END)""", id, changeType, changeId, summary, initiatedBy, reason, status,
                lines.stream().mapToLong(OverflowLine::excessCent).max().orElse(0L), actorId, approved ? actorId : null, approved);
        for (OverflowLine l : lines) {
            jdbc.update("""
                    INSERT INTO pass_pool_overflow_lines (application_id, scheme_version_id, ticket_type_id, project_id, from_date,
                        lowest_price_cent, pool_cent, first_segment_cent, excess_cent)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""", id, l.schemeVersionId(), l.ticketTypeId(), l.projectId(),
                    java.sql.Date.valueOf(l.fromDate()), l.lowestPriceCent(), l.poolCent(), l.firstSegmentCent(), l.excessCent());
        }
        return id;
    }

    /**
     * 超池文案（JDP2-25；2026-12-10 18DP 控制席判定第 6 点）：逐票「票名（综合体，第一段 X 元，池 Y 元，每份超出 Z 元，已批超出 W 元，自某日起）」，
     * 按日期排、最多列 5 张，多的写「等 N 张」，结尾按场合给。
     */
    static String overflowText(List<OverflowLine> lines, String ending) {
        List<String> listed = new ArrayList<>();
        for (OverflowLine l : lines.subList(0, Math.min(LISTED, lines.size()))) {
            listed.add(l.ticketName() + "（" + l.projectName() + "，第一段 " + RetroText.money(l.firstSegmentCent()) + "，池 "
                    + RetroText.money(l.poolCent()) + "，每份超出 " + RetroText.money(l.excessCent()) + "，已批超出 "
                    + RetroText.money(l.approvedExcessCent()) + "，自 " + RetroText.date(l.fromDate()) + "起）");
        }
        return "按这个改动，以下通票第一段应分合计会超过最不利一张票的可分配池：" + String.join("；", listed)
                + (lines.size() > LISTED ? "；等 " + lines.size() + " 张" : "") + "。" + ending;
    }

    // ponytail: 平台默认的配置与内部结算价每改一次要试全部可售通票×每个待生效日；票种多了慢，届时按受影响综合体再收窄。
    //   两个人同一秒各批一项、单看都不负、合起来负的不拦；要拦就在 change 前加一把 pg_advisory_xact_lock(hashtext('pass_pool_floor'))。
    private Found run(String projectId, String ticketTypeId, Runnable change) {
        // 外层事务已标只回滚（前面已有失败）时建不了保存点；这次改动反正不会落库，不试。
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && Boolean.TRUE.equals(new TransactionTemplate(transactions).execute(TransactionStatus::isRollbackOnly))) {
            return null;
        }
        TransactionTemplate savepoint = new TransactionTemplate(transactions);
        savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        return savepoint.execute(status -> {
            status.setRollbackOnly();
            change.run();
            Found found = new Found(new LinkedHashMap<>(), new LinkedHashMap<>());
            collect(found, trial.unitPools(projectId, ticketTypeId, null));
            Instant now = Instant.now();
            TreeMap<LocalDate, List<Runnable>> due = new TreeMap<>();
            for (SingleRowConfig cfg : PROMOTED) {
                for (DatedRow row : configs.listScheduledSingleRows(cfg)) {
                    due.computeIfAbsent(dayOf(row.effectiveFrom()), d -> new ArrayList<>())
                            .add(() -> configs.promoteScheduledSingleRow(cfg, row.id(), now));
                }
            }
            // 512-R1（JDP2-24）：已通告未生效方案的生效营业日、各期已批短期经营激励的到期营业日只试、不转正（升序累积，试到这天时此前的排期都已套上）。
            for (LocalDate day : jdbc.queryForList("""
                    SELECT (effective_at AT TIME ZONE ?)::date FROM ticket_distribution_scheme_versions WHERE status = 'notified' AND effective_at > now()
                    UNION SELECT (valid_until AT TIME ZONE ?)::date FROM pass_incentive_applications WHERE status = 'approved' AND valid_until > now()
                    """, LocalDate.class, LocalZone.ID.getId(), LocalZone.ID.getId())) {
                due.computeIfAbsent(day, d -> new ArrayList<>());
            }
            due.forEach((day, promotions) -> {
                promotions.forEach(Runnable::run);
                collect(found, trial.unitPools(projectId, ticketTypeId, day));
            });
            return found;
        });
    }

    /** 负池同一票种同一综合体只留最早那天（日子升序试，先到的即最早）；超池同一版本同一票种同一综合体留最大超出额、记最早那天。 */
    private static void collect(Found found, List<UnitPool> pools) {
        for (UnitPool u : pools) {
            if (u.negative()) {
                found.negative().putIfAbsent(u.ticketTypeId() + "|" + u.projectId(), u);
            } else if (u.overflow()) {
                found.overflow().merge(u.versionId() + "|" + u.ticketTypeId() + "|" + u.projectId(), u,
                        (first, later) -> later.excessCent() > first.excessCent() ? later.from(first.day()) : first);
            }
        }
    }

    private void requireNoNegative(Found found) {
        if (found == null || found.negative().isEmpty()) {
            return;
        }
        RetroText text = new RetroText(jdbc);
        List<String> lines = new ArrayList<>();
        for (UnitPool n : found.negative().values()) {
            if (lines.size() == LISTED) {
                break;
            }
            lines.add(n.ticketName() + "（" + (n.projectId() == null ? "全平台" : text.project(n.projectId())) + "，最低实付 "
                    + RetroText.money(n.lowestPriceCent()) + "，池差 " + RetroText.money(n.poolCent()) + "，自 " + RetroText.date(n.day()) + "起）");
        }
        throw ApiException.conflict("PASS_POOL_NEGATIVE", "按这个改动，以下通票最不利的一张票可分配池会变成负数，不能改："
                + String.join("；", lines) + (found.negative().size() > LISTED ? "；等 " + found.negative().size() + " 个" : ""));
    }

    /** 超池明细按日期排（同日按试算先后）。 */
    private List<OverflowLine> lines(Collection<UnitPool> pools) {
        RetroText text = new RetroText(jdbc);
        return pools.stream().sorted(Comparator.comparing(UnitPool::day))
                .map(u -> new OverflowLine(u.ticketTypeId(), u.ticketName(), u.projectId(),
                        u.projectId() == null ? "全平台" : text.project(u.projectId()), u.versionId(), u.lowestPriceCent(),
                        u.firstSegmentCent(), u.poolCent(), u.excessCent(), u.approvedCapCent(), u.day()))
                .toList();
    }

    /**
     * 单行配置改动（草案置待生效、生效行下线）的试算范围：赠送权益预估成本＝项目、票种；渠道费两层＝项目；门票综合服务费＝项目、票种，
     * 带商户的不试（通票取服务费时商户为空，碰不到）；别的配置不涉通票池，不试（返回 null）。
     */
    private String[] scope(SingleRowConfig cfg, String id) {
        if (!POOL_CONFIGS.contains(cfg)) {
            return null;
        }
        boolean byTicket = cfg != SingleRowConfig.CHANNEL_FEE;
        List<String[]> rows = jdbc.query("SELECT project_id, " + (byTicket ? "ticket_type_id" : "NULL") + ", "
                + (cfg == SingleRowConfig.COMPREHENSIVE_SERVICE_FEE ? "merchant_id" : "NULL") + " FROM " + cfg.table() + " WHERE id = ?",
                (rs, i) -> new String[] {rs.getString(1), rs.getString(2), rs.getString(3)}, id);
        return rows.isEmpty() || rows.getFirst()[2] != null ? null : rows.getFirst();
    }

    /** 发起档：单行配置改动先报负池，再返回超池明细（不试的配置返回空表）；第十八批 DP 段第 512 条 512-R2 提交申请也按此取。 */
    public List<OverflowLine> overflowsOfConfigRow(SingleRowConfig cfg, String id, Runnable change) {
        String[] scope = scope(cfg, id);
        return scope == null ? List.of() : overflows(scope[0], scope[1], change);
    }

    /** 配置草案落草案（发起档）：草案置待生效试一次，负池 409、超池返回明细（照存、照送审）。 */
    public List<OverflowLine> requireDraft(SingleRowConfig cfg, String draftId, String actorId) {
        return overflowsOfConfigRow(cfg, draftId, () -> configs.scheduleSingleRowDraft(cfg, draftId, actorId, Instant.now()));
    }

    /** 内部结算价目录草案落草案（发起档）；按件计的票种分布在各综合体，范围不限。 */
    public List<OverflowLine> requireCatalogDraft(String draftId, String actorId) {
        return overflows(null, null, () -> configs.scheduleInternalPriceItemDraft(draftId, actorId, Instant.now()));
    }

    /** 512-R1 生效档：配置草案复核转正（置待生效）；改动类型即配置类型（channel_fee、comprehensive_service_fee、pass_gift_cost）。 */
    public void approveDraft(SingleRowConfig cfg, String draftId, String actorId) {
        String[] scope = scope(cfg, draftId);
        if (scope != null) {
            requireWithinPool(cfg.configType(), draftId, scope[0], scope[1],
                    () -> configs.scheduleSingleRowDraft(cfg, draftId, actorId, Instant.now()));
        }
    }

    /** 512-R1 生效档：生效行下线（赠送权益预估成本特例下线回落更粗的版本），改动类型 pass_gift_cost_archive。 */
    public void archiveConfigRow(SingleRowConfig cfg, String id, Runnable change) {
        String[] scope = scope(cfg, id);
        if (scope != null) {
            requireWithinPool(cfg.configType() + "_archive", id, scope[0], scope[1], change);
        }
    }

    /** 512-R1 生效档：内部结算价目录草案复核转正，或最高权限本人提交即生效。 */
    public void approveCatalogDraft(String draftId, String actorId) {
        requireWithinPool("internal_price_item", draftId, null, null,
                () -> configs.scheduleInternalPriceItemDraft(draftId, actorId, Instant.now()));
    }

    private static LocalDate dayOf(LocalDate effectiveFrom) {
        return effectiveFrom == null ? LocalDate.MIN : effectiveFrom;
    }
}
