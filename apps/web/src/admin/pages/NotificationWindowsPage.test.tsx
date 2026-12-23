// 文件版本：V0.04
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { NotificationWindowsPage } from "./NotificationWindowsPage";
import { AdminApi } from "../client/adminClient";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState } from "../types";

const WINDOWS = [
  { windowKey: "contract.renewal", days: 30, description: "商户合同续约提醒提前天数" },
  { windowKey: "leasing.lead_follow_up", days: 3, description: "招商线索未跟进提醒天数" },
];
function makeApi(get = vi.fn().mockImplementation(async (path: string) => (path.includes("saved-bottles") ? [] : WINDOWS)), post = vi.fn().mockResolvedValue({})): AdminApiClient {
  return { get, getPaged: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 10 }), post, put: vi.fn().mockResolvedValue({}), patch: vi.fn().mockResolvedValue({}), delete: vi.fn().mockResolvedValue({}) };
}
const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
function renderPage(api: AdminApiClient) {
  const props: AdminPageProps = { api, user: { id: "u1", username: "admin", accountType: "platform_admin" }, setActionResult: vi.fn(), setGlobalError: vi.fn(), effectivePermissions: ADMIN_PERMS };
  render(<NotificationWindowsPage {...props} />);
}

describe("NotificationWindowsPage 提醒窗配置(V219)", () => {
  it("读回提醒窗并展示中文描述", async () => {
    const get = vi.fn().mockImplementation(async (path: string) => (path.includes("saved-bottles") ? [] : WINDOWS));
    renderPage(makeApi(get));
    await waitFor(() => expect(get).toHaveBeenCalledWith("/api/v1/analytics/notification-windows"));
    await waitFor(() => expect(screen.getByTestId("notification-windows-table").textContent).toContain("续约"));
  });

  it("1091-R9：线索未跟进、合同续约带上下限保存，缺一个不提交，别的配置项不要求", async () => {
    const post = vi.fn().mockResolvedValue({});
    const setGlobalError = vi.fn();
    const windows = [
      { ...WINDOWS[0], minDays: 7, maxDays: 90 },
      { ...WINDOWS[1], minDays: null, maxDays: null },
      { windowKey: "other.window", days: 5, description: "别的提醒天数" },
    ];
    const get = vi.fn().mockImplementation(async (path: string) => (path.includes("saved-bottles") ? [] : windows));
    render(<NotificationWindowsPage api={makeApi(get, post)} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={setGlobalError} effectivePermissions={ADMIN_PERMS} />);
    const row = (key: string) => screen.queryByTestId(`notification-window-${key}`)?.textContent ?? "";
    await waitFor(() => expect(row("contract.renewal")).toContain("30（下限 7，上限 90）"));
    expect(row("leasing.lead_follow_up")).toContain("3（上下限未配置）");
    expect(screen.queryByLabelText("other.window 下限")).toBeNull();

    const save = (key: string) => fireEvent.click(screen.getByTestId(`notification-window-save-${key}`));
    const fill = (label: string, value: string) => fireEvent.change(screen.getByLabelText(label), { target: { value } });
    fill("leasing.lead_follow_up 下限", "1");
    save("leasing.lead_follow_up");
    await waitFor(() => expect(setGlobalError).toHaveBeenCalledWith("天数、下限、上限须同时填写整数，满足 1 ≤ 下限 ≤ 天数 ≤ 上限"));
    fill("leasing.lead_follow_up 上限", "2");
    save("leasing.lead_follow_up");
    expect(setGlobalError).toHaveBeenCalledTimes(2);
    expect(post).not.toHaveBeenCalled();

    // 天数不改，只补上下限。
    fill("leasing.lead_follow_up 上限", "10");
    save("leasing.lead_follow_up");
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/analytics/notification-windows",
      { windowKey: "leasing.lead_follow_up", days: 3, minDays: 1, maxDays: 10 }));
    // 上下限已填过的，只改天数不用重填。
    fill("contract.renewal 天数", "45");
    save("contract.renewal");
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/analytics/notification-windows",
      { windowKey: "contract.renewal", days: 45, minDays: 7, maxDays: 90 }));
    fill("other.window 天数", "6");
    save("other.window");
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/analytics/notification-windows", { windowKey: "other.window", days: 6 }));
  });
});

// 复核修（BSM:1072「到期前按后台配置的提醒节点各发一次短信提醒（业务参数，按项目可配，出厂默认到期前第 14 天、第 7 天、
// 第 3 天、第 1 天）」）：后台能读出当前节点（出厂行＋各项目行），并按项目改节点。
describe("NotificationWindowsPage 存酒到期提醒节点", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("读出出厂节点 14/7/3/1，按本项目改节点提交蛇形请求体", async () => {
    const sent: { method: string; url: string; body: unknown }[] = [];
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = (init?.method ?? "GET").toUpperCase();
      if (method !== "GET") sent.push({ method, url, body: JSON.parse(String(init?.body)) });
      const data = url.includes("/inventory/saved-bottles/reminder-policy")
        ? (method === "GET" ? { items: [{ scope_id: "global", reminder_days: [14, 7, 3, 1] }], page: 1, page_size: 1, total: 1 } : { scope_id: "project:prj_a", reminder_days: [10, 5, 1] })
        : { items: [], page: 1, page_size: 50, total: 0 };
      return Promise.resolve(new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }), { status: 200, headers: { "content-type": "application/json" } }));
    }));
    renderPage(new AdminApi("test-token"));
    await waitFor(() => expect(screen.queryByTestId("saved-bottle-reminder-policy-table")?.textContent ?? "").toContain("到期前第 14、7、3、1 天"));
    expect(screen.getByTestId("saved-bottle-reminder-policy-table").textContent).toContain("出厂默认");
    fireEvent.change(screen.getByLabelText("存酒提醒项目编号"), { target: { value: "prj_a" } });
    fireEvent.change(screen.getByLabelText("存酒提醒节点"), { target: { value: "10,5，1" } });
    fireEvent.click(screen.getByTestId("saved-bottle-reminder-policy-save"));
    await waitFor(() => expect(sent).toHaveLength(1));
    expect(sent[0]!.method).toBe("PUT");
    expect(sent[0]!.url).toContain("/api/v1/inventory/saved-bottles/reminder-policy");
    expect(sent[0]!.body).toMatchObject({ scope_id: "project:prj_a", reminder_days: [10, 5, 1] });
    expect(sent[0]!.body).toHaveProperty("idempotency_key");
  });
});

// 第十八批 AP 段第 254 条 254-R7（BSM:1073「……②申请手机号在本项目内满足后台配置的任一消费历史条件（安全阈值，按项目可配，调整须最高权限审批并留痕……
// 须同时配置上下限）……」；BSM:1072「……客户存酒有效期（业务参数，按项目可配……须同时配置上下限）……转存次数不得超过后台配置的上限（业务参数，按项目可配……）
// ……顺延该酒吧当前配置的期限（业务参数，按酒吧可配……）……」）：两项策略各一区块，按权限显示；读出出厂行；缺上下限不发请求；请求体蛇形键。
describe("NotificationWindowsPage 人工例外取酒消费历史条件与存酒有效期、转存参数（254-R7）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it("读出两项策略出厂行；缺上下限不发请求；按项目、按酒吧提交蛇形请求体", async () => {
    const sent: { method: string; url: string; body: Record<string, unknown> }[] = [];
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = (init?.method ?? "GET").toUpperCase();
      if (method !== "GET") sent.push({ method, url, body: JSON.parse(String(init?.body)) });
      const page = (items: unknown[]) => ({ items, page: 1, page_size: items.length, total: items.length });
      const data = method !== "GET" ? {}
        : url.includes("/saved-bottles/manual-pickup-policy")
          ? page([{ project_id: "global", orders_within1m: 2, orders_within3m: 3, orders_total: 5, min_orders: null, max_orders: null }])
          : url.includes("/saved-bottles/renewal-policy")
            ? page([
              { policy_key: "extension_days", scope_id: "global", numeric_value: 30, min_value: null, max_value: null, version: 1 },
              { policy_key: "max_renewals", scope_id: "global", numeric_value: 2, min_value: null, max_value: null, version: 1 },
              { policy_key: "validity_days", scope_id: "global", numeric_value: 30, min_value: null, max_value: null, version: 1 },
            ])
            : page([]);
      return Promise.resolve(new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }), { status: 200, headers: { "content-type": "application/json" } }));
    }));
    renderPage(new AdminApi("test-token"));
    await waitFor(() => expect(screen.queryByTestId("saved-bottle-manual-pickup-policy-table")?.textContent ?? "").toContain("出厂默认"));
    await waitFor(() => expect(screen.queryByTestId("saved-bottle-renewal-policy-table")?.textContent ?? "").toContain("存酒有效期天数（按项目）"));
    expect(screen.getByTestId("saved-bottle-manual-pickup-policy-table").textContent).toContain("2");
    expect(screen.getByTestId("saved-bottle-renewal-policy-table").textContent).toContain("转存顺延天数（按酒吧）");

    fireEvent.change(screen.getByLabelText("消费历史条件项目编号"), { target: { value: "prj_a" } });
    fireEvent.change(screen.getByLabelText("近 1 个月笔数"), { target: { value: "2" } });
    fireEvent.change(screen.getByLabelText("近 3 个月笔数"), { target: { value: "3" } });
    fireEvent.change(screen.getByLabelText("累计笔数"), { target: { value: "5" } });
    fireEvent.change(screen.getByLabelText("笔数下限"), { target: { value: "1" } });
    fireEvent.click(screen.getByTestId("saved-bottle-manual-pickup-policy-save"));
    await waitFor(() => expect(screen.getByTestId("saved-bottle-manual-pickup-policy-error").textContent).toContain("须同时填写三个条件值与上下限"));
    expect(sent).toHaveLength(0);

    fireEvent.change(screen.getByLabelText("笔数上限"), { target: { value: "10" } });
    fireEvent.click(screen.getByTestId("saved-bottle-manual-pickup-policy-save"));
    await waitFor(() => expect(sent).toHaveLength(1));
    expect(sent[0]!.method).toBe("PUT");
    expect(sent[0]!.url).toContain("/api/v1/inventory/saved-bottles/manual-pickup-policy");
    expect(sent[0]!.body).toMatchObject({ project_id: "prj_a", orders_within1m: 2, orders_within3m: 3, orders_total: 5, min_orders: 1, max_orders: 10 });
    expect(sent[0]!.body).toHaveProperty("idempotency_key");

    fireEvent.change(screen.getByLabelText("转存参数"), { target: { value: "validity_days" } });
    fireEvent.change(screen.getByLabelText("参数范围编号"), { target: { value: "prj_a" } });
    fireEvent.change(screen.getByLabelText("参数值"), { target: { value: "45" } });
    fireEvent.change(screen.getByLabelText("参数下限"), { target: { value: "7" } });
    fireEvent.click(screen.getByTestId("saved-bottle-renewal-policy-save"));
    await waitFor(() => expect(screen.getByTestId("saved-bottle-renewal-policy-error").textContent).toContain("须同时填写参数值及上下限"));
    expect(sent).toHaveLength(1);

    fireEvent.change(screen.getByLabelText("参数上限"), { target: { value: "90" } });
    fireEvent.click(screen.getByTestId("saved-bottle-renewal-policy-save"));
    await waitFor(() => expect(sent).toHaveLength(2));
    expect(sent[1]!.url).toContain("/api/v1/inventory/saved-bottles/renewal-policy");
    expect(sent[1]!.body).toMatchObject({ policy_key: "validity_days", scope_id: "project:prj_a", value: 45, min_value: 7, max_value: 90 });
    expect(sent[1]!.body).toHaveProperty("idempotency_key");

    fireEvent.change(screen.getByLabelText("转存参数"), { target: { value: "extension_days" } });
    fireEvent.change(screen.getByLabelText("参数范围编号"), { target: { value: "bar_1" } });
    fireEvent.change(screen.getByLabelText("参数值"), { target: { value: "20" } });
    fireEvent.change(screen.getByLabelText("参数下限"), { target: { value: "7" } });
    fireEvent.change(screen.getByLabelText("参数上限"), { target: { value: "60" } });
    fireEvent.click(screen.getByTestId("saved-bottle-renewal-policy-save"));
    await waitFor(() => expect(sent).toHaveLength(3));
    expect(sent[2]!.body).toMatchObject({ policy_key: "extension_days", scope_id: "bar:bar_1", value: 20, min_value: 7, max_value: 60 });
  });

  it("服务端拒绝（非最高权限）文案上屏", async () => {
    const put = vi.fn().mockRejectedValue(new Error("人工例外取酒消费历史条件的调整须由最高权限本人审批"));
    const api = { ...makeApi(), put };
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("saved-bottle-manual-pickup-policy")).not.toBeNull());
    await waitFor(() => expect(api.get).toHaveBeenCalledWith("/api/v1/inventory/saved-bottles/manual-pickup-policy"));
    fireEvent.change(screen.getByLabelText("消费历史条件项目编号"), { target: { value: "prj_a" } });
    for (const [label, value] of [["近 1 个月笔数", "2"], ["近 3 个月笔数", "3"], ["累计笔数", "5"], ["笔数下限", "1"], ["笔数上限", "10"]] as const) {
      fireEvent.change(screen.getByLabelText(label), { target: { value } });
    }
    fireEvent.click(screen.getByTestId("saved-bottle-manual-pickup-policy-save"));
    await waitFor(() => expect(screen.getByTestId("saved-bottle-manual-pickup-policy-error").textContent).toContain("须由最高权限本人审批"));
  });

  it("两区块按权限显示：只持消费历史条件码只出该区块，只持提醒节点码两区块都不出", async () => {
    const only = (grants: string[]): EffectivePermissionsState => ({ status: "ready", value: { grants, denies: [], wildcard: false } });
    const props = (grants: string[]): AdminPageProps => ({ api: makeApi(), user: { id: "u1", username: "admin", accountType: "platform_admin" }, setActionResult: vi.fn(), setGlobalError: vi.fn(), effectivePermissions: only(grants) });
    const first = render(<NotificationWindowsPage {...props(["bar.saved_bottle.manual_pickup_policy.manage"])} />);
    await waitFor(() => expect(screen.queryByTestId("saved-bottle-manual-pickup-policy")).not.toBeNull());
    expect(screen.queryByTestId("saved-bottle-renewal-policy")).toBeNull();
    first.unmount();

    render(<NotificationWindowsPage {...props(["bar.saved_bottle.reminder_policy.manage"])} />);
    await waitFor(() => expect(screen.queryByTestId("saved-bottle-reminder-policy")).not.toBeNull());
    expect(screen.queryByTestId("saved-bottle-manual-pickup-policy")).toBeNull();
    expect(screen.queryByTestId("saved-bottle-renewal-policy")).toBeNull();
  });
});
