// 文件版本：V0.07
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import { MemberLoyaltyConfigPage } from "./MemberLoyaltyConfigPage";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState } from "../types";

const LEVELS = [{ id: "member_level_1", levelCode: "gold", levelName: "金卡", levelRank: 2, upgradeThreshold: 5000, pointMultiplierBasisPoints: 15000, status: "active",
  minUpgradeThreshold: 1000, maxUpgradeThreshold: 9000, minPointMultiplierBasisPoints: 10000, maxPointMultiplierBasisPoints: 20000 }];
const TIERS = [{ id: "check_in_tier_1", streakDays: 7, awardPoints: 100, minAwardPoints: 50, maxAwardPoints: 200, status: "active" },
  { id: "check_in_tier_0", streakDays: 3, awardPoints: 10, minAwardPoints: 0, maxAwardPoints: 20, status: "active" }];
const BIRTHDAYS = [{ id: "birthday_rule_1", ruleName: "生日双倍", windowType: "birthday_day", multiplierBasisPoints: 20000, minMultiplierBasisPoints: 15000, maxMultiplierBasisPoints: 30000, status: "active" }];

function makeApi(post = vi.fn().mockResolvedValue({})): AdminApiClient {
  const get = vi.fn().mockImplementation((url: string) => {
    if (url.includes("member-levels")) return Promise.resolve(LEVELS);
    if (url.includes("check-in-tiers")) return Promise.resolve(TIERS);
    if (url.includes("birthday-rules")) return Promise.resolve(BIRTHDAYS);
    return Promise.resolve([]);
  });
  return { get, getPaged: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 10 }), post, put: vi.fn().mockResolvedValue({}), patch: vi.fn().mockResolvedValue({}), delete: vi.fn().mockResolvedValue({}) };
}
const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
function renderPage(api: AdminApiClient, setGlobalError = vi.fn()) {
  const props: AdminPageProps = { api, user: { id: "u1", username: "admin", accountType: "platform_admin" }, setActionResult: vi.fn(), setGlobalError, effectivePermissions: ADMIN_PERMS };
  render(<MemberLoyaltyConfigPage {...props} />);
}

const fill = (testId: string, value: string) => fireEvent.change(screen.getByTestId(testId), { target: { value } });
function fillLevelNumbers() {
  fireEvent.change(screen.getByLabelText("升级门槛"), { target: { value: "100" } });
  fill("member-level-threshold-min", "0");
  fill("member-level-threshold-max", "500");
  fill("member-level-multiplier-min", "1");
  fill("member-level-multiplier-max", "1.5");
  fill("member-level-effective-from", "2026-12-28");
}

describe("MemberLoyaltyConfigPage 会员等级与忠诚度(ADM-CUS-004)", () => {
  it("挂载读回三类配置并按倍率中文化", async () => {
    const api = makeApi();
    renderPage(api);
    await waitFor(() => expect(api.get).toHaveBeenCalledWith("/api/v1/loyalty/config/member-levels"));
    expect(api.get).toHaveBeenCalledWith("/api/v1/loyalty/config/check-in-tiers");
    expect(api.get).toHaveBeenCalledWith("/api/v1/loyalty/config/birthday-rules");
    const level = await screen.findByTestId("member-level-member_level_1");
    expect(level.textContent).toContain("1.50 倍");
  });

  it("新增会员等级把倍率倍数转万分比后 POST", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(post));
    await screen.findByTestId("member-levels-table");
    fireEvent.change(screen.getByLabelText("等级代码"), { target: { value: "silver" } });
    fireEvent.change(screen.getByLabelText("等级名称"), { target: { value: "银卡" } });
    fireEvent.change(screen.getByLabelText("积分倍率"), { target: { value: "1.2" } });
    fillLevelNumbers();
    fireEvent.click(screen.getByTestId("member-level-save"));
    await waitFor(() => expect(post).toHaveBeenCalledWith(
      "/api/v1/loyalty/config/member-levels",
      expect.objectContaining({ levelCode: "silver", levelName: "银卡", pointMultiplierBasisPoints: 12000, minPointMultiplierBasisPoints: 10000, maxPointMultiplierBasisPoints: 15000,
        upgradeThreshold: 100, minUpgradeThreshold: 0, maxUpgradeThreshold: 500 }),
    ));
  });

  // 第十八批第 12 条（BSM L820/L821、ENUM L70/L72「全平台统一」，DEC-R3-2026-08-04-35）与同根的生日加倍规则（BSM L831 / ENUM L87「全国平台统一规定，
  // 不按项目分别配置」）：不填综合体 id 也能新增，提交体不带 projectId。
  it("会员等级与生日加倍规则全平台一套，新增不带综合体", async () => {
    const post = vi.fn().mockResolvedValue({});
    const setGlobalError = vi.fn();
    renderPage(makeApi(post), setGlobalError);
    await waitFor(() => expect(screen.getByTestId("member-levels-table").textContent).toContain("金卡"));
    fireEvent.change(screen.getByLabelText("等级代码"), { target: { value: "silver" } });
    fireEvent.change(screen.getByLabelText("等级名称"), { target: { value: "银卡" } });
    fillLevelNumbers();
    fireEvent.click(screen.getByTestId("member-level-save"));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    expect(post.mock.calls[0]?.[1]).not.toHaveProperty("projectId");
    fireEvent.change(screen.getByLabelText("生日规则名称"), { target: { value: "生日双倍积分" } });
    fill("birthday-rule-multiplier-min", "1.5");
    fill("birthday-rule-multiplier-max", "3");
    fill("birthday-rule-effective-from", "2026-12-28");
    fireEvent.click(screen.getByTestId("birthday-rule-save"));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
    expect(post.mock.calls[1]?.[0]).toBe("/api/v1/loyalty/config/birthday-rules");
    expect(post.mock.calls[1]?.[1]).not.toHaveProperty("projectId");
    expect(setGlobalError).not.toHaveBeenCalledWith(expect.any(String));
  });

  // OBS-13-01（BSM L820）：等级只按滚动统计周期内的成长值与升级门槛定级，保护期等三项参数全平台统一另行配置；
  // HTML 没有每级的保级门槛、考核周期与宽限期，后台不再录入。
  it("等级档位不再录入保级门槛、考核周期与宽限期", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(post));
    await waitFor(() => expect(screen.getByTestId("member-levels-table").textContent).toContain("金卡"));
    expect(screen.queryByLabelText("宽限期天数")).toBeNull();
    expect(screen.queryByLabelText("保级门槛")).toBeNull();
    expect(screen.queryByLabelText("考核周期天数")).toBeNull();
    expect(screen.getByTestId("member-levels-table").textContent).not.toContain("宽限期");
    fireEvent.change(screen.getByLabelText("等级代码"), { target: { value: "silver" } });
    fireEvent.change(screen.getByLabelText("等级名称"), { target: { value: "银卡" } });
    fillLevelNumbers();
    fireEvent.click(screen.getByTestId("member-level-save"));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    expect(post.mock.calls[0]?.[1]).not.toHaveProperty("graceDays");
    expect(post.mock.calls[0]?.[1]).not.toHaveProperty("keepThreshold");
  });

  // 1127-R2（BSM:830 没有按综合体设档；BSM:820 会员全国一个身份）：签到奖励只有全平台一套，不再按综合体查，新增、修改都不带综合体。
  it("签到奖励只有全平台一套：没有综合体查询，新增与修改都不带综合体", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(post));
    await waitFor(() => expect(screen.getByTestId("check-in-tiers-table").textContent).toContain("100"));
    expect(screen.queryByTestId("loyalty-project-filter")).toBeNull();
    expect(screen.getByRole("heading", { name: /连续签到阶梯奖励/ }).textContent).toContain("全平台统一");
    fireEvent.change(screen.getByLabelText("连续签到天数"), { target: { value: "7" } });
    fireEvent.change(screen.getByLabelText("签到奖励积分"), { target: { value: "0" } });
    fill("check-in-tier-award-min", "0");
    fill("check-in-tier-award-max", "0");
    fill("check-in-tier-effective-from", "2026-12-28");
    fireEvent.click(screen.getByTestId("check-in-tier-save"));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(1));
    fireEvent.click(screen.getByTestId("check-in-tier-edit-check_in_tier_0"));
    fill("check-in-tier-effective-from", "2026-12-28");
    fireEvent.click(screen.getByTestId("check-in-tier-save"));
    await waitFor(() => expect(post).toHaveBeenCalledTimes(2));
    expect(post.mock.calls.map((call) => call[1])).toEqual([
      { streakDays: 7, awardPoints: 0, minAwardPoints: 0, maxAwardPoints: 0, effectiveFrom: "2026-12-28" },
      { streakDays: 3, awardPoints: 10, minAwardPoints: 0, maxAwardPoints: 20, effectiveFrom: "2026-12-28" },
    ]);
  });

  // 1157-R1（BSM:831「生日当天的消费积分适用生日倍率」）：没有窗口可选。
  it("生日加倍只有生日当天，不再选生效窗口", async () => {
    renderPage(makeApi());
    await waitFor(() => expect(screen.getByTestId("birthday-rules-table").textContent).toContain("生日双倍"));
    expect(screen.queryByLabelText("生日生效窗口")).toBeNull();
    expect(screen.getByTestId("member-loyalty-config-page").textContent).not.toContain("当月");
  });

  // 1159-R1（BSM:822「等级加成积分」）：低于 1 倍等于倒扣；正好 1 倍可以。
  it("等级积分倍率和它的下限低于 1 倍不发请求，正好 1 倍可以", async () => {
    const post = vi.fn().mockResolvedValue({});
    const setGlobalError = vi.fn();
    renderPage(makeApi(post), setGlobalError);
    await waitFor(() => expect(screen.getByTestId("member-levels-table").textContent).toContain("金卡"));
    fireEvent.click(screen.getByTestId("member-level-edit-member_level_1"));
    fireEvent.change(screen.getByLabelText("积分倍率"), { target: { value: "0.9" } });
    fill("member-level-multiplier-min", "0.5");
    fill("member-level-effective-from", "2026-12-28");
    fireEvent.click(screen.getByTestId("member-level-save"));
    expect(setGlobalError).toHaveBeenLastCalledWith(expect.stringContaining("不能低于 1 倍"));
    fireEvent.change(screen.getByLabelText("积分倍率"), { target: { value: "1.0" } });
    fireEvent.click(screen.getByTestId("member-level-save"));
    expect(setGlobalError).toHaveBeenLastCalledWith(expect.stringContaining("倍，不低于 1"));
    expect(post).not.toHaveBeenCalled();
    fill("member-level-multiplier-min", "1");
    fireEvent.click(screen.getByTestId("member-level-save"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/loyalty/config/member-levels",
      expect.objectContaining({ pointMultiplierBasisPoints: 10000, minPointMultiplierBasisPoints: 10000 })));
  });

  // 第 1100 条 1100-R7（BSM:521「未填写上下限的参数不得上线」；规矩 112）：要连上下限一起填；倍率按「倍」填、换成万分比提交。
  it("1100-R7 列表写出上下限；漏填上下限不发请求", async () => {
    const post = vi.fn().mockResolvedValue({});
    const setGlobalError = vi.fn();
    renderPage(makeApi(post), setGlobalError);
    await waitFor(() => expect(screen.getByTestId("member-levels-table").textContent).toContain("5000（1000～9000）"));
    expect(screen.getByTestId("member-levels-table").textContent).toContain("1.50 倍（1～2）");
    expect(screen.getByTestId("check-in-tiers-table").textContent).toContain("100（50～200）");
    expect(screen.getByTestId("birthday-rules-table").textContent).toContain("2.00 倍（1.5～3）");

    fireEvent.click(screen.getByTestId("member-level-edit-member_level_1"));
    fill("member-level-threshold-max", "");
    fireEvent.click(screen.getByTestId("member-level-save"));
    expect(setGlobalError).toHaveBeenLastCalledWith(expect.stringContaining("升级门槛的下限和上限"));
    fill("member-level-threshold-max", "9000");
    fill("member-level-multiplier-min", "1.6");
    fireEvent.click(screen.getByTestId("member-level-save"));
    expect(setGlobalError).toHaveBeenLastCalledWith(expect.stringContaining("积分倍率的下限和上限"));

    fireEvent.click(screen.getByTestId("check-in-tier-edit-check_in_tier_1"));
    fill("check-in-tier-award-min", "");
    fireEvent.click(screen.getByTestId("check-in-tier-save"));
    expect(setGlobalError).toHaveBeenLastCalledWith(expect.stringContaining("奖励积分的下限和上限"));

    fireEvent.click(screen.getByTestId("birthday-rule-edit-birthday_rule_1"));
    fill("birthday-rule-multiplier-min", "1");
    fireEvent.click(screen.getByTestId("birthday-rule-save"));
    expect(setGlobalError).toHaveBeenLastCalledWith(expect.stringContaining("生日倍率的下限和上限"));
    expect(post).not.toHaveBeenCalled();
  });

  it("签到天数小于 1 被前端拦下报错不发请求", async () => {
    const post = vi.fn().mockResolvedValue({});
    const setGlobalError = vi.fn();
    renderPage(makeApi(post), setGlobalError);
    await screen.findByTestId("check-in-tiers-table");
    fireEvent.change(screen.getByLabelText("连续签到天数"), { target: { value: "0" } });
    fireEvent.change(screen.getByLabelText("签到奖励积分"), { target: { value: "50" } });
    fireEvent.click(screen.getByTestId("check-in-tier-save"));
    expect(setGlobalError).toHaveBeenCalledWith(expect.stringContaining("连续签到天数"));
    expect(post).not.toHaveBeenCalled();
  });
});

// 第 1136 条 1136-R8（BSM:521「必须填写生效起始日期，并先存为草案」；规矩 48 起草人自己撤回；规矩 40「姓名（账号）」）：等级、签到、生日按版本填、按版本列。
describe("MemberLoyaltyConfigPage 按版本（1136-R8）", () => {
  const DRAFT = { isDraft: true, effectiveFrom: "2026-12-28", updatedByName: "李四" };
  function mount(post = vi.fn().mockResolvedValue({ id: "new", status: "active", isDraft: true })) {
    const get = vi.fn().mockImplementation((url: string) => Promise.resolve(
      url.includes("member-levels") ? [{ ...LEVELS[0], id: "lv-draft", ...DRAFT, updatedBy: "usr_ops_2" }, LEVELS[0], { ...LEVELS[0], id: "lv-old", status: "inactive" }]
        : url.includes("check-in-tiers") ? [{ ...TIERS[0], id: "ti-draft", ...DRAFT, updatedBy: "u1" }, { ...TIERS[0], id: "ti-next", status: "scheduled", effectiveFrom: "2027-01-01" }, ...TIERS]
          : url.includes("birthday-rules") ? BIRTHDAYS : { businessDate: "2026-12-24" }));
    const setGlobalError = vi.fn();
    renderPage({ ...makeApi(post), get }, setGlobalError);
    return { post, setGlobalError };
  }
  const text = (id: string) => screen.queryByTestId(id)?.textContent ?? "";

  it("列出各版本、生效起始日期和提交人；本人的草案能撤回，别人的变灰；没有状态下拉", async () => {
    const { post } = mount();
    await waitFor(() => expect(text("member-level-lv-draft")).toContain("待复核"));
    expect(text("member-level-lv-draft")).toContain("李四（usr_ops_2）");
    expect(text("member-level-lv-draft")).toContain("2026年12月28日");
    expect(text("member-level-member_level_1")).toContain("在用");
    expect(text("member-level-lv-old")).toContain("已被替换");
    expect(text("check-in-tier-ti-next")).toContain("待生效");
    for (const label of ["等级状态", "签到阶梯状态", "生日规则状态"]) expect(screen.queryByLabelText(label)).toBeNull();
    expect((screen.getByTestId("config-withdraw-lv-draft") as HTMLButtonElement).disabled).toBe(true);
    expect(text("config-withdraw-hint-lv-draft")).toBe("只有起草人本人或最高权限能撤回");
    expect(screen.queryByTestId("member-level-edit-lv-old")).toBeNull();
    fireEvent.click(screen.getByTestId("config-withdraw-ti-draft"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/config/check_in_tier/ti-draft/withdraw", {}));
  });

  it("修改带出在用那版的值，等级代码、签到天数只读；没填生效起始日期不提交，填了带日期、不带编号和状态，并提示等复核", async () => {
    const { post, setGlobalError } = mount();
    await waitFor(() => expect(screen.queryByTestId("member-level-effective-from")).not.toBeNull());
    expect(text("member-level-form")).toContain("往上调从最高一级开始改，往下调从最低一级开始改，复核照同样顺序");
    expect(text("check-in-tier-form")).toContain("这一档不想单独送，就填和前一档一样，第一档填 0");
    fireEvent.click(screen.getByTestId("member-level-edit-member_level_1"));
    expect((screen.getByLabelText("等级代码") as HTMLInputElement).disabled).toBe(true);
    fireEvent.click(screen.getByTestId("check-in-tier-edit-check_in_tier_1"));
    expect((screen.getByLabelText("连续签到天数") as HTMLInputElement).disabled).toBe(true);
    fireEvent.click(screen.getByTestId("birthday-rule-edit-birthday_rule_1"));
    await waitFor(() => expect(screen.getByTestId("check-in-tier-effective-from").getAttribute("min")).toBe("2026-12-24"));
    for (const form of ["member-level", "check-in-tier", "birthday-rule"]) {
      fireEvent.click(screen.getByTestId(`${form}-save`));
      expect(setGlobalError).toHaveBeenLastCalledWith("请填写生效起始日期");
    }
    expect(screen.getByTestId("member-level-effective-from").getAttribute("min")).toBe("2026-12-24");
    expect(post).not.toHaveBeenCalled();
    for (const form of ["member-level", "check-in-tier", "birthday-rule"]) {
      fill(`${form}-effective-from`, "2026-12-26");
      fireEvent.click(screen.getByTestId(`${form}-save`));
      await waitFor(() => expect((screen.getByTestId(`${form}-effective-from`) as HTMLInputElement).value).toBe(""));
    }
    const bodies = post.mock.calls.map((call) => call[1] as Record<string, unknown>);
    expect(bodies[0]).toEqual({ levelCode: "gold", levelName: "金卡", levelRank: 2, upgradeThreshold: 5000, minUpgradeThreshold: 1000, maxUpgradeThreshold: 9000,
      pointMultiplierBasisPoints: 15000, minPointMultiplierBasisPoints: 10000, maxPointMultiplierBasisPoints: 20000, effectiveFrom: "2026-12-26" });
    expect(bodies[1]).toEqual({ streakDays: 7, awardPoints: 100, minAwardPoints: 50, maxAwardPoints: 200, effectiveFrom: "2026-12-26" });
    expect(bodies[2]).toEqual({ ruleName: "生日双倍", windowType: "birthday_day", multiplierBasisPoints: 20000, minMultiplierBasisPoints: 15000, maxMultiplierBasisPoints: 30000, effectiveFrom: "2026-12-26" });
    expect(text("config-saved-notice")).toBe("已提交，等另一位同事在结算配置中心复核转正");
  });

  it("提交被拒时把后端的话写出来", async () => {
    const { setGlobalError } = mount(vi.fn().mockRejectedValue(new Error("要高于前一级的倍率")));
    await waitFor(() => expect(screen.queryByTestId("birthday-rule-effective-from")).not.toBeNull());
    fireEvent.click(screen.getByTestId("birthday-rule-edit-birthday_rule_1"));
    fill("birthday-rule-effective-from", "2026-12-26");
    fireEvent.click(screen.getByTestId("birthday-rule-save"));
    await waitFor(() => expect(setGlobalError).toHaveBeenLastCalledWith("要高于前一级的倍率"));
  });
});
