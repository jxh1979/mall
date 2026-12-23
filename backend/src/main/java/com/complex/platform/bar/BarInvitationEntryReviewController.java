package com.complex.platform.bar;

// 文件版本：V0.01

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.common.api.PageResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 第十八批 EI 段第 742 条 742-R2：订台没开成台、已凭邀请入场的客人，主管查看待复核名单与处置。 */
@RestController
@RequestMapping("/api/v1/bar/invitation-entry-reviews")
public class BarInvitationEntryReviewController {

    private final BarInvitationEntryReviewService service;
    private final AuthorizationService authorizationService;

    public BarInvitationEntryReviewController(BarInvitationEntryReviewService service, AuthorizationService authorizationService) {
        this.service = service;
        this.authorizationService = authorizationService;
    }

    @GetMapping
    public ApiResponse<PageResponse<BarInvitationEntryReviewService.EntryReview>> listInvitationEntryReviews() {
        authorizationService.requirePermission(BarInvitationEntryReviewService.RESOLVE);
        return ApiResponse.ok(service.list());
    }

    @PostMapping("/{member_id}/resolve")
    public ApiResponse<BarInvitationEntryReviewService.ReviewResolution> resolveInvitationEntryReview(@PathVariable("member_id") String memberId,
            @RequestBody BarBillAnomalyResolveRequest request) {
        authorizationService.requirePermission(BarInvitationEntryReviewService.RESOLVE);
        return ApiResponse.ok(service.resolve(memberId, request));
    }
}
