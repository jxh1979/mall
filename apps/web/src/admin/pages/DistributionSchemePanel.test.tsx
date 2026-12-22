// 文件版本：V0.03
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { DistributionSchemePanel } from "./DistributionSchemePanel";
import { AdminApi } from "../client/adminClient";
import type { EffectivePermissionsState } from "../types";

// 第十八批 DP 段第 619 条（改-14「按建议」：短期经营激励只许娱乐平台公司的人提交；规矩 36 事先知道必被拒的先变灰）：不是娱乐平台公司的人
// （含派驻期内的人员），激励按钮按总览各版 incentive_submittable 置灰并写明原因。走真实 AdminApi（蛇形键转驼峰），假响应用文本体。
const MANAGE_PERMS: EffectivePermissionsState = {
  status: "ready", value: { grants: ["settlement.config.view", "settlement.config.manage"], denies: [], wildcard: false },
};
const REASON = "短期经营激励只能由娱乐平台公司的人员提交，派驻期内的人员不能提交";

// 第 713 条（规矩 48 送审没批的能撤回）、第 714 条（规矩 31：提交人与方案起草人都不能批，最高权限除外）：待审激励行。
const APPROVER_PERMS: EffectivePermissionsState = {
  status: "ready", value: { grants: ["settlement.config.view", "settlement.config.manage", "settlement.bill.special_approve"], denies: [], wildcard: false },
};
function pendingScheme() {
  const data = scheme(true);
  return { ...data, versions: [{ ...data.versions[0], status: "draft", state: "draft", drafted_by: "u_drafter" }],
    incentive_applications: [{ ...data.incentive_applications[0], status: "pending", submitted_by: "u_submitter", decided_by: null }] };
}
const renderAs = (id: string, username = id) => render(<DistributionSchemePanel api={new AdminApi("test-token")}
  effectivePermissions={APPROVER_PERMS} user={{ id, username } as never} />);

// 凭激励转正、生效中的版本（有已批准且定了有效期的激励）：可提交重审，按钮出现。
function scheme(submittable: boolean) {
  return {
    notice_period: { period_value: 1, period_unit: "month", min_value: 1, max_value: 3 },
    versions: [{ id: "tdsv_e1", project_id: "p1", status: "notified", state: "effective", drafted_by: "u2", approved_by: "u3",
      notified_at: "2026-06-01T02:00:00Z", effective_at: "2026-07-01T02:00:00Z", incentive_submittable: submittable,
      tiers: [{ participant_count: 1, rank_no: 1, share_bps: 10000, min_bps: 9000, max_bps: 10000 }], first_segment: [] }],
    missing_rows: [],
    incentive_applications: [{ id: "pia_e1", scheme_version_id: "tdsv_e1", project_id: "p1", kind: "initial", status: "approved",
      reason: "开业季保底", term_value: 3, term_unit: "month", max_excess_cent: 527, trial_result: [],
      submitted_by: "u2", submitted_at: "2026-06-01T00:00:00Z", decided_by: "u3", decided_at: "2026-06-01T01:00:00Z",
      decision_note: null, valid_from: "2026-07-01T02:00:00Z", valid_until: "2026-10-01T02:00:00Z" }],
  };
}

function stubScheme(data: unknown) {
  vi.stubGlobal("fetch", vi.fn().mockImplementation(() => Promise.resolve(new Response(
    JSON.stringify({ success: true, code: "OK", message: "success", data }),
    { status: 200, headers: { "content-type": "application/json" } }))));
}

describe("DistributionSchemePanel 短期经营激励提交人（第 619 条）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("不是娱乐平台公司的人：激励按钮置灰，提示写明只能由娱乐平台公司的人员提交", async () => {
    stubScheme(scheme(false));
    render(<DistributionSchemePanel api={new AdminApi("test-token")} effectivePermissions={MANAGE_PERMS} />);

    await waitFor(() => expect(screen.queryByTestId("distribution-scheme-incentive-tdsv_e1")?.hasAttribute("disabled")).toBe(true));
    expect(screen.getByTestId("distribution-scheme-incentive-tdsv_e1").getAttribute("title")).toBe(REASON);
  });

  it("娱乐平台公司的人：激励按钮可点、不带置灰提示", async () => {
    stubScheme(scheme(true));
    render(<DistributionSchemePanel api={new AdminApi("test-token")} effectivePermissions={MANAGE_PERMS} />);

    await waitFor(() => expect(screen.queryByTestId("distribution-scheme-incentive-tdsv_e1")).not.toBeNull());
    expect(screen.getByTestId("distribution-scheme-incentive-tdsv_e1").hasAttribute("disabled")).toBe(false);
    expect(screen.getByTestId("distribution-scheme-incentive-tdsv_e1").getAttribute("title")).toBeNull();
  });
});

// 第十八批 FS 段第 600 条（BSM:576 最高权限本人发起的不需要任何审批；规矩 37 名实一致）：本人提交试算通过即转正并逐家通告、收不回，按钮不能还写「草案」；
// 试算不过的照存为草案、接口仍返回成功，须说明没转正。
describe("DistributionSchemePanel 最高权限本人提交即转正（第 600 条）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });
  const MASTER = { id: "usr_master_authority", username: "master-authority", accountType: "platform_admin" };
  const texts = () => ["distribution-scheme-save", "distribution-scheme-notice-save"].map((id) => screen.getByTestId(id).textContent);

  it("两个提交按钮：最高权限写明提交即转正，其他人仍是保存草案", async () => {
    stubScheme(scheme(true));
    const view = render(<DistributionSchemePanel api={new AdminApi("test-token")} effectivePermissions={MANAGE_PERMS} user={MASTER} />);
    await waitFor(() => expect(texts()).toEqual(["提交（试算通过即转正并通告）", "提交（最高权限本人提交即转正）"]));

    view.rerender(<DistributionSchemePanel api={new AdminApi("test-token")} effectivePermissions={MANAGE_PERMS}
      user={{ id: "u2", username: "finance", accountType: "staff" }} />);
    expect(texts()).toEqual(["保存草案", "保存通告期草案"]);
  });

  it.each([
    ["draft", "试算没通过，已存为草案；点「复核转正」可看原因。"],
    ["pending", null],
  ])("最高权限提交后新版本是 %s：提示为 %s", async (state, message) => {
    const ok = (data: unknown) => new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }),
      { status: 200, headers: { "content-type": "application/json" } });
    const base = scheme(true);
    const before = { ...base, versions: [{ ...base.versions[0], project_id: null }] };
    const after = { ...before, versions: [...before.versions, { ...before.versions[0], id: "tdsv_new", status: state, state }] };
    let posted = false;
    vi.stubGlobal("fetch", vi.fn().mockImplementation((_input: RequestInfo | URL, init?: RequestInit) => {
      if ((init?.method ?? "GET").toUpperCase() !== "POST") return Promise.resolve(ok(posted ? after : before));
      posted = true;
      return Promise.resolve(ok("tdsv_new"));
    }));
    render(<DistributionSchemePanel api={new AdminApi("test-token")} effectivePermissions={MANAGE_PERMS} user={MASTER} />);
    await waitFor(() => expect((screen.getByTestId("distribution-scheme-save") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("distribution-scheme-save"));

    await waitFor(() => expect(screen.queryByTestId("distribution-scheme-version-tdsv_new")).not.toBeNull());
    await waitFor(() => expect((screen.getByTestId("distribution-scheme-save") as HTMLButtonElement).disabled).toBe(false));
    expect(screen.queryByTestId("distribution-scheme-error")?.textContent ?? null).toBe(message);
  });
});

describe("DistributionSchemePanel 激励申请的撤回与审批人（第 713、714 条）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("提交人：看得到撤回、点了打 withdraw；批准驳回置灰并写明原因", async () => {
    stubScheme(pendingScheme());
    renderAs("u_submitter");

    await waitFor(() => expect(screen.queryByTestId("distribution-scheme-incentive-withdraw-pia_e1")).not.toBeNull());
    expect(screen.getByTestId("distribution-scheme-incentive-approve-pia_e1").hasAttribute("disabled")).toBe(true);
    fireEvent.click(screen.getByTestId("distribution-scheme-incentive-withdraw-pia_e1"));
    await waitFor(() => expect(vi.mocked(fetch).mock.calls.some(([url, init]) => init?.method === "POST"
      && String(url).endsWith("/api/v1/settlement/config/incentive-applications/pia_e1/withdraw"))).toBe(true));
  });

  it("方案起草人：别人代提的也不能批准驳回，写明原因，没有撤回", async () => {
    stubScheme(pendingScheme());
    renderAs("u_drafter");

    await waitFor(() => expect(screen.queryByTestId("distribution-scheme-incentive-approve-pia_e1")?.hasAttribute("disabled")).toBe(true));
    expect(screen.getByTestId("distribution-scheme-incentive-reject-pia_e1").hasAttribute("disabled")).toBe(true);
    expect(screen.getByTestId("distribution-scheme-incentive-self-pia_e1").textContent)
      .toBe("提交人与方案起草人不能审批这份激励申请，须另一位有平台审批权限的人审批");
    expect(screen.queryByTestId("distribution-scheme-incentive-withdraw-pia_e1")).toBeNull();
  });

  it("另一位审批人：可批准、没有撤回；最高权限：可批准也可撤回", async () => {
    stubScheme(pendingScheme());
    const other = renderAs("u_other");
    await waitFor(() => expect(screen.queryByTestId("distribution-scheme-incentive-approve-pia_e1")?.hasAttribute("disabled")).toBe(false));
    expect(screen.queryByTestId("distribution-scheme-incentive-withdraw-pia_e1")).toBeNull();
    other.unmount();

    renderAs("usr_master_authority", "master-authority");
    await waitFor(() => expect(screen.queryByTestId("distribution-scheme-incentive-withdraw-pia_e1")).not.toBeNull());
    expect(screen.getByTestId("distribution-scheme-incentive-approve-pia_e1").hasAttribute("disabled")).toBe(false);
  });
});
