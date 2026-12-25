package com.complex.platform.settlement;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.ConsumesSingleUseGrant;
import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.security.ExportFileService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.http.ResponseEntity;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * 批 4b 开票清单(ADM-STL-002)。系统<b>只生成清单交财务</b>,不接税控盘、不自建开票引擎、不生成发票号
 * (业务 HTML:「开票由税务／电子发票第三方平台对接完成……只做状态对接与留痕」)。
 */
@RestController
@RequestMapping("/api/v1/settlement/invoice-items")
public class SettlementInvoiceController implements ExportFileService.Source {

    private static final String PERM_VIEW = "settlement.invoice.view";
    private static final String PERM_MANAGE = "settlement.invoice.manage";
    private static final String PERM_EXPORT = "settlement.invoice.export";

    private final SettlementInvoiceService service;
    private final AuthorizationService authorizationService;
    private final ExportFileService exportFiles;
    private final com.complex.platform.evidence.AuditedOperationExecutor operations;
    // 第十八批 DD 段第 458 条 458-R2：列表、汇总、导出与可编辑版重取按 settlement.invoice.view 可触及的综合体收窄。
    private final SettlementProjectScope projectScope;
    // 第十八批 DN 段第 696 条（控制席判定第 4 点，JDN2-36）：开票登记录错的改正。
    private final SettlementInvoiceCorrectionService corrections;

    // 第十八批 N 段第 124 条 124-R4（PGM L738）：生成、流转写口任一步失败经 AuditedOperationExecutor.recordingFailure 落 OpenAPI 声明的
    // x-audit-event-failure 再原样抛出；成功事件照旧由服务层写。
    public SettlementInvoiceController(SettlementInvoiceService service, AuthorizationService authorizationService,
            ExportFileService exportFiles, com.complex.platform.evidence.AuditedOperationExecutor operations,
            SettlementProjectScope projectScope, SettlementInvoiceCorrectionService corrections) {
        this.service = service;
        this.authorizationService = authorizationService;
        this.exportFiles = exportFiles;
        this.operations = operations;
        this.projectScope = projectScope;
        this.corrections = corrections;
    }

    /** 开票清单分页列表(可按项目/结算月/开票主体/开票状态筛)。 */
    @GetMapping
    public ApiResponse<PageResponse<JdbcSettlementInvoiceRepository.SettlementInvoiceItemView>> list(
            @RequestParam(name = "projectId", required = false) String projectId,
            @RequestParam(name = "periodStart", required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate periodStart,
            @RequestParam(name = "subjectEntityId", required = false) String subjectEntityId,
            @RequestParam(name = "status", required = false) String status,
            @RequestParam(name = "page", defaultValue = "1") int page,
            @RequestParam(name = "size", defaultValue = "50") int size) {
        authorizationService.requirePermission(PERM_VIEW);
        return ApiResponse.ok(service.list(blankToNull(projectId), periodStart, blankToNull(subjectEntityId),
                blankToNull(status), projectScope.readProjects(PERM_VIEW), page, size));
    }

    /**
     * 第 23 条 23-R3 开票清单导出：参数与列表一致、范围同列表、分页取全；导出须单独授权（settlement.invoice.export，不预授，PGM:685、PGM:666），
     * 导一次扣一次；只交出服务端生成的带密码、不可复制不可编辑、带暗纹的 PDF（PGM:687），二十一列同开票清单页面（第十八批 DN 段 696-R1 在末尾加
     * 实际开票金额、实际税额、开票金额差异、税额差异、红字发票号、红冲金额、红冲税额七列）。
     */
    @GetMapping("/export")
    @ConsumesSingleUseGrant(PERM_EXPORT)
    public ResponseEntity<byte[]> export(
            @RequestParam(name = "projectId", required = false) String projectId,
            @RequestParam(name = "periodStart", required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate periodStart,
            @RequestParam(name = "subjectEntityId", required = false) String subjectEntityId,
            @RequestParam(name = "status", required = false) String status) {
        // 第十八批 N 段第 124 条 124-R6（PGM:685「导出须单独授权、逐次留痕」）：导出成功落 settlement.invoice.exported（business_id 导出文件编号），
        // 权限或取数失败落 settlement.invoice.export_failed。
        return operations.recordingFailure("settlement.invoice.export_failed", PERM_EXPORT, "export_file", null, null, () -> {
            authorizationService.requirePermission(PERM_EXPORT);
            // 458-R2：范围同列表（按查看码 settlement.invoice.view 可触及的综合体）。
            ExportFileService.Table table = invoiceTable(blankToNull(projectId), periodStart, blankToNull(subjectEntityId), blankToNull(status),
                    projectScope.readProjects(PERM_VIEW));
            ExportFileService.ExportFile file = exportFiles.create("settlement_invoice_items", table.title(), table.filters(), table.columns(),
                    table.rows());
            operations.recordDetail("settlement.invoice.exported", PERM_EXPORT, "export_file", file.id(), Map.of("row_count", table.rows().size()));
            return file.response();
        });
    }

    @Override
    public String exportType() {
        return "settlement_invoice_items";
    }

    /** 第 23 条 23-R4 可编辑版重取：同查看开票清单（settlement.invoice.view，范围同列表），不再要导出权限。 */
    @Override
    public ExportFileService.Table viewTable(Map<String, Object> filters) {
        authorizationService.requirePermission(PERM_VIEW);
        Object period = filters.get("period_start");
        return invoiceTable((String) filters.get("project_id"), period == null ? null : LocalDate.parse(period.toString()),
                (String) filters.get("subject_entity_id"), (String) filters.get("status"), projectScope.readProjects(PERM_VIEW));
    }

    @Override
    public String statusName(String status) {
        return statusLabel(status);
    }

    /**
     * 按筛选分页取全开票清单；导出记录 filters 记筛选参数、范围 scope（不收窄为全平台，否则为可触及综合体）与所按综合体 project_ids
     * （458-R2，PGM:686「导出内容范围与筛选条件」；不收窄为空）、外审数据时段 data_window（372-S3-R3）。
     */
    private ExportFileService.Table invoiceTable(String project, LocalDate periodStart, String subject, String state,
            java.util.Set<String> projects) {
        List<JdbcSettlementInvoiceRepository.SettlementInvoiceItemView> items = new ArrayList<>();
        for (int page = 1; ; page++) {
            var result = service.list(project, periodStart, subject, state, projects, page, 200);
            items.addAll(result.items());
            if (result.items().isEmpty() || items.size() >= result.total()) {
                break;
            }
        }
        Map<String, Object> filters = new LinkedHashMap<>();
        filters.put("project_id", project);
        filters.put("period_start", periodStart == null ? null : periodStart.toString());
        filters.put("subject_entity_id", subject);
        filters.put("status", state);
        filters.put("scope", projects == null ? "全平台" : "可触及综合体");
        filters.put("project_ids", projects == null ? null : new java.util.TreeSet<>(projects));
        filters.put("data_window", com.complex.platform.access.AuditDataWindow.current().map(com.complex.platform.access.AuditDataWindow::label).orElse(null));
        String month = periodStart == null ? "全部结算月" : periodStart.toString().substring(0, 7);
        return new ExportFileService.Table("开票清单-" + month, filters, EXPORT_COLUMNS,
                items.stream().map(SettlementInvoiceController::exportRow).toList());
    }

    private static final List<String> EXPORT_COLUMNS = List.of("结算月", "开票主体", "开票项目", "税目口径", "收入类型", "开票金额(元)",
            "增值税率", "系统计算税额(元)", "系统计算文建费(元)", "凭证要件", "开票状态", "发票号", "来源单号", "购方",
            // 第十八批 DN 段第 696 条 696-R1（PGM:302；JDN2-27、JDN2-35）：开票平台结果与系统计算数之差（实际−清单），金额照常导出（规矩 59）。
            "实际开票金额(元)", "实际税额(元)", "开票金额差异(元)", "税额差异(元)", "红字发票号", "红冲金额(元)", "红冲税额(元)");

    /** 收入类型的说法同开票清单页面（SettlementInvoicePage.tsx）。 */
    private static String incomeLabel(String incomeType) {
        return switch (incomeType == null ? "" : incomeType) {
            case "ticket" -> "平台通票 / 门票综合服务费";
            case "spv_service" -> "通票可分配池分账";
            case "nonstd_service" -> "非散台服务费";
            case "catering" -> "订台低消 / 二次消费 / 额外酒水";
            case "rent" -> "商业租赁 / 市集摊位";
            case "game" -> "游乐收入";
            case "show" -> "演出票";
            case "giveaway_transfer" -> "通票赠送权益兑付（内部转付）";
            case "marketing" -> "会员积分 / 门票折扣券（营销成本）";
            case "points_issuance" -> "积分发行费";
            case "retail" -> "零售";
            // 第十八批 BU 段 374-R1：门店要货货款、停车抵免成本、派驻提成与酒吧报酬拨付开票行的收入类型（同 EntityTaxService.INCOME_LABELS）。
            case "goods" -> "供货货款";
            case "parking" -> "停车费";
            case "property_fee" -> "物业费";
            case "dealer_goods" -> "经销货款";
            case "card_waiver" -> "放弃的储值卡余额";
            case "staff_remuneration" -> "人员报酬拨付";
            default -> incomeType;
        };
    }

    /** 开票状态的说法同开票清单页面。 */
    private static String statusLabel(String status) {
        return switch (status == null ? "" : status) {
            case "pending" -> "待开票";
            case "issuing" -> "开票中";
            case "issued" -> "已开票";
            case "reversed" -> "已红冲";
            case "voided" -> "已作废";
            case "failed" -> "开票失败";
            default -> status;
        };
    }

    private static final String RATE_NOT_CONFIGURED = "税率未配置";

    static List<String> exportRow(JdbcSettlementInvoiceRepository.SettlementInvoiceItemView item) {
        // 第十八批 DN 段 694-R3：来源没有开票规则的行（收入类型为空），开票项目列写「开票项目未配置」，收入类型、增值税率、税额、文建费列写「—」。
        // 第十八批 DS 段第 698 条 698-R2（JDS-14）：该税种没有已生效税率版本的，增值税率、税额、文建费列写「税率未配置」（与 0%、不计区分）。
        boolean unconfigured = item.incomeType() == null;
        return Arrays.asList(item.periodStart() == null ? "" : item.periodStart().toString(),
                item.subjectName() == null ? "（归属未配置）" : item.subjectName(),
                item.invoiceItemName() == null ? "开票项目未配置" : item.invoiceItemName(), item.taxCategory(),
                unconfigured ? "—" : incomeLabel(item.incomeType()), yuan(item.amountCent()), unconfigured ? "—" : item.vatRateBps() == null ? RATE_NOT_CONFIGURED : rate(item.vatRateBps()),
                unconfigured ? "—" : item.vatAmountCent() == null ? RATE_NOT_CONFIGURED : yuan(item.vatAmountCent()),
                unconfigured ? "—" : item.culturalFeeRateBps() == null ? RATE_NOT_CONFIGURED
                        : item.culturalFeeApplicable() ? yuan(item.culturalFeeCent()) : "不计", item.evidenceRequired(),
                statusLabel(item.status()), item.invoiceNo(),
                // 374-R1（PGM:287「界面全中文」）：台账来源月度组行写来源中文名加年月；第十八批 EH 段 705-R5：其余行写来源中文名加单号。
                item.ledgerSource() != null
                        ? com.complex.platform.finance.FinanceService.sourceTypeLabel(item.ledgerSource()) + " " + item.periodStart().toString().substring(0, 7)
                        : (item.sourceLabel() == null ? "" : item.sourceLabel() + " ")
                                + (item.billId() != null ? item.billId() : item.pointsBillId() != null ? item.pointsBillId() : item.arApItemId()),
                item.buyerName(),
                // 696-R1：未登记的为空。
                yuanOrNull(item.actualAmountCent()), yuanOrNull(item.actualTaxCent()), yuanOrNull(item.amountDifferenceCent()),
                yuanOrNull(item.taxDifferenceCent()), item.redInvoiceNo(), yuanOrNull(item.reversedAmountCent()), yuanOrNull(item.reversedTaxCent()));
    }

    private static String yuan(long cent) {
        return BigDecimal.valueOf(cent, 2).toPlainString();
    }

    private static String yuanOrNull(Long cent) {
        return cent == null ? null : yuan(cent);
    }

    private static String rate(int bps) {
        return BigDecimal.valueOf(bps, 2).toPlainString() + "%";
    }

    /** 按开票主体分组汇总(含税率税额)+ 已超开告警;开票规则见 GET /api/v1/settlement/invoice-rules(694-R2)。 */
    @GetMapping("/summary")
    public ApiResponse<SettlementInvoiceService.InvoiceSummaryView> summary(
            @RequestParam(name = "projectId", required = false) String projectId,
            @RequestParam(name = "periodStart", required = false)
            @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate periodStart) {
        authorizationService.requirePermission(PERM_VIEW);
        return ApiResponse.ok(service.summarize(blankToNull(projectId), periodStart, projectScope.readProjects(PERM_VIEW)));
    }

    /** 按结算单生成/补齐开票清单(幂等;可开额 = 应开 − 已开,≤0 不生成)。返回本次新增条目数。 */
    @PostMapping("/generate")
    public ApiResponse<Integer> generate(@RequestParam(name = "billId") String billId) {
        return ApiResponse.ok(operations.recordingFailure("settlement.invoice.generate_failed", PERM_MANAGE, "settlement_bill", billId,
                null, () -> service.generateForBill(billId, requireManageActor())));
    }

    /**
     * 流转开票状态(登记第三方开票结果 / 红冲 / 作废);本系统不发起开票。第十八批 DN 段 696-R1:登记已开票带发票号、实际开票金额、实际税额,
     * 登记已红冲带红字发票号、红冲金额、红冲税额,都必填并原样存。
     */
    @PostMapping("/{id}/status")
    public ApiResponse<Void> changeStatus(@PathVariable("id") String itemId,
            @RequestBody SettlementInvoiceService.StatusChangeRequest request) {
        operations.recordingFailure("settlement.invoice.status_change_failed", PERM_MANAGE, "settlement_invoice_item", itemId, null,
                () -> {
                    String actorId = requireManageActor();
                    service.changeStatus(itemId, request, actorId);
                    return null;
                });
        return ApiResponse.ok(null);
    }

    /**
     * 第十八批 DN 段第 696 条控制席判定第 4 点(JDN2-36;规矩 32、53、14、3):申请改正该行已开票或已红冲登记的发票号与金额、税额(理由必填);
     * 直接上级批准后改正并留痕,最高权限本人直接生效。失败落 settlement.invoice.correction_request_failed,成功留痕由服务层写。
     */
    @PostMapping("/{id}/corrections")
    public ApiResponse<SettlementInvoiceCorrectionService.Correction> requestCorrection(@PathVariable("id") String itemId,
            @RequestBody(required = false) SettlementInvoiceCorrectionService.CorrectionRequest request) {
        return ApiResponse.ok(operations.recordingFailure("settlement.invoice.correction_request_failed", PERM_MANAGE, "settlement_invoice_item",
                itemId, request == null ? null : request.idempotencyKey(), () -> corrections.request(itemId, request)));
    }

    /** 规矩 48:申请人本人或最高权限撤回该行待审批的改正申请,复核单一并撤掉。失败落 settlement.invoice.correction_withdraw_failed。 */
    @PostMapping("/{id}/corrections/withdraw")
    public ApiResponse<SettlementInvoiceCorrectionService.Correction> withdrawCorrection(@PathVariable("id") String itemId,
            @RequestBody(required = false) SettlementInvoiceCorrectionService.WithdrawRequest request) {
        return ApiResponse.ok(operations.recordingFailure("settlement.invoice.correction_withdraw_failed", PERM_MANAGE, "settlement_invoice_item",
                itemId, request == null ? null : request.idempotencyKey(), () -> corrections.withdraw(itemId, request)));
    }

    private String requireManageActor() {
        authorizationService.requirePermission(PERM_MANAGE);
        authorizationService.requirePlatformScope();
        return authorizationService.currentActor().id();
    }

    private static String blankToNull(String v) {
        return v == null || v.isBlank() ? null : v.trim();
    }
}
