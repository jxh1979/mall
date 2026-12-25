// 文件版本：V0.02
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { TicketingPoliciesPage } from "./TicketingPoliciesPage";
import type { AdminApiClient, AdminPageProps, AdminUser, EffectivePermissionsState } from "../types";

// 第十八批 EN 段第 688 条 688-R1（ENUM:32「单一酒吧门票由对应酒吧商户定价、销售……酒吧通票由娱乐平台公司负责」；规矩 36；第 451 条「按钮是灰的，提示无权限，不藏」）：
//   商户账号（含派驻期内人员）看得到含本店权益的通票，但只能办本店的单一酒吧门票：通票的写按钮灰并写明谁能办，配价、配组合的票种下拉只列本店票。
//   认谁是商户账号以 GET /ticketing/pricing-scope 的 merchant_id 为准（派驻人员的登录信息里没有商户号）；adminClient 已 snake→camel，此处直接给 camelCase。
const HINT = "商户账号只能办理本店的单一酒吧门票；通票由娱乐平台公司等主管公司办理";
// 1215-R3（BSM:791「租赁经营的为承租老板，由其自行定价，平台不干预」；规矩 36、118）：没有商户号、又定不了价的人办不了别家酒吧的门票。
const BAR_HINT = "单一酒吧门票由本店办理；租赁店以外，娱乐平台公司也可以办理";
const PRICING_HINT = "单一酒吧门票的票价由本店老板改：有主理人的是主理人，租赁的是承租老板，自营的是指定的门店负责人；租赁店以外，娱乐平台公司也可以改";
const ALL: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
const PRINCIPAL: AdminUser = { id: "u-principal", username: "principal", accountType: "merchant", merchantId: "m-bar-1" };
const DISPATCHED: AdminUser = { id: "u-dispatched", username: "dispatched", accountType: "staff", merchantId: null };
const ADMIN: AdminUser = { id: "u-admin", username: "admin", accountType: "platform_admin", merchantId: null };

const TICKET = { weekdayPriceCent: 5000, weekendPriceCent: 5000, holidayPriceCent: 5000, stockQuantity: null, status: "published", deleteStatus: "none", refundable: false };
const ARCHIVED = { archivedAt: "2026-12-01T02:00:00Z", archivedBy: "u-ops", archiveReason: "下线" };
const TICKETS = [
  { id: "tt-own", ticketName: "一号吧门票", barId: "m-bar-1", ...TICKET },
  { id: "tt-pass", ticketName: "酒吧通票", barId: null, ...TICKET },
  { id: "tt-pass-draft", ticketName: "筹备通票", barId: null, ...TICKET, status: "draft" },
  { id: "tt-pass-arch", ticketName: "旧通票", barId: null, ...TICKET, ...ARCHIVED },
  { id: "tt-own-archived", ticketName: "一号吧旧门票", barId: "m-bar-1", ...TICKET, ...ARCHIVED },
  { id: "tt-lease", ticketName: "租赁吧门票", barId: "m-bar-2", ...TICKET },
  { id: "tt-lease-draft", ticketName: "租赁吧筹备票", barId: "m-bar-2", ...TICKET, status: "draft" },
];
const RULE = { variantType: "student", priceMode: "derive_from_calendar_price", discountRate: 80, weekdayPriceCent: null, status: "active", deleteStatus: "none" };
const RULES = [
  { id: "pr-own", ticketTypeId: "tt-own", ...RULE },
  { id: "pr-pass", ticketTypeId: "tt-pass", ...RULE },
  { id: "pr-pass-arch", ticketTypeId: "tt-pass", ...RULE, ...ARCHIVED },
  // 票种已存档、派生价没有单独存档：没勾「显示已存档」时票种不在表里，派生价行照样在。
  { id: "pr-hidden", ticketTypeId: "tt-own-archived", ...RULE },
  { id: "pr-pass-hidden", ticketTypeId: "tt-pass-arch", ...RULE },
];

function open(user: AdminUser, scope: unknown) {
  const write = vi.fn().mockResolvedValue({});
  const get = vi.fn(async (path: string) => {
    if (path === "/api/v1/ticketing/pricing-scope") {
      if (scope instanceof Error) throw scope;
      return scope;
    }
    if (path.startsWith("/api/v1/ticketing/ticket-types?")) return { items: path.endsWith("=true") ? TICKETS : TICKETS.filter((ticket) => !("archivedAt" in ticket)) };
    if (path.startsWith("/api/v1/ticketing/price-rules")) return { items: RULES };
    if (path === "/api/v1/platform/merchants") return { items: [{ id: "m-bar-1", merchantName: "一号吧", merchantType: "bar" }] };
    return { items: [] };
  });
  const api = { get, getPaged: vi.fn(async () => ({ items: [], total: 0, page: 1, size: 100 })), post: write, put: write } as unknown as AdminApiClient;
  const props: AdminPageProps = { api, user, setActionResult: vi.fn(), setGlobalError: vi.fn(), effectivePermissions: ALL };
  render(<TicketingPoliciesPage {...props} />);
  return { get, write };
}

const button = (testId: string) => screen.getByTestId(testId) as HTMLButtonElement;
const options = (select: HTMLElement) => Array.from(select.querySelectorAll("option")).map((option) => option.value).filter(Boolean);
const ticketSelects = () => [screen.getByTestId("combo-ticket-select"),
  within(screen.getByTestId("ticket-bind-form")).getByLabelText("票种"), screen.getByLabelText("派生票种")];

/** 展开行内「操作」下拉，返回该动作是不是灰的与悬停提示。 */
async function menuItem(trigger: string, item: string) {
  fireEvent.click(screen.getByTestId(trigger));
  await waitFor(() => expect(screen.queryByTestId(item)).not.toBeNull());
  const label = screen.getByTestId(item);
  return { disabled: label.closest("li")?.getAttribute("aria-disabled") === "true", title: label.getAttribute("title") };
}

describe("TicketingPoliciesPage 第十八批 EN 段 688-R1 商户账号办不了的通票按钮变灰", () => {
  afterEach(() => { vi.restoreAllMocks(); });

  it.each([
    ["本店主理人", PRINCIPAL, ["m-bar-1"]],
    ["派驻人员（登录信息没有商户号）", DISPATCHED, []],
    ["本店非主理人员工", { ...PRINCIPAL, id: "u-clerk" }, []],
  ])("%s：通票行的写按钮全灰并写明谁能办、点了不发请求，本店票照常可点", async (_who, user, barIds) => {
    const { get, write } = open(user, { allBars: false, barIds, merchantId: "m-bar-1" });
    await waitFor(() => expect((screen.queryByTestId("ticket-type-archive-tt-pass") as HTMLButtonElement | null)?.disabled).toBe(true));
    for (const key of ["ticket-type-archive", "ticket-type-sale-settings", "ticket-refundable-request"]) {
      expect(button(`${key}-tt-pass`).disabled).toBe(true);
      expect(button(`${key}-tt-pass`).getAttribute("title")).toBe(HINT);
      expect(button(`${key}-tt-own`).disabled).toBe(false);
      fireEvent.click(button(`${key}-tt-pass`));
    }
    for (const item of ["ticket-type-publish-tt-pass-draft", "ticket-type-archive-tt-pass-draft"]) {
      expect(await menuItem("ticket-type-actions-tt-pass-draft", item)).toEqual({ disabled: true, title: HINT });
    }
    expect(screen.queryByTestId("ticket-type-actions-tt-pass-arch")).toBeNull();
    fireEvent.click(within(screen.getByTestId("ticket-catalog-show-archived")).getByRole("checkbox"));
    await waitFor(() => expect(get.mock.calls.some((call) => call[0] === "/api/v1/ticketing/price-rules?includeArchived=true")).toBe(true));
    await new Promise((resolve) => setTimeout(resolve, 0));
    await waitFor(() => expect(screen.queryByTestId("ticket-type-actions-tt-pass-arch")).not.toBeNull());
    for (const item of ["ticket-type-unarchive-tt-pass-arch", "ticket-type-delete-request-tt-pass-arch"]) {
      expect(await menuItem("ticket-type-actions-tt-pass-arch", item)).toEqual({ disabled: true, title: HINT });
      fireEvent.click(screen.getByTestId(item));
    }
    expect(write).not.toHaveBeenCalled();
  });

  it("娱乐平台公司的人：租赁店的票改价、上架、存档、售卖设置、申请可退、组合配置、最低赠酒杯数、绑定权益全灰并写明谁能办、点了不发请求；其余酒吧的票和通票照常可点", async () => {
    const { write } = open({ id: "u-ent", username: "ent", accountType: "staff", merchantId: null }, { allBars: false, barIds: ["m-bar-1"], merchantId: null });
    await waitFor(() => expect((screen.queryByTestId("ticket-type-archive-tt-lease") as HTMLButtonElement | null)?.disabled).toBe(true));
    for (const key of ["ticket-type-archive", "ticket-type-sale-settings", "ticket-refundable-request"]) {
      expect(button(`${key}-tt-lease`).disabled).toBe(true);
      expect(button(`${key}-tt-lease`).getAttribute("title")).toBe(BAR_HINT);
      fireEvent.click(button(`${key}-tt-lease`));
      expect(button(`${key}-tt-own`).disabled).toBe(false);
      expect(button(`${key}-tt-pass`).disabled).toBe(false);
    }
    for (const item of ["ticket-type-publish-tt-lease-draft", "ticket-type-archive-tt-lease-draft"]) {
      expect(await menuItem("ticket-type-actions-tt-lease-draft", item)).toEqual({ disabled: true, title: BAR_HINT });
      fireEvent.click(screen.getByTestId(item));
    }
    fireEvent.change(screen.getByTestId("combo-ticket-select"), { target: { value: "tt-lease" } });
    await waitFor(() => expect(button("combo-pricing-save").disabled).toBe(true));
    expect(button("combo-pricing-save").getAttribute("title")).toBe(PRICING_HINT);
    const bindTicket = within(screen.getByTestId("ticket-bind-form")).getByLabelText("票种");
    fireEvent.change(bindTicket, { target: { value: "tt-lease" } });
    // 组合配置逐条先建权益模板再绑定，点了才被拒会留下没人用的模板。
    const writes = ["combo-submit", "combo-gift-floor-save", "ticket-bind-submit"];
    for (const key of writes) {
      await waitFor(() => expect(button(key).disabled).toBe(true));
      expect(button(key).getAttribute("title")).toBe(BAR_HINT);
      fireEvent.click(button(key));
    }
    for (const ticket of ["tt-own", "tt-pass"]) {
      fireEvent.change(screen.getByTestId("combo-ticket-select"), { target: { value: ticket } });
      fireEvent.change(bindTicket, { target: { value: ticket } });
      for (const key of ["combo-pricing-save", ...writes]) await waitFor(() => expect(button(key).disabled).toBe(false));
    }
    expect(write).not.toHaveBeenCalled();
  });

  it("店长：本店票改价灰并写明，上架、存档照常可点", async () => {
    open({ ...PRINCIPAL, id: "u-clerk" }, { allBars: false, barIds: [], merchantId: "m-bar-1" });
    await waitFor(() => expect(options(screen.getByTestId("combo-ticket-select"))).toEqual(["tt-own"]));
    fireEvent.change(screen.getByTestId("combo-ticket-select"), { target: { value: "tt-own" } });
    await waitFor(() => expect(button("combo-pricing-save").disabled).toBe(true));
    expect(button("combo-pricing-save").getAttribute("title")).toBe(PRICING_HINT);
    expect(button("ticket-type-archive-tt-own").disabled).toBe(false);
  });

  it("商户账号：组合配置、通票组装、派生价三处票种下拉只列本店票；没选票种时新建派生价不灰", async () => {
    open(PRINCIPAL, { allBars: false, barIds: ["m-bar-1"], merchantId: "m-bar-1" });
    await waitFor(() => expect(options(screen.getByTestId("combo-ticket-select"))).toEqual(["tt-own"]));
    for (const select of ticketSelects()) expect(options(select)).toEqual(["tt-own"]);
    expect(button("price-rule-create").disabled).toBe(false);
  });

  it("商户账号：通票派生价的存档、取消存档、申请删除灰并写明，票种已存档的同样灰；本店票的（含已存档的）照旧", async () => {
    open(PRINCIPAL, { allBars: false, barIds: ["m-bar-1"], merchantId: "m-bar-1" });
    await waitFor(() => expect((screen.queryByTestId("price-rule-archive-pr-pass") as HTMLButtonElement | null)?.disabled).toBe(true));
    expect(button("price-rule-archive-pr-pass").getAttribute("title")).toBe(HINT);
    expect(button("price-rule-archive-pr-pass-hidden").disabled).toBe(true);
    expect(button("price-rule-archive-pr-pass-hidden").getAttribute("title")).toBe(HINT);
    for (const item of ["price-rule-unarchive-pr-pass-arch", "price-rule-delete-request-pr-pass-arch"]) {
      expect(await menuItem("price-rule-actions-pr-pass-arch", item)).toEqual({ disabled: true, title: HINT });
    }
    expect(button("price-rule-archive-pr-own").disabled).toBe(false);
    expect(button("price-rule-archive-pr-hidden").disabled).toBe(false);
  });

  it.each([
    ["平台管理员", { allBars: true, barIds: [], merchantId: null }],
    ["读不到范围", new Error("没有 ticket.product.view")],
  ])("%s：不收窄", async (_who, scope) => {
    const { get } = open(ADMIN, scope);
    await waitFor(() => expect(screen.queryByTestId("ticket-type-archive-tt-pass")).not.toBeNull());
    await waitFor(() => expect(get.mock.calls.some((call) => call[0] === "/api/v1/ticketing/pricing-scope")).toBe(true));
    await new Promise((resolve) => setTimeout(resolve, 0));
    for (const key of ["ticket-type-archive", "ticket-type-sale-settings", "ticket-refundable-request"]) {
      expect(button(`${key}-tt-pass`).disabled).toBe(false);
      expect(button(`${key}-tt-lease`).disabled).toBe(false);
    }
    expect(button("price-rule-archive-pr-pass").disabled).toBe(false);
    for (const select of ticketSelects()) expect(options(select)).toEqual(["tt-own", "tt-pass", "tt-pass-draft", "tt-lease", "tt-lease-draft"]);
  });
});
