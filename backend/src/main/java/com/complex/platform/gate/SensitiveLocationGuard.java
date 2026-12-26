package com.complex.platform.gate;

// 文件版本：V0.07

import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.BusinessDayResolver;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.governance.JdbcSensitiveOperationRangeRepository;
import com.complex.platform.governance.SensitiveOperationRangeRecord;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * 第十八批 N 段第 123 条 123-R2 敏感操作定位闸。BSM:1630「核销、收款、退款、放行等敏感操作，操作设备定位落在该项目综合体授权范围之外时
 * 一律拒绝并留痕；绑定点位的工作手机、平板、一体机离开授权范围后同样只保留查看，不得执行上述操作。」
 *
 * <ul>
 *   <li>只接现场动作闭集 13 个接口（第十八批裁决 31：财务中心后台办理不查位置；第十八批 Q 段第 151 条删去按人数登记的 check-in-guest；第十八批 CT 段 424-R3 加柜台开卡充值 counterTopupStoredValue；第十八批 ED 段第 641 条加当场退现金定金的确认 confirmBarReservationDepositCashRefund），各服务在进入幂等执行之前调用，重放不能绕过；</li>
 *   <li>项目没配授权范围不查位置（裁决 32）；对象查不到（项目为空或取项目时抛业务异常）跳过本闸，交给业务原有的报错；</li>
 *   <li>网页端办理的和最高权限本人办理的不查位置（BSM:1631、BSM:1877，2026-12-26）；网页端见 {@link #onWeb}；</li>
 *   <li>位置取请求头 X-Geo-Latitude、X-Geo-Longitude（十进制度，WGS-84）；没有或解析不了按范围外处理（裁决 30），
 *       403 SENSITIVE_OPERATION_LOCATION_REQUIRED；到圆心距离大于授权半径 403 SENSITIVE_OPERATION_OUT_OF_RANGE；</li>
 *   <li>拒绝在独立事务里留痕 sensitive_operation.location_rejected（业务回滚不丢，留痕失败不掩盖拒绝）；
 *       通过时不存位置（平台治理 PRD §15.3 只在执行动作时判定）。</li>
 * </ul>
 */
@Component
public class SensitiveLocationGuard {

    static final String EVENT = "sensitive_operation.location_rejected";
    private static final String PERMISSION = "platform.sensitive_operation_range.manage";
    private static final double EARTH_RADIUS_METERS = 6371008.8;

    private final JdbcSensitiveOperationRangeRepository ranges;
    private final BusinessDayResolver businessDays;
    private final AuditEventService auditEventService;
    private final AuthorizationService authorization;

    public SensitiveLocationGuard(JdbcSensitiveOperationRangeRepository ranges, BusinessDayResolver businessDays,
            AuditEventService auditEventService, AuthorizationService authorization) {
        this.ranges = ranges;
        this.businessDays = businessDays;
        this.auditEventService = auditEventService;
        this.authorization = authorization;
    }

    /** 商户（含酒吧）所属项目，供按商户归属的对象取项目；查不到为 null。 */
    public String projectOfMerchant(String merchantId) {
        return businessDays.projectOfMerchant(merchantId);
    }

    /** operationCode 为契约 operationId（留痕 business_id）；projectOf 取动作对象所属项目。 */
    public void check(String operationCode, Supplier<String> projectOf) {
        String projectId;
        try {
            projectId = projectOf.get();
        } catch (ApiException objectNotFound) {
            return;
        }
        if (projectId != null) {
            checkAny(operationCode, List.of(projectId));
        }
    }

    /**
     * 第十八批 CT 段（第十八批裁决 105 推出项 D2，第十八批裁决 18「按业务发生地」）：动作可在所列任一项目现场办理（如商户卡柜台开卡充值按本商户主项目与
     * 已批准经营项目）。空编号略去；所列项目有任一没配授权范围即不查位置（裁决 32）；都配了则设备定位落在任一项目范围内即放行，缺定位按第一个项目、
     * 都超出按最近的项目留痕并拒绝。
     */
    public void checkAny(String operationCode, Collection<String> projectIds) {
        List<SensitiveOperationRangeRecord> configured = new ArrayList<>();
        for (String projectId : projectIds) {
            if (projectId == null || projectId.isBlank()) {
                continue;
            }
            SensitiveOperationRangeRecord range = ranges.find(projectId).orElse(null);
            if (range == null) {
                return;
            }
            configured.add(range);
        }
        if (configured.isEmpty() || onWeb() || authorization.isMasterAuthority(authorization.currentActor())) {
            return;
        }
        Double latitude = coordinate("X-Geo-Latitude", 90);
        Double longitude = coordinate("X-Geo-Longitude", 180);
        if (latitude == null || longitude == null) {
            SensitiveOperationRangeRecord first = configured.get(0);
            audit(operationCode, first.projectId(), "location_missing", latitude, longitude, null, first.radiusMeters());
            throw ApiException.forbidden("SENSITIVE_OPERATION_LOCATION_REQUIRED", "未取得本设备定位，不能执行核销、收款、退款、放行，只能查看");
        }
        SensitiveOperationRangeRecord nearest = null;
        long nearestDistance = Long.MAX_VALUE;
        for (SensitiveOperationRangeRecord range : configured) {
            long distance = Math.round(distanceMeters(range.centerLatitude().doubleValue(), range.centerLongitude().doubleValue(),
                    latitude, longitude));
            if (distance <= range.radiusMeters()) {
                return;
            }
            if (distance < nearestDistance) {
                nearest = range;
                nearestDistance = distance;
            }
        }
        audit(operationCode, nearest.projectId(), "out_of_range", latitude, longitude, nearestDistance, nearest.radiusMeters());
        throw ApiException.forbidden("SENSITIVE_OPERATION_OUT_OF_RANGE", "操作设备不在本项目授权范围内，只能查看");
    }

    /**
     * 第 1214 条（ENUM:148「登记时系统核对手机定位在综合体范围内」）：客人故障当天到场登记用。与员工闸不同——没配授权范围不放行，报错写给客人看，
     * 通过和拒绝都不保存坐标。
     */
    public void requireCustomerInside(String projectId, Double latitude, Double longitude) {
        SensitiveOperationRangeRecord range = projectId == null ? null : ranges.find(projectId).orElse(null);
        if (range == null) {
            throw ApiException.conflict("PARK_FAULT_ARRIVAL_RANGE_MISSING", "本综合体还没设置定位范围，暂时不能登记，请找现场工作人员");
        }
        if (latitude == null || longitude == null || !(Math.abs(latitude) <= 90) || !(Math.abs(longitude) <= 180)) {
            throw ApiException.forbidden("CUSTOMER_LOCATION_REQUIRED", "没有取到手机定位，请打开定位权限后再登记");
        }
        if (distanceMeters(range.centerLatitude().doubleValue(), range.centerLongitude().doubleValue(), latitude, longitude) > range.radiusMeters()) {
            throw ApiException.forbidden("CUSTOMER_LOCATION_OUT_OF_RANGE", "您现在不在综合体范围内，请到现场后再登记");
        }
    }

    /** 两点球面距离（haversine，米）。 */
    static double distanceMeters(double latitude1, double longitude1, double latitude2, double longitude2) {
        double dLat = Math.toRadians(latitude2 - latitude1);
        double dLng = Math.toRadians(longitude2 - longitude1);
        double a = Math.pow(Math.sin(dLat / 2), 2)
                + Math.cos(Math.toRadians(latitude1)) * Math.cos(Math.toRadians(latitude2)) * Math.pow(Math.sin(dLng / 2), 2);
        return 2 * EARTH_RADIUS_METERS * Math.asin(Math.min(1, Math.sqrt(a)));
    }

    /**
     * 浏览器里办理的（员工后台与商户网页门户）。登录时锁定的端和服务端派生的端都得是网页端：只看前者，一体机上授权员工临时登录的会话记的也是 web；
     * 只看后者，工作手机、平板、一体机的会话去掉设备号改报 web 就绕过了。
     */
    private static boolean onWeb() {
        return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                && "web".equals(attributes.getRequest().getAttribute("auth.terminalType"))
                && Set.of("web", "merchant_portal").contains(GateRequestContext.terminalType());
    }

    private void audit(String operationCode, String projectId, String reason, Double latitude, Double longitude,
            Long distance, Integer radius) {
        Map<String, Object> payload = new LinkedHashMap<>();
        // AuditEventService 用 Map.copyOf 持久化 metadata，只放非空值。
        payload.put("result", "failure");
        payload.put("reason", reason);
        payload.put("project_id", projectId);
        String terminal = GateRequestContext.terminalType();
        if (!"*".equals(terminal)) {
            payload.put("terminal_type", terminal);
        }
        putIfPresent(payload, "device", GateRequestContext.deviceId());
        putIfPresent(payload, "latitude", latitude);
        putIfPresent(payload, "longitude", longitude);
        putIfPresent(payload, "distance_meters", distance);
        putIfPresent(payload, "radius_meters", radius);
        try {
            auditEventService.recordSuccessIndependently(EVENT, PERMISSION, "sensitive_operation", operationCode, null, null, payload);
        } catch (RuntimeException ignored) {
            // 留痕失败不得掩盖拒绝结果
        }
    }

    private static void putIfPresent(Map<String, Object> payload, String key, Object value) {
        if (value != null) {
            payload.put(key, value);
        }
    }

    /** 十进制度；没有、解析不了或超出 ±limit 视为未取得定位。 */
    private static Double coordinate(String header, double limit) {
        if (!(RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes)) {
            return null;
        }
        String raw = attributes.getRequest().getHeader(header);
        if (raw == null) {
            return null;
        }
        try {
            double value = Double.parseDouble(raw.trim());
            return Math.abs(value) <= limit ? value : null;
        } catch (NumberFormatException unparsable) {
            return null;
        }
    }
}
