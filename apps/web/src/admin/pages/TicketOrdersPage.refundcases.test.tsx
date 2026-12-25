// 文件版本：V0.05
import { render, screen, waitFor } from "@testing-library/react";
import userEvent from "@testing-library/user-event";
import { afterEach, describe, expect, it, vi } from "vitest";

import { TicketOrdersPage } from "./TicketOrdersPage";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState } from "../types";

// TK-05（BSM:804「只有票种规则明确允许、活动或场次取消、平台或履约方无法提供服务、重复扣款、法律法规要求这五种情形才允许退款」
// 「五种情形之外只能由持授权 U 盘密钥的最高权限逐笔放行」「通票安全例外……由夜班值班经理及以上批准」；BSM:806 记录退款原因、责任主体）。
const REFUNDS = [
  { id: "r-req", targetId: "o1", refundAmountCent: 9900, status: "requested", reasonCode: "master_override", responsibleEntityId: "be_x", requestedBy: "usr_a" },
  { id: "r-ok", targetId: "o1", refundAmountCent: 9900, status: "approved", reasonCode: "event_cancelled" },
];
const EVENTS = [
  { id: "tse-1", parentTicketId: "tkt_1", slotIndex: 2, reason: "情绪失控", situation: "场内冲突", outcome: "refund", status: "pending", requestedBy: "usr_a" },
  { id: "tse-2", parentTicketId: "tkt_2", slotIndex: 1, reason: "受伤", situation: "游乐中扭伤", outcome: "restore", status: "approved", approvedBy: "usr_night", approverBasis: "night_duty" },
  // 当前登录人（u1）自己登记的；已被驳回的。
  { id: "tse-3", parentTicketId: "tkt_3", slotIndex: 1, reason: "身体不适", situation: "入场后离场", outcome: "refund", status: "pending", requestedBy: "u1" },
  { id: "tse-4", parentTicketId: "tkt_4", slotIndex: 1, reason: "身体不适", situation: "入场后离场", outcome: "refund", status: "rejected", requestedBy: "usr_a",
    closedBy: "usr_night", closedAt: "2026-12-25T13:00:00Z", closeReason: "登记错了客人" },
];

function perms(grants: string[]): EffectivePermissionsState {
  return { status: "ready", value: { grants, denies: [], wildcard: false } };
}

function renderPage(grants: string[]) {
  const post = vi.fn().mockResolvedValue({});
  const api = {
    get: vi.fn().mockImplementation((url: string) => {
      if (url.includes("/ticketing/orders")) return Promise.resolve([{ id: "o1", orderNo: "TO-1", payStatus: "paid", issueStatus: "issued" }]);
      if (url.includes("/ticketing/refunds")) return Promise.resolve(REFUNDS);
      if (url.includes("/ticketing/safety-events")) return Promise.resolve(EVENTS);
      return Promise.resolve([]);
    }),
    getPaged: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 10 }),
    post,
    put: vi.fn().mockResolvedValue({}),
    patch: vi.fn().mockResolvedValue({}),
    delete: vi.fn().mockResolvedValue({}),
  } as unknown as AdminApiClient;
  const props: AdminPageProps = {
    api,
    user: { id: "u1", username: "staff", accountType: "staff" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: perms(grants),
  };
  render(<TicketOrdersPage {...props} />);
  return post;
}

afterEach(() => vi.restoreAllMocks());

describe("TicketOrdersPage 退款理由闭集与通票安全例外（TK-05）", () => {
  it("发起退款提交理由类别、责任主体与所选票；票种规则之外未填责任主体不提交", async () => {
    const post = renderPage(["ticket.refund.request", "ticket.refund.view"]);
    await waitFor(() => expect(screen.queryByTestId("ticket-refund-request-form")).not.toBeNull());

    await userEvent.selectOptions(screen.getByTestId("ticket-refund-reason-code"), "event_cancelled");
    await userEvent.type(screen.getByTestId("ticket-refund-reason"), "演出取消");
    await userEvent.click(screen.getByTestId("ticket-refund-request"));
    await waitFor(() => expect(screen.getByTestId("ticket-orders-error").textContent).toContain("责任主体"));
    expect(post).not.toHaveBeenCalled();

    await userEvent.type(screen.getByTestId("ticket-refund-responsible-entity"), "be_x");
    await userEvent.type(screen.getByTestId("ticket-refund-instance-ids"), "tkt_1, tkt_2");
    await userEvent.click(screen.getByTestId("ticket-refund-request"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/ticketing/refunds", {
      targetId: "o1", reasonCode: "event_cancelled", responsibleEntityId: "be_x", ticketInstanceIds: ["tkt_1", "tkt_2"], reason: "演出取消",
    }));
    // 通票安全例外不在普通理由下拉里（只走安全事件审批）。
    expect(screen.getByTestId("ticket-refund-reason-code").textContent).not.toContain("通票安全例外");
  });

  it("票种规则明确允许的退款也须填责任主体，未填不提交（BSM:806 完整记录责任主体）", async () => {
    const post = renderPage(["ticket.refund.request", "ticket.refund.view"]);
    await waitFor(() => expect(screen.queryByTestId("ticket-refund-request-form")).not.toBeNull());

    await userEvent.selectOptions(screen.getByTestId("ticket-refund-reason-code"), "ticket_type_rule");
    await userEvent.type(screen.getByTestId("ticket-refund-reason"), "客人改期");
    await userEvent.click(screen.getByTestId("ticket-refund-request"));
    await waitFor(() => expect(screen.queryByTestId("ticket-orders-error")?.textContent ?? "").toContain("责任主体"));
    expect(post).not.toHaveBeenCalled();
  });

  // 第 1183 条（BSM:804「其余客人的余额按普通退款审批一次退清……之前的退款还没到账或者失败的，先处理完再办理」）。
  it("写明多人通票退过部分客人后余额怎么退；安全例外的钱没到账时显示服务端原文", async () => {
    const post = renderPage(["ticket.refund.request", "ticket.refund.view"]);
    await waitFor(() => expect(screen.queryByTestId("ticket-refund-cases-panel")?.textContent ?? "").toContain(
      "多人通票退过部分客人后，整票从未核销又遇到五种退款情形的，其余客人的余额按普通退款一次退清；安全例外退的钱没到账的先处理完。"));
    const message = "票 TN-1 按安全例外退的钱还没到账，先处理完再办理";
    post.mockRejectedValueOnce(Object.assign(new Error(message), { detail: { status: 409 }, code: "STATE_CONFLICT", detailCode: "TICKET_SAFETY_REFUND_UNSETTLED" }));

    await userEvent.selectOptions(screen.getByTestId("ticket-refund-reason-code"), "event_cancelled");
    await userEvent.type(screen.getByTestId("ticket-refund-responsible-entity"), "be_x");
    await userEvent.type(screen.getByTestId("ticket-refund-reason"), "演出取消");
    await userEvent.click(screen.getByTestId("ticket-refund-request"));

    await waitFor(() => expect(screen.getByTestId("ticket-orders-error").textContent).toContain(message));
  });

  it("待审批退款显示理由类别，审批人填意见后批准或驳回", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const post = renderPage(["ticket.refund.approve", "ticket.refund.view"]);
    await waitFor(() => expect(screen.queryByTestId("ticket-refund-pending-row-r-req")).not.toBeNull());
    expect(screen.getByTestId("ticket-refund-pending-row-r-req").textContent).toContain("最高权限逐笔放行");
    expect(screen.queryByTestId("ticket-refund-pending-row-r-ok")).toBeNull();
    // 2026-10-25 操作员更正撤回客人自助退票：退款都由员工发起时填责任主体，批准处不再设补填栏。
    expect(screen.queryByTestId("ticket-refund-decision-entity")).toBeNull();

    await userEvent.click(screen.getByTestId("ticket-refund-approve-r-req"));
    await waitFor(() => expect(screen.getByTestId("ticket-orders-error").textContent).toContain("审批意见"));
    expect(post).not.toHaveBeenCalled();

    await userEvent.type(screen.getByTestId("ticket-refund-decision-note"), "逐笔放行");
    await userEvent.click(screen.getByTestId("ticket-refund-approve-r-req"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/ticketing/refunds/r-req/approve", { action: "approve", reason: "逐笔放行" }));
    await waitFor(() => expect(screen.getByTestId("ticket-refund-reject-r-req")).not.toBeDisabled());
    await userEvent.click(screen.getByTestId("ticket-refund-reject-r-req"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/ticketing/refunds/r-req/reject", { action: "reject", reason: "逐笔放行" }));
  });

  it("登记通票安全事件带人份与当时情形；待批准事件可批准，已批准事件显示批准人与依据", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const post = renderPage(["ticket.refund.request", "ticket.refund.approve", "ticket.refund.view"]);
    await waitFor(() => expect(screen.queryByTestId("ticket-safety-event-row-tse-1")).not.toBeNull());
    expect(screen.getByTestId("ticket-safety-event-row-tse-2").textContent).toContain("当班夜班值班经理");
    expect(screen.getByTestId("ticket-safety-event-row-tse-2").textContent).toContain("恢复本次 1 次完整补偿使用机会");
    expect(screen.queryByTestId("ticket-safety-approve-tse-2")).toBeNull();

    await userEvent.type(screen.getByTestId("ticket-safety-instance"), "tkt_1");
    await userEvent.clear(screen.getByTestId("ticket-safety-slot"));
    await userEvent.type(screen.getByTestId("ticket-safety-slot"), "2");
    await userEvent.type(screen.getByTestId("ticket-safety-reason"), "情绪失控");
    await userEvent.type(screen.getByTestId("ticket-safety-situation"), "场内冲突");
    await userEvent.type(screen.getByTestId("ticket-safety-entity"), "be_amusement");
    await userEvent.click(screen.getByTestId("ticket-safety-request"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/ticketing/safety-events", {
      ticketInstanceId: "tkt_1", slotIndex: 2, reason: "情绪失控", situation: "场内冲突", responsibleEntityId: "be_amusement",
    }));

    await userEvent.type(screen.getByTestId("ticket-refund-decision-note"), "核实属实");
    await waitFor(() => expect(screen.getByTestId("ticket-safety-approve-tse-1")).not.toBeDisabled());
    await userEvent.click(screen.getByTestId("ticket-safety-approve-tse-1"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/ticketing/safety-events/tse-1/approve", { action: "approve", reason: "核实属实" }));
  });

  // PGM:528「任一节点驳回则整单退回起草人」「尚未批准的申请可由申请人主动撤回」；BSM:804 由夜班值班经理及以上批准。
  it("值班经理写了意见可以驳回安全事件", async () => {
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    const post = renderPage(["ticket.refund.approve", "ticket.refund.view"]);
    await waitFor(() => expect(screen.queryByTestId("ticket-safety-reject-tse-1")).not.toBeNull());

    await userEvent.type(screen.getByTestId("ticket-refund-decision-note"), "登记错了客人");
    await userEvent.click(screen.getByTestId("ticket-safety-reject-tse-1"));

    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/ticketing/safety-events/tse-1/reject", { action: "reject", reason: "登记错了客人" }));
    expect(confirm.mock.calls[0]?.[0]).toContain("驳回安全事件");
  });

  it("没写意见点驳回不发请求", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const post = renderPage(["ticket.refund.approve", "ticket.refund.view"]);
    await waitFor(() => expect(screen.queryByTestId("ticket-safety-reject-tse-1")).not.toBeNull());

    await userEvent.click(screen.getByTestId("ticket-safety-reject-tse-1"));

    await waitFor(() => expect(screen.getByTestId("ticket-orders-error").textContent).toContain("审批意见"));
    expect(post).not.toHaveBeenCalled();
  });

  it("登记人自己那行只有撤回登记，没有批准和驳回；别人的行不能撤回", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const post = renderPage(["ticket.refund.request", "ticket.refund.approve", "ticket.refund.view"]);
    await waitFor(() => expect(screen.queryByTestId("ticket-safety-withdraw-tse-3")).not.toBeNull());
    expect(screen.queryByTestId("ticket-safety-approve-tse-3")).toBeNull();
    expect(screen.queryByTestId("ticket-safety-reject-tse-3")).toBeNull();
    expect(screen.queryByTestId("ticket-safety-withdraw-tse-1")).toBeNull();
    expect(screen.getByTestId("ticket-refund-cases-panel").textContent).toContain("登记错了，批准前本人可以撤回");

    await userEvent.click(screen.getByTestId("ticket-safety-withdraw-tse-3"));

    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/ticketing/safety-events/tse-3/withdraw", { action: "withdraw" }));
  });

  it("没有申请权限的看不到撤回", async () => {
    renderPage(["ticket.refund.approve", "ticket.refund.view"]);
    await waitFor(() => expect(screen.queryByTestId("ticket-safety-reject-tse-1")).not.toBeNull());
    expect(screen.queryByTestId("ticket-safety-withdraw-tse-3")).toBeNull();
    expect(screen.queryByTestId("ticket-safety-approve-tse-3")).toBeNull();
  });

  it("已驳回的行显示办理人和说明；写明最高权限本人提的当场生效", async () => {
    renderPage(["ticket.refund.view"]);
    await waitFor(() => expect(screen.queryByTestId("ticket-safety-event-row-tse-4")?.textContent ?? "").toContain("登记错了客人"));
    expect(screen.getByTestId("ticket-safety-event-row-tse-4").textContent).toContain("已驳回");
    expect(screen.getByTestId("ticket-safety-event-row-tse-4").textContent).toContain("usr_night");
    expect(screen.getByTestId("ticket-refund-cases-panel").textContent).toContain("最高权限本人提的当场生效");
  });
});
