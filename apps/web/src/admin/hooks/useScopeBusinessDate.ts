// 文件版本：V0.02
import React from "react";
import type { AdminApiClient } from "../types";

export type ScopeDates = { businessDate?: string; min?: string; max?: string };
const NO_DATES: ScopeDates = {};
const text = (value: unknown) => (typeof value === "string" ? value : undefined);

/**
 * 第十八批 DR 段第 622 条 622-R7（JDR-11 日期框最早今天）：配置范围的当前营业日（年-月-日），给生效起始日期框作最早可选日。
 * 有商户按该商户、没有商户按项目、都空为平台默认营业日，与各落草案接口的 400「生效起始日期不得早于今天（按营业日）」同一判断。
 * 未启用或读取失败返回空（不设最早可选日，早于营业日的仍由后端 400 挡）；参数变了重取，晚到的旧响应丢掉。
 * 第 1139 条 1139-R4（PGM:743）：min、max 是结算规则生效起始日期能填的两头（都含），该范围没配「生效日期范围」时只限最早＝营业日。
 */
export function useScopeDates(api: AdminApiClient, projectId: string | null, merchantId: string | null, enabled: boolean): ScopeDates {
  const [dates, setDates] = React.useState<ScopeDates>(NO_DATES);
  React.useEffect(() => {
    setDates(NO_DATES);
    if (!enabled) return undefined;
    let alive = true;
    const params = new URLSearchParams();
    if (projectId) params.set("project_id", projectId);
    if (merchantId) params.set("merchant_id", merchantId);
    const query = params.toString();
    void (async () => {
      try {
        const data = await api.get<Record<string, unknown> | null>(`/api/v1/settlement/config/business-date${query ? `?${query}` : ""}`);
        const businessDate = text(data?.businessDate);
        if (alive) setDates({ businessDate, min: text(data?.earliestEffectiveDate) ?? businessDate, max: text(data?.latestEffectiveDate) });
      } catch {
        // 两头都不限。
      }
    })();
    return () => { alive = false; };
  }, [api, projectId, merchantId, enabled]);
  return dates;
}

/** 只要营业日的（分红、内部应付、服务点单与第 1136 条的三个业务页，不受生效日期范围限制）。 */
export function useScopeBusinessDate(api: AdminApiClient, projectId: string | null, merchantId: string | null, enabled: boolean): string | undefined {
  return useScopeDates(api, projectId, merchantId, enabled).businessDate;
}
