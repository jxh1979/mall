// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { BarBillCheckoutPanel } from "./BarBillCheckoutPanel";
import { ApiError } from "../../shared/apiError";
import type { AdminApiClient, BarBillRow } from "../types";

// 第 745 条（BSM:1070 免单只有三种情形，重大责任事故、客人受伤、客人遭受严重骚扰须经店长、夜班值班经理与娱乐平台公司负责人三方批准；
// BSM:1634「人工只在异常、退款、免单……时填写原因、照片、视频或复核意见」）：结账处办理事故免单。
const PATH = "/api/v1/bar/bills/b1/adjustments";

function setup(bill: Partial<BarBillRow> = {}, post = vi.fn().mockResolvedValue({ id: "adj-1", billId: "b1", adjustmentType: "waiver" })) {
  vi.spyOn(window, "confirm").mockReturnValue(true);
  const props = {
    api: { get: vi.fn().mockResolvedValue([]), post, postForm: vi.fn().mockResolvedValue({ id: "att-1" }) } as unknown as AdminApiClient,
    effectivePermissions: { status: "ready" as const, value: { grants: ["bar.bill.adjust"], denies: [], wildcard: false } },
    setActionResult: vi.fn(), setGlobalError: vi.fn(), onChanged: vi.fn().mockResolvedValue(undefined), orders: [],
    bill: { id: "b1", billNo: "BN-b1", status: "partial_paid", payableAmountCent: 110000, paidAmountCent: 55000, minSpendGapCent: 0, ...bill } as BarBillRow,
  };
  render(<BarBillCheckoutPanel {...props} />);
  return post;
}

const button = () => screen.queryByTestId("bar-bill-waiver") as HTMLButtonElement | null;
async function shown() { await waitFor(() => expect(button()).not.toBeNull()); }
async function usable() { await waitFor(() => expect(button()?.disabled).toBe(false)); }
function fill(label: string, value: string) { fireEvent.change(screen.getByLabelText(label), { target: { value } }); }

afterEach(() => vi.restoreAllMocks());

describe("BarBillCheckoutPanel 事故免单", () => {
  it("只有三种情形，金额是还没付的那部分、不能改", async () => {
    setup();
    await shown();
    expect(Array.from((screen.getByLabelText("免单情形") as HTMLSelectElement).options).map((option) => [option.value, option.text])).toEqual([
      ["", "请选择"], ["major_accident", "重大责任事故"], ["guest_injury", "客人在店内受伤"], ["severe_harassment", "客人遭受严重骚扰"]]);
    expect(screen.getByTestId("bar-bill-waiver-amount").textContent).toContain("¥550.00");
    expect(screen.queryByLabelText("免单金额")).toBeNull();
  });

  it("没选情形或没填原因不发请求；填齐后按整笔未付金额提交，附上传过的照片，办成后清空并提示去关单", async () => {
    const post = setup();
    await shown();
    fireEvent.click(button()!);
    await waitFor(() => expect(screen.queryByTestId("bar-bill-checkout-error")?.textContent ?? "").toContain("请选择免单情形"));
    fill("免单情形", "guest_injury");
    fireEvent.click(button()!);
    await waitFor(() => expect(screen.queryByTestId("bar-bill-checkout-error")?.textContent ?? "").toContain("请填写免单原因"));
    expect(post).not.toHaveBeenCalled();

    fill("免单原因", "客人在包厢里滑倒受伤");
    fireEvent.change(screen.getByLabelText("免单照片视频"), { target: { files: [new File(["x"], "现场.jpg", { type: "image/jpeg" })] } });
    await waitFor(() => expect(screen.queryByText("现场.jpg")).not.toBeNull());
    await usable();
    fireEvent.click(button()!);
    await waitFor(() => expect(post).toHaveBeenCalledWith(PATH, expect.objectContaining({ adjustmentType: "waiver", circumstance: "guest_injury",
      amountCent: 55000, reason: "客人在包厢里滑倒受伤", evidenceAttachmentIds: ["att-1"] })));
    await waitFor(() => expect(screen.queryByTestId("bar-bill-checkout-note")?.textContent ?? "").toContain("已免单，请到办理账单里点结账关单"));
    expect((screen.getByLabelText("免单原因") as HTMLInputElement).value).toBe("");
  });

  it("送审后表单不清、提示谁来批并带复核单号；原样再点一次还是同一个编号", async () => {
    const post = setup({}, vi.fn().mockRejectedValue(new ApiError("操作已被拦截，等待主管复核，复核单号：review_7",
      { detail: {} as never, code: "STATE_CONFLICT", detailCode: "ADMISSION_BLOCKED" })));
    await shown();
    fill("免单情形", "major_accident");
    fill("免单原因", "包厢吊顶脱落");
    fireEvent.click(button()!);
    await waitFor(() => expect(screen.queryByTestId("bar-bill-checkout-note")?.textContent ?? "").toContain("店长、夜班值班经理、娱乐平台公司负责人依次批准后，请原样再点一次"));
    expect(screen.getByTestId("bar-bill-checkout-error").textContent).toContain("review_7");
    expect((screen.getByLabelText("免单原因") as HTMLInputElement).value).toBe("包厢吊顶脱落");

    await usable();
    fireEvent.click(button()!);
    await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
    expect(post.mock.calls[1]![1].idempotencyKey).toBe(post.mock.calls[0]![1].idempotencyKey);
  });

  it("已结清的账单不能点", async () => {
    setup({ status: "paid", paidAmountCent: 110000 });
    await shown();
    expect(button()!.disabled).toBe(true);
  });

  it("低消还差钱时不能点，按钮上说明先补足", async () => {
    setup({ status: "unpaid", paidAmountCent: 0, minSpendGapCent: 20000 });
    await shown();
    expect(button()!.disabled).toBe(true);
    expect(button()!.title).toContain("请先补足最低消费再免单");
  });
});
