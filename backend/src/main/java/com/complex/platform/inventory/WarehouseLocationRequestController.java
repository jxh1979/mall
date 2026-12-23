package com.complex.platform.inventory;

// 文件版本：V0.02

import com.complex.platform.common.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/inventory/warehouse-locations")
public class WarehouseLocationRequestController {
    private final WarehouseLocationApprovalService approval;

    public WarehouseLocationRequestController(WarehouseLocationApprovalService approval) {
        this.approval = approval;
    }

    @GetMapping("/receipt-options")
    public ApiResponse<WarehouseLocationApprovalService.Options> options(
            @RequestParam(value = "source_type", required = false) String type,
            @RequestParam(value = "source_id", required = false) String id,
            @RequestParam(value = "from_location_id", required = false) String from) {
        return ApiResponse.ok(approval.options(type, id, from));
    }

    @PostMapping("/requests")
    public ApiResponse<WarehouseLocationApprovalService.WarehouseLocationRequestResult> request(
            @RequestBody(required = false) WarehouseLocationApprovalService.Request request) {
        return ApiResponse.ok(approval.request(request));
    }

    @PostMapping("/requests/{review_id}/withdraw")
    public ApiResponse<WarehouseLocationApprovalService.WarehouseLocationRequestResult> withdraw(@PathVariable("review_id") String reviewId) {
        return ApiResponse.ok(approval.withdraw(reviewId));
    }
}
