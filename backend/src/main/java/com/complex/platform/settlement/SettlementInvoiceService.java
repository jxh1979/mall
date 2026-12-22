package com.complex.platform.settlement;

// 文件版本：V0.10

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.common.money.MoneyRounding;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 批 4b 开票清单(结算重构 PRD 附录 B.1 / 附录 D / 财务底稿 23_开票清单模板)。
 *
 * <p><b>边界</b>:系统只生成开票清单交财务,<b>不对接税控盘、不自建开票引擎、不生成发票号</b>
 * (业务 HTML:「开票由税务／电子发票第三方平台对接完成,本系统不自建开票引擎,只做状态对接与留痕」)。
 *
 * <p><b>清单怎么来</b>:一张 confirmed/settled 的月度结算单 →
 * <ul>
 *   <li>① 门票综合服务费(= 娱乐平台公司留存,同一项只扣一次)→ 来源 {@code ticket_service_fee},
 *       开票主体经 {@code revenue_stream_attribution(ticket_service_fee)} 解析 = 娱乐平台公司;</li>
 *   <li>② 每条商户分账 → 开票主体 = 该商户自身的结算主体；可分配池分账来源 {@code pass_pool_share},单店门票与指定店直付按商户业态各一个来源
 *       (第十八批 EH 段第 709 条 709-R1,ENUM:201「每个主体 × 每类收入 × 每种税」,与主体收入台账同一收入类型)。</li>
 * </ul>
 * 第十八批 DN 段第 694 条 694-R1(BSM:1760「税率、税目、发票对象和红冲流程由系统按有效规则配置」;BSM:1803「平台内部各主体之间的往来需要开具发票」):
 * 每一行的发票项目名称、税目口径、凭证要件、是否对外开票与收入类型,按该行来源键在所属月末生效的开票规则取({@link #rule});规则由财务经三审加
 * 最高确认维护({@link InvoiceSubjectRuleService})。来源没有规则的照样出行、标「开票项目未配置」(收入类型等为空、不计税),规则明示不对外开票的不生成。
 * 第十八批 EH 段第 708 条 708-R1(BSM:1804「平台内部各主体之间的往来需要开具发票」):开票方与付款方是同一主体的不生成(如自营酒吧的收款主体就是娱乐平台公司)。
 * 通票免费酒水(赠送权益兑付)自第 402 条起(BSM:1803;V760 停用 isr_giveaway)按台账来源月度组由出品酒吧开给娱乐平台公司,见 {@link LedgerInvoiceService}。
 *
 * <p><b>金额铁律</b>(业务 HTML 逐字):「开票金额 ≤ 已收 − 已退 − 已开;退款后先红冲再重开」。
 * 实现:本次可开额 = <b>应开额</b> − <b>已开额</b>(同来源 待开票/开票中/已开票 三态合计)。第十八批 EH 段第 705 条(规矩 9「收到多少进清单多少」):
 * 商户分账、业态份额与演出结算的应开额 = 台账账面扣待红冲后与已付取小,付多少开多少;门票综合服务费为平台自留,应开额仍取结算单当期额。≤0 即不生成,故:
 * <ul>
 *   <li>重复生成天然幂等(第二次可开额=0);</li>
 *   <li>余款到账、红冲或作废后额度释放,TicketPointsBillingJob 每分钟另补一行(同积分月账单),人工按钮照旧;</li>
 *   <li>退款致应开额下降到已开额之下时不再生成,并在汇总里以 {@code overIssuedCent} 报「已超开」,提示先红冲。</li>
 * </ul>
 * 同一来源可有多行,并发重复生成由锁住来源行(结算单、演出结算链、积分月账单)串行保证(705-R4)。
 */
@Service
public class SettlementInvoiceService {

    // 第十八批 DN 段 694-R1：结算单、传媒演出结算与积分月账单的往来来源键(开票规则按来源键取,见 V858 与 InvoiceSubjectRuleService.SOURCES)。
    /** 门票综合服务费 → 娱乐平台公司(底稿 23 第 1 行)。 */
    static final String SOURCE_TICKET_SERVICE_FEE = "ticket_service_fee";
    /** 可分配池分账 → 各酒吧商户(底稿 23 第 2 行)。 */
    static final String SOURCE_PASS_POOL_SHARE = "pass_pool_share";
    /** 第十八批 EH 段第 709 条 709-R1：单店门票与指定店直付,来源键＝前缀＋商户业态。 */
    static final String SOURCE_EXCLUSIVE_DIRECT = "exclusive_direct_share:";
    /** 第十八批 AZ 段 290-R1：组合通票业态份额,来源键＝前缀＋业态(游乐、演出、餐饮、零售;酒吧份额走 ② 可分配池,「其他」不开)。 */
    static final String SOURCE_PASS_FORMAT_SHARE = "pass_format_share:";
    /** 第十八批 AZ 段 290-R2：传媒演出结算。 */
    static final String SOURCE_MEDIA_PERFORMANCE = "media_performance_settlement";
    /** FS-022-R1 积分发行费(ENUM L84「平台应收的积分发行费各自全额挂账、各自开票」)。 */
    static final String SOURCE_POINTS_ISSUANCE = "points_issuance";
    private static final Tax NO_TAX = new Tax(0, 0L, false, 0, 0L);

    private static final String STATUS_PENDING = "pending";
    private static final Set<String> BILL_INVOICEABLE_STATUSES = Set.of("confirmed", "settled");
    private static final int MAX_SIZE = 200;

    /**
     * 开票状态流转(业务 HTML 六态)。已红冲/已作废为终态;开票失败可修正后重回待开票。
     * 只有【已开票】能红冲——未开出去的票没什么可冲,直接作废。
     */
    private static final Map<String, Set<String>> ALLOWED_TRANSITIONS = Map.of(
            "pending", Set.of("issuing", "issued", "failed", "voided"),
            "issuing", Set.of("issued", "failed", "voided"),
            "issued", Set.of("reversed"),
            "failed", Set.of("pending", "voided"),
            "reversed", Set.of(),
            "voided", Set.of());

    private final JdbcSettlementInvoiceRepository repository;
    private final RevenueStreamAttributionRepository attributionRepository;
    private final AuditEventService auditEventService;
    private final BusinessDayResolver businessDays;

    public SettlementInvoiceService(JdbcSettlementInvoiceRepository repository,
            RevenueStreamAttributionRepository attributionRepository, AuditEventService auditEventService, BusinessDayResolver businessDays) {
        this.repository = repository;
        this.attributionRepository = attributionRepository;
        this.auditEventService = auditEventService;
        this.businessDays = businessDays;
    }

    // ------------------------------------------------------------------
    // 生成
    // ------------------------------------------------------------------

    /** 按结算单生成(或补齐)开票清单条目;幂等。返回本次新增条目数。 */
    @Transactional
    public int generateForBill(String billId, String actorId) {
        var source = repository.findBillSource(billId);
        if (source == null) {
            throw ApiException.notFound("SETTLEMENT_BILL_NOT_FOUND", "结算单不存在:" + billId);
        }
        if (!BILL_INVOICEABLE_STATUSES.contains(source.status())) {
            throw ApiException.conflict("SETTLEMENT_BILL_NOT_CONFIRMED",
                    "仅已确认/已结算的结算单可生成开票清单,当前状态:" + source.status());
        }

        int created = 0;
        // ① 单头级:门票综合服务费 → 娱乐平台公司
        created += generateLine(source, null, SOURCE_TICKET_SERVICE_FEE, source.compServiceFeeCent(), null, null, null, actorId);
        // ② 明细级:各商户分账 → 各商户
        var shares = repository.listMerchantShares(billId);
        var formatShares = repository.listFormatShares(billId);
        // 分账明细与业态份额都由娱乐平台公司(all_pass_ticket 归属)付;708-R1:收款的就是它自己的不出行。
        String platform = shares.isEmpty() && formatShares.isEmpty() ? null : attributionRepository.resolveManagementEntity(source.projectId(),
                TicketDistributionSettlementService.REVENUE_STREAM_ALL_PASS_TICKET);
        for (var share : shares) {
            if (platform != null && platform.equals(share.entityId())) {
                continue;
            }
            created += generateLine(source, share.settlementItemId(), share.sourceKey(), share.finalAmountCent(),
                    share.entityId(), share.merchantName(), null, actorId);
        }
        // ③ 第十八批 AZ 段 290-R1(BSM:1803「平台内部各主体之间的往来需要开具发票」;BSM:755「一律按总额收付」):组合通票游乐、演出、餐饮、零售
        //   各业态域间份额(含追收与到期未核销归属,即月结过账挂往来的同三列之和)按业态出单头级行,开票主体＝该业态份额归属主体,
        //   购方＝娱乐平台公司(all_pass_ticket 归属,与传媒演出结算门票加价付方同一取法)。
        for (var share : formatShares) {
            if (platform != null && platform.equals(share.beneficiaryEntityId())) {
                continue;
            }
            created += generateLine(source, null, SOURCE_PASS_FORMAT_SHARE + share.businessFormat(), share.dueAmountCent(),
                    share.beneficiaryEntityId(), null, platform, actorId);
        }

        if (created > 0) {   // 705-R4：定时作业反复来算，没有新增行不写审计
            auditEventService.recordSuccess("settlement.invoice.generated", "settlement.invoice.manage",
                    "settlement_bill", billId, "req_" + java.util.UUID.randomUUID(), null,
                    Map.of("created_item_count", created, "period_start", String.valueOf(source.periodStart())));
        }
        return created;
    }

    /**
     * 第十八批 EH 段 705-R4：还有应开额没进清单的已过账结算单(定时作业逐张调 {@link #generateForBill})。
     * ponytail: 同一主体不出行(708-R1)与规则定为不对外开票的单每轮仍列出、到生成时才跳过;这类单多到拖慢每分钟作业时再在取单处先滤掉。
     */
    public List<String> billsToInvoice() {
        return repository.listBillsToInvoice();
    }

    /**
     * 生成一行清单。{@code fallbackEntityId} 非空时按该主体开票(商户侧收款方、业态份额归属主体),
     * 否则按规则里的收入流查归属主体。{@code buyerEntityId} 为购方(业态份额行为娱乐平台公司),其余为 null。
     * 694-R1:规则按来源键在结算单期末生效的版本取;没有规则照样出行(开票项目未配置),规则明示不对外开票的不生成。
     */
    private int generateLine(JdbcSettlementInvoiceRepository.InvoiceSource source, String settlementItemId,
            String sourceKey, long dueAmountCent, String fallbackEntityId, String fallbackName, String buyerEntityId,
            String actorId) {
        var rule = rule(source.projectId(), sourceKey, source.periodEnd());
        if (!rule.invoiceable()) {
            return 0;
        }
        // 可开票金额 = 应开额(已收 − 已退) − 已开
        long invoiceable = dueAmountCent - repository.sumOpenAmountCent(source.billId(), sourceKey, settlementItemId);
        if (invoiceable <= 0) {
            return 0;
        }

        // 主体解析:给了 fallbackEntityId 就按它开(第十八批 AZ 段 290-R1:通票餐饮份额不得按 isr_catering 的 table_dining 收入流错开到订台餐饮主体名下);
        // 没给才按规则收入流查 V355 归属层,配了 entity 用配的主体,配了 per_merchant 或没配即 null(页面标「归属未配置」提示去配)。
        String subjectEntityId = fallbackEntityId;
        if (subjectEntityId == null && rule.revenueStream() != null) {
            var attribution = attributionRepository.resolveAttribution(source.projectId(), rule.revenueStream());
            if (attribution != null && "entity".equals(attribution.beneficiaryKind())) {
                subjectEntityId = attribution.managementEntityId();
            }
        }
        String subjectName = repository.findEntityName(subjectEntityId);
        if (subjectName == null) {
            subjectName = fallbackName;
        }

        Tax tax = tax(subjectEntityId, rule.incomeType(), invoiceable, source.periodEnd());
        repository.insert(new SettlementInvoiceItemRecord(
                buildId(),
                source.billId(), settlementItemId, source.projectId(),
                source.periodStart(), source.periodEnd(), rule.incomeType(),
                subjectEntityId, subjectName, rule.invoiceItemName(), rule.taxCategory(), rule.evidenceRequired(),
                invoiceable, tax.vatRateBps(), tax.vatCent(),
                tax.culturalApplicable(), tax.culturalRateBps(), tax.culturalCent(),
                STATUS_PENDING, null, actorId, null, buyerEntityId, null, null, null, null, sourceKey));
        return 1;
    }

    /**
     * 第十八批 AZ 段 290-R2(BSM:1804;BSM:1145「酒吧门票上的演出加价部分，随酒吧门票由娱乐平台公司售票收款后分给传媒公司」;BSM:1146;
     * BSM:1751「开票金额≤已收−已退−已开」):传媒演出结算应付(门票加价分配、固定演出费、酒水提成)进开票清单——文化服务费(show 规则),
     * 开票主体＝收方传媒公司;购方＝付方(门票加价为娱乐平台公司;固定演出费、酒水提成为该酒吧及其收款主体,同 listMerchantShares 取法)。
     * 第十八批 EH 段 705-R3(规矩 9「收到多少进清单多少」):出账不再即开,付款到账后由定时作业按已付出行;同场同费用的原行、冲正与调整后新行合成一条链,
     * 应开额＝链上账面与已付取小,可开额＝应开额−链上已开额,≤0 不生成。期间＝演出日所在月。708-R1:收方就是付方的不生成。返回本次新增条目数。
     */
    @Transactional
    public int generateForMediaSettlement(String arApItemId, String projectId, LocalDate showDate, String payeeEntityId,
            String payerEntityId, String payerMerchantId, String actorId) {
        String buyer = payerEntityId != null ? payerEntityId : repository.findMerchantEntityId(payerMerchantId);
        if (payeeEntityId != null && payeeEntityId.equals(buyer)) {
            return 0;
        }
        LocalDate start = showDate.withDayOfMonth(1);
        LocalDate end = showDate.withDayOfMonth(showDate.lengthOfMonth());
        var rule = rule(projectId, SOURCE_MEDIA_PERFORMANCE, end);
        if (!rule.invoiceable()) {
            return 0;
        }
        repository.lockMediaChain(arApItemId);
        long invoiceable = repository.arApDueAmountCent(arApItemId) - repository.sumOpenArApAmountCent(arApItemId);
        if (invoiceable <= 0) {
            return 0;
        }
        Tax tax = tax(payeeEntityId, rule.incomeType(), invoiceable, end);
        repository.insert(new SettlementInvoiceItemRecord(
                "sii_mps_" + java.util.UUID.randomUUID().toString().replace("-", ""), null, null, projectId, start, end,
                rule.incomeType(), payeeEntityId, repository.findEntityName(payeeEntityId),
                rule.invoiceItemName(), rule.taxCategory(), rule.evidenceRequired(),
                invoiceable, tax.vatRateBps(), tax.vatCent(),
                tax.culturalApplicable(), tax.culturalRateBps(), tax.culturalCent(),
                STATUS_PENDING, null, actorId, null,
                buyer, payerMerchantId, arApItemId,
                null, null, SOURCE_MEDIA_PERFORMANCE));
        auditEventService.recordSuccess("settlement.invoice.generated", "settlement.invoice.manage",
                "ar_ap_item", arApItemId, "req_" + java.util.UUID.randomUUID(), null,
                Map.of("created_item_count", 1, "amount_cent", invoiceable, "period_start", String.valueOf(start)));
        return 1;
    }

    /**
     * 18AZ 收尾复核(BSM:1751；追-63「待红冲」;BSM:1804):应开额高于已开额的演出结算(付款到账,或开票行红冲、作废后额度释放;
     * 定时作业逐条调 {@link #generateForMediaSettlement} 出行)。
     */
    public List<JdbcSettlementInvoiceRepository.MediaInvoiceSource> mediaSettlementsToInvoice() {
        return repository.listMediaSettlementsToInvoice();
    }

    /** 已收额高于已开额的积分月账单(定时作业逐张调 {@link #generateForPointsBill})。 */
    public List<String> pointsBillsToInvoice() {
        return repository.listPointsBillsToInvoice();
    }

    /**
     * FS-022-R1:积分发行费月账单接入统一开票清单。ENUM L84「商户应收的兑换补偿与平台应收的积分发行费各自全额挂账、
     * 各自开票……不得轧差」;BSM L1750「开票金额≤已收−已退−已开」;BSM L1803「平台内部各主体之间的往来需要开具发票」。
     * 开票主体=账单收款方(全国积分结算中心/顶层平台公司),购方=合同销售方;本次可开额=该账单已收−已开(只取本账单金额,
     * 不与兑换补偿相抵);≤0 不生成,故重跑幂等、每次收款只补开新收部分。账单行加锁,同账单并发生成串行。返回本次新增条目数。
     */
    @Transactional
    public int generateForPointsBill(String pointsBillId, String actorId) {
        var source = repository.lockPointsBillSource(pointsBillId);
        if (source == null) {
            return 0;   // 尚未形成正式应收,没有已收额可开
        }
        LocalDate monthEnd = source.billingMonth().withDayOfMonth(source.billingMonth().lengthOfMonth());
        var rule = rule(source.projectId(), SOURCE_POINTS_ISSUANCE, monthEnd);
        if (!rule.invoiceable()) {
            return 0;
        }
        long invoiceable = source.paidAmountCent() - repository.sumOpenPointsAmountCent(pointsBillId);
        if (invoiceable <= 0) {
            return 0;
        }
        Tax tax = tax(source.receiverEntityId(), rule.incomeType(), invoiceable, monthEnd);
        repository.insert(new SettlementInvoiceItemRecord(
                // 积分账单号本身已较长,条目 id 不再拼来源,免超 64 位;来源由 points_bill_id 列承载。
                "sii_pts_" + java.util.UUID.randomUUID().toString().replace("-", ""), null, null, source.projectId(),
                source.billingMonth(), monthEnd,
                rule.incomeType(), source.receiverEntityId(), repository.findEntityName(source.receiverEntityId()),
                rule.invoiceItemName(), rule.taxCategory(), rule.evidenceRequired(),
                invoiceable, tax.vatRateBps(), tax.vatCent(),
                tax.culturalApplicable(), tax.culturalRateBps(), tax.culturalCent(),
                STATUS_PENDING, null, actorId, pointsBillId, source.sellerEntityId(), source.sellerMerchantId(), null, null, null,
                SOURCE_POINTS_ISSUANCE));
        auditEventService.recordSuccess("settlement.invoice.generated", "settlement.invoice.manage",
                "ticket_points_bill", pointsBillId, "req_" + java.util.UUID.randomUUID(), null,
                Map.of("created_item_count", 1, "amount_cent", invoiceable,
                        "billing_month", String.valueOf(source.billingMonth())));
        return 1;
    }

    /**
     * 系统计算税额:含税额 × 率 ÷ (10000 + 率);系统计算文建费:含税额 × 率 ÷ 10000;都按所用税率版本的舍入方式到分(第十八批 DN 段第 695 条 695-R2;
     * PGM:302 涉税金额「不适用本平台统一的金额舍入规则」),不是发票税额,开票以开票平台结果为准(BSM:1760)。文化事业建设费计费依据 = 取得的全部含税价款
     * (财税〔2016〕25 号),最终认定权留财务,费率后台可配。第十八批 DS 段第 698 条 698-R2(JDS-14;BSM:1761):该税种没有已生效版本的,税率与税额(文建费
     * 率与文建费)为空、页面与导出写「税率未配置」,照常出行;版本为「没有这笔费用」的记 0、文建费不计。第十八批 AR 段第 233 条 233-R2:税率按开票主体、按业务日期(开票期间末日)
     * 当时生效的版本取(ENUM:201「每个主体 × 每类收入 × 每种税」;BSM:521「已发生的业务一律按当时生效的版本计算」)。
     * 第十八批 BU 段 374-R1:台账来源月度组开票行({@link LedgerInvoiceService})同用,故包内可见。
     * 694-R1:开票项目未配置的行(收入类型为空)税率、税额、文建费为 0。
     */
    Tax tax(String subjectEntityId, String incomeType, long amountCent, LocalDate date) {
        if (incomeType == null) {
            return NO_TAX;
        }
        var vat = repository.findTaxRateVersion(subjectEntityId, incomeType, "vat", date);
        Integer vatRateBps = vat == null ? null : vat.applicable() ? vat.rateBps() : 0;
        Long vatCent = vat == null ? null : vatRateBps == 0 ? 0L
                : MoneyRounding.prorate(amountCent, vatRateBps, 10_000L + vatRateBps, RoundingMode.valueOf(vat.roundingMode()));
        var cultural = repository.findTaxRateVersion(subjectEntityId, incomeType, "cultural_fee", date);
        Integer culturalRate = cultural == null ? null : cultural.applicable() ? cultural.rateBps() : 0;
        boolean culturalApplicable = culturalRate != null && culturalRate > 0;
        return new Tax(vatRateBps, vatCent, culturalApplicable, culturalRate, cultural == null ? null : culturalApplicable
                ? MoneyRounding.prorate(amountCent, culturalRate, 10_000L, RoundingMode.valueOf(cultural.roundingMode())) : 0L);
    }

    /** 698-R2：为空即该税种没有已生效税率版本（税率未配置）。 */
    record Tax(Integer vatRateBps, Long vatCent, boolean culturalApplicable, Integer culturalRateBps, Long culturalCent) {
    }

    /**
     * 第十八批 DN 段第 694 条 694-R1(BSM:1803「平台内部各主体之间的往来需要开具发票」;BSM:521「已发生的业务一律按当时生效的版本计算」):
     * 某来源在业务日期(所属月末)生效的开票规则;来源没有规则时返回收入类型、开票项目、税目、凭证都为空的「开票项目未配置」——照样出行、不计税,
     * 主体只按调用方给的主体定(没有规则就没有收入流可解析)。台账来源月度组({@link LedgerInvoiceService})同用,故包内可见。
     */
    JdbcSettlementInvoiceRepository.InvoiceSubjectRule rule(String projectId, String sourceKey, LocalDate date) {
        var rule = repository.findRule(projectId, sourceKey, date);
        return rule != null ? rule : new JdbcSettlementInvoiceRepository.InvoiceSubjectRule(sourceKey, null, null, null, null, null, true);
    }

    /**
     * 条目 id:定长 sii_bl_＋32 位十六进制(39 位)。同来源可能因分次付款、红冲后重开而生成多条;来源由 bill_id、settlement_item_id 列记录。
     * 第十八批 DN 段 535-R1(改-6 开票清单要能生成):不再拼收入类型与来源号——原拼法遇池分账结算项(单号＋商户号 mch_＋UUID)整串 87 位,
     * 超 settlement_invoice_items.id 的 VARCHAR(64),生成报 500;同 sii_lg_、sii_pts_、sii_mps_ 先例。
     */
    private static String buildId() {
        return "sii_bl_" + java.util.UUID.randomUUID().toString().replace("-", "");
    }

    // ------------------------------------------------------------------
    // 状态流转(第三方开票结果回填 / 红冲 / 作废)
    // ------------------------------------------------------------------

    /**
     * 流转开票状态。本系统不发起开票,只登记第三方结果与红冲/作废留痕。
     * 第十八批 DN 段第 696 条 696-R1 与控制席判定第 2、3 点(PGM:302「涉税金额,包括……发票金额和红冲金额……平台必须原样保存依法形成的涉税结果」;
     * BSM:1760「保留凭证关联」;JDN2-27、JDN2-35):流转到已开票时发票号、实际开票金额、实际税额必填并原样存,流转到已红冲时红字发票号、红冲金额、
     * 红冲税额必填并原样存(红字票为负数),缺或不合理 400 VALIDATION_FAILED;开票项目未配置的行照样能登记(控制席判定第 1 点)。
     * 已开额与超开仍按清单金额算(第 696 条只要求原样存、显示差异)。
     */
    @Transactional
    public void changeStatus(String itemId, StatusChangeRequest request, String actorId) {
        String targetStatus = request == null ? null : request.status();
        String current = repository.findStatus(itemId);
        if (current == null) {
            throw ApiException.notFound("INVOICE_ITEM_NOT_FOUND", "开票清单条目不存在:" + itemId);
        }
        Set<String> allowed = ALLOWED_TRANSITIONS.get(current);
        if (allowed == null || !allowed.contains(targetStatus)) {
            throw ApiException.conflict("INVOICE_STATUS_TRANSITION_FORBIDDEN",
                    "开票状态不可从「" + zh(current) + "」流转到「" + zh(targetStatus) + "」");
        }
        Map<String, Object> metadata = new java.util.LinkedHashMap<>();
        metadata.put("from", current);
        metadata.put("to", targetStatus);
        metadata.put("invoice_no", request.invoiceNo() == null ? "" : request.invoiceNo());
        if ("issued".equals(targetStatus)) {
            requirePlatformResult(targetStatus, request.invoiceNo(), request.actualAmountCent(), request.actualTaxCent());
            metadata.put("actual_amount_cent", request.actualAmountCent());
            metadata.put("actual_tax_cent", request.actualTaxCent());
        } else if ("reversed".equals(targetStatus)) {
            requirePlatformResult(targetStatus, request.redInvoiceNo(), request.reversedAmountCent(), request.reversedTaxCent());
            metadata.put("red_invoice_no", request.redInvoiceNo());
            metadata.put("reversed_amount_cent", request.reversedAmountCent());
            metadata.put("reversed_tax_cent", request.reversedTaxCent());
        }
        repository.updateStatus(itemId, request, actorId);
        auditEventService.recordSuccess("settlement.invoice.status_changed", "settlement.invoice.manage",
                "settlement_invoice_item", itemId, "req_" + java.util.UUID.randomUUID(), null, metadata);
    }

    /**
     * 696-R1:开票平台开出的一张票的三项(登记已开票、已红冲与改正登记共用,见 {@link SettlementInvoiceCorrectionService}):发票号必填且不超过 64 字;
     * 已开票(issued)的实际开票金额大于 0、实际税额不小于 0;已红冲(reversed)的红冲金额小于 0、红冲税额不大于 0(红字发票原样为负数)。
     */
    static void requirePlatformResult(String registration, String invoiceNo, Long amountCent, Long taxCent) {
        boolean issued = "issued".equals(registration);
        if (invoiceNo == null || invoiceNo.isBlank() || amountCent == null || taxCent == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", issued ? "登记已开票须填开票平台开出的发票号、实际开票金额与实际税额"
                    : "登记已红冲须填开票平台开出的红字发票号、红冲金额与红冲税额");
        }
        if (invoiceNo.length() > 64) {
            throw ApiException.badRequest("VALIDATION_FAILED", "发票号不能超过 64 字");
        }
        if (issued ? amountCent <= 0 : amountCent >= 0) {
            throw ApiException.badRequest("VALIDATION_FAILED", issued ? "实际开票金额须大于 0" : "红冲金额按红字发票原样填负数");
        }
        if (issued ? taxCent < 0 : taxCent > 0) {
            throw ApiException.badRequest("VALIDATION_FAILED", issued ? "实际税额不能为负" : "红冲税额按红字发票原样填负数或 0");
        }
    }

    /**
     * 状态流转请求体(蛇形键):目标状态 + 第三方发票号 + 备注(红冲/作废理由);696-R1 登记已开票另带实际开票金额、实际税额,
     * 登记已红冲另带红字发票号、红冲金额、红冲税额(红字票原样为负数)。
     */
    public record StatusChangeRequest(String status, String invoiceNo, String remark, Long actualAmountCent, Long actualTaxCent,
            String redInvoiceNo, Long reversedAmountCent, Long reversedTaxCent) {
    }

    private static String zh(String status) {
        return switch (status) {
            case "pending" -> "待开票";
            case "issuing" -> "开票中";
            case "issued" -> "已开票";
            case "reversed" -> "已红冲";
            case "voided" -> "已作废";
            case "failed" -> "开票失败";
            default -> status;
        };
    }

    // ------------------------------------------------------------------
    // 查询
    // ------------------------------------------------------------------

    public PageResponse<JdbcSettlementInvoiceRepository.SettlementInvoiceItemView> list(String projectId,
            LocalDate periodStart, String subjectEntityId, String status, java.util.Set<String> projects, int page, int size) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(MAX_SIZE, Math.max(1, size));
        // 第十八批 DD 段 458-R2：projects 为可触及的综合体（null＝不收窄），与各筛选同时生效。
        long total = repository.count(projectId, periodStart, subjectEntityId, status, projects);
        var items = repository.list(projectId, periodStart, subjectEntityId, status, projects, safeSize,
                (safePage - 1) * safeSize);
        return new PageResponse<>(items, safePage, safeSize, total);
    }

    /** 按开票主体分组汇总 + 已超开(财务据此按主体开票);694-R2 起开票规则改由 GET /api/v1/settlement/invoice-rules 取({@link InvoiceSubjectRuleService})。 */
    public InvoiceSummaryView summarize(String projectId, LocalDate periodStart, java.util.Set<String> projects) {
        // 458-R2：主体分组与已超开同列表按可触及的综合体收窄。
        return new InvoiceSummaryView(repository.summarizeBySubject(projectId, periodStart, projects),
                overIssued(projectId, periodStart, projects));
    }

    /**
     * 已超开明细:某来源的已开额 > 结算单当期应开额(通常是结算单重跑因退款下调所致)。
     * 业务 HTML 要求「退款后先红冲再重开」,这里把该红冲的条目挑出来给财务。
     */
    private List<OverIssuedLine> overIssued(String projectId, LocalDate periodStart, java.util.Set<String> projects) {
        var lines = new ArrayList<OverIssuedLine>();
        for (var summary : repository.listOverIssued(projectId, periodStart, projects)) {
            lines.add(new OverIssuedLine(summary.billId(), summary.incomeType(), summary.settlementItemId(),
                    summary.subjectName(), summary.dueAmountCent(), summary.openAmountCent(),
                    summary.openAmountCent() - summary.dueAmountCent(), overIssuedNote(summary),
                    summary.issuedCent() > summary.dueAmountCent()));
        }
        return lines;
    }

    /** 533-R1（追-64「款项用原来的名字」；JDN2-10）：台账组撤销追收按来源写实际叫法，其余写「撤销追收」。 */
    private static final Map<String, String> RECOVERY_NAMES = Map.of("dispatch_commission_transfer", "派驻提成追回",
            "bar_payroll_transfer", "报酬退款差额", "compensation_fulfillment", "补偿冲正");

    /**
     * 第十八批 DH 段第 395 条 E1-R13 二（追-63）：已超开里属于追溯应退的那部分的说明「2026 年 12 月追溯应退 1,450.00 元，对应 2026 年 11 月单」
     * （执行月、本行扣掉的追溯应退额、原月单）。
     * 第十八批 DN 段第 533 条 533-R1（追-63；追-64；ENUM:187「全系统的钱账统一按「营业日」归集」；规矩 19；JDN2-10；控制席判定第 7 点）：台账组与传媒演出结算行
     * 同样写明——「{执行营业月}追溯应退 X 元；{执行营业月}撤销追收 Y 元；{退款营业月}退款 Z 元，对应 {原月}」，几种都有时分开写各多少，撤销追收按来源写实际叫法
     * （{@link #RECOVERY_NAMES}）；三项都没有时结算单行写「结算单退款后金额下调所致」，其余写「{来源}金额下调，对应 {原月}」。
     * 第十八批 DN 段第 502 条 502-R1（JDN-25、JDN-26）：分账明细行的已过账撤销追收同样写「{执行月}撤销追收 Y 元」，与追溯应退分开写，结尾「对应 {原月}单」。
     */
    private String overIssuedNote(JdbcSettlementInvoiceRepository.OverIssuedRow row) {
        var parts = new ArrayList<String>();
        if (row.retroCent() > 0) {
            parts.add(months(row, row.retroMonths()) + "追溯应退 " + RetroText.money(row.retroCent()));
        }
        if (row.recoveryCent() > 0) {
            String name = row.ledgerSource() == null ? null : RECOVERY_NAMES.get(row.ledgerSource()); // 结算单行无来源，Map.of 不收空键
            parts.add(months(row, row.recoveryMonths()) + (name == null ? "撤销追收" : name) + " "
                    + RetroText.money(row.recoveryCent()));
        }
        if (row.refundCent() > 0) {
            parts.add(months(row, row.refundMonths()) + "退款 " + RetroText.money(row.refundCent()));
        }
        if (row.originalMonth() == null || parts.isEmpty() && row.ledgerSource() == null) {
            return "结算单退款后金额下调所致";
        }
        String of = "对应 " + RetroText.month(java.time.YearMonth.from(row.originalMonth())) + (row.billId() != null ? "单" : "");
        return parts.isEmpty() ? com.complex.platform.finance.FinanceService.sourceTypeLabel(row.ledgerSource()) + "金额下调，" + of
                : String.join("；", parts) + "，" + of;
    }

    /** 执行月：YYYY-MM 原样，「@纪元秒」按该行商户营业日换成营业月（ENUM:187）；去重升序、顿号连写。 */
    private String months(JdbcSettlementInvoiceRepository.OverIssuedRow row, String tokens) {
        if (tokens == null) {
            return "";
        }
        return String.join("、", java.util.Arrays.stream(tokens.split(",")).map(String::trim).filter(t -> !t.isEmpty())
                .map(t -> t.startsWith("@")
                        ? java.time.YearMonth.from(businessDays.merchantBusinessDate(row.projectId(), row.bizMerchantId(),
                                java.time.Instant.ofEpochSecond(Long.parseLong(t.substring(1)))))
                        : java.time.YearMonth.parse(t))
                .distinct().sorted().map(RetroText::month).toList());
    }

    /** 汇总视图:主体分组 + 已超开告警。 */
    public record InvoiceSummaryView(List<JdbcSettlementInvoiceRepository.InvoiceSubjectSummary> subjects,
            List<OverIssuedLine> overIssued) {
    }

    /**
     * 已超开一行:应开 vs 已开 与超出额;retroNote 为超开原因说明(第十八批 DH 段 E1-R13 起写追溯应退,第十八批 DN 段 533-R1 起各类原因都写,响应键 retro_note);
     * redReversalRequired 为已开票的超过应开额、须先红冲再重开(响应键 red_reversal_required),否则作废没开出的行后重出即可(533-R1,BSM:1750「退款后先红冲再重开」;
     * 状态机只有已开票能红冲)。
     */
    public record OverIssuedLine(String billId, String incomeType, String settlementItemId, String subjectName,
            long dueAmountCent, long openAmountCent, long overIssuedCent, String retroNote, boolean redReversalRequired) {
    }
}
