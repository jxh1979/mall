// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { MerchantWorkOrdersPage } from "./MerchantWorkOrdersPage";
import { MerchantZoneWorkOrdersPage } from "./MerchantZoneWorkOrdersPage";
import { MerchantScopePage } from "./MerchantScopePage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 第 432 条 432-R1（BSM:1372「派单到人、跟踪处理、回访验收、统计时效。」；BSM:1380「派单到具体人员或班组，记录处理过程、用料和结果。」）：
// 商户服务工单列表后端每页 100 条；后台主列表、商户专区服务工单页、商户范围页逐页取完，第 101 条（早年未办结）也计入、搜得到、派得了单。
// 夹具：第 1 页（不带 page）100 张已关闭的单，page=2&size=100 回 1 张已提交的「早年空调报修」。修复前三处都只拿到 100 条。
const CLOSED = Array.from({ length: 100 }, (_, i) => ({
  id: `wo-${i}`, merchant_id: "m-1", work_order_type: "repair", title: `已结报修${i}`, priority: "medium", status: "closed",
}));
const OLD = { id: "wo-old", merchant_id: "m-1", work_order_type: "repair", title: "早年空调报修", priority: "medium", status: "created" };
const ARCHIVED = { id: "wo-archived", merchant_id: "m-1", work_order_type: "repair", title: "已存档旧报修", priority: "medium", status: "closed", archived_at: "2026-01-01T00:00:00Z" };
const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

function json(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }),
    { status: 200, headers: { "content-type": "application/json" } });
}

function envelope(items: unknown[], page: number): Response {
  return json({ items, page, page_size: 100, total: items.length });
}

function stubFetch() {
  const fetchMock = vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if ((init?.method ?? "GET") !== "GET") return Promise.resolve(json({ id: "wo-old", status: "assigned" }));
    if (url.includes("/owner-candidates")) return Promise.resolve(json([{ user_id: "usr_pa", username: "pa", staff_name: "张师傅" }]));
    if (url.endsWith("/api/v1/merchant-service/work-orders")) return Promise.resolve(envelope(CLOSED, 1));
    if (url.endsWith("/api/v1/merchant-service/work-orders?page=2&size=100")) return Promise.resolve(envelope([OLD], 2));
    if (url.endsWith("/api/v1/merchant-service/work-orders?include_archived=true")) return Promise.resolve(envelope(CLOSED, 1));
    if (url.endsWith("/api/v1/merchant-service/work-orders?include_archived=true&page=2&size=100")) return Promise.resolve(envelope([OLD, ARCHIVED], 2));
    return Promise.resolve(json([]));
  });
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

function props(user: AdminPageProps["user"]): AdminPageProps {
  return { api: new AdminApi("test-token"), user, setActionResult: vi.fn(), setGlobalError: vi.fn(), effectivePermissions: ADMIN_PERMS, navigateTo: vi.fn() };
}

const posts = (fetchMock: ReturnType<typeof vi.fn>, suffix: string) =>
  fetchMock.mock.calls.filter(([url, init]) => init?.method === "POST" && String(url).endsWith(suffix));

describe("商户服务工单三处列表逐页取完（第 432 条）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/");
  });

  it("后台商户服务工单页：第 101 条计入总数与待处理，搜得到、选中后能派单", async () => {
    const fetchMock = stubFetch();
    render(<MerchantWorkOrdersPage {...props({ id: "u1", username: "admin", accountType: "platform_admin" })} />);
    await waitFor(() => expect(screen.getByTestId("merchant-work-orders-kpi-total")).toHaveTextContent("101"));
    expect(screen.getByTestId("merchant-work-orders-kpi-pending")).toHaveTextContent("1");

    fireEvent.change(screen.getByTestId("merchant-work-orders-search"), { target: { value: "早年" } });
    await waitFor(() => expect(screen.queryByTestId("merchant-work-order-row-wo-old")).not.toBeNull());
    fireEvent.click(screen.getByTestId("merchant-work-order-select-wo-old"));
    await waitFor(() => expect(screen.getByTestId("merchant-work-order-owner-user").textContent).toContain("张师傅（usr_pa）"));
    fireEvent.change(screen.getByTestId("merchant-work-order-owner-user"), { target: { value: "usr_pa" } });
    fireEvent.click(screen.getByTestId("merchant-work-order-assign"));
    await waitFor(() => expect(posts(fetchMock, "/api/v1/merchant-service/work-orders/wo-old/assign")).toHaveLength(1));
  });

  // 收尾复核 F6：勾「显示已存档工单」时路径已带查询串，第 2 页起按 & 接 page、size（第 2 页回 2 条、断言 102，与不勾时的 101 区分开）。
  it("后台商户服务工单页勾「显示已存档工单」：带查询串的路径第 2 页按 & 接 page、size，取完计入总数", async () => {
    const fetchMock = stubFetch();
    render(<MerchantWorkOrdersPage {...props({ id: "u1", username: "admin", accountType: "platform_admin" })} />);
    await waitFor(() => expect(screen.queryByTestId("merchant-work-orders-kpi-total")?.textContent).toBe("101"));
    fireEvent.click(screen.getByTestId("merchant-work-orders-include-archived"));
    await waitFor(() => expect(screen.queryByTestId("merchant-work-orders-kpi-total")?.textContent).toBe("102"));
    expect(fetchMock.mock.calls.some(([url, init]) => (init?.method ?? "GET") === "GET"
      && String(url).endsWith("/api/v1/merchant-service/work-orders?include_archived=true&page=2&size=100"))).toBe(true);
  });

  it("商户专区服务工单页：总数 101、进行中 1", async () => {
    stubFetch();
    render(<MerchantZoneWorkOrdersPage {...props({ id: "u2", username: "merchant", accountType: "merchant", merchantId: "m-1" })} />);
    await waitFor(() => expect(screen.getByTestId("merchant-zone-work-orders-kpi-total")).toHaveTextContent("101"));
    expect(screen.getByTestId("merchant-zone-work-orders-kpi-open")).toHaveTextContent("1");
  });

  it("商户范围页：本商户工单数 101", async () => {
    stubFetch();
    render(<MerchantScopePage {...props({ id: "u3", username: "merchant", accountType: "merchant_admin", merchantId: "m-1" })} />);
    await waitFor(() => expect(screen.getByTestId("merchant-scope-kpi-work-orders")).toHaveTextContent("101"));
  });
});
