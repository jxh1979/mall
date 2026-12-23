// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { MerchantZonePassDistributionSection } from "./MerchantZonePassDistributionSection";
import { AdminApi } from "../client/adminClient";

type Json = Record<string, unknown>;

const first = { segment: 1, participant_count: null, rank_no: null, share_pct: null, segment_pool_cent: null, visit_no: 1, person_no: 1, ticket_name: "蓝调通票" };
const second = { segment: 2, rule_type: null, rule_amount_cent: null, visit_no: 1, person_no: 1, ticket_name: "蓝调通票" };
const ROWS: Json[] = [
  { ...first, ticket_no: "T001", rule_type: "fixed", rule_amount_cent: 1000, amount_cent: 1000, status: "settled" },
  { ...first, ticket_no: "T002", rule_type: "per_guest", rule_amount_cent: 1500, amount_cent: 1500, status: "settled" },
  { ...second, ticket_no: "T003", participant_count: 3, rank_no: 2, share_pct: 40.0, segment_pool_cent: 8900, amount_cent: 3560, status: "settled" },
  { ...second, ticket_no: "T004", person_no: 2, visit_no: 3, participant_count: 5, rank_no: 4, share_pct: 17.5, segment_pool_cent: 8900, amount_cent: 0, status: "unverified" },
  { ...second, ticket_no: "T005", participant_count: 4, rank_no: null, share_pct: null, segment_pool_cent: 7000, amount_cent: 0, status: "suspended" },
  { ...second, ticket_no: "T006", participant_count: 2, rank_no: 2, share_pct: null, segment_pool_cent: null, amount_cent: 3827, status: "resumed" },
];
const BILLS = [
  { bill_id: "sb_2", month: "2026-09", project_name: "江滩综合体" },
  { bill_id: "sb_1", month: "2026-08", project_name: "江滩综合体" },
];

function distribution(over: Json = {}, items: Json = {}): Json {
  return {
    bills: BILLS, bill_id: "sb_2", guest_count: 37, flow_rank: 2, total_amount_cent: 1234567,
    items: { items: ROWS, page: 1, page_size: 20, total: ROWS.length, ...items }, ...over,
  };
}

function reply(data: unknown, status = 200): Response {
  return new Response(JSON.stringify({ success: status === 200, code: status === 200 ? "OK" : "SETTLEMENT_BILL_NOT_FOUND", message: "", data }),
    { status, headers: { "content-type": "application/json" } });
}

/** 按请求地址给响应；返回收到的地址清单。 */
function renderSection(respond: (url: URL) => Response): URL[] {
  const urls: URL[] = [];
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL) => {
    const url = new URL(String(input), "http://localhost");
    urls.push(url);
    return Promise.resolve(respond(url));
  }));
  render(<MerchantZonePassDistributionSection api={new AdminApi("test-token")} />);
  return urls;
}

const block = () => screen.queryByTestId("merchant-zone-pass-distribution");
const text = () => block()?.textContent ?? "";
const rowText = (ticketNo: string, unit = "1-1") => screen.getByTestId(`merchant-zone-pass-row-${ticketNo}-${unit}`).textContent ?? "";

describe("MerchantZonePassDistributionSection 通票分账明细（第 660 条，ENUM:52）", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("三个汇总数与逐票说明：两段各写怎么分，比例不带小数尾巴，四种状态写中文，不出现原始代码", async () => {
    renderSection(() => reply(distribution()));
    await waitFor(() => expect(text()).toContain("T001"));
    expect(screen.getByTestId("merchant-zone-pass-guest-count").textContent).toBe("37");
    expect(screen.getByTestId("merchant-zone-pass-flow-rank").textContent).toBe("第 2 名");
    expect(screen.getByTestId("merchant-zone-pass-total").textContent).toBe("12,345.67 元");
    expect(rowText("T001")).toContain("第一段，固定 10.00 元");
    expect(rowText("T001")).toContain("已核销分得");
    expect(rowText("T002")).toContain("第一段，每人 15.00 元");
    expect(rowText("T003")).toContain("第二段，3 家里排第 2，占 40%，第二段余额 89.00 元");
    expect(rowText("T003")).toContain("35.60 元");
    expect(rowText("T004", "2-3")).toContain("占 17.5%");
    expect(rowText("T004", "2-3")).toContain("0.00 元未核销不分");
    expect(rowText("T005")).toContain("第二段，4 家参与，当月没排名，第二段余额 70.00 元");
    expect(rowText("T005")).toContain("0.00 元当月暂挂，补配后在以后的单里续算");
    expect(rowText("T006")).toContain("补配后续算");
    expect(text()).not.toMatch(/settled|unverified|suspended|resumed|per_guest|fixed|null|undefined/);
    // 只看不改（BSM:1796）：除翻页外没有按钮。
    expect(block()!.querySelectorAll("button:not([data-testid^='merchant-zone-pass-pager'])")).toHaveLength(0);
  });

  it("第二段只有两家的票不写占比和余额，免得配上本店分得算出另一家的金额（结算 PRD §5.1a）", async () => {
    renderSection(() => reply(distribution()));
    await waitFor(() => expect(text()).toContain("T006"));
    expect(screen.getByTestId("merchant-zone-pass-row-T006-1-1").children[4]!.textContent).toBe("第二段，2 家里排第 2");
  });

  it("流量名次为空写「未编」", async () => {
    renderSection(() => reply(distribution({ flow_rank: null })));
    await waitFor(() => expect(text()).toContain("T001"));
    expect(screen.getByTestId("merchant-zone-pass-flow-rank").textContent).toBe("未编");
  });

  it("单据下拉写年月，只有一个项目时不带项目名；换单据按新单号从第一页重取，翻页带着当前单号", async () => {
    const urls = renderSection((url) => reply(url.searchParams.get("bill_id") === "sb_1"
      ? distribution({ bill_id: "sb_1", guest_count: 8 })
      : distribution({}, { page: Number(url.searchParams.get("page")), total: 45 })));
    await waitFor(() => expect(text()).toContain("第 1 / 3 页 · 共 45 条"));
    const select = screen.getByTestId("merchant-zone-pass-bill") as HTMLSelectElement;
    expect([...select.options].map((option) => option.textContent)).toEqual(["2026 年 9 月", "2026 年 8 月"]);
    expect(select.value).toBe("sb_2");
    fireEvent.click(screen.getByTestId("merchant-zone-pass-pager-next"));
    await waitFor(() => expect(text()).toContain("第 2 / 3 页"));
    expect(urls.at(-1)!.pathname).toBe("/api/v1/merchant-portal/pass-distributions");
    expect(urls.at(-1)!.search).toBe("?page=2&bill_id=sb_2");
    fireEvent.change(select, { target: { value: "sb_1" } });
    await waitFor(() => expect(screen.getByTestId("merchant-zone-pass-guest-count").textContent).toBe("8"));
    expect(urls.at(-1)!.search).toBe("?page=1&bill_id=sb_1");
    expect(select.value).toBe("sb_1");
  });

  it("本店有两个项目的单时下拉带项目名；平台统一出的单没有项目名，只写年月", async () => {
    renderSection(() => reply(distribution({ bills: [...BILLS, { bill_id: "sb_0", month: "2026-08", project_name: "滨湖综合体" }, { bill_id: "sb_p", month: "2026-07", project_name: null }] })));
    await waitFor(() => expect(text()).toContain("T001"));
    expect([...(screen.getByTestId("merchant-zone-pass-bill") as HTMLSelectElement).options].map((option) => option.textContent))
      .toEqual(["2026 年 9 月 江滩综合体", "2026 年 8 月 江滩综合体", "2026 年 8 月 滨湖综合体", "2026 年 7 月"]);
  });

  it("没有可看的单（餐饮、游乐等）整块不渲染", async () => {
    const urls = renderSection(() => reply({ bills: [], bill_id: null, guest_count: null, flow_rank: null, total_amount_cent: null, items: null }));
    await waitFor(() => expect(urls).toHaveLength(1));
    await new Promise((resolve) => setTimeout(resolve, 0));
    expect(block()).toBeNull();
  });

  it("换单据读取失败：写明原因，不拿上一张单的数字顶着", async () => {
    renderSection((url) => url.searchParams.get("bill_id") === "sb_1"
      ? reply(null, 404) : reply(distribution()));
    await waitFor(() => expect(text()).toContain("T001"));
    fireEvent.change(screen.getByTestId("merchant-zone-pass-bill"), { target: { value: "sb_1" } });
    await waitFor(() => expect(text()).toContain("数据不存在"));
    expect(text()).not.toContain("T001");
    expect(text()).not.toContain("12,345.67 元");
    expect(screen.getByTestId("merchant-zone-pass-bill")).toBeTruthy();
  });
});
