// 文件版本：V0.01
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { ContractWorkbenchPage } from "./ContractWorkbenchPage";
import { AdminApi } from "../client/adminClient";

// 第 1120 条（ENUM:257、BSM:1348「第三方收银未按约定回流的……」；2026-12-25 操作员答复）：餐饮、零售合同的抽成规则填参照期，出账前说明本月有没有按约定回传。
const contract = (id: string, merchantId: string, mode: string) => ({ id, merchant_id: merchantId, lifecycle_status: "effective", effective_date: "2026-01-01",
  expiry_date: "2027-12-31", commission_mode: "fixed_ratio", project_id: "proj-1", rent_terms: { rent_billing_mode: mode } });
const CONTRACTS = [contract("contract-food1111", "m-food", "turnover_only"), contract("contract-bar22222", "m-bar", "turnover_only"),
  contract("contract-fix33333", "m-food", "fixed_only"), contract("contract-new44444", "m-unlisted", "sum")];
const MERCHANTS = [{ id: "m-food", display_name: "测试餐厅", merchant_type: "catering" }, { id: "m-bar", display_name: "测试酒吧", merchant_type: "bar" }];

const reply = (data: unknown, status = 200) => new Response(JSON.stringify({ success: status === 200, code: "OK", message: "success", ...(data as object) }),
  { status, headers: { "content-type": "application/json" } });

function mount() {
  const posts: { url: string; body: Record<string, unknown> }[] = [];
  const refusals: string[] = [];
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
    return Promise.resolve(reply({ data: url.endsWith("/api/v1/contracts") ? CONTRACTS : [] }));
  }));
  render(<ContractWorkbenchPage api={new AdminApi("t")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }} setActionResult={setActionResult}
    setGlobalError={setGlobalError} effectivePermissions={{ status: "ready", value: { grants: [], denies: [], wildcard: true } }} navigateTo={vi.fn()} />);
  const sent = (path: string) => posts.filter((p) => p.url.endsWith(path)).map((p) => p.body);
  return { sent, refusals, setGlobalError, setActionResult };
}

const type = (label: string, value: string) => fireEvent.change(screen.getByLabelText(label), { target: { value } });
/** 商户名单到了才知道业态。 */
const ready = () => waitFor(() => expect(screen.queryByTestId("contract-contract-food1111")?.textContent).toContain("测试餐厅"));

function fillRule(merchantId: string) {
  type("提成-合同编号", "contract-food1111");
  type("提成-商户编号", merchantId);
  type("提成-规则名", "一成抽成");
  type("提成档1费率", "10");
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
