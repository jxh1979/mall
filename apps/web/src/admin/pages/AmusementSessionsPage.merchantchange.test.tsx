// 文件版本：V0.02
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { AmusementSessionsPage } from "./AmusementSessionsPage";
import { AdminApi } from "../client/adminClient";
import { formatActionResult } from "../components/ActionResultView";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 第十八批 DA 段第 435 条 435-R2（第十八批裁决 99②「能改，须审批」：只有游乐公司一侧能办、填理由、经提交人的直接上级批准后生效，最高权限本人直接生效；
// 原引用的内部结算价清掉，要按新商户重新引用）：「项目与场次」页平台侧有改正所属游乐商户表单，商户账号没有；普通账号提交审批、最高权限提交即生效；
// 选中项目有待审批申请时显示并禁用提交。
type Call = { url: string; method: string; body: Record<string, unknown> | null };

function textBody(status: number, payload: unknown): Response {
  return new Response(JSON.stringify(payload), { status, headers: { "content-type": "application/json" } });
}

function ok(data: unknown): Response {
  return textBody(200, { success: true, code: "OK", message: "success", data });
}

const MERCHANT_A = { id: "m_amu_a", merchant_name: "游乐商户甲", merchant_type: "amusement" };
const MERCHANT_C = { id: "m_amu_c", merchant_name: "游乐商户丙", merchant_type: "amusement" };
// 原商户退场已存档：只在含已存档的全集（includeArchived=true）里，不进下拉选项。
const MERCHANT_A_ARCHIVED = { ...MERCHANT_A, archived_at: "2026-12-01T00:00:00Z" };
const PENDING = { id: "apmc_1", amusement_project_id: "amuse-1", project_id: "proj-1", from_merchant_id: "m_amu_a", to_merchant_id: "m_amu_c",
  reason: "签约主体登记错了", status: "pending_approval", requested_by: "usr_l1", requested_at: "2026-12-03T02:00:00Z" };

function makeApi(calls: Call[], history: unknown[] = [], master = false, merchants: unknown[] = [MERCHANT_A, MERCHANT_C]): AdminApi {
  let rows = history as Array<Record<string, unknown>>;
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const method = String(init?.method ?? "GET").toUpperCase();
    const body = init?.body ? JSON.parse(String(init.body)) as Record<string, unknown> : null;
    calls.push({ url, method, body });
    if (url.includes("/api/v1/platform/merchants")) {
      return Promise.resolve(ok({ items: merchants, page: 1, page_size: 500, total: merchants.length }));
    }
    if (url.includes("/merchant-change-requests")) {
      if (method === "POST" && url.endsWith("/withdraw")) {
        rows = rows.map((row) => (url.endsWith(`/${String(row.id)}/withdraw`) ? { ...row, status: "withdrawn" } : row));
        return Promise.resolve(ok(rows[0]));
      }
      if (method === "POST") {
        return Promise.resolve(ok({ ...PENDING, id: "apmc_new", reason: String(body?.reason ?? ""), status: master ? "approved" : "pending_approval" }));
      }
      return Promise.resolve(ok({ items: rows, page: 1, size: rows.length, total: rows.length }));
    }
    if (method === "GET" && url.includes("/api/v1/amusement/projects") && !url.includes("/entitlements") && !url.includes("/over-capacity-policy")) {
      return Promise.resolve(ok({ items: [
        { id: "amuse-1", project_name: "旋转木马", capacity: 30, status: "open", merchant_id: "m_amu_a" },
        { id: "amuse-2", project_name: "碰碰车", capacity: 20, status: "open", merchant_id: "m_amu_c" },
      ], page: 1, page_size: 50, total: 2 }));
    }
    return Promise.resolve(ok({ items: [], page: 1, page_size: 50, total: 0 }));
  }));
  return new AdminApi("test-token");
}

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
const PLATFORM: AdminPageProps["user"] = { id: "u1", username: "admin", accountType: "platform_admin" };
const MASTER: AdminPageProps["user"] = { id: "usr_master_authority", username: "master-authority", accountType: "master_authority" };

function renderPage(calls: Call[], user: AdminPageProps["user"] = PLATFORM, history: unknown[] = [], merchants?: unknown[]) {
  const setActionResult = vi.fn();
  render(<AmusementSessionsPage api={makeApi(calls, history, user === MASTER, merchants)} user={user} setActionResult={setActionResult}
    setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
  return setActionResult;
}

const projectListGets = (calls: Call[]) =>
  calls.filter((c) => c.method === "GET" && /\/api\/v1\/amusement\/projects(\?|$)/.test(c.url)).length;

async function fillForm() {
  await waitFor(() => expect(screen.queryByTestId("amusement-merchant-change-project")).not.toBeNull());
  await waitFor(() => expect(Array.from((screen.getByTestId("amusement-merchant-change-merchant") as HTMLSelectElement).options).map((o) => o.value)).toContain("m_amu_c"));
  fireEvent.change(screen.getByTestId("amusement-merchant-change-project"), { target: { value: "amuse-1" } });
  fireEvent.change(screen.getByTestId("amusement-merchant-change-merchant"), { target: { value: "m_amu_c" } });
  fireEvent.change(screen.getByTestId("amusement-merchant-change-reason"), { target: { value: "签约主体登记错了" } });
}

describe("AmusementSessionsPage 建后改正所属游乐商户（435-R2）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    window.history.replaceState({}, "", "/admin/amusement/sessions");
  });

  it("① 平台侧显示改正表单，商户账号不显示", async () => {
    const calls: Call[] = [];
    renderPage(calls);
    await waitFor(() => expect(screen.queryByTestId("amusement-merchant-change-project")).not.toBeNull());
    expect(screen.getByTestId("amusement-merchant-change-project").getAttribute("aria-label")).toBe("改正所属商户的游乐项目");
    expect(screen.queryByTestId("amusement-merchant-change-reason")).not.toBeNull();
    expect(screen.getByTestId("amusement-merchant-change-submit").textContent).toBe("提交审批");
    expect(document.body.textContent).toContain("批准生效后，原引用的内部结算价清掉，须按新商户在上方重新引用；只影响生效后新发生的核销与结算。");
    cleanup();

    const merchantCalls: Call[] = [];
    renderPage(merchantCalls, { id: "u2", username: "amusement_shop", accountType: "staff", merchantId: "m_amu_a" });
    await waitFor(() => expect(screen.queryByTestId("amusement-project-row-amuse-1")).not.toBeNull());
    expect(screen.queryByTestId("amusement-merchant-change-project")).toBeNull();
    expect(screen.queryByTestId("amusement-merchant-change-submit")).toBeNull();
  });

  it("② 选项目、新商户、填理由后提交审批：POST 带 merchant_id、reason、idempotency_key，结果提示已提交审批", async () => {
    const calls: Call[] = [];
    const setActionResult = renderPage(calls);
    await fillForm();
    await waitFor(() => expect(calls.some((c) => c.method === "GET" && c.url.includes("/amusement/projects/amuse-1/merchant-change-requests"))).toBe(true));
    fireEvent.click(screen.getByTestId("amusement-merchant-change-submit"));
    await waitFor(() => expect(calls.some((c) => c.method === "POST" && c.url.includes("/merchant-change-requests"))).toBe(true));
    const post = calls.find((c) => c.method === "POST" && c.url.includes("/merchant-change-requests"))!;
    expect(post.url).toContain("/api/v1/amusement/projects/amuse-1/merchant-change-requests");
    expect(post.body?.merchant_id).toBe("m_amu_c");
    expect(post.body?.reason).toBe("签约主体登记错了");
    expect(String(post.body?.idempotency_key ?? "")).not.toBe("");
    await waitFor(() => expect(formatActionResult(setActionResult.mock.calls.at(-1)?.[0])).toContain("改正所属商户申请已提交审批"));
  });

  it("③ 最高权限按钮为「提交即生效」，成功后重新取项目列表", async () => {
    const calls: Call[] = [];
    const setActionResult = renderPage(calls, MASTER);
    await fillForm();
    expect(screen.getByTestId("amusement-merchant-change-submit").textContent).toBe("提交即生效");
    await waitFor(() => expect(projectListGets(calls)).toBe(1));
    fireEvent.click(screen.getByTestId("amusement-merchant-change-submit"));
    await waitFor(() => expect(projectListGets(calls)).toBe(2));
    expect(formatActionResult(setActionResult.mock.calls.at(-1)?.[0])).toContain("所属商户已改正（最高权限本人提交即生效）");
  });

  // 已-15「改成店名、人名」：原商户退场存档后状态行仍写商户名，提交人写「姓名（账号）」（照 18CU 审计导出操作人列口径）。
  it("④ 选中项目已有待审批申请时显示「待审批」并禁用提交；原商户已存档仍写商户名，提交人写姓名", async () => {
    const calls: Call[] = [];
    renderPage(calls, PLATFORM, [{ ...PENDING, requested_by_name: "王小游" }], [MERCHANT_A_ARCHIVED, MERCHANT_C]);
    await waitFor(() => expect(screen.queryByTestId("amusement-merchant-change-project")).not.toBeNull());
    fireEvent.change(screen.getByTestId("amusement-merchant-change-project"), { target: { value: "amuse-1" } });
    await waitFor(() => expect(screen.queryByTestId("amusement-merchant-change-status")?.textContent ?? "").toContain("待审批"));
    const text = screen.getByTestId("amusement-merchant-change-status").textContent ?? "";
    expect(text).toContain("游乐商户甲→游乐商户丙");
    expect(text).toContain("提交人 王小游（usr_l1）");
    expect(text).not.toContain("m_amu_a");
    expect(Array.from((screen.getByTestId("amusement-merchant-change-merchant") as HTMLSelectElement).options).map((o) => o.value)).not.toContain("m_amu_a");
    expect((screen.getByTestId("amusement-merchant-change-submit") as HTMLButtonElement).disabled).toBe(true);
  });

  // 第十八批 DJ 段第 597 条 597-R1（第十八批裁决 104 第 3 题、规矩 48「没批的能撤回：申请人自己撤回，审批人那边的单子一并撤掉」；控制席判定改动 1：
  // 申请人本人或最高权限能撤）：本人待审批的申请显示「撤回申请」，点后 POST …/{id}/withdraw 并重取申请记录，提交按钮恢复可用；
  // 别人的待审申请不显示撤回，最高权限显示。
  it("⑤ 本人待审批的申请可「撤回申请」，撤回后重取记录、提交恢复可用；别人的不显示撤回，最高权限显示", async () => {
    const calls: Call[] = [];
    renderPage(calls, PLATFORM, [{ ...PENDING, requested_by: "u1" }]);
    await waitFor(() => expect(screen.queryByTestId("amusement-merchant-change-project")).not.toBeNull());
    fireEvent.change(screen.getByTestId("amusement-merchant-change-project"), { target: { value: "amuse-1" } });
    await waitFor(() => expect(screen.queryByTestId("amusement-merchant-change-withdraw")?.textContent).toBe("撤回申请"));
    expect((screen.getByTestId("amusement-merchant-change-submit") as HTMLButtonElement).disabled).toBe(true);
    const historyGets = () => calls.filter((c) => c.method === "GET" && c.url.includes("/amuse-1/merchant-change-requests")).length;
    const before = historyGets();
    fireEvent.click(screen.getByTestId("amusement-merchant-change-withdraw"));
    await waitFor(() => expect(calls.some((c) => c.method === "POST" && c.url.endsWith("/amuse-1/merchant-change-requests/apmc_1/withdraw"))).toBe(true));
    await waitFor(() => expect(historyGets()).toBeGreaterThan(before));
    await waitFor(() => expect((screen.getByTestId("amusement-merchant-change-submit") as HTMLButtonElement).disabled).toBe(false));
    expect(screen.queryByTestId("amusement-merchant-change-withdraw")).toBeNull();
    await waitFor(() => expect(screen.queryByTestId("amusement-merchant-change-status")?.textContent ?? "").toContain("已撤回"));
    cleanup();

    for (const [user, shown] of [[PLATFORM, false], [MASTER, true]] as const) {
      renderPage([], user, [PENDING]);
      await waitFor(() => expect(screen.queryByTestId("amusement-merchant-change-project")).not.toBeNull());
      fireEvent.change(screen.getByTestId("amusement-merchant-change-project"), { target: { value: "amuse-1" } });
      await waitFor(() => expect(screen.queryByTestId("amusement-merchant-change-status")?.textContent ?? "").toContain("待审批"));
      expect(screen.queryByTestId("amusement-merchant-change-withdraw") !== null).toBe(shown);
      cleanup();
    }
  });

  // 第十八批 DJ 段推出项第 13 条「最高权限撤了别人的，申请人那边照样显示「已撤回」」：打开项目时最近一条申请已撤回，状态行写「已撤回」，
  // 其余字段照驳回时的写法；不显示撤回按钮、提交可用。
  it("⑥ 选中项目最近一条申请已撤回时状态行显示「已撤回」", async () => {
    const calls: Call[] = [];
    renderPage(calls, PLATFORM, [{ ...PENDING, status: "withdrawn", requested_by_name: "王小游" }]);
    await waitFor(() => expect(screen.queryByTestId("amusement-merchant-change-project")).not.toBeNull());
    fireEvent.change(screen.getByTestId("amusement-merchant-change-project"), { target: { value: "amuse-1" } });
    await waitFor(() => expect(screen.queryByTestId("amusement-merchant-change-status")?.textContent ?? "").toContain("已撤回"));
    expect(screen.getByTestId("amusement-merchant-change-status").textContent).toContain("已撤回：游乐商户甲→游乐商户丙，提交人 王小游（usr_l1）");
    expect(screen.queryByTestId("amusement-merchant-change-withdraw")).toBeNull();
    expect((screen.getByTestId("amusement-merchant-change-submit") as HTMLButtonElement).disabled).toBe(false);
  });
});
