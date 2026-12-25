// 文件版本：V0.09
import { render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it } from "vitest";
import { FIELD_LABELS } from "../i18n/fieldLabels";
import { ActionResultView, formatActionResult } from "./ActionResultView";

// OBS-14-02（PGM「全局原则 · 界面全中文（所有终端零英文）」）：结果区按「中文键名：可读值」逐行展示。
describe("后台结果区中文展示", () => {
  it("对象逐行中文键名，状态、动作、金额、日期都换成中文，不出英文键与 JSON", async () => {
    render(<ActionResultView value={{ action: "terminal_switch_toggled", orderId: "ord-1", status: "paid", amountCent: 12345, enabled: false, businessDate: "2026-07-05", note: null }} />);
    await waitFor(() => expect(screen.getByTestId("admin-action-result").textContent).toBe(
      ["操作：终端开关已切换", "订单：ord-1", "状态：已支付", "金额：123.45 元", "启用开关：否", "业务日期：2026年7月5日", "备注：—"].join("\n"),
    ));
  });

  // 第十八批 BE 段第 377 条 377-R1：结果区的时间与各页同一口径，带时区的时刻按北京时间，不随本机时区变。
  it("ISO 时间：带时区的时刻转成北京时间的中文年月日时分，不带时区的照原样", () => {
    expect(formatActionResult({ occurredAt: "2026-07-05T05:20:00Z" })).toBe("发生时间：2026年7月5日 13:20");
    expect(formatActionResult({ occurredAt: "2026-07-05T18:30:00.5Z" })).toBe("发生时间：2026年7月6日 02:30");
    expect(formatActionResult({ occurredAt: "2026-07-05T05:20:00" })).toBe("发生时间：2026年7月5日 05:20");
  });

  // 第 847 条：内部应付改期结果里的指定日是付账日，不是发薪日。
  it("内部应付改期结果的指定日显示为「指定付账日」", () => {
    expect(formatActionResult({ designatedPayDay: "2026-12-25" })).toBe("指定付账日：2026年12月25日");
  });

  it("嵌套对象缩进，对象数组逐项，标量数组用顿号连接", () => {
    expect(formatActionResult({ result: { status: "approved", items: [{ productName: "啤酒", quantity: 2 }] }, attachmentIds: ["att-1", "att-2"], tasks: [] })).toBe(
      ["结果：", "  状态：已通过", "  明细项：", "    第1项：", "      商品名称：啤酒", "      数量：2", "附件：att-1、att-2", "任务：无"].join("\n"),
    );
  });

  it("复数 *_cents 金额键也按分转元带单位（撤销存酒结果里的高价值门槛）", async () => {
    render(<ActionResultView value={{ action: "stored_wine_cancelled", result: { highValueThresholdCents: 50000, unit_cost_cents: 1250 } }} />);
    await waitFor(() => expect(screen.getByTestId("admin-action-result").textContent).toBe(
      ["操作：存酒作废已提交，待主管复核", "结果：", "  高价值门槛：500.00 元", "  单位成本：12.50 元"].join("\n"),
    ));
  });

  it("停车参数保存结果：参数按停车口径中文名，上下限逐项有中文名，金额及其上下限按元", async () => {
    render(<ActionResultView value={{ action: "parking_policy_saved", result: { hourly_rate_cent: 500, hourly_rate_cent_min: 100, hourly_rate_cent_max: 2000, credit_minutes: 120, credit_minutes_max: 240, voucher_points_cost: 500, voucher_price_cent: 2000, voucher_price_cent_max: 5000, staff_discount_bp_min: 0 } }} />);
    await waitFor(() => expect(screen.getByTestId("admin-action-result").textContent).toBe([
      "操作：停车规则已保存", "结果：",
      "  超出后每小时费率：5.00 元", "  超出后每小时费率下限：1.00 元", "  超出后每小时费率上限：20.00 元",
      "  每张停车抵免券抵扣时长（分钟）：120", "  每张停车抵免券抵扣时长上限（分钟）：240", "  兑换所需积分：500",
      "  购买售价：20.00 元", "  购买售价上限：50.00 元", "  员工车辆优惠下限（万分比）：0",
    ].join("\n")));
  });

  it("枚举取值转中文：先按键查（同一个码在不同键下各自翻译），再查状态码表；带连字符的动作码也有中文", async () => {
    render(<ActionResultView value={{ action: "contract_settlement_resolve-dispute", dutyRole: "primary", source: "outbound", movementType: "outbound", tableType: "card_seat", currency: "CNY", variantType: "new_customer", fundOwnership: "merchant_prepaid", status: "delivered" }} />);
    await waitFor(() => expect(screen.getByTestId("admin-action-result").textContent).toBe([
      "操作：合同结算争议已裁决", "接警值守角色：主接", "来源：外拓", "出入库类型：出库", "桌台类型：卡座", "币种：人民币",
      "人群/渠道：新人票", "资金归属：商户预收", "状态：已送达",
    ].join("\n")));
  });

  // 第 38 条：method 键多处共用（招商跟进电话/拜访/微信、经销收款、考勤打卡），招商跟进结果不得显示成「支付方式：拜访」。
  it("招商跟进结果的 method 显示为「方式：拜访」，不叫支付方式", async () => {
    render(<ActionResultView value={{ refType: "lead", method: "visit", content: "上门洽谈" }} />);
    await waitFor(() => expect(screen.getByTestId("admin-action-result").textContent).toBe(["关联单据类型：线索", "方式：拜访", "内容：上门洽谈"].join("\n")));
  });

  // 18K 复核（BSM:1323「我的工单（报修/保洁/投诉/其他服务请求自己发起……）」；裁决 D-12）：结果区与表格、抽屉同名。
  it("商户服务工单结果：工单类型 service 显示为「其他服务请求」", async () => {
    render(<ActionResultView value={{ action: "merchant_work_order_created", result: { workOrderType: "service" } }} />);
    await waitFor(() => expect(screen.getByTestId("admin-action-result").textContent).toBe(
      ["操作：商户工单已创建", "结果：", "  工单类型：其他服务请求"].join("\n"),
    ));
  });

  // 第十八批 AU 段第 303 条 303-R1（ENUM:111「沽清分两档」；BSM:1069「沽清（卖完、临时下架）」）：酒吧商品留痕里的沽清字段按 HTML 用词叫「沽清」，字段名不出「售罄」。
  it("酒吧商品沽清字段显示为「已沽清」「沽清时间」「沽清原因」，字段名里没有「售罄」", async () => {
    render(<ActionResultView value={{ sold_out: true, sold_out_at: "2026-11-18T10:00:00Z", sold_out_reason: "今日已售完" }} />);
    await waitFor(() => expect(screen.getByTestId("admin-action-result").textContent).toContain("已沽清：是"));
    expect(screen.getByTestId("admin-action-result").textContent).toContain("沽清时间：");
    expect(screen.getByTestId("admin-action-result").textContent).toContain("沽清原因：今日已售完");
    expect(screen.queryByText(/售罄/)).toBeNull();
    expect(Object.values(FIELD_LABELS).filter((name) => name.includes("售罄"))).toEqual([]);
  });

  it("页面已给中文键名的原样用；字符串结果照旧；字典外的英文字段名不上屏，编号类键原样", () => {
    expect(formatActionResult({ 结果: "派驻记录已结束", 派驻记录: "d-1" })).toBe("结果：派驻记录已结束\n派驻记录：d-1");
    expect(formatActionResult("角色已创建：r-1")).toBe("角色已创建：r-1");
    expect(formatActionResult({ someUnknownField: 1, "merchant-1": 1200 })).toBe("其他信息：1\nmerchant-1：1200");
  });

  // 第十八批 AY 段 329-R1（PGM:287）：存酒取酒流水的核销方式取值显示中文（BSM:1073 原词），不出 sms、pickup_code、manual_exception。
  it("存酒领取结果的核销方式显示「短信验证码」「动态取酒码」「人工例外取酒」", async () => {
    render(<ActionResultView value={{ action: "stored_wine_claimed", result: { verificationMethod: "sms", claimQuantity: 1 } }} />);
    await waitFor(() => expect(screen.getByTestId("admin-action-result").textContent).toContain("核销方式：短信验证码"));
    expect(screen.getByTestId("admin-action-result").textContent).not.toContain("sms");
    expect(formatActionResult({ verification_method: "pickup_code" })).toBe("核销方式：动态取酒码");
    expect(formatActionResult({ verification_method: "manual_exception" })).toBe("核销方式：人工例外取酒");
  });

  // 第十八批 CT 段第 424 条收尾复核（PGM:291「用户看到的每一处文字都是中文，含状态、枚举……」）：柜台开卡充值结果的流水类型显示「充值」，不出 topup。
  it("柜台开卡充值结果的流水类型显示「充值」，不出现 topup", async () => {
    render(<ActionResultView value={{ id: "svtxn_1", txnType: "topup", amountCent: 10000 }} />);
    await waitFor(() => expect(screen.getByTestId("admin-action-result").textContent).toContain("流水类型：充值"));
    expect(screen.getByTestId("admin-action-result").textContent).not.toContain("topup");
  });

  // 第十八批 AY 段第 347 条 347-R1（PGM:287「展示给用户的一切文字……必须全部为中文」）：退款、转台等结果里的服务端快照 snapshot_json 已落库留痕，结果区不展示。
  it("退款结果与卡座转台结果不显示服务端快照（snapshot_json），其余字段照常中文", async () => {
    const snapshot = '{"bill_id":"b1","payment_status_before":"paid","payment_status_after":"partially_refunded"}';
    render(<ActionResultView value={{ adjustmentType: "refund", amountCent: 5000, snapshotJson: snapshot }} />);
    await waitFor(() => expect(screen.getByTestId("admin-action-result").textContent).toContain("调整类型：退款"));
    expect(screen.getByTestId("admin-action-result").textContent).not.toMatch(/快照内容|payment_status/);
    const transfer = formatActionResult({ action: "bar_table_session_transfer", status: "transferred", sessionId: "s1", result: { id: "adj-1", snapshot_json: snapshot } });
    expect(transfer).toContain("操作：转台");
    expect(transfer).not.toMatch(/快照内容|payment_status/);
  });

  // 第十八批 AY 段收尾复核（PGM:287；BSM:1064「……不退款——该笔金额留在本台位账上」；BSM:1079、ENUM:114「转台」「并台」）。
  it("退款整笔转低消留款、卡座转台与并台结果的调整类型显示中文，不出现英文取值", () => {
    const retained = formatActionResult({ adjustmentType: "min_spend_retained", amountCent: 20000 });
    expect(retained).toContain("调整类型：低消留款");
    expect(retained).not.toContain("min_spend_retained");
    const transfer = formatActionResult({ action: "bar_table_session_transfer", result: { id: "adj-1", adjustmentType: "transfer" } });
    expect(transfer).toContain("调整类型：转台");
    expect(transfer).not.toMatch(/transfer/);
    const merge = formatActionResult({ action: "bar_table_session_merge", result: { id: "adj-2", adjustment_type: "merge" } });
    expect(merge).toContain("调整类型：并台");
    expect(merge).not.toMatch(/merge/);
  });
});
