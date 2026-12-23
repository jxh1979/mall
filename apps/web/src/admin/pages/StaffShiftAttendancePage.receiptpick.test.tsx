// 文件版本：V0.02
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { StaffShiftAttendancePage } from "./StaffShiftAttendancePage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 第十八批 CW 段第 445 条（BSM:1476「考勤打卡从领取工作手机开始算……」；ENUM:280「打卡方式」行「上班打卡以领取工作手机为开始……」；
// PGM:272「……涉及的人员与角色，都必须可点击、可追溯」；PGM:581；第十八批裁决 100）：445-R1 查询领取事件的员工从可排员工清单选，其后另列停岗、离职员工并标注，
// 考勤表、明细与排班表写员工「姓名（账号）」和点位名，已离职员工与已停用点位照写名称（取名读带 include_inactive=true 的清单）；
// 445-R2 核时的原班次按核实的实际领取时刻，从该员工前后 12 小时的班次里选（不按未核实的手机记录时间）。走真实 AdminApi（文本体响应）。
const STAFF = [{ user_id: "usr_a", name: "张三" }, { user_id: "usr_b", name: "李四" }];
const POINTS = [{ id: "spc-1", space_name: "一号服务区" }];

function listEnvelope(items: unknown[]): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data: { items, page: 1, page_size: 50, total: items.length } }),
    { status: 200, headers: { "content-type": "application/json" } });
}
function raw(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }), { status: 200, headers: { "content-type": "application/json" } });
}

let posts: Array<{ url: string; body: Record<string, unknown> }> = [];
let urls: string[] = [];
let attendanceRows: unknown[] = [];
let receiptRows: unknown[] = [];
let reviewRows: unknown[] = [];
let userShifts: unknown[] = [];
let dayShifts: unknown[] = [];
let staffHistory: unknown[] = STAFF;
let pointHistory: unknown[] = POINTS;

function renderPage() {
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    urls.push(url);
    if ((init?.method ?? "GET").toUpperCase() === "POST") {
      posts.push({ url, body: JSON.parse(String(init?.body ?? "{}")) as Record<string, unknown> });
      return Promise.resolve(raw({ id: "review-2", review_id: "approval-2", status: "pending", shift_id: "sh-1", actual_at: "2099-01-01T01:05:00Z" }));
    }
    // 带 include_inactive=true 的取名清单须先于下面两支匹配（否则被不带参数的分支先命中）。
    if (url.includes("/staff/shift-staff-options?include_inactive=true")) return Promise.resolve(listEnvelope(staffHistory));
    if (url.includes("/staff/shift-point-options?include_inactive=true")) return Promise.resolve(listEnvelope(pointHistory));
    if (url.includes("/staff/shift-staff-options")) return Promise.resolve(listEnvelope(STAFF));
    if (url.includes("/staff/shift-point-options")) return Promise.resolve(listEnvelope(POINTS));
    if (url.includes("/staff/shifts?user_id=")) return Promise.resolve(listEnvelope(userShifts));
    if (url.includes("/staff/shifts?date=")) return Promise.resolve(listEnvelope(dayShifts));
    if (url.endsWith("/reviews")) return Promise.resolve(listEnvelope(reviewRows));
    if (url.includes("/staff/attendance/receipt-events")) return Promise.resolve(listEnvelope(receiptRows));
    if (url.includes("/staff/attendance?")) return Promise.resolve(listEnvelope(attendanceRows));
    return Promise.resolve(listEnvelope([]));
  }));
  const props: AdminPageProps = {
    api: new AdminApi("test-token"),
    user: { id: "u1", username: "主管", accountType: "staff" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: { status: "ready", value: { grants: [], denies: [], wildcard: true } } as EffectivePermissionsState,
  };
  render(<StaffShiftAttendancePage {...props} />);
}

const optionTexts = (element: HTMLElement | null) => (element instanceof HTMLSelectElement ? Array.from(element.options).map((o) => o.textContent) : []);
const cells = (testId: string) => Array.from(screen.queryByTestId(testId)?.querySelectorAll("td") ?? []).map((td) => td.textContent);
const label = (shift: { start_at: string; end_at: string }) => new Date(shift.start_at).toLocaleString("zh-CN", { hour12: false })
  + " 至 " + new Date(shift.end_at).toLocaleString("zh-CN", { hour12: false });

describe("StaffShiftAttendancePage 领取事件与考勤按姓名、核时原班次按实际领取时刻选（第 445 条）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    posts = [];
    urls = [];
    attendanceRows = [];
    receiptRows = [];
    reviewRows = [];
    userShifts = [];
    dayShifts = [];
    staffHistory = STAFF;
    pointHistory = POINTS;
    window.history.replaceState({}, "", "/admin/staff/shifts");
  });

  it("查询领取事件的员工从可排员工清单选，选中员工按其编号查询", async () => {
    renderPage();
    await waitFor(() => expect(urls.some((u) => u.includes("/api/v1/staff/shift-staff-options"))).toBe(true));
    await waitFor(() => expect(optionTexts(screen.queryByTestId("receipt-user-select"))).toEqual(["本人", "张三（usr_a）", "李四（usr_b）"]));
    fireEvent.change(screen.getByTestId("receipt-user-select"), { target: { value: "usr_b" } });
    fireEvent.click(screen.getByText("查看领取事件"));
    await waitFor(() => expect(urls.some((u) => u.includes("/api/v1/staff/attendance/receipt-events?user_id=usr_b"))).toBe(true));
  });

  it("考勤表员工列写「姓名（账号）」、点位列写点位名，明细同样，不显示点位编号", async () => {
    attendanceRows = [{ id: "att-1", user_id: "usr_a", space_id: "spc-1", punch_type: "check_in" }];
    renderPage();
    await waitFor(() => expect(urls.some((u) => u.includes("/api/v1/staff/shift-point-options"))).toBe(true));
    await waitFor(() => expect(cells("attendance-row-att-1")[0]).toBe("张三（usr_a）"));
    await waitFor(() => expect(cells("attendance-row-att-1")[5]).toBe("一号服务区"));
    const row = screen.getByTestId("attendance-row-att-1").textContent ?? "";
    expect(row).toContain("张三（usr_a）");
    expect(row).not.toContain("spc-1");
    fireEvent.click(screen.getByTestId("attendance-row-att-1"));
    const drawer = screen.getByTestId("row-detail-drawer").textContent ?? "";
    expect(drawer).toContain("考勤明细 · 张三（usr_a）");
    expect(drawer).toContain("一号服务区");
    expect(drawer).toContain("张三（usr_a）");
    expect(drawer).not.toContain("spc-1");
  });

  it("核时原班次按核实的实际领取时刻从该员工前后 12 小时的班次里选，不按手机记录时间", async () => {
    receiptRows = [{ id: "event-1", user_id: "usr_a", device_id: "phone", shift_id: null, status: "pending_review",
      observed_at: new Date("2099-01-09T03:00").toISOString(), method: "charging_disconnect" }];
    const sh1 = { id: "sh-1", user_id: "usr_a", start_at: new Date("2099-01-01T09:00").toISOString(), end_at: new Date("2099-01-01T17:00").toISOString() };
    const sh2 = { id: "sh-2", user_id: "usr_a", start_at: new Date("2099-01-04T09:00").toISOString(), end_at: new Date("2099-01-04T17:00").toISOString() };
    userShifts = [sh1, sh2];
    renderPage();
    await waitFor(() => expect(urls.some((u) => u.includes("/api/v1/staff/shift-staff-options"))).toBe(true));
    fireEvent.click(screen.getByText("查看领取事件"));
    await waitFor(() => expect(screen.queryByText("提交实际时间核实")).not.toBeNull());
    fireEvent.click(screen.getByText("提交实际时间核实"));
    await waitFor(() => expect(urls.some((u) => u.includes("/api/v1/staff/shifts?user_id=usr_a"))).toBe(true));
    expect(screen.getByLabelText("实际领取时间核实").textContent).toContain("员工：张三（usr_a）");
    expect(optionTexts(screen.getByTestId("receipt-review-shift"))).toEqual(["请先填写核实的实际领取时间"]);
    fireEvent.change(screen.getByLabelText("核实的实际领取时间"), { target: { value: "2099-01-01T09:05" } });
    await waitFor(() => expect(optionTexts(screen.getByTestId("receipt-review-shift"))).toEqual(["请选择原班次", label(sh1)]));
    fireEvent.change(screen.getByLabelText("原班次"), { target: { value: "sh-1" } });
    fireEvent.change(screen.getByLabelText("补证原因"), { target: { value: "离线领取未校准时间" } });
    fireEvent.change(screen.getByLabelText("实际交接核实事实"), { target: { value: "核对原领用登记与交接人员" } });
    fireEvent.click(screen.getByText("提交上一级核时审批"));
    await waitFor(() => expect(posts).toHaveLength(1));
    expect(posts[0]?.url).toContain("/api/v1/staff/attendance/receipt-events/event-1/review");
    expect(posts[0]?.body).toMatchObject({ shift_id: "sh-1", actual_at: new Date("2099-01-01T09:05").toISOString() });
  });

  it("核时查询下拉另列停岗、离职员工并标注，写姓名（账号），选中离职员工可查可核", async () => {
    staffHistory = [...STAFF, { user_id: "usr_c", name: "王五", employment_status: "departed" },
      { user_id: "usr_d", name: "赵六", employment_status: "suspended" }, { user_id: "usr_e", name: "孙七", employment_status: null }];
    receiptRows = [{ id: "event-3", user_id: "usr_c", device_id: "phone", shift_id: null, status: "pending_review",
      observed_at: new Date("2099-01-09T03:00").toISOString(), method: "charging_disconnect" }];
    renderPage();
    await waitFor(() => expect(urls.some((u) => u.includes("/api/v1/staff/shift-staff-options"))).toBe(true));
    await waitFor(() => expect(optionTexts(screen.queryByTestId("receipt-user-select")))
      .toEqual(["本人", "张三（usr_a）", "李四（usr_b）", "王五（usr_c），已离职", "赵六（usr_d），已停岗"]));
    fireEvent.change(screen.getByTestId("receipt-user-select"), { target: { value: "usr_c" } });
    fireEvent.click(screen.getByText("查看领取事件"));
    await waitFor(() => expect(urls.some((u) => u.includes("/api/v1/staff/attendance/receipt-events?user_id=usr_c"))).toBe(true));
    await waitFor(() => expect(screen.queryByText("提交实际时间核实")).not.toBeNull());
    fireEvent.click(screen.getByText("提交实际时间核实"));
    await waitFor(() => expect(screen.queryByLabelText("实际领取时间核实")?.textContent).toContain("员工：王五（usr_c）"));
  });

  // 第十八批 ER 段第 560 条 560-R1（PGM:272「可点击、可追溯」）：班次写起止时间，编号括在后面，与同页核时下拉同一写法。
  it("领取事件表的班次写起止时间并括注编号，未关联班次写「待确认」，查不到班次的照写编号", async () => {
    const night = { start_at: "2026-11-05T14:00:00Z", end_at: "2026-11-05T22:00:00Z" };
    receiptRows = [{ id: "event-4", user_id: "usr_a", device_id: "phone", shift_id: "shf_1", shift_start_at: night.start_at, shift_end_at: night.end_at, status: "accepted", method: "nfc" },
      { id: "event-5", user_id: "usr_a", device_id: "phone", shift_id: null, status: "accepted", method: "nfc" },
      { id: "event-6", user_id: "usr_a", device_id: "phone", shift_id: "shf_gone", status: "accepted", method: "nfc" }];
    renderPage();
    fireEvent.click(await screen.findByText("查看领取事件"));
    await waitFor(() => expect(Array.from(screen.queryByLabelText("工作手机领取事件")?.querySelectorAll("tbody tr") ?? []).map((row) => row.children[2]?.textContent))
      .toEqual([label(night) + "（shf_1）", "待确认", "shf_gone"]));
  });

  it("核时审批历史的班次写起止时间并括注编号", async () => {
    const night = { start_at: "2026-11-05T14:00:00Z", end_at: "2026-11-05T22:00:00Z" };
    receiptRows = [{ id: "event-4", user_id: "usr_a", device_id: "phone", shift_id: null, status: "pending_review", method: "nfc" }];
    reviewRows = [{ id: "review-1", review_id: "approval-1", status: "pending", shift_id: "shf_1", shift_start_at: night.start_at, shift_end_at: night.end_at,
      actual_at: "2026-11-05T14:05:00Z", reason: "离线领取", handover_evidence: "已核对" }];
    renderPage();
    fireEvent.click(await screen.findByText("查看领取事件"));
    fireEvent.click(await screen.findByText("核时审批历史"));
    await waitFor(() => expect(screen.queryByLabelText("核时审批历史")?.textContent).toContain("班次：" + label(night) + "（shf_1）；"));
  });

  // 第十八批 ER 段第 561 条 561-R2（BSM:1144「派驻到某家酒吧工作期间，由该酒吧负责排班、现场考勤和履约调度」）。
  it("派驻已结束的员工出现在核时查询下拉并标注，选中可查；排班下拉里没有他", async () => {
    staffHistory = [...STAFF, { user_id: "usr_e", name: "孙七", employment_status: null, dispatch_ended: true }];
    renderPage();
    await waitFor(() => expect(optionTexts(screen.queryByTestId("receipt-user-select")))
      .toEqual(["本人", "张三（usr_a）", "李四（usr_b）", "孙七（usr_e）（派驻已结束）"]));
    fireEvent.change(screen.getByTestId("receipt-user-select"), { target: { value: "usr_e" } });
    fireEvent.click(screen.getByText("查看领取事件"));
    await waitFor(() => expect(urls.some((u) => u.includes("/api/v1/staff/attendance/receipt-events?user_id=usr_e"))).toBe(true));
    fireEvent.click(screen.getByTestId("shift-create-open"));
    await waitFor(() => expect(optionTexts(screen.queryByTestId("shift-user-select"))).toEqual(["请选择员工", "张三（usr_a）", "李四（usr_b）"]));
  });

  it("已离职员工与已停用点位在考勤表、明细与排班表照写名称", async () => {
    staffHistory = [...STAFF, { user_id: "usr_c", name: "王五", employment_status: "departed" }];
    pointHistory = [...POINTS, { id: "spc-2", space_name: "二号服务区" }];
    attendanceRows = [{ id: "att-2", user_id: "usr_c", space_id: "spc-2", punch_type: "check_in" }];
    dayShifts = [{ id: "sh-9", user_id: "usr_c", start_at: "2026-07-05T01:00:00Z", end_at: "2026-07-05T10:00:00Z",
      point_space_ids: ["spc-2"], created_by: "other" }];
    renderPage();
    await waitFor(() => expect(urls.some((u) => u.includes("/api/v1/staff/shift-point-options"))).toBe(true));
    await waitFor(() => expect([cells("attendance-row-att-2")[0], cells("attendance-row-att-2")[5]]).toEqual(["王五（usr_c）", "二号服务区"]));
    await waitFor(() => expect([cells("shift-row-sh-9")[0], cells("shift-row-sh-9")[3]]).toEqual(["王五（usr_c）", "二号服务区"]));
    fireEvent.click(screen.getByTestId("attendance-row-att-2"));
    expect(screen.getByTestId("row-detail-drawer").textContent).toContain("考勤明细 · 王五（usr_c）");
  });
});
