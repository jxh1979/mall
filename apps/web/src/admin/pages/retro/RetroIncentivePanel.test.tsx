// 文件版本：V0.02
import { fireEvent, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { fail, ok, renderRetroPanel, stubFetch } from "./retroTestData";

// 第十八批 DH 段第 395 条 E1-RF6 二、E1-R17（追-79「试算会超池就不让提，先走短期激励审批」；2026-12-02「给追溯开一种激励审批：申请人填理由、
// 列出多少张要贴多少，有平台审批权限的人批了，这份追溯才能提」）：提交追溯被 409 拦下且句子里有「追溯激励」→「去申请追溯激励」→ 带同一份五项提交；
// 批准驳回只给持 settlement.bill.special_approve、又不是提交人本人的（最高权限除外）。
const BASE = "/api/v1/settlement/config/retro-applications";
const INCENTIVES = "/api/v1/settlement/config/retro-incentive-applications";
const ROUTE_VERSION = {
  config_type: "channel_fee", config_id: "cfp_route_v2", summary: "支付通路费：全平台默认 · 微信支付 0.6%", effective_from: "2026-11-16",
  activated_at: "2026-11-16T02:00:00Z", project_id: null, merchant_id: null, replaced: false, value_label: "0.6%",
};
const PROJECTS = [{ id: "prj_1", name: "一号综合体", status: "active" }, { id: "prj_2", name: "二号综合体", status: "active" }];
const PENDING = (id: string, submittedBy: string) => ({
  id, config_type: "channel_fee", config_id: "cfp_route_v2", fee_label: "支付通路费", version_label: "微信支付 0.6%", retro_from: "2026-11-01",
  retro_to: "2026-11-15", project_ids: ["prj_1"], reason: "通路费合同晚签", ticket_count: 3, subsidy_cent: 450, status: "pending",
  submitted_by: submittedBy, submitted_at: "2026-11-15T08:00:00Z", tickets: [],
});

describe("追溯激励（E1-RF6）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/");
  });

  it("提交追溯被 409 RETRO_NOT_ALLOWED 拦下、句子里有「追溯激励」→ 去申请追溯激励，面板带同一份版本与起止，填理由提交带五项与理由", async () => {
    const writes = stubFetch((url, method) => {
      if (method === "GET" && url.endsWith(BASE)) return ok({ versions: [ROUTE_VERSION], applications: [] });
      if (url.includes("/platform/projects")) return ok(PROJECTS);
      if (url.includes("/evidence/attachments/upload")) return ok({ id: "att_1" });
      if (method === "POST" && url.endsWith(BASE)) {
        return fail(409, "STATE_CONFLICT", "RETRO_NOT_ALLOWED", "这份追溯会让已卖出的通票超出可分配池，请先申请追溯激励，批准后再提");
      }
      if (url.endsWith(INCENTIVES)) return ok(method === "GET" ? [] : { id: "rti_new", status: "pending" });
      return null;
    });
    renderRetroPanel({ userId: "usr_cfg" });
    await waitFor(() => expect(screen.queryByTestId("retro-config-type")).not.toBeNull());
    fireEvent.change(screen.getByTestId("retro-config-type"), { target: { value: "channel_fee" } });
    fireEvent.change(screen.getByTestId("retro-version"), { target: { value: "cfp_route_v2" } });
    await waitFor(() => expect(screen.queryByTestId("retro-project-prj_2")).not.toBeNull());
    fireEvent.click(screen.getByTestId("retro-project-prj_2"));
    fireEvent.change(screen.getByTestId("retro-from"), { target: { value: "2026-11-01" } });
    fireEvent.change(screen.getByTestId("retro-reason-category"), { target: { value: "late_contract" } });
    fireEvent.change(screen.getByTestId("retro-reason"), { target: { value: "通路费合同晚签" } });
    fireEvent.change(screen.getByTestId("retro-evidence"), { target: { files: [new File(["合同"], "合同.pdf", { type: "application/pdf" })] } });
    await waitFor(() => expect(screen.getByTestId("retro-evidence-list").textContent).toContain("合同.pdf"));
    fireEvent.click(screen.getByTestId("retro-submit"));

    await waitFor(() => expect(screen.queryByTestId("retro-go-incentive")).not.toBeNull());
    expect(screen.getByTestId("retro-error").textContent).toContain("追溯激励");
    fireEvent.click(screen.getByTestId("retro-go-incentive"));
    await waitFor(() => expect(screen.queryByTestId("retro-incentive-form")).not.toBeNull());
    const form = screen.getByTestId("retro-incentive-form").textContent ?? "";
    expect(form).toContain("支付通路费：全平台默认 · 微信支付 0.6%");
    expect(form).toContain("2026年11月1日 至 2026年11月15日");
    fireEvent.change(screen.getByTestId("retro-incentive-reason"), { target: { value: "补贴三张已卖通票，合同晚签" } });
    fireEvent.click(screen.getByTestId("retro-incentive-submit"));
    await waitFor(() => expect(writes.some((w) => w.method === "POST" && w.url.endsWith(INCENTIVES))).toBe(true));
    expect(writes.find((w) => w.url.endsWith(INCENTIVES))?.body).toMatchObject({
      config_type: "channel_fee", config_id: "cfp_route_v2", retro_from: "2026-11-01", retro_to: "2026-11-15", project_ids: ["prj_1"],
      reason: "补贴三张已卖通票，合同晚签",
    });
  });

  it("持 settlement.bill.special_approve 且不是提交人见「批准」「驳回」，自己提交的不见；点批准打 approve", async () => {
    const writes = stubFetch((url, method) => {
      if (method === "GET" && url.endsWith(BASE)) return ok({ versions: [], applications: [] });
      if (url.endsWith(INCENTIVES)) return ok([PENDING("rti_1", "usr_other"), PENDING("rti_2", "usr_cfg")]);
      if (method === "POST") return ok({ id: "rti_1", status: "approved" });
      return null;
    });
    renderRetroPanel({ userId: "usr_cfg" });
    await waitFor(() => expect(screen.queryByTestId("retro-incentive-approve-rti_1")).not.toBeNull());
    expect(screen.getByTestId("retro-incentive-rti_1").textContent).toContain("¥4.50");
    expect(screen.getByTestId("retro-incentive-rti_1").textContent).toContain("待审批");
    expect(screen.queryByTestId("retro-incentive-reject-rti_1")).not.toBeNull();
    expect(screen.queryByTestId("retro-incentive-approve-rti_2")).toBeNull();
    expect(screen.queryByTestId("retro-incentive-reject-rti_2")).toBeNull();
    fireEvent.click(screen.getByTestId("retro-incentive-approve-rti_1"));
    await waitFor(() => expect(writes.some((w) => w.url.endsWith(`${INCENTIVES}/rti_1/approve`))).toBe(true));
  });

  it("第 713 条（规矩 48 送审没批的能撤回）：自己提交的待审行见「撤回」、点了打 withdraw，别人的不见；撤回过的写「已撤回」、不再有按钮", async () => {
    const writes = stubFetch((url, method) => {
      if (method === "GET" && url.endsWith(BASE)) return ok({ versions: [], applications: [] });
      if (url.endsWith(INCENTIVES)) {
        return ok([PENDING("rti_1", "usr_other"), PENDING("rti_2", "usr_cfg"), { ...PENDING("rti_3", "usr_cfg"), status: "withdrawn" }]);
      }
      if (method === "POST") return ok({ id: "rti_2", status: "withdrawn" });
      return null;
    });
    renderRetroPanel({ userId: "usr_cfg" });
    await waitFor(() => expect(screen.queryByTestId("retro-incentive-withdraw-rti_2")).not.toBeNull());
    expect(screen.queryByTestId("retro-incentive-withdraw-rti_1")).toBeNull();
    expect(screen.queryByTestId("retro-incentive-withdraw-rti_3")).toBeNull();
    expect(screen.getByTestId("retro-incentive-rti_3").textContent).toContain("已撤回");
    fireEvent.click(screen.getByTestId("retro-incentive-withdraw-rti_2"));
    await waitFor(() => expect(writes.some((w) => w.url.endsWith(`${INCENTIVES}/rti_2/withdraw`))).toBe(true));
  });
});
