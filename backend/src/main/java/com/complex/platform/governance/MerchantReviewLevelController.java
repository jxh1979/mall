package com.complex.platform.governance;

// 文件版本：V0.01

import static com.complex.platform.common.api.ApiRequests.requireIdempotencyKey;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 第 1100 条 1100-R12（BSM:2019）：酒吧账单调整的复核层级；权限同商户资料读写口。 */
@RestController
@RequestMapping("/api/v1/platform/merchants/{merchant_id}/adjustment-review-level")
public class MerchantReviewLevelController {

    private final MerchantReviewLevelService service;
    private final AuthorizationService authorizationService;

    public MerchantReviewLevelController(MerchantReviewLevelService service, AuthorizationService authorizationService) {
        this.service = service;
        this.authorizationService = authorizationService;
    }

    @GetMapping
    public ApiResponse<MerchantReviewLevelService.ReviewLevel> getAdjustmentReviewLevel(@PathVariable("merchant_id") String merchantId) {
        authorizationService.requirePermission(MerchantReviewLevelService.VIEW);
        return ApiResponse.ok(service.view(merchantId));
    }

    @PutMapping
    public ApiResponse<MerchantReviewLevelService.ReviewLevel> configureAdjustmentReviewLevel(
            @PathVariable("merchant_id") String merchantId,
            @RequestBody MerchantReviewLevelService.ReviewLevelRequest request) {
        authorizationService.requirePermission(MerchantReviewLevelService.MANAGE);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.configure(merchantId, request));
    }
}
