// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { StoredValueCounterTopupCorrectionList } from "./StoredValueCounterTopupCorrectionList";
import { AdminApi } from "../client/adminClient";

// 第 1184 条（BSM:833「录错手机号、该笔充值从未使用，而原办理人已离职、停岗等无法办理的，由原办理人的直接上级凭原收款凭据发起，经再上一级批准、财务复核后，
// 把该笔充值的本金与赠送金改到正确的充值人名下，不退钱」；规矩 40、48）：开卡区下方「下属办错手机号的充值更正」。假响应走真实客户端（文本体、蛇形键）。
const LIST = "/api/v1/loyalty/stored-value/counter-topup-corrections/candidates";
const UPLOAD = "/api/v1/evidence/attachments/upload";
const base = { account_id: "svacc_g", customer_id: "cus_1", card_scope: "general", project_id: "prj_a", project_name: "长沙综合体", merchant_id: null,
  masked_phone: "139****1234", principal_cent: 100000, bonus_cent: 10000, payment_method: "pos", pos_transaction_no: "POS-9",
  created_at: "2026-12-08T02:00:00Z", cashier_name: "服务台甲（desk01）", correctable: true, correct_blocked_reason: null, reversal_request_id: null,
  reversal_request_status: null, reject_comment: null, mine: false };
const USED = "这笔钱已经用掉，只能走退卡";
const PENDING = "这笔柜台充值已有待审批的撤销或更正申请";
const allRows = [
  { ...base, txn_id: "t1" },
  { ...base, txn_id: "t2", account_id: "svacc_m", card_scope: "merchant", project_id: null, project_name: null, merchant_id: "mch_1",
    correctable: false, correct_blocked_reason: USED },
  { ...base, txn_id: "t3", correctable: false, correct_blocked_reason: PENDING, reversal_request_id: "svctr_3", reversal_request_status: "pending_approval", mine: true },
  { ...base, txn_id: "t4", correctable: false, correct_blocked_reason: PENDING, reversal_request_id: "svctr_4", reversal_request_status: "pending_approval" },
  { ...base, txn_id: "t5", reversal_request_id: "svctr_5", reversal_request_status: "rejected", reject_comment: "凭据看不清", mine: true },
];

type Call = { url: string; method: string; body: unknown };

function setup({ rows = allRows as unknown[], master = false, status = "pending_approval" } = {}) {
  const calls: Call[] = [];
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    calls.push({ url, method: init?.method ?? "GET", body: typeof init?.body === "string" ? JSON.parse(init.body) : init?.body });
    const data = url.includes(LIST) ? { items: url.includes("from=") ? [] : rows }
      : url.endsWith(UPLOAD) ? { id: "att_1" }
        : { id: "svctr_new", txn_id: "t1", status: url.endsWith("/withdraw") ? "withdrawn" : status };
    return new Response(JSON.stringify({ success: true, code: "OK", data }));
  }));
  const reportViewedObjects = vi.fn();
  render(<StoredValueCounterTopupCorrectionList api={new AdminApi("test")} setActionResult={vi.fn()} setGlobalError={vi.fn()} master={master}
    reportViewedObjects={reportViewedObjects} reloadKey={0}
    effectivePermissions={{ status: "ready", value: { grants: ["customer.stored_value.topup"], denies: [], wildcard: false } }} />);
  return { calls, reportViewedObjects };
}

const block = () => screen.queryByTestId("stored-value-counter-topup-corrections");
const rowText = (txnId: string) => screen.queryByTestId(`stored-value-counter-topup-correction-row-${txnId}`)?.textContent ?? "";
const startButton = (txnId: string) => screen.queryByTestId(`stored-value-counter-topup-correct-${txnId}`) as HTMLButtonElement | null;
const submitButton = () => screen.queryByTestId("stored-value-counter-topup-correction-submit") as HTMLButtonElement | null;
const formError = () => screen.queryByTestId("stored-value-counter-topup-correction-error")?.textContent;
const posts = (calls: Call[]) => calls.filter((c) => c.method === "POST" && !c.url.endsWith(UPLOAD));

async function openForm() {
  await waitFor(() => expect(startButton("t1")?.disabled).toBe(false));
  fireEvent.click(startButton("t1")!);
  await waitFor(() => expect(submitButton()).not.toBeNull());
}

async function fillAndUpload() {
  fireEvent.change(screen.getByLabelText("正确手机号"), { target: { value: "13800005678" } });
  fireEvent.change(screen.getByLabelText("更正理由"), { target: { value: "收银录错一位" } });
  fireEvent.change(screen.getByLabelText("原收款凭据图片"), { target: { files: [new File(["x"], "小票.png", { type: "image/png" })] } });
  await waitFor(() => expect(screen.queryByText("小票.png（已上传）")).not.toBeNull());
}

describe("储值开卡与退卡页 · 下属办错手机号的充值更正", () => {
  afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); });

  it("有可更正的充值才显示这一块：列出时间、掩码手机号、卡、金额、收款方式、原办理人与申请状态", async () => {
    const { reportViewedObjects } = setup();
    await waitFor(() => expect(block()?.textContent ?? "").toContain("下属办错手机号的充值更正"));
    await waitFor(() => expect(rowText("t1")).toContain("综合体通用卡（长沙综合体）"));
    for (const text of ["2026年12月8日 10:00", "139****1234", "1000.00", "100.00", "POS 刷卡", "POS-9", "服务台甲（desk01）"]) expect(rowText("t1")).toContain(text);
    expect(rowText("t2")).toContain("商户卡");
    expect(rowText("t5")).toContain("已驳回，驳回意见：凭据看不清");
    expect(startButton("t5")).not.toBeNull();
    await waitFor(() => expect(reportViewedObjects).toHaveBeenCalledWith("customer_stored_value", expect.arrayContaining([
      { id: "svacc_g", customerId: "cus_1", merchantId: null }, { id: "svacc_m", customerId: "cus_1", merchantId: "mch_1" }])));
  });

  it("没有这样的充值时整块不显示", async () => {
    const { calls } = setup({ rows: [] });
    await waitFor(() => expect(calls.some((c) => c.url.endsWith(LIST))).toBe(true));
    expect(block()).toBeNull();
  });

  it("缺手机号、理由、凭据、财务复核人都提交不了；填齐后确认写明不退钱，按契约字段提交并重读列表", async () => {
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    const { calls } = setup();
    await openForm();
    fireEvent.click(submitButton()!);
    await waitFor(() => expect(formError()).toBe("请填写正确手机号"));
    fireEvent.change(screen.getByLabelText("正确手机号"), { target: { value: "13800005678" } });
    fireEvent.click(submitButton()!);
    await waitFor(() => expect(formError()).toBe("请填写更正理由"));
    fireEvent.change(screen.getByLabelText("更正理由"), { target: { value: "收银录错一位" } });
    fireEvent.click(submitButton()!);
    await waitFor(() => expect(formError()).toBe("请上传原收款凭据图片"));
    await fillAndUpload();
    fireEvent.click(submitButton()!);
    await waitFor(() => expect(formError()).toBe("请填写财务复核人账号"));
    expect(confirm).not.toHaveBeenCalled();
    expect(posts(calls)).toHaveLength(0);

    fireEvent.change(screen.getByLabelText("财务复核人账号"), { target: { value: " usr_cw " } });
    fireEvent.click(submitButton()!);
    await waitFor(() => expect(screen.queryByTestId("stored-value-counter-topup-correction-outcome")?.textContent).toBe("已提交，待上一级批准和财务复核"));
    expect(confirm.mock.calls[0]?.[0]).toContain("不退钱，这笔本金和赠送金会从原号码转到新号码");
    const form = calls.find((c) => c.url.endsWith(UPLOAD))!.body as FormData;
    expect(form.get("business_type")).toBe("stored_value_counter_topup_correction");
    const post = posts(calls)[0]!;
    expect(post.url.endsWith("/api/v1/loyalty/stored-value/counter-topups/t1/correction-requests")).toBe(true);
    expect(post.body).toMatchObject({ correct_phone: "13800005678", reason: "收银录错一位", evidence_attachment_ids: ["att_1"], finance_reviewer_id: "usr_cw" });
    expect(typeof (post.body as Record<string, unknown>).idempotency_key).toBe("string");
    expect(submitButton()).toBeNull();
    await waitFor(() => expect(calls.filter((c) => c.url.endsWith(LIST))).toHaveLength(2));
  });

  it("最高权限不填财务复核人，提交当场更正", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const { calls } = setup({ master: true, status: "approved" });
    await openForm();
    expect(screen.queryByLabelText("财务复核人账号")).toBeNull();
    await fillAndUpload();
    fireEvent.click(submitButton()!);
    await waitFor(() => expect(screen.queryByTestId("stored-value-counter-topup-correction-outcome")?.textContent).toBe("已更正"));
    expect(posts(calls)[0]!.body).not.toHaveProperty("finance_reviewer_id");
  });

  it("用过的写明原因、没有按钮；本人待审的能撤回，别人待审的不能", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const { calls } = setup();
    await waitFor(() => expect(rowText("t2")).toContain(USED));
    expect(startButton("t2")).toBeNull();
    expect(rowText("t4")).toContain(PENDING);
    expect(screen.queryByTestId("stored-value-counter-topup-correction-withdraw-t4")).toBeNull();
    fireEvent.click(screen.getByTestId("stored-value-counter-topup-correction-withdraw-t3"));
    await waitFor(() => expect(posts(calls)).toHaveLength(1));
    expect(posts(calls)[0]!.url.endsWith("/api/v1/loyalty/stored-value/counter-topup-reversal-requests/svctr_3/withdraw")).toBe(true);
    await waitFor(() => expect(calls.filter((c) => c.url.endsWith(LIST))).toHaveLength(2));
  });

  it("按办理日期筛选：带上起止日期重读，筛空了这一块仍在", async () => {
    const { calls } = setup();
    await waitFor(() => expect(block()).not.toBeNull());
    fireEvent.change(screen.getByLabelText("办理日期起"), { target: { value: "2026-11-01" } });
    fireEvent.change(screen.getByLabelText("办理日期止"), { target: { value: "2026-11-30" } });
    await waitFor(() => expect(calls.some((c) => c.url.endsWith(`${LIST}?from=2026-11-01&to=2026-11-30`))).toBe(true));
    await waitFor(() => expect(block()?.textContent ?? "").toContain("所选日期内没有这样的充值"));
  });
});
