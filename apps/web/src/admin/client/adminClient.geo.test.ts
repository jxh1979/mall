// 文件版本：V0.05
import { afterEach, beforeEach, describe, expect, it, vi } from "vitest";

import { AdminApi } from "./adminClient";

// 第十八批 N 段第 123 条 123-R3（BSM:1876「Web 端同样适用：核销、收款、退款、放行等敏感操作在授权位置范围之外一律拒绝并留痕。」）：
// 现场动作闭集（与后端定位闸同一份 13 条）带上当下位置，不论终端；预览、读取与其他写请求一律不带。

function stubFetch() {
  const fetchMock = vi.fn(async (_input: RequestInfo | URL, _init?: RequestInit) =>
    new Response(JSON.stringify({ code: "OK", data: { ok: true } }), { status: 200, headers: { "content-type": "application/json" } }));
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

function geoHeaders(fetchMock: ReturnType<typeof stubFetch>, index: number): Array<string | null> {
  const headers = fetchMock.mock.calls[index]![1]!.headers as Headers;
  return [headers.get("x-geo-latitude"), headers.get("x-geo-longitude")];
}

describe("AdminApi 敏感操作带位置（第 123 条 123-R3）", () => {
  beforeEach(() => {
    vi.spyOn(navigator.geolocation, "getCurrentPosition").mockImplementation((success) =>
      success({ coords: { latitude: 31.1, longitude: 121.5 } } as GeolocationPosition));
  });

  afterEach(() => {
    vi.unstubAllGlobals();
  });

  it("核销、邀请函入场核验带上 x-geo-latitude 与 x-geo-longitude", async () => {
    const fetchMock = stubFetch();
    const api = new AdminApi();

    await api.post("/api/v1/vouchers/redemptions", { voucherInstanceId: "vi-1" });
    await api.post("/api/v1/bar/reservations/r-1/invitation/entry-verify", { credentialPayload: "bie.x" });

    expect(geoHeaders(fetchMock, 0)).toEqual(["31.1", "121.5"]);
    expect(geoHeaders(fetchMock, 1)).toEqual(["31.1", "121.5"]);
  });

  // 第十八批 CT 段 424-R4（BSM:1630「核销、收款、退款、放行等敏感操作……」；第十八批裁决 31）：柜台开卡充值同属现场收款。
  it("柜台开卡充值带上 x-geo-latitude 与 x-geo-longitude", async () => {
    const fetchMock = stubFetch();

    await new AdminApi().post("/api/v1/loyalty/stored-value/counter-topup", { phone: "13900001234", amountCent: 10000, paymentMethod: "cash" });

    expect(geoHeaders(fetchMock, 0)).toEqual(["31.1", "121.5"]);
  });

  // 第十八批 ED 段第 641 条：现金定金当场退只在确认付现那一步核位置，登记与列表不核。
  it("确认已退现金定金带上位置，登记与待退列表不带", async () => {
    const fetchMock = stubFetch();
    const api = new AdminApi();

    await api.post("/api/v1/bar/reservations/r-1/deposit-cash-refund/confirm", { idempotencyKey: "k-1" });
    await api.post("/api/v1/bar/reservations/r-1/deposit-cash-refund", { idempotencyKey: "k-2" });
    await api.get("/api/v1/bar/deposit-cash-refunds");

    expect(geoHeaders(fetchMock, 0)).toEqual(["31.1", "121.5"]);
    for (const index of [1, 2]) expect(geoHeaders(fetchMock, index)).toEqual([null, null]);
  });

  it("核销预览、读取与闭集外的写请求都不带位置", async () => {
    const fetchMock = stubFetch();
    const api = new AdminApi();

    await api.post("/api/v1/vouchers/redemptions/preview", { code: "VC-1" });
    await api.get("/api/v1/vouchers/redemptions");
    await api.post("/api/v1/ticketing/orders", { ticketTypeId: "ticket-1" });

    for (const index of [0, 1, 2]) expect(geoHeaders(fetchMock, index)).toEqual([null, null]);
  });

  it("商户门户（merchant_portal）调闭集接口同样带位置", async () => {
    const fetchMock = stubFetch();
    const api = new AdminApi();
    api.terminalType = "merchant_portal";

    await api.post("/api/v1/parking/manual-releases", { projectId: "p-1", plateNumber: "沪A12345" });

    expect(geoHeaders(fetchMock, 0)).toEqual(["31.1", "121.5"]);
  });

  // BSM:1877「最高权限本人……办理上述敏感操作也不受授权位置范围限制」：不取位置，浏览器也就不弹授权。
  it("最高权限办理敏感操作不取位置", async () => {
    const fetchMock = stubFetch();
    const api = new AdminApi();
    api.locationExempt = true;

    await api.post("/api/v1/bar/bills/b-1/settle", { paymentMethod: "cash" });

    expect(navigator.geolocation.getCurrentPosition).not.toHaveBeenCalled();
    expect(geoHeaders(fetchMock, 0)).toEqual([null, null]);
  });

  it("取不到位置照常发出、不带位置头，由后端拒绝", async () => {
    vi.spyOn(navigator.geolocation, "getCurrentPosition").mockImplementation((_success, failure) =>
      failure?.({ code: 2, message: "unavailable" } as GeolocationPositionError));
    const fetchMock = stubFetch();

    await new AdminApi().post("/api/v1/bar/bills/b-1/settle", { paymentMethod: "cash" });

    expect(fetchMock).toHaveBeenCalledTimes(1);
    expect(geoHeaders(fetchMock, 0)).toEqual([null, null]);
  });
});
