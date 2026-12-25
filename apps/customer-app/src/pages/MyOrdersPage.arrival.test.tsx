// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import dayjs from "dayjs";
import { afterEach, describe, expect, it, vi } from "vitest";

import type { CustomerService } from "@complex/customer-core";

import { platform } from "../platform";
import { MyOrdersPage } from "./MyOrdersPage";

// 第 1214 条（ENUM:148「故障当天本人到场、在手机上完成现场登记的持票客人（登记时系统核对手机定位在综合体范围内）」）：能登记的票给按钮，
// 点了才取定位；取不到定位不发请求；后端拒绝原话显示；登记后标延期与新有效期。
const EXTENDED_TO = "2027-12-25T03:00:00Z";
const ride = { id: "r1", ticketName: "夜场通票", entitlementType: "amusement_pass", status: "active", totalTimes: 1, usedTimes: 0, remainingTimes: 1,
  numPeople: 1, validFrom: null, validTo: "2026-12-31T00:00:00Z", parentTicketId: "pt-1", slotIndex: 1, ticketNo: "TK-1", transferState: null,
  compensationKind: null, faultArrivalOpen: true };
const OFFER = "今天游乐园全园故障，到现场登记可延期";

function setup(over: Record<string, unknown> = {}, tickets: unknown[] = [ride]) {
  const service = {
    listOrders: vi.fn().mockResolvedValue([]),
    listMyTickets: vi.fn().mockResolvedValue(tickets),
    listTicketChannels: vi.fn().mockResolvedValue([]),
    registerFaultArrival: vi.fn().mockResolvedValue({ parentTicketId: "pt-1", shares: [{ slotIndex: 1, validTo: EXTENDED_TO }] }),
    ...over,
  };
  render(<MyOrdersPage service={service as unknown as CustomerService} />);
  return service;
}

const page = () => screen.getByTestId("my-orders-page").textContent ?? "";

afterEach(() => vi.restoreAllMocks());

describe("MyOrdersPage 故障当天到场登记", () => {
  it("registerSendsLocationThenShowsExtension：点了才取定位，带经纬度登记，刷新后标延期与新有效期", async () => {
    const service = setup();
    await waitFor(() => expect(page()).toContain(OFFER));
    const position = vi.spyOn(platform, "currentPosition").mockResolvedValue({ latitude: 30.1, longitude: 120.2 });
    expect(position).not.toHaveBeenCalled();
    service.listMyTickets.mockResolvedValue([{ ...ride, validTo: EXTENDED_TO, compensationKind: "extend", faultArrivalOpen: false }]);
    fireEvent.click(screen.getByTestId("ticket-fault-arrival-register"));
    await waitFor(() => expect(page()).toContain(`延期（第1人） · 有效期至 ${dayjs(EXTENDED_TO).format("YYYY年M月D日")}`));
    expect(service.registerFaultArrival).toHaveBeenCalledWith("pt-1", { latitude: 30.1, longitude: 120.2 });
    expect(page()).not.toContain(OFFER);
  });

  it("noLocationNoRequest：取不到定位就地提示，不发请求", async () => {
    const service = setup();
    await waitFor(() => expect(page()).toContain(OFFER));
    vi.spyOn(platform, "currentPosition").mockResolvedValue(null);
    fireEvent.click(screen.getByTestId("ticket-fault-arrival-register"));
    await waitFor(() => expect(page()).toContain("没有取到手机定位，请打开定位权限后再登记"));
    expect(service.registerFaultArrival).not.toHaveBeenCalled();
  });

  it("refusalShownInServerWords：后端说不在范围内，原话显示", async () => {
    setup({ registerFaultArrival: vi.fn().mockRejectedValue(new Error("您现在不在综合体范围内，请到现场后再登记")) });
    await waitFor(() => expect(page()).toContain(OFFER));
    vi.spyOn(platform, "currentPosition").mockResolvedValue({ latitude: 31, longitude: 121 });
    fireEvent.click(screen.getByTestId("ticket-fault-arrival-register"));
    await waitFor(() => expect(page()).toContain("您现在不在综合体范围内，请到现场后再登记"));
  });

  it("noButtonWhenNotOpen：不能登记的票没有按钮", async () => {
    setup({}, [{ ...ride, faultArrivalOpen: false }]);
    await waitFor(() => expect(page()).toContain("夜场通票"));
    expect(page()).not.toContain(OFFER);
    expect(screen.queryByTestId("ticket-fault-arrival-register")).toBeNull();
  });
});
