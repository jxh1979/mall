package com.complex.platform.access;

// 文件版本：V0.02

import com.complex.platform.common.api.ApiException;
import java.time.Instant;

@FunctionalInterface
public interface AccessCredentialProvisioner {
    void provisionCredential(String userId, String password, String status, Instant now);

    /** 只更新状态，不重置密码、锁定计数或密码变更时间。 */
    default void changeStatus(String userId, String status, Instant now) {
        throw new UnsupportedOperationException("凭证提供方未实现状态同步");
    }

    /** 核对该账号当前密码。 */
    default boolean matches(String userId, String password) {
        throw new UnsupportedOperationException("凭证提供方未实现密码核对");
    }

    /** 第十八批 FJ 段第 852 条：开户与改密同一口径，不少于 8 位。 */
    static void requirePasswordLength(String password) {
        if (password.length() < 8) {
            throw ApiException.badRequest("VALIDATION_FAILED", "密码不能少于 8 位");
        }
    }

    static AccessCredentialProvisioner noop() {
        return (userId, password, status, now) -> { };
    }
}
