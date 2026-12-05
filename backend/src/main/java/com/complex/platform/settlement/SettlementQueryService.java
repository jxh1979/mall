package com.complex.platform.settlement;

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.finance.FinanceRepository;
import java.time.Instant;
import java.time.LocalDate;
import java.time.YearMonth;
import org.springframework.stereotype.Service;

/**
 * 平台侧结算审阅(2026-07-05 审计断层②)只读查询服务。
 * 此前结算流水只落 DB + 月度 Job,平台操作员无页面查看;本服务提供分页只读列表。
 */
@Service
public class SettlementQueryService {

    private static final int MAX_SIZE = 100;

    private final JdbcSettlementTransactionRepository repository;
    private final JdbcSettlementBillRepository billRepository;
    private final TicketDistributionSettlementService distribution;
    private final BusinessDayResolver businessDays;
    private final FinanceRepository finance;
    private final TicketRetroEngine retroEngine;
    private final InternalPriceRetroAmounts internalPriceRetro;

    public SettlementQueryService(JdbcSettlementTransactionRepository repository,
                                  JdbcSettlementBillRepository billRepository,
                                  TicketDistributionSettlementService distribution,
                                  BusinessDayResolver businessDays,
                                  FinanceRepository finance,
                                  TicketRetroEngine retroEngine,
                                  InternalPriceRetroAmounts internalPriceRetro) {
        this.repository = repository;
        this.billRepository = billRepository;
        this.distribution = distribution;
        this.businessDays = businessDays;
        this.finance = finance;
        this.retroEngine = retroEngine;
        this.internalPriceRetro = internalPriceRetro;
    }

    public PageResponse<JdbcSettlementTransactionRepository.SettlementTransactionView> listSettlements(
            String projectId, String merchantId, java.util.Set<String> projects, int page, int size) {
        int safePage = Math.max(1, page);
        int safeSize = Math.min(MAX_SIZE, Math.max(1, size));
        String project = blankToNull(projectId);
        String merchant = blankToNull(merchantId);
        // 第十八批 DD 段 458-R1：projects 为可触及的综合体（null＝不收窄），与 projectId 等筛选同时生效。
        long total = repository.countVerificationSettled(project, merchant, projects);
        // ponytail: 逐行至多三次索引查询（页长上限 100）；慢了再按（项目, 月）去重。
        var items = repository.listVerificationSettled(project, merchant, projects, safeSize, (safePage - 1) * safeSize).stream()
                .map(row -> row.withSettlementState(transactionState(row.projectId(), row.businessAt())))
                .toList();
        return new PageResponse<>(items, safePage, safeSize, total);
    }

    /**
     * 第十八批 AL 段 240-R1（ENUM:192「结算状态 草稿、待复核、已确认、已调整、已归档」；第十八批裁决 54「通票流水（随所属月结单）……
     * 未出结果或未出账→草稿；……已出结果或已入账→已确认；……所属综合体该月已封账（裁决 41）→已归档」；裁决 64「只有本身已确认或已调整、
     * 且该月已封账的才显示已归档」）：一笔通票核销结算流水的五态结算状态，随所属月结单——营业日所在月（与月窗同口径）的本项目单，
     * 取不到再取平台单；单未出或不是已确认、已结清→草稿；否则该综合体该月已封账→已归档，未封账→已确认。只是显示口径，不改流水原状态。
     * 指标明细页结算三指标（240-R3）共用。
     */
    public String transactionState(String projectId, Instant businessAt) {
        YearMonth month = YearMonth.from(businessDays.businessDate(projectId, null, businessAt));
        LocalDate start = month.atDay(1);
        String status = billRepository.findBillStatusByPeriod(projectId, start, month.atEndOfMonth());
        if (status == null && projectId != null) {
            status = billRepository.findBillStatusByPeriod(null, start, month.atEndOfMonth());
        }
        if (!"confirmed".equals(status) && !"settled".equals(status)) {
            return "draft";
        }
        return finance.periodCloseExists(projectId, start) ? "archived" : "confirmed";
    }

    /**
     * S4 财务对账:月度结算单头列表(最多近 24 单)。回答三个问题——这单收了多少门票综合服务费、
     * 池链支与专属支各多少、归了谁(收款主体中文名)。金额带符号:负数月 = 当月净追回。
     */
    public java.util.List<JdbcSettlementBillRepository.BillSummary> listBills(String projectId, String month, java.util.Set<String> projects) {
        java.time.LocalDate periodStart = null;
        if (month != null && !month.isBlank()) {
            periodStart = java.time.YearMonth.parse(month.trim()).atDay(1);
        }
        return billRepository.listBills(blankToNull(projectId), periodStart, projects, 24);
    }

    /**
     * 第十八批 AI 段 237-R2（BSM:1754「通票结算审阅财务侧设置独立审阅台账，按项目、经营域、责任主体和实际提供方列明第三方渠道费用、域间份额、
     * 域内分配、内部结算价权益、酒吧入场可分配池和责任主体承担的差额」）：某张月度结算单的审阅明细三段——经营域份额、域内分配、按实际提供方的
     * 内部结算价权益（月窗同该单月结）。项目、酒吧入场可分配池与整单渠道费用在结算单头列（{@link #listBills}）。
     */
    public BillReview billReview(String billId) {
        JdbcSettlementBillRepository.OverPoolContext bill = billRepository.findOverPoolContext(billId);
        if (bill == null) {
            throw ApiException.notFound("SETTLEMENT_BILL_NOT_FOUND", "结算单不存在：" + billId);
        }
        YearMonth month = YearMonth.from(bill.periodStart());
        java.time.Instant[] window = distribution.monthWindow(bill.projectId(), month);
        return new BillReview(billRepository.listFormatShareViews(billId), billRepository.listItemViews(billId),
                billRepository.aggregateInternalPriceByProvider(bill.projectId(), window[0], window[1]), retroEngine.lines(billId),
                retroEngine.onOriginalBill(billId), internalPriceRetro.byProvider(bill.projectId(), month),
                internalPriceRetro.ofBill(bill.projectId(), month));
    }

    /**
     * 第十八批 AI 段 237-R2：结算单审阅明细（经营域份额、域内分配、按实际提供方的内部结算价权益）。第十八批 DH 段第 395 条 E1-R11（追-67、追-68）：
     * retroLines＝本单追溯行（哪份申请、哪类、哪家或哪业态、补或退、金额、所属原月）；retroOfThisBill＝别的月的单里回头改到本单的行。
     * 第十八批 DH 段第 395 条 E1P-R7（追-67、追-68）：internalPriceRetroByProvider＝本单账期月里送酒、指定店套餐店家那一层的内部结算价追溯（含冲回）按提供方合计；
     * internalPriceRetroOfThisBill＝明细营业日落在本单账期月、已执行的这两类追溯按申请、执行月、提供方的影响。单头、月合计、份额行都不含。
     */
    public record BillReview(java.util.List<JdbcSettlementBillRepository.FormatShareView> domainShares,
                             java.util.List<JdbcSettlementBillRepository.ItemView> allocations,
                             java.util.List<JdbcSettlementBillRepository.ProviderInternalPrice> internalPriceByProvider,
                             java.util.List<TicketRetroEngine.RetroLine> retroLines,
                             java.util.List<TicketRetroEngine.RetroOnOriginal> retroOfThisBill,
                             java.util.List<InternalPriceRetroAmounts.ProviderRetro> internalPriceRetroByProvider,
                             java.util.List<InternalPriceRetroAmounts.RetroOfBill> internalPriceRetroOfThisBill) {
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }
}
