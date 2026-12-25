// 文件版本：V0.07
import { act, fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import DealerPortalApp from "./DealerPortalApp";
import type { DealerPortalApi } from "./dealerPortalClient";
import { DealerPortalApiError } from "./dealerPortalClient";

/** CG-11d：独立经销商门户——登录后只见本企业；库存外显四态无数量；询价 / 下单 / 付款 / 签收 / 退货调用门户端点；停用即退出。 */
describe("DealerPortalApp 独立经销商 Web 门户", () => {
  const dealer = { id: "dlr_1", dealerName: "华北经销", status: "approved", portalEnabled: true, legalRepresentative: "法人", contactName: "联系人", contactPhone: "139" };
  function makeApi(overrides: Partial<Record<string, unknown>> = {}) {
    let loggedIn = Boolean(overrides.loggedIn);
    const api = {
      onSessionExpired: null,
      login: vi.fn(async () => { loggedIn = true; return { id: "usr_1", username: "dealer_1", accountType: "dealer" }; }),
      logout: vi.fn(async () => undefined),
      get: vi.fn(async (url: string) => {
        if (url === "/api/v1/dealer-portal/me") {
          if (!loggedIn) throw new DealerPortalApiError("需要登录", 401, "UNAUTHENTICATED");
          return overrides.me ?? dealer;
        }
        if (url === "/api/v1/dealer-portal/contracts") return [{ id: "dct_1", contractNo: "DC-1", validFrom: "2026-01-01", validTo: "2026-12-31", creditTerm: false }];
        if (url === "/api/v1/dealer-portal/inquiries") return [
          { id: "dqi_1", dealerContractId: "dct_1", itemId: "item_b", spec: "箱", quantity: 5, status: "quote_approval", quotedPriceCent: 9900 },
          { id: "dqi_2", dealerContractId: "dct_1", itemId: "item_d", spec: "瓶", quantity: 3, status: "quoted", quotedPriceCent: 5550, quoteValidUntil: "2099-12-31" },
          { id: "dqi_3", dealerContractId: "dct_1", itemId: "item_e", spec: "瓶", quantity: 1, status: "pending_quote", quotedPriceCent: null },
        ];
        if (url === "/api/v1/dealer-portal/orders" && overrides.order) return [overrides.order];
        if (url === "/api/v1/dealer-portal/orders") return [{ id: "dord_1", orderNo: "DO-1", status: "shipping", totalAmountCent: 5000, paidAmountCent: 5000 }];
        if (url === "/api/v1/dealer-portal/contracts/dct_1/external-stock") return [{ itemId: "item_a", itemName: "威士忌", spec: "箱", unitPriceCent: 1000, availability: "low" }, { itemId: "item_c", itemName: "红酒", spec: "瓶", unitPriceCent: 500, availability: "expected_restock", expectedRestockDate: "2026-11-01" }];
        if (url === "/api/v1/dealer-portal/orders/dord_1" && overrides.order) return overrides.order;
        if (url === "/api/v1/dealer-portal/orders/dord_1") return { id: "dord_1", orderNo: "DO-1", status: "shipping", totalAmountCent: 5000, paidAmountCent: 5000 };
        if (url.endsWith("/delivery")) return { netReceivableCent: 5000, receivedCent: 5000, pendingRefundCent: 0, moneyStatus: "settled", batches: [{ id: "dord_1", shippedAt: "2026-10-01T00:00:00Z", lines: [{ orderLineId: "line_1", quantity: 5, recordedQuantity: 0, acceptedQuantity: 0 }] }], receipts: [], discrepancies: [] };
        if (url.endsWith("/lines")) return [{ id: "line_1", itemId: "item_a", spec: "箱" }];
        if (url.endsWith("/payments")) return [{ id: "dpay_1", method: "bank_transfer", amountCent: 5000, status: "verified", referenceNo: "TX-1" }];
        if (url.endsWith("/return-sources")) return overrides.sources ?? [];
        if (url.endsWith("/return-financials")) return overrides.financials ?? [];
        if (url.endsWith("/invoices")) return overrides.invoices ?? [];
        if (url.endsWith("/returns")) return overrides.returns ?? [];
        return [];
      }),
      post: vi.fn(async () => ({ id: "dord_new", orderNo: "DO-NEW" })),
      postForm: vi.fn().mockResolvedValue({ id: "portal_actual_proof" }),
    };
    return api as unknown as DealerPortalApi & { get: ReturnType<typeof vi.fn>; post: ReturnType<typeof vi.fn>; login: ReturnType<typeof vi.fn> };
  }

  async function loginAs(api: DealerPortalApi) {
    render(<DealerPortalApp api={api} />);
    await screen.findByTestId("dealer-portal-login");
    fireEvent.change(screen.getByTestId("dealer-login-name"), { target: { value: "dealer_1" } });
    fireEvent.change(screen.getByTestId("dealer-login-password"), { target: { value: "Portal#2026" } });
    fireEvent.click(screen.getByTestId("dealer-login-submit"));
    await screen.findByTestId("dealer-portal-home");
  }

  it("登录后只见本企业；库存外显只有四态中文且不显示数量；状态全中文", async () => {
    const api = makeApi();
    await loginAs(api);
    expect(api.login).toHaveBeenCalledWith("dealer_1", "Portal#2026");
    expect(screen.getByTestId("dealer-portal-status").textContent).toContain("已通过");
    fireEvent.change(screen.getByTestId("contract-select"), { target: { value: "dct_1" } });
    await screen.findByTestId("stock-table");
    expect(screen.getByTestId("stock-availability-item_a").textContent).toBe("紧张");
    expect(screen.getByTestId("stock-availability-item_c").textContent).toBe("预计交期");
    expect(screen.getByTestId("stock-table").textContent).not.toMatch(/\d+\s*(箱|件|瓶)\b|数量/);
    expect(screen.getByTestId("inquiry-status-dqi_1").textContent).toBe("报价审批中");
    expect(screen.getByTestId("order-status-dord_1").textContent).toBe("配送中");
    fireEvent.click(screen.getByTestId("order-select-dord_1"));
    await screen.findByTestId("order-detail");
    const methods = Array.from((screen.getByTestId("pay-method") as HTMLSelectElement).querySelectorAll("option")).map((o) => o.textContent);
    expect(methods).toEqual(["对公转账", "平台线上支付"]);
    expect(screen.getByTestId("payment-status-dpay_1").textContent).toBe("已核验");
    expect(screen.queryByTestId("cancel-form")).toBeNull();
  });

  // 第 902 条：登录还在时刷新页面，合同、询价、订单照样有数据。
  it("刷新页面恢复登录后，合同、询价、订单都重新读出来", async () => {
    render(<DealerPortalApp api={makeApi({ loggedIn: true })} />);
    await waitFor(() => expect(screen.queryByTestId("order-status-dord_1")?.textContent).toBe("配送中"));
    expect(screen.getByTestId("inquiry-status-dqi_1").textContent).toBe("报价审批中");
    expect(within(screen.getByTestId("contract-select")).getAllByRole("option")).toHaveLength(2);
  });

  it("恢复登录后业务数据没读出来，页面说明原因，不装成没有数据", async () => {
    const api = makeApi({ loggedIn: true });
    const read = api.get.getMockImplementation() as (url: string) => Promise<unknown>;
    api.get.mockImplementation(async (url: string) => { if (url.endsWith("/orders")) throw new Error("服务出现异常，请稍后重试"); return read(url); });
    render(<DealerPortalApp api={api} />);
    await waitFor(() => expect(screen.queryByTestId("dealer-portal-error")?.textContent).toBe("服务出现异常，请稍后重试"));
    expect(screen.queryByTestId("dealer-portal-home")).not.toBeNull();
  });

  // 第 1307 条（PGM:302 显示保留到分）：样例字段照后端 DealerInquiryRecord；还没审批通过的报价不给经销商看。
  it("已报价的询价显示报价，未报价、报价审批中显示「—」", async () => {
    await loginAs(makeApi());
    expect(["dqi_2", "dqi_1", "dqi_3"].map((id) => screen.getByTestId(`inquiry-status-${id}`).nextElementSibling?.textContent)).toEqual(["¥55.50", "—", "—"]);
  });

  // 第 1308 条（BSM:1223「已定合同价商品可下单；未定价商品只能询价……报价审批通过后才能订购」）：编号由页面带入，不靠经销商手抄。
  it("询价从库存列表选商品，下单从库存行或已报价询价行带入编号；没报好价的行没有下单按钮", async () => {
    const api = makeApi();
    await loginAs(api);
    const quoted = screen.getByTestId("inquiry-status-dqi_2").closest("tr")!;
    await waitFor(() => expect(within(quoted).queryByRole("button", { name: "按此报价下单" })).not.toBeNull());
    expect(within(screen.getByTestId("inquiry-table")).getAllByRole("button")).toHaveLength(1);
    fireEvent.click(within(quoted).getByRole("button", { name: "按此报价下单" }));
    // 还没选合同：自动切到这张询价的合同，再从库存行加一行合同价商品，一并提交。
    fireEvent.click(within(await screen.findByTestId("stock-row-item_a")).getByRole("button", { name: "按合同价下单" }));
    fireEvent.click(screen.getByTestId("order-submit"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/dealer-portal/orders", expect.objectContaining({ dealerContractId: "dct_1", lines: [
      { itemId: "item_d", spec: "瓶", quantity: 3, inquiryId: "dqi_2" }, { itemId: "item_a", spec: "箱", quantity: 1, inquiryId: undefined }] })));
    await waitFor(() => expect(screen.getByTestId("inquiry-submit")).toBeEnabled());

    const item = screen.getByTestId("inquiry-item") as HTMLInputElement;
    const choice = Array.from(item.list?.options ?? []).find((option) => option.label === "红酒");
    fireEvent.change(item, { target: { value: choice?.value } });
    fireEvent.change(screen.getByTestId("inquiry-spec"), { target: { value: "礼盒" } });
    fireEvent.change(screen.getByTestId("inquiry-qty"), { target: { value: "2" } });
    fireEvent.click(screen.getByTestId("inquiry-submit"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/dealer-portal/inquiries", expect.objectContaining({ dealerContractId: "dct_1", itemId: "item_c", spec: "礼盒", quantity: 2 })));
  });

  // 第 1313 条：退出没办成时旧凭证还能用，留在页面提示，不能当成已退出。
  it("退出失败留在页面提示原因，再点办成才回登录页", async () => {
    const api = makeApi({ loggedIn: true });
    vi.mocked(api.logout).mockRejectedValueOnce(new Error("网络连接失败，请检查网络后重试"));
    render(<DealerPortalApp api={api} />);
    await screen.findByTestId("dealer-portal-home");
    fireEvent.click(screen.getByTestId("dealer-logout"));
    await waitFor(() => expect(screen.queryByTestId("dealer-portal-error")?.textContent).toBe("网络连接失败，请检查网络后重试"));
    expect(screen.queryByTestId("dealer-portal-home")).not.toBeNull();
    fireEvent.click(screen.getByTestId("dealer-logout"));
    await waitFor(() => expect(screen.queryByTestId("dealer-portal-login")).not.toBeNull());
  });

  it("订单详情显示发票列表（金额 / 状态 / 发票号 / 重开自），出库前可提交取消申请", async () => {
    const api = makeApi({
      order: { id: "dord_1", orderNo: "DO-1", status: "pending_payment", totalAmountCent: 5000, paidAmountCent: 0 },
      invoices: [{ id: "dinv_1", amountCent: 5000, status: "reversed", invoiceNo: "INV-1" }, { id: "dinv_2", amountCent: 4000, status: "issued", invoiceNo: "INV-2", reissuedFromInvoiceId: "dinv_1" }],
    });
    await loginAs(api);
    fireEvent.click(screen.getByTestId("order-select-dord_1"));
    await screen.findByTestId("order-detail");
    await waitFor(() => expect(screen.queryByTestId("invoice-table")).not.toBeNull());
    expect(screen.getByTestId("invoice-status-dinv_1").textContent).toBe("已红冲");
    const row = screen.getByText("INV-2").closest("tr")!;
    expect(Array.from(row.querySelectorAll("td")).map((cell) => cell.textContent)).toEqual(["¥40.00", "已开票", "INV-2", "INV-1"]);
    fireEvent.change(screen.getByTestId("cancel-reason"), { target: { value: "经销商改期" } });
    fireEvent.click(screen.getByTestId("cancel-submit"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/dealer-portal/orders/dord_1/cancel-request", expect.objectContaining({ reason: "经销商改期" })));
    await screen.findByText("取消申请已提交，由平台内部审批后生效");
  });

  it("询价、下单（建单+提交）、付款登记、签收、退货申请调用门户端点", async () => {
    const api = makeApi();
    await loginAs(api);
    fireEvent.change(screen.getByTestId("contract-select"), { target: { value: "dct_1" } });
    await screen.findByTestId("stock-table");
    fireEvent.change(screen.getByTestId("inquiry-item"), { target: { value: "item_b" } });
    fireEvent.change(screen.getByTestId("inquiry-qty"), { target: { value: "5" } });
    fireEvent.click(screen.getByTestId("inquiry-submit"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/dealer-portal/inquiries", expect.objectContaining({ dealerContractId: "dct_1", itemId: "item_b", quantity: 5 })));
    fireEvent.change(screen.getByTestId("order-lines"), { target: { value: "item_a,箱,4," } });
    fireEvent.click(screen.getByTestId("order-submit"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/dealer-portal/orders", expect.objectContaining({ dealerContractId: "dct_1", lines: [{ itemId: "item_a", spec: "箱", quantity: 4, inquiryId: undefined }] })));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/dealer-portal/orders/dord_new/submit", expect.anything()));
    fireEvent.click(screen.getByTestId("order-select-dord_1"));
    await screen.findByTestId("order-detail");
    fireEvent.change(screen.getByTestId("pay-amount"), { target: { value: "12.5" } });
    fireEvent.change(screen.getByTestId("pay-ref"), { target: { value: "TX-9" } });
    fireEvent.click(screen.getByTestId("pay-submit"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/dealer-portal/orders/dord_1/payments", expect.objectContaining({ method: "bank_transfer", amountCent: 1250, referenceNo: "TX-9" })));
    fireEvent.change(await screen.findByLabelText("item_a（箱） 合格接收"), { target: { value: "3" } });
    fireEvent.change(screen.getByLabelText("已核验收货确认人"), { target: { value: "企业收货人" } });
    fireEvent.change(screen.getByLabelText("实际交接凭证"), { target: { files: [new File(["image"], "收货.png", { type: "image/png" })] } });
    await screen.findByText("收货.png（已上传）");
    expect(api.postForm).toHaveBeenCalledWith("/api/v1/dealer-portal/orders/dord_1/delivery-evidence", expect.any(FormData));
    fireEvent.click(screen.getByRole("button", { name: "保存本次收货事实" }));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/dealer-portal/orders/dord_1/sign", expect.objectContaining({ buyerContact: "企业收货人", evidenceAttachmentIds: ["portal_actual_proof"], lines: [{ orderLineId: "line_1", acceptedQuantity: 3, rejectedQuantity: 0, damagedQuantity: 0, shortQuantity: 0 }] })));
  });

  // 第 876 条：网络慢时连点、断网后重点，都只能登记一笔付款、一张订单。
  it("连点两下登记付款或提交订单只发一次，办理中提交按钮变灰", async () => {
    const api = makeApi({ order: { id: "dord_1", orderNo: "DO-1", status: "pending_payment", totalAmountCent: 5000, paidAmountCent: 0 } });
    await loginAs(api);
    fireEvent.click(screen.getByTestId("order-select-dord_1"));
    await waitFor(() => expect(screen.queryByTestId("payment-form")).not.toBeNull());
    fireEvent.change(screen.getByTestId("contract-select"), { target: { value: "dct_1" } });
    fireEvent.change(screen.getByTestId("order-lines"), { target: { value: "item_a,箱,4," } });
    fireEvent.change(screen.getByTestId("pay-amount"), { target: { value: "10000" } });
    let answer: (value: unknown) => void = () => undefined;
    for (const [button, path] of [["pay-submit", "/api/v1/dealer-portal/orders/dord_1/payments"], ["order-submit", "/api/v1/dealer-portal/orders"]] as const) {
      await waitFor(() => expect(screen.getByTestId(button)).toBeEnabled());
      api.post.mockImplementationOnce(() => new Promise((resolve) => { answer = resolve; }));
      fireEvent.click(screen.getByTestId(button));
      fireEvent.click(screen.getByTestId(button));
      expect(api.post.mock.calls.filter(([url]) => url === path)).toHaveLength(1);
      for (const id of ["inquiry-submit", "order-submit", "cancel-submit", "pay-submit"]) expect(screen.getByTestId(id)).toBeDisabled();
      await act(async () => answer({ id: "dord_new", orderNo: "DO-NEW" }));
    }
  });

  it("失败后原样重点沿用同一编号，成功后再登记或改了订单内容才换编号", async () => {
    const api = makeApi({ order: { id: "dord_1", orderNo: "DO-1", status: "pending_payment", totalAmountCent: 5000, paidAmountCent: 0 } });
    const keys = (suffix: string) => api.post.mock.calls.filter(([url]) => String(url).endsWith(suffix)).map(([, body]) => body.idempotencyKey);
    const press = async (button: string) => {
      await waitFor(() => expect(screen.getByTestId(button)).toBeEnabled());
      fireEvent.click(screen.getByTestId(button));
    };
    await loginAs(api);
    fireEvent.click(screen.getByTestId("order-select-dord_1"));
    await waitFor(() => expect(screen.queryByTestId("payment-form")).not.toBeNull());

    api.post.mockRejectedValueOnce(new Error("网络断开"));
    for (const times of [1, 2, 3]) {
      if (times !== 2) fireEvent.change(screen.getByTestId("pay-amount"), { target: { value: "20" } });
      await press("pay-submit");
      await waitFor(() => expect(keys("/payments")).toHaveLength(times));
      await screen.findByText(times === 1 ? "网络断开" : "付款已登记，等待财务核验到账");
    }
    const [first, retry, another] = keys("/payments");
    expect(retry).toBe(first);
    expect(another).not.toBe(first);

    // 建单成功、提交失败后原样重点：建单仍是原编号，不会多出一张订单；改了明细就是另一张订单。
    fireEvent.change(screen.getByTestId("contract-select"), { target: { value: "dct_1" } });
    fireEvent.change(screen.getByTestId("order-lines"), { target: { value: "item_a,箱,4," } });
    for (const times of [1, 2, 3]) {
      api.post.mockResolvedValueOnce({ id: "dord_new", orderNo: "DO-NEW" }).mockRejectedValueOnce(new Error("网络断开"));
      if (times === 3) fireEvent.change(screen.getByTestId("order-lines"), { target: { value: "item_a,箱,5," } });
      await press("order-submit");
      await waitFor(() => expect(keys("/orders/dord_new/submit")).toHaveLength(times));
      await screen.findByText("网络断开");
    }
    const [created, resubmitted, changed] = keys("/dealer-portal/orders");
    expect(resubmitted).toBe(created);
    expect(changed).not.toBe(created);
  });

  it("四类资料审核前不能进入门户，也不开放自助提交入口", async () => {
    const api = makeApi({ me: { ...dealer, status: "pending_submission", portalEnabled: false } });
    render(<DealerPortalApp api={api} />);
    await screen.findByTestId("dealer-portal-login");
    fireEvent.change(screen.getByTestId("dealer-login-name"), { target: { value: "dealer_1" } });
    fireEvent.change(screen.getByTestId("dealer-login-password"), { target: { value: "Portal#2026" } });
    fireEvent.click(screen.getByTestId("dealer-login-submit"));
    await screen.findByText("四类资料审核通过后才可登录经销商门户");
    expect(screen.queryByTestId("dealer-portal-home")).toBeNull();
    expect(screen.queryByTestId("profile-submit")).toBeNull();
    expect(api.get).not.toHaveBeenCalledWith("/api/v1/dealer-portal/orders");
  });

  it("部分退货后按净未付登记尾款，待合同事件的日期明确展示", async () => {
    const api = makeApi({ order: { id: "dord_1", orderNo: "DO-1", status: "partially_returned", totalAmountCent: 10000, paidAmountCent: 3000, returnedAmountCent: 2000, creditTerm: true } });
    await loginAs(api);
    expect(screen.getByTestId("order-unpaid-dord_1").textContent).toBe("¥50.00");
    expect(screen.getByText("待合同约定事件确定")).toBeTruthy();
    fireEvent.click(screen.getByTestId("order-select-dord_1"));
    await screen.findByTestId("order-detail");
    fireEvent.change(screen.getByTestId("pay-amount"), { target: { value: "50" } });
    fireEvent.click(screen.getByTestId("pay-submit"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/dealer-portal/orders/dord_1/payments", expect.objectContaining({ amountCent: 5000 })));
  });

  it("首程费减款进入净未付，退货按真实签收来源提交并区分运费待退与已退", async () => {
    const api = makeApi({
      order: { id: "dord_1", orderNo: "DO-1", status: "partially_returned", totalAmountCent: 10000, paidAmountCent: 3000, returnedAmountCent: 2000, firstLegAdjustmentCent: 1000 },
      sources: [{receiptLineId:"receipt_2",orderLineId:"line_1",batchId:"batch_2",availableQuantity:2}],
      returns: [{id:"ret_1",returnNo:"RET-1",status:"completed",reasonType:"quality_issue",requestedQuantity:1,refundCent:1000,refundedCent:1000}],
      financials: [{returnId:"ret_1",firstLegOffsetCent:0,firstLegRefundCent:1000,firstLegRefundedCent:0}],
    });
    await loginAs(api);
    expect(screen.getByTestId("order-unpaid-dord_1").textContent).toBe("¥40.00");
    fireEvent.click(screen.getByTestId("order-select-dord_1"));
    fireEvent.click(await screen.findByRole("button",{name:"item_a 箱，批次 batch_2，可退 2"}));
    expect((screen.getByTestId("return-lines") as HTMLTextAreaElement).value).toBe("item_a,箱,2,receipt_2");
    fireEvent.click(screen.getByTestId("return-submit"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/dealer-portal/orders/dord_1/returns",expect.objectContaining({lines:[{itemId:"item_a",spec:"箱",quantity:2,sourceReceiptLineId:"receipt_2"}]})));
    const row=screen.getByText("RET-1").closest("tr")!;
    expect(Array.from(row.querySelectorAll("td")).slice(-3).map(cell=>cell.textContent)).toEqual(["¥0.00","¥10.00","¥0.00"]);
    expect(screen.getByText("货款办理状态")).toBeTruthy();
  });

  it("停用后的业务请求返回登录并提示撤权", async () => {
    const api = makeApi();
    await loginAs(api);
    fireEvent.click(screen.getByTestId("order-select-dord_1"));
    await screen.findByTestId("order-detail");
    api.post.mockRejectedValueOnce(new DealerPortalApiError("经销商已停用，门户权限已撤销", 403, "DEALER_DEACTIVATED"));
    fireEvent.change(screen.getByTestId("pay-amount"), { target: { value: "50" } });
    fireEvent.click(screen.getByTestId("pay-submit"));
    await screen.findByTestId("dealer-portal-login");
    expect(screen.getByTestId("dealer-portal-error").textContent).toBe("经销商已停用，门户权限已撤销");
  });
});
