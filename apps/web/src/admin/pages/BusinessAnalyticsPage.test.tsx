import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import { BusinessAnalyticsPage } from "./BusinessAnalyticsPage";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState } from "../types";

const SNAPSHOTS = [
  { snapshotId: "s1", metricKey: "revenue.bar", domain: "revenue", businessDate: "2026-07-01", actualValue: 100, baselineValue: 90, varianceRate: 0.1, trendDirection: "up", segmentType: "platform" },
];

const EXISTING_LOCKS = [
  { id: "brl-1", projectId: null, domain: "all", operatorNote: "上周复盘锁定", metricCount: 5, lockedBy: "admin", lockedAt: "2026-07-01T09:30:00Z", idempotencyKey: "k1" },
];

// V216：按路径返回不同数据；review-locks 返回已锁定列表，其它返回快照/空。
function getResolver() {
  return vi.fn().mockImplementation((path: string) => {
    if (path.includes("/analytics/review-locks")) return Promise.resolve(EXISTING_LOCKS);
    if (path.includes("/analytics/business-metric-snapshots")) return Promise.resolve(SNAPSHOTS);
    if (path.includes("/analytics/traffic-hourly")) return Promise.resolve({ buckets: [] });
    return Promise.resolve([]);
  });
}

function makeApi(get = getResolver(), post = vi.fn().mockResolvedValue({ id: "brl-new" })): AdminApiClient {
  return {
    get,
    getPaged: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 10 }),
    post,
    put: vi.fn().mockResolvedValue({}),
    patch: vi.fn().mockResolvedValue({}),
    delete: vi.fn().mockResolvedValue({}),
  };
}

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

function renderPage(api: AdminApiClient) {
  const fullProps: AdminPageProps = {
    api,
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS,
  };
  render(<BusinessAnalyticsPage {...fullProps} />);
}

describe("BusinessAnalyticsPage 复盘锁定真落库(V216)", () => {
  it("加载时读回已锁定复盘并展示(刷新后仍可见)", async () => {
    const get = getResolver();
    renderPage(makeApi(get));
    await waitFor(() => expect(get).toHaveBeenCalledWith("/api/v1/analytics/review-locks"));
    await waitFor(() => expect(screen.getByTestId("business-analytics-review-locks-list")).toBeTruthy());
    expect(screen.getByTestId("business-analytics-review-locks-list").textContent).toContain("上周复盘锁定");
    // 修复项 F11（PGM:287；18BE 控制席判定①）：锁定时间按北京时间显示（09:30Z），不再原样截取 UTC 时刻。
    expect(screen.getByTestId("business-analytics-review-locks-list").textContent).toContain("2026年7月1日 17:30");
    expect(screen.getByTestId("business-analytics-review-locks-list").textContent).not.toContain("2026-07-01 09:30");
  });

  it("锁定按钮调用 POST /review-locks(带幂等键),成功后刷新(引导式:入口→确认→提交)", async () => {
    const post = vi.fn().mockResolvedValue({ id: "brl-new" });
    renderPage(makeApi(getResolver(), post));
    // 引导式 phase-9：先点主按钮开弹窗，翻到确认页再点提交（默认复盘说明已带值）。
    await waitFor(() => expect(screen.getByTestId("business-analytics-lock-open")).toBeTruthy());
    fireEvent.click(screen.getByTestId("business-analytics-lock-open"));
    fireEvent.change(screen.getByTestId("business-analytics-lock-note"), { target: { value: "总控周会复盘" } });
    fireEvent.click(screen.getByTestId("business-analytics-lock-guided-next"));
    await waitFor(() => expect(screen.getByTestId("business-analytics-lock-guided-summary")).toBeTruthy());
    fireEvent.click(screen.getByTestId("business-analytics-lock-snapshot"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(
      "/api/v1/analytics/review-locks",
      expect.objectContaining({ operatorNote: expect.any(String), domain: "all", idempotencyKey: expect.stringContaining("review-lock-") }),
    ));
  });

  it("复盘说明为空时步内拦截不发请求,弹窗内提示错误", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(getResolver(), post));
    await waitFor(() => expect(screen.getByTestId("business-analytics-lock-open")).toBeTruthy());
    fireEvent.click(screen.getByTestId("business-analytics-lock-open"));
    fireEvent.change(screen.getByTestId("business-analytics-lock-note"), { target: { value: "   " } });
    fireEvent.click(screen.getByTestId("business-analytics-lock-guided-next"));
    await waitFor(() => expect(screen.getByTestId("business-analytics-lock-guided-error")).toBeTruthy());
    expect(screen.queryByTestId("business-analytics-lock-guided-summary")).toBeNull();
    expect(post).not.toHaveBeenCalled();
  });
});

describe("BusinessAnalyticsPage 分组列英文枚举业务化", () => {
  it("非平台口径分组的 segmentType 渲染为中文（project→项目），不直出英文码", async () => {
    const get = vi.fn().mockImplementation((path: string) => {
      if (path.includes("/analytics/review-locks")) return Promise.resolve([]);
      if (path.includes("/analytics/business-metric-snapshots")) {
        return Promise.resolve([
          { snapshotId: "s2", metricKey: "revenue.bar", domain: "bar", businessDate: "2026-07-01", actualValue: 100, baselineValue: 90, varianceRate: 0.1, trendDirection: "up", segmentType: "project", segmentId: "pj-1" },
        ]);
      }
      if (path.includes("/analytics/traffic-hourly")) return Promise.resolve({ buckets: [] });
      return Promise.resolve([]);
    });
    renderPage(makeApi(get));
    await waitFor(() => expect(screen.getByTestId("business-analytics-table")).toBeTruthy());
    const table = screen.getByTestId("business-analytics-table").textContent ?? "";
    expect(table).toContain("项目:pj-1");
    expect(table).not.toContain("project:pj-1");
  });

  // 第十八批 DB 段 J439-21（已-15「改成店名、人名、单号、百分比」、规矩 40）：项目段分组写项目名称；取不到照旧写编号（上一条）。
  // 第十八批 EO 段 588-R1：后端给出店名、「店名｜综合体名」时照写。
  it("项目段分组写项目名称，商户段写店名，商户分项目段写「店名｜综合体名」", async () => {
    const get = vi.fn().mockImplementation((path: string) => {
      if (path.includes("/analytics/review-locks")) return Promise.resolve([]);
      if (path.includes("/analytics/business-metric-snapshots")) {
        return Promise.resolve([
          { snapshotId: "s6", metricKey: "revenue.bar", domain: "bar", businessDate: "2026-07-01", actualValue: 100, baselineValue: 90, varianceRate: 0.1, trendDirection: "up", segmentType: "project", segmentId: "pj-1", segmentName: "甲综合体" },
          { snapshotId: "s7", metricKey: "revenue.net", domain: "finance", businessDate: "2026-07-01", actualValue: 100, baselineValue: 90, varianceRate: 0.1, trendDirection: "up", segmentType: "merchant", segmentId: "m-1", segmentName: "小面馆" },
          { snapshotId: "s8", metricKey: "revenue.net", domain: "finance", businessDate: "2026-07-01", actualValue: 100, baselineValue: 90, varianceRate: 0.1, trendDirection: "up", segmentType: "merchant_project", segmentId: "m-1|pj-1", segmentName: "小面馆｜甲综合体" },
        ]);
      }
      if (path.includes("/analytics/traffic-hourly")) return Promise.resolve({ buckets: [] });
      return Promise.resolve([]);
    });
    renderPage(makeApi(get));
    await waitFor(() => expect(screen.getByTestId("business-analytics-table").textContent).toContain("项目:甲综合体"));
    expect(screen.getByTestId("business-analytics-row-s7").textContent).toContain("商户:小面馆");
    expect(screen.getByTestId("business-analytics-row-s8").textContent).toContain("商户分项目:小面馆｜甲综合体");
    expect(screen.getByTestId("business-analytics-table").textContent).not.toContain("pj-1");
    expect(screen.getByTestId("business-analytics-table").textContent).not.toContain("m-1");
  });

  // 第十八批 EO 段 487-R1（PGM:540「在看板单独标注「已签待交」」；ENUM:259）：改前写「已签待入驻面积」。
  it("occupancy.signed_pending_area 显示为「已签待交面积」", async () => {
    const get = vi.fn().mockImplementation((path: string) => {
      if (path.includes("/analytics/business-metric-snapshots")) {
        return Promise.resolve([
          { snapshotId: "s9", metricKey: "occupancy.signed_pending_area", domain: "leasing", businessDate: "2026-07-01", actualValue: 3, baselineValue: 0, varianceRate: 0, trendDirection: "flat", segmentType: "platform" },
        ]);
      }
      if (path.includes("/analytics/traffic-hourly")) return Promise.resolve({ buckets: [] });
      return Promise.resolve([]);
    });
    renderPage(makeApi(get));
    await waitFor(() => expect(screen.queryByTestId("business-analytics-table")?.textContent).toContain("已签待交面积"));
  });

  it("18F 第 80 条：商户分项目段渲染为「商户分项目:商户|项目」，不直出 merchant_project", async () => {
    const get = vi.fn().mockImplementation((path: string) => {
      if (path.includes("/analytics/review-locks")) return Promise.resolve([]);
      if (path.includes("/analytics/business-metric-snapshots")) {
        return Promise.resolve([
          { snapshotId: "s3", metricKey: "revenue.contract_rent", domain: "finance", businessDate: "2026-07-01", actualValue: 100, baselineValue: 90, varianceRate: 0.1, trendDirection: "up", segmentType: "merchant_project", segmentId: "m-1|pj-1" },
        ]);
      }
      if (path.includes("/analytics/traffic-hourly")) return Promise.resolve({ buckets: [] });
      return Promise.resolve([]);
    });
    renderPage(makeApi(get));
    await waitFor(() => expect(screen.queryByTestId("business-analytics-table")?.textContent).toContain("商户分项目:m-1|pj-1"));
    expect(screen.getByTestId("business-analytics-table").textContent).not.toContain("merchant_project");
  });

  it("第 147 条：核销拒绝数快照 verify.rejected 显示为「核销拒绝数」，不直出指标码", async () => {
    const get = vi.fn().mockImplementation((path: string) => {
      if (path.includes("/analytics/review-locks")) return Promise.resolve([]);
      if (path.includes("/analytics/business-metric-snapshots")) {
        return Promise.resolve([
          { snapshotId: "s4", metricKey: "verify.rejected", domain: "ticketing", businessDate: "2026-07-01", actualValue: 3, baselineValue: 0, varianceRate: 0, trendDirection: "flat", segmentType: "platform" },
        ]);
      }
      if (path.includes("/analytics/traffic-hourly")) return Promise.resolve({ buckets: [] });
      return Promise.resolve([]);
    });
    renderPage(makeApi(get));
    await waitFor(() => expect(screen.queryByTestId("business-analytics-table")?.textContent).toContain("核销拒绝数"));
    expect(screen.getByTestId("business-analytics-table").textContent).not.toContain("verify.rejected");
  });

  it("第 147 条 147-R2：权益发放数快照 verify.issued 显示为「权益发放数」，不直出指标码", async () => {
    const get = vi.fn().mockImplementation((path: string) => {
      if (path.includes("/analytics/review-locks")) return Promise.resolve([]);
      if (path.includes("/analytics/business-metric-snapshots")) {
        return Promise.resolve([
          { snapshotId: "s5", metricKey: "verify.issued", domain: "ticketing", businessDate: "2026-07-01", actualValue: 5, baselineValue: 0, varianceRate: 0, trendDirection: "flat", segmentType: "platform" },
        ]);
      }
      if (path.includes("/analytics/traffic-hourly")) return Promise.resolve({ buckets: [] });
      return Promise.resolve([]);
    });
    renderPage(makeApi(get));
    await waitFor(() => expect(screen.queryByTestId("business-analytics-table")?.textContent).toContain("权益发放数"));
    expect(screen.getByTestId("business-analytics-table").textContent).not.toContain("verify.issued");
  });
});

describe("BusinessAnalyticsPage 行明细抽屉（整行可点·域/趋势/风险/状态中文）", () => {
  function richResolver() {
    return vi.fn().mockImplementation((path: string) => {
      if (path.includes("/analytics/review-locks")) return Promise.resolve([]);
      if (path.includes("/analytics/business-metric-snapshots")) return Promise.resolve(SNAPSHOTS);
      if (path.includes("/analytics/traffic-hourly")) return Promise.resolve({ buckets: [] });
      if (path.includes("/analytics/metric-definitions")) {
        return Promise.resolve([{ metricKey: "revenue.bar", domain: "bar", unit: "元", calculationNote: "酒水实收合计", status: "active" }]);
      }
      if (path.includes("/analytics/metric-anomalies")) {
        return Promise.resolve([{ id: "an-1", metricKey: "revenue.bar", riskLevel: "high", observedValue: 100, expectedValue: 200, summary: "环比骤降", status: "open", detectedAt: "2026-07-02T10:00:00Z" }]);
      }
      return Promise.resolve([]);
    });
  }

  it("点指标快照行 → 抽屉含中文域/趋势/口径快照值，无英文枚举", async () => {
    renderPage(makeApi(richResolver()));
    await waitFor(() => expect(screen.getByTestId("business-analytics-row-s1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("business-analytics-row-s1"));
    const text = screen.getByTestId("row-detail-drawer").textContent ?? "";
    expect(text).toContain("上升"); // trendDirection up
    expect(text).toContain("平台"); // segmentType platform
    expect(text).not.toContain("up");
    expect(text).not.toContain("platform");
  });

  it("点指标定义行 → 抽屉含中文状态（启用），无 active 原码", async () => {
    renderPage(makeApi(richResolver()));
    await waitFor(() => expect(screen.getByTestId("business-analytics-definition-row-revenue.bar")).toBeTruthy());
    expect(screen.getByTestId("business-analytics-definition-row-revenue.bar").textContent).toContain("酒水实收合计");
    fireEvent.click(screen.getByTestId("business-analytics-definition-row-revenue.bar"));
    const text = screen.getByTestId("row-detail-drawer").textContent ?? "";
    expect(text).toContain("酒水实收合计");
    expect(text).toContain("启用");
    expect(text).not.toContain("active");
  });

  it("点异常指标行 → 抽屉含中文风险（高）/状态（待处置）+中文时间，无英文枚举与 ISO", async () => {
    renderPage(makeApi(richResolver()));
    await waitFor(() => expect(screen.getByTestId("business-analytics-anomaly-row-an-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("business-analytics-anomaly-row-an-1"));
    const text = screen.getByTestId("row-detail-drawer").textContent ?? "";
    expect(text).toContain("高");
    expect(text).toContain("待处置");
    expect(text).toContain("环比骤降");
    expect(text).not.toContain("high");
    expect(text).not.toContain("open");
    expect(text).not.toContain("2026-07-02T");
  });

  it("点异常指标行 → Esc 关闭抽屉", async () => {
    renderPage(makeApi(richResolver()));
    await waitFor(() => expect(screen.getByTestId("business-analytics-anomaly-row-an-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("business-analytics-anomaly-row-an-1"));
    expect(screen.getByTestId("row-detail-drawer")).toBeTruthy();
    fireEvent.keyDown(window, { key: "Escape" });
    await waitFor(() => expect(screen.queryByTestId("row-detail-drawer")).toBeNull());
  });
});

// 第十八批 BA 段第 267 条 267-R3（PGM:287）：页头说明与边界说明不写英文 BI；AI 照 PGM:532「本地 AI 大模型」原词保留。
describe("BusinessAnalyticsPage 说明文字不出现英文 BI（第 267 条）", () => {
  it("边界说明写「商业智能」，整页不含 BI", async () => {
    renderPage(makeApi());
    await waitFor(() => expect(screen.getByTestId("business-analytics-boundary").textContent).toContain("商业智能"));
    expect(document.body.textContent).not.toMatch(/(^|[^A-Za-z])BI([^A-Za-z]|$)/);
  });

  // 第十八批 BA 段收尾复核修正（PGM:287）：趋势卡与品类占比标题写「对比」，不写英文 vs。
  it("趋势卡与品类占比标题写「对比」，整页不含 vs", async () => {
    renderPage(makeApi());
    await waitFor(() => expect(screen.getByTestId("business-analytics-category-share").textContent).toContain("酒吧对比票务实收"));
    expect(document.body.textContent).not.toMatch(/(^|[^A-Za-z])vs([^A-Za-z]|$)/i);
  });
});
