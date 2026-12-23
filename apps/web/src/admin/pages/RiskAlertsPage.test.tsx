import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { RiskAlertsPage } from "./RiskAlertsPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

const ALERTS = [
  { id: "ra-1", alert_type: "staff_behavior", risk_level: "high", object_type: "bar_order", object_id: "o-1", summary: "异常折扣", status: "open" },
  { id: "ra-2", alert_type: "customer_risk", risk_level: "low", object_type: "member", object_id: "m-1", summary: "已处理低风险", status: "resolved" },
];

function envelope(items: unknown[]): Response {
  return new Response(
    JSON.stringify({ success: true, code: "OK", message: "success", data: { items, page: 1, page_size: 50, total: items.length } }),
    { status: 200, headers: { "content-type": "application/json" } },
  );
}

function makeApi(): AdminApi {
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL) => {
    const url = String(input);
    if (url.includes("risk-alerts")) return Promise.resolve(envelope(ALERTS));
    return Promise.resolve(envelope([]));
  }));
  return new AdminApi("test-token");
}

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

function renderPage() {
  const props: AdminPageProps = {
    api: makeApi(),
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS,
  };
  render(<RiskAlertsPage {...props} />);
}

describe("RiskAlertsPage KPI 聚焦视图", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/risk/alerts");
  });

  it("点“高风险” → URL 带 ?kpi=alerts&subset=high，聚焦只剩高风险行且隐藏表单/搜索/KPI卡", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("risk-alerts-kpi-high")).toBeTruthy());
    fireEvent.click(screen.getByTestId("risk-alerts-kpi-high"));
    expect(window.location.search).toContain("kpi=alerts");
    expect(window.location.search).toContain("subset=high");
    expect(screen.getByTestId("risk-alerts-kpi-focus-banner").textContent).toContain("正在查看：高风险（1）");
    expect(screen.getByTestId("risk-alert-select-ra-1")).toBeTruthy();
    expect(screen.queryByTestId("risk-alert-select-ra-2")).toBeNull();
    expect(screen.queryByTestId("risk-alerts-summary")).toBeNull();
    expect(screen.queryByTestId("risk-alert-form")).toBeNull();
    expect(screen.queryByTestId("risk-alerts-search")).toBeNull();
  });

  // 第十八批 EM 段 598-R1（第十八批裁决 104①）：「高风险」卡与点卡表只数没办完的，总表照旧全列。
  it("“高风险”卡与点卡表排除已解决、已忽略的预警", async () => {
    const alerts = [["h-open", "high", "open"], ["h-done", "high", "resolved"], ["c-skip", "critical", "ignored"], ["c-open", "critical", "open"]]
      .map(([id, risk_level, status]) => ({ id, alert_type: "staff_behavior", risk_level, object_type: "bar_order", object_id: "o-1", summary: "预警", status }));
    vi.stubGlobal("fetch", vi.fn().mockImplementation(() => Promise.resolve(envelope(alerts))));
    render(<RiskAlertsPage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
    await waitFor(() => expect(screen.queryByTestId("risk-alerts-kpi-total")?.textContent).toBe("4"));
    expect(screen.getByTestId("risk-alerts-kpi-high").textContent).toBe("2");
    expect(screen.queryByTestId("risk-alert-row-h-done")).not.toBeNull();
    fireEvent.click(screen.getByTestId("risk-alerts-kpi-high"));
    expect(["h-open", "h-done", "c-skip", "c-open"].filter((id) => screen.queryByTestId(`risk-alert-row-${id}`))).toEqual(["h-open", "c-open"]);
  });

  it("点“待处理” → 聚焦只剩未关闭行，点「返回全部」恢复完整页面", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("risk-alerts-kpi-open")).toBeTruthy());
    fireEvent.click(screen.getByTestId("risk-alerts-kpi-open"));
    expect(screen.getByTestId("risk-alerts-kpi-focus-banner").textContent).toContain("正在查看：待处理（1）");
    expect(screen.queryByTestId("risk-alert-select-ra-2")).toBeNull();
    fireEvent.click(screen.getByTestId("risk-alerts-kpi-focus-clear"));
    expect(window.location.search).not.toContain("kpi=");
    expect(screen.getByTestId("risk-alerts-summary")).toBeTruthy();
    expect(screen.getByTestId("risk-alert-select-ra-2")).toBeTruthy();
  });

  it("表格枚举为中文，不含英文枚举码", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("risk-alerts-table")).toBeTruthy());
    const table = screen.getByTestId("risk-alerts-table").textContent ?? "";
    expect(table).toContain("员工行为");
    expect(table).toContain("进行中");
    expect(table).not.toContain("staff_behavior");
    expect(table).not.toContain("open");
  });
});

describe("RiskAlertsPage 行明细抽屉", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/risk/alerts");
  });

  it("点预警行 → 抽屉含该行字段（类型/状态中文），Esc 关闭", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("risk-alert-row-ra-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("risk-alert-row-ra-1"));
    const drawer = screen.getByTestId("row-detail-drawer");
    expect(drawer.textContent).toContain("异常折扣");
    expect(drawer.textContent).toContain("员工行为");
    expect(drawer.textContent).toContain("进行中");
    expect(drawer.textContent).not.toContain("staff_behavior");
    fireEvent.keyDown(window, { key: "Escape" });
    expect(screen.queryByTestId("row-detail-drawer")).toBeNull();
  });

  it("点行内“选择”按钮不触发抽屉（stopPropagation）", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("risk-alert-select-ra-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("risk-alert-select-ra-1"));
    expect(screen.queryByTestId("row-detail-drawer")).toBeNull();
  });
});

// 第十八批 BA 段第 267 条 267-R2、267-R3（PGM:287「……字段名、状态、枚举取值……必须全部为中文」）：
// 「对象 ID」改「对象编号」；对象类型码显示中文，新建预警的对象类型默认中文。
describe("RiskAlertsPage 对象类型与对象编号中文（第 267 条）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/risk/alerts");
  });

  it("表头写「对象编号」，列表、明细与新建表单的对象类型都是中文", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("risk-alert-row-ra-1").textContent).toContain("酒吧订单"));
    const table = screen.getByTestId("risk-alerts-table");
    expect(table.querySelector("thead")?.textContent).toContain("对象编号");
    expect(table.textContent).not.toMatch(/对象 ID|bar_order/);
    fireEvent.click(screen.getByTestId("risk-alert-row-ra-1"));
    expect(screen.getByTestId("row-detail-drawer").textContent).toContain("酒吧订单");
    expect(screen.getByTestId("row-detail-drawer").textContent).not.toMatch(/对象 ID|bar_order/);
    fireEvent.keyDown(window, { key: "Escape" });
    fireEvent.click(screen.getByTestId("risk-alert-create-open"));
    await waitFor(() => expect((screen.getByTestId("risk-alert-object-type") as HTMLInputElement).value).toBe("酒吧订单"));
  });
});

// 第十八批 BA 段收尾复核修正（PGM:287「展示给用户的一切文字，包括……状态、枚举取值……必须全部为中文」）：
// 系统写入的预警类型（AnalyticsService 指标异常转告警 metric_anomaly、WecomConversationService 企业微信违规命中 wecom_risk_hit）显示中文。
describe("RiskAlertsPage 系统写入的预警类型显示中文（第 267 条收尾复核）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/risk/alerts");
  });

  it("预警类型 metric_anomaly、wecom_risk_hit 在列表与明细里显示中文", async () => {
    const alerts = [
      { id: "ra-m", alert_type: "metric_anomaly", risk_level: "high", object_type: "metric_anomaly", object_id: "an-1", summary: "指标异常升级:客流突降", status: "open" },
      { id: "ra-w", alert_type: "wecom_risk_hit", risk_level: "high", object_type: "wecom_message", object_id: "msg-1", summary: "企微违规命中", status: "open" },
    ];
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL) =>
      Promise.resolve(envelope(String(input).includes("risk-alerts") ? alerts : []))));
    render(<RiskAlertsPage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
    await waitFor(() => expect(screen.getByTestId("risk-alert-row-ra-w").textContent).toContain("企业微信违规命中"));
    expect(screen.getByTestId("risk-alert-row-ra-m").textContent).toContain("指标异常");
    expect(screen.getByTestId("risk-alerts-table").textContent).not.toMatch(/metric_anomaly|wecom_risk_hit/);
    fireEvent.click(screen.getByTestId("risk-alert-row-ra-w"));
    expect(screen.getByTestId("row-detail-drawer").textContent).toContain("企业微信违规命中");
    expect(screen.getByTestId("row-detail-drawer").textContent).not.toMatch(/metric_anomaly|wecom_risk_hit/);
  });
});

// 第十八批 BC 段 369-R7（ENUM:217「风险四级 低（进列表）、中（待复核）、高（生成工单+通知主管）、严重（可冻结/停用/强制审批）」）：
// 风险等级列、明细与新建表单按四级名显示低、中、高、严重（normal、suspicious、high、critical），不用通用状态码表的正常、可疑、紧急。
describe("RiskAlertsPage 风险等级按四级名（369-R7）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/risk/alerts");
  });

  it("normal、suspicious、high、critical 显示低、中、高、严重", async () => {
    const levels = ["normal", "suspicious", "high", "critical"];
    const alerts = levels.map((level, index) => ({ id: `ra-l${index}`, alert_type: "staff_behavior", risk_level: level, object_type: "bar_order",
      object_id: `o-${index}`, summary: `等级回归${index}`, status: "open" }));
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL) =>
      Promise.resolve(envelope(String(input).includes("risk-alerts") ? alerts : []))));
    render(<RiskAlertsPage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
    await waitFor(() => expect(screen.getByTestId("risk-alert-row-ra-l3")).toBeTruthy());
    expect(levels.map((_, index) => screen.getByTestId(`risk-alert-row-ra-l${index}`).querySelectorAll("td")[2]?.textContent))
      .toEqual(["低", "中", "高", "严重"]);
    expect(screen.getByTestId("risk-alerts-table").textContent).not.toMatch(/可疑|紧急|正常/);
    fireEvent.click(screen.getByTestId("risk-alert-row-ra-l1"));
    expect(screen.getByTestId("row-detail-drawer").textContent).toContain("风险等级中");
    fireEvent.keyDown(window, { key: "Escape" });
    fireEvent.click(screen.getByTestId("risk-alert-create-open"));
    await waitFor(() => expect(screen.getByTestId("risk-alert-level").textContent).toBe("中高严重"));
  });
});
