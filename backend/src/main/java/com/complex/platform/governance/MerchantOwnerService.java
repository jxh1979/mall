package com.complex.platform.governance;

// 文件版本：V0.01

import static com.complex.platform.common.Strings.requireText;

import com.complex.platform.access.AccessRepository;
import com.complex.platform.access.AccessUser;
import com.complex.platform.access.AuthorizationService;
import com.complex.platform.common.api.ApiException;
import com.complex.platform.evidence.AuditedOperation;
import com.complex.platform.evidence.AuditedOperationExecutor;
import java.time.Instant;
import java.util.Map;
import java.util.Set;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class MerchantOwnerService {
    public record OwnerRequest(String idempotencyKey, String ownerUserId) {}
    public record MerchantOwnerResult(String merchantId, String ownerUserId) {}

    private static final String MANAGE = "merchant.profile.manage";
    private static final String ASSIGN = "access.role.assign";
    private static final Set<String> TYPES = Set.of("staff", "merchant", "merchant_admin", "supervisor", "sales");
    private final JdbcTemplate jdbc;
    private final AuthorizationService auth;
    private final AccessRepository users;
    private final PlatformRepository merchants;
    private final PlatformService platform;
    private final MerchantOwnerAccounts owners;
    private final AuditedOperationExecutor operations;

    public MerchantOwnerService(JdbcTemplate jdbc, AuthorizationService auth, AccessRepository users,
                                PlatformRepository merchants, PlatformService platform, MerchantOwnerAccounts owners,
                                AuditedOperationExecutor operations) {
        this.jdbc = jdbc;
        this.auth = auth;
        this.users = users;
        this.merchants = merchants;
        this.platform = platform;
        this.owners = owners;
        this.operations = operations;
    }

    @Transactional
    public MerchantOwnerResult setMerchantOwner(String merchantId, OwnerRequest request) {
        auth.requirePlatformScope();
        auth.requirePermission(MANAGE);
        auth.requirePermission(ASSIGN);
        String id = requireText(merchantId, "merchant_id");
        String ownerId = requireText(request.ownerUserId(), "owner_user_id");
        var actor = auth.currentActor();
        var reach = auth.projectReach(actor, ASSIGN);
        users.lockGrantAuthorizationFacts();
        merchants.lockMerchant(id);
        MerchantRecord merchant = platform.requireMerchant(id, MANAGE);
        AccessUser owner = users.findUserById(ownerId).orElseThrow(MerchantOwnerService::invalidAccount);
        if (!auth.canReachUser(reach, owner)) {
            throw ApiException.forbidden("CROSS_ORG_FORBIDDEN", "账号不在可配置的组织范围内");
        }
        if (!id.equals(owner.merchantId()) || !"active".equals(owner.status()) || !TYPES.contains(owner.accountType())) {
            throw invalidAccount();
        }
        return operations.executeWrite("setMerchantOwner:" + id, request.idempotencyKey(), request, MerchantOwnerResult.class,
                AuditedOperation.of("merchant.updated", "merchant.update_failed", MANAGE, "merchant"),
                () -> {
                    if (merchant.archivedAt() != null || !"none".equals(merchant.deleteStatus())) {
                        throw ApiException.badRequest("MERCHANT_ARCHIVED", "已存档或待删除的商户不能指定老板账号");
                    }
                    if ("bar".equals(merchant.merchantType()) && owners.principal(id, Instant.now()).isPresent()) {
                        throw ApiException.conflict("MERCHANT_OWNER_FROM_PLAN", "该酒吧按生效分红方案的主理人认定，不能在商户档案中覆盖");
                    }
                    jdbc.update("UPDATE merchants SET owner_user_id = ?, updated_at = now() WHERE id = ?", ownerId, id);
                    return new MerchantOwnerResult(id, ownerId);
                }, ignored -> id, Map.of("owner_user_id", ownerId));
    }

    private static ApiException invalidAccount() {
        return ApiException.badRequest("MERCHANT_OWNER_INVALID", "请选择本商户的有效账号");
    }
}
