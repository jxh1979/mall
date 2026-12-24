package com.complex.platform.access.staff;

// 文件版本：V0.01

import com.complex.platform.access.staff.PlatformAdminService.Change;
import com.complex.platform.access.staff.PlatformAdminService.ChangeRequest;
import com.complex.platform.access.staff.PlatformAdminService.LimitRequest;
import com.complex.platform.access.staff.PlatformAdminService.View;
import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.evidence.AuditedOperationExecutor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 第 1103 条：平台管理员人数上限、设为与停用。只有最高权限本人能用，由 {@link PlatformAdminService} 核验，不设权限码。 */
@RestController
@RequestMapping("/api/v1/access/platform-admins")
public class PlatformAdminController {

    private final PlatformAdminService service;
    private final AuditedOperationExecutor operations;

    public PlatformAdminController(PlatformAdminService service, AuditedOperationExecutor operations) {
        this.service = service;
        this.operations = operations;
    }

    @GetMapping
    public ApiResponse<View> view() {
        return ApiResponse.ok(service.view());
    }

    @PutMapping("/limit")
    public ApiResponse<View> saveLimit(@RequestBody LimitRequest request) {
        return ApiResponse.ok(operations.recordingFailure("access.platform_admin.limit_update_failed", PlatformAdminService.PERMISSION, "staff_policy",
                "platform_admin_limit", request.idempotencyKey(), () -> service.saveLimit(request)));
    }

    @PostMapping("/{user_id}")
    public ApiResponse<Change> appoint(@PathVariable("user_id") String userId, @RequestBody ChangeRequest request) {
        return ApiResponse.ok(operations.recordingFailure("access.platform_admin.appoint_failed", PlatformAdminService.PERMISSION, "access_user",
                userId, request.idempotencyKey(), () -> service.appoint(userId, request)));
    }

    @PostMapping("/{user_id}/disable")
    public ApiResponse<Change> disable(@PathVariable("user_id") String userId, @RequestBody ChangeRequest request) {
        return ApiResponse.ok(operations.recordingFailure("access.platform_admin.disable_failed", PlatformAdminService.PERMISSION, "access_user",
                userId, request.idempotencyKey(), () -> service.disable(userId, request)));
    }
}
