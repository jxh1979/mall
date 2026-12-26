// 文件版本：V0.02
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { BusinessEntityMaintenanceActions, type EntityStatusRequestRow } from "./BusinessEntityMaintenanceActions";
import { AdminApi } from "../client/adminClient";
import type { BusinessEntityRow, EffectivePermissionsState } from "../types";

// 第 775 条 775-R4（PGM:353「管理商户、运营主体、联系人、合作方式和业务范围。」；ENUM:238「暂停与列入黑名单由运营部门决定」；规矩 36、40、48、101）。
const COMPANY: BusinessEntityRow = { id: "be_cp", entityName: "某餐饮公司", entityRole: "management_company", legalRepresentative: "张三", status: "active" };
const LABELS = { pending_admission: "待准入", active: "正常", suspended: "暂停", terminated: "终止", blacklisted: "黑名单" };
const PERMS: EffectivePermissionsState = { status: "ready", value: { grants: [], denies: [], wildcard: true } };

function ok(data: unknown) {
  return new Response(JSON.stringify({ success: true, code: "OK", message: "success", data }), { status: 200, headers: { "content-type": "application/json" } });
}

function setup(shops = { in_use: false, shops: "" }, props: { entity?: BusinessEntityRow; request?: EntityStatusRequestRow; userId?: string } = {},
  write: (url: string) => Response = () => ok({ id: "besr_1" })) {
  const writes: Array<{ url: string; method: string; body: Record<string, unknown> }> = [];
  vi.stubGlobal("fetch", vi.fn().mockImplementation((input: RequestInfo | URL, init?: RequestInit) => {
    const url = String(input);
    if (init?.method === "POST" || init?.method === "PUT") {
      writes.push({ url, method: init.method, body: JSON.parse(String(init.body ?? "{}")) as Record<string, unknown> });
      return Promise.resolve(write(url));
    }
    if (url.includes("/shops-in-use")) return Promise.resolve(ok(shops));
    if (url.includes("/access/users")) return Promise.resolve(ok([{ id: "usr_ops", username: "yunying", account_type: "staff", staff_name: "王运营" }]));
    return Promise.resolve(ok([]));
  }));
  const onDone = vi.fn();
  render(<BusinessEntityMaintenanceActions api={new AdminApi("t")} effectivePermissions={PERMS}
    user={{ id: props.userId ?? "u1", username: "admin", accountType: "staff" }} entity={props.entity ?? COMPANY} request={props.request}
    statusLabels={LABELS} onDone={onDone} />);
  return { writes, onDone };
}

async function openForm(kind: "edit" | "status") {
  await waitFor(() => expect(screen.queryByTestId("business-entity-actions-be_cp")).not.toBeNull());
  fireEvent.click(screen.getByTestId("business-entity-actions-be_cp"));
  await waitFor(() => expect(screen.queryByTestId(`business-entity-${kind}-be_cp`)).not.toBeNull());
  fireEvent.click(screen.getByTestId(`business-entity-${kind}-be_cp`));
}

const submit = () => screen.getByTestId("business-entity-status-submit") as HTMLButtonElement;

describe("BusinessEntityMaintenanceActions 公司改资料、改状态", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("对方公司能改资料：带原值打开，理由必填，保存整份资料", async () => {
    const { writes, onDone } = setup();
    await openForm("edit");
    await waitFor(() => expect(screen.queryByTestId("business-entity-profile")).not.toBeNull());
    expect((screen.getByTestId("business-entity-profile-legalRepresentative") as HTMLInputElement).value).toBe("张三");
    fireEvent.change(screen.getByTestId("business-entity-profile-entityName"), { target: { value: "某餐饮公司改名" } });
    fireEvent.click(screen.getByTestId("business-entity-profile-submit"));
    await waitFor(() => expect(screen.queryByTestId("business-entity-profile-error")?.textContent).toBe("请填写理由。"));
    fireEvent.change(screen.getByTestId("business-entity-profile-reason"), { target: { value: "工商变更" } });
    fireEvent.click(screen.getByTestId("business-entity-profile-submit"));
    await waitFor(() => expect(onDone).toHaveBeenCalledWith("business_entity_updated", expect.anything()));
    expect(writes[0]).toMatchObject({ method: "PUT", body: { entity_name: "某餐饮公司改名", legal_representative: "张三", reason: "工商变更" } });
    expect(writes[0]!.url).toContain("/api/v1/platform/business-entities/be_cp");
  });

  it("改成暂停：写明名下在营店与影响，没选运营审核线审批人时提交变灰并写原因，选了才提交", async () => {
    const { writes, onDone } = setup({ in_use: true, shops: "甲店、乙店；另有 2 家在其他综合体" });
    await openForm("status");
    await waitFor(() => expect(screen.queryByTestId("business-entity-status-to")).not.toBeNull());
    expect(Array.from((screen.getByTestId("business-entity-status-to") as HTMLSelectElement).options).map((option) => option.textContent))
      .toEqual(["请选择状态", "待准入", "暂停", "终止", "黑名单"]);
    fireEvent.change(screen.getByTestId("business-entity-status-to"), { target: { value: "suspended" } });
    await waitFor(() => expect(screen.queryByTestId("business-entity-status-impact")?.textContent)
      .toBe("名下在营店：甲店、乙店；另有 2 家在其他综合体；这些店照常营业，这家公司不能再用于新签约、新绑定"));
    expect(submit().disabled).toBe(true);
    expect(screen.getByTestId("business-entity-status-blocked").textContent).toContain("须由运营部门同意");
    fireEvent.change(screen.getByTestId("business-entity-status-reason"), { target: { value: "多次违规" } });
    await waitFor(() => expect(screen.queryByRole("option", { name: /yunying/ })).not.toBeNull());
    await waitFor(() => expect(screen.getByTestId("business-entity-status-approver").textContent).toBe("请选择王运营（yunying）"));
    fireEvent.change(screen.getByTestId("business-entity-status-approver"), { target: { value: "usr_ops" } });
    await waitFor(() => expect(submit().disabled).toBe(false));
    fireEvent.click(submit());
    await waitFor(() => expect(onDone).toHaveBeenCalledWith("business_entity_status_requested", expect.anything()));
    expect(writes[0]!.url).toContain("/api/v1/platform/business-entities/be_cp/status-requests");
    expect(writes[0]!.body).toMatchObject({ to_status: "suspended", reason: "多次违规", final_approver_id: "usr_ops" });
  });

  it("名下有在营店时选终止：提交变灰，写明原因与店名、其他综合体只写家数", async () => {
    setup({ in_use: true, shops: "甲店；另有 1 家在其他综合体" });
    await openForm("status");
    await waitFor(() => expect(screen.queryByTestId("business-entity-status-to")).not.toBeNull());
    fireEvent.change(screen.getByTestId("business-entity-status-to"), { target: { value: "terminated" } });
    await waitFor(() => expect(screen.queryByTestId("business-entity-status-blocked")?.textContent).toBe("名下还有在营的店，不能终止：甲店；另有 1 家在其他综合体"));
    expect(submit().disabled).toBe(true);
    expect(screen.queryByTestId("business-entity-status-approver")).toBeNull();
  });

  it("待审批时写等谁审批（姓名（账号））；申请人本人能撤回，别人看不到撤回", async () => {
    const request = { id: "besr_1", businessEntityId: "be_cp", toStatus: "blacklisted", status: "pending_approval", requestedBy: "u1",
      pendingApproverId: "usr_staff_0f8fad5b-d9cb-469f-a165-70867728950e", pendingApproverName: "王运营" };
    const { writes, onDone } = setup(undefined, { request });
    await waitFor(() => expect(screen.queryByTestId("business-entity-pending-be_cp")?.textContent).toContain("申请改为黑名单，待王运营（…7728950e）审批"));
    fireEvent.click(screen.getByTestId("business-entity-withdraw-be_cp"));
    await waitFor(() => expect(onDone).toHaveBeenCalledWith("business_entity_status_withdrawn", expect.anything()));
    expect(writes[0]!.url).toContain("/api/v1/platform/business-entities/status-requests/besr_1/withdraw");
  });

  it("别人提交的待审申请不给撤回；平台自己的公司只有改资料", async () => {
    setup(undefined, { userId: "u2", entity: { id: "be_media", entityName: "传媒公司", entityRole: "management_company", status: "active" },
      request: { id: "besr_2", businessEntityId: "be_media", toStatus: "suspended", status: "pending_approval", requestedBy: "u1", pendingApproverId: "usr_staff_0f8fad5b-d9cb-469f-a165-70867728950e" } });
    await waitFor(() => expect(screen.queryByTestId("business-entity-edit-be_media")).not.toBeNull());
    expect(screen.getByTestId("business-entity-pending-be_media").textContent).toBe("申请改为暂停，待…7728950e审批"); // 取不到姓名也不露整串编号
    expect(screen.queryByTestId("business-entity-withdraw-be_media")).toBeNull();
    expect(screen.queryByTestId("business-entity-actions-be_media")).toBeNull();
    expect(screen.queryByTestId("business-entity-status-be_media")).toBeNull();
  });

  it("提交失败：弹窗里写原因，转圈结束后能再提交", async () => {
    let failed = false;
    const { writes, onDone } = setup(undefined, {}, () => {
      if (failed) return ok({ id: "besr_1" });
      failed = true;
      return new Response(JSON.stringify({ success: false, code: "BUSINESS_ENTITY_STATUS_REQUEST_PENDING", message: "公司「某餐饮公司」已有待审批的改状态申请" }),
        { status: 409, headers: { "content-type": "application/json" } });
    });
    await openForm("status");
    await waitFor(() => expect(screen.queryByTestId("business-entity-status-to")).not.toBeNull());
    fireEvent.change(screen.getByTestId("business-entity-status-to"), { target: { value: "pending_admission" } });
    fireEvent.change(screen.getByTestId("business-entity-status-reason"), { target: { value: "资料待补" } });
    fireEvent.click(submit());
    await waitFor(() => expect(screen.queryByTestId("business-entity-status-error")?.textContent).toContain("已有待审批的改状态申请"));
    await waitFor(() => expect(submit().className).not.toContain("loading"));
    fireEvent.click(submit());
    await waitFor(() => expect(onDone).toHaveBeenCalledTimes(1));
    expect(writes).toHaveLength(2);
  });
});
