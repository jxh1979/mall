// 文件版本：V0.01
import React from "react";
import type { AdminApiClient, GovernanceProjectRow } from "../types";
import { FormModal } from "./FormModal";

// 第十八批 DV 段第 722 条 722-R2（PGM:494「建立商户档案、运营主体……」；JDV-33 在可触及的综合体里新建、JDV-34 名称必填、建好即为正常；V410 注释 M010-002/003
// 答「删除」：对方公司登记为 management_company，不加角色）：后台新建对方公司（非自营商户自己的经营公司）。角色固定、状态不填（后端缺省正常）；所属项目的显示条件
// 对平台管理员和最高权限始终必选；普通账号可默认本人所在项目。
export function CounterpartyCompanyCreateModal({ api, open, projects, pickProject, requireProject, onClose, onCreated }: {
  api: AdminApiClient;
  open: boolean;
  projects: GovernanceProjectRow[];
  pickProject: boolean;
  requireProject: boolean;
  onClose: () => void;
  onCreated: (result: unknown) => void;
}) {
  const [name, setName] = React.useState("");
  const [creditCode, setCreditCode] = React.useState("");
  const [legalRepresentative, setLegalRepresentative] = React.useState("");
  const [projectId, setProjectId] = React.useState("");
  const [error, setError] = React.useState("");
  const [submitting, setSubmitting] = React.useState(false);

  React.useEffect(() => {
    if (!open) return;
    setName("");
    setCreditCode("");
    setLegalRepresentative("");
    setProjectId("");
    setError("");
  }, [open]);

  async function submit() {
    setSubmitting(true);
    setError("");
    try {
      onCreated(await api.post<unknown>("/api/v1/platform/business-entities", {
        idempotencyKey: `counterparty-company-create-${Date.now()}`,
        entityName: name.trim(),
        entityRole: "management_company",
        ...(creditCode.trim() ? { unifiedSocialCreditCode: creditCode.trim() } : {}),
        ...(legalRepresentative.trim() ? { legalRepresentative: legalRepresentative.trim() } : {}),
        ...(projectId ? { projectId } : {}),
      }));
    } catch (submitError) {
      setError(submitError instanceof Error ? submitError.message : "新建对方公司失败，请稍后重试。");
    } finally {
      setSubmitting(false);
    }
  }

  return (
    <FormModal open={open} title="新建对方公司" testId="counterparty-company-create" submitTestId="counterparty-company-create-submit" submitLabel="创建对方公司"
      description="对方公司是非自营商户自己的经营公司，可作商户的运营主体、合同主体、结算主体。"
      validate={() => {
        if (!name.trim()) return "请填写公司名称。";
        if (requireProject && !projectId) return "请选择所属项目。";
        return null;
      }}
      submitting={submitting} error={error} onClose={onClose} onSubmit={() => void submit()}>
      <label>公司名称<input data-testid="counterparty-company-name" value={name} onChange={(event) => setName(event.target.value)} /></label>
      <label>统一社会信用代码<input data-testid="counterparty-company-credit-code" value={creditCode} onChange={(event) => setCreditCode(event.target.value)} /></label>
      <label>法定代表人<input data-testid="counterparty-company-legal-representative" value={legalRepresentative} onChange={(event) => setLegalRepresentative(event.target.value)} /></label>
      {requireProject || pickProject ? (
        <label>所属项目<select data-testid="counterparty-company-project" value={projectId} onChange={(event) => setProjectId(event.target.value)}>
          <option value="">{requireProject ? "请选择所属项目" : "本人所在项目"}</option>
          {projects.map((row) => <option key={row.id} value={row.id}>{row.name ?? row.id}</option>)}
        </select></label>
      ) : null}
    </FormModal>
  );
}
