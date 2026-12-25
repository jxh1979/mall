package com.complex.platform.bar;

// 文件版本：V0.01

import static com.complex.platform.bar.BarBillRecords.billAdjustmentSnapshot;
import static com.complex.platform.bar.BarBillRecords.billSlug;
import static com.complex.platform.bar.BarBillRecords.billWithAmounts;
import static com.complex.platform.bar.BarValidation.requireText;
import static com.complex.platform.bar.BarValidation.safeList;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotentReplayContext;
import com.complex.platform.evidence.AuditEventService;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 第 745 条（BSM:1070「免单只有以下三种情形，除此之外不得免单：……发生重大责任事故，或客人在店内受伤、遭受严重骚扰的，可以考虑免单，
 * 须经店长、夜班值班经理与娱乐平台公司负责人三方批准」）：把一张未结账单还没付的全部免掉，服务费按免掉的比例跟着冲（BSM:1077「服务费由商户代收」）。
 */
final class BarAccidentWaiverBilling {

    private final BarBillingService billing;
    private final BarRepository repository;
    private final AuthorizationService authorization;
    private final AuditEventService audit;

    BarAccidentWaiverBilling(BarBillingService billing, BarRepository repository, AuthorizationService authorization, AuditEventService audit) {
        this.billing = billing;
        this.repository = repository;
        this.authorization = authorization;
        this.audit = audit;
    }

    /**
     * 准入闸排在业务校验前面：办不了的先在这里拦下，不送去惊动三位审批人。办成过的同一次提交交给幂等层返回第一次的结果。
     * 别家的账单留给准入闸拒，它会记下是谁在动别家的单。
     */
    void precheck(String billId, BarBillAdjustmentRequest request) {
        BarBillRecord bill = repository.findBillById(billId).orElseThrow(BarAccidentWaiverBilling::billNotFound);
        try {
            billing.checkMerchantOwnership(bill.merchantId());
        } catch (ApiException outOfScope) {
            return;
        }
        if (repository.listBillAdjustments(billId).stream().noneMatch(a -> request.idempotencyKey().equals(a.idempotencyKey()))) {
            check(bill, request);
        }
    }

    BarBillAdjustmentRecord apply(String billId, BarBillAdjustmentRequest request) {
        BarBillRecord bill = repository.findBillByIdForUpdate(billId).orElseThrow(BarAccidentWaiverBilling::billNotFound);
        check(bill, request);
        String review = IdempotentReplayContext.admissionRelease();
        if (review == null && !authorization.isMasterAuthority(authorization.currentActor())) {
            throw ApiException.forbidden("BAR_WAIVER_APPROVAL_REQUIRED", "事故免单须经店长、夜班值班经理与娱乐平台公司负责人三方批准");
        }
        long amount = request.amountCent();
        long after = bill.payableAmountCent() - amount;
        String key = request.idempotencyKey();
        String id = "bill_adjustment_" + billSlug(bill.id() + ":waiver:" + key);
        long fee = billing.payrollSources == null ? 0L : billing.payrollSources.waiveServiceFee(bill, amount, id);
        long cost = billing.goodsCost(bill);
        Instant now = Instant.now();
        String snapshot = billing.sourced(bill, null, amount - fee,
                billAdjustmentSnapshot(bill, after, bill.paymentStatus(), bill.settlementStatus(), null));
        repository.saveBill(billWithAmounts(bill, bill.subtotalAmountCent(), bill.discountAmountCent(), bill.depositDeductAmountCent(), after,
                bill.paidAmountCent(), bill.paymentStatus(), bill.settlementStatus(), now));
        BarBillAdjustmentRecord saved = repository.saveBillAdjustment(new BarBillAdjustmentRecord(id, bill.id(), "waiver", amount,
                bill.payableAmountCent(), after, request.reason().trim(), authorization.currentActor().id(), true, "applied", key,
                safeList(request.evidenceAttachmentIds()), null,
                snapshot.substring(0, snapshot.length() - 1) + ",\"circumstance\":\"" + request.circumstance() + "\",\"" + BarItemReturnBilling.SERVICE_FEE
                        + "\":" + fee + ",\"internal_cost_cent\":" + cost + ",\"review_id\":\"" + (review == null ? "" : review) + "\"}",
                now, null));
        audit.recordSuccess("bar.bill_accident_waived", "bar.bill.adjust", "bar_bill", bill.id(), null, key,
                Map.of("circumstance", request.circumstance(), "amount_cent", amount, "service_fee_cent", fee, "internal_cost_cent", cost,
                        "review_id", review == null ? "" : review));
        return saved;
    }

    private void check(BarBillRecord bill, BarBillAdjustmentRequest request) {
        billing.checkMerchantOwnership(bill.merchantId());
        if (request.circumstance() == null || !BarBillAdjustmentRequest.CIRCUMSTANCES.containsKey(request.circumstance())) {
            throw ApiException.badRequest("BAR_WAIVER_CASE_REQUIRED", "请选择免单情形：" + String.join("、", BarBillAdjustmentRequest.CIRCUMSTANCES.values()));
        }
        requireText(request.reason(), "reason");
        BarBillingService.requireNotAbnormalOrVoid(bill);
        // 挂了账的另有一笔应收在财务，免掉账单冲不掉它；已合并的看主单。
        if (Set.of("settled", "merged", "receivable").contains(bill.settlementStatus())) {
            throw ApiException.conflict("BAR_BILL_NOT_ADJUSTABLE", "只有还没结账的账单才能免单");
        }
        if (BarMinSpend.gapCent(repository, bill) > 0) {
            throw ApiException.conflict("BAR_WAIVER_MIN_SPEND_FIRST", "请先补足最低消费再免单");
        }
        long unpaid = Math.max(0L, bill.payableAmountCent() - bill.paidAmountCent());
        if (unpaid == 0L || request.amountCent() == null || request.amountCent() != unpaid) {
            throw ApiException.conflict("BAR_WAIVER_AMOUNT_MISMATCH", "只能把还没付的全部免掉，当前是 " + BarUnpaidCloseTodoService.money(unpaid) + "，请刷新");
        }
    }

    private static ApiException billNotFound() {
        return ApiException.notFound("BAR_BILL_NOT_FOUND", "账单不存在或已被删除");
    }
}
