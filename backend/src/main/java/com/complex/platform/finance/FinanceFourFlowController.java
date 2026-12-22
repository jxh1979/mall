package com.complex.platform.finance;

// 文件版本：V0.01

import com.complex.platform.common.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 第十八批 ET 段第 753 条（BSM:1804）：封账四流核对。配置三个接口见 {@link FinanceFourFlowConfigService}，逐类核对两个接口见 {@link FinanceFourFlowCheckService}。 */
@RestController
@RequestMapping("/api/v1/finance")
public class FinanceFourFlowController {

    private final FinanceFourFlowConfigService configs;
    private final FinanceFourFlowCheckService checks;

    public FinanceFourFlowController(FinanceFourFlowConfigService configs, FinanceFourFlowCheckService checks) {
        this.configs = configs;
        this.checks = checks;
    }

    /** 今天生效的配置、全部版本与业务类型目录（finance.four_flow_config.manage，平台口径，商户账号拒）。 */
    @GetMapping("/four-flow-configs")
    public ApiResponse<FinanceFourFlowConfigService.Configs> listFourFlowConfigs() {
        return ApiResponse.ok(configs.view());
    }

    /** 整份提交新版本（同上权限，另须全部项目范围）。 */
    @PostMapping("/four-flow-configs")
    public ApiResponse<FinanceFourFlowConfigService.Version> submitFourFlowConfig(@RequestBody FinanceFourFlowConfigService.SubmitRequest request) {
        return ApiResponse.ok(configs.submit(request));
    }

    /** 撤回待审版本（提交人本人或最高权限）。 */
    @PostMapping("/four-flow-configs/{id}/withdraw")
    public ApiResponse<FinanceFourFlowConfigService.Version> withdrawFourFlowConfig(@PathVariable("id") String id,
            @RequestBody(required = false) FinanceFourFlowConfigService.WithdrawRequest request) {
        return ApiResponse.ok(configs.withdraw(id, request));
    }

    /** 某综合体某月的核对单：本期发生的各类业务、四项与已存结果（finance.period_close.execute，按综合体过范围闸）。 */
    @GetMapping("/period-closes/four-flow-checks")
    public ApiResponse<FinanceFourFlowCheckService.Sheet> getFourFlowChecks(@RequestParam("project_id") String projectId,
            @RequestParam("period_month") String periodMonth) {
        return ApiResponse.ok(checks.sheet(projectId, periodMonth));
    }

    /** 保存一类业务的 1 到 4 项核对结果，返回最新核对单（权限与范围同上）。 */
    @PostMapping("/period-closes/four-flow-checks")
    public ApiResponse<FinanceFourFlowCheckService.Sheet> saveFourFlowChecks(@RequestBody FinanceFourFlowCheckService.SaveRequest request) {
        return ApiResponse.ok(checks.save(request));
    }
}
