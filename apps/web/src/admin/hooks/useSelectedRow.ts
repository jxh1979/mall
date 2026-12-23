import React from "react";

export interface SelectedRowState<T> {
  selectedId: string;
  setSelectedId: (id: string) => void;
  selected: T | undefined;
}

/**
 * Keeps a single "selected row" id in sync with a list: when the list changes,
 * an out-of-range selection collapses to the first row, and an empty list clears
 * the selection. Mirrors the convergence effect previously duplicated verbatim
 * across many admin pages.
 */
export function useSelectedRow<T extends { id: string }>(rows: T[]): SelectedRowState<T> {
  const [selectedId, setSelectedId] = React.useState("");

  React.useEffect(() => {
    if (rows.length === 0) {
      setSelectedId("");
      return;
    }
    // 用函数式更新：列表刚画出来就点了别的行时，不把用户选的冲回第一行。
    setSelectedId((current) => (rows.some((row) => row.id === current) ? current : rows[0]!.id));
  }, [rows, selectedId]);

  const selected = rows.find((row) => row.id === selectedId) ?? rows[0];
  return { selectedId, setSelectedId, selected };
}
