// 文件版本：V0.01
import type { AdminApiClient } from "../types";

/**
 * 第十八批 EI 段第 740 条 740-R4（BSM:1063「顺延后台配置时长（业务参数，按酒吧可配，出厂默认 1 小时，须同时配置上下限）」）：
 * 酒吧到店顺延时长，写法同商户页「转台次数上限」——先读当前值（未配置按出厂 60 分钟），再按值、下限、上限三者同填保存。返回是否已保存。
 */
export async function promptArrivedHoldExtension(api: AdminApiClient, id: string, setGlobalError: (message: string) => void): Promise<boolean> {
  const url = `/api/v1/platform/merchants/${id}/arrived-hold-extension`;
  const current = await api.get<{ valueMinutes?: number | null; minMinutes?: number | null; maxMinutes?: number | null; effectiveMinutes: number }>(url);
  const configured = current.valueMinutes != null;
  const value = window.prompt(`到店顺延时长（分钟；客人已到店但没点够最低消费、没能开台的，台位在最晚到店时间后再保留多久）；${configured ? "当前已配置" : "未配置，按出厂 60 分钟"}：`, String(current.effectiveMinutes));
  if (value === null) return false;
  const min = window.prompt("到店顺延时长的下限（分钟，须与时长、上限同时配置）：", configured ? String(current.minMinutes) : "");
  if (min === null) return false;
  const max = window.prompt("到店顺延时长的上限（分钟，须与时长、下限同时配置）：", configured ? String(current.maxMinutes) : "");
  if (max === null) return false;
  const v = Number(value.trim()), lo = Number(min.trim()), hi = Number(max.trim());
  if ([value, min, max].some((text) => !text.trim()) || ![v, lo, hi].every((n) => Number.isInteger(n) && n >= 0) || lo > v || v > hi) {
    setGlobalError("须同时填写到店顺延时长及其上下限（分钟，不小于 0 的整数），时长须在上下限内");
    return false;
  }
  await api.put(url, { idempotencyKey: `merchant-arrived-hold-extension-${id}-${Date.now()}`, valueMinutes: v, minMinutes: lo, maxMinutes: hi });
  return true;
}
