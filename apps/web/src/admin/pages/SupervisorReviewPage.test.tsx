// 文件版本：V0.14
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { SupervisorReviewPage } from "./SupervisorReviewPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";
import { retroApp } from "./retro/retroTestData";

const POLICIES = [
  { id: "sp-1", policy_code: "POL-1", action_type: "contract_violation", required_level: 3, blocks_by_default: true, required_evidence_types: ["contract"], status: "active" },
  { id: "sp-2", policy_code: "POL-2", action_type: "billing_discount", required_level: 2, blocks_by_default: false, required_evidence_types: [], status: "disabled" },
];

const REAL_POLICIES = [
  {"policy_code": "staff_shift_publish", "action_type": "staff.shift.publish", "required_evidence_types": ["reason"], "status": "active", "blocks_by_default": true},
  {"policy_code": "staff_penalty_cap_adjust", "action_type": "staff.payroll.penalty_cap.adjust", "required_evidence_types": ["reason", "before_after"], "status": "active", "blocks_by_default": true},
  {"policy_code": "manual_release_l2", "action_type": "manual_release", "required_evidence_types": ["operator_note", "evidence_attachment"], "status": "active", "blocks_by_default": true},
  {"policy_code": "bill_waiver_l3", "action_type": "bill_waiver", "required_evidence_types": ["reason", "evidence_attachment"], "status": "active", "blocks_by_default": true},
  {"policy_code": "refund_l2", "action_type": "refund", "required_evidence_types": ["reason"], "status": "active", "blocks_by_default": true},
  {"policy_code": "ar_ap_adjustment_l3", "action_type": "ar_ap_adjustment", "required_evidence_types": ["reason", "before_after"], "status": "active", "blocks_by_default": true},
  {"policy_code": "contract_violation_l3", "action_type": "contract_violation", "required_evidence_types": ["violation_summary", "contract_snapshot"], "status": "active", "blocks_by_default": true},
  {"policy_code": "base_definition_violation_l3", "action_type": "base_definition_violation", "required_evidence_types": ["violation_summary", "definition_snapshot"], "status": "active", "blocks_by_default": true},
  {"policy_code": "permission_grant_l1", "action_type": "permission_grant_l1", "required_evidence_types": ["reason"], "status": "active", "blocks_by_default": true},
  {"policy_code": "permission_grant_l2", "action_type": "permission_grant_l2", "required_evidence_types": ["reason"], "status": "active", "blocks_by_default": true},
  {"policy_code": "permission_grant_l3", "action_type": "permission_grant_l3", "required_evidence_types": ["reason"], "status": "active", "blocks_by_default": true},
  {"policy_code": "tax_rule_adjustment_l3", "action_type": "finance.tax_rule.adjust", "required_evidence_types": ["reason", "before_after"], "status": "active", "blocks_by_default": true},
];

function envelope(items: unknown[]): Response {
  return new Response(
    JSON.stringify({ success: true, code: "OK", message: "success", data: { items, page: 1, page_size: 50, total: items.length } }),
    { status: 200, headers: { "content-type": "application/json" } },
  );
}

const PENDING = [
  { decision: { review_id: "review_p1", policy_code: "bar_bill_waiver_block", action_type: "bar.bill_waiver", object_type: "bar_bill", object_id: "b1", initiated_by: "u-9", approval_level: "one_level_up", required_level: 2, review_status: "pending_review" },
    schedule: { review_id: "review_p1", beneficiary_id: "usr_benef", due_at: "2026-09-07T02:00:00Z", escalation_count: 1, escalated_at: "2026-09-06T02:00:00Z", forwarded_to: null } },
  { decision: { review_id: "review_p2", policy_code: "contract_violation_l3", action_type: "contract_violation", object_type: "合同", object_id: "c1", initiated_by: "u-9", approval_level: "two_levels_up", required_level: 3, review_status: "pending_review" },
    schedule: { review_id: "review_p2", beneficiary_id: null, due_at: "2026-09-07T02:00:00Z", escalation_count: 0, escalated_at: null, forwarded_to: null } },
  { decision: { review_id: "review_p3", policy_code: "refund_l2", action_type: "refund", object_type: "票据", object_id: "t1", initiated_by: null, approval_level: "one_level_up", required_level: 2, review_status: "pending_review" },
    schedule: { review_id: "review_p3", beneficiary_id: "usr_benef", due_at: "2026-09-07T02:00:00Z", escalation_count: 0, escalated_at: null, forwarded_to: null } },
  { decision: { review_id: "review_p4", policy_code: "bar_bill_waiver_block", action_type: "bar.bill_waiver", object_type: "bar_bill", object_id: "b2", initiated_by: "u1", approval_level: "one_level_up", required_level: 2, review_status: "pending_review" },
    schedule: { review_id: "review_p4", beneficiary_id: "usr_benef", due_at: "2026-09-07T02:00:00Z", escalation_count: 0, escalated_at: null, forwarded_to: null } },
  { decision: { review_id: "review_p5", policy_code: "bar_bill_waiver_block", action_type: "bar.bill_waiver", object_type: "bar_bill", object_id: "b3", initiated_by: "u-9", approval_level: "one_level_up", required_level: 2, review_status: "pending_review" },
    schedule: { review_id: "review_p5", beneficiary_id: "u1", due_at: "2026-09-07T02:00:00Z", escalation_count: 0, escalated_at: null, forwarded_to: null } },
];

function raw(data: unknown): Response {
  return new Response(
    JSON.stringify({ success: true, code: "OK", message: "success", data }),
    { status: 200, headers: { "content-type": "application/json" } },
  );
}

function makeApi(options: { policies?: unknown[]; pending?: unknown[]; reviewStatus?: string; rejectAction?: string } = {}): AdminApi {
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL) => {
    const url = String(input);
    if (url.includes("supervisor-review-policies")) return Promise.resolve(envelope(options.policies ?? POLICIES));
    if (url.includes("supervisor-review/evaluate")) return Promise.resolve(raw({ review_id: "review_1", blocked: true, review_status: "pending_review", required_level: 3 }));
    if (url.includes("supervisor-review/pending")) return Promise.resolve(envelope(options.pending ?? PENDING));
    if (options.rejectAction && url.endsWith(`/${options.rejectAction}`)) return Promise.resolve(new Response(JSON.stringify({ success: false, code: "BENEFICIARY_REQUIRED", message: "直接受益人未登记" }), { status: 400, headers: { "content-type": "application/json" } }));
    if (url.includes("/approve")) return Promise.resolve(raw({ review_id: "review_p1", review_status: options.reviewStatus ?? "approved" }));
    if (url.includes("/forward")) return Promise.resolve(raw({ review_id: "review_p1", forwarded_to: "usr_x", due_at: "2026-09-09T02:00:00Z", escalation_count: 0 }));
    // 第十八批 DH 段第 395 条 E1-R17：追溯适用申请详情（待复核行点「查看追溯申请」读它）。
    if (url.includes("/settlement/config/retro-applications/")) return Promise.resolve(raw(retroApp()));
    return Promise.resolve(envelope([]));
  }));
  return new AdminApi("test-token");
}

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
const MANAGE_ONLY_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: ["governance.supervisor_review.view", "governance.supervisor_review.manage"], denies: [], wildcard: false } };

function renderPage(effectivePermissions: EffectivePermissionsState = ADMIN_PERMS, options: Parameters<typeof makeApi>[0] = {}) {
  const props: AdminPageProps = {
    api: makeApi(options),
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions,
  };
  render(<SupervisorReviewPage {...props} />);
  return props;
}

async function evaluateOnce() {
  await waitFor(() => expect(screen.getByTestId("supervisor-review-form")).toBeTruthy());
  fireEvent.change(screen.getByTestId("supervisor-review-object-id"), { target: { value: "ct-2026-018" } });
  fireEvent.change(screen.getByTestId("supervisor-review-violation-summary"), { target: { value: "合同主体不一致" } });
  fireEvent.click(screen.getByTestId("supervisor-review-evaluate"));
  await waitFor(() => expect(screen.getByTestId("supervisor-review-current-review").textContent).toContain("review_1"));
}

// M007-A-05 / F-08（PGM-1.18 全中文；PGM-1.10 一个功能一个权限点）
describe("SupervisorReviewPage 结果提示全中文 + 审批权限点", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/governance/supervisor-review");
  });

  it("评估成功 → 交给主壳的是中文句子，且审批按钮对持有 approve 权限者可用", async () => {
    const props = renderPage();
    await evaluateOnce();
    expect(props.setActionResult).toHaveBeenCalledWith(expect.stringMatching(/^已生成待复核记录：review_1/));
    expect((screen.getByTestId("supervisor-review-approve") as HTMLButtonElement).disabled).toBe(false);
  });

  it("只有 manage 没有 approve 权限 → 能评估、不能审批", async () => {
    renderPage(MANAGE_ONLY_PERMS);
    await evaluateOnce();
    expect((screen.getByTestId("supervisor-review-approve") as HTMLButtonElement).disabled).toBe(true);
  });

  // M007-R6-03（PGM-1.7.1「任一节点驳回则整单退回起草人」）：本页可驳回，提交 decision=rejected，结果为中文句子；无 approve 权限时不可用。
  it("驳回 → 提交 decision=rejected 且结果为中文句子", async () => {
    const props = renderPage();
    await waitFor(() => expect(screen.getByTestId("supervisor-review-pending-select-review_p1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("supervisor-review-pending-select-review_p1"));
    fireEvent.change(screen.getByTestId("supervisor-review-evidence-attachment"), { target: { value: "att-1" } });
    fireEvent.change(screen.getByTestId("supervisor-review-approval-comment"), { target: { value: "证据不足，退回起草人" } });
    vi.spyOn(window, "confirm").mockReturnValue(true);
    fireEvent.click(screen.getByTestId("supervisor-review-reject"));
    const fetchMock = vi.mocked(globalThis.fetch);
    await waitFor(() => expect(fetchMock.mock.calls.some(([input]) => String(input).includes("/supervisor-review/review_p1/approve"))).toBe(true));
    const call = fetchMock.mock.calls.find(([input]) => String(input).includes("/review_p1/approve"));
    const body = JSON.parse(String((call?.[1] as RequestInit | undefined)?.body));
    expect(body.decision).toBe("rejected");
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalledWith(expect.stringMatching(/^复核单 .* 已驳回，整单退回起草人/)));
  });

  it("只有 manage 没有 approve 权限 → 不能驳回", async () => {
    renderPage(MANAGE_ONLY_PERMS);
    await evaluateOnce();
    expect((screen.getByTestId("supervisor-review-reject") as HTMLButtonElement).disabled).toBe(true);
  });

  it("待复核清单展示到期与升级次数；转交提交 forwarded_to、不发写死备注（198-R5）且结果为中文句子（PGM-1.7.1）", async () => {
    const props = renderPage();
    await waitFor(() => expect(screen.getByTestId("supervisor-review-pending-review_p1")).toBeTruthy());
    const row = screen.getByTestId("supervisor-review-pending-review_p1").textContent ?? "";
    expect(row).toContain("review_p1");
    expect(row).toContain("已升级 1 次");
    fireEvent.click(screen.getByTestId("supervisor-review-pending-select-review_p1"));
    fireEvent.change(screen.getByTestId("supervisor-review-forward-target"), { target: { value: "usr_x" } });
    fireEvent.click(screen.getByTestId("supervisor-review-forward"));
    const fetchMock = vi.mocked(globalThis.fetch);
    await waitFor(() => expect(fetchMock.mock.calls.some(([input]) => String(input).includes("/supervisor-review/review_p1/forward"))).toBe(true));
    const call = fetchMock.mock.calls.find(([input]) => String(input).includes("/forward"));
    const body = JSON.parse(String((call?.[1] as RequestInit | undefined)?.body));
    expect(body.forwarded_to).toBe("usr_x");
    expect(body).not.toHaveProperty("operator_note");
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalledWith(expect.stringMatching(/^复核单 review_p1 已转交给 usr_x/)));
  });

  it("待复核清单展示直接受益人", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("supervisor-review-pending-review_p1")).toBeTruthy());
    expect(screen.getByTestId("supervisor-review-pending-review_p1").textContent ?? "").toContain("usr_benef");
    expect(screen.getByTestId("supervisor-review-pending-review_p2").textContent ?? "").toContain("-");
  });

  it("合同违规待审行没有直接受益人 → 仍可提交合法转交", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("supervisor-review-pending-select-review_p2")).toBeTruthy());
    fireEvent.click(screen.getByTestId("supervisor-review-pending-select-review_p2"));
    fireEvent.change(screen.getByTestId("supervisor-review-forward-target"), { target: { value: "usr_x" } });
    fireEvent.click(screen.getByTestId("supervisor-review-forward"));
    await waitFor(() => expect(vi.mocked(fetch).mock.calls.some(([input]) => String(input).includes("/review_p2/forward"))).toBe(true));
  });

  it("退款待审行没有申请人 → 转交被拦且不发请求", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("supervisor-review-pending-select-review_p3")).toBeTruthy());
    fireEvent.click(screen.getByTestId("supervisor-review-pending-select-review_p3"));
    fireEvent.change(screen.getByTestId("supervisor-review-forward-target"), { target: { value: "usr_x" } });
    fireEvent.click(screen.getByTestId("supervisor-review-forward"));
    expect(screen.getByTestId("supervisor-review-error").textContent).toContain("申请人未登记，不能转交");
    const fetchMock = vi.mocked(globalThis.fetch);
    expect(fetchMock.mock.calls.some(([input]) => String(input).includes("/forward"))).toBe(false);
  });

  it("申请人用登录名转交给自己 → 被拦", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("supervisor-review-pending-select-review_p4")).toBeTruthy());
    fireEvent.click(screen.getByTestId("supervisor-review-pending-select-review_p4"));
    fireEvent.change(screen.getByTestId("supervisor-review-forward-target"), { target: { value: "admin" } });
    fireEvent.click(screen.getByTestId("supervisor-review-forward"));
    expect(screen.getByTestId("supervisor-review-error").textContent).toContain("不得转交给申请人本人");
    const fetchMock = vi.mocked(globalThis.fetch);
    expect(fetchMock.mock.calls.some(([input]) => String(input).includes("/forward"))).toBe(false);
  });

  it("直接受益人用登录名转交给自己 → 被拦", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("supervisor-review-pending-select-review_p5")).toBeTruthy());
    fireEvent.click(screen.getByTestId("supervisor-review-pending-select-review_p5"));
    fireEvent.change(screen.getByTestId("supervisor-review-forward-target"), { target: { value: "admin" } });
    fireEvent.click(screen.getByTestId("supervisor-review-forward"));
    expect(screen.getByTestId("supervisor-review-error").textContent).toContain("不得转交给直接受益人");
    const fetchMock = vi.mocked(globalThis.fetch);
    expect(fetchMock.mock.calls.some(([input]) => String(input).includes("/forward"))).toBe(false);
  });

  it("不得转交给申请人本人", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("supervisor-review-pending-select-review_p1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("supervisor-review-pending-select-review_p1"));
    fireEvent.change(screen.getByTestId("supervisor-review-forward-target"), { target: { value: "u-9" } });
    fireEvent.click(screen.getByTestId("supervisor-review-forward"));
    expect(screen.getByTestId("supervisor-review-error").textContent).toContain("不得转交给申请人本人");
    const fetchMock = vi.mocked(globalThis.fetch);
    expect(fetchMock.mock.calls.some(([input]) => String(input).includes("/forward"))).toBe(false);
  });

  it("最终审批人不能是当前申请人", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("supervisor-review-form")).toBeTruthy());
    fireEvent.change(screen.getByTestId("supervisor-review-violation-summary"), { target: { value: "合同主体不一致" } });
    fireEvent.change(screen.getByTestId("supervisor-review-final-approver"), { target: { value: "u1" } });
    fireEvent.click(screen.getByTestId("supervisor-review-evaluate"));
    expect(screen.getByTestId("supervisor-review-error").textContent).toContain("不能指定申请人为最终审批人");
    const fetchMock = vi.mocked(globalThis.fetch);
    expect(fetchMock.mock.calls.some(([input]) => String(input).includes("/evaluate"))).toBe(false);
  });

  it("最终审批人填登录名也按申请人拦住", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("supervisor-review-form")).toBeTruthy());
    fireEvent.change(screen.getByTestId("supervisor-review-violation-summary"), { target: { value: "合同主体不一致" } });
    fireEvent.change(screen.getByTestId("supervisor-review-final-approver"), { target: { value: "admin" } });
    fireEvent.click(screen.getByTestId("supervisor-review-evaluate"));
    expect(screen.getByTestId("supervisor-review-error").textContent).toContain("不能指定申请人为最终审批人");
    const fetchMock = vi.mocked(globalThis.fetch);
    expect(fetchMock.mock.calls.some(([input]) => String(input).includes("/evaluate"))).toBe(false);
  });

  it("最终审批人不能是直接受益人", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("supervisor-review-form")).toBeTruthy());
    fireEvent.change(screen.getByTestId("supervisor-review-violation-summary"), { target: { value: "合同主体不一致" } });
    fireEvent.change(screen.getByTestId("supervisor-review-beneficiary"), { target: { value: "usr_benef" } });
    fireEvent.change(screen.getByTestId("supervisor-review-final-approver"), { target: { value: "usr_benef" } });
    fireEvent.click(screen.getByTestId("supervisor-review-evaluate"));
    expect(screen.getByTestId("supervisor-review-error").textContent).toContain("不能指定直接受益人为最终审批人");
    const fetchMock = vi.mocked(globalThis.fetch);
    expect(fetchMock.mock.calls.some(([input]) => String(input).includes("/evaluate"))).toBe(false);
  });

  it("对象编号不预填；为空点评估不发请求并提示（第 229 条 229-R10⑤）", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("supervisor-review-form")).toBeTruthy());
    expect((screen.getByTestId("supervisor-review-object-id") as HTMLInputElement).value).toBe("");
    fireEvent.change(screen.getByTestId("supervisor-review-violation-summary"), { target: { value: "合同主体不一致" } });
    fireEvent.click(screen.getByTestId("supervisor-review-evaluate"));
    expect(screen.getByTestId("supervisor-review-error").textContent).toContain("对象编号不能为空。");
    const fetchMock = vi.mocked(globalThis.fetch);
    expect(fetchMock.mock.calls.some(([input]) => String(input).includes("/evaluate"))).toBe(false);
  });

  it("待审行没有申请人 → 不能放行或驳回", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("supervisor-review-pending-select-review_p3")).toBeTruthy());
    fireEvent.click(screen.getByTestId("supervisor-review-pending-select-review_p3"));
    fireEvent.change(screen.getByTestId("supervisor-review-approval-comment"), { target: { value: "同意放行" } });
    vi.spyOn(window, "confirm").mockReturnValue(true);
    fireEvent.click(screen.getByTestId("supervisor-review-approve"));
    expect(screen.getByTestId("supervisor-review-error").textContent).toContain("申请人未登记，不能放行或驳回");
    const fetchMock = vi.mocked(globalThis.fetch);
    expect(fetchMock.mock.calls.some(([input]) => String(input).includes("/approve"))).toBe(false);
  });

  it("待审动作对不上目录 → 提交服务端校验", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("supervisor-review-pending-select-review_p1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("supervisor-review-pending-select-review_p1"));
    fireEvent.change(screen.getByTestId("supervisor-review-approval-comment"), { target: { value: "同意放行" } });
    vi.spyOn(window, "confirm").mockReturnValue(true);
    fireEvent.click(screen.getByTestId("supervisor-review-approve"));
    await waitFor(() => expect(vi.mocked(fetch).mock.calls.some(([input]) => String(input).includes("/review_p1/approve"))).toBe(true));
  });

  it("动作类型选项与服务端策略一致：无「账单折扣」，有免单 / 退款 / 调账", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("supervisor-review-action-type")).toBeTruthy());
    const options = Array.from((screen.getByTestId("supervisor-review-action-type") as HTMLSelectElement).options).map((option) => option.value);
    expect(options).not.toContain("billing_discount");
    expect(options).toEqual(expect.arrayContaining(["bill_waiver", "refund", "ar_ap_adjustment"]));
  });
});

describe("SupervisorReviewPage KPI 聚焦视图", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/governance/supervisor-review");
  });

  it("点“默认阻断” → URL 带 ?kpi=policies&subset=blocked，聚焦只剩默认阻断策略", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("supervisor-review-kpi-blocked")).toBeTruthy());
    fireEvent.click(screen.getByTestId("supervisor-review-kpi-blocked"));
    expect(window.location.search).toContain("kpi=policies");
    expect(window.location.search).toContain("subset=blocked");
    expect(screen.getByTestId("supervisor-review-kpi-focus-banner").textContent).toContain("正在查看：默认阻断（1）");
    const table = screen.getByTestId("supervisor-review-table").textContent ?? "";
    expect(table).toContain("POL-1");
    expect(table).not.toContain("POL-2");
    expect(screen.queryByTestId("supervisor-review-summary")).toBeNull();
    expect(screen.queryByTestId("supervisor-review-form")).toBeNull();
  });

  it("聚焦后点「返回全部」→ 恢复 KPI 卡+评估表单+全量策略", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("supervisor-review-kpi-total")).toBeTruthy());
    fireEvent.click(screen.getByTestId("supervisor-review-kpi-total"));
    fireEvent.click(screen.getByTestId("supervisor-review-kpi-focus-clear"));
    expect(window.location.search).not.toContain("kpi=");
    expect(screen.getByTestId("supervisor-review-summary")).toBeTruthy();
    expect(screen.getByTestId("supervisor-review-form")).toBeTruthy();
    expect(screen.getByTestId("supervisor-review-table").textContent).toContain("POL-2");
  });

  it("KPI 子标签与动作类型列为中文，不含 blocksByDefault/英文枚举", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("supervisor-review-summary")).toBeTruthy());
    const summary = screen.getByTestId("supervisor-review-summary").textContent ?? "";
    expect(summary).not.toContain("blocksByDefault");
    const table = screen.getByTestId("supervisor-review-table").textContent ?? "";
    expect(table).toContain("合同违规");
    expect(table).not.toContain("contract_violation");
  });
});

describe("SupervisorReviewPage 行明细抽屉", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/governance/supervisor-review");
  });

  it("点策略行 → 抽屉含该行动作类型（中文）与默认阻断（是/否），无英文枚举，Esc 关闭", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("supervisor-review-row-POL-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("supervisor-review-row-POL-1"));
    const drawer = screen.getByTestId("row-detail-drawer");
    expect(drawer.textContent).toContain("合同违规");
    expect(drawer.textContent).toContain("是");
    expect(drawer.textContent).not.toContain("contract_violation");
    expect(drawer.textContent).not.toContain("blocksByDefault");
    fireEvent.keyDown(window, { key: "Escape" });
    await waitFor(() => expect(screen.queryByTestId("row-detail-drawer")).toBeNull());
  });
});

describe("M043 真实审批信封与既有规则", () => {
  afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); window.history.replaceState({}, "", "/admin/governance/supervisor-review"); });

  async function select(id = "review_p1") {
    await waitFor(() => expect(screen.getByTestId(`supervisor-review-pending-select-${id}`)).toBeTruthy());
    fireEvent.click(screen.getByTestId(`supervisor-review-pending-select-${id}`));
    fireEvent.change(screen.getByTestId("supervisor-review-approval-comment"), { target: { value: "已核对凭据" } });
    vi.spyOn(window, "confirm").mockReturnValue(true);
  }

  it.each([
    ["pending_review", "当前节点已通过，等待后续节点审批"],
    ["approved", "全部节点已通过，单据生效"],
  ])("批准返回 %s 如实显示节点状态", async (status, message) => {
    const props = renderPage(ADMIN_PERMS, { reviewStatus: status });
    await select();
    fireEvent.click(screen.getByTestId("supervisor-review-approve"));
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalledWith(expect.stringContaining(message)));
    const call = vi.mocked(fetch).mock.calls.find(([url]) => String(url).includes("/review_p1/approve"));
    expect(JSON.parse(String(call?.[1]?.body))).toMatchObject({ decision: "approved", evidence_attachment_ids: [], comment: "已核对凭据" });
    expect(window.confirm).toHaveBeenCalledWith(expect.stringContaining("当前节点"));
  });

  it.each(["approve", "reject"])("%s 按 policyCode 而非动作名要求免单附件", async (button) => {
    const pending = [{ ...PENDING[0], decision: { ...PENDING[0]!.decision, policy_code: "bill_waiver_l3" } }];
    const props = renderPage(ADMIN_PERMS, { policies: REAL_POLICIES, pending });
    await select();
    fireEvent.click(screen.getByTestId(`supervisor-review-${button}`));
    expect(screen.getByTestId("supervisor-review-error").textContent).toContain("请填写证据附件编号");
    expect(window.confirm).not.toHaveBeenCalled();
    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).includes("/approve"))).toBe(false);
    fireEvent.change(screen.getByTestId("supervisor-review-evidence-attachment"), { target: { value: " att-1 " } });
    fireEvent.click(screen.getByTestId(`supervisor-review-${button}`));
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalled());
    const call = vi.mocked(fetch).mock.calls.find(([url]) => String(url).includes("/approve"));
    expect(JSON.parse(String(call?.[1]?.body))).toMatchObject({ evidence_attachment_ids: ["att-1"], decision: button === "approve" ? "approved" : "rejected" });
  });

  it.each(["contract_violation_l3", "refund_l2"])("%s 非附件证据不强迫填附件", async (policyCode) => {
    const pending = [{ ...PENDING[0], decision: { ...PENDING[0]!.decision, policy_code: policyCode, action_type: policyCode === "refund_l2" ? "refund" : "contract_violation" } }];
    const props = renderPage(ADMIN_PERMS, { policies: REAL_POLICIES, pending });
    await select();
    fireEvent.click(screen.getByTestId("supervisor-review-approve"));
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalled());
    const call = vi.mocked(fetch).mock.calls.find(([url]) => String(url).includes("/approve"));
    expect(JSON.parse(String(call?.[1]?.body)).evidence_attachment_ids).toEqual([]);
  });

  it.each(["approve", "forward"])("%s 如实显示服务端拒绝，不报告成功", async (action) => {
    const pending = [{ ...PENDING[0], schedule: { ...PENDING[0]!.schedule, beneficiary_id: null } }];
    const props = renderPage(ADMIN_PERMS, { pending, rejectAction: action });
    await select();
    fireEvent.change(screen.getByTestId("supervisor-review-forward-target"), { target: { value: "usr_x" } });
    fireEvent.click(screen.getByTestId(`supervisor-review-${action}`));
    await waitFor(() => expect(screen.getByTestId("supervisor-review-error").textContent).toContain("直接受益人未登记"));
    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).endsWith(`/${action}`))).toBe(true);
    expect(props.setActionResult).toHaveBeenCalledExactlyOnceWith(expect.objectContaining({ status: "failed", message: "直接受益人未登记" }));
  });

  it.each([
    ["review_p4", "不能复核自己发起的单"],
    ["review_p5", "直接受益人不能复核"],
  ])("%s 放行拒绝利益冲突", async (id, message) => {
    renderPage();
    await select(id);
    fireEvent.click(screen.getByTestId("supervisor-review-approve"));
    expect(screen.getByTestId("supervisor-review-error").textContent).toContain(message);
    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).includes("/approve"))).toBe(false);
  });

  it.each(["bill_waiver", "refund", "ar_ap_adjustment"])("%s 评估先提示受益人，填写后提交，不发写死备注（198-R5）", async (action) => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("supervisor-review-action-type")).toBeTruthy());
    fireEvent.change(screen.getByTestId("supervisor-review-action-type"), { target: { value: action } });
    fireEvent.change(screen.getByTestId("supervisor-review-violation-summary"), { target: { value: "已核对业务原因" } });
    fireEvent.change(screen.getByTestId("supervisor-review-object-id"), { target: { value: "ct-2026-018" } });
    fireEvent.click(screen.getByTestId("supervisor-review-evaluate"));
    expect(screen.getByTestId("supervisor-review-error").textContent).toContain("请填写直接受益人用户编号");
    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).includes("/evaluate"))).toBe(false);
    fireEvent.change(screen.getByTestId("supervisor-review-beneficiary"), { target: { value: "usr_benef" } });
    fireEvent.click(screen.getByTestId("supervisor-review-evaluate"));
    await waitFor(() => expect(screen.getByTestId("supervisor-review-current-review").textContent).toContain("review_1"));
    const call = vi.mocked(fetch).mock.calls.find(([url]) => String(url).includes("/evaluate"));
    expect(JSON.parse(String(call?.[1]?.body))).toMatchObject({ action_type: action, beneficiary_id: "usr_benef", amount_cent: 0 });
    expect(JSON.parse(String(call?.[1]?.body))).not.toHaveProperty("operator_note");
  });

  it("真实目录、待审枚举及抽屉均显示中文，未知枚举不泄漏原码", async () => {
    renderPage(ADMIN_PERMS, { policies: [...REAL_POLICIES, { policy_code: "unknown-policy-id", action_type: "future_action", required_evidence_types: ["future_evidence"], status: "active" }] });
    await select();
    const table = screen.getByTestId("supervisor-review-table");
    for (const row of REAL_POLICIES) {
      expect(table.textContent).toContain(row.policy_code);
      const actionCell = screen.getByText(row.policy_code).closest("tr")?.children[1];
      expect(actionCell?.textContent).toMatch(/[\u4e00-\u9fff]/);
      expect(actionCell?.textContent).not.toContain(row.action_type);
      const evidenceCell = screen.getByText(row.policy_code).closest("tr")?.children[4];
      for (const code of row.required_evidence_types) expect(evidenceCell?.textContent).not.toContain(code);
    }
    for (const row of REAL_POLICIES) {
      const policyRow = screen.getByTestId(`supervisor-review-row-${row.policy_code}`);
      fireEvent.click(policyRow);
      expect(screen.getByTestId("row-detail-drawer").textContent).toContain(row.policy_code);
      fireEvent.keyDown(window, { key: "Escape" });
      await waitFor(() => expect(screen.queryByTestId("row-detail-drawer")).toBeNull());
    }
    expect(table.textContent).not.toContain("future_action");
    expect(table.textContent).not.toContain("future_evidence");
    const pending = screen.getByTestId("supervisor-review-pending").textContent;
    for (const code of ["bar.bill_waiver", "bar_bill", "one_level_up", "two_levels_up"]) expect(pending).not.toContain(code);
    fireEvent.click(screen.getByText("bill_waiver_l3"));
    expect(screen.getByTestId("row-detail-drawer").textContent).toContain("免单");
    expect(screen.getByTestId("row-detail-drawer").textContent).toContain("证据附件");
    expect(screen.getByTestId("row-detail-drawer").textContent).not.toContain("evidence_attachment");
    expect(screen.getByTestId("supervisor-review-forward-target").getAttribute("aria-label")).toContain("用户编号");
    expect(screen.getByTestId("supervisor-review-forward-target").getAttribute("placeholder")).toContain("不是登录名");
    expect(screen.getByTestId("supervisor-review-final-approver").closest("label")?.textContent).toContain("用户编号");
    expect(screen.getByTestId("supervisor-review-beneficiary").closest("label")?.textContent).toContain("用户编号");
  });

  // 第 1049 条：作废申请沿用退供的动作和单号，本页不打开原件就能批，清单上要分得出来。
  it("退供的作废申请在待复核清单里写明「（申请作废）」，同一退供单号的普通退供不写", async () => {
    const row = (reviewId: string, reason: string) => ({ decision: { review_id: reviewId, policy_code: "inventory_purchase_return", action_type: "inventory.purchase_return",
      object_type: "purchase_return", object_id: "pret_1", initiated_by: "usr_buyer", approval_level: "one_level_up", required_level: 2, review_status: "pending_review", reason }, schedule: null });
    renderPage(ADMIN_PERMS, { pending: [row("review_ret", '{"quantity":3,"reason":"漏液"}'), row("review_void", '申请作废这张已批准、尚未交接的退供\n{"quantity":3,"reason":"供应商只收两箱"}')] });
    await waitFor(() => expect(screen.queryByTestId("supervisor-review-pending-review_void")?.textContent ?? "").toContain("采购退货（申请作废）"));
    expect(screen.getByTestId("supervisor-review-pending-review_ret").textContent).not.toContain("申请作废");
  });

  it("证照宽限期申请的动作类型与对象显示中文", async () => {
    const pending = [{ decision: { review_id: "review_g1", policy_code: "compliance_grace_period", action_type: "compliance.expiry_item.grace", object_type: "compliance_expiry_item", object_id: "lic-1", initiated_by: "u-m", approval_level: "top_authority", required_level: 3, review_status: "pending_review" }, schedule: null }];
    const policies = [{ policy_code: "compliance_grace_period", action_type: "compliance.expiry_item.grace", required_evidence_types: ["reason"], status: "active", blocks_by_default: true }];
    renderPage(ADMIN_PERMS, { policies, pending });
    await waitFor(() => expect(screen.getByTestId("supervisor-review-pending-review_g1").textContent).toContain("证照宽限期申请"));
    const row = screen.getByTestId("supervisor-review-pending-review_g1").textContent ?? "";
    expect(row).toContain("证照 / lic-1");
    expect(row).not.toContain("未识别类型");
    expect(screen.getByTestId("supervisor-review-row-compliance_grace_period").textContent).toContain("证照宽限期申请");
  });

  // 第 23 条 23-R4：可编辑版导出申请的动作类型与对象显示中文。
  it("可编辑版导出申请的动作类型与对象显示中文", async () => {
    const pending = [{ decision: { review_id: "review_e1", policy_code: "export_editable_copy", action_type: "security.export.editable_copy", object_type: "export_file", object_id: "exp_1", initiated_by: "u-e", approval_level: "top_authority", required_level: 3, review_status: "pending_review" }, schedule: null }];
    const policies = [{ policy_code: "export_editable_copy", action_type: "security.export.editable_copy", required_evidence_types: ["reason"], status: "active", blocks_by_default: true }];
    renderPage(ADMIN_PERMS, { policies, pending });
    await waitFor(() => expect(screen.queryByTestId("supervisor-review-pending-review_e1")?.textContent ?? "").toContain("可编辑版导出申请"));
    const row = screen.getByTestId("supervisor-review-pending-review_e1").textContent ?? "";
    expect(row).toContain("导出文件 / exp_1");
    expect(row).not.toContain("未识别类型");
    expect(screen.getByTestId("supervisor-review-row-export_editable_copy").textContent).toContain("可编辑版导出申请");
  });

  // 第十八批 I 段第 87 条 87-R1：主管复核页与审批链页读同一张码表（reviewLabels.ts），新建合同复核单显示中文。
  it("新建合同复核单的动作类型显示中文，不显示未识别类型", async () => {
    const pending = [{ decision: { review_id: "review_cn1", policy_code: "contract_new", action_type: "contract.new", object_type: "contract", object_id: "c9", initiated_by: "u-c", approval_level: "one_level_up", required_level: 1, review_status: "pending_review" }, schedule: null }];
    renderPage(ADMIN_PERMS, { pending });
    await waitFor(() => expect(screen.queryByTestId("supervisor-review-pending-review_cn1")?.textContent ?? "").toContain("新建合同"));
    const row = screen.getByTestId("supervisor-review-pending-review_cn1").textContent ?? "";
    expect(row).toContain("合同 / c9");
    expect(row).not.toContain("未识别类型");
  });

  // 第十八批 AJ 段第 236 条 236-R5⑤（PGM:287「界面全中文（所有终端零英文）」）：票种规则审批的动作类型与对象显示中文
  //   （第十八批 BP 段 300-R2 起域内票也走这道审批，名称不再限定跨域组合通票）。
  it("票种规则审批的动作类型与对象显示中文", async () => {
    const pending = [{ decision: { review_id: "review_tr1", policy_code: "ticket_type_rule_publish", action_type: "ticket.type.rule.publish", object_type: "ticket_type_rule_version", object_id: "rv-1", initiated_by: "u-t", approval_level: "specific_role", required_level: 1, review_status: "pending_review" }, schedule: null }];
    const policies = [{ policy_code: "ticket_type_rule_publish", action_type: "ticket.type.rule.publish", required_evidence_types: ["reason"], status: "active", blocks_by_default: true }];
    renderPage(ADMIN_PERMS, { policies, pending });
    await waitFor(() => expect(screen.queryByTestId("supervisor-review-pending-review_tr1")?.textContent ?? "").toContain("票种规则审批"));
    const row = screen.getByTestId("supervisor-review-pending-review_tr1").textContent ?? "";
    expect(row).toContain("票种规则版本 / rv-1");
    expect(row).not.toContain("未识别类型");
    expect(screen.getByTestId("supervisor-review-row-ticket_type_rule_publish").textContent).toContain("票种规则审批");
  });

  it("第三人不能按用户编号转交给直接受益人", async () => {
    renderPage();
    await select();
    fireEvent.change(screen.getByTestId("supervisor-review-forward-target"), { target: { value: "usr_benef" } });
    fireEvent.click(screen.getByTestId("supervisor-review-forward"));
    expect(screen.getByTestId("supervisor-review-error").textContent).toContain("不得转交给直接受益人");
    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).includes("/forward"))).toBe(false);
  });
});

// 第十八批 DH 段第 395 条 E1-R17（BSM:521「……经最高权限审批后才可执行，追溯的范围与影响金额逐笔留痕。」）：待复核清单里的追溯适用申请
// 可点开看申请摘要（各家、逐笔），对象类型显示中文。
describe("SupervisorReviewPage 追溯适用申请摘要", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("待复核行是结算配置追溯适用申请时可点开摘要，不显示「未识别类型」", async () => {
    const pending = [{ decision: { review_id: "review_retro", policy_code: "settlement_config_retroactive_apply", action_type: "settlement.config.retroactive_apply",
      object_type: "settlement_config_retro_application", object_id: "scra_9", initiated_by: "usr_cfg", approval_level: "top_authority", required_level: 3,
      review_status: "pending_review" }, schedule: null }];
    renderPage(ADMIN_PERMS, { pending });
    await waitFor(() => expect(screen.queryByTestId("supervisor-review-retro-review_retro")).not.toBeNull());
    fireEvent.click(screen.getByTestId("supervisor-review-retro-review_retro"));
    await waitFor(() => expect(screen.queryByTestId("retro-summary-scra_9")).not.toBeNull());
    const text = screen.getByTestId("retro-summary-scra_9").textContent ?? "";
    for (const expected of ["卡座提成费率", "合同晚签", "少补 ¥50.00", "多退 ¥25.00"]) expect(text).toContain(expected);
    expect(document.body.textContent).not.toContain("未识别类型");
  });
});

// 第十八批 DP 段第 512 条 512-R4（规矩 62；2026-12-10 18DP 控制席判定第 1、4 点）：批准票种规则版本被 409 PASS_POOL_OVERFLOW 拦下时当场给「提交超池审批申请」。
describe("SupervisorReviewPage 票种规则版本超池（第 512 条 512-R4）", () => {
  afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); window.history.replaceState({}, "", "/admin/governance/supervisor-review"); });

  it("批准票种规则版本被 PASS_POOL_OVERFLOW 拦下：当场出「提交超池审批申请」，提交体带 ticket_rule_version 与版本编号", async () => {
    const pending = [{ decision: { review_id: "review_rv", policy_code: "ticket_type_rule_version_publish", action_type: "ticketing.ticket_type.publish",
      object_type: "ticket_type_rule_version", object_id: "ttrv_1", initiated_by: "u-9", approval_level: "one_level_up", required_level: 2,
      review_status: "pending_review" }, schedule: null }];
    const posts: { url: string; body: Record<string, unknown> }[] = [];
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (init?.method === "POST") posts.push({ url, body: JSON.parse(String(init.body ?? "{}")) as Record<string, unknown> });
      if (url.includes("supervisor-review-policies")) return Promise.resolve(envelope(POLICIES));
      if (url.includes("supervisor-review/pending")) return Promise.resolve(envelope(pending));
      if (url.includes("/review_rv/approve")) {
        return Promise.resolve(new Response(JSON.stringify({ success: false, code: "CONFLICT", detail_code: "PASS_POOL_OVERFLOW", message: "按这个改动，以下通票第一段应分合计会超过最不利一张票的可分配池：夜场通票（一号综合体，第一段 1,600.00 元，池 1,500.00 元，每份超出 100.00 元，已批超出 0.00 元，自 2026 年 12 月 1 日起）。须先提交超池审批申请，经平台审批后才能生效（超出部分由娱乐平台公司承担）" }),
          { status: 409, headers: { "content-type": "application/json" } }));
      }
      if (init?.method === "POST") return Promise.resolve(raw({ id: "ppo_new", status: "pending" }));
      return Promise.resolve(envelope([]));
    }));
    render(<SupervisorReviewPage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
    await waitFor(() => expect(screen.queryByTestId("supervisor-review-pending-select-review_rv")).not.toBeNull());
    fireEvent.click(screen.getByTestId("supervisor-review-pending-select-review_rv"));
    fireEvent.change(screen.getByTestId("supervisor-review-approval-comment"), { target: { value: "价格核对无误" } });
    vi.spyOn(window, "confirm").mockReturnValue(true);
    fireEvent.click(screen.getByTestId("supervisor-review-approve"));
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-apply-submit")).not.toBeNull());
    fireEvent.change(screen.getByTestId("pool-overflow-apply-reason"), { target: { value: "跨域组合通票首月让利" } });
    fireEvent.click(screen.getByTestId("pool-overflow-apply-submit"));
    await waitFor(() => expect(posts.some((p) => p.url.endsWith("/settlement/config/pool-overflow-applications"))).toBe(true));
    expect(posts.find((p) => p.url.endsWith("/settlement/config/pool-overflow-applications"))?.body)
      .toMatchObject({ change_type: "ticket_rule_version", change_id: "ttrv_1", reason: "跨域组合通票首月让利" });
  });

  // R1 修复（意见 2；控制席判定第 2、4 点；规矩 19）：版本提交人已当场提交的待审申请，终审人被拦时由列表接口按改动过滤取得，写「待平台审批」与提交人，
  // 不再出提交框；终审人不是提交人、也不是最高权限，不给撤回。
  it("终审人被拦时这笔改动已有提交人的待审申请：写「已提交超池审批申请，待平台审批（提交人 …）」，不出提交框与撤回", async () => {
    const pending = [{ decision: { review_id: "review_rv", policy_code: "ticket_type_rule_version_publish", action_type: "ticketing.ticket_type.publish",
      object_type: "ticket_type_rule_version", object_id: "ttrv_1", initiated_by: "u-9", approval_level: "one_level_up", required_level: 2,
      review_status: "pending_review" }, schedule: null }];
    const application = { id: "ppo_9", change_type: "ticket_rule_version", change_id: "ttrv_1", status: "pending", max_excess_cent: 10000,
      reason: "跨域组合通票首月让利", submitted_by: "u-9", submitted_by_name: "王五", initiated_by: "u-9", initiated_by_name: "王五", lines: [] };
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.includes("supervisor-review-policies")) return Promise.resolve(envelope(POLICIES));
      if (url.includes("supervisor-review/pending")) return Promise.resolve(envelope(pending));
      if (url.includes("/review_rv/approve")) {
        return Promise.resolve(new Response(JSON.stringify({ success: false, code: "CONFLICT", detail_code: "PASS_POOL_OVERFLOW", message: "按这个改动，以下通票第一段应分合计会超过最不利一张票的可分配池：夜场通票（一号综合体，第一段 1,600.00 元，池 1,500.00 元，每份超出 100.00 元，已批超出 0.00 元，自 2026 年 12 月 1 日起）。须先提交超池审批申请，经平台审批后才能生效（超出部分由娱乐平台公司承担）" }),
          { status: 409, headers: { "content-type": "application/json" } }));
      }
      if (init?.method !== "POST" && url.includes("pool-overflow-applications")) return Promise.resolve(envelope([application]));
      return Promise.resolve(envelope([]));
    }));
    render(<SupervisorReviewPage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
    await waitFor(() => expect(screen.queryByTestId("supervisor-review-pending-select-review_rv")).not.toBeNull());
    fireEvent.click(screen.getByTestId("supervisor-review-pending-select-review_rv"));
    fireEvent.change(screen.getByTestId("supervisor-review-approval-comment"), { target: { value: "价格核对无误" } });
    vi.spyOn(window, "confirm").mockReturnValue(true);
    fireEvent.click(screen.getByTestId("supervisor-review-approve"));
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-pending")?.textContent).toBe("已提交超池审批申请，待平台审批（提交人 王五（u-9））"));
    expect(screen.queryByTestId("pool-overflow-apply-submit")).toBeNull();
    expect(screen.queryByTestId("pool-overflow-withdraw")).toBeNull();
  });
});

// 第十八批 DR 段第 622 条 622-R6（2026-12-15 18DR 控制席判定第 2、5 点，JDR2-02；规矩 19、36）：待复核清单（ADM-GOV-006）高价值阈值、分红待审行与审批链页同口径——
// 「生效起始日期已过，批准后不生效，须重报」一律写明；「今天」「以后」两句只在当前节点是最高权限节点时写（后端随清单给）；批准确认框对已过的单同写；批准不置灰。
describe("SupervisorReviewPage 待复核清单写明生效时机（622-R6）", () => {
  afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); window.history.replaceState({}, "", "/admin/governance/supervisor-review"); });

  const threshold = (id: string, timing: string, effectiveFrom: string, masterNodeCurrent: boolean) => ({
    decision: { review_id: id, policy_code: "high_value_threshold_top_authority", action_type: "settlement.high_value_threshold.configure",
      object_type: "high_value_threshold", object_id: `hvt_d_${id}`, initiated_by: "u-9", approval_level: "top_authority", required_level: 1,
      review_status: "pending_review", effective_from: effectiveFrom, effective_timing: timing },
    schedule: { review_id: id, beneficiary_id: null, due_at: "2026-12-16T02:00:00Z", escalation_count: 0, escalated_at: null, forwarded_to: null },
    master_node_current: masterNodeCurrent,
  });
  const PENDING_THRESHOLDS = [threshold("review_hp", "passed", "2026-12-14", false), threshold("review_ht", "today", "2026-12-15", false),
    threshold("review_hf", "future", "2026-12-20", true), threshold("review_hm", "today", "2026-12-15", true)];

  it("已过的一律写明；今天、以后只在当前节点是最高权限时写", async () => {
    renderPage(ADMIN_PERMS, { pending: PENDING_THRESHOLDS });
    await waitFor(() => expect(screen.queryByTestId("supervisor-review-timing-review_hp")?.textContent ?? "").toContain("生效起始日期已过，批准后不生效，须重报"));
    expect(screen.queryByTestId("supervisor-review-timing-review_ht")).toBeNull();
    expect(screen.queryByTestId("supervisor-review-timing-review_hf")?.textContent).toBe("批准后待生效，2026年12月20日起生效");
    expect(screen.queryByTestId("supervisor-review-timing-review_hm")?.textContent).toBe("生效日为今天，批准即生效");
    expect(screen.queryByTestId("supervisor-review-timing-review_p1")).toBeNull();
  });

  it("选已过的单批准：按钮不置灰，确认框在「全部节点通过后整单才生效」后同写已过那句；未过的单不写", async () => {
    renderPage(ADMIN_PERMS, { pending: PENDING_THRESHOLDS });
    await waitFor(() => expect(screen.queryByTestId("supervisor-review-timing-review_hp")?.textContent ?? "").toContain("生效起始日期已过"));
    fireEvent.click(screen.getByTestId("supervisor-review-pending-select-review_hp"));
    fireEvent.change(screen.getByTestId("supervisor-review-approval-comment"), { target: { value: "已核对" } });
    expect((screen.getByTestId("supervisor-review-approve") as HTMLButtonElement).disabled).toBe(false);
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(false);
    fireEvent.click(screen.getByTestId("supervisor-review-approve"));
    expect(confirm).toHaveBeenLastCalledWith(expect.stringContaining("全部节点通过后整单才生效。生效起始日期已过，批准后不生效，须重报"));
    fireEvent.click(screen.getByTestId("supervisor-review-pending-select-review_hm"));
    fireEvent.click(screen.getByTestId("supervisor-review-approve"));
    expect(confirm).toHaveBeenLastCalledWith(expect.not.stringContaining("已过"));
  });
});
