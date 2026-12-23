// 文件版本：V0.01
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { AdminApi } from "../client/adminClient";
import { TicketingPoliciesPage } from "./TicketingPoliciesPage";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 第十八批 EN 段第 581 条 581-R2（PGM:413「所有基础对象都要带“综合体项目归属”。」；规矩 36 系统事先知道必被拒的先在页面上说清）：新建票种向导选所属综合体。
//   候选只来自 GET /ticketing/pricing-scope。真实 AdminApi（蛇形键响应经客户端转驼峰），假响应用文本体。
const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
type Sent = { url: string; body: Record<string, unknown> };

const JIA = '{"project_id":"prj-jia","project_name":"甲综合体","bar_ids":["mch-a","mch-b"]}';
const YI = '{"project_id":"prj-yi","project_name":"乙综合体","bar_ids":["mch-b"]}';
const BING = '{"project_id":"prj-bing","project_name":"丙综合体","bar_ids":[]}';
const scopeOf = (projects: string, merchant = "null", bars = "[]", all = true) =>
  `{"all_bars":${all},"bar_ids":${bars},"merchant_id":${merchant},"projects":[${projects}]}`;

function okBody(data: string): Response {
  return new Response(`{"success":true,"code":"OK","message":"success","data":${data}}`,
    { status: 200, headers: { "content-type": "application/json" } });
}

function open(scope: string, options: { create?: () => Response; merchantId?: string } = {}) {
  const sent: Sent[] = [];
  const read: string[] = [];
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if ((init?.method ?? "GET") !== "GET") {
      sent.push({ url, body: JSON.parse(String(init?.body ?? "{}")) as Record<string, unknown> });
      return url.endsWith("/ticketing/ticket-types") ? options.create?.() ?? okBody('{"id":"tt-new"}') : okBody('{"status":"published"}');
    }
    read.push(url);
    if (url.endsWith("/ticketing/pricing-scope")) return okBody(scope);
    if (url.includes("/platform/merchants")) {
      return okBody('{"items":[{"id":"mch-a","merchant_name":"甲吧","merchant_type":"bar"},{"id":"mch-b","merchant_name":"两地吧","merchant_type":"bar"}]}');
    }
    if (/\/ticketing\/ticket-types(\?|$)/.test(url)) {
      return okBody('{"items":[{"id":"tt-1","ticket_name":"乙综合体通票","status":"published","project_id":"prj-yi"}]}');
    }
    return okBody('{"items":[]}');
  }));
  const props = { api: new AdminApi(), user: { id: "u1", username: "admin", accountType: options.merchantId ? "merchant" : "platform_admin", merchantId: options.merchantId },
    setActionResult: vi.fn(), setGlobalError: vi.fn(), effectivePermissions: ADMIN_PERMS } as unknown as AdminPageProps;
  render(<TicketingPoliciesPage {...props} />);
  return { sent, read, created: () => sent.filter((c) => c.url.endsWith("/ticketing/ticket-types")) };
}

/** 打开向导并填好三档价。 */
async function fillDraft() {
  await waitFor(() => expect(screen.queryByTestId("ticket-create-open")).not.toBeNull());
  fireEvent.click(screen.getByTestId("ticket-create-open"));
  await waitFor(() => expect(screen.queryByTestId("ticket-weekday-price")).not.toBeNull());
  for (const price of ["ticket-weekday-price", "ticket-weekend-price", "ticket-holiday-price"]) {
    fireEvent.change(screen.getByTestId(price), { target: { value: "100" } });
  }
}

/** 勾「先存为草稿」（只建草稿票，不绑权益）后进核对页。 */
async function toConfirm() {
  fireEvent.click(screen.getByTestId("ticket-create-draft-only"));
  fireEvent.click(screen.getByTestId("ticket-policy-next"));
  await waitFor(() => expect(screen.queryByTestId("ticket-publish")).not.toBeNull());
}

const select = () => screen.queryByTestId("ticket-project-select") as HTMLSelectElement | null;
const submit = () => screen.getByTestId("ticket-publish") as HTMLButtonElement;

describe("TicketingPoliciesPage 第十八批 EN 段 581-R2 新建票种选所属综合体", () => {
  afterEach(() => { vi.restoreAllMocks(); vi.unstubAllGlobals(); });

  it("两个综合体：下拉必选，没选提交灰并写明；选乙后请求体带 project_id，核对页写名称；全程不读项目管理接口", async () => {
    const page = open(scopeOf(`${JIA},${YI}`));
    await fillDraft();
    await waitFor(() => expect(Array.from(select()?.options ?? []).map((o) => o.textContent)).toEqual(["请选择", "甲综合体", "乙综合体"]));
    await toConfirm();
    expect(submit().disabled).toBe(true);
    expect(screen.getByTestId("ticket-policy-blocked").textContent).toContain("请选择所属综合体");

    fireEvent.click(screen.getByTestId("ticket-policy-prev"));
    await waitFor(() => expect(select()).not.toBeNull());
    fireEvent.change(select()!, { target: { value: "prj-yi" } });
    fireEvent.click(screen.getByTestId("ticket-policy-next"));
    await waitFor(() => expect(submit().disabled).toBe(false));
    expect(screen.getByTestId("ticket-policy-summary").textContent).toContain("乙综合体");
    fireEvent.click(submit());
    await waitFor(() => expect(page.created().map((c) => c.body.project_id)).toEqual(["prj-yi"]));
    expect(page.read.filter((url) => url.includes("/platform/projects"))).toEqual([]);
  });

  it("只有一个综合体：不出现下拉，请求体不带 project_id（后端自动记下）", async () => {
    const page = open(scopeOf(JIA));
    await fillDraft();
    await waitFor(() => expect(page.read.some((url) => url.endsWith("/ticketing/pricing-scope"))).toBe(true));
    expect(select()).toBeNull();
    await toConfirm();
    fireEvent.click(submit());
    await waitFor(() => expect(page.created().length).toBe(1));
    expect(page.created()[0]?.body).not.toHaveProperty("project_id");
  });

  it("商户账号本店在两个综合体经营：下拉只有本店的两个且必选", async () => {
    open(scopeOf(`${JIA},${YI}`, '"mch-b"', '["mch-b"]', false), { merchantId: "mch-b" });
    await fillDraft();
    await waitFor(() => expect(Array.from(select()?.options ?? []).map((o) => o.textContent)).toEqual(["请选择", "甲综合体", "乙综合体"]));
    await toConfirm();
    expect(submit().disabled).toBe(true);
    expect(screen.getByTestId("ticket-policy-blocked").textContent).toContain("请选择所属综合体");
  });

  it("选了综合体再绑只在一个综合体经营的酒吧：下拉消失、已选值清空，不带 project_id 提交", async () => {
    const page = open(scopeOf(`${JIA},${YI},${BING}`));
    await fillDraft();
    await waitFor(() => expect(select()?.options.length).toBe(4));
    fireEvent.change(select()!, { target: { value: "prj-bing" } });
    fireEvent.change(screen.getByTestId("ticket-bar-select"), { target: { value: "mch-a" } });
    await waitFor(() => expect(select()).toBeNull());
    fireEvent.change(screen.getByTestId("ticket-bar-select"), { target: { value: "mch-b" } });
    await waitFor(() => expect(Array.from(select()?.options ?? []).map((o) => o.textContent)).toEqual(["请选择", "甲综合体", "乙综合体"]));
    expect(select()!.value).toBe("");
    fireEvent.change(screen.getByTestId("ticket-bar-select"), { target: { value: "mch-a" } });
    await waitFor(() => expect(select()).toBeNull());
    await toConfirm();
    fireEvent.click(submit());
    await waitFor(() => expect(page.created().length).toBe(1));
    expect(page.created()[0]?.body).toMatchObject({ bar_id: "mch-a" });
    expect(page.created()[0]?.body).not.toHaveProperty("project_id");
  });

  it("后端 409 TICKET_TYPE_PROJECT_REQUIRED：原话显示在向导里，向导不关", async () => {
    const message = "该酒吧在「甲综合体」「乙综合体」经营，请选定这张票所属的综合体";
    open(scopeOf(JIA), { create: () => new Response(
      `{"success":false,"code":"CONFLICT","detail_code":"TICKET_TYPE_PROJECT_REQUIRED","message":"${message}"}`,
      { status: 409, headers: { "content-type": "application/json" } }) });
    await fillDraft();
    await toConfirm();
    fireEvent.click(submit());
    await waitFor(() => expect(screen.queryByTestId("ticket-policy-error")?.textContent ?? "").toContain(message));
  });

  it("票种明细写所属综合体名称", async () => {
    open(scopeOf(`${JIA},${YI}`));
    await waitFor(() => expect(screen.queryByLabelText("查看票种详情")).not.toBeNull());
    fireEvent.click(screen.getByLabelText("查看票种详情"));
    await waitFor(() => expect(screen.queryByText("所属综合体")).not.toBeNull());
    expect(within(screen.getByText("所属综合体").parentElement!).queryByText("乙综合体")).not.toBeNull();
  });
});
