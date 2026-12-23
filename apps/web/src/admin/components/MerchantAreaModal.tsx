// 文件版本：V0.01
import React from "react";
import type { AdminApiClient, BusinessEntityRow, MerchantAdmissionRow } from "../types";
import { FormModal } from "./FormModal";

// 第 1091 条 1091-R14（BSM:1689「物业费按“每平米固定单价 × 商户计租面积”按自然月计费」；规矩 112）：给面积空着的商户填计租面积。
// 改档案接口整份覆盖，现有字段原样带上、只换面积；业态为其他又没有主管公司的，后端要求一并指定。
export function MerchantAreaModal({ api, merchant, companies, onClose, onSaved }: {
  api: AdminApiClient;
  merchant: MerchantAdmissionRow | null;
  companies: BusinessEntityRow[];
  onClose: () => void;
  onSaved: (result: unknown) => void;
}) {
  const [area, setArea] = React.useState("");
  const [company, setCompany] = React.useState("");
  const [reason, setReason] = React.useState("");
  const [error, setError] = React.useState("");
  const [submitting, setSubmitting] = React.useState(false);

  React.useEffect(() => {
    setArea("");
    setCompany("");
    setReason("");
    setError("");
  }, [merchant?.id]);

  const needsCompany = merchant?.merchantType === "other" && !merchant.supervisingCompanyId;

  async function submit() {
    if (!merchant) return;
    setSubmitting(true);
    setError("");
    const { merchantName, merchantType, contactName, contactPhone, ownerPerson, mallBlockCode, leasedAreaSquareMeter, secondaryContactName, secondaryContactPhone,
      rentPerSquareMeter, cooperationForm, status, supervisingCompanyId, supervisingCompanyReason } = merchant;
    try {
      onSaved(await api.put<unknown>(`/api/v1/platform/merchants/${merchant.id}`, {
        idempotencyKey: `merchant-area-${merchant.id}-${Date.now()}`,
        merchantName, merchantType, contactName, contactPhone, ownerPerson, mallBlockCode, leasedAreaSquareMeter, secondaryContactName, secondaryContactPhone,
        rentPerSquareMeter, cooperationForm, status,
        ...(needsCompany ? { supervisingCompanyId: company, supervisingCompanyReason: reason.trim() } : { supervisingCompanyId, supervisingCompanyReason }),
        areaSquareMeter: Number(area),
      }));
    } catch (submitError) {
      setError(submitError instanceof Error ? submitError.message : "计租面积保存失败，请稍后重试。");
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <FormModal open={merchant !== null} title={`填计租面积 · ${merchant?.merchantName ?? ""}`} testId="merchant-area" submitTestId="merchant-area-submit" submitLabel="保存"
      description="每月物业费按每平米单价乘计租面积算，空着出不了账。没有铺位、不收物业费的填 0。填过以后要改，走合同变更。"
      validate={() => area.trim() === "" || !(Number(area) >= 0) ? "请填写计租面积，大于或等于 0。"
        : needsCompany && (!company || !reason.trim()) ? "业态为其他的商户，还要指定一家主管公司并说明理由。" : null}
      submitting={submitting} error={error} onClose={onClose} onSubmit={() => void submit()}>
      <label>计租面积（平方米）<input data-testid="merchant-area-value" type="number" min={0} step="0.01" value={area} onChange={(event) => setArea(event.target.value)} /></label>
      {needsCompany ? (
        <>
          <label>主管公司<select data-testid="merchant-area-company" value={company} onChange={(event) => setCompany(event.target.value)}>
            <option value="">请选择主管公司</option>{companies.map((row) => <option key={row.id} value={row.id}>{row.entityName ?? row.id}</option>)}
          </select></label>
          <label>指定理由<textarea data-testid="merchant-area-reason" value={reason} onChange={(event) => setReason(event.target.value)} /></label>
        </>
      ) : null}
    </FormModal>
  );
}
