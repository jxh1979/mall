// 文件版本：V0.10
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { FinanceDailyClosePanel } from "./FinanceDailyClosePanel";
import type { AdminApiClient, AdminUser } from "../types";

// 第十八批 P 段第 133 条 133-R3（BSM:1668「……最后形成日结和结算依据。」；ENUM:188 对账口径含「按日结」；
// BSM:1682「按营业日生成日结批次。」；BSM:2023「已拍板：日结锁定后不能直接补录影响金额，必须上级审批通过后补录。」）。
// 第十八批 R 段第 143 条 143-R1（ENUM:190「待生成、待确认、有差异、已确认、已锁定、已归档」）：生成、确认、锁定三步，查不到即「待生成」。
// 143-R4：已锁定、已归档的日结展开后列出被它锁定的台账与锁定后补录，可在此申请补录。
// 第十八批 AL 段第 245 条 245-R2（ENUM:190「日结锁定后的补录须上级审批」；BSM:1642「补录一律进入主管复核队列，复核通过才生效」）：补录提交后进主管复核，
// 本区块不再有批准、驳回；第 253 条（第十八批裁决 56「三种锁账补录提交时必须上传原始凭证（银行回单、转账截图、异议处理结论等）并写责任人」）：
// 三种申请都先上传原始凭证、写责任人。
const CLOSES = [
  { id: "dc1", businessDate: "2026-11-02", scopeType: "bar", scopeId: "bar_a", status: "locked", lockedAt: "2026-11-03T02:00:00Z" },
];
const STEPS = [
  { id: "d1", businessDate: "2026-11-03", scopeType: "merchant", scopeId: "bar_a", status: "pending_confirm", lockedAt: null },
  { id: "d2", businessDate: "2026-11-02", scopeType: "merchant", scopeId: "bar_a", status: "confirmed", confirmedAt: "2026-11-03T03:00:00Z", lockedAt: null },
  { id: "d3", businessDate: "2026-11-01", scopeType: "merchant", scopeId: "bar_a", status: "locked", confirmedAt: "2026-11-02T03:00:00Z", lockedAt: "2026-11-02T04:00:00Z" },
];
// 143-R5（第十八批裁决 33）：已归档的日结。
const ARCHIVED = { id: "d4", businessDate: "2026-10-31", scopeType: "merchant", scopeId: "bar_a", status: "archived",
  confirmedAt: "2026-11-01T03:00:00Z", lockedAt: "2026-11-01T04:00:00Z", archivedAt: "2026-12-25T05:00:00Z",
  finalMarkCategories: ["orders_verifications", "refunds_reversals", "production_handover", "attendance", "anomaly_resolutions"] };
// 143-R4（ENUM:190「……在原营业日的日结锁定表单上关联显示该笔补录的金额与情况，两边互相可查」）：被 d3 锁定的台账与锁定后补录。
// 第 142 条 142-R1：长款复核平账写的营业外收入台账方向为内部核算（internal_accounting），锁定时按到期日与商户一并锁进该酒吧日结。
const LOCKED_ITEMS = [{ id: "it1", itemNo: "AR-0001", direction: "receivable", amountCent: 10000, dueDate: "2026-11-01" },
  { id: "it2", itemNo: "IA-0001", direction: "internal_accounting", amountCent: 100, dueDate: "2026-11-01" }];
const ADJUSTMENTS = [
  { id: "adj1", arApItemId: "it1", itemNo: "AR-0001", lockedDayCloseId: "d3", adjustmentAmountCent: 500, approvalStatus: "approved",
    requestedBy: "财务甲", approvedBy: "财务乙", reason: "漏记收入", createdAt: "2026-11-03T02:00:00Z", decidedAt: "2026-11-03T05:00:00Z",
    originalBusinessDate: "2026-11-01", kind: "amount", paymentMethod: null },
  { id: "adj2", arApItemId: "it1", itemNo: "AR-0001", lockedDayCloseId: "d3", adjustmentAmountCent: -300, approvalStatus: "pending",
    requestedBy: "财务丙", approvedBy: null, reason: "多记冲减", createdAt: "2026-11-04T02:00:00Z", decidedAt: null,
    originalBusinessDate: "2026-11-01", kind: "amount", paymentMethod: null, reviewId: "review_adj2", evidenceAttachmentIds: ["att_9"],
    responsibleStaffId: "责任人丁" },
  // 第十八批 Z 段第 186 条 186-R1：收付款补录（kind=payment），批准后登记收付款。
  { id: "adj3", arApItemId: "it1", itemNo: "AR-0001", lockedDayCloseId: "d3", adjustmentAmountCent: 60000, approvalStatus: "pending",
    requestedBy: "财务丙", approvedBy: null, reason: "到期后补缴", createdAt: "2026-11-05T02:00:00Z", decidedAt: null,
    originalBusinessDate: "2026-11-01", kind: "payment", paymentMethod: "bank_transfer" },
  // 186-R2（控制席并入，同根）：退款补录（kind=refund），收付方式照原收款记录，批准后按原收款原路退款。
  { id: "adj4", arApItemId: "it1", itemNo: "AR-0001", lockedDayCloseId: "d3", adjustmentAmountCent: 20000, approvalStatus: "pending",
    requestedBy: "财务丙", approvedBy: null, reason: "异议成立多退", createdAt: "2026-11-06T02:00:00Z", decidedAt: null,
    originalBusinessDate: "2026-11-01", kind: "refund", paymentMethod: "bank_transfer" },
];
const BACKFILL = ["finance.daily_close.manage", "finance.daily_close.lock", "finance.ar_ap.view", "finance.locked_backfill.request",
  "evidence.attachment.create"];
const PROOF_HINT = "请上传原始凭证（银行回单、转账截图、异议处理结论等）";
const SUMMARIES = [
  { id: "sm1", dailyCloseId: "dc1", sourceStream: "bar_deposit", amountCent: 10000, refundCent: 0, orderCount: 1 },
  { id: "sm2", dailyCloseId: "dc1", sourceStream: "bar", amountCent: 25000, refundCent: 500, orderCount: 3 },
  { id: "sm3", dailyCloseId: "dc1", sourceStream: "low_value_difference", amountCent: 200000, refundCent: 0, orderCount: 2 },
];
const BARS = [
  { id: "bar_a", merchantName: "一号酒吧", merchantType: "bar" },
  { id: "bar_b", merchantName: "二号酒吧", merchantType: "bar" },
];
const STAFF = { id: "u1", username: "财务甲", accountType: "staff" } as AdminUser;
const MERCHANT = { id: "u1", username: "酒吧财务", accountType: "merchant", merchantId: "bar_a" } as AdminUser;

function setup({ grants = ["finance.daily_close.manage", "finance.daily_close.lock"], user = STAFF,
  post = vi.fn().mockResolvedValue({ id: "dc-new", status: "pending_confirm" }), rows = CLOSES as Record<string, unknown>[],
  current = [] as Record<string, unknown>[], postForm = vi.fn().mockResolvedValue({ id: "att_1", fileName: "回单.pdf" }) } = {}) {
  const get = vi.fn(async (url: string) => (url.endsWith("/summaries") ? SUMMARIES : url.endsWith("/adjustments") ? ADJUSTMENTS
    : url === "/api/v1/platform/merchants" ? BARS : []));
  // 列表按页读；带营业日与范围的是生成表单查「当前状态」。
  const getPaged = vi.fn(async (url: string) => (url.startsWith("/api/v1/finance/ar-ap-items")
    ? { items: LOCKED_ITEMS, total: LOCKED_ITEMS.length, page: 1, size: 200 } : url.includes("business_date=")
    ? { items: current, total: current.length, page: 1, size: 1 } : { items: rows, total: rows.length, page: 1, size: 20 }));
  const api = { get, getPaged, post, postForm, put: vi.fn(), patch: vi.fn(), delete: vi.fn() } as unknown as AdminApiClient;
  render(<FinanceDailyClosePanel api={api} user={user} setGlobalError={vi.fn()}
    effectivePermissions={{ status: "ready", value: { grants, denies: [], wildcard: false } }} />);
  return { get, getPaged, post, postForm };
}

// 第十八批 AL 段第 253 条：该台账行的补录共用块——上传一份原始凭证（等到已传清单出现）并写责任人账号。
async function fillProof(itemId: string, responsible = "staff_resp") {
  await waitFor(() => expect(screen.queryByTestId(`daily-close-backfill-proof-${itemId}`)).not.toBeNull());
  fireEvent.change(screen.getByTestId(`daily-close-backfill-proof-${itemId}`),
    { target: { files: [new File(["%PDF-1.4"], "回单.pdf", { type: "application/pdf" })] } });
  await waitFor(() => expect(screen.getByTestId(`daily-close-backfill-proofs-${itemId}`).textContent).toContain("回单.pdf"));
  if (responsible) fireEvent.change(screen.getByTestId(`daily-close-backfill-responsible-${itemId}`), { target: { value: responsible } });
}

// 中文日期选择器：选年 → 选月 → 选日（组件不读环境时钟，默认翻到兜底年月）。
async function pickDate(year: string, month: string, day: string) {
  fireEvent.click(screen.getByTestId("daily-close-date"));
  fireEvent.click(await screen.findByRole("button", { name: "选择年月" }));
  fireEvent.click(screen.getByRole("button", { name: "选择年份" }));
  fireEvent.click(screen.getByRole("button", { name: year }));
  fireEvent.click(screen.getByRole("button", { name: month }));
  fireEvent.click(screen.getByRole("button", { name: day }));
  await waitFor(() => expect(screen.getByTestId("daily-close-date").textContent).toContain(`${year}年`));
}

describe("日结区块", () => {
  afterEach(() => vi.restoreAllMocks());

  it("列表显示中文范围类型与状态，按页读日结列表", async () => {
    const { getPaged } = setup();
    await waitFor(() => expect(screen.queryByTestId("daily-close-row-dc1")?.textContent ?? "").toContain("已锁定"));
    expect(screen.getByTestId("daily-close-row-dc1").textContent).toContain("酒吧");
    expect(screen.getByTestId("daily-close-row-dc1").textContent).not.toContain("locked");
    expect(getPaged).toHaveBeenCalledWith("/api/v1/finance/daily-closes?page=1&size=20");
  });

  it("点某一行后显示七源汇总中文名和金额", async () => {
    const { get } = setup();
    await waitFor(() => expect(screen.queryByTestId("daily-close-open-dc1")).not.toBeNull());
    fireEvent.click(screen.getByTestId("daily-close-open-dc1"));
    await waitFor(() => expect(screen.queryByTestId("daily-close-summary-table")?.textContent ?? "").toContain("订台定金"));
    expect(screen.getByTestId("daily-close-summary-table").textContent).toContain("100.00");
    expect(screen.getByTestId("daily-close-summary-table").textContent).not.toContain("bar_deposit");
    expect(get).toHaveBeenCalledWith("/api/v1/finance/daily-closes/dc1/summaries");
  });

  // 第十八批 Y 段第 182 条 182-R1（ENUM:191「低价值差异单独列示带账进入下期」）：汇总表单列低价值未关闭差异（含上期带入）。
  it("汇总表单列低价值未关闭差异的中文名与金额", async () => {
    setup();
    await waitFor(() => expect(screen.queryByTestId("daily-close-row-dc1")?.textContent ?? "").toContain("已锁定"));
    fireEvent.click(screen.getByTestId("daily-close-open-dc1"));
    await waitFor(() => expect(screen.queryByTestId("daily-close-summary-table")?.textContent ?? "").toContain("低价值未关闭差异（含上期带入）"));
    expect(screen.getByTestId("daily-close-summary-table").textContent).toContain("2000.00");
    expect(screen.getByTestId("daily-close-summary-table").textContent).not.toContain("low_value_difference");
  });

  it("平台侧账号生成：选营业日、范围类型选酒吧、选酒吧，查不到日结显示待生成，生成后提交且不发强制日结", async () => {
    const { get, getPaged, post } = setup();
    await waitFor(() => expect(screen.queryByTestId("daily-close-row-dc1")).not.toBeNull());
    fireEvent.change(screen.getByTestId("daily-close-scope-type"), { target: { value: "bar" } });
    await waitFor(() => expect((screen.queryByTestId("daily-close-scope-bar") as HTMLSelectElement | null)?.value).toBe("bar_a"));
    fireEvent.change(screen.getByTestId("daily-close-scope-bar"), { target: { value: "bar_b" } });
    await waitFor(() => expect((screen.getByTestId("daily-close-scope-bar") as HTMLSelectElement).value).toBe("bar_b"));
    await pickDate("2026", "11月", "2");
    await waitFor(() => expect(screen.queryByTestId("daily-close-current-status")?.textContent ?? "").toContain("待生成"));
    expect(getPaged).toHaveBeenCalledWith("/api/v1/finance/daily-closes?business_date=2026-11-02&scope_type=bar&scope_id=bar_b&page=1&size=1");
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    fireEvent.click(screen.getByTestId("daily-close-generate-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/finance/daily-closes", expect.objectContaining({
      businessDate: "2026-11-02", scopeType: "bar", scopeId: "bar_b", idempotencyKey: expect.any(String) })));
    expect(confirm).not.toHaveBeenCalled();
    expect(post.mock.calls[0]?.[1]).not.toHaveProperty("forceClose");
    // 第 198 条 198-R4①：生成日结只发营业日、范围与幂等键，没有「日结备注」框（服务端不读 operator_note）。
    expect(Object.keys(post.mock.calls[0]?.[1] as object).sort()).toEqual(["businessDate", "idempotencyKey", "scopeId", "scopeType"]);
    expect(screen.queryByLabelText("日结备注")).toBeNull();
    await waitFor(() => expect(get).toHaveBeenCalledWith("/api/v1/finance/daily-closes/dc-new/summaries"));
    await waitFor(() => expect(getPaged.mock.calls.filter(([url]) => url === "/api/v1/finance/daily-closes?page=1&size=20")).toHaveLength(2));
  });

  // 第十八批 S 段第 161 条 161-R3（第十八批裁决 35「酒吧逐店逐日查；游乐等按综合体逐日查」）：票务、游乐不再单独出日结。
  it("平台侧账号范围类型只有项目、商户、酒吧", async () => {
    setup();
    await waitFor(() => expect(screen.queryByTestId("daily-close-row-dc1")).not.toBeNull());
    const options = [...(screen.getByTestId("daily-close-scope-type") as HTMLSelectElement).options].map((o) => o.textContent);
    expect(options).toEqual(["项目", "商户", "酒吧"]);
  });

  it("所选营业日与范围已生成日结时显示其当前状态", async () => {
    setup({ user: MERCHANT, current: STEPS.slice(1, 2) });
    await waitFor(() => expect(screen.queryByTestId("daily-close-row-dc1")).not.toBeNull());
    await pickDate("2026", "11月", "2");
    await waitFor(() => expect(screen.queryByTestId("daily-close-current-status")?.textContent ?? "").toContain("已确认"));
  });

  it("列表显示待确认、已确认、已锁定；待确认行确认、已确认行二次确认后锁定", async () => {
    const post = vi.fn().mockResolvedValue({ id: "d1", status: "confirmed" });
    const { getPaged } = setup({ rows: STEPS, post });
    await waitFor(() => expect(screen.queryByTestId("daily-close-row-d1")?.textContent ?? "").toContain("待确认"));
    expect(screen.getByTestId("daily-close-row-d2").textContent).toContain("已确认");
    expect(screen.getByTestId("daily-close-row-d3").textContent).toContain("已锁定");
    expect(screen.queryByTestId("daily-close-lock-d1")).toBeNull();
    expect(screen.queryByTestId("daily-close-confirm-d2")).toBeNull();
    expect(screen.queryByTestId("daily-close-confirm-d3")).toBeNull();
    expect(screen.queryByTestId("daily-close-lock-d3")).toBeNull();
    await waitFor(() => expect(screen.queryByTestId("daily-close-confirm-d1")).not.toBeNull());
    fireEvent.click(screen.getByTestId("daily-close-confirm-d1"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/finance/daily-closes/d1/confirm",
      expect.objectContaining({ idempotencyKey: expect.any(String) })));
    await waitFor(() => expect(getPaged.mock.calls.filter(([url]) => url === "/api/v1/finance/daily-closes?page=1&size=20")).toHaveLength(2));
    await waitFor(() => expect((screen.getByTestId("daily-close-lock-d2") as HTMLButtonElement).disabled).toBe(false));
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    fireEvent.click(screen.getByTestId("daily-close-lock-d2"));
    expect(confirm.mock.calls[0]?.[0]).toContain("日结锁定后不能直接补录影响金额，必须上级审批通过后补录。");
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/finance/daily-closes/d2/lock",
      expect.objectContaining({ idempotencyKey: expect.any(String) })));
  });

  it("已锁定行出「归档」，二次确认文案为裁决 33 原句，提交到归档接口", async () => {
    const post = vi.fn().mockResolvedValue({ ...STEPS[2], status: "archived" });
    const { getPaged } = setup({ rows: STEPS, post });
    await waitFor(() => expect(screen.queryByTestId("daily-close-row-d3")?.textContent ?? "").toContain("已锁定"));
    expect(screen.queryByTestId("daily-close-archive-d1")).toBeNull();
    expect(screen.queryByTestId("daily-close-archive-d2")).toBeNull();
    await waitFor(() => expect((screen.queryByTestId("daily-close-archive-d3") as HTMLButtonElement | null)?.disabled).toBe(false));
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    fireEvent.click(screen.getByTestId("daily-close-archive-d3"));
    expect(confirm.mock.calls[0]?.[0]).toContain("归档后只读可查，锁定后补录照常走上级审批。");
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/finance/daily-closes/d3/archive",
      expect.objectContaining({ idempotencyKey: expect.any(String) })));
    await waitFor(() => expect(getPaged.mock.calls.filter(([url]) => url === "/api/v1/finance/daily-closes?page=1&size=20")).toHaveLength(2));
  });

  it("已归档行只读：显示「已归档」与归档时间，没有确认、锁定、归档与标记按钮，七源汇总照常可看", async () => {
    const { get } = setup({ rows: [ARCHIVED] });
    await waitFor(() => expect(screen.queryByTestId("daily-close-row-d4")?.textContent ?? "").toContain("已归档"));
    expect(screen.getByTestId("daily-close-row-d4").textContent).toContain("2026年12月25日 13:00"); // 第 377 条 377-R1：带 Z 的时刻按北京时间显示（05:00Z）
    expect(screen.getByTestId("daily-close-table").textContent).toContain("归档时间");
    for (const action of ["confirm", "lock", "archive"]) {
      expect(screen.queryByTestId(`daily-close-${action}-d4`)).toBeNull();
    }
    fireEvent.click(screen.getByTestId("daily-close-open-d4"));
    await waitFor(() => expect(screen.queryByTestId("daily-close-summary-table")?.textContent ?? "").toContain("订台定金"));
    expect(get).toHaveBeenCalledWith("/api/v1/finance/daily-closes/d4/summaries");
    expect(screen.getByTestId("daily-close-final-marks").textContent).toContain("已标记为最终");
    expect(screen.queryByTestId("daily-close-final-mark-attendance")).toBeNull();
  });

  // 第十八批 R 段第 143 条 143-R6（ENUM:190「待生成、待确认、有差异……」；ENUM:115「有差异待复核」）：本营业日本范围还有未平账的
  // 收银班次时后端返回 has_difference；未平账的班次见证不了，确认必被班次交接闸拦，所以不出「确认」。
  it("有差异行显示「有差异」且不出「确认」，待确认行照常出「确认」", async () => {
    const differ = { id: "d5", businessDate: "2026-11-04", scopeType: "merchant", scopeId: "bar_a", status: "has_difference", lockedAt: null };
    setup({ rows: [differ, ...STEPS.slice(0, 1)] });
    await waitFor(() => expect(screen.queryByTestId("daily-close-row-d5")?.textContent ?? "").toContain("有差异"));
    expect(screen.getByTestId("daily-close-row-d5").textContent).not.toContain("has_difference");
    await waitFor(() => expect(screen.queryByTestId("daily-close-confirm-d1")).not.toBeNull());
    expect(screen.queryByTestId("daily-close-confirm-d5")).toBeNull();
  });

  it("确认被拒时显示后端原文", async () => {
    const post = vi.fn().mockRejectedValue(new Error("该营业日有待主管处置的酒吧账单异常，处置完毕后才能确认日结锁定"));
    setup({ rows: STEPS, post });
    await waitFor(() => expect(screen.queryByTestId("daily-close-confirm-d1")).not.toBeNull());
    fireEvent.click(screen.getByTestId("daily-close-confirm-d1"));
    await waitFor(() => expect(screen.getByRole("alert").textContent).toContain("该营业日有待主管处置的酒吧账单异常"));
  });

  it("列表显示五类标记数；展开待确认行列出五类原词，已标的类不出按钮，未标的类二次确认后标记为最终", async () => {
    const rows = [{ ...STEPS[0], finalMarkCategories: ["orders_verifications"] }, ...STEPS.slice(1)];
    const post = vi.fn().mockResolvedValue({ ...STEPS[0], finalMarkCategories: ["orders_verifications", "attendance"] });
    setup({ rows, post });
    await waitFor(() => expect(screen.queryByTestId("daily-close-row-d1")?.textContent ?? "").toContain("1/5"));
    fireEvent.click(screen.getByTestId("daily-close-open-d1"));
    await waitFor(() => expect(screen.queryByTestId("daily-close-final-marks")?.textContent ?? "").toContain("当日考勤记录"));
    const text = screen.getByTestId("daily-close-final-marks").textContent ?? "";
    for (const name of ["当日订单与核销记录", "当日退款与冲正记录", "当日出品与物品交接记录", "当日考勤记录", "当日异常处置记录"]) {
      expect(text).toContain(name);
    }
    expect(text).toContain("已标记为最终");
    expect(screen.queryByTestId("daily-close-final-mark-orders_verifications")).toBeNull();
    await waitFor(() => expect((screen.getByTestId("daily-close-final-mark-attendance") as HTMLButtonElement).disabled).toBe(false));
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    fireEvent.click(screen.getByTestId("daily-close-final-mark-attendance"));
    expect(confirm.mock.calls[0]?.[0]).toContain("标记后不可撤销，事后发现错误只能走冲正，不得改回未最终。");
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/finance/daily-closes/d1/final-marks",
      expect.objectContaining({ category: "attendance", idempotencyKey: expect.any(String) })));
  });

  it("已确认行展开后列出五类但不出标记按钮", async () => {
    setup({ rows: STEPS });
    await waitFor(() => expect(screen.queryByTestId("daily-close-open-d2")).not.toBeNull());
    fireEvent.click(screen.getByTestId("daily-close-open-d2"));
    await waitFor(() => expect(screen.queryByTestId("daily-close-final-marks")?.textContent ?? "").toContain("当日考勤记录"));
    expect(screen.queryByTestId("daily-close-final-mark-attendance")).toBeNull();
    expect(screen.queryByTestId("daily-close-final-mark-orders_verifications")).toBeNull();
  });

  it("商户侧账号生成：范围对象固定为本账号商户、范围类型只有商户与酒吧，409 时显示原文", async () => {
    const post = vi.fn().mockRejectedValue(new Error("该营业日该范围已生成日结：日期 2026-11-02，范围 bar/bar_a"));
    const { get } = setup({ user: MERCHANT, post });
    await waitFor(() => expect(screen.queryByTestId("daily-close-row-dc1")).not.toBeNull());
    expect(screen.queryByTestId("daily-close-scope-bar")).toBeNull();
    const options = [...(screen.getByTestId("daily-close-scope-type") as HTMLSelectElement).options].map((o) => o.textContent);
    expect(options).toEqual(["商户", "酒吧"]);
    fireEvent.change(screen.getByTestId("daily-close-scope-type"), { target: { value: "bar" } });
    await waitFor(() => expect((screen.getByTestId("daily-close-scope-type") as HTMLSelectElement).value).toBe("bar"));
    await pickDate("2026", "11月", "2");
    await waitFor(() => expect(screen.queryByTestId("daily-close-current-status")?.textContent ?? "").toContain("待生成"));
    fireEvent.click(screen.getByTestId("daily-close-generate-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/finance/daily-closes",
      expect.objectContaining({ scopeType: "bar", scopeId: "bar_a" })));
    await waitFor(() => expect(screen.getByRole("alert").textContent).toContain("该营业日该范围已生成日结"));
    expect(get).not.toHaveBeenCalledWith("/api/v1/platform/merchants");
  });

  it("展开已锁定行出「本日结锁定的台账」与「锁定后补录」两张表；上传凭证、写责任人后申请补录，提交调整额（分，可负）、原因、凭证与责任人，不填最终审批人不带；没有批准、驳回", async () => {
    const post = vi.fn().mockResolvedValue({ id: "adj3", approvalStatus: "pending" });
    const { get, getPaged, postForm } = setup({ rows: STEPS, post, grants: BACKFILL });
    await waitFor(() => expect(screen.queryByTestId("daily-close-open-d3")).not.toBeNull());
    fireEvent.click(screen.getByTestId("daily-close-open-d3"));
    await waitFor(() => expect(screen.queryByTestId("daily-close-locked-items")?.textContent ?? "").toContain("AR-0001"));
    expect(getPaged).toHaveBeenCalledWith("/api/v1/finance/ar-ap-items?locked_day_close_id=d3&page=1&size=200");
    expect(screen.getByTestId("daily-close-locked-items").textContent).toContain("应收");
    expect(screen.getByTestId("daily-close-locked-items").textContent).toContain("100.00");
    await waitFor(() => expect(screen.queryByTestId("daily-close-adjustments")?.textContent ?? "").toContain("漏记收入"));
    expect(get).toHaveBeenCalledWith("/api/v1/finance/daily-closes/d3/adjustments");
    const text = screen.getByTestId("daily-close-adjustments").textContent ?? "";
    for (const value of ["财务甲", "财务乙", "2026年11月3日 13:00", "2026年11月1日", "5.00", "-3.00", "已通过", "待处理"]) {
      expect(text).toContain(value);
    }
    expect(screen.queryByTestId("daily-close-adjustment-approve-adj2")).toBeNull();
    expect(screen.queryByTestId("daily-close-adjustment-reject-adj2")).toBeNull();
    await waitFor(() => expect((screen.getByTestId("daily-close-backfill-it1") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.change(screen.getByTestId("daily-close-backfill-amount-it1"), { target: { value: "-5" } });
    fireEvent.change(screen.getByTestId("daily-close-backfill-reason-it1"), { target: { value: "漏记冲减" } });
    await fillProof("it1");
    expect(postForm.mock.calls[0]?.[0]).toBe("/api/v1/evidence/attachments/upload");
    expect((postForm.mock.calls[0]?.[1] as FormData).get("business_type")).toBe("finance_locked_backfill");
    await waitFor(() => expect((screen.getByTestId("daily-close-backfill-it1") as HTMLButtonElement).disabled).toBe(false));
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    fireEvent.click(screen.getByTestId("daily-close-backfill-it1"));
    expect(confirm.mock.calls[0]?.[0]).toContain("日结锁定后不能直接补录影响金额，必须上级审批通过后补录。");
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/finance/ar-ap-adjustments", { arApItemId: "it1", adjustmentAmountCent: -500,
      reason: "漏记冲减", evidenceAttachmentIds: ["att_1"], responsibleStaffId: "staff_resp", idempotencyKey: expect.any(String) }));
    await waitFor(() => expect(get.mock.calls.filter(([url]) => url === "/api/v1/finance/daily-closes/d3/adjustments")).toHaveLength(2));
    expect(post.mock.calls.some(([url]) => String(url).endsWith("/approve"))).toBe(false);
  });

  // 第十八批 AL 段第 253 条 253-R1、253-R2：三种申请都要先上传原始凭证、写责任人，缺哪个都提示、不弹确认、不提交。
  it("三种申请未上传原始凭证都不弹确认、不提交，提示上传原始凭证", async () => {
    const post = vi.fn();
    setup({ rows: STEPS, post, grants: BACKFILL });
    await waitFor(() => expect(screen.queryByTestId("daily-close-open-d3")).not.toBeNull());
    fireEvent.click(screen.getByTestId("daily-close-open-d3"));
    await waitFor(() => expect(screen.queryByTestId("daily-close-refund-backfill-it1")).not.toBeNull());
    await waitFor(() => expect((screen.getByTestId("daily-close-backfill-it1") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.change(screen.getByTestId("daily-close-backfill-amount-it1"), { target: { value: "5" } });
    fireEvent.change(screen.getByTestId("daily-close-backfill-reason-it1"), { target: { value: "漏记" } });
    fireEvent.change(screen.getByTestId("daily-close-payment-backfill-amount-it1"), { target: { value: "600" } });
    fireEvent.change(screen.getByTestId("daily-close-payment-backfill-method-it1"), { target: { value: "bank_transfer" } });
    fireEvent.change(screen.getByTestId("daily-close-payment-backfill-reason-it1"), { target: { value: "到期后补缴" } });
    fireEvent.change(screen.getByTestId("daily-close-refund-backfill-amount-it1"), { target: { value: "200" } });
    fireEvent.change(screen.getByTestId("daily-close-refund-backfill-reason-it1"), { target: { value: "异议成立多退" } });
    await waitFor(() => expect(screen.queryByTestId("daily-close-backfill-responsible-it1")).not.toBeNull());
    fireEvent.change(screen.getByTestId("daily-close-backfill-responsible-it1"), { target: { value: "staff_resp" } });
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    for (const testId of ["daily-close-backfill-it1", "daily-close-payment-backfill-it1", "daily-close-refund-backfill-it1"]) {
      fireEvent.click(screen.getByTestId(testId));
      await waitFor(() => expect(screen.getByRole("alert").textContent).toContain(PROOF_HINT));
    }
    expect(confirm).not.toHaveBeenCalled();
    expect(post).not.toHaveBeenCalled();
  });

  it("三种申请已传凭证但未填责任人都不弹确认、不提交，提示「请填写责任人」", async () => {
    const post = vi.fn();
    setup({ rows: STEPS, post, grants: BACKFILL });
    await waitFor(() => expect(screen.queryByTestId("daily-close-open-d3")).not.toBeNull());
    fireEvent.click(screen.getByTestId("daily-close-open-d3"));
    await waitFor(() => expect(screen.queryByTestId("daily-close-refund-backfill-it1")).not.toBeNull());
    await waitFor(() => expect((screen.getByTestId("daily-close-backfill-it1") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.change(screen.getByTestId("daily-close-backfill-amount-it1"), { target: { value: "5" } });
    fireEvent.change(screen.getByTestId("daily-close-backfill-reason-it1"), { target: { value: "漏记" } });
    fireEvent.change(screen.getByTestId("daily-close-payment-backfill-amount-it1"), { target: { value: "600" } });
    fireEvent.change(screen.getByTestId("daily-close-payment-backfill-method-it1"), { target: { value: "bank_transfer" } });
    fireEvent.change(screen.getByTestId("daily-close-payment-backfill-reason-it1"), { target: { value: "到期后补缴" } });
    fireEvent.change(screen.getByTestId("daily-close-refund-backfill-amount-it1"), { target: { value: "200" } });
    fireEvent.change(screen.getByTestId("daily-close-refund-backfill-reason-it1"), { target: { value: "异议成立多退" } });
    await fillProof("it1", "");
    await waitFor(() => expect((screen.getByTestId("daily-close-backfill-it1") as HTMLButtonElement).disabled).toBe(false));
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    for (const testId of ["daily-close-backfill-it1", "daily-close-payment-backfill-it1", "daily-close-refund-backfill-it1"]) {
      fireEvent.click(screen.getByTestId(testId));
      await waitFor(() => expect(screen.getByRole("alert").textContent).toContain("请填写责任人"));
    }
    expect(confirm).not.toHaveBeenCalled();
    expect(post).not.toHaveBeenCalled();
  });

  it("锁定后补录表显示责任人，凭证逐个链到附件回读地址，复核单号链到审批链页", async () => {
    setup({ rows: STEPS, grants: BACKFILL });
    await waitFor(() => expect(screen.queryByTestId("daily-close-open-d3")).not.toBeNull());
    fireEvent.click(screen.getByTestId("daily-close-open-d3"));
    await waitFor(() => expect(screen.queryByTestId("daily-close-adjustments")?.textContent ?? "").toContain("责任人丁"));
    expect(screen.getByTestId("daily-close-adjustment-proof-adj2-0").getAttribute("href")).toContain("/api/v1/evidence/attachments/att_9/file");
    expect(screen.getByTestId("daily-close-adjustment-review-adj2").getAttribute("href"))
      .toContain("/admin/governance/approval-chain?review_id=review_adj2");
  });

  it("本日结锁定的台账方向列显示中文，长款营业外收入台账显示「内部核算」", async () => {
    setup({ rows: STEPS, grants: BACKFILL });
    await waitFor(() => expect(screen.queryByTestId("daily-close-open-d3")).not.toBeNull());
    fireEvent.click(screen.getByTestId("daily-close-open-d3"));
    await waitFor(() => expect(screen.queryByTestId("daily-close-locked-items")?.textContent ?? "").toContain("IA-0001"));
    const text = screen.getByTestId("daily-close-locked-items").textContent ?? "";
    expect(text).toContain("应收");
    expect(text).toContain("内部核算");
    expect(text).not.toContain("internal_accounting");
  });

  // 第十八批 Z 段第 186 条 186-R1（ENUM:190「日结锁定后的补录须上级审批，且不改动已锁定的日结金额：补录金额归入当期……」；
  // BSM:2023「已拍板：日结锁定后不能直接补录影响金额，必须上级审批通过后补录。」；第七批裁决 19「人工登记收款仍受锁定拦截。」）。
  it("本日结锁定的台账可申请收付款补录：提交类型、台账、金额（分）、收付方式、原因、凭证、责任人、最终审批人与幂等键，补录表显示类型与收付方式中文", async () => {
    const post = vi.fn().mockResolvedValue({ id: "adj4", approvalStatus: "pending" });
    const { get } = setup({ rows: STEPS, post, grants: BACKFILL });
    await waitFor(() => expect(screen.queryByTestId("daily-close-open-d3")).not.toBeNull());
    fireEvent.click(screen.getByTestId("daily-close-open-d3"));
    await waitFor(() => expect(screen.queryByTestId("daily-close-adjustments")?.textContent ?? "").toContain("到期后补缴"));
    const text = screen.getByTestId("daily-close-adjustments").textContent ?? "";
    for (const value of ["类型", "收付方式", "金额调整", "收付款补录", "银行转账", "600.00"]) expect(text).toContain(value);
    expect(text).not.toContain("bank_transfer");
    await waitFor(() => expect((screen.getByTestId("daily-close-payment-backfill-it1") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.change(screen.getByTestId("daily-close-payment-backfill-amount-it1"), { target: { value: "600" } });
    fireEvent.change(screen.getByTestId("daily-close-payment-backfill-method-it1"), { target: { value: "bank_transfer" } });
    fireEvent.change(screen.getByTestId("daily-close-payment-backfill-reason-it1"), { target: { value: "到期后补缴" } });
    await fillProof("it1");
    fireEvent.change(screen.getByTestId("daily-close-backfill-final-approver-it1"), { target: { value: "boss_s3" } });
    await waitFor(() => expect((screen.getByTestId("daily-close-payment-backfill-it1") as HTMLButtonElement).disabled).toBe(false));
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    fireEvent.click(screen.getByTestId("daily-close-payment-backfill-it1"));
    expect(confirm.mock.calls[0]?.[0]).toContain("日结锁定后不能直接补录影响金额，必须上级审批通过后补录。");
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/finance/ar-ap-adjustments", { kind: "payment", arApItemId: "it1",
      adjustmentAmountCent: 60000, paymentMethod: "bank_transfer", reason: "到期后补缴", evidenceAttachmentIds: ["att_1"],
      responsibleStaffId: "staff_resp", finalApproverId: "boss_s3", idempotencyKey: expect.any(String) }));
    await waitFor(() => expect(get.mock.calls.filter(([url]) => url === "/api/v1/finance/daily-closes/d3/adjustments")).toHaveLength(2));
  });

  // 第十八批 Z 段第 186 条 186-R2（控制席并入，同根；BSM:1323「提出异议期间商户的付款义务不暂停，先按原值付款，异议成立后多退少补」；
  // ENUM:190「日结锁定后的补录须上级审批……」；第七批裁决 19）：应收台账另可「申请退款补录」（金额、原因），上级批准后按原收款原路退款。
  it("本日结锁定的应收台账可申请退款补录：提交类型、台账、金额（分）、原因与幂等键，非应收台账不出；补录表显示「退款补录」", async () => {
    const post = vi.fn().mockResolvedValue({ id: "adj5", approvalStatus: "pending" });
    const { get } = setup({ rows: STEPS, post, grants: BACKFILL });
    await waitFor(() => expect(screen.queryByTestId("daily-close-open-d3")).not.toBeNull());
    fireEvent.click(screen.getByTestId("daily-close-open-d3"));
    await waitFor(() => expect(screen.queryByTestId("daily-close-adjustments")?.textContent ?? "").toContain("异议成立多退"));
    expect(screen.getByTestId("daily-close-adjustments").textContent).toContain("退款补录");
    await waitFor(() => expect((screen.getByTestId("daily-close-refund-backfill-it1") as HTMLButtonElement).disabled).toBe(false));
    expect(screen.queryByTestId("daily-close-refund-backfill-it2")).toBeNull();
    fireEvent.change(screen.getByTestId("daily-close-refund-backfill-amount-it1"), { target: { value: "200" } });
    fireEvent.change(screen.getByTestId("daily-close-refund-backfill-reason-it1"), { target: { value: "异议成立多退" } });
    await fillProof("it1");
    await waitFor(() => expect((screen.getByTestId("daily-close-refund-backfill-it1") as HTMLButtonElement).disabled).toBe(false));
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    fireEvent.click(screen.getByTestId("daily-close-refund-backfill-it1"));
    expect(confirm.mock.calls[0]?.[0]).toContain("日结锁定后不能直接补录影响金额，必须上级审批通过后补录。");
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/finance/ar-ap-adjustments", { kind: "refund", arApItemId: "it1",
      adjustmentAmountCent: 20000, reason: "异议成立多退", evidenceAttachmentIds: ["att_1"], responsibleStaffId: "staff_resp",
      idempotencyKey: expect.any(String) }));
    await waitFor(() => expect(get.mock.calls.filter(([url]) => url === "/api/v1/finance/daily-closes/d3/adjustments")).toHaveLength(2));
  });

  // 511-R10：锁账收付款补录与台账页登记收款用同一份收付方式。
  it("收付款补录能选微信、支付宝、银联、聚合支付", async () => {
    setup({ rows: STEPS, post: vi.fn(), grants: BACKFILL });
    await waitFor(() => expect(screen.queryByTestId("daily-close-open-d3")).not.toBeNull());
    fireEvent.click(screen.getByTestId("daily-close-open-d3"));
    await waitFor(() => expect(Array.from((screen.queryByTestId("daily-close-payment-backfill-method-it1") as HTMLSelectElement | null)?.options ?? [])
      .map((o) => o.value)).toEqual(["", "cash", "bank_transfer", "pos", "wechat", "alipay", "unionpay", "aggregate_pay", "other"]));
  });

  it("收付款补录未选收付方式不弹确认、不提交", async () => {
    const post = vi.fn();
    setup({ rows: STEPS, post, grants: BACKFILL });
    await waitFor(() => expect(screen.queryByTestId("daily-close-open-d3")).not.toBeNull());
    fireEvent.click(screen.getByTestId("daily-close-open-d3"));
    await waitFor(() => expect(screen.queryByTestId("daily-close-payment-backfill-it1")).not.toBeNull());
    await waitFor(() => expect((screen.getByTestId("daily-close-payment-backfill-it1") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.change(screen.getByTestId("daily-close-payment-backfill-amount-it1"), { target: { value: "600" } });
    fireEvent.change(screen.getByTestId("daily-close-payment-backfill-reason-it1"), { target: { value: "到期后补缴" } });
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    fireEvent.click(screen.getByTestId("daily-close-payment-backfill-it1"));
    await waitFor(() => expect(screen.getByRole("alert").textContent).toContain("收付方式"));
    expect(confirm).not.toHaveBeenCalled();
    expect(post).not.toHaveBeenCalled();
  });

  // 143-R1：确认时后端按当前数据重算七源汇总（锁定不再重算）；已展开的行确认后重读汇总，锁定前看到的就是确认时的金额。
  it("已展开的待确认行确认后重读七源汇总，显示重算后的金额", async () => {
    const post = vi.fn().mockResolvedValue({ ...STEPS[0], status: "confirmed" });
    const { get } = setup({ rows: STEPS, post });
    await waitFor(() => expect(screen.queryByTestId("daily-close-open-d1")).not.toBeNull());
    fireEvent.click(screen.getByTestId("daily-close-open-d1"));
    await waitFor(() => expect(screen.queryByTestId("daily-close-summary-table")?.textContent ?? "").toContain("250.00"));
    get.mockImplementation(async (url: string) => (url.endsWith("/summaries")
      ? [{ id: "sm2", dailyCloseId: "d1", sourceStream: "bar", amountCent: 30000, refundCent: 500, orderCount: 4 }] : []));
    await waitFor(() => expect((screen.getByTestId("daily-close-confirm-d1") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("daily-close-confirm-d1"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/finance/daily-closes/d1/confirm",
      expect.objectContaining({ idempotencyKey: expect.any(String) })));
    await waitFor(() => expect(screen.getByTestId("daily-close-summary-table").textContent).toContain("300.00"));
    expect(get.mock.calls.filter(([url]) => url === "/api/v1/finance/daily-closes/d1/summaries")).toHaveLength(2);
  });

  // 第十八批 AL 段第 253 条 253-R1：申请三列须同时持补录申请与凭证上传权限才出（照 BarSessionBackfill）。
  it("有补录申请权限但没有凭证上传权限：两张表照常显示，不出申请补录；展开待确认行不出两张表", async () => {
    setup({ rows: STEPS, grants: ["finance.daily_close.manage", "finance.ar_ap.view", "finance.locked_backfill.request"] });
    await waitFor(() => expect(screen.queryByTestId("daily-close-open-d3")).not.toBeNull());
    fireEvent.click(screen.getByTestId("daily-close-open-d3"));
    await waitFor(() => expect(screen.queryByTestId("daily-close-adjustments")?.textContent ?? "").toContain("多记冲减"));
    await waitFor(() => expect(screen.queryByTestId("daily-close-locked-items")?.textContent ?? "").toContain("AR-0001"));
    expect(screen.queryByTestId("daily-close-backfill-it1")).toBeNull();
    expect(screen.queryByTestId("daily-close-payment-backfill-it1")).toBeNull();
    expect(screen.queryByTestId("daily-close-backfill-proof-it1")).toBeNull();
    expect(screen.queryByTestId("daily-close-adjustment-approve-adj2")).toBeNull();
    expect(screen.queryByTestId("daily-close-adjustment-reject-adj2")).toBeNull();
    await waitFor(() => expect((screen.getByTestId("daily-close-open-d1") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("daily-close-open-d1"));
    await waitFor(() => expect(screen.queryByTestId("daily-close-final-marks")?.textContent ?? "").toContain("当日考勤记录"));
    expect(screen.queryByTestId("daily-close-adjustments")).toBeNull();
    expect(screen.queryByTestId("daily-close-locked-items")).toBeNull();
  });

  it("已归档行展开后两张补录表照常显示，申请补录照常可办，没有批准、驳回", async () => {
    setup({ rows: [ARCHIVED], grants: BACKFILL });
    await waitFor(() => expect(screen.queryByTestId("daily-close-open-d4")).not.toBeNull());
    fireEvent.click(screen.getByTestId("daily-close-open-d4"));
    await waitFor(() => expect(screen.queryByTestId("daily-close-adjustments")?.textContent ?? "").toContain("漏记收入"));
    await waitFor(() => expect(screen.queryByTestId("daily-close-backfill-it1")).not.toBeNull());
    expect(screen.queryByTestId("daily-close-adjustment-approve-adj2")).toBeNull();
  });

  // 第十八批 GZ 段 1325-R1：追溯补付追收读不出来时说明原因，不当成没有；七源汇总照常，也不留上一张日结的行。
  it("追溯补付追收读取失败：显示原因，不残留上一张的行，七源汇总照常", async () => {
    const { get } = setup({ rows: STEPS });
    const base = get.getMockImplementation()!;
    get.mockImplementation(async (url: string) => {
      if (url === "/api/v1/finance/daily-closes/d1/retro-adjustments") return [{ applicationId: "app1", feeLabel: "综合服务费", retroFrom: "2026-10-01",
        retroTo: "2026-10-31", docCount: 1, payCent: 100, collectCent: 0, text: "追溯补付一笔" }] as never;
      if (url === "/api/v1/finance/daily-closes/d2/retro-adjustments") throw new Error("系统繁忙，请稍后再试");
      return base(url);
    });
    await waitFor(() => expect(screen.queryByTestId("daily-close-open-d1")).not.toBeNull());
    fireEvent.click(screen.getByTestId("daily-close-open-d1"));
    await waitFor(() => expect(screen.queryByTestId("daily-close-retro-adjustments")?.textContent ?? "").toContain("追溯补付一笔"));
    await waitFor(() => expect((screen.getByTestId("daily-close-open-d2") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("daily-close-open-d2"));
    await waitFor(() => expect(document.body.textContent).toContain("系统繁忙，请稍后再试"));
    expect(screen.queryByTestId("daily-close-retro-adjustments")).toBeNull();
    expect(screen.getByTestId("daily-close-summary-table").textContent).toContain("订台定金");
  });

  it("没有锁定权限不出生成表单与确认、锁定按钮，没有日结查看权限整块不渲染", async () => {
    const first = setup({ grants: ["finance.daily_close.manage"], rows: STEPS });
    await waitFor(() => expect(screen.queryByTestId("daily-close-row-d1")).not.toBeNull());
    expect(screen.queryByTestId("daily-close-generate-form")).toBeNull();
    expect(screen.queryByTestId("daily-close-confirm-d1")).toBeNull();
    expect(screen.queryByTestId("daily-close-lock-d2")).toBeNull();
    expect(screen.queryByTestId("daily-close-archive-d3")).toBeNull();
    expect(first.post).not.toHaveBeenCalled();
    const view = setup({ grants: ["finance.daily_close.lock"] });
    await waitFor(() => expect(screen.getAllByTestId("finance-daily-close-panel")).toHaveLength(1));
    expect(view.getPaged).not.toHaveBeenCalled();
  });
});
