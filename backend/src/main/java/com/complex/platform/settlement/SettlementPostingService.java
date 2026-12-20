package com.complex.platform.settlement;

// 文件版本：V0.07

import com.complex.platform.common.money.MoneyRounding;
import com.complex.platform.finance.ArApItemRecord;
import com.complex.platform.finance.FinanceService;
import com.complex.platform.finance.dto.ArApItemRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.YearMonth;
import java.util.List;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 结算重构批2-4：月度分账结算单 <b>过账</b> 到 finance 应付台账（ar_ap_items）。
 *
 * <p>与计算引擎 {@link TicketDistributionSettlementService} 解耦：引擎算+校验+写 confirmed，过账单独触发（月度作业或网关端点）。
 * 本服务不改引擎算法。
 *
 * <p>过账口径（照 bar 域 createPayableForGiftSettlement 范式）：
 * <ul>
 *   <li>仅对 status='confirmed' 的结算单过账（其余状态拒绝并说明）；</li>
 *   <li>遍历 settlement_items（status='draft' 且 final_amount_cent≠0）→ 正额生成
 *       ar_ap_items（direction='payable'、source_type='ticket_distribution'、source_id=明细 id、
 *       counterparty_id=酒吧 merchant、amount=final_amount_cent）；FS-021-R1 负额生成该酒吧的单独追收应收
 *       （direction='receivable'、source_type='ticket_distribution_recovery'、amount=|final|，不与应付轧差）
 *       → 回写 ar_ap_item_id + status='posted'；final=0 天然跳过（不取入待过账集）；</li>
 *   <li>FS-021-R4：每条往来的到期日按该钱路财务指定付账日、异议期与银行工作日推算并固化（internal_payable_schedules），
 *       规则或日历缺失即拒绝过账、账单保持 confirmed；付款时点的项目（异议期按项目、收款方专区可见、换账户审批）取往来对方
 *       所属项目——生产月结出平台单（project_id 为空），明细取商户所属项目、服务费取计费月项目；</li>
 *   <li>第十八批 AI 段 214-R1、214-R2（第十八批裁决 51）：明细之后按业态份额行挂娱乐平台公司与各域主管公司之间的组合通票往来——域间份额、餐饮零售代付、
 *       原月已过账后撤销的追收与到期未核销归属各自分笔（BSM:755「不得轧差」）；归属主体未定即整单拒绝、一笔不挂；</li>
 *   <li>全部明细 posted 后 → 结算单 status='settled'、settled_at=now；</li>
 *   <li>幂等：明细 status='posted' 已过即跳过；ar_ap 唯一索引 (direction,source_type,source_id) +
 *       PK=arap_&lt;明细 id&gt; 双保险，重复过账不产生第二条应付。</li>
 * </ul>
 *
 * <p><b>D7 超额 C 口径（甲标签法）</b>：仅当 bill <b>超池</b>（超池额 pool_overflow_cent &gt; 0）时，
 * 对<b>第一段明细</b>（固定金额／固定单价）两段拆——超额 {@code excess_i} 按本单第一段明细金额占比累计额差分分摊超池额（Σexcess＝超池额），
 * 过 {@code platform_incentive_subsidy}（L3 娱乐平台公司承担，独立幂等前缀 {@code settle-pis-} 防与 td 行撞）、
 * 池内额 {@code pool_i = a_i-excess_i} 过 {@code ticket_distribution}（项目公司承担）。
 * 第二段、专属直付 item（exclusive_full）永不拆、全额 ticket_distribution；未超池 bill 完全现状（单条）。
 *
 * <p>第 75 条（ENUM L52「超池的判定与审批一律在事前完成，结算环节不再设“超池待审批”」「超出部分由娱乐平台公司承担」）：
 * 超池单与普通单一样 confirmed 即可过账，不设结算期审批；超出部分照上述两段拆由娱乐平台公司承担。
 *
 * <p>状态流转：结算单 confirmed →（本服务过账）settled；
 * 明细 draft →（本服务过账）posted。
 */
// ponytail: 过账直接调 FinanceService.createArApItem(public，与 bar 域 createPayableForGiftSettlement 同底层)。
//   不复用 bar 域 BarReceivableLedgerService——该接口 package-private 且签名吃 bar 领域记录，跨域耦合不划算。
@Service
public class SettlementPostingService {

    private static final String STATUS_CONFIRMED = "confirmed";
    private static final String METHOD_EXCLUSIVE_FULL =
            TicketDistributionSettlementService.METHOD_EXCLUSIVE_FULL;
    private static final String SOURCE_TICKET_DISTRIBUTION = "ticket_distribution";
    private static final String SOURCE_PLATFORM_INCENTIVE_SUBSIDY = "platform_incentive_subsidy";
    /** FS-021-R1：负额明细（向商户追回）过账为该商户的单独追收应收。 */
    static final String SOURCE_TICKET_DISTRIBUTION_RECOVERY = "ticket_distribution_recovery";
    /**
     * 第十八批 AI 段 214-R1、214-R2（ENUM:32「其余各域份额自收款之日起即为应付给对应域主管公司的款项」；BSM:749；BSM:755「不得轧差」；
     * ENUM:49「其一，到期未核销票款」）：组合通票各域份额的主体间往来——域间份额（正挂应付、负挂应收）、餐饮零售代付（娱乐平台公司按内部结算价
     * 直付商户的额，城市项目公司应还，正挂应收、负挂应付）、到期未核销归属（应付）。同名钱路须财务先定付账日规则（上线前配置前提）。
     */
    static final String SOURCE_PASS_DOMAIN_SHARE = "pass_domain_share";
    static final String SOURCE_PASS_DOMAIN_DIRECT_SETTLEMENT = "pass_domain_direct_settlement";
    static final String SOURCE_PASS_UNVERIFIED_ATTRIBUTION = "pass_unverified_attribution";
    /** 第一段两种方式（超池只由第一段合计高于份池产生，越池两段拆只对它们；第二段、专属直付与 R2 追收明细不拆）。 */
    private static final java.util.Set<String> FIRST_SEGMENT_METHODS = java.util.Set.of(
            TicketDistributionSettlementService.METHOD_BY_VENUE_PER_GUEST, TicketDistributionSettlementService.METHOD_BY_FIXED_AMOUNT);

    private final JdbcSettlementBillRepository repository;
    private final FinanceService financeService;
    private final com.complex.platform.evidence.AuditEventService auditEventService;
    private final SingleBarServiceFeeService singleBarServiceFees;
    private final InternalPayDayService payDays;
    private final com.complex.platform.common.BusinessDayResolver businessDays;
    private final TicketRetroEngine retroEngine;
    private final RetroLedger retroLedger;

    public SettlementPostingService(JdbcSettlementBillRepository repository, FinanceService financeService,
                                    com.complex.platform.evidence.AuditEventService auditEventService,
                                    SingleBarServiceFeeService singleBarServiceFees, InternalPayDayService payDays,
                                    com.complex.platform.common.BusinessDayResolver businessDays, TicketRetroEngine retroEngine,
                                    RetroLedger retroLedger) {
        this.repository = repository;
        this.financeService = financeService;
        this.auditEventService = auditEventService;
        this.singleBarServiceFees = singleBarServiceFees;
        this.payDays = payDays;
        this.businessDays = businessDays;
        this.retroEngine = retroEngine;
        this.retroLedger = retroLedger;
    }

    /**
     * 过账某结算单：仅 confirmed 单生效；遍历待过账明细挂 finance 应付、回写、全过后置 settled。
     * D7：超池 bill 对池明细走超额 C 口径两段拆（池内→ticket_distribution、超额→platform_incentive_subsidy）。
     *
     * @param billId 结算单 id
     * @return 本次实际过账（新建或幂等命中）的明细笔数
     */
    @Transactional
    public int postBill(String billId) {
        JdbcSettlementBillRepository.OverPoolContext ctx = repository.findOverPoolContext(billId);
        if (ctx == null) {
            throw com.complex.platform.common.api.ApiException.notFound(
                    "SETTLEMENT_BILL_NOT_FOUND", "结算账单不存在：" + billId);
        }
        // 仅 confirmed 过账：settled/reversed=不重复过。
        if (!STATUS_CONFIRMED.equals(ctx.status())) {
            throw com.complex.platform.common.api.ApiException.conflict(
                    "SETTLEMENT_BILL_NOT_CONFIRMED",
                    "只有已确认的账单才能过账；当前状态：" + ctx.status());
        }

        // 第十八批 AI 段 214-R1、214-R2：先核组合通票各域份额的归属主体，定不出即整单拒绝（明细与份额都在明细过账之前拦下，一笔不挂）。
        List<SharePosting> sharePostings = sharePostings(billId, ctx.attributedEntityId());
        boolean overPool = ctx.overPool();
        // 第十八批第 2 条(ENUM L52「娱乐平台公司确需让第一段合计高于池金额的……超出部分由娱乐平台公司承担」):超池额只由某几份第一段
        //   合计高于该份池产生;补贴合计恰为超池额,按本单第一段明细金额占比累计额差分拆到各家(可分配池里的未核销减除、未分配、暂挂、
        //   尾差与第二段分账都不在拆分基数里)。第一段明细全未核销时补贴无可拆。
        java.util.List<JdbcSettlementBillRepository.PostableItem> items = repository.findPostableItems(billId);
        long firstSegmentTotal = items.stream()
                .filter(i -> i.finalAmountCent() > 0 && FIRST_SEGMENT_METHODS.contains(i.distributionMethod()))
                .mapToLong(JdbcSettlementBillRepository.PostableItem::finalAmountCent).sum();
        long subsidyTotal = Math.min(ctx.pooledDistributedCent() - ctx.availablePoolCent(), firstSegmentTotal);
        long firstSegmentSoFar = 0L;

        // FS-021-R4（BSM L1673/L1683；DEC-R8-56/57/58）：每条钱路按财务指定付账日、异议期与银行工作日推算到期日并固化；
        //   规则或日历缺失即拒绝过账（账单保持 confirmed），不再填「今天+30 天」。分账按商户沿用同月赠饮的出账日，其他钱路按项目复用。
        java.time.Instant now = java.time.Instant.now();
        java.util.Map<String, InternalPayDayService.Schedule> schedules = new java.util.HashMap<>();
        ScheduleLookup schedule = (route, project, counterparty) -> {
            boolean perMerchant = SOURCE_TICKET_DISTRIBUTION.equals(route) || SOURCE_TICKET_DISTRIBUTION_RECOVERY.equals(route);
            String key = route + "|" + project + (perMerchant ? "|" + counterparty : "");
            return schedules.computeIfAbsent(key, k -> perMerchant
                    ? payDays.schedule(route, project, ctx.periodStart(), now, counterparty)
                    : payDays.schedule(route, project, ctx.periodStart(), now));
        };

        int posted = 0;
        for (var item : items) {
            String primaryArApId;
            long a = item.finalAmountCent();
            if (a < 0) {
                // FS-021-R1（BSM L755「一律按总额收付、收支两条线，不得轧差」）：负额＝向该商户追回，单独挂追收应收，不从任何应付里扣。
                primaryArApId = post("receivable", item.itemId(), item.merchantId(), -a,
                        SOURCE_TICKET_DISTRIBUTION_RECOVERY, "settle-tdr-", ctx.projectId(), item.payeeProjectId(), schedule);
            } else if (overPool && FIRST_SEGMENT_METHODS.contains(item.distributionMethod())) {
                // 超额 C 口径两段拆：pool_i(项目公司承担) + excess_i(L3 平台承担)，pool_i+excess_i=a_i 精确；Σexcess_i＝补贴合计。
                //   MoneyRounding 全程 BigDecimal，a×补贴合计不在 long 上溢出(对抗复核 risk1)。
                long before = firstSegmentSoFar;
                firstSegmentSoFar += a;
                long excessI = MoneyRounding.prorate(subsidyTotal, firstSegmentSoFar, firstSegmentTotal)
                        - MoneyRounding.prorate(subsidyTotal, before, firstSegmentTotal);
                long poolI = a - excessI;
                String tdId = poolI > 0
                        ? createPayable(item.itemId(), item.merchantId(), poolI, SOURCE_TICKET_DISTRIBUTION, "settle-td-",
                                ctx.projectId(), item.payeeProjectId(), schedule)
                        : null;
                String pisId = excessI > 0
                        ? createPayable(item.itemId(), item.merchantId(), excessI, SOURCE_PLATFORM_INCENTIVE_SUBSIDY,
                                "settle-pis-", ctx.projectId(), item.payeeProjectId(), schedule)
                        : null;
                // 明细一列 ar_ap_item_id 回写以池内行为主键；availablePool=0 全超额时回写补贴行（tdId=null）。
                primaryArApId = tdId != null ? tdId : pisId;
            } else {
                // 未超池 or 专属直付 or 追收明细中的正额：单条 ticket_distribution 全额。
                primaryArApId = createPayable(item.itemId(), item.merchantId(), a, SOURCE_TICKET_DISTRIBUTION, "settle-td-",
                        ctx.projectId(), item.payeeProjectId(), schedule);
            }
            // 回写仅当仍 draft（并发下另一过账已置 posted 则 0 行，跳过，不重复）。
            repository.markItemPosted(item.itemId(), primaryArApId);
            posted++;
        }

        // 第十八批 AI 段 214-R1、214-R2（ENUM:32「其余各域份额自收款之日起即为应付给对应域主管公司的款项」；BSM:749「其份额由跨域组合通票的收款主体
        //   （娱乐平台公司）直接与实际提供的餐饮、零售商户结算」；BSM:755「一律按总额收付、收支两条线，不得轧差」；ENUM:49「其一，到期未核销票款」；
        //   第十八批裁决 51）：台账项目取结算单项目，付款时点项目平台单取唯一启用综合体（同月结 dayProject 口径）。
        String shareProject = ctx.projectId() != null ? ctx.projectId() : businessDays.soleProject();
        for (SharePosting p : sharePostings) {
            post(p.direction(), p.sourceId(), p.entityId(), p.amountCent(), p.sourceType(), p.prefix(), ctx.projectId(), shareProject,
                    schedule);
        }
        postRetroLines(billId, ctx, shareProject);

        // FS-013（BSM L755「单店门票综合服务费按前述计费月汇总后的应收总额另行收取，同样走三个付账日……平台内部各主体之间的
        //   应收应付，一律按总额收付、收支两条线，不得轧差」）：本单所属项目×月份的单店服务费计费月，按 min(Σ未退票逐票费, 锁定封顶)
        //   各挂一笔酒吧应收，与上面的票款应付分别收付；0 元不挂。台账与付款时点的项目取计费月锁定的售票项目（平台单不丢项目）。
        for (var month : singleBarServiceFees.lockUnpostedMonths(billId)) {
            long total = singleBarServiceFees.monthTotal(month.id());
            if (total > 0L) {
                String receivable = post("receivable", month.id(), month.barMerchantId(), total,
                        SingleBarServiceFeeService.SOURCE_TYPE, "settle-sbf-", month.projectId(), month.projectId(), schedule);
                singleBarServiceFees.markPosted(month.id(), receivable);
            }
        }

        // 全部待过账明细清零 → 置 settled（幂等：markBillSettled 仅当仍 confirmed 生效）。
        if (!repository.hasUnpostedItems(billId)) {
            repository.markBillSettled(billId);
        }
        return posted;
    }

    /**
     * 第十八批 AI 段 214-R1、214-R2：本单各业态份额行要挂的组合通票往来（source_id＝结算单 id「|」业态，追收再加「|rcv」、到期未核销加「|ue」）：
     * 域间份额正挂应付、负挂应收；餐饮零售行按内部结算价应直付额（娱乐平台公司代城市项目公司直付商户，BSM:749）正挂应收、负挂应付；追收同规则另挂；
     * 到期未核销归属挂应付。酒吧行这几列恒 0，不挂。
     * 第十八批 DT 段第 504 条 504-R2、第 525 条 525-R1（ENUM:32；ENUM:195「未指定的不得开通任何结算与分账」；BSM:755「不得轧差」；追-83「差额跟正款走」）：
     * 「其他」行按商户档案主管公司挂，source_id 再拼「|主管公司」；娱乐平台公司按内部结算价直付商户的额由主管公司还（代付回收，同餐饮零售）；主管公司就是
     * 娱乐平台公司（attributedEntityId）的不挂，不出现自己对自己的往来；没有主管公司的整单 409。
     */
    // ponytail: 生产月结只出平台单（SettlementMonthlyJob settleMonth(null, month)），启用综合体不止一个时餐饮零售归属主体本就为空，本闸会令整单（含酒吧应付）
    //   不能过账，上限同 176-R2、189-R1；届时须先把份额按项目拆。
    private List<SharePosting> sharePostings(String billId, String attributedEntityId) {
        List<SharePosting> out = new java.util.ArrayList<>();
        for (SettlementBillFormatShareRecord share : repository.listFormatSharesForPosting(billId)) {
            String entity = share.beneficiaryEntityId();
            boolean other = TicketDistributionSettlementService.FORMAT_OTHER.equals(share.businessFormat());
            String key = billId + "|" + share.businessFormat() + (other ? "|" + (entity == null ? "" : entity) : "");
            // 代付回收：餐饮零售对城市项目公司；「其他」对主管公司，主管公司就是娱乐平台公司的不挂（525-R1）。
            boolean city = TicketDistributionSettlementService.CITY_COMPANY_FORMATS.contains(share.businessFormat())
                    || other && !java.util.Objects.equals(entity, attributedEntityId);
            List<SharePosting> row = new java.util.ArrayList<>();
            signed(row, share.interEntityNetCent(), "payable", key, entity, SOURCE_PASS_DOMAIN_SHARE, "settle-pds-");
            signed(row, city ? share.internalSettledCent() : 0L, "receivable", key, entity, SOURCE_PASS_DOMAIN_DIRECT_SETTLEMENT,
                    "settle-pdd-");
            signed(row, share.recoveryNetCent(), "payable", key + "|rcv", entity, SOURCE_PASS_DOMAIN_SHARE, "settle-pds-");
            signed(row, city ? share.recoveryInternalSettledCent() : 0L, "receivable", key + "|rcv", entity,
                    SOURCE_PASS_DOMAIN_DIRECT_SETTLEMENT, "settle-pdd-");
            if (share.unverifiedNetCent() > 0L) {
                row.add(new SharePosting("payable", key + "|ue", entity, share.unverifiedNetCent(), SOURCE_PASS_UNVERIFIED_ATTRIBUTION,
                        "settle-pua-"));
            }
            if (!row.isEmpty() && entity == null) {
                throw com.complex.platform.common.api.ApiException.conflict("SETTLEMENT_DOMAIN_ENTITY_MISSING",
                        "结算单某业态份额的归属主体未定（餐饮零售须该综合体恰有一家有效城市项目公司，「其他」须有商户档案主管公司），不能过账");
            }
            out.addAll(row);
        }
        return out;
    }

    /**
     * 第十八批 DH 段第 395 条 E1-R10 六（追-52、追-55、追-64）：本单未过账的追溯行（先差额行、后冲回行）各经 RetroLedger 挂一笔——
     * 专属直付与池分账：正挂应付 ticket_distribution、负挂应收 ticket_distribution_recovery；域间份额 pass_domain_share、到期归属
     * pass_unverified_attribution 正应付负应收。会计月＝本单账期月，原月写台账；往来对方定不出即整单 409。超池补贴拆分基数不含这些行。
     */
    private void postRetroLines(String billId, JdbcSettlementBillRepository.OverPoolContext ctx, String shareProject) {
        List<TicketRetroEngine.RetroLine> lines = retroEngine.draftLines(billId);
        for (TicketRetroEngine.RetroLine line : lines) {
            if (line.merchantId() == null && line.entityId() == null) {
                throw com.complex.platform.common.api.ApiException.conflict("SETTLEMENT_DOMAIN_ENTITY_MISSING",
                        "结算单某业态追溯行的归属主体未定（餐饮零售须该综合体恰有一家有效城市项目公司，「其他」须有商户档案主管公司），不能过账");
            }
        }
        String accountingMonth = YearMonth.from(ctx.periodStart()).toString();
        java.time.Instant now = java.time.Instant.now();
        java.util.Map<String, String> feeLabels = new java.util.HashMap<>();
        for (TicketRetroEngine.RetroLine line : lines) {
            boolean merchant = line.merchantId() != null;
            boolean positive = line.amountCent() > 0;
            String sourceType = switch (line.kind()) {
                case "inter_entity" -> SOURCE_PASS_DOMAIN_SHARE;
                case "unverified" -> SOURCE_PASS_UNVERIFIED_ATTRIBUTION;
                default -> positive ? SOURCE_TICKET_DISTRIBUTION : SOURCE_TICKET_DISTRIBUTION_RECOVERY;
            };
            String lineLabel = switch (line.kind()) {
                case "exclusive" -> "单店门票结付";
                case "pooled" -> "通票分账";
                case "inter_entity" -> "组合通票域间份额";
                default -> "到期未核销票款归属";
            };
            String payeeProject = ctx.projectId() != null ? ctx.projectId()
                    : merchant && line.merchantProjectId() != null ? line.merchantProjectId() : shareProject;
            String feeLabel = feeLabels.computeIfAbsent(line.applicationId(), retroEngine::feeLabel);
            SettlementConfigRetroRecalculator.RetroExecution exec = new SettlementConfigRetroRecalculator.RetroExecution(
                    line.applicationId(), null, feeLabel, now, false, null, accountingMonth, 1, null, java.util.Map.of(), 0L, null);
            RetroLedger.Entry entry = new RetroLedger.Entry(line.applicationId(), line.kind(), line.amountCent(),
                    merchant ? "merchant" : "entity", merchant ? line.merchantId() : line.entityId(), line.merchantId(), ctx.projectId(),
                    payeeProject, sourceType, line.id(), line.months(), accountingMonth, null, lineLabel, null, null,
                    merchant ? line.entityId() : null);
            String item = "reversal".equals(line.lineType())
                    ? retroLedger.postReversal(exec, entry, retroEngine.reversedItem(line))
                    : retroLedger.post(exec, entry);
            retroEngine.markPosted(line.id(), item);
        }
    }

    /** 金额非 0 才挂：正按 positiveDirection，负按反方向挂其绝对值。 */
    private static void signed(List<SharePosting> row, long amount, String positiveDirection, String sourceId, String entity,
                               String sourceType, String prefix) {
        if (amount != 0L) {
            String direction = amount > 0L ? positiveDirection : "payable".equals(positiveDirection) ? "receivable" : "payable";
            row.add(new SharePosting(direction, sourceId, entity, Math.abs(amount), sourceType, prefix));
        }
    }

    @FunctionalInterface
    private interface ScheduleLookup {
        InternalPayDayService.Schedule apply(String route, String project, String counterparty);
    }

    /** 一笔组合通票域间往来。 */
    private record SharePosting(String direction, String sourceId, String entityId, long amountCent, String sourceType,
                                String prefix) {
    }

    /**
     * 通票分账过账挂平台→酒吧应付（direction='payable'、source_id=settlementItemId）。
     * 幂等键={@link #idempotencyKey(String, String)}（前缀 + 明细 id 短哈希），靠
     * (direction,source_type,source_id) 唯一 + PK=arap_&lt;短哈希 slug&gt; 双保险，重复过账不重复插。
     * 返回 ar_ap_item_id。
     *
     * <p>D7 两 source_type 各用<b>独立前缀</b>（{@code settle-td-} / {@code settle-pis-}）→ 同一明细 id
     * 的池内行与补贴行哈希 slug 互不相撞，各自独立幂等；同 source_type 重复过账哈希相同 → 幂等命中不重复插。
     */
    private String createPayable(String settlementItemId, String merchantId, long amountCent, String sourceType,
                                 String idempotencyPrefix, String billProjectId, String payeeProjectId,
                                 ScheduleLookup schedule) {
        // 🔴 P2:显式项目归属——platform_incentive_subsidy 恒平台域 NULL(不进项目公司聚合)、ticket_distribution 取 bill.projectId;
        //   不继承过账人 token 项目域(防项目域管理员经网关过账错打项目)。
        String explicitProjectId = SOURCE_PLATFORM_INCENTIVE_SUBSIDY.equals(sourceType) ? null : billProjectId;
        return post("payable", settlementItemId, merchantId, amountCent, sourceType, idempotencyPrefix, explicitProjectId,
                payeeProjectId, schedule);
    }

    /** 挂一笔普通内部结算往来并按往来对方所属项目固化其付款时点（到期日＝该钱路推算出的有效付账日）。 */
    private String post(String direction, String sourceId, String counterpartyId, long amountCent, String sourceType,
                        String idempotencyPrefix, String projectId, String payeeProjectId,
                        ScheduleLookup schedule) {
        InternalPayDayService.Schedule s = schedule.apply(sourceType, payeeProjectId, counterpartyId);
        ArApItemRecord item = financeService.createArApItem(new ArApItemRequest(
                idempotencyKey(idempotencyPrefix, sourceId),
                sourceType + " " + direction + ": " + sourceId,
                List.of(),
                direction,
                counterpartyId,
                sourceType,
                sourceId,
                amountCent,
                s.dueDate(),
                YearMonth.from(s.dueDate()).toString()
        ), projectId);
        payDays.record(item, s, payeeProjectId);
        return item.id();
    }

    /**
     * 过账幂等键：{@code <prefix><明细 id 的 SHA-256 前 20 hex>}。
     *
     * <p>直接用 {@code "settle-ticket-dist-"+明细id} 会被 {@link FinanceService#createArApItem}
     * 内部 {@code slug()} 截断 40 字符——标准明细 id {@code si_sb_<projectId>_<YearMonth>_<merchant>}
     * 的商户判别位落在 40 字符之后，同一结算单多家酒吧的应付 PK({@code arap_<slug40>}) 相撞、被
     * ON CONFLICT DO UPDATE 覆盖成 1 条 → <b>资金丢账</b>。改用定长短哈希后：
     * ① 天然 &lt;40 字符不受截断；② 明细 id 一一对应、各家键互不相撞 → N 家落 N 条独立应付；
     * ③ 输入相同（同一明细同一前缀重复过账）哈希相同 → 幂等不重复插。前缀区分 td/pis 两口径。
     */
    private static String idempotencyKey(String prefix, String settlementItemId) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(settlementItemId.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(40);
            for (int i = 0; i < 10; i++) { // 10 字节 = 20 hex
                hex.append(Character.forDigit((digest[i] >> 4) & 0xF, 16));
                hex.append(Character.forDigit(digest[i] & 0xF, 16));
            }
            return prefix + hex; // settle-td-(10)/settle-pis-(11) + 20 = 30/31 字符，< 40 不截断
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e); // JRE 必带，理论不达
        }
    }
}
