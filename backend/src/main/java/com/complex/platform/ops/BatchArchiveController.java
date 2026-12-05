package com.complex.platform.ops;

// 文件版本：V0.01

import com.complex.platform.common.api.ApiResponse;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 第十八批 CY 段第 454 条（BSM:569「一次性存档超过后台配置条数的，或整店、整类存档的，须经审批后执行（业务参数，按综合体可配，须同时配置上下限）」）：
 * 一次性存档条数上限（读 governance.project.view、设置 governance.project.manage，按综合体可触及范围）与批量存档申请（提交、执行按该分类存档权限码，
 * 撤回只认申请人本人，本人申请列表登录即可、只回本人的）。
 */
@RestController
@RequestMapping("/api/v1/ops")
public class BatchArchiveController {

    private final BatchArchiveLimitService limits;
    private final BatchArchiveService batches;

    public BatchArchiveController(BatchArchiveLimitService limits, BatchArchiveService batches) {
        this.limits = limits;
        this.batches = batches;
    }

    @GetMapping("/batch-archive-limits/{project_id}")
    public ApiResponse<BatchArchiveLimitService.BatchArchiveLimitRecord> getBatchArchiveLimit(@PathVariable("project_id") String projectId) {
        return ApiResponse.ok(limits.get(projectId));
    }

    @PutMapping("/batch-archive-limits/{project_id}")
    public ApiResponse<BatchArchiveLimitService.BatchArchiveLimitRecord> configureBatchArchiveLimit(@PathVariable("project_id") String projectId,
            @RequestBody(required = false) BatchArchiveLimitService.BatchArchiveLimitRequest request) {
        return ApiResponse.ok(limits.configure(projectId, request));
    }

    @PostMapping("/batch-archives")
    public ApiResponse<BatchArchiveService.BatchArchiveRecord> submitBatchArchive(
            @RequestBody(required = false) BatchArchiveService.BatchArchiveRequest request) {
        return ApiResponse.ok(batches.submit(request));
    }

    @PostMapping("/batch-archives/{id}/execute")
    public ApiResponse<BatchArchiveService.BatchArchiveRecord> executeBatchArchive(@PathVariable("id") String id) {
        return ApiResponse.ok(batches.execute(id));
    }

    @PostMapping("/batch-archives/{id}/withdraw")
    public ApiResponse<BatchArchiveService.BatchArchiveRecord> withdrawBatchArchive(@PathVariable("id") String id) {
        return ApiResponse.ok(batches.withdraw(id));
    }

    @GetMapping("/batch-archives")
    public ApiResponse<List<BatchArchiveService.BatchArchiveRecord>> listMyBatchArchives() {
        return ApiResponse.ok(batches.listMine());
    }
}
