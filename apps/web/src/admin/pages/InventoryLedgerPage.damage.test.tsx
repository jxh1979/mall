// 文件版本：V0.03
// 第十八批 CX 段第 452 条 452-R1（BSM:1196「报损仅限两种情形：物品长时间存放过期，以及碰落等造成的损坏，两种情形均须留存视频与照片」；
// 第十八批裁决 14「低价值的维持现状，即时生效」）：库存台账「＋ 登记报损」分步入口，走报损接口；上传了的照片视频随单留存。
import { act, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { InventoryLedgerPage } from "./InventoryLedgerPage";
import { formatActionResult } from "../components/ActionResultView";
import type { AdminApiClient, EffectivePermissionsState } from "../types";

const ITEMS = [{ id: "i-1", itemCode: "SKU-1", itemName: "威士忌", category: "酒类", unit: "瓶", status: "active" }];
const BALANCES = [
  { id: "sb-1", itemId: "i-1", locationId: "bar-back", locationName: null, quantity: 5, availableQuantity: 4, status: "normal" },
  { id: "sb-2", itemId: "i-1", locationId: "warehouse_admin-warehouse-1764000000000", warehouseId: "warehouse_admin-warehouse-1764000000000", locationName: "一号酒吧存酒区", quantity: 1, availableQuantity: 1 },
];
const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

const LOW = { itemId: "i-1", highValue: false, basis: "below_threshold", reason: "最近一次到货价低于高价值阈值", savedBottleStock: false };
const HIGH = { ...LOW, highValue: true, basis: "above_threshold", reason: "最近一次到货价达到高价值阈值" };

function renderPage({ balances = BALANCES as unknown[], decision = LOW as unknown, status = "pending_review" } = {}) {
  // 报损接口回 StockAdjustmentRecord（蛇形键）。
  const post = vi.fn().mockResolvedValue({ id: "adj-1", item_id: "i-1", location_id: "bar-back", adjustment_type: "damage", quantity: 1, status });
  const postForm = vi.fn().mockResolvedValue({ id: "p-1", fileName: "a.jpg" });
  const setActionResult = vi.fn();
  const api: AdminApiClient = {
    get: vi.fn().mockImplementation((path: string) => {
      if (path.includes("/inventory/items")) return Promise.resolve(ITEMS);
      if (path.includes("/inventory/stock-balances")) return Promise.resolve(balances);
      if (path.includes("/inventory/high-value-decision")) return decision instanceof Error ? Promise.reject(decision) : Promise.resolve(decision);
      return Promise.resolve([]);
    }),
    getPaged: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 10 }),
    post,
    postForm,
    put: vi.fn().mockResolvedValue({}),
    patch: vi.fn().mockResolvedValue({}),
    delete: vi.fn().mockResolvedValue({}),
  };
  render(<InventoryLedgerPage api={api} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
    setActionResult={setActionResult} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
  return { api, post, postForm, setActionResult };
}

/** 物料表默认选中首行在被动 effect 里补做：单选框勾上后再点入口。 */
async function openDamage() {
  await waitFor(() => expect(screen.queryByTestId("inventory-damage-open")).not.toBeNull());
  await waitFor(() => expect((screen.getByLabelText("选择物料 SKU-1") as HTMLInputElement).checked).toBe(true));
  await waitFor(() => expect((screen.getByTestId("inventory-damage-open") as HTMLButtonElement).disabled).toBe(false));
  fireEvent.click(screen.getByTestId("inventory-damage-open"));
  await waitFor(() => expect(screen.queryByTestId("inventory-damage-guided")).not.toBeNull());
}

function fillInfo(note: string) {
  fireEvent.change(screen.getByTestId("inventory-damage-location"), { target: { value: "bar-back" } });
  fireEvent.change(screen.getByTestId("inventory-damage-quantity"), { target: { value: "1" } });
  fireEvent.change(screen.getByTestId("inventory-damage-reason-type"), { target: { value: "碰落等造成的损坏" } });
  fireEvent.change(screen.getByTestId("inventory-damage-note"), { target: { value: note } });
}

describe("InventoryLedgerPage 登记报损（第 452 条）", () => {
  afterEach(() => {
    vi.restoreAllMocks();
    window.history.replaceState({}, "", "/admin/inventory/ledger");
  });

  it("选库位、数量、情形并写说明，不传照片视频也能提交：POST 报损接口，不带三栏附件，结果区动作为报损已登记", async () => {
    const { post, setActionResult } = renderPage();
    await openDamage();
    fillInfo("吧台碰落一瓶");
    fireEvent.click(screen.getByTestId("inventory-damage-guided-next"));
    fireEvent.click(screen.getByTestId("inventory-damage-submit"));

    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    const [path, body] = post.mock.calls[0]!;
    expect(path).toBe("/api/v1/inventory/stock-movements/damage");
    expect(body).toMatchObject({ from_location_id: "bar-back" });
    expect(body.items).toEqual([{ item_id: "i-1", quantity: 1 }]);
    expect(String(body.operator_note)).toMatch(/^碰落等造成的损坏：/);
    for (const key of ["photo_attachment_ids", "video_attachment_ids", "evidence_attachment_ids"]) expect(body).not.toHaveProperty(key);
    await waitFor(() => expect(setActionResult).toHaveBeenCalledWith(expect.objectContaining({ action: "inventory_damage_reported" })));
    // 18CX 收尾复核（PGM:287「……状态、枚举取值……必须全部为中文」；ENUM:162 库存流水类型「报损」）：结果区调整类型显示中文。
    expect(formatActionResult(setActionResult.mock.calls.find(([value]) => value.action === "inventory_damage_reported")![0])).toContain("调整类型：报损");
  });

  it("上传一张照片后提交：照片编号同时作为照片附件与证据附件提交，不带视频附件", async () => {
    const { post, postForm } = renderPage();
    await openDamage();
    fillInfo("存放超过保质期");
    fireEvent.change(screen.getByTestId("inventory-damage-photos"), { target: { files: [new File(["x"], "a.jpg", { type: "image/jpeg" })] } });
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-photos-files")?.textContent ?? "").toContain("a.jpg"));
    expect(postForm).toHaveBeenCalledWith("/api/v1/evidence/attachments/upload", expect.any(FormData));
    fireEvent.click(screen.getByTestId("inventory-damage-guided-next"));
    fireEvent.click(screen.getByTestId("inventory-damage-submit"));

    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    const body = post.mock.calls[0]![1];
    expect(body.photo_attachment_ids).toEqual(["p-1"]);
    expect(body.evidence_attachment_ids).toEqual(["p-1"]);
    expect(body).not.toHaveProperty("video_attachment_ids");
  });

  it("情况说明没填：下一步被拦并提示，不发请求", async () => {
    const { post } = renderPage();
    await openDamage();
    fillInfo("");
    fireEvent.click(screen.getByTestId("inventory-damage-guided-next"));

    await waitFor(() => expect(screen.queryByTestId("inventory-damage-guided-error")?.textContent ?? "").toContain("情况说明"));
    expect(screen.queryByTestId("inventory-damage-submit")).toBeNull();
    expect(post).not.toHaveBeenCalled();
  });

  // 18CX 收尾复核（BSM:1196「两种情形均须留存视频与照片」；452-R1「照片视频真实上传并留存」）：在传时拦「下一步」，失败提示留在填写页看得见。
  it("视频还在上传：下一步被拦并提示、不发报损请求；传完再点能进确认页，提交带视频附件与证据附件", async () => {
    const { post, postForm } = renderPage();
    let finish: (value: { id: string; fileName: string }) => void = () => {};
    postForm.mockReturnValueOnce(new Promise<{ id: string; fileName: string }>((resolve) => { finish = resolve; }));
    await openDamage();
    fillInfo("吧台碰落一瓶");
    fireEvent.change(screen.getByTestId("inventory-damage-videos"), { target: { files: [new File(["v"], "b.mp4", { type: "video/mp4" })] } });
    await waitFor(() => expect(postForm).toHaveBeenCalledTimes(1));
    fireEvent.click(screen.getByTestId("inventory-damage-guided-next"));

    await waitFor(() => expect(screen.queryByTestId("inventory-damage-guided-error")?.textContent ?? "").toBe("照片或视频还在上传，请稍候。"));
    expect(screen.queryByTestId("inventory-damage-submit")).toBeNull();
    expect(post).not.toHaveBeenCalled();

    await act(async () => { finish({ id: "v-1", fileName: "b.mp4" }); });
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-videos-files")?.textContent ?? "").toContain("b.mp4"));
    fireEvent.click(screen.getByTestId("inventory-damage-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-submit")).not.toBeNull());
    fireEvent.click(screen.getByTestId("inventory-damage-submit"));

    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    const body = post.mock.calls[0]![1];
    expect(body.video_attachment_ids).toEqual(["v-1"]);
    expect(body.evidence_attachment_ids).toEqual(["v-1"]);
  });

  it("照片上传中关掉弹窗再打开：迟到的上传结果不混进这次登记", async () => {
    const { post, postForm } = renderPage();
    let finish: (value: { id: string; fileName: string }) => void = () => {};
    postForm.mockReturnValueOnce(new Promise<{ id: string; fileName: string }>((resolve) => { finish = resolve; }));
    await openDamage();
    fireEvent.change(screen.getByTestId("inventory-damage-photos"), { target: { files: [new File(["x"], "old.jpg", { type: "image/jpeg" })] } });
    await waitFor(() => expect(postForm).toHaveBeenCalledTimes(1));
    fireEvent.click(screen.getByTestId("inventory-damage-guided-cancel"));
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-guided")).toBeNull());
    fireEvent.click(screen.getByTestId("inventory-damage-open"));
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-guided")).not.toBeNull());

    await act(async () => { finish({ id: "p-old", fileName: "old.jpg" }); });
    fillInfo("存放超过保质期");
    fireEvent.click(screen.getByTestId("inventory-damage-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-submit")).not.toBeNull());
    fireEvent.click(screen.getByTestId("inventory-damage-submit"));

    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    for (const key of ["photo_attachment_ids", "video_attachment_ids", "evidence_attachment_ids"]) expect(post.mock.calls[0]![1]).not.toHaveProperty(key);
  });

  // 18CX 收尾复核（BSM:1196「两种情形均须留存视频与照片」；第十八批裁决 14；452-R1 plan：业务类型 inventory_stock_adjustment、
  // 照片 photo／视频 video 两角色，证据栏照片在前视频在后，提交编号 admin-damage-report-物料编号-时刻）。
  it("照片、视频各传一个：两次上传各带业务类型与角色，提交带三栏附件（证据照片在前、视频在后）与按物料加时刻的提交编号", async () => {
    const { post, postForm } = renderPage();
    postForm.mockResolvedValueOnce({ id: "p-1", fileName: "a.jpg" }).mockResolvedValueOnce({ id: "v-1", fileName: "b.mp4" });
    await openDamage();
    fillInfo("吧台碰落一瓶");
    fireEvent.change(screen.getByTestId("inventory-damage-photos"), { target: { files: [new File(["x"], "a.jpg", { type: "image/jpeg" })] } });
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-photos-files")?.textContent ?? "").toContain("a.jpg"));
    fireEvent.change(screen.getByTestId("inventory-damage-videos"), { target: { files: [new File(["v"], "b.mp4", { type: "video/mp4" })] } });
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-videos-files")?.textContent ?? "").toContain("b.mp4"));
    expect(postForm.mock.calls.map(([path, form]) => [path, (form as FormData).get("business_type"), (form as FormData).get("attachment_role")])).toEqual([
      ["/api/v1/evidence/attachments/upload", "inventory_stock_adjustment", "photo"],
      ["/api/v1/evidence/attachments/upload", "inventory_stock_adjustment", "video"],
    ]);
    fireEvent.click(screen.getByTestId("inventory-damage-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-submit")).not.toBeNull());
    fireEvent.click(screen.getByTestId("inventory-damage-submit"));

    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    const body = post.mock.calls[0]![1];
    expect(body.photo_attachment_ids).toEqual(["p-1"]);
    expect(body.video_attachment_ids).toEqual(["v-1"]);
    expect(body.evidence_attachment_ids).toEqual(["p-1", "v-1"]);
    expect(String(body.idempotency_key)).toMatch(/^admin-damage-report-i-1-\d{13}$/);
  });

  it("只传视频：证据附件只有视频编号，不带照片附件", async () => {
    const { post, postForm } = renderPage();
    postForm.mockResolvedValueOnce({ id: "v-1", fileName: "b.mp4" });
    await openDamage();
    fillInfo("存放超过保质期");
    fireEvent.change(screen.getByTestId("inventory-damage-videos"), { target: { files: [new File(["v"], "b.mp4", { type: "video/mp4" })] } });
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-videos-files")?.textContent ?? "").toContain("b.mp4"));
    fireEvent.click(screen.getByTestId("inventory-damage-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-submit")).not.toBeNull());
    fireEvent.click(screen.getByTestId("inventory-damage-submit"));

    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    const body = post.mock.calls[0]![1];
    expect(body.video_attachment_ids).toEqual(["v-1"]);
    expect(body.evidence_attachment_ids).toEqual(["v-1"]);
    expect(body).not.toHaveProperty("photo_attachment_ids");
  });

  // 18CX 推出项 §2-6（规矩 30；ENUM:164「报损仅限两种情形：长时间存放过期、碰落等造成的损坏」）。
  it("报损情形只有 HTML 原词两项", async () => {
    renderPage();
    await openDamage();
    await waitFor(() => expect(Array.from((screen.getByTestId("inventory-damage-reason-type") as HTMLSelectElement).options).map((option) => option.textContent))
      .toEqual(["请选择报损情形", "长时间存放过期", "碰落等造成的损坏"]));
  });

  // 18CX 推出项 §2-7（BSM:1940「必须记录原因」）：报损情形不预选，必须自己选。
  it("报损情形不预选：没选情形点下一步被拦并提示，不发请求", async () => {
    const { post } = renderPage();
    await openDamage();
    await waitFor(() => expect((screen.getByTestId("inventory-damage-reason-type") as HTMLSelectElement).value).toBe(""));
    fireEvent.change(screen.getByTestId("inventory-damage-location"), { target: { value: "bar-back" } });
    fireEvent.change(screen.getByTestId("inventory-damage-quantity"), { target: { value: "1" } });
    fireEvent.change(screen.getByTestId("inventory-damage-note"), { target: { value: "吧台碰落一瓶" } });
    fireEvent.click(screen.getByTestId("inventory-damage-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-guided-error")?.textContent ?? "").toBe("请选择报损情形。"));
    expect(screen.queryByTestId("inventory-damage-submit")).toBeNull();
    expect(post).not.toHaveBeenCalled();
  });

  // 18CX 推出项 §2-8（规矩 40；已-15）：按整个库房记的库位写库房名称，不显示系统编号。
  it("按整个库房记的库位显示库房名称，子库位照旧写编号", async () => {
    renderPage();
    await openDamage();
    const optionTexts = () => Array.from((screen.getByTestId("inventory-damage-location") as HTMLSelectElement).options).map((option) => option.textContent ?? "");
    await waitFor(() => expect(optionTexts()).toEqual(expect.arrayContaining(["一号酒吧存酒区（余 1）", "bar-back（余 5）"])));
    expect(optionTexts().some((text) => text.includes("warehouse_admin"))).toBe(false);
    fireEvent.change(screen.getByTestId("inventory-damage-location"), { target: { value: "warehouse_admin-warehouse-1764000000000" } });
    fireEvent.change(screen.getByTestId("inventory-damage-quantity"), { target: { value: "1" } });
    fireEvent.change(screen.getByTestId("inventory-damage-reason-type"), { target: { value: "长时间存放过期" } });
    fireEvent.change(screen.getByTestId("inventory-damage-note"), { target: { value: "存酒区过期一瓶" } });
    fireEvent.click(screen.getByTestId("inventory-damage-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-guided-summary")?.textContent ?? "").toContain("一号酒吧存酒区"));
  });

  // 18CX 推出项 §2-9（规矩 36）：数量超过所选库位可用数，第一步当场拦住；总数 5、可用 4 证明比的是可用数。
  it("数量超过该库位可用数：第一步当场拦住、不发请求", async () => {
    const { post } = renderPage();
    await openDamage();
    fillInfo("吧台碰落一瓶");
    fireEvent.change(screen.getByTestId("inventory-damage-quantity"), { target: { value: "5" } });
    fireEvent.click(screen.getByTestId("inventory-damage-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-guided-error")?.textContent ?? "").toBe("可用库存不足：该库位可用 4。"));
    expect(screen.queryByTestId("inventory-damage-submit")).toBeNull();
    expect(post).not.toHaveBeenCalled();
  });

  // ── 第 570 条（BSM:1197 的两种报损情形没有排除已开封的酒）：已开瓶余量按毫升报损 ──
  const OPENED = [{ ...BALANCES[0], openedVolumeMl: 300 }, { ...BALANCES[1], openedVolumeMl: 0 }];
  const radio = (id: string) => screen.queryByTestId(id) as HTMLInputElement | null;
  const guidedError = () => screen.queryByTestId("inventory-damage-guided-error")?.textContent ?? "";

  it("有已开瓶余量的库位可按毫升报：请求带毫升、不带瓶数，确认页列出毫升；库位下拉写余量", async () => {
    const { post } = renderPage({ balances: OPENED });
    await openDamage();
    await waitFor(() => expect(radio("inventory-damage-by-volume")).not.toBeNull());
    expect(screen.getByTestId("inventory-damage-guided").textContent).toContain("报损内容");
    expect(Array.from((screen.getByTestId("inventory-damage-location") as HTMLSelectElement).options).map((option) => option.textContent)).toContain("bar-back（余 5，已开瓶余 300 毫升）");
    fillInfo("吧台碰落一瓶");
    fireEvent.click(radio("inventory-damage-by-volume")!);
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-volume")).not.toBeNull());
    expect(screen.queryByTestId("inventory-damage-quantity")).toBeNull();
    fireEvent.change(screen.getByTestId("inventory-damage-volume"), { target: { value: "200" } });
    fireEvent.click(screen.getByTestId("inventory-damage-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-guided-summary")?.textContent ?? "").toContain("已开瓶余量 200 毫升"));
    fireEvent.click(screen.getByTestId("inventory-damage-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    expect(post.mock.calls[0]![1].items).toEqual([{ item_id: "i-1", volume_ml: 200 }]);
  });

  it("库位没有已开瓶余量：毫升那一项置灰并写明原因；从有余量的库位换过来自动回到整瓶", async () => {
    renderPage({ balances: OPENED });
    await openDamage();
    await waitFor(() => expect(radio("inventory-damage-by-volume")).not.toBeNull());
    fireEvent.change(screen.getByTestId("inventory-damage-location"), { target: { value: "bar-back" } });
    await waitFor(() => expect(radio("inventory-damage-by-volume")!.disabled).toBe(false));
    expect(screen.getByTestId("inventory-damage-guided").textContent).not.toContain("该库位没有已开瓶余量");
    fireEvent.click(radio("inventory-damage-by-volume")!);
    await waitFor(() => expect(radio("inventory-damage-by-volume")!.checked).toBe(true));
    fireEvent.change(screen.getByTestId("inventory-damage-location"), { target: { value: BALANCES[1]!.locationId } });
    await waitFor(() => expect(radio("inventory-damage-by-volume")!.disabled).toBe(true));
    expect(radio("inventory-damage-by-bottle")!.checked).toBe(true);
    expect(screen.queryByTestId("inventory-damage-quantity")).not.toBeNull();
    expect(screen.getByTestId("inventory-damage-guided").textContent).toContain("该库位没有已开瓶余量");
  });

  it("报损毫升超过余量：当场提示、不发请求", async () => {
    const { post } = renderPage({ balances: OPENED });
    await openDamage();
    await waitFor(() => expect(radio("inventory-damage-by-volume")).not.toBeNull());
    fillInfo("吧台碰落一瓶");
    fireEvent.click(radio("inventory-damage-by-volume")!);
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-volume")).not.toBeNull());
    fireEvent.change(screen.getByTestId("inventory-damage-volume"), { target: { value: "301" } });
    fireEvent.click(screen.getByTestId("inventory-damage-guided-next"));
    await waitFor(() => expect(guidedError()).toBe("已开瓶余量不足：该库位余 300 毫升。"));
    expect(post).not.toHaveBeenCalled();
  });

  it("整瓶都没了、只剩已开瓶余量：登记报损可点，登记库存移动仍置灰", async () => {
    renderPage({ balances: [{ ...BALANCES[0], quantity: 0, availableQuantity: 0, openedVolumeMl: 300 }] });
    await waitFor(() => expect((screen.queryByTestId("inventory-damage-open") as HTMLButtonElement | null)?.disabled).toBe(false));
    expect((screen.getByTestId("inventory-movement-open") as HTMLButtonElement).disabled).toBe(true);
  });

  // ── 第 571 条（BSM:1197 高价值须当场拍照片视频；裁决 14）：提交前当场告知高低价值 ──
  const hint = () => screen.queryByTestId("high-value-hint")?.textContent ?? "";

  it("高价值：选定库位当场提示并写原因；缺视频时拦在填写页、写明缺哪一样，补上才能提交", async () => {
    const { api, post, postForm } = renderPage({ decision: HIGH });
    postForm.mockResolvedValueOnce({ id: "p-1", fileName: "a.jpg" }).mockResolvedValueOnce({ id: "v-1", fileName: "b.mp4" });
    await openDamage();
    expect(hint()).toBe("");
    fillInfo("吧台碰落一瓶");
    await waitFor(() => expect(hint()).toBe("这件按高价值处理：须当场拍好照片和视频，经主管复核后才扣库存，最高权限本人办理的当场生效（最近一次到货价达到高价值阈值）。"));
    expect(api.get).toHaveBeenCalledWith("/api/v1/inventory/high-value-decision?item_id=i-1&location_id=bar-back");
    fireEvent.change(screen.getByTestId("inventory-damage-photos"), { target: { files: [new File(["x"], "a.jpg", { type: "image/jpeg" })] } });
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-photos-files")?.textContent ?? "").toContain("a.jpg"));
    fireEvent.click(screen.getByTestId("inventory-damage-guided-next"));
    await waitFor(() => expect(guidedError()).toBe("高价值物品须同时上传照片和视频，还缺视频。"));
    expect(screen.queryByTestId("inventory-damage-submit")).toBeNull();
    fireEvent.change(screen.getByTestId("inventory-damage-videos"), { target: { files: [new File(["v"], "b.mp4", { type: "video/mp4" })] } });
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-videos-files")?.textContent ?? "").toContain("b.mp4"));
    fireEvent.click(screen.getByTestId("inventory-damage-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-submit")).not.toBeNull());
    fireEvent.click(screen.getByTestId("inventory-damage-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-notice")?.textContent ?? "").toBe("已提交，等主管复核后扣减。"));
  });

  it("低价值：提示照片视频可以稍后补，不传也能提交；提交后写明库存已扣、还不能废弃，并刷新报损单清单", async () => {
    const { api, post } = renderPage({ status: "completed" });
    await waitFor(() => expect(api.getPaged).toHaveBeenCalledWith("/api/v1/inventory/damage-reports?page=1&page_size=20"));
    await openDamage();
    fillInfo("吧台碰落一瓶");
    await waitFor(() => expect(hint()).toBe("这件按低价值处理：提交即扣库存；照片视频可以稍后补，补齐并经财务确认后才能废弃。"));
    fireEvent.click(screen.getByTestId("inventory-damage-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-submit")).not.toBeNull());
    fireEvent.click(screen.getByTestId("inventory-damage-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-notice")?.textContent ?? "").toBe("库存已扣减，照片视频齐全并经财务确认后才能废弃。"));
    await waitFor(() => expect(api.getPaged).toHaveBeenCalledTimes(2));
  });

  it("判定读取失败：写明提交时由系统判定，照样能提交", async () => {
    const { post } = renderPage({ decision: new Error("服务暂时不可用") });
    await openDamage();
    fillInfo("吧台碰落一瓶");
    await waitFor(() => expect(hint()).toBe("暂时判不出高低价值，提交时由系统判定；请先拍好照片和视频。"));
    fireEvent.click(screen.getByTestId("inventory-damage-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-submit")).not.toBeNull());
    fireEvent.click(screen.getByTestId("inventory-damage-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
  });

  it("存酒库房的高价值报损：两道审批与当场拍照片视频都要写", async () => {
    renderPage({ decision: { ...HIGH, savedBottleStock: true } });
    await openDamage();
    fillInfo("存酒区碰落一瓶");
    await waitFor(() => expect(hint()).toBe("存酒库房的报损，经门店主管与财务审批后才扣库存，最高权限本人办理的当场生效；这件按高价值处理，须当场拍好照片和视频（最近一次到货价达到高价值阈值）。"));
    fireEvent.click(screen.getByTestId("inventory-damage-guided-next"));
    await waitFor(() => expect(guidedError()).toBe("高价值物品须同时上传照片和视频，还缺照片和视频。"));
  });

  it("存酒库房的低价值报损：提示走主管与财务两道审批，提交后不说已扣减", async () => {
    renderPage({ decision: { ...LOW, savedBottleStock: true } });
    await openDamage();
    fillInfo("存酒区过期一瓶");
    await waitFor(() => expect(hint()).toBe("存酒库房的报损，经门店主管与财务审批后才扣库存，最高权限本人办理的当场生效。"));
    fireEvent.click(screen.getByTestId("inventory-damage-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-submit")).not.toBeNull());
    fireEvent.click(screen.getByTestId("inventory-damage-submit"));
    await waitFor(() => expect(screen.queryByTestId("inventory-damage-notice")?.textContent ?? "").toBe("已提交，等门店主管与财务审批后扣减。"));
  });
});
