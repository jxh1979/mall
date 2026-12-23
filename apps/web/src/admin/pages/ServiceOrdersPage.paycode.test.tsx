import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps } from "../types";
import { ServiceOrdersPage } from "./ServiceOrdersPage";

const BARS = [
  { bar_id: "bar-a", bar_name: "甲酒吧", qr_content: "甲店收款码", updated_at: "2099-01-01T00:00:00Z" },
  { bar_id: "bar-b", bar_name: "乙酒吧", qr_content: null, updated_at: null },
];
function reply(data: unknown, status = 200): Response {
  return new Response(JSON.stringify({ success: status === 200, code: status === 200 ? "OK" : "FORBIDDEN", message: "x", data }),
    { status, headers: { "content-type": "application/json" } });
}

// 第 1085 条 1085-R1（BSM:1130「客人扫公司统一收款码付款，钱直接进公司账户（即该服务发生地所属酒吧商户的账户），财务可对账」）：公司收款码每家酒吧各填一个。
describe("服务点单：公司收款码按酒吧填写", () => {
  const posted: Array<Record<string, unknown>> = [];
  let payConfigDenied = false;

  beforeEach(() => {
    posted.length = 0;
    payConfigDenied = false;
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if (url.includes("/services/pay-config")) {
        if (init?.method === "POST") {
          posted.push(JSON.parse(String(init.body)));
          return reply({ status: "saved" });
        }
        return payConfigDenied ? reply(null, 403) : reply({ items: BARS, page: 1, page_size: 50, total: 2 });
      }
      return reply({ items: [], page: 1, page_size: 50, total: 0 });
    }));
  });
  afterEach(() => vi.unstubAllGlobals());

  function mount() {
    const props: AdminPageProps = { api: new AdminApi("test-token"), user: { id: "u1", username: "admin", accountType: "platform_admin" },
      setActionResult: vi.fn(), setGlobalError: vi.fn(), effectivePermissions: { status: "ready", value: { grants: [], denies: [], wildcard: true } } };
    render(<ServiceOrdersPage {...props} />);
  }

  it("每家酒吧一行显示现值，改哪家就只保存哪家", async () => {
    mount();
    await waitFor(() => expect(screen.queryByTestId("svc-payqr-input-bar-a")).toHaveValue("甲店收款码"));
    expect(screen.getByText("公司收款码（每家酒吧各填一个，客人扫码付款进该店账户）")).toBeInTheDocument();
    expect(screen.getByLabelText("乙酒吧")).toHaveValue("");

    fireEvent.change(screen.getByLabelText("乙酒吧"), { target: { value: " 乙店收款码 " } });
    fireEvent.click(screen.getByTestId("svc-payqr-save-bar-b"));
    await waitFor(() => expect(posted).toHaveLength(1));
    expect(posted[0]).toMatchObject({ bar_id: "bar-b", qr_content: "乙店收款码" });
  });

  it("读不到收款码时只有这一块提示，服务单照常显示", async () => {
    payConfigDenied = true;
    mount();
    await waitFor(() => expect(screen.queryByTestId("svc-payconfig-degraded")).toHaveTextContent("当前账号无权查看该数据"));
    expect(screen.getByTestId("service-orders-summary")).toBeInTheDocument();
  });
});
