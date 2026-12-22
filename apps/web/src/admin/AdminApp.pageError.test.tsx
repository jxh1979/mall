// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import AdminApp from "./AdminApp";

vi.mock("./pages/OverviewPage", () => ({ OverviewPage: () => <section data-testid="overview-stub">总控</section> }));
// 换版后旧页面点没打开过的菜单：页面代码已不在新目录里，按需加载失败。
vi.mock("./pages/PermissionTemplatesPage", () => { throw new Error("Failed to fetch dynamically imported module"); });

afterEach(() => { vi.unstubAllGlobals(); vi.restoreAllMocks(); window.localStorage.clear(); window.history.replaceState({}, "", "/"); });

describe("第 874 条：页面加载失败", () => {
  it("内容区提示点此刷新、菜单保留，换到别的菜单照常打开", async () => {
    vi.spyOn(console, "error").mockImplementation(() => undefined);
    if (typeof HTMLElement.prototype.scrollTo !== "function") HTMLElement.prototype.scrollTo = () => undefined;
    vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL) => {
      const data = String(input).endsWith("/api/v1/access/effective-permissions") ? { grants: [], denies: [], wildcard: true } : [];
      return new Response(JSON.stringify({ success: true, code: "OK", data }), { status: 200, headers: { "content-type": "application/json" } });
    }));
    window.localStorage.setItem("admin.session.v1", JSON.stringify({ user: { id: "ops-1", username: "ops", accountType: "platform_admin", organizationId: "prj-1" }, sessionId: "session-1" }));
    window.history.replaceState({}, "", "/admin/overview");
    render(<AdminApp />);
    await waitFor(() => expect(screen.queryByTestId("overview-stub")).not.toBeNull());

    fireEvent.click(screen.getByTestId("admin-nav-ADM-ACC-002"));
    await waitFor(() => expect(screen.queryByTestId("admin-page-error")?.textContent).toBe("页面出错，点此刷新"));

    fireEvent.click(screen.getByTestId("admin-nav-ADM-OV-001"));
    await waitFor(() => expect(screen.queryByTestId("overview-stub")).not.toBeNull());
    expect(screen.queryByTestId("admin-page-error")).toBeNull();
  });
});
