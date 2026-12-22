// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

// 第十八批 FJ 段第 852 条：后台右上角本人改密——须填原密码；改成后该账号全部会话作废，退回登录页用新密码重新登录。
vi.mock("./pages/OverviewPage", () => ({ OverviewPage: () => <section data-testid="overview-stub">总控</section> }));

afterEach(() => { vi.unstubAllGlobals(); window.localStorage.clear(); window.history.replaceState({}, "", "/"); });

const CASHIER = { id: "mu-1", username: "收银员甲", accountType: "staff", merchantId: "m-1" };
const CHANGE_PATH = "/api/v1/access/me/password";

function respond(body: unknown, status = 200): Response {
  return new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } });
}

async function mountApp(user: Record<string, unknown>) {
  const bodies: Array<Record<string, unknown>> = [];
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input).split("?")[0]!;
    if (path.endsWith(CHANGE_PATH)) {
      const body = JSON.parse(String(init?.body)) as Record<string, unknown>;
      bodies.push(body);
      return body.old_password === "old-password"
        ? respond({ success: true, code: "OK", data: null })
        : respond({ success: false, code: "PARAM_INVALID", detail_code: "OLD_PASSWORD_INCORRECT", message: "原密码不正确" }, 400);
    }
    if (path.endsWith("/api/v1/access/effective-permissions")) return respond({ success: true, code: "OK", data: { grants: [], denies: [], wildcard: true } });
    if (path.endsWith("/api/v1/security/page-views")) return respond({ success: true, code: "OK", data: { code: "K7MX3PQR" } });
    return respond({ success: true, code: "OK", data: [] });
  }));
  vi.resetModules();
  const { default: AdminApp } = await import("./AdminApp");
  window.localStorage.setItem("admin.session.v1", JSON.stringify({ user, sessionId: "s-1" }));
  window.history.replaceState({}, "", "/admin");
  if (typeof HTMLElement.prototype.scrollTo !== "function") HTMLElement.prototype.scrollTo = () => undefined;
  render(<AdminApp />);
  return bodies;
}

function fill(testId: string, value: string) {
  fireEvent.change(screen.getByTestId(testId), { target: { value } });
}

describe("AdminApp 右上角本人改密", () => {
  it("不足 8 位、两次不一致先拦下；原密码错提示留在弹窗；改成后退回登录页并提示用新密码登录", async () => {
    const bodies = await mountApp(CASHIER);
    await waitFor(() => expect(screen.queryByTestId("admin-change-password")).not.toBeNull());
    fireEvent.click(screen.getByTestId("admin-change-password"));

    fill("change-password-old", "wrong-password");
    fill("change-password-new", "1234567");
    fill("change-password-repeat", "1234567");
    fireEvent.click(screen.getByTestId("change-password-submit"));
    expect(screen.getByTestId("change-password-error").textContent).toContain("不能少于 8 位");
    fill("change-password-new", "new-password");
    fireEvent.click(screen.getByTestId("change-password-submit"));
    expect(screen.getByTestId("change-password-error").textContent).toContain("两次输入的新密码不一致");
    expect(bodies).toHaveLength(0);

    fill("change-password-repeat", "new-password");
    fireEvent.click(screen.getByTestId("change-password-submit"));
    await waitFor(() => expect(screen.getByTestId("change-password-error").textContent).toContain("原密码不正确"));

    fill("change-password-old", "old-password");
    await waitFor(() => expect((screen.getByTestId("change-password-submit") as HTMLButtonElement).className).not.toContain("loading"));
    fireEvent.click(screen.getByTestId("change-password-submit"));
    await waitFor(() => expect(screen.queryByTestId("login-view")).not.toBeNull());
    expect(screen.getByTestId("global-error").textContent).toContain("密码已修改，请用新密码重新登录");
    expect(bodies[1]).toMatchObject({ old_password: "old-password", new_password: "new-password" });
    expect(window.localStorage.getItem("admin.session.v1")).toBeNull();
  });

  it("最高权限凭 U 盘登录、没有密码：不出改密入口", async () => {
    await mountApp({ id: "usr_master_authority", username: "master-authority", accountType: "master_authority" });
    await waitFor(() => expect(screen.queryByTestId("admin-logout")).not.toBeNull());
    expect(screen.queryByTestId("admin-change-password")).toBeNull();
  });
});
