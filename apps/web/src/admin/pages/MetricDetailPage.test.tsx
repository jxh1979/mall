import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import { MetricDetailPage } from "./MetricDetailPage";
import { SENSITIVE_PAGE_IDS } from "../adminRoutes";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState, MetricDetailPayload } from "../types";

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

const TICKET_ROWS = [
  { id: "to-1", orderNo: "TK-1", quantity: 1, salesChannel: "online", amountCent: 10000, createdAt: "2026-07-17T10:00:00Z", paidAt: null },
  { id: "to-2", orderNo: "TK-2", quantity: 2, salesChannel: "onsite", amountCent: 2500, createdAt: "2026-07-17T11:00:00Z", paidAt: null },
];

const TICKET_PAYLOAD: MetricDetailPayload = {
  metricKey: "revenue.ticket",
  name: "票务收入",
  valueType: "additive",
  unit: "分",
  caliber: "已支付票务订单实付金额合计（分）。可加口径=区间求和。",
  source: "票务订单台账（实时查询）。",
  part: null,
  from: "2026-07-17",
  to: "2026-07-17",
  dataAsOf: "2026-07-18T02:00:00Z",
  summaryValue: 12500,
  summaryNote: null,
  columns: [
    { key: "orderNo", label: "订单号" },
    { key: "amountCent", label: "实付金额（分）" },
  ],
  rows: TICKET_ROWS,
  page: 1,
  size: 20,
  totalRows: 2,
  traceLinkPageId: "ADM-TKT-003",
  traceLinkColumnKey: "id",
};

const RATIO_PAYLOAD: MetricDetailPayload = {
  ...TICKET_PAYLOAD,
  metricKey: "energy.electricity_per_sqm",
  name: "每平米电耗",
  valueType: "ratio",
  unit: "kWh/㎡",
  part: "numerator",
  summaryValue: 3,
  numeratorValue: 1200,
  denominatorValue: 400,
  columns: [{ key: "consumption", label: "用量（kWh）" }],
  rows: [{ id: "r1", consumption: 1200 }],
  totalRows: 1,
  traceLinkPageId: "ADM-ENE-001",
};

function makeApi(handler: (url: string) => unknown): AdminApiClient {
  return {
    get: vi.fn(async (url: string) => handler(url)),
    getPaged: vi.fn(),
    post: vi.fn(),
    put: vi.fn(),
    patch: vi.fn(),
    delete: vi.fn(),
  } as unknown as AdminApiClient;
}

function renderPage(api: AdminApiClient, focusObjectId?: string, navigateTo = vi.fn()) {
  const props: AdminPageProps = {
    api,
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS,
    navigateTo,
    focusObjectId,
  };
  render(<MetricDetailPage {...props} />);
  return { navigateTo, api };
}

describe("MetricDetailPage 统一明细页（指标登记簿）", () => {
  it("按 focus=metric|from|to 载入：口径说明+合计+明细行，合计=明细行求和（同源一致性）", async () => {
    const api = makeApi(() => TICKET_PAYLOAD);
    renderPage(api, "revenue.ticket|2026-07-17|2026-07-17");

    await waitFor(() => expect(screen.getByTestId("metric-detail-summary")).toBeTruthy());
    // 数字=明细合计：页面顶部合计 == mock 明细行 amountCent 求和。
    const rowSum = TICKET_ROWS.reduce((sum, row) => sum + row.amountCent, 0);
    expect(screen.getByTestId("metric-detail-summary").textContent).toContain(new Intl.NumberFormat("zh-CN").format(rowSum));
    expect(screen.getByTestId("metric-detail-caliber").textContent).toContain("区间求和");
    expect(screen.getByTestId("metric-detail-caliber").textContent).toContain("票务订单台账");
    expect(screen.getByTestId("metric-detail-row-to-1")).toBeTruthy();
    // 行级单据下钻（TraceLink）。
    expect(screen.getByTestId("trace-link-ADM-TKT-003-to-1")).toBeTruthy();
    // 请求带同区间。
    const calledUrl = String((api.get as ReturnType<typeof vi.fn>).mock.calls[0]?.[0] ?? "");
    expect(calledUrl).toContain("metric=revenue.ticket");
    expect(calledUrl).toContain("from=2026-07-17");
    expect(calledUrl).toContain("to=2026-07-17");
  });

  it("比率类分「分子明细/分母明细」两页签，切换分母页签重新取数", async () => {
    const api = makeApi((url) => (url.includes("part=denominator")
      ? { ...RATIO_PAYLOAD, part: "denominator", columns: [{ key: "spaceName", label: "空间" }], rows: [{ id: "sp1", spaceName: "铺位A" }], traceLinkPageId: null, traceLinkColumnKey: null }
      : RATIO_PAYLOAD));
    renderPage(api, "energy.electricity_per_sqm||");

    await waitFor(() => expect(screen.getByTestId("metric-detail-part-tabs")).toBeTruthy());
    expect(screen.getByTestId("metric-detail-ratio-parts").textContent).toContain("1,200");
    fireEvent.click(screen.getByTestId("metric-detail-part-denominator"));
    await waitFor(() => expect(screen.getByText("铺位A")).toBeTruthy());
  });

  it("面包屑可回源页；未选指标时提示从入口进入", async () => {
    const api = makeApi(() => TICKET_PAYLOAD);
    const { navigateTo } = renderPage(api, "revenue.ticket|2026-07-17|2026-07-17");
    await waitFor(() => expect(screen.getByTestId("metric-detail-back")).toBeTruthy());
    fireEvent.click(screen.getByTestId("metric-detail-back"));
    expect(navigateTo).toHaveBeenCalledWith("ADM-OV-001");
  });

  it("直达无 focus：显示指标选择提示，不发请求", () => {
    const api = makeApi(() => TICKET_PAYLOAD);
    renderPage(api, undefined);
    expect(screen.getByTestId("metric-detail-empty")).toBeTruthy();
    expect((api.get as ReturnType<typeof vi.fn>).mock.calls.length).toBe(0);
  });
});

// 第 23 条复核（PGM:687「凡页面上出现上述两类必须强制脱敏内容的，这个页面就是敏感页」「打开敏感页这件事本身也要留痕，记下……这一次看到的是
// 哪些对象（哪个客人、哪个商户、哪些单据）」）：指标明细列出新增会员的脱敏手机号、团体预约的客户姓名，是敏感页，载入后报这一次看到的对象。
describe("MetricDetailPage 敏感页", () => {
  function renderSensitive(payload: MetricDetailPayload, focus: string) {
    const reportViewedObjects = vi.fn();
    render(<MetricDetailPage api={makeApi(() => payload)} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} navigateTo={vi.fn()} focusObjectId={focus}
      reportViewedObjects={reportViewedObjects} />);
    return reportViewedObjects;
  }

  it("新增会员明细（脱敏手机号）按客人报这一次看到的对象；页面列入敏感页清单", async () => {
    const report = renderSensitive({
      ...TICKET_PAYLOAD, metricKey: "member.new", name: "新增会员数", unit: "人",
      columns: [{ key: "maskedPhone", label: "脱敏手机号" }, { key: "id", label: "客人编号" }],
      rows: [{ id: "cus_1", maskedPhone: "138****0001" }, { id: "cus_2", maskedPhone: "139****0002" }], totalRows: 2, traceLinkPageId: "ADM-CUS-001",
    }, "member.new||");

    await waitFor(() => expect(report).toHaveBeenCalledWith("customer", [{ id: "cus_1" }, { id: "cus_2" }]));
    expect(SENSITIVE_PAGE_IDS.has("ADM-ANA-012")).toBe(true);
  });

  it("团体预约明细（客户姓名）按团体预约报；不含两类内容的指标不报", async () => {
    const report = renderSensitive({
      ...TICKET_PAYLOAD, metricKey: "amusement.group_booking_count", name: "团体预约数", unit: "笔",
      columns: [{ key: "customerName", label: "客户" }], rows: [{ id: "agb_1", customerName: "张三" }], totalRows: 1, traceLinkPageId: "ADM-AMU-002",
    }, "amusement.group_booking_count||");
    await waitFor(() => expect(report).toHaveBeenCalledWith("amusement_group_booking", [{ id: "agb_1" }]));

    const ticket = renderSensitive(TICKET_PAYLOAD, "revenue.ticket|2026-07-17|2026-07-17");
    await waitFor(() => expect(screen.getAllByTestId("metric-detail-row-to-1").length).toBeGreaterThan(0));
    expect(ticket).not.toHaveBeenCalled();
  });
});

// 第十八批 Y 段第 181 条 181-R1（ENUM:191「待识别、待处理、待复核、已关闭」）：对账差异笔数明细的状态列按四态中文显示。
describe("MetricDetailPage 对账差异四态", () => {
  it("对账差异笔数明细：状态列四态中文，不直出英文码", async () => {
    const api = makeApi(() => ({ ...TICKET_PAYLOAD, metricKey: "finance.recon_diff_count", name: "对账差异", traceLinkPageId: null, traceLinkColumnKey: "id",
      columns: [{ key: "status", label: "状态" }],
      rows: [{ id: "rd-1", status: "pending_identification" }, { id: "rd-2", status: "pending_handling" }, { id: "rd-3", status: "pending_review" },
        { id: "rd-4", status: "closed" }],
      totalRows: 4 }));
    renderPage(api, "finance.recon_diff_count||");

    await waitFor(() => expect(screen.queryByTestId("metric-detail-row-rd-1")?.textContent).toContain("待识别"));
    expect(screen.getByTestId("metric-detail-row-rd-2").textContent).toContain("待处理");
    expect(screen.getByTestId("metric-detail-row-rd-3").textContent).toContain("待复核");
    expect(screen.getByTestId("metric-detail-row-rd-4").textContent).toContain("已关闭");
  });
});

// 第十八批 AL 段 240-R3（ENUM:192「结算状态 草稿、待复核、已确认、已调整、已归档」；第十八批裁决 54「通票流水（随所属月结单）……按五态显示」）：
// 结算三指标明细的「结算状态」列按列键查五态中文——archived 是「已归档」，不是通用状态表的「已存档」。
describe("MetricDetailPage 结算五态", () => {
  it("结算笔数明细：结算状态列 archived 显示已归档、confirmed 显示已确认", async () => {
    const api = makeApi(() => ({ ...TICKET_PAYLOAD, metricKey: "settlement.transaction_count", name: "结算笔数", unit: "笔", traceLinkPageId: null,
      traceLinkColumnKey: "id", columns: [{ key: "transactionNo", label: "流水号" }, { key: "settlementState", label: "结算状态" }],
      rows: [{ id: "st-1", transactionNo: "ST-1", settlementState: "archived" }, { id: "st-2", transactionNo: "ST-2", settlementState: "confirmed" }],
      totalRows: 2 }));
    renderPage(api, "settlement.transaction_count||");

    await waitFor(() => expect(screen.queryByTestId("metric-detail-row-st-1")?.textContent).toContain("已归档"));
    expect(screen.getByTestId("metric-detail-row-st-1").textContent).not.toContain("已存档");
    expect(screen.getByTestId("metric-detail-row-st-2").textContent).toContain("已确认");
  });
});

// 第十八批 EO 段 486-R3（BSM:1852、PGM:448）：从看板带着综合体进来后，换指标、筛日期、翻页，请求与地址栏始终是同一个综合体。
describe("MetricDetailPage 综合体", () => {
  it("带综合体进入：标题下写名称、说明原样显示；翻页、筛日期、换指标都带着它", async () => {
    window.history.replaceState({}, "", "/admin/analytics/metric-detail");
    const api = makeApi(() => ({ ...TICKET_PAYLOAD, totalRows: 45, summaryNote: "本明细只含综合体「乙综合体」" }));
    renderPage(api, "revenue.ticket|2026-07-17|2026-07-17|org_b");
    const urls = () => (api.get as ReturnType<typeof vi.fn>).mock.calls.map(([url]) => String(url));
    await waitFor(() => expect(urls()[0]).toContain("project_id=org_b"));
    await waitFor(() => expect(screen.queryByTestId("metric-detail-project")?.textContent).toBe("综合体：乙综合体"));
    expect(screen.getByTestId("metric-detail-summary-note").textContent).toBe("本明细只含综合体「乙综合体」");

    fireEvent.click(screen.getByTestId("metric-detail-pager-next"));
    await waitFor(() => expect(urls().at(-1)).toContain("page=2"));
    fireEvent.click(screen.getByTestId("metric-detail-apply"));
    await waitFor(() => expect(urls().at(-1)).toContain("page=1"));
    expect(new URLSearchParams(window.location.search).get("focus")).toBe("revenue.ticket|2026-07-17|2026-07-17|org_b");
    fireEvent.change(screen.getByTestId("metric-detail-metric-select"), { target: { value: "revenue.bar" } });
    await waitFor(() => expect(urls().at(-1)).toContain("metric=revenue.bar"));
    expect(new URLSearchParams(window.location.search).get("focus")).toBe("revenue.bar|2026-07-17|2026-07-17|org_b");
    expect(urls().filter((url) => !url.includes("project_id=org_b"))).toEqual([]);
  });
});

// 第十八批 EO 段 584-R2（BSM:1840「总控上每一张汇总卡片都能点开看明细」）：停车五项能在目录里选到；比率的分子分母说明用该指标自己的口径。
describe("MetricDetailPage 停车五项", () => {
  it("目录有五项；使用率按百分比显示、分两个页签，说明是它自己的口径；同一合同的多行都列出", async () => {
    const caliber = "分子=每次回传的在场车辆数合计；分母=同几次回传的车位总数合计。";
    const api = makeApi(() => ({ ...RATIO_PAYLOAD, metricKey: "parking.utilization_rate", name: "车位使用率", unit: "%", caliber, summaryValue: 0.07,
      numeratorValue: 7, denominatorValue: 100, traceLinkPageId: null, traceLinkColumnKey: "contractId", columns: [{ key: "projectName", label: "综合体" }],
      rows: [{ contractId: "ct-1", projectName: "甲综合体" }, { contractId: "ct-1", projectName: "乙综合体" }], totalRows: 2 }));
    const noise = vi.spyOn(console, "error").mockImplementation(() => undefined);
    renderPage(api, "parking.utilization_rate|2026-07-17|2026-07-17");
    await waitFor(() => expect(screen.queryByTestId("metric-detail-summary")?.textContent).toBe("7%"));
    expect(screen.getByTestId("metric-detail-part-tabs")).toBeTruthy();
    expect(screen.getByTestId("metric-detail-ratio-parts").parentElement?.textContent).toContain(caliber);
    expect(document.body.textContent).not.toContain("当前时点值");
    expect(screen.getAllByTestId("metric-detail-row-ct-1")).toHaveLength(2);
    expect(noise.mock.calls.filter(([message]) => String(message).includes("same key"))).toEqual([]);
    noise.mockRestore();
    expect(within(screen.getByTestId("metric-detail-metric-select")).getAllByRole("option").map((option) => (option as HTMLOptionElement).value)
      .filter((value) => value.startsWith("parking."))).toEqual(
      ["parking.utilization_rate", "parking.daily_turnover", "parking.revenue", "parking.credit_share", "parking.avg_stay_minutes"]);
  });
});
