// 文件版本：V0.03
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { expect, it, vi } from "vitest";
import { StaffPayrollCalendarForm } from "./StaffPayrollCalendarForm";
import { StaffPayrollPeriodForm } from "./StaffPayrollPeriodForm";
import { StaffPayrollScoreRulesForm } from "./StaffPayrollScoreRulesForm";
import type { AdminApiClient } from "../types";
import type { PayrollCalendar, PayrollScheme } from "./staffPayrollTypes";

const fill = (label: string, value: string) => fireEvent.change(screen.getByLabelText(label), { target: { value } });
function apiFixture() { return { get: vi.fn(), post: vi.fn().mockResolvedValue({ id: "draft-1" }), put: vi.fn(), patch: vi.fn(), delete: vi.fn(), getPaged: vi.fn() } as unknown as AdminApiClient; }
it("日历逐日明确性质，不猜法定假日或漏末日", async () => {
  const api = apiFixture();
  render(<StaffPayrollCalendarForm api={api} projectId="project" open onClose={vi.fn()} onSaved={vi.fn()} />);
  fill("日历开始日期", "2099-10-01"); fill("日历结束日期", "2099-10-02"); fill("日历来源依据", "正式安排及法定日期核实"); fill("日历申请事由", "批准计薪日期");
  fireEvent.click(screen.getByRole("button", { name: "生成逐日日历" }));
  expect((screen.getByLabelText("日期性质2099-10-01") as HTMLSelectElement).value).toBe("");
  fireEvent.click(screen.getByTestId("payroll-calendar-guided-next"));
  expect(screen.getByTestId("payroll-calendar-guided-error")).toHaveTextContent("核实范围内每一天");
  expect(api.post).not.toHaveBeenCalled();
  fill("日期性质2099-10-01", "statutory_holiday"); fill("日期性质2099-10-02", "adjusted_workday");
  fireEvent.click(screen.getByTestId("payroll-calendar-guided-next")); fireEvent.click(screen.getByTestId("payroll-calendar-save"));
  await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/staff/payroll/calendars", expect.objectContaining({ projectId: "project", days: [{ date: "2099-10-01", kind: "statutory_holiday" }, { date: "2099-10-02", kind: "adjusted_workday" }] })));
});
it("数量事实记录已扣事假及真实请假来源，固定月额不接受手填已扣", async () => {
  const api = apiFixture();
  const scheme = { id: "scheme", version: "V0.01", status: "approved", effectiveFrom: "2099-10-01", components: [
    { code: "base", label: "基础", type: "base", method: "fixed_monthly" },
    { code: "allowance", label: "数量补贴", type: "allowance", method: "per_unit" },
  ] } as PayrollScheme;
  const calendar = { id: "calendar", status: "approved", version: "V0.01", startDate: "2099-10-01", endDate: "2099-11-05" } as PayrollCalendar;
  render(<StaffPayrollPeriodForm api={api} open userId="employee" month="2099-10" schemes={[scheme]} calendars={[calendar]} onClose={vi.fn()} onSaved={vi.fn()} />);
  fill("已批准薪资方案", "scheme"); fill("已批准计薪日历", "calendar");
  fill("工时周期开始日期", "2099-10-01"); fill("工时周期结束日期", "2099-10-31"); fill("周期标准分钟", "9600"); fill("期间事实申请事由", "已核实");
  // 第 1102 条 1102-R3：约定工资支付日由系统按本综合体的发薪日带出，表单不再手填。
  expect(screen.queryByLabelText("约定工资支付日")).toBeNull();
  expect(screen.getByText("工资支付日按本综合体的发薪日自动带出，遇休息日提前；所选工资日历须盖到那一天。")).toBeTruthy();
  fill("事实1数量", "9"); fill("事实1分母", "10"); fill("事实1已扣事假", "100"); fill("事实1依据", "已按实到数量折算");
  fireEvent.click(screen.getByTestId("payroll-period-guided-next"));
  expect(screen.getByTestId("payroll-period-guided-error")).toHaveTextContent("关联实际请假单号"); expect(api.post).not.toHaveBeenCalled();
  fill("事实1请假单号", "leave-1,leave-2");
  expect(screen.queryByLabelText("事实2数量")).toBeNull(); expect(screen.queryByText("本期绩效事实")).toBeNull();
  fireEvent.click(screen.getByTestId("payroll-period-guided-next")); fireEvent.click(screen.getByTestId("payroll-period-save"));
  await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/staff/payroll/period-facts", expect.objectContaining({ userId: "employee", month: "2099-10", componentFacts: [{ componentCode: "allowance", quantity: 9, denominator: 10, embeddedLeaveCent: 10000, appliedLeaveIds: ["leave-1", "leave-2"], evidenceBasis: "已按实到数量折算" }], cycleStandardMinutes: 9600, statutoryDueDate: null })));
  expect(vi.mocked(api.post).mock.calls[0]![1]).not.toHaveProperty("agreedDueDate");
  expect(vi.mocked(api.post).mock.calls[0]![1]).toHaveProperty("performanceFacts", null);
});
// 第 1141 条 1141-R3：绩效规则不在个人方案里，按方案有没有绩效项目决定要不要填绩效事实。
it("方案有绩效项目时须填本期绩效事实并随提交带上", async () => {
  const api = apiFixture();
  const scheme = { id: "scheme", version: "V0.01", status: "approved", effectiveFrom: "2099-10-01", components: [
    { code: "base", label: "基础", type: "base", method: "fixed_monthly" }, { code: "performance", label: "绩效", type: "performance", method: "performance" },
  ] } as PayrollScheme;
  const calendar = { id: "calendar", status: "approved", version: "V0.01", startDate: "2099-10-01", endDate: "2099-11-05" } as PayrollCalendar;
  render(<StaffPayrollPeriodForm api={api} open userId="employee" month="2099-10" schemes={[scheme]} calendars={[calendar]} onClose={vi.fn()} onSaved={vi.fn()} />);
  fill("已批准薪资方案", "scheme"); fill("已批准计薪日历", "calendar");
  await waitFor(() => expect(screen.queryByText("本期绩效事实")).not.toBeNull());
  fill("工时周期开始日期", "2099-10-01"); fill("工时周期结束日期", "2099-10-31"); fill("周期标准分钟", "9600"); fill("期间事实申请事由", "已核实");
  fireEvent.click(screen.getByTestId("payroll-period-guided-next"));
  expect(screen.getByTestId("payroll-period-guided-error")).toHaveTextContent("请明确绩效条件、达标情况和事实依据");
  fill("是否满足A档条件", "no"); fill("本期是否达标", "yes"); fill("绩效事实依据", "业绩表");
  fireEvent.click(screen.getByTestId("payroll-period-guided-next")); fireEvent.click(screen.getByTestId("payroll-period-save"));
  await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/staff/payroll/period-facts", expect.objectContaining({ performanceFacts: { aConditionMet: false, targetMet: true, evidenceBasis: "业绩表" } })));
});
// 第 1141 条 1141-R3（BSM:1490、ENUM:283「出厂默认 100 分，须同时配置上下限」「档次系数以 B 档 100% 为基准」）
it("绩效规则整份填写：基础分预填 100、B 档固定 100%，缺任一上下限不能提交，提交不带项目", async () => {
  const api = apiFixture();
  render(<StaffPayrollScoreRulesForm api={api} open ownerCompanyId="owner" merchantId="bar" onClose={vi.fn()} onSaved={vi.fn()} />);
  await waitFor(() => expect(screen.queryByLabelText("绩效基础分")).not.toBeNull());
  expect(screen.getByLabelText("绩效基础分")).toHaveValue("100");
  expect(screen.getByLabelText("B档倍率")).toHaveValue("1（即 100%）"); expect(screen.getByLabelText("B档倍率")).toHaveAttribute("readonly");
  fill("绩效规则生效日期", "2099-10-01"); fill("绩效规则事由", "本店首份"); fill("分值规则1编号", "LATE_A_1"); fill("分值规则1分值", "10");
  const bounds = { "绩效基础分下限": "80", "绩效基础分上限": "120", "A档倍率下限": "1", "A档倍率上限": "1.5", "C档倍率下限": "0.5", "C档倍率上限": "0.9",
    "C档连续未达标周期下限": "1", "C档连续未达标周期上限": "3", "绩效周期月数下限": "1", "绩效周期月数上限": "2" };
  for (const [label, value] of Object.entries({ "A档倍率": "1.3", "C档倍率": "0.8", "A档条件": "全勤", "C档连续未达标周期": "2", "绩效周期月数": "1", ...bounds })) fill(label, value);
  for (const [label, value] of Object.entries(bounds)) {
    fill(label, ""); fireEvent.click(screen.getByTestId("payroll-score-rules-guided-next"));
    expect(screen.getByTestId("payroll-score-rules-guided-error")).toHaveTextContent(`请明确填写${label}`); fill(label, value);
  }
  expect(api.post).not.toHaveBeenCalled();
  fireEvent.click(screen.getByTestId("payroll-score-rules-guided-next")); fireEvent.click(screen.getByTestId("payroll-score-rules-save"));
  await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/staff/payroll/performance-rules", expect.objectContaining({ merchantId: "bar", ownerCompanyId: "owner", effectiveFrom: "2099-10-01",
    deductions: { LATE_A_1: 10 }, rules: { basePoints: 100, minPoints: 80, maxPoints: 120, gradeCoefficients: { A: 1.3, B: 1, C: 0.8 }, aCondition: "全勤", cMissedPeriods: 2, assessmentPeriodMonths: 1,
      aCoefficientMin: 1, aCoefficientMax: 1.5, cCoefficientMin: 0.5, cCoefficientMax: 0.9, cMissedPeriodsMin: 1, cMissedPeriodsMax: 3, assessmentPeriodMonthsMin: 1, assessmentPeriodMonthsMax: 2 } })));
  expect(vi.mocked(api.post).mock.calls[0]![1]).not.toHaveProperty("projectId");
});
