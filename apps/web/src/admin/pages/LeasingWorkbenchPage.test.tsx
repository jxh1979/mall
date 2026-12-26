// 文件版本：V0.13
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { LeasingWorkbenchPage } from "./LeasingWorkbenchPage";
import { formatActionResult } from "../components/ActionResultView";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// M724：后端线索列表一律返回脱敏号码（治理地图第 871 行），桩数据照此。
const LEADS = [
  { id: "l-1", contact_name: "张经理", contact_phone: "138****0001", source: "exhibition", intended_business_type: "retail", intended_space_id: "space-1", owner_user_id: "staff_sales", status: "following_up", last_follow_up_at: "2026-06-20T09:15:00Z" },
  { id: "l-2", contact_name: "李经理", contact_phone: "138****0002", source: "referral", intended_business_type: "catering", owner_user_id: "staff_sales", status: "signed" },
];
const INTENTS = [
  { id: "in-1", lead_id: "l-1", stage: "negotiation", intended_space_id: "space-1", last_stage_change_at: "2026-06-25T10:00:00Z" },
];
const BRANDS = [
  { id: "br-1", brand_name: "示例品牌", brand_type: "intentional", business_type: "retail", blacklist_reason: "" },
];
const FOLLOW_UPS = [
  { id: "fu-1", ref_type: "lead", ref_id: "l-1", method: "phone", content: "已沟通", next_plan_at: "2026-07-10" },
];
// 后端 /leasing/leads/follow-up-due 的返回：超过约定天数没跟进的线索（天数口径在后端，前端不复刻）。
const DUE_LEADS = [LEADS[0]];

function envelope(items: unknown[]): Response {
  return new Response(
    JSON.stringify({ success: true, code: "OK", message: "success", data: { items, page: 1, page_size: 50, total: items.length } }),
    { status: 200, headers: { "content-type": "application/json" } },
  );
}

// M724 查看完整号码接口的默认应答：只含这一条线索的编号与完整号码。
function fullPhone(): Response {
  return new Response(
    JSON.stringify({ success: true, code: "OK", message: "success", data: { lead_id: "l-1", contact_phone: "13800000001" } }),
    { status: 200, headers: { "content-type": "application/json" } },
  );
}

function makeApi(contactPhone: () => Response = fullPhone): AdminApi {
  vi.stubGlobal(
    "fetch",
    vi.fn().mockImplementation((input: RequestInfo | URL) => {
      const url = String(input);
      // M724 查看完整号码：路径以 /leasing/leads 开头，先于线索列表分支匹配。
      if (url.includes("/contact-phone")) return Promise.resolve(contactPhone());
      // 到期待跟进：后端独立端点，先于 /leasing/leads 匹配（前者是后者的前缀）。
      if (url.includes("/leasing/leads/follow-up-due")) return Promise.resolve(envelope(DUE_LEADS));
      if (url.includes("/leasing/leads")) return Promise.resolve(envelope(LEADS));
      if (url.includes("/leasing/intents")) return Promise.resolve(envelope(INTENTS));
      if (url.includes("/leasing/brands")) return Promise.resolve(envelope(BRANDS));
      if (url.includes("/leasing/follow-ups")) return Promise.resolve(envelope(FOLLOW_UPS));
      return Promise.resolve(envelope([]));
    }),
  );
  return new AdminApi("test-token");
}

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

// 中文日期选择器：无值时打开到兜底年月（组件不读环境时钟），点某日即取值并收起。
function pickDay(testId: string, day: string) {
  const trigger = screen.getByTestId(testId);
  fireEvent.click(trigger);
  fireEvent.click(within(trigger.parentElement as HTMLElement).getByRole("button", { name: day }));
}

function renderPage(overrides: Partial<AdminPageProps> = {}, contactPhone?: () => Response) {
  const fullProps: AdminPageProps = {
    api: makeApi(contactPhone),
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS,
    ...overrides,
  };
  render(<LeasingWorkbenchPage {...fullProps} />);
}

// 第十八批 E 段第 19 条（治理地图第 659 行「角色能查看哪些项目，持有这类角色的员工就能在哪些项目新建记录」）：
// 能看到本人项目以外的项目时，新建线索、录入品牌两个弹窗各出现「所属项目」，选了才提交 project_id；只看得到本人项目时不显示。
// 18G 同根补扫：角色只勾了 B、只看得到 B 一个（不是本人项目 A）时也显示（修复前不显示、落本人项目 A 被 403）。
describe("LeasingWorkbenchPage 新建线索与品牌选所属项目", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/leasing/workbench");
  });

  const TWO_PROJECTS = [{ id: "p-1", name: "项目一", status: "active" }, { id: "p-2", name: "项目二", status: "active" }];

  function renderWithProjects(projects: unknown[], organizationId?: string) {
    const api = makeApi();
    const fetchMock = globalThis.fetch as ReturnType<typeof vi.fn>;
    const fallback = fetchMock.getMockImplementation() as (input: RequestInfo | URL, init?: RequestInit) => Promise<Response>;
    fetchMock.mockImplementation((input: RequestInfo | URL, init?: RequestInit) =>
      String(input).includes("/platform/projects") ? Promise.resolve(envelope(projects)) : fallback(input, init));
    render(<LeasingWorkbenchPage api={api} user={organizationId ? { id: "u2", username: "staff", accountType: "staff", organizationId } : { id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
  }

  function postBody(path: string): Record<string, unknown> {
    const fetchMock = globalThis.fetch as ReturnType<typeof vi.fn>;
    const call = fetchMock.mock.calls.find(([url, init]) => (init as RequestInit | undefined)?.method === "POST" && String(url).endsWith(path));
    return JSON.parse(String((call![1] as RequestInit).body)) as Record<string, unknown>;
  }

  it("录入品牌：选了「所属项目」按 project_id 提交", async () => {
    renderWithProjects(TWO_PROJECTS);
    await waitFor(() => expect(screen.getByTestId("leasing-brand-create-open")).toBeTruthy());
    fireEvent.click(screen.getByTestId("leasing-brand-create-open"));
    await waitFor(() => expect(screen.queryByTestId("leasing-brand-project")).not.toBeNull());
    fireEvent.change(screen.getByTestId("leasing-brand-name"), { target: { value: "跨项目品牌" } });
    fireEvent.change(screen.getByTestId("leasing-brand-project"), { target: { value: "p-2" } });
    fireEvent.click(screen.getByTestId("leasing-brand-flow-next"));
    fireEvent.click(screen.getByTestId("leasing-brand-create"));
    await waitFor(() => expect(postBody("/api/v1/leasing/brands").project_id).toBe("p-2"));
  });

  it("新建线索：选了「所属项目」按 project_id 提交", async () => {
    renderWithProjects(TWO_PROJECTS);
    await waitFor(() => expect(screen.getByTestId("leasing-lead-create-open")).toBeTruthy());
    fireEvent.click(screen.getByTestId("leasing-lead-create-open"));
    await waitFor(() => expect(screen.queryByTestId("leasing-lead-project")).not.toBeNull());
    fireEvent.change(screen.getByTestId("leasing-lead-contact-name"), { target: { value: "王经理" } });
    fireEvent.change(screen.getByTestId("leasing-lead-project"), { target: { value: "p-2" } });
    fireEvent.change(screen.getByTestId("leasing-lead-business-type"), { target: { value: "retail" } });
    fireEvent.click(screen.getByTestId("leasing-lead-flow-next"));
    fireEvent.click(screen.getByTestId("leasing-lead-create"));
    await waitFor(() => expect(postBody("/api/v1/leasing/leads").project_id).toBe("p-2"));
  });

  it("只看得到一个且不是本人项目：录入品牌出现「所属项目」，选 B 按 project_id 提交", async () => {
    renderWithProjects([TWO_PROJECTS[1]], "p-1");
    await waitFor(() => expect(screen.getByTestId("leasing-brand-create-open")).toBeTruthy());
    fireEvent.click(screen.getByTestId("leasing-brand-create-open"));
    await waitFor(() => expect(screen.queryByTestId("leasing-brand-project")).not.toBeNull());
    fireEvent.change(screen.getByTestId("leasing-brand-name"), { target: { value: "跨项目品牌" } });
    fireEvent.change(screen.getByTestId("leasing-brand-project"), { target: { value: "p-2" } });
    fireEvent.click(screen.getByTestId("leasing-brand-flow-next"));
    fireEvent.click(screen.getByTestId("leasing-brand-create"));
    await waitFor(() => expect(postBody("/api/v1/leasing/brands").project_id).toBe("p-2"));
  });

  it("只看得到一个且不是本人项目：新建线索出现「所属项目」，选 B 按 project_id 提交", async () => {
    renderWithProjects([TWO_PROJECTS[1]], "p-1");
    await waitFor(() => expect(screen.getByTestId("leasing-lead-create-open")).toBeTruthy());
    fireEvent.click(screen.getByTestId("leasing-lead-create-open"));
    await waitFor(() => expect(screen.queryByTestId("leasing-lead-project")).not.toBeNull());
    fireEvent.change(screen.getByTestId("leasing-lead-contact-name"), { target: { value: "王经理" } });
    fireEvent.change(screen.getByTestId("leasing-lead-project"), { target: { value: "p-2" } });
    fireEvent.change(screen.getByTestId("leasing-lead-business-type"), { target: { value: "retail" } });
    fireEvent.click(screen.getByTestId("leasing-lead-flow-next"));
    fireEvent.click(screen.getByTestId("leasing-lead-create"));
    await waitFor(() => expect(postBody("/api/v1/leasing/leads").project_id).toBe("p-2"));
  });

  // 第 1117 条 1117-R3（ENUM:195「每个商户必须归入一种业态」；PGM:502 签约转商户自动带入意向业态）：页面不替人默认业态。
  it("新建线索：意向业态不预选，没选不能往下走、不发请求；选酒吧按 bar 提交", async () => {
    renderWithProjects([]);
    await waitFor(() => expect(screen.queryByTestId("leasing-lead-create-open")).not.toBeNull());
    fireEvent.click(screen.getByTestId("leasing-lead-create-open"));
    await waitFor(() => expect((screen.queryByTestId("leasing-lead-business-type") as HTMLSelectElement | null)?.value).toBe(""));
    fireEvent.change(screen.getByTestId("leasing-lead-contact-name"), { target: { value: "王经理" } });
    fireEvent.click(screen.getByTestId("leasing-lead-flow-next"));
    await waitFor(() => expect(screen.queryByTestId("leasing-lead-flow-error")?.textContent ?? "").toContain("意向业态"));
    expect(screen.queryByTestId("leasing-lead-create")).toBeNull();
    fireEvent.change(screen.getByTestId("leasing-lead-business-type"), { target: { value: "bar" } });
    fireEvent.click(screen.getByTestId("leasing-lead-flow-next"));
    fireEvent.click(screen.getByTestId("leasing-lead-create"));
    await waitFor(() => expect(postBody("/api/v1/leasing/leads").intended_business_type).toBe("bar"));
    await waitFor(() => expect(screen.queryByTestId("leasing-lead-flow")).toBeNull());
    fireEvent.click(screen.getByTestId("leasing-lead-create-open"));
    await waitFor(() => expect((screen.queryByTestId("leasing-lead-business-type") as HTMLSelectElement | null)?.value).toBe(""));
  });

  it("只看得到本人项目：两个弹窗都不显示「所属项目」", async () => {
    renderWithProjects([TWO_PROJECTS[0]], "p-1");
    await waitFor(() => expect(screen.getByTestId("leasing-brand-create-open")).toBeTruthy());
    fireEvent.click(screen.getByTestId("leasing-brand-create-open"));
    expect(screen.queryByTestId("leasing-brand-project")).toBeNull();
    fireEvent.click(screen.getByTestId("leasing-brand-flow-cancel"));
    fireEvent.click(screen.getByTestId("leasing-lead-create-open"));
    expect(screen.queryByTestId("leasing-lead-project")).toBeNull();
  });
});

describe("LeasingWorkbenchPage KPI 聚焦视图", () => {
  it("已签线索禁止人工回退和再次转意向，仍可正常跟进", async () => {
    renderPage();
    // 列表到达后默认选中首行 l-1 在被动 effect 里补做：先等它落定再点 l-2，否则补跑的 effect 会把刚做的选择改回 l-1（全量负载下偶发）。
    await waitFor(() => expect((screen.getByTestId("leasing-lead-select-l-1") as HTMLInputElement).checked).toBe(true));
    fireEvent.click(screen.getByTestId("leasing-lead-select-l-2"));
    await waitFor(() => expect((screen.getByTestId("leasing-intent-create") as HTMLButtonElement).disabled).toBe(true));
    expect((screen.getByTestId("leasing-lead-status-update") as HTMLButtonElement).disabled).toBe(true);
    expect((screen.getByTestId("leasing-follow-add") as HTMLButtonElement).disabled).toBe(false);
    expect(screen.getByTestId("leasing-lead-status").querySelector('option[value="signed"]')).toBeNull();
    fireEvent.click(screen.getByTestId("leasing-lead-select-l-1"));
    expect((screen.getByTestId("leasing-intent-create") as HTMLButtonElement).disabled).toBe(false);
  });

  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/leasing/workbench");
  });

  it("点“跟进中”数字 → URL 带 ?kpi=leads&subset=following，聚焦只剩跟进中线索", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("leasing-kpi-following")).toBeTruthy());
    fireEvent.click(screen.getByTestId("leasing-kpi-following"));
    expect(window.location.search).toContain("kpi=leads");
    expect(window.location.search).toContain("subset=following");
    expect(screen.getByTestId("leasing-kpi-focus-banner").textContent).toContain("正在查看：跟进中线索（1）");
    expect(screen.getByTestId("leasing-lead-select-l-1")).toBeTruthy();
    expect(screen.queryByTestId("leasing-lead-select-l-2")).toBeNull();
    expect(screen.queryByTestId("leasing-summary")).toBeNull();
    expect(screen.queryByTestId("leasing-lead-create-open")).toBeNull();
    expect(screen.queryByTestId("leasing-intents-table")).toBeNull();
  });

  it("到期跟进提醒接进工作台：进页就看见提醒条，点进去只剩该跟进的线索", async () => {
    renderPage();
    // 一进工作台先看见提醒（不用点任何按钮）——这是「招商人员登录就能收到提醒」的证伪点。
    await waitFor(() => expect(screen.getByTestId("leasing-follow-up-due-banner")).toBeTruthy());
    expect(screen.getByTestId("leasing-follow-up-due-banner").textContent).toContain("有 1 条线索超过约定天数没跟进");
    expect(screen.getByTestId("leasing-kpi-due").textContent).toBe("1");

    fireEvent.click(screen.getByTestId("leasing-follow-up-due-open"));
    expect(window.location.search).toContain("subset=due");
    expect(screen.getByTestId("leasing-kpi-focus-banner").textContent).toContain("正在查看：该跟进的线索（1）");
    expect(screen.getByTestId("leasing-lead-select-l-1")).toBeTruthy();
    expect(screen.queryByTestId("leasing-lead-select-l-2")).toBeNull();
  });

  it("点“品牌库”数字 → 聚焦只剩品牌表", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("leasing-kpi-brands")).toBeTruthy());
    fireEvent.click(screen.getByTestId("leasing-kpi-brands"));
    expect(window.location.search).toContain("kpi=brands");
    expect(screen.getByTestId("leasing-kpi-focus-banner").textContent).toContain("正在查看：品牌库（1）");
    expect(screen.getByTestId("leasing-brands-table")).toBeTruthy();
    expect(screen.queryByTestId("leasing-leads-table")).toBeNull();
  });

  it("聚焦点「返回全部」→ 参数清除，恢复完整页面", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("leasing-kpi-intents")).toBeTruthy());
    fireEvent.click(screen.getByTestId("leasing-kpi-intents"));
    fireEvent.click(screen.getByTestId("leasing-kpi-focus-clear"));
    expect(window.location.search).not.toContain("kpi=");
    expect(screen.queryByTestId("leasing-kpi-focus-banner")).toBeNull();
    expect(screen.getByTestId("leasing-summary")).toBeTruthy();
    expect(screen.getByTestId("leasing-leads-table")).toBeTruthy();
    expect(screen.getByTestId("leasing-intents-table")).toBeTruthy();
    expect(screen.getByTestId("leasing-brands-table")).toBeTruthy();
  });

  it("带参直链进入 → 直接呈现聚焦视图（跟进中）", async () => {
    window.history.replaceState({}, "", "/admin/leasing/workbench?kpi=leads&subset=following");
    renderPage();
    await waitFor(() => expect(screen.getByTestId("leasing-kpi-focus-banner")).toBeTruthy());
    expect(screen.getByTestId("leasing-lead-select-l-1")).toBeTruthy();
    expect(screen.queryByTestId("leasing-lead-select-l-2")).toBeNull();
  });

  it("表格枚举列渲染中文，不含原始英文码", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("leasing-leads-table")).toBeTruthy());
    expect(screen.getByTestId("leasing-leads-table").textContent).toContain("展会"); // source exhibition
    expect(screen.getByTestId("leasing-leads-table").textContent).not.toContain("exhibition");
    expect(screen.getByTestId("leasing-intents-table").textContent).toContain("商务谈判"); // stage negotiation
    expect(screen.getByTestId("leasing-brands-table").textContent).toContain("意向品牌"); // brandType chain
    expect(screen.getByTestId("leasing-follow-ups-table").textContent).toContain("电话"); // method phone
    expect(screen.getByTestId("leasing-follow-ups-table").textContent).toContain("线索"); // refType lead
  });

  // 第 37 条（ENUM:248「招商线索状态 待跟进、跟进中、已转意向、洽谈中、已签约、已流失、已搁置」；
  // ENUM:249「招商意向阶段 初步接触、需求确认、方案报价、商务谈判、待签约」）：线索刚转意向即「初步接触」，不得出英文码。
  it("线索状态与意向阶段按 ENUM 原文：洽谈中、已流失、已搁置、初步接触", async () => {
    const api = makeApi();
    vi.mocked(fetch).mockImplementation((input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes("/leasing/leads/follow-up-due")) return Promise.resolve(envelope([]));
      if (url.includes("/leasing/leads")) return Promise.resolve(envelope([
        { ...LEADS[0], id: "l-n", status: "negotiating" }, { ...LEADS[0], id: "l-l", status: "lost" }, { ...LEADS[0], id: "l-h", status: "on_hold" },
      ]));
      if (url.includes("/leasing/intents")) return Promise.resolve(envelope([{ ...INTENTS[0], id: "in-0", stage: "initial_contact" }]));
      return Promise.resolve(envelope([]));
    });
    render(<LeasingWorkbenchPage api={api} user={{ id: "u1", username: "admin", accountType: "platform_admin" }} setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
    await waitFor(() => expect(screen.getByTestId("leasing-intents-table").textContent).toContain("初步接触"));
    expect(screen.getByTestId("leasing-intents-table").textContent).not.toContain("initial_contact");
    const leads = screen.getByTestId("leasing-leads-table").textContent ?? "";
    for (const text of ["洽谈中", "已流失", "已搁置"]) expect(leads).toContain(text);
    for (const text of ["谈判中", "暂缓"]) expect(leads).not.toContain(text);
    const options = Array.from(screen.getByTestId("leasing-lead-status").querySelectorAll("option")).map((o) => o.textContent);
    expect(options).toEqual(["跟进中", "已转意向", "洽谈中", "已流失", "已搁置"]);
  });

  // 复核修（ENUM:248「招商线索状态 ……已流失、已搁置」）：改线索状态后操作结果区同样按原文，
  // 不落到全局表的「暂缓」或终端设备丢失用的「已丢失」。
  it("改线索状态为已搁置、已流失后结果区按 ENUM 原文显示", async () => {
    const setActionResult = vi.fn();
    const api = makeApi();
    const base = vi.mocked(fetch).getMockImplementation()!;
    let nextStatus = "on_hold";
    vi.mocked(fetch).mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      if (String(input).includes("/leasing/leads/l-1/status")) {
        return Promise.resolve(new Response(
          JSON.stringify({ success: true, code: "OK", message: "success", data: { ...LEADS[0], status: nextStatus } }),
          { status: 200, headers: { "content-type": "application/json" } },
        ));
      }
      return base(input, init);
    });
    render(<LeasingWorkbenchPage api={api} user={{ id: "u1", username: "admin", accountType: "platform_admin" }} setActionResult={setActionResult} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
    await waitFor(() => expect(screen.getByTestId("leasing-lead-select-l-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("leasing-lead-select-l-1"));
    for (const [code, text, wrong] of [["on_hold", "已搁置", "暂缓"], ["lost", "已流失", "已丢失"]] as const) {
      nextStatus = code;
      setActionResult.mockClear();
      await waitFor(() => expect((screen.getByTestId("leasing-lead-status-update") as HTMLButtonElement).disabled).toBe(false));
      fireEvent.change(screen.getByTestId("leasing-lead-status"), { target: { value: code } });
      fireEvent.change(screen.getByTestId("leasing-lead-status-reason"), { target: { value: "品牌方暂停扩店" } });
      fireEvent.click(screen.getByTestId("leasing-lead-status-update"));
      await waitFor(() => expect(setActionResult).toHaveBeenCalledWith(expect.objectContaining({ action: "leasing_lead_status_changed" })));
      const shown = formatActionResult(setActionResult.mock.calls.find((call) => call[0]?.action === "leasing_lead_status_changed")![0]);
      expect(shown).toContain(text);
      expect(shown).not.toContain(wrong);
    }
  });
});

describe("LeasingWorkbenchPage 行明细抽屉 + 零英文", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/leasing/workbench");
  });

  it("点线索行 → 抽屉含该行值（来源中文、状态中文、最近跟进时间中文），Esc 关闭", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("leasing-lead-row-l-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("leasing-lead-row-l-1"));
    const drawer = screen.getByTestId("row-detail-drawer");
    expect(drawer.textContent).toContain("张经理");
    expect(drawer.textContent).toContain("展会"); // source exhibition
    expect(drawer.textContent).toContain("零售"); // business retail
    expect(drawer.textContent).toContain("2026年6月20日"); // lastFollowUpAt ISO → 中文
    expect(drawer.textContent).not.toContain("exhibition");
    expect(drawer.textContent).not.toContain("following_up");
    fireEvent.keyDown(window, { key: "Escape" });
    expect(screen.queryByTestId("row-detail-drawer")).toBeNull();
  });

  it("点线索行的单选框不触发抽屉（stopPropagation），只切换选中", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("leasing-lead-select-l-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("leasing-lead-select-l-1"));
    expect(screen.queryByTestId("row-detail-drawer")).toBeNull();
    expect((screen.getByTestId("leasing-lead-select-l-1") as HTMLInputElement).checked).toBe(true);
  });

  it("点意向行 → 抽屉阶段中文、阶段变更时间中文", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("leasing-intent-row-in-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("leasing-intent-row-in-1"));
    const drawer = screen.getByTestId("row-detail-drawer");
    expect(drawer.textContent).toContain("商务谈判"); // stage negotiation
    expect(drawer.textContent).toContain("2026年6月25日");
    expect(drawer.textContent).not.toContain("negotiation");
  });

  it("点品牌行 → 抽屉类型/业态中文", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("leasing-brand-row-br-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("leasing-brand-row-br-1"));
    const drawer = screen.getByTestId("row-detail-drawer");
    expect(drawer.textContent).toContain("意向品牌"); // brandType chain
    expect(drawer.textContent).toContain("零售"); // businessType retail
    expect(drawer.textContent).not.toContain("intentional");
  });

  it("点跟进行 → 抽屉方式/对象类型中文、下次计划时间中文", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("leasing-follow-up-row-fu-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("leasing-follow-up-row-fu-1"));
    const drawer = screen.getByTestId("row-detail-drawer");
    expect(drawer.textContent).toContain("电话"); // method phone
    expect(drawer.textContent).toContain("线索"); // refType lead
    expect(drawer.textContent).toContain("2026年7月10日"); // nextPlanAt → 中文
    expect(drawer.textContent).not.toContain("phone");
  });
});

// M724（治理地图第 871 行，操作员 2026-10-07 确认）：线索列表只显示脱敏号码；持明文手机号查看权限的人在某一条线索的
// 详情抽屉里点「查看完整号码」，只显示这一条的完整号码。
describe("LeasingWorkbenchPage 查看完整号码", () => {
  const PHONE_PERMS: EffectivePermissionsState = {
    status: "ready",
    value: { grants: ["leasing.lead.manage", "pii.contact_phone.view"], denies: [], wildcard: false },
  };

  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/leasing/workbench");
  });

  async function openLeadDrawer() {
    await waitFor(() => expect(screen.getByTestId("leasing-lead-row-l-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("leasing-lead-row-l-1"));
  }

  function contactPhoneCalls(): string[] {
    return vi.mocked(fetch).mock.calls.map(([url]) => String(url)).filter((url) => url.includes("/contact-phone"));
  }

  it("没有明文手机号查看权限的人：抽屉里是脱敏号码，看不到「查看完整号码」按钮", async () => {
    renderPage({ effectivePermissions: { status: "ready", value: { grants: ["leasing.lead.manage"], denies: [], wildcard: false } } });
    await openLeadDrawer();
    expect(screen.getByTestId("leasing-lead-phone-value").textContent).toBe("138****0001");
    expect(screen.queryByTestId("leasing-lead-phone-reveal")).toBeNull();
    expect(contactPhoneCalls()).toHaveLength(0);
  });

  it("有权限的人点「查看完整号码」→ 抽屉显示这一条的完整号码，表格行仍是脱敏号码，只调一次查看接口并重读本人权限；关抽屉即清", async () => {
    const refreshEffectivePermissions = vi.fn().mockResolvedValue({ grants: ["leasing.lead.manage"], denies: [], wildcard: false });
    renderPage({ effectivePermissions: PHONE_PERMS, refreshEffectivePermissions });
    await openLeadDrawer();
    expect(screen.getByTestId("leasing-lead-phone-value").textContent).toBe("138****0001");
    expect(screen.getByTestId("leasing-lead-phone-reveal").textContent).toBe("查看完整号码");

    fireEvent.click(screen.getByTestId("leasing-lead-phone-reveal"));
    await waitFor(() => expect(screen.getByTestId("leasing-lead-phone-value").textContent).toBe("13800000001"));
    expect(screen.getByTestId("leasing-lead-row-l-1").textContent).toContain("138****0001");
    expect(screen.getByTestId("leasing-lead-row-l-1").textContent).not.toContain("13800000001");
    expect(contactPhoneCalls()).toHaveLength(1);
    expect(contactPhoneCalls()[0]).toContain("/api/v1/leasing/leads/l-1/contact-phone");
    await waitFor(() => expect(refreshEffectivePermissions).toHaveBeenCalledTimes(1));

    // 关抽屉再打开：完整号码已清，回到脱敏号码。
    fireEvent.keyDown(window, { key: "Escape" });
    expect(screen.queryByTestId("row-detail-drawer")).toBeNull();
    fireEvent.click(screen.getByTestId("leasing-lead-row-l-1"));
    expect(screen.getByTestId("leasing-lead-phone-value").textContent).toBe("138****0001");
  });

  it("查看接口报 403 → 抽屉里显示中文报错，号码仍是脱敏，整页不报错", async () => {
    const setGlobalError = vi.fn();
    renderPage({ effectivePermissions: PHONE_PERMS, setGlobalError }, () => new Response(
      JSON.stringify({ success: false, code: "FORBIDDEN", detail_code: "PERMISSION_DENIED", message: "没有操作权限：pii.contact_phone.view" }),
      { status: 403, headers: { "content-type": "application/json" } },
    ));
    await openLeadDrawer();
    fireEvent.click(screen.getByTestId("leasing-lead-phone-reveal"));
    await waitFor(() => expect(screen.getByTestId("leasing-lead-phone-error").textContent).toBe("当前账号无权进行此操作"));
    expect(screen.getByTestId("leasing-lead-phone-value").textContent).toBe("138****0001");
    expect(setGlobalError).not.toHaveBeenCalledWith(expect.any(String));
  });
});

// 第三轮裁决第 1 条「纯提成合同的押金由招商按合同约定金额直接录入，不走月数公式，但不得为零」：选中纯提成意向（rent_terms.rentBillingMode=turnover_only）
// 时招商签约表单才出「押金（元）」，未填或为零拦下不发签约，填后随签约提交约定押金（分）。
describe("LeasingWorkbenchPage 纯提成签约押金", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("选中纯提成意向才出「押金（元）」，未填拦下不签，填后随签约提交 deposit_cent", async () => {
    const posts: Array<{ url: string; body: Record<string, unknown> }> = [];
    const intents = [
      { id: "in-fix", lead_id: "l-1", stage: "pending_signing", intended_space_id: "sp-1", rent_terms: { rentBillingMode: "fixed_only", baseRentCent: 100000 } },
      { id: "in-tov", lead_id: "l-1", stage: "pending_signing", intended_space_id: "sp-1", rent_terms: { rentBillingMode: "turnover_only" } },
    ];
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (init?.method === "POST") {
        posts.push({ url, body: JSON.parse(String(init.body ?? "{}")) as Record<string, unknown> });
        return Promise.resolve(envelope([]));
      }
      if (url.includes("/leasing/leads")) return Promise.resolve(envelope(LEADS));
      if (url.includes("/leasing/intents")) return Promise.resolve(envelope(intents));
      if (url.includes("/platform/merchants")) return Promise.resolve(envelope([{ id: "mch-1", merchant_name: "测试商户" }]));
      if (url.includes("/platform/business-entities")) return Promise.resolve(envelope([{ id: "ent-1", entity_name: "测试主体", status: "active" }]));
      return Promise.resolve(envelope([]));
    }));
    render(<LeasingWorkbenchPage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
    await waitFor(() => expect(screen.queryByTestId("leasing-intent-select-in-tov")).not.toBeNull());
    expect(screen.queryByTestId("leasing-sign-deposit")).toBeNull();
    await waitFor(() => expect((screen.getByTestId("leasing-intent-select-in-fix") as HTMLInputElement).checked).toBe(true));
    fireEvent.click(screen.getByTestId("leasing-intent-select-in-tov"));
    await waitFor(() => expect(screen.queryByTestId("leasing-sign-deposit")).not.toBeNull());
    await waitFor(() => expect(screen.getByRole("option", { name: /测试商户/ })).toBeTruthy());
    await waitFor(() => expect(screen.getByRole("option", { name: /测试主体/ })).toBeTruthy());
    fireEvent.change(screen.getByTestId("leasing-sign-merchant"), { target: { value: "mch-1" } });
    fireEvent.change(screen.getByTestId("leasing-sign-subject"), { target: { value: "ent-1" } });
    fireEvent.click(screen.getByTestId("leasing-intent-sign"));
    await waitFor(() => expect(screen.getByTestId("leasing-error").textContent).toContain("押金"));
    expect(posts.some((p) => p.url.includes("/sign"))).toBe(false);
    fireEvent.change(screen.getByTestId("leasing-sign-deposit"), { target: { value: "5000" } });
    pickDay("leasing-sign-effective-date", "1");
    pickDay("leasing-sign-expiry-date", "28");
    fireEvent.click(screen.getByTestId("leasing-intent-sign"));
    await waitFor(() => expect(posts.some((p) => p.url.includes("/leasing/intents/in-tov/sign"))).toBe(true));
    expect(posts.find((p) => p.url.includes("/leasing/intents/in-tov/sign"))!.body.deposit_cent).toBe(500000);
  });
});

// 第十八批 AP 段第 229 条（PGM:502「……转为已流失或已搁置；转换时必须填写原因……」；PGM:899）：229-R4① 线索改状态的原因由人填，
// 只在转已流失、已搁置时发；229-R5 拉黑原因、跟进内容不预填、为空拦下；229-R10① 新建线索联系人与手机号不预填；
// 229-R10⑧ 签约生效日、到期日不预填、为空拦下。
describe("LeasingWorkbenchPage 不预填、原因人填（第 229 条）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/admin/leasing/workbench");
  });

  function posted(path: string): Array<Record<string, unknown>> {
    return vi.mocked(fetch).mock.calls
      .filter(([url, init]) => (init as RequestInit | undefined)?.method === "POST" && String(url).endsWith(path))
      .map(([, init]) => JSON.parse(String((init as RequestInit).body)) as Record<string, unknown>);
  }

  it("新建线索联系人与手机号、拉黑原因、跟进内容初始为空", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("leasing-lead-select-l-1")).toBeTruthy());
    expect((screen.getByTestId("leasing-brand-blacklist-reason") as HTMLInputElement).value).toBe("");
    expect((screen.getByTestId("leasing-follow-content") as HTMLInputElement).value).toBe("");
    fireEvent.click(screen.getByTestId("leasing-lead-create-open"));
    expect((screen.getByTestId("leasing-lead-contact-name") as HTMLInputElement).value).toBe("");
    expect((screen.getByTestId("leasing-lead-contact-phone") as HTMLInputElement).value).toBe("");
  });

  it("线索转已流失不填原因不发请求；填了带 reason；转跟进中原因框留有文字也不发 reason", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("leasing-lead-select-l-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("leasing-lead-select-l-1"));
    await waitFor(() => expect((screen.getByTestId("leasing-lead-status-update") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.change(screen.getByTestId("leasing-lead-status"), { target: { value: "lost" } });
    fireEvent.click(screen.getByTestId("leasing-lead-status-update"));
    expect(screen.getByTestId("leasing-error").textContent).toContain("转为已流失或已搁置必须填写原因。");
    expect(posted("/leasing/leads/l-1/status")).toHaveLength(0);

    fireEvent.change(screen.getByTestId("leasing-lead-status-reason"), { target: { value: "品牌方暂停扩店" } });
    fireEvent.click(screen.getByTestId("leasing-lead-status-update"));
    await waitFor(() => expect(posted("/leasing/leads/l-1/status")).toHaveLength(1));
    expect(posted("/leasing/leads/l-1/status")[0]).toMatchObject({ status: "lost", reason: "品牌方暂停扩店" });

    await waitFor(() => expect((screen.getByTestId("leasing-lead-status-update") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.change(screen.getByTestId("leasing-lead-status"), { target: { value: "following_up" } });
    fireEvent.click(screen.getByTestId("leasing-lead-status-update"));
    await waitFor(() => expect(posted("/leasing/leads/l-1/status")).toHaveLength(2));
    expect(posted("/leasing/leads/l-1/status")[1]).toMatchObject({ status: "following_up" });
    expect(posted("/leasing/leads/l-1/status")[1]).not.toHaveProperty("reason");
  });

  it("跟进内容、拉黑原因为空不发请求，提示必填", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("leasing-brand-select-br-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("leasing-lead-select-l-1"));
    fireEvent.change(screen.getByTestId("leasing-follow-content"), { target: { value: "" } });
    fireEvent.click(screen.getByTestId("leasing-follow-add"));
    expect(screen.getByTestId("leasing-error").textContent).toContain("跟进内容不能为空。");
    fireEvent.click(screen.getByTestId("leasing-brand-select-br-1"));
    fireEvent.change(screen.getByTestId("leasing-brand-blacklist-reason"), { target: { value: "" } });
    fireEvent.click(screen.getByTestId("leasing-brand-blacklist"));
    expect(screen.getByTestId("leasing-error").textContent).toContain("拉黑原因不能为空。");
    expect(posted("/leasing/follow-ups")).toHaveLength(0);
    expect(posted("/leasing/brands/br-1/blacklist")).toHaveLength(0);
  });

  it("签约生效日、到期日初始为空，空时不发签约，选好后随签约提交", async () => {
    const posts: Array<{ url: string; body: Record<string, unknown> }> = [];
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (init?.method === "POST") {
        posts.push({ url, body: JSON.parse(String(init.body ?? "{}")) as Record<string, unknown> });
        return Promise.resolve(envelope([]));
      }
      if (url.includes("/leasing/leads")) return Promise.resolve(envelope(LEADS));
      if (url.includes("/leasing/intents")) return Promise.resolve(envelope([{ id: "in-fix", lead_id: "l-1", stage: "pending_signing", intended_space_id: "sp-1",
        rent_terms: { rentBillingMode: "fixed_only", baseRentCent: 100000 } }]));
      if (url.includes("/platform/merchants")) return Promise.resolve(envelope([{ id: "mch-1", merchant_name: "测试商户" }]));
      if (url.includes("/platform/business-entities")) return Promise.resolve(envelope([{ id: "ent-1", entity_name: "测试主体", status: "active" }]));
      return Promise.resolve(envelope([]));
    }));
    render(<LeasingWorkbenchPage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
    await waitFor(() => expect((screen.getByTestId("leasing-intent-select-in-fix") as HTMLInputElement).checked).toBe(true));
    await waitFor(() => expect(screen.getByRole("option", { name: /测试商户/ })).toBeTruthy());
    await waitFor(() => expect(screen.getByRole("option", { name: /测试主体/ })).toBeTruthy());
    expect(screen.getByTestId("leasing-sign-effective-date").textContent).toContain("选择日期");
    expect(screen.getByTestId("leasing-sign-expiry-date").textContent).toContain("选择日期");
    fireEvent.change(screen.getByTestId("leasing-sign-merchant"), { target: { value: "mch-1" } });
    fireEvent.change(screen.getByTestId("leasing-sign-subject"), { target: { value: "ent-1" } });
    fireEvent.click(screen.getByTestId("leasing-intent-sign"));
    expect(screen.getByTestId("leasing-error").textContent).toContain("请填写合同生效日和到期日。");
    expect(posts.some((p) => p.url.includes("/sign"))).toBe(false);

    pickDay("leasing-sign-effective-date", "1");
    pickDay("leasing-sign-expiry-date", "28");
    fireEvent.click(screen.getByTestId("leasing-intent-sign"));
    await waitFor(() => expect(posts.some((p) => p.url.includes("/leasing/intents/in-fix/sign"))).toBe(true));
    expect(posts.find((p) => p.url.includes("/leasing/intents/in-fix/sign"))!.body).toMatchObject({ effective_date: "2025-01-01", expiry_date: "2025-01-28" });
  });

  // 第十八批 BW 段第 385 条 385-R1（PGM:500「……推进到签约，签约后自动转为正式商户档案。」；PGM:502）：签约商户可不选，
  // 不选即不发 merchant_id，由后端按线索自动建正式商户档案；选了既有商户照旧（上一条用例）。
  it("不选签约商户也能签约：不发 merchant_id，空选项写明按线索自动建档", async () => {
    const posts: Array<{ url: string; body: Record<string, unknown> }> = [];
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (init?.method === "POST") {
        posts.push({ url, body: JSON.parse(String(init.body ?? "{}")) as Record<string, unknown> });
        return Promise.resolve(envelope([]));
      }
      if (url.includes("/leasing/leads")) return Promise.resolve(envelope(LEADS));
      if (url.includes("/leasing/intents")) return Promise.resolve(envelope([{ id: "in-fix", lead_id: "l-1", stage: "pending_signing", intended_space_id: "sp-1",
        rent_terms: { rentBillingMode: "fixed_only", baseRentCent: 100000 } }]));
      if (url.includes("/platform/merchants")) return Promise.resolve(envelope([{ id: "mch-1", merchant_name: "测试商户" }]));
      if (url.includes("/platform/business-entities")) return Promise.resolve(envelope([{ id: "ent-1", entity_name: "测试主体", status: "active" }]));
      return Promise.resolve(envelope([]));
    }));
    render(<LeasingWorkbenchPage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
    await waitFor(() => expect((screen.getByTestId("leasing-intent-select-in-fix") as HTMLInputElement).checked).toBe(true));
    await waitFor(() => expect(screen.getByRole("option", { name: /测试商户/ })).toBeTruthy());
    await waitFor(() => expect(screen.getByRole("option", { name: /测试主体/ })).toBeTruthy());
    fireEvent.change(screen.getByTestId("leasing-sign-subject"), { target: { value: "ent-1" } });
    pickDay("leasing-sign-effective-date", "1");
    pickDay("leasing-sign-expiry-date", "28");
    fireEvent.click(screen.getByTestId("leasing-intent-sign"));
    await waitFor(() => expect(posts.some((p) => p.url.includes("/leasing/intents/in-fix/sign"))).toBe(true));
    const body = posts.find((p) => p.url.includes("/leasing/intents/in-fix/sign"))!.body;
    expect(body).not.toHaveProperty("merchant_id");
    expect(body).toMatchObject({ contract_subject_id: "ent-1", effective_date: "2025-01-01", expiry_date: "2025-01-28" });
    expect(screen.queryByText("请选择签约商户。")).toBeNull();
    expect((screen.getByTestId("leasing-sign-merchant") as HTMLSelectElement).options[0]?.textContent).toBe("不选：签约后按线索自动建正式商户档案");
  });
});

// 第十八批 EW 段第 773 条 773-R2（ENUM:259；PGM:540；JDV-15、JDV-17）：意向没填意向铺位的，签约时必须补选；可选清单由签约接口整个综合体全量给出。
describe("LeasingWorkbenchPage 签约必选铺位（第 773 条）", () => {
  afterEach(() => vi.unstubAllGlobals());

  const SIGN_SPACES = [
    { space_id: "sp-1", space_name: "一零一铺", floor_no: "1F", rental_status: "vacant", signed_pending_contract_id: "ct-1" },
    { space_id: "sp-2", space_name: "二零二铺", floor_no: "2F", rental_status: "negotiating" },
  ];
  let posts: Array<{ url: string; body: Record<string, unknown> }> = [];

  async function renderSign(signSpaces: () => Response = () => envelope(SIGN_SPACES), effectivePermissions = ADMIN_PERMS) {
    posts = [];
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (init?.method === "POST") {
        posts.push({ url, body: JSON.parse(String(init.body ?? "{}")) as Record<string, unknown> });
        return Promise.resolve(envelope([]));
      }
      if (url.includes("/leasing/leads")) return Promise.resolve(envelope(LEADS));
      if (url.endsWith("/sign-spaces")) return Promise.resolve(signSpaces());
      if (url.includes("/leasing/intents")) return Promise.resolve(envelope([
        { id: "in-none", lead_id: "l-1", stage: "pending_signing" },
        { id: "in-none2", lead_id: "l-1", stage: "pending_signing" },
        { id: "in-has", lead_id: "l-1", stage: "pending_signing", intended_space_id: "sp-1" },
      ]));
      if (url.includes("/platform/business-entities")) return Promise.resolve(envelope([{ id: "ent-1", entity_name: "测试主体", status: "active" }]));
      return Promise.resolve(envelope([]));
    }));
    render(<LeasingWorkbenchPage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={effectivePermissions} />);
    await waitFor(() => expect((screen.queryByTestId("leasing-intent-select-in-none") as HTMLInputElement | null)?.checked).toBe(true));
    await waitFor(() => expect(screen.queryByRole("option", { name: /测试主体/ })).not.toBeNull());
    fireEvent.change(screen.getByTestId("leasing-sign-subject"), { target: { value: "ent-1" } });
    pickDay("leasing-sign-effective-date", "1");
    pickDay("leasing-sign-expiry-date", "28");
  }

  it("没有意向铺位的必须选：没选不发请求，选了随签约带 space_id；选项写楼层、名称与租赁状态", async () => {
    await renderSign();
    await waitFor(() => expect(Array.from((screen.queryByTestId("leasing-sign-space") as HTMLSelectElement | null)?.options ?? []).map((item) => item.textContent))
      .toEqual(["请选择签约铺位", "1F 一零一铺（空置 · 已签待交）", "2F 二零二铺（洽谈中）"]));
    fireEvent.click(screen.getByTestId("leasing-intent-sign"));
    expect(screen.getByTestId("leasing-error").textContent).toContain("请选择签约铺位");
    expect(posts).toHaveLength(0);

    fireEvent.change(screen.getByTestId("leasing-sign-space"), { target: { value: "sp-2" } });
    fireEvent.click(screen.getByTestId("leasing-intent-sign"));
    await waitFor(() => expect(posts.some((p) => p.url.includes("/leasing/intents/in-none/sign"))).toBe(true));
    expect(posts[0]!.body.space_id).toBe("sp-2");
  });

  it("没有签约权限的不拦在选铺位上，照发请求由后端报无权", async () => {
    await renderSign(undefined, { status: "ready", value: { grants: ["leasing.lead.manage", "leasing.intent.manage", "leasing.brand.manage"], denies: [], wildcard: false } });
    fireEvent.click(screen.getByTestId("leasing-intent-sign"));
    await waitFor(() => expect(posts.map((p) => p.url)).toEqual([expect.stringContaining("/leasing/intents/in-none/sign")]));
    expect(screen.queryByTestId("leasing-sign-space")).toBeNull();
    expect(screen.queryByText("请选择签约铺位")).toBeNull();
  });

  it("换一条意向后已选的铺位清空", async () => {
    await renderSign();
    await waitFor(() => expect((screen.queryByTestId("leasing-sign-space") as HTMLSelectElement | null)?.options).toHaveLength(3));
    fireEvent.change(screen.getByTestId("leasing-sign-space"), { target: { value: "sp-2" } });
    fireEvent.click(screen.getByTestId("leasing-intent-select-in-none2"));
    await waitFor(() => expect((screen.getByTestId("leasing-sign-space") as HTMLSelectElement).value).toBe(""));
  });

  it("已有意向铺位的只显示名称、不能改，签约不带 space_id", async () => {
    await renderSign();
    fireEvent.click(screen.getByTestId("leasing-intent-select-in-has"));
    await waitFor(() => expect(screen.queryByTestId("leasing-sign-space-name")?.textContent).toBe("1F 一零一铺"));
    expect(screen.queryByTestId("leasing-sign-space")).toBeNull();
    fireEvent.click(screen.getByTestId("leasing-intent-sign"));
    await waitFor(() => expect(posts.some((p) => p.url.includes("/leasing/intents/in-has/sign"))).toBe(true));
    expect(posts[0]!.body).not.toHaveProperty("space_id");
  });

  it("铺位清单读取失败只在下拉旁提示，页面其他部分照常", async () => {
    await renderSign(() => new Response(JSON.stringify({ success: false, code: "INTERNAL_ERROR", message: "系统繁忙", data: null }),
      { status: 500, headers: { "content-type": "application/json" } }));
    await waitFor(() => expect(screen.queryByTestId("leasing-sign-space-error")?.textContent).toContain("签约铺位清单读取失败"));
    expect(screen.getByTestId("leasing-lead-select-l-1")).toBeTruthy();
  });
});

// 第十八批 DQ 段第 716 条 716-R3b、716-R3c（规矩 63：非自营商户的运营主体不能选平台自己的公司；规矩 36「必被拒的先变灰」；PGM:495「区分自营、租赁、联营、
// 代运营、服务商接入、其他等合作方式」；PGM:500「签约后自动转为正式商户档案」；BSM:1017「酒吧的合作方式可以是自营」）：不选签约商户（自动建档）时多一项
// 「合作方式」，合同主体同时作为新商户的运营主体——平台自己的公司（城市项目公司与娱乐平台、游乐、传媒、中央餐饮四家）变灰并写明原因，合作方式选「自营」后
// 可选，签约请求带 cooperation_form；选了已有签约商户不显示合作方式、主体都可选。
describe("LeasingWorkbenchPage 非自营不能选平台自己的公司（规矩 63）", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("不选签约商户时平台自己的公司变灰写原因；合作方式选自营或选了已有商户后可选，签约带 cooperation_form", async () => {
    const posts: Array<{ url: string; body: Record<string, unknown> }> = [];
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (init?.method === "POST") {
        posts.push({ url, body: JSON.parse(String(init.body ?? "{}")) as Record<string, unknown> });
        return Promise.resolve(envelope([]));
      }
      if (url.includes("/leasing/leads")) return Promise.resolve(envelope(LEADS));
      if (url.includes("/leasing/intents")) return Promise.resolve(envelope([{ id: "in-1", lead_id: "l-1", stage: "pending_signing", intended_space_id: "sp-1" }]));
      if (url.includes("/platform/merchants")) return Promise.resolve(envelope([{ id: "mch-1", merchant_name: "测试商户" }]));
      if (url.includes("/platform/business-entities")) {
        return Promise.resolve(envelope([
          { id: "be_ent_platform", entity_name: "娱乐平台公司", entity_role: "management_company", status: "active" },
          { id: "be_proj_x", entity_name: "城市项目公司", entity_role: "project_company", status: "active" },
          { id: "ent-cp", entity_name: "对方公司", entity_role: "management_company", status: "active" },
          { id: "ent-stop", entity_name: "已暂停公司", entity_role: "management_company", status: "suspended" },
        ]));
      }
      return Promise.resolve(envelope([]));
    }));
    render(<LeasingWorkbenchPage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
    const option = (name: RegExp) => screen.getByRole("option", { name }) as HTMLOptionElement;
    await waitFor(() => expect(option(/娱乐平台公司/).disabled).toBe(true));
    expect(option(/城市项目公司/).disabled).toBe(true);
    expect(option(/对方公司/).disabled).toBe(false);
    expect(screen.queryByRole("option", { name: /已暂停公司/ })).toBeNull();   // 775-R4：不在用的公司不能新签
    expect(option(/娱乐平台公司/).textContent).toContain("不选签约商户时，合同主体同时作为新商户的运营主体");
    expect(option(/娱乐平台公司/).textContent).toContain("公司自己经营的请把合作方式选为自营");

    fireEvent.change(screen.getByTestId("leasing-sign-merchant"), { target: { value: "mch-1" } });
    await waitFor(() => expect(option(/娱乐平台公司/).disabled).toBe(false));
    expect(screen.queryByTestId("leasing-sign-cooperation-form")).toBeNull();
    fireEvent.change(screen.getByTestId("leasing-sign-merchant"), { target: { value: "" } });
    await waitFor(() => expect(option(/娱乐平台公司/).disabled).toBe(true));

    fireEvent.change(screen.getByTestId("leasing-sign-cooperation-form"), { target: { value: "lease" } });
    await waitFor(() => expect(option(/娱乐平台公司/).disabled).toBe(true));
    fireEvent.change(screen.getByTestId("leasing-sign-cooperation-form"), { target: { value: "self_operated" } });
    await waitFor(() => expect(option(/娱乐平台公司/).disabled).toBe(false));
    expect(option(/城市项目公司/).disabled).toBe(false);

    await waitFor(() => expect((screen.getByTestId("leasing-intent-select-in-1") as HTMLInputElement).checked).toBe(true));
    fireEvent.change(screen.getByTestId("leasing-sign-subject"), { target: { value: "be_ent_platform" } });
    pickDay("leasing-sign-effective-date", "1");
    pickDay("leasing-sign-expiry-date", "28");
    fireEvent.click(screen.getByTestId("leasing-intent-sign"));
    await waitFor(() => expect(posts.some((p) => p.url.includes("/leasing/intents/in-1/sign"))).toBe(true));
    const signed = posts.find((p) => p.url.includes("/leasing/intents/in-1/sign"))!.body;
    expect(signed.cooperation_form).toBe("self_operated");
    expect(signed.contract_subject_id).toBe("be_ent_platform");
  });
});
