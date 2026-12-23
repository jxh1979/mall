// 文件版本：V0.02
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { AdminApi } from "../client/adminClient";
import { BarTableSessionsPage } from "./BarTableSessionsPage";

// 第 1058 条 1058-R4（BSM「上线前必须指定的工作」：「订台定金规则」；BSM:1063「客人自助订台必须支付定金」「定金按固定额或按低消比例计」）。
const RULES = [
  { id: "r-2", bar_id: "bar-1", scope_type: "table_type", scope_id: "vip", mode: "min_consumption_ratio", fixed_amount_cent: null, ratio_bps: 3000, cancel_free_before_minutes: 0, enabled: true, min_deposit_value: 1000, max_deposit_value: 5000, min_cancel_free_minutes: null, max_cancel_free_minutes: null },
  { id: "r-1", bar_id: "bar-1", scope_type: "bar", scope_id: "bar-1", mode: "fixed", fixed_amount_cent: 20000, ratio_bps: null, cancel_free_before_minutes: 120, enabled: true, min_deposit_value: 10000, max_deposit_value: 50000, min_cancel_free_minutes: 30, max_cancel_free_minutes: 240 },
];

const setGlobalError = vi.fn();

function renderPage(grants: string[] | null, fails = 0) {
  const posts: { url: string; body: Record<string, unknown> }[] = [];
  const reply = (items: unknown) => Promise.resolve(new Response(JSON.stringify({ success: true, code: "OK", message: "success", data: items }), { status: 200, headers: { "content-type": "application/json" } }));
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if (init?.method === "POST") {
      posts.push({ url, body: JSON.parse(String(init.body)) as Record<string, unknown> });
      return reply({ id: "r-3" });
    }
    if (url.includes("/bar/deposit-rules") && fails-- > 0) {
      return Promise.resolve(new Response(JSON.stringify({ success: false, code: "CONFLICT", message: "服务器忙" }), { status: 409, headers: { "content-type": "application/json" } }));
    }
    const items = url.includes("/platform/merchants") ? [{ id: "bar-1", merchant_name: "酒吧甲", merchant_type: "bar" }]
      : url.includes("/bar/deposit-rules?bar_id=bar-1") ? RULES : [];
    return reply({ items, page: 1, page_size: 50, total: items.length });
  }));
  render(<BarTableSessionsPage api={new AdminApi()} user={{ id: "u1", username: "店长", accountType: "platform_admin" }} setActionResult={vi.fn()} setGlobalError={setGlobalError}
    effectivePermissions={{ status: "ready", value: { grants: grants ?? [], denies: [], wildcard: grants === null } }} />);
  return posts;
}

async function pickBar() {
  await waitFor(() => expect(screen.queryByTestId("bar-deposit-rules-bar")?.textContent ?? "").toContain("酒吧甲"));
  fireEvent.change(screen.getByTestId("bar-deposit-rules-bar"), { target: { value: "bar-1" } });
  await waitFor(() => expect(screen.getByTestId("bar-deposit-rule-r-1")).toBeInTheDocument());
}

const fill = (field: string, value: string) => fireEvent.change(screen.getByTestId(`bar-deposit-rule-${field}`), { target: { value } });

describe("BarTableSessionsPage 定金规则", () => {
  afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); });

  it("选酒吧列现行规则；填齐后按契约提交，金额换成分", async () => {
    const posts = renderPage(null);
    await pickBar();
    expect(screen.getByTestId("bar-deposit-rule-r-1").textContent).toContain("全店固定 200 元");
    expect(screen.getByTestId("bar-deposit-rule-r-1").textContent).toContain("120 分钟");
    expect(screen.getByTestId("bar-deposit-rule-r-2").textContent).toContain("包厢最低消费的 30%");
    fireEvent.click(screen.getByTestId("bar-deposit-rule-new"));
    fireEvent.change(screen.getByTestId("bar-deposit-rule-amount"), { target: { value: "0" } });
    fireEvent.click(screen.getByTestId("bar-deposit-rule-submit"));
    expect(screen.getByTestId("bar-deposit-rule-form-error").textContent).toContain("大于 0");
    fireEvent.change(screen.getByTestId("bar-deposit-rule-amount"), { target: { value: "288.5" } });
    fireEvent.click(screen.getByTestId("bar-deposit-rule-submit"));
    expect(screen.getByTestId("bar-deposit-rule-form-error").textContent).toContain("上限");
    fill("min", "100");
    fill("max", "500");
    fireEvent.click(screen.getByTestId("bar-deposit-rule-submit"));
    expect(screen.getByTestId("bar-deposit-rule-form-error").textContent).toContain("免费取消");
    expect(posts).toHaveLength(0);
    fill("minutes", "60");
    fill("minutes-min", "30");
    fill("minutes-max", "240");
    fireEvent.click(screen.getByTestId("bar-deposit-rule-submit"));
    await waitFor(() => expect(posts).toHaveLength(1));
    expect(posts[0]!.url).toContain("/api/v1/bar/deposit-rules");
    expect(posts[0]!.body).toMatchObject({ bar_id: "bar-1", scope_type: "bar", scope_id: "bar-1", mode: "fixed", fixed_amount_cent: 28850, cancel_free_before_minutes: 60 });
  });

  // 第 1091 条 1091-R10（BSM:1063「须同时配置上下限」；规矩 112）。
  it("定金和免费取消时限的上下限缺一个、颠倒或越界都不能提交；填齐后按分和分钟提交，列表显示上下限", async () => {
    const posts = renderPage(null);
    await pickBar();
    expect(screen.getByTestId("bar-deposit-rule-r-1").textContent).toContain("上下限 100～500 元");
    expect(screen.getByTestId("bar-deposit-rule-r-1").textContent).toContain("上下限 30～240 分钟");
    expect(screen.getByTestId("bar-deposit-rule-r-2").textContent).toContain("上下限 10%～50%");
    fireEvent.click(screen.getByTestId("bar-deposit-rule-new"));
    const good = { amount: "200", min: "100", max: "500", minutes: "60", "minutes-min": "30", "minutes-max": "240" };
    for (const [field, value] of Object.entries(good)) fill(field, value);
    for (const [field, value] of [["min", ""], ["max", ""], ["min", "201"], ["max", "199"], ["minutes", ""], ["minutes-min", ""], ["minutes-max", ""], ["minutes-min", "61"], ["minutes-max", "59"], ["minutes-max", "61.5"]] as const) {
      fill(field, value);
      fireEvent.click(screen.getByTestId("bar-deposit-rule-submit"));
      expect(screen.getByTestId("bar-deposit-rule-form-error").textContent, `${field}=${value}`).toContain("上限");
      fill(field, good[field]);
    }
    expect(posts).toHaveLength(0);
    fireEvent.click(screen.getByTestId("bar-deposit-rule-submit"));
    await waitFor(() => expect(posts).toHaveLength(1));
    expect(posts[0]!.body).toMatchObject({ fixed_amount_cent: 20000, min_deposit_value: 10000, max_deposit_value: 50000,
      cancel_free_before_minutes: 60, min_cancel_free_minutes: 30, max_cancel_free_minutes: 240 });
  });

  it("按台型设比例：比例换成基点；停用按 0 元登记，免费取消时限照旧", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const posts = renderPage(null);
    await pickBar();
    fireEvent.click(screen.getByTestId("bar-deposit-rule-new"));
    fireEvent.change(screen.getByTestId("bar-deposit-rule-scope"), { target: { value: "card_seat" } });
    fireEvent.change(screen.getByTestId("bar-deposit-rule-mode"), { target: { value: "min_consumption_ratio" } });
    fireEvent.change(screen.getByTestId("bar-deposit-rule-amount"), { target: { value: "25" } });
    fill("min", "10");
    fill("max", "50.5");
    // 免费取消时限只看全店规则，按台型设时不填。
    expect(screen.queryByTestId("bar-deposit-rule-minutes")).toBeNull();
    fireEvent.click(screen.getByTestId("bar-deposit-rule-submit"));
    await waitFor(() => expect(posts).toHaveLength(1));
    expect(posts[0]!.body).toMatchObject({ scope_type: "table_type", scope_id: "card_seat", mode: "min_consumption_ratio", ratio_bps: 2500, min_deposit_value: 1000, max_deposit_value: 5050 });
    expect(posts[0]!.body).not.toHaveProperty("cancel_free_before_minutes");

    await waitFor(() => expect(screen.getByTestId("bar-deposit-rule-stop-r-1")).toBeEnabled());
    fireEvent.click(screen.getByTestId("bar-deposit-rule-stop-r-1"));
    await waitFor(() => expect(posts).toHaveLength(2));
    expect(posts[1]!.body).toMatchObject({ bar_id: "bar-1", scope_type: "bar", scope_id: "bar-1", mode: "fixed", fixed_amount_cent: 0, cancel_free_before_minutes: 120, min_cancel_free_minutes: 30, max_cancel_free_minutes: 240 });
    expect(posts[1]!.body).not.toHaveProperty("min_deposit_value");
  });

  it("规则没读到时报错，重试成功后页面顶部的报错随之清掉", async () => {
    renderPage(null, 1);
    await waitFor(() => expect(screen.queryByTestId("bar-deposit-rules-bar")?.textContent ?? "").toContain("酒吧甲"));
    fireEvent.change(screen.getByTestId("bar-deposit-rules-bar"), { target: { value: "bar-1" } });
    await waitFor(() => expect(setGlobalError).toHaveBeenLastCalledWith(expect.stringContaining("服务器忙")));
    fireEvent.click(within(screen.getByTestId("bar-deposit-rules")).getByTestId("admin-retry"));
    await waitFor(() => expect(screen.getByTestId("bar-deposit-rule-r-1")).toBeInTheDocument());
    expect(setGlobalError).toHaveBeenLastCalledWith(null);
  });

  it("没有 bar.deposit_rule.manage 的看得到现行规则，没有新增和停用按钮", async () => {
    renderPage(["bar.reservation.view"]);
    await pickBar();
    expect(screen.queryByTestId("bar-deposit-rule-new")).toBeNull();
    expect(screen.queryByTestId("bar-deposit-rule-stop-r-1")).toBeNull();
  });
});
