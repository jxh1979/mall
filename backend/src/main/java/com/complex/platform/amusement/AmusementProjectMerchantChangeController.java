package com.complex.platform.amusement;

// 文件版本：V0.02

import static com.complex.platform.common.api.ApiRequests.requireIdempotencyKey;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.common.api.PageResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 第十八批 DA 段第 435 条（第十八批裁决 99②）：游乐项目建后改正所属游乐商户（规则在 {@link AmusementProjectMerchantChangeService}）。 */
@RestController
@RequestMapping("/api/v1/amusement/projects/{id}/merchant-change-requests")
public class AmusementProjectMerchantChangeController {

    private final AmusementProjectMerchantChangeService service;
    private final AuthorizationService authorizationService;

    public AmusementProjectMerchantChangeController(AmusementProjectMerchantChangeService service, AuthorizationService authorizationService) {
        this.service = service;
        this.authorizationService = authorizationService;
    }

    @GetMapping
    public ApiResponse<PageResponse<AmusementProjectMerchantChangeService.MerchantChangeRow>> list(@PathVariable String id) {
        authorizationService.requirePlatformScope();
        authorizationService.requirePermission(AmusementProjectMerchantChangeService.VIEW);
        return ApiResponse.ok(service.list(id));
    }

    @PostMapping
    public ApiResponse<AmusementProjectMerchantChangeService.MerchantChangeRow> request(@PathVariable String id,
            @RequestBody(required = false) AmusementProjectMerchantChangeService.Request request) {
        authorizationService.requirePlatformScope();
        authorizationService.requirePermission(AmusementProjectMerchantChangeService.MANAGE);
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.request(id, request));
    }

    /** 第十八批 DJ 段第 597 条 597-R1：申请人本人或最高权限撤回待审批的申请；无请求体，不走幂等（同 18CY 批量存档撤回）。 */
    @PostMapping("/{request_id}/withdraw")
    public ApiResponse<AmusementProjectMerchantChangeService.MerchantChangeRow> withdrawAmusementProjectMerchantChange(@PathVariable String id,
            @PathVariable("request_id") String requestId) {
        authorizationService.requirePlatformScope();
        authorizationService.requirePermission(AmusementProjectMerchantChangeService.MANAGE);
        return ApiResponse.ok(service.withdraw(id, requestId));
    }
}
