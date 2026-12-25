package com.complex.platform.access;

// 文件版本：V0.01

import java.util.Arrays;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * 第十八批 GU 段 1182-R3（PGM:529「上一级可以在系统中选择「催办不成功，代批」」）：上一级代批一张超时单时的放行，只在调原办理方法那一段对本线程、
 * 本人、这一步的权限码、这张单的项目与商户生效，办完或抛错都清掉；不写授权表，也不碰单次授权。由 {@link AuthorizationService} 几个核验方法来认。
 */
public record EscalatedApprovalPass(String userId, String permission, String projectId, String merchantId) {

    private static final ThreadLocal<EscalatedApprovalPass> CURRENT = new ThreadLocal<>();

    public <T> T during(Supplier<T> action) {
        CURRENT.set(this);
        try {
            return action.get();
        } finally {
            CURRENT.remove();
        }
    }

    /** 本人此刻持着的放行，且要的权限码全在里面；没有则空。不带权限码只问本人有没有持着。 */
    public static Optional<EscalatedApprovalPass> of(String userId, String... permissions) {
        return Optional.ofNullable(CURRENT.get()).filter(pass -> pass.userId.equals(userId)
                && Arrays.stream(permissions).allMatch(pass.permission::equals));
    }
}
