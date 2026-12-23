package com.complex.platform.dividend;

// 文件版本：V0.09

import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.dividend.DividendRecords.DividendComputeResultRecord;
import com.complex.platform.dividend.DividendRecords.DividendPeriodHoldRecord;
import com.complex.platform.dividend.DividendRecords.DividendPlanRecord;
import com.complex.platform.dividend.DividendRecords.DividendReserveLedgerRecord;
import com.complex.platform.dividend.DividendRecords.DividendReserveReleaseRecord;
import com.complex.platform.dividend.DividendRecords.DividendStatementDetailRecord;
import com.complex.platform.dividend.DividendRecords.DividendStatementRecord;
import com.complex.platform.dividend.dto.DividendActionRequest;
import com.complex.platform.dividend.dto.DividendCloseoutRequest;
import com.complex.platform.dividend.dto.DividendComputeRequest;
import com.complex.platform.dividend.dto.DividendHoldRequest;
import com.complex.platform.dividend.dto.DividendLoanRequest;
import com.complex.platform.dividend.dto.DividendPlanRequest;
import com.complex.platform.dividend.dto.DividendTaxRateRequest;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 持股分红端点（V299）。权限：view=方案/计算单只读（商户 scope 强制），manage=配置/算单/审批/发放。 */
@RestController
@RequestMapping("/api/v1/finance/dividends")
public class DividendController {

    private final DividendService service;
    private final DividendCloseoutService closeouts;
    private final DividendTaxRateService taxRates;
    private final DividendLoanService loans;
    // 第十八批 DS 段第 729 条 729-R2：分红方案待审批版本撤回。
    private final DividendPlanWithdrawService planWithdrawals;

    public DividendController(DividendService service, DividendCloseoutService closeouts, DividendTaxRateService taxRates,
                              DividendLoanService loans, DividendPlanWithdrawService planWithdrawals) {
        this.service = service;
        this.closeouts = closeouts;
        this.taxRates = taxRates;
        this.loans = loans;
        this.planWithdrawals = planWithdrawals;
    }

    @GetMapping("/plans")
    public ApiResponse<List<DividendPlanRecord>> listPlans(
            @RequestParam(value = "merchant_id", required = false) String merchantId) {
        return ApiResponse.ok(service.listPlans(merchantId));
    }

    @PostMapping("/plans")
    public ApiResponse<DividendPlanRecord> createPlan(@RequestBody DividendPlanRequest request) {
        return ApiResponse.ok(service.createPlan(request));
    }

    @PutMapping("/plans/{id}")
    public ApiResponse<DividendPlanRecord> updatePlan(
            @PathVariable("id") String planId,
            @RequestBody DividendPlanRequest request) {
        return ApiResponse.ok(service.updatePlan(planId, request));
    }

    /** 第十八批 DS 段第 729 条 729-R2（规矩 48）：撤回待审批的方案版本（提交人本人或最高权限，不填理由）。 */
    @PostMapping("/plans/{id}/withdraw")
    public ApiResponse<DividendPlanRecord> withdrawPlan(@PathVariable("id") String planId,
                                                        @RequestBody(required = false) DividendTaxRateService.WithdrawRequest request) {
        return ApiResponse.ok(planWithdrawals.withdraw(planId, request));
    }

    @PostMapping("/statements/compute")
    public ApiResponse<DividendComputeResultRecord> compute(@RequestBody DividendComputeRequest request) {
        return ApiResponse.ok(service.compute(request));
    }

    @GetMapping("/statements")
    public ApiResponse<PageResponse<DividendStatementRecord>> listStatements(
            @RequestParam(value = "merchant_id", required = false) String merchantId,
            @RequestParam(value = "kind", required = false) String kind,
            @RequestParam(value = "period_label", required = false) String periodLabel,
            @RequestParam(value = "status", required = false) String status,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "page_size", defaultValue = "50") int pageSize) {
        return ApiResponse.ok(service.listStatements(merchantId, kind, periodLabel, status, page, pageSize));
    }

    @GetMapping("/statements/{id}")
    public ApiResponse<DividendStatementDetailRecord> getStatement(@PathVariable("id") String statementId) {
        return ApiResponse.ok(service.getStatement(statementId));
    }

    /** FS-014 财务登记依法可分配金额（finance.dividend.manage；仅正式草稿/已驳回单，按核定额取小重算）。 */
    @PostMapping("/statements/{id}/legal-confirmation")
    public ApiResponse<DividendStatementRecord> confirmLegal(
            @PathVariable("id") String statementId,
            @RequestBody com.complex.platform.dividend.dto.DividendLegalConfirmationRequest request) {
        return ApiResponse.ok(service.confirmLegal(statementId, request));
    }

    @PostMapping("/statements/{id}/submit")
    public ApiResponse<DividendStatementRecord> submit(
            @PathVariable("id") String statementId, @RequestBody DividendActionRequest request) {
        return ApiResponse.ok(service.submit(statementId, request));
    }

    @PostMapping("/statements/{id}/approve")
    public ApiResponse<DividendStatementRecord> approve(
            @PathVariable("id") String statementId, @RequestBody DividendActionRequest request) {
        return ApiResponse.ok(service.approve(statementId, request));
    }

    @PostMapping("/statements/{id}/reject")
    public ApiResponse<DividendStatementRecord> reject(
            @PathVariable("id") String statementId, @RequestBody DividendActionRequest request) {
        return ApiResponse.ok(service.reject(statementId, request));
    }

    @PostMapping("/statements/{id}/mark-paid")
    public ApiResponse<DividendStatementRecord> markPaid(
            @PathVariable("id") String statementId, @RequestBody DividendActionRequest request) {
        return ApiResponse.ok(service.markPaid(statementId, request));
    }

    // ── V304 发放保护线留存·释放 ──────────────────────────────

    /** 待释放/已释放留存台账（商户 scope 强制）；released=pending 仅待释放 / released 仅已释放 / 空=全部。 */
    @GetMapping("/reserve-releases")
    public ApiResponse<PageResponse<DividendReserveLedgerRecord>> listReserveLedger(
            @RequestParam(value = "merchant_id", required = false) String merchantId,
            @RequestParam(value = "released", required = false) String released,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "page_size", defaultValue = "50") int pageSize) {
        return ApiResponse.ok(service.listReserveLedger(merchantId, released, page, pageSize));
    }

    /** 手动释放某计算单的发放保护线留存（finance.dividend.manage）。 */
    @PostMapping("/statements/{id}/release-reserve")
    public ApiResponse<DividendReserveReleaseRecord> releaseReserve(
            @PathVariable("id") String statementId, @RequestBody DividendActionRequest request) {
        return ApiResponse.ok(service.releaseReserve(statementId, request));
    }

    // ── 211-R1 整期暂不分红／暂缓分红登记（第十八批裁决 43）──────────

    /** 登记列表（finance.dividend.view，平台口径）。 */
    @GetMapping("/holds")
    public ApiResponse<List<DividendPeriodHoldRecord>> listHolds() {
        return ApiResponse.ok(service.listHolds());
    }

    /** 登记暂不分红或暂缓分红（finance.dividend.manage；该期正式草稿随登记作废）。 */
    @PostMapping("/holds")
    public ApiResponse<DividendPeriodHoldRecord> recordHold(@RequestBody DividendHoldRequest request) {
        return ApiResponse.ok(service.recordHold(request));
    }

    /** 恢复暂缓分红（finance.dividend.manage；只对未恢复的暂缓分红）。 */
    @PostMapping("/holds/{hold_id}/lift")
    public ApiResponse<DividendPeriodHoldRecord> liftHold(
            @PathVariable("hold_id") String holdId, @RequestBody DividendHoldRequest.Lift request) {
        return ApiResponse.ok(service.liftHold(holdId, request));
    }

    // ── 第十八批 AQ 段第 243 条 243-R1 酒吧关停结算（BSM:1787）──────────

    /** 关停结算列表（finance.dividend.view，平台口径）；merchant_id 非空只看该商户。待提交核实的款项现查，其余取提交核实时的快照。 */
    @GetMapping("/closeouts")
    public ApiResponse<List<DividendCloseoutService.Closeout>> listCloseouts(
            @RequestParam(value = "merchant_id", required = false) String merchantId) {
        return ApiResponse.ok(closeouts.list(merchantId));
    }

    /** 登记关停结算（finance.dividend.manage；只适用于酒吧，一家酒吧一条；不改商户状态、不动应付）。 */
    @PostMapping("/closeouts")
    public ApiResponse<DividendCloseoutService.Closeout> registerCloseout(@RequestBody DividendCloseoutRequest request) {
        return ApiResponse.ok(closeouts.register(request));
    }

    @PostMapping("/closeouts/{id}/exit-review")
    public ApiResponse<DividendCloseoutService.Closeout> reviewCloseoutExit(
            @PathVariable("id") String closeoutId, @RequestBody DividendCloseoutRequest.ExitReview request) {
        return ApiResponse.ok(closeouts.reviewExit(closeoutId, request));
    }

    /** 登记公司已转入法定清算（finance.dividend.manage；已提交核实的退回重新送核，不核销、不改账）。 */
    @PostMapping("/closeouts/{id}/liquidation")
    public ApiResponse<DividendCloseoutService.Closeout> registerCloseoutLiquidation(
            @PathVariable("id") String closeoutId, @RequestBody DividendCloseoutRequest.Liquidation request) {
        return ApiResponse.ok(closeouts.registerLiquidation(closeoutId, request));
    }

    /** 提交财务、法务核实（finance.dividend.manage；本次分红出单后，逐条填法律性质与处理方式，进统一审批）。 */
    @PostMapping("/closeouts/{id}/submit")
    public ApiResponse<DividendCloseoutService.Closeout> submitCloseout(
            @PathVariable("id") String closeoutId, @RequestBody DividendCloseoutRequest.Submit request) {
        return ApiResponse.ok(closeouts.submit(closeoutId, request));
    }

    /** 按核实结果登记一条款项的处理（finance.dividend.manage；核实通过后，每条一次）。 */
    @PostMapping("/closeouts/{id}/items/{item_id}/handle")
    public ApiResponse<DividendCloseoutService.Closeout> handleCloseoutItem(
            @PathVariable("id") String closeoutId, @PathVariable("item_id") String itemId,
            @RequestBody DividendCloseoutRequest.Handle request) {
        return ApiResponse.ok(closeouts.handle(closeoutId, itemId, request));
    }

    /** 结案（finance.dividend.manage；核实通过且每条款项都已登记处理）。 */
    @PostMapping("/closeouts/{id}/close")
    public ApiResponse<DividendCloseoutService.Closeout> closeCloseout(
            @PathVariable("id") String closeoutId, @RequestBody DividendActionRequest request) {
        return ApiResponse.ok(closeouts.close(closeoutId, request));
    }

    // ── 第十八批 AX 段第 271 条 271-R1 全平台统一分红代扣个税税率（BSM:1776）──────────

    /** 税率版本列表（finance.dividend.view，平台口径）：全部版本，生效起始日新的在前，出厂版本在末。 */
    @GetMapping("/tax-rates")
    public ApiResponse<List<DividendTaxRateService.Version>> listTaxRates() {
        return ApiResponse.ok(taxRates.list());
    }

    /** 提交新税率版本（finance.dividend.manage；税率、上下限、生效起始日期与理由必填，进财务、税务、法务三审与最高确认）。 */
    @PostMapping("/tax-rates")
    public ApiResponse<DividendTaxRateService.Version> submitTaxRate(@RequestBody DividendTaxRateRequest request) {
        return ApiResponse.ok(taxRates.submit(request));
    }

    /** 第十八批 DS 段第 710 条 710-R2：撤回审批中的版本（finance.dividend.manage；提交人本人或最高权限，复核单一并撤掉）。 */
    @PostMapping("/tax-rates/{id}/withdraw")
    public ApiResponse<DividendTaxRateService.Version> withdrawTaxRate(@PathVariable("id") String id,
            @RequestBody(required = false) DividendTaxRateService.WithdrawRequest request) {
        return ApiResponse.ok(taxRates.withdraw(id, request));
    }

    // ── 第十八批 AX 段第 273 条 273-R1 公司向酒吧借款登记（PGM:436）──────────

    /**
     * 借款列表（finance.dividend.view，平台口径）；merchant_id 非空只看该酒吧。带所挂应付的未还本息与状态（按该酒吧当前营业日判）。
     * 第十八批 DF 段 459-R6（J459-17，PGM:436「分红方案提交时须附借款清偿情况」）：statement_id 非空即分红单详情随单列出——出借日不晚于该单提交日的借款，
     * 未还本息与状态按提交时（草稿按今天）。
     */
    @GetMapping("/loans")
    public ApiResponse<List<DividendLoanService.Loan>> listLoans(
            @RequestParam(value = "merchant_id", required = false) String merchantId,
            @RequestParam(value = "statement_id", required = false) String statementId) {
        return ApiResponse.ok(loans.list(merchantId, statementId));
    }

    /** 登记借款（finance.dividend.manage；只适用于酒吧；同事务挂酒吧应付，还款走付款确认与登记付款）。 */
    @PostMapping("/loans")
    public ApiResponse<DividendLoanService.Loan> registerLoan(@RequestBody DividendLoanRequest request) {
        return ApiResponse.ok(loans.register(request));
    }
}
