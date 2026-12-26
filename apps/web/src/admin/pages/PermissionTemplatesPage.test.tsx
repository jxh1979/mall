import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { PermissionTemplatesPage } from "./PermissionTemplatesPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

const TEMPLATES = [
  { id: "tpl-1", template_name: "基础员工", template_type: "base", status: "active", permission_codes: ["access.user.manage", "finance.view"] },
  { id: "tpl-2", template_name: "临时提权", template_type: "temporary", status: "inactive", valid_until: "2026-08-01T00:00:00Z", single_use: true, permission_codes: ["access.role.assign"] },
];
const PERMISSIONS = [
  { permission_code: "access.user.manage", permission_name: "管理员工", domain: "access" },
  { permission_code: "finance.view", permission_name: "查看财务", domain: "finance" },
];
const USERS = [{ id: "u-1", username: "staff_staff_0f8fad5b-d9cb-469f-a165-70867728950e", staff_name: "张三", account_type: "staff", status: "active" }];

function envelope(items: unknown[]): Response {
  return new Response(
    JSON.stringify({ success: true, code: "OK", message: "success", data: { items, page: 1, page_size: 50, total: items.length } }),
    { status: 200, headers: { "content-type": "application/json" } },
  );
}

function makeApi(): AdminApi {
  vi.stubGlobal(
    "fetch",
    vi.fn().mockImplementation((input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes("permission-templates")) return Promise.resolve(envelope(TEMPLATES));
      if (url.includes("access/permissions")) return Promise.resolve(envelope(PERMISSIONS));
      if (url.includes("access/users")) return Promise.resolve(envelope(USERS));
      return Promise.resolve(envelope([]));
    }),
  );
  return new AdminApi("test-token");
}

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

function renderPage() {
  const fullProps: AdminPageProps = {
    api: makeApi(),
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS,
  };
  render(<PermissionTemplatesPage {...fullProps} />);
}

describe("PermissionTemplatesPage 行明细抽屉 + 零英文", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("点模板行 → 抽屉出现且含该模板字段（类型中文/有效性/权限点）", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("permission-template-row-tpl-2")).toBeTruthy());
    fireEvent.click(screen.getByTestId("permission-template-row-tpl-2"));
    const drawer = screen.getByTestId("row-detail-drawer");
    expect(drawer.textContent).toContain("临时提权");
    expect(drawer.textContent).toContain("临时模板");
    expect(drawer.textContent).toContain("单次有效");
    expect(drawer.textContent).toContain("access.role.assign");
    expect(drawer.textContent).not.toContain("temporary");
  });

  it("点模板行第一格单选不误触抽屉（stopPropagation）", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("permission-template-select-tpl-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("permission-template-select-tpl-1"));
    expect(screen.queryByTestId("row-detail-drawer")).toBeNull();
  });

  it("Esc 关闭抽屉", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("permission-template-row-tpl-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("permission-template-row-tpl-1"));
    expect(screen.getByTestId("row-detail-drawer")).toBeTruthy();
    fireEvent.keyDown(window, { key: "Escape" });
    await waitFor(() => expect(screen.queryByTestId("row-detail-drawer")).toBeNull());
  });

  it("模板表类型/状态列为中文，不含原英文枚举 base/temporary/inactive", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("permission-templates-table")).toBeTruthy());
    const text = screen.getByTestId("permission-templates-table").textContent ?? "";
    expect(text).toContain("基础模板");
    expect(text).toContain("临时模板");
    expect(text).toContain("有效");
    expect(text).toContain("未激活");
    expect(text).not.toContain("temporary");
    expect(text).not.toContain("inactive");
  });
});

// M038-001（模板类型中文；M001-F20 起模板只有基础模板（角色级）与临时模板两种）、M038-006（编辑保存的时间往返）。
describe("M038 权限模板页回归", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.unstubAllEnvs();
  });

  const TIMED = [
    { id: "tpl-role", template_name: "平台管理员模板", template_type: "base", status: "active", permission_codes: ["access.user.manage"],
      valid_from: "2026-06-14T00:00:00Z", valid_until: "2026-06-15T00:00:00Z" },
  ];

  it("基础模板显示为「基础模板（角色级）」，两个类型下拉只有基础模板（角色级）与临时模板（001 / M001-F20）", async () => {
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes("permission-templates")) return Promise.resolve(envelope(TIMED));
      if (url.includes("access/permissions")) return Promise.resolve(envelope(PERMISSIONS));
      if (url.includes("access/users")) return Promise.resolve(envelope(USERS));
      return Promise.resolve(envelope([]));
    }));
    const props: AdminPageProps = { api: new AdminApi("test-token"), user: { id: "u1", username: "admin", accountType: "platform_admin" },
      setActionResult: vi.fn(), setGlobalError: vi.fn(), effectivePermissions: ADMIN_PERMS };
    render(<PermissionTemplatesPage {...props} />);
    await waitFor(() => expect(screen.getByTestId("permission-template-row-tpl-role")).toBeTruthy());
    const cells = screen.getByTestId("permission-template-row-tpl-role").querySelectorAll("td");
    expect(cells[2]?.textContent).toBe("基础模板（角色级）");
    const editType = screen.getByTestId("permission-template-edit-type") as HTMLSelectElement;
    await waitFor(() => expect(editType.value).toBe("base"));
    expect(Array.from(editType.options).map((option) => option.value)).toEqual(["base", "temporary"]);
    expect(Array.from(editType.options).map((option) => option.textContent)).toEqual(["基础模板（角色级）", "临时模板"]);
    fireEvent.click(screen.getByTestId("permission-template-create-open"));
    const createType = screen.getByTestId("permission-template-type") as HTMLSelectElement;
    expect(Array.from(createType.options).map((option) => option.value)).toEqual(["base", "temporary"]);
    expect(Array.from(createType.options).map((option) => option.textContent)).toEqual(["基础模板（角色级）", "临时模板"]);
  });

  it("北京时间下选中带生效/截止时间的模板原样保存，发出的仍是同一时刻（006）", async () => {
    vi.stubEnv("TZ", "Asia/Shanghai");
    expect(new Date("2026-06-14T00:00:00Z").getHours()).toBe(8); // 时区确已生效，否则本用例无意义
    let putBody: Record<string, unknown> | null = null;
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if ((init?.method ?? "GET").toUpperCase() === "PUT" && url.includes("/permission-templates/tpl-role")) {
        putBody = JSON.parse(String(init?.body));
        return Promise.resolve(new Response(JSON.stringify({ success: true, code: "OK", message: "success", data: { id: "tpl-role" } }),
          { status: 200, headers: { "content-type": "application/json" } }));
      }
      if (url.includes("permission-templates")) return Promise.resolve(envelope(TIMED));
      if (url.includes("access/permissions")) return Promise.resolve(envelope(PERMISSIONS));
      if (url.includes("access/users")) return Promise.resolve(envelope(USERS));
      return Promise.resolve(envelope([]));
    }));
    const props: AdminPageProps = { api: new AdminApi("test-token"), user: { id: "u1", username: "admin", accountType: "platform_admin" },
      setActionResult: vi.fn(), setGlobalError: vi.fn(), effectivePermissions: ADMIN_PERMS };
    render(<PermissionTemplatesPage {...props} />);
    await waitFor(() => expect((screen.getByTestId("permission-template-edit-valid-from") as HTMLInputElement).value).toBe("2026-06-14T08:00"));
    expect((screen.getByTestId("permission-template-edit-valid-until") as HTMLInputElement).value).toBe("2026-06-15T08:00");
    fireEvent.click(screen.getByTestId("permission-template-update"));
    await waitFor(() => expect(putBody).toBeTruthy());
    expect(new Date(String(putBody!.valid_from)).getTime()).toBe(new Date("2026-06-14T00:00:00Z").getTime());
    expect(new Date(String(putBody!.valid_until)).getTime()).toBe(new Date("2026-06-15T00:00:00Z").getTime());
    expect(putBody).not.toHaveProperty("data_scope"); // M001-F25：修改不写死数据范围
  });

  // M001-F18（控制席 2026-10-02 裁定）：输入框只到分钟；选中带秒的模板、不改时间直接保存，请求里的生效 / 截止与原值逐字一致，
  // 不因按分钟回填而截短（截短会把生效判为放宽而 409、把截止判为收窄而给在用员工写无实义的改前改后留痕）。
  it("选中带秒的模板、不改时间保存，请求里的生效与截止时间与原值逐字一致（M001-F18）；不发来源模板编号（198-R5）", async () => {
    vi.stubEnv("TZ", "Asia/Shanghai");
    const seconds = [{ ...TIMED[0], id: "tpl-seconds", valid_from: "2026-06-14T00:00:30Z", valid_until: "2026-06-15T00:00:45Z", source_template_id: "tpl-origin" }];
    let putBody: Record<string, unknown> | null = null;
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if ((init?.method ?? "GET").toUpperCase() === "PUT" && url.includes("/permission-templates/tpl-seconds")) {
        putBody = JSON.parse(String(init?.body));
        return Promise.resolve(new Response(JSON.stringify({ success: true, code: "OK", message: "success", data: { id: "tpl-seconds" } }),
          { status: 200, headers: { "content-type": "application/json" } }));
      }
      if (url.includes("permission-templates")) return Promise.resolve(envelope(seconds));
      if (url.includes("access/permissions")) return Promise.resolve(envelope(PERMISSIONS));
      if (url.includes("access/users")) return Promise.resolve(envelope(USERS));
      return Promise.resolve(envelope([]));
    }));
    const props: AdminPageProps = { api: new AdminApi("test-token"), user: { id: "u1", username: "admin", accountType: "platform_admin" },
      setActionResult: vi.fn(), setGlobalError: vi.fn(), effectivePermissions: ADMIN_PERMS };
    render(<PermissionTemplatesPage {...props} />);
    await waitFor(() => expect((screen.getByTestId("permission-template-edit-valid-from") as HTMLInputElement).value).toBe("2026-06-14T08:00"));
    expect((screen.getByTestId("permission-template-edit-valid-until") as HTMLInputElement).value).toBe("2026-06-15T08:00");
    fireEvent.click(screen.getByTestId("permission-template-update"));
    await waitFor(() => expect(putBody).toBeTruthy());
    expect(putBody!.valid_from).toBe("2026-06-14T00:00:30Z");
    expect(putBody!.valid_until).toBe("2026-06-15T00:00:45Z");
    expect(putBody).not.toHaveProperty("source_template_id"); // 198-R5：修改入口取库内原来源，不读请求里的来源模板
  });
});

// M038-011：复制模板、应用模板提交未完成时再次点击不发第二笔，按钮置为禁用。
describe("M038-011 权限模板页复制/应用防连点", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  function renderPending() {
    const posts: string[] = [];
    const bodies: string[] = [];
    let release: (value: Response) => void = () => undefined;
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if ((init?.method ?? "GET").toUpperCase() === "POST") {
        posts.push(url);
        bodies.push(String(init?.body ?? ""));
        return new Promise<Response>((resolve) => { release = resolve; });
      }
      if (url.includes("permission-templates")) return Promise.resolve(envelope(TEMPLATES));
      if (url.includes("access/permissions")) return Promise.resolve(envelope(PERMISSIONS));
      if (url.includes("access/users")) return Promise.resolve(envelope(USERS));
      return Promise.resolve(envelope([]));
    }));
    const props: AdminPageProps = { api: new AdminApi("test-token"), user: { id: "u1", username: "admin", accountType: "platform_admin" },
      setActionResult: vi.fn(), setGlobalError: vi.fn(), effectivePermissions: ADMIN_PERMS };
    render(<PermissionTemplatesPage {...props} />);
    const ok = () => release(new Response(JSON.stringify({ success: true, code: "OK", message: "success", data: { id: "tpl-copy" } }),
      { status: 200, headers: { "content-type": "application/json" } }));
    return { posts, bodies, ok, props };
  }

  it("连点两次「复制模板」只发一笔，提交中按钮禁用，完成后恢复；复制请求不带模板类型（M001-F19/F20：复制出的是新模板，未填项沿用源模板）", async () => {
    const { posts, bodies, ok } = renderPending();
    await waitFor(() => expect((screen.getByTestId("permission-template-copy") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("permission-template-copy"));
    fireEvent.click(screen.getByTestId("permission-template-copy"));
    await waitFor(() => expect(posts).toHaveLength(1));
    expect(posts[0]).toContain("/permission-templates/tpl-1/copy");
    expect(bodies[0]).not.toMatch(/template_?type/i);
    await waitFor(() => expect((screen.getByTestId("permission-template-copy") as HTMLButtonElement).disabled).toBe(true));
    expect((screen.getByTestId("permission-template-apply") as HTMLButtonElement).disabled).toBe(true);
    ok();
    await waitFor(() => expect((screen.getByTestId("permission-template-copy") as HTMLButtonElement).disabled).toBe(false));
    expect(posts.filter((url) => url.includes("/copy"))).toHaveLength(1);
  });

  it("连点两次「应用模板」并都确认，只发一笔", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const { posts, ok } = renderPending();
    await waitFor(() => expect((screen.getByTestId("permission-template-apply") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.change(screen.getByTestId("permission-template-target-users"), { target: { value: "u-1" } });
    fireEvent.click(screen.getByTestId("permission-template-apply"));
    fireEvent.click(screen.getByTestId("permission-template-apply"));
    await waitFor(() => expect(posts).toHaveLength(1));
    expect(posts[0]).toContain("/permission-templates/tpl-1/apply");
    await waitFor(() => expect((screen.getByTestId("permission-template-apply") as HTMLButtonElement).disabled).toBe(true));
    ok();
    await waitFor(() => expect((screen.getByTestId("permission-template-apply") as HTMLButtonElement).disabled).toBe(false));
    expect(posts.filter((url) => url.includes("/apply"))).toHaveLength(1);
  });

  // M001-F21：套用方式只用契约闭集里的取值——不勾单次发 append，勾选单次发 single_use。
  it("应用模板发出的套用方式在契约闭集内：默认 append，勾选单次为 single_use（M001-F21）；不发写死备注（198-R5）", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const { bodies, ok, props } = renderPending();
    // 第 125 条：表单回填在被动 effect 里，等回填值出现（或复位）后再操作，否则补跑的 effect 会把勾选冲掉。
    // 先等首次回填（模板名回填为「基础员工」）再勾「单次有效」。
    await waitFor(() => {
      expect((screen.getByTestId("permission-template-edit-name") as HTMLInputElement).value).toBe("基础员工");
      expect((screen.getByTestId("permission-template-apply") as HTMLButtonElement).disabled).toBe(false);
    }, { timeout: 5000 });
    fireEvent.change(screen.getByTestId("permission-template-target-users"), { target: { value: "u-1" } });
    fireEvent.click(screen.getByTestId("permission-template-edit-single-use"));
    fireEvent.click(screen.getByTestId("permission-template-apply"));
    await waitFor(() => expect(bodies).toHaveLength(1));
    expect(JSON.parse(bodies[0]!).mode).toBe("single_use");
    expect(JSON.parse(bodies[0]!)).not.toHaveProperty("operator_note");
    ok();
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalledWith("单次有效临时模板已应用：基础员工，目标账号 张三（…7728950e）"));
    // 应用后重读，回填 effect 按模板 tpl-1（非单次）把勾选复位；复位即说明重读后的回填已执行，再点第二笔。
    await waitFor(() => {
      expect((screen.getByTestId("permission-template-edit-single-use") as HTMLInputElement).checked).toBe(false);
      expect((screen.getByTestId("permission-template-apply") as HTMLButtonElement).disabled).toBe(false);
    }, { timeout: 5000 });
    fireEvent.click(screen.getByTestId("permission-template-apply"));
    await waitFor(() => expect(bodies).toHaveLength(2));
    expect(JSON.parse(bodies[1]!).mode).toBe("append");
    expect(JSON.parse(bodies[1]!)).not.toHaveProperty("operator_note");
    expect(bodies.map((body) => JSON.parse(body).mode).every((mode: string) => ["append", "merge", "single_use"].includes(mode))).toBe(true);
    ok();
  });
});

// 第十八批 AP 段第 229 条 229-R10②（PGM:899）：套模板目标员工不预填、不在员工列表到达后自动换成第一人；空着点应用不发请求。
describe("PermissionTemplatesPage 套模板目标员工不预填（第 229 条）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it("员工列表加载后目标员工仍为空，空时点应用不发请求并提示", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    renderPage();
    await waitFor(() => expect((screen.getByTestId("permission-template-edit-name") as HTMLInputElement).value).toBe("基础员工"));
    await waitFor(() => expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).includes("access/users"))).toBe(true));
    expect((screen.getByTestId("permission-template-target-users") as HTMLInputElement).value).toBe("");
    fireEvent.click(screen.getByTestId("permission-template-apply"));
    expect(screen.getByTestId("permission-templates-error").textContent).toBe("至少选择一名目标员工。");
    expect(vi.mocked(fetch).mock.calls.some(([, init]) => (init as RequestInit | undefined)?.method === "POST")).toBe(false);
  });
});

// 第十八批 DK 段第 605 条 605-R1（rules-decided 第 36 条：系统事先知道必被拒的，先变灰并写明该走哪条路；PGM:666；PGM:287 界面全中文）：
// 非最高权限选中含须审批权限的模板，「应用模板」先变灰，写明含哪些须审批权限（中文名）与三条路；外审模板先提示划时段；最高权限照旧直接套。
describe("PermissionTemplatesPage 含须审批权限的模板预先变灰（605-R1）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  const APPROVAL_NAME = "查看酒吧商品目录(含内部结算价)";
  const GATED_TEMPLATES = [
    { id: "tpl-a", template_name: "酒吧稽核", template_type: "base", status: "active", permission_codes: ["bar.product.view", "finance.view"] },
    { id: "tpl-b", template_name: "财务查看", template_type: "base", status: "active", permission_codes: ["finance.view"] },
    { id: "tpl_auditor_external", template_name: "外部审计模板", template_type: "base", status: "active", permission_codes: ["bar.product.view"] },
  ];
  const GATED_PERMISSIONS = [
    ...PERMISSIONS,
    { permission_code: "bar.product.view", permission_name: APPROVAL_NAME, domain: "bar", requires_approval: true },
  ];
  const PLATFORM_ADMIN = { id: "u1", username: "admin", accountType: "platform_admin" };
  const MASTER = { id: "usr_master_authority", username: "master-authority", accountType: "master_authority" };

  function renderGated(user: AdminPageProps["user"] = PLATFORM_ADMIN, effectivePermissions: EffectivePermissionsState = ADMIN_PERMS) {
    const bodies: string[] = [];
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if ((init?.method ?? "GET").toUpperCase() === "POST") {
        bodies.push(String(init?.body));
        return Promise.resolve(new Response(JSON.stringify({ success: true, code: "OK", message: "success", data: {} }),
          { status: 200, headers: { "content-type": "application/json" } }));
      }
      if (url.includes("permission-templates")) return Promise.resolve(envelope(GATED_TEMPLATES));
      if (url.includes("access/permissions")) return Promise.resolve(envelope(GATED_PERMISSIONS));
      if (url.includes("access/users")) return Promise.resolve(envelope(USERS));
      return Promise.resolve(envelope([]));
    }));
    const props: AdminPageProps = { api: new AdminApi("test-token"), user, setActionResult: vi.fn(), setGlobalError: vi.fn(), effectivePermissions };
    render(<PermissionTemplatesPage {...props} />);
    return bodies;
  }

  const hint = () => screen.queryByTestId("permission-template-apply-approval-hint")?.textContent ?? "";
  const applyButton = () => screen.getByTestId("permission-template-apply") as HTMLButtonElement;
  const editName = () => (screen.getByTestId("permission-template-edit-name") as HTMLInputElement).value;

  it("非最高权限选中含须审批权限的模板：提示写中文名与三条路，「应用模板」变灰", async () => {
    renderGated();
    await waitFor(() => {
      expect(editName()).toBe("酒吧稽核");
      expect(hint()).toContain(APPROVAL_NAME);
    });
    expect(hint()).toContain("定岗");
    expect(hint()).toContain("岗位高危权限释放");
    expect(hint()).toContain("用户职位");
    expect(hint()).toContain("员工单独授予");
    expect(hint()).not.toContain("bar.product.view");
    expect(applyButton().disabled).toBe(true);
  });

  it("同一账号改选不含须审批权限的模板：没有提示，照常应用", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const bodies = renderGated();
    await waitFor(() => expect(hint()).toContain(APPROVAL_NAME));
    fireEvent.click(screen.getByTestId("permission-template-select-tpl-b"));
    await waitFor(() => {
      expect(editName()).toBe("财务查看");
      expect(applyButton().disabled).toBe(false);
    });
    expect(hint()).toBe("");
    fireEvent.change(screen.getByTestId("permission-template-target-users"), { target: { value: "u-1" } });
    fireEvent.click(applyButton());
    await waitFor(() => expect(bodies).toHaveLength(1));
  });

  it("最高权限选中含须审批权限的模板：不变灰，照旧直接套", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const bodies = renderGated(MASTER);
    await waitFor(() => {
      expect(editName()).toBe("酒吧稽核");
      expect(applyButton().disabled).toBe(false);
    });
    expect(hint()).toBe("");
    fireEvent.change(screen.getByTestId("permission-template-target-users"), { target: { value: "u-1" } });
    fireEvent.click(applyButton());
    await waitFor(() => expect(bodies).toHaveLength(1));
    expect(JSON.parse(bodies[0]!).target_user_ids).toEqual(["u-1"]);
    expect(JSON.parse(bodies[0]!).mode).toBe("append");
  });

  it("非最高权限选中外部审计模板：提示先写须先划定外审数据时段，再接三条路", async () => {
    renderGated();
    await waitFor(() => expect(hint()).toContain(APPROVAL_NAME));
    fireEvent.click(screen.getByTestId("permission-template-select-tpl_auditor_external"));
    await waitFor(() => expect(hint().startsWith("外审账号须先在员工账号页『划定外审数据时段』")).toBe(true));
    expect(hint()).toContain("员工单独授予");
    expect(applyButton().disabled).toBe(true);
  });

  it("没有 access.permission.view 读不到权限字典：没有提示，「应用模板」照常可点（现状）", async () => {
    renderGated(PLATFORM_ADMIN, { status: "ready", value: {
      grants: ["access.permission_template.view", "access.permission_template.apply", "access.user.view"], denies: [], wildcard: false } });
    await waitFor(() => {
      expect(editName()).toBe("酒吧稽核");
      expect(applyButton().disabled).toBe(false);
    });
    expect(hint()).toBe("");
    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).includes("access/permissions"))).toBe(false);
  });
});

// 第十八批 EK 段第 684 条 684-R2（rules-decided 第 36 条；PGM:682 外审「只能查看、不能修改任何业务数据」）与第 481 条 481-R7（最高权限改模板，同岗待审的随之生效）。
describe("PermissionTemplatesPage 外审目标预先变灰、最高权限改模板先说明（684-R2、481-R7）", () => {
  afterEach(() => vi.unstubAllGlobals());

  const AUDIT_TEMPLATES = [
    { id: "tpl-draft", template_name: "合同起草", template_type: "base", status: "active", permission_codes: ["contract.draft.manage", "finance.view"] },
    { id: "tpl-view", template_name: "财务查看", template_type: "base", status: "active", permission_codes: ["finance.view"] },
  ];
  const AUDIT_PERMISSIONS = [...PERMISSIONS, { permission_code: "contract.draft.manage", permission_name: "起草合同条款", domain: "contract" }];
  const AUDIT_USERS = [...USERS, { id: "u-audit", username: "waishen-a", staff_name: "外审甲", account_type: "outsourced_vendor", status: "active" }];
  const PLATFORM_ADMIN = { id: "u1", username: "admin", accountType: "platform_admin" };
  const MASTER = { id: "usr_master_authority", username: "master-authority", accountType: "master_authority" };
  const FOLLOW_UP = "改动权限后，同岗原来待审批、被驳回的须审批权限会随之生效；只改名称不影响。";

  async function openPage(user: AdminPageProps["user"]) {
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes("audit-data-windows")) {
        return Promise.resolve(envelope([{ user_id: "u-audit", data_from: "2026-01-01", data_to: "2026-12-31", external_audit: true }]));
      }
      if (url.includes("permission-templates")) return Promise.resolve(envelope(AUDIT_TEMPLATES));
      if (url.includes("access/permissions")) return Promise.resolve(envelope(AUDIT_PERMISSIONS));
      if (url.includes("access/users")) return Promise.resolve(envelope(AUDIT_USERS));
      return Promise.resolve(envelope([]));
    }));
    const props: AdminPageProps = { api: new AdminApi("test-token"), user, setActionResult: vi.fn(), setGlobalError: vi.fn(), effectivePermissions: ADMIN_PERMS };
    render(<PermissionTemplatesPage {...props} />);
    await waitFor(() => expect((screen.getByTestId("permission-template-edit-name") as HTMLInputElement).value).toBe("合同起草"));
  }
  const applyButton = () => screen.getByTestId("permission-template-apply") as HTMLButtonElement;
  const auditHint = () => screen.queryByTestId("permission-template-apply-audit-hint")?.textContent ?? "";
  const targets = (...ids: string[]) => {
    const box = screen.getByTestId("permission-template-target-users") as HTMLSelectElement;
    for (const option of Array.from(box.options)) option.selected = ids.includes(option.value);
    fireEvent.change(box);
  };

  it.each([PLATFORM_ADMIN, MASTER])("$username：目标里有外审账号、模板含修改类权限，「应用模板」变灰并写出账号与权限中文名；换成纯查看模板可点", async (user: AdminPageProps["user"]) => {
    await openPage(user);
    expect(Array.from((screen.getByTestId("permission-template-target-users") as HTMLSelectElement).options).map((option) => option.text)).toEqual(["张三（…7728950e）", "外审甲（waishen-a）"]);
    targets("u-1", "u-audit");
    await waitFor(() => expect(applyButton().disabled).toBe(true));
    expect(auditHint()).toContain("外审账号只能查看");
    expect(auditHint()).toContain("外审甲（waishen-a）（起草合同条款）");
    expect(auditHint()).not.toContain("张三");
    fireEvent.click(screen.getByTestId("permission-template-select-tpl-view"));
    await waitFor(() => expect(applyButton().disabled).toBe(false));
    expect(auditHint()).toBe("");
  });

  it("目标不含外审账号：含修改类权限的模板照常可点", async () => {
    await openPage(PLATFORM_ADMIN);
    targets("u-1");
    expect(applyButton().disabled).toBe(false);
    expect(auditHint()).toBe("");
  });

  it("最高权限「保存修改」旁先写明同岗待审、被驳回的会随之生效；平台管理员没有这句", async () => {
    await openPage(MASTER);
    await waitFor(() => expect(screen.queryByText(FOLLOW_UP)).not.toBeNull());
    cleanup();
    await openPage(PLATFORM_ADMIN);
    expect(screen.queryByText(FOLLOW_UP)).toBeNull();
  });
});
