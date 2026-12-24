// 文件版本：V0.02
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { AdminApi } from "../client/adminClient";
import type { AdminUser, EffectivePermissionsState } from "../types";
import { OpsReadinessPage } from "./OpsReadinessPage";

// 第 1058 条 1058-R3（BSM「上线前必须指定的工作」：「有一项没填完，就不能确认上线。本综合体用不到的项目，写明原因后标为不适用。」
// 「系统查不到的，由负责人填写结果并附凭证。全部完成后由最高权限本人确认上线；谁填的、谁确认的、什么时间，都要留痕。」）。
// 真实页面经真实客户端，只桩网络层，响应按后端蛇形键。
const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
const VIEW_ONLY: EffectivePermissionsState = { status: "ready", value: { grants: ["ops.production_readiness.view"], denies: [], wildcard: false } };
const STAFF: AdminUser = { id: "u1", username: "admin", accountType: "platform_admin", organizationId: "p-1" };
const MASTER: AdminUser = { id: "usr_master_authority", username: "master-authority", accountType: "platform_admin" };

const EMPTY = { status: "done", missing: [], result: null, evidence_attachment_ids: [], not_applicable_reason: null, filled_by: null, filled_by_name: null, filled_at: null };
const COMPANY = { ...EMPTY, key: "company_profiles", category: "人员与权限", name: "综合体和各公司的正式资料", mode: "auto", fill_where: "公司资料在「组织与商户档案」",
  page_ids: ["ADM-GOV-002"], fill_owner: "平台管理员按营业执照填", status: "missing", missing: ["「甲公司」还是出厂占位名，要改成营业执照上的名称"] };
const OWNERS = { ...EMPTY, key: "shop_owners", category: "人员与权限", name: "每家店的店长、当班经理和财务负责人", mode: "manual", fill_where: "在本页填写",
  page_ids: [], fill_owner: "各店负责人", status: "missing", missing: ["写明每家店三个人的姓名"] };
const DEPOSIT = { ...EMPTY, key: "deposit_rules", category: "门店与现场", name: "订台定金规则", mode: "auto", fill_where: "「卡座与订台」的「定金规则」",
  page_ids: ["ADM-BAR-001"], fill_owner: "各酒吧店长", status: "not_applicable", not_applicable_reason: "本综合体没有酒吧",
  filled_by: "u1", filled_by_name: "张工", filled_at: "2027-01-05T02:00:00Z" };
const SMS = { ...EMPTY, key: "sms_voice", category: "对外接入与安装", name: "短信和语音服务商", mode: "manual", fill_where: "在本页填写", page_ids: [], fill_owner: "信息技术",
  result: "已接通", evidence_attachment_ids: ["att-1"], filled_by: "u1", filled_by_name: "张工", filled_at: "2027-01-05T02:00:00Z" };

const PROJECTS = [{ id: "p-1", name: "东湖综合体" }, { id: "p-2", name: "南山综合体" }];
const setGlobalError = vi.fn();

type Write = { method: string; url: string; body: Record<string, unknown> | FormData };

function reply(data: unknown, status = 200) {
  return new Response(JSON.stringify(status === 200 ? { success: true, code: "OK", message: "success", data }
    : { success: false, code: "CONFLICT", message: data }), { status, headers: { "content-type": "application/json" } });
}

function renderPage(items: unknown[], { user = STAFF, perms = ADMIN_PERMS, fails = 0, projects = PROJECTS, listStatus = 200 }: {
  user?: AdminUser; perms?: EffectivePermissionsState; fails?: number; projects?: typeof PROJECTS; listStatus?: number } = {}) {
  setGlobalError.mockClear();
  const writes: Write[] = [];
  let confirmation: unknown = null;
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const method = (init?.method ?? "GET").toUpperCase();
    if (method !== "GET") {
      writes.push({ method, url, body: init?.body instanceof FormData ? init.body : JSON.parse(String(init?.body)) as Record<string, unknown> });
      if (url.includes("/attachments/upload")) return Promise.resolve(reply({ id: "att-new" }));
      if (url.endsWith("/confirm")) confirmation = { confirmed_by: "usr_master_authority", confirmed_by_name: "最高权限", confirmed_at: "2027-01-06T04:30:00Z" };
      return Promise.resolve(reply({}));
    }
    if (url.includes("/platform/projects")) {
      const status = listStatus;
      listStatus = 200;
      return Promise.resolve(reply(status === 200 ? { items: projects, page: 1, page_size: 500, total: projects.length } : "清单没读到", status));
    }
    if (url.includes("/ops/go-live")) {
      return Promise.resolve(fails-- > 0 ? reply("服务器忙", 409) : reply({ project_id: "p-1", items, confirmation,
        remaining_count: items.filter((item) => (item as { status: string }).status === "missing").length }));
    }
    return Promise.resolve(reply({ items: [{ id: "nas", item_name: "网络存储恢复演练", status: "pending_info" }], page: 1, page_size: 12, total: 1 }));
  }));
  render(<OpsReadinessPage api={new AdminApi()} user={user} setActionResult={vi.fn()} setGlobalError={setGlobalError} effectivePermissions={perms} />);
  return writes;
}

const text = (testId: string) => screen.queryByTestId(testId)?.textContent ?? "";
const goLiveReads = () => vi.mocked(fetch).mock.calls.map(([url]) => String(url)).filter((url) => url.includes("go-live"));

describe("上线流程（ADM-OPS-001）", () => {
  afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); });

  it("默认打开「上线前必须指定」：写还差几项，按类分组列状态、还差什么、去哪里填、由谁填；原有内容在另一个标签", async () => {
    renderPage([COMPANY, OWNERS, DEPOSIT, SMS]);
    await waitFor(() => expect(text("go-live-summary")).toContain("还差 2 项"));
    expect(text("admin-page-title")).toBe("上线流程");
    expect(screen.getAllByTestId("go-live-category").map((node) => node.textContent)).toEqual(["人员与权限（还差 2 项）", "门店与现场", "对外接入与安装"]);
    expect(text("go-live-item-company_profiles")).toContain("还差");
    expect(text("go-live-item-company_profiles")).toContain("「甲公司」还是出厂占位名");
    expect(text("go-live-item-company_profiles")).toContain("平台管理员按营业执照填");
    expect(screen.getByRole("link", { name: "去填写：组织与商户档案" }).getAttribute("href")).toBe("/admin/governance/organizations");
    // 系统核对的项不能人工填结果。
    expect(screen.queryByTestId("go-live-fill-company_profiles")).toBeNull();
    expect(text("go-live-item-deposit_rules")).toContain("不适用");
    expect(text("go-live-item-deposit_rules")).toContain("本综合体没有酒吧");
    expect(text("go-live-item-sms_voice")).toContain("已完成");
    expect(text("go-live-item-sms_voice")).toContain("张工");
    expect(text("go-live-item-sms_voice")).toContain("2027年1月5日");

    expect(screen.queryByTestId("ops-readiness-table")).toBeNull();
    fireEvent.click(screen.getByRole("tab", { name: "技术阻断项与证据" }));
    await waitFor(() => expect(text("ops-readiness-table")).toContain("网络存储恢复演练"));
  });

  it("换综合体按新的综合体重新读取", async () => {
    renderPage([COMPANY]);
    await waitFor(() => expect(text("go-live-summary")).toContain("还差 1 项"));
    fireEvent.change(screen.getByTestId("go-live-project"), { target: { value: "p-2" } });
    await waitFor(() => expect(goLiveReads())
      .toEqual([expect.stringContaining("project_id=p-1"), expect.stringContaining("project_id=p-2")]));
  });

  it("人工项没写结果或没传凭证不发请求；齐了按契约提交", async () => {
    const writes = renderPage([OWNERS]);
    await waitFor(() => expect(screen.getByTestId("go-live-fill-shop_owners")).toBeInTheDocument());
    fireEvent.click(screen.getByTestId("go-live-fill-shop_owners"));
    fireEvent.click(screen.getByTestId("go-live-form-submit"));
    expect(text("go-live-form-error")).toContain("请填写结果");
    fireEvent.change(screen.getByTestId("go-live-text"), { target: { value: " 东湖酒吧：店长王一 " } });
    fireEvent.click(screen.getByTestId("go-live-form-submit"));
    expect(text("go-live-form-error")).toContain("请上传凭证");
    expect(writes).toHaveLength(0);

    const cleared = vi.spyOn(screen.getByTestId("go-live-evidence") as HTMLInputElement, "value", "set");
    fireEvent.change(screen.getByTestId("go-live-evidence"), { target: { files: [new File(["x"], "名单.png", { type: "image/png" })] } });
    await waitFor(() => expect(text("go-live-form")).toContain("名单.png"));
    // 上传后清空文件框：浏览器记着原文件的话，失败或移除后再选同一张不会触发上传。
    expect(cleared).toHaveBeenCalledWith("");
    const form = writes[0]!.body as FormData;
    expect([form.get("business_type"), form.get("business_id")]).toEqual(["go_live_entry", "p-1"]);
    // 按钮转圈时点击会被吞，等转圈停了再点。
    await waitFor(() => expect(screen.getByTestId("go-live-form-submit").className).not.toContain("ant-btn-loading"), { timeout: 5000 });
    fireEvent.click(screen.getByTestId("go-live-form-submit"));
    await waitFor(() => expect(writes).toHaveLength(2));
    expect(writes[1]).toMatchObject({ method: "PUT", url: expect.stringContaining("/api/v1/ops/go-live/items/shop_owners"),
      body: { project_id: "p-1", action: "fill", result: "东湖酒吧：店长王一", evidence_attachment_ids: ["att-new"] } });
    await waitFor(() => expect(screen.queryByTestId("go-live-form")).toBeNull());
  });

  it("标不适用没写原因不发请求；写了原因提交；已标的能撤回", async () => {
    const writes = renderPage([COMPANY, DEPOSIT]);
    await waitFor(() => expect(screen.getByTestId("go-live-not-applicable-company_profiles")).toBeInTheDocument());
    fireEvent.click(screen.getByTestId("go-live-not-applicable-company_profiles"));
    fireEvent.click(screen.getByTestId("go-live-form-submit"));
    expect(text("go-live-form-error")).toContain("请写明不适用的原因");
    expect(writes).toHaveLength(0);
    fireEvent.change(screen.getByTestId("go-live-text"), { target: { value: "没有这家公司" } });
    fireEvent.click(screen.getByTestId("go-live-form-submit"));
    await waitFor(() => expect(writes).toHaveLength(1));
    expect(writes[0]!.body).toMatchObject({ project_id: "p-1", action: "not_applicable", not_applicable_reason: "没有这家公司" });

    await waitFor(() => expect(screen.getByTestId("go-live-withdraw-deposit_rules")).toBeEnabled());
    fireEvent.click(screen.getByTestId("go-live-withdraw-deposit_rules"));
    await waitFor(() => expect(writes).toHaveLength(2));
    expect(writes[1]).toMatchObject({ url: expect.stringContaining("/items/deposit_rules"), body: { project_id: "p-1", action: "withdraw" } });
  });

  it("没齐时最高权限本人的确认按钮也是灰的，并写还差几项", async () => {
    renderPage([OWNERS, SMS], { user: MASTER });
    await waitFor(() => expect(screen.getByTestId("go-live-confirm")).toBeDisabled());
    expect(text("go-live-confirm-hint")).toContain("还差 1 项");
  });

  it("齐了，不是最高权限本人时确认按钮仍是灰的", async () => {
    renderPage([DEPOSIT, SMS]);
    await waitFor(() => expect(screen.getByTestId("go-live-confirm")).toBeDisabled());
    expect(text("go-live-confirm-hint")).toContain("最高权限本人");
  });

  it("最高权限二次确认后提交，页面写明谁在什么时间确认；取消则不提交", async () => {
    const asked = vi.spyOn(window, "confirm").mockReturnValueOnce(false).mockReturnValue(true);
    const writes = renderPage([DEPOSIT, SMS], { user: MASTER });
    await waitFor(() => expect(screen.getByTestId("go-live-confirm")).toBeEnabled());
    fireEvent.click(screen.getByTestId("go-live-confirm"));
    expect(asked).toHaveBeenCalledTimes(1);
    expect(writes).toHaveLength(0);
    fireEvent.click(screen.getByTestId("go-live-confirm"));
    await waitFor(() => expect(text("go-live-confirmed")).toContain("最高权限"));
    expect(text("go-live-confirmed")).toContain("2027年1月6日");
    expect(writes).toEqual([{ method: "POST", url: expect.stringContaining("/api/v1/ops/go-live/confirm"), body: expect.objectContaining({ project_id: "p-1" }) }]);
    expect(screen.queryByTestId("go-live-confirm")).toBeNull();
  });

  it("只有查看权限的人不能填、不能标", async () => {
    renderPage([OWNERS], { perms: VIEW_ONLY });
    await waitFor(() => expect(screen.getByTestId("go-live-fill-shop_owners")).toBeDisabled());
    expect(screen.getByTestId("go-live-not-applicable-shop_owners")).toBeDisabled();
  });

  it("读取失败有提示；重试成功后页面顶部的报错随之清掉", async () => {
    renderPage([COMPANY], { fails: 1 });
    await waitFor(() => expect(text("admin-error")).toContain("服务器忙"));
    expect(setGlobalError).toHaveBeenLastCalledWith(expect.stringContaining("服务器忙"));
    fireEvent.click(screen.getByTestId("admin-retry"));
    await waitFor(() => expect(text("go-live-summary")).toContain("还差 1 项"));
    expect(setGlobalError).toHaveBeenLastCalledWith(null);
  });

  it("新装系统还没有综合体：最高权限看到的是先去新建，不拿所属组织去读上线流程", async () => {
    renderPage([], { user: { ...MASTER, organizationId: "platform-company" }, projects: [] });
    await waitFor(() => expect(document.body.textContent).toContain("还没有综合体，请先在「集团/综合体拓扑」新建"));
    expect(goLiveReads()).toEqual([]);
  });

  it("综合体清单没读到就报错，重试重新读清单", async () => {
    renderPage([COMPANY], { listStatus: 409 });
    await waitFor(() => expect(text("admin-error")).toContain("清单没读到"));
    expect(goLiveReads()).toEqual([]);
    fireEvent.click(screen.getByTestId("admin-retry"));
    await waitFor(() => expect(text("go-live-project")).toContain("南山综合体"));
  });

  it("没有权限读综合体清单的，只办本人所在综合体", async () => {
    renderPage([COMPANY], { listStatus: 403 });
    await waitFor(() => expect(text("go-live-project")).toBe("本人所在综合体"));
    await waitFor(() => expect(goLiveReads()).toEqual([expect.stringContaining("project_id=p-1")]));
  });
});
