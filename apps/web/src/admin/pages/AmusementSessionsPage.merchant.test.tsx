// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { AmusementSessionsPage } from "./AmusementSessionsPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 第十八批 DA 段第 435 条 435-R1（BSM:1932「因为票务、酒吧、游乐、商户、员工、设备都必须知道自己属于哪个综合体、哪个项目、哪个空间、哪个商户、由谁负责」；
// 同类先例 BSM:1017「各处填写「所属酒吧」时从已引进的酒吧商户里下拉选择，不再手工输入。」）：平台侧新建项目必须从游乐业态商户里选所属游乐商户，
// 下拉没有「游乐公司自营」项、不选被拦（第十八批裁决 99①）；项目表在平台侧按含已存档商户的全集写所属游乐商户名；商户账号不显示该下拉与列、不取商户列表。
type Call = { url: string; method: string; body: Record<string, unknown> | null };

function textBody(status: number, payload: unknown): Response {
  return new Response(JSON.stringify(payload), { status, headers: { "content-type": "application/json" } });
}

function ok(data: unknown): Response {
  return textBody(200, { success: true, code: "OK", message: "success", data });
}

const MERCHANT_A = { id: "m_amu_a", merchant_name: "游乐商户甲", merchant_type: "amusement" };
const MERCHANT_B_ARCHIVED = { id: "m_amu_b", merchant_name: "游乐商户乙", merchant_type: "amusement", archived_at: "2026-11-30T02:00:00Z" };

function makeApi(calls: Call[], noMerchants = false): AdminApi {
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const method = String(init?.method ?? "GET").toUpperCase();
    const body = init?.body ? JSON.parse(String(init.body)) as Record<string, unknown> : null;
    calls.push({ url, method, body });
    if (url.includes("/api/v1/platform/merchants")) {
      const items = noMerchants ? [] : url.includes("includeArchived=true") ? [MERCHANT_A, MERCHANT_B_ARCHIVED] : [MERCHANT_A];
      return Promise.resolve(ok({ items, page: 1, page_size: 500, total: items.length }));
    }
    if (method === "POST" && url.includes("/amusement/projects")) {
      return Promise.resolve(ok({ id: "p-new", project_name: String(body?.project_name ?? "") }));
    }
    if (url.includes("/amusement/projects") && method === "GET" && !url.includes("/entitlements")) {
      return Promise.resolve(ok({ items: [
        { id: "amuse-1", project_name: "旋转木马", capacity: 30, status: "open", merchant_id: "m_amu_b" },
        { id: "amuse-2", project_name: "碰碰车", capacity: 20, status: "open", merchant_id: "m_amu_a" },
      ], page: 1, page_size: 50, total: 2 }));
    }
    return Promise.resolve(ok({ items: [], page: 1, page_size: 50, total: 0 }));
  }));
  return new AdminApi("test-token");
}

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
const PLATFORM: AdminPageProps["user"] = { id: "u1", username: "admin", accountType: "platform_admin" };

function renderPage(calls: Call[], user: AdminPageProps["user"] = PLATFORM, noMerchants = false) {
  const props: AdminPageProps = {
    api: makeApi(calls, noMerchants),
    user,
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS,
  };
  render(<AmusementSessionsPage {...props} />);
}

const merchantsRequested = (calls: Call[]) => calls.some((c) => c.method === "GET" && c.url.includes("/api/v1/platform/merchants?merchantType=amusement"));

async function openCreate(calls: Call[]) {
  await waitFor(() => expect(merchantsRequested(calls)).toBe(true));
  await waitFor(() => expect(screen.getByTestId("amusement-project-row-amuse-2").textContent).toContain("游乐商户甲"));
  fireEvent.click(screen.getByTestId("amusement-project-create-open"));
  fireEvent.change(screen.getByTestId("amusement-project-name"), { target: { value: "新星球大冒险" } });
  fireEvent.change(screen.getByTestId("amusement-project-capacity"), { target: { value: "45" } });
}

async function submit(calls: Call[]) {
  fireEvent.click(screen.getByTestId("amusement-project-guided-next"));
  await waitFor(() => expect(screen.getByTestId("amusement-project-guided-summary")).toBeTruthy());
  fireEvent.click(screen.getByTestId("amusement-project-create"));
  await waitFor(() => expect(calls.some((c) => c.method === "POST" && c.url.includes("/api/v1/amusement/projects"))).toBe(true));
  return calls.find((c) => c.method === "POST" && c.url.includes("/api/v1/amusement/projects"))!;
}

describe("AmusementSessionsPage 新建项目登记所属游乐商户（435-R1）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    window.history.replaceState({}, "", "/admin/amusement/sessions");
  });

  it("平台账号取游乐业态商户列表，选「游乐商户甲」提交，请求体带蛇形键 merchant_id", async () => {
    const calls: Call[] = [];
    renderPage(calls);
    await openCreate(calls);
    fireEvent.change(screen.getByTestId("amusement-project-merchant"), { target: { value: "m_amu_a" } });
    const post = await submit(calls);
    expect(post.body?.merchant_id).toBe("m_amu_a");
    expect(post.body?.project_name).toBe("新星球大冒险");
  });

  it("平台账号不选所属游乐商户被拦：下拉无「游乐公司自营」项，提示必选、不进确认页、不提交", async () => {
    const calls: Call[] = [];
    renderPage(calls);
    await openCreate(calls);
    const select = screen.getByTestId("amusement-project-merchant") as HTMLSelectElement;
    const labels = Array.from(select.options).map((o) => o.textContent ?? "");
    expect(labels.some((t) => t.includes("游乐公司自营"))).toBe(false);
    expect(labels[0]).toBe("请选择所属游乐商户");
    expect(select.value).toBe("");
    fireEvent.click(screen.getByTestId("amusement-project-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("amusement-project-guided-error")?.textContent ?? "").toContain("请选择所属游乐商户。"));
    expect(screen.queryByTestId("amusement-project-guided-summary")).toBeNull();
    expect(calls.some((c) => c.method === "POST" && c.url.includes("/api/v1/amusement/projects"))).toBe(false);
  });

  it("还没有游乐商户时提示先到商户档案建一家游乐业态商户", async () => {
    const calls: Call[] = [];
    renderPage(calls, PLATFORM, true);
    await waitFor(() => expect(merchantsRequested(calls)).toBe(true));
    await waitFor(() => expect(screen.getByTestId("amusement-project-row-amuse-2")).toBeTruthy());
    fireEvent.click(screen.getByTestId("amusement-project-create-open"));
    fireEvent.change(screen.getByTestId("amusement-project-name"), { target: { value: "新星球大冒险" } });
    fireEvent.click(screen.getByTestId("amusement-project-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("amusement-project-guided-error")?.textContent ?? "").toContain("请先到商户档案建一家游乐业态商户"));
    expect(screen.queryByTestId("amusement-project-guided-summary")).toBeNull();
  });

  it("商户存档后项目表仍写商户名，新建下拉不列已存档商户", async () => {
    const calls: Call[] = [];
    renderPage(calls);
    await waitFor(() => expect(screen.getByTestId("amusement-project-row-amuse-1").textContent).toContain("游乐商户乙"));
    expect(screen.getByTestId("amusement-project-row-amuse-2").textContent).toContain("游乐商户甲");
    fireEvent.click(screen.getByTestId("amusement-project-create-open"));
    await waitFor(() => expect(screen.getByTestId("amusement-project-merchant")).toBeTruthy());
    const values = Array.from((screen.getByTestId("amusement-project-merchant") as HTMLSelectElement).options).map((o) => o.value);
    expect(values).toContain("m_amu_a");
    expect(values).not.toContain("m_amu_b");
  });

  it("商户账号不取商户列表，新建弹窗没有所属游乐商户下拉", async () => {
    const calls: Call[] = [];
    renderPage(calls, { id: "u2", username: "amusement_shop", accountType: "staff", merchantId: "shop-1" });
    await waitFor(() => expect(screen.getByTestId("amusement-project-row-amuse-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("amusement-project-create-open"));
    await waitFor(() => expect(screen.getByTestId("amusement-project-name")).toBeTruthy());
    expect(screen.queryByTestId("amusement-project-merchant")).toBeNull();
    expect(calls.some((c) => c.url.includes("/api/v1/platform/merchants"))).toBe(false);
  });
});
