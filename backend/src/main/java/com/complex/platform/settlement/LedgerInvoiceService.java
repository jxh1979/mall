package com.complex.platform.settlement;

// 文件版本：V0.08

import com.complex.platform.common.LocalZone;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.finance.FinanceService;
import java.time.LocalDate;
import java.time.YearMonth;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/**
 * 第十八批 BU 段第 374 条（BSM:1803「平台内部各主体之间的往来需要开具发票，开票的具体规则一律按国家财税相关规定执行」；BSM:1750「开票金额≤已收−已退−已开」
 * 「退款后先红冲再重开」；BSM:1760「跨月退款和调整在当期生成冲正」）：平台内部主体之间其余往来按月进开票清单，谁收钱谁开票——
 * <ul>
 *   <li>单店门票综合服务费（BSM:755）：收入类型 ticket，开票主体按规则收入流 ticket_service_fee 的归属，购方＝该酒吧及其收款主体，期间＝计费月；</li>
 *   <li>门店要货货款（BSM:1201、1212）：收入类型 goods，开票主体按规则收入流 supply_goods 的归属，购方＝门店及其收款主体，按到期日所在月合计（签收货款为签收营业日；收货方担责的损失为财务复核通过当日营业日；货款调整的冲正与重述沿用原行到期日）；</li>
 *   <li>派驻与营销提成拨付、酒吧报酬拨付（BSM:1142、1143）：收入类型 staff_remuneration，开票主体＝人员所属主体，购方＝该酒吧及其收款主体，两类分别成行；</li>
 *   <li>原公司报酬往来（第 889 条，规矩 102）：收入类型 staff_remuneration，谁收款谁开票——扣下的由原公司开给新公司，补发的由新公司开给原公司，两个方向分别成行；</li>
 *   <li>停车抵免成本（BSM:1437）：收入类型 parking，开票主体＝停车收款主体城市项目公司，购方＝承担主体——赠券为酒吧当时的合同主体，积分兑换券为全国积分结算中心；</li>
 *   <li>通用卡消费结算（BSM:1704；ENUM:86）：开票主体＝收款的经营主体或酒吧收款主体，收入类型按收款方（酒吧 catering，游乐 game，演出 show，其余 ticket），
 *       购方＝该综合体唯一的城市项目公司；跨月撤销追收按所撤那笔消费的原消费月并回原组（第十八批 DN 段 533-R1）。</li>
 *   <li>第十八批 CD 段第 402 条——通票免费酒水结算（BSM:751、1691）：收入类型 spv_service（同结算单分账明细），开票主体＝出品酒吧收款主体，
 *       购方＝通票收入归属主体（娱乐平台公司），按会计期间取应付减对冲应收，跨月撤销的对冲应收按同一核销的原应付月并回原组（533-R1）；</li>
 *   <li>补偿新增履约结算（BSM:800）：收入类型 spv_service，开票主体＝提供方商户收款主体，购方＝补偿批次承担主体，冲正、重述与已付追收都并入原履约月；</li>
 *   <li>商户之间借调买断货款与借用物赔偿（BSM:1201）：组来源键 inventory_lending（台账来源仍是 inventory_transfer），收入类型 goods，
 *       开票主体＝借出方收款主体，购方＝借入方及其收款主体，按到期日所在月合计。</li>
 *   <li>第十八批 DH 段第 395 条 E1-R13（追-62「收到多少进清单多少」、改-6）——追溯补退（组来源键 retro_adjustment，见 {@link JdbcLedgerInvoiceRepository#RETRO_GROUPS_SQL}）：
 *       按原来那类定收入类型与购方——通票分账 spv_service（709-R1 起单店门票与指定店直付按商户业态），开票主体＝商户收款主体，购方同原分账明细行（空）；域间份额与到期未核销归属按业态 game、show、
 *       catering、retail，开票主体＝该业态归属主体，购方＝通票收入归属主体（娱乐平台公司），同结算单业态份额行；通票送酒 spv_service，购方同上；补偿 spv_service，
 *       购方＝批次承担主体；派驻提成拨付 staff_remuneration，购方＝该酒吧及其收款主体；票面摘要（备注）写「通票分账追溯调整（所属 2026 年 11 月）」。</li>
 *   <li>第十八批 DN 段第 505 条 505-R1（BSM:1803；追-160；追-175；JDN-16、JDN-18～22）——游乐域内结算（来源键 amusement_domain_settlement）：开票方＝游乐商户
 *       收款主体，购方＝结算行付款方；内部价券结算（来源键 partner_voucher）：开票方＝券归属商户收款主体，购方＝出钱的公司——积分兑换券为全国积分结算中心、
 *       营销赠券为券定义的出资公司，通票所含商户券按通票类别为娱乐平台公司（ppv 组）或游乐公司（ppa 组）。两类都没有初值规则，未配置照样出行。505-R2：这两类的追溯补付同进
 *       追溯调整组，来源键同原单，购方＝追溯台账的我方主体。</li>
 * </ul>
 * 只出已结束月份；可开额＝该组应开额−已开额，≤0 不生成，故晚到流水另出差额行，冲回致应开额低于已开额时列入已超开、红冲或作废后下一轮按新额重开。
 * 第十八批 DN 段第 617 条 617-R1、617-R2（BSM:1750「除账期经销订单外，开票金额≤已收−已退−已开」；改-6）：该组应开额＝账面应得与已收取小（见
 * {@link JdbcLedgerInvoiceRepository#GROUPS_SQL}），付多少开多少，余款到账后下一轮另出差额行。
 * 第十八批 DN 段第 694 条 694-R1（BSM:1760、BSM:1803）：上面各类的收入类型、发票项目、税目与凭证不再写死，按组的来源键（{@link #sourceKey}）在所属月末生效的
 * 开票规则取（初值同上）；来源没有规则的照样出行、标「开票项目未配置」。
 * 第十八批 EH 段第 707 条 707-R1、707-R2（BSM:1804；规矩 64）：通票指定店代付按（结算单、还垫款的主管公司）成组，追溯补收另起 rta 组；初值规则不对外开票，财务改成
 * 对外开票才出行。
 * 第十八批 EH 段第 708 条 708-R1（BSM:1804「平台内部各主体之间的往来需要开具发票」）：开票方与购方是同一主体的，全部来源都不生成（如自营酒吧的收款主体就是娱乐平台公司）。
 */
@Service
public class LedgerInvoiceService {

    /** 第十八批 DH 段第 395 条 SVC-R8（追-62）：单店门票综合服务费追溯补收另起的一组，归执行月。 */
    static final String SERVICE_FEE_RETRO = "single_bar_service_fee_retro";

    /** 第十八批 DH 段第 395 条 E1-R13：追溯补退组的来源键。 */
    static final String RETRO_ADJUSTMENT = "retro_adjustment";

    /** E1-R13：追溯组里购方取通票收入归属主体（娱乐平台公司）的原来那类——域间份额、到期未核销归属（同结算单业态份额行）、通票送酒（同 402-R1）。 */
    private static final java.util.Set<String> PLATFORM_BUYER_SOURCES = java.util.Set.of("pass_domain_share", "pass_unverified_attribution",
            "pass_drink_settlement");

    private final JdbcLedgerInvoiceRepository ledger;
    private final JdbcSettlementInvoiceRepository invoices;
    private final SettlementInvoiceService invoiceService;
    private final RevenueStreamAttributionRepository attribution;
    private final JdbcSettlementTransactionRepository transactions;
    private final AuditEventService audit;

    public LedgerInvoiceService(JdbcLedgerInvoiceRepository ledger, JdbcSettlementInvoiceRepository invoices,
            SettlementInvoiceService invoiceService, RevenueStreamAttributionRepository attribution,
            JdbcSettlementTransactionRepository transactions, AuditEventService audit) {
        this.ledger = ledger;
        this.invoices = invoices;
        this.invoiceService = invoiceService;
        this.attribution = attribution;
        this.transactions = transactions;
        this.audit = audit;
    }

    /** 已结束月份里可开额大于 0 的组（定时作业逐组调 {@link #generate}）。 */
    public List<JdbcLedgerInvoiceRepository.LedgerGroup> groupsToInvoice() {
        return ledger.groupsToInvoice(LocalDate.now(LocalZone.ID).withDayOfMonth(1));
    }

    /** 按组生成（或补开差额）一行开票清单；返回本次新增条目数。同组加锁、锁内重算已开额。 */
    @Transactional
    public int generate(JdbcLedgerInvoiceRepository.LedgerGroup g, String actorId) {
        ledger.lock(g.groupKey());
        long invoiceable = g.dueCent() - ledger.sumOpen(g.groupKey());
        if (invoiceable <= 0) {
            return 0;
        }
        boolean card = "general_card_consume".equals(g.ledgerSource());
        JdbcLedgerInvoiceRepository.RetroGroup retro = RETRO_ADJUSTMENT.equals(g.ledgerSource()) ? ledger.retroGroup(g.groupKey()) : null;
        LocalDate end = g.periodStart().withDayOfMonth(g.periodStart().lengthOfMonth());
        String sourceKey = sourceKey(g, card, retro);
        var rule = invoiceService.rule(g.projectId(), sourceKey, end);
        if (!rule.invoiceable()) {
            return 0;
        }
        // 只有单店服务费、要货货款按规则收入流解析开票主体；其余用组里带的主体（通用卡酒吧行不得按 isr_catering 的 table_dining 错开到订台餐饮主体名下）。
        String subject = g.sellerEntityId();
        if (("single_bar_service_fee".equals(g.ledgerSource()) || SERVICE_FEE_RETRO.equals(g.ledgerSource())
                || "inventory_transfer".equals(g.ledgerSource())) && rule.revenueStream() != null) {
            // 1202-R2（PGM:498）：由这一组所属月月末的收款公司开，追溯补收看原计费月。
            var hit = attribution.resolveAttribution(g.projectId(), rule.revenueStream(), RevenueStreamAttributionRepository.monthEnd(
                    SERVICE_FEE_RETRO.equals(g.ledgerSource()) ? ledger.serviceFeeBillingMonth(g.groupKey(), g.projectId()) : g.periodStart()));
            subject = hit != null && "entity".equals(hit.beneficiaryKind()) ? hit.managementEntityId() : null;
        } else if (SettlementPostingService.SOURCE_PASS_DOMAIN_DIRECT_SETTLEMENT.equals(g.ledgerSource())) {
            // 707-R1（规矩 64）：垫款由娱乐平台公司收回，它开票；购方是组里还垫款的主管公司。
            subject = attribution.resolveManagementEntity(g.projectId(), TicketDistributionSettlementService.REVENUE_STREAM_ALL_PASS_TICKET);
        }
        String subjectName = invoices.findEntityName(subject);
        String buyer = g.buyerEntityId();
        if (card) {
            List<String> companies = transactions.findProjectCompanies(g.projectId());
            buyer = companies.size() == 1 ? companies.getFirst() : null;
        } else if ("pass_drink_settlement".equals(g.ledgerSource()) || g.groupKey().startsWith("ppv:")
                || retro != null && PLATFORM_BUYER_SOURCES.contains(retro.source())) {
            // 第 402 条 402-R1（BSM:1691「娱乐平台公司出资的通票免费酒水」）：购方＝通票收入归属主体，取法同 290-R1 业态份额行；第 505 条 505-R1（JDN-20）
            // 通票所含商户券同。
            buyer = attribution.resolveManagementEntity(g.projectId(), TicketDistributionSettlementService.REVENUE_STREAM_ALL_PASS_TICKET);
        } else if (g.groupKey().startsWith("ppa:")) {
            // 505-R1（JDN-20）：纯游乐通票所含商户券由游乐公司出钱，购方＝游乐票收入流归属主体。
            buyer = attribution.resolveManagementEntity(g.projectId(), "amusement_ticket");
        }
        // 708-R1：通票分账追溯行上购方照旧为空，按付钱的娱乐平台公司比。
        String payer = retro != null && "ticket_distribution".equals(retro.source())
                ? attribution.resolveManagementEntity(g.projectId(), TicketDistributionSettlementService.REVENUE_STREAM_ALL_PASS_TICKET) : buyer;
        if (subject != null && subject.equals(payer)) {
            return 0;
        }
        SettlementInvoiceService.Tax tax = invoiceService.tax(subject, rule.incomeType(), invoiceable, end);
        String id = "sii_lg_" + UUID.randomUUID().toString().replace("-", "");
        invoices.insert(new SettlementInvoiceItemRecord(id, null, null, g.projectId(), g.periodStart(), end, rule.incomeType(), subject,
                subjectName != null ? subjectName : g.sellerName(), rule.invoiceItemName(), rule.taxCategory(), rule.evidenceRequired(),
                invoiceable, tax.vatRateBps(), tax.vatCent(), tax.culturalApplicable(), tax.culturalRateBps(), tax.culturalCent(),
                "pending", retro != null ? retroRemark(sourceKey, retro) : SERVICE_FEE_RETRO.equals(g.ledgerSource())
                        ? "单店门票综合服务费追溯补收（所属 " + RetroText.month(java.time.YearMonth.from(ledger.serviceFeeBillingMonth(g.groupKey(), g.projectId()))) + "）"
                        : null, actorId, null, buyer, g.buyerMerchantId(), null, g.ledgerSource(),
                g.groupKey(), sourceKey));
        audit.recordSuccess("settlement.invoice.generated", "settlement.invoice.manage", "settlement_invoice_item", id,
                "req_" + UUID.randomUUID(), null,
                Map.of("ledger_source", g.ledgerSource(), "period_start", String.valueOf(g.periodStart()), "amount_cent", invoiceable));
        return 1;
    }

    /**
     * 694-R1：组的来源键——通用卡按收款方（{@link #cardKey}）；追溯组按原来那类（通票分账同结算单分账明细——709-R1 起单店门票与指定店直付按商户业态、池分账
     * pass_pool_share，域间份额与到期未核销归属按业态同结算单业态份额行，其余用原来源名，与原单同一条规则）；其余组即台账来源。
     */
    private String sourceKey(JdbcLedgerInvoiceRepository.LedgerGroup g, boolean card, JdbcLedgerInvoiceRepository.RetroGroup retro) {
        if (card) {
            return "general_card_consume:" + cardKey(g);
        }
        if (retro == null) {
            return g.ledgerSource();
        }
        return switch (retro.source()) {
            case "ticket_distribution" -> retro.businessFormat() == null ? SettlementInvoiceService.SOURCE_PASS_POOL_SHARE
                    : SettlementInvoiceService.SOURCE_EXCLUSIVE_DIRECT + retro.businessFormat();
            case "pass_domain_share", "pass_unverified_attribution" -> retro.businessFormat() == null ? retro.source()
                    : SettlementInvoiceService.SOURCE_PASS_FORMAT_SHARE + retro.businessFormat();
            default -> retro.source();
        };
    }

    /** E1-R13 票面摘要：原来那类的中文名（709-R1 单店门票与指定店直付用其开票来源名）＋「追溯调整（所属 2026 年 11 月）」。 */
    private static String retroRemark(String sourceKey, JdbcLedgerInvoiceRepository.RetroGroup retro) {
        return (sourceKey.startsWith(SettlementInvoiceService.SOURCE_EXCLUSIVE_DIRECT) ? InvoiceSubjectRuleService.SOURCES.get(sourceKey).label()
                : FinanceService.sourceTypeLabel(retro.source())) + "追溯调整（所属 "
                + String.join("、", retro.months().stream().map(m -> RetroText.month(YearMonth.parse(m))).toList()) + "）";
    }

    /**
     * 通用卡收款方（判法不变，694-R1 起只定来源键、收入类型由规则取，初值同原映射 catering、game、show、ticket）：酒吧商户 bar；游乐票、演出票收入流归属主体
     * amusement、performance；其余（通票收入归属）other。
     */
    private String cardKey(JdbcLedgerInvoiceRepository.LedgerGroup g) {
        if (g.sellerName() != null) {
            return "bar";
        }
        if (g.sellerEntityId().equals(attribution.resolveManagementEntity(g.projectId(), "amusement_ticket"))) {
            return "amusement";
        }
        return g.sellerEntityId().equals(attribution.resolveManagementEntity(g.projectId(), "performance_ticket")) ? "performance" : "other";
    }
}
