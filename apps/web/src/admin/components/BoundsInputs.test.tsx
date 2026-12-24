// 文件版本：V0.01
import { describe, expect, it, vi } from "vitest";
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import React from "react";
import { BoundsInputs, boundsText, inBounds, inWholeBounds } from "./BoundsInputs";

// 第 1100 条 1100-R1（BSM:521「超出该区间的配置一律拒绝生效，未填写上下限的参数不得上线」；规矩 112）。
describe("BoundsInputs", () => {
  it("数值和上下限都填了、且在最小边界与上下限内才算过", () => {
    expect(inBounds("5", "0", "9")).toBe(true);
    expect(inBounds("0", "0", "0")).toBe(true);
    for (const [value, min, max] of [["5", "", "9"], ["5", "1", ""], ["", "1", "9"], ["5", "-1", "9"], ["5", "6", "9"], ["5", "1", "4"]] as const) {
      expect(inBounds(value, min, max), `${value} 在 ${min}～${max}`).toBe(false);
    }
    expect(inBounds("5", "0", "9", 1), "最小边界 1").toBe(false);
    expect(inBounds("-10", "-50", "0", null), "按金额加减不设最小边界").toBe(true);
  });

  it("整数参数不收小数；列表文字写成（下限～上限），没填过不写", () => {
    expect(inWholeBounds("30", "7", "90", 1)).toBe(true);
    for (const [value, min, max] of [["30.5", "7", "90"], ["30", "7.5", "90"], ["30", "7", ""], ["30", "0", "90"]] as const) {
      expect(inWholeBounds(value, min, max, 1), `${value} 在 ${min}～${max}`).toBe(false);
    }
    expect(boundsText(7, 90)).toBe("（7～90）");
    expect(boundsText(10000, 15500, 10000)).toBe("（1～1.55）");
    expect(boundsText(null, null)).toBe("");
  });

  it("下限、上限带参数名和单位，改哪个就报哪个的新值", async () => {
    const onChange = vi.fn();
    render(<BoundsInputs name="处理时限" unit="分钟" min="10" max="60" testId="policy-handle" onChange={onChange} />);
    await waitFor(() => expect(screen.queryByLabelText("处理时限下限（分钟）")).toBeInTheDocument());
    expect(screen.getByLabelText("处理时限下限（分钟）")).toHaveValue(10);
    expect(screen.getByLabelText("处理时限上限（分钟）")).toHaveValue(60);
    fireEvent.change(screen.getByTestId("policy-handle-min"), { target: { value: "20" } });
    fireEvent.change(screen.getByTestId("policy-handle-max"), { target: { value: "90" } });
    expect(onChange.mock.calls).toEqual([["20", "60"], ["10", "90"]]);
  });
});
