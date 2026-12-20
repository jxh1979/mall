package com.complex.platform.access.org;
// 文件版本：V0.01

/** M087-A-01（PGM-1.7.1 组织层级）：设置某员工的直接上级；员工的 superiorId 必填且不可清空，最高权限、商户老板及外部账号不设；lineCode 为其所属部门/业务线（可空）。 */
public record OrgSuperiorRequest(
        String idempotencyKey,
        String operatorNote,
        String superiorId,
        String lineCode
) {
}
