// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { expect, it, vi } from "vitest";
import type { AdminPageProps } from "../types";
import { RegisterReceiptLocation } from "./ReceiptLocation";

const REQUESTS = "/api/v1/inventory/warehouse-locations/requests";
const click = (name: RegExp) => fireEvent.click(screen.getByRole("button", { name }));
const code = (value: string) => fireEvent.change(screen.getByLabelText("新库位编号"), { target: { value } });
const posted = (post: ReturnType<typeof vi.fn>) => post.mock.calls as [string, Record<string, unknown>][];

function setup(post: ReturnType<typeof vi.fn>) {
  render(<RegisterReceiptLocation api={{ post } as unknown as AdminPageProps["api"]} sourceType="purchase" sourceId="pur_1"
    warehouse="wh_1" locations={[]} refresh={vi.fn()} />);
  click(/申请新库位/);
}

// 第 836 条（规矩 48「申请人自己撤回，审批人那边的单子一并撤掉」）。
it("提交后能撤回，撤回后同一编号按新的一次提交再申请", async () => {
  const post = vi.fn().mockImplementation((path: string) =>
    Promise.resolve({ status: path === REQUESTS ? "pending_review" : "withdrawn", reviewId: "review/1" }));
  setup(post);
  expect(screen.queryByRole("button", { name: /撤回申请/ })).toBeNull();
  code("A-09");
  click(/提交库位审批/);
  await waitFor(() => expect(screen.queryByRole("button", { name: /撤回申请/ })).not.toBeNull());

  // 发现填错，先改了编号，仍撤得回原来那张。
  code("A-19");
  expect(screen.getByRole("button", { name: /撤回申请/ }).textContent).toContain("A-09");
  click(/撤回申请/);
  await waitFor(() => expect(posted(post)).toHaveLength(2));
  expect(posted(post)[1]![0]).toBe(REQUESTS + "/review%2F1/withdraw");
  await waitFor(() => expect(screen.getByRole("status").textContent).toContain("申请已撤回"));
  expect(screen.queryByRole("button", { name: /撤回申请/ })).toBeNull();

  code("A-09");
  click(/提交库位审批/);
  await waitFor(() => expect(posted(post)).toHaveLength(3));
  expect(posted(post)[2]![1]).toMatchObject({ location_id: "A-09" });
  expect(posted(post)[2]![1].idempotency_key).not.toBe(posted(post)[0]![1].idempotency_key);
});

it("上级已先批了，撤回被拒时显示原因", async () => {
  const post = vi.fn().mockResolvedValueOnce({ status: "pending_review", reviewId: "r1" })
    .mockRejectedValueOnce(new Error("只有待审批的申请可以撤回"));
  setup(post);
  code("A-09");
  click(/提交库位审批/);
  await waitFor(() => expect(screen.queryByRole("button", { name: /撤回申请/ })).not.toBeNull());
  click(/撤回申请/);
  await waitFor(() => expect(screen.queryByRole("alert")?.textContent).toBe("只有待审批的申请可以撤回"));
});
