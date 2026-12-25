// 文件版本：V0.03
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import { AiPrefillBatchView, AiPrefillPaste, AiPrefillReview } from "./AiPrefillReview";
import { AdminApi } from "../client/adminClient";
import type { EffectivePermissionsState } from "../types";

// 第 888 条 888-R3（BSM:1634「建议值与现有值并排显示，由人工逐条确认或修改，全部确认后才能提交……AI 不可用时，照常由人工填写」；第 888 条「回车确认并跳到
// 下一条、关掉再开从没确认的接着来」；规矩 98「全部逐条确认」；规矩 36 事先知道必被拒的先变灰）。经真实客户端，只桩网络层，假应答按后端蛇形键。
type Json = Record<string, unknown>;
// 每行都有一个日期控件：记下画了哪几行的，核没变的行不重画。
const drawn = vi.hoisted(() => [] as string[]);
vi.mock("./CnDatePicker", async (original) => {
  const { CnDatePicker } = await original<typeof import("./CnDatePicker")>();
  return { CnDatePicker: (props: React.ComponentProps<typeof CnDatePicker>) => { drawn.push(String(props["aria-label"])); return <CnDatePicker {...props} />; } };
});
type FakeRow = Json & { row_key: string; title: string; fields: Json[]; decision: string | null; revision: number; unchanged: boolean; result_id: string | null; suggest_status: string };

const field = (key: string, label: string, type: string, extra: Json = {}): Json =>
  ({ key, label, type, required: true, read_only: false, current: null, suggested: null, value: null, ...extra });
function item(rowKey: string, title: string, price: { current?: number | null; suggested?: number | null; value?: number | null } = {}, extra: Json = {}): FakeRow {
  const { current = 1000, suggested = 1200 } = price;
  return {
    row_key: rowKey, object_id: `sku_${rowKey}`, title, reason: suggested === null ? null : "比上一版略涨", suggest_status: suggested === null ? "none" : "suggested",
    notice: null, decision: null, confirmed_at: null, revision: 0, unchanged: false, result_id: null,
    fields: [
      field("item_name", "条目名称", "text", { read_only: true, current: title, value: title }),
      field("price_cent", "内部结算价", "amount", { current, suggested, value: price.value ?? suggested ?? current }),
      field("effective_from", "生效起始日期", "date", { value: "2027-01-01" }),
    ],
    ...extra,
  };
}
const priceOf = (row: FakeRow) => row.fields.find((f) => f.key === "price_cent")!;
// 单选：现有值、建议值、确认值都是「原值＋当时的中文名」一对。
const YES = { value: "yes", label: "勾上" };
const NO = { value: "no", label: "不勾" };
const CHECK_OPTIONS = [{ field_key: "checked", choices: [YES, NO] }];
const tick = (rowKey: string, title: string, extra: Json = {}): FakeRow =>
  ({ ...item(rowKey, title), fields: [field("checked", "勾选", "choice", { current: NO, suggested: YES, value: YES })], ...extra });

const GRANTED: EffectivePermissionsState = { status: "ready", value: { grants: ["demo.submit"], denies: [], wildcard: false } };
const envelope = (status: number, body: Json) => new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });
const ok = (data: unknown) => envelope(200, { success: true, code: "OK", data });
const refuse = (status: number, detail: string, message: string) => envelope(status, { success: false, code: "CONFLICT", detail_code: detail, message });

/** 照后端的状态机桩一批：逐条确认、全部确认才能提交、逐条回报后转已完成。suggest 可换成自定的取建议应答。 */
function fakeServer(rows: FakeRow[] | null, options: { current?: Json; suggest?: () => Promise<void>; submit?: () => Response | undefined; submitted?: () => void; view?: Json } = {}) {
  const state = { status: "reviewing", rows: rows ?? [], exists: rows !== null };
  const calls: { method: string; path: string; body: Json }[] = [];
  const view = () => JSON.parse(JSON.stringify({ id: "b1", scene: "demo", target: "merchant:m1", status: state.status, owner_name: "张三", model: "本机模型",
    pending_count: state.rows.filter((row) => row.suggest_status === "pending").length, rows: state.rows, confirmed_at: null, created_at: "2026-12-23T02:00:00Z", ...options.view })) as Json;
  const settle = () => {
    if (state.status === "submitting" && state.rows.every((row) => row.decision === "skip" || (row.decision === "accept" && (row.unchanged || row.result_id)))) state.status = "done";
  };
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input).replace("/api/v1/ai-prefill/batches", "");
    const method = init?.method ?? "GET";
    const body = init?.body ? JSON.parse(String(init.body)) as Json : {};
    calls.push({ method, path, body });
    if (path.startsWith("/current")) {
      return ok({ ai_enabled: true, can_start: true, cannot_start_reason: null, batch: state.exists && ["reviewing", "submitting"].includes(state.status) ? view() : null, ...options.current });
    }
    if (method === "POST" && path === "") { state.exists = true; state.rows = [item("1", "金酒"), item("2", "朗姆")]; return ok(view()); }
    if (path === "/b1/suggest") {
      if (body.retry_missing) state.rows.forEach((row) => { if (!row.decision && row.suggest_status === "none") row.suggest_status = "pending"; });
      const answered = state.rows.find((row) => row.suggest_status === "pending");
      if (answered) {
        answered.suggest_status = "suggested";
        answered.reason = "同类参考";
        Object.assign(priceOf(answered), { suggested: 1500, value: 1500 });
      }
      const reply = view();
      await options.suggest?.();
      return ok(reply);
    }
    const rowPath = /^\/b1\/rows\/(.+)$/.exec(path);
    if (rowPath) {
      const row = state.rows.find((one) => one.row_key === rowPath[1])!;
      const values = (body.values ?? {}) as Json;
      if (Number(values.price_cent) === 99999) return refuse(400, "VALIDATION_FAILED", "这个价高得离谱");
      row.fields = row.fields.map((f) => (String(f.key) in values
        ? { ...f, value: f.type === "choice" ? [YES, NO].find((one) => one.value === values[String(f.key)]) : values[String(f.key)] } : f));
      row.decision = body.decision as string | null;
      if (row.decision) row.revision += 1;
      const main = row.fields.find((f) => ["price_cent", "checked"].includes(String(f.key)));
      row.unchanged = row.decision === "accept" && JSON.stringify(main?.value) === JSON.stringify(main?.current);
      if (row.suggest_status === "pending" && row.decision) row.suggest_status = "none";
      if (!row.decision) state.status = "reviewing"; else settle();
      return ok(JSON.parse(JSON.stringify(row)));
    }
    if (path === "/b1/submit") {
      const refused = options.submit?.();
      if (refused) return refused;
      state.status = "submitting";
      settle();
      return ok(view());
    }
    if (path === "/b1/submitted") {
      options.submitted?.();
      for (const key of body.row_keys as string[]) state.rows.find((row) => row.row_key === key)!.result_id = String(body.result_id);
      settle();
      return ok(view());
    }
    if (path === "/b1/abandon") state.status = "abandoned";
    return ok(view());
  }));
  return { state, calls, sent: (method: string, path: string) => calls.filter((call) => call.method === method && call.path === path) };
}

function mount(overrides: Partial<React.ComponentProps<typeof AiPrefillReview>> = {}) {
  const submitRow = vi.fn(async (row: { objectId?: string | null }, _key: string) => row.objectId ?? "sku_new");
  const onSubmitted = vi.fn();
  const { unmount } = render(<AiPrefillReview api={new AdminApi("test-token")} effectivePermissions={GRANTED} permissions={["demo.submit"]} scene="demo" target="merchant:m1"
    noTargetHint="请先选定提供商家" submitRow={submitRow} onSubmitted={onSubmitted}
    start={(create, busy) => <button type="button" disabled={busy} onClick={() => create({ itemKeys: ["sku_1"] })}>取建议</button>} {...overrides} />);
  return { submitRow: overrides.submitRow ?? submitRow, onSubmitted, unmount };
}
const opener = () => screen.queryByTestId("ai-prefill-open") as HTMLButtonElement | null;
async function openPanel() {
  await waitFor(() => expect(opener()?.disabled).toBe(false));
  fireEvent.click(opener()!);
}
const row = (key: string) => screen.queryByTestId(`ai-prefill-row-${key}`);
const price = (key: string) => within(row(key)!).queryByRole("textbox") as HTMLInputElement | null;
const button = (key: string, name: RegExp) => within(row(key)!).queryByRole("button", { name });
const progress = () => screen.queryByTestId("ai-prefill-progress")?.textContent;
const submitButton = () => screen.getByTestId("ai-prefill-submit") as HTMLButtonElement;

afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); });

describe("AI 预填逐条复核（888-R3）", () => {
  it("建议值、现有值、理由、提醒在同一行并排，确认值默认填建议值", async () => {
    fakeServer([item("1", "金酒", {}, { notice: "已有待批草案 9.00 元，提交会替换这份草案" })]);
    mount();
    await openPanel();
    await waitFor(() => expect(row("1")?.textContent).toContain("内部结算价：12.00 元"));
    expect(row("1")!.children[1]!.textContent).toContain("内部结算价：10.00 元");
    expect(row("1")!.children[2]!.textContent).toBe("内部结算价：12.00 元");
    expect(row("1")!.children[3]!.textContent).toBe("比上一版略涨");
    expect(row("1")!.textContent).toContain("已有待批草案 9.00 元");
    expect(price("1")!.value).toBe("12.00");
  });

  it("在确认值里按回车：保存这一条，焦点移到下一条没确认的；最后一条确认后焦点落在进度上", async () => {
    const server = fakeServer([item("1", "金酒"), item("2", "朗姆", {}, { decision: "skip", revision: 1 }), item("3", "威士忌")]);
    mount();
    await openPanel();
    await waitFor(() => expect(document.activeElement).toBe(row("1") && price("1")));
    fireEvent.change(price("1")!, { target: { value: "12.5" } });
    fireEvent.keyDown(price("1")!, { key: "Enter" });
    await waitFor(() => expect(document.activeElement).toBe(price("3")));
    expect(server.sent("PUT", "/b1/rows/1")[0]!.body).toMatchObject({ decision: "accept", values: { price_cent: 1250, effective_from: "2027-01-01" } });
    expect(row("1")!.textContent).toContain("内部结算价：12.50 元");
    expect(progress()).toBe("已确认 2 条，还有 1 条没确认");
    fireEvent.keyDown(price("3")!, { key: "Enter" });
    await waitFor(() => expect(document.activeElement).toBe(screen.getByTestId("ai-prefill-progress")));
    expect(server.sent("POST", "/b1/submit")).toHaveLength(0);
  });

  it("中文输入法组字中的回车不确认", async () => {
    const server = fakeServer([item("1", "金酒")]);
    mount();
    await openPanel();
    await waitFor(() => expect(row("1")).not.toBeNull());
    fireEvent.keyDown(price("1")!, { key: "Enter", isComposing: true });
    fireEvent.keyDown(price("1")!, { key: "Enter", keyCode: 229 });
    expect(server.calls.filter((call) => call.method === "PUT")).toHaveLength(0);
    fireEvent.keyDown(price("1")!, { key: "Enter" });
    await waitFor(() => expect(server.sent("PUT", "/b1/rows/1")).toHaveLength(1));
  });

  it("没全部确认时提交不可点并写还差几条，没有一次确认多条的按钮；全部确认后可点", async () => {
    fakeServer([item("1", "金酒"), item("2", "朗姆")]);
    mount();
    await openPanel();
    await waitFor(() => expect(progress()).toBe("已确认 0 条，还有 2 条没确认"));
    expect(submitButton().disabled).toBe(true);
    expect(submitButton().title).toBe("还有 2 条没确认，全部确认后才能提交");
    for (const one of screen.getAllByRole("button")) expect(one.textContent).not.toMatch(/全部确认|一键|批量|全部采用/);
    expect(screen.queryAllByRole("checkbox")).toHaveLength(0);
    fireEvent.click(button("1", /^确认/)!);
    await waitFor(() => expect(progress()).toBe("已确认 1 条，还有 1 条没确认"));
    expect(submitButton().disabled).toBe(true);
    fireEvent.click(button("2", /^不要这条/)!);
    await waitFor(() => expect(progress()).toBe("2 条都确认完了，要提交 1 条"));
    expect(submitButton().disabled).toBe(false);
  });

  it("关掉再开：已确认的还是确认值，焦点在第一条没确认的", async () => {
    fakeServer([item("1", "金酒", { value: 1500 }), item("2", "朗姆")]);
    mount();
    await openPanel();
    await waitFor(() => expect(row("1")).not.toBeNull());
    fireEvent.click(button("1", /^确认/)!);
    await waitFor(() => expect(progress()).toBe("已确认 1 条，还有 1 条没确认"));
    fireEvent.click(screen.getByTestId("ai-prefill-close"));
    await waitFor(() => expect(screen.queryByTestId("ai-prefill-panel")).toBeNull());
    await openPanel();
    await waitFor(() => expect(document.activeElement).toBe(row("2") && price("2")));
    expect(price("1")).toBeNull();
    expect(row("1")!.children[4]!.textContent).toContain("内部结算价：15.00 元");
  });

  it("没有建议的写明请自己填，填好才能确认；接口不收的写原因、那一条不算确认", async () => {
    const server = fakeServer([item("1", "新品", { current: null, suggested: null })]);
    mount();
    await openPanel();
    await waitFor(() => expect(row("1")?.textContent).toContain("没有建议，请自己填"));
    fireEvent.keyDown(price("1")!, { key: "Enter" });
    await waitFor(() => expect(row("1")!.textContent).toContain("请填内部结算价"));
    expect(server.calls.filter((call) => call.method === "PUT")).toHaveLength(0);
    fireEvent.change(price("1")!, { target: { value: "999.99" } });
    fireEvent.click(button("1", /^确认/)!);
    await waitFor(() => expect(row("1")!.textContent).toContain("这个价高得离谱"));
    expect(price("1")!.value).toBe("999.99");
    fireEvent.change(price("1")!, { target: { value: "68" } });
    fireEvent.click(button("1", /^确认/)!);
    await waitFor(() => expect(row("1")!.children[4]!.textContent).toContain("内部结算价：68.00 元"));
  });

  it("确认后与现有相同的写「与现有相同，不提交」，不调录入接口", async () => {
    fakeServer([item("1", "金酒", { suggested: 1000 }), item("2", "朗姆")]);
    const { submitRow } = mount();
    await openPanel();
    await waitFor(() => expect(row("1")).not.toBeNull());
    fireEvent.click(button("1", /^确认/)!);
    await waitFor(() => expect(row("1")!.textContent).toContain("与现有相同，不提交"));
    fireEvent.click(button("2", /^确认/)!);
    await waitFor(() => expect(submitButton().disabled).toBe(false));
    fireEvent.click(submitButton());
    await waitFor(() => expect(progress()).toBe("这批 2 条都处理完了"));
    expect(submitRow).toHaveBeenCalledTimes(1);
    // 做完的批次后端不再收改动，不留点了必报错的按钮。
    expect(button("1", /^改回未确认/)).toBeNull();
  });

  it("逐条提交中第 2 条失败：第 1、3 条已回报，第 2 条写原因；改过再交只交第 2 条，编号带确认次数", async () => {
    const server = fakeServer([item("1", "金酒"), item("2", "朗姆"), item("3", "威士忌")]);
    let reject = true;
    const submitRow = vi.fn(async (one: { rowKey: string; objectId?: string | null }, _key: string) => {
      if (one.rowKey === "2" && reject) throw new Error("生效起始日期不得早于今天（按营业日）");
      return one.objectId!;
    });
    const { onSubmitted } = mount({ submitRow });
    await openPanel();
    for (const key of ["1", "2", "3"]) {
      await waitFor(() => expect(row(key) && button(key, /^确认/)).toBeTruthy());
      fireEvent.click(button(key, /^确认/)!);
      await waitFor(() => expect(button(key, /^改回未确认/)).not.toBeNull());
    }
    fireEvent.click(submitButton());
    await waitFor(() => expect(row("2")!.textContent).toContain("生效起始日期不得早于今天（按营业日）"));
    await waitFor(() => expect(screen.queryByTestId("ai-prefill-error")?.textContent).toContain("有 1 条没提交成功"));
    expect(server.sent("POST", "/b1/submitted").map((call) => call.body)).toMatchObject([{ row_keys: ["1"], result_id: "sku_1" }, { row_keys: ["3"], result_id: "sku_3" }]);
    expect(row("1")!.textContent).toContain("已提交");
    expect(button("1", /^改回未确认/)).toBeNull();
    expect(onSubmitted).toHaveBeenCalledTimes(1);

    reject = false;
    fireEvent.click(button("2", /^改回未确认/)!);
    await waitFor(() => expect(submitButton().disabled).toBe(true));
    fireEvent.click(button("2", /^确认/)!);
    await waitFor(() => expect(submitButton().disabled).toBe(false));
    fireEvent.click(submitButton());
    await waitFor(() => expect(progress()).toBe("这批 3 条都处理完了"));
    expect(submitRow.mock.calls.map((call) => call[1])).toEqual(["b1-1-1", "b1-2-1", "b1-3-1", "b1-2-2"]);
  });

  it("提交时有条目的现有值刚被改过：写后端原因，那一条回到没确认", async () => {
    const server = fakeServer([item("1", "金酒")], {
      submit: () => {
        Object.assign(server.state.rows[0]!, { decision: null });
        priceOf(server.state.rows[0]!).current = 1100;
        return refuse(409, "AI_PREFILL_CURRENT_CHANGED", "有 1 条的现有值刚被改过，已退回未确认，请重新看过再提交");
      },
    });
    const { submitRow } = mount();
    await openPanel();
    await waitFor(() => expect(row("1")).not.toBeNull());
    fireEvent.click(button("1", /^确认/)!);
    await waitFor(() => expect(submitButton().disabled).toBe(false));
    fireEvent.click(submitButton());
    await waitFor(() => expect(screen.queryByTestId("ai-prefill-error")?.textContent).toContain("现有值刚被改过"));
    await waitFor(() => expect(row("1")!.children[1]!.textContent).toContain("内部结算价：11.00 元"));
    expect(progress()).toBe("已确认 0 条，还有 1 条没确认");
    expect(submitRow).not.toHaveBeenCalled();
  });

  it("停在提交中的一批再点提交：照样先请后端重读现有值，被改过的退回没确认，不直接交出去", async () => {
    const server = fakeServer([item("1", "金酒", {}, { decision: "accept", revision: 1, result_id: "sku_1" }), item("2", "朗姆", {}, { decision: "accept", revision: 1 })], {
      submit: () => {
        server.state.status = "reviewing";
        Object.assign(server.state.rows[1]!, { decision: null, notice: "已有待批草案 13.00 元，提交会替换这份草案" });
        return refuse(409, "AI_PREFILL_CURRENT_CHANGED", "有 1 条的现有值刚被改过，已退回未确认，请重新看过再提交");
      },
    });
    server.state.status = "submitting";
    const { submitRow } = mount();
    await openPanel();
    await waitFor(() => expect(row("2")).not.toBeNull());
    fireEvent.click(submitButton());
    await waitFor(() => expect(screen.queryByTestId("ai-prefill-error")?.textContent).toContain("现有值刚被改过"));
    await waitFor(() => expect(row("2")!.textContent).toContain("已有待批草案 13.00 元"));
    expect(submitRow).not.toHaveBeenCalled();
    expect(progress()).toBe("已确认 1 条，还有 1 条没确认");
  });

  it("录入已保存、回报断网：再点提交只补回报，不再调录入接口", async () => {
    let offline = true;
    const server = fakeServer([item("1", "新茶", {}, { object_id: null }), item("2", "朗姆", {}, { decision: "skip", revision: 1 })],
      { submitted: () => { if (offline) throw new TypeError("网络断开"); } });
    const { submitRow } = mount();
    await openPanel();
    await waitFor(() => expect(row("1")).not.toBeNull());
    fireEvent.click(button("1", /^确认/)!);
    await waitFor(() => expect(submitButton().disabled).toBe(false));
    fireEvent.click(submitButton());
    await waitFor(() => expect(row("1")!.textContent).toContain("网络连接失败"));
    await waitFor(() => expect(submitButton().disabled).toBe(false));
    offline = false;
    fireEvent.click(submitButton());
    await waitFor(() => expect(progress()).toBe("这批 2 条都处理完了"));
    expect(submitRow).toHaveBeenCalledTimes(1);
    expect(server.sent("POST", "/b1/submitted").at(-1)!.body).toMatchObject({ row_keys: ["1"], result_id: "sku_new" });
  });

  it("录入已保存、回报断网的那条点「改回未确认」：补上回报、写已提交，不让改；别的条照常能改", async () => {
    let offline = true;
    const server = fakeServer([item("1", "新茶", {}, { object_id: null }), item("2", "朗姆")], { submitted: () => { if (offline) throw new TypeError("网络断开"); } });
    mount({ submitRow: vi.fn(async (one: { rowKey: string }) => { if (one.rowKey === "2") throw new Error("这个价要先提超池申请"); return "sku_new"; }) });
    await openPanel();
    for (const key of ["1", "2"]) {
      await waitFor(() => expect(row(key) && button(key, /^确认/)).toBeTruthy());
      fireEvent.click(button(key, /^确认/)!);
      await waitFor(() => expect(button(key, /^改回未确认/)).not.toBeNull());
    }
    fireEvent.click(submitButton());
    await waitFor(() => expect(screen.queryByTestId("ai-prefill-error")?.textContent).toContain("有 2 条没提交成功"));
    // 还连不上：改不了，也不会去存一次新的决定。
    fireEvent.click(button("1", /^改回未确认/)!);
    await waitFor(() => expect(server.sent("POST", "/b1/submitted")).toHaveLength(2));
    await waitFor(() => expect((button("1", /^改回未确认/) as HTMLButtonElement).disabled).toBe(false));
    offline = false;
    fireEvent.click(button("1", /^改回未确认/)!);
    await waitFor(() => expect(row("1")!.textContent).toContain("已提交"));
    expect(row("1")!.textContent).not.toContain("网络连接失败");
    expect(server.sent("PUT", "/b1/rows/1")).toHaveLength(1);
    fireEvent.click(button("2", /^改回未确认/)!);
    await waitFor(() => expect(progress()).toBe("已确认 1 条，还有 1 条没确认"));
  });

  it("一小批一小批取建议直到取完；取的时候人先确认的那条不被晚到的回包盖掉", async () => {
    const waiting = (key: string, title: string) => item(key, title, { suggested: null }, { suggest_status: "pending" });
    let release: (() => void) | undefined;
    const server = fakeServer([item("1", "金酒"), waiting("2", "朗姆"), waiting("3", "威士忌")],
      { suggest: () => new Promise<void>((resolve) => { release = resolve; }) });
    mount();
    await openPanel();
    await waitFor(() => expect(row("2")?.textContent).toContain("正在取建议"));
    expect((button("2", /^确认/) as HTMLButtonElement).disabled).toBe(true);
    await waitFor(() => expect(release).toBeDefined());
    fireEvent.click(button("1", /^确认/)!);
    await waitFor(() => expect(progress()).toBe("已确认 1 条，还有 2 条没确认"));
    const first = release!;
    release = undefined;
    first();
    await waitFor(() => expect(row("2")!.children[2]!.textContent).toBe("内部结算价：15.00 元"));
    expect(progress()).toBe("已确认 1 条，还有 2 条没确认");
    await waitFor(() => expect(release).toBeDefined());
    release!();
    await waitFor(() => expect(row("3")!.children[2]!.textContent).toBe("内部结算价：15.00 元"));
    await waitFor(() => expect((button("3", /^确认/) as HTMLButtonElement).disabled).toBe(false));
    expect(server.sent("POST", "/b1/suggest")).toHaveLength(2);
  });

  it("「没有建议的再试一次」只在第一次带重试标记", async () => {
    const server = fakeServer([item("1", "金酒", { suggested: null }), item("2", "朗姆", { suggested: null })]);
    mount();
    await openPanel();
    await waitFor(() => expect(screen.queryByTestId("ai-prefill-retry")).not.toBeNull());
    fireEvent.click(screen.getByTestId("ai-prefill-retry"));
    await waitFor(() => expect(row("2")!.children[2]!.textContent).toBe("内部结算价：15.00 元"));
    expect(server.sent("POST", "/b1/suggest").map((call) => call.body.retry_missing)).toEqual([true, undefined]);
    await waitFor(() => expect(screen.queryByTestId("ai-prefill-retry")).toBeNull());
  });

  it("没有做到一半的批次时先显示起始区，发起后进复核表", async () => {
    const server = fakeServer(null);
    const onRowsViewed = vi.fn();
    mount({ onRowsViewed });
    await openPanel();
    await waitFor(() => expect(screen.queryByRole("button", { name: "取建议" })).not.toBeNull());
    fireEvent.click(screen.getByRole("button", { name: "取建议" }));
    await waitFor(() => expect(row("2")).not.toBeNull());
    expect(server.sent("POST", "")[0]!.body).toMatchObject({ scene: "demo", target: "merchant:m1", item_keys: ["sku_1"] });
    await waitFor(() => expect(onRowsViewed).toHaveBeenCalledTimes(1));
    expect(onRowsViewed.mock.calls[0]![0]).toHaveLength(2);
  });

  it("放弃这批先弹确认，写明已确认的内容不会提交", async () => {
    const server = fakeServer([item("1", "金酒")]);
    const confirm = vi.spyOn(window, "confirm").mockReturnValueOnce(false).mockReturnValueOnce(true);
    mount();
    await openPanel();
    await waitFor(() => expect(row("1")).not.toBeNull());
    fireEvent.click(screen.getByTestId("ai-prefill-abandon"));
    expect(confirm.mock.calls[0]![0]).toContain("不会提交");
    expect(server.sent("POST", "/b1/abandon")).toHaveLength(0);
    fireEvent.click(screen.getByTestId("ai-prefill-abandon"));
    await waitFor(() => expect(server.sent("POST", "/b1/abandon")).toHaveLength(1));
    await waitFor(() => expect(screen.queryByTestId("ai-prefill-panel")).toBeNull());
  });

  it("本机 AI 没开或缺权限：按钮变灰并写后端给的原因；有做到一半的照样能打开", async () => {
    for (const reason of ["本机 AI 没开，请照常手填", "当前账号没有查看内部结算价的权限"]) {
      fakeServer(null, { current: { ai_enabled: false, can_start: false, cannot_start_reason: reason } });
      const { unmount } = mount();
      await waitFor(() => expect(opener()?.title).toBe(reason));
      expect(opener()!.disabled).toBe(true);
      unmount();
    }
    fakeServer([item("1", "金酒")], { current: { ai_enabled: false, can_start: false, cannot_start_reason: "本机 AI 没开，请照常手填" } });
    mount();
    await openPanel();
    await waitFor(() => expect(row("1")).not.toBeNull());
  });

  it("还没选定对象、或没有录入权限：按钮变灰写原因，不去查批次", async () => {
    const server = fakeServer(null);
    const { unmount } = mount({ target: null });
    await waitFor(() => expect(opener()?.title).toBe("请先选定提供商家"));
    expect(opener()!.disabled).toBe(true);
    unmount();
    mount({ effectivePermissions: { status: "ready", value: { grants: [], denies: [], wildcard: false } } });
    await waitFor(() => expect(opener()?.title).toBe("当前账号无此操作权限"));
    expect(server.calls).toHaveLength(0);
  });
});

// 第 888 条 888-R9（BSM:1634「建议值与现有值并排显示，由人工逐条确认或修改，全部确认后才能提交」）：权限、合同几页要用的单选、候选行、填到原表单与分组。
describe("AI 预填底座扩展（888-R9）", () => {
  beforeEach(() => { drawn.length = 0; });
  const select = (key: string) => within(row(key)!).queryByRole("combobox") as HTMLSelectElement | null;
  const headings = () => within(screen.getByTestId("ai-prefill-table")).queryAllByRole("rowheader").map((one) => one.textContent);

  it("取到建议后中间多出一行：按行键配对，先确认的不被盖掉，没变的行不重画", async () => {
    const releases: (() => void)[] = [];
    const server = fakeServer([item("1", "金酒"), item("3", "威士忌"), item("4", "白兰地")],
      { view: { pending_count: 5 }, suggest: () => new Promise<void>((resolve) => { releases.push(resolve); }) });
    mount();
    await openPanel();
    await waitFor(() => expect(releases).toHaveLength(1));
    server.state.rows.splice(1, 0, item("2", "朗姆"));
    releases[0]!();
    await waitFor(() => expect(releases).toHaveLength(2));
    fireEvent.click(button("3", /^确认/)!);
    await waitFor(() => expect(button("3", /^改回未确认/)).not.toBeNull());
    drawn.length = 0;
    releases[1]!();
    await waitFor(() => expect(row("2")).not.toBeNull());
    expect(row("3")?.textContent).toContain("已确认，还没提交");
    expect([...document.querySelectorAll("[data-prefill-row]")].map((one) => one.getAttribute("data-prefill-row"))).toEqual(["1", "2", "3", "4"]);
    expect(drawn).toContain("朗姆 生效起始日期");
    expect(drawn).not.toContain("白兰地 生效起始日期");
  });

  it("单选显示中文名、交的是原值；选项没了的要重新选", async () => {
    const server = fakeServer([tick("1", "查看合同"), tick("2", "起草合同", { fields: [field("checked", "勾选", "choice", { value: { value: "gone", label: "已停用" } })] })],
      { view: { options: CHECK_OPTIONS } });
    mount();
    await openPanel();
    await waitFor(() => expect(select("1")).not.toBeNull());
    expect(row("1")!.children[1]!.textContent).toBe("勾选：不勾");
    expect(row("1")!.children[2]!.textContent).toBe("勾选：勾上");
    expect([...select("1")!.options].map((one) => one.text)).toEqual(["请选择", "勾上", "不勾"]);
    expect(select("1")!.value).toBe("yes");
    fireEvent.change(select("1")!, { target: { value: "no" } });
    fireEvent.click(button("1", /^确认/)!);
    await waitFor(() => expect(row("1")!.children[4]!.textContent).toBe("勾选：不勾"));
    expect(server.sent("PUT", "/b1/rows/1")[0]!.body).toMatchObject({ values: { checked: "no" } });
    expect(select("2")!.value).toBe("");
    fireEvent.click(button("2", /^确认/)!);
    await waitFor(() => expect(row("2")!.textContent).toContain("请选择勾选"));
    expect(server.sent("PUT", "/b1/rows/2")).toHaveLength(0);
  });

  it("连按回车：每次确认一条，焦点到下一条的下拉；只有日期的行落在「确认」按钮上", async () => {
    const onlyDate = { ...item("3", "营业执照"), fields: [field("until", "到期日期", "date", { value: "2027-01-01" })] };
    const server = fakeServer([tick("1", "查看合同"), tick("2", "起草合同"), onlyDate], { view: { options: CHECK_OPTIONS } });
    mount();
    await openPanel();
    await waitFor(() => expect(document.activeElement).toBe(row("1") && select("1")));
    fireEvent.keyDown(select("1")!, { key: "Enter" });
    await waitFor(() => expect(document.activeElement).toBe(select("2")));
    fireEvent.keyDown(select("2")!, { key: "Enter" });
    await waitFor(() => expect(document.activeElement).toBe(button("3", /^确认/)));
    fireEvent.click(button("3", /^确认/)!);
    await waitFor(() => expect(document.activeElement).toBe(screen.getByTestId("ai-prefill-progress")));
    expect(server.calls.filter((call) => call.method === "PUT")).toHaveLength(3);
  });

  it("按住回车不放：重复发出的回车不确认，下拉和按钮都一样", async () => {
    const server = fakeServer([tick("1", "查看合同"), item("2", "金酒")], { view: { options: CHECK_OPTIONS } });
    mount();
    await openPanel();
    await waitFor(() => expect(document.activeElement).toBe(row("1") && select("1")));
    const held = { key: "Enter", repeat: true };
    fireEvent.keyDown(select("1")!, held);
    fireEvent.keyDown(price("2")!, held);
    await expect(waitFor(() => expect(server.calls.some((call) => call.method === "PUT")).toBe(true), { timeout: 200 }), "重复的回车不能确认").rejects.toThrow();
    // 按钮的回车由浏览器变成点击，拦住默认动作就不会点。
    expect(fireEvent.keyDown(button("1", /^确认/)!, held)).toBe(false);
    expect(fireEvent.keyDown(button("1", /^不要这条/)!, held)).toBe(false);
    expect(fireEvent.keyDown(button("1", /^确认/)!, { key: "Enter" })).toBe(true);
  });

  it("取到一半断网：看得见的都确认完也不能提交，写还有几条没问过；没取到的写个数", async () => {
    let times = 0;
    fakeServer([tick("1", "查看合同")], { view: { options: CHECK_OPTIONS, pending_count: 20, missing_count: 2 },
      suggest: async () => { times += 1; if (times === 2) throw new TypeError("网络断开"); } });
    mount();
    await openPanel();
    await waitFor(() => expect(screen.queryByTestId("ai-prefill-error")?.textContent).toContain("网络连接失败"));
    fireEvent.click(button("1", /^确认/)!);
    await waitFor(() => expect(progress()).toBe("已确认 1 条，20 条还没问过 AI"));
    expect(submitButton().disabled).toBe(true);
    expect(submitButton().title).toBe("还有 20 条没问过 AI，请点「没有建议的再试一次」");
    expect(screen.queryByTestId("ai-prefill-retry")).not.toBeNull();
    expect(screen.getByTestId("ai-prefill-panel").textContent).toContain("有 2 个权限没取到建议，请在勾选区自己核对，或点「没有建议的再试一次」");
  });

  it("取建议断网后每条都由人填好确认：不再算没问过 AI，照常能提交", async () => {
    fakeServer([item("1", "金酒", { suggested: null }, { suggest_status: "pending" }), item("2", "朗姆", { suggested: null }, { suggest_status: "pending" })],
      { suggest: () => Promise.reject(new Error("网络断了")) });
    mount();
    await openPanel();
    await waitFor(() => expect(screen.queryByTestId("ai-prefill-error")).not.toBeNull());
    for (const key of ["1", "2"]) {
      fireEvent.click(button(key, /^确认/)!);
      await waitFor(() => expect(button(key, /^改回未确认/)).not.toBeNull());
    }
    await waitFor(() => expect(progress()).toContain("2 条都确认完了"));
    expect(submitButton().disabled).toBe(false);
  });

  it("填到原表单：全部确认后把行、整批输入和回报交给页面，不调录入接口；回报一次报全部待交的行", async () => {
    let offline = true;
    const server = fakeServer([tick("1", "查看合同"), tick("2", "起草合同"), tick("3", "删除合同"), tick("4", "归档合同")],
      { view: { options: CHECK_OPTIONS, input: { position_name: "商务专员" } }, submitted: () => { if (offline) throw new TypeError("网络断开"); } });
    const fillForm = vi.fn();
    const { submitRow } = mount({ submitRow: undefined, fillForm, label: "AI 预填新模板" });
    await waitFor(() => expect(opener()?.textContent).toBe("AI 预填新模板"));
    await openPanel();
    await waitFor(() => expect(row("1")).not.toBeNull());
    expect(submitButton().textContent).toBe("填到表单里");
    expect(submitButton().disabled).toBe(true);
    fireEvent.change(select("3")!, { target: { value: "no" } });
    for (const [key, name] of [["1", /^确认/], ["2", /^确认/], ["3", /^确认/], ["4", /^不要这条/]] as const) {
      fireEvent.click(button(key, name)!);
      await waitFor(() => expect(button(key, /^改回未确认/)).not.toBeNull());
    }
    fireEvent.click(submitButton());
    await waitFor(() => expect(fillForm).toHaveBeenCalledTimes(1));
    expect(server.sent("POST", "/b1/submit")).toHaveLength(1);
    expect(submitRow).not.toHaveBeenCalled();
    const [filled, input, report] = fillForm.mock.calls[0]!;
    expect(filled.map((one: { rowKey: string }) => one.rowKey)).toEqual(["1", "2", "3"]);
    expect(input).toEqual({ positionName: "商务专员" });
    await waitFor(() => expect(screen.queryByTestId("ai-prefill-panel")).toBeNull());
    await expect(report("tpl_1")).resolves.toBe("已保存，但 AI 预填没记上，请打开这批点放弃");
    offline = false;
    await expect(report("tpl_1")).resolves.toBe("");
    expect(server.sent("POST", "/b1/submitted").at(-1)!.body).toMatchObject({ row_keys: ["1", "2"], result_id: "tpl_1" });
  });

  it("填到原表单：没有要交的行时只关面板", async () => {
    fakeServer([tick("1", "查看合同")], { view: { options: CHECK_OPTIONS } });
    const fillForm = vi.fn();
    mount({ submitRow: undefined, fillForm });
    await openPanel();
    await waitFor(() => expect(row("1")).not.toBeNull());
    fireEvent.click(button("1", /^不要这条/)!);
    await waitFor(() => expect(submitButton().disabled).toBe(false));
    fireEvent.click(submitButton());
    await waitFor(() => expect(screen.queryByTestId("ai-prefill-panel")).toBeNull());
    expect(fillForm).not.toHaveBeenCalled();
  });

  it("分组：小标题按给的次序出现，回车按画出来的次序走", async () => {
    fakeServer([tick("1", "查看合同"), tick("2", "起草合同"), tick("3", "删除合同")], { view: { options: CHECK_OPTIONS } });
    mount({ group: (rows) => [["建议多加的", rows.filter((one) => one.rowKey !== "1")], ["保持不变的", rows.filter((one) => one.rowKey === "1")]] });
    await openPanel();
    await waitFor(() => expect(headings()).toEqual(["建议多加的", "保持不变的"]));
    await waitFor(() => expect(document.activeElement).toBe(select("2")));
    fireEvent.keyDown(select("2")!, { key: "Enter" });
    await waitFor(() => expect(document.activeElement).toBe(select("3")));
    fireEvent.keyDown(select("3")!, { key: "Enter" });
    await waitFor(() => expect(document.activeElement).toBe(select("1")));
  });

  it("粘贴起始区：没粘文字不能取，粘了把文字交出去", async () => {
    const onStart = vi.fn();
    render(<AiPrefillPaste hint="一行一个。" label="货品清单" max={6000} busy={false} onStart={onStart} />);
    await waitFor(() => expect((screen.getByRole("button", { name: "开始取建议" }) as HTMLButtonElement).disabled).toBe(true));
    fireEvent.change(screen.getByRole("textbox", { name: "货品清单" }), { target: { value: "金酒 750ml" } });
    fireEvent.click(screen.getByRole("button", { name: "开始取建议" }));
    expect(onStart).toHaveBeenCalledWith("金酒 750ml");
  });
});

// PGM:899「谁发起、谁审批、结果是什么，都要能查到」：审计页用的只读查看。
describe("只读查看一批（888-R3）", () => {
  it("没有任何操作按钮，能看到发起人、建议值、确认值、确认人与确认时刻", async () => {
    fakeServer([
      item("1", "金酒", { value: 1300 }, { decision: "accept", revision: 1, confirmed_at: "2026-12-23T02:10:00Z", result_id: "sku_1" }),
      item("2", "朗姆", {}, { decision: "skip", revision: 1, confirmed_at: "2026-12-23T02:11:00Z" }),
    ]);
    render(<AiPrefillBatchView api={new AdminApi("test-token")} batchId="b1" />);
    await waitFor(() => expect(row("1")?.textContent).toContain("已提交"));
    expect(screen.getByTestId("ai-prefill-batch-view").textContent).toContain("发起人 张三");
    expect(row("1")!.children[2]!.textContent).toBe("内部结算价：12.00 元");
    expect(row("1")!.children[4]!.textContent).toContain("内部结算价：13.00 元");
    expect(row("1")!.textContent).toContain("确认人 张三，2026年12月23日 10:10");
    expect(row("2")!.textContent).toContain("不要这条");
    expect(screen.queryAllByRole("button")).toHaveLength(0);
    expect(screen.queryAllByRole("textbox")).toHaveLength(0);
  });
});
