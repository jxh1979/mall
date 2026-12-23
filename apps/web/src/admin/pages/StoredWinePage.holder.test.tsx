// 文件版本：V0.07
// FS-016 存酒持有人核验（BSM L1073 / L1198 / PGM L878）：领取与转让都向当前持有人发短信验证码；
// 转让表单按蛇形键提交；检索只按手机号走 POST lookup（手机号不进 URL）。
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { StoredWinePage } from "./StoredWinePage";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState, StoredWineRow } from "../types";

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

const ROWS: StoredWineRow[] = [
  { id: "w-1", savedNo: "SW-0001", customerName: "客户甲", itemName: "威士忌", remainingQuantity: 2, status: "stored", createdAt: "2026-07-01" },
  { id: "w-2", savedNo: "SW-0002", customerName: "客户乙", itemName: "红酒", remainingQuantity: 1, status: "stored", createdAt: "2026-07-02" },
];

function makeApi(): AdminApiClient {
  return {
    get: vi.fn(async () => ROWS),
    getPaged: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 10 }),
    post: vi.fn(async (path: string) => (path.endsWith("/lookup") ? [ROWS[1]] : {})),
    put: vi.fn().mockResolvedValue({}),
    patch: vi.fn().mockResolvedValue({}),
    delete: vi.fn().mockResolvedValue({}),
  } as unknown as AdminApiClient;
}

function renderPage(api: AdminApiClient) {
  const props: AdminPageProps = {
    api,
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS,
  };
  render(<StoredWinePage {...props} />);
}

describe("StoredWinePage 持有人核验（FS-016）", () => {
  afterEach(() => {
    vi.restoreAllMocks();
    window.history.replaceState({}, "", "/admin/bar/stored-wine");
  });

  it("领取表单不再写死手机号；点「向当前持有人发送验证码」→ POST …/verification-code {scene: claim}", async () => {
    const api = makeApi();
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("stored-wine-claim-send-code")).not.toBeNull());
    expect(screen.queryByTestId("stored-wine-claim-phone")).toBeNull();
    fireEvent.click(screen.getByTestId("stored-wine-select-w-1"));
    fireEvent.click(screen.getByTestId("stored-wine-claim-send-code"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith(
      "/api/v1/inventory/saved-bottles/w-1/verification-code",
      expect.objectContaining({ scene: "claim" }),
    ));
  });

  // 第十八批 AE 段第 198 条 198-R3②（BSM:1073「手机号也不得单独作为放酒凭证」；取酒核验对象是存酒当前持有人手机）：
  // 领取表单没有手机号框，领取请求体不带 claim_by_phone（服务端不读）。
  // 第十八批 AF 段 198-R5：服务端不读 operator_note，领取请求体也不带。
  // 第十八批 AP 段第 229 条 229-R3⑦（BSM:1073 取酒留痕项不含照片；先例第 32 条删假附件、不补上传）：领取请求体不带写死附件。
  it("198-R3②／198-R5／229-R3⑦：领取请求体不含 claim_by_phone、operator_note 与写死附件", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const api = makeApi();
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("stored-wine-claim-code")).not.toBeNull());
    fireEvent.click(screen.getByTestId("stored-wine-select-w-1"));
    await waitFor(() => expect(screen.queryByTestId("stored-wine-claim-label")).not.toBeNull());
    fireEvent.change(screen.getByTestId("stored-wine-claim-code"), { target: { value: "000000" } });
    fireEvent.change(screen.getByTestId("stored-wine-claim-label"), { target: { value: " LBL-1 " } });
    fireEvent.click(screen.getByTestId("stored-wine-claim"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith("/api/v1/inventory/saved-bottles/w-1/claim", expect.anything()));
    const body = vi.mocked(api.post).mock.calls.find(([path]) => path === "/api/v1/inventory/saved-bottles/w-1/claim")![1];
    expect(Object.keys(body as object)).not.toContain("claim_by_phone");
    expect(Object.keys(body as object)).not.toContain("operator_note");
    expect(Object.keys(body as object)).not.toContain("evidence_attachment_ids");
    // 第十八批 AY 段 268-R2（BSM:1073 只核验短信验证码或动态取酒码；BSM:1169 按剩余量分次取用）：claim_items 项只带服务端读的
    // saved_bottle_id 与 quantity，不带姓名；幂等键带时刻，同一瓶第二次领同样数量不撞号。
    // 第 652 条（操作员 2026-12-01「保留取酒时核对瓶身标签」）：带员工录入的瓶底标签，由服务端核对；领完清空，下次重新录。
    const claimBody = body as { idempotency_key: string; claim_items: Array<Record<string, unknown>>; verification_code: string };
    expect(claimBody.claim_items).toEqual([{ saved_bottle_id: "w-1", quantity: 1 }]);
    expect(claimBody.verification_code).toBe("000000");
    expect(claimBody).toHaveProperty("bottle_label_value", "LBL-1");
    expect(Object.keys(claimBody)).not.toContain("customer_name_or_nickname");
    expect(claimBody.claim_items[0]).not.toHaveProperty("claim_quantity");
    expect(claimBody.claim_items[0]).not.toHaveProperty("item_name");
    expect(claimBody.idempotency_key).toMatch(/^admin-saved-bottle-claim-w-1-\d{13}$/);
    await waitFor(() => expect((screen.getByTestId("stored-wine-claim") as HTMLButtonElement).disabled).toBe(false));
    await waitFor(() => expect((screen.getByTestId("stored-wine-claim-label") as HTMLInputElement).value).toBe(""));
    await new Promise((r) => setTimeout(r, 5));
    fireEvent.change(screen.getByTestId("stored-wine-claim-code"), { target: { value: "000000" } });
    fireEvent.change(screen.getByTestId("stored-wine-claim-label"), { target: { value: "LBL-1" } });
    fireEvent.click(screen.getByTestId("stored-wine-claim"));
    await waitFor(() => expect(vi.mocked(api.post).mock.calls.filter(([path]) => path === "/api/v1/inventory/saved-bottles/w-1/claim")).toHaveLength(2));
    const keys = vi.mocked(api.post).mock.calls
      .filter(([path]) => path === "/api/v1/inventory/saved-bottles/w-1/claim")
      .map(([, sent]) => (sent as { idempotency_key: string }).idempotency_key);
    expect(keys[1]).not.toBe(keys[0]);
  });

  it("第 652 条：领取没录瓶底标签 → 不发请求并提示；录了但服务端核对不一致 → 原因原文上屏", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const api = makeApi();
    vi.mocked(api.post).mockRejectedValue(new Error("录入的瓶底标签与存酒记录不一致，不能放酒，请核对是否拿错酒瓶"));
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("stored-wine-claim-label")).not.toBeNull());
    fireEvent.change(screen.getByTestId("stored-wine-claim-code"), { target: { value: "000000" } });
    fireEvent.click(screen.getByTestId("stored-wine-claim"));
    await waitFor(() => expect(screen.queryByTestId("stored-wine-error")?.textContent ?? "").toContain("取酒须录入瓶底标签值"));
    expect(api.post).not.toHaveBeenCalled();

    fireEvent.change(screen.getByTestId("stored-wine-claim-label"), { target: { value: "LBL-2" } });
    fireEvent.click(screen.getByTestId("stored-wine-claim"));
    await waitFor(() => expect(screen.getByTestId("stored-wine-error").textContent).toContain("录入的瓶底标签与存酒记录不一致"));
  });

  it("转让分组：发码 scene=transfer，提交转让 → POST …/transfer 含 to_name_or_nickname/to_phone/verification_code，不含 operator_note", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const api = makeApi();
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("stored-wine-transfer-form")).not.toBeNull());
    fireEvent.click(screen.getByTestId("stored-wine-select-w-1"));
    fireEvent.click(screen.getByTestId("stored-wine-transfer-send-code"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith(
      "/api/v1/inventory/saved-bottles/w-1/verification-code",
      expect.objectContaining({ scene: "transfer" }),
    ));
    fireEvent.change(screen.getByTestId("stored-wine-transfer-to-name"), { target: { value: "受让人乙" } });
    fireEvent.change(screen.getByTestId("stored-wine-transfer-to-phone"), { target: { value: "13900139000" } });
    fireEvent.change(screen.getByTestId("stored-wine-transfer-code"), { target: { value: "000000" } });
    fireEvent.click(screen.getByTestId("stored-wine-transfer"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith(
      "/api/v1/inventory/saved-bottles/w-1/transfer",
      expect.objectContaining({ to_name_or_nickname: "受让人乙", to_phone: "13900139000", verification_code: "000000" }),
    ));
    // 第十八批 AF 段 198-R5：服务端不读 operator_note，请求体不再带（本页备注框只随补救登记提交）。
    expect(vi.mocked(api.post).mock.calls.find(([path]) => path === "/api/v1/inventory/saved-bottles/w-1/transfer")![1]).not.toHaveProperty("operator_note");
  });

  it("检索只按手机号：输入手机号点「检索」→ POST …/saved-bottles/lookup {phone}，表内只剩命中记录", async () => {
    const api = makeApi();
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("stored-wine-search-submit")).not.toBeNull());
    fireEvent.change(screen.getByTestId("stored-wine-search"), { target: { value: "13900139000" } });
    fireEvent.click(screen.getByTestId("stored-wine-search-submit"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith(
      "/api/v1/inventory/saved-bottles/lookup",
      { phone: "13900139000" },
    ));
    await waitFor(() => {
      const table = screen.getByTestId("stored-wine-table").textContent ?? "";
      expect(table).toContain("SW-0002");
      expect(table).not.toContain("SW-0001");
    });
    expect(screen.getByTestId("stored-wine-search").getAttribute("placeholder")).not.toContain("客户");
  });

  // 第十八批 CX 段第 453 条 453-R3（BSM:1073「检索存酒记录只能输入手机号，姓名与昵称不得用于检索」）：按手机号没查到时
  // 只显示「无匹配存酒记录」，检索框不消失，直接换号再查。
  it("按手机号没查到：检索框还在，换号再查出结果（第 453 条）", async () => {
    const lookup = vi.fn().mockResolvedValueOnce([]).mockResolvedValueOnce([ROWS[1]]);
    const api = { ...makeApi(), post: vi.fn(async (path: string, body?: unknown) => (path.endsWith("/lookup") ? lookup(path, body) : {})) } as unknown as AdminApiClient;
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("stored-wine-search-submit")).not.toBeNull());
    fireEvent.change(screen.getByTestId("stored-wine-search"), { target: { value: "13800138000" } });
    fireEvent.click(screen.getByTestId("stored-wine-search-submit"));
    await waitFor(() => expect(screen.queryByTestId("stored-wine-filter-empty")).not.toBeNull());
    expect(screen.queryByTestId("stored-wine-search")).not.toBeNull();

    fireEvent.change(screen.getByTestId("stored-wine-search"), { target: { value: "13900139000" } });
    fireEvent.click(screen.getByTestId("stored-wine-search-submit"));
    await waitFor(() => expect(lookup).toHaveBeenCalledTimes(2));
    expect(lookup).toHaveBeenLastCalledWith("/api/v1/inventory/saved-bottles/lookup", { phone: "13900139000" });
    await waitFor(() => expect(screen.queryByTestId("stored-wine-table")?.textContent ?? "").toContain("SW-0002"));
  });
});
