// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { AdminApi } from "../client/adminClient";
import { InventoryLedgerPage } from "./InventoryLedgerPage";
import { formatActionResult } from "../components/ActionResultView";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState } from "../types";

// 单页表单弹窗：登记库存移动收起为入口按钮 → 一屏表单（位置/数量/追踪）→ 提交。
const ITEMS = [{ id: "i-1", itemCode: "SKU-1", itemName: "威士忌", category: "spirits", unit: "瓶", status: "active" }];

function makeApi(post = vi.fn().mockResolvedValue({})): AdminApiClient {
  return {
    get: vi.fn().mockImplementation((path: string) => {
      if (path.includes("/inventory/items")) return Promise.resolve(ITEMS);
      if (path.includes("/inventory/stock-balances")) return Promise.resolve([{ id: "sb-1", itemId: "i-1", locationId: "bar-main", quantity: 5, availableQuantity: 5 }]);
      return Promise.resolve([]);
    }),
    getPaged: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 10 }),
    post,
    put: vi.fn().mockResolvedValue({}),
    patch: vi.fn().mockResolvedValue({}),
    delete: vi.fn().mockResolvedValue({}),
  };
}

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

function renderPage(api: AdminApiClient) {
  const setActionResult = vi.fn();
  const props: AdminPageProps = {
    api,
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult,
    setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS,
  };
  render(<InventoryLedgerPage {...props} />);
  return setActionResult;
}

describe("InventoryLedgerPage 单页表单登记库存移动", () => {
  afterEach(() => {
    vi.restoreAllMocks();
    window.history.replaceState({}, "", "/admin/inventory/ledger");
  });

  it("默认只留入口按钮，不展示弹窗", async () => {
    renderPage(makeApi());
    await waitFor(() => expect(screen.getByTestId("inventory-movement-open")).toBeTruthy());
    expect(screen.queryByTestId("inventory-movement-guided")).toBeNull();
  });

  it("入口→一屏填→提交：POST /stock-movements 带选中物料，成功后关弹窗", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(post));
    await waitFor(() => expect((screen.getByTestId("inventory-movement-open") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("inventory-movement-open"));

    await waitFor(() => expect(screen.getByTestId("inventory-movement-quantity")).toBeTruthy());
    // 第十八批 AP 段第 229 条 229-R9、229-R5（PGM:966「……酒水和可追责物品从库房到客人的全过程必须可追溯。」）：
    // 出库位置、入库位置、追踪码、备注不预填；只填出库位置与数量时不发空的入库位置、追踪码、备注，也不带写死附件。
    for (const id of ["inventory-movement-from", "inventory-movement-to", "inventory-movement-trace", "inventory-movement-note"]) {
      expect((screen.getByTestId(id) as HTMLInputElement).value).toBe("");
    }
    fireEvent.change(screen.getByTestId("inventory-movement-from"), { target: { value: "bar-main" } });
    fireEvent.change(screen.getByTestId("inventory-movement-quantity"), { target: { value: "2" } });
    fireEvent.click(screen.getByTestId("inventory-movement-submit"));

    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    const call = post.mock.calls[0]!;
    expect(String(call[0])).toBe("/api/v1/inventory/stock-movements");
    expect(call[1]).toEqual(expect.objectContaining({
      items: [expect.objectContaining({ item_id: "i-1", quantity: 2 })],
    }));
    expect(call[1]).toMatchObject({ from_location_id: "bar-main" });
    for (const key of ["to_location_id", "trace_code", "operator_note", "evidence_attachment_ids"]) expect(call[1]).not.toHaveProperty(key);
    await waitFor(() => expect(screen.queryByTestId("inventory-movement-guided")).toBeNull());
  });

  it.each([["出库", ""], ["调拨", "bar-back"]])("%s 结果未明时沿用请求编号，成功后同量再登记换号", async (_, to) => {
    const keys: string[] = [];
    vi.spyOn(globalThis, "fetch").mockImplementation(async (_, init) => {
      keys.push(JSON.parse(String(init?.body)).idempotency_key);
      if (keys.length === 1) throw new Error("未收到登记结果");
      return new Response(JSON.stringify({ code: "OK", data: { id: "movement" } }));
    });
    const client = new AdminApi("test-token");
    renderPage({ ...makeApi(), post: client.post.bind(client) });
    const open = async () => {
      await waitFor(() => expect((screen.getByTestId("inventory-movement-open") as HTMLButtonElement).disabled).toBe(false));
      fireEvent.click(screen.getByTestId("inventory-movement-open"));
      await waitFor(() => expect(screen.queryByTestId("inventory-movement-from")).not.toBeNull());
      fireEvent.change(screen.getByTestId("inventory-movement-from"), { target: { value: "bar-main" } });
      if (to) fireEvent.change(screen.getByTestId("inventory-movement-to"), { target: { value: to } });
    };
    await open();
    fireEvent.click(screen.getByTestId("inventory-movement-submit"));
    await waitFor(() => expect(screen.getByTestId("inventory-movement-guided-error").textContent).toContain("未收到登记结果"));
    await waitFor(() => expect((screen.getByTestId("inventory-movement-submit") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("inventory-movement-submit"));
    await waitFor(() => expect(screen.queryByTestId("inventory-movement-guided")).toBeNull());
    await open();
    fireEvent.click(screen.getByTestId("inventory-movement-submit"));
    await waitFor(() => expect(keys).toHaveLength(3));
    expect(keys[0]).toBeTruthy();
    expect(keys[1]).toBe(keys[0]);
    expect(keys[2]).toBeTruthy();
    expect(keys[2]).not.toBe(keys[0]);
    await waitFor(() => expect(screen.queryByTestId("inventory-movement-guided")).toBeNull());
  });

  it("校验拦截：数量为 0 提交被拦、不发请求", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(post));
    await waitFor(() => expect((screen.getByTestId("inventory-movement-open") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("inventory-movement-open"));
    await waitFor(() => expect(screen.getByTestId("inventory-movement-quantity")).toBeTruthy());
    fireEvent.change(screen.getByTestId("inventory-movement-quantity"), { target: { value: "0" } });
    fireEvent.click(screen.getByTestId("inventory-movement-submit"));
    expect(screen.getByTestId("inventory-movement-guided-error").textContent).toBeTruthy();
    expect(post).not.toHaveBeenCalled();
  });

  it("出库位置为空提交被拦、不发请求（第 229 条 229-R9）", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(post));
    await waitFor(() => expect((screen.getByTestId("inventory-movement-open") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("inventory-movement-open"));
    await waitFor(() => expect(screen.getByTestId("inventory-movement-from")).toBeTruthy());
    fireEvent.change(screen.getByTestId("inventory-movement-from"), { target: { value: "" } });
    fireEvent.click(screen.getByTestId("inventory-movement-submit"));
    expect(screen.getByTestId("inventory-movement-guided-error").textContent).toBe("请填写出库位置。");
    expect(post).not.toHaveBeenCalled();
  });

  // 第十八批 CX 段第 431 条 431-R1（BSM:1164「记录入库、出库、调拨、盘点、报损、报溢和库存调整。」；ENUM:162 库存流水类型出库与调拨分列）：
  // 填了入库位置即同商户库位间调拨，走 POST /stock-movements/transfer（出库位减、入库位加）；不填才走出库。
  it("填了入库位置走调拨接口：POST /stock-movements/transfer 带出库位置、入库位置与选中物料", async () => {
    // 调拨接口回 StockMovementRecord（蛇形键；后台登记的流水业务类型为 manual）。
    const post = vi.fn().mockResolvedValue({ id: "movement_t1", movement_type: "transfer", item_id: "i-1", source_location_id: "bar-main",
      target_location_id: "bar-back", quantity: 2, business_type: "manual", status: "completed" });
    const setActionResult = renderPage(makeApi(post));
    await waitFor(() => expect((screen.getByTestId("inventory-movement-open") as HTMLButtonElement).disabled).toBe(false));
    await waitFor(() => expect((screen.getByLabelText("选择物料 SKU-1") as HTMLInputElement).checked).toBe(true));
    fireEvent.click(screen.getByTestId("inventory-movement-open"));
    await waitFor(() => expect(screen.queryByTestId("inventory-movement-quantity")).not.toBeNull());
    fireEvent.change(screen.getByTestId("inventory-movement-from"), { target: { value: "bar-main" } });
    fireEvent.change(screen.getByTestId("inventory-movement-to"), { target: { value: "bar-back" } });
    fireEvent.change(screen.getByTestId("inventory-movement-quantity"), { target: { value: "2" } });
    fireEvent.click(screen.getByTestId("inventory-movement-submit"));

    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    const call = post.mock.calls[0]!;
    expect(call[0]).toBe("/api/v1/inventory/stock-movements/transfer");
    expect(call[1]).toMatchObject({ from_location_id: "bar-main", to_location_id: "bar-back" });
    expect(call[1].items).toEqual([expect.objectContaining({ item_id: "i-1", quantity: 2 })]);
    // 18CX 收尾复核（PGM:287；ENUM:162 库存流水类型「调拨」）：结果区出入库类型与业务类型显示中文。
    await waitFor(() => expect(setActionResult).toHaveBeenCalledWith(expect.objectContaining({ action: "inventory_stock_movement_created" })));
    const shown = formatActionResult(setActionResult.mock.calls.find(([value]) => value.action === "inventory_stock_movement_created")![0]);
    expect(shown).toContain("出入库类型：调拨");
    expect(shown).toContain("业务类型：手工录入");
  });

  it("第 573 条：调拨向目标仓库申请新库位，审批申请本身不出库", async () => {
    const post = vi.fn().mockResolvedValue({ reviewId: "r1", status: "pending_review" });
    const api = makeApi(post);
    const get = api.get;
    api.get = vi.fn().mockImplementation((path: string) => path.includes("receipt-options")
      ? Promise.resolve({ warehouses: [{ id: "w1", name: "后仓" }], locations: [{ id: "A1", warehouseId: "w1" }] }) : get(path));
    renderPage(api);
    await waitFor(() => expect((screen.getByTestId("inventory-movement-open") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("inventory-movement-open"));
    fireEvent.change(await screen.findByTestId("inventory-movement-from"), { target: { value: "from-A" } });
    await screen.findByText("后仓");
    fireEvent.change(screen.getByTestId("inventory-movement-warehouse"), { target: { value: "w1" } });
    expect((screen.getByTestId("inventory-movement-to") as HTMLInputElement).list?.options[0]?.value).toBe("A1");
    fireEvent.click(screen.getByText("申请新库位"));
    fireEvent.change(screen.getByLabelText("新库位编号"), { target: { value: "C1" } });
    fireEvent.click(screen.getByText("提交库位审批"));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    expect(post.mock.calls[0]![0]).toBe("/api/v1/inventory/warehouse-locations/requests");
    expect(post.mock.calls[0]![1]).toMatchObject({ source_type: "movement", source_id: "i-1", from_location_id: "from-A", warehouse_id: "w1", location_id: "C1" });
  });

  it("出库提示只列所选物料有可用库存的实际位置，入库位置仍由经办人填写", async () => {
    const api = makeApi();
    const get = api.get;
    api.get = vi.fn().mockImplementation((path: string) => path.includes("/inventory/stock-balances")
      ? Promise.resolve([
          { id: "sb-1", itemId: "i-1", locationId: "warehouse_1", locationName: "存酒库", availableQuantity: 2 },
          { id: "sb-2", itemId: "i-1", locationId: "A-03", availableQuantity: 1 },
          { id: "sb-3", itemId: "i-1", locationId: "全被预占", availableQuantity: 0 },
          { id: "sb-4", itemId: "i-2", locationId: "另一种物料", availableQuantity: 8 },
        ]) : get(path));
    renderPage(api);
    await waitFor(() => expect((screen.getByTestId("inventory-movement-open") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("inventory-movement-open"));
    await waitFor(() => expect(screen.getByTestId("inventory-movement-to").getAttribute("list")).toBeNull());
    const from = screen.getByTestId("inventory-movement-from") as HTMLInputElement;
    expect(Array.from(from.list!.options, (option) => [option.value, option.label])).toEqual([
      ["warehouse_1", "存酒库"], ["A-03", "A-03"],
    ]);
    fireEvent.change(from, { target: { value: "新录入位置" } });
    expect(from.value).toBe("新录入位置");
  });
});
