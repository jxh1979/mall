package com.complex.platform.settlement;

// 文件版本：V0.01

import com.complex.platform.common.api.ApiException;
import com.complex.platform.settlement.JdbcSettlementConfigWriteRepository.DatedRow;
import com.complex.platform.settlement.JdbcSettlementConfigWriteRepository.SingleRowConfig;
import com.complex.platform.settlement.PassPoolTrialService.NegativePool;
import com.complex.platform.ticketing.PassPoolFloorPort;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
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
 */
@Service
public class PassPoolFloorGuard implements PassPoolFloorPort {

    private static final List<SingleRowConfig> POOL_CONFIGS =
            List.of(SingleRowConfig.PASS_GIFT_COST, SingleRowConfig.CHANNEL_FEE, SingleRowConfig.COMPREHENSIVE_SERVICE_FEE);
    private static final List<SingleRowConfig> PROMOTED = List.of(SingleRowConfig.PASS_GIFT_COST, SingleRowConfig.CHANNEL_FEE,
            SingleRowConfig.COMPREHENSIVE_SERVICE_FEE, SingleRowConfig.INTERNAL_PRICE_ITEM);
    private static final int LISTED = 5;

    private final PassPoolTrialService trial;
    private final JdbcSettlementConfigWriteRepository configs;
    private final PlatformTransactionManager transactions;
    private final JdbcTemplate jdbc;

    public PassPoolFloorGuard(PassPoolTrialService trial, JdbcSettlementConfigWriteRepository configs,
                              PlatformTransactionManager transactions, JdbcTemplate jdbc) {
        this.trial = trial;
        this.configs = configs;
        this.transactions = transactions;
        this.jdbc = jdbc;
    }

    // ponytail: 平台默认的配置与内部结算价每改一次要试全部可售通票×每个待生效日；票种多了慢，届时按受影响综合体再收窄。
    //   两个人同一秒各批一项、单看都不负、合起来负的不拦；要拦就在 change 前加一把 pg_advisory_xact_lock(hashtext('pass_pool_floor'))。
    @Override
    public void requireNonNegative(String projectId, String ticketTypeId, Runnable change) {
        // 外层事务已标只回滚（前面已有失败）时建不了保存点；这次改动反正不会落库，不试。
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && Boolean.TRUE.equals(new TransactionTemplate(transactions).execute(TransactionStatus::isRollbackOnly))) {
            return;
        }
        TransactionTemplate savepoint = new TransactionTemplate(transactions);
        savepoint.setPropagationBehavior(TransactionDefinition.PROPAGATION_NESTED);
        Map<String, NegativePool> found = savepoint.execute(status -> {
            status.setRollbackOnly();
            change.run();
            Map<String, NegativePool> earliest = new LinkedHashMap<>();
            keepEarliest(earliest, trial.negativePools(projectId, ticketTypeId, null));
            Instant now = Instant.now();
            TreeMap<LocalDate, List<Runnable>> due = new TreeMap<>();
            for (SingleRowConfig cfg : PROMOTED) {
                for (DatedRow row : configs.listScheduledSingleRows(cfg)) {
                    due.computeIfAbsent(dayOf(row.effectiveFrom()), d -> new ArrayList<>())
                            .add(() -> configs.promoteScheduledSingleRow(cfg, row.id(), now));
                }
            }
            due.forEach((day, promotions) -> {
                promotions.forEach(Runnable::run);
                keepEarliest(earliest, trial.negativePools(projectId, ticketTypeId, day));
            });
            return earliest;
        });
        if (found == null || found.isEmpty()) {
            return;
        }
        RetroText text = new RetroText(jdbc);
        List<String> lines = new ArrayList<>();
        for (NegativePool n : found.values()) {
            if (lines.size() == LISTED) {
                break;
            }
            lines.add(n.ticketName() + "（" + (n.projectId() == null ? "全平台" : text.project(n.projectId())) + "，最低实付 "
                    + RetroText.money(n.lowestPriceCent()) + "，池差 " + RetroText.money(n.poolCent()) + "，自 " + RetroText.date(n.day()) + "起）");
        }
        throw ApiException.conflict("PASS_POOL_NEGATIVE", "按这个改动，以下通票最不利的一张票可分配池会变成负数，不能改："
                + String.join("；", lines) + (found.size() > LISTED ? "；等 " + found.size() + " 个" : ""));
    }

    /**
     * 单行配置改动（草案置待生效、生效行下线）的试算范围：赠送权益预估成本＝项目、票种；渠道费两层＝项目；门票综合服务费＝项目、票种，
     * 带商户的不试（通票取服务费时商户为空，碰不到）；别的配置不涉通票池，不试。
     */
    public void requireConfigRow(SingleRowConfig cfg, String id, Runnable change) {
        if (!POOL_CONFIGS.contains(cfg)) {
            return;
        }
        boolean byTicket = cfg != SingleRowConfig.CHANNEL_FEE;
        List<String[]> rows = jdbc.query("SELECT project_id, " + (byTicket ? "ticket_type_id" : "NULL") + ", "
                + (cfg == SingleRowConfig.COMPREHENSIVE_SERVICE_FEE ? "merchant_id" : "NULL") + " FROM " + cfg.table() + " WHERE id = ?",
                (rs, i) -> new String[] {rs.getString(1), rs.getString(2), rs.getString(3)}, id);
        if (rows.isEmpty() || rows.getFirst()[2] != null) {
            return;
        }
        requireNonNegative(rows.getFirst()[0], rows.getFirst()[1], change);
    }

    /** 配置草案批准为待生效（落草案与复核批准共用）。 */
    public void requireDraft(SingleRowConfig cfg, String draftId, String actorId) {
        requireConfigRow(cfg, draftId, () -> configs.scheduleSingleRowDraft(cfg, draftId, actorId, Instant.now()));
    }

    /** 内部结算价目录草案批准为待生效；按件计的票种分布在各综合体，范围不限。 */
    public void requireCatalogDraft(String draftId, String actorId) {
        requireNonNegative(null, null, () -> configs.scheduleInternalPriceItemDraft(draftId, actorId, Instant.now()));
    }

    /** 同一票种同一综合体只留最早那天（生效日升序试，先到的即最早）。 */
    private static void keepEarliest(Map<String, NegativePool> earliest, List<NegativePool> pools) {
        pools.forEach(n -> earliest.putIfAbsent(n.ticketTypeId() + "|" + n.projectId(), n));
    }

    private static LocalDate dayOf(LocalDate effectiveFrom) {
        return effectiveFrom == null ? LocalDate.MIN : effectiveFrom;
    }
}
