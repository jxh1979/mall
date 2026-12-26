// 文件版本：V0.03
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { ContractWorkbenchPage } from "./ContractWorkbenchPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 第十八批 DV 段第 485 条 485-R1（BSM:1348「合同约定的租金递增幅度、免租期……均须录入系统供系统自动计算账目之用」；规矩 67「合同免租期按起止日期录」；
// JDV-24、JDV-49 页面写清按比例与按定额的填法）：起草向导与草稿编辑录免租起止日与租金递增，确认页与合同明细显示，草稿编辑可清空回到未约定。
const DRAFT_RF = { id: "contract-rf111111", merchant_id: "m-1", lifecycle_status: "drafting", effective_date: "2027-03-01",
  expiry_date: "2028-02-29", commission_mode: "fixed_ratio", project_id: "proj-1",
  rent_terms: { rent_mode: "monthly_fixed", rent_billing_mode: "fixed_only", base_rent_cent: 100000,
    rent_free_start: "2027-03-20", rent_free_end: "2027-05-04", increase: { mode: "ratio", value: 0.05, every_months: 12 } } };

function envelope(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }),
    { status: 200, headers: { "content-type": "application/json" } });
}

type CapturedPost = { url: string; body: Record<string, unknown> };

function props(posts: CapturedPost[], contracts: unknown[]): AdminPageProps {
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if (init?.method === "POST") {
      posts.push({ url, body: JSON.parse(String(init.body ?? "{}")) as Record<string, unknown> });
      return Promise.resolve(envelope({}));
    }
    if (url.includes("/platform/merchants")) return Promise.resolve(envelope([{ id: "merchant-1", merchantName: "测试商户1" }]));
    if (url.includes("/platform/business-entities")) return Promise.resolve(envelope([{ id: "subject-1", entityName: "测试主体1", status: "active" }]));
    if (url.includes("/contracts/space-rental-status")) return Promise.resolve(envelope([{ spaceId: "sp_a", spaceName: "A-101", rentalStatus: "vacant", projectId: "proj-1" }]));
    if (url.endsWith("/api/v1/contracts")) return Promise.resolve(envelope(contracts));
    return Promise.resolve(envelope([]));
  }));
  const perms: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
  return { api: new AdminApi("t"), user: { id: "u1", username: "admin", accountType: "platform_admin" }, setActionResult: vi.fn(),
    setGlobalError: vi.fn(), effectivePermissions: perms, navigateTo: vi.fn() };
}

function pickDay(label: string, day: string) {
  fireEvent.click(screen.getByRole("button", { name: label }));
  fireEvent.click(within(screen.getByRole("dialog", { name: label })).getByRole("button", { name: day }));
}

/** 打开起草向导，填好合同双方与租期（所租铺位 A-101）。 */
async function openWizardWithBasics() {
  await waitFor(() => expect(screen.queryByTestId("contract-draft-open")).not.toBeNull());
  fireEvent.click(screen.getByTestId("contract-draft-open"));
  await waitFor(() => expect(screen.queryByRole("button", { name: "免租起日" })).not.toBeNull());
  await waitFor(() => expect(screen.queryByRole("option", { name: /测试商户1/ })).not.toBeNull());
  await waitFor(() => expect(screen.queryByRole("option", { name: /A-101/ })).not.toBeNull());
  fireEvent.change(screen.getByLabelText("商户编号"), { target: { value: "merchant-1" } });
  fireEvent.change(screen.getByLabelText("合同主体编号"), { target: { value: "subject-1" } });
  const select = screen.getByTestId("contract-draft-spaces") as HTMLSelectElement;
  for (const option of Array.from(select.options)) option.selected = option.value === "sp_a";
  fireEvent.change(select);
  pickDay("生效日期", "1");
  pickDay("到期日期", "28");
}

async function submitWizard(posts: CapturedPost[]): Promise<{ summary: string; rentTerms: Record<string, unknown> }> {
  fireEvent.click(screen.getByTestId("contract-draft-next"));
  await waitFor(() => expect(screen.queryByTestId("contract-draft-summary")).not.toBeNull());
  const summary = screen.getByTestId("contract-draft-summary").textContent ?? "";
  fireEvent.click(screen.getByTestId("contract-draft-create"));
  await waitFor(() => expect(posts.some((p) => p.url.endsWith("/api/v1/contracts"))).toBe(true));
  return { summary, rentTerms: posts.find((p) => p.url.endsWith("/api/v1/contracts"))!.body.rent_terms as Record<string, unknown> };
}

async function openTermsEdit() {
  await waitFor(() => expect(screen.queryByTestId("contract-contract-rf111111")).not.toBeNull());
  fireEvent.click(screen.getByTestId("contract-actions-contract-rf111111"));
  await waitFor(() => expect(screen.queryByTestId("contract-edit-terms-contract-rf111111")).not.toBeNull());
  fireEvent.click(screen.getByTestId("contract-edit-terms-contract-rf111111"));
  await waitFor(() => expect(screen.queryByRole("button", { name: "编辑-免租起日" })).not.toBeNull());
}

async function saveTermsEdit(posts: CapturedPost[]): Promise<Record<string, unknown>> {
  fireEvent.click(screen.getByTestId("contract-edit-terms-save"));
  await waitFor(() => expect(posts.some((p) => p.url.includes("/contracts/contract-rf111111/rent-terms"))).toBe(true));
  return posts.find((p) => p.url.includes("/rent-terms"))!.body.rent_terms as Record<string, unknown>;
}

describe("ContractWorkbenchPage 免租期与租金递增", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("起草向导录免租起止日与按比例递增，确认页列出，提交带 rent_free_start、rent_free_end、increase", async () => {
    const posts: CapturedPost[] = [];
    render(<ContractWorkbenchPage {...props(posts, [])} />);
    await openWizardWithBasics();
    pickDay("免租起日", "10");
    pickDay("免租止日", "20");
    fireEvent.change(screen.getByLabelText("租金递增方式"), { target: { value: "ratio" } });
    await waitFor(() => expect(screen.queryByLabelText("递增比例（%）")).not.toBeNull());
    expect(screen.getByText(/在上一期基础上滚算；以首期为基数的请折成按定额填/)).toBeTruthy();
    fireEvent.change(screen.getByLabelText("递增比例（%）"), { target: { value: "5" } });
    const { summary, rentTerms } = await submitWizard(posts);
    expect(summary).toMatch(/\d{4}年\d{1,2}月10日 至 \d{4}年\d{1,2}月20日/);
    expect(summary).toContain("每 12 个月 +5%");
    expect(String(rentTerms.rent_free_start)).toMatch(/^\d{4}-\d{2}-10$/);
    expect(String(rentTerms.rent_free_end)).toMatch(/^\d{4}-\d{2}-20$/);
    expect(rentTerms.increase).toEqual({ mode: "ratio", value: 0.05, every_months: 12 });
  });

  it("按定额填月租总额每次增加的元数，每 6 个月；没约定免租不带免租键", async () => {
    const posts: CapturedPost[] = [];
    render(<ContractWorkbenchPage {...props(posts, [])} />);
    await openWizardWithBasics();
    fireEvent.change(screen.getByLabelText("租金递增方式"), { target: { value: "amount" } });
    await waitFor(() => expect(screen.queryByLabelText("递增金额（元/次）")).not.toBeNull());
    expect(screen.getByText(/填月租总额每次增加的元数；每平米计租的按单价增加额×计租面积折算后填/)).toBeTruthy();
    fireEvent.change(screen.getByLabelText("递增金额（元/次）"), { target: { value: "100" } });
    fireEvent.change(screen.getByLabelText("每几个月递增一次"), { target: { value: "6" } });
    const { summary, rentTerms } = await submitWizard(posts);
    expect(summary).toContain("每 6 个月 +100.00 元");
    expect(summary).toContain("未约定");
    expect(rentTerms.increase).toEqual({ mode: "amount", value: 10000, every_months: 6 });
    expect(rentTerms).not.toHaveProperty("rent_free_start");
    expect(rentTerms).not.toHaveProperty("rent_free_end");
  });

  it("合同明细显示免租期与租金递增", async () => {
    render(<ContractWorkbenchPage {...props([], [DRAFT_RF])} />);
    await waitFor(() => expect(screen.queryByTestId("contract-contract-rf111111")).not.toBeNull());
    fireEvent.click(screen.getByRole("button", { name: "查看合同详情" }));
    await waitFor(() => expect(screen.queryByText("免租期")).not.toBeNull());
    expect(screen.getByText("2027年3月20日 至 2027年5月4日")).toBeTruthy();
    expect(screen.getByText("每 12 个月 +5%")).toBeTruthy();
  });

  it("草稿编辑回填已有免租与递增，原样保存", async () => {
    const posts: CapturedPost[] = [];
    render(<ContractWorkbenchPage {...props(posts, [DRAFT_RF])} />);
    await openTermsEdit();
    expect((screen.getByLabelText("编辑-租金递增方式") as HTMLSelectElement).value).toBe("ratio");
    expect((screen.getByLabelText("编辑-递增比例（%）") as HTMLInputElement).value).toBe("5");
    expect((screen.getByLabelText("编辑-每几个月递增一次") as HTMLInputElement).value).toBe("12");
    const rentTerms = await saveTermsEdit(posts);
    expect(rentTerms.rent_free_start).toBe("2027-03-20");
    expect(rentTerms.rent_free_end).toBe("2027-05-04");
    expect(rentTerms.increase).toEqual({ mode: "ratio", value: 0.05, every_months: 12 });
  });

  it("草稿编辑清空免租期、改为不递增，发 null", async () => {
    const posts: CapturedPost[] = [];
    render(<ContractWorkbenchPage {...props(posts, [DRAFT_RF])} />);
    await openTermsEdit();
    fireEvent.click(screen.getByRole("button", { name: "编辑-清空免租期" }));
    fireEvent.change(screen.getByLabelText("编辑-租金递增方式"), { target: { value: "" } });
    await waitFor(() => expect(screen.queryByLabelText("编辑-递增比例（%）")).toBeNull());
    const rentTerms = await saveTermsEdit(posts);
    expect(rentTerms).toHaveProperty("rent_free_start", null);
    expect(rentTerms).toHaveProperty("rent_free_end", null);
    expect(rentTerms).toHaveProperty("increase", null);
    expect(rentTerms.base_rent_cent).toBe(100000);
  });
});
