package com.complex.platform.finance;

// 文件版本：V0.05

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
        return createPartnerVoucherPayable(partnerId, null, priceCent, redemptionId, redeemedAt);
    }

    /** 第 1211 条：projectId＝这张券用在哪个综合体的店，空取商户主项目。 */
    @Transactional
    public String createPartnerVoucherPayable(String partnerId, String projectId, long priceCent, String redemptionId, Instant redeemedAt) {
        String project = projectId != null ? projectId : businessDays.projectOfMerchant(partnerId);
        YearMonth month = YearMonth.from(businessDays.merchantBusinessDate(project, partnerId, redeemedAt));
        return finance.persistDerivedArApItem("payable", partnerId, "partner_voucher", redemptionId, priceCent, redemptionId,
                null, month.toString(), null, project).id();
    }

    /** 第 886 条：收款方是公司的内部价券（积分兑换的停车抵免券），没有商户可取综合体与营业日，按券所属综合体。 */
    @Transactional
    public String createCompanyVoucherPayable(String companyId, String projectId, long priceCent, String voucherId, Instant fulfilledAt) {
        YearMonth month = YearMonth.from(businessDays.businessDate(projectId, null, fulfilledAt));
        return finance.persistDerivedArApItem("payable", companyId, "partner_voucher", voucherId, priceCent, voucherId,
                null, month.toString(), null, projectId).id();
    }

    /** 外部合作方沿用对外付款流程。 */
    public String createExternalPartnerVoucherPayable(String partnerId, long priceCent, String redemptionId) {
        return finance.persistDerivedArApItem("payable", partnerId, "partner_voucher", redemptionId, priceCent, redemptionId,
                null, null, null, null).id();
    }
}
