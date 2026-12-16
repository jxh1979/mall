// 文件版本：V0.05
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";
import { SettlementReviewPage } from "./SettlementReviewPage";
import type { AdminApiClient, AdminPageProps } from "../types";

// 第十八批 AI 段 237-R3（BSM 第 1754 行「通票结算审阅财务侧设置独立审阅台账，按项目、经营域、责任主体和实际提供方列明第三方渠道费用、域间份额、
// 域内分配、内部结算价权益、酒吧入场可分配池和责任主体承担的差额」）：月度结算单每行「审阅明细」，展开经营域份额、域内分配与按实际提供方的内部结算价权益三表。

const BILL = {
  id: "bill_rv", projectId: "p1", periodStart: "2026-04-01", periodEnd: "2026-04-30",
  ticketRevenueCent: 8000, channelFeeCent: 640, routeFeeCent: 80, compServiceFeePooledCent: 0, compServiceFeeExclusiveCent: 0,
  feeBeneficiaryEntityId: null, feeBeneficiaryEntityName: null,
  availablePoolCent: 3000, distributedCent: 3000, comboDiscountCent: 0, roundingResidualCent: 0,
  distributionMethod: "by_rank_tier", status: "confirmed", pooledDistributedCent: 3000,
};
const TRANSACTION_ROW = {
  id: "s1", transactionNo: "ST-1", projectId: "p1", merchantId: "m1", exclusiveMerchantId: null,
  ticketTypeId: null, entitlementType: "entry", beneficiaryType: "merchant",
  verifiedCount: 1, numPeople: 1, verifiedAmountCent: 10000, settlementStatus: "draft", createdAt: "2026-04-15T10:00:00Z",
};
const REVIEW = {
  domainShares: [
    {
      businessFormat: "catering", beneficiaryKind: "entity", beneficiaryEntityId: "be_city", beneficiaryEntityName: "城市项目公司甲",
      grossRevenueCent: 3000, channelFeeCent: 240, routeFeeCent: 30, compServiceFeeCent: 0, giftCostCent: 0, giftActualPaidCent: 0,
      netRevenueCent: 2730, interEntityNetCent: 2730, unverifiedNetCent: 0, internalSettledCent: 2000, differenceCent: 730,
    },
    {
      businessFormat: "amusement", beneficiaryKind: "entity", beneficiaryEntityId: "be_amusement", beneficiaryEntityName: "游乐公司",
      grossRevenueCent: 3000, channelFeeCent: 240, routeFeeCent: 30, compServiceFeeCent: 0, giftCostCent: 0, giftActualPaidCent: 0,
      netRevenueCent: 2730, interEntityNetCent: 910, unverifiedNetCent: 1820, internalSettledCent: 0, differenceCent: null,
    },
  ],
  allocations: [
    {
      merchantId: "rest1", merchantName: "直付餐厅", businessFormat: "catering", distributionMethod: "exclusive_full",
      verifiedCount: 2, guestCount: 2, rankNo: null, finalAmountCent: 4000, singleBarRouteFeeCent: 0, singleBarChannelFeeCent: 0, status: "draft",
    },
    {
      merchantId: "bar1", merchantName: "单店酒吧", businessFormat: "bar", distributionMethod: "exclusive_full",
      verifiedCount: 1, guestCount: 1, rankNo: null, finalAmountCent: 4550, singleBarRouteFeeCent: 50, singleBarChannelFeeCent: 400, status: "posted",
    },
  ],
  internalPriceByProvider: [
    { merchantId: "bar1", merchantName: "单店酒吧", businessFormat: "bar", giftDrinkPaidCent: 800, paidDirectSettledCent: 0, freeDirectSettledCent: 0 },
    { merchantId: "rest1", merchantName: "直付餐厅", businessFormat: "catering", giftDrinkPaidCent: 0, paidDirectSettledCent: 2000, freeDirectSettledCent: 2000 },
  ],
};

function renderPage(review: unknown, items: unknown[] = [TRANSACTION_ROW], bills: unknown[] = [BILL]) {
  const get = vi.fn(async (url: string) => {
    if (url === "/api/v1/settlement/bills/bill_rv/review") return review;
    return url.startsWith("/api/v1/settlement/bills") ? bills : [];
  });
  const api = {
    get,
    getPaged: vi.fn(async () => ({ items, total: items.length, page: 1, size: 20 })),
    post: vi.fn(), put: vi.fn(), patch: vi.fn(), delete: vi.fn(),
  } as unknown as AdminApiClient;
  const props: AdminPageProps = {
    api, user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(), setGlobalError: vi.fn(), navigateTo: vi.fn(),
    effectivePermissions: { status: "ready", value: { grants: ["finance.settlement.view"], denies: [], wildcard: false } },
  };
  render(<SettlementReviewPage {...props} />);
  return get;
}

async function openReview() {
  await waitFor(() => expect(screen.queryByTestId("settlement-bill-review-bill_rv")).not.toBeNull());
  await waitFor(() => expect(screen.queryByTestId("settlement-review-row-s1")).not.toBeNull());
  fireEvent.click(screen.getByTestId("settlement-bill-review-bill_rv"));
}

describe("SettlementReviewPage 结算单审阅明细", () => {
  it("按经营域、责任主体和实际提供方列明域间份额、域内分配与内部结算价权益", async () => {
    const get = renderPage(REVIEW);
    await openReview();

    await waitFor(() => expect(screen.queryByTestId("settlement-review-detail")?.textContent ?? "").toContain("城市项目公司甲"));
    expect(get).toHaveBeenCalledWith("/api/v1/settlement/bills/bill_rv/review");
    const shares = screen.getByTestId("settlement-review-domain-shares").textContent ?? "";
    for (const head of ["经营域", "责任主体", "第三方渠道费用（元）", "域间份额（元）", "到期未核销归属（元）", "内部结算价直付（元）", "责任主体承担的差额（元）"]) {
      expect(shares).toContain(head);
    }
    expect(screen.getByTestId("settlement-share-difference-catering").textContent).toBe("7.30");
    expect(screen.getByTestId("settlement-share-difference-amusement").textContent).toBe("—");
    expect(screen.getByTestId("settlement-share-inter-entity-amusement").textContent).toBe("9.10");
    expect(screen.getByTestId("settlement-share-unverified-amusement").textContent).toBe("18.20");
    expect(screen.getByTestId("settlement-share-format-catering").textContent).toBe("餐饮");

    const allocations = screen.getByTestId("settlement-review-allocations").textContent ?? "";
    for (const head of ["实际提供方", "分配方式", "单店门票销售渠道费（元）", "单店门票通路费（元）"]) {
      expect(allocations).toContain(head);
    }
    expect(allocations).toContain("专属直付");
    expect(allocations).toContain("已入账");
    expect(screen.getByTestId("settlement-allocation-channel-fee-bar1-exclusive_full").textContent).toBe("4.00");
    expect(screen.getByTestId("settlement-allocation-route-fee-bar1-exclusive_full").textContent).toBe("0.50");

    expect(screen.getByTestId("settlement-review-detail").textContent).toContain("内部结算价权益（按实际提供方）");
    expect(screen.getByTestId("settlement-review-internal-price").textContent).toContain("赠饮内部结算价应付（元）");
    expect(screen.getByTestId("settlement-provider-gift-bar1").textContent).toBe("8.00");
    expect(screen.getByTestId("settlement-provider-paid-rest1").textContent).toBe("20.00");
    expect(screen.getByTestId("settlement-provider-free-rest1").textContent).toBe("20.00");
  });

  // 第十八批 DN 段第 503 条 503-R1（BSM 第 1754 行；追-67「撤销追收没列的旧缺口登记」）：经营域份额表在域间份额后列撤销追收，缺该键显示 0.00。
  it("经营域份额表列出撤销追收（元），缺该键显示 0.00", async () => {
    renderPage({ ...REVIEW, domainShares: [REVIEW.domainShares[0], { ...REVIEW.domainShares[1], recoveryNetCent: -12345 }] });
    await openReview();

    await waitFor(() => expect(screen.queryByTestId("settlement-share-recovery-amusement")).not.toBeNull());
    expect(screen.getByTestId("settlement-share-recovery-amusement").textContent).toBe("-123.45");
    expect(screen.getByTestId("settlement-share-recovery-catering").textContent).toBe("0.00");
    expect(screen.getByTestId("settlement-review-domain-shares").textContent).toContain("撤销追收（元）");
  });

  it("本单没有份额、分配与内部结算价权益时逐表提示", async () => {
    renderPage({ domainShares: [], allocations: [], internalPriceByProvider: [] });
    await openReview();

    await waitFor(() => expect(screen.queryByTestId("settlement-review-detail")?.textContent ?? "").toContain("本单没有经营域份额"));
    const detail = screen.getByTestId("settlement-review-detail").textContent ?? "";
    expect(detail).toContain("本单没有域内分配明细");
    expect(detail).toContain("本单没有内部结算价权益");
  });
});

// 第十八批 AI 段 236-R1（BSM 第 1754 行「每项权益都必须绑定实际提供方和审批版本，避免悬空账。」；ENUM 第 54 行「价格变更形成新版本并只对后续生效，
// 核销或结算时锁定当时版本。」）：结算流水详情列出核销所用内部结算价版本（目录行编号），不按内部结算价结算的显示「—」。
function drawerValue(label: string): string | null {
  const term = Array.from(screen.getByTestId("row-detail-drawer").querySelectorAll("dt")).find((node) => node.textContent === label);
  return term?.nextElementSibling?.textContent ?? null;
}

// 第十八批 DH 段第 395 条 E1-GC-R6（追-134 执行当月补一笔调整）、E1-R11（追-67、追-68）、E1P-R9（追-67、追-68）：结算单头的赠付追溯调整与追溯调整、
// 审阅明细的追溯明细与原月提示、内部结算价追溯调整列与回头改到本单的行（可点到申请详情）。
describe("SettlementReviewPage 追溯调整", () => {
  it("结算单列出赠付追溯调整（元），缺该键显示 0.00", async () => {
    renderPage(REVIEW, [TRANSACTION_ROW], [{ ...BILL, giftRetroAdjustCent: 2900 }, { ...BILL, id: "bill_old", periodStart: "2026-03-01" }]);
    await waitFor(() => expect(screen.queryByTestId("settlement-bill-gift-retro-bill_rv")).not.toBeNull());
    expect(screen.getByTestId("settlement-review-bills-table").textContent).toContain("赠付追溯调整（元）");
    expect(screen.getByTestId("settlement-bill-gift-retro-bill_rv").textContent).toBe("29.00");
    expect(screen.getByTestId("settlement-bill-gift-retro-bill_old").textContent).toBe("0.00");
  });

  // 第十八批 DO 段第 524 条 524-R2（决策台账 FS-021 裁决 4「单独列追收、按原月重算」）：赠付预扣撤销追收单列，说明写明冲回的实付已含在赠付实付里。
  it("结算单单列赠付预扣撤销追收（元），缺该键显示 0.00，说明写明赠付预扣减赠付实付不等于赠付差额", async () => {
    renderPage(REVIEW, [TRANSACTION_ROW], [{ ...BILL, giftRecoveryCent: -2000 }, { ...BILL, id: "bill_old", periodStart: "2026-03-01" }]);
    await waitFor(() => expect(screen.queryByTestId("settlement-bill-gift-recovery-bill_rv")?.textContent).toBe("-20.00"));
    expect(screen.getByTestId("settlement-bill-gift-recovery-bill_old").textContent).toBe("0.00");
    expect(screen.getByTestId("settlement-review-bills-table").textContent).toContain("赠付预扣撤销追收（元）");
    const note = screen.getByTestId("settlement-review-bills").textContent ?? "";
    expect(note).toContain("原月已结付后撤销核销或退票，按原月重算的赠付预扣之差记在本月本栏；冲回的实付已含在赠付实付里，所以本月赠付预扣减赠付实付不等于赠付差额");
    expect(note).not.toContain("减去赠付实付（客人核销后");
  });

  it("内部结算价权益表加追溯调整列（只有追溯的提供方另起一行），回头改到本单的追溯可点到申请", async () => {
    renderPage({ ...REVIEW,
      internalPriceRetroByProvider: [
        { merchantId: "bar1", merchantName: "单店酒吧", giftDrinkRetroCent: 600, exclusiveItemRetroCent: 400 },
        { merchantId: "roof", merchantName: "天台酒吧", giftDrinkRetroCent: 1000, exclusiveItemRetroCent: 0 },
      ],
      internalPriceRetroOfThisBill: [{ applicationId: "scra_ip", billMonth: "2026-06", merchantId: "roof", merchantName: "天台酒吧", impactCent: 1000 }],
    });
    await openReview();
    await waitFor(() => expect(screen.queryByTestId("settlement-provider-retro-roof")).not.toBeNull());
    expect(screen.getByTestId("settlement-review-internal-price").textContent).toContain("内部结算价追溯调整（元）");
    expect(screen.getByTestId("settlement-provider-retro-roof").textContent).toBe("10.00");
    expect(screen.getByTestId("settlement-provider-retro-bar1").textContent).toBe("10.00");
    expect(screen.getByTestId("settlement-provider-retro-rest1").textContent).toBe("0.00");
    const link = screen.getByTestId("settlement-internal-price-retro-of-bill-scra_ip-roof");
    expect(link.textContent).toContain("天台酒吧");
    expect(link.getAttribute("href")).toContain("retro_application_id=scra_ip");
  });

  it("追溯明细逐行列各家，域间与到期未核销按业态加两列，原月单提示可点到申请", async () => {
    renderPage({ ...REVIEW,
      retroLines: [
        { id: "rl_1", applicationId: "scra_rf", lineType: "adjust", kind: "pooled", merchantId: "bar1", businessFormat: "bar", entityId: null, amountCent: 1200,
          status: "posted", months: ["2026-03"] },
        { id: "rl_2", applicationId: "scra_rf", lineType: "adjust", kind: "inter_entity", merchantId: null, businessFormat: "catering", entityId: "be_city",
          amountCent: -300, status: "posted", months: ["2026-03"] },
        { id: "rl_3", applicationId: "scra_rf", lineType: "reversal", kind: "unverified", merchantId: null, businessFormat: "amusement", entityId: "be_amusement",
          amountCent: 500, status: "memo", months: ["2026-03"] },
      ],
      retroOfThisBill: [
        { applicationId: "scra_old", billId: "bill_dec", billMonth: "2026-12", lineType: "adjust", kind: "pooled", merchantId: "bar1", businessFormat: "bar", amountCent: -145000 },
      ],
    });
    await openReview();
    await waitFor(() => expect(screen.queryByTestId("settlement-review-retro-lines")).not.toBeNull());
    const lines = screen.getByTestId("settlement-review-retro-lines").textContent ?? "";
    for (const expected of ["通票分账", "单店酒吧", "补 ¥12.00", "组合通票域间份额", "退 ¥3.00", "追溯冲回", "只列示不入账", "2026 年 3 月"]) {
      expect(lines).toContain(expected);
    }
    expect(screen.getByTestId("settlement-share-retro-inter-entity-catering").textContent).toBe("-3.00");
    expect(screen.getByTestId("settlement-share-retro-unverified-amusement").textContent).toBe("5.00");
    const hint = screen.getByTestId("settlement-retro-of-bill-scra_old");
    expect(hint.textContent).toContain("2026 年 12 月追溯调整");
    expect(hint.textContent).toContain("-1,450.00 元，点开看");
    expect(hint.getAttribute("href")).toContain("retro_application_id=scra_old");
    expect(lines).not.toMatch(/pooled|inter_entity|unverified|reversal|memo/);
  });

  // 第十八批 DT 段第 504 条 504-R4（BSM:1755「按项目、经营域、责任主体和实际提供方列明……域间份额」；规矩 19）：「其他」按商户档案主管公司各一行，
  // 域间份额与追溯调整各归各家。
  it("「其他」份额按主管公司各一行，域间份额与追溯调整各归各家", async () => {
    const other = (id: string, name: string, interEntity: number) => ({
      businessFormat: "other", beneficiaryKind: "entity", beneficiaryEntityId: id, beneficiaryEntityName: name,
      grossRevenueCent: 10000, channelFeeCent: 0, routeFeeCent: 100, compServiceFeeCent: 0, giftCostCent: 0, giftActualPaidCent: 0,
      netRevenueCent: 9900, interEntityNetCent: interEntity, unverifiedNetCent: 0, internalSettledCent: 2000, differenceCent: 7900,
    });
    renderPage({ ...REVIEW, domainShares: [...REVIEW.domainShares, other("be_s1", "主管公司甲", 9900), other("be_s2", "主管公司乙", 9800)],
      retroLines: [
        { id: "rl_s1", applicationId: "scra_rf", lineType: "adjust", kind: "inter_entity", merchantId: null, businessFormat: "other", entityId: "be_s1",
          amountCent: -100, status: "posted", months: ["2026-03"] },
        { id: "rl_s2", applicationId: "scra_rf", lineType: "adjust", kind: "inter_entity", merchantId: null, businessFormat: "other", entityId: "be_s2",
          amountCent: -200, status: "posted", months: ["2026-03"] },
      ],
    });
    await openReview();
    await waitFor(() => expect(screen.queryByTestId("settlement-share-inter-entity-other-be_s1")).not.toBeNull(), { timeout: 3000 });
    expect(screen.getByTestId("settlement-share-inter-entity-other-be_s1").textContent).toBe("99.00");
    expect(screen.getByTestId("settlement-share-inter-entity-other-be_s2").textContent).toBe("98.00");
    expect(screen.getByTestId("settlement-share-retro-inter-entity-other-be_s1").textContent).toBe("-1.00");
    expect(screen.getByTestId("settlement-share-retro-inter-entity-other-be_s2").textContent).toBe("-2.00");
    expect(screen.getByTestId("settlement-share-format-other-be_s1").closest("tr")?.textContent).toContain("主管公司甲");
    expect(screen.getByTestId("settlement-share-format-other-be_s2").closest("tr")?.textContent).toContain("主管公司乙");
  });
});

describe("SettlementReviewPage 结算流水内部结算价版本", () => {
  it("流水详情显示核销所用内部结算价版本，没有版本的显示「—」", async () => {
    renderPage(REVIEW, [
      { ...TRANSACTION_ROW, id: "s_v", transactionNo: "ST-V", settlementCatalogEntryId: "ipc_d_236" },
      { ...TRANSACTION_ROW, id: "s_n", transactionNo: "ST-N", settlementCatalogEntryId: null },
    ]);
    await waitFor(() => expect(screen.queryByTestId("settlement-bill-review-bill_rv")).not.toBeNull());
    await waitFor(() => expect(screen.queryByTestId("settlement-review-row-s_n")).not.toBeNull());

    fireEvent.click(screen.getByTestId("settlement-review-row-s_v"));
    await waitFor(() => expect(screen.queryByTestId("row-detail-drawer")?.textContent ?? "").toContain("内部结算价版本"));
    expect(drawerValue("内部结算价版本")).toBe("ipc_d_236");

    fireEvent.click(screen.getByTestId("row-detail-close"));
    fireEvent.click(screen.getByTestId("settlement-review-row-s_n"));
    await waitFor(() => expect(screen.queryByTestId("row-detail-title")?.textContent ?? "").toContain("ST-N"));
    expect(drawerValue("内部结算价版本")).toBe("—");
  });
});

// 第十八批 AJ 段 236-R6（BSM 第 1754 行「每项权益都必须绑定实际提供方和审批版本，避免悬空账。」；第 756 行「订单保存……规则版本」）：
// 结算流水详情列出该笔订单下单时生效的票种规则版本「第 N 版」，没有版本的票种显示「—」（不显示第 0 版）。
describe("SettlementReviewPage 结算流水票种规则版本", () => {
  it("流水详情显示该笔订单所属票种规则版本，没有版本的显示「—」", async () => {
    renderPage(REVIEW, [
      { ...TRANSACTION_ROW, id: "s_r", transactionNo: "ST-R", settlementCatalogEntryId: null, ticketTypeRuleVersionNo: 2 },
      { ...TRANSACTION_ROW, id: "s_e", transactionNo: "ST-E", settlementCatalogEntryId: null, ticketTypeRuleVersionNo: null },
    ]);
    await waitFor(() => expect(screen.queryByTestId("settlement-bill-review-bill_rv")).not.toBeNull());
    await waitFor(() => expect(screen.queryByTestId("settlement-review-row-s_e")).not.toBeNull());

    fireEvent.click(screen.getByTestId("settlement-review-row-s_r"));
    await waitFor(() => expect(screen.queryByTestId("row-detail-drawer")?.textContent ?? "").toContain("票种规则版本"));
    expect(drawerValue("票种规则版本")).toBe("第 2 版");

    fireEvent.click(screen.getByTestId("row-detail-close"));
    fireEvent.click(screen.getByTestId("settlement-review-row-s_e"));
    await waitFor(() => expect(screen.queryByTestId("row-detail-title")?.textContent ?? "").toContain("ST-E"));
    expect(drawerValue("票种规则版本")).toBe("—");
  });
});
