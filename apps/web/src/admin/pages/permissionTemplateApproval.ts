// 文件版本：V0.01
// 第十八批 DK 段第 605 条 605-R1（rules-decided 第 36 条：系统事先知道必被拒的，先变灰并写明该走哪条路；PGM:666 五类权限授出前须先审批；
// PGM:287 界面全中文）与第 606 条 606-R1（规矩 55）：权限模板页、员工账号页新建弹窗共用的模板判断。
import { permissionCode } from "../adminRoutes";
import type { PermissionDefinitionRow, PermissionTemplateRow } from "../types";

const EXTERNAL_AUDIT_TEMPLATE = "tpl_auditor_external";

/** 非最高权限套含须审批权限的模板必被拒（后端 GRANT_REQUIRES_APPROVAL），可走的三条路。 */
export const APPROVAL_ROUTES = "请走定岗（须审批的权限先挂起，再提『岗位高危权限释放』申请），或在授权申请里提『用户职位』『员工单独授予』申请。";

/** 外部审计模板或它的直接复制件（与后端 AuditDataWindowService 的认法一致）。 */
export function isAuditTemplate(template: PermissionTemplateRow | undefined): boolean {
  return template?.id === EXTERNAL_AUDIT_TEMPLATE || template?.sourceTemplateId === EXTERNAL_AUDIT_TEMPLATE;
}

/** 模板里须审批的权限，取字典中文名（取不到才用编码）。 */
export function approvalNamesIn(template: PermissionTemplateRow | undefined, permissions: PermissionDefinitionRow[]): string[] {
  const codes = new Set(template?.permissionCodes ?? template?.permissions ?? []);
  return permissions
    .filter((permission) => permission.requiresApproval && codes.has(permissionCode(permission)))
    .map((permission) => permission.permissionName ?? permissionCode(permission));
}
