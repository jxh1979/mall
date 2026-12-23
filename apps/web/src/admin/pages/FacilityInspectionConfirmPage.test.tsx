// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { FacilityInspectionConfirmPage } from "./FacilityInspectionConfirmPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps } from "../types";

// 第十八批 EM 段 473-R3（第十八批裁决 97②「列进楼宇主管的待办」并升级给直接上级）：物业主管与被升级的直接上级打不开楼宇运营工作台，在这一页办。
const LIGHT = {
  task_id: "tk-light", title: "消防栓巡检", inspection_type: "fire", status: "abnormal", abnormal_note: "消防栓玻璃破损", inspector_name: "张三（inspector-a）",
  rechecked_by_name: null, submitted_at: "2026-10-20T02:00:00Z", confirm_due_at: "2026-10-21T02:00:00Z", escalated_to_me: false, self_handled: false,
};
const RECHECKED = {
  ...LIGHT, task_id: "tk-rechecked", title: "防火门巡检", status: "rechecked", rechecked_by_name: "李四（recheck-b）", confirm_due_at: null, escalated_to_me: true,
};
const OWN = { ...LIGHT, task_id: "tk-own", title: "电梯厅巡检", self_handled: true };

function respond(data: unknown): Promise<Response> {
  return Promise.resolve(new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }), { status: 200, headers: { "content-type": "application/json" } }));
}

function renderPage(rows: unknown[], post: () => Promise<Response> = () => respond({ id: "tk-light", status: "closed" })) {
  const fetchMock = vi.fn((input: RequestInfo | URL, init?: RequestInit) => init?.method === "POST" ? post()
    : String(input).includes("/api/v1/facility/inspections/confirm-todos") ? respond({ items: rows, page: 1, page_size: 500, total: rows.length }) : respond([]));
  vi.stubGlobal("fetch", fetchMock);
  const props: AdminPageProps = {
    api: new AdminApi("test-token"), user: { id: "u1", username: "supervisor", accountType: "staff" }, setActionResult: vi.fn(), setGlobalError: vi.fn(),
    effectivePermissions: { status: "ready", value: { grants: [], denies: [], wildcard: false } },
  };
  render(<FacilityInspectionConfirmPage {...props} />);
  return fetchMock;
}

function posts(fetchMock: ReturnType<typeof renderPage>) {
  return fetchMock.mock.calls.filter((call) => call[1]?.method === "POST")
    .map((call) => ({ url: String(call[0]), body: JSON.parse(String(call[1]?.body)) as Record<string, unknown> }));
}

describe("ADM-FAC-004 楼宇巡检待确认", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("发现异常的行出主管确认与转整改工单，已复检的行只出主管确认", async () => {
    renderPage([LIGHT, RECHECKED]);
    await waitFor(() => expect(screen.queryByTestId("facility-inspection-todo-tk-light")).not.toBeNull());
    expect(screen.getByTestId("facility-inspection-todo-tk-light").textContent).toContain("消防发现异常消防栓玻璃破损张三（inspector-a）");
    expect(screen.getByTestId("facility-inspection-todo-tk-rechecked").textContent).toContain("已复检消防栓玻璃破损张三（inspector-a）李四（recheck-b）");
    expect(screen.queryByTestId("facility-inspection-todo-convert-tk-light")).not.toBeNull();
    expect(screen.queryByTestId("facility-inspection-todo-convert-tk-rechecked")).toBeNull();
    expect((screen.getByTestId("facility-inspection-todo-confirm-tk-rechecked") as HTMLButtonElement).disabled).toBe(false);
  });

  it("本人经手的行主管确认置灰并写原因，仍可转整改工单", async () => {
    renderPage([OWN]);
    await waitFor(() => expect(screen.queryByTestId("facility-inspection-todo-self-tk-own")).not.toBeNull());
    expect(screen.getByTestId("facility-inspection-todo-self-tk-own").textContent).toBe("您是本任务的巡检人、整改人或复检人，须由其他主管或最高权限确认");
    expect((screen.getByTestId("facility-inspection-todo-confirm-tk-own") as HTMLButtonElement).disabled).toBe(true);
    expect((screen.getByTestId("facility-inspection-todo-convert-tk-own") as HTMLButtonElement).disabled).toBe(false);
  });

  it("点主管确认与转整改工单各发对应接口并带意见", async () => {
    const fetchMock = renderPage([LIGHT]);
    await waitFor(() => expect(screen.queryByTestId("facility-inspection-todo-confirm-tk-light")).not.toBeNull());
    fireEvent.change(screen.getByTestId("facility-inspection-confirm-note"), { target: { value: "已现场核对" } });
    fireEvent.click(screen.getByTestId("facility-inspection-todo-confirm-tk-light"));
    await waitFor(() => expect(posts(fetchMock)).toHaveLength(1));
    expect(posts(fetchMock)[0]?.url).toContain("/api/v1/facility/inspections/tasks/tk-light/supervisor-confirm");
    expect(posts(fetchMock)[0]?.body).toMatchObject({ note: "已现场核对" });
    await waitFor(() => expect((screen.queryByTestId("facility-inspection-todo-convert-tk-light") as HTMLButtonElement | null)?.disabled).toBe(false));
    fireEvent.click(screen.getByTestId("facility-inspection-todo-convert-tk-light"));
    await waitFor(() => expect(posts(fetchMock)).toHaveLength(2));
    expect(posts(fetchMock)[1]?.url).toContain("/api/v1/facility/inspections/tasks/tk-light/convert-to-work-order");
  });

  it("后端拒绝时显示中文原因", async () => {
    const message = "本任务的巡检人、整改人、复检人不能自己主管确认，须由其他主管或最高权限确认";
    renderPage([LIGHT], () => Promise.resolve(new Response(JSON.stringify({ success: false, code: "CONFLICT", detail_code: "SINGLE_HAND_CLOSE_FORBIDDEN", message }),
      { status: 409, headers: { "content-type": "application/json" } })));
    await waitFor(() => expect(screen.queryByTestId("facility-inspection-todo-confirm-tk-light")).not.toBeNull());
    fireEvent.click(screen.getByTestId("facility-inspection-todo-confirm-tk-light"));
    await waitFor(() => expect(screen.queryByTestId("facility-inspection-confirm-error")?.textContent).toContain(message));
  });

  it("没有可办任务时写明没有等你确认的巡检任务", async () => {
    renderPage([]);
    await waitFor(() => expect(screen.queryByTestId("facility-inspection-confirm-empty")?.textContent).toBe("没有等你确认的巡检任务"));
  });
});
