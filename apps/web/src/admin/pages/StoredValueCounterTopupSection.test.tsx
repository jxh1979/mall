// 文件版本：V0.03
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { StoredValueRefundPage } from "./StoredValueRefundPage";
import { AdminApi } from "../client/adminClient";
import type { AdminUser } from "../types";

// 第十八批 CT 段第 424 条 424-R4（BSM:833 第十八批裁决 79 新句「商户级卡的发行、充值……由发卡商户自行办理」「商户级卡是否可退、退多少比例由发卡商户
// 自设规则（可设为不可退）」；BSM:1066、ENUM:107「现金（记收款人）、POS（记流水号+收款人）」；ENUM:86「……须在客人充值之前告知」；PGM:303）：
// 储值开卡与退卡页的「柜台开卡充值」。假响应走真实客户端（文本体、蛇形键）。
// 第十八批裁决 105：A3 不挂商户的账号办综合体通用卡（先选综合体再读规则，提交带综合体）；D1 手机号未注册显示后端原话；D6「＋柜台开卡充值」→ 分步弹窗 →
// 确认页核对 → 确认提交（BSM:581～582）；D7 进开卡区即知发卡状态；D8 写明当前充值赠送；判-7 酒吧商户不出开卡区。
const RULES = "/api/v1/loyalty/stored-value/counter-topup-rules";
const TOPUP = "/api/v1/loyalty/stored-value/counter-topup";
const PROJECTS = "/api/v1/loyalty/stored-value/counter-topup-projects";
const LOOKUP = "/api/v1/loyalty/stored-value/refund-cards/lookup";
const TOPUP_CODE = "customer.stored_value.topup";
const REFUND_CODE = "customer.stored_value.refund";
const FREEZE_CODE = "customer.stored_value.freeze";
const REFUND_TEXT = "退卡只退未消费的本金，赠送金不退现、未使用部分按活动规则作废或收回。";
const CUSTOMER_NOT_FOUND = "该手机号未注册会员或账户不可用，请客人先在客人端注册";
const merchantStaff: AdminUser = { id: "u2", username: "u2", accountType: "staff", organizationId: "prj_a", merchantId: "mch_1" };
const projectStaff: AdminUser = { id: "u1", username: "u1", accountType: "staff", organizationId: "prj_a", merchantId: null };
const rulesBody = { card_scope: "merchant", project_id: null, merchant_id: "mch_1", bonus_bps: 2000, consume_order: "principal_first",
  consume_order_text: "先扣本金、后扣赠送金", bonus_rule_text: "每笔充值拆为本金与赠送金两段分别记账。",
  refund_rule_text: REFUND_TEXT, refund_allowed: true, refund_ratio_bps: 10000, issuance_status: "issuable" };
const generalRules = { ...rulesBody, card_scope: "general", project_id: "prj_a", merchant_id: null, bonus_bps: 1500, issuance_status: null };
const txn = { id: "svtxn_1", account_id: "svacc_m", customer_id: "cus_1", txn_type: "topup", amount_cent: 12000, principal_cent: 10000,
  bonus_cent: 2000, balance_after_cent: 12000 };

type Call = { url: string; method: string; body: Record<string, unknown> | null };
type Options = { rules?: Record<string, unknown>; rulesFail?: boolean; topupNetworkFailOnce?: boolean; projects?: unknown[];
  topupError?: { status: number; body: Record<string, unknown> } };

function setup(user: AdminUser, grants: string[] = [TOPUP_CODE], options: Options = {}) {
  const calls: Call[] = [];
  let networkFailures = options.topupNetworkFailOnce ? 1 : 0;
  const ok = (data: unknown) => new Response(JSON.stringify({ success: true, code: "OK", data }));
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const path = url.split("?")[0] ?? url;
    calls.push({ url, method: init?.method ?? "GET", body: init?.body ? JSON.parse(String(init.body)) as Record<string, unknown> : null });
    if (path.endsWith(RULES)) {
      if (options.rulesFail) return new Response(JSON.stringify({ success: false, code: "STATE_CONFLICT", message: "服务异常" }), { status: 500 });
      return ok(options.rules ?? rulesBody);
    }
    if (path.endsWith(PROJECTS)) return ok({ items: options.projects ?? [] });
    if (path.endsWith(TOPUP)) {
      if (networkFailures > 0) {
        networkFailures -= 1;
        throw new TypeError("Failed to fetch");
      }
      if (options.topupError) return new Response(JSON.stringify(options.topupError.body), { status: options.topupError.status });
    }
    return ok(path.endsWith(LOOKUP) ? [] : txn);
  }));
  const setGlobalError = vi.fn();
  render(<StoredValueRefundPage api={new AdminApi("test")} user={user} setActionResult={vi.fn()} setGlobalError={setGlobalError}
    effectivePermissions={{ status: "ready", value: { grants, denies: [], wildcard: false } }} />);
  return { calls, setGlobalError };
}

const rulesText = () => screen.queryByTestId("stored-value-counter-topup-rules")?.textContent ?? "";
const topups = (calls: Call[]) => calls.filter((c) => c.url.endsWith(TOPUP));
const rulesCalls = (calls: Call[]) => calls.filter((c) => c.url.includes(RULES));
const openButton = () => screen.queryByTestId("stored-value-counter-topup-open") as HTMLButtonElement | null;
const submitButton = () => screen.queryByTestId("stored-value-counter-topup-submit") as HTMLButtonElement | null;
const flowText = (suffix: string) => screen.queryByTestId(`stored-value-counter-topup-flow${suffix}`)?.textContent ?? "";
const sectionTitle = () => screen.queryByTestId("stored-value-counter-topup")?.querySelector("h3")?.textContent;

async function openFlow() {
  await waitFor(() => expect(openButton()?.disabled).toBe(false));
  fireEvent.click(openButton()!);
  await waitFor(() => expect(screen.queryByTestId("stored-value-counter-topup-flow")).not.toBeNull());
}

function fill(phone: string, amount: string, method: string, posNo?: string) {
  fireEvent.change(screen.getByLabelText("开卡充值手机号"), { target: { value: phone } });
  fireEvent.change(screen.getByLabelText("充值金额（元）"), { target: { value: amount } });
  fireEvent.change(screen.getByLabelText("收款方式"), { target: { value: method } });
  if (posNo !== undefined) fireEvent.change(screen.getByLabelText("POS 流水号"), { target: { value: posNo } });
}

async function toConfirm() {
  fireEvent.click(screen.getByTestId("stored-value-counter-topup-flow-next"));
  await waitFor(() => expect(screen.queryByTestId("stored-value-counter-topup-flow-summary")).not.toBeNull());
}

describe("储值开卡与退卡页 · 柜台开卡充值", () => {
  afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); });

  it("老板不能打开柜台充值，仍能读取规则与办理记录", async () => {
    const reason = "商户老板不办理柜台充值，已发生错充请走正常退卡流程。";
    const { calls } = setup(merchantStaff, [TOPUP_CODE, REFUND_CODE], { rules: { ...rulesBody, counter_topup_blocked_reason: reason } });
    await waitFor(() => expect(screen.getByTestId("stored-value-counter-topup-issuance").textContent).toBe(reason));
    const open = screen.getByTestId("stored-value-counter-topup-open") as HTMLButtonElement;
    expect(open.disabled).toBe(true);
    fireEvent.click(open);
    expect(topups(calls)).toHaveLength(0);
    expect(calls.some((c) => c.url.endsWith("/counter-topups/mine"))).toBe(true);
    expect(calls.some((c) => c.url.endsWith("/counter-topup-corrections/candidates"))).toBe(true);
  });

  it("商户账号：标题写本店商户卡，读规则不带综合体，写明本店当前充值赠送，正常可发卡时不出发卡提示", async () => {
    const { calls } = setup(merchantStaff);
    await waitFor(() => expect(rulesText()).toContain("先扣本金、后扣赠送金"));
    expect(rulesText()).toContain("充值前请向客人说明");
    expect(sectionTitle()).toBe("柜台开卡充值 · 本店商户卡");
    expect(screen.queryByTestId("stored-value-counter-topup-bonus")?.textContent).toBe("本店当前充值赠送 20%（充 100 元送 20 元）");
    expect(rulesCalls(calls)).toHaveLength(1);
    expect(rulesCalls(calls)[0]!.url.endsWith(RULES)).toBe(true);
    expect(calls.some((c) => c.url.includes(PROJECTS))).toBe(false);
    expect(screen.queryByTestId("stored-value-counter-topup-issuance")).toBeNull();
    expect(openButton()?.disabled).toBe(false);
  });

  it("点「＋柜台开卡充值」分步填写，确认页核对掩码手机号、金额、收款方式与本笔赠送金，确认后现金开卡充值只发一次、手机号走请求体", async () => {
    const { calls, setGlobalError } = setup(merchantStaff);
    await openFlow();
    fill("13900001234", "100", "cash");
    await toConfirm();
    const summary = flowText("-summary");
    expect(summary).toContain("139****1234");
    expect(summary).not.toContain("13900001234");
    expect(summary).toContain("100.00 元");
    expect(summary).toContain("现金");
    expect(summary).not.toContain("POS 流水号");
    expect(summary).toContain("本笔赠送金");
    expect(summary).toContain("20.00 元");
    expect(topups(calls)).toHaveLength(0);
    fireEvent.click(submitButton()!);
    await waitFor(() => expect(screen.queryByTestId("stored-value-counter-topup-done")?.textContent ?? "")
      .toContain("已办理：本金 100.00 元、赠送金 20.00 元，卡内余额 120.00 元"));
    expect(screen.queryByTestId("stored-value-counter-topup-flow")).toBeNull();
    expect(topups(calls)).toHaveLength(1);
    const topup = topups(calls)[0]!;
    expect(topup.method).toBe("POST");
    expect(topup.body).toMatchObject({ phone: "13900001234", amount_cent: 10000, payment_method: "cash" });
    expect(topup.body).not.toHaveProperty("pos_transaction_no");
    expect(topup.body).not.toHaveProperty("project_id");
    expect(typeof topup.body?.idempotency_key).toBe("string");
    expect(calls.some((c) => c.url.endsWith(LOOKUP))).toBe(false);
    expect(setGlobalError).not.toHaveBeenCalled();
  });

  it("选 POS 不填流水号停在本步提示，填后确认页列出 POS 刷卡与流水号、本笔赠送金按赠送比例算，提交带流水号", async () => {
    const { calls } = setup(merchantStaff, [TOPUP_CODE], { rules: { ...rulesBody, bonus_bps: 1000 } });
    await openFlow();
    fill("13800001234", "100", "pos");
    fireEvent.click(screen.getByTestId("stored-value-counter-topup-flow-next"));
    await waitFor(() => expect(flowText("-error")).toBe("请填写 POS 流水号"));
    expect(screen.queryByTestId("stored-value-counter-topup-flow-summary")).toBeNull();
    fireEvent.change(screen.getByLabelText("POS 流水号"), { target: { value: "P1" } });
    await toConfirm();
    const summary = flowText("-summary");
    for (const text of ["138****1234", "100.00", "POS 刷卡", "P1", "本笔赠送金", "10.00 元"]) expect(summary).toContain(text);
    fireEvent.click(submitButton()!);
    await waitFor(() => expect(topups(calls)).toHaveLength(1));
    expect(topups(calls)[0]!.body).toMatchObject({ phone: "13800001234", amount_cent: 10000, payment_method: "pos", pos_transaction_no: "P1" });
  });

  it("手机号未注册：弹窗内显示后端原话，不被通用「数据不存在」盖掉，弹窗留开", async () => {
    const { setGlobalError } = setup(merchantStaff, [TOPUP_CODE], { topupError: { status: 404,
      body: { success: false, code: "NOT_FOUND", detail_code: "CUSTOMER_NOT_FOUND", message: CUSTOMER_NOT_FOUND } } });
    await openFlow();
    fill("13900009999", "100", "cash");
    await toConfirm();
    fireEvent.click(submitButton()!);
    await waitFor(() => expect(flowText("-error")).toBe(CUSTOMER_NOT_FOUND));
    expect(screen.queryByTestId("stored-value-counter-topup-flow")).not.toBeNull();
    expect(setGlobalError).not.toHaveBeenCalled();
  });

  it("充值规则读不到时不许开卡充值", async () => {
    setup(merchantStaff, [TOPUP_CODE], { rulesFail: true });
    await waitFor(() => expect(rulesText()).toContain("充值规则读不到，读到规则后才能充值"));
    expect(openButton()?.disabled).toBe(true);
  });

  it("发卡商户设为不可退时，退卡句写本店不可退，不用通用退卡句", async () => {
    setup(merchantStaff, [TOPUP_CODE], { rules: { ...rulesBody, refund_allowed: false, refund_ratio_bps: 0 } });
    await waitFor(() => expect(rulesText()).toContain("本店储值卡不可退"));
    expect(rulesText()).not.toContain("退卡只退未消费的本金");
  });

  it("发卡商户按比例退时，退卡句写本店规则的比例", async () => {
    setup(merchantStaff, [TOPUP_CODE], { rules: { ...rulesBody, refund_ratio_bps: 8000 } });
    await waitFor(() => expect(rulesText()).toContain("退卡按本店规则退回未消费本金的 80%，赠送金不退现"));
  });

  it("进开卡区即知发卡状态：本店未开通发卡、平台方合计持股过半各写明原因，开卡充值按钮变灰", async () => {
    for (const [status, text] of [["issuance_disabled", "本店未开通商户卡发卡"], ["platform_majority", "平台方合计持股过半，不得发行商户级卡"]]) {
      setup(merchantStaff, [TOPUP_CODE], { rules: { ...rulesBody, issuance_status: status } });
      await waitFor(() => expect(screen.queryByTestId("stored-value-counter-topup-issuance")?.textContent).toBe(text));
      expect(openButton()?.disabled).toBe(true);
      cleanup();
      vi.unstubAllGlobals();
    }
  });

  it("写明当前充值赠送：商户卡未设赠送写本店当前无充值赠送，通用卡写该综合体", async () => {
    const cases: Array<[AdminUser, Record<string, unknown>, string]> = [
      [merchantStaff, { ...rulesBody, bonus_bps: 0 }, "本店当前无充值赠送"],
      [projectStaff, generalRules, "该综合体当前充值赠送 15%（充 100 元送 15 元）"],
      [projectStaff, { ...generalRules, bonus_bps: 0 }, "该综合体当前无充值赠送"],
    ];
    for (const [user, rules, text] of cases) {
      setup(user, [TOPUP_CODE], { rules, projects: [{ project_id: "prj_a", project_name: "长沙综合体" }] });
      await waitFor(() => expect(screen.queryByTestId("stored-value-counter-topup-bonus")?.textContent).toBe(text));
      cleanup();
      vi.unstubAllGlobals();
    }
  });

  it("酒吧商户不发行商户级卡：读到规则后开卡区与本人办理列表都不出", async () => {
    const { calls } = setup(merchantStaff, [TOPUP_CODE], { rules: { ...rulesBody, issuance_status: "bar_merchant" } });
    await waitFor(() => expect(rulesCalls(calls)).toHaveLength(1));
    await waitFor(() => expect(screen.queryByTestId("stored-value-counter-topup")).toBeNull());
    expect(screen.queryByTestId("stored-value-counter-topup-reversals")).toBeNull();
  });

  it("不挂商户的账号持充值码办综合体通用卡：只有一个可办综合体时自动选中，读该综合体规则，退卡句用通用原句，提交带综合体", async () => {
    const { calls } = setup(projectStaff, [TOPUP_CODE, REFUND_CODE],
      { rules: generalRules, projects: [{ project_id: "prj_a", project_name: "长沙综合体" }] });
    await waitFor(() => expect(rulesText()).toContain(REFUND_TEXT));
    expect(sectionTitle()).toBe("柜台开卡充值 · 综合体通用卡");
    expect((screen.getByLabelText("办理综合体") as HTMLSelectElement).value).toBe("prj_a");
    expect(rulesCalls(calls)).toHaveLength(1);
    expect(rulesCalls(calls)[0]!.url.endsWith(`${RULES}?project_id=prj_a`)).toBe(true);
    expect(rulesText()).not.toContain("本店规则");
    expect(screen.queryByTestId("stored-value-counter-topup-issuance")).toBeNull();
    expect(screen.queryByLabelText("客人手机号")).not.toBeNull();
    await openFlow();
    fill("13900001234", "50", "cash");
    await toConfirm();
    fireEvent.click(submitButton()!);
    await waitFor(() => expect(topups(calls)).toHaveLength(1));
    expect(topups(calls)[0]!.body).toMatchObject({ phone: "13900001234", amount_cent: 5000, payment_method: "cash", project_id: "prj_a" });
  });

  it("不挂商户的账号可办多个综合体时须先选综合体，选后才读规则、才可开卡充值", async () => {
    const { calls } = setup(projectStaff, [TOPUP_CODE], { rules: { ...generalRules, project_id: "prj_b" },
      projects: [{ project_id: "prj_a", project_name: "长沙综合体" }, { project_id: "prj_b", project_name: "株洲综合体" }] });
    await waitFor(() => expect(screen.queryAllByRole("option").map((o) => o.textContent)).toContain("株洲综合体"));
    expect((screen.getByLabelText("办理综合体") as HTMLSelectElement).value).toBe("");
    expect(rulesCalls(calls)).toHaveLength(0);
    expect(openButton()?.disabled).toBe(true);
    fireEvent.change(screen.getByLabelText("办理综合体"), { target: { value: "prj_b" } });
    await waitFor(() => expect(rulesCalls(calls).map((c) => c.url.endsWith(`${RULES}?project_id=prj_b`))).toEqual([true]));
    await waitFor(() => expect(openButton()?.disabled).toBe(false));
  });

  // 424-D9（J424-124 推出项，同 18CX 第 451 条「没有权限的人看到的按钮是灰的，提示无权限，不藏」，规矩 36）：不持充值码的商户员工照常看到开卡区，
  // 开卡充值按钮变灰并提示无权限；不读充值规则、可办综合体与本人办理列表。
  it("只持退卡码的商户员工：开卡区标题照常显示、开卡充值按钮变灰提示无权限，不读规则与本人办理列表", async () => {
    const { calls } = setup(merchantStaff, [REFUND_CODE]);
    await waitFor(() => expect(sectionTitle()).toBe("柜台开卡充值 · 本店商户卡"));
    expect(openButton()?.disabled).toBe(true);
    expect(openButton()?.getAttribute("title")).toBe("当前账号无此操作权限");
    expect(screen.queryByTestId("stored-value-counter-topup-rules")).toBeNull();
    expect(screen.queryByTestId("stored-value-counter-topup-reversals")).toBeNull();
    expect(calls.some((c) => c.url.includes("/counter-topup"))).toBe(false);
  });

  // 424-D9（J424-124）：只持充值码的员工照常看到按手机号查卡，查询按钮变灰并提示无权限，不发查卡请求。
  it("只持充值码的商户员工：按手机号查卡照常显示、查询按钮变灰提示无权限，不发查卡请求", async () => {
    const { calls } = setup(merchantStaff, [TOPUP_CODE]);
    await waitFor(() => expect(screen.queryByLabelText("客人手机号")).not.toBeNull());
    const query = screen.getByText("查询") as HTMLButtonElement;
    expect(query.disabled).toBe(true);
    expect(query.getAttribute("title")).toBe("当前账号无此操作权限");
    fireEvent.change(screen.getByLabelText("客人手机号"), { target: { value: "13900001234" } });
    fireEvent.click(query);
    await waitFor(() => expect(rulesText()).toContain("先扣本金、后扣赠送金"));
    expect(calls.some((c) => c.url.endsWith(LOOKUP))).toBe(false);
  });

  // 424-D9（J424-124）：不挂商户、只持退卡码的员工（服务台办通用卡退卡）同样照常看到开卡区、按钮变灰；不读可办综合体、规则与本人办理列表，不报错。
  it("只持退卡码的不挂商户员工：开卡区标题照常显示、开卡充值按钮变灰提示无权限，不读可办综合体、规则与本人办理列表", async () => {
    const { calls, setGlobalError } = setup(projectStaff, [REFUND_CODE]);
    await waitFor(() => expect(sectionTitle()).toBe("柜台开卡充值 · 综合体通用卡"));
    expect(openButton()?.disabled).toBe(true);
    expect(openButton()?.getAttribute("title")).toBe("当前账号无此操作权限");
    expect(screen.queryByLabelText("办理综合体")).toBeNull();
    expect(calls.some((c) => c.url.includes("/counter-topup"))).toBe(false);
    expect(setGlobalError).not.toHaveBeenCalled();
  });

  // 424-D9（J424-124）：查卡持退卡码或冻结码任一即可，只持冻结码的查询按钮可用、点击发查卡请求。
  it("只持冻结码的员工：查询按钮可用，点击发查卡请求", async () => {
    const { calls } = setup(merchantStaff, [FREEZE_CODE]);
    await waitFor(() => expect(screen.queryByLabelText("客人手机号")).not.toBeNull());
    const query = screen.getByText("查询") as HTMLButtonElement;
    expect(query.disabled).toBe(false);
    fireEvent.change(screen.getByLabelText("客人手机号"), { target: { value: "13900001234" } });
    fireEvent.click(query);
    await waitFor(() => expect(calls.filter((c) => c.url.endsWith(LOOKUP))).toHaveLength(1));
  });

  it("首次提交没拿到结果，弹窗内提示、同正文重提沿用同一提交编号", async () => {
    const { calls, setGlobalError } = setup(merchantStaff, [TOPUP_CODE], { topupNetworkFailOnce: true });
    await openFlow();
    fill("13900001234", "80", "cash");
    await toConfirm();
    fireEvent.click(submitButton()!);
    await waitFor(() => expect(flowText("-error")).not.toBe(""));
    await waitFor(() => expect(submitButton()?.disabled).toBe(false));
    fireEvent.click(submitButton()!);
    await waitFor(() => expect(topups(calls)).toHaveLength(2));
    const [first, second] = topups(calls);
    expect(second!.body?.idempotency_key).toBe(first!.body?.idempotency_key);
    expect(setGlobalError).not.toHaveBeenCalled();
  });
});
