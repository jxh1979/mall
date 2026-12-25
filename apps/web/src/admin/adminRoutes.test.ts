// 文件版本：V0.05
import { describe, expect, it } from "vitest";

import { accountFormOf, adminRoutes, routeAllowsAccountForm } from "./adminRoutes";

const permissionsByPage = Object.fromEntries(
  adminRoutes.map((route) => [route.pageId, route.requiredPermissions]),
);

describe("adminRoutes canonical permissions", () => {
  it("allows either payroll or tax maintenance authorization to enter tax versions", () => {
    const required = permissionsByPage["ADM-STF-003"] ?? [];
    for (const permission of ["staff.payroll.manage", "staff.tax_bracket.manage"]) {
      expect(required.some((item) => item === permission)).toBe(true);
    }
    expect(required.some((item) => item === "staff.profile.view")).toBe(false);
  });
  it("uses backend/OpenAPI canonical permission codes for high-risk admin entries", () => {
    expect(permissionsByPage["ADM-OV-001"]).toContain("analytics.dashboard.view");
    expect(permissionsByPage["ADM-ACC-001"]).toContain("access.user.view");
    expect(permissionsByPage["ADM-ACC-002"]).toContain("access.permission_template.view");
    expect(permissionsByPage["ADM-TKT-001"]).toContain("ticket.product.view");
    expect(permissionsByPage["ADM-TKT-002"]).toContain("ticket.dynamic_pricing.view");
    expect(permissionsByPage["ADM-BAR-001"]).toContain("bar.table_session.view");
    expect(permissionsByPage["ADM-FIN-001"]).toContain("finance.ar_ap.view");
    expect(permissionsByPage["ADM-INT-001"]).toContain("integration.provider_adapter.view");
  });

  it("does not keep legacy UI-only shorthand permissions on routes", () => {
    const allPermissions = adminRoutes.flatMap((route) => route.requiredPermissions);
    expect(allPermissions).not.toEqual(expect.arrayContaining([
      "overview.read",
      "user.read",
      "permission_template.read",
      "ticket.dynamic.read",
      "bar.table.read",
      "finance.ledger.read",
      "integration.adapter.read",
    ]));
  });
});

describe("accountFormOf 账号形态判定", () => {
  it("平台账号(platform_admin)即便种子挂了 merchantId 也归平台形态，避免误放行商户专区自助页", () => {
    expect(accountFormOf({ accountType: "platform_admin", merchantId: "seed-merchant" })).toBe("platform");
  });

  it("真实商户账号(带 merchantId、非平台/外包)归商户形态", () => {
    expect(accountFormOf({ accountType: "merchant_admin", merchantId: "m-1" })).toBe("merchant");
  });

  it("外包机构账号归外包形态", () => {
    expect(accountFormOf({ accountType: "outsourced_vendor", merchantId: null })).toBe("vendor");
  });

  it("无归属账号归平台形态", () => {
    expect(accountFormOf({ accountType: "staff", merchantId: null })).toBe("platform");
  });
});

// 第十八批 BA 段收尾复核修正（PGM:287）：菜单名不写 T3-A，且不与其他菜单重名。
describe("adminRoutes 菜单名不夹英文（第 267 条收尾复核）", () => {
  it("只读经营分析菜单名为「只读经营分析」且不与其他菜单重名", () => {
    expect(adminRoutes.find((route) => route.pageId === "ADM-ANA-009")?.label).toBe("只读经营分析");
    expect(adminRoutes.filter((route) => route.label === "只读经营分析")).toHaveLength(1);
  });
});

// 第十八批第 672 条（规矩 36）：平台的「持股分红」页要平台账号，商户看「我的分红」；商户费用台账按本商户收窄、商户自己录（BSM:1796），不限。
describe("持股分红只对平台账号展示", () => {
  it("商户账号看不到平台持股分红页，仍看得到我的分红与商户费用台账", () => {
    const allows = (pageId: string, form: "platform" | "merchant") =>
      routeAllowsAccountForm(adminRoutes.find((route) => route.pageId === pageId)!, form);
    expect(allows("ADM-FIN-007", "merchant")).toBe(false);
    expect(allows("ADM-FIN-007", "platform")).toBe(true);
    expect(allows("ADM-MER-008", "merchant")).toBe(true);
    expect(allows("ADM-FIN-006", "merchant")).toBe(true);
  });
});

// 第十八批 CT 段第 424 条（第十八批裁决 105 推出项 D5，规矩 37）：ADM-CUS-006 菜单名写明开卡充值。
describe("ADM-CUS-006 菜单名", () => {
  it("为「储值开卡与退卡」", () => {
    expect(adminRoutes.find((route) => route.pageId === "ADM-CUS-006")?.label).toBe("储值开卡与退卡");
  });
});

describe("ADM-GOV-011 超时待批", () => {
  // 第十八批 GU 段 1182-R3：升级后的上一级多半没有原审批的权限码，登录即可进；外包账号不出。
  it("不要权限码，平台与商户账号可见、外包账号不可见", () => {
    const route = adminRoutes.find((item) => item.pageId === "ADM-GOV-011");
    expect(route).toEqual({
      pageId: "ADM-GOV-011", label: "超时待批", module: "治理", group: "governance", route: "/admin/governance/escalated-approvals",
      requiredPermissions: [], accountForms: ["platform", "merchant"],
    });
    expect((["platform", "merchant", "vendor"] as const).map((form) => routeAllowsAccountForm(route!, form))).toEqual([true, true, false]);
  });
});

// 第十八批 EM 段 473-R3：物业主管与被升级的直接上级没有设备管理权限，待确认巡检单独一页，平台账号登录即可进。
describe("ADM-FAC-004 楼宇巡检待确认", () => {
  it("路由对平台账号开放、不要权限码", () => {
    expect(adminRoutes.find((route) => route.pageId === "ADM-FAC-004")).toEqual({
      pageId: "ADM-FAC-004", label: "楼宇巡检待确认", module: "物业/楼宇", group: "ops", route: "/admin/facility/inspection-confirm",
      requiredPermissions: [], accountForms: ["platform"],
    });
  });
});
