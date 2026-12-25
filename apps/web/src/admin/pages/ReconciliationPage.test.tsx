import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { ReconciliationPage } from "./ReconciliationPage";
import { AdminApi } from "../client/adminClient";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState } from "../types";

// 第十八批 Y 段第 180 条 180-R2：桩为后端财务记录的真实字段（ReconciliationBatchRecord、ReconciliationDifferenceRecord）。
const BATCHES = [
  { id: "b-1", batchNo: "RB-0001", businessDate: "2026-07-01", scopeType: "bar", scopeId: "bar_a", status: "open" },
];
const DIFFERENCES = [
  { id: "d-1", batchId: "b-1", differenceType: "amount", businessRef: "pay-1", amountCent: 2500, expectedAmountCent: 10000, actualAmountCent: 7500, source: "manual", status: "pending_handling", evidenceAttachmentIds: ["att-1"] },
  { id: "d-2", batchId: "b-1", differenceType: "missing", businessRef: "pay-2", amountCent: 800, expectedAmountCent: 800, actualAmountCent: 0, source: "system", status: "closed", evidenceAttachmentIds: [] },
];

function getResolver() {
  return vi.fn().mockImplementation((path: string) => {
    if (path.includes("/reconciliation/batches")) return Promise.resolve(BATCHES);
    if (path.includes("/reconciliation/differences")) return Promise.resolve(DIFFERENCES);
    return Promise.resolve([]);
  });
}

function makeApi(get = getResolver()): AdminApiClient {
  return {
    get,
    getPaged: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 10 }),
    post: vi.fn().mockResolvedValue({}),
    put: vi.fn().mockResolvedValue({}),
    patch: vi.fn().mockResolvedValue({}),
    delete: vi.fn().mockResolvedValue({}),
  };
}

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

function renderPage(api: AdminApiClient = makeApi()) {
  const props: AdminPageProps = {
    api,
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS,
  };
  render(<ReconciliationPage {...props} />);
}

describe("ReconciliationPage KPI 聚焦视图（带参重进本页）", () => {
  afterEach(() => {
    vi.restoreAllMocks();
    window.history.replaceState({}, "", "/admin/finance/reconciliation");
  });

  it("点“对账差异”数字 → URL 带 ?kpi=differences，只剩差异承载表+复核表单，批次表/KPI 卡隐藏", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("reconciliation-kpi-differences")).toBeTruthy());
    fireEvent.click(screen.getByTestId("reconciliation-kpi-differences"));
    expect(window.location.search).toContain("kpi=differences");
    expect(screen.getByTestId("reconciliation-kpi-focus-banner").textContent).toContain("正在查看：对账差异（2）");
    expect(screen.getByTestId("reconciliation-differences-table")).toBeTruthy();
    expect(screen.getByTestId("reconciliation-review-form")).toBeTruthy();
    expect(screen.queryByTestId("reconciliation-batches-table")).toBeNull();
    expect(screen.queryByTestId("reconciliation-summary")).toBeNull();
  });

  it("点“对账批次”数字 → 只剩批次承载表，差异表/复核表单隐藏", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("reconciliation-kpi-batches")).toBeTruthy());
    fireEvent.click(screen.getByTestId("reconciliation-kpi-batches"));
    expect(window.location.search).toContain("kpi=batches");
    expect(screen.getByTestId("reconciliation-batches-table")).toBeTruthy();
    expect(screen.queryByTestId("reconciliation-differences-table")).toBeNull();
    expect(screen.queryByTestId("reconciliation-review-form")).toBeNull();
  });

  it("聚焦视图点「返回全部」→ 参数清除，恢复完整页面（两表+KPI 卡都在）", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("reconciliation-kpi-differences")).toBeTruthy());
    fireEvent.click(screen.getByTestId("reconciliation-kpi-differences"));
    fireEvent.click(screen.getByTestId("reconciliation-kpi-focus-clear"));
    expect(window.location.search).not.toContain("kpi=");
    expect(screen.queryByTestId("reconciliation-kpi-focus-banner")).toBeNull();
    expect(screen.getByTestId("reconciliation-summary")).toBeTruthy();
    expect(screen.getByTestId("reconciliation-batches-table")).toBeTruthy();
    expect(screen.getByTestId("reconciliation-differences-table")).toBeTruthy();
  });

  it("带参直链进入 → 直接呈现聚焦视图（参数从 URL 重建）", async () => {
    window.history.replaceState({}, "", "/admin/finance/reconciliation?kpi=batches");
    renderPage();
    await waitFor(() => expect(screen.getByTestId("reconciliation-kpi-focus-banner")).toBeTruthy());
    expect(screen.getByTestId("reconciliation-batches-table")).toBeTruthy();
    expect(screen.queryByTestId("reconciliation-differences-table")).toBeNull();
  });

  it("浏览器后退（popstate）→ 退出聚焦视图回完整页面", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("reconciliation-kpi-differences")).toBeTruthy());
    fireEvent.click(screen.getByTestId("reconciliation-kpi-differences"));
    expect(screen.getByTestId("reconciliation-kpi-focus-banner")).toBeTruthy();
    window.history.replaceState({}, "", "/admin/finance/reconciliation");
    fireEvent.popState(window);
    await waitFor(() => expect(screen.queryByTestId("reconciliation-kpi-focus-banner")).toBeNull());
    expect(screen.getByTestId("reconciliation-summary")).toBeTruthy();
  });

  it("选中差异卡状态与差异表状态列渲染为中文枚举，不直出英文码", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("reconciliation-summary")).toBeTruthy());
    // 选中首个差异（status=pending_handling）→ KPI 卡状态应显示中文“待处理”，不是 "pending_handling"。
    fireEvent.click(screen.getByTestId("reconciliation-select-d-1"));
    const summary = screen.getByTestId("reconciliation-summary").textContent ?? "";
    expect(summary).toContain("待处理");
    expect(summary).not.toContain("pending_handling");
    // 差异金额卡的口径说明不再直出接口路径英文。
    expect(summary).not.toContain("POST");
    const diffTable = screen.getByTestId("reconciliation-differences-table").textContent ?? "";
    expect(diffTable).toContain("待处理");
    expect(diffTable).toContain("已关闭");
    expect(diffTable).not.toContain("pending_handling");
    expect(diffTable).not.toContain("closed");
  });
});

describe("ReconciliationPage 行明细抽屉（整行可点·零英文）", () => {
  afterEach(() => {
    vi.restoreAllMocks();
    window.history.replaceState({}, "", "/admin/finance/reconciliation");
  });

  it("点批次行 -> 抽屉含批次号、营业日与范围（中文）", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("reconciliation-batch-row-b-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("reconciliation-batch-row-b-1"));
    const drawer = screen.getByTestId("row-detail-drawer").textContent ?? "";
    expect(drawer).toContain("RB-0001");
    expect(drawer).toContain("2026年7月1日");
    expect(drawer).toContain("酒吧 bar_a");
  });

  it("点差异行 -> 抽屉含差异号、差异类型、差额、来源与中文状态；Esc 关闭抽屉", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("reconciliation-difference-row-d-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("reconciliation-difference-row-d-1"));
    const drawer = screen.getByTestId("row-detail-drawer").textContent ?? "";
    expect(drawer).toContain("d-1");
    expect(drawer).toContain("金额差异");
    expect(drawer).toContain("¥25.00");
    expect(drawer).toContain("人工录入");
    expect(drawer).toContain("待处理");
    expect(drawer).not.toContain("pending_handling");
    fireEvent.keyDown(window, { key: "Escape" });
    await waitFor(() => expect(screen.queryByTestId("row-detail-drawer")).toBeNull());
  });

  it("差异行点单选框仅选中、不弹抽屉（stopPropagation）", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("reconciliation-select-d-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("reconciliation-select-d-1"));
    expect(screen.queryByTestId("row-detail-drawer")).toBeNull();
  });
});

// 第十八批 P 段第 133 条 133-R3（ENUM:188「对账口径：按订单、按核销、按合同、按渠道、按日结」）：
// 没有第三方对账批次和差异时页面显示「暂无数据」，日结区块仍渲染；KPI 聚焦视图只放被点那张承载表，不渲染日结区块。
describe("ReconciliationPage 日结区块", () => {
  afterEach(() => {
    vi.restoreAllMocks();
    window.history.replaceState({}, "", "/admin/finance/reconciliation");
  });

  it("对账批次与差异都为空时显示暂无数据，日结区块仍渲染", async () => {
    const api = makeApi(vi.fn().mockResolvedValue([]));
    api.getPaged = vi.fn().mockResolvedValue({ items: [{ id: "dc1", businessDate: "2026-11-02", scopeType: "bar", scopeId: "bar_a", status: "locked" }], total: 1, page: 1, size: 20 });
    renderPage(api);
    await waitFor(() => expect(screen.getByTestId("admin-empty").textContent).toContain("暂无数据"));
    await waitFor(() => expect(screen.queryByTestId("daily-close-row-dc1")).not.toBeNull());
  });

  it("KPI 聚焦视图不渲染日结区块", async () => {
    window.history.replaceState({}, "", "/admin/finance/reconciliation?kpi=batches");
    renderPage();
    await waitFor(() => expect(screen.getByTestId("reconciliation-kpi-focus-banner")).toBeTruthy());
    expect(screen.queryByTestId("finance-daily-close-panel")).toBeNull();
    expect(screen.queryByTestId("bar-shift-panel")).toBeNull();
  });

  // 第十八批 R 段第 142 条 142-R3（BSM:1848「财务看退款、差异、日结和结算依据。」）：收银交班复核区块同在对账批次与差异之外。
  it("对账批次与差异都为空时收银交班复核区块仍渲染", async () => {
    const api = makeApi(vi.fn().mockImplementation((path: string) => Promise.resolve(path === "/api/v1/bar/shifts"
      ? [{ id: "s1", barId: "bar_a", cashierUserId: "u2", status: "closed", cashDiffCent: -100, needsReview: true }] : [])));
    renderPage(api);
    await waitFor(() => expect(screen.getByTestId("admin-empty").textContent).toContain("暂无数据"));
    await waitFor(() => expect(screen.queryByTestId("bar-shift-resolve-s1")).not.toBeNull());
  });
});

// 第十八批 Y 段第 180 条 180-R2（ENUM:189「金额差异、数量差异、状态差异、缺失差异（单边缺失）」；BSM:1746「平台侧金额必须系统自动取数、不许手填；
// 第三方侧接入前可人工录入但须标记并强制复核」；ENUM:202「渠道接入前的人工录入必须同时上传渠道提供的对账单原件作为凭证」）：
// 页面按后端财务记录字段显示；「登记差异」以蛇形键提交，没有原件的也能登记、提示只能挂为待补凭证（第 1121 条）。走真实客户端，假响应用文本体。
describe("ReconciliationPage 180-R2 后端字段与登记差异", () => {
  const SNAKE_BATCHES = [{ id: "rb-1", batch_no: "RB-0001", scope_type: "bar", scope_id: "bar_a", business_date: "2026-07-01", status: "open", created_at: "2026-07-02T01:00:00Z" }];
  const SNAKE_DIFFERENCES = [
    { id: "rd-1", batch_id: "rb-1", difference_type: "amount", business_ref: "pay-1", amount_cent: 2500, expected_amount_cent: 10000, actual_amount_cent: 7500, source: "manual", status: "pending_review", created_at: "2026-07-02T02:00:00Z", evidence_attachment_ids: ["att-0"] },
    { id: "rd-2", batch_id: "rb-1", difference_type: "missing", business_ref: "pay-2", amount_cent: 800, expected_amount_cent: 800, actual_amount_cent: 0, source: "system", status: "closed", created_at: "2026-07-02T03:00:00Z", evidence_attachment_ids: [] },
  ];

  function textBody(data: unknown, status = 200): Response {
    return new Response(JSON.stringify(status < 400 ? { success: true, code: "OK", message: "success", data } : { success: false, code: "FORBIDDEN", message: "无权限" }),
      { status, headers: { "content-type": "application/json" } });
  }

  function stubFetch(posts: Array<{ url: string; body: unknown }>) {
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (init?.method === "POST") {
        posts.push({ url, body: init.body });
        if (url.includes("/evidence/attachments/upload")) return Promise.resolve(textBody({ id: "att-9", file_name: "statement.jpg" }));
        return Promise.resolve(textBody({ id: "rd-3", batch_id: "rb-1", status: "pending_identification", evidence_attachment_ids: ["att-9"] }));
      }
      if (url.includes("/analytics/metric-detail")) return Promise.resolve(textBody(null, 403));
      if (url.includes("/reconciliation/batches")) return Promise.resolve(textBody({ items: SNAKE_BATCHES, page: 1, page_size: 50, total: 1 }));
      if (url.includes("/reconciliation/differences")) return Promise.resolve(textBody({ items: SNAKE_DIFFERENCES, page: 1, page_size: 50, total: 2 }));
      return Promise.resolve(textBody({ items: [], page: 1, page_size: 20, total: 0 }));
    }));
  }

  function renderReal(effectivePermissions: EffectivePermissionsState = ADMIN_PERMS) {
    const props: AdminPageProps = {
      api: new AdminApi("test-token"),
      user: { id: "u1", username: "admin", accountType: "platform_admin" },
      setActionResult: vi.fn(),
      setGlobalError: vi.fn(),
      effectivePermissions,
    };
    render(<ReconciliationPage {...props} />);
    return props;
  }

  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/finance/reconciliation");
  });

  it("表格按后端字段显示营业日、范围、差异类型中文、平台侧/第三方侧/差额（元）与来源中文；已关闭不计未处理", async () => {
    stubFetch([]);
    renderReal();
    await waitFor(() => expect(screen.queryByTestId("reconciliation-difference-row-rd-1")).not.toBeNull());

    const batchTable = screen.getByTestId("reconciliation-batches-table").textContent ?? "";
    expect(batchTable).toContain("RB-0001");
    expect(batchTable).toContain("2026年7月1日");
    expect(batchTable).toContain("酒吧 bar_a");
    const first = screen.getByTestId("reconciliation-difference-row-rd-1").textContent ?? "";
    for (const text of ["2026年7月1日", "金额差异", "pay-1", "¥100.00", "¥75.00", "¥25.00", "人工录入", "待复核"]) expect(first).toContain(text);
    const second = screen.getByTestId("reconciliation-difference-row-rd-2").textContent ?? "";
    for (const text of ["缺失差异", "系统取数", "已关闭"]) expect(second).toContain(text);
    expect(screen.getByTestId("reconciliation-summary").textContent).toContain("未处理: 1");
  });

  // 第 1121 条 1121-R3（ENUM:202「无原件的录入不得进入对账结论，只能挂为待补凭证」；ENUM:191「含挂为待补凭证的录入」）。
  it("登记差异：没有对账单原件也能登记，提示只能挂为待补凭证，evidence_attachment_ids 为空", async () => {
    const posts: Array<{ url: string; body: unknown }> = [];
    stubFetch(posts);
    renderReal();
    await waitFor(() => expect((screen.queryByTestId("reconciliation-register-batch") as HTMLSelectElement | null)?.options.length).toBe(2));

    fireEvent.change(screen.getByTestId("reconciliation-register-batch"), { target: { value: "rb-1" } });
    fireEvent.change(screen.getByTestId("reconciliation-register-ref"), { target: { value: "pay-9" } });
    fireEvent.change(screen.getByTestId("reconciliation-register-actual"), { target: { value: "12.34" } });
    expect((screen.getByTestId("reconciliation-register-submit") as HTMLButtonElement).disabled).toBe(false);
    expect(screen.getByTestId("reconciliation-register-form").textContent).toContain("没有原件的只能挂为待补凭证，补上原件或单方认定后才能关闭");
    // 页面说明与口径提示两处都不能只写「须同时上传」，否则看着像没有原件就不能登记
    expect(screen.getByTestId("reconciliation-page").textContent?.split("须同时上传渠道对账单原件，没有原件的只能挂为待补凭证。")).toHaveLength(3);
    fireEvent.click(screen.getByTestId("reconciliation-register-submit"));
    await waitFor(() => expect(posts.some((post) => post.url.endsWith("/api/v1/finance/reconciliation/differences"))).toBe(true));
    expect(JSON.parse(String(posts[0]!.body))).toMatchObject({ batch_id: "rb-1", business_ref: "pay-9", source: "manual", actual_amount_cent: 1234, evidence_attachment_ids: [] });
  });

  it("登记差异：上传对账单原件后以蛇形键提交 batch_id、difference_type、business_ref、source、actual_amount_cent、evidence_attachment_ids", async () => {
    const posts: Array<{ url: string; body: unknown }> = [];
    stubFetch(posts);
    renderReal();
    await waitFor(() => expect((screen.queryByTestId("reconciliation-register-batch") as HTMLSelectElement | null)?.options.length).toBe(2));

    fireEvent.change(screen.getByTestId("reconciliation-register-batch"), { target: { value: "rb-1" } });
    fireEvent.change(screen.getByTestId("reconciliation-register-type"), { target: { value: "missing" } });
    fireEvent.change(screen.getByTestId("reconciliation-register-ref"), { target: { value: "pay-9" } });
    fireEvent.change(screen.getByTestId("reconciliation-register-actual"), { target: { value: "12.34" } });
    const submit = screen.getByTestId("reconciliation-register-submit") as HTMLButtonElement;

    fireEvent.change(screen.getByTestId("reconciliation-register-statement"), { target: { files: [new File(["x"], "statement.jpg", { type: "image/jpeg" })] } });
    await waitFor(() => expect(screen.getByTestId("reconciliation-register-form").querySelector("li")?.textContent).toBe("statement.jpg"));
    await waitFor(() => expect(submit.disabled).toBe(false));
    const upload = posts.find((post) => post.url.includes("/api/v1/evidence/attachments/upload"));
    expect((upload?.body as FormData).get("business_type")).toBe("finance_reconciliation_difference");

    fireEvent.click(submit);
    await waitFor(() => expect(posts.some((post) => post.url.endsWith("/api/v1/finance/reconciliation/differences"))).toBe(true));
    const body = JSON.parse(String(posts.find((post) => post.url.endsWith("/api/v1/finance/reconciliation/differences"))!.body));
    expect(body).toMatchObject({ batch_id: "rb-1", difference_type: "missing", business_ref: "pay-9", source: "manual",
      actual_amount_cent: 1234, evidence_attachment_ids: ["att-9"] });
    expect(body.idempotency_key).toBeTruthy();
  });

  // 第十八批 Y 段第 180 条 180-R3（ENUM:188「对账口径 按订单、按核销、按合同、按渠道、按日结」）：业务单号可填收款记录号、票务订单号或酒吧账单号。
  // 第十八批 AL 段第 224 条 224-R1（ENUM:173「财务差异按本表「差异处理状态」条处理」）：另可填已核验的经销到账记录号。
  it("登记差异：业务单号标签写明收款记录号、票务订单号、酒吧账单号或经销到账记录号", async () => {
    stubFetch([]);
    renderReal();
    await waitFor(() => expect(screen.queryByTestId("reconciliation-register-ref")).not.toBeNull());
    expect(screen.getByTestId("reconciliation-register-ref").closest("label")?.textContent).toBe("业务单号（收款记录号、票务订单号、酒吧账单号或经销到账记录号）");
  });

  it("没有 finance.reconciliation.difference.create 权限不出登记表单", async () => {
    stubFetch([]);
    renderReal({ status: "ready", value: { grants: ["finance.reconciliation.view", "finance.reconciliation.resolve"], denies: [], wildcard: false } });
    await waitFor(() => expect(screen.queryByTestId("reconciliation-difference-row-rd-1")).not.toBeNull());
    expect(screen.queryByTestId("reconciliation-register-form")).toBeNull();
  });
});

// 第十八批 Y 段第 181 条 181-R1（ENUM:191「差异处理状态 待识别、待处理、待复核、已关闭。……复核环节属业务审批……各阶段由财务岗全程负责。」；
// BSM:1729「对不上的进差异处理，按原因定位、复核后处理」）：差异表四态中文并显示负责人与本阶段起始时间；待识别的行出「识别」，待处理的行出
// 「提交复核」，待复核的行只提示到主管复核页审批。走真实客户端，假响应用文本体。
describe("ReconciliationPage 181-R1 差异四态", () => {
  const BATCHES_181 = [{ id: "rb-1", batch_no: "RB-0001", scope_type: "bar", scope_id: "bar_a", business_date: "2026-07-01", status: "open", created_at: "2026-07-02T01:00:00Z" }];
  const row = (id: string, status: string) => ({ id, batch_id: "rb-1", difference_type: "amount", business_ref: `pay-${id}`, amount_cent: 2500,
    expected_amount_cent: 10000, actual_amount_cent: 7500, source: "manual", status, created_at: "2026-07-02T02:00:00Z", evidence_attachment_ids: ["att-0"],
    responsible_user_id: "usr-fin-1", stage_entered_at: "2026-07-02T02:00:00Z", identified_cause: null, review_id: status === "pending_review" ? "review-1" : null });
  const ROWS_181 = [row("rd-a", "pending_identification"), row("rd-b", "pending_handling"), row("rd-c", "pending_review"),
    { ...row("rd-d", "closed"), ledger_entry: true, posted_ar_ap_item_id: "arap_rd_d" }];

  function body(data: unknown, status = 200): Response {
    return new Response(JSON.stringify(status < 400 ? { success: true, code: "OK", message: "success", data } : { success: false, code: "FORBIDDEN", message: "无权限" }),
      { status, headers: { "content-type": "application/json" } });
  }

  function stub(posts: Array<{ url: string; body: unknown }>) {
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (init?.method === "POST") {
        posts.push({ url, body: init.body });
        if (url.includes("/evidence/attachments/upload")) return Promise.resolve(body({ id: "att-9", file_name: "statement.jpg" }));
        return Promise.resolve(body({ id: url.split("/").at(-2), status: url.endsWith("/identify") ? "pending_handling" : "pending_review", review_id: "review-9" }));
      }
      if (url.includes("/analytics/metric-detail")) return Promise.resolve(body(null, 403));
      if (url.includes("/reconciliation/batches")) return Promise.resolve(body({ items: BATCHES_181, page: 1, page_size: 50, total: 1 }));
      if (url.includes("/reconciliation/differences")) return Promise.resolve(body({ items: ROWS_181, page: 1, page_size: 50, total: 4 }));
      return Promise.resolve(body({ items: [], page: 1, page_size: 20, total: 0 }));
    }));
  }

  function renderReal() {
    const props: AdminPageProps = {
      api: new AdminApi("test-token"),
      user: { id: "u1", username: "admin", accountType: "platform_admin" },
      setActionResult: vi.fn(),
      setGlobalError: vi.fn(),
      effectivePermissions: ADMIN_PERMS,
      navigateTo: vi.fn(),
    };
    render(<ReconciliationPage {...props} />);
    return props;
  }

  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/finance/reconciliation");
  });

  it("差异表四态中文，显示负责人与本阶段起始时间，不直出英文码；没有「正式关闭接口」卡", async () => {
    stub([]);
    renderReal();
    await waitFor(() => expect(screen.queryByTestId("reconciliation-difference-row-rd-d")).not.toBeNull());

    const table = screen.getByTestId("reconciliation-differences-table").textContent ?? "";
    for (const text of ["待识别", "待处理", "待复核", "已关闭", "负责人", "本阶段起始时间", "usr-fin-1"]) expect(table).toContain(text);
    for (const code of ["pending_identification", "pending_handling", "pending_review"]) expect(table).not.toContain(code);
    expect(screen.getByTestId("reconciliation-summary").textContent).not.toContain("正式关闭接口");
  });

  it("待识别的行点「识别」，以蛇形键 POST identify 带 cause_note", async () => {
    const posts: Array<{ url: string; body: unknown }> = [];
    stub(posts);
    renderReal();
    await waitFor(() => expect(screen.queryByTestId("reconciliation-identify-form")).not.toBeNull());
    expect(screen.queryByTestId("reconciliation-review-submit")).toBeNull();

    fireEvent.change(screen.getByTestId("reconciliation-identify-cause"), { target: { value: "渠道少记一笔核销" } });
    fireEvent.click(screen.getByTestId("reconciliation-identify-submit"));
    await waitFor(() => expect(posts.some((post) => post.url.endsWith("/api/v1/finance/reconciliation/differences/rd-a/identify"))).toBe(true));
    const sent = JSON.parse(String(posts.find((post) => post.url.endsWith("/rd-a/identify"))!.body));
    expect(sent).toMatchObject({ cause_note: "渠道少记一笔核销" });
    expect(sent.idempotency_key).toBeTruthy();
  });

  it("待处理的行提交复核：以蛇形键 POST close 带 close_reason、evidence_attachment_ids、final_approver_id、ledger_entry", async () => {
    const posts: Array<{ url: string; body: unknown }> = [];
    stub(posts);
    renderReal();
    // 同 rd-c 用例：先等首行（待识别）的「识别」按钮落定；默认选中首行在被动 effect 里补做，没落定就点 rd-b 会被补跑的 effect 改回 rd-a，
    // 所以没勾上就再点一次，直到 rd-b 勾上、出「提交复核」表单。
    await waitFor(() => expect(screen.queryByTestId("reconciliation-select-rd-b")).not.toBeNull());
    await waitFor(() => expect(screen.queryByTestId("reconciliation-identify-submit")).not.toBeNull());
    await waitFor(() => {
      const rdB = screen.getByTestId("reconciliation-select-rd-b") as HTMLInputElement;
      if (!rdB.checked) fireEvent.click(rdB);
      expect(rdB.checked).toBe(true);
      expect(screen.queryByTestId("reconciliation-review-final-approver")).not.toBeNull();
    });
    expect(screen.queryByTestId("reconciliation-identify-form")).toBeNull();

    fireEvent.change(screen.getByTestId("reconciliation-review-reason"), { target: { value: "以平台口径为准" } });
    fireEvent.change(screen.getByTestId("reconciliation-review-final-approver"), { target: { value: "usr-boss" } });
    fireEvent.change(screen.getByTestId("reconciliation-review-attachment"), { target: { files: [new File(["x"], "statement.jpg", { type: "image/jpeg" })] } });
    await waitFor(() => expect(screen.getByTestId("reconciliation-review-attachments").textContent).toContain("statement.jpg"));
    fireEvent.click(screen.getByTestId("reconciliation-review-submit"));
    await waitFor(() => expect(posts.some((post) => post.url.endsWith("/api/v1/finance/reconciliation/differences/rd-b/close"))).toBe(true));
    const sent = JSON.parse(String(posts.find((post) => post.url.endsWith("/rd-b/close"))!.body));
    expect(sent).toMatchObject({ close_reason: "以平台口径为准", evidence_attachment_ids: ["att-9"], final_approver_id: "usr-boss", ledger_entry: false });

    // 第十八批 AL 段第 223 条 223-R1（BSM:1751「高价值差异复核通过才入账、同一差异只入账一次」）：勾选「认定结果入应收应付台账」再提交带 ledger_entry: true。
    await waitFor(() => expect((screen.getByTestId("reconciliation-review-reason") as HTMLInputElement).value).toBe(""));
    fireEvent.change(screen.getByTestId("reconciliation-review-reason"), { target: { value: "银行少到账，向往来方追收" } });
    fireEvent.click(screen.getByTestId("reconciliation-review-ledger-entry"));
    await waitFor(() => expect((screen.getByTestId("reconciliation-review-submit") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("reconciliation-review-submit"));
    await waitFor(() => expect(posts.filter((post) => post.url.endsWith("/rd-b/close"))).toHaveLength(2));
    expect(JSON.parse(String(posts.filter((post) => post.url.endsWith("/rd-b/close"))[1]!.body)))
      .toMatchObject({ close_reason: "银行少到账，向往来方追收", ledger_entry: true });
  });

  it("待复核的行没有识别、提交复核按钮，提示到主管复核页审批并可跳转", async () => {
    stub([]);
    const props = renderReal();
    // 先等列表与首行（待识别）的「识别」按钮落定；默认选中首行在被动 effect 里补做、本页单选框 checked 又回落首行，没落定就点 rd-c 会被补跑的
    // effect 改回 rd-a（全量负载下偶发），所以没勾上就再点一次，直到 rd-c 勾上、出「复核中」提示（点已勾上的单选不触发 onChange）。
    await waitFor(() => expect(screen.queryByTestId("reconciliation-select-rd-c")).not.toBeNull());
    await waitFor(() => expect(screen.queryByTestId("reconciliation-identify-submit")).not.toBeNull());
    await waitFor(() => {
      const rdC = screen.getByTestId("reconciliation-select-rd-c") as HTMLInputElement;
      if (!rdC.checked) fireEvent.click(rdC);
      expect(rdC.checked).toBe(true);
      expect(screen.queryByTestId("reconciliation-reviewing")).not.toBeNull();
    });

    expect(screen.queryByTestId("reconciliation-identify-submit")).toBeNull();
    expect(screen.queryByTestId("reconciliation-review-submit")).toBeNull();
    expect(screen.getByTestId("reconciliation-reviewing").textContent).toContain("复核中，到主管复核页审批");
    fireEvent.click(screen.getByTestId("reconciliation-goto-review"));
    expect(props.navigateTo).toHaveBeenCalledWith("ADM-GOV-006");
  });

  // 第十八批 AL 段第 223 条 223-R1（BSM:1751「高价值差异复核通过才入账、同一差异只入账一次」）：差异详情显示是否认定结果入应收应付台账与入账台账编号。
  it("差异详情显示认定结果入台账与入账台账编号", async () => {
    stub([]);
    renderReal();
    await waitFor(() => expect(screen.queryByTestId("reconciliation-difference-row-rd-d")).not.toBeNull());
    await waitFor(() => expect(screen.queryByTestId("reconciliation-identify-submit")).not.toBeNull());

    fireEvent.click(screen.getByTestId("reconciliation-difference-row-rd-d"));
    const posted = screen.getByTestId("row-detail-drawer").textContent ?? "";
    expect(posted).toContain("认定结果入应收应付台账是");
    expect(posted).toContain("入账台账编号arap_rd_d");
    fireEvent.keyDown(window, { key: "Escape" });
    await waitFor(() => expect(screen.queryByTestId("row-detail-drawer")).toBeNull());
    fireEvent.click(screen.getByTestId("reconciliation-difference-row-rd-a"));
    expect(screen.getByTestId("row-detail-drawer").textContent).toContain("认定结果入应收应付台账否");
  });
});

// 第十八批 Y 段第 181 条 181-R2（ENUM:191「待识别与待处理两个阶段各自的停留时限为业务参数，按项目可配，出厂默认 1 个工作日，须同时配置上下限；
// 超时未推进的，系统自动提醒并升级到上一级负责人。」）：持 finance.reconciliation.policy.manage 才出「差异停留与渠道说明时限（按项目）」，填项目编号查询、
// 按阶段以蛇形键 PUT 时限与上下限；本阶段已超时升级的差异在状态后标「已超时升级」。走真实客户端，假响应用文本体。
describe("ReconciliationPage 181-R2 差异停留时限", () => {
  const BATCHES_R2 = [{ id: "rb-1", batch_no: "RB-0001", scope_type: "bar", scope_id: "bar_a", business_date: "2026-07-01", status: "open", created_at: "2026-07-02T01:00:00Z" }];
  const row = (id: string, status: string, escalatedAt: string | null) => ({ id, batch_id: "rb-1", difference_type: "amount", business_ref: `pay-${id}`,
    amount_cent: 2500, expected_amount_cent: 10000, actual_amount_cent: 7500, source: "manual", status, created_at: "2026-07-02T02:00:00Z",
    evidence_attachment_ids: ["att-0"], responsible_user_id: "usr-fin-1", stage_entered_at: "2026-07-02T02:00:00Z", identified_cause: null, review_id: null,
    stage_escalated_at: escalatedAt });
  const ROWS_R2 = [row("rd-e", "pending_handling", "2026-07-03T02:00:00Z"), row("rd-f", "pending_identification", null)];
  const LIMITS = [
    { project_id: "proj_1", stage: "pending_identification", working_days: 1, min_working_days: null, max_working_days: null },
    { project_id: "proj_1", stage: "pending_handling", working_days: 3, min_working_days: 1, max_working_days: 5 },
  ];

  function body(data: unknown, status = 200): Response {
    return new Response(JSON.stringify(status < 400 ? { success: true, code: "OK", message: "success", data } : { success: false, code: "FORBIDDEN", message: "无权限" }),
      { status, headers: { "content-type": "application/json" } });
  }

  function stub(calls: Array<{ url: string; method?: string; body: unknown }>) {
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      calls.push({ url, method: init?.method, body: init?.body });
      if (url.includes("/reconciliation/stage-limits")) return Promise.resolve(body(init?.method === "PUT" ? LIMITS[1] : LIMITS));
      if (url.includes("/analytics/metric-detail")) return Promise.resolve(body(null, 403));
      if (url.includes("/reconciliation/batches")) return Promise.resolve(body({ items: BATCHES_R2, page: 1, page_size: 50, total: 1 }));
      if (url.includes("/reconciliation/differences")) return Promise.resolve(body({ items: ROWS_R2, page: 1, page_size: 50, total: 2 }));
      return Promise.resolve(body({ items: [], page: 1, page_size: 20, total: 0 }));
    }));
  }

  function renderReal(effectivePermissions: EffectivePermissionsState = ADMIN_PERMS) {
    const props: AdminPageProps = {
      api: new AdminApi("test-token"),
      user: { id: "u1", username: "admin", accountType: "platform_admin" },
      setActionResult: vi.fn(),
      setGlobalError: vi.fn(),
      effectivePermissions,
    };
    render(<ReconciliationPage {...props} />);
    return props;
  }

  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/finance/reconciliation");
  });

  it("填项目编号查询两阶段时限，按阶段以蛇形键 PUT stage、working_days、min_working_days、max_working_days", async () => {
    const calls: Array<{ url: string; method?: string; body: unknown }> = [];
    stub(calls);
    renderReal();
    // 先等差异表加载落定与时限小节出现，再操作。
    await waitFor(() => expect(screen.queryByTestId("reconciliation-difference-row-rd-e")).not.toBeNull());
    await waitFor(() => expect(screen.queryByTestId("reconciliation-stage-limit-project")).not.toBeNull());

    fireEvent.change(screen.getByTestId("reconciliation-stage-limit-project"), { target: { value: "proj_1" } });
    fireEvent.click(screen.getByTestId("reconciliation-stage-limit-query"));
    await waitFor(() => expect(screen.getByTestId("reconciliation-stage-limit-current").textContent ?? "").toContain("待识别：1 个工作日（未配置，按出厂默认）"));
    expect(calls.some((call) => call.url.endsWith("/api/v1/finance/reconciliation/stage-limits?project_id=proj_1"))).toBe(true);
    expect(screen.getByTestId("reconciliation-stage-limit-current").textContent).toContain("待处理：3 个工作日（下限 1，上限 5）");

    fireEvent.change(screen.getByTestId("reconciliation-stage-limit-stage"), { target: { value: "pending_handling" } });
    fireEvent.change(screen.getByTestId("reconciliation-stage-limit-days"), { target: { value: "3" } });
    fireEvent.change(screen.getByTestId("reconciliation-stage-limit-min"), { target: { value: "1" } });
    fireEvent.change(screen.getByTestId("reconciliation-stage-limit-max"), { target: { value: "5" } });
    fireEvent.click(screen.getByTestId("reconciliation-stage-limit-save"));
    await waitFor(() => expect(calls.some((call) => call.method === "PUT")).toBe(true));
    const put = calls.find((call) => call.method === "PUT")!;
    expect(put.url.endsWith("/api/v1/finance/reconciliation/stage-limits/proj_1")).toBe(true);
    const sent = JSON.parse(String(put.body));
    expect(Object.keys(sent).sort()).toEqual(["idempotency_key", "max_working_days", "min_working_days", "stage", "working_days"]);
    expect(sent).toMatchObject({ stage: "pending_handling", working_days: 3, min_working_days: 1, max_working_days: 5 });
  });

  // 第 1121 条 1121-R1（ENUM:202「由渠道限期说明（限期为业务参数，按渠道可配，出厂默认 1 个工作日，须同时配置上下限）」）：说明期限按渠道配在同一处。
  it("阶段下拉里有十个渠道的说明期限，按渠道保存时 stage 为 channel:渠道码", async () => {
    const calls: Array<{ url: string; method?: string; body: unknown }> = [];
    stub(calls);
    renderReal();
    await waitFor(() => expect(screen.queryByTestId("reconciliation-difference-row-rd-e")).not.toBeNull());
    const stage = screen.getByTestId("reconciliation-stage-limit-stage") as HTMLSelectElement;
    expect(Array.from(stage.options).map((option) => option.text)).toEqual(["待识别", "待处理", ...["微信", "支付宝", "银联", "聚合支付", "刷卡",
      "美团", "大众点评", "抖音", "口碑", "饿了么"].map((name) => `渠道说明期限（${name}）`)]);

    fireEvent.change(screen.getByTestId("reconciliation-stage-limit-project"), { target: { value: "proj_1" } });
    fireEvent.change(stage, { target: { value: "channel:meituan" } });
    fireEvent.change(screen.getByTestId("reconciliation-stage-limit-days"), { target: { value: "2" } });
    fireEvent.change(screen.getByTestId("reconciliation-stage-limit-min"), { target: { value: "1" } });
    fireEvent.change(screen.getByTestId("reconciliation-stage-limit-max"), { target: { value: "5" } });
    fireEvent.click(screen.getByTestId("reconciliation-stage-limit-save"));
    await waitFor(() => expect(calls.some((call) => call.method === "PUT")).toBe(true));
    expect(JSON.parse(String(calls.find((call) => call.method === "PUT")!.body)))
      .toMatchObject({ stage: "channel:meituan", working_days: 2, min_working_days: 1, max_working_days: 5 });
  });

  it("没有 finance.reconciliation.policy.manage 不出时限小节", async () => {
    stub([]);
    renderReal({ status: "ready", value: { grants: ["finance.reconciliation.view", "finance.reconciliation.resolve"], denies: [], wildcard: false } });
    await waitFor(() => expect(screen.queryByTestId("reconciliation-difference-row-rd-e")).not.toBeNull());
    expect(screen.queryByTestId("reconciliation-stage-limit-project")).toBeNull();
  });

  it("本阶段已超时升级的差异在状态后标「已超时升级」，未升级的不标", async () => {
    stub([]);
    renderReal();
    await waitFor(() => expect(screen.queryByTestId("reconciliation-difference-row-rd-f")).not.toBeNull());
    expect(screen.getByTestId("reconciliation-difference-row-rd-e").textContent).toContain("待处理（已超时升级）");
    expect(screen.getByTestId("reconciliation-difference-row-rd-f").textContent).not.toContain("已超时升级");
  });
});

// 第 1121 条（ENUM:202「两者与渠道对账单不符的由渠道限期说明……渠道逾期未说明的，按本表「差异处理状态」条的终局出口处理」；ENUM:191「长期无法取得渠道凭证或
// 渠道逾期不说明的差异（含挂为待补凭证的录入），经审批后……单方认定后关闭，关闭原因与依据永久留痕」）：选中差异请渠道说明、登记说明；逾期没说明的在表里标出；
// 过了期限又没说明或没有原件的才出「单方认定」勾选。走真实客户端，假响应用文本体。
describe("ReconciliationPage 第 1121 条 渠道说明与单方认定", () => {
  const BATCHES_1121 = [{ id: "rb-1", batch_no: "RB-0001", scope_type: "bar", scope_id: "bar_a", business_date: "2026-07-01", status: "open", created_at: "2026-07-02T01:00:00Z" }];
  const row = (id: string, extra: Record<string, unknown>) => ({ id, batch_id: "rb-1", difference_type: "amount", business_ref: `pay-${id}`, amount_cent: 1000,
    expected_amount_cent: 10000, actual_amount_cent: 9000, source: "manual", status: "pending_handling", created_at: "2026-07-02T02:00:00Z", evidence_attachment_ids: [],
    responsible_user_id: "usr-fin-1", stage_entered_at: "2026-07-02T02:00:00Z", ...extra });
  const asked = { explanation_channel: "meituan", explanation_requested_at: "2026-07-02T03:00:00Z", explanation_due_at: "2026-07-03T03:00:00Z" };
  const ROWS_1121 = [
    row("rd-new", {}),
    row("rd-late", asked),
    row("rd-wait", { ...asked, explanation_due_at: "2099-07-03T03:00:00Z" }),
    row("rd-told", { ...asked, channel_explanation: "渠道漏传一笔", evidence_attachment_ids: ["att-0"] }),
    row("rd-done", { ...asked, status: "closed", close_reason: "单方认定（美团，2026-07-02 请其说明，期限 2026-07-03，逾期未说明，未取得对账单原件）：以银行到账为准" }),
  ];

  function body(data: unknown, status = 200): Response {
    return new Response(JSON.stringify(status < 400 ? { success: true, code: "OK", message: "success", data } : { success: false, code: "FORBIDDEN", message: "无权限" }),
      { status, headers: { "content-type": "application/json" } });
  }

  function open(posts: Array<{ url: string; body: unknown }> = []) {
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (init?.method === "POST") {
        posts.push({ url, body: init.body });
        return Promise.resolve(body({ id: url.split("/").at(-2), status: url.endsWith("/close") ? "pending_review" : "pending_handling" }));
      }
      if (url.includes("/analytics/metric-detail")) return Promise.resolve(body(null, 403));
      if (url.includes("/reconciliation/batches")) return Promise.resolve(body({ items: BATCHES_1121, page: 1, page_size: 50, total: 1 }));
      if (url.includes("/reconciliation/differences")) return Promise.resolve(body({ items: ROWS_1121, page: 1, page_size: 50, total: 5 }));
      return Promise.resolve(body({ items: [], page: 1, page_size: 20, total: 0 }));
    }));
    render(<ReconciliationPage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
  }

  // 等列表画出来再选中这一行，直到勾上。
  async function pick(id: string) {
    await waitFor(() => {
      const radio = screen.queryByTestId(`reconciliation-select-${id}`) as HTMLInputElement | null;
      expect(radio).not.toBeNull();
      if (!radio!.checked) fireEvent.click(radio!);
      expect(radio!.checked).toBe(true);
    });
  }

  const sent = (posts: Array<{ url: string; body: unknown }>, path: string) =>
    JSON.parse(String(posts.find((post) => post.url.endsWith(`/api/v1/finance/reconciliation/differences/${path}`))?.body ?? "null"));

  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/finance/reconciliation");
  });

  it("没请过的选渠道点「请渠道说明」，请求体为 channel；请过的换成「登记渠道说明」，请求体为 explanation", async () => {
    const posts: Array<{ url: string; body: unknown }> = [];
    open(posts);
    await pick("rd-new");
    await waitFor(() => expect(screen.queryByTestId("reconciliation-explanation-channel")).not.toBeNull());
    expect((screen.getByTestId("reconciliation-explanation-request") as HTMLButtonElement).disabled).toBe(true);
    fireEvent.change(screen.getByTestId("reconciliation-explanation-channel"), { target: { value: "meituan" } });
    fireEvent.click(screen.getByTestId("reconciliation-explanation-request"));
    await waitFor(() => expect(sent(posts, "rd-new/channel-explanation-request")).toMatchObject({ channel: "meituan", idempotency_key: expect.any(String) }));

    await pick("rd-late");
    await waitFor(() => expect(screen.queryByTestId("reconciliation-explanation-text")).not.toBeNull());
    expect(screen.queryByTestId("reconciliation-explanation-channel")).toBeNull();
    fireEvent.change(screen.getByTestId("reconciliation-explanation-text"), { target: { value: "渠道漏传一笔" } });
    await waitFor(() => expect((screen.getByTestId("reconciliation-explanation-record") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("reconciliation-explanation-record"));
    await waitFor(() => expect(sent(posts, "rd-late/channel-explanation")).toMatchObject({ explanation: "渠道漏传一笔" }));
  });

  it("逾期没说明的标「渠道逾期未说明」，没有原件的人工录入标「待补凭证」；没到期、已说明、已关闭的不标", async () => {
    open();
    await waitFor(() => expect(screen.queryByTestId("reconciliation-difference-row-rd-late")).not.toBeNull());
    const text = (id: string) => screen.getByTestId(`reconciliation-difference-row-${id}`).textContent ?? "";
    expect(text("rd-late")).toContain("渠道逾期未说明");
    expect(text("rd-late")).toContain("待补凭证");
    for (const id of ["rd-wait", "rd-told", "rd-done"]) expect(text(id)).not.toContain("渠道逾期未说明");
    for (const id of ["rd-told", "rd-done"]) expect(text(id)).not.toContain("待补凭证");
  });

  it("「单方认定」只在过了期限又没说明的待处理差异上出现，勾了提交体带 unilateral: true", async () => {
    const posts: Array<{ url: string; body: unknown }> = [];
    open(posts);
    for (const id of ["rd-new", "rd-wait", "rd-told"]) {
      await pick(id);
      await waitFor(() => expect(screen.queryByTestId("reconciliation-review-reason")).not.toBeNull());
      expect(screen.queryByTestId("reconciliation-review-unilateral")).toBeNull();
    }
    await pick("rd-late");
    await waitFor(() => expect(screen.queryByTestId("reconciliation-review-unilateral")).not.toBeNull());
    fireEvent.click(screen.getByTestId("reconciliation-review-unilateral"));
    fireEvent.change(screen.getByTestId("reconciliation-review-reason"), { target: { value: "以银行到账为准" } });
    fireEvent.click(screen.getByTestId("reconciliation-review-submit"));
    await waitFor(() => expect(sent(posts, "rd-late/close")).toMatchObject({ close_reason: "以银行到账为准", unilateral: true, evidence_attachment_ids: [] }));
  });

  it("详情显示说明渠道、期限、渠道说明与处理结论", async () => {
    open();
    await waitFor(() => expect(screen.queryByTestId("reconciliation-difference-row-rd-done")).not.toBeNull());
    fireEvent.click(screen.getByTestId("reconciliation-difference-row-rd-done"));
    const drawer = screen.getByTestId("row-detail-drawer").textContent ?? "";
    for (const text of ["说明渠道美团", "请渠道说明时间2026年7月2日 11:00", "渠道说明期限2026年7月3日 11:00", "处理结论（关闭原因与依据）单方认定（美团"]) expect(drawer).toContain(text);
    fireEvent.keyDown(window, { key: "Escape" });
    await waitFor(() => expect(screen.queryByTestId("row-detail-drawer")).toBeNull());
    fireEvent.click(screen.getByTestId("reconciliation-difference-row-rd-told"));
    expect(screen.getByTestId("row-detail-drawer").textContent).toContain("渠道说明渠道漏传一笔");
  });
});

// 第十八批 Y 段复核修复（BSM:1682「按营业日生成日结批次。」；ENUM:191「差异未关闭期间，高价值差异所涉营业日的日结不得确认锁定」）：180-R1 起对账批次随日结生成，
// 同页日结区块生成日结后重读对账批次与差异，「登记差异」批次下拉即出现新批次；范围内还没有任何批次和差异时空态只挡列表，登记表单照常可见。
// ENUM:202「渠道接入前的人工录入必须同时上传渠道提供的对账单原件作为凭证」：登记差异与提交复核两处上传控件另收 PDF、Excel、CSV 原件。走真实客户端，假响应用文本体。
describe("ReconciliationPage 生成日结后重读批次与对账单原件格式", () => {
  const OLD_BATCH = { id: "rb-1", batch_no: "RB-0001", scope_type: "bar", scope_id: "bar_a", business_date: "2026-07-01", status: "open", created_at: "2026-07-02T01:00:00Z" };
  const NEW_BATCH = { id: "rb-2", batch_no: "RB-0002", scope_type: "project", scope_id: "proj_1", business_date: "2026-11-02", status: "open", created_at: "2026-11-03T01:00:00Z" };
  const HANDLING = { id: "rd-h", batch_id: "rb-1", difference_type: "amount", business_ref: "pay-h", amount_cent: 2500, expected_amount_cent: 10000,
    actual_amount_cent: 7500, source: "manual", status: "pending_handling", created_at: "2026-07-02T02:00:00Z", evidence_attachment_ids: [] };

  function body(data: unknown, status = 200): Response {
    return new Response(JSON.stringify(status < 400 ? { success: true, code: "OK", message: "success", data } : { success: false, code: "FORBIDDEN", message: "无权限" }),
      { status, headers: { "content-type": "application/json" } });
  }

  // 生成日结（POST /api/v1/finance/daily-closes）之后，批次接口才带上随日结生成的新批次。
  function stub(batches: unknown[], differences: unknown[] = []) {
    let generated = false;
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (init?.method === "POST" && url.endsWith("/api/v1/finance/daily-closes")) {
        generated = true;
        return Promise.resolve(body({ id: "dc-new", business_date: "2026-11-02", scope_type: "project", scope_id: "proj_1", status: "pending_confirm" }));
      }
      if (url.includes("/analytics/metric-detail")) return Promise.resolve(body(null, 403));
      if (url.includes("/reconciliation/batches")) {
        const items = generated ? [...batches, NEW_BATCH] : batches;
        return Promise.resolve(body({ items, page: 1, page_size: 50, total: items.length }));
      }
      if (url.includes("/reconciliation/differences")) return Promise.resolve(body({ items: differences, page: 1, page_size: 50, total: differences.length }));
      return Promise.resolve(body({ items: [], page: 1, page_size: 20, total: 0 }));
    }));
  }

  function renderReal() {
    render(<ReconciliationPage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
  }

  // 中文日期选择器：选年 → 选月 → 选日（同 FinanceDailyClosePanel.test.tsx）。
  async function pickDate(year: string, month: string, day: string) {
    fireEvent.click(screen.getByTestId("daily-close-date"));
    fireEvent.click(await screen.findByRole("button", { name: "选择年月" }));
    fireEvent.click(screen.getByRole("button", { name: "选择年份" }));
    fireEvent.click(screen.getByRole("button", { name: year }));
    fireEvent.click(screen.getByRole("button", { name: month }));
    fireEvent.click(screen.getByRole("button", { name: day }));
    await waitFor(() => expect(screen.getByTestId("daily-close-date").textContent).toContain(`${year}年`));
  }

  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/finance/reconciliation");
  });

  it("范围内还没有任何批次和差异时显示暂无数据，「登记差异」表单照常可见", async () => {
    stub([]);
    renderReal();
    await waitFor(() => expect(screen.queryByTestId("admin-empty")).not.toBeNull());
    await waitFor(() => expect(screen.queryByTestId("reconciliation-register-form")).not.toBeNull());
  });

  it("同页日结区块生成日结后，「登记差异」批次下拉出现随日结生成的新批次，批次数随之更新", async () => {
    stub([OLD_BATCH]);
    renderReal();
    await waitFor(() => expect((screen.queryByTestId("reconciliation-register-batch") as HTMLSelectElement | null)?.options.length).toBe(2));
    await waitFor(() => expect(screen.queryByTestId("daily-close-generate-submit")).not.toBeNull());

    await pickDate("2026", "11月", "2");
    fireEvent.change(screen.getByLabelText("范围编号"), { target: { value: "proj_1" } });
    fireEvent.click(screen.getByTestId("daily-close-generate-submit"));
    await waitFor(() => expect([...(screen.getByTestId("reconciliation-register-batch") as HTMLSelectElement).options].map((option) => option.textContent))
      .toContain("2026年11月2日 · 项目 proj_1"));
    expect(screen.getByTestId("reconciliation-kpi-batches").textContent).toBe("2");
  });

  it("登记差异与提交复核两处上传控件除照片、视频外另收 PDF、Excel、CSV，并写明支持 PDF、Excel、CSV 原件", async () => {
    stub([OLD_BATCH], [HANDLING]);
    renderReal();
    await waitFor(() => expect(screen.queryByTestId("reconciliation-review-attachment")).not.toBeNull());
    for (const testId of ["reconciliation-register-statement", "reconciliation-review-attachment"]) {
      const input = screen.getByTestId(testId);
      expect(input.getAttribute("accept")).toBe("image/*,video/*,.pdf,.xlsx,.csv");
      expect(input.closest("label")?.textContent).toContain("支持 PDF、Excel、CSV 原件");
    }
  });
});

// 第十八批 Z 段第 188 条 188-R2（BSM:1803「封账由财务部门执行，条件是账目已算清楚、经确认无误、四流一致。」；PGM:664 封账由财务中心负责；
// 第十八批裁决 41「财务中心按综合体＋月份在平台办理；……封账不能撤销，不另加拦截」）：对账差异页的封账区块，持 finance.period_close.execute 才显示。
// 第十八批 ET 段第 753 条 753-R4（BSM:1804「封账时对本期实际发生的每一类业务逐项核对，缺少生效配置、缺任一项核对结果或差异未清的，一律不得封账」）：
// 勾选框改成逐类核对单。走真实客户端，假响应用文本体。
describe("ReconciliationPage 188-R2 封账区块", () => {
  const CLOSED = { id: "pc-1", project_id: "proj_1", period_month: "2026-06", closed_by: "usr-fin-9", closed_at: "2026-07-03T02:30:00Z" };
  const NEW_CLOSE = { id: "pc-2", project_id: "proj_1", period_month: "2026-07", closed_by: "usr-fin-9", closed_at: "2026-08-02T03:00:00Z" };
  const NO_CONFIG = "以下本期发生的业务类型没有已生效的四流核对配置，不能封账：供应链成本";
  const CHECKS = "/api/v1/finance/period-closes/four-flow-checks";
  const empty = { result: null, note: null, checked_by: null, checked_by_name: null, checked_at: null };
  const BAR_ITEMS = [
    { item_no: 1, name: "合同流", method: "核对合同与报价单", result: "passed", note: null, checked_by: "usr-fin-9", checked_by_name: "赵六", checked_at: "2026-08-01T02:30:00Z" },
    { item_no: 2, name: "资金流", method: "核对银行流水", ...empty },
    { item_no: 3, name: "票据流", method: "核对发票", ...empty },
    { item_no: 4, name: "货物流", method: "核对出入库单", ...empty },
  ];
  const sheetOf = (items: unknown[], closed = false) => ({ project_id: "proj_1", period_month: "2026-07", closed, missing_config: closed ? [] : ["供应链成本", "手工录入"],
    types: [{ type: "bar", type_label: "酒吧", items }, { type: "stored_value_topup", type_label: "通用卡储值充值", items: BAR_ITEMS.map((item) => ({ ...item, ...empty })) }] });
  type Call = { url: string; method?: string; body: unknown };

  function respond(status: number, payload: unknown): Response {
    return new Response(JSON.stringify(payload), { status, headers: { "content-type": "application/json" } });
  }
  const ok = (data: unknown) => respond(200, { success: true, code: "OK", message: "success", data });

  // 封账成功后列表才带上新封账月份；postStatus=409 时按后端原样返回中文提示。
  // 核对单按 sheet 返回，保存一类后返回 saved。
  function stub(calls: Call[], postStatus = 200, sheet: unknown = sheetOf(BAR_ITEMS), saved: unknown = sheet) {
    let rows: unknown[] = [CLOSED];
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      calls.push({ url, method: init?.method, body: init?.body });
      if (url.includes(CHECKS)) return Promise.resolve(ok(init?.method === "POST" ? saved : sheet));
      if (url.includes("/api/v1/finance/period-closes") && init?.method === "POST") {
        if (postStatus !== 200) {
          return Promise.resolve(respond(postStatus, { success: false, code: "STATE_CONFLICT", detail_code: "PERIOD_CLOSE_FOUR_FLOW_CONFIG_MISSING", message: NO_CONFIG }));
        }
        rows = [NEW_CLOSE, CLOSED];
        return Promise.resolve(ok(NEW_CLOSE));
      }
      if (url.includes("/api/v1/finance/period-closes")) return Promise.resolve(ok({ items: rows, page: 1, page_size: 20, total: rows.length }));
      if (url.includes("/analytics/metric-detail")) return Promise.resolve(respond(403, { success: false, code: "FORBIDDEN", message: "无权限" }));
      return Promise.resolve(ok({ items: [], page: 1, page_size: 20, total: 0 }));
    }));
  }

  function renderReal(effectivePermissions: EffectivePermissionsState = ADMIN_PERMS) {
    return render(<ReconciliationPage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={effectivePermissions} />);
  }

  // 先等本区块读出已封账列表、对账区空态落定，再操作。
  async function settled() {
    await waitFor(() => expect(screen.queryByTestId("finance-period-close-row-pc-1")).not.toBeNull());
    await waitFor(() => expect(screen.queryByTestId("admin-empty")).not.toBeNull());
  }

  // 填综合体编号；中文月份选择器选年 → 选月。
  function fillForm() {
    fireEvent.change(screen.getByTestId("finance-period-close-project"), { target: { value: "proj_1" } });
    fireEvent.blur(screen.getByTestId("finance-period-close-project"));
    fireEvent.click(screen.getByTestId("finance-period-close-month"));
    fireEvent.click(screen.getByRole("button", { name: "选择年份" }));
    fireEvent.click(screen.getByRole("button", { name: "2026" }));
    fireEvent.click(screen.getByRole("button", { name: "7月" }));
  }

  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    window.history.replaceState({}, "", "/admin/finance/reconciliation");
  });

  it("持 finance.period_close.execute 才显示封账区块", async () => {
    stub([]);
    const view = renderReal({ status: "ready", value: { grants: ["finance.reconciliation.view", "finance.period_close.execute"], denies: [], wildcard: false } });
    await waitFor(() => expect(screen.queryByTestId("finance-period-close-panel")).not.toBeNull());
    view.unmount();
    renderReal({ status: "ready", value: { grants: ["finance.reconciliation.view", "finance.daily_close.manage"], denies: [], wildcard: false } });
    await waitFor(() => expect(screen.queryByTestId("admin-empty")).not.toBeNull());
    expect(screen.queryByTestId("finance-period-close-panel")).toBeNull();
  });

  it("已封账列表显示月份、综合体、封账人与封账时间", async () => {
    stub([]);
    renderReal();
    await waitFor(() => expect(screen.queryByTestId("finance-period-close-row-pc-1")).not.toBeNull());
    const text = screen.getByTestId("finance-period-close-row-pc-1").textContent ?? "";
    expect(text).toContain("2026年6月");
    expect(text).toContain("proj_1");
    expect(text).toContain("usr-fin-9");
    expect(text).toContain("2026年7月3日 10:30"); // 第 377 条 377-R1：带 Z 的时刻按北京时间显示（02:30Z）
  });

  it("没填综合体编号或月份不弹确认、不发请求", async () => {
    const calls: Call[] = [];
    stub(calls);
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    renderReal();
    await settled();
    fireEvent.change(screen.getByTestId("finance-period-close-project"), { target: { value: "proj_1" } });
    fireEvent.blur(screen.getByTestId("finance-period-close-project"));
    fireEvent.click(screen.getByTestId("finance-period-close-submit"));
    await waitFor(() => expect(screen.queryByTestId("finance-period-close-error")?.textContent).toBe("请填写综合体编号、选择月份"));
    expect(confirm).not.toHaveBeenCalled();
    expect(calls.some((call) => call.method === "POST" || call.url.includes(CHECKS))).toBe(false);
  });

  it("二次确认后以蛇形键 POST，键恰为 project_id、period_month、idempotency_key，列表随即出现新封账月份", async () => {
    const calls: Call[] = [];
    stub(calls);
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    renderReal();
    await settled();
    fillForm();
    fireEvent.click(screen.getByTestId("finance-period-close-submit"));
    await waitFor(() => expect(screen.queryByTestId("finance-period-close-row-pc-2")).not.toBeNull());
    expect(String(confirm.mock.calls[0]?.[0])).toContain("封账由财务部门执行，条件是账目已算清楚、经确认无误、四流一致。");
    const post = calls.find((call) => call.method === "POST")!;
    expect(post.url.endsWith("/api/v1/finance/period-closes")).toBe(true);
    const sent = JSON.parse(String(post.body));
    expect(Object.keys(sent).sort()).toEqual(["idempotency_key", "period_month", "project_id"]);
    expect(sent).toMatchObject({ project_id: "proj_1", period_month: "2026-07" });
  });

  it("缺四流核对配置被拒 409 时原样显示后端中文提示", async () => {
    stub([], 409);
    vi.spyOn(window, "confirm").mockReturnValue(true);
    renderReal();
    await settled();
    fillForm();
    fireEvent.click(screen.getByTestId("finance-period-close-submit"));
    await waitFor(() => expect(screen.queryByTestId("finance-period-close-error")?.textContent ?? "").toContain(NO_CONFIG));
  });

  it("填好综合体与月份后按业务类型列出四项、核对方法与已存结果，缺配置的类型列在上方", async () => {
    const calls: Call[] = [];
    stub(calls);
    renderReal();
    await settled();
    fillForm();
    await waitFor(() => expect(screen.queryByTestId("finance-four-flow-type-bar")).not.toBeNull());
    expect(calls.filter((call) => call.url.includes(CHECKS)).map((call) => call.url.slice(call.url.indexOf("?")))).toEqual(["?project_id=proj_1&period_month=2026-07"]);
    const bar = screen.getByTestId("finance-four-flow-type-bar").textContent ?? "";
    expect(bar).toContain("酒吧（按日结汇总）");
    for (const text of ["合同流", "核对合同与报价单", "资金流", "核对银行流水", "票据流", "核对发票", "货物流", "核对出入库单", "赵六（usr-fin-9）", "2026年8月1日 10:30"]) {
      expect(bar).toContain(text);
    }
    expect((screen.getByTestId("finance-four-flow-result-bar-1") as HTMLSelectElement).value).toBe("passed");
    expect((screen.getByTestId("finance-four-flow-result-bar-2") as HTMLSelectElement).value).toBe("");
    expect(Array.from((screen.getByTestId("finance-four-flow-result-bar-2") as HTMLSelectElement).options).map((option) => option.text)).toEqual(["请选择", "核对通过", "差异未清"]);
    expect(screen.getByTestId("finance-four-flow-type-stored_value_topup").textContent).toContain("通用卡储值充值（按充值流水）");
    expect(screen.getByTestId("finance-four-flow-missing").textContent).toContain("供应链成本、手工录入");
    expect(screen.getByTestId("finance-four-flow-low-value").textContent).toBe("已按低价值登记的对账差异按规定带账进入下期，不算差异未清，在说明里写明即可。");
  });

  it("保存一类只提交这一类里已选结果且改动过的项（带页面所见的名称与方法），保存后按返回的核对单显示核对人，没选结果的项说明还在", async () => {
    const calls: Call[] = [];
    const checked = { ...BAR_ITEMS[1], result: "difference", note: "差 200 元待银行回单", checked_by: "usr-fin-7", checked_by_name: "钱七", checked_at: "2026-08-02T01:00:00Z" };
    stub(calls, 200, sheetOf(BAR_ITEMS), sheetOf([BAR_ITEMS[0], checked, BAR_ITEMS[2], BAR_ITEMS[3]]));
    renderReal();
    await settled();
    fillForm();
    await waitFor(() => expect(screen.queryByTestId("finance-four-flow-type-bar")).not.toBeNull());
    expect((screen.getByTestId("finance-four-flow-save-bar") as HTMLButtonElement).disabled).toBe(true);
    fireEvent.change(screen.getByTestId("finance-four-flow-result-bar-2"), { target: { value: "difference" } });
    fireEvent.change(screen.getByTestId("finance-four-flow-note-bar-2"), { target: { value: " 差 200 元待银行回单 " } });
    fireEvent.change(screen.getByTestId("finance-four-flow-note-bar-3"), { target: { value: "等发票" } });
    fireEvent.click(screen.getByTestId("finance-four-flow-save-bar"));
    await waitFor(() => expect(screen.getByTestId("finance-four-flow-type-bar").textContent).toContain("钱七（usr-fin-7）"));
    const post = calls.find((call) => call.method === "POST")!;
    expect(post.url.endsWith(CHECKS)).toBe(true);
    const { idempotency_key: key, ...sent } = JSON.parse(String(post.body));
    expect(key).toBeTruthy();
    expect(sent).toEqual({ project_id: "proj_1", period_month: "2026-07", type: "bar", results: [{ item_no: 2, name: "资金流", method: "核对银行流水", result: "difference", note: "差 200 元待银行回单" }] });
    expect((screen.getByTestId("finance-four-flow-note-bar-3") as HTMLInputElement).value).toBe("等发票");
    expect((screen.getByTestId("finance-four-flow-result-bar-2") as HTMLSelectElement).value).toBe("difference");
    expect((screen.getByTestId("finance-four-flow-save-bar") as HTMLButtonElement).disabled).toBe(true);
  });

  it("已封账月份的核对单只读显示当时的核对项与结果", async () => {
    stub([], 200, sheetOf(BAR_ITEMS.map((item) => ({ ...BAR_ITEMS[0], item_no: item.item_no, name: item.name, method: item.method, note: "低价值差异带入下期" })), true));
    renderReal();
    await settled();
    fillForm();
    await waitFor(() => expect(screen.queryByTestId("finance-four-flow-type-bar")).not.toBeNull());
    const bar = screen.getByTestId("finance-four-flow-type-bar");
    expect(bar.textContent).toContain("核对通过");
    expect(bar.textContent).toContain("低价值差异带入下期");
    expect(bar.querySelectorAll("select, input, button")).toHaveLength(0);
  });
});
