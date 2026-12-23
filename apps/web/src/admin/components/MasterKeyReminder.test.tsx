// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { AdminApi } from "../client/adminClient";
import { MasterKeyReminder } from "./MasterKeyReminder";

// 第十八批 ES 段第 752 条 752-R2（PGM:868「系统按周期向最高权限本人弹窗提醒更新钥匙」「提醒只作提示，不自动发起更换，也不使旧钥匙失效」）。
const PATH = "/api/v1/access/master-key";
const TEXT = "最高权限钥匙已启用 181 天，请考虑更新";

function renderReminder(due: boolean, status = 200) {
  const calls: string[] = [];
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    calls.push(`${init?.method ?? "GET"} ${String(input)}`);
    return new Response(JSON.stringify({ success: status === 200, code: status === 200 ? "OK" : "INTERNAL_ERROR", data: { reminder: { due, active_days: 181 } } }),
      { status, headers: { "content-type": "application/json" } });
  }));
  render(<MasterKeyReminder api={new AdminApi()} />);
  return calls;
}

describe("钥匙更新提醒弹窗", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("到期弹窗，只有「知道了」一个按钮；点了只发确认请求并收起", async () => {
    const calls = renderReminder(true);
    await waitFor(() => expect(screen.queryByText(TEXT)).not.toBeNull());
    expect(screen.getAllByRole("button").map((item) => item.textContent)).toEqual(["知道了"]);
    fireEvent.click(screen.getByRole("button"));
    await waitFor(() => expect(screen.queryByText(TEXT)).toBeNull());
    expect(calls).toEqual([`GET ${PATH}`, `POST ${PATH}/reminder/acknowledge`]);
  });

  it.each([["没到期", false, 200], ["读取失败", true, 500]] as const)("%s：不弹、不挡页面", async (_, due, status) => {
    const calls = renderReminder(due, status);
    await waitFor(() => expect(calls).toHaveLength(1));
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(screen.queryByRole("dialog")).toBeNull();
  });
});
