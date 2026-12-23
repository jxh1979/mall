package com.complex.platform.inventory;

// 文件版本：V0.01

import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.inventory.InventoryDamageReportService.DamageReportCorrectionView;
import com.complex.platform.inventory.InventoryDamageReportService.DamageReportView;
import com.complex.platform.inventory.dto.DamageReportRequests;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/** 报损单：清单、补传现场照片视频、废弃前财务确认、主管更正（第 794、572 条）。权限、范围与留痕都在服务层。 */
@RestController
@RequestMapping("/api/v1/inventory/damage-reports")
public class InventoryDamageReportController {

    private final InventoryDamageReportService service;

    public InventoryDamageReportController(InventoryDamageReportService service) {
        this.service = service;
    }

    @GetMapping
    public ApiResponse<PageResponse<DamageReportView>> listDamageReports(
            @RequestParam(value = "disposal_status", required = false) String disposalStatus,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(value = "page_size", defaultValue = "50") int pageSize) {
        return ApiResponse.ok(service.list(disposalStatus, page, pageSize));
    }

    @PostMapping("/{id}/disposal-evidence")
    public ApiResponse<DamageReportView> addDamageReportEvidence(@PathVariable("id") String id,
            @RequestBody DamageReportRequests.Evidence request) {
        return ApiResponse.ok(service.addEvidence(id, request));
    }

    @PostMapping("/{id}/disposal-confirmation")
    public ApiResponse<DamageReportView> confirmDamageReportDisposal(@PathVariable("id") String id,
            @RequestBody DamageReportRequests.Confirmation request) {
        return ApiResponse.ok(service.confirmDisposal(id, request));
    }

    @PostMapping("/{id}/corrections")
    public ApiResponse<DamageReportCorrectionView> correctDamageReport(@PathVariable("id") String id,
            @RequestBody DamageReportRequests.Correction request) {
        return ApiResponse.ok(service.correct(id, request));
    }
}
