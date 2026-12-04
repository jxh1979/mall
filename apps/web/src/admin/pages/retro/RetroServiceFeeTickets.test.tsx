// 文件版本：V0.01
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { ok, renderRetroPanel, retroApp, retroItem, stubFetch, VERSION } from "./retroTestData";

// 第十八批 DH 段第 395 条 SVC-R9（追-125「申请页按月一行，点开能看每张票」）：单店门票综合服务费申请的计费月行有「看每张票」，
// 打开逐张分页表（票号、卖出日、实付、原来那版、原服务费、重算服务费）；该月有封顶时写一句以月合计为准；金额「¥」两位小数、不露编号。
const BASE = "/api/v1/settlement/config/retro-applications";
const TICKETS = [
  { ticket_no: "T20260901001", sold_on: "2026-09-01", base_cent: 50000, original_label: "5% 不封顶", original_fee_cent: 2500, retro_fee_cent: 4000, locks_month_cap: true, refunded: false },
  { ticket_no: "T20260902007", sold_on: "2026-09-02", base_cent: 50000, original_label: "5% 不封顶", original_fee_cent: 2500, retro_fee_cent: 4000, locks_month_cap: false, refunded: true },
];

describe("门票综合服务费追溯每张票（SVC-R9）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/");
  });

  it("计费月行点「看每张票」打开逐张表，有封顶写以月合计为准，金额两位小数、不露编号", async () => {
    const urls: string[] = [];
    stubFetch((url, method) => {
      urls.push(url);
      if (url.includes("/service-fee-months/")) return ok({ items: TICKETS, page: 1, page_size: 50, total: 2 });
      if (method === "GET" && url.endsWith(`${BASE}/scra_svc`)) {
        return ok(retroApp({
          id: "scra_svc", config_type: "comprehensive_service_fee", config_id: "csf_bar1_v2", fee_label: "单店门票综合服务费",
          version_label: "天台酒吧 8%，月封顶 3000 元",
          items: [retroItem({ document_type: "single_bar_service_fee_month", document_id: "sbm_2026_09_bar1", document_label: "天台酒吧 2026年9月",
            business_date: "2026-09-30", original_label: "5% 不封顶", original_amount_cent: 5000, retro_amount_cent: 8000, impact_cent: 3000,
            original_fee_cent: 5000, retro_fee_cent: 8000, destination: "作废重开应收" })],
        }));
      }
      if (method === "GET" && url.endsWith(BASE)) return ok({ versions: [VERSION], applications: [] });
      return null;
    });
    renderRetroPanel({ focus: "scra_svc" });
    await waitFor(() => expect(screen.queryByTestId("retro-tickets-open-sbm_2026_09_bar1")).not.toBeNull());
    fireEvent.click(screen.getByTestId("retro-tickets-open-sbm_2026_09_bar1"));
    await waitFor(() => expect(screen.getByTestId("retro-service-fee-tickets").textContent).toContain("T20260901001"));
    const table = screen.getByTestId("retro-service-fee-tickets").textContent ?? "";
    for (const text of ["票号", "卖出日", "实付", "原服务费", "重算服务费", "¥500.00", "¥25.00", "¥40.00", "该月第一张（月封顶跟它走）", "已退票"]) {
      expect(table).toContain(text);
    }
    expect(screen.getByTestId("retro-service-fee-cap-note").textContent).toContain("以月合计为准");
    expect(table).not.toMatch(/sbm_|scra_|csf_|2500|4000/);
    expect(urls.some((u) => u.includes(`${BASE}/scra_svc/service-fee-months/sbm_2026_09_bar1/tickets?page=1&size=50`))).toBe(true);
  });
});
