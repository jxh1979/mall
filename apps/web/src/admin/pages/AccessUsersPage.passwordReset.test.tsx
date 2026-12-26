// 文件版本：V0.02
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { AccessUsersPage } from "./AccessUsersPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps } from "../types";

// 第十八批 FJ 段第 852 条：员工忘了密码，持 access.user.manage 的人在员工账号页重置。
const USERS = [
  { id: "u-1", username: "cashier-a", staff_name: "收银员甲", account_type: "staff", status: "active", organization_id: "org-1" },
  { id: "usr_master_authority", username: "master-authority", account_type: "master_authority", status: "active", organization_id: "org-1" },
];

describe("AccessUsersPage 重置密码", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("点行内「重置密码」：不足 8 位先拦下；提交后提示已重置且不打开详情；最高权限那行没有入口", async () => {
    const resets: Array<{ url: string; body: Record<string, unknown> }> = [];
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (init?.method === "POST") resets.push({ url, body: JSON.parse(String(init.body)) as Record<string, unknown> });
      const data = init?.method === "POST" ? null : { items: url.endsWith("/access/users") ? USERS : [], page: 1, page_size: 50, total: 0 };
      return new Response(JSON.stringify({ success: true, code: "OK", data }), { status: 200, headers: { "content-type": "application/json" } });
    }));
    const props: AdminPageProps = {
      api: new AdminApi(),
      user: { id: "hr-1", username: "人事甲", accountType: "staff" },
      setActionResult: vi.fn(),
      setGlobalError: vi.fn(),
      effectivePermissions: { status: "ready", value: { grants: ["access.user.view", "access.user.manage"], denies: [], wildcard: false } },
    };
    render(<AccessUsersPage {...props} />);
    await waitFor(() => expect(screen.queryByTestId("access-user-reset-u-1")).not.toBeNull());
    expect(screen.queryByTestId("access-user-reset-usr_master_authority")).toBeNull();

    fireEvent.click(screen.getByTestId("access-user-reset-u-1"));
    expect(screen.queryByTestId("row-detail-drawer")).toBeNull();
    fireEvent.change(screen.getByTestId("access-user-reset-password"), { target: { value: "1234567" } });
    fireEvent.click(screen.getByTestId("access-user-reset-submit"));
    expect(screen.getByTestId("access-user-reset-error").textContent).toContain("不能少于 8 位");
    expect(resets).toHaveLength(0);

    fireEvent.change(screen.getByTestId("access-user-reset-password"), { target: { value: "new-password" } });
    fireEvent.click(screen.getByTestId("access-user-reset-submit"));
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalledWith(expect.stringContaining("已重置密码：收银员甲（cashier-a）")));
    expect(resets).toHaveLength(1);
    expect(resets[0]!.url).toContain("/api/v1/access/users/u-1/password-reset");
    expect(resets[0]!.body).toMatchObject({ new_password: "new-password" });
    expect(screen.queryByTestId("access-user-reset-password")).toBeNull();
  });
});
