package com.complex.platform.access;

// 文件版本：V0.02

import com.complex.platform.access.AuthorizationService.ProjectReach;
import com.complex.platform.access.dto.AuditDataWindowRequest;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.common.api.PageResponse;
import com.complex.platform.common.idempotency.IdempotencyService;
import com.complex.platform.evidence.AuditEventService;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * 第十八批 BX 段第 372 条（PGM:682「外部审计/监管只能查看划定的范围与时间段」；第十八批裁决 77「开外审权限必须划定数据起止日期，各清单、明细、导出
 * 只看得到这段时间发生的记录；没有发生日期的资料照常显示」）：外审数据时段的划定、查看、取值与开外审权限前的「先划定」闸。
 * 外部人员账号（outsourced_vendor）与员工账号（staff）能划定。外部人员账号有时段即受限；第十八批 DK 段第 613 条 613-R1（判-3 选②「全部加时段」）：
 * 员工账号有时段且挂着外审标记（外部审计角色、模板或岗位）期间受限，摘掉即恢复。平台管理员、最高权限、商户、客人不查库、不受限。
 */
@Service
public class AuditDataWindowService {

    static final String EXTERNAL_AUDIT_TEMPLATE = "tpl_auditor_external";

    private final NamedParameterJdbcTemplate jdbc;
    private final AuthorizationService authorization;
    private final AccessRepository access;
    private final AuditEventService audit;
    private final IdempotencyService idempotency;

    public AuditDataWindowService(NamedParameterJdbcTemplate jdbc, AuthorizationService authorization, AccessRepository access,
            AuditEventService audit, IdempotencyService idempotency) {
        this.jdbc = jdbc;
        this.authorization = authorization;
        this.access = access;
        this.audit = audit;
        this.idempotency = idempotency;
    }

    /** 该账号的外审数据时段：外部人员账号有行返回该时段；员工账号有行且挂着外审标记才返回（613-R1）；其余账号类型不查库，空。 */
    public Optional<AuditDataWindow> resolve(AccessActor actor) {
        if (authorization.isOutsourcedVendor(actor)) {
            return find(actor.id());
        }
        // ponytail: 员工每次请求多一次主键查询，有时段行才再查外审标记；员工请求量成负担时改成登录时算好放会话。
        return "staff".equals(actor.accountType()) ? find(actor.id()).filter(window -> marks(actor.id())) : Optional.empty();
    }

    /** 本请求登录人的时段；未登录、匿名、认不出的主体即空。 */
    Optional<AuditDataWindow> currentWindow() {
        AccessActor actor;
        try {
            actor = authorization.currentActor();
        } catch (ApiException notSignedIn) {
            return Optional.empty();
        }
        return resolve(actor);
    }

    /** setAuditDataWindow：划定或改划（access.user.manage）；改动前后值记进留痕 access.audit_data_window.set。 */
    public AuditDataWindowRecord set(String userId, AuditDataWindowRequest request) {
        // 18DK 控制席判定改动 5（工程规矩「范围闸放在幂等之前」）：跨组织范围闸先于幂等判，同一请求编号重放不绕过它
        AccessActor actor = authorization.currentActor();
        AccessUser target = access.findUserById(userId)
                .orElseThrow(() -> ApiException.notFound("USER_NOT_FOUND", "账号不存在：" + userId));
        if (!authorization.canReachUser(actor, target, "access.user.manage")) {
            throw ApiException.forbidden("CROSS_ORG_FORBIDDEN", "不能操作其他组织的用户");
        }
        return idempotency.execute("setAuditDataWindow:" + userId, request.idempotencyKey(), request, () -> {
            LocalDate from = request.dataFrom();
            LocalDate to = request.dataTo();
            if (from == null || to == null) {
                throw ApiException.badRequest("VALIDATION_FAILED", "必须划定数据起止日期");
            }
            if (from.isAfter(to)) {
                throw ApiException.badRequest("VALIDATION_FAILED", "数据起始日期不能晚于截止日期");
            }
            // 613-R1：员工挂外审角色、模板或岗位前先要时段，所以员工账号也能划；商户等其余账号仍不能
            if (!"outsourced_vendor".equals(target.accountType()) && !"staff".equals(target.accountType())) {
                throw ApiException.conflict("AUDIT_DATA_WINDOW_TARGET_INVALID", "只能给外部人员账号或员工账号划定数据时段");
            }
            Optional<AuditDataWindow> before = find(userId);
            jdbc.update("""
                    INSERT INTO audit_data_windows (user_id, data_from, data_to) VALUES (:user_id, :data_from, :data_to)
                    ON CONFLICT (user_id) DO UPDATE SET data_from = EXCLUDED.data_from, data_to = EXCLUDED.data_to
                    """, Map.of("user_id", userId, "data_from", from, "data_to", to));
            audit.recordSuccess("access.audit_data_window.set", "access.user.manage", "access_user", userId, null,
                    request.idempotencyKey(), Map.of(
                            "data_from", from.toString(),
                            "data_to", to.toString(),
                            "data_from_before", before.map(window -> window.from().toString()).orElse(""),
                            "data_to_before", before.map(window -> window.to().toString()).orElse("")));
            return new AuditDataWindowRecord(userId, from, to);
        }, AuditDataWindowRecord.class);
    }

    /** listAuditDataWindows：范围同员工账号列表（AccessService.listAccessUsers）。 */
    public PageResponse<AuditDataWindowRecord> list() {
        AccessActor actor = authorization.currentActor();
        List<AuditDataWindowRecord> rows = jdbc.query(
                "SELECT user_id, data_from, data_to FROM audit_data_windows ORDER BY user_id", Map.of(),
                (rs, n) -> new AuditDataWindowRecord(rs.getString("user_id"), rs.getObject("data_from", LocalDate.class),
                        rs.getObject("data_to", LocalDate.class)));
        if (!authorization.isPlatformAdmin(actor)) {
            String merchant = actor.merchantId() == null || actor.merchantId().isBlank() ? null : actor.merchantId();
            ProjectReach reach = merchant != null ? null : authorization.projectReach(actor, "access.user.view");
            // ponytail: 时段行只有外审账号那几行，逐行取账号判范围；行多到上千再改成联表下推。
            rows = rows.stream().filter(row -> access.findUserById(row.userId())
                            .map(user -> merchant != null ? merchant.equals(user.merchantId()) : authorization.canReachUser(reach, user))
                            .orElse(false))
                    .toList();
        }
        audit.recordSuccess("access.audit_data_window.viewed", "access.user.view", "access_user", "all", null, null,
                Map.of("count", rows.size()));
        return new PageResponse<>(rows, 1, rows.size(), rows.size());
    }

    /**
     * 372-R2（第十八批裁决 77「开外审权限必须划定数据起止日期」）：套外部审计模板（含其直接复制件）、定外部审计岗位，或给带外审标记的账号
     * 直接发临时授权、提临时权限申请之前，目标账号须已划定时段；缺的逐个列用户名后 409 AUDIT_DATA_WINDOW_REQUIRED。
     * 第十八批 DK 段第 604 条 604-R1：员工单独授予（直接授出与授权申请建单）同判。
     */
    public void requireBeforeGrant(PermissionTemplate template, List<AccessUser> targets) {
        require(auditTemplate(template), targets);
    }

    /**
     * 604-R1（第十八批裁决 77；判-3「全部加时段」）：直接装配角色、角色申请建单、定岗一族——授出的是外部审计角色，或映射模板是外部审计模板
     * （含直接复制件），或目标已带外审标记时，目标须已划定时段。
     */
    public void requireBeforeRoleGrant(RoleRecord role, PermissionTemplate template, AccessUser target) {
        require("role_auditor_external".equals(role.id()) || auditTemplate(template), List.of(target));
    }

    /** 18DK 控制席判定改动 3（第十八批裁决 77）：把账号绑进外部审计类机构即带上外审标记，绑之前该账号须已划定时段。 */
    public void requireBeforeAuditOrgBind(String userId) {
        access.findUserById(userId).ifPresent(user -> require(true, List.of(user)));
    }

    private static boolean auditTemplate(PermissionTemplate template) {
        return template != null
                && (EXTERNAL_AUDIT_TEMPLATE.equals(template.id()) || EXTERNAL_AUDIT_TEMPLATE.equals(template.sourceTemplateId()));
    }

    private void require(boolean auditGrant, List<AccessUser> targets) {
        List<String> missing = targets.stream()
                .filter(target -> (auditGrant || marks(target.id())) && find(target.id()).isEmpty())
                .map(AccessUser::username)
                .toList();
        if (!missing.isEmpty()) {
            throw ApiException.conflict("AUDIT_DATA_WINDOW_REQUIRED",
                    "给外部审计账号开查看权限前，须先划定其可查看数据的起止日期：" + String.join("、", missing));
        }
    }

    /**
     * 外审标记：归属外部审计类外部机构，或装配了外部审计角色（含岗位派生，岗位行的派生角色），或套用了外部审计模板（含直接复制件；岗位派生的
     * 模板套用也记在套用表）。613-R1：模板一支与有效权限同口径，套用与模板都启用中才算。
     */
    private boolean marks(String userId) {
        return Boolean.TRUE.equals(jdbc.queryForObject("""
                SELECT EXISTS (SELECT 1 FROM access_users u JOIN external_partner_orgs o ON o.id = u.partner_org_id
                                WHERE u.id = :id AND o.org_category = 'external_audit')
                    OR EXISTS (SELECT 1 FROM user_roles WHERE user_id = :id AND role_id = 'role_auditor_external')
                    OR EXISTS (SELECT 1 FROM user_position_assignments WHERE user_id = :id AND assigned_role_id = 'role_auditor_external')
                    OR EXISTS (SELECT 1 FROM permission_template_applications p
                                 JOIN permission_templates t ON t.id = p.template_id AND t.status = 'active'
                                WHERE p.target_type = 'user' AND p.target_id = :id AND p.status = 'active'
                                  AND 'tpl_auditor_external' IN (t.id, t.source_template_id))
                """, Map.of("id", userId), Boolean.class));
    }

    private Optional<AuditDataWindow> find(String userId) {
        return jdbc.query("SELECT data_from, data_to FROM audit_data_windows WHERE user_id = :id", Map.of("id", userId),
                (rs, n) -> new AuditDataWindow(rs.getObject("data_from", LocalDate.class), rs.getObject("data_to", LocalDate.class)))
                .stream().findFirst();
    }
}
