// 文件版本：V0.03
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { VoucherLedgerPage } from "./VoucherLedgerPage";
import type { AdminApiClient, AdminPageProps } from "../types";

// 第十批 TK-28（ENUM L81「商户折扣券——到对应商户抵扣」；PGM L303）：商户折扣券不再从券台账独立核销，
// 行内不出现「核销」按钮，改提示「在酒吧结账时抵扣核销」；店内实物券仍可核销。
const DEFINITIONS = [
  { id: "vdef_d", name: "满 100 减 50 券", voucherKind: "merchant_discount", redeemMethod: "in_store_staff", settlementMode: "none", merchantId: "merchant-1", merchantType: "bar", faceValueCent: 5000, status: "active" },
  { id: "vdef_c", name: "餐饮满减券", voucherKind: "merchant_discount", redeemMethod: "in_store_staff", settlementMode: "none", merchantId: "merchant-c", merchantType: "catering", faceValueCent: 3000, status: "active" },
  { id: "vdef_g", name: "啤酒一杯券", voucherKind: "in_store_goods", redeemMethod: "in_store_staff", settlementMode: "none", merchantId: "merchant-1", status: "active" },
];
const INSTANCES = [
  { id: "vi_d", definitionId: "vdef_d", customerId: "customer-1", code: "VCDDD", sourceType: "marketing_grant", status: "issued", issuedAt: "2026-07-18T00:00:00Z" },
  { id: "vi_g", definitionId: "vdef_g", customerId: "customer-1", code: "VCGGG", sourceType: "marketing_grant", status: "issued", issuedAt: "2026-07-18T00:00:00Z" },
  { id: "vi_c", definitionId: "vdef_c", customerId: "customer-1", code: "VCCCC", sourceType: "marketing_grant", status: "issued", issuedAt: "2026-07-18T00:00:00Z" },
];

describe("券台账：商户折扣券只在结账时抵扣核销", () => {
  afterEach(() => vi.restoreAllMocks());

  it("折扣券行无核销按钮并提示结账抵扣，实物券行仍可核销", async () => {
    const api = {
      get: vi.fn().mockResolvedValue([]),
      getPaged: vi.fn(async (url: string) => {
        if (url.includes("/vouchers/definitions")) return { items: DEFINITIONS, total: 2, page: 1, size: 200 };
        if (url.includes("/vouchers/instances")) return { items: INSTANCES, total: 3, page: 1, size: 20 };
        return { items: [], total: 0, page: 1, size: 20 };
      }),
      post: vi.fn(), put: vi.fn(), patch: vi.fn(), delete: vi.fn(),
    } as unknown as AdminApiClient;
    const props: AdminPageProps = {
      api, user: { id: "u1", username: "admin", accountType: "platform_admin" },
      setActionResult: vi.fn(), setGlobalError: vi.fn(),
      effectivePermissions: { status: "ready", value: { wildcard: true, grants: [], denies: [] } },
    };
    render(<VoucherLedgerPage {...props} />);

    await waitFor(() => expect(screen.getByTestId("voucher-redeem-open-vi_g")).toBeTruthy());
    expect(screen.queryByTestId("voucher-redeem-open-vi_d")).toBeNull();
    expect(screen.getByTestId("voucher-instance-row-vi_d").textContent).toContain("在酒吧结账时抵扣核销");
    expect(screen.getByTestId("voucher-revoke-open-vi_d")).toBeTruthy();
  });

  // 操作员裁决 2026-10-20 第三轮第 9 条「非酒吧保留独立核销」：只对酒吧商户的折扣券隐藏核销按钮。
  it("非酒吧商户折扣券行保留核销按钮", async () => {
    const api = {
      get: vi.fn().mockResolvedValue([]),
      getPaged: vi.fn(async (url: string) => {
        if (url.includes("/vouchers/definitions")) return { items: DEFINITIONS, total: 3, page: 1, size: 200 };
        if (url.includes("/vouchers/instances")) return { items: INSTANCES, total: 3, page: 1, size: 20 };
        return { items: [], total: 0, page: 1, size: 20 };
      }),
      post: vi.fn(), put: vi.fn(), patch: vi.fn(), delete: vi.fn(),
    } as unknown as AdminApiClient;
    const props: AdminPageProps = {
      api, user: { id: "u1", username: "admin", accountType: "platform_admin" },
      setActionResult: vi.fn(), setGlobalError: vi.fn(),
      effectivePermissions: { status: "ready", value: { wildcard: true, grants: [], denies: [] } },
    };
    render(<VoucherLedgerPage {...props} />);

    await waitFor(() => expect(screen.getByTestId("voucher-redeem-open-vi_c")).toBeTruthy());
    expect(screen.queryByTestId("voucher-redeem-open-vi_d")).toBeNull();
  });
});

// 第十八批 BA 段第 267 条 267-R2（PGM:287「……字段名……提示、报错……必须全部为中文」）：券台账字段名、占位提示里的「ID」改「编号」。
describe("券台账字段名不出现英文 ID（第 267 条）", () => {
  afterEach(() => vi.restoreAllMocks());

  it("客人筛选与发放券表单写「客人编号」，字段名与占位提示都不含 ID", async () => {
    const api = {
      get: vi.fn().mockResolvedValue([]),
      getPaged: vi.fn(async (url: string) => {
        if (url.includes("/vouchers/definitions")) return { items: DEFINITIONS, total: 3, page: 1, size: 200 };
        if (url.includes("/vouchers/instances")) return { items: INSTANCES, total: 3, page: 1, size: 20 };
        return { items: [], total: 0, page: 1, size: 20 };
      }),
      post: vi.fn(), put: vi.fn(), patch: vi.fn(), delete: vi.fn(),
    } as unknown as AdminApiClient;
    const props: AdminPageProps = {
      api, user: { id: "u1", username: "admin", accountType: "platform_admin" },
      setActionResult: vi.fn(), setGlobalError: vi.fn(),
      effectivePermissions: { status: "ready", value: { wildcard: true, grants: [], denies: [] } },
    };
    render(<VoucherLedgerPage {...props} />);

    await waitFor(() => expect(screen.getByTestId("voucher-redeem-open-vi_g")).toBeTruthy());
    fireEvent.click(screen.getByTestId("voucher-issue-open"));
    await waitFor(() => expect(screen.getByTestId("voucher-issue-guided").textContent).toContain("客人编号"));
    for (const label of Array.from(document.querySelectorAll("label"))) expect(label.textContent).not.toMatch(/(^|[^A-Za-z])ID([^A-Za-z]|$)/);
    for (const el of Array.from(document.querySelectorAll("[placeholder]"))) expect(el.getAttribute("placeholder")).not.toMatch(/(^|[^A-Za-z])ID([^A-Za-z]|$)/);
  });
});

// 第 886 条（BSM:1437「停车费只能用停车抵免券抵扣」「抵免券有三种来源」）：停车抵免券由停车参数生成、按停车规则发放、只在停车缴费时抵扣——
// 台账照常列、认得来源，但不能在这里核销、手工建定义或赠发（后端一律拒绝）。
describe("券台账里的停车抵免券", () => {
  afterEach(() => vi.restoreAllMocks());

  it("类型、核销方式与来源显示中文，没有核销按钮；新建与发放的下拉都没有停车抵免券", async () => {
    const definition = { id: "vdef_p", name: "停车抵免券（长沙综合体，抵 120 分钟）", voucherKind: "parking", redeemMethod: "parking_payment", settlementMode: "none", status: "active" };
    const getPaged = vi.fn(async (url: string) => {
      if (url.includes("/vouchers/definitions")) return { items: [...DEFINITIONS, definition], total: 4, page: 1, size: 200 };
      return { items: [
        { id: "vi_p1", definitionId: "vdef_p", customerId: "customer-1", code: "VCP1", sourceType: "parking_open_gift", status: "issued", issuedAt: "2026-07-18T00:00:00Z" },
        { id: "vi_p2", definitionId: "vdef_p", customerId: "customer-1", code: "VCP2", sourceType: "purchase", status: "issued", issuedAt: "2026-07-18T00:00:00Z" },
      ], total: 2, page: 1, size: 20 };
    });
    const props: AdminPageProps = {
      api: { get: vi.fn().mockResolvedValue([]), getPaged, post: vi.fn(), put: vi.fn(), patch: vi.fn(), delete: vi.fn() } as unknown as AdminApiClient,
      user: { id: "u1", username: "admin", accountType: "platform_admin" }, setActionResult: vi.fn(), setGlobalError: vi.fn(),
      effectivePermissions: { status: "ready", value: { wildcard: true, grants: [], denies: [] } },
    };
    render(<VoucherLedgerPage {...props} />);
    await waitFor(() => expect(screen.queryByTestId("voucher-definition-row-vdef_p")?.textContent ?? "").toContain("停车缴费时抵扣"));
    expect(screen.getByTestId("voucher-definition-row-vdef_p").querySelectorAll("td")[1]?.textContent).toBe("停车抵免券");
    await waitFor(() => expect(screen.queryByTestId("voucher-instance-row-vi_p1")?.textContent ?? "").toContain("开台获赠"));
    expect(screen.getByTestId("voucher-instance-row-vi_p2").textContent).toContain("购买");
    expect(screen.queryByTestId("voucher-redeem-open-vi_p1")).toBeNull();
    expect(screen.getByTestId("voucher-instance-row-vi_p1").textContent).toContain("在停车缴费时抵扣");
    expect(screen.getByTestId("voucher-revoke-open-vi_p1")).toBeTruthy();
    const options = (testId: string) => [...screen.getByTestId(testId).querySelectorAll("option")].map((o) => o.textContent);
    expect(options("voucher-filter-source")).toEqual(["全部来源", "积分兑换", "营销赠发", "开台获赠", "购买"]);

    fireEvent.click(screen.getByTestId("voucher-create-def-open"));
    await waitFor(() => expect(screen.queryByTestId("voucher-create-def-kind")).not.toBeNull());
    expect(options("voucher-create-def-kind").join()).not.toContain("停车");
    fireEvent.click(screen.getByTestId("voucher-issue-open"));
    await waitFor(() => expect(screen.queryByTestId("voucher-issue-definition")).not.toBeNull());
    expect(options("voucher-issue-definition").join()).not.toContain("停车");
  });
});
