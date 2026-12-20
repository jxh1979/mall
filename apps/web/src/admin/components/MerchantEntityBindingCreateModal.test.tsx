// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { MerchantEntityBindingCreateModal } from "./MerchantEntityBindingCreateModal";
import { AdminApi } from "../client/adminClient";
import type { BusinessEntityRow, MerchantAdmissionRow } from "../types";

// 第十八批 DV 段第 722 条 722-R3（PGM:497 四类主体「绑成一组唯一关系（四类主体可分属不同公司）」；规矩 63 非自营商户的运营主体不能选平台自己的公司；规矩 36 必被拒的先置灰；
// JDQ3-01 顶层平台公司不拦、JDQ3-02 合作方式未定按非自营、JDQ3-06 合同主体与结算主体不拦；JDV-42 当天生效、不填生效日与原因；JDV-46 不锁定档案主体，后端报错原样显示）。
const ENTITIES: BusinessEntityRow[] = [
  { id: "be_platform", entityName: "平台公司", entityRole: "platform", status: "active" },
  { id: "be_ent_platform", entityName: "娱乐平台公司", entityRole: "management_company", status: "active" },
  { id: "be_city", entityName: "城市项目公司", entityRole: "project_company", status: "active" },
  { id: "be_cp", entityName: "某餐饮管理有限公司", entityRole: "management_company", status: "active" },
];
const REASON = "非自营商户的运营主体不能选平台自己的公司；公司自己经营的请把合作方式登记为自营";

function respond(status: number, payload: unknown) {
  const fetchMock = vi.fn().mockImplementation(() => Promise.resolve(new Response(JSON.stringify(payload), { status, headers: { "content-type": "application/json" } })));
  vi.stubGlobal("fetch", fetchMock);
  return fetchMock;
}

function renderModal(merchant: MerchantAdmissionRow, onCreated = vi.fn()) {
  render(<MerchantEntityBindingCreateModal api={new AdminApi("test-token")} merchant={merchant} entities={ENTITIES} onClose={vi.fn()} onCreated={onCreated} />);
  return onCreated;
}

function option(select: string, id: string) {
  return screen.getByTestId(select).querySelector(`option[value="${id}"]`) as HTMLOptionElement;
}

describe("MerchantEntityBindingCreateModal 已有商户建四类主体绑定", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("租赁商户：运营主体里平台自己的公司置灰并写明原因，对方公司与顶层平台可选；合同、结算主体不置灰；提交不带生效日与原因", async () => {
    const fetchMock = respond(200, { success: true, code: "OK", message: "success", data: { id: "bd-1", status: "active" } });
    const onCreated = renderModal({ id: "m-1", merchantName: "租赁商户甲", cooperationForm: "lease" });
    await waitFor(() => expect(screen.getByTestId("merchant-entity-binding-operation")).toBeInTheDocument());

    for (const own of ["be_ent_platform", "be_city"]) {
      expect(option("merchant-entity-binding-operation", own).disabled).toBe(true);
      expect(option("merchant-entity-binding-operation", own).textContent).toContain(REASON);
    }
    expect(option("merchant-entity-binding-operation", "be_cp").disabled).toBe(false);
    expect(option("merchant-entity-binding-operation", "be_cp").textContent).toContain("对方公司");
    expect(option("merchant-entity-binding-operation", "be_platform").disabled).toBe(false);
    for (const select of ["merchant-entity-binding-contract", "merchant-entity-binding-settlement"]) {
      for (const entity of ENTITIES) expect(option(select, entity.id).disabled).toBe(false);
    }

    fireEvent.change(screen.getByTestId("merchant-entity-binding-operation"), { target: { value: "be_cp" } });
    fireEvent.change(screen.getByTestId("merchant-entity-binding-contract"), { target: { value: "be_ent_platform" } });
    fireEvent.change(screen.getByTestId("merchant-entity-binding-settlement"), { target: { value: "be_city" } });
    fireEvent.click(screen.getByTestId("merchant-entity-binding-submit"));
    await waitFor(() => expect(onCreated).toHaveBeenCalled());
    const [url, init] = fetchMock.mock.calls[0]!;
    expect(String(url)).toContain("/api/v1/platform/business-entity-bindings");
    const body = JSON.parse(String((init as RequestInit).body));
    expect(body).toMatchObject({ merchant_id: "m-1", operation_entity_id: "be_cp", contract_entity_id: "be_ent_platform", settlement_entity_id: "be_city" });
    expect(body.idempotency_key).toBeTruthy();
    expect(body).not.toHaveProperty("effective_from");
    expect(body).not.toHaveProperty("change_reason");
  });

  it("自营商户：平台自己的公司不置灰", async () => {
    respond(200, {});
    renderModal({ id: "m-2", merchantName: "自营酒吧", cooperationForm: "self_operated" });
    await waitFor(() => expect(screen.getByTestId("merchant-entity-binding-operation")).toBeInTheDocument());
    for (const entity of ENTITIES) expect(option("merchant-entity-binding-operation", entity.id).disabled).toBe(false);
  });

  it("合作方式未定：按非自营置灰平台自己的公司", async () => {
    respond(200, {});
    renderModal({ id: "m-3", merchantName: "未定商户" });
    await waitFor(() => expect(screen.getByTestId("merchant-entity-binding-operation")).toBeInTheDocument());
    expect(option("merchant-entity-binding-operation", "be_ent_platform").disabled).toBe(true);
    expect(option("merchant-entity-binding-operation", "be_cp").disabled).toBe(false);
  });

  it("三个主体未选全时提交被拦；后端拒绝的原因原样显示在弹窗里", async () => {
    const fetchMock = respond(409, { success: false, code: "STATE_CONFLICT", detail_code: "BINDING_FINANCIAL_CHANGE_REQUIRES_REVIEW", message: "变更已有经营、合同或结算主体须经过财税权责变更审核" });
    renderModal({ id: "m-4", merchantName: "租赁商户丁", cooperationForm: "lease" });
    await waitFor(() => expect(screen.getByTestId("merchant-entity-binding-submit")).toBeInTheDocument());
    fireEvent.change(screen.getByTestId("merchant-entity-binding-operation"), { target: { value: "be_cp" } });
    fireEvent.click(screen.getByTestId("merchant-entity-binding-submit"));
    expect(screen.getByTestId("merchant-entity-binding-error").textContent).toContain("请选择运营主体、合同主体和结算主体");
    expect(fetchMock).not.toHaveBeenCalled();
    fireEvent.change(screen.getByTestId("merchant-entity-binding-contract"), { target: { value: "be_cp" } });
    fireEvent.change(screen.getByTestId("merchant-entity-binding-settlement"), { target: { value: "be_cp" } });
    fireEvent.click(screen.getByTestId("merchant-entity-binding-submit"));
    await waitFor(() => expect(screen.getByTestId("merchant-entity-binding-error").textContent).toContain("须经过财税权责变更审核"));
  });
});
