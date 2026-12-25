// 文件版本：V0.02
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { OrganizationMerchantPage } from "./OrganizationMerchantPage";
import { AdminApi } from "../client/adminClient";
import { VALUE_LABELS } from "../i18n/fieldLabels";
import type { AdminPageProps } from "../types";

// 第 1100 条 1100-R12（BSM:2019「免单、需业务审批的退款、调账按可配置层级主管复核（业务参数，按酒吧可配，须同时配置上下限）」）：
// 酒吧商户行「账单调整复核层级」入口，写法同「到店顺延时长」——先读当前值，再依次问层级、下限、上限，三个一起 PUT。

const URL_PART = "/api/v1/platform/merchants/m-bar/adjustment-review-level";
const MENU = "merchant-adjustment-review-level-m-bar";
const MERCHANTS = [
  { id: "m-bar", project_id: "p-1", merchant_name: "酒吧丁", merchant_type: "bar", status: "active" },
  { id: "m-food", project_id: "p-1", merchant_name: "餐饮戊", merchant_type: "catering", status: "active" },
];

function envelope(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }), { status: 200, headers: { "content-type": "application/json" } });
}

function renderPage(current: { level: number | null; min_level: number | null; max_level: number | null } = { level: null, min_level: null, max_level: null }) {
  const puts: { url: string; body: Record<string, unknown> }[] = [];
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if (init?.method === "PUT") {
      puts.push({ url, body: JSON.parse(String(init.body)) as Record<string, unknown> });
      return Promise.resolve(envelope({ merchant_id: "m-bar", level: 2, min_level: 1, max_level: 3 }));
    }
    if (url.includes(URL_PART)) return Promise.resolve(envelope({ merchant_id: "m-bar", ...current }));
    const items = url.includes("/platform/merchants") ? MERCHANTS : [];
    return Promise.resolve(envelope({ items, page: 1, page_size: 500, total: items.length }));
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

async function clickReviewLevel() {
  await openMenu("m-bar");
  await waitFor(() => expect(screen.queryByTestId(MENU)?.textContent).toBe("账单调整复核层级"));
  fireEvent.click(screen.getByTestId(MENU));
}

describe("OrganizationMerchantPage 第 1100 条账单调整复核层级", () => {
  afterEach(() => { cleanup(); vi.unstubAllGlobals(); vi.restoreAllMocks(); });

  it("没配的酒吧：说明写清管什么、不管什么，层级、下限、上限三个一起送", async () => {
    const prompt = vi.spyOn(window, "prompt").mockReturnValueOnce("2").mockReturnValueOnce("1").mockReturnValueOnce("3");
    const { puts, setActionResult } = renderPage();
    await clickReviewLevel();

    await waitFor(() => expect(puts).toHaveLength(1));
    expect(prompt).toHaveBeenNthCalledWith(1, expect.stringContaining("账单退款、挂账等账单调整按这个层级逐级复核；退酒退款和超过个人额度的退款不按这个层级，事故免单固定由店长、夜班值班经理、娱乐平台公司负责人三方批"), "1");
    expect(prompt.mock.calls[0]![0]).not.toContain("免单、账单退款");
    expect(prompt).toHaveBeenNthCalledWith(1, expect.stringContaining("未配置，按上一级"), "1");
    expect(puts[0]!.url).toContain(URL_PART);
    expect(puts[0]!.body).toMatchObject({ level: 2, min_level: 1, max_level: 3 });
    expect(puts[0]!.body.idempotency_key).toBeTruthy();
    await waitFor(() => expect(setActionResult).toHaveBeenCalledWith({ action: "merchant_adjustment_review_level_configured", id: "m-bar" }));
    expect(VALUE_LABELS.merchant_adjustment_review_level_configured).toBe("账单调整复核层级已配置");
  });

  it("配过的带出当前值；填到上限那步取消，不发请求", async () => {
    const prompt = vi.spyOn(window, "prompt").mockReturnValueOnce("2").mockReturnValueOnce("1").mockReturnValueOnce(null);
    const { puts, setActionResult } = renderPage({ level: 2, min_level: 1, max_level: 3 });
    await clickReviewLevel();
    await waitFor(() => expect(prompt.mock.calls.map((call) => call[1])).toEqual(["2", "1", "3"]));
    expect(puts).toHaveLength(0);
    expect(setActionResult).not.toHaveBeenCalled();
  });

  it("层级填 4：提示改正，不发请求", async () => {
    vi.spyOn(window, "prompt").mockReturnValueOnce("4").mockReturnValueOnce("1").mockReturnValueOnce("4");
    const { puts, setGlobalError } = renderPage();
    await clickReviewLevel();
    await waitFor(() => expect(setGlobalError).toHaveBeenCalledWith(expect.stringContaining("层级须在上下限内")));
    expect(puts).toHaveLength(0);
  });

  it("不是酒吧的商户没有这一项", async () => {
    renderPage();
    await openMenu("m-bar");
    await waitFor(() => expect(screen.queryByTestId(MENU)).not.toBeNull());
    cleanup();
    renderPage();
    await openMenu("m-food");
    expect(screen.queryByTestId("merchant-adjustment-review-level-m-food")).toBeNull();
  });
});
