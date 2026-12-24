import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { RefundAuthorityPage } from "./RefundAuthorityPage";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState } from "../types";

const LIMITS = [
  { id: "lim-1", subjectType: "staff", subjectId: "u-9", refundDomain: "ticket", limitAmountCent: 50000, status: "active" },
  { id: "lim-2", subjectType: "staff", subjectId: "u-8", refundDomain: "bar", limitAmountCent: 50000, minLimitAmountCent: 10000, maxLimitAmountCent: 80000, status: "active" },
];
const RULES = [
  { id: "rule-1", refundDomain: "bar", ruleType: "expired_unused", enabled: true, status: "active" },
];

function getResolver() {
  return vi.fn().mockImplementation((path: string) => {
    if (path.includes("/refund-authority/limits")) return Promise.resolve(LIMITS);
    if (path.includes("/refund-authority/rules")) return Promise.resolve(RULES);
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

  // 酒吧退款也按额度拦，上线流程也核酒吧有没有人有额度：页头和规则区都不能说成只管门票。
  it("页头和规则区都写明额度用于门票和酒吧退款", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("refund-authority-page").textContent?.match(/额度用于门票和酒吧退款/g)).toHaveLength(2));
  });

  it("规则表退款域/规则类型渲染中文，不直出英文码", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("refund-rule-rule-1")).toBeTruthy());
    const row = screen.getByTestId("refund-rule-rule-1").textContent ?? "";
    expect(row).toContain("酒吧");
    expect(row).toContain("到期未用");
    expect(row).not.toContain("bar");
    expect(row).not.toContain("expired_unused");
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
    fireEvent.change(screen.getByLabelText("员工编号"), { target: { value: "u-9" } });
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

  it("点规则行 -> 抽屉含中文退款域/规则类型，无英文枚举", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("refund-rule-rule-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("refund-rule-rule-1"));
    const drawer = screen.getByTestId("row-detail-drawer").textContent ?? "";
    expect(drawer).toContain("酒吧");
    expect(drawer).toContain("到期未用");
    expect(drawer).not.toContain("expired_unused");
  });

  it("规则行点停用/启用按钮打开提交框、不弹抽屉（stopPropagation）", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("refund-rule-toggle-rule-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("refund-rule-toggle-rule-1"));
    expect(screen.getByTestId("refund-rule-guided")).toBeTruthy();
    expect(screen.queryByTestId("row-detail-drawer")).toBeNull();
  });
});

// 第 1136 条 1136-R8（BSM:521「必须填写生效起始日期，并先存为草案」；规矩 48 起草人自己撤回；规矩 40「姓名（账号）」）：退款额度与自动放行规则按版本填、按版本列。
describe("RefundAuthorityPage 按版本（1136-R8）", () => {
  const limit = (id: string, rest: Record<string, unknown>) => ({ id, subjectType: "staff_level", subjectId: "P5", refundDomain: "ticket", limitAmountCent: 50000,
    minLimitAmountCent: 0, maxLimitAmountCent: 80000, projectId: "prj_1", effectiveFrom: null, status: "active", isDraft: false, updatedBy: "usr_boss", ...rest });
  const rule = (id: string, rest: Record<string, unknown>) => ({ id, refundDomain: "bar", ruleType: "expired_unused", enabled: true, projectId: null,
    effectiveFrom: null, status: "active", isDraft: false, updatedBy: "usr_boss", ...rest });
  const DRAFT = { isDraft: true, effectiveFrom: "2026-12-28", updatedByName: "李四" };
  function mount() {
    const get = vi.fn().mockImplementation((path: string) => Promise.resolve(
      path.includes("/limits") ? [limit("l-draft", { ...DRAFT, updatedBy: "u1" }), limit("l-next", { status: "scheduled", effectiveFrom: "2027-01-01" }), limit("l-now", {}), limit("l-old", { status: "inactive" })]
        : path.includes("/rules") ? [rule("r-draft", { ...DRAFT, enabled: false, updatedBy: "usr_fin_2" }), rule("r-now", {})]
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
    expect(text("refund-rule-r-draft")).toContain("待复核");
    expect((screen.getByTestId("config-withdraw-r-draft") as HTMLButtonElement).disabled).toBe(true);
    expect(text("config-withdraw-hint-r-draft")).toBe("只有起草人本人或最高权限能撤回");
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
    expect((screen.getByLabelText("员工编号") as HTMLInputElement).disabled).toBe(true);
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

  it("停用规则也要填生效起始日期，退款域与规则类型只读", async () => {
    const { post } = mount();
    await waitFor(() => expect(screen.queryByTestId("refund-rule-toggle-r-now")).not.toBeNull());
    expect(screen.queryByTestId("refund-rule-toggle-r-draft")).toBeNull();
    fireEvent.click(screen.getByTestId("refund-rule-toggle-r-now"));
    await waitFor(() => expect(screen.queryByTestId("refund-rule-guided")).not.toBeNull());
    expect(post).not.toHaveBeenCalled();
    expect((screen.getByLabelText("规则退款域") as HTMLSelectElement).disabled).toBe(true);
    expect((screen.getByLabelText("规则类型") as HTMLInputElement).disabled).toBe(true);
    fireEvent.click(screen.getByTestId("refund-rule-guided-next"));
    expect(text("refund-rule-guided-error")).toContain("生效起始日期");
    fireEvent.change(screen.getByTestId("refund-rule-effective-from"), { target: { value: "2026-12-25" } });
    fireEvent.click(screen.getByTestId("refund-rule-guided-next"));
    fireEvent.click(await screen.findByTestId("refund-rule-add"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/finance/refund-authority/rules",
      { refundDomain: "bar", ruleType: "expired_unused", enabled: false, projectId: null, effectiveFrom: "2026-12-25" }));
  });

  it("提交被拒时把后端的话写出来", async () => {
    const setGlobalError = vi.fn();
    const api = makeApi();
    api.post = vi.fn().mockRejectedValue(new Error("退款额度全国通用的那份，要有全部项目范围的授权")) as AdminApiClient["post"];
    render(<RefundAuthorityPage api={api} user={{ id: "u1", username: "admin", accountType: "platform_admin" }} setActionResult={vi.fn()}
      setGlobalError={setGlobalError} effectivePermissions={ADMIN_PERMS} />);
    await waitFor(() => expect(screen.queryByTestId("refund-limit-effective-from")).not.toBeNull());
    for (const [label, value] of [["员工编号", "u-9"], ["单笔额度（元）", "500"]] as const) fireEvent.change(screen.getByLabelText(label), { target: { value } });
    fireEvent.change(screen.getByTestId("refund-limit-min"), { target: { value: "0" } });
    fireEvent.change(screen.getByTestId("refund-limit-max"), { target: { value: "800" } });
    fireEvent.change(screen.getByTestId("refund-limit-effective-from"), { target: { value: "2026-12-25" } });
    fireEvent.click(screen.getByTestId("refund-limit-save"));
    await waitFor(() => expect(setGlobalError).toHaveBeenCalledWith("退款额度全国通用的那份，要有全部项目范围的授权"));
  });
});
