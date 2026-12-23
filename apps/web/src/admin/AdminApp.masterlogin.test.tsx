// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { SAMPLE_KEY, SAMPLE_PUBLIC_KEY, verifies } from "../test/masterKeyFixtures";

// 第十八批 ES 段第 750 条 750-R1（BSM:1967、PGM:869，规矩 78、79）：登录页上的最高权限插盘登录，盘插在服务器或插在自己电脑上都能用。
vi.mock("./pages/OverviewPage", () => ({ OverviewPage: () => <section data-testid="overview-stub">总控</section> }));

type Call = { path: string; init: RequestInit | undefined };

const MASTER = { id: "usr_master_authority", username: "master-authority", account_type: "master_authority" };
const KEY_FILE = new File([SAMPLE_KEY], "master_authority.key");

function stubServer(...masterLogins: (() => Response)[]): Call[] {
  const calls: Call[] = [];
  let challenges = 0;
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = new URL(String(input), "http://localhost").pathname;
    calls.push({ path, init });
    if (path === "/api/v1/auth/master/challenge") return json({ challenge: `code-${++challenges}` });
    if (path === "/api/v1/auth/master/login") return (masterLogins.length > 1 ? masterLogins.shift()! : masterLogins[0]!)();
    if (path === "/api/v1/auth/login") return json({ access_token: "", session_id: "s-u", user: { id: "u1", username: "admin", account_type: "platform_admin" } });
    if (path === "/api/v1/access/effective-permissions") return json({ grants: [], denies: [], wildcard: true });
    return json([]);
  }));
  return calls;
}

function json(data: unknown): Response {
  return new Response(JSON.stringify({ success: true, code: "OK", data }), { status: 200, headers: { "content-type": "application/json" } });
}

function refuse(status: number, code: string, detailCode: string, message: string): Response {
  return new Response(JSON.stringify({ success: false, code, detail_code: detailCode, message, data: null }), { status, headers: { "content-type": "application/json" } });
}

const enter = () => json({ access_token: "", session_id: "s-m", user: MASTER });

async function mountLogin(merchantApp = false) {
  vi.resetModules();
  const client = await import("./client/adminClient");
  if (merchantApp) client.configureMerchantAppMode({ tokens: () => null, deviceId: () => null, save: async () => undefined, clearTokens: async () => undefined }, "0.1.0");
  const { default: AdminApp } = await import("./AdminApp");
  window.history.replaceState({}, "", "/admin");
  render(<AdminApp />);
  await waitFor(() => expect(screen.queryByTestId("login-view")).not.toBeNull());
}

const serverButton = () => waitFor(() => { expect(screen.queryByTestId("master-key-server")).not.toBeNull(); return screen.getByTestId("master-key-server"); });
const pickKeyFile = () => fireEvent.change(screen.getByTestId("master-key-file"), { target: { files: [KEY_FILE] } });
const loginBodies = (calls: Call[]) => calls.filter((call) => call.path === "/api/v1/auth/master/login").map((call) => JSON.parse(String(call.init?.body)) as Record<string, string>);

describe("登录页最高权限插盘登录", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    delete (window as { isSecureContext?: boolean }).isSecureContext;
    window.localStorage.clear();
    window.history.replaceState({}, "", "/");
  });

  it("盘插在服务器上：点一下就进后台，请求里没有签名；页面上没有授权码、粘贴、命令", async () => {
    const calls = stubServer(enter);
    await mountLogin();
    const button = await serverButton();
    expect(document.body.textContent).not.toMatch(/授权码|粘贴|sudo|签名/);

    fireEvent.click(button);

    await waitFor(() => expect(screen.queryByTestId("admin-shell")).not.toBeNull());
    expect(loginBodies(calls)).toHaveLength(1);
    expect(loginBodies(calls)[0]).toMatchObject({ challenge: "code-1" });
    expect(loginBodies(calls)[0]).not.toHaveProperty("signature");
    for (const path of ["/api/v1/auth/master/challenge", "/api/v1/auth/master/login"]) {
      expect((calls.find((call) => call.path === path)?.init?.headers as Headers).get("x-terminal-type")).toBe("web");
    }
    expect(JSON.parse(window.localStorage.getItem("admin.session.v1") ?? "{}")).toMatchObject({ user: { id: "usr_master_authority" }, sessionId: "s-m" });
  });

  it("盘插在自己电脑上：选盘里的钥匙文件就进后台，带的是签名、不带私钥", async () => {
    const calls = stubServer(enter);
    await mountLogin();
    await serverButton();

    pickKeyFile();

    await waitFor(() => expect(screen.queryByTestId("admin-shell")).not.toBeNull());
    const body = loginBodies(calls)[0]!;
    expect(await verifies(SAMPLE_PUBLIC_KEY, "code-1", body.signature!)).toBe(true);
    expect(calls.map((call) => String(call.init?.body ?? "")).join()).not.toContain(SAMPLE_KEY.split("\n")[1]);
  });

  it("没通过时原样显示后端提示；再选同一个文件会重新取挑战、重新登录", async () => {
    const calls = stubServer(() => refuse(401, "UNAUTHORIZED", "MASTER_SIGNATURE_INVALID", "这不是当前有效的授权 U 盘"), enter);
    await mountLogin();
    await serverButton();
    // 浏览器对同一路径第二次选择不触发事件，选完必须把文件框清空。
    const cleared = vi.fn();
    Object.defineProperty(screen.getByTestId("master-key-file"), "value", { configurable: true, get: () => "", set: cleared });

    pickKeyFile();
    await waitFor(() => expect(screen.queryByTestId("master-key-error")?.textContent).toBe("这不是当前有效的授权 U 盘"));
    expect(cleared).toHaveBeenCalledWith("");
    expect(screen.queryByTestId("admin-shell")).toBeNull();

    await waitFor(() => expect((screen.getByTestId("master-key-file") as HTMLInputElement).disabled).toBe(false));
    pickKeyFile();
    await waitFor(() => expect(screen.queryByTestId("admin-shell")).not.toBeNull());
    expect(loginBodies(calls).map((body) => body.challenge)).toEqual(["code-1", "code-2"]);
  });

  it("服务器上没插盘：原样显示后端提示", async () => {
    const message = "服务器上没有插着当前有效的授权 U 盘；盘插在这台电脑上的，请选择盘里的钥匙文件";
    stubServer(() => refuse(409, "STATE_CONFLICT", "MASTER_KEY_NOT_ON_SERVER", message));
    await mountLogin();
    fireEvent.click(await serverButton());
    await waitFor(() => expect(screen.queryByTestId("master-key-error")?.textContent).toBe(message));
  });

  it("选的不是钥匙文件：就地提示，不发请求", async () => {
    const calls = stubServer(enter);
    await mountLogin();
    await serverButton();
    fireEvent.change(screen.getByTestId("master-key-file"), { target: { files: [new File(["x"], "a.key")] } });
    await waitFor(() => expect(screen.queryByTestId("master-key-error")?.textContent).toBe("选的不是能用的钥匙文件；以前带口令做的盘要重做"));
    expect(calls).toHaveLength(0);
  });

  it("不是用 https 打开的：两种插法都提示换网址，一个请求都不发", async () => {
    const calls = stubServer(enter);
    await mountLogin();
    const button = await serverButton();
    Object.defineProperty(window, "isSecureContext", { configurable: true, value: false });

    fireEvent.click(button);
    await waitFor(() => expect(screen.queryByTestId("master-key-error")?.textContent).toBe("请用 https 开头的网址打开后台"));
    await waitFor(() => expect((screen.getByTestId("master-key-file") as HTMLInputElement).disabled).toBe(false));
    pickKeyFile();
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(screen.queryByTestId("master-key-error")?.textContent).toBe("请用 https 开头的网址打开后台");
    expect(calls).toHaveLength(0);
  });

  it("商户手机应用里不显示", async () => {
    stubServer(enter);
    await mountLogin(true);
    expect(screen.queryByTestId("master-key-access")).toBeNull();
  });
});

// 第 752 条 752-R2（PGM:868「系统按周期向最高权限本人弹窗提醒更新钥匙」）：只有最高权限本人进后台才取提醒。
describe("钥匙更新提醒只给最高权限本人", () => {
  afterEach(() => { vi.unstubAllGlobals(); window.localStorage.clear(); window.history.replaceState({}, "", "/"); });

  it("最高权限登录后读取提醒", async () => {
    const calls = stubServer(enter);
    await mountLogin();
    fireEvent.click(await serverButton());
    await waitFor(() => expect(calls.map((call) => call.path)).toContain("/api/v1/access/master-key"));
  });

  it("普通管理员登录不读取", async () => {
    const calls = stubServer(enter);
    await mountLogin();
    fireEvent.click(screen.getByTestId("login-submit"));
    await waitFor(() => expect(screen.queryByTestId("admin-shell")).not.toBeNull());
    await waitFor(() => expect(screen.queryByTestId("overview-stub")).not.toBeNull());
    expect(calls.map((call) => call.path)).not.toContain("/api/v1/access/master-key");
  });
});
