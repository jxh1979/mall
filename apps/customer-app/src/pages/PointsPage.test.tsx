// 文件版本：V0.05
import { render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { PointsPage } from "./PointsPage";
import type { CustomerService } from "@complex/customer-core";

describe("PointsPage", () => {
  afterEach(() => vi.restoreAllMocks());

  // 第 884 条（BSM:746；规矩 83）：积分行归付款人、写含几次与付款时间，成长值行归实际使用的会员、写核销时间；两种行各写各的，不混写。
  it("shows ticket use facts and disables redemption while points remain recoverable", async () => {
    const service = {
      getPoints: vi.fn().mockResolvedValue({ customerId: "c-1", balance: 320, level: "黄金" }),
      listTicketRewards: vi.fn().mockResolvedValue({ pendingRecovery: 40, rewards: [
        { id: "reward1", kind: "points", parentTicketId: "ticket1", slotIndex: 2, useIndex: 1, useCount: 3, points: 300, growth: 0, waitingHours: 24, paidAt: "2026-10-19T08:00:00Z", verifiedAt: null, availableAt: "2026-10-20T08:00:00Z", status: "pending" },
        { id: "reward2", kind: "growth", parentTicketId: "ticket1", slotIndex: 2, useIndex: 3, useCount: 1, points: 0, growth: 7, waitingHours: 0, paidAt: null, verifiedAt: "2026-10-19T12:00:00Z", availableAt: null, status: "confirmed" },
      ] }),
      listTicketRewardRules: vi.fn().mockResolvedValue([{ id: "r1", ticketName: "游乐日票", projectName: "长沙项目", kind: "points", fixedValue: 100, version: "V0.01", effectiveAt: "2026-10-20T00:00:00Z", publishedAt: "2026-10-18T00:00:00Z" }]),
      listPointsLedger: vi.fn().mockResolvedValue([]),
      listMerchantRewards: vi.fn().mockResolvedValue([]),
      listCheckIns: vi.fn().mockResolvedValue([]), listRedemptions: vi.fn().mockResolvedValue([]),
      listRedemptionItems: vi.fn().mockResolvedValue([{ id: "gift", itemName: "礼品", itemType: "gift", pointsCost: 10, stockQuantity: 5, status: "active" }]),
    } as unknown as CustomerService;
    render(<PointsPage service={service} />);
    await waitFor(() => expect(screen.getByTestId("points-recovery")).toHaveTextContent("待追回 40 积分"));
    expect(screen.getByText(/长沙项目 · 游乐日票/)).toBeInTheDocument();
    const tickets = screen.getByTestId("ticket-rewards");
    expect(tickets).toHaveTextContent("门票积分归付款人，付款成功后按付款时已公布的固定值记入，满等待期且没有退款才可用；成长值归实际入场使用的会员。");
    expect(tickets).not.toHaveTextContent("奖励归实际使用会员");
    const [points, growth] = [...tickets.querySelectorAll(".ant-list-item")];
    expect(points).toHaveTextContent("第 2 人份 · 含 3 次 · 300 积分");
    expect(points).toHaveTextContent(`付款于 ${new Date("2026-10-19T08:00:00Z").toLocaleString("zh-CN")} · 待确认`);
    expect(points).not.toHaveTextContent("成长值");
    expect(growth).toHaveTextContent("第 2 人份 · 第 3 次 · 7 成长值");
    expect(growth).toHaveTextContent(`核销于 ${new Date("2026-10-19T12:00:00Z").toLocaleString("zh-CN")} · 已确认`);
    expect(growth).not.toHaveTextContent(/积分|待确认|等待期/);
    expect(screen.getByTestId("redeem-gift")).toBeDisabled();
    expect(screen.getByText(/原等待期至/)).toHaveTextContent("退款处理期间不发放");
  });

  it("renders points summary, level, check-in and redemption mall", async () => {
    const service = {
      listTicketRewards: vi.fn().mockResolvedValue({ rewards: [], pendingRecovery: 0 }),
      listTicketRewardRules: vi.fn().mockResolvedValue([]),
      listPointsLedger: vi.fn().mockResolvedValue([]),
      listMerchantRewards: vi.fn().mockResolvedValue([]),
      getPoints: vi.fn().mockResolvedValue({ customerId: "c-1", balance: 320, level: "黄金", recentSummary: null }),
      listCheckIns: vi.fn().mockResolvedValue([
        { id: "ci-1", customerId: "c-1", checkInDate: "2026-06-18", streak: 3, awardedPoints: 30, sourceTerminal: "customer-web", createdAt: "" },
      ]),
      listRedemptionItems: vi.fn().mockResolvedValue([
        { id: "ri-1", itemName: "精酿啤酒", itemType: "酒水", pointsCost: 100, stockQuantity: 5, status: "active" },
        { id: "ri-2", itemName: "停车抵免券（长沙综合体，抵 120 分钟）", itemType: "parking_voucher", pointsCost: 200, stockQuantity: null, status: "active" },
      ]),
      listRedemptions: vi.fn().mockResolvedValue([]),
    } as unknown as CustomerService;

    render(<PointsPage service={service} />);

    await waitFor(() => expect(screen.getByText("320")).toBeInTheDocument());
    expect(screen.getByText("黄金")).toBeInTheDocument();
    expect(screen.getByTestId("points-redemption-catalog")).toBeInTheDocument();
    expect(screen.getByText("精酿啤酒")).toBeInTheDocument();
    expect(screen.getByText(/连续 3 天/)).toBeInTheDocument();
    expect(screen.getByTestId("redemption-item-ri-1").textContent).toContain("库存 5");
    // 第 886 条（BSM:1437「用积分兑换」）：停车抵免券没有库存——能兑换、不显示库存、类型是中文。
    const voucher = screen.getByTestId("redemption-item-ri-2");
    expect(voucher.textContent).not.toMatch(/库存|已兑罄|parking_voucher/);
    expect(within(voucher).getByText("停车抵免券")).toBeInTheDocument();
    expect(screen.getByTestId("redeem-ri-2")).toBeEnabled();
  });

  // 第十一批 TK-04-R5（BSM L877 客人端只展示结果；ENUM L77「从消费单据可以反查该单产生的积分与成长值记录」）。
  it("lists merchant consumption rewards with merchant, source bill number and waiting status", async () => {
    const service = {
      getPoints: vi.fn().mockResolvedValue({ customerId: "c-1", balance: 0, level: "黄金" }),
      listTicketRewards: vi.fn().mockResolvedValue({ rewards: [], pendingRecovery: 0 }),
      listTicketRewardRules: vi.fn().mockResolvedValue([]),
      listPointsLedger: vi.fn().mockResolvedValue([]),
      listMerchantRewards: vi.fn().mockResolvedValue([{ id: "mcr1", sourceType: "bar_bill", sourceId: "bill1", sourceNo: "BILL-001", merchantName: "一号酒吧", points: 15, growth: 150, status: "pending", completedAt: "2026-10-20T14:00:00Z", availableAt: "2026-10-21T14:00:00Z", confirmedAt: null }]),
      listCheckIns: vi.fn().mockResolvedValue([]), listRedemptions: vi.fn().mockResolvedValue([]), listRedemptionItems: vi.fn().mockResolvedValue([]),
    } as unknown as CustomerService;
    render(<PointsPage service={service} />);
    await waitFor(() => expect(screen.getByTestId("merchant-rewards")).toHaveTextContent("一号酒吧 · 单号 BILL-001 · 15 积分 · 150 成长值"));
    expect(screen.getByTestId("merchant-rewards")).toHaveTextContent("待确认 · 等待期至");
    expect(screen.getByTestId("merchant-rewards")).toHaveTextContent("退款处理期间不发放");
  });
});
