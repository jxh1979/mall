package com.complex.platform.aiprefill;

// 文件版本：V0.01

import com.complex.platform.access.DoesNotConsumeSingleUseGrant;
import com.complex.platform.common.api.ApiResponse;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 第 888 条 888-R2（BSM:1634「由本地 AI 先做一遍预处理、给出建议值和理由……由人工逐条确认或修改，全部确认后才能提交」）：AI 预填。登录即可调用，
 * 权限与范围由各场景核。没有一次确认多条的接口（规矩 98「全部逐条确认」）。这里只存建议与确认进度、不写业务数据，所以都不扣单次授权，
 * 真正扣的是页面随后调的原录入接口（PGM:662）。
 */
@RestController
@RequestMapping("/api/v1/ai-prefill/batches")
public class AiPrefillController {

    private final AiPrefillService service;

    public AiPrefillController(AiPrefillService service) {
        this.service = service;
    }

    public record CreateRequest(String scene, String target, Map<String, Object> input, List<String> itemKeys, List<Map<String, Object>> newItems) {
    }

    public record SuggestRequest(Boolean retryMissing) {
    }

    /** decision：accept 采用、skip 不要、空＝改回未确认；values 按字段键给最终值。 */
    public record DecideRequest(String decision, Map<String, Object> values) {
    }

    public record SubmittedRequest(List<String> rowKeys, String resultId) {
    }

    @GetMapping("/current")
    public ApiResponse<AiPrefillService.Current> getCurrentAiPrefillBatch(@RequestParam("scene") String scene, @RequestParam("target") String target) {
        return ApiResponse.ok(service.current(scene, target));
    }

    @DoesNotConsumeSingleUseGrant
    @PostMapping
    public ApiResponse<AiPrefillService.BatchView> createAiPrefillBatch(@RequestBody CreateRequest request) {
        return ApiResponse.ok(service.create(request.scene(), request.target(),
                new PrefillScene.Start(request.itemKeys(), request.newItems(), request.input())));
    }

    @GetMapping("/{id}")
    public ApiResponse<AiPrefillService.BatchView> getAiPrefillBatch(@PathVariable("id") String id) {
        return ApiResponse.ok(service.get(id));
    }

    @DoesNotConsumeSingleUseGrant
    @PostMapping("/{id}/suggest")
    public ApiResponse<AiPrefillService.BatchView> suggestAiPrefillBatch(@PathVariable("id") String id,
            @RequestBody(required = false) SuggestRequest request) {
        return ApiResponse.ok(service.suggest(id, request != null && Boolean.TRUE.equals(request.retryMissing())));
    }

    @DoesNotConsumeSingleUseGrant
    @PutMapping("/{id}/rows/{row_key}")
    public ApiResponse<PrefillRow> decideAiPrefillRow(@PathVariable("id") String id, @PathVariable("row_key") String rowKey,
            @RequestBody DecideRequest request) {
        return ApiResponse.ok(service.decide(id, rowKey, request.decision(), request.values()));
    }

    @DoesNotConsumeSingleUseGrant
    @PostMapping("/{id}/submit")
    public ApiResponse<AiPrefillService.BatchView> submitAiPrefillBatch(@PathVariable("id") String id) {
        return ApiResponse.ok(service.submit(id));
    }

    @DoesNotConsumeSingleUseGrant
    @PostMapping("/{id}/submitted")
    public ApiResponse<AiPrefillService.BatchView> reportAiPrefillSubmitted(@PathVariable("id") String id, @RequestBody SubmittedRequest request) {
        return ApiResponse.ok(service.submitted(id, request.rowKeys(), request.resultId()));
    }

    @DoesNotConsumeSingleUseGrant
    @PostMapping("/{id}/abandon")
    public ApiResponse<AiPrefillService.BatchView> abandonAiPrefillBatch(@PathVariable("id") String id) {
        return ApiResponse.ok(service.abandon(id));
    }
}
