// 文件版本：V0.05
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { AccessUsersPage } from "./AccessUsersPage";
import { AdminApi } from "../client/adminClient";
import type { AdminPageProps, EffectivePermissionsState } from "../types";

// 走真实 AdminApi（stub fetch）→ unwrap 转 camelCase → 组件。access 域 snake_case 响应。
const USERS = [
  { id: "u-1", username: "staff_staff_0f8fad5b-d9cb-469f-a165-70867728950e", staff_name: "张三", account_type: "supervisor", status: "active", phone: "13800000001", organization_id: "org-1", merchant_id: "m-1" },
  { id: "u-2", username: "李四", account_type: "sales", status: "disabled", organization_id: "be-1" },
];
const TEMPLATES = [{ id: "tpl-1", template_name: "基础员工", permission_codes: ["a.b"] }];
const ENTITIES = [{ id: "be-1", entity_name: "总部主体" }];
const MERCHANTS = [{ id: "m-1", merchant_name: "商户甲" }];
const PROJECTS = [{ id: "org-1", name: "一号综合体" }];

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
      if (url.includes("business-entities")) return Promise.resolve(envelope(ENTITIES));
      if (url.includes("merchants")) return Promise.resolve(envelope(MERCHANTS));
      if (url.includes("platform/projects")) return Promise.resolve(envelope(PROJECTS));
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
  render(<AccessUsersPage {...fullProps} />);
}

describe("AccessUsersPage 行明细抽屉 + 零英文", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("点员工行 → 抽屉出现且含该行字段值（账号/类型中文/组织显名）", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("access-user-row-u-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("access-user-row-u-1"));
    const drawer = screen.getByTestId("row-detail-drawer");
    expect(drawer.textContent).toContain("员工账号 · 张三（…7728950e）");
    expect(drawer.textContent).toContain("主管");
    expect(drawer.textContent).toContain("一号综合体");
    expect(drawer.textContent).toContain("商户甲");
    expect(drawer.textContent).not.toContain("13800000001");
  });

  it("Esc 关闭抽屉 + 点遮罩关闭", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("access-user-row-u-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("access-user-row-u-1"));
    expect(screen.getByTestId("row-detail-drawer")).toBeTruthy();
    fireEvent.keyDown(window, { key: "Escape" });
    await waitFor(() => expect(screen.queryByTestId("row-detail-drawer")).toBeNull());
    fireEvent.click(screen.getByTestId("access-user-row-u-2"));
    fireEvent.click(screen.getByTestId("row-detail-overlay"));
    await waitFor(() => expect(screen.queryByTestId("row-detail-drawer")).toBeNull());
  });

  it("表格状态/账号类型列为中文，不含原英文枚举", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("access-users-table")).toBeTruthy());
    const text = screen.getByTestId("access-users-table").textContent ?? "";
    expect(text).toContain("主管");
    expect(text).toContain("销售人员");
    expect(text).toMatch(/张三（…7728950e）主管一号综合体商户甲.*李四销售人员总部主体/);
    expect(text).toContain("有效");
    expect(text).toContain("已禁用");
    expect(text).not.toContain("supervisor");
    expect(text).not.toContain("active");
    expect(text).not.toContain("disabled");
  });
});

// M038-001（开通方式中文）、M038-009（初始状态下拉与表格同一套用词）。
describe("M038 员工账号页回归", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("账号详情的开通方式为中文：历史账号 / 后台手动录入（001）", async () => {
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL) => {
      const url = String(input);
      if (url.includes("access/users")) return Promise.resolve(envelope([
        { id: "u-legacy", username: "老账号", account_type: "staff", status: "active", created_via: "legacy" },
        { id: "u-manual", username: "外协甲", account_type: "outsourced_vendor", status: "active", created_via: "manual_admin" },
      ]));
      return Promise.resolve(envelope([]));
    }));
    const props: AdminPageProps = {
      api: new AdminApi("test-token"),
      user: { id: "u1", username: "admin", accountType: "platform_admin" },
      setActionResult: vi.fn(),
      setGlobalError: vi.fn(),
      effectivePermissions: ADMIN_PERMS,
    };
    render(<AccessUsersPage {...props} />);
    await waitFor(() => expect(screen.getByTestId("access-user-row-u-legacy")).toBeTruthy());
    fireEvent.click(screen.getByTestId("access-user-row-u-legacy"));
    expect(screen.getByTestId("row-detail-drawer").textContent).toContain("历史账号");
    expect(screen.getByTestId("row-detail-drawer").textContent).not.toContain("legacy");
    fireEvent.keyDown(window, { key: "Escape" });
    await waitFor(() => expect(screen.queryByTestId("row-detail-drawer")).toBeNull());
    fireEvent.click(screen.getByTestId("access-user-row-u-manual"));
    expect(screen.getByTestId("row-detail-drawer").textContent).toContain("后台手动录入");
    expect(screen.getByTestId("row-detail-drawer").textContent).not.toContain("manual_admin");
  });

  it("新建外部协作账号的初始状态下拉与账号表同一套用词（009）", async () => {
    renderPage();
    await waitFor(() => expect(screen.getByTestId("access-user-create-open")).toBeTruthy());
    fireEvent.click(screen.getByTestId("access-user-create-open"));
    fireEvent.change(screen.getByTestId("access-user-account-type"), { target: { value: "outsourced_vendor" } });
    fireEvent.change(screen.getByTestId("access-user-name"), { target: { value: "vendor-a" } });
    fireEvent.change(screen.getByTestId("access-user-password"), { target: { value: "init-pass" } });
    const status = await waitFor(() => screen.getByTestId("access-user-status") as HTMLSelectElement);
    expect(Array.from(status.options).map((option) => option.textContent)).toEqual(["有效", "待激活", "已禁用"]);
  });
});
// M038-012：新建外部协作账号时账号已落库、套用权限模板被拒——账号照常入表并关弹窗，提示写清「账号已创建；套用权限模板失败」。
describe("M038-012 员工账号页创建后套模板失败", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  it("账号 POST 成功、套模板 403：账号只发一笔且入表，弹窗关闭，提示含「账号已创建」与失败原因；套模板不发写死备注（198-R5）", async () => {
    const posts: string[] = [];
    const applyBodies: string[] = [];
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      if ((init?.method ?? "GET").toUpperCase() === "POST") {
        posts.push(url);
        if (url.includes("/apply")) {
          applyBodies.push(String(init?.body));
          return Promise.resolve(new Response(
            JSON.stringify({ success: false, code: "GRANT_REQUIRES_APPROVAL", message: "以下权限的授予需要审批：[a.b]" }),
            { status: 403, headers: { "content-type": "application/json" } },
          ));
        }
        return Promise.resolve(new Response(
          JSON.stringify({ success: true, code: "OK", message: "success", data: { id: "u-new", username: "vendor-a", account_type: "outsourced_vendor", status: "active", organization_id: "org-1" } }),
          { status: 200, headers: { "content-type": "application/json" } },
        ));
      }
      if (url.includes("permission-templates")) return Promise.resolve(envelope(TEMPLATES));
      if (url.includes("business-entities")) return Promise.resolve(envelope(ENTITIES));
      if (url.includes("merchants")) return Promise.resolve(envelope(MERCHANTS));
      if (url.includes("platform/projects")) return Promise.resolve(envelope(PROJECTS));
      if (url.includes("access/users")) return Promise.resolve(envelope(USERS));
      return Promise.resolve(envelope([]));
    }));
    const props: AdminPageProps = {
      api: new AdminApi("test-token"),
      user: { id: "u1", username: "admin", accountType: "platform_admin" },
      setActionResult: vi.fn(),
      setGlobalError: vi.fn(),
      effectivePermissions: ADMIN_PERMS,
    };
    render(<AccessUsersPage {...props} />);
    await waitFor(() => expect(screen.getByTestId("access-user-row-u-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("access-user-create-open"));
    fireEvent.change(screen.getByTestId("access-user-account-type"), { target: { value: "outsourced_vendor" } });
    fireEvent.change(screen.getByTestId("access-user-name"), { target: { value: "vendor-a" } });
    fireEvent.change(screen.getByTestId("access-user-password"), { target: { value: "init-pass" } });
    fireEvent.change(screen.getByTestId("access-user-org"), { target: { value: "org-1" } });
    // 606-R1：模板下拉默认「暂不赋权」，要套模板须自己选
    await waitFor(() => expect(Array.from((screen.getByTestId("access-user-template") as HTMLSelectElement).options).map((option) => option.value)).toContain("tpl-1"));
    fireEvent.change(screen.getByTestId("access-user-template"), { target: { value: "tpl-1" } });
    fireEvent.click(screen.getByTestId("access-user-flow-next"));
    fireEvent.click(await waitFor(() => screen.getByTestId("access-user-create")));
    await waitFor(() => expect(screen.getByTestId("access-user-row-u-new")).toBeTruthy());
    expect(posts.filter((url) => url.includes("/access/users"))).toHaveLength(1);
    expect(posts.filter((url) => url.includes("/permission-templates/tpl-1/apply"))).toHaveLength(1);
    expect(JSON.parse(applyBodies[0]!)).not.toHaveProperty("operator_note");
    await waitFor(() => expect(screen.queryByTestId("access-user-create")).toBeNull());
    // 606-R1（PGM:287 界面全中文）：失败提示写模板中文名，不写模板编号
    expect(props.setActionResult).toHaveBeenCalledWith(expect.stringMatching(/创建员工：vendor-a.*账号已创建；套用权限模板「基础员工」失败：/));
    expect(props.setActionResult).not.toHaveBeenCalledWith(expect.stringContaining("tpl-1"));
    expect(props.setGlobalError).toHaveBeenLastCalledWith(expect.stringMatching(/\S/));
  });
});

// 第十八批 DK 段第 605 条 605-R1（rules-decided 第 36 条：系统事先知道必被拒的，先变灰并写明该走哪条路；PGM:666；PGM:287 界面全中文）、
// 第 606 条 606-R1（规矩 55：新建外部协作账号弹窗选外审模板时一并填数据起止日期，提交时依次建号、划时段、套模板，三步分别提示成败）。
describe("员工账号页新建外部协作账号：须审批模板预先变灰、外审模板一并划时段（605-R1、606-R1）", () => {
  afterEach(() => {
    vi.unstubAllGlobals();
    vi.restoreAllMocks();
  });

  const APPROVAL_NAME = "查看酒吧商品目录(含内部结算价)";
  const GATED_TEMPLATES = [
    { id: "tpl-a", template_name: "酒吧稽核", status: "active", permission_codes: ["bar.product.view", "a.b"] },
    { id: "tpl-1", template_name: "基础员工", status: "active", permission_codes: ["a.b"] },
    { id: "tpl_auditor_external", template_name: "外部审计模板", status: "active", permission_codes: ["bar.product.view"] },
    { id: "tpl-audit-copy", template_name: "外审只读", status: "active", source_template_id: "tpl_auditor_external", permission_codes: ["a.b"] },
  ];
  const DICTIONARY = [
    { permission_code: "bar.product.view", permission_name: APPROVAL_NAME, requires_approval: true },
    { permission_code: "a.b", permission_name: "普通查看", requires_approval: false },
  ];
  const MASTER = { id: "usr_master_authority", username: "master-authority", accountType: "master_authority" };
  const PLATFORM_ADMIN = { id: "u1", username: "admin", accountType: "platform_admin" };

  function json(status: number, body: unknown): Promise<Response> {
    return Promise.resolve(new Response(JSON.stringify(body), { status, headers: { "content-type": "application/json" } }));
  }

  function renderCreate(user: AdminPageProps["user"], windowFails = false) {
    const writes: Array<{ call: string; body: Record<string, unknown> }> = [];
    vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
      const url = String(input);
      const method = (init?.method ?? "GET").toUpperCase();
      if (method !== "GET") {
        writes.push({ call: `${method} ${new URL(url, "http://localhost").pathname}`, body: JSON.parse(String(init?.body)) as Record<string, unknown> });
        if (url.includes("/audit-data-window")) {
          return windowFails
            ? json(400, { success: false, code: "VALIDATION_FAILED", message: "数据起始日期不能晚于截止日期" })
            : json(200, { success: true, code: "OK", message: "success", data: { user_id: "u-new", data_from: "2026-03-01", data_to: "2026-03-31" } });
        }
        if (url.includes("/apply")) return json(200, { success: true, code: "OK", message: "success", data: {} });
        return json(200, { success: true, code: "OK", message: "success", data: { id: "u-new", username: "vendor-a", account_type: "outsourced_vendor", status: "active", organization_id: "org-1" } });
      }
      if (url.includes("permission-templates")) return Promise.resolve(envelope(GATED_TEMPLATES));
      if (url.includes("access/permissions")) return Promise.resolve(envelope(DICTIONARY));
      if (url.includes("platform/projects")) return Promise.resolve(envelope(PROJECTS));
      if (url.includes("access/users")) return Promise.resolve(envelope(USERS));
      return Promise.resolve(envelope([]));
    }));
    const props: AdminPageProps = { api: new AdminApi("test-token"), user, setActionResult: vi.fn(), setGlobalError: vi.fn(), effectivePermissions: ADMIN_PERMS };
    render(<AccessUsersPage {...props} />);
    return { writes, props };
  }

  async function openVendorForm() {
    await waitFor(() => expect(screen.getByTestId("access-user-row-u-1")).toBeTruthy());
    fireEvent.click(screen.getByTestId("access-user-create-open"));
    fireEvent.change(screen.getByTestId("access-user-account-type"), { target: { value: "outsourced_vendor" } });
    fireEvent.change(screen.getByTestId("access-user-name"), { target: { value: "vendor-a" } });
    fireEvent.change(screen.getByTestId("access-user-password"), { target: { value: "init-pass" } });
    fireEvent.change(screen.getByTestId("access-user-org"), { target: { value: "org-1" } });
  }

  const templateSelect = () => screen.getByTestId("access-user-template") as HTMLSelectElement;
  const option = (value: string) => Array.from(templateSelect().options).find((item) => item.value === value);

  async function chooseTemplateWithWindow(templateId: string, from: string, to: string) {
    await waitFor(() => expect(option(templateId)?.disabled).toBe(false));
    fireEvent.change(templateSelect(), { target: { value: templateId } });
    await waitFor(() => expect(screen.queryByTestId("access-user-window-from")).not.toBeNull());
    fireEvent.change(screen.getByTestId("access-user-window-from"), { target: { value: from } });
    fireEvent.change(screen.getByTestId("access-user-window-to"), { target: { value: to } });
  }

  it("非最高权限：含须审批权限的模板选项变灰并标出中文名，下方写明三条路；有可选的外审复制件时，外审句只点名被变灰的外部审计模板（605-R1、606-R1）", async () => {
    renderCreate(PLATFORM_ADMIN);
    await openVendorForm();
    await waitFor(() => {
      expect(option("tpl-a")?.textContent).toContain(`含须审批权限：${APPROVAL_NAME}`);
      expect(option("tpl-a")?.disabled).toBe(true);
    });
    expect(option("tpl_auditor_external")?.disabled).toBe(true);
    expect(option("tpl-1")?.disabled).toBe(false);
    expect(option("tpl-audit-copy")?.disabled).toBe(false);
    const hint = screen.getByTestId("access-user-template-hint").textContent ?? "";
    expect(hint).toContain("「外部审计模板」不能在此直接套用：须先建号（暂不赋权）并在本页『划定外审数据时段』；");
    expect(hint).not.toContain("外审账号须先建号");
    expect(hint).not.toContain("外审只读");
    expect(hint).toContain("岗位高危权限释放");
    expect(hint).toContain("用户职位");
    expect(hint).toContain("员工单独授予");
    expect(`${hint}${option("tpl-a")?.textContent ?? ""}`).not.toContain("bar.product.view");
  });

  it("最高权限：模板下拉默认「暂不赋权」，含须审批权限的模板照常可选，建号后直接套用（605-R1、606-R1）", async () => {
    const { writes } = renderCreate(MASTER);
    await openVendorForm();
    await waitFor(() => {
      expect(option("tpl-a")?.disabled).toBe(false);
      expect(templateSelect().value).toBe("");
    });
    expect(screen.queryByTestId("access-user-template-hint")).toBeNull();
    fireEvent.change(templateSelect(), { target: { value: "tpl-a" } });
    fireEvent.click(screen.getByTestId("access-user-flow-next"));
    fireEvent.click(await waitFor(() => screen.getByTestId("access-user-create")));
    await waitFor(() => expect(writes.map((write) => write.call)).toEqual([
      "POST /api/v1/access/users",
      "POST /api/v1/access/permission-templates/tpl-a/apply",
    ]));
  });

  it("最高权限选外部审计模板：弹窗多出数据起止日期，提交依次建号、划时段、套模板，结果逐步写清并显示模板中文名（606-R1）", async () => {
    const { writes, props } = renderCreate(MASTER);
    await openVendorForm();
    await chooseTemplateWithWindow("tpl_auditor_external", "2026-03-01", "2026-03-31");
    fireEvent.click(screen.getByTestId("access-user-flow-next"));
    expect(screen.getByTestId("access-user-flow-summary").textContent).toContain("2026-03-01～2026-03-31");
    fireEvent.click(await waitFor(() => screen.getByTestId("access-user-create")));
    await waitFor(() => expect(writes).toHaveLength(3));
    expect(writes.map((write) => write.call)).toEqual([
      "POST /api/v1/access/users",
      "PUT /api/v1/access/users/u-new/audit-data-window",
      "POST /api/v1/access/permission-templates/tpl_auditor_external/apply",
    ]);
    expect(writes[1]!.body).toMatchObject({ data_from: "2026-03-01", data_to: "2026-03-31" });
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalledWith(
      expect.stringContaining("账号已创建；数据时段已划定（2026-03-01～2026-03-31）；已应用权限模板「外部审计模板」")));
    expect(props.setActionResult).not.toHaveBeenCalledWith(expect.stringContaining("tpl_auditor_external"));
  });

  it("非最高权限选外审模板的复制件（不含须审批权限）也一并划时段；划时段失败就不套模板并写明（606-R1）", async () => {
    const { writes, props } = renderCreate(PLATFORM_ADMIN, true);
    await openVendorForm();
    await chooseTemplateWithWindow("tpl-audit-copy", "2026-03-01", "2026-03-31");
    fireEvent.click(screen.getByTestId("access-user-flow-next"));
    fireEvent.click(await waitFor(() => screen.getByTestId("access-user-create")));
    await waitFor(() => expect(props.setActionResult).toHaveBeenCalledWith(
      expect.stringContaining("账号已创建；划定数据时段失败：数据起始日期不能晚于截止日期；未套用权限模板「外审只读」")));
    expect(writes.map((write) => write.call)).toEqual([
      "POST /api/v1/access/users",
      "PUT /api/v1/access/users/u-new/audit-data-window",
    ]);
  });

  it("选外部审计模板但起止日期缺一或起日晚于止日：提交前提示，不发写请求（606-R1）", async () => {
    const { writes } = renderCreate(MASTER);
    await openVendorForm();
    await chooseTemplateWithWindow("tpl_auditor_external", "2026-03-31", "");
    fireEvent.click(screen.getByTestId("access-user-flow-next"));
    expect(screen.getByTestId("access-user-flow-error").textContent).toContain("可查看数据起日与止日");
    fireEvent.change(screen.getByTestId("access-user-window-to"), { target: { value: "2026-03-01" } });
    fireEvent.click(screen.getByTestId("access-user-flow-next"));
    expect(screen.getByTestId("access-user-flow-error").textContent).toContain("起日不能晚于止日");
    expect(screen.queryByTestId("access-user-create")).toBeNull();
    expect(writes).toHaveLength(0);
  });
});
