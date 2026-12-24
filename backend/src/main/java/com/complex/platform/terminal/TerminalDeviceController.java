package com.complex.platform.terminal;

// 文件版本：V0.06
import static com.complex.platform.common.api.ApiRequests.requireIdempotencyKey;

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.ApiResponse;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.terminal.dto.CapabilitySwitchRequest;
import com.complex.platform.terminal.dto.DeviceBindRequest;
import com.complex.platform.terminal.dto.DeviceLifecycleRequest;
import com.complex.platform.terminal.dto.DeviceMerchantRequest;
import com.complex.platform.terminal.dto.DeviceReturnRequest;
import com.complex.platform.terminal.dto.DeviceUnbindRequest;
import com.complex.platform.terminal.dto.EntryDeviceRegisterRequest;
import com.complex.platform.terminal.dto.KioskHeartbeatRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/v1/terminals")
public class TerminalDeviceController {

    private final TerminalDeviceService service;
    private final AuthorizationService authorizationService;

    public TerminalDeviceController(TerminalDeviceService service, AuthorizationService authorizationService) {
        this.service = service;
        this.authorizationService = authorizationService;
    }

    @PostMapping("/devices/bind")
    public ApiResponse<DeviceBindingResponse> bindDevice(@RequestBody @jakarta.validation.Valid DeviceBindRequest request) {
        authorizationService.requirePermission("terminal.device.bind");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.bindDevice(request));
    }

    // AUD-010 ②：登记/轮换 kiosk/tablet 设备级签名公钥（ready-to-enforce；客户端实现签名后调用）。
    @PostMapping("/devices/{id}/signing-key")
    public ApiResponse<java.util.Map<String, String>> registerDeviceSigningKey(
            @PathVariable String id,
            @RequestBody java.util.Map<String, String> body) {
        authorizationService.requirePermission("terminal.device.bind");
        String publicKey = body == null ? null : body.get("public_key");
        String idempotencyKey = body == null ? null : body.get("idempotency_key");
        requireIdempotencyKey(idempotencyKey);
        String status = service.registerSigningKey(id, publicKey == null ? null : publicKey.trim(), idempotencyKey);
        return ApiResponse.ok(java.util.Map.of("status", status));
    }

    /**
     * 平台后台设备台账（K16 改绑工作台数据源）：本人能管的设备（平台管理员全量；M723-F21，判定在服务层）+ 商户归属列。
     * 读权限沿用终端模块视图权限（与 ADM-TER-001/002 页面同闸）。
     */
    @GetMapping("/devices")
    public ApiResponse<PageResponse<TerminalDeviceRecord>> listDevices() {
        authorizationService.requirePermission("terminal.switch.view");
        return ApiResponse.ok(service.listDevices());
    }

    /**
     * 设备商户归属设置/更换/解除（K16 核销上下文写入面）。merchant_id 传目标商户=设置/更换，
     * 传空=解除（该设备上赠饮/餐饮类权益将无法核销）。理由必填留痕；目标商户须存在且未归档。
     * 影响资金核销路径，从严沿用设备治理权限 terminal.device.lifecycle（高危·仅平台管理员）。
     */
    @PutMapping("/devices/{id}/merchant")
    public ApiResponse<DeviceBindingResponse> updateDeviceMerchant(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid DeviceMerchantRequest request
    ) {
        authorizationService.requirePermission("terminal.device.lifecycle");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.updateDeviceMerchant(id, request));
    }

    @PostMapping("/devices/return")
    public ApiResponse<DeviceBindingResponse> returnDevice(@RequestBody @jakarta.validation.Valid DeviceReturnRequest request) {
        authorizationService.requirePermission("terminal.device.bind");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.returnDevice(request));
    }

    @PostMapping("/devices/work-phone-swap")
    public ApiResponse<DeviceBindingResponse> swapWorkPhone(
            @RequestBody com.complex.platform.terminal.dto.DeviceSwapRequest request) {
        authorizationService.requirePermission("terminal.work_phone.swap");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.swapWorkPhone(request));
    }

    @PostMapping("/devices/{id}/unbind")
    public ApiResponse<DeviceBindingResponse> unbindDevice(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid DeviceUnbindRequest request
    ) {
        authorizationService.requirePermission("terminal.device.unbind");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.unbindDevice(id, request));
    }

    // ── P0#9 设备生命周期状态机端点 ───────────────────────────────────────────
    @PostMapping("/devices/{id}/repair")
    public ApiResponse<DeviceBindingResponse> repairDevice(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid DeviceLifecycleRequest request
    ) {
        authorizationService.requirePermission("terminal.device.lifecycle");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.repairDevice(id, request));
    }

    @PostMapping("/devices/{id}/lost")
    public ApiResponse<DeviceBindingResponse> markDeviceLost(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid DeviceLifecycleRequest request
    ) {
        authorizationService.requirePermission("terminal.device.lifecycle");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.markDeviceLost(id, request));
    }

    @PostMapping("/devices/{id}/found")
    public ApiResponse<DeviceBindingResponse> markDeviceFound(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid DeviceLifecycleRequest request
    ) {
        authorizationService.requirePermission("terminal.device.lifecycle");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.markDeviceFound(id, request));
    }

    @PostMapping("/devices/{id}/scrap")
    public ApiResponse<DeviceBindingResponse> scrapDevice(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid DeviceLifecycleRequest request
    ) {
        authorizationService.requirePermission("terminal.device.lifecycle");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.scrapDevice(id, request));
    }

    // 第 96 条 96-R3（ENUM:241「归档」；第十八批裁决 24「报废后可归档」）：已报废的设备归档，原因必填，归档后不能再恢复或领用。
    @PostMapping("/devices/{id}/archive")
    public ApiResponse<DeviceBindingResponse> archiveDevice(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid DeviceLifecycleRequest request
    ) {
        authorizationService.requirePermission("terminal.device.lifecycle");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.archiveDevice(id, request));
    }

    // 第 63 条、第 82 条 82c-R1（PGM:618、PGM:623「建设备台账，记录编号、型号、点位、责任人和状态」）：后台登记入场三道环节设备
    // （安检 X 光、人脸扫描、检票闸机）；故障走 /repair（只有安检 X 光设备即开维修工单），修好走 /repair-complete，报废走 /scrap。
    @PostMapping("/devices/entry-devices")
    public ApiResponse<DeviceBindingResponse> registerEntryDevice(
            @RequestBody @jakarta.validation.Valid EntryDeviceRegisterRequest request
    ) {
        authorizationService.requirePermission("terminal.device.lifecycle");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.registerEntryDevice(request));
    }

    @PostMapping("/devices/{id}/repair-complete")
    public ApiResponse<DeviceBindingResponse> completeDeviceRepair(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid DeviceLifecycleRequest request
    ) {
        authorizationService.requirePermission("terminal.device.lifecycle");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.completeDeviceRepair(id, request));
    }

    // 第 82 条 82c-R3（PGM:623「建设备台账，记录编号、型号、点位、责任人和状态」）：入场三道环节设备更换责任人，原因必填。
    @PostMapping("/devices/{id}/responsible-staff")
    public ApiResponse<DeviceBindingResponse> changeResponsibleStaff(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid DeviceLifecycleRequest request
    ) {
        authorizationService.requirePermission("terminal.device.lifecycle");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.changeResponsibleStaff(id, request));
    }

    @GetMapping("/capability-switches")
    public ApiResponse<PageResponse<TerminalCapabilitySwitchRecord>> listCapabilitySwitches() {
        authorizationService.requirePermission("terminal.switch.view");
        return ApiResponse.ok(service.listCapabilitySwitches());
    }

    /**
     * 3.19 二期：当前终端的已关闭开关行（前端菜单 gating 数据源）。
     * 各端启动时拉取"我这个端哪些模块被关了"——功能可用性非机密，任何已登录主体可读
     * （不设 terminal.switch.view：普通员工的菜单也要按开关隐藏）；terminal_type 取服务端可信终端身份，
     * 自报 X-Terminal-Type 头仅作回落。
     */
    @GetMapping("/capability-switches/effective")
    public ApiResponse<PageResponse<TerminalCapabilitySwitchRecord>> listEffectiveDisabledSwitches(
            @org.springframework.web.bind.annotation.RequestHeader(name = "X-Terminal-Type", required = false) String terminalType) {
        // 2026-08-03:按服务端可信终端类型返回,与总开关闸(TerminalMasterSwitchInterceptor)判定同源,
        // 避免"菜单按自报 web 显示、接口按真实 kiosk 拒绝"的错位。
        return ApiResponse.ok(service.listDisabledSwitchesFor(
                com.complex.platform.gate.TerminalIdentityHolder.trustedTerminalType(terminalType)));
    }

    /**
     * 第十八批 M 段第 116 条（PGM:747「……能做什么由后台按设备类型统一下发……」）：员工 App 按服务端可信终端取功能清单。
     * 与 capability-switches/effective 同口径，任何已登录主体可读、不设权限码。
     */
    @GetMapping("/staff-app-functions")
    public ApiResponse<StaffAppFunctionsResponse> staffAppFunctions(
            @RequestHeader(name = "X-Terminal-Type", required = false) String terminalType) {
        String trusted = com.complex.platform.gate.TerminalIdentityHolder.trustedTerminalType(terminalType);
        return ApiResponse.ok(new StaffAppFunctionsResponse(trusted,
                com.complex.platform.gate.StaffAppFunctions.functionsFor(trusted)));
    }

    public record StaffAppFunctionsResponse(String terminalType, java.util.List<String> functions) {
    }

    @PutMapping("/capability-switches/{id}")
    public ApiResponse<TerminalCapabilitySwitchRecord> updateCapabilitySwitch(
            @PathVariable String id,
            @RequestBody @jakarta.validation.Valid CapabilitySwitchRequest request
    ) {
        // F-CROSS-01 最小收口：终端能力开关是平台级能力（terminal_capability_switches 仅 global/device scope，
        // 无 merchant 维度；权限 terminal.switch.manage domain=terminal 仅授 platform_admin）。fail-closed 拒绝
        // merchant-scoped 主体修改平台级开关，防"权限被错误下放给商户角色即可开关他域（财务 payment.gateway/
        // 风控 wecom.ai_qc）能力"的跨域提权。1135-R6（PGM:740 全局开关优先）：只管一个综合体的人同样不能改。
        // 注：按"目标能力 capability_code → 调用者授权域"逐能力校验属 BLOCKED——代码库无能力分域映射，需产品给定
        //     capability→domain 清单后方可实现（不臆造分域）。
        authorizationService.requireConfigScope("terminal.switch.manage", "终端能力开关全国通用，要有全部项目范围的授权");
        requireIdempotencyKey(request == null ? null : request.idempotencyKey());
        return ApiResponse.ok(service.updateCapabilitySwitch(id, request));
    }

    @GetMapping("/kiosks/{device_id}/config")
    public ApiResponse<KioskConfigResponse> getKioskConfig(
            @PathVariable("device_id") String deviceId,
            @RequestHeader(value = "X-Device-Token", required = false) String deviceToken
    ) {
        return ApiResponse.ok(service.getKioskConfig(deviceId, deviceToken));
    }

    @PostMapping("/kiosks/{device_id}/heartbeat")
    public ApiResponse<KioskHeartbeatRecord> recordKioskHeartbeat(
            @PathVariable("device_id") String deviceId,
            @RequestHeader(value = "X-Device-Token", required = false) String deviceToken,
            @RequestBody @jakarta.validation.Valid KioskHeartbeatRequest request
    ) {
        return ApiResponse.ok(service.recordKioskHeartbeat(deviceId, deviceToken, request));
    }
}
