import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import { SpaceFloorPlanBoard, type SpaceRental } from "./SpaceFloorPlanBoard";
import type { AdminApiClient } from "../types";

// 第十八批 EW 段第 586 条 586-R3（PGM:540「铺位租赁状态随意向与合同自动联动并在平面图着色（洽谈中、已租、即将到期等）」；ENUM:259）。
// 改前不取平面图、全是一片色块：图上着色、页签、没画进图的标题、读取失败提示断言红。
const space = (spaceId: string, rentalStatus: string, more: Partial<SpaceRental> = {}): SpaceRental =>
  ({ spaceId, spaceName: `${spaceId}铺`, rentalStatus, projectId: "prj-a", projectName: "B广场", floorNo: "1F", ...more });
const square = [{ x: 0.1, y: 0.2 }, { x: 0.3, y: 0.2 }, { x: 0.3, y: 0.4 }, { x: 0.1, y: 0.4 }];
const plan = (floorPlanId: string, floorNo: string, spaceIds: string[], more: Record<string, unknown> = {}) => ({
  floorPlanId, projectId: "prj-a", buildingCode: null, floorNo, planName: `${floorPlanId}图`, imageUrl: "/plans/a.png", imageWidth: 1000, imageHeight: 500,
  shapes: spaceIds.map((spaceId) => ({ spaceId, polygonPoints: square })), ...more,
});

function renderBoard(rows: SpaceRental[], boards: unknown[] | Error) {
  const get = vi.fn(() => (boards instanceof Error ? Promise.reject(boards) : Promise.resolve(boards)));
  render(<SpaceFloorPlanBoard api={{ get } as unknown as AdminApiClient} rows={rows} />);
  return get;
}
const fill = (id: string) => screen.getByTestId(`space-${id}`).querySelector("polygon")?.getAttribute("fill");
const tabs = () => screen.queryAllByRole("tab").map((tab) => tab.textContent);

describe("SpaceFloorPlanBoard 铺位平面图", () => {
  it("在图上按状态着色并写名称、状态、到期天数与已签待交，自定义着色优先，每间恰好一次", async () => {
    const rows = [
      space("sp1", "negotiating"), space("sp2", "let", { daysToExpiry: 200 }), space("sp3", "expiring", { daysToExpiry: 12, color: "#abcdef" }),
      space("sp4", "unavailable"), space("sp5", "vacant", { signedPendingContractId: "ct-1", floorNo: "负一层" }), space("sp6", "vacant"),
    ];
    renderBoard(rows, [plan("fp1", "1F", ["sp1", "sp2", "sp3"]), plan("fp2", "B1", ["sp4", "sp5", "不在看板里的"])]);
    await waitFor(() => expect(tabs()).toEqual(["1F", "B1"]));
    // 没点开的楼层不挂底图，免得一进合同工作台就把所有楼层的图下载一遍。
    expect(screen.queryByTestId("space-sp4")).toBeNull();
    fireEvent.click(screen.getByRole("tab", { name: "B1" }));
    await waitFor(() => expect(screen.queryByTestId("space-sp4")).not.toBeNull());
    expect(["sp1", "sp2", "sp3", "sp4", "sp5"].map(fill)).toEqual(["#3b82f6", "#10b981", "#abcdef", "#ef4444", "#9ca3af"]);
    expect(screen.getByTestId("space-sp1").querySelector("polygon")?.getAttribute("points")).toBe("100,100 300,100 300,200 100,200");
    const written = (id: string) => Array.from(screen.getByTestId(`space-${id}`).querySelectorAll("text")).map((item) => item.textContent);
    expect(written("sp3")).toEqual(["sp3铺", "即将到期 · 12 天到期"]);
    expect(written("sp5")).toEqual(["sp5铺", "空置 · 已签待交"]);
    // 画进图的跟图走，不看铺位自己写的楼层；没画进图的单列在下方。
    expect(screen.getByTestId("space-sp5").closest("svg")).toBe(screen.getByTestId("space-sp4").closest("svg"));
    expect(screen.getByText("没画进平面图的铺位")).toBeTruthy();
    expect(screen.getByTestId("space-sp6").closest("svg")).toBeNull();
    rows.forEach((row) => expect(screen.getAllByTestId(`space-${row.spaceId}`)).toHaveLength(1));
    expect(screen.queryByTestId("space-不在看板里的")).toBeNull();
  });

  it("两栋同为一层的各出一张，页签带楼栋；写法仍相同的再带平面图名称", async () => {
    renderBoard([space("sp1", "let"), space("sp2", "let"), space("sp3", "let")],
      [plan("fp1", "1F", ["sp1"], { buildingCode: "A栋" }), plan("fp2", "1F", ["sp2"], { buildingCode: "B栋" }), plan("fp3", "1F", ["sp3"], { buildingCode: "B栋" })]);
    await waitFor(() => expect(tabs()).toEqual(["A栋 1F", "B栋 1F fp2图", "B栋 1F fp3图"]));
    expect(screen.queryByText("没画进平面图的铺位")).toBeNull();
  });

  it("多个综合体各看各的图，没画进图的、整个综合体没有图的都按楼层分组", async () => {
    renderBoard([space("sp1", "let"), space("sp2", "vacant", { floorNo: "2F" }), space("sp3", "vacant", { floorNo: "" }), space("sp4", "vacant", { projectId: "prj-b", projectName: "C广场" })],
      [plan("fp1", "1F", ["sp1"])]);
    await waitFor(() => expect(fill("sp1")).toBe("#10b981"));
    const first = screen.getByTestId("floorplan-project-prj-a").parentElement!;
    expect(first.textContent).toContain("没画进平面图的铺位2Fsp2铺空置未填楼层sp3铺空置");
    expect(screen.getByTestId("floorplan-project-prj-b").parentElement!.textContent).toBe("C广场1Fsp4铺空置");
  });

  it("平面图读取失败时提示并照旧列出全部色块", async () => {
    renderBoard([space("sp1", "let"), space("sp2", "vacant")], new Error("系统繁忙"));
    await waitFor(() => expect(screen.getByTestId("contract-floorplan").textContent).toContain("平面图读取失败，先按色块显示"));
    expect(screen.getByTestId("contract-floorplan").textContent).toContain("1F");
    expect(screen.getByTestId("space-sp1").textContent).toBe("sp1铺已租");
    expect(screen.getByTestId("space-sp2").textContent).toBe("sp2铺空置");
  });

  it("没有铺位时写暂无铺位，不取平面图", async () => {
    const get = renderBoard([], []);
    await waitFor(() => expect(screen.getByTestId("contract-floorplan").textContent).toBe("暂无铺位"));
    expect(get).not.toHaveBeenCalled();
  });
});
