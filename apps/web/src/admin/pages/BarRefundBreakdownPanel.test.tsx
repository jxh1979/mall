// 文件版本：V0.04
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { BarRefundBreakdownPanel } from "./BarRefundBreakdownPanel";
import { formatActionResult } from "../components/ActionResultView";
import { AdminApi } from "../client/adminClient";
import type { AdminApiClient } from "../types";
const context = { billId: "combined", remainingGoodsAndServiceFeeCent: 11000, remainingTipCent: 2000,
  sources: [{ sourceBillId: "original-a", tableId: "table-a", remainingGoodsCent: 10000, netGoodsCent: 10000, remainingServiceFeeCent: 1000, remainingTipCent: 2000 }], priorLines: [] };
function setup(post = vi.fn().mockResolvedValue({ status: "applied" }), data = context) {
  const props = { api: { get: vi.fn().mockResolvedValue(data), post } as unknown as AdminApiClient, billId: "combined",
    effectivePermissions: { status: "ready" as const, value: { grants: ["bar.bill.adjust", "bar.bill.refund"], denies: [], wildcard: false } },
    setActionResult: vi.fn(), setGlobalError: vi.fn(), onChanged: vi.fn().mockResolvedValue(undefined) };
  render(<BarRefundBreakdownPanel {...props} />); return props;
}
async function load() {
  fireEvent.click(screen.getByText("读取退款原账单与历史"));
  await waitFor(() => expect(screen.getByLabelText("original-a商品退款")).toBeTruthy());
}
function input(label: string, value: string) { fireEvent.change(screen.getByLabelText(label), { target: { value } }); }
describe("原账单真实分项退款", () => {
  // 整张退款带服务费（BSM:1071「一律按订单最终保留收入重新计算并冲回差额」；BSM:1634）：1000 元商品收了 100 元服务费。
  const thousand = { ...context, remainingGoodsAndServiceFeeCent: 110000, remainingTipCent: 0,
    sources: context.sources.map(source => ({ ...source, remainingGoodsCent: 100000, netGoodsCent: 100000, remainingServiceFeeCent: 10000, remainingTipCent: 0 })) };
  it("填商品额自动带出要一并退的服务费，退款额直接取合计", async () => {
    const { api } = setup(undefined, thousand); await load();
    input("original-a商品退款", "200");
    await waitFor(() => expect((screen.getByLabelText("original-a服务费退款") as HTMLInputElement).value).toBe("20.00"));
    expect(screen.getByText("本次分项合计：220.00 元")).toBeTruthy();
    expect(screen.queryByLabelText("本次实际退款额")).toBeNull();
    input("退款原因", "客人退两瓶");
    fireEvent.click(screen.getByText("按原流程提交退款"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/bar/bills/combined/adjustments", expect.objectContaining({ amountCent: 22000,
      refundLines: [{ sourceBillId: "original-a", componentType: "goods", amountCent: 20000 }, { sourceBillId: "original-a", componentType: "service_fee", amountCent: 2000 }] })));
  });
  it("服务费改低了提示、不发请求，改高照发", async () => {
    const { api } = setup(undefined, thousand); await load();
    input("original-a商品退款", "200"); input("original-a服务费退款", "10"); input("退款原因", "客人退两瓶");
    fireEvent.click(screen.getByText("按原流程提交退款"));
    await waitFor(() => expect(screen.queryByRole("alert")?.textContent ?? "").toContain("服务费至少要一并退 20.00 元"));
    expect(api.post).not.toHaveBeenCalled();
    input("original-a服务费退款", "30");
    fireEvent.click(screen.getByText("按原流程提交退款"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/bar/bills/combined/adjustments", expect.objectContaining({ amountCent: 23000 })));
  });
  it("一格都没填：不发请求", async () => {
    const { api } = setup(); await load();
    input("退款原因", "按实际退回原件");
    fireEvent.click(screen.getByText("按原流程提交退款"));
    await waitFor(() => expect(screen.queryByRole("alert")?.textContent ?? "").toContain("请填写退款金额"));
    expect(api.post).not.toHaveBeenCalled();
  });
  it("原服务费退款不能超过扣除待退款后的剩余额度", async () => {
    const { api } = setup(); await load();
    input("original-a服务费退款", "11"); input("退款原因", "分项退款");
    fireEvent.click(screen.getByText("按原流程提交退款"));
    await waitFor(() => expect(screen.getByRole("alert").textContent).toContain("累计超出"));
    expect(api.post).not.toHaveBeenCalled();
  });
  it("提交真实原单分项，响应丢失后重试原请求，不宣称退款到账", async () => {
    const post = vi.fn().mockRejectedValueOnce(new Error("响应未收到")).mockResolvedValueOnce({ status: "applied" });
    setup(post); await load();
    input("original-a商品退款", "30"); input("original-a小费退款", "20"); input("退款原因", "客人确认实际分项");
    fireEvent.click(screen.getByText("按原流程提交退款"));
    await waitFor(() => expect(screen.getByRole("alert").textContent).toContain("响应未收到"));
    fireEvent.click(screen.getByText("按原流程提交退款"));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
    expect(post.mock.calls[0]).toEqual(post.mock.calls[1]);
    const submitted = post.mock.calls[0] as unknown as [string, { refundLines: unknown[] }];
    expect(submitted[1].refundLines).toEqual([
      { sourceBillId: "original-a", componentType: "goods", amountCent: 3000 },
      { sourceBillId: "original-a", componentType: "service_fee", amountCent: 300 },
      { sourceBillId: "original-a", componentType: "tip", amountCent: 2000 }]);
    await waitFor(() => expect(screen.getByRole("status").textContent).toContain("不表示客人已收到退款"));
  });
  // 第十八批 AY 段第 347 条 347-R1（PGM:287「展示给用户的一切文字……必须全部为中文」）：退款返回的服务端快照 snapshot_json 不上结果区。
  it("退款提交成功后结果区不显示服务端快照 JSON", async () => {
    const post = vi.fn().mockResolvedValue({ id: "adj-1", adjustmentType: "refund", amountCent: 5000, status: "applied",
      snapshotJson: '{"bill_id":"combined","payment_status_before":"paid","payment_status_after":"partially_refunded"}' });
    const { setActionResult } = setup(post); await load();
    input("original-a商品退款", "50"); input("退款原因", "客人确认退回");
    fireEvent.click(screen.getByText("按原流程提交退款"));
    await waitFor(() => expect(setActionResult).toHaveBeenCalled());
    const shown = formatActionResult(vi.mocked(setActionResult).mock.calls.at(-1)?.[0]);
    expect(shown).toContain("调整类型：退款");
    expect(shown).not.toMatch(/快照内容|payment_status/);
  });
});

// 第十八批 AZ 段 284-R1（BSM:1064「不退款——该笔金额留在本台位账上，客人可继续点其他产品。因退品形成的留款在原台位账单中分别记录留款金额……」）：
// 退款面板显示已留在本台位账上的金额；提交后按返回的调整类型与金额如实提示整笔留款或部分留款。假响应走真实客户端（文本体、蛇形键）。
describe("退款整笔或部分留在台位账上如实显示", () => {
  afterEach(() => { vi.unstubAllGlobals(); });
  function stub(adjustment: Record<string, unknown>) {
    vi.stubGlobal("fetch", vi.fn(async (_input: RequestInfo | URL, init?: RequestInit) => {
      const data = init?.method === "POST" ? adjustment : { bill_id: "combined", remaining_goods_and_service_fee_cent: 20000, remaining_tip_cent: 0,
        retained_goods_cent: 10000, prior_lines: [],
        sources: [{ source_bill_id: "original-a", table_id: "table-a", remaining_goods_cent: 20000, net_goods_cent: 20000, remaining_service_fee_cent: 0, remaining_tip_cent: 0 }] };
      return new Response(JSON.stringify({ success: true, code: "OK", data }));
    }));
    render(<BarRefundBreakdownPanel api={new AdminApi("test")} billId="combined"
      effectivePermissions={{ status: "ready", value: { grants: ["bar.bill.adjust", "bar.bill.refund"], denies: [], wildcard: false } }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} onChanged={vi.fn().mockResolvedValue(undefined)} />);
  }
  async function loadAndSubmitGoods(yuanText: string) {
    await waitFor(() => expect(screen.getByText("读取退款原账单与历史")).toBeTruthy());
    fireEvent.click(screen.getByText("读取退款原账单与历史"));
    await waitFor(() => expect(screen.queryByLabelText("original-a商品退款")).not.toBeNull());
    input("original-a商品退款", yuanText); input("退款原因", "客人退回未开瓶酒水");
    fireEvent.click(screen.getByText("按原流程提交退款"));
  }
  it("读取后显示已留在本台位账上的金额", async () => {
    stub({});
    await waitFor(() => expect(screen.getByText("读取退款原账单与历史")).toBeTruthy());
    fireEvent.click(screen.getByText("读取退款原账单与历史"));
    await waitFor(() => expect(screen.queryByText(/已留在本台位账上/)).not.toBeNull());
    expect(screen.getByText(/已留在本台位账上/).textContent).toContain("100.00 元");
  });
  it("整笔留款：提示本次不退款、金额留在本台位账上", async () => {
    stub({ id: "adj-r", adjustment_type: "min_spend_retained", amount_cent: 5000, status: "applied" });
    await loadAndSubmitGoods("50");
    await waitFor(() => expect(screen.queryByRole("status")?.textContent ?? "").toContain("本次不退款"));
    expect(screen.getByRole("status").textContent).toContain("50.00 元留在本台位账上");
  });
  it("部分留款：提示实际退款额与留款额", async () => {
    stub({ id: "adj-f", adjustment_type: "refund", amount_cent: 3000, status: "applied" });
    await loadAndSubmitGoods("50");
    await waitFor(() => expect(screen.queryByRole("status")?.textContent ?? "").toContain("本次实际退款 30.00 元"));
    expect(screen.getByRole("status").textContent).toContain("20.00 元因退后低于最低消费不退，其中的商品金额留在本台位账上");
  });
});
