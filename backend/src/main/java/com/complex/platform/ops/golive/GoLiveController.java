package com.complex.platform.ops.golive;

// 文件版本：V0.01

import static com.complex.platform.common.api.ApiRequests.requireIdempotencyKey;

import com.complex.platform.common.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 第 1058 条 1058-R1（BSM「上线前必须指定的工作」；规矩 110）：上线流程的名单与状态、逐项填写、确认上线。权限与综合体范围由服务核。 */
@RestController
@RequestMapping("/api/v1/ops/go-live")
public class GoLiveController {

    private final GoLiveService service;

    public GoLiveController(GoLiveService service) {
        this.service = service;
    }

    @GetMapping
    public ApiResponse<GoLiveService.Overview> overview(@RequestParam(name = "project_id", required = false) String projectId) {
        return ApiResponse.ok(service.overview(projectId));
    }

    @PutMapping("/items/{item_key}")
    public ApiResponse<GoLiveService.GoLiveEntry> change(@PathVariable("item_key") String itemKey, @RequestBody GoLiveService.EntryRequest request) {
        requireIdempotencyKey(request.idempotencyKey());
        return ApiResponse.ok(service.change(itemKey, request));
    }

    @PostMapping("/confirm")
    public ApiResponse<GoLiveService.Confirmation> confirm(@RequestBody GoLiveService.ConfirmRequest request) {
        requireIdempotencyKey(request.idempotencyKey());
        return ApiResponse.ok(service.confirm(request));
    }
}
