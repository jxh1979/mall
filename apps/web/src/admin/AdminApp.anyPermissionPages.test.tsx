// 文件版本：V0.01
import { render, screen, waitFor } from "@testing-library/react";
import { afterEach, expect, it, vi } from "vitest";
import AdminApp from "./AdminApp";

// 第十八批 GZ 段 1293-R1：店经理只有排班权限要能进请假页批请假（BSM:1480、ENUM:281），保安只有登记人工放行权限要能进停车场工作台（BSM:1439）；
// 都没有的仍进不去。
afterEach(() => {
  vi.unstubAllGlobals();
  window.localStorage.clear();
  window.history.replaceState({}, "", "/");
});

function open(path: string, grants: string[], user: Record<string, unknown> = {}) {
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL) => {
    const data = String(input).endsWith("/access/effective-permissions") ? { grants, denies: [], wildcard: false }
      : { items: [], page: 1, page_size: 20, total: 0 };
    return new Response(JSON.stringify({ success: true, code: "OK", data }), { headers: { "Content-Type": "application/json" } });
  }));
  window.localStorage.setItem("admin.session.v1", JSON.stringify({ user: { id: "stf", username: "值班员工", accountType: "staff", organizationId: "proj-1", ...user }, sessionId: "any-permission-session" }));
  window.history.replaceState({}, "", path);
  render(<AdminApp />);
}

// 没有权限的菜单项照旧列出、点不动。
const enabled = (nav: string) => (screen.queryByTestId(nav) as HTMLButtonElement | null)?.disabled === false;

const LEAVE = "/admin/staff/payroll";
const PARKING = "/admin/parking/workbench";

it.each([
  ["排班", LEAVE, "staff.shift.manage", "staff-payroll-page", "admin-nav-ADM-STF-002"],
  ["薪资", LEAVE, "staff.payroll.manage", "staff-payroll-page", "admin-nav-ADM-STF-002"],
  ["登记人工放行", PARKING, "parking.release.record", "parking-workbench-page", "admin-nav-ADM-PARK-001"],
])("只有%s权限，菜单和页面都能进", async (_name, path, permission, page, nav) => {
  open(path, [permission]);
  // 页面按需加载，头一次载入比默认的 1 秒久。
  await waitFor(() => expect(screen.queryByTestId(page)).not.toBeNull(), { timeout: 5000 });
  expect(enabled(nav)).toBe(true);
});

it.each([[LEAVE, "staff-payroll-page", "admin-nav-ADM-STF-002"], [PARKING, "parking-workbench-page", "admin-nav-ADM-PARK-001"]])("都没有权限的进不去 %s", async (path, page, nav) => {
  open(path, ["staff.profile.view"]);
  await waitFor(() => expect(enabled("admin-nav-ADM-STF-004")).toBe(true));
  expect(screen.queryByTestId(page)).toBeNull();
  expect(enabled(nav)).toBe(false);
});

it("商户账号只有登记员工车牌的权限：用商户专区的员工车辆页，不多出停车场工作台", async () => {
  open(PARKING, ["parking.vehicle.manage"], { merchantId: "m-1" });
  await waitFor(() => expect(enabled("admin-nav-ADM-MER-009")).toBe(true));
  expect(screen.queryByTestId("parking-workbench-page")).toBeNull();
  expect(enabled("admin-nav-ADM-PARK-001")).toBe(false);
});
