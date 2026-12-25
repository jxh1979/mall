// 文件版本：V0.03
import React from "react";
import type { AdminApiClient } from "../types";

// 第十八批 DL 段 JDL-24（规矩 36 同类推出：系统事先知道必被拒的先变灰并写明该走哪条路；第 615 条、规矩 57、118）：GET /api/v1/ticketing/pricing-scope
//   （getTicketPricingScope，ticket.product.view，只读；adminClient 已 snake→camel）回当前账号能给哪些酒吧的单一酒吧门票定价，与后端定价闸同一判断。
//   票务策略页、动态定价页、已存档内容页据此把单一酒吧门票定不了价的写按钮预先变灰并写明谁能办；通票只对商户账号变灰（688-R1），读不到时保持现状（点了由后端拒）。
// 第十八批 EN 段 581-R2：merchantId 为本人所属商户（派驻期内为派驻商户），projects 为建票可选的综合体及各综合体里经营的酒吧。
export type TicketProjectOption = { projectId: string; projectName: string; barIds: string[] };
export type TicketPricingScope = { allBars: boolean; barIds: string[]; merchantId?: string | null; projects?: TicketProjectOption[] };

const HINT = "单一酒吧门票的票价由本店老板改：有主理人的是主理人，租赁的是承租老板，自营的是指定的门店负责人；租赁店以外，娱乐平台公司也可以改";
const BAR_HINT = "单一酒吧门票由本店办理；租赁店以外，娱乐平台公司也可以办理";
const MERCHANT_HINT = "商户账号只能办理本店的单一酒吧门票；通票由娱乐平台公司等主管公司办理";

/** 读不到（无权、失败、形状不对）回 null。 */
export async function loadTicketPricingScope(api: AdminApiClient): Promise<TicketPricingScope | null> {
  const scope = await api.get<TicketPricingScope | null>("/api/v1/ticketing/pricing-scope").catch(() => null);
  return scope && typeof scope.allBars === "boolean" && Array.isArray(scope.barIds) ? scope : null;
}

/** 通票（barId 空）与读不到范围时算能定价。 */
export function canPriceBar(scope: TicketPricingScope | null, barId: string | null | undefined): boolean {
  return !barId || !scope || scope.allBars || scope.barIds.includes(barId);
}

export type TicketGate = { disabled: boolean; disabledHint?: string };

/**
 * 688-R1（ENUM:32；规矩 36）：商户账号（含派驻期内人员）办通票或别店票时灰并写明谁能办；barId 为 undefined（没选票种、票种不在清单里）时不判。
 * 1215-R3：没有商户号的人对单店票的办理权与定价权是同一个范围（租赁店娱乐平台公司都不能办），定不了价的同样灰。
 */
export function merchantTicketGate(scope: TicketPricingScope | null, barId: string | null | undefined, busy = false): TicketGate {
  if (scope?.merchantId) return barId !== undefined && barId !== scope.merchantId ? { disabled: true, disabledHint: MERCHANT_HINT } : { disabled: busy };
  return canPriceBar(scope, barId) ? { disabled: busy } : { disabled: true, disabledHint: BAR_HINT };
}

/** 688-R1：配价、配组合的票种下拉，商户账号只列本店票。 */
export function ownTickets<T extends { barId?: string | null }>(scope: TicketPricingScope | null, tickets: T[]): T[] {
  return scope?.merchantId ? tickets.filter((ticket) => ticket.barId === scope.merchantId) : tickets;
}

/** 给按钮的 disabled 与 disabledHint：定不了价时灰并写明谁能办；busy 是按钮原有的业务态禁用。 */
export function pricingGate(scope: TicketPricingScope | null, barId: string | null | undefined, busy = false): TicketGate {
  const gate = merchantTicketGate(scope, barId, busy);
  return gate.disabledHint === MERCHANT_HINT || canPriceBar(scope, barId) ? gate : { disabled: true, disabledHint: HINT };
}

/** 581-R2：建票可选的综合体；选了酒吧的只列该酒吧经营的。 */
export function projectOptions(scope: TicketPricingScope | null, barId: string): TicketProjectOption[] {
  return (scope?.projects ?? []).filter((project) => !barId || project.barIds.includes(barId));
}

/** 581-R2：可选两个以上而没选时的提示（提交灰）。 */
export function projectHint(scope: TicketPricingScope | null, barId: string, projectId: string): string | undefined {
  return projectOptions(scope, barId).length > 1 && !projectId ? "请选择所属综合体" : undefined;
}

/** 页面挂载时读一次；enabled 为假不读。 */
export function useTicketPricingScope(api: AdminApiClient, enabled = true): TicketPricingScope | null {
  const [scope, setScope] = React.useState<TicketPricingScope | null>(null);
  React.useEffect(() => {
    if (!enabled) return undefined;
    let live = true;
    void loadTicketPricingScope(api).then((value) => { if (live) setScope(value); });
    return () => { live = false; };
  }, [api, enabled]);
  return scope;
}
