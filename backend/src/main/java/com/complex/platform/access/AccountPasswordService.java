package com.complex.platform.access;

// 文件版本：V0.01

import com.complex.platform.access.AuthorizationService.ProjectReach;
import com.complex.platform.access.dto.AccountPasswordChangeRequest;
import com.complex.platform.access.dto.AccountPasswordResetRequest;
import com.complex.platform.auth.SessionIssuer;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditEventService;
import java.time.Instant;
import java.util.Map;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

/** 第十八批 FJ 段第 852 条：本人改密与管理员重置，都走开户同一个凭证写入，改完撤销该账号全部会话；留痕不写密码。 */
@Service
public class AccountPasswordService {

    private final AccessRepository access;
    private final AuthorizationService authorization;
    private final AccessCredentialProvisioner credentials;
    private final SessionIssuer sessions;
    private final AuditEventService audit;

    public AccountPasswordService(AccessRepository access, AuthorizationService authorization,
            ObjectProvider<AccessCredentialProvisioner> credentials, SessionIssuer sessions, AuditEventService audit) {
        this.access = access;
        this.authorization = authorization;
        this.credentials = credentials.getIfAvailable(AccessCredentialProvisioner::noop);
        this.sessions = sessions;
        this.audit = audit;
    }

    @Transactional
    public void changeOwn(AccountPasswordChangeRequest request) {
        AccessActor actor = authorization.currentActor();
        if (!credentials.matches(actor.id(), request.oldPassword())) {
            // 不用 401：前端会把它当登录过期去续期重发
            throw ApiException.badRequest("OLD_PASSWORD_INCORRECT", "原密码不正确");
        }
        replace(actor.id(), actor.status(), request.newPassword(), "access.user.password_changed", "auth.password.change", request.idempotencyKey());
    }

    @Transactional
    public void reset(String userId, AccountPasswordResetRequest request) {
        AccessActor actor = authorization.currentActor();
        AccessUser target = access.findUserById(userId)
                .orElseThrow(() -> ApiException.notFound("USER_NOT_FOUND", "账号不存在：" + userId));
        ProjectReach reach = authorization.projectReach(actor, "access.user.manage");
        if (!authorization.canReachUser(reach, target)) {
            throw ApiException.forbidden("CROSS_ORG_FORBIDDEN", "不能操作其他组织的用户");
        }
        if (!reach.platformAdmin()) {
            if (actor.merchantId() != null && !actor.merchantId().isBlank() && !actor.merchantId().equals(target.merchantId())) {
                throw ApiException.forbidden("CROSS_MERCHANT_FORBIDDEN", "不能操作其他商户的用户");
            }
            // 设了密码就能以该账号登录，不许借重置拿到平台管理员身份
            if ("platform_admin".equals(target.accountType())) {
                throw ApiException.forbidden("PLATFORM_ADMIN_REQUIRED", "平台管理员账号的密码只能由平台管理员或最高权限重置");
            }
        }
        if (SessionIssuer.MASTER_USER_ID.equals(target.id())) {
            throw ApiException.forbidden("MASTER_AUTHORITY_PASSWORD_FORBIDDEN", "最高权限凭授权 U 盘登录，不设密码");
        }
        replace(target.id(), target.status(), request.newPassword(), "access.user.password_reset", "access.user.manage", request.idempotencyKey());
    }

    private void replace(String userId, String status, String password, String event, String permission, String idempotencyKey) {
        credentials.provisionCredential(userId, password, status, Instant.now());
        audit.recordSuccess(event, permission, "access_user", userId, null, idempotencyKey,
                Map.of("sessions_revoked", sessions.revokeUserSessions(userId)));
    }
}
