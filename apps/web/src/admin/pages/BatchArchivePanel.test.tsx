// 文件版本：V0.02
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { BatchArchivePanel } from "./BatchArchivePanel";
import { ARCHIVED_CATEGORIES, displayName } from "./ArchivedContentPage";
import { AdminApi } from "../client/adminClient";
import type { EffectivePermissionsState } from "../types";

// 第 454 条 454-R3（BSM:569「逐条存档属日常操作，不用审批；但一次性存档超过后台配置条数的，或整店、整类存档的，须经审批后执行
// （业务参数，按综合体可配，须同时配置上下限）」）：已存档内容页的「批量存档」块——多选存档、我的申请（批准后执行）、条数上限设置。
const PRODUCTS = [
  { id: "p1", bar_id: "bar_1", product_name: "冬季热红酒", archived_at: null },
  { id: "p2", bar_id: "bar_1", product_name: "姜汁啤酒", archived_at: null },
  { id: "p3", bar_id: "bar_1", product_name: "桂花酒酿", archived_at: null },
  { id: "p9", bar_id: "bar_1", product_name: "已下线冰沙", archived_at: "2026-11-01T02:00:00Z" },
];
const MINE = [
  { id: "abr_ok", kind: "bar_product", item_count: 3, whole_store_id: null, whole_kind: false, reason: "换季下架", status: "approved",
    review_id: "review_0", created_at: "2026-11-20T02:00:00Z" },
  { id: "abr_wait", kind: "bar_product", item_count: 2, whole_store_id: "bar_1", whole_kind: false, reason: "换季下架", status: "pending_approval",
    review_id: "review_2", summary: "酒吧商品 2 条（酒吧甲：冬季热红酒、姜汁啤酒），本综合体一次性存档上限 5 条，整店存档，理由：换季下架",
    created_at: "2026-12-08T02:00:00Z" },
  { id: "abr_no", kind: "bar_product", item_count: 2, whole_store_id: null, whole_kind: true, reason: "清理", status: "rejected",
    review_id: "review_3", summary: "酒吧商品 2 条（酒吧甲：桂花酒酿、姜汁啤酒），本综合体一次性存档上限 5 条，整类存档（商品分类「鸡尾酒」），理由：清理",
    reject_comment: "勾错了，重提", created_at: "2026-12-07T02:00:00Z" },
  { id: "abr_gone", kind: "bar_product", item_count: 2, whole_store_id: null, whole_kind: true, reason: "停售", status: "withdrawn",
    review_id: "review_4", created_at: "2026-12-06T02:00:00Z" },
];

function json(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }),
    { status: 200, headers: { "content-type": "application/json" } });
}

function perms(...grants: string[]): EffectivePermissionsState {
  return { status: "ready", value: { grants, denies: [], wildcard: false } };
}

function renderPanel(state: EffectivePermissionsState, onArchived?: () => void) {
  const fetchMock = vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const method = init?.method ?? "GET";
    if (method === "POST" && url.endsWith("/api/v1/ops/batch-archives")) {
      return Promise.resolve(json({ id: "abr_1", kind: "bar_product", item_count: 2, status: "pending_approval", review_id: "review_1" }));
    }
    if (method === "POST" && url.endsWith("/execute")) return Promise.resolve(json({ id: "abr_ok", kind: "bar_product", item_count: 3, status: "executed" }));
    if (method === "POST" && url.endsWith("/withdraw")) return Promise.resolve(json({ id: "abr_wait", kind: "bar_product", item_count: 2, status: "withdrawn" }));
    if (method === "PUT") return Promise.resolve(json({ project_id: "prj_1", configured: true, limit_count: 5, limit_min: 1, limit_max: 50 }));
    if (url.includes("/api/v1/bar/products")) return Promise.resolve(json(PRODUCTS));
    if (url.endsWith("/api/v1/ops/batch-archives")) return Promise.resolve(json(MINE));
    if (url.endsWith("/api/v1/platform/projects")) return Promise.resolve(json([{ id: "prj_1", name: "长沙综合体" }]));
    if (url.includes("/api/v1/ops/batch-archive-limits/")) return Promise.resolve(json({ project_id: "prj_1", configured: false }));
    return Promise.resolve(json([]));
  });
  vi.stubGlobal("fetch", fetchMock);
  render(<BatchArchivePanel api={new AdminApi("test-token")} effectivePermissions={state} setGlobalError={vi.fn()}
    categories={ARCHIVED_CATEGORIES} nameOf={displayName} onArchived={onArchived} />);
  return fetchMock;
}

function sent(fetchMock: ReturnType<typeof vi.fn>, method: string, suffix: string) {
  return fetchMock.mock.calls.filter(([url, init]) => (init?.method ?? "GET") === method && String(url).endsWith(suffix))
    .map(([, init]) => JSON.parse(String(init?.body ?? "{}")) as Record<string, unknown>);
}

describe("已存档内容页「批量存档」块（第 454 条）", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("列出未存档的酒吧商品，勾两条填理由提交：请求带分类、所选编号与理由；走审批时提示审批单号", async () => {
    const onArchived = vi.fn();
    const fetchMock = renderPanel(perms("bar.product.manage"), onArchived);
    await waitFor(() => expect(screen.getByTestId("batch-archive-row-p1")).toBeTruthy());
    expect(screen.queryByTestId("batch-archive-row-p9")).toBeNull();

    fireEvent.click(screen.getByTestId("batch-archive-check-p1"));
    fireEvent.click(screen.getByTestId("batch-archive-check-p2"));
    fireEvent.change(screen.getByTestId("batch-archive-reason"), { target: { value: "换季下架" } });
    fireEvent.click(screen.getByTestId("batch-archive-submit"));
    await waitFor(() => expect(sent(fetchMock, "POST", "/api/v1/ops/batch-archives")).toHaveLength(1));
    expect(sent(fetchMock, "POST", "/api/v1/ops/batch-archives")[0]).toMatchObject({ kind: "bar_product", item_ids: ["p1", "p2"], reason: "换季下架" });
    expect(sent(fetchMock, "POST", "/api/v1/ops/batch-archives")[0]).not.toHaveProperty("final_approver_id");
    await waitFor(() => expect(screen.getByTestId("batch-archive-result")).toHaveTextContent("已提交审批（审批单号 review_1）"));
    await waitFor(() => expect(sent(fetchMock, "GET", "/api/v1/ops/batch-archives")).toHaveLength(2));
    expect(onArchived).not.toHaveBeenCalled();
  });

  it("填了最终审批人的，请求体带最终审批人", async () => {
    const fetchMock = renderPanel(perms("bar.product.manage"));
    await waitFor(() => expect(screen.getByTestId("batch-archive-row-p3")).toBeTruthy());
    fireEvent.click(screen.getByTestId("batch-archive-check-p3"));
    fireEvent.change(screen.getByTestId("batch-archive-reason"), { target: { value: "停售" } });
    fireEvent.change(screen.getByTestId("batch-archive-approver"), { target: { value: "usr_gm" } });
    fireEvent.click(screen.getByTestId("batch-archive-submit"));
    await waitFor(() => expect(sent(fetchMock, "POST", "/api/v1/ops/batch-archives")).toHaveLength(1));
    expect(sent(fetchMock, "POST", "/api/v1/ops/batch-archives")[0]).toMatchObject({ item_ids: ["p3"], final_approver_id: "usr_gm" });
  });

  it("我的申请里已通过的行显示「已通过，待执行」，点执行发执行请求", async () => {
    const onArchived = vi.fn();
    const fetchMock = renderPanel(perms("bar.product.manage"), onArchived);
    await waitFor(() => expect(screen.getByTestId("batch-archive-request-abr_ok")).toHaveTextContent("已通过，待执行"));
    expect(screen.getByTestId("batch-archive-request-abr_ok")).toHaveTextContent("酒吧商品");
    fireEvent.click(screen.getByTestId("batch-archive-execute-abr_ok"));
    await waitFor(() => expect(sent(fetchMock, "POST", "/api/v1/ops/batch-archives/abr_ok/execute")).toHaveLength(1));
    await waitFor(() => expect(onArchived).toHaveBeenCalledTimes(1));
  });

  // 第十八批裁决 104 第 3 题（J454-19，规矩 48）：没批的申请人自己撤回；已批未执行的不点执行即可，不给撤回。
  it("待审批的申请可撤回，点了发撤回请求并重读我的申请；已通过的行没有撤回，已撤回的行显示「已撤回」", async () => {
    const fetchMock = renderPanel(perms("bar.product.manage"));
    await waitFor(() => expect(screen.queryByTestId("batch-archive-withdraw-abr_wait")).not.toBeNull());
    expect(screen.queryByTestId("batch-archive-withdraw-abr_ok")).toBeNull();
    expect(screen.queryByTestId("batch-archive-withdraw-abr_gone")).toBeNull();
    expect(screen.getByTestId("batch-archive-request-abr_gone")).toHaveTextContent("已撤回");
    const reads = () => sent(fetchMock, "GET", "/api/v1/ops/batch-archives").length;
    const before = reads();
    fireEvent.click(screen.getByTestId("batch-archive-withdraw-abr_wait"));
    await waitFor(() => expect(sent(fetchMock, "POST", "/api/v1/ops/batch-archives/abr_wait/withdraw")).toHaveLength(1));
    await waitFor(() => expect(reads()).toBe(before + 1));
  });

  // J454-23、J454-28（规矩 19）：写店名与对象名称（申请内容摘要 summary）、审批单号与进度，驳回的附驳回意见（同 18CW 首页送审写法）。
  it("我的批量存档申请写申请内容摘要（店名、存档对象名称）、审批单号与进度，驳回的附驳回意见", async () => {
    renderPanel(perms("bar.product.manage"));
    await waitFor(() => expect(screen.queryByTestId("batch-archive-request-abr_wait")?.textContent ?? "").toContain("酒吧甲"));
    expect(Array.from(screen.getByTestId("batch-archive-requests").querySelectorAll("th")).map((th) => th.textContent))
      .toEqual(["分类", "摘要", "条数", "整店／整类", "理由", "审批单号", "状态", "提交时间", "操作"]);
    const waiting = screen.getByTestId("batch-archive-request-abr_wait").textContent ?? "";
    for (const part of ["冬季热红酒、姜汁啤酒", "整店", "review_2", "待审批"]) expect(waiting).toContain(part);
    const rejected = screen.getByTestId("batch-archive-request-abr_no").textContent ?? "";
    expect(rejected).toContain("review_3");
    expect(rejected).toContain("已驳回，驳回意见：勾错了，重提");
  });

  // 第 721 条（规矩 65；规矩 36；18DT 控制席判定第 2 点）：域公司只读看得到的本域商户员工（read_only）不能存档，不进可勾选候选，「全选」也选不上。
  it("员工档案的只读行不进批量存档候选，可办理的照常列出", async () => {
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL) => Promise.resolve(json(String(input).includes("/api/v1/staff/profiles")
      ? { items: [{ id: "stf-own", name: "本公司员工", archived_at: null, read_only: false }, { id: "stf-ro", name: "联营酒吧员工", archived_at: null, read_only: true }] }
      : []))));
    render(<BatchArchivePanel api={new AdminApi("test-token")} effectivePermissions={perms("staff.profile.submit")} setGlobalError={vi.fn()}
      categories={ARCHIVED_CATEGORIES} nameOf={displayName} />);
    await waitFor(() => expect(screen.getByTestId("batch-archive-row-stf-own")).toBeTruthy());
    expect(screen.queryByTestId("batch-archive-row-stf-ro")).toBeNull();
  });

  it("没有综合体查看权限不显示条数上限；有查看与管理权限的选综合体后回显未配置，保存发 PUT 带上限值与上下限", async () => {
    renderPanel(perms("bar.product.manage"));
    await waitFor(() => expect(screen.getByTestId("batch-archive-row-p1")).toBeTruthy());
    expect(screen.queryByTestId("batch-archive-limit-form")).toBeNull();
    cleanup();
    vi.unstubAllGlobals();

    const fetchMock = renderPanel(perms("bar.product.manage", "governance.project.view", "governance.project.manage"));
    await waitFor(() => expect(screen.getByTestId("batch-archive-limit-state")).toHaveTextContent("未配置：一次多于 1 条即须审批"));
    fireEvent.change(screen.getByTestId("batch-archive-limit-count"), { target: { value: "5" } });
    fireEvent.change(screen.getByTestId("batch-archive-limit-min"), { target: { value: "1" } });
    fireEvent.change(screen.getByTestId("batch-archive-limit-max"), { target: { value: "50" } });
    fireEvent.click(screen.getByTestId("batch-archive-limit-save"));
    await waitFor(() => expect(sent(fetchMock, "PUT", "/api/v1/ops/batch-archive-limits/prj_1")).toHaveLength(1));
    expect(sent(fetchMock, "PUT", "/api/v1/ops/batch-archive-limits/prj_1")[0]).toMatchObject({ limit_count: 5, limit_min: 1, limit_max: 50 });
  });
});
