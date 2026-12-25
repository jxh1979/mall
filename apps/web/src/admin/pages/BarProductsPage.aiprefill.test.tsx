// 文件版本：V0.02
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { BarProductsPage } from "./BarProductsPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 第 888 条 888-R6（BSM:1634「由人工逐条确认或修改，全部确认后才能提交」；第 888 条③「从菜单文字填好名称、分类、规格，对客售价仍由商户自己填」）：商品管理页的 AI 预填。
// 经真实客户端，只桩网络层，假应答按后端蛇形键。
type Json = Record<string, unknown>;
const TYPES = [{ value: "spirit", label: "烈酒" }, { value: "soft_drink", label: "软饮" }];
const MENUS = [{ value: "cat-1", label: "威士忌" }];
const CATALOG = [{ value: "sku-1", label: "某某威士忌" }];
const STOCK = [{ value: "item-1|counter-1", label: "某某威士忌，库位 一号吧台" }];
const OPTIONS: Record<string, { value: string; label: string }[]> = { category: TYPES, category_id: MENUS, catalog_item_code: CATALOG, stock: STOCK };
function productRow(key: string, title: string, given: Json, reason = "菜单上写着"): Json {
  const field = (name: string, label: string, type: string, required = false) =>
    ({ key: name, label, type, required, read_only: false, current: null, suggested: given[name] ?? null, value: given[name] ?? null });
  return {
    row_key: key, object_id: null, title, reason, suggest_status: Object.keys(given).length ? "suggested" : "none", notice: null, decision: null, confirmed_at: null,
    revision: 0, unchanged: false, result_id: null, optional: false,
    fields: [field("product_name", "名称", "text", true), field("category", "粗类别", "choice", true), field("category_id", "菜单分类", "choice"),
      field("standard_pour_volume", "每杯出酒量（毫升）", "number"), field("price_cent", "对客售价", "amount", true),
      field("catalog_item_code", "内部结算价条目", "choice"), field("stock", "扣哪个库存", "choice")],
  };
}
const ROWS = () => [
  productRow("1", "某某威士忌 单杯 45 毫升 58 元", { product_name: "某某威士忌", category: TYPES[0], category_id: MENUS[0], standard_pour_volume: 45, catalog_item_code: CATALOG[0], stock: STOCK[0] }),
  productRow("2", "【软饮】", {}, "像是标题，请点不要这条"),
  productRow("3", "可乐", { product_name: "可乐", category: TYPES[1] }),
];

const reply = (status: number, body: Json) => new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });
const ok = (data: unknown) => reply(200, { success: true, code: "OK", data });

/** 建批得 rows；refuse 里的商品名第一次保存被原接口拒绝。 */
function fakeServer(rows: Json[] = ROWS(), refuse: string[] = []) {
  const calls: { method: string; path: string; body: Json }[] = [];
  const batch = { id: "b1", scene: "bar_product", status: "reviewing", owner_name: "张三", model: "本机模型", pending_count: 0, missing_count: 0, input: null, rows,
    options: Object.entries(OPTIONS).map(([key, choices]) => ({ field_key: key, choices })), created_at: "2026-12-24T00:00:00Z" };
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input);
    const method = init?.method ?? "GET";
    const body = init?.body ? JSON.parse(String(init.body)) as Json : {};
    calls.push({ method, path, body });
    if (path.includes("/ai-prefill/batches/current")) return ok({ ai_enabled: true, can_start: true, cannot_start_reason: null, batch: null });
    const own = /\/ai-prefill\/batches\/b1\/(?:rows\/)?(\w+)$/.exec(path)?.[1];
    if (own && method === "PUT") {
      const one = rows.find((row) => row.row_key === own)!;
      for (const field of one.fields as Json[]) {
        const given = (body.values as Json | undefined)?.[String(field.key)];
        if (given !== undefined) field.value = OPTIONS[String(field.key)]?.find((choice) => choice.value === given) ?? given;
      }
      return ok(Object.assign(one, { decision: body.decision, revision: Number(one.revision) + 1 }));
    }
    if (own === "submit") batch.status = "submitting";
    if (own === "submitted") {
      Object.assign(rows.find((row) => row.row_key === (body.row_keys as string[])[0])!, { result_id: body.result_id });
      if (rows.every((row) => row.decision === "skip" || row.result_id)) batch.status = "done";
    }
    if (path.includes("/ai-prefill/batches")) return ok(batch);
    if (method === "POST" && path.endsWith("/bar/products")) {
      const at = refuse.indexOf(String(body.product_name));
      if (at < 0) return ok({ id: `prod-${String(body.product_name)}` });
      refuse.splice(at, 1);
      return reply(400, { success: false, code: "VALIDATION_ERROR", detail_code: "VALIDATION_FAILED", message: "按杯扣库存的商品，所挂库存商品规格须登记规格容量（毫升）" });
    }
    if (path.includes("/platform/merchants")) return ok({ items: [{ id: "bar-main", merchant_name: "主酒吧", merchant_type: "bar" }] });
    return ok({ items: [] });
  }));
  return { calls, sent: (method: string, tail: string) => calls.filter((call) => call.method === method && call.path.endsWith(tail)).map((call) => call.body) };
}

const ALL: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
const ADMIN = { id: "u1", username: "admin", accountType: "platform_admin" };
function mount(user: AdminPageProps["user"] = ADMIN) {
  return render(<BarProductsPage api={new AdminApi("test-token")} user={user} setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ALL} />);
}
const opener = () => screen.queryByTestId("ai-prefill-open") as HTMLButtonElement | null;
const line = (key: string) => within(screen.getByTestId(`ai-prefill-row-${key}`));
const press = (key: string, name: RegExp) => fireEvent.click(line(key).getByRole("button", { name }));

/** 选酒吧、粘贴、建批，到复核表。 */
async function begin() {
  await waitFor(() => expect(screen.queryByTestId("bar-product-prefill-bar")?.querySelectorAll("option").length ?? 0).toBeGreaterThan(1));
  expect(opener()!.title).toBe("请先选酒吧");
  fireEvent.change(screen.getByTestId("bar-product-prefill-bar"), { target: { value: "bar-main" } });
  await waitFor(() => expect(opener()!.disabled).toBe(false));
  fireEvent.click(opener()!);
  await waitFor(() => expect(screen.queryByTestId("ai-prefill-panel")?.textContent).toContain("一行一个商品，请从电子菜单或货品清单复制文字；系统不识别图片"));
  fireEvent.change(screen.getByLabelText("菜单或货品清单文字"), { target: { value: "某某威士忌 单杯 45 毫升 58 元\n【软饮】\n可乐" } });
  fireEvent.click(screen.getByRole("button", { name: "开始取建议" }));
  await waitFor(() => expect(screen.queryByTestId("ai-prefill-row-1")).not.toBeNull());
}
async function accept(key: string, price: string) {
  fireEvent.change(line(key).getByLabelText(/ 对客售价$/), { target: { value: price } });
  press(key, /^确认：/);
  await waitFor(() => expect(line(key).queryByRole("button", { name: /^改回未确认/ })).not.toBeNull());
}
const submit = () => fireEvent.click(screen.getByTestId("ai-prefill-submit"));
const progress = () => screen.queryByTestId("ai-prefill-progress")?.textContent;

afterEach(() => vi.unstubAllGlobals());

describe("商品管理页 AI 预填（888-R6）", () => {
  it("粘贴菜单建批；售价没有建议、不填不能确认；确认完逐条发原接口，扣库存拆成三个字段，不要的不发", async () => {
    const server = fakeServer();
    mount();
    await begin();
    expect(server.sent("POST", "/ai-prefill/batches")).toMatchObject([{ scene: "bar_product", target: "bar:bar-main", input: { text: "某某威士忌 单杯 45 毫升 58 元\n【软饮】\n可乐" } }]);
    const suggested = screen.getByTestId("ai-prefill-row-1").querySelector('[data-label="建议值"]')!.textContent;
    expect(suggested).toContain("扣哪个库存：某某威士忌，库位 一号吧台");
    expect(suggested).not.toContain("对客售价");
    press("1", /^确认：/);
    await waitFor(() => expect(line("1").queryByRole("alert")?.textContent).toBe("请填对客售价"));
    expect(server.calls.some((call) => call.method === "PUT")).toBe(false);

    await accept("1", "58");
    press("2", /^不要这条/);
    await waitFor(() => expect(line("2").queryByRole("button", { name: /^改回未确认/ })).not.toBeNull());
    await accept("3", "10");
    expect(server.sent("POST", "/bar/products")).toHaveLength(0);
    submit();
    await waitFor(() => expect(progress()).toBe("这批 3 条都处理完了"));
    expect(server.sent("POST", "/bar/products")).toEqual([
      { idempotency_key: "b1-1-1", bar_id: "bar-main", product_name: "某某威士忌", category: "spirit", category_id: "cat-1", price_cent: 5800, status: "active", catalog_item_code: "sku-1",
        stock_deduction_required: true, inventory_item_id: "item-1", stock_location_id: "counter-1", standard_pour_volume: 45 },
      { idempotency_key: "b1-3-1", bar_id: "bar-main", product_name: "可乐", category: "soft_drink", category_id: null, price_cent: 1000, status: "active", catalog_item_code: null,
        stock_deduction_required: false, inventory_item_id: null, stock_location_id: null, standard_pour_volume: null },
    ]);
    expect(server.sent("POST", "/submitted")).toMatchObject([{ row_keys: ["1"], result_id: "prod-某某威士忌" }, { row_keys: ["3"], result_id: "prod-可乐" }]);
    await waitFor(() => expect(server.calls.filter((call) => call.path.includes("/bar/products?"))).toHaveLength(2));
  });

  it("一条没建成：别的照建，原因写在那一条上，改好只重交它", async () => {
    const server = fakeServer([ROWS()[0]!, ROWS()[2]!], ["某某威士忌"]);
    mount();
    await begin();
    await accept("1", "58");
    await accept("3", "10");
    submit();
    await waitFor(() => expect(line("1").queryByRole("alert")?.textContent).toBe("按杯扣库存的商品，所挂库存商品规格须登记规格容量（毫升）"));
    await waitFor(() => expect(line("3").queryByText("已提交")).not.toBeNull());
    press("1", /^改回未确认/);
    await waitFor(() => expect(line("1").queryByLabelText(/ 每杯出酒量（毫升）$/)).not.toBeNull());
    fireEvent.change(line("1").getByLabelText(/ 每杯出酒量（毫升）$/), { target: { value: "" } });
    await accept("1", "58");
    submit();
    await waitFor(() => expect(progress()).toBe("这批 2 条都处理完了"));
    const sent = server.sent("POST", "/bar/products");
    expect(sent.map((body) => body.product_name)).toEqual(["某某威士忌", "可乐", "某某威士忌"]);
    expect(sent[2]).toMatchObject({ standard_pour_volume: null, stock_deduction_required: true });
    expect(sent[2]!.idempotency_key).not.toBe(sent[0]!.idempotency_key);
  });

  it("最高权限也不挂商户：先选酒吧，再预填（规矩 3）", async () => {
    fakeServer();
    mount({ id: "usr_master_authority", username: "master-authority", accountType: "master_authority" });
    await waitFor(() => expect(screen.queryByTestId("bar-product-prefill-bar")?.querySelectorAll("option").length ?? 0).toBeGreaterThan(1));
    fireEvent.change(screen.getByTestId("bar-product-prefill-bar"), { target: { value: "bar-main" } });
    await waitFor(() => expect(opener()?.disabled).toBe(false));
  });

  it("商户账号直接是本店；不挂商户的员工变灰写原因，也不去读酒吧清单", async () => {
    const server = fakeServer();
    const { unmount } = mount({ id: "u2", username: "bar-staff", accountType: "staff", merchantId: "bar-main" });
    await waitFor(() => expect(opener()?.disabled).toBe(false));
    expect(server.calls.some((call) => call.path.endsWith("/ai-prefill/batches/current?scene=bar_product&target=bar%3Abar-main"))).toBe(true);
    unmount();
    mount({ id: "u3", username: "staff", accountType: "staff" });
    await waitFor(() => expect(opener()?.title).toBe("暂只能由商户账号办理"));
    expect(opener()!.disabled).toBe(true);
    expect(server.calls.some((call) => call.path.includes("/platform/merchants"))).toBe(false);
  });
});
