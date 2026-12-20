// 文件版本：V0.01
import { formatBusinessStatus } from "../i18n/statusLabels";
import type { BusinessEntityRow } from "../types";

// 第十八批 DV 段第 722 条 722-R2（规矩 63 列明的五家；JDQ3-01 顶层平台公司不算）：「平台自己的公司」——城市项目公司按角色认，娱乐平台公司、游乐公司、传媒公司、
// 中央餐饮公司按 V354 出厂编号认，与后端 MerchantOperationEntityGate.platformOwnCompany 同一词表。V410 不加角色，其余登记为 management_company 的主体是对方公司。
const DOMAIN_COMPANY_IDS = new Set(["be_ent_platform", "be_amusement", "be_media", "be_central_catering"]);

type EntityRef = Pick<BusinessEntityRow, "id" | "entityRole">;

export function isPlatformOwnCompany(entity: EntityRef): boolean {
  return entity.entityRole === "project_company" || DOMAIN_COMPANY_IDS.has(entity.id);
}

/** 主体角色显示名：对方公司写「对方公司」，不写成「业态主体（管理公司）」（规矩 19「写清楚」，JDV-40）。 */
export function entityRoleLabel(entity: EntityRef): string {
  return entity.entityRole === "management_company" && !isPlatformOwnCompany(entity) ? "对方公司" : formatBusinessStatus(entity.entityRole);
}
