// 文件版本：V0.02
import type { AdminApiClient } from "../types";

/**
 * 第 1100 条 1100-R12（BSM:2019「免单、需业务审批的退款、调账按可配置层级主管复核（业务参数，按酒吧可配，须同时配置上下限）」）：
 * 酒吧账单调整的复核层级，写法同到店顺延时长——先读当前值，再依次问层级、下限、上限，三个一起保存。返回是否已保存。
 */
export async function promptAdjustmentReviewLevel(api: AdminApiClient, id: string, setGlobalError: (message: string) => void): Promise<boolean> {
  const url = `/api/v1/platform/merchants/${id}/adjustment-review-level`;
  const current = await api.get<{ level?: number | null; minLevel?: number | null; maxLevel?: number | null }>(url);
  const configured = current.level != null;
  const value = window.prompt(`账单调整复核层级（填 1＝上一级，2＝上两级，3＝最高权限）；${configured ? "当前已配置" : "未配置，按上一级"}。账单退款、挂账等账单调整按这个层级逐级复核；退酒退款和超过个人额度的退款不按这个层级，事故免单固定由店长、夜班值班经理、娱乐平台公司负责人三方批：`, String(current.level ?? 1));
  if (value === null) return false;
  const min = window.prompt("复核层级的下限（1～3，须与层级、上限同时配置）：", configured ? String(current.minLevel) : "");
  if (min === null) return false;
  const max = window.prompt("复核层级的上限（1～3，须与层级、下限同时配置）：", configured ? String(current.maxLevel) : "");
  if (max === null) return false;
  const v = Number(value.trim()), lo = Number(min.trim()), hi = Number(max.trim());
  if (![v, lo, hi].every((n) => [1, 2, 3].includes(n)) || lo > v || v > hi) {
    setGlobalError("须同时填写账单调整复核层级及其上下限（1 上一级、2 上两级、3 最高权限），层级须在上下限内");
    return false;
  }
  await api.put(url, { idempotencyKey: `merchant-adjustment-review-level-${id}-${Date.now()}`, level: v, minLevel: lo, maxLevel: hi });
  return true;
}
