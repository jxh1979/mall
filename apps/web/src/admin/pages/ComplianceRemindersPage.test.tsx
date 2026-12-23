// 文件版本：V0.05
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { ComplianceRemindersPage } from "./ComplianceRemindersPage";
import { AdminApi } from "../client/adminClient";
import { cnDate } from "../components/RowDetailDrawer";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState } from "../types";

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
const TYPES = ["business_license", "food_license", "alcohol_license", "fire_certificate", "special_equipment", "insurance",
  "supplier_qualification", "inspection_certificate", "custom"];
const NAMES = ["营业执照", "食品经营许可证", "酒类经营许可证", "消防安全证照", "特种设备使用证", "保险", "供应商资质", "检验检测证书", "其他证照"];
const CONFIGS = TYPES.map((itemType) => ({
  itemType,
  graceDays: itemType === "business_license" ? 15 : null,
  graceMinDays: itemType === "business_license" ? 7 : null,
  graceMaxDays: itemType === "business_license" ? 30 : null,
  warningMonths: 3,
  warningMinMonths: null,
  warningMaxMonths: null,
}));
const ITEM = { id: "cei_1", itemType: "food_license", itemName: "食品经营许可证", documentNo: "FD-1", validTo: "2026-09-30", status: "active", expiryAction: "block_operation" };

function makeApi(put = vi.fn().mockResolvedValue({}), post = vi.fn().mockResolvedValue({})): AdminApiClient {
  return {
    get: vi.fn((path: string) => Promise.resolve(
      path.endsWith("/item-type-configs") ? CONFIGS : path.endsWith("/expiry-items") ? { items: [ITEM] } : { items: [] },
    )),
    getPaged: vi.fn(),
    post,
    put,
    patch: vi.fn(),
    delete: vi.fn(),
  } as unknown as AdminApiClient;
}

function renderPage(api: AdminApiClient): void {
  const props: AdminPageProps = {
    api,
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS,
  };
  render(<ComplianceRemindersPage {...props} />);
}

// 第十八批 E 段第 22 条（PGM:531）：按证照类型配宽限期与预警提前量（值与上下限同配）、证照类型中文对齐后端九类、登记续期。
describe("ComplianceRemindersPage 按证照类型配置与续期登记", () => {
  it("配置块按后端九类显示中文名，编辑提交六个蛇形键；保险不显示宽限", async () => {
    const put = vi.fn().mockResolvedValue({});
    renderPage(makeApi(put));
    await waitFor(() => expect(screen.queryByTestId("compliance-type-config-row-business_license")?.textContent ?? "").toContain("营业执照"));
    TYPES.forEach((type, index) => expect(screen.getByTestId(`compliance-type-config-row-${type}`).textContent).toContain(NAMES[index]));
    expect(screen.getByTestId("compliance-type-config-row-insurance").textContent).toContain("不适用");

    fireEvent.click(screen.getByTestId("compliance-type-config-edit-insurance"));
    expect(screen.queryByTestId("compliance-type-config-grace-days")).toBeNull();
    fireEvent.click(screen.getByTestId("compliance-type-config-modal-cancel"));

    fireEvent.click(screen.getByTestId("compliance-type-config-edit-business_license"));
    fireEvent.change(screen.getByTestId("compliance-type-config-grace-days"), { target: { value: "20" } });
    fireEvent.change(screen.getByTestId("compliance-type-config-warning-months"), { target: { value: "2" } });
    fireEvent.change(screen.getByTestId("compliance-type-config-warning-min-months"), { target: { value: "1" } });
    fireEvent.change(screen.getByTestId("compliance-type-config-warning-max-months"), { target: { value: "6" } });
    fireEvent.click(screen.getByTestId("compliance-type-config-submit"));
    await waitFor(() => expect(put).toHaveBeenCalled());
    const [path, body] = put.mock.calls[0] ?? [];
    expect(path).toBe("/api/v1/compliance/item-type-configs/business_license");
    expect(body).toMatchObject({
      grace_days: 20, grace_min_days: 7, grace_max_days: 30, warning_months: 2, warning_min_months: 1, warning_max_months: 6,
    });
    expect(Object.keys(body).sort()).toEqual(["grace_days", "grace_max_days", "grace_min_days", "idempotency_key",
      "warning_max_months", "warning_min_months", "warning_months"]);
  });

  it("证照行内登记续期，请求体蛇形键带新有效期止", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(undefined, post));
    await waitFor(() => expect(screen.queryByTestId("compliance-expiry-renew-cei_1")).not.toBeNull());
    expect(screen.getByTestId("compliance-expiry-row-cei_1").textContent).toContain("食品经营许可证");
    fireEvent.click(screen.getByTestId("compliance-expiry-renew-cei_1"));
    fireEvent.change(screen.getByTestId("compliance-renew-valid-to"), { target: { value: "2027-09-30" } });
    fireEvent.click(screen.getByTestId("compliance-renew-submit"));
    await waitFor(() => expect(post.mock.calls.some((call) => call[0] === "/api/v1/compliance/expiry-items/cei_1/renewal")).toBe(true));
    const call = post.mock.calls.find((c) => c[0] === "/api/v1/compliance/expiry-items/cei_1/renewal");
    expect(call?.[1]).toMatchObject({ valid_to: "2027-09-30" });
    expect(Object.keys(call?.[1] ?? {})).toContain("idempotency_key");
  });
});

// 第十八批 AF 段 198-R5：扫描入口不读 operator_note，契约删字段；「操作备注」框只供扫描使用，删框并停发。
// 第十八批 AN 段 258-R1：基准日留空由后端按当天、操作人取登录人，请求体不带 operator_user_id。
describe("ComplianceRemindersPage 扫描生成提醒停发操作备注", () => {
  it("扫描表单不再有「操作备注」框，请求体不含 operator_note", async () => {
    const post = vi.fn().mockResolvedValue({ generatedCount: 0 });
    renderPage(makeApi(undefined, post));
    await waitFor(() => expect(screen.queryByTestId("compliance-scan")).not.toBeNull());
    expect(screen.queryByTestId("compliance-scan-note")).toBeNull();
    expect(screen.getByTestId("compliance-scan-form").textContent).not.toContain("操作备注");

    fireEvent.click(screen.getByTestId("compliance-scan"));

    await waitFor(() => expect(post.mock.calls.some((call) => call[0] === "/api/v1/compliance/reminders/scan")).toBe(true));
    const call = post.mock.calls.find((c) => c[0] === "/api/v1/compliance/reminders/scan");
    expect(call?.[1]).not.toHaveProperty("operator_note");
    expect(call?.[1]).not.toHaveProperty("operator_user_id");
    expect(call?.[1]).toMatchObject({ default_lookahead_days: 30 });
  });
});

// 第十八批 AN 段第 258 条 258-R2、258-R3（PGM:531「管理证照、资质、保险和合同关键日期的到期预警与到期阻断……」；PGM:287「……枚举取值……
// 必须全部为中文……」）：真实页面经真实客户端，只桩网络层，响应按后端蛇形键。日期类型按后端六类闭集；合同关键日期商户由合同带出、
// 证照主体即所选商户，责任人都取登录人。
describe("ComplianceRemindersPage 补录合同关键日期与证照按后端闭集与必填项", () => {
  afterEach(() => vi.unstubAllGlobals());

  const MERCHANTS = [{ id: "mer_a", merchant_name: "星光酒吧" }, { id: "mer_b", merchant_name: "云端餐厅" }];
  const KEY_DATE = { id: "ckd_1", contract_id: "ct_1", merchant_id: "mer_a", date_type: "contract_end", title: "合同期满",
    due_date: "2027-01-31", status: "active", source_type: "manual", human_confirmed: true };

  function renderReal(posts: Array<{ url: string; body: Record<string, unknown> }>) {
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      let data: unknown = { items: [], page: 1, page_size: 50, total: 0 };
      if ((init?.method ?? "GET").toUpperCase() === "POST") {
        posts.push({ url, body: JSON.parse(String(init?.body)) as Record<string, unknown> });
        data = { id: "new_1" };
      } else if (url.includes("/api/v1/platform/merchants")) {
        data = { items: MERCHANTS, page: 1, page_size: 500, total: 2 };
      } else if (url.includes("/api/v1/compliance/contract-key-dates")) {
        data = { items: [KEY_DATE], page: 1, page_size: 50, total: 1 };
      }
      return Promise.resolve(new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }),
        { status: 200, headers: { "content-type": "application/json" } }));
    }));
    const setGlobalError = vi.fn();
    render(<ComplianceRemindersPage api={new AdminApi()} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={setGlobalError} effectivePermissions={ADMIN_PERMS} />);
    return setGlobalError;
  }

  it("合同关键日期：列表与下拉按后端七类显示中文；不填到期日拦截；提交带登录人为责任人、不带商户", async () => {
    const posts: Array<{ url: string; body: Record<string, unknown> }> = [];
    renderReal(posts);
    await waitFor(() => expect(screen.queryByTestId("compliance-key-date-row-ckd_1")?.textContent ?? "").toContain("合同到期"));
    fireEvent.click(screen.getByTestId("compliance-key-date-create-open"));
    const options = Array.from(screen.getByTestId("compliance-key-date-type").querySelectorAll("option")).map((o) => o.textContent);
    expect(options).toEqual(["合同开始", "合同到期", "续约通知", "押金退还", "免租期结束", "装修截止日", "其他"]);

    fireEvent.change(screen.getByTestId("compliance-key-date-contract"), { target: { value: "ct_1" } });
    fireEvent.change(screen.getByTestId("compliance-key-date-title"), { target: { value: "续约提醒" } });
    fireEvent.click(screen.getByTestId("compliance-key-date-guided-next"));
    await waitFor(() => expect(screen.queryByTestId("compliance-key-date-guided-error")?.textContent ?? "").toContain("关联合同、标题、到期日必填"));
    expect(screen.queryByTestId("compliance-key-date-create")).toBeNull();

    fireEvent.change(screen.getByTestId("compliance-key-date-due"), { target: { value: "2027-01-31" } });
    fireEvent.click(screen.getByTestId("compliance-key-date-guided-next"));
    fireEvent.click(screen.getByTestId("compliance-key-date-create"));
    await waitFor(() => expect(posts).toHaveLength(1));
    expect(posts[0]!.url).toContain("/api/v1/compliance/contract-key-dates");
    expect(posts[0]!.body).toMatchObject({ contract_id: "ct_1", title: "续约提醒", date_type: "renewal_notice", due_date: "2027-01-31",
      owner_user_id: "u1", source_type: "manual", human_confirmed: true });
    expect(posts[0]!.body).not.toHaveProperty("merchant_id");
  });

  // 第十八批 DB 段 440-R3（第十八批裁决 103 问 2「提前量按类型单独配」）：类型配置表含装修截止日，宽限不适用、只配预警三项。
  it("类型配置含装修截止日、宽限不适用", async () => {
    const puts: Array<{ url: string; body: Record<string, unknown> }> = [];
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      let data: unknown = { items: [], page: 1, page_size: 50, total: 0 };
      if ((init?.method ?? "GET").toUpperCase() === "PUT") {
        puts.push({ url, body: JSON.parse(String(init?.body)) as Record<string, unknown> });
        data = {};
      } else if (url.includes("/api/v1/compliance/item-type-configs")) {
        data = [...TYPES, "fitout_deadline"].map((item_type) => ({ item_type, grace_days: null, grace_min_days: null, grace_max_days: null,
          warning_months: 3, warning_min_months: null, warning_max_months: null }));
      }
      return Promise.resolve(new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }),
        { status: 200, headers: { "content-type": "application/json" } }));
    }));
    render(<ComplianceRemindersPage api={new AdminApi()} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
    await waitFor(() => expect(screen.queryByTestId("compliance-type-config-row-fitout_deadline")?.textContent ?? "").toContain("装修截止日"));
    expect(screen.getByTestId("compliance-type-config-row-fitout_deadline").textContent).toContain("不适用");
    expect(screen.getByTestId("compliance-type-config-table").querySelector("thead th")?.textContent).toBe("类型");
    fireEvent.click(screen.getByTestId("compliance-type-config-edit-fitout_deadline"));
    expect(screen.queryByTestId("compliance-type-config-grace-days")).toBeNull();
    fireEvent.change(screen.getByTestId("compliance-type-config-warning-months"), { target: { value: "2" } });
    fireEvent.change(screen.getByTestId("compliance-type-config-warning-min-months"), { target: { value: "1" } });
    fireEvent.change(screen.getByTestId("compliance-type-config-warning-max-months"), { target: { value: "6" } });
    fireEvent.click(screen.getByTestId("compliance-type-config-submit"));
    await waitFor(() => expect(puts).toHaveLength(1));
    expect(puts[0]!.url).toContain("/api/v1/compliance/item-type-configs/fitout_deadline");
    expect(puts[0]!.body).toMatchObject({ grace_days: null, grace_min_days: null, grace_max_days: null,
      warning_months: 2, warning_min_months: 1, warning_max_months: 6 });
  });

  it("证照：下拉列出商户；未选商户不发请求并提示；选商户后主体与商户都是所选商户、责任人为登录人", async () => {
    const posts: Array<{ url: string; body: Record<string, unknown> }> = [];
    const setGlobalError = renderReal(posts);
    await waitFor(() => {
      const merchantSelect = screen.queryByTestId("compliance-expiry-merchant")?.textContent ?? "";
      expect(merchantSelect).toContain("星光酒吧");
      expect(merchantSelect).toContain("云端餐厅");
    });

    fireEvent.change(screen.getByTestId("compliance-expiry-name"), { target: { value: "营业执照" } });
    fireEvent.change(screen.getByTestId("compliance-expiry-valid-to"), { target: { value: "2027-06-30" } });
    fireEvent.click(screen.getByTestId("compliance-expiry-create"));
    expect(setGlobalError).toHaveBeenCalledWith("商户、证照名称、有效期止必填");
    expect(posts).toHaveLength(0);

    fireEvent.change(screen.getByTestId("compliance-expiry-merchant"), { target: { value: "mer_b" } });
    fireEvent.click(screen.getByTestId("compliance-expiry-create"));
    await waitFor(() => expect(posts).toHaveLength(1));
    expect(posts[0]!.url).toContain("/api/v1/compliance/expiry-items");
    expect(posts[0]!.body).toMatchObject({ subject_type: "merchant", subject_id: "mer_b", merchant_id: "mer_b", item_type: "business_license",
      item_name: "营业执照", valid_to: "2027-06-30", owner_user_id: "u1", source_type: "manual", human_confirmed: true });
  });
});

// 第十八批 EM 段 592-R1（PGM:287 全中文；已-15 写名称不写编号）、676-R2（操作员 2026-12-01「他不需要任何人批准，可以直接操作。」）：
// 真实页面经真实客户端，只桩网络层，响应按后端蛇形键。
describe("ComplianceRemindersPage 提醒来源中文与最高权限直接给宽限期", () => {
  afterEach(() => vi.unstubAllGlobals());

  const MASTER = { id: "usr_master_authority", username: "master-authority", accountType: "master_authority" };
  const shift = (days: number) => new Intl.DateTimeFormat("en-CA", { timeZone: "Asia/Shanghai" }).format(new Date(Date.now() + days * 86_400_000));
  const license = (id: string, more: Record<string, unknown>) => ({ id, item_type: "business_license", item_name: "营业执照", valid_to: shift(-1),
    status: "active", expiry_action: "block_operation", source_type: "manual", grace_status: null, grace_until: null, ...more });
  const reminder = (id: string, source_type: string, source_id: string) => ({ id, source_type, source_id, reminder_type: "upcoming",
    due_date: "2027-01-31", severity: "medium", status: "open", message: "即将到期" });

  /** lists 按接口尾段给数据；值为 null 时该清单返回 403（没有查看权限）。 */
  function renderWith(lists: Record<string, unknown[] | null>, user = { id: "u1", username: "admin", accountType: "platform_admin" },
    postReply = () => new Response(JSON.stringify({ success: true, code: "OK", message: "success", data: {} }), { status: 200, headers: { "content-type": "application/json" } })) {
    const posts: Array<{ url: string; body: Record<string, unknown> }> = [];
    const fetchMock = vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if ((init?.method ?? "GET").toUpperCase() === "POST") {
        posts.push({ url, body: JSON.parse(String(init?.body)) as Record<string, unknown> });
        return Promise.resolve(postReply());
      }
      const items = lists[Object.keys(lists).find((name) => url.includes(name)) ?? ""];
      return Promise.resolve(items === null
        ? new Response(JSON.stringify({ success: false, code: "FORBIDDEN", message: "无权查看" }), { status: 403, headers: { "content-type": "application/json" } })
        : new Response(JSON.stringify({ success: true, code: "OK", message: "success", data: { items: items ?? [], page: 1, page_size: 50, total: items?.length ?? 0 } }),
          { status: 200, headers: { "content-type": "application/json" } }));
    });
    vi.stubGlobal("fetch", fetchMock);
    render(<ComplianceRemindersPage api={new AdminApi()} user={user} setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
    return { posts, listReads: () => fetchMock.mock.calls.filter((call) => String(call[0]).includes("/expiry-items") && (call[1]?.method ?? "GET") === "GET").length };
  }
  const REMINDERS = [reminder("rem_date", "contract_key_date", "ckd_9"), reminder("rem_item", "compliance_expiry_item", "cei_9")];

  function drawerText(rowTestId: string): string {
    fireEvent.click(screen.getByTestId(rowTestId));
    const text = screen.getByTestId("row-detail-drawer").textContent ?? "";
    fireEvent.keyDown(window, { key: "Escape" });
    return text;
  }

  it("提醒详情的来源写「合同关键日期：标题」「合规证照：证照名称」，关键日期与证照来源都是中文", async () => {
    renderWith({
      "/compliance/reminders": REMINDERS,
      "/contract-key-dates": ["contract", "ai_suggestion", "imported"].map((source_type, index) => ({ id: index ? `ckd_${index}` : "ckd_9", title: "装修截止日",
        date_type: "fitout_deadline", due_date: "2027-01-31", status: "active", source_type })),
      "/expiry-items": [license("cei_9", { item_name: "食品经营许可证" })],
    });
    await waitFor(() => expect(screen.queryByTestId("compliance-reminder-count")?.textContent).toBe("2"));
    const date = drawerText("compliance-reminder-row-rem_date");
    expect(date).toContain("合同关键日期：装修截止日");
    expect(date).not.toMatch(/contract_key_date|ckd_/);
    const item = drawerText("compliance-reminder-row-rem_item");
    expect(item).toContain("合规证照：食品经营许可证");
    expect(item).not.toMatch(/compliance_expiry_item|cei_/);
    expect(drawerText("compliance-key-date-row-ckd_9")).toContain("合同派生");
    expect(screen.getByTestId("compliance-key-dates-table").textContent).toContain("智能识别建议");
    expect(screen.getByTestId("compliance-key-dates-table").textContent).toContain("批量导入");
  });

  it("没有关键日期、证照清单的查看权限时，来源只写类型、不写编号", async () => {
    renderWith({ "/compliance/reminders": REMINDERS, "/contract-key-dates": null, "/expiry-items": null });
    await waitFor(() => expect(screen.queryByTestId("compliance-reminder-count")?.textContent).toBe("2"));
    expect(drawerText("compliance-reminder-row-rem_date")).toMatch(/来源合同关键日期(?!：)/);
    expect(drawerText("compliance-reminder-row-rem_item")).toMatch(/来源合规证照(?!：)/);
  });

  const GRACE_LISTS = {
    "/item-type-configs": [{ item_type: "business_license", grace_days: 15, grace_min_days: 1, grace_max_days: 60 }, { item_type: "custom", grace_days: null }],
    "/expiry-items": [license("ok", {}), license("rejected", { grace_status: "rejected" }), license("today", { valid_to: shift(0) }),
      license("unset", { item_type: "custom" }), license("pending", { grace_status: "pending_review", grace_until: shift(14) }),
      license("used", { grace_status: "approved", grace_until: "2027-01-15" }), license("late", { valid_to: shift(-16) }), license("archived", { status: "archived" })],
  };
  const grantable = () => GRACE_LISTS["/expiry-items"].map((row) => row.id).filter((id) => screen.queryByTestId(`compliance-expiry-grant-${id}`));

  it("最高权限：只有已到期、已配宽限、窗口内、没在审也没批过的在用证照出「给宽限期」；填理由提交即生效并刷新", async () => {
    const { posts, listReads } = renderWith(GRACE_LISTS, MASTER);
    await waitFor(() => expect(grantable()).toEqual(["ok", "rejected"]));
    expect(drawerText("compliance-expiry-row-pending")).toContain("宽限期审批中");
    expect(drawerText("compliance-expiry-row-used")).toContain("宽限期已批准（至 2027年1月15日）");
    expect(drawerText("compliance-expiry-row-rejected")).toContain("宽限期已驳回");
    expect(drawerText("compliance-expiry-row-ok")).toContain("宽限期未申请");

    fireEvent.click(screen.getByTestId("compliance-expiry-grant-ok"));
    expect(screen.getByTestId("compliance-grant").textContent).toContain(`提交即生效，宽限至 ${cnDate(shift(14))}`);
    fireEvent.click(screen.getByTestId("compliance-grant-submit"));
    expect(screen.getByTestId("compliance-grant").textContent).toContain("请填写理由");
    expect(posts).toHaveLength(0);
    const before = listReads();
    fireEvent.change(screen.getByTestId("compliance-grant-reason"), { target: { value: "新证在办" } });
    fireEvent.click(screen.getByTestId("compliance-grant-submit"));
    await waitFor(() => expect(listReads()).toBeGreaterThan(before));
    expect(posts).toHaveLength(1);
    expect(posts[0]!.url).toContain("/api/v1/compliance/expiry-items/ok/grace-requests");
    expect(posts[0]!.body).toMatchObject({ reason: "新证在办" });
    expect(posts[0]!.body).toHaveProperty("idempotency_key");
    expect(screen.queryByTestId("compliance-grant")).toBeNull();
  });

  it("证照表与「给宽限期」弹窗写明是哪家店；查不到名称写「未知商户」、不写编号", async () => {
    renderWith({ ...GRACE_LISTS, "/platform/merchants": [{ id: "mer_a", merchant_name: "星光酒吧" }],
      "/expiry-items": [license("ok", { merchant_id: "mer_a" }), license("gone", { merchant_id: "mer_x" })] }, MASTER);
    await waitFor(() => expect(screen.queryByTestId("compliance-expiry-row-ok")?.textContent ?? "").toContain("星光酒吧"));
    expect(screen.getByTestId("compliance-expiry-items-table").querySelector("thead th")?.textContent).toBe("商户");
    expect(screen.getByTestId("compliance-expiry-row-gone").textContent).toContain("未知商户");
    expect(screen.getByTestId("compliance-expiry-row-gone").textContent).not.toContain("mer_x");

    fireEvent.click(screen.getByTestId("compliance-expiry-grant-ok"));
    expect(screen.queryByText("给宽限期 · 星光酒吧 · 营业执照")).not.toBeNull();
    fireEvent.click(screen.getByTestId("compliance-grant-cancel"));
    fireEvent.click(screen.getByTestId("compliance-expiry-grant-gone"));
    expect(screen.queryByText("给宽限期 · 未知商户 · 营业执照")).not.toBeNull();
  });

  it("后端拒绝时弹窗内显示中文原因；平台管理员看不到「给宽限期」", async () => {
    renderWith(GRACE_LISTS, MASTER, () => new Response(JSON.stringify({ success: false, code: "CONFLICT", detail_code: "GRACE_REQUEST_PENDING",
      message: "宽限期申请正在最高权限审批中" }), { status: 409, headers: { "content-type": "application/json" } }));
    await waitFor(() => expect(grantable()).toEqual(["ok", "rejected"]));
    fireEvent.click(screen.getByTestId("compliance-expiry-grant-ok"));
    fireEvent.change(screen.getByTestId("compliance-grant-reason"), { target: { value: "新证在办" } });
    fireEvent.click(screen.getByTestId("compliance-grant-submit"));
    await waitFor(() => expect(screen.getByTestId("compliance-grant").textContent).toContain("宽限期申请正在最高权限审批中"));
    cleanup();

    renderWith(GRACE_LISTS);
    await waitFor(() => expect(screen.queryByTestId("compliance-expiry-row-ok")).not.toBeNull());
    expect(grantable()).toEqual([]);
  });
});
