package com.complex.platform.amusement;
import static com.complex.platform.common.api.ApiRequests.requireIdempotencyKey;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.amusement.dto.AmusementIncidentActionRequest;
import com.complex.platform.amusement.dto.AmusementIncidentCloseRequest;
import com.complex.platform.amusement.dto.AmusementIncidentCreateRequest;
import com.complex.platform.amusement.dto.AmusementIncidentDeviceChangeRequest;
import com.complex.platform.amusement.dto.AmusementSafetyNoticeCreateRequest;
import com.complex.platform.amusement.dto.AmusementWaiverAcknowledgementRequest;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.ticketing.dto.StatusChangeRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/amusement")
public class AmusementSafetyController {

    private final AmusementSafetyService service;
    private final AuthorizationService authorizationService;
    private final AmusementIncidentDeviceChangeService deviceChangeService;
    private final AmusementIncidentReopenService reopenService;

    public AmusementSafetyController(
            AmusementSafetyService service,
            AuthorizationService authorizationService,
            AmusementIncidentDeviceChangeService deviceChangeService,
            AmusementIncidentReopenService reopenService
    ) {
        this.service = service;
        this.authorizationService = authorizationService;
        this.deviceChangeService = deviceChangeService;
        this.reopenService = reopenService;
    }

    @GetMapping("/safety-notices")
    public ApiResponse<PageResponse<AmusementSafetyNoticeRecord>> listSafetyNotices() {
        authorizationService.requirePermission("amusement.safety_notice.view");
        return ApiResponse.ok(service.listSafetyNotices());
    }

    @PostMapping("/safety-notices")
    public ApiResponse<AmusementSafetyNoticeRecord> createSafetyNotice(
            @RequestBody @jakarta.validation.Valid AmusementSafetyNoticeCreateRequest request
    ) {
        authorizationService.requirePermission("amusement.safety_notice.manage");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.createSafetyNotice(request));
    }

    @PostMapping("/safety-notices/{noticeId}/acknowledgements")
    public ApiResponse<AmusementWaiverAcknowledgementRecord> acknowledgeWaiver(
            @PathVariable String noticeId,
            @RequestBody @jakarta.validation.Valid AmusementWaiverAcknowledgementRequest request
    ) {
        authorizationService.requirePermission("amusement.waiver.acknowledge");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.acknowledgeWaiver(noticeId, request));
    }

    @GetMapping("/incidents")
    public ApiResponse<PageResponse<AmusementIncidentRecord>> listIncidents() {
        authorizationService.requirePermission("amusement.incident.view");
        return ApiResponse.ok(service.listIncidents());
    }

    @PostMapping("/incidents")
    public ApiResponse<AmusementIncidentRecord> createIncident(
            @RequestBody @jakarta.validation.Valid AmusementIncidentCreateRequest request
    ) {
        authorizationService.requirePermission("amusement.incident.create");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.createIncident(request));
    }

    @PostMapping("/incidents/{incidentId}/actions")
    public ApiResponse<AmusementIncidentRecord> addIncidentAction(
            @PathVariable String incidentId,
            @RequestBody @jakarta.validation.Valid AmusementIncidentActionRequest request
    ) {
        authorizationService.requirePermission("amusement.incident.process");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.addIncidentAction(incidentId, request));
    }

    @PostMapping("/incidents/{incidentId}/close")
    public ApiResponse<AmusementIncidentRecord> closeIncident(
            @PathVariable String incidentId,
            @RequestBody @jakarta.validation.Valid AmusementIncidentCloseRequest request
    ) {
        authorizationService.requirePermission("amusement.incident.close");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.closeIncident(incidentId, request));
    }

    /** 第十八批裁决 97⑭：事故暂停后主管批准恢复营业（approveAmusementIncidentReopen）。 */
    @PostMapping("/incidents/{incidentId}/approve-reopen")
    public ApiResponse<AmusementIncidentRecord> approveIncidentReopen(
            @PathVariable String incidentId,
            @RequestBody(required = false) @jakarta.validation.Valid StatusChangeRequest request
    ) {
        authorizationService.requirePermission("amusement.safety_inspection.approve_reopen");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(reopenService.approve(incidentId, request));
    }

    /** 第十八批裁决 97⑮：主管修改设备故障的登记设备（changeAmusementIncidentDevice）。 */
    @PostMapping("/incidents/{incidentId}/device-change")
    public ApiResponse<AmusementIncidentRecord> changeIncidentDevice(
            @PathVariable String incidentId,
            @RequestBody @jakarta.validation.Valid AmusementIncidentDeviceChangeRequest request
    ) {
        authorizationService.requirePermission("amusement.maintenance.confirm");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(deviceChangeService.changeDevice(incidentId, request));
    }
}
