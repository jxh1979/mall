// 文件版本：V0.01
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { ComplianceRemindersPage } from "./ComplianceRemindersPage";
import { AdminApi } from "../client/adminClient";
import type { EffectivePermissionsState } from "../types";

// 第 888 条 888-R7（PGM:532 证照材料的日期、责任主体给出待人工确认建议；PGM:531 换证更新后不再阻断）：证照录入的 AI 预填。
// 经真实客户端，只桩网络层，假应答按后端蛇形键。
type Json = Record<string, unknown>;
const choice = (value: string, label: string) => ({ value, label });
const SHOP = choice("mch-1", "甲小馆");
const FOOD = choice("food_license", "食品经营许可证");
const FIRE = choice("fire_certificate", "消防安全证照");
const NEW = choice("new", "新建一条");
const RENEW = choice("cei-old", "给「甲小馆·食品经营许可证」登记续期（现到2026年1月31日）");
/** 有建议的给建议值，没有的由人填：值直接放进 value。 */
const license = (key: string, suggested: boolean, values: Record<string, unknown>): Json => ({
  row_key: key, object_id: null, title: `第 ${key} 张`, reason: suggested ? "有效期至2036年1月31日" : null, suggest_status: suggested ? "suggested" : "none",
  notice: "食品经营许可证 有效期至2036年1月31日", decision: null, confirmed_at: null, revision: 0, unchanged: false, result_id: null, optional: false,
  fields: ([["merchant_id", "归属商户", "choice", true], ["item_type", "证照类型", "choice", true], ["item_name", "证照名称", "text", true],
    ["valid_from", "有效期起", "date", false], ["valid_to", "有效期止", "date", true], ["document_no", "证照编号", "text", false],
    ["handling", "办理方式", "choice", true]] as const).map(([field, label, type, required]) => ({
    key: field, label, type, required, read_only: false, current: null, suggested: suggested ? values[field] ?? null : null, value: values[field] ?? null })),
});
const ROWS = () => [
  license("1", true, { merchant_id: SHOP, item_type: FOOD, item_name: "食品经营许可证", valid_from: "2026-02-01", valid_to: "2036-01-31", handling: RENEW }),
  license("2", true, { merchant_id: SHOP, item_type: FIRE, item_name: "消防验收", valid_to: "2036-05-31", handling: NEW }),
  license("3", false, { merchant_id: SHOP, item_type: FIRE, item_name: "手工填的", valid_to: "2036-06-30", document_no: "XF-3", handling: NEW }),
];
const EXISTING = [
  { id: "cei-old", merchant_id: "mch-1", item_type: "food_license", item_name: "食品经营许可证", valid_to: "2026-01-31", status: "active", source_type: "manual", expiry_action: "block_operation" },
  { id: "cei-ai", merchant_id: "mch-1", item_type: "insurance", item_name: "财产险", valid_to: "2036-01-31", status: "active", source_type: "ai_suggestion", expiry_action: "remind_only" },
];

const ok = (data: unknown) => new Response(JSON.stringify({ success: true, code: "OK", data }), { status: 200, headers: { "content-type": "application/json" } });

function fakeServer(rows: Json[]) {
  const calls: { method: string; path: string; body: Json }[] = [];
  const batch = (status: string) => ({ id: "b1", scene: "expiry_item", status, owner_name: "张三", model: null, pending_count: 0, missing_count: 0, rows,
    options: [{ field_key: "merchant_id", choices: [SHOP] }, { field_key: "item_type", choices: [FOOD, FIRE] }, { field_key: "handling", choices: [NEW, RENEW] }],
    input: null, created_at: "2026-12-24T00:00:00Z" });
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input);
    const method = init?.method ?? "GET";
    const body = init?.body ? JSON.parse(String(init.body)) as Json : {};
    calls.push({ method, path, body });
    if (path.includes("/ai-prefill/batches/current")) {
      return ok({ ai_enabled: true, can_start: true, cannot_start_reason: null, batch: rows.length ? batch("reviewing") : null });
    }
    const key = /\/ai-prefill\/batches\/b1\/rows\/(.+)$/.exec(path)?.[1];
    if (key) return ok(Object.assign(rows.find((one) => one.row_key === key)!, { decision: body.decision, revision: 1 }));
    if (path.endsWith("/ai-prefill/batches")) return ok(batch("reviewing"));
    if (path.endsWith("/ai-prefill/batches/b1/submit")) return ok(batch("submitting"));
    if (path.endsWith("/ai-prefill/batches/b1/submitted")) {
      for (const one of rows) if ((body.row_keys as string[]).includes(String(one.row_key))) one.result_id = body.result_id;
      return ok(batch(rows.every((one) => one.result_id) ? "done" : "submitting"));
    }
    if (path.endsWith("/renewal")) return ok({ id: "cei-old" });
    if (method === "POST" && path.endsWith("/compliance/expiry-items")) return ok({ id: `cei-${body.item_name}` });
    if (path.endsWith("/compliance/expiry-items")) return ok({ items: EXISTING });
    if (path.includes("/platform/merchants")) return ok([{ id: SHOP.value, merchant_name: SHOP.label }]);
    return ok({ items: [] });
  }));
  return { calls, sent: (tail: string) => calls.filter((call) => call.method === "POST" && call.path.endsWith(tail)) };
}

const ALL: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
const mount = () => render(<ComplianceRemindersPage api={new AdminApi("test-token")} user={{ id: "u1", username: "admin", accountType: "platform_admin" }}
  setActionResult={vi.fn()} setGlobalError={vi.fn()} effectivePermissions={ALL} />);
/** 打开「③ 合规证照到期」标签。 */
async function licenses() {
  await waitFor(() => expect(screen.queryByRole("tab", { name: "③ 合规证照到期" })).not.toBeNull());
  fireEvent.click(screen.getByRole("tab", { name: "③ 合规证照到期" }));
}
async function open() {
  await licenses();
  await waitFor(() => expect((screen.queryByTestId("ai-prefill-open") as HTMLButtonElement | null)?.disabled).toBe(false));
  fireEvent.click(screen.getByTestId("ai-prefill-open"));
  await waitFor(() => expect(screen.queryByTestId("ai-prefill-panel")).not.toBeNull());
}

afterEach(() => vi.unstubAllGlobals());

describe("证照录入 AI 预填（888-R7）", () => {
  it("起始区写明一张证照写在一起、两张之间空一行", async () => {
    const server = fakeServer([]);
    mount();
    await open();
    expect(screen.getByTestId("ai-prefill-panel").textContent).toContain("系统不识别扫描件和图片，请从电子稿复制文字。请先去掉个人姓名和住址。一张证照写在一起，两张之间空一行");
    fireEvent.change(screen.getByLabelText("证照文字"), { target: { value: "食品经营许可证\n\n保险单" } });
    fireEvent.click(screen.getByRole("button", { name: "开始取建议" }));
    await waitFor(() => expect(server.sent("/ai-prefill/batches")[0]?.body).toMatchObject({ scene: "expiry_item", target: "new", input: { text: "食品经营许可证\n\n保险单" } }));
  });

  it("续期与新建各发对应接口；取到过建议的来源传智能识别，全由人填的传人工；交完复核面板还在、证照表换成新的", async () => {
    const server = fakeServer(ROWS());
    mount();
    await open();
    for (const key of ["1", "2", "3"]) {
      const line = () => within(screen.getByTestId(`ai-prefill-row-${key}`));
      fireEvent.click(line().getByRole("button", { name: /^确认/ }));
      await waitFor(() => expect(line().queryByRole("button", { name: /^改回未确认/ })).not.toBeNull());
    }
    const lists = () => server.calls.filter((call) => call.method === "GET" && call.path.endsWith("/compliance/expiry-items")).length;
    const before = lists();
    fireEvent.click(screen.getByTestId("ai-prefill-submit"));
    await waitFor(() => expect(server.sent("/ai-prefill/batches/b1/submitted").map((call) => [call.body.row_keys, call.body.result_id]))
      .toEqual([[["1"], "cei-old"], [["2"], "cei-消防验收"], [["3"], "cei-手工填的"]]));
    expect(server.sent("/compliance/expiry-items/cei-old/renewal").map((call) => call.body)).toEqual([
      { idempotency_key: "b1-1-1", valid_from: "2026-02-01", valid_to: "2036-01-31", document_no: null }]);
    const common = { subject_type: "merchant", subject_id: "mch-1", merchant_id: "mch-1", item_type: "fire_certificate", valid_from: null, human_confirmed: true, owner_user_id: "u1" };
    expect(server.sent("/compliance/expiry-items").map((call) => call.body)).toEqual([
      { ...common, idempotency_key: "b1-2-1", item_name: "消防验收", valid_to: "2036-05-31", document_no: null, source_type: "ai_suggestion" },
      { ...common, idempotency_key: "b1-3-1", item_name: "手工填的", valid_to: "2036-06-30", document_no: "XF-3", source_type: "manual" }]);
    await waitFor(() => expect(lists()).toBe(before + 1));
    expect(screen.getByTestId("ai-prefill-progress").textContent).toBe("这批 3 条都处理完了");
  });

  it("证照表有「来源」列：智能识别建议、人工录入", async () => {
    fakeServer([]);
    mount();
    await licenses();
    await waitFor(() => expect(within(screen.getByTestId("compliance-expiry-items-table")).queryByRole("columnheader", { name: "来源" })).not.toBeNull());
    const cells = (id: string) => within(screen.getByTestId(`compliance-expiry-row-${id}`)).getAllByRole("cell").map((one) => one.textContent);
    const at = within(screen.getByTestId("compliance-expiry-items-table")).getAllByRole("columnheader").findIndex((one) => one.textContent === "来源");
    expect([cells("cei-ai")[at], cells("cei-old")[at]]).toEqual(["智能识别建议", "人工录入"]);
  });
});
