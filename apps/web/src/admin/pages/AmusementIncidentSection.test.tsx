// 文件版本：V0.02
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";

import { AmusementSafetyPage } from "./AmusementSafetyPage";
import { AdminApi } from "../client/adminClient";
import { formatActionResult } from "../components/ActionResultView";
import type { EffectivePermissionsState } from "../types";

// 第十八批裁决 97⑨（答复 9「网页四样都能做」）、97⑭（答复 14「主管批准恢复营业」）、97⑮（答复 15「主管可以修改登记的设备」）：安全巡检页的事故区块——
// 列事故、设备故障与游客争议（不列系统自动记的超容事件）、登记、处理、关闭、改登记设备、事故暂停后批准恢复营业。经真实后台客户端，假响应为文本体。
const PROJECTS = [{ id: "amuse-1", project_name: "旋转木马", open_status: "paused" }];
const DEVICES = [{ id: "dev-1", project_id: "amuse-1", device_code: "RIDE-1", name: "主转盘", status: "active" }];
const INCIDENTS = [
  { id: "inc-1", project_id: "amuse-1", device_id: null, incident_type: "fault", severity: "high", status: "created", title: "控制柜跳闸",
    description: "全线停机", occurred_at: "2026-12-04T01:00:00Z", created_at: "2026-12-04T01:05:00Z", evidence_attachment_ids: ["att-9"],
    evacuation_required: true, onsite_people_count: 7, evacuated_at: "2026-12-04T01:12:00Z", evacuation_note: "停机后逐座引导离场" },
  { id: "inc-2", project_id: "amuse-1", device_id: "RIDE-1", incident_type: "accident", severity: "high", status: "processing", title: "游客擦伤",
    description: "下车时擦伤", occurred_at: "2026-12-04T02:00:00Z", evidence_attachment_ids: [] },
  { id: "inc-3", project_id: "amuse-1", device_id: null, incident_type: "over_capacity", severity: "medium", status: "created", title: "超容自动记录",
    description: "在玩人数超过安全容量", occurred_at: "2026-12-04T03:00:00Z", evidence_attachment_ids: [] },
  { id: "inc-4", project_id: "amuse-1", device_id: null, incident_type: "complaint", severity: "low", status: "created", title: "排队争执",
    description: "两位游客因插队争执", occurred_at: "2026-12-04T04:00:00Z", evidence_attachment_ids: [], evacuation_required: false },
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

describe("AmusementIncidentSection 事故、设备故障与游客争议", () => {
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
    expect(screen.queryByTestId("amusement-incident-create-evacuation")).not.toBeNull();
    fireEvent.change(screen.getByTestId("amusement-incident-create-evacuation"), { target: { value: "false" } });
    expect(screen.queryByTestId("amusement-incident-create-severity")).toBeNull();
    await userEvent.upload(screen.getByTestId("amusement-incident-create-upload"), new File(["x"], "scene.jpg", { type: "image/jpeg" }));
    await waitFor(() => expect(screen.getByTestId("amusement-incident-create-upload-files").textContent).toContain("scene.jpg"));
    fireEvent.change(screen.getByTestId("amusement-incident-create-title"), { target: { value: "控制柜跳闸" } });
    fireEvent.change(screen.getByTestId("amusement-incident-create-description"), { target: { value: "全线停机" } });
    fireEvent.click(screen.getByTestId("amusement-incident-create-submit"));
    await waitFor(() => expect(posts("/api/v1/amusement/incidents").length).toBe(1));
    const body = jsonBody(posts("/api/v1/amusement/incidents")[0]!);
    expect(body).toMatchObject({ project_id: "amuse-1", incident_type: "fault", reported_channel: "web", evidence_attachment_ids: ["att-up-1"],
      title: "控制柜跳闸", description: "全线停机", evacuation_required: false });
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

  // 第 474 条（BSM:1273「记录巡检、暂停、关闭、故障、超容和游客争议。」）
  it("列出游客争议：类型「游客争议」、严重度「—」；结果区的类型也写「游客争议」", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("amusement-incidents-table").textContent).toContain("排队争执"));
    const row = screen.getByTestId("amusement-incident-row-inc-4").textContent ?? "";
    expect(row).toContain("游客争议");
    expect(row).not.toContain("提醒");
    expect(screen.getByText("游乐事故、设备故障与游客争议")).toBeInTheDocument();
    expect(formatActionResult({ incidentType: "complaint" })).toBe("事件类型：游客争议");
  });

  it("登记游客争议：没有严重度与退场下拉，请求 incident_type=complaint 且不带这两项", async () => {
    renderPage();
    await rowsReady();
    await waitFor(() => expect(screen.getByTestId("amusement-incident-create-type").textContent).toContain("游客争议"));
    fireEvent.change(screen.getByTestId("amusement-incident-create-project"), { target: { value: "amuse-1" } });
    fireEvent.change(screen.getByTestId("amusement-incident-create-type"), { target: { value: "complaint" } });
    expect(screen.queryByTestId("amusement-incident-create-severity")).toBeNull();
    expect(screen.queryByTestId("amusement-incident-create-evacuation")).toBeNull();
    fireEvent.change(screen.getByTestId("amusement-incident-create-title"), { target: { value: "排队争执" } });
    fireEvent.change(screen.getByTestId("amusement-incident-create-description"), { target: { value: "两位游客因插队争执" } });
    fireEvent.click(screen.getByTestId("amusement-incident-create-submit"));
    await waitFor(() => expect(posts("/api/v1/amusement/incidents").length).toBe(1));
    const body = jsonBody(posts("/api/v1/amusement/incidents")[0]!);
    expect(body).toMatchObject({ project_id: "amuse-1", incident_type: "complaint", title: "排队争执" });
    expect(body).not.toHaveProperty("severity");
    expect(body).not.toHaveProperty("evacuation_required");
  });

  // 第 475 条（BSM:1264「发生需要组织退场的设备或项目故障时，须留存故障与阻断时刻、当时场内人数、应急处置经过、全部人员实际退出时刻……」）
  it("登记设备故障须选是否需要组织退场：没选不发请求；选「需要」还须填发生时刻，填了才发，带 evacuation_required=true 与 occurred_at", async () => {
    renderPage();
    await rowsReady();
    fireEvent.change(screen.getByTestId("amusement-incident-create-project"), { target: { value: "amuse-1" } });
    fireEvent.change(screen.getByTestId("amusement-incident-create-type"), { target: { value: "fault" } });
    fireEvent.change(screen.getByTestId("amusement-incident-create-title"), { target: { value: "控制柜跳闸" } });
    fireEvent.change(screen.getByTestId("amusement-incident-create-description"), { target: { value: "全线停机" } });
    fireEvent.click(screen.getByTestId("amusement-incident-create-submit"));
    await waitFor(() => expect(screen.queryByTestId("amusement-incident-error")?.textContent ?? "").toContain("请选择是否需要组织退场"));
    expect(posts("/api/v1/amusement/incidents")).toHaveLength(0);
    const occurred = screen.getByTestId("amusement-incident-create-occurred");
    expect(occurred.closest("label")?.textContent).toBe("发生时刻（不填即登记当时）");
    fireEvent.change(screen.getByTestId("amusement-incident-create-evacuation"), { target: { value: "true" } });
    fireEvent.click(screen.getByTestId("amusement-incident-create-submit"));
    await waitFor(() => expect(screen.queryByTestId("amusement-incident-error")?.textContent ?? "").toContain("需要组织退场的，请填写故障实际发生时刻"));
    expect(posts("/api/v1/amusement/incidents")).toHaveLength(0);
    expect(occurred.closest("label")?.textContent).toBe("发生时刻（必填）");
    fireEvent.change(occurred, { target: { value: "2026-12-04T09:00" } });
    fireEvent.click(screen.getByTestId("amusement-incident-create-submit"));
    await waitFor(() => expect(posts("/api/v1/amusement/incidents").length).toBe(1));
    expect(jsonBody(posts("/api/v1/amusement/incidents")[0]!)).toMatchObject({ incident_type: "fault", evacuation_required: true,
      occurred_at: new Date("2026-12-04T09:00").toISOString() });
  });

  it("处理设备故障：退场下拉回填现值，填退出时刻带 ISO 时刻，填了说明标签才写明是应急处置经过", async () => {
    renderPage();
    await rowsReady();
    fireEvent.click(screen.getByTestId("amusement-incident-process-inc-1"));
    await waitFor(() => expect(screen.queryByTestId("amusement-incident-act-evacuation")).not.toBeNull());
    expect(screen.getByTestId("amusement-incident-act-evacuation")).toHaveValue("true");
    const note = screen.getByTestId("amusement-incident-act-note");
    expect(note.closest("label")?.textContent).toBe("处理说明");
    fireEvent.change(screen.getByTestId("amusement-incident-act-evacuated"), { target: { value: "2026-12-04T09:12" } });
    expect(note.closest("label")?.textContent).toBe("处理说明（应急处置经过）");
    fireEvent.change(screen.getByTestId("amusement-incident-act-note"), { target: { value: "停机后逐座引导离场" } });
    fireEvent.click(screen.getByTestId("amusement-incident-act-submit"));
    await waitFor(() => expect(posts("/incidents/inc-1/actions").length).toBe(1));
    const body = jsonBody(posts("/incidents/inc-1/actions")[0]!);
    expect(body).toMatchObject({ operator_note: "停机后逐座引导离场", evacuated_at: new Date("2026-12-04T09:12").toISOString() });
    expect(body).not.toHaveProperty("evacuation_required");
  });

  it("处理设备故障：改为「不需要」带 evacuation_required=false、不带退出时刻", async () => {
    renderPage();
    await rowsReady();
    fireEvent.click(screen.getByTestId("amusement-incident-process-inc-1"));
    await waitFor(() => expect(screen.queryByTestId("amusement-incident-act-evacuation")).not.toBeNull());
    expect(screen.getByTestId("amusement-incident-act-evacuation")).toHaveValue("true");
    fireEvent.change(screen.getByTestId("amusement-incident-act-evacuated"), { target: { value: "2026-12-04T09:12" } });
    fireEvent.change(screen.getByTestId("amusement-incident-act-evacuation"), { target: { value: "false" } });
    expect(screen.queryByTestId("amusement-incident-act-evacuated")).toBeNull();
    fireEvent.change(screen.getByLabelText("处理说明"), { target: { value: "现场核实无人在玩" } });
    fireEvent.click(screen.getByTestId("amusement-incident-act-submit"));
    await waitFor(() => expect(posts("/incidents/inc-1/actions").length).toBe(1));
    const body = jsonBody(posts("/incidents/inc-1/actions")[0]!);
    expect(body).toMatchObject({ evacuation_required: false });
    expect(body).not.toHaveProperty("evacuated_at");
  });

  it("详情：设备故障显示阻断时刻、当时场内人数、退场与应急处置经过；事故与游客争议没有这些项，处理时也没有退场下拉", async () => {
    renderPage();
    await rowsReady();
    fireEvent.click(screen.getByTestId("amusement-incident-detail-inc-1"));
    await waitFor(() => expect(screen.getByRole("dialog").textContent).toContain("应急处置经过停机后逐座引导离场"));
    const text = screen.getByRole("dialog").textContent ?? "";
    expect(text).toContain("阻断时刻2026年12月4日 09:05");
    expect(text).toContain("当时场内人数7 人");
    expect(text).toContain("需要组织退场是");
    expect(text).toContain("全部人员实际退出时刻2026年12月4日 09:12");
    for (const id of ["inc-2", "inc-4"]) {
      fireEvent.click(screen.getByTestId(`amusement-incident-detail-${id}`));
      expect(screen.getByRole("dialog").textContent).toContain("经过说明");
      expect(screen.getByRole("dialog").textContent).not.toContain("退场");
      expect(screen.getByRole("dialog").textContent).not.toContain("场内人数");
      fireEvent.click(screen.getByTestId(`amusement-incident-process-${id}`));
      expect(screen.queryByTestId("amusement-incident-act-evacuation")).toBeNull();
    }
  });

  it("没有 amusement.incident.view 时整块不显示", async () => {
    renderPage({ status: "ready", value: { grants: ["amusement.safety_inspection.view"], denies: [], wildcard: false } });
    await waitFor(() => expect(screen.getByTestId("amusement-device-ledger")).toBeInTheDocument());
    await waitFor(() => expect(vi.mocked(globalThis.fetch).mock.calls.some(([input]) => String(input).endsWith("/api/v1/amusement/projects"))).toBe(true));
    expect(screen.queryByTestId("amusement-incidents")).toBeNull();
    expect(vi.mocked(globalThis.fetch).mock.calls.some(([input]) => String(input).endsWith("/api/v1/amusement/incidents"))).toBe(false);
  });
});
