// 文件版本：V0.02
// 第 571 条（BSM:1197；裁决 14）：登记前先告知这件按高价值还是低价值处理——碰碎的一清理就拍不了。
// 只是提前告知，以服务端提交时的判定为准，读不出来不拦提交。
import React from "react";
import type { AdminApiClient } from "../types";

export type HighValueDecision = { highValue: boolean; reason: string; savedBottleStock: boolean };

type Props = {
  api: AdminApiClient;
  itemId: string;
  locationId?: string;
  highText: string;
  lowText: string;
  /** 存酒库房的存货走主管与财务两道审批，给了就先写这句。 */
  savedBottleText?: string;
  /** 换物料或库位先回 null，判出来再回结果；进确认页本组件会卸下，此时不清。须传稳定引用（setState）。 */
  onResolved?: (decision: HighValueDecision | null) => void;
};

export function HighValueHint({ api, itemId, locationId, highText, lowText, savedBottleText, onResolved }: Props) {
  const [decision, setDecision] = React.useState<HighValueDecision | "failed" | null>(null);

  React.useEffect(() => {
    let active = true;
    setDecision(null);
    onResolved?.(null);
    api.get<HighValueDecision>(`/api/v1/inventory/high-value-decision?item_id=${encodeURIComponent(itemId)}${locationId ? `&location_id=${encodeURIComponent(locationId)}` : ""}`)
      .then((result) => { if (active) { setDecision(result); onResolved?.(result); } })
      .catch(() => { if (active) setDecision("failed"); });
    return () => { active = false; };
  }, [api, itemId, locationId, onResolved]);

  if (!decision) return null;
  return (
    <p role="status" className="admin-muted-action" data-testid="high-value-hint">
      {decision === "failed" ? "暂时判不出高低价值，提交时由系统判定；请先拍好照片和视频。"
        : decision.savedBottleStock && savedBottleText ? `${savedBottleText}${decision.highValue ? `；这件按高价值处理，须当场拍好照片和视频（${decision.reason}）` : ""}。`
          : decision.highValue ? `这件按高价值处理：${highText}（${decision.reason}）。` : `这件按低价值处理：${lowText}。`}
    </p>
  );
}

/** 照片、视频缺一样的，写明缺哪一样；齐了返回空。 */
export function evidenceGap(subject: string, photos: unknown[], videos: unknown[]): string | null {
  if (photos.length > 0 && videos.length > 0) return null;
  return `${subject}须同时上传照片和视频，还缺${photos.length > 0 ? "视频" : videos.length > 0 ? "照片" : "照片和视频"}。`;
}

/** 判为高价值才拦；没判出来或低价值的不拦。 */
export function missingEvidence(decision: HighValueDecision | null, photos: unknown[], videos: unknown[]): string | null {
  return decision?.highValue ? evidenceGap("高价值物品", photos, videos) : null;
}
