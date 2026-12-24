// 文件版本：V0.01
import React from "react";
import { groupPermissionsByMenuModule, permissionCode } from "../adminRoutes";
import type { AiPrefillChoice, AiPrefillRow } from "../components/AiPrefillReview";
import type { PermissionDefinitionRow } from "../types";

// 第 888 条 888-R5（BSM:1634「由人工逐条确认或修改」）：权限模板页与访问治理页新建角色共用的 AI 预填小件。
const picked = (row: AiPrefillRow, of: "current" | "suggested" | "value") =>
  (row.fields.find((field) => field.key === "checked")?.[of] as AiPrefillChoice | null | undefined)?.value;

// 按建议分块，人改了确认值行也不跳走。
const BLOCKS: [string, (row: AiPrefillRow) => boolean][] = [
  ["建议多加的", (row) => picked(row, "suggested") === "yes" && picked(row, "current") !== "yes"],
  ["建议去掉的", (row) => picked(row, "suggested") === "no" && picked(row, "current") === "yes"],
  ["保持不变的", (row) => !picked(row, "suggested") || picked(row, "suggested") === picked(row, "current")],
];

/** 三块，每块里按左侧菜单板块归类。 */
export function groupPrefillRows(permissions: PermissionDefinitionRow[]) {
  const known = new Map(permissions.map((one) => [permissionCode(one), one]));
  return (rows: AiPrefillRow[]): [string, AiPrefillRow[]][] => BLOCKS.flatMap(([title, belongs]) => {
    const mine = new Map(rows.filter(belongs).map((row) => [row.objectId!, row]));
    return groupPermissionsByMenuModule([...mine.keys()].map((code) => known.get(code) ?? { permissionCode: code }))
      .map(([module, items]): [string, AiPrefillRow[]] => [`${title}：${module}`, items.map((item) => mine.get(permissionCode(item))!)]);
  });
}

/** 现在的勾选加上确认勾上的、减去确认不勾的，别的不动。 */
export function prefilledCodes(codes: string[], confirmed: AiPrefillRow[]): string[] {
  const next = new Set(codes);
  for (const row of confirmed) {
    if (picked(row, "value") === "yes") next.add(row.objectId!);
    else next.delete(row.objectId!);
  }
  return [...next].sort();
}

/** 起始区：名称与职责。 */
export function PermissionPrefillStart({ name, note, busy, create }: { name: string; note?: string; busy: boolean; create: (body: Record<string, unknown>) => void }) {
  const [positionName, setPositionName] = React.useState(name);
  const [duties, setDuties] = React.useState("");
  return (
    <div>
      <p className="admin-muted-action">没列出来的权限没有建议勾，需要的请在勾选区自己勾。{note}</p>
      <div className="admin-form-grid">
        <label><span>岗位或角色名称</span><input aria-label="岗位或角色名称" maxLength={100} value={positionName} onChange={(event) => setPositionName(event.target.value)} /></label>
        <label><span>职责说明</span><textarea aria-label="职责说明" rows={4} maxLength={2000} value={duties} onChange={(event) => setDuties(event.target.value)} /></label>
      </div>
      <div className="admin-form-row">
        <button type="button" disabled={busy || !positionName.trim() || !duties.trim()} onClick={() => create({ input: { positionName, duties } })}>{busy ? "正在建批" : "开始取建议"}</button>
      </div>
    </div>
  );
}
