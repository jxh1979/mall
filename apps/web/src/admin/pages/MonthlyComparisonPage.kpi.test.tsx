import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import { MonthlyComparisonPage } from "./MonthlyComparisonPage";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState } from "../types";

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

const RESPONSE = {
  month: "2026-07",
  rows: [
    { metricKey: "revenue.ticket", label: "售票收入", domain: "ticketing", unit: "cent", aggregation: "monthly_sum", current: 100, prevMonth: 90, momPct: 0.1 },
    { metricKey: "energy.total_electricity", label: "用电量", domain: "energy", unit: "kwh", aggregation: "monthly_sum", current: 1200, prevMonth: 1100, momPct: 0.09 },
    { metricKey: "occupancy.rate", label: "出租率", domain: "leasing", unit: "rate", aggregation: "period_end", current: 0.82, prevMonth: 0.8, momPct: 0.02 },
    { metricKey: "occupancy.parking_rate", label: "车位出租率", domain: "leasing", unit: "rate", aggregation: "period_end", current: 0.65, prevMonth: 0.6, momPct: 0.05 },
    { metricKey: "occupancy.signed_pending_area", label: "已签待交面积", domain: "leasing", unit: "sqm", aggregation: "period_end", current: 300 },
    { metricKey: "parking.revenue", label: "停车收入", domain: "leasing", unit: "cent", aggregation: "monthly_sum", current: 100 },
  ],
};

function makeApi(): AdminApiClient {
  return {
    get: vi.fn(async (url: string) => (url.includes("/monthly-comparison") ? RESPONSE : [])),
    getPaged: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 10 }),
    post: vi.fn().mockResolvedValue({}),
    put: vi.fn().mockResolvedValue({}),
    patch: vi.fn().mockResolvedValue({}),
    delete: vi.fn().mockResolvedValue({}),
  } as unknown as AdminApiClient;
}

function renderPage(navigateTo = vi.fn()) {
  const props: AdminPageProps = {
    api: makeApi(),
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS,
    navigateTo,
  };
  render(<MonthlyComparisonPage {...props} />);
  return navigateTo;
}

describe("MonthlyComparisonPage 指标按业务域跳源页", () => {
  it.each([
    ["monthly-comparison-metric-revenue.ticket", "ADM-TKT-003"],
    ["monthly-comparison-metric-energy.total_electricity", "ADM-ENE-001"],
    ["monthly-comparison-metric-occupancy.rate", "ADM-LEASE-002"],
    ["monthly-comparison-metric-occupancy.signed_pending_area", "ADM-LEASE-002"],
  ])("点 %s → navigateTo(%s)", async (testid, target) => {
    const nav = renderPage();
    await waitFor(() => expect(screen.getByTestId(testid)).toBeTruthy());
    fireEvent.click(screen.getByTestId(testid));
    expect(nav).toHaveBeenCalledWith(target);
  });
});

// 第十八批 DB 段 J438-06（BSM:1839、PGM:272）：「车位出租率」一行跳出租与到期页的车位出租明细，其余行照旧按业务域跳（上一组）。
describe("MonthlyComparisonPage 车位出租率跳车位出租明细", () => {
  it("点车位出租率 → navigateTo(ADM-ANA-005, parking)", async () => {
    const nav = renderPage();
    await waitFor(() => expect(screen.getByTestId("monthly-comparison-metric-occupancy.parking_rate")).toBeTruthy());
    fireEvent.click(screen.getByTestId("monthly-comparison-metric-occupancy.parking_rate"));
    expect(nav).toHaveBeenCalledWith("ADM-ANA-005", "parking");
  });
});

// 第十八批 EO 段 584-R2（BSM:1840）：「停车收入」一行跳停车收入明细，区间是所看月份的整月；铺位看板里没有停车明细。
describe("MonthlyComparisonPage 停车收入跳停车收入明细", () => {
  it("点停车收入 → navigateTo(ADM-ANA-012, 当月起止)", async () => {
    const nav = renderPage();
    await waitFor(() => expect(screen.queryByTestId("monthly-comparison-metric-parking.revenue")).not.toBeNull());
    fireEvent.click(screen.getByTestId("monthly-comparison-metric-parking.revenue"));
    expect(nav).toHaveBeenCalledWith("ADM-ANA-012", "parking.revenue|2026-07-01|2026-07-31");
  });
});

describe("MonthlyComparisonPage 行明细抽屉（整行可点·口径中文·金额率格式化）", () => {
  it("点指标行 → 抽屉含中文口径+格式化本月/环比，无英文口径码", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("monthly-comparison-row-revenue.ticket")).toBeTruthy());
    fireEvent.click(screen.getByTestId("monthly-comparison-row-revenue.ticket"));
    const text = screen.getByTestId("row-detail-drawer").textContent ?? "";
    expect(text).toContain("售票收入");
    expect(text).toContain("月累计");
    expect(text).toContain("¥1"); // cent=100 → ¥1
    expect(text).toContain("+10.00%"); // momPct=0.1
    expect(text).not.toContain("monthly_sum");
  });

  it("点指标域跳转按钮 → navigateTo、不弹抽屉（stopPropagation）", async () => {
    const nav = renderPage();
    await waitFor(() => expect(screen.getByTestId("monthly-comparison-metric-revenue.ticket")).toBeTruthy());
    fireEvent.click(screen.getByTestId("monthly-comparison-metric-revenue.ticket"));
    expect(nav).toHaveBeenCalledWith("ADM-TKT-003");
    expect(screen.queryByTestId("row-detail-drawer")).toBeNull();
  });

  it("点指标行 → Esc 关闭抽屉", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("monthly-comparison-row-occupancy.rate")).toBeTruthy());
    fireEvent.click(screen.getByTestId("monthly-comparison-row-occupancy.rate"));
    expect(screen.getByTestId("row-detail-drawer")).toBeTruthy();
    fireEvent.keyDown(window, { key: "Escape" });
    await waitFor(() => expect(screen.queryByTestId("row-detail-drawer")).toBeNull());
  });
});

// 第十八批 BA 段收尾复核修正（PGM:287）：节假日对比标题写「对比」，不写英文 vs。
describe("MonthlyComparisonPage 标题不夹英文（第 267 条收尾复核）", () => {
  it("节假日对比标题写「今年对比去年同名假期」，整页不含 vs", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("holiday-comparison-controls")).toBeTruthy());
    expect(document.body.textContent).toContain("今年对比去年同名假期");
    expect(document.body.textContent).not.toMatch(/(^|[^A-Za-z])vs([^A-Za-z]|$)/i);
  });
});
