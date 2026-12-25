// 文件版本：V0.01
import React from "react";
import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { BarBillCheckoutPanel } from "./BarBillCheckoutPanel";
import { AdminApi } from "../client/adminClient";
import { formatActionResult } from "../components/ActionResultView";
import type { BarBillRow } from "../types";

// 第 1122 条 1122-R5（BSM:1070「现场打折，由店长、主理人、营销负责人、夜班值班经理、娱乐平台公司负责人、项目负责人及更高层级当场给予」
// 「现场打折按整单执行」「现场打折必须选择原因分类」）：收银处给所选账单打折、改折、撤销；经真实后台客户端提交，请求体为蛇形键。
const OPTIONS = "/api/v1/bar/bills/b1/discount-options";
const PATH = "/api/v1/bar/bills/b1/adjustments";
const giver = (extra: Record<string, unknown> = {}) => ({ allowed: true, lowest_ratio_bps: 8000, goods_amount_cent: 100000, on_site_discount_cent: 0,
  retained_discount_cent: 0, remaining_discount_cent: 20000, reason_categories: ["招待", "客诉补偿"], locked_reason: null, ...extra });
const NO_POSITION = { allowed: false, lowest_ratio_bps: null, goods_amount_cent: null, on_site_discount_cent: null, retained_discount_cent: null,
  remaining_discount_cent: null, reason_categories: null, locked_reason: null };

function json(body: unknown, status = 200) {
  return new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });
}

/** answers：每读一次打折选项用下一份，用完一直用最后一份；refusal：办理时后端拒绝的错误码与提示。 */
function setup(answers: unknown[], refusal?: { code: string; message: string }) {
  const seen = { reads: 0, posted: [] as Record<string, unknown>[], result: vi.fn(), pick: (_: string) => undefined as void };
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if (url.endsWith(OPTIONS)) {
      seen.reads += 1;
      return json({ code: "OK", message: "success", data: answers[Math.min(seen.reads, answers.length) - 1] });
    }
    if (url.endsWith(PATH) && init?.method === "POST") {
      seen.posted.push(JSON.parse(String(init.body)) as Record<string, unknown>);
      return refusal ? json({ code: "STATE_CONFLICT", detail_code: refusal.code, message: refusal.message }, 409)
        : json({ code: "OK", message: "success", data: { id: "adj-1", bill_id: "b1", adjustment_type: "on_site_discount", amount_cent: 10000, status: "applied" } });
    }
    return json({ code: "OK", message: "success", data: { items: [], page: 1, page_size: 50, total: 0 } });
  }));
  vi.spyOn(window, "confirm").mockReturnValue(true);
  const api = new AdminApi("test-token");
  function Host() {
    const [bill, setBill] = React.useState<BarBillRow>({ id: "b1", billNo: "BN-b1", status: "unpaid", payableAmountCent: 100000, paidAmountCent: 0, minSpendGapCent: 0 });
    seen.pick = (id) => setBill((old) => ({ ...old, id }));
    // 一个权限码都没有：四类岗位没有码，显不显示只看后端认不认岗位。
    return <BarBillCheckoutPanel api={api} effectivePermissions={{ status: "ready", value: { grants: [], denies: [], wildcard: false } }}
      setActionResult={seen.result} setGlobalError={() => undefined} orders={[]} bill={bill}
      onChanged={async () => setBill((old) => ({ ...old, payableAmountCent: 90000 }))} />;
  }
  render(<Host />);
  return seen;
}

const text = (testId: string) => screen.queryByTestId(testId)?.textContent ?? "";
const button = (testId: string) => screen.queryByTestId(testId) as HTMLButtonElement | null;
async function press(testId: string) {
  await waitFor(() => expect(button(testId)?.disabled).toBe(false));
  fireEvent.click(button(testId)!);
}
function fill(label: string, value: string) { fireEvent.change(screen.getByLabelText(label), { target: { value } }); }

afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); });

describe("BarBillCheckoutPanel 现场打折", () => {
  it("有岗位的看得到折前商品、最低几折和还能减多少，原因从本综合体的清单里选", async () => {
    setup([giver()]);
    await waitFor(() => expect(text("bar-bill-discount-room")).toContain("折前商品 ¥1000.00，已打折减 ¥0.00，您最低可打 8 折，最多还能减 ¥200.00"));
    expect(Array.from((screen.getByLabelText("打折原因") as HTMLSelectElement).options).map((option) => option.text)).toEqual(["请选择", "招待", "客诉补偿"]);
    expect(button("bar-bill-discount-undo")).toBeNull();
  });

  it("没有岗位的整段不出现：刚下班的夜班值班经理打完最后一次，重读后就没有了", async () => {
    const seen = setup([giver(), NO_POSITION]);
    await waitFor(() => expect(button("bar-bill-discount-submit")).not.toBeNull());
    fill("打几折", "9");
    fill("打折原因", "招待");
    await press("bar-bill-discount-submit");
    await waitFor(() => expect(button("bar-bill-discount-submit")).toBeNull());
    expect(seen.reads).toBe(2);
    expect(screen.queryByText(/打折/)).toBeNull();
  });

  it("换一张账单，填了一半的不带过去", async () => {
    const seen = setup([giver()]);
    await waitFor(() => expect(button("bar-bill-discount-submit")).not.toBeNull());
    fill("打几折", "8");
    act(() => seen.pick("b2"));
    act(() => seen.pick("b1"));
    await waitFor(() => expect(seen.reads).toBe(2));
    await waitFor(() => expect((screen.queryByLabelText("打几折") as HTMLInputElement | null)?.value).toBe(""));
  });

  it("填 9 折、选原因并确认，按付九成提交、不带金额；办成后刷新账单并重读还能减多少", async () => {
    const seen = setup([giver(), giver({ on_site_discount_cent: 10000, remaining_discount_cent: 10000 })]);
    await waitFor(() => expect(button("bar-bill-discount-submit")).not.toBeNull());
    fill("打几折", "9");
    fill("打折原因", "招待");
    fill("打折说明", "老客人生日");
    await press("bar-bill-discount-submit");
    await waitFor(() => expect(seen.posted).toHaveLength(1));
    expect(window.confirm).toHaveBeenCalledWith(expect.stringContaining("整张账单打 9 折，一共减 ¥100.00"));
    expect(seen.posted[0]).toEqual({ adjustment_type: "on_site_discount", payable_ratio_bps: 9000, reason_category: "招待", reason: "老客人生日",
      idempotency_key: expect.any(String) });
    await waitFor(() => expect(text("bar-bill-discount-room")).toContain("已打折减 ¥100.00，您最低可打 8 折，最多还能减 ¥100.00"));
    expect(seen.reads).toBe(2);
    expect((screen.getByLabelText("打几折") as HTMLInputElement).value).toBe("");
    expect(formatActionResult(seen.result.mock.calls[0]![0])).toContain("调整类型：现场打折");
  });

  it("抵用的留款当初打过折的，写明已经打掉多少，这次只减剩下的", async () => {
    const seen = setup([giver({ goods_amount_cent: 80000, retained_discount_cent: 10000, remaining_discount_cent: 6000 })]);
    await waitFor(() => expect(text("bar-bill-discount-room")).toContain("最多还能减 ¥60.00（留款在别的账单上打过折的 ¥100.00 已算在内）"));
    fill("打几折", "8");
    fill("打折原因", "招待");
    await press("bar-bill-discount-submit");
    await waitFor(() => expect(seen.posted).toHaveLength(1));
    expect(window.confirm).toHaveBeenCalledWith(expect.stringContaining("整张账单打 8 折，一共减 ¥60.00"));
  });

  it.each([["7.9"], ["10"], ["85"], [""]])("打几折填「%s」的本地拦下，不发请求", async (folds) => {
    const seen = setup([giver()]);
    await waitFor(() => expect(button("bar-bill-discount-submit")).not.toBeNull());
    fill("打几折", folds);
    fill("打折原因", "招待");
    await press("bar-bill-discount-submit");
    await waitFor(() => expect(text("bar-bill-checkout-error")).toContain("您最低只能打 8 折"));
    expect(window.confirm).not.toHaveBeenCalled();
    expect(seen.posted).toHaveLength(0);
  });

  it("没选打折原因的本地拦下", async () => {
    const seen = setup([giver()]);
    await waitFor(() => expect(button("bar-bill-discount-submit")).not.toBeNull());
    fill("打几折", "8.5");
    await press("bar-bill-discount-submit");
    await waitFor(() => expect(text("bar-bill-checkout-error")).toContain("请选择打折原因"));
    expect(seen.posted).toHaveLength(0);
  });

  it("打过折的可以撤销，按付十成提交；改不了的只写原因、没有按钮", async () => {
    const seen = setup([giver({ on_site_discount_cent: 10000, remaining_discount_cent: 10000 }),
      giver({ on_site_discount_cent: 10000, locked_reason: "已收过款，打折已锁定；要改请先结清、反结后再改" })]);
    await waitFor(() => expect(button("bar-bill-discount-undo")).not.toBeNull());
    await press("bar-bill-discount-undo");
    await waitFor(() => expect(seen.posted).toEqual([{ adjustment_type: "on_site_discount", payable_ratio_bps: 10000, idempotency_key: expect.any(String) }]));
    expect(window.confirm).toHaveBeenCalledWith(expect.stringContaining("应付加回 ¥100.00"));

    await waitFor(() => expect(text("bar-bill-discount-locked")).toContain("已收过款，打折已锁定；要改请先结清、反结后再改"));
    expect(button("bar-bill-discount-submit")).toBeNull();
    expect(button("bar-bill-discount-undo")).toBeNull();
  });

  it("后端拒绝时原样显示它的中文提示，填的内容不清", async () => {
    const seen = setup([giver()], { code: "BAR_DISCOUNT_BELOW_FLOOR", message: "连同用过的券最低只能打 8 折，最多还能减 ¥50.00" });
    await waitFor(() => expect(button("bar-bill-discount-submit")).not.toBeNull());
    fill("打几折", "8.5");
    fill("打折原因", "客诉补偿");
    await press("bar-bill-discount-submit");
    await waitFor(() => expect(text("bar-bill-checkout-error")).toContain("连同用过的券最低只能打 8 折，最多还能减 ¥50.00"));
    expect(seen.posted[0]).toMatchObject({ payable_ratio_bps: 8500 });
    expect((screen.getByLabelText("打几折") as HTMLInputElement).value).toBe("8.5");
  });

  it("撤销的记录与审计明细里的岗位、成本都是中文", () => {
    const shown = formatActionResult({ adjustmentType: "on_site_discount_reversal", position: "store_manager", internal_cost_cent: 30000, payable_ratio_bps: 9000 });
    expect(shown).toBe("调整类型：现场打折改回\n岗位：店长\n按内部结算价的成本：300.00 元\n打几折：9000");
  });
});
