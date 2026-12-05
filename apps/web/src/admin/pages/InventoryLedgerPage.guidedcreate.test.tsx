import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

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

  // 18CX 推出项 §2-1（改-11；119-R1）：入库位置不再挂写死的库位提示，照旧手填，由服务端核对并给中文原因；出库位置照旧。
  it("入库位置不再提示写死的库位编号，出库位置照旧", async () => {
    renderPage(makeApi());
    await waitFor(() => expect((screen.getByTestId("inventory-movement-open") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("inventory-movement-open"));
    await waitFor(() => expect(screen.getByTestId("inventory-movement-to").getAttribute("list")).toBeNull());
    expect(screen.getByTestId("inventory-movement-from").getAttribute("list")).toBe("inventory-location-options");
  });
});
