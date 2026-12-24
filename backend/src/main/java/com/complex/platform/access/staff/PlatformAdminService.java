package com.complex.platform.access.staff;

// 文件版本：V0.01

import com.complex.platform.access.AccessActor;
import com.complex.platform.access.AccessCredentialProvisioner;
import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.AccessUser;
import com.complex.platform.access.AuditDataWindowService;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.access.PermissionDefinition;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.Strings;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import com.complex.platform.governance.review.SupervisorReviewRepository;
import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 第 1103 条（BSM:588 平台管理员人数上限后台可配；PGM:581 停岗离职撤业务权限）：平台管理员由最高权限本人从在职员工里设，人数不超过上限；
 * 停用、停岗、离职都把身份收回。三个写口都先核最高权限本人，再进幂等。
 */
@Service
public class PlatformAdminService {

    private static final String LIMIT_KEY = "platform_admin_limit";
    private static final String PLATFORM_ADMIN = "platform_admin";
    private static final String ADMIN_ROLE = "role_platform_admin";
    static final String PERMISSION = "auth.master";

    private final AccessRepository access;
    private final JdbcStaffRepository staff;
    private final SupervisorReviewRepository superiors;
    private final AuditDataWindowService auditDataWindows;
    private final AuthorizationService authorization;
    private final SessionIssuer sessions;
    private final AccessCredentialProvisioner credentials;
    private final IdempotencyService idempotency;
    private final AuditEventService audit;
    private final JdbcTemplate jdbc;

    public PlatformAdminService(AccessRepository access, JdbcStaffRepository staff, SupervisorReviewRepository superiors,
            AuditDataWindowService auditDataWindows, AuthorizationService authorization, SessionIssuer sessions,
            ObjectProvider<AccessCredentialProvisioner> credentials, IdempotencyService idempotency, AuditEventService audit, JdbcTemplate jdbc) {
        this.access = access;
        this.staff = staff;
        this.superiors = superiors;
        this.auditDataWindows = auditDataWindows;
        this.authorization = authorization;
        this.sessions = sessions;
        this.credentials = credentials.getIfAvailable(AccessCredentialProvisioner::noop);
        this.idempotency = idempotency;
        this.audit = audit;
        this.jdbc = jdbc;
    }

    public record LimitRequest(String idempotencyKey, Integer limitValue, Integer minValue, Integer maxValue, String reason) {}

    public record ChangeRequest(String idempotencyKey, String reason) {}

    public record Admin(String userId, String username, String displayName, boolean hasStaffProfile) {}

    /** 上限没填时三个数为空。 */
    public record View(Integer limitValue, Integer minValue, Integer maxValue, int activeCount, List<Admin> items) {}

    public record HeldPermission(String permissionCode, String permissionName) {}

    /** remainingHighRiskPermissions 只有停用时给：收回身份后他仍持有的高危权限。 */
    public record Change(String userId, String accountType, String status, int activeCount,
            @JsonInclude(JsonInclude.Include.NON_NULL) List<HeldPermission> remainingHighRiskPermissions) {}

    public View view() {
        requireMaster();
        StaffNumericSetting limit = limit().orElse(null);
        List<Admin> items = jdbc.queryForList(
                "SELECT id, username FROM access_users WHERE account_type = 'platform_admin' AND status = 'active' ORDER BY created_at, id").stream()
                .map(row -> {
                    Optional<StaffProfileRecord> profile = staff.findProfileByUserId((String) row.get("id"));
                    return new Admin((String) row.get("id"), (String) row.get("username"), profile.map(StaffProfileRecord::name).orElse(null),
                            profile.isPresent());
                }).toList();
        return new View(limit == null ? null : limit.value(), limit == null ? null : limit.minValue(), limit == null ? null : limit.maxValue(),
                items.size(), items);
    }

    /** 可以改到比现有人数少，只是不能再新增。 */
    public View saveLimit(LimitRequest request) {
        AccessActor master = requireMaster();
        String reason = requireReason(request.reason());
        if (request.limitValue() == null || request.minValue() == null || request.maxValue() == null || request.minValue() < 1
                || request.minValue() > request.limitValue() || request.limitValue() > request.maxValue()) {
            throw ApiException.badRequest("VALIDATION_FAILED", "人数上限、下限、最大值都要填，且下限不小于 1、上限在下限和最大值之间");
        }
        idempotency.execute("platformAdminLimit", request.idempotencyKey(), request, () -> {
            access.lockGrantAuthorizationFacts();
            Map<String, Object> trace = new LinkedHashMap<>();
            limit().ifPresent(before -> trace.putAll(Map.of("limit_value_before", before.value(), "min_value_before", before.minValue(),
                    "max_value_before", before.maxValue())));
            StaffNumericSetting after = new StaffNumericSetting(request.limitValue(), request.minValue(), request.maxValue());
            staff.saveNumericSetting(LIMIT_KEY, "global", after, master.id());
            trace.putAll(Map.of("limit_value", after.value(), "min_value", after.minValue(), "max_value", after.maxValue(),
                    "active_count", activeCount(), "reason", reason));
            audit.recordSuccess("access.platform_admin.limit_updated", PERMISSION, "staff_policy", LIMIT_KEY, null, request.idempotencyKey(), trace);
            return after;
        }, StaffNumericSetting.class);
        return view();
    }

    /** 1103-R2：把已注册的在职员工升为平台管理员，不新建账号；岗位、上级、档案、登录名和密码都不动。 */
    public Change appoint(String userId, ChangeRequest request) {
        requireMaster();
        String reason = requireReason(request.reason());
        return idempotency.execute("platformAdminAppoint:" + userId, request.idempotencyKey(), request, () -> {
            requireEligible(lock(userId));
            StaffNumericSetting limit = limit().orElseThrow(() ->
                    ApiException.conflict("PLATFORM_ADMIN_LIMIT_NOT_CONFIGURED", "还没填平台管理员人数上限，先填上限再设"));
            int count = activeCount();
            if (count >= limit.value()) {
                throw ApiException.conflict("PLATFORM_ADMIN_LIMIT_REACHED",
                        "平台管理员现有 " + count + " 人，上限 " + limit.value() + " 人，不能再设；先停用一名或调高上限");
            }
            List<PermissionDefinition> held = authorization.highRiskGrants(userId);
            if (!held.isEmpty()) {
                throw ApiException.conflict("PLATFORM_ADMIN_HIGH_RISK_HELD", "他还持有这些权限："
                        + held.stream().map(PermissionDefinition::permissionName).collect(Collectors.joining("、"))
                        + "。升任后会在全部综合体生效，先撤掉这些权限，设好后需要的再逐项单独授予");
            }
            setAccountType(userId, PLATFORM_ADMIN);
            access.assignUserRole(userId, ADMIN_ROLE);
            return changed("access.platform_admin.appointed", userId, request.idempotencyKey(), reason, null);
        }, Change.class);
    }

    /** 1103-R2：员工出身的变回普通员工，部署时建的那种没有档案的停用账号；还留着的高危权限列给最高权限本人决定撤不撤。 */
    public Change disable(String userId, ChangeRequest request) {
        requireMaster();
        String reason = requireReason(request.reason());
        return idempotency.execute("platformAdminDisable:" + userId, request.idempotencyKey(), request, () -> {
            AccessUser target = lock(userId);
            if (!PLATFORM_ADMIN.equals(target.accountType()) || !"active".equals(target.status())) {
                throw notEligible("该账号不是在用的平台管理员");
            }
            if (staff.findProfileByUserId(userId).isEmpty()) {
                jdbc.update("UPDATE access_users SET status = 'disabled' WHERE id = ?", userId);
                credentials.changeStatus(userId, "disabled", Instant.now());
                return changed("access.platform_admin.disabled", userId, request.idempotencyKey(), reason, List.of());
            }
            setAccountType(userId, "staff");
            access.unassignUserRole(userId, ADMIN_ROLE);
            return changed("access.platform_admin.disabled", userId, request.idempotencyKey(), reason, authorization.highRiskGrants(userId).stream()
                    .map(permission -> new HeldPermission(permission.permissionCode(), permission.permissionName())).toList());
        }, Change.class);
    }

    /** 1103-R3：停岗、离职的人事单生效时调用，依据是已批准的人事单，不核最高权限；调用方已锁员工行并撤了全部角色，随后撤会话。 */
    void revokeOnEmploymentStop(String userId, String reviewId) {
        if (access.findUserById(userId).filter(user -> PLATFORM_ADMIN.equals(user.accountType())).isEmpty()) {
            return;
        }
        setAccountType(userId, "staff");
        audit.recordSuccess("access.platform_admin.revoked_on_employment_stop", "staff.profile.review", "access_user", userId, null, null,
                Map.of("review_id", reviewId, "active_count", activeCount()));
    }

    private void requireEligible(AccessUser target) {
        if (PLATFORM_ADMIN.equals(target.accountType())) {
            throw notEligible("该账号已经是平台管理员");
        }
        if (!"staff".equals(target.accountType())) {
            throw notEligible("只能从本公司员工里设平台管理员，外部账号不行");
        }
        if (!"active".equals(target.status())) {
            throw notEligible("该账号已停用");
        }
        if (target.merchantId() != null && !target.merchantId().isBlank()) {
            throw notEligible("商户员工不能设为平台管理员");
        }
        StaffProfileRecord profile = staff.findProfileByUserId(target.id()).filter(found -> "approved".equals(found.registrationStatus()))
                .orElseThrow(() -> notEligible("员工档案还没审核通过"));
        if (!Set.of("employed", "trial").contains(String.valueOf(profile.employmentStatus()))) {
            throw notEligible("只有在职或试岗的员工能设为平台管理员");
        }
        if (superiors.findAssignedSuperior(target.id()).isEmpty()) {
            throw notEligible("他还没有直接上级，先定好直接上级");
        }
        // PGM:682：外审的数据时段只限普通员工账号，升任会让他看到时段外的数据
        if (auditDataWindows.resolve(new AccessActor(target.id(), target.username(), target.accountType(), target.organizationId(),
                target.merchantId(), target.status())).isPresent()) {
            throw notEligible("外审人员不能设为平台管理员");
        }
    }

    private Change changed(String event, String userId, String idempotencyKey, String reason, List<HeldPermission> remaining) {
        int revoked = sessions.revokeUserSessions(userId);
        AccessUser after = access.findUserById(userId).orElseThrow();
        Change change = new Change(userId, after.accountType(), after.status(), activeCount(), remaining);
        Map<String, Object> trace = new LinkedHashMap<>(Map.of("account_type", after.accountType(), "status", after.status(),
                "active_count", change.activeCount(), "sessions_revoked", revoked, "reason", reason));
        if (remaining != null) {
            trace.put("remaining_high_risk_permissions", remaining.stream().map(HeldPermission::permissionCode).toList());
        }
        audit.recordSuccess(event, PERMISSION, "access_user", userId, null, idempotencyKey, trace);
        return change;
    }

    /** 授权事实锁自斥：两笔「设为」排队，后一笔按前一笔提交后的人数判。 */
    private AccessUser lock(String userId) {
        access.lockGrantAuthorizationFacts();
        access.lockAccessUsers(List.of(userId));
        return access.findUserById(userId).orElseThrow(() -> ApiException.notFound("USER_NOT_FOUND", "账号不存在"));
    }

    private void setAccountType(String userId, String accountType) {
        jdbc.update("UPDATE access_users SET account_type = ? WHERE id = ?", accountType, userId);
    }

    private Optional<StaffNumericSetting> limit() {
        return jdbc.query("SELECT numeric_value, min_value, max_value FROM staff_policy_settings WHERE policy_key = ? AND scope_id = 'global'",
                (rs, n) -> new StaffNumericSetting(rs.getInt(1), rs.getInt(2), rs.getInt(3)), LIMIT_KEY).stream().findFirst();
    }

    private int activeCount() {
        return jdbc.queryForObject("SELECT count(*) FROM access_users WHERE account_type = 'platform_admin' AND status = 'active'", Integer.class);
    }

    private AccessActor requireMaster() {
        AccessActor actor = authorization.currentActor();
        if (!authorization.isMasterAuthority(actor)) {
            throw ApiException.forbidden("MASTER_AUTHORITY_REQUIRED", "只有最高权限本人可以办理");
        }
        return actor;
    }

    private static String requireReason(String reason) {
        String text = Strings.trimToNull(reason);
        if (text == null) {
            throw ApiException.badRequest("VALIDATION_FAILED", "必须填写缘由");
        }
        return text;
    }

    private static ApiException notEligible(String message) {
        return ApiException.conflict("PLATFORM_ADMIN_NOT_ELIGIBLE", message);
    }
}
