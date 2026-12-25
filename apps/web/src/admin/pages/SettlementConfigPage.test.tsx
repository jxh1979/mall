// 文件版本：V0.26
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { SettlementConfigPage } from "./SettlementConfigPage";
import { ApiError } from "../../shared/apiError";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState } from "../types";

// 结算配置中心总控页(ADM-STL-001)组件测试:概览默认值 + 通票分账 8 块「改」落草案 + 草案队列转正/下线路由 + 差人友好提示。
const DEFAULTS = [
  // S4:原「项目公司留存比例」已并入门票综合服务费(同一项只扣一次),留存卡片下线。
  // 第十八批 AW 段 293-R1、339-R1：不再有套票折扣归属；凑整允许误差全平台一行、连同上下限显示。
  { group: "通票分账", key: "rounding_tolerance_cent", label: "通票凑整允许误差", value: "5 元（上下限未配置）" },
  // V340(P0-D):卡座提成出厂默认 = 改造前写死值(销售 1500bp)。第十八批 CB 段第 397 条：积分累计率已撤下，栏目名「卡座提成」。
  { group: "卡座提成", key: "commission_rate_sales", label: "卡座提成率·销售人员(万分比)", value: "1500" },
  { group: "卡座提成", key: "commission_rate_non_sales", label: "卡座提成率·非销售人员(万分比)", value: "1000" },
];
const OVERVIEW_NO_DRAFT = { platformDefaults: DEFAULTS, pendingDraftCount: 0, pendingDrafts: [] };
const OVERVIEW_WITH_DRAFTS = {
  platformDefaults: DEFAULTS,
  pendingDraftCount: 2,
  pendingDrafts: [
    { id: "tdmr_d_1", configGroup: "merchant_rate", summary: "project=__DEFAULT__ 商户=m1 每客/固定=500/-" },
    { id: "trt_d_1", configGroup: "rank_tiers", summary: "project=proj_9 排名档位草案(2 档)" },
  ],
};
const OVERVIEW_WITH_COMMISSION_DRAFT = {
  platformDefaults: DEFAULTS,
  pendingDraftCount: 1,
  pendingDrafts: [
    { id: "bcrc_d_1", configGroup: "commission_rate", summary: "project=__DEFAULT__ 商户=m1 角色=sales 提成 2000bps" },
  ],
};

function makeApi(
  get = vi.fn().mockResolvedValue(OVERVIEW_NO_DRAFT),
  post = vi.fn().mockResolvedValue({}),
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
function renderPage(api: AdminApiClient, setGlobalError = vi.fn(),
  user: AdminPageProps["user"] = { id: "u1", username: "admin", accountType: "platform_admin" }) {
  const props: AdminPageProps = {
    api,
    user,
    setActionResult: vi.fn(),
    setGlobalError,
    effectivePermissions: ADMIN_PERMS,
  };
  render(<SettlementConfigPage {...props} />);
  return { setGlobalError };
}

afterEach(() => vi.restoreAllMocks());

// 第十八批 BQ 段第 371 条 371-R2、371-R3（BSM:521「必须填写生效起始日期……按指定日期生效，不即改即生效」）：涉钱配置草案填生效起始日期。
function fillEffectiveFrom(value = "2026-12-01") {
  fireEvent.change(screen.getByTestId("settlement-config-field-effectiveFrom"), { target: { value } });
}
// 第 1100 条 1100-R4、1100-R5（BSM:521；规矩 112）：渠道费与综合服务费连同下限、上限一起填，单位跟计费方式。
function fillFeeBounds(min = "1", max = "10000") {
  fireEvent.change(screen.getByTestId("settlement-config-field-minFeeValue"), { target: { value: min } });
  fireEvent.change(screen.getByTestId("settlement-config-field-maxFeeValue"), { target: { value: max } });
}

describe("SettlementConfigPage 结算配置中心(ADM-STL-001)", () => {
  it("概览默认展示当前生效默认值 + 无草案空态", async () => {
    const get = vi.fn().mockResolvedValue(OVERVIEW_NO_DRAFT);
    renderPage(makeApi(get));
    await waitFor(() => expect(get).toHaveBeenCalledWith("/api/v1/settlement/config/overview"));
    expect(await screen.findByTestId("settlement-config-page")).toBeTruthy();
    expect(screen.getByTestId("settlement-config-default-rounding_tolerance_cent").textContent).toContain("5 元（上下限未配置）");
    expect(screen.getByTestId("settlement-config-drafts-empty")).toBeTruthy();
  });

  it("通票分账栏目渲染 6 个配置块 + 通票分账方案(留存卡片已并入综合服务费)", async () => {
    renderPage(makeApi());
    await screen.findByTestId("settlement-config-ticket-distribution");
    // BSM:576、第 600 条：最高权限本人发起的不需审批。
    expect(screen.getByTestId("settlement-config-ticket-distribution").textContent).toContain("最高权限本人提交的即转正");
    for (const key of [
      "distribution_method", "comprehensive_service_fee", "pass_gift_cost", "combo_discount", "channel_fee",
      "revenue_stream_attribution",
    ]) {
      expect(screen.getByTestId(`settlement-config-block-${key}`)).toBeTruthy();
    }
    // S4:原「项目公司留存比例」卡片不复存在——与门票综合服务费为同一项、只扣一次。
    expect(screen.queryByTestId("settlement-config-block-retention")).toBeNull();
    // 第十八批第 2 条:旧「排名档位梯子」「商户每客单价 / 固定额」两块合并为通票分账方案(参与家数档位表＋第一段名单)。
    expect(screen.queryByTestId("settlement-config-block-rank_tiers")).toBeNull();
    expect(screen.queryByTestId("settlement-config-block-merchant_rate")).toBeNull();
    expect(screen.getByTestId("distribution-scheme-panel")).toBeTruthy();
  });

  // 第十八批 AT 段 292-R2（BSM:754「尾数落在后台配置的允许尾数集合内——业务参数，全平台统一可配，出厂默认 8、9、0」）。
  async function openComboDiscount(get: ReturnType<typeof vi.fn>) {
    await waitFor(() => expect(get).toHaveBeenCalledWith("/api/v1/settlement/config/overview"));
    fireEvent.click(await screen.findByTestId("settlement-config-edit-combo_discount"));
    await waitFor(() => expect(screen.queryByLabelText("尾数 8")).not.toBeNull());
  }

  function fillToleranceBounds(min: string, max: string) {
    fireEvent.change(screen.getByTestId("settlement-config-field-roundingToleranceMinYuan"), { target: { value: min } });
    fireEvent.change(screen.getByTestId("settlement-config-field-roundingToleranceMaxYuan"), { target: { value: max } });
  }

  // 第十八批 AW 段 293-R2（BSM:754「凑整产生的差额按各业态价格比例，与折扣一并分摊到各域，由各域主管公司按份额各自承担或取得」）。
  it("通票凑整参数表单不再有折扣归属与平台分摊万分比，请求体不带 discountBearer", async () => {
    const get = vi.fn().mockResolvedValue(OVERVIEW_NO_DRAFT);
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(get, post));
    await waitFor(() => expect(screen.getByTestId("settlement-config-block-combo_discount").textContent).toContain("通票凑整参数"));
    await openComboDiscount(get);
    expect(screen.queryByTestId("settlement-config-field-discountBearer")).toBeNull();
    expect(screen.queryByTestId("settlement-config-field-splitPlatformBps")).toBeNull();
    fillToleranceBounds("0", "10");
    fillEffectiveFrom();
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    fireEvent.click(await screen.findByTestId("settlement-config-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(
      "/api/v1/settlement/config/combo-discount",
      expect.objectContaining({ idempotencyKey: expect.any(String), roundingToleranceCent: 500, effectiveFrom: "2026-12-01" }),
    ));
    expect(post.mock.calls[0]?.[1]).not.toHaveProperty("discountBearer");
    expect(post.mock.calls[0]?.[1]).not.toHaveProperty("splitPlatformBps");
  });

  // 第十八批 AW 段 339-R2（BSM:754「允许误差可配（业务参数，全平台统一可配，出厂默认 5 元，须同时配置上下限）」）。
  it("通票凑整参数：无项目输入，误差须同填上下限，越界不发请求并提示；齐全时 POST 带上下限（分）", async () => {
    const get = vi.fn().mockResolvedValue(OVERVIEW_NO_DRAFT);
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(get, post));
    await openComboDiscount(get);
    expect(screen.queryByTestId("settlement-config-field-projectId")).toBeNull();

    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    await waitFor(() => expect(screen.getByText(/误差须同时填写上下限，且在上下限之间/)).toBeTruthy());
    fillToleranceBounds("6", "10");
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    await waitFor(() => expect(screen.getByText(/误差须同时填写上下限，且在上下限之间/)).toBeTruthy());
    expect(post).not.toHaveBeenCalled();

    fillToleranceBounds("1", "8.5");
    fillEffectiveFrom();
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    fireEvent.click(await screen.findByTestId("settlement-config-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(
      "/api/v1/settlement/config/combo-discount",
      expect.objectContaining({ roundingToleranceCent: 500, roundingToleranceMinCent: 100, roundingToleranceMaxCent: 850,
        effectiveFrom: "2026-12-01" }),
    ));
    expect(post.mock.calls[0]?.[1]).not.toHaveProperty("projectId");
  });

  it("全平台默认的套票折扣可配凑整允许尾数：默认勾 8、9、0，改选后按集合提交", async () => {
    const get = vi.fn().mockResolvedValue(OVERVIEW_NO_DRAFT);
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(get, post));
    await openComboDiscount(get);
    for (const d of ["0", "8", "9"]) expect((screen.getByLabelText(`尾数 ${d}`) as HTMLInputElement).checked).toBe(true);
    expect((screen.getByLabelText("尾数 5") as HTMLInputElement).checked).toBe(false);

    fireEvent.click(screen.getByLabelText("尾数 8"));
    fireEvent.click(screen.getByLabelText("尾数 5"));
    fillToleranceBounds("0", "10");
    fillEffectiveFrom();
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    await waitFor(() => expect(screen.getByText("0、5、9")).toBeTruthy());
    fireEvent.click(screen.getByTestId("settlement-config-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/config/combo-discount", expect.anything()));
    const body = post.mock.calls[0]?.[1] as { roundingAllowedEndings: number[]; effectiveFrom: string };
    expect([...body.roundingAllowedEndings].sort((a, b) => a - b)).toEqual([0, 5, 9]);
    expect(body.effectiveFrom).toBe("2026-12-01");
  });

  it("允许尾数全部取消时不发请求并提示至少选一个", async () => {
    const get = vi.fn().mockResolvedValue(OVERVIEW_NO_DRAFT);
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(get, post));
    await openComboDiscount(get);
    for (const d of ["0", "8", "9"]) fireEvent.click(screen.getByLabelText(`尾数 ${d}`));

    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    await waitFor(() => expect(screen.getByText(/至少选一个允许尾数/)).toBeTruthy());
    expect(post).not.toHaveBeenCalled();
  });

  it("草案队列:merchant_rate 转正走泛化端点、下线走 archive 端点(带原因)", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(vi.fn().mockResolvedValue(OVERVIEW_WITH_DRAFTS), post));
    fireEvent.click(await screen.findByTestId("settlement-config-activate-tdmr_d_1"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/config/merchant_rate/tdmr_d_1/activate"));

    vi.spyOn(window, "prompt").mockReturnValue("重复配置");
    fireEvent.click(screen.getByTestId("settlement-config-archive-tdmr_d_1"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(
      "/api/v1/settlement/config/merchant_rate/tdmr_d_1/archive",
      expect.objectContaining({ archiveReason: "重复配置", idempotencyKey: expect.any(String) }),
    ));
  });

  it("仅营业额租金草案提示初始日期与变更次月生效规则", async () => {
    renderPage(makeApi(vi.fn().mockResolvedValue({
      ...OVERVIEW_WITH_DRAFTS,
      pendingDraftCount: 3,
      pendingDrafts: [
        ...OVERVIEW_WITH_DRAFTS.pendingDrafts,
        { id: "turnover_d_1", configGroup: "turnover_rent_rule", summary: "营业额租金草案" },
      ],
    })));
    const rentDraft = await screen.findByTestId("settlement-config-draft-turnover_d_1");
    expect(rentDraft.textContent).toContain("初始规则按填写日期生效");
    expect(rentDraft.textContent).toContain("已有规则变更统一按实际批准次月1日生效");
    expect(rentDraft.textContent).toContain("手填起日不决定变更生效");
    expect(screen.getByTestId("settlement-config-draft-tdmr_d_1").textContent).not.toContain("次月1日");
    expect(screen.getByTestId("settlement-config-draft-trt_d_1").textContent).not.toContain("次月1日");
  });

  it("草案队列:rank_tiers 转正走 /rank-tiers/activate 并从 summary 解析 project", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(vi.fn().mockResolvedValue(OVERVIEW_WITH_DRAFTS), post));
    fireEvent.click(await screen.findByTestId("settlement-config-activate-trt_d_1"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(
      "/api/v1/settlement/config/rank-tiers/activate",
      { projectId: "proj_9" },
    ));
    // rank_tiers 不在软删白名单 → 无「下线」按钮
    expect(screen.queryByTestId("settlement-config-archive-trt_d_1")).toBeNull();
  });

  // V340(P0-D/CFG-01):卡座提成率原写死在代码里,现进本页「卡座提成」栏目,同走落草案 + 差人复核转正。
  it("卡座提成栏目渲染卡座提成配置块 + 概览展示其当前生效值", async () => {
    renderPage(makeApi());
    await screen.findByTestId("settlement-config-commission-points");
    expect(screen.getByTestId("settlement-config-block-commission_rate")).toBeTruthy();
    expect(screen.getByTestId("settlement-config-default-commission_rate_sales").textContent).toContain("1500");
  });

  // 第十八批 CB 段第 397 条 397-R2（BSM:822「商户消费按商户所属业态的全国有效规则计算」）：积分累计率业务不读，本页撤下该块，页签改名「卡座提成」。
  it("397：结算配置中心不再有积分累计率", async () => {
    renderPage(makeApi());
    await waitFor(() => expect(screen.getByRole("tab", { name: "卡座提成" })).toBeInTheDocument());
    expect(screen.queryByRole("tab", { name: "提成与积分" })).toBeNull();
    expect(screen.queryByText("积分累计率")).toBeNull();
    expect(screen.queryByTestId("settlement-config-block-points_accrual_rate")).toBeNull();
    expect(screen.queryByTestId("settlement-config-field-amountCentPerPoint")).toBeNull();
  });

  // 第十八批第 3 条（BSM 第 749 行「渠道费用分两层、性质不同不可混用……官方渠道售出的票不扣销售渠道费，但仍扣通路费」）。
  it("「改」渠道费用：通路费按支付通路只配比例，销售渠道费才有每张票固定金额；POST 带费用层与渠道码", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(vi.fn().mockResolvedValue(OVERVIEW_NO_DRAFT), post));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-edit-channel_fee")).not.toBeNull());
    // 第十八批 BQ 段第 360 条 360-R3（BSM:521「必须填写生效起始日期……按指定日期生效，不即改即生效」；第十八批裁决 72「旧版保留」）。
    expect(screen.getByTestId("settlement-config-block-channel_fee").textContent)
      .toContain("改动落草案并须填生效起始日期（按营业日，可填今天）；复核批准后，填今天的立即生效，填以后日期的到日由系统生效，旧版本留档。");
    fireEvent.click(screen.getByTestId("settlement-config-edit-channel_fee"));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-field-feeLayer")).not.toBeNull());

    fireEvent.change(screen.getByTestId("settlement-config-field-feeLayer"), { target: { value: "sales" } });
    expect(screen.getByTestId("settlement-config-field-fixedAmountCent")).toBeTruthy();
    fireEvent.change(screen.getByTestId("settlement-config-field-feeLayer"), { target: { value: "route" } });
    expect(screen.queryByTestId("settlement-config-field-fixedAmountCent")).toBeNull();

    fireEvent.change(screen.getByTestId("settlement-config-field-channel"), { target: { value: "wechat" } });
    fireEvent.change(screen.getByTestId("settlement-config-field-feeBps"), { target: { value: "60" } });
    fillFeeBounds("40", "80");
    fillEffectiveFrom();
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    fireEvent.click(screen.getByTestId("settlement-config-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(
      "/api/v1/settlement/config/channel-fee",
      expect.objectContaining({ feeLayer: "route", channel: "wechat", feeBps: 60, fixedAmountCent: null, minFeeValue: 40, maxFeeValue: 80,
        idempotencyKey: expect.any(String), effectiveFrom: "2026-12-01" }),
    ));
  });

  // 1244-R1（BSM:1717～1724、752；ENUM:230；规矩 48）：每类收入只能归写明的那家公司，下拉只列它；订台低消、非散台服务费归各酒吧商户，没有公司可选。
  // NEW4-R1（BSM:521「必须填写生效起始日期」）。
  it("「改」收入流归因：公司下拉只列这类收入该归的那家，换收入流时清空；生效起始日期必填", async () => {
    const post = vi.fn().mockResolvedValue({});
    const entities = [["be_top", "平台公司", "platform_company"], ["be_ent_platform", "娱乐平台", "management_company"], ["be_amusement", "游乐", "management_company"],
      ["be_media", "传媒", "management_company"], ["be_central_catering", "中央餐饮", "management_company"], ["be_city", "甲城市", "project_company"],
      ["be_cp", "某某贸易", "management_company"]].map(([id, entityName, entityRole]) => ({ id, entityName, entityRole, status: "active" }));
    const get = vi.fn().mockImplementation((path: string) => Promise.resolve(path === "/api/v1/platform/business-entities" ? entities : OVERVIEW_NO_DRAFT));
    renderPage(makeApi(get, post));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-edit-revenue_stream_attribution")).not.toBeNull());
    fireEvent.click(screen.getByTestId("settlement-config-edit-revenue_stream_attribution"));
    const company = () => screen.queryByTestId("settlement-config-field-managementEntityId") as HTMLSelectElement | null;
    const offered = () => Array.from(company()!.options).map((option) => option.value).filter(Boolean);
    const pick = (stream: string) => fireEvent.change(screen.getByTestId("settlement-config-field-revenueStream"), { target: { value: stream } });
    await waitFor(() => expect(offered()).toEqual(["be_ent_platform"]));
    expect(screen.queryByTestId("settlement-config-field-beneficiaryKind")).toBeNull();

    for (const [stream, id] of Object.entries({ ticket_service_fee: "be_ent_platform", pass_gift_cost: "be_ent_platform", amusement_ticket: "be_amusement",
      performance_ticket: "be_media", supply_goods: "be_central_catering", venue_rent: "be_city" })) {
      pick(stream);
      expect(offered()).toEqual([id]);
      fireEvent.change(company()!, { target: { value: id } });
    }
    for (const stream of ["table_dining", "bar_service_fee"]) {
      pick(stream);
      expect(company()).toBeNull();
      expect(screen.getByTestId("settlement-config-per-merchant-hint").textContent).toContain("归产生它的各商户自己");
    }
    fillEffectiveFrom();
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    fireEvent.click(screen.getByTestId("settlement-config-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/config/revenue-stream-attribution",
      expect.objectContaining({ revenueStream: "bar_service_fee", beneficiaryKind: "per_merchant", managementEntityId: undefined, effectiveFrom: "2026-12-01" })));

    await waitFor(() => expect(screen.queryByTestId("settlement-config-submit")).toBeNull());
    post.mockClear();
    fireEvent.click(screen.getByTestId("settlement-config-edit-revenue_stream_attribution"));
    pick("performance_ticket");
    fireEvent.change(company()!, { target: { value: "be_media" } });
    pick("venue_rent");
    expect(company()!.value).toBe("");
    expect(company()!.textContent).toContain("甲城市");
    fireEvent.change(company()!, { target: { value: "be_city" } });
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-guided-error")?.textContent ?? "").toContain("生效起始日期必填。"));
    expect(post).not.toHaveBeenCalled();
    fillEffectiveFrom("2026-12-05");
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    fireEvent.click(screen.getByTestId("settlement-config-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/config/revenue-stream-attribution",
      expect.objectContaining({ revenueStream: "venue_rent", beneficiaryKind: "entity", managementEntityId: "be_city", effectiveFrom: "2026-12-05" })));
  });

  // 511-R8（BSM:749「不得减免」）：费率填 0 等于免收。
  it("「改」渠道费用：通路费填 0、指明渠道的销售渠道费比例与固定额都为 0 都不提交；不写渠道的通用行可为 0", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(vi.fn().mockResolvedValue(OVERVIEW_NO_DRAFT), post));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-edit-channel_fee")).not.toBeNull());
    fireEvent.click(screen.getByTestId("settlement-config-edit-channel_fee"));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-field-feeBps")?.getAttribute("min")).toBe("1"));
    expect(screen.getByTestId("settlement-config-guided").textContent).toContain("通路费率万分比（1~10000）");
    fireEvent.change(screen.getByTestId("settlement-config-field-channel"), { target: { value: "wechat" } });
    fireEvent.change(screen.getByTestId("settlement-config-field-feeBps"), { target: { value: "0" } });
    fillEffectiveFrom();
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-guided-error")?.textContent).toBe("通路费率万分比需为 1~10000 的整数。"));

    fireEvent.change(screen.getByTestId("settlement-config-field-feeLayer"), { target: { value: "sales" } });
    fireEvent.change(screen.getByTestId("settlement-config-field-channel"), { target: { value: "meituan" } });
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-guided-error")?.textContent)
      .toBe("指明渠道的销售渠道费，比例与每张票固定金额至少一个大于 0。"));
    expect(post).not.toHaveBeenCalled();

    fireEvent.change(screen.getByTestId("settlement-config-field-channel"), { target: { value: "" } });
    fillFeeBounds("0", "0");
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    fireEvent.click(screen.getByTestId("settlement-config-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/config/channel-fee",
      expect.objectContaining({ feeLayer: "sales", channel: null, feeBps: 0, minFeeValue: 0, maxFeeValue: 0 })));
  });

  // 第 1100 条 1100-R4（BSM:521「未填写上下限的参数不得上线」；BSM:749「不得减免」）。
  it("1100-R4：渠道费用漏填上下限、通路费下限填 0 都不提交；换成每张票固定金额后上下限按分填，确认页与请求体都带", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(vi.fn().mockResolvedValue(OVERVIEW_NO_DRAFT), post));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-edit-channel_fee")).not.toBeNull());
    fireEvent.click(screen.getByTestId("settlement-config-edit-channel_fee"));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-field-minFeeValue")?.closest("label")?.textContent).toBe("费用下限（万分比）"));
    fireEvent.change(screen.getByTestId("settlement-config-field-channel"), { target: { value: "wechat" } });
    fireEvent.change(screen.getByTestId("settlement-config-field-feeBps"), { target: { value: "60" } });
    fillEffectiveFrom();
    const refused = "费用下限、上限须同时填写整数（万分比），且 1 ≤ 下限 ≤ 取值 ≤ 上限 ≤ 10000。";
    for (const [min, max] of [["40", ""], ["0", "80"], ["40", "50"], ["40", "10001"]] as const) {
      fillFeeBounds(min, max);
      fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
      await waitFor(() => expect(screen.queryByTestId("settlement-config-guided-error")?.textContent).toBe(refused));
    }

    fireEvent.change(screen.getByTestId("settlement-config-field-feeLayer"), { target: { value: "sales" } });
    fireEvent.change(screen.getByTestId("settlement-config-field-channel"), { target: { value: "meituan" } });
    fireEvent.change(screen.getByTestId("settlement-config-field-feeBps"), { target: { value: "" } });
    fireEvent.change(screen.getByTestId("settlement-config-field-fixedAmountCent"), { target: { value: "12000" } });
    await waitFor(() => expect(screen.getByTestId("settlement-config-field-maxFeeValue").closest("label")?.textContent).toBe("费用上限（分）"));
    fillFeeBounds("100", "20000");
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    await waitFor(() => expect(document.body.textContent).toContain("下限 100，上限 20000"));
    expect(post).not.toHaveBeenCalled();
    fireEvent.click(screen.getByTestId("settlement-config-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/config/channel-fee",
      expect.objectContaining({ feeLayer: "sales", channel: "meituan", feeBps: 0, fixedAmountCent: 12000, minFeeValue: 100, maxFeeValue: 20000 })));
  });

  // 第 1100 条 1100-R5（BSM:521；BSM:755「按比例与按固定金额两种逐票计费方式互斥」）。
  it("1100-R5：门票综合服务费漏填上下限不提交；按比例填万分比、按固定额填分，确认页与请求体都带", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(vi.fn().mockResolvedValue(OVERVIEW_NO_DRAFT), post));
    const fill = async (feeBps: string, fixed: string, unit: string) => {
      await waitFor(() => expect(screen.queryByTestId("settlement-config-edit-comprehensive_service_fee")).not.toBeNull());
      fireEvent.click(screen.getByTestId("settlement-config-edit-comprehensive_service_fee"));
      await waitFor(() => expect(screen.queryByTestId("settlement-config-field-minFeeValue")).not.toBeNull());
      fireEvent.change(screen.getByTestId("settlement-config-field-feeBps"), { target: { value: feeBps } });
      fireEvent.change(screen.getByTestId("settlement-config-field-fixedAmountCent"), { target: { value: fixed } });
      fillEffectiveFrom();
      await waitFor(() => expect(screen.getByTestId("settlement-config-field-minFeeValue").closest("label")?.textContent).toBe(`费用下限（${unit}）`));
    };
    await fill("500", "", "万分比");
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-guided-error")?.textContent)
      .toBe("费用下限、上限须同时填写整数（万分比），且 0 ≤ 下限 ≤ 取值 ≤ 上限 ≤ 10000。"));
    fillFeeBounds("0", "900");
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    await waitFor(() => expect(document.body.textContent).toContain("下限 0，上限 900"));
    fireEvent.click(screen.getByTestId("settlement-config-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/config/comprehensive-service-fee",
      expect.objectContaining({ feeBps: 500, fixedAmountCent: null, minFeeValue: 0, maxFeeValue: 900 })));

    await waitFor(() => expect(screen.queryByTestId("settlement-config-field-feeBps")).toBeNull());
    await fill("", "12000", "分");
    fillFeeBounds("0", "11999");
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-guided-error")?.textContent)
      .toBe("费用下限、上限须同时填写整数（分），且 0 ≤ 下限 ≤ 取值 ≤ 上限。"));
    fillFeeBounds("0", "20000");
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    fireEvent.click(await screen.findByTestId("settlement-config-submit"));
    await waitFor(() => expect(post).toHaveBeenLastCalledWith("/api/v1/settlement/config/comprehensive-service-fee",
      expect.objectContaining({ feeBps: 0, fixedAmountCent: 12000, minFeeValue: 0, maxFeeValue: 20000 })));
  });

  // 18B 复核后裁决第 11 条「对，下线两个选项（推荐）」（ENUM 第 52 行「预扣数与日后实付数的差额也留在娱乐平台公司」）。
  it("「改」赠送权益预估成本：差额固定显示「差额留娱乐平台公司」，无结转下期／回补当期池选项，POST 不带差额规则", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(vi.fn().mockResolvedValue(OVERVIEW_NO_DRAFT), post));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-edit-pass_gift_cost")).not.toBeNull());
    fireEvent.click(screen.getByTestId("settlement-config-edit-pass_gift_cost"));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-variance-fixed")?.textContent ?? "").toContain("差额留娱乐平台公司"));
    expect(screen.queryByTestId("settlement-config-field-varianceHandling")).toBeNull();
    expect(document.body.textContent).not.toContain("结转下期");
    expect(document.body.textContent).not.toContain("回补当期");

    fireEvent.change(screen.getByTestId("settlement-config-field-ticketGiftAmountYuan"), { target: { value: "59" } });
    // 第十八批 DH 段第 395 条 E1-GC-R6（追-136 按票计整额上下限）：不填下限或上限有提示、不提交。
    await waitFor(() => expect(screen.queryByTestId("settlement-config-field-ticketGiftAmountMinYuan")).not.toBeNull());
    fillEffectiveFrom();
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-guided-error")?.textContent ?? "").toContain("整额下限与上限"));
    expect(post).not.toHaveBeenCalled();
    fireEvent.change(screen.getByTestId("settlement-config-field-ticketGiftAmountMinYuan"), { target: { value: "0" } });
    fireEvent.change(screen.getByTestId("settlement-config-field-ticketGiftAmountMaxYuan"), { target: { value: "100" } });
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    await waitFor(() => expect(document.body.textContent).toContain("下限 0 元，上限 100 元"));
    fireEvent.click(screen.getByTestId("settlement-config-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(
      "/api/v1/settlement/config/pass-gift-cost",
      expect.objectContaining({ predeductMode: "by_ticket_amount", ticketGiftAmountCent: 5900, ticketGiftAmountMinCent: 0,
        ticketGiftAmountMaxCent: 10000, idempotencyKey: expect.any(String), effectiveFrom: "2026-12-01" }),
    ));
    expect(post.mock.calls[0]?.[1]).not.toHaveProperty("varianceHandling");
  });

  it("赠送权益预估成本按件计：不显示整额上下限两格，提交体没有两键（E1-GC-R6）；公式乘可用次数（520）", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(vi.fn().mockResolvedValue(OVERVIEW_NO_DRAFT), post));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-edit-pass_gift_cost")).not.toBeNull());
    // 第 520 条 520-R1（追-142「算 3 杯；平时的预扣登记一起改」）：块说明、下拉项、按件计提示三处公式都写明乘可用次数。
    expect(screen.getByTestId("settlement-config-block-pass_gift_cost").textContent).toContain("票面各赠送权益数量 × 可用次数 × 提供方内部结算价之和");
    fireEvent.click(screen.getByTestId("settlement-config-edit-pass_gift_cost"));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-field-ticketGiftAmountMinYuan")).not.toBeNull());
    expect(screen.getByTestId("settlement-config-field-predeductMode").textContent).toContain("按件计（票面各权益数量 × 可用次数 × 内部结算价之和）");
    fireEvent.change(screen.getByTestId("settlement-config-field-predeductMode"), { target: { value: "by_item" } });
    expect(screen.queryByTestId("settlement-config-field-ticketGiftAmountMinYuan")).toBeNull();
    expect(screen.queryByTestId("settlement-config-field-ticketGiftAmountMaxYuan")).toBeNull();
    expect(screen.getByTestId("settlement-config-by-item-hint").textContent).toContain("各赠送权益数量 × 可用次数 × 提供方内部结算价之和");
    fillEffectiveFrom();
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    fireEvent.click(screen.getByTestId("settlement-config-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/config/pass-gift-cost", expect.objectContaining({ predeductMode: "by_item" })));
    expect(post.mock.calls[0]?.[1]).not.toHaveProperty("ticketGiftAmountMinCent");
    expect(post.mock.calls[0]?.[1]).not.toHaveProperty("ticketGiftAmountMaxCent");
  });

  // 第 521 条 521-R2（追-143「追溯不套，格子删掉，登记」；第十八批第 11 条「相关选项与说明一起删掉」）。
  it("521：赠送权益预估成本表单没有每月封顶，确认摘要与提交体都不带", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(vi.fn().mockResolvedValue(OVERVIEW_NO_DRAFT), post));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-edit-pass_gift_cost")).not.toBeNull());
    fireEvent.click(screen.getByTestId("settlement-config-edit-pass_gift_cost"));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-field-predeductMode")).not.toBeNull());
    expect(screen.queryByTestId("settlement-config-field-monthlyCapAmountCent")).toBeNull();
    fireEvent.change(screen.getByTestId("settlement-config-field-predeductMode"), { target: { value: "by_item" } });
    fillEffectiveFrom();
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-guided-summary")?.textContent ?? "").toContain("由票面推导"));
    expect(screen.getByTestId("settlement-config-guided-summary").textContent).not.toContain("每月封顶");
    fireEvent.click(screen.getByTestId("settlement-config-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/config/pass-gift-cost", expect.objectContaining({ predeductMode: "by_item" })));
    expect(post.mock.calls[0]?.[1]).not.toHaveProperty("monthlyCapAmountCent");
  });

  it("521：综合服务费表单的月度封顶仍在", async () => {
    renderPage(makeApi());
    await waitFor(() => expect(screen.queryByTestId("settlement-config-edit-comprehensive_service_fee")).not.toBeNull());
    fireEvent.click(screen.getByTestId("settlement-config-edit-comprehensive_service_fee"));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-field-monthlyCapAmountCent")).not.toBeNull());
  });

  it("提成通告期按酒吧提交，天数和上下限须有效，审批与费率变更分开", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(vi.fn().mockResolvedValue({
      ...OVERVIEW_NO_DRAFT,
      commissionNoticePeriods: [{ merchantId: "m_bar_1", merchantName: "甲店", noticeDays: 3, minDays: 1, maxDays: 7 }],
    }), post));
    fireEvent.click(await screen.findByTestId("settlement-config-edit-commission_notice_period"));
    const change = (k: string, value: string) => fireEvent.change(screen.getByTestId("settlement-config-field-" + k), { target: { value } });
    change("merchantId", "m_bar_1");
    change("noticeDays", "0");
    change("minDays", "1");
    change("maxDays", "7");
    fillEffectiveFrom();
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    expect(screen.queryByTestId("settlement-config-submit")).toBeNull();
    expect(post).not.toHaveBeenCalled();
    change("noticeDays", "8");
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    expect(screen.queryByTestId("settlement-config-submit")).toBeNull();
    change("noticeDays", "5");
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    fireEvent.click(screen.getByTestId("settlement-config-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(
      "/api/v1/settlement/config/commission-notice-period",
      expect.objectContaining({ merchantId: "m_bar_1", noticeDays: 5, minDays: 1, maxDays: 7, effectiveFrom: "2026-12-01" }),
    ));
  });

  it("511-R9：通路费的通路码提示写明刷卡填 pos", async () => {
    renderPage(makeApi(vi.fn().mockResolvedValue(OVERVIEW_NO_DRAFT), vi.fn()));
    fireEvent.click(await screen.findByTestId("settlement-config-edit-channel_fee"));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-field-channel")?.closest("label")?.textContent ?? "").toContain("pos（刷卡）"));
  });

  it("待复核提成不能提示批准即生效", async () => {
    renderPage(makeApi(vi.fn().mockResolvedValue({
      ...OVERVIEW_WITH_COMMISSION_DRAFT,
      pendingDrafts: [{ id: "rate", configGroup: "commission_rate", summary: "销售岗费率", effectiveFrom: "2026-12-01", effectiveTiming: "today" }],
    }), vi.fn()));
    const text = (await screen.findByTestId("settlement-config-draft-timing-rate")).textContent;
    expect(text).toContain("通告期");
    expect(text).not.toContain("批准即生效");
  });

  it("「改」卡座提成费率 → 按项目×商户×角色档 POST 落草案端点", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(vi.fn().mockResolvedValue(OVERVIEW_NO_DRAFT), post));
    fireEvent.click(await screen.findByTestId("settlement-config-edit-commission_rate"));
    fireEvent.change(screen.getByTestId("settlement-config-field-merchantId"), { target: { value: "m_bar_1" } });
    fireEvent.change(screen.getByTestId("settlement-config-field-roleType"), { target: { value: "non_sales" } });
    fireEvent.change(screen.getByTestId("settlement-config-field-rateBp"), { target: { value: "1200" } });
    fillEffectiveFrom();
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    // 1091-R8（BSM:1071、ENUM:108「须同时配置上下限」）：上下限不填、把提成率夹在外面都交不了。
    const error = () => screen.queryByTestId("settlement-config-guided-error")?.textContent ?? "";
    await waitFor(() => expect(error()).toContain("提成率、下限、上限须同时填写"));
    fireEvent.change(screen.getByTestId("settlement-config-field-minRateBp"), { target: { value: "1300" } });
    fireEvent.change(screen.getByTestId("settlement-config-field-maxRateBp"), { target: { value: "2000" } });
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    expect(error()).toContain("提成率、下限、上限须同时填写");
    expect(screen.queryByTestId("settlement-config-submit")).toBeNull();
    fireEvent.change(screen.getByTestId("settlement-config-field-minRateBp"), { target: { value: "800" } });
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    expect(screen.getByText("1200（下限 800，上限 2000）")).toBeTruthy();
    fireEvent.click(screen.getByTestId("settlement-config-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(
      "/api/v1/settlement/config/commission-rate",
      expect.objectContaining({
        merchantId: "m_bar_1", roleType: "non_sales", rateBp: 1200, minRateBp: 800, maxRateBp: 2000, idempotencyKey: expect.any(String), effectiveFrom: "2026-12-01",
      }),
    ));
  });

  it("371-R2：生效起始日期必填并随草案以蛇形键提交", async () => {
    const calls: { url: string; method: string; body: Record<string, unknown> | null }[] = [];
    const ok = (data: unknown) => new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }),
      { status: 200, headers: { "content-type": "application/json" } });
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = (init?.method ?? "GET").toUpperCase();
      calls.push({ url, method, body: typeof init?.body === "string" ? JSON.parse(init.body) as Record<string, unknown> : null });
      if (method === "POST") return Promise.resolve(ok(null));
      if (url.includes("/overview")) return Promise.resolve(ok({ platform_defaults: [], pending_draft_count: 0, pending_drafts: [] }));
      return Promise.resolve(ok([]));
    }));
    const { AdminApi } = await import("../client/adminClient");
    render(<SettlementConfigPage api={new AdminApi("test-token")} user={{ id: "u1", username: "finance", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);

    await waitFor(() => expect(screen.queryByTestId("settlement-config-defaults-table")).not.toBeNull());
    await waitFor(() => expect(calls.some((c) => c.url.includes("/overview"))).toBe(true));
    fireEvent.click(screen.getByTestId("settlement-config-edit-commission_rate"));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-field-rateBp")).not.toBeNull());
    // 第十八批 DR 段 622-R4：生效起始日期可填今天。
    await waitFor(() => expect(screen.queryByTestId("settlement-config-field-effectiveFrom")?.closest("label")?.textContent ?? "")
      .toContain("生效起始日期（按营业日，可填今天，批准后还须等各店通告期满）"));
    fireEvent.change(screen.getByTestId("settlement-config-field-rateBp"), { target: { value: "2000" } });
    await waitFor(() => expect(screen.queryByTestId("settlement-config-field-minRateBp")).not.toBeNull());
    fireEvent.change(screen.getByTestId("settlement-config-field-minRateBp"), { target: { value: "0" } });
    fireEvent.change(screen.getByTestId("settlement-config-field-maxRateBp"), { target: { value: "3000" } });
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-guided-error")?.textContent ?? "").toContain("生效起始日期必填。"));
    expect(calls.some((c) => c.method === "POST")).toBe(false);

    fillEffectiveFrom("2026-12-01");
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    fireEvent.click(screen.getByTestId("settlement-config-submit"));
    await waitFor(() => expect(calls.some((c) => c.method === "POST" && c.url.endsWith("/settlement/config/commission-rate"))).toBe(true));
    expect(calls.find((c) => c.method === "POST" && c.url.endsWith("/settlement/config/commission-rate"))!.body)
      .toMatchObject({ rate_bp: 2000, min_rate_bp: 0, max_rate_bp: 3000, effective_from: "2026-12-01" });
    vi.unstubAllGlobals();
  });

  it("草案队列:commission_rate 草案可复核转正、可下线(商户特例回落默认)", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(vi.fn().mockResolvedValue(OVERVIEW_WITH_COMMISSION_DRAFT), post));
    fireEvent.click(await screen.findByTestId("settlement-config-activate-bcrc_d_1"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(
      "/api/v1/settlement/config/commission_rate/bcrc_d_1/activate"));

    vi.spyOn(window, "prompt").mockReturnValue("特例作废");
    fireEvent.click(screen.getByTestId("settlement-config-archive-bcrc_d_1"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(
      "/api/v1/settlement/config/commission_rate/bcrc_d_1/archive",
      expect.objectContaining({ archiveReason: "特例作废", idempotencyKey: expect.any(String) }),
    ));
  });

  it("差人转正被拒(SELF_ACTIVATION_FORBIDDEN)→ 友好中文提示", async () => {
    const err = new ApiError("当前账号无权进行此操作", {
      detail: { path: "x", status: 403, requestId: null, raw: "" },
      code: "FORBIDDEN",
      detailCode: "SELF_ACTIVATION_FORBIDDEN",
    });
    const post = vi.fn().mockRejectedValue(err);
    const { setGlobalError } = renderPage(makeApi(vi.fn().mockResolvedValue(OVERVIEW_WITH_DRAFTS), post));
    fireEvent.click(await screen.findByTestId("settlement-config-activate-tdmr_d_1"));
    await waitFor(() => expect(setGlobalError).toHaveBeenCalledWith(expect.stringContaining("另一位")));
  });
});

// 第十八批第 2 条（ENUM 第 52 行「按本张票的第二段参与家数查「参与家数档位表」……每一行的百分比合计必须等于 100%，合计不等于 100% 的配置
// 不得生效……档位表变更须提前向受影响的酒吧商户发出通告……通告期为业务参数，后台可配，出厂默认一个月，须同时配置上下限」；第一段名单与金额
// 同一套通告—生效—版本机制）：通票分账方案编辑器、版本列表与复核转正、通告期、「补配该家数档位行」待办。
const SCHEME = {
  noticePeriod: { periodValue: 1, periodUnit: "month", minValue: null, maxValue: null },
  versions: [
    {
      id: "tdsv_cur", projectId: null, status: "notified", state: "effective", draftedBy: "u3", approvedBy: "u4",
      notifiedAt: "2026-09-01T02:00:00Z", effectiveAt: "2026-10-01T00:00:00Z",
      tiers: [
        { participantCount: 1, rankNo: 1, shareBps: 10000, minBps: 9000, maxBps: 10000 },
        { participantCount: 3, rankNo: 1, shareBps: 4000, minBps: 3000, maxBps: 5000 },
        { participantCount: 3, rankNo: 2, shareBps: 3000, minBps: 2000, maxBps: 4000 },
        { participantCount: 3, rankNo: 3, shareBps: 3000, minBps: 2000, maxBps: 4000 },
      ],
      firstSegment: [],
    },
    {
      id: "tdsv_d1", projectId: null, status: "draft", state: "draft", draftedBy: "u2", approvedBy: null,
      notifiedAt: null, effectiveAt: null,
      tiers: [{ participantCount: 1, rankNo: 1, shareBps: 10000, minBps: 9000, maxBps: 10000 }],
      firstSegment: [{ merchantId: "m_bar_1", ruleType: "fixed", perGuestCent: null, fixedAmountCent: 1000 }],
    },
  ],
  missingRows: [{ projectId: null, participantCount: 11, units: 1, amountCent: 9000 }],
};

describe("SettlementConfigPage 通票分账方案（参与家数档位表＋第一段名单）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("按家数分行显示行合计，改一格使合计≠100% 后禁止保存；缺行暂挂待办可见", async () => {
    const get = vi.fn().mockImplementation(async (url: string) => (url.endsWith("/distribution-scheme") ? SCHEME : OVERVIEW_NO_DRAFT));
    renderPage(makeApi(get));
    await waitFor(() => expect(screen.queryByTestId("distribution-scheme-total-3")?.textContent ?? "").toContain("100%"));
    expect((screen.getByTestId("distribution-scheme-save") as HTMLButtonElement).disabled).toBe(false);

    fireEvent.change(screen.getByTestId("distribution-scheme-share-3-3"), { target: { value: "29" } });

    expect(screen.getByTestId("distribution-scheme-total-3").textContent).toContain("99%");
    expect((screen.getByTestId("distribution-scheme-save") as HTMLButtonElement).disabled).toBe(true);
    expect(screen.getByTestId("distribution-scheme-missing-rows").textContent).toContain("11 家");
    expect(screen.getByTestId("distribution-scheme-version-tdsv_d1").textContent).toContain("草案");
  });

  it("保存草案、复核转正与通告期请求体为蛇形键（tiers/first_segment/period_value…）", async () => {
    const calls: { url: string; method: string; body: Record<string, unknown> | null }[] = [];
    const ok = (data: unknown) => new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }),
      { status: 200, headers: { "content-type": "application/json" } });
    const snake = {
      notice_period: { period_value: 1, period_unit: "month", min_value: null, max_value: null },
      versions: SCHEME.versions.map((v) => ({
        id: v.id, project_id: v.projectId, status: v.status, state: v.state, drafted_by: v.draftedBy, approved_by: v.approvedBy,
        notified_at: v.notifiedAt, effective_at: v.effectiveAt,
        tiers: v.tiers.map((t) => ({ participant_count: t.participantCount, rank_no: t.rankNo, share_bps: t.shareBps,
          min_bps: t.minBps, max_bps: t.maxBps })),
        first_segment: v.firstSegment.map((f) => ({ merchant_id: f.merchantId, rule_type: f.ruleType,
          per_guest_cent: f.perGuestCent, fixed_amount_cent: f.fixedAmountCent })),
      })),
      missing_rows: [],
    };
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = (init?.method ?? "GET").toUpperCase();
      calls.push({ url, method, body: typeof init?.body === "string" ? JSON.parse(init.body) as Record<string, unknown> : null });
      if (method === "POST") return Promise.resolve(ok("tdsv_new"));
      if (url.endsWith("/distribution-scheme")) return Promise.resolve(ok(snake));
      if (url.includes("/overview")) return Promise.resolve(ok({ platform_defaults: [], pending_draft_count: 0, pending_drafts: [] }));
      return Promise.resolve(ok([]));
    }));
    const { AdminApi } = await import("../client/adminClient");
    render(<SettlementConfigPage api={new AdminApi("test-token")} user={{ id: "u1", username: "finance", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);

    await waitFor(() => expect(screen.queryByTestId("distribution-scheme-total-1")?.textContent ?? "").toContain("100%"));
    fireEvent.click(screen.getByTestId("distribution-scheme-add-first"));
    fireEvent.change(screen.getByTestId("distribution-scheme-first-merchant-0"), { target: { value: "m_bar_9" } });
    fireEvent.change(screen.getByTestId("distribution-scheme-first-amount-0"), { target: { value: "12.5" } });
    fireEvent.click(screen.getByTestId("distribution-scheme-save"));
    await waitFor(() => expect(calls.some((c) => c.method === "POST" && c.url.endsWith("/settlement/config/distribution-scheme"))).toBe(true));
    const draft = calls.find((c) => c.method === "POST" && c.url.endsWith("/settlement/config/distribution-scheme"))!.body!;
    expect(draft.tiers).toContainEqual({ participant_count: 3, rank_no: 1, share_bps: 4000, min_bps: 3000, max_bps: 5000 });
    expect(draft.first_segment).toEqual([{ merchant_id: "m_bar_9", fixed_amount_cent: 1250 }]);
    expect(typeof draft.idempotency_key).toBe("string");

    fireEvent.click(screen.getByTestId("distribution-scheme-activate-tdsv_d1"));
    await waitFor(() => expect(calls.some((c) => c.method === "POST" && c.url.endsWith("/distribution-scheme/tdsv_d1/activate"))).toBe(true));

    fireEvent.change(screen.getByTestId("distribution-scheme-notice-value"), { target: { value: "10" } });
    fireEvent.change(screen.getByTestId("distribution-scheme-notice-unit"), { target: { value: "day" } });
    fireEvent.change(screen.getByTestId("distribution-scheme-notice-min"), { target: { value: "7" } });
    fireEvent.change(screen.getByTestId("distribution-scheme-notice-max"), { target: { value: "30" } });
    fireEvent.change(screen.getByTestId("distribution-scheme-notice-effective-from"), { target: { value: "2026-12-01" } });
    fireEvent.click(screen.getByTestId("distribution-scheme-notice-save"));
    await waitFor(() => expect(calls.some((c) => c.method === "POST" && c.url.endsWith("/distribution-scheme/notice-period"))).toBe(true));
    expect(calls.find((c) => c.url.endsWith("/distribution-scheme/notice-period"))!.body)
      .toMatchObject({ period_value: 10, period_unit: "day", min_value: 7, max_value: 30, effective_from: "2026-12-01" });
  });
});

// 第 75 条（ENUM 第 52 行「第一段的固定金额或固定单价在配置生效之前，必须先按该票种……最低可能可分配池金额试算……试算不通过的配置无效、
// 不得生效……娱乐平台公司确需让第一段合计高于池金额的，须在配置生效前提交短期经营激励申请并经项目之上的平台权限审批……初始有效期不超过
// 后台配置的上限（业务参数，按项目可配，出厂默认三个月，须同时配置上下限）、到期重审」）。走真实 AdminApi（键名蛇形转换）的用例 stub fetch。
describe("SettlementConfigPage 短期经营激励（第 75 条）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });
  const ok = (data: unknown) => new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }),
    { status: 200, headers: { "content-type": "application/json" } });
  const snakeDraft = {
    notice_period: { period_value: 1, period_unit: "month", min_value: 1, max_value: 3 },
    versions: [{ id: "tdsv_d9", project_id: "p1", status: "draft", state: "draft", drafted_by: "u2", approved_by: null,
      notified_at: null, effective_at: null,
      tiers: [{ participant_count: 1, rank_no: 1, share_bps: 10000, min_bps: 9000, max_bps: 10000 }],
      first_segment: [{ merchant_id: "m_bar_1", rule_type: "fixed", per_guest_cent: null, fixed_amount_cent: 5000 }] }],
    missing_rows: [],
    incentive_applications: [],
  };

  it("「改」分配方式：短期经营激励有效期上限须同时填下限与上限，缺一不放行；齐全时 POST 蛇形体带上下限", async () => {
    const calls: { url: string; method: string; body: Record<string, unknown> | null }[] = [];
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = (init?.method ?? "GET").toUpperCase();
      calls.push({ url, method, body: typeof init?.body === "string" ? JSON.parse(init.body) as Record<string, unknown> : null });
      if (method === "POST") return Promise.resolve(ok(null));
      if (url.endsWith("/distribution-scheme")) return Promise.resolve(ok(snakeDraft));
      if (url.includes("/overview")) return Promise.resolve(ok({ platform_defaults: [], pending_draft_count: 0, pending_drafts: [] }));
      return Promise.resolve(ok([]));
    }));
    const { AdminApi } = await import("../client/adminClient");
    render(<SettlementConfigPage api={new AdminApi("test-token")} user={{ id: "u1", username: "finance", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);

    await waitFor(() => expect(screen.queryByTestId("settlement-config-edit-distribution_method")).not.toBeNull());
    fireEvent.click(screen.getByTestId("settlement-config-edit-distribution_method"));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-field-specialApprovalTermMinValue")).not.toBeNull());
    fireEvent.change(screen.getByTestId("settlement-config-field-specialApprovalTermValue"), { target: { value: "2" } });
    fireEvent.change(screen.getByTestId("settlement-config-field-specialApprovalTermMaxValue"), { target: { value: "6" } });
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    expect(screen.getByTestId("settlement-config-field-specialApprovalTermMinValue")).toBeTruthy(); // 缺下限：仍停在填写步
    expect(calls.some((c) => c.method === "POST")).toBe(false);

    fireEvent.change(screen.getByTestId("settlement-config-field-specialApprovalTermMinValue"), { target: { value: "1" } });
    fillEffectiveFrom();
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    fireEvent.click(screen.getByTestId("settlement-config-submit"));
    await waitFor(() => expect(calls.some((c) => c.method === "POST" && c.url.endsWith("/settlement/config/distribution-method"))).toBe(true));
    expect(calls.find((c) => c.url.endsWith("/settlement/config/distribution-method"))!.body).toMatchObject({
      special_approval_term_value: 2, special_approval_term_unit: "month",
      special_approval_term_min_value: 1, special_approval_term_max_value: 6, effective_from: "2026-12-01",
    });
  });

  it("转正报试算不通过后出现短期经营激励申请入口，提交 POST 体为蛇形 {idempotency_key, reason, term_value, term_unit}", async () => {
    const calls: { url: string; method: string; body: Record<string, unknown> | null }[] = [];
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = (init?.method ?? "GET").toUpperCase();
      calls.push({ url, method, body: typeof init?.body === "string" ? JSON.parse(init.body) as Record<string, unknown> : null });
      if (method === "POST" && url.endsWith("/activate")) {
        return Promise.resolve(new Response(JSON.stringify({ success: false, code: "STATE_CONFLICT", detail_code: "POOL_TRIAL_FAILED",
          message: "第一段试算不通过，配置不得生效：票种「试算通票」：最低实付价 75.00 元，最不利一份可分配池 44.73 元，第一段应分合计 50.00 元，超出 5.27 元" }),
        { status: 409, headers: { "content-type": "application/json" } }));
      }
      if (method === "POST") return Promise.resolve(ok({ id: "pia_1", status: "pending" }));
      if (url.endsWith("/distribution-scheme")) return Promise.resolve(ok(snakeDraft));
      if (url.includes("/overview")) return Promise.resolve(ok({ platform_defaults: [], pending_draft_count: 0, pending_drafts: [] }));
      return Promise.resolve(ok([]));
    }));
    const { AdminApi } = await import("../client/adminClient");
    render(<SettlementConfigPage api={new AdminApi("test-token")} user={{ id: "u1", username: "finance", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);

    await waitFor(() => expect(screen.queryByTestId("distribution-scheme-activate-tdsv_d9")).not.toBeNull());
    expect(screen.queryByTestId("distribution-scheme-incentive-tdsv_d9")).toBeNull();
    fireEvent.click(screen.getByTestId("distribution-scheme-activate-tdsv_d9"));
    await waitFor(() => expect(screen.queryByTestId("distribution-scheme-incentive-tdsv_d9")).not.toBeNull());
    expect(screen.getByTestId("distribution-scheme-error").textContent).toContain("超出 5.27 元");

    fireEvent.click(screen.getByTestId("distribution-scheme-incentive-tdsv_d9"));
    fireEvent.change(screen.getByTestId("distribution-scheme-incentive-reason"), { target: { value: "开业季保底" } });
    fireEvent.change(screen.getByTestId("distribution-scheme-incentive-term"), { target: { value: "2" } });
    fireEvent.click(screen.getByTestId("distribution-scheme-incentive-submit"));
    await waitFor(() => expect(calls.some((c) => c.method === "POST" && c.url.endsWith("/distribution-scheme/tdsv_d9/incentive-applications"))).toBe(true));
    const body = calls.find((c) => c.url.endsWith("/distribution-scheme/tdsv_d9/incentive-applications"))!.body!;
    expect(body).toMatchObject({ reason: "开业季保底", term_value: 2, term_unit: "month" });
    expect(typeof body.idempotency_key).toBe("string");
  });

  const SCHEME_WITH_APPLICATION = {
    noticePeriod: { periodValue: 1, periodUnit: "month", minValue: 1, maxValue: 3 },
    versions: [{ id: "tdsv_d9", projectId: "p1", status: "draft", state: "draft", draftedBy: "u2", approvedBy: null,
      notifiedAt: null, effectiveAt: null, tiers: [{ participantCount: 1, rankNo: 1, shareBps: 10000, minBps: 9000, maxBps: 10000 }],
      firstSegment: [] }],
    missingRows: [],
    incentiveApplications: [{ id: "pia_1", schemeVersionId: "tdsv_d9", kind: "initial", status: "pending", reason: "开业季保底",
      termValue: 2, termUnit: "month", maxExcessCent: 527,
      trialResult: [{ ticketTypeId: "tt1", ticketName: "试算通票", lowestPriceCent: 7500, lowestUnitPoolCent: 4473, firstSegmentCent: 5000, excessCent: 527 }],
      submittedBy: "u2", submittedAt: "2026-10-27T02:00:00Z", decidedBy: null, decidedAt: null, decisionNote: null, validFrom: null, validUntil: null }],
  };

  it("待审申请：没有审批权限的人看不到「批准」", async () => {
    const get = vi.fn().mockImplementation(async (url: string) => (url.endsWith("/distribution-scheme") ? SCHEME_WITH_APPLICATION : OVERVIEW_NO_DRAFT));
    render(<SettlementConfigPage api={makeApi(get)} user={{ id: "u1", username: "finance", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()}
      effectivePermissions={{ status: "ready", value: { grants: ["settlement.config.view", "settlement.config.manage"], denies: [], wildcard: false } }} />);

    await waitFor(() => expect(screen.queryByTestId("distribution-scheme-incentive-row-pia_1")).not.toBeNull());
    expect(screen.getByTestId("distribution-scheme-incentive-row-pia_1").textContent).toContain("超出 5.27 元");
    expect(screen.queryByTestId("distribution-scheme-incentive-approve-pia_1")).toBeNull();
    expect(screen.getByTestId("distribution-scheme-incentive-row-pia_1").textContent).toContain("待平台审批");
  });

  it("待审申请：有审批权限的平台负责人可批准，POST 批准端点带幂等键与意见", async () => {
    const get = vi.fn().mockImplementation(async (url: string) => (url.endsWith("/distribution-scheme") ? SCHEME_WITH_APPLICATION : OVERVIEW_NO_DRAFT));
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(get, post));

    await waitFor(() => expect(screen.queryByTestId("distribution-scheme-incentive-approve-pia_1")).not.toBeNull());
    fireEvent.change(screen.getByTestId("distribution-scheme-incentive-note-pia_1"), { target: { value: "同意" } });
    fireEvent.click(screen.getByTestId("distribution-scheme-incentive-approve-pia_1"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/config/incentive-applications/pia_1/approve",
      expect.objectContaining({ idempotencyKey: expect.any(String), note: "同意" })));
  });

  // 18C 核对后操作员裁决补充第 12、13 条：激励到期未重新获批，到期那天起新卖的票改按此前在用的方案；已到期的版本不再受理重审。
  it("激励到期的版本显示「激励到期，已改回此前方案」，不再给「提交重审」", async () => {
    const expired = {
      ...SCHEME_WITH_APPLICATION,
      versions: [{ id: "tdsv_e1", projectId: "p1", status: "notified", state: "incentive_expired", draftedBy: "u2", approvedBy: "u3",
        notifiedAt: "2026-06-01T02:00:00Z", effectiveAt: "2026-07-01T02:00:00Z",
        tiers: [{ participantCount: 1, rankNo: 1, shareBps: 10000, minBps: 9000, maxBps: 10000 }], firstSegment: [] }],
      incentiveApplications: [{ ...SCHEME_WITH_APPLICATION.incentiveApplications[0], id: "pia_e1", schemeVersionId: "tdsv_e1",
        status: "approved", decidedBy: "u3", decidedAt: "2026-06-01T01:00:00Z",
        validFrom: "2026-07-01T02:00:00Z", validUntil: "2026-10-01T02:00:00Z" }],
    };
    const get = vi.fn().mockImplementation(async (url: string) => (url.endsWith("/distribution-scheme") ? expired : OVERVIEW_NO_DRAFT));
    renderPage(makeApi(get));

    await waitFor(() => expect(screen.queryByTestId("distribution-scheme-version-tdsv_e1")?.textContent ?? "").toContain("激励到期，已改回此前方案"));
    expect(screen.queryByTestId("distribution-scheme-incentive-tdsv_e1")).toBeNull();
  });
});

// FS-021-R3（BSM L1673「三个付账日……各笔普通内部结算应付只在配置的付账日中选定」；BSM L1683「每一笔应付具体落在哪一个付账日，
// 由财务人员按其工作负荷统一制定规则，规则一经确定至少一年内不得变更」）：付账日与钱路指派。走真实 AdminApi（键名蛇形转换）。
describe("SettlementConfigPage 付账日与钱路指派", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("提交钱路指派规则请求体为蛇形 {route, statement_day, pay_slot, effective_from}；待审规则可审批；补偿应付与通票域间往来钱路可选", async () => {
    const calls: { url: string; method: string; body: Record<string, unknown> | null }[] = [];
    const ok = (data: unknown) => new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }),
      { status: 200, headers: { "content-type": "application/json" } });
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = (init?.method ?? "GET").toUpperCase();
      calls.push({ url, method, body: typeof init?.body === "string" ? JSON.parse(init.body) as Record<string, unknown> : null });
      if (method === "POST") return Promise.resolve(ok({ id: "ipdr-new", status: "pending" }));
      if (url.includes("/internal-pay-days/rules")) {
        return Promise.resolve(ok([{ id: "ipdr-1", kind: "route", route: "ticket_distribution", statement_day: 3, pay_slot: 3,
          effective_from: "2027-01-01", status: "pending", reason: "按工作负荷", submitted_by: "u2" }]));
      }
      if (url.includes("/overview")) return Promise.resolve(ok({ platform_defaults: [], pending_draft_count: 0, pending_drafts: [] }));
      return Promise.resolve(ok([]));
    }));
    const { AdminApi } = await import("../client/adminClient");
    render(<SettlementConfigPage api={new AdminApi("test-token")} user={{ id: "u1", username: "finance", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);

    await waitFor(() => expect(screen.queryByTestId("internal-pay-day-rule-ipdr-1")).not.toBeNull());
    const routeOptions = Array.from((screen.getByTestId("internal-pay-day-route") as HTMLSelectElement).options).map((o) => o.textContent);
    expect(routeOptions).toContain("补偿新增履约结算");
    for (const code of ["merchant_fee", "turnover_rent"]) {
      fireEvent.change(screen.getByTestId("internal-pay-day-route"), { target: { value: code } });
      fireEvent.change(screen.getByTestId("internal-pay-day-reason"), { target: { value: "商户按月结算" } });
      fireEvent.click(screen.getByTestId("internal-pay-day-submit"));
      expect(screen.getByTestId("internal-pay-day-error").textContent).toContain("项目");
      expect(screen.getByTestId("internal-pay-day-project")).toBeTruthy();
      expect(screen.getByTestId("internal-pay-day-statement-min")).toBeTruthy();
      expect(screen.getByTestId("internal-pay-day-statement-max")).toBeTruthy();
    }
    expect(calls.filter(c => c.method === "POST")).toHaveLength(0);
    expect(routeOptions).toEqual(expect.arrayContaining(["通票送酒", "内部价券结算", "派驻提成月结拨付", "酒吧报酬月结拨付"]));
    // 第十八批 AI 段 214-R1、214-R2：组合通票各域份额三个钱路须财务先定付账日规则才能过账（上线前配置前提），钱路可选。
    expect(routeOptions).toEqual(expect.arrayContaining(["通票域间份额", "通票指定店代付", "通票到期未核销归属"]));
    for (const route of ["pass_drink_settlement", "ticket_distribution_recovery"]) {
      fireEvent.change(screen.getByTestId("internal-pay-day-route"), { target: { value: route } });
      expect(screen.queryByTestId("internal-pay-day-statement-day")).toBeNull();
      expect(screen.getByTestId("internal-pay-day-form").textContent).toContain("与通票分账共用出账日");
      expect(screen.getByTestId("internal-pay-day-slot")).toBeTruthy();
    }
    fireEvent.change(screen.getByTestId("internal-pay-day-route"), { target: { value: "ticket_distribution" } });
    fireEvent.change(screen.getByTestId("internal-pay-day-statement-day"), { target: { value: "3" } });
    fireEvent.change(screen.getByTestId("internal-pay-day-slot"), { target: { value: "3" } });
    fireEvent.change(screen.getByTestId("internal-pay-day-effective-from"), { target: { value: "2027-06-01" } });
    fireEvent.change(screen.getByTestId("internal-pay-day-reason"), { target: { value: "按工作负荷统一制定" } });
    fireEvent.click(screen.getByTestId("internal-pay-day-submit"));
    await waitFor(() => expect(calls.some((c) => c.method === "POST" && c.url.endsWith("/internal-pay-days/rules"))).toBe(true));
    const body = calls.find((c) => c.method === "POST" && c.url.endsWith("/internal-pay-days/rules"))!.body!;
    expect(body).toMatchObject({ kind: "route", route: "ticket_distribution", statement_day: 3, pay_slot: 3,
      effective_from: "2027-06-01", reason: "按工作负荷统一制定" });
    expect(typeof body.idempotency_key).toBe("string");

    fireEvent.click(screen.getByTestId("internal-pay-day-approve-ipdr-1"));
    await waitFor(() => expect(calls.some((c) => c.method === "POST" && c.url.endsWith("/rules/ipdr-1/decision"))).toBe(true));
    expect(calls.find((c) => c.url.endsWith("/rules/ipdr-1/decision"))!.body).toMatchObject({ decision: "approve" });
    fireEvent.change(screen.getByTestId("internal-pay-day-route"), { target: { value: "pass_drink_settlement" } });
    await waitFor(() => expect(screen.getByTestId("internal-pay-day-submit")).not.toBeDisabled());
    fireEvent.click(screen.getByTestId("internal-pay-day-submit"));
    await waitFor(() => expect(calls.filter((c) => c.method === "POST" && c.url.endsWith("/internal-pay-days/rules"))).toHaveLength(2));
    const gift = calls.filter((c) => c.method === "POST" && c.url.endsWith("/internal-pay-days/rules"))[1]?.body;
    expect(gift).toMatchObject({ route: "pass_drink_settlement", pay_slot: 3 });
    expect(gift).not.toHaveProperty("statement_day");
  });

  // 第 889 条：员工换公司后两家公司之间的往来也按付账日规则付，钱路下拉可选。
  it("钱路指派规则下拉可选「原公司报酬往来」", async () => {
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL) => {
      const body = String(input).includes("/overview") ? { platform_defaults: [], pending_draft_count: 0, pending_drafts: [] } : [];
      return Promise.resolve(new Response(JSON.stringify({ success: true, code: "OK", message: "success", data: body }),
        { status: 200, headers: { "content-type": "application/json" } }));
    }));
    const { AdminApi } = await import("../client/adminClient");
    render(<SettlementConfigPage api={new AdminApi("test-token")} user={{ id: "u1", username: "finance", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);

    await waitFor(() => expect(Array.from((screen.getByTestId("internal-pay-day-route") as HTMLSelectElement).options).map((o) => o.textContent))
      .toContain("原公司报酬往来"));
  });

  // 第十八批 BR 段 357-R3（BSM:1673「游乐域内结算……付款落在三个付账日上」）：游乐域内结算钱路须财务先定付账日规则才能月度入账，钱路下拉可选。
  it("钱路指派规则下拉可选「游乐域内结算」", async () => {
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL) => {
      const body = String(input).includes("/overview") ? { platform_defaults: [], pending_draft_count: 0, pending_drafts: [] } : [];
      return Promise.resolve(new Response(JSON.stringify({ success: true, code: "OK", message: "success", data: body }),
        { status: 200, headers: { "content-type": "application/json" } }));
    }));
    const { AdminApi } = await import("../client/adminClient");
    render(<SettlementConfigPage api={new AdminApi("test-token")} user={{ id: "u1", username: "finance", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);

    await waitFor(() => expect(Array.from((screen.getByTestId("internal-pay-day-route") as HTMLSelectElement).options).map((o) => o.textContent))
      .toContain("游乐域内结算"));
  });
});

// 第十八批 CB 段第 398 条 398-R2（BSM:521「所有涉及钱的配置一律版本化：每次改动生成新版本，必须填写生效起始日期，并先存为草案、经高敏权限“转正”审批
// 通过后按指定日期生效，不即改即生效。」）：通告期与异议期改动落草案，须填生效起始日期；保存后草案出现在本页待复核队列。走真实 AdminApi（蛇形键）。
describe("SettlementConfigPage 通告期与异议期（第 398 条）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("398：通告期与异议期须填生效起始日期并以蛇形键提交", async () => {
    const calls: { url: string; method: string; body: Record<string, unknown> | null }[] = [];
    const drafts: { id: string; config_group: string; summary: string }[] = [];
    const ok = (data: unknown) => new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }),
      { status: 200, headers: { "content-type": "application/json" } });
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = (init?.method ?? "GET").toUpperCase();
      calls.push({ url, method, body: typeof init?.body === "string" ? JSON.parse(init.body) as Record<string, unknown> : null });
      if (url.endsWith("/distribution-scheme/notice-period")) {
        drafts.push({ id: "tdnp_d_1", config_group: "distribution_notice_period", summary: "通告期 2 个月（下限 1，上限 3） 生效起=2026-12-01" });
        return Promise.resolve(ok({ period_value: 1, period_unit: "month", min_value: null, max_value: null }));
      }
      if (url.endsWith("/internal-pay-days/objection-period")) {
        drafts.push({ id: "sopp_d_1", config_group: "objection_period", summary: "project=prj_1 异议期 12 个工作日（下限 5，上限 15） 生效起=2026-12-01" });
        return Promise.resolve(ok({ project_id: "__global__", working_days: 10, min_days: null, max_days: null }));
      }
      if (url.endsWith("/distribution-scheme")) {
        return Promise.resolve(ok({ notice_period: { period_value: 1, period_unit: "month", min_value: null, max_value: null },
          versions: [], missing_rows: [] }));
      }
      if (url.includes("/overview")) {
        return Promise.resolve(ok({ platform_defaults: [], pending_draft_count: drafts.length, pending_drafts: [...drafts] }));
      }
      return Promise.resolve(ok([]));
    }));
    const { AdminApi } = await import("../client/adminClient");
    render(<SettlementConfigPage api={new AdminApi("test-token")} user={{ id: "u1", username: "finance", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);

    await waitFor(() => expect(screen.getByTestId("distribution-scheme-notice-effective-from")).toBeInTheDocument());
    await waitFor(() => expect((screen.getByTestId("distribution-scheme-notice-value") as HTMLInputElement).value).toBe("1"));

    fireEvent.change(screen.getByTestId("distribution-scheme-notice-value"), { target: { value: "2" } });
    fireEvent.change(screen.getByTestId("distribution-scheme-notice-min"), { target: { value: "1" } });
    fireEvent.change(screen.getByTestId("distribution-scheme-notice-max"), { target: { value: "3" } });
    fireEvent.click(screen.getByTestId("distribution-scheme-notice-save"));
    await waitFor(() => expect(screen.getByTestId("distribution-scheme-error").textContent).toContain("生效起始日期必填。"));
    expect(calls.some((c) => c.method === "POST" && c.url.endsWith("/distribution-scheme/notice-period"))).toBe(false);

    fireEvent.change(screen.getByTestId("distribution-scheme-notice-effective-from"), { target: { value: "2026-12-01" } });
    fireEvent.click(screen.getByTestId("distribution-scheme-notice-save"));
    await waitFor(() => expect(screen.getByTestId("settlement-config-draft-tdnp_d_1").textContent).toContain("通票分账通告期"));
    expect(calls.find((c) => c.method === "POST" && c.url.endsWith("/distribution-scheme/notice-period"))!.body)
      .toMatchObject({ period_value: 2, period_unit: "month", min_value: 1, max_value: 3, effective_from: "2026-12-01" });

    await waitFor(() => expect(screen.getByTestId("internal-pay-day-objection-project")).toBeInTheDocument());
    fireEvent.change(screen.getByTestId("internal-pay-day-objection-project"), { target: { value: "prj_1" } });
    fireEvent.change(screen.getByTestId("internal-pay-day-objection-days"), { target: { value: "12" } });
    fireEvent.change(screen.getByTestId("internal-pay-day-objection-min"), { target: { value: "5" } });
    fireEvent.change(screen.getByTestId("internal-pay-day-objection-max"), { target: { value: "15" } });
    fireEvent.click(screen.getByTestId("internal-pay-day-objection-save"));
    await waitFor(() => expect(screen.getByTestId("internal-pay-day-error").textContent).toContain("生效起始日期必填。"));
    expect(calls.some((c) => c.method === "POST" && c.url.endsWith("/internal-pay-days/objection-period"))).toBe(false);

    fireEvent.change(screen.getByTestId("internal-pay-day-objection-effective-from"), { target: { value: "2026-12-01" } });
    fireEvent.click(screen.getByTestId("internal-pay-day-objection-save"));
    await waitFor(() => expect(screen.getByTestId("settlement-config-draft-sopp_d_1").textContent).toContain("非积分商户账单异议期"));
    expect(calls.find((c) => c.method === "POST" && c.url.endsWith("/internal-pay-days/objection-period"))!.body)
      .toMatchObject({ project_id: "prj_1", working_days: 12, min_days: 5, max_days: 15, effective_from: "2026-12-01" });
  });
});

// 第十八批第 24 条（ENUM:164「与后台配置的固定金额阈值比较（安全阈值，全平台统一可配，调整须最高权限审批并留痕，出厂默认 5000 元，
// 须同时配置上下限），大于或等于阈值即高价值」）：高价值判定页签。走真实 AdminApi（键名蛇形转换）的用例 stub fetch。
describe("SettlementConfigPage 高价值判定阈值（第十八批第 24 条）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });
  const ok = (data: unknown) => new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }),
    { status: 200, headers: { "content-type": "application/json" } });
  const HVT_DEFAULT = { group: "高价值判定", key: "high_value_threshold_cent",
    label: "高价值判定阈值(最近一次实际到货价大于或等于此值即高价值·分)", value: "500000" };

  async function renderReal(calls: { url: string; method: string; body: Record<string, unknown> | null }[]) {
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = (init?.method ?? "GET").toUpperCase();
      calls.push({ url, method, body: typeof init?.body === "string" ? JSON.parse(init.body) as Record<string, unknown> : null });
      if (method === "POST") return Promise.resolve(ok(null));
      if (url.includes("/overview")) return Promise.resolve(ok({ platform_defaults: [HVT_DEFAULT], pending_draft_count: 0, pending_drafts: [] }));
      return Promise.resolve(ok([]));
    }));
    const { AdminApi } = await import("../client/adminClient");
    render(<SettlementConfigPage api={new AdminApi("test-token")} user={{ id: "u1", username: "finance", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
  }

  function fill(value: string, min: string, max: string, reason: string) {
    fireEvent.change(screen.getByTestId("settlement-config-field-highValueThresholdYuan"), { target: { value } });
    fireEvent.change(screen.getByTestId("settlement-config-field-highValueThresholdMinYuan"), { target: { value: min } });
    fireEvent.change(screen.getByTestId("settlement-config-field-highValueThresholdMaxYuan"), { target: { value: max } });
    fireEvent.change(screen.getByTestId("settlement-config-field-reason"), { target: { value: reason } });
  }

  it("阈值、下限、上限与理由提交最高权限审批：POST 蛇形体为分值、不带项目与商户", async () => {
    const calls: { url: string; method: string; body: Record<string, unknown> | null }[] = [];
    await renderReal(calls);
    await waitFor(() => expect(screen.queryByTestId("settlement-config-edit-high_value_threshold")).not.toBeNull());
    expect(screen.getByTestId("settlement-config-current-high_value_threshold").textContent).toContain("500000");

    fireEvent.click(screen.getByTestId("settlement-config-edit-high_value_threshold"));
    fill("6000", "1000", "20000", "进口酒到货价普遍上涨");
    fillEffectiveFrom();
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    expect(screen.getByTestId("settlement-config-submit").textContent).toContain("提交最高权限审批");
    expect(document.body.textContent).toContain("最高权限审批批准后按生效起始日期生效");
    fireEvent.click(screen.getByTestId("settlement-config-submit"));

    await waitFor(() => expect(calls.some((c) => c.method === "POST" && c.url.endsWith("/settlement/config/high-value-threshold"))).toBe(true));
    const body = calls.find((c) => c.method === "POST" && c.url.endsWith("/settlement/config/high-value-threshold"))!.body!;
    expect(body).toMatchObject({ high_value_threshold_cent: 600000, high_value_threshold_min_cent: 100000,
      high_value_threshold_max_cent: 2000000, reason: "进口酒到货价普遍上涨", effective_from: "2026-12-01" });
    expect(typeof body.idempotency_key).toBe("string");
    expect(body).not.toHaveProperty("project_id");
    expect(body).not.toHaveProperty("merchant_id");
  });

  // 第十八批 CB 段第 394 条 394-R2（ENUM:164「调整须最高权限审批并留痕」；BSM:576「持授权 U 盘密钥的最高权限本人发起的操作，不需要经过任何审批。」）。
  it("394-R2：最高权限本人提交高价值判定阈值，确认页写明提交即批准", async () => {
    const calls: { url: string; method: string; body: Record<string, unknown> | null }[] = [];
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = (init?.method ?? "GET").toUpperCase();
      calls.push({ url, method, body: typeof init?.body === "string" ? JSON.parse(init.body) as Record<string, unknown> : null });
      if (method === "POST") return Promise.resolve(ok(null));
      if (url.includes("/overview")) return Promise.resolve(ok({ platform_defaults: [HVT_DEFAULT], pending_draft_count: 0, pending_drafts: [] }));
      return Promise.resolve(ok([]));
    }));
    const { AdminApi } = await import("../client/adminClient");
    render(<SettlementConfigPage api={new AdminApi("test-token")}
      user={{ id: "usr_master_authority", username: "master-authority", accountType: "master_authority" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);

    await waitFor(() => expect(screen.getByTestId("settlement-config-current-high_value_threshold").textContent).toContain("500000"));
    fireEvent.click(screen.getByTestId("settlement-config-edit-high_value_threshold"));
    fill("6000", "1000", "20000", "最高权限本人调整");
    fillEffectiveFrom();
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    await waitFor(() => expect(screen.getByText("最高权限本人提交即批准，按生效起始日期生效")).toBeInTheDocument());
    expect(screen.getByTestId("settlement-config-submit").textContent).toContain("提交（最高权限本人提交即批准）");
    fireEvent.click(screen.getByTestId("settlement-config-submit"));

    await waitFor(() => expect(calls.some((c) => c.method === "POST" && c.url.endsWith("/settlement/config/high-value-threshold"))).toBe(true));
    expect(calls.find((c) => c.method === "POST" && c.url.endsWith("/settlement/config/high-value-threshold"))!.body)
      .toMatchObject({ high_value_threshold_cent: 600000, reason: "最高权限本人调整", effective_from: "2026-12-01" });
  });

  it("下限大于阈值时停在填写步、不发请求", async () => {
    const calls: { url: string; method: string; body: Record<string, unknown> | null }[] = [];
    await renderReal(calls);
    await waitFor(() => expect(screen.queryByTestId("settlement-config-edit-high_value_threshold")).not.toBeNull());

    fireEvent.click(screen.getByTestId("settlement-config-edit-high_value_threshold"));
    fill("6000", "7000", "20000", "调整");
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));

    expect(screen.getByTestId("settlement-config-field-highValueThresholdMinYuan")).toBeTruthy();
    expect(screen.getByTestId("settlement-config-guided-error").textContent).toContain("下限 ≤ 阈值 ≤ 上限");
    expect(calls.some((c) => c.method === "POST")).toBe(false);
  });

  it("草案队列里的高价值判定阈值草案不给「复核转正」「下线」，显示最高权限审批中", async () => {
    renderPage(makeApi(vi.fn().mockResolvedValue({
      platformDefaults: DEFAULTS,
      pendingDraftCount: 1,
      pendingDrafts: [{ id: "hvt_d_1", configGroup: "high_value_threshold", summary: "高价值判定阈值(最近一次实际到货价) 600000 分，上下限 100000～2000000 分" }],
    })));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-top-authority-hvt_d_1")?.textContent ?? "").toContain("最高权限审批中"));
    expect(screen.getByTestId("settlement-config-draft-hvt_d_1").textContent).toContain("高价值判定阈值(最近一次实际到货价)");
    expect(screen.queryByTestId("settlement-config-activate-hvt_d_1")).toBeNull();
    expect(screen.queryByTestId("settlement-config-archive-hvt_d_1")).toBeNull();
  });
});

describe("SettlementConfigPage 生效时机与最早可选日（第十八批 DR 段第 622 条）", () => {
  // 第十八批 DR 段第 622 条 622-R5（规矩 36「事先知道必被拒的先变灰」、规矩 19；2026-12-15 18DR 控制席判定第 6、8 点）：草案队列按后端给的
  // 生效时机写明已过、今天、以后；已过的复核转正置灰并写明起草人「姓名（账号）」，高价值阈值已过写「批准后不生效，须重报」。
  it("622-R5：草案队列按生效时机标注，已过的复核转正置灰并写明起草人", async () => {
    const post = vi.fn().mockImplementation(() => new Promise(() => undefined));
    const get = vi.fn().mockImplementation((url: string) => Promise.resolve(url.startsWith(POOL_URL) ? [] : {
      platformDefaults: DEFAULTS,
      pendingDraftCount: 4,
      pendingDrafts: [
        { id: "bcrc_d_9", configGroup: "commission_rate", summary: "project=proj_9 商户=m1 角色=sales 提成 2000bps",
          effectiveFrom: "2026-12-14", effectiveTiming: "passed", draftedBy: "usr_fin_1", draftedByName: "张三" },
        { id: "cfc_d_7", configGroup: "channel_fee", summary: "支付通路费 微信 0.6%", effectiveFrom: "2026-12-15", effectiveTiming: "today",
          draftedBy: null, draftedByName: null },
        { id: "tddm_d_3", configGroup: "distribution_method", summary: "project=proj_9 分配方式", effectiveFrom: "2026-12-20", effectiveTiming: "future",
          draftedBy: null, draftedByName: null },
        { id: "hvt_d_2", configGroup: "high_value_threshold", summary: "高价值判定阈值(最近一次实际到货价) 600000 分",
          effectiveFrom: "2026-12-14", effectiveTiming: "passed", draftedBy: "usr_fin_2", draftedByName: "李四" },
      ],
    }));
    renderPage(makeApi(get, post));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-draft-timing-bcrc_d_9")?.textContent ?? "")
      .toContain("生效起始日期已过，须起草人改期后重新提交"));
    expect(screen.getByTestId("settlement-config-draft-timing-bcrc_d_9").textContent).toContain("（起草人 张三（usr_fin_1））");
    const passed = screen.getByTestId("settlement-config-activate-bcrc_d_9");
    expect(passed.hasAttribute("disabled")).toBe(true);
    expect(passed.getAttribute("title")).toBe("生效起始日期已过，须起草人改期后重新提交");
    expect(screen.getByTestId("settlement-config-draft-timing-cfc_d_7").textContent).toBe("生效日为今天，批准即生效");
    expect(screen.getByTestId("settlement-config-draft-timing-tddm_d_3").textContent).toBe("批准后待生效，2026年12月20日起生效");
    expect(screen.getByTestId("settlement-config-draft-timing-hvt_d_2").textContent).toBe("生效起始日期已过，批准后不生效，须重报");

    const today = screen.getByTestId("settlement-config-activate-cfc_d_7");
    expect(today.hasAttribute("disabled")).toBe(false);
    fireEvent.click(today);
    await waitFor(() => expect(screen.getByTestId("settlement-config-activate-cfc_d_7").hasAttribute("disabled")).toBe(true));
    expect(screen.getByTestId("settlement-config-activate-cfc_d_7").getAttribute("title") ?? "").not.toContain("生效起始日期已过");
  });

  // 第十八批 DR 段第 622 条 622-R7（JDR-11 日期框最早今天）：日期框最早可选该范围当前营业日，由后端读口按保存口同一范围给。
  it("622-R7：涉钱配置的生效起始日期框最早可选该范围当前营业日", async () => {
    const get = vi.fn().mockImplementation((url: string) => Promise.resolve(url.startsWith("/api/v1/settlement/config/business-date")
      ? { businessDate: "2026-12-15" } : OVERVIEW_NO_DRAFT));
    renderPage(makeApi(get));
    fireEvent.click(await screen.findByTestId("settlement-config-edit-commission_rate"));
    fireEvent.change(screen.getByTestId("settlement-config-field-projectId"), { target: { value: "proj_9" } });
    fireEvent.change(screen.getByTestId("settlement-config-field-merchantId"), { target: { value: "m1" } });
    await waitFor(() => expect(get).toHaveBeenCalledWith("/api/v1/settlement/config/business-date?project_id=proj_9&merchant_id=m1"));
    await waitFor(() => expect(screen.getByTestId("settlement-config-field-effectiveFrom").getAttribute("min") ?? "").toBe("2026-12-15"));

    fireEvent.click(screen.getByTestId("settlement-config-guided-cancel"));
    get.mockClear();
    fireEvent.click(await screen.findByTestId("settlement-config-edit-combo_discount"));
    await waitFor(() => expect(get).toHaveBeenCalledWith("/api/v1/settlement/config/business-date"));
    expect(get.mock.calls.some(([u]) => String(u).includes("business-date?"))).toBe(false);
  });

  it("钱路指派以平台营业日为最早日期，过期只能驳回，当日允许批准", async () => {
    const get = vi.fn().mockImplementation((url: string) => Promise.resolve(
      url === "/api/v1/settlement/config/business-date" ? { businessDate: "2026-12-15" }
        : url.endsWith("/internal-pay-days/rules") ? [
          { id: "past", kind: "route", route: "ticket_distribution", effectiveFrom: "2026-12-14", status: "pending" },
          { id: "today", kind: "route", route: "ticket_distribution", effectiveFrom: "2026-12-15", status: "pending" },
          { id: "generic", kind: "pay_days", effectiveFrom: "2026-12-14", status: "pending" },
        ] : url.endsWith("/rules") ? [] : OVERVIEW_NO_DRAFT));
    renderPage(makeApi(get));
    await waitFor(() => expect(screen.getByTestId("internal-pay-day-effective-from").getAttribute("min")).toBe("2026-12-15"));
    expect(screen.getByTestId("internal-pay-day-rule-past").textContent).toContain("生效起始日已过");
    expect(screen.queryByText(/规则一年内不得变更/)).toBeNull();
    expect((screen.getByTestId("internal-pay-day-approve-past") as HTMLButtonElement).disabled).toBe(true);
    expect((screen.getByTestId("internal-pay-day-reject-past") as HTMLButtonElement).disabled).toBe(false);
    expect((screen.getByTestId("internal-pay-day-approve-today") as HTMLButtonElement).disabled).toBe(false);
    expect((screen.getByTestId("internal-pay-day-approve-generic") as HTMLButtonElement).disabled).toBe(false);
  });

  // 2026-12-15 18DR 控制席判定第 3 点：通票分账通告期（全平台一行，取平台默认营业日）与非积分商户账单异议期（按所填项目）的日期框同样设最早可选日。
  it("622-R7：通告期与异议期的生效起始日期框最早可选该范围当前营业日", async () => {
    const get = vi.fn().mockImplementation((url: string) => Promise.resolve(
      url === "/api/v1/settlement/config/business-date" ? { businessDate: "2026-12-15" }
        : url === "/api/v1/settlement/config/business-date?project_id=prj_1" ? { businessDate: "2026-12-16" }
          : url.endsWith("/distribution-scheme") ? { noticePeriod: { periodValue: 1, periodUnit: "month", minValue: null, maxValue: null }, versions: [], missingRows: [] }
            : url.endsWith("/rules") ? [] : OVERVIEW_NO_DRAFT));
    renderPage(makeApi(get));
    await waitFor(() => expect(screen.queryByTestId("distribution-scheme-notice-effective-from")?.getAttribute("min") ?? "").toBe("2026-12-15"));
    await waitFor(() => expect(screen.queryByTestId("internal-pay-day-objection-project")).not.toBeNull());
    fireEvent.change(screen.getByTestId("internal-pay-day-objection-project"), { target: { value: "prj_1" } });
    await waitFor(() => expect(screen.getByTestId("internal-pay-day-objection-effective-from").getAttribute("min") ?? "").toBe("2026-12-16"));
  });
});

// 第十八批 DP 段第 512 条 512-R4（规矩 62「方案生效后改配置会让通票第一段超池：照追溯激励开审批——……会超池时可提申请，填理由、列出哪些票每份超多少，
// 有平台审批权限的人批了才生效……批准的超出额记下来，之后的改动不得再超过它」；规矩 48 送审没批的能撤回；2026-12-10 18DP 控制席判定第 1、4、6 点）：
// 保存草案响应带超池明细当场提示并给「提交超池审批申请」；复核转正、下线被 409 PASS_POOL_OVERFLOW 拦下时给入口；已有申请写状态与提交人。
const POOL_URL = "/api/v1/settlement/config/pool-overflow-applications";
const POOL_DRAFTS = {
  platformDefaults: DEFAULTS,
  pendingDraftCount: 2,
  pendingDrafts: [
    { id: "cfc_d_1", configGroup: "channel_fee", summary: "销售渠道费 美团 8%" },
    { id: "pgc_d_1", configGroup: "pass_gift_cost", summary: "赠送权益预估成本 夜场通票 按件计" },
  ],
};
const OVERFLOW_409 = "按这个改动，以下通票第一段应分合计会超过最不利一张票的可分配池：夜场通票（一号综合体，第一段 1,600.00 元，池 1,500.00 元，"
  + "每份超出 100.00 元，已批超出 0.00 元，自 2026 年 12 月 1 日起）；日场通票（一号综合体，第一段 1,200.00 元，池 1,180.00 元，每份超出 20.00 元，"
  + "已批超出 0.00 元，自 2026 年 12 月 1 日起）。须先提交超池审批申请，经平台审批后才能生效（超出部分由娱乐平台公司承担）";
function overflowError(message = OVERFLOW_409): ApiError {
  return new ApiError(`操作冲突：${message}`, { detail: { path: "x", status: 409, requestId: null, raw: "" }, code: "CONFLICT", detailCode: "PASS_POOL_OVERFLOW" });
}
/** 超池审批申请查询回 applications，其余读取回带两条草案的概览。 */
function poolGet(applications: unknown[] = []) {
  return vi.fn().mockImplementation((url: string) => Promise.resolve(url.startsWith(POOL_URL) ? applications : POOL_DRAFTS));
}
/** 生效那一步的 409 文案（同后端 PassPoolFloorGuard.overflowText）：逐票 [票名, 每份超出, 已批超出, 自某日]，金额写元。 */
function overflow409(...tickets: Array<[string, string, string, string]>) {
  return `按这个改动，以下通票第一段应分合计会超过最不利一张票的可分配池：${tickets.map(([name, excess, approved, from]) => `${name}（一号综合体，`
    + `第一段 1,600.00 元，池 1,500.00 元，每份超出 ${excess} 元，已批超出 ${approved} 元，自 ${from}起）`).join("；")}。`
    + "须先提交超池审批申请，经平台审批后才能生效（超出部分由娱乐平台公司承担）";
}
function rejectOn(suffix: string, message = OVERFLOW_409) {
  return vi.fn().mockImplementation((url: string) => (url.endsWith(suffix) ? Promise.reject(overflowError(message)) : Promise.resolve({ id: "ppo_new" })));
}
function poolLine(ticketName: string, fromDate: string, excessCent = 10000) {
  return { ticketTypeId: `tt_${ticketName}`, ticketName, projectId: "prj_1", projectName: "一号综合体", schemeVersionId: "sv_1", lowestPriceCent: 20000,
    firstSegmentCent: 150000 + excessCent, poolCent: 150000, excessCent, approvedExcessCent: 0, fromDate };
}
const MASTER_USER: AdminPageProps["user"] = { id: "usr_master_authority", username: "master-authority", accountType: "master_authority" };
/** 已批申请里的一行（票种、综合体的编号与名称同 poolLine 与 409 文案）。 */
function approvedLine(ticketName: string, excessCent: number) {
  return poolLine(ticketName, "2026-12-01", excessCent);
}
/** 结算配置中心起草一条微信支付通路费草案并保存。 */
async function saveRouteFee() {
  await waitFor(() => expect(screen.queryByTestId("settlement-config-edit-channel_fee")).not.toBeNull());
  fireEvent.click(screen.getByTestId("settlement-config-edit-channel_fee"));
  await waitFor(() => expect(screen.queryByTestId("settlement-config-field-feeLayer")).not.toBeNull());
  fireEvent.change(screen.getByTestId("settlement-config-field-feeLayer"), { target: { value: "route" } });
  fireEvent.change(screen.getByTestId("settlement-config-field-channel"), { target: { value: "wechat" } });
  fireEvent.change(screen.getByTestId("settlement-config-field-feeBps"), { target: { value: "60" } });
  fillFeeBounds();
  fillEffectiveFrom();
  fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
  fireEvent.click(screen.getByTestId("settlement-config-submit"));
}

describe("SettlementConfigPage 超池审批申请（第 512 条 512-R4）", () => {
  it("复核转正被 PASS_POOL_OVERFLOW 拦下：当场出「提交超池审批申请」，理由为空不能提交；提交体带改动类型、草案编号与理由", async () => {
    const post = rejectOn("/activate");
    renderPage(makeApi(poolGet(), post));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-activate-cfc_d_1")).not.toBeNull());
    fireEvent.click(screen.getByTestId("settlement-config-activate-cfc_d_1"));
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-apply-submit")).not.toBeNull());
    expect((screen.getByTestId("pool-overflow-apply-submit") as HTMLButtonElement).disabled).toBe(true);
    fireEvent.change(screen.getByTestId("pool-overflow-apply-reason"), { target: { value: "美团大促让利到年底" } });
    expect((screen.getByTestId("pool-overflow-apply-submit") as HTMLButtonElement).disabled).toBe(false);
    fireEvent.click(screen.getByTestId("pool-overflow-apply-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(POOL_URL, { changeType: "channel_fee", changeId: "cfc_d_1", reason: "美团大促让利到年底" }));
  });

  it("下线赠送权益预估成本被拦：申请的改动类型为 pass_gift_cost_archive", async () => {
    const post = rejectOn("/archive");
    renderPage(makeApi(poolGet(), post));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-archive-pgc_d_1")).not.toBeNull());
    vi.spyOn(window, "prompt").mockReturnValue("回落全平台默认");
    fireEvent.click(screen.getByTestId("settlement-config-archive-pgc_d_1"));
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-apply-submit")).not.toBeNull());
    fireEvent.change(screen.getByTestId("pool-overflow-apply-reason"), { target: { value: "回落全平台默认" } });
    fireEvent.click(screen.getByTestId("pool-overflow-apply-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(POOL_URL, { changeType: "pass_gift_cost_archive", changeId: "pgc_d_1", reason: "回落全平台默认" }));
  });

  it("这笔改动已有本人提交的待审申请：草案行写「超池待审批」与提交人；被拦后写「待平台审批」、可撤回，不再出提交框", async () => {
    const pending = { id: "ppo_1", changeType: "channel_fee", changeId: "cfc_d_1", status: "pending", maxExcessCent: 10000, reason: "美团大促让利",
      submittedBy: "u1", submittedByName: "张三", initiatedBy: "u1", initiatedByName: "张三" };
    const post = rejectOn("/activate");
    renderPage(makeApi(poolGet([pending]), post));
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-status-cfc_d_1")?.textContent).toBe("超池待审批（提交人 张三（u1））"));
    expect(screen.queryByTestId("pool-overflow-status-pgc_d_1")).toBeNull();
    fireEvent.click(screen.getByTestId("settlement-config-activate-cfc_d_1"));
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-pending")?.textContent).toContain("已提交超池审批申请，待平台审批（提交人 张三（u1））"));
    expect(screen.queryByTestId("pool-overflow-apply-submit")).toBeNull();
    fireEvent.click(screen.getByTestId("pool-overflow-withdraw"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(`${POOL_URL}/ppo_1/withdraw`, {}));
  });

  it("已批准的申请、转正仍被拦：照 409 文案逐票写已批超出与本次每份超出、须再申请并出提交框", async () => {
    const approved = { id: "ppo_1", changeType: "channel_fee", changeId: "cfc_d_1", status: "approved", maxExcessCent: 5000, reason: "美团大促让利",
      submittedBy: "u2", submittedByName: "李四", initiatedBy: "u2", initiatedByName: "李四",
      lines: [approvedLine("夜场通票", 5000), approvedLine("日场通票", 2000)] };
    renderPage(makeApi(poolGet([approved]), rejectOn("/activate", overflow409(["夜场通票", "100.00", "50.00", "2026 年 12 月 1 日"]))));
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-status-cfc_d_1")?.textContent).toBe("超池审批已批准，待重新转正或批准（提交人 李四（u2））"));
    fireEvent.click(screen.getByTestId("settlement-config-activate-cfc_d_1"));
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-reapply")?.textContent)
      .toBe("夜场通票（一号综合体）已批超出 50.00 元，本次每份超出 100.00 元，须再申请"));
    expect(screen.queryByTestId("pool-overflow-apply-submit")).not.toBeNull();
    expect(screen.queryByTestId("pool-overflow-approved")).toBeNull();
  });

  // R1 修复（意见 3、6；控制席判定第 4 点；规矩 62「批准的超出额记下来，之后的改动不得再超过它」）：批准额逐票封顶，低额票再超（低于申请里最大的那张）
  // 也出提交框，逐票写该票的已批与本次超出（取后端给的数）。修前按全票最大值比：两条「须再申请」断言即红。
  it("被拦处两票不同额、批准后只有低额票再超：写该票的已批与本次超出、须再申请并出提交框", async () => {
    const approved = { id: "ppo_1", changeType: "channel_fee", changeId: "cfc_d_1", status: "approved", maxExcessCent: 20000, reason: "美团大促让利",
      submittedBy: "u2", submittedByName: "李四", initiatedBy: "u2", initiatedByName: "李四",
      lines: [approvedLine("夜场通票", 20000), approvedLine("日场通票", 1000)] };
    renderPage(makeApi(poolGet([approved]), rejectOn("/activate", overflow409(["日场通票", "20.00", "10.00", "2026 年 12 月 1 日"]))));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-activate-cfc_d_1")).not.toBeNull());
    fireEvent.click(screen.getByTestId("settlement-config-activate-cfc_d_1"));
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-reapply")?.textContent)
      .toBe("日场通票（一号综合体）已批超出 10.00 元，本次每份超出 20.00 元，须再申请"));
    expect(screen.queryByTestId("pool-overflow-apply-submit")).not.toBeNull();
    expect(screen.queryByTestId("pool-overflow-approved")).toBeNull();
  });

  it("保存处两票不同额、批准后只有低额票再超：明细只列这张票，写它自带的已批与本次超出、须再申请并出提交框", async () => {
    const approved = { id: "ppo_7", changeType: "channel_fee", changeId: "cfc_d_9", status: "approved", maxExcessCent: 10000, reason: "通路费上调",
      submittedBy: "u2", submittedByName: "李四", initiatedBy: "u1", initiatedByName: "张三",
      lines: [approvedLine("一号票", 10000), approvedLine("五号票", 1000)] };
    const post = vi.fn().mockImplementation((url: string) => Promise.resolve(url.endsWith("/channel-fee")
      ? { draftId: "cfc_d_9", poolOverflow: [{ ...poolLine("五号票", "2026-12-02", 2000), approvedExcessCent: 1000 }] } : { id: "ppo_new" }));
    renderPage(makeApi(poolGet([approved]), post));
    await saveRouteFee();
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-reapply")?.textContent)
      .toBe("五号票（一号综合体）已批超出 10.00 元，本次每份超出 20.00 元，须再申请"));
    expect(screen.queryByTestId("pool-overflow-apply-submit")).not.toBeNull();
  });

  // R1 修复第二轮（独立核实：意见 3、6 同根漏）：批准额按「方案版本×票种×综合体」逐票封顶（PassPoolTrialService.approvedCapCent；JDP2-18 换了一版
  // 方案生效，原批准数不再适用），409 与保存明细列出的票都已超过各自的批准数。修前按票名或编号拿已批申请里别的版本的行比，落进「请重新操作一次」：两条断言即红。
  it("被拦处：已批申请里这张票只有旧版本的行，这次 409 是新版本（已批超出 0）、每份超出同额：仍写须再申请并出提交框", async () => {
    const approved = { id: "ppo_1", changeType: "channel_fee", changeId: "cfc_d_1", status: "approved", maxExcessCent: 10000, reason: "美团大促让利",
      submittedBy: "u2", submittedByName: "李四", initiatedBy: "u2", initiatedByName: "李四", lines: [approvedLine("夜场通票", 10000)] };
    renderPage(makeApi(poolGet([approved]), rejectOn("/activate", overflow409(["夜场通票", "100.00", "0.00", "2027 年 1 月 1 日"]))));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-activate-cfc_d_1")).not.toBeNull());
    fireEvent.click(screen.getByTestId("settlement-config-activate-cfc_d_1"));
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-reapply")?.textContent)
      .toBe("夜场通票（一号综合体）已批超出 0.00 元，本次每份超出 100.00 元，须再申请"));
    expect(screen.queryByTestId("pool-overflow-apply-submit")).not.toBeNull();
    expect(screen.queryByTestId("pool-overflow-approved")).toBeNull();
  });

  it("保存处：已批申请里这张票只有旧版本的行，这次明细是新版本的行（已批超出 0）、每份超出同额：仍写须再申请并出提交框", async () => {
    const approved = { id: "ppo_7", changeType: "channel_fee", changeId: "cfc_d_9", status: "approved", maxExcessCent: 10000, reason: "通路费上调",
      submittedBy: "u2", submittedByName: "李四", initiatedBy: "u1", initiatedByName: "张三", lines: [approvedLine("一号票", 10000)] };
    const post = vi.fn().mockImplementation((url: string) => Promise.resolve(url.endsWith("/channel-fee")
      ? { draftId: "cfc_d_9", poolOverflow: [{ ...poolLine("一号票", "2027-01-01"), schemeVersionId: "sv_2" }] } : { id: "ppo_new" }));
    renderPage(makeApi(poolGet([approved]), post));
    await saveRouteFee();
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-reapply")?.textContent)
      .toBe("一号票（一号综合体）已批超出 0.00 元，本次每份超出 100.00 元，须再申请"));
    expect(screen.queryByTestId("pool-overflow-apply-submit")).not.toBeNull();
  });

  it("最高权限在保存处当场提交、申请当即批准：写「超池审批已批准，请重新操作一次」，不再出提交框", async () => {
    let rows: unknown[] = [];
    const get = vi.fn().mockImplementation((url: string) => Promise.resolve(url.startsWith(POOL_URL) ? rows : POOL_DRAFTS));
    const post = vi.fn().mockImplementation((url: string) => {
      if (url.endsWith("/channel-fee")) return Promise.resolve({ draftId: "cfc_d_9", poolOverflow: [poolLine("一号票", "2026-12-01")] });
      rows = [{ id: "ppo_9", changeType: "channel_fee", changeId: "cfc_d_9", status: "approved", maxExcessCent: 10000, reason: "通路费上调后通票让利",
        submittedBy: MASTER_USER.id, submittedByName: "最高权限", initiatedBy: MASTER_USER.id, initiatedByName: "最高权限", lines: [approvedLine("一号票", 10000)] }];
      return Promise.resolve(rows[0]);
    });
    renderPage(makeApi(get, post), vi.fn(), MASTER_USER);
    await saveRouteFee();
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-apply-reason")).not.toBeNull());
    fireEvent.change(screen.getByTestId("pool-overflow-apply-reason"), { target: { value: "通路费上调后通票让利" } });
    fireEvent.click(screen.getByTestId("pool-overflow-apply-submit"));
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-approved")?.textContent).toBe("超池审批已批准，请重新操作一次"));
    expect(screen.queryByTestId("pool-overflow-apply-submit")).toBeNull();
    expect(screen.queryByTestId("pool-overflow-reapply")).toBeNull();
  });

  // R1 修复（意见 4；控制席判定第 4 点第二条；规矩 19）：申请块提交或撤回后，原行的超池审批状态同页重读。修前原行只在挂载时读一次：两条状态断言即红。
  it("申请块撤回后，草案行不再写「超池待审批」，改写已撤回", async () => {
    const pending = { id: "ppo_1", changeType: "channel_fee", changeId: "cfc_d_1", status: "pending", maxExcessCent: 10000, reason: "美团大促让利",
      submittedBy: "u1", submittedByName: "张三", initiatedBy: "u1", initiatedByName: "张三" };
    let rows: unknown[] = [pending];
    const get = vi.fn().mockImplementation((url: string) => Promise.resolve(url.startsWith(POOL_URL) ? rows : POOL_DRAFTS));
    const post = vi.fn().mockImplementation((url: string) => {
      if (url.endsWith("/activate")) return Promise.reject(overflowError());
      rows = [{ ...pending, status: "withdrawn" }];
      return Promise.resolve({ id: "ppo_1" });
    });
    renderPage(makeApi(get, post));
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-status-cfc_d_1")?.textContent).toBe("超池待审批（提交人 张三（u1））"));
    fireEvent.click(screen.getByTestId("settlement-config-activate-cfc_d_1"));
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-withdraw")).not.toBeNull());
    fireEvent.click(screen.getByTestId("pool-overflow-withdraw"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(`${POOL_URL}/ppo_1/withdraw`, {}));
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-status-cfc_d_1")?.textContent).toBe("超池审批已撤回（提交人 张三（u1））"));
  });

  it("保存草案后在申请块当场提交，新草案行写「超池待审批」与提交人", async () => {
    let rows: unknown[] = [];
    const drafts = { ...POOL_DRAFTS, pendingDrafts: [...POOL_DRAFTS.pendingDrafts] };
    const get = vi.fn().mockImplementation((url: string) => Promise.resolve(url.startsWith(POOL_URL) ? rows : drafts));
    const post = vi.fn().mockImplementation((url: string) => {
      if (url.endsWith("/channel-fee")) {
        drafts.pendingDrafts.push({ id: "cfc_d_9", configGroup: "channel_fee", summary: "支付通路费 微信 0.6%" });
        return Promise.resolve({ draftId: "cfc_d_9", poolOverflow: [poolLine("一号票", "2026-12-01")] });
      }
      rows = [{ id: "ppo_9", changeType: "channel_fee", changeId: "cfc_d_9", status: "pending", maxExcessCent: 10000, reason: "通路费上调后通票让利",
        submittedBy: "u1", submittedByName: "张三", initiatedBy: "u1", initiatedByName: "张三" }];
      return Promise.resolve(rows[0]);
    });
    renderPage(makeApi(get, post));
    await saveRouteFee();
    await waitFor(() => expect(screen.queryByTestId("settlement-config-draft-cfc_d_9")).not.toBeNull());
    expect(screen.queryByTestId("pool-overflow-status-cfc_d_9")).toBeNull();
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-apply-reason")).not.toBeNull());
    fireEvent.change(screen.getByTestId("pool-overflow-apply-reason"), { target: { value: "通路费上调后通票让利" } });
    fireEvent.click(screen.getByTestId("pool-overflow-apply-submit"));
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-pending")).not.toBeNull());
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-status-cfc_d_9")?.textContent).toBe("超池待审批（提交人 张三（u1））"));
  });

  it("保存渠道费草案响应带超池明细：当场按日期逐票写、最多列 5 张写「等 N 张」，以「已照存，须先提交超池审批申请，批准后才能生效」收尾，按草案编号提交申请", async () => {
    const lines = [poolLine("六号票", "2026-12-06"), poolLine("一号票", "2026-12-01"), poolLine("二号票", "2026-12-02"), poolLine("三号票", "2026-12-03"),
      poolLine("四号票", "2026-12-04"), poolLine("五号票", "2026-12-05", 2000)];
    const post = vi.fn().mockImplementation((url: string) => Promise.resolve(url.endsWith("/channel-fee") ? { draftId: "cfc_d_9", poolOverflow: lines } : { id: "ppo_new" }));
    renderPage(makeApi(poolGet(), post));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-edit-channel_fee")).not.toBeNull());
    fireEvent.click(screen.getByTestId("settlement-config-edit-channel_fee"));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-field-feeLayer")).not.toBeNull());
    fireEvent.change(screen.getByTestId("settlement-config-field-feeLayer"), { target: { value: "route" } });
    fireEvent.change(screen.getByTestId("settlement-config-field-channel"), { target: { value: "wechat" } });
    fireEvent.change(screen.getByTestId("settlement-config-field-feeBps"), { target: { value: "60" } });
    fillFeeBounds("40", "80");
    fillEffectiveFrom();
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    fireEvent.click(screen.getByTestId("settlement-config-submit"));
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-saved")).not.toBeNull());
    const text = screen.getByTestId("pool-overflow-saved").textContent ?? "";
    expect(text).toContain("：一号票（一号综合体，第一段 1,600.00 元，池 1,500.00 元，每份超出 100.00 元，已批超出 0.00 元，自 2026年12月1日起）；二号票");
    expect(text).toContain("五号票（一号综合体，第一段 1,520.00 元，池 1,500.00 元，每份超出 20.00 元");
    expect(text).not.toContain("六号票");
    expect(text).toContain("；等 6 张。已照存，须先提交超池审批申请，批准后才能生效");
    expect(text).not.toMatch(/channel_fee|cfc_d_9/);
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-apply-reason")).not.toBeNull());
    fireEvent.change(screen.getByTestId("pool-overflow-apply-reason"), { target: { value: "通路费上调后通票让利" } });
    fireEvent.click(screen.getByTestId("pool-overflow-apply-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(POOL_URL, { changeType: "channel_fee", changeId: "cfc_d_9", reason: "通路费上调后通票让利" }));
  });
});

// 第十八批 DS 段第 729 条 729-R3（规矩 48「送审的申请没批的能撤回：申请人自己撤回，审批人那边的单子一并撤掉；已批未执行的不点执行即可」；2026-12-15 18DS
// 控制席判定第 3、4 点：撤回＝起草人本人或最高权限作废自己没批的草案，页面写明撤回与下线的区别、已批准待生效的另提新版本；JDS-28、JDS-29 不填理由；JDS-32）。
describe("SettlementConfigPage 草案撤回（第 729 条）", () => {
  const QUEUE = {
    ...OVERVIEW_WITH_DRAFTS,
    pendingDrafts: [
      { ...OVERVIEW_WITH_DRAFTS.pendingDrafts[0], updatedBy: "u1" },
      { ...OVERVIEW_WITH_DRAFTS.pendingDrafts[1], updatedBy: "u9" },
    ],
  };

  it("待复核队列：起草人点撤回即 POST /{configType}/{id}/withdraw（只带幂等键），非起草人置灰写明原因，队列上方写明撤回与下线的区别", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(vi.fn().mockResolvedValue(QUEUE), post));
    await waitFor(() => expect(screen.queryByTestId("settlement-config-withdraw-tdmr_d_1")?.textContent ?? "").toContain("撤回"));
    expect((screen.getByTestId("settlement-config-withdraw-trt_d_1") as HTMLButtonElement).disabled).toBe(true);
    expect(screen.getByTestId("settlement-config-withdraw-hint-trt_d_1").textContent).toContain("只有起草人本人或最高权限能撤回");
    const note = screen.getByTestId("settlement-config-drafts-note").textContent ?? "";
    expect(note).toContain("撤回：起草人本人或最高权限作废自己没批的草案");
    expect(note).toContain("下线：由另一位有权限的同事把配置下线，须换人");
    expect(note).toContain("已批准待生效的不能撤回，不要的话另提一版新版本，后批准的覆盖先批准的");

    await waitFor(() => expect((screen.getByTestId("settlement-config-withdraw-tdmr_d_1") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("settlement-config-withdraw-tdmr_d_1"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/config/merchant_rate/tdmr_d_1/withdraw",
      { idempotencyKey: expect.any(String) }));
  });

  it("待复核队列：最高权限撤别人起草的草案不置灰", async () => {
    renderPage(makeApi(vi.fn().mockResolvedValue(QUEUE)), vi.fn(),
      { id: "usr_master_authority", username: "master-authority", accountType: "master_authority" });
    await waitFor(() => expect(screen.queryByTestId("settlement-config-withdraw-trt_d_1")?.textContent ?? "").toContain("撤回"));
    expect((screen.getByTestId("settlement-config-withdraw-trt_d_1") as HTMLButtonElement).disabled).toBe(false);
    expect(screen.queryByTestId("settlement-config-withdraw-hint-trt_d_1")).toBeNull();
  });

  it("通票分账方案：草案行起草人可撤回、非起草人置灰；已撤回的版本与激励申请写已撤回", async () => {
    const scheme = {
      ...SCHEME,
      versions: [
        ...SCHEME.versions,
        { ...SCHEME.versions[1], id: "tdsv_d2", draftedBy: "u1" },
        { ...SCHEME.versions[1], id: "tdsv_w1", status: "withdrawn", state: "withdrawn", draftedBy: "u1" },
      ],
      incentiveApplications: [{
        id: "pia_w1", schemeVersionId: "tdsv_w1", kind: "initial", status: "withdrawn", reason: "开业季酒吧引流", termValue: 1, termUnit: "month",
        maxExcessCent: 77, trialResult: [], submittedBy: "u1", decidedBy: "u1", decisionNote: "方案草案已撤回",
      }],
    };
    const post = vi.fn().mockResolvedValue({});
    const get = vi.fn().mockImplementation(async (url: string) => (url.endsWith("/distribution-scheme") ? scheme : OVERVIEW_NO_DRAFT));
    renderPage(makeApi(get, post));
    await waitFor(() => expect(screen.queryByTestId("distribution-scheme-withdraw-tdsv_d2")?.textContent ?? "").toContain("撤回"));
    expect((screen.getByTestId("distribution-scheme-withdraw-tdsv_d1") as HTMLButtonElement).disabled).toBe(true);
    expect(screen.getByTestId("distribution-scheme-withdraw-hint-tdsv_d1").textContent).toContain("只有起草人本人或最高权限能撤回");
    expect(screen.getByTestId("distribution-scheme-version-tdsv_w1").textContent).toContain("已撤回");
    expect(screen.queryByTestId("distribution-scheme-withdraw-tdsv_w1")).toBeNull();
    expect(screen.getByTestId("distribution-scheme-incentive-row-pia_w1").textContent).toContain("已撤回");

    await waitFor(() => expect((screen.getByTestId("distribution-scheme-withdraw-tdsv_d2") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("distribution-scheme-withdraw-tdsv_d2"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/config/distribution_scheme/tdsv_d2/withdraw",
      { idempotencyKey: expect.any(String) }));
  });
});

// 第 1135 条 1135-R8（PGM:659「逐个勾选的只能查看被选中的项目」；规矩 36 事先知道必被拒的先变灰）、第 1139 条 1139-R4（PGM:743；「超出就拒并写明最晚能填到哪天」）、
// 第 1136 条 1136-R8（规矩 19 界面写中文）。
describe("SettlementConfigPage 按范围办草案、日期两头与生效日期范围", () => {
  const draft = (id: string, configGroup: string, extra: Record<string, unknown> = {}) => ({ id, configGroup, summary: id, ...extra });
  const overviewOf = (pendingDrafts: unknown[], extra: Record<string, unknown> = {}) =>
    ({ platformDefaults: DEFAULTS, pendingDraftCount: pendingDrafts.length, pendingDrafts, ...extra });
  const button = (id: string) => screen.getByTestId(id) as HTMLButtonElement;
  const field = (name: string) => screen.getByTestId(`settlement-config-field-${name}`);
  const fillField = (name: string, value: string) => fireEvent.change(field(name), { target: { value } });

  it("1135-R8：办不了的草案，转正和下线变灰并写明要谁来办；办得了的照常", async () => {
    renderPage(makeApi(vi.fn().mockResolvedValue(overviewOf([
      draft("all", "pass_gift_cost", { projectId: null, canHandle: false }),
      draft("other", "channel_fee", { projectId: "prj_2", canHandle: false }),
      draft("price", "internal_price_item", { projectId: null, canHandle: false }),
      draft("mine", "pass_gift_cost", { projectId: "prj_1", canHandle: true }),
    ]))));
    const hint = "这份是全国通用的，要由有全部项目范围的人办";
    await waitFor(() => expect(screen.queryByTestId("settlement-config-handle-hint-all")?.textContent).toBe(hint));
    for (const action of ["activate", "archive"]) {
      expect(button(`settlement-config-${action}-all`).disabled).toBe(true);
      expect(button(`settlement-config-${action}-all`).title).toBe(hint);
      expect(button(`settlement-config-${action}-mine`).disabled).toBe(false);
    }
    expect(button("settlement-config-activate-other").disabled).toBe(true);
    expect(screen.getByTestId("settlement-config-handle-hint-other").textContent).toBe("这份所属的综合体不在你能办的范围内");
    expect(screen.getByTestId("settlement-config-handle-hint-price").textContent).toBe("内部结算价由对应的域主管公司审批");
    expect(screen.queryByTestId("settlement-config-handle-hint-mine")).toBeNull();
  });

  const NO_RANGE = { businessDate: "2026-12-24", earliestEffectiveDate: null, latestEffectiveDate: null };
  const RANGE = { businessDate: "2026-12-24", earliestEffectiveDate: "2026-12-27", latestEffectiveDate: "2027-01-23" };
  function rangeApi(post = vi.fn().mockResolvedValue(null)) {
    const get = vi.fn().mockImplementation((url: string) => Promise.resolve(
      url.startsWith("/api/v1/settlement/config/business-date") ? (url.includes("project_id=prj_1") ? RANGE : NO_RANGE)
        : url === "/api/v1/platform/projects" ? [{ id: "prj_1", name: "一号综合体" }]
          : url.endsWith("/distribution-scheme") ? { noticePeriod: { periodValue: 1, periodUnit: "month", minValue: null, maxValue: null }, versions: [], missingRows: [] }
            : url.endsWith("/rules") ? []
              : overviewOf([], { effectiveDateRanges: [{ projectId: "prj_1", projectName: "一号综合体", earliestDays: 3, latestDays: 30, effectiveFrom: "2026-12-01" }] })));
    return { get, post, api: makeApi(get, post) };
  }

  it("1139-R4：日期框两头等于接口给的两个日期，换综合体重取；没配范围时只限不早于今天，照样能提交", async () => {
    const { api, post } = rangeApi();
    renderPage(api);
    fireEvent.click(await screen.findByTestId("settlement-config-edit-distribution_method"));
    fillField("projectId", "prj_1");
    await waitFor(() => expect(field("effectiveFrom").getAttribute("max")).toBe("2027-01-23"));
    expect(field("effectiveFrom").getAttribute("min")).toBe("2026-12-27");
    fillField("projectId", "");
    await waitFor(() => expect(field("effectiveFrom").getAttribute("min")).toBe("2026-12-24"));
    expect(field("effectiveFrom").getAttribute("max")).toBeNull();
    fillField("specialApprovalTermMinValue", "1");
    fillField("specialApprovalTermMaxValue", "6");
    fillEffectiveFrom("2027-06-01");
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    fireEvent.click(await screen.findByTestId("settlement-config-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/config/distribution-method", expect.objectContaining({ effectiveFrom: "2027-06-01" })));
  });

  it("1139-R4：通票分账通告期的日期框同样两头都限", async () => {
    const get = vi.fn().mockImplementation((url: string) => Promise.resolve(url === "/api/v1/settlement/config/business-date" ? RANGE
      : url.endsWith("/distribution-scheme") ? { noticePeriod: { periodValue: 1, periodUnit: "month", minValue: null, maxValue: null }, versions: [], missingRows: [] }
        : url.endsWith("/rules") ? [] : OVERVIEW_NO_DRAFT));
    renderPage(makeApi(get));
    await waitFor(() => expect(screen.queryByTestId("distribution-scheme-notice-effective-from")?.getAttribute("max")).toBe("2027-01-23"));
    expect(screen.getByTestId("distribution-scheme-notice-effective-from").getAttribute("min")).toBe("2026-12-27");
  });

  it("1139-R4：生效日期范围按综合体填最早、最晚天数，填反当场报错，自己的日期框只限不早于今天", async () => {
    const { api, post } = rangeApi();
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("settlement-config-effective-date-range-prj_1")?.textContent ?? "").toContain("一号综合体：最早距今 3 天，最晚距今 30 天"));
    fireEvent.click(screen.getByTestId("settlement-config-edit-effective_date_range"));
    await waitFor(() => expect(Array.from((field("projectId") as HTMLSelectElement).options ?? []).map((o) => o.textContent)).toContain("一号综合体"));
    fillField("projectId", "prj_1");
    await waitFor(() => expect(field("effectiveFrom").getAttribute("min")).toBe("2026-12-24"));
    expect(field("effectiveFrom").getAttribute("max")).toBeNull();
    fillEffectiveFrom("2026-12-24");
    fillField("earliestDays", "5");
    fillField("latestDays", "3");
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    expect(screen.getByTestId("settlement-config-guided-error").textContent).toContain("最早不大于最晚");
    fillField("latestDays", "60");
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    fireEvent.click(await screen.findByTestId("settlement-config-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/config/effective-date-range",
      { idempotencyKey: expect.any(String), projectId: "prj_1", earliestDays: 5, latestDays: 60, effectiveFrom: "2026-12-24" }));
  });

  const POSITIONS = ["storeManager", "owner", "marketingHead", "nightDutyManager", "entertainmentCompanyHead", "projectHeadOrAbove"];
  const discountRule = (projectId: string | null, floorBps: number, extra: Record<string, unknown> = {}) => ({
    projectId, projectName: projectId && "一号综合体", floorBps, minFloorBps: null, maxFloorBps: null,
    positionFloors: Object.fromEntries(POSITIONS.map((key) => [key, floorBps])), reasonCategories: ["招待", "其他"], ...extra,
  });
  function discountApi(post = vi.fn().mockResolvedValue(null)) {
    const get = vi.fn().mockImplementation((url: string) => Promise.resolve(
      url.startsWith("/api/v1/settlement/config/business-date") ? NO_RANGE
        : url === "/api/v1/platform/projects" ? [{ id: "prj_1", name: "一号综合体" }, { id: "prj_2", name: "二号综合体" }]
          : url.endsWith("/distribution-scheme") ? { noticePeriod: { periodValue: 1, periodUnit: "month", minValue: null, maxValue: null }, versions: [], missingRows: [] }
            : url.endsWith("/rules") ? []
              : overviewOf([], { barDiscountRules: [discountRule(null, 8000), discountRule("prj_1", 7000, { minFloorBps: 6000, maxFloorBps: 9500 })] })));
    return { post, api: makeApi(get, post) };
  }

  it("1122-R2：现场打折带出该综合体在用的值，没有的带出厂值；店长九折、改原因分类，提交万分比；岗位档低于下限的当场提示、不提交", async () => {
    const { api, post } = discountApi();
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("settlement-config-bar-discount-rule-prj_1")?.textContent ?? "").toContain("一号综合体：最低 7 折（能填 6～9.5 折）；店长 7 折"));
    expect(screen.getByTestId("settlement-config-bar-discount-rule-default").textContent).toContain("最低 8 折；");
    fireEvent.click(screen.getByTestId("settlement-config-edit-bar_discount_rule"));
    await waitFor(() => expect(Array.from((field("projectId") as HTMLSelectElement).options ?? []).map((o) => o.textContent)).toContain("二号综合体"));
    fillField("projectId", "prj_1");
    expect((field("discountFloor") as HTMLInputElement).value).toBe("7");
    expect((field("discountMax") as HTMLInputElement).value).toBe("9.5");
    fillField("projectId", "prj_2");
    expect((field("discountFloor") as HTMLInputElement).value).toBe("8");
    expect((field("discountMin") as HTMLInputElement).value).toBe("");

    fillField("discountMin", "6");
    fillField("discountMax", "10");
    fillField("discount-storeManager", "7.9");
    fireEvent.click(screen.getByTestId("settlement-config-discount-reason-remove-1"));
    fireEvent.click(screen.getByTestId("settlement-config-discount-reason-add"));
    fillField("discountReason-1", " 店庆 ");
    fillEffectiveFrom("2026-12-26");
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    expect(screen.getByTestId("settlement-config-guided-error").textContent).toContain("折扣下限 ≤ 各岗位最低折");
    fillField("discount-storeManager", "9");
    fireEvent.click(screen.getByTestId("settlement-config-guided-next"));
    fireEvent.click(await screen.findByTestId("settlement-config-submit"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/config/bar-discount-rule", {
      idempotencyKey: expect.any(String), projectId: "prj_2", floorBps: 8000, minFloorBps: 6000, maxFloorBps: 10000,
      positionFloors: { storeManager: 9000, owner: 8000, marketingHead: 8000, nightDutyManager: 8000, entertainmentCompanyHead: 8000, projectHeadOrAbove: 8000 },
      reasonCategories: ["招待", "店庆"], effectiveFrom: "2026-12-26",
    }));
    expect(post).toHaveBeenCalledTimes(1);
  });

  it("1122-R2：动了折扣下限的草案，不是最高权限的人转正变灰并写明要谁批；最高权限能点", async () => {
    const pending = () => makeApi(vi.fn().mockResolvedValue(overviewOf([
      { ...draft("floor", "bar_discount_rule"), summary: "一号综合体 现场打折最低 7 折 生效起=2026-12-26，须最高权限批准" },
      { ...draft("reason", "bar_discount_rule"), summary: "一号综合体 现场打折最低 8 折 生效起=2026-12-26" },
    ])));
    renderPage(pending());
    await waitFor(() => expect(screen.queryByTestId("settlement-config-draft-floor")?.firstElementChild?.textContent).toBe("现场打折"));
    expect(button("settlement-config-activate-floor").disabled).toBe(true);
    expect(screen.getByTestId("settlement-config-handle-hint-floor").textContent).toBe("折扣下限须由最高权限批准");
    expect(button("settlement-config-activate-reason").disabled).toBe(false);
    cleanup();
    renderPage(pending(), vi.fn(), { id: "usr_master_authority", username: "master-authority", accountType: "master_authority" });
    await waitFor(() => expect(screen.queryByTestId("settlement-config-activate-floor")).not.toBeNull());
    expect(button("settlement-config-activate-floor").disabled).toBe(false);
  });

  it("1136-R8、1139-R4：待复核队列里业务页的五类和生效日期范围写中文名，都不给下线", async () => {
    const groups = { property_fee_rate: "物业费单价", refund_authority_limit: "退款额度", member_level: "会员等级",
      check_in_tier: "签到奖励", birthday_rule: "生日加倍规则", effective_date_range: "生效日期范围" };
    renderPage(makeApi(vi.fn().mockResolvedValue(overviewOf(Object.keys(groups).map((group) => draft(`d_${group}`, group, { projectId: null, canHandle: true }))))));
    await waitFor(() => expect(Object.keys(groups).map((group) => screen.queryByTestId(`settlement-config-draft-d_${group}`)?.firstElementChild?.textContent)).toEqual(Object.values(groups)));
    expect(screen.queryAllByTestId(/^settlement-config-archive-/)).toHaveLength(0);
  });
});
