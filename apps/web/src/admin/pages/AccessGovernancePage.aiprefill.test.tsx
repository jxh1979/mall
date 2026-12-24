// 文件版本：V0.02
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { AccessGovernancePage } from "./AccessGovernancePage";
import { AdminApi } from "../client/adminClient";
import type { EffectivePermissionsState } from "../types";

// 第 888 条 888-R5（BSM:1634「凡需要大面积人工填写或判断的」由本地 AI 预处理、「由人工逐条确认或修改，全部确认后才能提交」）：访问治理页「AI 预填新角色」。
type Json = Record<string, unknown>;
const PERMISSIONS = ["access.user.manage", "contract.draft.view", "finance.view"]
  .map((code) => ({ permission_code: code, permission_name: `权限${code}`, domain: code.split(".")[0] }));
const YES = { value: "yes", label: "勾上" };
const NO = { value: "no", label: "不勾" };
const row = (key: string, code: string): Json => ({
  row_key: key, object_id: code, title: `权限${code}`, reason: "岗位要用", suggest_status: "suggested", notice: null, decision: null, confirmed_at: null,
  revision: 0, unchanged: false, result_id: null, optional: true,
  fields: [{ key: "checked", label: "勾选", type: "choice", required: true, read_only: false, current: NO, suggested: YES, value: YES }],
});
const reply = (status: number, body: Json) => new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });
const ok = (data: unknown) => reply(200, { success: true, code: "OK", data });

function fakeServer(options: { reason?: string; save?: () => Response | undefined } = {}) {
  const calls: { method: string; path: string; body: Json }[] = [];
  const rows = [row("1", "contract.draft.view"), row("2", "finance.view")];
  const batch = (status = "reviewing") => ({ id: "b1", scene: "permission_codes", status, owner_name: "张三", model: null, pending_count: 0, missing_count: 0, rows,
    options: [{ field_key: "checked", choices: [YES, NO] }], input: { position_name: "商务角色", duties: "谈合同、跟进租约" }, created_at: "2026-12-24T00:00:00Z" });
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input);
    const method = init?.method ?? "GET";
    const body = init?.body ? JSON.parse(String(init.body)) as Json : {};
    calls.push({ method, path, body });
    if (path.includes("/ai-prefill/batches/current")) {
      return ok({ ai_enabled: true, can_start: !options.reason, cannot_start_reason: options.reason ?? null, batch: options.reason ? null : batch() });
    }
    const one = /\/b1\/rows\/(.+)$/.exec(path);
    if (one) return ok(Object.assign(rows.find((each) => each.row_key === one[1])!, { decision: body.decision, revision: 1 }));
    if (path.endsWith("/b1/submit")) return ok(batch("submitting"));
    if (path.endsWith("/b1/submitted")) return ok(batch("done"));
    if (method === "POST" && path.endsWith("/access/roles")) return options.save?.() ?? ok({ id: "role-new" });
    if (path.includes("grant-requests/summary")) return ok({ position_recommendations: [], user_anomalies: [] });
    if (path.includes("access/permissions")) return ok({ items: PERMISSIONS });
    return ok({ items: [] });
  }));
  return { calls, sent: (method: string, tail: string) => calls.filter((call) => call.method === method && call.path.endsWith(tail)) };
}

const ALL: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
function mount() {
  const setActionResult = vi.fn();
  render(<AccessGovernancePage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
    setActionResult={setActionResult} setGlobalError={vi.fn()} effectivePermissions={ALL} />);
  return { setActionResult };
}
const area = () => screen.queryByTestId("access-role-ai-new");
const opener = () => area() && within(area()!).queryByTestId("ai-prefill-open") as HTMLButtonElement | null;
const input = (testId: string) => screen.getByTestId(testId) as HTMLInputElement;

async function fillRole() {
  await waitFor(() => expect(screen.queryByRole("tab", { name: "④ 角色" })).not.toBeNull());
  fireEvent.click(screen.getByRole("tab", { name: "④ 角色" }));
  await waitFor(() => expect(opener()?.disabled).toBe(false));
  expect(opener()!.textContent).toBe("AI 预填新角色");
  fireEvent.click(opener()!);
  for (const key of ["1", "2"]) {
    const line = () => screen.queryByTestId(`ai-prefill-row-${key}`);
    await waitFor(() => expect(line()).not.toBeNull());
    fireEvent.click(within(line()!).getByRole("button", { name: key === "1" ? /^确认/ : /^不要这条/ }));
    await waitFor(() => expect(within(line()!).queryByRole("button", { name: /^改回未确认/ })).not.toBeNull());
  }
  fireEvent.click(within(area()!).getByRole("button", { name: "填到表单里" }));
  await waitFor(() => expect(screen.queryByTestId("access-role-create-guided")).not.toBeNull());
}
/** 到确认那一步并创建。 */
async function save() {
  fireEvent.click(screen.getByTestId("access-role-create-guided-next"));
  await waitFor(() => expect(screen.queryByTestId("access-role-create-guided-summary")).not.toBeNull());
  fireEvent.click(screen.getByTestId("access-role-create-save"));
}

afterEach(() => vi.unstubAllGlobals());

describe("访问治理页 AI 预填新角色（888-R5）", () => {
  it("确认完打开原来的新建弹窗，名称、说明、勾选都填好；保存失败不回报、成功才回报", async () => {
    let refused = true;
    const server = fakeServer({ save: () => (refused ? reply(409, { success: false, code: "CONFLICT", detail_code: "CONFLICT", message: "角色名称已经有了" }) : undefined) });
    mount();
    await fillRole();
    await waitFor(() => expect(input("access-role-create-name").value).toBe("商务角色"));
    expect(input("access-role-create-description").value).toBe("谈合同、跟进租约");
    await waitFor(() => expect(screen.queryByTestId("access-role-create-code-contract.draft.view")).not.toBeNull());
    expect(PERMISSIONS.map((one) => input(`access-role-create-code-${one.permission_code}`).checked)).toEqual([false, true, false]);
    await save();
    await waitFor(() => expect(screen.getByTestId("access-role-create-guided-error").textContent).toContain("角色名称已经有了"));
    expect(server.sent("POST", "/submitted")).toHaveLength(0);
    refused = false;
    await waitFor(() => expect((screen.getByTestId("access-role-create-save") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("access-role-create-save"));
    await waitFor(() => expect(server.sent("POST", "/b1/submitted")[0]?.body).toMatchObject({ row_keys: ["1"], result_id: "role-new" }));
    expect(server.sent("POST", "/access/roles").at(-1)!.body).toMatchObject({ role_name: "商务角色", description: "谈合同、跟进租约", permission_codes: ["contract.draft.view"] });
  });

  it("填好又关掉弹窗：之后手工新建的不回报到这批", async () => {
    const server = fakeServer();
    mount();
    await fillRole();
    fireEvent.click(screen.getByTestId("access-role-create-guided-cancel"));
    fireEvent.click(screen.getByTestId("access-role-create-open"));
    await waitFor(() => expect(input("access-role-create-name").value).toBe(""));
    fireEvent.change(input("access-role-create-name"), { target: { value: "手工角色" } });
    await save();
    await waitFor(() => expect(server.sent("POST", "/access/roles")).toHaveLength(1));
    await waitFor(() => expect(screen.queryByTestId("access-role-create-guided")).toBeNull());
    expect(server.sent("POST", "/submitted")).toHaveLength(0);
  });

  it("不能用时按钮变灰、写后端给的原因", async () => {
    fakeServer({ reason: "本机 AI 没开，请照常手填" });
    mount();
    await waitFor(() => expect(opener()?.title).toBe("本机 AI 没开，请照常手填"));
    expect(opener()!.disabled).toBe(true);
  });
});
