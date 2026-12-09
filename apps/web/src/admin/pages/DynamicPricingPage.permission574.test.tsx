// 文件版本：V0.01
import { render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import { DynamicPricingPage } from "./DynamicPricingPage";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState } from "../types";

// 第十八批 DL 段第 574 条 574-R1、574-R2（规矩 36 同类推出：系统事先知道必被拒的先变灰；规矩 42：新建入口照常显示、不跟着藏）：
//   「＋ 新建定价规则」按 ticket.dynamic_pricing.manage、「价格仿真」按 ticket.dynamic_pricing.simulate 变灰，不隐藏。
const VIEW_ONLY = ["ticket.dynamic_pricing.view", "ticket.product.view"];

function renderPage(grants: string[]): void {
  const effectivePermissions: EffectivePermissionsState = { status: "ready", value: { grants, denies: [], wildcard: false } };
  const api = {
    get: vi.fn(async (path: string) => (path.startsWith("/api/v1/ticketing/ticket-types") ? { items: [{ id: "tt-1", ticketName: "日场票" }] } : [])),
    post: vi.fn(async () => ({})),
  } as unknown as AdminApiClient;
  const props: AdminPageProps = {
    api,
    user: { id: "u-viewer", username: "viewer", accountType: "staff" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions,
  };
  render(<DynamicPricingPage {...props} />);
}

function disabledOf(testId: string): boolean | undefined {
  return (screen.queryByTestId(testId) as HTMLButtonElement | null)?.disabled;
}

describe("DynamicPricingPage 写按钮按权限变灰（第 574 条）", () => {
  it("只有查看码：「＋ 新建定价规则」与「价格仿真」灰、不藏", async () => {
    renderPage(VIEW_ONLY);
    await waitFor(() => expect(disabledOf("dynamic-pricing-create-open")).toBe(true));
    await waitFor(() => expect(disabledOf("dynamic-pricing-simulate")).toBe(true));
    expect(screen.getByTestId("dynamic-pricing-create-open").getAttribute("title")).toBe("当前账号无此操作权限");
  });

  it("持 manage 与 simulate 码：两个按钮可点", async () => {
    renderPage([...VIEW_ONLY, "ticket.dynamic_pricing.manage", "ticket.dynamic_pricing.simulate"]);
    await waitFor(() => expect(disabledOf("dynamic-pricing-create-open")).toBe(false));
    await waitFor(() => expect(disabledOf("dynamic-pricing-simulate")).toBe(false));
  });
});
