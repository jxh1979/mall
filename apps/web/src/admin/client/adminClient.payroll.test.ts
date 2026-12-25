// 文件版本：V0.02
import { afterEach, expect, it, vi } from "vitest";
import { AdminApi } from "./adminClient";

afterEach(() => vi.unstubAllGlobals());
it("工资接口保留等级及扣分规则字典键，普通字段仍双向转换", async () => {
  const fetchMock = vi.fn().mockImplementation(async () => new Response(JSON.stringify({ code: "OK", data: { rules: { grade_coefficients: { A: 1.2, B: 1, C: 0.8 } }, deductions: { LATE_A_1: 10, late_shift_2: 5 } } })));
  vi.stubGlobal("fetch", fetchMock);
  const api = new AdminApi();
  const rules = { gradeCoefficients: { A: 1.2, B: 1, C: 0.8 } }, deductions = { LATE_A_1: 10, late_shift_2: 5 };
  await expect(api.get("/api/v1/staff/payroll/performance-rules?owner_company_id=owner")).resolves.toEqual({ rules, deductions });
  await api.post("/api/v1/staff/payroll/performance-rules", { idempotencyKey: "payroll-dictionary", rules, deductions });
  expect(JSON.parse(String((fetchMock.mock.calls[1]![1] as RequestInit).body))).toMatchObject({ rules: { grade_coefficients: rules.gradeCoefficients }, deductions });
});
