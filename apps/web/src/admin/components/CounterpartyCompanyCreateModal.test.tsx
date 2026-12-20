// 文件版本：V0.01
import { fireEvent, render, screen, waitFor } from "@testing-library/react";
import { afterEach, describe, expect, it, vi } from "vitest";

import { CounterpartyCompanyCreateModal } from "./CounterpartyCompanyCreateModal";
import { AdminApi } from "../client/adminClient";

// 第十八批 DV 段第 722 条 722-R2（PGM:494「建立商户档案、运营主体……」；JDV-33、JDV-34 名称必填、建好即为正常；V410 对方公司登记为 management_company）。
describe("CounterpartyCompanyCreateModal 新建对方公司", () => {
  afterEach(() => vi.unstubAllGlobals());

  it("名称为空时提交被拦、不发请求；填写后按蛇形键 POST，角色固定 management_company、不带状态、带所选项目", async () => {
    const fetchMock = vi.fn().mockImplementation(() => Promise.resolve(new Response(
      JSON.stringify({ success: true, code: "OK", message: "success", data: { id: "be-new", entity_role: "management_company", status: "active" } }),
      { status: 200, headers: { "content-type": "application/json" } })));
    vi.stubGlobal("fetch", fetchMock);
    const onCreated = vi.fn();
    render(<CounterpartyCompanyCreateModal api={new AdminApi("test-token")} open requireProject pickProject={false} projects={[{ id: "p-1", name: "项目一" }, { id: "p-2", name: "项目二" }]}
      onClose={vi.fn()} onCreated={onCreated} />);
    await waitFor(() => expect(screen.getByTestId("counterparty-company-create-submit")).toBeInTheDocument());

    fireEvent.click(screen.getByTestId("counterparty-company-create-submit"));
    expect(screen.getByTestId("counterparty-company-create-error").textContent).toContain("请填写公司名称");
    expect(fetchMock).not.toHaveBeenCalled();

    fireEvent.change(screen.getByTestId("counterparty-company-name"), { target: { value: "某餐饮管理有限公司" } });
    fireEvent.click(screen.getByTestId("counterparty-company-create-submit"));
    expect(fetchMock).not.toHaveBeenCalled();
    expect(screen.getByTestId("counterparty-company-create-error")).toHaveTextContent("请选择所属项目");
    fireEvent.change(screen.getByTestId("counterparty-company-credit-code"), { target: { value: "91000000PROBE0001X" } });
    fireEvent.change(screen.getByTestId("counterparty-company-project"), { target: { value: "p-2" } });
    fireEvent.click(screen.getByTestId("counterparty-company-create-submit"));
    await waitFor(() => expect(onCreated).toHaveBeenCalled());
    const [url, init] = fetchMock.mock.calls[0]!;
    expect(String(url)).toContain("/api/v1/platform/business-entities");
    const body = JSON.parse(String((init as RequestInit).body));
    expect(body).toMatchObject({ entity_name: "某餐饮管理有限公司", entity_role: "management_company", unified_social_credit_code: "91000000PROBE0001X", project_id: "p-2" });
    expect(body.idempotency_key).toBeTruthy();
    expect(body).not.toHaveProperty("status");
  });

  it("普通项目账号可使用本人所在项目，不传项目编号", async () => {
    const api = new AdminApi("test-token");
    const post = vi.spyOn(api, "post").mockResolvedValue({});
    const onCreated = vi.fn();
    render(<CounterpartyCompanyCreateModal api={api} open requireProject={false} pickProject projects={[{ id: "p-1", name: "项目一" }]}
      onClose={vi.fn()} onCreated={onCreated} />);
    await waitFor(() => expect(screen.getByTestId("counterparty-company-project")).toHaveDisplayValue("本人所在项目"));
    fireEvent.change(screen.getByTestId("counterparty-company-name"), { target: { value: "某餐饮管理有限公司" } });
    fireEvent.click(screen.getByTestId("counterparty-company-create-submit"));
    await waitFor(() => expect(onCreated).toHaveBeenCalled());
    expect(post.mock.calls[0]![1]).not.toHaveProperty("projectId");
  });
});
