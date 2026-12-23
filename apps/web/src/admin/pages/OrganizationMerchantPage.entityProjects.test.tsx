// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { AdminApi } from "../client/adminClient";
import type { AdminUser } from "../types";
import { OrganizationMerchantPage } from "./OrganizationMerchantPage";

// 第 1058 条 1058-R4（BSM「上线前必须指定的工作」：「综合体和各公司的正式资料、哪家公司管哪个综合体」）：公司详情里列已关联的综合体，只有最高权限本人能加。
const MASTER: AdminUser = { id: "usr_master_authority", username: "master-authority", accountType: "platform_admin" };
const STAFF: AdminUser = { id: "u1", username: "admin", accountType: "platform_admin" };

function reply(items: unknown) {
  return Promise.resolve(new Response(JSON.stringify({ success: true, code: "OK", message: "success", data: items }), { status: 200, headers: { "content-type": "application/json" } }));
}

function openCompany(user: AdminUser) {
  const posts: { url: string; body: Record<string, unknown> }[] = [];
  const linked = [{ id: "p-1", name: "东湖综合体" }];
  const page = (items: unknown[]) => reply({ items, page: 1, page_size: 500, total: items.length });
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if (init?.method === "POST") {
      posts.push({ url, body: JSON.parse(String(init.body)) as Record<string, unknown> });
      linked.push({ id: "p-2", name: "南山综合体" });
      return reply({ id: "org-1" });
    }
    if (url.includes("/business-entities/org-1/projects")) return reply([...linked]);
    if (url.includes("/business-entities?")) return page([{ id: "org-1", entity_name: "甲公司", entity_role: "management_company", status: "active" }]);
    if (url.includes("/platform/projects")) return page([{ id: "p-1", name: "东湖综合体" }, { id: "p-2", name: "南山综合体" }]);
    return page([]);
  }));
  render(<OrganizationMerchantPage api={new AdminApi()} user={user} setActionResult={vi.fn()} setGlobalError={vi.fn()}
    effectivePermissions={{ status: "ready", value: { grants: [], denies: [], wildcard: true } }} />);
  return posts;
}

describe("OrganizationMerchantPage 公司管哪些综合体", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("最高权限本人：选综合体、写理由后提交，列表随即多出这一个", async () => {
    const posts = openCompany(MASTER);
    await waitFor(() => expect(screen.getByTestId("organization-entity-row-org-1")).toBeInTheDocument());
    fireEvent.click(screen.getByTestId("organization-entity-row-org-1"));
    await waitFor(() => expect(screen.queryByTestId("business-entity-projects")?.textContent ?? "").toContain("东湖综合体"));
    // 已关联的不再列出来选。
    await waitFor(() => expect(Array.from(screen.getByTestId("business-entity-project-select").querySelectorAll("option"), (option) => option.value)).toEqual(["", "p-2"]));
    fireEvent.click(screen.getByTestId("business-entity-project-add"));
    expect(screen.getByTestId("business-entity-project-error").textContent).toContain("请选择综合体");
    fireEvent.change(screen.getByTestId("business-entity-project-select"), { target: { value: "p-2" } });
    fireEvent.click(screen.getByTestId("business-entity-project-add"));
    expect(screen.getByTestId("business-entity-project-error").textContent).toContain("请填写理由");
    expect(posts).toHaveLength(0);
    fireEvent.change(screen.getByTestId("business-entity-project-reason"), { target: { value: "南山开业" } });
    fireEvent.click(screen.getByTestId("business-entity-project-add"));
    await waitFor(() => expect(screen.getByTestId("business-entity-projects").textContent).toContain("南山综合体"));
    expect(posts).toHaveLength(1);
    expect(posts[0]!.url).toContain("/api/v1/platform/business-entities/org-1/projects");
    expect(posts[0]!.body).toMatchObject({ project_id: "p-2", reason: "南山开业" });
  });

  it("不是最高权限本人：看得到已关联的，没有添加按钮", async () => {
    openCompany(STAFF);
    await waitFor(() => expect(screen.getByTestId("organization-entity-row-org-1")).toBeInTheDocument());
    fireEvent.click(screen.getByTestId("organization-entity-row-org-1"));
    await waitFor(() => expect(screen.queryByTestId("business-entity-projects")?.textContent ?? "").toContain("东湖综合体"));
    expect(screen.queryByTestId("business-entity-project-add")).toBeNull();
  });
});
