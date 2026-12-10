package com.complex.platform.settlement;

// 文件版本：V0.01

import com.complex.platform.common.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 第十八批 DN 段第 694 条 694-R2 开票规则（ADM-STL-002 开票清单页「开票规则」区）：按来源看今天生效的版本与全部版本、提交新版本（进财务、税务、法务三审加最高确认）、
 * 撤回审批中的版本。见 {@link InvoiceSubjectRuleService}。
 */
@RestController
@RequestMapping("/api/v1/settlement/invoice-rules")
public class InvoiceSubjectRuleController {

    private final InvoiceSubjectRuleService service;

    public InvoiceSubjectRuleController(InvoiceSubjectRuleService service) {
        this.service = service;
    }

    /** 各来源与今天生效的版本，加全部版本（settlement.invoice.view，平台口径，商户账号拒）。 */
    @GetMapping
    public ApiResponse<InvoiceSubjectRuleService.Rules> list() {
        return ApiResponse.ok(service.list());
    }

    /** 提交新版本（finance.entity_tax.manage；项目名、税目、是否对外开票、生效起始日与理由必填，业态份额与通用卡来源收入类型固定）。 */
    @PostMapping
    public ApiResponse<InvoiceSubjectRuleService.Version> submit(@RequestBody InvoiceSubjectRuleService.InvoiceSubjectRuleRequest request) {
        return ApiResponse.ok(service.submit(request));
    }

    /** 撤回审批中的版本（finance.entity_tax.manage；提交人本人或最高权限）。 */
    @PostMapping("/{id}/withdraw")
    public ApiResponse<InvoiceSubjectRuleService.Version> withdraw(@PathVariable("id") String id,
            @RequestBody(required = false) InvoiceSubjectRuleService.WithdrawRequest request) {
        return ApiResponse.ok(service.withdraw(id, request));
    }
}
