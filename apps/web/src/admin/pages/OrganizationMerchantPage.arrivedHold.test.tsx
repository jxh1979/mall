// 文件版本：V0.01
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { OrganizationMerchantPage } from "./OrganizationMerchantPage";
import { AdminApi } from "../client/adminClient";
import { VALUE_LABELS } from "../i18n/fieldLabels";
import type { AdminPageProps } from "../types";

// 第十八批 EI 段第 740 条 740-R4（BSM:1063「顺延后台配置时长（业务参数，按酒吧可配，出厂默认 1 小时，须同时配置上下限）」）：
// 酒吧商户行「到店顺延时长」入口，写法同「转台次数上限」——先读当前值（未配置按出厂 60 分钟），再按值、下限、上限三者同填 PUT。

const URL_PART = "/api/v1/platform/merchants/m-bar/arrived-hold-extension";
const MERCHANTS = [
  { id: "m-bar", project_id: "p-1", merchant_name: "酒吧丁", merchant_type: "bar", status: "active" },
  { id: "m-food", project_id: "p-1", merchant_name: "餐饮戊", merchant_type: "catering", status: "active" },
];

function envelope(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }), { status: 200, headers: { "content-type": "application/json" } });
}
function list(items: unknown[]): Response {
  return envelope({ items, page: 1, page_size: 500, total: items.length });
}

function renderPage() {
  const puts: { url: string; body: Record<string, unknown> }[] = [];
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if (init?.method === "PUT") {
      puts.push({ url, body: JSON.parse(String(init.body)) as Record<string, unknown> });
      return Promise.resolve(envelope({ merchant_id: "m-bar", value_minutes: 30, min_minutes: 10, max_minutes: 120, effective_minutes: 30 }));
    }
    if (url.includes(URL_PART)) return Promise.resolve(envelope({ merchant_id: "m-bar", value_minutes: null, min_minutes: null, max_minutes: null, effective_minutes: 60 }));
    return Promise.resolve(list(url.includes("/platform/merchants") ? MERCHANTS : []));
  }));
  const setActionResult = vi.fn();
  const setGlobalError = vi.fn();
  const props: AdminPageProps = { api: new AdminApi("test-token"), user: { id: "u1", username: "admin", accountType: "platform_admin" }, setActionResult, setGlobalError,
    effectivePermissions: { status: "ready", value: { grants: [], denies: [], wildcard: true } } };
  render(<OrganizationMerchantPage {...props} />);
  return { puts, setActionResult, setGlobalError };
}

async function openMenu(id: string) {
  await waitFor(() => expect(screen.queryByTestId(`merchant-actions-${id}`)).not.toBeNull(), { timeout: 3000 });
  fireEvent.click(screen.getByTestId(`merchant-actions-${id}`));
  await waitFor(() => expect(screen.queryByTestId(`merchant-archive-${id}`)).not.toBeNull());
}

describe("OrganizationMerchantPage 第 740 条到店顺延时长", () => {
  afterEach(() => { cleanup(); vi.unstubAllGlobals(); vi.restoreAllMocks(); });

  it("酒吧商户：先读当前值（未配置按出厂 60 分钟），再 PUT 值与上下限（蛇形键）", async () => {
    const prompt = vi.spyOn(window, "prompt").mockReturnValueOnce("30").mockReturnValueOnce("10").mockReturnValueOnce("120");
    const { puts, setActionResult } = renderPage();
    await openMenu("m-bar");
    await waitFor(() => expect(screen.queryByTestId("merchant-arrived-hold-extension-m-bar")?.textContent).toBe("到店顺延时长"));
    fireEvent.click(screen.getByTestId("merchant-arrived-hold-extension-m-bar"));

    await waitFor(() => expect(puts).toHaveLength(1));
    expect(prompt).toHaveBeenNthCalledWith(1, expect.stringContaining("未配置，按出厂 60 分钟"), "60");
    expect(puts[0]!.url).toContain(URL_PART);
    expect(puts[0]!.body).toMatchObject({ value_minutes: 30, min_minutes: 10, max_minutes: 120 });
    expect(puts[0]!.body.idempotency_key).toBeTruthy();
    await waitFor(() => expect(setActionResult).toHaveBeenCalledWith({ action: "merchant_arrived_hold_extension_configured", id: "m-bar" }));
    expect(VALUE_LABELS.merchant_arrived_hold_extension_configured).toBe("酒吧到店顺延时长已配置");
  });

  it("时长不在上下限内：提示改正，不发请求", async () => {
    vi.spyOn(window, "prompt").mockReturnValueOnce("200").mockReturnValueOnce("10").mockReturnValueOnce("120");
    const { puts, setGlobalError } = renderPage();
    await openMenu("m-bar");
    await waitFor(() => expect(screen.queryByTestId("merchant-arrived-hold-extension-m-bar")).not.toBeNull());
    fireEvent.click(screen.getByTestId("merchant-arrived-hold-extension-m-bar"));
    await waitFor(() => expect(setGlobalError).toHaveBeenCalledWith(expect.stringContaining("时长须在上下限内")));
    expect(puts).toHaveLength(0);
  });

  it("不是酒吧的商户没有这一项", async () => {
    renderPage();
    await openMenu("m-food");
    expect(screen.queryByTestId("merchant-arrived-hold-extension-m-food")).toBeNull();
    cleanup();
    renderPage();
    await openMenu("m-bar");
    expect(screen.queryByTestId("merchant-arrived-hold-extension-m-bar")).not.toBeNull();
  });
});
