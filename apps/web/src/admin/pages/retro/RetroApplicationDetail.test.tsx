// 文件版本：V0.03
import { cleanup, fireEvent, screen, waitFor, within } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { MASTER, ok, renderRetroPanel, retroApp, retroItem, stubFetch, VERSION } from "./retroTestData";

// 第十八批 DH 段第 395 条 E1-R17（BSM:521「……追溯的范围与影响金额逐笔留痕。」；已-13 两个数并存；追-45 每家每公司三块；追-7 退回改后再交；
// 2026-12-02 E1-Q2「不执行了」只有最高权限；RF-Q1/E1C-Q1「对方已按此费率结过」0 元登记）与 E1C-R5（追-66、追-97）：申请详情。
// 从地址 retro_application_id 打开（日结页、审阅页点过来的样子）。
const BASE = "/api/v1/settlement/config/retro-applications";

function route(detail: Record<string, unknown>) {
  return (url: string, method: string) => {
    if (method === "GET" && url.endsWith(`${BASE}/${String(detail.id)}`)) return ok(detail);
    if (method === "GET" && url.endsWith(BASE)) return ok({ versions: [VERSION], applications: [] });
    if (url.includes("/evidence/attachments/upload")) return ok({ id: "att_cp" });
    if (method === "POST") return ok(detail);
    return null;
  };
}

const REFUND_DIRECTION = { direction: "refund", direction_label: "对方退回", system_cent: 1200, registered_cent: 0, allocated_cent: 0, remaining_cent: 1200,
  over_cent: 0, closed: false, text: "等对方退回" };

/** 要等对方结清的支付通路费申请（还没登记）。 */
function channelFeeApp(over: Record<string, unknown> = {}) {
  return retroApp({ config_type: "channel_fee", fee_label: "支付通路费", counterparty: { directions: [REFUND_DIRECTION], settlements: [] }, ...over });
}

/** 在登记表勾「对方已按此费率结过」、填日期、传对账单后点登记。 */
async function registerAtRate() {
  fireEvent.click(screen.getByTestId("retro-cp-at-rate"));
  fireEvent.change(screen.getByTestId("retro-cp-date"), { target: { value: "2026-11-25" } });
  fireEvent.change(screen.getByTestId("retro-cp-evidence"), { target: { files: [new File(["对账"], "对账单.pdf", { type: "application/pdf" })] } });
  await waitFor(() => expect(screen.getByTestId("retro-counterparty-form").textContent).toContain("对账单.pdf"));
  fireEvent.click(screen.getByTestId("retro-cp-submit"));
}

describe("追溯申请详情（E1-R17）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    window.history.replaceState({}, "", "/");
  });

  it("提交时与执行时两个数并存、写「1 笔变动」；各家分三块；自收行写不产生补退；版本被替换有提示", async () => {
    stubFetch(route(retroApp({
      status: "executed", version_replaced: true, executed_at: "2026-11-20T08:00:00Z",
      executed_summary: { item_count: 3, impact_cent: 3500, unaffected_count: 0, pay_cent: 6000, collect_cent: 2500 },
      changes: [{ document_label: "天台酒吧 卡座 C3 的账单", change: "added", text: "提交后新结的一笔，执行时补上" }],
      parties: [
        { bucket: "paid", party_type: "employee", party_id: "stf_1", party_name: "销售员小李", money_kind: "commission", pay_cent: 5000, collect_cent: 0, has_open_dispute: false },
        { bucket: "self", party_type: "entity", party_id: "ent_1", party_name: "娱乐平台公司", money_kind: "incentive_subsidy", pay_cent: 0, collect_cent: 900, has_open_dispute: false },
        { bucket: "pending", party_type: "merchant", party_id: "bar_9", party_name: "天台酒吧", money_kind: "voucher", pay_cent: 1000, collect_cent: 0, has_open_dispute: true },
      ],
      items: [retroItem(), retroItem({ document_id: "cm_s", document_label: "天台酒吧 卡座 D4 的账单", self_only: true, impact_cent: 300, destination: null })],
    })));
    renderRetroPanel({ focus: "scra_9" });
    await waitFor(() => expect(screen.queryByTestId("retro-summary-scra_9")).not.toBeNull());
    const numbers = screen.getByTestId("retro-numbers").textContent ?? "";
    expect(numbers).toContain("提交时：2 笔，少补 ¥25.00");
    expect(numbers).toContain("执行时：3 笔，少补 ¥35.00");
    expect(numbers).toContain("1 笔变动");
    expect(screen.getByTestId("retro-changes").textContent).toContain("提交后新结的一笔");
    expect(screen.getByTestId("retro-parties-paid").textContent).toContain("销售员小李");
    expect(screen.getByTestId("retro-parties-paid").textContent).toContain("提成");
    expect(screen.getByTestId("retro-parties-self").textContent).toContain("超池补贴（娱乐平台公司出）");
    expect(screen.getByTestId("retro-parties-pending").textContent).toContain("还没核销的券");
    expect(screen.getByTestId("retro-parties-pending").textContent).toContain("有未结异议");
    expect(screen.getByTestId("retro-item-scra_9-cm_s").textContent).toContain("自收，不产生补退");
    expect(screen.getByTestId("retro-version-replaced").textContent).toContain("该版已被替换");
    expect(document.body.textContent).not.toMatch(/commission|incentive_subsidy|voucher|bcrc_|stf_|ent_1/);
  });

  it("已退回：本人见「改后再交」并看得到退回理由，点开即改后再交表", async () => {
    stubFetch(route(retroApp({
      status: "returned",
      events: [
        { event: "submitted", event_label: "提交", actor_name: "配置员小王", note: null, impact_cent: 2500, item_count: 2, created_at: "2026-11-15T08:00:00Z" },
        { event: "returned", event_label: "退回", actor_name: "最高权限", note: "合同附件缺盖章页，补上再交", impact_cent: null, item_count: null, created_at: "2026-11-16T08:00:00Z" },
      ],
    })));
    renderRetroPanel({ focus: "scra_9", userId: "usr_cfg" });
    await waitFor(() => expect(screen.queryByTestId("retro-resubmit")).not.toBeNull());
    expect(screen.getByTestId("retro-resubmit")).not.toBeDisabled();
    expect(screen.getByTestId("retro-return-note").textContent).toContain("合同附件缺盖章页，补上再交");
    fireEvent.click(screen.getByTestId("retro-resubmit"));
    await waitFor(() => expect(screen.queryByTestId("retro-resubmit-form")).not.toBeNull());
  });

  it("已批准：最高权限见「不执行了」，员工看不到", async () => {
    stubFetch(route(retroApp({ status: "approved" })));
    renderRetroPanel({ focus: "scra_9", userId: MASTER, isMaster: true });
    await waitFor(() => expect(screen.queryByTestId("retro-abandon")).not.toBeNull());
    expect(screen.getByTestId("retro-abandon").textContent).toContain("不执行了");
    cleanup();
    renderRetroPanel({ focus: "scra_9", userId: "usr_cfg", isMaster: false });
    await waitFor(() => expect(screen.queryByTestId("retro-summary-scra_9")).not.toBeNull());
    expect(screen.queryByTestId("retro-abandon")).toBeNull();
  });

  it("登记对方结清：勾「对方已按此费率结过」后两个金额框禁用为 0，提交体 already_at_rate=true、两数 0、带凭证", async () => {
    const writes = stubFetch(route(retroApp({
      config_type: "channel_fee", fee_label: "支付通路费", status: "approved",
      counterparty: {
        directions: [{ direction: "refund", direction_label: "对方退回", system_cent: 1200, registered_cent: 0, allocated_cent: 0, remaining_cent: 1200, over_cent: 0, closed: false, text: "等对方退回" }],
        settlements: [],
      },
    })));
    renderRetroPanel({ focus: "scra_9" });
    await waitFor(() => expect(screen.queryByTestId("retro-counterparty-form")).not.toBeNull());
    fireEvent.click(screen.getByTestId("retro-cp-at-rate"));
    expect(screen.getByTestId("retro-cp-refunded")).toBeDisabled();
    expect(screen.getByTestId("retro-cp-paid")).toBeDisabled();
    expect((screen.getByTestId("retro-cp-refunded") as HTMLInputElement).value).toBe("0");
    fireEvent.change(screen.getByTestId("retro-cp-date"), { target: { value: "2026-11-25" } });
    fireEvent.change(screen.getByTestId("retro-cp-evidence"), { target: { files: [new File(["对账"], "对账单.pdf", { type: "application/pdf" })] } });
    await waitFor(() => expect(screen.getByTestId("retro-counterparty-form").textContent).toContain("对账单.pdf"));
    fireEvent.click(screen.getByTestId("retro-cp-submit"));
    await waitFor(() => expect(writes.some((w) => w.url.endsWith(`${BASE}/scra_9/counterparty-settlements`))).toBe(true));
    const body = writes.find((w) => w.url.endsWith("/counterparty-settlements"))?.body ?? {};
    expect(body).toMatchObject({ already_at_rate: true, refunded_cent: 0, paid_cent: 0, settled_on: "2026-11-25", evidence_attachment_ids: ["att_cp"] });
  });

  // E1C-R5（追-66「单据、渠道也写看得懂的名字」；追-97 以分账单为准）：第三方平台佣金一例。
  it("第三方平台佣金：明细写单据中文名与平台名、佣金原→新、多退，页脚写以分账单为准，不露英文码与编号", async () => {
    stubFetch(route(retroApp({
      config_type: "channel_fee", config_id: "sb_default_meituan_v2", fee_label: "第三方平台佣金", version_label: "美团 8%（全平台默认）",
      items: [retroItem({ document_type: "ticket_order", document_id: "tor_1", document_label: "TO20261103001 · 美团", original_label: "美团 6.4%",
        original_amount_cent: 9360, retro_amount_cent: 9200, impact_cent: -160, original_fee_cent: 640, retro_fee_cent: 800, destination: "随执行当月分账单" })],
    })));
    renderRetroPanel({ focus: "scra_9" });
    await waitFor(() => expect(screen.queryByTestId("retro-item-scra_9-tor_1")).not.toBeNull());
    const row = screen.getByTestId("retro-item-scra_9-tor_1").textContent ?? "";
    expect(row).toContain("第三方平台订单 TO20261103001 · 美团");
    expect(row).toContain("佣金 6.40→8.00");
    expect(row).toContain("多退 ¥1.60");
    expect(screen.getByTestId("retro-split-bill-note").textContent).toContain("以分账单为准");
    expect(document.body.textContent).not.toMatch(/ticket_order|meituan|sb_default_/);
  });

  // 收尾复核 F11（E1-R21 一「状态 pending_review、pending_execute、approved、executed（且还差的没被关掉）可登」；
  // E1-R21 二「最高权限本人的（pending_execute）登记后由他自己点执行」）：待执行的支付通路费也出登记表。
  it("最高权限本人提交、待执行的支付通路费：出登记表，登记后再点执行才发 execute", async () => {
    const writes = stubFetch(route(channelFeeApp({ status: "pending_execute", submitted_by: MASTER })));
    renderRetroPanel({ focus: "scra_9", userId: MASTER, isMaster: true });
    await waitFor(() => expect(screen.queryByTestId("retro-counterparty-form")).not.toBeNull());
    await registerAtRate();
    await waitFor(() => expect(writes.some((w) => w.url.endsWith(`${BASE}/scra_9/counterparty-settlements`))).toBe(true));
    expect(writes.some((w) => w.url.endsWith("/execute"))).toBe(false);
    await waitFor(() => expect(screen.getByTestId("retro-execute")).not.toBeDisabled());
    fireEvent.click(screen.getByTestId("retro-execute"));
    await waitFor(() => expect(writes.some((w) => w.url.endsWith(`${BASE}/scra_9/execute`))).toBe(true));
  });

  // 收尾复核 F13（追-20 所选「提交提示、批准拦」；E1-R3「只作提示（响应 hints 中文数组），不拦」；E1-R21 二「某道闸没过则登记保留、申请仍 approved、
  // 响应 hints 写原因」）：GET 详情的 hints 恒为空，提示取写请求的响应。
  it("提交后详情显示响应里的提示（随后 GET 详情不带提示）", async () => {
    const hint = "蓝调 2026年11月8日 的数据还没标最终，批准时会被拦。";
    stubFetch((url, method) => {
      if (url.includes("/evidence/attachments/upload")) return ok({ id: "att_1" });
      if (method === "POST" && url.endsWith(BASE)) return ok(retroApp({ id: "scra_new", hints: [hint] }));
      if (method === "GET" && url.endsWith(`${BASE}/scra_new`)) return ok(retroApp({ id: "scra_new" }));
      if (method === "GET" && url.endsWith(BASE)) return ok({ versions: [VERSION], applications: [] });
      return null;
    });
    renderRetroPanel();
    await waitFor(() => expect(screen.queryByTestId("retro-config-type")).not.toBeNull());
    fireEvent.change(screen.getByTestId("retro-config-type"), { target: { value: "commission_rate" } });
    await waitFor(() => expect(screen.getByTestId("retro-version").textContent).toContain("天台酒吧"));
    fireEvent.change(screen.getByTestId("retro-version"), { target: { value: "bcrc_d_v2" } });
    fireEvent.change(screen.getByTestId("retro-from"), { target: { value: "2026-11-01" } });
    fireEvent.change(screen.getByTestId("retro-reason-category"), { target: { value: "late_contract" } });
    fireEvent.change(screen.getByTestId("retro-reason"), { target: { value: "合同 15 日才签" } });
    fireEvent.change(screen.getByTestId("retro-evidence"), { target: { files: [new File(["合同"], "合同.pdf", { type: "application/pdf" })] } });
    await waitFor(() => expect(screen.getByTestId("retro-evidence-list").textContent).toContain("合同.pdf"));
    fireEvent.click(screen.getByTestId("retro-submit"));
    await waitFor(() => expect(screen.queryByTestId("retro-summary-scra_new")).not.toBeNull());
    await waitFor(() => expect(screen.getByTestId("retro-summary-scra_new").textContent).toContain(hint));
  });

  // 第 890 条（规矩 103）：提成率正常调整只往后生效，追溯只用来更正录错；别的费种不出这句。
  it("费种选卡座提成时提示只有录错了才在这里更正", async () => {
    stubFetch((url, method) => (method === "GET" && url.endsWith(BASE) ? ok({ versions: [VERSION], applications: [] }) : null));
    renderRetroPanel();
    await waitFor(() => expect(screen.queryByTestId("retro-config-type")).not.toBeNull());
    const hint = "提成率正常调整只往后生效；只有录错了才能在这里更正。";
    fireEvent.change(screen.getByTestId("retro-config-type"), { target: { value: "commission_rate" } });
    expect(screen.getByTestId("retro-form").textContent).toContain(hint);
    fireEvent.change(screen.getByTestId("retro-config-type"), { target: { value: "channel_fee" } });
    expect(screen.getByTestId("retro-form").textContent).not.toContain(hint);
  });

  it("改后再交后显示响应里的提示", async () => {
    const hint = "蓝调 2026年11月8日 的数据还没标最终，批准时会被拦。";
    const detail = retroApp({ status: "returned" });
    stubFetch((url, method) => (method === "POST" && url.endsWith("/resubmit") ? ok({ ...detail, hints: [hint] }) : route(detail)(url, method)));
    renderRetroPanel({ focus: "scra_9", userId: "usr_cfg" });
    await waitFor(() => expect(screen.queryByTestId("retro-resubmit")).not.toBeNull());
    fireEvent.click(screen.getByTestId("retro-resubmit"));
    await waitFor(() => expect(screen.queryByTestId("retro-resubmit-form")).not.toBeNull());
    fireEvent.click(within(screen.getByTestId("retro-resubmit-form")).getByTestId("retro-submit"));
    await waitFor(() => expect(screen.queryByTestId("retro-resubmit-form")).toBeNull());
    await waitFor(() => expect(screen.getByTestId("retro-summary-scra_9").textContent).toContain(hint));
  });

  it("登记对方结清时执行闸没过：登记保留，页面显示响应里的原因", async () => {
    const hint = "追溯补退的付账日规则还没配，登记已保留，配好后再点执行。";
    const detail = channelFeeApp({ status: "approved" });
    stubFetch((url, method) => (method === "POST" && url.endsWith("/counterparty-settlements") ? ok({ ...detail, hints: [hint] }) : route(detail)(url, method)));
    renderRetroPanel({ focus: "scra_9" });
    await waitFor(() => expect(screen.queryByTestId("retro-counterparty-form")).not.toBeNull());
    await registerAtRate();
    await waitFor(() => expect(screen.getByTestId("retro-summary-scra_9").textContent).toContain(hint));
  });

  // 收尾复核 F14（2026-12-02 E1-Q3 所选「最多按系统算的分：这份最多分系统数，多出来的留在收款公司」；E1-R21 三「对『executed 且有未分登记』的申请
  // 即触发补分」）：登记多于系统数、已分足时不出「执行」。
  // 第十八批 GF 段第 1113 条（BSM:749「……由收款的一方承担，计入其成本」；RF-Q3「游乐公司等自收那部分不等登记」）：门票以外的收款各自担手续费，不等对方结清。
  it("支付通路费只列了门票以外的收款：写单据中文名与通路费原→新，差额归各收款方自己、不产生补退，不出对方结清", async () => {
    stubFetch(route(retroApp({
      config_type: "channel_fee", fee_label: "支付通路费", version_label: "微信 0.38%", status: "executed", executed_at: "2026-11-20T08:00:00Z",
      parties: [{ bucket: "self", party_type: "merchant", party_id: "bar_9", party_name: "天台酒吧", money_kind: "receipt_fee", pay_cent: 220, collect_cent: 0,
        has_open_dispute: false }],
      items: [retroItem({ document_type: "route_fee_receipt", document_id: "settle_1", document_label: "天台酒吧 · 酒吧账单 · B001 · 微信付 1,000.00 元",
        original_label: "0.60%（第 1 版）", original_amount_cent: 99400, retro_amount_cent: 99620, impact_cent: 220, original_fee_cent: 600, retro_fee_cent: 380,
        self_only: true, destination: "计入 2026 年 11 月费用台账" })],
      by_original: [{ original_label: "0.60%（第 1 版）", item_count: 1, pay_cent: 220, collect_cent: 0 }],
      daily_closes: [{ daily_close_id: "dc_1", scope_type: "bar", scope_id: "bar_9", scope_name: "天台酒吧", business_date: "2026-08-15", doc_count: 1,
        pay_cent: 220, collect_cent: 0, text: "" }],
    })));
    renderRetroPanel({ focus: "scra_9" });
    await waitFor(() => expect(screen.queryByTestId("retro-item-scra_9-settle_1")).not.toBeNull());
    const row = screen.getByTestId("retro-item-scra_9-settle_1").textContent ?? "";
    expect(row).toContain("门票以外的收款 天台酒吧 · 酒吧账单 · B001");
    expect(row).toContain("通路费 6.00→3.80");
    expect(row).toContain("自收，不产生补退");
    const self = screen.getByTestId("retro-parties-self").textContent ?? "";
    expect(self).toContain("归各收款方自己的，不产生补退");
    expect(self).toContain("门票以外收款的手续费");
    // 自收的不产生补退：按影响正负分列的两张小表写「少补」「多退」，不写成要付出去的「补」
    expect(screen.getByTestId("retro-by-original").querySelector("thead")?.textContent).toBe("原来按笔数少补多退");
    expect(screen.getByTestId("retro-daily-closes").querySelector("thead")?.textContent).toBe("受影响的日结营业日笔数少补多退");
    expect(screen.queryByTestId("retro-counterparty")).toBeNull();
    expect(screen.queryByTestId("retro-split-bill-note")).toBeNull();
  });

  it("登记多于系统数、已分足：不显示执行；登记了还没分的才显示", async () => {
    const cp = (registered: number, allocated: number) => ({
      directions: [{ direction: "refund", direction_label: "对方退回", system_cent: 660000, registered_cent: registered, allocated_cent: allocated,
        remaining_cent: 660000 - allocated, over_cent: Math.max(0, registered - 660000), closed: false, text: "—" }],
      settlements: [],
    });
    stubFetch(route(channelFeeApp({ status: "executed", counterparty: cp(700000, 660000) })));
    renderRetroPanel({ focus: "scra_9" });
    await waitFor(() => expect(screen.queryByTestId("retro-counterparty")).not.toBeNull());
    expect(screen.queryByTestId("retro-execute")).toBeNull();
    cleanup();
    stubFetch(route(channelFeeApp({ status: "executed", counterparty: cp(650000, 600000) })));
    renderRetroPanel({ focus: "scra_9" });
    await waitFor(() => expect(screen.queryByTestId("retro-execute")).not.toBeNull());
  });

  // 收尾复核 F15（E1-R6「items：分页（page、size，默认 50），只列影响≠0 的」；E1-R17 详情逐笔表）：申请页详情逐笔表翻到第 51 笔起。
  it("逐笔表翻页：共 120 笔，点下一页按 page=2 取第 51 笔起", async () => {
    const second = retroApp({ items_total: 120, page: 2, size: 50, items: [retroItem({ document_id: "cm_51", document_label: "天台酒吧 卡座 Z9 的账单" })] });
    stubFetch((url, method) => (method === "GET" && url.includes(`${BASE}/scra_9?page=2`) ? ok(second) : route(retroApp({ items_total: 120, page: 1, size: 50 }))(url, method)));
    renderRetroPanel({ focus: "scra_9" });
    await waitFor(() => expect(screen.queryByTestId("retro-items-pager")).not.toBeNull());
    expect(screen.getByTestId("retro-items-pager-status").textContent).toContain("第 1 / 3 页");
    fireEvent.click(screen.getByTestId("retro-items-pager-next"));
    await waitFor(() => expect(screen.queryByTestId("retro-item-scra_9-cm_51")).not.toBeNull());
  });

  // 收尾复核 F16（E1-R17 详情「……逐笔表（含冲回、自收）、凭证……」；E1-R6 每笔登记「金额或『对方已按此费率结过』、日期、凭证、登记人」）。
  it("详情列出申请凭证与每笔对方结清登记的凭证链接", async () => {
    stubFetch(route(channelFeeApp({
      status: "approved", evidence_attachment_ids: ["att_1", "att_2"],
      counterparty: { directions: [REFUND_DIRECTION], settlements: [{ id: "scrcs_1", already_at_rate: true, refunded_cent: 0, paid_cent: 0,
        settled_on: "2026-11-25", evidence_attachment_ids: ["att_cp1"], note: null, registered_by_name: "财务小张" }] },
    })));
    renderRetroPanel({ focus: "scra_9" });
    await waitFor(() => expect(screen.queryByTestId("retro-counterparty")).not.toBeNull());
    const hrefs = Array.from(document.querySelectorAll("a")).map((a) => a.getAttribute("href") ?? "");
    for (const att of ["att_1", "att_2", "att_cp1"]) expect(hrefs.some((h) => h.endsWith(`/api/v1/evidence/attachments/${att}/file`))).toBe(true);
  });
});
