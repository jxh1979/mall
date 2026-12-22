import react from "@vitejs/plugin-react";
import { defineConfig } from "vitest/config";

export default defineConfig({
  plugins: [react()],
  test: {
    environment: "jsdom",
    setupFiles: ["./src/test/setup.ts"],
    include: ["src/**/*.test.{ts,tsx}"],
    globals: false,
    restoreMocks: true,
    // 整页渲染用例在负载高时会超过默认 5 秒（2026-12-22 18FE 合并前验证出现过一次，单独跑 0.2 秒）。
    testTimeout: 15_000,
  },
});
