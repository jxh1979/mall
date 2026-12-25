// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { describe, expect, it, vi } from "vitest";

import { MyConfigDrafts } from "./MyConfigDrafts";
import type { AdminApiClient } from "../types";

const DRAFT = { id: "trr_1", configGroup: "turnover_rent_rule", summary: "合同=ct_1 商户=m_1 规则=一成抽成", updatedBy: "u1" };

function mount(get: ReturnType<typeof vi.fn>) {
  const post = vi.fn().mockResolvedValue(null);
  const setGlobalError = vi.fn();
  render(<MyConfigDrafts api={{ get, post } as unknown as AdminApiClient} user={{ id: "u1", username: "finance", accountType: "staff" }}
    effectivePermissions={{ status: "ready", value: { grants: [], denies: [], wildcard: true } }} setGlobalError={setGlobalError}
    permissions={["finance.turnover_rent.bill"]} configType="turnover_rent_rule" />);
  return { post, setGlobalError };
}

describe("本人没批的配置草案（第 1152 条）", () => {
  it("列出本人草案，点撤回发到这份草案的撤回接口，回来后重新取，没有了就不再显示", async () => {
    const get = vi.fn().mockResolvedValueOnce([DRAFT]).mockResolvedValue([]);
    const { post } = mount(get);
    await waitFor(() => expect(screen.queryByTestId("my-config-draft-trr_1")?.textContent).toContain("合同=ct_1 商户=m_1 规则=一成抽成"));
    expect(get).toHaveBeenCalledWith("/api/v1/settlement/config/my-drafts?config_type=turnover_rent_rule");
    fireEvent.click(screen.getByTestId("config-withdraw-trr_1"));
    await waitFor(() => expect(post).toHaveBeenCalledWith("/api/v1/settlement/config/turnover_rent_rule/trr_1/withdraw", {}));
    await waitFor(() => expect(screen.queryByTestId("my-config-drafts")).toBeNull());
    expect(get).toHaveBeenCalledTimes(2);
  });

  it("没有草案、取不到的，什么都不显示，也不报错挡页面", async () => {
    for (const get of [vi.fn().mockResolvedValue([]), vi.fn().mockRejectedValue(new Error("网络异常"))]) {
      const { setGlobalError } = mount(get);
      await waitFor(() => expect(get).toHaveBeenCalledTimes(1));
      expect(screen.queryByTestId("my-config-drafts")).toBeNull();
      expect(setGlobalError).not.toHaveBeenCalled();
    }
  });
});
