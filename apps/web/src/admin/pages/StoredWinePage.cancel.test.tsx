// 文件版本：V0.08
// FS-017（BSM L1072「存酒作废需照片+视频双证据+主管复核」）：作废照片、视频拍照录像上传后 POST …/cancel 含双证据；
// 第 1217 条（BSM:1197「全部存酒作废（不分价值高低），必须以照片+视频双证据并经主管复核为库存扣减生效前提」；规矩 119）：照片视频缺一当场拦。
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { StoredWinePage } from "./StoredWinePage";
import type { AdminApiClient, AdminPageProps, EffectivePermissionsState, StoredWineRow } from "../types";

const ADMIN_PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

const ROWS: StoredWineRow[] = [
  { id: "w-1", savedNo: "SW-0001", customerName: "客户甲", itemName: "威士忌", remainingQuantity: 2, status: "stored", createdAt: "2026-07-01" },
];
const ROWS_AB: StoredWineRow[] = [
  ...ROWS,
  { id: "w-2", savedNo: "SW-0002", customerName: "客户乙", itemName: "白兰地", remainingQuantity: 1, status: "stored", createdAt: "2026-07-02" },
];

function makeApi(rows: StoredWineRow[] = ROWS): AdminApiClient {
  return {
    get: vi.fn(async (path: string) => (path.endsWith("/remedies") ? [] : rows)),
    getPaged: vi.fn().mockResolvedValue({ items: [], total: 0, page: 1, size: 10 }),
    post: vi.fn(async () => ({ id: "w-1", status: "disputed_frozen" })),
    // 第十八批 AY 段 269-R1：证据改为真实上传，按附件角色回服务端编号（视频 att_v1，其余 att_p1）。
    postForm: vi.fn(async (_path: string, form: FormData) => ({ id: form.get("attachment_role") === "video" ? "att_v1" : "att_p1" })),
    put: vi.fn().mockResolvedValue({}),
    patch: vi.fn().mockResolvedValue({}),
    delete: vi.fn().mockResolvedValue({}),
  } as unknown as AdminApiClient;
}

function renderPage(api: AdminApiClient) {
  const props: AdminPageProps = {
    api,
    user: { id: "u1", username: "admin", accountType: "platform_admin" },
    setActionResult: vi.fn(),
    setGlobalError: vi.fn(),
    effectivePermissions: ADMIN_PERMS,
  };
  render(<StoredWinePage {...props} />);
}

const BOUNDARY = "存酒作废须当场拍好照片和视频，提交后先冻结，主管复核通过后才作废；最高权限本人办理的当场生效。作废后在下方登记补存或赔付。";
const CANCEL_W1 = "/api/v1/inventory/saved-bottles/w-1/cancel";

async function uploadPhoto() {
  fireEvent.change(screen.getByTestId("stored-wine-cancel-photos"), { target: { files: [new File(["x"], "a.jpg", { type: "image/jpeg" })] } });
  await waitFor(() => expect(screen.queryByTestId("stored-wine-cancel-photos-files")).not.toBeNull());
}
async function uploadVideo() {
  fireEvent.change(screen.getByTestId("stored-wine-cancel-videos"), { target: { files: [new File(["x"], "a.mp4", { type: "video/mp4" })] } });
  await waitFor(() => expect(screen.queryByTestId("stored-wine-cancel-videos-files")).not.toBeNull());
}

describe("StoredWinePage 作废（FS-017）", () => {
  afterEach(() => {
    vi.restoreAllMocks();
    window.history.replaceState({}, "", "/admin/bar/stored-wine");
  });

  it("1217-R2：只填原因不发请求、提示还缺照片和视频；只传照片提示还缺视频；两样齐了才发，带两个编号", async () => {
    const confirmSpy = vi.spyOn(window, "confirm").mockReturnValue(true);
    const api = makeApi();
    renderPage(api);
    await waitFor(() => expect(api.get).toHaveBeenCalledWith("/api/v1/inventory/saved-bottles/w-1/remedies"), { timeout: 5000 });
    fireEvent.change(screen.getByTestId("stored-wine-cancel-reason"), { target: { value: "酒瓶破损" } });
    fireEvent.click(screen.getByTestId("stored-wine-cancel"));
    await waitFor(() => expect(screen.queryByTestId("stored-wine-cancel-error")?.textContent ?? "").toBe("存酒作废须同时上传照片和视频，还缺照片和视频。"));
    await uploadPhoto();
    fireEvent.click(screen.getByTestId("stored-wine-cancel"));
    await waitFor(() => expect(screen.queryByTestId("stored-wine-cancel-error")?.textContent ?? "").toBe("存酒作废须同时上传照片和视频，还缺视频。"));
    expect(confirmSpy).not.toHaveBeenCalled();
    expect(api.post).not.toHaveBeenCalled();

    await uploadVideo();
    fireEvent.click(screen.getByTestId("stored-wine-cancel"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith(CANCEL_W1,
      expect.objectContaining({ reason: "酒瓶破损", photo_attachment_ids: ["att_p1"], video_attachment_ids: ["att_v1"] })));
    expect(screen.getByTestId("stored-wine-cancel-boundary").textContent).toBe(BOUNDARY);
  });

  it("269-R2：服务端拒绝作废时，作废区显示服务端中文报错", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const api = {
      ...makeApi(),
      post: vi.fn(async (path: string) => {
        if (path.endsWith("/cancel")) throw new Error("照片附件不能为空：须照片+视频双证据");
        return {};
      }),
    } as unknown as AdminApiClient;
    renderPage(api);
    await waitFor(() => expect(api.get).toHaveBeenCalledWith("/api/v1/inventory/saved-bottles/w-1/remedies"), { timeout: 5000 });
    fireEvent.change(screen.getByTestId("stored-wine-cancel-reason"), { target: { value: "酒瓶破损" } });
    await uploadPhoto();
    await uploadVideo();
    fireEvent.click(screen.getByTestId("stored-wine-cancel"));
    await waitFor(() => expect(screen.queryByTestId("stored-wine-cancel-error")?.textContent ?? "").toBe("照片附件不能为空：须照片+视频双证据"));
  });

  // 第 361 条 361-R1：驳回后存酒回到作废前的状态，可以重新作废；编号固定的话第二次会被当成重交，建不出新的复核单。
  it("1217-R3：同一瓶再次提交作废，两次请求的防重编号不同", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    let now = 1_000;
    vi.spyOn(Date, "now").mockImplementation(() => (now += 1));
    const api = makeApi();
    vi.mocked(api.post).mockRejectedValue(new Error("网络异常"));
    renderPage(api);
    await waitFor(() => expect(api.get).toHaveBeenCalledWith("/api/v1/inventory/saved-bottles/w-1/remedies"), { timeout: 5000 });
    fireEvent.change(screen.getByTestId("stored-wine-cancel-reason"), { target: { value: "酒瓶破损" } });
    await uploadPhoto();
    await uploadVideo();
    fireEvent.click(screen.getByTestId("stored-wine-cancel"));
    await waitFor(() => expect(api.post).toHaveBeenCalledTimes(1));
    await waitFor(() => expect((screen.getByTestId("stored-wine-cancel") as HTMLButtonElement).disabled).toBe(false));
    fireEvent.click(screen.getByTestId("stored-wine-cancel"));
    await waitFor(() => expect(api.post).toHaveBeenCalledTimes(2));
    const [first, second] = vi.mocked(api.post).mock.calls.map(([, body]) => (body as { idempotency_key: string }).idempotency_key);
    expect(first).toMatch(/^admin-saved-bottle-cancel-w-1-/);
    expect(second).not.toBe(first);
  });

  // 第十八批 AY 段 269-R1（BSM:1072、BSM:1940；PGM:287）：作废照片、视频改为拍照、录像上传，标签不再要员工填编号。
  it("269-R1：作废照片、视频拍照录像上传（business_type=saved_bottle_cancel）；上传后 POST …/cancel 含上传回的编号，不含 operator_note", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const api = makeApi();
    renderPage(api);
    await waitFor(() => expect(screen.getByTestId("stored-wine-cancel-photos").getAttribute("type")).toBe("file"));
    expect(screen.getByTestId("stored-wine-cancel-photos").closest("label")!.textContent).not.toMatch(/id|逗号分隔/);
    expect(screen.getByTestId("stored-wine-cancel-videos").closest("label")!.textContent).not.toMatch(/id|逗号分隔/);
    fireEvent.click(screen.getByTestId("stored-wine-select-w-1"));
    fireEvent.change(screen.getByTestId("stored-wine-cancel-reason"), { target: { value: "酒瓶破损" } });
    fireEvent.change(screen.getByTestId("stored-wine-cancel-photos"), { target: { files: [new File(["x"], "a.jpg", { type: "image/jpeg" })] } });
    await waitFor(() => expect(screen.getByTestId("stored-wine-cancel-photos-files").textContent).toBe("a.jpg"));
    const photoForm = vi.mocked(api.postForm!).mock.calls[0]!;
    expect(photoForm[0]).toBe("/api/v1/evidence/attachments/upload");
    expect(photoForm[1].get("business_type")).toBe("saved_bottle_cancel");
    expect(photoForm[1].get("attachment_role")).toBe("photo");
    fireEvent.change(screen.getByTestId("stored-wine-cancel-videos"), { target: { files: [new File(["x"], "a.mp4", { type: "video/mp4" })] } });
    await waitFor(() => expect(screen.getByTestId("stored-wine-cancel-videos-files").textContent).toBe("a.mp4"));
    const videoForm = vi.mocked(api.postForm!).mock.calls[1]!;
    expect(videoForm[1].get("business_type")).toBe("saved_bottle_cancel");
    expect(videoForm[1].get("attachment_role")).toBe("video");
    fireEvent.click(screen.getByTestId("stored-wine-cancel"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith(
      "/api/v1/inventory/saved-bottles/w-1/cancel",
      expect.objectContaining({ reason: "酒瓶破损", photo_attachment_ids: ["att_p1"], video_attachment_ids: ["att_v1"] }),
    ));
    // 第十八批 AF 段 198-R5：服务端不读 operator_note，请求体不再带（本页备注框只随补救登记提交）。
    expect(vi.mocked(api.post).mock.calls.find(([path]) => path === "/api/v1/inventory/saved-bottles/w-1/cancel")![1]).not.toHaveProperty("operator_note");
  });

  // 第十八批 AP 段第 252 条 252-R1（BSM:1940「……存酒作废……必须记录原因、员工、时间、点位、照片、视频和主管复核结果。」）：作废原因必填。
  it("252-R1：作废原因为空 → 不发请求并提示「作废须填写作废原因」；填写后请求体 reason 等于所填", async () => {
    const confirmSpy = vi.spyOn(window, "confirm").mockReturnValue(true);
    const api = makeApi();
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("stored-wine-cancel-form")).not.toBeNull());
    await waitFor(() => expect(api.get).toHaveBeenCalledWith("/api/v1/inventory/saved-bottles/w-1/remedies"), { timeout: 5000 });
    fireEvent.change(screen.getByTestId("stored-wine-cancel-photos"), { target: { files: [new File(["x"], "a.jpg", { type: "image/jpeg" })] } });
    await waitFor(() => expect(screen.queryByTestId("stored-wine-cancel-photos-files")).not.toBeNull());
    fireEvent.change(screen.getByTestId("stored-wine-cancel-videos"), { target: { files: [new File(["x"], "a.mp4", { type: "video/mp4" })] } });
    await waitFor(() => expect(screen.queryByTestId("stored-wine-cancel-videos-files")).not.toBeNull());
    fireEvent.click(screen.getByTestId("stored-wine-cancel"));
    await waitFor(() => expect(screen.getByTestId("stored-wine-cancel-error").textContent).toContain("作废须填写作废原因"));
    expect(confirmSpy).not.toHaveBeenCalled();
    expect(api.post).not.toHaveBeenCalledWith(expect.stringContaining("/cancel"), expect.anything());

    fireEvent.change(screen.getByTestId("stored-wine-cancel-reason"), { target: { value: " 酒瓶破损 " } });
    fireEvent.click(screen.getByTestId("stored-wine-cancel"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith(
      "/api/v1/inventory/saved-bottles/w-1/cancel",
      expect.objectContaining({ reason: "酒瓶破损" }),
    ));
  });

  // 第十八批 AY 段收尾复核（BSM:1940「……存酒作废……必须记录原因、员工、时间、点位、照片、视频和主管复核结果。」；第十八批裁决 14）：
  // 作废提交成功后清空本次照片视频，换选另一瓶也清空，下一瓶不带上前一瓶的证据。
  it("收尾复核：作废 A 成功后照片视频列表清空；再选 B 只填原因作废 → 被拦，不拿 A 的证据去作废 B", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const api = makeApi(ROWS_AB);
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("stored-wine-select-w-2")).not.toBeNull());
    await waitFor(() => expect(api.get).toHaveBeenCalledWith("/api/v1/inventory/saved-bottles/w-1/remedies"), { timeout: 5000 });
    fireEvent.change(screen.getByTestId("stored-wine-cancel-reason"), { target: { value: "酒瓶破损" } });
    fireEvent.change(screen.getByTestId("stored-wine-cancel-photos"), { target: { files: [new File(["x"], "a.jpg", { type: "image/jpeg" })] } });
    await waitFor(() => expect(screen.getByTestId("stored-wine-cancel-photos-files").textContent).toBe("a.jpg"));
    fireEvent.change(screen.getByTestId("stored-wine-cancel-videos"), { target: { files: [new File(["x"], "a.mp4", { type: "video/mp4" })] } });
    await waitFor(() => expect(screen.getByTestId("stored-wine-cancel-videos-files").textContent).toBe("a.mp4"));
    fireEvent.click(screen.getByTestId("stored-wine-cancel"));
    await waitFor(() => expect(api.post).toHaveBeenCalledWith(
      "/api/v1/inventory/saved-bottles/w-1/cancel",
      expect.objectContaining({ photo_attachment_ids: ["att_p1"], video_attachment_ids: ["att_v1"] }),
    ));
    await waitFor(() => expect(screen.queryByTestId("stored-wine-cancel-photos-files")).toBeNull());
    expect(screen.queryByTestId("stored-wine-cancel-videos-files")).toBeNull();
    await waitFor(() => expect((screen.getByTestId("stored-wine-cancel") as HTMLButtonElement).disabled).toBe(false));

    fireEvent.click(screen.getByTestId("stored-wine-select-w-2"));
    await waitFor(() => expect(api.get).toHaveBeenCalledWith("/api/v1/inventory/saved-bottles/w-2/remedies"));
    fireEvent.change(screen.getByTestId("stored-wine-cancel-reason"), { target: { value: "瓶身破裂" } });
    fireEvent.click(screen.getByTestId("stored-wine-cancel"));
    await waitFor(() => expect(screen.queryByTestId("stored-wine-cancel-error")?.textContent ?? "").toBe("存酒作废须同时上传照片和视频，还缺照片和视频。"));
    expect(api.post).not.toHaveBeenCalledWith("/api/v1/inventory/saved-bottles/w-2/cancel", expect.anything());
  });

  it("收尾复核：为 A 上传作废照片未提交，换选 B 后作废照片列表清空", async () => {
    const api = makeApi(ROWS_AB);
    renderPage(api);
    await waitFor(() => expect(screen.queryByTestId("stored-wine-select-w-2")).not.toBeNull());
    await waitFor(() => expect(api.get).toHaveBeenCalledWith("/api/v1/inventory/saved-bottles/w-1/remedies"), { timeout: 5000 });
    fireEvent.change(screen.getByTestId("stored-wine-cancel-photos"), { target: { files: [new File(["x"], "a.jpg", { type: "image/jpeg" })] } });
    await waitFor(() => expect(screen.getByTestId("stored-wine-cancel-photos-files").textContent).toBe("a.jpg"));
    fireEvent.click(screen.getByTestId("stored-wine-select-w-2"));
    await waitFor(() => expect(screen.queryByTestId("stored-wine-cancel-photos-files")).toBeNull());
  });

  // 第 567 条（BSM:1940；第十八批裁决 14）：按手机号换人再查，自动选中新结果第一瓶，上一瓶没提交的照片视频不带过去。
  it("第 567 条：为 A 上传作废照片视频未提交，按手机号查到 B → 上传列表清空，只填原因作废 B 被拦", async () => {
    vi.spyOn(window, "confirm").mockReturnValue(true);
    const api = makeApi();
    vi.mocked(api.post).mockImplementation(async (path: string) => (path.endsWith("/lookup") ? [ROWS_AB[1]] : {}) as never);
    renderPage(api);
    await waitFor(() => expect(api.get).toHaveBeenCalledWith("/api/v1/inventory/saved-bottles/w-1/remedies"), { timeout: 5000 });
    fireEvent.change(screen.getByTestId("stored-wine-cancel-photos"), { target: { files: [new File(["x"], "a.jpg", { type: "image/jpeg" })] } });
    await waitFor(() => expect(screen.queryByTestId("stored-wine-cancel-photos-files")).not.toBeNull());
    fireEvent.change(screen.getByTestId("stored-wine-cancel-videos"), { target: { files: [new File(["x"], "a.mp4", { type: "video/mp4" })] } });
    await waitFor(() => expect(screen.queryByTestId("stored-wine-cancel-videos-files")).not.toBeNull());

    fireEvent.change(screen.getByTestId("stored-wine-search"), { target: { value: "13900139000" } });
    fireEvent.click(screen.getByTestId("stored-wine-search-submit"));
    await waitFor(() => expect(api.get).toHaveBeenCalledWith("/api/v1/inventory/saved-bottles/w-2/remedies"));
    await waitFor(() => expect(screen.queryByTestId("stored-wine-cancel-photos-files")).toBeNull());
    expect(screen.queryByTestId("stored-wine-cancel-videos-files")).toBeNull();
    fireEvent.change(screen.getByTestId("stored-wine-cancel-reason"), { target: { value: "酒瓶破损" } });
    fireEvent.click(screen.getByTestId("stored-wine-cancel"));
    await waitFor(() => expect(screen.queryByTestId("stored-wine-cancel-error")?.textContent ?? "").toBe("存酒作废须同时上传照片和视频，还缺照片和视频。"));
    expect(api.post).not.toHaveBeenCalledWith("/api/v1/inventory/saved-bottles/w-2/cancel", expect.anything());
  });

  // 第 571 条：存酒是客人资产，作废不写扣库存。
  it("1217-R2：存酒挂了物料也不去读高低价值，作废区只写固定说明、不出现扣库存", async () => {
    const api = makeApi([{ ...ROWS[0]!, itemId: "i-1" }]);
    renderPage(api);
    await waitFor(() => expect(api.get).toHaveBeenCalledWith("/api/v1/inventory/saved-bottles/w-1/remedies"), { timeout: 5000 });
    expect(vi.mocked(api.get).mock.calls.some(([path]) => path.includes("/high-value-decision"))).toBe(false);
    expect(screen.getByTestId("stored-wine-cancel-boundary").textContent).toBe(BOUNDARY);
    expect(screen.getByTestId("stored-wine-cancel-form").textContent).not.toContain("扣库存");
  });
});
