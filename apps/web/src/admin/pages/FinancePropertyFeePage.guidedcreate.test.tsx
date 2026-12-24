import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { FinancePropertyFeePage } from "./FinancePropertyFeePage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 引导式流程 phase-8：新增物业费率改分步引导弹窗（入口→步进→提交带正确 body + 步内校验拦截）。
const PROJECTS = [{ id: "proj-1", code: "P1", name: "示范项目公司" }];
const MERCHANTS = [{ id: "merchant-1", merchant_name: "商户甲", status: "active", leased_area_square_meter: 100 }];
const RATES = [
  { id: "rate-1", project_id: "proj-1", effective_from: null, rate_per_square_meter_cent: 2500, status: "active", created_at: "2026-07-01T00:00:00Z" },
  { id: "rate-2", project_id: "proj-1", effective_from: "2026-08-01", rate_per_square_meter_cent: 2600, min_rate_per_square_meter_cent: 2000,
    max_rate_per_square_meter_cent: 4000, status: "active", created_at: "2026-07-01T00:00:00Z" },
];

function envelope(items: unknown): Response {
  const data = Array.isArray(items)
    ? { items, page: 1, page_size: 50, total: items.length }
    : items;
  return new Response(
    JSON.stringify({ success: true, code: "OK", message: "success", data }),
    { status: 200, headers: { "content-type": "application/json" } },
  );
}

let lastPostBody: unknown = null;
function makeApi(): AdminApi {
  vi.stubGlobal(
    "fetch",
    vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if ((init?.method ?? "GET").toUpperCase() === "POST" && url.includes("/property-fee/rates")) {
        lastPostBody = init?.body ? JSON.parse(String(init.body)) : null;
        return Promise.resolve(envelope([{ id: "rate-new" }]));
      }
      if (url.includes("/property-fee/rates")) return Promise.resolve(envelope(RATES));
      if (url.includes("/platform/projects")) return Promise.resolve(envelope(PROJECTS));
      if (url.includes("/platform/merchants")) return Promise.resolve(envelope(MERCHANTS));
      return Promise.resolve(envelope([]));
    }),
  );
  return new AdminApi("test-token");
}

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

function renderPage() {
  const setActionResult = vi.fn();
  const props: AdminPageProps = {
    api: makeApi(),
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult,
    setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS,
  };
  render(<FinancePropertyFeePage {...props} />);
  return { setActionResult };
}

function fillBounds(min: string, max: string) {
  fireEvent.change(screen.getByTestId("property-fee-rate-min"), { target: { value: min } });
  fireEvent.change(screen.getByTestId("property-fee-rate-max"), { target: { value: max } });
}

describe("FinancePropertyFeePage 引导式新增物业费率(phase-8)", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    lastPostBody = null;
  });

  it("页面默认不展示费率弹窗字段，只留入口按钮（项目选择器仍在页面）", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("property-fee-rate-create-open")).toBeTruthy());
    expect(screen.getByTestId("property-fee-project")).toBeTruthy();
    expect(screen.queryByTestId("property-fee-rate-amount")).toBeNull();
    expect(screen.queryByTestId("property-fee-rate-guided")).toBeNull();
  });

  it("入口→步进→提交：带正确 body（分为单位单价）且成功后关闭弹窗", async () => {
    const { setActionResult } = renderPage();
    await waitFor(() => expect(screen.getByTestId("property-fee-rate-create-open")).toBeTruthy());
    // 等项目名单加载完，projectId 默认落到首个项目。
    await waitFor(() => expect(screen.getByTestId("property-fee-rates-table").textContent).toContain("从一开始"));
    fireEvent.click(screen.getByTestId("property-fee-rate-create-open"));

    fireEvent.change(screen.getByTestId("property-fee-rate-amount"), { target: { value: "28.50" } });
    fillBounds("20", "40");
    fireEvent.change(screen.getByTestId("property-fee-rate-effective-from"), { target: { value: "2026-12-28" } });
    fireEvent.click(screen.getByTestId("property-fee-rate-guided-next"));
    await waitFor(() => expect(screen.getByTestId("property-fee-rate-guided-summary")).toBeTruthy());
    fireEvent.click(screen.getByTestId("property-fee-rate-save"));

    await waitFor(() => expect(lastPostBody).toBeTruthy());
    expect((lastPostBody as { project_id: string }).project_id).toBe("proj-1");
    expect((lastPostBody as { rate_per_square_meter_cent: number }).rate_per_square_meter_cent).toBe(2850);
    await waitFor(() => expect(screen.queryByTestId("property-fee-rate-guided")).toBeNull());
    expect(setActionResult).toHaveBeenCalledWith(expect.objectContaining({ action: "property_fee_rate_saved" }));
  });

  // 第 1100 条 1100-R2（BSM:521「还必须写明取值的上限与下限，超出该区间的配置一律拒绝生效」；规矩 112）。
  it("单价须连同上下限一起填：漏填下限或单价越界不提交，填齐后带三个数；列表显示上下限，没填的写「没填」", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("property-fee-rates-table").textContent).toContain("上下限"));
    await waitFor(() => expect(screen.queryByTestId("property-fee-rate-row-rate-2")?.textContent).toContain("20.00～40.00"));
    expect(screen.getByTestId("property-fee-rate-row-rate-1").textContent).toContain("没填");
    fireEvent.click(screen.getByTestId("property-fee-rate-create-open"));
    fireEvent.change(screen.getByTestId("property-fee-rate-amount"), { target: { value: "28.50" } });
    fireEvent.change(screen.getByTestId("property-fee-rate-effective-from"), { target: { value: "2026-12-28" } });
    for (const [min, max] of [["", "40"], ["29", "40"]] as const) {
      fillBounds(min, max);
      fireEvent.click(screen.getByTestId("property-fee-rate-guided-next"));
      expect(screen.getByTestId("property-fee-rate-guided-error").textContent).toContain("下限和上限");
      expect(screen.queryByTestId("property-fee-rate-guided-summary")).toBeNull();
    }
    expect(lastPostBody).toBeNull();
    fillBounds("20", "40");
    fireEvent.click(screen.getByTestId("property-fee-rate-guided-next"));
    await waitFor(() => expect(screen.getByTestId("property-fee-rate-guided-summary").textContent).toContain("¥20～40"));
    fireEvent.click(screen.getByTestId("property-fee-rate-save"));
    await waitFor(() => expect(lastPostBody).toMatchObject({ rate_per_square_meter_cent: 2850, min_rate_per_square_meter_cent: 2000, max_rate_per_square_meter_cent: 4000 }));
  });

  it("步内校验拦截：单价为负则不进下一步、不提交", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("property-fee-rate-create-open")).toBeTruthy());
    await waitFor(() => expect(screen.getByTestId("property-fee-rates-table").textContent).toContain("从一开始"));
    fireEvent.click(screen.getByTestId("property-fee-rate-create-open"));
    fireEvent.change(screen.getByTestId("property-fee-rate-amount"), { target: { value: "-5" } });
    fireEvent.click(screen.getByTestId("property-fee-rate-guided-next"));
    expect(screen.getByTestId("property-fee-rate-guided-error").textContent).toContain("单价");
    expect(screen.queryByTestId("property-fee-rate-guided-summary")).toBeNull();
    expect(lastPostBody).toBeNull();
  });
});

// 第 1136 条 1136-R8（BSM:521「必须填写生效起始日期，并先存为草案」；规矩 48 起草人自己撤回；规矩 40「姓名（账号）」）：物业费单价按版本填、按版本列。
describe("FinancePropertyFeePage 单价按版本（1136-R8）", () => {
  afterEach(() => vi.unstubAllGlobals());

  const version = (id: string, cent: number, rest: Record<string, unknown>) => ({ id, project_id: "proj-1", rate_per_square_meter_cent: cent,
    min_rate_per_square_meter_cent: 2000, max_rate_per_square_meter_cent: 4000, effective_from: null, status: "active", is_draft: false,
    updated_by: "usr_boss", updated_by_name: null, created_at: "2026-12-01T00:00:00Z", ...rest });
  function mount(drafter: string) {
    const rows = [version("v-draft", 3000, { effective_from: "2026-12-28", is_draft: true, updated_by: drafter, updated_by_name: "李四" }),
      version("v-next", 2800, { effective_from: "2027-01-01", status: "scheduled" }), version("v-now", 2500, {}), version("v-old", 2400, { status: "inactive" })];
    const posts: Array<[string, Record<string, unknown>]> = [];
    const fetchMock = vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (init?.method === "POST") {
        posts.push([url, JSON.parse(String(init.body)) as Record<string, unknown>]);
        return Promise.resolve(envelope({ ...rows[0], id: "v-new" }));
      }
      if (url.includes("/settlement/config/business-date")) return Promise.resolve(envelope({ business_date: "2026-12-24" }));
      if (url.includes("/property-fee/rates")) return Promise.resolve(envelope(rows));
      return Promise.resolve(envelope(url.includes("/platform/projects") ? PROJECTS : []));
    });
    vi.stubGlobal("fetch", fetchMock);
    render(<FinancePropertyFeePage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
    return { posts, listed: () => fetchMock.mock.calls.filter(([url]) => String(url).includes("/property-fee/rates")).length };
  }
  const row = (id: string) => screen.queryByTestId(`property-fee-rate-row-${id}`)?.textContent ?? "";

  it("列出在用、待复核、待生效、已被替换的版本和提交人；别人的草案不能撤回；修改带出在用那版的值", async () => {
    mount("usr_fin_2");
    await waitFor(() => expect(row("v-draft")).toContain("待复核"));
    expect(row("v-draft")).toContain("李四（usr_fin_2）");
    expect(row("v-draft")).toContain("2026年12月28日");
    expect(row("v-next")).toContain("待生效");
    expect(row("v-now")).toContain("在用");
    expect(row("v-old")).toContain("已被替换");
    expect(row("v-now")).not.toContain("usr_boss");
    expect((screen.getByTestId("config-withdraw-v-draft") as HTMLButtonElement).disabled).toBe(true);
    expect(screen.getByTestId("config-withdraw-hint-v-draft").textContent).toBe("只有起草人本人或最高权限能撤回");
    expect(screen.queryByTestId("config-withdraw-v-now")).toBeNull();
    expect(screen.queryByTestId("property-fee-rate-edit-v-next")).toBeNull();
    fireEvent.click(screen.getByTestId("property-fee-rate-edit-v-now"));
    expect((screen.getByTestId("property-fee-rate-amount") as HTMLInputElement).value).toBe("25");
    expect((screen.getByTestId("property-fee-rate-min") as HTMLInputElement).value).toBe("20");
    expect((screen.getByTestId("property-fee-rate-max") as HTMLInputElement).value).toBe("40");
    expect(screen.queryByTestId("row-detail-drawer")).toBeNull();
  });

  it("没填生效起始日期不能提交；提交体带生效起始日期、不带状态和计费期；返回草案时提示等复核", async () => {
    const { posts } = mount("usr_fin_2");
    await waitFor(() => expect(screen.getByTestId("property-fee-rates-table").textContent).toContain("生效起始日期"));
    await waitFor(() => expect(row("v-now")).toContain("在用"));
    fireEvent.click(screen.getByTestId("property-fee-rate-create-open"));
    fireEvent.change(screen.getByTestId("property-fee-rate-amount"), { target: { value: "28.5" } });
    fillBounds("20", "40");
    fireEvent.click(screen.getByTestId("property-fee-rate-guided-next"));
    expect(screen.getByTestId("property-fee-rate-guided-error").textContent).toContain("生效起始日期");
    const date = screen.getByTestId("property-fee-rate-effective-from");
    await waitFor(() => expect(date.getAttribute("min")).toBe("2026-12-24"));
    fireEvent.change(date, { target: { value: "2026-12-28" } });
    fireEvent.click(screen.getByTestId("property-fee-rate-guided-next"));
    fireEvent.click(await screen.findByTestId("property-fee-rate-save"));
    await waitFor(() => expect(posts).toHaveLength(1));
    expect(posts[0]![1]).toMatchObject({ project_id: "proj-1", rate_per_square_meter_cent: 2850, effective_from: "2026-12-28" });
    expect(posts[0]![1]).not.toHaveProperty("status");
    expect(posts[0]![1]).not.toHaveProperty("effective_period");
    await waitFor(() => expect(screen.getByTestId("config-saved-notice").textContent).toBe("已提交，等另一位同事在结算配置中心复核转正"));
  });

  it("本人的草案能撤回，撤回后重取列表", async () => {
    const { posts, listed } = mount("u1");
    await waitFor(() => expect(row("v-draft")).toContain("撤回"));
    expect(screen.queryByTestId("config-withdraw-hint-v-draft")).toBeNull();
    const before = listed();
    fireEvent.click(screen.getByTestId("config-withdraw-v-draft"));
    await waitFor(() => expect(posts.map(([url]) => url.replace(/^https?:\/\/[^/]+/, ""))).toEqual(["/api/v1/settlement/config/property_fee_rate/v-draft/withdraw"]));
    await waitFor(() => expect(listed()).toBe(before + 1));
  });
});
