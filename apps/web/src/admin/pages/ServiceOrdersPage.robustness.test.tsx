import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { ServiceOrdersPage } from "./ServiceOrdersPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

const ORDERS = [{ id: "so-1", item_name: "按摩", pay_status: "paid", status: "completed" }];

function dataEnvelope(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }), { status: 200, headers: { "content-type": "application/json" } });
}
function listEnvelope(items: unknown[]): Response {
  return dataEnvelope({ items, page: 1, page_size: 50, total: items.length });
}
function forbidden(): Response {
  return new Response(JSON.stringify({ success: false, code: "FORBIDDEN", message: "forbidden", request_id: "req-403" }), { status: 403, headers: { "content-type": "application/json" } });
}

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

describe("ServiceOrdersPage 副资源降级（副资源加载健壮性批）", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("服务目录接口 403 → 当日服务单主内容照常渲染，目录区块降级提示，整页不报错", async () => {
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes("/services/catalog/all")) return Promise.resolve(forbidden());
      if (url.includes("/services/orders")) return Promise.resolve(listEnvelope(ORDERS));
      return Promise.resolve(listEnvelope([]));
    }));
    const setGlobalError = vi.fn();
    const props: AdminPageProps = { api: new AdminApi("test-token"), user: { id: "u1", username: "admin", accountType: "platform_admin" }, setActionResult: vi.fn(), setGlobalError, effectivePermissions: ADMIN_PERMS };
    render(<ServiceOrdersPage {...props} />);

    await waitFor(() => expect(screen.getByTestId("service-catalog-degraded")).toBeTruthy());
    expect(screen.getByTestId("service-orders-summary")).toBeTruthy();
    expect(screen.queryByTestId("service-catalog-table")).toBeNull();
    expect(screen.queryByTestId("admin-error")).toBeNull();
    expect(setGlobalError).not.toHaveBeenCalledWith(expect.any(String));
  });
});

// 第 1105 条（BSM:1141「已收款后取消：……系统自动按原收款路径退款、全程自动留痕」）：后台取消先填理由、看清要退多少，列表与明细写明退到哪一步。
describe("ServiceOrdersPage 取消与原路退款", () => {
  afterEach(() => vi.unstubAllGlobals());

  const PAID = { id: "so-paid", item_name: "点舞", price_cent: 50000, status: "paid", paid_at: "2026-12-24T13:00:00Z" };
  const CREATED = { id: "so-new", item_name: "点舞", price_cent: 50000, status: "created" };
  const FREE = { id: "so-free", item_name: "赠舞", price_cent: 0, status: "paid", paid_at: "2026-12-24T13:00:00Z" };
  const refunded = (status: string) => ({ ...PAID, id: `so-${status}`, status: "cancelled", cancel_reason: "客人临时离场", refund_status: status });

  /** 返回发出去的取消请求；cancel 决定取消接口怎么答。 */
  async function open(orders: unknown[], cancel: () => Response = () => dataEnvelope({})) {
    const cancels: { url: string; body: Record<string, unknown> }[] = [];
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.includes("/cancel")) {
        cancels.push({ url, body: JSON.parse(String(init?.body)) as Record<string, unknown> });
        return cancel();
      }
      return url.includes("/services/orders") ? listEnvelope(orders) : listEnvelope([]);
    }));
    render(<ServiceOrdersPage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
      setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ADMIN_PERMS} />);
    await waitFor(() => expect(screen.queryAllByTestId(/^service-order-row-/)).toHaveLength(orders.length));
    return cancels;
  }

  it("已取消的单写明退到哪一步，没有退款的不写", async () => {
    await open([refunded("requested"), refunded("processing"), refunded("success"), refunded("failed"),
      { ...CREATED, id: "so-none", status: "cancelled", cancel_reason: "点错了" }]);
    const row = (id: string) => screen.getByTestId(`service-order-row-${id}`).textContent;
    expect(row("so-requested")).toContain("已取消(客人临时离场)，待退");
    expect(row("so-processing")).toContain("，退款中");
    expect(row("so-success")).toContain("，已退");
    expect(row("so-failed")).toContain("，退款失败");
    expect(row("so-none")).toContain("已取消(点错了)");
    expect(row("so-none")).not.toContain("退款");

    fireEvent.click(screen.getByTestId("service-order-row-so-processing"));
    await waitFor(() => expect(screen.getByRole("dialog").textContent).toContain("退款中"));
  });

  it("已收款 500 元的单先写明退多少、必须填理由，点否不发请求，点是只发一次", async () => {
    const cancels = await open([PAID]);
    fireEvent.click(screen.getByTestId("svc-cancel-so-paid"));
    await waitFor(() => expect(screen.queryByTestId("svc-cancel-form")).not.toBeNull());
    expect(screen.getByTestId("svc-cancel-form").textContent).toContain("将自动登记原路退款 500.00 元");
    expect(screen.getByTestId("svc-cancel-submit")).toBeDisabled();
    fireEvent.change(screen.getByTestId("svc-cancel-reason"), { target: { value: "  " } });
    expect(screen.getByTestId("svc-cancel-submit")).toBeDisabled();
    fireEvent.click(screen.getByTestId("svc-cancel-form-cancel"));
    expect(screen.queryByTestId("svc-cancel-form")).toBeNull();
    expect(cancels).toHaveLength(0);

    fireEvent.click(screen.getByTestId("svc-cancel-so-paid"));
    fireEvent.change(screen.getByTestId("svc-cancel-reason"), { target: { value: "客人临时离场" } });
    fireEvent.click(screen.getByTestId("svc-cancel-submit"));
    fireEvent.click(screen.getByTestId("svc-cancel-submit"));
    await waitFor(() => expect(screen.queryByTestId("svc-cancel-form")).toBeNull());
    expect(cancels).toHaveLength(1);
    expect(cancels[0]!.url).toContain("/api/v1/services/orders/so-paid/cancel");
    expect(cancels[0]!.body).toMatchObject({ reason: "客人临时离场" });
  });

  it("没收款的、0 元的单不提退款；取消失败写在弹窗里", async () => {
    await open([CREATED, FREE], () => new Response(JSON.stringify({ success: false, code: "PARAM_INVALID", detail_code: "ALREADY_COMPLETED",
      message: "服务已完成，不能取消、不能退款" }), { status: 400, headers: { "content-type": "application/json" } }));
    for (const id of ["so-new", "so-free"]) {
      fireEvent.click(screen.getByTestId(`svc-cancel-${id}`));
      await waitFor(() => expect(screen.queryByTestId("svc-cancel-form")).not.toBeNull());
      expect(screen.getByTestId("svc-cancel-form").textContent).not.toContain("登记原路退款");
      fireEvent.click(screen.getByTestId("svc-cancel-form-cancel"));
    }
    fireEvent.click(screen.getByTestId("svc-cancel-so-new"));
    fireEvent.change(screen.getByTestId("svc-cancel-reason"), { target: { value: "点错了" } });
    fireEvent.click(screen.getByTestId("svc-cancel-submit"));
    await waitFor(() => expect(screen.queryByTestId("svc-cancel-form-error")?.textContent).toContain("服务已完成，不能取消、不能退款"));
  });
});
