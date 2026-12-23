import React from "react";
import { Tabs } from "antd";
import type { AdminApiClient } from "../types";

export type SpaceRental = {
  spaceId: string; spaceName: string; rentalStatus: string; color?: string | null; daysToExpiry?: number | null; projectId?: string | null; projectName?: string | null;
  floorNo?: string | null; signedPendingContractId?: string | null;
};
type FloorPlan = {
  floorPlanId: string; projectId: string; buildingCode?: string | null; floorNo: string; planName: string; imageUrl: string; imageWidth: number; imageHeight: number;
  shapes: { spaceId: string; polygonPoints: { x: number; y: number }[] }[];
};
export const RENTAL_LABEL: Record<string, string> = {
  vacant: "空置", negotiating: "洽谈中", let: "已租", expiring: "即将到期", moved_out: "已退租", unavailable: "不可租",
};
const RENTAL_COLOR: Record<string, string> = {
  vacant: "#9ca3af", negotiating: "#3b82f6", let: "#10b981", expiring: "#F59E0B", moved_out: "#6b7280", unavailable: "#ef4444",
};
const fillOf = (sp: SpaceRental) => sp.color ?? RENTAL_COLOR[sp.rentalStatus] ?? "#9ca3af";
// 状态、距到期天数、已签待交（ENUM:259「另加「已签待交」标注」）。
export const statusOf = (sp: SpaceRental) => [RENTAL_LABEL[sp.rentalStatus] ?? sp.rentalStatus,
  sp.daysToExpiry != null && `${sp.daysToExpiry} 天到期`, sp.signedPendingContractId && "已签待交"].filter(Boolean).join(" · ");

/** 铺位平面图（第十八批 EW 段第 586 条 586-R3，PGM:540「在平面图着色（洽谈中、已租、即将到期等）」）：每间铺位恰好出现一次——画进图的只在图上，没画进图的列色块。 */
export function SpaceFloorPlanBoard({ api, rows }: { api: AdminApiClient; rows: SpaceRental[] }) {
  const [boards, setBoards] = React.useState<FloorPlan[]>([]);
  const [failed, setFailed] = React.useState(false);
  const hasRows = rows.length > 0;
  React.useEffect(() => {
    if (!hasRows) return;
    let stale = false;
    api.get<FloorPlan[]>("/api/v1/floor-plans/space-boards").then(
      (list) => { if (!stale) { setBoards(list ?? []); setFailed(false); } },
      () => { if (!stale) { setBoards([]); setFailed(true); } },
    );
    return () => { stale = true; };
  }, [api, hasRows]);

  const byId = new Map(rows.map((sp) => [sp.spaceId, sp]));
  const plans = boards.map((plan) => ({ ...plan, shapes: plan.shapes.filter((shape) => byId.has(shape.spaceId)) })).filter((plan) => plan.shapes.length > 0);
  const drawn = new Set(plans.flatMap((plan) => plan.shapes.map((shape) => shape.spaceId)));
  const projectIds = [...new Set(rows.map((sp) => sp.projectId))];

  return (
    <div data-testid="contract-floorplan">
      {failed && <div className="admin-muted">平面图读取失败，先按色块显示</div>}
      {projectIds.map((projectId) => {
        const own = rows.filter((sp) => sp.projectId === projectId);
        const ownPlans = plans.filter((plan) => plan.projectId === projectId);
        const rest = own.filter((sp) => !drawn.has(sp.spaceId));
        const floorOf = (plan: FloorPlan) => [plan.buildingCode, plan.floorNo].filter(Boolean).join(" ");
        return (
          <section key={projectId ?? ""} style={{ marginBottom: 12 }}>
            {projectIds.length > 1 && <div data-testid={`floorplan-project-${projectId}`} style={{ fontWeight: 600, marginBottom: 8 }}>{own[0]?.projectName}</div>}
            {ownPlans.length > 0 && <Tabs items={ownPlans.map((plan) => ({
              key: plan.floorPlanId,
              label: ownPlans.filter((other) => floorOf(other) === floorOf(plan)).length > 1 ? `${floorOf(plan)} ${plan.planName}` : floorOf(plan),
              children: <PlanPicture plan={plan} byId={byId} />,
            }))} />}
            {ownPlans.length > 0 && rest.length > 0 && <div style={{ fontWeight: 600, margin: "8px 0" }}>没画进平面图的铺位</div>}
            <div style={{ display: "flex", flexWrap: "wrap", gap: 8 }}>
              {rest.map((sp, i) => (
                <React.Fragment key={sp.spaceId}>
                  {(i === 0 || sp.floorNo !== rest[i - 1]?.floorNo) && <div style={{ flexBasis: "100%" }}>{sp.floorNo || "未填楼层"}</div>}
                  <div data-testid={`space-${sp.spaceId}`} title={statusOf(sp)}
                    style={{ minWidth: 96, padding: "8px 10px", borderRadius: 6, color: "#fff", background: fillOf(sp) }}>
                    <div style={{ fontWeight: 600 }}>{sp.spaceName}</div>
                    <div style={{ fontSize: 12 }}>{RENTAL_LABEL[sp.rentalStatus] ?? sp.rentalStatus}</div>
                  </div>
                </React.Fragment>
              ))}
            </div>
          </section>
        );
      })}
      {!hasRows && <span className="admin-muted">暂无铺位</span>}
    </div>
  );
}

function PlanPicture({ plan, byId }: { plan: FloorPlan; byId: Map<string, SpaceRental> }) {
  const { imageWidth: width, imageHeight: height } = plan;
  return (
    <svg viewBox={`0 0 ${width} ${height}`} style={{ width: "100%", maxHeight: "70vh" }} role="group" aria-label={plan.planName}>
      <image href={plan.imageUrl} width={width} height={height} preserveAspectRatio="none" />
      {plan.shapes.map(({ spaceId, polygonPoints }) => {
        const sp = byId.get(spaceId)!;
        const xs = polygonPoints.map((point) => point.x * width);
        const ys = polygonPoints.map((point) => point.y * height);
        const [left, right] = [Math.min(...xs), Math.max(...xs)];
        const x = (left + right) / 2;
        const y = (Math.min(...ys) + Math.max(...ys)) / 2;
        // 字号按铺位宽度收，免得小铺位的字盖到隔壁；看不清的悬停看全文。
        const size = Math.min(width / 60, (right - left) / Math.max(sp.spaceName.length, statusOf(sp).length));
        return (
          <g key={spaceId} data-testid={`space-${spaceId}`} textAnchor="middle" fontSize={size}>
            <title>{`${sp.spaceName} · ${statusOf(sp)}`}</title>
            <polygon points={polygonPoints.map((point) => `${point.x * width},${point.y * height}`).join(" ")} fill={fillOf(sp)} fillOpacity={0.8} stroke="#fff" />
            <text x={x} y={y} fill="#fff" fontWeight={600}>{sp.spaceName}</text>
            <text x={x} y={y + size * 1.3} fill="#fff">{statusOf(sp)}</text>
          </g>
        );
      })}
    </svg>
  );
}
