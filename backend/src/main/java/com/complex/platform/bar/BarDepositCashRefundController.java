package com.complex.platform.bar;

// 文件版本：V0.01

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.common.api.PageResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 第十八批 ED 段第 641 条：现金定金由当班收银登记、另一人确认后当场退。 */
@RestController
@RequestMapping("/api/v1/bar")
public class BarDepositCashRefundController {

    private final BarDepositCashRefundService service;
    private final AuthorizationService authorizationService;

    public BarDepositCashRefundController(BarDepositCashRefundService service, AuthorizationService authorizationService) {
        this.service = service;
        this.authorizationService = authorizationService;
    }

    @GetMapping("/deposit-cash-refunds")
    public ApiResponse<PageResponse<BarDepositCashRefundService.CashRefund>> listDepositCashRefunds() {
        authorizationService.requirePermission("bar.shift.manage");
        return ApiResponse.ok(service.list());
    }

    @PostMapping("/reservations/{reservation_id}/deposit-cash-refund")
    public ApiResponse<BarDepositCashRefundService.CashRefund> registerDepositCashRefund(
            @PathVariable("reservation_id") String reservationId, @RequestBody(required = false) BarShiftActionRequest request) {
        authorizationService.requirePermission("bar.shift.manage");
        return ApiResponse.ok(service.register(reservationId, request));
    }

    @PostMapping("/reservations/{reservation_id}/deposit-cash-refund/confirm")
    public ApiResponse<BarDepositCashRefundService.CashRefund> confirmDepositCashRefund(
            @PathVariable("reservation_id") String reservationId, @RequestBody(required = false) BarShiftActionRequest request) {
        authorizationService.requirePermission("bar.shift.manage");
        return ApiResponse.ok(service.confirm(reservationId, request));
    }
}
