// 文件版本：V0.03
// 积分、签到与兑换（BSM「查看会员积分摘要和会员等级；积分明细、礼物列表、兑换发起和兑换记录」）：积分明细用中文来源名（PGM「界面全中文」）；
// 签到；兑换按目录扣积分；有待追回积分时暂停兑换（门票奖励口径，与 App 同）。
import { beforeEach, expect, test } from "vitest";

import { fire, flush, freshModules, installWx, mount, ok, q, require, text } from "./helpers.js";

const TOKEN = { customer_token: "tok-1" };
const routes = (over = {}) => ({
  "GET /api/v1/customer/points": ok({ customer_id: "c1", balance: 500, level: "silver", recent_summary: null }),
  "GET /api/v1/customer/points/ledger": ok([
    { id: "l1", points_delta: 10, balance_after: 500, source_type: "check_in", change_type: "earn", status: "confirmed", created_at: "2026-10-24T01:00:00Z" },
    { id: "l2", points_delta: -100, balance_after: 490, source_type: "points_redemption", change_type: "deduct", status: "confirmed", created_at: "2026-10-23T01:00:00Z" },
  ]),
  "GET /api/v1/customer/check-ins": ok([]),
  "GET /api/v1/customer/points/redemption-items": ok([
    { id: "g1", item_name: "纪念徽章", item_type: "physical", points_cost: 100, stock_quantity: 5, status: "active" },
    { id: "g2", item_name: "大礼包", item_type: "physical", points_cost: 1000, stock_quantity: 3, status: "active" },
    { id: "g3", item_name: "停车抵免券（长沙综合体，抵 120 分钟）", item_type: "parking_voucher", points_cost: 200, stock_quantity: null, status: "active" },
  ]),
  "GET /api/v1/customer/points/redemptions": ok([]),
  "GET /api/v1/customer/ticket-rewards": ok({ rewards: [], pending_recovery: 0 }),
  "GET /api/v1/customer/ticket-reward-rules": ok([]),
  "GET /api/v1/customer/merchant-rewards": ok([]),
  ...over,
});

beforeEach(() => freshModules());

test("pointsLedgerCheckInAndRedeem", async () => {
  const { wx, requests } = installWx(routes({
    "POST /api/v1/customer/check-ins": ok({ id: "ci1", customer_id: "c1", check_in_date: "2026-10-24", streak: 3, awarded_points: 5, source_terminal: "miniapp", created_at: "2026-10-24T01:00:00Z" }),
    "POST /api/v1/customer/points/redemptions": ok({ id: "rd1", item_name: "纪念徽章", quantity: 1, total_points: 100, status: "completed", created_at: "2026-10-24T01:00:00Z" }),
  }), TOKEN);
  const page = mount("pages/points/index");
  await flush();
  expect(text(q(page, "#points-summary"))).toContain("积分余额 500");
  const ledger = text(q(page, "#points-ledger"));
  expect(ledger).toContain("签到 +10 · 余额 500");
  expect(ledger).toContain("积分兑换 -100 · 余额 490");
  expect(text(q(page, "#redeem-g2"))).toContain("积分不足");
  fire(page, ["#check-in"], "tap");
  await flush();
  expect(requests.some((r) => r.key === "POST /api/v1/customer/check-ins")).toBe(true);
  expect(wx.showToast.mock.calls.map((c) => c[0].title)).toContain("签到成功，连续 3 天，获 5 积分");
  fire(page, ["#redeem-g1"], "tap");
  await flush();
  expect(requests.find((r) => r.key === "POST /api/v1/customer/points/redemptions")?.body).toMatchObject({ catalog_item_id: "g1", quantity: 1 });
  expect(requests.filter((r) => r.key === "GET /api/v1/customer/points")).toHaveLength(3);
});

// 第 886 条（BSM:1437「用积分兑换」）：停车抵免券没有库存——能兑换、不显示库存、类型是中文（与 App 同）。
test("itemWithoutStockIsRedeemableAndHidesStock", async () => {
  installWx(routes(), TOKEN);
  const page = mount("pages/points/index");
  await flush();
  const voucher = text(q(page, "#item-g3"));
  expect(voucher).toContain("200 积分");
  expect(voucher).not.toMatch(/库存|已兑罄|parking_voucher/);
  expect(page.data.items.map((i) => [i.id, i.typeText, i.redeemable])).toContainEqual(["g3", "停车抵免券", true]);
  expect(text(q(page, "#item-g1"))).toContain("库存 5");
});

// 第 884 条（BSM:746；规矩 83）：积分行归付款人、写含几次与付款时间，成长值行归实际使用的会员、写核销时间（与 App 同）。
test("ticketPointsRowAndGrowthRowShownSeparately", async () => {
  installWx(routes({ "GET /api/v1/customer/ticket-rewards": ok({ pending_recovery: 0, rewards: [
    { id: "r1", kind: "points", parent_ticket_id: "t1", slot_index: 2, use_index: 1, use_count: 3, points: 300, growth: 0, waiting_hours: 24, paid_at: "2026-10-19T08:00:00Z", verified_at: null, available_at: "2026-10-20T08:00:00Z", status: "pending" },
    { id: "r2", kind: "growth", parent_ticket_id: "t1", slot_index: 2, use_index: 3, use_count: 1, points: 0, growth: 7, waiting_hours: 0, paid_at: null, verified_at: "2026-10-19T12:00:00Z", available_at: null, status: "confirmed" },
  ] }) }), TOKEN);
  const page = mount("pages/points/index");
  await flush();
  const card = text(q(page, "#ticket-rewards"));
  expect(card).toContain("门票积分归付款人，付款成功后按付款时已公布的固定值记入，满等待期且没有退款才可用；成长值归实际入场使用的会员。");
  expect(card).not.toContain("奖励归实际使用会员");
  const { timeText } = require("../miniprogram/lib/format");
  expect(page.data.ticketRewards.map((r) => [r.text, r.status])).toEqual([
    ["第 2 人份 · 含 3 次 · 300 积分", `付款于 ${timeText("2026-10-19T08:00:00Z")} · 待确认 · 等待期至 ${timeText("2026-10-20T08:00:00Z")}，退款处理期间不发放`],
    ["第 2 人份 · 第 3 次 · 7 成长值", `核销于 ${timeText("2026-10-19T12:00:00Z")} · 已确认`],
  ]);
});

test("redeemPausedWhilePointsPendingRecovery", async () => {
  const { requests } = installWx(routes({ "GET /api/v1/customer/ticket-rewards": ok({ rewards: [], pending_recovery: 30 }) }), TOKEN);
  const page = mount("pages/points/index");
  await flush();
  expect(text(q(page, "#points-recovery"))).toContain("待追回 30 积分");
  fire(page, ["#redeem-g1"], "tap");
  await flush();
  expect(requests.some((r) => r.key === "POST /api/v1/customer/points/redemptions")).toBe(false);
});
