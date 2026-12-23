// 文件版本：V0.01
import type React from "react";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { beforeEach, describe, expect, it, vi } from "vitest";

import { BusinessAnalyticsPage } from "./BusinessAnalyticsPage";
import { EnergyAnalyticsPage } from "./EnergyAnalyticsPage";
import { OccupancyAnalyticsPage } from "./OccupancyAnalyticsPage";
import { OverviewPage } from "./OverviewPage";
import { ReceivablesAnalyticsPage } from "./ReceivablesAnalyticsPage";
import { WorkOrderSlaPage } from "./WorkOrderSlaPage";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState } from "../types";

// 第十八批 EO 段 486-R3（PGM:448「全平台合计只给平台管理员和勾选了「可以查看全部项目」的人看；只逐个勾选了项目的人，只能分别查看被选中项目各自的数据」；
// BSM:1840 每张汇总卡片都能点开看明细）：六个看板页一次看一个综合体，选中的综合体同时给看板、同页明细和卡片取数。

const PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
const BOTH = [{ id: "org_a", name: "甲综合体" }, { id: "org_b", name: "乙综合体" }];
const DAY = "2026-07-17";
const ONLY_PLATFORM = { value: null, note: "本指标只有全平台合计" };
const SNAPSHOTS = [
  ["revenue.per_sqm", "platform", null, 900], ["revenue.ticket", "platform", null, 300], ["revenue.bar", "platform", null, 300],
  ["revenue.per_sqm", "project", "org_a", 500], ["revenue.ticket", "project", "org_a", 100], ["revenue.bar", "project", "org_a", 100],
  ["revenue.per_sqm", "project", "org_b", 700], ["revenue.ticket", "project", "org_b", 100], ["revenue.bar", "project", "org_b", 200],
].map(([metricKey, segmentType, segmentId, actualValue], index) => ({
  snapshotId: `s${index}`, metricKey, segmentType, segmentId, actualValue, domain: "revenue", businessDate: DAY, baselineValue: 1, varianceRate: 0,
}));

/** whole＝能看全平台的人：没带综合体时响应的 projectId 为空；其余人默认看 org_a。 */
function mount(Page: React.ComponentType<AdminPageProps>, { whole = false, projects = BOTH }: { whole?: boolean; projects?: typeof BOTH } = {}) {
  const get = vi.fn(async (url: string): Promise<unknown> => {
    const asked = new URL(url, "http://x").searchParams.get("project_id");
    const projectId = asked ?? (whole ? null : "org_a");
    const scope = { projectId, projectName: projects.find((project) => project.id === projectId)?.name ?? null, projects };
    if (url.includes("/dashboards/")) {
      const gone = projectId ? ONLY_PLATFORM : { value: 9 };
      return { ...scope, businessDate: DAY, metrics: {
        "revenue.ticket": { value: 1 }, "member.new": gone, "risk.pending_review": gone, "revenue.thirdparty": gone, "mwo.backlog": gone,
      } };
    }
    if (url.includes("/traffic-hourly")) return { ...scope, businessDate: DAY, buckets: [] };
    if (url.includes("/metric-detail")) return { summaryValue: projectId === "org_b" ? 300 : projectId ? 100 : 400, columns: [], rows: [], totalRows: 0 };
    if (url.includes("/business-metric-snapshots")) return SNAPSHOTS;
    return [];
  });
  const navigateTo = vi.fn();
  render(<Page
    api={{ get, getPaged: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 10 }), post: vi.fn(), put: vi.fn(), patch: vi.fn(), delete: vi.fn() } as unknown as AdminApiClient}
    user={{ id: "u1", username: "staff", accountType: "platform_admin" }} effectivePermissions={PERMS}
    setActionResult={vi.fn()} setGlobalError={vi.fn()} navigateTo={navigateTo} />);
  /** 含该片段的请求各自带的综合体（没带写空串），去重。 */
  const asked = (part: string) => [...new Set(get.mock.calls.map(([url]) => url).filter((url) => url.includes(part))
    .map((url) => new URL(url, "http://x").searchParams.get("project_id") ?? ""))];
  return { get, navigateTo, asked };
}

const selected = () => (screen.queryByTestId("dashboard-project-select") as HTMLSelectElement | null)?.value;

beforeEach(() => window.history.replaceState({}, "", "/admin/analytics"));

describe("看板选综合体", () => {
  it.each<[string, React.ComponentType<AdminPageProps>, string, string[]]>([
    ["总控驾驶舱", OverviewPage, "/dashboards/p0-overview", ["metric=revenue.ticket", "metric=revenue.bar", "metric=traffic.amusement", "metric=verify.done",
      "metric=finance.ar_balance", "metric=supply.received", "metric=risk.manual_backfill"]],
    ["出租与到期", OccupancyAnalyticsPage, "/dashboards/leasing", ["/vacant-spaces", "/expiring-contracts", "/rent-to-sales", "/parking-rental", "metric=parking.revenue"]],
    ["能耗分析", EnergyAnalyticsPage, "/dashboards/energy", ["/abnormal-readings", "metric=energy.total_electricity", "metric=energy.electricity_per_sqm"]],
    ["欠费与回款", ReceivablesAnalyticsPage, "/dashboards/finance", ["/debtors", "metric=finance.ar_balance", "metric=finance.ar_balance_aging90p"]],
    ["工单时效", WorkOrderSlaPage, "/dashboards/facility", ["/overdue-orders?limit", "source=merchant"]],
    ["经营分析", BusinessAnalyticsPage, "/traffic-hourly", ["metric=revenue.bar"]],
  ])("%s：默认看响应里的综合体；换一个后看板、同页明细与卡片取数都按新选的来", async (_name, Page, board, details) => {
    const { get, asked } = mount(Page);
    await waitFor(() => expect(selected()).toBe("org_a"));
    await waitFor(() => { for (const part of details) expect([part, asked(part)]).toEqual([part, ["org_a"]]); });

    get.mockClear();
    fireEvent.change(screen.getByTestId("dashboard-project-select"), { target: { value: "org_b" } });
    await waitFor(() => { for (const part of [board, ...details]) expect([part, asked(part)]).toEqual([part, ["org_b"]]); });
    await waitFor(() => expect(selected()).toBe("org_b"));
  });

  it("能看全平台的人：第一项是全平台合计，选回它后请求不带综合体", async () => {
    const { get, asked } = mount(OverviewPage, { whole: true });
    await waitFor(() => expect(within(screen.getByTestId("admin-overview")).queryAllByRole("option").map((option) => option.textContent))
      .toEqual(["全平台合计", "甲综合体", "乙综合体"]));
    expect(selected()).toBe("");
    fireEvent.change(screen.getByTestId("dashboard-project-select"), { target: { value: "org_b" } });
    await waitFor(() => expect(asked("metric=revenue.ticket")).toContain("org_b"));
    await waitFor(() => expect(selected()).toBe("org_b"));

    get.mockClear();
    fireEvent.change(screen.getByTestId("dashboard-project-select"), { target: { value: "" } });
    await waitFor(() => expect(asked("metric=revenue.ticket")).toEqual([""]));
    expect(asked("/dashboards/p0-overview")).toEqual([""]);
    expect(selected()).toBe("");
  });

  it("总控改了结束日、没点筛选就换综合体：填着的日期一起生效，看板、卡片取数与已筛选文字同一天", async () => {
    const { get } = mount(OverviewPage);
    await waitFor(() => expect(selected()).toBe("org_a"));
    const pickEnd = (day: string) => {
      fireEvent.click(screen.getByTestId("overview-date-to"));
      fireEvent.click(screen.getByRole("button", { name: day }));
    };
    const ends = (part: string) => [...new Set(get.mock.calls.map(([url]) => url).filter((url) => url.includes(part) && url.includes("project_id=org_b"))
      .map((url) => new URL(url, "http://x").searchParams.get("to")))];
    const applied = () => screen.queryByTestId("overview-date-applied")?.textContent;
    pickEnd("15");
    fireEvent.click(screen.getByTestId("overview-date-apply"));
    await waitFor(() => expect(applied()).toMatch(/-15$/));

    pickEnd("20");
    fireEvent.change(screen.getByTestId("dashboard-project-select"), { target: { value: "org_b" } });
    await waitFor(() => expect(ends("metric=revenue.ticket")).toHaveLength(1));
    expect(ends("/dashboards/p0-overview")).toEqual([expect.stringMatching(/-20$/)]);
    expect(ends("metric=revenue.ticket")).toEqual(ends("/dashboards/p0-overview"));
    expect(applied()).toMatch(/-20$/);
  });

  it("不能看全平台的人：没有全平台合计这一项", async () => {
    mount(OverviewPage);
    await waitFor(() => expect(selected()).toBe("org_a"));
    expect(screen.queryByRole("option", { name: "全平台合计" })).toBeNull();
  });

  it("只有一个综合体：不出下拉，写明当前综合体", async () => {
    mount(OverviewPage, { projects: BOTH.slice(0, 1) });
    await waitFor(() => expect(screen.queryByTestId("dashboard-project-current")?.textContent).toBe("当前综合体：甲综合体"));
    expect(selected()).toBeUndefined();
  });

  it("能看全平台但只有一个综合体：什么都不多出", async () => {
    mount(OverviewPage, { whole: true, projects: BOTH.slice(0, 1) });
    await waitFor(() => expect(screen.queryByTestId("overview-kpi-ticket")).not.toBeNull());
    expect(screen.queryByTestId("dashboard-project-current")).toBeNull();
    expect(selected()).toBeUndefined();
  });

  it("综合体口径：只有全平台合计的四项显示「—」和说明、不取明细；票务收入的完整明细带着综合体", async () => {
    const { asked, navigateTo } = mount(OverviewPage);
    await waitFor(() => expect(screen.queryByTestId("overview-metric-detail-ticket")).not.toBeNull());
    fireEvent.click(screen.getByTestId("overview-metric-detail-ticket"));
    expect(navigateTo).toHaveBeenLastCalledWith("ADM-ANA-012", `revenue.ticket|${DAY}|${DAY}|org_a`);
    for (const [card, metric] of [["member", "member.new"], ["risk", "risk.pending_review"], ["thirdparty", "revenue.thirdparty"], ["recondiff", "finance.recon_diff_count"]]) {
      expect(screen.getByTestId(`overview-kpi-${card}-value`).textContent).toBe("—");
      expect(screen.getByTestId(`overview-kpi-${card}`).textContent).toContain("本指标只有全平台合计");
      expect(screen.queryByTestId(`overview-metric-detail-${card}`)).toBeNull();
      expect(asked(`metric=${metric}`)).toEqual([]);
    }
    // 量对比柱不把没有的两项画成 0。
    expect(screen.queryByTestId("overview-volume-bar-member.new")).toBeNull();
  });

  it("经营分析：坪效、酒吧与票务占比取所选综合体的数", async () => {
    mount(BusinessAnalyticsPage);
    await waitFor(() => expect(screen.queryByTestId("business-analytics-per-sqm-value")?.textContent).toBe("5 元/㎡"));
    await waitFor(() => expect(screen.getByTestId("business-analytics-category-share-note").textContent).toContain("酒吧 50.0%"));
    fireEvent.change(screen.getByTestId("dashboard-project-select"), { target: { value: "org_b" } });
    await waitFor(() => expect(screen.queryByTestId("business-analytics-per-sqm-value")?.textContent).toBe("7 元/㎡"));
    await waitFor(() => expect(screen.getByTestId("business-analytics-category-share-note").textContent).toContain("酒吧 75.0%"));
  });

  it("工单时效：综合体口径下商户工单三项写明没有数的原因", async () => {
    mount(WorkOrderSlaPage);
    await waitFor(() => expect(screen.queryByTestId("mwo-sla-project-note")?.textContent).toContain("本指标只有全平台合计"));
    expect(screen.getByTestId("mwo-backlog").textContent).toBe("—");
  });
});
