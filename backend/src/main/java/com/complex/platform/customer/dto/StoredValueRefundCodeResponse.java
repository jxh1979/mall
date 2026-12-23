package com.complex.platform.customer.dto;

// 文件版本：V0.01

import java.time.Instant;

/** 637-R1（BSM:585）客人出示的动态退卡码：明文只在本响应出现，过期即废。 */
public record StoredValueRefundCodeResponse(String accountId, String code, Instant expiresAt, int refreshIntervalSeconds) {
}
