package com.complex.platform.governance.review;

// 文件版本：V0.01

import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.common.api.PageResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 第十八批 GU 段 1182-R3：超时单步审批的催办与代批（ADM-GOV-011）。登录即可进，能看、能办哪些由待办的升级名单决定。 */
@RestController
@RequestMapping("/api/v1/platform/escalated-approvals")
public class SingleStepApprovalController {

    private final SingleStepApprovalService service;

    public SingleStepApprovalController(SingleStepApprovalService service) {
        this.service = service;
    }

    @GetMapping
    public ApiResponse<PageResponse<SingleStepApprovalService.EscalatedApproval>> list() {
        return ApiResponse.ok(service.list());
    }

    @PostMapping("/{todo_id}/decision")
    public ApiResponse<SingleStepApprovalService.Decided> decide(@PathVariable("todo_id") String todoId,
            @RequestBody SingleStepApprovalService.DecisionRequest request) {
        return ApiResponse.ok(service.decide(todoId, request));
    }
}
