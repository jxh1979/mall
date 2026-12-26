import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { AccessGovernancePage } from "./AccessGovernancePage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, AdminUser, EffectivePermissionsState } from "../types";

// 第十八批 EK 段第 481 条 481-R7（BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」；rules-decided 第 3、36 条）：
// 访问治理工作台对最高权限本人写「提交即生效」、不显示最终审批人，待审中的减少也能直接去掉勾；其他人照旧。
const USERS = [{ id: "u-1", username: "staff_staff_0f8fad5b-d9cb-469f-a165-70867728950e", staff_name: "张三", account_type: "staff", status: "active" }];
const ROLES = [
  { id: "role-two", role_name: "区域财务督导", status: "active", permission_codes: ["access.user.view"], view_all_projects: false, viewable_project_ids: ["org_b", "be_city"] },
  { id: "role-reducing", role_name: "集团运营督导", status: "active", permission_codes: ["access.user.view"], view_all_projects: true, viewable_project_ids: [] },
  { id: "role-plain", role_name: "运营经理", status: "active", permission_codes: [] },
];
const MAPPINGS = [{ id: "prt-1", position_code: "ops_manager", staff_level_id: "lvl_m1_lower", role_id: "role-plain", template_id: "tpl-1", status: "active" }];
const PROJECT_OPTIONS = [
  { id: "org_a", name: "一号综合体", kind: "project" },
  { id: "org_b", name: "二号综合体", kind: "project" },
  { id: "be_city", name: "城南项目公司", kind: "project_company" },
];
const VIEWS: Record<string, unknown> = {
  "role-two": { role_id: "role-two", view_all_projects: false, viewable_project_ids: ["org_b", "be_city"], pending_removal_ids: ["be_city"], pending_reapprovals: [] },
  "role-reducing": { role_id: "role-reducing", view_all_projects: true, viewable_project_ids: [], pending_removal_ids: ["*"], pending_reapprovals: [] },
  "role-plain": { role_id: "role-plain", view_all_projects: false, viewable_project_ids: [], pending_removal_ids: [], pending_reapprovals: [] },
};
const MASTER: AdminUser = { id: "usr_master_authority", username: "master-authority", accountType: "master_authority" };
const PLATFORM_ADMIN: AdminUser = { id: "u1", username: "admin", accountType: "platform_admin" };
const ALL: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
const FIRST_PICK = "逐个勾选后，持有人只能查看被选中的项目；要继续看本人所在项目，请一并勾上。";
const FOLLOW_UP = "改动权限后，同岗原来待审批、被驳回的须审批权限会随之生效；只改名称不影响。";

function raw(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }), { status: 200, headers: { "content-type": "application/json" } });
}
const list = (items: unknown[]) => raw({ items, page: 1, page_size: 50, total: items.length });

type Sent = { url: string; body: Record<string, unknown> };

async function open(user: AdminUser) {
  const writes: Sent[] = [];
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if ((init?.method ?? "GET").toUpperCase() !== "GET") {
      writes.push({ url, body: JSON.parse(String(init?.body)) });
      // 最高权限本人：当场生效，不建复核单（481-R4、481-R5）；其他人：待审批。
      const outcome = user === MASTER ? { status: "applied", review_id: null } : { status: "pending", review_id: "review_1" };
      return Promise.resolve(raw({ id: "agr-1", ...outcome }));
    }
    const view = /access\/roles\/([^/]+)\/viewable-projects$/.exec(url);
    if (view) return Promise.resolve(raw(VIEWS[view[1]!]));
    if (url.includes("role-project-options")) return Promise.resolve(list(PROJECT_OPTIONS));
    if (url.includes("grant-requests/summary")) return Promise.resolve(raw({ position_recommendations: [], user_anomalies: [] }));
    if (url.includes("position-role-templates")) return Promise.resolve(list(MAPPINGS));
    if (url.includes("access/roles")) return Promise.resolve(list(ROLES));
    if (url.includes("access/users")) return Promise.resolve(list(USERS));
    return Promise.resolve(list([]));
  }));
  const props: AdminPageProps = { api: new AdminApi("test-token"), user, setActionResult: vi.fn(), setGlobalError: vi.fn(), effectivePermissions: ALL };
  render(<AccessGovernancePage {...props} />);
  await waitFor(() => expect(screen.getByTestId("access-role-row-role-plain")).toBeTruthy());
  return { props, writes };
}

const box = (testId: string) => screen.getByTestId(testId) as HTMLInputElement;
async function openRole(roleId: string) {
  fireEvent.click(screen.getByTestId(`access-role-projects-edit-${roleId}`));
  await waitFor(() => expect(screen.getByTestId("access-role-edit-guided")).toBeTruthy());
}

describe("AccessGovernancePage 最高权限本人直接生效（481-R7）", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("改所属范围：不显示最终审批人，按钮写提交即生效；返回已生效时提示写已生效、不提复核单", async () => {
    const { props, writes } = await open(MASTER);
    await waitFor(() => expect(screen.getByTestId("access-user-scope-change").textContent).toBe("提交范围变更（最高权限本人提交即生效）"));
    expect(screen.queryByTestId("access-user-scope-final-approver")).toBeNull();
    expect(screen.getByTestId("access-user-scope-boundary").textContent).toContain("（最高权限本人提交的即时生效）");
    fireEvent.change(screen.getByTestId("access-user-scope-merchant"), { target: { value: "merchant_b" } });
    fireEvent.change(screen.getByTestId("access-user-scope-reason"), { target: { value: "调往乙商户" } });
    fireEvent.click(screen.getByTestId("access-user-scope-change"));
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalledWith("已提交用户 张三（…7728950e） 的范围变更：旧派生权限已失效，新范围已生效"));
    expect(writes[0]!.body).not.toHaveProperty("final_approver_id");
  });

  it("发起授权申请：说明与按钮写提交即生效，填写页与确认页都没有最终审批人；提示写已生效", async () => {
    const { props, writes } = await open(MASTER);
    fireEvent.click(screen.getByTestId("access-grant-request-create-open"));
    await waitFor(() => expect(screen.getByTestId("access-grant-request-guided").textContent).toContain("都走审批流（最高权限本人提交的即时生效）。"));
    expect(screen.queryByLabelText("最终审批人")).toBeNull();
    fireEvent.change(screen.getByLabelText("过期时间"), { target: { value: "2026-12-31T18:00" } });
    fireEvent.click(screen.getByTestId("access-grant-request-guided-next"));
    expect(screen.getByTestId("access-grant-request-guided-summary").textContent).not.toContain("最终审批人");
    const submit = screen.getByTestId("access-grant-request-create");
    expect(submit.textContent).toBe("发起申请（最高权限本人提交即生效）");
    fireEvent.click(submit);
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalledWith("授权申请已提交：agr-1（已生效）"));
    expect(writes[0]!.body).not.toHaveProperty("final_approver_id");
  });

  it("改可查看项目：别人提交的减少还在待审也能直接去掉勾，没有最终审批人，提示写当场生效", async () => {
    const { props, writes } = await open(MASTER);
    await openRole("role-two");
    await waitFor(() => expect(box("access-role-edit-project-be_city").disabled).toBe(false));
    fireEvent.click(box("access-role-edit-project-be_city"));
    fireEvent.click(box("access-role-edit-project-org_a"));
    expect(screen.queryByTestId("access-role-edit-final-approver")).toBeNull();
    fireEvent.click(screen.getByTestId("access-role-edit-guided-next"));
    const summary = screen.getByTestId("access-role-edit-guided-summary").textContent ?? "";
    expect(summary).toContain("减少（当场生效）城南项目公司");
    expect(summary).not.toContain("最终审批人");
    fireEvent.click(screen.getByTestId("access-role-edit-save"));
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalledWith("已增加 1 个可查看项目：当场生效。已减少 1 个可查看项目：当场生效。"));
    expect(writes[0]!.body.remove_viewable_project_ids).toEqual(["be_city"]);
  });

  it("去掉「可以查看全部项目」的减少还在待审：最高权限也能直接去掉，提示写当场生效", async () => {
    const { props } = await open(MASTER);
    await openRole("role-reducing");
    await waitFor(() => expect(box("access-role-edit-view-all").disabled).toBe(false));
    fireEvent.click(box("access-role-edit-view-all"));
    fireEvent.click(screen.getByTestId("access-role-edit-guided-next"));
    fireEvent.click(screen.getByTestId("access-role-edit-save"));
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalledWith("已去掉“可以查看全部项目”：当场生效。"));
  });

  it("勾上「可以查看全部项目」：提示写当场生效", async () => {
    const { props } = await open(MASTER);
    await openRole("role-plain");
    fireEvent.click(box("access-role-edit-view-all"));
    fireEvent.click(screen.getByTestId("access-role-edit-guided-next"));
    fireEvent.click(screen.getByTestId("access-role-edit-save"));
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalledWith("已勾选“可以查看全部项目”：当场生效。"));
  });

  it.each([MASTER, PLATFORM_ADMIN])("$username：原来一条没勾的角色第一次勾项目，先写明持有人只能看勾中的项目；勾全部、或原来就有勾选的不写", async (user: AdminUser) => {
    await open(user);
    await openRole("role-plain");
    fireEvent.click(screen.getByTestId("access-role-edit-projects-toggle"));
    expect(screen.queryByText(FIRST_PICK)).toBeNull();
    fireEvent.click(box("access-role-edit-project-org_a"));
    await waitFor(() => expect(screen.queryByText(FIRST_PICK)).not.toBeNull());
    fireEvent.click(box("access-role-edit-view-all"));
    expect(screen.queryByText(FIRST_PICK)).toBeNull();
    fireEvent.click(screen.getByTestId("access-role-edit-guided-cancel"));
    await openRole("role-two");
    fireEvent.click(box("access-role-edit-project-org_a"));
    expect(screen.queryByText(FIRST_PICK)).toBeNull();
  });

  it("编辑岗位映射：先写明同岗待审、被驳回的须审批权限会随之生效；新增映射不写", async () => {
    await open(MASTER);
    fireEvent.click(screen.getByTestId("access-position-role-template-select-prt-1"));
    await waitFor(() => expect(screen.queryByText(FOLLOW_UP)).not.toBeNull());
    fireEvent.click(screen.getByTestId("access-position-role-template-guided-cancel"));
    fireEvent.click(screen.getByTestId("access-position-role-template-create-open"));
    expect(screen.getByTestId("access-position-role-template-guided")).toBeTruthy();
    expect(screen.queryByText(FOLLOW_UP)).toBeNull();
  });

  it("平台管理员照旧：待审减少的勾选框禁用、最终审批人仍在、按钮写先审批、编辑映射没有那句说明", async () => {
    const { props } = await open(PLATFORM_ADMIN);
    await waitFor(() => expect(screen.getByTestId("access-user-scope-change").textContent).toBe("提交范围变更（先审批后生效）"));
    expect(screen.getByTestId("access-user-scope-final-approver")).toBeTruthy();
    fireEvent.click(screen.getByTestId("access-grant-request-create-open"));
    expect(screen.getByLabelText("最终审批人")).toBeTruthy();
    fireEvent.click(screen.getByTestId("access-grant-request-guided-cancel"));
    fireEvent.click(screen.getByTestId("access-position-role-template-select-prt-1"));
    expect(screen.queryByText(FOLLOW_UP)).toBeNull();
    fireEvent.click(screen.getByTestId("access-position-role-template-guided-cancel"));
    await openRole("role-two");
    expect(box("access-role-edit-project-be_city").disabled).toBe(true);
    fireEvent.click(box("access-role-edit-project-org_b"));
    fireEvent.change(screen.getByTestId("access-role-edit-final-approver"), { target: { value: "u-1" } });
    fireEvent.click(screen.getByTestId("access-role-edit-guided-next"));
    expect(screen.getByTestId("access-role-edit-guided-summary").textContent).toContain("减少（须审批）二号综合体主线最终审批人张三（…7728950e）");
    fireEvent.click(screen.getByTestId("access-role-edit-save"));
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalledWith("减少的 1 个可查看项目已提交审批：审批通过后才生效，审批期间持有人仍能查看。"));
  });
});
