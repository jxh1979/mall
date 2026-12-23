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

/** 第十八批 EI 段第 741 条 741-R4：转坏账冻结的订台定金，财务查看与处置。 */
@RestController
@RequestMapping("/api/v1/bar/frozen-deposits")
public class BarFrozenDepositController {

    private final BarFrozenDepositService service;
    private final AuthorizationService authorizationService;

    public BarFrozenDepositController(BarFrozenDepositService service, AuthorizationService authorizationService) {
        this.service = service;
        this.authorizationService = authorizationService;
    }

    @GetMapping
    public ApiResponse<PageResponse<BarFrozenDepositService.FrozenDeposit>> listFrozenDeposits() {
        authorizationService.requirePermission(BarFrozenDepositService.MANAGE);
        return ApiResponse.ok(service.list());
    }

    @PostMapping("/{reservation_id}/decision")
    public ApiResponse<BarFrozenDepositService.Decided> decideFrozenDeposit(@PathVariable("reservation_id") String reservationId,
            @RequestBody BarFrozenDepositService.DecisionRequest request) {
        authorizationService.requirePermission(BarFrozenDepositService.MANAGE);
        return ApiResponse.ok(service.decide(reservationId, request));
    }
}
