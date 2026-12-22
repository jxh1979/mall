// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import { ServiceOrdersPage } from "./ServiceOrdersPage";
import type { AdminApiClient, AdminPageProps, AdminUser, EffectivePermissionsState } from "../types";

// 第十八批 FS 段第 601、668、731 条（rules-decided 第 36 条 J457-07「不让人再点撞『无权』」）：系统事先知道必被拒的先灰显并写明原因。
const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
const MASTER: AdminUser = { id: "usr_master_authority", username: "master-authority", accountType: "master_authority" };
const ADMIN: AdminUser = { id: "u1", username: "admin", accountType: "platform_admin", organizationId: "platform-company" };
const STAFF: AdminUser = { id: "u2", username: "ops", accountType: "staff", organizationId: "prj_1" };
const ROW = { id: "svc-a", name: "点舞", priceCent: 10000, durationMinutes: 30, active: true, mgmtFeeMode: "percent", mgmtFeeValue: 1000, feeVersion: 1 };
const DRAFT = { ...ROW, nextMgmtFeeMode: "percent", nextMgmtFeeValue: 1500, nextEffectiveFrom: "2026-12-20", nextRequestedBy: "u1", nextApprovedBy: null };
const PENDING_DELETE = { ...ROW, archivedAt: "2026-12-01T00:00:00Z", deleteStatus: "pending" };

function renderPage(user: AdminUser, row: object) {
  const get = vi.fn(async (url: string) => {
    if (url.includes("/catalog/all")) return [row];
    if (url.includes("/config/business-date")) return { businessDate: "2026-12-15" };
    return [];
  });
  const post = vi.fn().mockResolvedValue({});
  const props = { api: { get, post } as unknown as AdminApiClient, user, setActionResult: vi.fn(), setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS } as AdminPageProps;
  render(<ServiceOrdersPage {...props} />);
  return { get, post };
}

async function menuItem(testId: string) {
  await waitFor(() => expect(screen.getByTestId("svc-catalog-actions-svc-a")).toBeTruthy());
  fireEvent.click(screen.getByTestId("svc-catalog-actions-svc-a"));
  await waitFor(() => expect(screen.getByTestId(testId)).toBeTruthy());
  return screen.getByTestId(testId);
}

function expectBlocked(item: HTMLElement, hint: string) {
  expect(item.closest("li")).toHaveAttribute("aria-disabled", "true");
  expect(item).toHaveAttribute("title", hint);
}

describe("ServiceOrdersPage 必被拒的动作先灰显", () => {
  it("601：起草人本人的「复核转正」灰显并写明须他人复核，点了不发请求", async () => {
    const { post } = renderPage(ADMIN, DRAFT);
    const item = await menuItem("svc-fee-activate-svc-a");
    expectBlocked(item, "管理费草案须由起草人以外的人复核转正");
    fireEvent.click(item);
    expect(post).not.toHaveBeenCalled();
  });

  it("601：别人起草的照常可复核转正", async () => {
    const { post } = renderPage({ ...ADMIN, id: "u3" }, DRAFT);
    fireEvent.click(await menuItem("svc-fee-activate-svc-a"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/services/catalog/svc-a/fee-activate", {}));
  });

  it("668：不是最高权限的「批准删除」「驳回」灰显并写明须最高权限批准", async () => {
    const { post } = renderPage(ADMIN, PENDING_DELETE);
    const approve = await menuItem("svc-catalog-delete-approve-svc-a");
    const reject = screen.getByTestId("svc-catalog-delete-reject-svc-a");
    expectBlocked(approve, "服务目录删除须由最高权限本人批准");
    expectBlocked(reject, "服务目录删除须由最高权限本人批准");
    fireEvent.click(approve);
    fireEvent.click(reject);
    expect(post).not.toHaveBeenCalled();
  });

  it("668：最高权限本人照常可批准删除", async () => {
    const { post } = renderPage(MASTER, PENDING_DELETE);
    fireEvent.click(await menuItem("svc-catalog-delete-approve-svc-a"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/services/catalog/svc-a/delete-approve", { decision: "approved" }));
  });

  it.each([
    ["项目员工按本人项目", STAFF, "/api/v1/settlement/config/business-date?project_id=prj_1"],
    ["平台管理员按平台默认", ADMIN, "/api/v1/settlement/config/business-date"],
  ])("731：管理费草案生效日框最早可选当日营业日——%s", async (_name, user, url) => {
    const { get } = renderPage(user, ROW);
    fireEvent.click(await menuItem("svc-fee-draft-svc-a"));
    await waitFor(() => expect(get).toHaveBeenCalledWith(url));
    fireEvent.click(screen.getByTestId("svc-fee-draft-from"));
    await waitFor(() => expect(screen.getByRole("button", { name: "14" })).toBeDisabled());
    fireEvent.click(screen.getByRole("button", { name: "15" }));
    expect(screen.getByTestId("svc-fee-draft-from").textContent).toContain("2026年12月15日");
  });
});
