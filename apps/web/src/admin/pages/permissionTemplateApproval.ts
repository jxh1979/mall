// 文件版本：V0.02
// 第十八批 DK 段第 605 条 605-R1（rules-decided 第 36 条：系统事先知道必被拒的，先变灰并写明该走哪条路；PGM:666 五类权限授出前须先审批；
// PGM:287 界面全中文）与第 606 条 606-R1（规矩 55）：权限模板页、员工账号页新建弹窗共用的模板判断。
// 第十八批 EK 段第 684 条 684-R1、684-R2：访问治理工作台的装配角色、员工单独授予，与权限模板页的外审目标同用。
import { permissionCode } from "../adminRoutes";
import type { AuditDataWindowRow, PermissionDefinitionRow, PermissionTemplateRow } from "../types";

const EXTERNAL_AUDIT_TEMPLATE = "tpl_auditor_external";
export const EXTERNAL_AUDIT_ROLE = "role_auditor_external";
/** 查看类权限码（PGM:682 外审只能查看）；口径以后端 AuditDataWindowService.VIEW_ONLY 为准。 */
const VIEW_ONLY = /^.+\.(view|read|export)(_[a-z]+)?$|^partner\.subordinate\.manage$/;

/** 481-R7（481-R1；PGM:709 改了模板按新模板重新判断）：最高权限本人改岗位模板或岗位映射前看到的说明，两处编辑界面同用。 */
export const MASTER_TEMPLATE_EDIT_NOTE = "改动权限后，同岗原来待审批、被驳回的须审批权限会随之生效；只改名称不影响。";

/** 授出的内容：模板、角色，或手填的一组权限码。 */
type GrantContent = { permissionCodes?: string[]; permissions?: string[] };

/** 非最高权限套含须审批权限的模板必被拒（后端 GRANT_REQUIRES_APPROVAL），可走的三条路。 */
export const APPROVAL_ROUTES = "请走定岗（须审批的权限先挂起，再提『岗位高危权限释放』申请），或在授权申请里提『用户职位』『员工单独授予』申请。";

/** 外部审计模板或它的直接复制件（与后端 AuditDataWindowService 的认法一致）。 */
export function isAuditTemplate(template: PermissionTemplateRow | undefined): boolean {
  return template?.id === EXTERNAL_AUDIT_TEMPLATE || template?.sourceTemplateId === EXTERNAL_AUDIT_TEMPLATE;
}

function namesIn(content: GrantContent | undefined, permissions: PermissionDefinitionRow[], matches: (permission: PermissionDefinitionRow) => boolean): string[] {
  const codes = new Set(content?.permissionCodes ?? content?.permissions ?? []);
  return permissions
    .filter((permission) => codes.has(permissionCode(permission)) && matches(permission))
    .map((permission) => permission.permissionName ?? permissionCode(permission));
}

/** 其中须审批的权限，取字典中文名（取不到才用编码）。 */
export function approvalNamesIn(content: GrantContent | undefined, permissions: PermissionDefinitionRow[]): string[] {
  return namesIn(content, permissions, (permission) => Boolean(permission.requiresApproval));
}

/** 其中外审账号不能得的权限（非查看类），取字典中文名。 */
export function editingNamesIn(content: GrantContent | undefined, permissions: PermissionDefinitionRow[]): string[] {
  return namesIn(content, permissions, (permission) => !VIEW_ONLY.test(permissionCode(permission)));
}

/**
 * 684-R1：直接装配角色、员工单独授予事先知道必被拒的原因，空串＝不变灰。先后同后端：外审只能查看、先划时段（这两项是范围要求，最高权限同判）、须审批。
 * windows 为 null＝没读到外审时段，不判外审；没读到权限字典时按权限码的两项判不出，保持点了才提示。
 */
export function directGrantBlock({ content, permissions, windows, userId, auditRole = false, crossProject = false, isMaster, requestType }: {
  content: GrantContent; permissions: PermissionDefinitionRow[]; windows: AuditDataWindowRow[] | null; userId: string;
  auditRole?: boolean; crossProject?: boolean; isMaster: boolean; requestType: string;
}): string {
  const auditWindow = windows?.find((row) => row.userId === userId);
  const editing = auditWindow?.externalAudit ? editingNamesIn(content, permissions) : [];
  if (editing.length) return `外审账号只能查看，不能授以下权限：${editing.join("、")}。`;
  if (auditRole && windows && !auditWindow) return "外审账号须先在员工账号页『划定外审数据时段』。";
  const approval = approvalNamesIn(content, permissions);
  if (isMaster || (!approval.length && !crossProject)) return "";
  return `${approval.length ? `含须审批的权限（${approval.join("、")}）` : "该角色勾了可查看项目"}，须先审批：请到『② 高危授权审批』发起『${requestType}』申请。`;
}
