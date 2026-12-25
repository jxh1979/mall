import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { RefundAuthorityPage } from "./RefundAuthorityPage";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState } from "../types";

const LIMITS = [
  { id: "lim-1", subjectType: "staff", subjectId: "u-9", refundDomain: "ticket", limitAmountCent: 50000, status: "active" },
  { id: "lim-2", subjectType: "staff", subjectId: "u-8", refundDomain: "bar", limitAmountCent: 50000, minLimitAmountCent: 10000, maxLimitAmountCent: 80000, status: "active" },
];
const STAFF = [
  { id: "sp-1", userId: "usr_a", name: "张三", registrationStatus: "approved", employmentStatus: "employed" },
  { id: "sp-2", userId: "usr_b", name: "李四", merchantId: "mch_1", registrationStatus: "approved", employmentStatus: "trial" },
  { id: "sp-3", userId: "usr_c", name: "王五", registrationStatus: "approved", employmentStatus: "departed" },
  { id: "sp-4", userId: null, name: "赵六", registrationStatus: "approved", employmentStatus: "employed" },
  { id: "sp-5", userId: "usr_e", name: "钱七", registrationStatus: "submitted", employmentStatus: "employed" },
];

function getResolver() {
  return vi.fn().mockImplementation((path: string) => {
    if (path.includes("/refund-authority/limits")) return Promise.resolve(LIMITS);
    return Promise.resolve([]);
  });
}

function makeApi(get = getResolver()): AdminApiClient {
  return {
    get,
    getPaged: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 10 }),
    post: vi.fn().mockResolvedValue({}),
    put: vi.fn().mockResolvedValue({}),
    patch: vi.fn().mockResolvedValue({}),
    delete: vi.fn().mockResolvedValue({}),
  };
}

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

function renderPage(api: AdminApiClient = makeApi()) {
  const props: AdminPageProps = {
    api,
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS,
  };
  render(<RefundAuthorityPage {...props} />);
}

describe("RefundAuthorityPage 零英文枚举", () => {
  afterEach(() => vi.restoreAllMocks());

  it("额度表主体/退款域渲染中文，不直出英文码", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("refund-limit-lim-1")).toBeTruthy());
    const row = screen.getByTestId("refund-limit-lim-1").textContent ?? "";
    expect(row).toContain("普通员工");
    expect(row).toContain("票务");
    expect(row).not.toContain("staff");
    expect(row).not.toContain("ticket");
  });

  // 酒吧退款也按额度拦，上线流程也核酒吧有没有人有额度：页头不能说成只管门票。
  it("页头写明额度用于门票和酒吧退款", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("refund-authority-page").textContent?.match(/额度用于门票和酒吧退款/g)).toHaveLength(1));
  });

  // 1162-R1（用户 2026-08-09 裁决删掉「既定规则自动退」；BSM:806 退款按金额和风险执行授权与复核）。
  it("没有退款自动放行规则，也不去取", async () => {
    const api = makeApi();
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("refund-limit-lim-1")).not.toBeNull());
    expect(screen.getByTestId("refund-authority-page").textContent).not.toMatch(/自动放行|规则/);
    expect(vi.mocked(api.get).mock.calls.filter(([path]) => String(path).includes("/rules"))).toHaveLength(0);
  });

  // 第 1165 条（PGM:287 界面全中文）。
  it("按职级配的额度，主体写「职级」", async () => {
    renderPage(makeApi(vi.fn().mockImplementation((path: string) => Promise.resolve(path.includes("/limits") ? [{ ...LIMITS[0], subjectType: "staff_level", subjectId: "P5" }] : []))));
    await waitFor(() => expect(screen.queryByTestId("refund-limit-lim-1")?.firstElementChild?.textContent).toBe("职级"));
  });
});

// 第 1146 条 1146-R1（PGM:287 界面全中文；规矩 40「写到人，一律写『姓名（账号）』」）。
describe("RefundAuthorityPage 员工写「姓名（账号）」", () => {
  afterEach(() => vi.restoreAllMocks());
  const candidates = () => Array.from(document.querySelectorAll("#refund-limit-staff option"));
  function mount(staff: () => Promise<unknown>, permissions = ADMIN_PERMS) {
    const get = vi.fn().mockImplementation((path: string) => path === "/api/v1/staff/profiles" ? staff()
      : Promise.resolve(path.includes("/limits") ? [{ ...LIMITS[0], subjectId: "usr_a", subjectName: "张三" }] : []));
    const api = makeApi(get);
    render(<RefundAuthorityPage api={api} user={{ id: "u1", username: "admin", accountType: "platform_admin" }} setActionResult={vi.fn()} setGlobalError={vi.fn()}
      effectivePermissions={permissions} />);
    return { get, post: vi.mocked(api.post) };
  }
  async function submitFor(account: string) {
    fireEvent.change(screen.getByLabelText("员工"), { target: { value: account } });
    fireEvent.change(screen.getByLabelText("退款域"), { target: { value: "bar" } });
    for (const [id, value] of [["min", "0"], ["max", "1000"], ["effective-from", "2026-12-25"]]) {
      fireEvent.change(screen.getByTestId(`refund-limit-${id}`), { target: { value } });
    }
    fireEvent.change(screen.getByLabelText("单笔额度（元）"), { target: { value: "500.00" } });
    fireEvent.click(screen.getByTestId("refund-limit-save"));
  }

  it("候选只列有账号、已审批、在职或试用的（商户员工也列）；退款域四项和整页没有英文；选中的写出姓名，按账号提交", async () => {
    const { post } = mount(() => Promise.resolve(STAFF));
    await waitFor(() => expect(candidates().map((option) => option.textContent)).toEqual(["张三（usr_a）", "李四（usr_b）"]));
    expect(candidates().map((option) => option.getAttribute("value"))).toEqual(["usr_a", "usr_b"]);
    expect(Array.from((screen.getByLabelText("退款域") as HTMLSelectElement).options).map((option) => option.textContent)).toEqual(["票务", "酒吧", "财务", "全部"]);
    expect(screen.getByTestId("refund-authority-page").textContent?.replace(/usr_[a-z]/g, "")).not.toMatch(/[A-Za-z]/);
    fireEvent.change(screen.getByLabelText("员工"), { target: { value: "usr_b" } });
    expect(screen.getByTestId("refund-limit-form").querySelector("[data-testid=refund-limit-subject]")?.textContent).toBe("李四（usr_b）");
    await submitFor("usr_a");
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/finance/refund-authority/limits",
      expect.objectContaining({ subjectType: "staff", subjectId: "usr_a", refundDomain: "bar", limitAmountCent: 50000, minLimitAmountCent: 0, maxLimitAmountCent: 100000 })));
  });

  it("读不到员工清单的人：额度表照常显示姓名，手填账号能提交；没有查看权限就不去取", async () => {
    const denied = () => Promise.reject(new Error("没有权限"));
    const finance: EffectivePermissionsState = { status: "ready", value: { grants: ["refund.authority.view", "refund.authority.manage"], denies: [], wildcard: false } };
    for (const permissions of [ADMIN_PERMS, finance]) {
      const { get, post } = mount(denied, permissions);
      await waitFor(() => expect(screen.queryByTestId("refund-limit-lim-1")?.children[1]?.textContent).toBe("张三（usr_a）"));
      expect(get.mock.calls.filter(([path]) => path === "/api/v1/staff/profiles")).toHaveLength(permissions === finance ? 0 : 1);
      expect(candidates()).toHaveLength(0);
      fireEvent.click(screen.getByTestId("refund-limit-lim-1"));
      expect(screen.getByTestId("row-detail-drawer").textContent).toContain("员工自助退款额度 · 张三（usr_a）");
      await submitFor("usr_z");
      await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/finance/refund-authority/limits", expect.objectContaining({ subjectId: "usr_z", limitAmountCent: 50000 })));
      cleanup();
    }
  });
});

// 第 1100 条 1100-R6（BSM:521「还必须写明取值的上限与下限，超出该区间的配置一律拒绝生效」，点名「退款与授权的额度上限」；规矩 112）。
describe("RefundAuthorityPage 退款额度上下限", () => {
  afterEach(() => vi.restoreAllMocks());

  it("额度须连同上下限一起填，漏填或越界不提交，填齐后带三个数；列表显示上下限，没填的写「没填」", async () => {
    const api = makeApi();
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("refund-limit-lim-2")?.textContent).toContain("100.00～800.00"));
    expect(screen.getByTestId("refund-limit-lim-1").textContent).toContain("没填");
    fireEvent.change(screen.getByLabelText("员工"), { target: { value: "u-9" } });
    fireEvent.change(screen.getByLabelText("单笔额度（元）"), { target: { value: "500" } });
    fireEvent.change(screen.getByTestId("refund-limit-effective-from"), { target: { value: "2026-12-25" } });
    fireEvent.click(screen.getByTestId("refund-limit-save"));
    for (const [min, max] of [["100", ""], ["100", "499"], ["100", "800"]]) {
      fireEvent.change(screen.getByTestId("refund-limit-min"), { target: { value: min } });
      fireEvent.change(screen.getByTestId("refund-limit-max"), { target: { value: max } });
      expect(api.post).not.toHaveBeenCalled();
      fireEvent.click(screen.getByTestId("refund-limit-save"));
    }
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/finance/refund-authority/limits",
      expect.objectContaining({ subjectId: "u-9", limitAmountCent: 50000, minLimitAmountCent: 10000, maxLimitAmountCent: 80000 })));
  });
});

describe("RefundAuthorityPage 行明细抽屉（整行可点）", () => {
  afterEach(() => vi.restoreAllMocks());

  it("点额度行 -> 抽屉含员工 id + 金额¥ + 中文主体/退款域；Esc 关闭", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("refund-limit-lim-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("refund-limit-lim-1"));
    const drawer = screen.getByTestId("row-detail-drawer").textContent ?? "";
    expect(drawer).toContain("u-9");
    expect(drawer).toContain("¥500.00");
    expect(drawer).toContain("普通员工");
    expect(drawer).toContain("票务");
    expect(drawer).not.toContain("staff");
    fireEvent.keyDown(window, { key: "Escape" });
    await waitFor(() => expect(screen.queryByTestId("row-detail-drawer")).toBeNull());
  });

});

// 第 1136 条 1136-R8（BSM:521「必须填写生效起始日期，并先存为草案」；规矩 48 起草人自己撤回；规矩 40「姓名（账号）」）：退款额度按版本填、按版本列。
describe("RefundAuthorityPage 按版本（1136-R8）", () => {
  const limit = (id: string, rest: Record<string, unknown>) => ({ id, subjectType: "staff_level", subjectId: "P5", refundDomain: "ticket", limitAmountCent: 50000,
    minLimitAmountCent: 0, maxLimitAmountCent: 80000, projectId: "prj_1", effectiveFrom: null, status: "active", isDraft: false, updatedBy: "usr_boss", ...rest });
  const DRAFT = { isDraft: true, effectiveFrom: "2026-12-28", updatedByName: "李四" };
  function mount() {
    const get = vi.fn().mockImplementation((path: string) => Promise.resolve(
      path.includes("/limits") ? [limit("l-draft", { ...DRAFT, updatedBy: "u1" }), limit("l-other", { ...DRAFT, subjectId: "P6", updatedBy: "usr_fin_2" }), limit("l-next", { status: "scheduled", effectiveFrom: "2027-01-01" }), limit("l-now", {}), limit("l-old", { status: "inactive" })]
        : path === "/api/v1/staff/profiles" ? []
          : { businessDate: path.includes("project_id=prj_1") ? "2026-12-23" : "2026-12-24" }));
    const api = makeApi(get);
    const post = vi.fn().mockResolvedValue({ id: "new", status: "active", isDraft: true });
    api.post = post as AdminApiClient["post"];
    renderPage(api);
    return { post, get };
  }
  const text = (id: string) => screen.queryByTestId(id)?.textContent ?? "";

  it("列出各版本、生效起始日期和提交人；本人的草案能撤回，别人的变灰", async () => {
    const { post, get } = mount();
    await waitFor(() => expect(text("refund-limit-l-draft")).toContain("待复核"));
    expect(text("refund-limit-l-draft")).toContain("李四（u1）");
    expect(text("refund-limit-l-draft")).toContain("2026年12月28日");
    expect(text("refund-limit-l-next")).toContain("待生效");
    expect(text("refund-limit-l-now")).toContain("在用");
    expect(text("refund-limit-l-old")).toContain("已被替换");
    expect((screen.getByTestId("config-withdraw-l-other") as HTMLButtonElement).disabled).toBe(true);
    expect(text("config-withdraw-hint-l-other")).toBe("只有起草人本人或最高权限能撤回");
    const reads = get.mock.calls.length;
    fireEvent.click(screen.getByTestId("config-withdraw-l-draft"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/config/refund_authority_limit/l-draft/withdraw", {}));
    await waitFor(() => expect(get.mock.calls.length).toBe(reads + 2));
    expect(screen.queryByTestId("row-detail-drawer")).toBeNull();
  });

  it("修改额度带出在用那版，员工与退款域只读；没填生效起始日期不提交，填了带日期、不带状态，并提示等复核", async () => {
    const { post } = mount();
    await waitFor(() => expect(screen.queryByTestId("refund-limit-edit-l-now")).not.toBeNull());
    expect(screen.queryByTestId("refund-limit-edit-l-draft")).toBeNull();
    fireEvent.click(screen.getByTestId("refund-limit-edit-l-now"));
    expect((screen.getByLabelText("员工") as HTMLInputElement).disabled).toBe(true);
    expect((screen.getByLabelText("退款域") as HTMLSelectElement).disabled).toBe(true);
    expect(text("refund-limit-form")).toContain("要收回就填 0");
    fireEvent.change(screen.getByLabelText("单笔额度（元）"), { target: { value: "0" } });
    fireEvent.click(screen.getByTestId("refund-limit-save"));
    expect(post).not.toHaveBeenCalled();
    const date = screen.getByTestId("refund-limit-effective-from");
    await waitFor(() => expect(date.getAttribute("min")).toBe("2026-12-23"));
    fireEvent.change(date, { target: { value: "2026-12-23" } });
    fireEvent.click(screen.getByTestId("refund-limit-save"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/finance/refund-authority/limits", { subjectType: "staff_level", subjectId: "P5", refundDomain: "ticket",
      projectId: "prj_1", limitAmountCent: 0, minLimitAmountCent: 0, maxLimitAmountCent: 80000, effectiveFrom: "2026-12-23" }));
    await waitFor(() => expect(text("config-saved-notice")).toBe("已提交，等另一位同事在结算配置中心复核转正"));
  });

  it("提交被拒时把后端的话写出来", async () => {
    const setGlobalError = vi.fn();
    const api = makeApi();
    api.post = vi.fn().mockRejectedValue(new Error("退款额度全国通用的那份，要有全部项目范围的授权")) as AdminApiClient["post"];
    render(<RefundAuthorityPage api={api} user={{ id: "u1", username: "admin", accountType: "platform_admin" }} setActionResult={vi.fn()}
      setGlobalError={setGlobalError} effectivePermissions={ADMIN_PERMS} />);
    await waitFor(() => expect(screen.queryByTestId("refund-limit-effective-from")).not.toBeNull());
    for (const [label, value] of [["员工", "u-9"], ["单笔额度（元）", "500"]] as const) fireEvent.change(screen.getByLabelText(label), { target: { value } });
    fireEvent.change(screen.getByTestId("refund-limit-min"), { target: { value: "0" } });
    fireEvent.change(screen.getByTestId("refund-limit-max"), { target: { value: "800" } });
    fireEvent.change(screen.getByTestId("refund-limit-effective-from"), { target: { value: "2026-12-25" } });
    fireEvent.click(screen.getByTestId("refund-limit-save"));
    await waitFor(() => expect(setGlobalError).toHaveBeenCalledWith("退款额度全国通用的那份，要有全部项目范围的授权"));
  });
});
