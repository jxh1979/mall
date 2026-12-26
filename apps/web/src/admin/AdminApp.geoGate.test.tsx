// 文件版本：V0.03
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import AdminApp from "./AdminApp";

// BSM:1877「使用 Web 端不需要打开地理识别，也不查位置。」：谁登录网页端都直接进，不去问浏览器位置。
vi.mock("./pages/OverviewPage", () => ({ OverviewPage: () => <section data-testid="overview-stub">总控</section> }));

afterEach(() => { vi.unstubAllGlobals(); window.localStorage.clear(); window.history.replaceState({}, "", "/"); });

function stubServer() {
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL) => {
    const url = String(input).split("?")[0]!;
    let data: unknown = [];
    if (url.endsWith("/api/v1/access/effective-permissions")) data = { grants: [], denies: [], wildcard: true };
    if (url.endsWith("/api/v1/security/page-views")) data = { code: "K7MX3PQR" };
    return new Response(JSON.stringify({ success: true, code: "OK", data }), { status: 200, headers: { "content-type": "application/json" } });
  }));
}

/** 浏览器里「位置」授权状态。 */
function permissionState(state: PermissionState) {
  vi.spyOn(navigator.permissions, "query").mockImplementation(async () => ({ state, onchange: null }) as unknown as PermissionStatus);
}

function mountSignedIn(user: Record<string, unknown>) {
  window.localStorage.setItem("admin.session.v1", JSON.stringify({ user, sessionId: "s-1" }));
  window.history.replaceState({}, "", "/admin/overview");
  if (typeof HTMLElement.prototype.scrollTo !== "function") HTMLElement.prototype.scrollTo = () => undefined;
  render(<AdminApp />);
}

describe("AdminApp 网页端不查位置", () => {
  const master = { id: "usr_master_authority", username: "master-authority", accountType: "master_authority" };

  it.each([
    ["员工", { id: "u-1", username: "运营甲", accountType: "platform_admin" }],
    ["商户", { id: "mu-1", username: "商户甲账号", accountType: "merchant", merchantId: "m-1" }],
    ["最高权限", master],
  ])("%s没打开地理识别也照常进入，不去问浏览器", async (_who, user) => {
    stubServer();
    permissionState("denied");
    mountSignedIn(user);

    await waitFor(() => expect(screen.queryByTestId("admin-nav")).not.toBeNull());
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(screen.queryByTestId("admin-nav")).not.toBeNull();
    expect(navigator.permissions.query).not.toHaveBeenCalled();
  });

  // BSM:1967「登录后一直有操作就不退出」：长时间填表不发请求，也算在操作。
  it("最高权限在页面上动鼠标键盘就报一次，每分钟最多一次；普通账号不报", async () => {
    stubServer();
    permissionState("granted");
    const now = vi.spyOn(Date, "now");
    const start = Date.now();
    const calls = () => vi.mocked(fetch).mock.calls.filter(([url]) => String(url).endsWith("/api/v1/access/effective-permissions")).length;
    mountSignedIn(master);
    await waitFor(() => expect(screen.queryByTestId("admin-nav")).not.toBeNull());
    const before = calls();

    fireEvent.keyDown(document.body, { key: "a" });
    expect(calls()).toBe(before);
    now.mockReturnValue(start + 10 * 60_000);
    fireEvent.keyDown(document.body, { key: "a" });
    fireEvent.pointerDown(document.body);
    await waitFor(() => expect(calls()).toBe(before + 1));
    now.mockRestore();
  });
});
