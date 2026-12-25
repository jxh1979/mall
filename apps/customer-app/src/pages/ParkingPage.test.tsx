// 文件版本：V0.05
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import { ParkingPage } from "./ParkingPage";
import { ApiError } from "@complex/customer-core";
import type { CustomerService, ParkingVoucherPurchase } from "@complex/customer-core";
import { platform } from "../platform";

// 单测里配一个允许的 H5 支付主机（正式支付资料未到，打包产物不带此值）。
vi.mock("../api", async (importOriginal) => ({ ...(await importOriginal<typeof import("../api")>()), CUSTOMER_PAY_HOSTS: ["pay.example.com"] }));

// 第 886 条（BSM:1437）：本项目停车抵免券规则、本人可用张数、自己买的券。
const VOUCHERS = { projectId: "proj-1", creditMinutes: 120, voucherPointsCost: 500, voucherPriceCent: 2000, catalogItemId: "item-1",
  availableCount: 2, purchases: [] as ParkingVoucherPurchase[] };
/** 停了 3 小时、每小时 ¥10：不用券 ¥30，用一张（2 小时）¥10，用两张 ¥0。 */
const quoteWith = (count: number, over = {}) => ({ parkingSessionId: "ps-7", projectId: "proj-1", plateNo: "粤A77777", tempCode: null,
  enteredAt: "2026-10-21T02:00:00Z", grossFeeCent: 3000, feeCent: [3000, 1000, 0][count], paidCent: 0, dueCent: [3000, 1000, 0][count], graceUntil: null,
  voucherCount: count, voucherAvailableCount: 2, creditMinutes: count * 120, creditOffsetHours: [0, 2, 3][count], freeUntil: null, newVoucherIncluded: count > 0, ...over });
const CASHIER = { kind: "h5_url", params: { url: "https://pay.example.com/cashier?no=7" } };
const parkingService = (over = {}) => ({
  getParkingVouchers: vi.fn().mockResolvedValue(VOUCHERS),
  findParkingSession: vi.fn().mockImplementation(async (_project: string, _code: string, count = 2) => quoteWith(count)),
  createParkingPayment: vi.fn(), confirmParkingPayment: vi.fn(), redeemPoints: vi.fn(),
  createParkingVoucherOrder: vi.fn(), confirmParkingVoucherOrder: vi.fn(), refundParkingVoucherOrder: vi.fn(), ...over,
});
/** 打开页面、等抵免券规则出来；lookUp 时再按车牌查费。 */
async function openPage(service: ReturnType<typeof parkingService>, lookUp = true) {
  render(<ParkingPage service={service as unknown as CustomerService} initialProjectId="proj-1" initialCode="粤A77777" />);
  await waitFor(() => expect(screen.queryByTestId("parking-vouchers")).not.toBeNull());
  if (!lookUp) return;
  fireEvent.click(screen.getByRole("button", { name: "查询停车费" }));
  await waitFor(() => expect(screen.queryByTestId("parking-due")).not.toBeNull());
  await waitFor(() => expect(screen.getByRole("button", { name: "查询停车费" })).toBeEnabled());
}
const REFUNDING_TEXT = "这笔付款没有用于本次停车，将按原付款方式退回，请重新查费";

// HP-P01（BSM L1435「出口扫码支付，或在官方 App/小程序提前缴费后在离场宽限时限内离场」；L1433 无牌车凭临时码缴费）。
describe("ParkingPage", () => {
  it("lookupPayAndShowGraceDeadline：查车 → 显示停车费与应缴 → 支付确认后显示离场宽限截止", async () => {
    const service = {
      getParkingVouchers: vi.fn().mockResolvedValue({ ...VOUCHERS, availableCount: 0 }),
      findParkingSession: vi.fn().mockResolvedValue({ parkingSessionId: "ps-1", projectId: "proj-1", plateNo: "粤A12345",
        enteredAt: "2026-10-21T02:00:00Z", feeCent: 1500, paidCent: 0, dueCent: 1500, graceUntil: null, voucherCount: 0, voucherAvailableCount: 0 }),
      createParkingPayment: vi.fn().mockResolvedValue({ id: "ppay-1", amountCent: 1500, status: "pending", paymentUrl: null,
        launch: { kind: "h5_url", params: { url: "https://pay.example.com/cashier?no=9" } } }),
      confirmParkingPayment: vi.fn().mockResolvedValue({ id: "ppay-1", amountCent: 1500, status: "paid",
        graceUntil: "2026-10-21T05:15:00Z" }),
    } as unknown as CustomerService;

    const openPayment = vi.spyOn(platform, "openPayment").mockResolvedValue(true);
    render(<ParkingPage service={service} initialProjectId="proj-1" />);
    await waitFor(() => expect(screen.queryByLabelText("车牌号或临时码")).not.toBeNull());
    fireEvent.change(screen.getByLabelText("车牌号或临时码"), { target: { value: "粤A12345" } });
    fireEvent.click(screen.getByRole("button", { name: "查询停车费" }));
    await waitFor(() => expect(screen.queryByTestId("parking-due")?.textContent ?? "").toContain("¥15.00"));
    expect(service.findParkingSession).toHaveBeenCalledWith("proj-1", "粤A12345", undefined);

    fireEvent.click(screen.getByRole("button", { name: "去缴费" }));
    await waitFor(() => expect(service.createParkingPayment).toHaveBeenCalledWith("ps-1", 0));
    // 付款页交系统打开（客人包不在应用内加载远程网页）。
    await waitFor(() => expect(screen.queryByRole("button", { name: /前往支付/ })).not.toBeNull());
    await waitFor(() => expect(screen.getByRole("button", { name: /前往支付/ })).toBeEnabled());
    fireEvent.click(screen.getByRole("button", { name: /前往支付/ }));
    await waitFor(() => expect(openPayment).toHaveBeenCalledWith("https://pay.example.com/cashier?no=9"));
    fireEvent.click(screen.getByRole("button", { name: "我已完成支付" }));
    await waitFor(() => expect(screen.queryByTestId("parking-grace")?.textContent ?? "").toContain("离场"));
    expect(service.confirmParkingPayment).toHaveBeenCalledWith("ppay-1");
  });

  // 第 886 条（BSM:1448「客人在官方 App/小程序缴费并查看停车抵免券」；BSM:1437 每张抵扣时长、兑换所需积分、售价按项目可配）。
  it("voucherRulesAndAvailableCountShown：显示每张抵多少分钟、多少积分、多少元和本人可用张数；没配齐参数时整块不显示", async () => {
    const { unmount } = render(<ParkingPage service={parkingService() as unknown as CustomerService} initialProjectId="proj-1" />);
    await waitFor(() => expect(screen.queryByTestId("parking-vouchers")?.textContent ?? "").toContain("可用 2 张"));
    const text = screen.getByTestId("parking-vouchers").textContent ?? "";
    expect(text).toContain("兑换或购买的每张抵 120 分钟停车");
    expect(text).toContain("500 积分");
    expect(text).toContain("¥20.00");
    unmount();
    const unset = parkingService({ getParkingVouchers: vi.fn().mockRejectedValue(new Error("该项目尚未配置停车业务参数")) });
    render(<ParkingPage service={unset as unknown as CustomerService} initialProjectId="proj-1" />);
    await waitFor(() => expect(unset.getParkingVouchers).toHaveBeenCalledWith("proj-1"));
    expect(screen.queryByTestId("parking-vouchers")).toBeNull();
    expect(screen.queryByText(/消费抵免|门槛/)).toBeNull();
  });

  // 规矩 100「一次停车可以用多张」；BSM:1098「顾客付款前可以更换或取消」：默认系统算好的张数，可减到 0 不用券，下单带上当前张数。
  it("voucherCountCanBeReduced：减一张、减到 0 后应缴变化，抵扣行写明几张共几分钟，下单带上张数", async () => {
    const service = parkingService({ createParkingPayment: vi.fn().mockResolvedValue({ id: "ppay-7", amountCent: 3000, status: "pending", launch: CASHIER }) });
    await openPage(service);
    expect(screen.queryByTestId("parking-voucher-count")?.textContent ?? "").toBe("2 张（可用 2 张）");
    expect(screen.getByText("停车抵免券 2 张（共 240 分钟）")).toBeInTheDocument();
    expect(screen.getByTestId("parking-credit-offset").textContent).toContain("¥30.00");
    expect(screen.getByRole("button", { name: "使用抵免券离场" })).toBeEnabled();
    expect(screen.getByRole("button", { name: "多用一张停车抵免券" })).toBeDisabled();

    fireEvent.click(screen.getByRole("button", { name: "少用一张停车抵免券" }));
    await waitFor(() => expect(screen.getByTestId("parking-due").textContent).toBe("¥10.00"));
    expect(service.findParkingSession).toHaveBeenLastCalledWith("proj-1", "粤A77777", 1);
    expect(screen.getByText("停车抵免券 1 张（共 120 分钟）")).toBeInTheDocument();
    await waitFor(() => expect(screen.getByRole("button", { name: "少用一张停车抵免券" })).toBeEnabled());
    fireEvent.click(screen.getByRole("button", { name: "少用一张停车抵免券" }));
    await waitFor(() => expect(screen.getByTestId("parking-due").textContent).toBe("¥30.00"));
    expect(screen.queryByTestId("parking-credit-offset")).toBeNull();
    await waitFor(() => expect(screen.getByRole("button", { name: "去缴费" })).toBeEnabled());
    fireEvent.click(screen.getByRole("button", { name: "去缴费" }));
    await waitFor(() => expect(service.createParkingPayment).toHaveBeenCalledWith("ps-7", 0));
  });

  // 每日封顶时少一张就一分不少收：返回的张数落到 0，再加要从客人上次选的张数往上加，不会卡在 0。
  it("voucherCountUsesReturnedValueAndCanGoBackUp：张数以返回的为准，还能加回去", async () => {
    const service = parkingService({ findParkingSession: vi.fn().mockImplementation(async (_project: string, _code: string, count = 2) => quoteWith(count === 2 ? 2 : 0)) });
    await openPage(service);
    fireEvent.click(screen.getByRole("button", { name: "少用一张停车抵免券" }));
    await waitFor(() => expect(screen.queryByTestId("parking-voucher-count")?.textContent ?? "").toBe("0 张（可用 2 张）"));
    await waitFor(() => expect(screen.getByRole("button", { name: "多用一张停车抵免券" })).toBeEnabled());
    fireEvent.click(screen.getByRole("button", { name: "多用一张停车抵免券" }));
    await waitFor(() => expect(screen.getByTestId("parking-voucher-count").textContent).toBe("2 张（可用 2 张）"));
    expect(service.findParkingSession).toHaveBeenLastCalledWith("proj-1", "粤A77777", 2);
  });

  it("voucherFullyCoversFee：抵到 0 元用券离场，直接显示离场宽限截止", async () => {
    const service = parkingService({ createParkingPayment: vi.fn().mockResolvedValue({ id: "ppay-2", amountCent: 0, status: "paid", graceUntil: "2026-10-21T05:15:00Z" }) });
    await openPage(service);
    await waitFor(() => expect(screen.queryByRole("button", { name: "使用抵免券离场" })).not.toBeNull());
    fireEvent.click(screen.getByRole("button", { name: "使用抵免券离场" }));
    await waitFor(() => expect(screen.queryByTestId("parking-grace")?.textContent ?? "").toContain("离场"));
    expect(service.createParkingPayment).toHaveBeenCalledWith("ps-7", 2);
    expect(service.confirmParkingPayment).not.toHaveBeenCalled();
    expect(service.getParkingVouchers).toHaveBeenCalledTimes(2);
  });

  // 第 1186 条（BSM:1437「获赠券按次数抵扣，一张抵一次停车」「从车辆入场起免费，最多免费 24 小时，并且最晚免费到赠送时间后满 24 小时」）。
  const FREE_UNTIL = "2026-10-22T02:00:00Z";
  const localTime = (iso: string) => new Date(iso).toLocaleString("zh-CN", { hour12: false });

  it("giftShowsFreeUntil：只用获赠券时写免费到几点，不写分钟", async () => {
    await openPage(parkingService({ findParkingSession: vi.fn().mockResolvedValue(quoteWith(1, { feeCent: 0, dueCent: 0, creditMinutes: 0,
      creditOffsetHours: 3, freeUntil: FREE_UNTIL })) }));
    await waitFor(() => expect(screen.getByTestId("parking-page").textContent).toContain(`停车抵免券 1 张（获赠券免费到 ${localTime(FREE_UNTIL)}）`));
  });

  it("giftPlusTimeVoucherShowsBoth：获赠券与按时长的券一起用时两样都写", async () => {
    await openPage(parkingService({ findParkingSession: vi.fn().mockResolvedValue(quoteWith(2, { creditMinutes: 120, freeUntil: FREE_UNTIL })) }));
    await waitFor(() => expect(screen.getByTestId("parking-page").textContent)
      .toContain(`停车抵免券 2 张（获赠券免费到 ${localTime(FREE_UNTIL)}，另抵 120 分钟）`));
  });

  it("paidTextUsesTheLatestLeaveTime：用获赠券抵到 0 后写服务端给的最晚离场时刻，不说成离场宽限", async () => {
    await openPage(parkingService({ createParkingPayment: vi.fn().mockResolvedValue({ id: "ppay-3", amountCent: 0, status: "paid", graceUntil: FREE_UNTIL }) }));
    fireEvent.click(screen.getByRole("button", { name: "使用抵免券离场" }));
    await waitFor(() => expect(screen.queryByTestId("parking-grace")?.textContent ?? "")
      .toBe(`已缴费 ¥0.00，请在 ${localTime(FREE_UNTIL)} 前离场；超过这个时间须补缴。`));
  });

  // 第 703 条查费按钮：券已用在本次停车上，再点只会得到「没有要缴的」。
  it("noNewVoucherShowsNothingToPay：应缴 0 又没有新用的券时不给按钮，写「当前无需缴费」", async () => {
    await openPage(parkingService({ findParkingSession: vi.fn().mockResolvedValue(quoteWith(1, { feeCent: 0, dueCent: 0, newVoucherIncluded: false })) }));
    await waitFor(() => expect(screen.getByTestId("parking-page").textContent).toContain("当前无需缴费"));
    expect(screen.queryByRole("button", { name: /去缴费|使用抵免券离场/ })).toBeNull();
  });

  // 第 1261 条（BSM:1436「提前缴费后在离场宽限时限内离场」）：缴过 ¥20.00、宽限还没到又多出 ¥10.00 时不用再付。
  it.each([
    ["宽限内不给付款按钮，写最晚离场时刻", "2099-01-01T00:00:00Z", 0],
    ["过了宽限须补缴", "2020-01-01T00:00:00Z", 1],
  ])("noPaymentWithinGrace：%s", async (_name, graceUntil, payButtons) => {
    await openPage(parkingService({ findParkingSession: vi.fn().mockResolvedValue(quoteWith(1, { paidCent: 2000, feeCent: 3000, dueCent: 1000, graceUntil })) }));
    await waitFor(() => expect(screen.queryAllByRole("button", { name: /去缴费|使用抵免券离场/ })).toHaveLength(payButtons));
    expect(screen.getByTestId("parking-due").textContent).toBe("¥10.00");
    const page = screen.getByTestId("parking-page").textContent ?? "";
    expect(page.includes(`请在 ${localTime(graceUntil)} 前离场；超过这个时间须补缴。`)).toBe(payButtons === 0);
    expect(page).not.toContain("当前无需缴费");
  });

  // 台账旧条第 11 条「少收了就按少收金额折回的小时数」：金额＝停车费−max(抵后应收, 已缴)。停 4 小时 ¥40、已缴 ¥30、抵后 ¥20 → 只少收 ¥10。
  it("offsetShowsActualShortfallWhenPaidExceedsFee：已缴高于抵后应收时按实际少收显示", async () => {
    const service = parkingService({ findParkingSession: vi.fn().mockResolvedValue(quoteWith(1, { grossFeeCent: 4000, feeCent: 2000, paidCent: 3000,
      dueCent: 0, creditOffsetHours: 1 })) });
    await openPage(service);
    expect(screen.queryByTestId("parking-credit-offset")?.textContent ?? "").toContain("¥10.00");
    expect(screen.getByTestId("parking-due").textContent).toContain("¥0.00");
  });

  // 券刚被别的车用掉或到期：说明原因，按系统自动的张数重新查费，不悄悄改价。
  it("voucherUnavailableRequeriesAutomatically：下单报券不够时显示原因并重新查费", async () => {
    const service = parkingService({ createParkingPayment: vi.fn().mockRejectedValue(new ApiError("这张券刚用在另一辆车的缴费上，请重新查费",
      { detail: { path: "", status: 409, requestId: null, raw: "" }, detailCode: "PARKING_VOUCHER_UNAVAILABLE" })) });
    await openPage(service);
    service.findParkingSession.mockResolvedValue(quoteWith(1, { voucherAvailableCount: 1 }));
    await waitFor(() => expect(screen.queryByRole("button", { name: "使用抵免券离场" })).not.toBeNull());
    fireEvent.click(screen.getByRole("button", { name: "使用抵免券离场" }));
    await waitFor(() => expect(screen.queryByText("这张券刚用在另一辆车的缴费上，请重新查费")).not.toBeNull());
    await waitFor(() => expect(screen.getByTestId("parking-voucher-count").textContent).toBe("1 张（可用 1 张）"));
    expect(service.findParkingSession).toHaveBeenLastCalledWith("proj-1", "粤A77777", undefined);
    expect(screen.queryByTestId("parking-grace")).toBeNull();
  });

  // BSM:1437「用积分兑换」：先确认再调现成积分兑换，成功后张数与停车费都重取。
  it("redeemVoucherWithPoints：确认后兑换一张，张数与停车费重取", async () => {
    const service = parkingService({ redeemPoints: vi.fn().mockResolvedValue({ id: "rd-1" }) });
    await openPage(service);
    await waitFor(() => expect(screen.queryByTestId("parking-voucher-redeem")).not.toBeNull());
    service.getParkingVouchers.mockResolvedValue({ ...VOUCHERS, availableCount: 3 });
    service.findParkingSession.mockResolvedValue(quoteWith(2, { voucherAvailableCount: 3 }));
    fireEvent.click(screen.getByTestId("parking-voucher-redeem"));
    await waitFor(() => expect(screen.queryByRole("button", { name: "确认兑换" })).not.toBeNull());
    expect(service.redeemPoints).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole("button", { name: "确认兑换" }));
    await waitFor(() => expect(service.redeemPoints).toHaveBeenCalledWith("item-1", 1));
    await waitFor(() => expect(screen.getByTestId("parking-vouchers").textContent).toContain("可用 3 张"));
    await waitFor(() => expect(screen.getByTestId("parking-voucher-count").textContent).toBe("2 张（可用 3 张）"));
  });

  // BSM:1437「花钱购买」；规矩 50 以付款成功为准：渠道确认收款才多一张；渠道不可用只说未扣款。
  it("buyVoucher：付款成功后张数加一；渠道不可用显示「支付暂不可用，未扣款」", async () => {
    const openPayment = vi.spyOn(platform, "openPayment").mockResolvedValue(true);
    const service = parkingService({
      createParkingVoucherOrder: vi.fn().mockResolvedValueOnce({ id: "pvo-1", amountCent: 2000, creditMinutes: 120, status: "pending", launch: CASHIER })
        .mockResolvedValue({ id: "pvo-2", amountCent: 2000, creditMinutes: 120, status: "pending", paymentUrl: null, launch: null }),
      confirmParkingVoucherOrder: vi.fn().mockResolvedValue({ id: "pvo-1", amountCent: 2000, creditMinutes: 120, status: "paid" }),
    });
    await openPage(service, false);
    await waitFor(() => expect(screen.queryByTestId("parking-voucher-buy")).not.toBeNull());
    fireEvent.click(screen.getByTestId("parking-voucher-buy"));
    await waitFor(() => expect(screen.queryByRole("button", { name: "前往支付 ¥20.00" })).not.toBeNull());
    expect(service.createParkingVoucherOrder).toHaveBeenCalledWith("proj-1");
    await waitFor(() => expect(screen.getByRole("button", { name: "前往支付 ¥20.00" })).toBeEnabled());
    fireEvent.click(screen.getByRole("button", { name: "前往支付 ¥20.00" }));
    await waitFor(() => expect(openPayment).toHaveBeenCalledWith("https://pay.example.com/cashier?no=7"));
    service.getParkingVouchers.mockResolvedValue({ ...VOUCHERS, availableCount: 3 });
    await waitFor(() => expect(screen.getByRole("button", { name: "我已完成支付" })).toBeEnabled());
    fireEvent.click(screen.getByRole("button", { name: "我已完成支付" }));
    await waitFor(() => expect(screen.getByTestId("parking-vouchers").textContent).toContain("可用 3 张"));
    expect(service.confirmParkingVoucherOrder).toHaveBeenCalledWith("pvo-1");
    expect(screen.queryByRole("button", { name: "我已完成支付" })).toBeNull();

    await waitFor(() => expect(screen.getByTestId("parking-voucher-buy")).toBeEnabled());
    fireEvent.click(screen.getByTestId("parking-voucher-buy"));
    await waitFor(() => expect(screen.queryByTestId("parking-voucher-payment-unavailable")?.textContent ?? "").toContain("支付暂不可用，未扣款"));
    expect(screen.queryByRole("button", { name: "我已完成支付" })).toBeNull();
  });

  const purchase = (orderId: string, status: ParkingVoucherPurchase["status"]): ParkingVoucherPurchase => ({ orderId, amountCent: 2000,
    creditMinutes: 120, paidAt: "2026-10-20T02:00:00Z", status });

  // 规矩 100「花钱买的券没用过的，客人在 App 或小程序申请，券当场作废，钱原路退回」：财务核实成功前只说退款处理中。
  it("refundPurchasedVoucher：先确认再退，退后显示退款处理中、可用张数减一；已退款的没有按钮", async () => {
    const service = parkingService({ refundParkingVoucherOrder: vi.fn().mockResolvedValue({ orderId: "pvo-1", amountCent: 2000, refundStatus: "refunding" }),
      getParkingVouchers: vi.fn().mockResolvedValue({ ...VOUCHERS, purchases: [purchase("pvo-1", "refundable"), purchase("pvo-0", "refunded")] }) });
    await openPage(service, false);
    expect(screen.queryByTestId("parking-voucher-purchase-pvo-0")?.textContent ?? "").toContain("已退款");
    expect(screen.queryByTestId("parking-voucher-refund-pvo-0")).toBeNull();
    fireEvent.click(screen.getByTestId("parking-voucher-refund-pvo-1"));
    await waitFor(() => expect(screen.queryByText("退款后这张券马上作废，¥20.00 由财务核实后按原付款方式退回")).not.toBeNull());
    expect(service.refundParkingVoucherOrder).not.toHaveBeenCalled();
    service.getParkingVouchers.mockResolvedValue({ ...VOUCHERS, availableCount: 1, purchases: [purchase("pvo-1", "refunding"), purchase("pvo-0", "refunded")] });
    fireEvent.click(screen.getByRole("button", { name: "确认退款" }));
    await waitFor(() => expect(screen.getByTestId("parking-voucher-purchase-pvo-1").textContent).toContain("退款处理中"));
    expect(service.refundParkingVoucherOrder).toHaveBeenCalledWith("pvo-1");
    expect(screen.getByTestId("parking-vouchers").textContent).toContain("可用 1 张");
    expect(screen.queryByTestId("parking-voucher-refund-pvo-1")).toBeNull();
    expect(document.body.textContent).not.toContain("退款成功");
  });

  it("refundRejectedShowsReasonAndRefreshes：券已用掉不能退时显示原因，列表重取", async () => {
    const service = parkingService({ refundParkingVoucherOrder: vi.fn().mockRejectedValue(new Error("这张券已经用在停车缴费上，不能退款")),
      getParkingVouchers: vi.fn().mockResolvedValue({ ...VOUCHERS, purchases: [purchase("pvo-1", "refundable")] }) });
    await openPage(service, false);
    await waitFor(() => expect(screen.queryByTestId("parking-voucher-refund-pvo-1")).not.toBeNull());
    service.getParkingVouchers.mockResolvedValue({ ...VOUCHERS, availableCount: 1 });
    fireEvent.click(screen.getByTestId("parking-voucher-refund-pvo-1"));
    await waitFor(() => expect(screen.queryByRole("button", { name: "确认退款" })).not.toBeNull());
    fireEvent.click(screen.getByRole("button", { name: "确认退款" }));
    await waitFor(() => expect(screen.queryByText("这张券已经用在停车缴费上，不能退款")).not.toBeNull());
    await waitFor(() => expect(screen.queryByTestId("parking-voucher-purchase-pvo-1")).toBeNull());
  });

  // 第 868 条线上付款不重收：付成的钱没有用于本次停车、要退回时，两种来历同一句话，照常显示这次停车还应缴多少。
  it.each([
    ["同一次停车另一笔已付成：重新查费后应缴为 0", quoteWith(1, { paidCent: 1000, dueCent: 0, graceUntil: "2099-01-01T00:00:00Z" }), "¥0.00", 0],
    ["券已换到别的车：重新查费后仍需缴费", quoteWith(0, { voucherAvailableCount: 0 }), "¥30.00", 1],
  ])("refundingPaymentAsksToRequery：%s", async (_name, requeried, due, payButtons) => {
    const service = parkingService({
      findParkingSession: vi.fn().mockResolvedValue(quoteWith(1)),
      createParkingPayment: vi.fn().mockResolvedValue({ id: "ppay-7", amountCent: 1000, status: "pending", launch: CASHIER }),
      confirmParkingPayment: vi.fn().mockResolvedValue({ id: "ppay-7", amountCent: 1000, status: "refunding", graceUntil: null }),
    });
    await openPage(service);
    await waitFor(() => expect(screen.queryByRole("button", { name: "去缴费" })).not.toBeNull());
    fireEvent.click(screen.getByRole("button", { name: "去缴费" }));
    await waitFor(() => expect(screen.queryByRole("button", { name: "我已完成支付" })).not.toBeNull());
    service.findParkingSession.mockResolvedValue(requeried);
    await waitFor(() => expect(screen.getByRole("button", { name: "我已完成支付" })).toBeEnabled());
    fireEvent.click(screen.getByRole("button", { name: "我已完成支付" }));
    await waitFor(() => expect(screen.queryByText(REFUNDING_TEXT)).not.toBeNull());
    await waitFor(() => expect(screen.getByTestId("parking-due").textContent).toBe(due));
    expect(screen.queryByTestId("parking-grace")).toBeNull();
    expect(document.body.textContent).not.toMatch(/已缴费|重复付款/);
    expect(screen.queryAllByRole("button", { name: /去缴费|使用抵免券离场/ })).toHaveLength(payButtons);
  });

  // OpenAPI 客人停车缴费下单：支付渠道未配置时拉起参数与支付链接为空——客户端显示「支付暂不可用，未扣款」，不给「我已完成支付」。
  it("paymentUnavailableShowsNotCharged：在线支付未配置时显示「支付暂不可用，未扣款」，不给假的已付入口", async () => {
    const service = {
      getParkingVouchers: vi.fn().mockResolvedValue({ ...VOUCHERS, availableCount: 0 }),
      findParkingSession: vi.fn().mockResolvedValue({ parkingSessionId: "ps-9", projectId: "proj-1", plateNo: "粤A99999",
        enteredAt: "2026-10-21T02:00:00Z", feeCent: 1500, paidCent: 0, dueCent: 1500, graceUntil: null, voucherCount: 0, voucherAvailableCount: 0 }),
      createParkingPayment: vi.fn().mockResolvedValue({ id: "ppay-9", amountCent: 1500, status: "pending", paymentUrl: null, launch: null }),
      confirmParkingPayment: vi.fn(),
    } as unknown as CustomerService;

    render(<ParkingPage service={service} initialProjectId="proj-1" initialCode="粤A99999" />);
    await waitFor(() => expect(screen.queryByRole("button", { name: "查询停车费" })).not.toBeNull());
    await waitFor(() => expect(screen.getByRole("button", { name: "查询停车费" })).toBeEnabled());
    fireEvent.click(screen.getByRole("button", { name: "查询停车费" }));
    await waitFor(() => expect(screen.queryByRole("button", { name: "去缴费" })).not.toBeNull());
    await waitFor(() => expect(screen.getByRole("button", { name: "去缴费" })).toBeEnabled());
    fireEvent.click(screen.getByRole("button", { name: "去缴费" }));
    await waitFor(() => expect(screen.queryByTestId("parking-payment-unavailable")?.textContent ?? "").toContain("支付暂不可用，未扣款"));
    expect(screen.queryByRole("button", { name: "我已完成支付" })).toBeNull();
    expect(service.confirmParkingPayment).not.toHaveBeenCalled();
  });

  // BSM L1435「出口扫码支付，或在官方 App/小程序提前缴费后在离场宽限时限内离场」：从首页入口进入（不带项目）也能按车牌查费——
  // 只有一个综合体就直接用它，所用综合体报给外壳（请求带 X-Project-Id）。
  const project = (projectId: string, projectName: string) => ({ projectId, projectName, address: null, intro: null, announcement: null,
    businessHours: [] });
  const lookupService = () => ({
    listProjects: vi.fn().mockResolvedValue([project("proj-1", "长沙综合体")]),
    getParkingVouchers: vi.fn().mockResolvedValue({ ...VOUCHERS, availableCount: 0 }),
    findParkingSession: vi.fn().mockResolvedValue({ parkingSessionId: "ps-5", projectId: "proj-1", plateNo: "粤A55555",
      enteredAt: "2026-10-24T02:00:00Z", feeCent: 500, paidCent: 0, dueCent: 500, graceUntil: null, voucherCount: 0, voucherAvailableCount: 0 }),
    createParkingPayment: vi.fn(),
    confirmParkingPayment: vi.fn(),
  });

  it("homeEntryWithoutProjectUsesTheOnlyProject：首页入口进入、只有一个综合体时直接按车牌查费", async () => {
    const service = lookupService();
    const onProject = vi.fn();
    render(<ParkingPage service={service as unknown as CustomerService} onProject={onProject} />);
    await waitFor(() => expect(screen.queryByLabelText("车牌号或临时码")).not.toBeNull());
    fireEvent.change(screen.getByLabelText("车牌号或临时码"), { target: { value: "粤A55555" } });
    await waitFor(() => expect(screen.getByRole("button", { name: "查询停车费" })).toBeEnabled());
    fireEvent.click(screen.getByRole("button", { name: "查询停车费" }));
    await waitFor(() => expect(service.findParkingSession).toHaveBeenCalledWith("proj-1", "粤A55555", undefined));
    await waitFor(() => expect(screen.queryByTestId("parking-due")?.textContent ?? "").toContain("¥5.00"));
    expect(onProject).toHaveBeenCalledWith("proj-1");
    expect(screen.queryByText(/请扫描停车场出口二维码/)).toBeNull();
  });

  // 多个综合体时由客人选停车场所在综合体再查；客人端已暂停服务的综合体不列（PGM「关闭后菜单不可见或不可点」）。
  it("homeEntryWithSeveralProjectsLetsGuestChoose：多个综合体先选再查，暂停服务的不列", async () => {
    const service = lookupService();
    service.listProjects.mockResolvedValue([project("proj-1", "长沙综合体"), project("proj-2", "株洲综合体"), project("proj-3", "湘潭综合体")]);
    const onProject = vi.fn();
    render(<ParkingPage service={service as unknown as CustomerService} onProject={onProject} projectOpen={(id: string) => id !== "proj-3"} />);
    await waitFor(() => expect(screen.queryByRole("combobox", { name: "停车场所在综合体" })).not.toBeNull());
    fireEvent.change(screen.getByLabelText("车牌号或临时码"), { target: { value: "粤A55555" } });
    expect(screen.getByRole("button", { name: "查询停车费" })).toBeDisabled();
    fireEvent.mouseDown(screen.getByRole("combobox", { name: "停车场所在综合体" }));
    await waitFor(() => expect(screen.queryByTitle("株洲综合体")).not.toBeNull());
    expect(screen.queryByTitle("湘潭综合体")).toBeNull();
    fireEvent.click(screen.getByTitle("株洲综合体"));
    await waitFor(() => expect(screen.getByRole("button", { name: "查询停车费" })).toBeEnabled());
    fireEvent.click(screen.getByRole("button", { name: "查询停车费" }));
    await waitFor(() => expect(service.findParkingSession).toHaveBeenCalledWith("proj-2", "粤A55555", undefined));
    expect(onProject).toHaveBeenCalledWith("proj-2");
    // 替身返回的仍是 proj-1 的券规则：不是所选综合体的不显示。
    expect(service.getParkingVouchers).toHaveBeenCalledWith("proj-2");
    expect(screen.queryByTestId("parking-vouchers")).toBeNull();
  });
});
