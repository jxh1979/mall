// 文件版本：V0.01
// 第 1102 条 1102-R3（BSM:1071「薪资发放日由后台配置（业务参数，按项目可配，须同时配置上下限），不得迟于次月 15 日」）：付账日面板能按综合体填发薪日。
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { expect, it, vi } from "vitest";
import { InternalPayDaysPanel } from "./InternalPayDaysPanel";
import type { AdminApiClient } from "../types";

const salary = { kind: "salary", projectId: "project-1", statementDay: 10, minStatementDay: 5, maxStatementDay: 15 };
function setup() {
  const get = vi.fn(async (url: string) => url.includes("business-date")
    ? { businessDate: url.includes("project_id=project-1") ? "2026-12-14" : "2026-12-15" }
    : [{ ...salary, id: "on", effectiveFrom: "2026-12-01", status: "approved" }, { ...salary, id: "past", effectiveFrom: "2026-12-13", status: "pending" }]);
  const post = vi.fn().mockResolvedValue({ id: "new" });
  render(<InternalPayDaysPanel api={{ get, post } as unknown as AdminApiClient} effectivePermissions={{ status: "ready", value: { wildcard: true, grants: [], denies: [] } }} />);
  return post;
}
const at = (id: string) => screen.getByTestId(`internal-pay-day-${id}`);
const fill = (id: string, value: string) => fireEvent.change(at(id), { target: { value } });

it("发薪日填综合体、几日、上下限和生效起始日；上限超过 15 先提示、不发请求", async () => {
  const post = setup();
  await waitFor(() => expect(Array.from((at("kind") as HTMLSelectElement).options).map((o) => o.textContent)).toContain("发薪日"));
  fill("kind", "salary");
  expect(screen.queryByTestId("internal-pay-day-route")).toBeNull();
  expect(screen.queryByTestId("internal-pay-day-slot")).toBeNull();
  fill("reason", "按综合体定发薪日");
  fireEvent.click(at("submit"));
  expect(at("error").textContent).toContain("综合体编号");
  fill("project", "project-1");
  fill("statement-day", "10"); fill("statement-min", "5"); fill("statement-max", "16"); fill("effective-from", "2026-12-20");
  fireEvent.click(at("submit"));
  expect(at("error").textContent).toContain("发薪日和上下限，范围为每月 1 至 15 日");
  expect(post).not.toHaveBeenCalled();
  await waitFor(() => expect(at("effective-from").getAttribute("min")).toBe("2026-12-14"));
  fill("statement-max", "15");
  fireEvent.click(at("submit"));
  await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/internal-pay-days/rules",
    { ...salary, effectiveFrom: "2026-12-20", reason: "按综合体定发薪日" }));
});

it("清单写明哪个综合体次月几日发薪；生效起始日已过的待审批发薪日只能驳回", async () => {
  setup();
  await waitFor(() => expect(screen.queryByTestId("internal-pay-day-rule-on")?.textContent).toContain("发薪日：次月 10 日（综合体 project-1，范围 5 至 15 日）"));
  await waitFor(() => expect(at("rule-past").textContent).toContain("生效起始日已过"));
  expect(at("approve-past")).toBeDisabled();
  expect(at("reject-past")).toBeEnabled();
  expect(screen.getByTestId("internal-pay-days-panel").textContent).toContain("发薪日按综合体填，不得晚于次月 15 日，遇休息日提前");
});
