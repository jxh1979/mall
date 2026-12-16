// 文件版本：V0.04
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { FinanceDividendsPage } from "./FinanceDividendsPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 第十八批 AQ 段第 234 条 234-R1（BSM:521「每次改动生成新版本，必须填写生效起始日期，并先存为草案、经高敏权限“转正”审批通过后按指定日期生效」；
// PGM:666「持股分红的方案配置……由最高权限审批」）：方案表每行一个版本；修改＝在生效中或待生效版本上提交新版本（生效起始日期与理由必填），
// 待审批版本可跳审批原件，同商户有待审批版本时各行「修改」禁用。
const MERCHANTS = [{ id: "merchant-1", merchant_name: "酒吧甲", status: "active" }];
const BASE = {
  merchant_id: "merchant-1", principal_user_id: "usr_principal", platform_share_bps: 8000, platform_share_min_bps: 5000, platform_share_max_bps: 9000,
  period_type: "semiannual", period_min_months: 3, period_max_months: 12, revenue_domains: ["bar"], payout_pay_slot: 1,
  status: "active", reason: "按工商登记持股比例",
};
const IN_FORCE = { ...BASE, id: "divp_now", effective_from: "2026-01-01", version_state: "in_force" };
const SUPERSEDED = { ...BASE, id: "divp_old", effective_from: "2025-01-01", version_state: "superseded" };
const PENDING = {
  ...BASE, id: "divp_new", platform_share_bps: 7000, effective_from: "2026-12-01", reason: "主理人增资",
  status: "pending_review", review_id: "review_div_1", version_state: "pending",
};

let plans: unknown[] = [IN_FORCE, SUPERSEDED];
const writes: { method: string; url: string; body: Record<string, unknown> }[] = [];
const requested: string[] = [];

function envelope(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }),
    { status: 200, headers: { "content-type": "application/json" } });
}

function makeApi(): AdminApi {
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const method = (init?.method ?? "GET").toUpperCase();
    requested.push(url);
    if (method === "POST" || method === "PUT") {
      writes.push({ method, url, body: init?.body ? JSON.parse(String(init.body)) : {} });
      plans = [PENDING, IN_FORCE, SUPERSEDED];
      return Promise.resolve(envelope(PENDING));
    }
    if (url.includes("/settlement/config/business-date")) return Promise.resolve(envelope({ business_date: "2026-12-15" }));
    if (url.includes("/dividends/plans")) return Promise.resolve(envelope(plans));
    if (url.includes("/dividends/statements") || url.includes("/dividends/reserve-releases")) {
      return Promise.resolve(envelope({ items: [], page: 1, page_size: 20, total: 0 }));
    }
    if (url.includes("/platform/merchants")) return Promise.resolve(envelope(MERCHANTS));
    return Promise.resolve(envelope([]));
  }));
  return new AdminApi("test-token");
}

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

function renderPage(user: AdminPageProps["user"] = { id: "u1", username: "admin", accountType: "platform_admin" }) {
  const navigateTo = vi.fn();
  const props: AdminPageProps = {
    api: makeApi(),
    user,
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS,
    navigateTo,
  };
  render(<FinanceDividendsPage {...props} />);
  return { navigateTo };
}

describe("FinanceDividendsPage 分红方案版本（234-R1）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    plans = [IN_FORCE, SUPERSEDED];
    writes.length = 0;
    requested.length = 0;
  });

  it("已被取代的版本不能修改；生效起始日期必填；提交新版本带生效起始日期与理由，待审批行可看审批原件、同商户修改禁用", async () => {
    const { navigateTo } = renderPage();
    await waitFor(() => expect(screen.getByTestId("dividend-plan-row-divp_now").textContent).toContain("酒吧甲"));
    expect(screen.getByTestId("dividend-plan-row-divp_now").textContent).toContain("生效中");
    expect(screen.getByTestId("dividend-plan-row-divp_old").textContent).toContain("已被新版本取代");
    expect(screen.queryByTestId("dividend-plan-edit-divp_old")).toBeNull();

    fireEvent.click(screen.getByTestId("dividend-plan-edit-divp_now"));
    // 第十八批 DR 段第 622 条 622-R4⑤：生效起始日期可填今天，填今天的批准即生效。
    await waitFor(() => expect(screen.queryByTestId("dividend-plan-guided")?.textContent ?? "")
      .toContain("生效起始日期可填今天；提交后经最高权限审批，批准后自该日起生效（填今天的批准即生效）。"));
    fireEvent.change(screen.getByTestId("dividend-plan-effective-from"), { target: { value: "" } });
    fireEvent.click(screen.getByTestId("dividend-plan-guided-next"));
    expect(screen.getByTestId("dividend-plan-guided-error").textContent).toContain("请填写生效起始日期");
    expect(writes).toHaveLength(0);

    fireEvent.change(screen.getByTestId("dividend-plan-effective-from"), { target: { value: "2026-12-01" } });
    fireEvent.click(screen.getByTestId("dividend-plan-guided-next"));
    expect(screen.getByTestId("dividend-plan-guided-error").textContent).toContain("请填写调整理由");
    fireEvent.change(screen.getByTestId("dividend-plan-reason"), { target: { value: "主理人增资" } });
    fireEvent.change(screen.getByTestId("dividend-plan-share"), { target: { value: "70" } });
    fireEvent.click(screen.getByTestId("dividend-plan-guided-next"));
    await waitFor(() => expect(screen.getByTestId("dividend-plan-guided-summary").textContent).toContain("2026-12-01"));
    expect(screen.getByTestId("dividend-plan-save").textContent).toContain("提交最高权限审批");
    fireEvent.click(screen.getByTestId("dividend-plan-save"));

    await waitFor(() => expect(writes).toHaveLength(1));
    expect(writes[0]).toMatchObject({
      method: "PUT", body: { effective_from: "2026-12-01", reason: "主理人增资", platform_share_bps: 7000 },
    });
    expect(writes[0]?.url).toContain("/api/v1/finance/dividends/plans/divp_now");

    await waitFor(() => expect(screen.getByTestId("dividend-plan-row-divp_new").textContent).toContain("待审批"));
    expect(screen.getByTestId("dividend-plan-notice").textContent).toContain("已提交最高权限审批，批准后自生效起始日起生效");
    expect((screen.getByTestId("dividend-plan-edit-divp_now") as HTMLButtonElement).disabled).toBe(true);
    expect(screen.queryByTestId("dividend-plan-edit-divp_new")).toBeNull();
    fireEvent.click(screen.getByTestId("dividend-plan-review-divp_new"));
    expect(navigateTo).toHaveBeenCalledWith("ADM-GOV-009", "review_div_1");
  });

  // 第十八批 DR 段第 622 条 622-R9③（JDR-11 日期框最早今天）：生效起始日期最早可选该商户当前营业日，由后端营业日读口按所选商户给。
  it("修改弹窗的生效起始日期最早可选该商户当前营业日", async () => {
    renderPage();
    await waitFor(() => expect(screen.queryByTestId("dividend-plan-row-divp_now")?.textContent ?? "").toContain("酒吧甲"));
    fireEvent.click(screen.getByTestId("dividend-plan-edit-divp_now"));
    await waitFor(() => expect(screen.queryByTestId("dividend-plan-effective-from")?.getAttribute("min") ?? "").toBe("2026-12-15"));
    expect(requested.some((url) => url.includes("/api/v1/settlement/config/business-date?merchant_id=merchant-1"))).toBe(true);
  });

  // 第十八批 DR 段第 622 条（2026-12-15 18DR 控制席判定第 7 点，JDR2-03；规矩 19）：待审批版本的生效起始日期已早于该商户当前营业日（后端给 effective_timing=passed，
  // 与批准时记已过期同一判断）时，版本表写明「生效起始日期已过，批准后不生效，须重报」；未过的待审批行不写。
  it("待审批版本生效起始日期已过时版本表写明批准后不生效、须重报", async () => {
    plans = [
      { ...PENDING, effective_timing: "passed" },
      { ...PENDING, id: "divp_today", merchant_id: "merchant-2", review_id: "review_div_2", effective_timing: "today" },
      IN_FORCE, SUPERSEDED,
    ];
    renderPage();
    await waitFor(() => expect(screen.queryByTestId("dividend-plan-row-divp_new")?.textContent ?? "")
      .toContain("生效起始日期已过，批准后不生效，须重报"));
    expect(screen.getByTestId("dividend-plan-row-divp_new").textContent).toContain("待审批");
    expect(screen.getByTestId("dividend-plan-row-divp_today").textContent).toContain("待审批");
    expect(screen.getByTestId("dividend-plan-row-divp_today").textContent).not.toContain("生效起始日期已过");
  });

  // 第十八批 DS 段第 624 条 624-R2（看-14「允许任意日期改，系统需要出一张过渡期单补期。」；JDS-05；规矩 19）：改周期类型的版本留下过渡期时（后端给
  // transition_period_label），版本表在该版写明「改周期留下过渡期 X，请按此标签出单」；出单与暂不分红的期间标签提示补过渡期写法。
  it("改周期留下过渡期的版本写明按过渡期标签出单，出单期间标签提示带过渡期写法", async () => {
    plans = [{ ...IN_FORCE, period_type: "monthly", transition_period_label: "2026-01~2026-01" }, SUPERSEDED];
    renderPage();
    await waitFor(() => expect(screen.queryByTestId("dividend-plan-transition-divp_now")?.textContent ?? "")
      .toContain("改周期留下过渡期 2026-01~2026-01，请按此标签出单"));
    expect(screen.queryByTestId("dividend-plan-transition-divp_old")).toBeNull();
    expect(screen.getByTestId("dividend-compute-label").getAttribute("placeholder") ?? "").toContain("过渡期 2026-01~2026-02");
  });

  // 第十八批 DS 段第 729 条 729-R2（规矩 48「送审的申请没批的能撤回：申请人自己撤回，审批人那边的单子一并撤掉」；2026-12-15 18DS 控制席判定第 3、4 点；
  // JDS-28 只限提交人本人或最高权限；JDS-29 不填理由）：待审批版本行有「撤回」，提交人本人点击即 POST /plans/{id}/withdraw（请求体只有幂等键）；
  // 不是提交人的置灰并写明原因；已撤回的版本写「已撤回」、没有撤回钮；方案区写明已批准的不能撤回、另提一版须晚一天。
  it("729：待审批版本提交人可撤回，非提交人置灰写明原因，已撤回的版本写已撤回", async () => {
    plans = [
      { ...PENDING, updated_by: "u1" },
      { ...PENDING, id: "divp_other", merchant_id: "merchant-2", review_id: "review_div_2", updated_by: "u9" },
      { ...BASE, id: "divp_wd", merchant_id: "merchant-3", status: "withdrawn", version_state: "withdrawn", effective_from: "2026-12-01", updated_by: "u1" },
      IN_FORCE,
    ];
    renderPage();
    await waitFor(() => expect(screen.queryByTestId("dividend-plan-withdraw-divp_new")?.textContent ?? "").toContain("撤回"));
    expect((screen.getByTestId("dividend-plan-withdraw-divp_other") as HTMLButtonElement).disabled).toBe(true);
    expect(screen.getByTestId("dividend-plan-withdraw-hint-divp_other").textContent).toContain("只有提交人本人或最高权限能撤回");
    expect(screen.getByTestId("dividend-plan-row-divp_wd").textContent).toContain("已撤回");
    expect(screen.queryByTestId("dividend-plan-withdraw-divp_wd")).toBeNull();
    expect(screen.queryByTestId("dividend-plan-withdraw-divp_now")).toBeNull();
    expect(screen.getByTestId("finance-dividends-page").textContent).toContain("已批准的不能撤回，不要的话另提一版新版本，同一生效起始日会被拒，只能填晚一天的日期");

    await waitFor(() => expect((screen.getByTestId("dividend-plan-withdraw-divp_new") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("dividend-plan-withdraw-divp_new"));
    await waitFor(() => expect(writes).toHaveLength(1));
    expect(writes[0]?.method).toBe("POST");
    expect(writes[0]?.url).toContain("/api/v1/finance/dividends/plans/divp_new/withdraw");
    expect(Object.keys(writes[0]?.body ?? {})).toEqual(["idempotency_key"]);
  });

  it("729：最高权限撤别人提交的待审批版本不置灰", async () => {
    plans = [{ ...PENDING, updated_by: "u9" }, IN_FORCE];
    renderPage({ id: "usr_master_authority", username: "master-authority", accountType: "master_authority" });
    await waitFor(() => expect(screen.queryByTestId("dividend-plan-withdraw-divp_new")?.textContent ?? "").toContain("撤回"));
    expect((screen.getByTestId("dividend-plan-withdraw-divp_new") as HTMLButtonElement).disabled).toBe(false);
    expect(screen.queryByTestId("dividend-plan-withdraw-hint-divp_new")).toBeNull();
  });
});
