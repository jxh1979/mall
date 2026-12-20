// 文件版本：V0.01
import React from "react";
import { entityRoleLabel, isPlatformOwnCompany } from "../pages/platformOwnCompany";
import type { AdminApiClient, BusinessEntityRow, MerchantAdmissionRow } from "../types";
import { FormModal } from "./FormModal";

// 与后端 MerchantOperationEntityGate 报错同一句。
const OWN_COMPANY_REASON = "非自营商户的运营主体不能选平台自己的公司；公司自己经营的请把合作方式登记为自营";

// 第十八批 DV 段第 722 条 722-R3（PGM:497 把一个商户的「经营对象、运营主体、合同主体、结算主体」绑成一组唯一关系（四类主体可分属不同公司）；规矩 63；规矩 36 必被拒的
// 先置灰；JDQ3-01 顶层平台公司不拦、JDQ3-02 合作方式未定按非自营、JDQ3-06 合同主体与结算主体不拦；JDV-42 当天生效、不审批、不填生效日与原因；JDV-46 不锁定档案主体，
// 后端报错原样显示）：已有商户建四类主体绑定。选项为页面已加载的在用主体；提交后后端缺省当天生效并同步商户档案。
export function MerchantEntityBindingCreateModal({ api, merchant, entities, onClose, onCreated }: {
  api: AdminApiClient;
  merchant: MerchantAdmissionRow | null;
  entities: BusinessEntityRow[];
  onClose: () => void;
  onCreated: (result: unknown) => void;
}) {
  const [operation, setOperation] = React.useState("");
  const [contract, setContract] = React.useState("");
  const [settlement, setSettlement] = React.useState("");
  const [error, setError] = React.useState("");
  const [submitting, setSubmitting] = React.useState(false);

  React.useEffect(() => {
    setOperation("");
    setContract("");
    setSettlement("");
    setError("");
  }, [merchant?.id]);

  const candidates = entities.filter((row) => row.status === "active");
  const gated = merchant?.cooperationForm !== "self_operated";

  function options(gateOwn: boolean) {
    return candidates.map((row) => {
      const own = gateOwn && gated && isPlatformOwnCompany(row);
      return <option key={row.id} value={row.id} disabled={own}>{row.entityName ?? row.id}（{entityRoleLabel(row)}）{own ? `（${OWN_COMPANY_REASON}）` : ""}</option>;
    });
  }

  async function submit() {
    if (!merchant) return;
    setSubmitting(true);
    setError("");
    try {
      onCreated(await api.post<unknown>("/api/v1/platform/business-entity-bindings", {
        idempotencyKey: `merchant-entity-binding-create-${merchant.id}-${Date.now()}`,
        merchantId: merchant.id,
        operationEntityId: operation,
        contractEntityId: contract,
        settlementEntityId: settlement,
      }));
    } catch (submitError) {
      setError(submitError instanceof Error ? submitError.message : "建主体绑定失败，请稍后重试。");
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <FormModal open={merchant !== null} title={`建主体绑定 · ${merchant?.merchantName ?? merchant?.id ?? ""}`} testId="merchant-entity-binding"
      submitTestId="merchant-entity-binding-submit" submitLabel="建立绑定" description="提交即当天生效，并同步到商户档案；三个主体可分属不同公司。"
      validate={() => (operation && contract && settlement ? null : "请选择运营主体、合同主体和结算主体。")}
      submitting={submitting} error={error} onClose={onClose} onSubmit={() => void submit()}>
      <label>运营主体<select data-testid="merchant-entity-binding-operation" value={operation} onChange={(event) => setOperation(event.target.value)}>
        <option value="">请选择运营主体</option>{options(true)}
      </select></label>
      <label>合同主体<select data-testid="merchant-entity-binding-contract" value={contract} onChange={(event) => setContract(event.target.value)}>
        <option value="">请选择合同主体</option>{options(false)}
      </select></label>
      <label>结算主体<select data-testid="merchant-entity-binding-settlement" value={settlement} onChange={(event) => setSettlement(event.target.value)}>
        <option value="">请选择结算主体</option>{options(false)}
      </select></label>
    </FormModal>
  );
}
