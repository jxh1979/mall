// 文件版本：V0.09
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { SettlementInvoicePage } from "./SettlementInvoicePage";
import { AdminApi } from "../client/adminClient";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState } from "../types";

// 开票清单（ADM-STL-002）组件测试：按开票主体分组的汇总/明细、税率税额显示、
// 已超开告警（退款后先红冲再重开）、内部单据在规则表里标「不开票」。
const SUMMARY = {
  subjects: [
    { subjectEntityId: "be_plat", subjectName: "娱乐平台公司", itemCount: 1, amountCent: 10000, vatAmountCent: 566, culturalFeeCent: 300 },
    { subjectEntityId: null, subjectName: null, itemCount: 1, amountCent: 17777, vatAmountCent: 1006, culturalFeeCent: 0 },
  ],
  overIssued: [
    { billId: "sb_1", incomeType: "ticket", settlementItemId: null, subjectName: "娱乐平台公司", dueAmountCent: 4000, openAmountCent: 10000, overIssuedCent: 6000,
      retroNote: "结算单退款后金额下调所致", redReversalRequired: true },
  ],
};

// 第十八批 DN 段第 694 条 694-R3：开票规则改由 GET /api/v1/settlement/invoice-rules 按往来来源给出（今天生效的版本＋全部版本），汇总不再带规则。
const inForce = (sourceKey: string, incomeType: string, invoiceItemName: string, taxCategory: string, evidenceRequired: string) => ({
  id: `isr_src_${sourceKey}`, sourceKey, incomeType, invoiceItemName, taxCategory, evidenceRequired, invoiceable: true, effectiveFrom: null,
  reviewStatus: "approved", reason: null, reviewId: null,
});
const RULES = {
  sources: [
    { sourceKey: "ticket_service_fee", sourceLabel: "门票综合服务费", subjectSource: "按收入流业态归因解析（门票综合服务费归属主体）", fixedIncomeType: null,
      inForce: inForce("ticket_service_fee", "ticket", "综合体验服务费", "综合体验/娱乐平台服务", "购票页截图、用户协议、对账单") },
    { sourceKey: "points_issuance", sourceLabel: "积分发行费", subjectSource: "积分月账单收款方（购方为合同销售方）", fixedIncomeType: null,
      inForce: inForce("points_issuance", "points_issuance", "积分发行费", "积分发行费", "") },
    { sourceKey: "pass_format_share:retail", sourceLabel: "组合通票零售份额", subjectSource: "组合通票零售份额的归属主体（购方为娱乐平台公司）",
      fixedIncomeType: "retail", inForce: inForce("pass_format_share:retail", "retail", "零售商品", "零售", "对账单") },
    { sourceKey: "dispatch_commission_transfer", sourceLabel: "派驻、营销提成拨付", subjectSource: "人员所属主体（购方为拨付酒吧）", fixedIncomeType: null,
      inForce: inForce("dispatch_commission_transfer", "staff_remuneration", "人员报酬拨付", "人员报酬拨付", "对账单") },
    { sourceKey: "amusement_domain_settlement", sourceLabel: "游乐域内结算", subjectSource: "提供游乐的商户收款主体", fixedIncomeType: null, inForce: null },
  ],
  versions: [
    { id: "isr_v_pending", sourceKey: "ticket_service_fee", incomeType: "ticket", invoiceItemName: "综合体验服务费（新）", taxCategory: "综合体验/娱乐平台服务",
      evidenceRequired: "对账单", invoiceable: true, effectiveFrom: "2027-01-01", reviewStatus: "pending_review", reason: "按新财税口径调整", reviewId: "svr_1" },
  ],
};

const ITEMS = {
  items: [
    {
      id: "sii_1", billId: "sb_1", settlementItemId: null, projectId: "p1",
      periodStart: "2026-05-01", periodEnd: "2026-05-31", incomeType: "ticket",
      subjectEntityId: "be_plat", subjectName: "娱乐平台公司", invoiceItemName: "综合体验服务费",
      taxCategory: "综合体验/娱乐平台服务", evidenceRequired: "购票页截图、用户协议、对账单",
      amountCent: 10000, vatRateBps: 600, vatAmountCent: 566,
      culturalFeeApplicable: true, culturalFeeRateBps: 300, culturalFeeCent: 300,
      status: "issued", invoiceNo: "INV-0001", remark: null,
    },
    {
      id: "sii_2", billId: "sb_1", settlementItemId: "si_b", projectId: "p1",
      periodStart: "2026-05-01", periodEnd: "2026-05-31", incomeType: "spv_service",
      subjectEntityId: null, subjectName: null, invoiceItemName: "运营服务费",
      taxCategory: "运营服务", evidenceRequired: "服务协议、对账单、服务成果确认单",
      amountCent: 17777, vatRateBps: 600, vatAmountCent: 1006,
      culturalFeeApplicable: false, culturalFeeRateBps: 0, culturalFeeCent: 0,
      status: "pending", invoiceNo: null, remark: null,
    },
    {
      // FS-022-R1：积分发行费月账单行——开票主体＝收款方（全国积分结算中心），购方＝合同销售方。
      id: "sii_pts_1", billId: null, pointsBillId: "tpmb_1", settlementItemId: null, projectId: "p1",
      periodStart: "2026-05-01", periodEnd: "2026-05-31", incomeType: "points_issuance",
      subjectEntityId: "be_center", subjectName: "全国积分结算中心", invoiceItemName: "积分发行费",
      taxCategory: "积分发行费", evidenceRequired: "",
      amountCent: 6000, vatRateBps: 0, vatAmountCent: 0,
      culturalFeeApplicable: false, culturalFeeRateBps: 0, culturalFeeCent: 0,
      status: "pending", invoiceNo: null, remark: null, buyerEntityId: "be_seller", buyerName: "北辰酒吧经营公司",
    },
    {
      // 第十八批 AZ 段 290-R1：组合通票零售业态份额行——开票主体＝城市项目公司，购方＝娱乐平台公司。
      id: "sii_retail_1", billId: "sb_1", settlementItemId: null, projectId: "p1",
      periodStart: "2026-05-01", periodEnd: "2026-05-31", incomeType: "retail",
      subjectEntityId: "be_city", subjectName: "长沙城市项目公司", invoiceItemName: "零售商品",
      taxCategory: "零售", evidenceRequired: "对账单",
      amountCent: 8000, vatRateBps: 0, vatAmountCent: 0,
      culturalFeeApplicable: false, culturalFeeRateBps: 0, culturalFeeCent: 0,
      status: "pending", invoiceNo: null, remark: null, buyerEntityId: "be_plat", buyerName: "娱乐平台公司",
    },
  ],
  page: 1, pageSize: 200, total: 4,
};

function makeApi(summary: unknown = SUMMARY, items: unknown = ITEMS, rules: unknown = RULES): AdminApiClient {
  return {
    get: vi.fn().mockImplementation((path: string) =>
      Promise.resolve(path.includes("/invoice-rules") ? rules : path.includes("/summary") ? summary : items)) as AdminApiClient["get"],
    getPaged: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 10 }),
    post: vi.fn().mockResolvedValue(1),
    put: vi.fn().mockResolvedValue({}),
    patch: vi.fn().mockResolvedValue({}),
    delete: vi.fn().mockResolvedValue({}),
  };
}

const PERMISSIONS: EffectivePermissionsState = {
  status: "ready",
  value: { grants: ["settlement.invoice.view", "settlement.invoice.manage", "finance.entity_tax.manage"], denies: [], wildcard: false },
};

function renderPage(summary: unknown = SUMMARY, items: unknown = ITEMS, rules: unknown = RULES) {
  const props = {
    api: makeApi(summary, items, rules),
    user: { id: "u1", username: "admin" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: PERMISSIONS,
  } as unknown as AdminPageProps;
  render(<SettlementInvoicePage {...props} />);
  return props;
}

describe("开票清单 ADM-STL-002", () => {
  it("按开票主体分组展示金额与税额，归属未配置的不静默丢账", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("settlement-invoice-subject-table")).toBeTruthy());

    const subjectTable = screen.getByTestId("settlement-invoice-subject-table");
    expect(subjectTable.textContent).toContain("娱乐平台公司");
    expect(subjectTable.textContent).toContain("100.00");   // 开票金额（元）
    expect(subjectTable.textContent).toContain("5.66");     // 6% 含税换算税额
    expect(subjectTable.textContent).toContain("3.00");     // 文化事业建设费
    expect(subjectTable.textContent).toContain("归属未配置");
  });

  // 第十八批 DN 段第 695 条 695-R2（PGM:302「涉税金额……不适用本平台统一的金额舍入规则」；BSM:1760「专业财税或开票系统依法形成的结果，作为平台对接、
  // 核对和留痕的依据」「系统计算金额」）：税额、文建费列用 HTML 叫法「系统计算」，注明不是发票税额、以开票平台结果为准，页头不再写「直接开票」。
  it("税额、文建费列叫「系统计算」，注明不是发票税额、以开票平台结果为准，不写「直接开票」", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("settlement-invoice-subject-table").textContent).toContain("系统计算税额(元)"));
    expect(screen.getByTestId("settlement-invoice-subject-table").textContent).toContain("系统计算文建费(元)");
    await waitFor(() => expect(screen.getAllByTestId("settlement-invoice-item-table").length).toBeGreaterThan(0));
    const detail = screen.getAllByTestId("settlement-invoice-item-table").map((t) => t.textContent ?? "").join("");
    expect(detail).toContain("系统计算税额(元)");
    expect(detail).toContain("系统计算文建费(元)");
    expect(screen.getByTestId("settlement-invoice-tax-note").textContent).toContain("不是发票税额，以开票平台结果为准");
    expect(screen.getByTestId("settlement-invoice-page").textContent).not.toContain("直接开票");
  });

  it("明细带税率与凭证要件，文建费不计的显示「不计」", async () => {
    renderPage();
    await waitFor(() => expect(screen.getAllByTestId("settlement-invoice-item-table").length).toBeGreaterThan(0));

    const detail = screen.getAllByTestId("settlement-invoice-item-table")
      .map((t) => t.textContent ?? "").join("");
    expect(detail).toContain("综合体验服务费");
    expect(detail).toContain("6.00%");
    expect(detail).toContain("购票页截图、用户协议、对账单");
    expect(detail).toContain("已开票");
    expect(detail).toContain("运营服务费");
    expect(detail).toContain("不计");
  });

  it("积分发行费行显示收入类型与购方（合同销售方）", async () => {
    renderPage();
    const detail = () => screen.queryAllByTestId("settlement-invoice-item-table").map((t) => t.textContent ?? "").join("");
    await waitFor(() => expect(detail()).toContain("北辰酒吧经营公司"));
    expect(detail()).toContain("积分发行费");
    expect(detail()).not.toContain("points_issuance");
    const rules = screen.getByTestId("settlement-invoice-rule-table");
    expect(rules.textContent).toContain("积分月账单收款方");
  });

  it("组合通票零售业态份额行的收入类型显示「零售」", async () => {
    renderPage();
    await waitFor(() => expect(screen.queryAllByText("零售").length).toBeGreaterThan(0));
    const detail = screen.getAllByTestId("settlement-invoice-item-table").map((t) => t.textContent ?? "").join("");
    expect(detail).toContain("零售商品");
    expect(detail).not.toContain("retail");
  });

  it("已超开时提示先红冲再重开", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("settlement-invoice-over-issued")).toBeTruthy());
    const alert = screen.getByTestId("settlement-invoice-over-issued");
    // 第十八批 DN 段第 533 条 533-R1（BSM:1750「退款后先红冲再重开」；JDN2-10）：已开票的超过应开额，逐行写「需先红冲再重开」。
    expect(alert.textContent).toContain("超出 60.00 元（结算单退款后金额下调所致），需先红冲再重开。");
    expect(alert.textContent).toContain("应开 40.00 元");
    expect(alert.textContent).toContain("已开 100.00 元");
  });

  // 第十八批 DN 段第 533 条 533-R1（JDN2-10「没开出的行，提示应写作废后重出」；状态机只有已开票能红冲）：超开部分都还没开出时写作废后重出、不写先红冲。
  it("超开部分还没开出时提示作废后重出、不写先红冲", async () => {
    renderPage({ ...SUMMARY, overIssued: [
      { billId: null, incomeType: "spv_service", settlementItemId: null, subjectName: "出品酒吧", dueAmountCent: 700, openAmountCent: 1000,
        overIssuedCent: 300, retroNote: "2026 年 7 月撤销追收 3.00 元，对应 2026 年 6 月", redReversalRequired: false },
    ] });
    await waitFor(() => expect(screen.getByTestId("settlement-invoice-over-issued").textContent)
      .toContain("超出 3.00 元（2026 年 7 月撤销追收 3.00 元，对应 2026 年 6 月），需作废未开出的行后重出。"));
    expect(screen.getByTestId("settlement-invoice-over-issued").textContent).not.toContain("先红冲");
  });

  // 第十八批 DN 段第 533 条 533-R1（JDN2-10）：原因由后端按实际款项写，页面不再一律兜底「结算单退款后金额下调所致」。
  it("没有原因说明的超开行不兜底写结算单退款", async () => {
    renderPage({ ...SUMMARY, overIssued: [
      { billId: null, incomeType: "show", settlementItemId: null, subjectName: "演出传媒公司", dueAmountCent: 0, openAmountCent: 3000,
        overIssuedCent: 3000, retroNote: null, redReversalRequired: true },
    ] });
    await waitFor(() => expect(screen.getByTestId("settlement-invoice-over-issued").textContent).toContain("超出 30.00 元，需先红冲再重开。"));
    expect(screen.getByTestId("settlement-invoice-over-issued").textContent).not.toContain("结算单退款后金额下调所致");
  });

  // 第十八批 EH 段第 705 条 705-R5（BSM:1751「开票金额≤已收−已退−已开」；改-6、JDN2-30）：三类改按已收后，页头写各类都按收到多少开多少。
  it("页头写明各类按收到多少开多少", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("settlement-invoice-page").textContent)
      .toContain("各类都按收到多少开多少，开票金额不超过「已收 − 已退 − 已开」；余款到账后系统自动补一行。"));
    expect(screen.getByTestId("settlement-invoice-page").textContent).not.toContain("暂仍按账面");
  });

  // 705-R5：没付款时人工点生成也是 0 条，空表写明付款后才出行。
  it("还没有开票清单时写明付款后才出行", async () => {
    renderPage({ subjects: [], overIssued: [] }, { items: [], page: 1, pageSize: 200, total: 0 });
    await waitFor(() => expect(screen.getByTestId("settlement-invoice-subject-table").textContent).toContain(
      "该结算月还没有开票清单。往来付款后系统自动出行，还没付款的不出；也可填结算单编号后点「按结算单生成开票清单」。"));
  });

  // 705-R5：人工生成返回 0 条时说明原因，大于 0 时写条数。
  it("人工生成 0 条时提示还没付款或已开满，大于 0 时写条数", async () => {
    const props = renderPage();
    await waitFor(() => expect(screen.queryByTestId("settlement-invoice-generate")).not.toBeNull());
    const post = props.api.post as ReturnType<typeof vi.fn>;
    fireEvent.change(screen.getByTestId("settlement-invoice-bill-input"), { target: { value: "sb_1" } });
    post.mockResolvedValue(0);
    fireEvent.click(screen.getByTestId("settlement-invoice-generate"));
    await waitFor(() => expect(props.setActionResult).toHaveBeenLastCalledWith(
      { ok: true, message: "没有新的开票项：往来还没付款、已按已付开满，或收付双方是同一主体、规则定为不对外开票" }));
    await waitFor(() => expect((screen.getByTestId("settlement-invoice-generate") as HTMLButtonElement).disabled).toBe(false));
    post.mockResolvedValue(3);
    fireEvent.click(screen.getByTestId("settlement-invoice-generate"));
    await waitFor(() => expect(props.setActionResult).toHaveBeenLastCalledWith(
      { ok: true, message: "已生成 3 条开票项（已开满的不重复生成）" }));
  });

  // 第十八批 DH 段第 395 条 E1-R13（追-63）：已开票又要退的追溯应退列已超开，原因写执行月、应退额与对应原月单。
  it("追溯应退的已超开行写明执行月、应退额与对应原月单", async () => {
    renderPage({ ...SUMMARY, overIssued: [
      { billId: "sb_5", incomeType: "spv_service", settlementItemId: "si_a", subjectName: "追溯酒吧", dueAmountCent: 705000, openAmountCent: 850000,
        overIssuedCent: 145000, retroNote: "2026 年 6 月追溯应退 1,450.00 元，对应 2026 年 5 月单" },
    ] });
    await waitFor(() => expect(screen.getByTestId("settlement-invoice-over-issued").textContent)
      .toContain("超出 1450.00 元（2026 年 6 月追溯应退 1,450.00 元，对应 2026 年 5 月单）"));
    expect(screen.getByTestId("settlement-invoice-over-issued").textContent).not.toContain("结算单退款后金额下调所致");
  });

  // 18AZ 收尾复核（控制席补充 b）：同月两条传媒演出结算行超开（结算单号为空、收入类型同为 show），每行 key 唯一，两行都显示、不报重复 key。
  it("同月两条演出结算行超开时都显示、不报重复 key", async () => {
    const errors = vi.spyOn(console, "error").mockImplementation(() => undefined);
    renderPage({ ...SUMMARY, overIssued: [
      { billId: null, incomeType: "show", settlementItemId: null, subjectName: "演出传媒公司", dueAmountCent: 0, openAmountCent: 3000, overIssuedCent: 3000 },
      { billId: null, incomeType: "show", settlementItemId: null, subjectName: "演出传媒公司", dueAmountCent: 0, openAmountCent: 50000, overIssuedCent: 50000 },
    ] });
    await waitFor(() => expect(screen.getByTestId("settlement-invoice-over-issued").querySelectorAll("li").length).toBe(2));
    expect(errors.mock.calls.flat().join(" ")).not.toContain("same key");
    errors.mockRestore();
  });

  // 第十八批 DN 段 694-R3：规则表按往来来源列今天生效的版本，版本表列审批中的版本（原「营销成本标不开票」改写）。
  it("规则表按来源列今天生效的版本，版本表列审批中的版本", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("settlement-invoice-rule-table").textContent).toContain("综合体验服务费"));
    const rules = screen.getByTestId("settlement-invoice-rule-table");
    expect(rules.textContent).toContain("门票综合服务费");
    expect(rules.textContent).toContain("对外开票");
    expect(rules.textContent).toContain("初值（自始有效）");
    expect(rules.textContent).not.toContain("营销成本");
    const pending = screen.getByTestId("settlement-invoice-rule-version-isr_v_pending");
    expect(pending.textContent).toContain("财务、税务、法务审核与最高确认中");
    expect(pending.textContent).toContain("2027-01-01");
  });

  // 第十八批 DN 段 694-R3：固定说明改写为按来源月末生效规则取、未配置照样出行（原「固定说明只写营销成本一类」改写）。
  it("固定说明写按来源月末生效的规则取、没有规则的照样出行", async () => {
    renderPage();
    await waitFor(() => expect(document.body.textContent).toContain("按该行来源在所属月末生效的开票规则取"));
    expect(document.body.textContent).toContain("没有规则的来源照样出行、标「开票项目未配置」");
    expect(document.body.textContent).toContain("税率与舍入方式取自「税费申报登记」页「税率配置」页签里生效的税率版本");
    expect(document.body.textContent).not.toContain("结算配置中心的税务配置");
    expect(document.body.textContent).not.toContain("通票赠送权益兑付是娱乐平台公司与提供商户之间的内部成本转付");
    expect(document.body.textContent).not.toContain("会员积分／门票折扣券是营销成本");
  });

  // 第十八批 DN 段 694-R3 ①（BSM:1803）：没有开票规则的来源在规则表标「开票项目未配置」。
  it("没有开票规则的来源标「开票项目未配置」", async () => {
    renderPage();
    await waitFor(() => expect(screen.queryByTestId("settlement-invoice-rule-unconfigured-amusement_domain_settlement")).not.toBeNull());
    expect(screen.getByTestId("settlement-invoice-rule-unconfigured-amusement_domain_settlement").textContent).toBe("开票项目未配置");
    expect(document.body.textContent).not.toContain("会员积分／门票折扣券是营销成本");
  });

  // 第十八批 DN 段 694-R3 ④（控制席判定第 1 点：未配置行照样能登记开票中、已开票，按钮不变灰）。
  it("清单里没有规则的行标「开票项目未配置」，收入类型、税率、税额、文建费为「—」，仍可登记已开票", async () => {
    const items = { items: [
      { id: "sii_uncfg", billId: "sb_9", settlementItemId: null, projectId: "p1", periodStart: "2026-06-01", periodEnd: "2026-06-30",
        incomeType: null, subjectEntityId: "be_plat", subjectName: "娱乐平台公司", invoiceItemName: null, taxCategory: null, evidenceRequired: null,
        amountCent: 12000, vatRateBps: 0, vatAmountCent: 0, culturalFeeApplicable: false, culturalFeeRateBps: 0, culturalFeeCent: 0,
        status: "pending", invoiceNo: null, remark: null },
    ], page: 1, pageSize: 200, total: 1 };
    renderPage(SUMMARY, items);
    await waitFor(() => expect(screen.queryByTestId("settlement-invoice-item-unconfigured-sii_uncfg")).not.toBeNull());
    const row = screen.getByTestId("settlement-invoice-item-unconfigured-sii_uncfg").closest("tr") as HTMLTableRowElement;
    const cells = Array.from(row.querySelectorAll("td")).map((cell) => cell.textContent);
    expect(cells[1]).toBe("开票项目未配置");
    expect([cells[2], cells[5], cells[6], cells[7]]).toEqual(["—", "—", "—", "—"]);
    const issue = Array.from(row.querySelectorAll("button")).find((button) => button.textContent?.includes("登记已开票"));
    expect(issue?.disabled).toBe(false);
  });

  // 18AZ 收尾复核（控制席补充 c；SettlementInvoiceService.generateForBill 第 ③ 步：开票主体＝该业态份额归属主体，购方＝娱乐平台公司）：
  // 收入流为空的零售规则不再显示「按该笔分账的商户收款主体」。
  it("零售规则的开票主体来源显示组合通票业态份额的归属主体", async () => {
    renderPage(SUMMARY, ITEMS, { sources: RULES.sources.filter((source) => source.sourceKey === "pass_format_share:retail"), versions: [] });
    await waitFor(() => expect(screen.getByTestId("settlement-invoice-rule-table").textContent).toContain("组合通票零售份额的归属主体"));
    expect(screen.getByTestId("settlement-invoice-rule-table").textContent).not.toContain("按该笔分账的商户收款主体");
  });

  // 第十八批 BU 段 374-R7（PGM:287「界面全中文」；BSM:522「可追溯到来源单据」；BSM:1803「平台内部各主体之间的往来需要开具发票」）：台账来源月度组行
  // 显示来源中文名与新增收入类型中文名（同主体同购方同月的提成拨付与报酬拨付靠「来源」分辨），规则表写清人员报酬拨付的开票主体与购方。
  it("台账来源的开票行显示来源与中文收入类型", async () => {
    const line = { billId: null, settlementItemId: null, projectId: "p1", periodStart: "2026-06-01", periodEnd: "2026-06-30",
      evidenceRequired: "对账单", vatRateBps: 0, vatAmountCent: 0, culturalFeeApplicable: false, culturalFeeRateBps: 0, culturalFeeCent: 0,
      status: "pending", invoiceNo: null, remark: null };
    const items = { items: [
      { ...line, id: "sii_lg_1", incomeType: "staff_remuneration", subjectEntityId: "be_staff", subjectName: "派驻人员所属公司",
        invoiceItemName: "派驻提成开票项目", taxCategory: "人员报酬拨付", amountCent: 42000, buyerEntityId: "be_bar", buyerName: "北辰酒吧经营公司",
        ledgerSource: "dispatch_commission_transfer" },
      { ...line, id: "sii_lg_2", incomeType: "goods", subjectEntityId: "be_supply", subjectName: "中央供货公司",
        invoiceItemName: "要货开票项目", taxCategory: "供货货款", amountCent: 16000, buyerEntityId: "be_store", buyerName: "要货门店经营公司",
        ledgerSource: "inventory_transfer" },
    ], page: 1, pageSize: 200, total: 2 };
    renderPage(SUMMARY, items);
    const detail = () => screen.queryAllByTestId("settlement-invoice-item-table").map((t) => t.textContent ?? "").join("");
    await waitFor(() => expect(detail()).toContain("派驻提成月结拨付"));
    await waitFor(() => expect(screen.getByTestId("settlement-invoice-rule-table").textContent).toContain("人员所属主体（购方为拨付酒吧）"));
    expect(detail()).toContain("人员报酬拨付");
    expect(detail()).toContain("门店要货货款");
    expect(detail()).toContain("供货货款");
    expect(detail()).not.toMatch(/staff_remuneration|dispatch_commission_transfer|inventory_transfer|goods/);
    expect(screen.getByTestId("settlement-invoice-rule-table").textContent).toContain("人员所属主体（购方为拨付酒吧）");
  });

  // 第十八批 CD 段第 402 条 402-R3（PGM:287「界面全中文」；BSM:1201「商户之间也可借调货物」）：商户之间借调买断货款与借用物赔偿行的来源显示中文名。
  it("商户借调货款与赔偿行显示中文来源", async () => {
    const items = { items: [
      { id: "sii_lg_lnd", billId: null, settlementItemId: null, projectId: "p1", periodStart: "2026-06-01", periodEnd: "2026-06-30",
        incomeType: "goods", subjectEntityId: "be_lender", subjectName: "借出酒吧经营公司", invoiceItemName: "借调开票项目",
        taxCategory: "借调税目", evidenceRequired: "对账单", amountCent: 3500, vatRateBps: 0, vatAmountCent: 0,
        culturalFeeApplicable: false, culturalFeeRateBps: 0, culturalFeeCent: 0, status: "pending", invoiceNo: null, remark: null,
        buyerEntityId: "be_borrower", buyerName: "借入酒吧经营公司", ledgerSource: "inventory_lending" },
    ], page: 1, pageSize: 200, total: 1 };
    renderPage(SUMMARY, items);
    const detail = () => screen.queryAllByTestId("settlement-invoice-item-table").map((t) => t.textContent ?? "").join("");
    await waitFor(() => expect(detail()).toContain("供货货款"));
    expect(detail()).toContain("商户借调货款与赔偿");
    expect(detail()).not.toMatch(/inventory_lending/);
  });

  // 第十八批 DN 段第 696 条 696-R1 与控制席判定第 2 点（PGM:302「平台必须原样保存依法形成的涉税结果」；JDN2-27）：登记已开票时发票号、
  // 实际开票金额、实际税额都必填，按元填、按分提交；缺一项不提交。
  it("登记已开票要填发票号、实际开票金额与实际税额，缺一项不提交", async () => {
    const props = renderPage();
    await waitFor(() => expect(screen.queryByTestId("settlement-invoice-issue-sii_2")).not.toBeNull());
    const prompt = vi.spyOn(window, "prompt").mockReturnValueOnce("FP-9").mockReturnValueOnce("177.77").mockReturnValueOnce("");
    fireEvent.click(screen.getByTestId("settlement-invoice-issue-sii_2"));
    await waitFor(() => expect(props.setGlobalError).toHaveBeenCalledWith(expect.stringContaining("实际税额")));
    expect(props.api.post).not.toHaveBeenCalled();
    prompt.mockReturnValueOnce("FP-9").mockReturnValueOnce("177.77").mockReturnValueOnce("10");
    fireEvent.click(screen.getByTestId("settlement-invoice-issue-sii_2"));
    await waitFor(() => expect(props.api.post).toHaveBeenCalledWith("/api/v1/settlement/invoice-items/sii_2/status",
      { status: "issued", invoiceNo: "FP-9", actualAmountCent: 17777, actualTaxCent: 1000 }));
    prompt.mockRestore();
  });

  // 696-R1 与控制席判定第 3 点（PGM:302「发票金额和红冲金额」；JDN2-35 红字票为负数）：红冲要填红字发票号、红冲金额、红冲税额（负数）与理由。
  it("红冲要填红字发票号、红冲金额与税额（负数）和理由", async () => {
    const props = renderPage();
    await waitFor(() => expect(screen.queryByTestId("settlement-invoice-reverse-sii_1")).not.toBeNull());
    const prompt = vi.spyOn(window, "prompt").mockReturnValueOnce("RED-1").mockReturnValueOnce("100").mockReturnValueOnce("-5.66");
    fireEvent.click(screen.getByTestId("settlement-invoice-reverse-sii_1"));
    await waitFor(() => expect(props.setGlobalError).toHaveBeenCalledWith(expect.stringContaining("红冲金额")));
    expect(props.api.post).not.toHaveBeenCalled();
    prompt.mockReturnValueOnce("RED-1").mockReturnValueOnce("-100").mockReturnValueOnce("-5.66").mockReturnValueOnce("客人退款");
    fireEvent.click(screen.getByTestId("settlement-invoice-reverse-sii_1"));
    await waitFor(() => expect(props.api.post).toHaveBeenCalledWith("/api/v1/settlement/invoice-items/sii_1/status",
      { status: "reversed", remark: "客人退款", redInvoiceNo: "RED-1", reversedAmountCent: -10000, reversedTaxCent: -566 }));
    prompt.mockRestore();
  });

  // 696-R1（PGM:302；BSM:1760「系统计算金额」）：已开票行显示实际开票金额、税额与系统计算数之差（只显示），已红冲行显示红字发票。
  it("已开票行显示实际开票金额、税额与差异，已红冲行显示红字发票", async () => {
    const issued = { ...ITEMS.items[0], actualAmountCent: 10000, actualTaxCent: 600, amountDifferenceCent: 0, taxDifferenceCent: 34 };
    const reversed = { ...ITEMS.items[0], id: "sii_r", status: "reversed", actualAmountCent: 10000, actualTaxCent: 566, amountDifferenceCent: 0,
      taxDifferenceCent: 0, redInvoiceNo: "RED-0001", reversedAmountCent: -10000, reversedTaxCent: -566 };
    renderPage(SUMMARY, { items: [issued, reversed, ITEMS.items[1]], page: 1, pageSize: 200, total: 3 });
    await waitFor(() => expect(screen.queryByTestId("settlement-invoice-actual-sii_1")).not.toBeNull());
    expect(screen.getByTestId("settlement-invoice-actual-sii_1").textContent).toContain("金额 100.00、税额 6.00");
    expect(screen.getByTestId("settlement-invoice-actual-sii_1").textContent).toContain("差异：金额 0.00、税额 0.34");
    expect(screen.getByTestId("settlement-invoice-actual-sii_r").textContent).toContain("无差异");
    expect(screen.getByTestId("settlement-invoice-actual-sii_2").textContent).toBe("—");
    expect(screen.getByTestId("settlement-invoice-red-sii_r").textContent).toBe("RED-0001：金额 -100.00、税额 -5.66");
    expect(screen.getAllByTestId("settlement-invoice-item-table").map((t) => t.textContent ?? "").join("")).toContain("实际开票（元）");
  });

  // 696 控制席判定第 4 点（JDN2-36；规矩 32、53、14）：登记录错的填改后三项与理由提交改正，带出当前登记，待直接上级批准。
  it("已开票行可申请改正登记，带出当前登记、提示待直接上级批准", async () => {
    const issued = { ...ITEMS.items[0], actualAmountCent: 10000, actualTaxCent: 656, amountDifferenceCent: 0, taxDifferenceCent: 90 };
    const props = renderPage(SUMMARY, { items: [issued], page: 1, pageSize: 200, total: 1 });
    (props.api.post as ReturnType<typeof vi.fn>).mockResolvedValue({ status: "pending_approval" });
    await waitFor(() => expect(screen.queryByTestId("settlement-invoice-correct-sii_1")).not.toBeNull());
    const prompt = vi.spyOn(window, "prompt").mockReturnValueOnce("INV-0001").mockReturnValueOnce("100.00").mockReturnValueOnce("5.66")
      .mockReturnValueOnce("税额录错");
    fireEvent.click(screen.getByTestId("settlement-invoice-correct-sii_1"));
    await waitFor(() => expect(props.api.post).toHaveBeenCalledWith("/api/v1/settlement/invoice-items/sii_1/corrections",
      { reason: "税额录错", registration: "issued", invoiceNo: "INV-0001", invoiceAmountCent: 10000, invoiceTaxCent: 566 }));
    expect(prompt.mock.calls.slice(0, 3).map((call) => call[1])).toEqual(["INV-0001", "100.00", "6.56"]);
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalledWith({ ok: true, message: "改正申请已提交，待直接上级批准" }));
    prompt.mockRestore();
  });

  // 第十八批 DN 段 R1 意见 4：已红冲行先选改蓝字票登记还是红字票登记，按所选预填对应三项，请求带 registration。
  it("已红冲行先选改蓝字票登记或红字票登记，按所选预填并带上所选登记", async () => {
    const reversed = { ...ITEMS.items[0], id: "sii_r", status: "reversed", invoiceNo: "INV-0001", actualAmountCent: 10000, actualTaxCent: 656,
      redInvoiceNo: "RED-0001", reversedAmountCent: -10000, reversedTaxCent: -656 };
    const props = renderPage(SUMMARY, { items: [reversed], page: 1, pageSize: 200, total: 1 });
    await waitFor(() => expect(screen.queryByTestId("settlement-invoice-correct-sii_r")).not.toBeNull());
    const prompt = vi.spyOn(window, "prompt").mockReturnValueOnce("蓝字").mockReturnValueOnce("INV-0002").mockReturnValueOnce("100.00")
      .mockReturnValueOnce("5.66").mockReturnValueOnce("发票号录错");
    fireEvent.click(screen.getByTestId("settlement-invoice-correct-sii_r"));
    await waitFor(() => expect(props.api.post).toHaveBeenCalledWith("/api/v1/settlement/invoice-items/sii_r/corrections",
      { reason: "发票号录错", registration: "issued", invoiceNo: "INV-0002", invoiceAmountCent: 10000, invoiceTaxCent: 566 }));
    expect(prompt.mock.calls.slice(1, 4).map((call) => call[1])).toEqual(["INV-0001", "100.00", "6.56"]);
    prompt.mockClear();
    prompt.mockReturnValueOnce("红字").mockReturnValueOnce("RED-0002").mockReturnValueOnce("-100.00").mockReturnValueOnce("-5.66")
      .mockReturnValueOnce("红字票号录错");
    fireEvent.click(screen.getByTestId("settlement-invoice-correct-sii_r"));
    await waitFor(() => expect(props.api.post).toHaveBeenCalledWith("/api/v1/settlement/invoice-items/sii_r/corrections",
      { reason: "红字票号录错", registration: "reversed", invoiceNo: "RED-0002", invoiceAmountCent: -10000, invoiceTaxCent: -566 }));
    expect(prompt.mock.calls.slice(1, 4).map((call) => call[1])).toEqual(["RED-0001", "-100.00", "-6.56"]);
    prompt.mockRestore();
  });

  // 696 控制席判定第 4 点与规矩 48：待批改正的行显示待批、不能再申请，只有申请人本人（或最高权限）能撤回。
  it("待批改正的行显示待批，只有申请人能撤回", async () => {
    const mine = { ...ITEMS.items[0], actualAmountCent: 10000, actualTaxCent: 656, pendingCorrectionBy: "u1" };
    const others = { ...ITEMS.items[0], id: "sii_o", actualAmountCent: 10000, actualTaxCent: 656, pendingCorrectionBy: "u2" };
    const props = renderPage(SUMMARY, { items: [mine, others], page: 1, pageSize: 200, total: 2 });
    await waitFor(() => expect(screen.queryByTestId("settlement-invoice-correction-pending-sii_1")).not.toBeNull());
    expect(screen.queryByTestId("settlement-invoice-correct-sii_1")).toBeNull();
    expect((screen.getByTestId("settlement-invoice-correction-withdraw-sii_o") as HTMLButtonElement).disabled).toBe(true);
    fireEvent.click(screen.getByTestId("settlement-invoice-correction-withdraw-sii_1"));
    await waitFor(() => expect(props.api.post).toHaveBeenCalledWith("/api/v1/settlement/invoice-items/sii_1/corrections/withdraw", {}));
  });
});

// 第十八批 DN 段第 694 条 694-R3 ②③ 与控制席判定第 5 点：开票规则提交与撤回走真实 AdminApi（蛇形键），假响应用文本体。
const writes: { url: string; body: Record<string, unknown> }[] = [];
const WIRE_RULES = {
  sources: [
    { source_key: "parking_credit_cost", source_label: "停车抵免成本", subject_source: "停车收款主体城市项目公司（购方为承担的酒吧或全国积分结算中心）", fixed_income_type: null,
      in_force: { id: "isr_src_parking_credit_cost", source_key: "parking_credit_cost", income_type: "parking", invoice_item_name: "停车服务费",
        tax_category: "停车服务", evidence_required: "对账单", invoiceable: true, effective_from: null, review_status: "approved" } },
    { source_key: "pass_format_share:catering", source_label: "组合通票餐饮份额", subject_source: "组合通票餐饮份额的归属主体（购方为娱乐平台公司）",
      fixed_income_type: "catering", in_force: null },
  ],
  versions: [
    { id: "isr_v_pending", source_key: "parking_credit_cost", income_type: "parking", invoice_item_name: "停车服务费（新）", tax_category: "停车服务",
      evidence_required: "对账单", invoiceable: true, effective_from: "2027-01-01", review_status: "pending_review", reason: "按新财税口径调整",
      review_id: "svr_1", created_by: "u1" },
  ],
};

function envelope(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }),
    { status: 200, headers: { "content-type": "application/json" } });
}

function renderWire(items: unknown[] = [], user = { id: "u1", username: "admin" }) {
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if ((init?.method ?? "GET").toUpperCase() === "POST") {
      writes.push({ url, body: init?.body ? JSON.parse(String(init.body)) : {} });
      return Promise.resolve(envelope({ id: "isr_new", source_key: "parking_credit_cost", review_status: "pending_review" }));
    }
    if (url.includes("/invoice-rules")) return Promise.resolve(envelope(WIRE_RULES));
    if (url.includes("/invoice-items/summary")) return Promise.resolve(envelope({ subjects: [], over_issued: [] }));
    return Promise.resolve(envelope({ items, page: 1, page_size: 200, total: items.length }));
  }));
  const props = {
    api: new AdminApi("test-token"),
    user,
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: PERMISSIONS,
  } as unknown as AdminPageProps;
  render(<SettlementInvoicePage {...props} />);
}

function fillRule() {
  fireEvent.change(screen.getByTestId("settlement-invoice-rule-name"), { target: { value: "停车服务费" } });
  fireEvent.change(screen.getByTestId("settlement-invoice-rule-tax"), { target: { value: "停车服务" } });
  fireEvent.change(screen.getByTestId("settlement-invoice-rule-from"), { target: { value: "2027-01-01" } });
  fireEvent.change(screen.getByTestId("settlement-invoice-rule-reason"), { target: { value: "按新财税口径调整" } });
  fireEvent.change(screen.getByTestId("settlement-invoice-rule-finance_review"), { target: { value: "usr_fin" } });
  fireEvent.change(screen.getByTestId("settlement-invoice-rule-tax_review"), { target: { value: "usr_tax" } });
  fireEvent.change(screen.getByTestId("settlement-invoice-rule-legal_review"), { target: { value: "usr_legal" } });
}

describe("开票规则 ADM-STL-002（694-R3）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    writes.length = 0;
  });

  it("非业态来源提交新版本带来源、收入类型、项目名、税目、是否对外开票、生效起始日、理由与三条线审批人", async () => {
    renderWire();
    await waitFor(() => expect(screen.queryByTestId("settlement-invoice-rule-source")?.querySelectorAll("option").length).toBe(3));
    fireEvent.change(screen.getByTestId("settlement-invoice-rule-source"), { target: { value: "parking_credit_cost" } });
    fireEvent.change(screen.getByTestId("settlement-invoice-rule-income"), { target: { value: "parking" } });
    fillRule();
    fireEvent.click(screen.getByTestId("settlement-invoice-rule-submit"));
    await waitFor(() => expect(writes).toHaveLength(1));
    expect(writes[0]?.url).toContain("/api/v1/settlement/invoice-rules");
    expect(writes[0]?.url).not.toContain("/withdraw");
    expect(writes[0]?.body).toMatchObject({
      source_key: "parking_credit_cost", income_type: "parking", invoice_item_name: "停车服务费", tax_category: "停车服务", invoiceable: true,
      effective_from: "2027-01-01", reason: "按新财税口径调整",
    });
    expect(writes[0]?.body.parallel_lines).toHaveLength(3);
  });

  it("业态份额来源的收入类型置灰、注明不可改，提交不带收入类型", async () => {
    renderWire();
    await waitFor(() => expect(screen.queryByTestId("settlement-invoice-rule-source")?.querySelectorAll("option").length).toBe(3));
    fireEvent.change(screen.getByTestId("settlement-invoice-rule-source"), { target: { value: "pass_format_share:catering" } });
    await waitFor(() => expect((screen.getByTestId("settlement-invoice-rule-income") as HTMLSelectElement).disabled).toBe(true));
    expect((screen.getByTestId("settlement-invoice-rule-income") as HTMLSelectElement).value).toBe("catering");
    expect(screen.getByTestId("settlement-invoice-rule-form").textContent).toContain("按业态归收入类，不可改");
    fillRule();
    fireEvent.click(screen.getByTestId("settlement-invoice-rule-submit"));
    await waitFor(() => expect(writes).toHaveLength(1));
    expect(writes[0]?.body.source_key).toBe("pass_format_share:catering");
    expect("income_type" in (writes[0]?.body ?? {})).toBe(false);
  });

  it("提交人本人可撤回审批中的版本", async () => {
    renderWire();
    await waitFor(() => expect(screen.queryByTestId("settlement-invoice-rule-withdraw-isr_v_pending")).not.toBeNull());
    fireEvent.click(screen.getByTestId("settlement-invoice-rule-withdraw-isr_v_pending"));
    await waitFor(() => expect(writes).toHaveLength(1));
    expect(writes[0]?.url).toContain("/api/v1/settlement/invoice-rules/isr_v_pending/withdraw");
    expect(writes[0]?.body.idempotency_key).toBeTruthy();
  });

  // 第十八批 DN 段 R1 意见 2（规矩 36）：审批中的版本只有提交人本人或最高权限能撤回，别人看到的撤回钮置灰并写明原因。
  it("非提交人看到审批中版本的撤回钮置灰并写明原因", async () => {
    renderWire([], { id: "u2", username: "other" });
    await waitFor(() => expect((screen.queryByTestId("settlement-invoice-rule-withdraw-isr_v_pending") as HTMLButtonElement | null)?.disabled)
      .toBe(true));
    expect(screen.getByTestId("settlement-invoice-rule-withdraw-hint-isr_v_pending").textContent).toBe("只有提交人本人或最高权限能撤回");
    fireEvent.click(screen.getByTestId("settlement-invoice-rule-withdraw-isr_v_pending"));
    expect(writes).toHaveLength(0);
  });

  it("最高权限看到别人提交的审批中版本，撤回钮不置灰", async () => {
    renderWire([], { id: "usr_master_authority", username: "master-authority" });
    await waitFor(() => expect((screen.queryByTestId("settlement-invoice-rule-withdraw-isr_v_pending") as HTMLButtonElement | null)?.disabled)
      .toBe(false));
    expect(screen.queryByTestId("settlement-invoice-rule-withdraw-hint-isr_v_pending")).toBeNull();
  });

  // 第十八批 DS 段第 698 条 698-R2（JDS-14；第 698 条补记「与 0% 税率看不出区别」；规矩 19）：开票主体该收入类型没有已生效税率版本的行，税率、系统计算税额、
  // 系统计算文建费写「税率未配置」，与 0% 和「不计」分开；与实际开票税额的差额也写「税率未配置」，不写「无差异」。
  it("没有已生效税率版本的行，税率、系统计算税额、文建费写「税率未配置」，与 0% 和「不计」分开", async () => {
    const unconfigured = { ...ITEMS.items[0], id: "sii_norate", vatRateBps: null, vatAmountCent: null, culturalFeeApplicable: false,
      culturalFeeRateBps: null, culturalFeeCent: null, actualAmountCent: 10000, actualTaxCent: 566, amountDifferenceCent: 0, taxDifferenceCent: null };
    renderPage(SUMMARY, { ...ITEMS, items: [unconfigured, ITEMS.items[2]], total: 2 });
    await waitFor(() => expect(screen.queryByTestId("settlement-invoice-vat-sii_norate")?.textContent ?? "").toContain("税率未配置"));
    expect(screen.getByTestId("settlement-invoice-vat-amount-sii_norate").textContent).toContain("税率未配置");
    expect(screen.getByTestId("settlement-invoice-cultural-fee-sii_norate").textContent).toContain("税率未配置");
    expect(screen.getByTestId("settlement-invoice-actual-sii_norate").textContent).toContain("税率未配置");
    expect(screen.getByTestId("settlement-invoice-actual-sii_norate").textContent).not.toContain("无差异");
    expect(screen.getByTestId("settlement-invoice-vat-sii_pts_1").textContent).toBe("0.00%");
    expect(screen.getByTestId("settlement-invoice-cultural-fee-sii_pts_1").textContent).toBe("不计");
  });

  // 第十八批 EH 段第 705、709 条 705-R5（PGM:287「界面全中文」）：结算单行的来源列显示来源中文名，没有来源的行仍是「—」。
  it("结算单行的来源列显示来源中文名", async () => {
    const line = { bill_id: "sb_1", project_id: "p1", period_start: "2026-06-01", period_end: "2026-06-30", income_type: "ticket",
      subject_name: "北辰酒吧经营公司", amount_cent: 10000, vat_rate_bps: 0, vat_amount_cent: 0, cultural_fee_applicable: false,
      cultural_fee_rate_bps: 0, cultural_fee_cent: 0, status: "pending" };
    renderWire([{ ...line, id: "sii_excl", invoice_item_name: "单店门票收入", source_key: "exclusive_direct_share:bar",
      source_label: "单店门票与指定店直付（酒吧）" }, { ...line, id: "sii_nosrc", invoice_item_name: "无来源项目" }]);
    const source = (name: string) => screen.queryByText(name)?.closest("tr")?.querySelectorAll("td")[3]?.textContent;
    await waitFor(() => expect(source("单店门票收入")).toBe("单店门票与指定店直付（酒吧）"));
    expect(source("无来源项目")).toBe("—");
  });

  // 第十八批 DN 段第 696 条：登记已开票与申请改正走真实 AdminApi，实际开票金额、税额与改后三项按蛇形键提交、带幂等键。
  it("登记已开票与申请改正按蛇形键提交", async () => {
    const line = { bill_id: "sb_1", project_id: "p1", period_start: "2026-05-01", period_end: "2026-05-31", income_type: "ticket",
      subject_name: "娱乐平台公司", invoice_item_name: "综合体验服务费", amount_cent: 10000, vat_rate_bps: 600, vat_amount_cent: 566,
      cultural_fee_applicable: false, cultural_fee_rate_bps: 0, cultural_fee_cent: 0 };
    renderWire([{ ...line, id: "sii_w", status: "pending", invoice_no: null },
      { ...line, id: "sii_w2", status: "issued", invoice_no: "INV-1", actual_amount_cent: 10000, actual_tax_cent: 656 }]);
    await waitFor(() => expect(screen.queryByTestId("settlement-invoice-issue-sii_w")).not.toBeNull());
    const prompt = vi.spyOn(window, "prompt").mockReturnValueOnce("FP-9").mockReturnValueOnce("100").mockReturnValueOnce("5.66");
    fireEvent.click(screen.getByTestId("settlement-invoice-issue-sii_w"));
    await waitFor(() => expect(writes).toHaveLength(1));
    expect(writes[0]?.url).toContain("/api/v1/settlement/invoice-items/sii_w/status");
    expect(writes[0]?.body).toMatchObject({ status: "issued", invoice_no: "FP-9", actual_amount_cent: 10000, actual_tax_cent: 566 });
    await waitFor(() => expect((screen.getByTestId("settlement-invoice-correct-sii_w2") as HTMLButtonElement).disabled).toBe(false));
    prompt.mockReturnValueOnce("INV-1").mockReturnValueOnce("100").mockReturnValueOnce("5.66").mockReturnValueOnce("税额录错");
    fireEvent.click(screen.getByTestId("settlement-invoice-correct-sii_w2"));
    await waitFor(() => expect(writes).toHaveLength(2));
    expect(writes[1]?.url).toContain("/api/v1/settlement/invoice-items/sii_w2/corrections");
    expect(writes[1]?.body).toMatchObject({ reason: "税额录错", registration: "issued", invoice_no: "INV-1", invoice_amount_cent: 10000,
      invoice_tax_cent: 566 });
    expect(writes[1]?.body.idempotency_key).toBeTruthy();
    prompt.mockRestore();
  });
});
