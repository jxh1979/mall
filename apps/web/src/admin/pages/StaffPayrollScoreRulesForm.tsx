// 文件版本：V0.02
import React from "react";
import { GuidedFlowModal } from "../components/GuidedFlowModal";
import type { AdminApiClient } from "../types";
import type { PayrollScoreRuleVersion } from "./staffPayrollTypes";
import { payrollNumber } from "./StaffPayrollSchemeForm";

const POINTS = { basePoints: "绩效基础分", minPoints: "绩效基础分下限", maxPoints: "绩效基础分上限" };
const GRADE_A = { gradeA: "A档倍率", aCoefficientMin: "A档倍率下限", aCoefficientMax: "A档倍率上限" };
const GRADE_C = { gradeC: "C档倍率", cCoefficientMin: "C档倍率下限", cCoefficientMax: "C档倍率上限" };
const PERIODS = { cMissedPeriods: "C档连续未达标周期", cMissedPeriodsMin: "C档连续未达标周期下限", cMissedPeriodsMax: "C档连续未达标周期上限", assessmentPeriodMonths: "绩效周期月数", assessmentPeriodMonthsMin: "绩效周期月数下限", assessmentPeriodMonthsMax: "绩效周期月数上限" };

export function StaffPayrollScoreRulesForm({ api, open, merchantId, ownerCompanyId, onClose, onSaved }: { api: AdminApiClient; open: boolean; merchantId: string; ownerCompanyId: string; onClose: () => void; onSaved: (row: PayrollScoreRuleVersion) => void }) {
  const [date, setDate] = React.useState("");
  const [reason, setReason] = React.useState("");
  const [aCondition, setACondition] = React.useState("");
  const [values, setValues] = React.useState<Record<string, string>>({ basePoints: "100" });
  const [rules, setRules] = React.useState([{ code: "", points: "" }]);
  const [error, setError] = React.useState("");
  const [busy, setBusy] = React.useState(false);
  const key = React.useRef("");
  React.useEffect(() => { if (open) { key.current = crypto.randomUUID(); setError(""); } }, [open]);
  function body() {
    if (!ownerCompanyId.trim() || !date || !reason.trim() || !aCondition.trim() || rules.some(row => !row.code.trim())) throw new Error("请填写经营主体、生效日期、事由、A档条件及每条规则编号");
    const numbers = (fields: Record<string, string>, integer = false) => Object.fromEntries(Object.entries(fields).map(([name, label]) => [name, payrollNumber(values[name] ?? "", label, integer)]));
    const { gradeA, gradeC, ...rest } = { ...numbers({ ...POINTS, ...GRADE_A, ...GRADE_C }), ...numbers(PERIODS, true) };
    if (new Set(rules.map(row => row.code.trim())).size !== rules.length) throw new Error("扣分规则编号不能重复");
    if (rules.some(row => payrollNumber(row.points, "规则分值") <= 0)) throw new Error("扣分分值必须大于零");
    return { idempotencyKey: key.current, merchantId: merchantId.trim() || null, ownerCompanyId: ownerCompanyId.trim(), effectiveFrom: date, reason: reason.trim(),
      rules: { ...rest, gradeCoefficients: { A: gradeA, B: 1, C: gradeC }, aCondition: aCondition.trim() }, deductions: Object.fromEntries(rules.map(row => [row.code.trim(), payrollNumber(row.points, "规则分值")])) };
  }
  function validate() { try { body(); return null; } catch (e) { return (e as Error).message; } }
  async function save() {
    setBusy(true); setError("");
    try { onSaved(await api.post<PayrollScoreRuleVersion>("/api/v1/staff/payroll/performance-rules", body())); onClose(); }
    catch (e) { setError(e instanceof Error ? e.message : "绩效规则草案保存失败"); } finally { setBusy(false); }
  }
  const fields = (labels: Record<string, string>) => Object.entries(labels).map(([name, label]) => <label key={name}>{label}<input aria-label={label} value={values[name] ?? ""} onChange={e => setValues(old => ({ ...old, [name]: e.target.value }))} /></label>);
  return <GuidedFlowModal open={open} title="新建绩效规则" testId="payroll-score-rules-guided" submitTestId="payroll-score-rules-save" submitLabel="保存绩效规则草案" error={error || undefined} submitting={busy} onClose={onClose} onSubmit={() => void save()}
    steps={[{ title: "经营主体及绩效规则", validate, content: <><p>经营主体：{ownerCompanyId}；商户：{merchantId || "公司自有人员"}。保存后上传原件，交实际经营主体总经理或合法授权人批准；已有生效的规则时，新规则最早从下月起。</p>
      <label>绩效规则生效日期（每月 1 日）<input aria-label="绩效规则生效日期" type="date" value={date} onChange={e => setDate(e.target.value)} /></label>
      <label>绩效规则事由<input aria-label="绩效规则事由" value={reason} onChange={e => setReason(e.target.value)} /></label>
      <fieldset><legend>基础分和各档倍率</legend><p>倍率按倍数填写，例如 1.2 即 120%；B 档固定为 100%。</p>
        {fields(POINTS)}{fields(GRADE_A)}<label>B档倍率<input aria-label="B档倍率" readOnly value="1（即 100%）" /></label>{fields(GRADE_C)}
        <label>A档条件<input aria-label="A档条件" value={aCondition} onChange={e => setACondition(e.target.value)} /></label>{fields(PERIODS)}</fieldset>
      {rules.map((row, i) => <fieldset key={i}><legend>扣分标准 {i + 1}</legend><label>规则编号<input aria-label={`分值规则${i + 1}编号`} value={row.code} onChange={e => setRules(old => old.map((item, index) => index === i ? { ...item, code: e.target.value } : item))} /></label><label>扣分值<input aria-label={`分值规则${i + 1}分值`} value={row.points} onChange={e => setRules(old => old.map((item, index) => index === i ? { ...item, points: e.target.value } : item))} /></label>{rules.length > 1 ? <button type="button" onClick={() => setRules(old => old.filter((_, index) => index !== i))}>移除扣分标准 {i + 1}</button> : null}</fieldset>)}
      <button type="button" onClick={() => setRules(old => [...old, { code: "", points: "" }])}>增加扣分标准</button></> }]}
    summary={[{ label: "经营主体", value: ownerCompanyId }, { label: "扣分标准数量", value: rules.length }, { label: "生效条件", value: "保存不生效；实际经营主体总经理或合法授权人批准后，从生效日期所在月份起算绩效" }]} />;
}
