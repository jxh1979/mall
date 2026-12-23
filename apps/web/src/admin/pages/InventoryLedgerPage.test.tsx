// 文件版本：V0.11
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { InventoryLedgerPage } from "./InventoryLedgerPage";
import { formatActionResult } from "../components/ActionResultView";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState } from "../types";

const ITEMS = [
  { id: "i-1", itemCode: "SKU-1", itemName: "威士忌", category: "spirits", unit: "瓶", status: "active" },
];
const BALANCES = [
  { id: "sb-1", itemId: "i-1", locationType: "warehouse", quantity: 12, status: "normal" },
];
const MOVEMENTS = [
  { id: "sm-1", itemId: "i-1", quantity: 3, status: "processed", createdAt: "2026-07-01T10:00:00Z" },
  // V296：带成本列的流水（移动加权定稿）。
  { id: "sm-2", itemId: "i-1", quantity: 3, status: "processed", createdAt: "2026-07-02T10:00:00Z", unitCostCent: 500, totalCostCent: 1500 },
];
// V296 本月出库成本汇总。
const COST_SUMMARY = { outboundTotalCostCent: 12345, outboundMovementCount: 3, noCostBasisCount: 1 };

function getResolver() {
  return vi.fn().mockImplementation((path: string) => {
    if (path.includes("/inventory/items")) return Promise.resolve(ITEMS);
    if (path.includes("/inventory/stock-balances")) return Promise.resolve(BALANCES);
    if (path.includes("/inventory/stock-movements")) return Promise.resolve(MOVEMENTS);
    if (path.includes("/inventory/cost-summary")) return Promise.resolve(COST_SUMMARY);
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

function renderPage(api: AdminApiClient = makeApi(), over: Partial<AdminPageProps> = {}) {
  const props: AdminPageProps = {
    api,
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS,
    ...over,
  };
  render(<InventoryLedgerPage {...props} />);
}

describe("InventoryLedgerPage KPI 聚焦视图（带参重进本页）", () => {
  it("普通项目员工旧台账读取被拒后仍能独立查看授权隔离仓库，只有查看权不能处置", async () => {
    const api = makeApi(vi.fn(async (path: string) => {
      if (path === "/api/v1/inventory/quarantine/warehouses") return [{ id: "project-warehouse", name: "项目中心仓" }];
      if (path.includes("/quarantine?")) return [{ id: "isolated-lot", itemId: "damaged-goods", quantity: 2, remainingQuantity: 2, receivedAt: "2026-10-18T10:00:00Z", sourceId: "difference" }];
      if (path.includes("/quarantine/isolated-lot/dispositions")) return [];
      throw new Error("旧台账需要商户范围");
    }));
    render(<InventoryLedgerPage api={api} user={{ id: "project-staff", username: "项目查看人员", accountType: "staff" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={{ status: "ready", value: { grants: ["inventory.stock.view"], denies: [], wildcard: false } }} />);
    await screen.findByText("旧台账需要商户范围");
    fireEvent.click(screen.getByRole("button", { name: "隔离库存与后续处置" }));
    fireEvent.click(await screen.findByRole("button", { name: "查看处置" }));
    expect(await screen.findByText("damaged-goods 的隔离处置")).toBeTruthy();
    expect(screen.queryByRole("button", { name: "新建隔离处置方案" })).toBeNull();
    expect(api.post).not.toHaveBeenCalled();
    expect(api.get).toHaveBeenCalledWith("/api/v1/inventory/quarantine/warehouses");
  });

  afterEach(() => {
    vi.restoreAllMocks();
    window.history.replaceState({}, "", "/admin/inventory/ledger");
  });

  it("点“余额”数字 → URL 带 ?kpi=balances，只剩余额台账，物料/流水表与表单隐藏", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("inventory-kpi-balances")).toBeTruthy());
    fireEvent.click(screen.getByTestId("inventory-kpi-balances"));
    expect(window.location.search).toContain("kpi=balances");
    expect(screen.getByTestId("inventory-kpi-focus-banner").textContent).toContain("正在查看：余额（1）");
    expect(screen.getByTestId("inventory-ledger-balances-table")).toBeTruthy();
    expect(screen.queryByTestId("inventory-ledger-items-table")).toBeNull();
    expect(screen.queryByTestId("inventory-ledger-movements-table")).toBeNull();
    expect(screen.queryByTestId("inventory-movement-form")).toBeNull();
    expect(screen.queryByTestId("inventory-ledger-summary")).toBeNull();
  });

  it("点“物料”数字 → 聚焦物料承载表并保留登记表单（登记依赖选中物料）", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("inventory-kpi-items")).toBeTruthy());
    fireEvent.click(screen.getByTestId("inventory-kpi-items"));
    expect(window.location.search).toContain("kpi=items");
    expect(screen.getByTestId("inventory-ledger-items-table")).toBeTruthy();
    expect(screen.getByTestId("inventory-movement-form")).toBeTruthy();
    expect(screen.queryByTestId("inventory-ledger-balances-table")).toBeNull();
  });

  it("聚焦视图点「返回全部」→ 参数清除，三表+KPI 卡恢复", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("inventory-kpi-movements")).toBeTruthy());
    fireEvent.click(screen.getByTestId("inventory-kpi-movements"));
    fireEvent.click(screen.getByTestId("inventory-kpi-focus-clear"));
    expect(window.location.search).not.toContain("kpi=");
    expect(screen.queryByTestId("inventory-kpi-focus-banner")).toBeNull();
    expect(screen.getByTestId("inventory-ledger-summary")).toBeTruthy();
    expect(screen.getByTestId("inventory-ledger-items-table")).toBeTruthy();
    expect(screen.getByTestId("inventory-ledger-balances-table")).toBeTruthy();
    expect(screen.getByTestId("inventory-ledger-movements-table")).toBeTruthy();
  });

  it("带参直链进入 → 直接呈现聚焦视图（参数从 URL 重建）", async () => {
    window.history.replaceState({}, "", "/admin/inventory/ledger?kpi=movements");
    renderPage();
    await waitFor(() => expect(screen.getByTestId("inventory-kpi-focus-banner")).toBeTruthy());
    expect(screen.getByTestId("inventory-ledger-movements-table")).toBeTruthy();
    expect(screen.queryByTestId("inventory-ledger-items-table")).toBeNull();
  });

  it("浏览器后退（popstate）→ 退出聚焦视图回完整页面", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("inventory-kpi-balances")).toBeTruthy());
    fireEvent.click(screen.getByTestId("inventory-kpi-balances"));
    expect(screen.getByTestId("inventory-kpi-focus-banner")).toBeTruthy();
    window.history.replaceState({}, "", "/admin/inventory/ledger");
    fireEvent.popState(window);
    await waitFor(() => expect(screen.queryByTestId("inventory-kpi-focus-banner")).toBeNull());
    expect(screen.getByTestId("inventory-ledger-summary")).toBeTruthy();
  });

  it("流水表状态列渲染为中文枚举，不直出英文码", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("inventory-ledger-movements-table")).toBeTruthy());
    const movements = screen.getByTestId("inventory-ledger-movements-table").textContent ?? "";
    expect(movements).toContain("已处理");
    expect(movements).not.toContain("processed");
  });
});

describe("InventoryLedgerPage 行明细抽屉（整行可点·时间中文）", () => {
  afterEach(() => {
    vi.restoreAllMocks();
    window.history.replaceState({}, "", "/admin/inventory/ledger");
  });

  it("点物料行 -> 抽屉含名称+编码+中文状态，无英文枚举", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("inventory-item-row-i-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("inventory-item-row-i-1"));
    const drawer = screen.getByTestId("row-detail-drawer").textContent ?? "";
    expect(drawer).toContain("威士忌");
    expect(drawer).toContain("SKU-1");
    expect(drawer).toContain("有效");
    expect(drawer).not.toContain("active");
  });

  it("库存余额与明细优先显示物料名称、整库名称，子库位保留实际库位码", async () => {
    renderPage(makeApi(vi.fn().mockImplementation((path: string) => {
      if (path.includes("/inventory/items")) return Promise.resolve(ITEMS);
      if (path.includes("/inventory/stock-balances")) return Promise.resolve([
        { id: "sb-1", itemId: "i-1", locationId: "warehouse_1", locationName: "存酒库", quantity: 6 },
        { id: "sb-2", itemId: "i-1", locationId: "A-03", quantity: 2 },
      ]);
      return Promise.resolve([]);
    })));
    await waitFor(() => expect(screen.queryByTestId("inventory-balance-row-sb-1")).not.toBeNull());
    const row = screen.getByTestId("inventory-balance-row-sb-1");
    expect(row.textContent).toContain("威士忌");
    expect(row.textContent).toContain("存酒库");
    expect(row.textContent).not.toMatch(/warehouse_1|i-1/);
    expect(screen.getByTestId("inventory-balance-row-sb-2").textContent).toContain("A-03");
    fireEvent.click(row);
    const detail = screen.getByTestId("row-detail-drawer").textContent ?? "";
    expect(detail).toContain("余额 · 威士忌");
    expect(detail).toContain("物料威士忌");
    expect(detail).toContain("位置存酒库");
    expect(detail).not.toMatch(/warehouse_1|i-1/);
  });

  it("点流水行 -> 抽屉时间为中文（非 ISO），状态中文；Esc 关闭", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("inventory-movement-row-sm-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("inventory-movement-row-sm-1"));
    const drawer = screen.getByTestId("row-detail-drawer").textContent ?? "";
    expect(drawer).toContain("2026年7月1日");
    expect(drawer).toContain("已处理");
    expect(drawer).not.toContain("2026-07-01T");
    expect(drawer).not.toContain("processed");
    fireEvent.keyDown(window, { key: "Escape" });
    await waitFor(() => expect(screen.queryByTestId("row-detail-drawer")).toBeNull());
  });

  it("物料行点单选框仅选中、不弹抽屉（stopPropagation）", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("inventory-item-row-i-1")).toBeTruthy());
    fireEvent.click(screen.getByLabelText("选择物料 SKU-1"));
    expect(screen.queryByTestId("row-detail-drawer")).toBeNull();
  });
});

// 第十八批 I 段第 76 条 76-R6（BSM:1153「酒吧卖出去的酒、赠送出去的酒、按杯消耗的酒……都要有清楚记录」）。
describe("InventoryLedgerPage 按杯按容量扣库（第十八批 I 段第 76 条）", () => {
  afterEach(() => {
    vi.restoreAllMocks();
    window.history.replaceState({}, "", "/admin/inventory/ledger");
  });

  it("物料详情显示规格容量、余额详情显示已开瓶余量、流水详情显示出酒量与损耗量（毫升）", async () => {
    renderPage(makeApi(vi.fn().mockImplementation((path: string) => {
      if (path.includes("/inventory/items")) return Promise.resolve([{ ...ITEMS[0], specVolumeMl: 700 }]);
      if (path.includes("/inventory/stock-balances")) return Promise.resolve([{ ...BALANCES[0], openedVolumeMl: 645 }]);
      if (path.includes("/inventory/stock-movements")) return Promise.resolve([{ ...MOVEMENTS[0], volumeMl: 50, lossVolumeMl: 5 }]);
      return Promise.resolve([]);
    })));
    await waitFor(() => expect(screen.getByTestId("inventory-item-row-i-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("inventory-item-row-i-1"));
    expect(screen.getByTestId("row-detail-drawer").textContent).toContain("规格容量（毫升）700");
    fireEvent.click(screen.getByTestId("inventory-balance-row-sb-1"));
    expect(screen.getByTestId("row-detail-drawer").textContent).toContain("已开瓶余量（毫升）645");
    fireEvent.click(screen.getByTestId("inventory-movement-row-sm-1"));
    const drawer = screen.getByTestId("row-detail-drawer").textContent ?? "";
    expect(drawer).toContain("出酒量（毫升）50");
    expect(drawer).toContain("损耗量（毫升）5");
  });

  // 第 570、572 条：已开瓶余量按毫升报损、更正冲回的流水瓶数是 0，列表写毫升，详情按类型取叫法。
  it("按毫升报损与更正冲回的流水：数量写毫升，详情分别标报损量、冲回量", async () => {
    renderPage(makeApi(vi.fn().mockImplementation((path: string) => {
      if (path.includes("/inventory/items")) return Promise.resolve(ITEMS);
      if (path.includes("/inventory/stock-balances")) return Promise.resolve(BALANCES);
      if (path.includes("/inventory/stock-movements")) return Promise.resolve([
        { id: "sm-d", itemId: "i-1", quantity: 0, volumeMl: 200, movementType: "damage", businessType: "inventory_stock_adjustment", status: "completed" },
        { id: "sm-r", itemId: "i-1", quantity: 0, volumeMl: 200, movementType: "return", businessType: "inventory_stock_adjustment_correction", status: "completed" },
      ]);
      return Promise.resolve([]);
    })));
    await waitFor(() => expect(screen.queryByTestId("inventory-movement-row-sm-d")?.querySelectorAll("td")[1]?.textContent).toBe("200 毫升"));
    fireEvent.click(screen.getByTestId("inventory-movement-row-sm-d"));
    expect(screen.getByTestId("row-detail-drawer").textContent).toContain("报损量（毫升）200");
    fireEvent.click(screen.getByTestId("inventory-movement-row-sm-r"));
    expect(screen.getByTestId("row-detail-drawer").textContent).toContain("冲回量（毫升）200");
  });
});

describe("InventoryLedgerPage 成本台账（V296 移动加权）", () => {
  afterEach(() => {
    vi.restoreAllMocks();
    window.history.replaceState({}, "", "/admin/inventory/ledger");
  });

  it("流水表成本列：有成本显示金额，无成本显示“无成本基准”（不编造数字）", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("inventory-ledger-movements-table")).toBeTruthy());
    const movements = screen.getByTestId("inventory-ledger-movements-table").textContent ?? "";
    expect(movements).toContain("¥15.00");
    expect(movements).toContain("无成本基准");
  });

  it("本月出库成本汇总小卡：合计金额 + 出库笔数 + 无成本基准笔数", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("inventory-cost-summary-card")).toBeTruthy());
    expect(screen.getByTestId("inventory-cost-summary-total").textContent).toBe("¥123.45");
    const card = screen.getByTestId("inventory-cost-summary-card").textContent ?? "";
    expect(card).toContain("出库 3 笔");
    expect(card).toContain("无成本基准 1 笔");
  });

  const staffWith = (grants: string[], merchantId?: string): Partial<AdminPageProps> => ({
    user: { id: "u-staff", username: "库管", accountType: "staff", merchantId },
    effectivePermissions: { status: "ready", value: { grants, denies: [], wildcard: false } },
  });

  // 第 673 条（PGM:660「没有相应价格权限的商户人员不得查看」）。
  it("没有成本查看权：不请求成本汇总，不显示出库成本小卡、成本列与详情里的单价和成本", async () => {
    const api = makeApi();
    renderPage(api, staffWith(["inventory.stock.view"], "m-1"));
    await waitFor(() => expect(screen.queryByTestId("inventory-ledger-movements-table")?.textContent ?? "").toContain("i-1"));
    expect(vi.mocked(api.get).mock.calls.filter(([path]) => String(path).includes("cost-summary"))).toEqual([]);
    expect(screen.queryByTestId("inventory-cost-summary-card")).toBeNull();
    expect(screen.getByTestId("inventory-ledger-movements-table").textContent).not.toMatch(/成本|¥/);
    fireEvent.click(screen.getByTestId("inventory-movement-row-sm-2"));
    expect(screen.getByTestId("row-detail-drawer").textContent).not.toMatch(/单价|成本|¥/);
  });

  it("有成本查看权、不挂商户的员工：空成本写明也可能不在可查看的范围；商户账号照旧写无成本基准", async () => {
    const costGrants = ["inventory.stock.view", "inventory.cost.view"];
    renderPage(makeApi(), staffWith(costGrants));
    await waitFor(() => expect(screen.queryByTestId("inventory-movement-row-sm-1")?.querySelectorAll("td")[2]?.textContent)
      .toBe("无成本基准，或不在可查看成本的范围"));
    fireEvent.click(screen.getByTestId("inventory-movement-row-sm-1"));
    expect(screen.getByTestId("row-detail-drawer").textContent).toContain("单价无成本基准，或不在可查看成本的范围");
    cleanup();
    renderPage(makeApi(), staffWith(costGrants, "m-1"));
    await waitFor(() => expect(screen.queryByTestId("inventory-movement-row-sm-1")?.querySelectorAll("td")[2]?.textContent).toBe("无成本基准"));
  });

  it("有成本查看权但汇总读取失败：小卡写读取失败，台账主链不受影响", async () => {
    const failing = vi.fn().mockImplementation((path: string) => {
      if (path.includes("/inventory/items")) return Promise.resolve(ITEMS);
      if (path.includes("/inventory/stock-balances")) return Promise.resolve(BALANCES);
      if (path.includes("/inventory/stock-movements")) return Promise.resolve(MOVEMENTS);
      if (path.includes("/inventory/cost-summary")) return Promise.reject(new Error("boom"));
      return Promise.resolve([]);
    });
    renderPage(makeApi(failing));
    await waitFor(() => expect(screen.queryByTestId("inventory-cost-summary-card")?.textContent ?? "").toContain("读取失败，请刷新"));
    expect(screen.getByTestId("inventory-cost-summary-total").textContent).toBe("—");
    expect(screen.getByTestId("inventory-ledger-movements-table")).toBeTruthy();
  });

  it("流水行抽屉包含单价与成本字段", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("inventory-movement-row-sm-2")).toBeTruthy());
    fireEvent.click(screen.getByTestId("inventory-movement-row-sm-2"));
    const drawer = screen.getByTestId("row-detail-drawer").textContent ?? "";
    expect(drawer).toContain("¥5.00");
    expect(drawer).toContain("¥15.00");
  });
});

// 第十八批第 24 条 24-R5（ENUM:164「或由库房主管以上岗位手工标记为高价值，标记与取消标记都必须填写理由并留痕，一线库管无此权限」）。
describe("InventoryLedgerPage 手工标记高价值（第十八批第 24 条）", () => {
  it("点「标记高价值」理由为空不发请求；填理由提交 POST {idempotency_key, manual_high_value: true, reason}", async () => {
    const api = makeApi();
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("inventory-item-high-value-mark-i-1")?.textContent ?? "").toContain("标记高价值"));

    fireEvent.click(screen.getByTestId("inventory-item-high-value-mark-i-1"));
    fireEvent.click(screen.getByTestId("inventory-high-value-mark-submit"));
    expect(screen.getByTestId("inventory-high-value-mark-error").textContent).toContain("请填写理由");
    expect(api.post).not.toHaveBeenCalled();

    fireEvent.change(screen.getByTestId("inventory-high-value-mark-reason"), { target: { value: "进口名酒按高价值管" } });
    fireEvent.click(screen.getByTestId("inventory-high-value-mark-submit"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/inventory/items/i-1/high-value-mark",
      expect.objectContaining({ manual_high_value: true, reason: "进口名酒按高价值管", idempotency_key: expect.any(String) })));
  });

  it("已标记的物料给「取消标记」并提交 manual_high_value: false；不持库房主管复核码的账号按钮不可用", async () => {
    const marked = vi.fn().mockImplementation((path: string) => {
      if (path.includes("/inventory/items")) return Promise.resolve([{ ...ITEMS[0], manualHighValue: true }]);
      return getResolver()(path);
    });
    const api = makeApi(marked);
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("inventory-item-high-value-mark-i-1")?.textContent ?? "").toContain("取消标记"));
    fireEvent.click(screen.getByTestId("inventory-item-high-value-mark-i-1"));
    fireEvent.change(screen.getByTestId("inventory-high-value-mark-reason"), { target: { value: "已降为普通酒水" } });
    fireEvent.click(screen.getByTestId("inventory-high-value-mark-submit"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/inventory/items/i-1/high-value-mark",
      expect.objectContaining({ manual_high_value: false, reason: "已降为普通酒水" })));
  });

  it("只持库存移动权限的一线库管看得到标记状态，但「标记高价值」按钮不可用", async () => {
    render(<InventoryLedgerPage api={makeApi()} user={{ id: "u2", username: "库管", accountType: "staff" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()}
      effectivePermissions={{ status: "ready", value: { grants: ["inventory.stock.move"], denies: [], wildcard: false } }} />);
    await waitFor(() => expect(screen.queryByTestId("inventory-item-high-value-mark-i-1")).not.toBeNull());
    expect((screen.getByTestId("inventory-item-high-value-mark-i-1") as HTMLButtonElement).disabled).toBe(true);
  });
});

// 第十八批第 33 条 33-R4：已有物料的安全库存在物料表修改（权限与新建物料同码 inventory.stock.move），采购建议量按它计算。
describe("InventoryLedgerPage 修改物料安全库存（第十八批第 33 条）", () => {
  const withSafetyStock = () => vi.fn().mockImplementation((path: string) => {
    if (path.includes("/inventory/items")) return Promise.resolve([{ ...ITEMS[0], minQuantity: 8 }]);
    return getResolver()(path);
  });

  it("物料表显示安全库存；改为负数不发请求，改为 20 提交 POST {idempotency_key, min_quantity: 20}", async () => {
    const api = makeApi(withSafetyStock());
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("inventory-item-safety-stock-i-1")).not.toBeNull());
    expect(screen.getByTestId("inventory-item-min-quantity-i-1").textContent).toBe("8");
    fireEvent.click(screen.getByTestId("inventory-item-safety-stock-i-1"));
    expect((screen.getByTestId("inventory-safety-stock-input") as HTMLInputElement).value).toBe("8");
    fireEvent.change(screen.getByTestId("inventory-safety-stock-input"), { target: { value: "-1" } });
    fireEvent.click(screen.getByTestId("inventory-safety-stock-submit"));
    expect(screen.getByTestId("inventory-safety-stock-error").textContent).toContain("安全库存须为不小于 0 的整数");
    expect(api.post).not.toHaveBeenCalled();
    fireEvent.change(screen.getByTestId("inventory-safety-stock-input"), { target: { value: "20" } });
    fireEvent.click(screen.getByTestId("inventory-safety-stock-submit"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/inventory/items/i-1/safety-stock",
      expect.objectContaining({ min_quantity: 20, idempotency_key: expect.any(String) })));
  });

  it("不持库存移动权限（与新建物料同码）的账号看得到安全库存，但修改按钮不可用", async () => {
    render(<InventoryLedgerPage api={makeApi(withSafetyStock())} user={{ id: "u3", username: "查看", accountType: "staff" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()}
      effectivePermissions={{ status: "ready", value: { grants: ["inventory.stock.view"], denies: [], wildcard: false } }} />);
    await waitFor(() => expect(screen.queryByTestId("inventory-item-safety-stock-i-1")).not.toBeNull());
    expect((screen.getByTestId("inventory-item-safety-stock-i-1") as HTMLButtonElement).disabled).toBe(true);
  });
});

// 第十八批 K 段 97-R1（BSM:1163「管理酒类、吧台消耗、客人存酒和常用消耗品」；ENUM:79「定价、库存、结算、对账一律按商品规格逐项进行」；
// ENUM:161 物品大类「酒类、消耗品、礼品、其他物料」）：后台新建库存商品规格，按杯卖的酒登记每瓶容量。
describe("InventoryLedgerPage 新建库存商品规格（第十八批 K 段 97-R1）", () => {
  it("容量填 0 当步提示不提交；改填 700 后提交 POST /api/v1/inventory/items 带名称、大类、单位、容量与提交编号", async () => {
    const api = makeApi();
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("inventory-item-create-open")).not.toBeNull());
    fireEvent.click(screen.getByTestId("inventory-item-create-open"));
    fireEvent.change(screen.getByTestId("inventory-item-create-name"), { target: { value: "某某威士忌 700 毫升瓶装" } });
    fireEvent.change(screen.getByTestId("inventory-item-create-category"), { target: { value: "酒类" } });
    fireEvent.change(screen.getByTestId("inventory-item-create-unit"), { target: { value: "瓶" } });
    fireEvent.change(screen.getByTestId("inventory-item-create-spec-volume"), { target: { value: "0" } });
    fireEvent.click(screen.getByTestId("inventory-item-create-guided-next"));
    expect(screen.getByTestId("inventory-item-create-guided-error").textContent).toContain("规格容量");
    expect(screen.queryByTestId("inventory-item-create-submit")).toBeNull();

    fireEvent.change(screen.getByTestId("inventory-item-create-spec-volume"), { target: { value: "700" } });
    fireEvent.click(screen.getByTestId("inventory-item-create-guided-next"));
    fireEvent.click(screen.getByTestId("inventory-item-create-submit"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/inventory/items", expect.objectContaining({
      item_name: "某某威士忌 700 毫升瓶装", category: "酒类", unit: "瓶", spec_volume_ml: 700, idempotency_key: expect.any(String),
    })));
    expect(api.post).toHaveBeenCalledTimes(1);
  });
});

// 第十八批 K 段 97-R4（BSM:1168「记录吧台售卖后的酒水消耗，支持按杯、按瓶、按套餐或其他形式统计」）：库存台账「吧台消耗统计」区块。
describe("InventoryLedgerPage 吧台消耗统计（第十八批 K 段 97-R4）", () => {
  const STATS = [
    { barId: "bar-1", barName: "一号酒吧", saleForm: "by_glass", comboId: null, comboName: null, productId: "p-glass", productName: "某某威士忌（按杯）", inventoryItemId: "i-1", itemName: "某某威士忌 700 毫升瓶装", quantity: 2, pourVolumeMl: 50, lossVolumeMl: 4 },
    { barId: "bar-1", barName: "一号酒吧", saleForm: "by_bottle", comboId: null, comboName: null, productId: "p-bottle", productName: "某某红酒（整瓶）", inventoryItemId: null, itemName: null, quantity: 1, pourVolumeMl: null, lossVolumeMl: 0 },
    { barId: "bar-1", barName: "一号酒吧", saleForm: "combo", comboId: "combo-1", comboName: "整瓶畅饮套餐", productId: "p-bottle", productName: "某某红酒（整瓶）", inventoryItemId: null, itemName: null, quantity: 2, pourVolumeMl: null, lossVolumeMl: 0 },
  ];

  it("起止日期填齐点查询才请求；按杯、按瓶、套餐三行显示中文销售形式、数量单位、出酒量与损耗量", async () => {
    const base = getResolver();
    const get = vi.fn((path: string) => (path.startsWith("/api/v1/inventory/bar-consumption-stats") ? Promise.resolve(STATS) : base(path)));
    const api = makeApi(get);
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("inventory-bar-consumption-start")).not.toBeNull());
    fireEvent.change(screen.getByTestId("inventory-bar-consumption-start"), { target: { value: "2026-10-01" } });
    fireEvent.click(screen.getByTestId("inventory-bar-consumption-query"));
    expect(get.mock.calls.some(([path]) => String(path).includes("bar-consumption-stats"))).toBe(false);

    fireEvent.change(screen.getByTestId("inventory-bar-consumption-end"), { target: { value: "2026-10-31" } });
    fireEvent.click(screen.getByTestId("inventory-bar-consumption-query"));
    await waitFor(() => expect(get).toHaveBeenCalledWith("/api/v1/inventory/bar-consumption-stats?period_start=2026-10-01&period_end=2026-10-31"));
    await waitFor(() => expect(screen.queryByTestId("inventory-bar-consumption-row-2")).not.toBeNull());
    const cells = (index: number) => Array.from(screen.getByTestId(`inventory-bar-consumption-row-${index}`).querySelectorAll("td")).map((cell) => cell.textContent);
    expect(cells(0)).toEqual(["一号酒吧", "按杯", "-", "某某威士忌（按杯）", "某某威士忌 700 毫升瓶装", "2 杯", "50", "4"]);
    expect(cells(1)).toEqual(["一号酒吧", "按瓶", "-", "某某红酒（整瓶）", "-", "1 瓶", "-", "0"]);
    expect(cells(2)).toEqual(["一号酒吧", "套餐", "整瓶畅饮套餐", "某某红酒（整瓶）", "-", "2 份", "-", "0"]);
  });
});

// 第十八批 DF 段 463-R6 J463-31（判-3②；裁决 77；全表 #231「结存照常，汇总与统计只算时段内」）：外部人员账号看出库成本小卡与吧台消耗统计时
// 写明只统计时段内；取不到成本时不写，免得把「读取失败」说成「被截」；其他账号不写。
describe("InventoryLedgerPage 外部人员账号写明只统计时段内（第十八批 DF 段 463-R6）", () => {
  afterEach(() => {
    vi.restoreAllMocks();
    window.history.replaceState({}, "", "/admin/inventory/ledger");
  });

  const VIEW_COST: EffectivePermissionsState = { status: "ready", value: { grants: ["inventory.stock.view", "inventory.cost.view"], denies: [], wildcard: false } };

  function renderAs(accountType: string, cost: () => Promise<unknown>) {
    const base = getResolver();
    const get = vi.fn((path: string) => (path.includes("/inventory/cost-summary") ? cost()
      : path.startsWith("/api/v1/inventory/bar-consumption-stats") ? Promise.resolve([]) : base(path)));
    render(<InventoryLedgerPage api={makeApi(get)} user={{ id: "u-ext", username: "查看人", accountType }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={VIEW_COST} />);
  }

  async function queryConsumption() {
    await waitFor(() => expect(screen.queryByTestId("inventory-bar-consumption-start")).not.toBeNull());
    fireEvent.change(screen.getByTestId("inventory-bar-consumption-start"), { target: { value: "2097-05-01" } });
    fireEvent.change(screen.getByTestId("inventory-bar-consumption-end"), { target: { value: "2097-07-31" } });
    fireEvent.click(screen.getByTestId("inventory-bar-consumption-query"));
    await waitFor(() => expect(screen.queryByTestId("inventory-bar-consumption-table")).not.toBeNull());
  }

  it("外部人员账号：出库成本小卡与吧台消耗统计都写明只统计时段内", async () => {
    renderAs("outsourced_vendor", () => Promise.resolve({ outboundTotalCostCent: 0, outboundMovementCount: 0, noCostBasisCount: 0 }));
    await waitFor(() => expect(screen.queryByTestId("inventory-cost-summary-window-note")?.textContent ?? "").toContain("只统计时段内"));
    await queryConsumption();
    await waitFor(() => expect(screen.queryByTestId("inventory-bar-consumption-window-note")?.textContent ?? "").toContain("只统计时段内"));
  });

  it("外部人员账号成本汇总读取失败：成本小卡不写时段提示", async () => {
    renderAs("outsourced_vendor", () => Promise.reject(new Error("当前账号无权进行此操作")));
    await waitFor(() => expect(screen.getByTestId("inventory-cost-summary-total").textContent).toBe("—"));
    expect(screen.queryByTestId("inventory-cost-summary-window-note")).toBeNull();
  });

  it("员工账号：两处都不写时段提示", async () => {
    renderAs("staff", () => Promise.resolve(COST_SUMMARY));
    await waitFor(() => expect(screen.getByTestId("inventory-cost-summary-total").textContent).toBe("¥123.45"));
    await queryConsumption();
    expect(screen.queryByTestId("inventory-cost-summary-window-note")).toBeNull();
    expect(screen.queryByTestId("inventory-bar-consumption-window-note")).toBeNull();
  });
});

// 第十八批 L 段 105-R1（BSM:1162「管理库房和库位，包括总库、酒吧库、吧台库存、消耗品库、礼品库和存酒区。」）：
// 库房区块只对持 inventory.warehouse.manage（列表与新建同一权限码）的账号挂载。
describe("InventoryLedgerPage 库房区块（第十八批 L 段 105-R1）", () => {
  it("持库房管理码的账号显示「库房」区块", async () => {
    renderPage();
    await waitFor(() => expect(screen.queryByTestId("inventory-warehouse-panel")).not.toBeNull());
  });

  it("没有 inventory.warehouse.manage 的账号不渲染库房区块", async () => {
    render(<InventoryLedgerPage api={makeApi()} user={{ id: "u4", username: "库管", accountType: "staff" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()}
      effectivePermissions={{ status: "ready", value: { grants: ["inventory.stock.view", "inventory.stock.move"], denies: [], wildcard: false } }} />);
    await waitFor(() => expect(screen.queryByTestId("inventory-ledger-items-table")).not.toBeNull());
    expect(screen.queryByTestId("inventory-warehouse-panel")).toBeNull();
  });
});

// 第十八批 L 段 103-R2（BSM:1197「酒水/礼品/高价值物料贴平台唯一二维码」；BSM:1166「……可以入库贴码，也可以出库打印码」）：物料行登记物品码。
describe("InventoryLedgerPage 登记物品码（第十八批 L 段 103-R2）", () => {
  it("没填码点提交被拦不发请求；填码后 POST /api/v1/inventory/trace-codes 带 item_id 与 trace_code，结果区显示「物品码已登记」", async () => {
    const api = makeApi();
    const setActionResult = vi.fn();
    render(<InventoryLedgerPage api={api} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={setActionResult} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
    await waitFor(() => expect(screen.queryByTestId("inventory-item-trace-code-i-1")).not.toBeNull());
    fireEvent.click(screen.getByTestId("inventory-item-trace-code-i-1"));
    fireEvent.click(screen.getByTestId("inventory-trace-code-submit"));
    expect(screen.getByTestId("inventory-trace-code-error").textContent).toContain("物品码");
    expect(api.post).not.toHaveBeenCalled();

    fireEvent.change(screen.getByTestId("inventory-trace-code-input"), { target: { value: " TRC-001 " } });
    fireEvent.click(screen.getByTestId("inventory-trace-code-submit"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/inventory/trace-codes",
      expect.objectContaining({ item_id: "i-1", trace_code: "TRC-001", idempotency_key: expect.any(String) })));
    await waitFor(() => expect(setActionResult).toHaveBeenCalled());
    expect(formatActionResult(setActionResult.mock.calls[0]![0])).toContain("物品码已登记");
  });
});

// 第十八批 BA 段收尾复核修正（PGM:287）：页头与边界说明不写 OpenAPI 与原始字段名，字段名照字典中文名。
describe("InventoryLedgerPage 说明文字不夹英文（第 267 条收尾复核）", () => {
  it("页头与边界说明写业务说法，不含 OpenAPI 与原始字段名", async () => {
    renderPage();
    await waitFor(() => expect(document.body.textContent).toContain("填了入库位置即本店库位之间调拨（货仍在本店库存），不填即出库；提交编号由页面自动生成，不用填。"));
    expect(document.body.textContent).not.toContain("OpenAPI");
    expect(document.body.textContent).not.toMatch(/from_location_id|to_location_id|idempotency_key|(^|[^A-Za-z_])items([^A-Za-z_]|$)/);
  });
});

// 第十八批 CX 段第 451 条 451-R1（ENUM:79「定价、库存、结算、对账一律按商品规格逐项进行。」；BSM:582 新建入口）：物料、余额、流水全空时
// 「暂无数据」只占各张表（物料、余额、流水，另有第 794 条的报损单），「＋ 新建库存商品规格」「＋ 登记库存移动」照样在，新开酒吧的库管建得出第一个商品规格。
describe("InventoryLedgerPage 全空时也能新建第一个商品规格（第 451 条）", () => {
  afterEach(() => {
    vi.restoreAllMocks();
    window.history.replaceState({}, "", "/admin/inventory/ledger");
  });

  it("物料、余额、流水、报损单全空：两个入口都在，四张表各显示暂无数据，点新建弹出引导", async () => {
    renderPage(makeApi(vi.fn().mockResolvedValue([])));
    await waitFor(() => expect(screen.queryByTestId("inventory-item-create-open")).not.toBeNull());
    expect(screen.queryByTestId("inventory-movement-open")).not.toBeNull();
    await waitFor(() => expect(screen.getAllByTestId("admin-empty")).toHaveLength(4));
    fireEvent.click(screen.getByTestId("inventory-item-create-open"));
    await waitFor(() => expect(screen.queryByTestId("inventory-item-create-guided")).not.toBeNull());
  });

  // 18CX 推出项 §2-5（规矩 36；BSM:892、ENUM:111「置灰……不隐藏」）：办不了的登记入口变灰并写明原因，新建商品规格照常可点。
  it("一个商品规格都没有：登记库存移动、登记报损变灰并写明当前没有可操作库存物料", async () => {
    renderPage(makeApi(vi.fn().mockResolvedValue([])));
    await waitFor(() => expect(screen.getAllByTestId("admin-empty")).toHaveLength(4));
    for (const id of ["inventory-movement-open", "inventory-damage-open"]) {
      expect((screen.getByTestId(id) as HTMLButtonElement).disabled).toBe(true);
      expect(screen.getByTestId(id).getAttribute("title")).toBe("当前没有可操作库存物料。");
    }
    expect((screen.getByTestId("inventory-item-create-open") as HTMLButtonElement).disabled).toBe(false);
  });

  it("选中的规格各库位都没有可用库存：变灰并写明原因，改选有库存的规格后可点", async () => {
    const items = [ITEMS[0], { ...ITEMS[0], id: "i-2", itemCode: "SKU-2", itemName: "红酒" }];
    renderPage(makeApi(vi.fn().mockImplementation((path: string) => {
      if (path.includes("/inventory/items")) return Promise.resolve(items);
      if (path.includes("/inventory/stock-balances")) return Promise.resolve([{ id: "sb-1", itemId: "i-1", locationId: "bar-main", quantity: 2, availableQuantity: 0 }, { id: "sb-2", itemId: "i-2", locationId: "bar-main", quantity: 3, availableQuantity: 3, status: "normal" }]);
      return getResolver()(path);
    })));
    await waitFor(() => expect(screen.getByTestId("inventory-movement-open").getAttribute("title")).toBe("选中的物料在各库位都没有可用库存。"));
    expect((screen.getByTestId("inventory-movement-open") as HTMLButtonElement).disabled).toBe(true);
    expect((screen.getByTestId("inventory-damage-open") as HTMLButtonElement).disabled).toBe(true);
    expect(screen.getByTestId("inventory-damage-open").getAttribute("title")).toBe("选中的物料在各库位都没有可用库存。");
    fireEvent.click(screen.getByLabelText("选择物料 SKU-2"));
    await waitFor(() => expect((screen.getByTestId("inventory-movement-open") as HTMLButtonElement).disabled).toBe(false));
    expect((screen.getByTestId("inventory-damage-open") as HTMLButtonElement).disabled).toBe(false);
    expect(screen.getByTestId("inventory-movement-open").getAttribute("title")).toBeNull();
    expect(screen.getByTestId("inventory-damage-open").getAttribute("title")).toBeNull();
  });
});

// 第十八批 DF 段 463-R8 J463-29（规矩 36「不让人再点撞『无权』」）：库存写入口取商户范围，平台管理员以外不挂商户的账号（含最高权限）
// 提交即 403 MERCHANT_SCOPE_REQUIRED；第 568 条放开写入前，建规格、登记库存移动、登记报损三个按钮先置灰并写明原因；
// 物料行内修改安全库存、标记高价值、登记物品码三个按钮同根（后端同样先取商户范围），一并置灰。
describe("InventoryLedgerPage 库存写入口暂只能由商户账号办理（第十八批 DF 段 463-R8）", () => {
  afterEach(() => {
    vi.restoreAllMocks();
    window.history.replaceState({}, "", "/admin/inventory/ledger");
  });

  const MOVE_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: ["inventory.stock.move", "inventory.stock.view", "inventory.high_value.review", "inventory.trace_code.register"], denies: [], wildcard: false } };
  const WRITE_BUTTONS = ["inventory-item-create-open", "inventory-movement-open", "inventory-damage-open",
    "inventory-item-safety-stock-i-1", "inventory-item-high-value-mark-i-1", "inventory-item-trace-code-i-1"];
  const stocked = () => makeApi(vi.fn().mockImplementation((path: string) => {
    if (path.includes("/inventory/stock-balances")) return Promise.resolve([{ ...BALANCES[0], availableQuantity: 12 }]);
    return getResolver()(path);
  }));

  it.each([
    ["不挂商户的员工", { id: "u-plat", username: "平台库管", accountType: "staff" }],
    ["最高权限", { id: "usr_master_authority", username: "master", accountType: "master_authority" }],
  ])("%s：上方三个按钮与物料行内三个按钮置灰，悬停写明暂只能由商户账号办理", async (_label, user) => {
    render(<InventoryLedgerPage api={stocked()} user={user} setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={MOVE_PERMS} />);
    await waitFor(() => expect(screen.getByTestId("inventory-movement-open").getAttribute("title")).toBe("暂只能由商户账号办理"));
    await waitFor(() => expect(screen.queryByTestId("inventory-item-safety-stock-i-1")?.getAttribute("title")).toBe("暂只能由商户账号办理"));
    for (const id of WRITE_BUTTONS) {
      expect((screen.getByTestId(id) as HTMLButtonElement).disabled).toBe(true);
      expect(screen.getByTestId(id).getAttribute("title")).toBe("暂只能由商户账号办理");
    }
  });

  it.each([
    ["商户账号", { id: "u-bar", username: "酒吧库管", accountType: "staff", merchantId: "bar-1" }],
    ["平台管理员", { id: "u-padm", username: "平台管理员", accountType: "platform_admin" }],
  ])("%s同条件下上方三个按钮与物料行内三个按钮都可点", async (_label, user) => {
    render(<InventoryLedgerPage api={stocked()} user={user} setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={MOVE_PERMS} />);
    await waitFor(() => expect(screen.queryByTestId("inventory-item-row-i-1")).not.toBeNull());
    await waitFor(() => expect((screen.getByTestId("inventory-movement-open") as HTMLButtonElement).disabled).toBe(false));
    for (const id of WRITE_BUTTONS) {
      expect((screen.getByTestId(id) as HTMLButtonElement).disabled).toBe(false);
      expect(screen.getByTestId(id).getAttribute("title")).toBeNull();
    }
  });
});
