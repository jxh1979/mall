// 文件版本：V0.02
import { afterEach, describe, expect, it, vi } from "vitest";
import { DealerPortalApi } from "./dealerPortalClient";

describe("经销门户交付凭证客户端", () => {
  afterEach(() => { vi.unstubAllGlobals(); document.cookie = "XSRF-TOKEN=; Max-Age=0; path=/"; window.localStorage.clear(); });
  it("真实 multipart 保留原文件并携带门户身份与 CSRF，不把文件转成 JSON", async () => {
    document.cookie = "XSRF-TOKEN=proof-csrf; path=/";
    const fetcher = vi.fn().mockResolvedValue(new Response(JSON.stringify({ id: "att_1" }), { status: 200 }));
    vi.stubGlobal("fetch", fetcher);
    const form = new FormData(), file = new File(["receipt"], "签收.png", { type: "image/png" }); form.append("file", file);
    await new DealerPortalApi().postForm("/api/v1/dealer-portal/orders/order_a/delivery-evidence", form);
    const request = fetcher.mock.calls[0]![1] as RequestInit;
    expect(request.body).toBe(form);
    expect((request.headers as Headers).get("content-type")).toBeNull();
    expect((request.headers as Headers).get("x-terminal-type")).toBe("dealer_portal");
    expect((request.headers as Headers).get("x-xsrf-token")).toBe("proof-csrf");
    expect(request.credentials).toBe("include");
  });
  // 第 1313 条：退出要带登录编号，服务端才会作废这次登录的凭证；刷新页面后照样带得上。
  it("退出带上登录时拿到的登录编号，刷新页面后也带；服务端没办成要抛出来", async () => {
    const reply = (status: number, body: unknown) => new Response(JSON.stringify(body), { status });
    const fetcher = vi.fn().mockResolvedValueOnce(reply(200, { code: "OK", data: { session_id: "ses_1", user: { id: "usr_1", username: "dealer_1", account_type: "dealer" } } }))
      .mockResolvedValueOnce(reply(500, { code: "INTERNAL_ERROR", message: "服务出现异常，请稍后重试" }))
      .mockResolvedValueOnce(reply(200, { code: "OK", data: { session_id: "ses_1", status: "logged_out" } }));
    vi.stubGlobal("fetch", fetcher);
    await new DealerPortalApi().login("dealer_1", "Portal#2026");
    const reloaded = new DealerPortalApi();
    await expect(reloaded.logout()).rejects.toThrow("服务出现异常，请稍后重试");
    await reloaded.logout();
    expect([1, 2].map((index) => JSON.parse(String(fetcher.mock.calls[index]![1].body)).session_id)).toEqual(["ses_1", "ses_1"]);
  });
  it("退出时凭证早已失效：按登录过期回登录页；登录密码错不算", async () => {
    const reply = (code: string) => new Response(JSON.stringify({ code: "UNAUTHORIZED", detail_code: code, message: "登录已过期，请重新登录" }), { status: 401 });
    vi.stubGlobal("fetch", vi.fn().mockResolvedValueOnce(reply("INVALID_CREDENTIALS")).mockResolvedValueOnce(reply("AUTH_SESSION_INVALID")));
    const api = new DealerPortalApi(), expired = vi.fn(); api.onSessionExpired = expired;
    await expect(api.login("dealer_1", "wrong")).rejects.toThrow("账号或密码不正确");
    expect(expired).not.toHaveBeenCalled();
    await expect(api.logout()).rejects.toThrow("登录已过期，请重新登录");
    expect(expired).toHaveBeenCalledTimes(1);
  });
  // 第 1312 条（PGM:287、291）
  it("断网说中文，写操作另提示先刷新确认", async () => {
    vi.stubGlobal("fetch", vi.fn().mockRejectedValue(new TypeError("Failed to fetch")));
    const api = new DealerPortalApi();
    await expect(api.get("/api/v1/dealer-portal/orders")).rejects.toThrow(/^网络连接失败，请检查网络后重试$/);
    await expect(api.login("dealer_1", "Portal#2026")).rejects.toThrow(/^网络连接失败，请检查网络后重试$/);
    await expect(api.post("/api/v1/dealer-portal/orders", { lines: [] })).rejects.toThrow(/^网络连接失败，请检查网络后重试。请先刷新确认是否已办成$/);
  });
  it("读取原凭证继续发送受控终端头，不使用绕过门户的裸文件链接", async () => {
    const fetcher = vi.fn().mockResolvedValue(new Response("proof-content", { status: 200, headers: { "content-type": "image/png" } })); vi.stubGlobal("fetch", fetcher);
    const blob = await new DealerPortalApi().readFile("/api/v1/dealer-portal/orders/order_a/delivery-evidence/att_1");
    expect(await blob.text()).toBe("proof-content");
    expect((fetcher.mock.calls[0]![1].headers as Headers).get("x-terminal-type")).toBe("dealer_portal");
  });
});
