// 文件版本：V0.03
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import { InventoryHighValueReviewPage } from "./InventoryHighValueReviewPage";
import { ApiError } from "../../shared/apiError";
import type { AdminApiClient, EffectivePermissionsState } from "../types";

// 第十八批第 24 条 24-R2：库存高价值复核后台审批页（ADM-INV-004）。
const ROWS = [
  { id: "hvr-dmg", subjectType: "damage_report", subjectId: "adj-1", reviewStatus: "pending", createdBy: "u-staff",
    createdAt: "2026-10-28T02:00:00Z", photoAttachmentIds: ["att-p"], videoAttachmentIds: ["att-v"],
    subjectSummary: { itemName: "进口威士忌", quantity: 2, unit: "瓶", reason: "碰落破损" } },
  { id: "hvr-dsp", subjectType: "saved_bottle_stock_disposal", subjectId: "adj-2", reviewStatus: "pending", createdBy: "u-staff",
    createdAt: "2026-10-28T03:00:00Z", supervisorApprovedBy: "u-sup",
    subjectSummary: { itemName: "存酒转库存", quantity: 1, unit: "瓶", reason: "过期报废" } },
];

function makeApi(post = vi.fn().mockResolvedValue({})): AdminApiClient {
  return {
    get: vi.fn().mockResolvedValue(ROWS),
    getPaged: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 10 }),
    post,
    put: vi.fn().mockResolvedValue({}),
    patch: vi.fn().mockResolvedValue({}),
    delete: vi.fn().mockResolvedValue({}),
  };
}

function renderPage(api: AdminApiClient, grants: string[] | "all" = "all") {
  const effectivePermissions: EffectivePermissionsState = grants === "all"
    ? { status: "ready", value: { grants: [], denies: [], wildcard: true } }
    : { status: "ready", value: { grants, denies: [], wildcard: false } };
  render(<InventoryHighValueReviewPage api={api} user={{ id: "u1", username: "主管", accountType: "staff" }}
    setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={effectivePermissions} />);
}

describe("InventoryHighValueReviewPage 高价值复核（第十八批第 24 条）", () => {
  it("列出待复核单：中文对象类型、物品与数量、照片视频链接；批准发出 decision=approved", async () => {
    const api = makeApi();
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("hvr-row-hvr-dmg")?.textContent ?? "").toContain("高价值报损"));
    const row = screen.getByTestId("hvr-row-hvr-dmg").textContent ?? "";
    expect(row).toContain("进口威士忌 × 2 瓶");
    expect(row).toContain("照片1");
    expect(row).toContain("视频1");
    expect(screen.getByTestId("hvr-row-hvr-dsp").textContent).toContain("存酒库房存货处置");

    fireEvent.change(screen.getByTestId("hvr-opinion"), { target: { value: "核对无误" } });
    fireEvent.click(screen.getByTestId("hvr-approve-hvr-dmg"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/inventory/high-value-reviews/hvr-dmg/review",
      expect.objectContaining({ decision: "approved", reason: "核对无误", idempotency_key: expect.any(String) })));
  });

  it("存酒库房存货处置：门店主管已批后只剩财务批准，财务按钮带 role=finance；只持财务码的账号批不了普通复核单", async () => {
    const api = makeApi();
    renderPage(api, ["finance.ar_ap.manage"]);
    await waitFor(() => expect(screen.queryByTestId("hvr-approve-fin-hvr-dsp")).not.toBeNull());
    expect(screen.queryByTestId("hvr-approve-sup-hvr-dsp")).toBeNull();
    expect((screen.getByTestId("hvr-approve-hvr-dmg") as HTMLButtonElement).disabled).toBe(true);

    fireEvent.click(screen.getByTestId("hvr-approve-fin-hvr-dsp"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/inventory/high-value-reviews/hvr-dsp/review",
      expect.objectContaining({ decision: "approved", role: "finance" })));
  });

  it("发起人自批被后端拒绝时显示中文原因", async () => {
    const post = vi.fn().mockRejectedValue(new ApiError("Conflict", {
      detail: { path: "x", status: 409, requestId: null, raw: "" }, code: "CONFLICT", detailCode: "HIGH_VALUE_REVIEW_SELF_APPROVAL" }));
    renderPage(makeApi(post));
    await waitFor(() => expect(screen.queryByTestId("hvr-approve-hvr-dmg")).not.toBeNull());
    fireEvent.click(screen.getByTestId("hvr-approve-hvr-dmg"));
    await waitFor(() => expect(screen.getByTestId("hvr-error").textContent).toContain("审批人不得是发起人"));
  });

  // 第 570 条：已开瓶余量按毫升报损的单，摘要写毫升。
  it("按毫升报损的复核单写已开瓶余量毫升", async () => {
    const api = makeApi();
    vi.mocked(api.get).mockResolvedValue([{ ...ROWS[0], subjectSummary: { itemName: "进口威士忌", quantity: 0, volumeMl: 200, unit: "瓶", reason: "碰落破损" } }]);
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("hvr-row-hvr-dmg")?.textContent ?? "").toContain("进口威士忌 已开瓶余量 200 毫升（碰落破损）"));
  });

  // 第 1217 条（BSM:1197「全部存酒作废（不分价值高低）……」）：低价值存酒的作废也在这里复核，标签不能写成高价值。
  it("低价值存酒的作废复核单标签为「存酒作废」，页面说明写明全部存酒作废都要复核", async () => {
    const api = makeApi();
    vi.mocked(api.get).mockResolvedValue([{ ...ROWS[0], id: "hvr-void", subjectType: "saved_bottle_void", subjectId: "sb-1",
      subjectSummary: { itemName: "青岛纯生", quantity: 2, unit: "瓶", reason: "酒瓶破损", savedBottleId: "sb-1" } }]);
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("hvr-row-hvr-void")?.querySelector("td")?.textContent ?? "").toBe("存酒作废"));
    expect(screen.getByTestId("inventory-high-value-review-page").textContent)
      .toContain("高价值报损、盘点差异，以及全部存酒作废，须照片＋视频并经主管复核才生效；");
  });

  // 第 794 条（PGM:664 报损物品的财务确认由该酒吧对应的财务 BP 负责）：不挂商户的财务看不到复核列表，报损废弃确认照样能办。
  it("复核列表因不挂商户被拒：只在列表处写明，不报全局错误；下方报损单默认筛待财务确认、能点确认", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const api = makeApi();
    vi.mocked(api.get).mockRejectedValue(new ApiError("当前账号无权进行此操作", {
      detail: { path: "x", status: 403, requestId: null, raw: "" }, code: "FORBIDDEN", detailCode: "MERCHANT_SCOPE_REQUIRED" }));
    vi.mocked(api.getPaged).mockResolvedValue({ items: [{ id: "adj-7", itemId: "i-1", itemName: "进口威士忌", locationId: "wh-1", quantity: 1, unit: "瓶",
      status: "completed", disposalStatus: "awaiting_finance", photoAttachmentIds: ["p"], videoAttachmentIds: ["v"], createdAt: "2026-12-01T02:00:00Z",
      canAddEvidence: true, canConfirm: true, canCorrect: false, canReplace: false }], total: 1, page: 1, size: 20 });
    const setGlobalError = vi.fn();
    render(<InventoryHighValueReviewPage api={api} user={{ id: "u-fin", username: "财务", accountType: "staff" }} setActionResult={vi.fn()}
      setGlobalError={setGlobalError} effectivePermissions={{ status: "ready", value: { grants: ["finance.ar_ap.manage"], denies: [], wildcard: false } }} />);
    await waitFor(() => expect(screen.queryByTestId("hvr-no-merchant")?.textContent ?? "").toBe("当前账号不挂商户，看不到高价值复核单；报损废弃确认在下方办理。"));
    expect(api.getPaged).toHaveBeenCalledWith("/api/v1/inventory/damage-reports?page=1&page_size=20&disposal_status=awaiting_finance");
    await waitFor(() => expect(screen.queryByTestId("damage-report-confirm-adj-7")).not.toBeNull());
    fireEvent.click(screen.getByTestId("damage-report-confirm-adj-7"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/inventory/damage-reports/adj-7/disposal-confirmation", expect.anything()));
    expect(setGlobalError.mock.calls.filter(([message]) => message)).toEqual([]);
  });

  it("复核列表别的错误照旧报出来", async () => {
    const api = makeApi();
    vi.mocked(api.get).mockRejectedValue(new Error("服务暂时不可用"));
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("admin-error")?.textContent ?? "").toContain("服务暂时不可用"));
    expect(screen.queryByTestId("hvr-no-merchant")).toBeNull();
  });
});
