// 文件版本：V0.01
import React from "react";
import type { GovernanceProjectRow } from "../types";

// 第 1122 条 1122-R2（BSM:1070「最高折扣额度设下限……（安全阈值，按项目可配，调整须最高权限审批并留痕，出厂默认八折，须同时配置上下限）」
// 「最高折扣额度可按岗位分档配置」「现场打折必须选择原因分类」）：结算配置中心「现场打折」的填写项。

/** 能当场给折的六类岗位，键同后端 BarDiscountRules.POSITIONS（客户端转蛇形）。 */
const POSITIONS = [
  ["storeManager", "店长"],
  ["owner", "主理人"],
  ["marketingHead", "营销负责人"],
  ["nightDutyManager", "夜班值班经理"],
  ["entertainmentCompanyHead", "娱乐平台公司负责人"],
  ["projectHeadOrAbove", "项目负责人及更高层级"],
] as const;
type Positions<T> = Record<(typeof POSITIONS)[number][0], T>;

/** 在用的一份规则（最低付几成的万分比）；综合体为空的是出厂那一份，没有上下限。 */
export type BarDiscountRule = {
  projectId?: string | null; projectName?: string | null; floorBps: number; minFloorBps?: number | null; maxFloorBps?: number | null;
  positionFloors: Positions<number>; reasonCategories: string[];
};
/** 表单里一律填几折（8＝八折，10＝不打折）。 */
export type DiscountForm = { floor: string; min: string; max: string; positions: Positions<string>; reasons: string[] };

const toBps = (folds: string) => (folds.trim() === "" ? Number.NaN : Math.round(Number(folds) * 1000));
const toFolds = (bps?: number | null) => (bps == null ? "" : String(bps / 1000));

/** 这个综合体在用的那份带进表单，没有就带出厂的。 */
export function discountForm(rules: BarDiscountRule[], projectId: string): DiscountForm {
  const rule = rules.find((one) => one.projectId === projectId) ?? rules.find((one) => !one.projectId);
  return {
    floor: toFolds(rule?.floorBps), min: toFolds(rule?.minFloorBps), max: toFolds(rule?.maxFloorBps),
    positions: Object.fromEntries(POSITIONS.map(([key]) => [key, toFolds(rule?.positionFloors[key])])) as Positions<string>,
    reasons: rule?.reasonCategories ?? [],
  };
}

export function discountError(form: DiscountForm): string | null {
  const { floorBps: floor, minFloorBps: min, maxFloorBps: max, positionFloors, reasonCategories: reasons } = discountBody(form);
  // 没填或填错的是 NaN，跟谁比都不成立。
  if (!(1 <= min && min <= floor && max <= 10000 && Object.values(positionFloors).every((bps) => floor <= bps && bps <= max))) {
    return "折扣下限、能填的最低与最高、六个岗位的最低折都要填（填几折，如 8、8.5，10＝不打折），且 能填的最低 ≤ 折扣下限 ≤ 各岗位最低折 ≤ 能填的最高 ≤ 10。";
  }
  return reasons.length === 0 || reasons.includes("") || new Set(reasons).size < reasons.length ? "原因分类至少填一项，不能留空或重复。" : null;
}

export function discountBody(form: DiscountForm) {
  return {
    floorBps: toBps(form.floor), minFloorBps: toBps(form.min), maxFloorBps: toBps(form.max),
    positionFloors: Object.fromEntries(POSITIONS.map(([key]) => [key, toBps(form.positions[key])])),
    reasonCategories: form.reasons.map((reason) => reason.trim()),
  };
}

const positionsText = (form: DiscountForm) => POSITIONS.map(([key, name]) => `${name} ${form.positions[key]} 折`).join("、");

export function discountSummary(form: DiscountForm) {
  return [
    { label: "折扣下限", value: `最低 ${form.floor} 折（能填 ${form.min}～${form.max} 折）` },
    { label: "各岗位最低折", value: positionsText(form) },
    { label: "原因分类", value: form.reasons.join("、") },
  ];
}

/** 在用的各份规则，一个综合体一行。 */
export function BarDiscountRuleList({ rules }: { rules: BarDiscountRule[] }) {
  return (
    <>
      {rules.map((rule) => {
        const form = discountForm([rule], rule.projectId ?? "");
        return (
          <div key={rule.projectId ?? ""} data-testid={`settlement-config-bar-discount-rule-${rule.projectId ?? "default"}`}>
            {rule.projectId ? rule.projectName : "出厂（没配过的综合体照它）"}：最低 {form.floor} 折
            {form.min ? `（能填 ${form.min}～${form.max} 折）` : ""}；{positionsText(form)}；原因分类 {form.reasons.join("、")}
          </div>
        );
      })}
    </>
  );
}

export function BarDiscountRuleFields({ rules, projects, projectId, form, onChange }: {
  rules: BarDiscountRule[]; projects: GovernanceProjectRow[]; projectId: string; form: DiscountForm;
  onChange: (projectId: string, form: DiscountForm) => void;
}) {
  const pick = (event: React.ChangeEvent<HTMLInputElement | HTMLSelectElement>) => onChange(event.target.value, discountForm(rules, event.target.value));
  const patch = (next: Partial<DiscountForm>) => onChange(projectId, { ...form, ...next });
  const folds = (label: string, name: string, value: string, change: (value: string) => void) => (
    <label key={name}>{label}（折）
      <input data-testid={`settlement-config-field-${name}`} type="number" min={0} max={10} step="any" value={value} onChange={(event) => change(event.target.value)} />
    </label>
  );
  return (
    <>
      <label>综合体{projects.length ? (
        <select data-testid="settlement-config-field-projectId" value={projectId} onChange={pick}>
          <option value="">请选择综合体</option>
          {projects.map((project) => <option key={project.id} value={project.id}>{project.name ?? project.id}</option>)}
        </select>
      ) : <input data-testid="settlement-config-field-projectId" value={projectId} onChange={pick} placeholder="综合体编号" />}</label>
      {folds("折扣下限：客人最低付几折，八折填 8", "discountFloor", form.floor, (floor) => patch({ floor }))}
      {folds("能填的最低", "discountMin", form.min, (min) => patch({ min }))}
      {folds("能填的最高", "discountMax", form.max, (max) => patch({ max }))}
      {POSITIONS.map(([key, name]) => folds(`${name}最低能打到`, `discount-${key}`, form.positions[key],
        (value) => patch({ positions: { ...form.positions, [key]: value } })))}
      {form.reasons.map((reason, index) => (
        <label key={index}>原因分类 {index + 1}
          <input data-testid={`settlement-config-field-discountReason-${index}`} value={reason}
            onChange={(event) => patch({ reasons: form.reasons.map((one, at) => (at === index ? event.target.value : one)) })} />
          <button type="button" data-testid={`settlement-config-discount-reason-remove-${index}`}
            onClick={() => patch({ reasons: form.reasons.filter((_, at) => at !== index) })}>删除</button>
        </label>
      ))}
      <button type="button" data-testid="settlement-config-discount-reason-add" onClick={() => patch({ reasons: [...form.reasons, ""] })}>添加原因分类</button>
    </>
  );
}
