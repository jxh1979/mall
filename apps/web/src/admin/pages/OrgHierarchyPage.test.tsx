// 文件版本：V0.05
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { OrgHierarchyPage } from "./OrgHierarchyPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

function raw(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }), { status: 200, headers: { "content-type": "application/json" } });
}

const HIERARCHY = [{ user_id: "usr_a", superior_id: "usr_b", line_code: "finance_review", updated_by: "usr_admin", updated_at: "2026-09-06T02:00:00Z" }];
const LINES = [
  { line_code: "finance_review", line_name: "财务审核线", min_start_rank: 6, entry_user_id: "usr_fin_entry", status: "active" },
  { line_code: "legal_review", line_name: "法务审核线", min_start_rank: 5, entry_user_id: null, status: "active" },
  { line_code: "business_review", line_name: "业务审核线", min_start_rank: 4, entry_user_id: null, status: "active" },
  { line_code: "tax_review", line_name: "税务审核线", min_start_rank: 4, entry_user_id: null, status: "inactive" },
];
// 第十八批 AM 段第 241 条 241-R8：付款确认各支付类型在财务、法务两线之外的必带线。
const FLOWS = [
  { payment_type: "purchase_inbound", payment_type_label: "采购入库", line_codes: ["business_review"] },
  { payment_type: "staff_payroll", payment_type_label: "员工工资", line_codes: [] },
];
const USERS = [
  { id: "owner", username: "商户老板", account_type: "staff", merchant_owner_source: "profile" },
  { id: "principal", username: "主理人", account_type: "staff", merchant_owner_source: "dividend_plan" },
  { id: "usr_master_authority", username: "master-authority", account_type: "master_authority" },
  { id: "vendor", username: "外包", account_type: "outsourced_vendor" },
  { id: "dealer", username: "经销商", account_type: "dealer" },
  { id: "usr_a", username: "staff_staff_0f8fad5b-d9cb-469f-a165-70867728950e", account_type: "staff", staff_name: "张三" }, { id: "usr_b", username: "b", account_type: "merchant_admin", staff_name: "李四" },
  { id: "usr_hr", username: "hr", account_type: "staff", staff_name: "王五" },
];

function makeApi(): AdminApi {
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if (url.includes("/payment-confirmation-flows/") && init?.method === "PUT") {
      return Promise.resolve(raw({ payment_type: "staff_payroll", payment_type_label: "员工工资", line_codes: ["business_review"] }));
    }
    if (url.includes("/payment-confirmation-flows")) return Promise.resolve(raw(FLOWS));
    if (url.includes("/org-hierarchy/") && init?.method === "PUT") return Promise.resolve(raw({ user_id: "usr_a", superior_id: "usr_hr", line_code: null }));
    if (url.includes("/approval-lines/") && init?.method === "PUT") return Promise.resolve(raw({ line_code: "legal_review", line_name: "法务审核线", min_start_rank: 3, entry_user_id: null, status: "active" }));
    if (url.includes("/org-hierarchy")) return Promise.resolve(raw(HIERARCHY));
    if (url.includes("/approval-lines")) return Promise.resolve(raw(LINES));
    if (url.includes("/access/users")) return Promise.resolve(raw(USERS));
    return Promise.resolve(raw([]));
  }));
  return new AdminApi("test-token");
}

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
const VIEW_ONLY: EffectivePermissionsState = { status: "ready", value: { grants: ["access.user.view"], denies: [], wildcard: false } };

function renderPage(effectivePermissions: EffectivePermissionsState = ADMIN_PERMS) {
  const props: AdminPageProps = {
    api: makeApi(),
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions,
  };
  render(<OrgHierarchyPage {...props} />);
  return props;
}

// M087-A-01 / A-03（PGM-1.7.1 组织层级「直接上级」与平行审批线「最低起点层级」）
describe("OrgHierarchyPage 组织层级与审批线维护", () => {
  afterEach(() => vi.unstubAllGlobals());

  const values = (testId: string) => Array.from((screen.getByTestId(testId) as HTMLSelectElement).options).map((x) => x.value);

  it("展示直接上级表与审批线表，人都写姓名（账号）；直接上级从员工、商户老板或主理人（去掉本人）和最高权限里选，保存提交 superior_id 且结果为中文句子", async () => {
    const props = renderPage();
    await waitFor(() => expect(screen.getByTestId("org-hierarchy-row-usr_a")).toBeTruthy());
    expect(screen.getByTestId("org-hierarchy-row-usr_a").textContent).toMatch(/^张三（…7728950e）李四（b）finance_review…sr_admin/);
    expect(screen.getByTestId("approval-line-row-finance_review").textContent).not.toContain("usr_fin_entry");
    expect(values("org-hierarchy-superior")).toEqual(["", "owner", "principal", "usr_b", "usr_hr", "usr_master_authority"]);
    expect(screen.getByTestId("org-hierarchy-superior").textContent).toContain("王五（hr）最高权限");
    expect(screen.getByTestId("approval-line-row-finance_review").textContent).toContain("财务审核线");
    expect(screen.getByTestId("approval-line-row-finance_review").textContent).toContain("启用");

    fireEvent.change(screen.getByTestId("org-hierarchy-superior"), { target: { value: "usr_hr" } });
    fireEvent.click(screen.getByTestId("org-hierarchy-save"));
    const fetchMock = vi.mocked(globalThis.fetch);
    await waitFor(() => expect(fetchMock.mock.calls.some(([input, init]) => String(input).includes("/org-hierarchy/usr_a") && (init as RequestInit | undefined)?.method === "PUT")).toBe(true));
    const call = fetchMock.mock.calls.find(([input, init]) => String(input).includes("/org-hierarchy/usr_a") && (init as RequestInit | undefined)?.method === "PUT");
    const body = JSON.parse(String((call?.[1] as RequestInit | undefined)?.body));
    expect(body.superior_id).toBe("usr_hr");
    expect(body.idempotency_key).toBeTruthy();
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalledWith("已把 张三（…7728950e） 的直接上级设为 王五（hr）"));
  });

  it("直接上级不可留空，老板、外包、经销商和最高权限不列为待维护员工", async () => {
    renderPage();
    await waitFor(() => expect(screen.queryByTestId("org-hierarchy-user")).not.toBeNull());
    const list = screen.getByTestId("org-hierarchy-user") as HTMLSelectElement;
    expect(Array.from(list.options).map((x) => x.value)).toEqual(["usr_a", "usr_b", "usr_hr"]);
    fireEvent.click(screen.getByTestId("org-hierarchy-save"));
    await waitFor(() => expect(screen.getByTestId("org-hierarchy-error").textContent).toContain("请选择直接上级"));
    expect(vi.mocked(globalThis.fetch).mock.calls.some(([, init]) => init?.method === "PUT")).toBe(false);
  });

  it("换一名员工，直接上级候选去掉的是他本人；最低起点层级越界在页面即拒绝", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("org-hierarchy-form")).toBeTruthy());
    fireEvent.change(screen.getByTestId("org-hierarchy-user"), { target: { value: "usr_b" } });
    expect(values("org-hierarchy-superior")).toEqual(["", "owner", "principal", "usr_a", "usr_hr", "usr_master_authority"]);

    fireEvent.change(screen.getByTestId("approval-line-code"), { target: { value: "legal_review" } });
    fireEvent.change(screen.getByTestId("approval-line-name"), { target: { value: "法务审核线" } });
    fireEvent.change(screen.getByTestId("approval-line-rank"), { target: { value: "31" } });
    fireEvent.click(screen.getByTestId("approval-line-save"));
    await waitFor(() => expect(screen.getByTestId("org-hierarchy-error").textContent).toContain("1 到 30"));
  });

  it("保存审批线提交 min_start_rank 与 status、不发写死备注（198-R5）；只有 view 权限时保存按钮不可用", async () => {
    const props = renderPage();
    await waitFor(() => expect(screen.getByTestId("approval-line-form")).toBeTruthy());
    // 起点人、会签负责人可空；正在用的人不在清单里（如已停用）时保留原值，不会被静默清掉
    expect(values("approval-line-entry")).toEqual(["", "owner", "principal", "usr_a", "usr_b", "usr_hr", "usr_master_authority"]);
    fireEvent.click(screen.getByTestId("approval-line-select-finance_review"));
    expect((screen.getByTestId("approval-line-entry") as HTMLSelectElement).value).toBe("usr_fin_entry");
    fireEvent.click(screen.getByTestId("approval-line-select-legal_review"));
    expect((screen.getByTestId("approval-line-entry") as HTMLSelectElement).value).toBe("");
    fireEvent.change(screen.getByTestId("approval-line-rank"), { target: { value: "3" } });
    fireEvent.change(screen.getByTestId("approval-line-hr"), { target: { value: "usr_hr" } });
    fireEvent.click(screen.getByTestId("approval-line-save"));
    const fetchMock = vi.mocked(globalThis.fetch);
    await waitFor(() => expect(fetchMock.mock.calls.some(([input]) => String(input).includes("/approval-lines/legal_review"))).toBe(true));
    const call = fetchMock.mock.calls.find(([input]) => String(input).includes("/approval-lines/legal_review"));
    const body = JSON.parse(String((call?.[1] as RequestInit | undefined)?.body));
    expect(body.min_start_rank).toBe(3);
    expect(body.hr_final_approver_id).toBe("usr_hr");
    expect(body.status).toBe("active");
    expect(body).not.toHaveProperty("operator_note");
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalledWith(expect.stringMatching(/^已保存平行审批线 legal_review/)));

    vi.unstubAllGlobals();
    renderPage(VIEW_ONLY);
    await waitFor(() => expect(screen.getAllByTestId("org-hierarchy-save").length).toBeGreaterThan(0));
    const buttons = screen.getAllByTestId("org-hierarchy-save") as HTMLButtonElement[];
    expect(buttons[buttons.length - 1]?.disabled).toBe(true);
  });

  // 第十八批 AM 段第 241 条 241-R8（BSM:1803「具体流程按支付类型分别设定」；第十八批裁决 66「每类必带财务、法务两线」、67「审批线页设定」）。
  it("付款确认流程表显示支付类型中文名与两线之外的必带线；只能勾在用的其他线；保存发 PUT", async () => {
    const props = renderPage();
    await waitFor(() => expect(screen.queryByTestId("payment-flow-row-purchase_inbound")).not.toBeNull());
    const purchase = screen.getByTestId("payment-flow-row-purchase_inbound").textContent ?? "";
    expect(purchase).toContain("采购入库");
    expect(purchase).toContain("业务审核线");
    expect(purchase).not.toContain("business_review");
    expect(screen.getByTestId("payment-flow-row-staff_payroll").textContent).toContain("员工工资");

    fireEvent.click(screen.getByTestId("payment-flow-select-staff_payroll"));
    await waitFor(() => expect((screen.getByTestId("payment-flow-type") as HTMLSelectElement).value).toBe("staff_payroll"));
    expect(screen.queryByTestId("payment-flow-line-finance_review")).toBeNull();
    expect(screen.queryByTestId("payment-flow-line-legal_review")).toBeNull();
    expect(screen.queryByTestId("payment-flow-line-tax_review")).toBeNull();
    fireEvent.click(screen.getByTestId("payment-flow-line-business_review"));
    fireEvent.click(screen.getByTestId("payment-flow-save"));

    const fetchMock = vi.mocked(globalThis.fetch);
    const isPut = ([input, init]: unknown[]) => String(input).includes("/payment-confirmation-flows/staff_payroll") && (init as RequestInit | undefined)?.method === "PUT";
    await waitFor(() => expect(fetchMock.mock.calls.some(isPut)).toBe(true));
    const body = JSON.parse(String((fetchMock.mock.calls.find(isPut)?.[1] as RequestInit | undefined)?.body));
    expect(body.line_codes).toEqual(["business_review"]);
    expect(body.idempotency_key).toBeTruthy();
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalledWith(expect.stringContaining("员工工资")));
  });
});
