// 文件版本：V0.01
import { render } from "@testing-library/react";
import { vi } from "vitest";

import { RetroApplicationsPanel } from "../RetroApplicationsPanel";
import { AdminApi } from "../../client/adminClient";
import type { EffectivePermissionsState } from "../../types";

// 第十八批 DH 段第 395 条 E1-R17：追溯申请页、审批页用例共用的假响应（蛇形键，同后端 RetroApplicationViews）与挂载。
export const ALL_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };
export const MASTER = "usr_master_authority";

export function ok(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }), { status: 200, headers: { "content-type": "application/json" } });
}

export function fail(status: number, code: string, detailCode: string, message: string): Response {
  return new Response(JSON.stringify({ success: false, code, detail_code: detailCode, message }), { status, headers: { "content-type": "application/json" } });
}

export const VERSION = {
  config_type: "commission_rate", config_id: "bcrc_d_v2", summary: "卡座提成费率：一号综合体 · 天台酒吧 · 销售人员 · 20%", effective_from: "2026-11-16",
  activated_at: "2026-11-16T02:00:00Z", project_id: "prj_1", merchant_id: "bar_1", replaced: false, value_label: "20%",
};

export function retroItem(over: Record<string, unknown> = {}) {
  return {
    document_type: "bar_commission_calculation", document_id: "cm_a", document_label: "天台酒吧 卡座 A1 的账单", business_date: "2026-11-03",
    original_label: "销售人员 15%", original_amount_cent: 15000, retro_amount_cent: 20000, impact_cent: 5000, original_fee_cent: null, retro_fee_cent: null,
    self_only: false, destination: "下个月工资补发", reversed_note: null, ...over,
  };
}

export function retroApp(over: Record<string, unknown> = {}) {
  return {
    id: "scra_9", config_type: "commission_rate", config_id: "bcrc_d_v2", fee_label: "卡座提成费率", version_label: "天台酒吧 · 销售人员 · 20%",
    version_replaced: false, retro_from: "2026-11-01", retro_to: "2026-11-15", range_text: "2026年11月1日 至 2026年11月15日",
    all_projects: false, project_ids: ["prj_1"], project_names: "一号综合体", reason_category: "late_contract", reason: "合同 15 日才签",
    evidence_attachment_ids: ["att_1"], status: "pending_review", submitted_by: "usr_cfg", submitted_by_name: "配置员小王",
    submitted_impact_cent: 2500, submitted_item_count: 2, executed_impact_cent: null, executed_item_count: null, net_impact_cent: null,
    submitted_at: "2026-11-15T08:00:00Z", executed_at: null, remainder_closed_at: null,
    events: [{ event: "submitted", event_label: "提交", actor_name: "配置员小王", note: null, impact_cent: 2500, item_count: 2, created_at: "2026-11-15T08:00:00Z" }],
    submitted_summary: { item_count: 2, impact_cent: 2500, unaffected_count: 0, pay_cent: 5000, collect_cent: 2500 }, executed_summary: null,
    changes: [], by_original: [], parties: [], months: [],
    items: [retroItem(), retroItem({ document_id: "cm_b", document_label: "天台酒吧 卡座 B2 的账单", business_date: "2026-11-04",
      original_amount_cent: 12500, retro_amount_cent: 10000, impact_cent: -2500, destination: "下个月工资扣回" })],
    items_total: 2, unaffected_note: null, counterparty: null, notes: [], hints: [], daily_closes: [], incentives: [],
    ...over,
  };
}

/** 列表行只带头与合计（同后端 overview）；items 给空数组，旧版面板也能照常渲染。 */
export function listRow(over: Record<string, unknown> = {}) {
  const { events: _e, items: _i, parties: _p, ...head } = retroApp(over);
  void _e; void _i; void _p;
  return { ...head, items: [] };
}

export type Write = { url: string; method: string; body: Record<string, unknown> };

/** 拦 fetch：route 返回 null 时按空数组；写请求（非 GET）记进 writes。 */
export function stubFetch(route: (url: string, method: string) => Response | null): Write[] {
  const writes: Write[] = [];
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    const method = (init?.method ?? "GET").toUpperCase();
    if (method !== "GET") writes.push({ url, method, body: typeof init?.body === "string" ? JSON.parse(init.body) : {} });
    return Promise.resolve(route(url, method) ?? ok([]));
  }));
  return writes;
}

/** 挂申请页签面板；focus 写进地址的 retro_application_id（日结页、审阅页点过来的样子）。 */
export function renderRetroPanel(opts: { userId?: string; isMaster?: boolean; perms?: EffectivePermissionsState; focus?: string } = {}) {
  window.history.replaceState({}, "", opts.focus ? `/admin/settlement/config?retro_application_id=${opts.focus}` : "/admin/settlement/config");
  const props = { api: new AdminApi("test-token"), effectivePermissions: opts.perms ?? ALL_PERMS, isMaster: opts.isMaster ?? false, userId: opts.userId ?? "usr_cfg" };
  return render(<RetroApplicationsPanel {...props} />);
}
