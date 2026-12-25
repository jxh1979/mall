// 文件版本：V0.01
import React from "react";
import type { AdminApiClient, BusinessEntityRow, MerchantAdmissionRow } from "../types";
import { formatBusinessStatus } from "../i18n/statusLabels";
import { FormModal } from "./FormModal";

// 第 1117 条 1117-R1（ENUM:195「选“其他”的商户，必须在商户档案里指定一家主管公司并说明理由，未指定的不得开通任何结算与分账」；PGM:494）：改商户档案。
// 改档案接口整份覆盖，不给改的字段从行里原样带上；电话是掩码的不动就原样回传，后端保留原号。
export function MerchantProfileModal({ api, merchant, formats, companies, onClose, onSaved }: {
  api: AdminApiClient;
  merchant: MerchantAdmissionRow;
  formats: string[];
  companies: BusinessEntityRow[];
  onClose: () => void;
  onSaved: (result: unknown) => void;
}) {
  const [form, setForm] = React.useState(merchant);
  const [error, setError] = React.useState("");
  const [submitting, setSubmitting] = React.useState(false);
  const isOther = form.merchantType === "other";

  const bind = (field: keyof MerchantAdmissionRow) => ({
    value: String(form[field] ?? ""),
    onChange: (event: React.ChangeEvent<HTMLInputElement | HTMLSelectElement | HTMLTextAreaElement>) => setForm({ ...form, [field]: event.target.value }),
  });

  async function submit() {
    setSubmitting(true);
    setError("");
    const { merchantName, merchantType, contactName, contactPhone, secondaryContactName, secondaryContactPhone, supervisingCompanyId, supervisingCompanyReason,
      ownerPerson, mallBlockCode, areaSquareMeter, leasedAreaSquareMeter, rentPerSquareMeter, cooperationForm, status } = form;
    try {
      onSaved(await api.put<unknown>(`/api/v1/platform/merchants/${merchant.id}`, {
        idempotencyKey: `merchant-profile-${merchant.id}-${Date.now()}`,
        merchantName, merchantType, contactName, contactPhone, secondaryContactName, secondaryContactPhone,
        ...(isOther ? { supervisingCompanyId, supervisingCompanyReason: supervisingCompanyReason?.trim() } : {}),
        ownerPerson, mallBlockCode, areaSquareMeter, leasedAreaSquareMeter, rentPerSquareMeter, cooperationForm, status,
      }));
    } catch (submitError) {
      setError(submitError instanceof Error ? submitError.message : "商户档案保存失败，请稍后重试。");
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <FormModal open title={`改档案 · ${merchant.merchantName ?? ""}`} testId="merchant-profile" submitTestId="merchant-profile-submit" submitLabel="保存"
      description="店名、联系人随时能改。店里有了流水或游乐项目以后，业态先不能改，换主管公司要最高权限办理。"
      validate={() => !form.merchantName?.trim() ? "商户名称不能为空。"
        : isOther && (!form.supervisingCompanyId || !form.supervisingCompanyReason?.trim()) ? "业态为其他时，必须指定一家主管公司并说明理由。" : null}
      submitting={submitting} error={error} onClose={onClose} onSubmit={() => void submit()}>
      <label>商户名称<input data-testid="merchant-profile-name" {...bind("merchantName")} /></label>
      <label>业态<select data-testid="merchant-profile-type" {...bind("merchantType")}>
        {formats.map((format) => <option key={format} value={format}>{formatBusinessStatus(format)}</option>)}
      </select></label>
      {isOther ? (
        <>
          <label>主管公司<select data-testid="merchant-profile-company" {...bind("supervisingCompanyId")}>
            <option value="">请选择主管公司</option>{companies.map((row) => <option key={row.id} value={row.id}>{row.entityName ?? row.id}</option>)}
          </select></label>
          <label>指定理由<textarea data-testid="merchant-profile-reason" {...bind("supervisingCompanyReason")} /></label>
        </>
      ) : null}
      <label>第一联系人<input data-testid="merchant-profile-contact-name" {...bind("contactName")} /></label>
      <label>第一联系人电话<input data-testid="merchant-profile-contact-phone" {...bind("contactPhone")} /></label>
      <label>第二联系人<input data-testid="merchant-profile-secondary-name" {...bind("secondaryContactName")} /></label>
      <label>第二联系人电话<input data-testid="merchant-profile-secondary-phone" {...bind("secondaryContactPhone")} /></label>
    </FormModal>
  );
}
