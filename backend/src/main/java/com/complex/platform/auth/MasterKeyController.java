// 文件版本：V0.01
package com.complex.platform.auth;

import com.complex.platform.common.api.ApiResponse;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** 最高权限钥匙办理页（第十八批 ES 段第 750、752 条，PGM:868）：要登录，服务里只放行最高权限本人。遗失恢复在 {@link MasterAuthController}（没有钥匙登不进来）。 */
@RestController
@RequestMapping("/api/v1/access/master-key")
public class MasterKeyController {

    private final MasterKeyChangeService service;

    public MasterKeyController(MasterKeyChangeService service) {
        this.service = service;
    }

    @GetMapping
    public ApiResponse<MasterKeyChangeService.KeyView> view() {
        return ApiResponse.ok(service.view());
    }

    @PostMapping("/changes/challenge")
    public ApiResponse<MasterKeyChangeService.Challenge> challenge(@RequestBody ChallengeRequest request) {
        return ApiResponse.ok(service.issueChallenge(request.changeType()));
    }

    @PostMapping("/changes")
    public ApiResponse<MasterKeyChangeService.ChangeResult> change(@RequestBody MasterKeyChangeService.ChangeRequest request) {
        return ApiResponse.ok(service.change(request));
    }

    @PutMapping("/reminder")
    public ApiResponse<MasterKeyChangeService.Reminder> setReminder(@RequestBody ReminderRequest request) {
        return ApiResponse.ok(service.setReminder(request.days(), request.minDays(), request.maxDays()));
    }

    @PostMapping("/reminder/acknowledge")
    public ApiResponse<MasterKeyChangeService.Reminder> acknowledgeReminder() {
        return ApiResponse.ok(service.acknowledgeReminder());
    }

    public record ChallengeRequest(String changeType) {
    }

    public record ReminderRequest(Integer days, Integer minDays, Integer maxDays) {
    }
}
