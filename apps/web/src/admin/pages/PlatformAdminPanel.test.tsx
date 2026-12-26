// 文件版本：V0.02
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { AdminApi } from "../client/adminClient";
import type { AccessUserRow } from "../types";
import { PlatformAdminPanel } from "./PlatformAdminPanel";

// 第 1103 条 1103-R4（BSM:588、BSM:576；规矩 40「姓名（账号）」）：最高权限本人填平台管理员人数上限、看在用名单、停用、把在职员工设为平台管理员。
const BASE = "/api/v1/access/platform-admins";
const VIEW = {
  limit_value: 3 as number | null, min_value: 1 as number | null, max_value: 5 as number | null, active_count: 2,
  items: [
    { user_id: "u-seed", username: "ops-admin", display_name: null, has_staff_profile: false },
    { user_id: "u-wang", username: "staff_staff_0f8fad5b-d9cb-469f-a165-70867728951f", display_name: "王五", has_staff_profile: true },
  ],
};
const UNSET = { ...VIEW, limit_value: null, min_value: null, max_value: null };
const profile = (userId: string, name: string, extra: Record<string, unknown> = {}) =>
  ({ id: `p-${userId}`, user_id: userId, name, merchant_id: null, registration_status: "approved", employment_status: "employed", ...extra });
const PROFILES = [
  profile("u-zhang", "张三"), profile("u-wang", "王五"), profile("u-left", "离职员工", { employment_status: "departed" }),
  profile("u-shop", "商户员工", { merchant_id: "m-1" }), profile("u-wait", "待审员工", { registration_status: "submitted" }),
];
const USERS: AccessUserRow[] = [["u-zhang", "staff_staff_0f8fad5b-d9cb-469f-a165-70867728950e"], ["u-wang", "staff_2"]].map(([id, username]) => ({ id: id!, username: username!, accountType: "staff" }));

type Call = { method: string; path: string; body: Record<string, unknown> };
const reply = (status: number, body: unknown) => new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });
const ok = (data: unknown) => reply(200, { success: true, code: "OK", data });

async function renderPanel(view: unknown = VIEW, answer: () => Response = () => ok({})) {
  const calls: Call[] = [];
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const method = init?.method ?? "GET";
    const path = String(input);
    calls.push({ method, path, body: init?.body ? JSON.parse(String(init.body)) : {} });
    if (path === "/api/v1/staff/profiles") return ok({ items: PROFILES, page: 1, page_size: 50, total: PROFILES.length });
    return method === "GET" ? ok(view) : answer();
  }));
  render(<PlatformAdminPanel api={new AdminApi()} users={USERS} />);
  await waitFor(() => expect(screen.queryByText(/现有 2 人/)).not.toBeNull());
  return { writes: () => calls.filter((call) => call.method !== "GET" && call.path.startsWith(BASE)) };
}

const type = (label: string, value: string) => fireEvent.change(screen.getByLabelText(label), { target: { value } });
const appoint = () => screen.getByTestId("platform-admin-appoint") as HTMLButtonElement;
const disableWang = () => screen.getByTestId("platform-admin-disable-u-wang") as HTMLButtonElement;

describe("平台管理员", () => {
  afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); });

  it("上限没填时不能设，写明先填人数上限；可选的只有在职、已审核、不挂商户、还不是平台管理员的员工，写姓名和账号", async () => {
    await renderPanel(UNSET);
    type("员工", "u-zhang");
    type("设为缘由", "日常运维");
    expect(appoint().disabled).toBe(true);
    expect(screen.queryByText("先填人数上限")).not.toBeNull();
    const options = Array.from((screen.getByLabelText("员工") as HTMLSelectElement).options).map((option) => option.text);
    expect(options).toEqual(["请选择员工", "张三（…7728950e）"]);
    expect(screen.queryByText("只列在职或试岗的公司员工；待入职的请先到员工档案改成在职")).not.toBeNull();
    const rows = Array.from(screen.getByTestId("platform-admin-list").querySelectorAll("tbody tr")).map((row) => row.textContent);
    expect(rows).toEqual([expect.stringContaining("ops-admin部署时建的账号"), expect.stringContaining("王五（…7728951f）员工")]);
  });

  it("保存上限带三个数和缘由", async () => {
    const { writes } = await renderPanel(UNSET);
    type("人数上限", "3");
    type("上限最小可填", "1");
    type("上限最大可填", "5");
    type("改上限缘由", "先设三名");
    fireEvent.click(screen.getByRole("button", { name: "保存人数上限" }));
    await waitFor(() => expect(writes()).toHaveLength(1));
    expect(writes()[0]).toMatchObject({ method: "PUT", path: `${BASE}/limit`, body: { limit_value: 3, min_value: 1, max_value: 5, reason: "先设三名" } });
    await waitFor(() => expect(screen.queryByText("人数上限已保存")).not.toBeNull());
  });

  it("设为先确认，写明退出登录、权限范围和要先换人的岗位；取消不发请求，确认后带缘由", async () => {
    const confirm = vi.spyOn(window, "confirm").mockReturnValueOnce(false).mockReturnValue(true);
    const { writes } = await renderPanel();
    type("员工", "u-zhang");
    expect(appoint().disabled).toBe(true);
    type("设为缘由", "日常运维");
    fireEvent.click(appoint());
    expect(confirm.mock.calls[0]![0]).toContain("设好后他会立即退出，要重新登录；可以管全部综合体的日常运维；资金、敏感数据、删除、最终审批要另外逐项授予；"
      + "他不能再当能耗主管、复抄核实人、能耗最终审批人和设施工单的验收确认人，请先换人");
    expect(writes()).toHaveLength(0);
    fireEvent.click(appoint());
    await waitFor(() => expect(writes()).toHaveLength(1));
    expect(writes()[0]).toMatchObject({ method: "POST", path: `${BASE}/u-zhang`, body: { reason: "日常运维" } });
    await waitFor(() => expect(screen.queryByText("已设为平台管理员")).not.toBeNull());
  });

  it("还持有高危权限被退回时，列出的权限名原样显示", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const message = "他还持有这些权限：审批票务退款、创建财务退款。升任后会在全部综合体生效，先撤掉这些权限，设好后需要的再逐项单独授予";
    await renderPanel(VIEW, () => reply(409, { success: false, code: "CONFLICT", detail_code: "PLATFORM_ADMIN_HIGH_RISK_HELD", message }));
    type("员工", "u-zhang");
    type("设为缘由", "日常运维");
    fireEvent.click(appoint());
    await waitFor(() => expect(screen.queryByRole("alert")?.textContent).toContain(message));
  });

  it("停用先填缘由、先确认；停用后列出他仍持有的高危权限", async () => {
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    const { writes } = await renderPanel(VIEW, () => ok({
      user_id: "u-wang", account_type: "staff", status: "active", active_count: 1,
      remaining_high_risk_permissions: [{ permission_code: "ticket.refund.approve", permission_name: "审批票务退款" }],
    }));
    expect(disableWang().disabled).toBe(true);
    type("停用缘由", "换人");
    fireEvent.click(disableWang());
    expect(confirm.mock.calls[0]![0]).toContain("停用后立即退出登录；员工改回普通员工，部署时建的账号不能再登录");
    await waitFor(() => expect(writes()).toHaveLength(1));
    expect(writes()[0]).toMatchObject({ method: "POST", path: `${BASE}/u-wang/disable`, body: { reason: "换人" } });
    await waitFor(() => expect(screen.queryByText("已停用。他仍持有：审批票务退款。这些权限还在，要收回请到授权页撤")).not.toBeNull());
  });
});
