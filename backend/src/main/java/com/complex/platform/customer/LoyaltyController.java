package com.complex.platform.customer;

import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.customer.dto.LoyaltyFreezeRequest;
import com.complex.platform.customer.dto.StoredValueCounterRefundRequest;
import com.complex.platform.customer.dto.StoredValueCounterTopupRequest;
import com.complex.platform.customer.dto.StoredValueCounterTopupCorrectionRequest;
import com.complex.platform.customer.dto.StoredValueCounterTopupReversalRequest;
import com.complex.platform.customer.dto.StoredValueCounterTopupReversalWithdrawRequest;
import com.complex.platform.customer.dto.StoredValueFreezeRequest;
import com.complex.platform.customer.dto.StoredValueFreezeResult;
import com.complex.platform.customer.dto.StoredValueFreezeWithdrawRequest;
import com.complex.platform.customer.dto.StoredValueMerchantCardConfigRequest;
import com.complex.platform.customer.dto.StoredValueMerchantRefundRuleRequest;
import com.complex.platform.customer.dto.StoredValueRefundCodeRequest;
import com.complex.platform.customer.dto.StoredValueRefundRequest;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.evidence.AuditedOperationExecutor;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 会员忠诚度后台管理（staff-token + 权限闸）：等级配置查询、积分账户冻结/解冻、手动等级评估；
 * 第2部分（V090）：储值账户冻结/解冻/退卡。
 */
@RestController
@RequestMapping("/api/v1/loyalty")
public class LoyaltyController {

    private final LoyaltyService service;
    private final StoredValueService storedValueService;
    private final CustomerRepository repository;
    private final CustomerService customerService;
    private final AuditedOperationExecutor operations;
    private final AuditEventService audit;
    private final StoredValueRefundLookupService refundLookupService;
    private final StoredValueLedgerService ledgerService;
    private final StoredValueCounterTopupService counterTopupService;
    private final StoredValueCounterTopupReversalService counterTopupReversalService;
    private final StoredValueCounterTopupCorrectionService counterTopupCorrectionService;
    private final StoredValueFreezeService freezeService;
    private final StoredValueRefundConfirmService refundConfirmService;

    // 第十八批 N 段第 124 条 124-R5（PGM L966「已拍板：所有有过程的业务动作都必须留痕……」、L738「访问被拒绝也要留痕……」）：写口任一步失败
    // 经 AuditedOperationExecutor.recordingFailure 落 OpenAPI 声明的 x-audit-event-failure 再原样抛出；服务层原本不写成功事件的，
    // 服务返回后在这里落声明的 x-audit-event-success。
    public LoyaltyController(LoyaltyService service,
                             StoredValueService storedValueService, CustomerRepository repository,
                             CustomerService customerService, AuditedOperationExecutor operations, AuditEventService audit,
                             StoredValueRefundLookupService refundLookupService, StoredValueLedgerService ledgerService,
                             StoredValueCounterTopupService counterTopupService,
                             StoredValueCounterTopupReversalService counterTopupReversalService,
                             StoredValueCounterTopupCorrectionService counterTopupCorrectionService,
                             StoredValueFreezeService freezeService, StoredValueRefundConfirmService refundConfirmService) {
        this.service = service;
        this.storedValueService = storedValueService;
        this.repository = repository;
        this.customerService = customerService;
        this.operations = operations;
        this.audit = audit;
        this.refundLookupService = refundLookupService;
        this.ledgerService = ledgerService;
        this.counterTopupService = counterTopupService;
        this.counterTopupReversalService = counterTopupReversalService;
        this.counterTopupCorrectionService = counterTopupCorrectionService;
        this.freezeService = freezeService;
        this.refundConfirmService = refundConfirmService;
    }

    /** 积分虚拟券核销领取(店员端):库存足则扣库存领实物,缺货则退回积分。 */
    @PostMapping("/points-redemptions/{redemption_id}/fulfill")
    @com.complex.platform.access.IdempotencyKeyFromPath("redemption_id") // M724-F06：没有请求体，服务层把兑换单号当提交编号；重复提交返回第一次的结果并提示已完成
    public ApiResponse<CustomerPointsRedemptionRecord> fulfillRedemption(
            @PathVariable("redemption_id") String redemptionId
    ) {
        return ApiResponse.ok(customerService.fulfillPointsRedemption(redemptionId));
    }

    /** 第十八批第 12 条：会员等级全平台一套（BSM L820/L821），不按综合体。 */
    @GetMapping("/member-levels")
    public ApiResponse<PageResponse<CustomerMemberLevelRecord>> listMemberLevels() {
        List<CustomerMemberLevelRecord> levels = repository.listMemberLevels();
        return ApiResponse.ok(new PageResponse<>(levels, 1, levels.size(), levels.size()));
    }

    @PostMapping("/points-accounts/{customer_id}/freeze")
    public ApiResponse<CustomerPointsAccountRecord> freeze(
            @PathVariable("customer_id") String customerId,
            @RequestBody(required = false) @jakarta.validation.Valid LoyaltyFreezeRequest request
    ) {
        return ApiResponse.ok(operations.recordingFailure("customer.points.freeze_failed", "customer.points.freeze", "customer_points",
                customerId, request == null ? null : request.idempotencyKey(),
                () -> service.freeze(customerId, request == null ? null : request.reason())));
    }

    @PostMapping("/points-accounts/{customer_id}/unfreeze")
    public ApiResponse<CustomerPointsAccountRecord> unfreeze(
            @PathVariable("customer_id") String customerId,
            @RequestBody(required = false) @jakarta.validation.Valid LoyaltyFreezeRequest request
    ) {
        return ApiResponse.ok(operations.recordingFailure("customer.points.unfreeze_failed", "customer.points.freeze", "customer_points",
                customerId, request == null ? null : request.idempotencyKey(),
                () -> service.unfreeze(customerId, request == null ? null : request.reason())));
    }

    @PostMapping("/points-accounts/{customer_id}/evaluate-level")
    public ApiResponse<CustomerPointsAccountRecord> evaluateLevel(
            @PathVariable("customer_id") String customerId
    ) {
        return ApiResponse.ok(operations.recordingFailure("customer.level_evaluate_failed", "customer.loyalty.evaluate", "customer_points",
                customerId, null, () -> service.evaluateLevel(customerId, Instant.now())));
    }

    // ---- 第2部分（V090）：储值账户冻结/解冻/退卡 ----

    @PostMapping("/stored-value/{customer_id}/freeze")
    public ApiResponse<StoredValueFreezeResult> freezeStoredValue(
            @PathVariable("customer_id") String customerId,
            @RequestBody @jakarta.validation.Valid StoredValueFreezeRequest request
    ) {
        return ApiResponse.ok(operations.recordingFailure("stored_value.frozen_failed", "customer.stored_value.freeze",
                "customer_stored_value", customerId, request.idempotencyKey(), () -> freezeService.freeze(customerId, request)));
    }

    @PostMapping("/stored-value/{customer_id}/unfreeze")
    public ApiResponse<StoredValueFreezeResult> unfreezeStoredValue(
            @PathVariable("customer_id") String customerId,
            @RequestBody @jakarta.validation.Valid StoredValueFreezeRequest request
    ) {
        return ApiResponse.ok(operations.recordingFailure("stored_value.unfrozen_failed", "customer.stored_value.freeze",
                "customer_stored_value", customerId, request.idempotencyKey(), () -> freezeService.unfreeze(customerId, request)));
    }

    /** 第十八批 EC 段第 638 条（规矩 48）：提交人撤回本人待审批的通用卡冻结、解冻申请，复核单一并撤掉。失败落 stored_value.freeze_request_withdraw_failed。 */
    @PostMapping("/stored-value/freeze-requests/{request_id}/withdraw")
    public ApiResponse<StoredValueFreezeResult> withdrawStoredValueFreezeRequest(
            @PathVariable("request_id") String requestId,
            @RequestBody @jakarta.validation.Valid StoredValueFreezeWithdrawRequest request
    ) {
        return ApiResponse.ok(operations.recordingFailure("stored_value.freeze_request_withdraw_failed", "customer.stored_value.freeze",
                "customer_stored_value", requestId, request.idempotencyKey(), () -> freezeService.withdraw(requestId, request)));
    }

    /**
     * 第十八批 EC 段第 637 条 637-R1（看-25 落实句「办退卡须客人短信验证码或动态码确认。」）：退卡前把验证码发到客人档案手机号。发码不算用掉单次授权，
     * 真正退卡那一次才用掉。失败落 stored_value.refund_sms_code_request_failed。
     */
    @PostMapping("/stored-value/{customer_id}/refund-code")
    @com.complex.platform.access.DoesNotConsumeSingleUseGrant
    public ApiResponse<StoredValueRefundConfirmService.SmsCodeSent> requestStoredValueRefundCode(
            @PathVariable("customer_id") String customerId,
            @RequestBody @jakarta.validation.Valid StoredValueRefundCodeRequest request
    ) {
        return ApiResponse.ok(operations.recordingFailure("stored_value.refund_sms_code_request_failed", "customer.stored_value.refund",
                "customer_stored_value", customerId, request.idempotencyKey(), () -> refundConfirmService.requestSmsCode(customerId, request)));
    }

    /** 637-R2：退卡须带客人的短信验证码或动态退卡码，柜台退卡同。 */
    @PostMapping("/stored-value/{customer_id}/refund")
    public ApiResponse<CustomerStoredValueTransactionRecord> refundStoredValue(
            @PathVariable("customer_id") String customerId,
            @RequestBody @jakarta.validation.Valid StoredValueRefundRequest request
    ) {
        return ApiResponse.ok(operations.recordingFailure("stored_value.refund_failed", "customer.stored_value.refund",
                "customer_stored_value", customerId, request.idempotencyKey(), () -> refundConfirmService.refund(customerId, request)));
    }

    /**
     * AUD-003 本店柜台/到店退款：商户预收(merchant_prepaid)卡的唯一可达退款路径。
     * staff-token + 发卡商户 scope + 退款规则 + 必填兑付凭证号，款项柜台现场兑付，审计留痕。
     */
    @PostMapping("/stored-value/{customer_id}/counter-refund")
    public ApiResponse<CustomerStoredValueTransactionRecord> counterRefundStoredValue(
            @PathVariable("customer_id") String customerId,
            @RequestBody @jakarta.validation.Valid StoredValueCounterRefundRequest request
    ) {
        return ApiResponse.ok(operations.recordingFailure("stored_value.counter_refund_failed", "customer.stored_value.refund",
                "customer_stored_value", customerId, request.idempotencyKey(), () -> refundConfirmService.counterRefund(customerId, request)));
    }

    /**
     * 第十八批 CT 段第 424 条 424-R3（BSM:833 第十八批裁决 79 新句「商户级卡的发行、充值……完全由发卡商户自行办理，不经平台」；BSM:1066、ENUM:107
     * 「现金（记收款人）、POS（记流水号+收款人）」）：发卡商户柜台开卡充值。手机号走请求体（AUD-020）；权限、商户范围、定位、校验、幂等冲突等
     * 任一步失败落 stored_value.counter_topup_failed（124-R5 同一写法），成功留痕由服务层写。
     */
    @PostMapping("/stored-value/counter-topup")
    public ApiResponse<CustomerStoredValueTransactionRecord> counterTopupStoredValue(
            @RequestBody @jakarta.validation.Valid StoredValueCounterTopupRequest request
    ) {
        return ApiResponse.ok(operations.recordingFailure("stored_value.counter_topup_failed", "customer.stored_value.topup",
                "customer_stored_value", null, request.idempotencyKey(), () -> counterTopupService.topup(request)));
    }

    /**
     * 424-R3（ENUM:86「……须在客人充值之前告知」）：柜台开卡充值前读将办的卡的扣款顺序、赠送金与退款规则；商户卡另带发卡状态（第十八批裁决 105 推出项 D7）；
     * 不挂商户的账号带所选综合体读通用卡（A3、D8）。
     */
    @GetMapping("/stored-value/counter-topup-rules")
    @com.complex.platform.access.DoesNotConsumeSingleUseGrant
    public ApiResponse<StoredValueCounterTopupRulesView> getStoredValueCounterTopupRules(
            @RequestParam(name = "project_id", required = false) String projectId
    ) {
        return ApiResponse.ok(counterTopupService.rules(projectId));
    }

    /** 第十八批裁决 105 A3：不挂商户的账号办综合体通用卡时可选的已启用综合体；挂商户的账号为空。 */
    @GetMapping("/stored-value/counter-topup-projects")
    @com.complex.platform.access.DoesNotConsumeSingleUseGrant
    public ApiResponse<Map<String, List<JdbcStoredValueCounterTopupRepository.CounterTopupProject>>> listStoredValueCounterTopupProjects() {
        return ApiResponse.ok(Map.of("items", counterTopupService.projects()));
    }

    /** 第十八批 CT 段第 424 条（第十八批裁决 105 A4）：当前账号作为收款人办理的柜台开卡充值，最近 50 笔，供申请撤销与撤回。只读，不扣单次授权，不留痕。 */
    @GetMapping("/stored-value/counter-topups/mine")
    @com.complex.platform.access.DoesNotConsumeSingleUseGrant
    public ApiResponse<Map<String, List<StoredValueCounterTopupReversalService.CounterTopupRow>>> listMyStoredValueCounterTopups() {
        return ApiResponse.ok(Map.of("items", counterTopupReversalService.listMine()));
    }

    /**
     * 第十八批 CT 段第 424 条（第十八批裁决 105 A4「办理人填理由、本店主管（直接上级）批准后撤销该笔」）：办理人本人申请撤销一笔柜台开卡充值。任一步失败落
     * stored_value.counter_topup_reversal_request_failed（124-R5 同一写法），成功留痕由服务层写。
     */
    @PostMapping("/stored-value/counter-topups/{txn_id}/reversal-requests")
    public ApiResponse<StoredValueCounterTopupReversalService.ReversalRecord> requestStoredValueCounterTopupReversal(
            @PathVariable("txn_id") String txnId,
            @RequestBody @jakarta.validation.Valid StoredValueCounterTopupReversalRequest request
    ) {
        return ApiResponse.ok(operations.recordingFailure("stored_value.counter_topup_reversal_request_failed", "customer.stored_value.topup",
                "customer_stored_value", txnId, request.idempotencyKey(), () -> counterTopupReversalService.request(txnId, request)));
    }

    /** 第 1184 条（BSM:833 录错手机号更正）：当前账号可以发起更正的柜台充值——原办理人已无法办理的那些，最近 50 笔。只读，不扣单次授权，不留痕。 */
    @GetMapping("/stored-value/counter-topup-corrections/candidates")
    @com.complex.platform.access.DoesNotConsumeSingleUseGrant
    public ApiResponse<Map<String, List<StoredValueCounterTopupCorrectionService.CorrectionCandidate>>> listStoredValueCounterTopupCorrectionCandidates(
            @RequestParam(value = "from", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate from,
            @RequestParam(value = "to", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate to
    ) {
        return ApiResponse.ok(Map.of("items", counterTopupCorrectionService.candidates(from, to)));
    }

    /**
     * 第 1184 条（BSM:833「由原办理人的直接上级凭原收款凭据发起，经再上一级批准、财务复核后，把该笔充值的本金与赠送金改到正确的充值人名下」）。任一步失败落
     * stored_value.counter_topup_correction_request_failed（124-R5 同一写法），成功留痕由服务层写。
     */
    @PostMapping("/stored-value/counter-topups/{txn_id}/correction-requests")
    public ApiResponse<StoredValueCounterTopupReversalService.ReversalRecord> requestStoredValueCounterTopupCorrection(
            @PathVariable("txn_id") String txnId,
            @RequestBody @jakarta.validation.Valid StoredValueCounterTopupCorrectionRequest request
    ) {
        return ApiResponse.ok(operations.recordingFailure("stored_value.counter_topup_correction_request_failed", "customer.stored_value.topup",
                "customer_stored_value", txnId, request.idempotencyKey(), () -> counterTopupCorrectionService.request(txnId, request)));
    }

    /** 第十八批 CT 段第 424 条（规矩 48）：申请人撤回本人待审批的柜台充值撤销或更正申请，复核单一并撤掉。失败落 stored_value.counter_topup_reversal_withdraw_failed。 */
    @PostMapping("/stored-value/counter-topup-reversal-requests/{request_id}/withdraw")
    public ApiResponse<StoredValueCounterTopupReversalService.ReversalRecord> withdrawStoredValueCounterTopupReversal(
            @PathVariable("request_id") String requestId,
            @RequestBody @jakarta.validation.Valid StoredValueCounterTopupReversalWithdrawRequest request
    ) {
        return ApiResponse.ok(operations.recordingFailure("stored_value.counter_topup_reversal_withdraw_failed", "customer.stored_value.topup",
                "customer_stored_value", requestId, request.idempotencyKey(), () -> counterTopupReversalService.withdraw(requestId, request)));
    }

    /**
     * 第十八批 AZ 段第 278 条 278-R1（ENUM:86「余额管理与退款均由长沙项目公司负责」；BSM:833「商户的员工只能管理本商户发行的储值卡」）：
     * 退卡查卡——按手机号列出客人名下当前账号可办理退卡的卡。手机号走请求体、不进 URL（AUD-020）；查询不扣单次授权（M723，操作员 2026-10-03）。
     */
    @PostMapping("/stored-value/refund-cards/lookup")
    @com.complex.platform.access.DoesNotConsumeSingleUseGrant
    public ApiResponse<List<StoredValueRefundLookupService.StoredValueRefundCard>> lookupStoredValueRefundCards(
            @RequestBody CustomerAccountLookupRequest request
    ) {
        return ApiResponse.ok(refundLookupService.lookup(request == null ? null : request.phone()));
    }

    /**
     * 第十八批 BD 段第 364 条 364-R1（BSM:833「运营端提供储值台账，可按客人、商户、期间查询逐笔明细与余额构成。」）：储值台账查询。
     * 手机号走请求体、不进 URL（AUD-020）；查询不扣单次授权（同退卡查卡）。
     */
    @PostMapping("/stored-value/ledger/query")
    @com.complex.platform.access.DoesNotConsumeSingleUseGrant
    public ApiResponse<PageResponse<StoredValueLedgerService.LedgerRow>> queryStoredValueLedger(
            @RequestBody(required = false) StoredValueLedgerService.QueryRequest request
    ) {
        return ApiResponse.ok(ledgerService.query(request));
    }

    // ---- B1d⑤ phase3：商户级卡退款规则配置（发卡商户自设可否退/比例）----

    @PostMapping("/stored-value/merchant-refund-rules")
    public ApiResponse<StoredValueMerchantRefundRuleRecord> configureMerchantRefundRule(
            @RequestBody @jakarta.validation.Valid StoredValueMerchantRefundRuleRequest request
    ) {
        return ApiResponse.ok(operations.recordingFailure("stored_value.merchant_refund_rule_failed", "customer.stored_value.refund",
                "merchant", request.merchantId(), null, () -> {
                    StoredValueMerchantRefundRuleRecord saved = storedValueService.configureMerchantRefundRule(
                            request.merchantId(),
                            request.refundAllowed() == null || request.refundAllowed(),
                            request.refundRatioBps() == null ? 10000 : request.refundRatioBps());
                    audit.recordSuccess("stored_value.merchant_refund_rule_configured", "customer.stored_value.refund", "merchant",
                            request.merchantId(), null, null, java.util.Map.of("refund_allowed", saved.refundAllowed(),
                                    "refund_ratio_bps", saved.refundRatioBps()));
                    return saved;
                }));
    }

    @GetMapping("/stored-value/merchant-refund-rules/{merchant_id}")
    public ApiResponse<StoredValueMerchantRefundRuleRecord> getMerchantRefundRule(
            @PathVariable("merchant_id") String merchantId
    ) {
        return ApiResponse.ok(storedValueService.getMerchantRefundRule(merchantId));
    }

    // ---- AUD-061：商户卡发卡设置：发卡资格 + 资金模式（只可商户预收）+ 消费扣款顺序；第十八批 CL 段 423-R1（第十八批裁决 79）只由发卡商户在商户后台自行设置 ----

    @PostMapping("/stored-value/merchant-card-config")
    public ApiResponse<StoredValueMerchantRefundRuleRecord> configureMerchantCard(
            @RequestBody @jakarta.validation.Valid StoredValueMerchantCardConfigRequest request
    ) {
        return ApiResponse.ok(operations.recordingFailure("stored_value.merchant_card_config_failed", "customer.stored_value.refund",
                "merchant", request.merchantId(), null, () -> {
                    StoredValueMerchantRefundRuleRecord saved = storedValueService.configureMerchantCard(
                            request.merchantId(),
                            Boolean.TRUE.equals(request.cardIssuanceEnabled()),
                            request.fundOwnership(),
                            request.consumeOrder());
                    audit.recordSuccess("stored_value.merchant_card_configured", "customer.stored_value.refund", "merchant",
                            request.merchantId(), null, null, java.util.Map.of());
                    return saved;
                }));
    }

    // 第十八批第 11 条：通用卡与商户级卡充值赠送比例改走奖励规则版本审批（POST /api/v1/loyalty/ticket-reward-configs，
    // kind=stored_value_bonus / merchant_card_bonus），原「存即生效」的 bonus-policies 端点删除。

    // 积分转赠风控配置已随「积分转赠下线」移除（HTML：积分不支持会员间转赠）。
}
