// 文件版本：V0.02
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { FinanceDividendsPage } from "./FinanceDividendsPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 第十八批 DF 段 459-R5 J459-28（判-3②「划了哪些就给哪些」）：外审、只授分红查看权的平台财务读不到商户名单（403）时，
// 计算单主表照常显示，表上方写明商户名单读取失败、商户一栏先显示编号，不报全局错误。
// 459-R6 J459-17（PGM:436「分红方案提交时须附借款清偿情况」）：详情里的借款清偿情况按该单取（statement_id），不再按商户取眼下全部借款。
const MERCHANTS = [{ id: "merchant-9", merchant_name: "酒吧九", status: "active" }];
const STATEMENT = {
  id: "divs_audit_1", merchant_id: "merchant-9", plan_id: "divp_9", kind: "official", period_label: "2097-03",
  period_start: "2097-03-01", period_end: "2097-03-31", net_profit_cent: 1000000, distributable_cent: 1000000,
  principal_gross_cent: 200000, tax_cent: 40000, principal_net_cent: 160000, payout_cent: 160000, status: "approved",
};

function text(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), { status, headers: { "content-type": "text/plain" } });
}
const ok = (data: unknown) => text(200, { success: true, code: "OK", message: "success", data });
const VIEW_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: ["finance.dividend.view"], denies: [], wildcard: false } };

function renderPage(options: { merchantsForbidden: boolean }) {
  const urls: string[] = [];
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL) => {
    const url = String(input);
    urls.push(url);
    if (url.includes("/platform/merchants")) {
      return Promise.resolve(options.merchantsForbidden
        ? text(403, { success: false, code: "FORBIDDEN", detail_code: "PLATFORM_SCOPE_REQUIRED", message: "外包供应商无权查看平台级数据" })
        : ok(MERCHANTS));
    }
    if (url.includes("/dividends/reserve-releases")) return Promise.resolve(ok({ items: [], page: 1, page_size: 20, total: 0 }));
    if (url.includes("/dividends/statements/divs_audit_1")) return Promise.resolve(ok({ statement: STATEMENT, lines: [] }));
    if (url.includes("/dividends/statements")) return Promise.resolve(ok({ items: [STATEMENT], page: 1, page_size: 20, total: 1 }));
    return Promise.resolve(ok([]));
  }));
  const setGlobalError = vi.fn();
  const props: AdminPageProps = {
    api: new AdminApi("test-token"),
    user: { id: "usr_ext_audit", username: "外审", accountType: "outsourced_vendor" },
    setActionResult: vi.fn(),
    setGlobalError,
    effectivePermissions: VIEW_PERMS,
  };
  render(<FinanceDividendsPage {...props} />);
  return { urls, setGlobalError };
}

describe("FinanceDividendsPage 外审与只授查看权的平台财务（第十八批 DF 段 459-R5、459-R6）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("商户名单读不到：计算单主表照常显示、商户一栏显示编号，表上方写明商户名单读取失败，不报全局错误", async () => {
    const { setGlobalError } = renderPage({ merchantsForbidden: true });
    await waitFor(() => expect(screen.queryByTestId("dividend-statement-row-divs_audit_1")).not.toBeNull());
    expect(screen.getByTestId("dividend-statement-row-divs_audit_1").textContent).toContain("merchant-9");
    const degraded = screen.getByTestId("finance-dividends-merchants-degraded").textContent ?? "";
    expect(degraded).toContain("商户名单读取失败");
    expect(degraded).toContain("外包供应商无权查看平台级数据");
    expect(degraded).toContain("商户一栏先显示编号");
    expect(setGlobalError.mock.calls.filter(([value]) => value)).toEqual([]);
  });

  it("点开计算单详情：借款清偿情况按该单取（statement_id），不再按商户取", async () => {
    const { urls } = renderPage({ merchantsForbidden: false });
    await waitFor(() => expect(screen.queryByTestId("dividend-statement-row-divs_audit_1")).not.toBeNull());
    fireEvent.click(screen.getByTestId("dividend-statement-row-divs_audit_1"));
    await waitFor(() => expect(urls.some((url) => url.includes("/dividends/loans?statement_id=divs_audit_1"))).toBe(true));
    expect(urls.some((url) => url.includes("loans?merchant_id="))).toBe(false);
  });
});
