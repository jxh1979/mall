// 文件版本：V0.01
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { FinanceMerchantExpensePage } from "./FinanceMerchantExpensePage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 第十八批 EY 段第 785 条 785-R2（BSM「派驻人员的成本与报酬」：「由酒吧承担并拨付的各项金额，均须分别记录、可分别统计，不得只保存合并后的净额」；
// 规矩 40「姓名（账号）」）：录入「其他」费用时可选派驻人员与费用种类；台账行与详情写人名与种类；逐人统计按来源分行。
const MERCHANTS = [
  { id: "bar-1", merchant_name: "甲酒吧", status: "active" },
  { id: "bar-2", merchant_name: "乙酒吧", status: "active" },
];
const ENTRIES = [
  { id: "mex_m_1", merchant_id: "bar-1", period: "2026-06", expense_type: "other", amount_cent: 60000, source: "manual", source_ref: null, note: "六月工装",
    operator_user_id: "usr_admin", created_at: "2026-06-18T00:00:00Z", dispatch_record_id: "dsp_1", dispatch_cost_kind: "uniform" },
  { id: "mex_m_2", merchant_id: "bar-1", period: "2026-06", expense_type: "other", amount_cent: 700, source: "manual", source_ref: null, note: "店里杂费",
    operator_user_id: "usr_admin", created_at: "2026-06-19T00:00:00Z", dispatch_record_id: null, dispatch_cost_kind: null },
];
const PERSON = { dispatch_record_id: "dsp_1", user_id: "usr_zhang", staff_label: "张三（usr_zhang）", company_id: "ent_1", company_name: "娱乐平台公司",
  merchant_id: "bar-1", start_date: "2026-06-01", end_date: null };
const COSTS = [
  { ...PERSON, merchant_name: "甲酒吧", cost_source: "merchant_expense", uniform_cent: 60000, training_cent: 100000, supplies_cent: 0, other_cent: 0,
    total_cent: 160000, unpriced_count: 0 },
  { ...PERSON, merchant_name: "甲酒吧", cost_source: "stock_issue", uniform_cent: null, training_cent: null, supplies_cent: null, other_cent: null,
    total_cent: null, unpriced_count: 2 },
];
const OPTIONS: Record<string, unknown[]> = {
  "bar-1": [{ ...PERSON, status: "active" }, { ...PERSON, dispatch_record_id: "dsp_0", start_date: "2026-01-01", end_date: "2026-03-31", status: "ended" }],
  "bar-2": [],
};

let posted: Record<string, unknown> | null = null;

function envelope(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }), { status: 200 });
}

async function openPage() {
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if ((init?.method ?? "GET").toUpperCase() === "POST") {
      posted = init?.body ? JSON.parse(String(init.body)) : null;
      return Promise.resolve(envelope({ id: "mex_m_new" }));
    }
    if (url.includes("/merchant-expenses/dispatch-costs")) return Promise.resolve(envelope(COSTS));
    if (url.includes("/merchant-expenses/dispatch-options")) {
      return Promise.resolve(envelope(OPTIONS[new URL(url, "http://localhost").searchParams.get("merchant_id") ?? ""] ?? []));
    }
    if (url.includes("/merchant-expenses/period-locks") || url.includes("/merchant-expenses/summary")) return Promise.resolve(envelope([]));
    if (url.includes("/merchant-expenses")) return Promise.resolve(envelope({ items: ENTRIES, page: 1, page_size: 20, total: ENTRIES.length }));
    if (url.includes("/platform/merchants")) return Promise.resolve(envelope(MERCHANTS));
    return Promise.resolve(envelope([]));
  }));
  const permissions: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
  const props: AdminPageProps = { api: new AdminApi("test-token"), user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(), setGlobalError: vi.fn(), effectivePermissions: permissions };
  render(<FinanceMerchantExpensePage {...props} />);
  await waitFor(() => expect(screen.queryByTestId("merchant-expense-row-mex_m_1")).not.toBeNull());
}

const text = (testId: string) => screen.queryByTestId(testId)?.textContent ?? "";
const person = () => screen.queryByTestId("merchant-expense-create-dispatch-person");
const set = (testId: string, value: string) => fireEvent.change(screen.getByTestId(testId), { target: { value } });

/** 打开录入弹窗，月份、金额与理由填好，费用类型选「其他」，等派驻人员名单读回来。 */
async function openOtherForm() {
  fireEvent.click(screen.getByTestId("merchant-expense-create-open"));
  expect(person()).toBeNull(); // 默认类型「人工」没有派驻人员一栏
  set("merchant-expense-create-period", "2026-06");
  set("merchant-expense-create-amount", "600");
  set("merchant-expense-create-note", "六月工装");
  set("merchant-expense-create-type", "other");
  await waitFor(() => expect(person()?.textContent ?? "").toContain("张三（usr_zhang）"));
}

async function submit() {
  fireEvent.click(screen.getByTestId("merchant-expense-create-guided-next"));
  await waitFor(() => expect(screen.queryByTestId("merchant-expense-create-save")).not.toBeNull());
  fireEvent.click(screen.getByTestId("merchant-expense-create-save"));
  await waitFor(() => expect(posted).not.toBeNull());
}

describe("FinanceMerchantExpensePage 派驻人员非报酬费用", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    posted = null;
  });

  it("逐人统计按来源分行，金额留空写「—」并写明未录进价笔数；台账行与详情写人名与费用种类", async () => {
    await openPage();
    await waitFor(() => expect(text("merchant-expense-dispatch-row-dsp_1-merchant_expense")).toContain("张三（usr_zhang）"));
    const cells = (source: string) => within(screen.getByTestId(`merchant-expense-dispatch-row-dsp_1-${source}`)).getAllByRole("cell")
      .map((cell) => cell.textContent);
    expect(cells("merchant_expense")).toEqual(
      ["张三（usr_zhang）", "娱乐平台公司", "甲酒吧", "2026年6月1日 至今", "费用台账", "600.00", "1,000.00", "0.00", "0.00", "1,600.00"]);
    expect(cells("stock_issue")).toEqual(
      ["张三（usr_zhang）", "娱乐平台公司", "甲酒吧", "2026年6月1日 至今", "库存领用", "—", "—", "—", "—", "—另有 2 笔未录进价"]);

    expect(text("merchant-expense-row-mex_m_1")).toContain("张三（usr_zhang）");
    expect(text("merchant-expense-row-mex_m_1")).toContain("专用服装");
    expect(text("merchant-expense-row-mex_m_2")).not.toContain("张三");
    fireEvent.click(screen.getByTestId("merchant-expense-row-mex_m_1"));
    const detail = screen.getByRole("dialog").textContent ?? "";
    expect(detail).toContain("张三（usr_zhang）");
    expect(detail).toContain("专用服装");
  });

  it("类型选「其他」才出现派驻人员；选了人不选费用种类不让进下一步；提交带派驻登记与费用种类", async () => {
    await openPage();
    await openOtherForm();
    expect(person()?.textContent).toContain("2026年1月1日 至 2026年3月31日"); // 已结束的派驻也能选
    expect(screen.queryByTestId("merchant-expense-create-dispatch-stock-hint")).toBeNull();
    set("merchant-expense-create-dispatch-person", "dsp_1");
    expect(text("merchant-expense-create-dispatch-stock-hint")).toContain("请到库存台账登记给了谁，不要在这里再录，否则成本会算两次");
    fireEvent.click(screen.getByTestId("merchant-expense-create-guided-next"));
    expect(text("merchant-expense-create-guided-error")).toContain("请选择费用种类");
    expect(screen.queryByTestId("merchant-expense-create-guided-summary")).toBeNull();

    set("merchant-expense-create-dispatch-kind", "uniform");
    fireEvent.click(screen.getByTestId("merchant-expense-create-guided-next"));
    await waitFor(() => expect(text("merchant-expense-create-guided-summary")).toContain("张三（usr_zhang）"));
    expect(text("merchant-expense-create-guided-summary")).toContain("专用服装");
    fireEvent.click(screen.getByTestId("merchant-expense-create-save"));
    await waitFor(() => expect(posted).not.toBeNull());
    expect(posted).toMatchObject({ merchant_id: "bar-1", expense_type: "other", amount_cent: 60000, dispatch_record_id: "dsp_1", dispatch_cost_kind: "uniform" });
  });

  it("选了人又改回「人工」：提交不带派驻登记与费用种类", async () => {
    await openPage();
    await openOtherForm();
    set("merchant-expense-create-dispatch-person", "dsp_1");
    set("merchant-expense-create-dispatch-kind", "uniform");
    set("merchant-expense-create-type", "labor");
    expect(person()).toBeNull();
    await submit();
    expect(posted).toMatchObject({ expense_type: "labor" });
    expect(posted).not.toHaveProperty("dispatch_record_id");
    expect(posted).not.toHaveProperty("dispatch_cost_kind");
  });

  it("换商户：已选的人与种类清空，新店没有派驻人员时写明；不选人照常录「其他」", async () => {
    await openPage();
    await openOtherForm();
    set("merchant-expense-create-dispatch-person", "dsp_1");
    set("merchant-expense-create-dispatch-kind", "uniform");
    set("merchant-expense-create-merchant", "bar-2");
    await waitFor(() => expect(person()?.textContent).toBe("本店没有派驻人员"));
    expect((person() as HTMLSelectElement).value).toBe("");
    expect((screen.getByTestId("merchant-expense-create-dispatch-kind") as HTMLSelectElement).value).toBe("");
    await submit();
    expect(posted).toMatchObject({ merchant_id: "bar-2", expense_type: "other" });
    expect(posted).not.toHaveProperty("dispatch_record_id");
  });
});
