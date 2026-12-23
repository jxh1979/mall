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

/** 第十八批 EI 段第 740 条 740-R4（BSM:1063）：酒吧（商户）到店顺延时长；权限同商户资料读写口。 */
@RestController
@RequestMapping("/api/v1/platform/merchants/{merchant_id}/arrived-hold-extension")
public class MerchantArrivedHoldExtensionController {

    private final MerchantArrivedHoldExtensionService service;
    private final AuthorizationService authorizationService;

    public MerchantArrivedHoldExtensionController(MerchantArrivedHoldExtensionService service, AuthorizationService authorizationService) {
        this.service = service;
        this.authorizationService = authorizationService;
    }

    @GetMapping
    public ApiResponse<MerchantArrivedHoldExtensionService.Extension> getArrivedHoldExtension(@PathVariable("merchant_id") String merchantId) {
        authorizationService.requirePermission(MerchantArrivedHoldExtensionService.VIEW);
        return ApiResponse.ok(service.view(merchantId));
    }

    @PutMapping
    public ApiResponse<MerchantArrivedHoldExtensionService.Extension> configureArrivedHoldExtension(
            @PathVariable("merchant_id") String merchantId,
            @RequestBody MerchantArrivedHoldExtensionService.ExtensionRequest request) {
        authorizationService.requirePermission(MerchantArrivedHoldExtensionService.MANAGE);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.configure(merchantId, request));
    }
}
