// 文件版本：V0.01
import React from "react";
import type { AdminApiClient } from "../types";

/**
 * 第十八批 DR 段第 622 条 622-R7（JDR-11 日期框最早今天）：配置范围的当前营业日（年-月-日），给生效起始日期框作最早可选日。
 * 有商户按该商户、没有商户按项目、都空为平台默认营业日，与各落草案接口的 400「生效起始日期不得早于今天（按营业日）」同一判断。
 * 未启用或读取失败返回 undefined（不设最早可选日，早于营业日的仍由后端 400 挡）；参数变了重取，晚到的旧响应丢掉。
 */
export function useScopeBusinessDate(api: AdminApiClient, projectId: string | null, merchantId: string | null, enabled: boolean): string | undefined {
  const [date, setDate] = React.useState<string | undefined>(undefined);
  React.useEffect(() => {
    setDate(undefined);
    if (!enabled) return undefined;
    let alive = true;
    const params = new URLSearchParams();
    if (projectId) params.set("project_id", projectId);
    if (merchantId) params.set("merchant_id", merchantId);
    const query = params.toString();
    void (async () => {
      try {
        const data = await api.get<{ businessDate?: unknown } | null>(`/api/v1/settlement/config/business-date${query ? `?${query}` : ""}`);
        if (alive) setDate(typeof data?.businessDate === "string" ? data.businessDate : undefined);
      } catch {
        // 不设最早可选日。
      }
    })();
    return () => { alive = false; };
  }, [api, projectId, merchantId, enabled]);
  return date;
}
