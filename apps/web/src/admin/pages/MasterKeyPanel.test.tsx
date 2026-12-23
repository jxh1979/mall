// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";
import { freshKey, memoryDrive, SAMPLE_FINGERPRINT, SAMPLE_KEY, SAMPLE_PUBLIC_KEY, verifies } from "../../test/masterKeyFixtures";
import { AdminApi } from "../client/adminClient";
import { MasterKeyPanel } from "./MasterKeyPanel";

// 第十八批 ES 段第 750 条 750-R6、第 752 条 752-R2（PGM:868）：最高权限本人在「最高权限钥匙」标签里换钥匙、移交、登记预留信息、看办理记录、设更新提醒。
const BASE = "/api/v1/access/master-key";
const KEYSTORE = "KEY_ONE=甲-测试业务密钥\nKEY_TWO=乙-测试业务密钥\n";
const DONE = "新钥匙已启用，旧钥匙已失效，请用新 U 盘重新登录";
const NO_RESULT = "没有收到结果，新钥匙可能已经启用。请先用新 U 盘登录，登不进再用旧 U 盘登录";
const VIEW = {
  active_key: { fingerprint: SAMPLE_FINGERPRINT, activated_at: "2026-01-02T03:04:00Z" },
  holder: { registered: false, registered_at: null as string | null },
  reminder: { days: null as number | null, min_days: null as number | null, max_days: null as number | null, due: false, active_days: 10 },
  changes: [] as unknown[],
};

type Call = { method: string; path: string; body: Record<string, unknown> };
type Reply = { status?: number; body: unknown } | null;

const ok = (data: unknown): Reply => ({ body: { success: true, code: "OK", data } });
const fail = (status: number, code: string, detailCode: string, message: string): Reply => ({ status, body: { success: false, code, detail_code: detailCode, message } });
const CHALLENGE = ok({ challenge: "master-action:c1", expires_at: "2026-01-12T03:06:00Z" });
const ACTIVATED = ok({ id: "mkc_1", status: "activated", new_fingerprint: "cccc3333dddd4444" });

/** replies 按「方法 路径」依次取，取到最后一个就一直用它；null 表示断网。GET 一律回 view。log 记请求和写盘的先后。 */
async function renderPanel(replies: Record<string, Reply[]> = {}, view: unknown = VIEW) {
  const calls: Call[] = [];
  const queues: Record<string, Reply[]> = { [`POST ${BASE}/changes/challenge`]: [CHALLENGE], [`POST ${BASE}/changes`]: [ACTIVATED], ...replies };
  vi.stubGlobal("fetch", vi.fn(async (input: RequestInfo | URL, init?: RequestInit) => {
    const method = init?.method ?? "GET";
    const path = String(input);
    calls.push({ method, path, body: init?.body ? JSON.parse(String(init.body)) : {} });
    const queue = queues[`${method} ${path}`] ?? [ok({})];
    const reply = method === "GET" ? ok(view) : queue.length > 1 ? queue.shift()! : queue[0]!;
    if (!reply) throw new TypeError("Failed to fetch");
    if (method === "GET") await new Promise((resolve) => setTimeout(resolve)); // 真实读取要等，这期间整块换成「加载中」
    return new Response(JSON.stringify(reply.body), { status: reply.status ?? 200, headers: { "content-type": "application/json" } });
  }));
  const api = new AdminApi();
  api.onSessionExpired = vi.fn();
  render(<MasterKeyPanel api={api} />);
  await waitFor(() => expect(screen.queryByText(new RegExp(SAMPLE_FINGERPRINT))).not.toBeNull());
  const writes = () => calls.filter((call) => call.method !== "GET" && !call.path.includes("/auth/"));
  return { api, calls, writes, submitted: () => writes().filter((call) => call.path === `${BASE}/changes`) };
}

const field = (label: string) => screen.getByLabelText(label) as HTMLInputElement;
const type = (label: string, value: string) => fireEvent.change(field(label), { target: { value } });
const shown = (text: string | RegExp) => waitFor(() => expect(screen.queryByText(text)).not.toBeNull());
const serverButton = () => screen.getByTestId("master-key-server") as HTMLButtonElement;
const keyFile = () => screen.getByTestId("master-key-file") as HTMLInputElement;
const bothHere = () => screen.getByTestId("master-key-both-here") as HTMLButtonElement;
const pickPhoto = (file: File) => fireEvent.change(field("人脸照片"), { target: { files: [file] } });
const PHOTO = new File([new Uint8Array([1, 2, 3])], "a.jpg", { type: "image/jpeg" });

const activeDrive = () => memoryDrive("OLD", { "master_authority.key": SAMPLE_KEY, "keystore.env": KEYSTORE });

/** 装上假的选文件夹窗口并在页面上依次选好旧盘、新盘。 */
async function pickDrives(...drives: { handle: FileSystemDirectoryHandle }[]) {
  const names = ["选旧 U 盘", "选新 U 盘"];
  for (const [index, drive] of drives.entries()) {
    window.showDirectoryPicker = vi.fn(async () => drive.handle);
    fireEvent.click(screen.getByRole("button", { name: names[index] }));
    await waitFor(() => expect(window.showDirectoryPicker).toHaveBeenCalledWith({ mode: index ? "readwrite" : "read" }));
    await waitFor(() => expect(screen.queryAllByText(`已选：${drive.handle.name}`).length).toBeGreaterThan(0));
  }
}

describe("最高权限钥匙：更换", () => {
  afterEach(() => { vi.unstubAllGlobals(); delete window.showDirectoryPicker; });

  it("两张盘都插服务器：点一下「更换」就办完，请求里没有签名和新钥匙；成功后不再发请求，点「去登录」才退出", async () => {
    const { api, calls, writes } = await renderPanel();
    expect(screen.queryByText(/启用后旧 U 盘立即作废，新 U 盘的 complex-keys 文件夹会被改写/)).not.toBeNull();
    fireEvent.click(serverButton());
    await shown(DONE);
    expect(writes().map((call) => call.path)).toEqual([`${BASE}/changes/challenge`, `${BASE}/changes`]);
    expect(writes()[0]!.body).toMatchObject({ change_type: "replace" });
    expect(writes()[1]!.body).toMatchObject({ change_type: "replace", challenge: "master-action:c1" });
    for (const key of ["signature", "new_key", "holder_phone"]) expect(writes()[1]!.body).not.toHaveProperty(key);

    const sent = calls.length;
    await new Promise((resolve) => setTimeout(resolve, 50));
    expect(calls).toHaveLength(sent);
    expect(api.onSessionExpired).not.toHaveBeenCalled();
    fireEvent.click(screen.getByRole("button", { name: "去登录" }));
    expect(api.onSessionExpired).toHaveBeenCalledTimes(1);
  });

  it("旧盘插电脑、新盘插服务器：选旧盘里的钥匙文件，选完就办；带签名、不带新钥匙", async () => {
    const { submitted } = await renderPanel();
    fireEvent.change(keyFile(), { target: { files: [new File([SAMPLE_KEY], "master_authority.key")] } });
    await shown(DONE);
    const body = submitted()[0]!.body as Record<string, string>;
    expect(await verifies(SAMPLE_PUBLIC_KEY, "master-action:c1", body.signature!)).toBe(true);
    expect(body).not.toHaveProperty("new_key");
  });

  it("两张盘都插电脑：先取挑战再写新盘，新盘两个文件写齐、业务密钥照抄；请求里只有公钥、摘要、签名", async () => {
    window.showDirectoryPicker = vi.fn();
    const { calls, submitted } = await renderPanel();
    const old = activeDrive();
    const blank = memoryDrive("NEW");
    expect(bothHere().disabled).toBe(true);
    await pickDrives(old);
    expect(bothHere().disabled).toBe(true);
    await pickDrives(old, blank);
    let callsBeforeWriting: string[] = [];
    const push = blank.writes.push.bind(blank.writes);
    blank.writes.push = (...items) => { if (!blank.writes.length) callsBeforeWriting = calls.map((call) => call.path); return push(...items); };

    fireEvent.click(bothHere());
    await shown(DONE);
    expect(callsBeforeWriting).toEqual([BASE, `${BASE}/changes/challenge`]);
    expect(blank.files["keystore.env"]).toBe(KEYSTORE);
    expect(old.writes).toEqual([]);
    const body = submitted()[0]!.body as { signature: string; new_key: { public_key: string; keystore_digest: string; signature: string } };
    expect(await verifies(SAMPLE_PUBLIC_KEY, "master-action:c1", body.signature)).toBe(true);
    expect(await verifies(body.new_key.public_key, "master-action:c1", body.new_key.signature)).toBe(true);
    expect(body.new_key.keystore_digest).toMatch(/^[0-9a-f]{64}$/);
    const sent = JSON.stringify(calls);
    for (const secret of [SAMPLE_KEY, blank.files["master_authority.key"]!]) expect(sent).not.toContain(secret.split("\n")[1]);
    expect(sent).not.toContain("测试业务密钥");
  });

  it("两次选同一张盘、两张盘选反：中文提示、不写盘、不提交", async () => {
    window.showDirectoryPicker = vi.fn();
    const { submitted } = await renderPanel();
    const active = activeDrive();
    await pickDrives(active, active);
    await waitFor(() => expect(bothHere().disabled).toBe(false));
    fireEvent.click(bothHere());
    await shown("两次选的是同一张 U 盘");
    await pickDrives(memoryDrive("RETIRED", { "master_authority.key": await freshKey(), "keystore.env": KEYSTORE }), active);
    fireEvent.click(bothHere());
    await shown("选作旧 U 盘的不是当前有效的授权 U 盘，请核对两张 U 盘有没有选反");
    expect(active.writes).toEqual([]);
    expect(submitted()).toHaveLength(0);
  });

  it("选好之后盘拔了：点「更换」才读盘，读不到就提示，不提交", async () => {
    window.showDirectoryPicker = vi.fn();
    const { submitted } = await renderPanel();
    const old = activeDrive();
    const blank = memoryDrive("NEW");
    await pickDrives(old, blank);
    old.unplugged = true;
    fireEvent.click(bothHere());
    await shown("读不到 U 盘，请重新插好再选");
    expect(blank.writes).toEqual([]);
    expect(submitted()).toHaveLength(0);
  });

  it("提交时断网：提示先用新 U 盘登录；再点不重新做钥匙，新盘一个字不变", async () => {
    window.showDirectoryPicker = vi.fn();
    const expired = fail(401, "UNAUTHORIZED", "SESSION_INVALID", "会话已失效");
    const { submitted } = await renderPanel({
      [`POST ${BASE}/changes/challenge`]: [CHALLENGE, expired, expired, CHALLENGE],
      [`POST ${BASE}/changes`]: [null, ACTIVATED],
      "POST /api/v1/auth/refresh": [ok({})],
    });
    const blank = memoryDrive("NEW");
    await pickDrives(activeDrive(), blank);
    fireEvent.click(bothHere());
    await shown(NO_RESULT);
    const made = { ...blank.files };

    await waitFor(() => expect(bothHere().disabled).toBe(false));
    fireEvent.click(bothHere());
    await shown("登录已过期，请重新登录");
    expect(blank.files).toEqual(made);

    await waitFor(() => expect(bothHere().disabled).toBe(false));
    fireEvent.click(bothHere());
    await shown(DONE);
    expect(blank.files).toEqual(made);
    const keys = submitted().map((call) => (call.body.new_key as { public_key: string }).public_key);
    expect(keys).toHaveLength(2);
    expect(keys[1]).toBe(keys[0]);
  });

  it("当面验证没过：显示后端写明的那一项，留在原处可以再点", async () => {
    const message = "新钥匙没有通过当面验证：密钥托管不可用，盘里的业务密钥与服务器正在用的不一致；新钥匙不启用，旧钥匙仍然有效。请把新 U 盘插到服务器上再办";
    const { submitted } = await renderPanel({ [`POST ${BASE}/changes`]: [fail(403, "FORBIDDEN", "MASTER_KEY_VERIFY_FAILED", message)] });
    fireEvent.click(serverButton());
    await shown(message);
    await waitFor(() => expect(serverButton().disabled).toBe(false));
    fireEvent.click(serverButton());
    await waitFor(() => expect(submitted()).toHaveLength(2));
  });

  it("浏览器不能选文件夹：换成一句提示，没有选盘按钮", async () => {
    await renderPanel();
    expect(screen.queryByText("两张盘都插电脑请用 Edge 或 Chrome，或把新 U 盘插到服务器上")).not.toBeNull();
    expect(screen.queryByRole("button", { name: "选旧 U 盘" })).toBeNull();
  });
});

describe("最高权限钥匙：移交与登记预留信息", () => {
  afterEach(() => { vi.unstubAllGlobals(); delete window.showDirectoryPicker; });

  it("移交：手机号、同意、照片没填齐时几个入口都不可点；先同意才能选照片，撤回同意照片一并清掉", async () => {
    window.showDirectoryPicker = vi.fn();
    const { submitted } = await renderPanel();
    type("办理类型", "handover");
    await pickDrives(activeDrive(), memoryDrive("NEW"));
    const consent = screen.getByRole("checkbox", { name: /同意采集人脸照片/ });
    const allDisabled = () => [serverButton(), keyFile(), bothHere()].map((item) => item.disabled);
    expect(serverButton().textContent).toBe("移交");
    expect(allDisabled()).toEqual([true, true, true]);
    expect(field("人脸照片").disabled).toBe(true);
    type("预留手机号", "13800000000");
    fireEvent.click(consent);
    expect(allDisabled()).toEqual([true, true, true]);
    pickPhoto(new File([new Uint8Array(10 * 1024 * 1024 + 1)], "big.jpg", { type: "image/jpeg" }));
    await shown("照片不能超过 10 MB");
    expect(allDisabled()).toEqual([true, true, true]);
    pickPhoto(PHOTO);
    await waitFor(() => expect(allDisabled()).toEqual([false, false, false]));
    fireEvent.click(consent);
    expect(allDisabled()).toEqual([true, true, true]);
    fireEvent.click(consent);
    pickPhoto(PHOTO);
    await waitFor(() => expect(allDisabled()).toEqual([false, false, false]));
    type("预留手机号", "1380000");
    expect(allDisabled()).toEqual([true, true, true]);
    type("预留手机号", "138 0000-0000");

    fireEvent.click(serverButton());
    await shown(DONE);
    expect(submitted()[0]!.body).toMatchObject({ change_type: "handover", holder_phone: "138 0000-0000", holder_face_photo: "AQID", face_consent_accepted: true });
  });

  it("移交：切到别的办理类型再切回、保存提醒设置后重新读取，同意没勾、照片没了，几个入口都不可点", async () => {
    window.showDirectoryPicker = vi.fn();
    await renderPanel();
    type("办理类型", "handover");
    await pickDrives(activeDrive(), memoryDrive("NEW"));
    type("预留手机号", "13800000000");
    const consent = () => screen.getByRole("checkbox", { name: /同意采集人脸照片/ }) as HTMLInputElement;
    const allDisabled = () => [serverButton(), keyFile(), bothHere()].map((item) => item.disabled);
    const agreeAndPick = async () => {
      fireEvent.click(consent());
      pickPhoto(PHOTO);
      await waitFor(() => expect(allDisabled()).toEqual([false, false, false]));
    };
    await agreeAndPick();
    type("办理类型", "replace");
    type("办理类型", "handover");
    expect(consent().checked).toBe(false);
    expect(allDisabled()).toEqual([true, true, true]);

    await agreeAndPick();
    fireEvent.click(screen.getByRole("button", { name: "保存提醒设置" }));
    await shown("提醒设置已保存");
    await waitFor(() => expect(consent().checked).toBe(false));
    expect(allDisabled()).toEqual([true, true, true]);
  });

  it("登记时断网：不说新钥匙可能已经启用，提示再登记一次；再点就办成", async () => {
    await renderPanel({ [`POST ${BASE}/changes`]: [null, ok({ id: "mkc_2", status: "activated", new_fingerprint: null })] });
    type("办理类型", "holder_update");
    type("预留手机号", "13800000000");
    fireEvent.click(screen.getByRole("checkbox", { name: /同意采集人脸照片/ }));
    pickPhoto(PHOTO);
    await waitFor(() => expect(serverButton().disabled).toBe(false));
    fireEvent.click(serverButton());
    await shown("没有收到结果，请再登记一次");
    expect(screen.queryByText(NO_RESULT)).toBeNull();
    await waitFor(() => expect(serverButton().disabled).toBe(false));
    fireEvent.click(serverButton());
    await shown("预留信息已登记");
  });

  it("登记预留信息：不换钥匙、没有选两张盘那一块；办完提示已登记并重新读取", async () => {
    window.showDirectoryPicker = vi.fn();
    const { calls, submitted } = await renderPanel({ [`POST ${BASE}/changes`]: [ok({ id: "mkc_2", status: "activated", new_fingerprint: null })] });
    expect(screen.queryByText(/没有登记过，以后钥匙丢了或坏了就无法恢复/)).not.toBeNull();
    type("办理类型", "holder_update");
    expect(serverButton().textContent).toBe("登记");
    expect(screen.queryByTestId("master-key-both-here")).toBeNull();
    expect(screen.queryByText(/立即作废/)).toBeNull();
    type("预留手机号", "13800000000");
    fireEvent.click(screen.getByRole("checkbox", { name: /同意采集人脸照片/ }));
    pickPhoto(PHOTO);
    await waitFor(() => expect(serverButton().disabled).toBe(false));
    fireEvent.click(serverButton());
    await shown("预留信息已登记");
    await waitFor(() => expect(calls.filter((call) => call.method === "GET")).toHaveLength(2));
    expect(submitted()[0]!.body).toMatchObject({ change_type: "holder_update" });
    expect(screen.queryByText(DONE)).toBeNull();
  });
});

describe("最高权限钥匙：办理记录与提醒设置", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("办理记录全中文，写明类型、状态、新旧指纹、冻结原因和各步时间", async () => {
    const row = { old_key_condition: null, frozen_reason: null, created_at: "2026-01-05T02:00:00Z", authorized_at: null, activated_at: null, old_fingerprint: "aaaa1111bbbb2222", new_fingerprint: null };
    await renderPanel({}, {
      ...VIEW,
      holder: { registered: true, registered_at: "2026-01-04T02:00:00Z" },
      changes: [
        { ...row, id: "mkc_1", change_type: "replace", status: "activated", authorized_at: "2026-01-05T02:01:00Z", activated_at: "2026-01-05T02:02:00Z", new_fingerprint: "cccc3333dddd4444" },
        { ...row, id: "mkc_2", change_type: "handover", status: "activated" },
        { ...row, id: "mkc_3", change_type: "recovery", status: "frozen", old_key_condition: "lost", frozen_reason: "sms_code_rejected" },
        { ...row, id: "mkc_4", change_type: "recovery", status: "authorized", old_key_condition: "damaged" },
        { ...row, id: "mkc_5", change_type: "holder_update", status: "activated" },
        { ...row, id: "mkc_6", change_type: "recovery", status: "verifying", old_key_condition: "lost" },
      ],
    });
    expect(screen.queryByText(/已登记（2026年1月4日 10:00）/)).not.toBeNull();
    const text = screen.getByTestId("master-key-changes").textContent ?? "";
    for (const label of ["更换钥匙", "移交给新保管人", "登记或更新预留信息", "旧钥匙丢了，恢复", "旧钥匙坏了，恢复", "已办完", "核验通过，待启用", "已冻结", "等待核验",
      "短信验证码不正确或已过期", "aaaa1111bbbb2222", "cccc3333dddd4444", "2026年1月5日 10:00", "2026年1月5日 10:01", "2026年1月5日 10:02"]) {
      expect(text).toContain(label);
    }
    for (const code of ["replace", "handover", "recovery", "authorized", "frozen", "verifying", "activated", "sms_code", "mkc_"]) expect(text).not.toContain(code);
  });

  it("提醒没设时写「未设置，不提醒」；三项一起保存，清空后传空值", async () => {
    const { writes } = await renderPanel();
    expect(screen.queryByText("未设置，不提醒")).not.toBeNull();
    type("提醒天数", "180");
    type("天数下限", "30");
    type("天数上限", "365");
    fireEvent.click(screen.getByRole("button", { name: "保存提醒设置" }));
    await shown("提醒设置已保存");
    expect(writes().map((call) => `${call.method} ${call.path}`)).toEqual([`PUT ${BASE}/reminder`]);
    expect(writes()[0]!.body).toMatchObject({ days: 180, min_days: 30, max_days: 365 });
    for (const label of ["提醒天数", "天数下限", "天数上限"]) type(label, "");
    fireEvent.click(screen.getByRole("button", { name: "保存提醒设置" }));
    await waitFor(() => expect(writes()).toHaveLength(2));
    expect(writes()[1]!.body).toMatchObject({ days: null, min_days: null, max_days: null });
  });

  it("已设提醒的回填三项；保存被拒显示后端中文原因", async () => {
    await renderPanel({ [`PUT ${BASE}/reminder`]: [fail(400, "PARAM_INVALID", "VALIDATION_FAILED", "提醒天数须在上下限之间")] },
      { ...VIEW, reminder: { days: 180, min_days: 30, max_days: 365, due: false, active_days: 10 } });
    expect(screen.queryByText("未设置，不提醒")).toBeNull();
    expect(["提醒天数", "天数下限", "天数上限"].map((label) => field(label).value)).toEqual(["180", "30", "365"]);
    type("提醒天数", "500");
    fireEvent.click(screen.getByRole("button", { name: "保存提醒设置" }));
    await shown("提醒天数须在上下限之间");
  });
});
