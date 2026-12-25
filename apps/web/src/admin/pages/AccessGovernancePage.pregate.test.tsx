import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { AccessGovernancePage } from "./AccessGovernancePage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, AdminUser, EffectivePermissionsState } from "../types";

// 第十八批 EK 段第 684 条 684-R1（rules-decided 第 36 条：系统事先知道必被拒的，先变灰并写明该走哪条路；PGM:666 须审批权限授出前先审批；
// PGM:682 外审「只能查看、不能修改任何业务数据」；第十八批裁决 77 外审须先划数据时段）：装配角色、员工单独授予。
const USERS = [
  { id: "u-1", username: "张三", account_type: "staff", status: "active" },
  { id: "u-audit", username: "外审甲", account_type: "outsourced_vendor", status: "active" },
];
const ROLES = [
  { id: "role-daily", role_name: "财务查看", status: "active", permission_codes: ["finance.view"] },
  { id: "role-gated", role_name: "酒吧稽核", status: "active", permission_codes: ["bar.product.view", "finance.view"] },
  { id: "role-draft", role_name: "合同起草", status: "active", permission_codes: ["contract.draft.manage", "finance.view"] },
  { id: "role-cross", role_name: "区域督导", status: "active", permission_codes: ["finance.view"], viewable_project_ids: ["org_b"] },
  { id: "role-every", role_name: "集团督导", status: "active", permission_codes: ["finance.view"], view_all_projects: true },
  { id: "role_auditor_external", role_name: "外部审计", status: "active", permission_codes: ["finance.view"] },
  { id: "role_outsourced_vendor_admin", role_name: "外包机构管理员", status: "active", permission_codes: ["partner.subordinate.view", "partner.subordinate.manage"] },
];
const DICTIONARY = [
  { permission_code: "finance.view", permission_name: "查看财务", domain: "finance" },
  { permission_code: "bar.product.view", permission_name: "查看酒吧商品目录", domain: "bar", requires_approval: true },
  { permission_code: "contract.draft.manage", permission_name: "起草合同条款", domain: "contract" },
  { permission_code: "partner.subordinate.view", permission_name: "查看下属账号", domain: "partner" },
  { permission_code: "partner.subordinate.manage", permission_name: "管理下属账号", domain: "partner" },
];
const WINDOWS = [{ user_id: "u-audit", data_from: "2026-01-01", data_to: "2026-12-31", external_audit: true }];

const MASTER: AdminUser = { id: "usr_master_authority", username: "master-authority", accountType: "master_authority" };
const PLATFORM_ADMIN: AdminUser = { id: "u1", username: "admin", accountType: "platform_admin" };
const PROJECT_ADMIN: AdminUser = { id: "u-9", username: "项目管理员", accountType: "staff" };
const CODES = ["access.role.assign", "access.role.view", "access.user.view", "access.permission.view"];
const perms = (grants: string[]): EffectivePermissionsState => ({ status: "ready", value: { grants, denies: [], wildcard: false } });

function reply(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });
}
const raw = (data: unknown) => reply(200, { success: true, code: "OK", message: "success", data });
const list = (items: unknown[]) => raw({ items, page: 1, page_size: 50, total: items.length });

// 页面打开并等字典、时段读完；windows 传 null 表示外审时段接口失败。
async function open(user: AdminUser, grants: string[] = CODES, windows: unknown[] | null = WINDOWS) {
  const reads: string[] = [];
  const posts: string[] = [];
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if ((init?.method ?? "GET").toUpperCase() !== "GET") {
      posts.push(url);
      return Promise.resolve(reply(403, { success: false, code: "PERMISSION_DENIED", detail_code: "GRANT_REQUIRES_APPROVAL", message: "以下权限的授予需要审批" }));
    }
    reads.push(url);
    if (url.includes("audit-data-windows")) return Promise.resolve(windows ? list(windows) : reply(500, { success: false, code: "INTERNAL_ERROR", message: "系统繁忙" }));
    if (url.includes("access/permissions")) return Promise.resolve(list(DICTIONARY));
    if (url.includes("access/roles")) return Promise.resolve(list(ROLES));
    if (url.includes("access/users")) return Promise.resolve(list(USERS));
    return Promise.resolve(list([]));
  }));
  const props: AdminPageProps = { api: new AdminApi("test-token"), user, setActionResult: vi.fn(), setGlobalError: vi.fn(), effectivePermissions: perms(grants) };
  render(<AccessGovernancePage {...props} />);
  await waitFor(() => expect(screen.getByTestId("access-role-row-role-daily")).toBeTruthy());
  await waitFor(() => expect((screen.getByLabelText("装配角色") as HTMLSelectElement).value).toBe("role-daily"));
  return { props, posts, reads };
}

const button = (testId: string) => screen.getByTestId(testId) as HTMLButtonElement;
const assignHint = () => screen.queryByTestId("access-role-assign-hint")?.textContent ?? "";
const overrideHint = () => screen.queryByTestId("access-user-override-hint")?.textContent ?? "";
function pick(userId: string, roleId: string) {
  fireEvent.change(screen.getByLabelText("装配用户"), { target: { value: userId } });
  fireEvent.change(screen.getByLabelText("装配角色"), { target: { value: roleId } });
}
function fill(userId: string, codes: string, effect: "deny" | "grant") {
  fireEvent.change(screen.getByLabelText("覆盖用户"), { target: { value: userId } });
  fireEvent.change(screen.getByLabelText("覆盖权限码"), { target: { value: codes } });
  fireEvent.change(screen.getByLabelText("覆盖效果"), { target: { value: effect } });
}

describe("AccessGovernancePage 装配角色、员工单独授予预先变灰（684-R1）", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("含须审批权限的角色：平台管理员「装配角色」变灰，写中文权限名并指到『用户角色』申请，卸载不受影响；换成日常角色即可点", async () => {
    await open(PLATFORM_ADMIN);
    pick("u-1", "role-gated");
    await waitFor(() => expect(button("access-role-assign").disabled).toBe(true));
    expect(assignHint()).toContain("查看酒吧商品目录");
    expect(assignHint()).not.toContain("bar.product.view");
    expect(assignHint()).toContain("请到『② 高危授权审批』发起『用户角色』申请");
    expect(button("access-role-unassign").disabled).toBe(false);
    pick("u-1", "role-daily");
    await waitFor(() => expect(button("access-role-assign").disabled).toBe(false));
    expect(assignHint()).toBe("");
  });

  it("同一角色最高权限不变灰", async () => {
    const { reads } = await open(MASTER);
    await waitFor(() => expect(reads.some((url) => url.includes("access/permissions"))).toBe(true));
    pick("u-1", "role-gated");
    expect(button("access-role-assign").disabled).toBe(false);
    pick("u-1", "role-cross");
    expect(button("access-role-assign").disabled).toBe(false);
  });

  it.each(["role-cross", "role-every"])("勾了可查看项目的角色（%s）：项目管理员变灰并指到『用户角色』申请", async (roleId: string) => {
    await open(PROJECT_ADMIN);
    pick("u-1", roleId);
    await waitFor(() => expect(button("access-role-assign").disabled).toBe(true));
    expect(assignHint()).toContain("可查看项目");
    expect(assignHint()).toContain("请到『② 高危授权审批』发起『用户角色』申请");
  });

  it("勾了可查看项目的角色：平台管理员可点", async () => {
    await open(PLATFORM_ADMIN);
    pick("u-1", "role-cross");
    expect(button("access-role-assign").disabled).toBe(false);
    expect(assignHint()).toBe("");
  });

  it.each([PLATFORM_ADMIN, MASTER])("$username：外部审计角色给没划时段的账号变灰，写明先划时段；给划过的账号可点", async (user: AdminUser) => {
    await open(user);
    pick("u-1", "role_auditor_external");
    await waitFor(() => expect(button("access-role-assign").disabled).toBe(true));
    expect(assignHint()).toContain("外审账号须先在员工账号页『划定外审数据时段』");
    pick("u-audit", "role_auditor_external");
    await waitFor(() => expect(button("access-role-assign").disabled).toBe(false));
  });

  it.each([PLATFORM_ADMIN, MASTER])("$username：外审账号装含修改类权限的角色变灰，只列修改类的中文名；外包机构管理员、纯查看角色可点", async (user: AdminUser) => {
    await open(user);
    pick("u-audit", "role-draft");
    await waitFor(() => expect(button("access-role-assign").disabled).toBe(true));
    expect(assignHint()).toContain("外审账号只能查看");
    expect(assignHint()).toContain("起草合同条款");
    expect(assignHint()).not.toContain("查看财务");
    pick("u-audit", "role_outsourced_vendor_admin");
    await waitFor(() => expect(button("access-role-assign").disabled).toBe(false));
    pick("u-audit", "role-daily");
    expect(button("access-role-assign").disabled).toBe(false);
  });

  it("划过时段、现在不带外审标记的账号：含修改类权限的角色照常可点", async () => {
    await open(PLATFORM_ADMIN, CODES, [{ ...WINDOWS[0], external_audit: false }]);
    pick("u-audit", "role-draft");
    expect(button("access-role-assign").disabled).toBe(false);
  });

  it("员工单独授予：填须审批码变灰并指到『员工单独授予』申请；填日常码、或效果改成显式拒绝可点；最高权限不变灰", async () => {
    await open(PLATFORM_ADMIN);
    fill("u-1", "finance.view，bar.product.view", "grant");
    await waitFor(() => expect(button("access-user-override-set").disabled).toBe(true));
    expect(overrideHint()).toContain("查看酒吧商品目录");
    expect(overrideHint()).toContain("请到『② 高危授权审批』发起『员工单独授予』申请");
    expect(button("access-user-override-remove").disabled).toBe(false);
    fill("u-1", "bar.product.view", "deny");
    expect(button("access-user-override-set").disabled).toBe(false);
    expect(overrideHint()).toBe("");
    fill("u-1", "finance.view", "grant");
    expect(button("access-user-override-set").disabled).toBe(false);
    expect(screen.getByTestId("access-user-override-form").textContent).toContain("解除须审批权限的拒绝，非最高权限须走『解除员工显式拒绝』申请");
  });

  it("员工单独授予：最高权限授须审批码可点，给外审账号授修改类照样变灰", async () => {
    await open(MASTER);
    fill("u-1", "bar.product.view", "grant");
    expect(button("access-user-override-set").disabled).toBe(false);
    fill("u-audit", "contract.draft.manage", "grant");
    await waitFor(() => expect(button("access-user-override-set").disabled).toBe(true));
    expect(overrideHint()).toContain("外审账号只能查看");
    expect(overrideHint()).toContain("起草合同条款");
  });

  it("没有 access.permission.view：不读字典、不变灰，点了由后端拒绝、显示后端给的原因", async () => {
    const { props, posts, reads } = await open(PLATFORM_ADMIN, CODES.filter((code) => code !== "access.permission.view"));
    pick("u-1", "role-gated");
    expect(button("access-role-assign").disabled).toBe(false);
    fireEvent.click(button("access-role-assign"));
    await waitFor(() => expect(props.setGlobalError).toHaveBeenCalledWith("以下权限的授予需要审批"));
    expect(posts).toHaveLength(1);
    expect(reads.some((url) => url.includes("access/permissions"))).toBe(false);
  });

  it("外审时段没读到时不当作没划过：外部审计角色不变灰", async () => {
    await open(PLATFORM_ADMIN, CODES, null);
    pick("u-1", "role_auditor_external");
    expect(button("access-role-assign").disabled).toBe(false);
  });
});
