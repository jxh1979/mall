// 文件版本：V0.08
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { MerchantZoneStaffVehiclesPage, ParkingWorkbenchPage } from "./ParkingWorkbenchPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// HP-P01（BSM「停车场」L1434～L1438）：参数按项目、值与上下限同配；人工放行记原因与车牌，免费／减免须指定物业主管审批。
function envelope(data: unknown, status = 200): Response {
  return new Response(JSON.stringify(status === 200 ? { success: true, code: "OK", message: "success", data }
    : { success: false, code: "CONFLICT", detail_code: "PARKING_POLICY_NOT_CONFIGURED", message: "该项目尚未配置停车业务参数" }),
  { status, headers: { "content-type": "application/json" } });
}

function fetchCalls(): unknown[][] {
  return (globalThis.fetch as unknown as { mock: { calls: unknown[][] } }).mock.calls;
}

function sent(method: string, path: string): Record<string, unknown> | null {
  const call = fetchCalls().find((c) => String(c[0]).includes(path) && (c[1] as { method?: string })?.method === method);
  return call ? (JSON.parse(String((call[1] as { body: string }).body)) as Record<string, unknown>) : null;
}

function props(grants?: string[]): AdminPageProps {
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if (url.includes("/platform/projects")) return Promise.resolve(envelope([{ id: "proj-1", name: "一号综合体" }]));
    if (url.includes("/parking/policies/") && (init?.method ?? "GET") === "GET") return Promise.resolve(envelope(null, 409));
    if (url.includes("/parking/overview")) return Promise.resolve(envelope({ project_id: "proj-1", occupancy: null, sessions: [] }));
    if (url.includes("/parking/vouchers")) return Promise.resolve(envelope({ items: url.includes("issued_date=") ? VOUCHERS.slice(0, 1) : VOUCHERS, page: 1, page_size: 5, total: 5 }));
    // 第 9 条：三个登记列表按后端 PageResponse 原样回（蛇形键分页信封），不再回空 items。
    if (url.includes("/parking/monthly-vehicles")) return Promise.resolve(envelope({ items: MONTHLY, page: 1, page_size: 1, total: 1 }));
    if (url.includes("/parking/staff-vehicles") && (init?.method ?? "GET") === "GET") return Promise.resolve(envelope({ items: STAFF, page: 1, page_size: 1, total: 1 }));
    if (url.includes("/parking/manual-releases") && (init?.method ?? "GET") === "GET") return Promise.resolve(envelope({ items: RELEASES, page: 1, page_size: 1, total: 1 }));
    if (url.includes("/parking/")) return Promise.resolve(envelope({ items: [], page: 1, page_size: 0, total: 0 }));
    return Promise.resolve(envelope([]));
  }));
  const perms: EffectivePermissionsState = { status: "ready", value: { grants: grants ?? [], denies: [], wildcard: !grants } };
  return { api: new AdminApi("t"), user: { id: "u1", username: "admin", accountType: "platform_admin" }, setActionResult: vi.fn(),
    setGlobalError: vi.fn(), effectivePermissions: perms, navigateTo: vi.fn() };
}

// 后端停车抵免券台账形状（蛇形键，第 886、1186 条）：开台获赠的按次、没有分钟——已用、没用过、过了入场时限各一张；
// 积分兑换一张已发放、花钱购买的一张退了款。
const VOUCHERS = [
  { id: "vi-1", issued_at: "2026-10-20T14:00:00Z", customer_id: "cus-1", source_type: "parking_open_gift", credit_minutes: null, status: "redeemed",
    revoke_reason: null, expires_at: "2026-10-21T14:00:00Z", free_until: "2026-10-21T13:00:00Z", plate_no: "粤A12345", temp_code: null, used_at: "2026-10-20T18:00:00Z", offset_hours: 2,
    bearer_name: "一号酒吧", settlement_cent: 1600, cost_month: "2026-10-01", settled: false },
  { id: "vi-2", issued_at: "2026-10-20T10:00:00Z", customer_id: "cus-2", source_type: "points_redemption", credit_minutes: 120, status: "issued",
    revoke_reason: null, expires_at: null, plate_no: null, temp_code: null, used_at: null, offset_hours: null, bearer_name: "全国积分结算中心",
    settlement_cent: 1600, cost_month: null, settled: false },
  { id: "vi-3", issued_at: "2026-10-20T09:00:00Z", customer_id: "cus-3", source_type: "purchase", credit_minutes: 120, status: "revoked",
    revoke_reason: "客人申请退款", expires_at: null, plate_no: null, temp_code: null, used_at: null, offset_hours: null, bearer_name: null,
    settlement_cent: null, cost_month: null, settled: false },
  { id: "vi-4", issued_at: "2026-10-20T14:00:00Z", customer_id: "cus-4", source_type: "parking_open_gift", credit_minutes: null, status: "issued",
    revoke_reason: null, expires_at: "2026-10-21T14:00:00Z", free_until: null, plate_no: null, temp_code: null, used_at: null, offset_hours: null,
    bearer_name: "一号酒吧", settlement_cent: null, cost_month: null, settled: false },
  { id: "vi-5", issued_at: "2026-10-18T14:00:00Z", customer_id: "cus-5", source_type: "parking_open_gift", credit_minutes: null, status: "expired",
    revoke_reason: null, expires_at: "2026-10-19T14:00:00Z", free_until: null, plate_no: null, temp_code: null, used_at: null, offset_hours: null,
    bearer_name: "一号酒吧", settlement_cent: null, cost_month: null, settled: false },
];

// 后端 ParkingService.Vehicle／ParkingReleaseService.Release 的蛇形键形状。
const MONTHLY = [{ id: "pv-1", project_id: "proj-1", contract_id: "ct-1", user_id: null, owner_merchant_id: "m-1", plate_no: "粤A00001",
  status: "active", registered_by: "u1", registered_at: "2026-10-20T02:00:00Z", revoked_at: null }];
const STAFF = [{ id: "pv-2", project_id: "proj-1", contract_id: null, user_id: "staff-9", owner_merchant_id: "m-1", plate_no: "粤B00002",
  status: "active", registered_by: "m-admin", registered_at: "2026-10-20T03:00:00Z", revoked_at: null }];
const RELEASES = [{ id: "pr-1", project_id: "proj-1", session_id: null, plate_no: "粤C00003", release_reason: "recognition_failed", reason: "车牌污损",
  operator_id: "guard-1", operator_shift_id: null, released_at: "2026-10-20T04:00:00Z", waive_type: "none", reduction_cent: null, review_id: null,
  status: "released", risk_alert_id: "ra-1" }];

const FIELDS: Array<[string, string]> = [
  ["免费时长（分钟）", "30"], ["超出后每小时费率（元）", "5"], ["每日封顶（元）", "30"], ["离场宽限时限（分钟）", "15"],
  ["每张停车抵免券抵扣时长（分钟）", "120"], ["兑换所需积分", "500"], ["购买售价（元）", "20"], ["员工车辆优惠（%，100＝免费）", "50"],
];

describe("ParkingWorkbenchPage", () => {
  afterEach(() => vi.unstubAllGlobals());

  // 第十八批裁决第 7 条「不设出厂值」：未配置提示须写明本项目配齐八项才能用，不得再说出厂默认值以后补定。
  it("unconfiguredNoticeHasNoFactoryDefault：参数未配置（409）时提示须本项目配齐八项，不提出厂默认值补定", async () => {
    render(<ParkingWorkbenchPage {...props()} />);
    await waitFor(() => expect(screen.queryByTestId("parking-policy-unconfigured")?.textContent).toContain("本项目尚未配置停车业务参数"));
    const notice = screen.getByTestId("parking-policy-unconfigured").textContent ?? "";
    expect(notice).toContain("配齐八项参数");
    expect(document.body.textContent).not.toContain("实施前补定");
  });

  it("policyTabRequiresBoundsBeforeSubmit：八项值与上下限缺一不能提交，填齐后按分与万分比 PUT 蛇形键", async () => {
    render(<ParkingWorkbenchPage {...props()} />);
    await waitFor(() => expect(FIELDS.map(([label]) => label).filter((label) => !screen.queryByLabelText(label))).toEqual([]));
    for (const [label, value] of FIELDS) {
      fireEvent.change(screen.getByLabelText(`${label}`), { target: { value } });
      fireEvent.change(screen.getByLabelText(`${label}下限`), { target: { value: "0" } });
      if (label !== "购买售价（元）") fireEvent.change(screen.getByLabelText(`${label}上限`), { target: { value: "1000" } });
    }
    fireEvent.click(screen.getByTestId("parking-policy-save"));
    await waitFor(() => expect(screen.getByTestId("parking-policy-error").textContent).toContain("须同时填写值及上下限：购买售价（元）上限"));
    expect(sent("PUT", "/parking/policies/proj-1")).toBeNull();
    expect(screen.queryByLabelText(/门槛/)).toBeNull();

    fireEvent.change(screen.getByLabelText("购买售价（元）上限"), { target: { value: "100" } });
    fireEvent.change(screen.getByLabelText("员工车辆优惠（%，100＝免费）上限"), { target: { value: "100" } });
    fireEvent.click(screen.getByTestId("parking-policy-save"));
    await waitFor(() => expect(sent("PUT", "/parking/policies/proj-1")).not.toBeNull());
    expect(sent("PUT", "/parking/policies/proj-1")).toMatchObject({
      free_minutes: 30, free_minutes_min: 0, free_minutes_max: 1000,
      hourly_rate_cent: 500, daily_cap_cent: 3000, credit_minutes: 120,
      voucher_points_cost: 500, voucher_points_cost_max: 1000, voucher_price_cent: 2000, voucher_price_cent_max: 10000, staff_discount_bp: 5000, staff_discount_bp_max: 10000,
    });
  });

  // 1091-R12（BSM L1434 入出场由停车系统回传）：接口编号随参数一起存，已绑的回显；清空＝不改原绑定，不提交空值。
  it("停车系统接口编号回显已绑的，改后随参数提交，留空不提交", async () => {
    const p = props();
    const original = globalThis.fetch as unknown as (input: RequestInfo | URL, init?: RequestInit) => Promise<Response>;
    const policy: Record<string, unknown> = { project_id: "proj-1", vendor_endpoint_key: "park-a" };
    for (const name of ["free_minutes", "hourly_rate_cent", "daily_cap_cent", "exit_grace_minutes", "credit_minutes", "voucher_points_cost",
      "voucher_price_cent", "staff_discount_bp"]) {
      Object.assign(policy, { [name]: 100, [`${name}_min`]: 0, [`${name}_max`]: 10000 });
    }
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) =>
      String(input).includes("/parking/policies/") ? Promise.resolve(envelope(policy)) : original(input, init)));
    render(<ParkingWorkbenchPage {...p} />);
    await waitFor(() => expect((screen.queryByLabelText("停车系统接口编号") as HTMLInputElement | null)?.value).toBe("park-a"));
    fireEvent.change(screen.getByLabelText("停车系统接口编号"), { target: { value: " park-b " } });
    fireEvent.click(screen.getByTestId("parking-policy-save"));
    await waitFor(() => expect(sent("PUT", "/parking/policies/proj-1")).toMatchObject({ vendor_endpoint_key: "park-b", free_minutes: 100,
      voucher_points_cost: 100, voucher_price_cent: 100 }));
    await waitFor(() => expect((screen.getByLabelText("停车系统接口编号") as HTMLInputElement).value).toBe("park-a"));
    fetchCalls().length = 0;
    fireEvent.change(screen.getByLabelText("停车系统接口编号"), { target: { value: "" } });
    fireEvent.click(screen.getByTestId("parking-policy-save"));
    await waitFor(() => expect(sent("PUT", "/parking/policies/proj-1")).not.toBeNull());
    expect(sent("PUT", "/parking/policies/proj-1")).not.toHaveProperty("vendor_endpoint_key");
  });

  it("人工放行：申请减免须填金额与物业主管，POST 带原因、车牌与最终审批人", async () => {
    render(<ParkingWorkbenchPage {...props()} />);
    await waitFor(() => expect(screen.queryByTestId("parking-policy-form")).not.toBeNull());
    fireEvent.click(screen.getByRole("tab", { name: "人工放行" }));
    await waitFor(() => expect(screen.queryByTestId("parking-release-form")).not.toBeNull());
    fireEvent.change(screen.getByLabelText("车牌"), { target: { value: "粤A12345" } });
    fireEvent.change(screen.getByLabelText("放行原因"), { target: { value: "fee_dispute" } });
    fireEvent.change(screen.getByLabelText("核对说明"), { target: { value: "客人称已缴" } });
    fireEvent.change(screen.getByLabelText("免费或减免"), { target: { value: "reduction" } });
    fireEvent.change(screen.getByLabelText("减免金额（元）"), { target: { value: "5" } });
    fireEvent.change(screen.getByLabelText("审批的物业主管账号"), { target: { value: "boss-1" } });
    fireEvent.click(screen.getByTestId("parking-release-save"));
    await waitFor(() => expect(sent("POST", "/parking/manual-releases")).not.toBeNull());
    expect(sent("POST", "/parking/manual-releases")).toMatchObject({ project_id: "proj-1", plate_no: "粤A12345",
      release_reason: "fee_dispute", reason: "客人称已缴", waive_type: "reduction", reduction_cent: 500, final_approver_id: "boss-1" });
  });

  // 第 886 条（BSM:1437 三种来源、赠券成本由酒吧承担、兑换券按积分兑换规则结算；规矩 100 退款后券作废）：一行一张券，只按发券日期筛。
  it("停车抵免券台账：三种来源、承担方、状态与作废原因都是中文，可按发券日期筛", async () => {
    const p = { ...props(), reportViewedObjects: vi.fn() };
    render(<ParkingWorkbenchPage {...p} />);
    await waitFor(() => expect(screen.queryByRole("tab", { name: "停车抵免券台账" })).not.toBeNull());
    fireEvent.click(screen.getByRole("tab", { name: "停车抵免券台账" }));
    await waitFor(() => expect(screen.queryByTestId("parking-voucher-vi-1")).not.toBeNull());
    const cells = (id: string) => [...screen.getByTestId(`parking-voucher-${id}`).querySelectorAll("td")].map((td) => td.textContent);
    const time = (iso: string) => new Date(iso).toLocaleString("zh-CN", { hour12: false });
    // BSM:1437「获赠券按次数抵扣，一张抵一次停车」「最晚免费到赠送时间后满 24 小时」：用掉的写免费到几点，没用的写须在几点前入场。
    expect(cells("vi-4").slice(2, 6)).toEqual(["开台获赠", "抵一次停车", "已发放", `须在 ${time("2026-10-21T14:00:00Z")} 前入场`]);
    expect(cells("vi-5").slice(2, 6)).toEqual(["开台获赠", "抵一次停车", "已过入场时限", `须在 ${time("2026-10-19T14:00:00Z")} 前入场`]);
    expect(cells("vi-1")).toEqual([time("2026-10-20T14:00:00Z"), "cus-1", "开台获赠", "抵一次停车", "已核销", `免费到 ${time("2026-10-21T13:00:00Z")}`, "粤A12345",
      time("2026-10-20T18:00:00Z"), "2", "一号酒吧", "¥16.00", "2026年10月", "否"]);
    expect(cells("vi-2")).toEqual([time("2026-10-20T10:00:00Z"), "cus-2", "积分兑换", "120", "已发放", "不过期", "-", "-", "-", "全国积分结算中心", "¥16.00", "-", "否"]);
    expect(cells("vi-3").slice(2)).toEqual(["购买", "120", "已作废（客人申请退款）", "不过期", "-", "-", "-", "—", "-", "-", "—"]);
    await waitFor(() => expect(p.reportViewedObjects).toHaveBeenCalledWith("parking_voucher", expect.arrayContaining([expect.objectContaining({ id: "vi-1" })])));

    fireEvent.change(screen.getByLabelText("发券日期"), { target: { value: "2026-10-20" } });
    await waitFor(() => expect(screen.queryByTestId("parking-voucher-vi-3")).toBeNull());
    expect(fetchCalls().some((c) => String(c[0]).includes("/parking/vouchers?project_id=proj-1&issued_date=2026-10-20"))).toBe(true);
    expect(document.body.textContent).not.toMatch(/消费抵免|门槛/);
  });

  // 第 9 条（BSM L1437 月租车牌与员工车辆登记、L1448 人工放行留痕）：三个列表按接口分页信封真实形状列出已登记的行。
  it("月租车牌、员工车辆、人工放行：列表列出后端分页返回的登记行", async () => {
    render(<ParkingWorkbenchPage {...props()} />);
    await waitFor(() => expect(screen.queryByRole("tab", { name: "月租与员工车辆" })).not.toBeNull());
    fireEvent.click(screen.getByRole("tab", { name: "月租与员工车辆" }));
    await waitFor(() => expect(screen.getByTestId("parking-monthly-vehicles-table").textContent).toContain("粤A00001"));
    expect(screen.getByTestId("parking-monthly-vehicles-table").textContent).toContain("ct-1");
    await waitFor(() => expect(screen.getByTestId("parking-staff-vehicles-table").textContent).toContain("粤B00002"));
    expect(screen.getByTestId("parking-staff-vehicles-table").textContent).toContain("staff-9");
    fireEvent.click(screen.getByRole("tab", { name: "人工放行" }));
    await waitFor(() => expect(screen.getByTestId("parking-releases-table").textContent).toContain("粤C00003"));
    expect(screen.getByTestId("parking-releases-table").textContent).toContain("识别失败");
    expect(screen.getByTestId("parking-releases-table").textContent).toContain("已放行");
  });

  // 第十八批 GZ 段 1293-R1（BSM:1439 当班保安人工核对后放行）：各区块看各自的权限，没有权限的不显示、不请求。
  it("只有登记人工放行权限的保安：只看到人工放行，不请求参数、车辆和抵免券", async () => {
    render(<ParkingWorkbenchPage {...props(["parking.release.record"])} />);
    await waitFor(() => expect(screen.queryByTestId("parking-releases-table")?.textContent ?? "").toContain("粤C00003"));
    expect(screen.getAllByRole("tab").map((tab) => tab.textContent)).toEqual(["人工放行"]);
    expect(fetchCalls().map((c) => String(c[0])).filter((url) => /parking\/(policies|overview|vouchers|monthly-vehicles|staff-vehicles)/.test(url))).toEqual([]);
  });

  it("只有参数配置权限、看不了参数现值：写明没有权限查看，不说成还没配置", async () => {
    const p = props(["parking.config.manage"]);
    const base = globalThis.fetch;
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => String(input).includes("/parking/policies/")
      ? Promise.resolve(envelope(null, 403)) : base(input, init)));
    render(<ParkingWorkbenchPage {...p} />);
    await waitFor(() => expect(screen.queryByTestId("parking-policy-unconfigured")?.textContent ?? "").toContain("没有权限查看"));
    expect(screen.getByTestId("parking-policy-unconfigured").textContent).not.toContain("尚未配置");
    expect(screen.getAllByRole("tab").map((tab) => tab.textContent)).toEqual(["参数配置"]);
  });

  it("商户专区员工车辆：登记本商户员工车牌，POST 带项目、员工账号与车牌", async () => {
    const p = props();
    render(<MerchantZoneStaffVehiclesPage {...p} user={{ id: "m-admin", username: "m", accountType: "merchant_admin", organizationId: "proj-1", merchantId: "m-1" }} />);
    await waitFor(() => expect(screen.getByTestId("parking-staff-vehicles-table").textContent).toContain("粤B00002"));
    fireEvent.change(screen.getByLabelText("员工账号"), { target: { value: "staff-9" } });
    fireEvent.change(screen.getByLabelText("员工车牌"), { target: { value: "粤B99999" } });
    fireEvent.click(screen.getByTestId("parking-staff-vehicle-save"));
    await waitFor(() => expect(sent("POST", "/parking/staff-vehicles")).not.toBeNull());
    expect(sent("POST", "/parking/staff-vehicles")).toMatchObject({ project_id: "proj-1", user_id: "staff-9", plate_no: "粤B99999" });
  });
});
