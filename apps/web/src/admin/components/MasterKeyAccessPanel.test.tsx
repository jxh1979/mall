// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { MasterKeyAccessPanel } from "./MasterKeyAccessPanel";

// 第十八批 ES 段第 751 条 751-R2（PGM:868「必须由系统当前预留登记的本人在同一次申请中通过事先预留手机号短信与预留人脸双项核验」「任一项不通过即冻结本次恢复」）。
const BASE = "/api/v1/auth/master/recoveries";
const NO_RESULT = "没有收到结果，新钥匙可能已经启用。请先用新 U 盘登录，登不进再用旧 U 盘登录";
const PHOTO = new File([new Uint8Array([1, 2, 3])], "a.jpg", { type: "image/jpeg" });

type Reply = { status?: number; body: unknown };
const ok = (data: unknown): Reply => ({ body: { success: true, code: "OK", data } });

/** replies 按路径依次取；取到最后一个就一直用它。值为 null 表示断网。 */
function renderPanel(replies: Record<string, (Reply | null)[]>) {
  const calls: { path: string; body: Record<string, unknown> }[] = [];
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const path = String(input);
    calls.push({ path, body: JSON.parse(String(init?.body ?? "{}")) });
    const queue = replies[path] ?? [];
    const reply = queue.length > 1 ? queue.shift()! : queue[0];
    if (!reply) throw new TypeError("Failed to fetch");
    return new Response(JSON.stringify(reply.body), { status: reply.status ?? 200, headers: { "content-type": "application/json" } });
  }));
  render(<MasterKeyAccessPanel onLogin={vi.fn()} />);
  return calls;
}

const shown = (text: string | RegExp) => waitFor(() => expect(screen.queryByText(text)).not.toBeNull());
const button = (name: string) => screen.getByRole("button", { name, hidden: true }) as HTMLButtonElement;

async function start(name = "发起恢复") {
  await waitFor(() => expect(screen.queryByRole("button", { name, hidden: true })).not.toBeNull());
  fireEvent.click(button(name));
}

async function passBoth() {
  await start();
  await shown("短信验证码已发到预留手机号");
  fireEvent.change(screen.getByLabelText("短信验证码"), { target: { value: " 123456 " } });
  expect(button("提交核验").disabled).toBe(true);
  expect((screen.getByLabelText("人脸照片") as HTMLInputElement).disabled).toBe(true);
  fireEvent.click(screen.getByRole("checkbox", { name: /同意采集人脸照片/, hidden: true }));
  fireEvent.change(screen.getByLabelText("人脸照片"), { target: { files: [PHOTO] } });
  await waitFor(() => expect(button("提交核验").disabled).toBe(false));
  fireEvent.click(button("提交核验"));
}

describe("登录页「钥匙丢了或坏了」", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("发起就冻结：写明中文原因，没有继续按钮；可以重新发起", async () => {
    const calls = renderPanel({ [BASE]: [
      ok({ id: "mkc_1", status: "frozen", frozen_reason: "holder_not_registered" }),
      ok({ id: "mkc_2", status: "frozen", frozen_reason: "face_channel_unavailable" }),
    ] });
    await waitFor(() => expect(screen.queryByText("钥匙丢了或坏了")).not.toBeNull());
    fireEvent.change(screen.getByLabelText("旧钥匙的情形"), { target: { value: "damaged" } });
    await start();
    await shown(/本次恢复已冻结：系统里没有预留登记/);
    expect(calls[0]).toMatchObject({ path: BASE, body: { old_key_condition: "damaged" } });
    expect(screen.queryByRole("button", { name: "提交核验", hidden: true })).toBeNull();
    expect(screen.queryByRole("button", { name: "验证并启用", hidden: true })).toBeNull();
    expect(document.body.textContent).not.toMatch(/holder_not|frozen|mkc_/);

    await start("重新发起恢复");
    await shown(/本次恢复已冻结：预留人脸核验还没有接通/);
    expect(calls).toHaveLength(2);
  });

  it("两项都过：插上新盘点「验证并启用」只发一次请求，成功后提示用新 U 盘登录", async () => {
    const calls = renderPanel({
      [BASE]: [ok({ id: "mkc_1", status: "verifying", frozen_reason: null })],
      [`${BASE}/mkc_1/verify`]: [ok({ id: "mkc_1", status: "authorized", frozen_reason: null, verify_code: "code-v" })],
      [`${BASE}/mkc_1/activate`]: [ok({ id: "mkc_1", status: "activated", new_fingerprint: "cccc3333dddd4444" })],
    });
    await passBoth();
    await shown(/把新 U 盘插到服务器上/);
    expect(calls[1]!.body).toMatchObject({ sms_code: "123456", face_photo: "AQID", face_consent_accepted: true });

    fireEvent.click(button("验证并启用"));
    await shown("新钥匙已启用，旧钥匙已失效，请用新 U 盘插盘登录");
    expect(calls.map((call) => call.path)).toEqual([BASE, `${BASE}/mkc_1/verify`, `${BASE}/mkc_1/activate`]);
    expect(calls[2]!.body).toMatchObject({ verify_code: "code-v" });
    expect(screen.queryByRole("button", { name: "验证并启用", hidden: true })).toBeNull();
  });

  it("核验没过即冻结：重新发起要从头填，不沿用上次的短信码和照片", async () => {
    renderPanel({
      [BASE]: [ok({ id: "mkc_1", status: "verifying", frozen_reason: null })],
      [`${BASE}/mkc_1/verify`]: [ok({ id: "mkc_1", status: "frozen", frozen_reason: "sms_code_rejected" })],
    });
    await passBoth();
    await shown(/本次恢复已冻结：短信验证码不正确或已过期/);
    await start("重新发起恢复");
    await shown("短信验证码已发到预留手机号");
    expect((screen.getByLabelText("短信验证码") as HTMLInputElement).value).toBe("");
    expect((screen.getByRole("checkbox", { name: /同意采集人脸照片/, hidden: true }) as HTMLInputElement).checked).toBe(false);
    fireEvent.change(screen.getByLabelText("短信验证码"), { target: { value: "654321" } });
    expect(button("提交核验").disabled).toBe(true);
  });

  it("短信没收到：不用刷新就能重新发起；没发起成时填好的还在，发起成了从头填，核验交到新的一次", async () => {
    const verifying = (id: string) => ok({ id, status: "verifying", frozen_reason: null });
    const calls = renderPanel({
      [BASE]: [verifying("mkc_1"), { status: 429, body: { success: false, code: "RATE_LIMITED", detail_code: "CUSTOMER_OTP_RATE_LIMITED", message: "验证尝试次数过多，请稍后再试" } }, verifying("mkc_2")],
      [`${BASE}/mkc_2/verify`]: [ok({ id: "mkc_2", status: "authorized", frozen_reason: null, verify_code: "code-v" })],
    });
    const consent = () => screen.getByRole("checkbox", { name: /同意采集人脸照片/, hidden: true }) as HTMLInputElement;
    const code = () => screen.getByLabelText("短信验证码") as HTMLInputElement;
    const fill = async (value: string) => {
      fireEvent.change(code(), { target: { value } });
      fireEvent.click(consent());
      fireEvent.change(screen.getByLabelText("人脸照片"), { target: { files: [PHOTO] } });
      await waitFor(() => expect(button("提交核验").disabled).toBe(false));
    };
    await start();
    await shown("短信验证码已发到预留手机号");
    await fill("111111");
    await start("重新发起恢复");
    await shown("验证尝试次数过多，请稍后再试");
    await waitFor(() => expect(button("提交核验").disabled).toBe(false));

    await start("重新发起恢复");
    await waitFor(() => expect(consent().checked).toBe(false));
    expect(code().value).toBe("");
    fireEvent.change(code(), { target: { value: "222222" } });
    expect(button("提交核验").disabled).toBe(true);
    await fill("222222");
    fireEvent.click(button("提交核验"));
    await shown(/把新 U 盘插到服务器上/);
    expect(calls.at(-1)).toMatchObject({ path: `${BASE}/mkc_2/verify`, body: { sms_code: "222222" } });
    expect(screen.queryByRole("button", { name: "重新发起恢复", hidden: true })).not.toBeNull();
  });

  it("没插新盘：显示后端提示，插好再点即可；没收到结果：不说旧钥匙仍有效", async () => {
    const calls = renderPanel({
      [BASE]: [ok({ id: "mkc_1", status: "verifying", frozen_reason: null })],
      [`${BASE}/mkc_1/verify`]: [ok({ id: "mkc_1", status: "authorized", frozen_reason: null, verify_code: "code-v" })],
      [`${BASE}/mkc_1/activate`]: [
        { status: 409, body: { success: false, code: "STATE_CONFLICT", detail_code: "MASTER_KEY_NEW_USB_NOT_READY", message: "请在服务器上只插一张要做新钥匙的 U 盘（当前有效的钥匙盘可以同时插着）" } },
        null,
      ],
    });
    await passBoth();
    await shown(/把新 U 盘插到服务器上/);
    fireEvent.click(button("验证并启用"));
    await shown("请在服务器上只插一张要做新钥匙的 U 盘（当前有效的钥匙盘可以同时插着）");
    await waitFor(() => expect(button("验证并启用").disabled).toBe(false));
    fireEvent.click(button("验证并启用"));
    await shown(NO_RESULT);
    expect(calls).toHaveLength(4);
  });

  it("点得太勤：显示后端中文提示", async () => {
    renderPanel({ [BASE]: [{ status: 429, body: { success: false, code: "RATE_LIMITED", detail_code: "MASTER_AUTH_RATE_LIMITED", message: "主授权尝试次数过多，请稍后再试" } }] });
    await start();
    await shown("主授权尝试次数过多，请稍后再试");
  });
});
