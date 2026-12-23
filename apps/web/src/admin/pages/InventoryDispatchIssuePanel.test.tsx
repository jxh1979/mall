// 文件版本：V0.01
import { fireEvent, render, screen, waitFor, within } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import { InventoryLedgerPage } from "./InventoryLedgerPage";
import type { AdminApiClient, AdminUser } from "../types";

// 同页的报损单清单进页即取数，会占用这里的取数次数断言；它有自己的测试 InventoryDamageReportPanel.test.tsx。
vi.mock("./InventoryDamageReportPanel", () => ({ InventoryDamageReportPanel: () => null }));

// 第十八批 EY 段第 785 条 785-R3（BSM「派驻人员的成本与报酬」专用服装、专用物料须逐人分别记录；规矩 32 登记错了可以修改；规矩 40「姓名（账号）」）：
// 库存台账页「领给派驻人员的服装、物料」：点开才取数，服务端分页，登记给谁、多少件，可作废重登，不显示金额。
const ROOT = "/api/v1/inventory/dispatch-issues";
const ISSUES = [
  { movementId: "mv_1", merchantId: "bar-1", merchantName: "甲酒吧", itemName: "工鞋", unit: "双", locationId: "A-01", locationName: null, quantity: 3,
    assignedQuantity: 1, remainingQuantity: 2, createdAt: "2026-06-12T12:00:00Z",
    assignments: [{ id: "sdc_1", staffLabel: "张三（usr_zhang）", costKind: "uniform", quantity: 1 }] },
  { movementId: "mv_2", merchantId: "bar-2", merchantName: "乙酒吧", itemName: "胸牌", unit: "件", locationId: "wh_2", locationName: "乙酒吧库房", quantity: 1,
    assignedQuantity: 1, remainingQuantity: 0, createdAt: "2026-06-11T12:00:00Z", assignments: [] },
];
const PERSON = { dispatchRecordId: "dsp_1", staffLabel: "李四（usr_li）", startDate: "2026-06-01", endDate: null, status: "active" };

function setup({ total = ISSUES.length, options = [PERSON] as unknown[], accountType = "staff", grants = ["inventory.stock.view", "inventory.stock.move"] } = {}) {
  const api = {
    get: vi.fn((path: string) => Promise.resolve(path.startsWith(`${ROOT}/staff-options`) ? options : [])),
    getPaged: vi.fn(() => Promise.resolve({ items: ISSUES, total, page: 1, size: 20 })),
    post: vi.fn().mockResolvedValue({}),
  } as unknown as AdminApiClient;
  const reportViewedObjects = vi.fn();
  render(<InventoryLedgerPage api={api} user={{ id: "u1", username: "库管", accountType } as AdminUser} setActionResult={vi.fn()} setGlobalError={vi.fn()}
    effectivePermissions={{ status: "ready", value: { grants, denies: [], wildcard: false } }} reportViewedObjects={reportViewedObjects} />);
  return { api, reportViewedObjects };
}

const text = (testId: string) => screen.queryByTestId(testId)?.textContent ?? "";
const set = (testId: string, value: string) => fireEvent.change(screen.getByTestId(testId), { target: { value } });
const click = (testId: string) => fireEvent.click(screen.getByTestId(testId));
const panel = () => screen.queryByTestId("inventory-dispatch-issue-panel");

async function expand() {
  await waitFor(() => expect(panel()).not.toBeNull());
  fireEvent.click(within(panel()!).getByRole("button", { name: "领给派驻人员的服装、物料" }));
  await waitFor(() => expect(screen.queryByTestId("inventory-dispatch-issue-table")).not.toBeNull());
}

describe("库存台账「领给派驻人员的服装、物料」", () => {
  it("点开才取数；列出库位、剩余与登记明细，不出现英文码；看到的流水交给敏感页登记", async () => {
    const { api, reportViewedObjects } = setup();
    await waitFor(() => expect(panel()).not.toBeNull());
    expect(api.getPaged).not.toHaveBeenCalled();
    await expand();
    const cells = within(screen.getByTestId("inventory-dispatch-issue-row-mv_1")).getAllByRole("cell").map((cell) => cell.textContent);
    expect(cells).toEqual(["甲酒吧", "工鞋", "A-01", "3 双", "1", "2", "2026年6月12日 20:00", "张三（usr_zhang）　专用服装　1 双 作废", "登记给派驻人员"]);
    expect(text("inventory-dispatch-issue-row-mv_2")).toContain("乙酒吧库房");
    expect(text("inventory-dispatch-issue-row-mv_2")).toContain("已登记完");
    expect(screen.queryByTestId("inventory-dispatch-issue-assign-mv_2")).toBeNull();
    await waitFor(() => expect(reportViewedObjects).toHaveBeenCalledWith("stock_movement", [{ id: "mv_1", merchantId: "bar-1" }, { id: "mv_2", merchantId: "bar-2" }]));
  });

  it("没有出库权限的、外部人员账号都不出现", async () => {
    setup({ accountType: "outsourced_vendor" });
    await waitFor(() => expect(screen.queryByTestId("inventory-ledger-page")).not.toBeNull());
    expect(panel()).toBeNull();
    setup({ grants: ["inventory.stock.view"] });
    expect(panel()).toBeNull();
    setup(); // 同一页换成有出库权限的员工就出现：证明上面不是没画出来
    await waitFor(() => expect(panel()).not.toBeNull());
  });

  it("登记：数量超过剩余时按钮置灰并写明；人与种类必选；提交后刷新清单", async () => {
    const { api } = setup();
    await expand();
    click("inventory-dispatch-issue-assign-mv_1");
    await waitFor(() => expect(text("inventory-dispatch-issue-person")).toContain("李四（usr_li）　2026年6月1日 至今"));
    expect(api.get).toHaveBeenCalledWith(`${ROOT}/staff-options?merchant_id=bar-1`);
    expect(text("inventory-dispatch-issue-kind")).toBe("请选择专用服装专用物料其他");
    expect(text("inventory-dispatch-issue-assign-modal")).toContain("出库 3 双，还剩 2 双没有登记");
    const submit = () => screen.getByTestId("inventory-dispatch-issue-assign-submit") as HTMLButtonElement;
    set("inventory-dispatch-issue-quantity", "3");
    expect(submit().disabled).toBe(true);
    expect(text("inventory-dispatch-issue-exceeded")).toBe("超过剩余 2 双");
    set("inventory-dispatch-issue-quantity", "2");
    expect(submit().disabled).toBe(false);
    fireEvent.click(submit());
    expect(text("inventory-dispatch-issue-assign-modal-error")).toBe("请选择派驻人员");
    set("inventory-dispatch-issue-person", "dsp_1");
    fireEvent.click(submit());
    expect(text("inventory-dispatch-issue-assign-modal-error")).toBe("请选择费用种类");
    expect(api.post).not.toHaveBeenCalled();
    set("inventory-dispatch-issue-kind", "supplies");
    fireEvent.click(submit());
    await waitFor(() => expect(api.post).toHaveBeenCalledWith(ROOT,
      { movementId: "mv_1", dispatchRecordId: "dsp_1", costKind: "supplies", quantity: 2, idempotencyKey: expect.any(String) }));
    await waitFor(() => expect(api.getPaged).toHaveBeenCalledTimes(2));
    expect(screen.queryByTestId("inventory-dispatch-issue-assign-modal")).toBeNull();
  });

  it("本店没有派驻人员时写明；登记被拒时错误留在弹窗里", async () => {
    const { api } = setup({ options: [] });
    await expand();
    click("inventory-dispatch-issue-assign-mv_1");
    await waitFor(() => expect(text("inventory-dispatch-issue-person")).toBe("本店没有派驻人员"));
    click("inventory-dispatch-issue-assign-modal-cancel");
    vi.mocked(api.post).mockRejectedValue(new Error("这笔登记已作废"));
    click("inventory-dispatch-issue-void-sdc_1");
    set("inventory-dispatch-issue-void-reason", "登记错了人");
    click("inventory-dispatch-issue-void-submit");
    await waitFor(() => expect(text("inventory-dispatch-issue-void-modal-error")).toBe("这笔登记已作废"));
  });

  it("作废理由必填；填了才提交并刷新清单", async () => {
    const { api } = setup();
    await expand();
    click("inventory-dispatch-issue-void-sdc_1");
    expect(text("inventory-dispatch-issue-void-modal")).toContain("作废张三（usr_zhang）的 1 双");
    click("inventory-dispatch-issue-void-submit");
    expect(text("inventory-dispatch-issue-void-modal-error")).toBe("请填写作废理由");
    expect(api.post).not.toHaveBeenCalled();
    set("inventory-dispatch-issue-void-reason", " 登记错了人 ");
    click("inventory-dispatch-issue-void-submit");
    await waitFor(() => expect(api.post).toHaveBeenCalledWith(`${ROOT}/sdc_1/void`, { reason: "登记错了人", idempotencyKey: expect.any(String) }));
    await waitFor(() => expect(api.getPaged).toHaveBeenCalledTimes(2));
  });

  it("面板展开着时又办了出库，点「刷新」就列出来", async () => {
    const { api } = setup();
    vi.mocked(api.getPaged).mockResolvedValueOnce({ items: [], total: 0, page: 1, size: 20 });
    await expand();
    await waitFor(() => expect(text("inventory-dispatch-issue-table")).toContain("没有可登记的普通出库"));
    const refresh = within(panel()!).queryByRole("button", { name: "刷新" });
    expect(refresh).not.toBeNull();
    fireEvent.click(refresh!);
    await waitFor(() => expect(text("inventory-dispatch-issue-row-mv_1")).toContain("工鞋"));
    expect(api.getPaged).toHaveBeenCalledTimes(2);
  });

  it("翻页取第 2 页；选月份从第 1 页重取；没有普通出库时写明", async () => {
    const { api } = setup({ total: 21 });
    await expand();
    click("inventory-dispatch-issue-pager-next");
    await waitFor(() => expect(api.getPaged).toHaveBeenLastCalledWith(`${ROOT}?page=2&page_size=20`));
    vi.mocked(api.getPaged).mockResolvedValue({ items: [], total: 0, page: 1, size: 20 });
    set("inventory-dispatch-issue-month", "2026-05");
    await waitFor(() => expect(api.getPaged).toHaveBeenLastCalledWith(`${ROOT}?page=1&page_size=20&period=2026-05`));
    await waitFor(() => expect(text("inventory-dispatch-issue-table")).toContain("没有可登记的普通出库"));
  });
});
