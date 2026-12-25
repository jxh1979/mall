// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { RevenueAttributionTable, type RevenueAttribution } from "./RevenueAttributionTable";
import { SettlementConfigPage } from "./SettlementConfigPage";
import type { AdminApiClient, EffectivePermissionsState } from "../types";

const PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
const FALLBACK: RevenueAttribution = {
  id: "all", projectId: null, projectName: null, revenueStream: "venue_rent", beneficiaryKind: "entity", managementEntityId: "be_city",
  managementEntityName: "甲城市项目公司", status: "active", effectiveFrom: null, updatedBy: "u9", canHandle: true,
};
const OWN: RevenueAttribution = {
  ...FALLBACK, id: "own", projectId: "prj_1", projectName: "一号综合体", managementEntityId: "be_city2", managementEntityName: "乙城市项目公司",
  effectiveFrom: "2026-12-01",
};
const cells = (id: string) => Array.from(screen.getByTestId(`revenue-attribution-${id}`).children).map((cell) => cell.textContent);
const button = (id: string) => screen.getByTestId(`revenue-attribution-archive-${id}`) as HTMLButtonElement;

function renderTable(rows: RevenueAttribution[], isMaster = false) {
  render(<RevenueAttributionTable rows={rows} userId="u1" isMaster={isMaster} busy={null} effectivePermissions={PERMS} onArchive={vi.fn()} />);
}

afterEach(() => vi.restoreAllMocks());

describe("现在每类收入归谁（第 1205、1232 条）", () => {
  it("1205-R1：全平台、本综合体、待生效、一行都没有的各自写明；订台低消、非散台服务费没有配置行时不提示", async () => {
    renderTable([FALLBACK, OWN, { ...OWN, id: "next", status: "scheduled", effectiveFrom: "2027-01-01" },
      { ...FALLBACK, id: "bar", revenueStream: "table_dining", beneficiaryKind: "per_merchant", managementEntityId: null, managementEntityName: null }]);
    await waitFor(() => expect(screen.queryByTestId("revenue-attribution-table")).not.toBeNull());
    expect(cells("all").slice(0, 5)).toEqual(["场地租金 / 商业租金", "全平台", "甲城市项目公司", "在用", "从一开始"]);
    expect(cells("own").slice(0, 5)).toEqual(["场地租金 / 商业租金", "一号综合体", "乙城市项目公司", "在用", "2026年12月1日"]);
    expect(cells("next").slice(0, 5)).toEqual(["场地租金 / 商业租金", "一号综合体", "乙城市项目公司", "待生效", "2027年1月1日"]);
    expect(cells("bar").slice(0, 3)).toEqual(["订台低消 / 二次消费 / 额外酒水", "全平台", "各商户自己"]);
    expect(screen.getByTestId("revenue-attribution-missing-supply_goods").textContent).toBe("向商户供货的货款还没指定归哪家公司");
    expect(screen.queryByTestId("revenue-attribution-missing-venue_rent")).toBeNull();
    expect(screen.queryByTestId("revenue-attribution-missing-bar_service_fee")).toBeNull();
    expect(screen.queryByTestId("revenue-attribution-archive-next")).toBeNull();
  });

  it("1232-R1：办不了的、下线后没有公司的、最后操作人是本人的，下线变灰并写明原因", async () => {
    const venue = { ...FALLBACK, updatedBy: "u1" };
    renderTable([venue, { ...OWN, updatedBy: "u1" }, { ...OWN, id: "other", projectId: "prj_2", canHandle: false },
      { ...OWN, id: "alone", revenueStream: "supply_goods" }, { ...OWN, id: "ok", projectId: "prj_3" }]);
    await waitFor(() => expect(screen.queryByTestId("revenue-attribution-hint-all")?.textContent).toBe("下线后这类收入没有归属公司，要换公司请直接改归属"));
    expect(screen.getByTestId("revenue-attribution-hint-alone").textContent).toBe("下线后这类收入没有归属公司，要换公司请直接改归属");
    expect(screen.getByTestId("revenue-attribution-hint-other").textContent).toBe("这份所属的综合体不在你能办的范围内");
    expect(screen.getByTestId("revenue-attribution-hint-own").textContent).toBe("要由另一位同事下线");
    for (const id of ["all", "alone", "other", "own"]) expect(button(id).disabled).toBe(true);
    expect(button("ok").disabled).toBe(false);
    expect(screen.queryByTestId("revenue-attribution-hint-ok")).toBeNull();
  });

  it("1232-R1：最高权限本人最后操作的也能下线", async () => {
    renderTable([FALLBACK, { ...OWN, updatedBy: "u1" }], true);
    await waitFor(() => expect((screen.queryByTestId("revenue-attribution-archive-own") as HTMLButtonElement | null)?.disabled).toBe(false));
  });

  it("1232-R1：在结算配置中心点下线，填原因后发到这一行的下线接口", async () => {
    const post = vi.fn().mockResolvedValue({});
    const get = vi.fn().mockResolvedValue({ platformDefaults: [], pendingDraftCount: 0, pendingDrafts: [], revenueAttributions: [FALLBACK, OWN] });
    const api = { get, post, getPaged: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 10 }), put: vi.fn(), patch: vi.fn(), delete: vi.fn() } as unknown as AdminApiClient;
    render(<SettlementConfigPage api={api} user={{ id: "u1", username: "finance", accountType: "platform_admin" }} setActionResult={vi.fn()}
      setGlobalError={vi.fn()} effectivePermissions={PERMS} />);
    await waitFor(() => expect((screen.queryByTestId("revenue-attribution-archive-own") as HTMLButtonElement | null)?.disabled).toBe(false));
    vi.spyOn(window, "prompt").mockReturnValue("改回全平台默认");
    fireEvent.click(button("own"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/config/revenue_stream_attribution/own/archive",
      expect.objectContaining({ archiveReason: "改回全平台默认", idempotencyKey: expect.any(String) })));
  });
});
