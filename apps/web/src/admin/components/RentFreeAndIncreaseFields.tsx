// 文件版本：V0.01
import React from "react";
import { CnDatePicker } from "./CnDatePicker";
import { cnDate } from "./RowDetailDrawer";

// 第十八批 DV 段第 485 条 485-R1（BSM:1348「合同约定的租金递增幅度、免租期……均须录入系统供系统自动计算账目之用，系统只据以计算、不对约定本身
// 作判断」；规矩 67「合同免租期按起止日期录，免租期覆盖的那几天当月租金按天折算」；JDV-24、JDV-25、JDV-49）：合同起草向导与草稿编辑共用的
// 免租期（起止两个日期，可清空）与租金递增（不递增／按比例／按定额，周期缺省 12 个月）输入，以及合同明细、商户「我的合同」共用的显示文字。

export type RentFreeIncreaseForm = { rentFreeStart: string; rentFreeEnd: string; increaseMode: string; increaseValue: string; increaseEveryMonths: string };
export const NO_RENT_FREE_INCREASE: RentFreeIncreaseForm = { rentFreeStart: "", rentFreeEnd: "", increaseMode: "", increaseValue: "", increaseEveryMonths: "12" };
// 后端 rent_terms 的这几个键（客户端 unwrap 已 camel 化）：increase.value 按比例为小数比例、按定额为分/次。
type Increase = { mode?: string; value?: number; everyMonths?: number };
export type RentFreeIncreaseTerms = { rentFreeStart?: string | null; rentFreeEnd?: string | null; increase?: Increase | null };

const RATIO_HINT = "在上一期基础上滚算；以首期为基数的请折成按定额填。";
const AMOUNT_HINT = "填月租总额每次增加的元数；每平米计租的按单价增加额×计租面积折算后填。";
const percent = (ratio: number) => Number((ratio * 100).toFixed(4));

/**
 * 表单 → rent_terms 键（驼峰，发出时客户端转蛇形）。没填的不带键；草稿编辑传原条款 had：原来约定过、现在清空或改为不递增的发 null，
 * 后端删键回到「未约定」（同 440 装修截止日清空的做法）。
 */
export function rentFreeIncreaseTerms(f: RentFreeIncreaseForm, had?: RentFreeIncreaseTerms | null): RentFreeIncreaseTerms {
  const out: RentFreeIncreaseTerms = {};
  const n = Number(f.increaseValue);
  const every = Math.round(Number(f.increaseEveryMonths));
  const increase = (f.increaseMode === "ratio" || f.increaseMode === "amount") && Number.isFinite(n) && n > 0
    ? { mode: f.increaseMode, value: f.increaseMode === "ratio" ? n / 100 : Math.round(n * 100), ...(every > 0 ? { everyMonths: every } : {}) }
    : null;
  if (f.rentFreeStart || had?.rentFreeStart) out.rentFreeStart = f.rentFreeStart || null;
  if (f.rentFreeEnd || had?.rentFreeEnd) out.rentFreeEnd = f.rentFreeEnd || null;
  if (increase || had?.increase) out.increase = increase;
  return out;
}

/** 合同已有条款 → 表单（草稿编辑回填：按比例显示百分数，按定额显示元）。 */
export function rentFreeIncreaseForm(rt?: RentFreeIncreaseTerms | null): RentFreeIncreaseForm {
  const inc = rt?.increase;
  const mode = inc?.mode === "ratio" || inc?.mode === "amount" ? inc.mode : "";
  const value = inc?.value == null || !mode ? "" : String(mode === "ratio" ? percent(inc.value) : inc.value / 100);
  return { rentFreeStart: rt?.rentFreeStart ?? "", rentFreeEnd: rt?.rentFreeEnd ?? "", increaseMode: mode, increaseValue: value,
    increaseEveryMonths: String(inc?.everyMonths || 12) };
}

export function rentFreeText(rt?: RentFreeIncreaseTerms | null): string {
  return rt?.rentFreeStart && rt?.rentFreeEnd ? `${cnDate(rt.rentFreeStart)} 至 ${cnDate(rt.rentFreeEnd)}` : "未约定";
}

export function increaseText(rt?: RentFreeIncreaseTerms | null): string {
  const inc = rt?.increase;
  const every = `每 ${inc?.everyMonths || 12} 个月 +`;
  if (inc?.mode === "ratio") return `${every}${percent(inc.value ?? 0)}%`;
  if (inc?.mode === "amount") return `${every}${((inc.value ?? 0) / 100).toFixed(2)} 元`;
  return "未约定";
}

export function RentFreeAndIncreaseFields({ value, onChange, labelPrefix = "" }: {
  value: RentFreeIncreaseForm; onChange: (next: RentFreeIncreaseForm) => void; labelPrefix?: string;
}) {
  const set = (patch: Partial<RentFreeIncreaseForm>) => onChange({ ...value, ...patch });
  const ratio = value.increaseMode === "ratio";
  const valueLabel = ratio ? "递增比例（%）" : "递增金额（元/次）";
  return (
    <>
      <label>免租起日<CnDatePicker aria-label={`${labelPrefix}免租起日`} value={value.rentFreeStart} onChange={(v) => set({ rentFreeStart: v })} /></label>
      <label>免租止日<CnDatePicker aria-label={`${labelPrefix}免租止日`} value={value.rentFreeEnd} onChange={(v) => set({ rentFreeEnd: v })} /></label>
      <button type="button" aria-label={`${labelPrefix}清空免租期`} onClick={() => set({ rentFreeStart: "", rentFreeEnd: "" })}>清空</button>
      <label>租金递增<select aria-label={`${labelPrefix}租金递增方式`} value={value.increaseMode} onChange={(e) => set({ increaseMode: e.target.value })}>
        <option value="">不递增</option>
        <option value="ratio">按比例</option>
        <option value="amount">按定额</option>
      </select></label>
      {value.increaseMode ? (
        <>
          <label>{valueLabel}<input aria-label={`${labelPrefix}${valueLabel}`} type="number" min="0" value={value.increaseValue}
            onChange={(e) => set({ increaseValue: e.target.value })} /></label>
          <label>每几个月递增一次<input aria-label={`${labelPrefix}每几个月递增一次`} type="number" min="1" value={value.increaseEveryMonths}
            onChange={(e) => set({ increaseEveryMonths: e.target.value })} /></label>
          <small style={{ color: "var(--adm-text-3)" }}>{ratio ? RATIO_HINT : AMOUNT_HINT}</small>
        </>
      ) : null}
    </>
  );
}
