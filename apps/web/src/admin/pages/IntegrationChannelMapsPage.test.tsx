import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { IntegrationChannelMapsPage } from "./IntegrationChannelMapsPage";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState } from "../types";

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

const TICKET_MAPS = [
  {
    id: "map-1", providerCode: "meituan-groupbuy", channel: "meituan", externalProductId: "mt-prod-1",
    ticketTypeId: "tt_pass", priceRuleId: "rule_groupbuy", status: "active",
  },
];
const TICKET_TYPES = [
  { id: "tt_pass", ticketName: "周末通票", deleteStatus: "none" },
  { id: "tt_bar", ticketName: "单店酒吧票", deleteStatus: "none" },
  { id: "tt_gone", ticketName: "待删的票", deleteStatus: "pending" },
];
const rule = (id: string, ticketTypeId: string, over = {}) => ({ id, ticketTypeId, variantType: "channel", priceMode: "fixed_price",
  discountRate: null, weekdayPriceCent: 38800, adjustmentAmountCent: null, deleteStatus: "none", ...over });
const PRICE_RULES = [
  rule("rule_groupbuy", "tt_pass"),
  rule("rule_member", "tt_pass", { variantType: "member", priceMode: "derive_from_calendar_price", discountRate: 80, weekdayPriceCent: null }),
  rule("rule_gone", "tt_pass", { deleteStatus: "pending" }),
  rule("rule_bar", "tt_bar"),
];
const STORE_MAPS = [
  {
    id: "smap-1", providerCode: "meituan-groupbuy", channel: "douyin", externalStoreId: "dy-store-1",
    merchantId: "mch_bar_1", status: "inactive",
  },
  {
    id: "smap-2", providerCode: "meituan-groupbuy", channel: "douyin", externalStoreId: "dy-store-2",
    merchantId: "mch_bar_2", projectId: "prj_b", status: "active",
  },
  {
    id: "smap-3", providerCode: "meituan-groupbuy", channel: "douyin", externalStoreId: "dy-store-3",
    merchantId: "mch_bar_3", projectId: "prj_gone", status: "active",
  },
];

const LISTS: Record<string, unknown> = {
  "/api/v1/integration/channel-ticket-type-maps": TICKET_MAPS,
  "/api/v1/integration/channel-store-maps": STORE_MAPS,
  "/api/v1/ticketing/ticket-types": TICKET_TYPES,
  "/api/v1/ticketing/price-rules": PRICE_RULES,
  "/api/v1/platform/projects": [{ id: "prj_a", name: "城东综合体" }, { id: "prj_b", name: "城西综合体" }],
};

function makeApi(): AdminApiClient {
  return {
    get: vi.fn().mockImplementation((url: string) => Promise.resolve(LISTS[url])),
    post: vi.fn().mockResolvedValue({}),
    put: vi.fn().mockResolvedValue({}),
    patch: vi.fn().mockResolvedValue({}),
    delete: vi.fn().mockResolvedValue({}),
  } as unknown as AdminApiClient;
}

function renderPage(api: AdminApiClient = makeApi(), effectivePermissions = ADMIN_PERMS): AdminApiClient {
  const props: AdminPageProps = {
    api,
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions,
  } as unknown as AdminPageProps;
  render(<IntegrationChannelMapsPage {...props} />);
  return api;
}

/** 登记一条门店映射，返回发出去的内容。 */
async function saveStoreMap(api: AdminApiClient, projectId?: string) {
  fireEvent.change(screen.getByTestId("store-map-provider"), { target: { value: "meituan-groupbuy" } });
  fireEvent.change(screen.getByTestId("store-map-store"), { target: { value: "dy-store-9" } });
  fireEvent.change(screen.getByTestId("store-map-merchant"), { target: { value: "mch_chain" } });
  if (projectId) {
    fireEvent.change(screen.getByTestId("store-map-project"), { target: { value: projectId } });
  }
  fireEvent.click(screen.getByTestId("store-map-save"));
  await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/integration/channel-store-maps",
    expect.objectContaining({ external_store_id: "dy-store-9", merchant_id: "mch_chain" })));
  return vi.mocked(api.post).mock.calls[0]?.[1] as Record<string, unknown>;
}

const optionsOf = (testId: string) =>
  Array.from(screen.getByTestId(testId).querySelectorAll("option")).map((option) => `${option.value}=${option.textContent}`);

describe("IntegrationChannelMapsPage 渠道映射维护（批6）", () => {
  afterEach(() => {
    vi.restoreAllMocks();
  });

  it("两张映射表渲染，渠道/状态全中文", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("ticket-map-row-mt-prod-1")).toBeTruthy());
    const ticketTable = screen.getByTestId("ticket-map-table").textContent ?? "";
    expect(ticketTable).toContain("美团");
    expect(ticketTable).toContain("生效");
    expect(ticketTable).toContain("周末通票");
    expect(ticketTable).toContain("渠道价 · 固定价 ¥388.00");
    const storeTable = screen.getByTestId("store-map-table").textContent ?? "";
    expect(storeTable).toContain("抖音");
    expect(storeTable).toContain("已停用");
    expect(storeTable).not.toContain("inactive");
  });

  it("登记票种映射：必填校验 + 提交走 channel-ticket-type-maps 端点", async () => {
    const api = renderPage();
    await waitFor(() => expect(screen.getByTestId("ticket-map-form")).toBeTruthy());
    // 空表单 → 中文必填提示，不发请求。
    fireEvent.click(screen.getByTestId("ticket-map-save"));
    await waitFor(() => expect(screen.getByTestId("channel-maps-error").textContent).toContain("必填"));
    expect(api.post).not.toHaveBeenCalled();
    // 填齐 → 提交。
    fireEvent.change(screen.getByTestId("ticket-map-provider"), { target: { value: "meituan-groupbuy" } });
    fireEvent.change(screen.getByTestId("ticket-map-product"), { target: { value: "mt-prod-2" } });
    fireEvent.change(screen.getByTestId("ticket-map-ticket-type"), { target: { value: "tt_bar" } });
    fireEvent.click(screen.getByTestId("ticket-map-save"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith(
      "/api/v1/integration/channel-ticket-type-maps",
      expect.objectContaining({ external_product_id: "mt-prod-2", ticket_type_id: "tt_bar", price_rule_id: null }),
    ));
  });

  // 第 1211 条（ENUM:257「在本综合体内」）：在几个综合体经营的商户，登记门店时选它在哪个综合体。
  it("门店映射：选了所在综合体就随请求提交，表里显示名称、取不到名称的显示编号", async () => {
    const api = renderPage();
    await waitFor(() => expect(screen.queryByTestId("store-map-project")?.textContent ?? "").toContain("城西综合体"));
    expect(screen.getByTestId("store-map-row-dy-store-2").textContent).toContain("城西综合体");
    expect(screen.getByTestId("store-map-row-dy-store-3").textContent).toContain("prj_gone");
    expect(await saveStoreMap(api, "prj_b")).toMatchObject({ project_id: "prj_b" });
  });

  it("门店映射：没选综合体，请求里没有这一项", async () => {
    const api = renderPage();
    await waitFor(() => expect(screen.queryByTestId("store-map-project")?.textContent ?? "").toContain("只在一个综合体经营的可不选"));
    expect(await saveStoreMap(api)).not.toHaveProperty("project_id");
  });

  it("综合体清单取不到：页面照常用，照样登记", async () => {
    const api = makeApi();
    const get = vi.mocked(api.get).getMockImplementation()!;
    vi.mocked(api.get).mockImplementation((url: string) => url === "/api/v1/platform/projects" ? Promise.reject(new Error("读取失败")) : get(url));
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("store-map-project")?.querySelectorAll("option").length).toBe(1));
    expect(await saveStoreMap(api)).not.toHaveProperty("project_id");
    expect(screen.queryByTestId("channel-maps-error")).toBeNull();
  });

  // 第 1196 条：配错了要等客人付完钱、订单回流时才报错，改成从列表里选；价格规则只列所选票种的。
  it("票种与价格规则从列表选：只列所选票种的规则，换票种清空规则，不指定规则按门市价", async () => {
    const api = renderPage();
    await waitFor(() => expect(optionsOf("ticket-map-ticket-type")).toEqual(["=请选择本地票种", "tt_pass=周末通票", "tt_bar=单店酒吧票"]));
    expect(optionsOf("ticket-map-price-rule")).toEqual(["=门市价（不指定价格规则）"]);

    const pick = (testId: string, value: string) => fireEvent.change(screen.getByTestId(testId), { target: { value } });
    pick("ticket-map-provider", "meituan-groupbuy");
    pick("ticket-map-product", "mt-prod-3");
    pick("ticket-map-ticket-type", "tt_pass");
    expect(optionsOf("ticket-map-price-rule")).toEqual(["=门市价（不指定价格规则）", "rule_groupbuy=渠道价 · 固定价 ¥388.00",
      "rule_member=会员价 · 按基础价折扣 80%"]);
    pick("ticket-map-price-rule", "rule_groupbuy");
    expect(screen.getByTestId<HTMLSelectElement>("ticket-map-price-rule").value).toBe("rule_groupbuy");
    pick("ticket-map-ticket-type", "tt_bar");
    expect(screen.getByTestId<HTMLSelectElement>("ticket-map-price-rule").value).toBe("");
    pick("ticket-map-ticket-type", "tt_pass");
    expect(screen.getByTestId<HTMLSelectElement>("ticket-map-price-rule").value).toBe("");
    pick("ticket-map-price-rule", "rule_member");
    fireEvent.click(screen.getByTestId("ticket-map-save"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/integration/channel-ticket-type-maps",
      expect.objectContaining({ external_product_id: "mt-prod-3", ticket_type_id: "tt_pass", price_rule_id: "rule_member" })));
  });

  it("没有票种、价格规则查看权限：不取这两份列表，照旧手填编号也能登记", async () => {
    const api = renderPage(undefined, { status: "ready", value: { grants: ["integration.channel_store_map.manage"], denies: [], wildcard: false } });
    await waitFor(() => expect(screen.queryByTestId("ticket-map-row-mt-prod-1")?.textContent ?? "").toContain("tt_passrule_groupbuy"));
    expect(api.get).not.toHaveBeenCalledWith(expect.stringContaining("/ticketing/"));
    expect(screen.getByTestId("ticket-map-ticket-type").tagName).toBe("INPUT");
    for (const [testId, value] of [["provider", "meituan-groupbuy"], ["product", "mt-prod-4"], ["ticket-type", "tt_typed"], ["price-rule", "rule_typed"]]) {
      fireEvent.change(screen.getByTestId(`ticket-map-${testId}`), { target: { value } });
    }
    fireEvent.click(screen.getByTestId("ticket-map-save"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/integration/channel-ticket-type-maps",
      expect.objectContaining({ ticket_type_id: "tt_typed", price_rule_id: "rule_typed" })));
  });

  // 第十八批 AO 段第 251 条 251-R2（BSM:576「存档及删除都需要填写理由」）：停用理由由操作人填写，不再写死。
  it("停用票种映射：弹窗填的理由随 archive 请求提交", async () => {
    vi.spyOn(window, "prompt").mockReturnValue("渠道下架");
    const api = renderPage();
    await waitFor(() => expect(screen.getByTestId("ticket-map-archive-mt-prod-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("ticket-map-archive-mt-prod-1"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith(
      "/api/v1/integration/channel-ticket-type-maps/map-1/archive",
      expect.objectContaining({ reason: "渠道下架" }),
    ));
  });

  it("停用弹窗取消：不提交", async () => {
    vi.spyOn(window, "prompt").mockReturnValue(null);
    const api = renderPage();
    await waitFor(() => expect(screen.getByTestId("ticket-map-archive-mt-prod-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("ticket-map-archive-mt-prod-1"));
    await waitFor(() => expect(window.prompt).toHaveBeenCalled());
    expect(api.post).not.toHaveBeenCalled();
  });

  it("停用理由为空白：提示必填、不提交", async () => {
    vi.spyOn(window, "prompt").mockReturnValue("   ");
    const api = renderPage();
    await waitFor(() => expect(screen.getByTestId("ticket-map-archive-mt-prod-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("ticket-map-archive-mt-prod-1"));
    await waitFor(() => expect(screen.queryByTestId("channel-maps-error")?.textContent ?? "").toContain("停用理由不能为空"));
    expect(api.post).not.toHaveBeenCalled();
  });

  it("停用门店映射：弹窗填的理由随 archive 请求提交", async () => {
    vi.spyOn(window, "prompt").mockReturnValue("门店闭店");
    const api = renderPage();
    await waitFor(() => expect(screen.getByTestId("store-map-archive-dy-store-2")).toBeTruthy());
    fireEvent.click(screen.getByTestId("store-map-archive-dy-store-2"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith(
      "/api/v1/integration/channel-store-maps/smap-2/archive",
      expect.objectContaining({ reason: "门店闭店" }),
    ));
  });
});
