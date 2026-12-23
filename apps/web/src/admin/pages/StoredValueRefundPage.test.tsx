// 文件版本：V0.04
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { StoredValueRefundPage } from "./StoredValueRefundPage";
import { AdminApi } from "../client/adminClient";
import { ReplayedNotice } from "../../shared/ReplayedNotice";
import type { AdminUser } from "../types";

// 第十八批 AZ 段第 278 条 278-R2（BSM:833「商户卡仍由发卡商户直接收款和退款」「综合体通用卡的未消费本金默认全额可退，赠送金不退现」；
// ENUM:86「余额管理与退款均由长沙项目公司负责」）：后台「储值开卡与退卡」页。假响应走真实客户端（文本体、蛇形键）。
const LOOKUP = "/api/v1/loyalty/stored-value/refund-cards/lookup";
const general = { account_id: "svacc_g", customer_id: "cus_1", masked_phone: "139****1234", project_id: "prj_a", merchant_id: null,
  principal_cent: 5000, bonus_cent: 500, status: "active", refund_allowed: true, refundable_principal_cent: 5000, full_refund_payout_cent: 5000,
  refund_batches: [] as unknown[], pending_refund_cent: null };
const batch = (remaining: number, allowed: boolean, bps: number) => ({ paid_at: "2026-11-01T02:00:00Z", remaining_principal_cent: remaining,
  refund_allowed: allowed, refund_ratio_bps: bps });
const merchantCard = { ...general, account_id: "svacc_m", project_id: null, merchant_id: "mch_1", principal_cent: 4000, bonus_cent: 0,
  refundable_principal_cent: 4000, full_refund_payout_cent: 3200, refund_batches: [batch(4000, true, 8000)] };
// 登记待退时是 80%，之后商户改成 50%：实退仍是登记金额。
const pendingCard = { ...merchantCard, status: "frozen", refund_batches: [batch(4000, true, 5000)], pending_refund_cent: 3200 };
const projectStaff: AdminUser = { id: "u1", username: "u1", accountType: "staff", organizationId: "prj_a", merchantId: null };
const merchantStaff: AdminUser = { id: "u2", username: "u2", accountType: "staff", organizationId: "prj_a", merchantId: "mch_1" };

type Call = { url: string; method: string; body: Record<string, unknown> | null };

function setup(user: AdminUser, cards: unknown[], grants: string[] = ["customer.stored_value.refund"],
  written: unknown = { id: "svtxn_1", txn_type: "refund", amount_cent: -5000 }) {
  const calls: Call[] = [];
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    calls.push({ url, method: init?.method ?? "GET", body: init?.body ? JSON.parse(String(init.body)) as Record<string, unknown> : null });
    const data = url.endsWith(LOOKUP) ? cards : written;
    return new Response(JSON.stringify({ success: true, code: "OK", data }));
  }));
  const setGlobalError = vi.fn();
  render(<StoredValueRefundPage api={new AdminApi("test")} user={user} setActionResult={vi.fn()} setGlobalError={setGlobalError}
    effectivePermissions={{ status: "ready", value: { grants, denies: [], wildcard: false } }} />);
  return { calls, setGlobalError };
}

async function search(calls: Call[]) {
  await waitFor(() => expect(screen.getByLabelText("客人手机号")).toBeTruthy());
  fireEvent.change(screen.getByLabelText("客人手机号"), { target: { value: "13900001234" } });
  fireEvent.click(screen.getByText("查询"));
  await waitFor(() => expect(calls.some((c) => c.url.endsWith(LOOKUP))).toBe(true));
}

const callTo = (calls: Call[], path: string) => calls.find((c) => c.url.endsWith(path));
// 第十八批 EC 段第 637 条：退卡表单最后一项是客人的短信验证码或动态退卡码。
const CODE = "短信验证码 / 动态退卡码";
const typeCode = async (value: string) => {
  await waitFor(() => expect(screen.queryByLabelText(CODE)).not.toBeNull());
  fireEvent.change(screen.getByLabelText(CODE), { target: { value } });
};

describe("储值开卡与退卡", () => {
  afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); });

  // 第十八批 CT 段第 424 条（第十八批裁决 105 推出项 D5，规矩 37）：页名写明开卡充值。
  it("页头标题为「储值开卡与退卡」", async () => {
    setup(projectStaff, [general]);
    await waitFor(() => expect(screen.queryByTestId("admin-page-title")?.textContent).toBe("储值开卡与退卡"));
  });

  // 第十八批裁决 105 A3（操作员选「服务台可办」）：不挂商户的账号持充值码也有开卡区（办综合体通用卡），查卡照旧。
  it("不挂商户的账号持充值码显示开卡区，查卡照旧", async () => {
    setup(projectStaff, [general], ["customer.stored_value.refund", "customer.stored_value.topup"]);
    await waitFor(() => expect(screen.queryByTestId("stored-value-counter-topup")).not.toBeNull());
    expect(screen.queryByLabelText("客人手机号")).not.toBeNull();
  });

  it("输入手机号查询，手机号走请求体发查卡接口", async () => {
    const { calls } = setup(projectStaff, [general]);
    await search(calls);
    expect(callTo(calls, LOOKUP)).toMatchObject({ method: "POST", body: { phone: "13900001234" } });
    await waitFor(() => expect(screen.getByText("综合体通用卡")).toBeTruthy());
  });

  it("不挂商户的账号退通用卡：一次退还全部本金并关卡，提示由财务按原收款路径办理", async () => {
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    const { calls } = setup(projectStaff, [general]);
    await search(calls);
    await waitFor(() => expect(screen.getByText("办理退卡")).toBeTruthy());
    fireEvent.click(screen.getByText("办理退卡"));
    await waitFor(() => expect(screen.getByLabelText("退卡原因")).toBeTruthy());
    fireEvent.change(screen.getByLabelText("退卡原因"), { target: { value: "客人到服务台退卡" } });
    await typeCode("svrf_1");
    fireEvent.click(screen.getByText("退卡"));
    await waitFor(() => expect(callTo(calls, "/api/v1/loyalty/stored-value/cus_1/refund")).toBeTruthy());
    const refund = callTo(calls, "/api/v1/loyalty/stored-value/cus_1/refund")!;
    expect(refund.body).toMatchObject({ project_id: "prj_a", amount_cent: 5000, close_account: true, reason: "客人到服务台退卡",
      verification_code: "svrf_1" });
    expect(refund.body?.idempotency_key).toBeTruthy();
    expect(String(confirm.mock.calls[0]?.[0])).toContain("一次退还全部剩余本金 50.00 元");
    await waitFor(() => expect(screen.getByRole("status").textContent).toContain("实际退款成功才结清"));
  });

  it("商户账号柜台退卡：不填兑付凭证号不发请求，填后带凭证号提交", async () => {
    const { calls, setGlobalError } = setup(merchantStaff, [merchantCard]);
    await search(calls);
    await waitFor(() => expect(screen.getByText("柜台退卡")).toBeTruthy());
    fireEvent.click(screen.getByText("柜台退卡"));
    await waitFor(() => expect(screen.getByLabelText("退卡原因")).toBeTruthy());
    fireEvent.change(screen.getByLabelText("退卡原因"), { target: { value: "客人到店退卡" } });
    fireEvent.click(screen.getByText("确认柜台退卡"));
    await waitFor(() => expect(setGlobalError).toHaveBeenCalledWith("请填写兑付凭证号"));
    expect(calls.some((c) => c.url.includes("counter-refund"))).toBe(false);
    fireEvent.change(screen.getByLabelText("兑付凭证号"), { target: { value: "VCH-1" } });
    await typeCode("123456");
    fireEvent.click(screen.getByText("确认柜台退卡"));
    await waitFor(() => expect(callTo(calls, "/api/v1/loyalty/stored-value/cus_1/counter-refund")).toBeTruthy());
    expect(callTo(calls, "/api/v1/loyalty/stored-value/cus_1/counter-refund")!.body).toMatchObject({
      merchant_id: "mch_1", amount_cent: 4000, close_account: false, redemption_voucher_no: "VCH-1", reason: "客人到店退卡",
      verification_code: "123456" });
  });

  // 第十八批 EC 段第 637 条 637-R3（看-25 落实句「办退卡须客人短信验证码或动态码确认。」；BSM:585 动态码有刷新间隔，所以最后才请客人出示）。
  it("两种退卡表单都把验证码放在其他项之后、提交按钮之前，不填不发退卡请求", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    for (const [user, card, open, submit] of [[projectStaff, general, "办理退卡", "stored-value-general-refund-submit"],
      [merchantStaff, merchantCard, "柜台退卡", "stored-value-counter-refund-submit"]] as const) {
      const { calls, setGlobalError } = setup(user, [card]);
      await search(calls);
      await waitFor(() => expect(screen.queryByText(open)).not.toBeNull());
      fireEvent.click(screen.getByText(open));
      await waitFor(() => expect(screen.queryByLabelText(CODE)).not.toBeNull());
      const form = screen.getByTestId(submit).closest(".admin-form-grid")!;
      expect(form.textContent).toContain("其他项填好后再请客人出示。可用扫码枪扫客人手机上的退卡码；没有扫码枪时请用短信验证码");
      const code = screen.getByLabelText(CODE);
      const inputs = [...form.querySelectorAll("input")];
      expect(inputs[inputs.length - 1]).toBe(code);
      expect(code.compareDocumentPosition(screen.getByTestId(submit)) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
      fireEvent.change(screen.getByLabelText("退卡原因"), { target: { value: "客人退卡" } });
      const voucher = screen.queryByLabelText("兑付凭证号");
      if (voucher) fireEvent.change(voucher, { target: { value: "VCH-1" } });
      fireEvent.click(screen.getByTestId(submit));
      await waitFor(() => expect(setGlobalError).toHaveBeenCalledWith("请填写短信验证码或动态退卡码"));
      expect(calls.some((c) => c.url.endsWith("refund"))).toBe(false);
      cleanup();
      vi.unstubAllGlobals();
    }
  });

  it("验证码不对：只清空验证码，金额、凭证号、原因还在；换新码再提沿用同一提交编号，办成后不留验证码、撤下页顶报错", async () => {
    const { calls, setGlobalError } = setup(merchantStaff, [merchantCard]);
    const answer = globalThis.fetch;
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const response = await answer(input, init);
      return String(init?.body ?? "").includes("111111") ? new Response(JSON.stringify({ success: false, code: "STATE_CONFLICT",
        detail_code: "STORED_VALUE_REFUND_CODE_INVALID", message: "验证码不正确或已过期，请客人重新出示" }), { status: 409 }) : response;
    }));
    await search(calls);
    await waitFor(() => expect(screen.queryByText("柜台退卡")).not.toBeNull());
    fireEvent.click(screen.getByText("柜台退卡"));
    await typeCode("111111");
    fireEvent.change(screen.getByLabelText("退还本金（元）"), { target: { value: "30" } });
    fireEvent.change(screen.getByLabelText("兑付凭证号"), { target: { value: "VCH-2" } });
    fireEvent.change(screen.getByLabelText("退卡原因"), { target: { value: "客人到店退卡" } });
    fireEvent.click(screen.getByText("确认柜台退卡"));
    const value = (label: string) => (screen.queryByLabelText(label) as HTMLInputElement | null)?.value;
    await waitFor(() => expect(value(CODE)).toBe(""));
    expect(setGlobalError).toHaveBeenLastCalledWith(expect.stringContaining("验证码不正确或已过期，请客人重新出示"));
    expect([value("退还本金（元）"), value("兑付凭证号"), value("退卡原因")]).toEqual(["30", "VCH-2", "客人到店退卡"]);
    await typeCode("222222");
    fireEvent.click(screen.getByText("确认柜台退卡"));
    const sent = () => calls.filter((c) => c.url.endsWith("/counter-refund")).map((c) => c.body);
    await waitFor(() => expect(sent()).toHaveLength(2));
    expect(sent().map((b) => b?.verification_code)).toEqual(["111111", "222222"]);
    expect(sent()[0]?.idempotency_key).toBeTruthy();
    expect(sent()[1]?.idempotency_key).toBe(sent()[0]?.idempotency_key);
    await waitFor(() => expect(screen.getByRole("status").textContent).toContain("柜台退卡已办理"));
    expect(setGlobalError).toHaveBeenLastCalledWith(null);
    await waitFor(() => expect(screen.queryByTestId("stored-value-counter-refund-form")).toBeNull());
    fireEvent.click(screen.getByText("柜台退卡"));
    await waitFor(() => expect(value(CODE)).toBe(""));
    expect(document.body.textContent).not.toContain("222222");
  });

  it("给客人发短信验证码：请求带项目、商户与提交编号，提示已发到掩码手机号并撤下页顶报错", async () => {
    const { calls, setGlobalError } = setup(merchantStaff, [{ ...merchantCard, project_id: "prj_a" }], undefined,
      { phone_masked: "139****1234", requested_at: "2026-11-06T02:00:00Z" });
    await search(calls);
    await waitFor(() => expect(screen.queryByText("柜台退卡")).not.toBeNull());
    fireEvent.click(screen.getByText("柜台退卡"));
    await waitFor(() => expect(screen.queryByText("给客人发短信验证码")).not.toBeNull());
    fireEvent.change(screen.getByLabelText("退卡原因"), { target: { value: "客人到店退卡" } });
    setGlobalError.mockClear();
    fireEvent.click(screen.getByText("给客人发短信验证码"));
    await waitFor(() => expect(callTo(calls, "/api/v1/loyalty/stored-value/cus_1/refund-code")?.body)
      .toMatchObject({ project_id: "prj_a", merchant_id: "mch_1" }));
    expect(callTo(calls, "/api/v1/loyalty/stored-value/cus_1/refund-code")?.body?.idempotency_key).toBeTruthy();
    await waitFor(() => expect(screen.queryByRole("status")?.textContent).toBe("已发到客人手机（139****1234）"));
    expect(setGlobalError.mock.calls).toEqual([[null]]);
    expect((screen.getByLabelText("退卡原因") as HTMLInputElement).value).toBe("客人到店退卡");
  });

  it("账户关闭待退的卡只提示用短信验证码", async () => {
    const { calls } = setup(merchantStaff, [pendingCard]);
    await search(calls);
    await waitFor(() => expect(screen.queryByText("柜台退卡")).not.toBeNull());
    fireEvent.click(screen.getByText("柜台退卡"));
    await waitFor(() => expect(screen.queryByTestId("stored-value-counter-refund-form")?.textContent ?? "")
      .toContain("该客人账户已关闭，请用短信验证码"));
    expect(screen.getByTestId("stored-value-counter-refund-form").textContent).not.toContain("扫码枪");
  });

  it("有账户关闭待退事项的商户卡：退还本金锁定为全部本金、同时销卡已勾选", async () => {
    const { calls } = setup(merchantStaff, [pendingCard]);
    await search(calls);
    await waitFor(() => expect(screen.getByText("柜台退卡")).toBeTruthy());
    fireEvent.click(screen.getByText("柜台退卡"));
    await waitFor(() => expect(screen.getByLabelText("退还本金（元）")).toBeTruthy());
    const amount = screen.getByLabelText("退还本金（元）") as HTMLInputElement;
    expect(amount.value).toBe("40.00");
    expect(amount.disabled).toBe(true);
    const close = screen.getByLabelText("同时销卡") as HTMLInputElement;
    expect(close.checked).toBe(true);
    expect(close.disabled).toBe(true);
    // 第十八批 EC 段第 467 条 467-R4（BSM:833「实际退款成功才结清」）：实退直接写登记金额，不按各笔规则再算，也不列各笔。
    const form = screen.getByTestId("stored-value-counter-refund-form");
    expect(form.textContent).toContain("实退 32.00 元");
    expect(screen.queryByLabelText("各笔充值的退款规则")).toBeNull();
  });

  // 第十八批 EC 段第 467 条 467-R4（ENUM:86「每笔充值固化当时的……退款规则版本。」；裁决 87「规则管新账，旧账逐笔改」）：商户卡按各笔充值当时的规则退，
  // 页面列出各笔、实退额与后端同一算法。
  const toCounterForm = async (calls: Call[]) => {
    await search(calls);
    await waitFor(() => expect(screen.queryByText("柜台退卡")).not.toBeNull());
    fireEvent.click(screen.getByText("柜台退卡"));
    await waitFor(() => expect(screen.queryByTestId("stored-value-counter-refund-form")).not.toBeNull());
    return screen.getByTestId("stored-value-counter-refund-form");
  };

  it("两笔充值规则不同：列出各笔，默认退全部可退本金，实退按各笔规则合计；改退一部分按比例算", async () => {
    const { calls } = setup(merchantStaff, [{ ...merchantCard, principal_cent: 200000, refundable_principal_cent: 200000,
      full_refund_payout_cent: 130000, refund_batches: [batch(100000, true, 8000), batch(100000, true, 5000)] }]);
    const form = await toCounterForm(calls);
    await waitFor(() => expect(screen.queryByTestId("stored-value-refund-table")?.textContent ?? "").toContain("按各笔充值当时的规则退"));
    await waitFor(() => expect(form.textContent).toContain("实退 1300.00 元"));
    const rows = screen.getByLabelText("各笔充值的退款规则").querySelectorAll("li");
    expect(rows).toHaveLength(2);
    expect(rows[0]?.textContent).toContain("剩余本金 1000.00 元，可退 80%");
    expect(rows[1]?.textContent).toContain("剩余本金 1000.00 元，可退 50%");
    expect((screen.getByLabelText("退还本金（元）") as HTMLInputElement).value).toBe("2000.00");
    expect((screen.getByLabelText("同时销卡") as HTMLInputElement).disabled).toBe(false);
    fireEvent.change(screen.getByLabelText("退还本金（元）"), { target: { value: "1000" } });
    expect(form.textContent).toContain("实退 650.00 元");
  });

  it("有不可退的一笔：最多退可退本金，同时销卡变灰并写明原因", async () => {
    const { calls, setGlobalError } = setup(merchantStaff, [{ ...merchantCard, principal_cent: 200000, refundable_principal_cent: 100000,
      full_refund_payout_cent: 100000, refund_batches: [batch(100000, true, 10000), batch(100000, false, 0)] }]);
    const form = await toCounterForm(calls);
    await waitFor(() => expect((screen.getByLabelText("退还本金（元）") as HTMLInputElement).value).toBe("1000.00"));
    expect(form.textContent).toContain("剩余本金 1000.00 元，不可退");
    expect((screen.getByLabelText("同时销卡") as HTMLInputElement).disabled).toBe(true);
    expect(form.textContent).toContain("有不可退的本金，不能销卡");
    fireEvent.change(screen.getByLabelText("退还本金（元）"), { target: { value: "2000" } });
    fireEvent.click(screen.getByText("确认柜台退卡"));
    await waitFor(() => expect(setGlobalError).toHaveBeenCalledWith("退还本金须大于 0 且不超过可退本金 1000.00 元"));
    expect(calls.some((c) => c.url.includes("counter-refund"))).toBe(false);
  });

  it("没有可退本金的商户卡不给柜台退卡：还有本金的写发卡商户不允许，已没有本金的写没有可退本金", async () => {
    const none = { refund_allowed: false, refundable_principal_cent: 0, full_refund_payout_cent: 0 };
    const { calls } = setup(merchantStaff, [{ ...merchantCard, ...none, refund_batches: [batch(4000, false, 0)] },
      { ...merchantCard, ...none, account_id: "svacc_m0", principal_cent: 0, refund_batches: [] }]);
    await search(calls);
    await waitFor(() => expect(screen.queryByTestId("stored-value-refund-table")?.textContent ?? "").toContain("没有可退本金"));
    expect(screen.queryAllByText("发卡商户不允许退款")).toHaveLength(2);
    expect(screen.queryByText("柜台退卡")).toBeNull();
  });

  it("不挂商户的账号看商户卡只提示由发卡商户退款，没有柜台退卡入口", async () => {
    const { calls } = setup(projectStaff, [merchantCard]);
    await search(calls);
    await waitFor(() => expect(screen.getByText("商户卡由发卡商户退款")).toBeTruthy());
    expect(screen.queryByText("柜台退卡")).toBeNull();
  });

  // 第十八批 BC 段第 365 条 365-R1（BSM:833「账户可冻结/解冻。」；ENUM:86「余额管理与退款均由长沙项目公司负责」）：冻结、解冻入口在本页，分支同退卡。
  const BOTH = ["customer.stored_value.refund", "customer.stored_value.freeze"];

  // 第十八批 EC 段第 638 条（看-26 落实句「冻结、解冻客人通用卡必须填原因并经批准。」；规矩 36、48）、第 464 条（PGM:303 重复提交返回第一次的结果）。
  const FREEZE_PATH = "/api/v1/loyalty/stored-value/cus_1/freeze";
  const freezeButton = () => screen.queryByTestId("stored-value-freeze-svacc_g") as HTMLButtonElement | null;
  const pendingFreeze = { request_id: "svfr_1", action: "freeze", status: "pending_approval", reason: "客人报失", mine: true, decision_comment: null };
  const freezeResult = (requestStatus: string | null) => ({ account_id: "svacc_g", account_status: "active", request_id: "svfr_1",
    request_status: requestStatus, review_id: "review_1" });

  it("冻结通用卡：不填原因不发请求，填后带原因与提交编号，提示等直接上级批准并重新查卡", async () => {
    const { calls } = setup(projectStaff, [general], BOTH, freezeResult("pending_approval"));
    await search(calls);
    await waitFor(() => expect(freezeButton()?.disabled).toBe(false));
    fireEvent.click(freezeButton()!);
    await waitFor(() => expect(screen.queryByTestId("stored-value-freeze-form")).not.toBeNull());
    fireEvent.click(screen.getByTestId("stored-value-freeze-submit"));
    await waitFor(() => expect(screen.queryByTestId("stored-value-freeze-form-error")?.textContent).toBe("请填写原因"));
    expect(callTo(calls, FREEZE_PATH)).toBeUndefined();
    fireEvent.change(screen.getByLabelText("冻结原因"), { target: { value: "客人报失" } });
    fireEvent.click(screen.getByTestId("stored-value-freeze-submit"));
    await waitFor(() => expect(callTo(calls, FREEZE_PATH)?.body).toMatchObject({ project_id: "prj_a", merchant_id: null, reason: "客人报失" }));
    expect(callTo(calls, FREEZE_PATH)?.body?.idempotency_key).toBeTruthy();
    await waitFor(() => expect(screen.queryByText("已提交，等直接上级批准")).not.toBeNull());
    await waitFor(() => expect(calls.filter((c) => c.url.endsWith(LOOKUP)).length).toBe(2));
    expect(screen.queryByTestId("stored-value-freeze-form")).toBeNull();
  });

  it("最高权限本人提交当场生效，提示已生效", async () => {
    const { calls } = setup(projectStaff, [{ ...general, status: "frozen" }], BOTH, freezeResult("approved"));
    await search(calls);
    await waitFor(() => expect(screen.queryByTestId("stored-value-unfreeze-svacc_g")).not.toBeNull());
    fireEvent.click(screen.getByTestId("stored-value-unfreeze-svacc_g"));
    await waitFor(() => expect(screen.queryByLabelText("解冻原因")).not.toBeNull());
    fireEvent.change(screen.getByLabelText("解冻原因"), { target: { value: "客人找回" } });
    fireEvent.click(screen.getByTestId("stored-value-freeze-submit"));
    await waitFor(() => expect(callTo(calls, "/api/v1/loyalty/stored-value/cus_1/unfreeze")?.body).toMatchObject({ reason: "客人找回" }));
    await waitFor(() => expect(screen.queryByText("已生效")).not.toBeNull());
  });

  it("提交没收到结果再点一次：同一内容沿用同一提交编号", async () => {
    const { calls } = setup(projectStaff, [general], BOTH);
    const answer = globalThis.fetch;
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const response = await answer(input, init);
      if (String(input).endsWith(FREEZE_PATH)) throw new Error("网络中断");
      return response;
    }));
    await search(calls);
    await waitFor(() => expect(freezeButton()?.disabled).toBe(false));
    fireEvent.click(freezeButton()!);
    await waitFor(() => expect(screen.queryByLabelText("冻结原因")).not.toBeNull());
    fireEvent.change(screen.getByLabelText("冻结原因"), { target: { value: "客人报失" } });
    fireEvent.click(screen.getByTestId("stored-value-freeze-submit"));
    await waitFor(() => expect(calls.filter((c) => c.url.endsWith(FREEZE_PATH))).toHaveLength(1));
    await waitFor(() => { fireEvent.click(screen.getByTestId("stored-value-freeze-submit")); expect(calls.filter((c) => c.url.endsWith(FREEZE_PATH)).length).toBeGreaterThan(1); });
    const keys = calls.filter((c) => c.url.endsWith(FREEZE_PATH)).map((c) => c.body?.idempotency_key);
    expect(keys[0]).toBeTruthy();
    expect(new Set(keys).size).toBe(1);
  });

  it("冻结提交被拒：原因写在弹窗里，弹窗不关；关掉重开不留上次的报错", async () => {
    const { calls, setGlobalError } = setup(projectStaff, [general], BOTH);
    const answer = globalThis.fetch;
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const response = await answer(input, init);
      return String(input).endsWith(FREEZE_PATH) ? new Response(JSON.stringify({ success: false, code: "STATE_CONFLICT",
        detail_code: "STORED_VALUE_FREEZE_REQUEST_PENDING", message: "该卡已有待审批的冻结或解冻申请" }), { status: 409 }) : response;
    }));
    await search(calls);
    await waitFor(() => expect(freezeButton()?.disabled).toBe(false));
    fireEvent.click(freezeButton()!);
    await waitFor(() => expect(screen.queryByLabelText("冻结原因")).not.toBeNull());
    fireEvent.change(screen.getByLabelText("冻结原因"), { target: { value: "客人报失" } });
    fireEvent.click(screen.getByTestId("stored-value-freeze-submit"));
    const formError = () => screen.queryByTestId("stored-value-freeze-form-error")?.textContent;
    await waitFor(() => expect(formError() ?? "").toContain("该卡已有待审批的冻结或解冻申请"));
    expect(setGlobalError).not.toHaveBeenCalledWith(expect.any(String));
    fireEvent.click(screen.getByTestId("stored-value-freeze-form-cancel"));
    fireEvent.click(freezeButton()!);
    await waitFor(() => expect(screen.queryByTestId("stored-value-freeze-form")).not.toBeNull());
    expect(formError()).toBeUndefined();
  });

  it("待审批的卡写冻结待审批、按钮变灰写明原因；本人提交的才能撤回，撤回带提交编号", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const mine = setup(projectStaff, [{ ...general, freeze_request: pendingFreeze }], BOTH, freezeResult("withdrawn"));
    await search(mine.calls);
    await waitFor(() => expect(screen.queryByTestId("stored-value-refund-table")?.textContent ?? "").toContain("冻结待审批"));
    expect(freezeButton()?.disabled).toBe(true);
    expect(screen.queryByText("已有待审批的申请")).not.toBeNull();
    fireEvent.click(screen.getByText("撤回申请"));
    await waitFor(() => expect(callTo(mine.calls, "/api/v1/loyalty/stored-value/freeze-requests/svfr_1/withdraw")?.body?.idempotency_key).toBeTruthy());
    await waitFor(() => expect(screen.queryByText("已撤回申请")).not.toBeNull());
    cleanup();
    vi.unstubAllGlobals();

    const other = setup(projectStaff, [{ ...general, status: "frozen", freeze_request: { ...pendingFreeze, action: "unfreeze", mine: false } }], BOTH);
    await search(other.calls);
    await waitFor(() => expect(screen.queryByTestId("stored-value-refund-table")?.textContent ?? "").toContain("解冻待审批"));
    expect(screen.queryByText("撤回申请")).toBeNull();
  });

  it("被驳回的写出驳回意见，可以重新申请", async () => {
    const { calls } = setup(projectStaff, [{ ...general, freeze_request: { ...pendingFreeze, status: "rejected", decision_comment: "没核实到报失" } }], BOTH);
    await search(calls);
    await waitFor(() => expect(screen.queryByTestId("stored-value-refund-table")?.textContent ?? "").toContain("冻结申请被驳回，驳回意见：没核实到报失"));
    expect(freezeButton()?.disabled).toBe(false);
  });

  it("商户卡冻结照旧确认后当场生效，不要求原因", async () => {
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    const { calls } = setup(merchantStaff, [merchantCard], BOTH, { ...freezeResult(null), account_status: "frozen", request_id: null, review_id: null });
    await search(calls);
    await waitFor(() => expect(screen.queryByTestId("stored-value-freeze-svacc_m")).not.toBeNull());
    fireEvent.click(screen.getByTestId("stored-value-freeze-svacc_m"));
    await waitFor(() => expect(callTo(calls, FREEZE_PATH)?.body?.idempotency_key).toBeTruthy());
    expect(callTo(calls, FREEZE_PATH)?.body).toMatchObject({ merchant_id: "mch_1" });
    expect(String(confirm.mock.calls[0]?.[0])).toContain("冻结后该卡暂停消费，解冻前不能使用");
    await waitFor(() => expect(calls.filter((c) => c.url.endsWith(LOOKUP)).length).toBe(2));
    await waitFor(() => expect(screen.getByRole("status").textContent).toContain("已冻结"));
  });

  // 638-R4：冻结的通用卡先解冻再退卡；商户卡退清销卡时一并解除冻结，照旧可退。
  it("冻结的通用卡办理退卡变灰并写明先解冻；冻结的商户卡照旧可退", async () => {
    const first = setup(projectStaff, [{ ...general, status: "frozen" }], BOTH);
    await search(first.calls);
    await waitFor(() => expect((screen.queryByText("办理退卡") as HTMLButtonElement | null)?.disabled).toBe(true));
    expect(screen.queryByText("卡已冻结，先办理解冻")).not.toBeNull();
    cleanup();
    vi.unstubAllGlobals();

    const second = setup(merchantStaff, [{ ...merchantCard, status: "frozen" }], BOTH);
    await search(second.calls);
    await waitFor(() => expect((screen.queryByText("柜台退卡") as HTMLButtonElement | null)?.disabled).toBe(false));
  });

  it("已冻结的通用卡显示解冻；带账户关闭待退事项的商户卡不显示解冻", async () => {
    const first = setup(projectStaff, [{ ...general, status: "frozen" }], BOTH);
    await search(first.calls);
    await waitFor(() => expect(screen.queryByText("解冻")).toBeTruthy());
    expect(screen.queryByText("冻结")).toBeNull();
    cleanup();
    vi.unstubAllGlobals();

    const second = setup(merchantStaff, [pendingCard], BOTH);
    await search(second.calls);
    await waitFor(() => expect(screen.getByText("柜台退卡")).toBeTruthy());
    expect(screen.queryByText("解冻")).toBeNull();
    expect(screen.queryByText("冻结")).toBeNull();
  });

  // 第十八批 CS 段第 448 条 448-R1（PGM:303 末句「同一次操作重复提交时，返回第一次的结果并提示已完成。」）：退卡重复提交拿回第一次的结果时
  // 顶部提示已完成；退卡后按手机号重查卡是查询、不是下一次提交，不撤下提示（修复前重查卡把提示立刻撤下）。
  it("退卡重复提交拿回第一次的结果：提示已完成，随后按手机号重查卡不撤下提示", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const calls: Call[] = [];
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      calls.push({ url, method: init?.method ?? "GET", body: init?.body ? JSON.parse(String(init.body)) as Record<string, unknown> : null });
      if (url.endsWith(LOOKUP)) return new Response(JSON.stringify({ success: true, code: "OK", data: [general] }));
      return new Response(JSON.stringify({ success: true, code: "OK", message: "该操作已完成（重复提交，返回首次结果）",
        data: { id: "svtxn_1", txn_type: "refund", amount_cent: -5000 }, replayed: true }));
    }));
    render(
      <>
        <ReplayedNotice />
        <StoredValueRefundPage api={new AdminApi("test")} user={projectStaff} setActionResult={vi.fn()} setGlobalError={vi.fn()}
          effectivePermissions={{ status: "ready", value: { grants: ["customer.stored_value.refund"], denies: [], wildcard: false } }} />
      </>,
    );
    await search(calls);
    await waitFor(() => expect(screen.getByText("办理退卡")).toBeTruthy());
    fireEvent.click(screen.getByText("办理退卡"));
    await waitFor(() => expect(screen.getByLabelText("退卡原因")).toBeTruthy());
    fireEvent.change(screen.getByLabelText("退卡原因"), { target: { value: "客人到服务台退卡" } });
    await typeCode("svrf_1");
    fireEvent.click(screen.getByText("退卡"));
    await waitFor(() => expect(calls.filter((c) => c.url.endsWith(LOOKUP)).length).toBe(2));
    expect(callTo(calls, "/api/v1/loyalty/stored-value/cus_1/refund")).toBeTruthy();
    expect(screen.queryByTestId("replayed-notice")?.textContent ?? "").toContain("该操作已完成（重复提交，返回首次结果）");
  });
});
