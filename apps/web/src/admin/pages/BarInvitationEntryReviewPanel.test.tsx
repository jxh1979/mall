// 文件版本：V0.01
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { BarTableSessionsPage } from "./BarTableSessionsPage";
import { AdminApi } from "../client/adminClient";
import { VALUE_LABELS } from "../i18n/fieldLabels";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 第十八批 EI 段第 742 条 742-R4（BSM:1037「已入场的被邀请人保留入场记录并转异常复核」；ENUM:221 主管二选一、填写原因并留痕）：卡座与订台页
// 列出没开成台但已进场的客人；原因空不提交；两种处置按蛇形键发出，办完这一行消失；没有处置权限的不显示。
const REVIEWS = [
  { member_id: "m-1", reservation_id: "r-1", bar_name: "酒吧甲", table_name: "卡座 1", is_holder: false, masked_phone: "136****0001",
    entered_at: "2031-03-08T12:30:00Z", review_cause: "arrived_min_spend_not_met" },
  { member_id: "m-2", reservation_id: "r-1", bar_name: "酒吧甲", table_name: "卡座 1", is_holder: true, masked_phone: null,
    entered_at: "2031-03-08T12:40:00Z", review_cause: "cancelled" },
];

function envelope(data: unknown, status = 200, extra: Record<string, unknown> = {}): Response {
  return new Response(JSON.stringify({ success: status === 200, code: "OK", message: "success", data, ...extra }), { status, headers: { "content-type": "application/json" } });
}
const list = (items: unknown[]) => envelope({ items, page: 1, page_size: 50, total: items.length });

function renderPage(grants: string[], refused = false) {
  const posts: { url: string; body: Record<string, unknown> }[] = [];
  const gets: string[] = [];
  let rows = REVIEWS;
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if ((init?.method ?? "GET").toUpperCase() === "POST") {
      posts.push({ url, body: JSON.parse(String(init?.body ?? "{}")) as Record<string, unknown> });
      if (refused) return Promise.resolve(envelope(null, 409, { code: "CONFLICT", detail_code: "BAR_INVITATION_ENTRY_NOT_PENDING", message: "这条入场记录没有待复核或已处置，请刷新后再看" }));
      rows = rows.filter((row) => !url.includes(`/${row.member_id}/`));
      return Promise.resolve(envelope({ member_id: "m-1", resolution: "restored" }));
    }
    gets.push(url);
    if (url.includes("/bar/tables")) return Promise.resolve(list([{ id: "t-1", table_code: "A-01", bar_id: "bar-1", capacity: 6, status: "active" }]));
    return Promise.resolve(list(url.includes("/bar/invitation-entry-reviews") ? rows : []));
  }));
  const permissions: EffectivePermissionsState = { status: "ready", value: { grants, denies: [], wildcard: false } };
  const setActionResult = vi.fn();
  const props: AdminPageProps = { api: new AdminApi("test-token"), user: { id: "u1", username: "店长", accountType: "staff" }, setActionResult,
    setGlobalError: vi.fn(), effectivePermissions: permissions };
  render(<BarTableSessionsPage {...props} />);
  return { posts, gets, setActionResult };
}

describe("BarTableSessionsPage 已入场未开台复核", () => {
  afterEach(() => { cleanup(); vi.unstubAllGlobals(); vi.restoreAllMocks(); });

  it("列出订台号、台位、客人、入场时间与未开台原因；原因空不提交；两种处置都按蛇形键发出，办完这一行消失", async () => {
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    const { posts, setActionResult } = renderPage(["bar.table.view", "bar.bill.anomaly.resolve"]);
    await waitFor(() => expect(screen.queryByTestId("bar-invitation-entry-review-row-m-1")).not.toBeNull(), { timeout: 3000 });
    const first = screen.getByTestId("bar-invitation-entry-review-row-m-1").textContent ?? "";
    for (const part of ["r-1", "酒吧甲 卡座 1", "受邀客人 136****0001", "2031年3月8日 20:30", "到店未达最低消费"]) expect(first).toContain(part);
    const second = screen.getByTestId("bar-invitation-entry-review-row-m-2").textContent ?? "";
    for (const part of ["订台人", "订台取消"]) expect(second).toContain(part);
    expect(screen.getByTestId("bar-invitation-entry-reviews").textContent).toContain("不补收票款，也不影响客人其他入场资格");

    fireEvent.click(screen.getByTestId("bar-invitation-entry-review-restored-m-1"));
    expect(screen.getByTestId("bar-invitation-entry-reviews-error").textContent).toContain("处置原因");
    expect(confirm).not.toHaveBeenCalled();
    expect(posts).toHaveLength(0);

    fireEvent.change(screen.getByTestId("bar-invitation-entry-review-reason-m-1"), { target: { value: " 客人已改到散台 " } });
    fireEvent.click(screen.getByTestId("bar-invitation-entry-review-restored-m-1"));
    await waitFor(() => expect(posts).toHaveLength(1));
    expect(posts[0]!.url).toMatch(/\/api\/v1\/bar\/invitation-entry-reviews\/m-1\/resolve$/);
    expect(posts[0]!.body).toMatchObject({ resolution: "restored", reason: "客人已改到散台" });
    expect(posts[0]!.body.idempotency_key).toBeTruthy();
    await waitFor(() => expect(screen.queryByTestId("bar-invitation-entry-review-row-m-1")).toBeNull());
    expect(setActionResult).toHaveBeenCalledWith(expect.objectContaining({ action: "bar_invitation_entry_review_resolved" }));
    expect(VALUE_LABELS.bar_invitation_entry_review_resolved).toBe("已入场未开台复核已处置");

    fireEvent.change(screen.getByTestId("bar-invitation-entry-review-reason-m-2"), { target: { value: "误扫，本人没有进场" } });
    fireEvent.click(screen.getByTestId("bar-invitation-entry-review-voided_reversed-m-2"));
    await waitFor(() => expect(posts).toHaveLength(2));
    expect(posts[1]!.body).toMatchObject({ resolution: "voided_reversed", reason: "误扫，本人没有进场" });
    await waitFor(() => expect(screen.queryByTestId("bar-invitation-entry-review-row-m-2")).toBeNull());
  });

  it("后端说已处置过时显示后端原因，这一行还在", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    renderPage(["bar.table.view", "bar.bill.anomaly.resolve"], true);
    await waitFor(() => expect(screen.queryByTestId("bar-invitation-entry-review-row-m-1")).not.toBeNull(), { timeout: 3000 });
    fireEvent.change(screen.getByTestId("bar-invitation-entry-review-reason-m-1"), { target: { value: "入场属实" } });
    fireEvent.click(screen.getByTestId("bar-invitation-entry-review-restored-m-1"));
    await waitFor(() => expect(screen.queryByTestId("bar-invitation-entry-reviews-error")?.textContent).toContain("已处置"));
    expect(screen.queryByTestId("bar-invitation-entry-review-row-m-1")).not.toBeNull();
  });

  it("没有处置权限的不显示，也不去读名单", async () => {
    const { gets } = renderPage(["bar.table.view"]);
    await waitFor(() => expect(screen.queryByTestId("bar-reservations-table")).not.toBeNull(), { timeout: 3000 });
    expect(screen.queryByTestId("bar-invitation-entry-reviews")).toBeNull();
    expect(gets.some((url) => url.includes("/bar/invitation-entry-reviews"))).toBe(false);
  });
});
