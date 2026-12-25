import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { StaffPayrollLeavePage } from "./StaffPayrollLeavePage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

const PAYROLL = [{ user_id: "u-9", base_salary_cent: 800000, net_pay_cent: 760000 }];

function dataEnvelope(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }), { status: 200, headers: { "content-type": "application/json" } });
}
function listEnvelope(items: unknown[]): Response {
  return dataEnvelope({ items, page: 1, page_size: 50, total: items.length });
}
function forbidden(): Response {
  return new Response(JSON.stringify({ success: false, code: "FORBIDDEN", message: "forbidden", request_id: "req-403" }), { status: 403, headers: { "content-type": "application/json" } });
}

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

describe("StaffPayrollLeavePage 副资源降级（副资源加载健壮性批）", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("待审请假接口 403 → 当月薪资明细主表照常渲染，请假区块降级提示，整页不报错", async () => {
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes("/staff/leaves")) return Promise.resolve(forbidden());
      if (url.includes("/staff/payroll")) return Promise.resolve(listEnvelope(PAYROLL));
      return Promise.resolve(listEnvelope([]));
    }));
    const setGlobalError = vi.fn();
    const props: AdminPageProps = { api: new AdminApi("test-token"), user: { id: "u1", username: "admin", accountType: "platform_admin" }, setActionResult: vi.fn(), setGlobalError, effectivePermissions: ADMIN_PERMS };
    render(<StaffPayrollLeavePage {...props} />);

    await waitFor(() => expect(screen.getByTestId("leave-degraded")).toBeTruthy());
    expect(screen.getByTestId("payroll-table")).toBeTruthy();
    expect(screen.queryByTestId("leave-table")).toBeNull();
    expect(screen.queryByTestId("admin-error")).toBeNull();
    expect(setGlobalError).not.toHaveBeenCalledWith(expect.any(String));
  });

  it("请假状态 revoked 显示「已销假」，不直出英文原值", async () => {
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL) => {
      const url = String(input);
      // 页面同时拉 pending 与 revoke_requested 两段列表：只在 pending 段返回该行，免得同一单重复出现。
      if (url.includes("/staff/leaves")) return Promise.resolve(listEnvelope(url.includes("status=pending") ? [{ id: "lv_revoked", user_id: "u-9", leave_type: "personal", start_date: "2099-09-10", end_date: "2099-09-11", reason: "事假", status: "revoked", review_note: "准" }] : []));
      if (url.includes("/staff/payroll")) return Promise.resolve(listEnvelope(PAYROLL));
      return Promise.resolve(listEnvelope([]));
    }));
    const props: AdminPageProps = { api: new AdminApi("test-token"), user: { id: "u1", username: "admin", accountType: "platform_admin" }, setActionResult: vi.fn(), setGlobalError: vi.fn(), effectivePermissions: ADMIN_PERMS };
    render(<StaffPayrollLeavePage {...props} />);

    const row = await screen.findByTestId("leave-row-lv_revoked");
    expect(row.textContent).toContain("已销假");
    expect(row.textContent).not.toContain("revoked");
  });

  // 第十八批 GZ 段 1293-R1（BSM:1480、ENUM:281 请假、销假由主管批）：店经理只有排班权限，能批请假和销假；薪资区不显示，也不发薪资、提成请求。
  it("只有排班权限：能批请假和销假，没有薪资区，也没有发薪资请求", async () => {
    const fetchMock = vi.fn().mockImplementation((input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes("/staff/leaves?status=pending")) return Promise.resolve(listEnvelope([{ id: "lv_1", user_id: "u-9", leave_type: "personal", start_date: "2026-11-10", end_date: "2026-11-11", reason: "家中有事", status: "pending" }]));
      if (url.includes("/staff/leaves?status=revoke_requested")) return Promise.resolve(listEnvelope([{ id: "lv_2", user_id: "u-9", leave_type: "annual", start_date: "2026-11-12", end_date: "2026-11-12", status: "revoke_requested", revoke_request_reason: "行程取消" }]));
      if (url.includes("/shift-staff-options")) return Promise.resolve(dataEnvelope([{ user_id: "u-9", name: "店员甲" }]));
      if (url.includes("/staff/payroll") || url.includes("commission-settlements")) return Promise.resolve(forbidden());
      return Promise.resolve(listEnvelope([]));
    });
    vi.stubGlobal("fetch", fetchMock);
    const setGlobalError = vi.fn();
    const props: AdminPageProps = { api: new AdminApi("test-token"), user: { id: "mgr", username: "店经理", accountType: "staff" }, setActionResult: vi.fn(), setGlobalError,
      effectivePermissions: { status: "ready", value: { grants: ["staff.shift.manage"], denies: [], wildcard: false } } };
    render(<StaffPayrollLeavePage {...props} />);

    await waitFor(() => expect(screen.queryByTestId("leave-row-lv_1")?.textContent ?? "").toContain("店员甲"));
    expect(screen.queryByTestId("staff-leave-kpi-pending")).not.toBeNull();
    for (const id of ["payroll-table", "commission-settlement-table", "payroll-commission-close", "payroll-month", "payroll-adj-editor", "payroll-appeal-editor",
      "payroll-approved-basis", "staff-payroll-kpi-total", "staff-payroll-kpi-count"]) expect(screen.queryByTestId(id), id).toBeNull();
    fireEvent.click(screen.getByTestId("leave-actions-lv_1"));
    await waitFor(() => expect(screen.queryByTestId("leave-approve-lv_1")).not.toBeNull());
    fireEvent.click(screen.getByTestId("leave-approve-lv_1"));
    await waitFor(() => expect(fetchMock.mock.calls.some(([url, init]) => String(url).endsWith("/staff/leaves/lv_1/review") && init?.method === "POST")).toBe(true));
    // 批完会重读清单：等重读回来再点下一张，免得菜单刚打开就随表格重画没了。
    await waitFor(() => expect(fetchMock.mock.calls.filter(([url]) => String(url).includes("status=revoke_requested")).length).toBeGreaterThan(1));
    await waitFor(() => expect(screen.queryByTestId("leave-actions-lv_2")).not.toBeNull());
    fireEvent.click(screen.getByTestId("leave-actions-lv_2"));
    await waitFor(() => expect(screen.queryByTestId("leave-revoke-approve-lv_2")).not.toBeNull());
    fireEvent.click(screen.getByTestId("leave-revoke-approve-lv_2"));
    await waitFor(() => expect(fetchMock.mock.calls.some(([url, init]) => String(url).endsWith("/staff/leaves/lv_2/revoke") && init?.method === "POST")).toBe(true));
    expect(fetchMock.mock.calls.map(([url]) => String(url)).filter((url) => /staff\/payroll|commission-settlements|staff\.payroll_/.test(url))).toEqual([]);
    expect(setGlobalError).not.toHaveBeenCalledWith(expect.any(String));
  });
});
