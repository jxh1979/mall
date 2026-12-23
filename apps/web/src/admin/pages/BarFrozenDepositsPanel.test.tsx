// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { BarOrdersPage } from "./BarOrdersPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 第十八批 EI 段第 741 条 741-R5（操作员规矩：账单转坏账的，定金先冻结，由财务决定退还还是没收）：订单页挂单看板下方列出冻结定金，
// 理由必填，二次确认后按蛇形键发出处置；后端拒绝时显示后端原因；没有应收应付管理权限的不显示。
const ROW = { reservation_id: "resv-1", bar_name: "酒吧甲", table_name: "包厢 1", deposit_amount_cent: 20000, deposit_channel: "wechat",
  unpaid_amount_cent: 60000, bad_debt_confirmed_by: "王店长（wang01）" };

function envelope(data: unknown, status = 200, extra: Record<string, unknown> = {}): Response {
  return new Response(JSON.stringify({ success: status === 200, code: "OK", message: "success", data, ...extra }), { status, headers: { "content-type": "application/json" } });
}

function renderPage(grants: string[], decision: () => Response = () => envelope({ reservation_id: "resv-1", decision: "refund", refund_id: "refund-1" })) {
  const posts: { url: string; body: Record<string, unknown> }[] = [];
  let rows = [ROW];
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if ((init?.method ?? "GET").toUpperCase() === "POST") {
      posts.push({ url, body: JSON.parse(String(init?.body ?? "{}")) as Record<string, unknown> });
      const response = decision();
      if (response.ok) rows = [];
      return Promise.resolve(response);
    }
    if (url.includes("/api/v1/bar/frozen-deposits")) return Promise.resolve(envelope({ items: rows, page: 1, page_size: 50, total: rows.length }));
    if (url.includes("/api/v1/bar/suspended-orders")) return Promise.resolve(envelope({ summary: { unsettled_count: 1 }, orders: [], page: 1, size: 100, total: 0 }));
    return Promise.resolve(envelope({ items: [], page: 1, page_size: 50, total: 0 }));
  }));
  const permissions: EffectivePermissionsState = { status: "ready", value: { grants, denies: [], wildcard: false } };
  const props: AdminPageProps = { api: new AdminApi("test-token"), user: { id: "u1", username: "finance01", accountType: "staff" },
    setActionResult: vi.fn(), setGlobalError: vi.fn(), effectivePermissions: permissions };
  render(<BarOrdersPage {...props} />);
  return { posts, props };
}

describe("BarOrdersPage 冻结的订台定金", () => {
  afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); });

  it("列出台位、定金、渠道、欠款与转坏账人；理由空不提交；填好后原路退回按蛇形键发出并刷新", async () => {
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    const { posts, props } = renderPage(["bar.order.view", "finance.ar_ap.manage"]);
    await waitFor(() => expect(screen.queryByTestId("bar-frozen-deposit-row-resv-1")).not.toBeNull(), { timeout: 3000 });
    const text = screen.getByTestId("bar-frozen-deposit-row-resv-1").textContent ?? "";
    for (const part of ["resv-1", "酒吧甲 包厢 1", "¥200.00", "微信", "¥600.00", "王店长（wang01）"]) expect(text).toContain(part);

    fireEvent.click(screen.getByTestId("bar-frozen-deposit-refund-resv-1"));
    expect(screen.getByTestId("bar-frozen-deposits-error").textContent).toContain("理由");
    expect(confirm).not.toHaveBeenCalled();
    expect(posts).toHaveLength(0);

    fireEvent.change(screen.getByTestId("bar-frozen-deposit-reason-resv-1"), { target: { value: " 老客户，同意退回 " } });
    fireEvent.click(screen.getByTestId("bar-frozen-deposit-refund-resv-1"));
    await waitFor(() => expect(posts).toHaveLength(1));
    expect(confirm).toHaveBeenCalledTimes(1);
    expect(posts[0]!.url).toMatch(/\/api\/v1\/bar\/frozen-deposits\/resv-1\/decision$/);
    expect(posts[0]!.body).toMatchObject({ decision: "refund", reason: "老客户，同意退回" });
    expect(posts[0]!.body.idempotency_key).toBeTruthy();
    await waitFor(() => expect(screen.queryByTestId("bar-frozen-deposit-row-resv-1")).toBeNull());
    expect(props.setActionResult).toHaveBeenCalledWith(expect.objectContaining({ action: "bar_frozen_deposit_decided" }));
  });

  it("没收被后端拒绝时显示后端原因，这一行还在", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const { posts } = renderPage(["bar.order.view", "finance.ar_ap.manage"], () => envelope(null, 409,
      { code: "CONFLICT", detail_code: "BAR_FROZEN_DEPOSIT_SELF_APPROVAL", message: "转坏账是您本人确认的，请换一名财务处置这笔定金" }));
    await waitFor(() => expect(screen.queryByTestId("bar-frozen-deposit-row-resv-1")).not.toBeNull(), { timeout: 3000 });
    fireEvent.change(screen.getByTestId("bar-frozen-deposit-reason-resv-1"), { target: { value: "客人恶意跑单" } });
    fireEvent.click(screen.getByTestId("bar-frozen-deposit-forfeit-resv-1"));
    await waitFor(() => expect(screen.queryByTestId("bar-frozen-deposits-error")?.textContent).toContain("请换一名财务"));
    expect(posts[0]!.body).toMatchObject({ decision: "forfeit", reason: "客人恶意跑单" });
    expect(screen.queryByTestId("bar-frozen-deposit-row-resv-1")).not.toBeNull();
  });

  it("没有应收应付管理权限的不显示", async () => {
    renderPage(["bar.order.view"]);
    await waitFor(() => expect(screen.queryByTestId("bar-suspended-kpi-count")?.textContent).toBe("1"), { timeout: 3000 });
    expect(screen.queryByTestId("bar-frozen-deposits")).toBeNull();
  });
});
