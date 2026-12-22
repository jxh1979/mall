package com.complex.platform.access;

// 文件版本：V0.01

import com.complex.platform.access.dto.AccountPasswordChangeRequest;
import com.complex.platform.access.dto.AccountPasswordResetRequest;
import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.evidence.AuditedOperationExecutor;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 第十八批 FJ 段第 852 条：本人改密（只需已登录）与管理员重置密码（access.user.manage）。 */
@RestController
@RequestMapping("/api/v1/access")
public class AccountPasswordController {

    private final AccountPasswordService service;
    private final AuthorizationService authorizationService;
    private final AuditedOperationExecutor operations;

    public AccountPasswordController(AccountPasswordService service, AuthorizationService authorizationService,
            AuditedOperationExecutor operations) {
        this.service = service;
        this.authorizationService = authorizationService;
        this.operations = operations;
    }

    @PostMapping("/me/password")
    public ApiResponse<Void> changeOwnPassword(@RequestBody AccountPasswordChangeRequest request) {
        return ApiResponse.ok(operations.recordingFailure("access.user.password_change_failed", "auth.password.change", "access_user",
                authorizationService.currentActor().id(), request.idempotencyKey(), () -> {
                    service.changeOwn(request);
                    return null;
                }));
    }

    @PostMapping("/users/{user_id}/password-reset")
    public ApiResponse<Void> resetPassword(@PathVariable("user_id") String userId, @RequestBody AccountPasswordResetRequest request) {
        return ApiResponse.ok(operations.recordingFailure("access.user.password_reset_failed", "access.user.manage", "access_user",
                userId, request.idempotencyKey(), () -> {
                    authorizationService.requirePermission("access.user.manage");
                    service.reset(userId, request);
                    return null;
                }));
    }
}
