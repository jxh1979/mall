import { expect, test } from "@playwright/test";
import { installMockApi } from "./support/mock-api";

async function adminLogin(page: import("@playwright/test").Page, path = "/admin/overview") {
  await page.goto(path);
  await expect(page.getByTestId("login-view")).toBeVisible();
  await page.getByTestId("login-username").fill("admin");
  await page.getByTestId("login-password").fill("admin-pass");
  await page.getByTestId("login-submit").click();
  await expect(page.getByTestId("admin-shell")).toBeVisible();
  await expect(page.locator(".loading-state")).toHaveCount(0);
}

async function expectNoDocumentOverflow(page: import("@playwright/test").Page, allowedPixels = 12) {
  const metrics = await page.evaluate(() => ({
    overflow: document.documentElement.scrollWidth - document.documentElement.clientWidth,
    width: document.documentElement.clientWidth,
  }));
  expect(metrics.overflow, `document horizontal overflow at ${metrics.width}px viewport`).toBeLessThanOrEqual(allowedPixels);
}

test.describe("full admin visual and responsive acceptance", () => {
  test("ADM-VIS-01 desktop overview and production evidence pages keep a stable visual baseline", async ({ page }) => {
    await page.setViewportSize({ width: 1440, height: 900 });
    await installMockApi(page);
    await adminLogin(page, "/admin/overview");

    await expect(page.getByTestId("admin-page-title")).toContainText("总控驾驶舱");
    await expect(page.getByTestId("admin-overview")).toContainText("票务");
    await expectNoDocumentOverflow(page);
    await expect(page).toHaveScreenshot("full-admin-overview-desktop.png", {
      fullPage: true,
      animations: "disabled",
    });

    await page.getByTestId("admin-nav-ADM-OPS-001").click();
    await expect(page).toHaveURL(/\/admin\/ops\/readiness$/);
    await expect(page.getByTestId("admin-page-title")).toContainText("上线流程");
    await expect(page.getByTestId("go-live-summary")).toContainText("还差 1 项");
    await expectNoDocumentOverflow(page);
    await expect(page).toHaveScreenshot("full-admin-ops-readiness-desktop.png", {
      fullPage: true,
      animations: "disabled",
    });
  });

  test("ADM-VIS-02 mobile admin routes keep nav, tables and primary actions usable", async ({ page }) => {
    await page.setViewportSize({ width: 390, height: 844 });
    await installMockApi(page);
    await adminLogin(page, "/admin/bar/orders");

    await expect(page.getByTestId("admin-page-title")).toContainText("订单/出品/账单");
    await expect(page.getByTestId("bar-orders-page")).toBeVisible();
    await expect(page.getByTestId("bar-orders-table")).toContainText("order-1");
    await expectNoDocumentOverflow(page, 24);
    await expect(page).toHaveScreenshot("full-admin-bar-orders-mobile.png", {
      fullPage: true,
      animations: "disabled",
    });

    // ≤860px 侧栏收起为抽屉：先点汉堡展开再点导航项（导航后自动关闭）。
    await page.getByTestId("admin-nav-toggle").click();
    await page.getByTestId("admin-nav-ADM-TKT-002").click();
    await expect(page).toHaveURL(/\/admin\/ticketing\/dynamic-pricing$/);
    await expect(page.getByTestId("dynamic-pricing-page")).toBeVisible();
    await expect(page.getByTestId("dynamic-pricing-table")).toContainText("Weekend Boost");
    await expectNoDocumentOverflow(page, 24);
    await expect(page).toHaveScreenshot("full-admin-dynamic-pricing-mobile.png", {
      fullPage: true,
      animations: "disabled",
    });

    // 第 888 条：证照预填的「办理方式」选项带店名、证照名和日期，很长，不能撑出面板。
    const choice = { value: "cei-1", label: "给「海港城星光西餐厅·食品经营许可证」登记续期（现到2027年12月31日）" };
    const batch = { id: "b1", scene: "expiry_item", status: "reviewing", owner_name: "张三", model: null, pending_count: 0, missing_count: 0, options: [{ field_key: "handling", choices: [choice] }],
      rows: [{ row_key: "1", title: "第 1 张", suggest_status: "suggested", decision: null, revision: 0, unchanged: false,
        fields: [{ key: "handling", label: "办理方式", type: "choice", required: true, read_only: false, current: null, suggested: choice, value: choice }] }] };
    await page.route("**/api/v1/ai-prefill/batches/current**", (route) =>
      route.fulfill({ json: { success: true, code: "OK", data: { ai_enabled: true, can_start: true, cannot_start_reason: null, batch } } }));
    await page.getByTestId("admin-nav-toggle").click();
    await page.getByTestId("admin-nav-ADM-COMP-001").click();
    await page.getByRole("tab", { name: /证照/ }).first().click();
    await page.getByTestId("ai-prefill-open").click();
    const handling = page.getByTestId("ai-prefill-table").getByRole("combobox");
    await expect(handling).toBeVisible();
    const right = (one: import("@playwright/test").Locator) => one.evaluate((element) => element.getBoundingClientRect().right);
    expect(await right(handling)).toBeLessThanOrEqual(await right(page.getByTestId("ai-prefill-panel")));
  });
});