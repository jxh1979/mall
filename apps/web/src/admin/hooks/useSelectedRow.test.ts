import { renderHook } from "@testing-library/react";
import React from "react";
import { expect, it } from "vitest";

import { useSelectedRow } from "./useSelectedRow";

const ROWS = [{ id: "a" }, { id: "b" }];

it("默认选第一行还没落定时用户已点了别的行：保留用户选的，不冲回第一行", () => {
  const { result } = renderHook(() => {
    const state = useSelectedRow(ROWS);
    // 布局 effect 早于 useSelectedRow 的被动 effect，正好落在「列表已画出、默认选中未落定」之间。
    React.useLayoutEffect(() => state.setSelectedId("b"), []);
    return state;
  });
  expect(result.current.selectedId).toBe("b");
});

it("选中的行不在新列表里：落到第一行；列表空了就清掉", () => {
  const { result, rerender } = renderHook(({ rows }) => useSelectedRow(rows), { initialProps: { rows: ROWS } });
  expect(result.current.selectedId).toBe("a");
  rerender({ rows: [{ id: "c" }] });
  expect(result.current.selectedId).toBe("c");
  rerender({ rows: [] });
  expect(result.current.selectedId).toBe("");
});
