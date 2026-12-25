// 文件版本：V0.03
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { expect, it, vi } from "vitest";
import { StaffPayrollBasisPanel } from "./StaffPayrollBasisPanel";
import type { AdminApiClient } from "../types";

const scheme = { id: "scheme-1", userId: "employee", projectId: "project", version: "V0.01", status: "draft", reviewId: null, evidenceAttachmentIds: [], effectiveFrom: "2099-10-01", components: [], worktimeTerms: {}, paymentBasis: "合同工资日" };
const facts = { id: "facts-1", userId: "employee", month: "2099-10", status: "approved", reviewId: "facts-review", evidenceAttachmentIds: [], schemeVersionId: "scheme-1", componentFacts: [], cycleStart: "2099-10-01", cycleEnd: "2099-10-31", agreedDueDate: "2099-11-05" };
const calculation = { id: "calc-1", userId: "employee", month: "2099-10", factsId: "facts-1", statementKind: "monthly", originEventId: null, beforeTaxCent: 480000, schemeVersionId: "scheme-1", sourceFingerprint: "fp", createdAt: "2099-11-01T00:00:00Z" };
const performanceRules = { basePoints: 100, minPoints: 80, maxPoints: 120, gradeCoefficients: { A: 1.3, B: 1, C: 0.8 }, aCoefficientMin: 1, aCoefficientMax: 1.5, cCoefficientMin: 0.5, cCoefficientMax: 0.9,
  aCondition: "全勤且达标", cMissedPeriods: 2, cMissedPeriodsMin: 1, cMissedPeriodsMax: 3, assessmentPeriodMonths: 1, assessmentPeriodMonthsMin: 1, assessmentPeriodMonthsMax: 3 };
const rule = { id: "rule-1", status: "draft", reviewId: null, evidenceAttachmentIds: [], merchantId: "bar", ownerCompanyId: "owner", rules: performanceRules, deductions: { LATE_A_1: 10 }, effectiveFrom: "2099-10-01" };
function setup(schemes: unknown[] = [scheme], rules: unknown[] = [rule]) {
  const get = vi.fn(async (path: string) => {
    if (path.includes("timelines")) return [];
    if (path.includes("performance-rules?")) return rules;
    if (path.includes("schemes?")) return schemes;
    if (path.includes("period-facts?")) return [facts];
    if (path.includes("calculations?")) return [calculation];
    if (path.includes("tax-assessments?")) return [
      { id: "tax-old-service", status: "approved", payrollCalculationId: null, taxCent: 0 },
      { id: "tax-other", status: "approved", payrollCalculationId: "other-calculation", taxCent: 0 },
      { id: "tax-pending", status: "pending_review", payrollCalculationId: "calc-1", taxCent: 0 },
      { id: "tax-1", status: "approved", payrollCalculationId: "calc-1", taxCent: 10000 },
    ];
    return [];
  });
  const result = { statement: { id: "pay-1" }, pendingItems: [] };
  const post = vi.fn(async (path: string, _body: Record<string, unknown>) => path.endsWith("/calculations") ? calculation : path.endsWith("/settlements") ? result : { ...(path.includes("/performance-rules/") ? rule : scheme), status: "pending_review", reviewId: "review-1" });
  const postForm = vi.fn().mockResolvedValue({ id: "evidence-1" });
  const api = { get, post, postForm, getPaged: vi.fn(), put: vi.fn(), patch: vi.fn(), delete: vi.fn() } as unknown as AdminApiClient;
  const onSettled = vi.fn();
  render(<StaffPayrollBasisPanel api={api} user={{ id: "employee", username: "employee", accountType: "staff" }} month="2099-10" onSettled={onSettled} effectivePermissions={{ status: "ready", value: { wildcard: true, grants: [], denies: [] } }} setActionResult={vi.fn()} setGlobalError={vi.fn()} />);
  return { get, post, postForm, onSettled, result };
}
const fill = (label: string, value: string) => fireEvent.change(screen.getByLabelText(label), { target: { value } });
async function load() { fill("查阅员工账号", "employee"); fill("计薪项目编号", "project"); fireEvent.click(screen.getByRole("button", { name: "读取员工计薪依据" })); await screen.findByText("合同工资日", { exact: false }); }
async function upload() {
  await waitFor(() => expect(screen.getByLabelText("计薪依据原件")).not.toBeDisabled());
  fireEvent.change(screen.getByLabelText("计薪依据原件"), { target: { files: [new File(["actual image"], "basis.png", { type: "image/png" })] } });
  await screen.findByText(/已关联 1 份原件/);
}
it("方案提交上传绑定真实草案，只传财务线，人力由系统确定", async () => {
  const { post, postForm } = setup(); await load();
  expect(screen.getByText(/约定工资日 2099年11月5日/)).toBeTruthy();
  fireEvent.click(screen.getByRole("button", { name: "上传依据并提交审批" })); await upload();
  const data = postForm.mock.calls[0]![1] as FormData;
  expect(data.get("business_id")).toBe("scheme-1"); expect(data.get("business_type")).toBe("staff_payroll_scheme"); expect(data.get("attachment_role")).toBe("professional_basis");
  expect(data.get("file")).toBeInstanceOf(File);
  fill("财务最终审批人", "finance");
  expect(screen.queryByLabelText("人力最终审批人")).toBeNull();
  fireEvent.click(screen.getByTestId("payroll-basis-submit-guided-next")); fireEvent.click(screen.getByTestId("payroll-basis-submit"));
  await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/staff/payroll/schemes/scheme-1/submit", expect.objectContaining({ evidenceAttachmentIds: ["evidence-1"], parallelLines: [{ lineCode: "finance_review", finalApproverId: "finance" }] })));
});
// 第 1141 条 1141-R3（BSM:1490「按经营主体可配，酒吧商户作为独立经营主体同样适用」「只对后续周期生效」）
it("读酒吧员工后自动按商户读绩效规则，扣分只能选当月生效那份里的事项", async () => {
  const approved = (id: string, effectiveFrom: string, deductions: Record<string, number>) => ({ ...rule, id, status: "approved", effectiveFrom, deductions });
  const { get } = setup([{ ...scheme, id: "scheme-next", status: "approved", merchantId: "other-bar", payerCompanyId: "other-owner", effectiveFrom: "2099-11-01", effectiveTo: null },
    { ...scheme, id: "scheme-bar", status: "approved", merchantId: "bar", payerCompanyId: "owner", effectiveFrom: "2099-09-01", effectiveTo: null, components: [{ code: "performance", label: "绩效工资", method: "performance", amountCent: 100000 }] }],
    [approved("rule-next", "2099-11-01", { NEXT_ONLY: 5 }), approved("rule-now", "2099-10-01", { LATE_A_1: 10 }), approved("rule-old", "2099-01-01", { OLD_ONLY: 3 })]);
  fill("查阅员工账号", "employee"); fill("计薪项目编号", "project"); fireEvent.click(screen.getByRole("button", { name: "读取员工计薪依据" }));
  await waitFor(() => expect(within(screen.getByLabelText("已批准扣分规则")).getAllByRole("option").map(item => item.textContent)).toEqual(["请选择", "LATE_A_1"]));
  expect(get.mock.calls.map(([path]) => path).filter(path => path.includes("performance-rules?"))).toEqual(["/api/v1/staff/payroll/performance-rules?owner_company_id=owner&merchant_id=bar"]);
  expect(screen.getByLabelText("绩效规则经营主体")).toHaveValue("owner"); expect(screen.getByLabelText("绩效规则商户")).toHaveValue("bar");
  expect(screen.getByText(/rule-now/).closest("tr")).toHaveTextContent(/2099年10月1日 起适用.*基础分 100（可填 80～120）.*A档倍率 1.3（1～1.5）.*C档倍率 0.8（0.5～0.9）.*全勤且达标.*连续 2 个周期.*每 1 个月.*LATE_A_1：10 分/);
});
it("没有绩效项目的员工，扣分事项为空、不能发起扣分", async () => {
  setup([{ ...scheme, status: "approved", merchantId: "bar", payerCompanyId: "owner", effectiveTo: null }], [{ ...rule, status: "approved" }]);
  fill("查阅员工账号", "employee"); fill("计薪项目编号", "project"); fireEvent.click(screen.getByRole("button", { name: "读取员工计薪依据" }));
  await waitFor(() => { expect(screen.queryByText(/rule-1/)).not.toBeNull(); expect(screen.getByRole("button", { name: "读取员工计薪依据" })).not.toBeDisabled(); });
  expect(within(screen.getByLabelText("已批准扣分规则")).getAllByRole("option").map(item => item.textContent)).toEqual(["请选择"]);
  expect(screen.getByRole("button", { name: "发起绩效扣分复核" })).toBeDisabled();
});
it("没有已批准方案时，手填公司也能打开新建绩效规则", async () => {
  setup();
  await waitFor(() => expect(screen.queryByLabelText("绩效规则经营主体")).not.toBeNull());
  fill("绩效规则经营主体", "owner");
  fireEvent.click(screen.getByRole("button", { name: "＋ 新建绩效规则" }));
  await waitFor(() => expect(screen.getByLabelText("绩效基础分")).toHaveValue("100"));
});
it("绩效规则审批沿真实经营主体GM，不允许临时填写审批人", async () => {
  const { post, postForm } = setup();
  await waitFor(() => expect(screen.queryByLabelText("绩效规则经营主体")).not.toBeNull());
  fill("绩效规则经营主体", "owner"); fill("绩效规则商户", "bar");
  fireEvent.click(screen.getByRole("button", { name: "读取绩效规则" }));
  fireEvent.click(await screen.findByRole("button", { name: "上传依据并提交审批" })); await upload();
  expect((postForm.mock.calls[0]![1] as FormData).get("business_type")).toBe("staff_performance_rule");
  expect(screen.queryByLabelText("财务最终审批人")).toBeNull();
  fireEvent.click(screen.getByTestId("payroll-basis-submit-guided-next")); fireEvent.click(screen.getByTestId("payroll-basis-submit"));
  await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/staff/payroll/performance-rules/rule-1/submit", expect.objectContaining({ parallelLines: [], evidenceAttachmentIds: ["evidence-1"] })));
});
it("完整工资只选本次批准税认定，定格请求不自报工资或已付金额", async () => {
  const { post, onSettled, result } = setup(); await load();
  fireEvent.click(screen.getByRole("button", { name: "按本单核算工资" }));
  fireEvent.click(screen.getByRole("button", { name: "生成本次税前核算原件" }));
  await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/staff/payroll/calculations", expect.objectContaining({ userId: "employee", month: "2099-10", factsId: "facts-1", statementKind: "monthly", originEventId: null })));
  fireEvent.click(screen.getByRole("button", { name: "读取核算原件及税务认定" }));
  const select = screen.getByLabelText("已批准匹配税务认定");
  await waitFor(() => expect(within(select).getByRole("option", { name: /tax-1/ })).toBeTruthy());
  expect(within(select).queryByRole("option", { name: /tax-old|tax-other|tax-pending/ })).toBeNull();
  fill("已批准匹配税务认定", "tax-1");
  fireEvent.click(screen.getByTestId("payroll-settle-guided-next")); fireEvent.click(screen.getByTestId("payroll-settle-submit"));
  await waitFor(() => expect(onSettled).toHaveBeenCalledWith(result));
  const body = post.mock.calls.find(([path]) => path.endsWith("/settlements"))?.[1];
  expect(body).toMatchObject({ calculationId: "calc-1", taxAssessmentId: "tax-1", userId: "employee", month: "2099-10" });
  expect(body).not.toHaveProperty("amountCent"); expect(body).not.toHaveProperty("paid");
});
