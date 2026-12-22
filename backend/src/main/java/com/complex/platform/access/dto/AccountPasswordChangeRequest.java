package com.complex.platform.access.dto;

// 文件版本：V0.01

/** 第十八批 FJ 段第 852 条：本人改密。 */
public record AccountPasswordChangeRequest(String idempotencyKey, String oldPassword, String newPassword) {
}
