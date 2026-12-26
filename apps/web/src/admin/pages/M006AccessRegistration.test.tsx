// 文件版本：V0.08
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, expect, it, vi } from "vitest";
import { AccessUsersPage } from "./AccessUsersPage";
import { StaffProfilesPage } from "./StaffProfilesPage";
import { AdminApi } from "../client/adminClient";
import { apiErrorFromResponse } from "../../shared/apiError";
import type { AdminPageProps } from "../types";

afterEach(cleanup);
const LISTS: Record<string, unknown[]> = {
  "/api/v1/platform/projects": [{ id: "prj-hq", name: "一号综合体" }],
  "/api/v1/platform/merchants": [{ id: "m-1", merchantName: "甲店" }],
};
const optionTexts = (testId: string) => Array.from((screen.getByTestId(testId) as HTMLSelectElement).options).map((option) => option.text);
function props() {
  const api = new AdminApi("test-token");
  vi.spyOn(api, "get").mockImplementation(((path: string) => Promise.resolve(LISTS[path] ?? [])) as AdminApi["get"]);
  vi.spyOn(api, "post").mockResolvedValue({ id: "created", registrationStatus: "submitted" });
  return { api, user: { id: "company", username: "公司审批人", accountType: "platform_admin" },
    setActionResult: vi.fn(), setGlobalError: vi.fn(),
    effectivePermissions: { status: "ready", value: { wildcard: true, grants: [], denies: [] } },
  } as AdminPageProps;
}
it("M006-011 员工引导表单提交注册申请，不发密码或预先赋权，也不发写死备注（198-R5）", async () => {
  const p = props();
  render(<AccessUsersPage {...p} />);
  await waitFor(() => expect(screen.getByTestId("access-user-create-open")).toBeTruthy());
  fireEvent.click(screen.getByTestId("access-user-create-open"));
  fireEvent.change(screen.getByTestId("access-user-name"), { target: { value: "新员工" } });
  await screen.findByTestId("access-user-org");
  // 第十八批 AP 段第 229 条 229-R10⑥（PGM:899）：所属组织不预填 org-1，人填。
  expect((screen.getByTestId("access-user-org") as HTMLSelectElement).value).toBe("");
  // 综合体、商户都按名称选；员工注册必须挂商户，没有「不绑定」这一项。
  await waitFor(() => expect(optionTexts("access-user-org")).toEqual(["请选择综合体", "一号综合体"]));
  expect(optionTexts("access-user-merchant")).toEqual(["请选择商户", "甲店"]);
  expect(screen.queryByText("公司员工请在自己手机的员工 App 里点『公司员工自助注册』")).not.toBeNull();
  fireEvent.change(screen.getByTestId("access-user-org"), { target: { value: "prj-hq" } });
  expect(screen.queryByTestId("access-user-consent")).toBeNull();
  expect(screen.queryByTestId("access-user-evidence")).toBeNull();
  // 第十八批 FJ 段第 852 条：员工用手机号登录，注册申请须带手机号。
  await waitFor(() => expect(screen.queryByTestId("access-user-phone")).not.toBeNull());
  fireEvent.change(screen.getByTestId("access-user-phone"), { target: { value: "1391234" } });
  fireEvent.click(screen.getByTestId("access-user-flow-next"));
  expect(screen.getByTestId("access-user-flow-error").textContent).toContain("11 位手机号");
  fireEvent.change(screen.getByTestId("access-user-phone"), { target: { value: "13912345678" } });
  fireEvent.click(screen.getByTestId("access-user-flow-next"));
  expect(screen.getByTestId("access-user-flow-error").textContent).toContain("请选择所属商户");
  fireEvent.change(screen.getByTestId("access-user-merchant"), { target: { value: "m-1" } });
  fireEvent.click(screen.getByTestId("access-user-flow-next"));
  fireEvent.click(screen.getByTestId("access-user-create"));
  await waitFor(() => expect(p.api.post).toHaveBeenCalledTimes(1));
  expect(p.api.post).toHaveBeenCalledWith("/api/v1/staff/registrations", expect.objectContaining({ name: "新员工", projectId: "prj-hq", merchantId: "m-1", phone: "13912345678" }));
  expect(vi.mocked(p.api.post).mock.calls[0]?.[1]).not.toHaveProperty("password");
  expect(vi.mocked(p.api.post).mock.calls[0]?.[1]).not.toHaveProperty("operatorNote");
});

it("第 229 条 229-R10⑥：所属组织为空点下一步被拦，不发注册申请", async () => {
  const p = props();
  render(<AccessUsersPage {...p} />);
  await waitFor(() => expect(screen.getByTestId("access-user-create-open")).toBeTruthy());
  fireEvent.click(screen.getByTestId("access-user-create-open"));
  fireEvent.change(screen.getByTestId("access-user-name"), { target: { value: "新员工" } });
  fireEvent.change(screen.getByTestId("access-user-phone"), { target: { value: "13912345678" } });
  await screen.findByTestId("access-user-org");
  fireEvent.click(screen.getByTestId("access-user-flow-next"));
  expect(screen.getByTestId("access-user-flow-error").textContent).toContain("所属组织不能为空");
  expect(p.api.post).not.toHaveBeenCalled();
});
it("M006-025 外部协作账号不收集无用途的手机号（手机号只供员工登录）", async () => {
  render(<AccessUsersPage {...props()} />);
  await waitFor(() => expect(screen.getByTestId("access-user-create-open")).toBeTruthy());
  fireEvent.click(screen.getByTestId("access-user-create-open"));
  fireEvent.change(screen.getByTestId("access-user-account-type"), { target: { value: "outsourced_vendor" } });
  expect(screen.queryByTestId("access-user-phone")).toBeNull();
});
it("外部协作账号：归属可选平台公司、可以不选商户；改回员工注册时平台公司不留着", async () => {
  render(<AccessUsersPage {...props()} />);
  await waitFor(() => expect(screen.getByTestId("access-user-create-open")).toBeTruthy());
  fireEvent.click(screen.getByTestId("access-user-create-open"));
  fireEvent.change(screen.getByTestId("access-user-account-type"), { target: { value: "outsourced_vendor" } });
  await waitFor(() => expect(optionTexts("access-user-org")).toEqual(["请选择综合体", "一号综合体", "平台公司"]));
  expect(optionTexts("access-user-merchant")).toEqual(["不绑定 / 平台账号", "甲店"]);
  fireEvent.change(screen.getByTestId("access-user-org"), { target: { value: "platform-company" } });
  expect((screen.getByTestId("access-user-org") as HTMLSelectElement).value).toBe("platform-company");
  fireEvent.change(screen.getByTestId("access-user-account-type"), { target: { value: "staff" } });
  expect((screen.getByTestId("access-user-org") as HTMLSelectElement).value).toBe("");
});
it.each([
  ["读得到公司名称", [{ id: "be_city_company", entityName: "城市项目公司" }], "城市项目公司"],
  ["读不到公司名称", [], "本人所属组织"],
])("归属是公司的员工（%s）：综合体清单里没有本人公司，外部协作账号仍能选它提交；员工注册不给选并写明没有可选的综合体", async (_, entities, name) => {
  const p = props();
  p.user = { ...p.user, accountType: "staff", organizationId: "be_city_company" };
  vi.mocked(p.api.get).mockImplementation(((path: string) => Promise.resolve(path === "/api/v1/platform/business-entities" ? entities : [])) as AdminApi["get"]);
  vi.mocked(p.api.post).mockResolvedValue({ id: "usr_new", username: "vendor-a", accountType: "outsourced_vendor" });
  render(<AccessUsersPage {...p} />);
  await waitFor(() => expect(screen.getByTestId("access-user-create-open")).toBeTruthy());
  fireEvent.click(screen.getByTestId("access-user-create-open"));
  await waitFor(() => expect(screen.queryByTestId("access-user-org-notice")?.textContent).toBe("没有可选的综合体"));
  expect(optionTexts("access-user-org")).toEqual(["请选择综合体"]);
  const type = (value: string) => fireEvent.change(screen.getByTestId("access-user-account-type"), { target: { value } });
  type("outsourced_vendor");
  expect(optionTexts("access-user-org")).toEqual(["请选择综合体", name, "平台公司"]);
  fireEvent.change(screen.getByTestId("access-user-org"), { target: { value: "be_city_company" } });
  type("staff");
  type("outsourced_vendor");
  expect((screen.getByTestId("access-user-org") as HTMLSelectElement).value).toBe(""); // 改回员工注册时不留着
  fireEvent.change(screen.getByTestId("access-user-org"), { target: { value: "be_city_company" } });
  fireEvent.change(screen.getByTestId("access-user-name"), { target: { value: "vendor-a" } });
  fireEvent.change(screen.getByTestId("access-user-password"), { target: { value: "initial-password" } });
  fireEvent.click(screen.getByTestId("access-user-flow-next"));
  expect(document.body.textContent).toContain(`所属组织${name}`);
  fireEvent.click(screen.getByTestId("access-user-create"));
  await waitFor(() => expect(p.api.post).toHaveBeenCalledWith("/api/v1/access/users", expect.objectContaining({ accountType: "outsourced_vendor", organizationId: "be_city_company" })));
  await waitFor(() => expect(p.setActionResult).toHaveBeenCalledWith(expect.stringContaining("创建员工：vendor-a")));
});
it("综合体、商户清单没有权限看：写明原因，仍能选本人所属组织和本店提交", async () => {
  const p = props();
  p.user = { ...p.user, accountType: "staff", organizationId: "prj-own", merchantId: "m-own" };
  vi.mocked(p.api.get).mockImplementation(((path: string) => path.startsWith("/api/v1/platform/")
    ? Promise.reject(apiErrorFromResponse(path, 403, JSON.stringify({ success: false, code: "FORBIDDEN", message: "无权限" })))
    : Promise.resolve([])) as AdminApi["get"]);
  render(<AccessUsersPage {...p} />);
  await waitFor(() => expect(screen.getByTestId("access-user-create-open")).toBeTruthy());
  fireEvent.click(screen.getByTestId("access-user-create-open"));
  await waitFor(() => expect(screen.queryByTestId("access-user-org-notice")?.textContent).toBe("综合体清单：当前账号无权查看该数据"));
  expect(screen.queryByTestId("access-user-merchant-notice")?.textContent).toBe("商户清单：当前账号无权查看该数据");
  expect(optionTexts("access-user-org")).toEqual(["请选择综合体", "本人所属组织"]);
  expect(optionTexts("access-user-merchant")).toEqual(["请选择商户", "本店"]);
  fireEvent.change(screen.getByTestId("access-user-name"), { target: { value: "新员工" } });
  fireEvent.change(screen.getByTestId("access-user-phone"), { target: { value: "13912345678" } });
  fireEvent.change(screen.getByTestId("access-user-org"), { target: { value: "prj-own" } });
  fireEvent.change(screen.getByTestId("access-user-merchant"), { target: { value: "m-own" } });
  fireEvent.click(screen.getByTestId("access-user-flow-next"));
  fireEvent.click(screen.getByTestId("access-user-create"));
  await waitFor(() => expect(p.api.post).toHaveBeenCalledWith("/api/v1/staff/registrations", expect.objectContaining({ projectId: "prj-own", merchantId: "m-own" })));
});
it("M006-011 员工档案审批使用现有注册复核端点", async () => {
  const p = props();
  vi.mocked(p.api.get).mockResolvedValue([{ id: "registration", name: "新员工", phone: "139****5678", registrationStatus: "submitted", status: "active" }]);
  render(<StaffProfilesPage {...p} />);
  await waitFor(() => expect(screen.getByTestId("staff-registration-approve-registration")).toBeTruthy());
  fireEvent.change(screen.getByTestId("staff-registration-password"), { target: { value: "initial-password" } });
  fireEvent.click(screen.getByTestId("staff-registration-approve-registration"));
  await waitFor(() => expect(p.api.post).toHaveBeenCalledWith("/api/v1/staff/registrations/registration/review",
    expect.objectContaining({ decision: "approve", initialPassword: "initial-password" })));
  // 第十八批 FJ 段第 852 条：批准后提示员工用哪个手机号登录（脱敏）。
  await waitFor(() => expect(p.setActionResult).toHaveBeenCalledWith(expect.objectContaining({ 登录手机号: "139****5678" })));
});
