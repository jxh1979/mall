package com.complex.platform.finance;

// 文件版本：V0.03

import com.complex.platform.common.BusinessDayResolver;
import java.time.Instant;
import java.time.YearMonth;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 第 636、839 条。内部价券按收款商户的核销营业月归账，出账日由 {@link MerchantFeePostings} 排，迟到导入从实际可见时刻起算异议期。 */
@Service
public class FinanceVoucherService {
    private final FinanceService finance;
    private final BusinessDayResolver businessDays;

    public FinanceVoucherService(FinanceService finance, BusinessDayResolver businessDays) {
        this.finance = finance;
        this.businessDays = businessDays;
    }

    @Transactional
    public String createPartnerVoucherPayable(String partnerId, long priceCent, String redemptionId, Instant redeemedAt) {
        String project = businessDays.projectOfMerchant(partnerId);
        YearMonth month = YearMonth.from(businessDays.merchantBusinessDate(project, partnerId, redeemedAt));
        return finance.persistDerivedArApItem("payable", partnerId, "partner_voucher", redemptionId, priceCent, redemptionId,
                null, month.toString(), null, project).id();
    }

    /** 外部合作方沿用对外付款流程。 */
    public String createExternalPartnerVoucherPayable(String partnerId, long priceCent, String redemptionId) {
        return finance.persistDerivedArApItem("payable", partnerId, "partner_voucher", redemptionId, priceCent, redemptionId,
                null, null, null, null).id();
    }
}
