package com.complex.platform.governance;

// 文件版本：V0.01

import static com.complex.platform.common.api.ApiRequests.requireIdempotencyKey;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiResponse;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/platform/merchants")
public class MerchantOwnerController {
    private final MerchantOwnerService service;
    private final AuthorizationService auth;

    public MerchantOwnerController(MerchantOwnerService service, AuthorizationService auth) {
        this.service = service;
        this.auth = auth;
    }

    @PutMapping("/{merchant_id}/owner")
    public ApiResponse<MerchantOwnerService.MerchantOwnerResult> setMerchantOwner(@PathVariable("merchant_id") String merchantId,
            @RequestBody MerchantOwnerService.OwnerRequest request) {
        auth.requirePlatformScope();
        auth.requirePermission("merchant.profile.manage");
        auth.requirePermission("access.role.assign");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.setMerchantOwner(merchantId, request));
    }
}
