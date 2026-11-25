import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import { LeasingWorkbenchPage } from "./LeasingWorkbenchPage";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState } from "../types";

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

// 品牌库一行夹具（全空时的入口另见文末第 453 条用例）。
const BRAND = { id: "br-1", brandName: "示例品牌", brandType: "intentional", businessType: "retail" };

function makeApi(post = vi.fn().mockResolvedValue({ id: "br-new" })): AdminApiClient {
  return {
    get: vi.fn(async (url: string) => (url.includes("/brands") ? [BRAND] : [])),
    getPaged: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 10 }),
    post,
    put: vi.fn().mockResolvedValue({}),
    patch: vi.fn().mockResolvedValue({}),
    delete: vi.fn().mockResolvedValue({}),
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
  render(<LeasingWorkbenchPage {...props} />);
}

// 引导式流程 phase-5：新增品牌从内联表单改为「＋录入品牌」按钮 → 分步引导弹窗（线索/意向/拉黑不动）。
describe("LeasingWorkbenchPage 引导式录入品牌", () => {
  it("入口→步进→提交携带品牌字段", async () => {
    const post = vi.fn().mockResolvedValue({ id: "br-new" });
    renderPage(makeApi(post));
    await waitFor(() => expect(screen.getByTestId("leasing-brand-create-open")).toBeTruthy());
    fireEvent.click(screen.getByTestId("leasing-brand-create-open"));
    // 步骤1 品牌信息（brandName 有默认值“示例品牌”，改成自定义名）
    fireEvent.change(screen.getByTestId("leasing-brand-name"), { target: { value: "星海连锁" } });
    fireEvent.click(screen.getByTestId("leasing-brand-flow-next"));
    // 确认步 → 提交
    fireEvent.click(screen.getByTestId("leasing-brand-create"));
    await waitFor(() => expect(post.mock.calls.some((c) => c[0] === "/api/v1/leasing/brands")).toBe(true));
    const call = post.mock.calls.find((c) => c[0] === "/api/v1/leasing/brands");
    expect(call?.[1]).toMatchObject({ brandName: "星海连锁", brandType: "intentional", businessType: "retail" });
    // 成功后弹窗关闭
    await waitFor(() => expect(screen.queryByTestId("leasing-brand-flow")).toBeNull());
  });

  it("品牌信息缺品牌名称 → 步内校验拦截，不提交", async () => {
    const post = vi.fn().mockResolvedValue({});
    renderPage(makeApi(post));
    await waitFor(() => expect(screen.getByTestId("leasing-brand-create-open")).toBeTruthy());
    fireEvent.click(screen.getByTestId("leasing-brand-create-open"));
    // 清空品牌名称
    fireEvent.change(screen.getByTestId("leasing-brand-name"), { target: { value: "" } });
    fireEvent.click(screen.getByTestId("leasing-brand-flow-next"));
    await waitFor(() => expect(screen.getByTestId("leasing-brand-flow-error").textContent).toContain("品牌名称"));
    expect(screen.queryByTestId("leasing-brand-create")).toBeNull();
    expect(post.mock.calls.some((c) => c[0] === "/api/v1/leasing/brands")).toBe(false);
  });
});

// 第十八批 CX 段第 453 条 453-R1（BSM:582「已经改造的包括：新建商户、录入招商线索/品牌……」；PGM:500 招商获客前链）：
// 线索、意向、品牌全空时「＋ 新建线索」「＋ 录入品牌」照样在，「暂无数据」只占表格区。
describe("LeasingWorkbenchPage 全空时也能新建第一条（第 453 条）", () => {
  it("线索、意向、品牌都没有：新建线索与录入品牌入口都在，点新建线索弹出引导", async () => {
    renderPage({ ...makeApi(), get: vi.fn(async () => []) } as unknown as AdminApiClient);
    await waitFor(() => expect(screen.queryByTestId("leasing-lead-create-open")).not.toBeNull());
    expect(screen.queryByTestId("leasing-brand-create-open")).not.toBeNull();
    fireEvent.click(screen.getByTestId("leasing-lead-create-open"));
    await waitFor(() => expect(screen.queryByTestId("leasing-lead-flow")).not.toBeNull());
  });
});
