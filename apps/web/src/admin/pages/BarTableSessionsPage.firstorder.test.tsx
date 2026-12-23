// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { BarTableSessionsPage } from "./BarTableSessionsPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 第十八批 EI 段 739-R4：BSM 第 1065 行「有最低消费的台位，所选可计入最低消费的商品金额达到该台位适用的最低消费，才能确认开台并提交首单，
// 未达到的不允许开台或提交首单」。后台请求按真实形状（AdminApi 发蛇形键）核对。

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
const TABLES = [
  { id: "t-min", table_code: "A-01", bar_id: "bar-1", table_type: "card_seat", capacity: 6, min_consumption_cent: 68000, status: "active" },
  { id: "t-free", table_code: "S-01", bar_id: "bar-1", table_type: "loose_table", capacity: 4, min_consumption_cent: 0, status: "active" },
];
const PRODUCTS = [
  { id: "p-wine", bar_id: "bar-1", product_name: "干红", price_cent: 10000, sold_out: false, status: "active", delete_status: "none" },
  { id: "p-out", bar_id: "bar-1", product_name: "售罄啤酒", price_cent: 3800, sold_out: true, status: "active", delete_status: "none" },
  { id: "p-del", bar_id: "bar-1", product_name: "待删果盘", price_cent: 3800, sold_out: false, status: "active", delete_status: "pending" },
  { id: "p-arch", bar_id: "bar-1", product_name: "已存档果盘", price_cent: 3800, sold_out: false, status: "active", delete_status: "none", archived_at: "2026-01-05T00:00:00Z" },
  { id: "p-other", bar_id: "bar-2", product_name: "别店干红", price_cent: 10000, sold_out: false, status: "active", delete_status: "none" },
];
const COMBOS = [
  { id: "c-1", bar_id: "bar-1", combo_name: "畅饮套餐", price_cent: 12800, status: "active", items: [] },
  { id: "c-off", bar_id: "bar-1", combo_name: "停用套餐", price_cent: 12800, status: "inactive", items: [] },
];

function envelope(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }), { status: 200, headers: { "content-type": "application/json" } });
}
function rejected(status: number, code: string, detailCode: string, message: string): Response {
  return new Response(JSON.stringify({ success: false, code, detail_code: detailCode, message }), { status, headers: { "content-type": "application/json" } });
}
function list(items: unknown[]): Response {
  return envelope({ items, page: 1, page_size: 50, total: items.length });
}

function renderPage(options: { open?: () => Response; products?: () => Response } = {}) {
  const gets: string[] = [];
  const posts: { url: string; body: Record<string, unknown> }[] = [];
  const navigateTo = vi.fn();
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if ((init?.method ?? "GET").toUpperCase() === "POST") {
      posts.push({ url, body: JSON.parse(String(init?.body ?? "{}")) as Record<string, unknown> });
      return Promise.resolve(options.open?.() ?? envelope({ id: "session-1", status: "open", first_order_id: "order-1" }));
    }
    gets.push(url);
    if (url.includes("/platform/merchants")) return Promise.resolve(list([{ id: "bar-1", merchant_name: "酒吧甲", merchant_type: "bar" }]));
    if (url.includes("/bar/products")) return Promise.resolve(options.products?.() ?? list(PRODUCTS));
    if (url.includes("/bar/catalog/combos")) return Promise.resolve(list(COMBOS));
    if (url.includes("/bar/tables")) return Promise.resolve(list(TABLES));
    return Promise.resolve(list([]));
  }));
  const props: AdminPageProps = { api: new AdminApi("test-token"), user: { id: "u1", username: "admin", accountType: "platform_admin" }, setActionResult: vi.fn(), setGlobalError: vi.fn(), effectivePermissions: ADMIN_PERMS, navigateTo };
  render(<BarTableSessionsPage {...props} />);
  return { gets, posts, navigateTo };
}

async function pickTable(id: string) {
  await waitFor(() => {
    expect((screen.getByTestId("bar-new-session-bar") as HTMLSelectElement).value).toBe("bar-1");
    expect(screen.queryByTestId("bar-table-qr-t-free")).not.toBeNull();
  }, { timeout: 5000 });
  fireEvent.change(screen.getByTestId("bar-new-session-table"), { target: { value: id } });
}
const summary = () => screen.queryByTestId("bar-first-order-summary")?.textContent ?? "";
const goodsShown = () => screen.queryByTestId("bar-first-order-product-p-wine") !== null;
const submit = () => screen.getByTestId("bar-new-session-submit") as HTMLButtonElement;
const quantity = (testId: string, value: string) => fireEvent.change(screen.getByTestId(testId), { target: { value } });

describe("BarTableSessionsPage 第 739 条开台时选首单", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("有最低消费的台位：没选首单时写明还差多少、开台按钮不可点；只列本酒吧在售的商品与启用中的套餐", async () => {
    const { gets } = renderPage();
    await pickTable("t-min");
    await waitFor(() => expect(summary()).toContain("还差 680.00 元"), { timeout: 3000 });
    expect(submit().disabled).toBe(true);
    await waitFor(() => expect(goodsShown()).toBe(true));
    expect(screen.queryByTestId("bar-first-order-combo-c-1")).not.toBeNull();
    for (const hidden of ["product-p-out", "product-p-del", "product-p-arch", "product-p-other", "combo-c-off"]) expect(screen.queryByTestId(`bar-first-order-${hidden}`)).toBeNull();
    // 平板专用的点单目录商品接口后台账号用不了，后台读 /bar/products 与 /bar/catalog/combos。
    expect(gets.some((url) => url.includes("/api/v1/bar/products"))).toBe(true);
    expect(gets.some((url) => url.includes("/api/v1/bar/catalog/combos?bar_id=bar-1"))).toBe(true);
    expect(gets.some((url) => url.includes("/api/v1/bar/catalog/products"))).toBe(false);
  });

  it("商品加套餐达到最低消费才能开台，一次请求带上首单；成功后可去订单页收款", async () => {
    const { posts, navigateTo } = renderPage();
    await pickTable("t-min");
    await waitFor(() => expect(goodsShown()).toBe(true), { timeout: 3000 });
    quantity("bar-first-order-product-p-wine", "6");
    expect(summary()).toContain("还差 80.00 元");
    expect(submit().disabled).toBe(true);
    quantity("bar-first-order-combo-c-1", "1");
    expect(summary()).toContain("已选 728.00 元");
    expect(summary()).not.toContain("还差");
    expect(submit().disabled).toBe(false);
    fireEvent.click(submit());
    await waitFor(() => expect(posts).toHaveLength(1), { timeout: 5000 });
    expect(posts[0]!.url).toContain("/api/v1/bar/table-sessions");
    expect(posts[0]!.body.table_id).toBe("t-min");
    expect(posts[0]!.body.items).toEqual([{ product_id: "p-wine", quantity: 6 }, { combo_id: "c-1", quantity: 1 }]);
    await waitFor(() => expect(screen.queryByTestId("bar-first-order-done")?.textContent ?? "").toContain("已开台并提交首单"));
    // 规矩 40：不把订单原始编号写给人看
    expect(screen.getByTestId("bar-first-order-done").textContent).not.toContain("order-1");
    fireEvent.click(screen.getByText("去订单页收款"));
    expect(navigateTo).toHaveBeenCalledWith("ADM-BAR-002", "order-1");
  });

  it("换台位后首单重新选，不把上一张台选的带过去", async () => {
    renderPage();
    await pickTable("t-min");
    await waitFor(() => expect(goodsShown()).toBe(true), { timeout: 3000 });
    quantity("bar-first-order-product-p-wine", "7");
    expect(submit().disabled).toBe(false);
    fireEvent.change(screen.getByTestId("bar-new-session-table"), { target: { value: "t-free" } });
    fireEvent.change(screen.getByTestId("bar-new-session-table"), { target: { value: "t-min" } });
    await waitFor(() => expect(summary()).toContain("还差 680.00 元"));
    expect(submit().disabled).toBe(true);
  });

  it("没有最低消费的台位：不选首单也能开台，请求不带 items", async () => {
    const { posts } = renderPage();
    await pickTable("t-free");
    await waitFor(() => expect(goodsShown()).toBe(true), { timeout: 3000 });
    expect(summary()).not.toContain("还差");
    expect(submit().disabled).toBe(false);
    fireEvent.click(submit());
    await waitFor(() => expect(posts).toHaveLength(1), { timeout: 5000 });
    expect("items" in posts[0]!.body).toBe(false);
  });

  it("后端按最低消费拒绝时如实显示原因，不当成已开台", async () => {
    const { posts } = renderPage({ open: () => rejected(409, "CONFLICT", "BAR_MIN_CONSUMPTION_NOT_MET", "所选商品未达到该台位最低消费，不能开台或提交首单") });
    await pickTable("t-min");
    await waitFor(() => expect(goodsShown()).toBe(true), { timeout: 3000 });
    quantity("bar-first-order-product-p-wine", "7");
    fireEvent.click(submit());
    await waitFor(() => expect(posts).toHaveLength(1), { timeout: 5000 });
    await waitFor(() => expect(screen.queryByTestId("bar-create-error")?.textContent ?? "").toContain("所选商品未达到该台位最低消费"));
    expect(screen.queryByTestId("bar-first-order-done")).toBeNull();
    expect((screen.getByTestId("bar-first-order-product-p-wine") as HTMLInputElement).value).toBe("7");
  });

  it("账号看不了酒吧商品：写明不能选首单，低消 0 的台位仍能开台", async () => {
    renderPage({ products: () => rejected(403, "FORBIDDEN", "PERMISSION_DENIED", "无权限") });
    await pickTable("t-free");
    await waitFor(() => expect(screen.queryByTestId("bar-first-order-notice")?.textContent ?? "").toContain("没有查看酒吧商品的权限，不能选首单"), { timeout: 3000 });
    expect(submit().disabled).toBe(false);
  });
});
