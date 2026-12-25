// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { EscalatedApprovalsPage } from "./EscalatedApprovalsPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps } from "../types";

// 第十八批 GU 段 1182-R3（PGM:529「催办后原审批人仍不处理的，上一级可以在系统中选择「催办不成功，代批」……不写明不能代批」）。
const VOID = {
  id: "todo-void", action_type: "bar.order_item.void_decide", object_id: "void-1", parent_object_id: null, step: "", summary: "点单 ord-1；金额 ¥88.00；客人退菜",
  applicant: { user_id: "usr-w", name: "王五" }, submitted_at: "2025-07-01T04:00:00Z", due_at: "2025-07-02T04:00:00Z",
  original_approvers: [{ user_id: "usr-m", name: "李四" }, { user_id: "usr-n", name: "赵六" }], urge_required: true, can_decide: true, can_reject: true,
  extra_input: "none", page_label: "订单/出品/账单",
};
const PICKUP = { ...VOID, id: "todo-pickup", action_type: "inventory.manual_pickup.review", can_reject: false };
const DEPOSIT = { ...VOID, id: "todo-deposit", action_type: "bar.frozen_deposit.decide", urge_required: false, original_approvers: [] };
const MASTER_ONLY = { ...VOID, id: "todo-master", action_type: "governance.data_cleanup.approve", can_decide: false, page_label: "数据清理工具" };
const REGISTER = { ...VOID, id: "todo-register", action_type: "staff.registration.review", urge_required: false, extra_input: "initial_password" };

function respond(data: unknown): Promise<Response> {
  return Promise.resolve(new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }), { status: 200, headers: { "content-type": "application/json" } }));
}

function renderPage(rows: unknown[], post: () => Promise<Response> = () => respond({ id: "todo-void", decision: "approve" })) {
  const fetchMock = vi.fn((input: RequestInfo | URL, init?: RequestInit) => init?.method === "POST" ? post()
    : String(input).includes("/api/v1/platform/escalated-approvals") ? respond({ items: rows, page: 1, page_size: 500, total: rows.length }) : respond([]));
  vi.stubGlobal("fetch", fetchMock);
  const props: AdminPageProps = {
    api: new AdminApi("test-token"), user: { id: "usr-boss", username: "boss", accountType: "staff" }, setActionResult: vi.fn(), setGlobalError: vi.fn(),
    effectivePermissions: { status: "ready", value: { grants: [], denies: [], wildcard: false } },
  };
  render(<EscalatedApprovalsPage {...props} />);
  return { fetchMock, props };
}

async function open(id: string) {
  await waitFor(() => expect(screen.queryByTestId(`escalated-approval-open-${id}`)).not.toBeNull());
  fireEvent.click(screen.getByTestId(`escalated-approval-open-${id}`));
  await waitFor(() => expect(screen.queryByTestId("escalated-approval-form")).not.toBeNull());
}
const button = (id: string) => screen.getByTestId(id) as HTMLButtonElement;

describe("ADM-GOV-011 超时待批", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("列出类型、单号、摘要、申请人、超时多久与原审批人", async () => {
    renderPage([VOID]);
    await waitFor(() => expect(screen.queryByTestId("escalated-approval-todo-void")).not.toBeNull());
    const text = screen.getByTestId("escalated-approval-todo-void").textContent ?? "";
    for (const part of ["退菜", "void-1", "金额 ¥88.00", "王五（usr-w）", "李四（usr-m）、赵六（usr-n）", "2025年7月2日 12:00", "天"]) expect(text).toContain(part);
    expect(text).not.toContain("bar.order_item.void_decide");
  });

  it("没勾催过谁、没写催办方式时不能代批；填齐后按蛇形键提交", async () => {
    const { fetchMock } = renderPage([VOID]);
    await open("todo-void");
    expect(button("escalated-approval-approve").disabled).toBe(true);
    expect(button("escalated-approval-reject").disabled).toBe(true);
    fireEvent.change(screen.getByTestId("escalated-approval-urge-method"), { target: { value: "电话" } });
    expect(button("escalated-approval-approve").disabled).toBe(true);
    fireEvent.click(screen.getByTestId("escalated-approval-urged-usr-m"));
    expect(button("escalated-approval-approve").disabled).toBe(false);
    expect(button("escalated-approval-reject").disabled).toBe(true); // 驳回须写明原因
    fireEvent.change(screen.getByTestId("escalated-approval-reason"), { target: { value: "已核对" } });
    expect(button("escalated-approval-reject").disabled).toBe(false);
    fireEvent.click(button("escalated-approval-approve"));
    const posts = () => fetchMock.mock.calls.filter((call) => call[1]?.method === "POST");
    await waitFor(() => expect(posts()).toHaveLength(1));
    expect(String(posts()[0]?.[0])).toContain("/api/v1/platform/escalated-approvals/todo-void/decision");
    const body = JSON.parse(String(posts()[0]?.[1]?.body)) as Record<string, unknown>;
    expect(body).toMatchObject({ decision: "approve", reason: "已核对", urged_user_ids: ["usr-m"], urge_method: "电话" });
    expect(body.idempotency_key).toBeTruthy();
    await waitFor(() => expect(screen.queryByTestId("escalated-approval-form")).toBeNull());
  });

  it("只有批准的类型没有驳回按钮", async () => {
    renderPage([PICKUP]);
    await open("todo-pickup");
    expect(screen.queryByTestId("escalated-approval-approve")).not.toBeNull();
    expect(screen.queryByTestId("escalated-approval-reject")).toBeNull();
  });

  it.each(["ticketing.refund_approve", "ticketing.safety_exception_approve", "inventory.transfer_disposition.review", "bar.frozen_deposit.decide",
    "amusement.group_booking_approve", "amusement.reopen"])("%s 批准也要写办理意见：没写时批准置灰、标必填", async (action_type) => {
    renderPage([{ ...DEPOSIT, action_type }]);
    await open("todo-deposit");
    expect(screen.getByTestId("escalated-approval-form").textContent).toContain("办理意见（必填）");
    expect(button("escalated-approval-approve").disabled).toBe(true);
    fireEvent.change(screen.getByTestId("escalated-approval-reason"), { target: { value: "已核对" } });
    expect(button("escalated-approval-approve").disabled).toBe(false);
  });

  it("坏账冻结定金两个按钮为原路退回与没收；不用催办的不出催办栏", async () => {
    renderPage([DEPOSIT]);
    await open("todo-deposit");
    expect(button("escalated-approval-approve").textContent).toBe("原路退回");
    expect(button("escalated-approval-reject").textContent).toBe("没收");
    expect(screen.queryByTestId("escalated-approval-urge-method")).toBeNull();
  });

  it("只认最高权限本人批的只列出并写明到哪一页办", async () => {
    renderPage([MASTER_ONLY]);
    await waitFor(() => expect(screen.queryByTestId("escalated-approval-todo-master")?.textContent).toContain("请到「数据清理工具」办理"));
    expect(screen.queryByTestId("escalated-approval-open-todo-master")).toBeNull();
  });

  it("员工注册带初始密码提交，密码不进操作结果；后端拒绝时显示中文原因", async () => {
    const { fetchMock, props } = renderPage([REGISTER], () => Promise.resolve(new Response(
      JSON.stringify({ success: false, code: "CONFLICT", detail_code: "ESCALATED_APPROVAL_ALREADY_HANDLED", message: "这张单已有人办过" }),
      { status: 409, headers: { "content-type": "application/json" } })));
    await open("todo-register");
    fireEvent.change(screen.getByTestId("escalated-approval-reason"), { target: { value: "资料齐全" } });
    expect(button("escalated-approval-approve").disabled).toBe(true);
    expect(button("escalated-approval-reject").disabled).toBe(false);
    fireEvent.change(screen.getByTestId("escalated-approval-initial-password"), { target: { value: "page-test-password" } });
    fireEvent.click(button("escalated-approval-approve"));
    await waitFor(() => expect(screen.queryByTestId("escalated-approval-error")?.textContent).toContain("这张单已有人办过"));
    const post = fetchMock.mock.calls.find((call) => call[1]?.method === "POST");
    expect(JSON.parse(String(post?.[1]?.body))).toMatchObject({ initial_password: "page-test-password" });
    expect(JSON.stringify(vi.mocked(props.setActionResult).mock.calls)).not.toContain("page-test-password");
  });

  it("没有超时待批的单时写明", async () => {
    renderPage([]);
    await waitFor(() => expect(screen.queryByTestId("escalated-approval-empty")?.textContent).toBe("没有超时待您代批的单"));
  });
});
