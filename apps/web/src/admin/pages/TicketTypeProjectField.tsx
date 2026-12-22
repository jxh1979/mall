// 文件版本：V0.01
// 第十八批 EN 段第 581 条 581-R2（PGM:413「所有基础对象都要带“综合体项目归属”。」；第十八批裁决 18，只有一个时自动带；规矩 36）：新建票种向导选所属综合体。
//   可选的不超过一个时不显示、不传值（后端自动记下）；两个以上必选，没有「自动确定」一项；换酒吧后原选值不在可选范围内就清空。
import React from "react";

import { projectOptions, type TicketPricingScope } from "./ticketPricingScope";

export function TicketTypeProjectField({ scope, barId, value, onChange }: {
  scope: TicketPricingScope | null; barId: string; value: string; onChange: (value: string) => void;
}) {
  const options = projectOptions(scope, barId);
  const stale = Boolean(value) && (options.length < 2 || !options.some((option) => option.projectId === value));
  React.useEffect(() => { if (stale) onChange(""); }, [stale, onChange]);
  if (options.length < 2) return null;
  return (
    <label>所属综合体（必选）
      <select data-testid="ticket-project-select" aria-label="所属综合体" value={stale ? "" : value} onChange={(event) => onChange(event.target.value)}>
        <option value="">请选择</option>
        {options.map((option) => (<option key={option.projectId} value={option.projectId}>{option.projectName}</option>))}
      </select>
    </label>
  );
}
