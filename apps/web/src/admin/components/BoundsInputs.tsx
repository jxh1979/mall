// 文件版本：V0.01
import React from "react";

/** 第 1100 条 1100-R1（BSM:521；规矩 112）：数值和它的下限、上限都填了，且最小边界≤下限≤数值≤上限。floor 传 null 表示不设最小边界（按金额加减可以是负数）。 */
export const inBounds = (value: string, min: string, max: string, floor: number | null = 0) =>
  [value, min, max].every((item) => item.trim() !== "") && (floor === null || Number(min) >= floor) && Number(min) <= Number(value) && Number(value) <= Number(max);

/** 天、分钟、积分、成长值这类整数。 */
export const inWholeBounds = (value: string, min: string, max: string, floor = 0) =>
  [value, min, max].every((item) => /^\d+$/.test(item.trim())) && inBounds(value, min, max, floor);

/** 列表里跟在数值后面的「（下限～上限）」，没填过不写；scale 用于万分比换成倍数。 */
export const boundsText = (min?: number | null, max?: number | null, scale = 1) => (min == null || max == null ? "" : `（${min / scale}～${max / scale}）`);

/** 一对上下限输入框，放在 FormModal 里、紧跟它管的那个数值。 */
export function BoundsInputs({ name, unit, min, max, testId, onChange }: {
  /** 管的是哪个数值：同一张表单可能有两对。 */
  name: string;
  unit: string;
  min: string;
  max: string;
  /** 测试编号前缀，派生 -min、-max。 */
  testId: string;
  onChange: (min: string, max: string) => void;
}) {
  return (
    <>
      <label>{name}下限（{unit}）<input data-testid={`${testId}-min`} type="number" step="any" value={min} onChange={(event) => onChange(event.target.value, max)} /></label>
      <label>{name}上限（{unit}）<input data-testid={`${testId}-max`} type="number" step="any" value={max} onChange={(event) => onChange(min, event.target.value)} /></label>
    </>
  );
}
