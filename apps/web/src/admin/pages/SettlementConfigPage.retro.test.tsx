// 文件版本：V0.02
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { SettlementConfigPage } from "./SettlementConfigPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps } from "../types";
import { ALL_PERMS, MASTER, listRow, ok, renderRetroPanel, retroApp, retroItem, stubFetch, VERSION, type Write } from "./retro/retroTestData";

// 第十八批 CR 段第 395 条 395-R1、DH 段 E1-R17（BSM:521「确需追溯适用到生效日之前的，属于例外，必须单独申请、说明追溯范围与理由，经最高权限审批后
// 才可执行，追溯的范围与影响金额逐笔留痕。」；BSM:576 最高权限本人发起不需审批；追-10 原因分类；追-32、追-34 截止日；追-35 勾选综合体；
// 已-12「先算给我看」；已-14③ 必须上传合同或凭证）：结算配置中心「追溯适用申请」页签——提交表、申请列表与各状态、点开看详情；
// E1-RF1～RF6（支付通路费）、E1P-R9（内部结算价）各一例照申请页显示。
const BASE = "/api/v1/settlement/config/retro-applications";
const STATUSES: [string, string][] = [
  ["pending_review", "待最高权限审批"], ["pending_execute", "已算好，待最高权限执行"], ["approved", "已批准，等登记对方结清后执行"],
  ["returned", "已退回，改好再交"], ["withdrawn", "已撤回"], ["executed", "已执行"], ["abandoned", "已作废（最高权限点了不执行）"],
];

function routeFeeApp() {
  return retroApp({
    id: "scra_rf", config_type: "channel_fee", config_id: "cfp_route_v2", fee_label: "支付通路费", version_label: "微信支付 0.6%（全平台默认）",
    items: [
      retroItem({ document_type: "ticket_payment_route_fee", document_id: "pay_1", document_label: "2026年11月3日 微信支付 一笔票款", original_label: "原来没配费率",
        original_amount_cent: 10000, retro_amount_cent: 10022, impact_cent: 22, original_fee_cent: 0, retro_fee_cent: 60, destination: "随执行当月分账单" }),
      retroItem({ document_type: "ticket_payment_route_fee", document_id: "pay_2", document_label: "2026年11月4日 支付宝 一笔票款", original_label: "支付宝 0.8%",
        original_amount_cent: 10000, retro_amount_cent: 9988, impact_cent: -12, original_fee_cent: 80, retro_fee_cent: 92, destination: "随执行当月分账单" }),
    ],
  });
}

function internalPriceApp() {
  return retroApp({
    id: "scra_ip", config_type: "internal_price_item", config_id: "ipc_drink_v2", fee_label: "内部结算价", version_label: "天台酒吧 · 莫吉托 · 38 元",
    parties: [{ bucket: "pending", party_type: "merchant", party_id: "bar_1", party_name: "天台酒吧", money_kind: "voucher", pay_cent: 1000, collect_cent: 0, has_open_dispute: false }],
    notes: ["客人还没用的券，等核销那天按新价付。"],
    items: [
      retroItem({ document_type: "pass_gift_drink_verification", document_id: "gd_1", document_label: "天台酒吧 通票送酒一杯", business_date: "2026-11-05",
        original_label: "33 元", original_amount_cent: 3300, retro_amount_cent: 3800, impact_cent: 500, destination: "天台酒吧应付" }),
      retroItem({ document_type: "points_voucher", document_id: "pv_1", document_label: "天台酒吧 积分兑换的莫吉托券", business_date: "2026-11-06",
        original_label: "28 元", original_amount_cent: 2800, retro_amount_cent: 3800, impact_cent: 1000, destination: "核销时再付" }),
    ],
  });
}

function renderPage(userId = "usr_cfg", applications: unknown[] = [], details: Record<string, unknown>[] = []): Write[] {
  // 提交后返回并能读到的那一份：最高权限本人提交的先算好待执行，员工提交的待审批。
  const created = retroApp({ id: "scra_new", status: userId === MASTER ? "pending_execute" : "pending_review", submitted_by: userId });
  const writes = stubFetch((url, method) => {
    const detail = [...details, created].find((d) => method === "GET" && url.endsWith(`${BASE}/${String(d.id)}`));
    if (detail) return ok(detail);
    if (url.includes("/evidence/attachments/upload")) return ok({ id: "att_1" });
    if (method === "POST" && url.endsWith(BASE)) return ok(created);
    if (method === "POST") return ok(retroApp({ id: "scra_new", status: "executed" }));
    if (url.endsWith(BASE)) return ok({ versions: [VERSION], applications });
    if (url.includes("/settlement/config/overview")) return ok({ platform_defaults: [], pending_draft_count: 0, pending_drafts: [] });
    if (url.includes("/settlement/config/distribution-scheme")) {
      return ok({ versions: [], missing_rows: [], incentive_applications: [], notice_period: { period_value: 1, period_unit: "month", min_value: null, max_value: null } });
    }
    return null;
  });
  const props: AdminPageProps = {
    api: new AdminApi("test-token"),
    user: userId === MASTER ? { id: MASTER, username: "master-authority", accountType: "platform_admin" } : { id: userId, username: "config", accountType: "platform_admin" },
    setActionResult: vi.fn(), setGlobalError: vi.fn(), effectivePermissions: ALL_PERMS,
  };
  render(<SettlementConfigPage {...props} />);
  return writes;
}

async function fillForm(opts: { evidence?: boolean; category?: boolean } = {}) {
  await waitFor(() => expect(screen.queryByTestId("retro-config-type")).not.toBeNull());
  fireEvent.change(screen.getByTestId("retro-config-type"), { target: { value: "commission_rate" } });
  fireEvent.change(screen.getByTestId("retro-version"), { target: { value: "bcrc_d_v2" } });
  fireEvent.change(screen.getByTestId("retro-from"), { target: { value: "2026-11-01" } });
  if (opts.category !== false) fireEvent.change(screen.getByTestId("retro-reason-category"), { target: { value: "late_contract" } });
  fireEvent.change(screen.getByTestId("retro-reason"), { target: { value: "合同 15 日才签" } });
  if (opts.evidence !== false) {
    fireEvent.change(screen.getByTestId("retro-evidence"), { target: { files: [new File(["合同"], "合同.pdf", { type: "application/pdf" })] } });
    await waitFor(() => expect(screen.getByTestId("retro-evidence-list").textContent).toContain("合同.pdf"));
  }
}

describe("SettlementConfigPage 追溯适用申请（395-R1、E1-R17）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/");
  });

  it("起始日晚于截止日、缺原因分类、缺凭证各有中文提示，都不提交", async () => {
    const writes = renderPage();
    await fillForm({ evidence: false, category: false });
    fireEvent.change(screen.getByTestId("retro-to"), { target: { value: "2026-10-31" } });
    fireEvent.click(screen.getByTestId("retro-submit"));
    await waitFor(() => expect(screen.getByTestId("retro-error").textContent).toContain("追溯起始日期不能晚于截止日期。"));
    fireEvent.change(screen.getByTestId("retro-to"), { target: { value: "2026-11-15" } });
    fireEvent.click(screen.getByTestId("retro-submit"));
    await waitFor(() => expect(screen.getByTestId("retro-error").textContent).toContain("请选择原因分类。"));
    fireEvent.change(screen.getByTestId("retro-reason-category"), { target: { value: "entry_error" } });
    fireEvent.click(screen.getByTestId("retro-submit"));
    await waitFor(() => expect(screen.getByTestId("retro-error").textContent).toContain("请上传合同或凭证（至少一份）。"));
    expect(writes.filter((w) => w.url.endsWith(BASE))).toHaveLength(0);
  });

  it("员工提交最高权限审批：截止日默认生效前一天，提交体带截止日、综合体、原因分类与凭证", async () => {
    const writes = renderPage("usr_cfg");
    await fillForm();
    expect((screen.getByTestId("retro-to") as HTMLInputElement).value).toBe("2026-11-15");
    expect(screen.getByTestId("retro-submit").textContent).toContain("提交最高权限审批");
    fireEvent.click(screen.getByTestId("retro-submit"));
    await waitFor(() => expect(writes.some((w) => w.url.endsWith(BASE))).toBe(true));
    const body = writes.find((w) => w.url.endsWith(BASE))?.body ?? {};
    expect(body).toMatchObject({ config_type: "commission_rate", config_id: "bcrc_d_v2", retro_from: "2026-11-01", retro_to: "2026-11-15",
      reason_category: "late_contract", reason: "合同 15 日才签", evidence_attachment_ids: ["att_1"] });
    expect(body).toHaveProperty("project_ids");
    expect(body.idempotency_key).toBeTruthy();
  });

  it("最高权限「先算给我看」：先出逐笔清单与「执行」，点了才发 execute", async () => {
    const writes = renderPage(MASTER);
    await fillForm();
    expect(screen.getByTestId("retro-submit").textContent).toContain("先算给我看");
    fireEvent.click(screen.getByTestId("retro-submit"));
    await waitFor(() => expect(screen.queryByTestId("retro-execute")).not.toBeNull());
    expect(screen.getByTestId("retro-item-scra_new-cm_a").textContent).toContain("少补 ¥50.00");
    expect(writes.some((w) => w.url.endsWith("/execute"))).toBe(false);
    fireEvent.click(screen.getByTestId("retro-execute"));
    await waitFor(() => expect(writes.some((w) => w.url.endsWith(`${BASE}/scra_new/execute`))).toBe(true));
  });

  it("申请列表按七种状态显示中文，影响金额写少补／多退", async () => {
    renderPage("usr_cfg", STATUSES.map(([status], i) => listRow({ id: `scra_${i}`, status, net_impact_cent: i % 2 ? -2500 : 5000 })));
    await waitFor(() => expect(screen.queryByTestId("retro-application-scra_1")?.textContent).toContain(STATUSES[1]![1]));
    STATUSES.forEach(([, label], i) => expect(screen.getByTestId(`retro-application-scra_${i}`).textContent).toContain(label));
    expect(screen.getByTestId("retro-application-scra_0").textContent).toContain("少补 ¥50.00");
    expect(screen.getByTestId("retro-application-scra_1").textContent).toContain("多退 ¥25.00");
    expect(screen.getByTestId("retro-application-scra_0").textContent).toContain("合同晚签");
  });

  // E1-RF6（支付通路费）：一笔票款一行，影响＝扣通路费后的净额之差，正＝少补。
  it("支付通路费申请：两笔票款分别少补 0.22、多退 0.12，原来没配费率的照写", async () => {
    renderPage("usr_cfg", [listRow({ id: "scra_rf", config_type: "channel_fee", fee_label: "支付通路费" })], [routeFeeApp()]);
    await waitFor(() => expect(screen.queryByTestId("retro-open-scra_rf")).not.toBeNull());
    fireEvent.click(screen.getByTestId("retro-open-scra_rf"));
    await waitFor(() => expect(screen.queryByTestId("retro-item-scra_rf-pay_1")).not.toBeNull());
    const text = screen.getByTestId("retro-summary-scra_rf").textContent ?? "";
    for (const expected of ["支付通路费", "票款", "少补 ¥0.22", "多退 ¥0.12", "原来没配费率"]) expect(text).toContain(expected);
  });

  // E1P-R9（追-66、追-155、追-182）：内部结算价申请——单据类型中文、积分券写发券营业日、还没核销的券单列；金额「¥」两位小数（E1-R17）。
  it("内部结算价申请：送酒补 5.00、积分券还没核销 10.00，写发券营业日与还没核销的券，不露编号", async () => {
    renderPage("usr_cfg", [listRow({ id: "scra_ip", config_type: "internal_price_item", fee_label: "内部结算价" })], [internalPriceApp()]);
    await waitFor(() => expect(screen.queryByTestId("retro-open-scra_ip")).not.toBeNull());
    fireEvent.click(screen.getByTestId("retro-open-scra_ip"));
    await waitFor(() => expect(screen.queryByTestId("retro-item-scra_ip-gd_1")).not.toBeNull());
    const text = screen.getByTestId("retro-summary-scra_ip").textContent ?? "";
    for (const expected of ["内部结算价", "通票送酒", "少补 ¥5.00", "发券营业日", "还没核销的券", "客人还没用的券"]) expect(text).toContain(expected);
    expect(screen.getByTestId("retro-item-scra_ip-pv_1").textContent).toContain("客人拿券领的（积分兑换）");
    expect(text).not.toMatch(/vi_|arap_|cfg_|bar_|ipc_/);
  });
});

// 第十八批 DP 段第 512 条 512-R4（规矩 62「……有平台审批权限的人批了才生效」；规矩 31 提交或发起的人不能自己批，最高权限除外；规矩 40「姓名（账号）」；
// 规矩 48 送审没批的能撤回；2026-12-10 18DP 控制席判定第 2、5、6 点）：追溯适用申请页签下方列超池审批申请——改动写中文与后端拼好的内容、逐票超出、理由、
// 状态与提交人、发起人「姓名（账号）」；持 settlement.bill.special_approve 的可批准、驳回，提交人与改动发起人置灰写原因；提交人可撤回。
const POOL = "/api/v1/settlement/config/pool-overflow-applications";
function poolApp(over: Record<string, unknown> = {}) {
  return {
    id: "ppo_1", change_type: "channel_fee", change_type_label: "渠道费", change_id: "cfc_d_1", change_summary: "销售渠道费 美团：8% → 12%",
    initiated_by: "u3", initiated_by_name: "王五", reason: "美团大促让利", status: "pending", max_excess_cent: 10000,
    submitted_by: "u2", submitted_by_name: "李四", submitted_at: "2026-12-10T02:00:00Z", decided_by: null, decided_by_name: null, decided_at: null,
    decision_note: null, lines: [{ scheme_version_id: "sv_1", ticket_type_id: "tt_1", ticket_name: "夜场通票", project_id: "prj_1", project_name: "一号综合体",
      from_date: "2026-12-01", lowest_price_cent: 20000, pool_cent: 150000, first_segment_cent: 160000, excess_cent: 10000 }],
    ...over,
  };
}
function stubPool(rows: unknown[]): Write[] {
  return stubFetch((url, method) => {
    if (method === "GET" && url.endsWith(POOL)) return ok(rows);
    if (method === "GET" && url.endsWith(BASE)) return ok({ versions: [], applications: [] });
    return null;
  });
}

describe("超池审批申请列表（第 512 条 512-R4）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/");
  });

  it("持审批权限的第三人：行写改动中文与内容、逐票超出、理由、状态与「姓名（账号）」，可批准", async () => {
    const writes = stubPool([poolApp()]);
    renderRetroPanel({ userId: "u1" });
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-approve-ppo_1")).not.toBeNull());
    const row = screen.getByTestId("pool-overflow-ppo_1").textContent ?? "";
    for (const text of ["渠道费", "销售渠道费 美团：8% → 12%", "夜场通票（一号综合体，第一段 1,600.00 元，池 1,500.00 元，每份超出 100.00 元，自 2026年12月1日起）",
      "美团大促让利", "待审批", "李四（u2）", "王五（u3）"]) expect(row).toContain(text);
    expect(row).not.toContain("channel_fee");
    expect(screen.queryByTestId("pool-overflow-withdraw-ppo_1")).toBeNull();
    fireEvent.click(screen.getByTestId("pool-overflow-approve-ppo_1"));
    await waitFor(() => expect(writes.some((w) => w.method === "POST" && w.url.endsWith(`${POOL}/ppo_1/approve`))).toBe(true));
  });

  it("提交人或改动发起人本人：批准、驳回置灰并写明原因，提交人可撤回；最高权限本人不受限", async () => {
    const writes = stubPool([poolApp({ id: "ppo_s", submitted_by: "u1", submitted_by_name: "张三" }), poolApp({ id: "ppo_i", initiated_by: "u1", initiated_by_name: "张三" })]);
    const view = renderRetroPanel({ userId: "u1" });
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-approve-ppo_s")).not.toBeNull());
    for (const id of ["ppo_s", "ppo_i"]) {
      expect((screen.getByTestId(`pool-overflow-approve-${id}`) as HTMLButtonElement).disabled).toBe(true);
      expect((screen.getByTestId(`pool-overflow-reject-${id}`) as HTMLButtonElement).disabled).toBe(true);
      expect(screen.getByTestId(`pool-overflow-self-${id}`).textContent).toBe("提交人与改动发起人不能审批这份超池审批申请，须另一位有平台审批权限的人审批");
    }
    expect(screen.queryByTestId("pool-overflow-withdraw-ppo_i")).toBeNull();
    fireEvent.click(screen.getByTestId("pool-overflow-withdraw-ppo_s"));
    await waitFor(() => expect(writes.some((w) => w.method === "POST" && w.url.endsWith(`${POOL}/ppo_s/withdraw`))).toBe(true));
    view.unmount();

    stubPool([poolApp({ id: "ppo_m", submitted_by: MASTER, submitted_by_name: "最高权限", initiated_by: MASTER, initiated_by_name: "最高权限" })]);
    renderRetroPanel({ userId: MASTER, isMaster: true });
    await waitFor(() => expect(screen.queryByTestId("pool-overflow-approve-ppo_m")).not.toBeNull());
    expect((screen.getByTestId("pool-overflow-approve-ppo_m") as HTMLButtonElement).disabled).toBe(false);
    expect(screen.queryByTestId("pool-overflow-self-ppo_m")).toBeNull();
  });
});
