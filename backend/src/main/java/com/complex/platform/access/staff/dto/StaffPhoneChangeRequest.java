package com.complex.platform.access.staff.dto;

// 文件版本：V0.01

/** 第十八批 FJ 段第 852 条：在员工档案里换手机号（登录用的号跟着换），事由必填。 */
public record StaffPhoneChangeRequest(String phone, String reason) {
}
