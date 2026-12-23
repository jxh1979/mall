// 文件版本：V0.03
import React from "react";
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { AmusementSafetyPage } from "./AmusementSafetyPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 第十八批 CF 段第 407 条 407-R3（BSM:1271「每台关键安全设备属于哪一种，须在设备台账中登记」「判断结论必须留痕，记下是谁判的、什么时间判的、依据了哪几项条件」）：
// 安全巡检页的设备台账——选游乐项目后列设备（分级、依赖关系、分级复核中提示）、新建设备按蛇形键提交分级与理由、停用的辅助设备填「能否继续运行」判定
// （依据条件逐行一项）。经真实后台客户端，假响应为文本体。
const PROJECTS = [{ id: "amuse-1", project_name: "旋转木马" }];
const DEVICES = [
  { id: "dev-1", project_id: "amuse-1", device_code: "RIDE-1", name: "安全压杠", status: "active", safety_check_interval_hours: 24,
    safety_class: null, dependency: null, last_pass_inspection_at: "2026-11-20T00:10:00Z" },
  { id: "dev-2", project_id: "amuse-1", device_code: "RIDE-2", name: "排队闸机", status: "active", safety_check_interval_hours: 12,
    safety_class: "auxiliary", dependency: null, last_pass_inspection_at: "2026-11-18T00:10:00Z" },
];
const CHANGES = [{ id: "chg-1", device_id: "dev-1", project_id: "amuse-1", to_class: "critical", to_dependency: "dependent",
  reason: "首次分级", status: "pending_review", requested_by: "usr-mgr", requested_at: "2026-11-20T01:00:00Z" }];
const STOPS = [{ device_id: "dev-2", device_code: "RIDE-2", name: "排队闸机", safety_class: "auxiliary", reasons: ["expired"],
  stopped_at: "2026-11-19T00:10:00Z", latest_judgement: null },
  { device_id: "dev-4", device_code: "RIDE-4", name: "主轴", safety_class: "critical", dependency: "dependent", reasons: ["inspection_failed"],
    stopped_at: "2026-11-19T02:00:00Z", latest_judgement: null },
  { device_id: "dev-5", device_code: "RIDE-5", name: "制动器", safety_class: "critical", dependency: "independent", reasons: ["fault"],
    stopped_at: "2026-11-21T02:00:00Z", latest_judgement: null },
  // 第十八批 EF 段第 537 条：停用后已有判定的辅助设备。
  { device_id: "dev-6", device_code: "RIDE-6", name: "围栏", safety_class: "auxiliary", reasons: ["fault"], stopped_at: "2026-11-21T03:00:00Z",
    latest_judgement: { id: "jdg-2", device_id: "dev-6", conclusion: "stop", conditions: ["围栏缺口未封"], judged_by: "usr-safe", judged_by_name: null,
      judged_at: "2026-11-21T03:20:00Z" } }];
// 第十八批 CV 段第 443 条 443-R2：停运与停用记录（一条已恢复的关键设备故障停运、一条未恢复的辅助设备超期停用）。
const EVENTS = [
  { id: "ase-1", device_id: "dev-4", device_code: "RIDE-4", stop_kind: "critical", reasons: ["fault"], stopped_at: "2026-11-19T02:00:00Z",
    project_stopped: true, judgement_id: null, recovered_at: "2026-11-20T03:00:00Z", recovery_inspection_id: "insp-9", recovery_approved_by: "usr-sup" },
  { id: "ase-2", device_id: "dev-2", device_code: "RIDE-2", stop_kind: "auxiliary", reasons: ["expired"], stopped_at: "2026-11-19T00:10:00Z",
    project_stopped: false, project_stop_started_at: "2026-11-19T00:10:00Z", project_stop_ended_at: "2026-11-19T00:50:00Z", judgement_id: "jdg-1",
    judgement: { id: "jdg-1", device_id: "dev-2", conclusion: "continue", conditions: ["其余关键安全设备运行正常", "已设隔离围挡"], judged_by: "usr-eng",
      judged_by_name: "王工", judged_at: "2026-11-19T00:50:00Z" },
    recovered_at: null, recovery_inspection_id: null, recovery_approved_by: null },
  { id: "ase-3", device_id: "dev-5", device_code: "RIDE-5", stop_kind: "critical", reasons: ["inspection_failed"], stopped_at: "2026-11-18T02:00:00Z",
    project_stopped: true, judgement_id: null, recovered_at: "2026-11-18T09:00:00Z", recovery_inspection_id: "insp-7", recovery_approved_by: "usr-boss",
    recovery_approved_by_name: "李主管" },
];
// 第十八批 CV 段第 443 条 J443-26：恢复依据巡检下钻回本页时要能打开的那张巡检。
const INSPECTIONS = [{ id: "insp-9", project_id: "amuse-1", project_name: "旋转木马", overall_result: "pass", inspection_status: "submitted",
  rectification_status: "not_required", reopen_status: "not_required", created_at: "2026-11-20T02:00:00Z" }];
const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

function ok(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }), { status: 200, headers: { "content-type": "application/json" } });
}

function paged(items: unknown[]): Response {
  return ok({ items, page: 1, page_size: 50, total: items.length });
}

function renderPage(extra: { navigateTo?: (pageId: string, objectId?: string) => void; focusObjectId?: string } = {},
  Page: React.ComponentType<AdminPageProps> = AmusementSafetyPage) {
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const method = init?.method ?? "GET";
    if (method === "POST" && url.includes("/continue-judgements")) return Promise.resolve(ok({ id: "jdg-1", conclusion: "continue" }));
    if (method === "POST" && url.endsWith("/amusement/projects/amuse-1/devices")) return Promise.resolve(ok({ id: "dev-3" }));
    if (url.includes("/devices/classification-changes")) return Promise.resolve(ok(CHANGES));
    if (url.includes("/devices/stops")) return Promise.resolve(ok(STOPS));
    if (url.includes("/devices/stop-events")) return Promise.resolve(ok(EVENTS));
    if (url.endsWith("/amusement/projects/amuse-1/devices")) return Promise.resolve(paged(DEVICES));
    if (url.endsWith("/api/v1/amusement/projects")) return Promise.resolve(paged(PROJECTS));
    if (url.endsWith("/api/v1/amusement/safety-inspections")) return Promise.resolve(paged(INSPECTIONS));
    return Promise.resolve(paged([]));
  }));
  render(<Page api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
    setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} {...extra} />);
}

// 照 AdminApp.navigateTo：下钻只 setFocusObjectId（同值不重渲染），同一页不重新挂载。
function NavigatingPage(props: AdminPageProps) {
  const [focusObjectId, setFocusObjectId] = React.useState(props.focusObjectId);
  return <AmusementSafetyPage {...props} navigateTo={(_pageId, objectId) => setFocusObjectId(objectId)} focusObjectId={focusObjectId} />;
}

function inspectionLoads() {
  return vi.mocked(globalThis.fetch).mock.calls.filter(([input]) => String(input).endsWith("/api/v1/amusement/safety-inspections"));
}

function posts(part: string) {
  return vi.mocked(globalThis.fetch).mock.calls.filter(([input, init]) => (init as RequestInit | undefined)?.method === "POST"
    && String(input).includes(part));
}

function jsonBody(call: unknown[]): Record<string, unknown> {
  return JSON.parse(String((call[1] as RequestInit).body)) as Record<string, unknown>;
}

async function selectProject() {
  await waitFor(() => expect(screen.getByTestId("amusement-device-ledger-project").textContent).toContain("旋转木马"));
  fireEvent.change(screen.getByTestId("amusement-device-ledger-project"), { target: { value: "amuse-1" } });
  await waitFor(() => expect(screen.getByTestId("amusement-device-row-dev-2").textContent).toContain("辅助设备"));
}

describe("AmusementDeviceLedgerSection 游乐设备台账", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("设备表显示分级，分级复核中的设备标「分级待工程／安全复核」，分级历史列出申请", async () => {
    renderPage();
    await selectProject();
    expect(screen.getByTestId("amusement-device-row-dev-1").textContent).toContain("分级待工程／安全复核");
    expect(screen.getByTestId("amusement-device-change-chg-1").textContent).toContain("关键安全设备");
    expect(screen.getByTestId("amusement-device-change-chg-1").textContent).toContain("首次分级");
  });

  it("新建关键安全设备：请求体蛇形键带 safety_class、dependency、operator_note", async () => {
    renderPage();
    await selectProject();
    fireEvent.change(screen.getByTestId("amusement-device-create-code"), { target: { value: "RIDE-3" } });
    fireEvent.change(screen.getByTestId("amusement-device-create-name"), { target: { value: "主轴" } });
    fireEvent.change(screen.getByTestId("amusement-device-create-interval"), { target: { value: "24" } });
    fireEvent.click(screen.getByTestId("amusement-device-create-class-critical"));
    fireEvent.change(screen.getByTestId("amusement-device-create-dependency"), { target: { value: "dependent" } });
    fireEvent.change(screen.getByTestId("amusement-device-create-reason"), { target: { value: "主轴断了整台停" } });
    fireEvent.click(screen.getByTestId("amusement-device-create-submit"));
    await waitFor(() => expect(posts("/amusement/projects/amuse-1/devices")).toHaveLength(1));
    const body = jsonBody(posts("/amusement/projects/amuse-1/devices")[0]!);
    expect(body).toMatchObject({ device_code: "RIDE-3", safety_class: "critical", dependency: "dependent", operator_note: "主轴断了整台停",
      safety_check_interval_hours: 24 });
  });

  it("停用的辅助设备提交「能否继续运行」判定：conditions 为逐行数组、conclusion=continue", async () => {
    renderPage();
    await selectProject();
    await waitFor(() => expect(screen.getByTestId("amusement-device-stop-dev-2").textContent).toContain("巡检超期"));
    fireEvent.change(screen.getByTestId("amusement-device-judge-conditions-dev-2"), { target: { value: "其余关键设备正常\n\n已设隔离围挡" } });
    fireEvent.click(screen.getByTestId("amusement-device-judge-submit-dev-2"));
    await waitFor(() => expect(posts("/devices/dev-2/continue-judgements")).toHaveLength(1));
    const body = jsonBody(posts("/devices/dev-2/continue-judgements")[0]!);
    expect(body.conclusion).toBe("continue");
    expect(body.conditions).toEqual(["其余关键设备正常", "已设隔离围挡"]);
  });

  // 收尾复核修正（BSM:1271「每台关键安全设备属于哪一种，须在设备台账中登记，作为故障时判定停机范围的依据」；「没有留痕的一律按停止运行处理」只对辅助设备）：
  // 停用的关键安全设备行分级带依赖关系，最近判定一列为「—」（关键安全设备不做继续运行判定）；辅助设备行照旧「未判定（按停止运行处理）」。
  it("停用的关键安全设备行显示依赖关系、最近判定为「—」", async () => {
    renderPage();
    await selectProject();
    await waitFor(() => expect(screen.getByTestId("amusement-device-stop-dev-4").textContent).toContain("巡检不合格"));
    const critical = screen.getByTestId("amusement-device-stop-dev-4").querySelectorAll("td");
    expect(critical[1]?.textContent).toBe("关键安全设备（依赖（必经环节））");
    expect(critical[4]?.textContent).toBe("—");
    expect(screen.getByTestId("amusement-device-stop-dev-2").querySelectorAll("td")[4]?.textContent).toBe("未判定（按停止运行处理）");
  });

  // 第十八批 CV 段第 444 条 444-R2（BSM:1271「某台设备巡检超期、巡检不合格或发生故障时，按其类别处置」）：停用原因 fault 显示「设备故障」。
  it("停用原因 fault 显示设备故障", async () => {
    renderPage();
    await selectProject();
    await waitFor(() => expect(screen.getByTestId("amusement-device-stop-dev-5").textContent).toContain("设备故障"));
    expect(screen.getByTestId("amusement-device-stop-dev-5").querySelectorAll("td")[2]?.textContent).toBe("设备故障");
  });

  // 第十八批 CV 段第 443 条 443-R2（决策台账「关键设备停运事件与辅助设备停用事件必须分别记录设备、原因、时间、处置和恢复审批」）：
  // 停运与停用记录列出设备、类别、原因、停用起点、处置（附判定）、恢复时间、恢复依据巡检与恢复批准人。第十八批裁决 97⑥（答复 6 J443-11「另记整项目停止起止」）：
  // 处置格附整项目停止起止，从没整项目停过的不显示。
  it("停运与停用记录列出类别、原因、处置与恢复批准人", async () => {
    renderPage();
    await selectProject();
    await waitFor(() => expect(screen.getByTestId("amusement-device-stop-events")).toBeInTheDocument());
    await waitFor(() => expect(screen.getByTestId("amusement-device-stop-event-ase-1").textContent).toContain("关键设备停运"));
    const recovered = screen.getByTestId("amusement-device-stop-event-ase-1").querySelectorAll("td");
    expect(recovered[0]?.textContent).toBe("RIDE-4");
    expect(recovered[2]?.textContent).toBe("设备故障");
    expect(recovered[4]?.textContent).toBe("整项目停止运行");
    expect(recovered[6]?.textContent).toBe("insp-9");
    expect(recovered[7]?.textContent).toBe("usr-sup");
    const open = screen.getByTestId("amusement-device-stop-event-ase-2").querySelectorAll("td");
    expect(open[1]?.textContent).toBe("辅助设备停用");
    expect(open[2]?.textContent).toBe("巡检超期");
    expect(open[4]?.textContent).toBe("只停该台（判定 jdg-1）；整项目停止 2026年11月19日 08:10～2026年11月19日 08:50");
    expect(open[5]?.textContent).toBe("未恢复");
  });

  // 第十八批 CV 段第 443 条 J443-26（PGM:272「平台内展示的所有数据、单据、对象以及涉及的人员与角色，都必须可点击、可追溯」；操作员已-15 选
  // 「改成店名、人名、单号、百分比」）：恢复批准人显示姓名（取不到姓名退回账号编号）并可点进该账号，恢复依据巡检显示单号并可点进原单。
  it("恢复批准人显示姓名并可点进账号，恢复依据巡检可点进原单", async () => {
    const navigateTo = vi.fn();
    renderPage({ navigateTo });
    await selectProject();
    await waitFor(() => expect(screen.getByTestId("amusement-device-stop-event-ase-3").querySelectorAll("td")[7]?.textContent).toBe("李主管"));
    expect(screen.getByTestId("amusement-device-stop-event-ase-1").querySelectorAll("td")[7]?.textContent).toBe("usr-sup");
    fireEvent.click(screen.getByTestId("trace-link-ADM-ACC-001-usr-boss"));
    expect(navigateTo).toHaveBeenLastCalledWith("ADM-ACC-001", "usr-boss");
    fireEvent.click(screen.getByTestId("trace-link-ADM-AMU-003-insp-9"));
    await waitFor(() => expect(screen.queryByTestId("row-detail-title")?.textContent).toBe("安全巡检明细 · insp-9"));
    expect(navigateTo).not.toHaveBeenCalledWith("ADM-AMU-003", "insp-9");
  });

  // 第十八批 EF 段第 537 条 537-R1（BSM:1272「判断结论必须留痕，记下是谁判的、什么时间判的、依据了哪几项条件」；PGM:272「都必须可点击、可追溯」；
  // 规矩 40「姓名（账号）」）：停运记录与「最近判定」里的判定单号都在本页打开判定明细。
  it("点停运记录的判定单号：本页打开判定明细，判定人可点进账号", async () => {
    const navigateTo = vi.fn();
    renderPage({ navigateTo });
    await selectProject();
    await waitFor(() => expect(screen.getByTestId("amusement-device-stop-event-ase-2").textContent).toContain("判定 jdg-1"));
    fireEvent.click(within(screen.getByTestId("amusement-device-stop-event-ase-2")).getByTestId("trace-link-ADM-AMU-003-jdg-1"));
    await waitFor(() => expect(screen.queryByTestId("row-detail-title")?.textContent).toBe("继续运行判定 · jdg-1"));
    expect([...screen.getByTestId("row-detail-drawer").querySelectorAll("dd")].map((dd) => dd.textContent)).toEqual([
      "jdg-1", "RIDE-2", "可继续运行", "其余关键安全设备运行正常；已设隔离围挡", "王工（usr-eng）", "2026年11月19日 08:50"]);
    expect(navigateTo).not.toHaveBeenCalled();
    fireEvent.click(screen.getByTestId("trace-link-ADM-ACC-001-usr-eng"));
    expect(navigateTo).toHaveBeenLastCalledWith("ADM-ACC-001", "usr-eng");
    fireEvent.click(screen.getByTestId("row-detail-close"));
    await waitFor(() => expect(screen.queryByTestId("row-detail-drawer")).toBeNull());
  });

  it("「最近判定」写判定人与判定单号，点单号打开同一份判定明细；没有员工档案的只写账号", async () => {
    renderPage({ navigateTo: vi.fn() });
    await selectProject();
    await waitFor(() => expect(screen.getByTestId("amusement-device-stop-dev-6").querySelectorAll("td")[4]?.textContent)
      .toBe("停止运行：围栏缺口未封（usr-safe，2026年11月21日 11:20，判定 jdg-2）"));
    fireEvent.click(within(screen.getByTestId("amusement-device-stop-dev-6")).getByTestId("trace-link-ADM-AMU-003-jdg-2"));
    await waitFor(() => expect(screen.queryByTestId("row-detail-title")?.textContent).toBe("继续运行判定 · jdg-2"));
    expect([...screen.getByTestId("row-detail-drawer").querySelectorAll("dd")].map((dd) => dd.textContent)).toEqual([
      "jdg-2", "RIDE-6", "停止运行", "围栏缺口未封", "usr-safe", "2026年11月21日 11:20"]);
  });

  it("从恢复依据巡检下钻回本页：按下钻编号打开该巡检明细", async () => {
    renderPage({ focusObjectId: "insp-9" });
    await waitFor(() => expect(screen.queryByTestId("row-detail-title")?.textContent).toBe("安全巡检明细 · insp-9"));
  });

  // 第十八批 CV 段复核修正（PGM:272「……单据……都必须可点击、可追溯」）：本页内点恢复依据巡检直接打开明细，同一单号关掉后再点照样打开。
  it("停运与停用记录里同一张恢复依据巡检点两次都打开明细", async () => {
    renderPage({}, NavigatingPage);
    await selectProject();
    await waitFor(() => expect(screen.getByTestId("amusement-device-stop-event-ase-1").querySelectorAll("td")[6]?.textContent).toBe("insp-9"));
    fireEvent.click(screen.getByTestId("trace-link-ADM-AMU-003-insp-9"));
    await waitFor(() => expect(screen.queryByTestId("row-detail-title")?.textContent).toBe("安全巡检明细 · insp-9"));
    fireEvent.click(screen.getByTestId("row-detail-close"));
    await waitFor(() => expect(screen.queryByTestId("row-detail-drawer")).toBeNull());
    fireEvent.click(screen.getByTestId("trace-link-ADM-AMU-003-insp-9"));
    await waitFor(() => expect(screen.queryByTestId("row-detail-title")?.textContent).toBe("安全巡检明细 · insp-9"));
  });

  // 第十八批 CV 段复核修正：从别的页面带 focusObjectId 进来只打开一次，关掉后巡检动作成功、列表重新加载也不再自己弹出。
  it("下钻进来的巡检明细关掉后，动作成功重新加载列表不再自己弹出", async () => {
    renderPage({ focusObjectId: "insp-9" });
    await waitFor(() => expect(screen.queryByTestId("row-detail-title")?.textContent).toBe("安全巡检明细 · insp-9"));
    fireEvent.click(screen.getByTestId("row-detail-close"));
    await waitFor(() => expect(screen.queryByTestId("row-detail-drawer")).toBeNull());
    fireEvent.click(screen.getByTestId("amusement-safety-select-insp-9"));
    fireEvent.click(screen.getByTestId("amusement-safety-submit"));
    await waitFor(() => {
      expect(inspectionLoads()).toHaveLength(2);
      expect(screen.getByTestId("amusement-safety-submit")).not.toBeDisabled();
    });
    expect(screen.queryByTestId("row-detail-drawer")).toBeNull();
  });
});
