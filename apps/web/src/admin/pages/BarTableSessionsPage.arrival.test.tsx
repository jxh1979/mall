// 文件版本：V0.01
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { BarTableSessionsPage } from "./BarTableSessionsPage";
import { AdminApi } from "../client/adminClient";
import { VALUE_LABELS } from "../i18n/fieldLabels";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 第十八批 EI 段第 740 条 740-R2、R3（BSM:1063「系统保留其到店记录，并单独记录「到店未达最低消费」原因」）：后台「卡座与订台」页订台行给「登记到店」
//（占着台位、还没登记的才显示），列表与明细显示到店时间、释放原因。真实 AdminApi（蛇形键响应经客户端转驼峰）。

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
const base = { bar_id: "bar-1", table_id: "t-1", guest_count: 4, deposit_status: "paid", delete_status: "none" };
const RESERVATIONS = [
  { ...base, id: "r-held", status: "reserved", hold_status: "held" },
  { ...base, id: "r-unpaid", status: "reserved", hold_status: null, deposit_status: "pending_payment" },
  { ...base, id: "r-arrived", status: "reserved", hold_status: "held", arrived_at: "2031-03-08T12:30:00Z" },
  { ...base, id: "r-released", status: "cancelled", hold_status: "released", deposit_settlement: "forfeited", arrived_at: "2031-03-08T12:30:00Z",
    hold_release_reason: "arrived_min_spend_not_met" },
];

function envelope(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }), { status: 200, headers: { "content-type": "application/json" } });
}
function list(items: unknown[]): Response {
  return envelope({ items, page: 1, page_size: 50, total: items.length });
}

function renderPage(perms: EffectivePermissionsState = ADMIN_PERMS) {
  const posts: string[] = [];
  const gets: string[] = [];
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if ((init?.method ?? "GET").toUpperCase() === "POST") {
      posts.push(url);
      return Promise.resolve(envelope({ ...RESERVATIONS[0], arrived_at: "2031-03-08T12:30:00Z" }));
    }
    gets.push(url);
    if (url.includes("/platform/merchants")) return Promise.resolve(list([{ id: "bar-1", merchant_name: "酒吧甲", merchant_type: "bar" }]));
    if (url.includes("/bar/table-sessions")) return Promise.resolve(list([]));
    if (url.includes("/bar/tables")) return Promise.resolve(list([{ id: "t-1", table_code: "A-01", bar_id: "bar-1", capacity: 6, status: "active" }]));
    if (url.includes("/bar/reservations")) return Promise.resolve(list(RESERVATIONS));
    return Promise.resolve(list([]));
  }));
  const setActionResult = vi.fn();
  const props: AdminPageProps = { api: new AdminApi("test-token"), user: { id: "u1", username: "店长", accountType: "staff" }, setActionResult, setGlobalError: vi.fn(), effectivePermissions: perms };
  render(<BarTableSessionsPage {...props} />);
  return { posts, gets, setActionResult };
}

const reservationLoads = (gets: string[]) => gets.filter((url) => url.includes("/bar/reservations")).length;

describe("BarTableSessionsPage 第 740 条登记到店", () => {
  afterEach(() => { cleanup(); vi.unstubAllGlobals(); vi.restoreAllMocks(); });

  it("占着台位、还没登记的订台：操作里点「登记到店」发 POST …/checkin，成功后刷新列表", async () => {
    const { posts, gets, setActionResult } = renderPage();
    await waitFor(() => expect(screen.queryByTestId("bar-reservation-actions-r-held")).not.toBeNull(), { timeout: 3000 });
    const before = reservationLoads(gets);
    fireEvent.click(screen.getByTestId("bar-reservation-actions-r-held"));
    await waitFor(() => expect(screen.queryByTestId("bar-reservation-checkin-r-held")?.textContent).toBe("登记到店"));
    fireEvent.click(screen.getByTestId("bar-reservation-checkin-r-held"));

    await waitFor(() => expect(posts).toHaveLength(1));
    expect(posts[0]).toMatch(/\/api\/v1\/bar\/reservations\/r-held\/checkin$/);
    await waitFor(() => expect(setActionResult).toHaveBeenCalledWith({ action: "bar_reservation_checked_in", id: "r-held" }));
    await waitFor(() => expect(reservationLoads(gets)).toBe(before + 1));
    expect(VALUE_LABELS.bar_reservation_checked_in).toBe("订台已登记到店");
  });

  it("还没付定金不占台、已登记过、已释放的，以及没有订台管理权限的，都没有「登记到店」", async () => {
    renderPage();
    // 只剩「存档」一个动作的行不收进下拉，按钮直接在行里。
    for (const id of ["r-unpaid", "r-arrived", "r-released"]) {
      await waitFor(() => expect(screen.queryByTestId(`bar-reservation-archive-${id}`)).not.toBeNull(), { timeout: 3000 });
      expect(screen.queryByTestId(`bar-reservation-checkin-${id}`)).toBeNull();
    }
    expect(screen.queryByTestId("bar-reservation-actions-r-held")).not.toBeNull();
    cleanup();

    renderPage({ status: "ready", value: { grants: ["bar.table_session.view", "bar.reservation.view"], denies: [], wildcard: false } });
    await waitFor(() => expect(screen.queryByTestId("bar-reservation-row-r-held")).not.toBeNull(), { timeout: 3000 });
    expect(screen.queryByTestId("bar-reservation-actions-r-held")).toBeNull();
    expect(screen.queryByTestId("bar-reservation-checkin-r-held")).toBeNull();
  });

  it("列表与明细显示到店时间（北京时间）与释放原因中文", async () => {
    renderPage();
    await waitFor(() => expect(screen.queryByTestId("bar-reservation-row-r-released")).not.toBeNull(), { timeout: 3000 });
    const headers = Array.from(screen.getByTestId("bar-reservations-table").querySelectorAll("th")).map((th) => th.textContent);
    expect(headers).toEqual(expect.arrayContaining(["到店时间", "释放原因"]));
    const row = screen.getByTestId("bar-reservation-row-r-released");
    expect(row.textContent).toContain("2031年3月8日 20:30");
    expect(row.textContent).toContain("到店未达最低消费");
    expect(screen.getByTestId("bar-reservation-row-r-arrived").textContent).not.toContain("到店未达最低消费");

    fireEvent.click(row);
    const drawer = screen.getByTestId("row-detail-drawer");
    expect(drawer.textContent).toContain("到店时间");
    expect(drawer.textContent).toContain("释放原因到店未达最低消费");
    expect(drawer.textContent).not.toContain("arrived_min_spend_not_met");
  });
});
