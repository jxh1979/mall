package com.complex.platform.ticketing;

// 文件版本：V0.01

import com.complex.platform.common.api.ApiRequests;
import com.complex.platform.common.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** 第 1101 条：门票下单支付时限，全平台一份（见 {@link TicketPaymentLimitService}）。 */
@RestController
public class TicketPaymentLimitController {

    private final TicketPaymentLimitService service;

    public TicketPaymentLimitController(TicketPaymentLimitService service) {
        this.service = service;
    }

    @GetMapping("/api/v1/ticketing/payment-limit")
    public ApiResponse<TicketPaymentLimitService.PaymentLimit> get() {
        return ApiResponse.ok(service.get());
    }

    @PutMapping("/api/v1/ticketing/payment-limit")
    public ApiResponse<TicketPaymentLimitService.PaymentLimit> save(@RequestBody TicketPaymentLimitService.LimitRequest request) {
        ApiRequests.requireIdempotencyKey(request.idempotencyKey());
        return ApiResponse.ok(service.save(request));
    }
}
