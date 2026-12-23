import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import { GroupOverviewPage } from "./GroupOverviewPage";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState, GroupOverviewPayload } from "../types";

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

const PAYLOAD: GroupOverviewPayload = {
  asOf: "2026-07-05T00:00:00Z",
  businessDate: "2026-07-05",
  groupBy: "project",
  projects: [
    {
      projectId: "p-1",
      projectName: "欢乐综合体",
      merchantCount: 12,
      metrics: {
        "revenue.net": { value: 88888 },
        "revenue.ticket": { value: 50000 },
        "revenue.bar": { value: 38888 },
      },
      belowBenchmarkMetrics: ["revenue.bar"],
    },
  ],
};

const BY_ENTITY: GroupOverviewPayload = {
  ...PAYLOAD,
  groupBy: "entity",
  projects: [{ ...PAYLOAD.projects[0]!, projectId: "ent-1", projectName: "甲商业管理公司" }],
};

function makeApi(): AdminApiClient {
  return {
    get: vi.fn(async (path: string) => (path.includes("groupBy=entity") ? BY_ENTITY : PAYLOAD)),
    getPaged: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 10 }),
    post: vi.fn().mockResolvedValue({}),
    put: vi.fn().mockResolvedValue({}),
    patch: vi.fn().mockResolvedValue({}),
    delete: vi.fn().mockResolvedValue({}),
  } as unknown as AdminApiClient;
}

function renderPage() {
  const props: AdminPageProps = {
    api: makeApi(),
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS,
  };
  render(<GroupOverviewPage {...props} />);
}

describe("GroupOverviewPage 项目汇总行明细抽屉", () => {
  it("点项目行 → 抽屉含该项目名/商户数与各指标(列名中文·低于基准标注)", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("group-overview-row-p-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("group-overview-row-p-1"));
    const drawer = await screen.findByTestId("row-detail-drawer");
    const text = drawer.textContent ?? "";
    expect(text).toContain("欢乐综合体");
    expect(text).toContain("商户数");
    expect(text).toContain("净收入"); // 列名中文
    expect(text).toContain("低于集团基准"); // revenue.bar 标注
    expect(text).not.toContain("revenue.net");
  });

  // 第十八批 EO 段 591-R1（PGM:287 界面全中文；已-15 编号改名称）：按主体看时表头、详情都写「主体」。改前写「当前：project」「当前：entity」，两种都写「项目（综合体）」。
  it("切到按主体：当前分组、表头、详情标题与字段都写主体", async () => {
    renderPage();
    await waitFor(() => expect(screen.queryByTestId("group-overview-current-groupby")?.textContent).toBe("当前：按项目"));
    expect(screen.getByTestId("group-overview-table").querySelector("th")?.textContent).toBe("项目（综合体）");
    fireEvent.change(screen.getByTestId("group-overview-groupby"), { target: { value: "entity" } });
    fireEvent.click(screen.getByTestId("group-overview-refresh"));
    await waitFor(() => expect(screen.queryByTestId("group-overview-current-groupby")?.textContent).toBe("当前：按主体"));
    expect(screen.getByTestId("group-overview-table").querySelector("th")?.textContent).toBe("主体");
    fireEvent.click(screen.getByTestId("group-overview-row-ent-1"));
    const text = screen.getByTestId("row-detail-drawer").textContent ?? "";
    expect(text).toContain("主体汇总明细 · 甲商业管理公司");
    expect(text).not.toContain("项目");
  });

  it("Esc 关闭抽屉", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("group-overview-row-p-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("group-overview-row-p-1"));
    expect(await screen.findByTestId("row-detail-drawer")).toBeTruthy();
    fireEvent.keyDown(window, { key: "Escape" });
    await waitFor(() => expect(screen.queryByTestId("row-detail-drawer")).toBeNull());
  });
});
