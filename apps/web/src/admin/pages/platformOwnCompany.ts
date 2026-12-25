// 文件版本：V0.02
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

// V355：收入流 6 → 9，名称按业务速查表「六业态收入归属」与系统地图「通票收入分账全流程」逐字对齐。
export const REVENUE_STREAM_OPTIONS: [string, string][] = [
  ["all_pass_ticket", "通票收入"],
  ["ticket_service_fee", "门票综合服务费"],
  ["pass_gift_cost", "通票赠送权益预估成本"],
  ["table_dining", "订台低消 / 二次消费 / 额外酒水"],
  ["bar_service_fee", "非散台服务费（包厢 / 卡座）"],
  ["supply_goods", "向商户供货的货款"],
  ["amusement_ticket", "游乐票与游乐核销收入"],
  ["performance_ticket", "演出票"],
  ["venue_rent", "场地租金 / 商业租金"],
];
/** 归产生它的各商户自己、没有单一收款公司的收入（1114-R2）；其余每类都有一家公司。 */
export const PER_MERCHANT_STREAMS = ["table_dining", "bar_service_fee"];

const REVENUE_OWNERS: Record<string, string> = {
  all_pass_ticket: "be_ent_platform", ticket_service_fee: "be_ent_platform", pass_gift_cost: "be_ent_platform",
  amusement_ticket: "be_amusement", performance_ticket: "be_media", supply_goods: "be_central_catering",
};

/** 1244-R1（BSM:1717～1724、752；ENUM:230）：这类收入能不能归这家公司，与后端 RevenueStreamAttributionRepository.requireOwner 同一张对照。 */
export function canOwnRevenue(stream: string, entity: EntityRef): boolean {
  return stream === "venue_rent" ? entity.entityRole === "project_company" : entity.id === REVENUE_OWNERS[stream];
}
