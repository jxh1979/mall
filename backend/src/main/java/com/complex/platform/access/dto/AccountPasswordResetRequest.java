package com.complex.platform.access.dto;

// 文件版本：V0.01

/** 第十八批 FJ 段第 852 条：管理员重置密码。 */
public record AccountPasswordResetRequest(String idempotencyKey, String newPassword) {
}
