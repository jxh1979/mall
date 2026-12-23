// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { BarDepositCashRefundPanel } from "./BarDepositCashRefundPanel";
import type { AdminApiClient, AdminUser } from "../types";

// 第十八批 ED 段第 641 条（2026-12-01 看-21 操作员选「允许当班收银当场退现金，并进班结」；BSM:1750「现金现场退（双人或上级复核）」）。
const LIST = "/api/v1/bar/deposit-cash-refunds";
const REGISTER = "/api/v1/bar/reservations/r1/deposit-cash-refund";
const PENDING = { reservationId: "r1", barId: "bar_a", tableName: "A01", reservedAt: "2026-12-05T12:00:00Z", amountCent: 20000,
  refundReason: "达到最低消费，定金退回", registeredBy: null, registeredByName: null, unavailableReason: null };
const REGISTERED = { ...PENDING, registeredBy: "u1", registeredByName: "张三" };

function setup({ rows = [PENDING] as Record<string, unknown>[], user = { id: "u1", username: "收银员甲", accountType: "staff" } as AdminUser,
  openBarIds = ["bar_a"], post = vi.fn().mockResolvedValue({}) } = {}) {
  const get = vi.fn(async (_url: string) => rows);
  const api = { get, post } as unknown as AdminApiClient;
  const onChanged = vi.fn(async () => {});
  const panel = (bars: string[]) => <BarDepositCashRefundPanel api={api} user={user} openBarIds={bars} onChanged={onChanged} />;
  const view = render(panel(openBarIds));
  return { get, post, onChanged, rerender: (bars: string[]) => view.rerender(panel(bars)) };
}
const action = (id = "r1") => screen.queryByTestId(`bar-deposit-refund-action-${id}`) as HTMLButtonElement | null;
const rowText = (id = "r1") => screen.queryByTestId(`bar-deposit-refund-row-${id}`)?.textContent ?? "";

describe("待退现金定金区块", () => {
  afterEach(() => vi.restoreAllMocks());

  it("列出台位、到店时间、金额、退回原因与登记人（取不到姓名只写账号）", async () => {
    const { get } = setup({ rows: [REGISTERED, { ...REGISTERED, reservationId: "r2", registeredByName: null }] });
    await waitFor(() => expect(rowText()).toContain("张三（u1）"));
    expect(get).toHaveBeenCalledWith(LIST);
    expect(rowText()).toContain("A012026年12月5日 20:00200.00 元达到最低消费，定金退回");
    expect(rowText("r2")).toContain("定金退回u1");
  });

  it("没有待退的写明没有", async () => {
    setup({ rows: [] });
    await waitFor(() => expect(screen.queryByTestId("bar-deposit-refund-panel")?.textContent ?? "").toContain("没有待退的现金定金"));
  });

  it("本人在该酒吧没有开班中班次的不能登记，写明请先开班", async () => {
    setup({ openBarIds: ["bar_b"] });
    await waitFor(() => expect(action()?.disabled).toBe(true));
    expect(action()?.textContent).toBe("登记退现金");
    expect(rowText()).toContain("请先开班");
  });

  it("收银台不能办的登记与确认都变灰并显示原因", async () => {
    setup({ user: { id: "u2", username: "收银员乙", accountType: "staff" } as AdminUser,
      rows: [{ ...PENDING, unavailableReason: "财务已在办理付款确认" }, { ...REGISTERED, reservationId: "r2", unavailableReason: "所属营业日已日结锁定，请由财务走补录" }] });
    await waitFor(() => expect(action()?.disabled).toBe(true));
    expect(rowText()).toContain("财务已在办理付款确认");
    expect(action("r2")?.disabled).toBe(true);
    expect(rowText("r2")).toContain("所属营业日已日结锁定，请由财务走补录");
  });

  it("登记：确认文案写金额与须另一人确认，失败显示原文、重试同一把幂等键，成功后重读列表与班次、换新键", async () => {
    const { get, post, onChanged } = setup({ post: vi.fn().mockRejectedValueOnce(new Error("网络中断")).mockResolvedValue({}) });
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    await waitFor(() => expect(action()?.disabled).toBe(false));
    fireEvent.click(action()!);
    await waitFor(() => expect(screen.queryByRole("alert")?.textContent).toBe("网络中断"));
    expect(confirm.mock.calls[0]?.[0]).toContain("200.00 元");
    expect(confirm.mock.calls[0]?.[0]).toContain("登记后须由另一人确认，确认后才把现金交给客人");
    expect(onChanged).not.toHaveBeenCalled();
    await waitFor(() => expect(action()?.disabled).toBe(false));
    fireEvent.click(action()!);
    await waitFor(() => expect(onChanged).toHaveBeenCalledTimes(1));
    expect(get).toHaveBeenCalledTimes(2);
    expect(post.mock.calls[0]).toEqual([REGISTER, { idempotencyKey: expect.any(String) }]);
    expect(post.mock.calls[1]).toEqual(post.mock.calls[0]);
    await waitFor(() => expect(action()?.disabled).toBe(false));
    fireEvent.click(action()!);
    await waitFor(() => expect(post).toHaveBeenCalledTimes(3));
    expect(post.mock.calls[2]?.[1]).not.toEqual(post.mock.calls[0]?.[1]);
  });

  it("登记人本人不能确认，写明须由另一人确认", async () => {
    setup({ rows: [REGISTERED] });
    await waitFor(() => expect(action()?.disabled).toBe(true));
    expect(action()?.textContent).toBe("确认已退现金");
    expect(rowText()).toContain("须由另一人确认");
  });

  it("登记人以外的人没开班也能确认，确认文案写金额与本笔即为已退", async () => {
    const { post, onChanged } = setup({ rows: [REGISTERED], openBarIds: [], user: { id: "u2", username: "店长乙", accountType: "staff" } as AdminUser });
    const confirm = vi.spyOn(window, "confirm").mockReturnValue(true);
    await waitFor(() => expect(action()?.disabled).toBe(false));
    fireEvent.click(action()!);
    await waitFor(() => expect(post).toHaveBeenCalledWith(`${REGISTER}/confirm`, { idempotencyKey: expect.any(String) }));
    expect(confirm.mock.calls[0]?.[0]).toContain("200.00 元");
    expect(confirm.mock.calls[0]?.[0]).toContain("确认已把现金交给客人，本笔即为已退");
    await waitFor(() => expect(onChanged).toHaveBeenCalledTimes(1));
  });

  it("页面早就开着时，点刷新看到同事刚做的登记，没开班也能确认；刷新失败显示原文、再点清掉", async () => {
    const { get } = setup({ openBarIds: [], user: { id: "u2", username: "店长乙", accountType: "staff" } as AdminUser });
    await waitFor(() => expect(rowText()).toContain("请先开班"));
    const refresh = () => screen.queryByRole("button", { name: "刷新待退定金" });
    expect(refresh()).not.toBeNull();
    get.mockRejectedValueOnce(new Error("网络中断"));
    fireEvent.click(refresh()!);
    await waitFor(() => expect(screen.queryByRole("alert")?.textContent).toBe("网络中断"));
    get.mockResolvedValue([REGISTERED]);
    fireEvent.click(refresh()!);
    await waitFor(() => expect(action()?.textContent).toBe("确认已退现金"));
    expect(action()?.disabled).toBe(false);
    expect(screen.queryByRole("alert")).toBeNull();
  });

  it("最高权限登记后自己也能确认", async () => {
    const id = "usr_master_authority";
    setup({ rows: [{ ...REGISTERED, registeredBy: id }], user: { id, username: "master-authority", accountType: "master_authority" } as AdminUser });
    await waitFor(() => expect(action()?.disabled).toBe(false));
    expect(action()?.textContent).toBe("确认已退现金");
  });

  it("登记的班次交班后重读列表，下一班重新登记", async () => {
    const { get, post, rerender } = setup({ rows: [REGISTERED] });
    await waitFor(() => expect(action()?.textContent).toBe("确认已退现金"));
    get.mockResolvedValue([PENDING]);
    rerender([]);
    await waitFor(() => expect(action()?.textContent).toBe("登记退现金"));
    rerender(["bar_a"]);
    await waitFor(() => expect(action()?.disabled).toBe(false));
    vi.spyOn(window, "confirm").mockReturnValue(true);
    fireEvent.click(action()!);
    await waitFor(() => expect(post).toHaveBeenCalledWith(REGISTER, { idempotencyKey: expect.any(String) }));
  });
});
