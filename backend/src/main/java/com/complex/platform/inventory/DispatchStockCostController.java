package com.complex.platform.inventory;

// 文件版本：V0.01

import com.complex.platform.access.staff.StaffDispatchDirectory.StaffDispatchOption;
import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.inventory.DispatchStockCostService.AssignRequest;
import com.complex.platform.inventory.DispatchStockCostService.DispatchIssueAssignment;
import com.complex.platform.inventory.DispatchStockCostService.DispatchIssueRow;
import com.complex.platform.inventory.DispatchStockCostService.VoidRequest;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 第十八批 EY 段第 785 条 785-R3：店内库存领出的服装、物料登记给派驻人员；权限（inventory.stock.move）与范围在服务层判。 */
@RestController
@RequestMapping("/api/v1/inventory/dispatch-issues")
public class DispatchStockCostController {

    private final DispatchStockCostService service;

    public DispatchStockCostController(DispatchStockCostService service) {
        this.service = service;
    }

    @GetMapping
    public ApiResponse<PageResponse<DispatchIssueRow>> list(
            @RequestParam(value = "period", required = false) String period,
            @RequestParam(value = "page", defaultValue = "1") int page,
            @RequestParam(value = "page_size", defaultValue = "50") int pageSize) {
        return ApiResponse.ok(service.list(period, page, pageSize));
    }

    @GetMapping("/staff-options")
    public ApiResponse<List<StaffDispatchOption>> staffOptions(@RequestParam("merchant_id") String merchantId) {
        return ApiResponse.ok(service.staffOptions(merchantId));
    }

    @PostMapping
    public ApiResponse<DispatchIssueAssignment> assign(@RequestBody AssignRequest request) {
        return ApiResponse.ok(service.assign(request));
    }

    @PostMapping("/{id}/void")
    public ApiResponse<DispatchIssueAssignment> voidAssignment(@PathVariable("id") String id, @RequestBody VoidRequest request) {
        return ApiResponse.ok(service.voidAssignment(id, request));
    }
}
