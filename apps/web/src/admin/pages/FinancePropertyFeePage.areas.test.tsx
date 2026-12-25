// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import { FinancePropertyFeePage } from "./FinancePropertyFeePage";
import { AdminApi } from "../client/adminClient";

// 第 1116 条 1116-R4（BSM:1689「经批准的面积变更按变更生效日拆分前后两段分别计算」；规矩 12、35 逐家点名）：勾选前看到的面积、天数就是出账真正用的那一份。
const SEGMENTS = [
  { contract_id: "ctr_1", from: "2026-12-01", to: "2026-12-10", days: 10, area_square_meter: 100 },
  { contract_id: "ctr_2", from: "2026-12-11", to: "2026-12-31", days: 21, area_square_meter: 160 },
];
const AREAS = [
  { merchant_id: "m-1", merchant_name: "换铺位的店", billed: false, billable: true, reason: null, segments: SEGMENTS },
  { merchant_id: "m-2", merchant_name: "没签约的店", billed: false, billable: false, reason: "没有生效合同", segments: [] },
  { merchant_id: "m-3", merchant_name: "出过的店", billed: true, billable: false, reason: null, segments: [SEGMENTS[0]] },
];
const BILL = { id: "pfb-1", period: "2026-12", merchant_id: "m-1", area_square_meter: 160, rate_per_square_meter_cent: 2500, amount_cent: 351613,
  ar_ap_item_id: "ar-1", segments: [{ ...SEGMENTS[0], amount_cent: 80645 }, { ...SEGMENTS[1], amount_cent: 270968 }] };

const reply = (data: unknown) => new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }), { status: 200, headers: { "content-type": "application/json" } });
let reads: string[] = [];

describe("FinancePropertyFeePage 出账名单（1116-R4）", () => {
  beforeEach(() => {
    reads = [];
    // 北京 2027-01-01 02:00，按世界时还是 2026 年 12 月：默认月份要按所在地算。
    vi.useFakeTimers({ toFake: ["Date"], now: new Date("2026-12-31T18:00:00Z") });
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.includes("/property-fee/areas")) reads.push(url);
      if (init?.method === "POST") return Promise.resolve(reply([BILL]));
      if (url.includes("/platform/projects")) return Promise.resolve(reply([{ id: "p-1", name: "一期" }, { id: "p-2", name: "二期" }]));
      return Promise.resolve(reply(url.includes("/property-fee/areas") ? AREAS : []));
    }));
    render(<FinancePropertyFeePage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={{ status: "ready", value: { grants: [], denies: [], wildcard: true } }} />);
  });
  afterEach(() => {
    vi.useRealTimers();
    vi.unstubAllGlobals();
  });
  const row = (id: string) => screen.queryByTestId(`property-fee-merchant-row-${id}`)?.textContent ?? "";
  const box = (id: string) => screen.getByTestId(`property-fee-merchant-select-${id}`) as HTMLInputElement;

  it("默认上个月、按所选综合体取名单；列出每段起止日、天数、面积；出不了的写原因、出过的写已出账，都不能勾", async () => {
    await waitFor(() => expect(row("m-1")).toContain("2026年12月1日～2026年12月10日，10 天，100 平方米"));
    expect(row("m-1")).toContain("2026年12月11日～2026年12月31日，21 天，160 平方米");
    expect((screen.getByTestId("property-fee-bill-period") as HTMLInputElement).value).toBe("2026-12");
    expect(reads.at(-1)).toContain("project_id=p-1&period=2026-12");
    expect(row("m-2")).toContain("没有生效合同");
    expect(row("m-3")).toContain("已出账");
    expect([box("m-1").disabled, box("m-2").disabled, box("m-3").disabled]).toEqual([false, true, true]);
    expect(screen.getByTestId("finance-property-fee-page").textContent).toContain("到合同页办面积变更，选「原来登记错了」");

    fireEvent.click(box("m-1"));
    fireEvent.change(screen.getByTestId("property-fee-project"), { target: { value: "p-2" } });
    await waitFor(() => expect(reads.at(-1)).toContain("project_id=p-2&period=2026-12"));
    await waitFor(() => expect(box("m-1").checked).toBe(false));
  });

  it("选本月或以后不能出账，写明当月过完才能出", async () => {
    await waitFor(() => expect(row("m-1")).toContain("换铺位的店"));
    expect((screen.getByTestId("property-fee-bill-run") as HTMLButtonElement).disabled).toBe(false);
    fireEvent.change(screen.getByTestId("property-fee-bill-period"), { target: { value: "2027-01" } });
    await waitFor(() => expect((screen.getByTestId("property-fee-bill-run") as HTMLButtonElement).disabled).toBe(true));
    expect(screen.getByTestId("property-fee-bill-form").textContent).toContain("当月过完才能出");
  });

  it("出账后名单重取；账单分两段的列表写「分段，见明细」，明细逐段列出天数、面积和金额", async () => {
    await waitFor(() => expect(row("m-1")).toContain("换铺位的店"));
    const before = reads.length;
    fireEvent.click(box("m-1"));
    fireEvent.click(screen.getByTestId("property-fee-bill-run"));
    await waitFor(() => expect(screen.queryByTestId("property-fee-bill-row-pfb-1")?.textContent ?? "").toContain("分段，见明细"));
    expect(screen.getByTestId("property-fee-bill-row-pfb-1").textContent).toContain("换铺位的店");
    await waitFor(() => expect(reads.length).toBe(before + 1));
    fireEvent.click(screen.getByTestId("property-fee-bill-row-pfb-1"));
    const text = screen.getByTestId("row-detail-drawer").textContent ?? "";
    expect(text).toContain("2026年12月1日～2026年12月10日，10 天，100 平方米，¥806.45");
    expect(text).toContain("2026年12月11日～2026年12月31日，21 天，160 平方米，¥2,709.68");
  });
});
