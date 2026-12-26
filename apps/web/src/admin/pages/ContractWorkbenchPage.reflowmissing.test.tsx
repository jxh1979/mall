// 文件版本：V0.04
import { cleanup, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { ContractWorkbenchPage } from "./ContractWorkbenchPage";
import { AdminApi } from "../client/adminClient";

// 第 1120 条（ENUM:257、BSM:1348「第三方收银未按约定回流的……」；2026-12-25 操作员答复）：餐饮、零售合同的抽成规则填参照期，出账前说明本月有没有按约定回传。
const contract = (id: string, merchantId: string, mode: string) => ({ id, merchant_id: merchantId, lifecycle_status: "effective", effective_date: "2026-01-01",
  expiry_date: "2027-12-31", commission_mode: "fixed_ratio", project_id: "proj-1", rent_terms: { rent_billing_mode: mode } });
const CONTRACTS = [contract("contract-food1111", "m-food", "turnover_only"), contract("contract-bar22222", "m-bar", "turnover_only"),
  contract("contract-fix33333", "m-food", "fixed_only"), contract("contract-new44444", "m-unlisted", "sum")];
const MERCHANTS = [{ id: "m-food", merchant_name: "测试餐厅", merchant_type: "catering" }, { id: "m-bar", merchant_name: "测试酒吧", merchant_type: "bar" }];

const reply = (data: unknown, status = 200) => new Response(JSON.stringify({ success: status === 200, code: "OK", message: "success", ...(data as object) }),
  { status, headers: { "content-type": "application/json" } });

function mount(grants?: string[]) {
  const posts: { url: string; body: Record<string, unknown> }[] = [];
  const refusals: string[] = [];
  const listings: string[] = [];
  const setGlobalError = vi.fn();
  const setActionResult = vi.fn();
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if (init?.method === "POST") {
      posts.push({ url, body: JSON.parse(String(init.body ?? "{}")) as Record<string, unknown> });
      const refusal = refusals.shift();
      return Promise.resolve(refusal ? reply({ code: "STATE_CONFLICT", message: refusal }, 409) : reply({ data: [{ id: "crb-1" }] }));
    }
    if (url.includes("/platform/merchants")) return Promise.resolve(reply({ data: MERCHANTS }));
    if (url.endsWith("/settlement/config/my-drafts?config_type=turnover_rent_rule")) {
      listings.push(url);
      return Promise.resolve(reply({ data: posts.some((p) => p.url.endsWith("/turnover-rent/rules")) ? [{ id: "trr_1", config_group: "turnover_rent_rule",
        summary: "合同=contract-food1111 规则=一成抽成", updated_by: "u1" }] : [] }));
    }
    return Promise.resolve(reply({ data: url.endsWith("/api/v1/contracts") ? CONTRACTS : [] }));
  }));
  render(<ContractWorkbenchPage api={new AdminApi("t")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }} setActionResult={setActionResult}
    setGlobalError={setGlobalError} effectivePermissions={{ status: "ready", value: { grants: grants ?? [], denies: [], wildcard: !grants } }} navigateTo={vi.fn()} />);
  const sent = (path: string) => posts.filter((p) => p.url.endsWith(path)).map((p) => p.body);
  return { sent, refusals, listings, setGlobalError, setActionResult };
}

const type = (label: string, value: string) => fireEvent.change(screen.getByLabelText(label), { target: { value } });
/** 商户名单到了才知道业态。 */
const ready = () => waitFor(() => expect(screen.queryByTestId("contract-contract-food1111")?.textContent).toContain("测试餐厅"));

function fillRule(merchantId: string) {
  type("提成-合同编号", "contract-food1111");
  type("提成-商户编号", merchantId);
  type("提成-规则名", "一成抽成");
  type("提成档1费率", "10");
  type("抽成比例下限（%）", "5");
  type("抽成比例上限（%）", "15");
  // 规则表单在没点开的页签里，照样渲染。
  fireEvent.click(screen.getByRole("button", { name: "提成生效起", hidden: true }));
  fireEvent.click(within(screen.getByRole("dialog", { name: "提成生效起", hidden: true })).getByRole("button", { name: "1", hidden: true }));
}
const saveRule = () => fireEvent.click(screen.getByTestId("turnover-rule-create"));

async function bill(id: string) {
  if (!screen.getByTestId("contract-bill-period").textContent?.includes("8月")) {
    fireEvent.click(screen.getByTestId("contract-bill-period"));
    fireEvent.click(screen.getByRole("button", { name: "8月" }));
  }
  fireEvent.click(screen.getByTestId(`contract-actions-${id}`));
  await waitFor(() => expect(screen.queryByTestId(`contract-period-bills-${id}`)).not.toBeNull());
  fireEvent.click(screen.getByTestId(`contract-period-bills-${id}`));
}

describe("ContractWorkbenchPage 没按约定回传（第 1120 条）", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("餐饮合同的抽成规则预填近 12 个月，上下限没填好不提交，填好随规则带出", async () => {
    const { sent, setGlobalError } = mount();
    await ready();
    fillRule("m-food");
    expect((screen.queryByLabelText("没按约定回传时的参照期（月）") as HTMLInputElement | null)?.value).toBe("12");
    saveRule();
    await waitFor(() => expect(setGlobalError).toHaveBeenCalledWith("没按约定回传时的参照期（月）、下限、上限须同时填写整数，满足 1 ≤ 下限 ≤ 取值 ≤ 上限"));
    expect(sent("/turnover-rent/rules")).toHaveLength(0);
    type("参照期下限（月）", "6");
    type("参照期上限（月）", "24");
    saveRule();
    await waitFor(() => expect(sent("/turnover-rent/rules")).toHaveLength(1));
    expect(sent("/turnover-rent/rules")[0]).toMatchObject({ reference_months: 12, reference_months_min: 6, reference_months_max: 24 });
  });

  // 第 1152 条 1152-R2（规矩 48「送审的申请没批的能撤回：申请人自己撤回」）。
  it("提交抽成规则后，本页列出自己没批的草案并能撤回；没有出账权限的不去取", async () => {
    const { listings } = mount();
    await ready();
    await waitFor(() => expect(listings).toHaveLength(1));
    expect(screen.queryByTestId("my-config-drafts")).toBeNull();
    fillRule("m-bar");
    saveRule();
    await waitFor(() => expect(screen.queryByTestId("my-config-draft-trr_1")?.textContent).toContain("合同=contract-food1111 规则=一成抽成"));
    expect((screen.getByTestId("config-withdraw-trr_1") as HTMLButtonElement).disabled).toBe(false);
    cleanup();

    const other = mount(["contract.draft.manage"]);
    await ready();
    expect(other.listings).toHaveLength(0);
  });

  it("酒吧的抽成规则没有参照期，也不带这几项", async () => {
    const { sent } = mount();
    await ready();
    expect(screen.queryByLabelText("没按约定回传时的参照期（月）")).not.toBeNull();
    fillRule("m-bar");
    expect(screen.queryByLabelText("没按约定回传时的参照期（月）")).toBeNull();
    saveRule();
    await waitFor(() => expect(sent("/turnover-rent/rules")).toHaveLength(1));
    expect(Object.keys(sent("/turnover-rent/rules")[0] ?? {}).filter((key) => key.startsWith("reference"))).toEqual([]);
  });

  // 第 1210 条（BSM:521「超出该区间的配置一律拒绝生效，未填写上下限的参数不得上线」）：三对上下限没填好不提交，提示说清是第几档、哪一项。
  it("抽成比例、保底、分档金额都要在自己的上下限里，换算成万分比和分提交", async () => {
    const { sent, setGlobalError } = mount();
    await waitFor(() => expect(screen.queryByLabelText("抽成比例下限（%）")).not.toBeNull());
    await ready();
    fillRule("m-bar");
    const refusedFor = async (name: string) => {
      saveRule();
      await waitFor(() => expect(setGlobalError).toHaveBeenLastCalledWith(expect.stringContaining(`${name}、下限、上限须同时填写`)));
      expect(sent("/turnover-rent/rules")).toHaveLength(0);
    };
    type("抽成比例下限（%）", "");
    await refusedFor("第 1 档抽成比例（%）");
    type("提成档1费率", "8");
    type("抽成比例下限（%）", "5");
    type("抽成比例上限（%）", "101");
    await refusedFor("第 1 档抽成比例（%）");
    type("抽成比例上限（%）", "15");

    expect(screen.queryByLabelText("保底额下限（元）")).toBeNull();
    type("提成-保底额（元，可空）", "5000");
    type("保底额下限（元）", "3000");
    await refusedFor("保底额（元）");
    type("保底额上限（元）", "10000");

    expect(screen.queryByLabelText("分档金额下限（万元）")).toBeNull();
    fireEvent.click(screen.getByRole("button", { name: "＋ 加一档", hidden: true }));
    type("提成档1上限万元", "10");
    type("提成档2费率", "80");
    type("分档金额下限（万元）", "5");
    type("分档金额上限（万元）", "9");
    await refusedFor("第 1 档分档金额（万元）");
    type("分档金额上限（万元）", "30");
    await refusedFor("第 2 档抽成比例（%）");
    type("提成档2费率", "12");
    saveRule();
    await waitFor(() => expect(sent("/turnover-rent/rules")).toHaveLength(1));
    expect(sent("/turnover-rent/rules")[0]).toMatchObject({ rate_bps_min: 500, rate_bps_max: 1500, min_amount_cent: 500000, min_amount_min_cent: 300000,
      min_amount_max_cent: 1000000, tier_upper_min_cent: 5000000, tier_upper_max_cent: 30000000,
      tiers: [{ upper_bound_cent: 10000000, rate_bps: 800 }, { upper_bound_cent: null, rate_bps: 1200 }] });
  });

  it("餐饮抽成合同出账前必须选有没有按约定回传；没回传的必填理由，被拒时原文留在弹窗里", async () => {
    const { sent, refusals, setActionResult } = mount();
    await ready();
    await bill("contract-food1111");
    await waitFor(() => expect(screen.queryByTestId("contract-period-bills-modal")).not.toBeNull());
    const submit = () => fireEvent.click(screen.getByTestId("contract-period-bills-submit"));
    const error = () => screen.queryByTestId("contract-period-bills-modal-error")?.textContent;
    submit();
    expect(error()).toBe("请选择本月收银数据有没有按约定回传");
    type("本月收银数据", "missing");
    submit();
    expect(error()).toBe("请填写没按约定回传的理由");
    expect(sent("/period-bills")).toHaveLength(0);

    type("没按约定回传的理由", " 收银系统坏了 ");
    refusals.push("请先出 2026-05 的租金账单，再标没按约定回传");
    submit();
    await waitFor(() => expect(error()).toContain("请先出 2026-05 的租金账单，再标没按约定回传"));
    expect(sent("/period-bills")[0]).toMatchObject({ period: expect.stringMatching(/-08$/), reflow_missing_reason: "收银系统坏了" });
    await waitFor(() => expect(screen.getByTestId("contract-period-bills-submit").className).not.toContain("loading"));
    submit();
    await waitFor(() => expect(screen.queryByTestId("contract-period-bills-modal")).toBeNull());
    expect(setActionResult).toHaveBeenCalledWith(expect.objectContaining({ action: "contract_period_bills_generated", count: 1 }));
  });

  it("已按约定回传的不带理由；名单里没有的商户也先问；酒吧和固定租金合同直接出账", async () => {
    const { sent } = mount();
    await ready();
    await bill("contract-new44444");
    await waitFor(() => expect(screen.queryByTestId("contract-period-bills-modal")).not.toBeNull());
    type("本月收银数据", "returned");
    fireEvent.click(screen.getByTestId("contract-period-bills-submit"));
    await waitFor(() => expect(sent("/contract-new44444/period-bills")).toHaveLength(1));
    await waitFor(() => expect(screen.queryByTestId("contract-period-bills-modal")).toBeNull());
    await bill("contract-bar22222");
    await waitFor(() => expect(sent("/contract-bar22222/period-bills")).toHaveLength(1));
    await bill("contract-fix33333");
    await waitFor(() => expect(sent("/contract-fix33333/period-bills")).toHaveLength(1));
    for (const id of ["new44444", "bar22222", "fix33333"]) expect(sent(`/contract-${id}/period-bills`)[0]).not.toHaveProperty("reflow_missing_reason");
    expect(screen.queryByTestId("contract-period-bills-modal")).toBeNull();
  });
});
