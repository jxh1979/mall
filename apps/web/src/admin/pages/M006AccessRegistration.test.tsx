// 文件版本：V0.07
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, expect, it, vi } from "vitest";
import { AccessUsersPage } from "./AccessUsersPage";
import { StaffProfilesPage } from "./StaffProfilesPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps } from "../types";

afterEach(cleanup);
function props() {
  const api = new AdminApi("test-token");
  vi.spyOn(api, "get").mockResolvedValue([]);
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
  expect((screen.getByTestId("access-user-org") as HTMLInputElement).value).toBe("");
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
  fireEvent.click(screen.getByTestId("access-user-create"));
  await waitFor(() => expect(p.api.post).toHaveBeenCalledTimes(1));
  expect(p.api.post).toHaveBeenCalledWith("/api/v1/staff/registrations", expect.objectContaining({ name: "新员工", projectId: "prj-hq", phone: "13912345678" }));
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
