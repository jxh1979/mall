// 文件版本：V0.04
// 停车缴费（BSM「出口扫码支付，或在官方 App/小程序提前缴费后在离场宽限时限内离场」）：拉起参数为空显示「支付暂不可用，未扣款」；
// 有小程序微信支付参数才拉起，回来查单，渠道确认收款才显示已缴与离场宽限截止。
import path from "node:path";
import { beforeEach, expect, test } from "vitest";

import { fail, fire, flush, freshModules, header, installWx, mount, ok, q, require, ROOT, text } from "./helpers.js";

const TOKEN = { customer_token: "tok-1" };
const WX_PARAMS = { timeStamp: "1729756800", nonceStr: "n0nce", package: "prepay_id=wx2410p", signType: "RSA", paySign: "c2ln" };
// 第 886 条（BSM:1437）：本项目停车抵免券规则、本人可用张数、自己买的券。
const vouchers = (over = {}) => ok({ project_id: "p1", credit_minutes: 120, voucher_points_cost: 500, voucher_price_cent: 2000, catalog_item_id: "item1",
  available_count: 0, purchases: [], ...over });
const VOUCHERS = "GET /api/v1/customer/parking/vouchers";
const SESSIONS = "GET /api/v1/customer/parking/sessions";
const PAY = "POST /api/v1/customer/parking/payments";
const ROUTES = {
  [VOUCHERS]: vouchers(),
  [SESSIONS]: ok({ parking_session_id: "ps1", project_id: "p1", plate_no: "粤B12345", temp_code: null,
    entered_at: "2026-10-24T10:00:00Z", gross_fee_cent: 1500, fee_cent: 1500, voucher_count: 0, voucher_available_count: 0, credit_minutes: 0,
    credit_offset_hours: 0, paid_cent: 0, due_cent: 1500, grace_until: null }),
};
/** 停了 3 小时、每小时 ¥10：不用券 ¥30，用一张（2 小时）¥10，用两张 ¥0。 */
const quoteWith = (count, over = {}) => ok({ parking_session_id: "ps1", project_id: "p1", plate_no: "粤B12345", temp_code: null,
  entered_at: "2026-10-24T10:00:00Z", gross_fee_cent: 3000, fee_cent: [3000, 1000, 0][count], voucher_count: count, voucher_available_count: 2,
  credit_minutes: count * 120, credit_offset_hours: [0, 2, 3][count], free_until: null, new_voucher_included: count > 0, paid_cent: 0,
  due_cent: [3000, 1000, 0][count], grace_until: null, ...over });
const countOf = (req) => new URLSearchParams(req.path.split("?")[1]).get("voucher_count");
const byCount = (req) => quoteWith(Number(countOf(req) ?? 2));

beforeEach(() => freshModules());

async function lookedUp(routes) {
  const env = installWx({ ...ROUTES, ...routes }, TOKEN);
  const page = mount("pages/parking/index", { query: { project_id: "p1", code: "粤B12345" } });
  await flush();
  fire(page, ["#lookup"], "tap");
  await flush();
  return { ...env, page };
}

test("parkingWithoutLaunchShowsUnavailableAndNoPaidState", async () => {
  const { wx, requests, page } = await lookedUp({
    "POST /api/v1/customer/parking/payments": ok({ id: "pp1", parking_session_id: "ps1", amount_cent: 1500, status: "pending", payment_url: null, launch: null }),
  });
  expect((requests.find((r) => r.key === "GET /api/v1/customer/parking/sessions")?.path ?? "")).toContain(`plate_no=${encodeURIComponent("粤B12345")}`);
  expect(text(q(page, "#parking-vouchers"))).toContain("每张抵 120 分钟");
  expect(text(q(page, "#due"))).toContain("¥15.00");
  fire(page, ["#pay"], "tap");
  await flush();
  expect(wx.requestPayment).not.toHaveBeenCalled();
  expect(text(q(page, "#parking-unavailable"))).toContain("支付暂不可用，未扣款");
  expect(requests.some((r) => r.key.endsWith("/confirm"))).toBe(false);
  expect(q(page, "#grace")).toBeNull();
});

test("parkingWechatPayThenConfirmShowsGrace", async () => {
  const { wx, page } = await lookedUp({
    "POST /api/v1/customer/parking/payments": ok({ id: "pp1", parking_session_id: "ps1", amount_cent: 1500, status: "pending", payment_url: null,
      launch: { kind: "miniapp_wechat", params: WX_PARAMS } }),
    "POST /api/v1/customer/parking/payments/pp1/confirm": ok({ id: "pp1", parking_session_id: "ps1", amount_cent: 1500, status: "paid",
      paid_at: "2026-10-24T12:55:00Z", grace_until: "2026-10-24T13:15:00Z" }),
  });
  fire(page, ["#pay"], "tap");
  await flush();
  expect(wx.requestPayment).toHaveBeenCalledTimes(1);
  const { success, fail, complete, ...passed } = wx.requestPayment.mock.calls[0][0];
  expect(passed).toEqual(WX_PARAMS);
  expect(text(q(page, "#grace"))).toContain("已缴费 ¥15.00");
});

const paymentRow = (over) => ok({ id: "pp1", parking_session_id: "ps1", amount_cent: 1000, status: "pending", payment_url: null,
  launch: { kind: "miniapp_wechat", params: WX_PARAMS }, ...over });

// 第 886 条（BSM:1448「客人在官方 App/小程序缴费并查看停车抵免券」；BSM:1437 三项参数按项目可配）：没配齐参数时整块不显示。
test("parkingVoucherRulesShownOnlyWhenConfigured", async () => {
  const { page } = await lookedUp({ [VOUCHERS]: vouchers({ available_count: 2 }) });
  const rules = text(q(page, "#parking-vouchers"));
  expect(rules).toContain("兑换或购买的每张抵 120 分钟停车");
  expect(rules).toContain("500 积分");
  expect(rules).toContain("¥20.00");
  expect(rules).toContain("可用 2 张");
  const unset = await lookedUp({ [VOUCHERS]: fail(409, "PARKING_POLICY_NOT_CONFIGURED", "该项目尚未配置停车业务参数") });
  expect(q(unset.page, "#parking-vouchers")).toBeNull();
  expect(text(unset.page)).not.toMatch(/消费抵免|门槛/);
});

// 规矩 100「一次停车可以用多张」；BSM:1098「顾客付款前可以更换或取消」：默认系统算好的张数，可减到 0 不用券，下单带上当前张数。
test("parkingVoucherCountCanBeReducedAndIsSentWithPayment", async () => {
  const { requests, page } = await lookedUp({ [SESSIONS]: byCount, [PAY]: paymentRow({ amount_cent: 3000, launch: null }) });
  expect(text(q(page, "#voucher-count"))).toBe("2 张（可用 2 张）");
  expect(text(q(page, "#quote"))).toContain("停车抵免券 2 张（共 240 分钟）−¥30.00");
  expect(text(q(page, "#pay"))).toContain("使用抵免券离场");
  fire(page, ["#voucher-less"], "tap");
  await flush();
  expect(text(q(page, "#due"))).toBe("¥10.00");
  expect(text(q(page, "#quote"))).toContain("停车抵免券 1 张（共 120 分钟）−¥20.00");
  fire(page, ["#voucher-less"], "tap");
  await flush();
  expect(text(q(page, "#due"))).toBe("¥30.00");
  expect(requests.filter((r) => r.key === SESSIONS).map(countOf)).toEqual([null, "1", "0"]);
  fire(page, ["#pay"], "tap");
  await flush();
  expect(requests.find((r) => r.key === PAY)?.body).toMatchObject({ parking_session_id: "ps1", voucher_count: 0 });
});

// 第 1186 条（BSM:1437「获赠券按次数抵扣，一张抵一次停车」「从车辆入场起免费，最多免费 24 小时，并且最晚免费到赠送时间后满 24 小时」）。
const FREE_UNTIL = "2026-10-25T10:00:00Z";
const { timeText } = require(path.join(ROOT, "lib/format.js"));

test.each([
  ["只用获赠券", quoteWith(1, { fee_cent: 0, due_cent: 0, credit_minutes: 0, credit_offset_hours: 3, free_until: FREE_UNTIL }),
    `停车抵免券 1 张（获赠券免费到 ${timeText(FREE_UNTIL)}）−¥30.00`],
  ["获赠券与按时长的券一起用", quoteWith(2, { credit_minutes: 120, free_until: FREE_UNTIL }),
    `停车抵免券 2 张（获赠券免费到 ${timeText(FREE_UNTIL)}，另抵 120 分钟）−¥30.00`],
])("parkingGiftShowsFreeUntil：%s", async (_name, quote, line) => {
  const { page } = await lookedUp({ [SESSIONS]: quote });
  expect(text(q(page, "#quote"))).toContain(line);
});

test("parkingPaidTextUsesTheLatestLeaveTime", async () => {
  const { page } = await lookedUp({ [SESSIONS]: byCount, [PAY]: paymentRow({ amount_cent: 0, status: "paid", launch: undefined, grace_until: FREE_UNTIL }) });
  fire(page, ["#pay"], "tap");
  await flush(12);
  expect(text(q(page, "#grace"))).toBe(`已缴费 ¥0.00，请在 ${timeText(FREE_UNTIL)} 前离场；超过这个时间须补缴。`);
});

// 第 703 条查费按钮：券已用在本次停车上，再点只会得到「没有要缴的」。
test("parkingNoNewVoucherShowsNothingToPay", async () => {
  const { page } = await lookedUp({ [SESSIONS]: quoteWith(1, { fee_cent: 0, due_cent: 0, new_voucher_included: false }) });
  expect(text(page)).toContain("当前无需缴费");
  expect(q(page, "#pay")).toBeNull();
});

// 第 1261 条（BSM:1436「提前缴费后在离场宽限时限内离场」）：缴过 ¥20.00、宽限还没到又多出 ¥10.00 时不用再付。
test.each([
  ["宽限内不给付款按钮，写最晚离场时刻", "2099-01-01T00:00:00Z", false],
  ["过了宽限须补缴", "2020-01-01T00:00:00Z", true],
])("noParkingPaymentWithinGrace：%s", async (_name, graceUntil, payable) => {
  const { page } = await lookedUp({ [SESSIONS]: quoteWith(1, { paid_cent: 2000, fee_cent: 3000, due_cent: 1000, grace_until: graceUntil }) });
  expect(q(page, "#pay") !== null).toBe(payable);
  expect(text(q(page, "#due"))).toBe("¥10.00");
  expect(text(page).includes(`请在 ${timeText(graceUntil)} 前离场；超过这个时间须补缴。`)).toBe(!payable);
  expect(text(page)).not.toContain("当前无需缴费");
});

// 每日封顶时少一张就一分不少收：返回的张数落到 0，再加从客人上次选的张数往上加，不会卡在 0。
test("parkingVoucherCountFollowsReturnedValueAndCanGoBackUp", async () => {
  const { requests, page } = await lookedUp({ [SESSIONS]: (req) => quoteWith([null, "2"].includes(countOf(req)) ? 2 : 0) });
  fire(page, ["#voucher-less"], "tap");
  await flush();
  expect(text(q(page, "#voucher-count"))).toBe("0 张（可用 2 张）");
  fire(page, ["#voucher-more"], "tap");
  await flush();
  expect(text(q(page, "#voucher-count"))).toBe("2 张（可用 2 张）");
  expect(requests.filter((r) => r.key === SESSIONS).map(countOf)).toEqual([null, "1", "2"]);
});

test("parkingVoucherUnavailableRequeriesAutomatically", async () => {
  const { requests, page } = await lookedUp({ [SESSIONS]: byCount,
    [PAY]: fail(409, "PARKING_VOUCHER_UNAVAILABLE", "这张券刚用在另一辆车的缴费上，请重新查费") });
  fire(page, ["#pay"], "tap");
  await flush();
  expect(text(page)).toContain("这张券刚用在另一辆车的缴费上，请重新查费");
  expect(requests.filter((r) => r.key === SESSIONS).map(countOf)).toEqual([null, null]);
  expect(q(page, "#grace")).toBeNull();
});

// BSM:1437「用积分兑换」：先确认再调现成积分兑换，成功后张数与停车费都重取。
test("parkingVoucherRedeemedWithPointsAfterConfirm", async () => {
  let available = 1;
  const { wx, requests, page } = await lookedUp({
    [VOUCHERS]: () => vouchers({ available_count: available }),
    [SESSIONS]: () => quoteWith(available, { voucher_available_count: available }),
    "POST /api/v1/customer/points/redemptions": () => {
      available = 2;
      return ok({ id: "rd1", item_name: "停车抵免券", quantity: 1, total_points: 500, status: "completed", created_at: "2026-10-24T10:00:00Z" });
    },
  });
  wx.showModal.mockImplementationOnce((o) => o.success({ confirm: false, cancel: true }));
  fire(page, ["#voucher-redeem"], "tap");
  await flush();
  expect(requests.some((r) => r.key === "POST /api/v1/customer/points/redemptions")).toBe(false);
  fire(page, ["#voucher-redeem"], "tap");
  await flush(12);
  expect(requests.find((r) => r.key === "POST /api/v1/customer/points/redemptions")?.body).toMatchObject({ catalog_item_id: "item1", quantity: 1 });
  expect(text(q(page, "#parking-vouchers"))).toContain("可用 2 张");
  expect(text(q(page, "#voucher-count"))).toBe("2 张（可用 2 张）");
});

// BSM:1437「花钱购买」；规矩 50 以付款成功为准：渠道确认收款才多一张；渠道不可用只说未扣款。
test("parkingVoucherBoughtOnlyWhenChannelConfirms", async () => {
  let available = 0;
  let launch = null;
  const order = (over = {}) => ok({ id: "pvo1", amount_cent: 2000, credit_minutes: 120, status: "pending", payment_url: null, launch, ...over });
  let paid = false;
  const { wx, requests, page } = await lookedUp({
    [VOUCHERS]: () => vouchers({ available_count: available }),
    "POST /api/v1/customer/parking/voucher-orders": () => order(),
    "POST /api/v1/customer/parking/voucher-orders/pvo1/confirm": () => {
      if (!paid) return fail(409, "PAYMENT_NOT_SUCCEEDED", "尚未确认收款");
      available = 1;
      return order({ status: "paid", paid_at: "2026-10-24T10:05:00Z", voucher_instance_id: "vi1" });
    },
  });
  fire(page, ["#voucher-buy"], "tap");
  await flush();
  expect(text(q(page, "#voucher-order-unavailable"))).toContain("支付暂不可用，未扣款");
  expect(q(page, "#voucher-order-confirm")).toBeNull();
  expect(requests.some((r) => r.key.endsWith("/confirm"))).toBe(false);

  launch = { kind: "miniapp_wechat", params: WX_PARAMS };
  fire(page, ["#voucher-buy"], "tap");
  await flush();
  expect(requests.find((r) => r.key === "POST /api/v1/customer/parking/voucher-orders")?.body).toMatchObject({ project_id: "p1" });
  expect(wx.requestPayment).toHaveBeenCalledTimes(1);
  expect(q(page, "#voucher-order-confirm")).not.toBeNull();
  expect(text(q(page, "#parking-vouchers"))).toContain("可用 0 张");
  paid = true;
  fire(page, ["#voucher-order-confirm"], "tap");
  await flush(12);
  expect(text(q(page, "#parking-vouchers"))).toContain("可用 1 张");
  expect(q(page, "#voucher-order-confirm")).toBeNull();
  expect(requests.filter((r) => r.key === SESSIONS)).toHaveLength(2);
});

const purchase = (id, status) => ({ order_id: id, amount_cent: 2000, credit_minutes: 120, paid_at: "2026-10-23T10:00:00Z", status });

// 规矩 100「花钱买的券没用过的，客人在 App 或小程序申请，券当场作废，钱原路退回」：财务核实成功前只说退款处理中。
test("purchasedParkingVoucherRefundAsksFirstAndNeverClaimsSuccess", async () => {
  let view = { available_count: 2, purchases: [purchase("pvo1", "refundable"), purchase("pvo0", "refunded")] };
  const { wx, requests, page } = await lookedUp({
    [VOUCHERS]: () => vouchers(view),
    "POST /api/v1/customer/parking/voucher-orders/pvo1/refund": () => {
      view = { available_count: 1, purchases: [purchase("pvo1", "refunding"), purchase("pvo0", "refunded")] };
      return ok({ order_id: "pvo1", amount_cent: 2000, refund_status: "refunding" });
    },
  });
  expect(text(q(page, "#purchase-pvo0"))).toContain("已退款");
  expect(q(page, "#refund-pvo0")).toBeNull();
  fire(page, ["#refund-pvo1"], "tap");
  await flush(12);
  expect(wx.showModal.mock.calls[0][0].content).toBe("退款后这张券马上作废，¥20.00 由财务核实后按原付款方式退回");
  expect(requests.some((r) => r.key === "POST /api/v1/customer/parking/voucher-orders/pvo1/refund")).toBe(true);
  expect(text(q(page, "#purchase-pvo1"))).toContain("退款处理中");
  expect(q(page, "#refund-pvo1")).toBeNull();
  expect(text(q(page, "#parking-vouchers"))).toContain("可用 1 张");
  expect(text(page)).not.toContain("退款成功");
});

test("parkingVoucherRefundRejectedShowsReasonAndRefreshes", async () => {
  let view = { available_count: 1, purchases: [purchase("pvo1", "refundable")] };
  const { page } = await lookedUp({
    [VOUCHERS]: () => vouchers(view),
    "POST /api/v1/customer/parking/voucher-orders/pvo1/refund": () => {
      view = { available_count: 0, purchases: [] };
      return fail(409, "PARKING_VOUCHER_NOT_REFUNDABLE", "这张券已经用在停车缴费上，不能退款");
    },
  });
  fire(page, ["#refund-pvo1"], "tap");
  await flush(12);
  expect(text(page)).toContain("这张券已经用在停车缴费上，不能退款");
  expect(q(page, "#purchase-pvo1")).toBeNull();
});

// 第 868 条线上付款不重收：付成的钱没有用于本次停车、要退回时，两种来历同一句话，照常显示这次停车还应缴多少。
test.each([
  ["同一次停车另一笔已付成", quoteWith(1, { paid_cent: 1000, due_cent: 0, grace_until: "2099-01-01T00:00:00Z" }), "¥0.00", false],
  ["券已换到别的车", quoteWith(0, { voucher_available_count: 0 }), "¥30.00", true],
])("refundingParkingPaymentAsksToRequery：%s", async (_name, requeried, due, payable) => {
  let refunding = false;
  const { page } = await lookedUp({
    [SESSIONS]: () => (refunding ? requeried : quoteWith(1)),
    [PAY]: paymentRow(),
    "POST /api/v1/customer/parking/payments/pp1/confirm": () => {
      refunding = true;
      return paymentRow({ status: "refunding", launch: undefined });
    },
  });
  fire(page, ["#pay"], "tap");
  await flush(12);
  expect(text(page)).toContain("这笔付款没有用于本次停车，将按原付款方式退回，请重新查费");
  expect(text(q(page, "#due"))).toBe(due);
  expect(q(page, "#grace")).toBeNull();
  expect(q(page, "#parking-confirm")).toBeNull();
  expect(text(page)).not.toMatch(/已缴费|重复付款/);
  expect(q(page, "#pay") !== null).toBe(payable);
});

const project = (id, name) => ({ project_id: id, project_name: name, address: null, intro: null, announcement: null, business_hours: [] });
const closedProject = (id) => ({ terminal_type: "miniapp", capability_code: "terminal.enabled", scope_type: "project", scope_id: id, enabled: false });

// BSM L1435「在官方 App/小程序提前缴费后在离场宽限时限内离场」：从首页入口进入（不带项目）也能按车牌查费——只有一个综合体就直接用它，
// 请求带该综合体（X-Project-Id，后端按综合体拒绝）。
test("parkingFromHomeEntryUsesTheOnlyProject", async () => {
  const { requests } = installWx({ ...ROUTES, "GET /api/v1/customer/projects": ok([project("p1", "长沙综合体")]) }, TOKEN);
  const page = mount("pages/parking/index");
  await flush();
  fire(page, ["#code"], "input", { value: "粤B12345" });
  fire(page, ["#lookup"], "tap");
  await flush();
  const lookup = requests.find((r) => r.key === "GET /api/v1/customer/parking/sessions");
  expect(lookup?.path ?? "").toContain("project_id=p1");
  expect(header(lookup, "x-project-id")).toBe("p1");
  expect(text(q(page, "#due"))).toContain("¥15.00");
});

// 多个综合体时由客人选停车场所在综合体再查；客人端已暂停服务的综合体不列（PGM「关闭后菜单不可见或不可点」）。
test("parkingFromHomeEntryWithSeveralProjectsLetsGuestChooseOpenOne", async () => {
  const { requests } = installWx({
    ...ROUTES,
    "GET /api/v1/customer/projects": ok([project("p1", "长沙综合体"), project("p2", "株洲综合体"), project("p3", "湘潭综合体")]),
    "GET /api/v1/customer/terminal-switches/effective": ok([closedProject("p3")]),
  }, TOKEN);
  await require(path.join(ROOT, "lib/api.js")).loadSwitches();
  const page = mount("pages/parking/index");
  await flush();
  expect(text(q(page, "#project-picker"))).toContain("请选择停车场所在综合体");
  expect(page.instance.data.projectNames).toEqual(["长沙综合体", "株洲综合体"]);
  fire(page, ["#project-picker"], "change", { value: "1" });
  fire(page, ["#code"], "input", { value: "粤B12345" });
  fire(page, ["#lookup"], "tap");
  await flush();
  const lookup = requests.find((r) => r.key === "GET /api/v1/customer/parking/sessions");
  expect(lookup?.path ?? "").toContain("project_id=p2");
  expect(header(lookup, "x-project-id")).toBe("p2");
  // 替身返回的仍是 p1 的券规则：不是所选综合体的不显示。
  expect(requests.some((r) => r.key === VOUCHERS)).toBe(true);
  expect(q(page, "#parking-vouchers")).toBeNull();
});

// 停车出口码带的综合体被关：本页只提示暂停服务、不发停车请求。
test("parkingLinkToClosedProjectShowsPaused", async () => {
  const { requests } = installWx({
    ...ROUTES,
    "GET /api/v1/customer/projects": ok([project("p1", "长沙综合体"), project("p2", "株洲综合体")]),
    "GET /api/v1/customer/terminal-switches/effective": ok([closedProject("p2")]),
  }, TOKEN);
  await require(path.join(ROOT, "lib/api.js")).loadSwitches();
  const page = mount("pages/parking/index", { query: { project_id: "p2", code: "粤B12345" } });
  await flush();
  expect(text(q(page, "#parking-paused"))).toContain("暂停服务");
  expect(q(page, "#lookup")).toBeNull();
  expect(requests.some((r) => r.key.includes("/customer/parking/"))).toBe(false);
});
