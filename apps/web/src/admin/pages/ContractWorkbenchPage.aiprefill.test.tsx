// 文件版本：V0.01
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { ContractWorkbenchPage } from "./ContractWorkbenchPage";
import { AdminApi } from "../client/adminClient";
import type { EffectivePermissionsState } from "../types";

// 第 888 条 888-R7（PGM:532「AI 结果只作为“待人工确认建议”，不得自动替代合同台账、审批、阻断或放行结论」）：起草合同的 AI 预填。
// 经真实客户端，只桩网络层，假应答按后端蛇形键。
type Json = Record<string, unknown>;
const choice = (value: string, label: string) => ({ value, label });
const SHOP = choice("mch-1", "甲小馆");
const COMPANY = choice("be-1", "甲餐饮公司");
const PAYER = choice("be-2", "乙付款公司");
const row = (key: string, field: string, label: string, suggested: unknown): Json => ({
  row_key: key, object_id: null, title: label, reason: "原句", suggest_status: "suggested", notice: null, decision: null, confirmed_at: null, revision: 0,
  unchanged: false, result_id: null, optional: false,
  fields: [{ key: field, label, type: typeof suggested === "string" ? "date" : "choice", required: true, read_only: false, current: null, suggested, value: suggested }],
});
const ROWS = () => [
  row("1", "merchant_id", "商户", SHOP), row("2", "contract_subject_id", "合同主体", COMPANY), row("3", "settlement_subject_id", "结算主体", PAYER),
  row("4", "effective_date", "生效日期", "2036-01-01"), row("5", "expiry_date", "到期日期", "2038-12-31"), row("6", "fitout_deadline", "装修截止日", "2036-03-15"),
  row("7", "rent_free_start", "免租起", "2036-01-01"), row("8", "rent_free_end", "免租止", "2036-02-29"),
];

const reply = (status: number, body: Json) => new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });
const ok = (data: unknown) => reply(200, { success: true, code: "OK", data });
const refuse = (message: string) => reply(409, { success: false, code: "CONFLICT", detail_code: "CONFLICT", message });

function fakeServer(rows: Json[], options: { draft?: () => Response | undefined; submitted?: () => Response | undefined } = {}) {
  const calls: { method: string; path: string; body: Json }[] = [];
  const batch = (status = "reviewing") => ({ id: "b1", scene: "contract_draft", status, owner_name: "张三", model: null, pending_count: 0, missing_count: 0, rows,
    options: [{ field_key: "merchant_id", choices: [SHOP] }, { field_key: "contract_subject_id", choices: [COMPANY, PAYER] },
      { field_key: "settlement_subject_id", choices: [COMPANY, PAYER] }], input: { party_text: "乙方", date_text: "生效" }, created_at: "2026-12-24T00:00:00Z" });
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input);
    const method = init?.method ?? "GET";
    const body = init?.body ? JSON.parse(String(init.body)) as Json : {};
    calls.push({ method, path, body });
    if (path.includes("/ai-prefill/batches/current")) return ok({ ai_enabled: true, can_start: true, cannot_start_reason: null, batch: rows.length ? batch() : null });
    const key = /\/ai-prefill\/batches\/b1\/rows\/(.+)$/.exec(path)?.[1];
    if (key) return ok(Object.assign(rows.find((one) => one.row_key === key)!, { decision: body.decision, revision: 1 }));
    if (path.endsWith("/ai-prefill/batches")) return ok(batch());
    if (path.endsWith("/ai-prefill/batches/b1/submit")) return ok(batch("submitting"));
    if (path.endsWith("/ai-prefill/batches/b1/submitted")) return options.submitted?.() ?? ok(batch("done"));
    if (method === "POST" && path.endsWith("/api/v1/contracts")) return options.draft?.() ?? ok({ id: "ctr-new" });
    if (path.includes("/contracts/space-rental-status")) return ok([{ space_id: "sp_a", space_name: "A-101", rental_status: "vacant", project_id: "p_a", project_name: "甲" }]);
    if (path.includes("/platform/business-entities")) return ok([COMPANY, PAYER].map((one) => ({ id: one.value, entity_name: one.label, status: "active" })));
    if (path.includes("/platform/merchants")) return ok([{ id: SHOP.value, merchant_name: SHOP.label }]);
    return ok([]);
  }));
  return { calls, sent: (tail: string) => calls.filter((call) => call.method === "POST" && call.path.endsWith(tail)) };
}

const ALL: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
function mount() {
  const setActionResult = vi.fn();
  render(<ContractWorkbenchPage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }} setActionResult={setActionResult}
    setGlobalError={vi.fn()} effectivePermissions={ALL} navigateTo={vi.fn()} />);
  return setActionResult;
}
const area = () => screen.queryByTestId("contract-draft-ai");
const opener = () => area() && within(area()!).queryByTestId("ai-prefill-open") as HTMLButtonElement | null;
const text = (label: string) => (screen.getByLabelText(label) as HTMLSelectElement | HTMLInputElement).value;
const day = (label: string) => screen.getByRole("button", { name: label }).textContent?.replace("▾", "");

async function open() {
  await waitFor(() => expect(opener()?.disabled).toBe(false));
  fireEvent.click(opener()!);
  await waitFor(() => expect(within(area()!).queryByTestId("ai-prefill-panel")).not.toBeNull());
}
/** 逐条确认（skip 里的点「不要这条」），再点「填到表单里」。 */
async function fill(skip: string[]) {
  await open();
  for (const key of ["1", "2", "3", "4", "5", "6", "7", "8"]) {
    const line = () => within(within(area()!).getByTestId(`ai-prefill-row-${key}`));
    fireEvent.click(line().getByRole("button", { name: skip.includes(key) ? /^不要这条/ : /^确认/ }));
    await waitFor(() => expect(line().queryByRole("button", { name: /^改回未确认/ })).not.toBeNull());
  }
  fireEvent.click(within(area()!).getByRole("button", { name: "填到表单里" }));
  await waitFor(() => expect(within(area()!).queryByTestId("ai-prefill-panel")).toBeNull());
}
function pickSpace() {
  const select = screen.getByTestId("contract-draft-spaces") as HTMLSelectElement;
  for (const option of Array.from(select.options)) option.selected = option.value === "sp_a";
  fireEvent.change(select);
}
/** 从表单走到确认页，点起草。 */
async function draft() {
  if (screen.queryByTestId("contract-draft-summary") === null) fireEvent.click(screen.getByTestId("contract-draft-next"));
  await waitFor(() => expect(screen.queryByTestId("contract-draft-summary")).not.toBeNull());
  fireEvent.click(screen.getByTestId("contract-draft-create"));
}

afterEach(() => vi.unstubAllGlobals());

describe("起草合同 AI 预填（888-R7）", () => {
  it("起始区写明不识别扫描件、先去掉姓名住址；常显所租铺位也必填；粘贴的文字按场景送出", async () => {
    const server = fakeServer([]);
    mount();
    await waitFor(() => expect(area()?.textContent ?? "").toContain("所租铺位也是必填，请在表单里选"));
    await open();
    expect(area()!.textContent).toContain("系统不识别扫描件和图片，请从电子稿复制文字。请先去掉个人姓名和住址");
    expect((within(area()!).getByLabelText("合同文字") as HTMLTextAreaElement).maxLength).toBe(100000);
    fireEvent.change(within(area()!).getByLabelText("合同文字"), { target: { value: "乙方：甲餐饮公司" } });
    fireEvent.click(within(area()!).getByRole("button", { name: "开始取建议" }));
    await waitFor(() => expect(server.sent("/ai-prefill/batches")[0]?.body).toMatchObject({ scene: "contract_draft", target: "new", input: { text: "乙方：甲餐饮公司" } }));
  });

  it("填进确认的几项，不要的空着，租金、押金、铺位没动；起草失败不回报，成功后按返回的合同编号回报", async () => {
    let refused = true;
    const server = fakeServer(ROWS(), { draft: () => (refused ? refuse("所选铺位已被占用") : undefined) });
    const setActionResult = mount();
    await waitFor(() => expect(opener()?.disabled).toBe(false));
    fireEvent.click(screen.getByTestId("contract-draft-open"));
    await waitFor(() => expect(screen.queryByRole("option", { name: /A-101/ })).not.toBeNull());
    pickSpace();
    fireEvent.change(screen.getByLabelText("收租方式"), { target: { value: "turnover_only" } });
    fireEvent.change(screen.getByLabelText("月租金（元）"), { target: { value: "800" } });
    fireEvent.change(screen.getByLabelText("押金（元）"), { target: { value: "5000" } });
    fireEvent.change(screen.getByLabelText("结算主体编号"), { target: { value: "be-1" } });
    fireEvent.click(screen.getByTestId("contract-draft-cancel"));

    await fill(["3", "6"]);
    await waitFor(() => expect(screen.queryByLabelText("商户编号")).not.toBeNull());
    expect([text("商户编号"), text("合同主体编号"), text("结算主体编号")]).toEqual(["mch-1", "be-1", ""]);
    expect(["生效日期", "到期日期", "免租起日", "免租止日"].map(day)).toEqual(["2036年1月1日", "2038年12月31日", "2036年1月1日", "2036年2月29日"]);
    expect(day("装修截止日")).not.toContain("2036");
    expect([text("月租金（元）"), text("押金（元）")]).toEqual(["800", "5000"]);
    expect(Array.from((screen.getByTestId("contract-draft-spaces") as HTMLSelectElement).selectedOptions).map((one) => one.value)).toEqual(["sp_a"]);

    await draft();
    await waitFor(() => expect(screen.queryByTestId("contract-draft-error")?.textContent).toContain("所选铺位已被占用"));
    expect(server.sent("/submitted")).toHaveLength(0);
    refused = false;
    await draft();
    await waitFor(() => expect(server.sent("/submitted")[0]?.body).toMatchObject({ row_keys: ["1", "2", "4", "5", "7", "8"], result_id: "ctr-new" }));
    expect(server.sent("/api/v1/contracts").at(-1)!.body).toMatchObject({ merchant_id: "mch-1", contract_subject_id: "be-1", settlement_subject_id: "be-1",
      effective_date: "2036-01-01", expiry_date: "2038-12-31", space_ids: ["sp_a"], rent_terms: { rent_free_start: "2036-01-01", rent_free_end: "2036-02-29" } });
    await waitFor(() => expect(setActionResult).toHaveBeenLastCalledWith({ action: "contract_drafted", merchantId: "mch-1" }));
  });

  it("没回报上的写明怎么办", async () => {
    const server = fakeServer(ROWS(), { submitted: () => refuse("断了") });
    const setActionResult = mount();
    await fill([]);
    await waitFor(() => expect(screen.queryByRole("option", { name: /A-101/ })).not.toBeNull());
    expect(text("结算主体编号")).toBe("be-2");
    pickSpace();
    await draft();
    await waitFor(() => expect(server.sent("/submitted")).toHaveLength(1));
    await waitFor(() => expect(setActionResult).toHaveBeenLastCalledWith(expect.objectContaining({ notice: "已保存，但 AI 预填没记上，请打开这批点放弃" })));
  });

  it("填好又关掉弹窗：之后手工起草的不回报到这批", async () => {
    const server = fakeServer(ROWS());
    mount();
    await fill(["3", "6", "7", "8"]);
    await waitFor(() => expect(screen.queryByRole("option", { name: /A-101/ })).not.toBeNull());
    fireEvent.click(screen.getByTestId("contract-draft-cancel"));
    fireEvent.click(screen.getByTestId("contract-draft-open"));
    pickSpace();
    await draft();
    await waitFor(() => expect(server.sent("/api/v1/contracts")).toHaveLength(1));
    await waitFor(() => expect(screen.queryByTestId("contract-draft-create")).toBeNull());
    expect(server.sent("/submitted")).toHaveLength(0);
  });
});
