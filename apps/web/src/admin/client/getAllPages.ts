// 文件版本：V0.01
import type { AdminApiClient } from "../types";

/** 列表每页条数：与后端 MerchantServiceService.DEFAULT_PAGE_LIMIT 及控制器 size 默认值一致（100）。 */
export const ALL_PAGES_SIZE = 100;

/**
 * 第十八批 CY 段第 432 条 432-R1（BSM:1372「派单到人、跟踪处理、回访验收、统计时效。」）：分页列表逐页取完再交页面本地搜索、翻页。
 * 第 1 页照原路径（后端默认第 1 页 100 条）；满 100 条再按 page、size 往后取，某页不足 100 条即止。
 * ponytail: 每页一次请求，量级到上千条时改服务端分页加汇总接口。
 */
export async function getAllPages<T>(api: AdminApiClient, path: string): Promise<T[]> {
  const all = [...(await api.get<T[]>(path))];
  const separator = path.includes("?") ? "&" : "?";
  for (let page = 2, last = all.length; last >= ALL_PAGES_SIZE; page += 1) {
    const rows = await api.get<T[]>(`${path}${separator}page=${page}&size=${ALL_PAGES_SIZE}`);
    all.push(...rows);
    last = rows.length;
  }
  return all;
}
