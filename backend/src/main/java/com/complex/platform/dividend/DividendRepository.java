package com.complex.platform.dividend;

// 文件版本：V0.17

import com.complex.platform.common.api.PageResponse;
import com.complex.platform.dividend.DividendRecords.DividendPlanRecord;
import com.complex.platform.dividend.DividendRecords.DividendStatementLineRecord;
import com.complex.platform.dividend.DividendRecords.DividendStatementRecord;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** 持股分红仓储：方案配置 / 计算单头（状态机列更新） / 明细行（仅追加） / 三来源期间取数。 */
public interface DividendRepository {

    // ── 方案配置 ──────────────────────────────────────────────
    List<DividendPlanRecord> listPlans(String merchantId);

    Optional<DividendPlanRecord> findPlanById(String id);

    /**
     * 234-R1（BSM:521「已发生的业务一律按当时生效的版本计算」）：该商户在 date 已生效的版本——已批准（active/ended）且生效起始日不晚于 date 的版本里
     * 生效起始日最大的一个；它是 active 才返回（ended＝自那天起停用）。
     */
    Optional<DividendPlanRecord> findPlanInForce(String merchantId, java.time.LocalDate date);

    /** 234-R1：各商户在 date 已生效且未停用的版本（同 {@link #findPlanInForce} 口径），按商户排序。 */
    List<DividendPlanRecord> listPlansInForce(java.time.LocalDate date);

    /** 插入方案版本；撞同商户同一生效起始日的已批准版本或同商户已有待审批版本（部分唯一索引）返回 false。 */
    boolean insertPlan(DividendPlanRecord plan);

    /** 234-R1：待审批版本写回复核单号。 */
    void setPlanReviewId(String id, String reviewId);

    /** 234-R1：审批结果落版本行；只改待审批且复核单号相符的行，返回行数。版本行批准后不再改。 */
    int decidePlan(String id, String reviewId, String status, String decidedBy, Instant decidedAt);

    // ── V309 自定义扣除项（方案级配置，随方案整表替换）────────────────────────
    /** 某方案的自定义扣除项（按 sort_order 升序）；供读方案与算式取数。 */
    List<DividendRecords.DividendCustomDeductionRecord> listCustomDeductions(String planId);

    /** 整表替换某方案的自定义扣除项（先删后插）；配置改动不影响历史单（历史靠算式明细快照）。 */
    void replaceCustomDeductions(String planId, List<DividendRecords.DividendCustomDeductionRecord> items);

    // ── 计算单 ────────────────────────────────────────────────
    /** 第十八批 DF 段 459-R2：merchantIds 不为 null 时只取这些商户的单（空集合取不到），null 不收窄。 */
    PageResponse<DividendStatementRecord> pageStatements(
            String merchantId, String kind, String periodLabel, String status, int page, int pageSize,
            java.util.Collection<String> merchantIds);

    Optional<DividendStatementRecord> findStatementById(String id);

    /** 同商户同类别同期的未作废计算单（uq_dividend_statements_period 谓词同款）。 */
    Optional<DividendStatementRecord> findActiveStatement(String merchantId, String kind, String periodLabel);

    /**
     * V303 亏损结转期初累计：该商户 period_start 之前最近一张已结（approved/paid）正式单的
     * loss_carryforward_after_cent；无则 0。累计不另建可变台账——已结正式单快照即账本，
     * 天然幂等（draft/preview/voided 不计）+ voided 自动回滚。
     */
    long priorLossCarryforwardCent(String merchantId, java.time.LocalDate periodStart);

    void insertStatement(DividendStatementRecord statement);

    void insertLine(DividendStatementLineRecord line);

    /** 明细行按单读取；merchantId 非空时叠加商户归属谓词（商户 scope 纵深）。 */
    List<DividendStatementLineRecord> listLines(String statementId, String merchantId);

    // 仅更新状态机/审批留痕列（金额列冻结：本仓储不提供任何金额列 UPDATE）。
    // C-1 资金安全：每条 UPDATE 都带期望前态谓词（乐观守卫），返回影响行数；
    // 0 行 = 并发下状态已被他人变更，调用方必须按业务冲突处理，禁止盲改。

    /** 作废：仅 preview/draft/rejected 可作废（进入审批流的单不作废）。返回影响行数。 */
    int markVoided(String id, String actor, Instant now);

    /** draft → pending_review。返回影响行数（0=当前非 draft）。 */
    int markSubmitted(String id, String actor, Instant now);

    /** pending_review → approved。返回影响行数（0=当前非 pending_review）。 */
    int markApproved(String id, String actor, String arApItemId, Instant now);

    /** pending_review → rejected（落 rejected_by/rejected_at）。返回影响行数（0=当前非 pending_review）。 */
    int markRejected(String id, String actor, String reason, Instant now);

    /** approved → paid。返回影响行数（0=当前非 approved）。 */
    int markPaid(String id, String actor, Instant now);

    // ── V304 发放保护线留存·释放 ──────────────────────────────
    /** 释放台账入库；uq(statement_id) 冲突（同一计算单重复释放）返回 false。 */
    boolean insertReserveRelease(DividendRecords.DividendReserveReleaseRecord release);

    /**
     * 待释放/已释放留存台账分页：有留存的正式单（approved/paid + reserve_withheld_cent>0）LEFT JOIN 释放台账。
     * releasedFilter：'pending'=仅待释放 / 'released'=仅已释放 / null=全部；merchantId 非空叠加商户谓词；
     * merchantIds 不为 null 时只取这些商户（空集合取不到，第十八批 DF 段 459-R2）。
     */
    PageResponse<DividendRecords.DividendReserveLedgerRecord> pageReserveLedger(
            String merchantId, String releasedFilter, int page, int pageSize, java.util.Collection<String> merchantIds);

    /** 自动释放候选：待释放留存（approved/paid + reserve>0 + 未释放）+ 所属方案释放规则，供定时作业判到期。 */
    List<DividendRecords.DividendReserveReleaseCandidateRecord> listReserveReleaseCandidates();

    // ── 三来源期间取数（成本侧走 InventoryRepository.sumOutboundCost，不在本仓储）──
    /** 酒吧实收：bar_bill_settlements 结账流水（reversed=false），settled_at 落窗口（revenue.net 商户行级同谓词区间版）。 */
    long sumBarRevenueCent(String merchantId, Instant from, Instant to);

    /**
     * 第十八批 V 段第 159 条 159-R10（BSM:1777「每月另出一张只读的预览单，让主理人提前看到当月大致情况（预览只能看，不参与审批、不发放）」
     * 「标记完成即自动生成」）：preview 为真时，尚未月结定格（扣留数未定）的服务费分项暂不计、不拦；商品收入来源未定照旧拦。
     * preview 为假即三参版（BSM:1076「月结定格的扣留部分，扣留金额计入该商户营业额、抽成基数与分红净利润基数」，正式单照旧要求月结定格）。
     */
    default long sumBarRevenueCent(String merchantId, Instant from, Instant to, boolean preview) {
        return sumBarRevenueCent(merchantId, from, to);
    }

    /** 酒吧退款：bar_bill_adjustments(adjustment_type='refund') 经 bar_bills 归商户，refunded_at 落窗口。 */
    long sumBarRefundCent(String merchantId, Instant from, Instant to);

    /**
     * FS-015 已核销门票结算额：期间内已确认（confirmed/settled）月度分账单上该商户明细 final_amount_cent 合计
     * （单一酒吧门票直付额 + 通票池分配额；未核销票款、通票未核销减除额、退票均不在其中）。
     */
    long sumTicketSettledCent(String merchantId, java.time.LocalDate periodStart, java.time.LocalDate periodEnd);

    /** 第十八批 DH 段第 395 条 E1-R11（追-59、追-115）：期间内已确认月度分账单上该商户的门票追溯行（单店直付、池分账）合计，不进上一项。 */
    default long sumTicketRetroCent(String merchantId, java.time.LocalDate periodStart, java.time.LocalDate periodEnd) {
        return 0L;
    }

    /** 同上那几行的说明：「支付通路费，所属 2026 年 11 月，共 1 份」。 */
    default String ticketRetroNote(String merchantId, java.time.LocalDate periodStart, java.time.LocalDate periodEnd) {
        return "";
    }

    /** 第十八批 BR 段 274-R1：营业日落在 [from, to] 的游乐域内结算行（该商户为实际提供方）金额合计，settled 为正、reversed 为负。 */
    default long sumAmusementDomainSettledCent(String merchantId, java.time.LocalDate from, java.time.LocalDate to) {
        return 0L;
    }

    /**
     * 第十八批 DQ 段第 620 条 620-R1（看-13「没收的酒吧定金是酒吧收入，应该做分红净利润」；BSM:1062「因爽约、超时取消或到店未达最低消费而没收的定金，按爽约
     * 发生当日所属的营业日归属账期」）：没收时点落在 [from, to) 的该商户订台定金合计，与营业额抽成基数同口径同窗；没收不设冲正（BSM:1062「已成功退还或没收的定金
     * 保留原结果」）。
     */
    default long sumForfeitedBarDepositCent(String merchantId, Instant from, Instant to) {
        return 0L;
    }

    /**
     * 第 1104 条（BSM:1715「管理费部分归该酒吧商户收入并计入其净利润基数」；BSM:1139「归属月份按服务完成时点所在营业日确定」）：该酒吧完成时点落在 [from, to)
     * 的服务点单管理费合计。
     */
    default long sumCompletedServiceMgmtFeeCent(String merchantId, Instant from, Instant to) {
        return 0L;
    }

    /**
     * 第十八批 DQ 段第 530 条 530-R1（追-179「原单该进，登记另改；差额跟原单」；BSM:1760「跨月退款和调整在当期生成冲正」）：台账所属月（yyyy-MM）在 months 内、
     * 往来对方是该商户的通票送酒结算款——兑付时平台按内部结算价挂的应付为正、冲正时挂的对冲应收为负；内部结算价追溯台账行不在内（另按 gift_drink 取追溯）。
     */
    default long sumPassDrinkSettlementCent(String merchantId, List<String> months) {
        return 0L;
    }

    /** FS-015 期间内尚无已确认（confirmed/settled）月度分账单的月份（yyyy-MM；缺单或超池待特批 draft）。 */
    List<String> listUnconfirmedTicketSettlementMonths(List<String> months);

    /** FS-013/FS-015 单一酒吧门票综合服务费：该酒吧计费月落在期间内的月应收总额合计（按售出月、退票剔除后封顶）。 */
    long sumSingleBarServiceFeeCent(String merchantId, java.time.LocalDate periodStart, java.time.LocalDate periodEnd);

    /** 第十八批 DH 段第 395 条 SVC-R7：上一项里属于追溯的部分（执行月就是计费月的），供说明「其中追溯 x 元」。 */
    default long sumSingleBarServiceFeeRetroIncludedCent(String merchantId, java.time.LocalDate periodStart, java.time.LocalDate periodEnd) {
        return 0L;
    }

    /**
     * SVC-R7（追-59、追-114、追-115、追-124）：会计月落在期间内的门票综合服务费改计，按所属计费月与种类各一行；第十八批 DU 段第 517 条起另有跨月退票的
     * 原锁定费部分（退票调整）。
     */
    default List<ServiceFeeRetroLine> listSingleBarServiceFeeRetro(String merchantId, java.time.LocalDate periodStart, java.time.LocalDate periodEnd) {
        return List.of();
    }

    /**
     * 改计一行：amountCent 正＝补收、负＝退回；kind 同 SingleBarServiceFeeService.RetroLine——retro 追溯差额、reversal 退票里追溯冲回的部分、refund 跨月退票的
     * 原锁定费部分（第十八批 DU 段第 517 条）、late 渠道晚到的单落进已过账月份的部分（第 513 条）。
     */
    record ServiceFeeRetroLine(java.time.LocalDate billingMonth, String kind, long amountCent) {
        /** 「门票综合服务费追溯补收（所属 2026 年 11 月）」「……追溯退回（……）」「……追溯冲回（……）」「门票综合服务费退票调整（……）」（JDU-05）。 */
        public String note() {
            return "门票综合服务费" + ("refund".equals(kind) ? "退票调整" : "late".equals(kind) ? "渠道晚到补收"
                    : "追溯" + ("reversal".equals(kind) ? "冲回" : amountCent < 0 ? "退回" : "补收"))
                    + "（所属 " + billingMonth.getYear() + " 年 " + billingMonth.getMonthValue() + " 月）";
        }
    }

    // ── V507 FS-014 依法可分配金额 ─────────────────────────────
    Optional<DividendRecords.DividendLegalConfirmationRecord> findLegalConfirmation(String merchantId, String periodLabel);

    /** 同商户同期重登记覆盖（uq(merchant_id, period_label)）。 */
    void upsertLegalConfirmation(DividendRecords.DividendLegalConfirmationRecord confirmation);

    /** 费用净额：V297 merchant_expense_entries 按月份桶 + 计入类别分类型汇总（冲销行为负值自然抵减）。 */
    List<DividendRecords.ExpenseTypeSumRecord> sumExpenseByType(
            String merchantId, List<String> months, List<String> expenseTypes);

    /** 第十八批 DH 段第 395 条 EC-R10 五（EC-Q5a-9、EC-Q5a-10）：这几个月费用台账里离职员工提成追收转坏账加回、撤销减回的人工行，每行「说明＋金额 元」。 */
    default List<String> retroBadDebtLaborNotes(String merchantId, List<String> months) {
        return List.of();
    }

    // ── V616 210-R3 该期税费与第十八批裁决 42 出单闸（经营主体同 210-R1 口径：生效绑定的运营主体，否则商户档案上的经营主体）──
    /**
     * 方案商户经营主体已生效（approved）、所属期末月落在 months 内的税费实际申报金额，按税种汇总（按季申报的整季计入季末那个月）。第十八批 DS 段第 626 条
     * 626-R1：企业所得税年度汇算不按末月整额计入，只把与年内已生效登记的差额计入汇算批准当月所在期（多退少补）。
     */
    List<DividendRecords.PeriodTaxSumRecord> sumEntityTaxByType(String merchantId, List<String> months);

    /** months 中没有被方案商户经营主体任一已生效申报登记的所属期（首月～末月）覆盖的月份，升序。 */
    List<String> listMonthsWithoutApprovedTax(String merchantId, List<String> months);

    /**
     * months 中该商户没作废的合同租金计划还没出账，或出了账还没自动挂接进费用台账的月份，升序。挂接后被红冲、费用台账里还没冲掉
     * （冲正行没挂接，财务也没手工冲销）的也算。车位月租不进费用台账，不算。第 1112 条：获赠停车抵免券用掉了还没月结入账，或入了账还没挂接的月份也算。
     * 第 1201 条：这几种费用有退款在该月退成、还没冲进台账的也算。第 1207 条：按单价收的物业费能出还没出账，或出了还没挂接的也算。
     * 第 1263 条：约定独表实费代收的能源费没抄、没登记、没核结，或核结了还没挂接的也算；0 元核结算办完。
     */
    List<String> listMonthsWithUnattachedContractFees(String merchantId, List<String> months);

    // ── V616 211-R1 整期暂不分红／暂缓分红登记（第十八批裁决 43）──
    /** 该商户该期间未恢复的登记（同一商户同一期间至多一条）。 */
    Optional<DividendRecords.DividendPeriodHoldRecord> findOpenHold(String merchantId, String periodLabel);

    Optional<DividendRecords.DividendPeriodHoldRecord> findHoldById(String id);

    /** 新登记；该商户该期间已有未恢复的登记（部分唯一索引）返回 false。 */
    boolean insertHold(DividendRecords.DividendPeriodHoldRecord hold);

    /** 恢复暂缓分红：只改未恢复的 defer 行，返回改动行数。 */
    int liftHold(String id, String actor, String liftResult, Instant now);

    /** 全部登记，最近登记在前。 */
    List<DividendRecords.DividendPeriodHoldRecord> listHolds();

    // ── V644 243-R1 酒吧关停结算（BSM:1787）──
    /** 已登记关停结算的商户与其关店最后营业日（出单按此取方案版本、查五类最终标记）。default 返回空兼容既有测试双子。 */
    default java.util.Map<String, java.time.LocalDate> closeoutClosedDates() {
        return java.util.Map.of();
    }

    /** 第 811 条：有未核实通过、或退租驳回后待财务复核的关停单。 */
    default boolean hasUnverifiedCloseout(String merchantId) {
        return false;
    }
}
