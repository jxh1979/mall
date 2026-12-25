// 文件版本：V0.04
// 票与订单：第三方渠道未接入置灰、不展示样例（BSM「渠道未接入前相关入口置灰、不展示伪造数据」）；我的票按父票聚合、补偿标注与使用记录
// （BSM「查看我的订单、我的票、我的权益和使用记录；「我的票」显示补偿标注及对应人份或次份的实际补偿有效期」）；
import { beforeEach, expect, test, vi } from "vitest";

import { fail, fire, flush, freshModules, installWx, mount, ok, q, text } from "./helpers.js";

const TOKEN = { customer_token: "tok-1" };
const ticket = (over) => ({
  ticket_name: "双人票", entitlement_type: "entry", status: "active", total_times: 1, used_times: 0, remaining_times: 1, num_people: 2,
  valid_from: "2026-10-01T00:00:00Z", valid_to: "2026-12-31T00:00:00Z", transfer_state: null, compensation_kind: null, ...over,
});
const TICKETS = [
  ticket({ id: "a1", parent_ticket_id: "P1", slot_index: 1, ticket_no: "NO-P1" }),
  ticket({ id: "a2", parent_ticket_id: "P1", slot_index: 2, ticket_no: "NO-P1" }),
  ticket({ id: "b1", parent_ticket_id: "P2", slot_index: 1, ticket_name: "单人通票", num_people: 1, used_times: 1, remaining_times: 0, ticket_no: "NO-P2" }),
  ticket({ id: "b1c", parent_ticket_id: "P2", slot_index: 1, ticket_name: "单人通票", num_people: 1, compensation_kind: "full_reissue", valid_to: "2026-11-30T12:00:00" }),
];
const ROUTES = {
  "GET /api/v1/customer/orders": ok([]),
  "GET /api/v1/customer/my-tickets": ok(TICKETS),
  "GET /api/v1/customer/ticket-channels": ok([
    { channel: "meituan", name: "美团", enabled: false },
    { channel: "dianping", name: "大众点评", enabled: false },
    { channel: "douyin", name: "抖音", enabled: false },
  ]),
};

beforeEach(() => freshModules());

test("channelsNotConnectedAreGreyedWithoutSampleOrders", async () => {
  installWx(ROUTES, TOKEN);
  const page = mount("pages/orders/index");
  await flush();
  const channels = text(q(page, "#channels"));
  expect(channels).toContain("美团（渠道未接入）");
  expect(channels).toContain("大众点评（渠道未接入）");
  expect(channels).toContain("抖音（渠道未接入）");
  expect(text(q(page, "#orders"))).toContain("暂无订单");
});

// 2026-10-25 操作员更正「即使注销，门票是不可以退的，除非碰上特殊安全情况」（撤回第十三批第 11 条）：客人端不设退票入口——
// 我的票不读退票申请、不显示「申请退票」。
test("myTicketsHaveNoRefundEntry", async () => {
  const { requests } = installWx(ROUTES, TOKEN);
  const page = mount("pages/orders/index");
  await flush();
  expect(requests.some((r) => r.key === "GET /api/v1/customer/ticket-refunds")).toBe(false);
  expect(q(page, "#group-P1")).not.toBeNull();
  expect(text(q(page, "#tickets"))).not.toContain("申请退票");
});

// 第 476 条（BSM:858「凡与客人有关的规则一律在其消费之前告知」）：待付订单继续付款前也提示当前故障。
test("pendingOrderShowsFaultNoticesBeforePaying", async () => {
  const notice = "「碰碰车」的「3 号车」当前因故障停用，恢复前不能玩";
  installWx({ ...ROUTES, "GET /api/v1/customer/orders": ok([{ id: "o1", order_no: "T1", ticket_type_id: "t1", quantity: 1, sales_channel: "miniapp",
    amount_cent: 5000, remaining_cent: 5000, pay_status: "unpaid", issue_status: "not_issued", status: "created", fault_notices: [notice] }]) }, TOKEN);
  const page = mount("pages/orders/index");
  await flush();
  expect(q(page, "#payment-o1", "#pay-online")).not.toBeNull();
  expect(text(q(page, "#payment-o1", "#pay-fault-notices"))).toBe(notice);
});

// 第 1145 条（ENUM:40「已取消（客人或商户主动撤单）、已关闭（超过支付时限系统自动关闭，无人工干预）」）：待付、人撤、超时关、出票失败取消四单。
test("cancelledOrdersSayClosedOrCancelled", async () => {
  const order = (id, over) => ({ id, order_no: id, ticket_type_id: "t1", quantity: 1, sales_channel: "miniapp", amount_cent: 5000,
    remaining_cent: 0, pay_status: "unpaid", issue_status: "not_issued", status: "cancelled", close_reason: null, ...over });
  installWx({ ...ROUTES, "GET /api/v1/customer/orders": ok([order("o1", { status: "created" }), order("o2"),
    order("o3", { close_reason: "timeout" }), order("o4", { pay_status: "paid" })]) }, TOKEN);
  const page = mount("pages/orders/index");
  await flush();
  expect(["o1", "o2", "o3", "o4"].map((id) => text(q(page, `#order-${id}`)).match(/已关闭|已取消/g)))
    .toEqual([null, ["已取消"], ["已关闭"], ["已取消"]]);
});

test("compensationTagAndUsageRecordsShown", async () => {
  const { requests } = installWx({
    ...ROUTES,
    "GET /api/v1/customer/tickets/b1/usages": ok([{ result: "success", result_label: "核销成功", verified_at: "2026-10-20T20:00:00Z", merchant_name: "蓝调酒吧" }]),
  }, TOKEN);
  const page = mount("pages/orders/index");
  await flush();
  expect(text(q(page, "#group-P2"))).toContain("补偿（第1人） · 补偿有效期至 2026年11月30日");
  expect(text(q(page, "#group-P1"))).toContain("第1人 出示二维码");
  fire(page, ["#usages-b1"], "tap");
  await flush();
  expect(requests.some((r) => r.key === "GET /api/v1/customer/tickets/b1/usages")).toBe(true);
  expect(text(q(page, "#usages"))).toContain("核销成功");
  expect(text(q(page, "#usages"))).toContain("蓝调酒吧");
});

// 第 1214 条（ENUM:148「故障当天本人到场、在手机上完成现场登记的持票客人（登记时系统核对手机定位在综合体范围内）」）。
const OFFER = "今天游乐园全园故障，到现场登记可延期";
const ARRIVAL = "POST /api/v1/customer/my-tickets/P1/fault-arrival";
const openTicket = ticket({ id: "a1", parent_ticket_id: "P1", slot_index: 1, entitlement_type: "amusement_pass", fault_arrival_open: true });

test("faultArrivalRegistersWithLocationAndShowsExtension", async () => {
  let rows = [openTicket];
  const { wx, requests } = installWx({ ...ROUTES, "GET /api/v1/customer/my-tickets": () => ok(rows),
    [ARRIVAL]: () => {
      rows = [{ ...openTicket, fault_arrival_open: false, compensation_kind: "extend", valid_to: "2027-12-25T12:00:00" }];
      return ok({ parent_ticket_id: "P1", shares: [{ slot_index: 1, valid_to: "2027-12-25T12:00:00" }] });
    } }, TOKEN);
  wx.getLocation = vi.fn((o) => o.success({ latitude: 30.1, longitude: 120.2 }));
  const page = mount("pages/orders/index");
  await flush();
  expect(text(q(page, "#group-P1"))).toContain(OFFER);
  expect(wx.getLocation).not.toHaveBeenCalled();
  fire(page, ["#fault-arrival-P1"], "tap");
  await flush();
  expect(wx.getLocation.mock.calls[0][0].type).toBe("wgs84");
  expect(requests.find((r) => r.key === ARRIVAL).body).toMatchObject({ latitude: 30.1, longitude: 120.2 });
  expect(text(q(page, "#group-P1"))).toContain("延期（第1人） · 有效期至 2027年12月25日");
  expect(text(q(page, "#group-P1"))).not.toContain(OFFER);
});

test("faultArrivalWithoutLocationSendsNothing", async () => {
  const { wx, requests } = installWx({ ...ROUTES, "GET /api/v1/customer/my-tickets": ok([openTicket]) }, TOKEN);
  wx.getLocation = vi.fn((o) => o.fail({ errMsg: "getLocation:fail auth deny" }));
  const page = mount("pages/orders/index");
  await flush();
  fire(page, ["#fault-arrival-P1"], "tap");
  await flush();
  expect(text(q(page, "#group-P1"))).toContain("没有取到手机定位，请打开定位权限后再登记");
  expect(requests.some((r) => r.key === ARRIVAL)).toBe(false);
});

test("faultArrivalRefusalShownInServerWords", async () => {
  const { wx } = installWx({ ...ROUTES, "GET /api/v1/customer/my-tickets": ok([openTicket, ticket({ id: "b1", parent_ticket_id: "P2" })]),
    [ARRIVAL]: fail(403, "CUSTOMER_LOCATION_OUT_OF_RANGE", "您现在不在综合体范围内，请到现场后再登记") }, TOKEN);
  wx.getLocation = vi.fn((o) => o.success({ latitude: 31, longitude: 121 }));
  const page = mount("pages/orders/index");
  await flush();
  expect(q(page, "#group-P2")).not.toBeNull();
  expect(q(page, "#fault-arrival-P2")).toBeNull();
  fire(page, ["#fault-arrival-P1"], "tap");
  await flush();
  expect(text(q(page, "#group-P1"))).toContain("您现在不在综合体范围内，请到现场后再登记");
});

test("ticketQrOpensDynamicCode", async () => {
  const { requests } = installWx({
    ...ROUTES,
    "GET /api/v1/customer/tickets/a1/qr": ok({ id: "cr1", ticket_id: "a1", order_id: "o1", credential_token: "CRED-A1", credential_type: "qr",
      issued_at: "2026-10-24T08:00:00Z", expires_at: "2026-10-24T08:00:30Z", refreshed_count: 0 }),
  }, TOKEN);
  const page = mount("pages/orders/index");
  await flush();
  fire(page, ["#qr-a1"], "tap");
  await flush();
  expect(requests.some((r) => r.key === "GET /api/v1/customer/tickets/a1/qr")).toBe(true);
  expect(q(page, "#qr-sheet")).not.toBeNull();
  expect(q(page, "#code", "#qr-image")).not.toBeNull();
});
