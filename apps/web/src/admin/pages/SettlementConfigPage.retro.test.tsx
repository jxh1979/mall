// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { SettlementConfigPage } from "./SettlementConfigPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 第十八批 CR 段第 395 条 395-R1（BSM:521「确需追溯适用到生效日之前的，属于例外，必须单独申请、说明追溯范围与理由，经最高权限审批后才可执行，
// 追溯的范围与影响金额逐笔留痕。」；第十八批裁决 82「申请时系统按新版本逐笔重算、列出逐笔影响金额；最高权限批准后……自动补记调整、多退少补」）：
// 结算配置中心「追溯适用申请」页签——选已生效的配置版本、填追溯起始日期与理由提交；列出各申请的状态与逐笔影响金额（少补／多退）。
const VERSION = { config_type: "commission_rate", config_id: "bcrc_d_v1", summary: "卡座提成费率：项目 prj_1 · 商户 bar_1 · 销售人员 · 2000 万分比",
  effective_from: "2026-11-16" };
const PENDING = {
  id: "scra_1", config_type: "commission_rate", config_id: "bcrc_d_v1", retro_from: "2026-11-01", retro_to: "2026-11-15",
  reason: "提成比例 15 日谈定，自当月 1 日起执行", status: "pending_review", review_id: "rv_1", impact_total_cent: 2500,
  submitted_by: "usr_cfg", submitted_at: "2026-11-15T08:00:00Z", decided_at: null, executed_at: null,
  items: [
    { document_type: "bar_commission_calculation", document_id: "cm_a", business_date: "2026-11-03", original_config_id: null,
      original_amount_cent: 15000, retro_amount_cent: 20000, impact_cent: 5000, adjustment_ref: null },
    { document_type: "bar_commission_calculation", document_id: "cm_b", business_date: "2026-11-04", original_config_id: null,
      original_amount_cent: 12500, retro_amount_cent: 10000, impact_cent: -2500, adjustment_ref: null },
  ],
};
const SUBMITTED = { ...PENDING, id: "scra_2", retro_from: "2026-11-05", items: [], impact_total_cent: 0 };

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
      return Promise.resolve(envelope(SUBMITTED));
    }
    if (url.includes("/settlement/config/retro-applications")) {
      return Promise.resolve(envelope({ versions: [VERSION], applications: writes.length ? [SUBMITTED, PENDING] : [PENDING] }));
    }
    if (url.includes("/settlement/config/overview")) {
      return Promise.resolve(envelope({ platform_defaults: [], pending_draft_count: 0, pending_drafts: [] }));
    }
    if (url.includes("/settlement/config/distribution-scheme")) {
      return Promise.resolve(envelope({ versions: [], missing_rows: [], incentive_applications: [],
        notice_period: { period_value: 1, period_unit: "month", min_value: null, max_value: null } }));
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
  };
  render(<SettlementConfigPage {...props} />);
}

describe("SettlementConfigPage 追溯适用申请（395-R1）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    writes.length = 0;
  });

  it("列出可申请的版本与申请逐笔影响金额；缺理由前端拦下；填齐后按蛇形键提交配置类型、版本、追溯起始日期与理由", async () => {
    renderPage();
    await waitFor(() => expect(screen.queryByTestId("retro-application-scra_1")?.textContent).toContain("待最高权限审批"));
    await waitFor(() => expect(screen.getByTestId("retro-version").querySelectorAll("option")).toHaveLength(2));
    const row = screen.getByTestId("retro-application-scra_1").textContent ?? "";
    expect(row).toContain("卡座提成费率");
    expect(row).toContain("2026年11月1日 至 2026年11月15日");
    expect(screen.getByTestId("retro-item-scra_1-cm_a").textContent).toContain("少补 ¥50.00");
    expect(screen.getByTestId("retro-item-scra_1-cm_b").textContent).toContain("多退 ¥25.00");

    fireEvent.change(screen.getByTestId("retro-version"), { target: { value: "commission_rate|bcrc_d_v1" } });
    fireEvent.change(screen.getByTestId("retro-from"), { target: { value: "2026-11-05" } });
    fireEvent.click(screen.getByTestId("retro-submit"));
    await waitFor(() => expect(screen.getByTestId("retro-error").textContent).toContain("理由必填"));
    expect(writes).toHaveLength(0);

    fireEvent.change(screen.getByTestId("retro-reason"), { target: { value: "支付合同续签晚于起始日" } });
    fireEvent.click(screen.getByTestId("retro-submit"));
    await waitFor(() => expect(writes).toHaveLength(1));
    expect(writes[0]?.url).toContain("/api/v1/settlement/config/retro-applications");
    expect(writes[0]?.body).toMatchObject({ config_type: "commission_rate", config_id: "bcrc_d_v1", retro_from: "2026-11-05",
      reason: "支付合同续签晚于起始日" });
    expect(writes[0]?.body.idempotency_key).toBeTruthy();
    await waitFor(() => expect(screen.queryByTestId("retro-application-scra_2")).not.toBeNull());
  });
});
