// 文件版本：V0.03
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { ArchivedContentPage } from "./ArchivedContentPage";
import { DynamicPricingPage } from "./DynamicPricingPage";
import { TicketingPoliciesPage } from "./TicketingPoliciesPage";
import type { AdminApiClient, AdminPageProps, AdminUser, EffectivePermissionsState } from "../types";

// 第十八批 DL 段 JDL-24（规矩 36 同类推出：系统事先知道必被拒的先变灰并写明该走哪条路；第 615 条、规矩 57）：页面读 GET /api/v1/ticketing/pricing-scope
//   （getTicketPricingScope；adminClient 已 snake→camel，此处直接 mock api.get 给 camelCase），单一酒吧门票本人定不了价的，建票提交、改价、新建派生价、
//   派生价存档／取消存档／申请删除、动态价新建提交与发布、已存档内容页恢复派生价一律变灰并写明谁能办；通票与读不到范围时照旧。
const HINT = "单一酒吧门票的票价由本店老板改：有主理人的是主理人，租赁的是承租老板，自营的是指定的门店负责人；租赁店以外，娱乐平台公司也可以改";
const ALL: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
// 娱乐平台公司的人：只能给一号吧（域主管公司是本公司）定价。
const ENT: AdminUser = { id: "u-ent", username: "ent", accountType: "staff", merchantId: null };
const SCOPE = { allBars: false, barIds: ["m-bar-1"] };

const MERCHANTS = [
  { id: "m-bar-1", merchantName: "一号吧", merchantType: "bar" },
  { id: "m-bar-2", merchantName: "二号吧", merchantType: "bar" },
];
const PRICES = { weekdayPriceCent: 5000, weekendPriceCent: 5000, holidayPriceCent: 5000, stockQuantity: null, status: "published", deleteStatus: "none" };
const TICKETS = [
  { id: "tt-own", ticketName: "一号吧门票", barId: "m-bar-1", ...PRICES },
  { id: "tt-other", ticketName: "二号吧门票", barId: "m-bar-2", ...PRICES },
  { id: "tt-pass", ticketName: "酒吧通票", barId: null, ...PRICES },
  { id: "tt-pass-arch", ticketName: "旧通票", barId: null, ...PRICES, archivedAt: "2026-12-01T02:00:00Z" },
  { id: "tt-own-arch", ticketName: "一号吧旧门票", barId: "m-bar-1", ...PRICES, archivedAt: "2026-12-01T02:00:00Z" },
];
const RULE = { variantType: "student", priceMode: "derive_from_calendar_price", discountRate: 80, weekdayPriceCent: null, status: "active", deleteStatus: "none" };
const ARCHIVED = { archivedAt: "2026-12-01T02:00:00Z", archivedBy: "u-ops", archiveReason: "下线" };
const RULES = [
  { id: "pr-own", ticketTypeId: "tt-own", ...RULE },
  { id: "pr-other", ticketTypeId: "tt-other", ...RULE },
  { id: "pr-own-arch", ticketTypeId: "tt-own", ...RULE, ...ARCHIVED },
  { id: "pr-other-arch", ticketTypeId: "tt-other", ...RULE, ...ARCHIVED },
];
const DYNAMIC = { salesChannel: "web", priority: 10, adjustmentType: "percent_delta", adjustmentRate: 10, status: "draft", effectiveFrom: "2026-12-01", effectiveTo: "2026-12-31" };
const DYNAMIC_RULES = [
  { id: "dr-other", ruleName: "二号吧周末上浮", ticketTypeId: "tt-other", ...DYNAMIC },
  { id: "dr-own", ruleName: "一号吧周末上浮", ticketTypeId: "tt-own", ...DYNAMIC },
  { id: "dr-pass", ruleName: "通票周末上浮", ticketTypeId: "tt-pass", ...DYNAMIC },
  { id: "dr-pass-arch", ruleName: "旧通票周末上浮", ticketTypeId: "tt-pass-arch", ...DYNAMIC },
];

function makeApi(scope: unknown = SCOPE) {
  const post = vi.fn().mockResolvedValue({});
  const get = vi.fn(async (path: string) => {
    if (path === "/api/v1/ticketing/pricing-scope") {
      if (scope instanceof Error) throw scope;
      return scope;
    }
    if (path.startsWith("/api/v1/ticketing/ticket-types?")) return { items: path.endsWith("=true") ? TICKETS : TICKETS.filter((ticket) => !("archivedAt" in ticket)) };
    if (path.startsWith("/api/v1/ticketing/price-rules")) return { items: RULES };
    if (path.startsWith("/api/v1/ticketing/dynamic-pricing-rules")) return DYNAMIC_RULES;
    if (path === "/api/v1/platform/merchants") return { items: MERCHANTS };
    return { items: [] };
  });
  const api = {
    get,
    getPaged: vi.fn(async () => ({ items: [], total: 0, page: 1, size: 100 })),
    post,
    put: vi.fn(async () => ({})),
  } as unknown as AdminApiClient;
  return { api, get, post };
}

function props(api: AdminApiClient, user: AdminUser = ENT): AdminPageProps {
  return { api, user, setActionResult: vi.fn(), setGlobalError: vi.fn(), effectivePermissions: ALL };
}

function button(testId: string): HTMLButtonElement {
  return screen.getByTestId(testId) as HTMLButtonElement;
}

/** 等页面读到定价范围（被动 effect 落定）。 */
async function scopeRead(get: { mock: { calls: unknown[][] } }): Promise<void> {
  await waitFor(() => expect(get.mock.calls.some((call) => call[0] === "/api/v1/ticketing/pricing-scope")).toBe(true));
  await new Promise((resolve) => setTimeout(resolve, 0));
}

describe("单一酒吧门票定价按钮预先变灰（JDL-24）", () => {
  afterEach(() => {
    vi.restoreAllMocks();
    window.history.replaceState({}, "", "/");
  });

  it("票务策略建票向导：选了本人定不了价的酒吧，提交灰并写明；换成能定价的酒吧照常", async () => {
    const { api } = makeApi();
    render(<TicketingPoliciesPage {...props(api)} />);
    await waitFor(() => expect(screen.queryByTestId("ticket-create-open")).not.toBeNull());
    fireEvent.click(screen.getByTestId("ticket-create-open"));
    await waitFor(() => expect(screen.getByTestId("ticket-bar-select").textContent).toContain("二号吧"));
    fireEvent.change(screen.getByTestId("ticket-bar-select"), { target: { value: "m-bar-2" } });
    await waitFor(() => expect(screen.queryByTestId("ticket-policy-blocked")?.textContent).toBe(HINT));
    fireEvent.change(screen.getByTestId("ticket-weekday-price"), { target: { value: "60" } });
    fireEvent.change(screen.getByTestId("ticket-weekend-price"), { target: { value: "60" } });
    fireEvent.change(screen.getByTestId("ticket-holiday-price"), { target: { value: "60" } });
    fireEvent.click(screen.getByTestId("ticket-create-draft-only"));
    fireEvent.click(screen.getByTestId("ticket-policy-next"));
    await waitFor(() => expect(button("ticket-publish").disabled).toBe(true));
    expect(button("ticket-publish").getAttribute("title")).toBe(HINT);

    fireEvent.click(screen.getByTestId("ticket-policy-prev"));
    fireEvent.change(screen.getByTestId("ticket-bar-select"), { target: { value: "m-bar-1" } });
    await waitFor(() => expect(screen.queryByTestId("ticket-policy-blocked")).toBeNull());
    fireEvent.click(screen.getByTestId("ticket-policy-next"));
    await waitFor(() => expect(button("ticket-publish").disabled).toBe(false));
  });

  it("挂店账号（本店非主理人或派驻期内）：建票向导一打开本店就定不了价，提交灰并写明", async () => {
    const { api } = makeApi({ allBars: false, barIds: [] });
    render(<TicketingPoliciesPage {...props(api, { id: "u-clerk", username: "clerk", accountType: "staff", merchantId: "m-bar-2" })} />);
    await waitFor(() => expect(screen.queryByTestId("ticket-create-open")).not.toBeNull());
    fireEvent.click(screen.getByTestId("ticket-create-open"));
    await waitFor(() => expect(screen.queryByTestId("ticket-policy-blocked")?.textContent).toBe(HINT));
  });

  it("改价与新建派生价：别店单一酒吧门票灰并写明，本店票与通票可点", async () => {
    const { api } = makeApi();
    render(<TicketingPoliciesPage {...props(api)} />);
    await waitFor(() => expect(screen.getByTestId("combo-ticket-select").textContent).toContain("二号吧门票"));
    fireEvent.change(screen.getByTestId("combo-ticket-select"), { target: { value: "tt-other" } });
    await waitFor(() => expect(button("combo-pricing-save").disabled).toBe(true));
    expect(button("combo-pricing-save").getAttribute("title")).toBe(HINT);
    fireEvent.change(screen.getByTestId("combo-ticket-select"), { target: { value: "tt-own" } });
    await waitFor(() => expect(button("combo-pricing-save").disabled).toBe(false));
    fireEvent.change(screen.getByTestId("combo-ticket-select"), { target: { value: "tt-pass" } });
    await waitFor(() => expect(button("combo-pricing-save").disabled).toBe(false));

    fireEvent.change(screen.getByLabelText("派生票种"), { target: { value: "tt-other" } });
    await waitFor(() => expect(button("price-rule-create").disabled).toBe(true));
    expect(button("price-rule-create").getAttribute("title")).toBe(HINT);
    fireEvent.change(screen.getByLabelText("派生票种"), { target: { value: "tt-pass" } });
    await waitFor(() => expect(button("price-rule-create").disabled).toBe(false));
  });

  it("派生价存档、取消存档、申请删除：别店单一酒吧门票的派生价灰并写明、点了不发请求，本店的可点", async () => {
    const { api, post } = makeApi();
    render(<TicketingPoliciesPage {...props(api)} />);
    await waitFor(() => expect((screen.queryByTestId("price-rule-archive-pr-other") as HTMLButtonElement | null)?.disabled).toBe(true));
    expect(button("price-rule-archive-pr-other").getAttribute("title")).toBe(HINT);
    expect(button("price-rule-archive-pr-own").disabled).toBe(false);

    fireEvent.click(screen.getByTestId("price-rule-actions-pr-other-arch"));
    await waitFor(() => expect(screen.queryByTestId("price-rule-unarchive-pr-other-arch")).not.toBeNull());
    for (const testId of ["price-rule-unarchive-pr-other-arch", "price-rule-delete-request-pr-other-arch"]) {
      expect(screen.getByTestId(testId).closest("li")?.getAttribute("aria-disabled")).toBe("true");
      expect(screen.getByTestId(testId).getAttribute("title")).toBe(HINT);
    }
    fireEvent.click(screen.getByTestId("price-rule-unarchive-pr-other-arch"));
    expect(post.mock.calls.some((call) => String(call[0]).includes("/price-rules/pr-other-arch/"))).toBe(false);

    fireEvent.click(screen.getByTestId("price-rule-actions-pr-own-arch"));
    await waitFor(() => expect(screen.queryByTestId("price-rule-unarchive-pr-own-arch")).not.toBeNull());
    expect(screen.getByTestId("price-rule-unarchive-pr-own-arch").closest("li")?.getAttribute("aria-disabled")).not.toBe("true");
  });

  it("读不到定价范围或可给全部酒吧定价（平台管理员、最高权限）：保持现状，不变灰", async () => {
    for (const scope of [new Error("没有 ticket.product.view"), { allBars: true, barIds: [] }]) {
      const { api, get } = makeApi(scope);
      const { unmount } = render(<TicketingPoliciesPage {...props(api)} />);
      await waitFor(() => expect(screen.queryByTestId("price-rule-archive-pr-other")).not.toBeNull());
      await scopeRead(get);
      expect(button("price-rule-archive-pr-other").disabled).toBe(false);
      unmount();
    }
  });

  it("动态定价页：选中规则属别店单一酒吧门票，发布灰并写明；新建选了别店票，提交灰并写明", async () => {
    const { api } = makeApi();
    render(<DynamicPricingPage {...props(api)} />);
    await waitFor(() => expect((screen.queryByTestId("dynamic-pricing-publish") as HTMLButtonElement | null)?.disabled).toBe(true));
    expect(button("dynamic-pricing-publish").getAttribute("title")).toBe(HINT);
    fireEvent.click(screen.getByTestId("dynamic-pricing-select-dr-own"));
    await waitFor(() => expect(button("dynamic-pricing-publish").disabled).toBe(false));

    fireEvent.click(screen.getByTestId("dynamic-pricing-create-open"));
    await waitFor(() => expect(screen.getByTestId("dynamic-pricing-ticket-type").textContent).toContain("二号吧门票"));
    fireEvent.change(screen.getByTestId("dynamic-pricing-ticket-type"), { target: { value: "tt-other" } });
    await waitFor(() => expect(screen.queryByTestId("dynamic-pricing-guided-blocked")?.textContent).toBe(HINT));
    fireEvent.click(screen.getByTestId("dynamic-pricing-guided-next"));
    await waitFor(() => expect(button("dynamic-pricing-create").disabled).toBe(true));
    expect(button("dynamic-pricing-create").getAttribute("title")).toBe(HINT);

    fireEvent.click(screen.getByTestId("dynamic-pricing-guided-prev"));
    fireEvent.change(screen.getByTestId("dynamic-pricing-ticket-type"), { target: { value: "tt-own" } });
    await waitFor(() => expect(screen.queryByTestId("dynamic-pricing-guided-blocked")).toBeNull());
    fireEvent.click(screen.getByTestId("dynamic-pricing-guided-next"));
    await waitFor(() => expect(button("dynamic-pricing-create").disabled).toBe(false));
  });

  // 第十八批 EN 段 688-R1：商户账号（范围里带 merchantId）办不了通票。
  it("商户账号的动态定价页：选中规则属通票（含已存档的），发布灰并写明谁能办；新建的票种下拉只列本店没存档的票，没选票种时不提示", async () => {
    const { api } = makeApi({ ...SCOPE, merchantId: "m-bar-1" });
    render(<DynamicPricingPage {...props(api, { id: "u-principal", username: "principal", accountType: "merchant", merchantId: "m-bar-1" })} />);
    await waitFor(() => expect(screen.queryByTestId("dynamic-pricing-select-dr-pass")).not.toBeNull());
    for (const rule of ["dr-pass", "dr-pass-arch"]) {
      fireEvent.click(screen.getByTestId(`dynamic-pricing-select-${rule}`));
      await waitFor(() => expect(button("dynamic-pricing-publish").disabled).toBe(true));
      expect(button("dynamic-pricing-publish").getAttribute("title")).toBe("商户账号只能办理本店的单一酒吧门票；通票由娱乐平台公司等主管公司办理");
      fireEvent.click(screen.getByTestId("dynamic-pricing-select-dr-own"));
      await waitFor(() => expect(button("dynamic-pricing-publish").disabled).toBe(false));
    }

    fireEvent.click(screen.getByTestId("dynamic-pricing-create-open"));
    await waitFor(() => expect(Array.from(screen.getByTestId("dynamic-pricing-ticket-type").querySelectorAll("option")).map((option) => option.value))
      .toEqual(["", "tt-own"]));
    expect(screen.queryByTestId("dynamic-pricing-guided-blocked")).toBeNull();
  });

  it("已存档内容页恢复派生价：别店单一酒吧门票的派生价灰并写明，本店的可点", async () => {
    const { api } = makeApi();
    render(<ArchivedContentPage {...props(api)} />);
    await waitFor(() => expect(screen.getByTestId("archived-content-category").textContent).toContain("票价规则"));
    fireEvent.change(screen.getByTestId("archived-content-category"), { target: { value: "price-rules" } });
    await waitFor(() => expect((screen.queryByTestId("archived-content-restore-pr-other-arch") as HTMLButtonElement | null)?.disabled).toBe(true));
    expect(button("archived-content-restore-pr-other-arch").getAttribute("title")).toBe(HINT);
    expect(button("archived-content-restore-pr-own-arch").disabled).toBe(false);
  });
});
