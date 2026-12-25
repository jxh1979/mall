import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { ApprovalChainPage } from "./ApprovalChainPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";
import { ok, retroApp } from "./retro/retroTestData";

// 文件版本：V0.30

function raw(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }), { status: 200, headers: { "content-type": "application/json" } });
}
function envelope(items: unknown[]): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data: { items, page: 1, page_size: 50, total: items.length } }), { status: 200, headers: { "content-type": "application/json" } });
}

const PENDING = [
  { decision: { review_id: "review_c1", policy_code: "contract_violation_l3", action_type: "contract_violation", object_type: "contract", object_id: "c1", initiated_by: "usr_l1", approval_level: "two_levels_up", required_level: 3, review_status: "pending_review" },
    schedule: { review_id: "review_c1", beneficiary_id: null, due_at: "2026-09-09T02:00:00Z", escalation_count: 0, escalated_at: null, forwarded_to: null } },
  { decision: { review_id: "review_orphan", policy_code: "permission_grant_l2", action_type: "access.grant_request", object_type: "access_grant_request", object_id: "agr_1", initiated_by: "usr_orphan", approval_level: "two_levels_up", required_level: 2, review_status: "pending_review" },
    schedule: null },
  { decision: { review_id: "review_tax", action_type: "finance.tax_rule.adjust", object_type: "payroll_tax_version", object_id: "tax-version-1", initiated_by: "tax-editor", review_status: "pending_review", reason: '原版：V0.01；完整新版本：{"category":"经专业确认的税目","version":"V0.02","effectiveFrom":"2099-08-01","applicabilityBasis":"专业适用依据原文","calculationBasis":"经确认的逐档公式","roundingRule":"truncate_cent_each_step","brackets":[{"seq":1,"incomeFloorCent":0,"incomeCeilingCent":null,"incomeBaseBps":10000,"flatDeductionCent":0,"rateBps":1500,"quickDeductionCent":0}],"reason":"专业税务核定后调整"}', evidence_attachment_ids: ["proof tax/1"] }, schedule: null },
  { decision: { review_id: "review_assessment", action_type: "finance.tax_rule.adjust", object_type: "payroll_tax_assessment", object_id: "assessment-1", initiated_by: "tax-editor", review_status: "pending_review", reason: '既有服务收入专业税务认定（非正式申报）：{"userId":"employee-1","month":"2099-07","payerCompanyId":"payer-1","identityBasis":"专业纳税身份核验","transactionBasis":"服务交易专业结论","professionalBasis":"凭证核验结论","incomeCent":1000000,"taxCent":100000,"taxVersionId":"tax-version-1","sourceLines":[{"sourceId":"service-1","amountCent":1000000}],"calculationSnapshot":{"roundingRule":"professional_confirmed"},"payrollCalculationId":"calc-1","professionalCalculationReference":"ref-1"}', evidence_attachment_ids: [] }, schedule: null },
];
const NODES = [
  { node_id: "n1", review_id: "review_c1", line_code: "main", seq: 1, approver_kind: "user", approver_id: "usr_a", status: "approved", decided_by: "usr_a", decided_at: "2026-09-06T03:00:00Z", forwarded_to: null, forwarded_by: null, escalation_count: 0 },
  { node_id: "n2", review_id: "review_c1", line_code: "main", seq: 2, approver_kind: "user", approver_id: "usr_c", status: "pending", decided_by: null, decided_at: null, forwarded_to: null, forwarded_by: null, escalation_count: 1 },
  { node_id: "n3", review_id: "review_c1", line_code: "finance_review", seq: 1, approver_kind: "user", approver_id: "usr_fin", status: "pending", decided_by: null, decided_at: null, forwarded_to: "usr_x", forwarded_by: "usr_fin", escalation_count: 0 },
];

function makeApi(extraPending: unknown[] = []): AdminApi {
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if (url.includes("supervisor-review/pending")) return Promise.resolve(envelope([...PENDING, ...extraPending]));
    if (url.includes("/review_hr/chain") || url.includes("/review_role/chain")) return Promise.resolve(raw([{ ...NODES[1], seq: 1, approver_kind: "role", approver_id: null }]));
    if (url.includes("/review_hr_empty/chain")) return Promise.resolve(raw([]));
    if (url.includes("/review_c1/chain/regenerate")) return Promise.resolve(raw(NODES));
    if (url.includes("/review_orphan/chain/regenerate")) return Promise.resolve(raw([NODES[1]]));
    if (url.includes("/review_c1/chain")) return Promise.resolve(raw(NODES));
    if (url.includes("/review_orphan/chain")) return Promise.resolve(raw([]));
    if (url.includes("/review_prepayment/chain")) return Promise.resolve(raw([{ ...NODES[1], line_code: "business_review" }]));
    if (url.endsWith("/review_prepayment")) return Promise.resolve(raw({
      review_id: "review_prepayment", review_status: "pending_review", object_type: "purchase_prepayment_resolution",
      object_id: "prepayment-resolution-1", evidence_attachment_ids: [], reason: JSON.stringify({
        purchase_id: "purchase-1", resolution_type: "refund_unused", source_payment_id: "payment-1",
        amount_cent: 30000, refund_due_date: "2099-08-20", contract_basis: "余量取消后按合同退款",
        contract_snapshot: { contract: { contract_mode: "platform_purchase_distribution" }, approved_at: "2099-07-01" },
      }),
    }));
    if (url.includes("/review_shop_fix/chain")) return Promise.resolve(raw([NODES[1], { ...NODES[2], review_id: "review_shop_fix", line_code: "merchant_finance_review" }]));
    if (url.includes("/review_day/chain")) return Promise.resolve(raw(NODES));
    if (url.endsWith("/review_day")) return Promise.resolve(raw({
      review_id: "review_day", review_status: "pending_review", object_type: "amusement_business_day_config",
      object_id: "day-1", evidence_attachment_ids: [], reason: "日切调整\n" + JSON.stringify({
        projectId: "project-1", previousVersions: [{ version: "V0.01", zoneId: "Asia/Shanghai", cutoffHour: 10, minCutoffHour: null, maxCutoffHour: null, minCloseHour: null, maxCloseHour: null, status: "approved" }],
        proposedConfig: { zone_id: "Asia/Shanghai", cutoff_hour: 9, min_cutoff_hour: 7, max_cutoff_hour: 12, close_hour: 22, min_close_hour: 20, max_close_hour: 23, effective_at: "2099-08-01T00:00:00Z" },
      }),
    }));
    if (url.includes("/review_grace/chain")) return Promise.resolve(raw([{ node_id: "n-grace", review_id: "review_grace", line_code: "main", seq: 1, approver_kind: "master", status: "pending" }]));
    if (url.endsWith("/review_grace")) return Promise.resolve(raw({
      review_id: "review_grace", review_status: "pending_review", action_type: "compliance.expiry_item.grace", object_type: "compliance_expiry_item",
      object_id: "lic-1", evidence_attachment_ids: [], reason: "新证在办，等待发证\n" + JSON.stringify({
        item_name: "食品经营许可证", item_type: "food_license", document_no: "FD-1", valid_to: "2026-10-20", grace_days: 30,
        grace_until: "2026-11-19", merchant_id: "mch-1",
      }),
    }));
    if (url.includes("/review_tax/chain")) return Promise.resolve(raw(NODES));
    if (url.includes("/review_assessment/chain")) return Promise.resolve(raw(NODES));
    if (url.includes("/review_master/chain")) return Promise.resolve(raw([{ node_id: "n-master", review_id: "review_master", line_code: "main", seq: 1, approver_kind: "master", status: "pending" }]));
    if (url.includes("/review_final/chain")) return Promise.resolve(raw([]));
    if (url.includes("/review_withdrawn/chain")) return Promise.resolve(raw([{ node_id: "n-withdrawn", review_id: "review_withdrawn", line_code: "main", seq: 1, approver_kind: "user", approver_id: "usr_a", status: "cancelled" }]));
    if (url.includes("/review_voided/chain")) return Promise.resolve(raw([{ node_id: "n-voided", review_id: "review_voided", line_code: "main", seq: 1, approver_kind: "user", approver_id: "usr_a", status: "cancelled" }]));
    if (url.endsWith("/review_master") && init?.method !== "POST") return Promise.resolve(raw({ ...PENDING.find(row => row.decision.review_id === "review_tax")?.decision, review_id: "review_master" }));
    if (url.endsWith("/review_final") && init?.method !== "POST") return Promise.resolve(raw({ ...PENDING.find(row => row.decision.review_id === "review_tax")?.decision, review_id: "review_final", review_status: "approved" }));
    if (url.endsWith("/review_withdrawn") && init?.method !== "POST") return Promise.resolve(raw({ ...PENDING.find(row => row.decision.review_id === "review_tax")?.decision, review_id: "review_withdrawn", review_status: "withdrawn" }));
    if (url.endsWith("/review_voided") && init?.method !== "POST") return Promise.resolve(raw({ ...PENDING.find(row => row.decision.review_id === "review_tax")?.decision, review_id: "review_voided", review_status: "rejected" }));
    if (url.endsWith("/review_missing") && init?.method !== "POST") return Promise.resolve(new Response(JSON.stringify({ success: false, code: "SUPERVISOR_REVIEW_SCOPE_FORBIDDEN", message: "无权查看该原件" }), { status: 403, headers: { "content-type": "application/json" } }));
    if (init?.method !== "POST") {
      const original = [...PENDING, ...(extraPending as typeof PENDING)].find(row => url.endsWith(`/supervisor-review/${row.decision.review_id}`));
      if (original) return Promise.resolve(raw(original.decision));
    }
    if (url.includes("/approve")) return Promise.resolve(raw({ review_id: "review_c1", review_status: "pending_review", decision: "blocked" }));
    if (url.includes("/forward")) return Promise.resolve(raw({ review_id: "review_c1", forwarded_to: "usr_y" }));
    return Promise.resolve(raw([]));
  }));
  return new AdminApi("test-token");
}

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
const VIEW_ONLY: EffectivePermissionsState = { status: "ready", value: { grants: ["governance.supervisor_review.view"], denies: [], wildcard: false } };

function renderPage(effectivePermissions: EffectivePermissionsState = ADMIN_PERMS, focusObjectId?: string, extraPending: unknown[] = []) {
  const props: AdminPageProps = {
    api: makeApi(extraPending),
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions,
    focusObjectId,
  };
  render(<ApprovalChainPage {...props} />);
  return props;
}

// M087-A-02（PGM-1.7.1 逐级审批、任一节点驳回整单退回、平行线全部通过才生效）
describe("ApprovalChainPage 审批链与节点裁决", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/governance/approval-chain");
  });

  it("选单后展示主线与平行线节点、当前节点标记、转交与升级信息", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("approval-chain-pending-review_c1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("approval-chain-select-review_c1"));
    await waitFor(() => expect(screen.getByTestId("approval-chain-nodes")).toBeTruthy());
    expect(screen.getByTestId("approval-chain-node-main-1").textContent).toContain("已通过");
    expect(screen.getByTestId("approval-chain-node-main-2").textContent).toContain("待审（当前）");
    expect(screen.getByTestId("approval-chain-node-main-2").textContent).toContain("直接上级");
    expect(screen.getByTestId("approval-chain-node-finance_review-1").textContent).toContain("usr_x");
    expect(screen.getByTestId("approval-chain-node-main-2").textContent).not.toMatch(/pending|approved|user/);
  });

  it("通过当前节点 → 提交 decision=approved、不发复核人层级（198-R5）并给出中文结果；驳回按钮受 approve 权限门控", async () => {
    const props = renderPage(ADMIN_PERMS, "review_c1");
    await waitFor(() => expect(screen.getByTestId("approval-chain-nodes")).toBeTruthy());
    vi.spyOn(window, "confirm").mockReturnValue(true);
    // 第十八批 AP 段第 229 条 229-R5：审批意见不预填「证据齐备，同意」，人填。
    expect((screen.getByTestId("approval-chain-comment") as HTMLInputElement).value).toBe("");
    fireEvent.change(screen.getByTestId("approval-chain-comment"), { target: { value: "单据核对无误，同意" } });
    fireEvent.click(screen.getByTestId("approval-chain-approve"));
    const fetchMock = vi.mocked(globalThis.fetch);
    await waitFor(() => expect(fetchMock.mock.calls.some(([input]) => String(input).includes("/review_c1/approve"))).toBe(true));
    const call = fetchMock.mock.calls.find(([input]) => String(input).includes("/review_c1/approve"));
    const body = JSON.parse(String((call?.[1] as RequestInit | undefined)?.body));
    expect(body.decision).toBe("approved");
    expect(body.comment).toBe("单据核对无误，同意");
    expect(body.evidence_attachment_ids).toEqual([]);
    expect(body).not.toHaveProperty("reviewer_level");
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalledWith("复核单 review_c1 当前节点已通过，等待后续节点审批"));

    vi.unstubAllGlobals();
    renderPage(VIEW_ONLY, "review_c1");
    await waitFor(() => expect(screen.getAllByTestId("approval-chain-reject").length).toBeGreaterThan(0));
    const rejects = screen.getAllByTestId("approval-chain-reject") as HTMLButtonElement[];
    expect(rejects[rejects.length - 1]?.disabled).toBe(true);
  });

  it("链未生成的单据提示先维护直接上级，并可重生成链（manage 门禁）", async () => {
    const props = renderPage(ADMIN_PERMS, "review_orphan");
    await waitFor(() => expect(screen.getByTestId("approval-chain-unresolved")).toBeTruthy());
    expect(screen.getByTestId("approval-chain-unresolved").textContent).toContain("直接上级未维护");
    fireEvent.click(screen.getByTestId("approval-chain-regenerate"));
    const fetchMock = vi.mocked(globalThis.fetch);
    await waitFor(() => expect(fetchMock.mock.calls.some(([input]) => String(input).includes("/review_orphan/chain/regenerate"))).toBe(true));
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalledWith("复核单 review_orphan 审批链已重生成，共 1 个节点"));
  });

  // 第 830 条（规矩 74「再加域公司审批」）：老板发起的人事单，主线是域公司节点。
  it("人事单主线的角色节点写明由该店所属经营域的公司审批，其他单的角色节点照旧", async () => {
    const review = (id: string, level: string) => ({ decision: { review_id: id, action_type: "staff.employment_status", object_type: "staff_profile", object_id: "stf_1",
      initiated_by: "usr_boss", approval_level: level, review_status: "pending_review" }, schedule: null });
    renderPage(ADMIN_PERMS, "review_hr", [review("review_hr", "hr_three_levels_up"), review("review_role", "specific_role")]);
    await waitFor(() => expect(screen.queryByTestId("approval-chain-node-main-1")?.textContent).toContain("域公司审批"));
    expect(screen.getByTestId("approval-chain-node-main-1").textContent).toContain("该店所属经营域公司的审批人");
    fireEvent.click(screen.getByTestId("approval-chain-select-review_role"));
    await waitFor(() => expect(screen.queryByTestId("approval-chain-node-main-1")?.textContent).toContain("指定角色"));
  });

  it("人事单没有审批链时写明缺的可能是哪几样", async () => {
    renderPage(ADMIN_PERMS, "review_hr_empty", [{ decision: { review_id: "review_hr_empty", action_type: "staff.employment_status", object_type: "staff_profile",
      object_id: "stf_1", initiated_by: "usr_boss", approval_level: "hr_three_levels_up", review_status: "pending_review" }, schedule: null }]);
    await waitFor(() => expect(screen.queryByTestId("approval-chain-unresolved")?.textContent).toContain("直接上级、人力会签人或该店所属经营域公司的审批人没有配齐，补齐后重新生成（薪资方案、计薪依据须重新起草提交）"));
  });

  it("转交当前节点提交 forwarded_to，不发写死备注（198-R5）", async () => {
    const props = renderPage(ADMIN_PERMS, "review_c1");
    await waitFor(() => expect(screen.getByTestId("approval-chain-nodes")).toBeTruthy());
    fireEvent.change(screen.getByTestId("approval-chain-forward-target"), { target: { value: "usr_y" } });
    fireEvent.click(screen.getByTestId("approval-chain-forward"));
    const fetchMock = vi.mocked(globalThis.fetch);
    await waitFor(() => expect(fetchMock.mock.calls.some(([input]) => String(input).includes("/review_c1/forward"))).toBe(true));
    const call = fetchMock.mock.calls.find(([input]) => String(input).includes("/review_c1/forward"));
    const body = JSON.parse(String((call?.[1] as RequestInit | undefined)?.body));
    expect(body.forwarded_to).toBe("usr_y");
    expect(body).not.toHaveProperty("operator_note");
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalledWith("复核单 review_c1 当前节点已转交给 usr_y"));
  });

  it("预付余额原件展示真实付款、合同依据和金额，不暴露未翻译的处理枚举", async () => {
    renderPage(VIEW_ONLY, "review_prepayment");
    await waitFor(() => expect(screen.getByTestId("approval-chain-original").textContent).toContain("退回未用预付款"));
    const text = screen.getByTestId("approval-chain-original").textContent ?? "";
    for (const expected of ["原实际付款编号payment-1", "金额300.00 元", "退款约定到期日2099-08-20", "合同及双方确认依据", "平台统采分销"]) expect(text).toContain(expected);
    expect(text).not.toMatch(/refund_unused|source_payment_id|contract_mode/);
    expect(screen.getByText("业务审核线")).toBeTruthy();
  });

  it("游乐营业日审批原件同时展示旧版本和拟生效的时区、上下限", async () => {
    renderPage(VIEW_ONLY, "review_day");
    await waitFor(() => expect(screen.getByTestId("approval-chain-original").textContent).toContain("变更前适用版本"));
    const text = screen.getByTestId("approval-chain-original").textContent ?? "";
    expect(text).toContain("拟变更配置");
    expect(text).toContain("日切小时下限7");
    expect(text).toContain("日切小时上限12");
    expect(text).toContain("Asia/Shanghai");
    expect(text).toContain("2099-08-01T00:00:00Z");
    expect(text).toContain("闭店时点22");
    expect(text).toContain("最早闭店时点20");
    expect(text).toContain("最晚闭店时点23");
    // 第 1059 条 1059-R2：变更前是出厂版本时没有上下限。
    expect(text).toContain("日切小时下限还没定");
    expect(text).toContain("日切小时上限还没定");
    expect(text).toContain("最早闭店时点还没定");
    expect(text).toContain("最晚闭店时点还没定");
    expect(text).not.toMatch(/previousVersions|proposedConfig|cutoffHour|close_hour|approved/);
  });

  it("证照宽限期原件：有效期止不标成合同结束日期，证照类型显示中文", async () => {
    renderPage(VIEW_ONLY, "review_grace");
    await waitFor(() => expect(screen.getByTestId("approval-chain-original").textContent).toContain("有效期止2026-10-20"));
    const text = screen.getByTestId("approval-chain-original").textContent ?? "";
    expect(text).toContain("证照类型食品经营许可证");
    expect(text).not.toContain("合同结束日期");
    expect(text).not.toContain("food_license");
    // 第十八批 I 段第 87 条 87-R4（PGM:287 零英文；PGM:529「最高权限本人」）：最高权限节点审批人不显示「USB」。
    await waitFor(() => expect(screen.getByTestId("approval-chain-node-main-1").textContent).toContain("最高权限本人"));
    expect(screen.getByTestId("approval-chain-node-main-1").textContent).not.toContain("USB");
  });

  it("真实审批角色读取完整税档原件和受控附件，不依赖税档维护权限或假证据", async () => {
    const reviewer: EffectivePermissionsState = { status: "ready", value: { grants: ["governance.supervisor_review.view", "governance.supervisor_review.approve", "evidence.timeline.view"], denies: [], wildcard: false } };
    renderPage(reviewer, "review_tax");
    await waitFor(() => expect(screen.getByTestId("approval-chain-original")).toBeTruthy());
    expect(screen.getByTestId("approval-chain-original").textContent).toContain("专业适用依据原文");
    expect(screen.getByTestId("approval-chain-original").textContent).toContain("税率15%");
    expect(screen.getByRole("link", { name: "查看原始凭证 1" })).toHaveAttribute("href", "/api/v1/evidence/attachments/proof%20tax%2F1/file");
    vi.spyOn(window, "confirm").mockReturnValue(true);
    fireEvent.change(screen.getByTestId("approval-chain-comment"), { target: { value: "单据核对无误，同意" } });
    fireEvent.click(screen.getByTestId("approval-chain-approve"));
    const fetchMock = vi.mocked(globalThis.fetch);
    await waitFor(() => expect(fetchMock.mock.calls.some(([url]) => String(url).includes("/review_tax/approve"))).toBe(true));
    const call = fetchMock.mock.calls.find(([url]) => String(url).includes("/review_tax/approve"));
    expect(JSON.parse(String(call?.[1]?.body)).evidence_attachment_ids).toEqual(["proof tax/1"]);
    expect(fetchMock.mock.calls.some(([url]) => String(url).includes("/staff/payroll/tax-"))).toBe(false);
  });

  it("专业认定原件显示身份、交易、来源金额和发放主体", async () => {
    renderPage(VIEW_ONLY, "review_assessment");
    await waitFor(() => expect(screen.getByTestId("approval-chain-original")).toBeTruthy());
    const text = screen.getByTestId("approval-chain-original").textContent;
    for (const fact of ["纳税身份依据", "专业纳税身份核验", "服务交易专业结论", "原收入10000.00 元", "核定税额1000.00 元", "payer-1", "service-1", "工资计算单calc-1", "专业计算参考ref-1", "金额舍入规则按专业确认税额"]) expect(text).toContain(fact);
    expect(text).not.toMatch(/payrollCalculationId|professionalCalculationReference|professional_confirmed/);
  });

  // 第 564 条 564-R2（ENUM:283「出厂默认 20%」；BSM:1197「出厂默认 5000 元」；PGM:287 界面全中文）：原件里的金额写元、比例写百分号，字段名与取值都写中文。
  const original = (id: string, objectType: string, snapshot: unknown) => ({ decision: { review_id: id, action_type: "manual_release", object_type: objectType, object_id: "对象1",
    initiated_by: "经办1", approval_level: "one_level_up", review_status: "pending_review", reason: JSON.stringify(snapshot), evidence_attachment_ids: [] }, schedule: null });
  const PROPOSAL = { id: "单据1", project_id: "项目1", merchant_id: null, version: "V0.02", reason: "调整", status: "draft", review_id: null, evidence_attachment_ids: [], created_by: "人事1", created_at: "2099-07-01" };
  it.each([
    ["税表", "payroll_tax_version", { ...PROPOSAL, category: "劳务报酬", brackets: [{ seq: 1, income_floor_cent: 0, income_ceiling_cent: null, income_base_bps: 8000, flat_deduction_cent: 80000, rate_bps: 300, quick_deduction_cent: 252000 }] },
      ["收入下限0.00 元", "收入上限（空为无上限）未填写／不适用", "收入基数80%", "固定减除800.00 元", "税率3%", "速算扣除2520.00 元"]],
    ["采购合同", "supply_contract", { reason: "续签", terms: { price_basis: "contract_unit_price", unit_prices: { 商品甲: 12345 } } }, ["各商品锁定单价商品甲123.45 元"]],
    ["高价值阈值", "high_value_threshold", { high_value_threshold_cent: 500000, high_value_threshold_min_cent: 100000, high_value_threshold_max_cent: 1000000 },
      ["高价值判定阈值5000.00 元", "阈值下限1000.00 元", "阈值上限10000.00 元"]],
    ["薪资方案", "staff_payroll_scheme", { ...PROPOSAL, user_id: "员工1", payer_company_id: "公司1", effective_from: "2099-08-01", effective_to: null, position_code: "吧台", payment_basis: "次月十日",
      components: [{ code: "底薪", label: "基本工资", type: "base", method: "fixed_monthly", amount_cent: 500000, unit: "month", leave_mode: "proportional", calculation_basis: "合同" }],
      performance_rules: { base_points: 100, min_points: 0, max_points: 200, grade_coefficients: { A: 1.2, B: 1, C: 0.8 }, a_condition: "满勤", c_missed_periods: 2, assessment_period_months: 1, deduction_rules: { 擅自离岗: 2.5 }, deduction_rule_review_id: "审批1",
        a_coefficient_min: 1, a_coefficient_max: 1.5, c_coefficient_min: 0.5, c_coefficient_max: 0.9, c_missed_periods_min: 1, c_missed_periods_max: 3, assessment_period_months_min: 1, assessment_period_months_max: 6 },
      worktime_terms: { system: "standard", standard_daily_minutes: 480, standard_weekly_minutes: 2400, hourly_base_cent: 2350, ordinary_overtime_bps: 15000, rest_day_overtime_bps: 20000, holiday_overtime_bps: 30000, approval_basis: "批文", calculation_basis: "约定" } },
      ["金额或单价5000.00 元", "项目类型基础工资", "计算方式固定月额", "计量单位月", "事假口径按事假比例处理", "工时制度标准工时", "小时计薪基数23.50 元", "普通日加班比例150%", "休息日加班比例200%", "擅自离岗2.5",
        "A档倍率下限1", "A档倍率上限1.5", "C档倍率下限0.5", "C档倍率上限0.9", "C档连续未达标周期下限1", "C档连续未达标周期上限3", "绩效周期月数下限1", "绩效周期月数上限6"]],
    ["计薪日历", "staff_payroll_calendar", { ...PROPOSAL, start_date: "2099-08-01", end_date: "2099-08-01", days: [{ date: "2099-08-01", kind: "rest_day" }], source_basis: "放假通知" }, ["日期2099-08-01日期性质休息日", "来源依据放假通知"]],
    ["计薪事实", "staff_payroll_period", { ...PROPOSAL, user_id: "员工1", month: "2099-08", payer_company_id: "公司1", scheme_version_id: "方案1", calendar_version_id: "日历1",
      component_facts: [{ component_code: "班次", quantity: 20, denominator: 22, embedded_leave_cent: 12000, applied_leave_ids: ["请假1"], evidence_basis: "考勤" }],
      performance_facts: { a_condition_met: false, target_met: true, evidence_basis: "业绩表" }, cycle_start: "2099-08-01", cycle_end: "2099-08-31", cycle_standard_minutes: 9600,
      rest_compensated_minutes: { "2099-08-02": 60 }, agreed_due_date: "2099-09-10", statutory_due_date: null },
      ["公式内已扣事假120.00 元", "是否满足A档条件否", "本期是否达标是", "2099-08-0260"]],
    ["没有补休的计薪事实", "staff_payroll_period", { ...PROPOSAL, rest_compensated_minutes: {} }, ["各日已补休分钟无"]],
    ["扣分分值表", "staff_performance_rule", { ...PROPOSAL, owner_company_id: "公司1", effective_from: "2099-08-01", deductions: { 擅自离岗: 2.5 } }, ["经营主体公司1", "违规事项与分值擅自离岗2.5"]],
    ["酒吧收费规则", "bar_payroll_rule", { ...PROPOSAL, rule_kind: "charge", effective_from: "2099-08-01", platform_company_id: "公司1", merchant_confirmed_by: null, platform_confirmed_by: "主管1",
      values: { rate_bps: 1000, minimum_rate_bps: 0, maximum_rate_bps: 1550, withheld_bps: null, minimum_withheld_bps: null, maximum_withheld_bps: null, participants: null } },
      ["规则类型综合体卡座收费比例", "服务费比例10%", "收费比例下限0%", "收费比例上限15.5%"]],
    ["酒吧分配规则", "bar_payroll_rule", { ...PROPOSAL, rule_kind: "allocation", effective_from: "2099-08-01", platform_company_id: "公司1", merchant_confirmed_by: "店长1", platform_confirmed_by: "主管1",
      values: { rate_bps: null, minimum_rate_bps: null, maximum_rate_bps: null, withheld_bps: 2000, minimum_withheld_bps: 0, maximum_withheld_bps: 3000, participants: [{ user_id: "员工1", share_units: 3, partial_cover_method: "full_shift_share", payer_company_id: "公司1" }] } },
      ["规则类型商户服务费分配", "商户扣留比例20%", "约定份数3", "部分顶班折算按参与本班的约定份额"]],
  ])("%s原件的金额写元、比例写百分号，字段名与取值写中文", async (_, objectType, snapshot, facts) => {
    renderPage(VIEW_ONLY, "review_fact", [original("review_fact", objectType, snapshot)]);
    await waitFor(() => expect(screen.queryByTestId("approval-chain-original")?.textContent ?? "").toContain(facts[0]));
    const text = screen.getByTestId("approval-chain-original").textContent ?? "";
    for (const fact of facts) expect(text).toContain(fact);
    expect(text).not.toMatch(/（分）|万分比|[a-z]{2,}/);
  });

  it("酒吧退款复核单显示退多少、为什么退", async () => {
    renderPage(ADMIN_PERMS, "review_refund", [{ decision: { review_id: "review_refund", policy_code: "bar_bill_waiver_l1", action_type: "bar.bill_waiver",
      object_type: "bar_bill", object_id: "bill_1", initiated_by: "usr_clerk", review_status: "pending_review", evidence_attachment_ids: [],
      reason: "退款 200.00 元，理由：酒水洒了" }, schedule: null }]);
    await waitFor(() => expect(screen.getByTestId("approval-chain-original")).toHaveTextContent("退款 200.00 元，理由：酒水洒了"));
    expect(screen.queryByText("本单未记录原始说明")).toBeNull();
  });

  it("未读到原待审单时不能仅凭编号审批", async () => {
    renderPage(ADMIN_PERMS, "review_missing");
    await waitFor(() => expect(screen.getByTestId("approval-chain-pending-review_c1")).toBeTruthy());
    expect(screen.getByTestId("approval-chain-approve")).toBeDisabled();
    expect(screen.queryByTestId("approval-chain-original")).toBeNull();
  });

  it("最高权限逐笔读到跨项目原件后可确认，不要求单据出现在待审列表", async () => {
    renderPage(ADMIN_PERMS, "review_master");
    expect(screen.queryByTestId("approval-chain-pending-review_master")).toBeNull();
    await waitFor(() => expect(screen.getByTestId("approval-chain-original")).toBeTruthy());
    expect(screen.getByTestId("approval-chain-original").textContent).toContain("专业适用依据原文");
    await waitFor(() => expect(screen.getByTestId("approval-chain-approve")).not.toBeDisabled());
    vi.spyOn(window, "confirm").mockReturnValue(true);
    fireEvent.change(screen.getByTestId("approval-chain-comment"), { target: { value: "单据核对无误，同意" } });
    fireEvent.click(screen.getByTestId("approval-chain-approve"));
    await waitFor(() => expect(vi.mocked(globalThis.fetch).mock.calls.some(([url]) => String(url).endsWith("/review_master/approve"))).toBe(true));
  });

  // 18F 复核（PGM:287「界面全中文（所有终端零英文）」）：交接链与补录页、卡座与订台页的补录行把复核单号链到本页，三类人工补录的动作类型显示中文。
  it("三类人工补录复核单的动作类型显示中文，不显示动作码", async () => {
    const backfills = [["rv_bf_trace", "inventory.trace.scan_backfill", "交接扫码补录"], ["rv_bf_sales", "bar.sales.backfill", "销售归属补录"],
      ["rv_bf_service", "bar.service.backfill", "服务责任补录"]];
    renderPage(ADMIN_PERMS, undefined, backfills.map(([id, action]) => ({ decision: { review_id: id, action_type: action, object_type: "manual_backfill",
      object_id: `mb_${id}`, initiated_by: "usr_desk", review_status: "pending_review" }, schedule: null })));
    await waitFor(() => expect(screen.queryByTestId("approval-chain-pending-rv_bf_trace")?.textContent ?? "").toContain("交接扫码补录"));
    for (const [id, action, label] of backfills) {
      const text = screen.getByTestId(`approval-chain-pending-${id}`).textContent ?? "";
      expect(text).toContain(label);
      expect(text).not.toContain(action);
    }
  });

  // 第 23 条复核（PGM:687「这一次看到的是哪些对象（哪个客人、哪个商户、哪些单据）」；PGM:686 采购价）：读到的复核单原件（含到货单价）报给外壳，
  // 已终结、不在待审列表里的也报。
  it("读到的复核单原件报为这一次看到的对象，已终结不在待审列表的也报", async () => {
    const reportViewedObjects = vi.fn();
    render(<ApprovalChainPage api={makeApi([])} user={{ id: "u1", username: "admin", accountType: "platform_admin" }} setActionResult={vi.fn()}
      setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} focusObjectId="review_final" reportViewedObjects={reportViewedObjects} />);

    await waitFor(() => expect(reportViewedObjects).toHaveBeenCalledWith("supervisor_review", [{ id: "review_final" }]));
  });

  // 第 1184 条（BSM:833「经再上一级批准、财务复核」；裁决 79）：商户卡更正的财务复核在本店，线名写明是商户的，不与平台财务审核线混。
  it("商户卡更正的平行线显示「商户财务复核」，对象名写明撤销或更正", async () => {
    renderPage(ADMIN_PERMS, "review_shop_fix", [{ decision: { review_id: "review_shop_fix", action_type: "customer.stored_value.counter_topup_correction",
      object_type: "stored_value_counter_topup_reversal_request", object_id: "svctr_1", initiated_by: "usr_l1", approval_level: "one_level_up",
      review_status: "pending_review" }, schedule: null }]);
    await waitFor(() => expect(screen.queryByTestId("approval-chain-node-merchant_finance_review-1")?.textContent ?? "").toContain("商户财务复核"));
    expect(screen.getByTestId("approval-chain-pending-review_shop_fix").textContent).toContain("柜台充值撤销或更正申请 / svctr_1");
  });

  // 第十八批 I 段第 87 条 87-R1～R3（PGM:287「状态、枚举取值……必须全部为中文」「不得以“这是标识”为由保留英文」）：待审表「动作类型」「对象」「档位」
  // 三列覆盖会建复核单的全部码，显示中文，与主管复核页同名（两页共用 reviewLabels.ts）。码闭集按三路建单调用处逐个核对：
  // ① evaluate：SupervisorReviewService.java:70-191 策略表（permission_grant_l1、l2 在 :830-832 被拒，不列）；
  // ② 准入闸：V068:65-66、V099:37-59、V541:94 中 outcome=block 且有 @GuardedAction(admissionAction) 的行（amusement.manual_override 无注解，不列）；
  // ③ AccessService 直接建单：:76（经 :723）、:1010、:1175、:1310、:1551。对象码取三路调用处传入的 objectType。
  it("待审表动作类型、对象、档位三列覆盖全部复核码，显示中文，与主管复核页同名", async () => {
    const evaluateActions = ["staff.payroll.scheme.change", "staff.payroll.period.confirm", "staff.performance.points.deduct", "staff.performance.points.appeal",
      "staff.payroll.calendar.publish", "staff.performance.rule.publish", "bar.payroll_rule.adjust", "amusement.business_day.configure", "bar.business_day.configure",
      "settlement.high_value_threshold.configure", "compliance.expiry_item.grace", "security.export.editable_copy", "inventory.purchase_request",
      "inventory.purchase_terminate", "inventory.supply_contract", "inventory.purchase_return", "inventory.purchase_prepayment_resolution", "contract.new",
      "contract.expiry_termination", "contract.change", "energy.reading_anomaly_confirm", "energy.review_settings", "dealer.delivery_resolution",
      "inventory.quarantine_disposition", "inventory.transfer_order.cancel", "inventory.transfer_order.unreturnable", "facility.equipment.scrap", "work_order.bearer_dispute",
      "leasing.blacklist_exception", "leasing.intent.key_stage", "merchant.project.add", "inventory.trace.scan_backfill", "bar.sales.backfill", "bar.service.backfill",
      "governance.business_entity.suspend", "governance.business_entity.status_change",   // 第 775 条 775-R2：公司改状态。
      "amusement.project.merchant_change",   // 第十八批 DA 段第 435 条 435-R2（第十八批裁决 99②）：游乐项目改正所属商户。
      "customer.stored_value.counter_topup_reversal",   // 第十八批 CT 段第 424 条（第十八批裁决 105 A4）：柜台充值撤销。
      "customer.stored_value.counter_topup_correction",   // 第 1184 条：录错手机号更正。
      "customer.stored_value.freeze_change",   // 第十八批 EC 段第 638 条（看-26）：冻结、解冻客人通用卡。
      "parking.release.waive", "ticket.reward.rule", "ticket.reward.national", "ticket.reward.sales_contract", "staff.shift.publish", "staff.attendance.receipt.review",
      "staff.payroll.penalty_cap.adjust", "manual_release", "bill_waiver", "refund", "ar_ap_adjustment", "contract_violation", "base_definition_violation",
      "permission_grant_l3", "finance.tax_rule.adjust", "staff.profile.employment_status.change", "staff.payroll.adjustment.add", "staff.payroll.adjustment.appeal",
      "bar.table_session.transfer_over_limit", "data.batch_archive", "ticket.type.rule.publish",
      // 第十八批 AL 段第 245 条 245-R1：日结锁定后补录改走统一审批（原准入闸 finance.locked_backfill_approve 随旧审批接口停用）。
      "finance.locked_backfill.review",
      // 第十八批 CR 段第 395 条：结算配置追溯适用申请。
      "settlement.config.retroactive_apply",
      "finance.four_flow_config.adjust"];   // 第十八批 ET 段第 753 条 753-R1：调整封账四流核对配置。
    const admissionActions = ["bar.bill_waiver", "bar.bill_accident_waiver", "amusement.reopen", "bar.bill_reopen", "amusement.incident_close", "amusement.group_booking_approve",
      "bar.order_item_void", "bar.shift_close", "ticketing.refund_approve", "ticketing.dynamic_pricing_publish", "ticketing.verification_reverse",
      "inventory.stock_adjust", "inventory.purchase_receive", "inventory.saved_bottle_claim", "finance.refund", "finance.offline_payment_confirm",
      "customer.home_content.publish",
      // 第十八批 AK 段第 221 条 221-R1⑥（V625 三条恒阻断策略）：临时沽清、长期下架、解除沽清。
      "bar.product_sold_out", "bar.product_delist", "bar.product_sold_out_release",
      "inventory.warehouse_location.register"];   // 第 837 条：V870 恒阻断策略，由收货库位申请直接建单
    const accessActions = ["access.role_viewable_projects.reduce", "access.position_role_template.delete", "access.scope_change", "access.scope_change.money",
      "access.grant_request", "access.grant_request.money"];
    const objectTypes = ["staff_profile", "staff_payroll_adjustment", "staff_payroll_adjustment_appeal", "contract", "bar_bill", "access_grant_request",
      "facility_equipment_scrap", "work_order_bearer_dispute", "parking_manual_release", "leasing_blacklist_exception", "leasing_intent", "merchant_project_request", "compliance_expiry_item", "business_entity_status_request",
      "amusement_project_merchant_change_request",   // 第十八批 DA 段第 435 条 435-R2
      "stored_value_counter_topup_reversal_request",   // 第十八批 CT 段第 424 条（第十八批裁决 105 A4）
      "stored_value_freeze_request",   // 第十八批 EC 段第 638 条（看-26）
      "export_file", "manual_backfill", "ar_ap_adjustment", "role_viewable_projects", "contract_change", "contract_settlement", "ticket_reward_config",
      "ticket_points_billing_rule", "ticket_points_calendar", "ticket_points_portal_outage", "ticket_points_objection_resolution", "purchase_prepayment_resolution",
      "inventory_transfer_order", "inventory_quarantine_disposition", "supply_contract", "inventory_purchase_request", "purchase_quantity_resolution",
      "purchase_return", "amusement_business_day_config", "energy_reading_verification", "energy_review_settings", "high_value_threshold",
      "dealer_return_freight", "dealer_return", "dealer_order_refund", "dealer_delivery_resolution", "staff_performance_score", "staff_payroll_scheme",
      "staff_payroll_calendar", "staff_payroll_period", "staff_performance_rule", "staff_attendance_receipt_review", "payroll_tax_version",
      "payroll_tax_assessment", "staff_shift_batch", "staff_penalty_cap", "bar_payroll_rule", "bar_business_day_config", "inspection",
      "amusement_maintenance_record", "amusement_incident", "amusement_group_booking", "bar_order_item", "bar_shift", "ticket_refund",
      "ticket_dynamic_pricing_rule", "verification", "inventory_stock_adjustment", "saved_bottle", "finance_refund", "finance_offline_payment_confirmation",
      "customer_home_content", "position_role_template", "bar_table_transfer_limit_approval", "archive_batch_request", "ticket_type_rule_version", "bar_product",
      "settlement_config_retro_application",
      "finance_four_flow_config", "warehouse_location_request"];   // 第十八批 ET 段第 753 条 753-R1
    const levels = ["one_level_up", "two_levels_up", "top_authority", "specific_role", "hr_three_levels_up"];
    const actions = [...evaluateActions, ...admissionActions, ...accessActions];
    const rows = actions.map((action, i) => ({ decision: { review_id: `rv87_${i}`, action_type: action, object_type: objectTypes[i % objectTypes.length],
      object_id: `obj_${i}`, initiated_by: "usr_l1", approval_level: levels[i % levels.length], review_status: "pending_review" }, schedule: null }));
    renderPage(ADMIN_PERMS, undefined, rows);
    await waitFor(() => expect(screen.queryByTestId(`approval-chain-pending-rv87_${actions.length - 1}`)).toBeTruthy());
    const cells = (id: string) => Array.from(screen.getByTestId(`approval-chain-pending-${id}`).children).map((cell) => cell.textContent ?? "");
    rows.forEach(({ decision }, i) => {
      const [, action = "", object = "", , level = ""] = cells(decision.review_id);
      const [objectLabel, objectId] = object.split(" / ");
      for (const label of [action, objectLabel, level]) {
        expect(label, `${decision.action_type} / ${decision.object_type} / ${decision.approval_level}`).not.toMatch(/[A-Za-z]/);
        expect(label, `${decision.action_type} / ${decision.object_type} / ${decision.approval_level}`).not.toBe("未识别类型");
      }
      expect(objectId).toBe(`obj_${i}`);
    });
    expect(cells(`rv87_${actions.indexOf("staff.shift.publish")}`)[1]).toBe("发布排班");
    expect(cells(`rv87_${actions.indexOf("bar.bill_waiver")}`)[1]).toBe("酒吧账单调整");
    expect(cells(`rv87_${actions.indexOf("bar.bill_accident_waiver")}`)[1]).toBe("酒吧账单免单"); // 第十八批裁决 47、第 745 条
    expect(cells(`rv87_${actions.indexOf("merchant.project.add")}`)[1]).toBe("商户加经营项目");
    // 第十八批 AJ 段 236-R5⑤：票种规则审批与票种规则版本（第十八批 BP 段 300-R2 起名称不再限定跨域组合通票）。
    expect(cells(`rv87_${actions.indexOf("ticket.type.rule.publish")}`)[1]).toBe("票种规则审批");
    const ruleVersion = objectTypes.indexOf("ticket_type_rule_version");
    expect(cells(`rv87_${ruleVersion}`)[2]).toBe(`票种规则版本 / obj_${ruleVersion}`);
    // 第十八批 AK 段第 221 条 221-R1⑥：沽清三动作各有中文名，主管从动作名看出批的是哪一种。
    expect(cells(`rv87_${actions.indexOf("bar.product_sold_out")}`)[1]).toBe("酒吧商品临时沽清");
    expect(cells(`rv87_${actions.indexOf("bar.product_delist")}`)[1]).toBe("酒吧商品长期下架");
    expect(cells(`rv87_${actions.indexOf("bar.product_sold_out_release")}`)[1]).toBe("酒吧商品解除沽清");
    const barProduct = objectTypes.indexOf("bar_product");
    expect(cells(`rv87_${barProduct}`)[2]).toBe(`酒吧商品 / obj_${barProduct}`);
    const licence = objectTypes.indexOf("compliance_expiry_item");
    expect(cells(`rv87_${licence}`)[2]).toBe(`证照 / obj_${licence}`);
    expect(cells(`rv87_${actions.indexOf("inventory.warehouse_location.register")}`)[1]).toBe("新库位登记");
    const newLocation = objectTypes.indexOf("warehouse_location_request");
    expect(cells(`rv87_${newLocation}`)[2]).toBe(`新库位申请单 / obj_${newLocation}`);
    expect(cells("review_c1")[2]).toBe("合同 / c1");
    expect(cells("review_c1")[4]).toBe("两级上级审批");
    expect(cells(`rv87_${levels.indexOf("hr_three_levels_up")}`)[4]).toBe("人力会签＋直属领导向上三级复核");
  });

  it("逐笔原件已经终结时仍可查看但不能再次裁决", async () => {
    renderPage(ADMIN_PERMS, "review_final");
    await waitFor(() => expect(screen.getByTestId("approval-chain-original")).toBeTruthy());
    expect(screen.getByTestId("approval-chain-approve")).toBeDisabled();
    expect(screen.getByTestId("approval-chain-reject")).toBeDisabled();
  });

  // 第十八批 DJ 段控制席判定改动 2（ENUM:282 已驳回与提交人自行撤回分开）：提交人撤回的复核单按单号打开显示「已撤回」，不显示「已驳回」。
  it("提交人撤回的复核单按单号打开显示原单状态已撤回", async () => {
    renderPage(ADMIN_PERMS, "review_withdrawn");
    await waitFor(() => expect(screen.queryByText("原单状态：已撤回，不能再次裁决。")).not.toBeNull());
    // 推出项速览第 13、15 条（撤回和驳回分开显示）：撤回时作废的节点也写「已撤回」，不写「已作废」。
    await waitFor(() => expect(screen.queryByTestId("approval-chain-node-main-1")).not.toBeNull());
    expect(screen.getByTestId("approval-chain-node-main-1").textContent).toContain("已撤回");
    expect(screen.getByTestId("approval-chain-node-main-1").textContent).not.toContain("已作废");
  });

  // 作废类（AccessService 停岗或离职作废待批授权、岗位高危释放单作废）原单记已驳回，节点照旧写「已作废」。
  it("作废类复核单按单号打开节点照旧显示已作废", async () => {
    renderPage(ADMIN_PERMS, "review_voided");
    await waitFor(() => expect(screen.queryByText("原单状态：已驳回，不能再次裁决。")).not.toBeNull());
    await waitFor(() => expect(screen.queryByTestId("approval-chain-node-main-1")).not.toBeNull());
    expect(screen.getByTestId("approval-chain-node-main-1").textContent).toContain("已作废");
  });
});

// 第十八批 DH 段第 395 条 E1-R17（BSM:521「……经最高权限审批后才可执行，追溯的范围与影响金额逐笔留痕。」）：审批链原件区对追溯适用申请
// 嵌申请摘要（各家、逐笔），对象类型显示中文。
describe("ApprovalChainPage 追溯适用申请原件", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/governance/approval-chain");
  });

  it("对象为结算配置追溯适用申请时嵌申请摘要，不显示「未识别类型」", async () => {
    const decision = { review_id: "review_retro", action_type: "settlement.config.retroactive_apply", object_type: "settlement_config_retro_application",
      object_id: "scra_9", initiated_by: "usr_cfg", review_status: "pending_review", reason: "结算配置追溯适用申请", evidence_attachment_ids: ["att_1"] };
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes("supervisor-review/pending")) return Promise.resolve(envelope([{ decision, schedule: null }]));
      if (url.includes("/review_retro/chain")) return Promise.resolve(raw([{ node_id: "n-retro", review_id: "review_retro", line_code: "main", seq: 1, approver_kind: "master", status: "pending" }]));
      if (url.endsWith("/supervisor-review/review_retro")) return Promise.resolve(raw(decision));
      if (url.includes("/settlement/config/retro-applications/scra_9")) return Promise.resolve(ok(retroApp()));
      return Promise.resolve(raw([]));
    }));
    render(<ApprovalChainPage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} focusObjectId="review_retro" />);
    await waitFor(() => expect(screen.queryByTestId("retro-summary-scra_9")).not.toBeNull());
    const text = screen.getByTestId("approval-chain-original").textContent ?? "";
    for (const expected of ["卡座提成费率", "合同晚签", "少补 ¥50.00", "多退 ¥25.00", "下个月工资补发"]) expect(text).toContain(expected);
    expect(document.body.textContent).not.toContain("未识别类型");
  });
});

// 第十八批 DP 段第 512 条 512-R4（规矩 62；2026-12-10 18DP 控制席判定第 1、4 点）：通过票种规则版本当前节点被 409 PASS_POOL_OVERFLOW 拦下时当场给「提交超池审批申请」。
describe("ApprovalChainPage 票种规则版本超池（第 512 条 512-R4）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    window.history.replaceState({}, "", "/admin/governance/approval-chain");
  });

  it("通过票种规则版本当前节点被 PASS_POOL_OVERFLOW 拦下：当场出「提交超池审批申请」，提交体带 ticket_rule_version 与版本编号", async () => {
    const decision = { review_id: "review_rv", action_type: "ticketing.ticket_type.publish", object_type: "ticket_type_rule_version", object_id: "ttrv_1",
      initiated_by: "usr_l1", review_status: "pending_review", reason: "跨域组合通票改价", evidence_attachment_ids: [] };
    const posts: { url: string; body: Record<string, unknown> }[] = [];
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (init?.method === "POST") posts.push({ url, body: JSON.parse(String(init.body ?? "{}")) as Record<string, unknown> });
      if (url.includes("supervisor-review/pending")) return Promise.resolve(envelope([{ decision, schedule: null }]));
      if (url.includes("/review_rv/chain")) {
        return Promise.resolve(raw([{ node_id: "n-rv", review_id: "review_rv", line_code: "main", seq: 1, approver_kind: "user", approver_id: "u1", status: "pending" }]));
      }
      if (url.includes("/review_rv/approve")) {
        return Promise.resolve(new Response(JSON.stringify({ success: false, code: "CONFLICT", detail_code: "PASS_POOL_OVERFLOW", message: "按这个改动，以下通票第一段应分合计会超过最不利一张票的可分配池：夜场通票（一号综合体，第一段 1,600.00 元，池 1,500.00 元，每份超出 100.00 元，已批超出 0.00 元，自 2026 年 12 月 1 日起）。须先提交超池审批申请，经平台审批后才能生效（超出部分由娱乐平台公司承担）" }),
          { status: 409, headers: { "content-type": "application/json" } }));
      }
      if (url.endsWith("/supervisor-review/review_rv")) return Promise.resolve(raw(decision));
      if (init?.method === "POST") return Promise.resolve(raw({ id: "ppo_new", status: "pending" }));
      return Promise.resolve(raw([]));
    }));
    render(<ApprovalChainPage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} focusObjectId="review_rv" />);
    await waitFor(() => expect((screen.queryByTestId("approval-chain-approve") as HTMLButtonElement | null)?.disabled).toBe(false));
    fireEvent.change(screen.getByTestId("approval-chain-comment"), { target: { value: "价格核对无误" } });
    vi.spyOn(window, "confirm").mockReturnValue(true);
    fireEvent.click(screen.getByTestId("approval-chain-approve"));
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-apply-submit")).not.toBeNull());
    fireEvent.change(screen.getByTestId("pool-overflow-apply-reason"), { target: { value: "跨域组合通票首月让利" } });
    fireEvent.click(screen.getByTestId("pool-overflow-apply-submit"));
    await waitFor(() => expect(posts.some((p) => p.url.endsWith("/settlement/config/pool-overflow-applications"))).toBe(true));
    expect(posts.find((p) => p.url.endsWith("/settlement/config/pool-overflow-applications"))?.body)
      .toMatchObject({ change_type: "ticket_rule_version", change_id: "ttrv_1", reason: "跨域组合通票首月让利" });
  });
});

// 第十八批 DR 段第 622 条 622-R6（2026-12-15 18DR 控制席判定第 1、5 点，JDR2-01；规矩 19、36）：高价值阈值、分红待审单写明生效时机——「生效起始日期已过，
// 批准后不生效，须重报」各审批节点都写，批准确认框同写；「今天」「以后」两句只在当前节点是最高权限节点时写；批准、驳回按钮不置灰。
describe("ApprovalChainPage 审批处写明生效时机（622-R6）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
    window.history.replaceState({}, "", "/admin/governance/approval-chain");
  });

  function renderThreshold(timing: string, effectiveFrom: string, current: "user" | "master") {
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.includes("supervisor-review/pending")) return Promise.resolve(envelope([]));
      if (url.includes("/review_hvt/chain")) return Promise.resolve(raw([
        { node_id: "n-sup", review_id: "review_hvt", line_code: "main", seq: 1, approver_kind: "user", approver_id: "usr_sup", status: current === "user" ? "pending" : "approved" },
        { node_id: "n-master", review_id: "review_hvt", line_code: "main", seq: 2, approver_kind: "master", approver_id: null, status: "pending" },
      ]));
      if (url.includes("/review_hvt/approve")) return Promise.resolve(raw({ review_id: "review_hvt", review_status: "approved" }));
      if (url.endsWith("/supervisor-review/review_hvt") && init?.method !== "POST") return Promise.resolve(raw({
        review_id: "review_hvt", review_status: "pending_review", action_type: "settlement.high_value_threshold.configure",
        object_type: "high_value_threshold", object_id: "hvt_d_1", initiated_by: "usr_d", evidence_attachment_ids: [],
        reason: "按近一年到货价复核", effective_from: effectiveFrom, effective_timing: timing,
      }));
      return Promise.resolve(raw([]));
    }));
    render(<ApprovalChainPage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} focusObjectId="review_hvt" />);
  }

  it("已过、轮到最高权限：写「生效起始日期已过，批准后不生效，须重报」，批准与驳回不置灰，批准确认框同写这句", async () => {
    renderThreshold("passed", "2026-12-14", "master");
    await waitFor(() => expect(screen.queryByTestId("approval-chain-effective-timing")?.textContent ?? "").toContain("生效起始日期已过，批准后不生效，须重报"));
    await waitFor(() => expect((screen.getByTestId("approval-chain-approve") as HTMLButtonElement).disabled).toBe(false));
    expect((screen.getByTestId("approval-chain-reject") as HTMLButtonElement).disabled).toBe(false);
    fireEvent.change(screen.getByTestId("approval-chain-comment"), { target: { value: "已核对" } });
    vi.spyOn(window, "confirm").mockReturnValue(false);
    fireEvent.click(screen.getByTestId("approval-chain-approve"));
    expect(window.confirm).toHaveBeenCalledWith(expect.stringContaining("全部节点通过后单据生效。生效起始日期已过，批准后不生效，须重报"));
  });

  it("已过、当前节点是上级：同样写明已过", async () => {
    renderThreshold("passed", "2026-12-14", "user");
    await waitFor(() => expect(screen.queryByTestId("approval-chain-effective-timing")?.textContent ?? "").toContain("生效起始日期已过，批准后不生效，须重报"));
  });

  it("今天、当前节点是上级：不写「批准即生效」，批准确认框不写已过", async () => {
    renderThreshold("today", "2026-12-15", "user");
    await waitFor(() => expect(screen.queryByTestId("approval-chain-node-main-1")?.textContent ?? "").toContain("待审（当前）"));
    expect(screen.queryByTestId("approval-chain-original")).not.toBeNull();
    expect(screen.queryByTestId("approval-chain-effective-timing")).toBeNull();
    await waitFor(() => expect((screen.getByTestId("approval-chain-approve") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.change(screen.getByTestId("approval-chain-comment"), { target: { value: "已核对" } });
    vi.spyOn(window, "confirm").mockReturnValue(false);
    fireEvent.click(screen.getByTestId("approval-chain-approve"));
    expect(window.confirm).toHaveBeenCalledWith(expect.not.stringContaining("已过"));
  });

  it("以后、轮到最高权限：写「批准后待生效，2026年12月20日起生效」", async () => {
    renderThreshold("future", "2026-12-20", "master");
    await waitFor(() => expect(screen.queryByTestId("approval-chain-effective-timing")?.textContent ?? "").toContain("批准后待生效，2026年12月20日起生效"));
  });

  it("今天、轮到最高权限：写「生效日为今天，批准即生效」", async () => {
    renderThreshold("today", "2026-12-15", "master");
    await waitFor(() => expect(screen.queryByTestId("approval-chain-effective-timing")?.textContent ?? "").toContain("生效日为今天，批准即生效"));
  });
});
