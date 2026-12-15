// 文件版本：V0.01
import { render, screen, waitFor } from "@testing-library/react";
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
