// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";

import { AmusementSafetyPage } from "./AmusementSafetyPage";
import { AdminApi } from "../client/adminClient";
import type { EffectivePermissionsState } from "../types";

// 第十八批裁决 97⑨（答复 9「网页四样都能做」）、97⑭（答复 14「主管批准恢复营业」）、97⑮（答复 15「主管可以修改登记的设备」）：安全巡检页的事故区块——
// 列事故与设备故障（不列系统自动记的超容事件）、登记、处理、关闭、改登记设备、事故暂停后批准恢复营业。经真实后台客户端，假响应为文本体。
const PROJECTS = [{ id: "amuse-1", project_name: "旋转木马", open_status: "paused" }];
const DEVICES = [{ id: "dev-1", project_id: "amuse-1", device_code: "RIDE-1", name: "主转盘", status: "active" }];
const INCIDENTS = [
  { id: "inc-1", project_id: "amuse-1", device_id: null, incident_type: "fault", severity: "high", status: "created", title: "控制柜跳闸",
    description: "全线停机", occurred_at: "2026-12-04T01:00:00Z", evidence_attachment_ids: ["att-9"] },
  { id: "inc-2", project_id: "amuse-1", device_id: "RIDE-1", incident_type: "accident", severity: "high", status: "processing", title: "游客擦伤",
    description: "下车时擦伤", occurred_at: "2026-12-04T02:00:00Z", evidence_attachment_ids: [] },
  { id: "inc-3", project_id: "amuse-1", device_id: null, incident_type: "over_capacity", severity: "medium", status: "created", title: "超容自动记录",
    description: "在玩人数超过安全容量", occurred_at: "2026-12-04T03:00:00Z", evidence_attachment_ids: [] },
];
const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

function ok(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }), { status: 200, headers: { "content-type": "application/json" } });
}

function paged(items: unknown[]): Response {
  return ok({ items, page: 1, page_size: 50, total: items.length });
}

function renderPage(permissions: EffectivePermissionsState = ADMIN_PERMS) {
  const setActionResult = vi.fn();
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if (url.includes("/evidence/attachments/upload")) return Promise.resolve(ok({ id: "att-up-1", file_name: "scene.jpg" }));
    if ((init?.method ?? "GET") === "POST" && url.endsWith("/close")) {
      return Promise.resolve(new Response(JSON.stringify({ success: false, code: "STATE_CONFLICT", detail_code: "SINGLE_HAND_CLOSE_FORBIDDEN",
        message: "登记或处理过本单的人不能自己结案，须由其他人或最高权限关闭" }), { status: 409, headers: { "content-type": "application/json" } }));
    }
    if ((init?.method ?? "GET") === "POST") return Promise.resolve(ok(INCIDENTS.find((row) => url.includes(`/incidents/${row.id}/`)) ?? { id: "inc-new" }));
    if (url.endsWith("/api/v1/amusement/incidents")) return Promise.resolve(paged(INCIDENTS));
    if (url.endsWith("/amusement/projects/amuse-1/devices")) return Promise.resolve(paged(DEVICES));
    if (url.endsWith("/api/v1/amusement/projects")) return Promise.resolve(paged(PROJECTS));
    return Promise.resolve(paged([]));
  }));
  render(<AmusementSafetyPage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
    setActionResult={setActionResult} setGlobalError={vi.fn()} effectivePermissions={permissions} />);
  return setActionResult;
}

function posts(part: string) {
  return vi.mocked(globalThis.fetch).mock.calls.filter(([input, init]) => (init as RequestInit | undefined)?.method === "POST"
    && String(input).includes(part));
}

function jsonBody(call: unknown[]): Record<string, unknown> {
  return JSON.parse(String((call[1] as RequestInit).body)) as Record<string, unknown>;
}

async function rowsReady() {
  await waitFor(() => expect(screen.getByTestId("amusement-incident-row-inc-1")).toBeInTheDocument());
}

describe("AmusementIncidentSection 事故与设备故障", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it("列事故与设备故障，不列超容事件；设备故障设备为空显示「整个项目」、严重度「—」，事故显示四级中文", async () => {
    renderPage();
    await rowsReady();
    const fault = screen.getByTestId("amusement-incident-row-inc-1").textContent ?? "";
    expect(fault).toContain("设备故障");
    expect(fault).toContain("整个项目");
    expect(fault).toContain("—");
    expect(fault).toContain("已登记");
    const accident = screen.getByTestId("amusement-incident-row-inc-2").textContent ?? "";
    expect(accident).toContain("事故");
    expect(accident).toContain("阻断");
    expect(accident).toContain("处理中");
    expect(screen.queryByTestId("amusement-incident-row-inc-3")).toBeNull();
    expect(screen.queryByText("超容自动记录")).toBeNull();
  });

  it("登记设备故障：选整个项目、附照片，请求带项目、类型、渠道 web 与附件编号，不带严重度与未填的发生时刻", async () => {
    renderPage();
    await rowsReady();
    fireEvent.change(screen.getByTestId("amusement-incident-create-project"), { target: { value: "amuse-1" } });
    fireEvent.change(screen.getByTestId("amusement-incident-create-type"), { target: { value: "fault" } });
    expect(screen.queryByTestId("amusement-incident-create-severity")).toBeNull();
    await userEvent.upload(screen.getByTestId("amusement-incident-create-upload"), new File(["x"], "scene.jpg", { type: "image/jpeg" }));
    await waitFor(() => expect(screen.getByTestId("amusement-incident-create-upload-files").textContent).toContain("scene.jpg"));
    fireEvent.change(screen.getByTestId("amusement-incident-create-title"), { target: { value: "控制柜跳闸" } });
    fireEvent.change(screen.getByTestId("amusement-incident-create-description"), { target: { value: "全线停机" } });
    fireEvent.click(screen.getByTestId("amusement-incident-create-submit"));
    await waitFor(() => expect(posts("/api/v1/amusement/incidents").length).toBe(1));
    const body = jsonBody(posts("/api/v1/amusement/incidents")[0]!);
    expect(body).toMatchObject({ project_id: "amuse-1", incident_type: "fault", reported_channel: "web", evidence_attachment_ids: ["att-up-1"],
      title: "控制柜跳闸", description: "全线停机" });
    expect(body).not.toHaveProperty("severity");
    expect(body).not.toHaveProperty("occurred_at");
    expect(body).not.toHaveProperty("device_id");
  });

  it("处理：选处理后状态并填说明，请求带 target_status 与 operator_note", async () => {
    renderPage();
    await rowsReady();
    fireEvent.click(screen.getByTestId("amusement-incident-process-inc-2"));
    fireEvent.change(screen.getByTestId("amusement-incident-act-status"), { target: { value: "resolved" } });
    fireEvent.change(screen.getByTestId("amusement-incident-act-note"), { target: { value: "已送医并处理完毕" } });
    fireEvent.click(screen.getByTestId("amusement-incident-act-submit"));
    await waitFor(() => expect(posts("/incidents/inc-2/actions").length).toBe(1));
    expect(jsonBody(posts("/incidents/inc-2/actions")[0]!)).toMatchObject({ target_status: "resolved", operator_note: "已送医并处理完毕" });
  });

  it("关闭：二次确认后提交，后端 409 的中文提示原样显示", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    renderPage();
    await rowsReady();
    fireEvent.click(screen.getByTestId("amusement-incident-close-inc-2"));
    fireEvent.change(screen.getByTestId("amusement-incident-act-note"), { target: { value: "已处理完毕" } });
    fireEvent.click(screen.getByTestId("amusement-incident-act-submit"));
    await waitFor(() => expect(screen.getByTestId("amusement-incident-error").textContent).toContain("登记或处理过本单的人不能自己结案"));
    expect(window.confirm).toHaveBeenCalled();
    expect(jsonBody(posts("/incidents/inc-2/close")[0]!)).toMatchObject({ resolution: "已处理完毕" });
  });

  it("设备故障改登记设备：选设备并填理由，发 device-change", async () => {
    renderPage();
    await rowsReady();
    expect(screen.queryByTestId("amusement-incident-device-change-inc-2")).toBeNull();
    fireEvent.click(screen.getByTestId("amusement-incident-device-change-inc-1"));
    await waitFor(() => expect(screen.getByTestId("amusement-incident-act-device").textContent).toContain("RIDE-1"));
    fireEvent.change(screen.getByTestId("amusement-incident-act-device"), { target: { value: "RIDE-1" } });
    fireEvent.change(screen.getByTestId("amusement-incident-act-note"), { target: { value: "现场核实是主转盘故障" } });
    fireEvent.click(screen.getByTestId("amusement-incident-act-submit"));
    await waitFor(() => expect(posts("/incidents/inc-1/device-change").length).toBe(1));
    expect(jsonBody(posts("/incidents/inc-1/device-change")[0]!)).toMatchObject({ device_id: "RIDE-1", reason: "现场核实是主转盘故障" });
  });

  it("项目暂停中的阻断事故可批准恢复营业：理由空不发请求，填了发 approve-reopen（action=approve、reason）", async () => {
    renderPage();
    await rowsReady();
    expect(screen.queryByTestId("amusement-incident-reopen-inc-1")).toBeNull();
    fireEvent.click(screen.getByTestId("amusement-incident-reopen-inc-2"));
    fireEvent.click(screen.getByTestId("amusement-incident-act-submit"));
    await waitFor(() => expect(screen.getByTestId("amusement-incident-error").textContent).toContain("请填写恢复理由"));
    expect(posts("/approve-reopen")).toHaveLength(0);
    fireEvent.change(screen.getByTestId("amusement-incident-act-note"), { target: { value: "现场处理完毕，设备检查无问题" } });
    fireEvent.click(screen.getByTestId("amusement-incident-act-submit"));
    await waitFor(() => expect(posts("/incidents/inc-2/approve-reopen").length).toBe(1));
    expect(jsonBody(posts("/incidents/inc-2/approve-reopen")[0]!)).toMatchObject({ action: "approve", reason: "现场处理完毕，设备检查无问题" });
  });

  it("结果区：事故动作交出的严重度是四级中文「阻断」，不是共用码表的「高」（第十八批裁决 97⑬）", async () => {
    const setActionResult = renderPage();
    await rowsReady();
    fireEvent.click(screen.getByTestId("amusement-incident-process-inc-2"));
    fireEvent.change(screen.getByTestId("amusement-incident-act-note"), { target: { value: "已送医并处理完毕" } });
    fireEvent.click(screen.getByTestId("amusement-incident-act-submit"));
    await waitFor(() => expect(setActionResult).toHaveBeenCalledWith(expect.objectContaining({ action: "amusement_incident_processed" })));
    expect(setActionResult.mock.calls.at(-1)?.[0]).toMatchObject({ result: { id: "inc-2", severity: "阻断" } });
  });

  it("结果区：设备故障动作交出的结果不带严重度（第十八批裁决 97⑬ 故障不分级）", async () => {
    const setActionResult = renderPage();
    await rowsReady();
    fireEvent.click(screen.getByTestId("amusement-incident-device-change-inc-1"));
    fireEvent.change(screen.getByTestId("amusement-incident-act-note"), { target: { value: "现场核实是整个项目故障" } });
    fireEvent.click(screen.getByTestId("amusement-incident-act-submit"));
    await waitFor(() => expect(setActionResult).toHaveBeenCalledWith(expect.objectContaining({ action: "amusement_incident_device_changed" })));
    const shown = setActionResult.mock.calls.at(-1)?.[0] as { result: Record<string, unknown> };
    expect(shown.result).toMatchObject({ id: "inc-1", incidentType: "fault" });
    expect(shown.result).not.toHaveProperty("severity");
  });

  it("没有 amusement.incident.view 时整块不显示", async () => {
    renderPage({ status: "ready", value: { grants: ["amusement.safety_inspection.view"], denies: [], wildcard: false } });
    await waitFor(() => expect(screen.getByTestId("amusement-device-ledger")).toBeInTheDocument());
    await waitFor(() => expect(vi.mocked(globalThis.fetch).mock.calls.some(([input]) => String(input).endsWith("/api/v1/amusement/projects"))).toBe(true));
    expect(screen.queryByTestId("amusement-incidents")).toBeNull();
    expect(vi.mocked(globalThis.fetch).mock.calls.some(([input]) => String(input).endsWith("/api/v1/amusement/incidents"))).toBe(false);
  });
});
