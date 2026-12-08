package com.complex.platform.finance;

// 文件版本：V0.01

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.api.ApiException;
import java.time.Instant;
import java.time.LocalDate;
import org.springframework.stereotype.Service;

/**
 * 第十八批 CT 段第 424 条，第十八批裁决 105 A3（J424-129 操作员选「服务台可办」：「……钱记长沙项目公司预收款，写法同商户柜台。」；ENUM:86「充值资金由
 * 长沙项目公司统一收取并作为预收款挂账」）：综合体通用卡柜台充值的预收台账。与通用卡线上充值的内部核算行同一口径（方向 internal_accounting、收款主体
 * platform_self、来源类型 stored_value_topup「通用卡储值充值」，登记即结清），另记所办综合体；来源为本笔充值流水（每笔唯一）。落账营业日已锁定
 * 409 DAY_CLOSE_LOCKED，由调用方整笔回滚。FinanceService 已超 1500 行，新动作放本类、只调它包内可见的派生入账。
 */
@Service
public class StoredValueCounterTopupLedgerEntries {

    private final FinanceService finance;
    private final FinanceRepository repository;
    private final BusinessDayResolver businessDayResolver;

    public StoredValueCounterTopupLedgerEntries(FinanceService finance, FinanceRepository repository, BusinessDayResolver businessDayResolver) {
        this.finance = finance;
        this.repository = repository;
        this.businessDayResolver = businessDayResolver;
    }

    /** 记一笔通用卡柜台充值预收，返回台账行编号（柜台充值登记 prepaid_item_id，撤销冲正回指）。 */
    public String recordGeneralCardTopup(String txnId, String projectId, long principalCent) {
        return finance.persistDerivedArApItem("internal_accounting", "platform_self", "stored_value_topup", txnId, principalCent, txnId,
                null, null, null, projectId).id();
    }

    /**
     * 第十八批裁决 105 A4（「本金与赠送金一并扣回，钱当面退还」）：撤销一笔通用卡柜台充值时冲回该笔预收——记一条 origin_item_id 指原预收行、金额为负的
     * 冲正行（V344 红冲溯源，与开卡充值入账对称：原行登记即结清，冲正行已收、未收按原行取反）；落账营业日已锁定 409 DAY_CLOSE_LOCKED，由调用方整笔回滚
     * （同 FinanceService.reverseMediaPerformancePayable）。
     */
    public void reverseGeneralCardTopup(String prepaidItemId, String requestId) {
        ArApItemRecord origin = repository.findArApItemByIdForUpdate(prepaidItemId)
                .orElseThrow(() -> ApiException.notFound("AR_AP_ITEM_NOT_FOUND", "该笔柜台充值的预收台账行不存在"));
        Instant now = Instant.now();
        LocalDate businessDate = businessDayResolver.merchantBusinessDate(origin.projectId(), origin.merchantId(), now);
        if (repository.lockedDailyCloseExistsForDate(businessDate, origin.merchantId(), origin.projectId())) {
            throw ApiException.conflict("DAY_CLOSE_LOCKED", "营业日 " + businessDate + " 已锁定，请走补录调整流程");
        }
        repository.appendArApItem(new ArApItemRecord("arap_svctrrev_" + requestId, "SVCTRREV-" + requestId, origin.direction(),
                origin.counterpartyId(), origin.sourceType(), origin.sourceId(), -origin.amountCent(), -origin.paidAmountCent(),
                -origin.unpaidAmountCent(), origin.currency(), businessDate, origin.accountingPeriod(), "reversed", now, now, origin.merchantId(),
                origin.projectId(), origin.id(), null));
    }
}
