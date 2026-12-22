package com.complex.platform.merchantexpense;

// 文件版本：V0.01

import com.complex.platform.access.staff.StaffDispatchDirectory.StaffDispatchOption;
import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.merchantexpense.MerchantExpenseDispatchService.DispatchCostRow;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 第十八批 EY 段第 785 条 785-R2：派驻人员非报酬费用逐人统计（view）与录入时的派驻人员选项（manage）；权限与范围在服务层判。 */
@RestController
@RequestMapping("/api/v1/finance/merchant-expenses")
public class MerchantExpenseDispatchController {

    private final MerchantExpenseDispatchService service;

    public MerchantExpenseDispatchController(MerchantExpenseDispatchService service) {
        this.service = service;
    }

    @GetMapping("/dispatch-costs")
    public ApiResponse<List<DispatchCostRow>> costs(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "merchant_id", required = false) String merchantId) {
        return ApiResponse.ok(service.costs(period, merchantId));
    }

    @GetMapping("/dispatch-options")
    public ApiResponse<List<StaffDispatchOption>> options(@RequestParam("merchant_id") String merchantId) {
        return ApiResponse.ok(service.options(merchantId));
    }
}
