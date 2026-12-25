// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { ContractEvictionSection } from "./ContractEvictionSection";
import { AdminApi } from "../client/adminClient";

const REASON = "押金 60,000.00 元减去逾期欠费 56,000.00 元后，不够一个月应缴的 28,000.00 元";
const ROW = { project_id: "prj-1", project_name: "滨湖综合体", merchant_id: "m-1", merchant_name: "甲店", contract_ids: ["contract-aaaa1111"],
  arrears_cent: 5600000, deposit_cent: 6000000, monthly_cent: 2800000, reason: REASON, oldest_due_date: "2026-10-26" };

function stub(data: unknown, status = 200) {
  const fetch = vi.fn().mockImplementation(() => Promise.resolve(new Response(
    JSON.stringify({ success: status === 200, code: status === 200 ? "OK" : "PLATFORM_SCOPE_REQUIRED", message: "", data }),
    { status, headers: { "content-type": "application/json" } })));
  vi.stubGlobal("fetch", fetch);
  return fetch;
}

const text = () => screen.queryByTestId("contract-eviction-section")?.textContent ?? "";

describe("ContractEvictionSection 到清退线的商户（第 1119 条，BSM:1348）", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("列出金额、原因与最早到期日，一家两份合同各一个按钮、带各自合同号", async () => {
    const fetch = stub([ROW, { ...ROW, merchant_id: "m-2", merchant_name: "乙店", contract_ids: ["contract-bbbb2222", "contract-cccc3333"] }]);
    const onTerminate = vi.fn();
    render(<ContractEvictionSection api={new AdminApi("test-token")} refreshKey={0} onTerminate={onTerminate} />);
    await waitFor(() => expect(text()).toContain("甲店"));
    expect(new URL(String(fetch.mock.calls[0]![0]), "http://localhost").pathname).toBe("/api/v1/contracts/eviction-line");
    const cells = [...screen.getByTestId("contract-eviction-section").querySelectorAll("tr")].map((row) => [...row.children].map((cell) => cell.textContent));
    expect(cells).toEqual([
      ["综合体", "商户", "逾期欠费", "押金", "一个月应缴", "原因", "最早到期日", "操作"],
      ["滨湖综合体", "甲店", "56,000.00 元", "60,000.00 元", "28,000.00 元", REASON, "2026年10月26日", "办提前终止"],
      ["滨湖综合体", "乙店", "56,000.00 元", "60,000.00 元", "28,000.00 元", REASON, "2026年10月26日", "办提前终止（合同 …bbbb2222）办提前终止（合同 …cccc3333）"],
    ]);
    fireEvent.click(screen.getByTestId("contract-eviction-terminate-contract-cccc3333"));
    expect(onTerminate).toHaveBeenCalledExactlyOnceWith("contract-cccc3333", REASON);
  });

  it("没有到线的显示「目前没有商户到清退线」", async () => {
    stub([]);
    render(<ContractEvictionSection api={new AdminApi("test-token")} refreshKey={0} onTerminate={vi.fn()} />);
    await waitFor(() => expect(text()).toContain("目前没有商户到清退线"));
  });

  it("读取失败写明原因，不写成没有", async () => {
    stub(null, 403);
    render(<ContractEvictionSection api={new AdminApi("test-token")} refreshKey={0} onTerminate={vi.fn()} />);
    await waitFor(() => expect(screen.queryByTestId("contract-eviction-section")?.querySelector(".admin-form-error")?.textContent).toBeTruthy());
    expect(text()).not.toContain("目前没有商户到清退线");
  });

  it("刷新号变了重新读取", async () => {
    const fetch = stub([ROW]);
    const api = new AdminApi("test-token");
    const { rerender } = render(<ContractEvictionSection api={api} refreshKey={0} onTerminate={vi.fn()} />);
    await waitFor(() => expect(text()).toContain("甲店"));
    expect(fetch).toHaveBeenCalledTimes(1);
    stub([]);
    rerender(<ContractEvictionSection api={api} refreshKey={1} onTerminate={vi.fn()} />);
    await waitFor(() => expect(text()).toContain("目前没有商户到清退线"));
  });
});
