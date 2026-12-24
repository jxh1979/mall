// 文件版本：V0.03
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { AdminApi } from "../client/adminClient";
import { FacilityWorkbenchPage } from "./FacilityWorkbenchPage";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState } from "../types";

// HP-F01（BSM「楼宇运营」告警条 L1417；2026-10-21 操作员裁决补充第 1 条）：告警/故障上报当场选优先级；当班接警人在「我的接警」
// 点「已收到并接手」才算明确接手；值守安排按班次登记角色与联系电话；未覆盖告警由专业处置人员记录判定。
const MINE = [{ id: "falm-1", equipmentId: "eq-1", alarmType: "elevator", priority: "urgent", status: "awaiting_takeover", responseDueAt: "2026-10-21T10:00:00Z", uncovered: true }];
const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

function makeApi(post: ReturnType<typeof vi.fn>): AdminApiClient {
  return {
    get: vi.fn(async (url: string) => (url.endsWith("/facility/alarms/mine") ? MINE : [])),
    getPaged: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 10 }),
    post,
    put: vi.fn().mockResolvedValue({}),
    patch: vi.fn().mockResolvedValue({}),
    delete: vi.fn().mockResolvedValue({}),
  } as unknown as AdminApiClient;
}

function renderPage(api: AdminApiClient, setGlobalError = vi.fn()) {
  const props = {
    api,
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError,
    effectivePermissions: ADMIN_PERMS,
    navigateTo: vi.fn(),
  } as unknown as AdminPageProps;
  render(<FacilityWorkbenchPage {...props} />);
}

describe("FacilityWorkbenchPage 设备接警（HP-F01）", () => {
  afterEach(() => {
    vi.restoreAllMocks();
    vi.unstubAllGlobals();
  });

  it("我的接警点「已收到并接手」→ POST take-over；查看列表本身不提交任何接手", async () => {
    const post = vi.fn(async () => ({}) as unknown);
    renderPage(makeApi(post));

    await waitFor(() => expect(screen.queryByTestId("facility-alarm-take-over-falm-1")).not.toBeNull());
    expect(post).not.toHaveBeenCalled();
    fireEvent.click(screen.getByTestId("facility-alarm-take-over-falm-1"));

    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/facility/alarms/falm-1/take-over", expect.any(Object)));
  });

  it("告警上报须当场选优先级：未选拒绝提交，选了随请求带 priority", async () => {
    const post = vi.fn(async () => ({}) as unknown);
    const setGlobalError = vi.fn();
    renderPage(makeApi(post), setGlobalError);

    await waitFor(() => expect(screen.queryByTestId("facility-equipment-status-priority")).not.toBeNull());
    fireEvent.change(screen.getByTestId("facility-equipment-status-id"), { target: { value: "eq-1" } });
    fireEvent.change(screen.getByTestId("facility-equipment-status"), { target: { value: "alarm" } });
    fireEvent.click(screen.getByTestId("facility-equipment-status-change"));
    await waitFor(() => expect(setGlobalError).toHaveBeenCalledWith(expect.stringContaining("优先级")));
    expect(post).not.toHaveBeenCalled();

    fireEvent.change(screen.getByTestId("facility-equipment-status-priority"), { target: { value: "urgent" } });
    fireEvent.click(screen.getByTestId("facility-equipment-status-change"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/facility/equipment/eq-1/status",
      expect.objectContaining({ status: "alarm", alarmSource: "manual", priority: "urgent" })));
  });

  it("值守安排提交经客户端转为 shift_id / duty_role / contact_phone 蛇形键", async () => {
    const fetchMock = vi.fn(async (url: string, _init?: RequestInit) => new Response(JSON.stringify({
      code: "OK", message: "ok", data: url.includes("/alarm-duties") && _init?.method === "POST" ? { id: "fadu-1" } : [],
    }), { status: 200, headers: { "content-type": "application/json" } }));
    vi.stubGlobal("fetch", fetchMock);
    renderPage(new AdminApi() as unknown as AdminApiClient);

    await waitFor(() => expect(screen.queryByTestId("facility-alarm-duty-shift")).not.toBeNull());
    fireEvent.change(screen.getByTestId("facility-alarm-duty-shift"), { target: { value: "shift-1" } });
    fireEvent.change(screen.getByTestId("facility-alarm-duty-role"), { target: { value: "backup" } });
    fireEvent.change(screen.getByTestId("facility-alarm-duty-phone"), { target: { value: "13800000000" } });
    fireEvent.click(screen.getByTestId("facility-alarm-duty-assign"));

    await waitFor(() => expect(fetchMock.mock.calls.some(([url, init]) => String(url).endsWith("/api/v1/facility/alarm-duties")
      && (init as RequestInit | undefined)?.method === "POST")).toBe(true));
    const [, init] = fetchMock.mock.calls.find(([url, req]) => String(url).endsWith("/api/v1/facility/alarm-duties")
      && (req as RequestInit | undefined)?.method === "POST")!;
    expect(JSON.parse(String((init as RequestInit).body))).toMatchObject({ shift_id: "shift-1", duty_role: "backup", contact_phone: "13800000000" });
  });

  it("未覆盖告警由专业处置人员记录判定 → POST disposition 带 judgement", async () => {
    const post = vi.fn(async () => ({}) as unknown);
    renderPage(makeApi(post));

    await waitFor(() => expect(screen.queryByTestId("facility-alarm-dispose-falm-1")).not.toBeNull());
    fireEvent.click(screen.getByTestId("facility-alarm-dispose-falm-1"));
    fireEvent.change(screen.getByTestId("facility-alarm-disposition-judgement"), { target: { value: "停用该梯，等维保到场" } });
    fireEvent.click(screen.getByTestId("facility-alarm-disposition-submit"));

    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/facility/alarms/falm-1/disposition",
      expect.objectContaining({ judgement: "停用该梯，等维保到场" })));
  });

  // 第 1100 条 1100-R9（BSM:521「未填写上下限的参数不得上线」；BSM:1386、BSM:1418 时限按类型×优先级配置）。
  it("1100-R9 告警响应时限漏填上下限不发请求；补齐后一起提交，矩阵写出上下限", async () => {
    const post = vi.fn(async (_url: string, body: unknown) => body);
    const setGlobalError = vi.fn();
    renderPage(makeApi(post), setGlobalError);
    await waitFor(() => expect(screen.queryByTestId("facility-alarm-policy-form")).not.toBeNull());
    fireEvent.change(screen.getByTestId("facility-alarm-policy-minutes"), { target: { value: "15" } });
    fireEvent.click(screen.getByTestId("facility-alarm-policy-save"));
    await waitFor(() => expect(setGlobalError).toHaveBeenCalledWith(expect.stringContaining("下限和上限")));
    expect(post).not.toHaveBeenCalled();

    fireEvent.change(screen.getByTestId("facility-alarm-policy-minutes-min"), { target: { value: "5" } });
    fireEvent.change(screen.getByTestId("facility-alarm-policy-minutes-max"), { target: { value: "60" } });
    fireEvent.click(screen.getByTestId("facility-alarm-policy-save"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/facility/alarms/policies",
      expect.objectContaining({ responseMinutes: 15, minResponseMinutes: 5, maxResponseMinutes: 60 })));
    await waitFor(() => expect(screen.getByTestId("facility-alarm-policies-table").textContent).toContain("15 分钟（5～60）"));
  });

  // 保存是整格覆盖：表单不预填时限和验收方，只补上下限就保存会把这一格原来的时限和验收方改掉。
  const setPolicy = (values: Record<string, string>) => Object.entries(values).forEach(([field, value]) =>
    fireEvent.change(screen.getByTestId(`facility-policy-${field}`), { target: { value } }));
  const POLICY_BOUNDS = { "response-min": "10", "response-max": "120", "handle-min": "60", "handle-max": "1440" };

  it("1100-R9 设施工单只补上下限、不填时限或验收方不发请求；填齐后一起提交，矩阵写出上下限", async () => {
    const post = vi.fn(async (_url: string, body: unknown) => body);
    const setGlobalError = vi.fn();
    renderPage(makeApi(post), setGlobalError);
    await waitFor(() => expect(screen.queryByTestId("facility-work-order-policy-form")).not.toBeNull());
    setPolicy(POLICY_BOUNDS);
    fireEvent.click(screen.getByTestId("facility-policy-save"));
    await waitFor(() => expect(setGlobalError).toHaveBeenLastCalledWith(expect.stringContaining("响应时限和它的下限和上限")));

    setPolicy({ response: "60" });
    fireEvent.click(screen.getByTestId("facility-policy-save"));
    await waitFor(() => expect(setGlobalError).toHaveBeenLastCalledWith(expect.stringContaining("处理时限和它的下限和上限")));

    setPolicy({ handle: "720" });
    fireEvent.click(screen.getByTestId("facility-policy-save"));
    await waitFor(() => expect(setGlobalError).toHaveBeenLastCalledWith("请选择验收方"));
    expect(post).not.toHaveBeenCalled();

    setPolicy({ "acceptance-by": "supervisor" });
    fireEvent.click(screen.getByTestId("facility-policy-save"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/facility/work-orders/policies", expect.objectContaining({
      responseMinutes: 60, minResponseMinutes: 10, maxResponseMinutes: 120, handleMinutes: 720, minHandleMinutes: 60, maxHandleMinutes: 1440,
      acceptanceBy: "supervisor" })));
    await waitFor(() => expect(screen.getByTestId("facility-work-order-policy-repair-normal").textContent).toContain("60（10～120） / 720（60～1440）"));
  });

  it.each([["类型", "type", "cleaning"], ["优先级", "priority", "high"]])("1100-R9 设施工单保存一格后换%s，上一格填的不带过去，直接点保存不发请求", async (_label, field, value) => {
    const post = vi.fn(async (_url: string, body: unknown) => body);
    const setGlobalError = vi.fn();
    renderPage(makeApi(post), setGlobalError);
    await waitFor(() => expect(screen.queryByTestId("facility-work-order-policy-form")).not.toBeNull());
    setPolicy({ ...POLICY_BOUNDS, response: "60", handle: "720", "acceptance-by": "supervisor" });
    fireEvent.click(screen.getByTestId("facility-policy-save"));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));

    setPolicy({ [field]: value });
    for (const input of ["response", "handle", "acceptance-by", ...Object.keys(POLICY_BOUNDS)]) {
      expect((screen.getByTestId(`facility-policy-${input}`) as HTMLInputElement).value).toBe("");
    }
    fireEvent.click(screen.getByTestId("facility-policy-save"));
    await waitFor(() => expect(setGlobalError).toHaveBeenLastCalledWith(expect.stringContaining("响应时限和它的下限和上限")));
    expect(post).toHaveBeenCalledTimes(1);
  });

  // OBS-13-06（PGM L823「告警来源支持人工上报与远程/物联自动采集两种」）：后台是员工人工上报，不提供物联网来源手选。
  it("告警上报不提供物联网来源，固定按手工提交", async () => {
    renderPage(makeApi(vi.fn(async () => ({}) as unknown)));

    await waitFor(() => expect(screen.queryByTestId("facility-equipment-status-form")).not.toBeNull());
    expect(screen.queryByTestId("facility-equipment-alarm-source")).toBeNull();
    expect(screen.getByTestId("facility-equipment-status-form").textContent).not.toContain("物联网");
  });
});
