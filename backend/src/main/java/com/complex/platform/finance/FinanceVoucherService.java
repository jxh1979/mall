package com.complex.platform.finance;

// 文件版本：V0.02

import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.settlement.InternalPayDayService;
import java.time.Instant;
import java.time.YearMonth;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 第 636 条。内部价券按收款商户的核销营业月归账，迟到导入从实际可见时刻起算异议期。 */
@Service
public class FinanceVoucherService {
    private final FinanceService finance;
    private final BusinessDayResolver businessDays;
    private final InternalPayDayService payDays;

    public FinanceVoucherService(FinanceService finance, BusinessDayResolver businessDays, InternalPayDayService payDays) {
        this.finance = finance;
        this.businessDays = businessDays;
        this.payDays = payDays;
    }

    @Transactional
    public String createPartnerVoucherPayable(String partnerId, long priceCent, String redemptionId, Instant redeemedAt) {
        String project = businessDays.projectOfMerchant(partnerId);
        YearMonth month = YearMonth.from(businessDays.merchantBusinessDate(project, partnerId, redeemedAt));
        var schedule = payDays.schedule("partner_voucher", project, month.atDay(1), Instant.now());
        ArApItemRecord item = finance.persistDerivedArApItem("payable", partnerId, "partner_voucher", redemptionId,
                priceCent, redemptionId, null, month.toString(), schedule.dueDate(), project);
        payDays.record(item, schedule, project);
        return item.id();
    }

    /** 外部合作方沿用对外付款流程。 */
    public String createExternalPartnerVoucherPayable(String partnerId, long priceCent, String redemptionId) {
        return finance.persistDerivedArApItem("payable", partnerId, "partner_voucher", redemptionId, priceCent, redemptionId,
                null, null, null, null).id();
    }
}
