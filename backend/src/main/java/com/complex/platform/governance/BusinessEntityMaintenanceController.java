package com.complex.platform.governance;

// 文件版本：V0.02

import static com.complex.platform.common.api.ApiRequests.requireIdempotencyKey;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.evidence.AuditedOperationExecutor;
import java.util.List;
import java.util.function.Supplier;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 第 775 条：公司（经营主体）改资料、改状态申请、撤回、名下在用的店。写口任一步失败落失败留痕再原样抛出（PGM:738「访问被拒绝也要留痕」）。 */
@RestController
@RequestMapping("/api/v1/platform/business-entities")
public class BusinessEntityMaintenanceController {

    private final BusinessEntityMaintenanceService service;
    private final AuthorizationService authorizationService;
    private final AuditedOperationExecutor operations;

    public BusinessEntityMaintenanceController(BusinessEntityMaintenanceService service, AuthorizationService authorizationService,
            AuditedOperationExecutor operations) {
        this.service = service;
        this.authorizationService = authorizationService;
        this.operations = operations;
    }

    @PutMapping("/{entity_id}")
    public ApiResponse<BusinessEntityRecord> updateBusinessEntity(@PathVariable("entity_id") String entityId,
            @RequestBody BusinessEntityMaintenanceService.ProfileRequest request) {
        return write("business_entity.update_failed", "business_entity", entityId, request.idempotencyKey(), () -> {
            requireIdempotencyKey(request.idempotencyKey());
            return service.updateProfile(entityId, request);
        });
    }

    @PostMapping("/{entity_id}/status-requests")
    public ApiResponse<BusinessEntityMaintenanceService.StatusRequestRow> requestBusinessEntityStatus(@PathVariable("entity_id") String entityId,
            @RequestBody BusinessEntityMaintenanceService.StatusRequest request) {
        return write("business_entity.status_change.request_failed", BusinessEntityMaintenanceService.OBJECT, "new", request.idempotencyKey(), () -> {
            requireIdempotencyKey(request.idempotencyKey());
            return service.requestStatus(entityId, request);
        });
    }

    /** 无请求体，不走幂等（同加经营项目申请撤回）。 */
    @PostMapping("/status-requests/{request_id}/withdraw")
    public ApiResponse<BusinessEntityMaintenanceService.StatusRequestRow> withdrawBusinessEntityStatusRequest(@PathVariable("request_id") String requestId) {
        return write("business_entity.status_change.withdraw_failed", BusinessEntityMaintenanceService.OBJECT, requestId, null,
                () -> service.withdraw(requestId));
    }

    @GetMapping("/status-requests")
    public ApiResponse<PageResponse<BusinessEntityMaintenanceService.StatusRequestRow>> listBusinessEntityStatusRequests(
            @RequestParam(name = "page", defaultValue = "1") int page, @RequestParam(name = "size", defaultValue = "500") int size) {
        authorizationService.requirePlatformScope();
        authorizationService.requirePermission(BusinessEntityMaintenanceService.VIEW);
        return ApiResponse.ok(service.list(page, size));
    }

    @GetMapping("/{entity_id}/shops-in-use")
    public ApiResponse<BusinessEntityMaintenanceService.ShopsInUse> getBusinessEntityShopsInUse(@PathVariable("entity_id") String entityId) {
        authorizationService.requirePlatformScope();
        authorizationService.requirePermission(BusinessEntityMaintenanceService.VIEW);
        return ApiResponse.ok(service.shopsInUse(entityId));
    }

    @GetMapping("/{entity_id}/projects")
    public ApiResponse<List<BusinessEntityMaintenanceService.LinkedProject>> listBusinessEntityProjects(@PathVariable("entity_id") String entityId) {
        authorizationService.requirePlatformScope();
        authorizationService.requirePermission(BusinessEntityMaintenanceService.VIEW);
        return ApiResponse.ok(service.linkedProjects(entityId));
    }

    private <T> ApiResponse<T> write(String failureEvent, String object, String id, String key, Supplier<T> action) {
        return ApiResponse.ok(operations.recordingFailure(failureEvent, BusinessEntityMaintenanceService.MANAGE, object, id, key, () -> {
            authorizationService.requirePlatformScope();
            authorizationService.requirePermission(BusinessEntityMaintenanceService.MANAGE);
            return action.get();
        }));
    }
}
