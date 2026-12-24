// 文件版本：V0.02
// 第十八批 AE 段第 198 条 198-R3⑤（BSM:1070「销售提成一张账单的提成只计一次」）：计算提成的账单号取路径，
// 服务端不读 include_only_table_sales、recalculate；网页请求体为空，幂等键由通用请求层注入。
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { BarCommissionsPage } from "./BarCommissionsPage";
import type { AdminApiClient, BarOrderRow, EffectivePermissionsState } from "../types";

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

const ORDERS: BarOrderRow[] = [
  { id: "ord-1", tableId: "T-1", salesStaffId: "staff_sales_1", totalAmount: 20000, status: "paid", createdAt: "2026-07-05T13:20:00Z", bills: [{ id: "bill-1", status: "settled", paidAt: "2026-07-05T14:00:00Z" }] },
];

describe("BarCommissionsPage 计算提成请求体", () => {
  afterEach(() => {
    window.history.replaceState({}, "", "/admin/bar/commissions");
  });

  it("198-R3⑤：计算提成调 /bills/{账单}/commissions/calculate，请求体不含 include_only_table_sales", async () => {
    const post = vi.fn().mockResolvedValue({});
    const api = {
      get: vi.fn().mockResolvedValue(ORDERS),
      getPaged: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 10 }),
      post, put: vi.fn().mockResolvedValue({}), patch: vi.fn().mockResolvedValue({}), delete: vi.fn().mockResolvedValue({}),
    } as unknown as AdminApiClient;
    render(<BarCommissionsPage api={api} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
    await waitFor(() => expect((screen.getByTestId("bar-commission-select-bill-1") as HTMLInputElement).checked).toBe(true));
    fireEvent.click(screen.getByTestId("bar-commission-calculate"));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    expect(post.mock.calls[0]?.[0]).toBe("/api/v1/bar/bills/bill-1/commissions/calculate");
    expect(post.mock.calls[0]?.[1]).not.toHaveProperty("includeOnlyTableSales");
    expect(post.mock.calls[0]?.[1]).toEqual({});
  });

  // 第 1169 条（BSM:1071「一张账单的提成只计一次」；BSM:1080「不随拆单分散」）：1000 元拆出 400 元后，页面只点得到子单，原单 600 元那份没有入口。
  it("拆过的订单每张账单一行、各点各的；补足账单也列，作废的不列，订单数仍是 1", async () => {
    const orders: BarOrderRow[] = [{
      id: "ord-1", tableId: "T-1", salesStaffId: "staff_sales_1", totalAmountCent: 100000, status: "paid", createdAt: "2026-07-05T13:20:00Z",
      bills: [{ id: "bill-gap", status: "unpaid" }, { id: "bill-split", status: "paid" }, { id: "bill-void", status: "void" }, { id: "bill-1", status: "paid" }],
    }];
    const post = vi.fn().mockResolvedValue({});
    const setActionResult = vi.fn();
    const api = {
      get: vi.fn(async (url: string) => {
        if (url.includes("/analytics/metric-detail")) throw new Error("forbidden");
        return orders;
      }),
      post,
    } as unknown as AdminApiClient;
    render(<BarCommissionsPage api={api} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={setActionResult} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);

    const bills = ["bill-gap", "bill-split", "bill-1"];
    await waitFor(() => expect(screen.queryAllByTestId(/^bar-commission-row-/).map((row) => row.dataset.testid))
      .toEqual(bills.map((bill) => `bar-commission-row-${bill}`)));
    expect(screen.getByTestId("bar-commissions-kpi-orders").textContent).toBe("1");
    expect(screen.getByRole("columnheader", { name: "订单消费额" })).toBeTruthy();
    for (const [index, bill] of ["bill-split", "bill-1"].entries()) {
      fireEvent.click(screen.getByTestId(`bar-commission-select-${bill}`));
      await waitFor(() => expect((screen.getByTestId("bar-commission-calculate") as HTMLButtonElement).disabled).toBe(false));
      fireEvent.click(screen.getByTestId("bar-commission-calculate"));
      await waitFor(() => expect(post).toHaveBeenCalledTimes(index + 1));
      expect(post.mock.calls[index]?.[0]).toBe(`/api/v1/bar/bills/${bill}/commissions/calculate`);
      await waitFor(() => expect(setActionResult).toHaveBeenLastCalledWith(expect.objectContaining({ orderId: "ord-1", billId: bill })));
    }
  });
});
