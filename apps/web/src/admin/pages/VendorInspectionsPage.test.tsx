import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { VendorInspectionsPage } from "./VendorInspectionsPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

const TASKS = [
  { id: "it-1", title: "夜间安防巡检", inspection_type: "security", status: "scheduled", schedule_mode: "template", assignee_id: "u-9", template_id: "tpl-1" },
  { id: "it-2", title: "已完成巡检", inspection_type: "fire", status: "completed", schedule_mode: "route", assignee_id: "u-9", template_id: "tpl-1" },
];
const TEMPLATES = [{ id: "tpl-1", name: "安防模板", inspection_type: "security", cycle_days: 1, abnormal_mode: "to_work_order", active: true, checklist: ["门禁", "监控"] }];

function envelope(items: unknown[]): Response {
  return new Response(
    JSON.stringify({ success: true, code: "OK", message: "success", data: { items, page: 1, page_size: 50, total: items.length } }),
    { status: 200, headers: { "content-type": "application/json" } },
  );
}

function makeApi(tasks: unknown[] = TASKS, templates: unknown[] = TEMPLATES): AdminApi {
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL) => {
    const url = String(input);
    if (url.includes("/templates")) return Promise.resolve(envelope(templates));
    if (url.includes("/tasks")) return Promise.resolve(envelope(tasks));
    return Promise.resolve(envelope([]));
  }));
  return new AdminApi("test-token");
}

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

function renderPage(tasks: unknown[] = TASKS, templates: unknown[] = TEMPLATES) {
  const props: AdminPageProps = {
    api: makeApi(tasks, templates),
    user: { id: "u1", username: "vendor", accountType: "outsourced_vendor" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS,
  };
  render(<VendorInspectionsPage {...props} />);
}

describe("VendorInspectionsPage KPI 聚焦视图", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/vendor/inspections");
  });

  it("点“待记录” → URL 带 ?kpi=inspection-tasks&subset=pending，聚焦只剩未完成任务", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("vendor-inspections-kpi-pending")).toBeTruthy());
    fireEvent.click(screen.getByTestId("vendor-inspections-kpi-pending"));
    expect(window.location.search).toContain("kpi=inspection-tasks");
    expect(window.location.search).toContain("subset=pending");
    expect(screen.getByTestId("vendor-inspections-kpi-focus-banner").textContent).toContain("正在查看：待记录任务（1）");
    expect(screen.getByTestId("vendor-inspection-select-it-1")).toBeTruthy();
    expect(screen.queryByTestId("vendor-inspection-select-it-2")).toBeNull();
    expect(screen.queryByTestId("vendor-inspections-summary")).toBeNull();
    expect(screen.queryByTestId("vendor-inspection-templates-table")).toBeNull();
  });

  // 第十八批 CV 段第 427 条（第十八批裁决 97③「提交即算做完」：轻记录和转整改工单两支都在巡检人提交时算外包这份做完，待记录不再算）：
  // 「待记录」只算待巡检和巡检中，发现异常、整改中、已复检、已关闭都不算。
  it("待记录只算待巡检和巡检中：发现异常、整改中、已复检、已关闭不算", async () => {
    const statuses = ["pending", "in_progress", "abnormal", "rectifying", "rechecked", "closed"];
    renderPage(statuses.map((status, index) => ({ id: `it-s${index}`, title: `巡检 ${index}`, inspection_type: "fire", status, schedule_mode: "manual", assignee_id: "u-9" })));
    await waitFor(() => expect(screen.getByTestId("vendor-inspections-kpi-pending").textContent).toBe("2"));
  });

  it("聚焦后点「返回全部」→ 恢复 KPI 卡+模板表+全量任务", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("vendor-inspections-kpi-total")).toBeTruthy());
    fireEvent.click(screen.getByTestId("vendor-inspections-kpi-total"));
    fireEvent.click(screen.getByTestId("vendor-inspections-kpi-focus-clear"));
    expect(window.location.search).not.toContain("kpi=");
    expect(screen.getByTestId("vendor-inspections-summary")).toBeTruthy();
    expect(screen.getByTestId("vendor-inspection-select-it-2")).toBeTruthy();
  });

  it("KPI 子标签与列为中文，不含 assignee/status/英文枚举", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("vendor-inspections-summary")).toBeTruthy());
    const summary = screen.getByTestId("vendor-inspections-summary").textContent ?? "";
    expect(summary).not.toContain("assignee");
    expect(summary).not.toContain("status");
    const table = screen.getByTestId("vendor-inspections-table").textContent ?? "";
    expect(table).toContain("安防");
    expect(table).toContain("已排期");
    expect(table).not.toContain("security");
    expect(table).not.toContain("scheduled");
  });
});

describe("VendorInspectionsPage 行明细抽屉", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/vendor/inspections");
  });

  it("点巡检任务行 → 抽屉含该任务字段（类型中文），Esc 关闭", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("vendor-inspection-row-it-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("vendor-inspection-row-it-1"));
    const drawer = screen.getByTestId("row-detail-drawer");
    expect(drawer.textContent).toContain("夜间安防巡检");
    expect(drawer.textContent).toContain("安防");
    expect(drawer.textContent).not.toContain("security");
    fireEvent.keyDown(window, { key: "Escape" });
    expect(screen.queryByTestId("row-detail-drawer")).toBeNull();
  });

  it("点模板行 → 抽屉含模板字段，异常模式中文无英文枚举", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("vendor-inspection-template-row-tpl-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("vendor-inspection-template-row-tpl-1"));
    const drawer = screen.getByTestId("row-detail-drawer");
    expect(drawer.textContent).toContain("安防模板");
    expect(drawer.textContent).toContain("全部转整改工单");
    expect(drawer.textContent).not.toContain("to_work_order");
  });
});


describe("VendorInspectionsPage 副资源降级（AUD-032）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/vendor/inspections");
  });

  function forbidden(): Response {
    return new Response(
      JSON.stringify({ success: false, code: "FORBIDDEN", message: "forbidden", request_id: "req-403" }),
      { status: 403, headers: { "content-type": "application/json" } },
    );
  }

  it("模板接口 403 → 巡检任务主表照常渲染，模板区块显示无权限降级提示，整页不报错", async () => {
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes("/templates")) return Promise.resolve(forbidden());
      if (url.includes("/tasks")) return Promise.resolve(envelope(TASKS));
      return Promise.resolve(envelope([]));
    }));
    const props: AdminPageProps = {
      api: new AdminApi("test-token"),
      user: { id: "u1", username: "vendor", accountType: "outsourced_vendor" },
      setActionResult: vi.fn(),
      setGlobalError: vi.fn(),
      effectivePermissions: ADMIN_PERMS,
    };
    render(<VendorInspectionsPage {...props} />);
    await waitFor(() => expect(screen.getByTestId("vendor-inspection-row-it-1")).toBeTruthy());
    expect(screen.getByTestId("vendor-inspections-table")).toBeTruthy();
    expect(screen.getByTestId("vendor-inspection-templates-degraded").textContent).toContain("无权");
    expect(screen.queryByTestId("vendor-inspection-templates-table")).toBeNull();
    expect(screen.queryByTestId("admin-error")).toBeNull();
    expect(props.setGlobalError).not.toHaveBeenCalledWith(expect.any(String));
  });
});

// 第十八批 AP 段第 229 条 229-R2（PGM:846「运营细则（已确认）：……现场留痕支持拍照、扫二维码、定位三种……」——写死的照片编号与二维码冒充的正是这里的现场留痕；
// 先例第 32 条删而不补）与 229-R8（BSM:940「……一律按执行该动作的设备绑定与该次登录会话定位到操作人并留痕……」）：说明不预填，巡检人取登录账号、页面不再手填。
describe("VendorInspectionsPage 记录与异常上报不写死留痕、巡检人取登录人（第 229 条）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/vendor/inspections");
  });

  function posts(action: string) {
    return vi.mocked(globalThis.fetch).mock.calls.filter(([input, init]) => (init as RequestInit | undefined)?.method === "POST" && String(input).endsWith(`/${action}`));
  }

  function body(call: unknown[]): Record<string, unknown> {
    return JSON.parse(String((call[1] as RequestInit).body)) as Record<string, unknown>;
  }

  async function click(testId: string, action: string, count: number) {
    await waitFor(() => expect((screen.getByTestId(testId) as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId(testId));
    await waitFor(() => expect(posts(action)).toHaveLength(count));
  }

  it("无巡检人输入框、说明两框初始为空；开始与记录请求体不含 note、inspector_id、photos、qr_code", async () => {
    renderPage();
    await waitFor(() => expect((screen.queryByTestId("vendor-inspection-select-it-1") as HTMLInputElement | null)?.checked).toBe(true));
    expect(screen.queryByTestId("vendor-inspection-inspector")).toBeNull();
    expect((screen.getByTestId("vendor-inspection-note") as HTMLInputElement).value).toBe("");
    expect((screen.getByTestId("vendor-inspection-exception-note") as HTMLInputElement).value).toBe("");

    await click("vendor-inspection-start", "start", 1);
    expect(body(posts("start")[0]!)).not.toHaveProperty("note");
    await click("vendor-inspection-record", "records", 1);
    const record = body(posts("records")[0]!);
    for (const key of ["note", "inspector_id", "photos", "qr_code"]) expect(record).not.toHaveProperty(key);
  });

  it("异常上报说明为空不发请求；填写后上报请求体不含 inspector_id、photos、qr_code", async () => {
    renderPage();
    await waitFor(() => expect((screen.queryByTestId("vendor-inspection-select-it-1") as HTMLInputElement | null)?.checked).toBe(true));
    await waitFor(() => expect((screen.getByTestId("vendor-inspection-exception-note") as HTMLInputElement).value).toBe(""));
    fireEvent.click(screen.getByTestId("vendor-inspection-report-exception"));
    await waitFor(() => expect(screen.queryByTestId("vendor-inspection-error")?.textContent).toBe("异常说明不能为空"));
    expect(posts("report-exception")).toHaveLength(0);

    fireEvent.change(screen.getByTestId("vendor-inspection-exception-note"), { target: { value: "消防门闭门器损坏" } });
    await click("vendor-inspection-report-exception", "report-exception", 1);
    const report = body(posts("report-exception")[0]!);
    expect(report.abnormal_note).toBe("消防门闭门器损坏");
    for (const key of ["inspector_id", "photos", "qr_code"]) expect(report).not.toHaveProperty(key);
  });
});

// 第十八批 CG 段第 410 条 410-R2（PGM:846「发现异常支持「轻记录/重转整改工单」分级与「全部转整改工单」两种模式」）：
// 分级模式（模板 abnormal_mode=light）的任务上报异常须由巡检人选轻重。
describe("VendorInspectionsPage 分级模式选异常轻重（第 410 条）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/vendor/inspections");
  });

  const GRADED_TASKS = [
    { id: "it-g", title: "消防通道巡检", inspection_type: "fire", status: "in_progress", schedule_mode: "template", assignee_id: "u-9", template_id: "tpl-g" },
    ...TASKS,
  ];
  const GRADED_TEMPLATES = [
    { id: "tpl-g", name: "消防通道模板", inspection_type: "fire", cycle_days: 1, abnormal_mode: "light", active: true, checklist: ["消防通道"] },
    ...TEMPLATES,
  ];

  function posts(action: string) {
    return vi.mocked(globalThis.fetch).mock.calls.filter(([input, init]) => (init as RequestInit | undefined)?.method === "POST" && String(input).endsWith(`/${action}`));
  }

  it("不选轻重上报异常被拦下、不发请求；选重后上报请求体带 abnormal_level=heavy", async () => {
    renderPage(GRADED_TASKS, GRADED_TEMPLATES);
    await waitFor(() => expect((screen.queryByTestId("vendor-inspection-select-it-g") as HTMLInputElement | null)?.checked).toBe(true));
    await waitFor(() => expect(screen.queryByTestId("vendor-inspection-abnormal-level")).not.toBeNull());
    fireEvent.change(screen.getByTestId("vendor-inspection-exception-note"), { target: { value: "消防通道被杂物堵住" } });
    fireEvent.click(screen.getByTestId("vendor-inspection-report-exception"));
    await waitFor(() => expect(screen.queryByTestId("vendor-inspection-error")?.textContent).toBe("请选择异常分级：轻记录或重转整改工单"));
    expect(posts("report-exception")).toHaveLength(0);

    fireEvent.change(screen.getByTestId("vendor-inspection-abnormal-level"), { target: { value: "heavy" } });
    await waitFor(() => expect((screen.getByTestId("vendor-inspection-report-exception") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("vendor-inspection-report-exception"));
    await waitFor(() => expect(posts("report-exception")).toHaveLength(1));
    expect(JSON.parse(String((posts("report-exception")[0]![1] as RequestInit).body)).abnormal_level).toBe("heavy");
  });

  it("记录：结果为异常时不选轻重被拦下、不发请求；选重后记录请求体带 abnormal_level=heavy", async () => {
    renderPage(GRADED_TASKS, GRADED_TEMPLATES);
    await waitFor(() => expect((screen.queryByTestId("vendor-inspection-select-it-g") as HTMLInputElement | null)?.checked).toBe(true));
    await waitFor(() => expect(screen.queryByTestId("vendor-inspection-abnormal-level")).not.toBeNull());
    fireEvent.change(screen.getByTestId("vendor-inspection-result"), { target: { value: "abnormal" } });
    fireEvent.change(screen.getByTestId("vendor-inspection-abnormal-note"), { target: { value: "消防通道被杂物堵住" } });
    fireEvent.click(screen.getByTestId("vendor-inspection-record"));
    await waitFor(() => expect(screen.queryByTestId("vendor-inspection-error")?.textContent).toBe("请选择异常分级：轻记录或重转整改工单"));
    expect(posts("records")).toHaveLength(0);

    fireEvent.change(screen.getByTestId("vendor-inspection-abnormal-level"), { target: { value: "heavy" } });
    await waitFor(() => expect((screen.getByTestId("vendor-inspection-record") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("vendor-inspection-record"));
    await waitFor(() => expect(posts("records")).toHaveLength(1));
    expect(JSON.parse(String((posts("records")[0]![1] as RequestInit).body)).abnormal_level).toBe("heavy");
  });
});
