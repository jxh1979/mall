// 文件版本：V0.05
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { FinanceMerchantExpensePage } from "./FinanceMerchantExpensePage";
import { ActionResultView } from "../components/ActionResultView";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 第十八批 AC 段第 210 条 210-R1（BSM:1801「连接工资单月结，拿到这期的人工成本」）：人工成本自动挂接行的来源与挂接结果条数。
const ENTRIES = [
  { id: "mex_apy_pay_1", merchant_id: "merchant-1", period: "2026-10", expense_type: "labor", amount_cent: 100000, source: "auto_payroll",
    source_ref: "pay_1", note: "工资单月结人工成本（工资单 pay_1）", operator_user_id: "usr_admin", created_at: "2026-11-02T00:00:00Z" },
  // 第十八批 FY 段 511-R1（BSM:749「通路费由收款的一方承担」）：酒吧收款通路费自动挂接行。
  { id: "mex_arf_1", merchant_id: "merchant-1", period: "2026-10", expense_type: "other", amount_cent: 720, source: "auto_route_fee",
    source_ref: "ref_cfg_1", note: "收款通路费自动挂接：聚合支付费率 0.60%", operator_user_id: "usr_admin", created_at: "2026-11-02T00:00:00Z" },
  // 第 1112 条（BSM:1437「获赠券的成本由该卡座所属酒吧承担」）：停车抵免券月结成本自动挂接行。
  { id: "mex_apk_1", merchant_id: "merchant-1", period: "2026-10", expense_type: "other", amount_cent: 4000, source: "auto_parking",
    source_ref: "arap_pcc_1", note: "停车抵免券成本自动挂接（应收单 ARAP-PCC-1）", operator_user_id: "usr_admin", created_at: "2026-11-02T00:00:00Z" },
  { id: "mex_art_1", merchant_id: "merchant-1", period: "2026-10", expense_type: "rent", amount_cent: 500000, source: "auto_rent",
    source_ref: "arap_1", note: "租金", operator_user_id: "usr_admin", created_at: "2026-11-02T00:00:00Z" },
];

function text(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }), { status: 200 });
}

function renderPage(setActionResult: AdminPageProps["setActionResult"]) {
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if ((init?.method ?? "GET").toUpperCase() === "POST" && url.includes("/merchant-expenses/sync-auto")) {
      return Promise.resolve(text({ period: "2026-10", energy_inserted: 0, property_inserted: 0,
        rent_inserted: 0, payroll_inserted: 3, route_fee_inserted: 2, parking_inserted: 1, drift: [], locked_merchants: [] }));
    }
    if (url.includes("/merchant-expenses/period-locks") || url.includes("/merchant-expenses/summary")) return Promise.resolve(text([]));
    if (url.includes("/merchant-expenses/dispatch-costs")) return Promise.resolve(text([]));
    if (url.includes("/merchant-expenses")) return Promise.resolve(text({ items: ENTRIES, page: 1, page_size: 20, total: ENTRIES.length }));
    if (url.includes("/platform/merchants")) return Promise.resolve(text([{ id: "merchant-1", merchant_name: "商户甲", status: "active" }]));
    return Promise.resolve(text([]));
  }));
  const permissions: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
  render(<FinanceMerchantExpensePage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
    setActionResult={setActionResult} setGlobalError={vi.fn()} effectivePermissions={permissions} />);
}

describe("FinanceMerchantExpensePage 工资单月结人工成本挂接", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("来源列显示「自动·工资单月结」，自动挂接结果显示工资单月结人工成本挂接条数", async () => {
    const setActionResult = vi.fn();
    renderPage(setActionResult);
    await waitFor(() => expect(screen.getByTestId("merchant-expense-row-mex_apy_pay_1").textContent).toContain("自动·工资单月结"));
    await waitFor(() => expect(screen.getByTestId("merchant-expense-row-mex_apy_pay_1").textContent).toContain("商户甲"));
    await waitFor(() => expect(screen.queryByTestId("merchant-expense-dispatch-empty")?.textContent).toBe("没有派驻人员的非报酬费用"));

    fireEvent.click(screen.getByTestId("merchant-expense-sync-run"));
    await waitFor(() => expect(setActionResult).toHaveBeenCalled());
    render(<ActionResultView value={setActionResult.mock.calls.at(-1)?.[0]} />);
    expect(screen.getByTestId("admin-action-result").textContent).toContain("工资单月结人工成本已挂接：3");
  });

  it("来源列显示「自动·收款通路费」，自动挂接结果显示收款通路费行数", async () => {
    const setActionResult = vi.fn();
    renderPage(setActionResult);
    await waitFor(() => expect(screen.queryByTestId("merchant-expense-row-mex_arf_1")?.textContent).toContain("自动·收款通路费"));
    fireEvent.click(screen.getByTestId("merchant-expense-sync-run"));
    await waitFor(() => expect(setActionResult).toHaveBeenCalled());
    render(<ActionResultView value={setActionResult.mock.calls.at(-1)?.[0]} />);
    expect(screen.getByTestId("admin-action-result").textContent).toContain("收款通路费已挂接：2");
  });

  it("来源列显示「自动·停车抵免券成本」，自动挂接结果显示停车抵免券成本行数", async () => {
    const setActionResult = vi.fn();
    renderPage(setActionResult);
    await waitFor(() => expect(screen.queryByTestId("merchant-expense-row-mex_apk_1")?.textContent).toContain("自动·停车抵免券成本"));
    fireEvent.click(screen.getByTestId("merchant-expense-sync-run"));
    await waitFor(() => expect(setActionResult).toHaveBeenCalled());
    render(<ActionResultView value={setActionResult.mock.calls.at(-1)?.[0]} />);
    expect(screen.getByTestId("admin-action-result").textContent).toContain("停车抵免券成本已挂接：1");
  });

  // 1206-R2：合同不再写死物业费，自动挂接只收按单价出的物业费账单。
  it("自动挂接说明里物业费只有物业费账单一路", async () => {
    renderPage(vi.fn());
    await waitFor(() => expect(screen.getByTestId("finance-merchant-expense-page").textContent).toContain("能耗费应收、物业费账单、租金（"));
    expect(screen.getByTestId("finance-merchant-expense-page").textContent).not.toContain("合同计费物业费");
  });

  // 第十八批 FY 段 511-R7（BSM:1759）：手续费每 5 分钟由系统重算，冲销后会被补回来，所以不给入口；租金等照旧能冲。
  it("自动记的收款手续费没有红字冲销，租金行照有，页头说明手续费不能冲销", async () => {
    renderPage(vi.fn());
    await waitFor(() => expect(screen.queryByTestId("merchant-expense-reverse-open-mex_art_1")).not.toBeNull());
    expect(screen.queryByTestId("merchant-expense-reverse-open-mex_arf_1")).toBeNull();
    expect(screen.getByTestId("finance-merchant-expense-page").textContent).toContain("收款手续费由系统自动记，不能冲销");
  });
});
