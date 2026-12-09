// 文件版本：V0.01
import React from "react";
import type { AdminApiClient } from "../types";

// 第十八批 DL 段 JDL-24（规矩 36 同类推出：系统事先知道必被拒的先变灰并写明该走哪条路；第 615 条、规矩 57、58）：GET /api/v1/ticketing/pricing-scope
//   （getTicketPricingScope，ticket.product.view，只读；adminClient 已 snake→camel）回当前账号能给哪些酒吧的单一酒吧门票定价，与后端定价闸同一判断。
//   票务策略页、动态定价页、已存档内容页据此把单一酒吧门票定不了价的写按钮预先变灰并写明谁能办；通票不受影响，读不到时保持现状（点了由后端拒）。
export type TicketPricingScope = { allBars: boolean; barIds: string[] };

const HINT = "单一酒吧门票的定价只能由本店主理人或娱乐平台公司的人员办理，派驻期内的人员不能办理";

/** 读不到（无权、失败、形状不对）回 null。 */
export async function loadTicketPricingScope(api: AdminApiClient): Promise<TicketPricingScope | null> {
  const scope = await api.get<TicketPricingScope | null>("/api/v1/ticketing/pricing-scope").catch(() => null);
  return scope && typeof scope.allBars === "boolean" && Array.isArray(scope.barIds) ? scope : null;
}

/** 通票（barId 空）与读不到范围时算能定价。 */
export function canPriceBar(scope: TicketPricingScope | null, barId: string | null | undefined): boolean {
  return !barId || !scope || scope.allBars || scope.barIds.includes(barId);
}

/** 给按钮的 disabled 与 disabledHint：定不了价时灰并写明谁能办；busy 是按钮原有的业务态禁用。 */
export function pricingGate(scope: TicketPricingScope | null, barId: string | null | undefined, busy = false): { disabled: boolean; disabledHint?: string } {
  return canPriceBar(scope, barId) ? { disabled: busy } : { disabled: true, disabledHint: HINT };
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
