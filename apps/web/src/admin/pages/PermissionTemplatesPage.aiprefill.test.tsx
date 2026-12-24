// 文件版本：V0.01
import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { PermissionTemplatesPage } from "./PermissionTemplatesPage";
import { groupPermissionsByMenuModule } from "../adminRoutes";
import { AdminApi } from "../client/adminClient";
import type { EffectivePermissionsState } from "../types";

// 第 888 条 888-R5（BSM:1634「由人工逐条确认或修改，全部确认后才能提交」）：权限模板页的 AI 预填。
// 经真实客户端，只桩网络层，假应答按后端蛇形键。
type Json = Record<string, unknown>;
const TEMPLATES = [
  { id: "tpl-1", template_name: "商务模板", template_type: "base", status: "active", permission_codes: ["access.user.manage", "finance.view"] },
  { id: "tpl-2", template_name: "财务模板", template_type: "base", status: "active", permission_codes: ["finance.view"] },
];
const PERMISSIONS = ["access.user.manage", "finance.view", "contract.draft.view", "bar.order.view", "inventory.stock.view"]
  .map((code) => ({ permission_code: code, permission_name: `权限${code}`, domain: code.split(".")[0] }));
const YES = { value: "yes", label: "勾上" };
const NO = { value: "no", label: "不勾" };
const row = (key: string, code: string, current: Json, suggested: Json | null): Json => ({
  row_key: key, object_id: code, title: `权限${code}`, reason: suggested ? "岗位要用" : null, suggest_status: suggested ? "suggested" : "none", notice: null,
  decision: null, confirmed_at: null, revision: 0, unchanged: false, result_id: null, optional: current === NO,
  fields: [{ key: "checked", label: "勾选", type: "choice", required: true, read_only: false, current, suggested, value: suggested ?? current }],
});
const EDIT_ROWS = () => [row("1", "access.user.manage", YES, NO), row("2", "finance.view", YES, null), row("3", "contract.draft.view", NO, YES), row("4", "bar.order.view", NO, YES)];
const NEW_ROWS = () => [row("1", "contract.draft.view", NO, YES), row("2", "finance.view", NO, YES)];

const reply = (status: number, body: Json) => new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });
const ok = (data: unknown) => reply(200, { success: true, code: "OK", data });
const refuse = (message: string) => reply(409, { success: false, code: "CONFLICT", detail_code: "CONFLICT", message });

/** 改模板、新模板各一批（没给的就是没有）；save、submitted 可换成失败。 */
function fakeServer(batches: { edit?: Json[]; fresh?: Json[] }, options: { reason?: string; save?: () => Response | undefined; submit?: () => Promise<void>; submitted?: () => Response | undefined } = {}) {
  const calls: { method: string; path: string; body: Json }[] = [];
  const rowsOf = (id: string) => (id === "edit" ? batches.edit : batches.fresh) ?? [];
  const batch = (id: string, status = "reviewing") => ({ id, scene: "permission_codes", status, owner_name: "张三", model: null, pending_count: 0, missing_count: 0,
    rows: rowsOf(id), options: [{ field_key: "checked", choices: [YES, NO] }], input: { position_name: "商务专员", duties: "谈合同" }, created_at: "2026-12-24T00:00:00Z" });
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input);
    const method = init?.method ?? "GET";
    const body = init?.body ? JSON.parse(String(init.body)) as Json : {};
    calls.push({ method, path, body });
    if (path.includes("/ai-prefill/batches/current")) {
      const id = path.includes("template%3Anew") ? "fresh" : path.includes("template%3Atpl-1") ? "edit" : "none";
      return ok({ ai_enabled: true, can_start: !options.reason, cannot_start_reason: options.reason ?? null, batch: rowsOf(id).length ? batch(id) : null });
    }
    if (method === "POST" && path.endsWith("/ai-prefill/batches")) return ok(batch("none"));
    const own = /\/ai-prefill\/batches\/(edit|fresh)\/(rows\/(.+)|submit|submitted)$/.exec(path);
    if (own?.[3]) {
      const one = rowsOf(own[1]!).find((each) => each.row_key === own[3])!;
      const [field] = one.fields as Json[];
      const picked = (body.values as Json | undefined)?.checked;
      if (picked) field!.value = picked === "yes" ? YES : NO;
      return ok(Object.assign(one, { decision: body.decision, revision: 1, unchanged: body.decision === "accept" && field!.value === field!.current }));
    }
    if (own?.[2] === "submit") { await options.submit?.(); return ok(batch(own[1]!, "submitting")); }
    if (own?.[2] === "submitted") return options.submitted?.() ?? ok(batch(own[1]!, "done"));
    if (method !== "GET" && path.includes("permission-templates")) return options.save?.() ?? ok({ id: method === "PUT" ? path.split("/").at(-1) : "tpl-new" });
    if (path.includes("permission-templates")) return ok({ items: TEMPLATES });
    if (path.includes("access/permissions")) return ok({ items: PERMISSIONS });
    return ok({ items: [] });
  }));
  return { calls, sent: (method: string, tail: string) => calls.filter((call) => call.method === method && call.path.endsWith(tail)) };
}

const ALL: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
function mount(user = { id: "u1", username: "admin", accountType: "platform_admin" }) {
  const setActionResult = vi.fn();
  const { unmount } = render(<PermissionTemplatesPage api={new AdminApi("test-token")} user={user} setActionResult={setActionResult} setGlobalError={vi.fn()} effectivePermissions={ALL} />);
  return { setActionResult, unmount };
}
type Entry = "edit" | "new";
const area = (entry: Entry) => screen.queryByTestId(`permission-template-ai-${entry}`);
const opener = (entry: Entry) => area(entry) && within(area(entry)!).queryByTestId("ai-prefill-open") as HTMLButtonElement | null;
const ticked = (code: string) => (screen.getByTestId(`permission-code-${code}`) as HTMLInputElement).checked;

async function open(entry: Entry) {
  await waitFor(() => expect(opener(entry)?.disabled).toBe(false));
  fireEvent.click(opener(entry)!);
  await waitFor(() => expect(within(area(entry)!).queryByTestId("ai-prefill-panel")).not.toBeNull());
}
/** 逐条确认（skip 里的点「不要这条」），再点「填到表单里」。 */
async function fill(entry: Entry, keys: string[], skip: string[] = []) {
  await open(entry);
  for (const key of keys) {
    const line = () => within(within(area(entry)!).getByTestId(`ai-prefill-row-${key}`));
    fireEvent.click(line().getByRole("button", { name: skip.includes(key) ? /^不要这条/ : /^确认/ }));
    await waitFor(() => expect(line().queryByRole("button", { name: /^改回未确认/ })).not.toBeNull());
  }
  fireEvent.click(within(area(entry)!).getByRole("button", { name: "填到表单里" }));
  await waitFor(() => expect(within(area(entry)!).queryByTestId("ai-prefill-panel")).toBeNull());
}

afterEach(() => vi.unstubAllGlobals());

describe("权限模板页 AI 预填（888-R5）", () => {
  it("改模板：三块分开、块内按左侧菜单板块归类，标题都是中文", async () => {
    fakeServer({ edit: EDIT_ROWS() });
    mount();
    await waitFor(() => expect(opener("edit")?.textContent).toBe("AI 预填这份模板的权限"));
    await open("edit");
    const module = (code: string) => groupPermissionsByMenuModule([{ permissionCode: code }])[0]![0];
    const modules = groupPermissionsByMenuModule([{ permissionCode: "contract.draft.view" }, { permissionCode: "bar.order.view" }]).map(([name]) => name);
    await waitFor(() => expect(within(area("edit")!).queryAllByRole("rowheader").map((one) => one.textContent)).toEqual([
      ...modules.map((name) => `建议多加的：${name}`), `建议去掉的：${module("access.user.manage")}`, `保持不变的：${module("finance.view")}`,
    ]));
    expect(modules).toHaveLength(2);
  });

  it("改模板：确认完填到勾选区，不要的和表单里先改过的照旧；点原来的保存，成功才回报", async () => {
    let refused = true;
    const server = fakeServer({ edit: EDIT_ROWS() }, { save: () => (refused ? refuse("以下权限的授予需要审批") : undefined) });
    const { setActionResult } = mount();
    await waitFor(() => expect(screen.queryByTestId("permission-code-inventory.stock.view")).not.toBeNull());
    fireEvent.click(screen.getByTestId("permission-code-inventory.stock.view"));
    await fill("edit", ["1", "2", "3", "4"], ["4"]);
    await waitFor(() => expect(ticked("contract.draft.view")).toBe(true));
    expect(PERMISSIONS.map((one) => ticked(one.permission_code))).toEqual([false, true, true, false, true]);

    fireEvent.click(screen.getByTestId("permission-template-update"));
    await waitFor(() => expect(screen.queryByTestId("permission-templates-error")?.textContent).toContain("需要审批"));
    expect(server.sent("POST", "/submitted")).toHaveLength(0);
    refused = false;
    fireEvent.click(screen.getByTestId("permission-template-update"));
    await waitFor(() => expect(server.sent("POST", "/edit/submitted")).toHaveLength(1));
    expect(server.sent("PUT", "/permission-templates/tpl-1").at(-1)!.body.permission_codes).toEqual(["contract.draft.view", "finance.view", "inventory.stock.view"]);
    expect(server.sent("POST", "/edit/submitted")[0]!.body).toMatchObject({ row_keys: ["1", "3"], result_id: "tpl-1" });
    await waitFor(() => expect(setActionResult).toHaveBeenLastCalledWith(expect.stringMatching(/^保存权限模板：tpl-1，3 个权限点$/)));
  });

  it("填完换到别的模板再保存：不回报到这批", async () => {
    const server = fakeServer({ edit: EDIT_ROWS() });
    mount();
    await fill("edit", ["1", "2", "3", "4"]);
    fireEvent.click(screen.getByTestId("permission-template-select-tpl-2"));
    await waitFor(() => expect(ticked("contract.draft.view")).toBe(false));
    fireEvent.click(screen.getByTestId("permission-template-update"));
    await waitFor(() => expect(server.sent("PUT", "/permission-templates/tpl-2")).toHaveLength(1));
    await waitFor(() => expect(server.calls.filter((call) => call.method === "GET" && call.path.endsWith("/permission-templates"))).toHaveLength(2));
    expect(server.sent("POST", "/submitted")).toHaveLength(0);
  });

  it("点了「填到表单里」还没返回就换模板：旧批的结果不填进新选的模板", async () => {
    let release = () => {};
    const server = fakeServer({ edit: EDIT_ROWS() }, { submit: () => new Promise((done) => { release = done; }) });
    mount();
    await open("edit");
    for (const key of ["1", "2", "3", "4"]) {
      const line = () => within(within(area("edit")!).getByTestId(`ai-prefill-row-${key}`));
      fireEvent.click(line().getByRole("button", { name: /^确认/ }));
      await waitFor(() => expect(line().queryByRole("button", { name: /^改回未确认/ })).not.toBeNull());
    }
    fireEvent.click(within(area("edit")!).getByRole("button", { name: "填到表单里" }));
    await waitFor(() => expect(server.sent("POST", "/edit/submit")).toHaveLength(1));
    fireEvent.click(screen.getByTestId("permission-template-select-tpl-2"));
    await waitFor(() => expect(ticked("access.user.manage")).toBe(false));
    await act(async () => { release(); await new Promise((done) => setTimeout(done, 50)); });
    expect(PERMISSIONS.filter((one) => ticked(one.permission_code)).map((one) => one.permission_code)).toEqual(["finance.view"]);
    fireEvent.click(screen.getByTestId("permission-template-update"));
    await waitFor(() => expect(server.sent("PUT", "/permission-templates/tpl-2")[0]?.body.permission_codes).toEqual(["finance.view"]));
    expect(server.sent("POST", "/submitted")).toHaveLength(0);
  });

  it("新模板：打开原来的新建弹窗，名称和勾选都填好；保存成功回报，没报上的写明怎么办", async () => {
    const server = fakeServer({ fresh: NEW_ROWS() }, { submitted: () => refuse("断了") });
    const { setActionResult } = mount();
    await fill("new", ["1", "2"]);
    await waitFor(() => expect((screen.queryByTestId("permission-template-name") as HTMLInputElement | null)?.value).toBe("商务专员"));
    expect((screen.getByTestId("permission-template-new-code-contract.draft.view") as HTMLInputElement).checked).toBe(true);
    expect((screen.getByTestId("permission-template-new-code-access.user.manage") as HTMLInputElement).checked).toBe(false);
    fireEvent.click(screen.getByTestId("permission-template-create-guided-next"));
    fireEvent.click(screen.getByTestId("permission-template-save"));
    await waitFor(() => expect(server.sent("POST", "/fresh/submitted")[0]?.body).toMatchObject({ row_keys: ["1", "2"], result_id: "tpl-new" }));
    expect(server.sent("POST", "/access/permission-templates")[0]!.body).toMatchObject({ template_name: "商务专员", permission_codes: ["contract.draft.view", "finance.view"] });
    await waitFor(() => expect(setActionResult).toHaveBeenLastCalledWith(expect.stringContaining("已保存，但 AI 预填没记上，请打开这批点放弃")));
  });

  it("新模板填好又关掉弹窗：之后手工新建的不回报到这批", async () => {
    const server = fakeServer({ fresh: NEW_ROWS() });
    mount();
    await fill("new", ["1", "2"]);
    await waitFor(() => expect(screen.queryByTestId("permission-template-create-guided")).not.toBeNull());
    fireEvent.click(screen.getByTestId("permission-template-create-guided-cancel"));
    fireEvent.click(screen.getByTestId("permission-template-create-open"));
    fireEvent.change(screen.getByTestId("permission-template-name"), { target: { value: "手工建的" } });
    fireEvent.click(screen.getByTestId("permission-template-new-code-finance.view"));
    fireEvent.click(screen.getByTestId("permission-template-create-guided-next"));
    fireEvent.click(screen.getByTestId("permission-template-save"));
    await waitFor(() => expect(server.sent("POST", "/access/permission-templates")).toHaveLength(1));
    await waitFor(() => expect(screen.queryByTestId("permission-template-create-guided")).toBeNull());
    expect(server.sent("POST", "/submitted")).toHaveLength(0);
  });

  it("起始区：带出模板名称，写明没列出来的怎么办；最高权限不写须审批那句", async () => {
    const server = fakeServer({});
    const { unmount } = mount();
    await open("edit");
    const start = () => within(area("edit")!);
    expect((start().getByLabelText("岗位或角色名称") as HTMLInputElement).value).toBe("商务模板");
    expect(area("edit")!.textContent).toContain("没列出来的权限没有建议勾，需要的请在勾选区自己勾");
    expect(area("edit")!.textContent).toContain("须审批的权限不在建议里，请先在高危授权审批里申请");
    expect((start().getByRole("button", { name: "开始取建议" }) as HTMLButtonElement).disabled).toBe(true);
    fireEvent.change(start().getByLabelText("职责说明"), { target: { value: "谈合同" } });
    fireEvent.click(start().getByRole("button", { name: "开始取建议" }));
    await waitFor(() => expect(server.sent("POST", "/ai-prefill/batches")[0]?.body).toMatchObject({
      scene: "permission_codes", target: "template:tpl-1", input: { position_name: "商务模板", duties: "谈合同" } }));
    unmount();
    mount({ id: "usr_master_authority", username: "master-authority", accountType: "master" });
    await open("edit");
    expect(area("edit")!.textContent).toContain("没列出来的权限没有建议勾");
    expect(area("edit")!.textContent).not.toContain("须审批的权限不在建议里");
  });

  it("不能用时按钮变灰、写后端给的原因", async () => {
    fakeServer({}, { reason: "当前账号没有查看权限字典的权限" });
    mount();
    await waitFor(() => expect(opener("edit")?.title).toBe("当前账号没有查看权限字典的权限"));
    expect(opener("new")?.title).toBe("当前账号没有查看权限字典的权限");
    expect(opener("edit")!.disabled).toBe(true);
  });
});
