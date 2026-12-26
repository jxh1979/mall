// 文件版本：V0.04
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { ContractWorkbenchPage } from "./ContractWorkbenchPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 第十八批 DB 段 440-R2（BSM:1347「合同约定的租金递增幅度、免租期、交付日（即起租日）、装修截止日，均须录入系统」）：
// 起草向导与草稿编辑录入装修截止日（随租金条款提交 rent_terms.fitout_deadline，选填），合同明细显示。
const DRAFT = { id: "contract-fit1111", merchant_id: "m-1", lifecycle_status: "drafting", effective_date: "2027-03-01",
  expiry_date: "2028-02-29", commission_mode: "fixed_ratio", project_id: "proj-1",
  rent_terms: { rent_mode: "monthly_fixed", rent_billing_mode: "fixed_only", base_rent_cent: 100000, fitout_deadline: "2027-03-31" } };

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
    // 第十八批 DV 段 583-R1：起草须选所租铺位。
    if (url.includes("/contracts/space-rental-status")) return Promise.resolve(envelope([{ spaceId: "sp_a", spaceName: "A-101", rentalStatus: "vacant", projectId: "proj-1" }]));
    if (url.endsWith("/api/v1/contracts")) return Promise.resolve(envelope(contracts));
    return Promise.resolve(envelope([]));
  }));
  const perms: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
  return { api: new AdminApi("t"), user: { id: "u1", username: "admin", accountType: "platform_admin" }, setActionResult: vi.fn(),
    setGlobalError: vi.fn(), effectivePermissions: perms, navigateTo: vi.fn() };
}

async function pickSpaceA() {
  await waitFor(() => expect(screen.queryByRole("option", { name: /A-101/ })).not.toBeNull());
  const select = screen.getByTestId("contract-draft-spaces") as HTMLSelectElement;
  for (const option of Array.from(select.options)) option.selected = option.value === "sp_a";
  fireEvent.change(select);
}

function pickDay(label: string, day: string) {
  fireEvent.click(screen.getByRole("button", { name: label }));
  fireEvent.click(within(screen.getByRole("dialog", { name: label })).getByRole("button", { name: day }));
}

// 第十八批 DB 段 440-R3：生效合同发起面积／位置变更或续租（选合同 → 选变更类型）。
const EFFECTIVE = { id: "contract-eff2222", merchant_id: "m-1", lifecycle_status: "effective", effective_date: "2026-01-01",
  expiry_date: "2026-12-31", commission_mode: "fixed_ratio", project_id: "proj-1",
  rent_terms: { rent_mode: "monthly_fixed", rent_billing_mode: "fixed_only", base_rent_cent: 100000, fitout_deadline: "2026-03-31" } };

async function chooseChange(type: string) {
  fireEvent.click(screen.getByTestId("contract-actions-contract-eff2222"));
  await waitFor(() => expect(screen.queryByTestId("contract-detail-contract-eff2222")).not.toBeNull());
  fireEvent.click(screen.getByTestId("contract-detail-contract-eff2222"));
  fireEvent.change(screen.getByLabelText("变更类型"), { target: { value: type } });
}

function fillLinesAndRaise() {
  for (const [line, user] of [["business_review", "usr_biz"], ["finance_review", "usr_fin"], ["legal_review", "usr_legal"]]) {
    fireEvent.change(screen.getByTestId(`contract-change-line-${line}`), { target: { value: user } });
  }
  fireEvent.click(screen.getByTestId("contract-change-raise"));
}

describe("ContractWorkbenchPage 装修截止日", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("起草向导录入装修截止日，确认页列出，提交带 rent_terms.fitout_deadline", async () => {
    const posts: CapturedPost[] = [];
    render(<ContractWorkbenchPage {...props(posts, [])} />);
    await waitFor(() => expect(screen.queryByTestId("contract-draft-open")).not.toBeNull());
    fireEvent.click(screen.getByTestId("contract-draft-open"));
    await waitFor(() => expect(screen.queryByRole("button", { name: "装修截止日" })).not.toBeNull());
    await waitFor(() => expect(screen.queryByRole("option", { name: /测试商户1/ })).not.toBeNull());
    fireEvent.change(screen.getByLabelText("商户编号"), { target: { value: "merchant-1" } });
    fireEvent.change(screen.getByLabelText("合同主体编号"), { target: { value: "subject-1" } });
    await pickSpaceA();
    pickDay("生效日期", "1");
    pickDay("到期日期", "28");
    pickDay("装修截止日", "15");
    fireEvent.click(screen.getByTestId("contract-draft-next"));
    await waitFor(() => expect(screen.queryByTestId("contract-draft-summary")).not.toBeNull());
    expect(screen.getByTestId("contract-draft-summary").textContent).toContain("装修截止日");
    fireEvent.click(screen.getByTestId("contract-draft-create"));
    await waitFor(() => expect(posts.some((p) => p.url.endsWith("/api/v1/contracts"))).toBe(true));
    const rentTerms = posts.find((p) => p.url.endsWith("/api/v1/contracts"))!.body.rent_terms as Record<string, unknown>;
    expect(String(rentTerms.fitout_deadline)).toMatch(/^\d{4}-\d{2}-15$/);
  });

  it("合同明细显示装修截止日", async () => {
    render(<ContractWorkbenchPage {...props([], [DRAFT])} />);
    await waitFor(() => expect(screen.queryByTestId("contract-contract-fit1111")).not.toBeNull());
    fireEvent.click(screen.getByRole("button", { name: "查看合同详情" }));
    await waitFor(() => expect(screen.queryByText("装修截止日")).not.toBeNull());
    expect(screen.getByText("2027年3月31日")).toBeTruthy();
  });

  it("草稿编辑录入装修截止日，保存带 rent_terms.fitout_deadline", async () => {
    const posts: CapturedPost[] = [];
    render(<ContractWorkbenchPage {...props(posts, [DRAFT])} />);
    await waitFor(() => expect(screen.queryByTestId("contract-contract-fit1111")).not.toBeNull());
    fireEvent.click(screen.getByTestId("contract-actions-contract-fit1111"));
    await waitFor(() => expect(screen.queryByTestId("contract-edit-terms-contract-fit1111")).not.toBeNull());
    fireEvent.click(screen.getByTestId("contract-edit-terms-contract-fit1111"));
    await waitFor(() => expect(screen.queryByRole("button", { name: "编辑-装修截止日" })).not.toBeNull());
    pickDay("编辑-装修截止日", "20");
    fireEvent.click(screen.getByTestId("contract-edit-terms-save"));
    await waitFor(() => expect(posts.some((p) => p.url.includes("/contracts/contract-fit1111/rent-terms"))).toBe(true));
    const rentTerms = posts.find((p) => p.url.includes("/rent-terms"))!.body.rent_terms as Record<string, unknown>;
    expect(String(rentTerms.fitout_deadline)).toMatch(/^\d{4}-\d{2}-20$/);
    expect(rentTerms.base_rent_cent).toBe(100000);
  });

  // 第十八批 DB 段 440-R3（推出项 J440-02「起草向导和草稿编辑都能清空，回到「未约定」」）。
  it("起草向导装修截止日可清空回到未约定", async () => {
    const posts: CapturedPost[] = [];
    render(<ContractWorkbenchPage {...props(posts, [])} />);
    await waitFor(() => expect(screen.queryByTestId("contract-draft-open")).not.toBeNull());
    fireEvent.click(screen.getByTestId("contract-draft-open"));
    await waitFor(() => expect(screen.queryByRole("button", { name: "装修截止日" })).not.toBeNull());
    await waitFor(() => expect(screen.queryByRole("option", { name: /测试商户1/ })).not.toBeNull());
    fireEvent.change(screen.getByLabelText("商户编号"), { target: { value: "merchant-1" } });
    fireEvent.change(screen.getByLabelText("合同主体编号"), { target: { value: "subject-1" } });
    await pickSpaceA();
    pickDay("生效日期", "1");
    pickDay("到期日期", "28");
    pickDay("装修截止日", "15");
    await waitFor(() => expect(screen.queryByRole("button", { name: "清空装修截止日" })).not.toBeNull());
    fireEvent.click(screen.getByRole("button", { name: "清空装修截止日" }));
    fireEvent.click(screen.getByTestId("contract-draft-next"));
    await waitFor(() => expect(screen.queryByTestId("contract-draft-summary")).not.toBeNull());
    expect(screen.getByTestId("contract-draft-summary").textContent).toContain("未约定");
    fireEvent.click(screen.getByTestId("contract-draft-create"));
    await waitFor(() => expect(posts.some((p) => p.url.endsWith("/api/v1/contracts"))).toBe(true));
    const rentTerms = posts.find((p) => p.url.endsWith("/api/v1/contracts"))!.body.rent_terms as Record<string, unknown>;
    expect(rentTerms).not.toHaveProperty("fitout_deadline");
  });

  it("草稿编辑清空装修截止日发 null", async () => {
    const posts: CapturedPost[] = [];
    render(<ContractWorkbenchPage {...props(posts, [DRAFT])} />);
    await waitFor(() => expect(screen.queryByTestId("contract-contract-fit1111")).not.toBeNull());
    fireEvent.click(screen.getByTestId("contract-actions-contract-fit1111"));
    await waitFor(() => expect(screen.queryByTestId("contract-edit-terms-contract-fit1111")).not.toBeNull());
    fireEvent.click(screen.getByTestId("contract-edit-terms-contract-fit1111"));
    await waitFor(() => expect(screen.queryByRole("button", { name: "编辑-清空装修截止日" })).not.toBeNull());
    fireEvent.click(screen.getByRole("button", { name: "编辑-清空装修截止日" }));
    fireEvent.click(screen.getByTestId("contract-edit-terms-save"));
    await waitFor(() => expect(posts.some((p) => p.url.includes("/contracts/contract-fit1111/rent-terms"))).toBe(true));
    const rentTerms = posts.find((p) => p.url.includes("/rent-terms"))!.body.rent_terms as Record<string, unknown>;
    expect(rentTerms).toHaveProperty("fitout_deadline", null);
    expect(rentTerms.base_rent_cent).toBe(100000);
  });

  // 第十八批 DB 段 440-R3（推出项 J440-06「面积变更、位置变更表单加选填「新装修截止日」，不填沿用原合同」）。
  it("位置变更可填新装修截止日，随载荷提交 fitout_deadline", async () => {
    const posts: CapturedPost[] = [];
    render(<ContractWorkbenchPage {...props(posts, [EFFECTIVE])} />);
    await waitFor(() => expect(screen.queryByTestId("contract-contract-eff2222")).not.toBeNull());
    await chooseChange("location_change");
    await waitFor(() => expect(screen.queryByLabelText("新装修截止日")).not.toBeNull());
    fireEvent.change(screen.getByTestId("contract-change-new-rent"), { target: { value: "1200" } });
    fireEvent.change(screen.getByTestId("contract-change-deposit-deadline"), { target: { value: "2026-09-30" } });
    fireEvent.change(screen.getByLabelText("新装修截止日"), { target: { value: "2027-06-30" } });
    fillLinesAndRaise();
    await waitFor(() => expect(posts.some((p) => p.url.includes("/contracts/contract-eff2222/changes"))).toBe(true));
    const body = posts.find((p) => p.url.includes("/changes"))!.body as { change_type: string; payload: Record<string, unknown> };
    expect(body.change_type).toBe("location_change");
    expect(body.payload.fitout_deadline).toBe("2027-06-30");
  });

  // 第十八批 DB 段 440-R3（推出项 J440-11「续租表单加选填「续租后装修截止日」，不填沿用原值」）。
  it("续租可填续租后装修截止日，随载荷提交 fitout_deadline", async () => {
    const posts: CapturedPost[] = [];
    render(<ContractWorkbenchPage {...props(posts, [EFFECTIVE])} />);
    await waitFor(() => expect(screen.queryByTestId("contract-contract-eff2222")).not.toBeNull());
    await chooseChange("renewal");
    await waitFor(() => expect(screen.queryByLabelText("续租后装修截止日")).not.toBeNull());
    fireEvent.change(screen.getByTestId("contract-change-renewal-rent"), { target: { value: "1200" } });
    fireEvent.change(screen.getByTestId("contract-change-renewal-expiry"), { target: { value: "2027-12-31" } });
    fireEvent.change(screen.getByTestId("contract-change-deposit-deadline"), { target: { value: "2027-01-15" } });
    fireEvent.change(screen.getByLabelText("续租后装修截止日"), { target: { value: "2028-02-28" } });
    fillLinesAndRaise();
    await waitFor(() => expect(posts.some((p) => p.url.includes("/contracts/contract-eff2222/changes"))).toBe(true));
    const body = posts.find((p) => p.url.includes("/changes"))!.body as { change_type: string; payload: Record<string, unknown> };
    expect(body.change_type).toBe("renewal");
    expect(body.payload.fitout_deadline).toBe("2028-02-28");
  });
});
