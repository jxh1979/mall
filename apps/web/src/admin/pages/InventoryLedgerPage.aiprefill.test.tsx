// 文件版本：V0.02
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { InventoryLedgerPage } from "./InventoryLedgerPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 第 888 条 888-R6（BSM:1634「由人工逐条确认或修改，全部确认后才能提交」；第 888 条③「从菜单文字填好名称、分类、规格」）：库存台账页新建物料的 AI 预填。
// 经真实客户端，只桩网络层，假应答按后端蛇形键。
type Json = Record<string, unknown>;
const KINDS = ["酒类", "消耗品", "礼品", "其他物料"].map((name) => ({ value: name, label: name }));
function itemRow(key: string, title: string, given: Json): Json {
  const field = (name: string, label: string, type: string, required = false) =>
    ({ key: name, label, type, required, read_only: false, current: null, suggested: given[name] ?? null, value: given[name] ?? null });
  return {
    row_key: key, object_id: null, title, reason: "清单上写着", suggest_status: "suggested", notice: null, decision: null, confirmed_at: null, revision: 0,
    unchanged: false, result_id: null, optional: false,
    fields: [field("item_name", "名称", "text", true), field("category", "大类", "choice", true), field("unit", "单位", "text", true),
      field("spec_volume_ml", "规格容量（毫升）", "number"), field("min_quantity", "安全库存", "number")],
  };
}

const reply = (status: number, body: Json) => new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });
const ok = (data: unknown) => reply(200, { success: true, code: "OK", data });

/** 三行货品；「纸巾」第一次保存被原接口拒绝。 */
function fakeServer() {
  const calls: { method: string; path: string; body: Json }[] = [];
  let refused = false;
  const rows = [itemRow("1", "某某威士忌 700 毫升瓶装", { item_name: "某某威士忌 700 毫升瓶装", category: KINDS[0], unit: "瓶", spec_volume_ml: 700 }),
    itemRow("2", "纸巾", { item_name: "纸巾", category: KINDS[1], unit: "包" }), itemRow("3", "赠品杯", { item_name: "赠品杯", category: KINDS[2], unit: "个" })];
  const batch = { id: "b1", scene: "stock_item", status: "reviewing", owner_name: "张三", model: "本机模型", pending_count: 0, missing_count: 0, input: null, rows,
    options: [{ field_key: "category", choices: KINDS }], created_at: "2026-12-24T00:00:00Z" };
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
        if (given !== undefined) field.value = field.key === "category" ? KINDS.find((kind) => kind.value === given) : given;
      }
      return ok(Object.assign(one, { decision: body.decision, revision: Number(one.revision) + 1 }));
    }
    if (own === "submit") batch.status = "submitting";
    if (own === "submitted") {
      Object.assign(rows.find((row) => row.row_key === (body.row_keys as string[])[0])!, { result_id: body.result_id });
      if (rows.every((row) => row.decision === "skip" || row.result_id)) batch.status = "done";
    }
    if (path.includes("/ai-prefill/batches")) return ok(batch);
    if (method === "POST" && path.endsWith("/inventory/items")) {
      if (body.item_name !== "纸巾" || refused) return ok({ id: `inv-${String(body.item_name)}` });
      refused = true;
      return reply(400, { success: false, code: "VALIDATION_ERROR", detail_code: "VALIDATION_FAILED", message: "单位写得不对" });
    }
    return ok({ items: [] });
  }));
  return { calls, sent: (tail: string) => calls.filter((call) => call.method === "POST" && call.path.endsWith(tail)).map((call) => call.body) };
}

const ALL: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
function mount(user: AdminPageProps["user"]) {
  render(<InventoryLedgerPage api={new AdminApi("test-token")} user={user} setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ALL} />);
}
const opener = () => screen.queryByTestId("ai-prefill-open") as HTMLButtonElement | null;
const line = (key: string) => within(screen.getByTestId(`ai-prefill-row-${key}`));
async function decide(key: string, name: RegExp) {
  fireEvent.click(line(key).getByRole("button", { name }));
  await waitFor(() => expect(line(key).queryByRole("button", { name: /^改回未确认/ })).not.toBeNull());
}

afterEach(() => vi.unstubAllGlobals());

describe("库存台账页 AI 预填（888-R6）", () => {
  it("平台管理员可用：逐条确认后逐条发原接口；一条没建成的留在那一条上，列表重读后还看得到，单独重交", async () => {
    const server = fakeServer();
    mount({ id: "u1", username: "admin", accountType: "platform_admin" });
    await waitFor(() => expect(opener()?.disabled).toBe(false));
    fireEvent.click(opener()!);
    await waitFor(() => expect(screen.queryByTestId("ai-prefill-panel")?.textContent).toContain("一行一个商品，请从电子菜单或货品清单复制文字；系统不识别图片"));
    fireEvent.change(screen.getByLabelText("菜单或货品清单文字"), { target: { value: "某某威士忌 700 毫升瓶装\n纸巾\n赠品杯" } });
    fireEvent.click(screen.getByRole("button", { name: "开始取建议" }));
    await waitFor(() => expect(screen.queryByTestId("ai-prefill-row-1")).not.toBeNull());
    expect(server.sent("/ai-prefill/batches")).toMatchObject([{ scene: "stock_item", target: "new", input: { text: "某某威士忌 700 毫升瓶装\n纸巾\n赠品杯" } }]);
    fireEvent.change(line("1").getByLabelText(/ 安全库存$/), { target: { value: "6" } });
    await decide("1", /^确认：/);
    await decide("2", /^确认：/);
    await decide("3", /^不要这条/);
    fireEvent.click(screen.getByTestId("ai-prefill-submit"));
    // 提交完页面会重读台账，复核区不能跟着收起。
    await waitFor(() => expect(server.calls.filter((call) => call.method === "GET" && call.path.endsWith("/inventory/items"))).toHaveLength(2));
    await waitFor(() => expect(screen.queryByTestId("inventory-ledger-items-table") ?? screen.queryAllByTestId("admin-empty")[0]).toBeTruthy());
    expect(line("2").getByRole("alert").textContent).toBe("单位写得不对");
    expect(screen.getByTestId("ai-prefill-error").textContent).toContain("有 1 条没提交成功");
    fireEvent.click(screen.getByTestId("ai-prefill-submit"));
    await waitFor(() => expect(screen.queryByTestId("ai-prefill-progress")?.textContent).toBe("这批 3 条都处理完了"));
    const tissue = { idempotency_key: "b1-2-1", item_name: "纸巾", category: "消耗品", unit: "包", min_quantity: null, spec_volume_ml: null };
    expect(server.sent("/inventory/items")).toEqual([
      { idempotency_key: "b1-1-1", item_name: "某某威士忌 700 毫升瓶装", category: "酒类", unit: "瓶", min_quantity: 6, spec_volume_ml: 700 }, tissue, tissue,
    ]);
  });

  it("不挂商户的员工可用；外部人员账号变灰，写和新建按钮同一句原因", async () => {
    const server = fakeServer();
    mount({ id: "u3", username: "staff", accountType: "staff" });
    await waitFor(() => expect(opener()?.disabled).toBe(false));
    cleanup();
    server.calls.length = 0;
    mount({ id: "u4", username: "外审", accountType: "outsourced_vendor" });
    await waitFor(() => expect(opener()?.title).toBe("外部人员账号只能查看"));
    expect(opener()!.disabled).toBe(true);
    await waitFor(() => expect(screen.queryByTestId("inventory-item-create-open")?.title).toBe("外部人员账号只能查看"));
    expect(server.calls.some((call) => call.path.includes("/ai-prefill/"))).toBe(false);
  });
});
