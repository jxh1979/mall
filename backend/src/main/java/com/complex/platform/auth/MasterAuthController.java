package com.complex.platform.auth;

import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.common.ratelimit.RateLimitInterceptor;
import com.complex.platform.security.BrowserDeviceRegistry;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.Map;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * U 盘破窗登录入口（默认关；provision 公钥后启用）。挑战 → U 盘私钥签名 → 换取最高权限会话。签名由网页读本机的盘签好带来；
 * 不带签名＝授权 U 盘插在服务器上，由后端当场读盘签（第 750 条，规矩 78、79）。
 * 公开路径（无需既有账号，这正是破窗的意义）；由 {@link MasterAuthorityService} 做一次性挑战 + Ed25519 验签 + 按来源限速留痕。
 * 钥匙遗失或损坏的恢复也在这里（没有钥匙登不进后台）：预留手机号短信与预留人脸双项核验，见 {@link MasterKeyChangeService}（第 751 条，PGM:868）。
 *
 * <p>M008-F-04（PGM-1.15.1 破窗「恢复进入系统」）：破窗成功后与日常登录同一会话通道——令牌种入 HttpOnly Cookie + 下发 CSRF 令牌，
 * 后台 Web 由 Cookie 会话进入、JS 读不到令牌；响应体仍回传令牌供非浏览器恢复工具使用。
 */
@RestController
@RequestMapping("/api/v1/auth/master")
public class MasterAuthController {

    private final MasterAuthorityService service;
    private final BrowserDeviceRegistry browserDevices;
    private final MasterKeyChangeService keyChanges;

    public MasterAuthController(MasterAuthorityService service, BrowserDeviceRegistry browserDevices, MasterKeyChangeService keyChanges) {
        this.service = service;
        this.browserDevices = browserDevices;
        this.keyChanges = keyChanges;
    }

    @PostMapping("/challenge")
    public ApiResponse<Map<String, String>> challenge(HttpServletRequest httpRequest) {
        return ApiResponse.ok(Map.of("challenge", service.issueChallenge(RateLimitInterceptor.clientIp(httpRequest))));
    }

    @PostMapping("/login")
    public ApiResponse<AuthService.LoginResponse> login(@RequestBody MasterLoginRequest request,
                                                        HttpServletRequest httpRequest,
                                                        HttpServletResponse httpResponse) {
        AuthService.LoginResponse result = service.login(
                request == null ? null : request.challenge(),
                request == null ? null : request.signature(),
                RateLimitInterceptor.clientIp(httpRequest));
        AuthCookies.writeSession(httpRequest, httpResponse,
                result.accessToken(), result.refreshToken(), AuthCookies.newCsrfToken());
        // 第 23 条 23-R1（第十八批裁决 6）：破窗进后台同样发浏览器设备编号并登记（请求体无 device_id）。
        browserDevices.ensure(httpRequest, httpResponse, result.user().id());
        return ApiResponse.ok(result);
    }

    @PostMapping("/recoveries")
    public ApiResponse<MasterKeyChangeService.RecoveryResult> startRecovery(@RequestBody RecoveryRequest request, HttpServletRequest httpRequest) {
        return ApiResponse.ok(keyChanges.startRecovery(request.oldKeyCondition(), RateLimitInterceptor.clientIp(httpRequest)));
    }

    @PostMapping("/recoveries/{id}/verify")
    public ApiResponse<MasterKeyChangeService.RecoveryResult> verifyRecovery(@PathVariable String id, @RequestBody RecoveryVerifyRequest request,
                                                                             HttpServletRequest httpRequest) {
        return ApiResponse.ok(keyChanges.verifyRecovery(id, request.smsCode(), request.facePhoto(), request.faceConsentAccepted(),
                RateLimitInterceptor.clientIp(httpRequest)));
    }

    @PostMapping("/recoveries/{id}/activate")
    public ApiResponse<MasterKeyChangeService.ChangeResult> activateRecovery(@PathVariable String id, @RequestBody RecoveryActivateRequest request,
                                                                             HttpServletRequest httpRequest) {
        return ApiResponse.ok(keyChanges.activateRecovery(id, request.verifyCode(), RateLimitInterceptor.clientIp(httpRequest)));
    }

    public record MasterLoginRequest(String challenge, String signature) {
    }

    public record RecoveryRequest(String oldKeyCondition) {
    }

    public record RecoveryVerifyRequest(String smsCode, String facePhoto, Boolean faceConsentAccepted) {
    }

    public record RecoveryActivateRequest(String verifyCode) {
    }
}
