// 文件版本：V0.02
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { FinanceDividendsPage } from "./FinanceDividendsPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 第十八批 AX 段第 271 条 271-R2（BSM:1776「……安全阈值，全平台统一可配，调整须经财务、税务、法务三审并由顶层平台公司最终确认，出厂默认 20%，须同时配置
// 上下限」「税率以参数形式配置，不在业务页面硬编码」）：持股分红页的分红代扣个税税率面板——列出全平台统一的税率版本（出厂 20%），提交新税率带税率、上下限、
// 生效起始日期、理由与财务、税务、法务三条线最终审批人；下限大于税率前端拦下不发请求。
const FACTORY = { id: "dtrv_factory", rate_bps: 2000, min_bps: null, max_bps: null, effective_from: null, status: "approved",
  reason: "出厂默认 20%（BSM:1776）", review_id: null, rounding_mode: null, created_by: null };
// 第十八批 DS 段第 697 条（JDS-18）与第 710 条（JDS-28、JDS-29）：本人提交、别人提交的审批中版本与已撤回的版本。
const MINE = { ...FACTORY, id: "dtrv_mine", rate_bps: 2500, min_bps: 1000, max_bps: 3000, effective_from: "2027-01-01", status: "pending_review",
  reason: "按扣缴端口径调整", review_id: "svr_mine", rounding_mode: "UP", created_by: "u1" };
const OTHERS = { ...MINE, id: "dtrv_other", effective_from: "2027-02-01", review_id: "svr_other", rounding_mode: "HALF_UP", created_by: "usr_fin_b" };
const GONE = { ...MINE, id: "dtrv_gone", effective_from: "2026-12-01", status: "withdrawn", review_id: "svr_gone", rounding_mode: "DOWN" };

const writes: { url: string; body: Record<string, unknown> }[] = [];

function envelope(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }),
    { status: 200, headers: { "content-type": "application/json" } });
}

function makeApi(): AdminApi {
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const method = (init?.method ?? "GET").toUpperCase();
    if (method === "POST") {
      writes.push({ url, body: init?.body ? JSON.parse(String(init.body)) : {} });
      return Promise.resolve(envelope({ ...FACTORY, id: "dtrv_new", rate_bps: 2500, status: "pending_review" }));
    }
    if (url.includes("/dividends/tax-rates")) return Promise.resolve(envelope([MINE, OTHERS, GONE, FACTORY]));
    if (url.includes("/dividends/statements") || url.includes("/dividends/reserve-releases")) {
      return Promise.resolve(envelope({ items: [], page: 1, page_size: 20, total: 0 }));
    }
    return Promise.resolve(envelope([]));
  }));
  return new AdminApi("test-token");
}

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

function renderPage() {
  const props: AdminPageProps = {
    api: makeApi(),
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS,
    navigateTo: vi.fn(),
  };
  render(<FinanceDividendsPage {...props} />);
}

function fill(rate: string, min: string, max: string) {
  fireEvent.change(screen.getByTestId("dividend-tax-rate-percent"), { target: { value: rate } });
  fireEvent.change(screen.getByTestId("dividend-tax-rate-min"), { target: { value: min } });
  fireEvent.change(screen.getByTestId("dividend-tax-rate-max"), { target: { value: max } });
  fireEvent.change(screen.getByTestId("dividend-tax-rate-from"), { target: { value: "2026-12-01" } });
  fireEvent.change(screen.getByTestId("dividend-tax-rate-reason"), { target: { value: "依据个人所得税法调整" } });
  fireEvent.change(screen.getByTestId("dividend-tax-rate-finance_review"), { target: { value: "usr_fin" } });
  fireEvent.change(screen.getByTestId("dividend-tax-rate-tax_review"), { target: { value: "usr_tax" } });
  fireEvent.change(screen.getByTestId("dividend-tax-rate-legal_review"), { target: { value: "usr_legal" } });
}

describe("FinanceDividendsPage 分红代扣个税税率（271-R2）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    writes.length = 0;
  });

  it("列出出厂版本 20%；下限大于税率前端拦下；填齐后按蛇形键提交税率、上下限、生效起始日期、理由与三条线最终审批人", async () => {
    renderPage();
    await waitFor(() => expect(screen.queryByTestId("dividend-tax-rate-row-dtrv_factory")?.textContent).toContain("20%"));
    expect(screen.getByTestId("dividend-tax-rate-row-dtrv_factory").textContent).toContain("出厂默认");
    expect(screen.getByTestId("dividend-tax-rate-row-dtrv_factory").textContent).toContain("已生效");

    fill("25", "30", "40");
    fireEvent.click(screen.getByTestId("dividend-tax-rate-submit"));
    await waitFor(() => expect(screen.getByTestId("dividend-tax-rate-error").textContent).toContain("下限 ≤ 税率 ≤ 上限"));
    expect(writes).toHaveLength(0);

    fill("25", "10", "30");
    // 第十八批 DS 段第 697 条 697-R3（JDS-18）：舍入方式必选，没选前端拦下；选「见分进一」蛇形键提交 UP。
    fireEvent.click(screen.getByTestId("dividend-tax-rate-submit"));
    await waitFor(() => expect(screen.queryByTestId("dividend-tax-rate-error")?.textContent ?? "").toContain("请选择舍入方式。"));
    expect(writes).toHaveLength(0);
    expect(screen.getByTestId("dividend-tax-rate-rounding").textContent).toContain("见分进一");
    fireEvent.change(screen.getByTestId("dividend-tax-rate-rounding"), { target: { value: "UP" } });
    fireEvent.click(screen.getByTestId("dividend-tax-rate-submit"));
    await waitFor(() => expect(writes).toHaveLength(1));
    expect(writes[0]?.url).toContain("/api/v1/finance/dividends/tax-rates");
    expect(writes[0]?.body).toMatchObject({
      rate_bps: 2500, min_bps: 1000, max_bps: 3000, effective_from: "2026-12-01", reason: "依据个人所得税法调整", rounding_mode: "UP",
      parallel_lines: [
        { line_code: "finance_review", final_approver_id: "usr_fin" },
        { line_code: "tax_review", final_approver_id: "usr_tax" },
        { line_code: "legal_review", final_approver_id: "usr_legal" },
      ],
    });
  });

  // 第十八批 DS 段第 697 条 697-R3（JDS-17、JDS-18）与第 710 条 710-R2（规矩 48；JDS-28、JDS-29、JDS-33；规矩 36）。
  it("版本表有舍入列（出厂版本未填写「未填（须另报版本）」）、已撤回中文；审批中的版本提交人本人可撤回，别人看到的撤回钮置灰并写明原因", async () => {
    renderPage();
    await waitFor(() => expect(screen.queryByTestId("dividend-tax-rate-row-dtrv_factory")?.textContent ?? "").toContain("未填（须另报版本）"));
    expect(screen.getByTestId("dividend-tax-rate-table").textContent).toContain("舍入方式");
    expect(screen.getByTestId("dividend-tax-rate-row-dtrv_mine").textContent).toContain("见分进一");
    expect(screen.getByTestId("dividend-tax-rate-row-dtrv_gone").textContent).toContain("已撤回");
    expect(screen.getByTestId("dividend-tax-rate-table").textContent).not.toMatch(/withdrawn|HALF_UP|DOWN/);
    expect(screen.getByTestId("dividend-tax-rate-panel").textContent).toContain("已批准的不能撤回");
    expect(screen.queryByTestId("dividend-tax-rate-withdraw-dtrv_gone")).toBeNull();
    expect(screen.queryByTestId("dividend-tax-rate-withdraw-dtrv_factory")).toBeNull();
    expect((screen.getByTestId("dividend-tax-rate-withdraw-dtrv_other") as HTMLButtonElement).disabled).toBe(true);
    expect(screen.getByTestId("dividend-tax-rate-withdraw-hint-dtrv_other").textContent).toContain("只有提交人本人或最高权限能撤回");
    await waitFor(() => expect((screen.getByTestId("dividend-tax-rate-withdraw-dtrv_mine") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("dividend-tax-rate-withdraw-dtrv_mine"));
    await waitFor(() => expect(writes).toHaveLength(1));
    expect(writes[0]?.url).toContain("/api/v1/finance/dividends/tax-rates/dtrv_mine/withdraw");
    expect(typeof writes[0]?.body.idempotency_key).toBe("string");
  });
});
