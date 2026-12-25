package com.complex.platform.access.staff;

// 文件版本：V0.22
import static com.complex.platform.common.api.ApiRequests.requireIdempotencyKey;

import com.complex.platform.access.staff.dto.EmployeeNoticeAcknowledgeRequest;
import com.complex.platform.access.staff.dto.StaffDeviceBindRequest;
import com.complex.platform.access.staff.dto.StaffDeviceIntegrityReportRequest;
import com.complex.platform.access.staff.dto.StaffDeviceRebindDecisionRequest;
import com.complex.platform.access.staff.dto.StaffDeviceRevokeRequest;
import com.complex.platform.access.staff.dto.StaffRegistrationRequest;
import com.complex.platform.access.staff.dto.StaffRegistrationReviewRequest;
import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.evidence.AuditedOperationExecutor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 员工三表 API（R5 T1）。权限/状态机/隔离由 {@link StaffService}（@GuardedAction + currentMerchantScope）执行；
 * 控制器仅校验幂等键并转发。member 私人手机 App + 后台管理共用本前缀。
 */
@RestController
@RequestMapping("/api/v1/staff")
public class StaffController {

    private final StaffService service;
    @org.springframework.beans.factory.annotation.Autowired
    private StaffRegistrationService registrations;
    @org.springframework.beans.factory.annotation.Autowired
    private StaffLockerService lockers;
    @org.springframework.beans.factory.annotation.Autowired
    private StaffDeviceIntegrityReportService integrityReports;
    // 第十八批 BL 段第 390 条 390-R1：排班可选点位。
    @org.springframework.beans.factory.annotation.Autowired
    private StaffShiftPointOptionService shiftPointOptions;
    // 第十八批 CJ 段第 416 条 416-R1：排班可选员工。
    @org.springframework.beans.factory.annotation.Autowired
    private StaffShiftStaffOptionService shiftStaffOptions;

    private final AuditedOperationExecutor operations;

    @org.springframework.beans.factory.annotation.Autowired
    private StaffPhoneService phones;

    // 第十八批 N 段第 124 条 124-R5（PGM L738「访问被拒绝也要留痕，便于排查是权限问题还是开关问题。」）：写口任一步失败（权限、范围、校验、
    // 状态冲突）经 AuditedOperationExecutor.recordingFailure 落 OpenAPI 声明的 x-audit-event-failure 再原样抛出。
    public StaffController(StaffService service, AuditedOperationExecutor operations) {
        this.service = service;
        this.operations = operations;
    }

    /** U05-006：员工本人会话申请柜机扫码凭证；格口事件改由柜机端 /api/v1/terminals/kiosks/{device_id}/locker-events 单端上报。 */
    @PostMapping("/lockers/scan-token")
    public ApiResponse<StaffLockerService.ScanToken> issueLockerScanToken(@RequestBody StaffLockerService.ScanTokenRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(lockers.issueScanToken(request));
    }

    @GetMapping("/registration-companies")
    public ApiResponse<java.util.List<StaffRegistrationService.CompanyOption>> registrationCompanies() {
        return ApiResponse.ok(registrations.companies());
    }

    @PostMapping("/self-registrations")
    public ApiResponse<StaffRegistrationService.Receipt> selfRegister(
            @RequestBody com.complex.platform.access.staff.dto.StaffSelfRegistrationRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(registrations.selfRegister(request));
    }

    @PostMapping("/registrations")
    public ApiResponse<StaffProfileRecord> submitRegistration(@RequestBody @jakarta.validation.Valid StaffRegistrationRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.submitRegistration(request).maskedPersonalInfo());
    }

    @PostMapping("/registrations/{id}/review")
    public ApiResponse<StaffProfileRecord> reviewRegistration(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid StaffRegistrationReviewRequest request
    ) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.reviewRegistration(id, request).maskedPersonalInfo());
    }

    @GetMapping("/profiles")
    public ApiResponse<PageResponse<StaffProfileRecord>> listProfiles(
            @org.springframework.web.bind.annotation.RequestParam(value = "include_archived", required = false, defaultValue = "false") boolean includeArchived) {
        PageResponse<StaffProfileRecord> profiles = service.listProfiles(includeArchived);
        return ApiResponse.ok(new PageResponse<>(profiles.items().stream()
                .map(StaffProfileRecord::maskedPersonalInfo).toList(),
                profiles.page(), profiles.pageSize(), profiles.total()));
    }

    // ── V264 员工档案存档与审批后删除 ──────────────────────────────────
    @PostMapping("/profiles/{id}/archive")
    public ApiResponse<StaffProfileRecord> archiveProfile(@PathVariable String id,
            @org.springframework.web.bind.annotation.RequestBody(required = false) com.complex.platform.access.staff.dto.StaffProfileArchiveRequest request) {
        return ApiResponse.ok(service.archiveProfile(id, true, request == null ? null : request.reason()).maskedPersonalInfo());
    }

    @PostMapping("/profiles/{id}/unarchive")
    public ApiResponse<StaffProfileRecord> unarchiveProfile(@PathVariable String id) {
        return ApiResponse.ok(service.archiveProfile(id, false, null).maskedPersonalInfo());
    }

    // ── V349 销售岗标识（卡座提成按员工岗位判档的唯一依据）────────────────
    /** CG-12：员工状态变更只发起「HR 会签＋直属领导向上三级」复核，返回复核单；全部通过后才写入。 */
    @PostMapping("/profiles/{id}/employment-status")
    public ApiResponse<com.complex.platform.governance.review.SupervisorReviewDecisionRecord> setEmploymentStatus(@PathVariable String id,
            @RequestBody com.complex.platform.access.staff.dto.StaffEmploymentStatusRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.setEmploymentStatus(id, request));
    }

    @PostMapping("/profiles/{id}/sales-position")
    public ApiResponse<StaffProfileRecord> setSalesPosition(
            @PathVariable String id,
            @RequestBody(required = false) com.complex.platform.access.staff.dto.StaffSalesPositionRequest request) {
        return ApiResponse.ok(operations.recordingFailure("staff.profile.sales_position_change_failed", "staff.profile.review",
                "staff_profile", id, null, () -> service.setSalesPosition(id, request).maskedPersonalInfo()));
    }

    /** 第十八批 FJ 段第 852 条（规矩 81）：在档案里换手机号，登录用的号跟着换。 */
    @PostMapping("/profiles/{id}/phone")
    public ApiResponse<StaffProfileRecord> changePhone(@PathVariable String id,
            @RequestBody com.complex.platform.access.staff.dto.StaffPhoneChangeRequest request) {
        return ApiResponse.ok(operations.recordingFailure("staff.profile.phone_change_failed", "staff.profile.review",
                "staff_profile", id, null, () -> phones.change(id, request).maskedPersonalInfo()));
    }

    @PostMapping("/profiles/{id}/delete-request")
    public ApiResponse<StaffProfileRecord> requestDeleteProfile(
            @PathVariable String id,
            @RequestBody(required = false) com.complex.platform.access.staff.dto.StaffProfileDeleteRequest request) {
        return ApiResponse.ok(service.requestDeleteProfile(id, request).maskedPersonalInfo());
    }

    @PostMapping("/profiles/{id}/delete-approve")
    public ApiResponse<com.complex.platform.access.staff.dto.StaffProfileDeleteDecision> approveDeleteProfile(
            @PathVariable String id,
            @RequestBody(required = false) com.complex.platform.access.staff.dto.StaffProfileDeleteApprovalRequest request) {
        // 第十八批 BG 段第 261 条 261-B21-R4（PGM:528⑤、PGM:303）：删除审批带请求编号，同一编号重发返回首次审批结果。
        com.complex.platform.common.api.ApiRequests.requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.approveDeleteProfile(id, request));
    }

    /** 第十八批 AN 段 257-R1（PGM:585）：后台员工档案页读员工私人手机凭证（生效中、待批准换机）。 */
    @GetMapping("/device-credentials")
    public ApiResponse<PageResponse<StaffDeviceCredentialRecord>> listCredentials() {
        return ApiResponse.ok(service.listCredentials());
    }

    @PostMapping("/device-credentials")
    public ApiResponse<StaffDeviceCredentialRecord> bindCredential(@RequestBody @jakarta.validation.Valid StaffDeviceBindRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.bindCredential(request));
    }

    @PostMapping("/device-credentials/{id}/approve-rebind")
    public ApiResponse<StaffDeviceCredentialRecord> approveRebind(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid StaffDeviceRebindDecisionRequest request
    ) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.approveRebind(id, request));
    }

    @PostMapping("/device-credentials/{id}/report-integrity")
    public ApiResponse<StaffDeviceCredentialRecord> reportIntegrity(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid StaffDeviceIntegrityReportRequest request
    ) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.reportIntegrity(id, request));
    }

    /** 第十八批 BB 段 266-R1（PGM:586）：私人手机按当前登录员工上报本机完整性（App 拿不到凭证编号）。 */
    @PostMapping("/device-credentials/report-integrity")
    public ApiResponse<StaffDeviceCredentialRecord> reportMyIntegrity(
            @RequestBody @jakarta.validation.Valid StaffDeviceIntegrityReportRequest request
    ) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(integrityReports.reportMine(request));
    }

    @PostMapping("/device-credentials/{id}/revoke")
    public ApiResponse<StaffDeviceCredentialRecord> revokeCredential(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid StaffDeviceRevokeRequest request
    ) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.revokeCredential(id, request));
    }

    @PostMapping("/shifts")
    public ApiResponse<StaffShiftRecord> upsertShift(
            @RequestBody @jakarta.validation.Valid com.complex.platform.access.staff.dto.StaffShiftRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.upsertShift(request));
    }

    /** 按周批量排班（2026-08-02 拍板）：一批员工 × 勾中的星期几 × 每日同一时段，一次排完整周。 */
    @PostMapping("/shifts/batch")
    public ApiResponse<com.complex.platform.access.staff.dto.StaffShiftBatchResult> batchUpsertShifts(
            @RequestBody @jakarta.validation.Valid
            com.complex.platform.access.staff.dto.StaffShiftBatchRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.batchUpsertShifts(request));
    }

    /** U06-004：临时顶班记录（不走排班审批）。 */
    @PostMapping("/shifts/{id}/cover")
    public ApiResponse<StaffShiftCoverRecord> coverShift(@PathVariable String id,
            @RequestBody com.complex.platform.access.staff.dto.StaffShiftCoverRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.coverShift(id, request));
    }

    @GetMapping("/shifts/{id}/covers")
    public ApiResponse<java.util.List<StaffShiftCoverRecord>> shiftCovers(@PathVariable String id) {
        return ApiResponse.ok(service.shiftCovers(id));
    }

    @GetMapping("/shifts/{id}/history")
    public ApiResponse<java.util.List<StaffApprovalService.History>> shiftHistory(@PathVariable String id) {
        return ApiResponse.ok(service.shiftHistory(id));
    }

    @GetMapping("/shifts")
    public ApiResponse<PageResponse<StaffShiftRecord>> listShifts(
            @org.springframework.web.bind.annotation.RequestParam(value = "date", required = false) String date,
            @org.springframework.web.bind.annotation.RequestParam(value = "user_id", required = false) String userId,
            @org.springframework.web.bind.annotation.RequestParam(name = "page", defaultValue = "1") int page,
            @org.springframework.web.bind.annotation.RequestParam(name = "size", defaultValue = "500") int size) {
        java.time.LocalDate workDate = date == null || date.isBlank() ? null : java.time.LocalDate.parse(date);
        return ApiResponse.ok(service.listShifts(workDate, userId, page, size));
    }

    // 第十八批 BL 段第 390 条 390-R1（BSM:1474「主管排班：排到几点几分，可指定当天工作点位（比如某个服务区、某片保洁区域）」）：
    // 排班可选点位，按排班员范围列启用中的空间。
    @GetMapping("/shift-point-options")
    public ApiResponse<PageResponse<StaffShiftPointOptionService.Option>> listShiftPointOptions(
            @org.springframework.web.bind.annotation.RequestParam(value = "include_inactive", defaultValue = "false") boolean includeInactive) {
        java.util.List<StaffShiftPointOptionService.Option> options = shiftPointOptions.options(includeInactive);
        return ApiResponse.ok(PageResponse.of(options, 1, options.size()));
    }

    // 第十八批 CJ 段第 416 条 416-R1（BSM:1474「主管排班……主管在手机上也能排。」「由领班直接安排其他工作人员顶班并在系统中记录顶班人员」）：
    // 排班可选员工，与提交排班同一范围判定。第十八批 CW 段第 445 条：include_inactive=true 另含停岗、离职、已存档与派驻已结束的（取名用）。
    @GetMapping("/shift-staff-options")
    public ApiResponse<PageResponse<StaffShiftStaffOptionService.Option>> listShiftStaffOptions(
            @org.springframework.web.bind.annotation.RequestParam(value = "include_inactive", defaultValue = "false") boolean includeInactive) {
        java.util.List<StaffShiftStaffOptionService.Option> options = shiftStaffOptions.options(includeInactive);
        return ApiResponse.ok(PageResponse.of(options, 1, options.size()));
    }

    // 第十八批第 563 条（PGM:272；规矩 40）：薪酬页录奖惩、看申诉选员工与各表取名用的员工清单，范围同录奖惩。
    @GetMapping("/payroll/staff-options")
    public ApiResponse<PageResponse<StaffShiftStaffOptionService.PayrollOption>> listPayrollStaffOptions() {
        java.util.List<StaffShiftStaffOptionService.PayrollOption> options = shiftStaffOptions.payrollOptions();
        return ApiResponse.ok(PageResponse.of(options, 1, options.size()));
    }

    @GetMapping("/settings/payroll-penalty-cap")
    public ApiResponse<StaffNumericSetting> getPenaltyCap() {
        return ApiResponse.ok(service.getPenaltyCap());
    }

    @PostMapping("/settings/payroll-penalty-cap")
    public ApiResponse<com.complex.platform.governance.review.SupervisorReviewDecisionRecord> requestPenaltyCap(
            @RequestBody com.complex.platform.access.staff.dto.StaffPenaltyCapRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.requestPenaltyCap(request));
    }

    @GetMapping("/settings/shift-visible-days")
    public ApiResponse<StaffNumericSetting> getShiftVisibility() {
        return ApiResponse.ok(service.getShiftVisibility());
    }

    @PostMapping("/settings/shift-visible-days")
    public ApiResponse<StaffNumericSetting> setShiftVisibility(
            @RequestBody com.complex.platform.access.staff.dto.StaffNumericSettingRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.setShiftVisibility(request));
    }

    @GetMapping("/shifts/mine")
    public ApiResponse<PageResponse<StaffShiftPointOptionService.MyShift>> listMyShifts() {
        PageResponse<StaffShiftRecord> shifts = service.listMyShifts();
        return ApiResponse.ok(new PageResponse<>(shiftPointOptions.named(shifts.items()), shifts.page(), shifts.pageSize(), shifts.total()));
    }

    @PostMapping("/attendance/punch")
    public ApiResponse<StaffAttendanceRecord> punch(
            @RequestBody @jakarta.validation.Valid com.complex.platform.access.staff.dto.StaffAttendancePunchRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.punch(request));
    }

    @GetMapping("/attendance/mine")
    public ApiResponse<PageResponse<StaffAttendanceRecord>> listMyAttendance() {
        return ApiResponse.ok(service.listMyAttendance());
    }

    @GetMapping("/attendance")
    public ApiResponse<PageResponse<StaffAttendanceRecord>> listAttendance(
            @org.springframework.web.bind.annotation.RequestParam("date") String date,
            @org.springframework.web.bind.annotation.RequestParam(name = "page", defaultValue = "1") int page,
            @org.springframework.web.bind.annotation.RequestParam(name = "size", defaultValue = "1000") int size) {
        return ApiResponse.ok(service.listAttendance(java.time.LocalDate.parse(date), page, size));
    }

    // ---- CG-07 派驻记录（BSM「派驻人员的成本与报酬」）----

    @PostMapping("/dispatches")
    public ApiResponse<StaffDispatchRecord> createDispatch(
            @RequestBody @jakarta.validation.Valid com.complex.platform.access.staff.dto.StaffDispatchCreateRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.createDispatch(request));
    }

    @PostMapping("/dispatches/{dispatch_id}/end")
    public ApiResponse<StaffDispatchRecord> endDispatch(
            @PathVariable("dispatch_id") String dispatchId,
            @RequestBody @jakarta.validation.Valid com.complex.platform.access.staff.dto.StaffDispatchEndRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.endDispatch(dispatchId, request));
    }

    @GetMapping("/dispatches")
    public ApiResponse<PageResponse<StaffDispatchRecord>> listDispatches(
            @org.springframework.web.bind.annotation.RequestParam(name = "user_id", required = false) String userId,
            @org.springframework.web.bind.annotation.RequestParam(name = "merchant_id", required = false) String merchantId) {
        return ApiResponse.ok(service.listDispatches(userId, merchantId));
    }

    // ---- CG-07 提成月结内部结算（酒吧 → 人员所属主体，按三个付账日结清）----

    @PostMapping("/commission-settlements/close")
    public ApiResponse<java.util.Map<String, Object>> closeCommissionSettlement(
            @RequestBody @jakarta.validation.Valid com.complex.platform.access.staff.dto.StaffCommissionSettlementCloseRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.closeCommissionSettlement(request));
    }

    @GetMapping("/commission-settlements")
    public ApiResponse<PageResponse<BarCommissionSettlementRecord>> listCommissionSettlements(
            @org.springframework.web.bind.annotation.RequestParam("month") String month) {
        return ApiResponse.ok(service.listCommissionSettlements(month));
    }

    @PostMapping("/payroll/base")
    public ApiResponse<java.util.Map<String, String>> setBaseSalary(
            @RequestBody @jakarta.validation.Valid com.complex.platform.access.staff.dto.StaffPayrollBaseRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        service.setBaseSalary(request);
        return ApiResponse.ok(java.util.Map.of("status", "saved"));
    }

    /** CG-12：奖惩只发起复核，返回复核单（objectId 为通过后入账的奖惩记录 id）。 */
    @PostMapping("/payroll/adjustments")
    public ApiResponse<com.complex.platform.governance.review.SupervisorReviewDecisionRecord> addPayrollAdjustment(
            @RequestBody @jakarta.validation.Valid com.complex.platform.access.staff.dto.StaffPayrollAdjustmentRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.addPayrollAdjustment(request));
    }

    /** CG-12：员工对已生效扣罚提出申诉（同链裁定）。 */
    @PostMapping("/payroll/adjustments/{id}/appeals")
    public ApiResponse<StaffAdjustmentAppealRecord> submitAdjustmentAppeal(@PathVariable String id,
            @RequestBody com.complex.platform.access.staff.dto.StaffAdjustmentAppealRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.submitAdjustmentAppeal(id, request));
    }

    /** CG-12：申诉清单（本人 / 人事按员工）。 */
    @GetMapping("/payroll/adjustments/appeals")
    public ApiResponse<PageResponse<StaffAdjustmentAppealRecord>> listAdjustmentAppeals(
            @org.springframework.web.bind.annotation.RequestParam(name = "user_id", required = false) String userId) {
        return ApiResponse.ok(service.listAdjustmentAppeals(userId));
    }

    @PostMapping("/payroll/commissions")
    public ApiResponse<java.util.Map<String, String>> addCommission(
            @RequestBody @jakarta.validation.Valid com.complex.platform.access.staff.dto.StaffCommissionRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        service.addCommission(request);
        return ApiResponse.ok(java.util.Map.of("status", "saved"));
    }

    @PostMapping("/payroll/close")
    public ApiResponse<java.util.Map<String, Object>> closePayroll(
            @RequestBody @jakarta.validation.Valid com.complex.platform.access.staff.dto.StaffPayrollCloseRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.closePayroll(request));
    }

    /** 资金安全①:发放某员工某月已定格薪资单(此后重结不覆盖)。 */
    @PostMapping("/payroll/pay")
    public ApiResponse<java.util.Map<String, Object>> markPayrollPaid(
            @RequestBody @jakarta.validation.Valid com.complex.platform.access.staff.dto.StaffPayrollPayRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.markPayrollPaid(request));
    }

    @GetMapping("/payroll")
    public ApiResponse<PageResponse<StaffPayrollStatementRecord>> listPayroll(
            @org.springframework.web.bind.annotation.RequestParam("month") String month,
            @org.springframework.web.bind.annotation.RequestParam(name = "page", defaultValue = "1") int page,
            @org.springframework.web.bind.annotation.RequestParam(name = "size", defaultValue = "1000") int size) {
        return ApiResponse.ok(service.listPayroll(month, page, size));
    }

    @GetMapping("/payroll/mine")
    public ApiResponse<PageResponse<StaffPayrollStatementRecord>> listMyPayroll(
            @org.springframework.web.bind.annotation.RequestParam("month") String month) {
        return ApiResponse.ok(service.listMyPayroll(month));
    }

    /** 原逐档税表历史只读；现行版本与审批见 payroll/tax-versions。 */
    @GetMapping("/payroll/tax-brackets")
    public ApiResponse<java.util.List<PayrollTaxBracketRecord>> listTaxBrackets(
            @org.springframework.web.bind.annotation.RequestParam(value = "category", required = false)
            String category) {
        return ApiResponse.ok(service.listTaxBrackets(category));
    }

    /** 旧逐档写入明确拒绝，防止绕过完整版本审批。 */
    @PostMapping("/payroll/tax-brackets")
    public ApiResponse<PayrollTaxBracketRecord> upsertTaxBracket(
            @RequestBody @jakarta.validation.Valid
            com.complex.platform.access.staff.dto.PayrollTaxBracketRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.upsertTaxBracket(request));
    }

    @PostMapping("/leaves")
    public ApiResponse<StaffLeaveRequestRecord> submitLeave(
            @RequestBody @jakarta.validation.Valid com.complex.platform.access.staff.dto.StaffLeaveRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.submitLeave(request));
    }

    @GetMapping("/leaves/mine")
    public ApiResponse<PageResponse<StaffLeaveRequestRecord>> listMyLeaves() {
        return ApiResponse.ok(service.listMyLeaves());
    }

    @PostMapping("/leaves/{id}/review")
    public ApiResponse<StaffLeaveRequestRecord> reviewLeave(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid com.complex.platform.access.staff.dto.StaffLeaveReviewRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.reviewLeave(id, request));
    }

    /** 2026-10-18 操作员裁决：员工本人对已批准的请假申请销假（理由必填）→ 待销假审批；有排班管理权的主管批准后才生效。 */
    @PostMapping("/leaves/{id}/revoke-request")
    public ApiResponse<StaffLeaveRequestRecord> requestLeaveRevoke(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid com.complex.platform.access.staff.dto.StaffLeaveRevokeRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.requestLeaveRevoke(id, request));
    }

    /** 销假审批（排班主管）：批准 → 已销假（BSM L1481：已定格月份不回改，由工资补差在当期薪资单冲正并注明来源）；驳回 → 假仍有效。 */
    @PostMapping("/leaves/{id}/revoke")
    public ApiResponse<StaffLeaveRequestRecord> revokeLeave(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid com.complex.platform.access.staff.dto.StaffLeaveReviewRequest request) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.revokeLeave(id, request));
    }

    @GetMapping("/leaves")
    public ApiResponse<PageResponse<StaffLeaveRequestRecord>> listLeaves(
            @org.springframework.web.bind.annotation.RequestParam(value = "status", required = false) String status,
            @org.springframework.web.bind.annotation.RequestParam(name = "page", defaultValue = "1") int page,
            @org.springframework.web.bind.annotation.RequestParam(name = "size", defaultValue = "500") int size) {
        return ApiResponse.ok(service.listLeaves(status, page, size));
    }

    @GetMapping("/attendance/month-view")
    public ApiResponse<java.util.List<StaffAttendanceDayRecord>> myAttendanceMonthView(
            @org.springframework.web.bind.annotation.RequestParam("month") String month) {
        return ApiResponse.ok(service.myAttendanceMonthView(month));
    }

    @GetMapping("/notices")
    public ApiResponse<PageResponse<EmployeeNoticeRecord>> listNotices() {
        return ApiResponse.ok(service.listNotices());
    }

    @PostMapping("/notices/{id}/acknowledge")
    public ApiResponse<EmployeeNoticeRecord> acknowledge(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid EmployeeNoticeAcknowledgeRequest request
    ) {
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.acknowledge(id, request));
    }

    // ── 员工自助：本人档案（只读，BSM:1458「可查看本人……基础资料」；18P 136-R3 删自改姓名写口）+ 工资条提成明细 ──
    @GetMapping("/profiles/mine")
    public ApiResponse<StaffProfileRecord> myProfile() {
        return ApiResponse.ok(service.getMyProfile().maskedPersonalInfo());
    }

    @GetMapping("/payroll/mine/commissions")
    public ApiResponse<PageResponse<StaffCommissionLineRecord>> myPayrollCommissions(
            @org.springframework.web.bind.annotation.RequestParam("month") String month) {
        return ApiResponse.ok(service.listMyCommissions(month));
    }
}
