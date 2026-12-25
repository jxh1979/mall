// 文件版本：V0.02
// 第 794 条（BSM:1197「实物废弃环节两种情形均须留存现场视频与照片，并经该酒吧对应的财务业务伙伴确认后方可废弃」）、
// 第 572 条（BSM:575 纠错走冲正）：报损单清单——补传现场照片视频、财务确认可以废弃、主管更正与整笔作废。
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { InventoryDamageReportPanel } from "./InventoryDamageReportPanel";
import type { AdminApiClient, EffectivePermissionsState } from "../types";

const ALL_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
const ITEMS = [{ id: "i-1", itemName: "威士忌", unit: "瓶" }, { id: "i-2", itemName: "红酒", unit: "瓶" }];
const BALANCES = [
  { id: "sb-1", itemId: "i-1", locationId: "wh-1", locationName: "一号酒吧库", quantity: 1, availableQuantity: 1, openedVolumeMl: 100 },
  { id: "sb-2", itemId: "i-2", locationId: "wh-1", locationName: "一号酒吧库", quantity: 6, availableQuantity: 6, openedVolumeMl: 0 },
];
const BASE_ROW = {
  id: "adj-1", itemId: "i-1", itemName: "威士忌", locationId: "wh-1", quantity: 3, unit: "瓶", volumeMl: null, adjustmentType: "damage",
  reason: "碰落等造成的损坏：吧台碰落", highValue: false, status: "completed", disposalStatus: "awaiting_evidence",
  photoAttachmentIds: [] as string[], videoAttachmentIds: [] as string[], createdAt: "2026-12-01T02:00:00Z", createdByLabel: "张三（u-staff）",
  canAddEvidence: true, addEvidenceBlockedReason: null, canConfirm: false, confirmBlockedReason: "还缺现场照片和视频，补齐后才能确认",
  canCorrect: true, correctBlockedReason: null,
};

function renderPanel(rows: Array<Record<string, unknown>>, options: { initialStatus?: string; correction?: boolean; perms?: EffectivePermissionsState; post?: ReturnType<typeof vi.fn> } = {}) {
  const post = options.post ?? vi.fn().mockResolvedValue({});
  const getPaged = vi.fn().mockResolvedValue({ items: rows.map((row) => ({ ...BASE_ROW, ...row })), total: rows.length, page: 1, size: 20 });
  const api = {
    get: vi.fn().mockResolvedValue([]), getPaged, post,
    postForm: vi.fn(async (_path: string, form: FormData) => (form.get("attachment_role") === "video" ? { id: "v-1", fileName: "b.mp4" } : { id: "p-1", fileName: "a.jpg" })),
    put: vi.fn(), patch: vi.fn(), delete: vi.fn(),
  } as unknown as AdminApiClient;
  const onDone = vi.fn().mockResolvedValue(undefined);
  const setActionResult = vi.fn();
  render(<InventoryDamageReportPanel api={api} effectivePermissions={options.perms ?? ALL_PERMS} setActionResult={setActionResult}
    initialStatus={options.initialStatus} correction={options.correction === false ? undefined : { items: ITEMS, balances: BALANCES, onDone }} />);
  return { post, getPaged, onDone, setActionResult, api };
}

const rowText = (id: string) => screen.queryByTestId(`damage-report-row-${id}`)?.textContent ?? "";
const button = (id: string) => screen.getByTestId(id) as HTMLButtonElement;

describe("InventoryDamageReportPanel 报损单清单（第 794、572 条）", () => {
  afterEach(() => { vi.restoreAllMocks(); });

  it("待补证据的行能补传：只传照片也能提交，请求只带照片编号，成功后刷新清单并提示", async () => {
    const { post, getPaged, setActionResult } = renderPanel([{}]);
    await waitFor(() => expect(rowText("adj-1")).toContain("威士忌 × 3 瓶"));
    expect(rowText("adj-1")).toContain("张三（u-staff）");
    expect(rowText("adj-1")).toContain("待补齐现场照片和视频");
    fireEvent.click(button("damage-report-evidence-adj-1"));
    await waitFor(() => expect(screen.queryByTestId("damage-report-evidence")).not.toBeNull());
    fireEvent.click(screen.getByTestId("damage-report-evidence-submit"));
    await waitFor(() => expect(screen.queryByTestId("damage-report-evidence-error")?.textContent ?? "").toBe("请至少上传一张现场照片或一段现场视频。"));
    expect(post).not.toHaveBeenCalled();

    fireEvent.change(screen.getByTestId("damage-report-evidence-photos"), { target: { files: [new File(["x"], "a.jpg", { type: "image/jpeg" })] } });
    await waitFor(() => expect(screen.queryByTestId("damage-report-evidence-photos-files")?.textContent ?? "").toContain("a.jpg"));
    fireEvent.click(screen.getByTestId("damage-report-evidence-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    expect(post.mock.calls[0]![0]).toBe("/api/v1/inventory/damage-reports/adj-1/disposal-evidence");
    expect(post.mock.calls[0]![1]).toMatchObject({ photo_attachment_ids: ["p-1"], video_attachment_ids: [] });
    await waitFor(() => expect(getPaged).toHaveBeenCalledTimes(2));
    await waitFor(() => expect(screen.queryByTestId("damage-report-notice")?.textContent ?? "").toContain("已补传"));
    expect(screen.queryByTestId("damage-report-evidence")).toBeNull();
    expect(setActionResult).toHaveBeenCalledWith(expect.objectContaining({ action: "inventory_damage_evidence_added" }));
  });

  it("待财务确认的行：财务点「确认可以废弃」，确认框写明后果，发出请求并刷新；照片视频可点开", async () => {
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    const { post, getPaged } = renderPanel([{ disposalStatus: "awaiting_finance", photoAttachmentIds: ["p-1"], videoAttachmentIds: ["v-1"],
      canConfirm: true, confirmBlockedReason: null }]);
    await waitFor(() => expect(rowText("adj-1")).toContain("待财务确认"));
    const links = Array.from(screen.getByTestId("damage-report-row-adj-1").querySelectorAll("a")).map((link) => [link.textContent?.trim(), link.getAttribute("href")]);
    expect(links).toEqual([["照片1", "/api/v1/evidence/attachments/p-1/file"], ["视频1", "/api/v1/evidence/attachments/v-1/file"]]);
    fireEvent.click(button("damage-report-confirm-adj-1"));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    expect(String(confirm.mock.calls[0]![0])).toContain("确认后这件报损物品可以废弃");
    expect(post.mock.calls[0]![0]).toBe("/api/v1/inventory/damage-reports/adj-1/disposal-confirmation");
    await waitFor(() => expect(getPaged).toHaveBeenCalledTimes(2));
  });

  it("接口说不能办的按钮置灰并写明原因；接口拒绝时原样显示", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const post = vi.fn().mockRejectedValue(new Error("操作冲突：财务已经确认"));
    renderPanel([
      { canAddEvidence: false, addEvidenceBlockedReason: "财务已经确认", canCorrect: false, correctBlockedReason: "登记人不能更正自己登记的单，须由其他主管或最高权限更正" },
      { id: "adj-2", canConfirm: true, confirmBlockedReason: null },
    ], { post });
    await waitFor(() => expect(screen.queryByTestId("damage-report-evidence-adj-1")).not.toBeNull());
    expect([button("damage-report-evidence-adj-1").disabled, button("damage-report-evidence-adj-1").title]).toEqual([true, "财务已经确认"]);
    expect([button("damage-report-confirm-adj-1").disabled, button("damage-report-confirm-adj-1").title]).toEqual([true, "还缺现场照片和视频，补齐后才能确认"]);
    expect([button("damage-report-correct-adj-1").disabled, button("damage-report-correct-adj-1").title]).toEqual([true, "登记人不能更正自己登记的单，须由其他主管或最高权限更正"]);
    fireEvent.click(button("damage-report-confirm-adj-2"));
    await waitFor(() => expect(screen.queryByTestId("damage-report-error")?.textContent ?? "").toBe("操作冲突：财务已经确认"));
  });

  it("毫升单显示已开瓶余量毫升；没有查看凭证权限的只写件数不给链接", async () => {
    renderPanel([{ quantity: 0, volumeMl: 200, photoAttachmentIds: ["p-1"], videoAttachmentIds: [] }],
      { perms: { status: "ready", value: { grants: ["finance.ar_ap.manage"], denies: [], wildcard: false } } });
    await waitFor(() => expect(rowText("adj-1")).toContain("威士忌 已开瓶余量 200 毫升"));
    expect(rowText("adj-1")).toContain("照片 1 个、视频 0 个（没有查看凭证的权限）");
    expect(screen.getByTestId("damage-report-row-adj-1").querySelector("a")).toBeNull();
  });

  it("默认按传入的进度筛，换成全部时不带筛选；没有数据只在表格处写暂无数据", async () => {
    const { getPaged } = renderPanel([], { initialStatus: "awaiting_finance", correction: false });
    await waitFor(() => expect(getPaged).toHaveBeenCalledWith("/api/v1/inventory/damage-reports?page=1&page_size=20&disposal_status=awaiting_finance"));
    await waitFor(() => expect(screen.queryByTestId("admin-empty")).not.toBeNull());
    const filter = screen.getByTestId("damage-report-filter") as HTMLSelectElement;
    expect(filter.value).toBe("awaiting_finance");
    fireEvent.change(filter, { target: { value: "all" } });
    await waitFor(() => expect(getPaged).toHaveBeenLastCalledWith("/api/v1/inventory/damage-reports?page=1&page_size=20"));
  });

  it("更正数量：预填原单，可用数把原单冲回的加回来；确认页列原登记与更正后；提交后刷新并提示", async () => {
    const post = vi.fn().mockResolvedValue({ original: { id: "adj-1", status: "corrected" }, replacement: { id: "adj-9", status: "completed" } });
    const { getPaged, onDone } = renderPanel([{}], { post });
    await waitFor(() => expect(screen.queryByTestId("damage-report-correct-adj-1")).not.toBeNull());
    fireEvent.click(button("damage-report-correct-adj-1"));
    await waitFor(() => expect((screen.queryByTestId("damage-correct-quantity") as HTMLInputElement | null)?.value).toBe("3"));
    expect((screen.getByTestId("damage-correct-item") as HTMLSelectElement).value).toBe("i-1");
    expect((screen.getByTestId("damage-correct-location") as HTMLSelectElement).value).toBe("wh-1");

    // 理由空：当场提示、不发请求。
    fireEvent.change(screen.getByTestId("damage-correct-quantity"), { target: { value: "2" } });
    fireEvent.click(screen.getByTestId("damage-correct-next"));
    await waitFor(() => expect(screen.queryByTestId("damage-correct-error")?.textContent ?? "").toBe("请填写更正理由。"));
    fireEvent.change(screen.getByTestId("damage-correct-reason"), { target: { value: "只碎了两瓶" } });

    // 现存 1 瓶＋冲回 3 瓶＝4 瓶，报 5 瓶才拦。
    fireEvent.change(screen.getByTestId("damage-correct-quantity"), { target: { value: "5" } });
    fireEvent.click(screen.getByTestId("damage-correct-next"));
    await waitFor(() => expect(screen.queryByTestId("damage-correct-error")?.textContent ?? "").toBe("可用库存不足：该库位可用 4。"));
    expect(post).not.toHaveBeenCalled();

    fireEvent.change(screen.getByTestId("damage-correct-quantity"), { target: { value: "2" } });
    fireEvent.click(screen.getByTestId("damage-correct-next"));
    await waitFor(() => expect(screen.queryByTestId("damage-correct-summary")).not.toBeNull());
    const summary = screen.getByTestId("damage-correct-summary").textContent ?? "";
    expect(summary).toContain("原登记威士忌 × 3 瓶，一号酒吧库");
    expect(summary).toContain("更正后威士忌 × 2 瓶，一号酒吧库");
    fireEvent.click(screen.getByTestId("damage-correct-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    expect(post.mock.calls[0]![0]).toBe("/api/v1/inventory/damage-reports/adj-1/corrections");
    expect(post.mock.calls[0]![1]).toMatchObject({ reason: "只碎了两瓶", replacement: { item_id: "i-1", location_id: "wh-1", quantity: 2 } });
    await waitFor(() => expect(screen.queryByTestId("damage-report-notice")?.textContent ?? "").toBe("已冲回原登记，库存已恢复；更正后的报损已扣减。"));
    expect(getPaged).toHaveBeenCalledTimes(2);
    expect(onDone).toHaveBeenCalledTimes(1);
  });

  it("改物料：库位清空重选；更正后要等复核的不说已扣减", async () => {
    const post = vi.fn().mockResolvedValue({ original: { id: "adj-1", status: "corrected" }, replacement: { id: "adj-9", status: "pending_review" } });
    renderPanel([{}], { post });
    await waitFor(() => expect(screen.queryByTestId("damage-report-correct-adj-1")).not.toBeNull());
    fireEvent.click(button("damage-report-correct-adj-1"));
    await waitFor(() => expect(screen.queryByTestId("damage-correct-item")).not.toBeNull());
    fireEvent.change(screen.getByTestId("damage-correct-item"), { target: { value: "i-2" } });
    await waitFor(() => expect((screen.getByTestId("damage-correct-location") as HTMLSelectElement).value).toBe(""));
    fireEvent.change(screen.getByTestId("damage-correct-location"), { target: { value: "wh-1" } });
    fireEvent.change(screen.getByTestId("damage-correct-reason"), { target: { value: "碎的是红酒" } });
    fireEvent.click(screen.getByTestId("damage-correct-next"));
    await waitFor(() => expect(screen.queryByTestId("damage-correct-submit")).not.toBeNull());
    fireEvent.click(screen.getByTestId("damage-correct-submit"));
    await waitFor(() => expect(post.mock.calls[0]?.[1]).toMatchObject({ replacement: { item_id: "i-2", location_id: "wh-1", quantity: 3 } }));
    await waitFor(() => expect(screen.queryByTestId("damage-report-notice")?.textContent ?? "").toBe("已冲回原登记，库存已恢复；更正后的报损已提交，等主管复核后再扣减。"));
  });

  // 第 568 条：更正后的内容不再限本店账号登记，能更正的人都能改内容。
  it("能更正就能改内容；改选整笔作废后不带更正后内容", async () => {
    const post = vi.fn().mockResolvedValue({ original: { id: "adj-1", status: "corrected" }, replacement: null });
    renderPanel([{}], { post });
    await waitFor(() => expect(screen.queryByTestId("damage-report-correct-adj-1")).not.toBeNull());
    fireEvent.click(button("damage-report-correct-adj-1"));
    await waitFor(() => expect((screen.queryByTestId("damage-correct-mode-replace") as HTMLInputElement | null)?.disabled).toBe(false));
    expect((screen.getByTestId("damage-correct-mode-replace") as HTMLInputElement).checked).toBe(true);
    expect(within(screen.getByTestId("damage-correct")).queryByText(/须由本店账号登记/)).toBeNull();
    fireEvent.click(screen.getByTestId("damage-correct-mode-void"));
    await waitFor(() => expect(screen.queryByTestId("damage-correct-item")).toBeNull());
    fireEvent.change(screen.getByTestId("damage-correct-reason"), { target: { value: "没有碎" } });
    fireEvent.click(screen.getByTestId("damage-correct-next"));
    await waitFor(() => expect(screen.queryByTestId("damage-correct-submit")).not.toBeNull());
    fireEvent.click(screen.getByTestId("damage-correct-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    expect(post.mock.calls[0]![1]).toMatchObject({ reason: "没有碎" });
    expect(post.mock.calls[0]![1]).not.toHaveProperty("replacement");
    await waitFor(() => expect(screen.queryByTestId("damage-report-notice")?.textContent ?? "").toBe("已冲回原登记，库存已恢复。"));
  });

  it("已更正的行写明更正人、时刻与理由，能跳到更正后的那张；不显示系统编号", async () => {
    renderPanel([
      { id: "adj-9", correctsAdjustmentId: "adj-1" },
      { status: "corrected", disposalStatus: "corrected", correctedByLabel: "李四（u-boss）", correctedAt: "2026-12-01T03:00:00Z", correctionReason: "只碎了两瓶", correctedToId: "adj-9" },
    ]);
    await waitFor(() => expect(rowText("adj-1")).toContain("已更正"));
    for (const text of ["李四（u-boss）", "2026年12月1日 11:00", "只碎了两瓶", "查看更正后的报损单"]) expect(rowText("adj-1")).toContain(text);
    expect(rowText("adj-1")).not.toContain("adj-9");
    expect(rowText("adj-9")).toContain("更正后另登的单");
  });

  it("复核页不给更正入口", async () => {
    renderPanel([{}], { correction: false });
    await waitFor(() => expect(screen.queryByTestId("damage-report-confirm-adj-1")).not.toBeNull());
    expect(screen.queryByTestId("damage-report-correct-adj-1")).toBeNull();
  });
});
