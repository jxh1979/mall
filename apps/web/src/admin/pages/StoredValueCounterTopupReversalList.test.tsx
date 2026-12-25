// 文件版本：V0.03
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { StoredValueCounterTopupReversalList } from "./StoredValueCounterTopupReversalList";
import { AdminApi } from "../client/adminClient";

// 第十八批 CT 段第 424 条（第十八批裁决 105 A4，操作员选「主管批准撤销该笔」：「办理人填理由、本店主管（直接上级）批准后撤销该笔：本金与赠送金一并扣回，
// 钱当面退还，留痕；这笔钱已经用掉的不能撤，只能走退卡。」；规矩 36、规矩 48）：开卡区下方「我最近办理的柜台充值」，对本人办理的某笔申请撤销或撤回待审申请。
// 假响应走真实客户端（文本体、蛇形键）。
const MINE = "/api/v1/loyalty/stored-value/counter-topups/mine";
const base = { account_id: "svacc_g", customer_id: "cus_1", card_scope: "general", project_id: "prj_a", project_name: "长沙综合体", merchant_id: null,
  masked_phone: "139****1234", principal_cent: 10000, bonus_cent: 1000, payment_method: "cash", pos_transaction_no: null,
  created_at: "2026-12-08T02:00:00Z", reversible: true, reversal_request_id: null, reversal_request_status: null, reject_comment: null };
const rows = [
  { ...base, txn_id: "t1" },
  { ...base, txn_id: "t6", reversible: false, counter_topup_blocked_reason: "商户老板错充请走正常退卡流程。" },
  { ...base, txn_id: "t2", account_id: "svacc_m", card_scope: "merchant", project_id: null, project_name: null, merchant_id: "mch_1",
    payment_method: "pos", pos_transaction_no: "POS-9", reversible: false },
  { ...base, txn_id: "t3", reversal_request_id: "svctr_3", reversal_request_status: "pending_approval" },
  { ...base, txn_id: "t4", reversal_request_id: "svctr_4", reversal_request_status: "rejected", reject_comment: "金额无误" },
  { ...base, txn_id: "t5", reversal_request_id: "svctr_5", reversal_request_status: "approved" },
];

type Call = { url: string; method: string; body: Record<string, unknown> | null };

function setup(requestStatus = "pending_approval") {
  const calls: Call[] = [];
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    calls.push({ url, method: init?.method ?? "GET", body: init?.body ? JSON.parse(String(init.body)) as Record<string, unknown> : null });
    const data = url.endsWith(MINE) ? { items: rows }
      : { id: "svctr_new", txn_id: "t1", account_id: "svacc_g", principal_cent: 10000, bonus_cent: 1000, reason: "金额录错",
        status: url.endsWith("/withdraw") ? "withdrawn" : requestStatus, requested_by: "u1", created_at: "2026-12-08T03:00:00Z" };
    return new Response(JSON.stringify({ success: true, code: "OK", data }));
  }));
  const setGlobalError = vi.fn();
  const reportViewedObjects = vi.fn();
  render(<StoredValueCounterTopupReversalList api={new AdminApi("test")} setActionResult={vi.fn()} setGlobalError={setGlobalError}
    reportViewedObjects={reportViewedObjects} reloadKey={0}
    effectivePermissions={{ status: "ready", value: { grants: ["customer.stored_value.topup"], denies: [], wildcard: false } }} />);
  return { calls, setGlobalError, reportViewedObjects };
}

const rowText = (txnId: string) => screen.queryByTestId(`stored-value-counter-topup-row-${txnId}`)?.textContent ?? "";
const reverseButton = (txnId: string) => screen.queryByTestId(`stored-value-counter-topup-reverse-${txnId}`) as HTMLButtonElement | null;
const mineCalls = (calls: Call[]) => calls.filter((c) => c.url.endsWith(MINE));

describe("储值开卡与退卡页 · 我最近办理的柜台充值", () => {
  afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); });

  it("列出本人办理的柜台充值：时间、掩码手机号、卡、本金赠送金、收款方式、POS 流水号与撤销申请状态都是中文", async () => {
    const { calls } = setup();
    await waitFor(() => expect(screen.queryByTestId("stored-value-counter-topup-reversals")?.textContent ?? "").toContain("我最近办理的柜台充值"));
    await waitFor(() => expect(rowText("t1")).toContain("综合体通用卡（长沙综合体）"));
    for (const text of ["2026年12月8日 10:00", "139****1234", "100.00", "10.00", "现金"]) expect(rowText("t1")).toContain(text);
    for (const text of ["商户卡", "POS 刷卡", "POS-9"]) expect(rowText("t2")).toContain(text);
    expect(rowText("t3")).toContain("待审批");
    expect(rowText("t4")).toContain("已驳回，驳回意见：金额无误");
    expect(rowText("t5")).toContain("已撤销或已更正");
    expect(mineCalls(calls)[0]?.method).toBe("GET");
  });

  it("申请撤销：理由必填，填后提交到该笔的撤销申请，提示待直接上级审批并重读列表", async () => {
    const { calls } = setup();
    await waitFor(() => expect(reverseButton("t1")?.disabled).toBe(false));
    fireEvent.click(reverseButton("t1")!);
    await waitFor(() => expect(screen.queryByTestId("stored-value-counter-topup-reversal-form")).not.toBeNull());
    fireEvent.click(screen.getByTestId("stored-value-counter-topup-reversal-submit"));
    await waitFor(() => expect(screen.queryByTestId("stored-value-counter-topup-reversal-form-error")?.textContent).toBe("请填写撤销理由"));
    expect(calls.some((c) => c.method === "POST")).toBe(false);
    fireEvent.change(screen.getByLabelText("撤销理由"), { target: { value: "金额录错" } });
    fireEvent.click(screen.getByTestId("stored-value-counter-topup-reversal-submit"));
    await waitFor(() => expect(screen.queryByTestId("stored-value-counter-topup-reversal-outcome")?.textContent).toBe("已提交，待直接上级审批"));
    const post = calls.find((c) => c.method === "POST")!;
    expect(post.url.endsWith("/api/v1/loyalty/stored-value/counter-topups/t1/reversal-requests")).toBe(true);
    expect(post.body).toMatchObject({ reason: "金额录错" });
    expect(typeof post.body?.idempotency_key).toBe("string");
    expect(screen.queryByTestId("stored-value-counter-topup-reversal-form")).toBeNull();
    await waitFor(() => expect(mineCalls(calls)).toHaveLength(2));
  });

  it("最高权限本人提交当场执行，提示已撤销", async () => {
    setup("approved");
    await waitFor(() => expect(reverseButton("t1")?.disabled).toBe(false));
    fireEvent.click(reverseButton("t1")!);
    await waitFor(() => expect(screen.queryByLabelText("撤销理由")).not.toBeNull());
    fireEvent.change(screen.getByLabelText("撤销理由"), { target: { value: "金额录错" } });
    fireEvent.click(screen.getByTestId("stored-value-counter-topup-reversal-submit"));
    await waitFor(() => expect(screen.queryByTestId("stored-value-counter-topup-reversal-outcome")?.textContent).toBe("已撤销"));
  });

  it("老板可以核对原交易，不能撤销，显示真实退卡提示", async () => {
    setup();
    await waitFor(() => expect(rowText("t6")).toContain("商户老板错充请走正常退卡流程。"));
    expect(reverseButton("t6")?.disabled).toBe(true);
  });

  it("这笔钱已经用掉的不能申请撤销：按钮变灰并写明只能走退卡", async () => {
    setup();
    await waitFor(() => expect(reverseButton("t2")?.disabled).toBe(true));
    expect(rowText("t2")).toContain("这笔钱已经用掉，只能走退卡");
  });

  it("已驳回的可再次申请，已撤销的没有申请入口", async () => {
    setup();
    await waitFor(() => expect(reverseButton("t4")?.disabled).toBe(false));
    expect(reverseButton("t5")).toBeNull();
    expect(reverseButton("t3")).toBeNull();
  });

  it("待审批的可撤回申请：确认后发撤回并重读列表", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const { calls } = setup();
    await waitFor(() => expect(screen.queryByTestId("stored-value-counter-topup-withdraw-t3")).not.toBeNull());
    fireEvent.click(screen.getByTestId("stored-value-counter-topup-withdraw-t3"));
    await waitFor(() => expect(calls.some((c) => c.method === "POST")).toBe(true));
    const post = calls.find((c) => c.method === "POST")!;
    expect(post.url.endsWith("/api/v1/loyalty/stored-value/counter-topup-reversal-requests/svctr_3/withdraw")).toBe(true);
    expect(typeof post.body?.idempotency_key).toBe("string");
    await waitFor(() => expect(mineCalls(calls)).toHaveLength(2));
  });

  it("敏感页登记本次看到的卡", async () => {
    const { reportViewedObjects } = setup();
    await waitFor(() => expect(reportViewedObjects).toHaveBeenCalledWith("customer_stored_value", expect.arrayContaining([
      { id: "svacc_g", customerId: "cus_1", merchantId: null }, { id: "svacc_m", customerId: "cus_1", merchantId: "mch_1" }])));
  });
});
