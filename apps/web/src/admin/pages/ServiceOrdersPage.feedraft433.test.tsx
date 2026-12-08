// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { AdminApi } from "../client/adminClient";
import { ServiceOrdersPage } from "./ServiceOrdersPage";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 第十八批 CZ 段第 433 条 433-R2（BSM:521「先存为草案、经高敏权限“转正”审批通过后按指定日期生效」；BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，
//   不需要经过任何审批。」）：最高权限本人提交管理费草案即转正——提交按钮与页头写明；复核人等于起草人的草案写「已转正（最高权限本人提交）」，不写「已复核」。
//   真实 AdminApi（蛇形键响应经客户端转驼峰），假响应用文本体。
const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
const MASTER = { id: "usr_master_authority", username: "master-authority", accountType: "master_authority" };
const STAFF = { id: "u1", username: "admin", accountType: "platform_admin" };

function catalog(requestedBy: string, approvedBy: string) {
  return '{"items":[{"id":"svc-a","name":"点舞","price_cent":10000,"duration_minutes":30,"active":true,"archived_at":null,"delete_status":"none",'
    + '"mgmt_fee_mode":"percent","mgmt_fee_value":1000,"fee_version":1,"next_mgmt_fee_mode":"percent","next_mgmt_fee_value":1500,'
    + `"next_effective_from":"2026-12-10","next_requested_by":"${requestedBy}","next_approved_by":"${approvedBy}"}],"page":1,"page_size":50,"total":1}`;
}

function okBody(data: string): Response {
  return new Response(`{"success":true,"code":"OK","message":"success","data":${data}}`,
    { status: 200, headers: { "content-type": "application/json" } });
}

function renderPage(user: typeof STAFF, catalogBody: string) {
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if ((init?.method ?? "GET") !== "GET") return okBody('{"id":"svc-a"}');
    if (url.includes("/services/catalog/all")) return okBody(catalogBody);
    return okBody('{"items":[],"page":1,"page_size":50,"total":0}');
  }));
  const props = { api: new AdminApi(), user, setActionResult: vi.fn(), setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS } as unknown as AdminPageProps;
  render(<ServiceOrdersPage {...props} />);
  return props;
}

// 未存档行有「提交管理费草案」「存档」两个动作，收在「操作▾」下拉里：展开后等草案项出现再点。
async function openFeeDraft() {
  fireEvent.click(screen.getByTestId("svc-catalog-actions-svc-a"));
  await waitFor(() => expect(screen.getByTestId("svc-fee-draft-svc-a")).toBeTruthy());
  fireEvent.click(screen.getByTestId("svc-fee-draft-svc-a"));
}

describe("ServiceOrdersPage 433-R2 最高权限本人提交管理费草案即转正的页面写法", () => {
  afterEach(() => { vi.restoreAllMocks(); vi.unstubAllGlobals(); });

  it("433-R2：最高权限本人——提交按钮写明即转正、页头补句、本人提交的草案写已转正", async () => {
    renderPage(MASTER, catalog("usr_master_authority", "usr_master_authority"));

    await waitFor(() => expect(screen.getByTestId("svc-catalog-fee-svc-a").textContent).toContain("已转正（最高权限本人提交）"));
    expect(screen.getByTestId("svc-catalog-fee-svc-a").textContent).not.toContain("已复核");
    expect(screen.getByTestId("service-orders-page").textContent).toContain("管理费变更须提交草案、他人复核并指定生效日（最高权限本人提交的即转正）。");

    await openFeeDraft();
    expect(screen.getByTestId("svc-fee-draft-submit")).toHaveTextContent("提交（最高权限本人提交即转正）");

    fireEvent.click(screen.getByRole("button", { name: "查看服务项目详情" }));
    await waitFor(() => expect(screen.getByTestId("row-detail-drawer").textContent).toContain("已转正（最高权限本人提交）"));
  });

  it("433-R2：其他人——按钮仍为提交草案、他人复核的写已复核、页头同样补句", async () => {
    renderPage(STAFF, catalog("u2", "u3"));

    await waitFor(() => expect(screen.getByTestId("svc-catalog-fee-svc-a").textContent).toContain("已复核"));
    expect(screen.getByTestId("svc-catalog-fee-svc-a").textContent).not.toContain("已转正");
    expect(screen.getByTestId("service-orders-page").textContent).toContain("（最高权限本人提交的即转正）");

    await openFeeDraft();
    expect(screen.getByTestId("svc-fee-draft-submit")).toHaveTextContent("提交草案");
    expect(screen.getByTestId("svc-fee-draft-submit")).not.toHaveTextContent("最高权限");
  });
});
