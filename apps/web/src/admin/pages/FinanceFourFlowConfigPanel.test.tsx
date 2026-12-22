// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import { ReconciliationPage } from "./ReconciliationPage";
import { AdminApi } from "../client/adminClient";

// 第十八批 ET 段第 753 条 753-R4（BSM:1804「四流的四个核对项及各自的核对方法，由财务按业务类型逐类配置，经审批后生效」；BSM:521「必须填写生效起始日期」；
// 规矩 48 没批的本人撤回）：对账差异页的封账四流核对配置区块。从页面渲染，走真实客户端，假响应用文本体。
const CONFIGS = "/api/v1/finance/four-flow-configs";
const PENDING_HINT = "已有一份待审批的封账四流核对配置，批准、驳回或撤回后才能再提交";
type Call = { url: string; method?: string; body: unknown };

const items = (tag: string) => ["合同流", "资金流", "票据流", "货物流"].map((name) => ({ name, method: `${tag}核对${name}` }));
const version = (id: string, status: string, effectiveFrom: string, types: unknown[], more: Record<string, unknown> = {}) => ({ id, types, effective_from: effectiveFrom,
  reason: "季度调整", status, submitted_by: "usr-fin-9", submitted_by_name: "赵六", submitted_at: "2026-07-01T02:00:00Z", review_id: `rv-${id}`,
  decided_by: status === "approved" ? "usr-boss" : null, decided_by_name: status === "approved" ? "钱七" : null,
  decided_at: status === "approved" ? "2026-07-02T02:30:00Z" : null, ...more });
const NOW = version("v1", "approved", "2026-07-01", [{ type: "bar", type_label: "酒吧", items: items("现行") }]);
const FUTURE = version("v2", "approved", "2026-12-01", [{ type: "bar", type_label: "酒吧", items: items("下期") }, { type: "manual", type_label: "手工录入", items: items("手工") }]);
const PENDING = version("v3", "pending_review", "2027-01-01", [{ type: "supply_cost", type_label: "供应链成本", items: items("待审") }]);
const CATALOG = [{ type: "bar", type_label: "酒吧" }, { type: "supply_cost", type_label: "供应链成本" }, { type: "manual", type_label: "手工录入" }, { type: "stored_value_topup", type_label: "通用卡储值充值" }];

function respond(status: number, payload: unknown): Response {
  return new Response(JSON.stringify(payload), { status, headers: { "content-type": "application/json" } });
}
const ok = (data: unknown) => respond(200, { success: true, code: "OK", message: "success", data });

function stub(calls: Call[], configs: unknown, postStatus = 200) {
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    calls.push({ url, method: init?.method, body: init?.body });
    if (url.includes(CONFIGS)) {
      if (init?.method !== "POST") return Promise.resolve(ok(configs));
      return Promise.resolve(postStatus === 200 ? ok(PENDING) : respond(postStatus, { success: false, code: "STATE_CONFLICT", detail_code: "FOUR_FLOW_CONFIG_PENDING", message: PENDING_HINT }));
    }
    return Promise.resolve(ok({ items: [], page: 1, page_size: 20, total: 0 }));
  }));
}

function renderPage(grants: string[], userId = "usr-fin-9") {
  return render(<ReconciliationPage api={new AdminApi("test-token")} user={{ id: userId, username: "fin", accountType: "staff" }} setActionResult={vi.fn()} setGlobalError={vi.fn()}
    effectivePermissions={{ status: "ready", value: { grants: ["finance.reconciliation.view", ...grants], denies: [], wildcard: false } }} />);
}
const MANAGE = ["finance.four_flow_config.manage"];
const value = (testId: string) => (screen.getByTestId(testId) as HTMLInputElement).value;
const postOf = (calls: Call[]) => {
  const post = calls.find((call) => call.method === "POST")!;
  const { idempotency_key: key, ...body } = JSON.parse(String(post.body));
  expect(key).toBeTruthy();
  return { url: post.url, body };
};

describe("ReconciliationPage 753-R4 封账四流核对配置区块", () => {
  // 北京时间 2026-08-02 01:00，世界时还是 8 月 1 日：默认生效日按北京日历日。
  beforeEach(() => { vi.useFakeTimers({ toFake: ["Date"], now: new Date("2026-08-01T17:00:00Z") }); });
  afterEach(() => { vi.useRealTimers(); vi.unstubAllGlobals(); vi.restoreAllMocks(); });

  it("持 finance.four_flow_config.manage 才显示，没有码不读配置", async () => {
    const calls: Call[] = [];
    stub(calls, { current: NOW, versions: [NOW], types: CATALOG });
    const view = renderPage(MANAGE);
    await waitFor(() => expect(screen.queryByTestId("four-flow-config-panel")).not.toBeNull());
    view.unmount();
    calls.length = 0;
    renderPage([]);
    await waitFor(() => expect(screen.queryByTestId("admin-empty")).not.toBeNull());
    expect(screen.queryByTestId("four-flow-config-panel")).toBeNull();
    expect(calls.some((call) => call.url.includes(CONFIGS))).toBe(false);
  });

  it("显示今天生效的配置；编辑区以生效日最晚的已批准版本预填，版本列表写状态、提交人与审批人", async () => {
    stub([], { current: NOW, versions: [PENDING, NOW, FUTURE], types: CATALOG });
    renderPage(MANAGE);
    await waitFor(() => expect(screen.queryByTestId("four-flow-config-type-bar")).not.toBeNull());
    expect(value("four-flow-config-method-bar-1")).toBe("下期核对合同流");
    expect(value("four-flow-config-name-manual-4")).toBe("货物流");
    // 默认生效日跟到它的生效日：早于它的新版到 12 月 1 日会被它盖回去。
    expect(screen.getByTestId("four-flow-config-from").textContent).toContain("2026年12月1日");
    expect(screen.queryByTestId("four-flow-config-type-supply_cost")).toBeNull();
    expect(screen.getByTestId("four-flow-config-type-bar").textContent).toContain("酒吧（按日结汇总）");
    expect(screen.getByTestId("four-flow-config-type-manual").textContent).toContain("手工录入（按应收应付台账）");
    const current = screen.getByTestId("four-flow-config-current").textContent ?? "";
    expect(current).toContain("2026年7月1日");
    expect(current).toContain("现行核对资金流");
    expect(current).not.toContain("下期核对资金流");
    const future = screen.getByTestId("four-flow-config-version-v2").textContent ?? "";
    for (const text of ["2026年12月1日", "已批准", "赵六（usr-fin-9）", "2026年7月1日 10:00", "钱七（usr-boss）", "2026年7月2日 10:30"]) expect(future).toContain(text);
    expect(screen.getByTestId("four-flow-config-version-v3").textContent).toContain("审批中");
  });

  it("还没有配置时编辑区为空；从目录里加类、去掉一类，提交体为逐类四项加生效起始日期与理由", async () => {
    const calls: Call[] = [];
    stub(calls, { current: null, versions: [], types: CATALOG });
    renderPage(MANAGE);
    await waitFor(() => expect((screen.queryByTestId("four-flow-config-add") as HTMLSelectElement | null)?.options.length).toBe(5));
    expect(screen.getByTestId("four-flow-config-current").textContent).toContain("还没有已生效的配置");
    for (const type of ["bar", "stored_value_topup"]) fireEvent.change(screen.getByTestId("four-flow-config-add"), { target: { value: type } });
    expect(Array.from((screen.getByTestId("four-flow-config-add") as HTMLSelectElement).options).map((option) => option.value)).toEqual(["", "supply_cost", "manual"]);
    expect(screen.getByTestId("four-flow-config-type-stored_value_topup").textContent).toContain("通用卡储值充值（按充值流水）");
    fireEvent.click(screen.getByTestId("four-flow-config-remove-bar"));
    expect(screen.queryByTestId("four-flow-config-type-bar")).toBeNull();
    items("储值").forEach((item, i) => {
      fireEvent.change(screen.getByTestId(`four-flow-config-name-stored_value_topup-${i + 1}`), { target: { value: item.name } });
      fireEvent.change(screen.getByTestId(`four-flow-config-method-stored_value_topup-${i + 1}`), { target: { value: item.method } });
    });
    fireEvent.change(screen.getByTestId("four-flow-config-reason"), { target: { value: "首次配置" } });
    fireEvent.click(screen.getByTestId("four-flow-config-submit"));
    await waitFor(() => expect(calls.some((call) => call.method === "POST")).toBe(true));
    const { url, body } = postOf(calls);
    expect(url.endsWith(CONFIGS)).toBe(true);
    expect(body).toEqual({ types: [{ type: "stored_value_topup", items: items("储值") }], effective_from: "2026-08-02", reason: "首次配置" });
    // 提交后重读版本列表。
    await waitFor(() => expect(calls.filter((call) => call.url.includes(CONFIGS) && call.method !== "POST")).toHaveLength(2));
  });

  it("提交被拒 409 时原样显示后端中文提示，已填内容保留", async () => {
    stub([], { current: NOW, versions: [NOW], types: CATALOG }, 409);
    renderPage(MANAGE);
    await waitFor(() => expect(screen.queryByTestId("four-flow-config-type-bar")).not.toBeNull());
    expect(screen.getByTestId("four-flow-config-from").textContent).toContain("2026年8月2日");
    fireEvent.change(screen.getByTestId("four-flow-config-method-bar-1"), { target: { value: "改成核对原件" } });
    fireEvent.change(screen.getByTestId("four-flow-config-reason"), { target: { value: "改方法" } });
    fireEvent.click(screen.getByTestId("four-flow-config-submit"));
    await waitFor(() => expect(screen.queryByTestId("four-flow-config-error")?.textContent ?? "").toContain(PENDING_HINT));
    expect(value("four-flow-config-method-bar-1")).toBe("改成核对原件");
    expect(value("four-flow-config-reason")).toBe("改方法");
  });

  it("待审的版本提交人可以撤回，别人的按钮置灰并写明原因；已批准的没有撤回", async () => {
    const calls: Call[] = [];
    stub(calls, { current: NOW, versions: [PENDING, NOW], types: CATALOG });
    const view = renderPage(MANAGE, "usr-other");
    await waitFor(() => expect(screen.queryByTestId("four-flow-config-withdraw-v3")).not.toBeNull());
    expect((screen.getByTestId("four-flow-config-withdraw-v3") as HTMLButtonElement).disabled).toBe(true);
    expect(screen.getByTestId("four-flow-config-version-v3").textContent).toContain("只有提交人本人或最高权限能撤回");
    expect(screen.queryByTestId("four-flow-config-withdraw-v1")).toBeNull();
    view.unmount();
    renderPage(MANAGE);
    await waitFor(() => expect(screen.queryByTestId("four-flow-config-withdraw-v3")).not.toBeNull());
    fireEvent.click(screen.getByTestId("four-flow-config-withdraw-v3"));
    await waitFor(() => expect(calls.some((call) => call.method === "POST")).toBe(true));
    const { url, body } = postOf(calls);
    expect(url.endsWith(`${CONFIGS}/v3/withdraw`)).toBe(true);
    expect(body).toEqual({});
  });
});
