// 文件版本：V0.08
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { ApiError } from "../../shared/apiError";
import { AdminApi } from "../client/adminClient";
import { MerchantZoneContractsPage } from "./MerchantZoneContractsPage";
import { StoredValueRulesPage } from "./StoredValueRulesPage";
import { TicketingPoliciesPage } from "./TicketingPoliciesPage";
import { VenueBusinessHoursPage } from "./VenueBusinessHoursPage";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState } from "../types";

// ROOT-03 B 段券与展示组：四块客人端相关后台配置分别嵌在既有页面里，请求按后台真实形状（adminClient 再转蛇形键）。
const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

function makeApi(get: (url: string) => unknown = () => []): AdminApiClient {
  return {
    get: vi.fn(async (url: string) => get(url)),
    getPaged: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 10 }),
    post: vi.fn().mockResolvedValue({}),
    put: vi.fn().mockResolvedValue({}),
    patch: vi.fn().mockResolvedValue({}),
    delete: vi.fn().mockResolvedValue({}),
  } as unknown as AdminApiClient;
}

function props(api: AdminApiClient): AdminPageProps {
  return {
    api,
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS,
  };
}

// 第 430 条 430-R1 新用例走真实 AdminApi（文本体响应、蛇形键）；首页内容以外的读取回空清单。
function realApi(homeContent: unknown): AdminApiClient {
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL) => Promise.resolve(new Response(JSON.stringify({
    success: true, code: "OK", message: "success",
    data: String(input).includes("/home-contents/") ? homeContent : { items: [], page: 1, page_size: 50, total: 0 },
  }), { status: 200, headers: { "content-type": "application/json" } }))));
  return new AdminApi("test-token");
}

describe("客人端相关后台配置（ROOT-03 B 段券与展示组）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("储值规则页：商户卡退出公示天数值与上下限同配后保存", async () => {
    const api = makeApi((url) => (url.includes("exit-notice-policy") ? null : {}));
    const p = props(api);
    render(<StoredValueRulesPage {...p} />);
    await waitFor(() => expect(screen.getByTestId("stored-value-exit-notice-policy-form")).toBeTruthy());
    fireEvent.click(screen.getByTestId("stored-value-exit-notice-policy-query"));
    await waitFor(() => expect(screen.getByTestId("stored-value-exit-notice-policy-current").textContent).toBe("尚未配置"));
    fireEvent.change(screen.getByLabelText("退出公示天数"), { target: { value: "30" } });
    fireEvent.click(screen.getByTestId("stored-value-exit-notice-policy-save"));
    expect(api.post).not.toHaveBeenCalled();
    expect(p.setGlobalError).toHaveBeenCalledWith(expect.stringContaining("须同时填写"));
    fireEvent.change(screen.getByLabelText("退出公示天数下限"), { target: { value: "7" } });
    fireEvent.change(screen.getByLabelText("退出公示天数上限"), { target: { value: "90" } });
    fireEvent.click(screen.getByTestId("stored-value-exit-notice-policy-save"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/loyalty/stored-value/merchant-card-exit-notice-policy",
      expect.objectContaining({ publishDays: 30, minDays: 7, maxDays: 90 })));
  });

  it("票务策略页：未核销票到期提醒按项目读出厂值、值与上下限同配后 PUT", async () => {
    const api = makeApi((url) => (url.includes("expiry-reminder-policies")
      ? { projectId: "__global__", remindHours: 24, minHours: null, maxHours: null } : []));
    render(<TicketingPoliciesPage {...props(api)} />);
    await waitFor(() => expect(screen.getByTestId("ticket-expiry-reminder-policy")).toBeTruthy());
    fireEvent.change(screen.getByLabelText("到期提醒项目编号"), { target: { value: "prj_1" } });
    fireEvent.click(screen.getByTestId("ticket-expiry-reminder-query"));
    await waitFor(() => expect(screen.getByTestId("ticket-expiry-reminder-current").textContent).toContain("到期前 24 小时（出厂值"));
    fireEvent.change(screen.getByLabelText("到期提醒提前小时数"), { target: { value: "48" } });
    fireEvent.change(screen.getByLabelText("到期提醒下限"), { target: { value: "12" } });
    fireEvent.change(screen.getByLabelText("到期提醒上限"), { target: { value: "72" } });
    fireEvent.click(screen.getByTestId("ticket-expiry-reminder-save"));
    await waitFor(() => expect(api.put).toHaveBeenCalledWith("/api/v1/ticketing/expiry-reminder-policies/prj_1",
      { remindHours: 48, minHours: 12, maxHours: 72 }));
  });

  it("票务策略页：最晚到店前提醒按项目读出厂 30 分钟、值与上下限同配后 PUT（OBS-13-03）", async () => {
    const api = makeApi((url) => (url.includes("arrival-reminder-policies")
      ? { projectId: "__global__", remindMinutes: 30, minMinutes: null, maxMinutes: null } : []));
    const p = props(api);
    render(<TicketingPoliciesPage {...p} />);
    await waitFor(() => expect(screen.queryByTestId("bar-arrival-reminder-policy")).not.toBeNull());
    fireEvent.change(screen.getByLabelText("到店前提醒项目编号"), { target: { value: "prj_1" } });
    fireEvent.click(screen.getByTestId("bar-arrival-reminder-query"));
    await waitFor(() => expect(screen.getByTestId("bar-arrival-reminder-current").textContent).toContain("最晚到店前 30 分钟（出厂值"));
    expect((screen.getByLabelText("最晚到店前提醒（分钟）") as HTMLInputElement).value).toBe("30");
    fireEvent.change(screen.getByLabelText("最晚到店前提醒（分钟）"), { target: { value: "45" } });
    fireEvent.click(screen.getByTestId("bar-arrival-reminder-save"));
    expect(api.put).not.toHaveBeenCalled();
    expect(p.setGlobalError).toHaveBeenCalledWith(expect.stringContaining("须同时填写"));
    fireEvent.change(screen.getByLabelText("到店前提醒下限"), { target: { value: "10" } });
    fireEvent.change(screen.getByLabelText("到店前提醒上限"), { target: { value: "120" } });
    fireEvent.click(screen.getByTestId("bar-arrival-reminder-save"));
    await waitFor(() => expect(api.put).toHaveBeenCalledWith("/api/v1/bar/arrival-reminder-policies/prj_1",
      { remindMinutes: 45, minMinutes: 10, maxMinutes: 120 }));
    // PGM「展示给用户的一切文字……必须全部为中文」：保存结果区显示中文句子，不显示英文键名。
    await waitFor(() => expect(p.setActionResult).toHaveBeenCalled());
    const result = vi.mocked(p.setActionResult).mock.calls[0]?.[0];
    expect(typeof result).toBe("string");
    expect(String(result)).toContain("已保存最晚到店前提醒");
    expect(String(result)).not.toMatch(/action|remindMinutes/);
  });

  // 第 1101 条（ENUM:40「支付时限为业务参数，全平台统一可配，出厂默认 5 分钟，上下限出厂为 1 至 30 分钟」；BSM:521 上下限与留痕）。
  it("票务策略页：下单支付时限打开即显示现值，越界或缺缘由先提示不发请求，改好后三个数与缘由一起 PUT", async () => {
    const api = makeApi((url) => (url.endsWith("/ticketing/payment-limit") ? { limitMinutes: 5, minMinutes: 1, maxMinutes: 30 } : []));
    const p = props(api);
    render(<TicketingPoliciesPage {...p} />);
    const value = (label: string) => (screen.queryByLabelText(label) as HTMLInputElement | null)?.value;
    await waitFor(() => expect(value("下单支付时限（分钟）")).toBe("5"));
    expect(value("支付时限下限（分钟）")).toBe("1");
    expect(value("支付时限上限（分钟）")).toBe("30");
    expect(screen.getByTestId("ticket-payment-limit").textContent).toContain("门票下单后超过这个时间没付款，系统自动关单并放回库存。");

    fireEvent.change(screen.getByLabelText("支付时限修改缘由"), { target: { value: "周末排队长" } });
    fireEvent.change(screen.getByLabelText("下单支付时限（分钟）"), { target: { value: "31" } });
    fireEvent.click(screen.getByTestId("ticket-payment-limit-save"));
    expect(p.setGlobalError).toHaveBeenLastCalledWith(expect.stringContaining("须在上下限之间"));
    fireEvent.change(screen.getByLabelText("下单支付时限（分钟）"), { target: { value: "10" } });
    fireEvent.change(screen.getByLabelText("支付时限修改缘由"), { target: { value: " " } });
    fireEvent.click(screen.getByTestId("ticket-payment-limit-save"));
    expect(p.setGlobalError).toHaveBeenLastCalledWith("请填写修改缘由");
    expect(api.put).not.toHaveBeenCalled();

    fireEvent.change(screen.getByLabelText("支付时限修改缘由"), { target: { value: "周末排队长" } });
    fireEvent.click(screen.getByTestId("ticket-payment-limit-save"));
    await waitFor(() => expect(p.setActionResult).toHaveBeenCalledWith("已保存下单支付时限：10 分钟（下限 1、上限 30 分钟）"));
    // 前两次没存成的红字不能和「已保存」同时留在页面上。
    expect(p.setGlobalError).toHaveBeenLastCalledWith(null);
    expect(api.put).toHaveBeenCalledWith("/api/v1/ticketing/payment-limit", { limitMinutes: 10, minMinutes: 1, maxMinutes: 30, reason: "周末排队长" });
  });

  it("票务策略页：没有管理票务产品权限时不能保存下单支付时限；后端拒绝的说明原样显示", async () => {
    const api = makeApi((url) => (url.endsWith("/ticketing/payment-limit") ? { limitMinutes: 5, minMinutes: 1, maxMinutes: 30 } : []));
    const p = props(api);
    const viewOnly: EffectivePermissionsState = { status: "ready", value: { grants: ["ticket.product.view"], denies: [], wildcard: false } };
    const { rerender } = render(<TicketingPoliciesPage {...p} effectivePermissions={viewOnly} />);
    await waitFor(() => expect(screen.queryByTestId("ticket-payment-limit-save")).not.toBeNull());
    expect(screen.getByTestId("ticket-payment-limit-save")).toBeDisabled();
    await waitFor(() => expect((screen.getByLabelText("下单支付时限（分钟）") as HTMLInputElement).value).toBe("5"));

    rerender(<TicketingPoliciesPage {...p} />);
    (api.put as ReturnType<typeof vi.fn>).mockRejectedValueOnce(new ApiError("下单支付时限全平台统一，须有全部项目范围的授权",
      { detail: {} as never, code: "PERMISSION_DENIED", detailCode: "PLATFORM_SCOPE_REQUIRED" }));
    fireEvent.change(screen.getByLabelText("支付时限修改缘由"), { target: { value: "试改" } });
    fireEvent.click(screen.getByTestId("ticket-payment-limit-save"));
    await waitFor(() => expect(p.setGlobalError).toHaveBeenLastCalledWith("下单支付时限全平台统一，须有全部项目范围的授权"));
  });

  it("商户专区我的合同页：发布储值卡退出公告，五项条件齐全、比例按百分比转基点", async () => {
    const api = makeApi();
    render(<MerchantZoneContractsPage {...props(api)} />);
    await waitFor(() => expect(screen.getByTestId("merchant-card-exit-notice-form")).toBeTruthy());
    fireEvent.change(screen.getByLabelText("储值卡可用至"), { target: { value: "2026-12-31" } });
    fireEvent.change(screen.getByLabelText("储值卡退款比例"), { target: { value: "80" } });
    fireEvent.change(screen.getByLabelText("储值卡怎么退"), { target: { value: "到店收银台原路退回" } });
    fireEvent.change(screen.getByLabelText("储值卡找谁退"), { target: { value: "店长 王女士" } });
    fireEvent.change(screen.getByLabelText("退出公告公示截止日"), { target: { value: "2026-12-01" } });
    fireEvent.click(screen.getByTestId("merchant-card-exit-notice-publish"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/merchant-portal/card-exit-notices", {
      useUntil: "2026-12-31", refundable: true, refundRatioBps: 8000, refundMethod: "到店收银台原路退回",
      refundContact: "店长 王女士", publishUntil: "2026-12-01",
    }));
  });

  // 修复项 F11（PGM:287；18BE 控制席判定①）：已发布时间是服务端按 UTC 带 Z 输出的时刻，按北京时间显示，不上屏 ISO 原文。
  it("场地营业时间页：查询已发布的首页内容，发布时间按北京时间显示", async () => {
    const api = makeApi((url) => (url.includes("home-contents") ? { intro: "城市娱乐综合体", announcement: "", publishedAt: "2026-07-05T05:20:00.123456Z" } : []));
    render(<VenueBusinessHoursPage {...props(api)} />);
    await waitFor(() => expect(screen.getByTestId("customer-home-content")).toBeTruthy());
    fireEvent.change(screen.getByLabelText("首页内容项目编号"), { target: { value: "prj_1" } });
    fireEvent.click(screen.getByTestId("customer-home-content-query"));
    await waitFor(() => expect(screen.getByTestId("customer-home-content-current").textContent).toBe("已发布于 2026年7月5日 13:20"));
    // 第 430 条：没有待审原文时照旧填已发布原文，也不出现待审原文提示。
    expect((screen.getByLabelText("综合体介绍") as HTMLTextAreaElement).value).toBe("城市娱乐综合体");
    expect(screen.queryByTestId("customer-home-content-draft")).toBeNull();
  });

  it("场地营业时间页：首页介绍与公告首次提交被拦下送审，提示批准后原样再提交", async () => {
    // 第 430 条 430-R1：被拦下后页面自动重新查询，读回刚交的待审稿与「待审批」进度。
    const api = makeApi((url) => (url.includes("home-contents") ? {
      intro: null, announcement: null, publishedAt: null, draftIntro: "城市娱乐综合体", draftAnnouncement: "周六乐队演出",
      draftSubmittedBy: "u1", draftSubmittedByName: "赵六", draftSubmittedAt: "2026-07-05T05:20:00Z", draftReviewStatus: "pending_review",
    } : []));
    (api.post as ReturnType<typeof vi.fn>).mockRejectedValueOnce(new ApiError("操作已被拦截，等待主管复核，复核单号：review_1",
      { detail: {} as never, code: "STATE_CONFLICT", detailCode: "ADMISSION_BLOCKED" }));
    const p = props(api);
    render(<VenueBusinessHoursPage {...p} />);
    await waitFor(() => expect(screen.getByTestId("customer-home-content")).toBeTruthy());
    fireEvent.change(screen.getByLabelText("首页内容项目编号"), { target: { value: "prj_1" } });
    fireEvent.change(screen.getByLabelText("综合体介绍"), { target: { value: "城市娱乐综合体" } });
    fireEvent.change(screen.getByLabelText("活动公告"), { target: { value: "周六乐队演出" } });
    fireEvent.click(screen.getByTestId("customer-home-content-publish"));
    await waitFor(() => expect(screen.getByTestId("customer-home-content-note").textContent).toContain("已提交上级审批"));
    await waitFor(() => expect(screen.queryByTestId("customer-home-content-review")?.textContent).toBe("送审进度：待审批"));
    expect(api.post).toHaveBeenCalledWith("/api/v1/home-contents/prj_1/publish", { intro: "城市娱乐综合体", announcement: "周六乐队演出" });
    fireEvent.click(screen.getByTestId("customer-home-content-publish"));
    await waitFor(() => expect(p.setActionResult).toHaveBeenCalledWith({ action: "customer_home_content_published", projectId: "prj_1" }));
  });

  it("场地营业时间页：只有待审提交、从未发布过的项目，查询后显示「尚未发布」（第 414 条）", async () => {
    const api = makeApi((url) => (url.includes("home-contents") ? {
      projectId: "prj_1", intro: null, announcement: null, publishedBy: null, publishedAt: null,
      draftIntro: "城市娱乐综合体", draftAnnouncement: "周六乐队演出", draftSubmittedBy: "u1", draftSubmittedAt: "2026-07-05T05:20:00Z",
    } : []));
    render(<VenueBusinessHoursPage {...props(api)} />);
    await waitFor(() => expect(screen.getByTestId("customer-home-content")).toBeTruthy());
    fireEvent.change(screen.getByLabelText("首页内容项目编号"), { target: { value: "prj_1" } });
    fireEvent.click(screen.getByTestId("customer-home-content-query"));
    await waitFor(() => expect(screen.getByTestId("customer-home-content-current").textContent).toBe("尚未发布"));
  });

  // 第十八批 CW 段第 430 条 430-R1（第十三批裁决第 5 条「运营编辑后走审批，批准才对客人展示」；M724-F16「批准只能被「被拦下的那次提交的同样内容」
  // 用掉」）：编辑人回来查询时，有待审原文就把它填回输入框并注明提交时间，原样提交即用掉批准，不用逐字重打。
  it("场地营业时间页：有待审原文时查询回填待审原文，原样提交", async () => {
    const api = makeApi((url) => (url.includes("home-contents") ? {
      intro: "旧介绍", announcement: "旧公告", publishedAt: "2026-07-01T02:00:00Z",
      draftIntro: "新介绍", draftAnnouncement: "新公告", draftSubmittedAt: "2026-07-05T05:20:00Z",
    } : []));
    render(<VenueBusinessHoursPage {...props(api)} />);
    await waitFor(() => expect(screen.getByTestId("customer-home-content")).toBeTruthy());
    fireEvent.change(screen.getByLabelText("首页内容项目编号"), { target: { value: "prj_1" } });
    fireEvent.click(screen.getByTestId("customer-home-content-query"));
    await waitFor(() => expect((screen.getByLabelText("综合体介绍") as HTMLTextAreaElement).value).toBe("新介绍"));
    expect((screen.getByLabelText("活动公告") as HTMLTextAreaElement).value).toBe("新公告");
    expect(screen.getByTestId("customer-home-content-draft").textContent).toContain("2026年7月5日 13:20");
    fireEvent.click(screen.getByTestId("customer-home-content-publish"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/home-contents/prj_1/publish", { intro: "新介绍", announcement: "新公告" }));
  });

  // 第 430 条 430-R1（推出项 §1 第 1～4 处；第十八批裁决 100 写到人「姓名（账号）」）：按钮叫「查询首页内容」；待审稿写明提交人与这次送审到了哪一步，
  // 已驳回附驳回意见；另列客人现在看到的介绍与公告。
  it("场地营业时间页：有待审原文时写明提交人与送审进度，另列客人现在看到的介绍与公告", async () => {
    const api = realApi({
      project_id: "prj_1", intro: "旧介绍", announcement: "旧公告", published_by: "u9", published_at: "2026-07-01T02:00:00Z",
      draft_intro: "新介绍", draft_announcement: "新公告", draft_submitted_by: "u1", draft_submitted_by_name: "赵六",
      draft_submitted_at: "2026-07-05T05:20:00Z", draft_review_status: "rejected", draft_review_comment: "公告措辞要改",
    });
    render(<VenueBusinessHoursPage {...props(api)} />);
    await waitFor(() => expect(screen.queryByTestId("customer-home-content-query")?.textContent).toBe("查询首页内容"));
    fireEvent.change(screen.getByLabelText("首页内容项目编号"), { target: { value: "prj_1" } });
    fireEvent.click(screen.getByTestId("customer-home-content-query"));
    await waitFor(() => expect(screen.queryByTestId("customer-home-content-review")?.textContent).toBe("送审进度：已驳回，驳回意见：公告措辞要改"));
    const draft = screen.getByTestId("customer-home-content-draft").textContent;
    expect(draft).toContain("提交人 赵六（u1），提交时间 2026年7月5日 13:20");
    expect(draft).toContain("获批后原样点「提交发布」即对客人展示");
    const live = screen.getByTestId("customer-home-content-live").textContent;
    expect(live).toContain("客人现在看到的介绍：旧介绍");
    expect(live).toContain("客人现在看到的公告：旧公告");
  });

  // 第 430 条 430-R1（推出项 §1 第 4 处；规矩 14 批准只有原提交人原样再交才用得掉）：查询人不是提交人时写明须由提交人本人获批后原样提交，
  // 取不到提交人姓名只写账号；从未发布的不列线上正文。
  it("场地营业时间页：查询人不是提交人时写明须由提交人本人获批后原样提交", async () => {
    const api = realApi({
      project_id: "prj_1", intro: null, announcement: null, published_by: null, published_at: null, draft_intro: "新介绍", draft_announcement: "",
      draft_submitted_by: "u2", draft_submitted_by_name: null, draft_submitted_at: "2026-07-05T05:20:00Z", draft_review_status: "approved",
      draft_review_comment: null,
    });
    render(<VenueBusinessHoursPage {...props(api)} />);
    await waitFor(() => expect(screen.queryByTestId("customer-home-content")).not.toBeNull());
    fireEvent.change(screen.getByLabelText("首页内容项目编号"), { target: { value: "prj_1" } });
    fireEvent.click(screen.getByTestId("customer-home-content-query"));
    await waitFor(() => expect(screen.queryByTestId("customer-home-content-review")?.textContent).toBe("送审进度：已批准，提交人原样点「提交发布」即上线"));
    const draft = screen.getByTestId("customer-home-content-draft").textContent;
    expect(draft).toContain("提交人 u2，提交时间");
    expect(draft).toContain("须由提交人本人获批后原样点「提交发布」才对客人展示；你修改后提交会另走你自己的审批");
    expect(screen.queryByTestId("customer-home-content-live")).toBeNull();
  });

  // 第十八批 DJ 段第 566 条 566-R2（PGM:303「同一个操作被重复提交，系统只认一次」）：提交发布请求未返回时按钮禁用，连点只发一次。
  it("场地营业时间页：提交发布请求未返回时按钮禁用，连点只发一次 POST", async () => {
    const api = makeApi((url) => (url.includes("home-contents") ? null : []));
    let finish: (value: unknown) => void = () => undefined;
    (api.post as ReturnType<typeof vi.fn>).mockImplementation(() => new Promise((resolve) => { finish = resolve; }));
    render(<VenueBusinessHoursPage {...props(api)} />);
    await waitFor(() => expect(screen.queryByTestId("customer-home-content-publish")).not.toBeNull());
    fireEvent.change(screen.getByLabelText("首页内容项目编号"), { target: { value: "prj_1" } });
    fireEvent.change(screen.getByLabelText("综合体介绍"), { target: { value: "城市娱乐综合体" } });
    fireEvent.click(screen.getByTestId("customer-home-content-publish"));
    fireEvent.click(screen.getByTestId("customer-home-content-publish"));
    expect(api.post).toHaveBeenCalledTimes(1);
    expect(screen.getByTestId("customer-home-content-publish")).toBeDisabled();
    finish({});
    await waitFor(() => expect(screen.getByTestId("customer-home-content-publish")).not.toBeDisabled());
  });

  // 第十八批 DJ 段第 558 条（第十八批裁决 104 第 3 题、规矩 48「没批的能撤回……审批人那边的单子一并撤掉」；PGM:528 退回起草人、由起草人定）：
  // 待审稿提交人本人在送审待审批时可「撤回送审」，被驳回或批了没发布时可「放弃待审稿」；撤回后重新查询。别人的待审稿没有这个按钮。
  it("场地营业时间页：待审稿提交人本人撤回送审，被驳回的可放弃待审稿，别人的没有按钮", async () => {
    const draft = { project_id: "prj_1", intro: "旧介绍", announcement: "", published_by: "u9", published_at: "2026-07-01T02:00:00Z",
      draft_intro: "新介绍", draft_announcement: "", draft_submitted_by: "u1", draft_submitted_by_name: "赵六",
      draft_submitted_at: "2026-07-05T05:20:00Z", draft_review_status: "pending_review", draft_review_comment: null };
    const live = { ...draft, draft_intro: null, draft_submitted_by: null, draft_submitted_by_name: null, draft_submitted_at: null,
      draft_review_status: null };
    const calls: string[] = [];
    let current: unknown = draft;
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.endsWith("/draft/withdraw")) {
        calls.push(`${init?.method} ${url.slice(url.indexOf("/api/v1/"))}`);
        current = live;
      }
      return Promise.resolve(new Response(JSON.stringify({ success: true, code: "OK", message: "success",
        data: url.includes("/home-contents/") ? current : { items: [], page: 1, page_size: 50, total: 0 } }),
        { status: 200, headers: { "content-type": "application/json" } }));
    }));
    render(<VenueBusinessHoursPage {...props(new AdminApi("test-token"))} />);
    await waitFor(() => expect(screen.queryByTestId("customer-home-content")).not.toBeNull());
    expect(screen.queryByTestId("customer-home-content-publish")?.textContent).toBe("提交发布（须上级审批）");
    fireEvent.change(screen.getByLabelText("首页内容项目编号"), { target: { value: "prj_1" } });
    fireEvent.click(screen.getByTestId("customer-home-content-query"));
    await waitFor(() => expect(screen.queryByTestId("customer-home-content-withdraw")?.textContent).toBe("撤回送审"));
    fireEvent.click(screen.getByTestId("customer-home-content-withdraw"));
    await waitFor(() => expect(screen.queryByTestId("customer-home-content-note")?.textContent).toBe("已撤回送审，审批人那边的单子已一并撤掉"));
    expect(calls).toEqual(["POST /api/v1/home-contents/prj_1/draft/withdraw"]);
    await waitFor(() => expect(screen.queryByTestId("customer-home-content-withdraw")).toBeNull());
    expect((screen.getByLabelText("综合体介绍") as HTMLTextAreaElement).value).toBe("旧介绍");
    current = { ...draft, draft_review_status: "rejected", draft_review_comment: "公告措辞要改" };
    fireEvent.click(screen.getByTestId("customer-home-content-query"));
    await waitFor(() => expect(screen.queryByTestId("customer-home-content-withdraw")?.textContent).toBe("放弃待审稿"));
    current = { ...draft, draft_submitted_by: "u2" };
    fireEvent.click(screen.getByTestId("customer-home-content-query"));
    await waitFor(() => expect(screen.queryByTestId("customer-home-content-draft")?.textContent).toContain("提交人 赵六（u2）"));
    expect(screen.queryByTestId("customer-home-content-withdraw")).toBeNull();
  });

  // 第十八批 DJ 段推出项速览第 13、15 条（最高权限撤了别人的，申请人那边照样显示「已撤回」；撤回和驳回分开显示）：没有待审稿、最近一次送审已撤回的，
  // 写明已撤回与提交人、提交时间；不显示待审稿正文与撤回按钮，输入框是客人现在看到的内容，提交按钮照常可用。
  it("场地营业时间页：最近一次送审已撤回时写明已撤回与提交人，没有撤回送审按钮", async () => {
    const api = realApi({
      project_id: "prj_1", intro: "旧介绍", announcement: "", published_by: "u9", published_at: "2026-07-01T02:00:00Z",
      draft_intro: null, draft_announcement: null, draft_submitted_by: "u1", draft_submitted_by_name: "赵六",
      draft_submitted_at: "2026-07-05T05:20:00Z", draft_review_status: "withdrawn", draft_review_comment: null,
    });
    render(<VenueBusinessHoursPage {...props(api)} />);
    await waitFor(() => expect(screen.queryByTestId("customer-home-content")).not.toBeNull());
    fireEvent.change(screen.getByLabelText("首页内容项目编号"), { target: { value: "prj_1" } });
    fireEvent.click(screen.getByTestId("customer-home-content-query"));
    await waitFor(() => expect(screen.queryByTestId("customer-home-content-withdrawn")?.textContent)
      .toBe("最近一次送审已撤回：提交人 赵六（u1），提交于 2026年7月5日 13:20"));
    expect(screen.queryByTestId("customer-home-content-withdraw")).toBeNull();
    expect(screen.queryByTestId("customer-home-content-draft")).toBeNull();
    expect((screen.getByLabelText("综合体介绍") as HTMLTextAreaElement).value).toBe("旧介绍");
    expect(screen.getByTestId("customer-home-content-publish")).not.toBeDisabled();
  });

  // 第十八批 DJ 段第 559 条 559-R2（规矩 3：12-01「它是可以做所有操作的……他不需要任何人批准，可以直接操作」）与控制席判定改动 3、改动 1：最高权限的按钮写
  // 「提交即发布」；查看别人的待审稿时提示后半句写明提交即直接发布、替换客人现在看到的内容；有待审稿时可撤回该提交人的送审。
  it("场地营业时间页：最高权限按钮写提交即发布，查看别人的待审稿时写明提交即直接发布", async () => {
    const api = realApi({
      project_id: "prj_1", intro: "旧介绍", announcement: "", published_by: "u9", published_at: "2026-07-01T02:00:00Z",
      draft_intro: "新介绍", draft_announcement: "", draft_submitted_by: "u2", draft_submitted_by_name: "钱七",
      draft_submitted_at: "2026-07-05T05:20:00Z", draft_review_status: "pending_review", draft_review_comment: null,
    });
    render(<VenueBusinessHoursPage {...props(api)} user={{ id: "usr_master_authority", username: "master-authority", accountType: "master_authority" }} />);
    await waitFor(() => expect(screen.queryByTestId("customer-home-content-publish")?.textContent).toBe("提交发布（最高权限本人提交即发布）"));
    fireEvent.change(screen.getByLabelText("首页内容项目编号"), { target: { value: "prj_1" } });
    fireEvent.click(screen.getByTestId("customer-home-content-query"));
    await waitFor(() => expect(screen.queryByTestId("customer-home-content-withdraw")?.textContent).toBe("撤回送审"));
    expect(screen.getByTestId("customer-home-content-draft").textContent)
      .toContain("须由提交人本人获批后原样点「提交发布」才对客人展示；你提交即直接发布，替换客人现在看到的内容");
  });
});
