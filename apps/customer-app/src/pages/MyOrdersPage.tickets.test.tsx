// 文件版本：V0.03
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import type { CustomerService } from "@complex/customer-core";

import { MyOrdersPage } from "./MyOrdersPage";

// BSM「查看我的订单、我的票、我的权益和使用记录」；BSM「连接员工工作手机核销，核销后客人能看到使用记录」；
// BSM「第三方团购（美团/大众点评/抖音）购买的票按渠道来源在“我的订单/我的票”统一展示，渠道未接入前相关入口置灰、不展示伪造数据」；
// BSM「发起转赠后不冻结该权益」。
const ORDERS = [{ id: "order-1", orderNo: "T1", ticketTypeId: "tt-1", payStatus: "paid", issueStatus: "issued", status: "paid",
  salesChannel: "app", amountCent: 8800, quantity: 1 }];
const TICKET = { id: "e-1", ticketName: "夜场单人票", entitlementType: "entry", status: "active", totalTimes: 1, usedTimes: 0,
  remainingTimes: 1, numPeople: 1, validFrom: null, validTo: "2026-10-30T00:00:00Z", parentTicketId: "pt-1", slotIndex: 1,
  ticketNo: "TK-1", transferState: null, compensationKind: null };
const CHANNELS_OFF = [{ channel: "meituan", name: "美团", enabled: false }, { channel: "dianping", name: "大众点评", enabled: false },
  { channel: "douyin", name: "抖音", enabled: false }];

function makeService(overrides: Record<string, unknown> = {}) {
  return {
    listOrders: vi.fn().mockResolvedValue(ORDERS),
    listMyTickets: vi.fn().mockResolvedValue([TICKET]),
    listTicketChannels: vi.fn().mockResolvedValue(CHANNELS_OFF),
    listTicketUsages: vi.fn().mockResolvedValue([{ result: "success", resultLabel: "成功", verifiedAt: "2026-10-24T12:00:00Z", merchantName: "一号酒吧" }]),
    getTicketQr: vi.fn().mockReturnValue(new Promise(() => undefined)),
    ...overrides,
  };
}

function renderPage(service: ReturnType<typeof makeService>) {
  render(<MyOrdersPage service={service as unknown as CustomerService} />);
}

describe("MyOrdersPage 我的票、使用记录与渠道置灰", () => {
  it("ticketUsageRecordsShown：我的票按本人持有展示，每张票可看使用记录", async () => {
    const service = makeService();
    renderPage(service);
    await waitFor(() => expect(screen.queryByTestId("ticket-item")?.textContent ?? "").toContain("夜场单人票"));
    fireEvent.click(screen.getByTestId("ticket-usages-open"));
    await waitFor(() => expect(service.listTicketUsages).toHaveBeenCalledWith("e-1"));
    await waitFor(() => expect(screen.queryByTestId("ticket-usage-item")?.textContent ?? "").toContain("成功"));
    expect(screen.getByTestId("ticket-usage-item").textContent).toContain("一号酒吧");
  });

  it("pendingTransferTicketStillShowsCode：转赠待领取的票不冻结，照常可出示动态码", async () => {
    const service = makeService({ listMyTickets: vi.fn().mockResolvedValue([{ ...TICKET, transferState: "transferring" }]) });
    renderPage(service);
    await waitFor(() => expect(screen.queryByTestId("ticket-item")?.textContent ?? "").toContain("转赠待领取"));
    expect(screen.getByTestId("ticket-qr-open")).not.toBeDisabled();
    fireEvent.click(screen.getByTestId("ticket-qr-open"));
    await waitFor(() => expect(service.getTicketQr).toHaveBeenCalledWith("e-1"));
  });

  // 第 476 条（BSM:858「凡与客人有关的规则一律在其消费之前告知」）：待付订单继续付款前也提示。
  it("pendingOrderShowsFaultNoticesBeforePaying：待付订单的付款区显示当前故障提示", async () => {
    const service = makeService({ listOrders: vi.fn().mockResolvedValue([{ ...ORDERS[0], payStatus: "unpaid", issueStatus: "not_issued",
      status: "created", remainingCent: 8800, faultNotices: ["「碰碰车」的「3 号车」当前因故障停用，恢复前不能玩"] }]) });
    renderPage(service);
    await waitFor(() => expect(screen.queryByTestId("order-pay-online")).not.toBeNull());
    expect(screen.queryByTestId("order-fault-notices")?.textContent ?? "").toBe("「碰碰车」的「3 号车」当前因故障停用，恢复前不能玩");
  });

  // 第 1145 条（ENUM:40「已取消（客人或商户主动撤单）、已关闭（超过支付时限系统自动关闭，无人工干预）」）。
  it("cancelledOrdersSayClosedOrCancelled：超时关的写「已关闭」，人撤与出票失败取消的写「已取消」，待付的不写", async () => {
    const unpaid = { ...ORDERS[0], payStatus: "unpaid", issueStatus: "not_issued", closeReason: null };
    const service = makeService({ listOrders: vi.fn().mockResolvedValue([
      { ...unpaid, id: "o-1", orderNo: "T1", status: "created", remainingCent: 8800 },
      { ...unpaid, id: "o-2", orderNo: "T2", status: "cancelled" },
      { ...unpaid, id: "o-3", orderNo: "T3", status: "cancelled", closeReason: "timeout" },
      { ...unpaid, id: "o-4", orderNo: "T4", status: "cancelled", payStatus: "paid" },
    ]) });
    renderPage(service);
    await waitFor(() => expect(screen.queryAllByTestId("order-item").map((item) => item.textContent?.match(/已关闭|已取消/g)))
      .toEqual([null, ["已取消"], ["已关闭"], ["已取消"]]));
  });

  it("channelOrdersEntryGreyedWhenNotConnected：第三方渠道未接入时入口置灰、不展示样例", async () => {
    const service = makeService();
    renderPage(service);
    await waitFor(() => expect(screen.queryByTestId("ticket-channel-meituan")).not.toBeNull());
    await waitFor(() => expect(screen.getByTestId("ticket-channel-meituan")).toBeDisabled());
    expect(screen.getByTestId("ticket-channel-meituan").textContent).toContain("美团（渠道未接入）");
    expect(screen.getByTestId("ticket-channel-dianping")).toBeDisabled();
    expect(screen.getByTestId("ticket-channel-douyin")).toBeDisabled();
    expect(screen.getAllByTestId("order-item")).toHaveLength(1);
  });
});
