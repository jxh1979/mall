// 文件版本：V0.01
import { render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { MerchantZonePenaltySection } from "./MerchantZonePenaltySection";
import { AdminApi } from "../client/adminClient";

function renderSection(data: unknown, status = 200): string[] {
  const urls: string[] = [];
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL) => {
    urls.push(String(input));
    return Promise.resolve(new Response(JSON.stringify({ success: status === 200, code: status === 200 ? "OK" : "MERCHANT_SCOPE_REQUIRED", message: "", data }),
      { status, headers: { "content-type": "application/json" } }));
  }));
  render(<MerchantZonePenaltySection api={new AdminApi("test-token")} />);
  return urls;
}

const text = () => screen.queryByTestId("merchant-zone-penalties")?.textContent ?? "";
const APPEAL = "对处罚有异议的，在「我的工单」里提投诉，由客户关怀部受理。";

describe("MerchantZonePenaltySection 处罚与扣分记录（第 661 条，看-33）", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("逐条列出项目、时间、扣分、原因，写明异议走投诉；没有按钮，不显示编号", async () => {
    const urls = renderSection([
      { id: "mpen_2", project_id: "prj_b", project_name: "滨湖综合体", penalty_points: 5, reason: "占用消防通道", recorded_at: "2026-10-21T17:04:05.123456Z" },
      { id: "mpen_1", project_id: "prj_a", project_name: "江滩综合体", penalty_points: 3, reason: "夜间噪声超标", recorded_at: "2026-10-02T03:00:00Z" },
    ]);
    await waitFor(() => expect(text()).toContain("占用消防通道"));
    expect(urls.map((url) => new URL(url, "http://localhost").pathname)).toEqual(["/api/v1/merchant-portal/penalties"]);
    const cells = [...screen.getByTestId("merchant-zone-penalties").querySelectorAll("tr")]
      .map((row) => [...row.children].map((cell) => cell.textContent));
    expect(cells).toEqual([
      ["项目", "时间", "扣分", "原因"],
      // 时间按北京时间：17:04Z ＝ 次日 01:04。
      ["滨湖综合体", "2026年10月22日 01:04", "5", "占用消防通道"],
      ["江滩综合体", "2026年10月2日 11:00", "3", "夜间噪声超标"],
    ]);
    expect(text()).toContain("处罚与扣分记录");
    expect(text()).toContain(APPEAL);
    expect(text()).not.toMatch(/mpen_|prj_/);
    expect(screen.queryByRole("button")).toBeNull();
  });

  it("没有处罚显示「暂无处罚记录。」", async () => {
    renderSection([]);
    await waitFor(() => expect(text()).toContain("暂无处罚记录。"));
    expect(text()).toContain(APPEAL);
  });

  it("读取失败写明原因，不写成没有处罚", async () => {
    renderSection(null, 403);
    await waitFor(() => expect(text()).toContain("当前账号无权进行此操作"));
    expect(text()).not.toContain("暂无处罚记录。");
  });
});
