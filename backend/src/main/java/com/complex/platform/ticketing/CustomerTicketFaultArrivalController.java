package com.complex.platform.ticketing;

// 文件版本：V0.01

import com.complex.platform.common.api.ApiRequests;
import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.customer.CustomerService;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

/** 第 1214 条（ENUM:148）：全园故障当天没入园的客人到场自己登记，原票延期（见 {@link TicketFaultArrivalService}）。 */
@RestController
public class CustomerTicketFaultArrivalController {

    /** 手机定位（WGS-84 十进制度），只用来判断在不在综合体范围内，不保存。 */
    public record Request(String idempotencyKey, Double latitude, Double longitude) {
    }

    private final TicketFaultArrivalService service;
    private final CustomerService customerService;

    public CustomerTicketFaultArrivalController(TicketFaultArrivalService service, CustomerService customerService) {
        this.service = service;
        this.customerService = customerService;
    }

    @PostMapping("/api/v1/customer/my-tickets/{parent_ticket_id}/fault-arrival")
    public ApiResponse<TicketFaultArrivalService.Registration> register(
            @RequestHeader(name = "X-Customer-Token", required = false) String customerToken,
            @RequestHeader(name = "Authorization", required = false) String authorization,
            @PathVariable("parent_ticket_id") String parentTicketId, @RequestBody Request request) {
        String token = customerToken != null && !customerToken.isBlank() ? customerToken.trim()
                : authorization != null && authorization.startsWith("Bearer ") ? authorization.substring(7).trim() : null;
        String customerId = customerService.resolveCustomerId(token);
        ApiRequests.requireIdempotencyKey(request.idempotencyKey());
        return ApiResponse.ok(service.register(customerId, parentTicketId, request.idempotencyKey(), request.latitude(), request.longitude()));
    }
}
