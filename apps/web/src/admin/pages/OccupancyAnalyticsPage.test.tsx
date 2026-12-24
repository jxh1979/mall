// 文件版本：V0.06

import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { OccupancyAnalyticsPage } from "./OccupancyAnalyticsPage";
import { formatMetricName } from "../i18n/metricLabels";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

const DASHBOARD = {
  business_date: "2026-07-04",
  metrics: {
    "occupancy.rate": { value: 0.6833 },
    "occupancy.rentable_area": { value: 10000 },
    "occupancy.total_area": { value: 12000 },
    "occupancy.leased_area": { value: 8200 },
    "occupancy.signed_pending_area": { value: 300 },
    "occupancy.vacant_area": { value: 1500 },
    "occupancy.parking_rate": { value: 0.65 },
    "contract.expiring_90d": { value: 2 },
    "parking.utilization_rate": { value: 0.6 },
    "parking.daily_turnover": { value: 0.2667 },
    "parking.revenue": { value: 2100000 },
    "parking.credit_share": { value: 0.25 },
    "parking.avg_stay_minutes": { value: 84 },
  },
};
const VACANT = [
  { space_id: "sp-1", space_name: "A101", space_type: "shop", floor_no: "1F", area_sqm: 120, rental_status: "vacant" },
  { space_id: "sp-2", space_name: "B201", space_type: "booth", floor_no: "2F", area_sqm: 40, rental_status: "negotiating" },
];
const EXPIRING = [
  { contract_id: "c-1", merchant_name: "商户甲", expiry_date: "2026-08-01", days_left: 27, bound_area: 120 },
];
const PARKING = {
  spaces: [
    { space_id: "pk-1", space_name: "B1-001", floor_no: "B1", contract_id: "c-9" },
    { space_id: "pk-2", space_name: "B1-002", floor_no: "B1" },
  ],
  staff_vehicles: [{ vehicle_id: "v-1", plate_no: "粤A00001", user_id: "u-7", staff_name: "测试员工甲" }],
};

function dataEnvelope(data: unknown): Response {
  return new Response(
    JSON.stringify({ success: true, code: "OK", message: "success", data }),
    { status: 200, headers: { "content-type": "application/json" } },
  );
}
function listEnvelope(items: unknown[]): Response {
  return dataEnvelope({ items, page: 1, page_size: 200, total: items.length });
}

function makeApi(dashboard: unknown = DASHBOARD): AdminApi {
  vi.stubGlobal(
    "fetch",
    vi.fn().mockImplementation((input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes("/dashboards/leasing")) return Promise.resolve(dataEnvelope(dashboard));
      if (url.includes("/occupancy/vacant-spaces")) return Promise.resolve(listEnvelope(VACANT));
      if (url.includes("/occupancy/expiring-contracts")) return Promise.resolve(listEnvelope(EXPIRING));
      if (url.includes("/occupancy/parking-rental")) return Promise.resolve(dataEnvelope(PARKING));
      return Promise.resolve(listEnvelope([]));
    }),
  );
  return new AdminApi("test-token");
}

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

function renderPage(options: { dashboard?: unknown; navigateTo?: AdminPageProps["navigateTo"] } = {}) {
  const fullProps: AdminPageProps = {
    api: makeApi(options.dashboard),
    navigateTo: options.navigateTo,
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS,
  };
  render(<OccupancyAnalyticsPage {...fullProps} />);
}

describe("OccupancyAnalyticsPage KPI 聚焦视图", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/analytics/occupancy");
  });

  // 第十八批 DB 段 437-R2（ENUM:259「不混作空置或已交付」）：空置面积读后端单列的 occupancy.vacant_area（不含已签待交），
  // 不再用可租 10,000 减已租 8,200 得 1,800。
  it("出租率显示含不可租的总面积，空置面积读空置面积指标（不含已签待交）", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("occupancy-kpi-vacant").textContent).toContain("1,500"));
    expect(screen.getByTestId("occupancy-rate").parentElement?.textContent).toContain("铺位总面积 12,000");
  });

  it("没有空置面积指标时空置面积卡片显示「—」，不拿可租减已租顶替", async () => {
    const metrics: Record<string, unknown> = { ...DASHBOARD.metrics };
    delete metrics["occupancy.vacant_area"];
    renderPage({ dashboard: { ...DASHBOARD, metrics } });
    await waitFor(() => expect(screen.queryByTestId("occupancy-rate")?.textContent).toBe("68.33%"));
    expect(screen.getByTestId("occupancy-kpi-vacant").textContent).toBe("—");
  });

  // 第十八批 DB 段 J438-05、J438-06（BSM:1839「卡片上的数字就是它下面明细的合计，点进去能核到每一笔」；PGM:272）：车位出租率点开
  // 在本页展开车位出租明细，不跳页（铺位看板只出商铺与摊位）；合计行写清分子与分母，员工写「姓名（账号）」可点。
  it("点「车位出租率」→ 本页展开车位出租明细，不跳页", async () => {
    const navigateTo = vi.fn();
    renderPage({ navigateTo });
    await waitFor(() => expect(screen.queryByTestId("occupancy-parking-rate")?.textContent).toBe("65.00%"));
    fireEvent.click(screen.getByTestId("occupancy-parking-rate"));
    expect(window.location.search).toContain("kpi=parking");
    expect(screen.getByTestId("occupancy-kpi-focus-banner").textContent).toContain("正在查看：车位出租明细（2）");
    expect(screen.getByTestId("occupancy-parking-summary").textContent).toContain("（已租车位 1 个＋在职员工登记车辆 1 辆）÷ 未标不可租的车位 2 个");
    expect(screen.getByTestId("occupancy-parking-row-pk-1").textContent).toContain("已租");
    expect(screen.getByTestId("occupancy-parking-row-pk-1").textContent).toContain("c-9");
    expect(screen.getByTestId("occupancy-parking-row-pk-2").textContent).toContain("空置");
    expect(screen.getByTestId("trace-link-ADM-ACC-001-u-7").textContent).toBe("测试员工甲（u-7）");
    expect(navigateTo).not.toHaveBeenCalled();
    expect(screen.queryByTestId("occupancy-summary")).toBeNull();
    expect(screen.queryByTestId("occupancy-vacant-table")).toBeNull();
  });

  it("带 focus=parking 进入（月度对比跳来）→ 直接呈现车位出租明细", async () => {
    window.history.replaceState({}, "", "/admin/analytics/occupancy?focus=parking");
    renderPage();
    await waitFor(() => expect(screen.queryByTestId("occupancy-kpi-focus-banner")?.textContent).toContain("正在查看：车位出租明细"));
    expect(screen.getByTestId("occupancy-parking-table")).toBeTruthy();
  });

  // 第十八批 CE 段 403-R2：已签待交口径含已生效未到生效日的合同，说明改用 PGM:540 原词「已签约未交付」，不再写「未生效」。
  it("已签待交说明用「已签约未交付」，不写「未生效」", async () => {
    renderPage();
    await waitFor(() => expect(screen.queryByTestId("occupancy-summary")).not.toBeNull());
    const text = document.body.textContent ?? "";
    expect(text).toContain("已签约未交付");
    expect(text).not.toContain("未生效");
  });

  // HP-P01（BSM「停车场」章「连接经营看板，车位使用率、日周转次数、停车收入、抵免占比、平均停留时长与车位出租率并列」）：
  // occupancy.parking_rate 是车位出租率（原误标为车位使用率），五项停车指标与之并列。
  it("parkingRateLabeledRentalAndFiveParkingKpisShown：车位出租率正名，五项停车指标并列展示", async () => {
    renderPage();
    await waitFor(() => expect(screen.queryByTestId("occupancy-parking-utilization")).not.toBeNull());
    expect(formatMetricName("occupancy.parking_rate")).toBe("车位出租率");
    expect(formatMetricName("parking.utilization_rate")).toBe("车位使用率");
    expect(screen.getByTestId("occupancy-parking-rate").textContent).toBe("65.00%");
    expect(screen.getByTestId("occupancy-parking-utilization").textContent).toBe("60.00%");
    expect(screen.getByTestId("occupancy-parking-turnover").textContent).toBe("0.27 次");
    expect(screen.getByTestId("occupancy-parking-revenue").textContent).toBe("21,000.00 元");
    expect(screen.getByTestId("occupancy-parking-credit-share").textContent).toBe("25.00%");
    expect(document.body.textContent).toContain("用了停车抵免券的临停离场车次÷临停离场车次");
    expect(screen.getByTestId("occupancy-parking-avg-stay").textContent).toBe("84.0 分钟");
  });

  it("点“空置面积”→ URL 带 ?kpi=vacant，聚焦只剩空置铺位表", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("occupancy-kpi-vacant")).toBeTruthy());
    fireEvent.click(screen.getByTestId("occupancy-kpi-vacant"));
    expect(window.location.search).toContain("kpi=vacant");
    expect(screen.getByTestId("occupancy-kpi-focus-banner").textContent).toContain("正在查看：空置铺位明细（2）");
    expect(screen.getByTestId("occupancy-vacant-table")).toBeTruthy();
    expect(screen.queryByTestId("occupancy-expiring-table")).toBeNull();
    expect(screen.queryByTestId("occupancy-summary")).toBeNull();
  });

  it("点“90 天内到期”→ 聚焦只剩到期预警表", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("occupancy-kpi-expiring")).toBeTruthy());
    fireEvent.click(screen.getByTestId("occupancy-kpi-expiring"));
    expect(window.location.search).toContain("kpi=expiring");
    expect(screen.getByTestId("occupancy-kpi-focus-banner").textContent).toContain("正在查看：到期预警（1）");
    expect(screen.getByTestId("occupancy-expiring-table")).toBeTruthy();
    expect(screen.queryByTestId("occupancy-vacant-table")).toBeNull();
  });

  it("聚焦点「返回全部」→ 参数清除，恢复完整页面", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("occupancy-kpi-vacant")).toBeTruthy());
    fireEvent.click(screen.getByTestId("occupancy-kpi-vacant"));
    fireEvent.click(screen.getByTestId("occupancy-kpi-focus-clear"));
    expect(window.location.search).not.toContain("kpi=");
    expect(screen.queryByTestId("occupancy-kpi-focus-banner")).toBeNull();
    expect(screen.getByTestId("occupancy-summary")).toBeTruthy();
    expect(screen.getByTestId("occupancy-vacant-table")).toBeTruthy();
    expect(screen.getByTestId("occupancy-expiring-table")).toBeTruthy();
  });

  it("带参直链进入 → 直接呈现聚焦视图", async () => {
    window.history.replaceState({}, "", "/admin/analytics/occupancy?kpi=expiring");
    renderPage();
    await waitFor(() => expect(screen.getByTestId("occupancy-kpi-focus-banner")).toBeTruthy());
    expect(screen.getByTestId("occupancy-expiring-table")).toBeTruthy();
    expect(screen.queryByTestId("occupancy-vacant-table")).toBeNull();
  });
});

describe("OccupancyAnalyticsPage 行明细抽屉（整行可点·日期中文·零英文枚举）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/analytics/occupancy");
  });

  it("点空置铺位行 → 抽屉含中文类型/状态+面积，无英文枚举", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("occupancy-vacant-row-sp-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("occupancy-vacant-row-sp-1"));
    const text = screen.getByTestId("row-detail-drawer").textContent ?? "";
    expect(text).toContain("A101");
    expect(text).toContain("商铺");
    expect(text).toContain("空置");
    expect(text).not.toContain("shop");
    expect(text).not.toContain("vacant");
  });

  it("点到期合同行 → 抽屉含中文到期日+合同 TraceLink，不直出 ISO", async () => {
    const navigateTo = vi.fn();
    const props: AdminPageProps = {
      api: makeApi(),
      user: { id: "u1", username: "admin", accountType: "platform_admin" },
      setActionResult: vi.fn(),
      setGlobalError: vi.fn(),
      effectivePermissions: ADMIN_PERMS,
      navigateTo,
    };
    render(<OccupancyAnalyticsPage {...props} />);
    await waitFor(() => expect(screen.getByTestId("occupancy-expiring-row-c-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("occupancy-expiring-row-c-1"));
    const drawer = screen.getByTestId("row-detail-drawer");
    const text = drawer.textContent ?? "";
    expect(text).toContain("商户甲");
    expect(text).toContain("2026年8月1日");
    expect(text).not.toContain("2026-08-01");
    // 抽屉内合同引用为可点 TraceLink（navigateTo 存在时才渲染为链接）。
    expect(drawer.querySelector('[data-testid="trace-link-ADM-CONT-001-c-1"]')).toBeTruthy();
  });

  it("点到期合同 TraceLink → 下钻、不弹抽屉（stopPropagation）", async () => {
    const navigateTo = vi.fn();
    const props: AdminPageProps = {
      api: makeApi(),
      user: { id: "u1", username: "admin", accountType: "platform_admin" },
      setActionResult: vi.fn(),
      setGlobalError: vi.fn(),
      effectivePermissions: ADMIN_PERMS,
      navigateTo,
    };
    render(<OccupancyAnalyticsPage {...props} />);
    await waitFor(() => expect(screen.getByTestId("trace-link-ADM-CONT-001-c-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("trace-link-ADM-CONT-001-c-1"));
    expect(navigateTo).toHaveBeenCalled();
    expect(screen.queryByTestId("row-detail-drawer")).toBeNull();
  });

  it("点空置铺位行 → Esc 关闭抽屉", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("occupancy-vacant-row-sp-2")).toBeTruthy());
    fireEvent.click(screen.getByTestId("occupancy-vacant-row-sp-2"));
    expect(screen.getByTestId("row-detail-drawer")).toBeTruthy();
    fireEvent.keyDown(window, { key: "Escape" });
    await waitFor(() => expect(screen.queryByTestId("row-detail-drawer")).toBeNull());
  });
});

// 第十八批 EO 段 584-R2（BSM:1840「总控上每一张汇总卡片都能点开看明细」；PGM:276）：停车五张卡点开是该指标同一营业日的明细，数字与明细同源。
describe("OccupancyAnalyticsPage 停车五张卡点开看明细", () => {
  const CARDS: Array<[string, string, number, string, string]> = [
    ["utilization", "parking.utilization_rate", 0.5, "50.00%", "60.00%"],
    ["turnover", "parking.daily_turnover", 1.5, "1.50 次", "0.27 次"],
    ["revenue", "parking.revenue", 12345, "123.45 元", "21,000.00 元"],
    ["credit-share", "parking.credit_share", 0.1, "10.00%", "25.00%"],
    ["avg-stay", "parking.avg_stay_minutes", 30, "30.0 分钟", "84.0 分钟"],
  ];

  function renderCards(detailFails = false) {
    const navigateTo = vi.fn();
    const get = vi.fn(async (url: string): Promise<unknown> => {
      if (url.includes("/dashboards/leasing")) return { businessDate: DASHBOARD.business_date, metrics: DASHBOARD.metrics };
      if (url.includes("/metric-detail")) {
        if (detailFails) throw new Error("forbidden");
        return { summaryValue: CARDS.find(([, metric]) => url.includes(`metric=${metric}&`))?.[2], columns: [], rows: [], totalRows: 0 };
      }
      return url.includes("/parking-rental") ? { spaces: [], staffVehicles: [] } : [];
    });
    render(<OccupancyAnalyticsPage api={{ get } as unknown as AdminPageProps["api"]} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} navigateTo={navigateTo} />);
    return navigateTo;
  }

  it("点数字跳到指标明细，带同一营业日；卡片数字＝明细合计", async () => {
    const navigateTo = renderCards();
    for (const [id, metric, , shown] of CARDS) {
      await waitFor(() => expect(screen.queryByTestId(`occupancy-parking-${id}`)?.textContent).toBe(shown));
      fireEvent.click(screen.getByTestId(`occupancy-parking-${id}`));
      expect(navigateTo).toHaveBeenLastCalledWith("ADM-ANA-012", `${metric}|2026-07-04|2026-07-04`);
      expect(screen.getByTestId(`occupancy-metric-detail-${id}`)).toBeTruthy();
    }
  });

  it("明细取不到：照旧显示看板快照值，不出「完整明细」", async () => {
    renderCards(true);
    for (const [id, , , , snapshot] of CARDS) {
      await waitFor(() => expect(screen.queryByTestId(`occupancy-parking-${id}`)?.textContent).toBe(snapshot));
      expect(screen.queryByTestId(`occupancy-metric-detail-${id}`)).toBeNull();
    }
  });
});
