package com.complex.platform.parking;

// 文件版本：V0.02

import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.customer.CustomerService;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** HP-P01 客人端停车缴费，停车抵免券查看、购买与退款（官方 App/小程序；出口二维码打开同一页面）。 */
@RestController
@RequestMapping("/api/v1/customer/parking")
public class ParkingCustomerController {

    private final ParkingCustomerService service;
    private final ParkingVoucherOrderService orders;
    private final CustomerService customers;

    public ParkingCustomerController(ParkingCustomerService service, ParkingVoucherOrderService orders, CustomerService customers) {
        this.service = service;
        this.orders = orders;
        this.customers = customers;
    }

    @GetMapping("/sessions")
    public ApiResponse<Map<String, Object>> lookup(
            @RequestHeader(name = "X-Customer-Token", required = false) String customerToken,
            @RequestHeader(name = "Authorization", required = false) String authorization,
            @RequestParam(value = "project_id", required = false) String projectId,
            @RequestParam(value = "plate_no", required = false) String plateNo,
            @RequestParam(value = "temp_code", required = false) String tempCode,
            @RequestParam(value = "voucher_count", required = false) Integer voucherCount) {
        return ApiResponse.ok(service.lookup(customers.resolveCustomerId(token(customerToken, authorization)), projectId, plateNo, tempCode, voucherCount));
    }

    /** 本项目停车抵免券（BSM:1448「客人在官方 App/小程序缴费并查看停车抵免券」）：规则、可用张数、自己买的。 */
    @GetMapping("/vouchers")
    public ApiResponse<Map<String, Object>> vouchers(
            @RequestHeader(name = "X-Customer-Token", required = false) String customerToken,
            @RequestHeader(name = "Authorization", required = false) String authorization,
            @RequestParam(value = "project_id", required = false) String projectId) {
        return ApiResponse.ok(service.vouchers(customers.resolveCustomerId(token(customerToken, authorization)), projectId));
    }

    @PostMapping("/payments")
    public ApiResponse<Map<String, Object>> pay(
            @RequestHeader(name = "X-Customer-Token", required = false) String customerToken,
            @RequestHeader(name = "Authorization", required = false) String authorization,
            @RequestBody(required = false) ParkingRequests.CustomerPayment request) {
        return ApiResponse.ok(service.pay(customers.resolveCustomerId(token(customerToken, authorization)), request));
    }

    @PostMapping("/payments/{payment_id}/confirm")
    public ApiResponse<Map<String, Object>> confirm(
            @RequestHeader(name = "X-Customer-Token", required = false) String customerToken,
            @RequestHeader(name = "Authorization", required = false) String authorization,
            @PathVariable("payment_id") String paymentId) {
        return ApiResponse.ok(service.confirm(customers.resolveCustomerId(token(customerToken, authorization)), paymentId));
    }

    /** 花钱买一张停车抵免券（BSM:1437「花钱购买」）。 */
    @PostMapping("/voucher-orders")
    public ApiResponse<Map<String, Object>> orderVoucher(
            @RequestHeader(name = "X-Customer-Token", required = false) String customerToken,
            @RequestHeader(name = "Authorization", required = false) String authorization,
            @RequestBody(required = false) ParkingRequests.VoucherOrder request) {
        return ApiResponse.ok(orders.order(customers.resolveCustomerId(token(customerToken, authorization)), request));
    }

    @PostMapping("/voucher-orders/{order_id}/confirm")
    public ApiResponse<Map<String, Object>> confirmVoucherOrder(
            @RequestHeader(name = "X-Customer-Token", required = false) String customerToken,
            @RequestHeader(name = "Authorization", required = false) String authorization,
            @PathVariable("order_id") String orderId) {
        return ApiResponse.ok(orders.confirm(customers.resolveCustomerId(token(customerToken, authorization)), orderId));
    }

    /** 没用过的购买券：券当场作废，钱原路退回（规矩 100）。 */
    @PostMapping("/voucher-orders/{order_id}/refund")
    public ApiResponse<Map<String, Object>> refundVoucherOrder(
            @RequestHeader(name = "X-Customer-Token", required = false) String customerToken,
            @RequestHeader(name = "Authorization", required = false) String authorization,
            @PathVariable("order_id") String orderId,
            @RequestBody(required = false) ParkingRequests.VoucherRefund request) {
        return ApiResponse.ok(orders.refund(customers.resolveCustomerId(token(customerToken, authorization)), orderId, request));
    }

    private static String token(String customerToken, String authorization) {
        if (customerToken != null && !customerToken.isBlank()) {
            return customerToken.trim();
        }
        if (authorization != null && authorization.startsWith("Bearer ")) {
            return authorization.substring("Bearer ".length()).trim();
        }
        return customerToken;
    }
}
