import { expect, test } from "@playwright/test";
import { installMockApi } from "./support/mock-api";

async function adminLogin(page: import("@playwright/test").Page, path: string) {
  await page.goto(path);
  await expect(page.getByTestId("login-view")).toBeVisible();
  await page.getByTestId("login-username").fill("admin");
  await page.getByTestId("login-password").fill("admin-pass");
  await page.getByTestId("login-submit").click();
  await expect(page.getByTestId("admin-shell")).toBeVisible();
  await expect(page.locator(".loading-state")).toHaveCount(0);
}

test("ADM-FIN-004 物业费管理：费率设置 + 账单生成走通", async ({ page }) => {
  await page.setViewportSize({ width: 1440, height: 1000 });
  await installMockApi(page);
  await adminLogin(page, "/admin/finance/property-fee");

  await expect(page.getByTestId("admin-page-title")).toContainText("物业费管理");
  await expect(page.getByTestId("finance-property-fee-page")).toBeVisible();
  // 费率列表已渲染 mock 在用的一版
  await expect(page.getByTestId("property-fee-rates-table")).toContainText("在用");
  await page.screenshot({ path: "playwright-report/property-fee-01-landing.png", fullPage: true });

  // 设费率：引导式流程 phase-8 —— 点入口开弹窗 → 填单价、上下限与生效起始日期 → 下一步 → 确认保存
  await page.getByTestId("property-fee-rate-create-open").click();
  await page.getByTestId("property-fee-rate-amount").fill("28.50");
  await page.getByTestId("property-fee-rate-min").fill("20");
  await page.getByTestId("property-fee-rate-max").fill("40");
  await page.getByTestId("property-fee-rate-effective-from").fill("2026-06-20");
  await page.getByTestId("property-fee-rate-guided-next").click();
  await expect(page.getByTestId("property-fee-rate-guided-summary")).toBeVisible();
  await page.getByTestId("property-fee-rate-save").click();
  // 成功后弹窗关闭（字段随弹窗卸载）。
  await expect(page.getByTestId("property-fee-rate-guided")).toHaveCount(0);
  await expect(page.getByTestId("config-saved-notice")).toContainText("等另一位同事在结算配置中心复核转正");
  await page.screenshot({ path: "playwright-report/property-fee-02-rate-saved.png", fullPage: true });

  // 出账：填期 + 勾商户 → 生成
  await page.getByTestId("property-fee-bill-period").fill("2026-07");
  await page.getByTestId("property-fee-merchant-select-merchant-1").check();
  await page.getByTestId("property-fee-bill-run").click();
  await expect(page.getByTestId("property-fee-bills-table")).toBeVisible();
  await expect(page.getByTestId("property-fee-bills-table")).toContainText("3,000.00");
  await page.screenshot({ path: "playwright-report/property-fee-03-billed.png", fullPage: true });

  // 行明细抽屉
  await page.getByTestId("property-fee-bill-row-pfb-1").click();
  await expect(page.getByText("物业费账单明细")).toBeVisible();
  await page.screenshot({ path: "playwright-report/property-fee-04-bill-detail.png", fullPage: true });
});
