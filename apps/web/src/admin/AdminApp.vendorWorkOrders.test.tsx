// 文件版本：V0.01
import { render, screen, waitFor } from "@testing-library/react";
import { afterEach, expect, it, vi } from "vitest";
import AdminApp from "./AdminApp";

// 第十八批 EP 段第 664 条 664-R3：外包工单页持物业工单查看码或商户工单外包处理码任一即可进入（PGM:681「能做什么由管理员分配」）；仍只对外包账号出现。
afterEach(() => {
  vi.unstubAllGlobals();
  window.localStorage.clear();
  window.history.replaceState({}, "", "/");
});

function open(accountType: string, grants: string[]) {
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL) => {
    const data = String(input).endsWith("/access/effective-permissions") ? { grants, denies: [], wildcard: false }
      : { items: [], page: 1, page_size: 20, total: 0 };
    return new Response(JSON.stringify({ success: true, code: "OK", data }), { headers: { "Content-Type": "application/json" } });
  }));
  window.localStorage.setItem("admin.session.v1", JSON.stringify({ user: { id: "vnd", username: "维保账号", accountType }, sessionId: "vendor-session" }));
  window.history.replaceState({}, "", "/admin/vendor/work-orders");
  render(<AdminApp />);
}

it.each([["merchant.service_work_order.process_assigned"], ["facility.work_order.view_assigned"]])("外包账号只持%s，菜单与页面都能进", async (permission) => {
  open("outsourced_vendor", [permission]);
  await waitFor(() => expect(screen.queryByTestId("vendor-work-orders-page")).not.toBeNull());
  expect(screen.queryByTestId("admin-nav-ADM-VND-001")).not.toBeNull();
});

it("普通员工即便持新码也看不到外包工单页", async () => {
  open("staff", ["merchant.service_work_order.process_assigned"]);
  await waitFor(() => expect(screen.queryByTestId("admin-logout")).not.toBeNull());
  expect(screen.queryByTestId("vendor-work-orders-page")).toBeNull();
  expect(screen.queryByTestId("admin-nav-ADM-VND-001")).toBeNull();
});
