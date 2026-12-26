// 文件版本：V0.02
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { ContractWorkbenchPage } from "./ContractWorkbenchPage";
import { AdminApi } from "../client/adminClient";

// 第 1116 条（BSM:1689「每平米固定单价 × 商户计租面积」；规矩 14、32、53）：计租面积登记在合同上，变更时填新面积，登记错了走更正审批。
const contract = (id: string, status: string, rentTerms: Record<string, unknown>) => ({ id, merchant_id: "m-1", lifecycle_status: status, effective_date: "2027-03-01",
  expiry_date: "2028-02-29", commission_mode: "fixed_ratio", project_id: "proj-1", rent_terms: rentTerms });
const DRAFT = contract("contract-dra1111", "drafting", { rent_mode: "monthly_fixed", rent_billing_mode: "fixed_only", base_rent_cent: 100000, resolved_area_sqm: 95.5 });
const EFFECTIVE = contract("contract-eff2222", "effective", { rent_mode: "monthly_fixed", rent_billing_mode: "fixed_only", base_rent_cent: 100000, resolved_area_sqm: 100 });
const PER_SQM = contract("contract-sqm3333", "effective", { rent_mode: "per_sqm", rent_billing_mode: "fixed_only", per_sqm_rent_cent: 1000, resolved_area_sqm: "90.00" });
const CHANGES = [{ id: "change-fix", contract_id: "contract-eff2222", change_type: "area_change", approval_status: "approved",
  payload: { correction: true, resolvedAreaSqm: 120, priorAreaSqm: 100 } }];

const reply = (data: unknown, status = 200) => new Response(JSON.stringify({ success: status === 200, code: "OK", message: "success", ...(data as object) }),
  { status, headers: { "content-type": "application/json" } });
type Post = { url: string; body: Record<string, unknown> };

function mount(contracts: unknown[], refusal?: string) {
  const posts: Post[] = [];
  const setGlobalError = vi.fn();
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if (init?.method === "POST") {
      posts.push({ url, body: JSON.parse(String(init.body ?? "{}")) as Record<string, unknown> });
      return Promise.resolve(refusal ? reply({ code: "CONFLICT", message: refusal }, 409) : reply({ data: {} }));
    }
    if (url.includes("/platform/merchants")) return Promise.resolve(reply({ data: [{ id: "merchant-1", merchantName: "测试商户1" }] }));
    if (url.includes("/platform/business-entities")) return Promise.resolve(reply({ data: [{ id: "subject-1", entityName: "测试主体1", status: "active" }] }));
    if (url.includes("/contracts/space-rental-status")) return Promise.resolve(reply({ data: [{ spaceId: "sp_a", spaceName: "A-101", rentalStatus: "vacant", projectId: "proj-1" }] }));
    if (url.endsWith("/changes")) return Promise.resolve(reply({ data: CHANGES }));
    return Promise.resolve(reply({ data: url.endsWith("/api/v1/contracts") ? contracts : [] }));
  }));
  render(<ContractWorkbenchPage api={new AdminApi("t")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }} setActionResult={vi.fn()}
    setGlobalError={setGlobalError} effectivePermissions={{ status: "ready", value: { grants: [], denies: [], wildcard: true } }} navigateTo={vi.fn()} />);
  return { posts, setGlobalError, sent: (path: string) => posts.find((p) => p.url.endsWith(path))?.body };
}

async function open(id: string, action: "detail" | "edit-terms") {
  await waitFor(() => expect(screen.queryByTestId(`contract-actions-${id}`)).not.toBeNull());
  fireEvent.click(screen.getByTestId(`contract-actions-${id}`));
  await waitFor(() => expect(screen.queryByTestId(`contract-${action}-${id}`)).not.toBeNull());
  fireEvent.click(screen.getByTestId(`contract-${action}-${id}`));
}
const type = (label: string, value: string) => fireEvent.change(screen.getByLabelText(label), { target: { value } });
function raise() {
  for (const line of ["business_review", "finance_review", "legal_review"]) {
    fireEvent.change(screen.getByTestId(`contract-change-line-${line}`), { target: { value: `usr_${line}` } });
  }
  fireEvent.click(screen.getByTestId("contract-change-raise"));
}
function pickDay(label: string, day: string) {
  fireEvent.click(screen.getByRole("button", { name: label }));
  fireEvent.click(within(screen.getByRole("dialog", { name: label })).getByRole("button", { name: day }));
}

describe("ContractWorkbenchPage 计租面积（第 1116 条）", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("起草可登记计租面积，随租金条款提交；选每平米计租时没有这一格", async () => {
    const { sent } = mount([]);
    await waitFor(() => expect(screen.queryByTestId("contract-draft-open")).not.toBeNull());
    fireEvent.click(screen.getByTestId("contract-draft-open"));
    await waitFor(() => expect(screen.queryByLabelText("计租面积（平方米）")).not.toBeNull());
    expect(screen.getByTestId("contract-draft").textContent).toContain("不填，生效时按所租商铺、摊位登记的面积算；没有铺位、不收物业费的填 0");
    type("租金口径", "per_sqm");
    expect(screen.queryByLabelText("计租面积（平方米）")).toBeNull();
    type("租金口径", "monthly_fixed");
    type("计租面积（平方米）", "95.5");
    await waitFor(() => expect(screen.queryByRole("option", { name: /测试商户1/ })).not.toBeNull());
    type("商户编号", "merchant-1");
    type("合同主体编号", "subject-1");
    await waitFor(() => expect(screen.queryByRole("option", { name: /A-101/ })).not.toBeNull());
    const spaces = screen.getByTestId("contract-draft-spaces") as HTMLSelectElement;
    for (const option of Array.from(spaces.options)) option.selected = option.value === "sp_a";
    fireEvent.change(spaces);
    pickDay("生效日期", "1");
    pickDay("到期日期", "28");
    fireEvent.click(screen.getByTestId("contract-draft-next"));
    await waitFor(() => expect(screen.queryByTestId("contract-draft-summary")?.textContent ?? "").toContain("95.5"));
    fireEvent.click(screen.getByTestId("contract-draft-create"));
    await waitFor(() => expect(sent("/api/v1/contracts")).toBeTruthy());
    expect(sent("/api/v1/contracts")!.rent_terms).toMatchObject({ resolved_area_sqm: 95.5 });
  });

  it("草稿编辑带出原值，清空发 null；合同明细显示计租面积", async () => {
    const { sent } = mount([DRAFT]);
    await open("contract-dra1111", "edit-terms");
    await waitFor(() => expect((screen.queryByLabelText("编辑-计租面积（平方米）") as HTMLInputElement | null)?.value).toBe("95.5"));
    type("编辑-计租面积（平方米）", "");
    fireEvent.click(screen.getByTestId("contract-edit-terms-save"));
    await waitFor(() => expect(sent("/contract-dra1111/rent-terms")).toBeTruthy());
    expect(sent("/contract-dra1111/rent-terms")!.rent_terms).toHaveProperty("resolved_area_sqm", null);
    fireEvent.click(screen.getByTestId("contract-contract-dra1111"));
    expect(screen.getByTestId("row-detail-drawer").textContent).toContain("95.5 平方米");
  });

  it("面积变更可填新铺位和变更后的计租面积；每平米计租的不用填；后端拒绝时提示原因", async () => {
    const { sent, setGlobalError } = mount([EFFECTIVE, PER_SQM], "原合同还没登记计租面积，先更正原来的计租面积，再办面积或位置变更");
    await open("contract-eff2222", "detail");
    type("变更类型", "area_change");
    await waitFor(() => expect(screen.queryByLabelText("变更后的计租面积（平方米）")).not.toBeNull());
    expect(screen.getByTestId("contract-amendment-fields").textContent).toContain("填这份合同变更后的总面积；没变就填原数");
    type("变更后的计租面积（平方米）", "160");
    type("变更后月租（元）", "1500");
    type("押金补退办理期限", "2027-04-01");
    type("新经营位置铺位", "sp_new");
    raise();
    await waitFor(() => expect(sent("/contract-eff2222/changes")).toBeTruthy());
    expect(sent("/contract-eff2222/changes")!.payload).toEqual({ base_rent_cent: 150000, deposit_deadline: "2027-04-01", space_ids: ["sp_new"], resolved_area_sqm: 160 });
    await waitFor(() => expect(setGlobalError).toHaveBeenCalledWith(expect.stringContaining("先更正原来的计租面积")));

    await open("contract-sqm3333", "detail");
    await waitFor(() => expect(screen.getByTestId("contract-amendment-fields").textContent).toContain("按新铺位登记面积算"));
    expect(screen.queryByLabelText("变更后的计租面积（平方米）")).toBeNull();
  });

  it("选「原来登记错了」只剩面积和理由；没写理由不提交；变更明细写明从多少改到多少", async () => {
    const { posts, sent, setGlobalError } = mount([EFFECTIVE]);
    await open("contract-eff2222", "detail");
    type("变更类型", "area_change");
    await waitFor(() => expect(screen.queryByLabelText("面积变更原因")).not.toBeNull());
    type("变更后月租（元）", "1500");
    type("面积变更原因", "correction");
    expect(screen.queryByLabelText("变更后月租（元）")).toBeNull();
    expect(screen.queryByLabelText("押金补退办理期限")).toBeNull();
    expect(screen.queryByLabelText("新经营位置铺位")).toBeNull();
    expect(screen.queryByLabelText("新装修截止日")).toBeNull();
    type("正确的计租面积（平方米）", "120");
    raise();
    await waitFor(() => expect(setGlobalError).toHaveBeenCalledWith("更正计租面积须在「申请说明」写明理由"));
    expect(posts).toHaveLength(0);
    fireEvent.change(screen.getByTestId("contract-change-reason"), { target: { value: "起草时少填了 20 平方米" } });
    raise();
    await waitFor(() => expect(sent("/contract-eff2222/changes")).toBeTruthy());
    expect(sent("/contract-eff2222/changes")).toMatchObject({ change_type: "area_change", reason: "起草时少填了 20 平方米" });
    expect(sent("/contract-eff2222/changes")!.payload).toEqual({ correction: true, resolved_area_sqm: 120 });

    fireEvent.click(screen.getByTestId("contract-change-change-fix"));
    expect(screen.getByTestId("row-detail-drawer").textContent).toContain("100 → 120 平方米");
  });
});
