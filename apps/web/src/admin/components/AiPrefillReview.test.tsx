// 文件版本：V0.01
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { AiPrefillBatchView, AiPrefillReview } from "./AiPrefillReview";
import { AdminApi } from "../client/adminClient";
import type { EffectivePermissionsState } from "../types";

// 第 888 条 888-R3（BSM:1634「建议值与现有值并排显示，由人工逐条确认或修改，全部确认后才能提交……AI 不可用时，照常由人工填写」；第 888 条「回车确认并跳到
// 下一条、关掉再开从没确认的接着来」；规矩 98「全部逐条确认」；规矩 36 事先知道必被拒的先变灰）。经真实客户端，只桩网络层，假应答按后端蛇形键。
type Json = Record<string, unknown>;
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

const GRANTED: EffectivePermissionsState = { status: "ready", value: { grants: ["demo.submit"], denies: [], wildcard: false } };
const envelope = (status: number, body: Json) => new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });
const ok = (data: unknown) => envelope(200, { success: true, code: "OK", data });
const refuse = (status: number, detail: string, message: string) => envelope(status, { success: false, code: "CONFLICT", detail_code: detail, message });

/** 照后端的状态机桩一批：逐条确认、全部确认才能提交、逐条回报后转已完成。suggest 可换成自定的取建议应答。 */
function fakeServer(rows: FakeRow[] | null, options: { current?: Json; suggest?: () => Promise<void>; submit?: () => Response | undefined; submitted?: () => void } = {}) {
  const state = { status: "reviewing", rows: rows ?? [], exists: rows !== null };
  const calls: { method: string; path: string; body: Json }[] = [];
  const view = () => JSON.parse(JSON.stringify({ id: "b1", scene: "demo", target: "merchant:m1", status: state.status, owner_name: "张三", model: "本机模型",
    pending_count: state.rows.filter((row) => row.suggest_status === "pending").length, rows: state.rows, confirmed_at: null, created_at: "2026-12-23T02:00:00Z" })) as Json;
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
      row.fields = row.fields.map((f) => (String(f.key) in values ? { ...f, value: values[String(f.key)] } : f));
      row.decision = body.decision as string | null;
      if (row.decision) row.revision += 1;
      row.unchanged = row.decision === "accept" && priceOf(row).value === priceOf(row).current;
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
    await waitFor(() => expect(row("1")!.textContent).toContain("网络断开"));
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
    expect(row("1")!.textContent).not.toContain("网络断开");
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
    expect(onRowsViewed).toHaveBeenCalledTimes(1);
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
