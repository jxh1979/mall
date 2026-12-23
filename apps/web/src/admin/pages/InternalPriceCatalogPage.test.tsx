// 文件版本：V0.07
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { InternalPriceCatalogPage } from "./InternalPriceCatalogPage";
import { ApiError } from "../../shared/apiError";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState } from "../types";

// 内部结算价目录（ADM-STL-003，批10/E V379/V380）组件测试：
// 三维筛选加载、草案落存（新建返回编码）、他人复核转正走泛化端点、下线归档必填理由。
const ROWS = [
  { id: "row_a", itemCode: "sku_bp_p1", merchantId: "m_bar_1", businessFormat: "bar", category: "spirit",
    itemName: "威士忌", priceCent: 5100, status: "active", isDraft: false, updatedBy: "op_a", updatedAt: "2026-08-01T00:00:00Z" },
  { id: "row_d", itemCode: "sku_bp_p1", merchantId: "m_bar_1", businessFormat: "bar", category: "spirit",
    itemName: "威士忌", priceCent: 3000, status: "active", isDraft: true, updatedBy: "op_b", updatedAt: "2026-08-01T01:00:00Z" },
];

function makeApi(
  get = vi.fn().mockResolvedValue(ROWS),
  post = vi.fn().mockResolvedValue({ itemCode: "sku_new_1", poolOverflow: [] }),
): AdminApiClient {
  return {
    get,
    getPaged: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 10 }),
    post,
    put: vi.fn().mockResolvedValue({}),
    patch: vi.fn().mockResolvedValue({}),
    delete: vi.fn().mockResolvedValue({}),
  };
}
const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
function renderPage(api: AdminApiClient, setGlobalError = vi.fn(), effectivePermissions = ADMIN_PERMS) {
  const props: AdminPageProps = {
    api,
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError,
    effectivePermissions,
  };
  render(<InternalPriceCatalogPage {...props} />);
  return { setGlobalError };
}

afterEach(() => vi.restoreAllMocks());

describe("InternalPriceCatalogPage 内部结算价目录(ADM-STL-003)", () => {
  it("加载即请求三维筛选列表(含草案)，草案与生效行分表展示", async () => {
    const get = vi.fn().mockResolvedValue(ROWS);
    renderPage(makeApi(get));
    await waitFor(() => expect(get).toHaveBeenCalledWith(
      "/api/v1/settlement/config/internal-price-items?include_drafts=true"));
    expect(await screen.findByTestId("internal-price-catalog-page")).toBeTruthy();
    // 生效行 5100 分（¥51.00）、草案行 3000 分（¥30.00）各归各表——草案不生效，不混入生效价。
    expect(screen.getByTestId("ipc-price-sku_bp_p1").textContent).toContain("51.00");
    expect(screen.getByTestId("ipc-draft-sku_bp_p1").textContent).toContain("30.00");
  });

  it("商家/业态/品类三维筛选变化 → 重新按筛选参数请求", async () => {
    const get = vi.fn().mockResolvedValue(ROWS);
    renderPage(makeApi(get));
    await screen.findByTestId("ipc-filters");
    fireEvent.change(screen.getByTestId("ipc-filter-merchant"), { target: { value: "m_bar_1" } });
    fireEvent.change(screen.getByTestId("ipc-filter-format"), { target: { value: "bar" } });
    fireEvent.change(screen.getByTestId("ipc-filter-category"), { target: { value: "spirit" } });
    await waitFor(() => expect(get).toHaveBeenCalledWith(
      "/api/v1/settlement/config/internal-price-items?include_drafts=true&merchant_id=m_bar_1&business_format=bar&category=spirit"));
  });

  it("新建条目落草案：POST internal-price-item 带商家/品类/名称/价(分)，编码留空=新建", async () => {
    const post = vi.fn().mockResolvedValue({ itemCode: "sku_new_1", poolOverflow: [] });
    renderPage(makeApi(vi.fn().mockResolvedValue([]), post));
    await screen.findByTestId("ipc-create-form");
    fireEvent.change(screen.getByTestId("ipc-form-merchant"), { target: { value: "m_bar_1" } });
    fireEvent.change(screen.getByTestId("ipc-form-category"), { target: { value: "spirit" } });
    fireEvent.change(screen.getByTestId("ipc-form-name"), { target: { value: "新款金酒" } });
    fireEvent.change(screen.getByTestId("ipc-form-price"), { target: { value: "68" } });
    await waitFor(() => expect(screen.queryByTestId("ipc-form-effective-from")).not.toBeNull());
    fireEvent.change(screen.getByTestId("ipc-form-effective-from"), { target: { value: "2026-12-01" } });
    fireEvent.click(screen.getByTestId("ipc-form-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(
      "/api/v1/settlement/config/internal-price-item",
      expect.objectContaining({
        itemCode: null, merchantId: "m_bar_1", category: "spirit", itemName: "新款金酒",
        priceCent: 6800, effectiveFrom: "2026-12-01", idempotencyKey: expect.any(String),
      }),
    ));
  });

  // 第十八批 DH 段第 395 条 E1P-R3（追-172「价目写明一份几件，建券时领几件必须引用几件装的价目」）：每份件数随草案提交、两表都列出。
  it("每份件数：填 6 提交体带 packQuantity=6，草案表与生效表列出每份件数（不填按 1）", async () => {
    const post = vi.fn().mockResolvedValue({ itemCode: "sku_new_6", poolOverflow: [] });
    const rows = [{ ...ROWS[0], packQuantity: 6 }, { ...ROWS[1], packQuantity: null }];
    renderPage(makeApi(vi.fn().mockResolvedValue(rows), post));
    await waitFor(() => expect(screen.queryByTestId("ipc-form-pack")).not.toBeNull());
    expect(screen.getByTestId("ipc-form-pack").getAttribute("placeholder")).toBe("不填＝1；已有条目不填＝沿用");
    expect(screen.getByTestId("ipc-create-form").parentElement?.textContent).toContain("券一张领几件，就必须引用几件装的价目");
    await waitFor(() => expect(screen.getByTestId("ipc-active-sku_bp_p1").textContent).toContain("6"));
    expect(screen.getByTestId("ipc-active-table").textContent).toContain("每份件数");
    expect(screen.getByTestId("ipc-draft-table").textContent).toContain("每份件数");
    fireEvent.change(screen.getByTestId("ipc-form-merchant"), { target: { value: "m_bar_1" } });
    fireEvent.change(screen.getByTestId("ipc-form-category"), { target: { value: "beer" } });
    fireEvent.change(screen.getByTestId("ipc-form-name"), { target: { value: "啤酒六罐装" } });
    fireEvent.change(screen.getByTestId("ipc-form-price"), { target: { value: "60" } });
    fireEvent.change(screen.getByTestId("ipc-form-pack"), { target: { value: "6" } });
    fireEvent.change(screen.getByTestId("ipc-form-effective-from"), { target: { value: "2026-12-01" } });
    fireEvent.click(screen.getByTestId("ipc-form-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/config/internal-price-item",
      expect.objectContaining({ itemName: "啤酒六罐装", priceCent: 6000, packQuantity: 6 })));
  });

  // HP-P01（BSM「内部结算价目录」「实际提供商品或服务的主体提交价格」；第十二批操作员裁决补充第 4 条「每小时内部价」）：
  // 停车由城市项目公司经营，停车抵免每小时内部结算价的提供方是经营主体而非商户，提供商家与提供主体二选一。
  it("提供方为经营主体：只填提供主体，POST 带 providerEntityId、merchantId 为空；两者都填被拦", async () => {
    const post = vi.fn().mockResolvedValue({ itemCode: "sku_pk_1", poolOverflow: [] });
    renderPage(makeApi(vi.fn().mockResolvedValue([]), post));
    await waitFor(() => expect(screen.queryByTestId("ipc-form-entity")).not.toBeNull());
    fireEvent.change(screen.getByTestId("ipc-form-merchant"), { target: { value: "m_bar_1" } });
    fireEvent.change(screen.getByTestId("ipc-form-entity"), { target: { value: "be_cpc_1" } });
    fireEvent.change(screen.getByTestId("ipc-form-category"), { target: { value: "parking_credit" } });
    fireEvent.change(screen.getByTestId("ipc-form-name"), { target: { value: "停车抵免（每小时）" } });
    fireEvent.change(screen.getByTestId("ipc-form-price"), { target: { value: "8" } });
    await waitFor(() => expect(screen.queryByTestId("ipc-form-effective-from")).not.toBeNull());
    fireEvent.change(screen.getByTestId("ipc-form-effective-from"), { target: { value: "2026-12-01" } });
    fireEvent.click(screen.getByTestId("ipc-form-submit"));
    await waitFor(() => expect(screen.getByTestId("ipc-form-error").textContent).toContain("二选一"));
    expect(post).not.toHaveBeenCalled();

    fireEvent.change(screen.getByTestId("ipc-form-merchant"), { target: { value: "" } });
    fireEvent.click(screen.getByTestId("ipc-form-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(
      "/api/v1/settlement/config/internal-price-item",
      expect.objectContaining({ merchantId: null, providerEntityId: "be_cpc_1", category: "parking_credit", priceCent: 800,
        effectiveFrom: "2026-12-01" }),
    ));
  });

  // 第十八批 AW 段 291-R2（ENUM:54「实际提供商品或服务的主体提交，对应域主管公司审批」；PGM:660「查看、导出和修改分别授权」）：
  // 提交单列 settlement.internal_price.submit，只有提交码、没有结算配置维护码的提供方账号能提交新条目，不能复核转正。
  it("持 settlement.internal_price.submit、无 settlement.config.manage 的账号：可提交新条目、不能转正", async () => {
    const get = vi.fn().mockResolvedValue(ROWS);
    const post = vi.fn().mockResolvedValue({ itemCode: "sku_new_2", poolOverflow: [] });
    const perms: EffectivePermissionsState = {
      status: "ready", value: { grants: ["settlement.config.view", "settlement.internal_price.submit"], denies: [], wildcard: false },
    };
    renderPage(makeApi(get, post), vi.fn(), perms);
    await waitFor(() => expect(screen.getByTestId("internal-price-catalog-page")).toBeTruthy());
    await waitFor(() => expect(screen.getByTestId("ipc-draft-sku_bp_p1")).toBeTruthy());
    expect((screen.getByTestId("ipc-activate-sku_bp_p1") as HTMLButtonElement).disabled).toBe(true);
    fireEvent.change(screen.getByTestId("ipc-form-merchant"), { target: { value: "m_bar_1" } });
    fireEvent.change(screen.getByTestId("ipc-form-category"), { target: { value: "spirit" } });
    fireEvent.change(screen.getByTestId("ipc-form-name"), { target: { value: "新款朗姆" } });
    fireEvent.change(screen.getByTestId("ipc-form-price"), { target: { value: "52" } });
    await waitFor(() => expect(screen.queryByTestId("ipc-form-effective-from")).not.toBeNull());
    fireEvent.change(screen.getByTestId("ipc-form-effective-from"), { target: { value: "2026-12-01" } });
    fireEvent.click(screen.getByTestId("ipc-form-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(
      "/api/v1/settlement/config/internal-price-item",
      expect.objectContaining({ merchantId: "m_bar_1", itemName: "新款朗姆", priceCent: 5200, effectiveFrom: "2026-12-01" }),
    ));
  });

  it("267-R1（ENUM:79 一律叫「商品规格」；BSM:1670「内部结算价目录（按商品规格逐项建目录）」；PGM:287）：页头不写 SKU，商家与主体输入框写「编号」", async () => {
    const get = vi.fn().mockResolvedValue(ROWS);
    renderPage(makeApi(get));
    await waitFor(() => expect(screen.getByTestId("ipc-price-sku_bp_p1")).toBeTruthy());
    expect(document.body.textContent).toContain("内部结算价目录（按商品规格逐项建目录）");
    expect(document.body.textContent).not.toContain("SKU");
    expect(screen.getByTestId("ipc-filter-merchant").getAttribute("placeholder")).toBe("商户编号");
    expect(screen.getByTestId("ipc-form-merchant").getAttribute("placeholder")).toBe("商户编号");
    expect(screen.getByTestId("ipc-form-entity").getAttribute("placeholder")).toMatch(/^经营主体编号/);
  });

  // 第十八批 BA 段第 355 条 355-R1（BSM:521「必须填写生效起始日期……按指定日期生效，不即改即生效」；BSM:1671「指定生效时间并只影响后续业务」）：
  // 保存草案必填生效起始日期并随请求提交；批准后待生效的版本在生效条目表显示「待生效（自某日起）」，草案队列列出生效起始日期。
  it("355-R1：生效起始日期必填并随草案提交，待生效版本显示待生效（自某日起）", async () => {
    const scheduled = { ...ROWS[0], id: "row_s", priceCent: 5600, status: "scheduled", effectiveFrom: "2026-12-01" };
    const draft = { ...ROWS[1], effectiveFrom: "2026-12-05" };
    const post = vi.fn().mockResolvedValue({ itemCode: "sku_bp_p1", poolOverflow: [] });
    renderPage(makeApi(vi.fn().mockResolvedValue([scheduled, draft]), post));
    await waitFor(() => expect(screen.queryByTestId("ipc-form-effective-from")).not.toBeNull());
    await waitFor(() => expect(screen.queryByTestId("ipc-active-sku_bp_p1")).not.toBeNull());
    // 第十八批 DR 段 622-R4：生效起始日期可填今天。
    await waitFor(() => expect(screen.queryByTestId("internal-price-catalog-page")?.textContent ?? "")
      .toContain("自所填生效起始日期（按营业日，可填今天；填今天的批准后立即生效）起对之后的核销/结算生效"));
    expect(screen.getByTestId("ipc-active-sku_bp_p1").textContent).toContain("待生效（自 2026-12-01 起）");
    expect(screen.getByTestId("ipc-draft-sku_bp_p1").textContent).toContain("2026-12-05");

    fireEvent.change(screen.getByTestId("ipc-form-code"), { target: { value: "sku_bp_p1" } });
    fireEvent.change(screen.getByTestId("ipc-form-merchant"), { target: { value: "m_bar_1" } });
    fireEvent.change(screen.getByTestId("ipc-form-category"), { target: { value: "spirit" } });
    fireEvent.change(screen.getByTestId("ipc-form-name"), { target: { value: "威士忌" } });
    fireEvent.change(screen.getByTestId("ipc-form-price"), { target: { value: "60" } });
    fireEvent.click(screen.getByTestId("ipc-form-submit"));
    await waitFor(() => expect(screen.getByTestId("ipc-form-error").textContent).toContain("生效起始日期"));
    expect(post).not.toHaveBeenCalled();

    fireEvent.change(screen.getByTestId("ipc-form-effective-from"), { target: { value: "2026-12-08" } });
    fireEvent.click(screen.getByTestId("ipc-form-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(
      "/api/v1/settlement/config/internal-price-item",
      expect.objectContaining({ itemCode: "sku_bp_p1", priceCent: 6000, effectiveFrom: "2026-12-08" }),
    ));
  });

  // 第十八批 DR 段第 622 条 622-R5（规矩 36、19）：草案按后端给的生效时机写明；已过的复核转正置灰，悬停写同一句。
  it("622-R5：草案按生效时机标注，已过的复核转正置灰", async () => {
    const passed = { ...ROWS[1], effectiveFrom: "2026-12-14", effectiveTiming: "passed" };
    const today = { ...ROWS[1], id: "row_t", itemCode: "sku_bp_p2", effectiveFrom: "2026-12-15", effectiveTiming: "today" };
    renderPage(makeApi(vi.fn().mockResolvedValue([ROWS[0], passed, today])));
    await waitFor(() => expect(screen.queryByTestId("ipc-draft-timing-sku_bp_p1")?.textContent ?? "")
      .toContain("生效起始日期已过，须起草人改期后重新提交"));
    expect(screen.getByTestId("ipc-activate-sku_bp_p1").hasAttribute("disabled")).toBe(true);
    expect(screen.getByTestId("ipc-activate-sku_bp_p1").getAttribute("title")).toBe("生效起始日期已过，须起草人改期后重新提交");
    expect(screen.getByTestId("ipc-draft-timing-sku_bp_p2").textContent).toBe("生效日为今天，批准即生效");
    expect(screen.getByTestId("ipc-activate-sku_bp_p2").hasAttribute("disabled")).toBe(false);
  });

  // 第十八批 DR 段第 622 条 622-R7：日期框最早可选提供方当前营业日（只带商户，主体提供的不带参数取平台默认）。
  it("622-R7：生效起始日期框最早可选提供方当前营业日", async () => {
    const get = vi.fn().mockImplementation((url: string) => Promise.resolve(url.startsWith("/api/v1/settlement/config/business-date")
      ? { businessDate: "2026-12-15" } : []));
    renderPage(makeApi(get));
    await waitFor(() => expect(screen.queryByTestId("ipc-form-merchant")).not.toBeNull());
    fireEvent.change(screen.getByTestId("ipc-form-merchant"), { target: { value: "m_bar_1" } });
    await waitFor(() => expect(get).toHaveBeenCalledWith("/api/v1/settlement/config/business-date?merchant_id=m_bar_1"));
    await waitFor(() => expect(screen.getByTestId("ipc-form-effective-from").getAttribute("min") ?? "").toBe("2026-12-15"));
  });

  it("草案复核转正走泛化端点 internal_price_item/{id}/activate", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(vi.fn().mockResolvedValue(ROWS), post));
    fireEvent.click(await screen.findByTestId("ipc-activate-sku_bp_p1"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(
      "/api/v1/settlement/config/internal_price_item/row_d/activate"));
  });

  it("下线归档必填理由；带理由 POST archive（软删留库，不影响历史引用）", async () => {
    const post = vi.fn().mockResolvedValue({});
    const { setGlobalError } = renderPage(makeApi(vi.fn().mockResolvedValue(ROWS), post));
    fireEvent.click(await screen.findByTestId("ipc-archive-sku_bp_p1"));
    await waitFor(() => expect(setGlobalError).toHaveBeenCalledWith(expect.stringContaining("理由")));
    expect(post).not.toHaveBeenCalled();

    fireEvent.change(screen.getByTestId("ipc-archive-reason-sku_bp_p1"), { target: { value: "该 SKU 已停售" } });
    fireEvent.click(screen.getByTestId("ipc-archive-sku_bp_p1"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(
      "/api/v1/settlement/config/internal_price_item/row_a/archive",
      expect.objectContaining({ archiveReason: "该 SKU 已停售", idempotencyKey: expect.any(String) }),
    ));
  });
});

// 第十八批 DP 段第 512 条 512-R4（规矩 62；2026-12-10 18DP 控制席判定第 1、2、4、6 点）：复核转正被 409 PASS_POOL_OVERFLOW 拦下当场给「提交超池审批申请」；
// 商户人员起草的照样看到超池提示，申请入口对他置灰并写原因。
describe("InternalPriceCatalogPage 超池审批申请（第 512 条 512-R4）", () => {
  const POOL_URL = "/api/v1/settlement/config/pool-overflow-applications";
  const overflowError = () => new ApiError("操作冲突：按这个改动，以下通票第一段应分合计会超过最不利一张票的可分配池：夜场通票（一号综合体，第一段 1,600.00 元，池 1,500.00 元，每份超出 100.00 元，已批超出 0.00 元，自 2026 年 12 月 1 日起）。须先提交超池审批申请，经平台审批后才能生效（超出部分由娱乐平台公司承担）",
    { detail: { path: "x", status: 409, requestId: null, raw: "" }, code: "CONFLICT", detailCode: "PASS_POOL_OVERFLOW" });

  it("复核转正被 PASS_POOL_OVERFLOW 拦下：当场出「提交超池审批申请」，提交体带 internal_price_item 与草案编号", async () => {
    const post = vi.fn().mockImplementation((url: string) => (url.endsWith("/activate") ? Promise.reject(overflowError()) : Promise.resolve({ id: "ppo_new" })));
    renderPage(makeApi(vi.fn().mockResolvedValue(ROWS), post));
    await waitFor(() => expect(screen.queryByTestId("ipc-activate-sku_bp_p1")).not.toBeNull());
    fireEvent.click(screen.getByTestId("ipc-activate-sku_bp_p1"));
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-apply-submit")).not.toBeNull());
    fireEvent.change(screen.getByTestId("pool-overflow-apply-reason"), { target: { value: "威士忌提价后通票让利" } });
    fireEvent.click(screen.getByTestId("pool-overflow-apply-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(POOL_URL, { changeType: "internal_price_item", changeId: "row_d", reason: "威士忌提价后通票让利" }));
  });

  it("商户人员保存草案响应带超池明细：照样写超池提示，申请入口置灰并写明「超池审批申请须由平台人员提交」", async () => {
    const line = { ticketTypeId: "tt_1", ticketName: "夜场通票", projectId: "prj_1", projectName: "一号综合体", schemeVersionId: "sv_1", lowestPriceCent: 20000,
      firstSegmentCent: 160000, poolCent: 150000, excessCent: 10000, approvedExcessCent: 0, fromDate: "2026-12-01" };
    const post = vi.fn().mockResolvedValue({ itemCode: "sku_new_1", draftId: "ipc_d_9", poolOverflow: [line] });
    render(<InternalPriceCatalogPage api={makeApi(vi.fn().mockResolvedValue([]), post)}
      user={{ id: "u_bar", username: "bar-staff", accountType: "staff", merchantId: "m_bar_1" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
    await waitFor(() => expect(screen.queryByTestId("ipc-create-form")).not.toBeNull());
    fireEvent.change(screen.getByTestId("ipc-form-merchant"), { target: { value: "m_bar_1" } });
    fireEvent.change(screen.getByTestId("ipc-form-category"), { target: { value: "spirit" } });
    fireEvent.change(screen.getByTestId("ipc-form-name"), { target: { value: "新款金酒" } });
    fireEvent.change(screen.getByTestId("ipc-form-price"), { target: { value: "68" } });
    await waitFor(() => expect(screen.queryByTestId("ipc-form-effective-from")).not.toBeNull());
    fireEvent.change(screen.getByTestId("ipc-form-effective-from"), { target: { value: "2026-12-01" } });
    fireEvent.click(screen.getByTestId("ipc-form-submit"));
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-saved")?.textContent).toContain(
      "夜场通票（一号综合体，第一段 1,600.00 元，池 1,500.00 元，每份超出 100.00 元，已批超出 0.00 元，自 2026年12月1日起）。已照存，须先提交超池审批申请，批准后才能生效"));
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-apply-blocked")?.textContent).toBe("超池审批申请须由平台人员提交"));
    fireEvent.change(screen.getByTestId("pool-overflow-apply-reason"), { target: { value: "想提申请" } });
    const submit = screen.getByTestId("pool-overflow-apply-submit") as HTMLButtonElement;
    expect(submit.disabled).toBe(true);
    expect(submit.title).toBe("超池审批申请须由平台人员提交");
  });
});

// 第十八批第 733 条（规矩 40「姓名（账号）」）：草案队列起草人写姓名（账号），没有姓名的只写账号。
describe("InternalPriceCatalogPage 起草人（第 733 条）", () => {
  it("草案的起草人写「姓名（账号）」，没有姓名只写账号", async () => {
    renderPage(makeApi(vi.fn().mockResolvedValue([
      { ...ROWS[1], updatedByName: "张三" }, { ...ROWS[1], id: "row_o", itemCode: "sku_bp_p2", updatedBy: "op_c" },
    ])));
    await waitFor(() => expect(screen.queryByTestId("ipc-draft-sku_bp_p1")?.textContent ?? "").toContain("张三（op_b）"));
    expect(screen.getByTestId("ipc-draft-sku_bp_p2").children[8]?.textContent).toBe("op_c");
  });
});

// 第十八批 DS 段第 729 条 729-R3（R1 修复意见 2、6、7；规矩 48「申请人自己撤回」；JDS-28、JDS-31；规矩 36）：内部结算价草案由提供方起草，起草人本人在草案队列
// 撤回自己的草案，别人起草的行撤回置灰并写明原因；撤回调泛化撤回口（只带幂等键），重读后该行不在队列。
describe("InternalPriceCatalogPage 草案撤回（第 729 条）", () => {
  it("提供方起草人本人可撤回自己的草案，他人草案置灰写「只有起草人本人或最高权限能撤回」；撤回后该行离开队列", async () => {
    const mine = { ...ROWS[1], updatedBy: "u_bar" };
    const others = { ...ROWS[1], id: "row_o", itemCode: "sku_bp_p2", updatedBy: "op_b" };
    let rows: unknown[] = [ROWS[0], mine, others];
    const get = vi.fn().mockImplementation(() => Promise.resolve(rows));
    const post = vi.fn().mockImplementation((url: string) => {
      if (url.endsWith("/withdraw")) rows = [ROWS[0], others];
      return Promise.resolve(null);
    });
    const perms: EffectivePermissionsState = {
      status: "ready", value: { grants: ["settlement.internal_price.submit", "bar.internal_settlement_price.view"], denies: [], wildcard: false },
    };
    render(<InternalPriceCatalogPage api={makeApi(get, post)}
      user={{ id: "u_bar", username: "bar-staff", accountType: "staff", merchantId: "m_bar_1" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={perms} />);
    await waitFor(() => expect(screen.queryByTestId("ipc-draft-sku_bp_p2")?.textContent ?? "").toContain("只有起草人本人或最高权限能撤回"));
    const blocked = screen.getByTestId("ipc-withdraw-sku_bp_p2") as HTMLButtonElement;
    expect(blocked.disabled).toBe(true);
    expect(blocked.title).toBe("只有起草人本人或最高权限能撤回");
    expect((screen.getByTestId("ipc-withdraw-sku_bp_p1") as HTMLButtonElement).disabled).toBe(false);
    expect(screen.queryByTestId("ipc-withdraw-hint-sku_bp_p1")).toBeNull();

    fireEvent.click(screen.getByTestId("ipc-withdraw-sku_bp_p1"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/config/internal_price_item/row_d/withdraw",
      { idempotencyKey: expect.any(String) }));
    await waitFor(() => expect(screen.queryByTestId("ipc-draft-sku_bp_p1")).toBeNull());
    expect(screen.queryByTestId("ipc-draft-sku_bp_p2")).not.toBeNull();
  });
});
